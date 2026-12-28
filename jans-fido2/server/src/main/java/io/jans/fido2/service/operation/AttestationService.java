/*
 * Janssen Project software is available under the MIT License (2008). See http://opensource.org/licenses/MIT for full text.
 *
 * Copyright (c) 2020, Janssen Project
 */

package io.jans.fido2.service.operation;

import com.fasterxml.jackson.databind.JsonNode;
import io.jans.entry.PublicKeyCredentialHints;
import io.jans.entry.Transports;
import io.jans.fido2.ctap.AttestationConveyancePreference;
import io.jans.fido2.ctap.AuthenticatorAttachment;
import io.jans.fido2.ctap.CoseEC2Algorithm;
import io.jans.fido2.ctap.CoseRSAAlgorithm;
import io.jans.fido2.ctap.CoseEdDSAAlgorithm;
import io.jans.fido2.ctap.CoseMLDSAAlgorithm;
import io.jans.fido2.model.attestation.*;
import io.jans.fido2.model.auth.CredAndCounterData;
import io.jans.fido2.model.common.*;
import io.jans.fido2.model.conf.AppConfiguration;
import io.jans.fido2.model.conf.AttestationMode;
import io.jans.fido2.model.conf.RequestedParty;
import io.jans.fido2.model.error.ErrorResponseFactory;
import io.jans.fido2.model.telemetry.NativeClientTelemetry;
import io.jans.fido2.service.trust.AttestationTrustDiagnostics;
import io.jans.fido2.service.trust.NativeFailureDiagnostics;
import io.jans.fido2.service.Base64Service;
import io.jans.fido2.service.ChallengeGenerator;
import io.jans.fido2.service.CoseService;
import io.jans.fido2.service.RpPolicyService;
import io.jans.fido2.service.DataMapperService;
import io.jans.fido2.model.audit.LockAuditEvent;
import io.jans.fido2.service.audit.LockAuditEventCollector;
import io.jans.fido2.service.audit.trace.TraceEmitter;
import io.jans.fido2.service.audit.trace.TraceAttestationDetail;
import io.jans.fido2.service.mds.AttestationMdsStatus;
import io.jans.fido2.service.audit.trace.TraceCeremonyHook;
import io.jans.fido2.service.audit.trace.TraceRecordBuilder;
import io.jans.fido2.service.external.ExternalFido2Service;
import io.jans.fido2.service.external.context.ExternalFido2Context;
import io.jans.fido2.service.persist.RegistrationPersistenceService;
import io.jans.fido2.service.persist.UserSessionIdService;
import io.jans.fido2.service.util.CommonUtilService;
import io.jans.fido2.service.verifier.AttestationVerifier;
import io.jans.fido2.service.verifier.CommonVerifiers;
import io.jans.fido2.service.verifier.DomainVerifier;
import io.jans.fido2.service.verifier.SignatureVerifier;
import io.jans.orm.model.fido2.*;
import io.jans.service.net.NetworkService;
import io.jans.util.StringHelper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.ws.rs.core.Context;
import org.slf4j.Logger;

import java.io.IOException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;


/**
 * Core offering by the FIDO2 server, attestation is invoked upon enrollment
 *
 * @author Yuriy Movchan
 * @version May 08, 2020
 */
@ApplicationScoped
public class AttestationService {

	private static final SecureRandom RANDOM = new SecureRandom();

	@Inject
	private Logger log;

	@Inject
	private AppConfiguration appConfiguration;

	@Inject
	private RegistrationPersistenceService registrationPersistenceService;

	@Inject
	private AttestationVerifier attestationVerifier;

	@Inject
	private UserSessionIdService userSessionIdService;

	@Inject
	private DomainVerifier domainVerifier;

	@Inject
	private ChallengeGenerator challengeGenerator;

	@Inject
	private CommonVerifiers commonVerifiers;

	@Inject
	private DataMapperService dataMapperService;

	@Inject
	private CoseService coseService;

	@Inject
	private RpPolicyService rpPolicyService;

	@Inject
	private SignatureVerifier signatureVerifier;

	@Inject
	private Base64Service base64Service;

    @Inject
    private ExternalFido2Service externalFido2InterceptionService;

	@Inject
    private ErrorResponseFactory errorResponseFactory;

	@Inject
    private NetworkService networkService;

	@Inject
	private io.jans.fido2.service.shared.MetricService metricService;

	@Inject
	private LockAuditEventCollector lockAuditEventCollector;

	@Inject
	private TraceEmitter traceEmitter;

	// @Context is only honoured for JAX-RS components; this is a plain CDI bean,
	// so the request has to come from the CDI built-in request-scoped bean instead.
	// Only valid on the request thread - never dereference it from an async task.
	@Inject
	private HttpServletRequest httpRequest;
	@Context
	private HttpServletResponse httpResponse;

