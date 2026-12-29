package io.jans.shibboleth.trust.activation.error;

import java.time.Instant;

public class LeaseExpiresBeforeGranted extends ActivationError {
    
    private final Instant grantedAt;
    private final Instant expiresAt;
    private LeaseExpiresBeforeGranted(String message,Instant grantedAt, Instant expiresAt) {

        super(message);
        this.grantedAt = grantedAt;
        this.expiresAt = expiresAt;
    }

    public static LeaseExpiresBeforeGranted instance(Instant grantedAt, Instant expiresAt) {

        final String message = String.format(
            "Cannot grant lease whose expiry time `%s` before its grant time `%s`",
            grantedAt,expiresAt
        );
        return new LeaseExpiresBeforeGranted(message, grantedAt, expiresAt);
    }
}
