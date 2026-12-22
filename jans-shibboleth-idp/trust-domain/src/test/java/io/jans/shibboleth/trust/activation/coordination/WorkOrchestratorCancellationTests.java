package io.jans.shibboleth.trust.activation.coordination;

import io.jans.shibboleth.trust.activation.error.StaleReport;
import io.jans.shibboleth.trust.activation.model.Finalization;
import io.jans.shibboleth.trust.activation.model.TrustRelationshipRef;
import io.jans.shibboleth.trust.activation.model.WorkItem;
import io.jans.shibboleth.trust.activation.model.WorkItemActivation;
import io.jans.shibboleth.trust.activation.model.WorkItemId;
import io.jans.shibboleth.trust.activation.model.WorkItemState;
import io.jans.shibboleth.trust.activation.model.WorkItemType;
import io.jans.shibboleth.trust.activation.repository.WorkItemRepository;
import io.jans.kernel.Result;
import io.jans.shibboleth.trust.activation.workers.Worker;
import io.jans.shibboleth.trust.activation.workers.WorkerId;
import io.jans.shibboleth.trust.shared.diagnostics.ActivationDiagnostics;
import io.jans.shibboleth.trust.shared.diagnostics.ActivationStatus;
import io.jans.shibboleth.trust.shared.Origin;

import io.jans.shibboleth.trust.activation.support.FakeLeaseRepository;
import io.jans.shibboleth.trust.activation.support.FakeWorkItemRepository;
import io.jans.shibboleth.trust.activation.support.FakeWorkerRepository;
import io.jans.shibboleth.trust.activation.support.FlakyLeaseRepository;
import io.jans.shibboleth.trust.activation.support.FlakyWorkItemRepository;
import io.jans.shibboleth.trust.activation.support.TestStorageError;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static io.jans.shibboleth.trust.activation.model.WorkItemType.PROCESS_AGGREGATE_METADATA;

@DisplayName("Group 11 — Orchestrator: Cancellation")
public class WorkOrchestratorCancellationTests {

    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private static final TimeSource CLOCK = () -> NOW;
    private static final Duration LEASE_TTL = Duration.ofSeconds(30);
    private static final Duration HEARTBEAT_TTL = Duration.ofSeconds(30);
    private static final ActivationEventSink NO_EVENTS = event -> { };

    private int finalizeCount = 0;
    private final WorkOrchestrator orchestrator =
        WorkOrchestrator.create(CLOCK, LEASE_TTL, HEARTBEAT_TTL, NO_EVENTS, (itemId, ref, diagnostics) -> finalizeCount++, new FakeWorkItemRepository(), new FakeLeaseRepository(), new FakeWorkerRepository()).getValue();

    private static TrustRelationshipRef aTrustRelationship() {

        return TrustRelationshipRef.of(UUID.randomUUID()).getValue();
    }

    private static Worker worker(String origin) {

        return Worker.register(WorkerId.of(Origin.of(origin)).getValue(), NOW).getValue();
    }

    private static ActivationDiagnostics diagnostics(String origin) {

        return ActivationDiagnostics.of(ActivationStatus.SUCCEEDED, Origin.of(origin), List.of(), Instant.EPOCH, Instant.EPOCH).getValue();
    }

    @Test
    @DisplayName("GIVEN a TR that left ACTIVATING via cancelActivation WHEN ActivationCancelled is handled THEN the current WorkItem is marked CANCELLED and cleared as current")
    public void shouldCancelCurrentWorkItem_whenActivationCancelled() {

        TrustRelationshipRef tr = aTrustRelationship();
        WorkItemActivation pending = orchestrator.onActivationRequested(tr, PROCESS_AGGREGATE_METADATA).getValue();
        orchestrator.claim(pending.id(), worker("w@host"));

        WorkItemActivation cancelled = orchestrator.onActivationCancelled(tr).getValue();

        assertThat(cancelled.state()).isEqualTo(WorkItemState.CANCELLED);
        assertThat(orchestrator.isCurrent(cancelled)).isFalse();
    }

