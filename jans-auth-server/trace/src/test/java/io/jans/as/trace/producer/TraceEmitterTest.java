/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.trace.producer;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.RejectedExecutionException;

import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.jans.as.model.configuration.AppConfiguration;

public class TraceEmitterTest {

    private static final String DISCOVERY_URL = "https://lock.example.org/.well-known/govops-trace-configuration";
    private static final String ENDPOINT = "https://lock.example.org/jans-lock/api/v1/audit/trace";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private AppConfiguration conf;
    private TraceFakes.RecordingTransport transport;
    private TraceEmitter emitter;
    private List<Runnable> queued;
    private Path dir;

    @BeforeMethod
    public void setUp() throws Exception {
        dir = Files.createTempDirectory("auth-trace-emitter");
        conf = new AppConfiguration();
        conf.setIssuer("https://idp.example.org");
        conf.setTokenEndpoint("https://idp.example.org/jans-auth/restv1/token");
        conf.setFeatureFlags(List.of("trace_emission"));
        conf.setTraceProducerId("jans-auth");
        conf.setTraceLockDiscoveryUrl(DISCOVERY_URL);
        conf.setTraceSigningKey(dir.resolve("trace.bcfks").toString());
        conf.setTraceSigningKeyAlias("auth-trace-1");
        conf.setTraceSigningKeyPassword("enc-key-password");
        conf.setTraceClientId("trace-client");
        conf.setTraceClientPassword("enc-client-secret");

        transport = new TraceFakes.RecordingTransport();
        emitter = new TraceEmitter(conf, new TraceFakes.FakeEncryption(), transport);
        emitter.endpointResolver = discoveryUrl -> ENDPOINT;
        KeyPair keyPair = TraceTestKeys.newKeyPair();
        emitter.keySupplier = settings -> keyPair.getPrivate();
        queued = new ArrayList<>();
        emitter.delivery = queued::add;
    }

    @Test
    public void queuedRecordIsSignedAndDelivered() throws Exception {
        assertTrue(emitter.emit(content()));
        assertEquals(queued.size(), 1);
        queued.get(0).run();

        assertEquals(transport.delivered.size(), 1);
        JsonNode record = MAPPER.readTree(transport.delivered.get(0));
        assertEquals(record.path("producer").asText(), "jans-auth");
        assertEquals(record.path("kid").asText(), "auth-trace-1");
        assertEquals(record.path("trace").path("event_kind").asText(), "AUTHENTICATION_EVENT");
        assertEquals(record.path("trace").path("eat_profile").asText(), TraceEnvelope.EAT_PROFILE);
        assertEquals(record.path("producer_chain").path("sequence_number").asLong(), 1L);
        assertTrue(Files.exists(dir.resolve(TraceEmitter.CHAIN_STATE_FILE_NAME)));
    }

    @Test
    public void featureFlagOffQueuesNothing() {
        conf.setFeatureFlags(List.of("ssa"));
        assertFalse(emitter.emit(content()));
        assertTrue(queued.isEmpty());
    }

    @Test
    public void emptyFeatureFlagsQueueNothing() {
        conf.setFeatureFlags(List.of());
        assertFalse(emitter.emit(content()));
        assertTrue(queued.isEmpty());
    }

    @Test
    public void missingSettingsQueueNothing() {
        conf.setTraceLockDiscoveryUrl(null);
        assertFalse(emitter.isReady());
        assertFalse(emitter.emit(content()));
        assertTrue(queued.isEmpty());
    }

    @Test
    public void settingsChangedBeforeSigningDropRecordWithoutChainGap() {
        assertTrue(emitter.emit(content()));
        conf.setTraceLockDiscoveryUrl("https://other.example.org/.well-known/govops-trace-configuration");
        queued.get(0).run();

        assertTrue(transport.delivered.isEmpty());
        assertFalse(Files.exists(dir.resolve(TraceEmitter.CHAIN_STATE_FILE_NAME)));
    }

