/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.server.attestation;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.text.ParseException;
import java.util.Base64;
import java.util.Map;
import java.util.regex.Pattern;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.jwk.JWK;

/**
 * Small helpers shared by the attestation verifiers: digests, encodings, random identifiers and RFC 7638 thumbprints.
 */
public final class AttestationUtil {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Pattern HEX = Pattern.compile("^(?:[0-9a-fA-F]{2})+$");
    private static final Base64.Encoder B64URL = Base64.getUrlEncoder().withoutPadding();

    private AttestationUtil() {
    }

    public static String randomBase64Url(int bytes) {
        byte[] buffer = new byte[bytes];
        RANDOM.nextBytes(buffer);
        return B64URL.encodeToString(buffer);
    }

    public static String base64Url(byte[] bytes) {
        return B64URL.encodeToString(bytes);
    }

    public static byte[] sha256(byte[] data) {
        return digest("SHA-256", data);
    }

    public static byte[] digest(String algorithm, byte[] data) {
        try {
            return MessageDigest.getInstance(algorithm).digest(data);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Digest algorithm is not available: " + algorithm, e);
        }
    }

    /**
     * {@code sha256:<base64url>} digest of a UTF-8 string, the form used for evidence and verifier result digests.
     */
    public static String sha256Digest(String value) {
        if (value == null) {
            return null;
        }
        return "sha256:" + base64Url(sha256(value.getBytes(StandardCharsets.UTF_8)));
    }

    /**
     * Decodes a binary value that a verifier may encode as hex, base64url or base64.
     *
     * @return decoded bytes, or {@code null} when the value is not decodable
     */
    public static byte[] decodeFlexible(String value) {
        if (value == null || value.isEmpty()) {
            return null;
        }
        if (HEX.matcher(value).matches()) {
            byte[] result = new byte[value.length() / 2];
            for (int i = 0; i < result.length; i++) {
                result[i] = (byte) Integer.parseInt(value.substring(2 * i, 2 * i + 2), 16);
            }
            return result;
        }
        try {
            return Base64.getUrlDecoder().decode(value);
        } catch (IllegalArgumentException e) {
            try {
                return Base64.getDecoder().decode(value);
            } catch (IllegalArgumentException e2) {
                return null;
            }
        }
    }

    /**
     * Decodes a base64url (or base64) value.
     *
     * @return decoded bytes, or {@code null} when the value is not valid base64url / base64
     */
    public static byte[] decodeBase64(String value) {
        if (value == null) {
            return null;
        }
        try {
            return Base64.getUrlDecoder().decode(value);
        } catch (IllegalArgumentException e) {
            try {
                return Base64.getDecoder().decode(value);
            } catch (IllegalArgumentException e2) {
                return null;
            }
        }
    }

    /**
     * RFC 7638 thumbprint (SHA-256, base64url) of a public JWK. Rejects JWKs with private or symmetric material.
     *
     * @throws IllegalArgumentException the JWK is invalid, private or symmetric
     */
    public static String thumbprint(Map<String, Object> jwkJson) {
        try {
            JWK jwk = JWK.parse(jwkJson);
            return thumbprint(jwk);
        } catch (ParseException e) {
            throw new IllegalArgumentException("Invalid JWK: " + e.getMessage(), e);
        }
    }

    public static String thumbprint(JWK jwk) {
        if (jwk.isPrivate()) {
            throw new IllegalArgumentException("JWK must not contain private key material");
        }
        if (!"RSA".equals(jwk.getKeyType().getValue()) && !"EC".equals(jwk.getKeyType().getValue())
                && !"OKP".equals(jwk.getKeyType().getValue())) {
            throw new IllegalArgumentException("JWK key type is not supported: " + jwk.getKeyType());
        }
        try {
            return jwk.computeThumbprint().toString();
        } catch (JOSEException e) {
            throw new IllegalArgumentException("Failed to compute JWK thumbprint: " + e.getMessage(), e);
        }
    }

    /**
     * Constant-time comparison of two strings (null-safe).
     */
    public static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }
}
