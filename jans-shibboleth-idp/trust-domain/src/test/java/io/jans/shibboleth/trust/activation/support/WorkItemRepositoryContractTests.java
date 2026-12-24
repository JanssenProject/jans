package io.jans.shibboleth.trust.activation.support;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import io.jans.shibboleth.trust.activation.error.EpisodeFinalizing;
import io.jans.shibboleth.trust.activation.model.TrustRelationshipRef;
import io.jans.shibboleth.trust.activation.model.WorkItem;
import io.jans.shibboleth.trust.activation.model.WorkItemId;
import io.jans.shibboleth.trust.activation.model.WorkItemType;
import io.jans.kernel.RequiredValueMissing;
import io.jans.kernel.Result;
import io.jans.shibboleth.trust.shared.Origin;
import io.jans.shibboleth.trust.shared.diagnostics.ActivationDiagnostics;
import io.jans.shibboleth.trust.shared.diagnostics.ActivationStatus;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static io.jans.shibboleth.trust.activation.model.WorkItemType.PROCESS_AGGREGATE_METADATA;

@DisplayName("WorkItemRepository — current-episode and finalization contract")
public class WorkItemRepositoryContractTests {

    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private static final WorkItemType TYPE = PROCESS_AGGREGATE_METADATA;

    private static TrustRelationshipRef aTrustRelationship() {

        return TrustRelationshipRef.of(UUID.randomUUID()).getValue();
    }

    private static WorkItem pendingWorkItem(TrustRelationshipRef tr) {

        return WorkItem.create(TYPE, tr, NOW).getValue();
    }

    private static ActivationDiagnostics diagnostics() {

        return ActivationDiagnostics.of(ActivationStatus.SUCCEEDED, Origin.of("w@host"), List.of(), NOW, NOW).getValue();
    }

    @Test
    @DisplayName("GIVEN the pointer still names the expected work item WHEN it is cleared THEN the pointer is removed")
    public void clears_whenPointerMatchesExpected() {

        FakeWorkItemRepository items = new FakeWorkItemRepository();
        TrustRelationshipRef tr = aTrustRelationship();
        WorkItem item = pendingWorkItem(tr);
        items.save(item);
        items.assignCurrentEpisode(tr, item.id()).getValue();

        assertThat(items.clearCurrentEpisode(tr, item.id()).getValue()).isTrue();
        assertThat(items.currentEpisode(tr).isFailure()).isTrue();
    }

    @Test
    @DisplayName("GIVEN a newer episode replaced the pointer WHEN the superseded episode is cleared THEN the replacement pointer survives")
    public void preservesReplacementPointer() {

        FakeWorkItemRepository items = new FakeWorkItemRepository();
        TrustRelationshipRef tr = aTrustRelationship();
        WorkItem first = pendingWorkItem(tr);
        WorkItem second = pendingWorkItem(tr);
        items.save(first);
        items.save(second);
        items.assignCurrentEpisode(tr, first.id()).getValue();
        items.assignCurrentEpisode(tr, second.id()).getValue();

        assertThat(items.clearCurrentEpisode(tr, first.id()).getValue()).isFalse();
        assertThat(items.currentEpisode(tr).getValue()).isEqualTo(second.id());
    }

    @Test
    @DisplayName("GIVEN no current episode WHEN the pointer is cleared THEN it is an idempotent success")
    public void succeedsIdempotently_whenPointerAbsent() {

        FakeWorkItemRepository items = new FakeWorkItemRepository();
        TrustRelationshipRef tr = aTrustRelationship();

        assertThat(items.clearCurrentEpisode(tr, WorkItemId.generate()).getValue()).isFalse();
    }

    @Test
    @DisplayName("GIVEN a null expected work item WHEN the pointer is cleared THEN it fails with RequiredValueMissing")
    public void fails_whenExpectedWorkItemIdNull() {

        FakeWorkItemRepository items = new FakeWorkItemRepository();
        TrustRelationshipRef tr = aTrustRelationship();

        Result<Boolean> result = items.clearCurrentEpisode(tr, null);

        assertThat(result.isFailure()).isTrue();
        assertThat(result.getError()).isInstanceOf(RequiredValueMissing.class);
    }

