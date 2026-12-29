/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.trace.validate;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

import io.jans.lock.service.trace.model.PolicyRef;
import io.jans.lock.service.trace.model.TokenRef;
import io.jans.lock.service.trace.parse.ParsedAssertion;

/**
 * The values the correlation service indexes for one accepted record: execution
 * identity, token references, chain position and parents. Built by
 * {@link EventKindValidatorRegistry#validate(ParsedAssertion)}: the common fields (design §7.1)
 * are filled in by the registry, the event-kind-specific ones ({@link #getTokenRefs()},
 * {@link #getWarnings()}) by the matching {@link EventKindValidator}.
 *
 * @author Yuriy Movchan
 */
public final class CorrelationInputs {

	private final String executionAuthority;

	private final String traceExecutionId;

	private final List<TokenRef> tokenRefs;

	private final ParsedAssertion.ProducerChain chainPosition;

	private final List<ParsedAssertion.ParentRecordId> parents;

	private final String eventKind;

	private final long signedAt;

	private final List<String> warnings;

	private final PolicyRef policy;

	private final IndexComponents sessionIndex;

	private final IndexComponents initiatorIndex;

	private final IndexComponents resourceIndex;

	private CorrelationInputs(Builder builder) {
		this.sessionIndex = builder.sessionIndex;
		this.initiatorIndex = builder.initiatorIndex;
		this.resourceIndex = builder.resourceIndex;
		this.executionAuthority = builder.executionAuthority;
		this.traceExecutionId = builder.traceExecutionId;
		this.tokenRefs = Collections.unmodifiableList(new ArrayList<>(builder.tokenRefs));
		this.chainPosition = builder.chainPosition;
		this.parents = Collections.unmodifiableList(new ArrayList<>(builder.parents));
		this.eventKind = builder.eventKind;
		this.signedAt = builder.signedAt;
		this.warnings = Collections.unmodifiableList(new ArrayList<>(builder.warnings));
		this.policy = builder.policy;
	}

	/**
	 * @return the execution authority, or {@code null} when the record carries no execution pair
	 */
	public String getExecutionAuthority() {
		return executionAuthority;
	}

	/**
	 * @return the execution id, or {@code null} when the record carries no execution pair
	 */
	public String getTraceExecutionId() {
		return traceExecutionId;
	}

	public List<TokenRef> getTokenRefs() {
		return tokenRefs;
	}

	public ParsedAssertion.ProducerChain getChainPosition() {
		return chainPosition;
	}

	public List<ParsedAssertion.ParentRecordId> getParents() {
		return parents;
	}

	public String getEventKind() {
		return eventKind;
	}

	public long getSignedAt() {
		return signedAt;
	}

	/**
	 * @return non-rejecting findings surfaced during validation (e.g.
	 *         {@code runtime_effect_without_produced_effect_parent}); never {@code null}
	 */
	public List<String> getWarnings() {
		return warnings;
	}

	/**
	 * @return the validated {@code trace.policy} release, or {@code null} when the record has none
	 */
	public PolicyRef getPolicy() {
		return policy;
	}

	/**
	 * @return the session {@code (issuer, id)} pair, or {@code null} when the record carries none
	 */
	public IndexComponents getSessionIndex() {
		return sessionIndex;
	}

	/**
	 * @return the human sponsor {@code (issuer, sub)} of an {@code EXECUTION_STARTED} record, or {@code null}
	 */
	public IndexComponents getInitiatorIndex() {
		return initiatorIndex;
	}

	/**
	 * @return the {@code (resource_type, resource_id)} of a {@code CAPABILITY_INVOKED} target, or {@code null}
	 */
	public IndexComponents getResourceIndex() {
		return resourceIndex;
	}

	/**
	 * The two raw components of a derived index key; the evidence domain is added when the key is computed.
	 */
	public static final class IndexComponents {

		private final String first;

		private final String second;

		public IndexComponents(String first, String second) {
			this.first = Objects.requireNonNull(first, "first");
			this.second = Objects.requireNonNull(second, "second");
		}

		public String getFirst() {
			return first;
		}

		public String getSecond() {
			return second;
		}

	}

	public static final class Builder {

		private IndexComponents sessionIndex;

		private IndexComponents initiatorIndex;

		private IndexComponents resourceIndex;

		public Builder sessionIndex(String issuer, String sessionId) {
			this.sessionIndex = issuer == null || sessionId == null ? null : new IndexComponents(issuer, sessionId);
			return this;
		}

		public Builder initiatorIndex(String issuer, String sub) {
			this.initiatorIndex = new IndexComponents(issuer, sub);
			return this;
		}

		public Builder resourceIndex(String resourceType, String resourceId) {
			this.resourceIndex = new IndexComponents(resourceType, resourceId);
			return this;
		}

		private String executionAuthority;

		private String traceExecutionId;

		private List<TokenRef> tokenRefs = Collections.emptyList();

		private ParsedAssertion.ProducerChain chainPosition;

		private List<ParsedAssertion.ParentRecordId> parents = Collections.emptyList();

		private String eventKind;

		private long signedAt;

		private final List<String> warnings = new ArrayList<>();

		private PolicyRef policy;

		public Builder executionAuthority(String executionAuthority) {
			this.executionAuthority = executionAuthority;
			return this;
		}

		public Builder traceExecutionId(String traceExecutionId) {
			this.traceExecutionId = traceExecutionId;
			return this;
		}

		public Builder tokenRefs(List<TokenRef> tokenRefs) {
			this.tokenRefs = tokenRefs == null ? Collections.emptyList() : tokenRefs;
			return this;
		}

		public Builder chainPosition(ParsedAssertion.ProducerChain chainPosition) {
			this.chainPosition = chainPosition;
			return this;
		}

		public Builder parents(List<ParsedAssertion.ParentRecordId> parents) {
			this.parents = parents == null ? Collections.emptyList() : parents;
			return this;
		}

		public Builder eventKind(String eventKind) {
			this.eventKind = eventKind;
			return this;
		}

		public Builder signedAt(long signedAt) {
			this.signedAt = signedAt;
			return this;
		}

		public Builder policy(PolicyRef policy) {
			this.policy = policy;
			return this;
		}

		public Builder addWarning(String warning) {
			this.warnings.add(warning);
			return this;
		}

		public CorrelationInputs build() {
			return new CorrelationInputs(this);
		}

	}

}
