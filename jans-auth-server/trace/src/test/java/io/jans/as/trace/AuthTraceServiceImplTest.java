/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.trace;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;

import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import com.fasterxml.jackson.databind.node.ObjectNode;

import io.jans.as.model.configuration.AppConfiguration;
import io.jans.as.model.trace.AuthenticationTraceData;
import io.jans.as.model.trace.ExecutionStartedTraceData;
import io.jans.as.model.trace.ExecutionStartedTraceData.SkipReason;
import io.jans.as.model.trace.IdJagTraceData;
import io.jans.as.model.trace.IdTokenTraceData;
import io.jans.as.trace.AuthTraceServiceImpl.BootstrapSkip;
import io.jans.as.trace.producer.TraceEmitter;
import io.jans.as.trace.producer.TraceRecordContent;

public class AuthTraceServiceImplTest {

    private static final String ISSUER = "https://as.example.org";

    private static final String ALICE = "sha256:" + "1".repeat(64);
    private static final String BOB = "sha256:" + "2".repeat(64);

    private AppConfiguration conf;
    private RecordingEmitter emitter;
    private TraceTestCache cache;
    private AuthTraceServiceImpl service;
    private TraceBindingStore store;
    private ExecutionPreparation request;

    @BeforeMethod
    public void setUp() {
        conf = new AppConfiguration();
        conf.setIssuer(ISSUER);
        conf.setTraceProducerId("current");
        conf.setIdTokenLifetime(3600);
        conf.setTraceAuthMethodMapping(Collections.singletonMap("basic", "password"));
        emitter = new RecordingEmitter();
        cache = new TraceTestCache();
        store = new TraceBindingStore(cache);
        request = new ExecutionPreparation();
        service = new AuthTraceServiceImpl(emitter, store, conf, request);
    }

