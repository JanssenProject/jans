package io.jans.shibboleth.trust.activation.coordination;

import io.jans.shibboleth.trust.activation.error.WorkItemNotFound;
import io.jans.shibboleth.trust.activation.error.WorkItemTransitionNotAllowed;
import io.jans.shibboleth.trust.activation.error.WorkerNotAlive;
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
import io.jans.shibboleth.trust.shared.Origin;
import io.jans.shibboleth.trust.shared.diagnostics.ActivationDiagnostics;

import io.jans.shibboleth.trust.activation.support.FakeLeaseRepository;
import io.jans.shibboleth.trust.activation.support.FakeWorkItemRepository;
import io.jans.shibboleth.trust.activation.support.FakeWorkerRepository;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static io.jans.shibboleth.trust.activation.model.WorkItemType.PROCESS_AGGREGATE_METADATA;

@DisplayName("Group 8 — Orchestrator: Claim & Assignment")
public class WorkOrchestratorClaimTests {

    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private static final TimeSource CLOCK = () -> NOW;
    private static final Duration LEASE_TTL = Duration.ofSeconds(30);
    private static final Duration HEARTBEAT_TTL = Duration.ofSeconds(30);
    private static final FinalizeActivationPort NO_FINALIZE = (itemId, ref, diagnostics) -> { };

    private final List<ActivationEvent> emitted = new ArrayList<>();
    private final WorkOrchestrator orchestrator = WorkOrchestrator.create(CLOCK, LEASE_TTL, HEARTBEAT_TTL, emitted::add, NO_FINALIZE, new FakeWorkItemRepository(), new FakeLeaseRepository(), new FakeWorkerRepository()).getValue();

    private static TrustRelationshipRef aTrustRelationship() {

        return TrustRelationshipRef.of(UUID.randomUUID()).getValue();
    }

    private static Worker aliveWorker(String origin) {

        return Worker.register(WorkerId.of(Origin.of(origin)).getValue(), NOW).getValue();
    }

    private static Worker expiredWorker(String origin) {

        return Worker.register(WorkerId.of(Origin.of(origin)).getValue(), NOW.minusSeconds(31)).getValue();
    }

    private WorkItemActivation pendingItem() {

        return orchestrator.onActivationRequested(aTrustRelationship(), PROCESS_AGGREGATE_METADATA).getValue();
    }

    @Test
    @DisplayName("GIVEN a PENDING WorkItem and an alive Worker WHEN the Worker claims it THEN the item becomes ASSIGNED holding a lease for that Worker")
    public void shouldAssignItemToAliveWorker_whenClaimed() {

        WorkItemActivation pending = pendingItem();
        Worker worker = aliveWorker("w@host");

        WorkItemActivation assigned = orchestrator.claim(pending.id(), worker).getValue();

        assertThat(assigned.state()).isEqualTo(WorkItemState.ASSIGNED);
        assertThat(assigned.isHeldBy(worker.id())).isTrue();
    }

    @Test
    @DisplayName("GIVEN a PENDING WorkItem and an expired Worker WHEN the Worker attempts to claim it THEN the claim is rejected and the item stays PENDING")
    public void shouldRejectClaim_whenWorkerNotAlive() {

        WorkItemActivation pending = pendingItem();
        Worker expired = expiredWorker("w@host");

        Result<WorkItemActivation> result = orchestrator.claim(pending.id(), expired);

        assertThat(result.isFailure()).isTrue();
        assertThat(result.getError()).isInstanceOf(WorkerNotAlive.class);
    }

    @Test
    @DisplayName("GIVEN a successful claim WHEN it completes THEN a WorkItemAssigned event is emitted")
    public void shouldEmitWorkItemAssigned_whenClaimSucceeds() {

        WorkItemActivation pending = pendingItem();
        Worker worker = aliveWorker("w@host");

        WorkItemActivation assigned = orchestrator.claim(pending.id(), worker).getValue();

        assertThat(emitted).hasSize(1);
        WorkItemAssigned event = (WorkItemAssigned) emitted.get(0);
        assertThat(event.workItemId()).isEqualTo(assigned.id());
        assertThat(event.workerId()).isEqualTo(worker.id());
    }

    @Test
    @DisplayName("GIVEN an unknown WorkItem id WHEN a claim is attempted THEN it fails")
    public void shouldFailClaim_whenWorkItemNotFound() {

        Result<WorkItemActivation> result = orchestrator.claim(WorkItemId.generate(), aliveWorker("w@host"));

        assertThat(result.isFailure()).isTrue();
        assertThat(result.getError()).isInstanceOf(WorkItemNotFound.class);
    }

