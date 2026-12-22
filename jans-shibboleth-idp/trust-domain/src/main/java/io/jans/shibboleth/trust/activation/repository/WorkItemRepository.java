package io.jans.shibboleth.trust.activation.repository;

import java.util.List;

import io.jans.shibboleth.trust.activation.model.Finalization;
import io.jans.shibboleth.trust.activation.model.TrustRelationshipRef;
import io.jans.shibboleth.trust.activation.model.WorkItem;
import io.jans.shibboleth.trust.activation.model.WorkItemId;
import io.jans.shibboleth.trust.activation.model.WorkItemType;
import io.jans.kernel.Result;
import io.jans.shibboleth.trust.shared.diagnostics.ActivationDiagnostics;

/**
 * Outbound port for storing and retrieving work items. A domain contract — the adapter implements it over
 * the store; the orchestrator depends only on this interface.
 *
 * <p>It also holds the durable <b>current-episode pointer</b>: at most one work item is the current episode
 * per trust relationship. The pointer survives restart and is shared across nodes, so the orchestrator keeps
 * no in-memory episode state.
 */
public interface WorkItemRepository {

    /** Insert a new work item or update an existing one, keyed by its id. */
    Result<WorkItem> save(WorkItem workItem);

    /** Find a work item by id, or fail with {@code WorkItemNotFound} when absent. */
    Result<WorkItem> findById(WorkItemId id);

    Result<Void> delete(WorkItemId id);

    /**
     * The non-terminal work items of the given type, oldest first (by creation). These are <em>candidates</em>
     * for claiming: whether a candidate is actually free is decided against the leases, not here, since a
     * work item's assignment lives in a separate aggregate.
     */
    Result<List<WorkItem>> findClaimableCandidates(WorkItemType type);

    /**
     * Point the trust relationship's current episode at this work item (upsert, one per trust relationship).
     * Refused with {@code EpisodeFinalizing} while the current episode is being finalized or cancelled.
     */
    Result<Void> assignCurrentEpisode(TrustRelationshipRef trustRelationshipId, WorkItemId workItemId);

    /** The current-episode work item for a trust relationship, or {@code WorkItemNotFound} when there is none. */
    Result<WorkItemId> currentEpisode(TrustRelationshipRef trustRelationshipId);

    /**
     * Atomically advance the current episode to FINALIZING only while the pointer names the given item, storing
     * the finalization intent. Wins (true) when the pointer names the item — CURRENT or already FINALIZING for
     * the same item (idempotent); loses (false) when the pointer is absent, names another item, or is being
     * cancelled. The guard must be atomic in the adapter, like {@link #clearCurrentEpisode(TrustRelationshipRef, WorkItemId)}.
     */
    Result<Boolean> beginFinalization(TrustRelationshipRef trustRelationshipId, WorkItemId workItemId,
                                      ActivationDiagnostics activationDiagnostics);

    /**
     * Remove a FINALIZING episode for the trust relationship (idempotent no-op when absent or named differently).
     */
    Result<Void> settleFinalization(TrustRelationshipRef trustRelationshipId, WorkItemId workItemId);

    /**
     * Atomically claim the current episode for cancellation, competing with {@link #beginFinalization}. Wins
     * (true) when the pointer is CURRENT for the item — it is advanced to CANCELLING so a retry can resume
     * cleanup — or already CANCELLING for the same item (idempotent). If the episode is being finalized, fails
     * with {@code EpisodeFinalizing}. Loses (false) when the pointer is absent or names another item.
     */
    Result<Boolean> beginCancellation(TrustRelationshipRef trustRelationshipId, WorkItemId workItemId);

    /**
     * Remove a CANCELLING episode for the trust relationship (idempotent no-op when absent or named differently).
     */
    Result<Void> settleCancellation(TrustRelationshipRef trustRelationshipId, WorkItemId workItemId);

    /** True when the trust relationship's current episode is being finalized. */
    Result<Boolean> finalizingInProgress(TrustRelationshipRef trustRelationshipId);

    /** The durably-authorized in-flight finalizations, for crash recovery. */
    Result<List<Finalization>> findFinalizing();

    /**
     * The work items whose cancellation has been accepted (CANCELLING) but may not have been settled — crash
     * recovery resumes exactly these authorized items, not whatever is currently the episode.
     */
    Result<List<WorkItemId>> findCancelling();

    /**
     * True when the trust relationship's current episode already has an accepted terminal decision — it is
     * being finalized or cancelled — so no new lease should be granted to it.
     */
    Result<Boolean> terminalDecisionAccepted(TrustRelationshipRef trustRelationshipId);

    /**
     * Clear the current-episode pointer for a trust relationship only when it still points at the expected
     * work item. Idempotent: succeeds when the pointer is already absent or names another work item, without
     * removing a replacement pointer. A FINALIZING or CANCELLING episode is never cleared. The returned boolean
     * reports whether the pointer was actually cleared.
     */
    Result<Boolean> clearCurrentEpisode(TrustRelationshipRef trustRelationshipId, WorkItemId expectedWorkItemId);
}
