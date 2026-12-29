/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2025, Janssen Project
 */
package io.jans.as.model.crypto;

import io.jans.as.model.jwk.Algorithm;
import io.jans.as.model.jwk.JWKParameter;
import io.jans.as.model.util.Base64Util;
import io.jans.util.security.SecurityProviderUtility;
import org.json.JSONObject;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import java.io.File;
import java.math.BigInteger;
import java.nio.file.Files;

import static org.testng.Assert.assertEquals;

public class AuthCryptoProviderTest {

    private static final String SECRET = "secret";
    private static final String DN_NAME = "CN=Jans Auth CA Certificates";

    private File keyStoreDir;
    private AuthCryptoProvider cryptoProvider;

    @BeforeClass
    public void setUp() throws Exception {
        SecurityProviderUtility.installBCProvider(true);

        keyStoreDir = Files.createTempDirectory("auth-crypto-provider-test-").toFile();
        File keyStoreFile = new File(keyStoreDir, "keystore.p12");
        cryptoProvider = new AuthCryptoProvider(keyStoreFile.getAbsolutePath(), SECRET, DN_NAME);
    }

    @AfterClass
    public void tearDown() {
        File[] files = keyStoreDir.listFiles();
        if (files != null) {
            for (File file : files) {
                file.delete();
            }
        }
        keyStoreDir.delete();
    }

    @Test
    public void defaultRsaKeyLength_is3072() {
        assertEquals(AbstractCryptoProvider.DEFAULT_RSA_KEY_LENGTH, 3072);
    }

    @Test
    public void generateKey_whenKeyLengthNotSpecified_shouldGenerateRsaKeyWithDefaultLength() throws Exception {
        JSONObject key = cryptoProvider.generateKey(Algorithm.RS256, expiration());

        assertEquals(modulusBitLength(key), 3072);
    }

    @Test
    public void generateKey_whenKeyLengthSpecified_shouldGenerateRsaKeyWithRequestedLength() throws Exception {
        JSONObject key = cryptoProvider.generateKey(Algorithm.RS256, expiration(), 2048);

        assertEquals(modulusBitLength(key), 2048);
    }

    private static long expiration() {
        return System.currentTimeMillis() + 60 * 60 * 1000L;
    }

    private static int modulusBitLength(JSONObject key) {
        byte[] modulus = Base64Util.base64urldecode(key.getString(JWKParameter.MODULUS));
        return new BigInteger(1, modulus).bitLength();
    }
}
