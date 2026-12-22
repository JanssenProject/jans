/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.net.http.HttpResponse;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import com.fasterxml.jackson.databind.JsonNode;

import io.jans.lock.client.trace.TraceRecords;
import io.jans.lock.client.trace.TraceRecords.TokenRef;
import io.jans.lock.client.trace.TraceSigningKey;

/**
 * End-to-end exercise of the MVP+1 investigation read path and of the key limit (LOCK-33, LOCK-T18)
 * against a deployed Lock Server, on whichever database it runs (PostgreSQL or MySQL). Skips itself
 * unless a real server and a TRACE client are configured ({@link #hasTraceClient()}); the client needs
 * {@code trace.admin}, {@code trace.write}, {@code trace.readonly} and {@code trace.investigate}.
 *
 * <p>What reaches the database:
 * <ul>
 * <li>{@code GET /executions} reads {@code jansTraceIdxKeys} by the initiator key, and
 * {@code GET /invocations} by the resource key; both go through the jans-orm multi-valued filter;</li>
 * <li>the links of one {@code /invocations} page read the bootstrap records of all its executions with
 * {@code TraceStore.findRecordsByExecutionsAndKind}, in chunks of 50 executions;</li>
 * <li>each ingested record writes its {@code jansTraceTokenKeys} (at most 64 keys) and its
 * {@code jansTraceIdxKeys}. No REST endpoint looks records up by token key or by session key, so
 * those two lookups cannot be exercised from a client.</li>
 * </ul>
 *
 * <p>Every test registers its own chain and builds its own executions, persons and resources from random
 * identifiers, so the tests do not depend on each other, on their order or on records left by earlier runs.
 * One producer key, authorized for all event kinds, is registered once per run.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TraceInvestigationEndToEndTest extends BaseTraceStandTest {

	private static final String RESTRICT_IDENTITY_PROPERTY = "lock.test.restrictHumanIdentity";

	private static final String RUN_ID = uid();

	private static final String ISSUER = "https://auth.example.org";

	private static final String TOKEN_ISSUER = "https://accounts.example.org";

	private static final String EXECUTION_AUTHORITY = "spiffe://example.org/agent/trace-inv-" + RUN_ID;

	private static final int MAX_KEYS_PER_COLUMN = 64;

	private static final int BULK_LIMIT = 100;

	private static final int EXECUTIONS_OVER_ONE_LOOKUP_CHUNK = 51;

	private final String producer = "trace-inv-" + RUN_ID + "/1.0.0";
	private final String kid = "trace-inv-kid-" + RUN_ID;

	private TraceSigningKey key;
	private String writeToken;
	private String readToken;
	private String investigateToken;
	private String adminToken;

	@BeforeAll
	void registerProducer() throws Exception {
		assumeTraceClient();
		adminToken = token("trace.admin");
		writeToken = token("trace.write");
		readToken = token("trace.readonly");
		investigateToken = token("trace.investigate");

		key = TraceSigningKey.generate();
		HttpResponse<String> response = registerProducerKey(adminToken, producer, kid, key, ALL_EVENT_KINDS);
		assertEquals(201, response.statusCode(), response.body());
	}

	/**
	 * Execution 1 is submitted record by record, execution 2 as one bulk request; both invoke the same
	 * resource. One {@code /invocations} page holds both, with every link resolved.
	 */
	@Test
	void invocationsOfOneResourceResolveAllLinksForSingleAndBatchIngest() throws Exception {
		Chain chain = newChain();
		String resourceId = "res-" + uid();
		Execution single = new Execution(resourceId);
		Execution batch = new Execution(resourceId);

		for (String record : single.sign(chain)) {
			HttpResponse<String> response = submit(record);
			assertEquals(202, response.statusCode(), response.body());
		}
		JsonNode results = bulk(batch.sign(chain));
		for (JsonNode result : results) {
			assertTrue(result.get("accepted").asBoolean(), result.toString());
		}

		JsonNode items = investigateInvocations(resourceId).get("items");
		assertEquals(2, items.size(), items.toString());
		Map<String, JsonNode> byRecord = byInvocationRecord(items);
		assertInvocationResolved(byRecord.get(single.invocationId), single);
		assertInvocationResolved(byRecord.get(batch.invocationId), batch);
	}

	/**
	 * More executions on one page than the 50 of a bootstrap lookup chunk: the batch read must return the
	 * bootstrap of every execution, across the chunk boundary.
	 */
	@Test
	void invocationPageSpanningSeveralLookupChunksResolvesEveryBootstrap() throws Exception {
		Chain chain = newChain();
		String resourceId = "res-" + uid();
		List<Execution> executions = new ArrayList<>();
		List<String> records = new ArrayList<>();
		for (int i = 0; i < EXECUTIONS_OVER_ONE_LOOKUP_CHUNK; i++) {
			Execution execution = new Execution(resourceId);
			executions.add(execution);
			records.addAll(execution.sign(chain));
		}
		for (int from = 0; from < records.size(); from += BULK_LIMIT) {
			JsonNode results = bulk(records.subList(from, Math.min(records.size(), from + BULK_LIMIT)));
			for (JsonNode result : results) {
				assertTrue(result.get("accepted").asBoolean(), result.toString());
			}
		}

		JsonNode page = investigateInvocations(resourceId);
		JsonNode items = page.get("items");
		assertEquals(executions.size(), items.size());
		assertTrue(page.path("next_cursor").isNull() || page.path("next_cursor").isMissingNode(), page.toString());
		Map<String, JsonNode> byRecord = byInvocationRecord(items);
		for (Execution execution : executions) {
			assertInvocationResolved(byRecord.get(execution.invocationId), execution);
		}
	}

	/** {@code GET /executions} finds the executions of one person through the initiator key and no others. */
	@Test
	void executionsOfOnePersonAreFoundByInitiatorKey() throws Exception {
		Chain chain = newChain();
		String person = "person-" + uid();
		Execution first = new Execution("res-" + uid(), person);
		Execution second = new Execution("res-" + uid(), person);
		Execution other = new Execution("res-" + uid());

		List<String> records = new ArrayList<>(first.sign(chain));
		records.addAll(second.sign(chain));
		records.addAll(other.sign(chain));
		for (JsonNode result : bulk(records)) {
			assertTrue(result.get("accepted").asBoolean(), result.toString());
		}

		JsonNode items = investigateExecutions(person).get("items");
		assertEquals(2, items.size(), items.toString());
		Set<String> bootstraps = new HashSet<>();
		for (JsonNode item : items) {
			bootstraps.add(item.at("/bootstrap_record/record_id").asText());
			assertEquals("resolved", item.at("/authentication/status").asText(), item.toString());
			assertEquals(EXECUTION_AUTHORITY, item.get("execution_authority").asText());
		}
		assertEquals(Set.of(first.bootstrapId, second.bootstrapId), bootstraps);

		JsonNode otherItems = investigateExecutions(other.person).get("items");
		assertEquals(1, otherItems.size(), otherItems.toString());
		assertEquals(other.bootstrapId, otherItems.get(0).at("/bootstrap_record/record_id").asText());
		assertEquals(other.executionId, otherItems.get(0).get("trace_execution_id").asText());
		assertEquals(other.sessionId, otherItems.get(0).get("session_id").asText());
	}

	/** A person or a resource nobody used gives an empty page, never another record. */
	@Test
	void lookupOfUnknownKeysReturnsEmptyPages() throws Exception {
		assertEquals(0, investigateExecutions("person-" + uid()).get("items").size());
		assertEquals(0, investigateInvocations("res-" + uid()).get("items").size());
	}

	/** The investigation endpoints need {@code trace.investigate}: {@code trace.readonly} is refused. */
	@Test
	void readonlyTokenCannotInvestigate() throws Exception {
		HttpResponse<String> executions = get(
				endpoint("trace_execution_endpoint", "/audit/trace/executions") + executionsQuery("person-" + uid()),
				readToken);
		assertTrue(executions.statusCode() == 401 || executions.statusCode() == 403, executions.body());
		HttpResponse<String> invocations = get(
				endpoint("trace_invocation_endpoint", "/audit/trace/invocations") + invocationsQuery("res-" + uid()),
				readToken);
		assertTrue(invocations.statusCode() == 401 || invocations.statusCode() == 403, invocations.body());
	}

	/**
	 * A record with the most token keys one row may hold is accepted, and a lookup through its resource key
	 * still finds it: the row carries 64 token keys and the index keys next to them.
	 */
	@Test
	void recordWith64DistinctTokensIsAcceptedAndFoundByResource() throws Exception {
		Chain chain = newChain();
		String resourceId = "res-" + uid();
		String recordId = UUID.randomUUID().toString();
		String signed = chain.sign(invocationWithTokens(recordId, resourceId, distinctTokens(MAX_KEYS_PER_COLUMN)),
				key);

		HttpResponse<String> response = submit(signed);
		assertEquals(202, response.statusCode(), response.body());

		JsonNode items = investigateInvocations(resourceId).get("items");
		assertEquals(1, items.size(), items.toString());
		assertEquals(recordId, items.get(0).at("/invocation_record/record_id").asText());
		assertEquals("pending", items.get(0).at("/bootstrap/status").asText());
		assertEquals("record_not_received", items.get(0).at("/bootstrap/reason").asText());
	}

	/** A record with 65 distinct token references is rejected before any write (LOCK-33). */
	@Test
	void recordWith65DistinctTokensIsRejected() throws Exception {
		Chain chain = newChain();
		String recordId = UUID.randomUUID().toString();
		String signed = chain.sign(
				invocationWithTokens(recordId, "res-" + uid(), distinctTokens(MAX_KEYS_PER_COLUMN + 1)), key);

		HttpResponse<String> response = submit(signed);
		assertEquals(400, response.statusCode(), response.body());
		assertEquals("invalid_assertion", json(response).get("error").asText(), response.body());
		assertReasonIfExposed(json(response), "max_token_keys_exceeded");

		HttpResponse<String> read = get(recordUrl(recordId), readToken);
		assertEquals(404, read.statusCode(), read.body());
	}

	/** Repeated references to one token count once: 65 entries over 64 distinct tokens are accepted (LOCK-T18). */
	@Test
	void recordWith65TokenEntriesOver64DistinctTokensIsAccepted() throws Exception {
		Chain chain = newChain();
		List<TokenRef> tokens = distinctTokens(MAX_KEYS_PER_COLUMN);
		tokens.add(tokens.get(0));
		assertEquals(MAX_KEYS_PER_COLUMN + 1, tokens.size());

		HttpResponse<String> response = submit(
				chain.sign(invocationWithTokens(UUID.randomUUID().toString(), "res-" + uid(), tokens), key));
		assertEquals(202, response.statusCode(), response.body());
	}

	/** In a bulk request only the record over the key limit fails; its neighbors are stored. */
	@Test
	void bulkWithOneRecordOverTheKeyLimitStoresTheOthers() throws Exception {
		Chain chain = newChain();
		String firstId = UUID.randomUUID().toString();
		String overId = UUID.randomUUID().toString();
		String lastId = UUID.randomUUID().toString();
		List<String> records = new ArrayList<>();
		records.add(chain.sign(invocationWithTokens(firstId, "res-" + uid(), distinctTokens(3)), key));
		records.add(chain.sign(
				invocationWithTokens(overId, "res-" + uid(), distinctTokens(MAX_KEYS_PER_COLUMN + 1)), key));
		records.add(chain.sign(invocationWithTokens(lastId, "res-" + uid(), distinctTokens(3)), key));

		JsonNode results = bulk(records);
		assertEquals(3, results.size(), results.toString());
		assertTrue(results.get(0).get("accepted").asBoolean(), results.get(0).toString());
		assertFalse(results.get(1).get("accepted").asBoolean(), results.get(1).toString());
		assertEquals(overId, results.get(1).get("record_id").asText());
		assertEquals("invalid_assertion", results.get(1).at("/error/error").asText(), results.get(1).toString());
		assertReasonIfExposed(results.get(1).get("error"), "max_token_keys_exceeded");
		assertTrue(results.get(2).get("accepted").asBoolean(), results.get(2).toString());

		assertEquals(200, get(recordUrl(firstId), readToken).statusCode());
		assertEquals(404, get(recordUrl(overId), readToken).statusCode());
		assertEquals(200, get(recordUrl(lastId), readToken).statusCode());
	}

	/**
	 * A {@code trace.readonly}-only token reads a record with a human identity restricted by default
	 * ({@code restrictHumanIdentityForReadonly}). The expectation does not depend on the response: a stand that was
	 * configured with the setting {@code false} must be declared with {@code -Dlock.test.restrictHumanIdentity=false},
	 * which skips the test; otherwise a full record fails it.
	 */
	@Test
	void readonlyOnlyTokenGetsRestrictedRecordWithMaskedPersonWhenStandHasDefault() throws Exception {
		assumeTrue(!"false".equalsIgnoreCase(System.getProperty(RESTRICT_IDENTITY_PROPERTY)),
				"-D" + RESTRICT_IDENTITY_PROPERTY + "=false: the stand is configured with restrictHumanIdentityForReadonly=false");
		Chain chain = newChain();
		Execution execution = new Execution("res-" + uid());
		JsonNode results = bulk(execution.sign(chain));
		for (JsonNode result : results) {
			assertTrue(result.get("accepted").asBoolean(), result.toString());
		}

		HttpResponse<String> response = get(recordUrl(execution.authenticationId), readToken);
		assertEquals(200, response.statusCode(), response.body());
		JsonNode record = json(response);
		assertFalse(isFullRecord(record), "restrictHumanIdentityForReadonly defaults to true, so the record must be restricted: " + response.body());
		assertRestrictedWithMaskedPerson(record, "human_principal", execution);

		HttpResponse<String> executionResponse = get(executionUrl(execution), readToken);
		assertEquals(200, executionResponse.statusCode(), executionResponse.body());
		JsonNode bootstrap = null;
		for (JsonNode item : json(executionResponse).get("records")) {
			if (execution.bootstrapId.equals(item.get("record_id").asText())) {
				bootstrap = item;
			}
		}
		assertTrue(bootstrap != null, executionResponse.body());
		assertRestrictedWithMaskedPerson(bootstrap, "human_sponsor", execution);
	}

	/** A token that holds {@code trace.readonly} and {@code trace.investigate} reads the full record with the person's {@code sub}. */
	@Test
	void investigateTokenReadsFullRecordWithPersonSub() throws Exception {
		Chain chain = newChain();
		Execution execution = new Execution("res-" + uid());
		for (JsonNode result : bulk(execution.sign(chain))) {
			assertTrue(result.get("accepted").asBoolean(), result.toString());
		}
		String readInvestigateToken = token("trace.readonly", "trace.investigate");

		HttpResponse<String> response = get(recordUrl(execution.authenticationId), readInvestigateToken);
		assertEquals(200, response.statusCode(), response.body());
		JsonNode record = json(response);
		assertTrue(isFullRecord(record), response.body());
		assertFalse(record.has("restricted"), response.body());
		assertFalse(record.has("human_principal"), response.body());
		assertTrue(record.get("assertion_raw").asText().contains(execution.person), response.body());
		assertEquals(execution.person, record.at("/assertion/trace/subject/human_principal/sub").asText(),
				response.body());

		HttpResponse<String> executionResponse = get(executionUrl(execution), readInvestigateToken);
		assertEquals(200, executionResponse.statusCode(), executionResponse.body());
		assertTrue(executionResponse.body().contains(execution.person), executionResponse.body());
		for (JsonNode item : json(executionResponse).get("records")) {
			assertTrue(isFullRecord(item), item.toString());
		}
	}

	// -- fixtures ---------------------------------------------------------------------------------------

	/** The four records of one execution: authentication, bootstrap, decision and invocation of one resource. */
	private final class Execution {

		final String person;
		final String executionId = "trace-inv-exec-" + uid();
		final String sessionId = "trace-inv-session-" + uid();
		final String resourceId;
		final String authenticationId = UUID.randomUUID().toString();
		final String bootstrapId = UUID.randomUUID().toString();
		final String decisionId = UUID.randomUUID().toString();
		final String invocationId = UUID.randomUUID().toString();
		final TokenRef sourceToken = new TokenRef(TOKEN_ISSUER, "id_token", "trace-inv-src-" + uid());
		final TokenRef issuedToken = new TokenRef(TOKEN_ISSUER, "access_token", "trace-inv-iss-" + uid());

		Execution(String resourceId) {
			this(resourceId, "person-" + uid());
		}

		Execution(String resourceId, String person) {
			this.resourceId = resourceId;
			this.person = person;
		}

		/** @return the signed records in submission order, each at the next position of {@code chain} */
		List<String> sign(Chain chain) {
			long signedAt = Instant.now().getEpochSecond() - 5;
			List<String> records = new ArrayList<>();
			records.add(chain.sign(TraceRecords.authenticationEvent().producer(producer, kid)
					.recordId(authenticationId).signedAt(signedAt).session(ISSUER, sessionId).person(ISSUER, person),
					key));
			records.add(chain.sign(TraceRecords.executionStarted().producer(producer, kid).recordId(bootstrapId)
					.signedAt(signedAt).execution(executionId, EXECUTION_AUTHORITY).session(ISSUER, sessionId)
					.person(ISSUER, person).bootstrapTokens(sourceToken, issuedToken)
					.parent(producer, authenticationId, TraceRecords.RELATIONSHIP_AUTHENTICATED_BY), key));
			records.add(chain.sign(TraceRecords.authorizationDecision().producer(producer, kid)
					.recordId(decisionId).signedAt(signedAt).execution(executionId, EXECUTION_AUTHORITY), key));
			records.add(chain.sign(TraceRecords.capabilityInvoked().producer(producer, kid).recordId(invocationId)
					.signedAt(signedAt).execution(executionId, EXECUTION_AUTHORITY).resource(resourceId)
					.tokens(List.of(issuedToken)).parent(producer, decisionId, TraceRecords.RELATIONSHIP_AUTHORIZED),
					key));
			return records;
		}

	}

	private Chain newChain() throws Exception {
		Chain chain = new Chain("trace-inv-instance-" + uid(), "trace-inv-chain-" + uid());
		HttpResponse<String> response = registerProducerChain(adminToken, producer, chain.instanceId, chain.chainId);
		assertEquals(201, response.statusCode(), response.body());
		return chain;
	}

	private TraceRecords.Builder invocationWithTokens(String recordId, String resourceId, List<TokenRef> tokens) {
		return TraceRecords.capabilityInvoked().producer(producer, kid).recordId(recordId)
				.signedAt(Instant.now().getEpochSecond() - 5)
				.execution("trace-inv-exec-" + uid(), EXECUTION_AUTHORITY).resource(resourceId).tokens(tokens);
	}

	private static List<TokenRef> distinctTokens(int count) {
		String prefix = "trace-inv-tok-" + uid() + "-";
		List<TokenRef> tokens = new ArrayList<>(count);
		for (int i = 0; i < count; i++) {
			tokens.add(new TokenRef(TOKEN_ISSUER, "access_token", prefix + i));
		}
		return tokens;
	}

	// -- requests and assertions ------------------------------------------------------------------------

	private HttpResponse<String> submit(String signedRecord) throws Exception {
		return post(endpoint("trace_endpoint", "/audit/trace"), signedRecord, writeToken);
	}

	/** Submits one bulk request, expects 207 and returns its {@code results} array. */
	private JsonNode bulk(List<String> signedRecords) throws Exception {
		HttpResponse<String> response = post(endpoint("trace_bulk_endpoint", "/audit/trace/bulk"),
				"[" + String.join(",", signedRecords) + "]", writeToken);
		assertEquals(207, response.statusCode(), response.body());
		return json(response).get("results");
	}

	private String recordUrl(String recordId) {
		return endpoint("trace_record_endpoint", "/audit/trace/records") + "/" + enc(recordId) + "?producer_id="
				+ enc(producer);
	}

	private String executionUrl(Execution execution) {
		return endpoint("trace_execution_endpoint", "/audit/trace/executions") + "/" + enc(execution.executionId)
				+ "?execution_authority=" + enc(EXECUTION_AUTHORITY);
	}

	private static boolean isFullRecord(JsonNode record) {
		return !record.path("restricted").asBoolean(false) && record.hasNonNull("assertion_raw");
	}

	private static void assertRestrictedWithMaskedPerson(JsonNode record, String member, Execution execution) {
		String body = record.toString();
		assertTrue(record.get("restricted").asBoolean(false), body);
		assertFalse(record.has("assertion"), body);
		assertFalse(record.has("assertion_raw"), body);
		assertTrue(record.hasNonNull("verification"), body);
		assertTrue(record.hasNonNull("ingestion"), body);
		JsonNode person = record.get(member);
		assertTrue(person != null, body);
		assertEquals(ISSUER, person.get("issuer").asText(), body);
		assertTrue(person.get("sub_masked").asBoolean(false), body);
		assertTrue(person.get("sub").asText().matches("[0-9a-f]{64}"), body);
		assertFalse(body.contains(execution.person), body);
	}

	private JsonNode investigateInvocations(String resourceId) throws Exception {
		HttpResponse<String> response = get(
				endpoint("trace_invocation_endpoint", "/audit/trace/invocations") + invocationsQuery(resourceId),
				investigateToken);
		assertEquals(200, response.statusCode(), response.body());
		return json(response);
	}

	private JsonNode investigateExecutions(String person) throws Exception {
		HttpResponse<String> response = get(
				endpoint("trace_execution_endpoint", "/audit/trace/executions") + executionsQuery(person),
				investigateToken);
		assertEquals(200, response.statusCode(), response.body());
		return json(response);
	}

	private static String invocationsQuery(String resourceId) {
		return "?resource_type=" + enc("Acme::Payment") + "&resource_id=" + enc(resourceId) + window();
	}

	private static String executionsQuery(String person) {
		return "?person_issuer=" + enc(ISSUER) + "&person_sub=" + enc(person) + window();
	}

	private static String window() {
		Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
		return "&from=" + enc(now.minusSeconds(600).toString()) + "&to=" + enc(now.plusSeconds(600).toString())
				+ "&count=1000";
	}

	private static Map<String, JsonNode> byInvocationRecord(JsonNode items) {
		Map<String, JsonNode> byRecord = new HashMap<>();
		for (JsonNode item : items) {
			byRecord.put(item.at("/invocation_record/record_id").asText(), item);
		}
		return byRecord;
	}

	private static void assertInvocationResolved(JsonNode item, Execution execution) {
		assertTrue(item != null, "Invocation " + execution.invocationId + " is missing from the page");
		String body = item.toString();
		assertEquals("resolved", item.at("/decision/status").asText(), body);
		assertEquals(execution.decisionId, item.at("/decision/record/record_id").asText(), body);
		assertEquals("resolved", item.at("/bootstrap/status").asText(), body);
		assertEquals(execution.bootstrapId, item.at("/bootstrap/record/record_id").asText(), body);
		assertEquals("resolved", item.at("/authentication/status").asText(), body);
		assertEquals(execution.authenticationId, item.at("/authentication/record/record_id").asText(), body);
		assertEquals(ISSUER, item.at("/initiator/issuer").asText(), body);
		assertEquals(execution.person, item.at("/initiator/sub").asText(), body);
		assertEquals(execution.executionId, item.get("trace_execution_id").asText(), body);
		assertEquals(0, item.get("findings").size(), body);
	}

	/**
	 * Lock puts the {@code reason} on the wire only when the server runs with {@code errorReasonEnabled}; a stand
	 * without it returns no {@code reason} (single request) or an empty one (bulk entry). The reason is then not
	 * checked, and the rejection is identified by {@code invalid_assertion} on a record that differs from an accepted
	 * one by the number of tokens only.
	 */
	private static void assertReasonIfExposed(JsonNode error, String expected) {
		String reason = error.path("reason").asText("");
		if (!reason.isEmpty()) {
			assertEquals(expected, reason, error.toString());
		}
	}

	private static String uid() {
		return UUID.randomUUID().toString().substring(0, 8);
	}

}
