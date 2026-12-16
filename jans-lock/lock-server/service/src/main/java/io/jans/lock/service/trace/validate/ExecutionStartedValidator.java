/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.trace.validate;

import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;

import io.jans.lock.service.trace.TraceConstants;
import io.jans.lock.service.trace.model.TokenRef;
import io.jans.lock.service.trace.parse.ParsedAssertion;

/**
 * Validates {@code EXECUTION_STARTED} records, bootstrap form (jans-auth profile, MVP+1 §6.2): a
 * {@code trace.subject.workload_id}, a {@code trace.subject.human_sponsor} object ({@code issuer},
 * {@code sub}) and a {@code trace.event.bootstrap} object carrying {@code source_token_fingerprint},
 * the token references {@code source_token_ref}, {@code issued_token_ref} and optional
 * {@code upstream_token_ref} (each following the {@code tokens[]} entry rules), the
 * {@code initial_capability_constraints} object and {@code exchange_context}. The bootstrap token
 * references are validated but not added to the token index. Decision, invocation and policy
 * members are forbidden. The execution pair and the session pair are required and checked by
 * {@code CommonAssertionValidator}.
 *
 * @author Yuriy Movchan
 */
public final class ExecutionStartedValidator implements EventKindValidator {

	@Override
	public String kind() {
		return TraceConstants.EVENT_KIND_EXECUTION_STARTED;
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

		EventKindValidationSupport.requireWorkloadSubject(trace);
		EventKindValidationSupport.requireHumanIdentity(trace.get("subject"), "human_sponsor",
				"trace.subject.human_sponsor");

		validateBootstrap(event);

		JsonNode sponsor = trace.get("subject").get("human_sponsor");
		out.initiatorIndex(sponsor.get("issuer").textValue(), sponsor.get("sub").textValue());

		List<TokenRef> tokenRefs = EventKindValidationSupport.extractTokens(event, "trace.event.tokens");
		out.tokenRefs(tokenRefs);
	}

	private static void validateBootstrap(JsonNode event) {
		String base = "trace.event.bootstrap";
		JsonNode bootstrap = EventKindValidationSupport.requireObject(event, "bootstrap", base);

		EventKindValidationSupport.requireFingerprint(bootstrap, "source_token_fingerprint",
				base + ".source_token_fingerprint");
		EventKindValidationSupport.requireTokenRef(bootstrap, "source_token_ref", base + ".source_token_ref");
		EventKindValidationSupport.optionalTokenRef(bootstrap, "upstream_token_ref", base + ".upstream_token_ref");
		EventKindValidationSupport.requireTokenRef(bootstrap, "issued_token_ref", base + ".issued_token_ref");
		EventKindValidationSupport.requireObject(bootstrap, "initial_capability_constraints",
				base + ".initial_capability_constraints");

		String exchangePath = base + ".exchange_context";
		JsonNode exchange = EventKindValidationSupport.requireObject(bootstrap, "exchange_context", exchangePath);
		for (String field : new String[] { "grant_type", "requested_token_type", "exchange_service_id" }) {
			EventKindValidationSupport.requireNonEmptyString(exchange, field, exchangePath + "." + field, null);
		}
	}

}
