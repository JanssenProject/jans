/*
 * Janssen Project software is available under the MIT License (2008). See http://opensource.org/licenses/MIT for full text.
 *
 * Copyright (c) 2020, Janssen Project
 */

package io.jans.fido2.service.app;

import io.jans.fido2.model.conf.AppConfiguration;
import io.jans.fido2.service.audit.trace.TraceEmitter;
import io.jans.fido2.service.audit.trace.TraceRecordBuilder;
import io.jans.fido2.model.conf.Fido2Configuration;
import io.jans.fido2.service.persist.AuthenticationPersistenceService;
import io.jans.fido2.service.shared.MetricService;
import io.jans.orm.model.fido2.Fido2AuthenticationData;
import io.jans.orm.model.fido2.Fido2AuthenticationEntry;
import io.jans.orm.model.fido2.Fido2AuthenticationStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.slf4j.Logger;

import java.util.Date;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AbandonedCeremonyTimerTest {

    private static final String PEOPLE_DN = "ou=people,o=jans";
    private static final String ASSERTION_DN = "ou=fido2_auth,ou=fido2,o=jans";

    @InjectMocks
    private AbandonedCeremonyTimer timer;

    @Mock
    private Logger log;
    @Mock
    private AppConfiguration appConfiguration;
    @Mock
    private AuthenticationPersistenceService authenticationPersistenceService;
    @Mock
    private MetricService metricService;
    @Mock
    private TraceEmitter traceEmitter;

    private Fido2Configuration fido2Configuration;

    @BeforeEach
    void setUp() {
        fido2Configuration = new Fido2Configuration();
        fido2Configuration.setUnfinishedRequestExpiration(180);
        fido2Configuration.setAbandonedRequestExpiration(86400);
        when(appConfiguration.getFido2Configuration()).thenReturn(fido2Configuration);
        when(authenticationPersistenceService.getCeremonyBaseDns()).thenReturn(List.of(PEOPLE_DN, ASSERTION_DN));
    }

    /**
     * A ceremony that lapsed without ever being completed must be relabelled rather than left at
     * pending for the cleaner to delete unlabelled, and retained on its own short window.
     */
    @Test
    void processImpl_ifCeremonyLapsed_marksAbandonedAndRetainsOnAbandonedWindow() {
        Fido2AuthenticationData authData = pendingCeremony("alice");
        Fido2AuthenticationEntry entry = ceremonyEntry(authData);
        when(authenticationPersistenceService.findLapsedPendingCeremonies(eq(PEOPLE_DN), any(), anyInt()))
                .thenReturn(List.of(entry));

        timer.processImpl();

        assertEquals(Fido2AuthenticationStatus.abandoned, authData.getStatus());
        assertEquals(86400, entry.getTtl());
        verify(authenticationPersistenceService).update(entry);
    }

    /**
     * Named ceremonies can sit under either base DN — beneath the person entry when the user resolved,
     * and under the assertion base DN when it did not. A sweep visiting only one subtree would miss the
     * second kind.
     */
    @Test
    void processImpl_sweepsBothCeremonySubtrees() {
        Fido2AuthenticationData underPerson = pendingCeremony("alice");
        Fido2AuthenticationData underAssertionDn = pendingCeremony("bob");
        when(authenticationPersistenceService.findLapsedPendingCeremonies(eq(PEOPLE_DN), any(), anyInt()))
                .thenReturn(List.of(ceremonyEntry(underPerson)));
        when(authenticationPersistenceService.findLapsedPendingCeremonies(eq(ASSERTION_DN), any(), anyInt()))
                .thenReturn(List.of(ceremonyEntry(underAssertionDn)));

        timer.processImpl();

        assertEquals(Fido2AuthenticationStatus.abandoned, underPerson.getStatus());
        assertEquals(Fido2AuthenticationStatus.abandoned, underAssertionDn.getStatus());
        verify(authenticationPersistenceService, times(2)).update(any());
    }

    /**
     * The usernameless ceremony the login page offers on every page load is left untouched as soon as
     * the user identifies themselves. Sweeping it produced an abandonment for every successful sign-in,
     * attributed to no user at all. It must be left alone.
     */
    @Test
    void processImpl_ifCeremonyIsUsernameless_isNotMarkedAbandoned() {
        Fido2AuthenticationData usernameless = pendingCeremony(null);
        when(authenticationPersistenceService.findLapsedPendingCeremonies(eq(ASSERTION_DN), any(), anyInt()))
                .thenReturn(List.of(ceremonyEntry(usernameless)));

        timer.processImpl();

        // Left exactly as it was before abandonment recording existed: pending, for the cleaner to remove.
        assertEquals(Fido2AuthenticationStatus.pending, usernameless.getStatus());
        verify(authenticationPersistenceService, never()).update(any());
        verify(metricService, never()).recordPasskeyAuthenticationAbandoned(any(), anyLong());
    }

    /**
     * An empty username is the same case as a missing one, and must be treated the same way.
     */
    @Test
    void processImpl_ifUsernameIsBlank_isNotMarkedAbandoned() {
        Fido2AuthenticationData blank = pendingCeremony("   ");
        when(authenticationPersistenceService.findLapsedPendingCeremonies(eq(ASSERTION_DN), any(), anyInt()))
                .thenReturn(List.of(ceremonyEntry(blank)));

        timer.processImpl();

        assertEquals(Fido2AuthenticationStatus.pending, blank.getStatus());
        verify(authenticationPersistenceService, never()).update(any());
    }

    /**
     * Skipping the usernameless ones must not stop the named ceremonies in the same batch being swept —
     * a real abandonment sitting behind a speculative one still has to be recorded.
     */
    @Test
    void processImpl_ifBatchMixesSpeculativeAndNamed_sweepsOnlyTheNamed() {
        Fido2AuthenticationData usernameless = pendingCeremony(null);
        Fido2AuthenticationData named = pendingCeremony("alice");
        Fido2AuthenticationEntry namedEntry = ceremonyEntry(named);
        when(authenticationPersistenceService.findLapsedPendingCeremonies(eq(PEOPLE_DN), any(), anyInt()))
                .thenReturn(List.of(ceremonyEntry(usernameless), namedEntry));

        timer.processImpl();

        assertEquals(Fido2AuthenticationStatus.pending, usernameless.getStatus());
        assertEquals(Fido2AuthenticationStatus.abandoned, named.getStatus());
        verify(authenticationPersistenceService).update(namedEntry);
    }

    /**
     * The abandonment metric is attributed to the ceremony user and timed from when the ceremony was
     * issued, not from when the sweep happened to run.
     */
    @Test
    void processImpl_recordsAbandonmentAgainstCeremonyStartTime() {
        Fido2AuthenticationData authData = pendingCeremony("alice");
        Fido2AuthenticationEntry entry = ceremonyEntry(authData);
        Date issuedAt = entry.getCreationDate();
        when(authenticationPersistenceService.findLapsedPendingCeremonies(eq(PEOPLE_DN), any(), anyInt()))
                .thenReturn(List.of(entry));

        timer.processImpl();

        verify(metricService).recordPasskeyAuthenticationAbandoned("alice", issuedAt.getTime());
    }

    /**
     * The transition only fires from pending, which is what makes the sweep idempotent — across
     * repeated passes, across nodes, and across two base DNs that resolve to the same table on RDBMS.
     */
    @Test
    void processImpl_ifCeremonyAlreadyClaimed_doesNotRewriteOrDoubleCount() {
        Fido2AuthenticationData authData = pendingCeremony("alice");
        authData.setStatus(Fido2AuthenticationStatus.abandoned);
        when(authenticationPersistenceService.findLapsedPendingCeremonies(eq(PEOPLE_DN), any(), anyInt()))
                .thenReturn(List.of(ceremonyEntry(authData)));

        timer.processImpl();

        verify(authenticationPersistenceService, never()).update(any());
        verify(metricService, never()).recordPasskeyAuthenticationAbandoned(any(), anyLong());
    }

    /**
     * A ceremony that was completed after the sweep read it must keep its outcome.
     */
    @Test
    void processImpl_ifCeremonyCompletedAfterRead_doesNotOverwriteOutcome() {
        Fido2AuthenticationData authData = pendingCeremony("alice");
        authData.setStatus(Fido2AuthenticationStatus.authenticated);
        when(authenticationPersistenceService.findLapsedPendingCeremonies(eq(PEOPLE_DN), any(), anyInt()))
                .thenReturn(List.of(ceremonyEntry(authData)));

        timer.processImpl();

        assertEquals(Fido2AuthenticationStatus.authenticated, authData.getStatus());
        verify(authenticationPersistenceService, never()).update(any());
    }

    /**
     * One unwritable row must not abort the rest of the batch.
     */
    @Test
    void processImpl_ifOneRowCannotBeWritten_stillSweepsTheRest() {
        Fido2AuthenticationData broken = pendingCeremony("alice");
        Fido2AuthenticationData healthy = pendingCeremony("bob");
        Fido2AuthenticationEntry brokenEntry = ceremonyEntry(broken);
        Fido2AuthenticationEntry healthyEntry = ceremonyEntry(healthy);
        when(authenticationPersistenceService.findLapsedPendingCeremonies(eq(PEOPLE_DN), any(), anyInt()))
                .thenReturn(List.of(brokenEntry, healthyEntry));
        doThrow(new IllegalStateException("persistence down")).when(authenticationPersistenceService)
                .update(brokenEntry);

        timer.processImpl();

        verify(authenticationPersistenceService).update(healthyEntry);
    }

    /**
     * One unreadable subtree must not stop the other from being swept.
     */
    @Test
    void processImpl_ifOneSubtreeCannotBeRead_stillSweepsTheOther() {
        Fido2AuthenticationData reachable = pendingCeremony("alice");
        when(authenticationPersistenceService.findLapsedPendingCeremonies(eq(PEOPLE_DN), any(), anyInt()))
                .thenThrow(new IllegalStateException("subtree unavailable"));
        when(authenticationPersistenceService.findLapsedPendingCeremonies(eq(ASSERTION_DN), any(), anyInt()))
                .thenReturn(List.of(ceremonyEntry(reachable)));

        timer.processImpl();

        assertEquals(Fido2AuthenticationStatus.abandoned, reachable.getStatus());
    }

    /**
     * The master switch restores the previous delete-unlabelled behaviour, and is re-read each pass
     * so it takes effect on a running server without a restart.
     */
    @Test
    void processImpl_ifRecordingDisabled_sweepsNothing() {
        fido2Configuration.setRecordAbandonedAssertions(false);

        timer.processImpl();

        verify(authenticationPersistenceService, never()).findLapsedPendingCeremonies(any(), any(), anyInt());
        verify(authenticationPersistenceService, never()).update(any());
    }

    /**
     * The sweep window is derived from the configured ceremony expiration, not a hard-coded default —
     * the reproduction deployment runs 180s while the code default is 120s.
     */
    @Test
    void processImpl_usesConfiguredCeremonyWindowForLapseCutoff() {
        fido2Configuration.setUnfinishedRequestExpiration(180);
        long before = System.currentTimeMillis();

        timer.processImpl();

        long after = System.currentTimeMillis();
        ArgumentCaptor<Date> cutoff = ArgumentCaptor.forClass(Date.class);
        verify(authenticationPersistenceService).findLapsedPendingCeremonies(eq(PEOPLE_DN), cutoff.capture(), anyInt());

        // The cutoff sits exactly one configured ceremony window behind whenever the sweep ran, so
        // anything issued at or before it has outlived its window.
        long cutoffMillis = cutoff.getValue().getTime();
        assertTrue(cutoffMillis >= before - 180_000L && cutoffMillis <= after - 180_000L,
                "cutoff should be one 180s window behind the sweep, was " + (after - cutoffMillis) + "ms behind");
    }

    /** A named ceremony marked abandoned emits exactly one ABANDONED TRACE record, for its session. */
    @Test
    void processImpl_ifNamedCeremonyMarkedAbandoned_emitsOneAbandonedTraceRecordForItsSession() {
        fido2Configuration.setFido2TraceEnabled(true);
        Fido2AuthenticationData authData = pendingCeremony("alice");
        Fido2AuthenticationEntry entry = ceremonyEntry(authData);
        entry.setSessionStateId("sess-named");
        when(authenticationPersistenceService.findLapsedPendingCeremonies(eq(PEOPLE_DN), any(), anyInt()))
                .thenReturn(List.of(entry));

        timer.processImpl();

        verify(traceEmitter, times(1)).emit(TraceRecordBuilder.CeremonyType.ASSERTION,
                TraceRecordBuilder.Outcome.ABANDONED, "sess-named");
    }

    /** A usernameless ceremony is not abandoned by the sweep, so no TRACE record is emitted for it. */
    @Test
    void processImpl_ifUsernamelessCeremony_emitsNoTraceRecord() {
        fido2Configuration.setFido2TraceEnabled(true);
        Fido2AuthenticationData authData = pendingCeremony(null);
        Fido2AuthenticationEntry entry = ceremonyEntry(authData);
        entry.setSessionStateId("sess-anon");
        when(authenticationPersistenceService.findLapsedPendingCeremonies(eq(PEOPLE_DN), any(), anyInt()))
                .thenReturn(List.of(entry));

        timer.processImpl();

        verifyNoInteractions(traceEmitter);
    }

    /** A named ceremony without a session cannot carry session_id, so no TRACE record is emitted for it. */
    @Test
    void processImpl_ifCeremonyHasNoSession_emitsNoTraceRecord() {
        fido2Configuration.setFido2TraceEnabled(true);
        Fido2AuthenticationData authData = pendingCeremony("alice");
        Fido2AuthenticationEntry entry = ceremonyEntry(authData);
        when(authenticationPersistenceService.findLapsedPendingCeremonies(eq(PEOPLE_DN), any(), anyInt()))
                .thenReturn(List.of(entry));

        timer.processImpl();

        verifyNoInteractions(traceEmitter);
    }

    /** A ceremony that was already resolved is not marked abandoned by this pass, so it emits nothing. */
    @Test
    void processImpl_ifCeremonyAlreadyResolved_emitsNoTraceRecord() {
        fido2Configuration.setFido2TraceEnabled(true);
        Fido2AuthenticationData authData = pendingCeremony("alice");
        authData.setStatus(Fido2AuthenticationStatus.authenticated);
        Fido2AuthenticationEntry entry = ceremonyEntry(authData);
        entry.setSessionStateId("sess-done");
        when(authenticationPersistenceService.findLapsedPendingCeremonies(eq(PEOPLE_DN), any(), anyInt()))
                .thenReturn(List.of(entry));

        timer.processImpl();

        verifyNoInteractions(traceEmitter);
    }

    /** With fido2TraceEnabled false the sweep still abandons the ceremony and emits nothing. */
    @Test
    void processImpl_ifTraceDisabled_emitsNoTraceRecordButStillAbandons() {
        fido2Configuration.setFido2TraceEnabled(false);
        Fido2AuthenticationData authData = pendingCeremony("alice");
        Fido2AuthenticationEntry entry = ceremonyEntry(authData);
        entry.setSessionStateId("sess-off");
        when(authenticationPersistenceService.findLapsedPendingCeremonies(eq(PEOPLE_DN), any(), anyInt()))
                .thenReturn(List.of(entry));

        timer.processImpl();

        assertEquals(Fido2AuthenticationStatus.abandoned, authData.getStatus());
        verifyNoInteractions(traceEmitter);
    }

    /** A failing TRACE emission must not abort the sweep: the ceremony is still abandoned and the next one is still processed. */
    @Test
    void processImpl_ifTraceEmissionThrows_sweepContinuesAndCeremonyStaysAbandoned() {
        fido2Configuration.setFido2TraceEnabled(true);
        Fido2AuthenticationData first = pendingCeremony("alice");
        Fido2AuthenticationEntry firstEntry = ceremonyEntry(first);
        firstEntry.setSessionStateId("sess-1");
        Fido2AuthenticationData second = pendingCeremony("bob");
        Fido2AuthenticationEntry secondEntry = ceremonyEntry(second);
        secondEntry.setSessionStateId("sess-2");
        when(authenticationPersistenceService.findLapsedPendingCeremonies(eq(PEOPLE_DN), any(), anyInt()))
                .thenReturn(List.of(firstEntry, secondEntry));
        doThrow(new RuntimeException("trace queue unavailable")).when(traceEmitter).emit(any(), any(), any());

        timer.processImpl();

        assertEquals(Fido2AuthenticationStatus.abandoned, first.getStatus());
        assertEquals(Fido2AuthenticationStatus.abandoned, second.getStatus());
        verify(traceEmitter, times(2)).emit(any(), any(), any());
    }


    private Fido2AuthenticationData pendingCeremony(String username) {
        Fido2AuthenticationData authData = new Fido2AuthenticationData();
        authData.setUsername(username);
        authData.setStatus(Fido2AuthenticationStatus.pending);
        return authData;
    }

    /**
     * Entries are identified by DN — two entries sharing one would compare equal and make any
     * per-entry verification ambiguous.
     */
    private Fido2AuthenticationEntry ceremonyEntry(Fido2AuthenticationData authData) {
        return ceremonyEntry(authData, "ceremony-" + nextCeremonyId++);
    }

    private Fido2AuthenticationEntry ceremonyEntry(Fido2AuthenticationData authData, String id) {
        Fido2AuthenticationEntry entry = new Fido2AuthenticationEntry();
        entry.setDn("jansId=" + id + "," + PEOPLE_DN);
        entry.setId(id);
        entry.setCreationDate(new Date(System.currentTimeMillis() - 200_000L));
        entry.setAuthenticationData(authData);
        entry.setAuthenticationStatus(authData.getStatus());
        return entry;
    }

    private int nextCeremonyId = 1;
}
