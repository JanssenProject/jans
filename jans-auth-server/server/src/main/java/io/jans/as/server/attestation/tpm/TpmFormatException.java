/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.server.attestation.tpm;

/**
 * A TPM 2.0 structure is malformed, truncated or uses an unsupported algorithm.
 */
public class TpmFormatException extends RuntimeException {

    private static final long serialVersionUID = -2394066118035433371L;

    public TpmFormatException(String message) {
        super(message);
    }

    public TpmFormatException(String message, Throwable cause) {
        super(message, cause);
    }
}