    @Test
    @DisplayName("GIVEN a WorkItem cancelled after a Worker was busy WHEN that Worker's eventual report arrives THEN it is discarded by the identity fence")
    public void shouldDiscardLateReport_afterCancellation() {

        TrustRelationshipRef tr = aTrustRelationship();
        WorkItemActivation pending = orchestrator.onActivationRequested(tr, PROCESS_AGGREGATE_METADATA).getValue();
        WorkItemActivation assigned = orchestrator.claim(pending.id(), worker("w@host")).getValue();
        orchestrator.onActivationCancelled(tr);

        Result<WorkItemActivation> result = orchestrator.report(assigned.id(), assigned.generation().getValue(), diagnostics("w@host"));

        assertThat(result.isFailure()).isTrue();
        assertThat(result.getError()).isInstanceOf(StaleReport.class);
        assertThat(finalizeCount).isZero();
    }

    @Test
    @DisplayName("GIVEN a cancelled activation WHEN the TR is activated again THEN a new WorkItem with a new WorkItemId begins a fresh episode")
    public void shouldStartFreshEpisode_whenActivatedAgainAfterCancel() {

        TrustRelationshipRef tr = aTrustRelationship();
        WorkItemActivation first = orchestrator.onActivationRequested(tr, PROCESS_AGGREGATE_METADATA).getValue();
        orchestrator.onActivationCancelled(tr);

        WorkItemActivation second = orchestrator.onActivationRequested(tr, PROCESS_AGGREGATE_METADATA).getValue();

        assertThat(second.id()).isNotEqualTo(first.id());
        assertThat(orchestrator.isCurrent(second)).isTrue();
    }

    @Test
    @DisplayName("GIVEN atomically claiming the episode for cancellation fails once WHEN cancellation is retried THEN the retry resumes cleanup without re-running the cancel transition")
    public void shouldResumeCleanup_whenPointerClearFailsOnce() {

        FlakyWorkItemRepository items = new FlakyWorkItemRepository();
        WorkOrchestrator local = WorkOrchestrator.create(CLOCK, LEASE_TTL, HEARTBEAT_TTL, NO_EVENTS, (itemId, ref, diagnostics) -> finalizeCount++, items, new FakeLeaseRepository(), new FakeWorkerRepository()).getValue();
        TrustRelationshipRef tr = aTrustRelationship();
        WorkItemActivation pending = local.onActivationRequested(tr, PROCESS_AGGREGATE_METADATA).getValue();
        local.claim(pending.id(), worker("w@host"));

        items.failNextBeginCancellation();

        Result<WorkItemActivation> first = local.onActivationCancelled(tr);

        assertThat(first.isFailure()).isTrue();
        assertThat(first.getError()).isInstanceOf(TestStorageError.class);
        assertThat(local.isCurrent(pending)).isTrue();

        Result<WorkItemActivation> retry = local.onActivationCancelled(tr);

        assertThat(retry.isSuccess()).isTrue();
        assertThat(retry.getValue().state()).isEqualTo(WorkItemState.CANCELLED);
        assertThat(local.isCurrent(pending)).isFalse();
    }

    @Test
    @DisplayName("GIVEN a lease delete failure during cancellation WHEN cancellation is invoked THEN the failure is surfaced")
    public void shouldSurfaceLeaseDeleteFailure_whenCancelling() {

        FlakyLeaseRepository leases = new FlakyLeaseRepository();
        WorkOrchestrator local = WorkOrchestrator.create(CLOCK, LEASE_TTL, HEARTBEAT_TTL, NO_EVENTS, (itemId, ref, diagnostics) -> finalizeCount++, new FakeWorkItemRepository(), leases, new FakeWorkerRepository()).getValue();
        TrustRelationshipRef tr = aTrustRelationship();
        WorkItemActivation pending = local.onActivationRequested(tr, PROCESS_AGGREGATE_METADATA).getValue();
        local.claim(pending.id(), worker("w@host"));

        leases.failNextDelete();

        Result<WorkItemActivation> result = local.onActivationCancelled(tr);

        assertThat(result.isFailure()).isTrue();
        assertThat(result.getError()).isInstanceOf(TestStorageError.class);
    }

