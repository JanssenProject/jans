package io.jans.shibboleth.trust.persistence.activation;

import io.jans.orm.PersistenceEntryManager;
import io.jans.orm.exception.EntryPersistenceException;
import io.jans.orm.search.filter.Filter;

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
import io.jans.shibboleth.trust.persistence.config.payload.ActivationDiagnosticsPayload;
import io.jans.shibboleth.trust.shared.Origin;
import io.jans.shibboleth.trust.shared.diagnostics.ActivationDiagnostics;
import io.jans.shibboleth.trust.shared.diagnostics.ActivationLogEntry;
import io.jans.shibboleth.trust.shared.diagnostics.ActivationStatus;
import io.jans.shibboleth.trust.shared.diagnostics.LogLevel;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/**
 * {@code jans-orm}-backed {@link WorkItemRepository}. Work items map to/from {@link WorkItemEntry} via
 * {@link WorkItemEntryMapper}; the DN is {@code inum=<id>,<baseDn>}. Claimable candidates are the
 * non-terminal ({@code jansWorkItemStatus} absent) items of a type, returned oldest first.
 *
 * <p>The current-episode pointer is a separate {@link CurrentEpisodeEntry} under {@code currentEpisodeBaseDn},
 * keyed by the trust-relationship id — one per trust relationship. Its {@code jansEpisodeState} encodes the
 * durable boundary between a plain current episode and an accepted (but unsettled) terminal decision:
 * {@code FINALIZING} / {@code CANCELLING}. The adapter reads-then-writes that pointer to advance it; jans-orm
 * gives no transactional compare-and-set, so this mirrors the store-identity lock the leases use elsewhere.
 */
public final class WorkItemRepositoryImpl implements WorkItemRepository {

    private final PersistenceEntryManager entryManager;
    private final String baseDn;
    private final String currentEpisodeBaseDn;

    public WorkItemRepositoryImpl(PersistenceEntryManager entryManager, String baseDn,
                                  String currentEpisodeBaseDn) {

        this.entryManager = entryManager;
        this.baseDn = baseDn;
        this.currentEpisodeBaseDn = currentEpisodeBaseDn;
    }

    @Override
    public Result<WorkItem> save(WorkItem workItem) {

        WorkItemEntry entry = WorkItemEntryMapper.toEntry(workItem);
        entry.setDn(dnFor(baseDn, entry.getInum()));

        if (find(entry.getDn(), WorkItemEntry.class) != null) {

            entryManager.merge(entry);
        } else {

            entryManager.persist(entry);
        }

        return Result.success(workItem);
    }

    @Override
    public Result<WorkItem> findById(WorkItemId id) {

        WorkItemEntry entry = find(dnFor(baseDn, id.value().toString()), WorkItemEntry.class);

        if (entry == null) {

            return Result.failure(WorkItemNotFound.instance());
        }

        return WorkItemEntryMapper.toDomain(entry);
    }

    @Override
    public Result<Void> delete(WorkItemId id) {

        entryManager.remove(dnFor(baseDn, id.value().toString()), WorkItemEntry.class);

        return Result.success(null);
    }

    @Override
    public Result<List<WorkItem>> findClaimableCandidates(WorkItemType type) {

        Filter filter = Filter.createANDFilter(
            Filter.createEqualityFilter("jansWorkItemType", type.name()),
            Filter.createNOTFilter(Filter.createPresenceFilter("jansWorkItemStatus")));

        List<WorkItemEntry> entries = entryManager.findEntries(baseDn, WorkItemEntry.class, filter);

        List<WorkItem> candidates = new ArrayList<>();

        for (WorkItemEntry entry : entries) {

            Result<WorkItem> domain = WorkItemEntryMapper.toDomain(entry);

            if (domain.isFailure()) {

                return Result.failure(domain.getError());
            }

            candidates.add(domain.getValue());
        }

        candidates.sort(Comparator.comparing(WorkItem::createdAt));

        return Result.success(candidates);
    }

