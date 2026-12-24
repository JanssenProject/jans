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
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;

import io.jans.lock.model.error.TraceErrorResponseType;
import io.jans.lock.service.trace.error.TraceValidationException;
import io.jans.lock.service.trace.identity.TraceRequestContext;
import io.jans.lock.service.trace.ingest.AcceptanceResult;
import io.jans.lock.service.trace.investigate.LinkReason;
import io.jans.lock.service.trace.investigate.LinkStatus;
import io.jans.lock.service.trace.investigate.RecordRef;
import io.jans.lock.service.trace.investigate.TraceLink;
import io.jans.lock.service.trace.investigate.TraceLinkResolver;
import io.jans.lock.service.trace.model.ExecutionIdentity;
import io.jans.lock.service.trace.model.StoredTraceRecord;
import io.jans.lock.service.trace.store.TraceKeys;
import io.jans.lock.service.trace.testkit.TraceRecordBuilder;
import io.jans.lock.service.trace.testkit.TraceTestCrypto;
import io.jans.lock.service.trace.testkit.TraceTestHarness;

/**
 * {@code FIDO_CEREMONY} suite: the kind is session-scoped like {@code AUTHENTICATION_EVENT}. The session
 * pair is required, the execution pair is optional but only as a whole, and a record without it belongs to
 * no execution and is not an unattributed record. Records take the form jans-fido2 signs: no subject, no
 * execution pair and {@code producer_instance_id} equal to the producer id. Runs against the real service
 * stack wired by {@link TraceTestHarness} over {@code InMemoryTraceStore}; subclasses rerun it over the
 * batch ingest paths and the {@code NATIVE} provider.
 *
 * @author Yuriy Movchan
 */
public class TraceFidoCeremonyTest {

	private static final String DOMAIN = "domain-1";

	private static final String PRODUCER = "jans-fido2-node-1";

	private static final String KID = "jans-fido2-trace-2026-01";

	private static final String CHAIN = "chain-fido-01";

	private static final String SESSION_ID = "sess-1";

	private static final String SESSION_ISSUER = "https://issuer.example.com";

	private static final String EXECUTION_AUTHORITY = "spiffe://example.org/agent/planner";

	private static final String TRACE_EXECUTION_ID = "exec-01JABCXYZQK8P5N9F2C7R3T4V6";

	private static final long SIGNED_AT = 1_700_000_000L;

	private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

	private final TraceKeys traceKeys = TraceTestCrypto.traceKeys();

	private TraceTestHarness harness;

	/** Override to run the same suite over another ingest path or crypto provider. */
	protected TraceTestHarness newHarness() {
		return new TraceTestHarness();
	}

	@BeforeEach
	void setUp() {
		harness = newHarness();
	}

	// -- fixtures -----------------------------------------------------------------------------------

	/** Registers the jans-fido2 producer the way its operator does: a key for this kind only, one chain. */
	private KeyPair registerProducer() {
		KeyPair keyPair = harness.registerKey(DOMAIN, PRODUCER, KID, List.of(TraceConstants.EVENT_KIND_FIDO_CEREMONY));
		harness.registerChain(DOMAIN, PRODUCER, PRODUCER, CHAIN);
		return keyPair;
	}

	private TraceRequestContext ctx() {
		return harness.ctx(DOMAIN);
	}

