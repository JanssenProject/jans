package io.jans.shibboleth.trust.activation.support;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import io.jans.shibboleth.trust.activation.lease.Lease;
import io.jans.shibboleth.trust.activation.lease.LeaseGeneration;
import io.jans.shibboleth.trust.activation.model.TrustRelationshipRef;
import io.jans.shibboleth.trust.activation.model.WorkItem;
import io.jans.shibboleth.trust.activation.model.WorkItemId;
import io.jans.shibboleth.trust.activation.workers.WorkerId;
import io.jans.kernel.Result;
import io.jans.shibboleth.trust.shared.Origin;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static io.jans.shibboleth.trust.activation.model.WorkItemType.PROCESS_AGGREGATE_METADATA;

@DisplayName("Test support — flaky repositories and sequential clock")
public class FlakyRepositoryTests {

    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");

    @Test
    @DisplayName("GIVEN a flaky lease repository WHEN it is not armed THEN it delegates create, find, renew and delete to the underlying repository")
    public void delegatesToFakeLeaseRepositoryWhenNotArmed() {

        FlakyLeaseRepository leases = new FlakyLeaseRepository();
        WorkItemId item = WorkItemId.of(UUID.randomUUID()).getValue();
        Lease granted = grantedLease(item);

        Result<Lease> created = leases.create(granted);

        assertThat(created.isSuccess()).isTrue();
        assertThat(created.getValue()).isEqualTo(granted);
        assertThat(leases.findByWorkItem(item).getValue()).containsExactly(granted);

        Lease renewed = granted.renew(granted.expiresAt().plusSeconds(30)).getValue();

        assertThat(leases.renew(renewed).getValue()).isEqualTo(renewed);
        assertThat(leases.delete(renewed).isSuccess()).isTrue();
        assertThat(leases.findByWorkItem(item).getValue()).isEmpty();
    }

    @Test
    @DisplayName("GIVEN a flaky lease repository armed to fail findByWorkItem once THEN exactly one lookup fails before delegation resumes")
    public void failsFindByWorkItemOnce() {

        FlakyLeaseRepository leases = new FlakyLeaseRepository();
        WorkItemId item = WorkItemId.of(UUID.randomUUID()).getValue();
        assertThat(leases.create(grantedLease(item)).isSuccess()).isTrue();

        leases.failNextFindByWorkItem();

        Result<List<Lease>> failed = leases.findByWorkItem(item);

        assertThat(failed.isFailure()).isTrue();
        assertThat(failed.getError()).isInstanceOf(TestStorageError.class);
        assertThat(leases.findByWorkItem(item).getValue()).hasSize(1);
    }

    @Test
    @DisplayName("GIVEN a flaky lease repository armed with a chain of failures WHEN each operation is invoked THEN each fails once and then succeeds")
    public void chainedFailuresTripPerOperation() {

        FlakyLeaseRepository leases = new FlakyLeaseRepository().failNextCreate().failNextDelete();
        WorkItemId item = WorkItemId.of(UUID.randomUUID()).getValue();
        Lease granted = grantedLease(item);

        assertThat(leases.create(granted).isFailure()).isTrue();
        assertThat(leases.create(granted).isSuccess()).isTrue();
        assertThat(leases.delete(granted).isFailure()).isTrue();
        assertThat(leases.delete(granted).isSuccess()).isTrue();
    }

    @Test
    @DisplayName("GIVEN a flaky work-item repository WHEN it is not armed THEN it delegates save, find, episode pointer and clear to the underlying repository")
    public void delegatesToFakeWorkItemRepositoryWhenNotArmed() {

        FlakyWorkItemRepository items = new FlakyWorkItemRepository();
        WorkItem item = pendingWorkItem();
        TrustRelationshipRef tr = item.trustRelationshipId();

        assertThat(items.save(item).isSuccess()).isTrue();
        assertThat(items.findById(item.id()).getValue()).isSameAs(item);
        assertThat(items.findClaimableCandidates(PROCESS_AGGREGATE_METADATA).getValue())
            .extracting(WorkItem::id).containsExactly(item.id());
        assertThat(items.assignCurrentEpisode(tr, item.id()).isSuccess()).isTrue();
        assertThat(items.currentEpisode(tr).getValue()).isEqualTo(item.id());
        assertThat(items.clearCurrentEpisode(tr, item.id()).isSuccess()).isTrue();
        assertThat(items.currentEpisode(tr).isFailure()).isTrue();
    }

    @Test
    @DisplayName("GIVEN a flaky work-item repository armed to fail save once THEN the first save fails and the second succeeds")
    public void failsSaveOnce() {

        FlakyWorkItemRepository items = new FlakyWorkItemRepository();
        WorkItem item = pendingWorkItem();

        items.failNextSave();

        assertThat(items.save(item).isFailure()).isTrue();
        assertThat(items.save(item).isSuccess()).isTrue();
        assertThat(items.findById(item.id()).getValue()).isSameAs(item);
    }

    @Test
    @DisplayName("GIVEN a flaky work-item repository armed to fail clearCurrentEpisode once THEN the pointer survives until a retried clear succeeds")
    public void failsClearCurrentEpisodeOnce() {

        FlakyWorkItemRepository items = new FlakyWorkItemRepository().failNextClearCurrentEpisode();
        WorkItem item = pendingWorkItem();
        TrustRelationshipRef tr = item.trustRelationshipId();
        items.save(item);
        items.assignCurrentEpisode(tr, item.id());

        Result<Boolean> failedClear = items.clearCurrentEpisode(tr, item.id());

        assertThat(failedClear.isFailure()).isTrue();
        assertThat(failedClear.getError()).isInstanceOf(TestStorageError.class);
        assertThat(items.currentEpisode(tr).getValue()).isEqualTo(item.id());
        assertThat(items.clearCurrentEpisode(tr, item.id()).isSuccess()).isTrue();
        assertThat(items.currentEpisode(tr).isFailure()).isTrue();
    }

    @Test
    @DisplayName("GIVEN sequential instants WHEN the clock is read THEN each instant is returned once and the last value is held")
    public void returnsInstantsInSequenceThenHoldsLast() {

        Instant second = NOW.plusSeconds(31);
        SequentialTimeSource clock = new SequentialTimeSource(NOW, second);

        assertThat(clock.now()).isEqualTo(NOW);
        assertThat(clock.now()).isEqualTo(second);
        assertThat(clock.now()).isEqualTo(second);
    }

    private static Lease grantedLease(WorkItemId workItemId) {

        return Lease.granted(workItemId, LeaseGeneration.first(),
            WorkerId.of(Origin.of("w@host")).getValue(), NOW, NOW.plusSeconds(30)).getValue();
    }

    private static WorkItem pendingWorkItem() {

        return WorkItem.create(PROCESS_AGGREGATE_METADATA,
            TrustRelationshipRef.of(UUID.randomUUID()).getValue(), NOW).getValue();
    }
}
