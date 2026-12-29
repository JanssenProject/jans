/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.trace;

import java.io.IOException;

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

    /**
     * Binding 1: id_token {@code jti} to the authentication record it was issued from.
     */
    public void putIdTokenBinding(String issuer, String idTokenJti, ObjectNode value, int expirationInSeconds) {
        cacheService.put(expirationInSeconds, key(BINDING_1_PREFIX, issuer, idTokenJti), value.toString());
    }

    public ObjectNode getIdTokenBinding(String issuer, String idTokenJti) {
        return read(key(BINDING_1_PREFIX, issuer, idTokenJti));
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
            log.warn("TRACE binding under {} is not valid JSON", key);
            return null;
        }
    }
}
