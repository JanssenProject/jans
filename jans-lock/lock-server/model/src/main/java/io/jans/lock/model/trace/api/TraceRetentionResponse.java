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
 * Marks a record envelope whose stored content evidence retention removed. The record envelope of such a record
 * has no {@code assertion} and no {@code assertion_raw}.
 *
 * @author Yuriy Movchan
 */
@Schema(description = "Present when evidence retention removed the stored content of the record. The record was received; its assertion text and derived keys are no longer stored. The signed record itself is not changed by Lock, and copies held outside the Lock TRACE tables are not removed")
@JsonIgnoreProperties(ignoreUnknown = true)
public class TraceRetentionResponse {

	@JsonProperty("status")
	@Schema(description = "Always removed", example = "removed")
	private String status;

	@JsonProperty("reason")
	@Schema(description = "Always retention", example = "retention")
	private String reason;

	@JsonProperty("removed_at")
	@Schema(description = "When evidence retention removed the content, RFC 3339 UTC", example = "2026-12-20T10:00:00.000Z")
	private String removedAt;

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

	public String getRemovedAt() {
		return removedAt;
	}

	public void setRemovedAt(String removedAt) {
		this.removedAt = removedAt;
	}

}