    @Test
    @DisplayName("GIVEN a lease lookup failure during cancellation WHEN cancellation is invoked THEN the failure is surfaced")
    public void shouldSurfaceLeaseLookupFailure_whenCancelling() {

        FlakyLeaseRepository leases = new FlakyLeaseRepository();
        WorkOrchestrator local = WorkOrchestrator.create(CLOCK, LEASE_TTL, HEARTBEAT_TTL, NO_EVENTS, (itemId, ref, diagnostics) -> finalizeCount++, new FakeWorkItemRepository(), leases, new FakeWorkerRepository()).getValue();
        TrustRelationshipRef tr = aTrustRelationship();
        WorkItemActivation pending = local.onActivationRequested(tr, PROCESS_AGGREGATE_METADATA).getValue();
        local.claim(pending.id(), worker("w@host"));

        leases.failNextFindByWorkItem();

        Result<WorkItemActivation> result = local.onActivationCancelled(tr);

        assertThat(result.isFailure()).isTrue();
        assertThat(result.getError()).isInstanceOf(TestStorageError.class);
    }

    @Test
    @DisplayName("GIVEN settling the CANCELLING marker fails WHEN cancellation is invoked THEN the failure is surfaced")
    public void shouldSurfaceSettlementFailure_whenCancelling() {

        FlakyWorkItemRepository items = new FlakyWorkItemRepository();
        WorkOrchestrator local = WorkOrchestrator.create(CLOCK, LEASE_TTL, HEARTBEAT_TTL, NO_EVENTS, (itemId, ref, diagnostics) -> finalizeCount++, items, new FakeLeaseRepository(), new FakeWorkerRepository()).getValue();
        TrustRelationshipRef tr = aTrustRelationship();
        WorkItemActivation pending = local.onActivationRequested(tr, PROCESS_AGGREGATE_METADATA).getValue();
        local.claim(pending.id(), worker("w@host"));

        items.failNextSettleCancellation();

        Result<WorkItemActivation> result = local.onActivationCancelled(tr);

        assertThat(result.isFailure()).isTrue();
        assertThat(result.getError()).isInstanceOf(TestStorageError.class);
    }

    @Test
    @DisplayName("GIVEN a cancellation is interrupted before its cleanup completes WHEN the recovery sweep runs THEN it finishes cancelling the item, deletes the leases and settles the marker")
    public void shouldResumeInterruptedCancellation_viaSweep() {

        FlakyWorkItemRepository items = new FlakyWorkItemRepository();
        WorkOrchestrator local = WorkOrchestrator.create(CLOCK, LEASE_TTL, HEARTBEAT_TTL, NO_EVENTS, (itemId, ref, diagnostics) -> finalizeCount++, items, new FakeLeaseRepository(), new FakeWorkerRepository()).getValue();
        TrustRelationshipRef tr = aTrustRelationship();
        WorkItemActivation pending = local.onActivationRequested(tr, PROCESS_AGGREGATE_METADATA).getValue();
        local.claim(pending.id(), worker("w@host"));

        items.failNextSave();

        Result<WorkItemActivation> first = local.onActivationCancelled(tr);

        assertThat(first.isFailure()).isTrue();
        assertThat(local.isCurrent(pending)).isTrue();

        local.sweepDanglingCancellations();

        assertThat(local.isCurrent(pending)).isFalse();
        assertThat(items.findById(pending.id()).getValue().state()).isEqualTo(WorkItemState.CANCELLED);
    }

