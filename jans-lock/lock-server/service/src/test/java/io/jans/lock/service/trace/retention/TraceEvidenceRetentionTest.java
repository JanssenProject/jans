/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.trace.retention;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;

import io.jans.lock.model.config.AppConfiguration;
import io.jans.lock.model.trace.config.TraceConfiguration;
import io.jans.lock.service.BaseLockServiceTest;
import io.jans.lock.service.trace.error.TraceStorageException;
import io.jans.lock.service.trace.model.RecordIdentity;
import io.jans.lock.service.trace.model.RetentionCandidate;
import io.jans.lock.service.trace.model.RetentionOutcome;
import io.jans.lock.service.trace.model.StoredTraceRecord;
import io.jans.lock.service.trace.store.InMemoryTraceStore;
import io.jans.lock.service.trace.store.TraceKeys;
import io.jans.lock.service.trace.store.TraceStore;
import io.jans.lock.service.trace.testkit.StoredTraceRecordFactory;
import io.jans.lock.service.trace.testkit.TraceTestCrypto;

/**
 * Tests for {@link TraceEvidenceRetention} over {@link InMemoryTraceStore} with a controlled clock: the
 * disabled default, the cutoff boundary, repeat runs, the run budget, failing rows, the warnings and two
 * job instances over one store.
 */
class TraceEvidenceRetentionTest extends BaseLockServiceTest {

	private static final String DOMAIN = "domain-1";

	private static final String PRODUCER = "producer-1";

	private static final long DAY_MS = 86_400_000L;

	private static final long NOW = 100L * DAY_MS;

	private final TraceKeys traceKeys = TraceTestCrypto.traceKeys();

	private InMemoryTraceStore store;

	private TraceConfiguration config;

	private AppConfiguration appConfiguration;

	private Logger log;

	private MutableClock clock;

	private TraceEvidenceRetention job;

	@BeforeEach
	void setUp() {
		store = new InMemoryTraceStore(traceKeys);
		config = new TraceConfiguration();
		appConfiguration = mock(AppConfiguration.class);
		when(appConfiguration.getTraceConfiguration()).thenReturn(config);
		log = mock(Logger.class);
		clock = new MutableClock(NOW);
		job = newJob(store, log);
	}

	private TraceEvidenceRetention newJob(TraceStore target, Logger logger) {
		TraceEvidenceRetention instance = new TraceEvidenceRetention();
		setField(instance, "log", logger);
		setField(instance, "appConfiguration", appConfiguration);
		setField(instance, "store", target);
		setField(instance, "clock", clock);
		return instance;
	}

	private static final class MutableClock extends Clock {

		private final AtomicLong nowMs;

		MutableClock(long nowMs) {
			this.nowMs = new AtomicLong(nowMs);
		}

		void advance(long ms) {
			nowMs.addAndGet(ms);
		}

		@Override
		public long millis() {
			return nowMs.get();
		}

		@Override
		public Instant instant() {
			return Instant.ofEpochMilli(millis());
		}

		@Override
		public ZoneId getZone() {
			return ZoneOffset.UTC;
		}

		@Override
		public Clock withZone(ZoneId zone) {
			return this;
		}

	}

	private StoredTraceRecord insert(String recordId, long receivedAtMs) throws Exception {
		StoredTraceRecord record = StoredTraceRecordFactory.builder().domainId(DOMAIN).producerId(PRODUCER)
				.recordId(recordId).producerChainId("chain-" + recordId).contentDigest("sha256:" + "5".repeat(64))
				.receivedAtMs(receivedAtMs).build();
		store.insertRecord(record);
		return record;
	}

	private List<String> insertOld(int count) throws Exception {
		List<String> keys = new ArrayList<>();
		for (int i = 0; i < count; i++) {
			keys.add(traceKeys.recordKey(insert("record-" + i, 1_000L + i).getIdentity()));
		}
		return keys;
	}

	private boolean isRemoved(String recordId) {
		return store.findRecord(new RecordIdentity(DOMAIN, PRODUCER, recordId)).get().isRemoved();
	}

	private long liveCount(int count) {
		long live = 0;
		for (int i = 0; i < count; i++) {
			if (!isRemoved("record-" + i)) {
				live++;
			}
		}
		return live;
	}

	private long liveCountWithPrefix(String prefix, int count) {
		long live = 0;
		for (int i = 0; i < count; i++) {
			if (!isRemoved(prefix + i)) {
				live++;
			}
		}
		return live;
	}

