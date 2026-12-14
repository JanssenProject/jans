/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.trace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.security.KeyPair;
import java.util.List;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;

import io.jans.lock.model.error.TraceErrorResponseType;
import io.jans.lock.service.trace.error.TraceValidationException;
import io.jans.lock.service.trace.identity.TraceRequestContext;
import io.jans.lock.service.trace.ingest.AcceptanceResult;
import io.jans.lock.service.trace.model.ExecutionIdentity;
import io.jans.lock.service.trace.model.StoredTraceRecord;
import io.jans.lock.service.trace.testkit.TraceRecordBuilder;
import io.jans.lock.service.trace.testkit.TraceTestHarness;

/**
 * MVP+1 Lock correlation suite (LOCK-1 to LOCK-8, LOCK-10; tests LOCK-T1 to T6, T8): the
 * {@code AUTHENTICATION_EVENT} and {@code EXECUTION_STARTED} kinds, the optional execution pair of
 * {@code AUTHENTICATION_EVENT}, the required session pair, and the unchanged rules of the MVP kinds.
 * Runs against the real service stack wired by {@link TraceTestHarness} over {@code InMemoryTraceStore};
 * subclasses rerun it over the batch ingest paths.
 *
 * @author Yuriy Movchan
 */
public class TraceMvp1AuthenticationTest {

	private static final String DOMAIN = "domain-1";

	private static final String PRODUCER = "jans-auth-server";

	private static final String KID = "jans-auth-server-2026-01";

	private static final String INSTANCE = "auth-001";

	private static final String CHAIN = "chain-03JABC9Z0K";

	private static final String EXECUTION_AUTHORITY = "spiffe://example.org/agent/planner";

	private static final String TRACE_EXECUTION_ID = "exec-01JABCXYZQK8P5N9F2C7R3T4V6";

	private static final String SESSION_ID = "7f3c9a";

	private static final String SESSION_ISSUER = "https://idp.example.org";

	private TraceTestHarness harness;

	/** Override to run the same suite over another ingest path. */
	protected TraceTestHarness newHarness() {
		return new TraceTestHarness();
	}

	@BeforeEach
	void setUp() {
		harness = newHarness();
	}

	// -- fixtures -----------------------------------------------------------------------------------

	private KeyPair registerProducer() {
		KeyPair keyPair = harness.registerKey(DOMAIN, PRODUCER, KID);
		harness.registerChain(DOMAIN, PRODUCER, INSTANCE, CHAIN);
		return keyPair;
	}

	private TraceRequestContext ctx() {
		return harness.ctx(DOMAIN);
	}

	private TraceValidationException ingestRejected(String json) {
		TraceRequestContext requestContext = ctx();
		return assertThrows(TraceValidationException.class, () -> harness.ingest(json, requestContext));
	}

	private void assertRejectedInvalidAssertion(String json, String reason) {
		TraceValidationException ex = ingestRejected(json);
		assertEquals(TraceErrorResponseType.INVALID_ASSERTION, ex.getErrorId());
		assertEquals(reason, ex.getReason());
		assertEquals(0, harness.store().snapshot().size());
	}

	private TraceRecordBuilder authentication() {
		return TraceRecordBuilder.authenticationEvent().genesis();
	}

	private TraceRecordBuilder executionStarted() {
		return TraceRecordBuilder.executionStarted().genesis();
	}

	// -- LOCK-T1 ------------------------------------------------------------------------------------

