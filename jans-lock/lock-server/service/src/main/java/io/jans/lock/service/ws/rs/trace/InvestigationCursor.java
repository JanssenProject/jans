/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.ws.rs.trace;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.jans.lock.model.error.TraceErrorResponseType;
import io.jans.lock.service.trace.error.TraceValidationException;
import io.jans.lock.service.trace.model.IndexPosition;

/**
 * The opaque {@code cursor} of the investigation endpoints: base64url, without padding, of
 * {@code v1:<signed_at>:<record key>}, the {@link IndexPosition} of the last item of the previous page.
 * Clients pass it back unchanged; anything else, including the offset cursor of an earlier version, is
 * rejected as {@code invalid:cursor}.
 *
 * @author Yuriy Movchan
 */
final class InvestigationCursor {

	static final String REASON_INVALID = "invalid:cursor";

	private static final Pattern FORMAT = Pattern.compile("v1:(\\d{1,18}):([0-9a-f]{64})");

	private InvestigationCursor() {
	}

	static String encode(IndexPosition position) {
		String text = "v1:" + position.getSignedAt() + ":" + position.getRecordKey();
		return Base64.getUrlEncoder().withoutPadding().encodeToString(text.getBytes(StandardCharsets.UTF_8));
	}

	/**
	 * @return the position, or {@code null} for an absent cursor (the first page)
	 * @throws TraceValidationException {@code invalid:cursor} when the cursor is not one this server issues
	 */
	static IndexPosition decode(String cursor) {
		if (cursor == null || cursor.isBlank()) {
			return null;
		}
		try {
			String text = new String(Base64.getUrlDecoder().decode(cursor.trim()), StandardCharsets.UTF_8);
			Matcher matcher = FORMAT.matcher(text);
			if (!matcher.matches()) {
				throw new IllegalArgumentException("unknown cursor format");
			}
			return new IndexPosition(Long.parseLong(matcher.group(1)), matcher.group(2));
		} catch (IllegalArgumentException ex) {
			throw new TraceValidationException(TraceErrorResponseType.INVALID_REQUEST, REASON_INVALID, ex);
		}
	}

}
