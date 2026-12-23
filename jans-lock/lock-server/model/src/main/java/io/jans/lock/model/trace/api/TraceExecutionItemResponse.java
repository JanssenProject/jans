/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.model.trace.api;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * One execution found by the investigation query
 *
 * @author Yuriy Movchan
 */
@Schema(description = "One execution found by the investigation query")
@JsonIgnoreProperties(ignoreUnknown = true)
public class TraceExecutionItemResponse {

	@JsonProperty("trace_execution_id")
	@Schema(description = "Execution id", example = "T")
	private String traceExecutionId;

	@JsonProperty("execution_authority")
	@Schema(description = "The execution's authority", example = "https://idp.example.org")
	private String executionAuthority;

	@JsonProperty("started_at")
	@Schema(description = "RFC 3339 UTC time of the bootstrap record signed_at", example = "2026-06-11T00:41:02.000Z")
	private String startedAt;

	@JsonProperty("workload_id")
	@Schema(description = "Workload of the execution", example = "spiffe://example.org/agent/agent-17")
	private String workloadId;

	@JsonProperty("session_id")
	@Schema(description = "Session id of the bootstrap record", example = "S")
	private String sessionId;

	@JsonProperty("session_issuer")
	@Schema(description = "Session issuer of the bootstrap record", example = "https://idp.example.org")
	private String sessionIssuer;

	@JsonProperty("bootstrap_record")
	@Schema(description = "The bootstrap record")
	private TraceRecordRef bootstrapRecord;

	@JsonProperty("authentication")
	@Schema(description = "Link to the authentication record")
	private TraceLinkResponse authentication;

	public String getTraceExecutionId() {
		return traceExecutionId;
	}

	public void setTraceExecutionId(String traceExecutionId) {
		this.traceExecutionId = traceExecutionId;
	}

	public String getExecutionAuthority() {
		return executionAuthority;
	}

	public void setExecutionAuthority(String executionAuthority) {
		this.executionAuthority = executionAuthority;
	}

	public String getStartedAt() {
		return startedAt;
	}

	public void setStartedAt(String startedAt) {
		this.startedAt = startedAt;
	}

	public String getWorkloadId() {
		return workloadId;
	}

	public void setWorkloadId(String workloadId) {
		this.workloadId = workloadId;
	}

	public String getSessionId() {
		return sessionId;
	}

	public void setSessionId(String sessionId) {
		this.sessionId = sessionId;
	}

	public String getSessionIssuer() {
		return sessionIssuer;
	}

	public void setSessionIssuer(String sessionIssuer) {
		this.sessionIssuer = sessionIssuer;
	}

	public TraceRecordRef getBootstrapRecord() {
		return bootstrapRecord;
	}

	public void setBootstrapRecord(TraceRecordRef bootstrapRecord) {
		this.bootstrapRecord = bootstrapRecord;
	}

	public TraceLinkResponse getAuthentication() {
		return authentication;
	}

	public void setAuthentication(TraceLinkResponse authentication) {
		this.authentication = authentication;
	}

}
