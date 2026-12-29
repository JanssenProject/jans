/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.trace.parse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;

import io.jans.lock.model.config.AppConfiguration;
import io.jans.lock.model.trace.config.TraceConfiguration;
import io.jans.lock.service.trace.error.TraceValidationException;
import io.jans.lock.service.BaseLockServiceTest;
import io.jans.lock.service.trace.TraceConstants;

/**
 * Tests for {@link CommonAssertionValidator}: design §7.1 common-field validation. Each rule gets
 * a negative test producing the specified error id and reason, plus a positive test that the
 * design §7 example validates cleanly.
 */
class CommonAssertionValidatorTest extends BaseLockServiceTest {

	private static final ObjectMapper MAPPER = new ObjectMapper();

	@Mock
	private AppConfiguration appConfiguration;

	@InjectMocks
	private CommonAssertionValidator validator;

	private TraceConfiguration traceConfiguration;

	@BeforeEach
	void setUp() {
		MockitoAnnotations.openMocks(this);
		traceConfiguration = new TraceConfiguration();
		org.mockito.Mockito.when(appConfiguration.getTraceConfiguration()).thenReturn(traceConfiguration);
	}

	private static ObjectNode loadFixture() throws IOException {
		try (InputStream is = CommonAssertionValidatorTest.class
				.getResourceAsStream("/trace/assertions/valid-authorization-decision.json")) {
			return (ObjectNode) MAPPER.readTree(is);
		}
	}

	private static ParsedAssertion assertionOf(ObjectNode root) {
		return new ParsedAssertion(root.toString(), root);
	}

	private static JsonNode at(ObjectNode root, String... path) {
		JsonNode node = root;
		for (String segment : path) {
			node = node.get(segment);
		}
		return node;
	}

	private static void remove(ObjectNode root, String... path) {
		if (path.length == 1) {
			root.remove(path[0]);
			return;
		}
		ObjectNode parent = (ObjectNode) at(root, java.util.Arrays.copyOf(path, path.length - 1));
		parent.remove(path[path.length - 1]);
	}

	private static void set(ObjectNode root, JsonNode value, String... path) {
		if (path.length == 1) {
			root.set(path[0], value);
			return;
		}
		ObjectNode parent = (ObjectNode) at(root, java.util.Arrays.copyOf(path, path.length - 1));
		parent.set(path[path.length - 1], value);
	}

	private TraceValidationException validateAndCapture(ObjectNode root) {
		ParsedAssertion assertion = assertionOf(root);
		return assertThrows(TraceValidationException.class, () -> validator.validate(assertion));
	}

	// -- Positive path -----------------------------------------------------------------------

	@Test
	void testValidate_designExample_populatesTypedFields() throws IOException {
		ParsedAssertion assertion = assertionOf(loadFixture());

		validator.validate(assertion);

		assertEquals("cedarling-fleet-1", assertion.getProducer());
		assertEquals("cedarling-fleet-1-2026-01", assertion.getKid());
		assertEquals("9f3e9e2a-6b0e-4b2c-9f6e-3a2f7b0c9d41", assertion.getRecordId());
		assertEquals("tag:jans.io,2026:trace-v1", assertion.getEatProfile());
		assertEquals("AUTHORIZATION_DECISION", assertion.getEventKind());
		assertEquals(1781138542L, assertion.getSignedAt());
		assertEquals("exec-01JABCXYZQK8P5N9F2C7R3T4V6", assertion.getTraceExecutionId());
		assertEquals("spiffe://example.org/agent/planner", assertion.getExecutionAuthority());
		assertNotNull(assertion.getSubject());
		assertEquals("cedarling-fleet-1", assertion.getProducerChain().getProducerId());
		assertEquals("cedarling-001", assertion.getProducerChain().getProducerInstanceId());
		assertEquals("chain-01JABC9Z0K", assertion.getProducerChain().getProducerChainId());
		assertEquals(4821L, assertion.getProducerChain().getSequenceNumber());
		assertTrue(assertion.getProducerChain().getPrevRecordHash().startsWith("sha256:"));
		assertEquals(1, assertion.getParentRecordIds().size());
		assertEquals("issued_token", assertion.getParentRecordIds().get(0).getRelationshipType());
		assertNotNull(assertion.getSignature());
	}

	@Test
	void testValidate_legacyNameSemverProducer_accepted() throws IOException {
		ObjectNode root = loadFixture();
		set(root, TextNode.valueOf("cedarling-fleet-1/1.0.0"), "producer");
		set(root, TextNode.valueOf("cedarling-fleet-1/1.0.0"), "producer_chain", "producer_id");
		ParsedAssertion assertion = assertionOf(root);

		validator.validate(assertion);

		assertEquals("cedarling-fleet-1/1.0.0", assertion.getProducer());
		assertEquals("cedarling-fleet-1/1.0.0", assertion.getProducerChain().getProducerId());
	}

	@Test
	void testValidate_producerVersionAbsent_accepted() throws IOException {
		ObjectNode root = loadFixture();
		root.remove("producer_version");

		validator.validate(assertionOf(root));
	}

	@Test
	void testValidate_producerVersionValid_acceptedAndLeftInAssertion() throws IOException {
		ObjectNode root = loadFixture();
		root.set("producer_version", TextNode.valueOf("1.4.2+build.7"));
		ParsedAssertion assertion = assertionOf(root);

		validator.validate(assertion);

		assertEquals("1.4.2+build.7", assertion.getRoot().get("producer_version").textValue());
	}

