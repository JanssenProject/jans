/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.trace.retrieve;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Collections;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.jans.lock.model.trace.api.TraceRecordResponse;
import io.jans.lock.model.trace.config.TraceConfiguration;
import io.jans.lock.service.trace.testkit.TraceTestCrypto;
import io.jans.lock.util.ApiAccessConstants;

/**
 * Tests for {@link HumanIdentityRestriction}: who is restricted, which assertions count as carrying a human
 * identity, and the pseudonym.
 */
class HumanIdentityRestrictionTest {

	private static final String READONLY = ApiAccessConstants.LOCK_TRACE_READ_ACCESS;

	private static final String INVESTIGATE = ApiAccessConstants.LOCK_TRACE_INVESTIGATE_ACCESS;

	private static final String ADMIN = ApiAccessConstants.LOCK_TRACE_ADMIN_ACCESS;

	private static final String DOMAIN = "domain-a";

	private static final String ISSUER = "https://idp.example.org";

	private static final String SUB = "person-4711";

	private final ObjectMapper mapper = new ObjectMapper();

	private final HumanIdentityRestriction restriction = new HumanIdentityRestriction(TraceTestCrypto.traceKeys());

	private static TraceConfiguration config(boolean restrict) {
		TraceConfiguration config = new TraceConfiguration();
		config.setRestrictHumanIdentityForReadonly(restrict);
		return config;
	}

	private JsonNode json(String text) throws Exception {
		return mapper.readTree(text);
	}

	private static String authenticationEvent() {
		return "{\"trace\":{\"subject\":{\"human_principal\":{\"issuer\":\"" + ISSUER + "\",\"sub\":\"" + SUB
				+ "\"}},\"event\":{\"outcome\":\"success\"}}}";
	}

	private TraceRecordResponse fullResponse(String raw) throws Exception {
		TraceRecordResponse dto = new TraceRecordResponse();
		dto.setRecordId("record-1");
		dto.setProducerId("producer-1");
		dto.setContentDigest("sha256:" + "1".repeat(64));
		dto.setAssertion(json(raw));
		dto.setAssertionRaw(raw);
		return dto;
	}

	@Test
	void testAppliesTo_SettingOff_NeverRestricts() {
		assertFalse(HumanIdentityRestriction.appliesTo(config(false), Set.of(READONLY)));
		assertFalse(HumanIdentityRestriction.appliesTo(config(false), Collections.emptySet()));
	}

	@Test
	void testAppliesTo_DefaultConfiguration_ReadonlyOnlyCallerIsRestricted() {
		TraceConfiguration defaults = new TraceConfiguration();

		assertTrue(HumanIdentityRestriction.appliesTo(defaults, Set.of(READONLY)));
		assertFalse(HumanIdentityRestriction.appliesTo(defaults, Set.of(READONLY, INVESTIGATE)));
		assertFalse(HumanIdentityRestriction.appliesTo(defaults, Set.of(READONLY, ADMIN)));
	}

	@Test
	void testAppliesTo_SettingOn_ReadonlyOnlyCallerIsRestricted() {
		assertTrue(HumanIdentityRestriction.appliesTo(config(true), Set.of(READONLY)));
	}

	@Test
	void testAppliesTo_SettingOn_InvestigateOrAdminCallerIsNotRestricted() {
		assertFalse(HumanIdentityRestriction.appliesTo(config(true), Set.of(READONLY, INVESTIGATE)));
		assertFalse(HumanIdentityRestriction.appliesTo(config(true), Set.of(READONLY, ADMIN)));
		assertFalse(HumanIdentityRestriction.appliesTo(config(true), Set.of(INVESTIGATE)));
	}

	@Test
	void testAppliesTo_SettingOn_UnknownScopesAreRestricted() {
		assertTrue(HumanIdentityRestriction.appliesTo(config(true), Collections.emptySet()));
		assertTrue(HumanIdentityRestriction.appliesTo(config(true), null));
	}

