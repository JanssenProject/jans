/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.trace.investigate;

import java.util.Objects;

import io.jans.lock.service.trace.model.StoredTraceRecord;

/**
 * The execution-level links of one record, computed together so the bootstrap lookup runs once
 * (MVP+1 §7.2): the link from the execution to its bootstrap record, and the link from that bootstrap
 * to the authentication record. Immutable.
 *
 * @author Yuriy Movchan
 */
public final class ExecutionLinks {

	private final TraceLink bootstrapLink;

	private final TraceLink authenticationLink;

	private final StoredTraceRecord bootstrap;

	ExecutionLinks(TraceLink bootstrapLink, TraceLink authenticationLink, StoredTraceRecord bootstrap) {
		this.bootstrapLink = Objects.requireNonNull(bootstrapLink, "bootstrapLink");
		this.authenticationLink = Objects.requireNonNull(authenticationLink, "authenticationLink");
		this.bootstrap = bootstrap;
	}

	public TraceLink getBootstrapLink() {
		return bootstrapLink;
	}

	public TraceLink getAuthenticationLink() {
		return authenticationLink;
	}

	/**
	 * @return the bootstrap record when exactly one {@code EXECUTION_STARTED} record exists for the
	 *         execution, whatever the status of the bootstrap link (it is also present on
	 *         {@code token_mismatch}, and it is a tombstone on {@code removed/retention}); {@code null}
	 *         when there is none or more than one
	 */
	public StoredTraceRecord getBootstrap() {
		return bootstrap;
	}

}