	@Test
	void testValidate_producerVersionMaxLength_accepted() throws IOException {
		ObjectNode root = loadFixture();
		root.set("producer_version", TextNode.valueOf(repeat('v', 255)));

		validator.validate(assertionOf(root));
	}

	@Test
	void testValidate_producerVersionTooLong_throwsInvalidAssertionLength() throws IOException {
		ObjectNode root = loadFixture();
		root.set("producer_version", TextNode.valueOf(repeat('v', 256)));

		TraceValidationException ex = validateAndCapture(root);

		assertEquals(TraceValidationException.ERROR_INVALID_ASSERTION, ex.getErrorId());
		assertEquals("length:producer_version", ex.getReason());
	}

	@Test
	void testValidate_producerVersionEmpty_throwsInvalidAssertionLength() throws IOException {
		ObjectNode root = loadFixture();
		root.set("producer_version", TextNode.valueOf(""));

		TraceValidationException ex = validateAndCapture(root);

		assertEquals(TraceValidationException.ERROR_INVALID_ASSERTION, ex.getErrorId());
		assertEquals("length:producer_version", ex.getReason());
	}

	@ParameterizedTest
	@MethodSource("nonStringProducerVersions")
	void testValidate_producerVersionNotString_throwsInvalidAssertionType(JsonNode value) throws IOException {
		ObjectNode root = loadFixture();
		root.set("producer_version", value);

		TraceValidationException ex = validateAndCapture(root);

		assertEquals(TraceValidationException.ERROR_INVALID_ASSERTION, ex.getErrorId());
		assertEquals("type:producer_version", ex.getReason());
	}

	static Stream<Arguments> nonStringProducerVersions() {
		return Stream.of(Arguments.of(MAPPER.getNodeFactory().numberNode(1)),
				Arguments.of(MAPPER.getNodeFactory().booleanNode(true)),
				Arguments.of(MAPPER.getNodeFactory().nullNode()), Arguments.of(MAPPER.createObjectNode()),
				Arguments.of(MAPPER.createArrayNode()));
	}

	private static String repeat(char c, int count) {
		char[] chars = new char[count];
		java.util.Arrays.fill(chars, c);
		return new String(chars);
	}

	@Test
	void testValidate_ulidRecordId_accepted() throws IOException {
		ObjectNode root = loadFixture();
		set(root, TextNode.valueOf("01ARZ3NDEKTSV4RRFFQ69G5FAV"), "record_id");

		validator.validate(assertionOf(root));
	}

	@Test
	void testValidate_absentParentRecordIds_populatesEmptyList() throws IOException {
		ObjectNode root = loadFixture();
		remove(root, "parent_record_ids");

		ParsedAssertion assertion = assertionOf(root);
		validator.validate(assertion);

		assertTrue(assertion.getParentRecordIds().isEmpty());
	}

	@Test
	void testValidate_unknownTopLevelField_isPreservedNotRejected() throws IOException {
		ObjectNode root = loadFixture();
		root.set("extra_field", TextNode.valueOf("x"));

		ParsedAssertion assertion = assertionOf(root);
		validator.validate(assertion);

		assertTrue(assertion.getRoot().has("extra_field"));
	}

	@Test
	void testValidate_emptyParentRecordIdsArray_accepted() throws IOException {
		ObjectNode root = loadFixture();
		set(root, MAPPER.createArrayNode(), "parent_record_ids");

		ParsedAssertion assertion = assertionOf(root);
		validator.validate(assertion);

		assertTrue(assertion.getParentRecordIds().isEmpty());
	}

	// -- Required-field presence (generic "missing:<path>") ------------------------------------

	static Stream<Arguments> requiredFieldPaths() {
		return Stream.of(
				Arguments.of((Object) new String[] { "producer" }),
				Arguments.of((Object) new String[] { "kid" }),
				Arguments.of((Object) new String[] { "record_id" }),
				Arguments.of((Object) new String[] { "trace" }),
				Arguments.of((Object) new String[] { "trace", "eat_profile" }),
				Arguments.of((Object) new String[] { "trace", "event_kind" }),
				Arguments.of((Object) new String[] { "trace", "signed_at" }),
				Arguments.of((Object) new String[] { "trace", "trace_execution_id" }),
				Arguments.of((Object) new String[] { "trace", "execution_authority" }),
				Arguments.of((Object) new String[] { "trace", "event" }),
				Arguments.of((Object) new String[] { "producer_chain" }),
				Arguments.of((Object) new String[] { "producer_chain", "producer_id" }),
				Arguments.of((Object) new String[] { "producer_chain", "producer_instance_id" }),
				Arguments.of((Object) new String[] { "producer_chain", "producer_chain_id" }),
				Arguments.of((Object) new String[] { "producer_chain", "sequence_number" }),
				Arguments.of((Object) new String[] { "producer_chain", "prev_record_hash" }),
				Arguments.of((Object) new String[] { "signature" }));
	}

	@ParameterizedTest
	@MethodSource("requiredFieldPaths")
	void testValidate_missingRequiredField_throwsInvalidAssertionMissing(String[] path) throws IOException {
		ObjectNode root = loadFixture();
		remove(root, path);

		TraceValidationException ex = validateAndCapture(root);

		assertEquals(TraceValidationException.ERROR_INVALID_ASSERTION, ex.getErrorId());
		assertEquals("missing:" + String.join(".", path), ex.getReason());
	}

	// -- Specific-reason rules ------------------------------------------------------------------

	@Test
	void testValidate_producerBadFormat_throwsProducerMismatchFormat() throws IOException {
		ObjectNode root = loadFixture();
		set(root, TextNode.valueOf("not a valid producer"), "producer");

		TraceValidationException ex = validateAndCapture(root);

		assertEquals(TraceValidationException.ERROR_PRODUCER_MISMATCH, ex.getErrorId());
		assertEquals("producer_format", ex.getReason());
	}

