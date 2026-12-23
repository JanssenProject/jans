package io.jans.as.server.auth;

import com.nimbusds.jose.jwk.JWKException;
import io.jans.as.common.model.registration.Client;
import io.jans.as.model.authorize.AuthorizeErrorResponseType;
import io.jans.as.model.configuration.AppConfiguration;
import io.jans.as.model.crypto.AbstractCryptoProvider;
import io.jans.as.model.error.ErrorResponseFactory;
import io.jans.as.model.exception.CryptoProviderException;
import io.jans.as.model.exception.InvalidJwtException;
import io.jans.as.model.jwk.JSONWebKey;
import io.jans.as.model.jwk.JSONWebKeySet;
import io.jans.as.model.jwt.DPoPJwtPayloadParam;
import io.jans.as.model.jwt.Jwt;
import io.jans.as.model.jwt.JwtType;
import io.jans.as.model.token.TokenErrorResponseType;
import io.jans.as.model.token.TokenRequestParam;
import io.jans.as.server.audit.ApplicationAuditLogger;
import io.jans.as.server.model.audit.OAuth2AuditLog;
import io.jans.as.server.model.common.DPoPJti;
import io.jans.as.server.util.ServerUtil;
import io.jans.service.CacheService;
import jakarta.ejb.DependsOn;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;

import java.net.URI;
import java.net.URISyntaxException;
import java.security.NoSuchAlgorithmException;
import java.security.NoSuchProviderException;
import java.util.Date;
import java.util.UUID;

import static org.apache.commons.lang3.BooleanUtils.isFalse;
import static org.apache.commons.lang3.BooleanUtils.isTrue;

/**
 * @author Yuriy Z
 */
@DependsOn("appInitializer")
@Named
public class DpopService {

    public static final String NO_CACHE = "no-cache";
    public static final String PRAGMA = "Pragma";
    public static final String DPOP_NONCE = "DPoP-Nonce";
    public static final String DPOP = "DPoP";
    public static final String DPOP_PROOF_VALIDATED_ATTRIBUTE = "jans.dpop.proof.validated";
    private static final String DPOP_NONCE_CACHE_PREFIX = "dpop_nonce_";

    @Inject
    private Logger log;

    @Inject
    private AppConfiguration appConfiguration;

    @Inject
    private CacheService cacheService;

    @Inject
    private AbstractCryptoProvider cryptoProvider;

    @Inject
    private ErrorResponseFactory errorResponseFactory;

    @Inject
    private ApplicationAuditLogger applicationAuditLogger;

    public void validateDpopValuesCount(HttpServletRequest servletRequest) {
        validateDpopValuesCount(servletRequest.getParameterValues(TokenRequestParam.DPOP));
    }

    public void validateDpopValuesCount(final String[] values) {
        if (values != null && values.length > 1) {
            log.trace("Multiple DPoP header values are not allowed. Count: {}", values.length);
            throw new WebApplicationException(Response
                    .status(Response.Status.BAD_REQUEST)
                    .type(MediaType.APPLICATION_JSON_TYPE)
                    .entity(errorResponseFactory.errorAsJson(TokenErrorResponseType.INVALID_DPOP_PROOF, "Multiple DPoP header values"))
                    .cacheControl(ServerUtil.cacheControl(true, false))
                    .header(PRAGMA, NO_CACHE)
                    .build());
        }
    }

    public boolean validateDpop(String dpop, HttpServletRequest request) {
        try {
            return validateDpop(Jwt.parseOrThrow(dpop), request);
        } catch (InvalidJwtException e) {
            log.error("Failed to validate dpop: " + dpop, e);
            return false;
        }
    }

    public boolean validateDpop(Jwt dpop, HttpServletRequest request) {
        try {
            validateDpopHeader(dpop);

            if (!isDpopProofForRequest(dpop, request, trustedEndpoints())) {
                throw new InvalidJwtException("Invalid DPoP Proof Payload. The htm or htu param does not match the request.");
            }

            validateDpopPayload(dpop);

            JSONWebKey jwk = JSONWebKey.fromJSONObject(dpop.getHeader().getJwk());
            String dpopJwkThumbprint = jwk.getJwkThumbprint();
            return validateDpopSignature(dpop, jwk, dpopJwkThumbprint);
        } catch (WebApplicationException e) {
            throw e;
        } catch (InvalidJwtException e) {
            log.error("Failed to validate dpop: " + dpop, e);
        } catch (Exception e) {
            log.error("Invalid dpop: " + dpop, e);
        }
        return false;
    }