    @Test
    public void discoveryRunsInWorkerAndMustResolveBeforeSigning() {
        AtomicInteger discoveries = new AtomicInteger();
        List<Long> delays = new ArrayList<>();
        emitter.discoverySleeper = delays::add;
        emitter.endpointResolver = url -> {
            assertEquals(url, DISCOVERY_URL);
            discoveries.incrementAndGet();
            return null;
        };
        assertTrue(emitter.emit(content()));
        assertEquals(discoveries.get(), 0);

        queued.get(0).run();

        assertEquals(discoveries.get(), TraceEmitter.DISCOVERY_ATTEMPTS);
        assertEquals(delays, List.of(TraceLockDiscovery.RETRY_DELAY.toMillis(), TraceLockDiscovery.RETRY_DELAY.toMillis()));
        assertTrue(transport.delivered.isEmpty());
        assertFalse(Files.exists(dir.resolve(TraceEmitter.CHAIN_STATE_FILE_NAME)));
    }

    @Test
    public void discoveryRecoveryDeliversTheSameQueuedRecord() throws Exception {
        AtomicInteger discoveries = new AtomicInteger();
        emitter.endpointResolver = url -> discoveries.incrementAndGet() == 1 ? null : ENDPOINT;
        emitter.discoverySleeper = delay -> { };
        TraceRecordContent record = content();

        assertTrue(emitter.emit(record));
        queued.get(0).run();

        assertEquals(discoveries.get(), 2);
        assertEquals(transport.delivered.size(), 1);
        assertEquals(MAPPER.readTree(transport.delivered.get(0)).get("record_id").asText(), record.getRecordId());
    }

    @Test
    public void disablingTraceDuringDiscoveryCancelsTheRetry() {
        AtomicInteger discoveries = new AtomicInteger();
        emitter.endpointResolver = url -> {
            discoveries.incrementAndGet();
            return null;
        };
        emitter.discoverySleeper = delay -> conf.setFeatureFlags(List.of());

        assertTrue(emitter.emit(content()));
        queued.get(0).run();

        assertEquals(discoveries.get(), 1);
        assertTrue(transport.delivered.isEmpty());
        assertFalse(Files.exists(dir.resolve(TraceEmitter.CHAIN_STATE_FILE_NAME)));
    }

    @Test
    public void disabledBeforeSigningDropsRecord() {
        assertTrue(emitter.emit(content()));
        conf.setFeatureFlags(List.of());
        queued.get(0).run();

        assertTrue(transport.delivered.isEmpty());
    }

    @Test
    public void fullQueueDropsAndCounts() {
        Executor rejecting = task -> {
            throw new RejectedExecutionException("full");
        };
        emitter.delivery = rejecting;
        assertFalse(emitter.emit(content()));
        assertEquals(emitter.droppedRecords(), 1L);
    }

    @Test
    public void undeliveredGenesisIsReplayedBeforeLaterRecordsAfterRestart() throws Exception {
        KeyPair keyPair = TraceTestKeys.newKeyPair();
        emitter.keySupplier = settings -> keyPair.getPrivate();
        transport.outcome = TraceLockTransport.Outcome.EXHAUSTED;
        emitter.emit(content());
        emitter.emit(content());
        queued.forEach(Runnable::run);

        assertEquals(transport.delivered.size(), 2);
        String genesis = transport.delivered.get(0);
        assertEquals(transport.delivered.get(1), genesis);
        JsonNode state = MAPPER.readTree(dir.resolve(TraceEmitter.CHAIN_STATE_FILE_NAME).toFile());
        assertEquals(state.path("next_sequence").asLong(), 2L);
        assertEquals(state.path("pending_genesis").asText(), genesis);

        transport.outcome = TraceLockTransport.Outcome.ACCEPTED;
        TraceEmitter restarted = new TraceEmitter(conf, new TraceFakes.FakeEncryption(), transport);
        restarted.keySupplier = settings -> keyPair.getPrivate();
        restarted.endpointResolver = url -> ENDPOINT;
        restarted.delivery = Runnable::run;

        restarted.emit(content());

        assertEquals(transport.delivered.size(), 4);
        assertEquals(transport.delivered.get(2), genesis);
        assertEquals(MAPPER.readTree(transport.delivered.get(3)).at("/producer_chain/sequence_number").asLong(), 2L);
        JsonNode resumed = MAPPER.readTree(dir.resolve(TraceEmitter.CHAIN_STATE_FILE_NAME).toFile());
        assertFalse(resumed.has("pending_genesis"));
    }

