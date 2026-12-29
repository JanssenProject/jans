/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.trace.store;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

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

/**
 * The persistence contract shared by the ingestion, correlation and receipt-chain services
 * (design §5, §8, §9, §10, §13). {@link io.jans.lock.service.trace.store.TraceKeys} is the single
 * key function every implementation must use; {@code InMemoryTraceStore} (test sources)
 * and the ORM-backed store are both required to pass the same
 * {@code TraceStoreContractTest} suite.
 *
 * <p>Every {@code find*} method is domain-scoped both because the composite key already embeds the
 * domain and, for the "bare identifier" lookups that intentionally omit part
 * of the identity (producer, execution authority), by an explicit {@code domainId} filter — a
 * client of one evidence domain must never see another domain's rows.
 *
 * <p>A record whose content evidence retention removed ({@link StoredTraceRecord#isRemoved()}) stays a
 * row: every lookup by identity, bare record id, execution, execution authority, chain position and
 * receipt range, and {@link #countRecords}, still returns it. {@link #findRecordsByIndexKey},
 * {@link #findRecordsByPolicy} and {@link #findRecordsByToken} never return it, because the keys they
 * match on were removed with the content.
 *
 * @author Yuriy Movchan
 */
public interface TraceStore {

	/**
	 * {@link TraceStorageException#getReason()} value used when {@link #updateRecordFlags} loses a
	 * compare-and-swap race against the expected version. {@link io.jans.lock.service.trace.correlation.TraceCorrelationService} is the only
	 * caller that special-cases this reason for retry; any other reason keeps the pre-existing
	 * log-and-swallow behavior.
	 */
	String VERSION_CONFLICT_REASON = "version_conflict";

	// -- records ------------------------------------------------------------------------------

	/**
	 * @throws DuplicateEntryException if a record with the same {@link RecordIdentity} already
	 *                                  exists
	 * @throws TraceStorageException   on any other persistence failure
	 */
	void insertRecord(StoredTraceRecord stored) throws DuplicateEntryException, TraceStorageException;

	/**
	 * Replaces the three mutable correlation flags ({@code coverageGap}, {@code chainLinkFailure},
	 * {@code equivocation}) on the record identified by {@code id}, succeeding only if the record's
	 * currently stored version still equals {@code expectedVersion} (design §10); {@code late} is fixed at ingestion and is never changed here.
	 *
	 * @return {@code true} if a matching record was found and updated, {@code false} if no record
	 *         with this identity exists
	 * @throws TraceStorageException on a persistence failure, including a lost compare-and-swap
	 *                                race ({@link #VERSION_CONFLICT_REASON})
	 */
	boolean updateRecordFlags(RecordIdentity id, IngestionFlags flags, long expectedVersion)
			throws TraceStorageException;

	Optional<StoredTraceRecord> findRecord(RecordIdentity id);

	/**
	 * Bare-{@code record_id} lookup, ignoring {@code producer_id} — used to detect the
	 * {@code ambiguous_identifier} case (design §14).
	 */
	List<StoredTraceRecord> findRecordsByBareRecordId(String domainId, String recordId);

	/**
	 * @return records for the given execution, ordered by {@code receiptSequence} ascending
	 *         (stable), paged by {@code start}/{@code count}
	 */
	List<StoredTraceRecord> findRecordsByExecution(ExecutionIdentity exec, int start, int count);

	/**
	 * @return records of the given execution (same domain, same execution key) whose event kind equals
	 *         {@code eventKind}, ordered by {@code receiptSequence} ascending, at most {@code limit};
	 *         empty when {@code limit} is not positive or nothing matches
	 */
	List<StoredTraceRecord> findRecordsByExecutionAndKind(ExecutionIdentity exec, String eventKind, int limit);

	/**
	 * Batch form of {@link #findRecordsByExecutionAndKind}: for each distinct execution, its first
	 * {@code limitPerExecution} records of {@code eventKind}, in a bounded number of queries per chunk of
	 * executions. A producer with many records of one execution never hides the records of another
	 * execution.
	 *
	 * @return records keyed by execution, each list ordered by {@code receiptSequence} ascending with at
	 *         most {@code limitPerExecution} entries; an execution without records is absent (it never
	 *         maps to an empty list); never {@code null}; empty when {@code limitPerExecution} is not
	 *         positive
	 * @throws TraceStorageException on a persistence failure
	 */
	Map<ExecutionIdentity, List<StoredTraceRecord>> findRecordsByExecutionsAndKind(
			Collection<ExecutionIdentity> executions, String eventKind, int limitPerExecution);

