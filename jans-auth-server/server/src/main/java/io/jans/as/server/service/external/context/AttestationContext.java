/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.server.service.external.context;

import java.util.HashMap;
import java.util.Map;

import org.apache.commons.lang3.StringUtils;
import org.json.JSONObject;

import io.jans.as.common.model.registration.Client;
import io.jans.as.model.configuration.AppConfiguration;
import io.jans.as.model.configuration.AttestationVerifierProfile;
import io.jans.as.server.attestation.AttestationResultVerifier;
import io.jans.as.server.attestation.AttestationUtil;
import io.jans.as.server.attestation.VerifiedResult;
import io.jans.as.server.attestation.VerifierHttpClient;
import io.jans.as.server.attestation.VerifierUnavailableException;
import io.jans.as.server.model.common.ExecutionContext;
import io.jans.model.SimpleCustomProperty;
import io.jans.model.custom.script.conf.CustomScriptConfiguration;
import io.jans.service.CacheService;

/**
 * Context passed to the attestation script ({@code createChallenge}, {@code verifyEvidence}, {@code modifyResponse}).
 * The script reads the request, calls the platform verifier through {@link #callVerifier}, hands the verifier result
 * to core with {@link #verifyResult()} and reports its policy verdict on {@link #getResult()}. It cannot set binding
 * facts: core verifies the verifier result under the server-configured profile and derives the attested key itself.
 */
public class AttestationContext extends ExternalScriptContext {

    public static final String VERIFIER_KIND_ATTRIBUTE = "verifier_kind";

    private final AppConfiguration appConfiguration;
    private final CustomScriptConfiguration script;
    private final ChallengeView challenge;
    private final Client client;
    private final String evidenceFormat;
    private final String evidenceRaw;
    private final JSONObject evidenceJson;
    private final String evidenceJwt;
    private final AttestationScriptResult result = new AttestationScriptResult();

    private final transient VerifierHttpClient verifierHttpClient;
    private final transient AttestationResultVerifier resultVerifier;
    private final transient CacheService cacheService;

    private JSONObject verifiedResultClaims;
    private boolean verifierUnavailable;
    private String verifierUnavailableDetail;

    @SuppressWarnings("java:S107")
    public AttestationContext(ExecutionContext executionContext, AppConfiguration appConfiguration, CustomScriptConfiguration script,
                              ChallengeView challenge, Client client, String evidenceFormat, String evidenceRaw,
                              VerifierHttpClient verifierHttpClient, AttestationResultVerifier resultVerifier, CacheService cacheService) {
        super(executionContext);
        this.appConfiguration = appConfiguration;
        this.script = script;
        this.challenge = challenge;
        this.client = client;
        this.evidenceFormat = evidenceFormat;
        this.evidenceRaw = evidenceRaw;
        this.evidenceJson = parseJsonObject(evidenceRaw);
        this.evidenceJwt = evidenceJson == null && evidenceFormat != null && evidenceFormat.endsWith("+jwt") ? evidenceRaw : null;
        this.verifierHttpClient = verifierHttpClient;
        this.resultVerifier = resultVerifier;
        this.cacheService = cacheService;
    }

    /**
     * POSTs to the platform verifier. Only destinations listed in a verifier profile's {@code verifierEndpoints} are
     * reachable; redirects are not followed; the response size is bounded.
     *
     * @throws VerifierUnavailableException the verifier cannot be reached; the endpoint answers 503 and keeps the challenge
     */
    public VerifierHttpClient.VerifierResponse callVerifier(String url, String body, Map<String, String> headers, int timeoutMs) {
        try {
            return verifierHttpClient.post(url, body, headers, timeoutMs);
        } catch (VerifierUnavailableException e) {
            verifierUnavailable = true;
            verifierUnavailableDetail = e.getMessage();
            throw e;
        }
    }

    /**
     * Verifies {@code result.verifierResultJwt} (or the evidence itself for profiles whose evidence is the result) under
     * the profile named by the script's {@code verifier_kind}. After success {@link #getVerifiedResultClaims()} returns
     * the verified claims.
     *
     * @return {@code true} when the verifier result is valid under the profile
     */
    public boolean verifyResult() {
        AttestationVerifierProfile profile = getVerifierProfile();
        try {
            VerifiedResult verified = resultVerifier.verify(profile, getEffectiveVerifierResult(), System.currentTimeMillis());
            verifiedResultClaims = verified.isValid() ? verified.getClaims() : null;
            return verified.isValid();
        } catch (VerifierUnavailableException e) {
            verifierUnavailable = true;
            verifierUnavailableDetail = e.getMessage();
            throw e;
        }
    }

