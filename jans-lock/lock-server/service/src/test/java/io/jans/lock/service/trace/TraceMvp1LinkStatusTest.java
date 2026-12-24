/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.trace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.security.KeyPair;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.jans.lock.service.trace.investigate.ExecutionItem;
import io.jans.lock.service.trace.investigate.ExecutionLinks;
import io.jans.lock.service.trace.investigate.InvocationItem;
import io.jans.lock.service.trace.investigate.LinkKind;
import io.jans.lock.service.trace.investigate.LinkReason;
import io.jans.lock.service.trace.investigate.LinkStatus;
import io.jans.lock.service.trace.investigate.RecordRef;
import io.jans.lock.service.trace.investigate.TraceFinding;
import io.jans.lock.service.trace.investigate.TraceInvestigationService;
import io.jans.lock.service.trace.investigate.TraceLink;
import io.jans.lock.service.trace.investigate.TraceLinkResolver;
import io.jans.lock.service.trace.investigate.TraceRecordView;
import io.jans.lock.service.trace.model.RecordIdentity;
import io.jans.lock.service.trace.model.StoredTraceRecord;
import io.jans.lock.service.trace.store.TraceKeys;
import io.jans.lock.service.trace.store.TraceStore;
import io.jans.lock.service.trace.testkit.TraceRecordBuilder;
import io.jans.lock.service.trace.testkit.TraceTestCrypto;
import io.jans.lock.service.trace.testkit.TraceTestHarness;

/**
 * MVP+1 Lock link-status suite (LOCK-11 to LOCK-17, LOCK-21, LOCK-22; tests LOCK-T9 to T13): the
 * query-time links of the evidence chain and the item views of the two investigation queries, over
 * records of three producers signed and ingested through {@link TraceTestHarness}. The chain uses the
 * placeholder values of the contract (§3). Subclasses rerun the suite over the batch ingest paths.
 *
 * @author Yuriy Movchan
 */
public class TraceMvp1LinkStatusTest {

	private static final String DOMAIN = "domain-1";

	private static final String OTHER_DOMAIN = "domain-2";

	private static final String AUTH_PRODUCER = "jans-auth";

	private static final String PDP_PRODUCER = "cedarling-gw-1";

	private static final String PEP_PRODUCER = "demo-gateway-1";

	private static final String IDP = "https://idp.example.org";

	private static final String PERSON_SUB = "7f3c9a";

	private static final String WORKLOAD = "spiffe://example.org/agent/agent-17";

	private static final String SESSION = "S";

	private static final String EXEC = "T";

	private static final String JTI = "J";

	private static final String RESOURCE_TYPE = "Report";

	private static final String RESOURCE_ID = "Report::\"q3-revenue\"";

	private static final String FINGERPRINT_A = "sha256:" + "a".repeat(64);

	private static final String FINGERPRINT_B = "sha256:" + "b".repeat(64);

	private static final long T0 = 1_700_000_000L;

	private final TraceKeys traceKeys = TraceTestCrypto.traceKeys();

	private TraceTestHarness harness;

	private TraceInvestigationService service;

	private TraceLinkResolver resolver;

	private Env env;

	private int chainCounter;

	/** Override to run the same suite over another ingest path. */
	protected TraceTestHarness newHarness() {
		return new TraceTestHarness();
	}

	@BeforeEach
	void setUp() {
		harness = newHarness();
		resolver = new TraceLinkResolver(harness.traceStore(), traceKeys);
		service = new TraceInvestigationService(harness.traceStore(), traceKeys, resolver);
		env = new Env(DOMAIN);
	}

	// -- fixtures -----------------------------------------------------------------------------------

	/** The three producers of one evidence domain, each with its own key. */
	private final class Env {

		private final String domain;

		private final KeyPair authKey;

		private final KeyPair pdpKey;

		private final KeyPair pepKey;

		Env(String domain) {
			this.domain = domain;
			authKey = harness.registerKey(domain, AUTH_PRODUCER, "auth-key", Arrays.asList(
					TraceConstants.EVENT_KIND_AUTHENTICATION_EVENT, TraceConstants.EVENT_KIND_EXECUTION_STARTED));
			pdpKey = harness.registerKey(domain, PDP_PRODUCER, "pdp-key",
					Collections.singletonList(TraceConstants.EVENT_KIND_AUTHORIZATION_DECISION));
			pepKey = harness.registerKey(domain, PEP_PRODUCER, "pep-key",
					Collections.singletonList(TraceConstants.EVENT_KIND_CAPABILITY_INVOKED));
		}

		TraceRecordBuilder authentication(String recordId, String session) {
			return onFreshChain(TraceRecordBuilder.authenticationEvent(), AUTH_PRODUCER, "auth-key", recordId)
					.sessionId(session).sessionIssuer(IDP);
		}

		TraceRecordBuilder bootstrap(String recordId, String exec, String session, TokenSpec issued) {
			return onFreshChain(TraceRecordBuilder.executionStarted(), AUTH_PRODUCER, "auth-key", recordId)
					.traceExecutionId(exec).executionAuthority(IDP).sessionId(session).sessionIssuer(IDP)
					.withField(WORKLOAD, "trace", "subject", "workload_id")
					.withField(obj("issuer", IDP, "sub", PERSON_SUB), "trace", "subject", "human_sponsor")
					.withField(issued.toNode(), "trace", "event", "bootstrap", "issued_token_ref");
		}

		TraceRecordBuilder decision(String recordId, String exec, TokenSpec... tokens) {
			return onFreshChain(TraceRecordBuilder.authorizationDecision(), PDP_PRODUCER, "pdp-key", recordId)
					.withoutField("parent_record_ids").traceExecutionId(exec).executionAuthority(IDP)
					.withField(WORKLOAD, "trace", "subject", "workload_id")
					.withField(tokensNode(tokens), "trace", "event", "tokens")
					.withField(obj("action", "PublishReport", "resource_type", RESOURCE_TYPE, "outcome", "ALLOW"),
							"trace", "event", "decision");
		}

		TraceRecordBuilder invocation(String recordId, String exec, TokenSpec... tokens) {
			return onFreshChain(TraceRecordBuilder.capabilityInvoked(), PEP_PRODUCER, "pep-key", recordId)
					.withoutField("parent_record_ids").traceExecutionId(exec).executionAuthority(IDP)
					.withField(WORKLOAD, "trace", "subject", "workload_id")
					.withField(tokensNode(tokens), "trace", "event", "tokens")
					.withField(obj("action", "PublishReport", "resource_type", RESOURCE_TYPE, "outcome", "SUCCESS"),
							"trace", "event", "invocation")
					.withField(obj("resource_type", RESOURCE_TYPE, "resource_id", RESOURCE_ID), "trace", "event",
							"target");
		}

		String ingest(TraceRecordBuilder builder) {
			String recordId = builder.tree().get("record_id").asText();
			KeyPair key = signingKey(builder.tree().get("producer").asText());
			assertTrue(harness.ingest(builder.sign(key.getPrivate()), harness.ctx(domain)).isAccepted());
			return recordId;
		}

		private KeyPair signingKey(String producer) {
			return AUTH_PRODUCER.equals(producer) ? authKey : PDP_PRODUCER.equals(producer) ? pdpKey : pepKey;
		}

		/** Ingests the consistent chain of the contract in order and returns the record ids. */
		Chain fullChain() {
			Chain chain = new Chain();
			ingest(authentication(chain.auth, SESSION));
			ingest(bootstrap(chain.started, EXEC, SESSION, TokenSpec.jti("access_token", JTI))
					.withParent(AUTH_PRODUCER, chain.auth, TraceConstants.RELATIONSHIP_AUTHENTICATED_BY));
			ingest(decision(chain.decision, EXEC, TokenSpec.jti("access_token", JTI)));
			ingest(invocation(chain.invoked, EXEC, TokenSpec.jti("access_token", JTI)).withParent(PDP_PRODUCER,
					chain.decision, TraceLinkResolver.RELATIONSHIP_AUTHORIZED));
			return chain;
		}

		TraceRecordBuilder onFreshChain(TraceRecordBuilder builder, String producer, String kid, String recordId) {
			String chain = "chain-" + (++chainCounter);
			harness.registerChain(domain, producer, "instance-1", chain);
			return builder.producer(producer).kid(kid).producerInstanceId("instance-1").producerChainId(chain)
					.genesis().signedAt(T0).recordId(recordId);
		}

	}

	private static final class Chain {

		final String auth = TraceRecordBuilder.freshRecordId();

		final String started = TraceRecordBuilder.freshRecordId();

		final String decision = TraceRecordBuilder.freshRecordId();

		final String invoked = TraceRecordBuilder.freshRecordId();

	}

	private static final class TokenSpec {

		private final ObjectNode node;

		private TokenSpec(ObjectNode node) {
			this.node = node;
		}

