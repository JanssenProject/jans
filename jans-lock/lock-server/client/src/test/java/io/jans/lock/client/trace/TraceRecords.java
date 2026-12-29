/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.client.trace;

import java.util.ArrayList;
import java.util.List;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * Builds and signs MVP+1 TRACE assertions for the stand tests ({@code TraceInvestigationEndToEndTest},
 * {@code TraceFidoCeremonyStandTest}). Only the members the Lock validators require are set;
 * {@link TraceAssertions} keeps the two kinds the MVP end-to-end test uses.
 */
public final class TraceRecords {

	public static final String RELATIONSHIP_AUTHORIZED = "authorized";

	public static final String RELATIONSHIP_AUTHENTICATED_BY = "authenticated_by";

	private static final String FIDO_CEREMONY = "FIDO_CEREMONY";

	private static final ObjectMapper MAPPER = new ObjectMapper();

	private TraceRecords() {
	}

	/** A token reference as carried by {@code tokens[]} and the bootstrap members: issuer, type and jti. */
	public static final class TokenRef {

		private final String issuer;
		private final String tokenType;
		private final String jti;

		public TokenRef(String issuer, String tokenType, String jti) {
			this.issuer = issuer;
			this.tokenType = tokenType;
			this.jti = jti;
		}

		public String jti() {
			return jti;
		}

		ObjectNode toJson() {
			ObjectNode node = MAPPER.createObjectNode();
			node.put("issuer", issuer);
			node.put("token_type", tokenType);
			node.put("jti", jti);
			return node;
		}

	}

	public static Builder authenticationEvent() {
		return new Builder("AUTHENTICATION_EVENT");
	}

	public static Builder executionStarted() {
		return new Builder("EXECUTION_STARTED");
	}

	public static Builder authorizationDecision() {
		return new Builder("AUTHORIZATION_DECISION");
	}

	public static Builder capabilityInvoked() {
		return new Builder("CAPABILITY_INVOKED");
	}

	/** A {@code FIDO_CEREMONY} in the jans-fido2 form: no subject; set the session pair with {@link Builder#session}. */
	public static Builder fidoCeremony() {
		return new Builder(FIDO_CEREMONY).withoutSubject();
	}

	public static final class Builder {

		private static final String ACTION = "Acme::Action::\"Pay\"";

		private static final String RESOURCE_TYPE = "Acme::Payment";

		private final String eventKind;
		private String producer;
		private String kid;
		private String recordId;
		private long signedAt;
		private String executionId;
		private String executionAuthority;
		private String sessionIssuer;
		private String sessionId;
		private String workloadId = "spiffe://example.org/agent/trace-investigation-test";
		private String instanceId;
		private String chainId;
		private long sequenceNumber = 1L;
		private String prevRecordHash = TraceAssertions.ZERO_HASH;
		private String humanIssuer;
		private String humanSub;
		private TokenRef sourceToken;
		private TokenRef issuedToken;
		private String resourceId;
		private boolean withSubject = true;
		private String ceremonyType = "REGISTRATION";
		private String ceremonyOutcome = "SUCCESS";
		private final List<TokenRef> tokens = new ArrayList<>();
		private final List<String[]> parents = new ArrayList<>();

		private Builder(String eventKind) {
			this.eventKind = eventKind;
		}

		public Builder producer(String producer, String kid) {
			this.producer = producer;
			this.kid = kid;
			return this;
		}

		public Builder recordId(String recordId) {
			this.recordId = recordId;
			return this;
		}

		public Builder signedAt(long signedAt) {
			this.signedAt = signedAt;
			return this;
		}

		public Builder execution(String executionId, String executionAuthority) {
			this.executionId = executionId;
			this.executionAuthority = executionAuthority;
			return this;
		}

		private Builder withoutSubject() {
			this.withSubject = false;
			return this;
		}

		public Builder session(String sessionIssuer, String sessionId) {
			this.sessionIssuer = sessionIssuer;
			this.sessionId = sessionId;
			return this;
		}

		public Builder chain(String instanceId, String chainId, long sequenceNumber, String prevRecordHash) {
			this.instanceId = instanceId;
			this.chainId = chainId;
			this.sequenceNumber = sequenceNumber;
			this.prevRecordHash = prevRecordHash;
			return this;
		}

		/** The person: {@code human_principal} of an authentication event, {@code human_sponsor} of a bootstrap. */
		public Builder person(String issuer, String sub) {
			this.humanIssuer = issuer;
			this.humanSub = sub;
			return this;
		}

		public Builder bootstrapTokens(TokenRef source, TokenRef issued) {
			this.sourceToken = source;
			this.issuedToken = issued;
			return this;
		}

		/** The invoked resource: {@code event.target} of a capability invocation. */
		public Builder resource(String resourceId) {
			this.resourceId = resourceId;
			return this;
		}

		/** The {@code ceremony_type} and {@code ceremony_outcome} of a FIDO ceremony. */
		public Builder ceremony(String type, String outcome) {
			this.ceremonyType = type;
			this.ceremonyOutcome = outcome;
			return this;
		}

