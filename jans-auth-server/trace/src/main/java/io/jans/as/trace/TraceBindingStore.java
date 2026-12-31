/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.trace;

import java.io.IOException;

import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.jans.service.CacheService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Stores the bindings between tokens and TRACE records in the shared cache, so every node of the deployment sees
 * them. Values are JSON strings.
 */
@ApplicationScoped
public class TraceBindingStore {

    private static final String AUTH_PREFIX = "trace:auth:";
    static final String BINDING_2_PREFIX = "trace:b2:";
    static final String BINDING_1_PREFIX = "trace:b1:";

    private static final Logger log = LoggerFactory.getLogger(TraceBindingStore.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Inject
    private CacheService cacheService;

    public TraceBindingStore() {
    }

    TraceBindingStore(CacheService cacheService) {
        this.cacheService = cacheService;
    }

    void putAuthentication(String issuer, String recordId, ObjectNode value, int ttl) {
        cacheService.put(ttl, key(AUTH_PREFIX, issuer, recordId), value.toString());
    }

    ObjectNode getAuthentication(String issuer, String recordId) {
        return read(key(AUTH_PREFIX, issuer, recordId));
    }

    public ObjectNode getBootstrapBinding(String issuer, String jti) {
        if (StringUtils.isAnyBlank(issuer, jti)) {
            return null;
        }
        ObjectNode binding = getIdTokenBinding(issuer, jti);
        return isComplete(binding) ? binding : null;
    }

    static boolean isComplete(ObjectNode binding) {
        return binding != null && binding.path("auth_time").isIntegralNumber()
                && binding.path("auth_time").canConvertToLong()
                && ExecutionStartedEventBuilder.validDigest(binding.path("user_fingerprint").textValue())
                && StringUtils.isNoneBlank(binding.path("record_id").textValue(), binding.path("session_id").textValue(),
                        binding.path("producer_id").textValue(), binding.path("subject").textValue());
    }

    /**
     * Binding 1: id_token {@code jti} to the authentication record it was issued from.
     */
    public void putIdTokenBinding(String issuer, String idTokenJti, ObjectNode value, int expirationInSeconds) {
        cacheService.put(expirationInSeconds, key(BINDING_1_PREFIX, issuer, idTokenJti), value.toString());
    }

    public ObjectNode getIdTokenBinding(String issuer, String idTokenJti) {
        return read(key(BINDING_1_PREFIX, issuer, idTokenJti));
    }

    public void putIdJagBinding(String issuer, String jti, ObjectNode value, int ttl) {
        cacheService.put(ttl, key(BINDING_2_PREFIX, issuer, jti), value.toString());
    }

    public ObjectNode getIdJagBinding(String issuer, String jti) {
        return read(key(BINDING_2_PREFIX, issuer, jti));
    }

    static String key(String prefix, String issuer, String jti) {
        return prefix + issuer + ":" + jti;
    }

    private ObjectNode read(String key) {
        final Object value = cacheService.get(key);
        if (!(value instanceof String)) {
            return null;
        }
        try {
            final JsonNode node = MAPPER.readTree((String) value);
            return node != null && node.isObject() ? (ObjectNode) node : null;
        } catch (IOException e) {
            log.debug("TRACE binding is not valid JSON");
            return null;
        }
    }
}