		static TokenSpec jti(String tokenType, String jti) {
			return new TokenSpec(obj("issuer", IDP, "token_type", tokenType, "jti", jti));
		}

		static TokenSpec fingerprint(String tokenType, String fingerprint) {
			return new TokenSpec(obj("issuer", IDP, "token_type", tokenType, "fingerprint", fingerprint));
		}

		ObjectNode toNode() {
			return node.deepCopy();
		}

	}

	private static ObjectNode obj(String... pairs) {
		ObjectNode node = JsonNodeFactory.instance.objectNode();
		for (int i = 0; i < pairs.length; i += 2) {
			node.put(pairs[i], pairs[i + 1]);
		}
		return node;
	}

	private static ArrayNode tokensNode(TokenSpec... tokens) {
		ArrayNode array = JsonNodeFactory.instance.arrayNode();
		for (TokenSpec token : tokens) {
			array.add(token.toNode());
		}
		return array;
	}

	private List<InvocationItem> invocations(String domain) {
		return firstPageOfInvocations(domain, RESOURCE_TYPE, RESOURCE_ID, 0L, T0 + 1_000_000L, 100);
	}

	private List<InvocationItem> firstPageOfInvocations(String domain, String resourceType, String resourceId,
			long fromSec, long toSecExclusive, int limit) {
		return service.findInvocationsByResource(domain, resourceType, resourceId, fromSec, toSecExclusive, null, limit)
				.getItems();
	}

	private List<ExecutionItem> firstPageOfExecutions(String domain, String issuer, String sub, long fromSec,
			long toSecExclusive, int limit) {
		return service.findExecutionsByInitiator(domain, issuer, sub, fromSec, toSecExclusive, null, limit).getItems();
	}

	private InvocationItem onlyInvocation() {
		List<InvocationItem> items = invocations(DOMAIN);
		assertEquals(1, items.size());
		return items.get(0);
	}

	private List<ExecutionItem> executions(String domain) {
		return firstPageOfExecutions(domain, IDP, PERSON_SUB, 0L, T0 + 1_000_000L, 100);
	}

	private static void assertLink(LinkStatus status, LinkReason reason, TraceLink link) {
		assertEquals(status, link.getStatus());
		assertEquals(reason, link.getReason());
	}

	private static void assertResolved(TraceLink link) {
		assertLink(LinkStatus.RESOLVED, null, link);
		assertNotNull(link.getTarget());
		assertNotNull(link.getTargetRef());
	}

	// -- wire values --------------------------------------------------------------------------------

	@Test
	void wireValuesMatchTheContractTable() {
		assertEquals(Arrays.asList("resolved", "pending", "conflict", "removed"),
				Arrays.asList(LinkStatus.values()).stream().map(LinkStatus::getWireValue)
						.collect(java.util.stream.Collectors.toList()));
		assertEquals(Arrays.asList("record_not_received", "no_reference", "execution_mismatch", "token_mismatch",
				"session_mismatch", "wrong_parent_kind", "multiple_candidates", "retention"),
				Arrays.asList(LinkReason.values()).stream().map(LinkReason::getWireValue)
						.collect(java.util.stream.Collectors.toList()));
		assertEquals(Arrays.asList("decision", "bootstrap", "authentication"),
				Arrays.asList(LinkKind.values()).stream().map(LinkKind::getWireValue)
						.collect(java.util.stream.Collectors.toList()));
	}

	// -- LOCK-T9 ------------------------------------------------------------------------------------

	/** LOCK-T9: the full chain in order, all links resolved, initiator and workload correct. */
	@Test
	void lockT9_fullChainInOrder_allLinksResolved() {
		Chain chain = env.fullChain();

		InvocationItem item = onlyInvocation();

		assertEquals(new RecordRef(PEP_PRODUCER, chain.invoked), item.getInvocationRef());
		assertEquals(T0, item.getInvokedAt());
		assertEquals("PublishReport", item.getAction());
		assertEquals("SUCCESS", item.getOutcome());
		assertEquals(WORKLOAD, item.getWorkloadId());
		assertEquals(IDP, item.getExecutionAuthority());
		assertEquals(EXEC, item.getTraceExecutionId());
		assertEquals(IDP, item.getInitiator().getIssuer());
		assertEquals(PERSON_SUB, item.getInitiator().getSub());
		assertResolved(item.getDecisionLink());
		assertResolved(item.getBootstrapLink());
		assertResolved(item.getAuthenticationLink());
		assertEquals(new RecordRef(PDP_PRODUCER, chain.decision), item.getDecisionLink().getTargetRef());
		assertEquals(new RecordRef(AUTH_PRODUCER, chain.started), item.getBootstrapLink().getTargetRef());
		assertEquals(new RecordRef(AUTH_PRODUCER, chain.auth), item.getAuthenticationLink().getTargetRef());
		assertTrue(item.getFindings().isEmpty());

		List<ExecutionItem> started = executions(DOMAIN);
		assertEquals(1, started.size());
		ExecutionItem execution = started.get(0);
		assertEquals(IDP, execution.getExecutionAuthority());
		assertEquals(EXEC, execution.getTraceExecutionId());
		assertEquals(T0, execution.getStartedAt());
		assertEquals(WORKLOAD, execution.getWorkloadId());
		assertEquals(IDP, execution.getSessionIssuer());
		assertEquals(SESSION, execution.getSessionId());
		assertEquals(new RecordRef(AUTH_PRODUCER, chain.started), execution.getBootstrapRef());
		assertResolved(execution.getAuthenticationLink());
		assertEquals(new RecordRef(AUTH_PRODUCER, chain.auth), execution.getAuthenticationLink().getTargetRef());
	}

	// -- LOCK-T10 / LOCK-17 -------------------------------------------------------------------------

	/** LOCK-T10: the invocation arrives before the bootstrap; the next query shows the arrival. */
	@Test
	void lockT10_invocationBeforeBootstrap_pendingThenResolvedAfterArrival() {
		Chain chain = new Chain();
		env.ingest(env.decision(chain.decision, EXEC, TokenSpec.jti("access_token", JTI)));
		env.ingest(env.invocation(chain.invoked, EXEC, TokenSpec.jti("access_token", JTI)).withParent(PDP_PRODUCER,
				chain.decision, TraceLinkResolver.RELATIONSHIP_AUTHORIZED));

		InvocationItem before = onlyInvocation();

		assertResolved(before.getDecisionLink());
		assertLink(LinkStatus.PENDING, LinkReason.RECORD_NOT_RECEIVED, before.getBootstrapLink());
		assertNull(before.getBootstrapLink().getTarget());
		assertLink(LinkStatus.PENDING, LinkReason.RECORD_NOT_RECEIVED, before.getAuthenticationLink());
		assertNull(before.getInitiator());
		assertEquals(Arrays.asList(
				new TraceFinding(LinkKind.BOOTSTRAP, LinkStatus.PENDING, LinkReason.RECORD_NOT_RECEIVED),
				new TraceFinding(LinkKind.AUTHENTICATION, LinkStatus.PENDING, LinkReason.RECORD_NOT_RECEIVED)),
				before.getFindings());

		env.ingest(env.bootstrap(chain.started, EXEC, SESSION, TokenSpec.jti("access_token", JTI)).withParent(
				AUTH_PRODUCER, chain.auth, TraceConstants.RELATIONSHIP_AUTHENTICATED_BY));

		InvocationItem withBootstrap = onlyInvocation();
		assertResolved(withBootstrap.getBootstrapLink());
		assertLink(LinkStatus.PENDING, LinkReason.RECORD_NOT_RECEIVED, withBootstrap.getAuthenticationLink());
		assertEquals(PERSON_SUB, withBootstrap.getInitiator().getSub());

		env.ingest(env.authentication(chain.auth, SESSION));

		InvocationItem after = onlyInvocation();
		assertResolved(after.getBootstrapLink());
		assertResolved(after.getAuthenticationLink());
		assertTrue(after.getFindings().isEmpty());
	}

	/** LOCK-17: a late decision turns decision/record_not_received into resolved. */
	@Test
	void lock17_lateDecision_resolvesOnNextQuery() {
		Chain chain = new Chain();
		env.ingest(env.invocation(chain.invoked, EXEC, TokenSpec.jti("access_token", JTI)).withParent(PDP_PRODUCER,
				chain.decision, TraceLinkResolver.RELATIONSHIP_AUTHORIZED));

		InvocationItem before = onlyInvocation();
		assertLink(LinkStatus.PENDING, LinkReason.RECORD_NOT_RECEIVED, before.getDecisionLink());
		assertEquals(new RecordRef(PDP_PRODUCER, chain.decision), before.getDecisionLink().getTargetRef());

		env.ingest(env.decision(chain.decision, EXEC, TokenSpec.jti("access_token", JTI)));

		assertResolved(onlyInvocation().getDecisionLink());
	}

