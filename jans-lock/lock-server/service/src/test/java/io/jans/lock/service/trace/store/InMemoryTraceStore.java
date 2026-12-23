/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.trace.store;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import io.jans.lock.model.trace.entity.TraceChainEntry;
import io.jans.lock.model.trace.entity.TracePolicyReleaseEntry;
import io.jans.lock.model.trace.entity.TraceProducerKeyEntry;
import io.jans.lock.model.trace.entity.TraceReceiptEntry;
import io.jans.lock.model.trace.entity.TraceReceiptState;
import io.jans.lock.service.trace.error.DuplicateEntryException;
import io.jans.lock.service.trace.error.TraceStorageException;
import io.jans.lock.service.trace.model.ChainIdentity;
import io.jans.lock.service.trace.model.ChainPosition;
import io.jans.lock.service.trace.model.ExecutionIdentity;
import io.jans.lock.service.trace.model.IndexPosition;
import io.jans.lock.service.trace.model.IngestionFlags;
import io.jans.lock.service.trace.model.PolicyRecordQuery;
import io.jans.lock.service.trace.model.ReceiptHead;
import io.jans.lock.service.trace.model.ReceiptSettlement;
import io.jans.lock.service.trace.model.RecordIdentity;
import io.jans.lock.service.trace.model.RetentionCandidate;
import io.jans.lock.service.trace.model.RetentionOutcome;
import io.jans.lock.service.trace.model.StoredTraceRecord;
import io.jans.lock.service.trace.model.TokenRef;
import io.jans.lock.service.trace.testkit.TraceTestCrypto;

/**
 * An in-memory {@link TraceStore} used by every higher-level TRACE test,
 * and exercised directly by {@code TraceStoreContractTest}. Backed by {@link ConcurrentHashMap}s
 * keyed by the {@link TraceKeys} outputs, so the same collision-freedom guarantees apply as to a
 * real backend.
 *
 * <p>Every stored value is either inherently immutable ({@code String}/{@code long}/enum) or,
 * for {@link StoredTraceRecord} and the mutable jans-orm entities ({@link TraceReceiptEntry},
 * {@link TraceChainEntry}, {@link TraceProducerKeyEntry} — which carry a {@code Map} or plain
 * setters), defensively copied on the way in and out, so a caller can never mutate what the store
 * holds (design rule 4: immutability of evidence).
 *
 * <p>Test hooks: {@link #failNextInsertRecord()}, {@link #failNextInsertReceipt()},
 * {@link #failNextSettleReceipt()}, {@link #failNextFindRecord()} make the next matching call throw
 * {@link TraceStorageException} instead of touching any map (auto-resetting, one-shot);
 * {@link #setInsertRecordBarrier(CountDownLatch, long, TimeUnit)} lets a race test rendezvous two
 * threads immediately before the {@code insertRecord} map mutation; {@link #snapshot()} returns an
 * immutable view for assertions like "nothing became visible after a failure".
 *
 * @author Yuriy Movchan
 */
public class InMemoryTraceStore implements TraceStore {

	private final TraceKeys traceKeys;

	private final ConcurrentHashMap<String, StoredTraceRecord> recordsByKey = new ConcurrentHashMap<>();

	private final ConcurrentHashMap<String, TraceReceiptEntry> receiptsByKey = new ConcurrentHashMap<>();

	private final AtomicInteger receiptLookups = new AtomicInteger();

	private final ConcurrentHashMap<String, TracePolicyReleaseEntry> policyReleasesByKey = new ConcurrentHashMap<>();

	private final AtomicInteger policyReleaseWrites = new AtomicInteger();

	private final AtomicInteger policyReleaseReads = new AtomicInteger();

	private final ConcurrentHashMap<String, TraceChainEntry> chainsByKey = new ConcurrentHashMap<>();

	private final ConcurrentHashMap<String, TraceProducerKeyEntry> producerKeysByKey = new ConcurrentHashMap<>();

	private final AtomicBoolean failNextInsertRecord = new AtomicBoolean(false);

	private final AtomicBoolean failNextInsertReceipt = new AtomicBoolean(false);

	private final AtomicBoolean failNextSettleReceipt = new AtomicBoolean(false);

	private final AtomicBoolean failNextFindRecord = new AtomicBoolean(false);

	private final AtomicBoolean failAfterNextInsertRecord = new AtomicBoolean(false);

	private final AtomicBoolean failNextInsertIngestBatch = new AtomicBoolean(false);

	private final AtomicInteger ingestBatches = new AtomicInteger();

	private volatile boolean atomicIngestSupported = true;

	private volatile Runnable beforeInsertRecord;

	private volatile CountDownLatch insertRecordBarrier;

	private volatile long insertRecordBarrierTimeoutMs;

	private volatile CountDownLatch insertReceiptBarrier;

	private volatile long insertReceiptBarrierTimeoutMs;

	private final Set<String> failingRemovals = ConcurrentHashMap.newKeySet();

