/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.trace.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.jans.lock.model.trace.entity.TraceChainEntry;
import io.jans.lock.model.trace.entity.TraceProducerKeyEntry;
import io.jans.lock.model.trace.entity.TracePolicyReleaseEntry;
import io.jans.lock.model.trace.entity.TraceReceiptEntry;
import io.jans.lock.model.trace.entity.TraceReceiptState;
import io.jans.lock.service.trace.TraceConstants;
import io.jans.lock.service.trace.error.DuplicateEntryException;
import io.jans.lock.service.trace.error.TraceStorageException;
import io.jans.lock.service.trace.model.ChainIdentity;
import io.jans.lock.service.trace.model.ChainPosition;
import io.jans.lock.service.trace.model.ExecutionIdentity;
import io.jans.lock.service.trace.model.IndexPosition;
import io.jans.lock.service.trace.model.IngestionFlags;
import io.jans.lock.service.trace.model.PolicyRecordQuery;
import io.jans.lock.service.trace.model.PolicyRef;
import io.jans.lock.service.trace.model.ReceiptHead;
import io.jans.lock.service.trace.model.ReceiptSettlement;
import io.jans.lock.service.trace.model.RecordIdentity;
import io.jans.lock.service.trace.model.RetentionCandidate;
import io.jans.lock.service.trace.model.RetentionOutcome;
import io.jans.lock.service.trace.model.StoredTraceRecord;
import io.jans.lock.service.trace.model.TokenRef;
import io.jans.lock.service.trace.testkit.TraceTestCrypto;
import io.jans.lock.service.trace.model.VerificationResult;

/**
 * Contract that every {@link TraceStore} implementation must satisfy (design §5, §8, §9, §10,
 * §13). {@code InMemoryTraceStore} and the ORM-backed store both run this
 * suite via {@link #createStore()}.
 *
 * <p>JUnit 5, not TestNG: Surefire in {@code lock-server} is pinned to the JUnit-Platform provider
 * and silently skips TestNG classes (confirmed against the pre-existing {@code AuditServiceTest}),
 * so every TRACE test is written in JUnit 5 instead.
 *
 * @author Yuriy Movchan
 */
public abstract class TraceStoreContractTest {

	protected static final String DOMAIN = "default";

	protected static final TraceKeys TRACE_KEYS = TraceTestCrypto.traceKeys();

	protected TraceStore store;

	protected abstract TraceStore createStore();

	@BeforeEach
	void setUpStore() {
		store = createStore();
	}

	// -- fixtures ---------------------------------------------------------------------------

	protected StoredTraceRecord newRecord(String producerId, String recordId, String execAuthority, String execId,
			String chainProducerId, String chainInstanceId, String chainId, long seq, long receiptSeq,
			List<TokenRef> tokenRefs) {
		RecordIdentity identity = new RecordIdentity(DOMAIN, producerId, recordId);
		ExecutionIdentity execution = execId == null ? null : new ExecutionIdentity(DOMAIN, execAuthority, execId);
		ChainIdentity chainIdentity = new ChainIdentity(DOMAIN, chainProducerId, chainInstanceId, chainId);
		ChainPosition chainPosition = new ChainPosition(chainIdentity, seq);
		VerificationResult verification = new VerificationResult(true, "kid-1", 1000L, "Ed25519");
		io.jans.lock.service.trace.model.ReceiptEntry receipt = new io.jans.lock.service.trace.model.ReceiptEntry(
				receiptSeq, 2000L + receiptSeq, TraceConstants.ZERO_HASH, "sha256:" + String.format("%064d", receiptSeq));
		IngestionFlags flags = new IngestionFlags(false, false, false, false);
		return new StoredTraceRecord(identity, "{\"trace\":{}}", "sha256:" + String.format("%064d", receiptSeq),
				verification, receipt, flags, execution, chainPosition, TraceConstants.ZERO_HASH,
				tokenRefs, TraceConstants.EVENT_KIND_CAPABILITY_INVOKED, 500L, "node-1", 3000L + receiptSeq, 0L);
	}

	protected StoredTraceRecord newRecord(String producerId, String recordId, String execAuthority, String execId,
			long seq, long receiptSeq) {
		return newRecord(producerId, recordId, execAuthority, execId, producerId, "instance-1", "chain-1", seq,
				receiptSeq, Collections.emptyList());
	}

	protected TraceReceiptEntry newReceiptRow(long seq, long receivedAtMs, String producerId, String recordId,
			TraceReceiptState state) {
		TraceReceiptEntry entity = new TraceReceiptEntry();
		entity.setDomainId(DOMAIN);
		entity.setReceiptSeq(seq);
		entity.setReceivedAt(new Date(receivedAtMs));
		entity.setReceivedAtMs(receivedAtMs);
		entity.setProducerId(producerId);
		entity.setRecordId(recordId);
		entity.setRecordKey(TRACE_KEYS.recordKey(new RecordIdentity(DOMAIN, producerId, recordId)));
		entity.setContentDigest("sha256:" + String.format("%064d", seq));
		entity.setPrevReceiptHash(TraceConstants.ZERO_HASH);
		entity.setReceiptHash("sha256:" + String.format("%064d", seq));
		entity.setReceiptStateEnum(state);
		entity.setNodeId("node-1");
		entity.setCreationDate(new Date(receivedAtMs));
		return entity;
	}

	protected TraceProducerKeyEntry newProducerKey(String producerId, String kid) {
		Map<String, String> jwk = new LinkedHashMap<>();
		jwk.put("kty", "OKP");
		jwk.put("crv", "Ed25519");
		jwk.put("x", "abc");
		TraceProducerKeyEntry entity = new TraceProducerKeyEntry();
		entity.setDomainId(DOMAIN);
		entity.setProducerId(producerId);
		entity.setKid(kid);
		entity.setPublicKeyJwk(jwk);
		entity.setAuthorizedEventKinds(Arrays.asList("AUTHORIZATION_DECISION", "RUNTIME_EFFECT"));
		entity.setValidFrom(new Date(100L));
		entity.setRegisteredBy("client-1");
		entity.setCreationDate(new Date(100L));
		return entity;
	}

	protected TraceChainEntry newChainRegistration(ChainIdentity chainIdentity, long registeredAtMs,
			String registeredBy) {
		TraceChainEntry entity = new TraceChainEntry();
		entity.setDomainId(chainIdentity.getDomainId());
		entity.setProducerId(chainIdentity.getProducerId());
		entity.setProducerInstanceId(chainIdentity.getProducerInstanceId());
		entity.setProducerChainId(chainIdentity.getProducerChainId());
		entity.setRegisteredBy(registeredBy);
		entity.setCreationDate(new Date(registeredAtMs));
		return entity;
	}

	// -- records: insert / duplicate / find --------------------------------------------------

	@Test
	void testInsertRecord_thenFindRecord_returnsEqualRecord() throws Exception {
		StoredTraceRecord stored = newRecord("producer-1", "record-1", "authority-1", "exec-1", 1L, 1L);

		store.insertRecord(stored);

		Optional<StoredTraceRecord> found = store.findRecord(stored.getIdentity());
		assertTrue(found.isPresent());
		assertEquals(stored.getIdentity(), found.get().getIdentity());
		assertEquals(stored.getContentDigest(), found.get().getContentDigest());
		assertEquals(stored.getAssertionRaw(), found.get().getAssertionRaw());
	}

	@Test
	void testInsertRecord_duplicateIdentity_throwsDuplicateEntryException() throws Exception {
		StoredTraceRecord stored = newRecord("producer-1", "record-1", "authority-1", "exec-1", 1L, 1L);
		store.insertRecord(stored);

		StoredTraceRecord conflicting = newRecord("producer-1", "record-1", "authority-1", "exec-1", 1L, 2L);

		assertThrows(DuplicateEntryException.class, () -> store.insertRecord(conflicting));
	}

	@Test
	void testFindRecord_unknownIdentity_empty() {
		Optional<StoredTraceRecord> found = store.findRecord(new RecordIdentity(DOMAIN, "nope", "nope"));

		assertFalse(found.isPresent());
	}

	@Test
	void testFindRecord_returnsDeepCopy_mutatingFlagsDoesNotAffectStore() throws Exception {
		StoredTraceRecord stored = newRecord("producer-1", "record-1", "authority-1", "exec-1", 1L, 1L);
		store.insertRecord(stored);

		StoredTraceRecord found = store.findRecord(stored.getIdentity()).get();
		found.getFlags().setCoverageGap(true);

		StoredTraceRecord foundAgain = store.findRecord(stored.getIdentity()).get();
		assertFalse(foundAgain.getFlags().isCoverageGap());
	}

	// -- records: flags update only changes flags --------------------------------------------

	@Test
	void testUpdateRecordFlags_onlyChangesFlags_preservesLateAndEverythingElse() throws Exception {
		StoredTraceRecord stored = newRecord("producer-1", "record-1", "authority-1", "exec-1", 1L, 1L);
		store.insertRecord(stored);

		IngestionFlags newFlags = new IngestionFlags(true, true, true, true);
		boolean updated = store.updateRecordFlags(stored.getIdentity(), newFlags, stored.getVersion());

		assertTrue(updated);
		StoredTraceRecord found = store.findRecord(stored.getIdentity()).get();
		assertTrue(found.getFlags().isCoverageGap());
		assertTrue(found.getFlags().isChainLinkFailure());
		assertTrue(found.getFlags().isEquivocation());
		// jansTraceLate is immutable after ingestion (design §10): the store must not adopt
		// the incoming value even though IngestionFlags carries one.
		assertFalse(found.getFlags().isLate());
		assertEquals(stored.getContentDigest(), found.getContentDigest());
		assertEquals(stored.getAssertionRaw(), found.getAssertionRaw());
	}

	@Test
	void testUpdateRecordFlags_unknownIdentity_returnsFalse() throws Exception {
		boolean updated = store.updateRecordFlags(new RecordIdentity(DOMAIN, "nope", "nope"),
				new IngestionFlags(true, true, true, true), 0L);

		assertFalse(updated);
	}

	// -- records: optimistic-concurrency version ----

	@Test
	void testUpdateRecordFlags_matchingVersion_succeedsAndIncrementsVersion() throws Exception {
		StoredTraceRecord stored = newRecord("producer-1", "record-1", "authority-1", "exec-1", 1L, 1L);
		store.insertRecord(stored);
		long initialVersion = store.findRecord(stored.getIdentity()).get().getVersion();

		boolean updated = store.updateRecordFlags(stored.getIdentity(), new IngestionFlags(true, false, false, false),
				initialVersion);

		assertTrue(updated);
		assertEquals(initialVersion + 1, store.findRecord(stored.getIdentity()).get().getVersion());
	}

	@Test
	void testUpdateRecordFlags_staleVersion_throwsVersionConflictReason() throws Exception {
		StoredTraceRecord stored = newRecord("producer-1", "record-1", "authority-1", "exec-1", 1L, 1L);
		store.insertRecord(stored);
		long initialVersion = store.findRecord(stored.getIdentity()).get().getVersion();
		// Advance the stored version once so the caller's expectation below is stale.
		store.updateRecordFlags(stored.getIdentity(), new IngestionFlags(true, false, false, false), initialVersion);

		RecordIdentity identity = stored.getIdentity();
		IngestionFlags staleFlags = new IngestionFlags(false, true, false, false);
		TraceStorageException ex = assertThrows(TraceStorageException.class,
				() -> store.updateRecordFlags(identity, staleFlags, initialVersion));

		assertEquals(TraceStore.VERSION_CONFLICT_REASON, ex.getReason());
		// The losing writer's flags must never have been applied.
		assertTrue(store.findRecord(stored.getIdentity()).get().getFlags().isCoverageGap());
		assertFalse(store.findRecord(stored.getIdentity()).get().getFlags().isChainLinkFailure());
	}

