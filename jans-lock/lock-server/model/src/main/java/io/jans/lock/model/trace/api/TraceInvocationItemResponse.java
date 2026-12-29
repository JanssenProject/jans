/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.model.trace.api;

import java.util.ArrayList;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * One invocation found by the investigation query
 *
 * @author Yuriy Movchan
 */
@Schema(description = "One invocation found by the investigation query")
@JsonIgnoreProperties(ignoreUnknown = true)
public class TraceInvocationItemResponse {

	@JsonProperty("invocation_record")
	@Schema(description = "The invocation record")
	private TraceRecordRef invocationRecord;

	@JsonProperty("invoked_at")
	@Schema(description = "RFC 3339 UTC time of the invocation record signed_at", example = "2026-06-11T00:41:02.000Z")
	private String invokedAt;

	@JsonProperty("action")
	@Schema(description = "Invoked action", example = "PublishReport")
	private String action;

	@JsonProperty("outcome")
	@Schema(description = "Invocation outcome", example = "SUCCESS")
	private String outcome;

	@JsonProperty("workload_id")
	@Schema(description = "Workload that invoked the capability", example = "spiffe://example.org/agent/agent-17")
	private String workloadId;

	@JsonProperty("trace_execution_id")
	@Schema(description = "Execution id", example = "T")
	private String traceExecutionId;

	@JsonProperty("execution_authority")
	@Schema(description = "The execution's authority", example = "https://idp.example.org")
	private String executionAuthority;

	@JsonProperty("initiator")
	@JsonInclude(JsonInclude.Include.NON_NULL)
	@Schema(description = "Human sponsor of the execution, present when the bootstrap record is known")
	private TraceIdentityResponse initiator;

	@JsonProperty("decision")
	@Schema(description = "Link to the authorization decision")
	private TraceLinkResponse decision;

	@JsonProperty("bootstrap")
	@Schema(description = "Link to the bootstrap record")
	private TraceLinkResponse bootstrap;

	@JsonProperty("authentication")
	@Schema(description = "Link to the authentication record")
	private TraceLinkResponse authentication;

	@JsonProperty("findings")
	@Schema(description = "Links that are not resolved")
	private List<TraceFindingResponse> findings = new ArrayList<>();

	public TraceRecordRef getInvocationRecord() {
		return invocationRecord;
	}

	public void setInvocationRecord(TraceRecordRef invocationRecord) {
		this.invocationRecord = invocationRecord;
	}

	public String getInvokedAt() {
		return invokedAt;
	}

	public void setInvokedAt(String invokedAt) {
		this.invokedAt = invokedAt;
	}

	public String getAction() {
		return action;
	}

	public void setAction(String action) {
		this.action = action;
	}

	public String getOutcome() {
		return outcome;
	}

	public void setOutcome(String outcome) {
		this.outcome = outcome;
	}

	public String getWorkloadId() {
		return workloadId;
	}

	public void setWorkloadId(String workloadId) {
		this.workloadId = workloadId;
	}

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

	public TraceIdentityResponse getInitiator() {
		return initiator;
	}

	public void setInitiator(TraceIdentityResponse initiator) {
		this.initiator = initiator;
	}

	public TraceLinkResponse getDecision() {
		return decision;
	}

	public void setDecision(TraceLinkResponse decision) {
		this.decision = decision;
	}

	public TraceLinkResponse getBootstrap() {
		return bootstrap;
	}

	public void setBootstrap(TraceLinkResponse bootstrap) {
		this.bootstrap = bootstrap;
	}

	public TraceLinkResponse getAuthentication() {
		return authentication;
	}

	public void setAuthentication(TraceLinkResponse authentication) {
		this.authentication = authentication;
	}

	public List<TraceFindingResponse> getFindings() {
		return findings;
	}

	public void setFindings(List<TraceFindingResponse> findings) {
		this.findings = findings;
	}

}
