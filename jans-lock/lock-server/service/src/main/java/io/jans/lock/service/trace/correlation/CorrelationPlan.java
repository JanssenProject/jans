/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.trace.correlation;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

import io.jans.lock.service.trace.model.ChainPosition;
import io.jans.lock.service.trace.model.ExecutionIdentity;
import io.jans.lock.service.trace.model.IngestionFlags;
import io.jans.lock.service.trace.model.RecordIdentity;
import io.jans.lock.service.trace.model.StoredTraceRecord;

/**
 * The output of {@link TraceCorrelationService#plan}: everything the ingestion pipeline
 * needs to build the {@code StoredTraceRecord} it is about to insert, plus the neighbor rows
 * {@link TraceCorrelationService#afterInsert} must update once the insert succeeds (design §8,
 * §9).
 *
 * @author Yuriy Movchan
 */
public final class CorrelationPlan {

	private final IngestionFlags flags;

	private final ChainPosition position;

	private final ExecutionIdentity execution;

	private final List<String> tokenKeys;

	private final List<RecordIdentity> equivocationPeers;

	private final List<StoredTraceRecord> successors;

	private final List<StoredTraceRecord> positionRows;

	private final List<String> warnings;

	private final List<String> indexKeys;

	public CorrelationPlan(IngestionFlags flags, ChainPosition position, ExecutionIdentity execution,
			List<String> tokenKeys, List<RecordIdentity> equivocationPeers,
			List<StoredTraceRecord> successors, List<String> warnings) {
		this(flags, position, execution, tokenKeys, equivocationPeers, successors, Collections.emptyList(), warnings);
	}

	/**
	 * @param positionRows the records at {@code position} when the plan was made; a successor's
	 *                     link is judged against them when the rows after the insert cannot be read
	 */
	public CorrelationPlan(IngestionFlags flags, ChainPosition position, ExecutionIdentity execution,
			List<String> tokenKeys, List<RecordIdentity> equivocationPeers, List<StoredTraceRecord> successors,
			List<StoredTraceRecord> positionRows, List<String> warnings) {
		this(flags, position, execution, tokenKeys, equivocationPeers, successors, positionRows, warnings,
				Collections.emptyList());
	}

	/**
	 * @param indexKeys the {@code sess}/{@code init}/{@code res} keys of the record, deduplicated
	 */
	public CorrelationPlan(IngestionFlags flags, ChainPosition position, ExecutionIdentity execution,
			List<String> tokenKeys, List<RecordIdentity> equivocationPeers, List<StoredTraceRecord> successors,
			List<StoredTraceRecord> positionRows, List<String> warnings, List<String> indexKeys) {
		this.indexKeys = unmodifiable(indexKeys);
		this.flags = new IngestionFlags(Objects.requireNonNull(flags, "flags"));
		this.position = Objects.requireNonNull(position, "position");
		this.execution = execution;
		this.tokenKeys = unmodifiable(tokenKeys);
		this.equivocationPeers = unmodifiable(equivocationPeers);
		this.successors = unmodifiable(successors);
		this.positionRows = unmodifiable(positionRows);
		this.warnings = unmodifiable(warnings);
	}

	/**
	 * @return an independent copy of the computed ingestion flags
	 */
	public IngestionFlags getFlags() {
		return flags.copy();
	}

	public ChainPosition getPosition() {
		return position;
	}

	/**
	 * @return the execution the record belongs to, or {@code null} for a record without an execution pair
	 */
	public ExecutionIdentity getExecution() {
		return execution;
	}

	/**
	 * @return the {@code key("tok", …)} values for this record's token references, deduplicated
	 *         with order preserved; never {@code null}
	 */
	public List<String> getTokenKeys() {
		return tokenKeys;
	}

	/**
	 * @return the derived session, initiator and resource keys for this record, deduplicated with
	 *         order preserved; never {@code null}
	 */
	public List<String> getIndexKeys() {
		return indexKeys;
	}

	/**
	 * @return the identities of the other records already occupying this record's chain position,
	 *         empty unless this is an equivocation
	 */
	public List<RecordIdentity> getEquivocationPeers() {
		return equivocationPeers;
	}

	/**
	 * @return the rows already stored at {@code sequence_number + 1}, to be revisited by
	 *         {@link TraceCorrelationService#afterInsert}
	 */
	public List<StoredTraceRecord> getSuccessors() {
		return successors;
	}

	/** @return the records at {@link #getPosition()} when the plan was made */
	public List<StoredTraceRecord> getPositionRows() {
		return positionRows;
	}

	/**
	 * @return non-rejecting findings carried over from {@link io.jans.lock.service.trace.validate.CorrelationInputs}
	 */
	public List<String> getWarnings() {
		return warnings;
	}

	private static <T> List<T> unmodifiable(List<T> source) {
		return source == null ? Collections.emptyList() : Collections.unmodifiableList(new ArrayList<>(source));
	}

	@Override
	public String toString() {
		return "CorrelationPlan [flags=" + flags + ", position=" + position + ", execution=" + execution
				 + ", tokenKeys=" + tokenKeys + ", equivocationPeers="
				+ equivocationPeers + ", successors=" + successors.size() + ", warnings=" + warnings + "]";
	}

}
