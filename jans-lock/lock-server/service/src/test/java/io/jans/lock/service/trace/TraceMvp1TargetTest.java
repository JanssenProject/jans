/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.trace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.security.KeyPair;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.jans.lock.model.error.TraceErrorResponseType;
import io.jans.lock.service.trace.error.TraceValidationException;
import io.jans.lock.service.trace.identity.TraceRequestContext;
import io.jans.lock.service.trace.ingest.AcceptanceResult;
import io.jans.lock.service.trace.model.StoredTraceRecord;
import io.jans.lock.service.trace.testkit.TraceRecordBuilder;
import io.jans.lock.service.trace.testkit.TraceTestHarness;

/**
 * MVP+1 Lock target suite (LOCK-9, LOCK-10; test LOCK-T7): the optional {@code trace.event.target}
 * of {@code CAPABILITY_INVOKED}. Runs against the real service stack wired by
 * {@link TraceTestHarness} over {@code InMemoryTraceStore}.
 *
 * @author Yuriy Movchan
 */
public class TraceMvp1TargetTest {

	private static final String DOMAIN = "domain-1";

	private static final String PRODUCER = "gateway-fleet-1";

	private static final String KID = "gateway-fleet-1-2026-01";

	private static final String INSTANCE = "gateway-001";

	private static final String CHAIN = "chain-02JABC9Z0K";

	private static final int MAX_LENGTH = 512;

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

	private KeyPair registerProducer() {
		KeyPair keyPair = harness.registerKey(DOMAIN, PRODUCER, KID);
		harness.registerChain(DOMAIN, PRODUCER, INSTANCE, CHAIN);
		return keyPair;
	}

	private TraceRequestContext ctx() {
		return harness.ctx(DOMAIN);
	}

	private static TraceRecordBuilder capability(String invocationType) {
		return TraceRecordBuilder.capabilityInvoked().producer(PRODUCER).kid(KID).producerInstanceId(INSTANCE)
				.producerChainId(CHAIN).genesis()
				.withField(obj("action", "PublishReport", "resource_type", invocationType, "outcome", "SUCCESS"),
						"trace", "event", "invocation");
	}

	private static ObjectNode target(String resourceType, String resourceId) {
		return obj("resource_type", resourceType, "resource_id", resourceId);
	}

	private static ObjectNode obj(String... pairs) {
		ObjectNode node = JsonNodeFactory.instance.objectNode();
		for (int i = 0; i < pairs.length; i += 2) {
			node.put(pairs[i], pairs[i + 1]);
		}
		return node;
	}

	private void assertRejectedInvalidAssertion(String json, String reason) {
		TraceRequestContext requestContext = ctx();
		TraceValidationException ex = assertThrows(TraceValidationException.class,
				() -> harness.ingest(json, requestContext));
		assertEquals(TraceErrorResponseType.INVALID_ASSERTION, ex.getErrorId());
		assertEquals(reason, ex.getReason());
		assertEquals(0, harness.store().snapshot().size());
	}

	// -- LOCK-9: accepted shapes -------------------------------------------------------------------

	@Test
	void lock9_validTarget_acceptedAndStored() {
		KeyPair keyPair = registerProducer();
		String recordId = TraceRecordBuilder.freshRecordId();
		String json = capability("Report").recordId(recordId)
				.withField(target("Report", "Report::\"q3-revenue\""), "trace", "event", "target")
				.sign(keyPair.getPrivate());

		AcceptanceResult result = harness.ingest(json, ctx());

		assertTrue(result.isAccepted());
		StoredTraceRecord stored = harness.getRecord(DOMAIN, recordId, PRODUCER);
		assertEquals(json, stored.getAssertionRaw());
		assertEquals(TraceConstants.EVENT_KIND_CAPABILITY_INVOKED, stored.getEventKind());
	}

	@Test
	void lock9_targetAbsent_stillAccepted() {
		KeyPair keyPair = registerProducer();
		String recordId = TraceRecordBuilder.freshRecordId();
		String json = capability("Report").recordId(recordId).sign(keyPair.getPrivate());

		assertTrue(harness.ingest(json, ctx()).isAccepted());
		assertEquals(TraceConstants.EVENT_KIND_CAPABILITY_INVOKED,
				harness.getRecord(DOMAIN, recordId, PRODUCER).getEventKind());
	}

	@Test
	void lock9_resourceValuesAtExactlyMaxLength_accepted() {
		KeyPair keyPair = registerProducer();
		String type = "R".repeat(MAX_LENGTH);
		String recordId = TraceRecordBuilder.freshRecordId();
		String json = capability(type).recordId(recordId)
				.withField(target(type, "i".repeat(MAX_LENGTH)), "trace", "event", "target")
				.sign(keyPair.getPrivate());

		assertTrue(harness.ingest(json, ctx()).isAccepted());
		assertEquals(recordId, harness.getRecord(DOMAIN, recordId, PRODUCER).getIdentity().getRecordId());
	}

