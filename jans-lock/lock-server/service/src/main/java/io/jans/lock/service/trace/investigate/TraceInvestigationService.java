/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.trace.investigate;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import io.jans.lock.service.trace.TraceConstants;
import io.jans.lock.service.trace.model.StoredTraceRecord;
import io.jans.lock.service.trace.store.TraceKeys;
import io.jans.lock.service.trace.store.TraceStore;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Builds the item views of the two investigation queries (MVP+1 §7.4, LOCK-21, LOCK-22) from the
 * indexes and {@link TraceLinkResolver}. The REST layer adds parameter checks, the period, paging and
 * the wire shape; this class keeps the store order {@code (signed_at, record key)}. Links are computed
 * per item with their own store lookups (N+1, shortcut С6 of the plan); the demo pages hold few items.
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
	 * Executions started by a person (LOCK-21): the {@code EXECUTION_STARTED} records found through the
	 * initiator index of {@code (issuer, sub)}, with {@code signed_at} in
	 * {@code [fromSecInclusive, toSecExclusive)}, in store order, at most {@code limit}.
	 */
	public List<ExecutionItem> findExecutionsByInitiator(String domainId, String issuer, String sub,
			long fromSecInclusive, long toSecExclusive, int limit) {
		String key = traceKeys.initiatorKey(domainId, issuer, sub);
		List<ExecutionItem> items = new ArrayList<>();
		for (StoredTraceRecord record : traceStore.findRecordsByIndexKey(domainId, key, fromSecInclusive,
				toSecExclusive, limit)) {
			if (TraceConstants.EVENT_KIND_EXECUTION_STARTED.equals(record.getEventKind())) {
				items.add(buildExecutionItem(record));
			}
		}
		return items;
	}

	/**
	 * Invocations on a resource (LOCK-22): the {@code CAPABILITY_INVOKED} records found through the
	 * resource index of {@code (resourceType, resourceId)}, with {@code signed_at} in
	 * {@code [fromSecInclusive, toSecExclusive)}, in store order, at most {@code limit}.
	 */
	public List<InvocationItem> findInvocationsByResource(String domainId, String resourceType, String resourceId,
			long fromSecInclusive, long toSecExclusive, int limit) {
		String key = traceKeys.resourceKey(domainId, resourceType, resourceId);
		List<InvocationItem> items = new ArrayList<>();
		for (StoredTraceRecord record : traceStore.findRecordsByIndexKey(domainId, key, fromSecInclusive,
				toSecExclusive, limit)) {
			if (TraceConstants.EVENT_KIND_CAPABILITY_INVOKED.equals(record.getEventKind())) {
				items.add(buildInvocationItem(record));
			}
		}
		return items;
	}

	/** @param bootstrap an {@code EXECUTION_STARTED} record */
	public ExecutionItem buildExecutionItem(StoredTraceRecord bootstrap) {
		Objects.requireNonNull(bootstrap, "bootstrap");
		TraceRecordView view = TraceRecordView.of(bootstrap);
		return new ExecutionItem(
				bootstrap.getExecution() == null ? null : bootstrap.getExecution().getExecutionAuthority(),
				bootstrap.getExecution() == null ? null : bootstrap.getExecution().getTraceExecutionId(),
				bootstrap.getSignedAt(), view.getWorkloadId(), view.getSessionIssuer(), view.getSessionId(),
				TraceLink.refOf(bootstrap), linkResolver.resolveAuthenticationLink(bootstrap));
	}

	/**
	 * @param invocation a {@code CAPABILITY_INVOKED} record
	 * @return the item; its initiator is set only when the bootstrap link is {@code resolved}, it is
	 *         {@code null} for a pending or conflicting bootstrap link
	 */
	public InvocationItem buildInvocationItem(StoredTraceRecord invocation) {
		Objects.requireNonNull(invocation, "invocation");
		TraceRecordView view = TraceRecordView.of(invocation);
		TraceLink decision = linkResolver.resolveDecisionLink(invocation);
		ExecutionLinks execution = linkResolver.resolveExecutionLinks(invocation);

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
