/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.server.attestation.tpm;

import io.jans.as.model.attestation.AttestationReason;

/**
 * Outcome of {@link TpmCertifyVerifier}.
 */
public class TpmCertifyResult {

    private final boolean valid;
    private final String reason;
    private final String detail;
    private final String certifiedJkt;
    private final TpmPublic attestationKey;

    private TpmCertifyResult(boolean valid, String reason, String detail, String certifiedJkt, TpmPublic attestationKey) {
        this.valid = valid;
        this.reason = reason;
        this.detail = detail;
        this.certifiedJkt = certifiedJkt;
        this.attestationKey = attestationKey;
    }

    public static TpmCertifyResult success(String certifiedJkt, TpmPublic attestationKey) {
        return new TpmCertifyResult(true, null, null, certifiedJkt, attestationKey);
    }

    public static TpmCertifyResult failure(String reason, String detail) {
        return new TpmCertifyResult(false, reason, detail, null, null);
    }

    public static TpmCertifyResult keyMismatch(String certifiedJkt, TpmPublic attestationKey) {
        return new TpmCertifyResult(false, AttestationReason.KEY_MISMATCH, "Certified key is not the attested key", certifiedJkt, attestationKey);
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
     * Thumbprint of the key the certification names (also set for {@code key_mismatch}).
     */
    public String getCertifiedJkt() {
        return certifiedJkt;
    }

    /**
     * Attestation key that signed the certification; set only after its signature verified.
     */
    public TpmPublic getAttestationKey() {
        return attestationKey;
    }

    @Override
    public String toString() {
        return "TpmCertifyResult{valid=" + valid + ", reason='" + reason + "', detail='" + detail + "'}";
    }
}
