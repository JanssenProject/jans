/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.trace.producer;

import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.DoubleSupplier;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.client.Entity;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

/**
 * Sends one signed TRACE record to the Lock Server's {@code POST /audit/trace} endpoint with the trace.write scope.
 * <p>
 * Retry follows the GovOps TRACE Collector API §10.3: the same bytes are resent after a delay with full jitter.
 * The delay ceiling starts at 1 s and doubles per retry. With {@link #MAX_ATTEMPTS} attempts the retries span up to
 * about two minutes, enough to ride over a Lock restart. A {@code Retry-After} header raises the delay to at least
 * its value. A {@code retryable} member in the Problem Details body decides retryability when present. Without one,
 * 401 (with a new token), 429 and 5xx are retried and other statuses are not.
 * <p>
 * Never throws: callers get an {@link Outcome}.
 */
@ApplicationScoped
public class TraceLockTransport {

    /** Total attempts per record, the first one included. */
    static final int MAX_ATTEMPTS = 8;
    static final long BASE_BACKOFF_MS = 1_000;
    static final long MAX_BACKOFF_MS = 300_000;
    static final int HTTP_UNAUTHORIZED = 401;

    private static final int CONNECT_TIMEOUT_SECONDS = 5;
    private static final int READ_TIMEOUT_SECONDS = 10;
    private static final String RETRY_AFTER_HEADER = "Retry-After";

    private static final Logger LOG = LoggerFactory.getLogger(TraceLockTransport.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public enum Outcome {
        /** Lock answered 2xx. */
        ACCEPTED,
        /** Lock answered a terminal rejection, for example 400, 403 or 409. */
        REJECTED,
        /** Retries ran out, or Retry-After asked for longer than the cap. */
        EXHAUSTED,
        /** The endpoint is unusable or the settings changed, so nothing was sent. */
        NOT_CONFIGURED
    }

    static final class PostResult {
        final int status;
        final String retryAfter;
        final String body;

        PostResult(int status, String retryAfter, String body) {
            this.status = status;
            this.retryAfter = retryAfter;
            this.body = body;
        }
    }

    interface RecordPoster {
        PostResult post(String endpoint, String accessToken, String recordJson);
    }

    interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    @Inject
    private TraceLockTokenService tokenService;

    RecordPoster poster = this::httpPost;
    Sleeper sleeper = Thread::sleep;
    DoubleSupplier jitter = Math::random;

    public TraceLockTransport() {
    }

    TraceLockTransport(TraceLockTokenService tokenService) {
        this.tokenService = tokenService;
    }

    /**
     * @param endpoint the TRACE ingestion URL advertised by Lock
     * @param recordJson the signed record
     * @param signedUnder settings the record was signed under
     * @param liveSettings current settings, null while emission is disabled; delivery stops as soon as they differ
     *        from signedUnder
     */
    public Outcome deliver(String endpoint, String recordJson, TraceSettings signedUnder, Supplier<TraceSettings> liveSettings) {
        try {
            TraceUrlValidator.requireSecure(endpoint, "audit.trace_endpoint");
        } catch (IllegalArgumentException e) {
            LOG.error("TRACE record not sent: {}", e.getMessage());
            return Outcome.NOT_CONFIGURED;
        }
        long delayMillis = 0;
        String lastFailure = "none";
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            if (attempt > 1 && !pause(delayMillis)) {
                return Outcome.EXHAUSTED;
            }
            if (!signedUnder.equals(liveSettings.get())) {
                LOG.warn("TRACE settings changed or emission disabled during delivery, record not sent");
                return Outcome.NOT_CONFIGURED;
            }
            String accessToken = tokenService.getAccessToken(signedUnder);
            if (accessToken == null) {
                lastFailure = "no trace.write access token";
                delayMillis = jitteredDelay(attempt);
                continue;
            }
            if (!signedUnder.equals(liveSettings.get())) {
                LOG.warn("TRACE settings changed or emission disabled while getting the access token, record not sent");
                return Outcome.NOT_CONFIGURED;
            }
            PostResult result;
            try {
                result = poster.post(endpoint, accessToken, recordJson);
            } catch (ProcessingException | IllegalArgumentException | IllegalStateException e) {
                lastFailure = e.getClass().getSimpleName();
                delayMillis = jitteredDelay(attempt);
                continue;
            }
            if (isAccepted(result.status)) {
                LOG.debug("TRACE record accepted by Lock, status: {}, attempt: {}", result.status, attempt);
                return Outcome.ACCEPTED;
            }
            if (result.status == HTTP_UNAUTHORIZED) {
                tokenService.invalidate();
            }
            if (!isRetryable(result.status, result.body)) {
                LOG.warn("Lock rejected TRACE record, status: {}", result.status);
                return Outcome.REJECTED;
            }
            long retryAfterMillis = parseRetryAfterMillis(result.retryAfter, Instant.now());
            if (retryAfterMillis > MAX_BACKOFF_MS) {
                LOG.warn("Lock asked to retry TRACE record after {} ms, beyond the {} ms cap, giving up",
                        retryAfterMillis, MAX_BACKOFF_MS);
                return Outcome.EXHAUSTED;
            }
            lastFailure = "status " + result.status;
            delayMillis = Math.max(jitteredDelay(attempt), retryAfterMillis);
        }
        LOG.warn("TRACE record not delivered after {} attempts, last failure: {}", MAX_ATTEMPTS, lastFailure);
        return Outcome.EXHAUSTED;
    }

