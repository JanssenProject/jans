/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.server.service.external.context;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.jans.as.model.attestation.AttestationStatus;

/**
 * What the attestation script reports: its policy verdict and descriptive appraisal data. There are deliberately no
 * setters for binding facts (attested key, nonce, key certification): those are computed by the server core and the
 * final status is the minimum of core's binding verdict and this policy verdict.
 */
public class AttestationScriptResult {

    private AttestationStatus status;
    private String verifierResultJwt;
    private String platform;
    private String measurement;
    private String policyVersion;
    private String verifier;
    private Integer lifetimeSeconds;
    private final List<String> reasons = new ArrayList<>();
    private final Map<String, Object> claims = new LinkedHashMap<>();

    public AttestationStatus getStatus() {
        return status;
    }

    public void setStatus(AttestationStatus status) {
        this.status = status;
    }

    /**
     * @param status {@code affirming}, {@code warning}, {@code contraindicated} or {@code none}
     */
    public void setStatus(String status) {
        AttestationStatus parsed = AttestationStatus.fromString(status);
        if (status != null && parsed == null) {
            throw new IllegalArgumentException("Unknown attestation status: " + status);
        }
        this.status = parsed;
    }

    public String getVerifierResultJwt() {
        return verifierResultJwt;
    }

    public void setVerifierResultJwt(String verifierResultJwt) {
        this.verifierResultJwt = verifierResultJwt;
    }

    public String getPlatform() {
        return platform;
    }

    public void setPlatform(String platform) {
        this.platform = platform;
    }

    public String getMeasurement() {
        return measurement;
    }

    public void setMeasurement(String measurement) {
        this.measurement = measurement;
    }

    public String getPolicyVersion() {
        return policyVersion;
    }

    public void setPolicyVersion(String policyVersion) {
        this.policyVersion = policyVersion;
    }

    public String getVerifier() {
        return verifier;
    }

    public void setVerifier(String verifier) {
        this.verifier = verifier;
    }

    public Integer getLifetimeSeconds() {
        return lifetimeSeconds;
    }

    /**
     * Shortens the assessment validity window. Values longer than the server default are ignored.
     */
    public void setLifetimeSeconds(Integer lifetimeSeconds) {
        this.lifetimeSeconds = lifetimeSeconds;
    }

    public List<String> getReasons() {
        return Collections.unmodifiableList(reasons);
    }

    public void addReason(String reason) {
        if (reason != null && !reasons.contains(reason)) {
            reasons.add(reason);
        }
    }

    public Map<String, Object> getClaims() {
        return Collections.unmodifiableMap(claims);
    }

    /**
     * Adds a claim to be carried with the assessment (later exposed in the SVID {@code attestation} claim).
     */
    public void putClaim(String name, Object value) {
        if (name != null) {
            claims.put(name, value);
        }
    }

    @Override
    public String toString() {
        return "AttestationScriptResult{status=" + status + ", platform='" + platform + "', measurement='" + measurement
                + "', policyVersion='" + policyVersion + "', verifier='" + verifier + "', reasons=" + reasons + "}";
    }
}