	// -- LOCK-T11 -----------------------------------------------------------------------------------

	/** LOCK-T11: the invocation tokens do not contain the bootstrap issued token. */
	@Test
	void lockT11_tokensWithoutIssuedToken_tokenMismatch() {
		Chain chain = new Chain();
		env.ingest(env.authentication(chain.auth, SESSION));
		env.ingest(env.bootstrap(chain.started, EXEC, SESSION, TokenSpec.jti("access_token", JTI)).withParent(
				AUTH_PRODUCER, chain.auth, TraceConstants.RELATIONSHIP_AUTHENTICATED_BY));
		env.ingest(env.invocation(chain.invoked, EXEC, TokenSpec.jti("access_token", "other-jti")));

		InvocationItem item = onlyInvocation();

		assertLink(LinkStatus.CONFLICT, LinkReason.TOKEN_MISMATCH, item.getBootstrapLink());
		assertEquals(new RecordRef(AUTH_PRODUCER, chain.started), item.getBootstrapLink().getTargetRef());
		assertNotNull(item.getBootstrapLink().getTarget());
		assertResolved(item.getAuthenticationLink());
		assertNull(item.getInitiator());
		assertEquals(Arrays.asList(
				new TraceFinding(LinkKind.DECISION, LinkStatus.PENDING, LinkReason.NO_REFERENCE),
				new TraceFinding(LinkKind.BOOTSTRAP, LinkStatus.CONFLICT, LinkReason.TOKEN_MISMATCH)),
				item.getFindings());
	}

	@Test
	void lockT11_noTokensAtAll_tokenMismatch() {
		Chain chain = new Chain();
		env.ingest(env.bootstrap(chain.started, EXEC, SESSION, TokenSpec.jti("access_token", JTI)));
		env.ingest(env.invocation(chain.invoked, EXEC));

		assertLink(LinkStatus.CONFLICT, LinkReason.TOKEN_MISMATCH, onlyInvocation().getBootstrapLink());
	}

	/** LOCK-14: {@code token_type} is never compared. */
	@Test
	void lockT11_sameIssuerAndJtiWithOtherTokenType_resolved() {
		Chain chain = new Chain();
		env.ingest(env.bootstrap(chain.started, EXEC, SESSION, TokenSpec.jti("access_token", JTI)));
		env.ingest(env.invocation(chain.invoked, EXEC, TokenSpec.jti("Jans::Access_token", JTI)));

		assertResolved(onlyInvocation().getBootstrapLink());
	}

	@Test
	void lockT11_oneMatchingTokenAmongSeveral_resolved() {
		Chain chain = new Chain();
		env.ingest(env.bootstrap(chain.started, EXEC, SESSION, TokenSpec.jti("access_token", JTI)));
		env.ingest(env.invocation(chain.invoked, EXEC, TokenSpec.jti("id_token", "id-jti"),
				TokenSpec.jti("access_token", JTI)));

		assertResolved(onlyInvocation().getBootstrapLink());
	}

	/** LOCK-14: without a {@code jti} the match is on {@code (issuer, fingerprint)}. */
	@Test
	void lockT11_fingerprintOnlyRefs_matchOnIssuerAndFingerprint() {
		Chain chain = new Chain();
		env.ingest(env.bootstrap(chain.started, EXEC, SESSION, TokenSpec.fingerprint("access_token", FINGERPRINT_A)));
		env.ingest(env.invocation(chain.invoked, EXEC, TokenSpec.fingerprint("other_type", FINGERPRINT_A)));

		assertResolved(onlyInvocation().getBootstrapLink());
	}

	@Test
	void lockT11_fingerprintOnlyRefs_differentFingerprint_tokenMismatch() {
		Chain chain = new Chain();
		env.ingest(env.bootstrap(chain.started, EXEC, SESSION, TokenSpec.fingerprint("access_token", FINGERPRINT_A)));
		env.ingest(env.invocation(chain.invoked, EXEC, TokenSpec.fingerprint("access_token", FINGERPRINT_B)));

		assertLink(LinkStatus.CONFLICT, LinkReason.TOKEN_MISMATCH, onlyInvocation().getBootstrapLink());
	}

	@Test
	void lockT11_jtiRefAgainstFingerprintRef_tokenMismatch() {
		Chain chain = new Chain();
		env.ingest(env.bootstrap(chain.started, EXEC, SESSION, TokenSpec.jti("access_token", JTI)));
		env.ingest(env.invocation(chain.invoked, EXEC, TokenSpec.fingerprint("access_token", FINGERPRINT_A)));

		assertLink(LinkStatus.CONFLICT, LinkReason.TOKEN_MISMATCH, onlyInvocation().getBootstrapLink());
	}

	// -- LOCK-T12 -----------------------------------------------------------------------------------

	@Test
	void lockT12_bootstrapWithoutAuthenticatedBy_noReference() {
		Chain chain = new Chain();
		env.ingest(env.authentication(chain.auth, SESSION));
		env.ingest(env.bootstrap(chain.started, EXEC, SESSION, TokenSpec.jti("access_token", JTI)));

		ExecutionItem item = executions(DOMAIN).get(0);

		assertLink(LinkStatus.PENDING, LinkReason.NO_REFERENCE, item.getAuthenticationLink());
		assertNull(item.getAuthenticationLink().getTargetRef());
	}

	@Test
	void lockT12_parentInAnotherSession_sessionMismatch() {
		Chain chain = new Chain();
		env.ingest(env.authentication(chain.auth, "S-other"));
		env.ingest(env.bootstrap(chain.started, EXEC, SESSION, TokenSpec.jti("access_token", JTI)).withParent(
				AUTH_PRODUCER, chain.auth, TraceConstants.RELATIONSHIP_AUTHENTICATED_BY));

		ExecutionItem item = executions(DOMAIN).get(0);

		assertLink(LinkStatus.CONFLICT, LinkReason.SESSION_MISMATCH, item.getAuthenticationLink());
		assertEquals(new RecordRef(AUTH_PRODUCER, chain.auth), item.getAuthenticationLink().getTargetRef());
	}

	@Test
	void lockT12_parentIsTheDecisionRecord_wrongParentKind() {
		Chain chain = new Chain();
		env.ingest(env.decision(chain.decision, EXEC, TokenSpec.jti("access_token", JTI)));
		env.ingest(env.bootstrap(chain.started, EXEC, SESSION, TokenSpec.jti("access_token", JTI)).withParent(
				PDP_PRODUCER, chain.decision, TraceConstants.RELATIONSHIP_AUTHENTICATED_BY));

		ExecutionItem item = executions(DOMAIN).get(0);

		assertLink(LinkStatus.CONFLICT, LinkReason.WRONG_PARENT_KIND, item.getAuthenticationLink());
		assertEquals(new RecordRef(PDP_PRODUCER, chain.decision), item.getAuthenticationLink().getTargetRef());
	}

	@Test
	void lockT12_parentNeverSubmitted_recordNotReceived() {
		Chain chain = new Chain();
		env.ingest(env.bootstrap(chain.started, EXEC, SESSION, TokenSpec.jti("access_token", JTI)).withParent(
				AUTH_PRODUCER, chain.auth, TraceConstants.RELATIONSHIP_AUTHENTICATED_BY));

		ExecutionItem item = executions(DOMAIN).get(0);

		assertLink(LinkStatus.PENDING, LinkReason.RECORD_NOT_RECEIVED, item.getAuthenticationLink());
		assertEquals(new RecordRef(AUTH_PRODUCER, chain.auth), item.getAuthenticationLink().getTargetRef());
		assertNull(item.getAuthenticationLink().getTarget());
	}

	// -- LOCK-T13 -----------------------------------------------------------------------------------

	/** LOCK-T13: two executions of one session with two authentications show their own record. */
	@Test
	void lockT13_twoExecutionsInOneSession_eachShowsItsOwnAuthentication() {
		String authOld = TraceRecordBuilder.freshRecordId();
		String authNew = TraceRecordBuilder.freshRecordId();
		String startedOld = TraceRecordBuilder.freshRecordId();
		String startedNew = TraceRecordBuilder.freshRecordId();
		env.ingest(env.authentication(authOld, SESSION).signedAt(T0));
		env.ingest(env.authentication(authNew, SESSION).signedAt(T0 + 100));
		env.ingest(env.bootstrap(startedOld, "T-old", SESSION, TokenSpec.jti("access_token", "J-old"))
				.signedAt(T0 + 10).withParent(AUTH_PRODUCER, authOld, TraceConstants.RELATIONSHIP_AUTHENTICATED_BY));
		env.ingest(env.bootstrap(startedNew, "T-new", SESSION, TokenSpec.jti("access_token", "J-new"))
				.signedAt(T0 + 110).withParent(AUTH_PRODUCER, authNew, TraceConstants.RELATIONSHIP_AUTHENTICATED_BY));

		List<ExecutionItem> items = executions(DOMAIN);

		assertEquals(2, items.size());
		assertEquals("T-old", items.get(0).getTraceExecutionId());
		assertEquals(new RecordRef(AUTH_PRODUCER, authOld), items.get(0).getAuthenticationLink().getTargetRef());
		assertEquals("T-new", items.get(1).getTraceExecutionId());
		assertEquals(new RecordRef(AUTH_PRODUCER, authNew), items.get(1).getAuthenticationLink().getTargetRef());
		assertResolved(items.get(0).getAuthenticationLink());
		assertResolved(items.get(1).getAuthenticationLink());
	}

