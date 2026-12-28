/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.trace.producer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

final class TraceLockDiscovery {

    private static final Logger LOG = LoggerFactory.getLogger(TraceLockDiscovery.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration CACHE_TTL = Duration.ofMinutes(5);
    static final Duration RETRY_DELAY = Duration.ofSeconds(10);

    private final Supplier<Instant> now;
    private final Duration requestTimeout;

    private String lastDiscoveryUrl;
    private String endpoint;
    private Instant refreshAt = Instant.EPOCH;

    private static class Http {
        private static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(REQUEST_TIMEOUT).build();
    }

    TraceLockDiscovery() {
        this(Instant::now, REQUEST_TIMEOUT);
    }

    TraceLockDiscovery(Supplier<Instant> now, Duration requestTimeout) {
        this.now = now;
        this.requestTimeout = requestTimeout;
    }

    String resolve(String discoveryUrl) {
        if (discoveryUrl.equals(lastDiscoveryUrl) && now.get().isBefore(refreshAt)) {
            return endpoint;
        }

        lastDiscoveryUrl = discoveryUrl;
        endpoint = null;
        refreshAt = now.get().plus(RETRY_DELAY);
        try {
            TraceUrlValidator.requireSecure(discoveryUrl, "traceLockDiscoveryUrl");
            URI discovery = URI.create(discoveryUrl);
            requireNoUserInfoOrFragment(discovery);
            HttpRequest request = HttpRequest.newBuilder(discovery).timeout(requestTimeout)
                    .header("Accept", "application/json").GET().build();
            HttpResponse<String> response = fetch(request);
            if (response.statusCode() != 200) {
                LOG.warn("Lock TRACE discovery returned HTTP {}", response.statusCode());
                return null;
            }

            JsonNode document = MAPPER.readTree(response.body());
            String advertised = document == null ? null : document.at("/audit/trace_endpoint").textValue();
            TraceUrlValidator.requireSecure(advertised, "audit.trace_endpoint");
            URI target = URI.create(advertised);
            requireNoUserInfoOrFragment(target);
            if (!discovery.getScheme().equalsIgnoreCase(target.getScheme())
                    || !discovery.getHost().equalsIgnoreCase(target.getHost())
                    || effectivePort(discovery) != effectivePort(target)) {
                LOG.warn("Lock TRACE ingestion endpoint must use the same origin as its discovery document");
                return null;
            }

            endpoint = advertised;
            refreshAt = now.get().plus(CACHE_TTL);
            return endpoint;
        } catch (IOException | IllegalArgumentException | ExecutionException | TimeoutException e) {
            LOG.warn("Could not resolve the Lock TRACE ingestion endpoint: {}", e.getMessage());
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    private HttpResponse<String> fetch(HttpRequest request)
            throws InterruptedException, ExecutionException, TimeoutException {
        CompletableFuture<HttpResponse<String>> response =
                Http.CLIENT.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        try {
            return response.get(requestTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException | InterruptedException e) {
            response.cancel(true);
            throw e;
        }
    }

    private static void requireNoUserInfoOrFragment(URI uri) {
        if (uri.getUserInfo() != null || uri.getFragment() != null) {
            throw new IllegalArgumentException("Lock TRACE URLs cannot contain user information or fragments");
        }
    }

    private static int effectivePort(URI uri) {
        if (uri.getPort() != -1) {
            return uri.getPort();
        }
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }
}
