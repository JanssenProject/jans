/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.model.trace;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;

public class AuthenticationTraceData {

    private String recordId;
    private String sessionId;
    private String subject;
    private String userFingerprint;
    private String acr;
    private List<String> amr = new ArrayList<>();
    private Date authenticationTime;

    public String getRecordId() {
        return recordId;
    }

    public AuthenticationTraceData setRecordId(String recordId) {
        this.recordId = recordId;
        return this;
    }

    public String getSessionId() {
        return sessionId;
    }

    public AuthenticationTraceData setSessionId(String sessionId) {
        this.sessionId = sessionId;
        return this;
    }

    /** Local account evidence for the bootstrap cache only. */
    public String getUserFingerprint() {
        return userFingerprint;
    }

    public AuthenticationTraceData setUserFingerprint(String userFingerprint) {
        this.userFingerprint = userFingerprint;
        return this;
    }

    public String getSubject() {
        return subject;
    }

    public AuthenticationTraceData setSubject(String subject) {
        this.subject = subject;
        return this;
    }

    public String getAcr() {
        return acr;
    }

    public AuthenticationTraceData setAcr(String acr) {
        this.acr = acr;
        return this;
    }

    public List<String> getAmr() {
        return amr;
    }

    public AuthenticationTraceData setAmr(List<String> amr) {
        this.amr = amr == null ? new ArrayList<>() : new ArrayList<>(amr);
        return this;
    }

    public Date getAuthenticationTime() {
        return authenticationTime;
    }

    public AuthenticationTraceData setAuthenticationTime(Date authenticationTime) {
        this.authenticationTime = authenticationTime;
        return this;
    }
}
