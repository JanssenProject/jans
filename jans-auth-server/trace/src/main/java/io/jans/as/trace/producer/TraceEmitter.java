/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.trace.producer;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.PrivateKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.node.ObjectNode;

import io.jans.as.common.service.common.EncryptionService;
import io.jans.as.model.configuration.AppConfiguration;
import io.jans.util.security.StringEncrypter.EncryptionException;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Signs queued records and hands them to {@link TraceLockTransport} on one background thread, so a request thread
 * never waits for signing or for Lock.
 * <p>
 * A full queue drops the newest record, counts it and logs it; it never blocks a request. A record that Lock does
 * not accept after retries is logged with its record_id. Signing happens just before delivery, in queue order, so
 * the producer chain follows the order of delivery.
 */
@ApplicationScoped
public class TraceEmitter {

    static final String CHAIN_STATE_FILE_NAME = "trace-chain-state.json";
    static final int QUEUE_CAPACITY = 1000;
    static final int DISCOVERY_ATTEMPTS = 3;
    static final Duration STARTUP_RETRY_DELAY = Duration.ofSeconds(10);

    private static final Logger LOG = LoggerFactory.getLogger(TraceEmitter.class);

    @Inject
    private AppConfiguration appConfiguration;

    @Inject
    private EncryptionService encryptionService;

    @Inject
    private TraceLockTransport transport;

    /** Package-visible so tests can run deliveries inline. */
    Executor delivery;
    /** Package-visible so tests can supply the key without a key store file. */
    Function<TraceSettings, PrivateKey> keySupplier;
    Function<String, String> endpointResolver = new TraceLockDiscovery()::resolve;
    TraceLockTransport.Sleeper discoverySleeper = Thread::sleep;
    Clock clock = Clock.systemUTC();

    private final ExecutorService executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(QUEUE_CAPACITY), r -> {
                Thread thread = new Thread(r, "jans-auth-trace-emitter");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.AbortPolicy());

    private final AtomicLong droppedRecords = new AtomicLong();
    private final AtomicLong failedDeliveries = new AtomicLong();
    private final AtomicReference<Pipeline> pipelineRef = new AtomicReference<>();
    private final AtomicReference<List<String>> reportedMissing = new AtomicReference<>();
    // Only the delivery worker reads or writes the startup retry state.
    private TraceSettings failedSettings;
    private Instant retryStartupAt;

    static final class Pipeline {
        final TraceSettings settings;
        final TraceChainState chainState;

        Pipeline(TraceSettings settings, TraceChainState chainState) {
            this.settings = settings;
            this.chainState = chainState;
        }
    }

    public TraceEmitter() {
    }

    TraceEmitter(AppConfiguration appConfiguration, EncryptionService encryptionService, TraceLockTransport transport) {
        this.appConfiguration = appConfiguration;
        this.encryptionService = encryptionService;
        this.transport = transport;
    }

    /**
     * @return true when emission is on and all required settings are present
     */
    public boolean isReady() {
        return TraceGate.isEnabled(appConfiguration) && isConfigured(TraceSettings.of(appConfiguration));
    }

    private boolean isConfigured(TraceSettings settings) {
        List<String> missing = settings.missing();
        if (missing.isEmpty()) {
            reportedMissing.set(null);
            return true;
        }
        if (!missing.equals(reportedMissing.getAndSet(missing))) {
            LOG.warn("TRACE emission is enabled but not configured, records are not sent; missing: {}", missing);
        }
        return false;
    }

    /**
     * Queues one record. Never throws and never blocks.
     *
     * @return true if the record was queued
     */
    public boolean emit(TraceRecordContent content) {
        return emitWithProducerId(content) != null;
    }

