/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.trace.store.orm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Collectors;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import io.jans.lock.model.trace.entity.TraceRecordEntry;
import io.jans.lock.model.trace.entity.TraceRecordRetentionEntry;
import io.jans.lock.service.trace.model.PolicyRecordQuery;
import io.jans.lock.service.trace.model.RecordIdentity;
import io.jans.lock.service.trace.model.RetentionCandidate;
import io.jans.lock.service.trace.model.RetentionOutcome;
import io.jans.lock.service.trace.model.StoredTraceRecord;
import io.jans.lock.service.trace.model.TokenRef;
import io.jans.lock.service.trace.store.TraceKeys;
import io.jans.lock.service.trace.testkit.StoredTraceRecordFactory;
import io.jans.lock.service.trace.testkit.TraceTestCrypto;
import io.jans.orm.PersistenceEntryManager;
import io.jans.orm.annotation.AttributeName;
import io.jans.orm.search.filter.Filter;

/**
 * Evidence retention over {@link OrmTraceStore} and a live SQL database (PostgreSQL or MySQL): the
 * partial-class update through {@link TraceRecordRetentionEntry} sets SQL {@code NULL} in the assertion
 * column and in the JSON key columns, and keeps every other column of the row. Opt-in through the
 * database profile property {@value DatabaseProfile#PROPERTY}; skipped without it. Every test writes
 * into its own throw-away domain and never touches rows of another domain. The statements the ORM
 * emits are captured from the Querydsl {@code java.util.logging} loggers and printed.
 *
 * <pre>
 * cd jans-lock/lock-server
 * mvn -o -pl model,service -am -Ddownload.plugin.skip=true test \
 *     -Dtest=OrmDatabaseRetentionTest -Dsurefire.failIfNoSpecifiedTests=false \
 *     -Dlock.benchmark.profile=/path/to/jans-orm/integration-test/profiles/&lt;host&gt;
 * </pre>
 *
 * With {@code -Dlock.retention.keep=true} the rows of the test domains are kept for inspection.
 */
@EnabledIfSystemProperty(named = DatabaseProfile.PROPERTY, matches = ".+")
class OrmDatabaseRetentionTest {

	private static final String KEEP_PROPERTY = "lock.retention.keep";

	private static final String RECORDS_BASE = "ou=records," + OrmTraceStores.BASE_DN;

	private static final Set<String> CLEARED = new HashSet<>(Arrays.asList("jansTraceAssertion", "jansTraceTokenKeys",
			"jansTraceIdxKeys", "jansTracePolicyStoreId", "jansTracePolicyStoreVersion", "jansTraceBundleHash",
			"jansTraceRetentionKeyMs"));

	private static final TokenRef TOKEN = new TokenRef("https://idp.example.org", "access_token", "jti-retention",
			null);

	private static PersistenceEntryManager entryManager;

	private static TraceKeys traceKeys;

	private static OrmTraceStore store;

	private static Logger querydslLogger;

	private static StatementCapture capture;

	private final List<String> domains = new ArrayList<>();

	private String domain;

	@BeforeAll
	static void connect() throws Exception {
		entryManager = DatabaseProfile.connect();
		traceKeys = TraceTestCrypto.traceKeys();
		store = OrmTraceStores.create(entryManager, traceKeys);
		capture = new StatementCapture();
		querydslLogger = Logger.getLogger("com.querydsl.sql");
		querydslLogger.setLevel(Level.FINE);
		querydslLogger.addHandler(capture);
	}

	@AfterAll
	static void disconnect() {
		if (querydslLogger != null) {
			querydslLogger.removeHandler(capture);
		}
		if (entryManager != null) {
			entryManager.destroy();
		}
	}

	@BeforeEach
	void newDomain() {
		domain = DatabaseProfile.newDomain("ret");
		domains.add(domain);
		capture.clear();
	}

	@AfterEach
	void removeDomains() {
		if (!Boolean.getBoolean(KEEP_PROPERTY)) {
			for (String created : domains) {
				DatabaseProfile.removeDomain(entryManager, created);
			}
		} else {
			System.out.println("Kept retention test domains: " + domains);
		}
		domains.clear();
	}

	@Test
	void testPartialEntityUpdate_ClearsContentColumnsAndKeepsEveryOtherColumn() throws Exception {
		StoredTraceRecord record = fullRecord("rec-proof", 1L, System.currentTimeMillis() - 60_000L);
		store.insertRecord(record);
		String dn = recordDn(record);
		String tokenKey = traceKeys.tokenKey(domain, TOKEN);
		String indexKey = record.getIndexKeys().get(0);
		assertEquals(1, countByMultiValued("jansTraceTokenKeys", tokenKey));
		assertEquals(1, countByMultiValued("jansTraceIdxKeys", indexKey));
		TraceRecordEntry before = entryManager.find(dn, TraceRecordEntry.class, null);
		assertNotNull(before.getAssertion());
		assertFalse(before.getTokenKeys().isEmpty());
		assertFalse(before.getIndexKeys().isEmpty());
		assertNotNull(before.getPolicyStoreId());
		assertNotNull(before.getRetentionKeyMs());

		capture.clear();
		TraceRecordRetentionEntry partial = entryManager.find(dn, TraceRecordRetentionEntry.class, null);
		long removedAtMs = System.currentTimeMillis();
		partial.setAssertion(null);
		partial.setTokenKeys(null);
		partial.setIndexKeys(null);
		partial.setPolicyStoreId(null);
		partial.setPolicyStoreVersion(null);
		partial.setBundleHash(null);
		partial.setRetentionKeyMs(null);
		partial.setRemovedAtMs(removedAtMs);
		entryManager.updateWithVersion(partial);
		capture.print("partial update of " + dn);

		TraceRecordEntry after = entryManager.find(dn, TraceRecordEntry.class, null);
		assertColumns(before, after, removedAtMs);
		assertEquals(0, countByMultiValued("jansTraceTokenKeys", tokenKey));
		assertEquals(0, countByMultiValued("jansTraceIdxKeys", indexKey));
	}

