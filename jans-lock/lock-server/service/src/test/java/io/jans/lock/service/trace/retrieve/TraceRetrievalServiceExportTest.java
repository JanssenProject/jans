/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.trace.retrieve;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.stream.Collectors;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.jans.lock.model.trace.entity.TraceReceiptEntry;
import io.jans.lock.model.trace.entity.TraceReceiptState;
import io.jans.lock.service.trace.TraceConstants;
import io.jans.lock.service.trace.model.RecordIdentity;
import io.jans.lock.service.trace.model.StoredTraceRecord;
import io.jans.lock.service.trace.retrieve.TraceRetrievalService.ExportPage;
import io.jans.lock.service.trace.store.InMemoryTraceStore;
import io.jans.lock.service.trace.store.TraceKeys;
import io.jans.lock.service.trace.store.TraceStore;
import io.jans.lock.service.trace.testkit.StoredTraceRecordFactory;
import io.jans.lock.service.trace.testkit.TraceTestCrypto;

/**
 * {@link TraceRetrievalService#exportRecords} over {@link InMemoryTraceStore}: the stable upper
 * bound (receipt head, lowered below the lowest {@code PENDING} receipt), paging and the D9 orphan.
 */
class TraceRetrievalServiceExportTest {

	private static final String DOMAIN = "domain-1";

	private static final TraceKeys TRACE_KEYS = TraceTestCrypto.traceKeys();

	private InMemoryTraceStore store;

	private TraceRetrievalService service;

	@BeforeEach
	void setUp() throws Exception {
		store = new InMemoryTraceStore();
		service = serviceOver(store);
	}

	private static TraceRetrievalService serviceOver(TraceStore traceStore) throws Exception {
		TraceRetrievalService retrievalService = new TraceRetrievalService();
		Field field = TraceRetrievalService.class.getDeclaredField("traceStore");
		field.setAccessible(true);
		field.set(retrievalService, traceStore);
		return retrievalService;
	}

	private static TraceReceiptEntry receipt(String domainId, long seq, TraceReceiptState state) {
		String recordId = "record-" + seq;
		TraceReceiptEntry entity = new TraceReceiptEntry();
		entity.setDomainId(domainId);
		entity.setReceiptSeq(seq);
		entity.setReceivedAt(new Date(1000L + seq));
		entity.setReceivedAtMs(1000L + seq);
		entity.setProducerId("producer-1");
		entity.setRecordId(recordId);
		entity.setRecordKey(TRACE_KEYS.recordKey(new RecordIdentity(domainId, "producer-1", recordId)));
		entity.setContentDigest("sha256:" + String.format("%064d", seq));
		entity.setPrevReceiptHash(TraceConstants.ZERO_HASH);
		entity.setReceiptHash("sha256:" + String.format("%064d", seq));
		entity.setReceiptStateEnum(state);
		entity.setNodeId("node-1");
		entity.setCreationDate(new Date(1000L + seq));
		return entity;
	}

	private static StoredTraceRecord record(String domainId, long seq, String eventKind) {
		return StoredTraceRecordFactory.builder().domainId(domainId).recordId("record-" + seq)
				.contentDigest("sha256:" + String.format("%064d", seq)).receiptSequence(seq).sequenceNumber(seq)
				.eventKind(eventKind).build();
	}

	private void claim(long seq) throws Exception {
		store.insertReceipt(receipt(DOMAIN, seq, TraceReceiptState.PENDING));
	}

	private void commitWithRecord(long seq) throws Exception {
		commitWithRecord(seq, TraceConstants.EVENT_KIND_CAPABILITY_INVOKED);
	}

	private void commitWithRecord(long seq, String eventKind) throws Exception {
		store.insertReceipt(receipt(DOMAIN, seq, TraceReceiptState.COMMITTED));
		store.insertRecord(record(DOMAIN, seq, eventKind));
	}

	private static List<Long> sequences(ExportPage page) {
		return page.getRecords().stream().map(r -> r.getReceipt().getReceiptSequence()).collect(Collectors.toList());
	}

	private static long lastSequence(ExportPage page) {
		return page.getRecords().get(page.getRecords().size() - 1).getReceipt().getReceiptSequence();
	}

	@Test
	void testExportRecords_emptyDomain_emptyPage() {
		ExportPage page = service.exportRecords(DOMAIN, 0L, 10);

		assertTrue(page.getRecords().isEmpty());
		assertFalse(page.isHasMore());
	}

	@Test
	void testExportRecords_countBelowOne_rejected() {
		assertThrows(IllegalArgumentException.class, () -> service.exportRecords(DOMAIN, 0L, 0));
		assertThrows(IllegalArgumentException.class, () -> service.exportRecords(DOMAIN, 0L, -1));
	}

