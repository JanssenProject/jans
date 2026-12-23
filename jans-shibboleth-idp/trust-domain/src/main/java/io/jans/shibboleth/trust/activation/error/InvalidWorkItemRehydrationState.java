package io.jans.shibboleth.trust.activation.error;

import io.jans.shibboleth.trust.activation.model.WorkItemState;

public class InvalidWorkItemRehydrationState extends ActivationError {

    private final WorkItemState state;
    
    private InvalidWorkItemRehydrationState(String message, WorkItemState state) {

        super(message);
        this.state = state;
    }

    public static InvalidWorkItemRehydrationState instance(WorkItemState state) {

        final String message = String.format(
            "WorkItem cannot be rehydrated with state `%s`",
            state
        );
        
        return new InvalidWorkItemRehydrationState(message, state);
    }
}