	// -- records: execution ordering -----------------------------------------------------------

	protected StoredTraceRecord newKindRecord(String recordId, String authority, String execId, long receiptSeq,
			String eventKind) {
		StoredTraceRecord row = newRecord("producer-1", recordId, authority, execId, 1L, receiptSeq);
		return new StoredTraceRecord(row.getIdentity(), row.getAssertionRaw(), row.getContentDigest(),
				row.getVerification(), row.getReceipt(), row.getFlags(), row.getExecution(), row.getChainPosition(),
				row.getPrevRecordHash(), row.getTokenRefs(), eventKind, row.getSignedAt(), row.getNodeId(),
				row.getCreatedAtMs(), row.getVersion());
	}

	@Test
	void testFindRecordsByExecutionAndKind_onlyMatchingExecutionAndKind_inReceiptOrder() throws Exception {
		String started = TraceConstants.EVENT_KIND_EXECUTION_STARTED;
		store.insertRecord(newKindRecord("started-3", "authority-1", "exec-1", 30L, started));
		store.insertRecord(newKindRecord("invoked-1", "authority-1", "exec-1", 10L,
				TraceConstants.EVENT_KIND_CAPABILITY_INVOKED));
		store.insertRecord(newKindRecord("started-1", "authority-1", "exec-1", 20L, started));
		store.insertRecord(newKindRecord("other-exec", "authority-1", "exec-2", 21L, started));
		store.insertRecord(newKindRecord("other-authority", "authority-2", "exec-1", 22L, started));
		ExecutionIdentity exec = new ExecutionIdentity(DOMAIN, "authority-1", "exec-1");

		assertEquals(Arrays.asList("started-1", "started-3"), recordIds(store.findRecordsByExecutionAndKind(exec, started, 10)));
		assertEquals(Arrays.asList("started-1"), recordIds(store.findRecordsByExecutionAndKind(exec, started, 1)));
		assertTrue(store.findRecordsByExecutionAndKind(exec, started, 0).isEmpty());
	}

	@Test
	void testFindRecordsByExecutionsAndKind_perExecutionLimitOrderAndMissing() throws Exception {
		String started = TraceConstants.EVENT_KIND_EXECUTION_STARTED;
		store.insertRecord(newKindRecord("a-3", "authority-1", "exec-a", 30L, started));
		store.insertRecord(newKindRecord("a-1", "authority-1", "exec-a", 10L, started));
		store.insertRecord(newKindRecord("a-2", "authority-1", "exec-a", 20L, started));
		store.insertRecord(newKindRecord("a-invoked", "authority-1", "exec-a", 5L,
				TraceConstants.EVENT_KIND_CAPABILITY_INVOKED));
		store.insertRecord(newKindRecord("b-1", "authority-1", "exec-b", 40L, started));
		store.insertRecord(newKindRecord("c-other-authority", "authority-2", "exec-c", 50L, started));
		ExecutionIdentity a = new ExecutionIdentity(DOMAIN, "authority-1", "exec-a");
		ExecutionIdentity b = new ExecutionIdentity(DOMAIN, "authority-1", "exec-b");
		ExecutionIdentity c = new ExecutionIdentity(DOMAIN, "authority-1", "exec-c");
		ExecutionIdentity otherDomain = new ExecutionIdentity("other-domain", "authority-1", "exec-a");

		Map<ExecutionIdentity, List<StoredTraceRecord>> found = store
				.findRecordsByExecutionsAndKind(Arrays.asList(a, b, c, a, otherDomain), started, 2);

		assertEquals(2, found.size());
		assertEquals(Arrays.asList("a-1", "a-2"), recordIds(found.get(a)));
		assertEquals(Arrays.asList("b-1"), recordIds(found.get(b)));
		assertTrue(store.findRecordsByExecutionsAndKind(Arrays.asList(a, b), started, 0).isEmpty());
		assertTrue(store.findRecordsByExecutionsAndKind(Collections.emptyList(), started, 2).isEmpty());
	}

	@Test
	void testFindRecordsByExecutionsAndKind_moreExecutionsThanOneChunk() throws Exception {
		String started = TraceConstants.EVENT_KIND_EXECUTION_STARTED;
		List<ExecutionIdentity> executions = new java.util.ArrayList<>();
		for (int i = 0; i < 130; i++) {
			store.insertRecord(newKindRecord("started-" + i, "authority-1", "exec-" + i, 100L + i, started));
			executions.add(new ExecutionIdentity(DOMAIN, "authority-1", "exec-" + i));
		}
		executions.add(new ExecutionIdentity(DOMAIN, "authority-1", "exec-missing"));

		Map<ExecutionIdentity, List<StoredTraceRecord>> found = store.findRecordsByExecutionsAndKind(executions,
				started, 2);

		assertEquals(130, found.size());
		for (int i = 0; i < 130; i++) {
			assertEquals(Arrays.asList("started-" + i), recordIds(found.get(executions.get(i))));
		}
	}

	@Test
	void testFindRecordsByExecutionAndKind_noMatch_empty() throws Exception {
		store.insertRecord(newKindRecord("invoked-1", "authority-1", "exec-1", 10L,
				TraceConstants.EVENT_KIND_CAPABILITY_INVOKED));

		assertTrue(store.findRecordsByExecutionAndKind(new ExecutionIdentity(DOMAIN, "authority-1", "exec-1"),
				TraceConstants.EVENT_KIND_EXECUTION_STARTED, 10).isEmpty());
		assertTrue(store.findRecordsByExecutionAndKind(new ExecutionIdentity(DOMAIN, "authority-1", "unknown"),
				TraceConstants.EVENT_KIND_CAPABILITY_INVOKED, 10).isEmpty());
	}

	@Test
	void testFindRecordsByExecutionAndKind_otherDomain_notReturned() throws Exception {
		store.insertRecord(newKindRecord("started-1", "authority-1", "exec-1", 10L,
				TraceConstants.EVENT_KIND_EXECUTION_STARTED));

		assertTrue(store.findRecordsByExecutionAndKind(new ExecutionIdentity("other-domain", "authority-1", "exec-1"),
				TraceConstants.EVENT_KIND_EXECUTION_STARTED, 10).isEmpty());
	}

	@Test
	void testFindRecordsByExecution_orderedByReceiptSequenceAscending() throws Exception {
		StoredTraceRecord third = newRecord("producer-1", "record-3", "authority-1", "exec-1", 1L, 30L);
		StoredTraceRecord first = newRecord("producer-1", "record-1", "authority-1", "exec-1", 1L, 10L);
		StoredTraceRecord second = newRecord("producer-1", "record-2", "authority-1", "exec-1", 1L, 20L);
		store.insertRecord(third);
		store.insertRecord(first);
		store.insertRecord(second);

		List<StoredTraceRecord> found = store.findRecordsByExecution(new ExecutionIdentity(DOMAIN, "authority-1", "exec-1"),
				0, 100);

		assertEquals(3, found.size());
		assertEquals("record-1", found.get(0).getIdentity().getRecordId());
		assertEquals("record-2", found.get(1).getIdentity().getRecordId());
		assertEquals("record-3", found.get(2).getIdentity().getRecordId());
	}

	@Test
	void testFindRecordsByExecution_paging() throws Exception {
		for (int i = 1; i <= 5; i++) {
			store.insertRecord(newRecord("producer-1", "record-" + i, "authority-1", "exec-1", 1L, i));
		}

		List<StoredTraceRecord> page = store.findRecordsByExecution(new ExecutionIdentity(DOMAIN, "authority-1", "exec-1"),
				2, 2);

		assertEquals(2, page.size());
		assertEquals("record-3", page.get(0).getIdentity().getRecordId());
		assertEquals("record-4", page.get(1).getIdentity().getRecordId());
	}

	// -- records: without execution pair ---------------------------------------------------------

	@Test
	void testRecordWithoutExecution_storedAndFoundByIdButNeverByExecution() throws Exception {
		store.insertRecord(newRecord("producer-1", "record-no-exec", null, null, 1L, 1L));
		store.insertRecord(newRecord("producer-1", "record-exec", "authority-1", "exec-1", 2L, 2L));

		StoredTraceRecord found = store.findRecord(new RecordIdentity(DOMAIN, "producer-1", "record-no-exec")).get();

		assertNull(found.getExecution());
		assertEquals(1, store.findRecordsByBareRecordId(DOMAIN, "record-no-exec").size());
		List<StoredTraceRecord> byExecution = store
				.findRecordsByExecution(new ExecutionIdentity(DOMAIN, "authority-1", "exec-1"), 0, 100);
		assertEquals(Arrays.asList("record-exec"), recordIds(byExecution));
		assertEquals(Arrays.asList("authority-1"), store.findExecutionAuthorities(DOMAIN, "exec-1"));
		assertTrue(store.findExecutionAuthorities(DOMAIN, "record-no-exec").isEmpty());
	}

	// -- records: policy store release search ----------------------------------------------------

	private static StoredTraceRecord withPolicy(StoredTraceRecord r, PolicyRef policy) {
		return new StoredTraceRecord(r.getIdentity(), r.getAssertionRaw(), r.getContentDigest(), r.getVerification(),
				r.getReceipt(), r.getFlags(), r.getExecution(), r.getChainPosition(), r.getPrevRecordHash(),
				r.getTokenRefs(), r.getEventKind(), r.getSignedAt(), r.getNodeId(), r.getCreatedAtMs(), r.getVersion(),
				policy);
	}

	private static List<String> recordIds(List<StoredTraceRecord> records) {
		return records.stream().map(r -> r.getIdentity().getRecordId()).collect(java.util.stream.Collectors.toList());
	}

	@Test
	void testFindRecordsByPolicy_combinesProducerEventAndPolicyBeforePaging() throws Exception {
		PolicyRef policy = new PolicyRef("store-1", "1.0.0", "sha256:" + "1".repeat(64));
		store.insertRecord(withPolicy(newRecord("app2", "record-1", "authority", "exec", 1, 1), policy));
		store.insertRecord(newRecord("app1", "record-2", "authority", "exec", 1, 2));
		store.insertRecord(withPolicy(newRecord("app1", "record-3", "authority", "exec", 2, 3), policy));

		PolicyRecordQuery producer = new PolicyRecordQuery(null, null, null, "app1", null, null, null);
		assertEquals(Arrays.asList("record-2", "record-3"),
				recordIds(store.findRecordsByPolicy(DOMAIN, producer, 0, 10)));
		PolicyRecordQuery combined = new PolicyRecordQuery("store-1", null, null, "app1",
				TraceConstants.EVENT_KIND_CAPABILITY_INVOKED, null, null);
		assertEquals(Arrays.asList("record-3"), recordIds(store.findRecordsByPolicy(DOMAIN, combined, 0, 1)));
		PolicyRecordQuery otherKind = new PolicyRecordQuery(null, null, null, "app1",
				TraceConstants.EVENT_KIND_AUTHORIZATION_DECISION, null, null);
		assertTrue(store.findRecordsByPolicy(DOMAIN, otherKind, 0, 10).isEmpty());
	}