	// -- decision link ------------------------------------------------------------------------------

	@Test
	void decisionLink_noAuthorizedParent_noReference() {
		Chain chain = new Chain();
		env.ingest(env.invocation(chain.invoked, EXEC, TokenSpec.jti("access_token", JTI)));

		TraceLink link = onlyInvocation().getDecisionLink();

		assertLink(LinkStatus.PENDING, LinkReason.NO_REFERENCE, link);
		assertNull(link.getTargetRef());
	}

	@Test
	void decisionLink_onlyOtherRelationshipParent_noReference() {
		Chain chain = new Chain();
		env.ingest(env.decision(chain.decision, EXEC, TokenSpec.jti("access_token", JTI)));
		env.ingest(env.invocation(chain.invoked, EXEC, TokenSpec.jti("access_token", JTI)).withParent(PDP_PRODUCER,
				chain.decision, "produced_effect"));

		assertLink(LinkStatus.PENDING, LinkReason.NO_REFERENCE, onlyInvocation().getDecisionLink());
	}

	@Test
	void decisionLink_decisionMissing_recordNotReceived() {
		Chain chain = new Chain();
		env.ingest(env.invocation(chain.invoked, EXEC, TokenSpec.jti("access_token", JTI)).withParent(PDP_PRODUCER,
				chain.decision, TraceLinkResolver.RELATIONSHIP_AUTHORIZED));

		assertLink(LinkStatus.PENDING, LinkReason.RECORD_NOT_RECEIVED, onlyInvocation().getDecisionLink());
	}

	@Test
	void decisionLink_decisionOfAnotherExecution_executionMismatch() {
		Chain chain = new Chain();
		env.ingest(env.decision(chain.decision, "T-other", TokenSpec.jti("access_token", JTI)));
		env.ingest(env.invocation(chain.invoked, EXEC, TokenSpec.jti("access_token", JTI)).withParent(PDP_PRODUCER,
				chain.decision, TraceLinkResolver.RELATIONSHIP_AUTHORIZED));

		TraceLink link = onlyInvocation().getDecisionLink();

		assertLink(LinkStatus.CONFLICT, LinkReason.EXECUTION_MISMATCH, link);
		assertEquals(new RecordRef(PDP_PRODUCER, chain.decision), link.getTargetRef());
	}

	@Test
	void decisionLink_decisionOfAnotherAuthority_executionMismatch() {
		Chain chain = new Chain();
		env.ingest(env.decision(chain.decision, EXEC, TokenSpec.jti("access_token", JTI))
				.executionAuthority("https://other.example.org"));
		env.ingest(env.invocation(chain.invoked, EXEC, TokenSpec.jti("access_token", JTI)).withParent(PDP_PRODUCER,
				chain.decision, TraceLinkResolver.RELATIONSHIP_AUTHORIZED));

		assertLink(LinkStatus.CONFLICT, LinkReason.EXECUTION_MISMATCH, onlyInvocation().getDecisionLink());
	}

	@Test
	void decisionLink_twoAuthorizedParents_multipleCandidates() {
		Chain chain = new Chain();
		String second = TraceRecordBuilder.freshRecordId();
		env.ingest(env.decision(chain.decision, EXEC, TokenSpec.jti("access_token", JTI)));
		env.ingest(env.decision(second, EXEC, TokenSpec.jti("access_token", JTI)));
		env.ingest(env.invocation(chain.invoked, EXEC, TokenSpec.jti("access_token", JTI))
				.withParent(PDP_PRODUCER, chain.decision, TraceLinkResolver.RELATIONSHIP_AUTHORIZED)
				.withParent(PDP_PRODUCER, second, TraceLinkResolver.RELATIONSHIP_AUTHORIZED));

		assertLink(LinkStatus.CONFLICT, LinkReason.MULTIPLE_CANDIDATES, onlyInvocation().getDecisionLink());
	}

	// -- bootstrap candidates -----------------------------------------------------------------------

	@Test
	void bootstrapLink_bootstrapAfterMoreThanThousandRecords_resolved() {
		Chain chain = new Chain();
		env.ingest(env.authentication(chain.auth, SESSION));
		ingestFillers(EXEC, 1001);
		env.ingest(env.bootstrap(chain.started, EXEC, SESSION, TokenSpec.jti("access_token", JTI)).withParent(
				AUTH_PRODUCER, chain.auth, TraceConstants.RELATIONSHIP_AUTHENTICATED_BY));
		env.ingest(env.invocation(chain.invoked, EXEC, TokenSpec.jti("access_token", JTI)));

		InvocationItem item = onlyInvocation();

		assertResolved(item.getBootstrapLink());
		assertEquals(new RecordRef(AUTH_PRODUCER, chain.started), item.getBootstrapLink().getTargetRef());
		assertResolved(item.getAuthenticationLink());
		assertEquals(PERSON_SUB, item.getInitiator().getSub());
	}

	@Test
	void bootstrapLink_secondBootstrapAfterMoreThanThousandRecords_multipleCandidates() {
		Chain chain = new Chain();
		String secondStarted = TraceRecordBuilder.freshRecordId();
		env.ingest(env.authentication(chain.auth, SESSION));
		env.ingest(env.bootstrap(chain.started, EXEC, SESSION, TokenSpec.jti("access_token", JTI)).withParent(
				AUTH_PRODUCER, chain.auth, TraceConstants.RELATIONSHIP_AUTHENTICATED_BY));
		ingestFillers(EXEC, 1001);
		env.ingest(env.bootstrap(secondStarted, EXEC, SESSION, TokenSpec.jti("access_token", JTI)).withParent(
				AUTH_PRODUCER, chain.auth, TraceConstants.RELATIONSHIP_AUTHENTICATED_BY));
		env.ingest(env.invocation(chain.invoked, EXEC, TokenSpec.jti("access_token", JTI)));

		InvocationItem item = onlyInvocation();

		assertLink(LinkStatus.CONFLICT, LinkReason.MULTIPLE_CANDIDATES, item.getBootstrapLink());
		assertNull(item.getInitiator());
	}

	private void ingestFillers(String exec, int count) {
		for (int i = 0; i < count; i++) {
			env.ingest(env.decision(TraceRecordBuilder.freshRecordId(), exec, TokenSpec.jti("access_token", JTI)));
		}
	}

	@Test
	void bootstrapLink_twoBootstrapsForOneExecution_multipleCandidates() {
		Chain chain = new Chain();
		String secondStarted = TraceRecordBuilder.freshRecordId();
		env.ingest(env.authentication(chain.auth, SESSION));
		env.ingest(env.bootstrap(chain.started, EXEC, SESSION, TokenSpec.jti("access_token", JTI)).withParent(
				AUTH_PRODUCER, chain.auth, TraceConstants.RELATIONSHIP_AUTHENTICATED_BY));
		env.ingest(env.bootstrap(secondStarted, EXEC, SESSION, TokenSpec.jti("access_token", JTI)).withParent(
				AUTH_PRODUCER, chain.auth, TraceConstants.RELATIONSHIP_AUTHENTICATED_BY));
		env.ingest(env.invocation(chain.invoked, EXEC, TokenSpec.jti("access_token", JTI)));

		InvocationItem item = onlyInvocation();

		assertLink(LinkStatus.CONFLICT, LinkReason.MULTIPLE_CANDIDATES, item.getBootstrapLink());
		assertNull(item.getBootstrapLink().getTargetRef());
		assertLink(LinkStatus.PENDING, LinkReason.RECORD_NOT_RECEIVED, item.getAuthenticationLink());
		assertNull(item.getInitiator());
		assertEquals(2, executions(DOMAIN).size());
	}

	@Test
	void bootstrapLink_sameExecutionIdUnderAnotherAuthority_isNotACandidate() {
		Chain chain = new Chain();
		env.ingest(env.bootstrap(chain.started, EXEC, SESSION, TokenSpec.jti("access_token", JTI))
				.executionAuthority("https://other.example.org"));
		env.ingest(env.invocation(chain.invoked, EXEC, TokenSpec.jti("access_token", JTI)));

		assertLink(LinkStatus.PENDING, LinkReason.RECORD_NOT_RECEIVED, onlyInvocation().getBootstrapLink());
	}