	/*
	 * The scan is global, so the test gives its rows received_at values far older than any real row and
	 * acts only on the keys of its own domain.
	 */
	@Test
	void testStoreRetention_ScanRemoveAndTombstoneVisibility() throws Exception {
		List<StoredTraceRecord> old = new ArrayList<>();
		for (int i = 1; i <= 3; i++) {
			StoredTraceRecord record = fullRecord("rec-old-" + i, i, 1_000L + i);
			store.insertRecord(record);
			old.add(record);
		}
		StoredTraceRecord young = fullRecord("rec-young", 4L, System.currentTimeMillis());
		store.insertRecord(young);
		long cutoffMs = 10_000L;
		Set<String> ownKeys = new HashSet<>();
		for (StoredTraceRecord record : old) {
			ownKeys.add(traceKeys.recordKey(record.getIdentity()));
		}

		capture.clear();
		List<RetentionCandidate> due = ownOnly(store.findRecordsForRetention(cutoffMs, null, 500));
		capture.print("retention scan");
		assertEquals(Arrays.asList(1_001L, 1_002L, 1_003L),
				due.stream().map(RetentionCandidate::getRetentionKeyMs).collect(Collectors.toList()));
		assertEquals(ownKeys, due.stream().map(RetentionCandidate::getRecordKey).collect(Collectors.toSet()));

		capture.clear();
		assertEquals(RetentionOutcome.REMOVED, store.removeRecordContent(due.get(0).getRecordKey(), cutoffMs, 5_000L));
		capture.print("removeRecordContent");
		for (RetentionCandidate candidate : due.subList(1, due.size())) {
			assertEquals(RetentionOutcome.REMOVED, store.removeRecordContent(candidate.getRecordKey(), cutoffMs, 5_000L));
		}
		assertEquals(RetentionOutcome.ALREADY_REMOVED,
				store.removeRecordContent(due.get(0).getRecordKey(), cutoffMs, 6_000L));
		assertEquals(RetentionOutcome.NOT_DUE,
				store.removeRecordContent(traceKeys.recordKey(young.getIdentity()), cutoffMs, 6_000L));
		assertEquals(RetentionOutcome.NOT_FOUND, store.removeRecordContent(
				traceKeys.recordKey(new RecordIdentity(domain, "producer-ret", "rec-unknown")), cutoffMs, 6_000L));
		assertTrue(ownOnly(store.findRecordsForRetention(cutoffMs, null, 500)).isEmpty());

		StoredTraceRecord tombstone = store.findRecord(old.get(0).getIdentity()).get();
		assertTrue(tombstone.isRemoved());
		assertEquals(Long.valueOf(5_000L), tombstone.getRemovedAtMs());
		assertNull(tombstone.getAssertionRaw());
		assertEquals(old.get(0).getChainPosition(), tombstone.getChainPosition());
		assertEquals(old.get(0).getContentDigest(), tombstone.getContentDigest());
		assertEquals(old.get(0).getReceipt().getReceiptSequence(), tombstone.getReceipt().getReceiptSequence());
		assertEquals(4, store.findRecordsByExecution(young.getExecution(), 0, 10).size());
		assertEquals(4, store.countRecords(domain));
		assertEquals(1, store.findRecordsByToken(domain, TOKEN).size());
		assertEquals(1, store.findRecordsByIndexKey(domain, young.getIndexKeys().get(0), 0L, Long.MAX_VALUE / 2000L,
				null, 10).size());
		assertEquals(1, store.findRecordsByPolicy(domain,
				new PolicyRecordQuery("store-ret", null, null, null, null), 0, 10).size());
		assertFalse(store.findRecord(young.getIdentity()).get().isRemoved());
	}

