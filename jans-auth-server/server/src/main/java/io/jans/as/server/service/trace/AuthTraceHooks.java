package io.jans.as.server.service.trace;

import io.jans.as.common.model.common.User;
import io.jans.as.model.jwt.Jwt;
import io.jans.as.model.jwt.JwtClaimName;
import io.jans.as.model.trace.AuthTraceService;
import io.jans.as.model.trace.AuthenticationTraceData;
import io.jans.as.model.trace.ExecutionStartedTraceData;
import io.jans.as.model.trace.IdJagTraceData;
import io.jans.as.model.trace.IdTokenTraceData;
import io.jans.as.server.util.TokenHashUtil;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;

import java.util.Collections;
import java.util.Date;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Calls the optional TRACE producer ({@link AuthTraceService}, jans-auth-trace module) from the core.
 * <p>
 * Without the module, or while emission is disabled, every method returns at once. A failure in the producer is
 * logged and never reaches the authentication or token flow. Data suppliers run only when emission is enabled, so
 * the core does no extra work otherwise.
 */
@ApplicationScoped
public class AuthTraceHooks {

    @Inject
    private Logger log;

    @Inject
    private Instance<AuthTraceService> traceServices;

    private final AtomicBoolean ambiguityReported = new AtomicBoolean();

    public boolean isEnabled() {
        return enabledService() != null;
    }

    public String prepareAuthentication(Map<String, String> sessionAttributes, Date authenticationTime) {
        final AuthTraceService service = enabledService();
        if (service == null) {
            return null;
        }
        try {
            return service.prepareAuthentication(sessionAttributes, authenticationTime);
        } catch (RuntimeException | LinkageError e) {
            log.error("TRACE producer failed to prepare an authentication record", e);
            return null;
        }
    }

    public void onAuthenticated(Supplier<AuthenticationTraceData> data) {
        final AuthTraceService service = enabledService();
        if (service == null) {
            return;
        }
        try {
            service.onAuthenticated(data.get());
        } catch (RuntimeException | LinkageError e) {
            log.error("TRACE producer failed to emit an authentication record");
        }
    }

    public void onIdTokenIssued(Supplier<IdTokenTraceData> data) {
        final AuthTraceService service = enabledService();
        if (service == null) {
            return;
        }
        try {
            service.onIdTokenIssued(data.get());
        } catch (RuntimeException | LinkageError e) {
            log.error("TRACE producer failed to bind an id_token");
        }
    }

    public void onIdJagIssued(Supplier<IdJagTraceData> data) {
        final AuthTraceService service = enabledService();
        if (service == null) {
            return;
        }
        try {
            final IdJagTraceData binding = data.get();
            if (binding != null) {
                service.onIdJagIssued(binding);
            }
        } catch (RuntimeException | LinkageError e) {
            log.error("TRACE producer failed to bind an ID-JAG");
        }
    }

    public Map<String, String> beforeIdJagAccessToken(String idJagJti) {
        final AuthTraceService service = enabledService();
        if (service == null) {
            return Collections.emptyMap();
        }
        try {
            final Map<String, String> result = service.beforeIdJagAccessToken(idJagJti);
            return result != null ? result : Collections.emptyMap();
        } catch (RuntimeException | LinkageError e) {
            log.error("TRACE producer failed to prepare an execution");
            return Collections.emptyMap();
        }
    }

    public boolean managesIdJagAccessToken(String issuer) {
        final AuthTraceService service = enabledService();
        try {
            return service != null && service.managesIdJagAccessToken(issuer);
        } catch (RuntimeException | LinkageError e) {
            log.error("TRACE producer failed to report ID-JAG support");
            return false;
        }
    }

    static String userFingerprint(User user) {
        try {
            final String inum = user == null ? null : user.getAttribute("inum");
            return StringUtils.isBlank(inum) ? null : TokenHashUtil.traceFingerprint(inum);
        } catch (RuntimeException e) {
            // Missing account evidence disables only bootstrap. The exception may contain user data.
            return null;
        }
    }

    public Map<String, String> beforeIdJagAccessToken(Jwt validated, String compact, User user, String clientId) {
        final AuthTraceService service = enabledService();
        if (service == null || validated == null || compact == null) {
            return Collections.emptyMap();
        }
        try {
            final Map<String, String> pair = service.beforeIdJagAccessToken(
                    validated.getClaims().getClaimAsString(JwtClaimName.ISSUER),
                    validated.getClaims().getClaimAsString(JwtClaimName.JWT_ID),
                    TokenHashUtil.traceFingerprint(compact), userFingerprint(user), clientId);
            return pair == null ? Collections.emptyMap() : Map.copyOf(pair);
        } catch (RuntimeException | LinkageError e) {
            log.error("TRACE producer failed to prepare an ID-JAG execution");
            return Collections.emptyMap();
        }
    }

    public void afterIdJagAccessToken(Supplier<ExecutionStartedTraceData> data) {
        final AuthTraceService service = enabledService();
        if (service == null) {
            return;
        }
        try {
            final ExecutionStartedTraceData issued = data.get();
            if (issued == null) {
                return;
            }
            if (issued.getSkipReason() != null) {
                service.onIdJagAccessTokenSkipped(issued.getExecutionAttributes(), issued.getSkipReason());
            } else {
                service.afterIdJagAccessToken(issued);
            }
        } catch (RuntimeException | LinkageError e) {
            log.error("TRACE producer failed to emit an execution record");
        }
    }

    public void clearIdJagAccessToken() {
        final AuthTraceService service = service();
        if (service == null) {
            return;
        }
        try {
            service.clearIdJagAccessToken();
        } catch (RuntimeException | LinkageError e) {
            log.error("TRACE producer failed to clear an execution");
        }
    }

    private AuthTraceService enabledService() {
        final AuthTraceService service = service();
        if (service == null) {
            return null;
        }
        try {
            return service.isEnabled() ? service : null;
        } catch (RuntimeException | LinkageError e) {
            log.error("TRACE producer failed to report its state", e);
            return null;
        }
    }

    private AuthTraceService service() {
        try {
            if (traceServices.isResolvable()) {
                return traceServices.get();
            }
            if (traceServices.isAmbiguous() && !ambiguityReported.getAndSet(true)) {
                log.warn("TRACE emission is off: more than one AuthTraceService implementation is deployed");
            }
            return null;
        } catch (RuntimeException | LinkageError e) {
            log.error("TRACE producer could not be resolved", e);
            return null;
        }
    }
}
