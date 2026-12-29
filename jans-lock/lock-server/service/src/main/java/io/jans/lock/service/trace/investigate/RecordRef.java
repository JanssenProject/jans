/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.trace.investigate;

import java.util.Objects;

/**
 * A reference to a record by {@code (producer_id, record_id)}; the evidence domain is implied by the
 * query.
 *
 * @author Yuriy Movchan
 */
public final class RecordRef {

	private final String producerId;

	private final String recordId;

	public RecordRef(String producerId, String recordId) {
		this.producerId = Objects.requireNonNull(producerId, "producerId");
		this.recordId = Objects.requireNonNull(recordId, "recordId");
	}

	public String getProducerId() {
		return producerId;
	}

	public String getRecordId() {
		return recordId;
	}

	@Override
	public boolean equals(Object o) {
		if (this == o) {
			return true;
		}
		if (!(o instanceof RecordRef)) {
			return false;
		}
		RecordRef other = (RecordRef) o;
		return producerId.equals(other.producerId) && recordId.equals(other.recordId);
	}

	@Override
	public int hashCode() {
		return Objects.hash(producerId, recordId);
	}

	@Override
	public String toString() {
		return "RecordRef [producerId=" + producerId + ", recordId=" + recordId + "]";
	}

}
