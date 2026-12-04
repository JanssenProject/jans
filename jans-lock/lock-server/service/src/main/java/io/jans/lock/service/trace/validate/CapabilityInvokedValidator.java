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
 * Validates {@code CAPABILITY_INVOKED} records (design §7.1, §7.2): a PEP/gateway
 * invocation signing exactly one of a singular {@code invocation} or a batch {@code invocations[]}
 * of capability facts ({@code action}, {@code resource_type}, an {@code outcome} of {@code SUCCESS}
 * or {@code FAILURE} (GovOps profile §8); no resource id and no record-level outcome), a
 * {@code trace.subject.workload_id} and {@code enforcement_point_id}. The optional operation-binding
 * digests {@code request_digest}, {@code tool_call_digest} and {@code result_digest} are validated
 * when present. {@code trace.policy} is optional: an enforcement point that knows the policy store
 * it enforced under can sign it, and it is then validated like a decision's.
 *
 * @author Yuriy Movchan
 */
public final class CapabilityInvokedValidator implements EventKindValidator {

	@Override
	public String kind() {
		return TraceConstants.EVENT_KIND_CAPABILITY_INVOKED;
	}

	@Override
	public void validate(ParsedAssertion assertion, CorrelationInputs.Builder out) {
		JsonNode trace = assertion.getRoot().get("trace");
		JsonNode event = trace.get("event");

		EventKindValidationSupport.requireWorkloadSubject(trace);
		EventKindValidationSupport.requireCapabilityFacts(event, "invocation", "invocations", "invocation_id",
				EventKindValidationSupport.INVOCATION_OUTCOMES);
		EventKindValidationSupport.requireNonEmptyString(event, "enforcement_point_id",
				"trace.event.enforcement_point_id", null);

		EventKindValidationSupport.optionalDigests(event, "request_digest", "tool_call_digest", "result_digest");

		validateOptionalTarget(event);
		if (EventKindValidationSupport.present(event, "target")) {
			JsonNode target = event.get("target");
			out.resourceIndex(target.get("resource_type").textValue(), target.get("resource_id").textValue());
		}

		if (EventKindValidationSupport.present(trace, "policy")) {
			out.policy(AuthorizationDecisionValidator.validatePolicy(trace));
		}

		List<TokenRef> tokenRefs = EventKindValidationSupport.extractTokens(event, "trace.event.tokens");

		out.tokenRefs(tokenRefs);
	}

	/**
	 * Validates the optional {@code trace.event.target} (LOCK-9): a resource object with non-empty
	 * {@code resource_type} and {@code resource_id}, each at most
	 * {@value EventKindValidationSupport#MAX_FACT_TEXT_LENGTH} characters. It is allowed only with the
	 * singular {@code invocation}, and its {@code resource_type} must equal the invocation's.
	 */
	private static void validateOptionalTarget(JsonNode event) {
		if (!EventKindValidationSupport.present(event, "target")) {
			return;
		}
		String path = TraceConstants.TRACE_EVENT_PATH + "target";
		JsonNode target = EventKindValidationSupport.requireObject(event, "target", path);
		if (EventKindValidationSupport.present(event, "invocations")) {
			throw new TraceValidationException(TraceValidationException.ERROR_INVALID_ASSERTION, "forbidden:" + path);
		}
		String targetType = EventKindValidationSupport.requireNonEmptyString(target, "resource_type",
				path + ".resource_type", EventKindValidationSupport.MAX_FACT_TEXT_LENGTH);
		EventKindValidationSupport.requireNonEmptyString(target, "resource_id", path + ".resource_id",
				EventKindValidationSupport.MAX_FACT_TEXT_LENGTH);
		String invocationType = event.get("invocation").get("resource_type").textValue();
		if (!targetType.equals(invocationType)) {
			throw new TraceValidationException(TraceValidationException.ERROR_INVALID_ASSERTION,
					"invalid:" + path + ".resource_type");
		}
	}

}