    private boolean pause(long millis) {
        try {
            sleeper.sleep(millis);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOG.warn("Interrupted while retrying TRACE delivery, giving up");
            return false;
        }
    }

    long jitteredDelay(int failedAttempt) {
        return (long) (jitter.getAsDouble() * backoffCeilingMillis(failedAttempt));
    }

    static long backoffCeilingMillis(int failedAttempt) {
        long shift = Math.min(failedAttempt - 1, 20);
        return Math.min(BASE_BACKOFF_MS << shift, MAX_BACKOFF_MS);
    }

    static boolean isAccepted(int status) {
        return status >= 200 && status < 300;
    }

    static boolean isRetryable(int status, String body) {
        return declaredRetryable(body).orElseGet(() -> status == HTTP_UNAUTHORIZED || status == 429 || status >= 500);
    }

    /** @return the retryable member of a JSON error body, inside error first, then at the top level */
    static Optional<Boolean> declaredRetryable(String body) {
        if (body == null || body.isEmpty()) {
            return Optional.empty();
        }
        try {
            JsonNode node = MAPPER.readTree(body);
            if (node == null) {
                return Optional.empty();
            }
            JsonNode error = node.get("error");
            Optional<Boolean> nested = error != null && error.isObject() ? booleanMember(error) : Optional.empty();
            return nested.isPresent() ? nested : booleanMember(node);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return Optional.empty();
        }
    }

    private static Optional<Boolean> booleanMember(JsonNode node) {
        JsonNode member = node.get("retryable");
        return member != null && member.isBoolean() ? Optional.of(member.booleanValue()) : Optional.empty();
    }

    /** RFC 9110 §10.2.3: delay-seconds or an HTTP-date. @return milliseconds, 0 when absent, invalid or past */
    static long parseRetryAfterMillis(String value, Instant now) {
        if (value == null || value.trim().isEmpty()) {
            return 0;
        }
        String trimmed = value.trim();
        try {
            return Math.max(0L, Long.parseLong(trimmed) * 1_000L);
        } catch (NumberFormatException e) {
            // not delay-seconds
        }
        try {
            Instant at = ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
            return Math.max(0L, Duration.between(now, at).toMillis());
        } catch (RuntimeException e) {
            return 0;
        }
    }

    private static String readBodyQuietly(Response response) {
        try {
            return response.hasEntity() ? response.readEntity(String.class) : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    PostResult httpPost(String endpoint, String accessToken, String recordJson) {
        Client client = ClientBuilder.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .build();
        try {
            Response response = client.target(endpoint).request()
                    .header("Authorization", "Bearer " + accessToken)
                    .post(Entity.entity(recordJson, MediaType.APPLICATION_JSON));
            try {
                return new PostResult(response.getStatus(), response.getHeaderString(RETRY_AFTER_HEADER),
                        readBodyQuietly(response));
            } finally {
                response.close();
            }
        } finally {
            client.close();
        }
    }
}
