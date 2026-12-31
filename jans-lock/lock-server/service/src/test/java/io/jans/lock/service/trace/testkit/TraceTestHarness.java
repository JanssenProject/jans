/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.trace.testkit;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.PublicKey;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Function;

import org.slf4j.LoggerFactory;

import io.jans.lock.model.config.AppConfiguration;
import io.jans.lock.model.trace.config.TraceConfiguration;
import io.jans.lock.service.trace.TraceConstants;
import io.jans.lock.service.trace.correlation.TraceCorrelationService;
import io.jans.lock.trace.crypto.TraceCryptoProvider;
import io.jans.lock.service.trace.identity.TraceRequestContext;
import io.jans.lock.service.trace.ingest.AcceptanceResult;
import io.jans.lock.service.trace.ingest.BatchElement;
import io.jans.lock.service.trace.ingest.BatchOutcome;
import io.jans.lock.service.trace.ingest.TraceIngestExecutors;
import io.jans.lock.service.trace.ingest.TraceIngestionService;
import io.jans.lock.service.trace.model.ChainIdentity;
import io.jans.lock.service.trace.model.RetentionOutcome;
import io.jans.lock.service.trace.model.StoredTraceRecord;
import io.jans.lock.service.trace.parse.CommonAssertionValidator;
import io.jans.lock.service.trace.parse.TraceAssertionParser;
import io.jans.lock.service.trace.receipt.ChainVerificationReport;
import io.jans.lock.service.trace.receipt.TraceReceiptChain;
import io.jans.lock.service.trace.receipt.TraceReceiptRepairTimer;
import io.jans.lock.service.trace.registry.ProducerChainRegistry;
import io.jans.lock.service.trace.registry.ProducerKeyRegistry;
import io.jans.lock.service.trace.retrieve.TraceRetrievalService;
import io.jans.lock.service.trace.store.InMemoryTraceStore;
import io.jans.lock.service.trace.store.TraceStore;
import io.jans.lock.service.trace.store.TraceKeys;
import io.jans.lock.service.trace.validate.EventKindValidatorRegistry;
import io.jans.lock.service.trace.verify.TraceVerificationService;
import io.jans.lock.trace.crypto.bc.testkit.TraceTestKeys;

/**
 * Test harness: wires the real TRACE collaborators (parser, common/event-kind
 * validation, verification, correlation, receipt-chain allocation, ingestion, retrieval) around one
 * shared {@link InMemoryTraceStore} and a mutable {@link TraceConfiguration}, exactly the way
 * {@code TraceIngestionServiceTest} wires them inline. Nothing here is mocked: every
 * collaborator, including {@link AppConfiguration}, is a real instance.
 *
 * <p>Every "now" in the suite flows through {@link #setNow(long)}: it fixes
 * {@link CommonAssertionValidator}'s clock (the {@code signed_at_in_future} check) and
 * becomes the default {@code received_at_ms} for {@link #ctx(String, String, String...)}, so a test
 * is fully deterministic without touching the system clock.
 */
public final class TraceTestHarness {

	public static final String DEFAULT_CLIENT_ID = "2200.abcd";

	public static final String DEFAULT_REGISTERED_BY = "2200.admin";

	public static final String DEFAULT_NODE_ID = "node-1";

	/** One second after the design-example fixtures' {@code trace.signed_at} (1700000000s). */
	public static final long DEFAULT_NOW_MS = 1_700_000_001_000L;

	private final TraceCryptoProvider cryptoProvider;

	private final TraceKeys traceKeys;

	private final TraceStore store;

	private final AppConfiguration appConfiguration = new AppConfiguration();

	private final TraceConfiguration traceConfiguration = appConfiguration.getTraceConfiguration();

	private final ProducerKeyRegistry keyRegistry = new ProducerKeyRegistry();

	private final ProducerChainRegistry chainRegistry = new ProducerChainRegistry();

	private final CommonAssertionValidator commonValidator = new CommonAssertionValidator();

	private final TraceCorrelationService correlation = new TraceCorrelationService();

	private final TraceReceiptChain receiptChain = new TraceReceiptChain();

	private final TraceReceiptRepairTimer repairTimer = new TraceReceiptRepairTimer();

	private final TraceIngestionService ingestionService = new TraceIngestionService();

	private final TraceIngestExecutors executors = new TraceIngestExecutors();

	private final TraceRetrievalService retrievalService = new TraceRetrievalService();

