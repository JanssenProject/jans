package io.jans.shibboleth.trust.activation.coordination;

import io.jans.shibboleth.trust.activation.model.TrustRelationshipRef;
import io.jans.shibboleth.trust.activation.model.WorkItemId;
import io.jans.shibboleth.trust.shared.diagnostics.ActivationDiagnostics;

/**
 * Applies activation diagnostics at the trust-relationship boundary. The implementation MUST be idempotent
 * per {@code itemId}: a repeated invocation for the same work item must not apply the activation twice.
 */
@FunctionalInterface
public interface FinalizeActivationPort {

    void finalizeActivation(WorkItemId itemId, TrustRelationshipRef trustRelationshipId, ActivationDiagnostics diagnostics);
}
