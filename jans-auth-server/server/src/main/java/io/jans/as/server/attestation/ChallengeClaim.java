/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.server.attestation;

import io.jans.as.model.attestation.AttestationReason;
import io.jans.as.persistence.model.attestation.AttestationChallenge;

/**
 * Outcome of claiming a challenge ({@code pending -> processing}).
 */
public class ChallengeClaim {

    public enum Outcome {
        CLAIMED(null),
        UNKNOWN(AttestationReason.CHALLENGE_UNKNOWN),
        USED(AttestationReason.CHALLENGE_USED),
        EXPIRED(AttestationReason.CHALLENGE_EXPIRED),
        IN_PROGRESS(AttestationReason.CHALLENGE_IN_PROGRESS);

        private final String reason;

        Outcome(String reason) {
            this.reason = reason;
        }

        public String getReason() {
            return reason;
        }

        /**
         * A fresh challenge is returned for unknown, used and expired challenges, never for one in progress (so a
         * replay cannot farm nonces).
         */
        public boolean offersFreshChallenge() {
            return this == UNKNOWN || this == USED || this == EXPIRED;
        }
    }

    private final Outcome outcome;
    private final AttestationChallenge challenge;

    private ChallengeClaim(Outcome outcome, AttestationChallenge challenge) {
        this.outcome = outcome;
        this.challenge = challenge;
    }

    public static ChallengeClaim of(Outcome outcome, AttestationChallenge challenge) {
        return new ChallengeClaim(outcome, challenge);
    }

    public Outcome getOutcome() {
        return outcome;
    }

    public AttestationChallenge getChallenge() {
        return challenge;
    }

    public boolean isClaimed() {
        return outcome == Outcome.CLAIMED;
    }
}