    /*
     * Requires mandatory parameters: username, displayName, attestation Support non
     * mandatory parameters: authenticatorSelection, origin, extensions,
     * timeout
     */
    public PublicKeyCredentialCreationOptions options(AttestationOptions attestationOptions) {

        if (log.isDebugEnabled()) {
            log.debug("Attestation options {}", CommonUtilService.toJsonNode(attestationOptions));
        }

        // Start timing for metrics collection
        long startTime = System.currentTimeMillis();

        // Apply external custom scripts
        ExternalFido2Context externalFido2InterceptionContext = new ExternalFido2Context(CommonUtilService.toJsonNode(attestationOptions), httpRequest, httpResponse);
        requireExtensionAllowed(externalFido2InterceptionService.registerAttestationStart(CommonUtilService.toJsonNode(attestationOptions), externalFido2InterceptionContext));

        // Verify request parameters
        commonVerifiers.verifyAttestationOptions(attestationOptions);

		// Create result object
		PublicKeyCredentialCreationOptions credentialCreationOptions = new PublicKeyCredentialCreationOptions();
		

		// Generate and put challenge
		String challenge = challengeGenerator.getAttestationChallenge();
		credentialCreationOptions.setChallenge(challenge);
		log.debug("Put challenge {}", challenge);

		// Put pubKeyCredParams
		Set<PublicKeyCredentialParameters> pubKeyCredParams = preparePublicKeyCredentialSelection();
		credentialCreationOptions.setPubKeyCredParams(pubKeyCredParams);
		pubKeyCredParams.stream().forEach(ele -> log.debug("Put pubKeyCredParam {}", ele));

		// Put RP
		String origin = commonVerifiers.verifyRpDomain(attestationOptions.getOrigin(), appConfiguration.getIssuer(), appConfiguration.getFido2Configuration().getRequestedParties());
		RelyingParty relyingParty = createRpDomain(origin);
		log.debug("Relying Party: {}", relyingParty);

		if (relyingParty != null) {
			credentialCreationOptions.setRp(relyingParty);
			log.debug("Put rp {}", relyingParty);
		}

		// Put user
		String userId = generateUserId();
		User user = User.createUser(userId, attestationOptions.getUsername(), attestationOptions.getDisplayName());
		credentialCreationOptions.setUser(user);
		log.debug("Put user {}", user);

		// Put excludeCredentials
		
		Set<PublicKeyCredentialDescriptor> excludedCredentials = prepareExcludeCredentials(origin, attestationOptions.getUsername());
		credentialCreationOptions.setExcludeCredentials(excludedCredentials);
		excludedCredentials.stream().forEach(ele -> log.debug("Put excludeCredentials {}", ele));
		
		
		//set hints - client-device, security key, hybrid
		List<String> hints = appConfiguration.getFido2Configuration().getHints();
		
		credentialCreationOptions.setHints(new HashSet<>(hints));

		// authenticatorSelection may also be set in attestation options, especially for platform authenticators
		prepareAuthenticatorSelection( credentialCreationOptions,attestationOptions) ;
		
		prepareAttestation(credentialCreationOptions, origin);
		
		
		// Copy extensions
		if (attestationOptions.getExtensions() != null) {
			credentialCreationOptions.setExtensions(attestationOptions.getExtensions());

			if (log.isDebugEnabled()) {
				log.debug("Put extensions {}", attestationOptions.getExtensions());
			}
		}
		
		// Store request in DB
		Fido2RegistrationData entity = new Fido2RegistrationData();
		entity.setUsername(attestationOptions.getUsername());
		entity.setUserId(userId);
		entity.setChallenge(challenge);
		entity.setOrigin(origin);
		entity.setStatus(Fido2RegistrationStatus.pending);
		entity.setRpId(origin);
		
		if(credentialCreationOptions.getAuthenticatorSelection()!=null && credentialCreationOptions.getAuthenticatorSelection().getAuthenticatorAttachment() != null)
		{
			entity.setAuthentictatorAttachment(credentialCreationOptions.getAuthenticatorSelection().getAuthenticatorAttachment().getAttachment());
		}

		// Store original requests
		entity.setAttestationRequest(CommonUtilService.toJsonNode(attestationOptions).toString());

		Fido2RegistrationEntry registrationEntry = registrationPersistenceService.buildFido2RegistrationEntry(entity);
		if (attestationOptions.getSessionId() != null) {
			registrationEntry.setSessionStateId(attestationOptions.getSessionId());
		}

		// Set expiration
		int unfinishedRequestExpiration = appConfiguration.getFido2Configuration().getUnfinishedRequestExpiration();
        registrationEntry.setExpiration(unfinishedRequestExpiration);

		registrationPersistenceService.save(registrationEntry);

		log.debug("Saved in DB");

		externalFido2InterceptionContext.addToContext(registrationEntry, null);
		requireExtensionAllowed(externalFido2InterceptionService.registerAttestationFinish(CommonUtilService.toJsonNode(attestationOptions), externalFido2InterceptionContext));

		// Record metrics for registration attempt
		try {
			metricService.recordPasskeyRegistrationAttempt(attestationOptions.getUsername(), httpRequest, startTime,
					attestationOptions.getTelemetry());
		} catch (Exception e) {
			log.debug("Failed to record registration attempt metrics", e);
		}

		log.debug("Returning from options: {}", credentialCreationOptions);
		// FIDO2 conformance requires the success envelope on the options response.
		credentialCreationOptions.setStatus("ok");
		credentialCreationOptions.setErrorMessage("");


		return credentialCreationOptions;
	}

