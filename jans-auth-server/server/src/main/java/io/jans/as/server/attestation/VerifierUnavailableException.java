/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.server.attestation;

/**
 * The platform verifier could not be reached or did not answer usably (timeout, TLS failure, 5xx, redirect,
 * oversized response, open circuit breaker). No verdict about the hardware is implied: the endpoint answers
 * {@code 503 verifier_unavailable} and keeps the challenge for a retry.
 */
public class VerifierUnavailableException extends RuntimeException {

    private static final long serialVersionUID = 7768913853611312398L;

    public VerifierUnavailableException(String message) {
        super(message);
    }

    public VerifierUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