	@Test
	void testCarriesHumanIdentity_PrincipalOrSponsorAnyType_IsTrue() throws Exception {
		assertTrue(HumanIdentityRestriction.carriesHumanIdentity(json(authenticationEvent())));
		assertTrue(HumanIdentityRestriction.carriesHumanIdentity(
				json("{\"trace\":{\"subject\":{\"human_sponsor\":{\"issuer\":\"i\",\"sub\":\"s\"}}}}")));
		assertTrue(HumanIdentityRestriction.carriesHumanIdentity(
				json("{\"trace\":{\"subject\":{\"human_sponsor\":\"mailto:person@example.org\"}}}")));
		assertTrue(HumanIdentityRestriction
				.carriesHumanIdentity(json("{\"x\":[{\"y\":{\"human_principal\":{}}}]}")));
	}

	@Test
	void testCarriesHumanIdentity_NoMemberOrNull_IsFalse() throws Exception {
		assertFalse(HumanIdentityRestriction.carriesHumanIdentity(
				json("{\"trace\":{\"subject\":{\"workload_id\":\"w\"},\"event\":{}}}")));
		assertFalse(HumanIdentityRestriction
				.carriesHumanIdentity(json("{\"trace\":{\"subject\":{\"human_sponsor\":null}}}")));
	}

	@Test
	void testCarriesHumanIdentity_NotAnObject_IsTrue() throws Exception {
		assertTrue(HumanIdentityRestriction.carriesHumanIdentity(null));
		assertTrue(HumanIdentityRestriction.carriesHumanIdentity(json("[]")));
		assertTrue(HumanIdentityRestriction.carriesHumanIdentity(mapper.missingNode()));
	}

	@Test
	void testRestrict_RecordWithIdentity_WithholdsTextAndMasksSub() throws Exception {
		TraceRecordResponse dto = fullResponse(authenticationEvent());

		restriction.restrict(dto, DOMAIN, dto.getAssertion());

		assertEquals(Boolean.TRUE, dto.getRestricted());
		assertNull(dto.getAssertion());
		assertNull(dto.getAssertionRaw());
		assertNull(dto.getHumanSponsor());
		assertNotNull(dto.getHumanPrincipal());
		assertEquals(ISSUER, dto.getHumanPrincipal().getIssuer());
		assertEquals(Boolean.TRUE, dto.getHumanPrincipal().getSubMasked());
		assertTrue(dto.getHumanPrincipal().getSub().matches("[0-9a-f]{64}"));
		assertNotEquals(SUB, dto.getHumanPrincipal().getSub());
		assertEquals("record-1", dto.getRecordId());
		assertEquals("sha256:" + "1".repeat(64), dto.getContentDigest());
	}

	@Test
	void testRestrict_WireFormNamesNeitherSubNorTheText() throws Exception {
		TraceRecordResponse dto = fullResponse(authenticationEvent());

		restriction.restrict(dto, DOMAIN, dto.getAssertion());

		String wire = mapper.writeValueAsString(dto);
		assertFalse(wire.contains(SUB));
		assertFalse(wire.contains("assertion"));
		assertTrue(wire.contains("\"restricted\":true"));
		assertTrue(wire.contains("\"sub_masked\":true"));
	}

	@Test
	void testRestrict_StringValuedSponsor_WithheldWithoutParsedField() throws Exception {
		String raw = "{\"trace\":{\"subject\":{\"human_sponsor\":\"mailto:person@example.org\"}}}";
		TraceRecordResponse dto = fullResponse(raw);

		restriction.restrict(dto, DOMAIN, dto.getAssertion());

		assertEquals(Boolean.TRUE, dto.getRestricted());
		assertNull(dto.getAssertionRaw());
		assertNull(dto.getHumanSponsor());
		assertNull(dto.getHumanPrincipal());
		assertFalse(mapper.writeValueAsString(dto).contains("person@example.org"));
	}

	@Test
	void testRestrict_UnparseableAssertion_IsRestricted() throws Exception {
		TraceRecordResponse dto = new TraceRecordResponse();
		dto.setAssertionRaw("{not json");

		restriction.restrict(dto, DOMAIN, null);

		assertEquals(Boolean.TRUE, dto.getRestricted());
		assertNull(dto.getAssertionRaw());
	}

