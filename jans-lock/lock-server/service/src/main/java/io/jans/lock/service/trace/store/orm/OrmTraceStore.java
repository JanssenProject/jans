/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.trace.store.orm;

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
import java.util.stream.Collectors;

import org.slf4j.Logger;

import io.jans.lock.model.config.BaseDnConfiguration;
import io.jans.lock.model.config.StaticConfiguration;
import io.jans.lock.model.trace.entity.TraceChainEntry;
import io.jans.lock.model.trace.entity.TracePolicyReleaseEntry;
import io.jans.lock.model.trace.entity.TraceProducerKeyEntry;
import io.jans.lock.model.trace.entity.TraceReceiptEntry;
import io.jans.lock.model.trace.entity.TraceReceiptState;
import io.jans.lock.model.trace.entity.TraceRecordEntry;
import io.jans.lock.model.trace.entity.TraceRecordRetentionEntry;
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
import io.jans.lock.service.trace.store.PolicyReleaseServed;
import io.jans.lock.service.trace.store.TraceKeys;
import io.jans.lock.service.trace.store.TraceStore;
import io.jans.orm.PersistenceEntryManager;
import io.jans.orm.exception.BasePersistenceException;
import io.jans.orm.exception.EntryPersistenceException;
import io.jans.orm.exception.VersionMismatchException;
import io.jans.orm.model.PagedResult;
import io.jans.orm.model.SortOrder;
import io.jans.orm.search.filter.Filter;
import io.jans.orm.sql.operation.SqlOperationService;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Production {@link TraceStore} over jans-orm's {@link PersistenceEntryManager} (design §5 step 8, §12, §13). Duplicate detection is backend-agnostic: a {@code contains(dn)}
 * pre-check, then a re-probe of {@code contains(dn)} after any {@code EntryPersistenceException}
 * from {@code persist} — SQL backends never throw a {@code DuplicateEntryException} in the cause
 * chain, so that type is never inspected here.
 *
 * @author Yuriy Movchan
 */
@ApplicationScoped
public class OrmTraceStore implements TraceStore {

	private static final String ATTR_ID = "jansId";
	private static final String ATTR_DOMAIN_ID = "jansTraceDomainId";
	private static final String ATTR_RECORD_ID = "jansTraceRecordId";
	private static final String ATTR_EXEC_KEY = "jansTraceExecKey";
	private static final String ATTR_EVENT_KIND = "jansTraceEventKind";
	private static final String ATTR_EXEC_ID = "jansTraceExecId";
	private static final String ATTR_EXEC_AUTHORITY = "jansTraceExecAuthority";
	private static final String ATTR_CHAIN_POS_KEY = "jansTraceChainPosKey";
	private static final String ATTR_TOKEN_KEYS = "jansTraceTokenKeys";
	private static final String ATTR_INDEX_KEYS = "jansTraceIdxKeys";
	private static final String ATTR_SIGNED_AT = "jansTraceSignedAt";
	private static final String ATTR_RECEIPT_SEQ = "jansTraceReceiptSeq";

	private static final int RECEIPT_LOOKUP_BATCH = 100;

	static final int CHAIN_POSITION_LOOKUP_BATCH = 100;

	static final int EXECUTION_LOOKUP_BATCH = 50;

	/** Rows (receipts plus records) one {@code insertIngestBatch} may write: the ORM batch guard. */
	public static final int MAX_INGEST_BATCH_ROWS = SqlOperationService.MAX_BATCH_INSERT_SIZE;

	private static final int POLICY_SCAN_BATCH = 100;

	static final int PENDING_SCAN_BATCH = 32;
	private static final String ATTR_RECEIPT_HASH = "jansTraceReceiptHash";
	private static final String ATTR_RECEIPT_STATE = "jansTraceReceiptState";
	private static final String ATTR_RECEIVED_AT_MS = "jansTraceReceivedAtMs";
	private static final String ATTR_PRODUCER_ID = "jansTraceProducerId";
	private static final String ATTR_POLICY_STORE_ID = "jansTracePolicyStoreId";
	private static final String ATTR_POLICY_STORE_VERSION = "jansTracePolicyStoreVersion";
	private static final String ATTR_BUNDLE_HASH = "jansTraceBundleHash";
	private static final String ATTR_LAST_SERVED_AT_MS = "jansTraceLastServedAtMs";
	private static final String ATTR_RETENTION_KEY_MS = "jansTraceRetentionKeyMs";

	/** The retention scan reads no record content. */
	private static final String[] RETENTION_SCAN_ATTRIBUTES = { ATTR_ID, ATTR_DOMAIN_ID, ATTR_RETENTION_KEY_MS };

	/**
	 * Bound on {@code settleReceipt}/{@code revokeProducerKey}'s internal, caller-invisible
	 * compare-and-swap retry: unlike {@code updateRecordFlags}, neither method
	 * has a multi-step "plan then insert" gap a caller needs to recover from, so a losing CAS here is
	 * always safe to retry with a fresh read and the same idempotent recomputation, fully inside this
	 * class.
	 */
	private static final int INTERNAL_CAS_RETRY_LIMIT = 3;

	@Inject
	private Logger log;

	@Inject
	private PersistenceEntryManager persistenceEntryManager;

	@Inject
	private StaticConfiguration staticConfiguration;

	@Inject
	private TraceKeys traceKeys;

	@PostConstruct
	public void init() {
		BaseDnConfiguration baseDnConfiguration = staticConfiguration.getBaseDn();
		String trace = baseDnConfiguration == null ? null : baseDnConfiguration.getTrace();
		log.debug("TRACE ORM store resolved base DN: {}", trace);
	}

	private String baseDn() {
		BaseDnConfiguration baseDnConfiguration = staticConfiguration.getBaseDn();
		String trace = baseDnConfiguration == null ? null : baseDnConfiguration.getTrace();
		if (trace == null || trace.isEmpty()) {
			throw new IllegalStateException(
					"TRACE base DN is not configured; set base-dn.trace in static-conf.json");
		}
		return trace;
	}

	private String recordsBase() {
		return "ou=records," + baseDn();
	}

	private String receiptsBase() {
		return "ou=receipts," + baseDn();
	}

	private String chainsBase() {
		return "ou=chains," + baseDn();
	}

	private String keysBase() {
		return "ou=keys," + baseDn();
	}

	private String policyReleasesBase() {
		return "ou=policyReleases," + baseDn();
	}

	// -- duplicate-safe insert -------------------------------------------

	/*
	 * On SQL the unique key decides, so there is no read before the insert: a duplicate is reported as an
	 * ORM DuplicateEntryException cause. Other backends can overwrite an existing entry on insert
	 * (Couchbase upsert, Spanner insert-or-update), so they keep the read before the insert. A failed
	 * insert without the duplicate cause re-checks the DN to tell a duplicate from a storage error.
	 */
	private <T> void duplicateSafeInsert(String dn, Class<T> entityClass, T entity, String key)
			throws DuplicateEntryException, TraceStorageException {
		boolean insertRejectsDuplicates = PersistenceEntryManager.PERSITENCE_TYPES.sql.name()
				.equals(persistenceEntryManager.getPersistenceType(dn));
		if (!insertRejectsDuplicates && persistenceEntryManager.contains(dn, entityClass)) {
			throw new DuplicateEntryException(key);
		}
		try {
			persistenceEntryManager.persist(entity);
		} catch (EntryPersistenceException e) {
			if ((e.getCause() instanceof io.jans.orm.exception.operation.DuplicateEntryException)
					|| persistenceEntryManager.contains(dn, entityClass)) {
				throw new DuplicateEntryException(key, "Entry already exists: " + key, e);
			}
			throw new TraceStorageException("persist_failed",
					"Failed to persist " + entityClass.getSimpleName() + " " + key, e);
		}
	}

