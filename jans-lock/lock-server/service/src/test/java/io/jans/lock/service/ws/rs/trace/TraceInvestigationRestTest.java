/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.ws.rs.trace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.MockitoAnnotations;
import org.slf4j.Logger;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.jans.core.cedarling.model.AuditActionType;
import io.jans.core.cedarling.model.AuditLogEntry;
import io.jans.core.cedarling.service.security.api.ProtectedCedarlingApi;
import io.jans.lock.model.config.AppConfiguration;
import io.jans.lock.model.error.ErrorResponseFactory;
import io.jans.lock.model.error.TraceErrorResponseType;
import io.jans.lock.service.trace.error.TraceValidationException;
import io.jans.lock.model.trace.api.TraceExecutionPageResponse;
import io.jans.lock.model.trace.api.TraceInvocationItemResponse;
import io.jans.lock.model.trace.api.TraceInvocationPageResponse;
import io.jans.lock.model.trace.config.TraceConfiguration;
import io.jans.lock.service.BaseLockServiceTest;
import io.jans.lock.service.app.audit.ApplicationAuditLogger;
import io.jans.lock.service.trace.TraceConstants;
import io.jans.lock.service.trace.identity.EvidenceDomainResolver;
import io.jans.lock.service.trace.identity.SubmitterIdentity;
import io.jans.lock.service.trace.identity.SubmitterIdentityService;
import io.jans.lock.service.trace.identity.TraceRequestContext;
import io.jans.lock.service.trace.investigate.TraceInvestigationService;
import io.jans.lock.service.trace.investigate.TraceLinkResolver;
import io.jans.lock.service.trace.model.IndexPosition;
import io.jans.lock.service.trace.model.RecordIdentity;
import io.jans.lock.service.trace.retrieve.TraceRetrievalService;
import io.jans.lock.service.trace.store.TraceKeys;
import io.jans.lock.service.trace.testkit.TraceRecordBuilder;
import io.jans.lock.service.trace.testkit.TraceTestCrypto;
import io.jans.lock.service.trace.testkit.TraceTestHarness;
import io.jans.lock.util.ApiAccessConstants;
import io.jans.service.security.api.ProtectedApi;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;

/**
 * REST-level tests of {@code GET /audit/trace/executions} and {@code GET /audit/trace/invocations}
 * (LOCK-21 to LOCK-29, tests LOCK-T14 to LOCK-T16) over the MVP+1 evidence chain, stored through
 * {@link TraceTestHarness}. Identity and domain services are mocked to return fixed contexts.
 *
 * @author Yuriy Movchan
 */
class TraceInvestigationRestTest extends BaseLockServiceTest {

	private static final String CLIENT_ID = "2200.abcd";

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

	private static final long T0 = 1_700_000_000L;

	private static final ObjectMapper MAPPER = new ObjectMapper();

	@Mock
	private AppConfiguration appConfiguration;

	@Mock
	private ErrorResponseFactory errorResponseFactory;

	@Mock
	private SubmitterIdentityService submitterIdentityService;

	@Mock
	private EvidenceDomainResolver evidenceDomainResolver;

	@Mock
	private ApplicationAuditLogger applicationAuditLogger;

	@Mock
	private HttpServletRequest httpServletRequest;

	@Mock
	private Logger log;

	private final TraceKeys traceKeys = TraceTestCrypto.traceKeys();

	private TraceTestHarness harness;

	private TraceRestWebServiceImpl impl;

	private int chainCounter;

	private TraceConfiguration traceConfiguration;

	private final Map<String, KeyPair> keys = new LinkedHashMap<>();

	@BeforeEach
	void setUp() {
		MockitoAnnotations.openMocks(this);

		harness = new TraceTestHarness();
		TraceLinkResolver resolver = new TraceLinkResolver(harness.traceStore(), traceKeys);
		TraceInvestigationService investigationService = new TraceInvestigationService(harness.traceStore(), traceKeys,
				resolver);
		TraceRetrievalService retrievalService = new TraceRetrievalService();
		setField(retrievalService, "traceStore", harness.traceStore());

		impl = new TraceRestWebServiceImpl();
		setField(impl, "log", log);
		setField(impl, "appConfiguration", appConfiguration);
		setField(impl, "errorResponseFactory", errorResponseFactory);
		setField(impl, "submitterIdentityService", submitterIdentityService);
		setField(impl, "evidenceDomainResolver", evidenceDomainResolver);
		setField(impl, "retrievalService", retrievalService);
		setField(impl, "investigationService", investigationService);
		setField(impl, "applicationAuditLogger", applicationAuditLogger);
		setField(impl, "traceKeys", traceKeys);

		impl.setClock(Clock.fixed(Instant.ofEpochSecond(T0 + 3600), ZoneOffset.UTC));
		traceConfiguration = new TraceConfiguration();
		traceConfiguration.setEnabled(true);
		lenient().when(appConfiguration.getTraceConfiguration()).thenReturn(traceConfiguration);
		lenient().when(submitterIdentityService.resolve(any())).thenReturn(
				new SubmitterIdentity(CLIENT_ID, true, Set.of(ApiAccessConstants.LOCK_TRACE_READ_ACCESS, ApiAccessConstants.LOCK_TRACE_INVESTIGATE_ACCESS)));
		lenient().when(errorResponseFactory.traceException(any(TraceErrorResponseType.class), anyString()))
				.thenAnswer(inv -> toWebApplicationException(inv.getArgument(0), inv.getArgument(1)));
		lenient().when(errorResponseFactory.traceException(any(TraceErrorResponseType.class), anyString(), any()))
				.thenAnswer(inv -> toWebApplicationException(inv.getArgument(0), inv.getArgument(1)));

		boundToDomain(DOMAIN);
		registerProducers(DOMAIN);
	}

	private static WebApplicationException toWebApplicationException(TraceErrorResponseType type, String reason) {
		Map<String, String> body = new LinkedHashMap<>();
		body.put("error", type.getParameter());
		body.put("reason", reason);
		return new WebApplicationException(Response.status(type.httpStatus()).entity(body).build());
	}

	private void boundToDomain(String domainId) {
		TraceRequestContext context = new TraceRequestContext(CLIENT_ID, domainId, List.of("*"), 5000L, "node-1");
		when(evidenceDomainResolver.resolve(any())).thenReturn(context);
	}

	// -- fixtures -----------------------------------------------------------------------------------

	private void registerProducers(String domain) {
		keys.put(domain + AUTH_PRODUCER, harness.registerKey(domain, AUTH_PRODUCER, "auth-key", Arrays.asList(
				TraceConstants.EVENT_KIND_AUTHENTICATION_EVENT, TraceConstants.EVENT_KIND_EXECUTION_STARTED)));
		keys.put(domain + PDP_PRODUCER, harness.registerKey(domain, PDP_PRODUCER, "pdp-key",
				Collections.singletonList(TraceConstants.EVENT_KIND_AUTHORIZATION_DECISION)));
		keys.put(domain + PEP_PRODUCER, harness.registerKey(domain, PEP_PRODUCER, "pep-key",
				Collections.singletonList(TraceConstants.EVENT_KIND_CAPABILITY_INVOKED)));
	}

	private static ObjectNode obj(String... pairs) {
		ObjectNode node = JsonNodeFactory.instance.objectNode();
		for (int i = 0; i < pairs.length; i += 2) {
			node.put(pairs[i], pairs[i + 1]);
		}
		return node;
	}

	private static com.fasterxml.jackson.databind.node.ArrayNode tokens() {
		com.fasterxml.jackson.databind.node.ArrayNode array = JsonNodeFactory.instance.arrayNode();
		array.add(obj("issuer", IDP, "token_type", "access_token", "jti", JTI));
		return array;
	}

	private TraceRecordBuilder onFreshChain(String domain, TraceRecordBuilder builder, String producer, String kid,
			String recordId, long signedAt) {
		String chain = "chain-" + (++chainCounter);
		harness.registerChain(domain, producer, "instance-1", chain);
		return builder.producer(producer).kid(kid).producerInstanceId("instance-1").producerChainId(chain).genesis()
				.signedAt(signedAt).recordId(recordId);
	}

	private void ingest(String domain, TraceRecordBuilder builder) {
		KeyPair key = keys.get(domain + builder.tree().get("producer").asText());
		assertTrue(harness.ingest(builder.sign(key.getPrivate()), harness.ctx(domain)).isAccepted());
	}

