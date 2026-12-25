/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.trace;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import com.fasterxml.jackson.databind.node.ObjectNode;

import io.jans.as.model.configuration.AppConfiguration;
import io.jans.as.model.trace.AuthenticationTraceData;
import io.jans.as.model.trace.IdTokenTraceData;
import io.jans.as.trace.producer.TraceEmitter;
import io.jans.as.trace.producer.TraceRecordContent;
import io.jans.service.CacheService;

public class AuthTraceServiceImplTest {

    private static final String ISSUER = "https://as.example.org";

    private RecordingEmitter emitter;
    private MapCache cache;
    private AuthTraceServiceImpl service;
    private TraceBindingStore store;

    @BeforeMethod
    public void setUp() {
        AppConfiguration conf = new AppConfiguration();
        conf.setIssuer(ISSUER);
        conf.setIdTokenLifetime(3600);
        conf.setTraceAuthMethodMapping(Collections.singletonMap("basic", "password"));
        emitter = new RecordingEmitter();
        cache = new MapCache();
        store = new TraceBindingStore(cache);
        service = new AuthTraceServiceImpl(emitter, store, conf);
    }

    @Test
    public void prepareAuthentication_addsHistoryEntryWithNewRecordId() {
        Map<String, String> attributes = new HashMap<>();
        Date authTime = new Date(1_700_000_000_500L);

        String first = service.prepareAuthentication(attributes, authTime);
        String second = service.prepareAuthentication(attributes, new Date(1_700_000_100_000L));

        assertNotNull(first);
        assertTrue(!first.equals(second));
        assertEquals(AuthenticationHistory.findRecordId(attributes, authTime), first);
    }

    @Test
    public void onAuthenticated_emitsOneRecord() {
        service.onAuthenticated(new AuthenticationTraceData().setRecordId("rec-1").setSessionId("sid-1")
                .setSubject("sub-1").setAcr("basic"));

        assertEquals(emitter.emitted.size(), 1);
        assertEquals(emitter.emitted.get(0).getTrace().at("/event/auth_method").asText(), "password");
    }

    @Test
    public void onAuthenticated_skipsIncompleteData() {
        service.onAuthenticated(new AuthenticationTraceData().setRecordId("rec-1").setSessionId("sid-1").setAcr("basic"));
        service.onAuthenticated(null);

        assertTrue(emitter.emitted.isEmpty());
    }

    @Test
    public void onIdTokenIssued_storesBindingToMatchingAuthentication() {
        Map<String, String> attributes = new HashMap<>();
        Date firstLogin = new Date(1_700_000_000_000L);
        Date secondLogin = new Date(1_700_000_100_000L);
        String first = service.prepareAuthentication(attributes, firstLogin);
        String second = service.prepareAuthentication(attributes, secondLogin);

        service.onIdTokenIssued(idToken("jti-1", firstLogin, attributes));
        service.onIdTokenIssued(idToken("jti-2", secondLogin, attributes));

        ObjectNode binding = store.getIdTokenBinding(ISSUER, "jti-1");
        assertEquals(binding.get("record_id").asText(), first);
        assertEquals(binding.get("session_id").asText(), "sid-1");
        assertEquals(binding.get("auth_time").asLong(), 1_700_000_000L);
        assertEquals(store.getIdTokenBinding(ISSUER, "jti-2").get("record_id").asText(), second);
        assertEquals(cache.lastKey, "trace:b1:" + ISSUER + ":jti-2");
    }

    @Test
    public void onIdTokenIssued_ttlFollowsIdTokenExpiration() {
        Map<String, String> attributes = new HashMap<>();
        Date login = new Date();
        service.prepareAuthentication(attributes, login);

        service.onIdTokenIssued(idToken("jti-1", login, attributes).setExpirationTime(new Date(System.currentTimeMillis() + 300_000L)));

        assertTrue(cache.lastTtl >= 358 && cache.lastTtl <= 360, "ttl " + cache.lastTtl);
    }

    @Test
    public void onIdTokenIssued_noBindingWithoutMatchingAuthentication() {
        service.onIdTokenIssued(idToken("jti-1", new Date(), new HashMap<>()));
        service.onIdTokenIssued(idToken("jti-2", new Date(), null));
        service.onIdTokenIssued(null);

        assertTrue(cache.values.isEmpty());
    }

    @Test
    public void bindingTtl_usesDefaultWithoutExpiration() {
        assertEquals(AuthTraceServiceImpl.bindingTtl(null, 3600), 3660);
        assertEquals(AuthTraceServiceImpl.bindingTtl(new Date(0L), 3600), 60);
    }

    private static IdTokenTraceData idToken(String jti, Date authTime, Map<String, String> attributes) {
        return new IdTokenTraceData().setJti(jti).setSessionId("sid-1").setAuthenticationTime(authTime)
                .setSessionAttributes(attributes);
    }

    static final class RecordingEmitter extends TraceEmitter {
        final List<TraceRecordContent> emitted = new ArrayList<>();

        @Override
        public boolean isReady() {
            return true;
        }

        @Override
        public boolean emit(TraceRecordContent content) {
            emitted.add(content);
            return true;
        }
    }

    static final class MapCache extends CacheService {
        final Map<String, Object> values = new HashMap<>();
        String lastKey;
        int lastTtl;

        @Override
        public void put(int expirationInSeconds, String key, Object object) {
            lastKey = key;
            lastTtl = expirationInSeconds;
            values.put(key, object);
        }

        @Override
        public Object get(String key) {
            return values.get(key);
        }
    }
}
