/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.server.attestation.tpm;

import static io.jans.as.server.attestation.tpm.TpmConstants.*;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.ECField;
import java.security.spec.ECFieldFp;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.security.spec.EllipticCurve;
import java.security.spec.RSAPublicKeySpec;
import java.util.Arrays;

import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.RSAKey;

/**
 * Parsed {@code TPMT_PUBLIC} (RSA or ECC). A {@code TPM2B_PUBLIC} (size-prefixed) input is accepted as well.
 */
public class TpmPublic {

    private final byte[] raw;
    private final int type;
    private final int nameAlg;
    private final long objectAttributes;
    private final int curveId;
    private final byte[] modulus;
    private final long exponent;
    private final byte[] x;
    private final byte[] y;

    private TpmPublic(byte[] raw, int type, int nameAlg, long objectAttributes, int curveId, byte[] modulus, long exponent,
                      byte[] x, byte[] y) {
        this.raw = raw;
        this.type = type;
        this.nameAlg = nameAlg;
        this.objectAttributes = objectAttributes;
        this.curveId = curveId;
        this.modulus = modulus;
        this.exponent = exponent;
        this.x = x;
        this.y = y;
    }

    public static TpmPublic parse(byte[] bytes) {
        if (bytes == null || bytes.length < 2) {
            throw new TpmFormatException("TPMT_PUBLIC is absent or too short");
        }
        byte[] tpmt = bytes;
        int sizePrefix = ((bytes[0] & 0xFF) << 8) | (bytes[1] & 0xFF);
        if (sizePrefix == bytes.length - 2) {
            tpmt = Arrays.copyOfRange(bytes, 2, bytes.length);
        }

        TpmByteReader reader = new TpmByteReader(tpmt);
        int type = reader.readU16();
        int nameAlg = reader.readU16();
        digestName(nameAlg);
        long attributes = reader.readU32();
        reader.readTpm2b();

        readSymmetric(reader);
        int curveId = 0;
        byte[] modulus = null;
        long exponent = 0;
        byte[] x = null;
        byte[] y = null;
        if (type == TPM_ALG_RSA) {
            readScheme(reader);
            reader.readU16();
            exponent = reader.readU32();
            modulus = reader.readTpm2b();
            if (modulus.length == 0) {
                throw new TpmFormatException("RSA modulus is empty");
            }
        } else if (type == TPM_ALG_ECC) {
            readScheme(reader);
            curveId = reader.readU16();
            readScheme(reader);
            x = reader.readTpm2b();
            y = reader.readTpm2b();
        } else {
            throw new TpmFormatException(String.format("Unsupported TPM key type 0x%04x", type));
        }
        reader.requireFullyConsumed("TPMT_PUBLIC");

        return new TpmPublic(tpmt, type, nameAlg, attributes, curveId, modulus, exponent, x, y);
    }

    private static void readSymmetric(TpmByteReader reader) {
        int algorithm = reader.readU16();
        if (algorithm != TPM_ALG_NULL) {
            reader.readU16();
            reader.readU16();
        }
    }

    private static void readScheme(TpmByteReader reader) {
        int scheme = reader.readU16();
        if (scheme != TPM_ALG_NULL) {
            reader.readU16();
        }
    }

    /**
     * TPM object name: {@code nameAlg || H_nameAlg(TPMT_PUBLIC)}.
     */
    public byte[] name() {
        try {
            byte[] digest = MessageDigest.getInstance(digestName(nameAlg)).digest(raw);
            return ByteBuffer.allocate(2 + digest.length).putShort((short) nameAlg).put(digest).array();
        } catch (GeneralSecurityException e) {
            throw new TpmFormatException("Failed to compute TPM name", e);
        }
    }

