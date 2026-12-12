/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.server.attestation;

import io.jans.as.model.attestation.AttestationErrorResponseType;
import io.jans.as.persistence.model.attestation.AttestationChallenge;

/**
 * A request-level error of the attestation endpoint (never a verdict). Optionally carries a fresh challenge so the
 * agent can retry in one round trip.
 */
public class AttestationException extends RuntimeException {

    private static final long serialVersionUID = 4283749175091827401L;

    private final int status;
    private final AttestationErrorResponseType type;
    private final String reason;
    private final transient AttestationChallenge freshChallenge;

    public AttestationException(int status, AttestationErrorResponseType type, String description) {
        this(status, type, description, null, null);
    }

    public AttestationException(int status, AttestationErrorResponseType type, String description, String reason,
                                AttestationChallenge freshChallenge) {
        super(description);
        this.status = status;
        this.type = type;
        this.reason = reason;
        this.freshChallenge = freshChallenge;
    }

    public static AttestationException badRequest(AttestationErrorResponseType type, String description) {
        return new AttestationException(400, type, description);
    }

    public int getStatus() {
        return status;
    }

    public AttestationErrorResponseType getType() {
        return type;
    }

    public String getReason() {
        return reason;
    }

    public AttestationChallenge getFreshChallenge() {
        return freshChallenge;
    }
}