    // RFC 8705 section 5: proofs may target the mTLS aliases of endpoints that validate DPoP
    private String[] trustedEndpoints() {
        return new String[]{
                appConfiguration.getBaseEndpoint(),
                appConfiguration.getMtlsTokenEndpoint(),
                appConfiguration.getMtlsParEndpoint(),
                appConfiguration.getMtlsAuthorizationChallengeEndpoint()
        };
    }

    // RFC 9449 section 4.3: htm and htu must match the method and URI of the request
    public static boolean isDpopProofForRequest(Jwt dpop, HttpServletRequest request, String... trustedEndpoints) {
        if (request == null) {
            return false;
        }
        final String htm = dpop.getClaims().getClaimAsString(DPoPJwtPayloadParam.HTM);
        final String htu = dpop.getClaims().getClaimAsString(DPoPJwtPayloadParam.HTU);
        if (!StringUtils.equals(request.getMethod(), htm) || StringUtils.isBlank(htu)) {
            return false;
        }
        final URI htuUri;
        try {
            htuUri = new URI(htu);
        } catch (URISyntaxException e) {
            return false;
        }
        if (!StringUtils.equals(normalizePercentEncoding(request.getRequestURI()), normalizePercentEncoding(htuUri.getRawPath()))) {
            return false;
        }
        // scheme/authority come from the configured public endpoints, not the request, because of TLS-terminating proxies
        for (String endpoint : trustedEndpoints) {
            if (StringUtils.isNotBlank(endpoint) && isSameOrigin(htuUri, URI.create(endpoint))) {
                return true;
            }
        }
        return false;
    }

    // RFC 3986 section 6.2.2: decode percent-encoded unreserved characters, upper-case hex digits of the rest
    private static String normalizePercentEncoding(String path) {
        if (path == null || path.indexOf('%') < 0) {
            return path;
        }
        final StringBuilder result = new StringBuilder(path.length());
        for (int i = 0; i < path.length(); i++) {
            final char c = path.charAt(i);
            final int high = c == '%' && i + 2 < path.length() ? Character.digit(path.charAt(i + 1), 16) : -1;
            final int low = high >= 0 ? Character.digit(path.charAt(i + 2), 16) : -1;
            if (low < 0) {
                result.append(c);
                continue;
            }
            final char decoded = (char) (high * 16 + low);
            if (isUnreserved(decoded)) {
                result.append(decoded);
            } else {
                result.append('%').append(Character.toUpperCase(path.charAt(i + 1))).append(Character.toUpperCase(path.charAt(i + 2)));
            }
            i += 2;
        }
        return result.toString();
    }

    private static boolean isUnreserved(char c) {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                || c == '-' || c == '.' || c == '_' || c == '~';
    }

    private static boolean isSameOrigin(URI a, URI b) {
        return StringUtils.equalsIgnoreCase(a.getScheme(), b.getScheme())
                && StringUtils.equalsIgnoreCase(a.getHost(), b.getHost())
                && effectivePort(a) == effectivePort(b);
    }

    private static int effectivePort(URI uri) {
        if (uri.getPort() != -1) {
            return uri.getPort();
        }
        return "http".equalsIgnoreCase(uri.getScheme()) ? 80 : 443;
    }

    private boolean validateDpopSignature(Jwt dpop, JSONWebKey jwk, String dpopJwkThumbprint) throws InvalidJwtException, CryptoProviderException {
        if (dpopJwkThumbprint == null) {
            throw new InvalidJwtException("Invalid DPoP Proof Header. The jwk header is not valid.");
        }

        JSONWebKeySet jwks = new JSONWebKeySet();
        jwks.getKeys().add(jwk);

        return cryptoProvider.verifySignature(
                dpop.getSigningInput(),
                dpop.getEncodedSignature(),
                null,
                jwks.toJSONObject(),
                null,
                dpop.getHeader().getSignatureAlgorithm());
    }

