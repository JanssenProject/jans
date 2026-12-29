/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.server.attestation;

import static io.jans.as.server.attestation.tpm.TpmConstants.*;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.MGF1ParameterSpec;
import java.security.spec.PSSParameterSpec;
import java.util.Arrays;

import org.json.JSONObject;

import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.RSAKey;

/**
 * Builds real TPM 2.0 structures ({@code TPMT_PUBLIC}, {@code TPMS_ATTEST}, {@code TPMT_SIGNATURE}) from software keys
 * so {@code TPM2_Certify} key certifications can be produced deterministically in unit tests.
 */
public final class TpmTestSupport {

    public static final long APP_KEY_ATTRIBUTES = ATTR_FIXED_TPM | ATTR_FIXED_PARENT | ATTR_SENSITIVE_DATA_ORIGIN | ATTR_USER_WITH_AUTH | ATTR_SIGN;
    public static final long AK_ATTRIBUTES = ATTR_FIXED_TPM | ATTR_FIXED_PARENT | ATTR_SENSITIVE_DATA_ORIGIN | ATTR_USER_WITH_AUTH
            | ATTR_RESTRICTED | ATTR_SIGN;
    public static final long DECRYPT_KEY_ATTRIBUTES = ATTR_FIXED_TPM | ATTR_FIXED_PARENT | ATTR_SENSITIVE_DATA_ORIGIN | ATTR_USER_WITH_AUTH
            | ATTR_RESTRICTED | ATTR_DECRYPT;

    private TpmTestSupport() {
    }