	@Test
	void testFindRecordsByPolicy_filtersByReleaseAndReceivedRange() throws Exception {
		String hash1 = "sha256:" + "1".repeat(64);
		String hash2 = "sha256:" + "2".repeat(64);
		PolicyRef v1 = new PolicyRef("store-1", "1.0.0", hash1);
		store.insertRecord(withPolicy(newRecord("producer-1", "record-2", "authority-1", "exec-1", 1L, 20L), v1));
		store.insertRecord(withPolicy(newRecord("producer-1", "record-1", "authority-1", "exec-1", 1L, 10L), v1));
		store.insertRecord(withPolicy(newRecord("producer-1", "record-3", "authority-1", "exec-1", 1L, 30L),
				new PolicyRef("store-1", "2.0.0", hash2)));
		store.insertRecord(withPolicy(newRecord("producer-1", "record-4", "authority-1", "exec-1", 1L, 40L),
				new PolicyRef("store-2", "1.0.0", hash1)));
		store.insertRecord(newRecord("producer-1", "record-5", "authority-1", "exec-1", 1L, 50L));

		List<StoredTraceRecord> byRelease = store.findRecordsByPolicy(DOMAIN,
				new PolicyRecordQuery("store-1", "1.0.0", null, null, null), 0, 100);
		assertEquals(Arrays.asList("record-1", "record-2"), recordIds(byRelease));
		assertEquals(v1, byRelease.get(0).getPolicy());

		assertEquals(Arrays.asList("record-1", "record-2", "record-4"), recordIds(
				store.findRecordsByPolicy(DOMAIN, new PolicyRecordQuery(null, null, hash1, null, null), 0, 100)));
		assertEquals(Arrays.asList("record-2", "record-3"), recordIds(store.findRecordsByPolicy(DOMAIN,
				new PolicyRecordQuery("store-1", null, null, 2020L, 2030L), 0, 100)));
		assertEquals(Arrays.asList("record-2"), recordIds(
				store.findRecordsByPolicy(DOMAIN, new PolicyRecordQuery("store-1", null, null, null, null), 1, 1)));
		assertTrue(store.findRecordsByPolicy("other-domain", new PolicyRecordQuery("store-1", null, null, null, null),
				0, 100).isEmpty());
	}

	// -- records: bare-id ambiguity data --------------------------------------------------------

	@Test
	void testFindRecordsByBareRecordId_multipleProducers_returnsAll() throws Exception {
		store.insertRecord(newRecord("producer-1", "shared-record", "authority-1", "exec-1", 1L, 1L));
		store.insertRecord(newRecord("producer-2", "shared-record", "authority-1", "exec-2", 1L, 2L));

		List<StoredTraceRecord> found = store.findRecordsByBareRecordId(DOMAIN, "shared-record");

		assertEquals(2, found.size());
	}

	@Test
	void testFindExecutionAuthorities_multipleAuthorities_distinct() throws Exception {
		store.insertRecord(newRecord("producer-1", "record-1", "authority-1", "shared-exec", 1L, 1L));
		store.insertRecord(newRecord("producer-2", "record-2", "authority-2", "shared-exec", 1L, 2L));
		store.insertRecord(newRecord("producer-3", "record-3", "authority-1", "shared-exec", 1L, 3L));

		List<String> authorities = store.findExecutionAuthorities(DOMAIN, "shared-exec");

		assertEquals(2, authorities.size());
		assertTrue(authorities.contains("authority-1"));
		assertTrue(authorities.contains("authority-2"));
	}

	// -- records: chain position multi-row (equivocation) ---------------------------------------

	@Test
	void testFindRecordsByChainPosition_multipleRecords_isEquivocationNotError() throws Exception {
		ChainIdentity chainIdentity = new ChainIdentity(DOMAIN, "producer-1", "instance-1", "chain-1");
		ChainPosition position = new ChainPosition(chainIdentity, 1L);
		store.insertRecord(newRecord("producer-1", "record-a", "authority-1", "exec-a", "producer-1", "instance-1",
				"chain-1", 1L, 1L, Collections.emptyList()));
		store.insertRecord(newRecord("producer-1", "record-b", "authority-1", "exec-b", "producer-1", "instance-1",
				"chain-1", 1L, 2L, Collections.emptyList()));

		List<StoredTraceRecord> found = store.findRecordsByChainPosition(position);

		assertEquals(2, found.size());
	}

	// -- records: token lookups ------------------------------------------------------

	@Test
	void testFindRecordsByToken_jtiReference_matchesRegardlessOfTokenType() throws Exception {
		TokenRef stored = new TokenRef("issuer-1", "access_token", "jti-1", null);
		store.insertRecord(newRecord("producer-1", "record-1", "authority-1", "exec-1", "producer-1", "instance-1",
				"chain-1", 1L, 1L, Arrays.asList(stored)));

		TokenRef search = new TokenRef("issuer-1", "refresh_token", "jti-1", null);
		List<StoredTraceRecord> found = store.findRecordsByToken(DOMAIN, search);

		assertEquals(1, found.size());
	}

	@Test
	void testCountRecords_scopedByDomain() throws Exception {
		store.insertRecord(newRecord("producer-1", "record-1", "authority-1", "exec-1", 1L, 1L));
		store.insertRecord(newRecord("producer-2", "record-2", "authority-1", "exec-2", 1L, 2L));

		assertEquals(2, store.countRecords(DOMAIN));
		assertEquals(0, store.countRecords("other-domain"));
	}

	// -- records: index-key lookups ----------------------------------------------------------------

	private StoredTraceRecord indexed(String recordId, long receiptSeq, long signedAt, List<TokenRef> tokens,
			String... indexKeys) {
		StoredTraceRecord base = newRecord("producer-1", recordId, "authority-1", "exec-" + recordId, "producer-1",
				"instance-1", "chain-" + recordId, 1L, receiptSeq, tokens);
		return new StoredTraceRecord(base.getIdentity(), base.getAssertionRaw(), base.getContentDigest(),
				base.getVerification(), base.getReceipt(), base.getFlags(), base.getExecution(),
				base.getChainPosition(), base.getPrevRecordHash(), base.getTokenRefs(), base.getEventKind(),
				signedAt, base.getNodeId(), base.getCreatedAtMs(), 0L, null, Arrays.asList(indexKeys));
	}

	private List<String> ids(List<StoredTraceRecord> records) {
		return records.stream().map(r -> r.getIdentity().getRecordId()).collect(Collectors.toList());
	}

	@Test
	void testFindRecordsByIndexKey_returnsOnlyRecordsWithKey() throws Exception {
		String key = TRACE_KEYS.sessionKey(DOMAIN, "issuer-1", "session-1");
		String other = TRACE_KEYS.sessionKey(DOMAIN, "issuer-1", "session-2");
		store.insertRecord(indexed("record-1", 1L, 100L, Collections.emptyList(), key));
		store.insertRecord(indexed("record-2", 2L, 100L, Collections.emptyList(), other));
		store.insertRecord(indexed("record-3", 3L, 100L, Collections.emptyList()));

		assertEquals(Arrays.asList("record-1"), ids(store.findRecordsByIndexKey(DOMAIN, key, 0L, 1000L, null, 10)));
	}

	@Test
	void testFindRecordsByIndexKey_scopedByDomain() throws Exception {
		String key = TRACE_KEYS.sessionKey(DOMAIN, "issuer-1", "session-1");
		store.insertRecord(indexed("record-1", 1L, 100L, Collections.emptyList(), key));

		assertTrue(store.findRecordsByIndexKey("other-domain", key, 0L, 1000L, null, 10).isEmpty());
	}

	@Test
	void testFindRecordsByIndexKey_periodIsInclusiveFromExclusiveTo() throws Exception {
		String key = TRACE_KEYS.resourceKey(DOMAIN, "Report", "r-1");
		store.insertRecord(indexed("record-1", 1L, 99L, Collections.emptyList(), key));
		store.insertRecord(indexed("record-2", 2L, 100L, Collections.emptyList(), key));
		store.insertRecord(indexed("record-3", 3L, 199L, Collections.emptyList(), key));
		store.insertRecord(indexed("record-4", 4L, 200L, Collections.emptyList(), key));

		assertEquals(Arrays.asList("record-2", "record-3"),
				ids(store.findRecordsByIndexKey(DOMAIN, key, 100L, 200L, null, 10)));
	}

	@Test
	void testFindRecordsByIndexKey_orderedBySignedAtThenRecordKey() throws Exception {
		String key = TRACE_KEYS.initiatorKey(DOMAIN, "issuer-1", "sub-1");
		List<StoredTraceRecord> tied = Arrays.asList(
				indexed("record-a", 1L, 150L, Collections.emptyList(), key),
				indexed("record-b", 2L, 150L, Collections.emptyList(), key),
				indexed("record-c", 3L, 150L, Collections.emptyList(), key));
		store.insertRecord(indexed("record-early", 4L, 120L, Collections.emptyList(), key));
		store.insertRecord(indexed("record-late", 5L, 180L, Collections.emptyList(), key));
		for (StoredTraceRecord record : tied) {
			store.insertRecord(record);
		}

		List<String> expectedTied = tied.stream().map(r -> r.getIdentity())
				.sorted((a, b) -> TRACE_KEYS.recordKey(a).compareTo(TRACE_KEYS.recordKey(b)))
				.map(RecordIdentity::getRecordId).collect(Collectors.toList());
		List<String> expected = new java.util.ArrayList<>();
		expected.add("record-early");
		expected.addAll(expectedTied);
		expected.add("record-late");

		assertEquals(expected, ids(store.findRecordsByIndexKey(DOMAIN, key, 0L, 1000L, null, 10)));
	}

	@Test
	void testFindRecordsByIndexKey_limitCutsAfterOrdering() throws Exception {
		String key = TRACE_KEYS.initiatorKey(DOMAIN, "issuer-1", "sub-1");
		for (int i = 1; i <= 4; i++) {
			store.insertRecord(indexed("record-" + i, i, 100L, Collections.emptyList(), key));
		}
		store.insertRecord(indexed("record-0", 9L, 50L, Collections.emptyList(), key));

		List<String> all = ids(store.findRecordsByIndexKey(DOMAIN, key, 0L, 1000L, null, 10));
		List<String> limited = ids(store.findRecordsByIndexKey(DOMAIN, key, 0L, 1000L, null, 3));

		assertEquals(5, all.size());
		assertEquals(all.subList(0, 3), limited);
		assertEquals("record-0", limited.get(0));
		assertTrue(store.findRecordsByIndexKey(DOMAIN, key, 0L, 1000L, null, 0).isEmpty());
	}

	@Test
	void testFindRecordsByIndexKey_noMatch_returnsEmptyList() {
		assertTrue(store.findRecordsByIndexKey(DOMAIN, TRACE_KEYS.sessionKey(DOMAIN, "i", "s"), 0L, 1000L, null, 10)
				.isEmpty());
	}

	@Test
	void testFindRecordsByToken_indexKeysDoNotMatchUnrelatedToken() throws Exception {
		TokenRef real = new TokenRef("issuer-1", "access_token", "jti-1", null);
		store.insertRecord(indexed("record-1", 1L, 100L, Arrays.asList(real),
				TRACE_KEYS.sessionKey(DOMAIN, "issuer-1", "jti-1")));

		assertTrue(store.findRecordsByToken(DOMAIN, new TokenRef("issuer-1", "access_token", "jti-2", null))
				.isEmpty());
		assertEquals(1, store.findRecordsByToken(DOMAIN, real).size());
	}

	private IndexPosition positionOf(StoredTraceRecord record) {
		return new IndexPosition(record.getSignedAt(), TRACE_KEYS.recordKey(record.getIdentity()));
	}

	private List<String> expectedOrder(List<StoredTraceRecord> records) {
		return records.stream().sorted((a, b) -> {
			int bySignedAt = Long.compare(a.getSignedAt(), b.getSignedAt());
			return bySignedAt != 0 ? bySignedAt
					: TRACE_KEYS.recordKey(a.getIdentity()).compareTo(TRACE_KEYS.recordKey(b.getIdentity()));
		}).map(r -> r.getIdentity().getRecordId()).collect(Collectors.toList());
	}

	private List<List<String>> pages(String key, long from, long to, int pageSize) {
		List<List<String>> pages = new java.util.ArrayList<>();
		IndexPosition after = null;
		for (int guard = 0; guard < 100; guard++) {
			List<StoredTraceRecord> page = store.findRecordsByIndexKey(DOMAIN, key, from, to, after, pageSize);
			if (page.isEmpty()) {
				return pages;
			}
			assertTrue(page.size() <= pageSize);
			pages.add(ids(page));
			after = positionOf(page.get(page.size() - 1));
		}
		throw new AssertionError("paging does not end");
	}

