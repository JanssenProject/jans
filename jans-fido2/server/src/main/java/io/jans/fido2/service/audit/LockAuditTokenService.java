/*
 * Janssen Project software is available under the MIT License (2008). See http://opensource.org/licenses/MIT for full text.
 *
 * Copyright (c) 2020, Janssen Project
 */

package io.jans.fido2.service.audit;

import java.time.Instant;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.jboss.resteasy.client.jaxrs.ClientHttpEngine;
import org.jboss.resteasy.client.jaxrs.ResteasyClient;
import org.slf4j.Logger;

import io.jans.as.client.OpenIdConfigurationClient;
import io.jans.as.client.OpenIdConfigurationResponse;
import io.jans.as.client.TokenClient;
import io.jans.as.client.TokenResponse;
import io.jans.fido2.model.conf.AppConfiguration;
import io.jans.fido2.model.conf.Fido2Configuration;
import io.jans.service.EncryptionService;
import io.jans.service.cdi.event.ConfigurationUpdate;
import io.jans.util.StringHelper;
import io.jans.util.security.StringEncrypter.EncryptionException;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.ws.rs.client.ClientBuilder;

/**
 * Obtains an OAuth2 access token, via the client credentials grant, for posting audit events to
 * the Lock Server. Mirrors the pattern jans-lock's own {@code TokenEndpointService} uses for the
 * same grant type against the same shared auth server, rather than introducing a new one.
 */
@ApplicationScoped
public class LockAuditTokenService {

	/** Scope the Lock Server's /audit/log endpoints require; see ApiAccessConstants.LOCK_LOG_WRITE_ACCESS in jans-lock. */
	private static final String LOCK_LOG_WRITE_SCOPE = "https://jans.io/oauth/lock/log.write";

	/** Scope the Lock Server's /audit/trace endpoints require; see ApiAccessConstants.LOCK_TRACE_WRITE_ACCESS in jans-lock. */
	private static final String LOCK_TRACE_WRITE_SCOPE = "https://jans.io/oauth/lock/trace.write";

	private static final int CONNECT_TIMEOUT_SECONDS = 5;
	private static final int READ_TIMEOUT_SECONDS = 10;

	/**
	 * Refresh this long before actual expiry, so a token that passes this check does not expire
	 * mid-flight between here and the delivery POST it is about to authorize.
	 */
	private static final long EXPIRY_SAFETY_BUFFER_SECONDS = 30;

	/**
	 * {@link TokenClient} / {@link OpenIdConfigurationClient} (both {@code BaseClient} subclasses in
	 * the shared jans-auth-client module) build their RESTEasy client with no connect/read timeout
	 * unless given an executor — see {@code BaseClient#initClient()}. BaseClient is consumed by many
	 * other services (jans-lock, jans-scim, jans-config-api, ...), so it is out of scope here; this
	 * engine is the per-instance hook {@code BaseClient} already exposes ({@code setExecutor}) to
	 * bound these two calls without touching it. Shared across calls since a pooled engine is meant
	 * to be reused.
	 */
	private static final ClientHttpEngine TIMEOUT_ENGINE = ((ResteasyClient) ClientBuilder.newBuilder()
			.connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
			.readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
			.build()).httpEngine();

	@Inject
	private Logger log;

	@Inject
	private AppConfiguration appConfiguration;

	@Inject
	private EncryptionService encryptionService;

	private volatile String cachedTokenEndpoint;
	private volatile String cachedTokenEndpointIssuer;

	/**
	 * {@code AtomicReference} rather than a {@code volatile CachedToken} field — {@code volatile} only
	 * guarantees visibility of the reference, and while {@link CachedToken} is itself immutable
	 * (making a bare volatile field entirely sound here), static analysis has no way to verify that
	 * for a user-defined type. This is the JDK type that says so directly.
	 */
	private final AtomicReference<CachedToken> cachedToken = new AtomicReference<>();

	/** Separate cache for {@link #LOCK_TRACE_WRITE_SCOPE}: a token is scope-bound, so the log.write token cannot be reused for TRACE. */
	private final AtomicReference<CachedToken> cachedTraceToken = new AtomicReference<>();

	/**
	 * Issuer or audit client credentials may change on reload; drop caches so a new secret is never
	 * sent to the previous issuer's token endpoint. Synchronized with {@link #requestNewToken(String, AtomicReference)} so
	 * an in-flight request cannot republish a token obtained under the old configuration.
	 */
	public synchronized void onConfigurationUpdate(@Observes @ConfigurationUpdate AppConfiguration updatedConfiguration) {
		cachedTokenEndpoint = null;
		cachedTokenEndpointIssuer = null;
		cachedToken.set(null);
		cachedTraceToken.set(null);
	}