	@Test
	void disabledByDefaultAndForNonPositiveValues_neverTouchesTheStore() throws Exception {
		TraceStore untouched = mock(TraceStore.class);
		TraceEvidenceRetention disabled = newJob(untouched, log);

		assertEquals(0, disabled.pruneExpiredEvidence());
		config.setEvidenceRetentionDays(-5);
		config.setEvidenceRetentionTestSeconds(-1);
		assertEquals(0, disabled.pruneExpiredEvidence());

		verifyNoInteractions(untouched);
		insert("record-old", 0L);
		assertEquals(0, job.pruneExpiredEvidence());
		assertFalse(isRemoved("record-old"));
		verifyNoInteractions(log);
	}

	@Test
	void onlyRecordsReceivedBeforeTheCutoff_boundaryMillisecondExcluded() throws Exception {
		config.setEvidenceRetentionDays(1);
		long cutoff = NOW - DAY_MS;
		insert("before", cutoff - 1);
		insert("at", cutoff);
		insert("after", cutoff + 1);
		insert("oldest", 0L);

		assertEquals(2, job.pruneExpiredEvidence());

		assertTrue(isRemoved("before"));
		assertTrue(isRemoved("oldest"));
		assertFalse(isRemoved("at"));
		assertFalse(isRemoved("after"));
		verify(log).info(contains("TRACE evidence retention: removed="), eq(2), eq(0), eq(0), eq(cutoff), eq(false));
	}

	@Test
	void secondRun_isANoOp() throws Exception {
		config.setEvidenceRetentionDays(1);
		insertOld(3);

		assertEquals(3, job.pruneExpiredEvidence());
		assertEquals(0, job.pruneExpiredEvidence());

		assertEquals(3, store.getRecordContentRemovals());
		verify(log, times(1)).info(contains("TRACE evidence retention: removed="), any(), any(), any(), any(), any());
	}

	@Test
	void testSeconds_replaceDays_withTheFloor_andWarnAtEachRun() throws Exception {
		config.setEvidenceRetentionDays(365);
		config.setEvidenceRetentionTestSeconds(120);
		insert("older", NOW - 121_000L);
		insert("younger", NOW - 119_000L);

		assertEquals(1, job.pruneExpiredEvidence());
		assertEquals(0, job.pruneExpiredEvidence());

		assertTrue(isRemoved("older"));
		assertFalse(isRemoved("younger"));
		verify(log, times(2)).warn(contains("evidenceRetentionTestSeconds"), eq(120));

		config.setEvidenceRetentionTestSeconds(1);
		insert("past-floor", NOW - 61_000L);
		insert("inside-floor", NOW - 59_000L);

		job.pruneExpiredEvidence();

		assertTrue(isRemoved("past-floor"));
		assertFalse(isRemoved("inside-floor"));
		verify(log).warn(contains("evidenceRetentionTestSeconds"), eq(60));
	}

	@Test
	void runBudget_stopsTheLoop_andTheNextRunContinues() throws Exception {
		config.setEvidenceRetentionDays(1);
		insertOld(10);
		store.setBeforeRemoveRecordContent(key -> clock.advance(20_000L));

		assertEquals(4, job.pruneExpiredEvidence());

		assertEquals(6, liveCount(10));
		verify(log).info(contains("TRACE evidence retention: removed="), eq(4), eq(0), eq(0), any(), eq(true));
		assertEquals(4, job.pruneExpiredEvidence());
		assertEquals(2, liveCount(10));
	}

	@Test
	void failingRow_doesNotStopTheBatch_andIsReportedOnce() throws Exception {
		config.setEvidenceRetentionDays(1);
		List<String> keys = insertOld(3);
		store.failRemoveRecordContent(keys.get(1));

		assertEquals(2, job.pruneExpiredEvidence());

		assertTrue(isRemoved("record-0"));
		assertFalse(isRemoved("record-1"));
		assertTrue(isRemoved("record-2"));
		verify(log).warn(contains("records failed"), eq(1), any(TraceStorageException.class));
	}

