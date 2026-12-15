/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.server.attestation;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;

import io.jans.as.model.configuration.AppConfiguration;
import io.jans.as.model.configuration.AttestationVerifierProfile;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * The only outbound HTTP path to platform verifiers (design §16.3): HTTPS only, destination must match a
 * {@code verifierEndpoints} entry of a configured verifier profile, redirects are never followed, connect and read
 * time are bounded, the response size is capped, header values are never logged, and repeated failures per host open
 * a circuit breaker. Every infrastructure failure surfaces as {@link VerifierUnavailableException}.
 */
@ApplicationScoped
public class VerifierHttpClient {

    public static final int DEFAULT_TIMEOUT_MS = 5000;
    private static final int MAX_TIMEOUT_MS = 60000;

    @Inject
    private Logger log;

    @Inject
    private AppConfiguration appConfiguration;

    private final Map<String, CircuitState> circuits = new ConcurrentHashMap<>();

    private volatile HttpClient httpClient;

    /**
     * POSTs {@code body} to a platform verifier endpoint.
     *
     * @return status and body of a non-redirect, non-5xx response (a 4xx is returned: it may carry the verifier's
     * rejection of the evidence, which the script turns into a verdict)
     * @throws VerifierUnavailableException destination not allowed, timeout, I/O or TLS failure, redirect, 5xx,
     *                                      oversized response or open circuit breaker
     */
    public VerifierResponse post(String url, String body, Map<String, String> headers, int timeoutMs) {
        final URI uri = checkAllowed(url);
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofMillis(boundedTimeout(timeoutMs)))
                .POST(HttpRequest.BodyPublishers.ofString(body != null ? body : "", StandardCharsets.UTF_8));
        if (headers != null) {
            for (Map.Entry<String, String> header : headers.entrySet()) {
                if (StringUtils.isNotBlank(header.getKey()) && header.getValue() != null) {
                    builder.header(header.getKey(), header.getValue());
                }
            }
        }
        if (headers == null || headers.keySet().stream().noneMatch(name -> "content-type".equalsIgnoreCase(name))) {
            builder.header("Content-Type", "application/json");
        }
        return call(uri, builder.build());
    }

    /**
     * GETs a JSON document (a verifier JWKS) from an admin-configured HTTPS URL.
     */
    public VerifierResponse get(String url, int timeoutMs) {
        final URI uri = parseHttps(url);
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofMillis(boundedTimeout(timeoutMs)))
                .header("Accept", "application/json")
                .GET()
                .build();
        return call(uri, request);
    }

    private VerifierResponse call(URI uri, HttpRequest request) {
        final String host = uri.getHost().toLowerCase(Locale.ROOT);
        final CircuitState circuit = circuits.computeIfAbsent(host, h -> new CircuitState());
        if (!circuit.allowCall(System.currentTimeMillis())) {
            throw new VerifierUnavailableException("Circuit breaker is open for verifier host " + host);
        }

        try {
            RawResponse response = send(request);
            try (InputStream stream = response.body) {
                if (response.status >= 300 && response.status < 400) {
                    throw new VerifierUnavailableException("Verifier answered with a redirect (HTTP " + response.status + "), redirects are not followed");
                }
                if (response.status >= 500) {
                    throw new VerifierUnavailableException("Verifier answered HTTP " + response.status);
                }
                int maxBytes = appConfiguration.getAttestationVerifierMaxResponseSize();
                byte[] bytes = stream != null ? stream.readNBytes(maxBytes + 1) : new byte[0];
                if (bytes.length > maxBytes) {
                    throw new VerifierUnavailableException("Verifier response exceeds " + maxBytes + " bytes");
                }
                circuit.recordSuccess();
                return new VerifierResponse(response.status, new String(bytes, StandardCharsets.UTF_8));
            }
        } catch (VerifierUnavailableException e) {
            circuit.recordFailure(System.currentTimeMillis(), appConfiguration.getAttestationVerifierCircuitBreakerThreshold(),
                    appConfiguration.getAttestationVerifierCircuitBreakerOpenSeconds());
            log.debug("Verifier call to {} failed: {}", host, e.getMessage());
            throw e;
        } catch (IOException e) {
            circuit.recordFailure(System.currentTimeMillis(), appConfiguration.getAttestationVerifierCircuitBreakerThreshold(),
                    appConfiguration.getAttestationVerifierCircuitBreakerOpenSeconds());
            log.debug("Verifier call to {} failed: {}", host, e.getMessage());
            throw new VerifierUnavailableException("Verifier call failed: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new VerifierUnavailableException("Verifier call interrupted", e);
        }
    }

    /**
     * Sends the request. Overridden in tests.
     */
    protected RawResponse send(HttpRequest request) throws IOException, InterruptedException {
        HttpResponse<InputStream> response = getHttpClient().send(request, HttpResponse.BodyHandlers.ofInputStream());
        return new RawResponse(response.statusCode(), response.body());
    }

    private HttpClient getHttpClient() {
        HttpClient client = httpClient;
        if (client == null) {
            synchronized (this) {
                client = httpClient;
                if (client == null) {
                    client = HttpClient.newBuilder()
                            .followRedirects(HttpClient.Redirect.NEVER)
                            .connectTimeout(Duration.ofMillis(DEFAULT_TIMEOUT_MS))
                            .build();
                    httpClient = client;
                }
            }
        }
        return client;
    }

    /**
     * @return the URI when {@code url} is HTTPS and starts with a {@code verifierEndpoints} entry of a configured profile
     * @throws VerifierUnavailableException otherwise (no verifier call is possible)
     */
    URI checkAllowed(String url) {
        final URI uri = parseHttps(url);
        for (AttestationVerifierProfile profile : appConfiguration.getAttestationVerifierProfiles()) {
            for (String endpoint : profile.getVerifierEndpoints()) {
                if (matchesEndpoint(uri, endpoint)) {
                    return uri;
                }
            }
        }
        throw new VerifierUnavailableException("Verifier URL is not in any attestation verifier profile's verifierEndpoints: " + uri.getHost());
    }

    static boolean matchesEndpoint(URI uri, String endpoint) {
        if (StringUtils.isBlank(endpoint)) {
            return false;
        }
        try {
            URI allowed = new URI(endpoint);
            if (!"https".equalsIgnoreCase(allowed.getScheme()) || allowed.getHost() == null) {
                return false;
            }
            String allowedPath = StringUtils.removeEnd(StringUtils.defaultString(allowed.getRawPath()), "/");
            String path = StringUtils.defaultString(uri.getRawPath());
            boolean pathMatches = allowedPath.isEmpty() || path.equals(allowedPath) || path.startsWith(allowedPath + "/");
            return allowed.getHost().equalsIgnoreCase(uri.getHost()) && port(allowed) == port(uri) && pathMatches;
        } catch (URISyntaxException e) {
            return false;
        }
    }

    private static URI parseHttps(String url) {
        if (StringUtils.isBlank(url)) {
            throw new VerifierUnavailableException("Verifier URL is blank");
        }
        try {
            URI uri = new URI(url);
            if (!"https".equalsIgnoreCase(uri.getScheme()) || StringUtils.isBlank(uri.getHost()) || uri.getRawUserInfo() != null) {
                throw new VerifierUnavailableException("Verifier URL must be an https URL without user info");
            }
            return uri;
        } catch (URISyntaxException e) {
            throw new VerifierUnavailableException("Verifier URL is not valid");
        }
    }

    private static int port(URI uri) {
        return uri.getPort() == -1 ? 443 : uri.getPort();
    }

    private static int boundedTimeout(int timeoutMs) {
        if (timeoutMs <= 0) {
            return DEFAULT_TIMEOUT_MS;
        }
        return Math.min(timeoutMs, MAX_TIMEOUT_MS);
    }

    public void setAppConfiguration(AppConfiguration appConfiguration) {
        this.appConfiguration = appConfiguration;
    }

    public void setLog(Logger log) {
        this.log = log;
    }

    /**
     * Status and stream of a raw HTTP response.
     */
    public static class RawResponse {
        final int status;
        final InputStream body;

        public RawResponse(int status, InputStream body) {
            this.status = status;
            this.body = body;
        }
    }

    /**
     * Status and (size-bounded) body of a verifier response.
     */
    public static class VerifierResponse {
        private final int status;
        private final String body;

        public VerifierResponse(int status, String body) {
            this.status = status;
            this.body = body;
        }

        public int getStatus() {
            return status;
        }

        public String getBody() {
            return body;
        }

        public boolean isSuccess() {
            return status >= 200 && status < 300;
        }
    }

    static class CircuitState {
        private int consecutiveFailures;
        private long openUntil;
        private boolean halfOpenTrialInFlight;

        synchronized boolean allowCall(long now) {
            if (openUntil == 0) {
                return true;
            }
            if (now < openUntil || halfOpenTrialInFlight) {
                return false;
            }
            halfOpenTrialInFlight = true;
            return true;
        }

        synchronized void recordSuccess() {
            consecutiveFailures = 0;
            openUntil = 0;
            halfOpenTrialInFlight = false;
        }

        synchronized void recordFailure(long now, int threshold, int openSeconds) {
            consecutiveFailures++;
            halfOpenTrialInFlight = false;
            if (consecutiveFailures >= Math.max(1, threshold)) {
                openUntil = now + Math.max(1, openSeconds) * 1000L;
            }
        }
    }
}