	private TraceRecordBuilder authentication(String domain, String recordId, long signedAt) {
		return onFreshChain(domain, TraceRecordBuilder.authenticationEvent(), AUTH_PRODUCER, "auth-key", recordId,
				signedAt).sessionId(SESSION).sessionIssuer(IDP);
	}

	private TraceRecordBuilder bootstrap(String domain, String recordId, String exec, long signedAt) {
		return onFreshChain(domain, TraceRecordBuilder.executionStarted(), AUTH_PRODUCER, "auth-key", recordId,
				signedAt).traceExecutionId(exec).executionAuthority(IDP).sessionId(SESSION).sessionIssuer(IDP)
				.withField(WORKLOAD, "trace", "subject", "workload_id")
				.withField(obj("issuer", IDP, "sub", PERSON_SUB), "trace", "subject", "human_sponsor")
				.withField(obj("issuer", IDP, "token_type", "access_token", "jti", JTI), "trace", "event", "bootstrap",
						"issued_token_ref");
	}

	private TraceRecordBuilder decision(String domain, String recordId, String exec, long signedAt) {
		return onFreshChain(domain, TraceRecordBuilder.authorizationDecision(), PDP_PRODUCER, "pdp-key", recordId,
				signedAt).withoutField("parent_record_ids").traceExecutionId(exec).executionAuthority(IDP)
				.withField(WORKLOAD, "trace", "subject", "workload_id").withField(tokens(), "trace", "event", "tokens")
				.withField(obj("action", "PublishReport", "resource_type", RESOURCE_TYPE, "outcome", "ALLOW"), "trace",
						"event", "decision");
	}

	private TraceRecordBuilder invocation(String domain, String recordId, String exec, long signedAt) {
		return onFreshChain(domain, TraceRecordBuilder.capabilityInvoked(), PEP_PRODUCER, "pep-key", recordId,
				signedAt).withoutField("parent_record_ids").traceExecutionId(exec).executionAuthority(IDP)
				.withField(WORKLOAD, "trace", "subject", "workload_id").withField(tokens(), "trace", "event", "tokens")
				.withField(obj("action", "PublishReport", "resource_type", RESOURCE_TYPE, "outcome", "SUCCESS"),
						"trace", "event", "invocation")
				.withField(obj("resource_type", RESOURCE_TYPE, "resource_id", RESOURCE_ID), "trace", "event", "target");
	}

	private final class Chain {

		final String auth = TraceRecordBuilder.freshRecordId();

		final String started = TraceRecordBuilder.freshRecordId();

		final String decision = TraceRecordBuilder.freshRecordId();

		final String invoked = TraceRecordBuilder.freshRecordId();

	}

	private Chain ingestFullChain(String domain, String exec, long signedAt) {
		Chain chain = new Chain();
		ingest(domain, authentication(domain, chain.auth, signedAt));
		ingest(domain, bootstrap(domain, chain.started, exec, signedAt).withParent(AUTH_PRODUCER, chain.auth,
				TraceConstants.RELATIONSHIP_AUTHENTICATED_BY));
		ingest(domain, decision(domain, chain.decision, exec, signedAt));
		ingest(domain, invocation(domain, chain.invoked, exec, signedAt).withParent(PDP_PRODUCER, chain.decision,
				TraceLinkResolver.RELATIONSHIP_AUTHORIZED));
		return chain;
	}

	private static String iso(long seconds) {
		return Instant.ofEpochSecond(seconds).toString();
	}

	private static String iso(long seconds, int nanos) {
		return Instant.ofEpochSecond(seconds, nanos).toString();
	}

	private Response executions(String from, String to, String cursor, int count) {
		return impl.investigateExecutions(IDP, PERSON_SUB, from, to, cursor, count);
	}

	private Response invocations(String from, String to, String cursor, int count) {
		return impl.investigateInvocations(RESOURCE_TYPE, RESOURCE_ID, from, to, cursor, count);
	}

	private TraceInvocationPageResponse invocationPage(Response response) {
		assertEquals(200, response.getStatus());
		return (TraceInvocationPageResponse) response.getEntity();
	}

	private TraceExecutionPageResponse executionPage(Response response) {
		assertEquals(200, response.getStatus());
		return (TraceExecutionPageResponse) response.getEntity();
	}

	private static String assertBadRequest(Runnable call, String expectedReason) {
		WebApplicationException ex = assertThrows(WebApplicationException.class, call::run);
		assertEquals(400, ex.getResponse().getStatus());
		@SuppressWarnings("unchecked")
		Map<String, String> body = (Map<String, String>) ex.getResponse().getEntity();
		assertEquals("invalid_request", body.get("error"));
		assertEquals(expectedReason, body.get("reason"));
		return body.get("reason");
	}

	private JsonNode json(Object dto) {
		return MAPPER.valueToTree(dto);
	}

	private static List<String> names(JsonNode node) {
		List<String> names = new ArrayList<>();
		node.fieldNames().forEachRemaining(names::add);
		return names;
	}

	// -- happy path ---------------------------------------------------------------------------------

	@Test
	void invocations_fullChain_returnsOneItemWithResolvedLinks() {
		Chain chain = ingestFullChain(DOMAIN, EXEC, T0);

		TraceInvocationPageResponse page = invocationPage(invocations(iso(T0 - 10), iso(T0 + 10), null, 100));

		assertEquals(1, page.getItems().size());
		assertNull(page.getNextCursor());
		TraceInvocationItemResponse item = page.getItems().get(0);
		assertEquals(PEP_PRODUCER, item.getInvocationRecord().getProducerId());
		assertEquals(chain.invoked, item.getInvocationRecord().getRecordId());
		assertEquals("2023-11-14T22:13:20.000Z", item.getInvokedAt());
		assertEquals("PublishReport", item.getAction());
		assertEquals("SUCCESS", item.getOutcome());
		assertEquals(WORKLOAD, item.getWorkloadId());
		assertEquals(EXEC, item.getTraceExecutionId());
		assertEquals(IDP, item.getExecutionAuthority());
		assertEquals(IDP, item.getInitiator().getIssuer());
		assertEquals(PERSON_SUB, item.getInitiator().getSub());
		assertEquals("resolved", item.getDecision().getStatus());
		assertNull(item.getDecision().getReason());
		assertEquals(chain.decision, item.getDecision().getRecord().getRecordId());
		assertEquals("resolved", item.getBootstrap().getStatus());
		assertEquals(chain.started, item.getBootstrap().getRecord().getRecordId());
		assertEquals("resolved", item.getAuthentication().getStatus());
		assertEquals(chain.auth, item.getAuthentication().getRecord().getRecordId());
		assertTrue(item.getFindings().isEmpty());
	}

	@Test
	void invocations_jsonFieldNames() {
		ingestFullChain(DOMAIN, EXEC, T0);

		JsonNode page = json(invocationPage(invocations(iso(T0 - 10), iso(T0 + 10), null, 100)));

		assertEquals(Arrays.asList("items"), names(page));
		JsonNode item = page.get("items").get(0);
		assertEquals(Arrays.asList("invocation_record", "invoked_at", "action", "outcome", "workload_id",
				"trace_execution_id", "execution_authority", "initiator", "decision", "bootstrap", "authentication",
				"findings"), names(item));
		assertEquals(Arrays.asList("producer_id", "record_id"), names(item.get("invocation_record")));
		assertEquals(Arrays.asList("issuer", "sub"), names(item.get("initiator")));
		assertEquals(Arrays.asList("status", "record"), names(item.get("decision")));
	}

	@Test
	void invocations_unresolvedLink_hasReasonFindingAndNoInitiator() {
		String invoked = TraceRecordBuilder.freshRecordId();
		ingest(DOMAIN, invocation(DOMAIN, invoked, EXEC, T0));

		JsonNode item = json(invocationPage(invocations(iso(T0 - 10), iso(T0 + 10), null, 100))).get("items").get(0);

		assertFalse(item.has("initiator"));
		assertEquals("pending", item.get("bootstrap").get("status").asText());
		assertEquals("record_not_received", item.get("bootstrap").get("reason").asText());
		assertTrue(item.get("findings").size() >= 1);
		JsonNode finding = item.get("findings").get(0);
		assertEquals(Arrays.asList("link", "status", "reason"), names(finding));
	}