    private void validateDpopPayload(Jwt dpop) throws InvalidJwtException {
        if (StringUtils.isBlank(dpop.getClaims().getClaimAsString(DPoPJwtPayloadParam.HTM))) {
            throw new InvalidJwtException("Invalid DPoP Proof Payload. The htm param is required.");
        }
        if (StringUtils.isBlank(dpop.getClaims().getClaimAsString(DPoPJwtPayloadParam.HTU))) {
            throw new InvalidJwtException("Invalid DPoP Proof Payload. The htu param is required");
        }
        if (dpop.getClaims().getClaimAsLong(DPoPJwtPayloadParam.IAT) == null) {
            throw new InvalidJwtException("Invalid DPoP Proof Payload. The iat param is required.");
        }
        if (StringUtils.isBlank(dpop.getClaims().getClaimAsString(DPoPJwtPayloadParam.JTI))) {
            throw new InvalidJwtException("Invalid DPoP Proof Payload. The jti param is required");
        }

        String jti = dpop.getClaims().getClaimAsString(DPoPJwtPayloadParam.JTI);
        Long iat = dpop.getClaims().getClaimAsLong(DPoPJwtPayloadParam.IAT);
        String htu = dpop.getClaims().getClaimAsString(DPoPJwtPayloadParam.HTU);
        String nonce = dpop.getClaims().getClaimAsString(DPoPJwtPayloadParam.NONCE);
        String cacheKey = "dpop_jti_" + jti;
        DPoPJti dPoPJti = (DPoPJti) cacheService.get(cacheKey);

        // Validate the token was issued within an acceptable timeframe.
        int seconds = appConfiguration.getDpopTimeframe();
        // RFC 9449 iat is NumericDate seconds; legacy jans clients send milliseconds
        long iatMillis = iat < 100_000_000_000L ? iat * 1000L : iat;
        long diff = (new Date().getTime() - iatMillis) / 1000;
        if (diff > seconds) {
            throw new InvalidJwtException("The DPoP token has expired.");
        }

        if (dPoPJti == null) {
            dPoPJti = new DPoPJti(jti, iat, htu);
            cacheService.put(appConfiguration.getDpopJtiCacheTime(), cacheKey, dPoPJti);
        } else {
            throw new InvalidJwtException("Invalid DPoP Proof. The jti param has been used before.");
        }

        validateDpopNonce(nonce);
    }

    public void validateDpopNonce(String nonce) {
        if (BooleanUtils.isFalse(appConfiguration.getDpopUseNonce())) {
            return;
        }

        if (StringUtils.isBlank(nonce)) {
            throw new WebApplicationException(Response
                    .status(Response.Status.BAD_REQUEST)
                    .type(MediaType.APPLICATION_JSON_TYPE)
                    .entity(errorResponseFactory.errorAsJson(TokenErrorResponseType.USE_DPOP_NONCE, "Nonce is not set"))
                    .cacheControl(ServerUtil.cacheControl(true, false))
                    .header(PRAGMA, NO_CACHE)
                    .header(DPOP_NONCE, generateDpopNonce()).build());
        }

        final Object nonceValue = cacheService.get(DPOP_NONCE_CACHE_PREFIX + nonce);
        if (!nonce.equals(nonceValue)) {
            throw new WebApplicationException(Response
                    .status(Response.Status.BAD_REQUEST)
                    .type(MediaType.APPLICATION_JSON_TYPE)
                    .entity(errorResponseFactory.errorAsJson(TokenErrorResponseType.USE_NEW_DPOP_NONCE, "New nonce value is required"))
                    .cacheControl(ServerUtil.cacheControl(true, false))
                    .header(PRAGMA, NO_CACHE)
                    .header(DPOP_NONCE, generateDpopNonce()).build());
        }
    }

    private String generateDpopNonce() {
        final String nonce = UUID.randomUUID().toString();
        cacheService.put(appConfiguration.getDpopNonceCacheTime(), DPOP_NONCE_CACHE_PREFIX + nonce, nonce);
        return nonce;
    }

    private void validateDpopHeader(Jwt dpop) throws InvalidJwtException {
        if (dpop.getHeader().getType() != JwtType.DPOP_PLUS_JWT) {
            throw new InvalidJwtException("Invalid DPoP Proof Header. The typ header must be dpop+jwt.");
        }
        if (dpop.getHeader().getSignatureAlgorithm() == null) {
            throw new InvalidJwtException("Invalid DPoP Proof Header. The typ header must be dpop+jwt.");
        }
        if (dpop.getHeader().getJwk() == null) {
            throw new InvalidJwtException("Invalid DPoP Proof Header. The jwk header is required.");
        }
    }

