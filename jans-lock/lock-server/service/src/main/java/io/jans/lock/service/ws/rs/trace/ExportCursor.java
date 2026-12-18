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

/**
 * The opaque {@code cursor} of the bulk export endpoint: base64url, without padding, of
 * {@code e1:<receipt_sequence>}, the receipt sequence of the last record of the previous page. Clients
 * pass it back unchanged; anything else, including an investigation cursor, is rejected as
 * {@code invalid:cursor}.
 *
 * @author Yuriy Movchan
 */
final class ExportCursor {

	static final String REASON_INVALID = "invalid:cursor";

	private static final Pattern FORMAT = Pattern.compile("e1:(\\d{1,18})");

	private ExportCursor() {
	}

	static String encode(long receiptSequence) {
		String text = "e1:" + receiptSequence;
		return Base64.getUrlEncoder().withoutPadding().encodeToString(text.getBytes(StandardCharsets.UTF_8));
	}

	/**
	 * @return the receipt sequence after which the page starts, or {@code 0} for an absent cursor (the first
	 *         page)
	 * @throws TraceValidationException {@code invalid:cursor} when the cursor is not one this server issues
	 */
	static long decode(String cursor) {
		if (cursor == null || cursor.isBlank()) {
			return 0L;
		}
		try {
			String text = new String(Base64.getUrlDecoder().decode(cursor.trim()), StandardCharsets.UTF_8);
			Matcher matcher = FORMAT.matcher(text);
			if (!matcher.matches()) {
				throw new IllegalArgumentException("unknown cursor format");
			}
			return Long.parseLong(matcher.group(1));
		} catch (IllegalArgumentException ex) {
			throw new TraceValidationException(TraceErrorResponseType.INVALID_REQUEST, REASON_INVALID, ex);
		}
	}

}