	public AttestationOrAssertionResponse verify(AttestationResult attestationResult) {
		if (log.isDebugEnabled()) {
			log.debug("Attestation verify {}", CommonUtilService.toJsonNode(attestationResult));
		}

		// Each ceremony starts with no MDS outcome, so a failure before verification cannot report a previous one.
		AttestationMdsStatus.clear();
		// Start timing for metrics collection
		long startTime = System.currentTimeMillis();
		String username = null;
		String authenticatorType = null;
		// Declared outside the try so the failure path can report whichever registration it was
		// working against. Stays null for failures raised before the challenge resolves to an entry.
		Fido2RegistrationData registrationData = null;
		// registrationData.setStatus(registered) is set well before registrationPersistenceService
		// .update() actually persists it — anything thrown in between would let the catch block treat
		// an unpersisted in-memory status as proof of persistence. This flag is set only once update()
		// itself has returned, so it — not the in-memory status — is what the audit outcome trusts.
		boolean persistedAsRegistered = false;
		// Session of this ceremony, kept for the TRACE record: the success path clears it from the entry.
		String traceSessionId = null;
		TraceAttestationDetail traceAttestation = null;

		try {
        // Apply external custom scripts
        ExternalFido2Context externalFido2InterceptionContext = new ExternalFido2Context(CommonUtilService.toJsonNode(attestationResult), httpRequest, httpResponse);
        requireExtensionAllowed(externalFido2InterceptionService.verifyAttestationStart(CommonUtilService.toJsonNode(attestationResult), externalFido2InterceptionContext));

       
		// Verify if there are mandatory request parameters
		commonVerifiers.verifyBasicAttestationResultRequest(attestationResult);
		commonVerifiers.verifyAssertionType(attestationResult.getType());

		// Verify client data
		JsonNode clientDataJSONNode = commonVerifiers.verifyClientJSON(attestationResult.getResponse().getClientDataJSON());
		// FIDO2 conformance: registration clientData.type must be exactly "webauthn.create".
		commonVerifiers.verifyClientJSONTypeIsCreate(clientDataJSONNode);


		// Get challenge
		String challenge = commonVerifiers.getChallenge(clientDataJSONNode);

		// Find registration entry
		Fido2RegistrationEntry registrationEntry = registrationPersistenceService.findByChallenge(challenge)
				.parallelStream().findAny().orElseThrow(() ->
					errorResponseFactory.badRequestException(AttestationErrorResponseType.INVALID_CHALLENGE, String.format("Can't find associated attestation request by challenge '%s'", challenge)));
		registrationData = registrationEntry.getRegistrationData();
		// Captured now, before any step that can fail: the success path clears the session from the entry.
		traceSessionId = registrationEntry.getSessionStateId();

		// Set username for metrics
		username = registrationData.getUsername();

		verifyRegistrationCeremonyIsStillOpen(registrationEntry);

		// Verify domain
		domainVerifier.verifyDomain(registrationData.getOrigin(), clientDataJSONNode);

		// Verify authenticator attestation response
		CredAndCounterData attestationData = attestationVerifier.verifyAuthenticatorAttestationResponse(attestationResult.getResponse(),
				registrationData);

		traceAttestation = new TraceAttestationDetail(registrationData.getAttestationType(),
				attestationData.getAaguid(), attestationData.getMdsStatus());
		verifyCredentialAlgorithmIsOffered(attestationData);

		registrationPersistenceService.storeCosePublicKey(registrationEntry, attestationData.getCosePublicKey());
		registrationData.setSignatureAlgorithm(attestationData.getSignatureAlgorithm());
		registrationData.setCounter(attestationData.getCounters());

		String keyId = commonVerifiers.verifyCredentialId(attestationData, attestationResult);

		registrationData.setPublicKeyId(keyId);
		registrationData.setType(PublicKeyCredentialType.PUBLIC_KEY.getKeyName());
		registrationData.setAttestationType(attestationData.getAttestationType());
		
		
		// ----- testing
		HashSet<String> tempTransports = new HashSet<>(
				Arrays.asList(attestationResult.getResponse().getTransports()));
		// in somecases only USB is shows up in transport
		if (tempTransports.contains(Transports.USB.getValue()) || tempTransports.contains(Transports.NFC.getValue())
				|| tempTransports.contains(Transports.BLE.getValue())) {
			tempTransports.add(Transports.USB.getValue());
			tempTransports.add(Transports.NFC.getValue());
			tempTransports.add(Transports.BLE.getValue());
		}

		String[] transports = tempTransports.toArray(new String[0]);

		registrationData.setTransports(transports);
		// --------- testing

		// all flags being set
		registrationData.setBackupEligibilityFlag(attestationData.getBackupEligibilityFlag());
		registrationData.setBackupStateFlag(attestationData.getBackupStateFlag());
		registrationData.setAttestedCredentialDataFlag(attestationData.isAttestedCredentialDataFlag());
		registrationData.setUserPresentFlag(attestationData.isUserPresentFlag());
		registrationData.setUserVerifiedFlag(attestationData.isUserVerifiedFlag());

		registrationData.setStatus(Fido2RegistrationStatus.registered);
		
		if(attestationResult.getAuthentictatorAttachment() == null)
		{
			
			if (log.isDebugEnabled()) {
				log.debug("Transports : {}", Arrays.toString(attestationResult.getResponse().getTransports()));
			}
			// look inside transports
			
			if(tempTransports.contains(Transports.INTERNAL.getValue()))
			{
				registrationData.setAuthentictatorAttachment( AuthenticatorAttachment.PLATFORM.getAttachment());
			}
			else
			{
				registrationData.setAuthentictatorAttachment(AuthenticatorAttachment.CROSS_PLATFORM.getAttachment());
			}
			
		}
		else
		{
			registrationData.setAuthentictatorAttachment(attestationResult.getAuthentictatorAttachment());
		}

		// Store original response
		registrationData.setAttestationResponse(CommonUtilService.toJsonNode(attestationResult).toString());

		// Set actual counter value. Note: Fido2 not update initial value in
		// Fido2RegistrationData to minimize DB updates
		registrationData.setCounter(registrationEntry.getCounter());
        registrationEntry.setPublicKeyId(registrationData.getPublicKeyId());

        int publicKeyIdHash = registrationPersistenceService.getPublicKeyIdHash(registrationData.getPublicKeyId());
        registrationEntry.setPublicKeyIdHash(publicKeyIdHash);

        // Get sessionId before cleaning it from registration entry
        String sessionStateId = registrationEntry.getSessionStateId();
        registrationEntry.setSessionStateId(null);

        
        registrationEntry.clearExpiration();
        

		registrationPersistenceService.update(registrationEntry);
		persistedAsRegistered = true;

		// If sessionStateId is not empty update session
        if (StringHelper.isNotEmpty(sessionStateId)) {
            log.debug("There is session id. Setting session id attributes");

            userSessionIdService.updateUserSessionIdOnFinishRequest(sessionStateId, registrationEntry.getUserInum(), registrationEntry);
        }


		PublicKeyCredentialDescriptor credentialDescriptor = new PublicKeyCredentialDescriptor("public-key",registrationData.getTransports(),
				registrationData.getPublicKeyId());
		
		// Create result object
        AttestationOrAssertionResponse attestationResultResponse = new AttestationOrAssertionResponse(
				credentialDescriptor, "ok", "", registrationData.getUsername(),
				registrationData.getAuthentictatorAttachment(), String.valueOf(registrationData.isUserPresentFlag()), true,
				registrationData.getBackupStateFlag(), registrationData.getBackupEligibilityFlag(),
				registrationData.getType(), true, "level", "aaguid", "authenticatorName", registrationData.getOrigin(),
				"hint", registrationData.getChallenge(), registrationData.getRpId(), null, Long.valueOf(9000), null);
        

		externalFido2InterceptionContext.addToContext(registrationEntry, null);
		externalFido2InterceptionService.verifyAttestationFinish(CommonUtilService.toJsonNode(attestationResult), externalFido2InterceptionContext);

		// Set authenticator type for metrics
		authenticatorType = registrationData.getAuthentictatorAttachment();
		
		// Record metrics for successful registration
		recordRegistrationSuccessMetrics(username, httpRequest, startTime, authenticatorType, attestationResult.getTelemetry());

		lockAuditEventCollector.collect(buildRegistrationAuditEvent(username, registrationData, authenticatorType, null));
		TraceCeremonyHook.emit(traceEmitter, log, TraceRecordBuilder.CeremonyType.REGISTRATION, null, traceSessionId, registrationData,
				traceAttestation);

		return attestationResultResponse;

		} catch (Exception e) {
			// Record metrics for failed registration
			recordRegistrationFailureMetrics(username, httpRequest, startTime, e, authenticatorType,
					attestationResult != null ? attestationResult.getTelemetry() : null);

			// A failure here can still mean the registration was already committed as `registered`
			// (e.g. an external interception script throwing after persistence, at line ~409 above,
			// which runs after the persistence update at line ~386) — an audit DENY must not
			// contradict what was actually persisted, so the event reports what happened, not what
			// this catch block assumes happened. Trusts persistedAsRegistered, not the in-memory
			// registrationData.getStatus(), since that field is set well before the persistence call
			// actually runs and would otherwise assume persistence succeeded just because a later step
			// happened to set it in memory first.
			Exception auditFailure = persistedAsRegistered ? null : e;
			lockAuditEventCollector.collect(buildRegistrationAuditEvent(username, registrationData, authenticatorType, auditFailure));
			TraceCeremonyHook.emit(traceEmitter, log, TraceRecordBuilder.CeremonyType.REGISTRATION, auditFailure, traceSessionId, registrationData,
				traceAttestation != null ? traceAttestation : partialAttestationDetail(registrationData));

			// Re-throw the original exception
			throw e;
		}
	}