	@Test
	void testFindRecordsByIndexKey_firstPageThenContinuationWithAfter() throws Exception {
		String key = TRACE_KEYS.sessionKey(DOMAIN, "issuer-1", "session-1");
		for (int i = 1; i <= 5; i++) {
			store.insertRecord(indexed("record-" + i, i, 100L + i, Collections.emptyList(), key));
		}

		List<StoredTraceRecord> first = store.findRecordsByIndexKey(DOMAIN, key, 0L, 1000L, null, 2);
		List<StoredTraceRecord> second = store.findRecordsByIndexKey(DOMAIN, key, 0L, 1000L,
				positionOf(first.get(1)), 2);
		List<StoredTraceRecord> third = store.findRecordsByIndexKey(DOMAIN, key, 0L, 1000L,
				positionOf(second.get(1)), 2);

		assertEquals(Arrays.asList("record-1", "record-2"), ids(first));
		assertEquals(Arrays.asList("record-3", "record-4"), ids(second));
		assertEquals(Arrays.asList("record-5"), ids(third));
		assertTrue(store.findRecordsByIndexKey(DOMAIN, key, 0L, 1000L, positionOf(third.get(0)), 2).isEmpty());
	}

	@Test
	void testFindRecordsByIndexKey_tiesOnSignedAtSplitAcrossPages_eachReturnedOnce() throws Exception {
		String key = TRACE_KEYS.initiatorKey(DOMAIN, "issuer-1", "sub-1");
		List<StoredTraceRecord> all = new java.util.ArrayList<>();
		for (int i = 1; i <= 5; i++) {
			StoredTraceRecord record = indexed("record-" + i, i, 150L, Collections.emptyList(), key);
			all.add(record);
			store.insertRecord(record);
		}

		List<List<String>> pages = pages(key, 0L, 1000L, 2);

		assertEquals(3, pages.size());
		assertEquals(expectedOrder(all), pages.stream().flatMap(List::stream).collect(Collectors.toList()));
		assertEquals(5, pages.stream().flatMap(List::stream).distinct().count());
	}

	@Test
	void testFindRecordsByIndexKey_tiesMixedWithOtherSeconds_orderedAcrossPages() throws Exception {
		String key = TRACE_KEYS.resourceKey(DOMAIN, "Report", "r-1");
		List<StoredTraceRecord> all = new java.util.ArrayList<>();
		long[] signedAt = { 100L, 100L, 100L, 101L, 102L, 102L, 102L, 102L, 103L };
		for (int i = 0; i < signedAt.length; i++) {
			StoredTraceRecord record = indexed("record-" + i, i + 1, signedAt[i], Collections.emptyList(), key);
			all.add(record);
			store.insertRecord(record);
		}

		for (int pageSize = 1; pageSize <= 10; pageSize++) {
			List<String> flat = pages(key, 0L, 1000L, pageSize).stream().flatMap(List::stream)
					.collect(Collectors.toList());
			assertEquals(expectedOrder(all), flat, "page size " + pageSize);
		}
	}

	@Test
	void testFindRecordsByIndexKey_afterRespectsFromAndTo() throws Exception {
		String key = TRACE_KEYS.resourceKey(DOMAIN, "Report", "r-1");
		store.insertRecord(indexed("record-1", 1L, 100L, Collections.emptyList(), key));
		StoredTraceRecord inside = indexed("record-2", 2L, 150L, Collections.emptyList(), key);
		store.insertRecord(inside);
		store.insertRecord(indexed("record-3", 3L, 200L, Collections.emptyList(), key));

		assertEquals(Arrays.asList("record-1", "record-2"),
				ids(store.findRecordsByIndexKey(DOMAIN, key, 100L, 200L, new IndexPosition(50L, "0".repeat(64)), 10)));
		assertTrue(store.findRecordsByIndexKey(DOMAIN, key, 100L, 200L, positionOf(inside), 10).isEmpty());
		assertTrue(store.findRecordsByIndexKey(DOMAIN, key, 100L, 150L, positionOf(inside), 10).isEmpty());
		assertTrue(store.findRecordsByIndexKey(DOMAIN, key, 100L, 200L, new IndexPosition(500L, "0".repeat(64)), 10)
				.isEmpty());
	}

	@Test
	void testFindRecordsByIndexKey_pagingScopedByDomainAndKey() throws Exception {
		String key = TRACE_KEYS.sessionKey(DOMAIN, "issuer-1", "session-1");
		String other = TRACE_KEYS.sessionKey(DOMAIN, "issuer-1", "session-2");
		for (int i = 1; i <= 3; i++) {
			store.insertRecord(indexed("record-" + i, i, 100L, Collections.emptyList(), key));
			store.insertRecord(indexed("other-" + i, 10 + i, 100L, Collections.emptyList(), other));
		}

		List<List<String>> pages = pages(key, 0L, 1000L, 2);

		assertEquals(3, pages.stream().mapToInt(List::size).sum());
		assertTrue(pages.stream().flatMap(List::stream).allMatch(id -> id.startsWith("record-")));
		assertTrue(store.findRecordsByIndexKey("other-domain", key, 0L, 1000L,
				new IndexPosition(0L, "0".repeat(64)), 10).isEmpty());
	}

	@Test
	void testFindRecordsByIndexKey_recordInsertedBeforeCursor_doesNotDisturbLaterPages() throws Exception {
		String key = TRACE_KEYS.initiatorKey(DOMAIN, "issuer-1", "sub-1");
		for (int i = 1; i <= 4; i++) {
			store.insertRecord(indexed("record-" + i, i, 150L, Collections.emptyList(), key));
		}
		List<StoredTraceRecord> first = store.findRecordsByIndexKey(DOMAIN, key, 0L, 1000L, null, 2);
		IndexPosition cursor = positionOf(first.get(1));

		store.insertRecord(indexed("record-early", 9L, 100L, Collections.emptyList(), key));
		List<StoredTraceRecord> second = store.findRecordsByIndexKey(DOMAIN, key, 0L, 1000L, cursor, 2);

		List<String> expectedRest = expectedOrder(store.findRecordsByIndexKey(DOMAIN, key, 0L, 1000L, null, 10)
				.stream().filter(r -> r.getSignedAt() == 150L).collect(Collectors.toList())).subList(2, 4);
		assertEquals(expectedRest, ids(second));
		assertFalse(ids(second).contains("record-early"));
	}

	@Test
	void testFindRecordsByIndexKey_recordInsertedAfterCursor_appearsOnLaterPage() throws Exception {
		String key = TRACE_KEYS.initiatorKey(DOMAIN, "issuer-1", "sub-1");
		for (int i = 1; i <= 2; i++) {
			store.insertRecord(indexed("record-" + i, i, 150L, Collections.emptyList(), key));
		}
		List<StoredTraceRecord> first = store.findRecordsByIndexKey(DOMAIN, key, 0L, 1000L, null, 2);
		IndexPosition cursor = positionOf(first.get(1));

		store.insertRecord(indexed("record-late", 9L, 200L, Collections.emptyList(), key));

		assertEquals(Arrays.asList("record-late"), ids(store.findRecordsByIndexKey(DOMAIN, key, 0L, 1000L, cursor, 2)));
	}

	@Test
	void testFindRecordsByToken_notAffectedByIndexKeys() throws Exception {
		TokenRef token = new TokenRef("issuer-1", "access_token", "jti-1", null);
		String tokenKey = TRACE_KEYS.tokenKey(DOMAIN, token);
		store.insertRecord(indexed("record-1", 1L, 100L, Arrays.asList(token)));
		store.insertRecord(indexed("record-2", 2L, 100L, Collections.emptyList(), tokenKey));

		assertEquals(Arrays.asList("record-1"), ids(store.findRecordsByToken(DOMAIN, token)));
		assertEquals(Arrays.asList("record-2"), ids(store.findRecordsByIndexKey(DOMAIN, tokenKey, 0L, 1000L, null, 10)));
	}

	@Test
	void testFindRecordsByIndexKey_indexKeysReadBackOnRecord() throws Exception {
		String key = TRACE_KEYS.sessionKey(DOMAIN, "issuer-1", "session-1");
		store.insertRecord(indexed("record-1", 1L, 100L, Collections.emptyList(), key));

		assertEquals(Arrays.asList(key),
				store.findRecordsByIndexKey(DOMAIN, key, 0L, 1000L, null, 10).get(0).getIndexKeys());
	}

	// -- records: evidence retention (T3.7) ---------------------------------------------------------

	private static final PolicyRef RETENTION_POLICY = new PolicyRef("store-ret", "1.0.0", "sha256:" + "9".repeat(64));

	/**
	 * A record with every kind of content evidence retention removes: a token, an index key and a policy.
	 * Its {@code received_at} is {@code 2000 + receiptSeq}.
	 */
	private StoredTraceRecord withContent(String domain, String recordId, long receiptSeq) {
		TokenRef token = new TokenRef("issuer-1", "access_token", "jti-" + recordId, null);
		StoredTraceRecord base = newRecord("producer-1", recordId, "authority-1", "exec-" + recordId, "producer-1",
				"instance-1", "chain-" + recordId, 1L, receiptSeq, Collections.singletonList(token));
		ChainIdentity chain = base.getChainPosition().getChainIdentity();
		return new StoredTraceRecord(new RecordIdentity(domain, "producer-1", recordId), base.getAssertionRaw(),
				base.getContentDigest(), base.getVerification(), base.getReceipt(), new IngestionFlags(true, false, false, true),
				new ExecutionIdentity(domain, "authority-1", "exec-" + recordId),
				new ChainPosition(new ChainIdentity(domain, chain.getProducerId(), chain.getProducerInstanceId(),
						chain.getProducerChainId()), 1L),
				base.getPrevRecordHash(), base.getTokenRefs(), TraceConstants.EVENT_KIND_EXECUTION_STARTED,
				base.getSignedAt(), base.getNodeId(), base.getCreatedAtMs(), 0L, RETENTION_POLICY,
				Collections.singletonList(TRACE_KEYS.sessionKey(domain, "issuer-1", "session-" + recordId)));
	}

	private static String key(StoredTraceRecord record) {
		return TRACE_KEYS.recordKey(record.getIdentity());
	}

	@Test
	void testFindRecordsForRetention_dueRowsAcrossDomainsOldestFirstAtMostLimit() throws Exception {
		StoredTraceRecord r1 = withContent(DOMAIN, "record-1", 3L);
		StoredTraceRecord r2 = withContent("other-domain", "record-2", 1L);
		StoredTraceRecord r3 = withContent(DOMAIN, "record-3", 2L);
		StoredTraceRecord notDue = withContent(DOMAIN, "record-4", 10L);
		for (StoredTraceRecord r : Arrays.asList(r1, r2, r3, notDue)) {
			store.insertRecord(r);
		}

		List<RetentionCandidate> due = store.findRecordsForRetention(2010L, null, 10);

		assertEquals(Arrays.asList(new RetentionCandidate(key(r2), "other-domain", 2001L),
				new RetentionCandidate(key(r3), DOMAIN, 2002L), new RetentionCandidate(key(r1), DOMAIN, 2003L)), due);
		assertEquals(Arrays.asList(key(r2), key(r3)), store.findRecordsForRetention(2010L, null, 2).stream()
				.map(RetentionCandidate::getRecordKey).collect(Collectors.toList()));
		assertEquals(4, store.findRecordsForRetention(2011L, null, 10).size());
		assertTrue(store.findRecordsForRetention(2001L, null, 10).isEmpty());
		assertTrue(store.findRecordsForRetention(2010L, null, 0).isEmpty());
		assertEquals(Arrays.asList(key(r3), key(r1)), store.findRecordsForRetention(2010L, due.get(0), 10).stream()
				.map(RetentionCandidate::getRecordKey).collect(Collectors.toList()));
		assertEquals(Collections.singletonList(key(r1)), store.findRecordsForRetention(2010L, due.get(1), 10).stream()
				.map(RetentionCandidate::getRecordKey).collect(Collectors.toList()));
		assertTrue(store.findRecordsForRetention(2010L, due.get(2), 10).isEmpty());
		assertTrue(store.findRecordsForRetention(2002L, due.get(1), 10).isEmpty());
	}

