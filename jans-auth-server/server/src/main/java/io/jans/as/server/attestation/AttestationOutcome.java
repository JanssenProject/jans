/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.server.attestation;

import org.json.JSONObject;

import io.jans.as.persistence.model.attestation.AttestationAssessment;

/**
 * Result of {@code POST /attestation}: HTTP status (200 for every verdict, 503 for {@code verifier_unavailable}), the
 * response body and the stored assessment.
 */
public class AttestationOutcome {

    private final int status;
    private final JSONObject body;
    private final AttestationAssessment assessment;
    private final boolean stateUpdated;

    public AttestationOutcome(int status, JSONObject body, AttestationAssessment assessment, boolean stateUpdated) {
        this.status = status;
        this.body = body;
        this.assessment = assessment;
        this.stateUpdated = stateUpdated;
    }

    public int getStatus() {
        return status;
    }

    public JSONObject getBody() {
        return body;
    }

    public AttestationAssessment getAssessment() {
        return assessment;
    }

    /**
     * Whether the verdict was written through to the authoritative key attestation state.
     */
    public boolean isStateUpdated() {
        return stateUpdated;
    }
}
