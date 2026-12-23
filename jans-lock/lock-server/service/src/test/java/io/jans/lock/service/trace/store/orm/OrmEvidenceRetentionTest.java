/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.trace.store.orm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Collections;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;

import io.jans.lock.model.config.AppConfiguration;
import io.jans.lock.model.trace.config.TraceConfiguration;
import io.jans.lock.model.trace.entity.TraceRecordEntry;
import io.jans.lock.service.BaseLockServiceTest;
import io.jans.lock.service.trace.error.TraceStorageException;
import io.jans.lock.service.trace.model.IngestionFlags;
import io.jans.lock.service.trace.model.RecordIdentity;
import io.jans.lock.service.trace.model.RetentionOutcome;
import io.jans.lock.service.trace.model.StoredTraceRecord;
import io.jans.lock.service.trace.model.TokenRef;
import io.jans.lock.service.trace.retention.TraceEvidenceRetention;
import io.jans.lock.service.trace.store.TraceKeys;
import io.jans.lock.service.trace.store.TraceStore;
import io.jans.lock.service.trace.testkit.StoredTraceRecordFactory;
import io.jans.lock.service.trace.testkit.TraceTestCrypto;
import io.jans.orm.PersistenceEntryManager;

/**
 * Evidence retention over {@link OrmTraceStore} on {@link FakeEntryManagerBehavior}: the clearing update
 * through the partial entity races a concurrent writer of the same row, such as a neighbour flag update.
 */
class OrmEvidenceRetentionTest extends BaseLockServiceTest {

	private static final String DOMAIN = "domain-1";

	private static final long RECEIVED_AT_MS = 1_000L;

	private final TraceKeys traceKeys = TraceTestCrypto.traceKeys();

	private PersistenceEntryManager manager;

	private TraceStore store;

	@BeforeEach
	void setUp() {
		manager = FakeEntryManagerBehavior.create();
		store = OrmTraceStores.create(manager, traceKeys);
	}

	private StoredTraceRecord insert(String recordId) throws Exception {
		String assertion = "{\"trace\":{\"event\":{\"tokens\":[{\"issuer\":\"issuer-1\",\"token_type\":\"access_token\","
				+ "\"jti\":\"jti-" + recordId + "\"}]}},\"producer_chain\":{\"producer_id\":\"producer-1\","
				+ "\"producer_instance_id\":\"instance-1\",\"producer_chain_id\":\"chain-" + recordId
				+ "\",\"sequence_number\":1}}";
		StoredTraceRecord record = StoredTraceRecordFactory.builder().domainId(DOMAIN).recordId(recordId)
				.producerChainId("chain-" + recordId).assertionRaw(assertion).contentDigest("sha256:" + "5".repeat(64))
				.receivedAtMs(RECEIVED_AT_MS)
				.tokenRefs(Collections.singletonList(new TokenRef("issuer-1", "access_token", "jti-" + recordId, null)))
				.indexKeys(Arrays.asList(traceKeys.sessionKey(DOMAIN, "issuer-1", "session-" + recordId)))
				.policy("store-1", "1.0.0", "sha256:" + "4".repeat(64)).build();
		store.insertRecord(record);
		return record;
	}

	private String key(StoredTraceRecord record) {
		return traceKeys.recordKey(record.getIdentity());
	}

	@Test
	void removeRecordContent_versionConflictWithAFlagUpdate_retriesAndBothChangesSurvive() throws Exception {
		StoredTraceRecord live = insert("record-1");
		long version = store.findRecord(live.getIdentity()).get().getVersion();
		FakeEntryManagerBehavior.injectVersionConflicts(manager, 1,
				stored -> ((TraceRecordEntry) stored).setCoverageGap(Boolean.TRUE));

		assertEquals(RetentionOutcome.REMOVED, store.removeRecordContent(key(live), RECEIVED_AT_MS + 1, 9_000L));

		StoredTraceRecord tombstone = store.findRecord(live.getIdentity()).get();
		assertTrue(tombstone.isRemoved());
		assertTrue(tombstone.getFlags().isCoverageGap());
		assertNull(tombstone.getAssertionRaw());
		assertEquals(version + 2, tombstone.getVersion());
	}