    @Test
    @DisplayName("GIVEN the pointer names the item WHEN finalization begins THEN the row advances to FINALIZING with its intent and is idempotent")
    public void beginsFinalization_whenPointerNamesItem() {

        FakeWorkItemRepository items = new FakeWorkItemRepository();
        TrustRelationshipRef tr = aTrustRelationship();
        WorkItem item = pendingWorkItem(tr);
        items.save(item);
        items.assignCurrentEpisode(tr, item.id()).getValue();

        assertThat(items.beginFinalization(tr, item.id(), diagnostics()).getValue()).isTrue();
        assertThat(items.currentEpisode(tr).getValue()).isEqualTo(item.id());
        assertThat(items.finalizingInProgress(tr).getValue()).isTrue();
        assertThat(items.findFinalizing().getValue()).hasSize(1);
        assertThat(items.beginFinalization(tr, item.id(), diagnostics()).getValue()).isTrue();
    }

    @Test
    @DisplayName("GIVEN no current episode WHEN finalization begins THEN it loses")
    public void refusesFinalization_whenNoCurrentEpisode() {

        FakeWorkItemRepository items = new FakeWorkItemRepository();
        TrustRelationshipRef tr = aTrustRelationship();

        assertThat(items.beginFinalization(tr, WorkItemId.generate(), diagnostics()).getValue()).isFalse();
    }

    @Test
    @DisplayName("GIVEN a newer episode owns the pointer WHEN a prior episode begins finalization THEN it loses and the replacement survives")
    public void refusesFinalization_whenNewerEpisodeOwnsPointer() {

        FakeWorkItemRepository items = new FakeWorkItemRepository();
        TrustRelationshipRef tr = aTrustRelationship();
        WorkItem first = pendingWorkItem(tr);
        WorkItem second = pendingWorkItem(tr);
        items.save(first);
        items.save(second);
        items.assignCurrentEpisode(tr, first.id()).getValue();
        items.assignCurrentEpisode(tr, second.id()).getValue();

        assertThat(items.beginFinalization(tr, first.id(), diagnostics()).getValue()).isFalse();
        assertThat(items.currentEpisode(tr).getValue()).isEqualTo(second.id());
        assertThat(items.finalizingInProgress(tr).getValue()).isFalse();
    }

    @Test
    @DisplayName("GIVEN a FINALIZING episode WHEN it is settled THEN the pointer is removed, idempotently")
    public void settlesRemoves_whenFinalizing() {

        FakeWorkItemRepository items = new FakeWorkItemRepository();
        TrustRelationshipRef tr = aTrustRelationship();
        WorkItem item = pendingWorkItem(tr);
        items.save(item);
        items.assignCurrentEpisode(tr, item.id()).getValue();
        items.beginFinalization(tr, item.id(), diagnostics()).getValue();

        items.settleFinalization(tr, item.id()).getValue();
        items.settleFinalization(tr, item.id()).getValue();

        assertThat(items.currentEpisode(tr).isFailure()).isTrue();
        assertThat(items.finalizingInProgress(tr).getValue()).isFalse();
        assertThat(items.findFinalizing().getValue()).isEmpty();
    }

    @Test
    @DisplayName("GIVEN a FINALIZING episode WHEN a new episode is assigned THEN it is refused with EpisodeFinalizing and the in-flight episode survives")
    public void assignRefuses_whenFinalizingInFlight() {

        FakeWorkItemRepository items = new FakeWorkItemRepository();
        TrustRelationshipRef tr = aTrustRelationship();
        WorkItem first = pendingWorkItem(tr);
        items.save(first);
        items.assignCurrentEpisode(tr, first.id()).getValue();
        items.beginFinalization(tr, first.id(), diagnostics()).getValue();

        Result<Void> assigned = items.assignCurrentEpisode(tr, WorkItemId.generate());

        assertThat(assigned.isFailure()).isTrue();
        assertThat(assigned.getError()).isInstanceOf(EpisodeFinalizing.class);
        assertThat(items.currentEpisode(tr).getValue()).isEqualTo(first.id());
    }

