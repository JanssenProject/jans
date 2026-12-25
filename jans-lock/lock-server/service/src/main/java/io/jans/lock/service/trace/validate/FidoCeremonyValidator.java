/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.trace.validate;

import com.fasterxml.jackson.databind.JsonNode;

import io.jans.lock.service.trace.TraceConstants;
import io.jans.lock.service.trace.parse.ParsedAssertion;

/**
 * Validates {@code FIDO_CEREMONY} records (design "Event-Kind-Specific Schemas", Jans FIDO Server
 * WebAuthn ceremony; session-scoped in the MVP+1 profile): a required
 * {@code ceremony_type} of {@code REGISTRATION} or {@code ASSERTION} and a required
 * {@code ceremony_outcome} of {@code SUCCESS}, {@code FAILURE} or {@code ABANDONED}, both matched
 * case-sensitively. The optional members {@code authenticator_attachment}, {@code credential_id_hash},
 * {@code attestation_format}, {@code aaguid} and {@code mds_status} are accepted without a format
 * check. Decision, invocation and policy members are forbidden, and so is {@code tokens[]}: the kind
 * carries no token references, and an unchecked {@code tokens[]} would bypass the raw-token check. A
 * signed {@code capability_ids} is a Lock-derived member: ignored and flagged, never rejected. The
 * execution pair is optional and the session pair is required; both are checked by
 * {@code CommonAssertionValidator}.
 *
 * @author Yuriy Movchan
 */
public final class FidoCeremonyValidator implements EventKindValidator {

	@Override
	public String kind() {
		return TraceConstants.EVENT_KIND_FIDO_CEREMONY;
	}

	@Override
	public void validate(ParsedAssertion assertion, CorrelationInputs.Builder out) {
		JsonNode trace = assertion.getRoot().get("trace");
		JsonNode event = trace.get("event");

		EventKindValidationSupport.forbidField(event, "decision", "trace.event.decision");
		EventKindValidationSupport.forbidField(event, "decisions", "trace.event.decisions");
		EventKindValidationSupport.forbidField(event, "invocation", "trace.event.invocation");
		EventKindValidationSupport.forbidField(event, "invocations", "trace.event.invocations");
		EventKindValidationSupport.forbidField(event, "tokens", "trace.event.tokens");
		EventKindValidationSupport.forbidField(trace, "policy", "trace.policy");

		EventKindValidationSupport.requireEnum(event, "ceremony_type", "trace.event.ceremony_type",
				EventKindValidationSupport.CEREMONY_TYPES);
		EventKindValidationSupport.requireEnum(event, "ceremony_outcome", "trace.event.ceremony_outcome",
				EventKindValidationSupport.CEREMONY_OUTCOMES);
	}

}
