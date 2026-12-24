package io.jans.lock.service.openid;

import static jakarta.ws.rs.core.Response.Status.INTERNAL_SERVER_ERROR;
import static jakarta.ws.rs.core.Response.Status.UNAUTHORIZED;

import java.lang.annotation.Annotation;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Method;
import java.net.URL;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.apache.commons.lang3.StringUtils;
import org.json.JSONObject;
import org.slf4j.Logger;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.jans.as.client.OpenIdConfigurationResponse;
import io.jans.as.client.service.ClientFactory;
import io.jans.as.client.service.IntrospectionService;
import io.jans.as.model.common.IntrospectionResponse;
import io.jans.as.model.crypto.AuthCryptoProvider;
import io.jans.as.model.crypto.signature.AlgorithmFamily;
import io.jans.as.model.crypto.signature.SignatureAlgorithm;
import io.jans.as.model.exception.InvalidJwtException;
import io.jans.as.model.jwt.Jwt;
import io.jans.as.model.jwt.JwtClaimName;
import io.jans.as.model.jwt.JwtClaims;
import io.jans.lock.service.OpenIdService;
import io.jans.lock.service.security.AuthenticatedClient;
import io.jans.lock.service.security.AuthorizationOutcome;
import io.jans.lock.service.security.BearerChallenge;
import io.jans.service.security.api.ProtectedApi;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Response;

@ApplicationScoped
public class OpenIdProtectionService implements OpenIdProtection {

    /** OAuth {@code client_id} claim; not among the {@link JwtClaimName} constants. */
    static final String CLIENT_ID_CLAIM = "client_id";

    static final String X5T_S256_CLAIM = "x5t#S256";

    /** Part of the AS error text when the token used on the introspection endpoint lacks a scope the AS requires. */
    static final String INTROSPECTION_SCOPE_REASON = "used to access introspection endpoint does not have";

    @Inject
    private Logger log;

    @Inject
    private OpenIdService openIdService;
    
    private IntrospectionService introspectionService;
    
    private OpenIdConfigurationResponse oidcConfig;
    
    private ObjectMapper mapper;

    @PostConstruct
    private void init() {
        try {
            mapper = new ObjectMapper();
            oidcConfig = openIdService.getOpenIdConfiguration();
            
            String introspectionEndpoint = oidcConfig.getIntrospectionEndpoint();
            introspectionService = ClientFactory.instance().createIntrospectionService(introspectionEndpoint, ClientFactory.instance().createEngine());
        } catch (Exception e) {
            log.error(e.getMessage(), e);
        }
    }

    /**
     * Validates the incoming request's access token for the resource and returns an HTTP error response when authorization fails.
     *
     * <p>Accepts either a JWT or an opaque token. For opaque tokens, performs token introspection. For JWTs, validates issuer, expiration,
     * cryptographic signature (HMAC-signed tokens are rejected), and required scopes for the target resource.</p>
     *
     * <p>This is the legacy allow/deny view of {@link #authorize}; the decision logic lives there.</p>
     *
     * @param bearerToken Authorization bearer token
     * @param resourceInfo information about the target resource used to determine required scopes
     * @return a Response describing the authorization failure (UNAUTHORIZED for a missing, expired, inactive or invalid token, FORBIDDEN for a missing scope,
     *         or INTERNAL_SERVER_ERROR) or `null` if authorization succeeds
     */
    public Response processAuthorization(String bearerToken, ResourceInfo resourceInfo) {
        return authorize(bearerToken, resourceInfo).getErrorResponse();
    }

