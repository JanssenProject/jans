package io.jans.shibboleth.trust.activation.support;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.jans.shibboleth.trust.activation.error.EpisodeFinalizing;
import io.jans.shibboleth.trust.activation.error.WorkItemNotFound;
import io.jans.shibboleth.trust.activation.model.Finalization;
import io.jans.shibboleth.trust.activation.model.TrustRelationshipRef;
import io.jans.shibboleth.trust.activation.model.WorkItem;
import io.jans.shibboleth.trust.activation.model.WorkItemId;
import io.jans.shibboleth.trust.activation.model.WorkItemType;
import io.jans.shibboleth.trust.activation.repository.WorkItemRepository;
import io.jans.kernel.RequiredValueMissing;
import io.jans.kernel.Result;
import io.jans.shibboleth.trust.shared.diagnostics.ActivationDiagnostics;

/**
 * In-memory {@link WorkItemRepository} for domain tests. {@code findClaimableCandidates} filters to
 * non-terminal items of the type and orders them oldest first, mirroring the store query the adapter runs.
 */
public final class FakeWorkItemRepository implements WorkItemRepository {

    private final Map<WorkItemId, WorkItem> items = new LinkedHashMap<>();
    private final Map<TrustRelationshipRef, WorkItemId> currentByTr = new LinkedHashMap<>();
    private final Map<TrustRelationshipRef, Finalization> finalizingByTr = new LinkedHashMap<>();
    private final Map<TrustRelationshipRef, WorkItemId> cancellingByTr = new LinkedHashMap<>();

    @Override
    public Result<WorkItem> save(WorkItem workItem) {

        items.put(workItem.id(), workItem);

        return Result.success(workItem);
    }

    @Override
    public Result<WorkItem> findById(WorkItemId id) {

        WorkItem item = items.get(id);

        if (item == null) {

            return Result.failure(WorkItemNotFound.instance());
        }

        return Result.success(item);
    }

    @Override
    public Result<Void> delete(WorkItemId id) {

        items.remove(id);

        return Result.success(null);
    }

    @Override
    public Result<List<WorkItem>> findClaimableCandidates(WorkItemType type) {

        List<WorkItem> candidates = new ArrayList<>();

        for (WorkItem item : items.values()) {

            if (item.type() == type && !item.state().isTerminal()) {

                candidates.add(item);
            }
        }

        candidates.sort(Comparator.comparing(WorkItem::createdAt));

        return Result.success(candidates);
    }

    @Override
    public Result<Void> assignCurrentEpisode(TrustRelationshipRef trustRelationshipId, WorkItemId workItemId) {

        if (finalizingByTr.containsKey(trustRelationshipId) || cancellingByTr.containsKey(trustRelationshipId)) {

            return Result.failure(EpisodeFinalizing.instance());
        }

        currentByTr.put(trustRelationshipId, workItemId);

        return Result.success(null);
    }

    @Override
    public Result<Boolean> beginFinalization(TrustRelationshipRef trustRelationshipId, WorkItemId workItemId,
                                             ActivationDiagnostics activationDiagnostics) {

        if (workItemId == null) {

            return Result.failure(RequiredValueMissing.forField(WorkItemRepository.class, "workItemId"));
        }

        if (activationDiagnostics == null) {

            return Result.failure(RequiredValueMissing.forField(WorkItemRepository.class, "activationDiagnostics"));
        }

        Finalization inFlight = finalizingByTr.get(trustRelationshipId);

        if (inFlight != null) {

            return Result.success(inFlight.itemId().equals(workItemId));
        }

        if (cancellingByTr.containsKey(trustRelationshipId)) {

            return Result.success(false);
        }

        if (!workItemId.equals(currentByTr.get(trustRelationshipId))) {

            return Result.success(false);
        }

        currentByTr.remove(trustRelationshipId);

        finalizingByTr.put(trustRelationshipId, Finalization.of(trustRelationshipId, workItemId, activationDiagnostics).getValue());

        return Result.success(true);
    }

