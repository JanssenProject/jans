/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.trace.retrieve;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.stream.Collectors;

import org.apache.commons.lang3.StringUtils;

import io.jans.lock.model.error.TraceErrorResponseType;
import io.jans.lock.model.trace.entity.TraceReceiptEntry;
import io.jans.lock.service.trace.error.TraceConflictException;
import io.jans.lock.service.trace.error.TraceValidationException;
import io.jans.lock.service.trace.model.ExecutionIdentity;
import io.jans.lock.service.trace.model.PolicyRecordQuery;
import io.jans.lock.service.trace.model.ReceiptHead;
import io.jans.lock.service.trace.model.RecordIdentity;
import io.jans.lock.service.trace.model.StoredTraceRecord;
import io.jans.lock.service.trace.store.TraceStore;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Domain-scoped TRACE record/execution retrieval (design §11.2, §11.3), extracted out of
 * {@code TraceRestWebServiceImpl} so the acceptance suite's {@code TraceTestHarness} can
 * call the exact same logic the REST layer uses instead of re-implementing bare-id ambiguity and
 * domain scoping.
 *
 * @author Yuriy Movchan
 */
@ApplicationScoped
public class TraceRetrievalService {

	public static final String REASON_RECORD_NOT_FOUND = "record_not_found";

	public static final String REASON_EXECUTION_NOT_FOUND = "execution_not_found";

	public static final String REASON_MULTIPLE_PRODUCERS = "multiple_producers";

	public static final String REASON_MULTIPLE_AUTHORITIES = "multiple_authorities";

	@Inject
	private TraceStore traceStore;

	/**
	 * @throws TraceValidationException {@code record_not_found} (404) when nothing matches
	 * @throws TraceConflictException   {@code ambiguous_identifier} (409) when {@code producerId} is
	 *                                  blank and more than one producer owns {@code recordId} in the
	 *                                  domain
	 */
	public StoredTraceRecord findRecord(String domainId, String recordId, String producerId) {
		if (StringUtils.isNotBlank(producerId)) {
			RecordIdentity identity = new RecordIdentity(domainId, producerId, recordId);
			return traceStore.findRecord(identity).orElseThrow(
					() -> new TraceValidationException(TraceErrorResponseType.RECORD_NOT_FOUND, REASON_RECORD_NOT_FOUND));
		}

		List<StoredTraceRecord> candidates = traceStore.findRecordsByBareRecordId(domainId, recordId);
		if (candidates.isEmpty()) {
			throw new TraceValidationException(TraceErrorResponseType.RECORD_NOT_FOUND, REASON_RECORD_NOT_FOUND);
		}
		long distinctProducers = candidates.stream().map(r -> r.getIdentity().getProducerId()).distinct().count();
		if (distinctProducers > 1) {
			throw new TraceConflictException(TraceErrorResponseType.AMBIGUOUS_IDENTIFIER, REASON_MULTIPLE_PRODUCERS);
		}
		return candidates.get(0);
	}

	/**
	 * The state name of the receipt entry at {@code record}'s chain position, or {@code null} when
	 * no receipt row exists there. A visible record carries a {@code COMMITTED} receipt, or a
	 * {@code PENDING} one during the short window before the claim is settled; a {@code VOID}
	 * entry never belongs to a stored record (design §9).
	 */
	public String findReceiptState(StoredTraceRecord stored) {
		return traceStore.findReceipt(stored.getIdentity().getDomainId(), stored.getReceipt().getReceiptSequence())
				.map(TraceReceiptEntry::getReceiptState).orElse(null);
	}

	/**
	 * {@link #findReceiptState} for a page of records, with one store lookup per evidence domain.
	 *
	 * @return receipt state names by record identity; a record without a receipt row is absent
	 */
	public Map<RecordIdentity, String> findReceiptStates(List<StoredTraceRecord> records) {
		Map<String, List<StoredTraceRecord>> byDomain = records.stream()
				.collect(Collectors.groupingBy(r -> r.getIdentity().getDomainId()));
		Map<RecordIdentity, String> states = new HashMap<>();
		byDomain.forEach((domainId, domainRecords) -> {
			Map<Long, String> bySequence = new HashMap<>();
			traceStore.findReceipts(domainId, domainRecords.stream().map(r -> r.getReceipt().getReceiptSequence())
					.collect(Collectors.toList()))
					.forEach(receipt -> bySequence.put(receipt.getReceiptSeq(), receipt.getReceiptState()));
			domainRecords.forEach(r -> {
				String state = bySequence.get(r.getReceipt().getReceiptSequence());
				if (state != null) {
					states.put(r.getIdentity(), state);
				}
			});
		});
		return states;
	}

