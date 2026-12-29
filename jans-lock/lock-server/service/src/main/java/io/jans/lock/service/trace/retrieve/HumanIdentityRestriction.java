/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.trace.retrieve;

import java.util.Iterator;
import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.databind.JsonNode;

import io.jans.lock.model.trace.api.TraceIdentityResponse;
import io.jans.lock.model.trace.api.TraceRecordResponse;
import io.jans.lock.model.trace.config.TraceConfiguration;
import io.jans.lock.service.trace.store.TraceKeys;
import io.jans.lock.util.ApiAccessConstants;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * The {@code restrictHumanIdentityForReadonly} switch for the {@code trace.readonly} record responses. For a caller
 * that holds neither {@code trace.investigate} nor {@code trace.admin}, a record whose assertion carries a
 * {@code human_principal} or {@code human_sponsor} member is returned without {@code assertion} and
 * {@code assertion_raw}, marked {@code restricted}, with the person as an issuer and a pseudonym of the sub. The
 * signed text is withheld as a whole and never edited in part, so a verifier never sees a modified text.
 *
 * <p>The pseudonym is the {@code hsub} key of {@link TraceKeys}: an unsalted SHA-256 over the structured input
 * {@code (evidence_domain_id, issuer, sub)}, so one person always gets the same value within a domain. A guessable
 * {@code sub} can be confirmed by hashing candidates.
 *
 * @author Yuriy Movchan
 */
@ApplicationScoped
public class HumanIdentityRestriction {

	private static final String HUMAN_PRINCIPAL = "human_principal";

	private static final String HUMAN_SPONSOR = "human_sponsor";

	@Inject
	private TraceKeys traceKeys;

	public HumanIdentityRestriction() {
	}

	public HumanIdentityRestriction(TraceKeys traceKeys) {
		this.traceKeys = traceKeys;
	}

	/**
	 * @param scopes the scopes of the caller's token; empty or unknown scopes are restricted
	 * @return {@code true} when the switch is on and the caller holds neither {@code trace.investigate} nor
	 *         {@code trace.admin}
	 */
	public static boolean appliesTo(TraceConfiguration config, Set<String> scopes) {
		if (!config.isRestrictHumanIdentityForReadonly()) {
			return false;
		}
		return scopes == null || !(scopes.contains(ApiAccessConstants.LOCK_TRACE_INVESTIGATE_ACCESS)
				|| scopes.contains(ApiAccessConstants.LOCK_TRACE_ADMIN_ACCESS));
	}

	/**
	 * @return {@code true} when {@code assertion} is not a parsed object or has a non-null
	 *         {@code human_principal} or {@code human_sponsor} member of any type at any depth
	 */
	public static boolean carriesHumanIdentity(JsonNode assertion) {
		if (assertion == null || !assertion.isObject()) {
			return true;
		}
		return containsMember(assertion);
	}

	private static boolean containsMember(JsonNode node) {
		if (node.isObject()) {
			Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
			while (fields.hasNext()) {
				Map.Entry<String, JsonNode> field = fields.next();
				if ((HUMAN_PRINCIPAL.equals(field.getKey()) || HUMAN_SPONSOR.equals(field.getKey()))
						&& !field.getValue().isNull()) {
					return true;
				}
				if (containsMember(field.getValue())) {
					return true;
				}
			}
		} else if (node.isArray()) {
			for (JsonNode element : node) {
				if (containsMember(element)) {
					return true;
				}
			}
		}
		return false;
	}

	/**
	 * Marks {@code dto} restricted and drops its assertion text when {@code assertion} carries a human identity;
	 * leaves it unchanged otherwise.
	 *
	 * @param dto       the full response of the record; its {@code assertion} and {@code assertion_raw} are cleared
	 *                  when the record is restricted
	 * @param domainId  the evidence domain of the record, a component of the pseudonym
	 * @param assertion the parsed assertion of the record, {@code null} when it did not parse
	 */
	public void restrict(TraceRecordResponse dto, String domainId, JsonNode assertion) {
		if (!carriesHumanIdentity(assertion)) {
			return;
		}
		dto.setAssertion(null);
		dto.setAssertionRaw(null);
		dto.setRestricted(Boolean.TRUE);
		if (assertion == null) {
			return;
		}
		JsonNode subject = assertion.path("trace").path("subject");
		dto.setHumanPrincipal(mask(domainId, subject.path(HUMAN_PRINCIPAL)));
		dto.setHumanSponsor(mask(domainId, subject.path(HUMAN_SPONSOR)));
	}

	private TraceIdentityResponse mask(String domainId, JsonNode identity) {
		JsonNode issuer = identity.path("issuer");
		JsonNode sub = identity.path("sub");
		if (!identity.isObject() || !issuer.isTextual() || !sub.isTextual()) {
			return null;
		}
		TraceIdentityResponse masked = new TraceIdentityResponse();
		masked.setIssuer(issuer.textValue());
		masked.setSub(traceKeys.humanSubjectKey(domainId, issuer.textValue(), sub.textValue()));
		masked.setSubMasked(Boolean.TRUE);
		return masked;
	}

}
