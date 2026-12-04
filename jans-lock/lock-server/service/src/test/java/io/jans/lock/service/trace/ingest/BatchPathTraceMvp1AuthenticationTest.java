/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.trace.ingest;

import io.jans.lock.service.trace.TraceMvp1AuthenticationTest;
import io.jans.lock.service.trace.testkit.TraceTestHarness;

/**
 * Reruns {@link TraceMvp1AuthenticationTest} with every submission going through
 * {@code TraceIngestionService.ingestBatch} as a batch of one.
 *
 * @author Yuriy Movchan
 */
public class BatchPathTraceMvp1AuthenticationTest extends TraceMvp1AuthenticationTest {

	@Override
	protected TraceTestHarness newHarness() {
		return new TraceTestHarness().useBatchPath();
	}

}
