package io.jans.shibboleth.trust.activation.coordination;

import io.jans.shibboleth.trust.activation.error.NotLeaseHolder;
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
import io.jans.shibboleth.trust.activation.support.FlakyWorkItemRepository;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static io.jans.shibboleth.trust.activation.model.WorkItemType.PROCESS_AGGREGATE_METADATA;

@DisplayName("Group 10 — Orchestrator: Report & Fencing")
public class WorkOrchestratorReportTests {

    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private static final Duration LEASE_TTL = Duration.ofSeconds(30);
    private static final Duration HEARTBEAT_TTL = Duration.ofSeconds(30);
    private static final ActivationEventSink NO_EVENTS = event -> { };

    private final AtomicReference<Instant> clock = new AtomicReference<>(NOW);
    private final RecordingFinalizePort finalizePort = new RecordingFinalizePort();
    private final WorkOrchestrator orchestrator =
        WorkOrchestrator.create(clock::get, LEASE_TTL, HEARTBEAT_TTL, NO_EVENTS, finalizePort, new FakeWorkItemRepository(), new FakeLeaseRepository(), new FakeWorkerRepository()).getValue();

    private static TrustRelationshipRef aTrustRelationship() {

        return TrustRelationshipRef.of(UUID.randomUUID()).getValue();
    }

    private static Worker worker(String origin, Instant registeredAt) {

        return Worker.register(WorkerId.of(Origin.of(origin)).getValue(), registeredAt).getValue();
    }

    private static ActivationDiagnostics diagnostics(ActivationStatus status, String origin) {

        return ActivationDiagnostics.of(status, Origin.of(origin), List.of(), Instant.EPOCH, Instant.EPOCH).getValue();
    }

    private WorkItemActivation assignedItem(Worker holder) {

        WorkItemActivation pending = orchestrator.onActivationRequested(aTrustRelationship(), PROCESS_AGGREGATE_METADATA).getValue();
        return orchestrator.claim(pending.id(), holder).getValue();
    }

    @Test
    @DisplayName("GIVEN a report for the TR's current WorkItem from its lease holder WHEN the orchestrator processes it THEN it invokes finalizeActivation and marks the WorkItem COMPLETED")
    public void shouldFinalizeAndComplete_whenReportForCurrentItemByHolder() {

        WorkItemActivation assigned = assignedItem(worker("w@host", NOW));

        WorkItemActivation completed = orchestrator.report(assigned.id(), assigned.generation().getValue(), diagnostics(ActivationStatus.SUCCEEDED, "w@host")).getValue();

        assertThat(completed.state()).isEqualTo(WorkItemState.COMPLETED);
        assertThat(finalizePort.count()).isEqualTo(1);
    }

    @Test
    @DisplayName("GIVEN an authoritative report carrying an opaque trustRelationshipId WHEN the orchestrator finalizes THEN it hands that opaque value to the boundary rather than a trust Id")
    public void shouldResolveOpaqueReferenceToTrustId_atBoundary() {

        WorkItemActivation assigned = assignedItem(worker("w@host", NOW));

        orchestrator.report(assigned.id(), assigned.generation().getValue(), diagnostics(ActivationStatus.SUCCEEDED, "w@host"));

        assertThat(finalizePort.refs).containsExactly(assigned.trustRelationshipId());
    }

    @Test
    @DisplayName("GIVEN a report naming a WorkItem that is no longer the TR's current one WHEN the orchestrator processes it THEN the report is dropped and finalizeActivation is not called")
    public void shouldDropReport_whenForPriorEpisodeItem() {

        TrustRelationshipRef tr = aTrustRelationship();
        WorkItemActivation first = orchestrator.onActivationRequested(tr, PROCESS_AGGREGATE_METADATA).getValue();
        WorkItemActivation assigned = orchestrator.claim(first.id(), worker("w1@host", NOW)).getValue();
        orchestrator.onActivationRequested(tr, PROCESS_AGGREGATE_METADATA);

        Result<WorkItemActivation> result = orchestrator.report(assigned.id(), assigned.generation().getValue(), diagnostics(ActivationStatus.SUCCEEDED, "w1@host"));

        assertThat(result.isFailure()).isTrue();
        assertThat(result.getError()).isInstanceOf(StaleReport.class);
        assertThat(finalizePort.count()).isZero();
    }

