/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.trace.investigate;

/**
 * The three links the investigation views report (MVP+1 §5, §7.2): invocation to decision,
 * execution to bootstrap, bootstrap to authentication.
 *
 * @author Yuriy Movchan
 */
public enum LinkKind {

	DECISION("decision"),

	BOOTSTRAP("bootstrap"),

	AUTHENTICATION("authentication");

	private final String wireValue;

	LinkKind(String wireValue) {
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