	@Test
	void testRestrict_FidoCeremonyWithoutSubject_IsUnchanged() throws Exception {
		String raw = "{\"trace\":{\"event_kind\":\"FIDO_CEREMONY\",\"session_id\":\"sess-1\","
				+ "\"session_issuer\":\"https://issuer.example.com\",\"event\":{\"ceremony_type\":\"ASSERTION\","
				+ "\"ceremony_outcome\":\"SUCCESS\",\"credential_id_hash\":\"sha256:" + "c".repeat(64) + "\"}}}";
		TraceRecordResponse dto = fullResponse(raw);

		assertFalse(HumanIdentityRestriction.carriesHumanIdentity(dto.getAssertion()));
		restriction.restrict(dto, DOMAIN, dto.getAssertion());

		assertNull(dto.getRestricted());
		assertEquals(raw, dto.getAssertionRaw());
		assertEquals("sess-1", dto.getAssertion().at("/trace/session_id").asText());
		assertNull(dto.getHumanPrincipal());
	}

	@Test
	void testRestrict_RecordWithoutIdentity_IsUnchanged() throws Exception {
		String raw = "{ \"trace\" : { \"subject\":{\"workload_id\":\"w\"} } }";
		TraceRecordResponse dto = fullResponse(raw);
		JsonNode parsed = dto.getAssertion();

		restriction.restrict(dto, DOMAIN, parsed);

		assertNull(dto.getRestricted());
		assertEquals(raw, dto.getAssertionRaw());
		assertEquals(parsed, dto.getAssertion());
		assertNull(dto.getHumanPrincipal());
		assertFalse(mapper.writeValueAsString(dto).contains("restricted"));
	}

	@Test
	void testPseudonym_SameIdentityAndDomain_SameValue() throws Exception {
		TraceRecordResponse first = fullResponse(authenticationEvent());
		TraceRecordResponse second = fullResponse(authenticationEvent());

		restriction.restrict(first, DOMAIN, first.getAssertion());
		restriction.restrict(second, DOMAIN, second.getAssertion());

		assertEquals(first.getHumanPrincipal().getSub(), second.getHumanPrincipal().getSub());
	}

	@Test
	void testPseudonym_PrincipalAndSponsorOfOnePerson_SameValue() throws Exception {
		String raw = "{\"trace\":{\"subject\":{\"human_principal\":{\"issuer\":\"" + ISSUER + "\",\"sub\":\"" + SUB
				+ "\"},\"human_sponsor\":{\"issuer\":\"" + ISSUER + "\",\"sub\":\"" + SUB + "\"}}}}";
		TraceRecordResponse dto = fullResponse(raw);

		restriction.restrict(dto, DOMAIN, dto.getAssertion());

		assertEquals(dto.getHumanPrincipal().getSub(), dto.getHumanSponsor().getSub());
	}

	@Test
	void testPseudonym_DifferentSubIssuerOrDomain_DifferentValue() throws Exception {
		String base = pseudonym(DOMAIN, ISSUER, SUB);

		assertNotEquals(base, pseudonym(DOMAIN, ISSUER, SUB + "x"));
		assertNotEquals(base, pseudonym(DOMAIN, ISSUER + "/other", SUB));
		assertNotEquals(base, pseudonym("domain-b", ISSUER, SUB));
	}

	@Test
	void testPseudonym_DiffersFromInitiatorIndexKey() throws Exception {
		io.jans.lock.service.trace.store.TraceKeys keys = TraceTestCrypto.traceKeys();

		assertNotEquals(keys.initiatorKey(DOMAIN, ISSUER, SUB), keys.humanSubjectKey(DOMAIN, ISSUER, SUB));
		assertEquals(pseudonym(DOMAIN, ISSUER, SUB), keys.humanSubjectKey(DOMAIN, ISSUER, SUB));
	}

	private String pseudonym(String domain, String issuer, String sub) throws Exception {
		String raw = "{\"trace\":{\"subject\":{\"human_principal\":{\"issuer\":\"" + issuer + "\",\"sub\":\"" + sub
				+ "\"}}}}";
		TraceRecordResponse dto = fullResponse(raw);
		restriction.restrict(dto, domain, dto.getAssertion());
		return dto.getHumanPrincipal().getSub();
	}

}