	// -- records ------------------------------------------------------------------------------

	@Override
	public void insertRecord(StoredTraceRecord stored) throws DuplicateEntryException, TraceStorageException {
		String key = traceKeys.recordKey(stored.getIdentity());
		String dn = TraceKeys.recordDn(baseDn(), key);
		TraceRecordEntry entity = TraceEntityMapper.toEntity(stored, dn, traceKeys);
		duplicateSafeInsert(dn, TraceRecordEntry.class, entity, key);
	}

	@Override
	public boolean updateRecordFlags(RecordIdentity id, IngestionFlags flags, long expectedVersion)
			throws TraceStorageException {
		String key = traceKeys.recordKey(id);
		String dn = TraceKeys.recordDn(baseDn(), key);
		if (!persistenceEntryManager.contains(dn, TraceRecordEntry.class)) {
			return false;
		}
		TraceRecordEntry entity;
		try {
			entity = persistenceEntryManager.find(dn, TraceRecordEntry.class, null);
		} catch (EntryPersistenceException e) {
			log.debug("TRACE record {} disappeared before flag update", key);
			return false;
		}
		entity.setCoverageGap(flags.isCoverageGap());
		entity.setChainLinkFailure(flags.isChainLinkFailure());
		entity.setEquivocation(flags.isEquivocation());
		// jansTraceLate is fixed at ingestion (design §10); never overwritten here.
		entity.setVersion(expectedVersion);
		try {
			persistenceEntryManager.updateWithVersion(entity);
		} catch (VersionMismatchException e) {
			throw new TraceStorageException(TraceStore.VERSION_CONFLICT_REASON,
					"Version conflict updating record flags for " + key, e);
		} catch (EntryPersistenceException e) {
			log.debug("TRACE record {} disappeared before flag update", key);
			return false;
		}
		return true;
	}

	@Override
	public Optional<StoredTraceRecord> findRecord(RecordIdentity id) {
		String key = traceKeys.recordKey(id);
		String dn = TraceKeys.recordDn(baseDn(), key);
		if (!persistenceEntryManager.contains(dn, TraceRecordEntry.class)) {
			return Optional.empty();
		}
		TraceRecordEntry entity;
		try {
			entity = persistenceEntryManager.find(dn, TraceRecordEntry.class, null);
		} catch (EntryPersistenceException e) {
			log.debug("TRACE record {} disappeared before read", key);
			return Optional.empty();
		}
		if (!id.getDomainId().equals(entity.getDomainId())) {
			// Defense in depth: the key already embeds the domain, so this
			// should never happen, but a client of one domain must never see another's row.
			log.debug("TRACE record {} domain mismatch: expected {}", key, id.getDomainId());
			return Optional.empty();
		}
		return Optional.of(TraceEntityMapper.toStoredTraceRecord(entity));
	}

	@Override
	public List<StoredTraceRecord> findRecordsByBareRecordId(String domainId, String recordId) {
		Filter filter = Filter.createANDFilter(Filter.createEqualityFilter(ATTR_DOMAIN_ID, domainId),
				Filter.createEqualityFilter(ATTR_RECORD_ID, recordId));
		return toStoredList(domainId, persistenceEntryManager.findEntries(recordsBase(), TraceRecordEntry.class, filter));
	}

	@Override
	public List<StoredTraceRecord> findRecordsByExecution(ExecutionIdentity exec, int start, int count) {
		if (count <= 0) {
			return Collections.emptyList();
		}
		String key = traceKeys.executionKey(exec);
		Filter filter = Filter.createANDFilter(Filter.createEqualityFilter(ATTR_DOMAIN_ID, exec.getDomainId()),
				Filter.createEqualityFilter(ATTR_EXEC_KEY, key));
		PagedResult<TraceRecordEntry> paged = persistenceEntryManager.findPagedEntries(recordsBase(),
				TraceRecordEntry.class, filter, null, ATTR_RECEIPT_SEQ, SortOrder.ASCENDING, Math.max(0, start), count,
				count);
		return toStoredList(exec.getDomainId(), paged.getEntries());
	}

	@Override
	public List<StoredTraceRecord> findRecordsByExecutionAndKind(ExecutionIdentity exec, String eventKind, int limit) {
		if (limit <= 0) {
			return Collections.emptyList();
		}
		String key = traceKeys.executionKey(exec);
		Filter filter = Filter.createANDFilter(Filter.createEqualityFilter(ATTR_DOMAIN_ID, exec.getDomainId()),
				Filter.createEqualityFilter(ATTR_EXEC_KEY, key), Filter.createEqualityFilter(ATTR_EVENT_KIND, eventKind));
		List<TraceRecordEntry> entries;
		try {
			entries = persistenceEntryManager.findEntries(recordsBase(), TraceRecordEntry.class, filter, null,
					ATTR_RECEIPT_SEQ, SortOrder.ASCENDING, 0, limit, limit);
		} catch (BasePersistenceException e) {
			throw new TraceStorageException("read_failed", "Failed to read " + eventKind + " records of an execution", e);
		}
		return toStoredList(exec.getDomainId(), entries);
	}

	/*
	 * One OR query over the indexed execution key per chunk, sorted by receipt sequence and capped at
	 * chunk size * limitPerExecution rows. The cap is a prefix of the global order, so an execution with
	 * limitPerExecution rows in it has its true first rows. If the cap is hit, only the executions with
	 * fewer rows are read again, one bounded query each: the rows of one execution cannot hide another.
	 * The exact execution identity of each row decides where it belongs, which drops rows matched for
	 * another spelling of the domain by a case-insensitive collation.
	 */
	@Override
	public Map<ExecutionIdentity, List<StoredTraceRecord>> findRecordsByExecutionsAndKind(
			Collection<ExecutionIdentity> executions, String eventKind, int limitPerExecution) {
		Map<ExecutionIdentity, List<StoredTraceRecord>> result = new LinkedHashMap<>();
		if (limitPerExecution <= 0) {
			return result;
		}
		List<ExecutionIdentity> distinct = new ArrayList<>(new LinkedHashSet<>(executions));
		for (int from = 0; from < distinct.size(); from += EXECUTION_LOOKUP_BATCH) {
			List<ExecutionIdentity> chunk = distinct.subList(from,
					Math.min(distinct.size(), from + EXECUTION_LOOKUP_BATCH));
			Set<ExecutionIdentity> requested = new LinkedHashSet<>(chunk);
			List<Filter> keyFilters = chunk.stream()
					.map(exec -> Filter.createEqualityFilter(ATTR_EXEC_KEY, traceKeys.executionKey(exec)))
					.collect(Collectors.toList());
			Filter filter = Filter.createANDFilter(Filter.createORFilter(keyFilters),
					Filter.createEqualityFilter(ATTR_EVENT_KIND, eventKind));
			int cap = chunk.size() * limitPerExecution;
			List<TraceRecordEntry> entities;
			try {
				entities = persistenceEntryManager.findEntries(recordsBase(), TraceRecordEntry.class, filter, null,
						ATTR_RECEIPT_SEQ, SortOrder.ASCENDING, 0, cap, cap);
			} catch (BasePersistenceException e) {
				throw new TraceStorageException("read_failed",
						"Failed to read bootstraps of " + chunk.size() + " executions", e);
			}
			Map<ExecutionIdentity, List<StoredTraceRecord>> found = new LinkedHashMap<>();
			for (TraceRecordEntry entity : entities) {
				StoredTraceRecord stored = TraceEntityMapper.toStoredTraceRecord(entity);
				if (requested.contains(stored.getExecution())) {
					List<StoredTraceRecord> list = found.computeIfAbsent(stored.getExecution(),
							e -> new ArrayList<>());
					if (list.size() < limitPerExecution) {
						list.add(stored);
					}
				}
			}
			if (entities.size() >= cap) {
				for (ExecutionIdentity exec : chunk) {
					List<StoredTraceRecord> list = found.get(exec);
					if (list == null || list.size() < limitPerExecution) {
						List<StoredTraceRecord> exact = findRecordsByExecutionAndKind(exec, eventKind,
								limitPerExecution);
						if (exact.isEmpty()) {
							found.remove(exec);
						} else {
							found.put(exec, exact);
						}
					}
				}
			}
			result.putAll(found);
		}
		return result;
	}

