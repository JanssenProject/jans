/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.model.trace;

import java.util.Collections;
import java.util.Date;
import java.util.Map;

/**
 * TRACE producer hooks called by the jans-auth core. The implementation lives in the optional
 * jans-auth-trace module; the core resolves it through CDI and calls it only when it is present.
 * <p>
 * Implementations never throw from these methods and never block on signing or delivery. Every
 * method is a no-op while {@link #isEnabled()} is false.
 */
public interface AuthTraceService {

    /**
     * @return true when trace_emission is listed in featureFlags and the producer is ready
     */
    boolean isEnabled();

    /**
     * Assigns the record_id of a new AUTHENTICATION_EVENT and appends it to the session's
     * authentication history attribute.
     *
     * @param sessionAttributes mutable session attributes; the history attribute is updated in place
     * @param authenticationTime time of the authentication
     * @return the record_id, or null when emission is disabled
     */
    String prepareAuthentication(Map<String, String> sessionAttributes, Date authenticationTime);

    /**
     * Queues the AUTHENTICATION_EVENT prepared by {@link #prepareAuthentication(Map, Date)}.
     */
    void onAuthenticated(AuthenticationTraceData data);

    /**
     * Stores binding 1: ID token jti to the authentication record of its session.
     */
    void onIdTokenIssued(IdTokenTraceData data);

    /**
     * Stores binding 2: ID-JAG jti to the ID token and its authentication record.
     */
    void onIdJagIssued(IdJagTraceData data);

    /**
     * Mints the trace_execution_id for a JWT bearer grant with an ID-JAG and resolves binding 2.
     *
     * @return attributes to put into the execution context before the access token is created;
     *         empty when emission is disabled
     */
    Map<String, String> beforeIdJagAccessToken(String idJagJti);

    /** Whether this producer owns the execution fields for the validated ID-JAG, even on a binding miss. */
    default boolean managesIdJagAccessToken(String issuer) {
        return false;
    }

    /** Prepare only from a validated ID-JAG. Legacy producers cannot verify the digest. */
    default Map<String, String> beforeIdJagAccessToken(String issuer, String jti, String digest) {
        return Collections.emptyMap();
    }

    /** Prepare only for the resolved local account and the authenticated OAuth client. */
    default Map<String, String> beforeIdJagAccessToken(String issuer, String jti, String digest,
                                                      String userFingerprint, String clientId) {
        return Collections.emptyMap();
    }

    /**
     * Queues the bootstrap EXECUTION_STARTED after the access token was issued.
     */
    void afterIdJagAccessToken(ExecutionStartedTraceData data);

    /** Count a skipped bootstrap without passing incomplete token data to legacy producers. */
    default void onIdJagAccessTokenSkipped(Map<String, String> pair, ExecutionStartedTraceData.SkipReason reason) {
    }

    /** Discard pending evidence even if emission stopped during issuance. */
    default void clearIdJagAccessToken() {
    }
}
