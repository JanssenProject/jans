/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import com.fasterxml.jackson.databind.JsonNode;

import io.jans.lock.client.trace.TraceRecords;
import io.jans.lock.client.trace.TraceRecords.TokenRef;
import io.jans.lock.client.trace.TraceSigningKey;

/**
 * {@code FIDO_CEREMONY} against a deployed Lock Server, on whichever database it runs (PostgreSQL or MySQL).
 * The records take the form jans-fido2 signs: no subject, the session pair, no execution pair and
 * {@code producer_instance_id} equal to the producer id. Skips itself unless a real server and a TRACE client are
 * configured ({@link #hasTraceClient()}); the client needs {@code trace.admin}, {@code trace.write} and
 * {@code trace.readonly}.
 *
 * <p>Every run registers its own producer key, authorized for {@code FIDO_CEREMONY} only, and its own chains, so
 * the tests do not depend on records left by earlier runs. The session index key is written but no endpoint reads
 * it; check it in the database.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TraceFidoCeremonyStandTest extends BaseTraceStandTest {

	private static final String FIDO_CEREMONY = "FIDO_CEREMONY";

	private static final String RUN_ID = uid();

	private static final String ISSUER = "https://fido.example.org";

	private final String producer = "trace-fido-" + RUN_ID;
	private final String kid = "trace-fido-kid-" + RUN_ID;

	private TraceSigningKey key;
	private String writeToken;
	private String readToken;
	private String adminToken;

	@BeforeAll
	void registerProducer() throws Exception {
		assumeTraceClient();
		adminToken = token("trace.admin");
		writeToken = token("trace.write");
		readToken = token("trace.readonly");

		key = TraceSigningKey.generate();
		HttpResponse<String> response = registerProducerKey(adminToken, producer, kid, key, FIDO_CEREMONY);
		assertEquals(201, response.statusCode(), response.body());
	}

	/**
	 * A genesis record and the next record of one chain are accepted without flags, read back by record id with
	 * a valid signature, and get consecutive positions of the producer chain.
	 */
	@Test
	void twoCeremoniesOfOneChainAreAcceptedAndReadByRecordId() throws Exception {
		Chain chain = newChain();
		String sessionId = "trace-fido-session-" + uid();
		String registrationId = UUID.randomUUID().toString();
		String assertionId = UUID.randomUUID().toString();

		JsonNode registration = accepted(submit(chain.sign(ceremony(registrationId, sessionId)
				.ceremony("REGISTRATION", "FAILURE"), key)));
		JsonNode assertion = accepted(submit(chain.sign(ceremony(assertionId, sessionId)
				.ceremony("ASSERTION", "SUCCESS"), key)));
		assertTrue(assertion.get("receipt_sequence").asLong() > registration.get("receipt_sequence").asLong(),
				assertion.toString());

		JsonNode first = read(registrationId);
		JsonNode second = read(assertionId);
		assertRecord(first, registrationId, sessionId, 1L);
		assertRecord(second, assertionId, sessionId, 2L);
		assertEquals("REGISTRATION", first.at("/assertion/trace/event/ceremony_type").asText());
		assertEquals("SUCCESS", second.at("/assertion/trace/event/ceremony_outcome").asText());
		long firstSequence = first.at("/ingestion/receipt_sequence").asLong();
		String firstReceiptHash = first.at("/ingestion/receipt_hash").asText("");
		// Conditional on purpose: other clients can write to the domain between the two records, and the receipt
		// hash may not be set yet. The receipt chain is verified by SQL on the stand (plan, part 3, check 5).
		if (second.at("/ingestion/receipt_sequence").asLong() == firstSequence + 1 && !firstReceiptHash.isEmpty()) {
			assertEquals(firstReceiptHash, second.at("/ingestion/prev_receipt_hash").asText(),
					second.toString());
		}
	}

	/** {@code tokens[]} is forbidden on this kind; the record is rejected and not stored. */
	@Test
	void ceremonyWithTokensIsRejected() throws Exception {
		Chain chain = newChain();
		String recordId = UUID.randomUUID().toString();
		String signed = chain.sign(ceremony(recordId, "trace-fido-session-" + uid())
				.tokens(List.of(new TokenRef(ISSUER, "access_token", "trace-fido-jti-" + uid()))), key);

		HttpResponse<String> response = submit(signed);
		assertEquals(400, response.statusCode(), response.body());
		JsonNode error = json(response);
		assertEquals("invalid_assertion", error.get("error").asText(), response.body());
		String reason = error.path("reason").asText("");
		// The reason is returned only when errorReasonEnabled is true; the unit tests assert it exactly.
		if (!reason.isEmpty()) {
			assertEquals("forbidden:trace.event.tokens", reason, response.body());
		}
		assertEquals(404, get(recordUrl(recordId), readToken).statusCode());
	}

	// -- fixtures and requests ----------------------------------------------------------------------------

	/** A chain registered the way the jans-fido2 operator does it: the instance id is the producer id. */
	private Chain newChain() throws Exception {
		Chain chain = new Chain(producer, "trace-fido-chain-" + uid());
		HttpResponse<String> response = registerProducerChain(adminToken, producer, chain.instanceId, chain.chainId);
		assertEquals(201, response.statusCode(), response.body());
		return chain;
	}

	private TraceRecords.Builder ceremony(String recordId, String sessionId) {
		return TraceRecords.fidoCeremony().producer(producer, kid).recordId(recordId)
				.signedAt(Instant.now().getEpochSecond() - 5).session(ISSUER, sessionId);
	}

	private HttpResponse<String> submit(String signedRecord) throws Exception {
		return post(endpoint("trace_endpoint", "/audit/trace"), signedRecord, writeToken);
	}

	private static JsonNode accepted(HttpResponse<String> response) throws Exception {
		assertEquals(202, response.statusCode(), response.body());
		JsonNode body = json(response);
		assertTrue(body.get("accepted").asBoolean(), response.body());
		assertFalse(body.get("idempotent_replay").asBoolean(), response.body());
		assertFalse(body.get("coverage_gap_flag").asBoolean(), response.body());
		assertFalse(body.get("chain_link_failure_flag").asBoolean(), response.body());
		assertFalse(body.get("equivocation_flag").asBoolean(), response.body());
		return body;
	}

	private JsonNode read(String recordId) throws Exception {
		HttpResponse<String> response = get(recordUrl(recordId), readToken);
		assertEquals(200, response.statusCode(), response.body());
		return json(response);
	}

	private String recordUrl(String recordId) {
		return endpoint("trace_record_endpoint", "/audit/trace/records") + "/" + enc(recordId) + "?producer_id="
				+ enc(producer);
	}

	private static void assertRecord(JsonNode record, String recordId, String sessionId, long sequenceNumber) {
		String body = record.toString();
		assertEquals(recordId, record.get("record_id").asText(), body);
		assertFalse(record.path("restricted").asBoolean(false), body);
		assertEquals(FIDO_CEREMONY, record.at("/assertion/trace/event_kind").asText(), body);
		assertEquals(sessionId, record.at("/assertion/trace/session_id").asText(), body);
		assertTrue(record.at("/assertion/trace/trace_execution_id").isMissingNode(), body);
		assertTrue(record.at("/assertion/trace/subject").isMissingNode(), body);
		assertEquals(sequenceNumber, record.at("/assertion/producer_chain/sequence_number").asLong(), body);
		assertTrue(record.at("/verification/signature_valid").asBoolean(), body);
		JsonNode ingestion = record.get("ingestion");
		assertFalse(ingestion.path("receipt_state").asText("").isEmpty(), body);
		assertFalse(ingestion.path("coverage_gap_flag").asBoolean(), body);
		assertFalse(ingestion.path("chain_link_failure_flag").asBoolean(), body);
		assertFalse(ingestion.path("equivocation_flag").asBoolean(), body);
	}

	private static String uid() {
		return UUID.randomUUID().toString().substring(0, 8);
	}

}