	@Test
	void bootstrapLink_forARecordWithExecutionPairThatIsNotAnInvocation_skipsTheTokenCheck() {
		Chain chain = new Chain();
		env.ingest(env.bootstrap(chain.started, EXEC, SESSION, TokenSpec.jti("access_token", JTI)));
		env.ingest(env.decision(chain.decision, EXEC, TokenSpec.jti("access_token", "unrelated")));
		StoredTraceRecord decision = harness.getRecord(DOMAIN, chain.decision, PDP_PRODUCER);
		StoredTraceRecord bootstrap = harness.getRecord(DOMAIN, chain.started, AUTH_PRODUCER);

		ExecutionLinks fromDecision = resolver.resolveExecutionLinks(decision);

		assertResolved(fromDecision.getBootstrapLink());
		assertResolved(resolver.resolveBootstrapLink(bootstrap));
		assertEquals(chain.started, fromDecision.getBootstrap().getIdentity().getRecordId());
	}

	// -- views --------------------------------------------------------------------------------------

	@Test
	void recordView_readsTheMembersOfEachKind() {
		Chain chain = env.fullChain();

		TraceRecordView auth = TraceRecordView.of(harness.getRecord(DOMAIN, chain.auth, AUTH_PRODUCER));
		TraceRecordView started = TraceRecordView.of(harness.getRecord(DOMAIN, chain.started, AUTH_PRODUCER));
		TraceRecordView invoked = TraceRecordView.of(harness.getRecord(DOMAIN, chain.invoked, PEP_PRODUCER));

		assertEquals(SESSION, auth.getSessionId());
		assertEquals(IDP, auth.getSessionIssuer());
		assertEquals(PERSON_SUB, auth.getHumanPrincipal().getSub());
		assertNull(auth.getHumanSponsor());
		assertNull(auth.getInvocation());
		assertEquals("SUCCESS", auth.getAuthenticationEvent().getOutcome());
		assertEquals("passkey", auth.getAuthenticationEvent().getAuthMethod());
		assertEquals("urn:example:acr:passkey", auth.getAuthenticationEvent().getAcr());
		assertEquals(Arrays.asList("hwk", "user"), auth.getAuthenticationEvent().getAmr());
		assertTrue(auth.getParents().isEmpty());

		assertEquals(WORKLOAD, started.getWorkloadId());
		assertEquals(PERSON_SUB, started.getHumanSponsor().getSub());
		assertEquals(JTI, started.getIssuedTokenRef().getJti());
		assertEquals("access_token", started.getIssuedTokenRef().getTokenType());
		assertNull(started.getAuthenticationEvent());
		assertEquals(1, started.getParents(TraceConstants.RELATIONSHIP_AUTHENTICATED_BY).size());
		assertEquals(chain.auth, started.getParents().get(0).getRecordId());
		assertEquals(AUTH_PRODUCER, started.getParents().get(0).getProducerId());

		assertEquals("PublishReport", invoked.getInvocation().getAction());
		assertEquals("Report", invoked.getInvocation().getResourceType());
		assertEquals("SUCCESS", invoked.getInvocation().getOutcome());
		assertEquals(RESOURCE_TYPE, invoked.getTarget().getResourceType());
		assertEquals(RESOURCE_ID, invoked.getTarget().getResourceId());
		assertNull(invoked.getIssuedTokenRef());
		assertFalse(invoked.hasSessionPair());
	}

	// -- scoping ------------------------------------------------------------------------------------

	@Test
	void domainIsolation_theSameChainInAnotherDomainIsNotVisible() {
		env.fullChain();
		Env other = new Env(OTHER_DOMAIN);

		assertTrue(invocations(OTHER_DOMAIN).isEmpty());
		assertTrue(executions(OTHER_DOMAIN).isEmpty());

		Chain otherChain = other.fullChain();

		assertEquals(1, invocations(DOMAIN).size());
		assertEquals(1, invocations(OTHER_DOMAIN).size());
		assertEquals(otherChain.invoked, invocations(OTHER_DOMAIN).get(0).getInvocationRef().getRecordId());
		assertEquals(1, executions(DOMAIN).size());
		assertEquals(1, executions(OTHER_DOMAIN).size());
	}

	@Test
	void domainIsolation_parentsAreLookedUpInTheDomainOfTheChild() {
		Chain chain = new Chain();
		Env other = new Env(OTHER_DOMAIN);
		other.ingest(other.authentication(chain.auth, SESSION));
		env.ingest(env.bootstrap(chain.started, EXEC, SESSION, TokenSpec.jti("access_token", JTI)).withParent(
				AUTH_PRODUCER, chain.auth, TraceConstants.RELATIONSHIP_AUTHENTICATED_BY));

		assertLink(LinkStatus.PENDING, LinkReason.RECORD_NOT_RECEIVED, executions(DOMAIN).get(0).getAuthenticationLink());
	}

	@Test
	void periodFilter_recordsOutsideTheHalfOpenIntervalAreNotReturned() {
		Chain early = new Chain();
		Chain late = new Chain();
		env.ingest(env.authentication(early.auth, SESSION));
		env.ingest(env.bootstrap(early.started, "T-early", SESSION, TokenSpec.jti("access_token", "J-early"))
				.signedAt(T0 + 10).withParent(AUTH_PRODUCER, early.auth, TraceConstants.RELATIONSHIP_AUTHENTICATED_BY));
		env.ingest(env.invocation(early.invoked, "T-early", TokenSpec.jti("access_token", "J-early")).signedAt(T0 + 20));
		env.ingest(env.bootstrap(late.started, "T-late", SESSION, TokenSpec.jti("access_token", "J-late"))
				.signedAt(T0 + 100));
		env.ingest(env.invocation(late.invoked, "T-late", TokenSpec.jti("access_token", "J-late")).signedAt(T0 + 110));

		assertEquals(Collections.singletonList(early.invoked), recordIds(
				firstPageOfInvocations(DOMAIN, RESOURCE_TYPE, RESOURCE_ID, T0, T0 + 50, 10)));
		assertEquals(Collections.singletonList(late.invoked), recordIds(
				firstPageOfInvocations(DOMAIN, RESOURCE_TYPE, RESOURCE_ID, T0 + 50, T0 + 200, 10)));
		assertEquals(Collections.singletonList(early.invoked), recordIds(
				firstPageOfInvocations(DOMAIN, RESOURCE_TYPE, RESOURCE_ID, T0 + 20, T0 + 21, 10)));
		assertTrue(firstPageOfInvocations(DOMAIN, RESOURCE_TYPE, RESOURCE_ID, T0 + 21, T0 + 110, 10)
				.isEmpty());
		assertTrue(firstPageOfInvocations(DOMAIN, RESOURCE_TYPE, RESOURCE_ID, T0, T0 + 20, 10).isEmpty());

		List<ExecutionItem> executions = firstPageOfExecutions(DOMAIN, IDP, PERSON_SUB, T0 + 11,
				T0 + 100, 10);
		assertTrue(executions.isEmpty());
		executions = firstPageOfExecutions(DOMAIN, IDP, PERSON_SUB, T0 + 10, T0 + 101, 10);
		assertEquals(Arrays.asList("T-early", "T-late"),
				Arrays.asList(executions.get(0).getTraceExecutionId(), executions.get(1).getTraceExecutionId()));
		executions = firstPageOfExecutions(DOMAIN, IDP, PERSON_SUB, T0 + 10, T0 + 100, 10);
		assertEquals(1, executions.size());
	}

	@Test
	void limitAndOrder_followTheStoreOrderAndTheLimit() {
		Chain first = new Chain();
		Chain second = new Chain();
		env.ingest(env.invocation(second.invoked, "T-2", TokenSpec.jti("access_token", "J-2")).signedAt(T0 + 5));
		env.ingest(env.invocation(first.invoked, "T-1", TokenSpec.jti("access_token", "J-1")).signedAt(T0 + 1));

		assertEquals(Arrays.asList(first.invoked, second.invoked), recordIds(
				firstPageOfInvocations(DOMAIN, RESOURCE_TYPE, RESOURCE_ID, T0, T0 + 10, 10)));
		assertEquals(Collections.singletonList(first.invoked), recordIds(
				firstPageOfInvocations(DOMAIN, RESOURCE_TYPE, RESOURCE_ID, T0, T0 + 10, 1)));
		assertTrue(firstPageOfInvocations(DOMAIN, RESOURCE_TYPE, RESOURCE_ID, T0, T0 + 10, 0).isEmpty());
	}

	@Test
	void otherResource_orOtherPerson_isNotReturned() {
		env.fullChain();

		assertTrue(firstPageOfInvocations(DOMAIN, RESOURCE_TYPE, "Report::\"q4\"", 0L, T0 + 10, 10)
				.isEmpty());
		assertTrue(firstPageOfExecutions(DOMAIN, IDP, "someone-else", 0L, T0 + 10, 10).isEmpty());
		assertTrue(firstPageOfExecutions(DOMAIN, "https://other.example.org", PERSON_SUB, 0L, T0 + 10, 10)
				.isEmpty());
	}

