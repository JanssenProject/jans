/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.server.attestation.tpm;

import static io.jans.as.server.attestation.tpm.TpmConstants.*;

import java.security.GeneralSecurityException;
import java.security.PublicKey;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.MGF1ParameterSpec;
import java.security.spec.PSSParameterSpec;

/**
 * Parsed {@code TPMT_SIGNATURE} (RSASSA, RSAPSS or ECDSA) and its verification.
 */
public class TpmtSignature {

    private final int sigAlg;
    private final int hashAlg;
    private final byte[] signature;
    private final byte[] r;
    private final byte[] s;

    private TpmtSignature(int sigAlg, int hashAlg, byte[] signature, byte[] r, byte[] s) {
        this.sigAlg = sigAlg;
        this.hashAlg = hashAlg;
        this.signature = signature;
        this.r = r;
        this.s = s;
    }

    public static TpmtSignature parse(byte[] bytes) {
        TpmByteReader reader = new TpmByteReader(bytes);
        int sigAlg = reader.readU16();
        int hashAlg = reader.readU16();
        digestName(hashAlg);
        TpmtSignature result;
        if (sigAlg == TPM_ALG_RSASSA || sigAlg == TPM_ALG_RSAPSS) {
            result = new TpmtSignature(sigAlg, hashAlg, reader.readTpm2b(), null, null);
        } else if (sigAlg == TPM_ALG_ECDSA) {
            byte[] r = reader.readTpm2b();
            byte[] s = reader.readTpm2b();
            result = new TpmtSignature(sigAlg, hashAlg, null, r, s);
        } else {
            throw new TpmFormatException(String.format("Unsupported TPM signature algorithm 0x%04x", sigAlg));
        }
        reader.requireFullyConsumed("TPMT_SIGNATURE");
        return result;
    }

    /**
     * Verifies this signature over {@code message} with {@code key}. A key type that does not match the signature
     * scheme fails verification.
     */
    public boolean verify(PublicKey key, byte[] message) {
        try {
            String hash = signatureHashName(hashAlg);
            if (sigAlg == TPM_ALG_RSASSA) {
                if (!(key instanceof RSAPublicKey)) {
                    return false;
                }
                Signature verifier = Signature.getInstance(hash + "withRSA");
                verifier.initVerify(key);
                verifier.update(message);
                return verifier.verify(signature);
            }
            if (sigAlg == TPM_ALG_RSAPSS) {
                if (!(key instanceof RSAPublicKey)) {
                    return false;
                }
                int hashLength = digestLength(hashAlg);
                int keyBytes = (((RSAPublicKey) key).getModulus().bitLength() + 7) / 8;
                return verifyPss(key, message, hashLength) || verifyPss(key, message, keyBytes - hashLength - 2);
            }
            if (!(key instanceof ECPublicKey)) {
                return false;
            }
            int fieldBytes = (((ECPublicKey) key).getParams().getCurve().getField().getFieldSize() + 7) / 8;
            byte[] p1363 = new byte[2 * fieldBytes];
            if (!copyUnsigned(r, p1363, 0, fieldBytes) || !copyUnsigned(s, p1363, fieldBytes, fieldBytes)) {
                return false;
            }
            Signature verifier = Signature.getInstance(hash + "withECDSAinP1363Format");
            verifier.initVerify(key);
            verifier.update(message);
            return verifier.verify(p1363);
        } catch (GeneralSecurityException e) {
            return false;
        }
    }

    private boolean verifyPss(PublicKey key, byte[] message, int saltLength) throws GeneralSecurityException {
        if (saltLength < 0) {
            return false;
        }
        String digest = digestName(hashAlg);
        Signature verifier = Signature.getInstance("RSASSA-PSS");
        verifier.setParameter(new PSSParameterSpec(digest, "MGF1", new MGF1ParameterSpec(digest), saltLength, 1));
        verifier.initVerify(key);
        verifier.update(message);
        return verifier.verify(signature);
    }

    private static boolean copyUnsigned(byte[] value, byte[] target, int offset, int length) {
        int start = 0;
        while (start < value.length - 1 && value[start] == 0) {
            start++;
        }
        int significant = value.length - start;
        if (significant > length) {
            return false;
        }
        System.arraycopy(value, start, target, offset + length - significant, significant);
        return true;
    }

    public int getSigAlg() {
        return sigAlg;
    }

    public int getHashAlg() {
        return hashAlg;
    }
}