	@Test
	void fullBatchOfFailingRows_endsTheRunInsteadOfLooping() throws Exception {
		config.setEvidenceRetentionDays(1);
		List<String> keys = insertOld(TraceEvidenceRetention.BATCH_LIMIT + 1);
		for (String key : keys) {
			store.failRemoveRecordContent(key);
		}
		AtomicLong attempts = new AtomicLong();
		store.setBeforeRemoveRecordContent(key -> attempts.incrementAndGet());

		assertEquals(0, job.pruneExpiredEvidence());

		assertEquals(TraceEvidenceRetention.BATCH_LIMIT + 1, attempts.get());
		verify(log).warn(contains("records failed"), eq(TraceEvidenceRetention.BATCH_LIMIT + 1),
				any(TraceStorageException.class));
	}

	@Test
	void failingRowsOlderThanAFullBatch_doNotBlockHealthyRowsBehindThem() throws Exception {
		config.setEvidenceRetentionDays(1);
		int failing = TraceEvidenceRetention.BATCH_LIMIT + 100;
		int healthy = 30;
		for (int i = 0; i < failing; i++) {
			store.failRemoveRecordContent(traceKeys.recordKey(insert("failing-" + i, 1_000L + i).getIdentity()));
		}
		for (int i = 0; i < healthy; i++) {
			insert("healthy-" + i, 100_000L + i);
		}

		assertEquals(healthy, job.pruneExpiredEvidence());

		for (int i = 0; i < healthy; i++) {
			assertTrue(isRemoved("healthy-" + i));
		}
		for (int i = 0; i < failing; i++) {
			assertFalse(isRemoved("failing-" + i));
		}
		verify(log).info(contains("TRACE evidence retention: removed="), eq(healthy), eq(0), eq(failing), any(),
				eq(false));
	}

	@Test
	void failedRows_areAttemptedOncePerRun_andAgainAtTheNextRun() throws Exception {
		config.setEvidenceRetentionDays(1);
		int failing = TraceEvidenceRetention.BATCH_LIMIT + 20;
		for (int i = 0; i < failing; i++) {
			store.failRemoveRecordContent(traceKeys.recordKey(insert("failing-" + i, 1_000L + i).getIdentity()));
		}
		insert("healthy-0", 100_000L);
		Map<String, Integer> attempts = new HashMap<>();
		store.setBeforeRemoveRecordContent(key -> attempts.merge(key, 1, Integer::sum));

		assertEquals(1, job.pruneExpiredEvidence());

		assertEquals(failing + 1, attempts.size());
		assertTrue(attempts.values().stream().allMatch(count -> count == 1));

		store.clearRemoveRecordContentFailures();
		insert("healthy-1", 100_001L);
		attempts.clear();

		assertEquals(failing + 1, job.pruneExpiredEvidence());

		assertEquals(failing + 1, attempts.size());
		assertTrue(attempts.values().stream().allMatch(count -> count == 1));
		assertEquals(0, liveCountWithPrefix("failing-", failing));
		assertTrue(isRemoved("healthy-1"));
	}

	@Test
	void manyRowsOnOneMillisecond_healthyOnesAreRemoved_andTheRunEnds() throws Exception {
		config.setEvidenceRetentionDays(1);
		int rows = 3 * TraceEvidenceRetention.BATCH_LIMIT;
		int failing = 0;
		for (int i = 0; i < rows; i++) {
			String key = traceKeys.recordKey(insert("tie-" + i, 5_000L).getIdentity());
			if (i % 4 == 0) {
				store.failRemoveRecordContent(key);
				failing++;
			}
		}
		AtomicLong attempts = new AtomicLong();
		store.setBeforeRemoveRecordContent(key -> attempts.incrementAndGet());

		assertEquals(rows - failing, job.pruneExpiredEvidence());

		assertEquals(rows, attempts.get());
		assertEquals(failing, liveCountWithPrefix("tie-", rows));
	}

