/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.server.attestation;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.commons.lang3.StringUtils;
import org.json.JSONArray;
import org.json.JSONObject;
import org.slf4j.Logger;

import io.jans.as.common.model.registration.Client;
import io.jans.as.model.attestation.AttestationConstants;
import io.jans.as.model.attestation.AttestationErrorResponseType;
import io.jans.as.model.attestation.AttestationPurpose;
import io.jans.as.model.attestation.AttestationReason;
import io.jans.as.model.attestation.AttestationStatus;
import io.jans.as.model.attestation.KeyBindingStrength;
import io.jans.as.model.configuration.AppConfiguration;
import io.jans.as.model.configuration.AttestationVerifierProfile;
import io.jans.as.model.exception.InvalidJwtException;
import io.jans.as.persistence.model.attestation.AttestationAssessment;
import io.jans.as.persistence.model.attestation.AttestationAssessmentAttributes;
import io.jans.as.persistence.model.attestation.AttestationChallenge;
import io.jans.as.server.auth.DpopService;
import io.jans.as.server.model.common.ExecutionContext;
import io.jans.as.server.service.ClientService;
import io.jans.as.server.service.external.ExternalAttestationService;
import io.jans.as.server.service.external.context.AttestationContext;
import io.jans.model.custom.script.conf.CustomScriptConfiguration;
import io.jans.service.CacheService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.WebApplicationException;

/**
 * Attestation endpoint logic (design §9): issues challenges and appraises evidence. The script only appraises policy;
 * core checks the challenge, the attested key, the verifier result under the server profile and the key
 * certification, combines {@code min(core, script)}, and commits the verdict in one SQL transaction together with the
 * fenced challenge transition and the authoritative state write-through (design §9.3c).
 */
@ApplicationScoped
public class AttestationService {

    public static final String ATTESTATION_PATH = "/attestation";
    public static final String CHALLENGE_PATH = "/attestation/challenge";

    @Inject
    private Logger log;

    @Inject
    private AppConfiguration appConfiguration;

    @Inject
    private AttestationStore store;

    @Inject
    private AttestationChallengeService challengeService;

    @Inject
    private KeyGenerationService keyGenerationService;

    @Inject
    private KeyAttestationStateService keyStateService;

    @Inject
    private AttestationResultVerifier resultVerifier;

    @Inject
    private CoreBindingEvaluator coreBindingEvaluator;

    @Inject
    private ExternalAttestationService externalAttestationService;

    @Inject
    private VerifierHttpClient verifierHttpClient;

    @Inject
    private ClientService clientService;

    @Inject
    private ClientKeyResolver clientKeyResolver;

    @Inject
    private DpopService dpopService;

    @Inject
    private CacheService cacheService;

    @Inject
    private AttestationEvidenceSink evidenceSink;

    private Clock clock = Clock.systemUTC();

    public boolean isAvailable() {
        return store.isTransactional();
    }

    public String attestationEndpoint() {
        return appConfiguration.getBaseEndpoint() + ATTESTATION_PATH;
    }

    public String challengeEndpoint() {
        return appConfiguration.getBaseEndpoint() + CHALLENGE_PATH;
    }

