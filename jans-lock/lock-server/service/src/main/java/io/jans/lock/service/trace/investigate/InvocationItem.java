/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.trace.investigate;

import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * One item of {@code GET <base>/invocations} (MVP+1 §7.4, LOCK-22), built from one
 * {@code CAPABILITY_INVOKED} record. Immutable.
 *
 * <p>{@link #getInitiator()} is the {@code human_sponsor} of the bootstrap record only when the
 * bootstrap link is {@code resolved}. It is {@code null} when the bootstrap link is pending or in
 * conflict (for example {@code token_mismatch} or {@code multiple_candidates}); the finding shows
 * the link that is doubtful. {@link #getFindings()} lists the links that are not
 * resolved, in the order decision, bootstrap, authentication; it is empty when all three are resolved.
 *
 * @author Yuriy Movchan
 */
public final class InvocationItem {

	private final RecordRef invocationRef;

	private final long invokedAt;

	private final String action;

	private final String outcome;

	private final String workloadId;

	private final String executionAuthority;

	private final String traceExecutionId;

	private final TraceRecordView.HumanIdentity initiator;

	private final TraceLink decisionLink;

	private final TraceLink bootstrapLink;

	private final TraceLink authenticationLink;

	private final List<TraceFinding> findings;

	public InvocationItem(RecordRef invocationRef, long invokedAt, String action, String outcome, String workloadId,
			String executionAuthority, String traceExecutionId, TraceRecordView.HumanIdentity initiator,
			TraceLink decisionLink, TraceLink bootstrapLink, TraceLink authenticationLink,
			List<TraceFinding> findings) {
		this.invocationRef = Objects.requireNonNull(invocationRef, "invocationRef");
		this.invokedAt = invokedAt;
		this.action = action;
		this.outcome = outcome;
		this.workloadId = workloadId;
		this.executionAuthority = executionAuthority;
		this.traceExecutionId = traceExecutionId;
		this.initiator = initiator;
		this.decisionLink = Objects.requireNonNull(decisionLink, "decisionLink");
		this.bootstrapLink = Objects.requireNonNull(bootstrapLink, "bootstrapLink");
		this.authenticationLink = Objects.requireNonNull(authenticationLink, "authenticationLink");
		this.findings = Collections.unmodifiableList(findings);
	}

	public RecordRef getInvocationRef() {
		return invocationRef;
	}

	/** @return {@code signed_at} of the invocation record, in seconds */
	public long getInvokedAt() {
		return invokedAt;
	}

	public String getAction() {
		return action;
	}

	public String getOutcome() {
		return outcome;
	}

	public String getWorkloadId() {
		return workloadId;
	}

	public String getExecutionAuthority() {
		return executionAuthority;
	}

	public String getTraceExecutionId() {
		return traceExecutionId;
	}

	/** @return the initiator {@code (issuer, sub)}, or {@code null} unless the bootstrap link is {@code resolved} */
	public TraceRecordView.HumanIdentity getInitiator() {
		return initiator;
	}

	public TraceLink getDecisionLink() {
		return decisionLink;
	}

	public TraceLink getBootstrapLink() {
		return bootstrapLink;
	}

	public TraceLink getAuthenticationLink() {
		return authenticationLink;
	}

	public List<TraceFinding> getFindings() {
		return findings;
	}

}
