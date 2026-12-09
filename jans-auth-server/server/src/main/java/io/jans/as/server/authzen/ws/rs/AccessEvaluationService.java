package io.jans.as.server.authzen.ws.rs;

import io.jans.as.common.model.registration.Client;
import io.jans.as.model.common.FeatureFlagType;
import io.jans.as.model.configuration.AppConfiguration;
import io.jans.as.model.error.ErrorResponseFactory;
import io.jans.as.server.model.common.AbstractToken;
import io.jans.as.server.model.common.AuthorizationGrant;
import io.jans.as.server.model.common.ExecutionContext;
import io.jans.as.server.service.ClientService;
import io.jans.as.server.service.ScopeService;
import io.jans.as.server.service.external.ExternalAccessEvaluationService;
import io.jans.as.server.service.token.TokenService;
import io.jans.model.authzen.*;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.apache.commons.codec.binary.Base64;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.apache.commons.lang3.BooleanUtils.isTrue;

/**
 * AuthZEN Access Evaluation Service.
 * Handles single and batch evaluations per AuthZEN spec.
 *
 * @author Yuriy Z
 */
@ApplicationScoped
public class AccessEvaluationService {

    public static final String ACCESS_EVALUATION_SCOPE = "access_evaluation";

    @Inject
    private Logger log;

    @Inject
    private ErrorResponseFactory errorResponseFactory;

    @Inject
    private ExternalAccessEvaluationService externalAccessEvaluationService;

    @Inject
    private AccessEvaluationValidator accessEvaluationValidator;

    @Inject
    private TokenService tokenService;

    @Inject
    private ClientService clientService;

    @Inject
    private AppConfiguration appConfiguration;

    @Inject
    private ScopeService scopeService;

    /**
     * Single evaluation.
     */
    public AccessEvaluationResponse evaluation(AccessEvaluationRequest request, ExecutionContext executionContext) {
        errorResponseFactory.validateFeatureEnabled(FeatureFlagType.ACCESS_EVALUATION);

        accessEvaluationValidator.validateAccessEvaluationRequest(request);

        final AccessEvaluationResponse response = externalAccessEvaluationService.externalEvaluate(request, executionContext);

        log.debug("Access Evaluation response {}", response);
        return response;
    }

    /**
     * Batch evaluations with semantic options.
     * Supports: execute_all, deny_on_first_deny, permit_on_first_permit
     */
    public AccessEvaluationsResponse evaluations(AccessEvaluationRequest request, ExecutionContext executionContext) {
        errorResponseFactory.validateFeatureEnabled(FeatureFlagType.ACCESS_EVALUATION);

        accessEvaluationValidator.validateAccessEvaluationsRequest(request);

        final List<AccessEvaluationRequest> evaluationRequests = request.getEvaluations();
        final String semantic = getEvaluationsSemantic(request.getOptions());
        final List<AccessEvaluationResponse> results = new ArrayList<>();

        for (AccessEvaluationRequest evalRequest : evaluationRequests) {
            // Merge defaults from parent request
            AccessEvaluationRequest mergedRequest = mergeWithDefaults(evalRequest, request);
            accessEvaluationValidator.validateAccessEvaluationRequest(mergedRequest);

            AccessEvaluationResponse response = externalAccessEvaluationService.externalEvaluate(mergedRequest, executionContext);
            results.add(response);

            // Apply semantic short-circuit logic per AuthZEN spec
            // When short-circuiting, add reason to the last response's context
            if (EvaluationOptions.DENY_ON_FIRST_DENY.equals(semantic) && !response.isDecision()) {
                log.debug("Batch evaluation short-circuited: deny_on_first_deny triggered");
                results.set(results.size() - 1, withShortCircuitReason(response, EvaluationOptions.DENY_ON_FIRST_DENY));
                break;
            }
            if (EvaluationOptions.PERMIT_ON_FIRST_PERMIT.equals(semantic) && response.isDecision()) {
                log.debug("Batch evaluation short-circuited: permit_on_first_permit triggered");
                results.set(results.size() - 1, withShortCircuitReason(response, EvaluationOptions.PERMIT_ON_FIRST_PERMIT));
                break;
            }
        }

        AccessEvaluationsResponse response = new AccessEvaluationsResponse(results);
        log.debug("Access Evaluations response {}", response);
        return response;
    }

