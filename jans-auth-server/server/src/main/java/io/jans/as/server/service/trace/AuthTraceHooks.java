package io.jans.as.server.service.trace;

import io.jans.as.model.trace.AuthTraceService;
import io.jans.as.model.trace.AuthenticationTraceData;
import io.jans.as.model.trace.ExecutionStartedTraceData;
import io.jans.as.model.trace.IdJagTraceData;
import io.jans.as.model.trace.IdTokenTraceData;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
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
            log.error("TRACE producer failed to emit an authentication record", e);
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
            log.error("TRACE producer failed to bind an id_token", e);
        }
    }

    public void onIdJagIssued(Supplier<IdJagTraceData> data) {
        final AuthTraceService service = enabledService();
        if (service == null) {
            return;
        }
        try {
            service.onIdJagIssued(data.get());
        } catch (RuntimeException | LinkageError e) {
            log.error("TRACE producer failed to bind an ID-JAG", e);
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
            log.error("TRACE producer failed to prepare an execution", e);
            return Collections.emptyMap();
        }
    }

    public void afterIdJagAccessToken(Supplier<ExecutionStartedTraceData> data) {
        final AuthTraceService service = enabledService();
        if (service == null) {
            return;
        }
        try {
            service.afterIdJagAccessToken(data.get());
        } catch (RuntimeException | LinkageError e) {
            log.error("TRACE producer failed to emit an execution record", e);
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
