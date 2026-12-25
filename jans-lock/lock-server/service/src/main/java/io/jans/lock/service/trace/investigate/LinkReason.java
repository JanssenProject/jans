/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.trace.investigate;

/**
 * Reason of a link that is not resolved (MVP+1 §7.2). The wire value is the one the contract table
 * lists.
 *
 * @author Yuriy Movchan
 */
public enum LinkReason {

	/** A referenced or expected record has not arrived; it can still arrive. */
	RECORD_NOT_RECEIVED("record_not_received"),

	/** The record that should hold the reference does not have it. */
	NO_REFERENCE("no_reference"),

	EXECUTION_MISMATCH("execution_mismatch"),

	TOKEN_MISMATCH("token_mismatch"),

	SESSION_MISMATCH("session_mismatch"),

	WRONG_PARENT_KIND("wrong_parent_kind"),

	MULTIPLE_CANDIDATES("multiple_candidates"),

	/**
	 * MVP+1 §7.2 and LOCK-16: the reason of every {@link LinkStatus#REMOVED} link. Evidence retention removed the
	 * content of the target, or the content of the source record that held the reference to the target, unlike
	 * {@link #RECORD_NOT_RECEIVED}, where the target never arrived.
	 */
	RETENTION("retention");

	private final String wireValue;

	LinkReason(String wireValue) {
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
