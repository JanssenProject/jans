/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.server.attestation;

import org.json.JSONObject;

/**
 * A verifier result JWT after core verified it under a server-configured profile.
 */
public class VerifiedResult {

    private final boolean valid;
    private final String reason;
    private final String detail;
    private final JSONObject claims;
    private final String issuer;

    private VerifiedResult(boolean valid, String reason, String detail, JSONObject claims, String issuer) {
        this.valid = valid;
        this.reason = reason;
        this.detail = detail;
        this.claims = claims;
        this.issuer = issuer;
    }

    public static VerifiedResult valid(JSONObject claims, String issuer) {
        return new VerifiedResult(true, null, null, claims, issuer);
    }

    public static VerifiedResult invalid(String reason, String detail) {
        return new VerifiedResult(false, reason, detail, null, null);
    }

    public boolean isValid() {
        return valid;
    }

    public String getReason() {
        return reason;
    }

    public String getDetail() {
        return detail;
    }

    /**
     * Verified claims; {@code null} unless valid. Callers must not mutate it.
     */
    public JSONObject getClaims() {
        return claims;
    }

    public String getIssuer() {
        return issuer;
    }

    @Override
    public String toString() {
        return "VerifiedResult{valid=" + valid + ", reason='" + reason + "', detail='" + detail + "', issuer='" + issuer + "'}";
    }
}
