/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.trace.investigate;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

import io.jans.lock.service.trace.model.IndexPosition;
import io.jans.lock.service.trace.model.StoredTraceRecord;
import io.jans.lock.service.trace.store.TraceKeys;
import io.jans.lock.service.trace.store.TraceStore;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Builds the item views of the two investigation queries (MVP+1 §7.4, LOCK-21, LOCK-22) from the
 * indexes and {@link TraceLinkResolver}. The REST layer adds parameter checks, the period, the cursor
 * encoding and the wire shape; this class pages by keyset in the store order
 * {@code (signed_at, record key)}. The data the links of a page read is prefetched with a constant
 * number of store calls, then every item is built from it.
 *
 * @author Yuriy Movchan
 */
@ApplicationScoped
public class TraceInvestigationService {

	@Inject
	private TraceStore traceStore;

	@Inject
	private TraceKeys traceKeys;

	@Inject
	private TraceLinkResolver linkResolver;

	public TraceInvestigationService() {
	}

	public TraceInvestigationService(TraceStore traceStore, TraceKeys traceKeys, TraceLinkResolver linkResolver) {
		this.traceStore = traceStore;
		this.traceKeys = traceKeys;
		this.linkResolver = linkResolver;
	}

	/**
	 * Executions started by a person (LOCK-21): the records found through the initiator index of
	 * {@code (issuer, sub)}, with {@code signed_at} in {@code [fromSecInclusive, toSecExclusive)},
	 * strictly after {@code after} when it is not {@code null}, in store order, at most {@code limit}
	 * per page. The initiator index is written only for {@code EXECUTION_STARTED} records.
	 */
	public InvestigationPage<ExecutionItem> findExecutionsByInitiator(String domainId, String issuer, String sub,
			long fromSecInclusive, long toSecExclusive, IndexPosition after, int limit) {
		String key = traceKeys.initiatorKey(domainId, issuer, sub);
		return page(domainId, key, fromSecInclusive, toSecExclusive, after, limit, records -> {
			TraceLinkResolver.LinkPrefetch prefetch = linkResolver.prefetchAuthenticationLinks(records);
			return record -> buildExecutionItem(record, prefetch);
		});
	}

	/**
	 * Invocations on a resource (LOCK-22): the records found through the resource index of
	 * {@code (resourceType, resourceId)}, with {@code signed_at} in
	 * {@code [fromSecInclusive, toSecExclusive)}, strictly after {@code after} when it is not
	 * {@code null}, in store order, at most {@code limit} per page. The resource index is written only
	 * for {@code CAPABILITY_INVOKED} records.
	 */
	public InvestigationPage<InvocationItem> findInvocationsByResource(String domainId, String resourceType,
			String resourceId, long fromSecInclusive, long toSecExclusive, IndexPosition after, int limit) {
		String key = traceKeys.resourceKey(domainId, resourceType, resourceId);
		return page(domainId, key, fromSecInclusive, toSecExclusive, after, limit, records -> {
			TraceLinkResolver.LinkPrefetch prefetch = linkResolver.prefetchInvocationLinks(records);
			return record -> buildInvocationItem(record, prefetch);
		});
	}

	private <T> InvestigationPage<T> page(String domainId, String indexKey, long fromSecInclusive,
			long toSecExclusive, IndexPosition after, int limit,
			Function<List<StoredTraceRecord>, Function<StoredTraceRecord, T>> itemBuilderFactory) {
		if (limit <= 0) {
			return new InvestigationPage<>(Collections.emptyList(), null, false);
		}
		List<StoredTraceRecord> records = traceStore.findRecordsByIndexKey(domainId, indexKey, fromSecInclusive,
				toSecExclusive, after, limit + 1);
		boolean hasMore = records.size() > limit;
		List<StoredTraceRecord> pageRecords = hasMore ? records.subList(0, limit) : records;
		Function<StoredTraceRecord, T> itemBuilder = itemBuilderFactory.apply(pageRecords);
		List<T> items = new ArrayList<>(pageRecords.size());
		for (StoredTraceRecord record : pageRecords) {
			items.add(itemBuilder.apply(record));
		}
		IndexPosition last = null;
		if (!pageRecords.isEmpty()) {
			StoredTraceRecord lastRecord = pageRecords.get(pageRecords.size() - 1);
			last = new IndexPosition(lastRecord.getSignedAt(), traceKeys.recordKey(lastRecord.getIdentity()));
		}
		return new InvestigationPage<>(items, last, hasMore);
	}