	// -- LOCK-16 evidence retention (T3.7) ---------------------------------------------------------

	private void tombstone(String producer, String recordId) {
		assertTrue(harness.removeRecordContent(DOMAIN, recordId, producer).isRemoved());
	}

	private static void assertRemoved(RecordRef expectedRef, TraceLink link) {
		assertLink(LinkStatus.REMOVED, LinkReason.RETENTION, link);
		assertEquals(expectedRef, link.getTargetRef());
		assertNull(link.getTarget());
	}

	private InvocationItem assertSameItemOverPrefetch(InvocationItem single) {
		InvocationItem batch = onlyInvocation();
		StoredTraceRecord invocation = harness.getRecord(DOMAIN, single.getInvocationRef().getRecordId(),
				single.getInvocationRef().getProducerId());
		InvocationItem direct = service.buildInvocationItem(invocation);
		assertEquals(direct.getDecisionLink(), batch.getDecisionLink());
		assertEquals(direct.getBootstrapLink(), batch.getBootstrapLink());
		assertEquals(direct.getAuthenticationLink(), batch.getAuthenticationLink());
		assertEquals(direct.getFindings(), batch.getFindings());
		assertEquals(direct.getInitiator() == null, batch.getInitiator() == null);
		return batch;
	}

	@Test
	void retention_decisionTargetIsATombstone_removedWithReference() {
		Chain chain = env.fullChain();
		tombstone(PDP_PRODUCER, chain.decision);

		InvocationItem item = assertSameItemOverPrefetch(onlyInvocation());

		assertRemoved(new RecordRef(PDP_PRODUCER, chain.decision), item.getDecisionLink());
		assertResolved(item.getBootstrapLink());
		assertResolved(item.getAuthenticationLink());
		assertEquals(PERSON_SUB, item.getInitiator().getSub());
		assertEquals(Collections.singletonList(
				new TraceFinding(LinkKind.DECISION, LinkStatus.REMOVED, LinkReason.RETENTION)), item.getFindings());
	}

	@Test
	void retention_singleBootstrapIsATombstone_bootstrapAndAuthenticationRemoved_noInitiator() {
		Chain chain = env.fullChain();
		tombstone(AUTH_PRODUCER, chain.started);

		InvocationItem item = assertSameItemOverPrefetch(onlyInvocation());

		assertResolved(item.getDecisionLink());
		assertRemoved(new RecordRef(AUTH_PRODUCER, chain.started), item.getBootstrapLink());
		assertRemoved(null, item.getAuthenticationLink());
		assertNull(item.getInitiator());
		assertEquals(Arrays.asList(
				new TraceFinding(LinkKind.BOOTSTRAP, LinkStatus.REMOVED, LinkReason.RETENTION),
				new TraceFinding(LinkKind.AUTHENTICATION, LinkStatus.REMOVED, LinkReason.RETENTION)),
				item.getFindings());
		StoredTraceRecord bootstrap = harness.getRecord(DOMAIN, chain.started, AUTH_PRODUCER);
		assertRemoved(null, resolver.resolveAuthenticationLink(bootstrap));
		assertRemoved(null, resolver.resolveAuthenticationLink(bootstrap,
				resolver.prefetchAuthenticationLinks(Collections.singletonList(bootstrap))));
		assertTrue(executions(DOMAIN).isEmpty());
	}

	@Test
	void retention_authenticationTargetIsATombstone_removedOnBothItemTypes() {
		Chain chain = env.fullChain();
		tombstone(AUTH_PRODUCER, chain.auth);

		InvocationItem item = assertSameItemOverPrefetch(onlyInvocation());

		assertResolved(item.getDecisionLink());
		assertResolved(item.getBootstrapLink());
		assertRemoved(new RecordRef(AUTH_PRODUCER, chain.auth), item.getAuthenticationLink());
		assertEquals(PERSON_SUB, item.getInitiator().getSub());
		assertEquals(Collections.singletonList(
				new TraceFinding(LinkKind.AUTHENTICATION, LinkStatus.REMOVED, LinkReason.RETENTION)),
				item.getFindings());
		List<ExecutionItem> started = executions(DOMAIN);
		assertEquals(1, started.size());
		assertRemoved(new RecordRef(AUTH_PRODUCER, chain.auth), started.get(0).getAuthenticationLink());
		assertEquals(started.get(0).getAuthenticationLink(), service.buildExecutionItem(
				harness.getRecord(DOMAIN, chain.started, AUTH_PRODUCER)).getAuthenticationLink());
	}

	/** The distinction: a target never received stays pending while another record of the chain is a tombstone. */
	@Test
	void retention_neverReceivedTargetStaysPending_whileAnotherRecordOfTheChainIsATombstone() {
		Chain chain = new Chain();
		env.ingest(env.bootstrap(chain.started, EXEC, SESSION, TokenSpec.jti("access_token", JTI)).withParent(
				AUTH_PRODUCER, chain.auth, TraceConstants.RELATIONSHIP_AUTHENTICATED_BY));
		env.ingest(env.decision(chain.decision, EXEC, TokenSpec.jti("access_token", JTI)));
		env.ingest(env.invocation(chain.invoked, EXEC, TokenSpec.jti("access_token", JTI)).withParent(PDP_PRODUCER,
				chain.decision, TraceLinkResolver.RELATIONSHIP_AUTHORIZED));
		tombstone(PDP_PRODUCER, chain.decision);

		InvocationItem item = assertSameItemOverPrefetch(onlyInvocation());

		assertRemoved(new RecordRef(PDP_PRODUCER, chain.decision), item.getDecisionLink());
		assertResolved(item.getBootstrapLink());
		assertLink(LinkStatus.PENDING, LinkReason.RECORD_NOT_RECEIVED, item.getAuthenticationLink());
		assertEquals(new RecordRef(AUTH_PRODUCER, chain.auth), item.getAuthenticationLink().getTargetRef());
		assertLink(LinkStatus.PENDING, LinkReason.RECORD_NOT_RECEIVED, executions(DOMAIN).get(0).getAuthenticationLink());
	}

	@Test
	void retention_neverReceivedDecision_staysPending_whileTheBootstrapIsATombstone() {
		Chain chain = new Chain();
		env.ingest(env.authentication(chain.auth, SESSION));
		env.ingest(env.bootstrap(chain.started, EXEC, SESSION, TokenSpec.jti("access_token", JTI)).withParent(
				AUTH_PRODUCER, chain.auth, TraceConstants.RELATIONSHIP_AUTHENTICATED_BY));
		env.ingest(env.invocation(chain.invoked, EXEC, TokenSpec.jti("access_token", JTI)).withParent(PDP_PRODUCER,
				chain.decision, TraceLinkResolver.RELATIONSHIP_AUTHORIZED));
		tombstone(AUTH_PRODUCER, chain.started);

		InvocationItem item = assertSameItemOverPrefetch(onlyInvocation());

		assertLink(LinkStatus.PENDING, LinkReason.RECORD_NOT_RECEIVED, item.getDecisionLink());
		assertEquals(new RecordRef(PDP_PRODUCER, chain.decision), item.getDecisionLink().getTargetRef());
		assertRemoved(new RecordRef(AUTH_PRODUCER, chain.started), item.getBootstrapLink());
		assertRemoved(null, item.getAuthenticationLink());
	}

	@Test
	void retention_oneLiveAndOneTombstoneBootstrap_multipleCandidates() {
		Chain chain = new Chain();
		String second = TraceRecordBuilder.freshRecordId();
		env.ingest(env.bootstrap(chain.started, EXEC, SESSION, TokenSpec.jti("access_token", JTI)));
		env.ingest(env.bootstrap(second, EXEC, SESSION, TokenSpec.jti("access_token", JTI)));
		env.ingest(env.invocation(chain.invoked, EXEC, TokenSpec.jti("access_token", JTI)));
		tombstone(AUTH_PRODUCER, chain.started);

		InvocationItem item = assertSameItemOverPrefetch(onlyInvocation());

		assertLink(LinkStatus.CONFLICT, LinkReason.MULTIPLE_CANDIDATES, item.getBootstrapLink());
		assertLink(LinkStatus.PENDING, LinkReason.RECORD_NOT_RECEIVED, item.getAuthenticationLink());
		assertNull(item.getInitiator());
	}