    /** Returns the producer from the exact settings queued with the record, or null on rejection. */
    public String emitWithProducerId(TraceRecordContent content) {
        if (content == null || !TraceGate.isEnabled(appConfiguration)) {
            return null;
        }
        TraceSettings settings = TraceSettings.of(appConfiguration);
        if (!isConfigured(settings)) {
            return null;
        }
        Runnable task = () -> deliver(settings, content);
        try {
            if (delivery != null) {
                delivery.execute(task);
            } else {
                executor.execute(task);
            }
            return settings.getProducerId();
        } catch (RejectedExecutionException e) {
            long dropped = droppedRecords.incrementAndGet();
            LOG.error("TRACE record {} dropped: the delivery queue is full or the emitter is shut down; dropped so far {}",
                    content.getRecordId(), dropped);
            return null;
        }
    }

    /** @return records dropped because the queue was full or the emitter was shut down */
    public long droppedRecords() {
        return droppedRecords.get();
    }

    /** Counts queued records whose delivery failed, once per task even if the transport retried. */
    public long failedDeliveries() {
        return failedDeliveries.get();
    }

    void deliver(TraceSettings queuedUnder, TraceRecordContent content) {
        boolean delivered = false;
        try {
            if (!TraceGate.isEnabled(appConfiguration)) {
                LOG.debug("TRACE record {} not sent: emission was disabled before it was signed", content.getRecordId());
                return;
            }
            if (!queuedUnder.equals(TraceSettings.of(appConfiguration))) {
                LOG.error("TRACE record {} not sent: the TRACE settings changed before it was signed",
                        content.getRecordId());
                return;
            }
            if (queuedUnder.equals(failedSettings) && clock.instant().isBefore(retryStartupAt)) {
                LOG.debug("TRACE record {} not sent: the producer could not start with the current settings",
                        content.getRecordId());
                return;
            }
            String endpoint = resolveEndpoint(queuedUnder);
            if (!queuedUnder.equals(liveSettings())) {
                LOG.debug("TRACE record {} not sent: settings changed during Lock discovery", content.getRecordId());
                return;
            }
            if (endpoint == null) {
                LOG.error("TRACE record {} ({}) not delivered: Lock TRACE discovery unavailable",
                        content.getRecordId(), content.getEventKind());
                return;
            }

            Pipeline current;
            try {
                current = pipeline(queuedUnder);
            } catch (RuntimeException e) {
                retryStartupAt = clock.instant().plus(STARTUP_RETRY_DELAY);
                failedSettings = queuedUnder;
                LOG.error("TRACE producer could not start. Will retry on the next record at or after {} "
                        + "or when settings change.", retryStartupAt, e);
                return;
            }
            failedSettings = null;
            String destination = TraceHashes.sha256Hex((queuedUnder.getLockDiscoveryUrl() + "\n" + endpoint)
                    .getBytes(StandardCharsets.UTF_8));
            String pendingGenesis = current.chainState.getPendingGenesis();
            if (pendingGenesis != null) {
                if (!current.chainState.matchesDestination(destination)) {
                    LOG.error("TRACE pending genesis has an unknown or different Lock destination. Restore the original "
                            + "destination or provision a separate chain state before sending records.");
                    return;
                }
                TraceLockTransport.Outcome replay = transport.deliver(endpoint, pendingGenesis, queuedUnder, this::liveSettings);
                if (replay == TraceLockTransport.Outcome.ACCEPTED) {
                    current.chainState.acknowledgeGenesis();
                } else if (replay == TraceLockTransport.Outcome.REJECTED && queuedUnder.equals(liveSettings())
                        && current.chainState.recoverRejectedGenesis(queuedUnder.getKeyAlias())) {
                    LOG.warn("Lock rejected the pending genesis signed with a previous key. Starting independent TRACE chain {}",
                            current.chainState.getChainId());
                } else {
                    LOG.error("TRACE record {} not delivered: the pending genesis is awaiting delivery to Lock ({})",
                            content.getRecordId(), replay);
                    return;
                }
            }
            if (!queuedUnder.equals(liveSettings())) {
                return;
            }

            ObjectNode unsigned = TraceEnvelope.build(content, queuedUnder.getProducerId(), queuedUnder.getProducerId(),
                    queuedUnder.getKeyAlias(), clock);
            ObjectNode signed = current.chainState.signAndAdvance(unsigned, destination);
            TraceLockTransport.Outcome result = transport.deliver(endpoint, signed.toString(), queuedUnder, this::liveSettings);
            if (result == TraceLockTransport.Outcome.ACCEPTED) {
                delivered = true;
                current.chainState.acknowledgeGenesis();
            } else if (current.chainState.getPendingGenesis() != null) {
                LOG.warn("TRACE genesis {} has been retained for replay after delivery outcome {}",
                        content.getRecordId(), result);
            } else {
                LOG.error("TRACE record {} ({}) not delivered to Lock, outcome {}; later records will show a coverage gap",
                        content.getRecordId(), content.getEventKind(), result);
            }
        } catch (RuntimeException e) {
            LOG.error("TRACE delivery failed for record {} ({})", content.getRecordId(), e.getClass().getSimpleName());
        } finally {
            if (!delivered) {
                failedDeliveries.incrementAndGet();
            }
        }
    }

