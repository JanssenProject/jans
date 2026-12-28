/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.server.attestation;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;
import static org.testng.Assert.expectThrows;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.slf4j.LoggerFactory;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import io.jans.as.model.configuration.AppConfiguration;
import io.jans.as.model.configuration.AttestationVerifierProfile;

public class VerifierHttpClientTest {

    private static final String ENDPOINT = "https://verifier.example.org/attest/SevSnpVm";

    private AppConfiguration appConfiguration;
    private FakeClient client;

    @BeforeMethod
    public void setUp() {
        appConfiguration = new AppConfiguration();
        AttestationVerifierProfile profile = new AttestationVerifierProfile();
        profile.setKind("azure-maa");
        profile.setVerifierEndpoints(Collections.singletonList("https://verifier.example.org/attest"));
        appConfiguration.setAttestationVerifierProfiles(Collections.singletonList(profile));
        appConfiguration.setAttestationVerifierCircuitBreakerThreshold(2);
        appConfiguration.setAttestationVerifierCircuitBreakerOpenSeconds(30);
        appConfiguration.setAttestationVerifierMaxResponseSize(64);

        client = new FakeClient();
        client.setAppConfiguration(appConfiguration);
        client.setLog(LoggerFactory.getLogger(VerifierHttpClientTest.class));
    }

    @Test
    public void post_toAllowedEndpoint_returnsBody() {
        client.respond(200, "{\"token\":\"t\"}");

        VerifierHttpClient.VerifierResponse response = client.post(ENDPOINT, "{}", null, 1000);

        assertEquals(response.getStatus(), 200);
        assertEquals(response.getBody(), "{\"token\":\"t\"}");
        assertTrue(response.isSuccess());
        assertEquals(client.requests.get(0).headers().firstValue("Content-Type").orElse(null), "application/json");
    }

    @Test
    public void post_hostNotInAnyProfile_isRefusedWithoutCall() {
        expectThrows(VerifierUnavailableException.class, () -> client.post("https://attacker.example.org/attest", "{}", null, 1000));
        assertTrue(client.requests.isEmpty());
    }

    @Test
    public void post_pathOutsideAllowedPrefix_isRefused() {
        expectThrows(VerifierUnavailableException.class, () -> client.post("https://verifier.example.org/attestation-other", "{}", null, 1000));
        expectThrows(VerifierUnavailableException.class, () -> client.post("https://verifier.example.org/admin", "{}", null, 1000));
    }

    @Test
    public void post_plainHttpOrUserInfo_isRefused() {
        expectThrows(VerifierUnavailableException.class, () -> client.post("http://verifier.example.org/attest/x", "{}", null, 1000));
        expectThrows(VerifierUnavailableException.class, () -> client.post("https://user@verifier.example.org/attest/x", "{}", null, 1000));
        expectThrows(VerifierUnavailableException.class, () -> client.post("https://verifier.example.org:8443/attest/x", "{}", null, 1000));
    }

    @Test
    public void post_redirect_isNotFollowed() {
        client.respond(302, "");

        expectThrows(VerifierUnavailableException.class, () -> client.post(ENDPOINT, "{}", null, 1000));
        assertEquals(client.requests.size(), 1);
    }

    @Test
    public void post_serverError_isVerifierUnavailable() {
        client.respond(503, "busy");

        expectThrows(VerifierUnavailableException.class, () -> client.post(ENDPOINT, "{}", null, 1000));
    }

    @Test
    public void post_clientError_isReturnedForTheScriptToJudge() {
        client.respond(400, "{\"error\":\"invalid evidence\"}");

        VerifierHttpClient.VerifierResponse response = client.post(ENDPOINT, "{}", null, 1000);

        assertEquals(response.getStatus(), 400);
        assertFalse(response.isSuccess());
    }

    @Test
    public void post_oversizedResponse_isVerifierUnavailable() {
        client.respond(200, new String(new char[65]).replace('\0', 'x'));

        expectThrows(VerifierUnavailableException.class, () -> client.post(ENDPOINT, "{}", null, 1000));
    }

    @Test
    public void post_ioFailure_isVerifierUnavailable() {
        client.failWith(new IOException("connect timed out"));

        expectThrows(VerifierUnavailableException.class, () -> client.post(ENDPOINT, "{}", null, 1000));
    }

    @Test
    public void post_timeoutIsBoundedAndHeadersPassed() {
        client.respond(200, "{}");

        client.post(ENDPOINT, "{}", Collections.singletonMap("x-api-key", "secret"), 999_999);

        HttpRequest request = client.requests.get(0);
        assertEquals(request.timeout().get().toMillis(), 60_000L);
        assertEquals(request.headers().firstValue("x-api-key").orElse(null), "secret");
    }