    @Test
    public void onlyEnabledLocalBootstrapManagesExecutionFields() {
        assertFalse(service.managesIdJagAccessToken(ISSUER));
        conf.setTraceEmitTokenExchangeBootstrap(true);
        assertTrue(service.managesIdJagAccessToken(ISSUER));
        assertFalse(service.managesIdJagAccessToken("https://external.example"));
        assertFalse(service.managesIdJagAccessToken(null));
        emitter.ready = false;
        assertFalse(service.managesIdJagAccessToken(ISSUER));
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

        assertTrue(cache.values.isEmpty());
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
    public void onIdTokenIssued_storesDistinctBindingsForAuthenticationsInSameSecond() {
        Map<String, String> attributes = new HashMap<>();
        Date firstLogin = new Date(1_700_000_000_000L);
        Date secondLogin = new Date(1_700_000_000_500L);
        String first = service.prepareAuthentication(attributes, firstLogin);
        String second = service.prepareAuthentication(attributes, secondLogin);

        service.onIdTokenIssued(idToken("jti-1", firstLogin, first));
        service.onIdTokenIssued(idToken("jti-2", secondLogin, second));

        ObjectNode binding = store.getIdTokenBinding(ISSUER, "jti-1");
        assertEquals(binding.get("record_id").asText(), first);
        assertEquals(binding.get("session_id").asText(), "sid-1");
        assertEquals(binding.get("auth_time").asLong(), 1_700_000_000L);
        assertEquals(store.getIdTokenBinding(ISSUER, "jti-2").get("record_id").asText(), second);
        assertEquals(cache.lastKey, "trace:b1:" + ISSUER + ":jti-2");
    }

    @Test
    public void bootstrapUsesQueuedProducerAndPinnedLoginAcrossNodes() {
        conf.setTraceEmitTokenExchangeBootstrap(true);
        conf.setFeatureFlags(List.of("trace_emission"));
        Date first = new Date(1_700_000_000_000L);
        service.onAuthenticated(login("r1", first, "alice"));
        emitter.producerId = "producer-2";
        service.onAuthenticated(login("r2", new Date(first.getTime() + 500), "bob").setUserFingerprint(BOB));
        assertEquals(emitter.emitted.size(), 2);

        TraceBindingStore otherStore = new TraceBindingStore(cache);
        AuthTraceServiceImpl other = new AuthTraceServiceImpl(emitter, otherStore, conf, new ExecutionPreparation());
        other.onIdTokenIssued(idToken("j1", first, "r1").setSubject("alice"));

        ObjectNode binding = store.getBootstrapBinding(ISSUER, "j1");
        assertNotNull(binding);
        assertEquals(binding.size(), 6);
        assertEquals(binding.get("user_fingerprint").asText(), ALICE);
        assertEquals(binding.get("record_id").asText(), "r1");
        assertEquals(binding.get("producer_id").asText(), "producer-1");
        assertEquals(binding.get("subject").asText(), "alice");
        assertEquals(binding.get("session_id").asText(), "sid-1");
        assertEquals(binding.get("auth_time").asLong(), 1_700_000_000L);
        assertEquals(cache.lastTtl, 3660);
        assertNull(store.getBootstrapBinding("other", "j1"));
    }

    @Test
    public void bootstrapRejectsMissingOrMismatchedEvidence() {
        conf.setTraceEmitTokenExchangeBootstrap(true);
        conf.setFeatureFlags(List.of("trace_emission"));
        Date now = new Date();
        service.onAuthenticated(login("r1", now, "alice"));
        service.onIdTokenIssued(idToken("sid", now, "r1").setSubject("alice").setSessionId("changed"));
        service.onIdTokenIssued(idToken("user", now, "r1").setSubject("bob"));
        service.onIdTokenIssued(idToken("time", new Date(now.getTime() + 1000), "r1").setSubject("alice"));
        service.onIdTokenIssued(idToken("missing", now, "r1"));
        service.onIdTokenIssued(idToken("unknown", now, "r2").setSubject("alice"));
        emitter.producerId = null;
        service.onAuthenticated(login("rejected", now, "alice"));
        service.onIdTokenIssued(idToken("rejected", now, "rejected").setSubject("alice"));
        emitter.ready = false;
        service.onIdTokenIssued(idToken("unready", now, "r1").setSubject("alice"));
        emitter.ready = true;
        conf.setTraceEmitTokenExchangeBootstrap(false);
        service.onIdTokenIssued(idToken("off", now, "r1").setSubject("alice"));
        for (String jti : List.of("sid", "user", "time", "missing", "unknown", "rejected", "unready", "off")) {
            assertNull(store.getBootstrapBinding(ISSUER, jti), jti);
            assertEquals(store.getIdTokenBinding(ISSUER, jti).size(), 3);
        }
    }

    @Test
    public void samePublicSubjectCannotReplaceTheAccountPinnedAtLogin() {
        IdJagTraceData jag = exchange();
        Date time = jag.getAuthenticationTime();
        service.onAuthenticated(login("r2", time, "alice").setUserFingerprint(BOB));
        service.onIdTokenIssued(idToken("swapped", time, "r1").setSubject("alice").setUserFingerprint(BOB));
        assertNull(store.getBootstrapBinding(ISSUER, "swapped"));

        service.onIdJagIssued(jag);
        assertTrue(service.beforeIdJagAccessToken(ISSUER, "grant", jag.getDigest(), BOB, "client").isEmpty());
        assertTrue(service.beforeIdJagAccessToken(ISSUER, "grant", jag.getDigest(), null, "client").isEmpty());
        assertEquals(service.skippedBootstraps(BootstrapSkip.USER_MISMATCH), 2L);
        Map<String, String> pair = service.beforeIdJagAccessToken(ISSUER, "grant", jag.getDigest(), ALICE, "client");
        assertEquals(request.consume(pair).recordId, "r1");
        assertEquals(emitter.emitted.size(), 2);
    }

    @Test
    public void missingAccountEvidencePreservesAuthenticationButCannotBootstrap() {
        IdJagTraceData jag = exchange();
        Date time = jag.getAuthenticationTime();
        service.onAuthenticated(login("r2", time, "alice").setUserFingerprint(null));
        assertEquals(emitter.emitted.size(), 2);
        assertNull(store.getAuthentication(ISSUER, "r2"));
        service.onIdTokenIssued(idToken("missing", time, "r1").setSubject("alice").setUserFingerprint(null));
        assertNull(store.getBootstrapBinding(ISSUER, "missing"));

        service.onIdJagIssued(jag);
        ObjectNode legacy = store.getIdJagBinding(ISSUER, "grant");
        legacy.remove("user_fingerprint");
        store.putIdJagBinding(ISSUER, "grant", legacy, 60);
        assertTrue(service.beforeIdJagAccessToken(ISSUER, "grant", jag.getDigest(), ALICE, "client").isEmpty());
        assertEquals(service.skippedBootstraps(BootstrapSkip.MISSING_BINDING), 1L);
    }

    @Test
    public void bootstrapRejectsMalformedBinding() {
        ObjectNode binding = new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode()
                .put("record_id", "r").put("session_id", "s").put("auth_time", "123")
                .put("producer_id", "p").put("subject", "alice").put("user_fingerprint", ALICE);
        store.putIdTokenBinding(ISSUER, "j", binding, 60);
        assertNull(store.getBootstrapBinding(ISSUER, "j"));
        binding.put("auth_time", 123).put("subject", " ");
        store.putIdTokenBinding(ISSUER, "j", binding, 60);
        assertNull(store.getBootstrapBinding(ISSUER, "j"));
    }

    private ExecutionStartedTraceData preparedGrant() {
        IdJagTraceData jag = exchange();
        service.onIdJagIssued(jag);
        return new ExecutionStartedTraceData()
                .setExecutionAttributes(service.beforeIdJagAccessToken(ISSUER, "grant", jag.getDigest(), ALICE, "client"))
                .setClientId("client").setAccessTokenIssuer(ISSUER).setAccessTokenJti("issued")
                .setGrantedScopes(List.of("read")).setExpirationEpochSeconds(1700000300);
    }

    @Test
    public void emitsOnceFromOriginalSnapshot() {
        ExecutionStartedTraceData grant = preparedGrant();
        cache.values.clear();
        service.afterIdJagAccessToken(grant);
        service.afterIdJagAccessToken(grant);
        assertEquals(emitter.emitted.size(), 2);
        TraceRecordContent record = emitter.emitted.get(1);
        assertEquals(record.getEventKind(), "EXECUTION_STARTED");
        grant.getExecutionAttributes().forEach((key, value) -> assertEquals(record.getTrace().get(key).asText(), value));
        assertEquals(record.getParentRecordIds().at("/0/producer_id").asText(), "producer-1");
        assertEquals(record.getTrace().at("/event/bootstrap/exchange_context/exchange_service_id").asText(), "current");
        assertEquals(record.getTrace().at("/subject/human_sponsor/sub").asText(), "alice");
    }

    @Test
    public void skippedIssuanceConsumesPreparationOnce() {
        ExecutionStartedTraceData grant = preparedGrant();
        service.onIdJagAccessTokenSkipped(grant.getExecutionAttributes(), SkipReason.INVALID_TOKEN_CLAIMS);
        service.onIdJagAccessTokenSkipped(grant.getExecutionAttributes(), SkipReason.INVALID_TOKEN_CLAIMS);
        service.afterIdJagAccessToken(grant);
        service.clearIdJagAccessToken();
        assertEquals(service.skippedBootstraps(BootstrapSkip.INVALID_TOKEN_CLAIMS), 1L);
        assertEquals(service.skippedBootstraps(BootstrapSkip.INVALID_GRANT), 0L);
        assertEquals(emitter.emitted.size(), 1);
    }

    @Test
    public void disabledBootstrapDoesNotCountSkips() {
        assertTrue(service.beforeIdJagAccessToken(ISSUER, "grant", null, ALICE, "client").isEmpty());
        ExecutionStartedTraceData grant = preparedGrant();
        conf.setTraceEmitTokenExchangeBootstrap(false);
        service.onIdJagAccessTokenSkipped(grant.getExecutionAttributes(), SkipReason.STORED_TOKEN_MISMATCH);
        conf.setTraceEmitTokenExchangeBootstrap(true);
        service.afterIdJagAccessToken(grant);
        emitter.ready = false;
        assertTrue(service.beforeIdJagAccessToken(ISSUER, "grant", null, ALICE, "client").isEmpty());
        for (BootstrapSkip reason : BootstrapSkip.values()) {
            assertEquals(service.skippedBootstraps(reason), 0L);
        }
        assertEquals(emitter.emitted.size(), 1);
    }

    @Test
    public void failedIssuanceDiscardsPendingExecution() {
        ExecutionStartedTraceData data = preparedGrant();
        conf.setTraceEmitTokenExchangeBootstrap(false);
        service.clearIdJagAccessToken();
        conf.setTraceEmitTokenExchangeBootstrap(true);
        service.afterIdJagAccessToken(data);
        assertEquals(emitter.emitted.size(), 1);
    }

    @Test
    public void mismatchConsumesPreparationEvenWhenRetriedWithCorrectPair() {
        for (String field : List.of("execution_authority", "trace_execution_id")) {
            ExecutionStartedTraceData grant = preparedGrant();
            int count = emitter.emitted.size();
            String original = grant.getExecutionAttributes().put(field, "different");
            service.afterIdJagAccessToken(grant);
            grant.getExecutionAttributes().put(field, original);
            service.afterIdJagAccessToken(grant);
            assertEquals(emitter.emitted.size(), count);
        }
    }

    @Test
    public void afterRechecksGateAndConsumesIncompleteGrant() {
        ExecutionStartedTraceData grant = preparedGrant();
        conf.setTraceEmitTokenExchangeBootstrap(false);
        service.afterIdJagAccessToken(grant);
        conf.setTraceEmitTokenExchangeBootstrap(true);
        service.afterIdJagAccessToken(grant);
        assertEquals(emitter.emitted.size(), 1);
        grant = preparedGrant();
        service.afterIdJagAccessToken(grant.setClientId(null));
        service.afterIdJagAccessToken(grant.setClientId("client"));
        assertEquals(emitter.emitted.size(), 2);
        grant = preparedGrant();
        service.afterIdJagAccessToken(grant.setClientId("another-client"));
        assertEquals(emitter.emitted.size(), 3);
    }

    private IdJagTraceData exchange() {
        conf.setTraceEmitTokenExchangeBootstrap(true);
        Date login = new Date(1_700_000_000_000L);
        service.onAuthenticated(login("r1", login, "alice"));
        service.onIdTokenIssued(idToken("upstream", login, "r1").setSubject("alice"));
        return new IdJagTraceData().setIssuer(ISSUER).setJti("grant").setIdTokenIssuer(ISSUER)
                .setIdTokenJti("upstream").setSessionId("sid-1").setAuthenticationTime(login)
                .setDigest("sha256:" + "ab".repeat(32));
    }

    @Test
    public void idJagSnapshotSurvivesUpstreamExpiryAcrossNodes() {
        IdJagTraceData data = exchange().setExpirationTime(new Date(System.currentTimeMillis() + 120_000L));
        ObjectNode expected = store.getBootstrapBinding(ISSUER, "upstream");
        emitter.producerId = "rotated";
        service.onIdJagIssued(data);
        assertEquals(cache.lastKey, "trace:b2:" + ISSUER + ":grant");
        assertTrue(cache.lastTtl >= 178 && cache.lastTtl <= 180);
        cache.values.remove("trace:b1:" + ISSUER + ":upstream");
        TraceBindingStore other = new TraceBindingStore(cache);
        assertNull(other.getBootstrapBinding(ISSUER, "upstream"));
        assertNull(other.getIdJagBinding("other", "grant"));
        expected.put("session_issuer", ISSUER).put("subject_issuer", ISSUER)
                .put("id_token_issuer", ISSUER).put("id_token_jti", "upstream").put("id_jag_digest", data.getDigest());
        assertTrue(expected.equals(other.getIdJagBinding(ISSUER, "grant")));
        assertEquals(emitter.emitted.size(), 1);
    }

    @Test
    public void idJagRequiresCompleteMatchingEvidenceAndReadiness() {
        IdJagTraceData data = exchange();
        service.onIdJagIssued(data.setIssuer("other"));
        assertNull(store.getIdJagBinding("other", "grant"));
        service.onIdJagIssued(data.setIssuer(ISSUER).setIdTokenIssuer("other"));
        service.onIdJagIssued(data.setIdTokenIssuer(ISSUER).setIdTokenJti("expired"));
        service.onIdJagIssued(data.setIdTokenJti("upstream").setSessionId("different"));
        service.onIdJagIssued(data.setSessionId("sid-1").setAuthenticationTime(new Date(0)));
        service.onIdJagIssued(data.setAuthenticationTime(null).setDigest("invalid"));
        conf.setTraceEmitTokenExchangeBootstrap(false);
        service.onIdJagIssued(data.setDigest("sha256:" + "a".repeat(64)));
        conf.setTraceEmitTokenExchangeBootstrap(true);
        emitter.ready = false;
        service.onIdJagIssued(data);
        emitter.ready = true;
        ObjectNode incomplete = store.getIdTokenBinding(ISSUER, "upstream");
        incomplete.remove("subject");
        store.putIdTokenBinding(ISSUER, "upstream", incomplete, 60);
        service.onIdJagIssued(data);
        assertNull(store.getIdJagBinding(ISSUER, "grant"));
    }

    @Test
    public void idJagAllowsAbsentAuthenticationTimeAndUsesConfiguredFallback() {
        service.onIdJagIssued(exchange().setAuthenticationTime(null));
        assertEquals(cache.lastTtl, conf.getIdJagLifetime() + 60);
        assertEquals(store.getIdJagBinding(ISSUER, "grant").get("auth_time").asLong(), 1_700_000_000L);
    }

    @Test
    public void preparationRequiresLocalEvidenceAndBothGates() {
        IdJagTraceData data = exchange();
        String digest = data.getDigest();
        service.onIdJagIssued(data);
        assertTrue(service.beforeIdJagAccessToken("grant").isEmpty());
        assertTrue(service.beforeIdJagAccessToken(ISSUER, "grant", digest).isEmpty());
        assertTrue(service.beforeIdJagAccessToken(ISSUER, "grant", "sha256:" + "00".repeat(32), ALICE, "client").isEmpty());
        assertTrue(service.beforeIdJagAccessToken(ISSUER, "", digest, ALICE, "client").isEmpty());
        assertTrue(service.beforeIdJagAccessToken(ISSUER, "grant", null, ALICE, "client").isEmpty());
        assertTrue(service.beforeIdJagAccessToken("other", "grant", digest, ALICE, "client").isEmpty());
        conf.setTraceEmitTokenExchangeBootstrap(false);
        assertTrue(service.beforeIdJagAccessToken(ISSUER, "grant", digest, ALICE, "client").isEmpty());
        conf.setTraceEmitTokenExchangeBootstrap(true);
        emitter.ready = false;
        assertTrue(service.beforeIdJagAccessToken(ISSUER, "grant", digest, ALICE, "client").isEmpty());
    }

    @Test
    public void expiredOrCorruptSnapshotDoesNotPrepare() {
        IdJagTraceData data = exchange();
        service.onIdJagIssued(data);
        ObjectNode valid = store.getIdJagBinding(ISSUER, "grant");
        for (String field : List.of("session_issuer", "subject_issuer", "id_token_issuer", "subject",
                "id_token_jti", "auth_time", "producer_id", "session_id", "record_id", "id_jag_digest", "user_fingerprint")) {
            store.putIdJagBinding(ISSUER, "grant", valid.deepCopy().put(field, field.endsWith("issuer") ? "other" : ""), 60);
            assertTrue(service.beforeIdJagAccessToken(ISSUER, "grant", data.getDigest(), ALICE, "client").isEmpty(), field);
        }
        cache.values.put(cache.lastKey, "{");
        assertTrue(service.beforeIdJagAccessToken(ISSUER, "grant", data.getDigest(), ALICE, "client").isEmpty());
        cache.values.remove(cache.lastKey);
        assertTrue(service.beforeIdJagAccessToken(ISSUER, "grant", data.getDigest(), ALICE, "client").isEmpty());
    }

    @Test
    public void afterConsumesOnlyOnceEvenOnMismatch() {
        IdJagTraceData data = exchange();
        service.onIdJagIssued(data);
        Map<String, String> pair = service.beforeIdJagAccessToken(ISSUER, "grant", data.getDigest(), ALICE, "client");
        assertEquals(pair.size(), 2);
        assertEquals(pair.get("execution_authority"), ISSUER);
        assertEquals(UUID.fromString(pair.get("trace_execution_id")).version(), 4);
        service.afterIdJagAccessToken(new ExecutionStartedTraceData().setExecutionAttributes(pair));
        assertNull(request.consume(pair));
        Map<String, String> fresh = service.beforeIdJagAccessToken(ISSUER, "grant", data.getDigest(), ALICE, "client");
        assertNull(request.consume(pair));
        assertNull(request.consume(fresh));
        assertEquals(emitter.emitted.size(), 1);
    }

    @Test
    public void concurrentRequestsKeepIndependentSnapshots() throws Exception {
        IdJagTraceData data = exchange();
        service.onIdJagIssued(data);
        service.onIdJagIssued(data.setJti("second"));
        ExecutionPreparation second = new ExecutionPreparation();
        AuthTraceServiceImpl other = new AuthTraceServiceImpl(emitter, store, conf, second);
        CyclicBarrier barrier = new CyclicBarrier(2);
        CompletableFuture<Map<String, String>> future = CompletableFuture.supplyAsync(() -> {
            Map<String, String> pair = other.beforeIdJagAccessToken(ISSUER, "second", data.getDigest(), ALICE, "client");
            try {
                barrier.await(10, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new AssertionError(e);
            }
            assertEquals(second.consume(pair).idJagJti, "second");
            return pair;
        });
        Map<String, String> pair = service.beforeIdJagAccessToken(ISSUER, "grant", data.getDigest(), ALICE, "client");
        barrier.await(10, TimeUnit.SECONDS);
        assertTrue(!pair.equals(future.get(10, TimeUnit.SECONDS)));
        cache.values.clear();
        ExecutionPreparation.Snapshot snapshot = request.consume(pair);
        assertEquals(snapshot.idJagJti, "grant");
        assertEquals(snapshot.subject, "alice");
        assertEquals(snapshot.idTokenJti, "upstream");
        assertNull(request.consume(pair));
    }

    @Test
    public void identicalTokenIdsAtDifferentIssuersKeepSeparateParents() {
        IdJagTraceData first = exchange();
        service.onIdJagIssued(first);
        String issuer = "https://second.example.org";
        AppConfiguration config = new AppConfiguration();
        config.setIssuer(issuer);
        config.setTraceProducerId("second");
        config.setIdTokenLifetime(3600);
        config.setTraceEmitTokenExchangeBootstrap(true);
        AuthTraceServiceImpl second = cache.newRequest(config, emitter);
        Date time = first.getAuthenticationTime();
        second.onAuthenticated(login("r2", time, "bob").setUserFingerprint(BOB));
        second.onIdTokenIssued(idToken("upstream", time, "r2").setSubject("bob").setUserFingerprint(BOB));
        String digest = "sha256:" + "cd".repeat(32);
        second.onIdJagIssued(new IdJagTraceData().setIssuer(issuer).setIdTokenIssuer(issuer)
                .setIdTokenJti("upstream").setJti("grant").setSessionId("sid-1").setDigest(digest));
        assertEquals(store.getIdJagBinding(issuer, "grant").get("record_id").asText(), "r2");
        assertEquals(store.getIdJagBinding(ISSUER, "grant").get("record_id").asText(), "r1");
        assertTrue(second.beforeIdJagAccessToken(issuer, "grant", first.getDigest(), BOB, "client").isEmpty());
        assertTrue(service.beforeIdJagAccessToken(ISSUER, "grant", digest, ALICE, "client").isEmpty());
        assertEquals(second.beforeIdJagAccessToken(issuer, "grant", digest, BOB, "client").get("execution_authority"), issuer);
        assertEquals(service.beforeIdJagAccessToken(ISSUER, "grant", first.getDigest(), ALICE, "client").get("execution_authority"), ISSUER);
    }

    @Test
    public void countsMissingMismatchedAndUnavailableEvidenceWithoutPreparing() {
        IdJagTraceData data = exchange();
        service.onIdJagIssued(data);
        String digest = data.getDigest();
        assertTrue(service.beforeIdJagAccessToken(ISSUER, "missing", digest, ALICE, "client").isEmpty());
        assertTrue(service.beforeIdJagAccessToken(ISSUER, "grant", "sha256:" + "0".repeat(64), ALICE, "client").isEmpty());
        assertTrue(service.beforeIdJagAccessToken("other", "grant", digest, ALICE, "client").isEmpty());
        cache.unavailable = true;
        assertTrue(service.beforeIdJagAccessToken(ISSUER, "grant", digest, ALICE, "client").isEmpty());
        assertEquals(service.skippedBootstraps(BootstrapSkip.MISSING_BINDING), 1L);
        assertEquals(service.skippedBootstraps(BootstrapSkip.MISMATCHED_BINDING), 1L);
        assertEquals(service.skippedBootstraps(BootstrapSkip.INVALID_ASSERTION), 1L);
        assertEquals(service.skippedBootstraps(BootstrapSkip.CACHE_FAILURE), 1L);
        assertEquals(emitter.emitted.size(), 1);
    }

    @Test
    public void compactTokensCannotBecomeCacheKeysOrReferences() {
        IdJagTraceData jag = exchange();
        for (String token : List.of("eyJhbGciOiJFZERTQSJ9.e30.c2lnbmF0dXJl", "eyJhbGciOiJkaXIifQ..aXY.Y2lwaGVy.dGFn")) {
            int entries = cache.values.size();
            service.onIdTokenIssued(idToken(token, jag.getAuthenticationTime(), "r1").setSubject("alice"));
            service.onIdJagIssued(jag.setJti(token));
            assertEquals(cache.values.size(), entries);
            ExecutionStartedTraceData data = preparedGrant().setAccessTokenJti(token);
            int queued = emitter.emitted.size();
            service.afterIdJagAccessToken(data);
            assertEquals(emitter.emitted.size(), queued);
        }
        assertEquals(service.skippedBootstraps(BootstrapSkip.INVALID_GRANT), 2L);
    }

    private static AuthenticationTraceData login(String recordId, Date time, String subject) {
        return new AuthenticationTraceData().setRecordId(recordId).setSessionId("sid-1")
                .setSubject(subject).setUserFingerprint(ALICE).setAuthenticationTime(time).setAcr("basic");
    }

    @Test
    public void onIdTokenIssued_ttlFollowsIdTokenExpiration() {
        Map<String, String> attributes = new HashMap<>();
        Date login = new Date();
        String recordId = service.prepareAuthentication(attributes, login);

        service.onIdTokenIssued(idToken("jti-1", login, recordId).setExpirationTime(new Date(System.currentTimeMillis() + 300_000L)));

        assertTrue(cache.lastTtl >= 358 && cache.lastTtl <= 360, "ttl " + cache.lastTtl);
    }

    @Test
    public void onIdTokenIssued_noBindingWithoutMatchingAuthentication() {
        service.onIdTokenIssued(idToken("jti-1", new Date(), ""));
        service.onIdTokenIssued(idToken("jti-2", new Date(), null));
        service.onIdTokenIssued(null);

        assertTrue(cache.values.isEmpty());
    }

    @Test
    public void bindingTtl_usesDefaultWithoutExpiration() {
        assertEquals(AuthTraceServiceImpl.bindingTtl(null, 3600), 3660);
        assertEquals(AuthTraceServiceImpl.bindingTtl(new Date(0L), 3600), 60);
    }

    private static IdTokenTraceData idToken(String jti, Date authTime, String recordId) {
        return new IdTokenTraceData().setJti(jti).setSessionId("sid-1").setAuthenticationTime(authTime)
                .setRecordId(recordId).setUserFingerprint(ALICE);
    }

    static final class RecordingEmitter extends TraceEmitter {
        final List<TraceRecordContent> emitted = new ArrayList<>();

        String producerId = "producer-1";
        boolean ready = true;

        @Override
        public boolean isReady() {
            return ready;
        }

        @Override
        public String emitWithProducerId(TraceRecordContent content) {
            if (producerId != null) {
                emitted.add(content);
            }
            return producerId;
        }

        @Override
        public boolean emit(TraceRecordContent content) {
            emitted.add(content);
            return true;
        }
    }
}
