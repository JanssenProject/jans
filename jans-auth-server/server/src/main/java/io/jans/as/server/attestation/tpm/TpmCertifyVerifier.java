/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.server.attestation.tpm;

import java.security.MessageDigest;

import io.jans.as.model.attestation.AttestationReason;
import io.jans.as.server.attestation.AttestationUtil;

/**
 * Verifies a {@code TPM2_Certify} key certification (design §9.3a checks 3–7): the attestation key signature over
 * {@code TPMS_ATTEST}, {@code extraData} equal to the challenge nonce, the certified name equal to
 * {@code Name(key_public)}, non-duplicable signing-key attributes, and key material equal to the attested key.
 * Whether the attestation key itself belongs to the appraised platform (check 2) is decided separately.
 */
public class TpmCertifyVerifier {

    public TpmCertifyResult verify(byte[] certifyInfo, byte[] signature, byte[] keyPublic, byte[] akPublic,
                                   byte[] expectedNonce, String expectedJkt) {
        final TpmsAttest attest;
        final TpmtSignature tpmSignature;
        final TpmPublic key;
        final TpmPublic ak;
        try {
            attest = TpmsAttest.parseCertify(certifyInfo);
            tpmSignature = TpmtSignature.parse(signature);
            key = TpmPublic.parse(keyPublic);
            ak = TpmPublic.parse(akPublic);
        } catch (TpmFormatException e) {
            return TpmCertifyResult.failure(AttestationReason.INVALID_EVIDENCE, "Malformed key certification: " + e.getMessage());
        }

        final String keyJkt;
        try {
            if (!tpmSignature.verify(ak.toPublicKey(), certifyInfo)) {
                return TpmCertifyResult.failure(AttestationReason.KEY_NOT_CERTIFIED, "Attestation key signature over TPMS_ATTEST is not valid");
            }
            if (!MessageDigest.isEqual(attest.getCertifiedName(), key.name())) {
                return TpmCertifyResult.failure(AttestationReason.KEY_NOT_CERTIFIED, "Certified name does not match Name(key_public)");
            }
            if (!key.isNonExportableSigningKey()) {
                return TpmCertifyResult.failure(AttestationReason.KEY_NOT_CERTIFIED,
                        "Certified key attributes do not mark a non-exportable signing key");
            }
            if (expectedNonce == null || !MessageDigest.isEqual(attest.getExtraData(), expectedNonce)) {
                return TpmCertifyResult.failure(AttestationReason.NONCE_MISMATCH, "TPMS_ATTEST extraData does not equal the challenge nonce");
            }
            keyJkt = AttestationUtil.thumbprint(key.toJwk());
        } catch (TpmFormatException | IllegalArgumentException e) {
            return TpmCertifyResult.failure(AttestationReason.INVALID_EVIDENCE, "Invalid key certification: " + e.getMessage());
        }

        if (!AttestationUtil.constantTimeEquals(keyJkt, expectedJkt)) {
            return TpmCertifyResult.keyMismatch(keyJkt, ak);
        }
        return TpmCertifyResult.success(keyJkt, ak);
    }
}
