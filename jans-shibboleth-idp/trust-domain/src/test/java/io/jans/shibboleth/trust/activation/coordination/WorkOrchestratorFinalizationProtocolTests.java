package io.jans.shibboleth.trust.activation.coordination;

import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import io.jans.kernel.Result;
import io.jans.shibboleth.trust.activation.error.EpisodeFinalizing;
import io.jans.shibboleth.trust.activation.error.StaleReport;
import io.jans.shibboleth.trust.activation.error.WorkItemTransitionNotAllowed;
import io.jans.shibboleth.trust.activation.model.TrustRelationshipRef;
import io.jans.shibboleth.trust.activation.model.WorkItem;
import io.jans.shibboleth.trust.activation.model.WorkItemActivation;
import io.jans.shibboleth.trust.activation.model.WorkItemId;
import io.jans.shibboleth.trust.activation.model.WorkItemState;
import io.jans.shibboleth.trust.activation.support.FakeLeaseRepository;
import io.jans.shibboleth.trust.activation.support.FakeWorkItemRepository;
import io.jans.shibboleth.trust.activation.support.FakeWorkerRepository;
import io.jans.shibboleth.trust.activation.support.FlakyWorkItemRepository;
import io.jans.shibboleth.trust.activation.workers.Worker;
import io.jans.shibboleth.trust.activation.workers.WorkerId;
import io.jans.shibboleth.trust.shared.Origin;
import io.jans.shibboleth.trust.shared.diagnostics.ActivationDiagnostics;
import io.jans.shibboleth.trust.shared.diagnostics.ActivationStatus;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static io.jans.shibboleth.trust.activation.model.WorkItemType.PROCESS_AGGREGATE_METADATA;

@DisplayName("Group 12 — Orchestrator: durable finalization protocol")
public class WorkOrchestratorFinalizationProtocolTests {

    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private static final Duration LEASE_TTL = Duration.ofSeconds(30);
    private static final Duration HEARTBEAT_TTL = Duration.ofSeconds(30);
    private static final ActivationEventSink NO_EVENTS = event -> { };

    private final AtomicReference<Instant> clock = new AtomicReference<>(NOW);

    private static TrustRelationshipRef aTrustRelationship() {

        return TrustRelationshipRef.of(UUID.randomUUID()).getValue();
    }

    private static Worker worker(String origin, Instant registeredAt) {

        return Worker.register(WorkerId.of(Origin.of(origin)).getValue(), registeredAt).getValue();
    }

    private static ActivationDiagnostics diagnostics(ActivationStatus status, String origin) {

        return ActivationDiagnostics.of(status, Origin.of(origin), List.of(), Instant.EPOCH, Instant.EPOCH).getValue();
    }

    @Test
    @DisplayName("GIVEN a DONE save fails after the boundary WHEN the sweep resumes THEN the episode is finalized effectively once and completed")
    public void shouldResumeViaSweep_whenSavePendingAfterBoundary() {

        CountingFinalizePort finalizePort = new CountingFinalizePort();
        FlakyWorkItemRepository items = new FlakyWorkItemRepository();
        WorkOrchestrator local =
            WorkOrchestrator.create(clock::get, LEASE_TTL, HEARTBEAT_TTL, NO_EVENTS, finalizePort,
                items, new FakeLeaseRepository(), new FakeWorkerRepository()).getValue();

        TrustRelationshipRef tr = aTrustRelationship();
        WorkItemActivation pending = local.onActivationRequested(tr, PROCESS_AGGREGATE_METADATA).getValue();
        WorkItemActivation assigned = local.claim(pending.id(), worker("w@host", NOW)).getValue();

        items.failNextSave();

        Result<WorkItemActivation> report = local.report(assigned.id(), assigned.generation().getValue(), diagnostics(ActivationStatus.SUCCEEDED, "w@host"));

        assertThat(report.isFailure()).isTrue();
        assertThat(items.finalizingInProgress(tr).getValue()).isTrue();
        assertThat(finalizePort.calls()).isEqualTo(1);

        local.sweepDanglingFinalizations();

        WorkItem after = items.findById(assigned.id()).getValue();
        assertThat(after.state()).isEqualTo(WorkItemState.COMPLETED);
        assertThat(items.finalizingInProgress(tr).getValue()).isFalse();
        assertThat(finalizePort.distinct()).isEqualTo(1);
    }

