/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.model.trace;

import java.util.HashMap;
import java.util.Map;

public class ExecutionStartedTraceData {

    private Map<String, String> executionAttributes = new HashMap<>();
    private String idJag;
    private String accessToken;
    private String clientId;
    private String scope;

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

    public ExecutionStartedTraceData setIdJag(String idJag) {
        this.idJag = idJag;
        return this;
    }

    public String getAccessToken() {
        return accessToken;
    }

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
}