	@Test
	void testValidate_producerDoesNotMatchChainProducerId_throwsProducerMismatch() throws IOException {
		ObjectNode root = loadFixture();
		set(root, TextNode.valueOf("other-producer"), "producer");

		TraceValidationException ex = validateAndCapture(root);

		assertEquals(TraceValidationException.ERROR_PRODUCER_MISMATCH, ex.getErrorId());
		assertEquals("producer_chain_mismatch", ex.getReason());
	}

	@Test
	void testValidate_recordIdNotUuidOrUlid_throwsInvalidAssertionRecordIdFormat() throws IOException {
		ObjectNode root = loadFixture();
		set(root, TextNode.valueOf("not-a-valid-record-id"), "record_id");

		TraceValidationException ex = validateAndCapture(root);

		assertEquals(TraceValidationException.ERROR_INVALID_ASSERTION, ex.getErrorId());
		assertEquals("record_id_format", ex.getReason());
	}

	@Test
	void testValidate_eatProfileMismatch_throwsUnsupportedProfile() throws IOException {
		ObjectNode root = loadFixture();
		set(root, TextNode.valueOf("tag:jans.io,2020:trace-v0"), "trace", "eat_profile");

		TraceValidationException ex = validateAndCapture(root);

		assertEquals(TraceValidationException.ERROR_UNSUPPORTED_PROFILE, ex.getErrorId());
	}

	@Test
	void testValidate_eventKindUnsupported_throwsInvalidAssertion() throws IOException {
		ObjectNode root = loadFixture();
		set(root, TextNode.valueOf("SOMETHING_ELSE"), "trace", "event_kind");

		TraceValidationException ex = validateAndCapture(root);

		assertEquals(TraceValidationException.ERROR_INVALID_ASSERTION, ex.getErrorId());
		assertEquals("event_kind_unsupported", ex.getReason());
	}

	@Test
	void testValidate_signedAtNegative_throwsInvalidAssertionRange() throws IOException {
		ObjectNode root = loadFixture();
		set(root, MAPPER.getNodeFactory().numberNode(-1L), "trace", "signed_at");

		TraceValidationException ex = validateAndCapture(root);

		assertEquals(TraceValidationException.ERROR_INVALID_ASSERTION, ex.getErrorId());
		assertEquals("range:trace.signed_at", ex.getReason());
	}

	@Test
	void testValidate_customFutureSkew_boundaryAcceptedAndNextSecondRejected() throws IOException {
		Instant now = Instant.parse("2026-06-11T00:00:00Z");
		setField(validator, "clock", Clock.fixed(now, ZoneOffset.UTC));
		traceConfiguration.setMaxFutureSkewSeconds(45);

		ObjectNode atLimit = loadFixture();
		set(atLimit, MAPPER.getNodeFactory().numberNode(now.getEpochSecond() + 45), "trace", "signed_at");
		validator.validate(assertionOf(atLimit));

		ObjectNode pastLimit = loadFixture();
		set(pastLimit, MAPPER.getNodeFactory().numberNode(now.getEpochSecond() + 46), "trace", "signed_at");
		TraceValidationException ex = validateAndCapture(pastLimit);

		assertEquals(TraceValidationException.ERROR_INVALID_ASSERTION, ex.getErrorId());
		assertEquals("signed_at_in_future", ex.getReason());
	}

	@ParameterizedTest
	@ValueSource(ints = { 0, -5 })
	void testValidate_nonPositiveFutureSkew_fallsBackToDefault(int configured) throws IOException {
		Instant now = Instant.parse("2026-06-11T00:00:00Z");
		setField(validator, "clock", Clock.fixed(now, ZoneOffset.UTC));
		traceConfiguration.setMaxFutureSkewSeconds(configured);
		long limit = now.getEpochSecond() + TraceConfiguration.DEFAULT_MAX_FUTURE_SKEW_SECONDS;

		ObjectNode atLimit = loadFixture();
		set(atLimit, MAPPER.getNodeFactory().numberNode(limit), "trace", "signed_at");
		validator.validate(assertionOf(atLimit));

		ObjectNode pastLimit = loadFixture();
		set(pastLimit, MAPPER.getNodeFactory().numberNode(limit + 1), "trace", "signed_at");
		TraceValidationException ex = validateAndCapture(pastLimit);

		assertEquals("signed_at_in_future", ex.getReason());
	}

	@Test
	void testValidate_signedAtFarInPast_acceptedNoLowerBound() throws IOException {
		Instant now = Instant.parse("2026-06-11T00:00:00Z");
		setField(validator, "clock", Clock.fixed(now, ZoneOffset.UTC));

		for (long signedAt : new long[] { 0L, 1L, now.getEpochSecond() - 10L * 365 * 24 * 3600 }) {
			ObjectNode root = loadFixture();
			set(root, MAPPER.getNodeFactory().numberNode(signedAt), "trace", "signed_at");

			validator.validate(assertionOf(root));
		}
	}

	@Test
	void testValidate_signedAtAtFutureSkewBoundary_accepted() throws IOException {
		Instant now = Instant.parse("2026-06-11T00:00:00Z");
		setField(validator, "clock", Clock.fixed(now, ZoneOffset.UTC));
		ObjectNode root = loadFixture();
		long boundary = now.getEpochSecond() + traceConfiguration.getMaxFutureSkewSeconds();
		set(root, MAPPER.getNodeFactory().numberNode(boundary), "trace", "signed_at");

		validator.validate(assertionOf(root));
	}

