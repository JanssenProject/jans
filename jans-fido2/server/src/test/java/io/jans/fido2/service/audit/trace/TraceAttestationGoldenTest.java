/*
 * Janssen Project software is available under the MIT License (2008). See http://opensource.org/licenses/MIT for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.fido2.service.audit.trace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.InputStream;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Golden records for registration attestation detail, one per format (packed, none, fido-u2f). The builder receives
 * only the format, AAGUID and MDS status, never certificates, so the golden records must hold no certificate material.
 * Inputs are synthetic; end-to-end coverage through real attestation objects is not part of this test.
 */
class TraceAttestationGoldenTest {

	private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-10T10:00:00Z"), ZoneOffset.UTC);

	private static JsonNode record(TraceAttestationDetail detail, boolean includeAttestationDetail) {
		TraceRecordBuilder builder = new TraceRecordBuilder("fido-node-1", "fido-node-1", CLOCK, () -> "rec-1", false,
				includeAttestationDetail);
		TraceRecordBuilder.Ceremony ceremony = new TraceRecordBuilder.Ceremony(TraceRecordBuilder.CeremonyType.REGISTRATION,
				TraceRecordBuilder.Outcome.SUCCESS, "sess-1", "https://issuer.example.com", "platform", null, detail);
		return builder.build(ceremony);
	}

	/** Round-trips through text so int and long numbers with the same value compare equal. */
	private static JsonNode asText(JsonNode node) throws Exception {
		return new ObjectMapper().readTree(node.toString());
	}

	private static JsonNode golden(String name) throws Exception {
		try (InputStream in = TraceAttestationGoldenTest.class.getResourceAsStream(name)) {
			return new ObjectMapper().readTree(in);
		}
	}

	private static void assertNoCertificateMaterial(JsonNode record) {
		String text = record.toString();
		assertFalse(text.contains("x5c"), "no x5c");
		assertFalse(text.contains("BEGIN CERTIFICATE"), "no PEM");
		assertFalse(text.contains("certificate"), "no certificate field");
	}

	@Test
	void packed_matchesGoldenRecord() throws Exception {
		JsonNode actual = record(new TraceAttestationDetail("packed", "adce0002-35bc-c60a-648b-0b25f1f05503", "verified"), true);

		assertEquals(golden("attestation-detail-packed.json"), asText(actual));
		assertNoCertificateMaterial(actual);
	}

	@Test
	void none_matchesGoldenRecordWithoutMdsStatus() throws Exception {
		JsonNode actual = record(new TraceAttestationDetail("none", "00000000-0000-0000-0000-000000000000", null), true);

		assertEquals(golden("attestation-detail-none.json"), asText(actual));
		assertNoCertificateMaterial(actual);
	}

	@Test
	void fidoU2f_matchesGoldenRecord() throws Exception {
		JsonNode actual = record(new TraceAttestationDetail("fido-u2f", "fa2b99dc-9e39-4257-8f92-4a30d23c4118", "not_in_mds"), true);

		assertEquals(golden("attestation-detail-fido-u2f.json"), asText(actual));
		assertNoCertificateMaterial(actual);
	}

	@Test
	void flagOff_everyFormatProducesTheSameRecordAsWithoutAttestation() {
		JsonNode without = record(null, false);

		assertEquals(without, record(new TraceAttestationDetail("packed", "adce0002-35bc-c60a-648b-0b25f1f05503", "verified"), false));
		assertEquals(without, record(new TraceAttestationDetail("none", "00000000-0000-0000-0000-000000000000", null), false));
		assertEquals(without, record(new TraceAttestationDetail("fido-u2f", "fa2b99dc-9e39-4257-8f92-4a30d23c4118", "not_in_mds"), false));
	}
}