    @Test
    @DisplayName("GIVEN a TR that cycled into a second episode WHEN a slow report from the first episode arrives THEN it is discarded and does not finalize the second episode")
    public void shouldNotFinalizeSecondEpisode_whenSlowFirstEpisodeReportArrives() {

        TrustRelationshipRef tr = aTrustRelationship();
        WorkItemActivation episodeOne = orchestrator.onActivationRequested(tr, PROCESS_AGGREGATE_METADATA).getValue();
        WorkItemActivation firstClaim = orchestrator.claim(episodeOne.id(), worker("w1@host", NOW)).getValue();
        WorkItemActivation episodeTwo = orchestrator.onActivationRequested(tr, PROCESS_AGGREGATE_METADATA).getValue();
        orchestrator.claim(episodeTwo.id(), worker("w2@host", NOW));

        Result<WorkItemActivation> result = orchestrator.report(firstClaim.id(), firstClaim.generation().getValue(), diagnostics(ActivationStatus.SUCCEEDED, "w1@host"));

        assertThat(result.isFailure()).isTrue();
        assertThat(finalizePort.count()).isZero();
    }

    @Test
    @DisplayName("GIVEN a report from a Worker whose lease expired and was reassigned WHEN the orchestrator processes it THEN it is dropped by the lease-ownership check")
    public void shouldDropReport_whenReporterNoLongerHoldsLease() {

        TrustRelationshipRef tr = aTrustRelationship();
        WorkItemActivation pending = orchestrator.onActivationRequested(tr, PROCESS_AGGREGATE_METADATA).getValue();
        WorkItemActivation firstClaim = orchestrator.claim(pending.id(), worker("w1@host", NOW)).getValue();

        clock.set(NOW.plusSeconds(31));
        orchestrator.sweepExpiredLeases();
        orchestrator.claim(pending.id(), worker("w2@host", NOW.plusSeconds(31)));

        Result<WorkItemActivation> result = orchestrator.report(firstClaim.id(), firstClaim.generation().getValue(), diagnostics(ActivationStatus.SUCCEEDED, "w1@host"));

        assertThat(result.isFailure()).isTrue();
        assertThat(result.getError()).isInstanceOf(NotLeaseHolder.class);
        assertThat(finalizePort.count()).isZero();
    }

    @Test
    @DisplayName("GIVEN a report from a superseded attempt of the same origin WHEN the same origin reclaimed after lease expiry THEN it is dropped by the generation fence")
    public void shouldDropReport_whenSameOriginSupersededByReclaim() {

        WorkItemActivation first = assignedItem(worker("w@host", NOW));

        clock.set(NOW.plusSeconds(31));
        orchestrator.sweepExpiredLeases();
        orchestrator.claim(first.id(), worker("w@host", NOW.plusSeconds(31)));

        Result<WorkItemActivation> result = orchestrator.report(first.id(), first.generation().getValue(), diagnostics(ActivationStatus.SUCCEEDED, "w@host"));

        assertThat(result.isFailure()).isTrue();
        assertThat(result.getError()).isInstanceOf(NotLeaseHolder.class);
        assertThat(finalizePort.count()).isZero();
    }

