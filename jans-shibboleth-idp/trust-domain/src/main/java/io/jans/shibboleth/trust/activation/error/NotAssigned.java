package io.jans.shibboleth.trust.activation.error;

public class NotAssigned extends ActivationError {

    private NotAssigned(String message) {
        super(message);
    }

    public static NotAssigned instance() {

        return new NotAssigned("The work item activation is not assigned and carries no lease");
    }
}
