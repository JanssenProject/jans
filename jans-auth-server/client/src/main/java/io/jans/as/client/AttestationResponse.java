/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.client;

import jakarta.ws.rs.core.Response;
import org.apache.commons.lang3.StringUtils;
import org.apache.log4j.Logger;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Response of the attestation endpoint: a challenge, a verdict or an error (an {@code invalid_challenge} error may
 * also carry a fresh challenge).
 */
public class AttestationResponse extends BaseResponse {

    private static final Logger LOG = Logger.getLogger(AttestationResponse.class);

    private JSONObject json;
    private String challengeId;
    private String nonce;
    private Long expiresIn;
    private final List<String> evidenceFormatsSupported = new ArrayList<>();
    private String attestationId;
    private String attestationStatus;
    private String attestedJkt;
    private String keyBindingStrength;
    private boolean keyBindingStrengthProvisional;
    private String platform;
    private String verifier;
    private Long appraisedAt;
    private Long expiresAt;
    private final List<String> reasons = new ArrayList<>();
    private String error;
    private String errorDescription;
    private String reason;

    public AttestationResponse(Response clientResponse) {
        super(clientResponse);
        injectDataFromJson(entity);
    }

    public AttestationResponse(int status) {
        super(status);
    }

    public void injectDataFromJson(String entity) {
        reset();
        if (StringUtils.isBlank(entity)) {
            return;
        }
        try {
            json = new JSONObject(entity);
        } catch (JSONException e) {
            LOG.error("Failed to parse attestation response: " + entity, e);
            return;
        }
        challengeId = json.optString("challenge_id", null);
        nonce = json.optString("nonce", null);
        expiresIn = optLong(json, "expires_in");
        addAll(json.optJSONArray("evidence_formats_supported"), evidenceFormatsSupported);
        attestationId = json.optString("attestation_id", null);
        attestationStatus = json.optString("status", null);
        attestedJkt = json.optString("attested_jkt", null);
        keyBindingStrength = json.optString("key_binding_strength", null);
        keyBindingStrengthProvisional = json.optBoolean("key_binding_strength_provisional", false);
        platform = json.optString("platform", null);
        verifier = json.optString("verifier", null);
        appraisedAt = optLong(json, "appraised_at");
        expiresAt = optLong(json, "expires_at");
        addAll(json.optJSONArray("reasons"), reasons);
        error = json.optString("error", null);
        errorDescription = json.optString("error_description", null);
        reason = json.optString("reason", null);
    }

    private void reset() {
        json = null;
        challengeId = null;
        nonce = null;
        expiresIn = null;
        evidenceFormatsSupported.clear();
        attestationId = null;
        attestationStatus = null;
        attestedJkt = null;
        keyBindingStrength = null;
        keyBindingStrengthProvisional = false;
        platform = null;
        verifier = null;
        appraisedAt = null;
        expiresAt = null;
        reasons.clear();
        error = null;
        errorDescription = null;
        reason = null;
    }

    public JSONObject getJson() {
        return json;
    }

    public String getChallengeId() {
        return challengeId;
    }

    public String getNonce() {
        return nonce;
    }

    public Long getExpiresIn() {
        return expiresIn;
    }

    public List<String> getEvidenceFormatsSupported() {
        return evidenceFormatsSupported;
    }

    public String getAttestationId() {
        return attestationId;
    }

    public String getAttestationStatus() {
        return attestationStatus;
    }

    public String getAttestedJkt() {
        return attestedJkt;
    }

    public String getKeyBindingStrength() {
        return keyBindingStrength;
    }

    public boolean isKeyBindingStrengthProvisional() {
        return keyBindingStrengthProvisional;
    }

    public String getPlatform() {
        return platform;
    }

    public String getVerifier() {
        return verifier;
    }

    public Long getAppraisedAt() {
        return appraisedAt;
    }

    public Long getExpiresAt() {
        return expiresAt;
    }

    public List<String> getReasons() {
        return reasons;
    }

    public String getError() {
        return error;
    }

    public String getErrorDescription() {
        return errorDescription;
    }

    public String getReason() {
        return reason;
    }

    private static Long optLong(JSONObject json, String key) {
        return json.has(key) && !json.isNull(key) ? json.optLong(key) : null;
    }

    private static void addAll(JSONArray array, List<String> target) {
        if (array == null) {
            return;
        }
        for (int i = 0; i < array.length(); i++) {
            target.add(array.optString(i));
        }
    }

    @Override
    public String toString() {
        return "AttestationResponse{status=" + status + ", entity=" + entity + "}";
    }
}
