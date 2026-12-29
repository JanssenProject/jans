/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.trace.investigate;

import java.util.Objects;

/**
 * One item of {@code GET <base>/executions} (MVP+1 §7.4, LOCK-21), built from one bootstrap
 * {@code EXECUTION_STARTED} record. Immutable. The execution and session members are {@code null} when
 * the record lacks them.
 *
 * @author Yuriy Movchan
 */
public final class ExecutionItem {

	private final String executionAuthority;

	private final String traceExecutionId;

	private final long startedAt;

	private final String workloadId;

	private final String sessionIssuer;

	private final String sessionId;

	private final RecordRef bootstrapRef;

	private final TraceLink authenticationLink;

	public ExecutionItem(String executionAuthority, String traceExecutionId, long startedAt, String workloadId,
			String sessionIssuer, String sessionId, RecordRef bootstrapRef, TraceLink authenticationLink) {
		this.executionAuthority = executionAuthority;
		this.traceExecutionId = traceExecutionId;
		this.startedAt = startedAt;
		this.workloadId = workloadId;
		this.sessionIssuer = sessionIssuer;
		this.sessionId = sessionId;
		this.bootstrapRef = Objects.requireNonNull(bootstrapRef, "bootstrapRef");
		this.authenticationLink = Objects.requireNonNull(authenticationLink, "authenticationLink");
	}

	public String getExecutionAuthority() {
		return executionAuthority;
	}

	public String getTraceExecutionId() {
		return traceExecutionId;
	}

	/** @return {@code signed_at} of the bootstrap record, in seconds */
	public long getStartedAt() {
		return startedAt;
	}

	public String getWorkloadId() {
		return workloadId;
	}

	public String getSessionIssuer() {
		return sessionIssuer;
	}

	public String getSessionId() {
		return sessionId;
	}

	/** @return the bootstrap record reference */
	public RecordRef getBootstrapRef() {
		return bootstrapRef;
	}

	public TraceLink getAuthenticationLink() {
		return authenticationLink;
	}

}