	/**
	 * Maps a registration outcome onto the Lock Server audit-event wire shape. Package-visible so a
	 * test can drive it directly without standing up {@code verify()}'s full dependency graph.
	 * <p>
	 * {@code registrationData} is {@code null} for a failure raised before the registration entry is
	 * looked up (e.g. an invalid challenge) — those have nothing beyond {@code username} (itself
	 * possibly still {@code null}) and the exception. A failure raised *after* the lookup carries the
	 * same {@code registrationData} the eventual success path would have used, so its rpId/origin
	 * context is preserved rather than discarded. {@code failure} is {@code null} both for a genuine
	 * success and for the "already committed as registered" case above — both are represented as
	 * ALLOW, since both are what actually happened. Only the exception's class name is recorded, not
	 * its message: several failure paths in this method embed identifying detail (challenge, username)
	 * in the message text, and an audit trail is the wrong place to duplicate that beyond what
	 * {@code principalId} already carries.
	 */
	LockAuditEvent buildRegistrationAuditEvent(String username, Fido2RegistrationData registrationData, String authenticatorType, Exception failure) {
		LockAuditEvent event = new LockAuditEvent();
		event.setEventTime(new Date());
		event.setService("fido2");
		event.setEventType("fido2_registration");
		event.setAction("register");
		event.setPrincipalId(username);

		Map<String, String> context = new HashMap<>();
		if (registrationData != null) {
			if (registrationData.getRpId() != null) {
				context.put("rpId", registrationData.getRpId());
			}
			if (registrationData.getOrigin() != null) {
				context.put("origin", registrationData.getOrigin());
			}
			if (registrationData.getPublicKeyId() != null) {
				context.put("credentialId", registrationData.getPublicKeyId());
			}
			if (registrationData.getAttestationType() != null) {
				context.put("attestationType", registrationData.getAttestationType());
			}
		}
		if (authenticatorType != null) {
			context.put("authenticatorAttachment", authenticatorType);
		}

		if (failure == null) {
			event.setSeverityLevel("info");
			event.setDecisionResult("ALLOW");
		} else {
			event.setSeverityLevel("warning");
			event.setDecisionResult("DENY");
			context.put("failureReason", failure.getClass().getSimpleName());
		}
		event.setContextInformation(context);

		return event;
	}

