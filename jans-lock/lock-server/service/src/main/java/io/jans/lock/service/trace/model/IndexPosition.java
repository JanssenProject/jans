/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.trace.model;

import java.util.Objects;

/**
 * A position in the index-key order {@code (signed_at, record key)}: the keyset of the last row of a page. The
 * next page of {@code TraceStore#findRecordsByIndexKey} starts strictly after it.
 *
 * @author Yuriy Movchan
 */
public final class IndexPosition {

	private final long signedAt;

	private final String recordKey;

	/**
	 * @param signedAt  {@code signed_at} of the row, in seconds
	 * @param recordKey the record key of the row, {@code TraceKeys#recordKey(RecordIdentity)}
	 */
	public IndexPosition(long signedAt, String recordKey) {
		this.signedAt = signedAt;
		this.recordKey = Objects.requireNonNull(recordKey, "recordKey");
	}

	public long getSignedAt() {
		return signedAt;
	}

	public String getRecordKey() {
		return recordKey;
	}

	@Override
	public boolean equals(Object o) {
		if (this == o) {
			return true;
		}
		if (o == null || getClass() != o.getClass()) {
			return false;
		}
		IndexPosition that = (IndexPosition) o;
		return signedAt == that.signedAt && recordKey.equals(that.recordKey);
	}

	@Override
	public int hashCode() {
		return Objects.hash(signedAt, recordKey);
	}

	@Override
	public String toString() {
		return "IndexPosition [signedAt=" + signedAt + ", recordKey=" + recordKey + "]";
	}

}
