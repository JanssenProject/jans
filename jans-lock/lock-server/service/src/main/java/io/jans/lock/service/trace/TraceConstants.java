/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.trace;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Pattern;

import io.jans.lock.trace.crypto.TraceHashes;

/**
 * Shared TRACE wire-format constants: the EAT profile tag, the {@code sha256:<64 hex>} hash
 * format, the event-kind catalog (design §7.2) with its session-scoped subset, and the two field
 * names Lock treats specially on every incoming assertion.
 *
 * @author Yuriy Movchan
 */
public final class TraceConstants {

	/** {@code trace.eat_profile} value the MVP accepts (design §7.1). */
	public static final String EAT_PROFILE = "tag:jans.io,2026:trace-v1";

	/** Alias of {@link TraceHashes#RECEIPT_PROFILE}. */
	public static final String RECEIPT_PROFILE = TraceHashes.RECEIPT_PROFILE;

	/** Alias of {@link TraceHashes#SHA256_PREFIX}. */
	public static final String HASH_PREFIX = TraceHashes.SHA256_PREFIX;

	/** Alias of {@link TraceHashes#ZERO_HASH}. */
	public static final String ZERO_HASH = TraceHashes.ZERO_HASH;

	/** Matches the full {@code sha256:<64 lowercase hex>} hash format used throughout TRACE. */
	public static final Pattern HASH_PATTERN = Pattern.compile("^" + Pattern.quote(HASH_PREFIX) + "[0-9a-f]{64}$");

	/**
	 * Opaque stable producer id: 1 to 255 ASCII characters, starting with a letter or
	 * digit, then letters, digits and {@code . _ : / -}. Lock does not interpret the value, never
	 * normalizes it and compares it byte-for-byte; software version travels separately in the
	 * signed {@code producer_version} member. Shared by assertion validation and by producer-key and
	 * producer-chain registration, so a registered producer id can always appear in a signed
	 * assertion.
	 */
	public static final Pattern PRODUCER_PATTERN = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._:/-]{0,254}$");

	/** Name of the optional top-level signed member that carries the producer software version. */
	public static final String PRODUCER_VERSION_FIELD = "producer_version";

	/** Maximum length of the {@code producer_version} member. */
	public static final int MAX_PRODUCER_VERSION_LENGTH = 255;

	/** {@code trace.event_kind}: an authorization decision by a PDP such as Cedarling. */
	public static final String EVENT_KIND_AUTHORIZATION_DECISION = "AUTHORIZATION_DECISION";

	/** {@code trace.event_kind}: a capability invocation by a PEP or gateway. */
	public static final String EVENT_KIND_CAPABILITY_INVOKED = "CAPABILITY_INVOKED";

	/** {@code trace.event_kind}: an observed runtime effect. */
	public static final String EVENT_KIND_RUNTIME_EFFECT = "RUNTIME_EFFECT";

	/** {@code trace.event_kind}: a human authentication event; its execution pair is optional. */
	public static final String EVENT_KIND_AUTHENTICATION_EVENT = "AUTHENTICATION_EVENT";

	/** {@code trace.event_kind}: the start of an execution (bootstrap). */
	public static final String EVENT_KIND_EXECUTION_STARTED = "EXECUTION_STARTED";

	/** {@code trace.event_kind}: a WebAuthn registration or assertion ceremony; its execution pair is optional. */
	public static final String EVENT_KIND_FIDO_CEREMONY = "FIDO_CEREMONY";

	public static final String RELATIONSHIP_AUTHENTICATED_BY = "authenticated_by";

	/** The event-kind catalog (design §7.2 and the MVP+1 kinds); no other value is accepted. */
	public static final Set<String> EVENT_KINDS = Collections.unmodifiableSet(new LinkedHashSet<>(
			Arrays.asList(EVENT_KIND_AUTHORIZATION_DECISION, EVENT_KIND_CAPABILITY_INVOKED, EVENT_KIND_RUNTIME_EFFECT,
					EVENT_KIND_AUTHENTICATION_EVENT, EVENT_KIND_EXECUTION_STARTED, EVENT_KIND_FIDO_CEREMONY)));

	/**
	 * Session-scoped kinds of the MVP+1 profile: the session pair ({@code session_id},
	 * {@code session_issuer}) is required and the execution pair is optional, but only as a whole. A
	 * record of these kinds without the execution pair belongs to no execution; it is not an
	 * unattributed record and carries no {@code unattributed_flag}.
	 */
	public static final Set<String> SESSION_SCOPED_EVENT_KINDS = Collections.unmodifiableSet(
			new LinkedHashSet<>(Arrays.asList(EVENT_KIND_AUTHENTICATION_EVENT, EVENT_KIND_FIDO_CEREMONY)));

	/** Signature algorithm recorded in {@code verification.algorithm}. */
	public static final String SIGNATURE_ALGORITHM = "Ed25519";

	/** Name of the top-level signature field, excluded from the JCS signature input. */
	public static final String SIGNATURE_FIELD = "signature";

	/** Most Lock-derived member paths kept, logged, stored and returned for one record. */
	public static final int MAX_RESERVED_MEMBERS = 32;

	/**
	 * Most distinct keys one record may store in each of the multi-valued key columns
	 * {@code jansTraceTokenKeys} and {@code jansTraceIdxKeys}, counted per column. It comes from the MySQL
	 * multi-valued index on each column: with 64-character keys one row holds at most 82 keys per column
	 * ({@code innodb_page_size=16384}, 5270 bytes of key data), and MySQL rejects an {@code INSERT} of a
	 * row above it, which fails the whole batch statement. The cap leaves a margin below that limit. Lock
	 * applies it on every database so a record is accepted or rejected the same way everywhere.
	 */
	public static final int MAX_KEYS_PER_COLUMN = 64;

	/** Path prefix of members of {@code trace.event}, used in error reasons and reserved-member paths. */
	public static final String TRACE_EVENT_PATH = "trace.event.";

	/** Name of the partition field Lock derives; a producer-supplied value is ignored and flagged. */
	public static final String DOMAIN_FIELD = "evidence_domain_id";

	/**
	 * Members Lock derives, assigns or resolves itself (design §4.1, §10; GovOps profile §1, §12).
	 * A producer that signs any of them has the member ignored and the record flagged with
	 * {@code reserved_member_flag}; see {@code CommonAssertionValidator}. {@link #DOMAIN_FIELD} is
	 * handled the same way but listed separately. The profile names no members for the
	 * verification vector or the settlement, completeness, assurance, lineage, delegation,
	 * instance-binding and external-anchor assessments, so none is listed for them.
	 */
	public static final Set<String> LOCK_DERIVED_MEMBERS = Collections.unmodifiableSet(new LinkedHashSet<>(Arrays.asList(
			"content_digest", "receipt_sequence", "received_at", "prev_receipt_hash",
			"coverage_gap_flag", "chain_link_failure_flag", "equivocation_flag", "late_flag",
			"policy_mismatch_flag", "reserved_member_flag", "unattributed_flag", "candidate_flag",
			"key_resolved", "key_temporally_valid", "key_not_revoked", "key_authorized_for_producer",
			"producer_authorized_for_claim", "key_thumbprint", "key_authorization_ref", "verified_at",
			"trust_tier", "capability_resolution", "capability_id", "capability_ids", "cnf")));

	private TraceConstants() {
	}

}