	@Test
	void invocations_tokenMismatch_hasNoInitiatorKey() {
		Chain chain = new Chain();
		ingest(DOMAIN, authentication(DOMAIN, chain.auth, T0));
		ingest(DOMAIN, bootstrap(DOMAIN, chain.started, EXEC, T0).withParent(AUTH_PRODUCER, chain.auth,
				TraceConstants.RELATIONSHIP_AUTHENTICATED_BY));
		ObjectNode other = obj("issuer", IDP, "token_type", "access_token", "jti", "other-jti");
		com.fasterxml.jackson.databind.node.ArrayNode otherTokens = JsonNodeFactory.instance.arrayNode();
		otherTokens.add(other);
		ingest(DOMAIN, invocation(DOMAIN, chain.invoked, EXEC, T0).withField(otherTokens, "trace", "event", "tokens"));

		JsonNode item = json(invocationPage(invocations(iso(T0 - 10), iso(T0 + 10), null, 100))).get("items").get(0);

		assertEquals("conflict", item.get("bootstrap").get("status").asText());
		assertEquals("token_mismatch", item.get("bootstrap").get("reason").asText());
		assertFalse(item.has("initiator"));
		assertEquals("bootstrap", item.get("findings").get(item.get("findings").size() - 1).get("link").asText());
	}

	@Test
	void executions_fullChain_returnsOneItemWithResolvedLink() {
		Chain chain = ingestFullChain(DOMAIN, EXEC, T0);

		TraceExecutionPageResponse page = executionPage(executions(iso(T0 - 10), iso(T0 + 10), null, 100));

		assertEquals(1, page.getItems().size());
		assertNull(page.getNextCursor());
		JsonNode item = json(page).get("items").get(0);
		assertEquals(Arrays.asList("trace_execution_id", "execution_authority", "started_at", "workload_id",
				"session_id", "session_issuer", "bootstrap_record", "authentication"), names(item));
		assertEquals(EXEC, item.get("trace_execution_id").asText());
		assertEquals(IDP, item.get("execution_authority").asText());
		assertEquals("2023-11-14T22:13:20.000Z", item.get("started_at").asText());
		assertEquals(WORKLOAD, item.get("workload_id").asText());
		assertEquals(SESSION, item.get("session_id").asText());
		assertEquals(IDP, item.get("session_issuer").asText());
		assertEquals(chain.started, item.get("bootstrap_record").get("record_id").asText());
		assertEquals(AUTH_PRODUCER, item.get("bootstrap_record").get("producer_id").asText());
		assertEquals("resolved", item.get("authentication").get("status").asText());
		assertEquals(chain.auth, item.get("authentication").get("record").get("record_id").asText());
	}

	// -- evidence retention: removed/retention on the wire ---------------------------------------------

	private JsonNode onlyInvocationItem() {
		JsonNode items = json(invocationPage(invocations(iso(T0 - 10), iso(T0 + 10), null, 100))).get("items");
		assertEquals(1, items.size());
		return items.get(0);
	}

	@Test
	void invocations_removedBootstrapAndAuthentication_wireStatusNoInitiatorFindingsInOrder() {
		Chain chain = ingestFullChain(DOMAIN, EXEC, T0);
		harness.removeRecordContent(DOMAIN, chain.started, AUTH_PRODUCER);

		JsonNode item = onlyInvocationItem();

		assertFalse(item.has("initiator"));
		assertEquals("resolved", item.get("decision").get("status").asText());
		JsonNode bootstrap = item.get("bootstrap");
		assertEquals(Arrays.asList("status", "reason", "record"), names(bootstrap));
		assertEquals("removed", bootstrap.get("status").asText());
		assertEquals("retention", bootstrap.get("reason").asText());
		assertEquals(chain.started, bootstrap.get("record").get("record_id").asText());
		JsonNode authentication = item.get("authentication");
		assertEquals(Arrays.asList("status", "reason"), names(authentication));
		assertEquals("removed", authentication.get("status").asText());
		assertEquals("retention", authentication.get("reason").asText());
		JsonNode findings = item.get("findings");
		assertEquals(2, findings.size());
		assertEquals(Arrays.asList("link", "status", "reason"), names(findings.get(0)));
		assertEquals("bootstrap", findings.get(0).get("link").asText());
		assertEquals("removed", findings.get(0).get("status").asText());
		assertEquals("retention", findings.get(0).get("reason").asText());
		assertEquals("authentication", findings.get(1).get("link").asText());
		assertEquals("removed", findings.get(1).get("status").asText());
		assertEquals("retention", findings.get(1).get("reason").asText());
	}

	@Test
	void invocations_removedDecision_wireStatusWithRecordAndOneFinding() {
		Chain chain = ingestFullChain(DOMAIN, EXEC, T0);
		harness.removeRecordContent(DOMAIN, chain.decision, PDP_PRODUCER);

		JsonNode item = onlyInvocationItem();

		JsonNode decision = item.get("decision");
		assertEquals("removed", decision.get("status").asText());
		assertEquals("retention", decision.get("reason").asText());
		assertEquals(chain.decision, decision.get("record").get("record_id").asText());
		assertEquals(PDP_PRODUCER, decision.get("record").get("producer_id").asText());
		assertEquals("resolved", item.get("bootstrap").get("status").asText());
		assertEquals(PERSON_SUB, item.get("initiator").get("sub").asText());
		JsonNode findings = item.get("findings");
		assertEquals(1, findings.size());
		assertEquals("decision", findings.get(0).get("link").asText());
		assertEquals("removed", findings.get(0).get("status").asText());
		assertEquals("retention", findings.get(0).get("reason").asText());
	}

	@Test
	void invocations_removedAuthenticationOfLiveBootstrap_wireStatusWithRecord() {
		Chain chain = ingestFullChain(DOMAIN, EXEC, T0);
		harness.removeRecordContent(DOMAIN, chain.auth, AUTH_PRODUCER);

		JsonNode item = onlyInvocationItem();

		JsonNode authentication = item.get("authentication");
		assertEquals("removed", authentication.get("status").asText());
		assertEquals("retention", authentication.get("reason").asText());
		assertEquals(chain.auth, authentication.get("record").get("record_id").asText());
		assertEquals("resolved", item.get("bootstrap").get("status").asText());
		assertEquals(PERSON_SUB, item.get("initiator").get("sub").asText());
		assertEquals(1, item.get("findings").size());
		assertEquals("authentication", item.get("findings").get(0).get("link").asText());
	}

	@Test
	void invocations_neverReceivedBootstrapNextToRemovedAuthentication_staysPending() {
		Chain chain = new Chain();
		ingest(DOMAIN, authentication(DOMAIN, chain.auth, T0));
		harness.removeRecordContent(DOMAIN, chain.auth, AUTH_PRODUCER);
		ingest(DOMAIN, invocation(DOMAIN, chain.invoked, EXEC, T0));

		JsonNode item = onlyInvocationItem();

		assertEquals("pending", item.get("bootstrap").get("status").asText());
		assertEquals("record_not_received", item.get("bootstrap").get("reason").asText());
	}

	@Test
	void invocations_removedInvocation_isNotAnItem() {
		Chain chain = ingestFullChain(DOMAIN, EXEC, T0);
		harness.removeRecordContent(DOMAIN, chain.invoked, PEP_PRODUCER);

		JsonNode page = json(invocationPage(invocations(iso(T0 - 10), iso(T0 + 10), null, 100)));

		assertEquals(0, page.get("items").size());
	}

	@Test
	void executions_removedBootstrap_isNotAnItem() {
		Chain chain = ingestFullChain(DOMAIN, EXEC, T0);
		harness.removeRecordContent(DOMAIN, chain.started, AUTH_PRODUCER);

		TraceExecutionPageResponse page = executionPage(executions(iso(T0 - 10), iso(T0 + 10), null, 100));

		assertTrue(page.getItems().isEmpty());
	}

	@Test
	void executions_removedAuthentication_wireStatusWithRecord() {
		Chain chain = ingestFullChain(DOMAIN, EXEC, T0);
		harness.removeRecordContent(DOMAIN, chain.auth, AUTH_PRODUCER);

		JsonNode item = json(executionPage(executions(iso(T0 - 10), iso(T0 + 10), null, 100))).get("items").get(0);

		assertEquals("removed", item.get("authentication").get("status").asText());
		assertEquals("retention", item.get("authentication").get("reason").asText());
		assertEquals(chain.auth, item.get("authentication").get("record").get("record_id").asText());
	}

	@Test
	void executions_otherPerson_returnsNothing() {
		ingestFullChain(DOMAIN, EXEC, T0);

		TraceExecutionPageResponse page = executionPage(
				impl.investigateExecutions(IDP, "someone-else", iso(T0 - 10), iso(T0 + 10), null, 100));

		assertTrue(page.getItems().isEmpty());
		assertNull(page.getNextCursor());
	}