	/** @param bootstrap an {@code EXECUTION_STARTED} record */
	public ExecutionItem buildExecutionItem(StoredTraceRecord bootstrap) {
		return buildExecutionItem(bootstrap, null);
	}

	private ExecutionItem buildExecutionItem(StoredTraceRecord bootstrap, TraceLinkResolver.LinkPrefetch prefetch) {
		Objects.requireNonNull(bootstrap, "bootstrap");
		TraceRecordView view = TraceRecordView.of(bootstrap);
		return new ExecutionItem(
				bootstrap.getExecution() == null ? null : bootstrap.getExecution().getExecutionAuthority(),
				bootstrap.getExecution() == null ? null : bootstrap.getExecution().getTraceExecutionId(),
				bootstrap.getSignedAt(), view.getWorkloadId(), view.getSessionIssuer(), view.getSessionId(),
				TraceLink.refOf(bootstrap), prefetch == null ? linkResolver.resolveAuthenticationLink(bootstrap)
						: linkResolver.resolveAuthenticationLink(bootstrap, prefetch));
	}

	/**
	 * @param invocation a {@code CAPABILITY_INVOKED} record
	 * @return the item; its initiator is set only when the bootstrap link is {@code resolved}, it is
	 *         {@code null} for a pending, conflicting or removed bootstrap link. Every link that is not
	 *         resolved, {@code removed/retention} included, adds one finding
	 */
	public InvocationItem buildInvocationItem(StoredTraceRecord invocation) {
		return buildInvocationItem(invocation, null);
	}

	private InvocationItem buildInvocationItem(StoredTraceRecord invocation, TraceLinkResolver.LinkPrefetch prefetch) {
		Objects.requireNonNull(invocation, "invocation");
		TraceRecordView view = TraceRecordView.of(invocation);
		TraceLink decision = prefetch == null ? linkResolver.resolveDecisionLink(invocation)
				: linkResolver.resolveDecisionLink(invocation, prefetch);
		ExecutionLinks execution = prefetch == null ? linkResolver.resolveExecutionLinks(invocation)
				: linkResolver.resolveExecutionLinks(invocation, prefetch);

		TraceRecordView.HumanIdentity initiator = execution.getBootstrap() == null || !execution.getBootstrapLink().isResolved() ? null
				: TraceRecordView.of(execution.getBootstrap()).getHumanSponsor();
		TraceRecordView.Invocation fact = view.getInvocation();

		List<TraceFinding> findings = new ArrayList<>();
		addFinding(findings, LinkKind.DECISION, decision);
		addFinding(findings, LinkKind.BOOTSTRAP, execution.getBootstrapLink());
		addFinding(findings, LinkKind.AUTHENTICATION, execution.getAuthenticationLink());

		return new InvocationItem(TraceLink.refOf(invocation), invocation.getSignedAt(),
				fact == null ? null : fact.getAction(), fact == null ? null : fact.getOutcome(), view.getWorkloadId(),
				invocation.getExecution() == null ? null : invocation.getExecution().getExecutionAuthority(),
				invocation.getExecution() == null ? null : invocation.getExecution().getTraceExecutionId(), initiator,
				decision, execution.getBootstrapLink(), execution.getAuthenticationLink(), findings);
	}

	private static void addFinding(List<TraceFinding> findings, LinkKind kind, TraceLink link) {
		if (!link.isResolved()) {
			findings.add(new TraceFinding(kind, link.getStatus(), link.getReason()));
		}
	}

}