	/**
	 * @return a cached access token for {@link #LOCK_LOG_WRITE_SCOPE} if one is still usable, or a
	 *         freshly-issued one otherwise, or {@code null} if a token could not be obtained
	 *         (missing/invalid config, or the token endpoint rejected the request). Never throws —
	 *         the caller treats a {@code null} token as a delivery failure.
	 *         <p>
	 *         Without this cache, every flush (every {@code lockAuditFlushInterval}, ~20s by default)
	 *         issued a brand-new token — flagged in review on the PR that introduced this class.
	 */
	public String getAccessToken() {
		return getAccessToken(LOCK_LOG_WRITE_SCOPE, cachedToken);
	}

	/**
	 * @return a cached access token for {@link #LOCK_TRACE_WRITE_SCOPE}, obtained and cached the same way as
	 *         {@link #getAccessToken()}, or {@code null} if one could not be obtained.
	 */
	/** Drops the cached trace.write token so the next delivery requests a new one, used after Lock answers 401. */
	public void invalidateTraceAccessToken() {
		cachedTraceToken.set(null);
	}

	public String getTraceAccessToken(String issuer, String clientId, String encryptedClientSecret) {
		String key = credentialsKey(issuer, clientId, encryptedClientSecret);
		CachedToken cached = cachedTraceToken.get();
		if (cached != null && cached.isUsable() && key.equals(cached.credentialsKey)) {
			return cached.accessToken;
		}
		return requestTraceToken(key, issuer, clientId, encryptedClientSecret);
	}

	/**
	 * Issues a trace.write token for exactly the given issuer and client. A cached token is reused only
	 * when it was issued for the same credentials, so a token from one configuration is never posted
	 * under another.
	 */
	private synchronized String requestTraceToken(String key, String issuer, String clientId, String encryptedClientSecret) {
		CachedToken cached = cachedTraceToken.get();
		if (cached != null && cached.isUsable() && key.equals(cached.credentialsKey)) {
			return cached.accessToken;
		}
		if (StringHelper.isEmpty(issuer) || StringHelper.isEmpty(clientId) || StringHelper.isEmpty(encryptedClientSecret)) {
			log.error("Issuer or lockAuditClientId / lockAuditClientPassword is not configured for TRACE delivery");
			return null;
		}
		String clientSecret;
		try {
			clientSecret = encryptionService.decrypt(encryptedClientSecret);
		} catch (EncryptionException e) {
			log.error("Failed to decrypt lockAuditClientPassword", e);
			return null;
		}
		String tokenEndpoint = resolveTokenEndpoint(issuer);
		if (tokenEndpoint == null) {
			return null;
		}
		TokenClient tokenClient = new TokenClient(tokenEndpoint);
		tokenClient.setExecutor(TIMEOUT_ENGINE);
		TokenResponse tokenResponse = tokenClient.execClientCredentialsGrant(LOCK_TRACE_WRITE_SCOPE, clientId, clientSecret);
		if (tokenResponse == null || tokenResponse.getStatus() != 200 || StringHelper.isEmpty(tokenResponse.getAccessToken())) {
			log.error("Failed to obtain Lock TRACE access token, status: {}",
					tokenResponse == null ? "no response" : tokenResponse.getStatus());
			return null;
		}
		cachedTraceToken.set(cacheableToken(tokenResponse, key));
		return tokenResponse.getAccessToken();
	}

	/** Identity of the credentials a token was issued for. The secret stays encrypted, so it is never held in clear here. */
	static String credentialsKey(String issuer, String clientId, String encryptedClientSecret) {
		return issuer + "|" + clientId + "|" + encryptedClientSecret;
	}

	private String getAccessToken(String scope, AtomicReference<CachedToken> cache) {
		CachedToken cached = cache.get();
		if (cached != null && cached.isUsable()) {
			return cached.accessToken;
		}
		return requestNewToken(scope, cache);
	}

