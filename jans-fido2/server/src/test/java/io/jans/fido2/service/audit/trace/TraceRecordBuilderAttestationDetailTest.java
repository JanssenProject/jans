/*
 * Janssen Project software is available under the MIT License (2008). See http://opensource.org/licenses/MIT for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.fido2.service.audit.trace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;

class TraceRecordBuilderAttestationDetailTest {

	private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-10T10:00:00Z"), ZoneOffset.UTC);
	private static final String AAGUID = "adce0002-35bc-c60a-648b-0b25f1f05503";
	private static final TraceAttestationDetail DETAIL = new TraceAttestationDetail("packed", AAGUID, "verified");

	private static JsonNode event(boolean includeAttestation, TraceAttestationDetail detail, TraceRecordBuilder.CeremonyType type) {
		TraceRecordBuilder builder = new TraceRecordBuilder("fido-node-1", "fido-node-1", CLOCK, () -> "rec-1", false,
				includeAttestation);
		TraceRecordBuilder.Ceremony ceremony = new TraceRecordBuilder.Ceremony(type, TraceRecordBuilder.Outcome.SUCCESS,
				"sess-1", "https://issuer.example.com", "platform", null, detail);
		return builder.build(ceremony).path("trace").path("event");
	}

	@Test
	void flagOn_registrationCarriesFormatAaguidAndMdsStatus() {
		JsonNode event = event(true, DETAIL, TraceRecordBuilder.CeremonyType.REGISTRATION);

		assertEquals("packed", event.path("attestation_format").asText());
		assertEquals(AAGUID, event.path("aaguid").asText());
		assertEquals("verified", event.path("mds_status").asText());
	}

	@Test
	void flagOff_recordIsIdenticalToTheRecordWithoutAttestation() {
		JsonNode withDetail = event(false, DETAIL, TraceRecordBuilder.CeremonyType.REGISTRATION);
		JsonNode withoutDetail = event(false, null, TraceRecordBuilder.CeremonyType.REGISTRATION);

		assertEquals(withoutDetail, withDetail);
		assertTrue(withDetail.path("attestation_format").isMissingNode());
		assertTrue(withDetail.path("aaguid").isMissingNode());
		assertTrue(withDetail.path("mds_status").isMissingNode());
	}

	@Test
	void assertion_carriesNoAttestationFieldsEvenWithTheFlagOn() {
		JsonNode event = event(true, null, TraceRecordBuilder.CeremonyType.ASSERTION);

		assertTrue(event.path("attestation_format").isMissingNode());
		assertTrue(event.path("aaguid").isMissingNode());
		assertTrue(event.path("mds_status").isMissingNode());
	}

	@Test
	void nullMdsStatus_isOmittedNotWrittenAsNull() {
		JsonNode event = event(true, new TraceAttestationDetail("none", AAGUID, null),
				TraceRecordBuilder.CeremonyType.REGISTRATION);

		assertEquals("none", event.path("attestation_format").asText());
		assertTrue(event.path("mds_status").isMissingNode());
	}
}