    /**
     * Merge individual evaluation request with defaults from batch request.
     */
    protected AccessEvaluationRequest mergeWithDefaults(AccessEvaluationRequest evalRequest, AccessEvaluationRequest batchRequest) {
        AccessEvaluationRequest merged = new AccessEvaluationRequest();

        // Use individual values if present, otherwise fall back to defaults
        merged.setSubject(evalRequest.getSubject() != null ? evalRequest.getSubject() : batchRequest.getSubject());
        merged.setResource(evalRequest.getResource() != null ? evalRequest.getResource() : batchRequest.getResource());
        merged.setAction(evalRequest.getAction() != null ? evalRequest.getAction() : batchRequest.getAction());
        merged.setContext(evalRequest.getContext() != null ? evalRequest.getContext() : batchRequest.getContext());

        return merged;
    }

    /**
     * Get evaluations semantic, defaulting to execute_all.
     */
    protected String getEvaluationsSemantic(EvaluationOptions options) {
        if (options != null && StringUtils.isNotBlank(options.getEvaluationsSemantic())) {
            return options.getEvaluationsSemantic();
        }
        return EvaluationOptions.EXECUTE_ALL;
    }

    /**
     * Returns a copy of the response with the short-circuit reason in its context, per AuthZEN spec.
     * When batch evaluation short-circuits, the last response should include
     * context with reason indicating why processing stopped.
     * <p>
     * The response from the script is not modified: a script may return a shared instance,
     * such as {@link AccessEvaluationResponse#FALSE}, and the reason must not reach other responses.
     */
    protected AccessEvaluationResponse withShortCircuitReason(AccessEvaluationResponse response, String reason) {
        AccessEvaluationResponseContext context = copyOf(response.getContext());
        context.setReason(reason);
        return new AccessEvaluationResponse(response.isDecision(), context);
    }

    private static AccessEvaluationResponseContext copyOf(AccessEvaluationResponseContext context) {
        AccessEvaluationResponseContext copy = new AccessEvaluationResponseContext();
        if (context == null) {
            return copy;
        }
        copy.setId(context.getId())
                .setCode(context.getCode())
                .setReason(context.getReason())
                .setError(context.getError())
                .setReasonAdmin(context.getReasonAdmin())
                .setReasonUser(context.getReasonUser())
                .setMetadata(context.getMetadata());
        context.getExtra().forEach(copy::putExtra);
        return copy;
    }

    public void validateAuthorization(String authorization) {
        AuthorizationGrant grant = tokenService.getBearerAuthorizationGrant(authorization);
        if (grant != null) {
            final String authorizationAccessToken = tokenService.getBearerToken(authorization);
            final AbstractToken accessTokenObject = grant.getAccessToken(authorizationAccessToken);
            if (accessTokenObject != null && accessTokenObject.isValid()) {
                if (grant.getScopes() != null && grant.getScopes().contains(ACCESS_EVALUATION_SCOPE)) {
                    log.debug("Authorized with bearer token.");
                    return;
                } else {
                    log.error("access_token does not have {} scope.", ACCESS_EVALUATION_SCOPE);
                }
            } else {
                log.debug("Unable to find valid access token.");
            }
        } else {
            log.debug("Unable to find grant by bearer access token.");
        }

        if (isTrue(appConfiguration.getAccessEvaluationAllowBasicClientAuthorization()) && tokenService.isBasicAuthToken(authorization)) {
            log.debug("Trying to perform basic client authorization ...");
            String encodedCredentials = tokenService.getBasicToken(authorization);

            String token = new String(Base64.decodeBase64(encodedCredentials), StandardCharsets.UTF_8);

            int delim = token.indexOf(":");

            if (delim != -1) {
                String clientId = URLDecoder.decode(token.substring(0, delim), StandardCharsets.UTF_8);
                String password = URLDecoder.decode(token.substring(delim + 1), StandardCharsets.UTF_8);
                if (clientService.authenticate(clientId, password)) {
                    log.debug("Authorized with basic client authentication successfully. client_id: {}", clientId);

                    final Client client = clientService.getClient(clientId);
                    List<String> clientScopes = scopeService.getScopeIdsByDns(client.getScopes() != null ? Arrays.asList(client.getScopes()) : new ArrayList<>());
                    if (clientScopes.contains(ACCESS_EVALUATION_SCOPE)) {
                        log.debug("Granted access to /evaluation endpoint. Client {} has scope {}.", clientId, ACCESS_EVALUATION_SCOPE);
                        return;
                    } else {
                        log.debug("Access denied to /evaluation endpoint. Client {} has no scope {}.", clientId, ACCESS_EVALUATION_SCOPE);
                    }
                }
            }
            log.debug("Unable to perform basic client authorization.");
        }

        final String msg = "Authorization is not valid. Please provide valid authorization in 'Authorization' header.";
        log.error(msg);
        throw new WebApplicationException(Response.status(Response.Status.UNAUTHORIZED)
                .type(MediaType.APPLICATION_JSON_TYPE)
                .entity(msg)
                .build());
    }
}