		public Builder tokens(List<TokenRef> tokens) {
			this.tokens.addAll(tokens);
			return this;
		}

		public Builder parent(String producerId, String parentRecordId, String relationshipType) {
			parents.add(new String[] { producerId, parentRecordId, relationshipType });
			return this;
		}

		public ObjectNode unsignedTree() {
			ObjectNode root = MAPPER.createObjectNode();
			root.put("producer", producer);
			root.put("kid", kid);
			root.put("record_id", recordId);

			ObjectNode trace = root.putObject("trace");
			trace.put("eat_profile", TraceAssertions.EAT_PROFILE);
			trace.put("event_kind", eventKind);
			trace.put("signed_at", signedAt);
			if (executionId != null) {
				trace.put("trace_execution_id", executionId);
				trace.put("execution_authority", executionAuthority);
			}
			if (sessionId != null) {
				trace.put("session_id", sessionId);
				trace.put("session_issuer", sessionIssuer);
			}
			ObjectNode subject = withSubject ? trace.putObject("subject") : MAPPER.createObjectNode();
			ObjectNode event = trace.putObject("event");
			fillKind(trace, subject, event);
			if (!tokens.isEmpty()) {
				ArrayNode array = event.putArray("tokens");
				tokens.forEach(token -> array.add(token.toJson()));
			}

			ObjectNode chain = root.putObject("producer_chain");
			chain.put("producer_id", producer);
			chain.put("producer_instance_id", instanceId);
			chain.put("producer_chain_id", chainId);
			chain.put("sequence_number", sequenceNumber);
			chain.put("prev_record_hash", prevRecordHash);

			ArrayNode parentArray = root.putArray("parent_record_ids");
			for (String[] parent : parents) {
				ObjectNode entry = parentArray.addObject();
				entry.put("producer_id", parent[0]);
				entry.put("record_id", parent[1]);
				entry.put("relationship_type", parent[2]);
			}
			return root;
		}

		private void fillKind(ObjectNode trace, ObjectNode subject, ObjectNode event) {
			switch (eventKind) {
			case "AUTHENTICATION_EVENT":
				subject.putObject("human_principal").put("issuer", humanIssuer).put("sub", humanSub);
				event.put("outcome", "SUCCESS");
				event.put("auth_method", "password");
				break;
			case "EXECUTION_STARTED":
				subject.put("workload_id", workloadId);
				subject.putObject("human_sponsor").put("issuer", humanIssuer).put("sub", humanSub);
				ObjectNode bootstrap = event.putObject("bootstrap");
				bootstrap.put("source_token_fingerprint", TraceAssertions.ZERO_HASH);
				bootstrap.set("source_token_ref", sourceToken.toJson());
				bootstrap.set("issued_token_ref", issuedToken.toJson());
				bootstrap.putObject("initial_capability_constraints");
				ObjectNode exchange = bootstrap.putObject("exchange_context");
				exchange.put("grant_type", "urn:ietf:params:oauth:grant-type:token-exchange");
				exchange.put("requested_token_type", "urn:ietf:params:oauth:token-type:id-jag");
				exchange.put("exchange_service_id", "https://example.org/exchange");
				break;
			case "AUTHORIZATION_DECISION":
				subject.put("workload_id", workloadId);
				ObjectNode decision = event.putObject("decision");
				decision.put("action", ACTION);
				decision.put("resource_type", RESOURCE_TYPE);
				decision.put("outcome", "ALLOW");
				ObjectNode policy = trace.putObject("policy");
				policy.put("policy_store_id", "https://example.org/policy-stores/payments");
				policy.put("policy_store_version", "1.0.0");
				policy.put("policy_language", "cedar");
				policy.put("policy_language_version", "4.4.0");
				policy.put("bundle_hash", TraceAssertions.ZERO_HASH);
				trace.putObject("runtime").put("pdp_id", "trace-investigation-test");
				break;
			case "CAPABILITY_INVOKED":
				subject.put("workload_id", workloadId);
				ObjectNode invocation = event.putObject("invocation");
				invocation.put("action", ACTION);
				invocation.put("resource_type", RESOURCE_TYPE);
				invocation.put("outcome", "SUCCESS");
				event.put("enforcement_point_id", "trace-investigation-test-gateway");
				if (resourceId != null) {
					ObjectNode target = event.putObject("target");
					target.put("resource_type", RESOURCE_TYPE);
					target.put("resource_id", resourceId);
				}
				break;
			case FIDO_CEREMONY:
				event.put("ceremony_type", ceremonyType);
				event.put("ceremony_outcome", ceremonyOutcome);
				break;
			default:
				throw new IllegalStateException("Unsupported event kind " + eventKind);
			}
		}

		/** @return the signed wire JSON, ready to submit */
		public String sign(TraceSigningKey key) {
			return TraceAssertions.sign(unsignedTree(), key);
		}

	}

}
