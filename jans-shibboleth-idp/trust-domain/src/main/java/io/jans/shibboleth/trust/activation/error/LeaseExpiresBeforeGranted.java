package io.jans.shibboleth.trust.activation.error;

import java.time.Instant;

public class LeaseExpiresBeforeGranted extends ActivationError {
    
    private final Instant grantedAt;
    private final Instant expiresAt;
    public LeaseExpiresBeforeGranted(Instant grantedAt, Instant expiresAt) {

        super("");
        this.grantedAt = grantedAt;
        this.expiresAt = expiresAt;
        this.message = String.format("Lease expiry time `%s` is before its grant time `%s`",
            expiresAt.toString(),grantedAt.toString() );
    }
}
