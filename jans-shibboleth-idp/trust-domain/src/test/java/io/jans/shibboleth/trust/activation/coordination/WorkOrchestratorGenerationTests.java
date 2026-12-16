package io.jans.shibboleth.trust.activation.coordination;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import io.jans.shibboleth.trust.activation.error.LeaseAlreadyHeld;
import io.jans.shibboleth.trust.activation.lease.Lease;
import io.jans.shibboleth.trust.activation.lease.LeaseGeneration;
import io.jans.shibboleth.trust.activation.model.TrustRelationshipRef;
import io.jans.shibboleth.trust.activation.model.WorkItemActivation;
import io.jans.shibboleth.trust.activation.workers.Worker;
import io.jans.shibboleth.trust.activation.workers.WorkerId;
import io.jans.kernel.Result;
import io.jans.shibboleth.trust.shared.Origin;

import io.jans.shibboleth.trust.activation.support.FakeLeaseRepository;
import io.jans.shibboleth.trust.activation.support.FakeWorkItemRepository;
import io.jans.shibboleth.trust.activation.support.FakeWorkerRepository;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static io.jans.shibboleth.trust.activation.model.WorkItemType.PROCESS_AGGREGATE_METADATA;

@DisplayName("Group 9b — Orchestrator: generation fencing across garbage collection")
public class WorkOrchestratorGenerationTests {

    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private static final Duration LEASE_TTL = Duration.ofSeconds(30);
    private static final Duration HEARTBEAT_TTL = Duration.ofSeconds(30);
    private static final ActivationEventSink NO_EVENTS = event -> { };
    private static final FinalizeActivationPort NO_FINALIZE = (itemId, ref, diagnostics) -> { };

    private final AtomicReference<Instant> clock = new AtomicReference<>(NOW);
    private final FakeWorkItemRepository workItems = new FakeWorkItemRepository();
    private final FakeLeaseRepository leases = new FakeLeaseRepository();
    private final WorkOrchestrator orchestrator =
        WorkOrchestrator.create(clock::get, LEASE_TTL, HEARTBEAT_TTL, NO_EVENTS, NO_FINALIZE, workItems, leases, new FakeWorkerRepository()).getValue();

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
    @DisplayName("GIVEN a WorkItem reclaimed by repeated sweeps WHEN it is claimed again after each sweep THEN every new lease advances the generation monotonically")
    public void shouldKeepGenerationMonotonic_acrossRepeatedSweeps() {

        WorkItemActivation assigned = assignedItem(worker("w1@host", NOW));

        assertThat(assigned.generation().getValue()).isEqualTo(LeaseGeneration.first());

        for (int i = 2; i <= 4; i++) {

            clock.set(NOW.plusSeconds(31L * i));
            orchestrator.sweepExpiredLeases();

            assigned = orchestrator.claim(assigned.id(), worker("w" + i + "@host", NOW.plusSeconds(31L * i))).getValue();

            assertThat(assigned.generation().getValue()).isEqualTo(LeaseGeneration.of(i));
        }
    }

    @Test
    @DisplayName("GIVEN a sweep reclaimed a WorkItem WHEN a stale claim targets the superseded generation THEN it is rejected because the generation is not reusable")
    public void shouldRejectStaleGenerationClaim_afterSweep() {

        WorkItemActivation assigned = assignedItem(worker("w1@host", NOW));

        clock.set(NOW.plusSeconds(31));
        orchestrator.sweepExpiredLeases();

        Lease stale = Lease.granted(assigned.id(), LeaseGeneration.first(),
            WorkerId.of(Origin.of("stale@host")).getValue(), NOW.plusSeconds(31), NOW.plusSeconds(61)).getValue();

        Result<Lease> result = leases.create(stale);

        assertThat(result.isFailure()).isTrue();
        assertThat(result.getError()).isInstanceOf(LeaseAlreadyHeld.class);
    }
}