	@Test
	void testValidate_signedAtPastFutureSkewBoundary_throwsSignedAtInFuture() throws IOException {
		Instant now = Instant.parse("2026-06-11T00:00:00Z");
		setField(validator, "clock", Clock.fixed(now, ZoneOffset.UTC));
		ObjectNode root = loadFixture();
		long pastBoundary = now.getEpochSecond() + traceConfiguration.getMaxFutureSkewSeconds() + 1;
		set(root, MAPPER.getNodeFactory().numberNode(pastBoundary), "trace", "signed_at");

		TraceValidationException ex = validateAndCapture(root);

		assertEquals(TraceValidationException.ERROR_INVALID_ASSERTION, ex.getErrorId());
		assertEquals("signed_at_in_future", ex.getReason());
	}

	@Test
	void testValidate_traceExecutionIdEmpty_throwsInvalidAssertionEmpty() throws IOException {
		ObjectNode root = loadFixture();
		set(root, TextNode.valueOf(""), "trace", "trace_execution_id");

		TraceValidationException ex = validateAndCapture(root);

		assertEquals(TraceValidationException.ERROR_INVALID_ASSERTION, ex.getErrorId());
		assertEquals("empty:trace.trace_execution_id", ex.getReason());
	}

	@Test
	void testValidate_executionAuthorityTooLong_throwsInvalidAssertionLength() throws IOException {
		ObjectNode root = loadFixture();
		set(root, TextNode.valueOf("a".repeat(256)), "trace", "execution_authority");

		TraceValidationException ex = validateAndCapture(root);

		assertEquals(TraceValidationException.ERROR_INVALID_ASSERTION, ex.getErrorId());
		assertEquals("length:trace.execution_authority", ex.getReason());
	}

	@Test
	void testValidate_sequenceNumberZero_throwsInvalidAssertionRange() throws IOException {
		ObjectNode root = loadFixture();
		set(root, MAPPER.getNodeFactory().numberNode(0L), "producer_chain", "sequence_number");

		TraceValidationException ex = validateAndCapture(root);

		assertEquals(TraceValidationException.ERROR_INVALID_ASSERTION, ex.getErrorId());
		assertEquals("range:producer_chain.sequence_number", ex.getReason());
	}

	@Test
	void testValidate_prevRecordHashMalformed_throwsInvalidAssertion() throws IOException {
		ObjectNode root = loadFixture();
		set(root, TextNode.valueOf("not-a-hash"), "producer_chain", "prev_record_hash");

		TraceValidationException ex = validateAndCapture(root);

		assertEquals(TraceValidationException.ERROR_INVALID_ASSERTION, ex.getErrorId());
		assertEquals("prev_record_hash_format", ex.getReason());
	}

	@Test
	void testValidate_parentRecordIdsNotArray_throwsInvalidAssertion() throws IOException {
		ObjectNode root = loadFixture();
		set(root, TextNode.valueOf("not-an-array"), "parent_record_ids");

		TraceValidationException ex = validateAndCapture(root);

		assertEquals(TraceValidationException.ERROR_INVALID_ASSERTION, ex.getErrorId());
		assertEquals("parent_record_ids_format", ex.getReason());
	}

	@Test
	void testValidate_parentRecordIdEntryMissingField_throwsInvalidAssertion() throws IOException {
		ObjectNode root = loadFixture();
		ArrayNode parents = (ArrayNode) root.get("parent_record_ids");
		((ObjectNode) parents.get(0)).remove("producer_id");

		TraceValidationException ex = validateAndCapture(root);

		assertEquals(TraceValidationException.ERROR_INVALID_ASSERTION, ex.getErrorId());
		assertEquals("missing:parent_record_ids[0].producer_id", ex.getReason());
	}

	@Test
	void testValidate_signatureNotBase64Url_throwsInvalidSignatureFormat() throws IOException {
		ObjectNode root = loadFixture();
		set(root, TextNode.valueOf("not base64url!!"), "signature");

		TraceValidationException ex = validateAndCapture(root);

		assertEquals(TraceValidationException.ERROR_INVALID_SIGNATURE, ex.getErrorId());
		assertEquals("signature_format", ex.getReason());
	}

	@Test
	void testValidate_signatureWrongLength_throwsInvalidSignatureLength() throws IOException {
		ObjectNode root = loadFixture();
		set(root, TextNode.valueOf("AAEC"), "signature");

		TraceValidationException ex = validateAndCapture(root);

		assertEquals(TraceValidationException.ERROR_INVALID_SIGNATURE, ex.getErrorId());
		assertEquals("signature_length", ex.getReason());
	}

	private List<String> reservedMembersOf(ObjectNode root) {
		ParsedAssertion assertion = assertionOf(root);
		validator.validate(assertion);
		return assertion.getReservedMembers();
	}

	@Test
	void testValidate_evidenceDomainId_ignoredAndListed() throws IOException {
		ObjectNode topLevel = loadFixture();
		topLevel.set("evidence_domain_id", TextNode.valueOf("default"));
		assertEquals(List.of("evidence_domain_id"), reservedMembersOf(topLevel));

		ObjectNode inTrace = loadFixture();
		((ObjectNode) inTrace.get("trace")).set("evidence_domain_id", TextNode.valueOf("default"));
		assertEquals(List.of("trace.evidence_domain_id"), reservedMembersOf(inTrace));
	}

