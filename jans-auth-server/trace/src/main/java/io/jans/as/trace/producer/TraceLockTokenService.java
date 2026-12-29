/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.trace.producer;

import java.time.Instant;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.jboss.resteasy.client.jaxrs.ClientHttpEngine;
import org.jboss.resteasy.client.jaxrs.ResteasyClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.jans.as.client.TokenClient;
import io.jans.as.client.TokenResponse;
import io.jans.as.common.service.common.EncryptionService;
import io.jans.util.security.StringEncrypter.EncryptionException;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.client.ClientBuilder;

/**
 * Obtains and caches an access token with the Lock trace.write scope through the client credentials grant at this
 * server's own token endpoint. A cached token is reused only for the same token endpoint and client credentials.
 */
@ApplicationScoped
public class TraceLockTokenService {

    /** Scope of the Lock Server's /audit/trace endpoints (ApiAccessConstants.LOCK_TRACE_WRITE_ACCESS in jans-lock). */
    public static final String LOCK_TRACE_WRITE_SCOPE = "https://jans.io/oauth/lock/trace.write";

    private static final Logger LOG = LoggerFactory.getLogger(TraceLockTokenService.class);

    private static final int CONNECT_TIMEOUT_SECONDS = 5;
    private static final int READ_TIMEOUT_SECONDS = 10;

    /** Refresh this long before expiry, so the token does not expire between here and the POST it authorizes. */
    static final long EXPIRY_SAFETY_BUFFER_SECONDS = 30;

    /** Requests one token. Package-visible so tests can replace the network. */
    interface TokenRequester {
        TokenResponse request(String tokenEndpoint, String clientId, String clientSecret);
    }

    @Inject
    private EncryptionService encryptionService;

    private volatile ClientHttpEngine engine;

    TokenRequester requester = this::requestToken;

    private final AtomicReference<CachedToken> cachedToken = new AtomicReference<>();

    /**
     * @return a usable trace.write access token, or null if none could be obtained. Never throws.
     */
    public String getAccessToken(TraceSettings settings) {
        String key = credentialsKey(settings);
        CachedToken cached = cachedToken.get();
        if (cached != null && cached.isUsable() && key.equals(cached.credentialsKey)) {
            return cached.accessToken;
        }
        return requestNewToken(key, settings);
    }

    /** Drops the cached token so the next delivery requests a new one, used after Lock answers 401. */
    public void invalidate() {
        cachedToken.set(null);
    }

    private synchronized String requestNewToken(String key, TraceSettings settings) {
        CachedToken cached = cachedToken.get();
        if (cached != null && cached.isUsable() && key.equals(cached.credentialsKey)) {
            return cached.accessToken;
        }
        String tokenEndpoint = settings.getTokenEndpoint();
        try {
            TraceUrlValidator.requireSecure(tokenEndpoint, "tokenEndpoint");
        } catch (IllegalArgumentException e) {
            LOG.error("TRACE token endpoint is not usable: {}", e.getMessage());
            return null;
        }
        String clientSecret;
        try {
            clientSecret = encryptionService.decrypt(settings.getEncryptedClientPassword());
        } catch (EncryptionException | RuntimeException e) {
            LOG.error("Failed to decrypt traceClientPassword", e);
            return null;
        }
        TokenResponse response;
        try {
            response = requester.request(tokenEndpoint, settings.getClientId(), clientSecret);
        } catch (RuntimeException e) {
            LOG.error("Failed to request a Lock TRACE access token", e);
            return null;
        }
        if (response == null || response.getStatus() != 200 || response.getAccessToken() == null
                || response.getAccessToken().isEmpty()) {
            LOG.error("Failed to obtain a Lock TRACE access token, status: {}",
                    response == null ? "no response" : response.getStatus());
            return null;
        }
        cachedToken.set(cacheable(response, key));
        return response.getAccessToken();
    }

    private TokenResponse requestToken(String tokenEndpoint, String clientId, String clientSecret) {
        TokenClient tokenClient = new TokenClient(tokenEndpoint);
        tokenClient.setExecutor(engine());
        return tokenClient.execClientCredentialsGrant(LOCK_TRACE_WRITE_SCOPE, clientId, clientSecret);
    }

    private ClientHttpEngine engine() {
        ClientHttpEngine current = engine;
        if (current == null) {
            synchronized (this) {
                current = engine;
                if (current == null) {
                    current = ((ResteasyClient) ClientBuilder.newBuilder()
                            .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                            .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                            .build()).httpEngine();
                    engine = current;
                }
            }
        }
        return current;
    }

    @PreDestroy
    synchronized void close() {
        ClientHttpEngine current = engine;
        engine = null;
        if (current != null) {
            try {
                current.close();
            } catch (RuntimeException e) {
                LOG.debug("Failed to close the TRACE token HTTP engine", e);
            }
        }
    }

    /** Identity of the credentials a token was issued for. The secret stays encrypted. */
    static String credentialsKey(TraceSettings settings) {
        return settings.getTokenEndpoint() + "|" + settings.getClientId() + "|" + settings.getEncryptedClientPassword();
    }

    /** @return a cache entry, or null when the response has no trustworthy expires_in (then nothing is cached) */
    static CachedToken cacheable(TokenResponse response, String credentialsKey) {
        Integer expiresIn = response.getExpiresIn();
        if (expiresIn == null || expiresIn <= EXPIRY_SAFETY_BUFFER_SECONDS) {
            return null;
        }
        return new CachedToken(response.getAccessToken(),
                Instant.now().plusSeconds(expiresIn - EXPIRY_SAFETY_BUFFER_SECONDS), credentialsKey);
    }

    static final class CachedToken {
        private final String accessToken;
        private final Instant expiresAt;
        private final String credentialsKey;

        CachedToken(String accessToken, Instant expiresAt, String credentialsKey) {
            this.accessToken = accessToken;
            this.expiresAt = expiresAt;
            this.credentialsKey = credentialsKey;
        }

        boolean isUsable() {
            return Instant.now().isBefore(expiresAt);
        }
    }
}
