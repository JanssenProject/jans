package io.jans.shibboleth.trust.activation.model;

import io.jans.kernel.RequiredValueMissing;
import io.jans.kernel.Result;
import io.jans.shibboleth.trust.shared.diagnostics.ActivationDiagnostics;

/**
 * A durably-authorized in-flight finalization: the episode that has won the finalization boundary and whose
 * external finalize + terminal save may not have landed. Recovered by a sweep after a crash.
 */
public final class Finalization {

    private final TrustRelationshipRef trustRelationshipId;
    private final WorkItemId itemId;
    private final ActivationDiagnostics diagnostics;

    private Finalization(TrustRelationshipRef trustRelationshipId, WorkItemId itemId, ActivationDiagnostics diagnostics) {

        this.trustRelationshipId = trustRelationshipId;
        this.itemId = itemId;
        this.diagnostics = diagnostics;
    }

    public static Result<Finalization> of(TrustRelationshipRef trustRelationshipId, WorkItemId itemId,
                                          ActivationDiagnostics diagnostics) {

        if (trustRelationshipId == null) {

            return Result.failure(RequiredValueMissing.forField(Finalization.class, "trustRelationshipId"));
        }

        if (itemId == null) {

            return Result.failure(RequiredValueMissing.forField(Finalization.class, "itemId"));
        }

        if (diagnostics == null) {

            return Result.failure(RequiredValueMissing.forField(Finalization.class, "diagnostics"));
        }

        return Result.success(new Finalization(trustRelationshipId, itemId, diagnostics));
    }

    public TrustRelationshipRef trustRelationshipId() {

        return trustRelationshipId;
    }

    public WorkItemId itemId() {

        return itemId;
    }

    public ActivationDiagnostics diagnostics() {

        return diagnostics;
    }
}