	@Override
	public List<String> findExecutionAuthorities(String domainId, String traceExecutionId) {
		Filter filter = Filter.createANDFilter(Filter.createEqualityFilter(ATTR_DOMAIN_ID, domainId),
				Filter.createEqualityFilter(ATTR_EXEC_ID, traceExecutionId));
		List<TraceRecordEntry> entities = persistenceEntryManager.findEntries(recordsBase(), TraceRecordEntry.class,
				filter, new String[] { ATTR_EXEC_AUTHORITY, ATTR_DOMAIN_ID });
		Set<String> distinct = new LinkedHashSet<>();
		for (TraceRecordEntry entity : entities) {
			if (entity.getExecAuthority() != null && domainId.equals(entity.getDomainId())) {
				distinct.add(entity.getExecAuthority());
			}
		}
		return new ArrayList<>(distinct);
	}

	@Override
	public List<StoredTraceRecord> findRecordsByChainPosition(ChainPosition position) {
		String key = traceKeys.chainPositionKey(position);
		Filter filter = Filter.createANDFilter(
				Filter.createEqualityFilter(ATTR_DOMAIN_ID, position.getChainIdentity().getDomainId()),
				Filter.createEqualityFilter(ATTR_CHAIN_POS_KEY, key));
		return toStoredList(position.getChainIdentity().getDomainId(), persistenceEntryManager.findEntries(recordsBase(), TraceRecordEntry.class, filter));
	}

	@Override
	public Map<RecordIdentity, StoredTraceRecord> findRecords(Collection<RecordIdentity> identities) {
		Map<String, RecordIdentity> identitiesByDn = new LinkedHashMap<>();
		for (RecordIdentity identity : identities) {
			identitiesByDn.putIfAbsent(TraceKeys.recordDn(baseDn(), traceKeys.recordKey(identity)), identity);
		}
		if (identitiesByDn.isEmpty()) {
			return new LinkedHashMap<>();
		}
		Map<String, TraceRecordEntry> found;
		try {
			found = persistenceEntryManager.findByDns(TraceRecordEntry.class, identitiesByDn.keySet());
		} catch (BasePersistenceException e) {
			throw new TraceStorageException("read_failed", "Failed to read " + identitiesByDn.size() + " records", e);
		}
		Map<RecordIdentity, StoredTraceRecord> result = new LinkedHashMap<>();
		for (Map.Entry<String, RecordIdentity> entry : identitiesByDn.entrySet()) {
			TraceRecordEntry entity = found.get(entry.getKey());
			RecordIdentity identity = entry.getValue();
			if (entity != null && identity.getDomainId().equals(entity.getDomainId())) {
				result.put(identity, TraceEntityMapper.toStoredTraceRecord(entity));
			}
		}
		return result;
	}

	/*
	 * One OR query over the indexed chain position key per chunk. The key embeds the domain, so no
	 * domain filter is needed; the exact position derived from each row decides where it belongs,
	 * which also drops rows a case-insensitive collation matched for another spelling of the domain.
	 */
	@Override
	public Map<ChainPosition, List<StoredTraceRecord>> findRecordsByChainPositions(
			Collection<ChainPosition> positions) {
		List<ChainPosition> distinct = new ArrayList<>(new LinkedHashSet<>(positions));
		Map<ChainPosition, List<StoredTraceRecord>> result = new LinkedHashMap<>();
		for (int from = 0; from < distinct.size(); from += CHAIN_POSITION_LOOKUP_BATCH) {
			List<ChainPosition> chunk = distinct.subList(from,
					Math.min(distinct.size(), from + CHAIN_POSITION_LOOKUP_BATCH));
			Set<ChainPosition> requested = new LinkedHashSet<>(chunk);
			List<Filter> keyFilters = chunk.stream()
					.map(position -> Filter.createEqualityFilter(ATTR_CHAIN_POS_KEY, traceKeys.chainPositionKey(position)))
					.collect(Collectors.toList());
			List<TraceRecordEntry> entities;
			try {
				entities = persistenceEntryManager.findEntries(recordsBase(), TraceRecordEntry.class,
						Filter.createORFilter(keyFilters));
			} catch (BasePersistenceException e) {
				throw new TraceStorageException("read_failed",
						"Failed to read records at " + chunk.size() + " chain positions", e);
			}
			for (TraceRecordEntry entity : entities) {
				StoredTraceRecord stored = TraceEntityMapper.toStoredTraceRecord(entity);
				if (requested.contains(stored.getChainPosition())) {
					result.computeIfAbsent(stored.getChainPosition(), p -> new ArrayList<>()).add(stored);
				}
			}
		}
		Comparator<StoredTraceRecord> byReceipt = Comparator.comparingLong(r -> r.getReceipt().getReceiptSequence());
		result.values().forEach(list -> list.sort(byReceipt));
		return result;
	}

	@Override
	public List<StoredTraceRecord> findRecordsByToken(String domainId, TokenRef token) {
		String key = traceKeys.tokenKey(domainId, token);
		Filter filter = Filter.createANDFilter(Filter.createEqualityFilter(ATTR_DOMAIN_ID, domainId),
				Filter.createEqualityFilter(ATTR_TOKEN_KEYS, key).multiValued());
		return toStoredList(domainId, persistenceEntryManager.findEntries(recordsBase(), TraceRecordEntry.class, filter));
	}

	/**
	 * Keyset page over {@code jansTraceIdxKeys}, in at most three bounded queries, none of which
	 * relies on a secondary sort of the ORM (the entity default sort, {@code jansTraceReceiptSeq}, is
	 * not the record key). Every query filters on the domain and on multi-valued equality of
	 * {@code indexKey}.
	 *
	 * <ol>
	 * <li>With {@code after}: the rows of {@code after.signedAt} whose {@code jansId} is greater than
	 * {@code after.recordKey}, sorted by {@code jansId}, at most {@code limit}.</li>
	 * <li>If the page is not full: the rows with {@code signed_at} in the rest of the window, sorted by
	 * {@code jansTraceSignedAt}, at most the remaining count. Rows before the last
	 * {@code signed_at} value of this read are complete groups and are ordered by record key in
	 * memory.</li>
	 * <li>If query 2 was full: the rows of its last {@code signed_at} value, sorted by
	 * {@code jansId}, at most the number of places left. Query 2 cuts that value in an arbitrary
	 * order, so only this query decides which of its rows enter the page.</li>
	 * </ol>
	 *
	 * Record keys are lowercase hex, so the database and Java agree on their order.
	 */
	@Override
	public List<StoredTraceRecord> findRecordsByIndexKey(String domainId, String indexKey, long fromSecInclusive,
			long toSecExclusive, IndexPosition after, int limit) {
		if (limit <= 0 || toSecExclusive <= fromSecInclusive) {
			return Collections.emptyList();
		}
		List<TraceRecordEntry> rows = new ArrayList<>();
		long windowStart = fromSecInclusive;
		if (after != null && after.getSignedAt() >= fromSecInclusive) {
			if (after.getSignedAt() >= toSecExclusive) {
				return Collections.emptyList();
			}
			Filter sameSecond = Filter.createANDFilter(indexFilter(domainId, indexKey),
					Filter.createEqualityFilter(ATTR_SIGNED_AT, after.getSignedAt()),
					Filter.createGreaterOrEqualFilter(ATTR_ID, after.getRecordKey()),
					Filter.createNOTFilter(Filter.createEqualityFilter(ATTR_ID, after.getRecordKey())));
			rows.addAll(indexRows(sameSecond, ATTR_ID, limit));
			windowStart = after.getSignedAt() + 1;
		}
		int remaining = limit - rows.size();
		if (remaining > 0 && windowStart < toSecExclusive) {
			Filter window = Filter.createANDFilter(indexFilter(domainId, indexKey),
					Filter.createGreaterOrEqualFilter(ATTR_SIGNED_AT, windowStart),
					Filter.createLessOrEqualFilter(ATTR_SIGNED_AT, toSecExclusive - 1));
			List<TraceRecordEntry> bySignedAt = indexRows(window, ATTR_SIGNED_AT, remaining);
			if (bySignedAt.size() < remaining) {
				rows.addAll(sortByKey(bySignedAt));
			} else {
				Long lastSignedAt = bySignedAt.get(bySignedAt.size() - 1).getSignedAt();
				List<TraceRecordEntry> complete = new ArrayList<>(bySignedAt);
				complete.removeIf(row -> Objects.equals(lastSignedAt, row.getSignedAt()));
				rows.addAll(sortByKey(complete));
				Filter lastGroup = Filter.createANDFilter(indexFilter(domainId, indexKey),
						Filter.createEqualityFilter(ATTR_SIGNED_AT, lastSignedAt));
				rows.addAll(indexRows(lastGroup, ATTR_ID, remaining - complete.size()));
			}
		}
		return toStoredList(domainId, rows);
	}