	/**
	 * LOCK-T1: an {@code AUTHENTICATION_EVENT} with the session pair and no execution pair is accepted,
	 * stored, retrievable by record id, and never returned by an execution lookup.
	 */
	@Test
	void lockT1_authenticationEventWithoutExecutionPair_acceptedStoredRetrievableNotInExecutionLookup() {
		KeyPair keyPair = registerProducer();
		String recordId = TraceRecordBuilder.freshRecordId();
		String json = authentication().recordId(recordId).sign(keyPair.getPrivate());

		AcceptanceResult result = harness.ingest(json, ctx());

		assertTrue(result.isAccepted());
		assertFalse(result.isIdempotentReplay());
		assertEquals(recordId, result.getRecordId());
		assertEquals(1L, result.getReceiptSequence());

		StoredTraceRecord stored = harness.getRecord(DOMAIN, recordId, PRODUCER);
		assertEquals(json, stored.getAssertionRaw());
		assertEquals(TraceConstants.EVENT_KIND_AUTHENTICATION_EVENT, stored.getEventKind());
		assertNull(stored.getExecution());
		assertEquals(1, harness.store().snapshot().size());
		assertEquals(recordId, harness.getRecord(DOMAIN, recordId, null).getIdentity().getRecordId());

		assertThrows(TraceValidationException.class,
				() -> harness.getExecution(DOMAIN, TRACE_EXECUTION_ID, null, 0, 100));
		assertThrows(TraceValidationException.class,
				() -> harness.getExecution(DOMAIN, TRACE_EXECUTION_ID, EXECUTION_AUTHORITY, 0, 100));
		assertThrows(TraceValidationException.class, () -> harness.getExecution(DOMAIN, recordId, null, 0, 100));
		assertThrows(TraceValidationException.class, () -> harness.getExecution(DOMAIN, SESSION_ID, null, 0, 100));
		assertTrue(harness.store().findExecutionAuthorities(DOMAIN, TRACE_EXECUTION_ID).isEmpty());
		assertTrue(harness.store()
				.findRecordsByExecution(new ExecutionIdentity(DOMAIN, EXECUTION_AUTHORITY, TRACE_EXECUTION_ID), 0, 100)
				.isEmpty());
		assertTrue(harness.verifyDomain(DOMAIN).isOk());
	}

	@Test
	void lockT1_authenticationEventWithoutExecutionPair_replayIsIdempotent() {
		KeyPair keyPair = registerProducer();
		String json = authentication().sign(keyPair.getPrivate());

		AcceptanceResult first = harness.ingest(json, ctx());
		AcceptanceResult replay = harness.ingest(json, ctx());

		assertTrue(replay.isIdempotentReplay());
		assertEquals(first.getReceiptSequence(), replay.getReceiptSequence());
		assertEquals(1, harness.store().snapshot().size());
	}

	@Test
	void authenticationEvent_withoutExecutionPair_doesNotJoinExecutionOfOtherRecords() {
		KeyPair keyPair = registerProducer();
		String authId = TraceRecordBuilder.freshRecordId();
		String authJson = authentication().recordId(authId).sign(keyPair.getPrivate());
		assertTrue(harness.ingest(authJson, ctx()).isAccepted());

		String startedId = TraceRecordBuilder.freshRecordId();
		String startedJson = executionStarted().recordId(startedId).producerChainId("chain-03JABC9Z0L")
				.sign(keyPair.getPrivate());
		harness.registerChain(DOMAIN, PRODUCER, INSTANCE, "chain-03JABC9Z0L");
		assertTrue(harness.ingest(startedJson, ctx()).isAccepted());

		var execution = harness.getExecution(DOMAIN, TRACE_EXECUTION_ID, EXECUTION_AUTHORITY, 0, 100);

		assertEquals(1, execution.getRecords().size());
		assertEquals(startedId, execution.getRecords().get(0).getIdentity().getRecordId());
		assertEquals(List.of(EXECUTION_AUTHORITY), harness.store().findExecutionAuthorities(DOMAIN, TRACE_EXECUTION_ID));
		assertNull(harness.getRecord(DOMAIN, authId, PRODUCER).getExecution());
	}

	// -- AUTHENTICATION_EVENT with both pairs ---------------------------------------------------------

	@Test
	void authenticationEvent_withExecutionPairAndSessionPair_acceptedAndFoundByExecution() {
		KeyPair keyPair = registerProducer();
		String recordId = TraceRecordBuilder.freshRecordId();
		String json = authentication().recordId(recordId).traceExecutionId(TRACE_EXECUTION_ID)
				.executionAuthority(EXECUTION_AUTHORITY).sign(keyPair.getPrivate());

		assertTrue(harness.ingest(json, ctx()).isAccepted());

		StoredTraceRecord stored = harness.getRecord(DOMAIN, recordId, PRODUCER);
		assertEquals(new ExecutionIdentity(DOMAIN, EXECUTION_AUTHORITY, TRACE_EXECUTION_ID), stored.getExecution());
		var execution = harness.getExecution(DOMAIN, TRACE_EXECUTION_ID, null, 0, 100);
		assertEquals(1, execution.getRecords().size());
		assertEquals(recordId, execution.getRecords().get(0).getIdentity().getRecordId());
	}

	// -- LOCK-T2 ------------------------------------------------------------------------------------

	@Test
	void lockT2_authenticationEventWithoutSessionId_rejected() {
		KeyPair keyPair = registerProducer();
		String json = authentication().withoutField("trace", "session_id").sign(keyPair.getPrivate());

		assertRejectedInvalidAssertion(json, "missing:trace.session_id");
	}

