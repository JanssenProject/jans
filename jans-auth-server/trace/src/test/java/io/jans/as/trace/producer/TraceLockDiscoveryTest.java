/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.trace.producer;

import com.sun.net.httpserver.HttpServer;
import org.testng.annotations.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

public class TraceLockDiscoveryTest {

    @Test
    public void resolvesAndCachesOnlySameOriginIngestionEndpoints() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        int otherPort = port == 65535 ? port - 1 : port + 1;
        String origin = "http://127.0.0.1:" + port;
        String path = "/.well-known/govops-trace-configuration";
        String tracePath = "/jans-lock/api/v1/audit/trace";
        String endpoint = origin + tracePath;
        Map<String, String> otherOrigins = Map.of(
                "scheme", "https://127.0.0.1:" + port + tracePath,
                "host", "http://localhost:" + port + tracePath,
                "port", "http://127.0.0.1:" + otherPort + tracePath);
        AtomicInteger requests = new AtomicInteger();
        server.createContext(path, exchange -> {
            requests.incrementAndGet();
            String query = exchange.getRequestURI().getQuery();
            String advertised = query == null ? endpoint : otherOrigins.get(query);
            byte[] body = ("{\"audit\":{\"trace_endpoint\":\"" + advertised + "\"}}").getBytes(StandardCharsets.UTF_8);
            try {
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            TraceLockDiscovery discovery = new TraceLockDiscovery();
            assertEquals(discovery.resolve(origin + path), endpoint);
            assertEquals(discovery.resolve(origin + path), endpoint);
            assertEquals(requests.get(), 1);
            for (String component : otherOrigins.keySet()) {
                assertNull(discovery.resolve(origin + path + "?" + component), "Different " + component + " must be rejected");
            }
            assertEquals(requests.get(), 4);
        } finally {
            server.stop(0);
        }
    }

    @Test
    public void retriesDiscoveryAfterTheNegativeCacheExpires() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String url = "http://127.0.0.1:" + server.getAddress().getPort();
        String endpoint = url + "/audit/trace";
        AtomicInteger requests = new AtomicInteger();
        server.createContext("/discovery", exchange -> {
            try {
                if (requests.incrementAndGet() == 1) {
                    exchange.sendResponseHeaders(503, -1);
                } else {
                    byte[] body = ("{\"audit\":{\"trace_endpoint\":\"" + endpoint + "\"}}").getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                }
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            AtomicReference<Instant> now = new AtomicReference<>(Instant.EPOCH);
            TraceLockDiscovery discovery = new TraceLockDiscovery(now::get, Duration.ofSeconds(5));
            assertNull(discovery.resolve(url + "/discovery"));
            now.updateAndGet(value -> value.plusSeconds(9));
            assertNull(discovery.resolve(url + "/discovery"));
            assertEquals(requests.get(), 1);
            now.updateAndGet(value -> value.plusSeconds(1));
            assertEquals(discovery.resolve(url + "/discovery"), endpoint);
            assertEquals(requests.get(), 2);
        } finally {
            server.stop(0);
        }
    }

    @Test(timeOut = 8000)
    public void boundsTheWaitForTheDiscoveryResponseBody() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicBoolean headersSent = new AtomicBoolean();
        CountDownLatch finishResponse = new CountDownLatch(1);
        server.createContext("/discovery", exchange -> {
            try {
                exchange.sendResponseHeaders(200, 1);
                headersSent.set(true);
                finishResponse.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/discovery";
            TraceLockDiscovery discovery = new TraceLockDiscovery(Instant::now, Duration.ofSeconds(2));
            assertNull(discovery.resolve(url));
            assertTrue(headersSent.get(), "The client should time out while waiting for the body");
        } finally {
            finishResponse.countDown();
            server.stop(0);
        }
    }
}