	@Test
	void testValidate_lockDerivedMemberAtTopLevel_ignoredAndListed() throws IOException {
		for (String member : new String[] { "cnf", "content_digest", "receipt_sequence", "key_thumbprint",
				"policy_mismatch_flag", "reserved_member_flag" }) {
			ObjectNode root = loadFixture();
			root.set(member, TextNode.valueOf("x"));

			assertEquals(List.of(member), reservedMembersOf(root));
		}
	}

	@Test
	void testValidate_lockDerivedMemberInTraceEventAndPolicy_ignoredAndListed() throws IOException {
		ObjectNode inTrace = loadFixture();
		((ObjectNode) inTrace.get("trace")).set("trust_tier", TextNode.valueOf("attested"));
		assertEquals(List.of("trace.trust_tier"), reservedMembersOf(inTrace));

		ObjectNode inEvent = loadFixture();
		((ObjectNode) inEvent.get("trace").get("event")).set("capability_resolution", TextNode.valueOf("x"));
		assertEquals(List.of("trace.event.capability_resolution"), reservedMembersOf(inEvent));

		ObjectNode inPolicy = loadFixture();
		((ObjectNode) inPolicy.get("trace")).putObject("policy").set("policy_mismatch_flag", TextNode.valueOf("x"));
		assertEquals(List.of("trace.policy.policy_mismatch_flag"), reservedMembersOf(inPolicy));
	}

	@Test
	void testValidate_lockDerivedMemberInFact_ignoredAndListed() throws IOException {
		ObjectNode root = loadFixture();
		ObjectNode event = (ObjectNode) root.get("trace").get("event");
		ObjectNode fact = event.putObject("decision");
		fact.set("capability_id", TextNode.valueOf("x"));

		assertEquals(List.of("trace.event.decision.capability_id"), reservedMembersOf(root));

		root = loadFixture();
		event = (ObjectNode) root.get("trace").get("event");
		event.remove("decision");
		event.putArray("decisions").addObject().set("late_flag", TextNode.valueOf("x"));

		assertEquals(List.of("trace.event.decisions[0].late_flag"), reservedMembersOf(root));
	}

	@Test
	void testValidate_lockDerivedMemberInInvocationFacts_ignoredAndListed() throws IOException {
		ObjectNode root = loadFixture();
		ObjectNode event = (ObjectNode) root.get("trace").get("event");
		event.putObject("invocation").set("capability_ids", TextNode.valueOf("x"));

		assertEquals(List.of("trace.event.invocation.capability_ids"), reservedMembersOf(root));

		root = loadFixture();
		event = (ObjectNode) root.get("trace").get("event");
		ArrayNode invocations = event.putArray("invocations");
		invocations.addObject().set("invocation_id", TextNode.valueOf("clean"));
		invocations.addObject().set("candidate_flag", TextNode.valueOf("x"));

		assertEquals(List.of("trace.event.invocations[1].candidate_flag"), reservedMembersOf(root));
	}

	@Test
	void testValidate_lockDerivedMemberInUnscannedLocations_notReserved() throws IOException {
		ObjectNode root = loadFixture();
		ObjectNode trace = (ObjectNode) root.get("trace");
		ObjectNode event = (ObjectNode) trace.get("event");
		ObjectNode subject = trace.putObject("subject");
		ObjectNode nested = event.putObject("decision").putObject("nested");
		for (String member : new String[] { "cnf", "content_digest", TraceConstants.DOMAIN_FIELD }) {
			((ObjectNode) root.get("producer_chain")).set(member, TextNode.valueOf("x"));
			((ObjectNode) root.get("parent_record_ids").get(0)).set(member, TextNode.valueOf("x"));
			subject.set(member, TextNode.valueOf("x"));
			((ObjectNode) event.get("tokens").get(0)).set(member, TextNode.valueOf("x"));
			nested.set(member, TextNode.valueOf("x"));
		}
		((ObjectNode) event.get("tokens").get(0)).set("cnf_key_thumbprint", TextNode.valueOf("x"));

		assertTrue(reservedMembersOf(root).isEmpty());
	}

	static Stream<String> allReservedMemberNames() {
		return Stream.concat(Stream.of(TraceConstants.DOMAIN_FIELD), TraceConstants.LOCK_DERIVED_MEMBERS.stream());
	}

	@ParameterizedTest
	@MethodSource("allReservedMemberNames")
	void testValidate_everyReservedMemberName_flaggedAtTopLevelAndInTraceEvent(String member) throws IOException {
		ObjectNode topLevel = loadFixture();
		topLevel.set(member, TextNode.valueOf("x"));
		assertEquals(List.of(member), reservedMembersOf(topLevel));

		ObjectNode inEvent = loadFixture();
		((ObjectNode) inEvent.get("trace").get("event")).set(member, TextNode.valueOf("x"));
		assertEquals(List.of("trace.event." + member), reservedMembersOf(inEvent));
	}

	@Test
	void testValidate_manyLockDerivedMembers_cappedButCounted() throws IOException {
		ObjectNode root = loadFixture();
		ObjectNode event = (ObjectNode) root.get("trace").get("event");
		event.remove("decision");
		ArrayNode decisions = event.putArray("decisions");
		for (int i = 0; i < 40; i++) {
			decisions.addObject().set("late_flag", TextNode.valueOf("x"));
		}
		ParsedAssertion assertion = assertionOf(root);

		validator.validate(assertion);

		assertEquals(TraceConstants.MAX_RESERVED_MEMBERS, assertion.getReservedMembers().size());
		assertEquals(40, assertion.getReservedMemberCount());
		assertEquals("trace.event.decisions[0].late_flag", assertion.getReservedMembers().get(0));
	}

	@Test
	void testValidate_noLockDerivedMember_emptyList() throws IOException {
		assertTrue(reservedMembersOf(loadFixture()).isEmpty());
	}