	@Test
	void testExportRecords_fullWalk_everyRecordOnceInOrder() throws Exception {
		for (long seq : new long[] { 4L, 1L, 5L, 3L, 2L, 7L, 6L }) {
			commitWithRecord(seq);
		}

		List<Long> walked = new ArrayList<>();
		long cursor = 0L;
		int pages = 0;
		ExportPage page;
		do {
			page = service.exportRecords(DOMAIN, cursor, 3);
			walked.addAll(sequences(page));
			if (!page.getRecords().isEmpty()) {
				cursor = lastSequence(page);
			}
			pages++;
		} while (page.isHasMore());

		assertEquals(Arrays.asList(1L, 2L, 3L, 4L, 5L, 6L, 7L), walked);
		assertEquals(3, pages);
		assertTrue(service.exportRecords(DOMAIN, cursor, 3).getRecords().isEmpty());
	}

	@Test
	void testExportRecords_hasMoreTrueOnlyWhenMoreStableRowsExist() throws Exception {
		commitWithRecord(1L);
		commitWithRecord(2L);
		commitWithRecord(3L);

		ExportPage first = service.exportRecords(DOMAIN, 0L, 2);
		assertEquals(Arrays.asList(1L, 2L), sequences(first));
		assertTrue(first.isHasMore());

		ExportPage exactFit = service.exportRecords(DOMAIN, 0L, 3);
		assertEquals(Arrays.asList(1L, 2L, 3L), sequences(exactFit));
		assertFalse(exactFit.isHasMore());

		ExportPage last = service.exportRecords(DOMAIN, 2L, 2);
		assertEquals(Arrays.asList(3L), sequences(last));
		assertFalse(last.isHasMore());
	}

	@Test
	void testExportRecords_cursorAtOrPastHead_emptyPage() throws Exception {
		commitWithRecord(1L);
		commitWithRecord(2L);

		assertTrue(service.exportRecords(DOMAIN, 2L, 10).getRecords().isEmpty());
		assertTrue(service.exportRecords(DOMAIN, 50L, 10).getRecords().isEmpty());
		assertFalse(service.exportRecords(DOMAIN, 2L, 10).isHasMore());
	}

	@Test
	void testExportRecords_pendingStopsPageBelowIt_hasMoreFalse() throws Exception {
		commitWithRecord(1L);
		commitWithRecord(2L);
		claim(3L);
		commitWithRecord(4L);
		commitWithRecord(5L);

		ExportPage page = service.exportRecords(DOMAIN, 0L, 10);

		assertEquals(Arrays.asList(1L, 2L), sequences(page));
		assertFalse(page.isHasMore());
		assertTrue(service.exportRecords(DOMAIN, 2L, 10).getRecords().isEmpty());
	}

	@Test
	void testExportRecords_pendingAtFirstSequence_emptyPage() throws Exception {
		claim(1L);
		commitWithRecord(2L);

		ExportPage page = service.exportRecords(DOMAIN, 0L, 10);

		assertTrue(page.getRecords().isEmpty());
		assertFalse(page.isHasMore());
	}

	@Test
	void testExportRecords_pendingSettledCommitted_nextCallContinuesFromSameCursor() throws Exception {
		commitWithRecord(1L);
		commitWithRecord(2L);
		claim(3L);
		commitWithRecord(4L);

		ExportPage held = service.exportRecords(DOMAIN, 0L, 10);
		long cursor = lastSequence(held);
		assertEquals(2L, cursor);

		store.insertRecord(record(DOMAIN, 3L, TraceConstants.EVENT_KIND_RUNTIME_EFFECT));
		store.settleReceipt(DOMAIN, 3L, TraceReceiptState.COMMITTED);

		ExportPage next = service.exportRecords(DOMAIN, cursor, 10);
		assertEquals(Arrays.asList(3L, 4L), sequences(next));
		assertFalse(next.isHasMore());
	}

	@Test
	void testExportRecords_voidWithoutRecord_skipped() throws Exception {
		commitWithRecord(1L);
		store.insertReceipt(receipt(DOMAIN, 2L, TraceReceiptState.VOID));
		commitWithRecord(3L);

		ExportPage page = service.exportRecords(DOMAIN, 0L, 10);

		assertEquals(Arrays.asList(1L, 3L), sequences(page));
		assertFalse(page.isHasMore());
	}

	@Test
	void testExportRecords_voidAtHead_noRecord_emptyAfterLastRecord() throws Exception {
		commitWithRecord(1L);
		store.insertReceipt(receipt(DOMAIN, 2L, TraceReceiptState.VOID));

		assertEquals(Arrays.asList(1L), sequences(service.exportRecords(DOMAIN, 0L, 10)));
		assertTrue(service.exportRecords(DOMAIN, 1L, 10).getRecords().isEmpty());
	}

