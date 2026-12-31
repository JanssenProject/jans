/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.trace;

import java.util.Collections;
import java.util.Date;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLongArray;

import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.jans.as.model.configuration.AppConfiguration;
import io.jans.as.model.trace.AuthTraceService;
import io.jans.as.model.trace.AuthenticationTraceData;
import io.jans.as.model.trace.ExecutionStartedTraceData;
import io.jans.as.model.trace.ExecutionStartedTraceData.SkipReason;
import io.jans.as.model.trace.IdJagTraceData;
import io.jans.as.model.trace.IdTokenTraceData;
import io.jans.as.trace.producer.TraceEmitter;
import io.jans.as.trace.producer.TraceRecordContent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * jans-auth TRACE producer: AUTHENTICATION_EVENT and the bootstrap EXECUTION_STARTED.
 */
@ApplicationScoped
public class AuthTraceServiceImpl implements AuthTraceService {

    static final int BINDING_TTL_MARGIN_SECONDS = 60;

    private static final Logger log = LoggerFactory.getLogger(AuthTraceServiceImpl.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public enum BootstrapSkip {
        INVALID_ASSERTION, CACHE_FAILURE, MISSING_BINDING, MISMATCHED_BINDING, USER_MISMATCH, INVALID_GRANT, NOT_QUEUED,
        STORED_TOKEN_MISMATCH, INVALID_TOKEN_CLAIMS
    }

    private final AtomicLongArray skipped = new AtomicLongArray(BootstrapSkip.values().length);

    public long skippedBootstraps(BootstrapSkip reason) {
        return skipped.get(reason.ordinal());
    }

    private void skip(BootstrapSkip reason) {
        long count = skipped.incrementAndGet(reason.ordinal());
        // Report the first occurrence and powers of two without request-specific labels.
        if (Long.bitCount(count) == 1) {
            log.warn("TRACE bootstrap skipped, reason={}, count={}", reason, count);
        }
    }

    @Inject
    private TraceEmitter emitter;

    @Inject
    private TraceBindingStore bindingStore;

    @Inject
    private AppConfiguration appConfiguration;

    @Inject
    private ExecutionPreparation preparation;

    public AuthTraceServiceImpl() {
    }

    AuthTraceServiceImpl(TraceEmitter emitter, TraceBindingStore bindingStore, AppConfiguration appConfiguration,
                         ExecutionPreparation preparation) {
        this.preparation = preparation;
        this.emitter = emitter;
        this.bindingStore = bindingStore;
        this.appConfiguration = appConfiguration;
    }

    @Override
    public boolean isEnabled() {
        return emitter.isReady();
    }

    @Override
    public String prepareAuthentication(Map<String, String> sessionAttributes, Date authenticationTime) {
        if (sessionAttributes == null || authenticationTime == null) {
            return null;
        }
        final String recordId = UUID.randomUUID().toString();
        AuthenticationHistory.append(sessionAttributes, recordId, authenticationTime);
        return recordId;
    }

    @Override
    public void onAuthenticated(AuthenticationTraceData data) {
        if (data == null) {
            return;
        }
        final String issuer = appConfiguration.getIssuer();
        final TraceRecordContent content = AuthenticationEventBuilder.build(data, issuer,
                appConfiguration.getTraceAuthMethodMapping());
        if (content == null) {
            log.warn("AUTHENTICATION_EVENT {} not produced: session, subject, issuer or acr is missing", data.getRecordId());
            return;
        }
        if (!isBootstrapEnabled()) {
            emitter.emit(content);
            return;
        }
        final String producerId = emitter.emitWithProducerId(content);
        if (StringUtils.isBlank(producerId) || data.getAuthenticationTime() == null
                || !ExecutionStartedEventBuilder.validDigest(data.getUserFingerprint())) {
            return;
        }
        final ObjectNode snapshot = binding(data.getRecordId(), data.getSessionId(), data.getAuthenticationTime());
        snapshot.put("producer_id", producerId);
        snapshot.put("subject", data.getSubject());
        snapshot.put("user_fingerprint", data.getUserFingerprint());
        final Integer lifetime = appConfiguration.getSessionIdLifetime();
        bindingStore.putAuthentication(issuer, data.getRecordId(), snapshot,
                bindingTtl(null, lifetime != null && lifetime > 0 ? lifetime : AppConfiguration.DEFAULT_SESSION_ID_LIFETIME));
    }

    boolean isBootstrapEnabled() {
        return appConfiguration.isTraceEmitTokenExchangeBootstrap() && isEnabled();
    }

    private static ObjectNode binding(String recordId, String sid, Date authTime) {
        final ObjectNode binding = MAPPER.createObjectNode();
        binding.put(AuthenticationHistory.RECORD_ID, recordId);
        binding.put("session_id", sid);
        binding.put(AuthenticationHistory.AUTH_TIME, AuthenticationHistory.epochSeconds(authTime));
        return binding;
    }

    @Override
    public void onIdTokenIssued(IdTokenTraceData data) {
        if (data == null || StringUtils.isAnyBlank(data.getJti(), data.getSessionId())
                || ExecutionStartedEventBuilder.isCompactToken(data.getJti())) {
            return;
        }
        final String recordId = data.getRecordId();
        if (StringUtils.isBlank(recordId) || data.getAuthenticationTime() == null) {
            log.debug("No authentication record for id_token, binding 1 not stored");
            return;
        }
        final String issuer = appConfiguration.getIssuer();
        ObjectNode binding = binding(recordId, data.getSessionId(), data.getAuthenticationTime());
        if (isBootstrapEnabled() && StringUtils.isNoneBlank(issuer, data.getSubject())) {
            final ObjectNode original = bindingStore.getAuthentication(issuer, recordId);
            if (TraceBindingStore.isComplete(original)
                    && recordId.equals(original.get("record_id").textValue())
                    && data.getSessionId().equals(original.get("session_id").textValue())
                    && data.getSubject().equals(original.get("subject").textValue())
                    && original.get("user_fingerprint").textValue().equals(data.getUserFingerprint())
                    && binding.get("auth_time").longValue() == original.get("auth_time").longValue()) {
                binding.put("producer_id", original.get("producer_id").textValue());
                binding.put("subject", data.getSubject());
                binding.put("user_fingerprint", data.getUserFingerprint());
            }
        }
        bindingStore.putIdTokenBinding(issuer, data.getJti(), binding,
                bindingTtl(data.getExpirationTime(), appConfiguration.getIdTokenLifetime()));
    }

    @Override
    public void onIdJagIssued(IdJagTraceData data) {
        if (data == null || !isBootstrapEnabled()) {
            return;
        }
        final String issuer = appConfiguration.getIssuer();
        if (StringUtils.isAnyBlank(issuer, data.getSessionId())
                || !ExecutionStartedEventBuilder.validJti(data.getJti())
                || !ExecutionStartedEventBuilder.validJti(data.getIdTokenJti())
                || !issuer.equals(data.getIssuer()) || !issuer.equals(data.getIdTokenIssuer())
                || !ExecutionStartedEventBuilder.validDigest(data.getDigest())) {
            return;
        }
        final ObjectNode original = bindingStore.getBootstrapBinding(issuer, data.getIdTokenJti());
        if (original == null || !data.getSessionId().equals(original.get("session_id").textValue())
                || (data.getAuthenticationTime() != null && AuthenticationHistory.epochSeconds(data.getAuthenticationTime())
                        != original.get("auth_time").longValue())) {
            return;
        }

        final ObjectNode snapshot = MAPPER.createObjectNode();
        for (String field : new String[]{"producer_id", "record_id", "session_id", "subject", "auth_time", "user_fingerprint"}) {
            snapshot.set(field, original.get(field));
        }
        snapshot.put("session_issuer", issuer);
        snapshot.put("subject_issuer", issuer);
        snapshot.put("id_token_issuer", issuer);
        snapshot.put("id_token_jti", data.getIdTokenJti());
        snapshot.put("id_jag_digest", data.getDigest());
        bindingStore.putIdJagBinding(issuer, data.getJti(), snapshot,
                bindingTtl(data.getExpirationTime(), appConfiguration.getIdJagLifetime()));
    }

    @Override
    public Map<String, String> beforeIdJagAccessToken(String idJagJti) {
        return Collections.emptyMap();
    }

    @Override
    public boolean managesIdJagAccessToken(String issuer) {
        return isBootstrapEnabled() && StringUtils.isNotBlank(issuer) && issuer.equals(appConfiguration.getIssuer());
    }

    @Override
    public Map<String, String> beforeIdJagAccessToken(String issuer, String jti, String digest,
                                                      String userFingerprint, String clientId) {
        if (!isBootstrapEnabled()) {
            return Collections.emptyMap();
        }
        if (StringUtils.isBlank(issuer) || !ExecutionStartedEventBuilder.validJti(jti)
                || !issuer.equals(appConfiguration.getIssuer()) || !ExecutionStartedEventBuilder.validDigest(digest)) {
            skip(BootstrapSkip.INVALID_ASSERTION);
            return Collections.emptyMap();
        }
        final ObjectNode binding;
        try {
            binding = bindingStore.getIdJagBinding(issuer, jti);
        } catch (RuntimeException e) {
            skip(BootstrapSkip.CACHE_FAILURE);
            return Collections.emptyMap();
        }
        if (!TraceBindingStore.isComplete(binding)) {
            skip(BootstrapSkip.MISSING_BINDING);
            return Collections.emptyMap();
        }
        if (!issuer.equals(binding.path("session_issuer").textValue())
                || !issuer.equals(binding.path("subject_issuer").textValue())
                || !issuer.equals(binding.path("id_token_issuer").textValue())
                || !digest.equals(binding.path("id_jag_digest").textValue())) {
            skip(BootstrapSkip.MISMATCHED_BINDING);
            return Collections.emptyMap();
        }
        if (!binding.get("user_fingerprint").textValue().equals(userFingerprint)) {
            skip(BootstrapSkip.USER_MISMATCH);
            return Collections.emptyMap();
        }
        final Map<String, String> pair = preparation.prepare(issuer, jti, binding, clientId,
                appConfiguration.getTraceProducerId());
        if (pair.isEmpty()) {
            skip(BootstrapSkip.INVALID_GRANT);
        }
        return pair;
    }

    @Override
    public void afterIdJagAccessToken(ExecutionStartedTraceData data) {
        final ExecutionPreparation.Snapshot snapshot = preparation.consume(
                data == null ? null : data.getExecutionAttributes());
        if (snapshot == null) {
            return;
        }
        if (!isBootstrapEnabled() || !snapshot.pair.get("execution_authority").equals(appConfiguration.getIssuer())) {
            skip(BootstrapSkip.NOT_QUEUED);
            return;
        }
        final TraceRecordContent content = ExecutionStartedEventBuilder.build(snapshot, data,
                appConfiguration.getTraceProducerId());
        if (content == null) {
            skip(BootstrapSkip.INVALID_GRANT);
        } else if (!emitter.emit(content)) {
            skip(BootstrapSkip.NOT_QUEUED);
        }
    }

    @Override
    public void onIdJagAccessTokenSkipped(Map<String, String> pair, SkipReason reason) {
        if (preparation.consume(pair) != null && reason != null && isBootstrapEnabled()) {
            skip(reason == SkipReason.STORED_TOKEN_MISMATCH
                    ? BootstrapSkip.STORED_TOKEN_MISMATCH : BootstrapSkip.INVALID_TOKEN_CLAIMS);
        }
    }

    @Override
    public void clearIdJagAccessToken() {
        preparation.consume(null);
    }

    static int bindingTtl(Date expirationTime, int defaultLifetimeSeconds) {
        long lifetime = defaultLifetimeSeconds;
        if (expirationTime != null) {
            lifetime = Math.floorDiv(expirationTime.getTime() - System.currentTimeMillis(), 1000L);
        }
        return (int) Math.min(Integer.MAX_VALUE, Math.max(0L, lifetime) + BINDING_TTL_MARGIN_SECONDS);
    }
}