    @Test
    @DisplayName("GIVEN a DONE save fails WHEN the same worker retries the report THEN it converges without any pointer re-install and settles")
    public void shouldConvergeOnWorkerRetry_withoutPointerReinstall() {

        CountingFinalizePort finalizePort = new CountingFinalizePort();
        FlakyWorkItemRepository items = new FlakyWorkItemRepository();
        WorkOrchestrator local =
            WorkOrchestrator.create(clock::get, LEASE_TTL, HEARTBEAT_TTL, NO_EVENTS, finalizePort,
                items, new FakeLeaseRepository(), new FakeWorkerRepository()).getValue();

        TrustRelationshipRef tr = aTrustRelationship();
        WorkItemActivation pending = local.onActivationRequested(tr, PROCESS_AGGREGATE_METADATA).getValue();
        WorkItemActivation assigned = local.claim(pending.id(), worker("w@host", NOW)).getValue();

        items.failNextSave();

        assertThat(local.report(assigned.id(), assigned.generation().getValue(), diagnostics(ActivationStatus.SUCCEEDED, "w@host")).isFailure()).isTrue();

        Result<WorkItemActivation> retry = local.report(assigned.id(), assigned.generation().getValue(), diagnostics(ActivationStatus.SUCCEEDED, "w@host"));

        assertThat(retry.isSuccess()).isTrue();
        assertThat(retry.getValue().state()).isEqualTo(WorkItemState.COMPLETED);
        assertThat(items.finalizingInProgress(tr).getValue()).isFalse();
        assertThat(items.currentEpisode(tr).isFailure()).isTrue();
        assertThat(finalizePort.distinct()).isEqualTo(1);
    }

    @Test
    @DisplayName("GIVEN a newer episode supersedes the report before the boundary WHEN the orchestrator processes it THEN it is a StaleReport and no finalization is begun")
    public void shouldStayStale_whenSupersededBeforeBoundary() {

        CountingFinalizePort finalizePort = new CountingFinalizePort();
        FakeWorkItemRepository items = new FakeWorkItemRepository();
        WorkOrchestrator local =
            WorkOrchestrator.create(clock::get, LEASE_TTL, HEARTBEAT_TTL, NO_EVENTS, finalizePort,
                items, new FakeLeaseRepository(), new FakeWorkerRepository()).getValue();

        TrustRelationshipRef tr = aTrustRelationship();
        WorkItemActivation first = local.onActivationRequested(tr, PROCESS_AGGREGATE_METADATA).getValue();
        WorkItemActivation assigned = local.claim(first.id(), worker("w@host", NOW)).getValue();
        WorkItemActivation second = local.onActivationRequested(tr, PROCESS_AGGREGATE_METADATA).getValue();

        Result<WorkItemActivation> result = local.report(assigned.id(), assigned.generation().getValue(), diagnostics(ActivationStatus.SUCCEEDED, "w@host"));

        assertThat(result.isFailure()).isTrue();
        assertThat(result.getError()).isInstanceOf(StaleReport.class);
        assertThat(items.currentEpisode(tr).getValue()).isEqualTo(second.id());
        assertThat(items.finalizingInProgress(tr).getValue()).isFalse();
        assertThat(finalizePort.calls()).isZero();
    }