    /**
     * Same decision as {@link #processAuthorization}, additionally reporting the authenticated
     * client on allow: {@code client_id} (fallback {@code azp}) from the JWT claims, or
     * {@code client_id} from the introspection response. The client id may be {@code null} when
     * the token carries none; that is not a denial here.
     */
    @Override
    public AuthorizationOutcome authorize(String bearerToken, ResourceInfo resourceInfo) {
        try {
            boolean authFound = StringUtils.isNotEmpty(bearerToken);
            log.debug("Authorization header{} found", authFound ? "" : " not");

            if (!authFound) {
                log.debug("Request is missing authorization header");
                // See section 3.12 RFC 7644
                return AuthorizationOutcome.denied(BearerChallenge.missingCredentials("No authorization header found"));
            }

            bearerToken = bearerToken.replaceFirst("Bearer\\s+","");
            log.debug("Validating bearer token");

            List<String> scopes = getRequestedScopes(resourceInfo);
            log.debug("Call requires scopes: {}", scopes);

            Jwt jwt = tokenAsJwt(bearerToken);
            if (jwt == null) {
                // Do standard token validation
                IntrospectionResponse iresp = null;
                try {
                    iresp = introspectionService.introspectToken("Bearer " + bearerToken, bearerToken);
                } catch (WebApplicationException e) {
                    log.error(e.getMessage());
                    if (isInvalidTokenRejection(e.getResponse())) {
                        // The AS authenticates the introspection call with the token itself, so it answers 401 for an expired, revoked or unknown token
                        return AuthorizationOutcome.denied(BearerChallenge.invalidToken("Invalid token", "The access token is expired, revoked or invalid"));
                    }
                } catch (Exception e) {
                    log.error(e.getMessage());
                }

                Response introspectionFailure = processIntrospectionResponse(iresp, scopes);
                if (introspectionFailure != null || iresp == null) {
                    return AuthorizationOutcome.denied(introspectionFailure);
                }

                return AuthorizationOutcome.allowed(new AuthenticatedClient(iresp.getClientId(), false, iresp.getScope()));
            }

            // Process the JWT: validate isuer, expiration and signature
            JwtClaims claims = jwt.getClaims();

            if (!oidcConfig.getIssuer().equals(claims.getClaimAsString(JwtClaimName.ISSUER))) {
                return AuthorizationOutcome.denied(BearerChallenge.invalidToken("Invalid token issuer", "The access token issuer is invalid"));
            }

            int exp = Optional.ofNullable(claims.getClaimAsInteger(JwtClaimName.EXPIRATION_TIME)).orElse(0);
            if (1000L * exp < System.currentTimeMillis()) {
                return AuthorizationOutcome.denied(BearerChallenge.invalidToken("Expired token", "The access token expired"));
            }

            AuthCryptoProvider cryptoProvider = new AuthCryptoProvider(null, null, null, true);
            SignatureAlgorithm signatureAlg = jwt.getHeader().getSignatureAlgorithm();

            if (AlgorithmFamily.HMAC.equals(signatureAlg.getFamily())) {
                // It is "expensive" to get the associated client secret
                return AuthorizationOutcome.denied(simpleResponse(INTERNAL_SERVER_ERROR,
                        "HMAC algorithm not allowed for token signature. Please use an algorithm in the EC, ED, or RSA family for signing"));
            }

            Map<?, ?> jwks = mapper.readValue(new URL(oidcConfig.getJwksUri()), Map.class);
            boolean valid = cryptoProvider.verifySignature(jwt.getSigningInput(), jwt.getEncodedSignature(),
                    jwt.getHeader().getKeyId(), new JSONObject(jwks), null, signatureAlg);

            if (!valid) {
                log.error("Invalid token signature");
                return AuthorizationOutcome.denied(BearerChallenge.invalidToken("Invalid token signature", "The access token signature is invalid"));
            }

            // jans-auth-server puts the mTLS binding in a top-level x5t#S256 claim, not under cnf
            if (claims.hasClaim(JwtClaimName.CNF) || StringUtils.isNotBlank(claims.getClaimAsString(X5T_S256_CLAIM))) {
                return AuthorizationOutcome.denied(senderConstrainedTokenDenial());
            }

            List<String> tokenScopes = claims.getClaimAsStringList("scope");    //tokenScopes is never null
            if (tokenScopes.containsAll(scopes)) {
                return AuthorizationOutcome.allowed(new AuthenticatedClient(clientIdFromClaims(claims), true, tokenScopes));
            }

            String msg = "Insufficient scopes";
            log.error("{}. Token scopes: {}", msg, tokenScopes);

            // See section 3.12 RFC 7644
            return AuthorizationOutcome.denied(BearerChallenge.insufficientScope(msg, "The access token lacks a required scope", scopes));
        } catch (Exception e) {
            log.error(e.getMessage(), e);
            return AuthorizationOutcome.denied(simpleResponse(INTERNAL_SERVER_ERROR, e.getMessage()));
        }
    }