	@Test
	void testFindRecordsForRetention_pagesThroughOneMillisecondByRecordKey() throws Exception {
		List<StoredTraceRecord> sameMs = new ArrayList<>();
		for (int i = 0; i < 5; i++) {
			sameMs.add(withContent("domain-tie-" + i, "record-tie-" + i, 5L));
		}
		StoredTraceRecord later = withContent(DOMAIN, "record-later", 6L);
		StoredTraceRecord earlier = withContent(DOMAIN, "record-earlier", 4L);
		for (StoredTraceRecord r : sameMs) {
			store.insertRecord(r);
		}
		store.insertRecord(later);
		store.insertRecord(earlier);
		List<String> tieKeys = sameMs.stream().map(r -> key(r)).sorted().collect(Collectors.toList());
		List<String> expected = new ArrayList<>();
		expected.add(key(earlier));
		expected.addAll(tieKeys);
		expected.add(key(later));

		for (int pageSize = 1; pageSize <= 4; pageSize++) {
			List<String> paged = new ArrayList<>();
			RetentionCandidate after = null;
			while (true) {
				List<RetentionCandidate> page = store.findRecordsForRetention(9999L, after, pageSize);
				assertTrue(page.size() <= pageSize);
				if (page.isEmpty()) {
					break;
				}
				page.forEach(c -> paged.add(c.getRecordKey()));
				after = page.get(page.size() - 1);
			}
			assertEquals(expected, paged, "page size " + pageSize);
		}
	}

	@Test
	void testFindRecordsForRetention_neverReturnsTombstones() throws Exception {
		StoredTraceRecord r1 = withContent(DOMAIN, "record-1", 1L);
		StoredTraceRecord r2 = withContent(DOMAIN, "record-2", 2L);
		store.insertRecord(r1);
		store.insertRecord(r2);

		assertEquals(RetentionOutcome.REMOVED, store.removeRecordContent(key(r1), 2003L, 5000L));

		assertEquals(Collections.singletonList(key(r2)), store.findRecordsForRetention(9999L, null, 10).stream()
				.map(RetentionCandidate::getRecordKey).collect(Collectors.toList()));
	}

	@Test
	void testRemoveRecordContent_isConditional() throws Exception {
		StoredTraceRecord r1 = withContent(DOMAIN, "record-1", 1L);
		store.insertRecord(r1);

		assertEquals(RetentionOutcome.NOT_DUE, store.removeRecordContent(key(r1), 2001L, 5000L));
		assertFalse(store.findRecord(r1.getIdentity()).get().isRemoved());
		assertEquals(RetentionOutcome.REMOVED, store.removeRecordContent(key(r1), 2002L, 5000L));
		assertEquals(RetentionOutcome.ALREADY_REMOVED, store.removeRecordContent(key(r1), 2002L, 6000L));
		assertEquals(Long.valueOf(5000L), store.findRecord(r1.getIdentity()).get().getRemovedAtMs());
		assertEquals(RetentionOutcome.NOT_FOUND, store.removeRecordContent(
				TRACE_KEYS.recordKey(new RecordIdentity(DOMAIN, "producer-1", "unknown")), 9999L, 5000L));
	}

	@Test
	void testRemoveRecordContent_clearsContentAndKeepsEverythingElse() throws Exception {
		StoredTraceRecord live = withContent(DOMAIN, "record-1", 1L);
		store.insertRecord(live);
		StoredTraceRecord before = store.findRecord(live.getIdentity()).get();

		store.removeRecordContent(key(live), 2002L, 5000L);

		StoredTraceRecord tombstone = store.findRecord(live.getIdentity()).get();
		assertTrue(tombstone.isRemoved());
		assertEquals(Long.valueOf(5000L), tombstone.getRemovedAtMs());
		assertNull(tombstone.getAssertionRaw());
		assertTrue(tombstone.getTokenRefs().isEmpty());
		assertTrue(tombstone.getIndexKeys().isEmpty());
		assertNull(tombstone.getPolicy());
		assertEquals(before.getIdentity(), tombstone.getIdentity());
		assertEquals(before.getExecution(), tombstone.getExecution());
		assertEquals(before.getChainPosition(), tombstone.getChainPosition());
		assertEquals(before.getPrevRecordHash(), tombstone.getPrevRecordHash());
		assertEquals(before.getContentDigest(), tombstone.getContentDigest());
		assertEquals(before.getReceipt(), tombstone.getReceipt());
		assertEquals(before.getEventKind(), tombstone.getEventKind());
		assertEquals(before.getSignedAt(), tombstone.getSignedAt());
		assertEquals(before.getNodeId(), tombstone.getNodeId());
		assertEquals(before.getVerification().getKeyId(), tombstone.getVerification().getKeyId());
		assertTrue(tombstone.getFlags().isCoverageGap());
		assertTrue(tombstone.getFlags().isLate());
		assertEquals(before.getVersion() + 1, tombstone.getVersion());
	}

	@Test
	void testTombstone_visibleToIdentityExecutionChainReceiptAndCountLookups() throws Exception {
		StoredTraceRecord live = withContent(DOMAIN, "record-1", 1L);
		store.insertRecord(live);
		store.removeRecordContent(key(live), 2002L, 5000L);
		RecordIdentity id = live.getIdentity();

		assertTrue(store.findRecord(id).get().isRemoved());
		assertTrue(store.findRecords(Collections.singletonList(id)).get(id).isRemoved());
		assertEquals(1, store.findRecordsByBareRecordId(DOMAIN, "record-1").size());
		assertEquals(1, store.findRecordsByExecution(live.getExecution(), 0, 10).size());
		assertEquals(1, store.findRecordsByExecutionAndKind(live.getExecution(),
				TraceConstants.EVENT_KIND_EXECUTION_STARTED, 2).size());
		assertEquals(1, store.findRecordsByExecutionsAndKind(Collections.singletonList(live.getExecution()),
				TraceConstants.EVENT_KIND_EXECUTION_STARTED, 2).get(live.getExecution()).size());
		assertEquals(Collections.singletonList("authority-1"), store.findExecutionAuthorities(DOMAIN, "exec-record-1"));
		assertEquals(1, store.findRecordsByChainPosition(live.getChainPosition()).size());
		assertEquals(1, store.findRecordsByChainPositions(Collections.singletonList(live.getChainPosition()))
				.get(live.getChainPosition()).size());
		assertEquals(1, store.findRecordsByReceiptRange(DOMAIN, 0L, 10L, 10).size());
		assertEquals(1, store.countRecords(DOMAIN));
	}

	@Test
	void testTombstone_notVisibleToIndexPolicyAndTokenLookups() throws Exception {
		StoredTraceRecord live = withContent(DOMAIN, "record-1", 1L);
		store.insertRecord(live);
		String indexKey = live.getIndexKeys().get(0);
		TokenRef token = live.getTokenRefs().get(0);
		assertEquals(1, store.findRecordsByIndexKey(DOMAIN, indexKey, 0L, 1000L, null, 10).size());
		assertEquals(1, store.findRecordsByPolicy(DOMAIN,
				new PolicyRecordQuery(RETENTION_POLICY.getPolicyStoreId(), null, null, null, null), 0, 10).size());
		assertEquals(1, store.findRecordsByToken(DOMAIN, token).size());

		store.removeRecordContent(key(live), 2002L, 5000L);

		assertTrue(store.findRecordsByIndexKey(DOMAIN, indexKey, 0L, 1000L, null, 10).isEmpty());
		assertTrue(store.findRecordsByPolicy(DOMAIN,
				new PolicyRecordQuery(RETENTION_POLICY.getPolicyStoreId(), null, null, null, null), 0, 10).isEmpty());
		assertTrue(store.findRecordsByPolicy(DOMAIN,
				new PolicyRecordQuery(null, null, RETENTION_POLICY.getBundleHash(), null, null), 0, 10).isEmpty());
		PolicyRecordQuery producer = new PolicyRecordQuery(null, null, null,
				live.getIdentity().getProducerId(), null, null, null);
		assertTrue(store.findRecordsByPolicy(DOMAIN, producer, 0, 10).isEmpty());
		assertTrue(store.findRecordsByToken(DOMAIN, token).isEmpty());
	}

	@Test
	void testUpdateRecordFlags_onTombstone_succeedsAndKeepsTheTombstone() throws Exception {
		StoredTraceRecord live = withContent(DOMAIN, "record-1", 1L);
		store.insertRecord(live);
		store.removeRecordContent(key(live), 2002L, 5000L);
		StoredTraceRecord tombstone = store.findRecord(live.getIdentity()).get();

		assertTrue(store.updateRecordFlags(live.getIdentity(), new IngestionFlags(true, true, true, false),
				tombstone.getVersion()));

		StoredTraceRecord updated = store.findRecord(live.getIdentity()).get();
		assertTrue(updated.isRemoved());
		assertTrue(updated.getFlags().isChainLinkFailure());
		assertTrue(updated.getFlags().isEquivocation());
		assertTrue(updated.getFlags().isLate());
		assertNull(updated.getAssertionRaw());
	}

	// -- receipts: insert / duplicate ------------------------------------------------------------

	@Test
	void testInsertReceipt_duplicateSequence_throwsDuplicateEntryException() throws Exception {
		store.insertReceipt(newReceiptRow(1L, 1000L, "producer-1", "record-1", TraceReceiptState.PENDING));

		TraceReceiptEntry conflicting = newReceiptRow(1L, 2000L, "producer-2", "record-2", TraceReceiptState.PENDING);
		assertThrows(DuplicateEntryException.class, () -> store.insertReceipt(conflicting));
	}

	@Test
	void testSettleReceipt_thenFindReceipt_reflectsNewState() throws Exception {
		store.insertReceipt(newReceiptRow(1L, 1000L, "producer-1", "record-1", TraceReceiptState.PENDING));

		ReceiptSettlement settled = store.settleReceipt(DOMAIN, 1L, TraceReceiptState.COMMITTED);

		assertEquals(ReceiptSettlement.SETTLED, settled);
		Optional<TraceReceiptEntry> found = store.findReceipt(DOMAIN, 1L);
		assertTrue(found.isPresent());
		assertEquals(TraceReceiptState.COMMITTED, found.get().getReceiptStateEnum());
	}

	@Test
	void testFindReceipts_returnsExistingSequencesOfTheDomainOnly() throws Exception {
		store.insertReceipt(newReceiptRow(1L, 1000L, "producer-1", "record-1", TraceReceiptState.COMMITTED));
		store.insertReceipt(newReceiptRow(2L, 2000L, "producer-1", "record-2", TraceReceiptState.PENDING));
		store.insertReceipt(newReceiptRow(3L, 3000L, "producer-1", "record-3", TraceReceiptState.COMMITTED));

		List<TraceReceiptEntry> found = store.findReceipts(DOMAIN, List.of(1L, 3L, 99L, 1L));

		assertEquals(Set.of(1L, 3L), found.stream().map(TraceReceiptEntry::getReceiptSeq).collect(Collectors.toSet()));
		assertTrue(store.findReceipts("other-domain", List.of(1L)).isEmpty());
	}

	private static TracePolicyReleaseEntry policyRelease(String hash, long servedAtMs) {
		TracePolicyReleaseEntry entry = new TracePolicyReleaseEntry();
		entry.setPolicyStoreId("store-1");
		entry.setBundleHash(hash);
		entry.setPolicyStoreVersion("1.0.0");
		entry.setFirstServedAtMs(servedAtMs);
		entry.setLastServedAtMs(servedAtMs);
		return entry;
	}

