/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.model.trace;

import java.util.Date;

public class IdTokenTraceData {

    private String jti;
    private String sessionId;
    private Date authenticationTime;
    private Date expirationTime;
    private String subject;
    private String userFingerprint;
    private String recordId;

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

    /** Local account evidence for the bootstrap cache only. */
    public String getUserFingerprint() {
        return userFingerprint;
    }

    public IdTokenTraceData setUserFingerprint(String userFingerprint) {
        this.userFingerprint = userFingerprint;
        return this;
    }

    /** Public subject of the grant user, independent of the client-specific token subject. */
    public String getSubject() {
        return subject;
    }

    public IdTokenTraceData setSubject(String subject) {
        this.subject = subject;
        return this;
    }

    public String getRecordId() {
        return recordId;
    }

    public IdTokenTraceData setRecordId(String recordId) {
        this.recordId = recordId;
        return this;
    }
}