	// -- LOCK-T14: interval boundaries ----------------------------------------------------------------

	@Test
	void lockT14_recordAtExactlyFrom_isIncluded() {
		ingestFullChain(DOMAIN, EXEC, T0);

		assertEquals(1, invocationPage(invocations(iso(T0), iso(T0 + 5), null, 100)).getItems().size());
		assertEquals(1, executionPage(executions(iso(T0), iso(T0 + 5), null, 100)).getItems().size());
	}

	@Test
	void lockT14_recordAtExactlyTo_isExcluded() {
		ingestFullChain(DOMAIN, EXEC, T0);

		assertTrue(invocationPage(invocations(iso(T0 - 5), iso(T0), null, 100)).getItems().isEmpty());
		assertTrue(executionPage(executions(iso(T0 - 5), iso(T0), null, 100)).getItems().isEmpty());
	}

	@Test
	void lockT14_subSecondFrom_isRoundedUp() {
		ingestFullChain(DOMAIN, EXEC, T0);

		assertTrue(invocationPage(invocations(iso(T0, 1_000_000), iso(T0 + 5), null, 100)).getItems().isEmpty());
		assertTrue(executionPage(executions(iso(T0, 500_000_000), iso(T0 + 5), null, 100)).getItems().isEmpty());
		assertEquals(1,
				invocationPage(invocations(iso(T0 - 1, 500_000_000), iso(T0 + 5), null, 100)).getItems().size());
		assertEquals(1,
				executionPage(executions(iso(T0 - 1, 1_000_000), iso(T0 + 5), null, 100)).getItems().size());
	}

	@Test
	void lockT14_subSecondTo_isRoundedUp() {
		ingestFullChain(DOMAIN, EXEC, T0);

		assertEquals(1, invocationPage(invocations(iso(T0 - 5), iso(T0, 1_000_000), null, 100)).getItems().size());
		assertEquals(1, executionPage(executions(iso(T0 - 5), iso(T0, 999_000_000), null, 100)).getItems().size());
		assertTrue(invocationPage(invocations(iso(T0 - 5), iso(T0 - 1, 999_000_000), null, 100)).getItems().isEmpty());
	}

	@Test
	void lockT14_subMillisecondInterval_isAccepted() {
		ingestFullChain(DOMAIN, EXEC, T0);

		assertTrue(executionPage(executions(iso(T0, 100_000), iso(T0, 900_000), null, 100)).getItems().isEmpty());
		assertTrue(invocationPage(invocations(iso(T0, 100_000), iso(T0, 900_000), null, 100)).getItems().isEmpty());
		assertEquals(200, invocations(iso(T0, 100_000), iso(T0, 900_000), null, 100).getStatus());
	}

	@Test
	void lockT14_subMillisecondFrom_excludesRecordOfThatSecond() {
		ingestFullChain(DOMAIN, EXEC, T0);

		assertTrue(invocationPage(invocations(iso(T0, 100_000), iso(T0 + 5), null, 100)).getItems().isEmpty());
		assertTrue(executionPage(executions(iso(T0, 1), iso(T0 + 5), null, 100)).getItems().isEmpty());
		assertEquals(1, invocationPage(invocations(iso(T0), iso(T0 + 5), null, 100)).getItems().size());
	}

	@Test
	void lockT14_subMillisecondTo_includesRecordOfPreviousSecond() {
		ingestFullChain(DOMAIN, EXEC, T0);

		assertEquals(1, invocationPage(invocations(iso(T0 - 5), iso(T0, 100_000), null, 100)).getItems().size());
		assertEquals(1, executionPage(executions(iso(T0 - 5), iso(T0, 1), null, 100)).getItems().size());
	}

	@Test
	void lockT14_equalFractionalBounds_areInvalidInterval() {
		assertBadRequest(() -> executions(iso(T0, 100_000), iso(T0, 100_000), null, 100), "invalid:interval");
		assertBadRequest(() -> invocations(iso(T0, 900_000), iso(T0, 100_000), null, 100), "invalid:interval");
	}

	@Test
	void lockT14_offsetTimestamps_areConverted() {
		ingestFullChain(DOMAIN, EXEC, T0);
		String from = "2023-11-15T00:13:20+02:00";
		String to = "2023-11-15T00:13:21+02:00";

		assertEquals(1, invocationPage(invocations(from, to, null, 100)).getItems().size());
	}

	// -- 400 cases --------------------------------------------------------------------------------------

	@Test
	void badRequest_missingOrBlankRequiredParameters() {
		String from = iso(T0 - 10);
		String to = iso(T0 + 10);

		assertBadRequest(() -> impl.investigateExecutions(null, PERSON_SUB, from, to, null, 100), "missing:person_issuer");
		assertBadRequest(() -> impl.investigateExecutions(IDP, "  ", from, to, null, 100), "missing:person_sub");
		assertBadRequest(() -> impl.investigateExecutions(IDP, PERSON_SUB, null, to, null, 100), "missing:from");
		assertBadRequest(() -> impl.investigateExecutions(IDP, PERSON_SUB, from, "", null, 100), "missing:to");
		assertBadRequest(() -> impl.investigateInvocations(null, RESOURCE_ID, from, to, null, 100), "missing:resource_type");
		assertBadRequest(() -> impl.investigateInvocations(RESOURCE_TYPE, "", from, to, null, 100), "missing:resource_id");
		assertBadRequest(() -> impl.investigateInvocations(RESOURCE_TYPE, RESOURCE_ID, null, to, null, 100), "missing:from");
		assertBadRequest(() -> impl.investigateInvocations(RESOURCE_TYPE, RESOURCE_ID, from, " ", null, 100), "missing:to");
	}

	@Test
	void badRequest_timestampsNotRfc3339() {
		String ok = iso(T0);

		assertBadRequest(() -> executions("yesterday", ok, null, 100), "invalid:from");
		assertBadRequest(() -> executions(ok, "1700000000", null, 100), "invalid:to");
		assertBadRequest(() -> invocations("2023-11-14", ok, null, 100), "invalid:from");
		assertBadRequest(() -> invocations(ok, "2023-11-14T22:13:20", null, 100), "invalid:to");
	}

	@Test
	void badRequest_fromNotBeforeTo() {
		assertBadRequest(() -> executions(iso(T0), iso(T0), null, 100), "invalid:interval");
		assertBadRequest(() -> executions(iso(T0 + 1), iso(T0), null, 100), "invalid:interval");
		assertBadRequest(() -> invocations(iso(T0), iso(T0), null, 100), "invalid:interval");
		assertBadRequest(() -> invocations(iso(T0 + 1), iso(T0), null, 100), "invalid:interval");
	}

	@Test
	void badRequest_countOutOfRange() {
		String from = iso(T0 - 10);
		String to = iso(T0 + 10);

		for (int count : new int[] { 0, -1, 1001 }) {
			assertBadRequest(() -> executions(from, to, null, count), "count_out_of_range");
			assertBadRequest(() -> invocations(from, to, null, count), "count_out_of_range");
		}
		assertEquals(200, executions(from, to, null, 1).getStatus());
		assertEquals(200, invocations(from, to, null, 1000).getStatus());
	}

	@Test
	void badRequest_cursorNotDecodable() {
		String from = iso(T0 - 10);
		String to = iso(T0 + 10);
		String notNumber = Base64.getUrlEncoder().withoutPadding().encodeToString("abc".getBytes(StandardCharsets.UTF_8));
		String negative = Base64.getUrlEncoder().withoutPadding().encodeToString("-1".getBytes(StandardCharsets.UTF_8));
		String huge = Base64.getUrlEncoder().withoutPadding().encodeToString("2147483647".getBytes(StandardCharsets.UTF_8));

		String key = "a".repeat(64);
		java.util.function.Function<String, String> encode = text -> Base64.getUrlEncoder().withoutPadding()
				.encodeToString(text.getBytes(StandardCharsets.UTF_8));

		for (String cursor : new String[] { "!!!not-base64!!!", notNumber, negative, huge, encode.apply("v2:1:" + key),
				encode.apply("v1:abc:" + key), encode.apply("v1:-5:" + key), encode.apply("v1:5:" + key.substring(1)),
				encode.apply("v1:5:" + key.toUpperCase()), encode.apply("v1:5:" + key + ":x") }) {
			assertBadRequest(() -> executions(from, to, cursor, 10), "invalid:cursor");
			assertBadRequest(() -> invocations(from, to, cursor, 10), "invalid:cursor");
		}
	}