	private volatile long nowMs = DEFAULT_NOW_MS;

	/** How {@link #ingest(String, TraceRequestContext)} submits a record. */
	private enum IngestPath {
		SINGLE, BULK_OF_ONE, SINGLE_AS_BATCH
	}

	private volatile IngestPath ingestPath = IngestPath.SINGLE;

	private volatile String nodeId = DEFAULT_NODE_ID;

	/** Wires the harness over the {@code JAVA} provider. */
	public TraceTestHarness() {
		this(TraceTestCrypto.javaProvider());
	}

	/** Wires the harness over {@code provider}, e.g. the {@code NATIVE} provider in a parity suite. */
	public TraceTestHarness(TraceCryptoProvider provider) {
		this(provider, InMemoryTraceStore::new);
	}

	/** Wires the harness over {@code provider} and the store {@code storeFactory} builds from the harness' {@link TraceKeys}. */
	public TraceTestHarness(TraceCryptoProvider provider, Function<TraceKeys, ? extends TraceStore> storeFactory) {
		this.cryptoProvider = provider;
		this.traceKeys = new TraceKeys(provider);
		this.store = storeFactory.apply(traceKeys);

		TraceAssertionParser parser = new TraceAssertionParser();
		setField(parser, "appConfiguration", appConfiguration);
		setField(parser, "cryptoProvider", provider);

		setField(commonValidator, "appConfiguration", appConfiguration);
		setField(commonValidator, "clock", fixedClock(nowMs));

		setField(keyRegistry, "traceStore", store);
		setField(keyRegistry, "log", LoggerFactory.getLogger(ProducerKeyRegistry.class));
		setField(keyRegistry, "cryptoProvider", provider);

		setField(chainRegistry, "traceStore", store);

		TraceVerificationService verification = new TraceVerificationService();
		setField(verification, "log", LoggerFactory.getLogger(TraceVerificationService.class));
		setField(verification, "cryptoProvider", provider);
		setField(verification, "parser", parser);
		setField(verification, "commonValidator", commonValidator);
		setField(verification, "eventKindRegistry", new EventKindValidatorRegistry());
		setField(verification, "keyRegistry", keyRegistry);

		setField(correlation, "log", LoggerFactory.getLogger(TraceCorrelationService.class));
		setField(correlation, "store", store);
		setField(correlation, "chainRegistry", chainRegistry);
		setField(correlation, "appConfiguration", appConfiguration);
		setField(correlation, "traceKeys", traceKeys);
		setField(correlation, "policyMismatchCheck", PolicyMismatchChecks.none());

		setField(receiptChain, "log", LoggerFactory.getLogger(TraceReceiptChain.class));
		setField(receiptChain, "store", store);
		setField(receiptChain, "appConfiguration", appConfiguration);
		setField(receiptChain, "cryptoProvider", provider);
		setField(receiptChain, "clock", fixedClock(nowMs));

		setField(repairTimer, "log", LoggerFactory.getLogger(TraceReceiptRepairTimer.class));
		setField(repairTimer, "store", store);
		setField(repairTimer, "appConfiguration", appConfiguration);
		setField(repairTimer, "receiptChain", receiptChain);

		setField(ingestionService, "log", LoggerFactory.getLogger(TraceIngestionService.class));
		setField(ingestionService, "verification", verification);
		setField(ingestionService, "correlation", correlation);
		setField(ingestionService, "receiptChain", receiptChain);
		setField(ingestionService, "store", store);
		setField(ingestionService, "traceKeys", traceKeys);
		setField(ingestionService, "cryptoProvider", provider);
		setField(executors, "log", LoggerFactory.getLogger(TraceIngestExecutors.class));
		setField(executors, "appConfiguration", appConfiguration);
		setField(ingestionService, "executors", executors);

		setField(retrievalService, "traceStore", store);
	}

	// -- shared state access -----------------------------------------------------------------------

	public TraceCryptoProvider cryptoProvider() {
		return cryptoProvider;
	}

	/** @return the in-memory store; fails when the harness was wired over another {@link TraceStore} */
	public InMemoryTraceStore store() {
		return (InMemoryTraceStore) store;
	}

	public TraceStore traceStore() {
		return store;
	}

	public TraceIngestionService ingestionService() {
		return ingestionService;
	}

	public TraceIngestExecutors executors() {
		return executors;
	}

