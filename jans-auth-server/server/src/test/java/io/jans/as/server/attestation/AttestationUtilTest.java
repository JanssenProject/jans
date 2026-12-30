/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.server.attestation;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;
import static org.testng.Assert.expectThrows;

import java.util.HashMap;
import java.util.Map;

import org.json.JSONObject;
import org.testng.annotations.Test;

public class AttestationUtilTest {

    @Test
    public void thumbprint_matchesRfc7638Example() {
        Map<String, Object> jwk = new HashMap<>();
        jwk.put("kty", "RSA");
        jwk.put("e", "AQAB");
        jwk.put("n", "0vx7agoebGcQSuuPiLJXZptN9nndrQmbXEps2aiAFbWhM78LhWx4cbbfAAtVT86zwu1RK7aPFFxuhDR1L6tSoc_BJECPebWKRXjBZCiFV4n3oknjhMs"
                + "tn64tZ_2W-5JsGY4Hc5n9yBXArwl93lqt7_RN5w6Cf0h4QyQ5v-65YGjQR0_FDW2QvzqY368QQMicAtaSqzs8KJZgnYb9c7d0zgdAZHzu6qMQvRL5hajr"
                + "n1n91CbOpbISD08qNLyrdkt-bFTWhAI4vMQFh6WeZu0fM4lFd2NcRwr3XPksINHaQ-G_xBniIqbw0Ls1jF44-csFCur-kEgU8awapJzKnqDKgw");

        assertEquals(AttestationUtil.thumbprint(jwk), "NzbLsXh8uDCcd-6MNwXF4W_7noWXFZAfHkxZsRGC9Xs");
    }

    @Test
    public void thumbprint_rejectsPrivateAndSymmetricKeys() {
        TestJwtSigner signer = new TestJwtSigner("k");
        Map<String, Object> privateJwk = signer.getKey().toJSONObject();
        Map<String, Object> octJwk = new JSONObject().put("kty", "oct").put("k", "c2VjcmV0").toMap();

        expectThrows(IllegalArgumentException.class, () -> AttestationUtil.thumbprint(privateJwk));
        expectThrows(IllegalArgumentException.class, () -> AttestationUtil.thumbprint(octJwk));
        expectThrows(IllegalArgumentException.class, () -> AttestationUtil.thumbprint(new JSONObject().put("kty", "EC").toMap()));
    }

    @Test
    public void decodeFlexible_acceptsHexBase64UrlAndBase64() {
        assertEquals(AttestationUtil.decodeFlexible("0aff"), new byte[]{0x0a, (byte) 0xff});
        assertEquals(AttestationUtil.decodeFlexible("_-8"), new byte[]{(byte) 0xff, (byte) 0xef});
        assertEquals(AttestationUtil.decodeFlexible("/+8="), new byte[]{(byte) 0xff, (byte) 0xef});
        assertNull(AttestationUtil.decodeFlexible(""));
        assertNull(AttestationUtil.decodeFlexible("***"));
    }

    @Test
    public void sha256Digest_isPrefixedBase64Url() {
        assertEquals(AttestationUtil.sha256Digest("abc"), "sha256:ungWv48Bz-pBQUDeXa4iI7ADYaOWF3qctBD_YfIAFa0");
        assertNull(AttestationUtil.sha256Digest(null));
    }

    @Test
    public void randomBase64Url_isUnpaddedAndUnique() {
        String a = AttestationUtil.randomBase64Url(32);
        String b = AttestationUtil.randomBase64Url(32);

        assertEquals(a.length(), 43);
        assertFalse(a.contains("="));
        assertFalse(a.equals(b));
    }

    @Test
    public void constantTimeEquals_isNullSafe() {
        assertTrue(AttestationUtil.constantTimeEquals("a", "a"));
        assertFalse(AttestationUtil.constantTimeEquals("a", "b"));
        assertFalse(AttestationUtil.constantTimeEquals(null, "a"));
    }
}