    @Test
    @DisplayName("GIVEN a new episode is requested while the current one is being finalized WHEN the orchestrator processes it THEN it is refused, the stray item is cleaned up, and a later request succeeds")
    public void shouldRefuseNewEpisodeRequest_whileFinalizingInFlight() {

        CountingFinalizePort finalizePort = new CountingFinalizePort();
        FlakyWorkItemRepository items = new FlakyWorkItemRepository();
        WorkOrchestrator local =
            WorkOrchestrator.create(clock::get, LEASE_TTL, HEARTBEAT_TTL, NO_EVENTS, finalizePort,
                items, new FakeLeaseRepository(), new FakeWorkerRepository()).getValue();

        TrustRelationshipRef tr = aTrustRelationship();
        WorkItemActivation pending = local.onActivationRequested(tr, PROCESS_AGGREGATE_METADATA).getValue();
        WorkItemActivation assigned = local.claim(pending.id(), worker("w@host", NOW)).getValue();

        items.failNextSave();

        assertThat(local.report(assigned.id(), assigned.generation().getValue(), diagnostics(ActivationStatus.SUCCEEDED, "w@host")).isFailure()).isTrue();

        Result<WorkItemActivation> requested = local.onActivationRequested(tr, PROCESS_AGGREGATE_METADATA);

        assertThat(requested.isFailure()).isTrue();
        assertThat(requested.getError()).isInstanceOf(EpisodeFinalizing.class);
        assertThat(items.findClaimableCandidates(PROCESS_AGGREGATE_METADATA).getValue()).hasSize(1);

        WorkItemActivation retry = local.report(assigned.id(), assigned.generation().getValue(), diagnostics(ActivationStatus.SUCCEEDED, "w@host")).getValue();
        assertThat(retry.state()).isEqualTo(WorkItemState.COMPLETED);
        assertThat(items.finalizingInProgress(tr).getValue()).isFalse();

        WorkItemActivation next = local.onActivationRequested(tr, PROCESS_AGGREGATE_METADATA).getValue();
        assertThat(local.isCurrent(next)).isTrue();
    }

    @Test
    @DisplayName("GIVEN cancellation while the current episode is being finalized WHEN the orchestrator processes it THEN it is refused with EpisodeFinalizing")
    public void shouldRefuseCancellation_whileFinalizingInFlight() {

        CountingFinalizePort finalizePort = new CountingFinalizePort();
        FlakyWorkItemRepository items = new FlakyWorkItemRepository();
        WorkOrchestrator local =
            WorkOrchestrator.create(clock::get, LEASE_TTL, HEARTBEAT_TTL, NO_EVENTS, finalizePort,
                items, new FakeLeaseRepository(), new FakeWorkerRepository()).getValue();

        TrustRelationshipRef tr = aTrustRelationship();
        WorkItemActivation pending = local.onActivationRequested(tr, PROCESS_AGGREGATE_METADATA).getValue();
        WorkItemActivation assigned = local.claim(pending.id(), worker("w@host", NOW)).getValue();

        items.failNextSave();

        assertThat(local.report(assigned.id(), assigned.generation().getValue(), diagnostics(ActivationStatus.SUCCEEDED, "w@host")).isFailure()).isTrue();

        Result<WorkItemActivation> cancelled = local.onActivationCancelled(tr);

        assertThat(cancelled.isFailure()).isTrue();
        assertThat(cancelled.getError()).isInstanceOf(EpisodeFinalizing.class);
    }

    @Test
    @DisplayName("GIVEN a crash after finalization is authorized and called but before the DONE save WHEN the sweep resumes THEN the finalize intent is replayed idempotently and the episode completes")
    public void shouldReplayFinalizeIdempotently_whenCrashBetweenFinalizeAndSave() {

        CountingFinalizePort finalizePort = new CountingFinalizePort();
        FlakyWorkItemRepository items = new FlakyWorkItemRepository();
        WorkOrchestrator local =
            WorkOrchestrator.create(clock::get, LEASE_TTL, HEARTBEAT_TTL, NO_EVENTS, finalizePort,
                items, new FakeLeaseRepository(), new FakeWorkerRepository()).getValue();

        TrustRelationshipRef tr = aTrustRelationship();
        WorkItemActivation pending = local.onActivationRequested(tr, PROCESS_AGGREGATE_METADATA).getValue();
        WorkItemActivation assigned = local.claim(pending.id(), worker("w@host", NOW)).getValue();

        items.failNextSave();

        assertThat(local.report(assigned.id(), assigned.generation().getValue(), diagnostics(ActivationStatus.SUCCEEDED, "w@host")).isFailure()).isTrue();
        assertThat(finalizePort.calls()).isEqualTo(1);

        local.sweepDanglingFinalizations();

        assertThat(finalizePort.distinct()).isEqualTo(1);
        assertThat(items.findById(assigned.id()).getValue().state()).isEqualTo(WorkItemState.COMPLETED);
        assertThat(items.finalizingInProgress(tr).getValue()).isFalse();
    }