	private static Filter indexFilter(String domainId, String indexKey) {
		return Filter.createANDFilter(Filter.createEqualityFilter(ATTR_DOMAIN_ID, domainId),
				Filter.createEqualityFilter(ATTR_INDEX_KEYS, indexKey).multiValued());
	}

	private List<TraceRecordEntry> indexRows(Filter filter, String sortBy, int limit) {
		try {
			return persistenceEntryManager.findEntries(recordsBase(), TraceRecordEntry.class, filter, null, sortBy,
					SortOrder.ASCENDING, 0, limit, limit);
		} catch (BasePersistenceException e) {
			throw new TraceStorageException("read_failed", "Failed to read records by index key", e);
		}
	}

	private static List<TraceRecordEntry> sortByKey(List<TraceRecordEntry> rows) {
		List<TraceRecordEntry> sorted = new ArrayList<>(rows);
		sorted.sort(Comparator.comparingLong((TraceRecordEntry row) -> row.getSignedAt() == null ? 0L : row.getSignedAt())
				.thenComparing(TraceRecordEntry::getId));
		return sorted;
	}

	/*
	 * A case-insensitive collation can match rows of a domain id spelled differently, and the limit
	 * applies before toStoredList drops them, so the scan goes on until the exact domain fills the
	 * page. The domain has at most one record per receipt sequence. When a full batch ends on a
	 * sequence without an exact-domain row, the limit may have cut that row, so that sequence is
	 * read on its own.
	 */
	@Override
	public List<StoredTraceRecord> findRecordsByReceiptRange(String domainId, long afterExclusive, long upToInclusive,
			int limit) {
		if (limit <= 0 || afterExclusive >= upToInclusive) {
			return Collections.emptyList();
		}
		Filter domain = Filter.createEqualityFilter(ATTR_DOMAIN_ID, domainId);
		List<StoredTraceRecord> result = new ArrayList<>();
		long lower = afterExclusive + 1;
		try {
			while (result.size() < limit) {
				int batch = limit - result.size();
				Filter range = Filter.createANDFilter(domain, Filter.createGreaterOrEqualFilter(ATTR_RECEIPT_SEQ, lower),
						Filter.createLessOrEqualFilter(ATTR_RECEIPT_SEQ, upToInclusive));
				List<TraceRecordEntry> entries = persistenceEntryManager.findEntries(recordsBase(),
						TraceRecordEntry.class, range, null, ATTR_RECEIPT_SEQ, SortOrder.ASCENDING, 0, batch, batch);
				result.addAll(toStoredList(domainId, entries));
				if (entries.size() < batch) {
					break;
				}
				long boundary = entries.get(entries.size() - 1).getReceiptSeq();
				boolean boundaryRead = entries.stream()
						.anyMatch(entry -> entry.getReceiptSeq() == boundary && domainId.equals(entry.getDomainId()));
				if (!boundaryRead) {
					Filter group = Filter.createANDFilter(domain, Filter.createEqualityFilter(ATTR_RECEIPT_SEQ, boundary));
					result.addAll(toStoredList(domainId,
							persistenceEntryManager.findEntries(recordsBase(), TraceRecordEntry.class, group)));
				}
				if (boundary >= upToInclusive) {
					break;
				}
				lower = boundary + 1;
			}
		} catch (BasePersistenceException e) {
			throw new TraceStorageException("read_failed", "Failed to read records by receipt range", e);
		}
		return result.size() > limit ? new ArrayList<>(result.subList(0, limit)) : result;
	}

	@Override
	public List<StoredTraceRecord> findRecordsByPolicy(String domainId, PolicyRecordQuery query, int start, int count) {
		if (count <= 0) {
			return Collections.emptyList();
		}
		List<Filter> filters = new ArrayList<>();
		filters.add(Filter.createEqualityFilter(ATTR_DOMAIN_ID, domainId));
		if (query.getProducerId() != null) {
			filters.add(Filter.createEqualityFilter(ATTR_PRODUCER_ID, query.getProducerId()));
		}
		if (query.getEventKind() != null) {
			filters.add(Filter.createEqualityFilter(ATTR_EVENT_KIND, query.getEventKind()));
		}
		if (query.getPolicyStoreId() != null) {
			filters.add(Filter.createEqualityFilter(ATTR_POLICY_STORE_ID, query.getPolicyStoreId()));
		}
		if (query.getPolicyStoreVersion() != null) {
			filters.add(Filter.createEqualityFilter(ATTR_POLICY_STORE_VERSION, query.getPolicyStoreVersion()));
		}
		if (query.getBundleHash() != null) {
			filters.add(Filter.createEqualityFilter(ATTR_BUNDLE_HASH, query.getBundleHash()));
		}
		if (query.getReceivedFromMs() != null) {
			filters.add(Filter.createGreaterOrEqualFilter(ATTR_RECEIVED_AT_MS, query.getReceivedFromMs()));
		}
		if (query.getReceivedToMs() != null) {
			filters.add(Filter.createLessOrEqualFilter(ATTR_RECEIVED_AT_MS, query.getReceivedToMs()));
		}
		Filter filter = Filter.createANDFilter(filters);
		// Freeze the upper sequence so concurrent ingestion cannot extend this scan indefinitely.
		List<TraceRecordEntry> head = policyBatch(filter, ATTR_RECEIPT_SEQ, SortOrder.DESCENDING, 1);
		if (head.isEmpty()) {
			return Collections.emptyList();
		}
		long upper = head.get(0).getReceiptSeq();
		long lower = Long.MIN_VALUE;
		int skip = Math.max(0, start);
		List<StoredTraceRecord> result = new ArrayList<>();
		while (result.size() < count) {
			Filter range = Filter.createANDFilter(filter,
					Filter.createGreaterOrEqualFilter(ATTR_RECEIPT_SEQ, lower),
					Filter.createLessOrEqualFilter(ATTR_RECEIPT_SEQ, upper));
			List<TraceRecordEntry> entries = policyBatch(range, ATTR_RECEIPT_SEQ, SortOrder.ASCENDING,
					POLICY_SCAN_BATCH);
			if (entries.isEmpty()) {
				break;
			}
			long boundary = entries.get(entries.size() - 1).getReceiptSeq();
			// The final sequence may straddle a batch (collated domains can share a sequence).
			// Read that entire group with a unique ID cursor rather than dropping ties.
			for (TraceRecordEntry entity : entries) {
				if (entity.getReceiptSeq() < boundary && matchesRecord(domainId, query, entity)) {
					if (skip > 0) {
						skip--;
					} else {
						result.add(TraceEntityMapper.toStoredTraceRecord(entity));
						if (result.size() == count) {
							return result;
						}
					}
				}
			}
			Filter group = Filter.createANDFilter(filter, Filter.createEqualityFilter(ATTR_RECEIPT_SEQ, boundary));
			String lastId = policyBatch(group, ATTR_ID, SortOrder.DESCENDING, 1).stream()
					.map(TraceRecordEntry::getId).findFirst().orElse(null);
			if (lastId != null) {
				group = Filter.createANDFilter(group, Filter.createLessOrEqualFilter(ATTR_ID, lastId));
			}
			String afterId = null;
			while (lastId != null && result.size() < count) {
				Filter continuation = afterId == null ? group : Filter.createANDFilter(group,
						Filter.createGreaterOrEqualFilter(ATTR_ID, afterId),
						Filter.createNOTFilter(Filter.createEqualityFilter(ATTR_ID, afterId)));
				List<TraceRecordEntry> ties = policyBatch(continuation, ATTR_ID, SortOrder.ASCENDING,
						POLICY_SCAN_BATCH);
				if (ties.isEmpty()) {
					break;
				}
				for (TraceRecordEntry entity : ties) {
					if (matchesRecord(domainId, query, entity)) {
						if (skip > 0) {
							skip--;
						} else {
							result.add(TraceEntityMapper.toStoredTraceRecord(entity));
							if (result.size() == count) {
								return result;
							}
						}
					}
				}
				afterId = ties.get(ties.size() - 1).getId();
			}
			if (boundary == upper) {
				break;
			}
			lower = boundary + 1;
		}
		return result;
	}