	private static TraceRecordBuilder fido() {
		return TraceRecordBuilder.fidoCeremony().genesis().signedAt(SIGNED_AT);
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

	private List<String> recordIdsBySessionKey() {
		return harness.traceStore()
				.findRecordsByIndexKey(DOMAIN, traceKeys.sessionKey(DOMAIN, SESSION_ISSUER, SESSION_ID), SIGNED_AT,
						SIGNED_AT + 1, null, 100)
				.stream().map(r -> r.getIdentity().getRecordId()).collect(Collectors.toList());
	}

	// -- accepted without the execution pair --------------------------------------------------------

	@Test
	void withoutExecutionPair_acceptedStoredRetrievableNotInExecutionLookup() {
		KeyPair keyPair = registerProducer();
		String recordId = TraceRecordBuilder.freshRecordId();
		String json = fido().recordId(recordId).sign(keyPair.getPrivate());

		AcceptanceResult result = harness.ingest(json, ctx());

		assertTrue(result.isAccepted());
		assertFalse(result.isIdempotentReplay());
		assertFalse(result.isReservedMemberFlag());
		assertEquals(1L, result.getReceiptSequence());

		StoredTraceRecord stored = harness.getRecord(DOMAIN, recordId, PRODUCER);
		assertEquals(json, stored.getAssertionRaw());
		assertEquals(TraceConstants.EVENT_KIND_FIDO_CEREMONY, stored.getEventKind());
		assertNull(stored.getExecution());
		assertTrue(stored.getTokenRefs().isEmpty());
		assertNull(stored.getPolicy());
		assertEquals(recordId, harness.getRecord(DOMAIN, recordId, null).getIdentity().getRecordId());

		assertThrows(TraceValidationException.class,
				() -> harness.getExecution(DOMAIN, TRACE_EXECUTION_ID, null, 0, 100));
		assertThrows(TraceValidationException.class, () -> harness.getExecution(DOMAIN, recordId, null, 0, 100));
		assertThrows(TraceValidationException.class, () -> harness.getExecution(DOMAIN, SESSION_ID, null, 0, 100));
		assertTrue(harness.store().findExecutionAuthorities(DOMAIN, TRACE_EXECUTION_ID).isEmpty());
		assertTrue(harness.verifyDomain(DOMAIN).isOk());
	}

	@Test
	void sessionIdOf255Characters_accepted() {
		KeyPair keyPair = registerProducer();
		String recordId = TraceRecordBuilder.freshRecordId();
		String json = fido().recordId(recordId).sessionId("s".repeat(255)).sign(keyPair.getPrivate());

		assertTrue(harness.ingest(json, ctx()).isAccepted());
		assertEquals(recordId, harness.getRecord(DOMAIN, recordId, PRODUCER).getIdentity().getRecordId());
	}

	@Test
	void withoutExecutionPair_replayIsIdempotent() {
		KeyPair keyPair = registerProducer();
		String json = fido().sign(keyPair.getPrivate());

		AcceptanceResult first = harness.ingest(json, ctx());
		AcceptanceResult replay = harness.ingest(json, ctx());

		assertTrue(replay.isIdempotentReplay());
		assertEquals(first.getReceiptSequence(), replay.getReceiptSequence());
		assertEquals(1, harness.store().snapshot().size());
	}

	/** Contract: the record jans-fido2 signs with every optional member it may write is accepted unchanged. */
	@Test
	void jansFido2FormWithEveryOptionalMember_accepted() {
		KeyPair keyPair = registerProducer();
		String recordId = TraceRecordBuilder.freshRecordId();
		String json = TraceRecordBuilder.fidoCeremonyFull().genesis().signedAt(SIGNED_AT).recordId(recordId)
				.sign(keyPair.getPrivate());

		AcceptanceResult result = harness.ingest(json, ctx());

		assertTrue(result.isAccepted());
		assertFalse(result.isReservedMemberFlag());
		StoredTraceRecord stored = harness.getRecord(DOMAIN, recordId, PRODUCER);
		assertEquals(json, stored.getAssertionRaw());
		assertNull(stored.getExecution());
		assertTrue(stored.getTokenRefs().isEmpty());
	}

	@Test
	void withExecutionPair_acceptedAndFoundByExecution() {
		KeyPair keyPair = registerProducer();
		String recordId = TraceRecordBuilder.freshRecordId();
		String json = fido().recordId(recordId).traceExecutionId(TRACE_EXECUTION_ID)
				.executionAuthority(EXECUTION_AUTHORITY).sign(keyPair.getPrivate());

		assertTrue(harness.ingest(json, ctx()).isAccepted());

		StoredTraceRecord stored = harness.getRecord(DOMAIN, recordId, PRODUCER);
		assertEquals(new ExecutionIdentity(DOMAIN, EXECUTION_AUTHORITY, TRACE_EXECUTION_ID), stored.getExecution());
		var execution = harness.getExecution(DOMAIN, TRACE_EXECUTION_ID, null, 0, 100);
		assertEquals(1, execution.getRecords().size());
		assertEquals(recordId, execution.getRecords().get(0).getIdentity().getRecordId());
	}

	// -- session index ------------------------------------------------------------------------------

	@Test
	void sessionKeyWritten_andRecordFoundByIt() {
		KeyPair keyPair = registerProducer();
		String recordId = TraceRecordBuilder.freshRecordId();
		assertTrue(harness.ingest(fido().recordId(recordId).sign(keyPair.getPrivate()), ctx()).isAccepted());

		StoredTraceRecord stored = harness.getRecord(DOMAIN, recordId, PRODUCER);

		assertEquals(List.of(traceKeys.sessionKey(DOMAIN, SESSION_ISSUER, SESSION_ID)), stored.getIndexKeys());
		assertEquals(List.of(recordId), recordIdsBySessionKey());
	}

	// -- producer chain -----------------------------------------------------------------------------

	@Test
	void twoRecordsOfOneChain_linkedWithoutFlags() {
		KeyPair keyPair = registerProducer();
		String firstId = TraceRecordBuilder.freshRecordId();
		String secondId = TraceRecordBuilder.freshRecordId();

		AcceptanceResult first = harness.ingest(fido().recordId(firstId).sign(keyPair.getPrivate()), ctx());
		AcceptanceResult second = harness.ingest(TraceRecordBuilder.fidoCeremonyFull().signedAt(SIGNED_AT)
				.recordId(secondId).sequenceNumber(2).prevRecordHash(first.getContentDigest())
				.sign(keyPair.getPrivate()), ctx());

		for (AcceptanceResult result : List.of(first, second)) {
			assertTrue(result.isAccepted());
			assertFalse(result.isCoverageGapFlag());
			assertFalse(result.isChainLinkFailureFlag());
			assertFalse(result.isEquivocationFlag());
		}
		assertEquals(first.getReceiptSequence() + 1, second.getReceiptSequence());
		StoredTraceRecord storedSecond = harness.getRecord(DOMAIN, secondId, PRODUCER);
		assertEquals(2L, storedSecond.getChainPosition().getSequenceNumber());
		assertEquals(harness.getRecord(DOMAIN, firstId, PRODUCER).getReceipt().getReceiptHash(),
				storedSecond.getReceipt().getPrevReceiptHash());
		assertTrue(harness.verifyDomain(DOMAIN).isOk());
		assertEquals(2, recordIdsBySessionKey().size());
	}

	// -- key scope ----------------------------------------------------------------------------------

	@Test
	void keyAuthorizedForEveryKind_acceptsFidoCeremony() {
		KeyPair keyPair = harness.registerKey(DOMAIN, PRODUCER, KID);
		harness.registerChain(DOMAIN, PRODUCER, PRODUCER, CHAIN);

		assertTrue(harness.ingest(fido().sign(keyPair.getPrivate()), ctx()).isAccepted());
	}

	@Test
	void keyWithoutFidoCeremonyInScope_rejectedAsUnknownKey() {
		KeyPair keyPair = harness.registerKey(DOMAIN, PRODUCER, KID,
				List.of(TraceConstants.EVENT_KIND_AUTHENTICATION_EVENT, TraceConstants.EVENT_KIND_EXECUTION_STARTED));
		harness.registerChain(DOMAIN, PRODUCER, PRODUCER, CHAIN);
		String recordId = TraceRecordBuilder.freshRecordId();

		TraceValidationException ex = ingestRejected(fido().recordId(recordId).sign(keyPair.getPrivate()));

		assertEquals(TraceErrorResponseType.UNKNOWN_PRODUCER_KEY, ex.getErrorId());
		assertEquals("event_kind_not_authorized", ex.getReason());
		assertThrows(TraceValidationException.class, () -> harness.getRecord(DOMAIN, recordId, PRODUCER));
		assertEquals(0, harness.store().snapshot().size());
	}

	@Test
	void fidoOnlyKey_rejectsAuthenticationEvent() {
		KeyPair keyPair = registerProducer();
		String json = TraceRecordBuilder.authenticationEvent().genesis().producer(PRODUCER).kid(KID)
				.producerInstanceId(PRODUCER).producerChainId(CHAIN).sign(keyPair.getPrivate());

		TraceValidationException ex = ingestRejected(json);

		assertEquals(TraceErrorResponseType.UNKNOWN_PRODUCER_KEY, ex.getErrorId());
		assertEquals("event_kind_not_authorized", ex.getReason());
	}

	// -- authenticated_by ---------------------------------------------------------------------------

	/** A bootstrap that names a FIDO ceremony as its {@code authenticated_by} parent gets {@code wrong_parent_kind}. */
	@Test
	void fidoCeremonyAsAuthenticatedByParent_wrongParentKind() {
		KeyPair fidoKey = registerProducer();
		String fidoId = TraceRecordBuilder.freshRecordId();
		assertTrue(harness.ingest(fido().recordId(fidoId).sign(fidoKey.getPrivate()), ctx()).isAccepted());

		String authProducer = "jans-auth-server";
		KeyPair authKey = harness.registerKey(DOMAIN, authProducer, "auth-key",
				List.of(TraceConstants.EVENT_KIND_EXECUTION_STARTED));
		harness.registerChain(DOMAIN, authProducer, "auth-001", "chain-auth-01");
		String bootstrapId = TraceRecordBuilder.freshRecordId();
		String bootstrap = TraceRecordBuilder.executionStarted().genesis().recordId(bootstrapId).kid("auth-key")
				.producerChainId("chain-auth-01").sessionId(SESSION_ID).sessionIssuer(SESSION_ISSUER)
				.withParent(PRODUCER, fidoId, TraceConstants.RELATIONSHIP_AUTHENTICATED_BY).sign(authKey.getPrivate());
		assertTrue(harness.ingest(bootstrap, ctx()).isAccepted());

		TraceLink link = new TraceLinkResolver(harness.traceStore(), traceKeys)
				.resolveAuthenticationLink(harness.getRecord(DOMAIN, bootstrapId, authProducer));

		assertEquals(LinkStatus.CONFLICT, link.getStatus());
		assertEquals(LinkReason.WRONG_PARENT_KIND, link.getReason());
		assertEquals(new RecordRef(PRODUCER, fidoId), link.getTargetRef());
	}

	@Test
	void authenticatedByOnFidoCeremony_rejected() {
		KeyPair keyPair = registerProducer();
		String json = fido().withParent(PRODUCER, "11111111-2222-4333-8444-555555555555",
				TraceConstants.RELATIONSHIP_AUTHENTICATED_BY).sign(keyPair.getPrivate());

		assertRejectedInvalidAssertion(json, "invalid:parent_record_ids[0].relationship_type");
	}

	// -- rejections ---------------------------------------------------------------------------------

	private static Arguments c(String name, UnaryOperator<TraceRecordBuilder> mutation, String reason) {
		return Arguments.of(name, mutation, reason);
	}

	static Stream<Arguments> rejections() {
		JsonNode fact = NODES.objectNode().put("action", "read").put("resource_type", "report").put("outcome", "ALLOW");
		JsonNode tokens = NODES.arrayNode().add(NODES.objectNode().put("issuer", "https://idp.example.org")
				.put("token_type", "access_token").put("jti", "jti-1"));
		return Stream.of(
				c("withoutSessionId", b -> b.withoutField("trace", "session_id"), "missing:trace.session_id"),
				c("withoutSessionIssuer", b -> b.withoutField("trace", "session_issuer"),
						"missing:trace.session_issuer"),
				c("withoutSessionPair", b -> b.withoutSessionPair(), "missing:trace.session_id"),
				c("sessionIdLongerThan255", b -> b.sessionId("s".repeat(256)), "length:trace.session_id"),
				c("sessionIssuerNotHttps", b -> b.sessionIssuer("http://issuer.example.com"),
						"invalid:trace.session_issuer"),
				c("onlyExecutionId", b -> b.traceExecutionId(TRACE_EXECUTION_ID), "missing:trace.execution_authority"),
				c("onlyExecutionAuthority", b -> b.executionAuthority(EXECUTION_AUTHORITY),
						"missing:trace.trace_execution_id"),
				c("withoutCeremonyType", b -> b.withoutField("trace", "event", "ceremony_type"),
						"missing:trace.event.ceremony_type"),
				c("withoutCeremonyOutcome", b -> b.withoutField("trace", "event", "ceremony_outcome"),
						"missing:trace.event.ceremony_outcome"),
				c("lowerCaseCeremonyType", b -> b.withField("registration", "trace", "event", "ceremony_type"),
						"invalid:trace.event.ceremony_type"),
				c("unknownCeremonyOutcome", b -> b.withField("TIMEOUT", "trace", "event", "ceremony_outcome"),
						"invalid:trace.event.ceremony_outcome"),
				c("decision", b -> b.withField(fact, "trace", "event", "decision"), "forbidden:trace.event.decision"),
				c("decisions", b -> b.withField(NODES.arrayNode().add(fact), "trace", "event", "decisions"),
						"forbidden:trace.event.decisions"),
				c("invocation", b -> b.withField(fact, "trace", "event", "invocation"),
						"forbidden:trace.event.invocation"),
				c("invocations", b -> b.withField(NODES.arrayNode().add(fact), "trace", "event", "invocations"),
						"forbidden:trace.event.invocations"),
				c("tokens", b -> b.withField(tokens, "trace", "event", "tokens"), "forbidden:trace.event.tokens"),
				c("policy", b -> b.withField(NODES.objectNode().put("policy_store_id", "ps-1"), "trace", "policy"),
						"forbidden:trace.policy"));
	}

	@ParameterizedTest(name = "fidoCeremony_{0}_rejected")
	@MethodSource("rejections")
	void fidoCeremonyRejected(String name, UnaryOperator<TraceRecordBuilder> mutation, String reason) {
		KeyPair keyPair = registerProducer();
		String json = mutation.apply(fido()).sign(keyPair.getPrivate());

		assertRejectedInvalidAssertion(json, reason);
	}

}
