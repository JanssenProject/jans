/*
 * Janssen Project software is available under the MIT License (2008). See http://opensource.org/licenses/MIT for full text.
 *
 * Copyright (c) 2020, Janssen Project
 */

package io.jans.fido2.service.mds;

import java.io.IOException;
import java.security.KeyStore;
import java.security.KeyStoreException;
import java.security.NoSuchAlgorithmException;
import java.security.cert.X509Certificate;
import java.util.*;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

import org.apache.commons.codec.binary.Hex;
import io.jans.fido2.exception.Fido2RuntimeException;
import io.jans.fido2.model.auth.AuthData;
import io.jans.fido2.model.conf.AppConfiguration;
import io.jans.fido2.service.RpPolicyService;
import io.jans.fido2.model.conf.AttestationMode;
import io.jans.fido2.model.conf.Fido2Configuration;
import io.jans.fido2.service.CertificateService;
import io.jans.fido2.service.DataMapperService;
import io.jans.fido2.service.KeyStoreCreator;
import io.jans.fido2.service.verifier.CommonVerifiers;
import io.jans.service.cdi.event.ApplicationInitialized;
import org.slf4j.Logger;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;

/**
 * @author Yuriy Movchan
 * @version May 08, 2020
 */
@ApplicationScoped
public class AttestationCertificateService {

	@Inject
	private Logger log;

    @Inject
    private AppConfiguration appConfiguration;

    @Inject
    private RpPolicyService rpPolicyService;

	@Inject
	private KeyStoreCreator keyStoreCreator;

	@Inject
	private CertificateService certificateService;

	@Inject
	private CommonVerifiers commonVerifiers;

	@Inject
	private MdsService mdsService;

	@Inject
	private LocalMdsService localMdsService;

    @Inject
    private DataMapperService dataMapperService;

	private static final String APPLE_WEBAUTHN_ROOT_CA_DISPLAY_NAME = "Apple_WebAuthn_Root_CA.pem";
	private static final String ATTESTATION_ROOT_CERTIFICATES = "attestationRootCertificates";
	private static final String METADATA_STATEMENT = "metadataStatement";
	private static final String DESCRIPTION = "description";

	private Map<String, X509Certificate> rootCertificatesMap;
	private String appleRootCaSubjectDn;

	public void init(@Observes @ApplicationInitialized(ApplicationScoped.class) Object init) {
        Fido2Configuration fido2Configuration = appConfiguration.getFido2Configuration();
        if (fido2Configuration == null) {
            return;
        }

        String authenticatorCertsFolder = appConfiguration.getFido2Configuration().getAuthenticatorCertsFolder();
        this.rootCertificatesMap = certificateService.getCertificatesMap(authenticatorCertsFolder);

        X509Certificate appleCert = certificateService.getCertificateByDisplayName(APPLE_WEBAUTHN_ROOT_CA_DISPLAY_NAME);
        if (appleCert != null) {
            this.appleRootCaSubjectDn = appleCert.getSubjectX500Principal().getName().toLowerCase();
            log.debug("Loaded Apple WebAuthn root CA subject DN from DB: {}", appleRootCaSubjectDn);
        } else {
            log.warn("Apple WebAuthn root CA certificate '{}' not found in DB", APPLE_WEBAUTHN_ROOT_CA_DISPLAY_NAME);
        }
	}

	public List<X509Certificate> getAppleRootCertificates() {
        return getRootCertificatesBySubjectDN(appleRootCaSubjectDn);
	}

	/**
	 * Whether the Apple WebAuthn root CA was loaded at startup. When false, Apple anonymous attestation
	 * cannot be validated — a condition that is otherwise only visible as a startup log warning. #14602
	 */
	public boolean isAppleRootCaPresent() {
		return appleRootCaSubjectDn != null;
	}