    private static final String STATE_FINALIZING = "FINALIZING";
    private static final String STATE_CANCELLING = "CANCELLING";

    @Override
    public Result<Void> assignCurrentEpisode(TrustRelationshipRef trustRelationshipId, WorkItemId workItemId) {

        String dn = dnFor(currentEpisodeBaseDn, trustRelationshipId.value().toString());
        CurrentEpisodeEntry existing = find(dn, CurrentEpisodeEntry.class);

        if (existing != null && isResolving(existing.getState())) {

            return Result.failure(EpisodeFinalizing.instance());
        }

        CurrentEpisodeEntry entry = new CurrentEpisodeEntry();
        entry.setInum(trustRelationshipId.value().toString());
        entry.setWorkItemRef(workItemId.value().toString());
        entry.setState(null);
        entry.setDn(dn);

        if (existing != null) {

            entryManager.merge(entry);
        } else {

            entryManager.persist(entry);
        }

        return Result.success(null);
    }

    @Override
    public Result<WorkItemId> currentEpisode(TrustRelationshipRef trustRelationshipId) {

        CurrentEpisodeEntry entry =
            find(dnFor(currentEpisodeBaseDn, trustRelationshipId.value().toString()), CurrentEpisodeEntry.class);

        if (entry == null) {

            return Result.failure(WorkItemNotFound.instance());
        }

        return WorkItemId.of(UUID.fromString(entry.getWorkItemRef()));
    }

    @Override
    public Result<Boolean> clearCurrentEpisode(TrustRelationshipRef trustRelationshipId, WorkItemId expectedWorkItemId) {

        if (expectedWorkItemId == null) {

            return Result.failure(RequiredValueMissing.forField(WorkItemRepository.class, "expectedWorkItemId"));
        }

        String dn = dnFor(currentEpisodeBaseDn, trustRelationshipId.value().toString());
        CurrentEpisodeEntry existing = find(dn, CurrentEpisodeEntry.class);

        if (existing == null || isResolving(existing.getState())
            || !expectedWorkItemId.value().toString().equals(existing.getWorkItemRef())) {

            return Result.success(false);
        }

        try {

            entryManager.remove(dn, CurrentEpisodeEntry.class);
        } catch (EntryPersistenceException alreadyGone) {

            return Result.success(false);
        }

        return Result.success(true);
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

        String dn = dnFor(currentEpisodeBaseDn, trustRelationshipId.value().toString());
        CurrentEpisodeEntry existing = find(dn, CurrentEpisodeEntry.class);

        if (existing == null || !workItemId.value().toString().equals(existing.getWorkItemRef())) {

            return Result.success(false);
        }

        if (STATE_FINALIZING.equals(existing.getState())) {

            // idempotent: already finalizing for the same item (the pointer still names it)
            return Result.success(true);
        }

        if (STATE_CANCELLING.equals(existing.getState())) {

            return Result.success(false);
        }

        CurrentEpisodeEntry updated = new CurrentEpisodeEntry();
        updated.setInum(existing.getInum());
        updated.setWorkItemRef(existing.getWorkItemRef());
        updated.setState(STATE_FINALIZING);
        updated.setDiagnostics(toDiagnosticsPayload(activationDiagnostics));
        updated.setDn(dn);

        entryManager.merge(updated);

        return Result.success(true);
    }

    @Override
    public Result<Void> settleFinalization(TrustRelationshipRef trustRelationshipId, WorkItemId workItemId) {

        if (workItemId == null) {

            return Result.failure(RequiredValueMissing.forField(WorkItemRepository.class, "workItemId"));
        }

        String dn = dnFor(currentEpisodeBaseDn, trustRelationshipId.value().toString());
        CurrentEpisodeEntry existing = find(dn, CurrentEpisodeEntry.class);

        if (existing == null || !STATE_FINALIZING.equals(existing.getState())
            || !workItemId.value().toString().equals(existing.getWorkItemRef())) {

            return Result.success(null);
        }

        try {

            entryManager.remove(dn, CurrentEpisodeEntry.class);
        } catch (EntryPersistenceException alreadyGone) {

            // idempotent no-op
        }

        return Result.success(null);
    }