    @Test
    public void circuitBreaker_opensAfterThresholdAndBlocksCalls() {
        client.respond(500, "");
        expectThrows(VerifierUnavailableException.class, () -> client.post(ENDPOINT, "{}", null, 1000));
        expectThrows(VerifierUnavailableException.class, () -> client.post(ENDPOINT, "{}", null, 1000));
        client.respond(200, "{}");

        expectThrows(VerifierUnavailableException.class, () -> client.post(ENDPOINT, "{}", null, 1000));
        assertEquals(client.requests.size(), 2);
    }

    @Test
    public void circuitState_halfOpensAfterOpenPeriodAndClosesOnSuccess() {
        VerifierHttpClient.CircuitState state = new VerifierHttpClient.CircuitState();
        state.recordFailure(0, 1, 30);

        assertFalse(state.allowCall(10_000));
        assertTrue(state.allowCall(31_000));
        assertFalse(state.allowCall(31_001));
        state.recordSuccess();
        assertTrue(state.allowCall(31_002));
    }

    @Test
    public void post_tooManyRequests_isVerifierUnavailable() {
        client.respond(429, "slow down");

        expectThrows(VerifierUnavailableException.class, () -> client.post(ENDPOINT, "{}", null, 1000));
    }

    @Test
    public void post_bodyStallsAfterHeaders_failsWithinTheTimeout() {
        client.respondWithStalledBody(200);

        long start = System.nanoTime();
        expectThrows(VerifierUnavailableException.class, () -> client.post(ENDPOINT, "{}", null, 200));

        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 5_000);
    }

    @Test
    public void post_interrupted_keepsInterruptFlagAndReleasesHalfOpenTrial() {
        client.failWithInterrupt();

        try {
            expectThrows(VerifierUnavailableException.class, () -> client.post(ENDPOINT, "{}", null, 1000));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    public void circuitState_releasedTrial_allowsNextTrial() {
        VerifierHttpClient.CircuitState state = new VerifierHttpClient.CircuitState();
        state.recordFailure(0, 1, 30);
        assertTrue(state.allowCall(31_000));
        assertFalse(state.allowCall(31_001));

        state.releaseTrial();

        assertTrue(state.allowCall(31_002));
    }

    @Test
    public void get_requiresHttpsButNotTheEndpointAllowlist() {
        client.respond(200, "{\"keys\":[]}");

        assertEquals(client.get("https://jwks.example.org/certs", 1000).getStatus(), 200);
        expectThrows(VerifierUnavailableException.class, () -> client.get("http://jwks.example.org/certs", 1000));
    }

    @Test
    public void matchesEndpoint_comparesHostPortAndPathPrefix() {
        assertTrue(VerifierHttpClient.matchesEndpoint(URI.create("https://v.example.org/attest/a"), "https://v.example.org/attest"));
        assertTrue(VerifierHttpClient.matchesEndpoint(URI.create("https://v.example.org/attest"), "https://v.example.org/attest/"));
        assertTrue(VerifierHttpClient.matchesEndpoint(URI.create("https://V.EXAMPLE.ORG/x"), "https://v.example.org"));
        assertFalse(VerifierHttpClient.matchesEndpoint(URI.create("https://v.example.org.evil.org/attest"), "https://v.example.org/attest"));
        assertFalse(VerifierHttpClient.matchesEndpoint(URI.create("https://v.example.org/attest"), "http://v.example.org/attest"));
        assertFalse(VerifierHttpClient.matchesEndpoint(URI.create("https://v.example.org/attest"), null));
    }

    /**
     * Replaces the network with scripted responses.
     */
    private static class FakeClient extends VerifierHttpClient {
        private final List<HttpRequest> requests = new ArrayList<>();
        private int status;
        private String body;
        private IOException failure;
        private boolean interrupt;
        private boolean stallBody;

        void respond(int status, String body) {
            this.status = status;
            this.body = body;
            this.failure = null;
            this.interrupt = false;
            this.stallBody = false;
        }

        void respondWithStalledBody(int status) {
            respond(status, "");
            this.stallBody = true;
        }

        void failWithInterrupt() {
            this.interrupt = true;
        }

        void failWith(IOException failure) {
            this.failure = failure;
        }

        @Override
        protected RawResponse send(HttpRequest request) throws IOException, InterruptedException {
            requests.add(request);
            if (failure != null) {
                throw failure;
            }
            if (interrupt) {
                throw new InterruptedException("interrupted");
            }
            if (stallBody) {
                return new RawResponse(status, new PipedInputStream(new PipedOutputStream()));
            }
            return new RawResponse(status, new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
        }
    }
}
