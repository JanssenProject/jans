package io.jans.shibboleth.trust.activation.coordination;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import io.jans.shibboleth.trust.activation.error.EpisodeFinalizing;
import io.jans.shibboleth.trust.activation.error.LeaseAlreadyHeld;
import io.jans.shibboleth.trust.activation.error.NotLeaseHolder;
import io.jans.kernel.RequiredValueMissing;
import io.jans.shibboleth.trust.activation.error.StaleReport;
import io.jans.shibboleth.trust.activation.error.WorkItemNotFound;
import io.jans.shibboleth.trust.activation.error.WorkItemTransitionNotAllowed;
import io.jans.shibboleth.trust.activation.error.WorkerNotAlive;
import io.jans.shibboleth.trust.activation.lease.Lease;
import io.jans.shibboleth.trust.activation.lease.LeaseGeneration;
import io.jans.shibboleth.trust.activation.model.ClaimOutcome;
import io.jans.shibboleth.trust.activation.model.Finalization;
import io.jans.shibboleth.trust.activation.model.TrustRelationshipRef;
import io.jans.shibboleth.trust.activation.model.WorkItem;
import io.jans.shibboleth.trust.activation.model.WorkItemActivation;
import io.jans.shibboleth.trust.activation.model.WorkItemId;
import io.jans.shibboleth.trust.activation.model.WorkItemState;
import io.jans.shibboleth.trust.activation.model.WorkItemType;
import io.jans.shibboleth.trust.activation.repository.LeaseRepository;
import io.jans.shibboleth.trust.activation.repository.WorkItemRepository;
import io.jans.shibboleth.trust.activation.repository.WorkerRepository;
import io.jans.kernel.Result;
import io.jans.shibboleth.trust.activation.workers.Worker;
import io.jans.shibboleth.trust.activation.workers.WorkerId;
import io.jans.shibboleth.trust.shared.diagnostics.ActivationDiagnostics;
import io.jans.shibboleth.trust.shared.diagnostics.ActivationStatus;

/**
 * Coordinates activation work across many workers. State is durable and shared through repositories; the
 * only in-memory state is the current-episode pointer per trust relationship. Assignment is a lease: to
 * claim (or take over) a work item, a worker atomically creates the next-generation lease, and the store's
 * identity uniqueness ensures at most one winner. A live lease is what makes an item {@code ASSIGNED};
 * lease expiry (implicit) makes it claimable again. Operations return a {@link WorkItemActivation} carrying
 * the work item together with its current lease.
 */
public final class WorkOrchestrator {

    private final TimeSource timeSource;
    private final Duration leaseTtl;
    private final Duration heartbeatTtl;
    private final ActivationEventSink events;
    private final FinalizeActivationPort finalizePort;

    private final WorkItemRepository workItems;
    private final LeaseRepository leases;
    private final WorkerRepository workers;

    private WorkOrchestrator(TimeSource timeSource, Duration leaseTtl, Duration heartbeatTtl,
                             ActivationEventSink events, FinalizeActivationPort finalizePort,
                             WorkItemRepository workItems, LeaseRepository leases, WorkerRepository workers) {

        this.timeSource = timeSource;
        this.leaseTtl = leaseTtl;
        this.heartbeatTtl = heartbeatTtl;
        this.events = events;
        this.finalizePort = finalizePort;
        this.workItems = workItems;
        this.leases = leases;
        this.workers = workers;
    }

