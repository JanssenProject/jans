/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.trace.investigate;

/**
 * Status of one link between records of the evidence chain (MVP+1 §7.2). The wire value is the
 * lower-case name used in query results.
 *
 * @author Yuriy Movchan
 */
public enum LinkStatus {

	RESOLVED("resolved"),

	PENDING("pending"),

	CONFLICT("conflict"),

	/** MVP+1 §7.2 and LOCK-16: evidence retention removed the content of the target or of the source record that held the reference, always with {@link LinkReason#RETENTION}. */
	REMOVED("removed");

	private final String wireValue;

	LinkStatus(String wireValue) {
		this.wireValue = wireValue;
	}

	public String getWireValue() {
		return wireValue;
	}

	@Override
	public String toString() {
		return wireValue;
	}

}