    @Test
    @DisplayName("GIVEN the cancellation recovery sweep enumerated an authorization WHEN a successor became current before it resolved THEN it cancels only the authorized item, never the successor")
    public void shouldNotCancelSuccessor_whenRecoveringStaleCancellation() {

        CancellationRaceRepository items = new CancellationRaceRepository();
        WorkOrchestrator local = WorkOrchestrator.create(CLOCK, LEASE_TTL, HEARTBEAT_TTL, NO_EVENTS, (itemId, ref, diagnostics) -> finalizeCount++, items, new FakeLeaseRepository(), new FakeWorkerRepository()).getValue();

        TrustRelationshipRef tr = aTrustRelationship();
        WorkItem authorized = WorkItem.create(PROCESS_AGGREGATE_METADATA, tr, NOW).getValue();
        WorkItem successor = WorkItem.create(PROCESS_AGGREGATE_METADATA, tr, NOW).getValue();
        items.save(authorized);
        items.save(successor);
        items.race(authorized.id(), successor.id());

        local.sweepDanglingCancellations();

        assertThat(items.findById(authorized.id()).getValue().state()).isEqualTo(WorkItemState.CANCELLED);
        assertThat(items.findById(successor.id()).getValue().isTerminal()).isFalse();
    }

    static final class CancellationRaceRepository implements WorkItemRepository {

        private final FakeWorkItemRepository delegate = new FakeWorkItemRepository();
        private WorkItemId authorized;
        private WorkItemId successor;

        void race(WorkItemId authorized, WorkItemId successor) {
            this.authorized = authorized;
            this.successor = successor;
        }

        @Override
        public Result<List<WorkItemId>> findCancelling() {
            return Result.success(List.of(authorized));
        }

        @Override
        public Result<WorkItemId> currentEpisode(TrustRelationshipRef trustRelationshipId) {
            return Result.success(successor);
        }

        @Override
        public Result<WorkItem> findById(WorkItemId id) {
            return delegate.findById(id);
        }

        @Override
        public Result<WorkItem> save(WorkItem workItem) {
            return delegate.save(workItem);
        }

        @Override
        public Result<Void> delete(WorkItemId id) {
            return delegate.delete(id);
        }

        @Override
        public Result<List<WorkItem>> findClaimableCandidates(WorkItemType type) {
            return delegate.findClaimableCandidates(type);
        }

        @Override
        public Result<Void> assignCurrentEpisode(TrustRelationshipRef trustRelationshipId, WorkItemId workItemId) {
            return delegate.assignCurrentEpisode(trustRelationshipId, workItemId);
        }

        @Override
        public Result<Boolean> beginFinalization(TrustRelationshipRef trustRelationshipId, WorkItemId workItemId,
                                                 ActivationDiagnostics activationDiagnostics) {
            return delegate.beginFinalization(trustRelationshipId, workItemId, activationDiagnostics);
        }

        @Override
        public Result<Void> settleFinalization(TrustRelationshipRef trustRelationshipId, WorkItemId workItemId) {
            return delegate.settleFinalization(trustRelationshipId, workItemId);
        }

        @Override
        public Result<Boolean> beginCancellation(TrustRelationshipRef trustRelationshipId, WorkItemId workItemId) {
            return delegate.beginCancellation(trustRelationshipId, workItemId);
        }

        @Override
        public Result<Void> settleCancellation(TrustRelationshipRef trustRelationshipId, WorkItemId workItemId) {
            return delegate.settleCancellation(trustRelationshipId, workItemId);
        }

        @Override
        public Result<Boolean> finalizingInProgress(TrustRelationshipRef trustRelationshipId) {
            return delegate.finalizingInProgress(trustRelationshipId);
        }

        @Override
        public Result<Boolean> terminalDecisionAccepted(TrustRelationshipRef trustRelationshipId) {
            return delegate.terminalDecisionAccepted(trustRelationshipId);
        }

        @Override
        public Result<List<Finalization>> findFinalizing() {
            return delegate.findFinalizing();
        }

        @Override
        public Result<Boolean> clearCurrentEpisode(TrustRelationshipRef trustRelationshipId, WorkItemId expectedWorkItemId) {
            return delegate.clearCurrentEpisode(trustRelationshipId, expectedWorkItemId);
        }
    }
}
