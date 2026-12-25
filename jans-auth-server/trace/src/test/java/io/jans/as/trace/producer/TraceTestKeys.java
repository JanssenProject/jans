/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.trace.producer;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.GeneralSecurityException;

import io.jans.util.security.SecurityProviderUtility;

final class TraceTestKeys {

    private TraceTestKeys() {
    }

    static KeyPair newKeyPair() {
        SecurityProviderUtility.installBCProvider(true);
        try {
            return KeyPairGenerator.getInstance("Ed25519", SecurityProviderUtility.getBCProvider()).generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