	// -- paging -----------------------------------------------------------------------------------------

	@Test
	void paging_invocations_followCursorToTheEnd() {
		List<String> ids = new ArrayList<>();
		for (int i = 0; i < 4; i++) {
			String id = TraceRecordBuilder.freshRecordId();
			ids.add(id);
			ingest(DOMAIN, invocation(DOMAIN, id, EXEC + i, T0 + i));
		}

		List<String> seen = new ArrayList<>();
		String cursor = null;
		int pages = 0;
		do {
			TraceInvocationPageResponse page = invocationPage(invocations(iso(T0), iso(T0 + 100), cursor, 1));
			assertEquals(1, page.getItems().size());
			seen.add(page.getItems().get(0).getInvocationRecord().getRecordId());
			cursor = page.getNextCursor();
			pages++;
			assertTrue(pages <= 4);
		} while (cursor != null);

		assertEquals(4, pages);
		assertEquals(ids, seen);
		assertEquals(4, new HashSet<>(seen).size());
	}

	@Test
	void paging_executions_countTwoOverThreeItems() {
		List<String> execs = new ArrayList<>();
		for (int i = 0; i < 3; i++) {
			execs.add(EXEC + i);
			ingest(DOMAIN, bootstrap(DOMAIN, TraceRecordBuilder.freshRecordId(), EXEC + i, T0 + i));
		}

		TraceExecutionPageResponse first = executionPage(executions(iso(T0), iso(T0 + 100), null, 2));
		assertEquals(2, first.getItems().size());
		assertNotNull(first.getNextCursor());
		TraceExecutionPageResponse second = executionPage(executions(iso(T0), iso(T0 + 100), first.getNextCursor(), 2));
		assertEquals(1, second.getItems().size());
		assertNull(second.getNextCursor());

		List<String> seen = Stream.concat(first.getItems().stream(), second.getItems().stream())
				.map(i -> i.getTraceExecutionId()).collect(Collectors.toList());
		assertEquals(execs, seen);
	}

	@Test
	void paging_exactMultipleOfCount_lastPageHasNoCursor() {
		for (int i = 0; i < 2; i++) {
			ingest(DOMAIN, invocation(DOMAIN, TraceRecordBuilder.freshRecordId(), EXEC + i, T0 + i));
		}

		TraceInvocationPageResponse first = invocationPage(invocations(iso(T0), iso(T0 + 100), null, 1));
		TraceInvocationPageResponse second = invocationPage(invocations(iso(T0), iso(T0 + 100), first.getNextCursor(), 1));

		assertNotNull(first.getNextCursor());
		assertNull(second.getNextCursor());
		assertEquals(1, second.getItems().size());
		assertTrue(invocationPage(invocations(iso(T0), iso(T0 + 100), null, 2)).getNextCursor() == null);
	}

	@Test
	void paging_cursorAfterTheLastRecord_returnsEmptyPage() {
		String id = TraceRecordBuilder.freshRecordId();
		ingest(DOMAIN, invocation(DOMAIN, id, EXEC, T0));
		String cursor = InvestigationCursor
				.encode(new IndexPosition(T0, traceKeys.recordKey(new RecordIdentity(DOMAIN, PEP_PRODUCER, id))));

		TraceInvocationPageResponse page = invocationPage(invocations(iso(T0), iso(T0 + 100), cursor, 10));

		assertTrue(page.getItems().isEmpty());
		assertNull(page.getNextCursor());
	}

	@Test
	void paging_oldOffsetCursor_isRejected() {
		ingest(DOMAIN, invocation(DOMAIN, TraceRecordBuilder.freshRecordId(), EXEC, T0));
		String offsetCursor = Base64.getUrlEncoder().withoutPadding().encodeToString("50".getBytes(StandardCharsets.UTF_8));

		assertBadRequest(() -> invocations(iso(T0), iso(T0 + 100), offsetCursor, 10), "invalid:cursor");
		assertBadRequest(() -> executions(iso(T0), iso(T0 + 100), offsetCursor, 10), "invalid:cursor");
	}

	private List<String> invocationRecordKeysOrdered(List<String> ids) {
		return ids.stream().map(id -> new RecordIdentity(DOMAIN, PEP_PRODUCER, id))
				.sorted(java.util.Comparator.comparing(traceKeys::recordKey)).map(RecordIdentity::getRecordId)
				.collect(Collectors.toList());
	}

	@Test
	void paging_invocationsWithTiesAcrossPageBoundaries_noDuplicatesNoGaps() {
		List<String> ids = new ArrayList<>();
		for (int i = 0; i < 5; i++) {
			String id = TraceRecordBuilder.freshRecordId();
			ids.add(id);
			ingest(DOMAIN, invocation(DOMAIN, id, EXEC + i, T0 + 1));
		}

		List<String> seen = new ArrayList<>();
		List<Integer> sizes = new ArrayList<>();
		String cursor = null;
		TraceInvocationPageResponse page;
		do {
			page = invocationPage(invocations(iso(T0), iso(T0 + 100), cursor, 2));
			sizes.add(page.getItems().size());
			page.getItems().forEach(item -> seen.add(item.getInvocationRecord().getRecordId()));
			cursor = page.getNextCursor();
			assertTrue(sizes.size() <= 3);
		} while (cursor != null);

		assertEquals(Arrays.asList(2, 2, 1), sizes);
		assertNull(page.getNextCursor());
		assertEquals(5, new HashSet<>(seen).size());
		assertEquals(invocationRecordKeysOrdered(ids), seen);
	}

	@Test
	void paging_executionsWithTiesAcrossPageBoundaries_noDuplicatesNoGaps() {
		List<String> execs = new ArrayList<>();
		for (int i = 0; i < 5; i++) {
			execs.add(EXEC + i);
			ingest(DOMAIN, bootstrap(DOMAIN, TraceRecordBuilder.freshRecordId(), EXEC + i, T0 + (i < 3 ? 1 : 2)));
		}

		List<String> seen = new ArrayList<>();
		String cursor = null;
		int pages = 0;
		TraceExecutionPageResponse page;
		do {
			page = executionPage(executions(iso(T0), iso(T0 + 100), cursor, 2));
			page.getItems().forEach(item -> seen.add(item.getTraceExecutionId()));
			cursor = page.getNextCursor();
			pages++;
			assertTrue(pages <= 3);
		} while (cursor != null);

		assertEquals(3, pages);
		assertEquals(5, new HashSet<>(seen).size());
		assertEquals(new HashSet<>(execs), new HashSet<>(seen));
		assertEquals(1, page.getItems().size());
	}

	@Test
	void paging_recordIngestedBeforeCursor_isNotShownAndDoesNotShiftLaterPages() {
		List<String> ids = new ArrayList<>();
		for (int i = 0; i < 5; i++) {
			String id = TraceRecordBuilder.freshRecordId();
			ids.add(id);
			ingest(DOMAIN, invocation(DOMAIN, id, EXEC + i, T0 + 10));
		}
		List<String> ordered = invocationRecordKeysOrdered(ids);

		TraceInvocationPageResponse first = invocationPage(invocations(iso(T0), iso(T0 + 100), null, 2));
		String early = TraceRecordBuilder.freshRecordId();
		ingest(DOMAIN, invocation(DOMAIN, early, EXEC + "early", T0 + 1));

		List<String> rest = new ArrayList<>();
		String cursor = first.getNextCursor();
		while (cursor != null) {
			TraceInvocationPageResponse page = invocationPage(invocations(iso(T0), iso(T0 + 100), cursor, 2));
			page.getItems().forEach(item -> rest.add(item.getInvocationRecord().getRecordId()));
			cursor = page.getNextCursor();
		}

		assertEquals(ordered.subList(0, 2), first.getItems().stream()
				.map(item -> item.getInvocationRecord().getRecordId()).collect(Collectors.toList()));
		assertEquals(ordered.subList(2, 5), rest);
		assertFalse(rest.contains(early));
	}

