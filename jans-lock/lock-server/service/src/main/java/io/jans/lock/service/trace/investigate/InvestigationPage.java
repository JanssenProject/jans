/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.trace.investigate;

import java.util.Collections;
import java.util.List;
import java.util.Objects;

import io.jans.lock.service.trace.model.IndexPosition;

/**
 * One page of an investigation query: the items in store order, the position of the last returned
 * item and whether more rows follow it.
 *
 * @param <T> the item type
 * @author Yuriy Movchan
 */
public final class InvestigationPage<T> {

	private final List<T> items;

	private final IndexPosition last;

	private final boolean hasMore;

	/**
	 * @param last position of the last item of {@code items}, or {@code null} when the page is empty
	 */
	public InvestigationPage(List<T> items, IndexPosition last, boolean hasMore) {
		this.items = Collections.unmodifiableList(Objects.requireNonNull(items, "items"));
		this.last = last;
		this.hasMore = hasMore;
	}

	public List<T> getItems() {
		return items;
	}

	/**
	 * @return the position to continue after, or {@code null} for an empty page
	 */
	public IndexPosition getLast() {
		return last;
	}

	public boolean hasMore() {
		return hasMore;
	}

}