	@Test
	void lockT2_authenticationEventWithoutSessionIssuer_rejected() {
		KeyPair keyPair = registerProducer();
		String json = authentication().withoutField("trace", "session_issuer").sign(keyPair.getPrivate());

		assertRejectedInvalidAssertion(json, "missing:trace.session_issuer");
	}

	@Test
	void lockT2_authenticationEventWithoutSessionPair_rejected() {
		KeyPair keyPair = registerProducer();
		String json = authentication().withoutSessionPair().sign(keyPair.getPrivate());

		assertRejectedInvalidAssertion(json, "missing:trace.session_id");
	}

	@Test
	void authenticationEvent_sessionIdLongerThan255_rejected() {
		KeyPair keyPair = registerProducer();
		String json = authentication().sessionId("s".repeat(256)).sign(keyPair.getPrivate());

		assertRejectedInvalidAssertion(json, "length:trace.session_id");
	}

	@Test
	void authenticationEvent_sessionIssuerNotCanonical_rejected() {
		KeyPair keyPair = registerProducer();
		String json = authentication().sessionIssuer("idp.example.org").sign(keyPair.getPrivate());

		assertRejectedInvalidAssertion(json, "invalid:trace.session_issuer");
	}

	// -- LOCK-T3 ------------------------------------------------------------------------------------

	@Test
	void lockT3_authenticationEventWithOnlyExecutionId_rejected() {
		KeyPair keyPair = registerProducer();
		String json = authentication().traceExecutionId(TRACE_EXECUTION_ID).sign(keyPair.getPrivate());

		assertRejectedInvalidAssertion(json, "missing:trace.execution_authority");
	}

	@Test
	void lockT3_authenticationEventWithOnlyExecutionAuthority_rejected() {
		KeyPair keyPair = registerProducer();
		String json = authentication().executionAuthority(EXECUTION_AUTHORITY).sign(keyPair.getPrivate());

		assertRejectedInvalidAssertion(json, "missing:trace.trace_execution_id");
	}

	// -- EXECUTION_STARTED (LOCK-3) -------------------------------------------------------------------

	@Test
	void lockT3_executionStartedWithBothPairs_acceptedAndFoundByExecution() {
		KeyPair keyPair = registerProducer();
		String recordId = TraceRecordBuilder.freshRecordId();
		String json = executionStarted().recordId(recordId).sign(keyPair.getPrivate());

		assertTrue(harness.ingest(json, ctx()).isAccepted());

		var execution = harness.getExecution(DOMAIN, TRACE_EXECUTION_ID, EXECUTION_AUTHORITY, 0, 100);
		assertEquals(1, execution.getRecords().size());
		assertEquals(TraceConstants.EVENT_KIND_EXECUTION_STARTED, execution.getRecords().get(0).getEventKind());
	}

	@Test
	void executionStarted_withoutExecutionPair_rejected() {
		KeyPair keyPair = registerProducer();
		String json = executionStarted().withoutExecutionPair().sign(keyPair.getPrivate());

		assertRejectedInvalidAssertion(json, "missing:trace.trace_execution_id");
	}

	@Test
	void executionStarted_withOnlyExecutionId_rejected() {
		KeyPair keyPair = registerProducer();
		String json = executionStarted().withoutField("trace", "execution_authority").sign(keyPair.getPrivate());

		assertRejectedInvalidAssertion(json, "missing:trace.execution_authority");
	}

	@Test
	void executionStarted_withoutSessionId_rejected() {
		KeyPair keyPair = registerProducer();
		String json = executionStarted().withoutField("trace", "session_id").sign(keyPair.getPrivate());

		assertRejectedInvalidAssertion(json, "missing:trace.session_id");
	}

	@Test
	void executionStarted_withoutSessionIssuer_rejected() {
		KeyPair keyPair = registerProducer();
		String json = executionStarted().withoutField("trace", "session_issuer").sign(keyPair.getPrivate());

		assertRejectedInvalidAssertion(json, "missing:trace.session_issuer");
	}

	@Test
	void executionStarted_sessionIdLongerThan255_rejected() {
		KeyPair keyPair = registerProducer();
		String json = executionStarted().sessionId("s".repeat(256)).sign(keyPair.getPrivate());

		assertRejectedInvalidAssertion(json, "length:trace.session_id");
	}

	// -- LOCK-6 / LOCK-T4: AUTHENTICATION_EVENT schema ------------------------------------------------

	private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

	private static JsonNode obj(String... kv) {
		var node = NODES.objectNode();
		for (int i = 0; i < kv.length; i += 2) {
			node.put(kv[i], kv[i + 1]);
		}
		return node;
	}

