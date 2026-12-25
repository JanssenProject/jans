/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.trace.producer;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.security.GeneralSecurityException;
import java.security.Key;
import java.security.KeyStore;
import java.security.PrivateKey;

import io.jans.util.security.SecurityProviderUtility;

/**
 * Loads the Ed25519 TRACE producer key from a BCFKS key store.
 */
public final class TraceKeyLoader {

    static final String KEYSTORE_TYPE = "BCFKS";
    static final String KEY_ALGORITHM = "Ed25519";
    static final String KEY_ALGORITHM_GENERIC = "EdDSA";

    private TraceKeyLoader() {
    }

    /**
     * @param path BCFKS key store file
     * @param password key store password, also used for the key entry
     * @param alias key alias
     * @return the Ed25519 private key stored under the alias
     * @throws IllegalStateException if the file, alias or key type is wrong
     */
    public static PrivateKey load(String path, char[] password, String alias) {
        try {
            KeyStore keyStore = KeyStore.getInstance(KEYSTORE_TYPE, SecurityProviderUtility.getBCProvider());
            try (InputStream in = Files.newInputStream(Paths.get(path))) {
                keyStore.load(in, password);
            }
            Key key = keyStore.getKey(alias, password);
            if (!(key instanceof PrivateKey) || !(KEY_ALGORITHM.equals(key.getAlgorithm())
                    || KEY_ALGORITHM_GENERIC.equals(key.getAlgorithm()))) {
                throw new IllegalStateException("TRACE signing key '" + alias + "' is not an Ed25519 private key");
            }
            return (PrivateKey) key;
        } catch (IOException | GeneralSecurityException e) {
            throw new IllegalStateException("Cannot load TRACE signing key '" + alias + "'", e);
        }
    }
}