	/**
	 * Bare-{@code trace_execution_id} lookup, ignoring {@code execution_authority} — distinct
	 * authorities that have used this execution id in the domain (design §14).
	 */
	List<String> findExecutionAuthorities(String domainId, String traceExecutionId);

	/**
	 * @return every record at this chain position; more than one row is an equivocation, not an
	 *         error
	 */
	List<StoredTraceRecord> findRecordsByChainPosition(ChainPosition position);

	/**
	 * Reads existing records by identity, in one round trip per chunk of identities.
	 *
	 * @return found records keyed by identity, in the order of the first occurrence of each
	 *         identity in {@code identities}; missing identities are absent; never {@code null}
	 * @throws TraceStorageException on a persistence failure
	 */
	Map<RecordIdentity, StoredTraceRecord> findRecords(Collection<RecordIdentity> identities);

	/**
	 * Reads the records at each chain position, in one round trip per chunk of positions. Several
	 * records at one position are an equivocation, not an error, and are all returned.
	 *
	 * @return records keyed by position, each list ordered by {@code receiptSequence} ascending; a
	 *         position without records is absent from the map (it never maps to an empty list);
	 *         never {@code null}
	 * @throws TraceStorageException on a persistence failure
	 */
	Map<ChainPosition, List<StoredTraceRecord>> findRecordsByChainPositions(Collection<ChainPosition> positions);

	List<StoredTraceRecord> findRecordsByToken(String domainId, TokenRef token);

	/**
	 * Keyset page over the {@code jansTraceIdxKeys} column.
	 *
	 * @param indexKey a {@code sess}, {@code init} or {@code res} key from {@link TraceKeys}, already
	 *                 domain-scoped
	 * @param fromSecInclusive lower bound of {@code signed_at}, in seconds, inclusive
	 * @param toSecExclusive upper bound of {@code signed_at}, in seconds, exclusive
	 * @param after the position of the last row of the previous page, or {@code null} for the first
	 *              page; only rows strictly after it in {@code (signed_at, record key)} order are returned
	 * @return at most {@code limit} records of the domain whose index key column holds {@code indexKey}
	 *         and whose {@code signed_at} lies in {@code [from, to)}, ordered by {@code signed_at}
	 *         ascending and, for equal values, by record key ascending; empty when {@code limit} is
	 *         not positive
	 * @throws TraceStorageException on a persistence failure
	 */
	List<StoredTraceRecord> findRecordsByIndexKey(String domainId, String indexKey, long fromSecInclusive,
			long toSecExclusive, IndexPosition after, int limit);

	/**
	 * @return records in the domain whose indexed {@code trace.policy} release matches
	 *         {@code query}, ordered by {@code receiptSequence} ascending, paged by
	 *         {@code start}/{@code count}
	 */
	List<StoredTraceRecord> findRecordsByPolicy(String domainId, PolicyRecordQuery query, int start, int count);

	/**
	 * @return records of the domain with {@code afterExclusive < receiptSequence <= upToInclusive},
	 *         ascending by {@code receiptSequence}, at most {@code limit}; empty when {@code limit} is
	 *         not positive or the range is empty
	 * @throws TraceStorageException on a persistence failure
	 */
	List<StoredTraceRecord> findRecordsByReceiptRange(String domainId, long afterExclusive, long upToInclusive,
			int limit);

	long countRecords(String domainId);

	// -- evidence retention ---------------------------------------------------------------------

	/**
	 * The retention scan, across every evidence domain like {@link #findPendingReceiptsOlderThan}: record
	 * rows that still hold content and were received strictly before {@code cutoffMs} (a record received
	 * exactly at {@code cutoffMs} is excluded). A tombstone is never returned. Reads no record content.
	 *
	 * <p>The order is total and stable: by the time Lock received the record, then by record key (lowercase
	 * hex). {@code after} is a keyset cursor in that order, so a caller pages through the rows, also
	 * through a group of rows that share one millisecond, and a row it has already attempted, removed or
	 * not, is never returned again.
	 *
	 * @param after the last candidate of the previous page, or {@code null} to start at the oldest row;
	 *        only its record key and scan key are used
	 * @return at most {@code limit} candidates that sort strictly after {@code after}, oldest first; empty
	 *         when {@code limit} is not positive
	 * @throws TraceStorageException on a persistence failure
	 */
	List<RetentionCandidate> findRecordsForRetention(long cutoffMs, RetentionCandidate after, int limit);