    public JSONObject createChallenge(JSONObject request, ExecutionContext executionContext) {
        final String jkt = parseAttestedKey(request.opt(AttestationConstants.ATTESTED_KEY));
        final String clientId = optString(request, AttestationConstants.CLIENT_ID);
        final Client client = clientId != null ? requireClient(clientId) : null;
        if (client != null && !clientKeyResolver.thumbprints(client).contains(jkt)) {
            throw AttestationException.badRequest(AttestationErrorResponseType.KEY_NOT_REGISTERED,
                    "The attested key is not a registered key of the client");
        }

        final String purposeValue = optString(request, AttestationConstants.PURPOSE);
        final AttestationPurpose purpose = purposeValue == null
                ? (clientId == null ? AttestationPurpose.ENROLL : AttestationPurpose.ISSUE)
                : AttestationPurpose.fromString(purposeValue);
        if (purpose == null) {
            throw AttestationException.badRequest(AttestationErrorResponseType.INVALID_REQUEST, "purpose must be enroll or issue");
        }

        AttestationChallenge challenge = challengeService.newChallenge(jkt, clientId, purpose);

        CustomScriptConfiguration script = externalAttestationService.findScriptForFormat(firstScriptFormat());
        AttestationContext context = newContext(executionContext, script, challenge, client, null, null);
        if (!externalAttestationService.executeCreateChallenge(script, context)) {
            throw AttestationException.badRequest(AttestationErrorResponseType.INVALID_REQUEST, "The challenge request was refused by policy");
        }
        challengeService.persist(challenge, keyGenerationService.next(jkt));

        JSONObject response = challengeJson(challenge);
        externalAttestationService.executeModifyChallengeResponse(script, response, context);
        return response;
    }

    public AttestationOutcome attest(JSONObject request, String dpopHeader, ExecutionContext executionContext) {
        final String challengeId = requireString(request, AttestationConstants.CHALLENGE_ID);
        final String evidenceFormat = requireString(request, AttestationConstants.EVIDENCE_FORMAT);
        final String evidence = evidenceAsString(request.opt(AttestationConstants.EVIDENCE));
        final String requestJkt = parseAttestedKey(request.opt(AttestationConstants.ATTESTED_KEY));
        final String clientId = optString(request, AttestationConstants.CLIENT_ID);

        if (!appConfiguration.getAttestationEvidenceFormatsSupported().contains(evidenceFormat)) {
            throw AttestationException.badRequest(AttestationErrorResponseType.UNSUPPORTED_EVIDENCE_FORMAT,
                    "evidence_format is not supported: " + evidenceFormat);
        }
        final CustomScriptConfiguration script = externalAttestationService.findScriptForFormat(evidenceFormat);
        if (script == null) {
            throw AttestationException.badRequest(AttestationErrorResponseType.UNSUPPORTED_EVIDENCE_FORMAT,
                    "No attestation script handles evidence_format " + evidenceFormat);
        }

        final ChallengeClaim claim = challengeService.claim(challengeId);
        if (!claim.isClaimed()) {
            throw invalidChallenge(claim, requestJkt, clientId, executionContext);
        }
        final AttestationChallenge challenge = claim.getChallenge();
        if (!StringUtils.equals(challenge.getClientId(), clientId)) {
            challengeService.release(challenge);
            throw AttestationException.badRequest(AttestationErrorResponseType.INVALID_REQUEST, "client_id does not match the challenge");
        }
        final Client client = clientId != null ? clientService.getClient(clientId) : null;
        if (clientId != null && client == null) {
            challengeService.release(challenge);
            throw AttestationException.badRequest(AttestationErrorResponseType.INVALID_CLIENT, "Unknown client_id");
        }

        final boolean supersedesEligible;
        try {
            supersedesEligible = isSupersedesEligible(client, dpopHeader, challenge.getJkt());
        } catch (WebApplicationException e) {
            challengeService.release(challenge);
            throw e;
        }
        final Appraisal appraisal = appraise(script, challenge, client, evidenceFormat, evidence, requestJkt, executionContext);
        final AttestationAssessment assessment = buildAssessment(challenge, clientId, evidenceFormat, evidence, appraisal, supersedesEligible);

        final boolean stateUpdated = commit(challenge, assessment, appraisal, supersedesEligible, requestJkt);

        if (!appraisal.status.isVerdict()) {
            JSONObject body = new JSONObject();
            body.put("error", AttestationErrorResponseType.VERIFIER_UNAVAILABLE.getParameter());
            body.put("error_description", "The platform verifier could not be reached; retry with the same challenge");
            body.put(AttestationConstants.ATTESTATION_ID, assessment.getId());
            body.put(AttestationConstants.STATUS, AttestationStatus.NONE.getValue());
            body.put(AttestationConstants.REASONS, new JSONArray(appraisal.reasons));
            return new AttestationOutcome(503, body, assessment, false);
        }

        JSONObject body = assessmentJson(assessment, appraisal.context.getEffectiveVerifierResult());
        externalAttestationService.executeModifyResponse(script, body, appraisal.context);
        return new AttestationOutcome(200, body, assessment, stateUpdated);
    }