	@Test
	void failingPagesOnOneMillisecond_doNotHideHealthyRowsThatSortAfterThem() throws Exception {
		config.setEvidenceRetentionDays(1);
		int failing = 2 * TraceEvidenceRetention.BATCH_LIMIT;
		int healthy = 30;
		Map<String, String> idByKey = new HashMap<>();
		for (int i = 0; i < failing + healthy; i++) {
			String id = "tie-" + i;
			idByKey.put(traceKeys.recordKey(insert(id, 5_000L).getIdentity()), id);
		}
		List<String> sortedKeys = new ArrayList<>(idByKey.keySet());
		java.util.Collections.sort(sortedKeys);
		List<String> healthyIds = new ArrayList<>();
		for (int i = 0; i < sortedKeys.size(); i++) {
			if (i < failing) {
				store.failRemoveRecordContent(sortedKeys.get(i));
			} else {
				healthyIds.add(idByKey.get(sortedKeys.get(i)));
			}
		}
		Map<String, Integer> attempts = new HashMap<>();
		store.setBeforeRemoveRecordContent(key -> attempts.merge(key, 1, Integer::sum));

		assertEquals(healthy, job.pruneExpiredEvidence());

		for (String id : healthyIds) {
			assertTrue(isRemoved(id));
		}
		assertEquals(failing + healthy, attempts.size());
		assertTrue(attempts.values().stream().allMatch(count -> count == 1));
		verify(log).info(contains("TRACE evidence retention: removed="), eq(healthy), eq(0), eq(failing), any(),
				eq(false));
	}

	@Test
	void slowFailingFirstPage_exhaustsTheBudget_andTheNextRunResumesAfterTheLastAttemptedRow() throws Exception {
		config.setEvidenceRetentionDays(1);
		int failing = TraceEvidenceRetention.BATCH_LIMIT + 20;
		Set<String> failingKeys = new HashSet<>();
		for (int i = 0; i < failing; i++) {
			String key = traceKeys.recordKey(insert("failing-" + i, 1_000L + i).getIdentity());
			failingKeys.add(key);
			store.failRemoveRecordContent(key);
		}
		insert("healthy-0", 100_000L);
		List<String> firstRun = new ArrayList<>();
		store.setBeforeRemoveRecordContent(key -> {
			firstRun.add(key);
			if (failingKeys.contains(key)) {
				clock.advance(200L);
			}
		});

		assertEquals(0, job.pruneExpiredEvidence());

		assertFalse(isRemoved("healthy-0"));
		assertTrue(firstRun.size() < TraceEvidenceRetention.BATCH_LIMIT);
		verify(log).info(contains("TRACE evidence retention: removed="), eq(0), eq(0), eq(firstRun.size()), any(),
				eq(true));
		List<String> secondRun = new ArrayList<>();
		store.setBeforeRemoveRecordContent(key -> {
			secondRun.add(key);
			if (failingKeys.contains(key)) {
				clock.advance(200L);
			}
		});

		assertEquals(1, job.pruneExpiredEvidence());

		assertTrue(isRemoved("healthy-0"));
		int retried = (int) (TraceEvidenceRetention.RETRY_BUDGET_MS / 200L) + 1;
		assertEquals(firstRun.subList(0, retried), secondRun.subList(0, retried));
		List<String> scanned = secondRun.subList(retried, secondRun.size());
		assertEquals(failing + 1 - firstRun.size(), scanned.size());
		assertTrue(java.util.Collections.disjoint(firstRun, scanned));
		assertEquals(traceKeys.recordKey(new RecordIdentity(DOMAIN, PRODUCER, "failing-" + firstRun.size())),
				scanned.get(0));
	}

	@Test
	void cursorIsClearedAtTheEndOfTheDueRange_andTheNextRunRetriesEarlierFailures() throws Exception {
		config.setEvidenceRetentionDays(1);
		int failing = TraceEvidenceRetention.BATCH_LIMIT - 10;
		List<String> failingKeys = new ArrayList<>();
		for (int i = 0; i < failing; i++) {
			String key = traceKeys.recordKey(insert("failing-" + i, 1_000L + i).getIdentity());
			failingKeys.add(key);
			store.failRemoveRecordContent(key);
		}
		insert("healthy-0", 100_000L);
		List<String> attempts = new ArrayList<>();
		store.setBeforeRemoveRecordContent(attempts::add);

		assertEquals(1, job.pruneExpiredEvidence());
		assertEquals(failing + 1, attempts.size());
		attempts.clear();

		assertEquals(0, job.pruneExpiredEvidence());

		assertEquals(failingKeys, attempts);
	}

	@Test
	void cursorIsClearedAfterAnEmptyPageFollowingAFullPage() throws Exception {
		config.setEvidenceRetentionDays(1);
		int failing = TraceEvidenceRetention.BATCH_LIMIT;
		List<String> failingKeys = new ArrayList<>();
		for (int i = 0; i < failing; i++) {
			String key = traceKeys.recordKey(insert("failing-" + i, 1_000L + i).getIdentity());
			failingKeys.add(key);
			store.failRemoveRecordContent(key);
		}
		List<String> attempts = new ArrayList<>();
		store.setBeforeRemoveRecordContent(attempts::add);

		assertEquals(0, job.pruneExpiredEvidence());
		assertEquals(failingKeys, attempts);
		attempts.clear();

		assertEquals(0, job.pruneExpiredEvidence());

		assertEquals(failingKeys, attempts);
	}

