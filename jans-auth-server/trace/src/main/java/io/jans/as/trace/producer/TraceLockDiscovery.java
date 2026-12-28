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

final class TraceLockDiscovery {

    private static final Logger LOG = LoggerFactory.getLogger(TraceLockDiscovery.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration CACHE_TTL = Duration.ofMinutes(5);
    private static final Duration RETRY_DELAY = Duration.ofSeconds(10);

    private String lastDiscoveryUrl;
    private String endpoint;
    private Instant refreshAt = Instant.EPOCH;

    private static class Http {
        private static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(REQUEST_TIMEOUT).build();
    }

    String resolve(String discoveryUrl) {
        if (discoveryUrl.equals(lastDiscoveryUrl) && Instant.now().isBefore(refreshAt)) {
            return endpoint;
        }

        lastDiscoveryUrl = discoveryUrl;
        endpoint = null;
        refreshAt = Instant.now().plus(RETRY_DELAY);
        try {
            TraceUrlValidator.requireSecure(discoveryUrl, "traceLockDiscoveryUrl");
            URI discovery = URI.create(discoveryUrl);
            requireNoUserInfoOrFragment(discovery);
            HttpRequest request = HttpRequest.newBuilder(discovery).timeout(REQUEST_TIMEOUT)
                    .header("Accept", "application/json").GET().build();
            HttpResponse<String> response = Http.CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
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
            refreshAt = Instant.now().plus(CACHE_TTL);
            return endpoint;
        } catch (IOException | IllegalArgumentException e) {
            LOG.warn("Could not resolve the Lock TRACE ingestion endpoint: {}", e.getMessage());
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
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