	/**
	 * Turns one record row into a tombstone by compare-and-swap: re-reads the row and, only while it still
	 * holds content received strictly before {@code cutoffMs}, removes the assertion text, the token keys,
	 * the index keys, the policy columns and the retention scan key, and sets the removal time. Every other
	 * column, including the correlation flags, is kept. A lost compare-and-swap (for example against
	 * {@link #updateRecordFlags}) is re-read and re-evaluated, so a concurrent change is never lost.
	 *
	 * @param recordKey   the record key ({@link TraceKeys#recordKey}) of a {@link RetentionCandidate}
	 * @param removedAtMs the removal time to store, epoch milliseconds
	 * @return {@link RetentionOutcome#REMOVED}, {@link RetentionOutcome#ALREADY_REMOVED},
	 *         {@link RetentionOutcome#NOT_DUE} or {@link RetentionOutcome#NOT_FOUND}
	 * @throws TraceStorageException on a persistence failure, including exhausted compare-and-swap retries
	 */
	RetentionOutcome removeRecordContent(String recordKey, long cutoffMs, long removedAtMs)
			throws TraceStorageException;

	// -- receipts -------------------------------------------------------------------------------

	/**
	 * Inserts a receipt-chain position allocation claim. The caller sets only the business fields
	 * ({@code domainId}, {@code receiptSeq}, {@code receivedAt(Ms)}, {@code producerId},
	 * {@code recordId}, {@code recordKey}, {@code contentDigest}, {@code prevReceiptHash},
	 * {@code receiptHash}, {@code receiptState}, {@code nodeId}); the store computes and sets
	 * {@code id}/{@code dn} from {@link TraceKeys}.
	 *
	 * @throws DuplicateEntryException if a receipt already exists at this
	 *                                  {@code (domainId, receiptSequence)} (another node claimed the sequence)
	 * @throws TraceStorageException   on any other persistence failure
	 */
	void insertReceipt(TraceReceiptEntry row) throws DuplicateEntryException, TraceStorageException;

	/**
	 * @return {@code true} when {@link #insertIngestBatch} is atomic on this store (SQL with the ORM
	 *         atomic batch); callers use the per-record path otherwise
	 */
	boolean isAtomicIngestSupported();

	/**
	 * Stores the receipt rows and the record rows in ONE transaction: either every row is stored or
	 * none is. Receipts are stored in the state they carry (the batch path passes {@code COMMITTED});
	 * the store does not rewrite it. As in {@link #insertReceipt}, the caller sets only the business
	 * fields of each receipt and the store sets {@code id}/{@code dn}. Empty lists are a no-op.
	 *
	 * @throws DuplicateEntryException      a receipt position or a record identity already exists,
	 *                                       or appears twice in the batch; nothing is stored
	 * @throws TraceStorageException        any other failure, including a batch above the store's
	 *                                       size limit; nothing is stored
	 * @throws UnsupportedOperationException when {@link #isAtomicIngestSupported()} is {@code false}
	 */
	void insertIngestBatch(List<TraceReceiptEntry> receipts, List<StoredTraceRecord> records)
			throws DuplicateEntryException, TraceStorageException;

	/**
	 * Moves a receipt out of {@code PENDING} by compare-and-swap (design §9): reads the row, checks its
	 * state and writes {@code target} only while the row is still {@code PENDING}. {@code COMMITTED}
	 * and {@code VOID} are terminal; a lost compare-and-swap is re-read and re-evaluated, so a
	 * terminal state is never overwritten.
	 *
	 * @param target {@code COMMITTED} or {@code VOID}
	 * @return {@link ReceiptSettlement#SETTLED}, {@link ReceiptSettlement#ALREADY_SETTLED} (the same
	 *         state is already stored), {@link ReceiptSettlement#CONFLICT} (the other terminal state
	 *         is stored) or {@link ReceiptSettlement#NOT_FOUND}
	 * @throws IllegalArgumentException if {@code target} is {@code PENDING}
	 * @throws TraceStorageException    on a persistence failure, including exhausted compare-and-swap
	 *                                   retries
	 */
	ReceiptSettlement settleReceipt(String domainId, long receiptSequence, TraceReceiptState target)
			throws TraceStorageException;

	/**
	 * @return the receipt with the highest {@code receiptSequence} in the domain, in any state
	 *
	 */
	Optional<ReceiptHead> findReceiptHead(String domainId);

	/**
	 * @return the lowest {@code PENDING} receipt sequence of the domain that is {@code <= upToInclusive}
	 * @throws TraceStorageException on a persistence failure
	 */
	OptionalLong findLowestPendingReceiptSequence(String domainId, long upToInclusive);

	Optional<TraceReceiptEntry> findReceipt(String domainId, long receiptSequence);

