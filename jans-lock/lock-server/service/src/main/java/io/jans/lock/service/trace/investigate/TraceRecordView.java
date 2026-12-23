/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.trace.investigate;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.jans.lock.service.trace.TraceConstants;
import io.jans.lock.service.trace.model.StoredTraceRecord;
import io.jans.lock.service.trace.model.TokenRef;

/**
 * The members of a stored record that the link checks and the investigation views read, parsed once
 * from {@code assertionRaw} (MVP+1 §6.1 to §6.4). The record was validated at ingestion, so the parser
 * assumes the validated shape; a member that is absent, {@code null} or of another type yields
 * {@code null} (or an empty list) and never an exception. Members that do not belong to the kind of the
 * record are simply absent.
 *
 * @author Yuriy Movchan
 */
public final class TraceRecordView {

	private static final ObjectMapper MAPPER = new ObjectMapper();

	private final StoredTraceRecord record;

	private final List<ParentRef> parents;

	private final String sessionId;

	private final String sessionIssuer;

	private final String workloadId;

	private final HumanIdentity humanSponsor;

	private final HumanIdentity humanPrincipal;

	private final TokenRef issuedTokenRef;

	private final Invocation invocation;

	private final Target target;

	private final AuthenticationEvent authenticationEvent;

	private TraceRecordView(StoredTraceRecord record, JsonNode root) {
		this.record = record;
		JsonNode trace = root.path("trace");
		JsonNode subject = trace.path("subject");
		JsonNode event = trace.path("event");

		this.parents = parseParents(root.path("parent_record_ids"));
		this.sessionId = text(trace, "session_id");
		this.sessionIssuer = text(trace, "session_issuer");
		this.workloadId = text(subject, "workload_id");
		this.humanSponsor = parseIdentity(subject.path("human_sponsor"));
		this.humanPrincipal = parseIdentity(subject.path("human_principal"));
		this.issuedTokenRef = parseTokenRef(event.path("bootstrap").path("issued_token_ref"));
		this.invocation = parseInvocation(event.path("invocation"));
		this.target = parseTarget(event.path("target"));
		this.authenticationEvent = TraceConstants.EVENT_KIND_AUTHENTICATION_EVENT.equals(record.getEventKind()) ? parseAuthentication(event)
				: null;
	}

	/**
	 * @return the view of {@code record}; an unparseable {@code assertionRaw}, and a removed record that has
	 *         no assertion, yield a view with no members rather than an exception
	 */
	public static TraceRecordView of(StoredTraceRecord record) {
		Objects.requireNonNull(record, "record");
		JsonNode root;
		if (record.getAssertionRaw() == null) {
			root = MAPPER.missingNode();
		} else {
			try {
				root = MAPPER.readTree(record.getAssertionRaw());
			} catch (IOException ex) {
				root = MAPPER.missingNode();
			}
		}
		return new TraceRecordView(record, root == null ? MAPPER.missingNode() : root);
	}

	public StoredTraceRecord getRecord() {
		return record;
	}

	/** @return the {@code parent_record_ids} entries in assertion order; never {@code null} */
	public List<ParentRef> getParents() {
		return parents;
	}

	/** @return the parents whose {@code relationship_type} equals {@code relationshipType}, in order */
	public List<ParentRef> getParents(String relationshipType) {
		List<ParentRef> result = new ArrayList<>();
		for (ParentRef parent : parents) {
			if (Objects.equals(parent.getRelationshipType(), relationshipType)) {
				result.add(parent);
			}
		}
		return result;
	}

	public String getSessionId() {
		return sessionId;
	}

	public String getSessionIssuer() {
		return sessionIssuer;
	}

	/** @return {@code true} when both {@code session_id} and {@code session_issuer} are present */
	public boolean hasSessionPair() {
		return sessionId != null && sessionIssuer != null;
	}

	public String getWorkloadId() {
		return workloadId;
	}

	public HumanIdentity getHumanSponsor() {
		return humanSponsor;
	}

	public HumanIdentity getHumanPrincipal() {
		return humanPrincipal;
	}

	/** @return {@code event.bootstrap.issued_token_ref}; {@code null} when absent */
	public TokenRef getIssuedTokenRef() {
		return issuedTokenRef;
	}

	/** @return {@code event.invocation}; {@code null} when absent */
	public Invocation getInvocation() {
		return invocation;
	}

	/** @return {@code event.target}; {@code null} when absent */
	public Target getTarget() {
		return target;
	}

	/** @return the {@code AUTHENTICATION_EVENT} event members; {@code null} for other kinds */
	public AuthenticationEvent getAuthenticationEvent() {
		return authenticationEvent;
	}

