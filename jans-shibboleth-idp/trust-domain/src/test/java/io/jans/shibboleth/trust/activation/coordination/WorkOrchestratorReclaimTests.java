package io.jans.shibboleth.trust.activation.coordination;

import io.jans.shibboleth.trust.activation.lease.Lease;
import io.jans.shibboleth.trust.activation.model.TrustRelationshipRef;
import io.jans.shibboleth.trust.activation.model.WorkItemActivation;
import io.jans.shibboleth.trust.activation.model.WorkItemId;
import io.jans.shibboleth.trust.activation.model.WorkItemState;
import io.jans.shibboleth.trust.activation.repository.LeaseRepository;
import io.jans.shibboleth.trust.activation.workers.Worker;
import io.jans.shibboleth.trust.activation.workers.WorkerId;
import io.jans.kernel.Result;
import io.jans.shibboleth.trust.shared.Origin;

import io.jans.shibboleth.trust.activation.support.FakeLeaseRepository;
import io.jans.shibboleth.trust.activation.support.FakeWorkItemRepository;
import io.jans.shibboleth.trust.activation.support.FakeWorkerRepository;
import io.jans.shibboleth.trust.activation.support.FlakyLeaseRepository;
import io.jans.shibboleth.trust.activation.support.TestStorageError;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static io.jans.shibboleth.trust.activation.model.WorkItemType.PROCESS_AGGREGATE_METADATA;

@DisplayName("Group 9 — Orchestrator: Heartbeat & Lease-Expiry Reclaim")
public class WorkOrchestratorReclaimTests {

    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private static final Duration LEASE_TTL = Duration.ofSeconds(30);
    private static final Duration HEARTBEAT_TTL = Duration.ofSeconds(30);
    private static final FinalizeActivationPort NO_FINALIZE = (itemId, ref, diagnostics) -> { };

    private final AtomicReference<Instant> clock = new AtomicReference<>(NOW);
    private final List<ActivationEvent> emitted = new ArrayList<>();
    private final WorkOrchestrator orchestrator =
        WorkOrchestrator.create(clock::get, LEASE_TTL, HEARTBEAT_TTL, emitted::add, NO_FINALIZE, new FakeWorkItemRepository(), new FakeLeaseRepository(), new FakeWorkerRepository()).getValue();

    private static TrustRelationshipRef aTrustRelationship() {

        return TrustRelationshipRef.of(UUID.randomUUID()).getValue();
    }

    private static Worker worker(String origin, Instant registeredAt) {

        return Worker.register(WorkerId.of(Origin.of(origin)).getValue(), registeredAt).getValue();
    }

    private WorkItemActivation assignedItem(Worker holder) {

        WorkItemActivation pending = orchestrator.onActivationRequested(aTrustRelationship(), PROCESS_AGGREGATE_METADATA).getValue();

        return orchestrator.claim(pending.id(), holder).getValue();
    }

    @Test
    @DisplayName("GIVEN an ASSIGNED WorkItem WHEN its lease holder heartbeats before expiry THEN the lease is renewed and the item stays ASSIGNED")
    public void shouldRenewLease_whenHolderHeartbeats() {

        Worker holder = worker("w@host", NOW);
        WorkItemActivation assigned = assignedItem(holder);

        clock.set(NOW.plusSeconds(10));
        WorkItemActivation beat = orchestrator.heartbeat(assigned.id(), holder).getValue();

        assertThat(beat.state()).isEqualTo(WorkItemState.ASSIGNED);
        assertThat(beat.leaseExpiresAt().getValue()).isEqualTo(NOW.plusSeconds(10).plus(LEASE_TTL));
    }

    @Test
    @DisplayName("GIVEN an ASSIGNED WorkItem whose holder went silent past the lease TTL WHEN the orchestrator sweeps THEN the item is reclaimed to PENDING with no lease and the same WorkItemId")
    public void shouldReclaimToPending_whenLeaseExpires() {

        WorkItemActivation assigned = assignedItem(worker("w@host", NOW));

        clock.set(NOW.plusSeconds(31));
        orchestrator.sweepExpiredLeases();

        WorkItemActivation reclaimed = orchestrator.find(assigned.id()).getValue();
        assertThat(reclaimed.state()).isEqualTo(WorkItemState.PENDING);
        assertThat(reclaimed.isAssigned()).isFalse();
        assertThat(reclaimed.id()).isEqualTo(assigned.id());
    }

    @Test
    @DisplayName("GIVEN a WorkItem reclaimed due to lease expiry WHEN the reclaim completes THEN a WorkItemLeaseExpired event is emitted")
    public void shouldEmitLeaseExpired_whenReclaimed() {

        WorkItemActivation assigned = assignedItem(worker("w@host", NOW));

        clock.set(NOW.plusSeconds(31));
        orchestrator.sweepExpiredLeases();

        assertThat(emitted).hasAtLeastOneElementOfType(WorkItemLeaseExpired.class);
        WorkItemLeaseExpired event = emitted.stream()
            .filter(e -> e instanceof WorkItemLeaseExpired)
            .map(e -> (WorkItemLeaseExpired) e)
            .findFirst()
            .orElseThrow();
        assertThat(event.workItemId()).isEqualTo(assigned.id());
    }

