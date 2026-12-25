/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.model.trace;

import java.util.Date;
import java.util.HashMap;
import java.util.Map;

public class IdTokenTraceData {

    private String jti;
    private String sessionId;
    private Date authenticationTime;
    private Date expirationTime;
    private Map<String, String> sessionAttributes = new HashMap<>();

    public String getJti() {
        return jti;
    }

    public IdTokenTraceData setJti(String jti) {
        this.jti = jti;
        return this;
    }

    public String getSessionId() {
        return sessionId;
    }

    public IdTokenTraceData setSessionId(String sessionId) {
        this.sessionId = sessionId;
        return this;
    }

    public Date getAuthenticationTime() {
        return authenticationTime;
    }

    public IdTokenTraceData setAuthenticationTime(Date authenticationTime) {
        this.authenticationTime = authenticationTime;
        return this;
    }

    public Date getExpirationTime() {
        return expirationTime;
    }

    public IdTokenTraceData setExpirationTime(Date expirationTime) {
        this.expirationTime = expirationTime;
        return this;
    }

    public Map<String, String> getSessionAttributes() {
        return sessionAttributes;
    }

    public IdTokenTraceData setSessionAttributes(Map<String, String> sessionAttributes) {
        this.sessionAttributes = sessionAttributes == null ? new HashMap<>() : new HashMap<>(sessionAttributes);
        return this;
    }
}
