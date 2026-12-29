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
 * One page of the bulk export of TRACE records, ordered by receipt sequence.
 */
@Schema(description = "One page of the bulk export of TRACE records, ordered by receipt sequence")
@JsonIgnoreProperties(ignoreUnknown = true)
public class TraceRecordExportResponse {

	private static final String ORDERING = "receipt_sequence";

	@JsonProperty("records")
	@Schema(description = "Records of the page, of any event kind, ordered by receipt_sequence")
	private List<TraceRecordResponse> records = new ArrayList<>();

	@JsonProperty("next_cursor")
	@JsonInclude(JsonInclude.Include.NON_NULL)
	@Schema(description = "Opaque cursor of the last returned record. An empty page repeats the request cursor; absent when the request had none")
	private String nextCursor;

	@JsonProperty("has_more")
	@Schema(description = "True when more records can be returned right now")
	private boolean hasMore;

	@JsonProperty("ordering")
	@Schema(description = "Fixed: records are ordered by receipt_sequence", example = "receipt_sequence")
	public String getOrdering() {
		return ORDERING;
	}

	public List<TraceRecordResponse> getRecords() {
		return records;
	}

	public void setRecords(List<TraceRecordResponse> records) {
		this.records = records;
	}

	public String getNextCursor() {
		return nextCursor;
	}

	public void setNextCursor(String nextCursor) {
		this.nextCursor = nextCursor;
	}

	public boolean isHasMore() {
		return hasMore;
	}

	public void setHasMore(boolean hasMore) {
		this.hasMore = hasMore;
	}

}
