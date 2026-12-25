/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.trace.producer;

import static org.testng.Assert.assertEquals;

import java.io.InputStream;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.spec.PKCS8EncodedKeySpec;

import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.jans.util.security.SecurityProviderUtility;

/**
 * Pins the cross-check fixture shared with Lock and jans-fido2. Ed25519 signatures are deterministic, so the
 * canonical form and the signature must match byte for byte.
 */
public class TraceFixtureTest {

    private static final String PKCS8_PREFIX = "302e020100300506032b657004220420";

    @BeforeClass
    public void installProvider() {
        SecurityProviderUtility.installBCProvider(true);
    }

    @Test
    public void canonicalFormAndSignatureMatchFixture() throws Exception {
        JsonNode fixture;
        try (InputStream in = getClass().getResourceAsStream("trace-ed25519-fixture.json")) {
            fixture = new ObjectMapper().readTree(in);
        }
        JsonNode recordNode = fixture.get("record");

        assertEquals(TraceCanonicalizer.canonicalString(recordNode), fixture.get("canonical").asText());

        PrivateKey key = KeyFactory.getInstance("Ed25519", SecurityProviderUtility.getBCProvider())
                .generatePrivate(new PKCS8EncodedKeySpec(hex(PKCS8_PREFIX + fixture.get("seed").asText())));
        assertEquals(new TraceSigner(key).sign(recordNode), fixture.get("signature").asText());
    }

    private static byte[] hex(String value) {
        byte[] out = new byte[value.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(value.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }
}
