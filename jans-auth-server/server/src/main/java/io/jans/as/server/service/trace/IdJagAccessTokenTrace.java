package io.jans.as.server.service.trace;

import io.jans.as.model.crypto.signature.SignatureAlgorithm;
import io.jans.as.model.exception.InvalidJwtException;
import io.jans.as.model.jwt.Jwt;
import io.jans.as.model.jwt.JwtClaimName;
import io.jans.as.model.jwt.JwtClaims;
import io.jans.as.model.trace.ExecutionStartedTraceData;
import io.jans.as.model.trace.ExecutionStartedTraceData.SkipReason;
import io.jans.as.server.model.common.AuthorizationGrantType;
import io.jans.as.server.util.TokenHashUtil;
import io.jans.model.token.TokenAttributes;
import io.jans.model.token.TokenEntity;
import org.apache.commons.lang3.StringUtils;
import org.json.JSONArray;
import org.json.JSONException;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Passed directly to token creation. Scripts can access the execution context and its copies. */
public final class IdJagAccessTokenTrace {

    private static final String EXECUTION_ID = "trace_execution_id";
    private static final String AUTHORITY = "execution_authority";
    public static final Set<String> RESERVED_ATTRIBUTES = Set.of(EXECUTION_ID, AUTHORITY);

    private final Map<String, String> pair;
    private final String clientId;

    private IdJagAccessTokenTrace(Map<String, String> pair, String clientId) {
        this.pair = Map.copyOf(pair);
        this.clientId = clientId;
    }

    public static IdJagAccessTokenTrace from(Map<String, String> pair, String clientId, String issuer) {
        if (pair == null || pair.size() != 2 || StringUtils.isAnyBlank(clientId, issuer, pair.get(EXECUTION_ID))
                || !issuer.equals(pair.get(AUTHORITY))) {
            return new IdJagAccessTokenTrace(Map.of(), clientId);
        }
        return new IdJagAccessTokenTrace(pair, clientId);
    }

    public boolean isPrepared() {
        return !pair.isEmpty();
    }

    public void applyTo(JwtClaims claims) {
        RESERVED_ATTRIBUTES.forEach(claims::removeClaim);
        pair.forEach(claims::setClaim);
    }

    public void applyTo(TokenAttributes token) {
        token.setTraceExecutionId(pair.getOrDefault(EXECUTION_ID, ""));
        RESERVED_ATTRIBUTES.forEach(token.getAttributes()::remove);
        token.getAttributes().putAll(pair);
    }

    public static boolean isManaged(TokenEntity entity) {
        return entity != null && entity.isAccessToken()
                && AuthorizationGrantType.JWT_BEARER.getParamName().equals(entity.getGrantType())
                && entity.getAttributes().getTraceExecutionId() != null;
    }

    /** Copy only the local pair before an introspection script can edit the grant or its attributes. */
    public static Map<String, String> introspectionAttributes(TokenEntity entity, String issuer) {
        if (!isManaged(entity)) {
            return Map.of();
        }
        final Map<String, String> attributes = entity.getAttributes().getAttributes();
        final String executionId = entity.getAttributes().getTraceExecutionId();
        if (StringUtils.isAnyBlank(executionId, issuer) || !executionId.equals(attributes.get(EXECUTION_ID))
                || !issuer.equals(attributes.get(AUTHORITY))) {
            return Map.of();
        }
        return Map.of(EXECUTION_ID, executionId, AUTHORITY, issuer);
    }

    public ExecutionStartedTraceData issued(String code, TokenEntity entity, boolean jwtAccessToken) {
        if (!isPrepared()) {
            return null;
        }
        if (entity == null || !clientId.equals(entity.getClientId())
                || !TokenHashUtil.hash(code).equals(entity.getTokenCode())
                || !pair.equals(introspectionAttributes(entity, pair.get(AUTHORITY)))) {
            return ExecutionStartedTraceData.skipped(pair, SkipReason.STORED_TOKEN_MISMATCH);
        }

        final ExecutionStartedTraceData data = new ExecutionStartedTraceData()
                .setExecutionAttributes(pair)
                .setClientId(clientId)
                .setAccessTokenIssuer(pair.get(AUTHORITY));
        if (!jwtAccessToken) {
            if (entity.getExpirationDate() == null || entity.getScope() == null) {
                return ExecutionStartedTraceData.skipped(pair, SkipReason.INVALID_TOKEN_CLAIMS);
            }
            // Opaque tokens use the same audience and grant values as introspection.
            return data.setAccessTokenFingerprint(TokenHashUtil.traceFingerprint(code))
                    .setExpirationEpochSeconds(entity.getExpirationDate().getTime() / 1000)
                    .setGrantedScopes(scopes(entity.getScope()))
                    .setAudiences(List.of(clientId));
        }

        try {
            return issuedJwt(code, entity, data);
        } catch (InvalidJwtException | JSONException | IllegalArgumentException e) {
            return ExecutionStartedTraceData.skipped(pair, SkipReason.INVALID_TOKEN_CLAIMS);
        }
    }

    private ExecutionStartedTraceData issuedJwt(String code, TokenEntity entity, ExecutionStartedTraceData data)
            throws InvalidJwtException {
        final Jwt jwt = Jwt.parse(code);
        final SignatureAlgorithm algorithm = jwt.getHeader().getSignatureAlgorithm();
        if (StringUtils.isBlank(jwt.getEncodedSignature()) || algorithm == null || algorithm == SignatureAlgorithm.NONE) {
            return ExecutionStartedTraceData.skipped(pair, SkipReason.INVALID_TOKEN_CLAIMS);
        }
        final JwtClaims claims = jwt.getClaims();
        final Long expiration = claims.getClaimAsLong(JwtClaimName.EXPIRATION_TIME);
        final Object jti = claims.getClaim(JwtClaimName.JWT_ID);
        if (expiration == null || expiration <= 0 || (jti != null && !(jti instanceof String))
                || !pair.get(AUTHORITY).equals(claims.getClaim(JwtClaimName.ISSUER))
                || !clientId.equals(claims.getClaim(JwtClaimName.CLIENT_ID))
                || !pair.get(EXECUTION_ID).equals(claims.getClaim(EXECUTION_ID))
                || !pair.get(AUTHORITY).equals(claims.getClaim(AUTHORITY))) {
            return ExecutionStartedTraceData.skipped(pair, SkipReason.INVALID_TOKEN_CLAIMS);
        }

        final Object scope = claims.getClaim(JwtClaimName.SCOPE);
        data.setExpirationEpochSeconds(expiration)
                .setGrantedScopes(scopes(scope == null ? entity.getScope() : scope))
                .setAudiences(values(claims.getClaim(JwtClaimName.AUDIENCE)))
                .setResources(values(claims.getClaim(JwtClaimName.RESOURCE)));
        return jti == null ? data.setAccessTokenFingerprint(TokenHashUtil.traceFingerprint(code))
                : data.setAccessTokenJti((String) jti);
    }

    private static List<String> scopes(Object value) {
        if (value instanceof String) {
            return List.of(StringUtils.split((String) value));
        }
        return values(value);
    }

    private static List<String> values(Object value) {
        if (value == null) {
            return List.of();
        }
        if (value instanceof String) {
            return List.of((String) value);
        }
        if (!(value instanceof JSONArray)) {
            throw new IllegalArgumentException("Expected a string or an array of strings in the issued JWT");
        }
        final JSONArray array = (JSONArray) value;
        final List<String> result = new ArrayList<>();
        for (int i = 0; i < array.length(); i++) {
            result.add(array.getString(i));
        }
        return result;
    }
}
