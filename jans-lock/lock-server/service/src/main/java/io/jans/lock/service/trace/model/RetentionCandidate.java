/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.trace.model;

import java.util.Objects;

/**
 * A record row that still holds content and is due for evidence retention, as found by the retention
 * scan. It carries only the record key (the {@code rec} key of {@code TraceKeys}), the evidence domain and
 * the scan key, never record content.
 *
 * @author Yuriy Movchan
 */
public final class RetentionCandidate {

	private final String recordKey;

	private final String domainId;

	private final long retentionKeyMs;

	public RetentionCandidate(String recordKey, String domainId, long retentionKeyMs) {
		this.recordKey = Objects.requireNonNull(recordKey, "recordKey");
		this.domainId = domainId;
		this.retentionKeyMs = retentionKeyMs;
	}

	/** @return the record key, the value of {@code jansId} */
	public String getRecordKey() {
		return recordKey;
	}

	public String getDomainId() {
		return domainId;
	}

	/** @return the retention scan key: the time Lock received the record, epoch milliseconds */
	public long getRetentionKeyMs() {
		return retentionKeyMs;
	}

	@Override
	public boolean equals(Object o) {
		if (this == o) {
			return true;
		}
		if (!(o instanceof RetentionCandidate)) {
			return false;
		}
		RetentionCandidate other = (RetentionCandidate) o;
		return recordKey.equals(other.recordKey) && Objects.equals(domainId, other.domainId)
				&& retentionKeyMs == other.retentionKeyMs;
	}

	@Override
	public int hashCode() {
		return Objects.hash(recordKey, domainId, retentionKeyMs);
	}

	@Override
	public String toString() {
		return "RetentionCandidate [recordKey=" + recordKey + ", domainId=" + domainId + ", retentionKeyMs="
				+ retentionKeyMs + "]";
	}

}