	@Test
	void runStartedWhileAnotherRunOfTheSameInstanceIsWorking_returnsAtOnce() throws Exception {
		config.setEvidenceRetentionDays(1);
		insertOld(3);
		AtomicLong nestedResult = new AtomicLong(-1);
		AtomicBoolean nested = new AtomicBoolean();
		store.setBeforeRemoveRecordContent(key -> {
			if (!nested.getAndSet(true)) {
				try {
					nestedResult.set(job.pruneExpiredEvidence());
				} catch (RuntimeException ex) {
					nestedResult.set(-2);
				}
			}
		});

		assertEquals(3, job.pruneExpiredEvidence());

		assertEquals(0, nestedResult.get());
		assertEquals(3, store.getRecordContentRemovals());
	}

	@Test
	void failedRowBehindTheCursor_isRetriedInTheNextRunWithoutWaitingForTheBacklog() throws Exception {
		config.setEvidenceRetentionDays(1);
		String failingKey = traceKeys.recordKey(insert("failing-0", 1_000L).getIdentity());
		store.failRemoveRecordContent(failingKey);
		int healthy = 200;
		for (int i = 0; i < healthy; i++) {
			insert("healthy-" + i, 2_000L + i);
		}
		store.setBeforeRemoveRecordContent(key -> {
			if (!key.equals(failingKey)) {
				clock.advance(1_000L);
			}
		});

		int first = job.pruneExpiredEvidence();

		assertTrue(first > 0 && first < healthy);
		assertFalse(isRemoved("failing-0"));
		assertEquals(1, job.pendingRetryCount());
		store.clearRemoveRecordContentFailures();

		int second = job.pruneExpiredEvidence();

		assertTrue(isRemoved("failing-0"));
		assertEquals(0, job.pendingRetryCount());
		assertTrue(second > 1);
		assertTrue(liveCountWithPrefix("healthy-", healthy) > 0);
	}

	@Test
	void slowFailingRowsInTheRetrySet_doNotStarveTheScan() throws Exception {
		config.setEvidenceRetentionDays(1);
		int failing = TraceEvidenceRetention.BATCH_LIMIT;
		Set<String> failingKeys = new HashSet<>();
		for (int i = 0; i < failing; i++) {
			String key = traceKeys.recordKey(insert("failing-" + i, 1_000L + i).getIdentity());
			failingKeys.add(key);
			store.failRemoveRecordContent(key);
		}
		insert("healthy-0", 100_000L);
		List<String> attempts = new ArrayList<>();
		store.setBeforeRemoveRecordContent(key -> {
			attempts.add(key);
			if (failingKeys.contains(key)) {
				clock.advance(200L);
			}
		});

		int runs = 0;
		while (!isRemoved("healthy-0") && runs < 5) {
			attempts.clear();
			job.pruneExpiredEvidence();
			runs++;
			if (runs > 1) {
				long retriedFailing = attempts.stream().filter(failingKeys::contains).count();
				assertTrue(retriedFailing > 0);
			}
		}

		assertTrue(isRemoved("healthy-0"));
		assertTrue(runs <= 3, "runs: " + runs);
	}

	@Test
	void retryPhase_stopsAfterItsShareOfTheBudget_andResumesWithTheRowsNotReached() throws Exception {
		config.setEvidenceRetentionDays(1);
		int rows = 100;
		List<String> keys = new ArrayList<>();
		for (int i = 0; i < rows; i++) {
			String key = traceKeys.recordKey(insert("failing-" + i, 1_000L + i).getIdentity());
			keys.add(key);
			store.failRemoveRecordContent(key);
		}
		for (int i = 0; i < rows; i++) {
			insert("healthy-" + i, 100_000L + i);
		}
		Set<String> failingKeys = new HashSet<>(keys);
		store.setBeforeRemoveRecordContent(key -> {
			if (!failingKeys.contains(key)) {
				clock.advance(1_000L);
			}
		});

		job.pruneExpiredEvidence();

		assertEquals(rows, job.pendingRetryCount());
		assertTrue(liveCountWithPrefix("healthy-", rows) > 0);
		List<String> attempts = new ArrayList<>();
		store.setBeforeRemoveRecordContent(key -> {
			attempts.add(key);
			clock.advance(1_000L);
		});

		job.pruneExpiredEvidence();

		int retried = (int) (TraceEvidenceRetention.RETRY_BUDGET_MS / 1_000L) + 1;
		assertEquals(keys.subList(0, retried), attempts.subList(0, retried));
		assertEquals(retried, attempts.stream().filter(failingKeys::contains).count());
		attempts.clear();

		job.pruneExpiredEvidence();

		assertEquals(keys.get(retried), attempts.get(0));
	}