    private Appraisal appraise(CustomScriptConfiguration script, AttestationChallenge challenge, Client client, String evidenceFormat,
                               String evidence, String requestJkt, ExecutionContext executionContext) {
        final AttestationContext context = newContext(executionContext, script, challenge, client, evidenceFormat, evidence);
        final Appraisal appraisal = new Appraisal(context);

        if (!AttestationUtil.constantTimeEquals(requestJkt, challenge.getJkt())) {
            appraisal.appraisedAt = clock.millis();
            appraisal.status = AttestationStatus.CONTRAINDICATED;
            appraisal.attestedJkt = requestJkt;
            appraisal.reasons.add(AttestationReason.KEY_MISMATCH);
            return appraisal;
        }

        ExternalAttestationService.VerifyOutcome outcome = externalAttestationService.executeVerifyEvidence(script, context);
        appraisal.appraisedAt = clock.millis();
        if (outcome == ExternalAttestationService.VerifyOutcome.VERIFIER_UNAVAILABLE) {
            return appraisal.none(AttestationReason.VERIFIER_UNAVAILABLE);
        }
        if (outcome == ExternalAttestationService.VerifyOutcome.SCRIPT_ERROR) {
            return appraisal.none(AttestationReason.NO_VERDICT);
        }

        AttestationStatus scriptStatus;
        if (outcome == ExternalAttestationService.VerifyOutcome.REJECTED) {
            scriptStatus = AttestationStatus.CONTRAINDICATED;
            appraisal.reasons.add(AttestationReason.SCRIPT_REJECTED);
        } else {
            scriptStatus = context.getResult().getStatus();
            if (scriptStatus == null || scriptStatus == AttestationStatus.NONE) {
                return appraisal.none(AttestationReason.NO_VERDICT);
            }
        }

        final AttestationVerifierProfile profile = context.getVerifierProfile();
        appraisal.profile = profile;
        final CoreBindingResult core;
        try {
            if (profile != null && !profile.getEvidenceFormats().isEmpty() && !profile.getEvidenceFormats().contains(evidenceFormat)) {
                core = CoreBindingResult.builder().reason(AttestationReason.UNTRUSTED_VERIFIER)
                        .detail("Profile does not cover evidence format " + evidenceFormat).build();
            } else {
                VerifiedResult verified = profile != null
                        ? resultVerifier.verify(profile, context.getEffectiveVerifierResult(), appraisal.appraisedAt) : null;
                core = coreBindingEvaluator.evaluate(profile, verified, context.getEvidenceJson(),
                        challenge.getAttributes().getNonce(), challenge.getJkt());
            }
        } catch (VerifierUnavailableException e) {
            log.debug("Verifier trust material unavailable: {}", e.getMessage());
            return appraisal.none(AttestationReason.VERIFIER_UNAVAILABLE);
        }

        appraisal.core = core;
        appraisal.status = AttestationStatus.min(core.getStatus(), scriptStatus);
        appraisal.attestedJkt = core.getAttestedJkt() != null ? core.getAttestedJkt() : challenge.getJkt();
        for (String reason : core.getReasons()) {
            appraisal.addReason(reason);
        }
        for (String reason : context.getResult().getReasons()) {
            appraisal.addReason(reason);
        }
        if (log.isDebugEnabled()) {
            log.debug("Attestation appraisal: core {}, script {}, final {}", core, scriptStatus, appraisal.status);
        }
        return appraisal;
    }