	private void prepareAuthenticatorSelection(PublicKeyCredentialCreationOptions credentialCreationOptions,
			AttestationOptions attestationOptions) {

		// set hints - client-device, security key, hybrid
		List<String> hints = appConfiguration.getFido2Configuration().getHints();
		if (log.isDebugEnabled()) {
			log.debug("hints {} : {}", hints, hints.contains(PublicKeyCredentialHints.CLIENT_DEVICE.getValue()));
		}

		if (attestationOptions.getAuthenticatorSelection() != null)
		{
			credentialCreationOptions.setAuthenticatorSelection(attestationOptions.getAuthenticatorSelection());
		}
		else
		{
			credentialCreationOptions.setAuthenticatorSelection(new AuthenticatorSelection());
			// only platform
			if (hints.contains(PublicKeyCredentialHints.CLIENT_DEVICE.getValue()) && hints.size() == 1) {
				

				log.debug("platform ");
				credentialCreationOptions.getAuthenticatorSelection()
						.setAuthenticatorAttachment(AuthenticatorAttachment.PLATFORM);
				credentialCreationOptions.getAuthenticatorSelection().setUserVerification(UserVerification.preferred);
				credentialCreationOptions.getAuthenticatorSelection().setRequireResidentKey(true);
				credentialCreationOptions.getAuthenticatorSelection().setResidentKey(UserVerification.preferred);

			} 
			// only cross platform
			else if (!hints.isEmpty() && !hints.contains(PublicKeyCredentialHints.CLIENT_DEVICE.getValue()))
			{
				log.debug("cross platform ");
				credentialCreationOptions.getAuthenticatorSelection()
						.setAuthenticatorAttachment(AuthenticatorAttachment.CROSS_PLATFORM);
				credentialCreationOptions.getAuthenticatorSelection().setUserVerification(UserVerification.required);
				credentialCreationOptions.getAuthenticatorSelection().setRequireResidentKey(false);
			}
			else {
				// both platform and cross platform are a possiblity
				log.debug("both platform and cross platform are a possiblity");
				// Set defaults allowing either platform or cross-platform attachment
				// setting platform means, we show platform first
				credentialCreationOptions.getAuthenticatorSelection()
						.setAuthenticatorAttachment(AuthenticatorAttachment.CROSS_PLATFORM);
				credentialCreationOptions.getAuthenticatorSelection().setUserVerification(UserVerification.preferred);
				credentialCreationOptions.getAuthenticatorSelection().setRequireResidentKey(false);

			}
			if (log.isDebugEnabled()) {
				log.debug("Put authenticatorSelection {}", credentialCreationOptions.getAuthenticatorSelection());
			}
		}

	}