    @Test
    public void pendingGenesisNeverMovesToAnotherDestination() {
        emitter.delivery = Runnable::run;
        transport.outcome = TraceLockTransport.Outcome.EXHAUSTED;
        emitter.emit(content());
        conf.setTraceLockDiscoveryUrl("https://other.example.org/discovery");
        emitter.emit(content());
        conf.setTraceLockDiscoveryUrl(DISCOVERY_URL);
        emitter.endpointResolver = url -> ENDPOINT + "/other";
        emitter.emit(content());
        assertEquals(transport.delivered.size(), 1);
    }

    @Test
    public void onlyPermanentRejectionAfterKeyChangeStartsIndependentChain() throws Exception {
        emitter.delivery = Runnable::run;
        transport.outcome = TraceLockTransport.Outcome.REJECTED;
        emitter.emit(content());
        emitter.emit(content());
        String original = transport.delivered.get(0);
        assertEquals(transport.delivered.get(1), original);
        KeyPair replacement = TraceTestKeys.newKeyPair();
        emitter.keySupplier = settings -> replacement.getPrivate();
        conf.setTraceSigningKeyAlias("auth-trace-2");
        transport.outcome = TraceLockTransport.Outcome.EXHAUSTED;
        emitter.emit(content());
        assertEquals(transport.delivered.size(), 3);
        assertEquals(transport.delivered.get(2), original);
        transport.outcome = TraceLockTransport.Outcome.REJECTED;
        emitter.emit(content());
        assertEquals(transport.delivered.get(3), original);
        JsonNode fresh = MAPPER.readTree(transport.delivered.get(4));
        assertEquals(fresh.path("kid").asText(), "auth-trace-2");
        JsonNode chain = fresh.path("producer_chain");
        assertEquals(chain.path("sequence_number").asLong(), 1L);
        assertFalse(chain.has("chain_link"));
        assertFalse(chain.path("producer_chain_id").equals(MAPPER.readTree(original).at("/producer_chain/producer_chain_id")));
        transport.outcome = TraceLockTransport.Outcome.ACCEPTED;
        emitter.emit(content());
        assertEquals(transport.delivered.get(5), transport.delivered.get(4));
        assertEquals(MAPPER.readTree(transport.delivered.get(6)).at("/producer_chain/sequence_number").asLong(), 2L);
    }

    @Test
    public void undeliveredNonGenesisRecordDoesNotStopChain() throws Exception {
        emitter.emit(content());
        queued.get(0).run();
        transport.outcome = TraceLockTransport.Outcome.EXHAUSTED;
        emitter.emit(content());
        queued.get(1).run();

        JsonNode state = MAPPER.readTree(dir.resolve(TraceEmitter.CHAIN_STATE_FILE_NAME).toFile());
        assertEquals(state.path("next_sequence").asLong(), 3L);
        assertFalse(state.has("pending_genesis"));
    }

    @Test
    public void producerStartFailureIsNotRetriedPerRecord() {
        AtomicInteger keyLoads = new AtomicInteger();
        emitter.keySupplier = settings -> {
            keyLoads.incrementAndGet();
            throw new IllegalStateException("bad key store password");
        };
        emitter.emit(content());
        emitter.emit(content());
        queued.forEach(Runnable::run);

        assertEquals(keyLoads.get(), 1);
        assertTrue(transport.delivered.isEmpty());
    }

    @Test
    public void repairedPreRegisteredChainResumesWithoutRestartOrSettingsChange() throws Exception {
        conf.setTraceChainGenesis("pre_registered");
        emitter.delivery = Runnable::run;
        Instant start = Instant.parse("2026-01-01T00:00:00Z");
        emitter.clock = Clock.fixed(start, ZoneOffset.UTC);
        emitter.emit(content());
        assertTrue(transport.delivered.isEmpty());

        Path file = dir.resolve(TraceEmitter.CHAIN_STATE_FILE_NAME);
        ObjectNode state = MAPPER.createObjectNode();
        state.put("node_id", conf.getTraceProducerId());
        state.put("producer_chain_id", "chain-registered-1");
        state.put("next_sequence", 1);
        state.put("prev_record_hash", TraceChainState.ZERO_HASH);
        MAPPER.writeValue(file.toFile(), state);

        Instant retry = start.plus(TraceEmitter.STARTUP_RETRY_DELAY);
        emitter.clock = Clock.fixed(retry.minusMillis(1), ZoneOffset.UTC);
        emitter.emit(content());
        assertTrue(transport.delivered.isEmpty());

        emitter.clock = Clock.fixed(retry, ZoneOffset.UTC);
        emitter.emit(content());
        assertEquals(transport.delivered.size(), 1);
        JsonNode chain = MAPPER.readTree(transport.delivered.get(0)).path("producer_chain");
        assertEquals(chain.path("producer_chain_id").asText(), "chain-registered-1");
        assertEquals(chain.path("sequence_number").asLong(), 1L);
    }