	private static boolean matchesRecord(String domainId, PolicyRecordQuery query, TraceRecordEntry entity) {
		// Recheck identifiers before paging because database collations can ignore case.
		return domainId.equals(entity.getDomainId()) && entity.getRemovedAtMs() == null
				&& query.matchesSource(entity.getProducerId(), entity.getEventKind());
	}

	private List<TraceRecordEntry> policyBatch(Filter filter, String sortBy, SortOrder order, int limit) {
		return persistenceEntryManager.findPagedEntries(recordsBase(), TraceRecordEntry.class, filter, null,
				sortBy, order, 0, limit, limit).getEntries();
	}

	@Override
	public long countRecords(String domainId) {
		Filter filter = Filter.createEqualityFilter(ATTR_DOMAIN_ID, domainId);
		return persistenceEntryManager.countEntries(recordsBase(), TraceRecordEntry.class, filter);
	}

	// -- evidence retention ---------------------------------------------------------------------

	/*
	 * Keyset page in (scan key, record key) order, in at most three bounded queries, none of which relies
	 * on a secondary sort of the ORM. The scan key holds received_at while the row has content and is
	 * cleared with it, so tombstones are never visited. jans-orm has no strict less-than or greater-than
	 * filter: milliseconds are integral, so "< cutoffMs" is "<= cutoffMs - 1", and "key > k" is
	 * "key >= k and not key = k".
	 *
	 * 1. With a cursor: the rest of the cursor millisecond, jansId above the cursor key, sorted by jansId.
	 * 2. If the page is not full: the rows of later milliseconds, sorted by the scan key. Rows before the
	 *    last millisecond of this read are complete groups and are ordered by record key in memory.
	 * 3. If query 2 was full: the rows of its last millisecond, sorted by jansId, which decide which of
	 *    them enter the page, because query 2 cuts that millisecond in an arbitrary order.
	 *
	 * Record keys are lowercase hex, so the database and Java agree on their order. Every filter stays on
	 * the indexed scan key, with a range on the primary key inside one millisecond.
	 */
	@Override
	public List<RetentionCandidate> findRecordsForRetention(long cutoffMs, RetentionCandidate after, int limit) {
		if (limit <= 0) {
			return Collections.emptyList();
		}
		long upperMs = cutoffMs - 1;
		List<RetentionCandidate> page = new ArrayList<>();
		long windowStart = Long.MIN_VALUE;
		if (after != null) {
			if (after.getRetentionKeyMs() > upperMs) {
				return Collections.emptyList();
			}
			Filter sameMs = Filter.createANDFilter(
					Filter.createEqualityFilter(ATTR_RETENTION_KEY_MS, after.getRetentionKeyMs()),
					Filter.createGreaterOrEqualFilter(ATTR_ID, after.getRecordKey()),
					Filter.createNOTFilter(Filter.createEqualityFilter(ATTR_ID, after.getRecordKey())));
			page.addAll(retentionRows(sameMs, ATTR_ID, limit));
			windowStart = after.getRetentionKeyMs() + 1;
		}
		int remaining = limit - page.size();
		if (remaining > 0 && windowStart <= upperMs) {
			Filter window = Filter.createANDFilter(Filter.createGreaterOrEqualFilter(ATTR_RETENTION_KEY_MS, windowStart),
					Filter.createLessOrEqualFilter(ATTR_RETENTION_KEY_MS, upperMs));
			List<RetentionCandidate> byKey = retentionRows(window, ATTR_RETENTION_KEY_MS, remaining);
			if (byKey.size() < remaining) {
				page.addAll(sortByKeyThenRecord(byKey));
			} else {
				long lastMs = byKey.get(byKey.size() - 1).getRetentionKeyMs();
				List<RetentionCandidate> complete = new ArrayList<>(byKey);
				complete.removeIf(row -> row.getRetentionKeyMs() == lastMs);
				page.addAll(sortByKeyThenRecord(complete));
				Filter lastGroup = Filter.createEqualityFilter(ATTR_RETENTION_KEY_MS, lastMs);
				page.addAll(retentionRows(lastGroup, ATTR_ID, remaining - complete.size()));
			}
		}
		return page;
	}

	private List<RetentionCandidate> retentionRows(Filter filter, String sortBy, int limit) {
		List<TraceRecordRetentionEntry> entries;
		try {
			entries = persistenceEntryManager.findEntries(recordsBase(), TraceRecordRetentionEntry.class, filter,
					RETENTION_SCAN_ATTRIBUTES, sortBy, SortOrder.ASCENDING, 0, limit, limit);
		} catch (BasePersistenceException e) {
			throw new TraceStorageException("read_failed", "Failed to read records due for evidence retention", e);
		}
		List<RetentionCandidate> result = new ArrayList<>(entries.size());
		for (TraceRecordRetentionEntry entry : entries) {
			if (entry.getId() != null && entry.getRetentionKeyMs() != null) {
				result.add(new RetentionCandidate(entry.getId(), entry.getDomainId(), entry.getRetentionKeyMs()));
			}
		}
		return result;
	}

	private static List<RetentionCandidate> sortByKeyThenRecord(List<RetentionCandidate> rows) {
		List<RetentionCandidate> sorted = new ArrayList<>(rows);
		sorted.sort(Comparator.comparingLong(RetentionCandidate::getRetentionKeyMs)
				.thenComparing(RetentionCandidate::getRecordKey));
		return sorted;
	}