	private void prepareAttestation(PublicKeyCredentialCreationOptions credentialCreationOptions, String origin) {
		
		List<String> hints = appConfiguration.getFido2Configuration().getHints();
		
		// set attestation - enterprise, none, direct
				boolean enterpriseAttestation = appConfiguration.getFido2Configuration().isEnterpriseAttestation();
				if (enterpriseAttestation)
				{
					credentialCreationOptions.setAttestation(AttestationConveyancePreference.enterprise);
				}
				// only platform authn, no other types of authenticators are allowed
				else if(hints.contains(PublicKeyCredentialHints.CLIENT_DEVICE.getValue()) && hints.size()== 1)
				{
					credentialCreationOptions.setAttestation(AttestationConveyancePreference.none);
				}
				else if (AttestationMode.DISABLED.getValue()
						.equals(rpPolicyService.resolveAttestationMode(origin)))
				{
					credentialCreationOptions.setAttestation(AttestationConveyancePreference.none);
				}
				
				// the priority of this check is last
				else if(hints.contains(PublicKeyCredentialHints.SECURITY_KEY.getValue()) || hints.contains(PublicKeyCredentialHints.HYBRID.getValue()))
				{
					credentialCreationOptions.setAttestation(AttestationConveyancePreference.direct);
				}
				// default: request direct attestation
				else
				{
					credentialCreationOptions.setAttestation(AttestationConveyancePreference.direct);
				}
				
				if (log.isDebugEnabled()) {
					log.debug("Put attestation {}", credentialCreationOptions.getAttestation());
				}

	}
	
	
	private static final int[] DEFAULT_ADVERTISED_ALGORITHMS = { CoseRSAAlgorithm.RS256.getNumericValue(),
			CoseEC2Algorithm.ES256.getNumericValue(), CoseEdDSAAlgorithm.EdDSA.getNumericValue() };

	// A failed enabled extension is replaced by a dummy that returns false, so false must block the ceremony
	private void requireExtensionAllowed(boolean allowed) {
		if (!allowed) {
			throw errorResponseFactory.forbiddenException();
		}
	}

	/**
	 * A challenge stays on the entry after a successful registration, so completion must be limited to
	 * a still-pending, unexpired ceremony; otherwise a historical challenge could replace the stored key.
	 */
	private void verifyRegistrationCeremonyIsStillOpen(Fido2RegistrationEntry registrationEntry) {
		if (registrationEntry.getRegistrationStatus() != Fido2RegistrationStatus.pending) {
			throw errorResponseFactory.badRequestException(AttestationErrorResponseType.INVALID_CHALLENGE,
					"Registration ceremony is no longer open");
		}

		Date issuedAt = registrationEntry.getCreationDate();
		if (issuedAt == null) {
			return;
		}

		int unfinishedRequestExpiration = appConfiguration.getFido2Configuration().getUnfinishedRequestExpiration();
		if (System.currentTimeMillis() - issuedAt.getTime() > unfinishedRequestExpiration * 1000L) {
			throw errorResponseFactory.badRequestException(AttestationErrorResponseType.INVALID_CHALLENGE,
					"Registration ceremony has expired");
		}
	}

	/**
	 * Attestation facts known when verification rejected: the format is set before any processor runs, and the
	 * AAGUID and MDS outcome are recorded as they are parsed or looked up. Null when none is known. {@code data}
	 * is null when the challenge matched no registration entry.
	 */
	private static TraceAttestationDetail partialAttestationDetail(Fido2RegistrationData data) {
		String format = data != null ? data.getAttestationType() : null;
		String aaguid = AttestationMdsStatus.currentAaguid();
		String mdsStatus = AttestationMdsStatus.current();
		if (format == null && aaguid == null && mdsStatus == null) {
			return null;
		}
		return new TraceAttestationDetail(format, aaguid, mdsStatus);
	}