    private boolean commit(AttestationChallenge challenge, AttestationAssessment assessment, Appraisal appraisal,
                           boolean supersedesEligible, String requestJkt) {
        final long leaseEpoch = challenge.getAttributes().getLeaseEpoch();
        final String operationId = challenge.getAttributes().getOperationId();
        final boolean keyMismatch = appraisal.reasons.contains(AttestationReason.KEY_MISMATCH)
                || !StringUtils.equals(assessment.getJkt(), challenge.getJkt());
        final boolean writeThrough = supersedesEligible && appraisal.status.isVerdict() && !keyMismatch;

        try {
            return store.inTransaction(() -> {
                AttestationChallenge locked = store.findForUpdate(AttestationChallenge.class, challenge.getDn());
                String violation = challengeService.fenceViolation(locked, leaseEpoch);
                if (violation != null) {
                    throw new FencedException(violation);
                }

                assessment.getAttributes().setTraceRecordId(evidenceSink.stage(operationId, assessment));
                store.persist(assessment);
                boolean updated = writeThrough && keyStateService.overwriteIfNewer(assessment);
                challengeService.finish(locked, appraisal.status.isVerdict(), assessment.getId());
                return updated;
            });
        } catch (FencedException e) {
            log.debug("Appraisal of challenge {} was fenced: {}", challenge.getId(), e.getReason());
            AttestationChallenge fresh = AttestationReason.CHALLENGE_EXPIRED.equals(e.getReason())
                    ? newChallengeLike(challenge, requestJkt, challenge.getClientId(), null) : null;
            throw new AttestationException(400, AttestationErrorResponseType.INVALID_CHALLENGE,
                    "The challenge can no longer be completed by this request", e.getReason(), fresh);
        }
    }

    private AttestationAssessment buildAssessment(AttestationChallenge challenge, String clientId, String evidenceFormat,
                                                  String evidence, Appraisal appraisal, boolean supersedesEligible) {
        final long appraisedAt = appraisal.appraisedAt;
        final AttestationContext context = appraisal.context;

        AttestationAssessment assessment = new AttestationAssessment();
        assessment.setId(AttestationConstants.ATTESTATION_ID_PREFIX + AttestationUtil.randomBase64Url(24));
        assessment.setDn(store.assessmentDn(assessment.getId()));
        assessment.setClientId(clientId);
        assessment.setJkt(appraisal.attestedJkt);
        assessment.setStatus(appraisal.status.getValue());
        assessment.setAppraisedAt(new Date(appraisedAt));
        assessment.setDeletable(true);
        assessment.setExpirationDate(new Date(appraisedAt + appConfiguration.getAttestationRetentionSeconds() * 1000L));

        AttestationAssessmentAttributes attributes = assessment.getAttributes();
        long lifetime = appConfiguration.getAttestationAssessmentLifetimeSeconds();
        Integer scriptLifetime = context.getResult().getLifetimeSeconds();
        if (scriptLifetime != null && scriptLifetime > 0) {
            lifetime = Math.min(lifetime, scriptLifetime);
        }
        attributes.setExpiresAt(appraisedAt + lifetime * 1000L);
        attributes.setChallengeId(challenge.getId());
        attributes.setLeaseEpoch(challenge.getAttributes().getLeaseEpoch());
        attributes.setAppraisalGeneration(challenge.getAttributes().getAppraisalGeneration());
        attributes.setPurpose(challenge.getAttributes().getPurpose());
        attributes.setSupersedesEligible(supersedesEligible);
        attributes.setTraceOperationId(challenge.getAttributes().getOperationId());
        attributes.setEvidenceFormat(evidenceFormat);
        attributes.setEvidenceDigest(AttestationUtil.sha256Digest(evidence));
        if (Boolean.TRUE.equals(appConfiguration.getAttestationStoreEvidence())) {
            attributes.setEvidence(evidence);
        }
        attributes.setReasons(new ArrayList<>(appraisal.reasons));
        attributes.setPolicyVersion(context.getResult().getPolicyVersion());
        attributes.setVerifierKind(context.getVerifierKind());

        AttestationVerifierProfile profile = appraisal.profile;
        String platform = context.getResult().getPlatform();
        if (platform == null && profile != null) {
            platform = profile.getPlatform();
        }
        attributes.setPlatform(platform);
        attributes.setMeasurement(context.getResult().getMeasurement());
        attributes.setVerifier(StringUtils.defaultIfBlank(context.getResult().getVerifier(), appConfiguration.getIssuer()));
        if (profile != null) {
            attributes.setProfileMaturity(profile.getMaturity());
        }

        String verifierResult = context.getEffectiveVerifierResult();
        if (StringUtils.isNotBlank(verifierResult)) {
            attributes.setVerifierResultDigest(AttestationUtil.sha256Digest(verifierResult));
            boolean resultIsEvidence = verifierResult.equals(evidence);
            if (Boolean.TRUE.equals(appConfiguration.getAttestationStoreVerifierResult())
                    && (!resultIsEvidence || Boolean.TRUE.equals(appConfiguration.getAttestationStoreEvidence()))) {
                attributes.setVerifierResultJwt(verifierResult);
            }
        }

        CoreBindingResult core = appraisal.core;
        attributes.setKeyCertified(core != null && core.isKeyCertified());
        attributes.setKeyBindingStrength((core != null ? core.getKeyBindingStrength() : KeyBindingStrength.NONE).getValue());
        attributes.setKeyBindingStrengthProvisional(core != null && core.isProvisional());

        Map<String, Object> claims = new LinkedHashMap<>(context.getResult().getClaims());
        attributes.setClaims(claims);
        return assessment;
    }

