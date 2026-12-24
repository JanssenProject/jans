/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.trace.investigate;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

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
 * the record the link starts from.
 *
 * <p>Evidence retention (LOCK-16) leaves a tombstone row for every removed record, so a target that was
 * received is always found. When the target row is a tombstone the link is {@code removed/retention} with
 * {@code record} set to the target, and no check that needs content (execution pair, event kind, session,
 * token) runs. When the bootstrap is a tombstone, its {@code authenticated_by} reference is gone with its
 * content: the authentication link is {@code removed/retention} without {@code record}. A target without a
 * row stays {@code pending/record_not_received}, so a removed record is never mistaken for one that was
 * never received. Several bootstrap candidates stay {@code conflict/multiple_candidates} whether or not
 * some are tombstones. Links are computed for records that hold their content: a tombstone has no index
 * keys, so it is never an investigation item.
 *
 * <p>Choices where the contract is silent:
 * <ul>
 * <li>Decision link: several {@code authorized} parents give {@code conflict/multiple_candidates}
 * (a demo simplification; the demo gateway sends one). The parent is not checked for its event kind.</li>
 * <li>Bootstrap link: the token check applies to {@code CAPABILITY_INVOKED} records only. The
 * bootstrap is queried by execution pair and event kind {@code EXECUTION_STARTED}, at most
 * {@value #BOOTSTRAP_CANDIDATE_LIMIT} candidates (zero, one, or more than one is all the link needs), so a
 * bootstrap received after any number of other records of the execution is found.</li>
 * <li>Authentication link of an execution whose bootstrap is missing or ambiguous is
 * {@code pending/record_not_received}: the link cannot be followed yet. When the bootstrap is present it
 * is followed whatever the bootstrap link status.</li>
 * <li>A record without an execution pair has a bootstrap link {@code pending/no_reference}.</li>
 * <li>Session comparison: a missing session pair on either side is a {@code session_mismatch}.</li>
 * <li>Several {@code authenticated_by} parents (ingestion allows one) give
 * {@code conflict/multiple_candidates}.</li>
 * </ul>
 *
 * <p>The decision rules exist once and read their data through a {@code Lookup}. The single-record
 * methods look the parents and bootstraps up in the store, one call each. The methods taking a
 * {@link LinkPrefetch} read the data a page of records needs, loaded up front in a constant number of
 * store calls by {@link #prefetchInvocationLinks} or {@link #prefetchAuthenticationLinks}.
 *
 * @author Yuriy Movchan
 */
@ApplicationScoped
public class TraceLinkResolver {

	/** Bootstrap candidates read for one execution: two are enough to tell a conflict from a single bootstrap. */
	public static final int BOOTSTRAP_CANDIDATE_LIMIT = 2;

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
	 *         when the parent is not stored; {@code removed/retention} when the parent is a tombstone;
	 *         {@code conflict/execution_mismatch} when the execution
	 *         pair of the parent differs from that of the invocation or either is missing; otherwise
	 *         {@code resolved}
	 */
	public TraceLink resolveDecisionLink(StoredTraceRecord invocation) {
		return decisionLink(invocation, storeLookup);
	}

	/** Same rules as {@link #resolveDecisionLink(StoredTraceRecord)}, over prefetched data. */
	public TraceLink resolveDecisionLink(StoredTraceRecord invocation, LinkPrefetch prefetch) {
		return decisionLink(invocation, Objects.requireNonNull(prefetch, "prefetch"));
	}

	private TraceLink decisionLink(StoredTraceRecord invocation, Lookup lookup) {
		Objects.requireNonNull(invocation, "invocation");
		List<TraceRecordView.ParentRef> authorized = TraceRecordView.of(invocation).getParents(RELATIONSHIP_AUTHORIZED);
		if (authorized.isEmpty()) {
			return TraceLink.pending(LinkReason.NO_REFERENCE, null);
		}
		if (authorized.size() > 1) {
			return TraceLink.conflict(LinkReason.MULTIPLE_CANDIDATES, null, null);
		}
		RecordRef ref = authorized.get(0).toRecordRef();
		StoredTraceRecord decision = lookup.parent(parentIdentity(invocation, ref));
		if (decision == null) {
			return TraceLink.pending(LinkReason.RECORD_NOT_RECEIVED, ref);
		}
		if (decision.isRemoved()) {
			return TraceLink.removed(ref);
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
	 * @return {@code removed/retention} without {@code record} when {@code bootstrap} is a tombstone;
	 *         {@code pending/no_reference} without such a parent; {@code pending/record_not_received}
	 *         when it is not stored; {@code removed/retention} when it is a tombstone;
	 *         {@code conflict/wrong_parent_kind} when it is not an
	 *         {@code AUTHENTICATION_EVENT}; {@code conflict/session_mismatch} when its session pair
	 *         differs from that of the bootstrap; otherwise {@code resolved}
	 */
	public TraceLink resolveAuthenticationLink(StoredTraceRecord bootstrap) {
		return authenticationLink(bootstrap, storeLookup);
	}

	/** Same rules as {@link #resolveAuthenticationLink(StoredTraceRecord)}, over prefetched data. */
	public TraceLink resolveAuthenticationLink(StoredTraceRecord bootstrap, LinkPrefetch prefetch) {
		return authenticationLink(bootstrap, Objects.requireNonNull(prefetch, "prefetch"));
	}

	private TraceLink authenticationLink(StoredTraceRecord bootstrap, Lookup lookup) {
		Objects.requireNonNull(bootstrap, "bootstrap");
		if (bootstrap.isRemoved()) {
			return TraceLink.removed(null);
		}
		TraceRecordView view = TraceRecordView.of(bootstrap);
		List<TraceRecordView.ParentRef> parents = view.getParents(TraceConstants.RELATIONSHIP_AUTHENTICATED_BY);
		if (parents.isEmpty()) {
			return TraceLink.pending(LinkReason.NO_REFERENCE, null);
		}
		if (parents.size() > 1) {
			return TraceLink.conflict(LinkReason.MULTIPLE_CANDIDATES, null, null);
		}
		RecordRef ref = parents.get(0).toRecordRef();
		StoredTraceRecord authentication = lookup.parent(parentIdentity(bootstrap, ref));
		if (authentication == null) {
			return TraceLink.pending(LinkReason.RECORD_NOT_RECEIVED, ref);
		}
		if (authentication.isRemoved()) {
			return TraceLink.removed(ref);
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
	 * {@code conflict/multiple_candidates}, tombstones included. Exactly one that is a tombstone gives
	 * {@code removed/retention} with {@code record} set, without the token check. With exactly one live
	 * bootstrap, a {@code CAPABILITY_INVOKED} record whose
	 * {@code tokens[]} does not contain the bootstrap {@code issued_token_ref} gets
	 * {@code conflict/token_mismatch}; tokens match with {@link TraceKeys#tokenKey}, so on
	 * {@code (issuer, jti)} or on {@code (issuer, fingerprint)} and never on {@code token_type}.
	 */
	public ExecutionLinks resolveExecutionLinks(StoredTraceRecord record) {
		return executionLinks(record, storeLookup);
	}

	/** Same rules as {@link #resolveExecutionLinks(StoredTraceRecord)}, over prefetched data. */
	public ExecutionLinks resolveExecutionLinks(StoredTraceRecord record, LinkPrefetch prefetch) {
		return executionLinks(record, Objects.requireNonNull(prefetch, "prefetch"));
	}

	private ExecutionLinks executionLinks(StoredTraceRecord record, Lookup lookup) {
		Objects.requireNonNull(record, "record");
		TraceLink notFollowable = TraceLink.pending(LinkReason.RECORD_NOT_RECEIVED, null);
		ExecutionIdentity execution = record.getExecution();
		if (execution == null) {
			return new ExecutionLinks(TraceLink.pending(LinkReason.NO_REFERENCE, null), notFollowable, null);
		}
		List<StoredTraceRecord> bootstraps = lookup.bootstraps(execution);
		if (bootstraps.isEmpty()) {
			return new ExecutionLinks(TraceLink.pending(LinkReason.RECORD_NOT_RECEIVED, null), notFollowable, null);
		}
		if (bootstraps.size() > 1) {
			return new ExecutionLinks(TraceLink.conflict(LinkReason.MULTIPLE_CANDIDATES, null, null), notFollowable,
					null);
		}
		StoredTraceRecord bootstrap = bootstraps.get(0);
		if (bootstrap.isRemoved()) {
			return new ExecutionLinks(TraceLink.removed(TraceLink.refOf(bootstrap)), authenticationLink(bootstrap, lookup),
					bootstrap);
		}
		TraceLink bootstrapLink = TraceLink.resolved(bootstrap);
		if (TraceConstants.EVENT_KIND_CAPABILITY_INVOKED.equals(record.getEventKind())
				&& !containsIssuedToken(record, bootstrap)) {
			bootstrapLink = TraceLink.conflict(LinkReason.TOKEN_MISMATCH, TraceLink.refOf(bootstrap), bootstrap);
		}
		return new ExecutionLinks(bootstrapLink, authenticationLink(bootstrap, lookup), bootstrap);
	}

	/**
	 * Loads what the decision, bootstrap and authentication links of {@code invocations} read, in at most
	 * three store calls whatever the number of records: the {@code authorized} parents, the bootstraps of
	 * the distinct executions, then the {@code authenticated_by} parents of the single bootstraps found.
	 */
	public LinkPrefetch prefetchInvocationLinks(Collection<StoredTraceRecord> invocations) {
		Set<RecordIdentity> decisions = new LinkedHashSet<>();
		Set<ExecutionIdentity> executions = new LinkedHashSet<>();
		for (StoredTraceRecord invocation : invocations) {
			addSingleParent(decisions, invocation, RELATIONSHIP_AUTHORIZED);
			if (invocation.getExecution() != null) {
				executions.add(invocation.getExecution());
			}
		}
		LinkPrefetch prefetch = new LinkPrefetch();
		prefetch.parents.putAll(readParents(decisions));
		if (!executions.isEmpty()) {
			prefetch.bootstraps.putAll(traceStore.findRecordsByExecutionsAndKind(executions,
					TraceConstants.EVENT_KIND_EXECUTION_STARTED, BOOTSTRAP_CANDIDATE_LIMIT));
		}
		loadAuthenticationParents(prefetch, prefetch.singleBootstraps());
		return prefetch;
	}

	/**
	 * Loads, in at most one store call, the {@code authenticated_by} parents of {@code bootstraps}.
	 */
	public LinkPrefetch prefetchAuthenticationLinks(Collection<StoredTraceRecord> bootstraps) {
		LinkPrefetch prefetch = new LinkPrefetch();
		loadAuthenticationParents(prefetch, bootstraps);
		return prefetch;
	}

	private void loadAuthenticationParents(LinkPrefetch prefetch, Collection<StoredTraceRecord> bootstraps) {
		Set<RecordIdentity> identities = new LinkedHashSet<>();
		for (StoredTraceRecord bootstrap : bootstraps) {
			addSingleParent(identities, bootstrap, TraceConstants.RELATIONSHIP_AUTHENTICATED_BY);
		}
		prefetch.parents.putAll(readParents(identities));
	}

	private Map<RecordIdentity, StoredTraceRecord> readParents(Set<RecordIdentity> identities) {
		return identities.isEmpty() ? Collections.emptyMap() : traceStore.findRecords(identities);
	}

	private static void addSingleParent(Set<RecordIdentity> identities, StoredTraceRecord child,
			String relationship) {
		List<TraceRecordView.ParentRef> parents = TraceRecordView.of(child).getParents(relationship);
		if (parents.size() == 1) {
			identities.add(parentIdentity(child, parents.get(0).toRecordRef()));
		}
	}

	private static RecordIdentity parentIdentity(StoredTraceRecord child, RecordRef ref) {
		return new RecordIdentity(child.getIdentity().getDomainId(), ref.getProducerId(), ref.getRecordId());
	}

	private interface Lookup {

		StoredTraceRecord parent(RecordIdentity identity);

		List<StoredTraceRecord> bootstraps(ExecutionIdentity execution);

	}

	private final Lookup storeLookup = new Lookup() {

		@Override
		public StoredTraceRecord parent(RecordIdentity identity) {
			return traceStore.findRecord(identity).orElse(null);
		}

		@Override
		public List<StoredTraceRecord> bootstraps(ExecutionIdentity execution) {
			return Collections.unmodifiableList(traceStore.findRecordsByExecutionAndKind(execution,
					TraceConstants.EVENT_KIND_EXECUTION_STARTED, BOOTSTRAP_CANDIDATE_LIMIT));
		}

	};

	/**
	 * Parents and bootstraps of one page of records, read ahead of the link rules. A parent or an
	 * execution that is not in the maps is treated as not stored. Parents are keyed by the identity
	 * in the evidence domain of the child, so a parent stored in another domain is never found.
	 */
	public static final class LinkPrefetch implements Lookup {

		private final Map<RecordIdentity, StoredTraceRecord> parents = new HashMap<>();

		private final Map<ExecutionIdentity, List<StoredTraceRecord>> bootstraps = new HashMap<>();

		private LinkPrefetch() {
		}

		@Override
		public StoredTraceRecord parent(RecordIdentity identity) {
			return parents.get(identity);
		}

		@Override
		public List<StoredTraceRecord> bootstraps(ExecutionIdentity execution) {
			List<StoredTraceRecord> found = bootstraps.get(execution);
			return found == null ? Collections.emptyList() : Collections.unmodifiableList(found);
		}

		private List<StoredTraceRecord> singleBootstraps() {
			List<StoredTraceRecord> single = new ArrayList<>();
			for (List<StoredTraceRecord> candidates : bootstraps.values()) {
				if (candidates.size() == 1) {
					single.add(candidates.get(0));
				}
			}
			return single;
		}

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
