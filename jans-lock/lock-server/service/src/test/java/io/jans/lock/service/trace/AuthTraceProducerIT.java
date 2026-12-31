/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.trace;

import static io.jans.lock.service.trace.TraceConstants.EVENT_KIND_AUTHENTICATION_EVENT;
import static io.jans.lock.service.trace.TraceConstants.EVENT_KIND_CAPABILITY_INVOKED;
import static io.jans.lock.service.trace.TraceConstants.EVENT_KIND_EXECUTION_STARTED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.PublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.jans.lock.service.trace.error.TraceValidationException;
import io.jans.lock.service.trace.ingest.AcceptanceResult;
import io.jans.lock.service.trace.investigate.ExecutionItem;
import io.jans.lock.service.trace.investigate.InvocationItem;
import io.jans.lock.service.trace.investigate.LinkReason;
import io.jans.lock.service.trace.investigate.LinkStatus;
import io.jans.lock.service.trace.investigate.RecordRef;
import io.jans.lock.service.trace.investigate.TraceInvestigationService;
import io.jans.lock.service.trace.investigate.TraceLinkResolver;
import io.jans.lock.service.trace.model.StoredTraceRecord;
import io.jans.lock.service.trace.store.TraceKeys;
import io.jans.lock.service.trace.testkit.TraceRecordBuilder;
import io.jans.lock.service.trace.testkit.TraceTestHarness;
import io.jans.lock.trace.crypto.bc.testkit.TraceTestKeys;

/** Run explicitly with -Dtrace.auth.fixture pointing to the file written by Auth's TraceLockVerificationTest. */
class AuthTraceProducerIT {

	private static final String DOMAIN = "example";
	private static final String AUTH = "jans-auth";
	private static final String KID = "auth-trace-1";
	private static final String GATEWAY = "gateway";
	private static final ObjectMapper MAPPER = new ObjectMapper();

	private final TraceTestHarness harness = new TraceTestHarness();
	private final TraceKeys keys = new TraceKeys(harness.cryptoProvider());
	private final TraceInvestigationService investigation = new TraceInvestigationService(harness.traceStore(), keys,
			new TraceLinkResolver(harness.traceStore(), keys));

	private PublicKey publicKey;
	private List<String> bodies;
	private JsonNode jwt;
	private JsonNode opaque;

	@BeforeEach
	void readProducerOutput() throws Exception {
		String path = System.getProperty("trace.auth.fixture");
		assertNotNull(path, "Run TraceLockVerificationTest first and pass the same -Dtrace.auth.fixture file");
		JsonNode fixture = MAPPER.readTree(Files.readString(Path.of(path)));
		publicKey = KeyFactory.getInstance("Ed25519", TraceTestKeys.provider())
				.generatePublic(new X509EncodedKeySpec(fixture.get("publicKey").binaryValue()));
		bodies = MAPPER.readerForListOf(String.class).readValue(fixture.get("records"));
		assertEquals(4, bodies.size());
		JsonNode genesis = MAPPER.readTree(bodies.get(0)).get("producer_chain");
		harness.registerChain(DOMAIN, AUTH, genesis.get("producer_instance_id").asText(),
				genesis.get("producer_chain_id").asText());
		// The two requests may finish in either order.
		for (String body : bodies.subList(2, 4)) {
			JsonNode record = MAPPER.readTree(body);
			if (record.at("/trace/event/bootstrap/issued_token_ref").has("jti")) {
				jwt = record;
			} else {
				opaque = record;
			}
		}
		assertNotNull(jwt);
		assertNotNull(opaque);
	}

	private void authorizeBoth() {
		harness.registerKey(DOMAIN, AUTH, KID, publicKey,
				List.of(EVENT_KIND_AUTHENTICATION_EVENT, EVENT_KIND_EXECUTION_STARTED));
	}

	private AcceptanceResult ingest(String json) {
		return harness.ingest(json, harness.ctx(DOMAIN));
	}

	private void rejects(String json, String reason) {
		assertEquals(reason, assertThrows(TraceValidationException.class, () -> ingest(json)).getReason());
	}