	private static Arguments c(String name, UnaryOperator<TraceRecordBuilder> mutation, String reason) {
		return Arguments.of(name, mutation, reason);
	}

	@Test
	void lock6_fullAuthenticationEventSuccess_accepted() {
		KeyPair keyPair = registerProducer();
		String json = authentication().sign(keyPair.getPrivate());

		assertTrue(harness.ingest(json, ctx()).isAccepted());
		assertEquals(1, harness.store().snapshot().size());
	}

	@Test
	void lock6_authenticationEventFailureWithoutHumanPrincipal_accepted() {
		KeyPair keyPair = registerProducer();
		String json = authentication().withField("FAILURE", "trace", "event", "outcome")
				.withoutField("trace", "subject").sign(keyPair.getPrivate());

		assertTrue(harness.ingest(json, ctx()).isAccepted());
	}

	@Test
	void lock6_authenticationEventMinimalEvent_accepted() {
		KeyPair keyPair = registerProducer();
		String json = authentication().withoutField("trace", "event", "acr").withoutField("trace", "event", "amr")
				.sign(keyPair.getPrivate());

		assertTrue(harness.ingest(json, ctx()).isAccepted());
	}

	static Stream<Arguments> authenticationRejections() {
		JsonNode fact = obj("action", "read", "resource_type", "report", "outcome", "ALLOW");
		return Stream.of(
				c("decision", b -> b.withField(fact, "trace", "event", "decision"), "forbidden:trace.event.decision"),
				c("decisions", b -> b.withField(NODES.arrayNode().add(fact), "trace", "event", "decisions"),
						"forbidden:trace.event.decisions"),
				c("invocation", b -> b.withField(fact, "trace", "event", "invocation"),
						"forbidden:trace.event.invocation"),
				c("invocations", b -> b.withField(NODES.arrayNode().add(fact), "trace", "event", "invocations"),
						"forbidden:trace.event.invocations"),
				c("policy", b -> b.withField(obj("policy_store_id", "ps-1"), "trace", "policy"),
						"forbidden:trace.policy"),
				c("missingOutcome", b -> b.withoutField("trace", "event", "outcome"), "missing:trace.event.outcome"),
				c("badOutcome", b -> b.withField("ALLOW", "trace", "event", "outcome"),
						"invalid:trace.event.outcome"),
				c("missingAuthMethod", b -> b.withoutField("trace", "event", "auth_method"),
						"missing:trace.event.auth_method"),
				c("emptyAuthMethod", b -> b.withField("", "trace", "event", "auth_method"),
						"empty:trace.event.auth_method"),
				c("acrNotString", b -> b.withField(NODES.numberNode(1), "trace", "event", "acr"),
						"type:trace.event.acr"),
				c("amrNotArray", b -> b.withField("hwk", "trace", "event", "amr"), "type:trace.event.amr"),
				c("amrNonString", b -> b.withField(NODES.arrayNode().add("hwk").add(1), "trace", "event", "amr"),
						"type:trace.event.amr[1]"),
				c("successWithoutHumanPrincipal", b -> b.withoutField("trace", "subject"),
						"missing:trace.subject.human_principal"),
				c("humanPrincipalWithoutSub", b -> b.withoutField("trace", "subject", "human_principal", "sub"),
						"missing:trace.subject.human_principal.sub"),
				c("humanPrincipalWithoutIssuer", b -> b.withoutField("trace", "subject", "human_principal", "issuer"),
						"missing:trace.subject.human_principal.issuer"),
				c("humanPrincipalNotObject", b -> b.withField("alice", "trace", "subject", "human_principal"),
						"type:trace.subject.human_principal"),
				c("failureWithBadHumanPrincipal",
						b -> b.withField("FAILURE", "trace", "event", "outcome")
								.withoutField("trace", "subject", "human_principal", "sub"),
						"missing:trace.subject.human_principal.sub"),
				c("tokensNotArray", b -> b.withField("x", "trace", "event", "tokens"), "type:trace.event.tokens"));
	}

	@ParameterizedTest(name = "lockT4_authenticationEvent_{0}_rejected")
	@MethodSource("authenticationRejections")
	void lockT4_authenticationEventRejected(String name, UnaryOperator<TraceRecordBuilder> mutation, String reason) {
		KeyPair keyPair = registerProducer();
		String json = mutation.apply(authentication()).sign(keyPair.getPrivate());

		assertRejectedInvalidAssertion(json, reason);
	}

	// -- LOCK-7 / LOCK-T5: EXECUTION_STARTED bootstrap schema ------------------------------------------

