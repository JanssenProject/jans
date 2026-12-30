/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.trace.producer;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNull;

import java.lang.reflect.Field;
import java.util.concurrent.atomic.AtomicInteger;

import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import io.jans.as.client.TokenResponse;

public class TraceLockTokenServiceTest {

    private static final TraceSettings SETTINGS = new TraceSettings("https://idp.example.org", "jans-auth",
            "https://lock.example.org/audit/trace", "/tmp/key.bcfks", "auth-trace-1", "enc", "first_observed",
            "https://idp.example.org/jans-auth/restv1/token", "trace-client", "enc-secret");

    private TraceLockTokenService service;
    private AtomicInteger requests;
    private TokenResponse response;

    @BeforeMethod
    public void setUp() throws Exception {
        service = new TraceLockTokenService();
        TraceFakes.FakeEncryption encryption = new TraceFakes.FakeEncryption();
        Field field = TraceLockTokenService.class.getDeclaredField("encryptionService");
        field.setAccessible(true);
        field.set(service, encryption);
        requests = new AtomicInteger();
        response = new TokenResponse();
        response.setStatus(200);
        response.setAccessToken("at-1");
        response.setExpiresIn(300);
        service.requester = (endpoint, clientId, secret) -> {
            requests.incrementAndGet();
            return response;
        };
    }

    @Test
    public void tokenIsCachedPerCredentials() {
        assertEquals(service.getAccessToken(SETTINGS), "at-1");
        assertEquals(service.getAccessToken(SETTINGS), "at-1");
        assertEquals(requests.get(), 1);

        service.invalidate();
        service.getAccessToken(SETTINGS);
        assertEquals(requests.get(), 2);
    }

    @Test
    public void failedRequestReturnsNull() {
        response.setStatus(401);
        assertNull(service.getAccessToken(SETTINGS));
    }

    @Test
    public void insecureTokenEndpointIsRefused() {
        TraceSettings insecure = new TraceSettings("https://idp.example.org", "jans-auth",
                "https://lock.example.org/audit/trace", "/tmp/key.bcfks", "auth-trace-1", "enc", "first_observed",
                "http://idp.example.org/jans-auth/restv1/token", "trace-client", "enc-secret");
        assertNull(service.getAccessToken(insecure));
        assertEquals(requests.get(), 0);
    }
}
