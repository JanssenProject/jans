/*
 * Janssen Project software is available under the MIT License (2008). See http://opensource.org/licenses/MIT for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.fido2.service.audit.trace;

/** Attestation facts of one registration, written into a TRACE record when fido2TraceIncludeAttestationDetail is on. */
public final class TraceAttestationDetail {

	private final String format;
	private final String aaguid;
	private final String mdsStatus;

	/**
	 * @param format attestation format (fmt), e.g. packed or none; may be null
	 * @param aaguid authenticator AAGUID in 8-4-4-4-12 hex form; may be null
	 * @param mdsStatus one of verified, not_in_mds, unavailable, disabled; null when no lookup ran
	 */
	public TraceAttestationDetail(String format, String aaguid, String mdsStatus) {
		this.format = format;
		this.aaguid = aaguid;
		this.mdsStatus = mdsStatus;
	}

	String getFormat() {
		return format;
	}

	String getAaguid() {
		return aaguid;
	}

	String getMdsStatus() {
		return mdsStatus;
	}
}
