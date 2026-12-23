/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.server.attestation;

import java.nio.charset.StandardCharsets;
import java.util.List;

import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;

import io.jans.as.model.config.BaseDnConfiguration;
import io.jans.as.model.config.StaticConfiguration;
import io.jans.as.persistence.model.attestation.AttestationAssessment;
import io.jans.as.persistence.model.attestation.AttestationChallenge;
import io.jans.as.persistence.model.attestation.KeyAttestationState;
import io.jans.as.persistence.model.attestation.KeyGeneration;
import io.jans.orm.PersistenceEntryManager;
import io.jans.orm.TransactionCallback;
import io.jans.orm.exception.EntryPersistenceException;
import io.jans.orm.exception.operation.DuplicateEntryException;
import io.jans.orm.search.filter.Filter;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Persistence access of the attestation entities: DNs, lookups, inserts and transactions. The attestation endpoint
 * needs SQL transactions and row locks; {@link #isTransactional()} reports whether the active backend provides them.
 */
@ApplicationScoped
public class AttestationStore {

    public static final String DEFAULT_CHALLENGES_DN = "ou=challenges,ou=attestation,o=jans";
    public static final String DEFAULT_ASSESSMENTS_DN = "ou=assessments,ou=attestation,o=jans";
    public static final String DEFAULT_KEY_STATES_DN = "ou=keyStates,ou=attestation,o=jans";
    public static final String DEFAULT_KEY_GENERATIONS_DN = "ou=keyGenerations,ou=attestation,o=jans";

    @Inject
    private Logger log;

    @Inject
    private StaticConfiguration staticConfiguration;

    @Inject
    private PersistenceEntryManager entryManager;

    public PersistenceEntryManager getEntryManager() {
        return entryManager;
    }

    public boolean isTransactional() {
        try {
            final String challenges = challengesBaseDn();
            return entryManager.isTransactionSupported(challenges, assessmentsBaseDn())
                    && entryManager.isTransactionSupported(challenges, keyStatesBaseDn())
                    && entryManager.isTransactionSupported(challenges, keyGenerationsBaseDn());
        } catch (RuntimeException e) {
            log.error("Failed to check transaction support of the persistence backend", e);
            return false;
        }
    }

    public <T> T inTransaction(TransactionCallback<T> callback) {
        return entryManager.executeInTransaction(challengesBaseDn(), callback);
    }

    public String challengeDn(String challengeId) {
        return String.format("jansId=%s,%s", requireId(challengeId), challengesBaseDn());
    }

    public String assessmentDn(String attestationId) {
        return String.format("jansId=%s,%s", requireId(attestationId), assessmentsBaseDn());
    }

    public String keyStateDn(String clientId, String jkt) {
        return String.format("jansId=%s,%s", keyStateId(clientId, jkt), keyStatesBaseDn());
    }

    public String keyGenerationDn(String jkt) {
        return String.format("jansId=%s,%s", keyGenerationId(jkt), keyGenerationsBaseDn());
    }

    public static String keyStateId(String clientId, String jkt) {
        byte[] client = requireId(clientId).getBytes(StandardCharsets.UTF_8);
        byte[] key = requireId(jkt).getBytes(StandardCharsets.UTF_8);
        byte[] input = new byte[client.length + 1 + key.length];
        System.arraycopy(client, 0, input, 0, client.length);
        System.arraycopy(key, 0, input, client.length + 1, key.length);
        return AttestationUtil.base64Url(AttestationUtil.sha256(input));
    }

    public static String keyGenerationId(String jkt) {
        return AttestationUtil.base64Url(AttestationUtil.sha256(requireId(jkt).getBytes(StandardCharsets.UTF_8)));
    }

    public AttestationChallenge findChallenge(String challengeId) {
        return find(AttestationChallenge.class, challengeDn(challengeId));
    }

    public AttestationAssessment findAssessment(String attestationId) {
        return find(AttestationAssessment.class, assessmentDn(attestationId));
    }

    public KeyAttestationState findKeyState(String clientId, String jkt) {
        return find(KeyAttestationState.class, keyStateDn(clientId, jkt));
    }

    public KeyGeneration findKeyGeneration(String jkt) {
        return find(KeyGeneration.class, keyGenerationDn(jkt));
    }

    /**
     * @return the entry, or {@code null} when no entry has this DN
     * @throws EntryPersistenceException the lookup failed; a failure is never reported as a missing entry
     */
    public <T> T find(Class<T> entryClass, String dn) {
        if (!entryManager.contains(dn, entryClass)) {
            return null;
        }
        try {
            return entryManager.find(entryClass, dn);
        } catch (EntryPersistenceException e) {
            if (entryManager.contains(dn, entryClass)) {
                throw e;
            }
            log.trace("Entry removed concurrently: {}", dn);
            return null;
        }
    }

    public <T> T findForUpdate(Class<T> entryClass, String dn) {
        return entryManager.findForUpdate(entryClass, dn);
    }

    public void persist(Object entry) {
        entryManager.persist(entry);
    }

    /**
     * Inserts {@code entry} unless an entry with the same DN exists.
     *
     * @return {@code false} when the DN already exists
     */
    public boolean insertIfAbsent(Object entry, String dn, Class<?> entryClass) {
        try {
            entryManager.persist(entry);
            return true;
        } catch (EntryPersistenceException e) {
            if (isDuplicate(e) || entryManager.contains(dn, entryClass)) {
                return false;
            }
            throw e;
        }
    }

    public void updateWithVersion(Object entry) {
        entryManager.updateWithVersion(entry);
    }

    public <T> List<T> findByJkt(String baseDn, Class<T> entryClass, String jkt) {
        return entryManager.findEntries(baseDn, entryClass, Filter.createEqualityFilter("jansJkt", jkt));
    }

    public List<AttestationChallenge> findChallengesInState(String state, int limit) {
        return entryManager.findEntries(challengesBaseDn(), AttestationChallenge.class,
                Filter.createEqualityFilter("jansState", state), limit);
    }

    public String challengesBaseDn() {
        return baseDn(BaseDnConfiguration::getAttestationChallenges, DEFAULT_CHALLENGES_DN);
    }

    public String assessmentsBaseDn() {
        return baseDn(BaseDnConfiguration::getAttestations, DEFAULT_ASSESSMENTS_DN);
    }

    public String keyStatesBaseDn() {
        return baseDn(BaseDnConfiguration::getKeyAttestationStates, DEFAULT_KEY_STATES_DN);
    }

    public String keyGenerationsBaseDn() {
        return baseDn(BaseDnConfiguration::getKeyGenerations, DEFAULT_KEY_GENERATIONS_DN);
    }

    private String baseDn(java.util.function.Function<BaseDnConfiguration, String> getter, String defaultValue) {
        BaseDnConfiguration baseDn = staticConfiguration != null ? staticConfiguration.getBaseDn() : null;
        String value = baseDn != null ? getter.apply(baseDn) : null;
        return StringUtils.isNotBlank(value) ? value : defaultValue;
    }

    private static boolean isDuplicate(Throwable throwable) {
        for (Throwable current = throwable; current != null; current = current.getCause()) {
            if (current instanceof DuplicateEntryException) {
                return true;
            }
        }
        return false;
    }

    private static String requireId(String id) {
        if (StringUtils.isBlank(id)) {
            throw new IllegalArgumentException("Identifier is blank");
        }
        return id;
    }
}