    @Test
    @DisplayName("GIVEN two alive Workers attempting to claim the same PENDING WorkItem WHEN both perform the claim THEN exactly one succeeds and the other is rejected")
    public void shouldLetOnlyOneWorkerWin_whenTwoClaimSameItem() {

        WorkItemActivation pending = pendingItem();

        Result<WorkItemActivation> first = orchestrator.claim(pending.id(), aliveWorker("w1@host"));
        Result<WorkItemActivation> second = orchestrator.claim(pending.id(), aliveWorker("w2@host"));

        assertThat(first.isSuccess()).isTrue();
        assertThat(second.isFailure()).isTrue();
    }

    @Test
    @DisplayName("GIVEN an ASSIGNED WorkItem WHEN its lease is inspected THEN it is held by exactly one worker")
    public void shouldKeepAtMostOneActiveLease_whenAssigned() {

        WorkItemActivation pending = pendingItem();
        Worker holder = aliveWorker("holder@host");
        Worker other = aliveWorker("other@host");

        WorkItemActivation assigned = orchestrator.claim(pending.id(), holder).getValue();

        assertThat(assigned.isAssigned()).isTrue();
        assertThat(assigned.isHeldBy(holder.id())).isTrue();
        assertThat(assigned.isHeldBy(other.id())).isFalse();
    }

    @Test
    @DisplayName("GIVEN one alive Worker WHEN it claims several distinct PENDING WorkItems THEN it holds all of them concurrently")
    public void shouldAllowWorkerToHoldManyItems() {

        Worker worker = aliveWorker("w@host");
        WorkItemActivation first = pendingItem();
        WorkItemActivation second = pendingItem();

        WorkItemActivation assignedFirst = orchestrator.claim(first.id(), worker).getValue();
        WorkItemActivation assignedSecond = orchestrator.claim(second.id(), worker).getValue();

        assertThat(assignedFirst.isHeldBy(worker.id())).isTrue();
        assertThat(assignedSecond.isHeldBy(worker.id())).isTrue();
    }

    @Test
    @DisplayName("GIVEN an ASSIGNED WorkItem WHEN its lease is inspected THEN it names exactly one workerId")
    public void shouldNameSingleWorkerPerItem() {

        WorkItemActivation pending = pendingItem();
        Worker holder = aliveWorker("holder@host");
        Worker other = aliveWorker("other@host");

        WorkItemActivation assigned = orchestrator.claim(pending.id(), holder).getValue();

        assertThat(assigned.isHeldBy(holder.id())).isTrue();
        assertThat(assigned.isHeldBy(other.id())).isFalse();
    }

    @Test
    @DisplayName("GIVEN a work item is cancelled between the initial read and the lease grant WHEN it is claimed THEN the claim is rejected and no lease is created")
    public void shouldRejectClaim_whenItemBecomesTerminalBeforeGrant() {

        TerminatingFindByIdRepository items = new TerminatingFindByIdRepository();
        FakeLeaseRepository leases = new FakeLeaseRepository();
        WorkOrchestrator local = WorkOrchestrator.create(CLOCK, LEASE_TTL, HEARTBEAT_TTL, emitted::add, NO_FINALIZE,
            items, leases, new FakeWorkerRepository()).getValue();

        TrustRelationshipRef tr = aTrustRelationship();
        WorkItem pending = WorkItem.create(PROCESS_AGGREGATE_METADATA, tr, NOW).getValue();
        items.save(pending);
        items.armTerminal(pending.cancel(NOW).getValue());

        Result<WorkItemActivation> result = local.claim(pending.id(), aliveWorker("w@host"));

        assertThat(result.isFailure()).isTrue();
        assertThat(result.getError()).isInstanceOf(WorkItemTransitionNotAllowed.class);
        assertThat(leases.findByWorkItem(pending.id()).getValue()).isEmpty();
    }

    static final class TerminatingFindByIdRepository implements WorkItemRepository {

        private final FakeWorkItemRepository delegate = new FakeWorkItemRepository();
        private WorkItem terminal;
        private int finds;

        void armTerminal(WorkItem terminal) {
            this.terminal = terminal;
        }

        @Override
        public Result<WorkItem> findById(WorkItemId id) {

            finds++;

            if (finds >= 2 && terminal != null) {

                return Result.success(terminal);
            }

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
        public Result<List<Finalization>> findFinalizing() {
            return delegate.findFinalizing();
        }

        @Override
        public Result<List<WorkItemId>> findCancelling() {
            return delegate.findCancelling();
        }

        @Override
        public Result<Boolean> terminalDecisionAccepted(TrustRelationshipRef trustRelationshipId) {
            return delegate.terminalDecisionAccepted(trustRelationshipId);
        }

        @Override
        public Result<WorkItemId> currentEpisode(TrustRelationshipRef trustRelationshipId) {
            return delegate.currentEpisode(trustRelationshipId);
        }

        @Override
        public Result<Boolean> clearCurrentEpisode(TrustRelationshipRef trustRelationshipId, WorkItemId expectedWorkItemId) {
            return delegate.clearCurrentEpisode(trustRelationshipId, expectedWorkItemId);
        }
    }
}