	/**
	 * @param executionAuthority the {@code execution_authority} query parameter, or blank to resolve
	 *                           it from the domain's records
	 * @throws TraceValidationException {@code execution_not_found} (404) when nothing matches
	 * @throws TraceConflictException   {@code ambiguous_identifier} (409) when {@code executionAuthority}
	 *                                  is blank and more than one authority owns
	 *                                  {@code traceExecutionId} in the domain
	 */
	public ExecutionResult getExecution(String domainId, String traceExecutionId, String executionAuthority, int start,
			int count) {
		String authority = StringUtils.isNotBlank(executionAuthority) ? executionAuthority
				: resolveSoleAuthority(domainId, traceExecutionId);

		ExecutionIdentity exec = new ExecutionIdentity(domainId, authority, traceExecutionId);
		List<StoredTraceRecord> records = traceStore.findRecordsByExecution(exec, start, count);
		if (records.isEmpty() && start == 0) {
			throw new TraceValidationException(TraceErrorResponseType.EXECUTION_NOT_FOUND, REASON_EXECUTION_NOT_FOUND);
		}
		return new ExecutionResult(authority, records);
	}

	/**
	 * @return the domain's records naming the queried policy store release, in receipt order; an
	 *         empty list when nothing matches
	 */
	public List<StoredTraceRecord> findRecordsByPolicy(String domainId, PolicyRecordQuery query, int start,
			int count) {
		return traceStore.findRecordsByPolicy(domainId, query, start, count);
	}

	/**
	 * One page of the domain's records for bulk export, ascending by receipt sequence, any event kind.
	 * The page never reaches past the stable upper bound: the receipt head, lowered to just below the
	 * lowest {@code PENDING} receipt at or under it. Every receipt up to that bound is settled, so
	 * every record there is already visible and a cursor that moves past it cannot skip a record. A
	 * stuck {@code PENDING} receipt holds the export until the repair timer settles it. A record stored
	 * under a {@code VOID} receipt after the cursor passed its sequence is never returned.
	 *
	 * @param afterSeq the receipt sequence of the last record already exported, {@code 0} for the first
	 *                 page
	 * @param count    page size, at least 1
	 * @return up to {@code count} records with receipt sequence above {@code afterSeq}; {@code hasMore}
	 *         is {@code true} when more records are stable right now
	 * @throws IllegalArgumentException when {@code count} is below 1
	 */
	public ExportPage exportRecords(String domainId, long afterSeq, int count) {
		if (count < 1) {
			throw new IllegalArgumentException("count must be at least 1: " + count);
		}
		Optional<ReceiptHead> head = traceStore.findReceiptHead(domainId);
		if (!head.isPresent()) {
			return ExportPage.EMPTY;
		}
		long headSeq = head.get().getReceiptSequence();
		OptionalLong lowestPending = traceStore.findLowestPendingReceiptSequence(domainId, headSeq);
		long upper = lowestPending.isPresent() ? lowestPending.getAsLong() - 1 : headSeq;
		if (afterSeq >= upper) {
			return ExportPage.EMPTY;
		}
		List<StoredTraceRecord> records = traceStore.findRecordsByReceiptRange(domainId, afterSeq, upper, count + 1);
		if (records.size() > count) {
			return new ExportPage(new ArrayList<>(records.subList(0, count)), true);
		}
		return new ExportPage(records, false);
	}

	private String resolveSoleAuthority(String domainId, String traceExecutionId) {
		List<String> authorities = traceStore.findExecutionAuthorities(domainId, traceExecutionId);
		if (authorities.isEmpty()) {
			throw new TraceValidationException(TraceErrorResponseType.EXECUTION_NOT_FOUND, REASON_EXECUTION_NOT_FOUND);
		}
		if (authorities.size() > 1) {
			throw new TraceConflictException(TraceErrorResponseType.AMBIGUOUS_IDENTIFIER, REASON_MULTIPLE_AUTHORITIES);
		}
		return authorities.get(0);
	}

	/** The resolved {@code execution_authority} together with its records in receipt order. */
	public static final class ExecutionResult {

		private final String executionAuthority;

		private final List<StoredTraceRecord> records;

		public ExecutionResult(String executionAuthority, List<StoredTraceRecord> records) {
			this.executionAuthority = executionAuthority;
			this.records = records;
		}

		public String getExecutionAuthority() {
			return executionAuthority;
		}

		public List<StoredTraceRecord> getRecords() {
			return records;
		}

	}

	/** A page of {@link #exportRecords}: the records in receipt order and whether more are stable now. */
	public static final class ExportPage {

		static final ExportPage EMPTY = new ExportPage(Collections.emptyList(), false);

		private final List<StoredTraceRecord> records;

		private final boolean hasMore;

		public ExportPage(List<StoredTraceRecord> records, boolean hasMore) {
			this.records = records;
			this.hasMore = hasMore;
		}

		public List<StoredTraceRecord> getRecords() {
			return records;
		}

		public boolean isHasMore() {
			return hasMore;
		}

	}

}
