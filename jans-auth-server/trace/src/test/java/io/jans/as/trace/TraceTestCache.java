/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.trace;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import io.jans.as.model.configuration.AppConfiguration;
import io.jans.as.trace.producer.TraceEmitter;
import io.jans.service.CacheService;

public final class TraceTestCache extends CacheService {
    final Map<String, Object> values = new ConcurrentHashMap<>();
    String lastKey;
    int lastTtl;
    boolean unavailable;

    public AuthTraceServiceImpl newRequest(AppConfiguration conf, TraceEmitter emitter) {
        return new AuthTraceServiceImpl(emitter, new TraceBindingStore(this), conf, new ExecutionPreparation());
    }

    @Override
    public void put(int expirationInSeconds, String key, Object object) {
        lastKey = key;
        lastTtl = expirationInSeconds;
        values.put(key, object);
    }

    @Override
    public Object get(String key) {
        if (unavailable) {
            throw new IllegalStateException("Cache unavailable");
        }
        return values.get(key);
    }
}