	/*
	 * Reads and writes only the attributes of TraceRecordRetentionEntry, so the update sets NULL in the
	 * content columns and the scan key, sets the removal time and keeps every other column. The version
	 * check makes it a compare-and-swap against updateRecordFlags and against other replicas.
	 */
	@Override
	public RetentionOutcome removeRecordContent(String recordKey, long cutoffMs, long removedAtMs)
			throws TraceStorageException {
		String dn = TraceKeys.recordDn(baseDn(), recordKey);
		for (int attempt = 1; attempt <= INTERNAL_CAS_RETRY_LIMIT; attempt++) {
			TraceRecordRetentionEntry entry;
			try {
				entry = persistenceEntryManager.find(dn, TraceRecordRetentionEntry.class, null);
			} catch (EntryPersistenceException e) {
				if (!persistenceEntryManager.contains(dn, TraceRecordRetentionEntry.class)) {
					return RetentionOutcome.NOT_FOUND;
				}
				throw new TraceStorageException("read_failed", "Failed to read record " + recordKey, e);
			}
			if (entry.getRemovedAtMs() != null) {
				return RetentionOutcome.ALREADY_REMOVED;
			}
			if (entry.getRetentionKeyMs() == null || entry.getRetentionKeyMs() > cutoffMs - 1) {
				return RetentionOutcome.NOT_DUE;
			}
			entry.setAssertion(null);
			entry.setTokenKeys(null);
			entry.setIndexKeys(null);
			entry.setPolicyStoreId(null);
			entry.setPolicyStoreVersion(null);
			entry.setBundleHash(null);
			entry.setRetentionKeyMs(null);
			entry.setRemovedAtMs(removedAtMs);
			try {
				persistenceEntryManager.updateWithVersion(entry);
				return RetentionOutcome.REMOVED;
			} catch (VersionMismatchException e) {
				log.debug("TRACE record {} version conflict removing content, re-reading (attempt {}/{})", recordKey,
						attempt, INTERNAL_CAS_RETRY_LIMIT);
			} catch (EntryPersistenceException e) {
				if (!persistenceEntryManager.contains(dn, TraceRecordRetentionEntry.class)) {
					return RetentionOutcome.NOT_FOUND;
				}
				throw new TraceStorageException("merge_failed", "Failed to remove content of record " + recordKey, e);
			}
		}
		throw new TraceStorageException(TraceStore.VERSION_CONFLICT_REASON, "Failed to remove content of record "
				+ recordKey + " after " + INTERNAL_CAS_RETRY_LIMIT + " retries");
	}

	/**
	 * Drops rows of another domain: a case-insensitive collation can match a domain id spelled differently.
	 */
	private static List<StoredTraceRecord> toStoredList(String domainId, List<TraceRecordEntry> entities) {
		return entities.stream().filter(entity -> domainId.equals(entity.getDomainId()))
				.map(TraceEntityMapper::toStoredTraceRecord).collect(Collectors.toList());
	}

	// -- receipts -------------------------------------------------------------------------------

	@Override
	public void insertReceipt(TraceReceiptEntry entity) throws DuplicateEntryException, TraceStorageException {
		String key = traceKeys.receiptKey(entity.getDomainId(), entity.getReceiptSeq());
		String dn = TraceKeys.receiptDn(baseDn(), key);
		entity.setId(key);
		entity.setDn(dn);
		duplicateSafeInsert(dn, TraceReceiptEntry.class, entity, key);
	}

	@Override
	public boolean isAtomicIngestSupported() {
		return persistenceEntryManager.isAtomicBatchSupported(recordsBase())
				&& persistenceEntryManager.isAtomicBatchSupported(receiptsBase());
	}

	/*
	 * No read before and none after: the unique key of every row is the compare-and-swap, and the
	 * ORM rolls the whole transaction back on the first duplicate.
	 */
	@Override
	public void insertIngestBatch(List<TraceReceiptEntry> receipts, List<StoredTraceRecord> records)
			throws DuplicateEntryException, TraceStorageException {
		if (!isAtomicIngestSupported()) {
			throw new UnsupportedOperationException("Atomic ingest batch is not supported by this persistence backend");
		}
		int size = receipts.size() + records.size();
		if (size == 0) {
			return;
		}
		String domainId = !receipts.isEmpty() ? receipts.get(0).getDomainId()
				: records.get(0).getIdentity().getDomainId();
		if (size > MAX_INGEST_BATCH_ROWS) {
			log.warn("TRACE ingest batch rejected: domain={}, size={}, reason=batch_too_large", domainId, size);
			throw new TraceStorageException("batch_too_large",
					"Ingest batch of " + size + " rows exceeds the limit of " + MAX_INGEST_BATCH_ROWS);
		}

		String baseDn = baseDn();
		Map<String, String> keysByDn = new LinkedHashMap<>();
		List<Object> entities = new ArrayList<>(size);
		for (TraceReceiptEntry receipt : receipts) {
			String key = traceKeys.receiptKey(receipt.getDomainId(), receipt.getReceiptSeq());
			String dn = TraceKeys.receiptDn(baseDn, key);
			receipt.setId(key);
			receipt.setDn(dn);
			keysByDn.putIfAbsent(dn, key);
			entities.add(receipt);
		}
		for (StoredTraceRecord record : records) {
			String key = traceKeys.recordKey(record.getIdentity());
			String dn = TraceKeys.recordDn(baseDn, key);
			keysByDn.putIfAbsent(dn, key);
			entities.add(TraceEntityMapper.toEntity(record, dn, traceKeys));
		}

		try {
			persistenceEntryManager.persistBatch(entities);
		} catch (EntryPersistenceException e) {
			io.jans.orm.exception.operation.DuplicateEntryException duplicate = duplicateCause(e);
			if (duplicate != null) {
				String key = duplicate.getDn() == null ? null : keysByDn.get(duplicate.getDn());
				log.debug("TRACE ingest batch rejected: domain={}, size={}, reason=duplicate", domainId, size);
				throw new DuplicateEntryException(key, "Ingest batch contains an existing entry"
						+ (key == null ? "" : ": " + key), e);
			}
			log.warn("TRACE ingest batch failed: domain={}, size={}, reason=persist_failed", domainId, size);
			throw new TraceStorageException("persist_failed", "Failed to persist ingest batch of " + size + " rows", e);
		} catch (io.jans.orm.exception.UnsupportedOperationException e) {
			throw new UnsupportedOperationException("Atomic ingest batch is not supported by this persistence backend", e);
		} catch (BasePersistenceException e) {
			log.warn("TRACE ingest batch failed: domain={}, size={}, reason=persist_failed", domainId, size);
			throw new TraceStorageException("persist_failed", "Failed to persist ingest batch of " + size + " rows", e);
		}
	}

	private static io.jans.orm.exception.operation.DuplicateEntryException duplicateCause(EntryPersistenceException e) {
		Throwable cause = e.getCause();
		return cause instanceof io.jans.orm.exception.operation.DuplicateEntryException
				? (io.jans.orm.exception.operation.DuplicateEntryException) cause
				: null;
	}