    public static KeyPair ecKeyPair() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec("secp256r1"));
            return generator.generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    public static KeyPair rsaKeyPair() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return generator.generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    public static JWK jwk(PublicKey key) {
        if (key instanceof RSAPublicKey) {
            return new RSAKey.Builder((RSAPublicKey) key).build();
        }
        return new ECKey.Builder(Curve.P_256, (ECPublicKey) key).build();
    }

    public static String jkt(PublicKey key) {
        return AttestationUtil.thumbprint(jwk(key));
    }

    public static byte[] tpmtPublic(PublicKey key, long attributes) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        boolean restrictedSign = (attributes & ATTR_RESTRICTED) != 0 && (attributes & ATTR_SIGN) != 0;
        if (key instanceof RSAPublicKey) {
            u16(out, TPM_ALG_RSA);
            u16(out, TPM_ALG_SHA256);
            u32(out, attributes);
            tpm2b(out, new byte[0]);
            u16(out, TPM_ALG_NULL);
            if (restrictedSign) {
                u16(out, TPM_ALG_RSASSA);
                u16(out, TPM_ALG_SHA256);
            } else {
                u16(out, TPM_ALG_NULL);
            }
            u16(out, 2048);
            u32(out, 0);
            tpm2b(out, unsigned(((RSAPublicKey) key).getModulus(), 256));
        } else {
            ECPublicKey ec = (ECPublicKey) key;
            u16(out, TPM_ALG_ECC);
            u16(out, TPM_ALG_SHA256);
            u32(out, attributes);
            tpm2b(out, new byte[0]);
            u16(out, TPM_ALG_NULL);
            if (restrictedSign) {
                u16(out, TPM_ALG_ECDSA);
                u16(out, TPM_ALG_SHA256);
            } else {
                u16(out, TPM_ALG_NULL);
            }
            u16(out, TPM_ECC_NIST_P256);
            u16(out, TPM_ALG_NULL);
            tpm2b(out, unsigned(ec.getW().getAffineX(), 32));
            tpm2b(out, unsigned(ec.getW().getAffineY(), 32));
        }
        return out.toByteArray();
    }

    public static byte[] name(byte[] tpmtPublic) {
        byte[] digest = AttestationUtil.sha256(tpmtPublic);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        u16(out, TPM_ALG_SHA256);
        out.write(digest, 0, digest.length);
        return out.toByteArray();
    }

    public static byte[] certifyInfo(byte[] extraData, byte[] certifiedName) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        u32(out, TPM_GENERATED_VALUE);
        u16(out, TPM_ST_ATTEST_CERTIFY);
        tpm2b(out, new byte[]{0x00, 0x0B, 0x01, 0x02});
        tpm2b(out, extraData);
        u32(out, 0);
        u32(out, 123456);
        u32(out, 1);
        u32(out, 0);
        out.write(1);
        u32(out, 0x20240101L);
        u32(out, 0);
        tpm2b(out, certifiedName);
        tpm2b(out, certifiedName);
        return out.toByteArray();
    }

    public static byte[] sign(PrivateKey key, byte[] message) {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            if ("RSA".equals(key.getAlgorithm())) {
                Signature signature = Signature.getInstance("SHA256withRSA");
                signature.initSign(key);
                signature.update(message);
                u16(out, TPM_ALG_RSASSA);
                u16(out, TPM_ALG_SHA256);
                tpm2b(out, signature.sign());
            } else {
                Signature signature = Signature.getInstance("SHA256withECDSAinP1363Format");
                signature.initSign(key);
                signature.update(message);
                byte[] rs = signature.sign();
                u16(out, TPM_ALG_ECDSA);
                u16(out, TPM_ALG_SHA256);
                tpm2b(out, Arrays.copyOfRange(rs, 0, rs.length / 2));
                tpm2b(out, Arrays.copyOfRange(rs, rs.length / 2, rs.length));
            }
            return out.toByteArray();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    public static byte[] signPss(PrivateKey key, byte[] message) {
        try {
            Signature signature = Signature.getInstance("RSASSA-PSS");
            signature.setParameter(new PSSParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, 32, 1));
            signature.initSign(key);
            signature.update(message);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            u16(out, TPM_ALG_RSAPSS);
            u16(out, TPM_ALG_SHA256);
            tpm2b(out, signature.sign());
            return out.toByteArray();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * A complete {@code TPM2_Certify} of a fresh application key by an attestation key.
     */
    public static Certification certify(byte[] nonce) {
        return certify(nonce, ecKeyPair(), APP_KEY_ATTRIBUTES, rsaKeyPair(), AK_ATTRIBUTES);
    }

    public static Certification certify(byte[] extraData, KeyPair appKey, long appAttributes, KeyPair signer, long signerAttributes) {
        byte[] keyPublic = tpmtPublic(appKey.getPublic(), appAttributes);
        byte[] akPublic = tpmtPublic(signer.getPublic(), signerAttributes);
        byte[] certifyInfo = certifyInfo(extraData, name(keyPublic));
        byte[] signature = sign(signer.getPrivate(), certifyInfo);
        return new Certification(appKey, signer, keyPublic, akPublic, certifyInfo, signature);
    }

    private static byte[] unsigned(BigInteger value, int length) {
        byte[] bytes = value.toByteArray();
        if (bytes.length == length) {
            return bytes;
        }
        byte[] result = new byte[length];
        if (bytes.length > length) {
            System.arraycopy(bytes, bytes.length - length, result, 0, length);
        } else {
            System.arraycopy(bytes, 0, result, length - bytes.length, bytes.length);
        }
        return result;
    }

    private static void u16(ByteArrayOutputStream out, int value) {
        out.write((value >> 8) & 0xFF);
        out.write(value & 0xFF);
    }

    private static void u32(ByteArrayOutputStream out, long value) {
        out.write((int) ((value >> 24) & 0xFF));
        out.write((int) ((value >> 16) & 0xFF));
        out.write((int) ((value >> 8) & 0xFF));
        out.write((int) (value & 0xFF));
    }

    private static void tpm2b(ByteArrayOutputStream out, byte[] value) {
        u16(out, value.length);
        out.write(value, 0, value.length);
    }

    /**
     * Key certification structures and the keys behind them.
     */
    public static final class Certification {
        public final KeyPair appKey;
        public final KeyPair signer;
        public byte[] keyPublic;
        public byte[] akPublic;
        public byte[] certifyInfo;
        public byte[] signature;

        Certification(KeyPair appKey, KeyPair signer, byte[] keyPublic, byte[] akPublic, byte[] certifyInfo, byte[] signature) {
            this.appKey = appKey;
            this.signer = signer;
            this.keyPublic = keyPublic;
            this.akPublic = akPublic;
            this.certifyInfo = certifyInfo;
            this.signature = signature;
        }

        public String appJkt() {
            return jkt(appKey.getPublic());
        }

        public JSONObject toJson() {
            return new JSONObject()
                    .put("certify_info", AttestationUtil.base64Url(certifyInfo))
                    .put("signature", AttestationUtil.base64Url(signature))
                    .put("key_public", AttestationUtil.base64Url(keyPublic))
                    .put("ak_public", AttestationUtil.base64Url(akPublic));
        }
    }
}