    @Test
    @DisplayName("GIVEN a crash after the DONE save but before the pointer is settled WHEN the sweep resumes THEN it settles without re-finalizing")
    public void shouldSettleWithoutRefinalizing_whenItemAlreadyTerminal() {

        CountingFinalizePort finalizePort = new CountingFinalizePort();
        FlakyWorkItemRepository items = new FlakyWorkItemRepository();
        WorkOrchestrator local =
            WorkOrchestrator.create(clock::get, LEASE_TTL, HEARTBEAT_TTL, NO_EVENTS, finalizePort,
                items, new FakeLeaseRepository(), new FakeWorkerRepository()).getValue();

        TrustRelationshipRef tr = aTrustRelationship();
        WorkItemActivation pending = local.onActivationRequested(tr, PROCESS_AGGREGATE_METADATA).getValue();
        WorkItemActivation assigned = local.claim(pending.id(), worker("w@host", NOW)).getValue();

        items.failNextSettleFinalization();

        Result<WorkItemActivation> report = local.report(assigned.id(), assigned.generation().getValue(), diagnostics(ActivationStatus.SUCCEEDED, "w@host"));

        assertThat(report.isSuccess()).isTrue();
        assertThat(items.finalizingInProgress(tr).getValue()).isTrue();
        assertThat(finalizePort.calls()).isEqualTo(1);

        local.sweepDanglingFinalizations();

        assertThat(items.finalizingInProgress(tr).getValue()).isFalse();
        assertThat(finalizePort.calls()).isEqualTo(1);
    }

    @Test
    @DisplayName("GIVEN a transient findById failure during the sweep WHEN it resumes THEN the durable finalization trace is retained for a later sweep")
    public void shouldRetainDurableTrace_whenLookupFailsTransiently() {

        CountingFinalizePort finalizePort = new CountingFinalizePort();
        FlakyWorkItemRepository items = new FlakyWorkItemRepository();
        WorkOrchestrator local =
            WorkOrchestrator.create(clock::get, LEASE_TTL, HEARTBEAT_TTL, NO_EVENTS, finalizePort,
                items, new FakeLeaseRepository(), new FakeWorkerRepository()).getValue();

        TrustRelationshipRef tr = aTrustRelationship();
        WorkItemActivation pending = local.onActivationRequested(tr, PROCESS_AGGREGATE_METADATA).getValue();
        WorkItemActivation assigned = local.claim(pending.id(), worker("w@host", NOW)).getValue();

        items.failNextSave();

        assertThat(local.report(assigned.id(), assigned.generation().getValue(), diagnostics(ActivationStatus.SUCCEEDED, "w@host")).isFailure()).isTrue();
        assertThat(items.finalizingInProgress(tr).getValue()).isTrue();

        items.failNextFindById();

        local.sweepDanglingFinalizations();

        assertThat(items.finalizingInProgress(tr).getValue()).isTrue();
        assertThat(items.findFinalizing().getValue()).hasSize(1);

        local.sweepDanglingFinalizations();

        assertThat(items.findById(assigned.id()).getValue().state()).isEqualTo(WorkItemState.COMPLETED);
        assertThat(items.finalizingInProgress(tr).getValue()).isFalse();
        assertThat(finalizePort.distinct()).isEqualTo(1);
    }

    @Test
    @DisplayName("GIVEN a work item with multiple lease generations WHEN it becomes terminal THEN every lease generation is cleaned up")
    public void shouldDeleteEveryLeaseGeneration_whenWorkItemBecomesTerminal() {

        FakeLeaseRepository leases = new FakeLeaseRepository();
        FakeWorkItemRepository items = new FakeWorkItemRepository();
        CountingFinalizePort finalizePort = new CountingFinalizePort();
        WorkOrchestrator local =
            WorkOrchestrator.create(clock::get, LEASE_TTL, HEARTBEAT_TTL, NO_EVENTS, finalizePort,
                items, leases, new FakeWorkerRepository()).getValue();

        TrustRelationshipRef tr = aTrustRelationship();
        WorkItemActivation pending = local.onActivationRequested(tr, PROCESS_AGGREGATE_METADATA).getValue();
        local.claim(pending.id(), worker("w1@host", NOW)).getValue();

        clock.set(NOW.plusSeconds(31));
        local.sweepExpiredLeases();

        WorkItemActivation genTwo = local.claim(pending.id(), worker("w2@host", NOW.plusSeconds(31))).getValue();

        Result<WorkItemActivation> completed = local.report(genTwo.id(), genTwo.generation().getValue(), diagnostics(ActivationStatus.SUCCEEDED, "w2@host"));

        assertThat(completed.isSuccess()).isTrue();
        assertThat(completed.getValue().state()).isEqualTo(WorkItemState.COMPLETED);
        assertThat(leases.findByWorkItem(pending.id()).getValue()).isEmpty();
    }