	// -- LOCK-9 / LOCK-T7: rejected shapes ---------------------------------------------------------

	/** LOCK-T7: target.resource_type differs from invocation.resource_type. */
	@Test
	void lockT7_targetResourceTypeDiffersFromInvocation_rejected() {
		KeyPair keyPair = registerProducer();
		String json = capability("Report").withField(target("Payment", "Payment::\"p-1\""), "trace", "event", "target")
				.sign(keyPair.getPrivate());

		assertRejectedInvalidAssertion(json, "invalid:trace.event.target.resource_type");
	}

	@Test
	void lockT7_targetResourceTypeDiffersByCase_rejected() {
		KeyPair keyPair = registerProducer();
		String json = capability("Report").withField(target("report", "report::\"q3\""), "trace", "event", "target")
				.sign(keyPair.getPrivate());

		assertRejectedInvalidAssertion(json, "invalid:trace.event.target.resource_type");
	}

	@Test
	void lock9_targetWithInvocationsBatch_rejected() {
		KeyPair keyPair = registerProducer();
		ObjectNode fact = obj("invocation_id", "inv-1", "action", "PublishReport", "resource_type", "Report",
				"outcome", "SUCCESS");
		String json = capability("Report").withoutField("trace", "event", "invocation")
				.withField(JsonNodeFactory.instance.arrayNode().add(fact), "trace", "event", "invocations")
				.withField(target("Report", "Report::\"q3-revenue\""), "trace", "event", "target")
				.sign(keyPair.getPrivate());

		assertRejectedInvalidAssertion(json, "forbidden:trace.event.target");
	}

	static Stream<Arguments> targetRejections() {
		return Stream.of(
				rejection("targetNotObject", b -> b.withField("Report", "trace", "event", "target"),
						"type:trace.event.target"),
				rejection("targetArray",
						b -> b.withField(JsonNodeFactory.instance.arrayNode().add(target("Report", "r-1")), "trace",
								"event", "target"),
						"type:trace.event.target"),
				rejection("missingResourceType",
						b -> b.withField(target("Report", "r-1"), "trace", "event", "target")
								.withoutField("trace", "event", "target", "resource_type"),
						"missing:trace.event.target.resource_type"),
				rejection("missingResourceId",
						b -> b.withField(target("Report", "r-1"), "trace", "event", "target")
								.withoutField("trace", "event", "target", "resource_id"),
						"missing:trace.event.target.resource_id"),
				rejection("resourceIdNotString",
						b -> b.withField(obj("resource_type", "Report").put("resource_id", 1), "trace", "event",
								"target"),
						"type:trace.event.target.resource_id"),
				rejection("emptyResourceType", b -> b.withField(target("", "r-1"), "trace", "event", "target"),
						"empty:trace.event.target.resource_type"),
				rejection("emptyResourceId", b -> b.withField(target("Report", ""), "trace", "event", "target"),
						"empty:trace.event.target.resource_id"),
				rejection("resourceIdTooLong",
						b -> b.withField(target("Report", "i".repeat(MAX_LENGTH + 1)), "trace", "event", "target"),
						"length:trace.event.target.resource_id"),
				rejection("resourceTypeTooLong",
						b -> b.withField(target("R".repeat(MAX_LENGTH + 1), "r-1"), "trace", "event", "target"),
						"length:trace.event.target.resource_type"));
	}

	private static Arguments rejection(String name, UnaryOperator<TraceRecordBuilder> mutation, String reason) {
		return Arguments.of(name, mutation, reason);
	}

	@ParameterizedTest(name = "lock9_target_{0}_rejected")
	@MethodSource("targetRejections")
	void lock9_targetMalformed_rejected(String name, UnaryOperator<TraceRecordBuilder> mutation, String reason) {
		KeyPair keyPair = registerProducer();
		String json = mutation.apply(capability("Report")).sign(keyPair.getPrivate());

		assertRejectedInvalidAssertion(json, reason);
	}

	// -- LOCK-10 / unchanged rules -----------------------------------------------------------------

	@Test
	void lock9_resourceIdInsideInvocation_stillRejected() {
		KeyPair keyPair = registerProducer();
		ObjectNode invocation = obj("action", "PublishReport", "resource_type", "Report", "outcome", "SUCCESS");
		invocation.put("resource_id", "Report::\"q3-revenue\"");
		String json = capability("Report").withField(invocation, "trace", "event", "invocation")
				.withField(target("Report", "Report::\"q3-revenue\""), "trace", "event", "target")
				.sign(keyPair.getPrivate());

		assertRejectedInvalidAssertion(json, "forbidden:trace.event.invocation.resource_id");
	}

}