	@Test
	void paging_recordIngestedAfterCursor_appearsOnLaterPage() {
		for (int i = 0; i < 2; i++) {
			ingest(DOMAIN, invocation(DOMAIN, TraceRecordBuilder.freshRecordId(), EXEC + i, T0 + 10));
		}
		TraceInvocationPageResponse first = invocationPage(invocations(iso(T0), iso(T0 + 100), null, 1));
		String late = TraceRecordBuilder.freshRecordId();
		ingest(DOMAIN, invocation(DOMAIN, late, EXEC + "late", T0 + 50));

		List<String> rest = new ArrayList<>();
		String cursor = first.getNextCursor();
		assertNotNull(cursor);
		while (cursor != null) {
			TraceInvocationPageResponse page = invocationPage(invocations(iso(T0), iso(T0 + 100), cursor, 1));
			page.getItems().forEach(item -> rest.add(item.getInvocationRecord().getRecordId()));
			cursor = page.getNextCursor();
		}

		assertEquals(2, rest.size());
		assertEquals(late, rest.get(1));
	}

	// -- domain isolation (LOCK-28) ----------------------------------------------------------------------

	@Test
	void domainIsolation_clientOfAnotherDomain_getsEmptyItems() {
		ingestFullChain(DOMAIN, EXEC, T0);
		boundToDomain(OTHER_DOMAIN);

		TraceInvocationPageResponse invocationPage = invocationPage(invocations(iso(T0 - 10), iso(T0 + 10), null, 100));
		TraceExecutionPageResponse executionPage = executionPage(executions(iso(T0 - 10), iso(T0 + 10), null, 100));

		assertTrue(invocationPage.getItems().isEmpty());
		assertNull(invocationPage.getNextCursor());
		assertTrue(executionPage.getItems().isEmpty());
		verify(applicationAuditLogger, times(2)).log(any(), eq(true));
	}

	@Test
	void domainIsolation_recordsOfBothDomains_areSeparated() {
		registerProducers(OTHER_DOMAIN);
		ingestFullChain(DOMAIN, EXEC, T0);
		ingestFullChain(OTHER_DOMAIN, "other-exec", T0);

		boundToDomain(OTHER_DOMAIN);
		TraceInvocationPageResponse page = invocationPage(invocations(iso(T0 - 10), iso(T0 + 10), null, 100));

		assertEquals(1, page.getItems().size());
		assertEquals("other-exec", page.getItems().get(0).getTraceExecutionId());
	}

	@Test
	void existingExecutionEndpoint_stillAnswers() {
		ingestFullChain(DOMAIN, EXEC, T0);

		Response response = impl.getExecution(EXEC, IDP, 0, 100);

		assertEquals(200, response.getStatus());
		assertFalse(((io.jans.lock.model.trace.api.TraceExecutionResponse) response.getEntity()).getRecords().isEmpty());
	}

	// -- LOCK-T15: protection metadata -------------------------------------------------------------------

	private static final List<String> NEW_METHODS = Arrays.asList("investigateExecutions", "investigateInvocations");

	private static Method method(String name) {
		return Arrays.stream(TraceRestWebService.class.getMethods()).filter(m -> m.getName().equals(name)).findFirst()
				.orElseThrow(() -> new AssertionError("no method " + name));
	}

	@Test
	void lockT15_newMethodsRequireOnlyTheInvestigateScope() {
		assertEquals("https://jans.io/oauth/lock/trace.investigate", ApiAccessConstants.LOCK_TRACE_INVESTIGATE_ACCESS);
		for (String name : NEW_METHODS) {
			ProtectedApi protectedApi = method(name).getAnnotation(ProtectedApi.class);
			assertNotNull(protectedApi, name);
			assertEquals(Arrays.asList(ApiAccessConstants.LOCK_TRACE_INVESTIGATE_ACCESS),
					Arrays.asList(protectedApi.scopes()), name);
			assertFalse(Arrays.asList(protectedApi.scopes()).contains(ApiAccessConstants.LOCK_TRACE_READ_ACCESS));
		}
	}

	@Test
	void lockT15_bothMethodsUseTheInvestigateCedarId() {
		for (String name : NEW_METHODS) {
			assertEquals("lock_audit_trace_investigate", method(name).getAnnotation(ProtectedCedarlingApi.class).id(),
					name);
		}
	}

	@Test
	void lockT15_cedarIdsHaveMatchingPolicyRequiringInvestigateScope() throws IOException {
		Path dir = Path.of("src/main/policy_store/policies/trace");
		Map<String, String> policyById = new LinkedHashMap<>();
		try (Stream<Path> files = Files.list(dir)) {
			for (Path file : files.filter(f -> f.toString().endsWith(".cedar")).collect(Collectors.toList())) {
				String text = Files.readString(file);
				java.util.regex.Matcher matcher = java.util.regex.Pattern.compile("@id\\(\"([^\"]+)\"\\)").matcher(text);
				while (matcher.find()) {
					policyById.put(matcher.group(1), text);
				}
			}
		}

		Set<String> ids = new HashSet<>();
		for (String name : NEW_METHODS) {
			ProtectedCedarlingApi cedar = method(name).getAnnotation(ProtectedCedarlingApi.class);
			assertNotNull(cedar, name);
			ids.add(cedar.id());
			String policy = policyById.get(cedar.id());
			assertNotNull(policy, "no policy for " + cedar.id());
			assertTrue(policy.contains("resource == Jans::HTTP_Request::\"" + cedar.id() + "\""));
			assertTrue(policy.contains("scope.contains(\"" + ApiAccessConstants.LOCK_TRACE_INVESTIGATE_ACCESS + "\")"));
			assertFalse(policy.contains(ApiAccessConstants.LOCK_TRACE_READ_ACCESS));
			assertFalse(policyById.get("lock_audit_trace_execution_read")
					.contains(ApiAccessConstants.LOCK_TRACE_INVESTIGATE_ACCESS));
		}
		assertFalse(ids.contains("lock_audit_trace_execution_read"));
		assertFalse(ids.contains("lock_audit_trace_record_read"));
	}

	@Test
	void lockT15_existingGetExecutionKeepsItsProtection() {
		assertEquals(Arrays.asList(ApiAccessConstants.LOCK_TRACE_READ_ACCESS),
				Arrays.asList(method("getExecution").getAnnotation(ProtectedApi.class).scopes()));
		assertEquals("lock_audit_trace_execution_read",
				method("getExecution").getAnnotation(ProtectedCedarlingApi.class).id());
	}

	// -- LOCK-T16: audit ---------------------------------------------------------------------------------

	@Test
	void lockT16_oneAuditEntryPerCall_andLogLineWithoutResultContent() {
		Chain chain = ingestFullChain(DOMAIN, EXEC, T0);

		invocations(iso(T0 - 10), iso(T0 + 10), null, 100);
		executions(iso(T0 - 10), iso(T0 + 10), null, 100);

		ArgumentCaptor<AuditLogEntry> entries = ArgumentCaptor.forClass(AuditLogEntry.class);
		verify(applicationAuditLogger, times(2)).log(entries.capture(), eq(true));
		for (AuditLogEntry entry : entries.getAllValues()) {
			assertEquals(AuditActionType.TRACE_INVESTIGATE, entry.getAction());
		}

		List<String> lines = Mockito.mockingDetails(log).getInvocations().stream()
				.filter(inv -> inv.getMethod().getName().equals("info"))
				.map(inv -> Arrays.stream(inv.getRawArguments()).flatMap(arg -> arg instanceof Object[] ? Arrays.stream((Object[]) arg) : Stream.of(arg))
						.map(String::valueOf).collect(Collectors.joining(" | ")))
				.collect(Collectors.toList());
		assertEquals(2, lines.size());

		assertTrue(lines.get(0).contains("investigateInvocations"));
		assertTrue(lines.get(1).contains("investigateExecutions"));
		for (String line : lines) {
			assertTrue(line.contains(CLIENT_ID));
			assertTrue(line.contains("resultCount"));
			assertTrue(line.endsWith("| 1"), line);
			for (String content : Arrays.asList(chain.invoked, chain.started, chain.auth, chain.decision, WORKLOAD,
					"PublishReport", "SUCCESS")) {
				assertFalse(line.contains(content), "line leaks " + content + ": " + line);
			}
		}
	}

	@Test
	void lockT16_rejectedCall_isAuditedOnceAsFailure() {
		assertBadRequest(() -> invocations(null, null, null, 100), "missing:from");

		verify(applicationAuditLogger, times(1)).log(any(), eq(false));
		assertEquals(1, Mockito.mockingDetails(log).getInvocations().stream().filter(inv -> inv.getMethod().getName().equals("info")).count());
	}