    public static Result<WorkOrchestrator> create(TimeSource timeSource, Duration leaseTtl, Duration heartbeatTtl,
                                                            ActivationEventSink events, FinalizeActivationPort finalizePort,
                                                            WorkItemRepository workItems, LeaseRepository leases,
                                                            WorkerRepository workers) {

        if (timeSource == null) {

            return Result.failure(RequiredValueMissing.forField(WorkOrchestrator.class, "timeSource"));
        }

        if (leaseTtl == null) {

            return Result.failure(RequiredValueMissing.forField(WorkOrchestrator.class, "leaseTtl"));
        }

        if (heartbeatTtl == null) {

            return Result.failure(RequiredValueMissing.forField(WorkOrchestrator.class, "heartbeatTtl"));
        }

        if (events == null) {

            return Result.failure(RequiredValueMissing.forField(WorkOrchestrator.class, "events"));
        }

        if (finalizePort == null) {

            return Result.failure(RequiredValueMissing.forField(WorkOrchestrator.class, "finalizePort"));
        }

        if (workItems == null) {

            return Result.failure(RequiredValueMissing.forField(WorkOrchestrator.class, "workItems"));
        }

        if (leases == null) {

            return Result.failure(RequiredValueMissing.forField(WorkOrchestrator.class, "leases"));
        }

        if (workers == null) {

            return Result.failure(RequiredValueMissing.forField(WorkOrchestrator.class, "workers"));
        }

        return Result.success(new WorkOrchestrator(timeSource, leaseTtl, heartbeatTtl, events, finalizePort,
            workItems, leases, workers));
    }

    public Result<WorkItemActivation> onActivationRequested(TrustRelationshipRef trustRelationshipId,
                                                            WorkItemType type) {

        Result<WorkItem> created = WorkItem.create(type, trustRelationshipId, timeSource.now());

        if (created.isFailure()) {

            return Result.failure(created.getError());
        }

        Result<WorkItem> saved = workItems.save(created.getValue());

        if (saved.isFailure()) {

            return Result.failure(saved.getError());
        }

        Result<Void> assigned = workItems.assignCurrentEpisode(trustRelationshipId, saved.getValue().id());

        if (assigned.isFailure()) {

            if (assigned.getError() instanceof EpisodeFinalizing) {

                workItems.delete(saved.getValue().id());
            }

            return Result.failure(assigned.getError());
        }

        return WorkItemActivation.unassigned(saved.getValue());
    }

    public Result<WorkItemActivation> find(WorkItemId id) {

        Instant now = timeSource.now();

        Result<WorkItem> found = workItems.findById(id);

        if (found.isFailure()) {

            return Result.failure(found.getError());
        }

        Result<Lease> current = currentLiveLease(id, now);

        if (current.isFailure()) {

            return Result.failure(current.getError());
        }

        Lease lease = current.getValue();

        return lease != null
            ? WorkItemActivation.assigned(found.getValue(), lease)
            : WorkItemActivation.unassigned(found.getValue());
    }

    public Result<Worker> registerWorker(WorkerId id) {

        Result<Worker> registered = Worker.register(id, timeSource.now());

        if (registered.isFailure()) {

            return registered;
        }

        return workers.save(registered.getValue());
    }

    public Result<Worker> heartbeatWorker(WorkerId id) {

        Result<Worker> found = workers.findById(id);

        if (found.isFailure()) {

            return found;
        }

        Result<Worker> renewed = found.getValue().heartbeat(timeSource.now());

        if (renewed.isFailure()) {

            return renewed;
        }

        return workers.save(renewed.getValue());
    }

    public Result<Worker> findWorker(WorkerId id) {

        return workers.findById(id);
    }

    public Result<WorkItemActivation> claim(WorkItemId id, Worker worker) {

        Instant now = timeSource.now();

        Result<WorkItem> found = workItems.findById(id);

        if (found.isFailure()) {

            return Result.failure(found.getError());
        }

        if (!worker.isAlive(now, heartbeatTtl)) {

            return Result.failure(WorkerNotAlive.instance());
        }

        WorkItem item = found.getValue();

        if (item.isTerminal()) {

            return Result.failure(WorkItemTransitionNotAllowed.of("claim", item.state().name()));
        }

        Result<List<Lease>> existing = leases.findByWorkItem(id);

        if (existing.isFailure()) {

            return Result.failure(existing.getError());
        }

        Lease current = maxGeneration(existing.getValue());

        if (current != null && current.isLive(now)) {

            return Result.failure(WorkItemTransitionNotAllowed.of("claim", "ASSIGNED"));
        }

        LeaseGeneration nextGeneration = current == null ? LeaseGeneration.first() : current.generation().next();

        Result<WorkItem> currentItem = workItems.findById(id);

        if (currentItem.isFailure()) {

            return Result.failure(currentItem.getError());
        }

        if (currentItem.getValue().isTerminal()) {

            return Result.failure(WorkItemTransitionNotAllowed.of("claim", currentItem.getValue().state().name()));
        }

        Result<Boolean> accepted = workItems.terminalDecisionAccepted(currentItem.getValue().trustRelationshipId());

        if (accepted.isFailure()) {

            return Result.failure(accepted.getError());
        }

        if (accepted.getValue()) {

            return Result.failure(WorkItemTransitionNotAllowed.of("claim", currentItem.getValue().state().name()));
        }

        Result<Lease> granted = Lease.granted(id, nextGeneration, worker.id(), now, now.plus(leaseTtl));

        if (granted.isFailure()) {

            return Result.failure(granted.getError());
        }

        Result<Lease> created = leases.create(granted.getValue());

        if (created.isFailure()) {

            return Result.failure(created.getError());
        }

        Result<WorkItemActivation> assigned = WorkItemActivation.assigned(currentItem.getValue(),created.getValue());
        if (assigned.isSuccess()) {
           events.emit(WorkItemAssigned.of(id,worker.id()));   
        }

        return assigned;
    }

