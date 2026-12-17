/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.server.attestation;

import java.util.LinkedHashSet;
import java.util.Set;

import org.json.JSONArray;
import org.json.JSONObject;
import org.slf4j.Logger;

import io.jans.as.common.model.registration.Client;
import io.jans.as.common.util.CommonUtils;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * RFC 7638 thumbprints of a client's registered keys ({@code jwks} or {@code jwks_uri}).
 */
@ApplicationScoped
public class ClientKeyResolver {

    @Inject
    private Logger log;

    public Set<String> thumbprints(Client client) {
        Set<String> result = new LinkedHashSet<>();
        if (client == null) {
            return result;
        }
        JSONObject jwks = loadJwks(client);
        JSONArray keys = jwks != null ? jwks.optJSONArray("keys") : null;
        if (keys == null) {
            return result;
        }
        for (int i = 0; i < keys.length(); i++) {
            JSONObject key = keys.optJSONObject(i);
            if (key == null) {
                continue;
            }
            try {
                result.add(AttestationUtil.thumbprint(key.toMap()));
            } catch (IllegalArgumentException e) {
                log.trace("Skipping unusable client key: {}", e.getMessage());
            }
        }
        return result;
    }

    protected JSONObject loadJwks(Client client) {
        try {
            return CommonUtils.getJwks(client);
        } catch (RuntimeException e) {
            log.debug("Failed to load keys of client {}: {}", client.getClientId(), e.getMessage());
            return null;
        }
    }
}