	@Test
	void lockT24_rejectedCall_isAuditedAsInvestigateAndLogsClientId() {
		assertBadRequest(() -> invocations(null, null, null, 100), "missing:from");
		assertBadRequest(() -> executions(null, null, null, 100), "missing:from");

		ArgumentCaptor<AuditLogEntry> entries = ArgumentCaptor.forClass(AuditLogEntry.class);
		verify(applicationAuditLogger, times(2)).log(entries.capture(), eq(false));
		for (AuditLogEntry entry : entries.getAllValues()) {
			assertEquals(AuditActionType.TRACE_INVESTIGATE, entry.getAction());
		}

		List<String> lines = infoLines();
		assertEquals(2, lines.size());
		for (String line : lines) {
			assertTrue(line.contains("clientId: {}"), line);
			assertTrue(line.contains(CLIENT_ID), line);
		}
	}

	@Test
	void lockT311_everyInvestigationEndpointResolvesIdentityOnce() {
		ingestFullChain(DOMAIN, EXEC, T0);

		invocations(iso(T0 - 10), iso(T0 + 10), null, 100);
		verify(submitterIdentityService, times(1)).resolve(any());
		org.mockito.Mockito.clearInvocations(submitterIdentityService);

		executions(iso(T0 - 10), iso(T0 + 10), null, 100);
		verify(submitterIdentityService, times(1)).resolve(any());
	}

	@Test
	void lockT311_unboundClient_resolvesIdentityOnce() {
		when(submitterIdentityService.resolve(any()))
				.thenThrow(new TraceValidationException(TraceErrorResponseType.CLIENT_NOT_BOUND, "no_authenticated_client"));

		assertThrows(WebApplicationException.class, () -> invocations(iso(T0 - 10), iso(T0 + 10), null, 100));

		verify(submitterIdentityService, times(1)).resolve(any());
	}

	@Test
	void lockT24_unboundClientWithBadParameters_stillGetsBadRequest_andNoClientIdIsLogged() {
		when(submitterIdentityService.resolve(any()))
				.thenThrow(new TraceValidationException(TraceErrorResponseType.CLIENT_NOT_BOUND, "no_authenticated_client"));

		assertBadRequest(() -> invocations(null, null, null, 100), "missing:from");
		WebApplicationException ex = assertThrows(WebApplicationException.class,
				() -> invocations(iso(T0 - 10), iso(T0 + 10), null, 100));
		assertEquals(TraceErrorResponseType.CLIENT_NOT_BOUND.getParameter(),
				((Map<?, ?>) ex.getResponse().getEntity()).get("error"));
		assertFalse(infoLines().get(0).contains(CLIENT_ID));
	}

	@Test
	void lockT24_auditEntryDoesNotCarryResultContent() throws Exception {
		Chain chain = ingestFullChain(DOMAIN, EXEC, T0);

		TraceInvocationPageResponse invocationPage = invocationPage(invocations(iso(T0 - 10), iso(T0 + 10), null, 100));
		TraceExecutionPageResponse executionPage = executionPage(executions(iso(T0 - 10), iso(T0 + 10), null, 100));
		assertEquals(1, invocationPage.getItems().size());
		assertEquals(1, executionPage.getItems().size());
		assertBadRequest(() -> invocations(null, null, null, 100), "missing:from");

		ArgumentCaptor<AuditLogEntry> entries = ArgumentCaptor.forClass(AuditLogEntry.class);
		verify(applicationAuditLogger, times(3)).log(entries.capture(), anyBoolean());
		for (AuditLogEntry entry : entries.getAllValues()) {
			String content = new ObjectMapper().writeValueAsString(entry);
			for (String leaked : Arrays.asList(chain.invoked, chain.started, chain.auth, chain.decision, WORKLOAD,
					"PublishReport", "SUCCESS", PERSON_SUB)) {
				assertFalse(content.contains(leaked), "audit entry leaks " + leaked + ": " + content);
			}
		}
	}

	@Test
	void lockT16_executionsAuditEntry_carriesParametersAndResultCount_withPseudonymOfPerson() {
		ingestFullChain(DOMAIN, EXEC, T0);
		String from = iso(T0 - 10);
		String to = iso(T0 + 10);

		executions(from, to, null, 25);

		AuditLogEntry entry = captureSingleEntry(true);
		Map<String, Object> details = entry.getDetails();
		assertEquals(CLIENT_ID, details.get("client_id"));
		assertEquals("investigateExecutions", details.get("endpoint"));
		assertEquals(IDP, details.get("person_issuer"));
		assertEquals(traceKeys.humanSubjectKey(DOMAIN, IDP, PERSON_SUB), details.get("person_sub_pseudonym"));
		assertEquals(from, details.get("from"));
		assertEquals(to, details.get("to"));
		assertEquals(25, details.get("count"));
		assertEquals(1, details.get("result_count"));
		assertFalse(details.containsKey("resource_type"));
		assertFalse(details.containsKey("resource_id"));
		assertFalse(details.containsKey("person_sub"));
		assertFalse(details.values().contains(PERSON_SUB));
	}

	@Test
	void lockT16_invocationsAuditEntry_carriesResourceAndResultCount_withoutPersonFields() {
		ingestFullChain(DOMAIN, EXEC, T0);
		String from = iso(T0 - 10);
		String to = iso(T0 + 10);

		invocations(from, to, null, 100);

		Map<String, Object> details = captureSingleEntry(true).getDetails();
		assertEquals(CLIENT_ID, details.get("client_id"));
		assertEquals("investigateInvocations", details.get("endpoint"));
		assertEquals(RESOURCE_TYPE, details.get("resource_type"));
		assertEquals(RESOURCE_ID, details.get("resource_id"));
		assertEquals(from, details.get("from"));
		assertEquals(to, details.get("to"));
		assertEquals(100, details.get("count"));
		assertEquals(1, details.get("result_count"));
		assertFalse(details.containsKey("person_issuer"));
		assertFalse(details.containsKey("person_sub_pseudonym"));
	}

	@Test
	void lockT16_auditPseudonym_isStablePerPerson_andFollowsTheEvidenceDomain() {
		executions(iso(T0 - 10), iso(T0 + 10), null, 100);
		executions(iso(T0 - 10), iso(T0 + 10), null, 100);
		boundToDomain(OTHER_DOMAIN);
		executions(iso(T0 - 10), iso(T0 + 10), null, 100);
		impl.investigateExecutions(IDP, "someone-else", iso(T0 - 10), iso(T0 + 10), null, 100);

		ArgumentCaptor<AuditLogEntry> entries = ArgumentCaptor.forClass(AuditLogEntry.class);
		verify(applicationAuditLogger, times(4)).log(entries.capture(), eq(true));
		List<Object> pseudonyms = entries.getAllValues().stream().map(e -> e.getDetails().get("person_sub_pseudonym"))
				.collect(Collectors.toList());
		assertEquals(pseudonyms.get(0), pseudonyms.get(1));
		assertEquals(traceKeys.humanSubjectKey(OTHER_DOMAIN, IDP, PERSON_SUB), pseudonyms.get(2));
		assertEquals(traceKeys.humanSubjectKey(OTHER_DOMAIN, IDP, "someone-else"), pseudonyms.get(3));
		assertEquals(3, new HashSet<>(pseudonyms).size());
	}

	@Test
	void lockT16_rawPersonSub_appearsInNeitherLogLineNorAuditEntry() throws Exception {
		ingestFullChain(DOMAIN, EXEC, T0);

		executions(iso(T0 - 10), iso(T0 + 10), null, 100);

		List<String> lines = infoLines();
		assertEquals(1, lines.size());
		assertFalse(lines.get(0).contains(PERSON_SUB), lines.get(0));
		assertTrue(lines.get(0).contains(traceKeys.humanSubjectKey(DOMAIN, IDP, PERSON_SUB)), lines.get(0));
		assertTrue(lines.get(0).contains("person_sub_pseudonym"), lines.get(0));
		assertFalse(new ObjectMapper().writeValueAsString(captureSingleEntry(true)).contains(PERSON_SUB));
	}