	/**
	 * The state {@code TraceIngestionService.settleAfterInsert} leaves behind: the claim is
	 * {@code PENDING}, the repair timer voids it, the slow insert still lands, and the commit
	 * conflicts. The same store calls build it here.
	 */
	private void storeOrphanUnderVoid(long seq) throws Exception {
		claim(seq);
		store.settleReceipt(DOMAIN, seq, TraceReceiptState.VOID);
		store.insertRecord(record(DOMAIN, seq, TraceConstants.EVENT_KIND_CAPABILITY_INVOKED));
	}

	@Test
	void testExportRecords_orphanUnderVoid_returnedWhenCursorHasNotPassedIt() throws Exception {
		commitWithRecord(1L);
		storeOrphanUnderVoid(2L);
		commitWithRecord(3L);

		ExportPage page = service.exportRecords(DOMAIN, 0L, 10);

		assertEquals(Arrays.asList(1L, 2L, 3L), sequences(page));
		assertEquals(TraceReceiptState.VOID.name(), store.findReceipt(DOMAIN, 2L).get().getReceiptState());
	}

	@Test
	void testExportRecords_orphanBelowCursor_neverReturned() throws Exception {
		commitWithRecord(1L);
		claim(2L);
		commitWithRecord(3L);
		store.settleReceipt(DOMAIN, 2L, TraceReceiptState.VOID);

		ExportPage first = service.exportRecords(DOMAIN, 0L, 10);
		assertEquals(Arrays.asList(1L, 3L), sequences(first));
		long cursor = lastSequence(first);

		store.insertRecord(record(DOMAIN, 2L, TraceConstants.EVENT_KIND_CAPABILITY_INVOKED));
		commitWithRecord(4L);

		ExportPage second = service.exportRecords(DOMAIN, cursor, 10);
		assertEquals(Arrays.asList(4L), sequences(second));
	}

	@Test
	void testExportRecords_allEventKinds_returned() throws Exception {
		long seq = 0L;
		for (String kind : TraceConstants.EVENT_KINDS) {
			commitWithRecord(++seq, kind);
		}

		ExportPage page = service.exportRecords(DOMAIN, 0L, 100);

		assertEquals(TraceConstants.EVENT_KINDS.size(), page.getRecords().size());
		assertEquals(5, page.getRecords().size());
		assertEquals(new ArrayList<>(TraceConstants.EVENT_KINDS),
				page.getRecords().stream().map(StoredTraceRecord::getEventKind).collect(Collectors.toList()));
	}

	@Test
	void testExportRecords_otherDomain_neverReturnedAndDoesNotAffectBound() throws Exception {
		commitWithRecord(1L);
		commitWithRecord(2L);
		store.insertReceipt(receipt("other-domain", 1L, TraceReceiptState.PENDING));
		store.insertReceipt(receipt("other-domain", 9L, TraceReceiptState.COMMITTED));
		store.insertRecord(record("other-domain", 9L, TraceConstants.EVENT_KIND_CAPABILITY_INVOKED));

		assertEquals(Arrays.asList(1L, 2L), sequences(service.exportRecords(DOMAIN, 0L, 10)));
		assertTrue(service.exportRecords("other-domain", 0L, 10).getRecords().isEmpty());
	}

	@Test
	void testExportRecords_claimAddedAfterHeadRead_notReturnedInThatCall() throws Exception {
		commitWithRecord(1L);
		commitWithRecord(2L);
		commitWithRecord(3L);
		TraceStore racing = afterFindReceiptHead(store, () -> {
			try {
				claim(4L);
				store.insertRecord(record(DOMAIN, 4L, TraceConstants.EVENT_KIND_RUNTIME_EFFECT));
			} catch (Exception e) {
				throw new IllegalStateException(e);
			}
		});
		TraceRetrievalService racingService = serviceOver(racing);

		ExportPage page = racingService.exportRecords(DOMAIN, 0L, 10);

		assertEquals(Arrays.asList(1L, 2L, 3L), sequences(page));
		assertFalse(page.isHasMore());
		assertTrue(store.findReceipt(DOMAIN, 4L).isPresent());

		assertTrue(service.exportRecords(DOMAIN, 3L, 10).getRecords().isEmpty());
		store.settleReceipt(DOMAIN, 4L, TraceReceiptState.COMMITTED);
		assertEquals(Arrays.asList(4L), sequences(service.exportRecords(DOMAIN, 3L, 10)));
	}

	/** Delegating {@link TraceStore} which runs {@code hook} once, right after {@code findReceiptHead} returns. */
	private static TraceStore afterFindReceiptHead(TraceStore delegate, Runnable hook) {
		boolean[] fired = { false };
		return (TraceStore) Proxy.newProxyInstance(TraceStore.class.getClassLoader(), new Class<?>[] { TraceStore.class },
				(proxy, method, args) -> {
					Object result;
					try {
						result = method.invoke(delegate, args);
					} catch (InvocationTargetException e) {
						throw e.getCause();
					}
					if (method.getName().equals("findReceiptHead") && !fired[0]) {
						fired[0] = true;
						hook.run();
					}
					return result;
				});
	}

}
