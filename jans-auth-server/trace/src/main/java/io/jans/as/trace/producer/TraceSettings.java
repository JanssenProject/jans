/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.trace.producer;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

import io.jans.as.model.configuration.AppConfiguration;

/**
 * The configuration values that decide how a record is signed and where it is sent, read once.
 * <p>
 * A record is queued with the settings of its request. The worker signs it only if the live settings are still
 * equal, so a reload between queuing and signing cannot send a record with another key or to another endpoint.
 * Equality is by value: a configuration reload creates new objects with the same values.
 */
public final class TraceSettings {

    public static final String GENESIS_FIRST_OBSERVED = "first_observed";
    public static final String GENESIS_PRE_REGISTERED = "pre_registered";

    private final String issuer;
    private final String producerId;
    private final String lockDiscoveryUrl;
    private final String keyStorePath;
    private final String keyAlias;
    private final String encryptedKeyStorePassword;
    private final String chainGenesis;
    private final String tokenEndpoint;
    private final String clientId;
    private final String encryptedClientPassword;

    public TraceSettings(String issuer, String producerId, String lockDiscoveryUrl, String keyStorePath, String keyAlias,
            String encryptedKeyStorePassword, String chainGenesis, String tokenEndpoint, String clientId,
            String encryptedClientPassword) {
        this.issuer = issuer;
        this.producerId = producerId;
        this.lockDiscoveryUrl = lockDiscoveryUrl;
        this.keyStorePath = keyStorePath;
        this.keyAlias = keyAlias;
        this.encryptedKeyStorePassword = encryptedKeyStorePassword;
        this.chainGenesis = chainGenesis;
        this.tokenEndpoint = tokenEndpoint;
        this.clientId = clientId;
        this.encryptedClientPassword = encryptedClientPassword;
    }

    public static TraceSettings of(AppConfiguration c) {
        return new TraceSettings(c.getIssuer(), c.getTraceProducerId(), c.getTraceLockDiscoveryUrl(), c.getTraceSigningKey(),
                c.getTraceSigningKeyAlias(), c.getTraceSigningKeyPassword(), c.getTraceChainGenesis(),
                c.getTokenEndpoint(), c.getTraceClientId(), c.getTraceClientPassword());
    }

    /**
     * @return the names of required settings that are missing; empty when emission can run
     */
    public List<String> missing() {
        String[][] required = { { "issuer", issuer }, { "traceProducerId", producerId },
                { "traceLockDiscoveryUrl", lockDiscoveryUrl }, { "traceSigningKey", keyStorePath },
                { "traceSigningKeyAlias", keyAlias }, { "traceSigningKeyPassword", encryptedKeyStorePassword },
                { "tokenEndpoint", tokenEndpoint }, { "traceClientId", clientId },
                { "traceClientPassword", encryptedClientPassword } };
        return Arrays.stream(required).filter(r -> isBlank(r[1])).map(r -> r[0]).collect(Collectors.toList());
    }

    /**
     * An unknown value is refused rather than treated as the default, which would open a chain the operator did
     * not ask for.
     *
     * @throws IllegalStateException if traceChainGenesis has an unknown value
     */
    public boolean isPreRegistered() {
        if (isBlank(chainGenesis) || GENESIS_FIRST_OBSERVED.equalsIgnoreCase(chainGenesis)) {
            return false;
        }
        if (GENESIS_PRE_REGISTERED.equalsIgnoreCase(chainGenesis)) {
            return true;
        }
        throw new IllegalStateException("traceChainGenesis must be " + GENESIS_FIRST_OBSERVED + " or "
                + GENESIS_PRE_REGISTERED + ", not '" + chainGenesis + "'");
    }

    private static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }

    public String getIssuer() {
        return issuer;
    }

    public String getProducerId() {
        return producerId;
    }

    public String getLockDiscoveryUrl() {
        return lockDiscoveryUrl;
    }

    public String getKeyStorePath() {
        return keyStorePath;
    }

    public String getKeyAlias() {
        return keyAlias;
    }

    public String getEncryptedKeyStorePassword() {
        return encryptedKeyStorePassword;
    }

    public String getChainGenesis() {
        return chainGenesis;
    }

    public String getTokenEndpoint() {
        return tokenEndpoint;
    }

    public String getClientId() {
        return clientId;
    }

    public String getEncryptedClientPassword() {
        return encryptedClientPassword;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof TraceSettings)) {
            return false;
        }
        TraceSettings that = (TraceSettings) o;
        return Objects.equals(issuer, that.issuer) && Objects.equals(producerId, that.producerId)
                && Objects.equals(lockDiscoveryUrl, that.lockDiscoveryUrl) && Objects.equals(keyStorePath, that.keyStorePath)
                && Objects.equals(keyAlias, that.keyAlias)
                && Objects.equals(encryptedKeyStorePassword, that.encryptedKeyStorePassword)
                && Objects.equals(chainGenesis, that.chainGenesis) && Objects.equals(tokenEndpoint, that.tokenEndpoint)
                && Objects.equals(clientId, that.clientId)
                && Objects.equals(encryptedClientPassword, that.encryptedClientPassword);
    }

    @Override
    public int hashCode() {
        return Objects.hash(issuer, producerId, lockDiscoveryUrl, keyStorePath, keyAlias, encryptedKeyStorePassword,
                chainGenesis, tokenEndpoint, clientId, encryptedClientPassword);
    }

    @Override
    public String toString() {
        return "TraceSettings{issuer=" + issuer + ", producerId=" + producerId + ", lockDiscoveryUrl=" + lockDiscoveryUrl
                + ", keyAlias=" + keyAlias + ", chainGenesis=" + chainGenesis + ", clientId=" + clientId + "}";
    }
}
