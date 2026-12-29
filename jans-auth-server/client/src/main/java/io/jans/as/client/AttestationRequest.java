/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.client;

import io.jans.as.model.jwt.DPoP;
import org.json.JSONObject;

/**
 * Request to the attestation endpoint ({@code POST /attestation/challenge} or {@code POST /attestation}). The body is
 * sent as JSON; the optional DPoP proof is sent in the {@code DPoP} header.
 */
public class AttestationRequest extends BaseRequest implements IsJsonRequest {

    private JSONObject body = new JSONObject();
    private DPoP dpop;

    public AttestationRequest() {
        setContentType("application/json");
        setMediaType("application/json");
    }

    public static AttestationRequest challenge(JSONObject attestedKey, String clientId, String purpose) {
        AttestationRequest request = new AttestationRequest();
        request.body.put("attested_key", attestedKey);
        request.body.putOpt("client_id", clientId);
        request.body.putOpt("purpose", purpose);
        return request;
    }

    public static AttestationRequest attest(String challengeId, String evidenceFormat, Object evidence, JSONObject attestedKey, String clientId) {
        AttestationRequest request = new AttestationRequest();
        request.body.put("challenge_id", challengeId);
        request.body.put("evidence_format", evidenceFormat);
        request.body.put("evidence", evidence);
        request.body.put("attested_key", attestedKey);
        request.body.putOpt("client_id", clientId);
        return request;
    }

    public JSONObject getBody() {
        return body;
    }

    public AttestationRequest setBody(JSONObject body) {
        this.body = body;
        return this;
    }

    public DPoP getDpop() {
        return dpop;
    }

    public AttestationRequest setDpop(DPoP dpop) {
        this.dpop = dpop;
        return this;
    }

    @Override
    public String asJson() {
        return body != null ? body.toString() : "";
    }

    @Override
    public String getQueryString() {
        return "";
    }

    @Override
    public String toString() {
        return "AttestationRequest{body=" + body + ", dpop=" + (dpop != null) + "} " + super.toString();
    }
}
