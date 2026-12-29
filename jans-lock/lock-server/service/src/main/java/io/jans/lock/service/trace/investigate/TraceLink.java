/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.trace.investigate;

import java.util.Objects;

import io.jans.lock.service.trace.model.StoredTraceRecord;

/**
 * One link between two records, computed at query time (MVP+1 §7.2, LOCK-12, LOCK-17). Immutable.
 *
 * <p>{@link #getReason()} is {@code null} exactly when the status is {@link LinkStatus#RESOLVED}.
 * {@link #getTargetRef()} is the record the link points at when that is known: the parent named in
 * {@code parent_record_ids}, or the single bootstrap record of the execution. It is {@code null} when
 * no record is known ({@code no_reference}, no bootstrap, several bootstraps, or a {@code removed} link
 * whose reference was in removed content).
 * {@link #getTarget()} is the stored target record when it is present; the item views use it, and it
 * is not part of the wire shape. A {@code removed} link has none.
 *
 * @author Yuriy Movchan
 */
public final class TraceLink {

	private final LinkStatus status;

	private final LinkReason reason;

	private final RecordRef targetRef;

	private final StoredTraceRecord target;

	private TraceLink(LinkStatus status, LinkReason reason, RecordRef targetRef, StoredTraceRecord target) {
		this.status = Objects.requireNonNull(status, "status");
		if ((status == LinkStatus.RESOLVED) != (reason == null)) {
			throw new IllegalArgumentException("reason is required exactly when the link is not resolved");
		}
		this.reason = reason;
		this.targetRef = targetRef;
		this.target = target;
	}

	public static TraceLink resolved(StoredTraceRecord target) {
		Objects.requireNonNull(target, "target");
		return new TraceLink(LinkStatus.RESOLVED, null, refOf(target), target);
	}

	public static TraceLink pending(LinkReason reason, RecordRef targetRef) {
		return new TraceLink(LinkStatus.PENDING, Objects.requireNonNull(reason, "reason"), targetRef, null);
	}

	public static TraceLink conflict(LinkReason reason, RecordRef targetRef, StoredTraceRecord target) {
		return new TraceLink(LinkStatus.CONFLICT, Objects.requireNonNull(reason, "reason"), targetRef, target);
	}

	/**
	 * {@code removed/retention} (LOCK-16): evidence retention removed the content of the target, or the
	 * content needed to follow the link. The link carries no stored target record.
	 *
	 * @param targetRef the removed target when it is known, or {@code null} when the reference itself was in
	 *                  the removed content
	 */
	public static TraceLink removed(RecordRef targetRef) {
		return new TraceLink(LinkStatus.REMOVED, LinkReason.RETENTION, targetRef, null);
	}

	static RecordRef refOf(StoredTraceRecord record) {
		return new RecordRef(record.getIdentity().getProducerId(), record.getIdentity().getRecordId());
	}

	public LinkStatus getStatus() {
		return status;
	}

	/** @return the reason, or {@code null} when the link is resolved */
	public LinkReason getReason() {
		return reason;
	}

	/** @return the target record reference when known, otherwise {@code null} */
	public RecordRef getTargetRef() {
		return targetRef;
	}

	/** @return the stored target record when present, otherwise {@code null} */
	public StoredTraceRecord getTarget() {
		return target;
	}

	public boolean isResolved() {
		return status == LinkStatus.RESOLVED;
	}

	@Override
	public boolean equals(Object o) {
		if (this == o) {
			return true;
		}
		if (!(o instanceof TraceLink)) {
			return false;
		}
		TraceLink other = (TraceLink) o;
		return status == other.status && reason == other.reason && Objects.equals(targetRef, other.targetRef);
	}

	@Override
	public int hashCode() {
		return Objects.hash(status, reason, targetRef);
	}

	@Override
	public String toString() {
		return "TraceLink [status=" + status + ", reason=" + reason + ", targetRef=" + targetRef + "]";
	}

}
