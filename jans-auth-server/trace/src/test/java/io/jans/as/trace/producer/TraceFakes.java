/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.trace.producer;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

import io.jans.as.common.service.common.EncryptionService;
import io.jans.as.model.configuration.AppConfiguration;

/** Test doubles without a mocking library, so the tests run on any JDK. */
final class TraceFakes {

    private TraceFakes() {
    }

    static final String DISCOVERY_URL = "https://lock.example.org/.well-known/govops-trace-configuration";

    static AppConfiguration configured(Path dir) {
        AppConfiguration conf = new AppConfiguration();
        conf.setIssuer("https://idp.example.org");
        conf.setTokenEndpoint("https://idp.example.org/jans-auth/restv1/token");
        conf.setFeatureFlags(List.of("trace_emission"));
        conf.setTraceProducerId("jans-auth");
        conf.setTraceLockDiscoveryUrl(DISCOVERY_URL);
        conf.setTraceSigningKey(dir.resolve("trace.bcfks").toString());
        conf.setTraceSigningKeyAlias("auth-trace-1");
        conf.setTraceSigningKeyPassword("enc-key-password");
        conf.setTraceClientId("trace-client");
        conf.setTraceClientPassword("enc-client-secret");
        return conf;
    }

    static final class FakeEncryption extends EncryptionService {
        @Override
        public String decrypt(String encryptedString) {
            return "decrypted-" + encryptedString;
        }
    }

    static final class FakeTokenService extends TraceLockTokenService {
        String token = "at";
        int requests;
        int invalidations;

        @Override
        public String getAccessToken(TraceSettings settings) {
            requests++;
            return token;
        }

        @Override
        public void invalidate() {
            invalidations++;
        }
    }

    static final class RecordingTransport extends TraceLockTransport {
        final List<String> delivered = new ArrayList<>();
        Outcome outcome = Outcome.ACCEPTED;

        @Override
        public Outcome deliver(String endpoint, String recordJson, TraceSettings signedUnder, Supplier<TraceSettings> liveSettings) {
            delivered.add(recordJson);
            return outcome;
        }
    }
}