	public List<X509Certificate> getAttestationRootCertificates(JsonNode metadataNode,
			List<X509Certificate> attestationCertificates) {
		JsonNode metaDataStatement = null;
		// incase of u2f-fido2 attestation
		if ((metadataNode != null)) {
			if (metadataNode.has(ATTESTATION_ROOT_CERTIFICATES)) {
				metaDataStatement = metadataNode;
			} else if (metadataNode.has(METADATA_STATEMENT)) {
				try {
					metaDataStatement = dataMapperService.readTree(metadataNode.get(METADATA_STATEMENT).toPrettyString());
				} catch (IOException e) {
					log.error("Error parsing the metadata statement", e);
				}
			}
		}

		if (metadataNode == null || metaDataStatement == null
				|| !metaDataStatement.has(ATTESTATION_ROOT_CERTIFICATES)) {
			return certificateService.selectRootCertificates(rootCertificatesMap, attestationCertificates);
		}

		ArrayNode node = (ArrayNode) metaDataStatement.get(ATTESTATION_ROOT_CERTIFICATES);
		Iterator<JsonNode> iter = node.elements();
		List<String> x509certificates = new ArrayList<>();
		while (iter.hasNext()) {
			JsonNode certNode = iter.next();
			x509certificates.add(certNode.asText());
		}

		return certificateService.getCertificates(x509certificates);
	}

	public String getAttestationAuthenticatorName(AuthData authData, String origin) {
		JsonNode metadataForAuthenticator = getMetadataForAuthenticator(authData, origin);
		JsonNode metaDataStatement = null;
		if ((metadataForAuthenticator != null)) {
			if (metadataForAuthenticator.has(DESCRIPTION)) {
				metaDataStatement = metadataForAuthenticator;
			} else if (metadataForAuthenticator.has(METADATA_STATEMENT)) {
				try {
					metaDataStatement = dataMapperService.readTree(metadataForAuthenticator.get(METADATA_STATEMENT).toPrettyString());
				} catch (IOException e) {
					log.error("Error parsing the metadata statement", e);
				}
			}
		}
		if (metadataForAuthenticator == null || metaDataStatement == null
				|| !metaDataStatement.has(DESCRIPTION)) {
			return null;
		}
		return metaDataStatement.get(DESCRIPTION).asText();
	}
	/**
	 * CONF-19/22 gate: only the {@code enforced} attestation mode applies the stricter MDS trust rules
	 * (reject on metadata-fetch failure / blocked status). {@code disabled} and {@code monitor} retain
	 * the previous lenient behavior so existing deployments are unaffected.
	 */
	private boolean isAttestationEnforced(String origin) {
		return AttestationMode.ENFORCED.getValue()
				.equalsIgnoreCase(rpPolicyService.resolveAttestationMode(origin));
	}

	private JsonNode getMetadataForAuthenticator(AuthData authData, String origin) {
		String aaguid = Hex.encodeHexString(authData.getAaguid());
		Fido2Configuration fido2Configuration = appConfiguration.getFido2Configuration();
		JsonNode metadataForAuthenticator;
		if (fido2Configuration.isEnterpriseAttestation()) {
			AttestationMdsStatus.record(AttestationMdsStatus.DISABLED);
			metadataForAuthenticator = localMdsService.getAuthenticatorsMetadata(aaguid);
			if (metadataForAuthenticator == null) {
				metadataForAuthenticator = dataMapperService.createObjectNode();
			}
		} else {
			try {
				log.info("No Local metadata for authenticator {}. Checking for metadata MDS3 blob", aaguid);
				if (!fido2Configuration.isDisableMetadataService())
				{
					JsonNode metadata = mdsService.fetchMetadata(authData.getAaguid());
					commonVerifiers.verifyThatMetadataIsValid(metadata);
					metadataForAuthenticator = metadata;
					AttestationMdsStatus.record(AttestationMdsStatus.VERIFIED);
				}
				else
				{
					metadataForAuthenticator = dataMapperService.createObjectNode();
					log.debug("disableMetadataService has been configured as true");
					AttestationMdsStatus.record(AttestationMdsStatus.DISABLED);
				}
			} catch (Fido2RuntimeException ex) {
				log.warn("Failed to get metadata from Fido2 meta-data server: {}", ex.getMessage(), ex);
				AttestationMdsStatus.recordFailure(ex);
				if (isAttestationEnforced(origin)) {
					// CONF-22: in enforced mode a metadata-fetch/lookup failure must reject, not silently
					// fall back to empty metadata (which would let attestation succeed unverified).
					throw ex;
				}
				metadataForAuthenticator = dataMapperService.createObjectNode();
			}
		}
		return metadataForAuthenticator;
	}

	

	/**
	 * Called when a U2F attestation certificate carries no key identifier, so MDS lookup cannot run.
	 * In enforced mode with MDS enabled this must reject rather than fall back to installed roots.
	 */
	public JsonNode getMetadataForU2fAuthenticatorWithoutKeyIdentifier(String origin) {
		Fido2Configuration fido2Configuration = appConfiguration.getFido2Configuration();
		if (!fido2Configuration.isEnterpriseAttestation() && !fido2Configuration.isDisableMetadataService()
				&& isAttestationEnforced(origin)) {
			throw new Fido2RuntimeException("U2F attestation certificate has no key identifier for metadata lookup");
		}
		return null;
	}