    /**
     * DPoP or mTLS bound tokens ({@code cnf}) need proof of possession, which this bearer path does not verify.
     */
    private Response senderConstrainedTokenDenial() {
        log.error("Sender-constrained access token presented as bearer token");
        return BearerChallenge.invalidToken("Sender-constrained token", "The access token is bound to a key and cannot be used as a bearer token");
    }

    /**
     * @return the {@code client_id} claim, falling back to {@code azp}; {@code null} if neither is present
     */
    static String clientIdFromClaims(JwtClaims claims) {
        if (claims == null) {
            return null;
        }

        String clientId = claims.getClaimAsString(CLIENT_ID_CLAIM);
        if (StringUtils.isBlank(clientId)) {
            clientId = claims.getClaimAsString(JwtClaimName.AUTHORIZED_PARTY);
        }

        return StringUtils.isBlank(clientId) ? null : clientId;
    }

    /**
     * The AS also answers 401 when a valid token lacks the scope its configuration requires for
     * introspection; that is no evidence the token is invalid, so it is not reported as such.
     */
    private boolean isInvalidTokenRejection(Response response) {
        if (response.getStatus() != UNAUTHORIZED.getStatusCode()) {
            return false;
        }

        String body;
        try {
            body = response.hasEntity() ? response.readEntity(String.class) : "";
        } catch (Exception e) {
            body = "";
        }

        return !StringUtils.contains(body, INTROSPECTION_SCOPE_REASON);
    }

    public Response processIntrospectionResponse(IntrospectionResponse iresponse, List<String> scopes) {
        if (iresponse == null) {
            // Introspection failed: the token was not judged, so a new token would not help
            log.error("Token introspection returned no response");
            return simpleResponse(Response.Status.FORBIDDEN, "Invalid token or insufficient scopes");
        }

        if (!iresponse.isActive()) {
            log.error("Inactive token");
            return BearerChallenge.invalidToken("Inactive token", "The access token is expired, revoked or invalid");
        }

        if (iresponse.getCnf() != null && !iresponse.getCnf().isEmpty()) {
            return senderConstrainedTokenDenial();
        }

        List<String> tokenScopes = iresponse.getScope();
        if (tokenScopes == null || !tokenScopes.containsAll(scopes)) {
            String msg = "Insufficient scopes";
            log.error("{}. Token scopes: {}", msg, tokenScopes);
            // See section 3.12 RFC 7644
            return BearerChallenge.insufficientScope(msg, "The access token lacks a required scope", scopes);
        }

        return null;
    }

    private Jwt tokenAsJwt(String token) {
        Jwt jwt = null;
        try {
            jwt = Jwt.parse(token);
            if (log.isTraceEnabled()) {
            	log.trace("This looks like a JWT token");
            }
        } catch (InvalidJwtException e) {
            log.trace("Not a JWT token");
        }
        
        return jwt;
    }

    private List<String> getRequestedScopes(ResourceInfo resourceInfo) {
        List<String> scopes = new ArrayList<>();
        scopes.addAll(getScopesFromAnnotation(resourceInfo.getResourceClass()));
        scopes.addAll(getScopesFromAnnotation(resourceInfo.getResourceMethod()));

        Method baseMethod = resourceInfo.getResourceMethod();
        for (Class<?> interfaces : resourceInfo.getResourceClass().getInterfaces()) {
            scopes.addAll(getScopesFromAnnotation(interfaces));
            
            Method method = null;
			try {
				method = interfaces.getDeclaredMethod(baseMethod.getName(), baseMethod.getParameterTypes());
			} catch (NoSuchMethodException | SecurityException e) {
				// It's expected behavior
			}
            if (method != null) {
                scopes.addAll(getScopesFromAnnotation(method));
            }

        }

        return scopes;
    }

    private List<String> getScopesFromAnnotation(AnnotatedElement elem) {		
        return optAnnnotation(elem, ProtectedApi.class).map(ProtectedApi::scopes)
            .map(Arrays::asList).orElse(Collections.emptyList());
    }	

    private static <T extends Annotation> Optional<T> optAnnnotation(AnnotatedElement elem, Class<T> cls) {
        return Optional.ofNullable(elem.getAnnotation(cls));
    }

    public Response simpleResponse(Response.Status status, String detail) {
        return Response.status(status).entity(detail).build();
    }

}