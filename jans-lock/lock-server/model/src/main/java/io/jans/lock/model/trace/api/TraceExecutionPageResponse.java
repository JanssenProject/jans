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
 * One page of executions found by the investigation query
 *
 * @author Yuriy Movchan
 */
@Schema(description = "One page of executions found by the investigation query")
@JsonIgnoreProperties(ignoreUnknown = true)
public class TraceExecutionPageResponse {

	@JsonProperty("items")
	@Schema(description = "Executions of the page, ordered by time and record identity")
	private List<TraceExecutionItemResponse> items = new ArrayList<>();

	@JsonProperty("next_cursor")
	@JsonInclude(JsonInclude.Include.NON_NULL)
	@Schema(description = "Opaque cursor of the next page, absent on the last page")
	private String nextCursor;

	public List<TraceExecutionItemResponse> getItems() {
		return items;
	}

	public void setItems(List<TraceExecutionItemResponse> items) {
		this.items = items;
	}

	public String getNextCursor() {
		return nextCursor;
	}

	public void setNextCursor(String nextCursor) {
		this.nextCursor = nextCursor;
	}

}