	@Test
	void removeRecordContent_anotherReplicaRemovedTheRowDuringTheRace_alreadyRemoved() throws Exception {
		StoredTraceRecord live = insert("record-1");
		FakeEntryManagerBehavior.injectVersionConflicts(manager, 1, stored -> {
			TraceRecordEntry raced = (TraceRecordEntry) stored;
			raced.setAssertion(null);
			raced.setTokenKeys(null);
			raced.setIndexKeys(null);
			raced.setPolicyStoreId(null);
			raced.setPolicyStoreVersion(null);
			raced.setBundleHash(null);
			raced.setRetentionKeyMs(null);
			raced.setRemovedAtMs(8_000L);
		});

		assertEquals(RetentionOutcome.ALREADY_REMOVED, store.removeRecordContent(key(live), RECEIVED_AT_MS + 1, 9_000L));

		assertEquals(Long.valueOf(8_000L), store.findRecord(live.getIdentity()).get().getRemovedAtMs());
	}

	@Test
	void removeRecordContent_conflictsExhausted_throwsVersionConflictAndKeepsTheContent() throws Exception {
		StoredTraceRecord live = insert("record-1");
		FakeEntryManagerBehavior.injectVersionConflicts(manager, 3,
				stored -> ((TraceRecordEntry) stored).setEquivocation(Boolean.TRUE));
		String recordKey = key(live);

		TraceStorageException ex = assertThrows(TraceStorageException.class,
				() -> store.removeRecordContent(recordKey, RECEIVED_AT_MS + 1, 9_000L));

		assertEquals(TraceStore.VERSION_CONFLICT_REASON, ex.getReason());
		StoredTraceRecord found = store.findRecord(live.getIdentity()).get();
		assertFalse(found.isRemoved());
		assertEquals(live.getAssertionRaw(), found.getAssertionRaw());
	}

	@Test
	void updateRecordFlags_afterTheRowBecameATombstone_staleVersionConflictsThenSucceedsOnReread() throws Exception {
		StoredTraceRecord live = insert("record-1");
		long staleVersion = store.findRecord(live.getIdentity()).get().getVersion();
		store.removeRecordContent(key(live), RECEIVED_AT_MS + 1, 9_000L);
		RecordIdentity id = live.getIdentity();

		TraceStorageException ex = assertThrows(TraceStorageException.class,
				() -> store.updateRecordFlags(id, new IngestionFlags(true, false, false, false), staleVersion));
		assertEquals(TraceStore.VERSION_CONFLICT_REASON, ex.getReason());

		StoredTraceRecord reread = store.findRecord(id).get();
		assertTrue(store.updateRecordFlags(id, new IngestionFlags(true, false, false, false), reread.getVersion()));
		StoredTraceRecord updated = store.findRecord(id).get();
		assertTrue(updated.isRemoved());
		assertTrue(updated.getFlags().isCoverageGap());
	}

	@Test
	void job_overTheOrmStore_removesDueRowsAndSurvivesAConflict() throws Exception {
		StoredTraceRecord first = insert("record-1");
		StoredTraceRecord second = insert("record-2");
		TraceConfiguration config = new TraceConfiguration();
		config.setEvidenceRetentionDays(1);
		AppConfiguration appConfiguration = mock(AppConfiguration.class);
		when(appConfiguration.getTraceConfiguration()).thenReturn(config);
		Logger log = mock(Logger.class);
		TraceEvidenceRetention job = new TraceEvidenceRetention();
		setField(job, "log", log);
		setField(job, "appConfiguration", appConfiguration);
		setField(job, "store", store);
		setField(job, "clock", Clock.fixed(Instant.ofEpochMilli(RECEIVED_AT_MS + 86_400_000L + 1), ZoneOffset.UTC));
		FakeEntryManagerBehavior.injectVersionConflicts(manager, 1,
				stored -> ((TraceRecordEntry) stored).setChainLinkFailure(Boolean.TRUE));

		assertEquals(2, job.pruneExpiredEvidence());

		assertTrue(store.findRecord(first.getIdentity()).get().isRemoved());
		assertTrue(store.findRecord(second.getIdentity()).get().isRemoved());
		assertTrue(store.findRecordsForRetention(Long.MAX_VALUE, null, 10).isEmpty());
		verify(log).info(contains("TRACE evidence retention: removed="), eq(2), eq(0), eq(0), any(), eq(false));
	}

}
