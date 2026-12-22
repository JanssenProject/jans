package io.jans.shibboleth.trust.activation.support;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import io.jans.shibboleth.trust.activation.model.Finalization;
import io.jans.shibboleth.trust.activation.model.TrustRelationshipRef;
import io.jans.shibboleth.trust.activation.model.WorkItem;
import io.jans.shibboleth.trust.activation.model.WorkItemId;
import io.jans.shibboleth.trust.activation.model.WorkItemType;
import io.jans.shibboleth.trust.activation.repository.WorkItemRepository;
import io.jans.kernel.Result;
import io.jans.shibboleth.trust.shared.diagnostics.ActivationDiagnostics;

public final class FlakyWorkItemRepository implements WorkItemRepository {

    private static final String SAVE = "save";
    private static final String FIND_BY_ID = "findById";
    private static final String DELETE = "delete";
    private static final String FIND_CLAIMABLE_CANDIDATES = "findClaimableCandidates";
    private static final String ASSIGN_CURRENT_EPISODE = "assignCurrentEpisode";
    private static final String BEGIN_FINALIZATION = "beginFinalization";
    private static final String SETTLE_FINALIZATION = "settleFinalization";
    private static final String BEGIN_CANCELLATION = "beginCancellation";
    private static final String SETTLE_CANCELLATION = "settleCancellation";
    private static final String FINALIZING_IN_PROGRESS = "finalizingInProgress";
    private static final String FIND_FINALIZING = "findFinalizing";
    private static final String FIND_CANCELLING = "findCancelling";
    private static final String TERMINAL_DECISION_ACCEPTED = "terminalDecisionAccepted";
    private static final String CURRENT_EPISODE = "currentEpisode";
    private static final String CLEAR_CURRENT_EPISODE = "clearCurrentEpisode";

    private final WorkItemRepository delegate;
    private final Map<String, Integer> failures = new HashMap<>();

    public FlakyWorkItemRepository() {
        this(new FakeWorkItemRepository());
    }

    public FlakyWorkItemRepository(WorkItemRepository delegate) {
        this.delegate = delegate;
    }

    public FlakyWorkItemRepository failNextSave() {
        return failNext(SAVE, 1);
    }

    public FlakyWorkItemRepository failNextFindById() {
        return failNext(FIND_BY_ID, 1);
    }

    public FlakyWorkItemRepository failNextDelete() {
        return failNext(DELETE, 1);
    }

    public FlakyWorkItemRepository failNextFindClaimableCandidates() {
        return failNext(FIND_CLAIMABLE_CANDIDATES, 1);
    }

    public FlakyWorkItemRepository failNextAssignCurrentEpisode() {
        return failNext(ASSIGN_CURRENT_EPISODE, 1);
    }

    public FlakyWorkItemRepository failNextBeginFinalization() {
        return failNext(BEGIN_FINALIZATION, 1);
    }

    public FlakyWorkItemRepository failNextSettleFinalization() {
        return failNext(SETTLE_FINALIZATION, 1);
    }

    public FlakyWorkItemRepository failNextBeginCancellation() {
        return failNext(BEGIN_CANCELLATION, 1);
    }

    public FlakyWorkItemRepository failNextSettleCancellation() {
        return failNext(SETTLE_CANCELLATION, 1);
    }

    public FlakyWorkItemRepository failNextFindFinalizing() {
        return failNext(FIND_FINALIZING, 1);
    }

    public FlakyWorkItemRepository failNextFindCancelling() {
        return failNext(FIND_CANCELLING, 1);
    }

    public FlakyWorkItemRepository failNextTerminalDecisionAccepted() {
        return failNext(TERMINAL_DECISION_ACCEPTED, 1);
    }

    public FlakyWorkItemRepository failNextCurrentEpisode() {
        return failNext(CURRENT_EPISODE, 1);
    }

    public FlakyWorkItemRepository failNextClearCurrentEpisode() {
        return failNext(CLEAR_CURRENT_EPISODE, 1);
    }

    private FlakyWorkItemRepository failNext(String operation, int count) {

        failures.merge(operation, count, Integer::sum);

        return this;
    }

    private boolean trips(String operation) {

        Integer remaining = failures.get(operation);

        if (remaining == null) {
            return false;
        }

        if (remaining <= 1) {
            failures.remove(operation);
        } else {
            failures.put(operation, remaining - 1);
        }

        return true;
    }