	private volatile java.util.function.Consumer<String> beforeRemoveRecordContent;

	private final AtomicInteger recordContentRemovals = new AtomicInteger();

	public InMemoryTraceStore() {
		this(TraceTestCrypto.traceKeys());
	}

	public InMemoryTraceStore(TraceKeys traceKeys) {
		this.traceKeys = traceKeys;
	}

	// -- test hooks ---------------------------------------------------------------------------

	/** The next {@link #insertRecord(StoredTraceRecord)} call throws {@link TraceStorageException}. */
	public void failNextInsertRecord() {
		failNextInsertRecord.set(true);
	}

	/**
	 * The next {@link #insertRecord(StoredTraceRecord)} call stores the record and then throws
	 * {@link TraceStorageException}, like a database commit whose acknowledgement was lost.
	 */
	public void failAfterNextInsertRecord() {
		failAfterNextInsertRecord.set(true);
	}

	/** The next {@link #findRecord(RecordIdentity)} call throws {@link TraceStorageException}. */
	public void failNextFindRecord() {
		failNextFindRecord.set(true);
	}

	/**
	 * Runs {@code hook} at the start of every {@link #insertRecord(StoredTraceRecord)}, before the
	 * record becomes visible, to interleave another actor (for example the repair timer) with a
	 * paused writer. Pass {@code null} to remove it.
	 */
	public void setBeforeInsertRecord(Runnable hook) {
		this.beforeInsertRecord = hook;
	}

	/** The next {@link #insertReceipt(TraceReceiptEntry)} call throws {@link TraceStorageException}. */
	public void failNextInsertReceipt() {
		failNextInsertReceipt.set(true);
	}

	/**
	 * The next {@link #settleReceipt(String, long, TraceReceiptState)} call throws
	 * {@link TraceStorageException}.
	 */
	public void failNextSettleReceipt() {
		failNextSettleReceipt.set(true);
	}

	/**
	 * Installs a barrier that {@link #insertRecord(StoredTraceRecord)} counts down and then waits
	 * on (bounded by {@code timeout}) immediately before it becomes visible in the store, so a race
	 * test can line up two concurrent inserts. Pass {@code null} to remove the barrier.
	 */
	public void setInsertRecordBarrier(CountDownLatch latch, long timeout, TimeUnit unit) {
		this.insertRecordBarrier = latch;
		this.insertRecordBarrierTimeoutMs = latch == null ? 0 : unit.toMillis(timeout);
	}

	/**
	 * Installs a barrier that {@link #insertReceipt(TraceReceiptEntry)} counts down and then waits
	 * on (bounded by {@code timeout}) immediately before it becomes visible in the store, so a test
	 * can line up two concurrent receipt-sequence claims. Pass
	 * {@code null} to remove the barrier.
	 */
	public void setInsertReceiptBarrier(CountDownLatch latch, long timeout, TimeUnit unit) {
		this.insertReceiptBarrier = latch;
		this.insertReceiptBarrierTimeoutMs = latch == null ? 0 : unit.toMillis(timeout);
	}

	/**
	 * @return an immutable snapshot of every record currently visible in the store, independent of
	 *         later mutations
	 */
	public List<StoredTraceRecord> snapshot() {
		return Collections
				.unmodifiableList(recordsByKey.values().stream().map(StoredTraceRecord::copy).collect(Collectors.toList()));
	}

	/**
	 * @return a snapshot of every receipt row, ordered by domain and receipt sequence
	 */
	public List<TraceReceiptEntry> receiptSnapshot() {
		return receiptsByKey.values().stream().map(InMemoryTraceStore::copyOf)
				.sorted(Comparator.comparing(TraceReceiptEntry::getDomainId)
						.thenComparingLong(TraceReceiptEntry::getReceiptSeq))
				.collect(Collectors.toList());
	}

	// -- records --------------------------------------------------------------------------------

	@Override
	public void insertRecord(StoredTraceRecord stored) throws DuplicateEntryException, TraceStorageException {
		if (failNextInsertRecord.getAndSet(false)) {
			throw new TraceStorageException("test_fail_next_insert_record", "Forced test failure");
		}
		Runnable hook = beforeInsertRecord;
		if (hook != null) {
			hook.run();
		}
		awaitInsertRecordBarrier();

		String key = traceKeys.recordKey(stored.getIdentity());
		StoredTraceRecord existing;
		synchronized (this) {
			existing = recordsByKey.putIfAbsent(key, stored.copy());
		}
		if (existing != null) {
			throw new DuplicateEntryException(key);
		}
		if (failAfterNextInsertRecord.getAndSet(false)) {
			throw new TraceStorageException("test_fail_after_next_insert_record", "Forced test failure after insert");
		}
	}

