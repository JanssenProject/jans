package io.jans.shibboleth.trust.activation.error;

public class LeaseSuperseded extends ActivationError {

    private LeaseSuperseded(String message) {
        super(message);
    }

    public static LeaseSuperseded instance() {

        return new LeaseSuperseded("A later lease generation exists; this lease has been superseded");
    }
}