	private static final String RAW_JWS = "eyJhbGciOiJFUzI1NiJ9.eyJzdWIiOiI3ZjNjOWEifQ.c2lnbmF0dXJlLXZhbHVl";

	@Test
	void lock7_fullExecutionStarted_accepted() {
		KeyPair keyPair = registerProducer();
		String json = executionStarted().sign(keyPair.getPrivate());

		assertTrue(harness.ingest(json, ctx()).isAccepted());
	}

	@Test
	void lock7_executionStartedWithoutUpstreamTokenRef_accepted() {
		KeyPair keyPair = registerProducer();
		String json = executionStarted().withoutField("trace", "event", "bootstrap", "upstream_token_ref")
				.sign(keyPair.getPrivate());

		assertTrue(harness.ingest(json, ctx()).isAccepted());
	}

	@Test
	void lock7_executionStartedWithTokensAndFingerprintRefs_accepted() {
		KeyPair keyPair = registerProducer();
		JsonNode tokens = NODES.arrayNode().add(obj("issuer", "https://idp.example.org", "token_type", "access_token",
				"fingerprint", "sha256:" + "ab".repeat(32)));
		String json = executionStarted().withField(tokens, "trace", "event", "tokens")
				.withField("sha256:" + "cd".repeat(32), "trace", "event", "bootstrap", "issued_token_ref",
						"fingerprint")
				.withoutField("trace", "event", "bootstrap", "issued_token_ref", "jti").sign(keyPair.getPrivate());

		assertTrue(harness.ingest(json, ctx()).isAccepted());
	}

	private static final String BOOT = "trace.event.bootstrap";

	static Stream<Arguments> executionStartedRejections() {
		JsonNode fact = obj("action", "read", "resource_type", "report", "outcome", "ALLOW");
		return Stream.of(
				c("withoutHumanSponsor", b -> b.withoutField("trace", "subject", "human_sponsor"),
						"missing:trace.subject.human_sponsor"),
				c("humanSponsorString", b -> b.withField("7f3c9a", "trace", "subject", "human_sponsor"),
						"type:trace.subject.human_sponsor"),
				c("humanSponsorWithoutSub", b -> b.withoutField("trace", "subject", "human_sponsor", "sub"),
						"missing:trace.subject.human_sponsor.sub"),
				c("humanSponsorWithoutIssuer", b -> b.withoutField("trace", "subject", "human_sponsor", "issuer"),
						"missing:trace.subject.human_sponsor.issuer"),
				c("withoutWorkloadId", b -> b.withoutField("trace", "subject", "workload_id"),
						"missing:trace.subject.workload_id"),
				c("withoutSessionPair", b -> b.withoutSessionPair(), "missing:trace.session_id"),
				c("withoutBootstrap", b -> b.withoutField("trace", "event", "bootstrap"), "missing:" + BOOT),
				c("bootstrapNotObject", b -> b.withField("x", "trace", "event", "bootstrap"), "type:" + BOOT),
				c("withoutSourceFingerprint", b -> b.withoutField("trace", "event", "bootstrap", "source_token_fingerprint"),
						"missing:" + BOOT + ".source_token_fingerprint"),
				c("badSourceFingerprint",
						b -> b.withField("sha256:ABC", "trace", "event", "bootstrap", "source_token_fingerprint"),
						"invalid:" + BOOT + ".source_token_fingerprint"),
				c("withoutSourceTokenRef", b -> b.withoutField("trace", "event", "bootstrap", "source_token_ref"),
						"missing:" + BOOT + ".source_token_ref"),
				c("withoutIssuedTokenRef", b -> b.withoutField("trace", "event", "bootstrap", "issued_token_ref"),
						"missing:" + BOOT + ".issued_token_ref"),
				c("sourceTokenRefNotObject", b -> b.withField("x", "trace", "event", "bootstrap", "source_token_ref"),
						"type:" + BOOT + ".source_token_ref"),
				c("sourceTokenRefWithoutIdentity",
						b -> b.withoutField("trace", "event", "bootstrap", "source_token_ref", "jti"),
						"token_ref_identity"),
				c("rawJwsInSourceTokenRef",
						b -> b.withField(RAW_JWS, "trace", "event", "bootstrap", "source_token_ref", "jti"),
						"raw_token_material"),
				c("rawJwsInIssuedTokenRef",
						b -> b.withField(RAW_JWS, "trace", "event", "bootstrap", "issued_token_ref", "jti"),
						"raw_token_material"),
				c("rawJwsInUpstreamTokenRef",
						b -> b.withField(RAW_JWS, "trace", "event", "bootstrap", "upstream_token_ref", "jti"),
						"raw_token_material"),
				c("withoutConstraints",
						b -> b.withoutField("trace", "event", "bootstrap", "initial_capability_constraints"),
						"missing:" + BOOT + ".initial_capability_constraints"),
				c("constraintsNotObject",
						b -> b.withField(NODES.arrayNode(), "trace", "event", "bootstrap",
								"initial_capability_constraints"),
						"type:" + BOOT + ".initial_capability_constraints"),
				c("withoutExchangeContext", b -> b.withoutField("trace", "event", "bootstrap", "exchange_context"),
						"missing:" + BOOT + ".exchange_context"),
				c("exchangeContextWithoutGrantType",
						b -> b.withoutField("trace", "event", "bootstrap", "exchange_context", "grant_type"),
						"missing:" + BOOT + ".exchange_context.grant_type"),
				c("exchangeContextWithoutRequestedTokenType",
						b -> b.withoutField("trace", "event", "bootstrap", "exchange_context", "requested_token_type"),
						"missing:" + BOOT + ".exchange_context.requested_token_type"),
				c("exchangeContextWithoutServiceId",
						b -> b.withoutField("trace", "event", "bootstrap", "exchange_context", "exchange_service_id"),
						"missing:" + BOOT + ".exchange_context.exchange_service_id"),
				c("exchangeContextEmptyServiceId",
						b -> b.withField("", "trace", "event", "bootstrap", "exchange_context", "exchange_service_id"),
						"empty:" + BOOT + ".exchange_context.exchange_service_id"),
				c("decision", b -> b.withField(fact, "trace", "event", "decision"), "forbidden:trace.event.decision"),
				c("decisions", b -> b.withField(NODES.arrayNode().add(fact), "trace", "event", "decisions"),
						"forbidden:trace.event.decisions"),
				c("invocation", b -> b.withField(fact, "trace", "event", "invocation"),
						"forbidden:trace.event.invocation"),
				c("invocations", b -> b.withField(NODES.arrayNode().add(fact), "trace", "event", "invocations"),
						"forbidden:trace.event.invocations"),
				c("policy", b -> b.withField(obj("policy_store_id", "ps-1"), "trace", "policy"),
						"forbidden:trace.policy"));
	}