    /**
     * @throws WebApplicationException the server requires a DPoP nonce; the response carries a fresh {@code DPoP-Nonce}
     *                                  so the client can retry the same challenge with a new proof
     */
    boolean isSupersedesEligible(Client client, String dpopHeader, String challengeJkt) {
        if (client == null || StringUtils.isBlank(dpopHeader)) {
            return false;
        }
        try {
            String proofJkt = dpopService.validateDpopForRequest(dpopHeader, "POST", attestationEndpoint());
            if (!AttestationUtil.constantTimeEquals(proofJkt, challengeJkt)) {
                log.debug("DPoP proof key is not the attested key; verdict will not supersede client state");
                return false;
            }
            Set<String> clientKeys = clientKeyResolver.thumbprints(client);
            return clientKeys.contains(proofJkt);
        } catch (InvalidJwtException e) {
            log.debug("DPoP proof on /attestation is not valid: {}", e.getMessage());
            return false;
        }
    }

    private AttestationException invalidChallenge(ChallengeClaim claim, String requestJkt, String clientId, ExecutionContext executionContext) {
        ChallengeClaim.Outcome outcome = claim.getOutcome();
        AttestationChallenge fresh = null;
        if (outcome.offersFreshChallenge()) {
            AttestationChallenge previous = claim.getChallenge();
            fresh = newChallengeLike(previous, requestJkt, clientId, executionContext);
        }
        return new AttestationException(400, AttestationErrorResponseType.INVALID_CHALLENGE,
                "The challenge is " + outcome.getReason().replace("challenge_", "").replace('_', ' '), outcome.getReason(), fresh);
    }

    /**
     * Creates the fresh challenge offered with an {@code invalid_challenge} error. A replacement of a stored challenge
     * reuses its key, client and purpose, which were admitted when it was created. When the challenge is unknown, the
     * request's key and client pass the same admission checks as {@code POST /attestation/challenge} first.
     *
     * @return the stored challenge, or {@code null} when admission fails or the challenge cannot be stored
     */
    private AttestationChallenge newChallengeLike(AttestationChallenge previous, String requestJkt, String clientId,
                                                  ExecutionContext executionContext) {
        try {
            if (previous == null) {
                return admitChallenge(requestJkt, clientId, executionContext);
            }
            AttestationPurpose purpose = AttestationPurpose.fromString(previous.getAttributes().getPurpose());
            if (purpose == null) {
                purpose = previous.getClientId() == null ? AttestationPurpose.ENROLL : AttestationPurpose.ISSUE;
            }
            return challengeService.create(previous.getJkt(), previous.getClientId(), purpose, keyGenerationService.next(previous.getJkt()));
        } catch (RuntimeException e) {
            log.error("Failed to create a fresh attestation challenge", e);
            return null;
        }
    }