	@Test
	void retention_lateTargetForANeverReceivedReference_turnsResolved_neverRemoved() {
		Chain chain = new Chain();
		env.ingest(env.authentication(chain.auth, SESSION));
		env.ingest(env.bootstrap(chain.started, EXEC, SESSION, TokenSpec.jti("access_token", JTI)).withParent(
				AUTH_PRODUCER, chain.auth, TraceConstants.RELATIONSHIP_AUTHENTICATED_BY));
		env.ingest(env.invocation(chain.invoked, EXEC, TokenSpec.jti("access_token", JTI)).withParent(PDP_PRODUCER,
				chain.decision, TraceLinkResolver.RELATIONSHIP_AUTHORIZED));
		tombstone(AUTH_PRODUCER, chain.auth);

		assertLink(LinkStatus.PENDING, LinkReason.RECORD_NOT_RECEIVED, onlyInvocation().getDecisionLink());

		env.ingest(env.decision(chain.decision, EXEC, TokenSpec.jti("access_token", JTI)));

		InvocationItem item = assertSameItemOverPrefetch(onlyInvocation());
		assertResolved(item.getDecisionLink());
		assertResolved(item.getBootstrapLink());
		assertRemoved(new RecordRef(AUTH_PRODUCER, chain.auth), item.getAuthenticationLink());
	}

	@Test
	void retention_tombstonedInvocationIsNotAnItem() {
		Chain chain = env.fullChain();
		tombstone(PEP_PRODUCER, chain.invoked);

		assertTrue(invocations(DOMAIN).isEmpty());
		assertEquals(1, executions(DOMAIN).size());
	}

	@Test
	void prefetch_withTombstones_linksEqualTheSingleRecordLinks() {
		ingestMixedScenario();
		List<StoredTraceRecord> bootstraps = storedBootstraps();
		int removed = 0;
		for (StoredTraceRecord invocation : storedInvocations()) {
			List<TraceRecordView.ParentRef> decisions = TraceRecordView.of(invocation)
					.getParents(TraceLinkResolver.RELATIONSHIP_AUTHORIZED);
			if (decisions.size() == 1 && harness.traceStore().findRecord(new RecordIdentity(DOMAIN,
					decisions.get(0).getProducerId(), decisions.get(0).getRecordId())).isPresent()) {
				tombstone(decisions.get(0).getProducerId(), decisions.get(0).getRecordId());
				removed++;
				break;
			}
		}
		boolean multiTombstoned = false;
		for (StoredTraceRecord bootstrap : bootstraps) {
			String exec = bootstrap.getExecution().getTraceExecutionId();
			if ("T-token".equals(exec) || ("T-multi".equals(exec) && !multiTombstoned)) {
				tombstone(AUTH_PRODUCER, bootstrap.getIdentity().getRecordId());
				removed++;
				multiTombstoned |= "T-multi".equals(exec);
			}
		}
		for (StoredTraceRecord bootstrap : bootstraps) {
			if ("T-session".equals(bootstrap.getExecution().getTraceExecutionId())) {
				List<TraceRecordView.ParentRef> parents = TraceRecordView.of(bootstrap)
						.getParents(TraceConstants.RELATIONSHIP_AUTHENTICATED_BY);
				tombstone(AUTH_PRODUCER, parents.get(0).getRecordId());
				removed++;
			}
		}
		assertTrue(removed >= 4, "tombstones made: " + removed);

		List<StoredTraceRecord> invocations = storedInvocations();
		TraceLinkResolver.LinkPrefetch prefetch = resolver.prefetchInvocationLinks(invocations);
		Set<String> seen = new HashSet<>();
		for (StoredTraceRecord invocation : invocations) {
			TraceLink decision = resolver.resolveDecisionLink(invocation);
			assertEquals(decision, resolver.resolveDecisionLink(invocation, prefetch));
			ExecutionLinks single = resolver.resolveExecutionLinks(invocation);
			ExecutionLinks batch = resolver.resolveExecutionLinks(invocation, prefetch);
			assertEquals(single.getBootstrapLink(), batch.getBootstrapLink());
			assertEquals(single.getAuthenticationLink(), batch.getAuthenticationLink());
			assertEquals(single.getBootstrap() == null, batch.getBootstrap() == null);
			for (TraceLink link : Arrays.asList(decision, single.getBootstrapLink(), single.getAuthenticationLink())) {
				seen.add(link.getStatus() + "/" + link.getReason() + "/" + (link.getTargetRef() != null));
			}
		}
		assertEquals(11, invocations.size());
		for (String expected : Arrays.asList("removed/retention/true", "removed/retention/false",
				"conflict/multiple_candidates/false", "pending/record_not_received/true", "resolved/null/true")) {
			assertTrue(seen.contains(expected), expected + " not covered, covered: " + seen);
		}

		List<StoredTraceRecord> liveBootstraps = storedBootstraps();
		TraceLinkResolver.LinkPrefetch authPrefetch = resolver.prefetchAuthenticationLinks(liveBootstraps);
		boolean removedAuthentication = false;
		for (StoredTraceRecord bootstrap : liveBootstraps) {
			TraceLink link = resolver.resolveAuthenticationLink(bootstrap);
			assertEquals(link, resolver.resolveAuthenticationLink(bootstrap, authPrefetch));
			removedAuthentication |= link.getStatus() == LinkStatus.REMOVED;
		}
		assertTrue(removedAuthentication);
		assertEquals(bootstraps.size() - 2, liveBootstraps.size());
	}

	// -- batch prefetch (T3.1) ----------------------------------------------------------------------

	private static final class CountingStore {

		final Map<String, Integer> calls = new LinkedHashMap<>();

		final TraceStore store;

		CountingStore(TraceStore delegate) {
			store = (TraceStore) Proxy.newProxyInstance(TraceStore.class.getClassLoader(),
					new Class<?>[] { TraceStore.class }, (proxy, method, args) -> {
						calls.merge(method.getName(), 1, Integer::sum);
						try {
							return method.invoke(delegate, args);
						} catch (InvocationTargetException e) {
							throw e.getCause();
						}
					});
		}

		int count(String method) {
			return calls.getOrDefault(method, 0);
		}

		int countAllExcept(String method) {
			return calls.values().stream().mapToInt(Integer::intValue).sum() - count(method);
		}

	}

	private TokenSpec token(String jti) {
		return TokenSpec.jti("access_token", jti);
	}

	private void ingestStartedWithAuth(Env e, String exec, String session, String jti, String authSession) {
		String auth = TraceRecordBuilder.freshRecordId();
		e.ingest(e.authentication(auth, authSession));
		e.ingest(e.bootstrap(TraceRecordBuilder.freshRecordId(), exec, session, token(jti)).withParent(AUTH_PRODUCER,
				auth, TraceConstants.RELATIONSHIP_AUTHENTICATED_BY));
	}

	/** Every link status of the contract, several invocations on one execution, parents of another domain. */
	private void ingestMixedScenario() {
		Env other = new Env(OTHER_DOMAIN);
		String decisionId = TraceRecordBuilder.freshRecordId();

		ingestStartedWithAuth(env, "T-ok", SESSION, "J-ok", SESSION);
		env.ingest(env.decision(decisionId, "T-ok", token("J-ok")));
		env.ingest(env.invocation(TraceRecordBuilder.freshRecordId(), "T-ok", token("J-ok")).withParent(PDP_PRODUCER,
				decisionId, TraceLinkResolver.RELATIONSHIP_AUTHORIZED));
		env.ingest(env.invocation(TraceRecordBuilder.freshRecordId(), "T-ok", token("J-ok")));
		env.ingest(env.invocation(TraceRecordBuilder.freshRecordId(), "T-ok", token("J-ok")));

		ingestStartedWithAuth(env, "T-token", SESSION, "J-token", SESSION);
		env.ingest(env.invocation(TraceRecordBuilder.freshRecordId(), "T-token", token("J-other")));

		ingestStartedWithAuth(env, "T-session", SESSION, "J-session", "S-other");
		env.ingest(env.invocation(TraceRecordBuilder.freshRecordId(), "T-session", token("J-session")));

		String wrongKind = TraceRecordBuilder.freshRecordId();
		env.ingest(env.decision(wrongKind, "T-wrong", token("J-wrong")));
		env.ingest(env.bootstrap(TraceRecordBuilder.freshRecordId(), "T-wrong", SESSION, token("J-wrong"))
				.withParent(PDP_PRODUCER, wrongKind, TraceConstants.RELATIONSHIP_AUTHENTICATED_BY));
		env.ingest(env.invocation(TraceRecordBuilder.freshRecordId(), "T-wrong", token("J-wrong")));

		ingestStartedWithAuth(env, "T-multi", SESSION, "J-multi", SESSION);
		ingestStartedWithAuth(env, "T-multi", SESSION, "J-multi", SESSION);
		env.ingest(env.invocation(TraceRecordBuilder.freshRecordId(), "T-multi", token("J-multi")));

		env.ingest(env.invocation(TraceRecordBuilder.freshRecordId(), "T-none", token("J-none")).withParent(
				PDP_PRODUCER, TraceRecordBuilder.freshRecordId(), TraceLinkResolver.RELATIONSHIP_AUTHORIZED));

		String foreignExecDecision = TraceRecordBuilder.freshRecordId();
		env.ingest(env.decision(foreignExecDecision, "T-elsewhere", token("J-x")));
		env.ingest(env.invocation(TraceRecordBuilder.freshRecordId(), "T-mismatch", token("J-x")).withParent(
				PDP_PRODUCER, foreignExecDecision, TraceLinkResolver.RELATIONSHIP_AUTHORIZED));

		String foreignAuth = TraceRecordBuilder.freshRecordId();
		String foreignDecision = TraceRecordBuilder.freshRecordId();
		other.ingest(other.authentication(foreignAuth, SESSION));
		other.ingest(other.decision(foreignDecision, "T-foreign", token("J-foreign")));
		env.ingest(env.bootstrap(TraceRecordBuilder.freshRecordId(), "T-foreign", SESSION, token("J-foreign"))
				.withParent(AUTH_PRODUCER, foreignAuth, TraceConstants.RELATIONSHIP_AUTHENTICATED_BY));
		env.ingest(env.invocation(TraceRecordBuilder.freshRecordId(), "T-foreign", token("J-foreign")).withParent(
				PDP_PRODUCER, foreignDecision, TraceLinkResolver.RELATIONSHIP_AUTHORIZED));

		env.ingest(env.bootstrap(TraceRecordBuilder.freshRecordId(), "T-noauth", SESSION, token("J-noauth")));
		String second = TraceRecordBuilder.freshRecordId();
		String third = TraceRecordBuilder.freshRecordId();
		env.ingest(env.decision(second, "T-noauth", token("J-noauth")));
		env.ingest(env.decision(third, "T-noauth", token("J-noauth")));
		env.ingest(env.invocation(TraceRecordBuilder.freshRecordId(), "T-noauth", token("J-noauth"))
				.withParent(PDP_PRODUCER, second, TraceLinkResolver.RELATIONSHIP_AUTHORIZED)
				.withParent(PDP_PRODUCER, third, TraceLinkResolver.RELATIONSHIP_AUTHORIZED));
	}