	/**
	 * Stops the ingest pools after the work they already have is done, so post-commit correlation
	 * scheduled by earlier calls is visible in the store. The next batch starts new pools.
	 */
	public void drainExecutors() {
		executors.shutdown();
	}

	public TraceCorrelationService correlation() {
		return correlation;
	}

	/** Replaces the policy store release check used by planning (default: no policy store served). */
	public void setPolicyMismatchCheck(io.jans.lock.service.trace.correlation.PolicyMismatchCheck check) {
		setField(correlation, "policyMismatchCheck", check);
	}

	public TraceReceiptChain receiptChain() {
		return receiptChain;
	}

	/** Runs one repair pass directly, bypassing the CDI timer event. */
	public void repairPendingReceipts() {
		repairTimer.repairPendingReceipts();
	}

	public TraceConfiguration traceConfiguration() {
		return traceConfiguration;
	}

	/**
	 * Fixes "now" for {@link CommonAssertionValidator}'s {@code signed_at_in_future} check, the receipt
	 * chain's fence and claim time, and the default {@code received_at_ms} used by {@link #ctx(String, String, String...)}.
	 */
	public void setNow(long nowMs) {
		this.nowMs = nowMs;
		setField(commonValidator, "clock", fixedClock(nowMs));
		setField(receiptChain, "clock", fixedClock(nowMs));
	}

	public long now() {
		return nowMs;
	}

	/**
	 * The node id every {@link #ctx(String, String...)} of this harness carries (default
	 * {@link #DEFAULT_NODE_ID}). Several harnesses over one store with different node ids simulate
	 * several Lock nodes: each has its own receipt chain, so there is no shared in-process lock.
	 *
	 * @return this harness
	 */
	public TraceTestHarness setNodeId(String nodeId) {
		this.nodeId = nodeId;
		return this;
	}

	public String nodeId() {
		return nodeId;
	}

	// -- registries ---------------------------------------------------------------------------------

	/** Registers a key authorized for every event kind. */
	public KeyPair registerKey(String domainId, String producerId, String kid) {
		return registerKey(domainId, producerId, kid, 0L, null);
	}

	/** Registers a key authorized only for {@code authorizedEventKinds}. */
	public KeyPair registerKey(String domainId, String producerId, String kid, List<String> authorizedEventKinds) {
		KeyPair keyPair = TraceTestKeys.generateKeyPair();
		registerKey(domainId, producerId, kid, keyPair.getPublic(), authorizedEventKinds);
		return keyPair;
	}

	public void registerKey(String domainId, String producerId, String kid, PublicKey key, List<String> authorizedEventKinds) {
		keyRegistry.register(domainId, producerId, kid, TraceTestKeys.toJwk(key),
				authorizedEventKinds, 0L, null, DEFAULT_REGISTERED_BY, 0L);
	}

	/** Registers a caller-supplied key pair instead of generating one (e.g. to reuse it across domains). */
	public KeyPair registerKey(String domainId, String producerId, String kid, KeyPair keyPair) {
		keyRegistry.register(domainId, producerId, kid, TraceTestKeys.toJwk(keyPair.getPublic()),
				allEventKinds(), 0L, null, DEFAULT_REGISTERED_BY, 0L);
		return keyPair;
	}

	public KeyPair registerKey(String domainId, String producerId, String kid, long validFromMs, Long validUntilMs) {
		KeyPair keyPair = TraceTestKeys.generateKeyPair();
		keyRegistry.register(domainId, producerId, kid, TraceTestKeys.toJwk(keyPair.getPublic()),
				allEventKinds(), validFromMs, validUntilMs, DEFAULT_REGISTERED_BY, Math.max(validFromMs, 0L));
		return keyPair;
	}

	/** Revokes a registered key as of {@code revokedAtMs}. */
	public void revokeKey(String domainId, String producerId, String kid, long revokedAtMs) {
		keyRegistry.revoke(domainId, producerId, kid, revokedAtMs);
	}

	private static List<String> allEventKinds() {
		return new ArrayList<>(TraceConstants.EVENT_KINDS);
	}

	public void registerChain(String domainId, String producerId, String instanceId, String chainId) {
		registerChain(domainId, producerId, instanceId, chainId, nowMs);
	}

	public void registerChain(String domainId, String producerId, String instanceId, String chainId, long atMs) {
		chainRegistry.register(new ChainIdentity(domainId, producerId, instanceId, chainId), DEFAULT_REGISTERED_BY,
				atMs);
	}

	// -- request context ------------------------------------------------------------------------------

