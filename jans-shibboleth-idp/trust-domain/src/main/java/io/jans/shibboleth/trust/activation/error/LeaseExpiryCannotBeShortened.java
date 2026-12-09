package io.jans.shibboleth.trust.activation.error;

import java.time.Instant;

public class LeaseExpiryCannotBeShortened extends ActivationError {
    
    private final Instant newExpiresAt;
    private final Instant expiresAt;

    public LeaseExpiryCannotBeShortened(Instant newExpiresAt, Instant expiresAt) {

        super(String.format("Current lease expiry is set to `%s`. Cannot be shortened to `%s`",expiresAt,newExpiresAt));
        this.newExpiresAt = newExpiresAt;
        this.expiresAt = expiresAt;
    }
}
