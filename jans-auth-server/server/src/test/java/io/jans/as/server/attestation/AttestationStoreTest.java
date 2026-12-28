/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.server.attestation;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertSame;
import static org.testng.Assert.assertTrue;
import static org.testng.Assert.expectThrows;

import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.testng.MockitoTestNGListener;
import org.slf4j.Logger;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Listeners;
import org.testng.annotations.Test;

import io.jans.as.model.config.StaticConfiguration;
import io.jans.as.persistence.model.attestation.AttestationChallenge;
import io.jans.orm.PersistenceEntryManager;
import io.jans.orm.exception.EntryPersistenceException;

@Listeners(MockitoTestNGListener.class)
public class AttestationStoreTest {

    private static final String DN = "jansId=chl-1," + AttestationStore.DEFAULT_CHALLENGES_DN;

    @InjectMocks
    private AttestationStore store;

    @Mock
    private Logger log;

    @Mock
    private StaticConfiguration staticConfiguration;

    @Mock
    private PersistenceEntryManager entryManager;

    @BeforeMethod
    public void setUp() {
        lenient().when(entryManager.isTransactionSupported(anyString(), anyString())).thenReturn(true);
    }

    @Test
    public void isTransactional_allRecordsShareTheChallengeTransaction_returnsTrue() {
        assertTrue(store.isTransactional());
    }

    @Test
    public void isTransactional_assessmentsOnAnotherBackend_returnsFalse() {
        when(entryManager.isTransactionSupported(AttestationStore.DEFAULT_CHALLENGES_DN, AttestationStore.DEFAULT_ASSESSMENTS_DN)).thenReturn(false);

        assertFalse(store.isTransactional());
    }

    @Test
    public void isTransactional_keyStatesOnAnotherBackend_returnsFalse() {
        when(entryManager.isTransactionSupported(AttestationStore.DEFAULT_CHALLENGES_DN, AttestationStore.DEFAULT_KEY_STATES_DN)).thenReturn(false);

        assertFalse(store.isTransactional());
    }

    @Test
    public void isTransactional_keyGenerationsOnAnotherBackend_returnsFalse() {
        when(entryManager.isTransactionSupported(AttestationStore.DEFAULT_CHALLENGES_DN, AttestationStore.DEFAULT_KEY_GENERATIONS_DN)).thenReturn(false);

        assertFalse(store.isTransactional());
    }

    @Test
    public void find_missingEntry_returnsNull() {
        when(entryManager.contains(DN, AttestationChallenge.class)).thenReturn(false);

        assertNull(store.find(AttestationChallenge.class, DN));
    }

    @Test
    public void find_lookupFailsWhileEntryExists_propagatesFailure() {
        EntryPersistenceException failure = new EntryPersistenceException("connection reset");
        when(entryManager.contains(DN, AttestationChallenge.class)).thenReturn(true);
        when(entryManager.find(AttestationChallenge.class, DN)).thenThrow(failure);

        EntryPersistenceException thrown = expectThrows(EntryPersistenceException.class, () -> store.find(AttestationChallenge.class, DN));

        assertSame(thrown, failure);
    }

    @Test
    public void find_entryRemovedBetweenCheckAndRead_returnsNull() {
        when(entryManager.contains(DN, AttestationChallenge.class)).thenReturn(true, false);
        when(entryManager.find(AttestationChallenge.class, DN)).thenThrow(new EntryPersistenceException("not found"));

        assertNull(store.find(AttestationChallenge.class, DN));
    }

    @Test
    public void find_existenceCheckFails_propagatesFailure() {
        when(entryManager.contains(DN, AttestationChallenge.class)).thenThrow(new EntryPersistenceException("connection reset"));

        expectThrows(EntryPersistenceException.class, () -> store.find(AttestationChallenge.class, DN));
    }
}