	@Test
	void acceptsOriginalChainAndReplaysEachBootstrapOnlyOnce() throws Exception {
		authorizeBoth();
		String previous = "sha256:" + "0".repeat(64);
		for (String body : bodies) {
			JsonNode record = MAPPER.readTree(body);
			assertEquals(previous, record.at("/producer_chain/prev_record_hash").asText());
			AcceptanceResult result = ingest(body);
			assertFalse(result.isIdempotentReplay());
			assertFalse(result.isChainLinkFailureFlag());
			assertFalse(result.isCoverageGapFlag());
			assertFalse(result.isEquivocationFlag());
			previous = result.getContentDigest();
			StoredTraceRecord stored = harness.getRecord(DOMAIN, result.getRecordId(), AUTH);
			assertTrue(stored.getVerification().isSignatureValid());
			assertTrue(stored.getVerification().getKeyAuthorized());
			if (record.has("parent_record_ids")) {
				AcceptanceResult retry = ingest(body);
				assertTrue(retry.isIdempotentReplay());
				assertEquals(result.getReceiptSequence(), retry.getReceiptSequence());
			}
		}

		JsonNode example = TraceRecordBuilder.executionStarted().tree().at("/trace/event/bootstrap");
		JsonNode actual = jwt.at("/trace/event/bootstrap");
		assertEquals(example.size(), actual.size());
		example.properties().forEach(field -> assertTrue(actual.has(field.getKey()), field.getKey()));
		assertEquals(example.get("exchange_context"), actual.get("exchange_context"));
		assertEquals(actual.get("issued_token_ref"), jwt.at("/trace/event/tokens/0"));
		assertResolved(jwt, invoke(jwt, actual.get("issued_token_ref")));
		assertResolved(opaque, invoke(opaque, opaque.at("/trace/event/bootstrap/issued_token_ref")));
	}

	@Test
	void replayIndexesOneExecutionPerLoginForJwtAndOpaqueTokens() {
		authorizeBoth();
		bodies.forEach(this::ingest);
		bodies.forEach(this::ingest);

		for (JsonNode bootstrap : List.of(jwt, opaque)) {
			JsonNode trace = bootstrap.get("trace");
			JsonNode sponsor = trace.at("/subject/human_sponsor");
			long signedAt = trace.get("signed_at").asLong();
			List<ExecutionItem> items = investigation.findExecutionsByInitiator(DOMAIN,
					sponsor.get("issuer").asText(), sponsor.get("sub").asText(), signedAt, signedAt + 1, null, 2).getItems();
			assertEquals(1, items.size());
			ExecutionItem item = items.get(0);
			assertEquals(trace.get("session_id").asText(), item.getSessionId());
			assertEquals(trace.get("trace_execution_id").asText(), item.getTraceExecutionId());
			assertEquals(trace.get("execution_authority").asText(), item.getExecutionAuthority());
			assertEquals(new RecordRef(AUTH, bootstrap.get("record_id").asText()), item.getBootstrapRef());
			assertEquals(LinkStatus.RESOLVED, item.getAuthenticationLink().getStatus());
			assertEquals(new RecordRef(AUTH, bootstrap.at("/parent_record_ids/0/record_id").asText()),
					item.getAuthenticationLink().getTargetRef());
		}
	}

	@Test
	void lateAuthenticationRepairsTheGapAndResolvesTheSameInvocation() throws Exception {
		authorizeBoth();
		ingest(bodies.get(0));
		AcceptanceResult successor = ingest(bodies.get(2));
		assertTrue(successor.isCoverageGapFlag());
		ingest(bodies.get(3));
		StoredTraceRecord invocation = invoke(opaque, opaque.at("/trace/event/bootstrap/issued_token_ref"));
		InvocationItem before = investigation.buildInvocationItem(invocation);
		assertEquals(LinkStatus.RESOLVED, before.getBootstrapLink().getStatus());
		assertEquals(LinkStatus.PENDING, before.getAuthenticationLink().getStatus());
		assertEquals(LinkReason.RECORD_NOT_RECEIVED, before.getAuthenticationLink().getReason());

		ingest(bodies.get(1));
		assertResolved(opaque, invocation);
		StoredTraceRecord repaired = harness.getRecord(DOMAIN, successor.getRecordId(), AUTH);
		assertFalse(repaired.getFlags().isCoverageGap());
		assertFalse(repaired.getFlags().isChainLinkFailure());
	}

	@Test
	void missingKeyAndAuthenticationOnlyKeyCannotAdmitBootstrap() {
		rejects(bodies.get(0), "key_not_registered");
		harness.registerKey(DOMAIN, AUTH, KID, publicKey, List.of(EVENT_KIND_AUTHENTICATION_EVENT));
		ingest(bodies.get(0));
		ingest(bodies.get(1));
		rejects(bodies.get(2), "event_kind_not_authorized");
	}