	@ParameterizedTest(name = "lockT5_executionStarted_{0}_rejected")
	@MethodSource("executionStartedRejections")
	void lockT5_executionStartedRejected(String name, UnaryOperator<TraceRecordBuilder> mutation, String reason) {
		KeyPair keyPair = registerProducer();
		String json = mutation.apply(executionStarted()).sign(keyPair.getPrivate());

		assertRejectedInvalidAssertion(json, reason);
	}

	@Test
	void lock7_bootstrapTokenRefsNotAddedToTokenRefs() {
		KeyPair keyPair = registerProducer();
		String recordId = TraceRecordBuilder.freshRecordId();
		String json = executionStarted().recordId(recordId).sign(keyPair.getPrivate());

		assertTrue(harness.ingest(json, ctx()).isAccepted());
		assertEquals(json, harness.getRecord(DOMAIN, recordId, PRODUCER).getAssertionRaw());
		assertTrue(harness.getRecord(DOMAIN, recordId, PRODUCER).getTokenRefs().isEmpty());
	}

	// -- LOCK-8 / LOCK-T6: authenticated_by -------------------------------------------------------------

	private static final String PARENT_ID = "11111111-2222-4333-8444-555555555555";

	@Test
	void lockT6_authenticatedByOnCapabilityInvoked_rejected() {
		KeyPair keyPair = registerProducer();
		String json = mvpBuilder("CAPABILITY_INVOKED").genesis().withAuthenticatedBy(PARENT_ID)
				.sign(keyPair.getPrivate());

		assertRejectedInvalidAssertion(json, "invalid:parent_record_ids[1].relationship_type");
	}

	@ParameterizedTest
	@ValueSource(strings = { "AUTHORIZATION_DECISION", "RUNTIME_EFFECT" })
	void lockT6_authenticatedByOnOtherMvpKinds_rejected(String kind) {
		KeyPair keyPair = registerProducer();
		String json = mvpBuilder(kind).genesis().withAuthenticatedBy(PARENT_ID).sign(keyPair.getPrivate());

		assertRejectedInvalidAssertion(json, "invalid:parent_record_ids[1].relationship_type");
	}

