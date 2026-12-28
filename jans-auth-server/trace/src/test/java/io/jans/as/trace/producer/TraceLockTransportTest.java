/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.trace.producer;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import jakarta.ws.rs.ProcessingException;

public class TraceLockTransportTest {

    private static final String ENDPOINT = "https://lock.example.org/jans-lock/api/v1/audit/trace";

    private static final TraceSettings SETTINGS = new TraceSettings("https://idp.example.org", "jans-auth",
            "https://lock.example.org/.well-known/govops-trace-configuration", "/tmp/key.bcfks", "auth-trace-1", "enc",
            "first_observed", "https://idp.example.org/jans-auth/restv1/token", "trace-client", "enc-secret");

    private TraceFakes.FakeTokenService tokenService;
    private TraceLockTransport transport;
    private Deque<Object> responses;
    private List<Long> sleeps;
    private AtomicInteger posts;

    @BeforeMethod
    public void setUp() {
        tokenService = new TraceFakes.FakeTokenService();
        transport = new TraceLockTransport(tokenService);
        responses = new ArrayDeque<>();
        sleeps = new ArrayList<>();
        posts = new AtomicInteger();
        transport.sleeper = sleeps::add;
        transport.jitter = () -> 1.0;
        transport.poster = (endpoint, token, json) -> {
            posts.incrementAndGet();
            Object next = responses.isEmpty() ? new TraceLockTransport.PostResult(500, null, null) : responses.poll();
            if (next instanceof RuntimeException) {
                throw (RuntimeException) next;
            }
            return (TraceLockTransport.PostResult) next;
        };
    }

    @Test
    public void acceptedAfterServerErrorAndNetworkFailure() {
        responses.add(new TraceLockTransport.PostResult(503, null, null));
        responses.add(new ProcessingException("connection refused"));
        responses.add(new TraceLockTransport.PostResult(201, null, null));

        assertEquals(transport.deliver(ENDPOINT, "{}", SETTINGS, () -> SETTINGS), TraceLockTransport.Outcome.ACCEPTED);
        assertEquals(posts.get(), 3);
        assertEquals(sleeps, List.of(1_000L, 2_000L));
    }

    @Test
    public void settingsChangedWhileGettingTokenStopsBeforePost() {
        AtomicInteger checks = new AtomicInteger();
        java.util.function.Supplier<TraceSettings> live = () -> checks.incrementAndGet() == 1 ? SETTINGS : null;

        assertEquals(transport.deliver(ENDPOINT, "{}", SETTINGS, live), TraceLockTransport.Outcome.NOT_CONFIGURED);
        assertEquals(posts.get(), 0);
        assertEquals(tokenService.requests, 1);
    }

    @Test
    public void badRequestIsNotRetried() {
        responses.add(new TraceLockTransport.PostResult(400, null, "{\"error\":\"invalid_assertion\"}"));

        assertEquals(transport.deliver(ENDPOINT, "{}", SETTINGS, () -> SETTINGS), TraceLockTransport.Outcome.REJECTED);
        assertEquals(posts.get(), 1);
    }

    @Test
    public void unauthorizedDropsTokenAndRetries() {
        responses.add(new TraceLockTransport.PostResult(401, null, null));
        responses.add(new TraceLockTransport.PostResult(200, null, null));

        assertEquals(transport.deliver(ENDPOINT, "{}", SETTINGS, () -> SETTINGS), TraceLockTransport.Outcome.ACCEPTED);
        assertEquals(tokenService.invalidations, 1);
    }

    @Test
    public void exhaustedAfterMaxAttempts() {
        assertEquals(transport.deliver(ENDPOINT, "{}", SETTINGS, () -> SETTINGS), TraceLockTransport.Outcome.EXHAUSTED);
        assertEquals(posts.get(), TraceLockTransport.MAX_ATTEMPTS);
        long total = sleeps.stream().mapToLong(Long::longValue).sum();
        assertTrue(total >= 60_000L, "retry window should cover a Lock restart, was " + total);
    }

    @Test
    public void settingsChangeStopsDelivery() {
        TraceSettings changed = new TraceSettings("https://idp.example.org", "jans-auth",
                "https://other.example.org/.well-known/govops-trace-configuration", "/tmp/key.bcfks", "auth-trace-1", "enc", "first_observed",
                "https://idp.example.org/jans-auth/restv1/token", "trace-client", "enc-secret");

        assertEquals(transport.deliver(ENDPOINT, "{}", SETTINGS, () -> changed), TraceLockTransport.Outcome.NOT_CONFIGURED);
        assertEquals(posts.get(), 0);
        assertEquals(tokenService.requests, 0);
    }

    @Test
    public void insecureEndpointIsNotUsed() {
        assertEquals(transport.deliver("http://lock.example.org/audit/trace", "{}", SETTINGS, () -> SETTINGS),
                TraceLockTransport.Outcome.NOT_CONFIGURED);
        assertEquals(posts.get(), 0);
    }

    @Test
    public void retryableMemberWinsOverStatus() {
        assertFalse(TraceLockTransport.isRetryable(503, "{\"error\":{\"retryable\":false}}"));
        assertTrue(TraceLockTransport.isRetryable(409, "{\"retryable\":true}"));
        assertEquals(TraceLockTransport.parseRetryAfterMillis("3", Instant.now()), 3_000L);
    }
}