	@Test
	void differentSessionOnSignedBootstrapConflictsWithAuthentication() {
		authorizeBoth();
		ingest(bodies.get(0));
		ingest(bodies.get(1));
		KeyPair other = harness.registerKey(DOMAIN, AUTH, "other", List.of(EVENT_KIND_EXECUTION_STARTED));
		ingest(TraceRecordBuilder.fromJson(jwt.toString()).kid("other").sessionId("unrelated").sign(other.getPrivate()));
		InvocationItem item = investigation.buildInvocationItem(invoke(jwt, jwt.at("/trace/event/bootstrap/issued_token_ref")));
		assertEquals(LinkStatus.RESOLVED, item.getBootstrapLink().getStatus());
		assertEquals(LinkStatus.CONFLICT, item.getAuthenticationLink().getStatus());
		assertEquals(LinkReason.SESSION_MISMATCH, item.getAuthenticationLink().getReason());
	}

	@Test
	void unrelatedTokenCannotResolveBootstrapByExecutionAlone() {
		authorizeBoth();
		bodies.forEach(this::ingest);
		ObjectNode wrong = jwt.at("/trace/event/bootstrap/issued_token_ref").deepCopy();
		wrong.put("jti", "another-token");
		InvocationItem item = investigation.buildInvocationItem(invoke(jwt, wrong));
		assertEquals(LinkStatus.CONFLICT, item.getBootstrapLink().getStatus());
		assertEquals(LinkReason.TOKEN_MISMATCH, item.getBootstrapLink().getReason());
	}

	@Test
	void rejectsBrokenReferencesForbiddenFieldsAndInvalidSignatureForDistinctReasons() {
		authorizeBoth();
		String original = jwt.toString();
		KeyPair other = harness.registerKey(DOMAIN, AUTH, "other", List.of(EVENT_KIND_EXECUTION_STARTED));
		rejects(TraceRecordBuilder.fromJson(original).kid("other").withoutField("parent_record_ids", "0", "producer_id")
				.sign(other.getPrivate()), "missing:parent_record_ids[0].producer_id");
		rejects(TraceRecordBuilder.fromJson(original).kid("other")
				.withoutField("trace", "event", "bootstrap", "issued_token_ref", "jti")
				.sign(other.getPrivate()), "token_ref_identity");
		rejects(TraceRecordBuilder.fromJson(original).kid("other")
				.withField(MAPPER.createObjectNode(), "trace", "event", "decision")
				.sign(other.getPrivate()), "forbidden:trace.event.decision");
		rejects(TraceRecordBuilder.tamperAfterSigning(original, "modified", "trace", "session_id"), "signature_mismatch");
	}

	private StoredTraceRecord invoke(JsonNode bootstrap, JsonNode token) {
		JsonNode trace = bootstrap.get("trace");
		String execution = trace.get("trace_execution_id").asText();
		String authority = trace.get("execution_authority").asText();
		String chain = "gateway-" + execution;
		harness.registerChain(DOMAIN, GATEWAY, "instance", chain);
		String kid = "key-" + execution;
		KeyPair key = harness.registerKey(DOMAIN, GATEWAY, kid, List.of(EVENT_KIND_CAPABILITY_INVOKED));
		String body = TraceRecordBuilder.capabilityInvoked().producer(GATEWAY).kid(kid)
				.producerInstanceId("instance").producerChainId(chain).genesis().withoutField("parent_record_ids")
				.traceExecutionId(execution).executionAuthority(authority)
				.withField(trace.at("/subject/workload_id"), "trace", "subject", "workload_id")
				.withField(MAPPER.createArrayNode().add(token), "trace", "event", "tokens").sign(key.getPrivate());
		AcceptanceResult invocation = ingest(body);
		assertEquals(2, harness.getExecution(DOMAIN, execution, authority, 0, 10).getRecords().size());
		return harness.getRecord(DOMAIN, invocation.getRecordId(), GATEWAY);
	}

	private void assertResolved(JsonNode bootstrap, StoredTraceRecord invocation) {
		InvocationItem item = investigation.buildInvocationItem(invocation);
		assertEquals(LinkStatus.RESOLVED, item.getBootstrapLink().getStatus());
		assertEquals(new RecordRef(AUTH, bootstrap.get("record_id").asText()), item.getBootstrapLink().getTargetRef());
		assertEquals(LinkStatus.RESOLVED, item.getAuthenticationLink().getStatus());
		assertEquals(new RecordRef(AUTH, bootstrap.at("/parent_record_ids/0/record_id").asText()),
				item.getAuthenticationLink().getTargetRef());
		assertEquals(bootstrap.at("/trace/subject/human_sponsor/sub").asText(), item.getInitiator().getSub());
	}
}