	@Test
	void lockT6_authenticatedByOnAuthenticationEvent_rejected() {
		KeyPair keyPair = registerProducer();
		String json = authentication().withAuthenticatedBy(PARENT_ID).sign(keyPair.getPrivate());

		assertRejectedInvalidAssertion(json, "invalid:parent_record_ids[0].relationship_type");
	}

	@Test
	void lockT6_authenticatedByTwiceOnExecutionStarted_rejected() {
		KeyPair keyPair = registerProducer();
		String json = executionStarted().withAuthenticatedBy(PARENT_ID)
				.withAuthenticatedBy("66666666-7777-4888-8999-000000000000").sign(keyPair.getPrivate());

		assertRejectedInvalidAssertion(json, "duplicate:parent_record_ids[1].relationship_type");
	}

	@Test
	void lockT6_authenticatedByOnceOnExecutionStarted_parentNeverSubmitted_accepted() {
		KeyPair keyPair = registerProducer();
		String recordId = TraceRecordBuilder.freshRecordId();
		String json = executionStarted().recordId(recordId).withAuthenticatedBy(PARENT_ID).sign(keyPair.getPrivate());

		assertTrue(harness.ingest(json, ctx()).isAccepted());
	}

	@Test
	void lockT6_otherRelationshipTypesNextToAuthenticatedBy_accepted() {
		KeyPair keyPair = registerProducer();
		String json = executionStarted().withParent(PRODUCER, "99999999-aaaa-4bbb-8ccc-dddddddddddd", "issued_token")
				.withAuthenticatedBy(PARENT_ID).sign(keyPair.getPrivate());

		assertTrue(harness.ingest(json, ctx()).isAccepted());
	}

	@Test
	void lock8_executionStartedWithoutAuthenticatedBy_accepted() {
		KeyPair keyPair = registerProducer();
		String json = executionStarted().sign(keyPair.getPrivate());

		assertTrue(harness.ingest(json, ctx()).isAccepted());
	}

	// -- LOCK-4 / LOCK-10: MVP kinds unchanged --------------------------------------------------------

	@ParameterizedTest
	@ValueSource(strings = { "AUTHORIZATION_DECISION", "CAPABILITY_INVOKED", "RUNTIME_EFFECT" })
	void lock4_mvpKindWithoutExecutionPair_stillRejected(String kind) {
		KeyPair keyPair = registerProducer();
		String json = mvpBuilder(kind).withoutExecutionPair().genesis().sign(keyPair.getPrivate());

		assertRejectedInvalidAssertion(json, "missing:trace.trace_execution_id");
	}

	@ParameterizedTest
	@ValueSource(strings = { "AUTHORIZATION_DECISION", "CAPABILITY_INVOKED", "RUNTIME_EFFECT" })
	void lock4_mvpKindWithoutSessionPair_stillAccepted(String kind) {
		KeyPair keyPair = registerProducer();
		String recordId = TraceRecordBuilder.freshRecordId();
		String json = mvpBuilder(kind).recordId(recordId).genesis().sign(keyPair.getPrivate());

		assertTrue(harness.ingest(json, ctx()).isAccepted());
		assertEquals(kind, harness.getRecord(DOMAIN, recordId, PRODUCER).getEventKind());
	}

	@ParameterizedTest
	@ValueSource(strings = { "AUTHORIZATION_DECISION", "CAPABILITY_INVOKED", "RUNTIME_EFFECT" })
	void lock5_mvpKindSessionIdLongerThan255_rejected(String kind) {
		KeyPair keyPair = registerProducer();
		String json = mvpBuilder(kind).sessionId("s".repeat(256)).sessionIssuer(SESSION_ISSUER).genesis()
				.sign(keyPair.getPrivate());

		assertRejectedInvalidAssertion(json, "length:trace.session_id");
	}

	@ParameterizedTest
	@ValueSource(strings = { "AUTHORIZATION_DECISION", "CAPABILITY_INVOKED", "RUNTIME_EFFECT" })
	void lock5_mvpKindSessionIdOfExactly255_accepted(String kind) {
		KeyPair keyPair = registerProducer();
		String recordId = TraceRecordBuilder.freshRecordId();
		String json = mvpBuilder(kind).recordId(recordId).sessionId("s".repeat(255)).sessionIssuer(SESSION_ISSUER)
				.genesis().sign(keyPair.getPrivate());

		assertTrue(harness.ingest(json, ctx()).isAccepted());
		assertEquals(kind, harness.getRecord(DOMAIN, recordId, PRODUCER).getEventKind());
	}