    public PublicKey toPublicKey() {
        try {
            if (type == TPM_ALG_RSA) {
                BigInteger e = BigInteger.valueOf(exponent == 0 ? 65537L : exponent);
                return KeyFactory.getInstance("RSA").generatePublic(new RSAPublicKeySpec(new BigInteger(1, modulus), e));
            }
            ECParameterSpec spec = ecParameterSpec(curveId);
            ECPoint point = new ECPoint(new BigInteger(1, x), new BigInteger(1, y));
            if (!isOnCurve(point, spec.getCurve())) {
                throw new TpmFormatException("ECC point is not on the curve");
            }
            return KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(point, spec));
        } catch (GeneralSecurityException e) {
            throw new TpmFormatException("Failed to build public key from TPMT_PUBLIC", e);
        }
    }

    public JWK toJwk() {
        PublicKey publicKey = toPublicKey();
        if (type == TPM_ALG_RSA) {
            return new RSAKey.Builder((RSAPublicKey) publicKey).build();
        }
        return new ECKey.Builder(jwkCurve(curveId), (ECPublicKey) publicKey).build();
    }

    private static ECParameterSpec ecParameterSpec(int curveId) throws GeneralSecurityException {
        AlgorithmParameters parameters = AlgorithmParameters.getInstance("EC");
        parameters.init(new ECGenParameterSpec(jcaCurveName(curveId)));
        return parameters.getParameterSpec(ECParameterSpec.class);
    }

    private static String jcaCurveName(int curveId) {
        switch (curveId) {
            case TPM_ECC_NIST_P256:
                return "secp256r1";
            case TPM_ECC_NIST_P384:
                return "secp384r1";
            case TPM_ECC_NIST_P521:
                return "secp521r1";
            default:
                throw new TpmFormatException(String.format("Unsupported TPM ECC curve 0x%04x", curveId));
        }
    }

    private static Curve jwkCurve(int curveId) {
        switch (curveId) {
            case TPM_ECC_NIST_P256:
                return Curve.P_256;
            case TPM_ECC_NIST_P384:
                return Curve.P_384;
            case TPM_ECC_NIST_P521:
                return Curve.P_521;
            default:
                throw new TpmFormatException(String.format("Unsupported TPM ECC curve 0x%04x", curveId));
        }
    }

    private static boolean isOnCurve(ECPoint point, EllipticCurve curve) {
        ECField field = curve.getField();
        if (!(field instanceof ECFieldFp)) {
            return false;
        }
        BigInteger p = ((ECFieldFp) field).getP();
        BigInteger px = point.getAffineX();
        BigInteger py = point.getAffineY();
        if (px.signum() < 0 || py.signum() < 0 || px.compareTo(p) >= 0 || py.compareTo(p) >= 0) {
            return false;
        }
        BigInteger left = py.multiply(py).mod(p);
        BigInteger right = px.pow(3).add(curve.getA().multiply(px)).add(curve.getB()).mod(p);
        return left.equals(right);
    }

    public boolean hasAttribute(long attribute) {
        return (objectAttributes & attribute) != 0;
    }

    /**
     * Non-duplicable application signing key: {@code fixedTPM}, {@code fixedParent}, {@code sensitiveDataOrigin},
     * {@code sign}, and neither {@code restricted} nor {@code decrypt}.
     */
    public boolean isNonExportableSigningKey() {
        return hasAttribute(ATTR_FIXED_TPM) && hasAttribute(ATTR_FIXED_PARENT) && hasAttribute(ATTR_SENSITIVE_DATA_ORIGIN)
                && hasAttribute(ATTR_SIGN) && !hasAttribute(ATTR_RESTRICTED) && !hasAttribute(ATTR_DECRYPT);
    }

    /**
     * Attestation key: restricted, signing, non-duplicable, not a decryption key.
     */
    public boolean isAttestationKey() {
        return hasAttribute(ATTR_FIXED_TPM) && hasAttribute(ATTR_FIXED_PARENT) && hasAttribute(ATTR_RESTRICTED)
                && hasAttribute(ATTR_SIGN) && !hasAttribute(ATTR_DECRYPT);
    }

    public byte[] getRaw() {
        return raw.clone();
    }

    public int getType() {
        return type;
    }

    public int getNameAlg() {
        return nameAlg;
    }

    public long getObjectAttributes() {
        return objectAttributes;
    }
}