    /**
     * Atomically selects the oldest claimable work item of the given type and claims it for the worker.
     * Returns a {@link ClaimOutcome} that either carries the claimed activation or is empty when nothing is
     * claimable (not an error — a poll of an empty queue). Fails only when the worker is not alive or an
     * argument is missing. A candidate lost to another worker mid-poll is skipped and the next is tried.
     */
    public Result<ClaimOutcome> claimNext(WorkItemType type, Worker worker) {

        if (type == null) {

            return Result.failure(RequiredValueMissing.forField(WorkOrchestrator.class, "type"));
        }

        if (worker == null) {

            return Result.failure(RequiredValueMissing.forField(WorkOrchestrator.class, "worker"));
        }

        Instant now = timeSource.now();

        if (!worker.isAlive(now, heartbeatTtl)) {

            return Result.failure(WorkerNotAlive.instance());
        }

        Result<List<WorkItem>> candidates = workItems.findClaimableCandidates(type);

        if (candidates.isFailure()) {

            return Result.failure(candidates.getError());
        }

        for (WorkItem candidate : candidates.getValue()) {

            Result<Lease> current = currentLiveLease(candidate.id(), now);

            if (current.isFailure()) {

                return current.propagate();
            }

            if (current.getValue() != null) {

                continue;
            }

            Result<WorkItemActivation> claimed = claim(candidate.id(), worker);

            if (claimed.isSuccess()) {

                return Result.success(ClaimOutcome.of(claimed.getValue()));
            }

            if (claimed.getError() instanceof WorkItemTransitionNotAllowed
                || claimed.getError() instanceof LeaseAlreadyHeld) {

                continue;
            }

            return claimed.propagate();
        }

        return Result.success(ClaimOutcome.none());
    }

    public Result<WorkItemActivation> heartbeat(WorkItemId id, Worker worker) {

        Instant now = timeSource.now();

        Result<WorkItem> found = workItems.findById(id);

        if (found.isFailure()) {

            return Result.failure(found.getError());
        }

        Result<List<Lease>> existing = leases.findByWorkItem(id);

        if (existing.isFailure()) {

            return Result.failure(existing.getError());
        }

        Lease current = maxGeneration(existing.getValue());

        if (current == null || !current.isLive(now) || !current.isHeldBy(worker.id())) {

            return Result.failure(NotLeaseHolder.instance());
        }

        Result<Lease> renewed = current.renew(now.plus(leaseTtl));

        if (renewed.isFailure()) {

            return Result.failure(renewed.getError());
        }

        Result<Lease> saved = leases.renew(renewed.getValue());

        if (saved.isFailure()) {

            return Result.failure(saved.getError());
        }

        return WorkItemActivation.assigned(found.getValue(), saved.getValue());
    }

    public void sweepDanglingFinalizations() {

        Instant now = timeSource.now();

        Result<List<Finalization>> pending = workItems.findFinalizing();

        if (pending.isFailure()) {

            return;
        }

        for (Finalization finalization : pending.getValue()) {

            resumeFinalization(finalization, now);
        }
    }