	@Test
	void sameRowIsNeverAttemptedTwiceInOneRun() throws Exception {
		config.setEvidenceRetentionDays(1);
		int failing = TraceEvidenceRetention.BATCH_LIMIT + 50;
		for (int i = 0; i < failing; i++) {
			store.failRemoveRecordContent(traceKeys.recordKey(insert("failing-" + i, 1_000L + i).getIdentity()));
		}
		job.pruneExpiredEvidence();
		Map<String, Integer> attempts = new HashMap<>();
		store.setBeforeRemoveRecordContent(key -> attempts.merge(key, 1, Integer::sum));

		job.pruneExpiredEvidence();

		assertEquals(failing, attempts.size());
		assertTrue(attempts.values().stream().allMatch(count -> count == 1));
	}

	@Test
	void retrySet_isCappedAtTheBatchLimit() throws Exception {
		config.setEvidenceRetentionDays(1);
		int failing = TraceEvidenceRetention.BATCH_LIMIT + 50;
		for (int i = 0; i < failing; i++) {
			store.failRemoveRecordContent(traceKeys.recordKey(insert("failing-" + i, 1_000L + i).getIdentity()));
		}

		job.pruneExpiredEvidence();
		assertEquals(TraceEvidenceRetention.BATCH_LIMIT, job.pendingRetryCount());

		job.pruneExpiredEvidence();
		assertEquals(TraceEvidenceRetention.BATCH_LIMIT, job.pendingRetryCount());
	}

	@Test
	void failedRow_leavesTheRetrySetAfterASuccessfulRetry() throws Exception {
		config.setEvidenceRetentionDays(1);
		for (int i = 0; i < 3; i++) {
			store.failRemoveRecordContent(traceKeys.recordKey(insert("failing-" + i, 1_000L + i).getIdentity()));
		}
		job.pruneExpiredEvidence();
		assertEquals(3, job.pendingRetryCount());

		store.clearRemoveRecordContentFailures();

		assertEquals(3, job.pruneExpiredEvidence());
		assertEquals(0, job.pendingRetryCount());
	}

	@Test
	void failedRow_leavesTheRetrySetOnAnyOutcomeThatIsNotAnException() throws Exception {
		config.setEvidenceRetentionDays(1);
		RetentionCandidate candidate = new RetentionCandidate("key-1", DOMAIN, 1_000L);
		for (RetentionOutcome outcome : RetentionOutcome.values()) {
			TraceStore mocked = mock(TraceStore.class);
			when(mocked.findRecordsForRetention(anyLong(), any(), anyInt())).thenAnswer(inv -> inv.getArgument(1) == null
					? java.util.Collections.singletonList(candidate) : java.util.Collections.emptyList());
			when(mocked.removeRecordContent(eq("key-1"), anyLong(), anyLong()))
					.thenThrow(new TraceStorageException("test_fail", "Forced test failure")).thenReturn(outcome);
			TraceEvidenceRetention instance = newJob(mocked, mock(Logger.class));

			instance.pruneExpiredEvidence();
			assertEquals(1, instance.pendingRetryCount(), outcome.name());
			instance.pruneExpiredEvidence();

			assertEquals(0, instance.pendingRetryCount(), outcome.name());
			verify(mocked, times(2)).removeRecordContent(eq("key-1"), anyLong(), anyLong());
		}
	}

	@Test
	void disabling_clearsTheRetrySet() throws Exception {
		config.setEvidenceRetentionDays(1);
		store.failRemoveRecordContent(traceKeys.recordKey(insert("failing-0", 1_000L).getIdentity()));
		job.pruneExpiredEvidence();
		assertEquals(1, job.pendingRetryCount());

		config.setEvidenceRetentionDays(0);
		job.pruneExpiredEvidence();

		assertEquals(0, job.pendingRetryCount());
	}