    @Test
    @DisplayName("GIVEN the current WorkItem was already finalized WHEN a late intra-episode report arrives THEN no second finalize takes effect")
    public void shouldNotDoubleFinalize_whenLateIntraEpisodeReportSlipsThrough() {

        WorkItemActivation assigned = assignedItem(worker("w@host", NOW));
        orchestrator.report(assigned.id(), assigned.generation().getValue(), diagnostics(ActivationStatus.SUCCEEDED, "w@host")).getValue();

        orchestrator.report(assigned.id(), assigned.generation().getValue(), diagnostics(ActivationStatus.SUCCEEDED, "w@host"));

        assertThat(finalizePort.count()).isEqualTo(1);
    }

    @Test
    @DisplayName("GIVEN a report naming an already COMPLETED WorkItem WHEN the orchestrator processes it THEN it is dropped")
    public void shouldDropReport_whenWorkItemAlreadyCompleted() {

        WorkItemActivation assigned = assignedItem(worker("w@host", NOW));
        orchestrator.report(assigned.id(), assigned.generation().getValue(), diagnostics(ActivationStatus.SUCCEEDED, "w@host")).getValue();

        Result<WorkItemActivation> result = orchestrator.report(assigned.id(), assigned.generation().getValue(), diagnostics(ActivationStatus.SUCCEEDED, "w@host"));

        assertThat(result.isFailure()).isTrue();
        assertThat(result.getError()).isInstanceOf(StaleReport.class);
    }

    @Test
    @DisplayName("GIVEN duplicate reports for the same current WorkItem WHEN the orchestrator processes them THEN finalizeActivation takes effect exactly once")
    public void shouldFinalizeEffectivelyOnce_whenDuplicateReportsArrive() {

        WorkItemActivation assigned = assignedItem(worker("w@host", NOW));

        orchestrator.report(assigned.id(), assigned.generation().getValue(), diagnostics(ActivationStatus.SUCCEEDED, "w@host"));
        orchestrator.report(assigned.id(), assigned.generation().getValue(), diagnostics(ActivationStatus.SUCCEEDED, "w@host"));

        assertThat(finalizePort.count()).isEqualTo(1);
    }

    @Test
    @DisplayName("GIVEN a report carrying NO_DATA WHEN the orchestrator processes it THEN finalizeActivation is invoked but the WorkItem is not marked COMPLETED")
    public void shouldNotComplete_whenReportIsNoData() {

        WorkItemActivation assigned = assignedItem(worker("w@host", NOW));

        WorkItemActivation after = orchestrator.report(assigned.id(), assigned.generation().getValue(), diagnostics(ActivationStatus.NO_DATA, "w@host")).getValue();

        assertThat(after.state()).isNotEqualTo(WorkItemState.COMPLETED);
        assertThat(finalizePort.count()).isEqualTo(1);
    }

    @Test
    @DisplayName("GIVEN a NO_DATA report was processed WHEN the WorkItem is inspected THEN it is still workable rather than terminal")
    public void shouldKeepItemWorkable_whenNoData() {

        WorkItemActivation assigned = assignedItem(worker("w@host", NOW));

        orchestrator.report(assigned.id(), assigned.generation().getValue(), diagnostics(ActivationStatus.NO_DATA, "w@host"));

        WorkItemActivation after = orchestrator.find(assigned.id()).getValue();
        assertThat(after.state()).isEqualTo(WorkItemState.ASSIGNED);
    }

    @Test
    @DisplayName("GIVEN a report that passes the early episode check WHEN a newer episode is installed before finalization THEN the report is rejected as StaleReport and the finalizer is not invoked")
    public void shouldNotFinalize_whenEpisodeSupersededBetweenCheckAndCall() {

        InstallingReplacementOnBeginRepository items = new InstallingReplacementOnBeginRepository();
        WorkOrchestrator local =
            WorkOrchestrator.create(clock::get, LEASE_TTL, HEARTBEAT_TTL, NO_EVENTS, finalizePort,
                items, new FakeLeaseRepository(), new FakeWorkerRepository()).getValue();

        TrustRelationshipRef tr = aTrustRelationship();
        WorkItemActivation pending = local.onActivationRequested(tr, PROCESS_AGGREGATE_METADATA).getValue();
        WorkItemActivation assigned = local.claim(pending.id(), worker("w@host", NOW)).getValue();

        WorkItem replacement = WorkItem.create(PROCESS_AGGREGATE_METADATA, tr, NOW).getValue();
        items.installOnBegin(replacement);
        items.save(replacement);

        Result<WorkItemActivation> result = local.report(assigned.id(), assigned.generation().getValue(), diagnostics(ActivationStatus.SUCCEEDED, "w@host"));

        assertThat(result.isFailure()).isTrue();
        assertThat(result.getError()).isInstanceOf(StaleReport.class);
        assertThat(finalizePort.count()).isZero();
    }