    @Test
    @DisplayName("GIVEN a reclaimed PENDING WorkItem WHEN another alive Worker claims it THEN it becomes ASSIGNED again under the same WorkItemId and same episode")
    public void shouldReassignAfterReclaim_whenAnotherWorkerClaims() {

        WorkItemActivation assigned = assignedItem(worker("w1@host", NOW));

        clock.set(NOW.plusSeconds(31));
        orchestrator.sweepExpiredLeases();

        Worker second = worker("w2@host", NOW.plusSeconds(31));
        WorkItemActivation reassigned = orchestrator.claim(assigned.id(), second).getValue();

        assertThat(reassigned.state()).isEqualTo(WorkItemState.ASSIGNED);
        assertThat(reassigned.id()).isEqualTo(assigned.id());
    }

    @Test
    @DisplayName("GIVEN a Worker holding several WorkItems that then goes silent past the TTL WHEN the orchestrator sweeps THEN every one of its items is reclaimed to PENDING")
    public void shouldReclaimAllHeldItems_whenWorkerExpires() {

        Worker holder = worker("w@host", NOW);
        WorkItemActivation firstPending = orchestrator.onActivationRequested(aTrustRelationship(), PROCESS_AGGREGATE_METADATA).getValue();
        WorkItemActivation secondPending = orchestrator.onActivationRequested(aTrustRelationship(), PROCESS_AGGREGATE_METADATA).getValue();
        WorkItemActivation first = orchestrator.claim(firstPending.id(), holder).getValue();
        WorkItemActivation second = orchestrator.claim(secondPending.id(), holder).getValue();

        clock.set(NOW.plusSeconds(31));
        orchestrator.sweepExpiredLeases();

        assertThat(orchestrator.find(first.id()).getValue().state()).isEqualTo(WorkItemState.PENDING);
        assertThat(orchestrator.find(second.id()).getValue().state()).isEqualTo(WorkItemState.PENDING);
    }

    @Test
    @DisplayName("GIVEN a lease renewed while the sweeper is scanning WHEN the sweeper re-checks the store THEN no spurious WorkItemLeaseExpired is emitted and the item stays ASSIGNED")
    public void shouldNotEmitLeaseExpired_whenRenewalWinsDuringSweep() {

        RenewOnReReadLeaseRepository leases = new RenewOnReReadLeaseRepository(LEASE_TTL);
        List<ActivationEvent> emitted = new ArrayList<>();
        WorkOrchestrator local =
            WorkOrchestrator.create(clock::get, LEASE_TTL, HEARTBEAT_TTL, emitted::add, NO_FINALIZE,
                new FakeWorkItemRepository(), leases, new FakeWorkerRepository()).getValue();
        WorkItemActivation pending = local.onActivationRequested(aTrustRelationship(), PROCESS_AGGREGATE_METADATA).getValue();
        WorkItemActivation assigned = local.claim(pending.id(), worker("w@host", NOW)).getValue();

        clock.set(NOW.plusSeconds(31));
        local.sweepExpiredLeases();

        assertThat(emitted).doesNotHaveAnyElementsOfTypes(WorkItemLeaseExpired.class);
        assertThat(local.find(assigned.id()).getValue().isAssigned()).isTrue();
    }

    @Test
    @DisplayName("GIVEN a lease lookup failure WHEN find is called THEN it propagates the failure instead of returning unassigned")
    public void shouldPropagateLeaseLookupFailure_whenFindingItem() {

        FlakyLeaseRepository leases = new FlakyLeaseRepository();
        WorkOrchestrator local =
            WorkOrchestrator.create(clock::get, LEASE_TTL, HEARTBEAT_TTL, emitted::add, NO_FINALIZE,
                new FakeWorkItemRepository(), leases, new FakeWorkerRepository()).getValue();
        WorkItemActivation pending = local.onActivationRequested(aTrustRelationship(), PROCESS_AGGREGATE_METADATA).getValue();

        leases.failNextFindByWorkItem();

        Result<WorkItemActivation> result = local.find(pending.id());

        assertThat(result.isFailure()).isTrue();
        assertThat(result.getError()).isInstanceOf(TestStorageError.class);
    }

    static final class RenewOnReReadLeaseRepository implements LeaseRepository {

        private final FakeLeaseRepository delegate = new FakeLeaseRepository();
        private final Duration extension;
        private boolean sawLeases = false;

        RenewOnReReadLeaseRepository(Duration extension) {
            this.extension = extension;
        }

        @Override
        public Result<Lease> create(Lease lease) {
            return delegate.create(lease);
        }

        @Override
        public Result<List<Lease>> findByWorkItem(WorkItemId workItemId) {

            Result<List<Lease>> found = delegate.findByWorkItem(workItemId);

            if (found.isFailure() || found.getValue().isEmpty()) {

                return found;
            }

            if (!sawLeases) {

                sawLeases = true;

                return found;
            }

            for (Lease lease : found.getValue()) {

                delegate.renew(lease.renew(lease.expiresAt().plus(extension)).getValue());
            }

            return delegate.findByWorkItem(workItemId);
        }

        @Override
        public Result<Lease> renew(Lease lease) {
            return delegate.renew(lease);
        }

        @Override
        public Result<Void> delete(Lease lease) {
            return delegate.delete(lease);
        }
    }
}