    private AttestationChallenge admitChallenge(String jkt, String clientId, ExecutionContext executionContext) {
        Client client = null;
        if (clientId != null) {
            client = clientService.getClient(clientId);
            if (client == null || !clientKeyResolver.thumbprints(client).contains(jkt)) {
                return null;
            }
        }
        AttestationPurpose purpose = clientId == null ? AttestationPurpose.ENROLL : AttestationPurpose.ISSUE;
        AttestationChallenge challenge = challengeService.newChallenge(jkt, clientId, purpose);
        CustomScriptConfiguration script = externalAttestationService.findScriptForFormat(firstScriptFormat());
        if (!externalAttestationService.executeCreateChallenge(script, newContext(executionContext, script, challenge, client, null, null))) {
            return null;
        }
        return challengeService.persist(challenge, keyGenerationService.next(jkt));
    }

    public JSONObject challengeJson(AttestationChallenge challenge) {
        JSONObject json = new JSONObject();
        json.put(AttestationConstants.CHALLENGE_ID, challenge.getId());
        json.put(AttestationConstants.NONCE, challenge.getAttributes().getNonce());
        json.put(AttestationConstants.EXPIRES_IN, challengeService.expiresInSeconds(challenge));
        json.put(AttestationConstants.EVIDENCE_FORMATS_SUPPORTED, new JSONArray(appConfiguration.getAttestationEvidenceFormatsSupported()));
        return json;
    }

    JSONObject assessmentJson(AttestationAssessment assessment, String verifierResult) {
        AttestationAssessmentAttributes attributes = assessment.getAttributes();
        JSONObject json = new JSONObject();
        json.put(AttestationConstants.ATTESTATION_ID, assessment.getId());
        json.put(AttestationConstants.STATUS, assessment.getStatus());
        json.put(AttestationConstants.ATTESTED_JKT, assessment.getJkt());
        putIfNotNull(json, AttestationConstants.PLATFORM, attributes.getPlatform());
        putIfNotNull(json, AttestationConstants.MEASUREMENT, attributes.getMeasurement());
        putIfNotNull(json, AttestationConstants.POLICY_VERSION, attributes.getPolicyVersion());
        json.put(AttestationConstants.APPRAISED_AT, assessment.getAppraisedAt().getTime() / 1000);
        json.put(AttestationConstants.EXPIRES_AT, attributes.getExpiresAt() / 1000);
        putIfNotNull(json, AttestationConstants.VERIFIER, attributes.getVerifier());
        putIfNotNull(json, AttestationConstants.VERIFIER_RESULT_DIGEST, attributes.getVerifierResultDigest());
        json.put(AttestationConstants.KEY_BINDING_STRENGTH, attributes.getKeyBindingStrength());
        json.put(AttestationConstants.KEY_BINDING_STRENGTH_PROVISIONAL, Boolean.TRUE.equals(attributes.getKeyBindingStrengthProvisional()));
        json.put(AttestationConstants.REASONS, new JSONArray(attributes.getReasons()));
        putIfNotNull(json, AttestationConstants.TRACE_RECORD_ID, attributes.getTraceRecordId());
        if (Boolean.TRUE.equals(appConfiguration.getAttestationEchoVerifierResult())) {
            putIfNotNull(json, AttestationConstants.VERIFIER_RESULT, StringUtils.trimToNull(verifierResult));
        }
        return json;
    }