	@Test
	void testValidate_lockDerivedNameInsideTokenEntry_notReserved() throws IOException {
		ObjectNode root = loadFixture();
		ObjectNode event = (ObjectNode) root.get("trace").get("event");
		((ObjectNode) event.get("tokens").get(0)).set("cnf", TextNode.valueOf("x"));

		assertTrue(reservedMembersOf(root).isEmpty());
	}

	// -- MVP+1 kinds: per-kind execution and session rules -------------------------------------

	private static ObjectNode loadFixture(String name) throws IOException {
		try (InputStream is = CommonAssertionValidatorTest.class.getResourceAsStream("/trace/assertions/" + name)) {
			return (ObjectNode) MAPPER.readTree(is);
		}
	}

	private static ObjectNode authenticationEvent() throws IOException {
		return loadFixture("authentication_event_valid.json");
	}

	private static ObjectNode executionStarted() throws IOException {
		return loadFixture("execution_started_valid.json");
	}

	private static void addExecutionPair(ObjectNode root) {
		set(root, TextNode.valueOf("exec-1"), "trace", "trace_execution_id");
		set(root, TextNode.valueOf("spiffe://example.org/agent/planner"), "trace", "execution_authority");
	}

	@Test
	void testValidate_authenticationEventSessionPairWithoutExecutionPair_accepted() throws IOException {
		ParsedAssertion assertion = assertionOf(authenticationEvent());

		validator.validate(assertion);

		assertEquals("AUTHENTICATION_EVENT", assertion.getEventKind());
		assertNull(assertion.getTraceExecutionId());
		assertNull(assertion.getExecutionAuthority());
		assertEquals("7f3c9a", assertion.getSessionId());
		assertEquals("https://idp.example.org", assertion.getSessionIssuer());
	}

	@Test
	void testValidate_authenticationEventWithExecutionPairAndSessionPair_accepted() throws IOException {
		ObjectNode root = authenticationEvent();
		addExecutionPair(root);
		ParsedAssertion assertion = assertionOf(root);

		validator.validate(assertion);

		assertEquals("exec-1", assertion.getTraceExecutionId());
		assertEquals("spiffe://example.org/agent/planner", assertion.getExecutionAuthority());
		assertEquals("7f3c9a", assertion.getSessionId());
	}

	@Test
	void testValidate_authenticationEventOnlyExecutionId_throwsMissingExecutionAuthority() throws IOException {
		ObjectNode root = authenticationEvent();
		set(root, TextNode.valueOf("exec-1"), "trace", "trace_execution_id");

		TraceValidationException ex = validateAndCapture(root);

		assertEquals(TraceValidationException.ERROR_INVALID_ASSERTION, ex.getErrorId());
		assertEquals("missing:trace.execution_authority", ex.getReason());
	}

	@Test
	void testValidate_authenticationEventOnlyExecutionAuthority_throwsMissingExecutionId() throws IOException {
		ObjectNode root = authenticationEvent();
		set(root, TextNode.valueOf("spiffe://example.org/agent/planner"), "trace", "execution_authority");

		TraceValidationException ex = validateAndCapture(root);

		assertEquals(TraceValidationException.ERROR_INVALID_ASSERTION, ex.getErrorId());
		assertEquals("missing:trace.trace_execution_id", ex.getReason());
	}

	@Test
	void testValidate_authenticationEventExecutionIdTooLong_throwsLength() throws IOException {
		ObjectNode root = authenticationEvent();
		addExecutionPair(root);
		set(root, TextNode.valueOf("e".repeat(256)), "trace", "trace_execution_id");

		TraceValidationException ex = validateAndCapture(root);

		assertEquals("length:trace.trace_execution_id", ex.getReason());
	}

	@Test
	void testValidate_authenticationEventEmptyExecutionAuthority_throwsEmpty() throws IOException {
		ObjectNode root = authenticationEvent();
		addExecutionPair(root);
		set(root, TextNode.valueOf(""), "trace", "execution_authority");

		TraceValidationException ex = validateAndCapture(root);

		assertEquals("empty:trace.execution_authority", ex.getReason());
	}

	@Test
	void testValidate_authenticationEventMissingSessionId_throwsMissingSessionId() throws IOException {
		ObjectNode root = authenticationEvent();
		remove(root, "trace", "session_id");

		TraceValidationException ex = validateAndCapture(root);

		assertEquals(TraceValidationException.ERROR_INVALID_ASSERTION, ex.getErrorId());
		assertEquals("missing:trace.session_id", ex.getReason());
	}

	@Test
	void testValidate_authenticationEventMissingSessionIssuer_throwsMissingSessionIssuer() throws IOException {
		ObjectNode root = authenticationEvent();
		remove(root, "trace", "session_issuer");

		TraceValidationException ex = validateAndCapture(root);

		assertEquals(TraceValidationException.ERROR_INVALID_ASSERTION, ex.getErrorId());
		assertEquals("missing:trace.session_issuer", ex.getReason());
	}

	@Test
	void testValidate_executionStartedMissingSessionId_throwsMissingSessionId() throws IOException {
		ObjectNode root = executionStarted();
		remove(root, "trace", "session_id");

		TraceValidationException ex = validateAndCapture(root);

		assertEquals("missing:trace.session_id", ex.getReason());
	}

	@Test
	void testValidate_executionStartedMissingSessionIssuer_throwsMissingSessionIssuer() throws IOException {
		ObjectNode root = executionStarted();
		remove(root, "trace", "session_issuer");

		TraceValidationException ex = validateAndCapture(root);

		assertEquals("missing:trace.session_issuer", ex.getReason());
	}

