/*
 * Janssen Project software is available under the MIT License (2008). See http://opensource.org/licenses/MIT for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.fido2.service.mds;

import io.jans.fido2.exception.Fido2RuntimeException;
import io.jans.fido2.exception.Fido2TrustException;
import io.jans.fido2.model.trust.AttestationTrustDiagnostic;

/**
 * Per-thread record of the MDS outcome for the attestation being verified. The TRACE record builder reads it
 * when fido2TraceIncludeAttestationDetail is on. It only records what the existing lookup already decided; it
 * never changes whether a lookup runs or what verification accepts.
 */
// ponytail: thread-local keeps the processor signatures unchanged; pass the outcome explicitly if processors are refactored.
public final class AttestationMdsStatus {

	public static final String VERIFIED = "verified";
	public static final String NOT_IN_MDS = "not_in_mds";
	public static final String UNAVAILABLE = "unavailable";
	public static final String DISABLED = "disabled";

	private static final ThreadLocal<String> CURRENT = new ThreadLocal<>();

	private AttestationMdsStatus() {
	}

	public static void record(String status) {
		CURRENT.set(status);
	}

	/** A failed lookup is not_in_mds when the AAGUID has no TOC entry, otherwise unavailable. */
	public static void recordFailure(Fido2RuntimeException ex) {
		boolean notInMds = ex instanceof Fido2TrustException
				&& ((Fido2TrustException) ex).getDiagnostic() == AttestationTrustDiagnostic.JFS_AAGUID_NOT_IN_MDS;
		record(notInMds ? NOT_IN_MDS : UNAVAILABLE);
	}

	/** @return the outcome recorded on this thread, or null if no lookup ran */
	public static String current() {
		return CURRENT.get();
	}

	public static void clear() {
		CURRENT.remove();
	}
}