    @Override
    public Result<WorkItem> save(WorkItem workItem) {

        if (trips(SAVE)) {
            return Result.failure(TestStorageError.instance());
        }

        return delegate.save(workItem);
    }

    @Override
    public Result<WorkItem> findById(WorkItemId id) {

        if (trips(FIND_BY_ID)) {
            return Result.failure(TestStorageError.instance());
        }

        return delegate.findById(id);
    }

    @Override
    public Result<Void> delete(WorkItemId id) {

        if (trips(DELETE)) {
            return Result.failure(TestStorageError.instance());
        }

        return delegate.delete(id);
    }

    @Override
    public Result<List<WorkItem>> findClaimableCandidates(WorkItemType type) {

        if (trips(FIND_CLAIMABLE_CANDIDATES)) {
            return Result.failure(TestStorageError.instance());
        }

        return delegate.findClaimableCandidates(type);
    }

    @Override
    public Result<Void> assignCurrentEpisode(TrustRelationshipRef trustRelationshipId, WorkItemId workItemId) {

        if (trips(ASSIGN_CURRENT_EPISODE)) {
            return Result.failure(TestStorageError.instance());
        }

        return delegate.assignCurrentEpisode(trustRelationshipId, workItemId);
    }

    @Override
    public Result<Boolean> beginFinalization(TrustRelationshipRef trustRelationshipId, WorkItemId workItemId,
                                             ActivationDiagnostics activationDiagnostics) {

        if (trips(BEGIN_FINALIZATION)) {

            return Result.failure(TestStorageError.instance());
        }

        return delegate.beginFinalization(trustRelationshipId, workItemId, activationDiagnostics);
    }

    @Override
    public Result<Void> settleFinalization(TrustRelationshipRef trustRelationshipId, WorkItemId workItemId) {

        if (trips(SETTLE_FINALIZATION)) {

            return Result.failure(TestStorageError.instance());
        }

        return delegate.settleFinalization(trustRelationshipId, workItemId);
    }

    @Override
    public Result<Boolean> beginCancellation(TrustRelationshipRef trustRelationshipId, WorkItemId workItemId) {

        if (trips(BEGIN_CANCELLATION)) {

            return Result.failure(TestStorageError.instance());
        }

        return delegate.beginCancellation(trustRelationshipId, workItemId);
    }

    @Override
    public Result<Void> settleCancellation(TrustRelationshipRef trustRelationshipId, WorkItemId workItemId) {

        if (trips(SETTLE_CANCELLATION)) {

            return Result.failure(TestStorageError.instance());
        }

        return delegate.settleCancellation(trustRelationshipId, workItemId);
    }

    @Override
    public Result<Boolean> finalizingInProgress(TrustRelationshipRef trustRelationshipId) {

        if (trips(FINALIZING_IN_PROGRESS)) {

            return Result.failure(TestStorageError.instance());
        }

        return delegate.finalizingInProgress(trustRelationshipId);
    }

    @Override
    public Result<List<Finalization>> findFinalizing() {

        if (trips(FIND_FINALIZING)) {

            return Result.failure(TestStorageError.instance());
        }

        return delegate.findFinalizing();
    }

    @Override
    public Result<List<WorkItemId>> findCancelling() {

        if (trips(FIND_CANCELLING)) {

            return Result.failure(TestStorageError.instance());
        }

        return delegate.findCancelling();
    }

    @Override
    public Result<Boolean> terminalDecisionAccepted(TrustRelationshipRef trustRelationshipId) {

        if (trips(TERMINAL_DECISION_ACCEPTED)) {

            return Result.failure(TestStorageError.instance());
        }

        return delegate.terminalDecisionAccepted(trustRelationshipId);
    }

    @Override
    public Result<WorkItemId> currentEpisode(TrustRelationshipRef trustRelationshipId) {

        if (trips(CURRENT_EPISODE)) {
            return Result.failure(TestStorageError.instance());
        }

        return delegate.currentEpisode(trustRelationshipId);
    }

    @Override
    public Result<Boolean> clearCurrentEpisode(TrustRelationshipRef trustRelationshipId, WorkItemId expectedWorkItemId) {

        if (trips(CLEAR_CURRENT_EPISODE)) {
            return Result.failure(TestStorageError.instance());
        }

        return delegate.clearCurrentEpisode(trustRelationshipId, expectedWorkItemId);
    }
}
