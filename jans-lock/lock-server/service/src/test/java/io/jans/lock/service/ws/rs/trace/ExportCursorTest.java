/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.ws.rs.trace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import org.junit.jupiter.api.Test;

import io.jans.lock.model.error.TraceErrorResponseType;
import io.jans.lock.service.trace.error.TraceValidationException;
import io.jans.lock.service.trace.model.IndexPosition;

/**
 * Unit tests of {@link ExportCursor}.
 */
class ExportCursorTest {

	private static String raw(String text) {
		return Base64.getUrlEncoder().withoutPadding().encodeToString(text.getBytes(StandardCharsets.UTF_8));
	}

	private static void assertInvalid(String cursor) {
		TraceValidationException ex = assertThrows(TraceValidationException.class, () -> ExportCursor.decode(cursor),
				cursor);
		assertEquals(TraceErrorResponseType.INVALID_REQUEST, ex.getErrorId());
		assertEquals("invalid:cursor", ex.getReason());
	}

	@Test
	void roundTrip_returnsTheSameSequence() {
		assertEquals(1L, ExportCursor.decode(ExportCursor.encode(1L)));
		assertEquals(42L, ExportCursor.decode(ExportCursor.encode(42L)));
		assertEquals(999_999_999_999_999_999L, ExportCursor.decode(ExportCursor.encode(999_999_999_999_999_999L)));
	}

	@Test
	void encode_isBase64UrlWithoutPaddingOfPrefixedSequence() {
		assertEquals(raw("e1:7"), ExportCursor.encode(7L));
	}

	@Test
	void absentOrBlankCursor_startsAtTheBeginning() {
		assertEquals(0L, ExportCursor.decode(null));
		assertEquals(0L, ExportCursor.decode(""));
		assertEquals(0L, ExportCursor.decode("  "));
	}

	@Test
	void investigationCursor_isRejected() {
		String investigation = InvestigationCursor.encode(new IndexPosition(1_700_000_000L, "a".repeat(64)));

		assertInvalid(investigation);
	}

	@Test
	void garbage_isRejected() {
		assertInvalid("not a cursor!");
		assertInvalid("%%%");
		assertInvalid(raw("garbage"));
		assertInvalid(raw("e1:"));
		assertInvalid(raw("e1:abc"));
		assertInvalid(raw("e1:12x"));
		assertInvalid(raw("e2:5"));
		assertInvalid(raw("v1:5"));
		assertInvalid(raw("E1:5"));
		assertInvalid(raw("e1:5:6"));
		assertInvalid(raw(" e1:5"));
	}

	@Test
	void negativeValue_isRejected() {
		assertInvalid(raw("e1:-1"));
	}

	@Test
	void nineteenDigitValue_isRejected() {
		assertInvalid(raw("e1:" + "1".repeat(19)));
	}

}