	@Test
	void lockT16_failedCallAfterDomainResolved_isAuditedAsFailureWithPseudonymAndWithoutResultCount() {
		TraceInvestigationService failing = Mockito.mock(TraceInvestigationService.class);
		when(failing.findExecutionsByInitiator(anyString(), anyString(), anyString(), Mockito.anyLong(),
				Mockito.anyLong(), any(), Mockito.anyInt()))
				.thenThrow(new TraceValidationException(TraceErrorResponseType.INVALID_REQUEST, "boom"));
		setField(impl, "investigationService", failing);

		assertBadRequest(() -> executions(iso(T0 - 10), iso(T0 + 10), null, 100), "boom");

		Map<String, Object> details = captureSingleEntry(false).getDetails();
		assertEquals(CLIENT_ID, details.get("client_id"));
		assertEquals(traceKeys.humanSubjectKey(DOMAIN, IDP, PERSON_SUB), details.get("person_sub_pseudonym"));
		assertFalse(details.containsKey("result_count"));
		assertFalse(infoLines().get(0).contains(PERSON_SUB));
	}

	@Test
	void lockT16_failedCallBeforeDomainIsKnown_isAuditedWithoutPseudonymAndWithoutRawSub() throws Exception {
		assertBadRequest(() -> executions(null, null, null, 100), "missing:from");

		AuditLogEntry entry = captureSingleEntry(false);
		Map<String, Object> details = entry.getDetails();
		assertEquals(CLIENT_ID, details.get("client_id"));
		assertEquals("investigateExecutions", details.get("endpoint"));
		assertEquals(IDP, details.get("person_issuer"));
		assertFalse(details.containsKey("person_sub_pseudonym"));
		assertFalse(details.containsKey("result_count"));
		assertFalse(new ObjectMapper().writeValueAsString(entry).contains(PERSON_SUB));
		assertFalse(infoLines().get(0).contains(PERSON_SUB));
	}

	private AuditLogEntry captureSingleEntry(boolean success) {
		ArgumentCaptor<AuditLogEntry> entries = ArgumentCaptor.forClass(AuditLogEntry.class);
		verify(applicationAuditLogger, times(1)).log(entries.capture(), eq(success));
		return entries.getValue();
	}

	private List<String> infoLines() {
		return Mockito.mockingDetails(log).getInvocations().stream()
				.filter(inv -> inv.getMethod().getName().equals("info"))
				.map(inv -> Arrays.stream(inv.getRawArguments())
						.flatMap(arg -> arg instanceof Object[] ? Arrays.stream((Object[]) arg) : Stream.of(arg))
						.map(String::valueOf).collect(Collectors.joining(" | ")))
				.collect(Collectors.toList());
	}

	// -- search retention and maximum page size ---------------------------------------------------

	private static final long DAY = 86400L;

	@Test
	void retention_recordOlderThanRetention_isNotReturnedInsideRequestedRange() {
		long now = T0 + 3600;
		ingestFullChain(DOMAIN, "T-old", now - 91 * DAY);
		Chain recent = ingestFullChain(DOMAIN, "T-new", now - 89 * DAY);

		TraceInvocationPageResponse page = invocationPage(invocations(iso(now - 200 * DAY), iso(now), null, 100));

		assertEquals(1, page.getItems().size());
		assertEquals(recent.invoked, page.getItems().get(0).getInvocationRecord().getRecordId());
		assertEquals(1, executionPage(executions(iso(now - 200 * DAY), iso(now), null, 100)).getItems().size());
	}

	@Test
	void retention_recordJustInsideRetention_isReturned() {
		long now = T0 + 3600;
		Chain chain = ingestFullChain(DOMAIN, EXEC, now - 90 * DAY);

		TraceInvocationPageResponse page = invocationPage(invocations(iso(now - 200 * DAY), iso(now), null, 100));

		assertEquals(1, page.getItems().size());
		assertEquals(chain.invoked, page.getItems().get(0).getInvocationRecord().getRecordId());
	}

	@Test
	void retention_wholePeriodOlderThanRetention_returnsEmptyItems() {
		long now = T0 + 3600;
		ingestFullChain(DOMAIN, EXEC, now - 95 * DAY);

		TraceInvocationPageResponse invPage = invocationPage(invocations(iso(now - 100 * DAY), iso(now - 91 * DAY), null, 100));
		TraceExecutionPageResponse execPage = executionPage(executions(iso(now - 100 * DAY), iso(now - 91 * DAY), null, 100));

		assertTrue(invPage.getItems().isEmpty());
		assertNull(invPage.getNextCursor());
		assertTrue(execPage.getItems().isEmpty());
		assertNull(execPage.getNextCursor());
	}

	@Test
	void retention_customOneDay_isHonored() {
		long now = T0 + 3600;
		traceConfiguration.setInvestigationSearchRetentionDays(1);
		ingestFullChain(DOMAIN, "T-old", now - 2 * DAY);
		Chain recent = ingestFullChain(DOMAIN, "T-new", now - 3600);

		TraceInvocationPageResponse page = invocationPage(invocations(iso(now - 10 * DAY), iso(now), null, 100));

		assertEquals(1, page.getItems().size());
		assertEquals(recent.invoked, page.getItems().get(0).getInvocationRecord().getRecordId());
	}

	@Test
	void retention_linkedRecordsOlderThanRetention_stillResolved() {
		long now = T0 + 3600;
		Chain chain = new Chain();
		ingest(DOMAIN, authentication(DOMAIN, chain.auth, now - 120 * DAY));
		ingest(DOMAIN, bootstrap(DOMAIN, chain.started, EXEC, now - 120 * DAY).withParent(AUTH_PRODUCER, chain.auth,
				TraceConstants.RELATIONSHIP_AUTHENTICATED_BY));
		ingest(DOMAIN, decision(DOMAIN, chain.decision, EXEC, now - 120 * DAY));
		ingest(DOMAIN, invocation(DOMAIN, chain.invoked, EXEC, now - DAY).withParent(PDP_PRODUCER, chain.decision,
				TraceLinkResolver.RELATIONSHIP_AUTHORIZED));

		TraceInvocationPageResponse page = invocationPage(invocations(iso(now - 200 * DAY), iso(now), null, 100));

		assertEquals(1, page.getItems().size());
		assertEquals("resolved", page.getItems().get(0).getDecision().getStatus());
		assertEquals("resolved", page.getItems().get(0).getBootstrap().getStatus());
	}

	@Test
	void retention_paging_worksWithClampedLowerBound() {
		long now = T0 + 3600;
		ingestFullChain(DOMAIN, "T-old", now - 95 * DAY);
		for (int i = 0; i < 3; i++) {
			ingestFullChain(DOMAIN, "T-" + i, now - 10 * DAY + i);
		}

		List<String> seen = new ArrayList<>();
		String cursor = null;
		int pages = 0;
		do {
			TraceInvocationPageResponse page = invocationPage(invocations(iso(now - 200 * DAY), iso(now), cursor, 2));
			page.getItems().forEach(item -> seen.add(item.getInvocationRecord().getRecordId()));
			cursor = page.getNextCursor();
			pages++;
		} while (cursor != null && pages < 5);

		assertEquals(3, seen.size());
		assertEquals(3, new HashSet<>(seen).size());
		assertEquals(2, pages);
	}

	@Test
	void maxPageSize_countAboveConfiguredMax_isRejected() {
		traceConfiguration.setInvestigationMaxPageSize(50);
		String from = iso(T0 - 10);
		String to = iso(T0 + 10);

		assertBadRequest(() -> executions(from, to, null, 51), "count_out_of_range");
		assertBadRequest(() -> invocations(from, to, null, 51), "count_out_of_range");
	}

	@Test
	void maxPageSize_countEqualToConfiguredMax_isAccepted() {
		traceConfiguration.setInvestigationMaxPageSize(50);

		assertEquals(200, executions(iso(T0 - 10), iso(T0 + 10), null, 50).getStatus());
		assertEquals(200, invocations(iso(T0 - 10), iso(T0 + 10), null, 50).getStatus());
	}

	@Test
	void maxPageSize_defaultCountIsClampedToMaxBelowHundred() {
		traceConfiguration.setInvestigationMaxPageSize(2);
		for (int i = 0; i < 3; i++) {
			ingestFullChain(DOMAIN, "T-" + i, T0 + i);
		}

		TraceInvocationPageResponse page = invocationPage(invocations(iso(T0 - 10), iso(T0 + 10), null, 100));

		assertEquals(2, page.getItems().size());
		assertNotNull(page.getNextCursor());
	}

	@Test
	void maxPageSize_configuredAboveThousand_staysCappedAtThousand() {
		traceConfiguration.setInvestigationMaxPageSize(5000);

		assertBadRequest(() -> executions(iso(T0 - 10), iso(T0 + 10), null, 1001), "count_out_of_range");
		assertEquals(200, executions(iso(T0 - 10), iso(T0 + 10), null, 1000).getStatus());
	}

}
