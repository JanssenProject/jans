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
 * Producer-scoped identity of a TRACE record
 *
 * @author Yuriy Movchan
 */
@Schema(description = "Producer-scoped identity of a TRACE record")
@JsonIgnoreProperties(ignoreUnknown = true)
public class TraceRecordRef {

	@JsonProperty("producer_id")
	@Schema(description = "Producer of the record", example = "jans-auth")
	private String producerId;

	@JsonProperty("record_id")
	@Schema(description = "Record id", example = "0197e2c0-0000-7000-8000-000000000000")
	private String recordId;

	public String getProducerId() {
		return producerId;
	}

	public void setProducerId(String producerId) {
		this.producerId = producerId;
	}

	public String getRecordId() {
		return recordId;
	}

	public void setRecordId(String recordId) {
		this.recordId = recordId;
	}

}
