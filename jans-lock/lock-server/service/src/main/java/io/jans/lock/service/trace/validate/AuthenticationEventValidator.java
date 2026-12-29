/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.trace.validate;

import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;

import io.jans.lock.service.trace.TraceConstants;
import io.jans.lock.service.trace.error.TraceValidationException;
import io.jans.lock.service.trace.model.TokenRef;
import io.jans.lock.service.trace.parse.ParsedAssertion;

/**
 * Validates {@code AUTHENTICATION_EVENT} records (jans-auth profile, MVP+1 §6.1): a required
 * {@code outcome} of {@code SUCCESS} or {@code FAILURE} and {@code auth_method}, optional
 * {@code acr} and {@code amr[]}, and a {@code trace.subject.human_principal} ({@code issuer},
 * {@code sub}) that is required on {@code SUCCESS} and validated when present on {@code FAILURE}.
 * Decision, invocation and policy members are forbidden. The execution pair is optional and the
 * session pair is required; both are checked by {@code CommonAssertionValidator}.
 *
 * @author Yuriy Movchan
 */
public final class AuthenticationEventValidator implements EventKindValidator {

	private static final String OUTCOME_SUCCESS = "SUCCESS";

	@Override
	public String kind() {
		return TraceConstants.EVENT_KIND_AUTHENTICATION_EVENT;
	}

	@Override
	public void validate(ParsedAssertion assertion, CorrelationInputs.Builder out) {
		JsonNode trace = assertion.getRoot().get("trace");
		JsonNode event = trace.get("event");

		EventKindValidationSupport.forbidField(event, "decision", "trace.event.decision");
		EventKindValidationSupport.forbidField(event, "decisions", "trace.event.decisions");
		EventKindValidationSupport.forbidField(event, "invocation", "trace.event.invocation");
		EventKindValidationSupport.forbidField(event, "invocations", "trace.event.invocations");
		EventKindValidationSupport.forbidField(trace, "policy", "trace.policy");

		String outcome = EventKindValidationSupport.requireEnum(event, "outcome", "trace.event.outcome",
				EventKindValidationSupport.INVOCATION_OUTCOMES);
		EventKindValidationSupport.requireNonEmptyString(event, "auth_method", "trace.event.auth_method", null);
		EventKindValidationSupport.optionalString(event, "acr", "trace.event.acr");
		validateAmr(event);

		validateHumanPrincipal(trace, OUTCOME_SUCCESS.equals(outcome));

		List<TokenRef> tokenRefs = EventKindValidationSupport.extractTokens(event, "trace.event.tokens");
		out.tokenRefs(tokenRefs);
	}

	private static void validateAmr(JsonNode event) {
		if (!EventKindValidationSupport.present(event, "amr")) {
			return;
		}
		JsonNode amr = event.get("amr");
		if (!amr.isArray()) {
			throw new TraceValidationException(TraceValidationException.ERROR_INVALID_ASSERTION,
					"type:trace.event.amr");
		}
		for (int i = 0; i < amr.size(); i++) {
			if (!amr.get(i).isTextual()) {
				throw new TraceValidationException(TraceValidationException.ERROR_INVALID_ASSERTION,
						"type:trace.event.amr[" + i + "]");
			}
		}
	}

	private static void validateHumanPrincipal(JsonNode trace, boolean required) {
		JsonNode subject = trace.get("subject");
		boolean subjectPresent = EventKindValidationSupport.present(trace, "subject");
		if (subjectPresent && !subject.isObject()) {
			throw new TraceValidationException(TraceValidationException.ERROR_INVALID_ASSERTION, "type:trace.subject");
		}
		if (subjectPresent && EventKindValidationSupport.present(subject, "human_principal")) {
			EventKindValidationSupport.requireHumanIdentity(subject, "human_principal",
					"trace.subject.human_principal");
			return;
		}
		if (required) {
			throw new TraceValidationException(TraceValidationException.ERROR_INVALID_ASSERTION,
					"missing:trace.subject.human_principal");
		}
	}

}