    private void resumeFinalization(Finalization finalization, Instant now) {

        Result<WorkItem> found = workItems.findById(finalization.itemId());

        if (found.isFailure()) {

            if (found.getError() instanceof WorkItemNotFound) {

                workItems.settleFinalization(finalization.trustRelationshipId(), finalization.itemId());
            }

            return;
        }

        WorkItem item = found.getValue();

        if (item.isTerminal()) {

            workItems.settleFinalization(finalization.trustRelationshipId(), finalization.itemId());

            cleanupLeases(finalization.itemId());

            return;
        }

        finalizePort.finalizeActivation(finalization.itemId(), finalization.trustRelationshipId(), finalization.diagnostics());

        Result<WorkItem> completed = item.complete(now);

        if (completed.isFailure()) {

            workItems.settleFinalization(finalization.trustRelationshipId(), finalization.itemId());

            return;
        }

        Result<WorkItem> saved = workItems.save(completed.getValue());

        if (saved.isFailure()) {

            return;
        }

        workItems.settleFinalization(finalization.trustRelationshipId(), finalization.itemId());

        cleanupLeases(finalization.itemId());
    }

    private void cleanupLeases(WorkItemId id) {

        Result<List<Lease>> existing = leases.findByWorkItem(id);

        if (existing.isFailure()) {

            return;
        }

        for (Lease lease : existing.getValue()) {

            leases.delete(lease);
        }
    }

    public void sweepDanglingCancellations() {

        Instant now = timeSource.now();

        Result<List<WorkItemId>> pending = workItems.findCancelling();

        if (pending.isFailure()) {

            return;
        }

        for (WorkItemId id : pending.getValue()) {

            resumeCancellation(id, now);
        }
    }

    private void resumeCancellation(WorkItemId id, Instant now) {

        Result<WorkItem> found = workItems.findById(id);

        if (found.isFailure()) {

            return;
        }

        WorkItem item = found.getValue();

        TrustRelationshipRef trustRelationshipId = item.trustRelationshipId();

        if (item.state() != WorkItemState.CANCELLED) {

            Result<WorkItem> cancelled = item.cancel(now);

            if (cancelled.isFailure()) {

                return;
            }

            Result<WorkItem> saved = workItems.save(cancelled.getValue());

            if (saved.isFailure()) {

                return;
            }
        }

        cleanupLeases(id);

        workItems.settleCancellation(trustRelationshipId, id);
    }

    public void sweepExpiredLeases() {

        Instant now = timeSource.now();

        for (WorkItemType type : WorkItemType.values()) {

            Result<List<WorkItem>> candidates = workItems.findClaimableCandidates(type);

            if (candidates.isFailure()) {

                continue;
            }

            for (WorkItem item : candidates.getValue()) {

                Result<List<Lease>> leasesForItem = leases.findByWorkItem(item.id());

                if (leasesForItem.isFailure() || leasesForItem.getValue().isEmpty()) {

                    continue;
                }

                Lease latest = maxGeneration(leasesForItem.getValue());

                if (latest.isExpired(now)) {

                    for (Lease lease : leasesForItem.getValue()) {

                        if (!lease.generation().equals(latest.generation())) {

                            leases.delete(lease);
                        }
                    }

                    Result<List<Lease>> after = leases.findByWorkItem(item.id());

                    if (!after.isFailure()
                        && (after.getValue().isEmpty() || maxGeneration(after.getValue()).isExpired(now))) {

                        events.emit(WorkItemLeaseExpired.of(item.id()));
                    }
                }
            }
        }
    }