    @Override
    public Result<Boolean> beginCancellation(TrustRelationshipRef trustRelationshipId, WorkItemId workItemId) {

        if (workItemId == null) {

            return Result.failure(RequiredValueMissing.forField(WorkItemRepository.class, "workItemId"));
        }

        if (finalizingByTr.containsKey(trustRelationshipId)) {

            return Result.failure(EpisodeFinalizing.instance());
        }

        WorkItemId cancelling = cancellingByTr.get(trustRelationshipId);

        if (cancelling != null) {

            return Result.success(cancelling.equals(workItemId));
        }

        if (!workItemId.equals(currentByTr.get(trustRelationshipId))) {

            return Result.success(false);
        }

        currentByTr.remove(trustRelationshipId);

        cancellingByTr.put(trustRelationshipId, workItemId);

        return Result.success(true);
    }

    @Override
    public Result<Void> settleCancellation(TrustRelationshipRef trustRelationshipId, WorkItemId workItemId) {

        if (workItemId == null) {

            return Result.failure(RequiredValueMissing.forField(WorkItemRepository.class, "workItemId"));
        }

        WorkItemId cancelling = cancellingByTr.get(trustRelationshipId);

        if (cancelling != null && cancelling.equals(workItemId)) {

            cancellingByTr.remove(trustRelationshipId);
        }

        return Result.success(null);
    }

    @Override
    public Result<Void> settleFinalization(TrustRelationshipRef trustRelationshipId, WorkItemId workItemId) {

        if (workItemId == null) {

            return Result.failure(RequiredValueMissing.forField(WorkItemRepository.class, "workItemId"));
        }

        Finalization inFlight = finalizingByTr.get(trustRelationshipId);

        if (inFlight != null && inFlight.itemId().equals(workItemId)) {

            finalizingByTr.remove(trustRelationshipId);
        }

        return Result.success(null);
    }

    @Override
    public Result<Boolean> finalizingInProgress(TrustRelationshipRef trustRelationshipId) {

        return Result.success(finalizingByTr.containsKey(trustRelationshipId));
    }

    @Override
    public Result<List<Finalization>> findFinalizing() {

        return Result.success(new ArrayList<>(finalizingByTr.values()));
    }

    @Override
    public Result<List<WorkItemId>> findCancelling() {

        return Result.success(new ArrayList<>(cancellingByTr.values()));
    }

    @Override
    public Result<Boolean> terminalDecisionAccepted(TrustRelationshipRef trustRelationshipId) {

        return Result.success(finalizingByTr.containsKey(trustRelationshipId)
            || cancellingByTr.containsKey(trustRelationshipId));
    }

    @Override
    public Result<WorkItemId> currentEpisode(TrustRelationshipRef trustRelationshipId) {

        WorkItemId current = currentByTr.get(trustRelationshipId);

        if (current == null) {

            Finalization inFlight = finalizingByTr.get(trustRelationshipId);

            if (inFlight != null) {

                return Result.success(inFlight.itemId());
            }

            WorkItemId cancelling = cancellingByTr.get(trustRelationshipId);

            if (cancelling != null) {

                return Result.success(cancelling);
            }

            return Result.failure(WorkItemNotFound.instance());
        }

        return Result.success(current);
    }

    @Override
    public Result<Boolean> clearCurrentEpisode(TrustRelationshipRef trustRelationshipId, WorkItemId expectedWorkItemId) {

        if (expectedWorkItemId == null) {

            return Result.failure(RequiredValueMissing.forField(WorkItemRepository.class, "expectedWorkItemId"));
        }

        if (finalizingByTr.containsKey(trustRelationshipId) || cancellingByTr.containsKey(trustRelationshipId)) {

            return Result.success(false);
        }

        boolean cleared = expectedWorkItemId.equals(currentByTr.get(trustRelationshipId));

        if (cleared) {

            currentByTr.remove(trustRelationshipId);
        }

        return Result.success(cleared);
    }
}
