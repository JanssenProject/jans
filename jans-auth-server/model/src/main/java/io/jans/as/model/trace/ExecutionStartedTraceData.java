/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.model.trace;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class ExecutionStartedTraceData {

    public enum SkipReason {
        STORED_TOKEN_MISMATCH, INVALID_TOKEN_CLAIMS
    }

    private SkipReason skipReason;
    private Map<String, String> executionAttributes = new HashMap<>();
    private String idJag;
    private String accessToken;
    private String clientId;
    private String scope;

    // Final grant values only. Leave the legacy raw token fields unset.
    private String accessTokenIssuer;
    private String accessTokenJti;
    private String accessTokenFingerprint;
    private long expirationEpochSeconds;
    private List<String> grantedScopes;
    private List<String> audiences;
    private List<String> resources;

    /** Only the prepared pair and a fixed reason are needed to count a skipped bootstrap. */
    public static ExecutionStartedTraceData skipped(Map<String, String> pair, SkipReason reason) {
        ExecutionStartedTraceData data = new ExecutionStartedTraceData().setExecutionAttributes(pair);
        data.skipReason = reason;
        return data;
    }

    public SkipReason getSkipReason() {
        return skipReason;
    }

    public Map<String, String> getExecutionAttributes() {
        return executionAttributes;
    }

    public ExecutionStartedTraceData setExecutionAttributes(Map<String, String> executionAttributes) {
        this.executionAttributes = executionAttributes == null ? new HashMap<>() : new HashMap<>(executionAttributes);
        return this;
    }

    public String getIdJag() {
        return idJag;
    }

    /** @deprecated Keep the raw ID-JAG out of TRACE. The producer uses the prepared binding. */
    @Deprecated
    public ExecutionStartedTraceData setIdJag(String idJag) {
        this.idJag = idJag;
        return this;
    }

    public String getAccessToken() {
        return accessToken;
    }

    /** @deprecated Use {@link #setAccessTokenJti} or {@link #setAccessTokenFingerprint} instead of a raw token. */
    @Deprecated
    public ExecutionStartedTraceData setAccessToken(String accessToken) {
        this.accessToken = accessToken;
        return this;
    }

    public String getClientId() {
        return clientId;
    }

    public ExecutionStartedTraceData setClientId(String clientId) {
        this.clientId = clientId;
        return this;
    }

    public String getScope() {
        return scope;
    }

    public ExecutionStartedTraceData setScope(String scope) {
        this.scope = scope;
        return this;
    }

    public String getAccessTokenIssuer() {
        return accessTokenIssuer;
    }

    public ExecutionStartedTraceData setAccessTokenIssuer(String accessTokenIssuer) {
        this.accessTokenIssuer = accessTokenIssuer;
        return this;
    }

    public String getAccessTokenJti() {
        return accessTokenJti;
    }

    public ExecutionStartedTraceData setAccessTokenJti(String accessTokenJti) {
        this.accessTokenJti = accessTokenJti;
        return this;
    }

    public String getAccessTokenFingerprint() {
        return accessTokenFingerprint;
    }

    public ExecutionStartedTraceData setAccessTokenFingerprint(String accessTokenFingerprint) {
        this.accessTokenFingerprint = accessTokenFingerprint;
        return this;
    }

    public long getExpirationEpochSeconds() {
        return expirationEpochSeconds;
    }

    public ExecutionStartedTraceData setExpirationEpochSeconds(long expirationEpochSeconds) {
        this.expirationEpochSeconds = expirationEpochSeconds;
        return this;
    }

    public List<String> getGrantedScopes() {
        return grantedScopes;
    }

    public ExecutionStartedTraceData setGrantedScopes(List<String> grantedScopes) {
        this.grantedScopes = grantedScopes == null ? null : List.copyOf(grantedScopes);
        return this;
    }

    public List<String> getAudiences() {
        return audiences;
    }

    public ExecutionStartedTraceData setAudiences(List<String> audiences) {
        this.audiences = audiences == null ? null : List.copyOf(audiences);
        return this;
    }

    public List<String> getResources() {
        return resources;
    }

    public ExecutionStartedTraceData setResources(List<String> resources) {
        this.resources = resources == null ? null : List.copyOf(resources);
        return this;
    }
}
