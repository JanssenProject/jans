/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.trace.model;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * A fully-assembled TRACE record as the store layer sees it (design §10). This is
 * <strong>not</strong> the {@code TraceRecordEntry} ORM entity — it carries the same
 * information in domain terms so both {@code InMemoryTraceStore} and the ORM store
 * share one contract.
 *
 * <p>{@link #equals(Object)}/{@link #hashCode()} are defined on {@link #getIdentity()} only, the
 * record's unique identity; use field-by-field comparison in tests that need to assert on the
 * full content. The raw {@link #getAssertionRaw()} text is carried verbatim and is never
 * re-serialized by the store (design rule 4, immutability of evidence).
 *
 * <p>A record whose content evidence retention removed is a tombstone ({@link #isRemoved()}): it has no
 * assertion text, no token references, no index keys and no policy. Everything else is kept, so lookups by
 * identity, execution pair and chain position still find it.
 *
 * @author Yuriy Movchan
 */
public final class StoredTraceRecord {

	private final RecordIdentity identity;

	private final String assertionRaw;

	private final String contentDigest;

	private final VerificationResult verification;

	private final ReceiptEntry receipt;

	private final IngestionFlags flags;

	private final ExecutionIdentity execution;

	private final ChainPosition chainPosition;

	private final String prevRecordHash;

	private final List<TokenRef> tokenRefs;

	private final String eventKind;

	private final long signedAt;

	private final String nodeId;

	private final long createdAtMs;

	private final long version;

	private final PolicyRef policy;

	private final List<String> indexKeys;

	private final Long removedAtMs;

	public StoredTraceRecord(RecordIdentity identity, String assertionRaw, String contentDigest,
			VerificationResult verification, ReceiptEntry receipt, IngestionFlags flags, ExecutionIdentity execution,
			ChainPosition chainPosition, String prevRecordHash, List<TokenRef> tokenRefs, String eventKind, long signedAt, String nodeId,
			long createdAtMs, long version) {
		this(identity, assertionRaw, contentDigest, verification, receipt, flags, execution, chainPosition,
				prevRecordHash, tokenRefs, eventKind, signedAt, nodeId, createdAtMs, version, null);
	}

	/**
	 * @param policy the {@code trace.policy} release the record names, or {@code null} when it names none
	 */
	public StoredTraceRecord(RecordIdentity identity, String assertionRaw, String contentDigest,
			VerificationResult verification, ReceiptEntry receipt, IngestionFlags flags, ExecutionIdentity execution,
			ChainPosition chainPosition, String prevRecordHash, List<TokenRef> tokenRefs, String eventKind, long signedAt, String nodeId,
			long createdAtMs, long version, PolicyRef policy) {
		this(identity, assertionRaw, contentDigest, verification, receipt, flags, execution, chainPosition,
				prevRecordHash, tokenRefs, eventKind, signedAt, nodeId, createdAtMs, version, policy, null);
	}

	/**
	 * @param indexKeys the derived {@code sess}/{@code init}/{@code res} keys of the record, or {@code null}
	 *                  for none
	 */
	public StoredTraceRecord(RecordIdentity identity, String assertionRaw, String contentDigest,
			VerificationResult verification, ReceiptEntry receipt, IngestionFlags flags, ExecutionIdentity execution,
			ChainPosition chainPosition, String prevRecordHash, List<TokenRef> tokenRefs, String eventKind, long signedAt, String nodeId,
			long createdAtMs, long version, PolicyRef policy, List<String> indexKeys) {
		this(identity, assertionRaw, contentDigest, verification, receipt, flags, execution, chainPosition,
				prevRecordHash, tokenRefs, eventKind, signedAt, nodeId, createdAtMs, version, policy, indexKeys, null);
	}

	/**
	 * @param removedAtMs when evidence retention removed the content of the record, epoch milliseconds, or
	 *                    {@code null} for a record that still holds its content. A removed record (a
	 *                    tombstone) has no assertion text, no token references, no index keys and no
	 *                    policy; a record that is not removed always has its assertion text
	 * @throws IllegalArgumentException when a removed record carries content
	 */
	public StoredTraceRecord(RecordIdentity identity, String assertionRaw, String contentDigest,
			VerificationResult verification, ReceiptEntry receipt, IngestionFlags flags, ExecutionIdentity execution,
			ChainPosition chainPosition, String prevRecordHash, List<TokenRef> tokenRefs, String eventKind, long signedAt, String nodeId,
			long createdAtMs, long version, PolicyRef policy, List<String> indexKeys, Long removedAtMs) {
		this.identity = Objects.requireNonNull(identity, "identity");
		if (removedAtMs == null) {
			this.assertionRaw = Objects.requireNonNull(assertionRaw, "assertionRaw");
		} else if (assertionRaw != null || (tokenRefs != null && !tokenRefs.isEmpty())
				|| (indexKeys != null && !indexKeys.isEmpty()) || policy != null) {
			throw new IllegalArgumentException("A removed record carries no assertion, token references, index keys or policy");
		} else {
			this.assertionRaw = null;
		}
		this.removedAtMs = removedAtMs;
		this.contentDigest = Objects.requireNonNull(contentDigest, "contentDigest");
		this.verification = Objects.requireNonNull(verification, "verification");
		this.receipt = Objects.requireNonNull(receipt, "receipt");
		this.flags = new IngestionFlags(Objects.requireNonNull(flags, "flags"));
		this.execution = execution;
		this.chainPosition = Objects.requireNonNull(chainPosition, "chainPosition");
		this.prevRecordHash = Objects.requireNonNull(prevRecordHash, "prevRecordHash");
		this.tokenRefs = tokenRefs == null ? Collections.emptyList()
				: Collections.unmodifiableList(new ArrayList<>(tokenRefs));
		this.eventKind = Objects.requireNonNull(eventKind, "eventKind");
		this.signedAt = signedAt;
		this.nodeId = Objects.requireNonNull(nodeId, "nodeId");
		this.createdAtMs = createdAtMs;
		this.version = version;
		this.policy = policy;
		this.indexKeys = indexKeys == null ? Collections.emptyList()
				: Collections.unmodifiableList(new ArrayList<>(indexKeys));
	}

	public RecordIdentity getIdentity() {
		return identity;
	}

	/**
	 * @return the verbatim assertion text; {@code null} exactly when the record {@link #isRemoved() is removed}
	 */
	public String getAssertionRaw() {
		return assertionRaw;
	}

	/**
	 * @return {@code true} for a tombstone: evidence retention removed the assertion text and the derived
	 *         token, index and policy keys, and kept the identity, execution pair, chain position, content
	 *         digest, receipt, verification metadata and flags
	 */
	public boolean isRemoved() {
		return removedAtMs != null;
	}

	/**
	 * @return when evidence retention removed the content, epoch milliseconds, or {@code null} when the
	 *         record still holds its content
	 */
	public Long getRemovedAtMs() {
		return removedAtMs;
	}

	public String getContentDigest() {
		return contentDigest;
	}

	public VerificationResult getVerification() {
		return verification;
	}

	public ReceiptEntry getReceipt() {
		return receipt;
	}

	/**
	 * @return an independent copy of the current flags; mutating it never affects this record
	 */
	public IngestionFlags getFlags() {
		return flags.copy();
	}

	/**
	 * @return the execution the record belongs to, or {@code null} for a record without an execution
	 *         pair (a session-scoped kind: {@code AUTHENTICATION_EVENT} or {@code FIDO_CEREMONY}); such a
	 *         record matches no execution lookup
	 */
	public ExecutionIdentity getExecution() {
		return execution;
	}

	public ChainPosition getChainPosition() {
		return chainPosition;
	}

	public String getPrevRecordHash() {
		return prevRecordHash;
	}

	/**
	 * @return an unmodifiable list, never {@code null}
	 */
	public List<TokenRef> getTokenRefs() {
		return tokenRefs;
	}

	public String getEventKind() {
		return eventKind;
	}

	public long getSignedAt() {
		return signedAt;
	}

	public String getNodeId() {
		return nodeId;
	}

	public long getCreatedAtMs() {
		return createdAtMs;
	}

	/**
	 * @return the record's optimistic-concurrency version, as last observed by the store; used by {@link io.jans.lock.service.trace.store.TraceStore#updateRecordFlags}
	 *         callers to assert the expected value for a compare-and-swap write
	 */
	public long getVersion() {
		return version;
	}

	/**
	 * @return the {@code trace.policy} release the record names, or {@code null}
	 */
	public PolicyRef getPolicy() {
		return policy;
	}

	/**
	 * @return the derived session, initiator and resource index keys computed at ingestion, as an
	 *         unmodifiable list, never {@code null}. They are stored in their own column and are
	 *         never part of {@link #getTokenRefs()}
	 */
	public List<String> getIndexKeys() {
		return indexKeys;
	}

	/**
	 * @return an independent deep copy of this record (defensive copy of the mutable
	 *         {@link IngestionFlags} and the two lists; everything else is already immutable)
	 */
	public StoredTraceRecord copy() {
		return new StoredTraceRecord(identity, assertionRaw, contentDigest, verification, receipt, flags, execution,
				chainPosition, prevRecordHash, tokenRefs, eventKind, signedAt, nodeId, createdAtMs, version, policy,
				indexKeys, removedAtMs);
	}

	/**
	 * @return the tombstone of this record: an independent copy without assertion text, token references,
	 *         index keys and policy, removed at {@code removedAtMs}, with {@link #getVersion()} replaced
	 */
	public StoredTraceRecord asRemoved(long removedAtMs, long newVersion) {
		return new StoredTraceRecord(identity, null, contentDigest, verification, receipt, flags, execution,
				chainPosition, prevRecordHash, null, eventKind, signedAt, nodeId, createdAtMs, newVersion, null, null,
				removedAtMs);
	}

	/**
	 * @return an independent copy of this record with {@link #getFlags()} and {@link #getVersion()}
	 *         replaced; used by the store to apply {@code updateRecordFlags} without a full
	 *         re-construction call site
	 */
	public StoredTraceRecord withFlags(IngestionFlags newFlags, long newVersion) {
		return new StoredTraceRecord(identity, assertionRaw, contentDigest, verification, receipt, newFlags,
				execution, chainPosition, prevRecordHash, tokenRefs, eventKind, signedAt, nodeId, createdAtMs,
				newVersion, policy, indexKeys, removedAtMs);
	}

	@Override
	public boolean equals(Object o) {
		if (this == o) {
			return true;
		}
		if (!(o instanceof StoredTraceRecord)) {
			return false;
		}
		StoredTraceRecord other = (StoredTraceRecord) o;
		return identity.equals(other.identity);
	}

	@Override
	public int hashCode() {
		return identity.hashCode();
	}

	@Override
	public String toString() {
		return "StoredTraceRecord [identity=" + identity + ", contentDigest=" + contentDigest + ", receipt="
				+ receipt + ", flags=" + flags + ", execution=" + execution + ", chainPosition=" + chainPosition
				+ ", eventKind=" + eventKind + ", signedAt=" + signedAt + ", nodeId=" + nodeId + ", createdAtMs="
				+ createdAtMs + ", version=" + version + ", policy=" + policy + ", removedAtMs=" + removedAtMs + "]";
	}

}
