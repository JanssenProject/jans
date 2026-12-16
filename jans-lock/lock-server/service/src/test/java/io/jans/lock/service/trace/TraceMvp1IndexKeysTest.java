/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.trace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.security.KeyPair;
import java.util.List;
import java.util.stream.Collectors;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.jans.lock.service.trace.model.StoredTraceRecord;
import io.jans.lock.service.trace.store.TraceKeys;
import io.jans.lock.service.trace.testkit.TraceRecordBuilder;
import io.jans.lock.service.trace.testkit.TraceTestCrypto;
import io.jans.lock.service.trace.testkit.TraceTestHarness;

/**
 * MVP+1 Lock index-key suite (LOCK-18, LOCK-19, LOCK-20): the session, initiator and resource keys
 * written at ingestion and found through {@code TraceStore#findRecordsByIndexKey}. Runs against the
 * real service stack wired by {@link TraceTestHarness} over {@code InMemoryTraceStore}; subclasses
 * rerun it over the batch ingest paths.
 *
 * @author Yuriy Movchan
 */
public class TraceMvp1IndexKeysTest {

	private static final String DOMAIN = "domain-1";

	private static final String PRODUCER = "jans-auth-server";

	private static final String KID = "jans-auth-server-2026-01";

	private static final String INSTANCE = "auth-001";

	private static final String SESSION_ID = "7f3c9a";

	private static final String SESSION_ISSUER = "https://idp.example.org";

	private static final String SPONSOR_ISSUER = "https://idp.example.org";

	private static final String SPONSOR_SUB = "user-42";

	private static final long SIGNED_AT = 1_700_000_000L;

	private final TraceKeys traceKeys = TraceTestCrypto.traceKeys();

	private TraceTestHarness harness;

	private KeyPair keyPair;

	private int chainCounter;

	/** Override to run the same suite over another ingest path. */
	protected TraceTestHarness newHarness() {
		return new TraceTestHarness();
	}

	@BeforeEach
	void setUp() {
		harness = newHarness();
		keyPair = harness.registerKey(DOMAIN, PRODUCER, KID);
	}

	// -- fixtures -----------------------------------------------------------------------------------

	private String nextChain() {
		String chain = "chain-" + (++chainCounter);
		harness.registerChain(DOMAIN, PRODUCER, INSTANCE, chain);
		return chain;
	}

	private TraceRecordBuilder onFreshChain(TraceRecordBuilder builder) {
		return builder.producer(PRODUCER).kid(KID).producerInstanceId(INSTANCE).producerChainId(nextChain())
				.genesis().signedAt(SIGNED_AT);
	}

	private String ingest(String recordId, TraceRecordBuilder builder) {
		String json = builder.recordId(recordId).sign(keyPair.getPrivate());
		assertTrue(harness.ingest(json, harness.ctx(DOMAIN)).isAccepted());
		return recordId;
	}

	private TraceRecordBuilder capability(ObjectNode target) {
		TraceRecordBuilder builder = onFreshChain(TraceRecordBuilder.capabilityInvoked())
				.sessionId(SESSION_ID).sessionIssuer(SESSION_ISSUER)
				.withField(obj("action", "PublishReport", "resource_type", "Report", "outcome", "SUCCESS"), "trace",
						"event", "invocation");
		return target == null ? builder : builder.withField(target, "trace", "event", "target");
	}

	private static ObjectNode obj(String... pairs) {
		ObjectNode node = JsonNodeFactory.instance.objectNode();
		for (int i = 0; i < pairs.length; i += 2) {
			node.put(pairs[i], pairs[i + 1]);
		}
		return node;
	}

	private List<String> recordIds(String indexKey) {
		return harness.traceStore().findRecordsByIndexKey(DOMAIN, indexKey, SIGNED_AT, SIGNED_AT + 1, null, 100).stream()
				.map(r -> r.getIdentity().getRecordId()).collect(Collectors.toList());
	}

	// -- tests --------------------------------------------------------------------------------------

	@Test
	void lock18_19_20_recordsFoundBySessionInitiatorAndResourceKeys() {
		String auth = ingest(TraceRecordBuilder.freshRecordId(),
				onFreshChain(TraceRecordBuilder.authenticationEvent()));
		String started = ingest(TraceRecordBuilder.freshRecordId(),
				onFreshChain(TraceRecordBuilder.executionStarted())
						.withField(obj("issuer", SPONSOR_ISSUER, "sub", SPONSOR_SUB), "trace", "subject",
								"human_sponsor"));
		String invoked = ingest(TraceRecordBuilder.freshRecordId(),
				capability(obj("resource_type", "Report", "resource_id", "q3-revenue")));

		String sessionKey = traceKeys.sessionKey(DOMAIN, SESSION_ISSUER, SESSION_ID);
		assertEquals(3, recordIds(sessionKey).size());
		assertTrue(recordIds(sessionKey).containsAll(List.of(auth, started, invoked)));
		assertEquals(List.of(started), recordIds(traceKeys.initiatorKey(DOMAIN, SPONSOR_ISSUER, SPONSOR_SUB)));
		assertEquals(List.of(invoked), recordIds(traceKeys.resourceKey(DOMAIN, "Report", "q3-revenue")));
	}

	@Test
	void lock20_capabilityInvokedWithoutTarget_hasNoResourceKey() {
		String recordId = ingest(TraceRecordBuilder.freshRecordId(), capability(null));

		StoredTraceRecord stored = harness.getRecord(DOMAIN, recordId, PRODUCER);

		assertEquals(List.of(traceKeys.sessionKey(DOMAIN, SESSION_ISSUER, SESSION_ID)), stored.getIndexKeys());
		assertTrue(recordIds(traceKeys.resourceKey(DOMAIN, "Report", "q3-revenue")).isEmpty());
	}

	@Test
	void lock18_authorizationDecisionWithoutSession_hasNoSessionKey() {
		String recordId = ingest(TraceRecordBuilder.freshRecordId(),
				onFreshChain(TraceRecordBuilder.authorizationDecision()).withoutSessionPair());

		StoredTraceRecord stored = harness.getRecord(DOMAIN, recordId, PRODUCER);

		assertTrue(stored.getIndexKeys().isEmpty());
		assertTrue(recordIds(traceKeys.sessionKey(DOMAIN, SESSION_ISSUER, SESSION_ID)).isEmpty());
	}

	@Test
	void lock18_initiatorKeyOnlyOnExecutionStarted() {
		ingest(TraceRecordBuilder.freshRecordId(), onFreshChain(TraceRecordBuilder.authenticationEvent()));

		assertTrue(recordIds(traceKeys.initiatorKey(DOMAIN, SPONSOR_ISSUER, "7f3c9a")).isEmpty());
	}

	@Test
	void lock18_periodNotCoveringSignedAt_returnsNothing() {
		ingest(TraceRecordBuilder.freshRecordId(), onFreshChain(TraceRecordBuilder.authenticationEvent()));

		String sessionKey = traceKeys.sessionKey(DOMAIN, SESSION_ISSUER, SESSION_ID);

		assertTrue(harness.traceStore().findRecordsByIndexKey(DOMAIN, sessionKey, SIGNED_AT + 1, SIGNED_AT + 100, null, 10)
				.isEmpty());
		assertTrue(harness.traceStore().findRecordsByIndexKey(DOMAIN, sessionKey, SIGNED_AT - 100, SIGNED_AT, null, 10)
				.isEmpty());
	}

}
