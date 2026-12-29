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
 * A link of an invocation that is not resolved
 *
 * @author Yuriy Movchan
 */
@Schema(description = "A link of an invocation that is not resolved")
@JsonIgnoreProperties(ignoreUnknown = true)
public class TraceFindingResponse {

	@JsonProperty("link")
	@Schema(description = "Link kind: decision, bootstrap or authentication", example = "bootstrap")
	private String link;

	@JsonProperty("status")
	@Schema(description = "Link status", example = "pending")
	private String status;

	@JsonProperty("reason")
	@Schema(description = "Link reason", example = "record_not_received")
	private String reason;

	public String getLink() {
		return link;
	}

	public void setLink(String link) {
		this.link = link;
	}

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

}
