/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.trace.model;

/**
 * Outcome of removing the content of one record by evidence retention. The removal is a
 * compare-and-swap on the record row, so a row is turned into a tombstone exactly once.
 *
 * @author Yuriy Movchan
 */
public enum RetentionOutcome {

	/** The row held content received before the cutoff and is now a tombstone. */
	REMOVED,

	/** The row is already a tombstone; nothing was written. */
	ALREADY_REMOVED,

	/** The row was received at or after the cutoff, or has no retention scan key; nothing was written. */
	NOT_DUE,

	/** No record row exists with this key. */
	NOT_FOUND

}