	@Test
	void testValidate_executionStartedWithBothPairs_accepted() throws IOException {
		ParsedAssertion assertion = assertionOf(executionStarted());

		validator.validate(assertion);

		assertEquals("EXECUTION_STARTED", assertion.getEventKind());
		assertEquals("exec-01JABCXYZQK8P5N9F2C7R3T4V6", assertion.getTraceExecutionId());
		assertEquals("7f3c9a", assertion.getSessionId());
		assertEquals("https://idp.example.org", assertion.getSessionIssuer());
	}

	@Test
	void testValidate_executionStartedWithoutExecutionPair_throwsMissingExecutionId() throws IOException {
		ObjectNode root = executionStarted();
		remove(root, "trace", "trace_execution_id");
		remove(root, "trace", "execution_authority");

		TraceValidationException ex = validateAndCapture(root);

		assertEquals("missing:trace.trace_execution_id", ex.getReason());
	}

	@Test
	void testValidate_executionStartedOnlyExecutionId_throwsMissingExecutionAuthority() throws IOException {
		ObjectNode root = executionStarted();
		remove(root, "trace", "execution_authority");

		TraceValidationException ex = validateAndCapture(root);

		assertEquals("missing:trace.execution_authority", ex.getReason());
	}

	@ParameterizedTest
	@ValueSource(strings = { "authentication_event_valid.json", "execution_started_valid.json" })
	void testValidate_newKindSessionIdAtLimit_accepted(String fixture) throws IOException {
		ObjectNode root = loadFixture(fixture);
		set(root, TextNode.valueOf("s".repeat(255)), "trace", "session_id");
		ParsedAssertion assertion = assertionOf(root);

		validator.validate(assertion);

		assertEquals(255, assertion.getSessionId().length());
	}

	@ParameterizedTest
	@ValueSource(strings = { "authentication_event_valid.json", "execution_started_valid.json" })
	void testValidate_newKindSessionIdTooLong_throwsLength(String fixture) throws IOException {
		ObjectNode root = loadFixture(fixture);
		set(root, TextNode.valueOf("s".repeat(256)), "trace", "session_id");

		TraceValidationException ex = validateAndCapture(root);

		assertEquals(TraceValidationException.ERROR_INVALID_ASSERTION, ex.getErrorId());
		assertEquals("length:trace.session_id", ex.getReason());
	}

	@ParameterizedTest
	@ValueSource(strings = { "authentication_event_valid.json", "execution_started_valid.json" })
	void testValidate_newKindSessionIssuerNotCanonical_throwsInvalid(String fixture) throws IOException {
		ObjectNode root = loadFixture(fixture);
		set(root, TextNode.valueOf("http://idp.example.org"), "trace", "session_issuer");

		TraceValidationException ex = validateAndCapture(root);

		assertEquals("invalid:trace.session_issuer", ex.getReason());
	}

	@ParameterizedTest
	@ValueSource(strings = { "authentication_event_valid.json", "execution_started_valid.json" })
	void testValidate_newKindSessionIdEmpty_throwsEmpty(String fixture) throws IOException {
		ObjectNode root = loadFixture(fixture);
		set(root, TextNode.valueOf(""), "trace", "session_id");

		TraceValidationException ex = validateAndCapture(root);

		assertEquals("empty:trace.session_id", ex.getReason());
	}

	@ParameterizedTest
	@ValueSource(strings = { "AUTHORIZATION_DECISION", "CAPABILITY_INVOKED", "RUNTIME_EFFECT" })
	void testValidate_mvpKindWithoutExecutionPair_stillRejected(String kind) throws IOException {
		ObjectNode root = loadFixture();
		set(root, TextNode.valueOf(kind), "trace", "event_kind");
		remove(root, "trace", "trace_execution_id");
		remove(root, "trace", "execution_authority");

		TraceValidationException ex = validateAndCapture(root);

		assertEquals(TraceValidationException.ERROR_INVALID_ASSERTION, ex.getErrorId());
		assertEquals("missing:trace.trace_execution_id", ex.getReason());
	}

	@ParameterizedTest
	@ValueSource(strings = { "AUTHORIZATION_DECISION", "CAPABILITY_INVOKED", "RUNTIME_EFFECT" })
	void testValidate_mvpKindWithoutSessionPair_accepted(String kind) throws IOException {
		ObjectNode root = loadFixture();
		set(root, TextNode.valueOf(kind), "trace", "event_kind");
		ParsedAssertion assertion = assertionOf(root);

		validator.validate(assertion);

		assertNull(assertion.getSessionId());
		assertNull(assertion.getSessionIssuer());
	}

	@Test
	void testValidate_mvpKindSessionIdLongerThanExecutionIdLimit_throwsLength() throws IOException {
		ObjectNode root = loadFixture();
		set(root, TextNode.valueOf("s".repeat(256)), "trace", "session_id");
		set(root, TextNode.valueOf("https://idp.example.org"), "trace", "session_issuer");
		ParsedAssertion assertion = assertionOf(root);

		TraceValidationException ex = assertThrows(TraceValidationException.class, () -> validator.validate(assertion));

		assertEquals("length:trace.session_id", ex.getReason());
	}

	@Test
	void testValidate_mvpKindSessionIdAtExecutionIdLimit_accepted() throws IOException {
		ObjectNode root = loadFixture();
		set(root, TextNode.valueOf("s".repeat(255)), "trace", "session_id");
		set(root, TextNode.valueOf("https://idp.example.org"), "trace", "session_issuer");
		ParsedAssertion assertion = assertionOf(root);

		validator.validate(assertion);

		assertEquals(255, assertion.getSessionId().length());
		assertEquals("https://idp.example.org", assertion.getSessionIssuer());
	}