	private void awaitInsertRecordBarrier() {
		CountDownLatch latch = this.insertRecordBarrier;
		if (latch == null) {
			return;
		}
		latch.countDown();
		boolean reachedZero;
		try {
			reachedZero = latch.await(insertRecordBarrierTimeoutMs, TimeUnit.MILLISECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new TraceStorageException("insert_record_barrier_interrupted", "Interrupted awaiting barrier", e);
		}
		if (!reachedZero) {
			throw new TraceStorageException("insert_record_barrier_timeout",
					"Timed out waiting for the insertRecord barrier latch to reach zero");
		}
	}

	private void awaitInsertReceiptBarrier() {
		CountDownLatch latch = this.insertReceiptBarrier;
		if (latch == null) {
			return;
		}
		latch.countDown();
		boolean reachedZero;
		try {
			reachedZero = latch.await(insertReceiptBarrierTimeoutMs, TimeUnit.MILLISECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new TraceStorageException("insert_receipt_barrier_interrupted", "Interrupted awaiting barrier", e);
		}
		if (!reachedZero) {
			throw new TraceStorageException("insert_receipt_barrier_timeout",
					"Timed out waiting for the insertReceipt barrier latch to reach zero");
		}
	}

	@Override
	public boolean updateRecordFlags(RecordIdentity id, IngestionFlags flags, long expectedVersion)
			throws TraceStorageException {
		String key = traceKeys.recordKey(id);
		StoredTraceRecord[] holder = new StoredTraceRecord[1];
		boolean[] versionConflict = new boolean[1];
		recordsByKey.computeIfPresent(key, (k, existing) -> {
			if (existing.getVersion() != expectedVersion) {
				versionConflict[0] = true;
				return existing;
			}
			IngestionFlags updated = existing.getFlags();
			updated.setCoverageGap(flags.isCoverageGap());
			updated.setChainLinkFailure(flags.isChainLinkFailure());
			updated.setEquivocation(flags.isEquivocation());
			// jansTraceLate is fixed at ingestion (design §10); never overwritten here.
			StoredTraceRecord replacement = existing.withFlags(updated, existing.getVersion() + 1);
			holder[0] = replacement;
			return replacement;
		});
		if (versionConflict[0]) {
			throw new TraceStorageException(VERSION_CONFLICT_REASON,
					"Version mismatch updating record flags for " + key);
		}
		return holder[0] != null;
	}

	@Override
	public Optional<StoredTraceRecord> findRecord(RecordIdentity id) {
		if (failNextFindRecord.getAndSet(false)) {
			throw new TraceStorageException("test_fail_next_find_record", "Forced test failure");
		}
		StoredTraceRecord found = recordsByKey.get(traceKeys.recordKey(id));
		return Optional.ofNullable(found).map(StoredTraceRecord::copy);
	}

	@Override
	public List<StoredTraceRecord> findRecordsByBareRecordId(String domainId, String recordId) {
		return recordsByKey.values().stream()
				.filter(r -> r.getIdentity().getDomainId().equals(domainId)
						&& r.getIdentity().getRecordId().equals(recordId))
				.map(StoredTraceRecord::copy).collect(Collectors.toList());
	}

	@Override
	public List<StoredTraceRecord> findRecordsByExecution(ExecutionIdentity exec, int start, int count) {
		return recordsByKey.values().stream().filter(r -> exec.equals(r.getExecution()))
				.sorted(Comparator.comparingLong(r -> r.getReceipt().getReceiptSequence())).skip(Math.max(0, start))
				.limit(Math.max(0, count)).map(StoredTraceRecord::copy).collect(Collectors.toList());
	}

	@Override
	public List<StoredTraceRecord> findRecordsByExecutionAndKind(ExecutionIdentity exec, String eventKind, int limit) {
		return recordsByKey.values().stream()
				.filter(r -> exec.equals(r.getExecution()) && eventKind.equals(r.getEventKind()))
				.sorted(Comparator.comparingLong(r -> r.getReceipt().getReceiptSequence())).limit(Math.max(0, limit))
				.map(StoredTraceRecord::copy).collect(Collectors.toList());
	}

	@Override
	public Map<ExecutionIdentity, List<StoredTraceRecord>> findRecordsByExecutionsAndKind(
			Collection<ExecutionIdentity> executions, String eventKind, int limitPerExecution) {
		Map<ExecutionIdentity, List<StoredTraceRecord>> result = new LinkedHashMap<>();
		for (ExecutionIdentity exec : executions) {
			if (!result.containsKey(exec)) {
				List<StoredTraceRecord> found = findRecordsByExecutionAndKind(exec, eventKind, limitPerExecution);
				if (!found.isEmpty()) {
					result.put(exec, found);
				}
			}
		}
		return result;
	}

	@Override
	public List<StoredTraceRecord> findRecordsByPolicy(String domainId, PolicyRecordQuery query, int start, int count) {
		return recordsByKey.values().stream()
				.filter(r -> r.getIdentity().getDomainId().equals(domainId) && query.matches(r))
				.sorted(Comparator.comparingLong(r -> r.getReceipt().getReceiptSequence())).skip(Math.max(0, start))
				.limit(Math.max(0, count)).map(StoredTraceRecord::copy).collect(Collectors.toList());
	}

	@Override
	public List<String> findExecutionAuthorities(String domainId, String traceExecutionId) {
		Set<String> authorities = new LinkedHashSet<>();
		recordsByKey.values().stream()
				.filter(r -> r.getExecution() != null && r.getExecution().getDomainId().equals(domainId)
						&& r.getExecution().getTraceExecutionId().equals(traceExecutionId))
				.sorted(Comparator.comparingLong(r -> r.getReceipt().getReceiptSequence()))
				.forEach(r -> authorities.add(r.getExecution().getExecutionAuthority()));
		return new ArrayList<>(authorities);
	}

	@Override
	public List<StoredTraceRecord> findRecordsByChainPosition(ChainPosition position) {
		return recordsByKey.values().stream().filter(r -> r.getChainPosition().equals(position))
				.sorted(Comparator.comparingLong(r -> r.getReceipt().getReceiptSequence())).map(StoredTraceRecord::copy)
				.collect(Collectors.toList());
	}

	@Override
	public Map<RecordIdentity, StoredTraceRecord> findRecords(Collection<RecordIdentity> identities) {
		Map<RecordIdentity, StoredTraceRecord> result = new LinkedHashMap<>();
		for (RecordIdentity identity : identities) {
			StoredTraceRecord found = recordsByKey.get(traceKeys.recordKey(identity));
			if (found != null) {
				result.putIfAbsent(identity, found.copy());
			}
		}
		return result;
	}

	@Override
	public Map<ChainPosition, List<StoredTraceRecord>> findRecordsByChainPositions(
			Collection<ChainPosition> positions) {
		Map<ChainPosition, List<StoredTraceRecord>> result = new LinkedHashMap<>();
		for (ChainPosition position : positions) {
			if (!result.containsKey(position)) {
				List<StoredTraceRecord> found = findRecordsByChainPosition(position);
				if (!found.isEmpty()) {
					result.put(position, found);
				}
			}
		}
		return result;
	}

	@Override
	public List<StoredTraceRecord> findRecordsByToken(String domainId, TokenRef token) {
		String targetKey = traceKeys.tokenKey(domainId, token);
		return recordsByKey.values().stream()
				.filter(r -> r.getIdentity().getDomainId().equals(domainId) && r.getTokenRefs().stream()
						.anyMatch(ref -> traceKeys.tokenKey(domainId, ref).equals(targetKey)))
				.sorted(Comparator.comparingLong(r -> r.getReceipt().getReceiptSequence())).map(StoredTraceRecord::copy)
				.collect(Collectors.toList());
	}

	@Override
	public List<StoredTraceRecord> findRecordsByIndexKey(String domainId, String indexKey, long fromSecInclusive,
			long toSecExclusive, IndexPosition after, int limit) {
		if (limit <= 0) {
			return Collections.emptyList();
		}
		return recordsByKey.entrySet().stream()
				.filter(e -> e.getValue().getIdentity().getDomainId().equals(domainId)
						&& e.getValue().getSignedAt() >= fromSecInclusive && e.getValue().getSignedAt() < toSecExclusive
						&& e.getValue().getIndexKeys().contains(indexKey)
						&& (after == null || isAfter(e.getValue().getSignedAt(), e.getKey(), after)))
				.sorted(Comparator.comparingLong((Map.Entry<String, StoredTraceRecord> e) -> e.getValue().getSignedAt())
						.thenComparing(Map.Entry::getKey))
				.limit(limit).map(e -> e.getValue().copy()).collect(Collectors.toList());
	}

	private static boolean isAfter(long signedAt, String recordKey, IndexPosition after) {
		return signedAt > after.getSignedAt()
				|| signedAt == after.getSignedAt() && recordKey.compareTo(after.getRecordKey()) > 0;
	}

	@Override
	public List<StoredTraceRecord> findRecordsByReceiptRange(String domainId, long afterExclusive, long upToInclusive,
			int limit) {
		return recordsByKey.values().stream()
				.filter(r -> r.getIdentity().getDomainId().equals(domainId)
						&& r.getReceipt().getReceiptSequence() > afterExclusive
						&& r.getReceipt().getReceiptSequence() <= upToInclusive)
				.sorted(Comparator.comparingLong(r -> r.getReceipt().getReceiptSequence())).limit(Math.max(0, limit))
				.map(StoredTraceRecord::copy).collect(Collectors.toList());
	}

	@Override
	public long countRecords(String domainId) {
		return recordsByKey.values().stream().filter(r -> r.getIdentity().getDomainId().equals(domainId)).count();
	}

	// -- evidence retention ---------------------------------------------------------------------

	/**
	 * Every {@link #removeRecordContent} call for {@code recordKey} throws {@link TraceStorageException}
	 * until {@link #clearRemoveRecordContentFailures()}.
	 */
	public void failRemoveRecordContent(String recordKey) {
		failingRemovals.add(recordKey);
	}

	public void clearRemoveRecordContentFailures() {
		failingRemovals.clear();
	}

	/**
	 * Runs {@code hook} with the record key at the start of every {@link #removeRecordContent} call, before
	 * the row is read, to interleave another actor. Pass {@code null} to remove it.
	 */
	public void setBeforeRemoveRecordContent(java.util.function.Consumer<String> hook) {
		this.beforeRemoveRecordContent = hook;
	}

	/** @return how many times {@link #removeRecordContent} turned a row into a tombstone */
	public int getRecordContentRemovals() {
		return recordContentRemovals.get();
	}

	@Override
	public List<RetentionCandidate> findRecordsForRetention(long cutoffMs, RetentionCandidate after, int limit) {
		if (limit <= 0) {
			return Collections.emptyList();
		}
		return recordsByKey.entrySet().stream()
				.filter(e -> !e.getValue().isRemoved() && e.getValue().getReceipt().getReceivedAtMs() <= cutoffMs - 1
						&& isAfter(e.getValue().getReceipt().getReceivedAtMs(), e.getKey(), after))
				.sorted(Comparator
						.comparingLong((Map.Entry<String, StoredTraceRecord> e) -> e.getValue().getReceipt().getReceivedAtMs())
						.thenComparing(Map.Entry::getKey))
				.limit(limit).map(e -> new RetentionCandidate(e.getKey(), e.getValue().getIdentity().getDomainId(),
						e.getValue().getReceipt().getReceivedAtMs()))
				.collect(Collectors.toList());
	}

	private static boolean isAfter(long keyMs, String recordKey, RetentionCandidate after) {
		if (after == null) {
			return true;
		}
		return keyMs > after.getRetentionKeyMs()
				|| (keyMs == after.getRetentionKeyMs() && recordKey.compareTo(after.getRecordKey()) > 0);
	}

	@Override
	public RetentionOutcome removeRecordContent(String recordKey, long cutoffMs, long removedAtMs)
			throws TraceStorageException {
		java.util.function.Consumer<String> hook = beforeRemoveRecordContent;
		if (hook != null) {
			hook.accept(recordKey);
		}
		if (failingRemovals.contains(recordKey)) {
			throw new TraceStorageException("test_fail_remove_record_content", "Forced test failure");
		}
		RetentionOutcome[] outcome = { RetentionOutcome.NOT_FOUND };
		recordsByKey.computeIfPresent(recordKey, (k, existing) -> {
			if (existing.isRemoved()) {
				outcome[0] = RetentionOutcome.ALREADY_REMOVED;
				return existing;
			}
			if (existing.getReceipt().getReceivedAtMs() > cutoffMs - 1) {
				outcome[0] = RetentionOutcome.NOT_DUE;
				return existing;
			}
			outcome[0] = RetentionOutcome.REMOVED;
			return existing.asRemoved(removedAtMs, existing.getVersion() + 1);
		});
		if (outcome[0] == RetentionOutcome.REMOVED) {
			recordContentRemovals.incrementAndGet();
		}
		return outcome[0];
	}

	// -- receipts -------------------------------------------------------------------------------

	@Override
	public void insertReceipt(TraceReceiptEntry row) throws DuplicateEntryException, TraceStorageException {
		if (failNextInsertReceipt.getAndSet(false)) {
			throw new TraceStorageException("test_fail_next_insert_receipt", "Forced test failure");
		}
		awaitInsertReceiptBarrier();

		String key = traceKeys.receiptKey(row.getDomainId(), row.getReceiptSeq());
		row.setId(key);
		TraceReceiptEntry existing;
		synchronized (this) {
			existing = receiptsByKey.putIfAbsent(key, copyOf(row));
		}
		if (existing != null) {
			throw new DuplicateEntryException(key);
		}
	}

	@Override
	public boolean isAtomicIngestSupported() {
		return atomicIngestSupported;
	}

	/**
	 * Atomic like the SQL store: every receipt position and record identity is checked against the
	 * stored rows and against the rest of the batch before anything is written. Single-row inserts
	 * and {@link #findReceiptHead} take the same monitor, so no row can win a race between the
	 * check and the publication, and no head read sees a batch half published.
	 */
	@Override
	public synchronized void insertIngestBatch(List<TraceReceiptEntry> receipts, List<StoredTraceRecord> records)
			throws DuplicateEntryException, TraceStorageException {
		if (!atomicIngestSupported) {
			throw new UnsupportedOperationException("Atomic ingest batch is not supported by this store");
		}
		ingestBatches.incrementAndGet();
		if (failNextInsertIngestBatch.getAndSet(false)) {
			throw new TraceStorageException("test_fail_next_insert_ingest_batch", "Forced test failure");
		}
		// a fault armed for the per-record writes also fails the atomic batch; it stays armed (not
		// consumed) so the per-record fallback meets it, as it would on a store that is really failing
		if (failNextInsertRecord.get() || failAfterNextInsertRecord.get() || failNextInsertReceipt.get()) {
			throw new TraceStorageException("test_armed_single_write_fault", "Forced test failure");
		}

		Map<String, TraceReceiptEntry> receiptRows = new LinkedHashMap<>();
		for (TraceReceiptEntry receipt : receipts) {
			String key = traceKeys.receiptKey(receipt.getDomainId(), receipt.getReceiptSeq());
			if (receiptsByKey.containsKey(key) || receiptRows.containsKey(key)) {
				throw new DuplicateEntryException(key);
			}
			receipt.setId(key);
			receiptRows.put(key, copyOf(receipt));
		}
		Map<String, StoredTraceRecord> recordRows = new LinkedHashMap<>();
		for (StoredTraceRecord record : records) {
			String key = traceKeys.recordKey(record.getIdentity());
			if (recordsByKey.containsKey(key) || recordRows.containsKey(key)) {
				throw new DuplicateEntryException(key);
			}
			recordRows.put(key, record.copy());
		}

		List<String> insertedReceipts = new ArrayList<>(receiptRows.size());
		List<String> insertedRecords = new ArrayList<>(recordRows.size());
		String conflict = null;
		for (Map.Entry<String, TraceReceiptEntry> row : receiptRows.entrySet()) {
			if (receiptsByKey.putIfAbsent(row.getKey(), row.getValue()) != null) {
				conflict = row.getKey();
				break;
			}
			insertedReceipts.add(row.getKey());
		}
		if (conflict == null) {
			for (Map.Entry<String, StoredTraceRecord> row : recordRows.entrySet()) {
				if (recordsByKey.putIfAbsent(row.getKey(), row.getValue()) != null) {
					conflict = row.getKey();
					break;
				}
				insertedRecords.add(row.getKey());
			}
		}
		if (conflict != null) {
			insertedReceipts.forEach(receiptsByKey::remove);
			insertedRecords.forEach(recordsByKey::remove);
			throw new DuplicateEntryException(conflict);
		}
	}

	/** Makes {@link #isAtomicIngestSupported()} report {@code supported}; the default is {@code true}. */
	public void setAtomicIngestSupported(boolean supported) {
		this.atomicIngestSupported = supported;
	}

	/** The next {@link #insertIngestBatch} call throws {@link TraceStorageException} and stores nothing. */
	public void failNextInsertIngestBatch() {
		failNextInsertIngestBatch.set(true);
	}

	/** @return how many {@link #insertIngestBatch} calls reached the store */
	public int getIngestBatches() {
		return ingestBatches.get();
	}

	@Override
	public ReceiptSettlement settleReceipt(String domainId, long receiptSequence, TraceReceiptState target)
			throws TraceStorageException {
		if (target == null || target == TraceReceiptState.PENDING) {
			throw new IllegalArgumentException("A receipt settles to COMMITTED or VOID, not " + target);
		}
		if (failNextSettleReceipt.getAndSet(false)) {
			throw new TraceStorageException("test_fail_next_settle_receipt", "Forced test failure");
		}
		String key = traceKeys.receiptKey(domainId, receiptSequence);
		ReceiptSettlement[] outcome = { ReceiptSettlement.NOT_FOUND };
		receiptsByKey.computeIfPresent(key, (k, existing) -> {
			TraceReceiptState current = existing.getReceiptStateEnum();
			if (current == target) {
				outcome[0] = ReceiptSettlement.ALREADY_SETTLED;
				return existing;
			}
			if (current != TraceReceiptState.PENDING) {
				outcome[0] = ReceiptSettlement.CONFLICT;
				return existing;
			}
			TraceReceiptEntry replacement = copyOf(existing);
			replacement.setReceiptStateEnum(target);
			outcome[0] = ReceiptSettlement.SETTLED;
			return replacement;
		});
		return outcome[0];
	}

	@Override
	public synchronized Optional<ReceiptHead> findReceiptHead(String domainId) {
		return receiptsByKey.values().stream().filter(r -> r.getDomainId().equals(domainId))
				.max(Comparator.comparingLong(TraceReceiptEntry::getReceiptSeq))
				.map(r -> new ReceiptHead(r.getReceiptSeq(), r.getReceiptHash()));
	}

	@Override
	public OptionalLong findLowestPendingReceiptSequence(String domainId, long upToInclusive) {
		return receiptsByKey.values().stream()
				.filter(r -> r.getDomainId().equals(domainId) && r.getReceiptStateEnum() == TraceReceiptState.PENDING
						&& r.getReceiptSeq() <= upToInclusive)
				.mapToLong(TraceReceiptEntry::getReceiptSeq).min();
	}

	@Override
	public Optional<TraceReceiptEntry> findReceipt(String domainId, long receiptSequence) {
		return Optional.ofNullable(receiptsByKey.get(traceKeys.receiptKey(domainId, receiptSequence)))
				.map(InMemoryTraceStore::copyOf);
	}

	@Override
	public List<TraceReceiptEntry> findReceipts(String domainId, Collection<Long> receiptSequences) {
		receiptLookups.incrementAndGet();
		return receiptSequences.stream().distinct().map(seq -> receiptsByKey.get(traceKeys.receiptKey(domainId, seq)))
				.filter(Objects::nonNull).map(InMemoryTraceStore::copyOf).collect(Collectors.toList());
	}

	/** @return how many batched receipt lookups were made */
	public int getReceiptLookups() {
		return receiptLookups.get();
	}

	@Override
	public Optional<TracePolicyReleaseEntry> findPolicyRelease(String policyStoreId, String bundleHash) {
		policyReleaseReads.incrementAndGet();
		return Optional.ofNullable(policyReleasesByKey.get(traceKeys.policyReleaseKey(policyStoreId, bundleHash)))
				.map(InMemoryTraceStore::copyOf);
	}

	@Override
	public void insertPolicyRelease(TracePolicyReleaseEntry entry) throws DuplicateEntryException {
		String key = traceKeys.policyReleaseKey(entry.getPolicyStoreId(), entry.getBundleHash());
		entry.setId(key);
		if (policyReleasesByKey.putIfAbsent(key, copyOf(entry)) != null) {
			throw new DuplicateEntryException(key);
		}
		policyReleaseWrites.incrementAndGet();
	}

	@Override
	public boolean recordPolicyReleaseServed(String policyStoreId, String bundleHash, String policyStoreVersion,
			long servedAtMs) {
		TracePolicyReleaseEntry updated = policyReleasesByKey.computeIfPresent(
				traceKeys.policyReleaseKey(policyStoreId, bundleHash), (key, current) -> {
					TracePolicyReleaseEntry next = copyOf(current);
					if (!PolicyReleaseServed.apply(next, policyStoreVersion, servedAtMs)) {
						return current;
					}
					policyReleaseWrites.incrementAndGet();
					return next;
				});
		return updated != null;
	}

	@Override
	public List<TracePolicyReleaseEntry> findPolicyReleasesLastServedBefore(long cutoffMs, int limit) {
		return policyReleasesByKey.values().stream()
				.filter(r -> r.getLastServedAtMs() != null && r.getLastServedAtMs() < cutoffMs).limit(limit)
				.map(InMemoryTraceStore::copyOf).collect(Collectors.toList());
	}

	@Override
	public boolean removePolicyReleaseLastServedBefore(String policyStoreId, String bundleHash, long cutoffMs) {
		AtomicBoolean removed = new AtomicBoolean();
		policyReleasesByKey.computeIfPresent(traceKeys.policyReleaseKey(policyStoreId, bundleHash), (key, current) -> {
			if (current.getLastServedAtMs() != null && current.getLastServedAtMs() < cutoffMs) {
				removed.set(true);
				return null;
			}
			return current;
		});
		return removed.get();
	}

	/** @return how many policy release reads were made */
	public int getPolicyReleaseReads() {
		return policyReleaseReads.get();
	}

	/** @return how many policy release inserts and updates were made */
	public int getPolicyReleaseWrites() {
		return policyReleaseWrites.get();
	}

	private static TracePolicyReleaseEntry copyOf(TracePolicyReleaseEntry source) {
		TracePolicyReleaseEntry copy = new TracePolicyReleaseEntry();
		copy.setId(source.getId());
		copy.setPolicyStoreId(source.getPolicyStoreId());
		copy.setBundleHash(source.getBundleHash());
		copy.setPolicyStoreVersion(source.getPolicyStoreVersion());
		copy.setFirstServedAtMs(source.getFirstServedAtMs());
		copy.setLastServedAtMs(source.getLastServedAtMs());
		return copy;
	}

	@Override
	public List<TraceReceiptEntry> findPendingReceiptsOlderThan(long cutoffMs, int limit) {
		return receiptsByKey.values().stream()
				.filter(r -> r.getReceiptStateEnum() == TraceReceiptState.PENDING && r.getReceivedAtMs() < cutoffMs)
				.sorted(Comparator.comparingLong(TraceReceiptEntry::getReceivedAtMs)).limit(Math.max(0, limit))
				.map(InMemoryTraceStore::copyOf).collect(Collectors.toList());
	}

	// -- registries -----------------------------------------------------------------------------

	@Override
	public Optional<TraceChainEntry> findChain(ChainIdentity id) {
		return Optional.ofNullable(chainsByKey.get(traceKeys.chainKey(id))).map(InMemoryTraceStore::copyOf);
	}

	@Override
	public void insertChain(TraceChainEntry registration) throws DuplicateEntryException, TraceStorageException {
		ChainIdentity identity = new ChainIdentity(registration.getDomainId(), registration.getProducerId(),
				registration.getProducerInstanceId(), registration.getProducerChainId());
		String key = traceKeys.chainKey(identity);
		registration.setId(key);
		TraceChainEntry existing = chainsByKey.putIfAbsent(key, copyOf(registration));
		if (existing != null) {
			throw new DuplicateEntryException(key);
		}
	}

	@Override
	public List<TraceChainEntry> findChains(String domainId, String producerIdOrNull) {
		return chainsByKey.values().stream()
				.filter(c -> c.getDomainId().equals(domainId)
						&& (producerIdOrNull == null || c.getProducerId().equals(producerIdOrNull)))
				.map(InMemoryTraceStore::copyOf).collect(Collectors.toList());
	}

	@Override
	public Optional<TraceProducerKeyEntry> findProducerKey(String domainId, String producerId, String kid) {
		TraceProducerKeyEntry found = producerKeysByKey.get(traceKeys.producerKeyKey(domainId, producerId, kid));
		return Optional.ofNullable(found).map(InMemoryTraceStore::copyOf);
	}

	@Override
	public void insertProducerKey(TraceProducerKeyEntry key) throws DuplicateEntryException, TraceStorageException {
		String mapKey = traceKeys.producerKeyKey(key.getDomainId(), key.getProducerId(), key.getKid());
		key.setId(mapKey);
		TraceProducerKeyEntry existing = producerKeysByKey.putIfAbsent(mapKey, copyOf(key));
		if (existing != null) {
			throw new DuplicateEntryException(mapKey);
		}
	}

	@Override
	public boolean revokeProducerKey(String domainId, String producerId, String kid, long revokedAtMs)
			throws TraceStorageException {
		String key = traceKeys.producerKeyKey(domainId, producerId, kid);
		TraceProducerKeyEntry[] holder = new TraceProducerKeyEntry[1];
		producerKeysByKey.computeIfPresent(key, (k, existing) -> {
			// Idempotent: an already-revoked key keeps its original revokedAt.
			TraceProducerKeyEntry replacement = copyOf(existing);
			if (replacement.getRevokedAt() == null) {
				replacement.setRevokedAt(new Date(revokedAtMs));
			}
			holder[0] = replacement;
			return replacement;
		});
		return holder[0] != null;
	}

	@Override
	public List<TraceProducerKeyEntry> findProducerKeys(String domainId, String producerIdOrNull) {
		return producerKeysByKey.values().stream()
				.filter(k -> k.getDomainId().equals(domainId)
						&& (producerIdOrNull == null || k.getProducerId().equals(producerIdOrNull)))
				.map(InMemoryTraceStore::copyOf).collect(Collectors.toList());
	}

	// -- defensive copy helpers (design rule 4: immutability of evidence) -----------------------

	private static TraceReceiptEntry copyOf(TraceReceiptEntry source) {
		TraceReceiptEntry copy = new TraceReceiptEntry();
		copy.setDn(source.getDn());
		copy.setId(source.getId());
		copy.setDomainId(source.getDomainId());
		copy.setReceiptSeq(source.getReceiptSeq());
		copy.setReceivedAt(source.getReceivedAt());
		copy.setReceivedAtMs(source.getReceivedAtMs());
		copy.setProducerId(source.getProducerId());
		copy.setRecordId(source.getRecordId());
		copy.setRecordKey(source.getRecordKey());
		copy.setContentDigest(source.getContentDigest());
		copy.setPrevReceiptHash(source.getPrevReceiptHash());
		copy.setReceiptHash(source.getReceiptHash());
		copy.setReceiptState(source.getReceiptState());
		copy.setNodeId(source.getNodeId());
		copy.setCreationDate(source.getCreationDate());
		return copy;
	}

	private static TraceChainEntry copyOf(TraceChainEntry source) {
		TraceChainEntry copy = new TraceChainEntry();
		copy.setDn(source.getDn());
		copy.setId(source.getId());
		copy.setDomainId(source.getDomainId());
		copy.setProducerId(source.getProducerId());
		copy.setProducerInstanceId(source.getProducerInstanceId());
		copy.setProducerChainId(source.getProducerChainId());
		copy.setRegisteredBy(source.getRegisteredBy());
		copy.setGenesisKind(source.getGenesisKind());
		copy.setCreationDate(source.getCreationDate());
		return copy;
	}

	private static TraceProducerKeyEntry copyOf(TraceProducerKeyEntry source) {
		TraceProducerKeyEntry copy = new TraceProducerKeyEntry();
		copy.setDn(source.getDn());
		copy.setId(source.getId());
		copy.setDomainId(source.getDomainId());
		copy.setProducerId(source.getProducerId());
		copy.setKid(source.getKid());
		Map<String, String> jwk = source.getPublicKeyJwk();
		copy.setPublicKeyJwk(jwk == null ? null : new LinkedHashMap<>(jwk));
		List<String> kinds = source.getAuthorizedEventKinds();
		copy.setAuthorizedEventKinds(kinds == null ? null : new ArrayList<>(kinds));
		copy.setValidFrom(source.getValidFrom());
		copy.setValidUntil(source.getValidUntil());
		copy.setRevokedAt(source.getRevokedAt());
		copy.setRegisteredBy(source.getRegisteredBy());
		copy.setCreationDate(source.getCreationDate());
		return copy;
	}

}