	/** @return a context received "now" ({@link #setNow(long)}), by {@link #DEFAULT_CLIENT_ID} */
	public TraceRequestContext ctx(String domainId, String... allowedProducerIds) {
		return ctx(domainId, DEFAULT_CLIENT_ID, allowedProducerIds);
	}

	/** @return a context received "now" ({@link #setNow(long)}) */
	public TraceRequestContext ctx(String domainId, String clientId, String... allowedProducerIds) {
		return ctx(domainId, clientId, nowMs, allowedProducerIds);
	}

	public TraceRequestContext ctx(String domainId, String clientId, long receivedAtMs, String... allowedProducerIds) {
		List<String> allowed = allowedProducerIds.length == 0 ? Collections.singletonList("*")
				: Arrays.asList(allowedProducerIds);
		return new TraceRequestContext(clientId, domainId, allowed, receivedAtMs, nodeId);
	}

	// -- ingestion / retrieval ------------------------------------------------------------------------

	/**
	 * Makes {@link #ingest(String, TraceRequestContext)} submit each record as a one-element batch
	 * through {@code TraceIngestionService.ingestBatch}, so the existing scenarios run over the batch path.
	 *
	 * @return this harness
	 */
	public TraceTestHarness useBatchPath() {
		this.ingestPath = IngestPath.BULK_OF_ONE;
		return this;
	}

	/**
	 * Makes {@link #ingest(String, TraceRequestContext)} submit each record through
	 * {@code TraceIngestionService.ingestAsBatch}, the path of a single submission with batch ingest
	 * enabled.
	 *
	 * @return this harness
	 */
	public TraceTestHarness useSingleAsBatchPath() {
		this.ingestPath = IngestPath.SINGLE_AS_BATCH;
		return this;
	}

	public AcceptanceResult ingest(String json, TraceRequestContext ctx) {
		if (ingestPath == IngestPath.SINGLE) {
			return ingestionService.ingest(body(json), ctx);
		}
		if (ingestPath == IngestPath.SINGLE_AS_BATCH) {
			return ingestionService.ingestAsBatch(body(json), ctx);
		}
		BatchOutcome outcome = ingestionService
				.ingestBatch(Collections.singletonList(new BatchElement(0, json.getBytes(StandardCharsets.UTF_8))), ctx)
				.get(0);
		if (!outcome.isAccepted()) {
			throw outcome.getError();
		}
		return outcome.getResult();
	}

	public StoredTraceRecord getRecord(String domainId, String recordId, String producerIdOrNull) {
		return retrievalService.findRecord(domainId, recordId, producerIdOrNull);
	}

	public TraceRetrievalService.ExecutionResult getExecution(String domainId, String traceExecutionId,
			String executionAuthorityOrNull, int start, int count) {
		return retrievalService.getExecution(domainId, traceExecutionId, executionAuthorityOrNull, start, count);
	}

	/**
	 * Turns a stored record into a tombstone the way evidence retention does, with a cutoff just after its
	 * {@code received_at}.
	 *
	 * @return the tombstone as the store returns it
	 */
	public StoredTraceRecord removeRecordContent(String domainId, String recordId, String producerId) {
		StoredTraceRecord record = getRecord(domainId, recordId, producerId);
		long cutoffMs = record.getReceipt().getReceivedAtMs() + 1;
		RetentionOutcome outcome = store.removeRecordContent(traceKeys.recordKey(record.getIdentity()), cutoffMs,
				cutoffMs);
		if (outcome != RetentionOutcome.REMOVED) {
			throw new IllegalStateException("Record content not removed: " + outcome);
		}
		return getRecord(domainId, recordId, producerId);
	}

	/** Diagnostic walk of the whole domain (design §9); see {@link TraceReceiptChain#verifyDomain}. */
	public ChainVerificationReport verifyDomain(String domainId) {
		return receiptChain.verifyDomain(domainId, 100_000);
	}

	private static InputStream body(String json) {
		return new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8));
	}

	private static Clock fixedClock(long epochMs) {
		return Clock.fixed(Instant.ofEpochMilli(epochMs), ZoneOffset.UTC);
	}

	private static void setField(Object target, String fieldName, Object value) {
		try {
			Field field = target.getClass().getDeclaredField(fieldName);
			field.setAccessible(true);
			field.set(target, value);
		} catch (ReflectiveOperationException ex) {
			throw new RuntimeException(ex);
		}
	}

}