    private Response response(Response.ResponseBuilder builder, OAuth2AuditLog oAuth2AuditLog) {
        builder.cacheControl(ServerUtil.cacheControl(true, false));
        builder.header(PRAGMA, NO_CACHE);

        applicationAuditLogger.sendMessage(oAuth2AuditLog);

        return builder.build();
    }

    private Response.ResponseBuilder error(int status, TokenErrorResponseType type, String reason) {
        return Response.status(status).type(MediaType.APPLICATION_JSON_TYPE).entity(errorResponseFactory.errorAsJson(type, reason));
    }

    /**
     * Validates a DPoP proof (RFC 9449) for one specific request: typ, alg, jwk, signature, {@code htm} equal to
     * {@code expectedHtm}, {@code htu} equal to {@code expectedHtu} (query and fragment ignored), {@code iat} inside
     * the configured timeframe (past and future), unused {@code jti} and, when configured, the server nonce.
     *
     * @return RFC 7638 thumbprint of the proof key
     * @throws InvalidJwtException the proof is not valid for this request
     */
    public String validateDpopForRequest(String dpopStr, String expectedHtm, String expectedHtu) throws InvalidJwtException {
        if (StringUtils.isBlank(dpopStr)) {
            throw new InvalidJwtException("DPoP proof is absent.");
        }

        final Jwt dpop = Jwt.parseOrThrow(dpopStr);
        validateDpopHeader(dpop);

        final String htm = dpop.getClaims().getClaimAsString(DPoPJwtPayloadParam.HTM);
        final String htu = dpop.getClaims().getClaimAsString(DPoPJwtPayloadParam.HTU);
        final Long iat = dpop.getClaims().getClaimAsLong(DPoPJwtPayloadParam.IAT);
        final String jti = dpop.getClaims().getClaimAsString(DPoPJwtPayloadParam.JTI);
        if (StringUtils.isBlank(htm) || StringUtils.isBlank(htu) || iat == null || StringUtils.isBlank(jti)) {
            throw new InvalidJwtException("Invalid DPoP Proof Payload. htm, htu, iat and jti are required.");
        }
        if (!htm.equals(expectedHtm)) {
            throw new InvalidJwtException("Invalid DPoP Proof. htm does not match the request method.");
        }
        if (!htuMatches(htu, expectedHtu)) {
            throw new InvalidJwtException("Invalid DPoP Proof. htu does not match the request URI.");
        }

        final long iatMillis = iat < 100_000_000_000L ? iat * 1000L : iat;
        final long ageSeconds = (System.currentTimeMillis() - iatMillis) / 1000;
        final int timeframe = appConfiguration.getDpopTimeframe();
        if (ageSeconds > timeframe || -ageSeconds > timeframe) {
            throw new InvalidJwtException("Invalid DPoP Proof. iat is outside the accepted timeframe.");
        }

        final String thumbprint;
        try {
            final JSONWebKey jwk = JSONWebKey.fromJSONObject(dpop.getHeader().getJwk());
            thumbprint = jwk.getJwkThumbprint();
            if (!validateDpopSignature(dpop, jwk, thumbprint)) {
                throw new InvalidJwtException("Invalid DPoP Proof. Signature is not valid.");
            }
        } catch (InvalidJwtException e) {
            throw e;
        } catch (Exception e) {
            throw new InvalidJwtException("Invalid DPoP Proof. " + e.getMessage(), e);
        }

        final String cacheKey = "dpop_jti_" + jti;
        if (cacheService.get(cacheKey) != null) {
            throw new InvalidJwtException("Invalid DPoP Proof. The jti param has been used before.");
        }
        cacheService.put(appConfiguration.getDpopJtiCacheTime(), cacheKey, new DPoPJti(jti, iat, htu));

        try {
            validateDpopNonce(dpop.getClaims().getClaimAsString(DPoPJwtPayloadParam.NONCE));
        } catch (WebApplicationException e) {
            throw new InvalidJwtException("Invalid DPoP Proof. Server nonce is missing or stale.");
        }
        return thumbprint;
    }

