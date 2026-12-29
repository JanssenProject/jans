/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.trace.producer;

import java.net.URI;
import java.net.URISyntaxException;

/**
 * HTTPS enforcement for outbound TRACE URLs: the client secret and the bearer token never cross the wire
 * unencrypted. Loopback http is permitted for local development.
 */
public final class TraceUrlValidator {

    private TraceUrlValidator() {
    }

    /**
     * @param what names the value in the error message
     * @throws IllegalArgumentException if the URL is not a valid URI or not https (or loopback http)
     */
    public static void requireSecure(String url, String what) {
        URI uri;
        try {
            uri = new URI(url);
        } catch (URISyntaxException | NullPointerException e) {
            throw new IllegalArgumentException(what + " is not a valid URI", e);
        }
        String scheme = uri.getScheme();
        if ("https".equalsIgnoreCase(scheme) && uri.getHost() != null) {
            return;
        }
        if ("http".equalsIgnoreCase(scheme) && isLoopback(uri.getHost())) {
            return;
        }
        throw new IllegalArgumentException(what + " must use https (loopback http permitted for local development), got scheme '"
                + scheme + "' and host '" + uri.getHost() + "'");
    }

    private static boolean isLoopback(String host) {
        return "localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host) || "[::1]".equals(host) || "::1".equals(host);
    }
}
