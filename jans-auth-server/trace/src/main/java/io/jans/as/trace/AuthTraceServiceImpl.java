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

import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.jans.as.model.configuration.AppConfiguration;
import io.jans.as.model.trace.AuthTraceService;
import io.jans.as.model.trace.AuthenticationTraceData;
import io.jans.as.model.trace.ExecutionStartedTraceData;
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

    @Inject
    private TraceEmitter emitter;

    @Inject
    private TraceBindingStore bindingStore;

    @Inject
    private AppConfiguration appConfiguration;

    public AuthTraceServiceImpl() {
    }

    AuthTraceServiceImpl(TraceEmitter emitter, TraceBindingStore bindingStore, AppConfiguration appConfiguration) {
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
        final TraceRecordContent content = AuthenticationEventBuilder.build(data, appConfiguration.getIssuer(),
                appConfiguration.getTraceAuthMethodMapping());
        if (content == null) {
            log.warn("AUTHENTICATION_EVENT {} not produced: session, subject, issuer or acr is missing", data.getRecordId());
            return;
        }
        emitter.emit(content);
    }

    @Override
    public void onIdTokenIssued(IdTokenTraceData data) {
        if (data == null || StringUtils.isAnyBlank(data.getJti(), data.getSessionId())) {
            return;
        }
        final String recordId = AuthenticationHistory.findRecordId(data.getSessionAttributes(), data.getAuthenticationTime());
        if (recordId == null) {
            log.debug("No authentication record for id_token {}, binding 1 not stored", data.getJti());
            return;
        }
        final ObjectNode binding = MAPPER.createObjectNode();
        binding.put(AuthenticationHistory.RECORD_ID, recordId);
        binding.put("session_id", data.getSessionId());
        binding.put(AuthenticationHistory.AUTH_TIME, AuthenticationHistory.epochSeconds(data.getAuthenticationTime()));
        bindingStore.putIdTokenBinding(appConfiguration.getIssuer(), data.getJti(), binding,
                bindingTtl(data.getExpirationTime(), appConfiguration.getIdTokenLifetime()));
    }

    @Override
    public void onIdJagIssued(IdJagTraceData data) {
    }

    @Override
    public Map<String, String> beforeIdJagAccessToken(String idJagJti) {
        return Collections.emptyMap();
    }

    @Override
    public void afterIdJagAccessToken(ExecutionStartedTraceData data) {
    }

    static int bindingTtl(Date expirationTime, int defaultLifetimeSeconds) {
        long lifetime = defaultLifetimeSeconds;
        if (expirationTime != null) {
            lifetime = Math.floorDiv(expirationTime.getTime() - System.currentTimeMillis(), 1000L);
        }
        return (int) Math.min(Integer.MAX_VALUE, Math.max(0L, lifetime) + BINDING_TTL_MARGIN_SECONDS);
    }
}