	/**
	 * @return the domain's receipts at the given sequences, in one lookup; sequences without a
	 *         receipt are absent from the result
	 */
	List<TraceReceiptEntry> findReceipts(String domainId, Collection<Long> receiptSequences);

	// -- policy store releases (shared by every node, not domain-scoped) ------------------------

	Optional<TracePolicyReleaseEntry> findPolicyRelease(String policyStoreId, String bundleHash);

	/**
	 * Stores a release first seen by this node; the entry's id and DN are derived here.
	 *
	 * @throws DuplicateEntryException another node stored it first
	 */
	void insertPolicyRelease(TracePolicyReleaseEntry entry) throws DuplicateEntryException, TraceStorageException;

	/**
	 * Records that a node served the release at {@code servedAtMs}: the last-served time only moves
	 * forward (and the version with it), the first-served time only moves back. Concurrent callers
	 * keep the maximum and the minimum.
	 *
	 * @return {@code false} when no such release is stored
	 */
	boolean recordPolicyReleaseServed(String policyStoreId, String bundleHash, String policyStoreVersion,
			long servedAtMs) throws TraceStorageException;

	/** @return up to {@code limit} releases whose last-served time is before {@code cutoffMs} */
	List<TracePolicyReleaseEntry> findPolicyReleasesLastServedBefore(long cutoffMs, int limit);

	/**
	 * Deletes the release only if its last-served time is still before {@code cutoffMs}, in one
	 * conditional delete, so a release another node refreshed meanwhile is kept.
	 *
	 * @return {@code true} when a row was deleted; {@code false} when it was refreshed or is
	 *         already gone
	 */
	boolean removePolicyReleaseLastServedBefore(String policyStoreId, String bundleHash, long cutoffMs)
			throws TraceStorageException;

	/**
	 * @return {@code PENDING} receipts received strictly before {@code cutoffMs} (a receipt
	 *         received exactly at {@code cutoffMs} is excluded), across every domain, oldest
	 *         first by {@code receivedAtMs}, limited to {@code limit} rows — feeds
	 *         {@code TraceReceiptRepairTimer}
	 */
	List<TraceReceiptEntry> findPendingReceiptsOlderThan(long cutoffMs, int limit);

	// -- registries -----------------------------------------------------------------------------

	Optional<TraceChainEntry> findChain(ChainIdentity id);

	/**
	 * Registers a producer chain. The caller sets only the business fields ({@code domainId},
	 * {@code producerId}, {@code producerInstanceId}, {@code producerChainId},
	 * {@code registeredBy}, {@code creationDate}); the store computes and sets {@code id}/
	 * {@code dn} from {@link TraceKeys}.
	 *
	 * @throws DuplicateEntryException if this chain is already registered (admin:
	 *                                  {@code chain_already_exists})
	 * @throws TraceStorageException   on any other persistence failure
	 */
	void insertChain(TraceChainEntry registration) throws DuplicateEntryException, TraceStorageException;

	/**
	 * @param producerIdOrNull restricts the result to one producer, or {@code null} for all
	 *                          producers in the domain
	 */
	List<TraceChainEntry> findChains(String domainId, String producerIdOrNull);

	Optional<TraceProducerKeyEntry> findProducerKey(String domainId, String producerId, String kid);

	/**
	 * Registers a producer key. The caller sets only the business fields ({@code domainId},
	 * {@code producerId}, {@code kid}, {@code publicKeyJwk}, {@code validFrom}, {@code validUntil},
	 * {@code registeredBy}, {@code creationDate}); the store computes and sets {@code id}/
	 * {@code dn} from {@link TraceKeys}.
	 *
	 * @throws DuplicateEntryException if this {@code (domainId, producerId, kid)} is already
	 *                                  registered (admin: {@code key_already_exists})
	 * @throws TraceStorageException   on any other persistence failure
	 */
	void insertProducerKey(TraceProducerKeyEntry key) throws DuplicateEntryException, TraceStorageException;

	/**
	 * Idempotent: revoking an already-revoked key succeeds without changing its
	 * {@code revokedAt}.
	 *
	 * @return {@code true} if a matching key was found (whether or not it was already revoked),
	 *         {@code false} if no such key exists
	 * @throws TraceStorageException on a persistence failure
	 */
	boolean revokeProducerKey(String domainId, String producerId, String kid, long revokedAtMs)
			throws TraceStorageException;

	/**
	 * @param producerIdOrNull restricts the result to one producer, or {@code null} for all
	 *                          producers in the domain
	 */
	List<TraceProducerKeyEntry> findProducerKeys(String domainId, String producerIdOrNull);

}