	private List<StoredTraceRecord> storedInvocations() {
		return harness.traceStore().findRecordsByIndexKey(DOMAIN, traceKeys.resourceKey(DOMAIN, RESOURCE_TYPE, RESOURCE_ID),
				0L, T0 + 1_000_000L, null, 1000);
	}

	private List<StoredTraceRecord> storedBootstraps() {
		return harness.traceStore().findRecordsByIndexKey(DOMAIN, traceKeys.initiatorKey(DOMAIN, IDP, PERSON_SUB), 0L,
				T0 + 1_000_000L, null, 1000);
	}

	@Test
	void prefetch_invocationLinksEqualTheSingleRecordLinks_everyStatus() {
		ingestMixedScenario();
		List<StoredTraceRecord> invocations = storedInvocations();
		TraceLinkResolver.LinkPrefetch prefetch = resolver.prefetchInvocationLinks(invocations);
		Set<String> seen = new HashSet<>();

		for (StoredTraceRecord invocation : invocations) {
			TraceLink decision = resolver.resolveDecisionLink(invocation);
			assertEquals(decision, resolver.resolveDecisionLink(invocation, prefetch));
			ExecutionLinks single = resolver.resolveExecutionLinks(invocation);
			ExecutionLinks batch = resolver.resolveExecutionLinks(invocation, prefetch);
			assertEquals(single.getBootstrapLink(), batch.getBootstrapLink());
			assertEquals(single.getAuthenticationLink(), batch.getAuthenticationLink());
			assertEquals(single.getBootstrap() == null, batch.getBootstrap() == null);
			for (TraceLink link : Arrays.asList(decision, single.getBootstrapLink(), single.getAuthenticationLink())) {
				seen.add(link.getStatus() + "/" + link.getReason());
			}
		}

		assertEquals(11, invocations.size());
		for (String expected : Arrays.asList("resolved/null", "pending/no_reference", "pending/record_not_received",
				"conflict/execution_mismatch", "conflict/token_mismatch", "conflict/session_mismatch",
				"conflict/wrong_parent_kind", "conflict/multiple_candidates")) {
			assertTrue(seen.contains(expected), expected + " not covered, covered: " + seen);
		}
	}

	@Test
	void prefetch_authenticationLinksEqualTheSingleRecordLinks() {
		ingestMixedScenario();
		List<StoredTraceRecord> bootstraps = storedBootstraps();
		TraceLinkResolver.LinkPrefetch prefetch = resolver.prefetchAuthenticationLinks(bootstraps);

		for (StoredTraceRecord bootstrap : bootstraps) {
			assertEquals(resolver.resolveAuthenticationLink(bootstrap),
					resolver.resolveAuthenticationLink(bootstrap, prefetch));
		}
		assertEquals(8, bootstraps.size());
	}

	@Test
	void prefetch_parentStoredOnlyInAnotherDomain_notFound() {
		ingestMixedScenario();
		StoredTraceRecord foreign = storedInvocations().stream()
				.filter(r -> "T-foreign".equals(r.getExecution().getTraceExecutionId())).findFirst().get();
		TraceLinkResolver.LinkPrefetch prefetch = resolver.prefetchInvocationLinks(Collections.singletonList(foreign));

		assertLink(LinkStatus.PENDING, LinkReason.RECORD_NOT_RECEIVED, resolver.resolveDecisionLink(foreign, prefetch));
		assertLink(LinkStatus.PENDING, LinkReason.RECORD_NOT_RECEIVED,
				resolver.resolveExecutionLinks(foreign, prefetch).getAuthenticationLink());
	}

	@Test
	void prefetch_pageOfInvocations_constantStoreCallsAndSameItems() {
		ingestMixedScenario();
		String[] executions = { "T-ok", "T-token", "T-session", "T-wrong", "T-multi", "T-none" };
		for (int i = 0; i < 40; i++) {
			String exec = executions[i % executions.length];
			String decisionId = TraceRecordBuilder.freshRecordId();
			env.ingest(env.decision(decisionId, exec, token("J-ok")));
			TraceRecordBuilder builder = env.invocation(TraceRecordBuilder.freshRecordId(), exec, token("J-ok"));
			env.ingest(i % 2 == 0
					? builder.withParent(PDP_PRODUCER, decisionId, TraceLinkResolver.RELATIONSHIP_AUTHORIZED) : builder);
		}
		CountingStore counting = new CountingStore(harness.traceStore());
		TraceInvestigationService counted = new TraceInvestigationService(counting.store, traceKeys,
				new TraceLinkResolver(counting.store, traceKeys));

		List<InvocationItem> batch = counted.findInvocationsByResource(DOMAIN, RESOURCE_TYPE, RESOURCE_ID, 0L,
				T0 + 1_000_000L, null, 100).getItems();

		assertEquals(51, batch.size());
		assertEquals(0, counting.count("findRecord"));
		assertEquals(0, counting.count("findRecordsByExecutionAndKind"));
		assertEquals(1, counting.count("findRecordsByExecutionsAndKind"));
		assertTrue(counting.countAllExcept("findRecordsByIndexKey") <= 3, counting.calls.toString());
		List<InvocationItem> single = new ArrayList<>();
		for (StoredTraceRecord record : storedInvocations()) {
			single.add(service.buildInvocationItem(record));
		}
		for (int i = 0; i < single.size(); i++) {
			assertEquals(single.get(i).getInvocationRef(), batch.get(i).getInvocationRef());
			assertEquals(single.get(i).getDecisionLink(), batch.get(i).getDecisionLink());
			assertEquals(single.get(i).getBootstrapLink(), batch.get(i).getBootstrapLink());
			assertEquals(single.get(i).getAuthenticationLink(), batch.get(i).getAuthenticationLink());
			assertEquals(single.get(i).getFindings(), batch.get(i).getFindings());
			assertEquals(single.get(i).getInitiator() == null, batch.get(i).getInitiator() == null);
		}
	}

	@Test
	void prefetch_pageOfExecutions_oneStoreCall() {
		ingestMixedScenario();
		CountingStore counting = new CountingStore(harness.traceStore());
		TraceInvestigationService counted = new TraceInvestigationService(counting.store, traceKeys,
				new TraceLinkResolver(counting.store, traceKeys));

		List<ExecutionItem> items = counted.findExecutionsByInitiator(DOMAIN, IDP, PERSON_SUB, 0L, T0 + 1_000_000L,
				null, 100).getItems();

		assertEquals(8, items.size());
		assertEquals(0, counting.count("findRecord"));
		assertEquals(1, counting.count("findRecords"));
		assertEquals(0, counting.countAllExcept("findRecordsByIndexKey") - 1, counting.calls.toString());
	}

	private static List<String> recordIds(List<InvocationItem> items) {
		return items.stream().map(i -> i.getInvocationRef().getRecordId()).collect(java.util.stream.Collectors.toList());
	}

}