	@Test
	void testPolicyRelease_insertFindUpdate() throws Exception {
		String hash = "sha256:" + "a".repeat(64);
		store.insertPolicyRelease(policyRelease(hash, 1000L));

		assertTrue(store.recordPolicyReleaseServed("store-1", hash, "1.0.1", 5000L));
		TracePolicyReleaseEntry found = store.findPolicyRelease("store-1", hash).orElseThrow();

		assertEquals(1000L, found.getFirstServedAtMs());
		assertEquals(5000L, found.getLastServedAtMs());
		assertEquals("1.0.1", found.getPolicyStoreVersion());
		assertFalse(store.findPolicyRelease("store-1", "sha256:" + "b".repeat(64)).isPresent());
		assertFalse(store.recordPolicyReleaseServed("store-2", hash, "1.0.0", 5000L));
	}

	@Test
	void testPolicyRelease_servedTimesOnlyWiden() throws Exception {
		String hash = "sha256:" + "d".repeat(64);
		store.insertPolicyRelease(policyRelease(hash, 5000L));

		assertTrue(store.recordPolicyReleaseServed("store-1", hash, "0.9.0", 3000L));
		assertTrue(store.recordPolicyReleaseServed("store-1", hash, "1.0.0", 4000L));
		TracePolicyReleaseEntry found = store.findPolicyRelease("store-1", hash).orElseThrow();

		assertEquals(3000L, found.getFirstServedAtMs());
		assertEquals(5000L, found.getLastServedAtMs());
		assertEquals("1.0.0", found.getPolicyStoreVersion());
	}

	@Test
	void testPolicyRelease_findOldAndRemove() throws Exception {
		String oldHash = "sha256:" + "1".repeat(64);
		String recentHash = "sha256:" + "2".repeat(64);
		store.insertPolicyRelease(policyRelease(oldHash, 1000L));
		store.insertPolicyRelease(policyRelease(recentHash, 9000L));

		List<TracePolicyReleaseEntry> old = store.findPolicyReleasesLastServedBefore(5000L, 10);

		assertEquals(List.of(oldHash), old.stream().map(TracePolicyReleaseEntry::getBundleHash).collect(Collectors.toList()));
		assertTrue(store.removePolicyReleaseLastServedBefore("store-1", oldHash, 5000L));
		assertFalse(store.findPolicyRelease("store-1", oldHash).isPresent());
		assertFalse(store.removePolicyReleaseLastServedBefore("store-1", oldHash, 5000L));
		assertFalse(store.removePolicyReleaseLastServedBefore("store-1", recentHash, 5000L));
		assertTrue(store.findPolicyRelease("store-1", recentHash).isPresent());
		assertTrue(store.findPolicyReleasesLastServedBefore(5000L, 0).isEmpty());
	}

	@Test
	void testPolicyRelease_secondInsertIsDuplicate() throws Exception {
		String hash = "sha256:" + "c".repeat(64);
		store.insertPolicyRelease(policyRelease(hash, 1000L));
		TracePolicyReleaseEntry again = policyRelease(hash, 2000L);

		assertThrows(DuplicateEntryException.class, () -> store.insertPolicyRelease(again));
		assertEquals(1000L, store.findPolicyRelease("store-1", hash).orElseThrow().getLastServedAtMs());
	}

	@Test
	void testSettleReceipt_unknownSequence_notFound() throws Exception {
		assertEquals(ReceiptSettlement.NOT_FOUND, store.settleReceipt(DOMAIN, 999L, TraceReceiptState.VOID));
	}

	@Test
	void testSettleReceipt_pendingTarget_rejected() throws Exception {
		store.insertReceipt(newReceiptRow(1L, 1000L, "producer-1", "record-1", TraceReceiptState.PENDING));

		assertThrows(IllegalArgumentException.class, () -> store.settleReceipt(DOMAIN, 1L, TraceReceiptState.PENDING));
		assertEquals(TraceReceiptState.PENDING, store.findReceipt(DOMAIN, 1L).get().getReceiptStateEnum());
	}

	@Test
	void testSettleReceipt_sameTerminalStateTwice_alreadySettled() throws Exception {
		store.insertReceipt(newReceiptRow(1L, 1000L, "producer-1", "record-1", TraceReceiptState.PENDING));

		assertEquals(ReceiptSettlement.SETTLED, store.settleReceipt(DOMAIN, 1L, TraceReceiptState.VOID));
		assertEquals(ReceiptSettlement.ALREADY_SETTLED, store.settleReceipt(DOMAIN, 1L, TraceReceiptState.VOID));
		assertEquals(TraceReceiptState.VOID, store.findReceipt(DOMAIN, 1L).get().getReceiptStateEnum());
	}

	@Test
	void testSettleReceipt_otherTerminalState_conflictAndUnchanged() throws Exception {
		store.insertReceipt(newReceiptRow(1L, 1000L, "producer-1", "record-1", TraceReceiptState.PENDING));
		store.insertReceipt(newReceiptRow(2L, 2000L, "producer-1", "record-2", TraceReceiptState.PENDING));

		assertEquals(ReceiptSettlement.SETTLED, store.settleReceipt(DOMAIN, 1L, TraceReceiptState.COMMITTED));
		assertEquals(ReceiptSettlement.CONFLICT, store.settleReceipt(DOMAIN, 1L, TraceReceiptState.VOID));
		assertEquals(TraceReceiptState.COMMITTED, store.findReceipt(DOMAIN, 1L).get().getReceiptStateEnum());

		assertEquals(ReceiptSettlement.SETTLED, store.settleReceipt(DOMAIN, 2L, TraceReceiptState.VOID));
		assertEquals(ReceiptSettlement.CONFLICT, store.settleReceipt(DOMAIN, 2L, TraceReceiptState.COMMITTED));
		assertEquals(TraceReceiptState.VOID, store.findReceipt(DOMAIN, 2L).get().getReceiptStateEnum());
	}

	// -- receipts: head across states --------------------------------------------------------------

	@Test
	void testFindReceiptHead_consideredAcrossAllStates() throws Exception {
		store.insertReceipt(newReceiptRow(1L, 1000L, "producer-1", "record-1", TraceReceiptState.COMMITTED));
		store.insertReceipt(newReceiptRow(2L, 2000L, "producer-1", "record-2", TraceReceiptState.VOID));
		store.insertReceipt(newReceiptRow(3L, 3000L, "producer-1", "record-3", TraceReceiptState.PENDING));

		Optional<ReceiptHead> head = store.findReceiptHead(DOMAIN);

		assertTrue(head.isPresent());
		assertEquals(3L, head.get().getReceiptSequence());
	}

	@Test
	void testFindReceiptHead_emptyDomain_empty() {
		assertFalse(store.findReceiptHead("empty-domain").isPresent());
	}

	// -- records: receipt range -----------------------------------------------------------------

	private void insertRangeRecords(long... receiptSequences) throws Exception {
		for (long seq : receiptSequences) {
			store.insertRecord(newRecord("producer-1", "record-" + seq, "authority-1", "exec-1", seq, seq));
		}
	}

	private static List<Long> receiptSequences(List<StoredTraceRecord> records) {
		return records.stream().map(r -> r.getReceipt().getReceiptSequence()).collect(Collectors.toList());
	}

	@Test
	void testFindRecordsByReceiptRange_ascendingByReceiptSequence() throws Exception {
		insertRangeRecords(5L, 2L, 4L, 1L, 3L);

		assertEquals(Arrays.asList(1L, 2L, 3L, 4L, 5L),
				receiptSequences(store.findRecordsByReceiptRange(DOMAIN, 0L, 100L, 100)));
	}

	@Test
	void testFindRecordsByReceiptRange_afterExcludedUpToIncluded() throws Exception {
		insertRangeRecords(1L, 2L, 3L, 4L, 5L);

		assertEquals(Arrays.asList(3L, 4L), receiptSequences(store.findRecordsByReceiptRange(DOMAIN, 2L, 4L, 100)));
		assertEquals(Arrays.asList(5L), receiptSequences(store.findRecordsByReceiptRange(DOMAIN, 4L, 5L, 100)));
		assertEquals(Arrays.asList(1L), receiptSequences(store.findRecordsByReceiptRange(DOMAIN, 0L, 1L, 100)));
	}

	@Test
	void testFindRecordsByReceiptRange_limitKeepsLowestSequences() throws Exception {
		insertRangeRecords(1L, 2L, 3L, 4L, 5L);

		assertEquals(Arrays.asList(2L, 3L), receiptSequences(store.findRecordsByReceiptRange(DOMAIN, 1L, 5L, 2)));
	}

	@Test
	void testFindRecordsByReceiptRange_emptyRangeAndNonPositiveLimit_empty() throws Exception {
		insertRangeRecords(1L, 2L, 3L);

		assertTrue(store.findRecordsByReceiptRange(DOMAIN, 3L, 3L, 10).isEmpty());
		assertTrue(store.findRecordsByReceiptRange(DOMAIN, 5L, 3L, 10).isEmpty());
		assertTrue(store.findRecordsByReceiptRange(DOMAIN, 3L, 100L, 10).isEmpty());
		assertTrue(store.findRecordsByReceiptRange(DOMAIN, 0L, 3L, 0).isEmpty());
		assertTrue(store.findRecordsByReceiptRange(DOMAIN, 0L, 3L, -1).isEmpty());
	}

	@Test
	void testFindRecordsByReceiptRange_sequenceWithoutRecord_skipped() throws Exception {
		insertRangeRecords(1L, 3L, 4L);
		store.insertReceipt(newReceiptRow(2L, 2000L, "producer-1", "record-void", TraceReceiptState.VOID));

		assertEquals(Arrays.asList(1L, 3L, 4L), receiptSequences(store.findRecordsByReceiptRange(DOMAIN, 0L, 4L, 100)));
		assertEquals(Arrays.asList(3L), receiptSequences(store.findRecordsByReceiptRange(DOMAIN, 1L, 3L, 100)));
	}

	@Test
	void testFindRecordsByReceiptRange_otherDomain_neverReturned() throws Exception {
		insertRangeRecords(1L, 2L, 3L);
		StoredTraceRecord base = newRecord("producer-1", "record-foreign", "authority-1", "exec-1", 2L, 2L);
		ChainIdentity chain = base.getChainPosition().getChainIdentity();
		store.insertRecord(new StoredTraceRecord(new RecordIdentity("other-domain", "producer-1", "record-foreign"),
				base.getAssertionRaw(), base.getContentDigest(), base.getVerification(), base.getReceipt(),
				base.getFlags(), null,
				new ChainPosition(new ChainIdentity("other-domain", chain.getProducerId(), chain.getProducerInstanceId(),
						chain.getProducerChainId()), base.getChainPosition().getSequenceNumber()),
				base.getPrevRecordHash(), base.getTokenRefs(), base.getEventKind(), base.getSignedAt(),
				base.getNodeId(), base.getCreatedAtMs(), base.getVersion()));

		assertEquals(Arrays.asList(1L, 2L, 3L), receiptSequences(store.findRecordsByReceiptRange(DOMAIN, 0L, 100L, 100)));
		assertEquals(Arrays.asList("record-foreign"),
				recordIds(store.findRecordsByReceiptRange("other-domain", 0L, 100L, 100)));
		assertTrue(store.findRecordsByReceiptRange("empty-domain", 0L, 100L, 100).isEmpty());
	}

	// -- receipts: lowest pending ---------------------------------------------------------------