    @Override
    public Result<Boolean> beginCancellation(TrustRelationshipRef trustRelationshipId, WorkItemId workItemId) {

        if (workItemId == null) {

            return Result.failure(RequiredValueMissing.forField(WorkItemRepository.class, "workItemId"));
        }

        String dn = dnFor(currentEpisodeBaseDn, trustRelationshipId.value().toString());
        CurrentEpisodeEntry existing = find(dn, CurrentEpisodeEntry.class);

        if (existing == null || !workItemId.value().toString().equals(existing.getWorkItemRef())) {

            return Result.success(false);
        }

        if (STATE_FINALIZING.equals(existing.getState())) {

            return Result.failure(EpisodeFinalizing.instance());
        }

        if (STATE_CANCELLING.equals(existing.getState())) {

            // idempotent: already cancelling for the same item
            return Result.success(true);
        }

        CurrentEpisodeEntry updated = new CurrentEpisodeEntry();
        updated.setInum(existing.getInum());
        updated.setWorkItemRef(existing.getWorkItemRef());
        updated.setState(STATE_CANCELLING);
        updated.setDn(dn);

        entryManager.merge(updated);

        return Result.success(true);
    }

    @Override
    public Result<Void> settleCancellation(TrustRelationshipRef trustRelationshipId, WorkItemId workItemId) {

        if (workItemId == null) {

            return Result.failure(RequiredValueMissing.forField(WorkItemRepository.class, "workItemId"));
        }

        String dn = dnFor(currentEpisodeBaseDn, trustRelationshipId.value().toString());
        CurrentEpisodeEntry existing = find(dn, CurrentEpisodeEntry.class);

        if (existing == null || !STATE_CANCELLING.equals(existing.getState())
            || !workItemId.value().toString().equals(existing.getWorkItemRef())) {

            return Result.success(null);
        }

        try {

            entryManager.remove(dn, CurrentEpisodeEntry.class);
        } catch (EntryPersistenceException alreadyGone) {

            // idempotent no-op
        }

        return Result.success(null);
    }


    @Override
    public Result<Boolean> finalizingInProgress(TrustRelationshipRef trustRelationshipId) {

        CurrentEpisodeEntry entry =
            find(dnFor(currentEpisodeBaseDn, trustRelationshipId.value().toString()), CurrentEpisodeEntry.class);

        return Result.success(entry != null && STATE_FINALIZING.equals(entry.getState()));
    }

    @Override
    public Result<Boolean> terminalDecisionAccepted(TrustRelationshipRef trustRelationshipId) {

        CurrentEpisodeEntry entry =
            find(dnFor(currentEpisodeBaseDn, trustRelationshipId.value().toString()), CurrentEpisodeEntry.class);

        return Result.success(entry != null && isResolving(entry.getState()));
    }

    @Override
    public Result<List<Finalization>> findFinalizing() {

        Filter filter = Filter.createEqualityFilter("jansEpisodeState", STATE_FINALIZING);

        List<CurrentEpisodeEntry> entries =
            entryManager.findEntries(currentEpisodeBaseDn, CurrentEpisodeEntry.class, filter);

        List<Finalization> finalizations = new ArrayList<>();

        for (CurrentEpisodeEntry entry : entries) {

            Result<Finalization> finalization = toFinalization(entry);

            if (finalization.isFailure()) {

                return Result.failure(finalization.getError());
            }

            finalizations.add(finalization.getValue());
        }

        return Result.success(finalizations);
    }