    @Test
    @DisplayName("GIVEN a FINALIZING episode WHEN it is cleared THEN it is left untouched")
    public void clearLeavesFinalizingRowUntouched() {

        FakeWorkItemRepository items = new FakeWorkItemRepository();
        TrustRelationshipRef tr = aTrustRelationship();
        WorkItem item = pendingWorkItem(tr);
        items.save(item);
        items.assignCurrentEpisode(tr, item.id()).getValue();
        items.beginFinalization(tr, item.id(), diagnostics()).getValue();

        assertThat(items.clearCurrentEpisode(tr, item.id()).getValue()).isFalse();
        assertThat(items.finalizingInProgress(tr).getValue()).isTrue();
    }

    @Test
    @DisplayName("GIVEN a null item id or diagnostics WHEN finalization begins or settles THEN it fails with RequiredValueMissing")
    public void failsWhenFinalizationArgumentsNull() {

        FakeWorkItemRepository items = new FakeWorkItemRepository();
        TrustRelationshipRef tr = aTrustRelationship();

        assertThat(items.beginFinalization(tr, null, diagnostics()).getError()).isInstanceOf(RequiredValueMissing.class);
        assertThat(items.beginFinalization(tr, WorkItemId.generate(), null).getError()).isInstanceOf(RequiredValueMissing.class);
        assertThat(items.settleFinalization(tr, null).getError()).isInstanceOf(RequiredValueMissing.class);
    }

    @Test
    @DisplayName("GIVEN the pointer names the item WHEN cancellation claims it THEN it advances to CANCELLING and blocks later episode writes until settled")
    public void beginsCancellation_whenPointerNamesItem() {

        FakeWorkItemRepository items = new FakeWorkItemRepository();
        TrustRelationshipRef tr = aTrustRelationship();
        WorkItem item = pendingWorkItem(tr);
        items.save(item);
        items.assignCurrentEpisode(tr, item.id()).getValue();

        assertThat(items.beginCancellation(tr, item.id()).getValue()).isTrue();
        assertThat(items.currentEpisode(tr).getValue()).isEqualTo(item.id());
        assertThat(items.beginCancellation(tr, item.id()).getValue()).isTrue();

        assertThat(items.assignCurrentEpisode(tr, WorkItemId.generate()).getError()).isInstanceOf(EpisodeFinalizing.class);
        assertThat(items.clearCurrentEpisode(tr, item.id()).getValue()).isFalse();
        assertThat(items.finalizingInProgress(tr).getValue()).isFalse();
        assertThat(items.findFinalizing().getValue()).isEmpty();

        items.settleCancellation(tr, item.id()).getValue();

        assertThat(items.currentEpisode(tr).isFailure()).isTrue();
        assertThat(items.settleCancellation(tr, item.id()).getValue()).isNull();
    }

    @Test
    @DisplayName("GIVEN the episode is being finalized WHEN cancellation competes THEN it is refused with EpisodeFinalizing")
    public void refusesCancellation_whenFinalizingInFlight() {

        FakeWorkItemRepository items = new FakeWorkItemRepository();
        TrustRelationshipRef tr = aTrustRelationship();
        WorkItem item = pendingWorkItem(tr);
        items.save(item);
        items.assignCurrentEpisode(tr, item.id()).getValue();
        items.beginFinalization(tr, item.id(), diagnostics()).getValue();

        Result<Boolean> result = items.beginCancellation(tr, item.id());

        assertThat(result.isFailure()).isTrue();
        assertThat(result.getError()).isInstanceOf(EpisodeFinalizing.class);
        assertThat(items.currentEpisode(tr).getValue()).isEqualTo(item.id());
    }

