/*
 * Janssen Project software is available under the MIT License (2008). See http://opensource.org/licenses/MIT for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.fido2.service.mds;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import io.jans.fido2.exception.Fido2RuntimeException;
import io.jans.fido2.exception.Fido2TrustException;
import io.jans.fido2.model.trust.AttestationTrustDiagnostic;

class AttestationMdsStatusTest {

	@AfterEach
	void clear() {
		AttestationMdsStatus.clear();
	}

	@Test
	void noLookup_recordsNothing() {
		assertNull(AttestationMdsStatus.current());
	}

	@Test
	void aaguidMissingFromToc_isNotInMds() {
		AttestationMdsStatus.recordFailure(new Fido2TrustException(AttestationTrustDiagnostic.JFS_AAGUID_NOT_IN_MDS, "aaguid", "x"));

		assertEquals(AttestationMdsStatus.NOT_IN_MDS, AttestationMdsStatus.current());
	}

	@Test
	void otherFailure_isUnavailable() {
		AttestationMdsStatus.recordFailure(new Fido2RuntimeException("MDS down"));

		assertEquals(AttestationMdsStatus.UNAVAILABLE, AttestationMdsStatus.current());
	}

	@Test
	void verifiedDoesNotReplaceAMonitoredFailure() {
		AttestationMdsStatus.recordFailure(new Fido2RuntimeException("MDS down"));
		AttestationMdsStatus.record(AttestationMdsStatus.VERIFIED);

		assertEquals(AttestationMdsStatus.UNAVAILABLE, AttestationMdsStatus.current());
	}

	@Test
	void failureReplacesEarlierVerified() {
		AttestationMdsStatus.record(AttestationMdsStatus.VERIFIED);
		AttestationMdsStatus.recordFailure(new Fido2RuntimeException("MDS down"));

		assertEquals(AttestationMdsStatus.UNAVAILABLE, AttestationMdsStatus.current());
	}

	@Test
	void clear_removesTheAaguidToo() {
		AttestationMdsStatus.recordAaguid("adce0002-35bc-c60a-648b-0b25f1f05503");
		AttestationMdsStatus.clear();

		assertNull(AttestationMdsStatus.currentAaguid());
	}

	@Test
	void clear_removesTheOutcome() {
		AttestationMdsStatus.record(AttestationMdsStatus.VERIFIED);
		AttestationMdsStatus.clear();

		assertNull(AttestationMdsStatus.current());
	}
}