	/**
	 * The credential key algorithm must be one this server offered in pubKeyCredParams.
	 */
	private void verifyCredentialAlgorithmIsOffered(CredAndCounterData attestationData) {
		byte[] cosePublicKey = attestationData.getCosePublicKey();
		if (cosePublicKey == null || cosePublicKey.length == 0) {
			return;
		}

		int credentialAlgorithm;
		try {
			JsonNode coseKey = dataMapperService.cborReadTree(cosePublicKey);
			if (coseKey == null || !coseKey.hasNonNull("3")) {
				throw errorResponseFactory.invalidRequest("Credential public key has no algorithm");
			}
			credentialAlgorithm = coseKey.get("3").asInt();
		} catch (IOException e) {
			throw errorResponseFactory.invalidRequest("Unable to parse credential public key");
		}

		final int algorithm = credentialAlgorithm;
		boolean offered = preparePublicKeyCredentialSelection().stream()
				.anyMatch(param -> param.getAlg() == algorithm);
		if (!offered) {
			throw errorResponseFactory.invalidRequest("Credential algorithm " + credentialAlgorithm + " is not allowed");
		}
	}

	// Package-private so the advertised-set derivation can be tested without standing up options().
	Set<PublicKeyCredentialParameters> preparePublicKeyCredentialSelection() {
		List<String> enabledFidoAlgorithms = appConfiguration.getFido2Configuration().getEnabledFidoAlgorithms();

		Set<PublicKeyCredentialParameters> credentialParametersSets = new HashSet<>();
		if ((enabledFidoAlgorithms == null) || enabledFidoAlgorithms.isEmpty()) {
			addDefaultAlgorithms(credentialParametersSets);
		} else {
			addFirstSupportedAlgorithm(credentialParametersSets, enabledFidoAlgorithms, AttestationService::resolveRsaNumericValue);
			addFirstSupportedAlgorithm(credentialParametersSets, enabledFidoAlgorithms, AttestationService::resolveEc2NumericValue);
			addFirstSupportedAlgorithm(credentialParametersSets, enabledFidoAlgorithms, AttestationService::resolveEdDsaNumericValue);
			addFirstSupportedAlgorithm(credentialParametersSets, enabledFidoAlgorithms, AttestationService::resolveMlDsaNumericValue);

			if (credentialParametersSets.isEmpty()) {
				// Advertising nothing lets the client fall back to its own defaults, which is a worse
				// failure than ignoring the configuration, so say so loudly and advertise the defaults.
				log.error("None of the configured enabledFidoAlgorithms {} can be completed by this server; "
						+ "advertising the default algorithms instead", enabledFidoAlgorithms);
				addDefaultAlgorithms(credentialParametersSets);
			}
		}

		return credentialParametersSets;
	}

	private void addDefaultAlgorithms(Set<PublicKeyCredentialParameters> credentialParametersSets) {
		// Default requested credential types: RS256, ES256, EdDSA
		for (int algorithm : DEFAULT_ADVERTISED_ALGORITHMS) {
			if (isFullySupported(algorithm)) {
				credentialParametersSets.add(PublicKeyCredentialParameters.createPublicKeyCredentialParameters(algorithm));
			} else {
				log.warn("Default algorithm {} is not supported by this deployment and will not be advertised",
						algorithm);
			}
		}
	}

	/**
	 * An algorithm is advertisable only when this server can complete a registration with it end to end:
	 * decode the credential public key and verify a signature made with it. Deriving the advertised set
	 * this way rather than from a literal list is what stops us offering an algorithm in
	 * pubKeyCredParams that fails later in the ceremony - including on the FIPS build, whose provider
	 * supports strictly less than the standard one.
	 */
	private boolean isFullySupported(int algorithm) {
		return coseService.isDecodable(algorithm) && signatureVerifier.isSupported(algorithm);
	}

	/**
	 * Resolves an algorithm name to its numeric COSE value, or {@code null} when the name is not a
	 * member of the targeted COSE algorithm family.
	 */
	@FunctionalInterface
	private interface AlgorithmNumericResolver {
		Integer resolve(String algorithmName);
	}

	/**
	 * Add the credential parameter for the first enabled algorithm name that resolves to a known
	 * numeric COSE value via the given resolver and that this server can actually complete a
	 * registration with. Names that resolve but are not supported are logged and skipped.
	 */
	private void addFirstSupportedAlgorithm(Set<PublicKeyCredentialParameters> credentialParametersSets,
			List<String> enabledFidoAlgorithms, AlgorithmNumericResolver numericValueResolver) {
		for (String enabledFidoAlgorithm : enabledFidoAlgorithms) {
			Integer numericValue = numericValueResolver.resolve(enabledFidoAlgorithm);
			if (numericValue == null) {
				continue;
			}
			if (!isFullySupported(numericValue)) {
				log.error("Configured algorithm {} is not supported by this server and will not be advertised",
						enabledFidoAlgorithm);
				continue;
			}
			credentialParametersSets.add(PublicKeyCredentialParameters.createPublicKeyCredentialParameters(numericValue));
			break;
		}
	}

