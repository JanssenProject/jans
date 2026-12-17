/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.server.attestation;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import io.jans.as.model.attestation.AttestationStatus;
import io.jans.as.model.attestation.KeyBindingStrength;

/**
 * Core's binding verdict: what the signed material proves, independent of the script's policy.
 */
public class CoreBindingResult {

    private final AttestationStatus status;
    private final List<String> reasons;
    private final KeyBindingStrength keyBindingStrength;
    private final boolean keyCertified;
    private final boolean provisional;
    private final String attestedJkt;
    private final String detail;

    private CoreBindingResult(Builder builder) {
        this.status = builder.status;
        this.reasons = Collections.unmodifiableList(new ArrayList<>(builder.reasons));
        this.keyBindingStrength = builder.keyBindingStrength;
        this.keyCertified = builder.keyCertified;
        this.provisional = builder.provisional;
        this.attestedJkt = builder.attestedJkt;
        this.detail = builder.detail;
    }

    public static Builder builder() {
        return new Builder();
    }

    public AttestationStatus getStatus() {
        return status;
    }

    public List<String> getReasons() {
        return reasons;
    }

    public KeyBindingStrength getKeyBindingStrength() {
        return keyBindingStrength;
    }

    public boolean isKeyCertified() {
        return keyCertified;
    }

    public boolean isProvisional() {
        return provisional;
    }

    /**
     * Thumbprint of the key the evidence names (core-extracted), which may differ from the challenge key.
     */
    public String getAttestedJkt() {
        return attestedJkt;
    }

    public String getDetail() {
        return detail;
    }

    @Override
    public String toString() {
        return "CoreBindingResult{status=" + status + ", reasons=" + reasons + ", keyBindingStrength=" + keyBindingStrength
                + ", keyCertified=" + keyCertified + ", provisional=" + provisional + ", detail='" + detail + "'}";
    }

    public static class Builder {
        private AttestationStatus status = AttestationStatus.CONTRAINDICATED;
        private final List<String> reasons = new ArrayList<>();
        private KeyBindingStrength keyBindingStrength = KeyBindingStrength.NONE;
        private boolean keyCertified;
        private boolean provisional;
        private String attestedJkt;
        private String detail;

        public Builder status(AttestationStatus status) {
            this.status = status;
            return this;
        }

        public Builder reason(String reason) {
            if (reason != null && !reasons.contains(reason)) {
                reasons.add(reason);
            }
            return this;
        }

        public Builder keyBindingStrength(KeyBindingStrength keyBindingStrength) {
            this.keyBindingStrength = keyBindingStrength;
            return this;
        }

        public Builder keyCertified(boolean keyCertified) {
            this.keyCertified = keyCertified;
            return this;
        }

        public Builder provisional(boolean provisional) {
            this.provisional = provisional;
            return this;
        }

        public Builder attestedJkt(String attestedJkt) {
            this.attestedJkt = attestedJkt;
            return this;
        }

        public Builder detail(String detail) {
            this.detail = detail;
            return this;
        }

        public CoreBindingResult build() {
            return new CoreBindingResult(this);
        }
    }
}
