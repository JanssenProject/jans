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
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNull;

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
}
