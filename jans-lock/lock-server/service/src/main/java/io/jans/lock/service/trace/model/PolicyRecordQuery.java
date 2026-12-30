/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.trace.model;

/**
 * Filters for TRACE record searches. A {@code null} member does
 * not restrict the result. The receipt-time bounds are inclusive epoch milliseconds.
 */
public final class PolicyRecordQuery {

	private final String policyStoreId;

	private final String policyStoreVersion;

	private final String bundleHash;

	private final String producerId;

	private final String eventKind;

	private final Long receivedFromMs;

	private final Long receivedToMs;

	public PolicyRecordQuery(String policyStoreId, String policyStoreVersion, String bundleHash, Long receivedFromMs,
			Long receivedToMs) {
		this(policyStoreId, policyStoreVersion, bundleHash, null, null, receivedFromMs, receivedToMs);
	}

	public PolicyRecordQuery(String policyStoreId, String policyStoreVersion, String bundleHash, String producerId,
			String eventKind, Long receivedFromMs, Long receivedToMs) {
		this.producerId = producerId;
		this.eventKind = eventKind;
		this.policyStoreId = policyStoreId;
		this.policyStoreVersion = policyStoreVersion;
		this.bundleHash = bundleHash;
		this.receivedFromMs = receivedFromMs;
		this.receivedToMs = receivedToMs;
	}

	public String getPolicyStoreId() {
		return policyStoreId;
	}

	public String getPolicyStoreVersion() {
		return policyStoreVersion;
	}

	public String getBundleHash() {
		return bundleHash;
	}

	public String getProducerId() {
		return producerId;
	}

	public String getEventKind() {
		return eventKind;
	}

	public boolean matchesSource(String producer, String kind) {
		return (producerId == null || producerId.equals(producer)) && (eventKind == null || eventKind.equals(kind));
	}

	public Long getReceivedFromMs() {
		return receivedFromMs;
	}

	public Long getReceivedToMs() {
		return receivedToMs;
	}

	public boolean matches(StoredTraceRecord stored) {
		PolicyRef policy = stored.getPolicy();
		if (stored.isRemoved() || !matchesSource(stored.getIdentity().getProducerId(), stored.getEventKind())) {
			return false;
		}
		if (policy == null && (policyStoreId != null || policyStoreVersion != null || bundleHash != null)) {
			return false;
		}
		long receivedAtMs = stored.getReceipt().getReceivedAtMs();
		return (policyStoreId == null || policyStoreId.equals(policy.getPolicyStoreId()))
				&& (policyStoreVersion == null || policyStoreVersion.equals(policy.getPolicyStoreVersion()))
				&& (bundleHash == null || bundleHash.equals(policy.getBundleHash()))
				&& (receivedFromMs == null || receivedAtMs >= receivedFromMs)
				&& (receivedToMs == null || receivedAtMs <= receivedToMs);
	}

	@Override
	public String toString() {
		return "PolicyRecordQuery [policyStoreId=" + policyStoreId + ", policyStoreVersion=" + policyStoreVersion
				+ ", bundleHash=" + bundleHash + ", producerId=" + producerId + ", eventKind=" + eventKind
				+ ", receivedFromMs=" + receivedFromMs + ", receivedToMs="
				+ receivedToMs + "]";
	}

}