    @Test
    @DisplayName("GIVEN a newer episode owns the pointer or none exists WHEN cancellation competes THEN it loses")
    public void losesCancellation_whenPointerAbsentOrSuperseded() {

        FakeWorkItemRepository items = new FakeWorkItemRepository();
        TrustRelationshipRef tr = aTrustRelationship();
        WorkItem first = pendingWorkItem(tr);
        WorkItem second = pendingWorkItem(tr);
        items.save(first);
        items.save(second);
        items.assignCurrentEpisode(tr, first.id()).getValue();
        items.assignCurrentEpisode(tr, second.id()).getValue();

        assertThat(items.beginCancellation(tr, first.id()).getValue()).isFalse();
        assertThat(items.currentEpisode(tr).getValue()).isEqualTo(second.id());

        assertThat(items.beginCancellation(tr, WorkItemId.generate()).getValue()).isFalse();
    }

    @Test
    @DisplayName("GIVEN the episode is being cancelled WHEN finalization competes THEN finalization loses")
    public void losesFinalization_whenEpisodeCancelling() {

        FakeWorkItemRepository items = new FakeWorkItemRepository();
        TrustRelationshipRef tr = aTrustRelationship();
        WorkItem item = pendingWorkItem(tr);
        items.save(item);
        items.assignCurrentEpisode(tr, item.id()).getValue();
        items.beginCancellation(tr, item.id()).getValue();

        assertThat(items.beginFinalization(tr, item.id(), diagnostics()).getValue()).isFalse();
        assertThat(items.currentEpisode(tr).getValue()).isEqualTo(item.id());
    }

    @Test
    @DisplayName("GIVEN a null item id WHEN cancellation begins or settles THEN it fails with RequiredValueMissing")
    public void failsWhenCancellationArgumentsNull() {

        FakeWorkItemRepository items = new FakeWorkItemRepository();
        TrustRelationshipRef tr = aTrustRelationship();

        assertThat(items.beginCancellation(tr, null).getError()).isInstanceOf(RequiredValueMissing.class);
        assertThat(items.settleCancellation(tr, null).getError()).isInstanceOf(RequiredValueMissing.class);
    }

    @Test
    @DisplayName("GIVEN the current episode is resolving WHEN its terminal decision is queried THEN it is accepted for finalizing or cancelling but not for a plain current")
    public void reportsTerminalDecisionAccepted_onlyWhenResolving() {

        FakeWorkItemRepository items = new FakeWorkItemRepository();
        TrustRelationshipRef tr = aTrustRelationship();
        WorkItem item = pendingWorkItem(tr);
        items.save(item);
        items.assignCurrentEpisode(tr, item.id()).getValue();

        assertThat(items.terminalDecisionAccepted(tr).getValue()).isFalse();

        items.beginFinalization(tr, item.id(), diagnostics()).getValue();
        assertThat(items.terminalDecisionAccepted(tr).getValue()).isTrue();
        items.settleFinalization(tr, item.id()).getValue();

        items.assignCurrentEpisode(tr, item.id()).getValue();
        items.beginCancellation(tr, item.id()).getValue();
        assertThat(items.terminalDecisionAccepted(tr).getValue()).isTrue();
    }

    @Test
    @DisplayName("GIVEN a CANCELLING episode WHEN its authorized items are queried THEN the stored work item id is returned")
    public void findCancelling_returnsAuthorizedItemIds() {

        FakeWorkItemRepository items = new FakeWorkItemRepository();
        TrustRelationshipRef tr = aTrustRelationship();
        WorkItem item = pendingWorkItem(tr);
        items.save(item);
        items.assignCurrentEpisode(tr, item.id()).getValue();
        items.beginCancellation(tr, item.id()).getValue();

        assertThat(items.findCancelling().getValue()).containsExactly(item.id());
    }
}