	@Override
	public ReceiptSettlement settleReceipt(String domainId, long receiptSequence, TraceReceiptState target)
			throws TraceStorageException {
		if (target == null || target == TraceReceiptState.PENDING) {
			throw new IllegalArgumentException("A receipt settles to COMMITTED or VOID, not " + target);
		}
		String key = traceKeys.receiptKey(domainId, receiptSequence);
		String dn = TraceKeys.receiptDn(baseDn(), key);
		for (int attempt = 1; attempt <= INTERNAL_CAS_RETRY_LIMIT; attempt++) {
			if (!persistenceEntryManager.contains(dn, TraceReceiptEntry.class)) {
				return ReceiptSettlement.NOT_FOUND;
			}
			TraceReceiptEntry entity;
			try {
				entity = persistenceEntryManager.find(dn, TraceReceiptEntry.class, null);
			} catch (EntryPersistenceException e) {
				log.debug("TRACE receipt {} disappeared before state update", key);
				return ReceiptSettlement.NOT_FOUND;
			}
			TraceReceiptState current = entity.getReceiptStateEnum();
			if (current == target) {
				return ReceiptSettlement.ALREADY_SETTLED;
			}
			if (current != TraceReceiptState.PENDING) {
				return ReceiptSettlement.CONFLICT;
			}
			entity.setReceiptState(target.name());
			try {
				persistenceEntryManager.updateWithVersion(entity);
				return ReceiptSettlement.SETTLED;
			} catch (VersionMismatchException e) {
				log.debug("TRACE receipt {} version conflict updating state, re-reading (attempt {}/{})", key, attempt,
						INTERNAL_CAS_RETRY_LIMIT);
			} catch (EntryPersistenceException e) {
				log.debug("TRACE receipt {} disappeared before state update", key);
				return ReceiptSettlement.NOT_FOUND;
			}
		}
		throw new TraceStorageException("merge_failed",
				"Failed to update receipt state for " + key + " after " + INTERNAL_CAS_RETRY_LIMIT + " retries");
	}

	@Override
	public Optional<ReceiptHead> findReceiptHead(String domainId) {
		Filter filter = Filter.createEqualityFilter(ATTR_DOMAIN_ID, domainId);
		List<TraceReceiptEntry> heads = persistenceEntryManager.findEntries(receiptsBase(), TraceReceiptEntry.class, filter,
				new String[] { ATTR_RECEIPT_SEQ, ATTR_RECEIPT_HASH }, ATTR_RECEIPT_SEQ, SortOrder.DESCENDING, 0, 1, 1);
		if (heads.isEmpty()) {
			return Optional.empty();
		}
		TraceReceiptEntry entity = heads.get(0);
		return Optional.of(new ReceiptHead(entity.getReceiptSeq() == null ? 0L : entity.getReceiptSeq(),
				entity.getReceiptHash()));
	}

	/*
	 * Skips PENDING receipts that a case-insensitive collation matched for another spelling of the
	 * domain, in the same way as findRecordsByReceiptRange.
	 */
	@Override
	public OptionalLong findLowestPendingReceiptSequence(String domainId, long upToInclusive) {
		Filter pending = Filter.createANDFilter(Filter.createEqualityFilter(ATTR_DOMAIN_ID, domainId),
				Filter.createEqualityFilter(ATTR_RECEIPT_STATE, TraceReceiptState.PENDING.name()));
		long lower = Long.MIN_VALUE;
		try {
			while (true) {
				Filter range = Filter.createANDFilter(pending, Filter.createGreaterOrEqualFilter(ATTR_RECEIPT_SEQ, lower),
						Filter.createLessOrEqualFilter(ATTR_RECEIPT_SEQ, upToInclusive));
				List<TraceReceiptEntry> entries = persistenceEntryManager.findEntries(receiptsBase(),
						TraceReceiptEntry.class, range, new String[] { ATTR_DOMAIN_ID, ATTR_RECEIPT_SEQ },
						ATTR_RECEIPT_SEQ, SortOrder.ASCENDING, 0, PENDING_SCAN_BATCH, PENDING_SCAN_BATCH);
				OptionalLong lowest = lowestExactReceipt(domainId, entries);
				if (lowest.isPresent() || entries.size() < PENDING_SCAN_BATCH) {
					return lowest;
				}
				long boundary = entries.get(entries.size() - 1).getReceiptSeq();
				Filter group = Filter.createANDFilter(pending, Filter.createEqualityFilter(ATTR_RECEIPT_SEQ, boundary));
				lowest = lowestExactReceipt(domainId,
						persistenceEntryManager.findEntries(receiptsBase(), TraceReceiptEntry.class, group));
				if (lowest.isPresent() || boundary >= upToInclusive) {
					return lowest;
				}
				lower = boundary + 1;
			}
		} catch (BasePersistenceException e) {
			throw new TraceStorageException("read_failed", "Failed to read the lowest pending receipt", e);
		}
	}

	private static OptionalLong lowestExactReceipt(String domainId, List<TraceReceiptEntry> ascending) {
		for (TraceReceiptEntry entry : ascending) {
			if (entry.getReceiptSeq() != null && domainId.equals(entry.getDomainId())) {
				return OptionalLong.of(entry.getReceiptSeq());
			}
		}
		return OptionalLong.empty();
	}

	@Override
	public Optional<TraceReceiptEntry> findReceipt(String domainId, long receiptSequence) {
		String key = traceKeys.receiptKey(domainId, receiptSequence);
		String dn = TraceKeys.receiptDn(baseDn(), key);
		if (!persistenceEntryManager.contains(dn, TraceReceiptEntry.class)) {
			return Optional.empty();
		}
		try {
			return Optional.of(persistenceEntryManager.find(dn, TraceReceiptEntry.class, null));
		} catch (EntryPersistenceException e) {
			log.debug("TRACE receipt {} disappeared before read", key);
			return Optional.empty();
		}
	}

	@Override
	public List<TraceReceiptEntry> findReceipts(String domainId, Collection<Long> receiptSequences) {
		List<Long> sequences = new ArrayList<>(new LinkedHashSet<>(receiptSequences));
		List<TraceReceiptEntry> result = new ArrayList<>(sequences.size());
		for (int from = 0; from < sequences.size(); from += RECEIPT_LOOKUP_BATCH) {
			List<Filter> sequenceFilters = sequences.subList(from, Math.min(sequences.size(), from + RECEIPT_LOOKUP_BATCH))
					.stream().map(seq -> Filter.createEqualityFilter(ATTR_RECEIPT_SEQ, seq)).collect(Collectors.toList());
			Filter filter = Filter.createANDFilter(Filter.createEqualityFilter(ATTR_DOMAIN_ID, domainId),
					Filter.createORFilter(sequenceFilters));
			result.addAll(persistenceEntryManager.findEntries(receiptsBase(), TraceReceiptEntry.class, filter,
					sequenceFilters.size()));
		}
		return result;
	}

	/**
	 * One search by key, so "not found" is an empty result and any exception is a real failure.
	 */
	@Override
	public Optional<TracePolicyReleaseEntry> findPolicyRelease(String policyStoreId, String bundleHash) {
		String key = traceKeys.policyReleaseKey(policyStoreId, bundleHash);
		try {
			List<TracePolicyReleaseEntry> found = persistenceEntryManager.findEntries(policyReleasesBase(),
					TracePolicyReleaseEntry.class, Filter.createEqualityFilter(ATTR_ID, key), 1);
			return found.isEmpty() ? Optional.empty() : Optional.of(found.get(0));
		} catch (BasePersistenceException e) {
			throw new TraceStorageException("read_failed", "Failed to read policy release " + key, e);
		}
	}

	@Override
	public void insertPolicyRelease(TracePolicyReleaseEntry entry) throws DuplicateEntryException, TraceStorageException {
		String key = traceKeys.policyReleaseKey(entry.getPolicyStoreId(), entry.getBundleHash());
		String dn = TraceKeys.policyReleaseDn(baseDn(), key);
		entry.setId(key);
		entry.setDn(dn);
		entry.setVersion(0L);
		duplicateSafeInsert(dn, TracePolicyReleaseEntry.class, entry, key);
	}