    @Test
    public void producerStartsAgainAfterSettingsChange() {
        AtomicInteger keyLoads = new AtomicInteger();
        KeyPair keyPair = TraceTestKeys.newKeyPair();
        emitter.keySupplier = settings -> {
            if (keyLoads.incrementAndGet() == 1) {
                throw new IllegalStateException("bad key store password");
            }
            return keyPair.getPrivate();
        };
        emitter.emit(content());
        queued.get(0).run();
        conf.setTraceSigningKeyPassword("enc-fixed-password");
        emitter.emit(content());
        queued.get(1).run();

        assertEquals(keyLoads.get(), 2);
        assertEquals(transport.delivered.size(), 1);
    }

    @Test
    public void producerStartsWithRepairedSettingsAfterRollback() {
        AtomicInteger keyLoads = new AtomicInteger();
        KeyPair keyPair = TraceTestKeys.newKeyPair();
        emitter.keySupplier = settings -> {
            if (keyLoads.incrementAndGet() == 1) {
                throw new IllegalStateException("bad key store password");
            }
            return keyPair.getPrivate();
        };
        emitter.emit(content());
        queued.get(0).run();
        conf.setTraceSigningKeyPassword("enc-other-password");
        emitter.emit(content());
        queued.get(1).run();
        conf.setTraceSigningKeyPassword("enc-key-password");
        emitter.emit(content());
        queued.get(2).run();

        assertEquals(keyLoads.get(), 3);
        assertEquals(transport.delivered.size(), 2);
    }

    @Test
    public void liveSettingsAreNullWhileEmissionIsDisabled() {
        assertEquals(emitter.liveSettings(), TraceSettings.of(conf));
        conf.setFeatureFlags(List.of());
        assertNull(emitter.liveSettings());
        conf.setFeatureFlags(List.of("identity_assertion_authz_grant"));
        assertNull(emitter.liveSettings());
    }

    @Test
    public void shutdownCountsQueuedRecords() throws Exception {
        java.util.concurrent.CountDownLatch started = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        TraceLockTransport blocking = new TraceLockTransport() {
            @Override
            public Outcome deliver(String endpoint, String recordJson, TraceSettings signedUnder, java.util.function.Supplier<TraceSettings> liveSettings) {
                started.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return Outcome.EXHAUSTED;
            }
        };
        TraceEmitter real = new TraceEmitter(conf, new TraceFakes.FakeEncryption(), blocking);
        real.endpointResolver = discoveryUrl -> ENDPOINT;
        KeyPair keyPair = TraceTestKeys.newKeyPair();
        real.keySupplier = settings -> keyPair.getPrivate();

        assertTrue(real.emit(content()));
        assertTrue(started.await(10, java.util.concurrent.TimeUnit.SECONDS));
        assertTrue(real.emit(content()));
        assertTrue(real.emit(content()));
        real.shutdown();

        assertEquals(real.droppedRecords(), 2L);
    }

    @AfterMethod
    public void cleanUp() throws Exception {
        TraceTestFiles.deleteRecursively(dir);
    }

    private static TraceRecordContent content() {
        ObjectNode trace = MAPPER.createObjectNode();
        trace.put("session_id", "sid-1");
        trace.put("session_issuer", "https://idp.example.org");
        trace.putObject("event").put("outcome", "SUCCESS");
        return new TraceRecordContent("AUTHENTICATION_EVENT", UUID.randomUUID().toString(), trace, null);
    }
}
