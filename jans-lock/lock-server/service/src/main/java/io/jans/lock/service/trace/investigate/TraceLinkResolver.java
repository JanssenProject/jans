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

import io.jans.lock.service.trace.TraceConstants;
import io.jans.lock.service.trace.model.ExecutionIdentity;
import io.jans.lock.service.trace.model.RecordIdentity;
import io.jans.lock.service.trace.model.StoredTraceRecord;
import io.jans.lock.service.trace.model.TokenRef;
import io.jans.lock.service.trace.store.TraceKeys;
import io.jans.lock.service.trace.store.TraceStore;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Computes, at query time, the link status between the records of the evidence chain (MVP+1 §5, §7.2;
 * LOCK-11 to LOCK-15, LOCK-17). Nothing is stored: a record that arrives later changes the status on
 * the next query, and a missing edge is never inferred. Every lookup is scoped to the evidence domain of
 * the record the link starts from. {@code removed/retention} (LOCK-16) is not produced: evidence
 * retention does not exist yet.
 *
 * <p>Choices where the contract is silent:
 * <ul>
 * <li>Decision link: several {@code authorized} parents give {@code conflict/multiple_candidates}
 * (a demo simplification; the demo gateway sends one). The parent is not checked for its event kind.</li>
 * <li>Bootstrap link: the token check applies to {@code CAPABILITY_INVOKED} records only. The
 * bootstrap is found among at most {@value #EXECUTION_SCAN_LIMIT} records of the execution, filtered to
 * {@code EXECUTION_STARTED}; a longer execution can hide a bootstrap.</li>
 * <li>Authentication link of an execution whose bootstrap is missing or ambiguous is
 * {@code pending/record_not_received}: the link cannot be followed yet. When the bootstrap is present it
 * is followed whatever the bootstrap link status.</li>
 * <li>A record without an execution pair has a bootstrap link {@code pending/no_reference}.</li>
 * <li>Session comparison: a missing session pair on either side is a {@code session_mismatch}.</li>
 * <li>Several {@code authenticated_by} parents (ingestion allows one) give
 * {@code conflict/multiple_candidates}.</li>
 * </ul>
 *
 * @author Yuriy Movchan
 */
@ApplicationScoped
public class TraceLinkResolver {

	/** Upper bound of the records of one execution read to find its bootstrap record. */
	public static final int EXECUTION_SCAN_LIMIT = 1000;

	public static final String RELATIONSHIP_AUTHORIZED = "authorized";

	@Inject
	private TraceStore traceStore;

	@Inject
	private TraceKeys traceKeys;

	public TraceLinkResolver() {
	}

	public TraceLinkResolver(TraceStore traceStore, TraceKeys traceKeys) {
		this.traceStore = traceStore;
		this.traceKeys = traceKeys;
	}

	/**
	 * Invocation to decision (LOCK-13): the {@code authorized} parent of {@code invocation}.
	 *
	 * @return {@code pending/no_reference} without an {@code authorized} parent;
	 *         {@code conflict/multiple_candidates} with several; {@code pending/record_not_received}
	 *         when the parent is not stored; {@code conflict/execution_mismatch} when the execution
	 *         pair of the parent differs from that of the invocation or either is missing; otherwise
	 *         {@code resolved}
	 */
	public TraceLink resolveDecisionLink(StoredTraceRecord invocation) {
		Objects.requireNonNull(invocation, "invocation");
		List<TraceRecordView.ParentRef> authorized = TraceRecordView.of(invocation).getParents(RELATIONSHIP_AUTHORIZED);
		if (authorized.isEmpty()) {
			return TraceLink.pending(LinkReason.NO_REFERENCE, null);
		}
		if (authorized.size() > 1) {
			return TraceLink.conflict(LinkReason.MULTIPLE_CANDIDATES, null, null);
		}
		RecordRef ref = authorized.get(0).toRecordRef();
		StoredTraceRecord decision = findParent(invocation, ref);
		if (decision == null) {
			return TraceLink.pending(LinkReason.RECORD_NOT_RECEIVED, ref);
		}
		ExecutionIdentity own = invocation.getExecution();
		ExecutionIdentity other = decision.getExecution();
		if (own == null || other == null || !own.equals(other)) {
			return TraceLink.conflict(LinkReason.EXECUTION_MISMATCH, ref, decision);
		}
		return TraceLink.resolved(decision);
	}

	/**
	 * Execution to bootstrap (LOCK-14) for any record with an execution pair.
	 *
	 * @return the bootstrap link of {@link #resolveExecutionLinks(StoredTraceRecord)}
	 */
	public TraceLink resolveBootstrapLink(StoredTraceRecord record) {
		return resolveExecutionLinks(record).getBootstrapLink();
	}

	/**
	 * Bootstrap to authentication (LOCK-15): the {@code authenticated_by} parent of {@code bootstrap}.
	 *
	 * @return {@code pending/no_reference} without such a parent; {@code pending/record_not_received}
	 *         when it is not stored; {@code conflict/wrong_parent_kind} when it is not an
	 *         {@code AUTHENTICATION_EVENT}; {@code conflict/session_mismatch} when its session pair
	 *         differs from that of the bootstrap; otherwise {@code resolved}
	 */
	public TraceLink resolveAuthenticationLink(StoredTraceRecord bootstrap) {
		Objects.requireNonNull(bootstrap, "bootstrap");
		TraceRecordView view = TraceRecordView.of(bootstrap);
		List<TraceRecordView.ParentRef> parents = view.getParents(TraceConstants.RELATIONSHIP_AUTHENTICATED_BY);
		if (parents.isEmpty()) {
			return TraceLink.pending(LinkReason.NO_REFERENCE, null);
		}
		if (parents.size() > 1) {
			return TraceLink.conflict(LinkReason.MULTIPLE_CANDIDATES, null, null);
		}
		RecordRef ref = parents.get(0).toRecordRef();
		StoredTraceRecord authentication = findParent(bootstrap, ref);
		if (authentication == null) {
			return TraceLink.pending(LinkReason.RECORD_NOT_RECEIVED, ref);
		}
		if (!TraceConstants.EVENT_KIND_AUTHENTICATION_EVENT.equals(authentication.getEventKind())) {
			return TraceLink.conflict(LinkReason.WRONG_PARENT_KIND, ref, authentication);
		}
		TraceRecordView parentView = TraceRecordView.of(authentication);
		if (!view.hasSessionPair() || !parentView.hasSessionPair()
				|| !view.getSessionId().equals(parentView.getSessionId())
				|| !view.getSessionIssuer().equals(parentView.getSessionIssuer())) {
			return TraceLink.conflict(LinkReason.SESSION_MISMATCH, ref, authentication);
		}
		return TraceLink.resolved(authentication);
	}

	/**
	 * Execution to bootstrap and bootstrap to authentication for {@code record}, with one bootstrap
	 * lookup (LOCK-14, LOCK-15). The bootstrap records are the {@code EXECUTION_STARTED} records with the
	 * execution identity of {@code record}: none gives {@code pending/record_not_received}, several
	 * {@code conflict/multiple_candidates}. With exactly one, a {@code CAPABILITY_INVOKED} record whose
	 * {@code tokens[]} does not contain the bootstrap {@code issued_token_ref} gets
	 * {@code conflict/token_mismatch}; tokens match with {@link TraceKeys#tokenKey}, so on
	 * {@code (issuer, jti)} or on {@code (issuer, fingerprint)} and never on {@code token_type}.
	 */
	public ExecutionLinks resolveExecutionLinks(StoredTraceRecord record) {
		Objects.requireNonNull(record, "record");
		TraceLink notFollowable = TraceLink.pending(LinkReason.RECORD_NOT_RECEIVED, null);
		ExecutionIdentity execution = record.getExecution();
		if (execution == null) {
			return new ExecutionLinks(TraceLink.pending(LinkReason.NO_REFERENCE, null), notFollowable, null);
		}
		List<StoredTraceRecord> bootstraps = findBootstraps(execution);
		if (bootstraps.isEmpty()) {
			return new ExecutionLinks(TraceLink.pending(LinkReason.RECORD_NOT_RECEIVED, null), notFollowable, null);
		}
		if (bootstraps.size() > 1) {
			return new ExecutionLinks(TraceLink.conflict(LinkReason.MULTIPLE_CANDIDATES, null, null), notFollowable,
					null);
		}
		StoredTraceRecord bootstrap = bootstraps.get(0);
		TraceLink bootstrapLink = TraceLink.resolved(bootstrap);
		if (TraceConstants.EVENT_KIND_CAPABILITY_INVOKED.equals(record.getEventKind())
				&& !containsIssuedToken(record, bootstrap)) {
			bootstrapLink = TraceLink.conflict(LinkReason.TOKEN_MISMATCH, TraceLink.refOf(bootstrap), bootstrap);
		}
		return new ExecutionLinks(bootstrapLink, resolveAuthenticationLink(bootstrap), bootstrap);
	}

	private List<StoredTraceRecord> findBootstraps(ExecutionIdentity execution) {
		List<StoredTraceRecord> records = traceStore.findRecordsByExecution(execution, 0, EXECUTION_SCAN_LIMIT);
		List<StoredTraceRecord> result = new ArrayList<>();
		for (StoredTraceRecord candidate : records) {
			if (TraceConstants.EVENT_KIND_EXECUTION_STARTED.equals(candidate.getEventKind())) {
				result.add(candidate);
			}
		}
		return Collections.unmodifiableList(result);
	}

	private StoredTraceRecord findParent(StoredTraceRecord child, RecordRef ref) {
		RecordIdentity identity = new RecordIdentity(child.getIdentity().getDomainId(), ref.getProducerId(),
				ref.getRecordId());
		return traceStore.findRecord(identity).orElse(null);
	}

	private boolean containsIssuedToken(StoredTraceRecord invocation, StoredTraceRecord bootstrap) {
		String domain = invocation.getIdentity().getDomainId();
		String issuedKey = tokenKeyOrNull(domain, TraceRecordView.of(bootstrap).getIssuedTokenRef());
		if (issuedKey == null) {
			return false;
		}
		for (TokenRef token : invocation.getTokenRefs()) {
			if (issuedKey.equals(tokenKeyOrNull(domain, token))) {
				return true;
			}
		}
		return false;
	}

	private String tokenKeyOrNull(String domain, TokenRef token) {
		if (token == null || token.getIssuer() == null || (token.getJti() == null && token.getFingerprint() == null)) {
			return null;
		}
		return traceKeys.tokenKey(domain, token);
	}

}
