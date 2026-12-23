package io.jans.shibboleth.trust.activation.error;

public class EpisodeFinalizing extends ActivationError {

    private EpisodeFinalizing(String message) {
        super(message);
    }

    public static EpisodeFinalizing instance() {

        return new EpisodeFinalizing("The trust relationship's current episode is being finalized");
    }
}