    private String resolveEndpoint(TraceSettings queuedUnder) {
        for (int attempt = 1; attempt <= DISCOVERY_ATTEMPTS && queuedUnder.equals(liveSettings()); attempt++) {
            String endpoint = endpointResolver.apply(queuedUnder.getLockDiscoveryUrl());
            if (endpoint != null) {
                return endpoint;
            }
            if (attempt < DISCOVERY_ATTEMPTS && queuedUnder.equals(liveSettings())) {
                try {
                    discoverySleeper.sleep(TraceLockDiscovery.RETRY_DELAY.toMillis());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
        }
        return null;
    }

    /**
     * @return the current settings, or null while emission is disabled, so a delivery in progress stops
     */
    TraceSettings liveSettings() {
        return TraceGate.isEnabled(appConfiguration) ? TraceSettings.of(appConfiguration) : null;
    }

    private Pipeline pipeline(TraceSettings settings) {
        Pipeline current = pipelineRef.get();
        if (current != null && current.settings.equals(settings)) {
            return current;
        }
        synchronized (this) {
            current = pipelineRef.get();
            if (current != null && current.settings.equals(settings)) {
                return current;
            }
            boolean preRegistered = settings.isPreRegistered();
            PrivateKey key = keySupplier != null ? keySupplier.apply(settings) : loadKey(settings);
            Path stateFile = Path.of(settings.getKeyStorePath()).resolveSibling(CHAIN_STATE_FILE_NAME);
            TraceChainState chainState = new TraceChainState(stateFile, settings.getProducerId(), new TraceSigner(key),
                    preRegistered);
            current = new Pipeline(settings, chainState);
            pipelineRef.set(current);
            return current;
        }
    }

    private PrivateKey loadKey(TraceSettings settings) {
        String password;
        try {
            password = encryptionService.decrypt(settings.getEncryptedKeyStorePassword());
        } catch (EncryptionException e) {
            throw new IllegalStateException("Failed to decrypt traceSigningKeyPassword", e);
        }
        char[] chars = password.toCharArray();
        try {
            return TraceKeyLoader.load(settings.getKeyStorePath(), chars, settings.getKeyAlias());
        } finally {
            Arrays.fill(chars, '\0');
        }
    }

    @PreDestroy
    void shutdown() {
        droppedRecords.addAndGet(executor.shutdownNow().size());
        try {
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                LOG.warn("TRACE emitter did not stop within 5 s");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        long pending = droppedRecords.get();
        if (pending > 0) {
            LOG.warn("TRACE emitter stopped; records dropped during this run: {}", pending);
        }
    }

    void stopAndDiscardForTest() throws InterruptedException {
        executor.shutdownNow();
        executor.awaitTermination(10, TimeUnit.SECONDS);
    }
}
