package io.jans.shibboleth.trust.activation.support;

import java.time.Instant;
import java.util.UUID;

import io.jans.shibboleth.trust.activation.model.TrustRelationshipRef;
import io.jans.shibboleth.trust.activation.model.WorkItem;
import io.jans.shibboleth.trust.activation.model.WorkItemId;
import io.jans.shibboleth.trust.activation.model.WorkItemType;
import io.jans.kernel.RequiredValueMissing;
import io.jans.kernel.Result;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static io.jans.shibboleth.trust.activation.model.WorkItemType.PROCESS_AGGREGATE_METADATA;

@DisplayName("WorkItemRepository — compare-and-clear current-episode contract")
public class WorkItemRepositoryContractTests {

    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private static final WorkItemType TYPE = PROCESS_AGGREGATE_METADATA;

    private static TrustRelationshipRef aTrustRelationship() {

        return TrustRelationshipRef.of(UUID.randomUUID()).getValue();
    }

    private static WorkItem pendingWorkItem(TrustRelationshipRef tr) {

        return WorkItem.create(TYPE, tr, NOW).getValue();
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
}