	@Test
	void runBudget_stopsTheScanAcrossBatches() throws Exception {
		config.setEvidenceRetentionDays(1);
		int rows = 2 * TraceEvidenceRetention.BATCH_LIMIT + 10;
		insertOld(rows);
		AtomicLong attempts = new AtomicLong();
		store.setBeforeRemoveRecordContent(key -> {
			if (attempts.incrementAndGet() == TraceEvidenceRetention.BATCH_LIMIT + 5) {
				clock.advance(TraceEvidenceRetention.RUN_BUDGET_MS + 1);
			}
		});

		int removed = job.pruneExpiredEvidence();

		assertEquals(TraceEvidenceRetention.BATCH_LIMIT + 5, removed);
		assertEquals(rows - removed, liveCount(rows));
		verify(log).info(contains("TRACE evidence retention: removed="), eq(removed), eq(0), eq(0), any(), eq(true));
	}

	@Test
	void retentionShorterThanSearchRetention_warnsOncePerValue() throws Exception {
		config.setInvestigationSearchRetentionDays(90);
		config.setEvidenceRetentionDays(30);

		job.pruneExpiredEvidence();
		job.pruneExpiredEvidence();
		verify(log, times(1)).warn(contains("shorter than investigationSearchRetentionDays"), eq(30L * 86_400L), eq(90));

		config.setEvidenceRetentionDays(31);
		job.pruneExpiredEvidence();
		verify(log, times(1)).warn(contains("shorter than investigationSearchRetentionDays"), eq(31L * 86_400L), eq(90));

		config.setEvidenceRetentionDays(90);
		job.pruneExpiredEvidence();
		config.setEvidenceRetentionDays(120);
		job.pruneExpiredEvidence();
		verify(log, times(2)).warn(contains("shorter than investigationSearchRetentionDays"), any(), any());
	}

	@Test
	void twoJobInstances_interleaved_clearEachRowExactlyOnceWithoutErrors() throws Exception {
		config.setEvidenceRetentionDays(1);
		insertOld(20);
		Logger otherLog = mock(Logger.class);
		TraceEvidenceRetention other = newJob(store, otherLog);
		AtomicBoolean nested = new AtomicBoolean();
		store.setBeforeRemoveRecordContent(key -> {
			if (!nested.getAndSet(true)) {
				other.pruneExpiredEvidence();
			}
		});

		int first = job.pruneExpiredEvidence();

		assertEquals(0, first);
		assertEquals(20, store.getRecordContentRemovals());
		assertEquals(0, liveCount(20));
		verify(log, never()).warn(contains("records failed"), any(), any());
		verify(otherLog, never()).warn(contains("records failed"), any(), any());
		verify(log).info(contains("TRACE evidence retention: removed="), eq(0), eq(20), eq(0), any(), eq(false));
	}

	@Test
	void twoJobInstances_concurrent_clearEachRowExactlyOnceWithoutErrors() throws Exception {
		config.setEvidenceRetentionDays(1);
		insertOld(2 * TraceEvidenceRetention.BATCH_LIMIT + 7);
		Logger otherLog = mock(Logger.class);
		TraceEvidenceRetention other = newJob(store, otherLog);
		CountDownLatch start = new CountDownLatch(1);
		ExecutorService pool = Executors.newFixedThreadPool(2);
		try {
			Callable<Integer> runA = () -> {
				start.await();
				return job.pruneExpiredEvidence();
			};
			Callable<Integer> runB = () -> {
				start.await();
				return other.pruneExpiredEvidence();
			};
			Future<Integer> a = pool.submit(runA);
			Future<Integer> b = pool.submit(runB);
			start.countDown();

			assertEquals(2 * TraceEvidenceRetention.BATCH_LIMIT + 7, a.get(30, TimeUnit.SECONDS) + b.get(30, TimeUnit.SECONDS));
		} finally {
			pool.shutdownNow();
		}
		assertEquals(2 * TraceEvidenceRetention.BATCH_LIMIT + 7, store.getRecordContentRemovals());
		verify(log, never()).warn(contains("records failed"), any(), any());
		verify(otherLog, never()).warn(contains("records failed"), any(), any());
	}

}