    @Test
    @DisplayName("GIVEN finalization wins the cancellation race WHEN cancellation is attempted THEN it returns EpisodeFinalizing without changing the item and the sweep still completes it")
    public void shouldNotCancelItem_whenFinalizationWinsTheRace() {

        CountingFinalizePort finalizePort = new CountingFinalizePort();
        FlakyWorkItemRepository items = new FlakyWorkItemRepository();
        WorkOrchestrator local =
            WorkOrchestrator.create(clock::get, LEASE_TTL, HEARTBEAT_TTL, NO_EVENTS, finalizePort,
                items, new FakeLeaseRepository(), new FakeWorkerRepository()).getValue();

        TrustRelationshipRef tr = aTrustRelationship();
        WorkItemActivation pending = local.onActivationRequested(tr, PROCESS_AGGREGATE_METADATA).getValue();
        WorkItemActivation assigned = local.claim(pending.id(), worker("w@host", NOW)).getValue();

        items.failNextSave();

        assertThat(local.report(assigned.id(), assigned.generation().getValue(), diagnostics(ActivationStatus.SUCCEEDED, "w@host")).isFailure()).isTrue();

        Result<WorkItemActivation> cancelled = local.onActivationCancelled(tr);

        assertThat(cancelled.isFailure()).isTrue();
        assertThat(cancelled.getError()).isInstanceOf(EpisodeFinalizing.class);
        assertThat(items.findById(assigned.id()).getValue().state()).isEqualTo(WorkItemState.PENDING);
        assertThat(items.finalizingInProgress(tr).getValue()).isTrue();

        local.sweepDanglingFinalizations();

        assertThat(items.findById(assigned.id()).getValue().state()).isEqualTo(WorkItemState.COMPLETED);
        assertThat(items.finalizingInProgress(tr).getValue()).isFalse();
    }

    @Test
    @DisplayName("GIVEN an episode whose finalization decision is accepted but whose item is still nonterminal and unleased WHEN it is claimed THEN the claim is rejected and no new lease is created")
    public void shouldRejectClaim_whenTerminalDecisionAlreadyAccepted() {

        CountingFinalizePort finalizePort = new CountingFinalizePort();
        FlakyWorkItemRepository items = new FlakyWorkItemRepository();
        FakeLeaseRepository leases = new FakeLeaseRepository();
        WorkOrchestrator local =
            WorkOrchestrator.create(clock::get, LEASE_TTL, HEARTBEAT_TTL, NO_EVENTS, finalizePort,
                items, leases, new FakeWorkerRepository()).getValue();

        TrustRelationshipRef tr = aTrustRelationship();
        WorkItemActivation pending = local.onActivationRequested(tr, PROCESS_AGGREGATE_METADATA).getValue();
        WorkItemActivation assigned = local.claim(pending.id(), worker("w@host", NOW)).getValue();

        items.failNextSave();

        assertThat(local.report(assigned.id(), assigned.generation().getValue(), diagnostics(ActivationStatus.SUCCEEDED, "w@host")).isFailure()).isTrue();

        clock.set(NOW.plusSeconds(31));

        Result<WorkItemActivation> claim = local.claim(pending.id(), worker("w2@host", NOW.plusSeconds(31)));

        assertThat(claim.isFailure()).isTrue();
        assertThat(claim.getError()).isInstanceOf(WorkItemTransitionNotAllowed.class);
        assertThat(leases.findByWorkItem(pending.id()).getValue()).hasSize(1);
    }

    static final class CountingFinalizePort implements FinalizeActivationPort {

        private final Set<WorkItemId> finalized = new HashSet<>();
        private int calls;

        @Override
        public void finalizeActivation(WorkItemId itemId, TrustRelationshipRef trustRelationshipId, ActivationDiagnostics activationDiagnostics) {

            calls++;
            finalized.add(itemId);
        }

        int calls() {

            return calls;
        }

        int distinct() {

            return finalized.size();
        }
    }
}