	@Test
	void testKeysetPaging_ResumesInsideOneMillisecondInRecordKeyOrder() throws Exception {
		long cutoffMs = 10_000L;
		List<RetentionCandidate> expected = new ArrayList<>();
		long[] keys = { 1_001L, 1_002L, 1_002L, 1_002L, 1_002L, 1_002L, 1_002L, 1_003L, 1_004L };
		for (int i = 0; i < keys.length; i++) {
			StoredTraceRecord record = fullRecord("rec-page-" + i, i + 1L, keys[i]);
			store.insertRecord(record);
			expected.add(new RetentionCandidate(traceKeys.recordKey(record.getIdentity()), domain, keys[i]));
		}
		expected.sort(Comparator.comparingLong(RetentionCandidate::getRetentionKeyMs)
				.thenComparing(RetentionCandidate::getRecordKey));

		for (int pageSize = 1; pageSize <= 5; pageSize++) {
			List<RetentionCandidate> seen = new ArrayList<>();
			RetentionCandidate cursor = null;
			for (int guard = 0; guard < 20; guard++) {
				capture.clear();
				List<RetentionCandidate> page = ownOnly(store.findRecordsForRetention(cutoffMs, cursor, pageSize));
				if (guard == 0 && pageSize == 4) {
					capture.print("retention keyset page");
				}
				if (page.isEmpty()) {
					break;
				}
				assertTrue(page.size() <= pageSize, "page size " + pageSize);
				seen.addAll(page);
				cursor = page.get(page.size() - 1);
			}
			assertEquals(expected, seen, "page size " + pageSize);
		}
	}

	private List<RetentionCandidate> ownOnly(List<RetentionCandidate> candidates) {
		return candidates.stream().filter(c -> domain.equals(c.getDomainId())).collect(Collectors.toList());
	}

	private void assertColumns(TraceRecordEntry before, TraceRecordEntry after, long removedAtMs) throws Exception {
		for (Field field : TraceRecordEntry.class.getDeclaredFields()) {
			AttributeName attribute = field.getAnnotation(AttributeName.class);
			if (attribute == null) {
				continue;
			}
			field.setAccessible(true);
			Object was = field.get(before);
			Object now = field.get(after);
			String name = attribute.name();
			if (CLEARED.contains(name)) {
				assertNotNull(was, name + " must hold a value before the update");
				assertNull(now, name + " must be cleared");
			} else if ("jansTraceRemovedAtMs".equals(name)) {
				assertNull(was, name);
				assertEquals(removedAtMs, now, name);
			} else if ("jansVersion".equals(name)) {
				assertEquals((Long) was + 1, now, name);
			} else {
				assertEquals(was, now, name + " must be kept");
			}
		}
		assertEquals(before.getDn(), after.getDn());
	}

	private int countByMultiValued(String attribute, String key) {
		Filter filter = Filter.createANDFilter(Filter.createEqualityFilter("jansTraceDomainId", domain),
				Filter.createEqualityFilter(attribute, key).multiValued());
		return entryManager.findEntries(RECORDS_BASE, TraceRecordEntry.class, filter).size();
	}

	private String recordDn(StoredTraceRecord record) {
		return TraceKeys.recordDn(OrmTraceStores.BASE_DN, traceKeys.recordKey(record.getIdentity()));
	}

	private StoredTraceRecord fullRecord(String recordId, long sequence, long receivedAtMs) {
		RecordIdentity identity = new RecordIdentity(domain, "producer-ret", recordId);
		String assertion = "{\"producer_chain\":{\"producer_instance_id\":\"instance-ret\",\"producer_chain_id\":\"chain-ret\"},"
				+ "\"trace\":{\"session_id\":\"sess-ret\",\"session_issuer\":\"https://idp.example.org\","
				+ "\"event\":{\"tokens\":[{\"issuer\":\"https://idp.example.org\",\"token_type\":\"access_token\","
				+ "\"jti\":\"jti-retention\"}]}}}";
		return StoredTraceRecordFactory.builder().domainId(identity.getDomainId())
				.producerId(identity.getProducerId()).recordId(identity.getRecordId())
				.producerInstanceId("instance-ret").producerChainId("chain-ret").sequenceNumber(sequence)
				.assertionRaw(assertion).contentDigest("sha256:" + recordId).receiptSequence(sequence)
				.receivedAtMs(receivedAtMs).createdAtMs(receivedAtMs).tokenRefs(Collections.singletonList(TOKEN))
				.indexKeys(Arrays.asList(traceKeys.sessionKey(domain, "https://idp.example.org", "sess-ret"),
						traceKeys.resourceKey(domain, "document", "doc-" + recordId)))
				.policy("store-ret", "1.0", "sha256:bundle-ret").signedAt(receivedAtMs / 1000L).build();
	}

	/** Collects the statements Querydsl logs at {@code FINE}; they hold placeholders, not values. */
	private static final class StatementCapture extends Handler {

		private final List<String> statements = Collections.synchronizedList(new ArrayList<>());

		@Override
		public void publish(LogRecord logRecord) {
			if (logRecord.getLevel().intValue() <= Level.FINE.intValue()) {
				statements.add(logRecord.getLoggerName() + ": " + logRecord.getMessage());
			}
		}

		void clear() {
			statements.clear();
		}

		List<String> statements() {
			synchronized (statements) {
				return new ArrayList<>(statements);
			}
		}

		void print(String title) {
			System.out.println("== SQL emitted for " + title + " ==");
			for (String statement : statements()) {
				System.out.println(statement);
			}
		}

		@Override
		public void flush() {
		}

		@Override
		public void close() {
		}

	}

}
