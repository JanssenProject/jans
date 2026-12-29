/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.server.attestation;

import java.text.ParseException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;

import com.nimbusds.jose.jwk.JWKSet;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Fetches and caches the JWKS of verifier profiles ({@code jwksUri}). One fetch per URI at a time; on a failed fetch the
 * previous set is served for a short retry interval.
 */
@ApplicationScoped
public class VerifierJwksService {

    static final long CACHE_LIFETIME_MILLIS = 5 * 60 * 1000L;
    static final long FAILED_FETCH_RETRY_MILLIS = 30 * 1000L;

    @Inject
    private Logger log;

    @Inject
    private VerifierHttpClient verifierHttpClient;

    private final Map<String, CacheEntry> cache = new ConcurrentHashMap<>();
    private final Map<String, Object> locks = new ConcurrentHashMap<>();

    /**
     * @return the JWKS published at {@code jwksUri}, or {@code null} when it cannot be obtained
     */
    public JWKSet getJwks(String jwksUri) {
        CacheEntry cached = cache.get(jwksUri);
        long now = System.currentTimeMillis();
        if (cached != null && now < cached.expiresAt) {
            return cached.jwks;
        }

        synchronized (locks.computeIfAbsent(jwksUri, k -> new Object())) {
            cached = cache.get(jwksUri);
            if (cached != null && System.currentTimeMillis() < cached.expiresAt) {
                return cached.jwks;
            }
            try {
                VerifierHttpClient.VerifierResponse response = verifierHttpClient.get(jwksUri, VerifierHttpClient.DEFAULT_TIMEOUT_MS);
                if (!response.isSuccess()) {
                    throw new VerifierUnavailableException("JWKS fetch answered HTTP " + response.getStatus());
                }
                JWKSet jwks = JWKSet.parse(response.getBody()).toPublicJWKSet();
                cache.put(jwksUri, new CacheEntry(jwks, System.currentTimeMillis() + CACHE_LIFETIME_MILLIS));
                return jwks;
            } catch (VerifierUnavailableException | ParseException e) {
                log.error("Failed to fetch attestation verifier JWKS from {}: {}", jwksUri, e.getMessage());
                JWKSet stale = cached != null ? cached.jwks : null;
                cache.put(jwksUri, new CacheEntry(stale, System.currentTimeMillis() + FAILED_FETCH_RETRY_MILLIS));
                return stale;
            }
        }
    }

    public void clear() {
        cache.clear();
    }

    private static class CacheEntry {
        private final JWKSet jwks;
        private final long expiresAt;

        CacheEntry(JWKSet jwks, long expiresAt) {
            this.jwks = jwks;
            this.expiresAt = expiresAt;
        }
    }
}