	private static Integer resolveRsaNumericValue(String enabledFidoAlgorithm) {
		try {
			return CoseRSAAlgorithm.valueOf(enabledFidoAlgorithm).getNumericValue();
		} catch (IllegalArgumentException ex) {
			return null;
		}
	}

	private static Integer resolveEc2NumericValue(String enabledFidoAlgorithm) {
		try {
			return CoseEC2Algorithm.valueOf(enabledFidoAlgorithm).getNumericValue();
		} catch (IllegalArgumentException ex) {
			return null;
		}
	}

	private static Integer resolveMlDsaNumericValue(String enabledFidoAlgorithm) {
		CoseMLDSAAlgorithm algorithm = CoseMLDSAAlgorithm.fromName(enabledFidoAlgorithm);

		return (algorithm == null) ? null : algorithm.getNumericValue();
	}

	private static Integer resolveEdDsaNumericValue(String enabledFidoAlgorithm) {
		try {
			return CoseEdDSAAlgorithm.valueOf(enabledFidoAlgorithm).getNumericValue();
		} catch (IllegalArgumentException ex) {
			return null;
		}
	}

	public RelyingParty createRpDomain(String origin) {
		List<RequestedParty> requestedParties = appConfiguration.getFido2Configuration().getRequestedParties();
		
		if ((requestedParties == null) || requestedParties.isEmpty()) {
			// Add entry for default RP
			return RelyingParty.createRelyingParty(origin, appConfiguration.getIssuer());
		} else {
			for (RequestedParty requestedParty : requestedParties) {

				for (String domain : requestedParty.getOrigins()) {

					if (StringHelper.equalsIgnoreCase(origin, domain)) {
						// Add entry for supported RP
						return RelyingParty.createRelyingParty(origin, requestedParty.getId());
					}
				}
			}
		}

		return null;
	}

	public String generateUserId() {
		byte[] buffer = new byte[32];
		RANDOM.nextBytes(buffer);

		return base64Service.urlEncodeToString(buffer);
	}


	private Set<PublicKeyCredentialDescriptor> prepareExcludeCredentials(String origin, String username) {
		List<Fido2RegistrationEntry> existingRegistrations = registrationPersistenceService
				.findByRpRegisteredUserDevices(username, origin);
		return existingRegistrations.parallelStream()
				.filter(f -> StringHelper.isNotEmpty(f.getRegistrationData().getPublicKeyId()))
				.map(f -> new PublicKeyCredentialDescriptor("public-key",
						new String[] { Transports.USB.getValue(),Transports.BLE.getValue() ,Transports.NFC.getValue() ,Transports.INTERNAL.getValue(), Transports.HYBRID.getValue() },
						f.getRegistrationData().getPublicKeyId()))
				.collect(Collectors.toSet());
	}
	
	/**
	 * Record registration success metrics
	 */
	private void recordRegistrationSuccessMetrics(String username, HttpServletRequest httpRequest,
												  long startTime, String authenticatorType, NativeClientTelemetry telemetry) {
		try {
			metricService.recordPasskeyRegistrationSuccess(username, httpRequest, startTime, authenticatorType, telemetry);
		} catch (Exception e) {
			log.debug("Failed to record registration success metrics", e);
		}
	}

	/**
	 * Record registration failure metrics
	 */
	private void recordRegistrationFailureMetrics(String username, HttpServletRequest httpRequest,
												  long startTime, Exception error, String authenticatorType,
												  NativeClientTelemetry telemetry) {
		try {
			String message = error.getMessage() != null ? error.getMessage() : "Unknown error";

			// A trust, metadata or native-failure rejection is recorded under its diagnostic code
			// instead of the raw message, so rejections can be counted by cause rather than by wording.
			// Every other failure keeps its message untouched, and nothing here changes the response
			// the client receives.
			String diagnosticCode = AttestationTrustDiagnostics.resolveCode(error);
			String errorReason = message;
			String aaguid = null;
			if (diagnosticCode != null) {
				errorReason = diagnosticCode;
				aaguid = AttestationTrustDiagnostics.resolveAaguid(error);
				// The original message stays in the log, so the substitution loses no detail.
				log.debug("Attestation rejected for aaguid {} with diagnostic {}: {}", aaguid, diagnosticCode, message);
			} else {
				String nativeFailureCode = NativeFailureDiagnostics.resolveCode(error);
				if (nativeFailureCode != null) {
					errorReason = nativeFailureCode;
					log.debug("Attestation rejected with native-failure diagnostic {}: {}", nativeFailureCode, message);
				}
			}

			metricService.recordPasskeyRegistrationFailure(username, httpRequest, startTime, errorReason,
					authenticatorType, aaguid, telemetry);
		} catch (Exception metricsException) {
			log.debug("Failed to record registration failure metrics", metricsException);
		}
	}
	
}