	@Override
	public boolean recordPolicyReleaseServed(String policyStoreId, String bundleHash, String policyStoreVersion,
			long servedAtMs) throws TraceStorageException {
		for (int attempt = 0; attempt < INTERNAL_CAS_RETRY_LIMIT; attempt++) {
			Optional<TracePolicyReleaseEntry> found = findPolicyRelease(policyStoreId, bundleHash);
			if (!found.isPresent()) {
				return false;
			}
			TracePolicyReleaseEntry entry = found.get();
			if (!PolicyReleaseServed.apply(entry, policyStoreVersion, servedAtMs)) {
				return true;
			}
			try {
				persistenceEntryManager.updateWithVersion(entry);
				return true;
			} catch (VersionMismatchException e) {
				log.debug("TRACE policy release {} changed concurrently, retrying", entry.getId());
			} catch (EntryPersistenceException e) {
				throw new TraceStorageException("merge_failed", "Failed to update policy release " + entry.getId(), e);
			}
		}
		throw new TraceStorageException(TraceStore.VERSION_CONFLICT_REASON, "Failed to update policy release for "
				+ policyStoreId + " after " + INTERNAL_CAS_RETRY_LIMIT + " retries");
	}

	@Override
	public List<TracePolicyReleaseEntry> findPolicyReleasesLastServedBefore(long cutoffMs, int limit) {
		if (limit <= 0) {
			return Collections.emptyList();
		}
		Filter filter = Filter.createLessOrEqualFilter(ATTR_LAST_SERVED_AT_MS, cutoffMs - 1);
		return persistenceEntryManager.findEntries(policyReleasesBase(), TracePolicyReleaseEntry.class, filter, limit);
	}

	@Override
	public boolean removePolicyReleaseLastServedBefore(String policyStoreId, String bundleHash, long cutoffMs)
			throws TraceStorageException {
		String key = traceKeys.policyReleaseKey(policyStoreId, bundleHash);
		Filter filter = Filter.createANDFilter(Filter.createEqualityFilter(ATTR_ID, key),
				Filter.createLessOrEqualFilter(ATTR_LAST_SERVED_AT_MS, cutoffMs - 1));
		try {
			return persistenceEntryManager.remove(policyReleasesBase(), TracePolicyReleaseEntry.class, filter, 1) > 0;
		} catch (BasePersistenceException e) {
			throw new TraceStorageException("delete_failed", "Failed to remove policy release " + key, e);
		}
	}

	@Override
	public List<TraceReceiptEntry> findPendingReceiptsOlderThan(long cutoffMs, int limit) {
		if (limit <= 0) {
			return Collections.emptyList();
		}
		// jans-orm has no strict less-than filter; milliseconds are integral, so "< cutoffMs" is
		// "<= cutoffMs - 1". Oldest-first ordering before the limit comes from the entity's
		// @DataEntry(sortByName) default sort.
		Filter filter = Filter.createANDFilter(
				Filter.createEqualityFilter(ATTR_RECEIPT_STATE, TraceReceiptState.PENDING.name()),
				Filter.createLessOrEqualFilter(ATTR_RECEIVED_AT_MS, cutoffMs - 1));
		return persistenceEntryManager.findEntries(receiptsBase(), TraceReceiptEntry.class, filter, limit);
	}

	// -- registries -----------------------------------------------------------------------------

	@Override
	public Optional<TraceChainEntry> findChain(ChainIdentity id) {
		String key = traceKeys.chainKey(id);
		String dn = TraceKeys.chainDn(baseDn(), key);
		if (!persistenceEntryManager.contains(dn, TraceChainEntry.class)) {
			return Optional.empty();
		}
		try {
			return Optional.of(persistenceEntryManager.find(dn, TraceChainEntry.class, null));
		} catch (EntryPersistenceException e) {
			log.debug("TRACE chain {} disappeared before read", key);
			return Optional.empty();
		}
	}

	@Override
	public void insertChain(TraceChainEntry entity) throws DuplicateEntryException, TraceStorageException {
		ChainIdentity identity = new ChainIdentity(entity.getDomainId(), entity.getProducerId(),
				entity.getProducerInstanceId(), entity.getProducerChainId());
		String key = traceKeys.chainKey(identity);
		String dn = TraceKeys.chainDn(baseDn(), key);
		entity.setId(key);
		entity.setDn(dn);
		duplicateSafeInsert(dn, TraceChainEntry.class, entity, key);
	}

	@Override
	public List<TraceChainEntry> findChains(String domainId, String producerIdOrNull) {
		Filter filter = producerIdOrNull == null ? Filter.createEqualityFilter(ATTR_DOMAIN_ID, domainId)
				: Filter.createANDFilter(Filter.createEqualityFilter(ATTR_DOMAIN_ID, domainId),
						Filter.createEqualityFilter(ATTR_PRODUCER_ID, producerIdOrNull));
		return persistenceEntryManager.findEntries(chainsBase(), TraceChainEntry.class, filter);
	}

	@Override
	public Optional<TraceProducerKeyEntry> findProducerKey(String domainId, String producerId, String kid) {
		String key = traceKeys.producerKeyKey(domainId, producerId, kid);
		String dn = TraceKeys.producerKeyDn(baseDn(), key);
		if (!persistenceEntryManager.contains(dn, TraceProducerKeyEntry.class)) {
			return Optional.empty();
		}
		try {
			return Optional.of(persistenceEntryManager.find(dn, TraceProducerKeyEntry.class, null));
		} catch (EntryPersistenceException e) {
			log.debug("TRACE producer key {} disappeared before read", key);
			return Optional.empty();
		}
	}

	@Override
	public void insertProducerKey(TraceProducerKeyEntry entity) throws DuplicateEntryException, TraceStorageException {
		String key = traceKeys.producerKeyKey(entity.getDomainId(), entity.getProducerId(), entity.getKid());
		String dn = TraceKeys.producerKeyDn(baseDn(), key);
		entity.setId(key);
		entity.setDn(dn);
		duplicateSafeInsert(dn, TraceProducerKeyEntry.class, entity, key);
	}

	@Override
	public boolean revokeProducerKey(String domainId, String producerId, String kid, long revokedAtMs)
			throws TraceStorageException {
		String key = traceKeys.producerKeyKey(domainId, producerId, kid);
		String dn = TraceKeys.producerKeyDn(baseDn(), key);
		for (int attempt = 1; attempt <= INTERNAL_CAS_RETRY_LIMIT; attempt++) {
			if (!persistenceEntryManager.contains(dn, TraceProducerKeyEntry.class)) {
				return false;
			}
			TraceProducerKeyEntry entity;
			try {
				entity = persistenceEntryManager.find(dn, TraceProducerKeyEntry.class, null);
			} catch (EntryPersistenceException e) {
				log.debug("TRACE producer key {} disappeared before revoke", key);
				return false;
			}
			if (entity.getRevokedAt() != null) {
				// Idempotent: an already-revoked key (whether by us or a concurrent writer) keeps
				// its original revokedAt; a fresh re-read already reflects that, so just report
				// success rather than retrying.
				return true;
			}
			entity.setRevokedAt(new Date(revokedAtMs));
			try {
				persistenceEntryManager.updateWithVersion(entity);
				return true;
			} catch (VersionMismatchException e) {
				log.debug("TRACE producer key {} version conflict revoking, retrying (attempt {}/{})", key, attempt,
						INTERNAL_CAS_RETRY_LIMIT);
			} catch (EntryPersistenceException e) {
				log.debug("TRACE producer key {} disappeared before revoke", key);
				return false;
			}
		}
		throw new TraceStorageException("merge_failed",
				"Failed to revoke producer key " + key + " after " + INTERNAL_CAS_RETRY_LIMIT + " retries");
	}

	@Override
	public List<TraceProducerKeyEntry> findProducerKeys(String domainId, String producerIdOrNull) {
		Filter filter = producerIdOrNull == null ? Filter.createEqualityFilter(ATTR_DOMAIN_ID, domainId)
				: Filter.createANDFilter(Filter.createEqualityFilter(ATTR_DOMAIN_ID, domainId),
						Filter.createEqualityFilter(ATTR_PRODUCER_ID, producerIdOrNull));
		return persistenceEntryManager.findEntries(keysBase(), TraceProducerKeyEntry.class, filter);
	}

}
