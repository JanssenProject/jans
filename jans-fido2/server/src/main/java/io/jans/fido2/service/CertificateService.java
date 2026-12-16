/*
 * Janssen Project software is available under the MIT License (2008). See http://opensource.org/licenses/MIT for full text.
 *
 * Copyright (c) 2020, Janssen Project
 */

package io.jans.fido2.service;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.Writer;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.NoSuchAlgorithmException;
import java.security.cert.CertPathValidator;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import io.jans.fido2.model.attestation.AttestationErrorResponseType;
import io.jans.fido2.model.error.ErrorResponseFactory;
import io.jans.service.document.store.model.Document;
import io.jans.service.document.store.service.DBDocumentService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import org.apache.commons.io.IOUtils;
import org.bouncycastle.openssl.jcajce.JcaPEMWriter;
import io.jans.fido2.exception.Fido2RuntimeException;
import org.slf4j.Logger;

/**
 * Utiltiy class for Certificate related operations
 * @author Yuriy Movchan
 * @version May 08, 2020
 */

@ApplicationScoped
public class CertificateService {

    private static final String X509_CERTIFICATE_TYPE = "X.509";

    @Inject
    private Logger log;

    @Inject
    private Base64Service base64Service;

    @Inject
    private ErrorResponseFactory errorResponseFactory;
    @Inject
    private DBDocumentService dbDocumentService;

    public X509Certificate getCertificate(String x509certificate) {
        return getCertificate(new ByteArrayInputStream(base64Service.decode(x509certificate)));

    }

    public X509Certificate getCertificate(InputStream is) {
        try {
        	X509Certificate certificate = (X509Certificate) CertificateFactory.getInstance(X509_CERTIFICATE_TYPE).generateCertificate(is);
        	certificate.checkValidity();
        	
        	return certificate;
        } catch (CertificateException e) {
        	
            throw errorResponseFactory.badRequestException(AttestationErrorResponseType.INVALID_CERTIFICATE, e.getMessage(), e);
        }
    }

    public List<X509Certificate> getCertificates(List<String> certificatePath, boolean checkValidaty) {
        final CertificateFactory cf;
        try {
            cf = CertificateFactory.getInstance(X509_CERTIFICATE_TYPE);
        } catch (CertificateException e) {
            throw new Fido2RuntimeException(e.getMessage(), e);
        }

        return certificatePath.parallelStream().map(x509certificate -> {
            try {
                return (X509Certificate) cf.generateCertificate(new ByteArrayInputStream(base64Service.decode(x509certificate)));
            } catch (CertificateException e) {
                throw new Fido2RuntimeException(e.getMessage(), e);
            }
        }).filter(c -> {
        	if (checkValidaty) {
	            try {
	                c.checkValidity();
	                return true;
	            } catch (CertificateException e) {
	                log.warn("Certificate not valid {}", c.getIssuerX500Principal().getName());
	                throw new Fido2RuntimeException("Certificate not valid", e);
	            }
        	}
            return true;
        }).collect(Collectors.toList());

    }

    public List<X509Certificate> getCertificates(List<String> certificatePath) {
    	return getCertificates(certificatePath, true);
    }

    public Map<String, X509Certificate> getCertificatesMap(String rootCertificatePath) {
    	List<X509Certificate> certificates = getCertificates(rootCertificatePath);
    	
    	Map<String, X509Certificate> certificatesMap = new HashMap<>(certificates.size());
    	for (X509Certificate certificate : certificates) {
            String subjectDn = certificate.getSubjectX500Principal().getName().toLowerCase();
    		
    		certificatesMap.put(subjectDn, certificate);
    	}
    	
    	return certificatesMap;
    }

    public List<X509Certificate> getCertificates(String rootCertificatePath) {
        ArrayList<X509Certificate> certificates = new ArrayList<>();
        List<Document> tocCertificatesDocuments = dbDocumentService.getDocumentsByFilePath(rootCertificatePath);
        for (Document certDB : tocCertificatesDocuments)
            certificates.add(getDocumentCertificate(certDB));

        return certificates;
    }

    public X509Certificate getCertificateByDisplayName(String displayName) {
        try {
            Document doc = dbDocumentService.getDocumentByDisplayName(displayName);
            if (doc == null || (doc.getDocument() == null && doc.getBinaryDocument() == null)) {
                return null;
            }
            return getDocumentCertificate(doc);
        } catch (Exception e) {
            log.error("Failed to load certificate with displayName {}", displayName, e);
            return null;
        }
    }

    private X509Certificate getDocumentCertificate(Document document) {
        if (document.getDocument() != null) {
            return getCertificate(document.getDocument());
        }
        return getCertificate(new ByteArrayInputStream(document.getBinaryDocument()));
    }

    public X509Certificate getCertificate(String certsFolder, String certFileName) {
        Path certFilePath = FileSystems.getDefault().getPath(certsFolder).resolve(certFileName);

        try (InputStream certFileReader = Files.newInputStream(certFilePath)) {
            return getCertificate(certFileReader);
        } catch (IOException ex) {
            log.error("Faield to load certificates from folder {} with name {}", certFilePath, certFileName, ex);
            throw new Fido2RuntimeException("Can't load authenticator certificate. Certificate doen't exist!");
		}
    }

	public List<X509Certificate> selectRootCertificates(Map<String, X509Certificate> trustChainCertificatesMap,
			List<X509Certificate> certificates) {

		List<X509Certificate> selecedCertificates = new ArrayList<>();
		for (X509Certificate certificate : certificates) {
            String issuerDn = certificate.getIssuerX500Principal().getName().toLowerCase();
            if (trustChainCertificatesMap.containsKey(issuerDn)) {
            	X509Certificate rootCert = trustChainCertificatesMap.get(issuerDn);
            	selecedCertificates.add(rootCert);
            }
		}

		return selecedCertificates;
	}

    public void saveCertificate(X509Certificate certificate) {
        try {
            Writer writer = IOUtils.buffer(new FileWriter(new File("/tmp/cert-" + certificate.getSerialNumber() + ".crt")));
            JcaPEMWriter pemWriter = new JcaPEMWriter(writer);
            try {
                pemWriter.writeObject(certificate);
                pemWriter.flush();
            } finally {
                IOUtils.closeQuietly(pemWriter);
            }
        } catch (IOException e) {
            throw new Fido2RuntimeException("Failed to write root certificate");
        }
    }

    public CertificateFactory instanceCertificateFactory(String type) throws CertificateException {
        return CertificateFactory.getInstance(type);
    }

    public CertificateFactory instanceCertificateFactoryX509() {
        try {
            return instanceCertificateFactory(X509_CERTIFICATE_TYPE);
        } catch (CertificateException e) {
            throw new Fido2RuntimeException("Failed to instance CertificateFactory X.509", e);
        }
    }

    public CertPathValidator instanceCertPathValidator(String algorithm) throws NoSuchAlgorithmException {
        return CertPathValidator.getInstance(algorithm);
    }

    public CertPathValidator instanceCertPathValidatorPKIX() {
        try {
            return instanceCertPathValidator("PKIX");
        } catch (NoSuchAlgorithmException e) {
            throw new Fido2RuntimeException("Failed to instance CertPathValidator using PKIX", e);
        }
    }
}