	public JsonNode getMetadataForU2fAuthenticator(String attestationCertificateKeyIdentifiers, String origin) {

		Fido2Configuration fido2Configuration = appConfiguration.getFido2Configuration();
		JsonNode metadataForAuthenticator;
		if (fido2Configuration.isEnterpriseAttestation()) {
			AttestationMdsStatus.record(AttestationMdsStatus.DISABLED);
			metadataForAuthenticator = localMdsService.getAuthenticatorsMetadata(attestationCertificateKeyIdentifiers);
			if (metadataForAuthenticator == null) {
				metadataForAuthenticator = dataMapperService.createObjectNode();
			}
		} else {
			try {
				log.info("No Local metadata for authenticator {}. Checking for metadata MDS3 blob",
						attestationCertificateKeyIdentifiers);
				if (!fido2Configuration.isDisableMetadataService() ) {
					JsonNode metadata = mdsService.fetchMetadata(attestationCertificateKeyIdentifiers.getBytes());
					commonVerifiers.verifyThatMetadataIsValid(metadata);
					metadataForAuthenticator = metadata;
					AttestationMdsStatus.record(AttestationMdsStatus.VERIFIED);
				} else {
					metadataForAuthenticator = dataMapperService.createObjectNode();
					log.debug("disableMetadataService has been configured as true");
					AttestationMdsStatus.record(AttestationMdsStatus.DISABLED);
				}
			} catch (Fido2RuntimeException ex) {
				log.warn("Failed to get metadata from Fido2 meta-data server: {}", ex.getMessage(), ex);
				AttestationMdsStatus.recordFailure(ex);
				if (isAttestationEnforced(origin)) {
					// CONF-22: in enforced mode a metadata-fetch/lookup failure must reject, not silently
					// fall back to empty metadata (which would let attestation succeed unverified).
					throw ex;
				}
				metadataForAuthenticator = dataMapperService.createObjectNode();
			}
		}
		return metadataForAuthenticator;
	}

	
	public List<X509Certificate> getAttestationRootCertificates(AuthData authData, List<X509Certificate> attestationCertificates, String origin) {
		JsonNode metadataForAuthenticator = getMetadataForAuthenticator(authData, origin);
		return getAttestationRootCertificates(metadataForAuthenticator, attestationCertificates);
	}

	public X509TrustManager populateTrustManager(AuthData authData, List<X509Certificate> attestationCertificates, String origin) {
		String aaguid = Hex.encodeHexString(authData. getAaguid());
		List<X509Certificate> trustedCertificates = getAttestationRootCertificates(authData, attestationCertificates, origin);
		if ((trustedCertificates == null) || trustedCertificates.isEmpty()) {
			log.error("Failed to get trusted certificates");
			return null;
		}

		KeyStore keyStore = getCertificationKeyStore(aaguid, trustedCertificates);

		TrustManagerFactory trustManagerFactory = null;
		try {
			trustManagerFactory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
			trustManagerFactory.init(keyStore);
			TrustManager[] tms = trustManagerFactory.getTrustManagers();

			return (X509TrustManager) tms[0];
		} catch (NoSuchAlgorithmException | KeyStoreException e) {
			log.error("Failed to initialize trust manager", e);
			return null;
		}
	}

	/**
	 * Get root certificates by subjectDN
	 *
	 * @param subjectDN subjectDN
	 * @return List with certificates or empty
	 */
	public List<X509Certificate> getRootCertificatesBySubjectDN(String subjectDN) {
		if (rootCertificatesMap == null || rootCertificatesMap.isEmpty() || subjectDN == null || subjectDN.isEmpty()) {
			return Collections.emptyList();
		}
		List<X509Certificate> certificates = new ArrayList<>();
		rootCertificatesMap.forEach((s, x509Certificate) -> {
			if (s.equals(subjectDN)) {
				certificates.add(x509Certificate);
			}
		});
		return certificates;
	}

	private KeyStore getCertificationKeyStore(String aaguid, List<X509Certificate> certificates) {
		return keyStoreCreator.createKeyStore(aaguid, certificates);
	}
}