	private static TraceRecordBuilder mvpBuilder(String kind) {
		TraceRecordBuilder builder;
		switch (kind) {
		case "AUTHORIZATION_DECISION":
			builder = TraceRecordBuilder.authorizationDecision();
			break;
		case "CAPABILITY_INVOKED":
			builder = TraceRecordBuilder.capabilityInvoked();
			break;
		default:
			builder = TraceRecordBuilder.runtimeEffect();
			break;
		}
		return builder.producer(PRODUCER).kid(KID).producerInstanceId(INSTANCE).producerChainId(CHAIN);
	}

	// -- LOCK-1 / LOCK-T8 -------------------------------------------------------------------------------

	@Test
	void lock1_producerKeyAuthorizedForNewKinds_accepted() {
		KeyPair keyPair = harness.registerKey(DOMAIN, PRODUCER, KID,
				List.of(TraceConstants.EVENT_KIND_AUTHENTICATION_EVENT, TraceConstants.EVENT_KIND_EXECUTION_STARTED));
		harness.registerChain(DOMAIN, PRODUCER, INSTANCE, CHAIN);
		harness.registerChain(DOMAIN, PRODUCER, INSTANCE, "chain-03JABC9Z0L");

		assertTrue(harness.ingest(authentication().sign(keyPair.getPrivate()), ctx()).isAccepted());
		assertTrue(harness.ingest(executionStarted().producerChainId("chain-03JABC9Z0L").sign(keyPair.getPrivate()),
				ctx()).isAccepted());
	}

	/**
	 * LOCK-T8: a record of a new kind signed by a key whose {@code authorized_event_kinds} lacks that
	 * kind is rejected exactly like the MVP case: {@code unknown_producer_key} with reason
	 * {@code event_kind_not_authorized}, and nothing is stored.
	 */
	@Test
	void lockT8_authenticationEventOutsideKeyScope_rejectedAsUnknownKey() {
		KeyPair keyPair = harness.registerKey(DOMAIN, PRODUCER, KID, List.of("AUTHORIZATION_DECISION"));
		harness.registerChain(DOMAIN, PRODUCER, INSTANCE, CHAIN);
		String recordId = TraceRecordBuilder.freshRecordId();
		String json = authentication().recordId(recordId).sign(keyPair.getPrivate());

		TraceValidationException ex = ingestRejected(json);

		assertEquals(TraceErrorResponseType.UNKNOWN_PRODUCER_KEY, ex.getErrorId());
		assertEquals("event_kind_not_authorized", ex.getReason());
		assertThrows(TraceValidationException.class, () -> harness.getRecord(DOMAIN, recordId, PRODUCER));
		assertEquals(0, harness.store().snapshot().size());
	}

	@Test
	void lockT8_executionStartedOutsideKeyScope_rejectedAsUnknownKey() {
		KeyPair keyPair = harness.registerKey(DOMAIN, PRODUCER, KID,
				List.of("AUTHORIZATION_DECISION", TraceConstants.EVENT_KIND_AUTHENTICATION_EVENT));
		harness.registerChain(DOMAIN, PRODUCER, INSTANCE, CHAIN);
		String recordId = TraceRecordBuilder.freshRecordId();
		String json = executionStarted().recordId(recordId).sign(keyPair.getPrivate());

		TraceValidationException ex = ingestRejected(json);

		assertEquals(TraceErrorResponseType.UNKNOWN_PRODUCER_KEY, ex.getErrorId());
		assertEquals("event_kind_not_authorized", ex.getReason());
		assertThrows(TraceValidationException.class, () -> harness.getRecord(DOMAIN, recordId, PRODUCER));
		assertEquals(0, harness.store().snapshot().size());
	}

	@Test
	void lockT8_mvpKeyOnlyScope_rejectsBothNewKindsWithMvpError() {
		KeyPair keyPair = harness.registerKey(DOMAIN, PRODUCER, KID,
				List.of("AUTHORIZATION_DECISION", "CAPABILITY_INVOKED", "RUNTIME_EFFECT"));
		harness.registerChain(DOMAIN, PRODUCER, INSTANCE, CHAIN);

		TraceValidationException auth = ingestRejected(authentication().sign(keyPair.getPrivate()));
		TraceValidationException started = ingestRejected(executionStarted().sign(keyPair.getPrivate()));

		assertEquals(TraceErrorResponseType.UNKNOWN_PRODUCER_KEY, auth.getErrorId());
		assertEquals(TraceErrorResponseType.UNKNOWN_PRODUCER_KEY, started.getErrorId());
		assertEquals("event_kind_not_authorized", auth.getReason());
		assertEquals("event_kind_not_authorized", started.getReason());
	}

}
