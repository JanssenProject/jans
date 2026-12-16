package io.jans.shibboleth.trust.activation.error;

import io.jans.shibboleth.trust.activation.lease.Lease;
import io.jans.shibboleth.trust.activation.model.WorkItem;

public class MismatchedLease extends ActivationError {
    
    private MismatchedLease(String message,WorkItem workItem, Lease lease) {

        super(message);
    }

    public static MismatchedLease instance(WorkItem workItem, Lease lease) {

        final String message = String.format (
            "WorkItem with id `%s` cannot be assigned a lease with workItem id `%s`",
            workItem.id(), lease.workItemId()
        );
        return new MismatchedLease(message,workItem,lease);
    }
}
