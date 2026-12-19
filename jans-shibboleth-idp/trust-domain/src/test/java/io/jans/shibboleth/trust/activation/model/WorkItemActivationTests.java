package io.jans.shibboleth.trust.activation.model;

import java.time.Instant;
import java.util.UUID;

import io.jans.shibboleth.trust.activation.error.NotAssigned;
import io.jans.shibboleth.trust.activation.lease.Lease;
import io.jans.shibboleth.trust.activation.lease.LeaseGeneration;
import io.jans.shibboleth.trust.activation.workers.WorkerId;
import io.jans.kernel.Result;
import io.jans.shibboleth.trust.shared.Origin;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static io.jans.shibboleth.trust.activation.model.WorkItemType.PROCESS_AGGREGATE_METADATA;

@DisplayName("WorkItemActivation — Result-based lease-dependent accessors")
public class WorkItemActivationTests {

    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private static final Instant EXPIRES_AT = NOW.plusSeconds(30);
    private static final WorkerId WORKER = WorkerId.of(Origin.of("w@host")).getValue();
    private static final WorkItemType TYPE = PROCESS_AGGREGATE_METADATA;

    @Test
    @DisplayName("GIVEN an assigned WorkItemActivation WHEN its generation is read THEN it succeeds with the generation of the held lease")
    public void generationSucceeds_whenAssigned() {

        WorkItemActivation assigned = assignedActivation();

        assertThat(assigned.generation().isSuccess()).isTrue();
        assertThat(assigned.generation().getValue()).isEqualTo(LeaseGeneration.first());
    }

    @Test
    @DisplayName("GIVEN an unassigned WorkItemActivation WHEN its generation is read THEN it fails with NotAssigned")
    public void generationFails_whenUnassigned() {

        WorkItemActivation unassigned = WorkItemActivation.unassigned(pendingWorkItem()).getValue();

        assertThat(unassigned.generation().isFailure()).isTrue();
        assertThat(unassigned.generation().getError()).isInstanceOf(NotAssigned.class);
    }

    @Test
    @DisplayName("GIVEN an assigned WorkItemActivation WHEN its holder is read THEN it succeeds with the held lease's holder")
    public void heldBySucceeds_whenAssigned() {

        assertThat(assignedActivation().heldBy().getValue()).isEqualTo(WORKER);
    }

    @Test
    @DisplayName("GIVEN an unassigned WorkItemActivation WHEN its holder is read THEN it fails with NotAssigned")
    public void heldByFails_whenUnassigned() {

        Result<WorkerId> result = WorkItemActivation.unassigned(pendingWorkItem()).getValue().heldBy();

        assertThat(result.isFailure()).isTrue();
        assertThat(result.getError()).isInstanceOf(NotAssigned.class);
    }

    @Test
    @DisplayName("GIVEN an assigned WorkItemActivation WHEN its lease expiry is read THEN it succeeds with the held lease's expiry")
    public void leaseExpiresAtSucceeds_whenAssigned() {

        assertThat(assignedActivation().leaseExpiresAt().getValue()).isEqualTo(EXPIRES_AT);
    }

    @Test
    @DisplayName("GIVEN an unassigned WorkItemActivation WHEN its lease expiry is read THEN it fails with NotAssigned")
    public void leaseExpiresAtFails_whenUnassigned() {

        Result<Instant> result = WorkItemActivation.unassigned(pendingWorkItem()).getValue().leaseExpiresAt();

        assertThat(result.isFailure()).isTrue();
        assertThat(result.getError()).isInstanceOf(NotAssigned.class);
    }

    private static WorkItem pendingWorkItem() {

        return WorkItem.create(TYPE, TrustRelationshipRef.of(UUID.randomUUID()).getValue(), NOW).getValue();
    }

    private static WorkItemActivation assignedActivation() {

        WorkItem item = pendingWorkItem();
        Lease lease = Lease.granted(item.id(), LeaseGeneration.first(), WORKER, NOW, EXPIRES_AT).getValue();

        return WorkItemActivation.assigned(item, lease).getValue();
    }
}