    /**
     * Compares DPoP {@code htu} with the request URI: query and fragment are ignored, scheme and host are
     * case-insensitive, the path is compared exactly.
     */
    public static boolean htuMatches(String htu, String requestUri) {
        if (htu == null || requestUri == null) {
            return false;
        }
        try {
            final java.net.URI a = new java.net.URI(htu);
            final java.net.URI b = new java.net.URI(requestUri);
            return StringUtils.equalsIgnoreCase(a.getScheme(), b.getScheme())
                    && StringUtils.equalsIgnoreCase(a.getHost(), b.getHost())
                    && effectivePort(a) == effectivePort(b)
                    && StringUtils.equals(StringUtils.defaultIfEmpty(a.getRawPath(), "/"), StringUtils.defaultIfEmpty(b.getRawPath(), "/"));
        } catch (java.net.URISyntaxException e) {
            return false;
        }
    }

    private static int effectivePort(java.net.URI uri) {
        if (uri.getPort() != -1) {
            return uri.getPort();
        }
        return "http".equalsIgnoreCase(uri.getScheme()) ? 80 : 443;
    }

    public static String getDpopJwkThumbprint(String dpopStr) throws InvalidJwtException, NoSuchAlgorithmException, JWKException, NoSuchProviderException {
        final Jwt dpop = Jwt.parseOrThrow(dpopStr);
        JSONWebKey jwk = JSONWebKey.fromJSONObject(dpop.getHeader().getJwk());
        return jwk.getJwkThumbprint();
    }

    public String getDPoPJwkThumbprint(HttpServletRequest httpRequest, Client client, OAuth2AuditLog oAuth2AuditLog) {
        try {
            String dpopStr = httpRequest.getHeader(DPOP);
            final boolean isDpopBlank = StringUtils.isBlank(dpopStr);

            if (isTrue(client.getAttributes().getDpopBoundAccessToken()) && isDpopBlank) {
                log.debug("Client requires DPoP bound access token. Invalid request - DPoP header is not set.");
                throw new WebApplicationException(response(error(400, TokenErrorResponseType.INVALID_DPOP_PROOF, "Invalid request - DPoP header is not set."), oAuth2AuditLog));
            }

            if (isDpopBlank) return null;

            if (!Boolean.TRUE.equals(httpRequest.getAttribute(DPOP_PROOF_VALIDATED_ATTRIBUTE))) {
                if (!validateDpop(dpopStr, httpRequest)) {
                    throw new InvalidJwtException("Invalid DPoP Proof.");
                }
                httpRequest.setAttribute(DPOP_PROOF_VALIDATED_ATTRIBUTE, Boolean.TRUE);
            }

            String dpopJwkThumbprint = getDpopJwkThumbprint(dpopStr);

            if (dpopJwkThumbprint == null)
                throw new InvalidJwtException("Invalid DPoP Proof Header. The jwk header is not valid.");

            return dpopJwkThumbprint;
        } catch (InvalidJwtException | JWKException | NoSuchAlgorithmException | NoSuchProviderException e) {
            throw new WebApplicationException(response(error(400, TokenErrorResponseType.INVALID_DPOP_PROOF, e.getMessage()), oAuth2AuditLog));
        }
    }

    public void validateDpopThumprintIsPresent(String dpopJkt, String state) {
        if (BooleanUtils.isTrue(appConfiguration.getDpopJktForceForAuthorizationCode()) && StringUtils.isBlank(dpopJkt)) {
            throw new WebApplicationException(Response
                    .status(Response.Status.BAD_REQUEST.getStatusCode())
                    .type(MediaType.APPLICATION_JSON_TYPE)
                    .entity(errorResponseFactory.getErrorAsJson(AuthorizeErrorResponseType.INVALID_REQUEST, state, "dpop_jkt is absent"))
                    .build());
        }
    }

    public void validateDpopThumprint(String existingThumprint, String requestThumprint) {
        if (StringUtils.isBlank(existingThumprint) && isFalse(appConfiguration.getDpopJktForceForAuthorizationCode())) {
            return; // nothing to check
        }

        if (!StringUtils.equals(existingThumprint, requestThumprint)) {
            log.debug("DPoP Thumprint between saved one '{}' and send in request '{}' does NOT match. Reject request.", existingThumprint, requestThumprint);
            throw new WebApplicationException(Response
                    .status(Response.Status.BAD_REQUEST)
                    .type(MediaType.APPLICATION_JSON_TYPE)
                    .entity(errorResponseFactory.errorAsJson(TokenErrorResponseType.INVALID_DPOP_PROOF, "Thumprint does not match"))
                    .cacheControl(ServerUtil.cacheControl(true, false))
                    .header(PRAGMA, NO_CACHE)
                    .build());
        }
    }
}