    /**
     * @return a copy of the verified verifier-result claims, or {@code null} before a successful {@link #verifyResult()}
     */
    public JSONObject getVerifiedResultClaims() {
        return verifiedResultClaims != null ? new JSONObject(verifiedResultClaims.toString()) : null;
    }

    /**
     * Diagnostic helper: whether {@code jwt} verifies against {@code jwksUri}. Core never relies on it; the binding is
     * always re-verified against the server-configured profile.
     */
    public boolean verifyJwtAgainstJwks(String jwt, String jwksUri) {
        try {
            return resultVerifier.verifySignatureOnly(jwt, jwksUri);
        } catch (VerifierUnavailableException e) {
            return false;
        }
    }

    public String thumbprint(String jwkJson) {
        return AttestationUtil.thumbprint(new JSONObject(jwkJson).toMap());
    }

    public Object cacheGet(String key) {
        return cacheService != null ? cacheService.get(cacheKey(key)) : null;
    }

    public void cachePut(String key, Object value, int expirationInSeconds) {
        if (cacheService != null) {
            cacheService.put(expirationInSeconds, cacheKey(key), value);
        }
    }

    private String cacheKey(String key) {
        return "attestation_script_" + (script != null ? script.getInum() : "") + "_" + key;
    }

    public String getConfigurationAttribute(String name) {
        if (script == null || script.getConfigurationAttributes() == null) {
            return null;
        }
        SimpleCustomProperty property = script.getConfigurationAttributes().get(name);
        return property != null ? property.getValue2() : null;
    }

    public String getVerifierKind() {
        return getConfigurationAttribute(VERIFIER_KIND_ATTRIBUTE);
    }

    public AttestationVerifierProfile getVerifierProfile() {
        return resultVerifier.findProfile(getVerifierKind());
    }

    /**
     * The verifier result core verifies: the one the script set, or the evidence JWT itself when the profile declares
     * {@code evidenceIsResult} (in-process {@code eat+jwt} appraisal).
     */
    public String getEffectiveVerifierResult() {
        if (StringUtils.isNotBlank(result.getVerifierResultJwt())) {
            return result.getVerifierResultJwt();
        }
        AttestationVerifierProfile profile = getVerifierProfile();
        if (profile != null && Boolean.TRUE.equals(profile.getEvidenceIsResult())) {
            return evidenceJwt;
        }
        return null;
    }

    private static JSONObject parseJsonObject(String raw) {
        if (raw == null || !raw.trim().startsWith("{")) {
            return null;
        }
        try {
            return new JSONObject(raw);
        } catch (Exception e) {
            return null;
        }
    }

    public AppConfiguration getAppConfiguration() {
        return appConfiguration;
    }

    public CustomScriptConfiguration getScript() {
        return script;
    }

    public ChallengeView getChallenge() {
        return challenge;
    }

    public Client getClient() {
        return client;
    }

    public String getEvidenceFormat() {
        return evidenceFormat;
    }

    public String getEvidenceRaw() {
        return evidenceRaw;
    }

    public JSONObject getEvidenceJson() {
        return evidenceJson != null ? new JSONObject(evidenceJson.toString()) : null;
    }

    public String getEvidenceJwt() {
        return evidenceJwt;
    }

    public AttestationScriptResult getResult() {
        return result;
    }

    public boolean isVerifierUnavailable() {
        return verifierUnavailable;
    }

    public String getVerifierUnavailableDetail() {
        return verifierUnavailableDetail;
    }

    public Map<String, String> newHeaders() {
        return new HashMap<>();
    }

    /**
     * Read-only view of the challenge the evidence answers.
     */
    public static class ChallengeView {
        private final String challengeId;
        private final String nonce;
        private final String jkt;
        private final String clientId;
        private final String purpose;

        public ChallengeView(String challengeId, String nonce, String jkt, String clientId, String purpose) {
            this.challengeId = challengeId;
            this.nonce = nonce;
            this.jkt = jkt;
            this.clientId = clientId;
            this.purpose = purpose;
        }

        public String getChallengeId() {
            return challengeId;
        }

        public String getNonce() {
            return nonce;
        }

        public String getJkt() {
            return jkt;
        }

        public String getClientId() {
            return clientId;
        }

        public String getPurpose() {
            return purpose;
        }
    }
}
