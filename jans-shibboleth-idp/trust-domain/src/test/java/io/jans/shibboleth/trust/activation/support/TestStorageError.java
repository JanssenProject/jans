package io.jans.shibboleth.trust.activation.support;

import io.jans.shibboleth.trust.activation.error.ActivationError;

public final class TestStorageError extends ActivationError {

    private TestStorageError(String message) {
        super(message);
    }

    public static TestStorageError instance() {

        return new TestStorageError("Simulated storage failure");
    }
}