	@Test
	void testFindLowestPendingReceiptSequence_ignoresCommittedAndVoid() throws Exception {
		store.insertReceipt(newReceiptRow(1L, 1000L, "producer-1", "record-1", TraceReceiptState.COMMITTED));
		store.insertReceipt(newReceiptRow(2L, 2000L, "producer-1", "record-2", TraceReceiptState.VOID));
		store.insertReceipt(newReceiptRow(3L, 3000L, "producer-1", "record-3", TraceReceiptState.PENDING));
		store.insertReceipt(newReceiptRow(4L, 4000L, "producer-1", "record-4", TraceReceiptState.PENDING));

		assertEquals(OptionalLong.of(3L), store.findLowestPendingReceiptSequence(DOMAIN, 100L));
	}

	@Test
	void testFindLowestPendingReceiptSequence_boundInclusiveAndHigherIgnored() throws Exception {
		store.insertReceipt(newReceiptRow(1L, 1000L, "producer-1", "record-1", TraceReceiptState.COMMITTED));
		store.insertReceipt(newReceiptRow(5L, 5000L, "producer-1", "record-5", TraceReceiptState.PENDING));

		assertEquals(OptionalLong.of(5L), store.findLowestPendingReceiptSequence(DOMAIN, 5L));
		assertFalse(store.findLowestPendingReceiptSequence(DOMAIN, 4L).isPresent());
	}

	@Test
	void testFindLowestPendingReceiptSequence_settledReceiptNoLongerPending() throws Exception {
		store.insertReceipt(newReceiptRow(1L, 1000L, "producer-1", "record-1", TraceReceiptState.PENDING));
		store.insertReceipt(newReceiptRow(2L, 2000L, "producer-1", "record-2", TraceReceiptState.PENDING));

		assertEquals(OptionalLong.of(1L), store.findLowestPendingReceiptSequence(DOMAIN, 10L));
		store.settleReceipt(DOMAIN, 1L, TraceReceiptState.COMMITTED);
		assertEquals(OptionalLong.of(2L), store.findLowestPendingReceiptSequence(DOMAIN, 10L));
	}

	@Test
	void testFindLowestPendingReceiptSequence_otherDomainIgnored() throws Exception {
		TraceReceiptEntry foreign = newReceiptRow(1L, 1000L, "producer-1", "record-1", TraceReceiptState.PENDING);
		foreign.setDomainId("other-domain");
		store.insertReceipt(foreign);

		assertFalse(store.findLowestPendingReceiptSequence(DOMAIN, 100L).isPresent());
		assertEquals(OptionalLong.of(1L), store.findLowestPendingReceiptSequence("other-domain", 100L));
	}

	@Test
	void testFindLowestPendingReceiptSequence_nonePending_empty() throws Exception {
		assertFalse(store.findLowestPendingReceiptSequence(DOMAIN, 100L).isPresent());
		store.insertReceipt(newReceiptRow(1L, 1000L, "producer-1", "record-1", TraceReceiptState.COMMITTED));

		assertFalse(store.findLowestPendingReceiptSequence(DOMAIN, 100L).isPresent());
	}

	// -- receipts: pending cutoff ---------------------------------------------------------------

	@Test
	void testFindPendingReceiptsOlderThan_onlyPendingBeforeCutoff() throws Exception {
		store.insertReceipt(newReceiptRow(1L, 1000L, "producer-1", "record-1", TraceReceiptState.PENDING));
		store.insertReceipt(newReceiptRow(2L, 5000L, "producer-1", "record-2", TraceReceiptState.PENDING));
		store.insertReceipt(newReceiptRow(3L, 1000L, "producer-1", "record-3", TraceReceiptState.COMMITTED));

		List<TraceReceiptEntry> pending = store.findPendingReceiptsOlderThan(2000L, 100);

		assertEquals(1, pending.size());
		assertEquals(1L, pending.get(0).getReceiptSeq());
	}

	@Test
	void testFindPendingReceiptsOlderThan_receivedExactlyAtCutoff_excluded() throws Exception {
		store.insertReceipt(newReceiptRow(1L, 1999L, "producer-1", "record-1", TraceReceiptState.PENDING));
		store.insertReceipt(newReceiptRow(2L, 2000L, "producer-1", "record-2", TraceReceiptState.PENDING));

		List<TraceReceiptEntry> pending = store.findPendingReceiptsOlderThan(2000L, 100);

		assertEquals(1, pending.size());
		assertEquals(1L, pending.get(0).getReceiptSeq());
	}

	@Test
	void testFindPendingReceiptsOlderThan_respectsLimit() throws Exception {
		for (long seq = 1; seq <= 5; seq++) {
			store.insertReceipt(newReceiptRow(seq, 1000L, "producer-1", "record-" + seq, TraceReceiptState.PENDING));
		}

		List<TraceReceiptEntry> pending = store.findPendingReceiptsOlderThan(5000L, 2);

		assertEquals(2, pending.size());
	}

	@Test
	void testFindPendingReceiptsOlderThan_oldestFirstBeforeLimit() throws Exception {
		store.insertReceipt(newReceiptRow(1L, 3000L, "producer-1", "record-1", TraceReceiptState.PENDING));
		store.insertReceipt(newReceiptRow(2L, 1000L, "producer-1", "record-2", TraceReceiptState.PENDING));
		store.insertReceipt(newReceiptRow(3L, 4000L, "producer-1", "record-3", TraceReceiptState.PENDING));
		store.insertReceipt(newReceiptRow(4L, 2000L, "producer-1", "record-4", TraceReceiptState.PENDING));

		List<TraceReceiptEntry> pending = store.findPendingReceiptsOlderThan(5000L, 2);

		assertEquals(2, pending.size());
		assertEquals(2L, pending.get(0).getReceiptSeq());
		assertEquals(4L, pending.get(1).getReceiptSeq());
	}

	// -- registries: chains CRUD ------------------------------------------------------------------

	@Test
	void testInsertChain_thenFindChain_found() throws Exception {
		ChainIdentity chainIdentity = new ChainIdentity(DOMAIN, "producer-1", "instance-1", "chain-1");
		store.insertChain(newChainRegistration(chainIdentity, 1000L, "client-1"));

		Optional<TraceChainEntry> found = store.findChain(chainIdentity);

		assertTrue(found.isPresent());
		assertEquals("client-1", found.get().getRegisteredBy());
	}

	@Test
	void testInsertChain_duplicate_throwsDuplicateEntryException() throws Exception {
		ChainIdentity chainIdentity = new ChainIdentity(DOMAIN, "producer-1", "instance-1", "chain-1");
		store.insertChain(newChainRegistration(chainIdentity, 1000L, "client-1"));

		TraceChainEntry conflicting = newChainRegistration(chainIdentity, 2000L, "client-2");
		assertThrows(DuplicateEntryException.class, () -> store.insertChain(conflicting));
	}

	@Test
	void testFindChains_filtersByProducerWhenGiven() throws Exception {
		store.insertChain(newChainRegistration(new ChainIdentity(DOMAIN, "producer-1", "instance-1", "chain-1"), 1000L,
				"client-1"));
		store.insertChain(newChainRegistration(new ChainIdentity(DOMAIN, "producer-2", "instance-1", "chain-2"), 1000L,
				"client-1"));

		assertEquals(2, store.findChains(DOMAIN, null).size());
		assertEquals(1, store.findChains(DOMAIN, "producer-1").size());
	}

	// -- registries: producer keys CRUD and revoke -------------------------------------------------

	@Test
	void testInsertProducerKey_thenFindProducerKey_found() throws Exception {
		store.insertProducerKey(newProducerKey("producer-1", "kid-1"));

		Optional<TraceProducerKeyEntry> found = store.findProducerKey(DOMAIN, "producer-1", "kid-1");

		assertTrue(found.isPresent());
		assertEquals("kid-1", found.get().getKid());
		assertEquals(Arrays.asList("AUTHORIZATION_DECISION", "RUNTIME_EFFECT"), found.get().getAuthorizedEventKinds());
		assertNull(found.get().getRevokedAtMs());
	}

	@Test
	void testInsertProducerKey_duplicate_throwsDuplicateEntryException() throws Exception {
		store.insertProducerKey(newProducerKey("producer-1", "kid-1"));

		assertThrows(DuplicateEntryException.class, () -> store.insertProducerKey(newProducerKey("producer-1", "kid-1")));
	}

	@Test
	void testRevokeProducerKey_setsRevokedAt_idempotent() throws Exception {
		store.insertProducerKey(newProducerKey("producer-1", "kid-1"));

		boolean first = store.revokeProducerKey(DOMAIN, "producer-1", "kid-1", 5000L);
		boolean second = store.revokeProducerKey(DOMAIN, "producer-1", "kid-1", 9000L);

		assertTrue(first);
		assertTrue(second);
		Optional<TraceProducerKeyEntry> found = store.findProducerKey(DOMAIN, "producer-1", "kid-1");
		assertTrue(found.isPresent());
		assertEquals(Long.valueOf(5000L), found.get().getRevokedAtMs());
	}

	@Test
	void testRevokeProducerKey_unknownKey_returnsFalse() throws Exception {
		boolean revoked = store.revokeProducerKey(DOMAIN, "nope", "nope", 1000L);

		assertFalse(revoked);
	}

	@Test
	void testFindProducerKeys_filtersByProducerWhenGiven() throws Exception {
		store.insertProducerKey(newProducerKey("producer-1", "kid-1"));
		store.insertProducerKey(newProducerKey("producer-1", "kid-2"));
		store.insertProducerKey(newProducerKey("producer-2", "kid-1"));

		assertEquals(3, store.findProducerKeys(DOMAIN, null).size());
		assertEquals(2, store.findProducerKeys(DOMAIN, "producer-1").size());
	}

	// -- ingest batch: atomic receipts + records ----------------------------------------------

	/** A store whose {@code isAtomicIngestSupported()} is {@code false}. */
	protected abstract TraceStore createNonAtomicStore();

	/** The COMMITTED receipt row the batch path stores for {@code record}, matching its embedded receipt. */
	protected TraceReceiptEntry batchReceiptFor(StoredTraceRecord record) {
		io.jans.lock.service.trace.model.ReceiptEntry receipt = record.getReceipt();
		TraceReceiptEntry row = newReceiptRow(receipt.getReceiptSequence(), receipt.getReceivedAtMs(),
				record.getIdentity().getProducerId(), record.getIdentity().getRecordId(), TraceReceiptState.COMMITTED);
		row.setDomainId(record.getIdentity().getDomainId());
		row.setPrevReceiptHash(receipt.getPrevReceiptHash());
		row.setReceiptHash(receipt.getReceiptHash());
		row.setContentDigest(record.getContentDigest());
		return row;
	}

	/** The record's embedded receipt fields equal the receipt row stored in the same batch. */
	protected static void assertReceiptMatchesRecord(TraceReceiptEntry row, StoredTraceRecord record) {
		io.jans.lock.service.trace.model.ReceiptEntry receipt = record.getReceipt();
		assertEquals(record.getIdentity().getDomainId(), row.getDomainId());
		assertEquals(receipt.getReceiptSequence(), row.getReceiptSeq().longValue());
		assertEquals(receipt.getReceivedAtMs(), row.getReceivedAtMs().longValue());
		assertEquals(receipt.getPrevReceiptHash(), row.getPrevReceiptHash());
		assertEquals(receipt.getReceiptHash(), row.getReceiptHash());
		assertEquals(record.getIdentity().getProducerId(), row.getProducerId());
		assertEquals(record.getIdentity().getRecordId(), row.getRecordId());
		assertEquals(TRACE_KEYS.recordKey(record.getIdentity()), row.getRecordKey());
		assertEquals(record.getContentDigest(), row.getContentDigest());
	}

	private List<StoredTraceRecord> batchRecords(int firstReceiptSeq, int count) {
		List<StoredTraceRecord> records = new java.util.ArrayList<>(count);
		for (int i = 0; i < count; i++) {
			long seq = firstReceiptSeq + i;
			records.add(newRecord("producer-1", "record-" + seq, "authority-1", "exec-1", seq, seq));
		}
		return records;
	}