	private static List<ParentRef> parseParents(JsonNode node) {
		if (!node.isArray()) {
			return Collections.emptyList();
		}
		List<ParentRef> result = new ArrayList<>(node.size());
		for (JsonNode entry : node) {
			String producerId = text(entry, "producer_id");
			String recordId = text(entry, "record_id");
			if (producerId != null && recordId != null) {
				result.add(new ParentRef(producerId, recordId, text(entry, "relationship_type")));
			}
		}
		return Collections.unmodifiableList(result);
	}

	private static HumanIdentity parseIdentity(JsonNode node) {
		if (!node.isObject()) {
			return null;
		}
		return new HumanIdentity(text(node, "issuer"), text(node, "sub"));
	}

	private static TokenRef parseTokenRef(JsonNode node) {
		if (!node.isObject()) {
			return null;
		}
		return new TokenRef(text(node, "issuer"), text(node, "token_type"), text(node, "jti"),
				text(node, "fingerprint"));
	}

	private static Invocation parseInvocation(JsonNode node) {
		if (!node.isObject()) {
			return null;
		}
		return new Invocation(text(node, "action"), text(node, "resource_type"), text(node, "outcome"));
	}

	private static Target parseTarget(JsonNode node) {
		if (!node.isObject()) {
			return null;
		}
		return new Target(text(node, "resource_type"), text(node, "resource_id"));
	}

	private static AuthenticationEvent parseAuthentication(JsonNode event) {
		if (!event.isObject()) {
			return null;
		}
		List<String> amr = new ArrayList<>();
		JsonNode amrNode = event.path("amr");
		if (amrNode.isArray()) {
			for (JsonNode value : amrNode) {
				if (value.isTextual()) {
					amr.add(value.textValue());
				}
			}
		}
		return new AuthenticationEvent(text(event, "outcome"), text(event, "auth_method"), text(event, "acr"),
				Collections.unmodifiableList(amr));
	}

	private static String text(JsonNode parent, String field) {
		JsonNode value = parent.path(field);
		return value.isTextual() ? value.textValue() : null;
	}

	/** One {@code parent_record_ids} entry. */
	public static final class ParentRef {

		private final String producerId;

		private final String recordId;

		private final String relationshipType;

		ParentRef(String producerId, String recordId, String relationshipType) {
			this.producerId = producerId;
			this.recordId = recordId;
			this.relationshipType = relationshipType;
		}

		public String getProducerId() {
			return producerId;
		}

		public String getRecordId() {
			return recordId;
		}

		public String getRelationshipType() {
			return relationshipType;
		}

		public RecordRef toRecordRef() {
			return new RecordRef(producerId, recordId);
		}

	}

	/** An {@code (issuer, sub)} pair: {@code human_sponsor} or {@code human_principal}. */
	public static final class HumanIdentity {

		private final String issuer;

		private final String sub;

		HumanIdentity(String issuer, String sub) {
			this.issuer = issuer;
			this.sub = sub;
		}

		public String getIssuer() {
			return issuer;
		}

		public String getSub() {
			return sub;
		}

		@Override
		public boolean equals(Object o) {
			if (this == o) {
				return true;
			}
			if (!(o instanceof HumanIdentity)) {
				return false;
			}
			HumanIdentity other = (HumanIdentity) o;
			return Objects.equals(issuer, other.issuer) && Objects.equals(sub, other.sub);
		}

		@Override
		public int hashCode() {
			return Objects.hash(issuer, sub);
		}

		@Override
		public String toString() {
			return "HumanIdentity [issuer=" + issuer + ", sub=" + sub + "]";
		}

	}

	/** {@code event.invocation} of a {@code CAPABILITY_INVOKED} record. */
	public static final class Invocation {

		private final String action;

		private final String resourceType;

		private final String outcome;

		Invocation(String action, String resourceType, String outcome) {
			this.action = action;
			this.resourceType = resourceType;
			this.outcome = outcome;
		}

		public String getAction() {
			return action;
		}

		public String getResourceType() {
			return resourceType;
		}

		public String getOutcome() {
			return outcome;
		}

	}

	/** {@code event.target} of a {@code CAPABILITY_INVOKED} record. */
	public static final class Target {

		private final String resourceType;

		private final String resourceId;

		Target(String resourceType, String resourceId) {
			this.resourceType = resourceType;
			this.resourceId = resourceId;
		}

		public String getResourceType() {
			return resourceType;
		}

		public String getResourceId() {
			return resourceId;
		}

	}

	/** The event members of an {@code AUTHENTICATION_EVENT} record. */
	public static final class AuthenticationEvent {

		private final String outcome;

		private final String authMethod;

		private final String acr;

		private final List<String> amr;

		AuthenticationEvent(String outcome, String authMethod, String acr, List<String> amr) {
			this.outcome = outcome;
			this.authMethod = authMethod;
			this.acr = acr;
			this.amr = amr;
		}

		public String getOutcome() {
			return outcome;
		}

		public String getAuthMethod() {
			return authMethod;
		}

		public String getAcr() {
			return acr;
		}

		public List<String> getAmr() {
			return amr;
		}

	}

}