    private AttestationContext newContext(ExecutionContext executionContext, CustomScriptConfiguration script, AttestationChallenge challenge,
                                          Client client, String evidenceFormat, String evidence) {
        AttestationContext.ChallengeView view = new AttestationContext.ChallengeView(challenge.getId(), challenge.getAttributes().getNonce(),
                challenge.getJkt(), challenge.getClientId(), challenge.getAttributes().getPurpose());
        ExecutionContext ctx = executionContext != null ? executionContext : new ExecutionContext();
        ctx.setScript(script);
        return new AttestationContext(ctx, appConfiguration, script, view, client, evidenceFormat, evidence,
                verifierHttpClient, resultVerifier, cacheService);
    }

    private String firstScriptFormat() {
        List<String> formats = appConfiguration.getAttestationEvidenceFormatsSupported();
        for (String format : formats) {
            if (externalAttestationService.findScriptForFormat(format) != null) {
                return format;
            }
        }
        return null;
    }

    private Client requireClient(String clientId) {
        Client client = clientService.getClient(clientId);
        if (client == null) {
            throw AttestationException.badRequest(AttestationErrorResponseType.INVALID_CLIENT, "Unknown client_id");
        }
        return client;
    }

    static String parseAttestedKey(Object attestedKey) {
        if (attestedKey instanceof JSONObject) {
            try {
                return AttestationUtil.thumbprint(((JSONObject) attestedKey).toMap());
            } catch (IllegalArgumentException e) {
                throw AttestationException.badRequest(AttestationErrorResponseType.INVALID_REQUEST, "attested_key is not a valid public JWK");
            }
        }
        if (attestedKey instanceof String && ((String) attestedKey).matches("^[A-Za-z0-9_-]{43}$")) {
            return (String) attestedKey;
        }
        throw AttestationException.badRequest(AttestationErrorResponseType.INVALID_REQUEST,
                "attested_key must be a public JWK or an RFC 7638 SHA-256 thumbprint");
    }

    private static String evidenceAsString(Object evidence) {
        if (evidence instanceof JSONObject) {
            return evidence.toString();
        }
        if (evidence instanceof String && StringUtils.isNotBlank((String) evidence)) {
            return (String) evidence;
        }
        throw AttestationException.badRequest(AttestationErrorResponseType.INVALID_REQUEST, "evidence is required");
    }

    private static String requireString(JSONObject request, String name) {
        String value = optString(request, name);
        if (value == null) {
            throw AttestationException.badRequest(AttestationErrorResponseType.INVALID_REQUEST, name + " is required");
        }
        return value;
    }

    private static String optString(JSONObject request, String name) {
        Object value = request.opt(name);
        if (value == null || value == JSONObject.NULL) {
            return null;
        }
        if (!(value instanceof String)) {
            throw AttestationException.badRequest(AttestationErrorResponseType.INVALID_REQUEST, name + " must be a string");
        }
        return StringUtils.isBlank((String) value) ? null : (String) value;
    }

    private static void putIfNotNull(JSONObject json, String name, Object value) {
        if (value != null) {
            json.put(name, value);
        }
    }

    public void setClock(Clock clock) {
        this.clock = clock;
    }

    /**
     * Working state of one appraisal attempt.
     */
    private static class Appraisal {
        private final AttestationContext context;
        private final List<String> reasons = new ArrayList<>();
        private AttestationStatus status = AttestationStatus.NONE;
        private long appraisedAt;
        private String attestedJkt;
        private CoreBindingResult core;
        private AttestationVerifierProfile profile;

        Appraisal(AttestationContext context) {
            this.context = context;
            this.attestedJkt = context.getChallenge().getJkt();
        }

        Appraisal none(String reason) {
            status = AttestationStatus.NONE;
            addReason(reason);
            return this;
        }

        void addReason(String reason) {
            if (reason != null && !reasons.contains(reason)) {
                reasons.add(reason);
            }
        }
    }

    /**
     * The worker no longer holds the challenge (design §9.3c fence); the transaction commits nothing.
     */
    static class FencedException extends RuntimeException {
        private static final long serialVersionUID = -3047164421385931871L;
        private final String reason;

        FencedException(String reason) {
            super(reason);
            this.reason = reason;
        }

        String getReason() {
            return reason;
        }
    }
}