    @Test
    @DisplayName("GIVEN finalization succeeded but the completion save failed WHEN the same report is retried THEN the retry completes the item without re-applying finalization")
    public void shouldNotRefinalize_whenCompletionSaveFailsAndRetried() {

        DeduplicatingFinalizePort finalizePort = new DeduplicatingFinalizePort();
        FlakyWorkItemRepository items = new FlakyWorkItemRepository();
        WorkOrchestrator local =
            WorkOrchestrator.create(clock::get, LEASE_TTL, HEARTBEAT_TTL, NO_EVENTS, finalizePort,
                items, new FakeLeaseRepository(), new FakeWorkerRepository()).getValue();

        TrustRelationshipRef tr = aTrustRelationship();
        WorkItemActivation pending = local.onActivationRequested(tr, PROCESS_AGGREGATE_METADATA).getValue();
        WorkItemActivation assigned = local.claim(pending.id(), worker("w@host", NOW)).getValue();

        items.failNextSave();

        Result<WorkItemActivation> first = local.report(assigned.id(), assigned.generation().getValue(), diagnostics(ActivationStatus.SUCCEEDED, "w@host"));

        assertThat(first.isFailure()).isTrue();
        assertThat(finalizePort.effectiveCount()).isEqualTo(1);

        Result<WorkItemActivation> retry = local.report(assigned.id(), assigned.generation().getValue(), diagnostics(ActivationStatus.SUCCEEDED, "w@host"));

        assertThat(retry.isSuccess()).isTrue();
        assertThat(retry.getValue().state()).isEqualTo(WorkItemState.COMPLETED);
        assertThat(finalizePort.effectiveCount()).isEqualTo(1);
    }

    static final class DeduplicatingFinalizePort implements FinalizeActivationPort {

        private final Set<WorkItemId> applied = new HashSet<>();

        @Override
        public void finalizeActivation(WorkItemId itemId, TrustRelationshipRef trustRelationshipId, ActivationDiagnostics activationDiagnostics) {

            applied.add(itemId);
        }

        int effectiveCount() {

            return applied.size();
        }
    }

    static final class InstallingReplacementOnBeginRepository implements WorkItemRepository {

        private final FakeWorkItemRepository delegate = new FakeWorkItemRepository();
        private WorkItem replacement;

        void installOnBegin(WorkItem replacement) {
            this.replacement = replacement;
        }

        @Override
        public Result<WorkItem> save(WorkItem workItem) {
            return delegate.save(workItem);
        }

        @Override
        public Result<WorkItem> findById(WorkItemId id) {
            return delegate.findById(id);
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

            delegate.assignCurrentEpisode(trustRelationshipId, replacement.id());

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

    static final class RecordingFinalizePort implements FinalizeActivationPort {

        final List<TrustRelationshipRef> refs = new ArrayList<>();
        final List<ActivationDiagnostics> diagnostics = new ArrayList<>();

        @Override
        public void finalizeActivation(WorkItemId itemId, TrustRelationshipRef trustRelationshipId, ActivationDiagnostics activationDiagnostics) {

            refs.add(trustRelationshipId);
            diagnostics.add(activationDiagnostics);
        }

        int count() {

            return refs.size();
        }
    }
}
