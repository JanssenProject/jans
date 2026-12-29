/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.server.attestation.tpm;

/**
 * TPM 2.0 constants (TCG TPM 2.0 Library, Part 2: Structures).
 */
public final class TpmConstants {

    public static final long TPM_GENERATED_VALUE = 0xFF544347L;
    public static final int TPM_ST_ATTEST_CERTIFY = 0x8017;

    public static final int TPM_ALG_RSA = 0x0001;
    public static final int TPM_ALG_SHA1 = 0x0004;
    public static final int TPM_ALG_SHA256 = 0x000B;
    public static final int TPM_ALG_SHA384 = 0x000C;
    public static final int TPM_ALG_SHA512 = 0x000D;
    public static final int TPM_ALG_NULL = 0x0010;
    public static final int TPM_ALG_RSASSA = 0x0014;
    public static final int TPM_ALG_RSAPSS = 0x0016;
    public static final int TPM_ALG_ECDSA = 0x0018;
    public static final int TPM_ALG_ECC = 0x0023;

    public static final int TPM_ECC_NIST_P256 = 0x0003;
    public static final int TPM_ECC_NIST_P384 = 0x0004;
    public static final int TPM_ECC_NIST_P521 = 0x0005;

    public static final long ATTR_FIXED_TPM = 1L << 1;
    public static final long ATTR_ST_CLEAR = 1L << 2;
    public static final long ATTR_FIXED_PARENT = 1L << 4;
    public static final long ATTR_SENSITIVE_DATA_ORIGIN = 1L << 5;
    public static final long ATTR_USER_WITH_AUTH = 1L << 6;
    public static final long ATTR_RESTRICTED = 1L << 16;
    public static final long ATTR_DECRYPT = 1L << 17;
    public static final long ATTR_SIGN = 1L << 18;

    private TpmConstants() {
    }

    /**
     * @return JCA digest name of a TPM hash algorithm
     */
    public static String digestName(int hashAlg) {
        switch (hashAlg) {
            case TPM_ALG_SHA1:
                return "SHA-1";
            case TPM_ALG_SHA256:
                return "SHA-256";
            case TPM_ALG_SHA384:
                return "SHA-384";
            case TPM_ALG_SHA512:
                return "SHA-512";
            default:
                throw new TpmFormatException(String.format("Unsupported TPM hash algorithm 0x%04x", hashAlg));
        }
    }

    public static int digestLength(int hashAlg) {
        switch (hashAlg) {
            case TPM_ALG_SHA1:
                return 20;
            case TPM_ALG_SHA256:
                return 32;
            case TPM_ALG_SHA384:
                return 48;
            case TPM_ALG_SHA512:
                return 64;
            default:
                throw new TpmFormatException(String.format("Unsupported TPM hash algorithm 0x%04x", hashAlg));
        }
    }

    /**
     * @return JCA name prefix of a hash for signature algorithms, e.g. {@code SHA256}
     */
    public static String signatureHashName(int hashAlg) {
        return digestName(hashAlg).replace("-", "");
    }
}