	private List<TraceReceiptEntry> batchReceipts(List<StoredTraceRecord> records) {
		return records.stream().map(this::batchReceiptFor).collect(Collectors.toList());
	}

	private void assertNothingStored(List<StoredTraceRecord> records) {
		for (StoredTraceRecord record : records) {
			assertFalse(store.findRecord(record.getIdentity()).isPresent(), "record " + record.getIdentity());
			assertFalse(store.findReceipt(DOMAIN, record.getReceipt().getReceiptSequence()).isPresent(),
					"receipt " + record.getReceipt().getReceiptSequence());
		}
	}

	@Test
	void testIsAtomicIngestSupported_true() {
		assertTrue(store.isAtomicIngestSupported());
	}

	@Test
	void testInsertIngestBatch_storesAllReceiptsAndRecords() throws Exception {
		List<StoredTraceRecord> records = batchRecords(1, 3);
		List<TraceReceiptEntry> receipts = batchReceipts(records);

		store.insertIngestBatch(receipts, records);

		for (StoredTraceRecord record : records) {
			StoredTraceRecord found = store.findRecord(record.getIdentity()).get();
			assertEquals(record.getContentDigest(), found.getContentDigest());
			assertEquals(record.getChainPosition(), found.getChainPosition());
			TraceReceiptEntry row = store.findReceipt(DOMAIN, record.getReceipt().getReceiptSequence()).get();
			assertEquals(TraceReceiptState.COMMITTED, row.getReceiptStateEnum());
			assertEquals("node-1", row.getNodeId());
			assertReceiptMatchesRecord(row, found);
		}
		assertEquals(3L, store.findReceiptHead(DOMAIN).get().getReceiptSequence());
		assertEquals(3L, store.countRecords(DOMAIN));
	}

	@Test
	void testInsertIngestBatch_keepsCallerReceiptState() throws Exception {
		List<StoredTraceRecord> records = batchRecords(1, 1);
		List<TraceReceiptEntry> receipts = batchReceipts(records);
		receipts.get(0).setReceiptStateEnum(TraceReceiptState.PENDING);

		store.insertIngestBatch(receipts, records);

		assertEquals(TraceReceiptState.PENDING, store.findReceipt(DOMAIN, 1L).get().getReceiptStateEnum());
	}

	@Test
	void testInsertIngestBatch_emptyBatch_noOp() throws Exception {
		store.insertIngestBatch(Collections.emptyList(), Collections.emptyList());

		assertFalse(store.findReceiptHead(DOMAIN).isPresent());
	}

	@Test
	void testInsertIngestBatch_existingReceiptPosition_throwsAndStoresNothing() throws Exception {
		store.insertReceipt(newReceiptRow(2L, 1000L, "producer-9", "record-other", TraceReceiptState.PENDING));
		List<StoredTraceRecord> records = batchRecords(1, 3);

		assertThrows(DuplicateEntryException.class, () -> store.insertIngestBatch(batchReceipts(records), records));

		for (StoredTraceRecord record : records) {
			assertFalse(store.findRecord(record.getIdentity()).isPresent());
		}
		assertFalse(store.findReceipt(DOMAIN, 1L).isPresent());
		assertFalse(store.findReceipt(DOMAIN, 3L).isPresent());
		assertEquals("record-other", store.findReceipt(DOMAIN, 2L).get().getRecordId());
	}

	@Test
	void testInsertIngestBatch_existingRecordIdentity_throwsAndStoresNoReceipts() throws Exception {
		List<StoredTraceRecord> records = batchRecords(1, 3);
		StoredTraceRecord existing = newRecord("producer-1", "record-3", "authority-1", "exec-1", 3L, 99L);
		store.insertRecord(existing);

		assertThrows(DuplicateEntryException.class, () -> store.insertIngestBatch(batchReceipts(records), records));

		for (long seq = 1; seq <= 3; seq++) {
			assertFalse(store.findReceipt(DOMAIN, seq).isPresent(), "receipt " + seq);
		}
		assertFalse(store.findRecord(records.get(0).getIdentity()).isPresent());
		assertFalse(store.findRecord(records.get(1).getIdentity()).isPresent());
		assertEquals(99L, store.findRecord(existing.getIdentity()).get().getReceipt().getReceiptSequence());
	}

	@Test
	void testInsertIngestBatch_samePositionTwiceInBatch_throwsAndStoresNothing() throws Exception {
		List<StoredTraceRecord> records = batchRecords(1, 2);
		List<TraceReceiptEntry> receipts = batchReceipts(records);
		receipts.add(batchReceiptFor(records.get(0)));

		assertThrows(DuplicateEntryException.class, () -> store.insertIngestBatch(receipts, records));

		assertNothingStored(records);
	}

	@Test
	void testInsertIngestBatch_sameIdentityTwiceInBatch_throwsAndStoresNothing() throws Exception {
		List<StoredTraceRecord> records = batchRecords(1, 2);
		List<TraceReceiptEntry> receipts = batchReceipts(records);
		List<StoredTraceRecord> withRepeat = new java.util.ArrayList<>(records);
		withRepeat.add(records.get(1));

		assertThrows(DuplicateEntryException.class, () -> store.insertIngestBatch(receipts, withRepeat));

		assertNothingStored(records);
	}

	@Test
	void testInsertIngestBatch_nonAtomicStore_throwsUnsupportedOperation() {
		TraceStore nonAtomic = createNonAtomicStore();
		List<StoredTraceRecord> records = batchRecords(1, 1);

		assertFalse(nonAtomic.isAtomicIngestSupported());
		assertThrows(UnsupportedOperationException.class,
				() -> nonAtomic.insertIngestBatch(batchReceipts(records), records));
		assertFalse(nonAtomic.findRecord(records.get(0).getIdentity()).isPresent());
	}

	// -- multi-get: records by identity -----------------------------------------------------------

	@Test
	void testFindRecords_foundAndMissingMix() throws Exception {
		List<StoredTraceRecord> records = batchRecords(1, 2);
		store.insertIngestBatch(batchReceipts(records), records);
		RecordIdentity missing = new RecordIdentity(DOMAIN, "producer-1", "missing");

		Map<RecordIdentity, StoredTraceRecord> found = store.findRecords(
				Arrays.asList(records.get(1).getIdentity(), missing, records.get(0).getIdentity()));

		assertEquals(Arrays.asList(records.get(1).getIdentity(), records.get(0).getIdentity()),
				new java.util.ArrayList<>(found.keySet()));
		assertEquals(records.get(0).getContentDigest(), found.get(records.get(0).getIdentity()).getContentDigest());
		assertFalse(found.containsKey(missing));
	}

	@Test
	void testFindRecords_emptyInput_emptyMap() {
		assertTrue(store.findRecords(Collections.emptyList()).isEmpty());
	}

	@Test
	void testFindRecords_moreIdentitiesThanOneChunk() throws Exception {
		List<RecordIdentity> identities = new java.util.ArrayList<>();
		for (int from = 1; from <= 300; from += 100) {
			List<StoredTraceRecord> records = batchRecords(from, 100);
			store.insertIngestBatch(batchReceipts(records), records);
			records.forEach(r -> identities.add(r.getIdentity()));
		}
		for (int i = 0; i < 250; i++) {
			identities.add(new RecordIdentity(DOMAIN, "producer-1", "missing-" + i));
		}

		Map<RecordIdentity, StoredTraceRecord> found = store.findRecords(identities);

		assertEquals(300, found.size());
		assertEquals(identities.subList(0, 300), new java.util.ArrayList<>(found.keySet()));
	}

	// -- multi-get: records by chain position -----------------------------------------------------

	@Test
	void testFindRecordsByChainPositions_severalPositionsEquivocationAndMissing() throws Exception {
		List<StoredTraceRecord> records = batchRecords(1, 3);
		StoredTraceRecord equivocating = newRecord("producer-1", "record-equivocating", "authority-1", "exec-1", 2L, 4L);
		List<StoredTraceRecord> all = new java.util.ArrayList<>(records);
		all.add(equivocating);
		store.insertIngestBatch(batchReceipts(all), all);
		ChainPosition empty = new ChainPosition(records.get(0).getChainPosition().getChainIdentity(), 50L);

		Map<ChainPosition, List<StoredTraceRecord>> found = store.findRecordsByChainPositions(Arrays.asList(
				records.get(0).getChainPosition(), records.get(1).getChainPosition(), empty,
				records.get(2).getChainPosition()));

		assertEquals(3, found.size());
		assertFalse(found.containsKey(empty));
		assertEquals(Arrays.asList("record-1"), recordIdsOf(found.get(records.get(0).getChainPosition())));
		assertEquals(Arrays.asList("record-2", "record-equivocating"),
				recordIdsOf(found.get(records.get(1).getChainPosition())));
		assertEquals(Arrays.asList("record-3"), recordIdsOf(found.get(records.get(2).getChainPosition())));
	}

	@Test
	void testFindRecordsByChainPositions_emptyInput_emptyMap() {
		assertTrue(store.findRecordsByChainPositions(Collections.emptyList()).isEmpty());
	}

	@Test
	void testFindRecordsByChainPositions_morePositionsThanOneChunk() throws Exception {
		List<StoredTraceRecord> records = batchRecords(1, 250);
		store.insertIngestBatch(batchReceipts(records), records);
		List<ChainPosition> positions = records.stream().map(StoredTraceRecord::getChainPosition)
				.collect(Collectors.toList());
		positions.add(new ChainPosition(positions.get(0).getChainIdentity(), 1000L));

		Map<ChainPosition, List<StoredTraceRecord>> found = store.findRecordsByChainPositions(positions);

		assertEquals(250, found.size());
		for (StoredTraceRecord record : records) {
			assertEquals(Arrays.asList(record.getIdentity().getRecordId()),
					recordIdsOf(found.get(record.getChainPosition())));
		}
	}

	/** Many chunks of the ORM lookup, with duplicates, gaps and an equivocation in a late chunk. */
	@Test
	void testFindRecordsByChainPositions_severalChunksSameMapAsOneByOne() throws Exception {
		List<StoredTraceRecord> first = batchRecords(1, 350);
		List<StoredTraceRecord> second = batchRecords(351, 350);
		store.insertIngestBatch(batchReceipts(first), first);
		store.insertIngestBatch(batchReceipts(second), second);
		StoredTraceRecord equivocating = newRecord("producer-1", "record-equivocating", "authority-1", "exec-1", 690L,
				701L);
		store.insertIngestBatch(batchReceipts(Collections.singletonList(equivocating)),
				Collections.singletonList(equivocating));
		ChainIdentity chain = first.get(0).getChainPosition().getChainIdentity();
		List<ChainPosition> positions = new java.util.ArrayList<>();
		for (long seq = 760; seq >= 1; seq--) {
			positions.add(new ChainPosition(chain, seq));
			if (seq % 97 == 0) {
				positions.add(new ChainPosition(chain, seq));
			}
		}

		Map<ChainPosition, List<StoredTraceRecord>> found = store.findRecordsByChainPositions(positions);

		assertEquals(700, found.size());
		for (ChainPosition position : positions) {
			List<StoredTraceRecord> expected = store.findRecordsByChainPosition(position);
			if (expected.isEmpty()) {
				assertFalse(found.containsKey(position), () -> "position " + position.getSequenceNumber());
			} else {
				assertEquals(recordIdsOf(expected), recordIdsOf(found.get(position)), "position " + position.getSequenceNumber());
			}
		}
		assertEquals(Arrays.asList("record-690", "record-equivocating"),
				recordIdsOf(found.get(new ChainPosition(chain, 690L))));
	}

	private static List<String> recordIdsOf(List<StoredTraceRecord> records) {
		return records.stream().map(r -> r.getIdentity().getRecordId()).collect(Collectors.toList());
	}

}
