/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.model.trace.api;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * Status of one derived link of the evidence chain
 *
 * @author Yuriy Movchan
 */
@Schema(description = "Status of one derived link of the evidence chain")
@JsonIgnoreProperties(ignoreUnknown = true)
public class TraceLinkResponse {

	@JsonProperty("status")
	@Schema(description = "Link status: resolved, pending, conflict or removed. removed (always with reason retention) means that evidence retention removed the content needed to follow the link: the content of the target record, or the content of the source record that held the reference to the target, in which case no record reference is returned. A record that never arrived is pending with reason record_not_received", example = "resolved")
	private String status;

	@JsonProperty("reason")
	@JsonInclude(JsonInclude.Include.NON_NULL)
	@Schema(description = "Reason, present when status is not resolved", example = "record_not_received")
	private String reason;

	@JsonProperty("record")
	@JsonInclude(JsonInclude.Include.NON_NULL)
	@Schema(description = "Target record, when known")
	private TraceRecordRef record;

	public String getStatus() {
		return status;
	}

	public void setStatus(String status) {
		this.status = status;
	}

	public String getReason() {
		return reason;
	}

	public void setReason(String reason) {
		this.reason = reason;
	}

	public TraceRecordRef getRecord() {
		return record;
	}

	public void setRecord(TraceRecordRef record) {
		this.record = record;
	}

}