    public Result<WorkItemActivation> report(WorkItemId id, LeaseGeneration generation, ActivationDiagnostics diagnostics) {

        Instant now = timeSource.now();

        Result<WorkItem> found = workItems.findById(id);

        if (found.isFailure()) {

            return Result.failure(found.getError());
        }

        WorkItem item = found.getValue();

        if (!isCurrent(item)) {

            return Result.failure(StaleReport.instance());
        }

        if (item.isTerminal()) {

            return Result.failure(StaleReport.instance());
        }

        Result<WorkerId> reporter = WorkerId.of(diagnostics.getOrigin());

        if (reporter.isFailure()) {

            return Result.failure(reporter.getError());
        }

        Result<List<Lease>> existing = leases.findByWorkItem(id);

        if (existing.isFailure()) {

            return Result.failure(existing.getError());
        }

        Lease current = maxGeneration(existing.getValue());

        if (current == null || !current.isLive(now) || !current.isHeldBy(reporter.getValue())
            || !current.generation().equals(generation)) {

            return Result.failure(NotLeaseHolder.instance());
        }

        if (diagnostics.getStatus() == ActivationStatus.NO_DATA) {

            finalizePort.finalizeActivation(id, item.trustRelationshipId(), diagnostics);

            return WorkItemActivation.assigned(item, current);
        }

        Result<Boolean> begun = workItems.beginFinalization(item.trustRelationshipId(), id, diagnostics);

        if (begun.isFailure()) {

            return Result.failure(begun.getError());
        }

        if (!begun.getValue()) {

            return Result.failure(StaleReport.instance());
        }

        finalizePort.finalizeActivation(id, item.trustRelationshipId(), diagnostics);

        Result<WorkItem> completed = item.complete(now);

        if (completed.isFailure()) {

            return Result.failure(completed.getError());
        }

        Result<WorkItem> saved = workItems.save(completed.getValue());

        if (saved.isFailure()) {

            return Result.failure(saved.getError());
        }

        workItems.settleFinalization(item.trustRelationshipId(), id);

        cleanupLeases(id);

        return WorkItemActivation.unassigned(saved.getValue());
    }

    public Result<WorkItemActivation> onActivationCancelled(TrustRelationshipRef trustRelationshipId) {

        Instant now = timeSource.now();

        Result<WorkItemId> currentId = workItems.currentEpisode(trustRelationshipId);

        if (currentId.isFailure()) {

            return Result.failure(currentId.getError());
        }

        Result<Boolean> won = workItems.beginCancellation(trustRelationshipId, currentId.getValue());

        if (won.isFailure()) {

            return Result.failure(won.getError());
        }

        if (!won.getValue()) {

            return Result.failure(StaleReport.instance());
        }

        Result<WorkItem> found = workItems.findById(currentId.getValue());

        if (found.isFailure()) {

            return Result.failure(found.getError());
        }

        WorkItem item = found.getValue();

        WorkItem cancelled;

        if (item.state() == WorkItemState.CANCELLED) {

            cancelled = item;
        } else {

            Result<WorkItem> transitioned = item.cancel(now);

            if (transitioned.isFailure()) {

                return Result.failure(transitioned.getError());
            }

            Result<WorkItem> saved = workItems.save(transitioned.getValue());

            if (saved.isFailure()) {

                return Result.failure(saved.getError());
            }

            cancelled = saved.getValue();
        }

        Result<List<Lease>> existing = leases.findByWorkItem(currentId.getValue());

        if (existing.isFailure()) {

            return Result.failure(existing.getError());
        }

        for (Lease lease : existing.getValue()) {

            Result<Void> deleted = leases.delete(lease);

            if (deleted.isFailure()) {

                return Result.failure(deleted.getError());
            }
        }

        Result<Void> settled = workItems.settleCancellation(trustRelationshipId, currentId.getValue());

        if (settled.isFailure()) {

            return Result.failure(settled.getError());
        }

        return WorkItemActivation.unassigned(cancelled);
    }

    public boolean isCurrent(WorkItem item) {

        Result<WorkItemId> current = workItems.currentEpisode(item.trustRelationshipId());

        return current.isSuccess() && current.getValue().equals(item.id());
    }

    public boolean isCurrent(WorkItemActivation activation) {

        return isCurrent(activation.workItem());
    }

    private Result<Lease> currentLiveLease(WorkItemId id, Instant now) {

        Result<List<Lease>> existing = leases.findByWorkItem(id);

        if (existing.isFailure()) {

            return existing.propagate();
        }

        Lease current = maxGeneration(existing.getValue());

        return Result.success(current != null && current.isLive(now) ? current : null);
    }

    private static Lease maxGeneration(List<Lease> leasesForItem) {

        Lease max = null;

        for (Lease lease : leasesForItem) {

            if (max == null || lease.generation().isAfter(max.generation())) {

                max = lease;
            }
        }

        return max;
    }
}
