/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.server.attestation.tpm;

import static io.jans.as.server.attestation.tpm.TpmConstants.TPM_GENERATED_VALUE;
import static io.jans.as.server.attestation.tpm.TpmConstants.TPM_ST_ATTEST_CERTIFY;

/**
 * Parsed {@code TPMS_ATTEST} of type {@code TPM_ST_ATTEST_CERTIFY} (the output of {@code TPM2_Certify}).
 */
public class TpmsAttest {

    private final byte[] qualifiedSigner;
    private final byte[] extraData;
    private final byte[] certifiedName;
    private final byte[] certifiedQualifiedName;

    private TpmsAttest(byte[] qualifiedSigner, byte[] extraData, byte[] certifiedName, byte[] certifiedQualifiedName) {
        this.qualifiedSigner = qualifiedSigner;
        this.extraData = extraData;
        this.certifiedName = certifiedName;
        this.certifiedQualifiedName = certifiedQualifiedName;
    }

    public static TpmsAttest parseCertify(byte[] bytes) {
        TpmByteReader reader = new TpmByteReader(bytes);
        long magic = reader.readU32();
        if (magic != TPM_GENERATED_VALUE) {
            throw new TpmFormatException("TPMS_ATTEST magic is not TPM_GENERATED_VALUE");
        }
        int type = reader.readU16();
        if (type != TPM_ST_ATTEST_CERTIFY) {
            throw new TpmFormatException(String.format("TPMS_ATTEST type 0x%04x is not TPM_ST_ATTEST_CERTIFY", type));
        }
        byte[] qualifiedSigner = reader.readTpm2b();
        byte[] extraData = reader.readTpm2b();
        reader.readU64();
        reader.readU32();
        reader.readU32();
        reader.readU8();
        reader.readU64();
        byte[] name = reader.readTpm2b();
        byte[] qualifiedName = reader.readTpm2b();
        reader.requireFullyConsumed("TPMS_ATTEST");

        return new TpmsAttest(qualifiedSigner, extraData, name, qualifiedName);
    }

    public byte[] getQualifiedSigner() {
        return qualifiedSigner.clone();
    }

    public byte[] getExtraData() {
        return extraData.clone();
    }

    public byte[] getCertifiedName() {
        return certifiedName.clone();
    }

    public byte[] getCertifiedQualifiedName() {
        return certifiedQualifiedName.clone();
    }
}