    @Override
    public Result<List<WorkItemId>> findCancelling() {

        Filter filter = Filter.createEqualityFilter("jansEpisodeState", STATE_CANCELLING);

        List<CurrentEpisodeEntry> entries =
            entryManager.findEntries(currentEpisodeBaseDn, CurrentEpisodeEntry.class, filter);

        List<WorkItemId> cancelling = new ArrayList<>();

        for (CurrentEpisodeEntry entry : entries) {

            Result<WorkItemId> workItemId = WorkItemId.of(UUID.fromString(entry.getWorkItemRef()));

            if (workItemId.isFailure()) {

                return Result.failure(workItemId.getError());
            }

            cancelling.add(workItemId.getValue());
        }

        return Result.success(cancelling);
    }


    private static boolean isResolving(String state) {

        return STATE_FINALIZING.equals(state) || STATE_CANCELLING.equals(state);
    }

    private static Result<Finalization> toFinalization(CurrentEpisodeEntry entry) {

        Result<TrustRelationshipRef> tr = TrustRelationshipRef.of(UUID.fromString(entry.getInum()));

        if (tr.isFailure()) {

            return Result.failure(tr.getError());
        }

        Result<WorkItemId> itemId = WorkItemId.of(UUID.fromString(entry.getWorkItemRef()));

        if (itemId.isFailure()) {

            return Result.failure(itemId.getError());
        }

        Result<ActivationDiagnostics> diagnostics = toDiagnostics(entry.getDiagnostics());

        if (diagnostics.isFailure()) {

            return Result.failure(diagnostics.getError());
        }

        return Finalization.of(tr.getValue(), itemId.getValue(), diagnostics.getValue());
    }

    private static ActivationDiagnosticsPayload toDiagnosticsPayload(ActivationDiagnostics diagnostics) {

        ActivationDiagnosticsPayload payload = new ActivationDiagnosticsPayload();
        payload.status = diagnostics.getStatus().name();
        payload.origin = diagnostics.getOrigin().value();
        payload.startedAt = diagnostics.getStartedAt() == null ? null : diagnostics.getStartedAt().toString();
        payload.completedAt = diagnostics.getCompletedAt() == null ? null : diagnostics.getCompletedAt().toString();

        List<ActivationDiagnosticsPayload.LogEntry> entries = new ArrayList<>();

        for (ActivationLogEntry logEntry : diagnostics.getLogEntries()) {

            ActivationDiagnosticsPayload.LogEntry entry = new ActivationDiagnosticsPayload.LogEntry();
            entry.timestamp = logEntry.getTimestamp().toString();
            entry.level = logEntry.getLevel().name();
            entry.message = logEntry.getMessage();
            entries.add(entry);
        }

        payload.logEntries = entries;

        return payload;
    }

    private static Result<ActivationDiagnostics> toDiagnostics(ActivationDiagnosticsPayload payload) {

        if (payload == null) {

            return Result.success(ActivationDiagnostics.none());
        }

        List<ActivationDiagnosticsPayload.LogEntry> logEntries =
            payload.logEntries == null ? List.of() : payload.logEntries;

        List<ActivationLogEntry> entries = new ArrayList<>();

        for (ActivationDiagnosticsPayload.LogEntry entry : logEntries) {

            Result<ActivationLogEntry> logEntry =
                ActivationLogEntry.of(Instant.parse(entry.timestamp), LogLevel.valueOf(entry.level), entry.message);

            if (logEntry.isFailure()) {

                return Result.failure(logEntry.getError());
            }

            entries.add(logEntry.getValue());
        }

        return ActivationDiagnostics.of(
            ActivationStatus.valueOf(payload.status), Origin.of(payload.origin), entries,
            payload.startedAt == null ? null : Instant.parse(payload.startedAt),
            payload.completedAt == null ? null : Instant.parse(payload.completedAt));
    }


    private <T> T find(String dn, Class<T> entryClass) {

        try {

            return entryManager.find(dn, entryClass, null);
        } catch (EntryPersistenceException notFound) {

            return null;
        }
    }

    private static String dnFor(String base, String inum) {

        return "inum=" + inum + "," + base;
    }
}
