package io.jans.shibboleth.trust.activation.error;

import java.time.Instant;

public class LeaseExpiryCannotBeShortened extends ActivationError {
    
    private final Instant newExpiresAt;
    private final Instant expiresAt;

    private LeaseExpiryCannotBeShortened(String message,Instant expiresAt, Instant newExpiresAt) {

        super(String.format("Current lease expiry is set to `%s`. Cannot be shortened to `%s`",expiresAt,newExpiresAt));
        this.newExpiresAt = newExpiresAt;
        this.expiresAt = expiresAt;
    }

    public static LeaseExpiryCannotBeShortened instance(Instant expiresAt, Instant newExpiresAt) {

        final String message = String.format(
            "Current lease expiry is set to `%s`. It cannot be shortened to `%s`",
            expiresAt,
            newExpiresAt
        );
        return new LeaseExpiryCannotBeShortened(message,expiresAt, newExpiresAt);
    }
}