	/**
	 * {@code synchronized} so two flushes racing a simultaneous expiry issue at most one new token
	 * rather than one each; re-checks the cache after acquiring the lock in case the request ahead of
	 * this one already refreshed it.
	 */
	private synchronized String requestNewToken(String scope, AtomicReference<CachedToken> cache) {
		CachedToken cached = cache.get();
		if (cached != null && cached.isUsable()) {
			return cached.accessToken;
		}

		Fido2Configuration fido2Configuration = appConfiguration.getFido2Configuration();
		String clientId = fido2Configuration.getLockAuditClientId();
		String clientSecret = fido2Configuration.getLockAuditClientPassword();
		if (StringHelper.isEmpty(clientId) || StringHelper.isEmpty(clientSecret)) {
			log.error("lockAuditClientId / lockAuditClientPassword is not configured");
			return null;
		}

		// lockAuditClientPassword is stored encrypted, same as every other client secret in
		// AppConfiguration; mirrors jans-lock's TokenEndpointService#getDecryptedPassword for the
		// identical grant.
		try {
			clientSecret = encryptionService.decrypt(clientSecret);
		} catch (EncryptionException e) {
			log.error("Failed to decrypt lockAuditClientPassword", e);
			return null;
		}

		String tokenEndpoint = resolveTokenEndpoint(appConfiguration.getIssuer());
		if (tokenEndpoint == null) {
			return null;
		}

		TokenClient tokenClient = new TokenClient(tokenEndpoint);
		tokenClient.setExecutor(TIMEOUT_ENGINE);
		TokenResponse tokenResponse = tokenClient.execClientCredentialsGrant(scope, clientId, clientSecret);
		if (tokenResponse == null || tokenResponse.getStatus() != 200 || StringHelper.isEmpty(tokenResponse.getAccessToken())) {
			log.error("Failed to obtain Lock audit access token, status: {}",
					tokenResponse == null ? "no response" : tokenResponse.getStatus());
			return null;
		}

		cache.set(cacheableToken(tokenResponse));
		return tokenResponse.getAccessToken();
	}

	/**
	 * @return a {@link CachedToken} if {@code tokenResponse} carries an {@code expires_in} the cache
	 *         can trust, or {@code null} to skip caching entirely when it does not — serving a token
	 *         past an expiry we never actually confirmed is worse than re-issuing one every call.
	 *         Package-visible so a test can drive it directly without a live token endpoint.
	 */
	static CachedToken cacheableToken(TokenResponse tokenResponse) {
		return cacheableToken(tokenResponse, null);
	}

	static CachedToken cacheableToken(TokenResponse tokenResponse, String credentialsKey) {
		Integer expiresIn = tokenResponse.getExpiresIn();
		if (expiresIn == null || expiresIn <= EXPIRY_SAFETY_BUFFER_SECONDS) {
			return null;
		}
		Instant expiresAt = Instant.now().plusSeconds(expiresIn - EXPIRY_SAFETY_BUFFER_SECONDS);
		return new CachedToken(tokenResponse.getAccessToken(), expiresAt, credentialsKey);
	}

	/** Package-visible (class and constructor) for the same reason as {@link #cacheableToken}. */
	static final class CachedToken {
		private final String accessToken;
		private final Instant expiresAt;
		/** Credentials this token was issued for; {@code null} when the cache is not credential-bound (log.write). */
		private final String credentialsKey;

		CachedToken(String accessToken, Instant expiresAt) {
			this(accessToken, expiresAt, null);
		}

		CachedToken(String accessToken, Instant expiresAt, String credentialsKey) {
			this.accessToken = accessToken;
			this.expiresAt = expiresAt;
			this.credentialsKey = credentialsKey;
		}

		boolean isUsable() {
			return Instant.now().isBefore(expiresAt);
		}

		/** Package-visible so a test can assert the safety buffer was actually applied. */
		Instant expiresAt() {
			return expiresAt;
		}
	}

	/**
	 * Discovered once per node and cached, same as jans-lock's OpenIdService — the issuer's token
	 * endpoint does not change without a redeploy.
	 */
	private String resolveTokenEndpoint(String issuer) {
		if (StringHelper.isEmpty(issuer)) {
			log.error("Issuer is not configured, cannot discover the token endpoint for Lock audit delivery");
			return null;
		}

		if (cachedTokenEndpoint != null && issuer.equals(cachedTokenEndpointIssuer)) {
			return cachedTokenEndpoint;
		}

		try {
			// The discovery response is unauthenticated at this layer, so an insecure issuer would let a
			// network attacker hand back an arbitrary token_endpoint; reject before the request is even made.
			LockAuditUrlValidator.requireSecure(issuer, "issuer");

			OpenIdConfigurationClient client = new OpenIdConfigurationClient(issuer + "/.well-known/openid-configuration");
			client.setExecutor(TIMEOUT_ENGINE);
			OpenIdConfigurationResponse response = client.execOpenIdConfiguration();
			if (response == null || response.getStatus() != 200 || StringHelper.isEmpty(response.getTokenEndpoint())) {
				log.error("Failed to discover OpenID configuration for Lock audit delivery");
				return null;
			}

			// The client secret is sent to whatever this resolves to; validate independently of the
			// issuer check above in case a misconfigured/compromised discovery document names an
			// insecure endpoint even though the issuer itself is https.
			LockAuditUrlValidator.requireSecure(response.getTokenEndpoint(), "token_endpoint");

			cachedTokenEndpoint = response.getTokenEndpoint();
			cachedTokenEndpointIssuer = issuer;
			return cachedTokenEndpoint;
		} catch (Exception e) {
			log.error("Failed to discover OpenID configuration for Lock audit delivery", e);
			return null;
		}
	}
}