	@Test
	void testValidate_mvpKindSessionIdWithoutIssuer_stillThrowsMissingIssuer() throws IOException {
		ObjectNode root = loadFixture();
		set(root, TextNode.valueOf("7f3c9a"), "trace", "session_id");

		TraceValidationException ex = validateAndCapture(root);

		assertEquals("missing:trace.session_issuer", ex.getReason());
	}

	// -- FIDO_CEREMONY: session-scoped like AUTHENTICATION_EVENT ---------------------------------

	private static ObjectNode fidoCeremony() throws IOException {
		return loadFixture("fido_ceremony_valid.json");
	}

	@Test
	void testValidate_fidoCeremonySessionPairWithoutExecutionPair_accepted() throws IOException {
		ParsedAssertion assertion = assertionOf(fidoCeremony());

		validator.validate(assertion);

		assertEquals(TraceConstants.EVENT_KIND_FIDO_CEREMONY, assertion.getEventKind());
		assertNull(assertion.getTraceExecutionId());
		assertNull(assertion.getExecutionAuthority());
		assertNull(assertion.getSubject());
		assertEquals("sess-1", assertion.getSessionId());
		assertEquals("https://issuer.example.com", assertion.getSessionIssuer());
		assertEquals(assertion.getProducer(), assertion.getProducerChain().getProducerInstanceId());
	}

	@Test
	void testValidate_fidoCeremonyWithExecutionPairAndSessionPair_accepted() throws IOException {
		ObjectNode root = fidoCeremony();
		addExecutionPair(root);
		ParsedAssertion assertion = assertionOf(root);

		validator.validate(assertion);

		assertEquals("exec-1", assertion.getTraceExecutionId());
		assertEquals("spiffe://example.org/agent/planner", assertion.getExecutionAuthority());
		assertEquals("sess-1", assertion.getSessionId());
	}

	@Test
	void testValidate_fidoCeremonyOnlyExecutionId_throwsMissingExecutionAuthority() throws IOException {
		ObjectNode root = fidoCeremony();
		set(root, TextNode.valueOf("exec-1"), "trace", "trace_execution_id");

		TraceValidationException ex = validateAndCapture(root);

		assertEquals(TraceValidationException.ERROR_INVALID_ASSERTION, ex.getErrorId());
		assertEquals("missing:trace.execution_authority", ex.getReason());
	}

	@Test
	void testValidate_fidoCeremonyOnlyExecutionAuthority_throwsMissingExecutionId() throws IOException {
		ObjectNode root = fidoCeremony();
		set(root, TextNode.valueOf("spiffe://example.org/agent/planner"), "trace", "execution_authority");

		TraceValidationException ex = validateAndCapture(root);

		assertEquals(TraceValidationException.ERROR_INVALID_ASSERTION, ex.getErrorId());
		assertEquals("missing:trace.trace_execution_id", ex.getReason());
	}

	@ParameterizedTest
	@ValueSource(strings = { "session_id", "session_issuer" })
	void testValidate_fidoCeremonyMissingSessionMember_throwsMissing(String member) throws IOException {
		ObjectNode root = fidoCeremony();
		remove(root, "trace", member);

		TraceValidationException ex = validateAndCapture(root);

		assertEquals(TraceValidationException.ERROR_INVALID_ASSERTION, ex.getErrorId());
		assertEquals("missing:trace." + member, ex.getReason());
	}

	@Test
	void testValidate_fidoCeremonyWithoutSessionPair_throwsMissingSessionId() throws IOException {
		ObjectNode root = fidoCeremony();
		remove(root, "trace", "session_id");
		remove(root, "trace", "session_issuer");

		TraceValidationException ex = validateAndCapture(root);

		assertEquals("missing:trace.session_id", ex.getReason());
	}

	@Test
	void testValidate_fidoCeremonySessionIdAtLimit_accepted() throws IOException {
		ObjectNode root = fidoCeremony();
		set(root, TextNode.valueOf("s".repeat(255)), "trace", "session_id");
		ParsedAssertion assertion = assertionOf(root);

		validator.validate(assertion);

		assertEquals(255, assertion.getSessionId().length());
	}

	@Test
	void testValidate_fidoCeremonySessionIdTooLong_throwsLength() throws IOException {
		ObjectNode root = fidoCeremony();
		set(root, TextNode.valueOf("s".repeat(256)), "trace", "session_id");

		TraceValidationException ex = validateAndCapture(root);

		assertEquals(TraceValidationException.ERROR_INVALID_ASSERTION, ex.getErrorId());
		assertEquals("length:trace.session_id", ex.getReason());
	}

	@Test
	void testValidate_fidoCeremonySessionIdEmpty_throwsEmpty() throws IOException {
		ObjectNode root = fidoCeremony();
		set(root, TextNode.valueOf(""), "trace", "session_id");

		TraceValidationException ex = validateAndCapture(root);

		assertEquals("empty:trace.session_id", ex.getReason());
	}

	@ParameterizedTest
	@ValueSource(strings = { "http://issuer.example.com", "issuer.example.com" })
	void testValidate_fidoCeremonySessionIssuerNotCanonical_throwsInvalid(String issuer) throws IOException {
		ObjectNode root = fidoCeremony();
		set(root, TextNode.valueOf(issuer), "trace", "session_issuer");

		TraceValidationException ex = validateAndCapture(root);

		assertEquals("invalid:trace.session_issuer", ex.getReason());
	}

}
