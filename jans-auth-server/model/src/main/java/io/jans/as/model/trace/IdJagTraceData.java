/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.model.trace;

import java.util.Date;

public class IdJagTraceData {

    private String issuer;
    private String idTokenIssuer;
    private String digest;
    private String jti;
    private Date expirationTime;
    private String idTokenJti;
    private String sessionId;
    private Date authenticationTime;

    public String getIssuer() {
        return issuer;
    }

    public IdJagTraceData setIssuer(String issuer) {
        this.issuer = issuer;
        return this;
    }

    public String getIdTokenIssuer() {
        return idTokenIssuer;
    }

    public IdJagTraceData setIdTokenIssuer(String idTokenIssuer) {
        this.idTokenIssuer = idTokenIssuer;
        return this;
    }

    public String getDigest() {
        return digest;
    }

    public IdJagTraceData setDigest(String digest) {
        this.digest = digest;
        return this;
    }

    public String getJti() {
        return jti;
    }

    public IdJagTraceData setJti(String jti) {
        this.jti = jti;
        return this;
    }

    public Date getExpirationTime() {
        return expirationTime;
    }

    public IdJagTraceData setExpirationTime(Date expirationTime) {
        this.expirationTime = expirationTime;
        return this;
    }

    public String getIdTokenJti() {
        return idTokenJti;
    }

    public IdJagTraceData setIdTokenJti(String idTokenJti) {
        this.idTokenJti = idTokenJti;
        return this;
    }

    public String getSessionId() {
        return sessionId;
    }

    public IdJagTraceData setSessionId(String sessionId) {
        this.sessionId = sessionId;
        return this;
    }

    public Date getAuthenticationTime() {
        return authenticationTime;
    }

    public IdJagTraceData setAuthenticationTime(Date authenticationTime) {
        this.authenticationTime = authenticationTime;
        return this;
    }
}
