package io.jans.shibboleth.trust.activation.support;

import java.time.Instant;
import java.util.UUID;

import io.jans.shibboleth.trust.activation.error.LeaseNotPresent;
import io.jans.shibboleth.trust.activation.error.LeaseSuperseded;
import io.jans.shibboleth.trust.activation.error.NotLeaseHolder;
import io.jans.shibboleth.trust.activation.lease.Lease;
import io.jans.shibboleth.trust.activation.lease.LeaseGeneration;
import io.jans.shibboleth.trust.activation.model.WorkItemId;
import io.jans.shibboleth.trust.activation.workers.WorkerId;
import io.jans.kernel.Result;
import io.jans.shibboleth.trust.shared.Origin;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("LeaseRepository — conditional renew contract")
public class LeaseRepositoryContractTests {

    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private static final Instant EXPIRES = NOW.plusSeconds(30);
    private static final WorkerId WORKER_A = WorkerId.of(Origin.of("a@host")).getValue();
    private static final WorkerId WORKER_B = WorkerId.of(Origin.of("b@host")).getValue();

    private static WorkItemId anItem() {

        return WorkItemId.of(UUID.randomUUID()).getValue();
    }

    private static Lease granted(WorkItemId item, LeaseGeneration generation, WorkerId holder, Instant expiresAt) {

        return Lease.granted(item, generation, holder, NOW, expiresAt).getValue();
    }

    @Test
    @DisplayName("GIVEN the lease being renewed is still the current generation WHEN it is renewed THEN the renewal succeeds")
    public void renews_whenStillCurrentGeneration() {

        FakeLeaseRepository leases = new FakeLeaseRepository();
        WorkItemId item = anItem();
        assertThat(leases.create(granted(item, LeaseGeneration.first(), WORKER_A, EXPIRES)).isSuccess()).isTrue();

        Lease renewal = granted(item, LeaseGeneration.first(), WORKER_A, EXPIRES)
            .renew(EXPIRES.plusSeconds(30)).getValue();

        Result<Lease> result = leases.renew(renewal);

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getValue().expiresAt()).isEqualTo(EXPIRES.plusSeconds(30));
    }

    @Test
    @DisplayName("GIVEN a later generation already exists for the same work item WHEN the superseded generation is renewed THEN it fails with LeaseSuperseded and the old row is not extended")
    public void rejectsRenewal_whenSupersededGeneration() {

        FakeLeaseRepository leases = new FakeLeaseRepository();
        WorkItemId item = anItem();
        assertThat(leases.create(granted(item, LeaseGeneration.first(), WORKER_A, EXPIRES)).isSuccess()).isTrue();
        assertThat(leases.create(granted(item, LeaseGeneration.of(2), WORKER_B, EXPIRES.plusSeconds(30))).isSuccess()).isTrue();

        Result<Lease> result = leases.renew(granted(item, LeaseGeneration.first(), WORKER_A, EXPIRES.plusSeconds(30)));

        assertThat(result.isFailure()).isTrue();
        assertThat(result.getError()).isInstanceOf(LeaseSuperseded.class);

        Lease stale = leases.findByWorkItem(item).getValue().stream()
            .filter(l -> l.generation().equals(LeaseGeneration.first()))
            .findFirst().orElseThrow();

        assertThat(stale.expiresAt()).isEqualTo(EXPIRES);
    }

    @Test
    @DisplayName("GIVEN no lease exists for the identity WHEN it is renewed THEN it fails with LeaseNotPresent")
    public void fails_whenLeaseAbsent() {

        FakeLeaseRepository leases = new FakeLeaseRepository();
        WorkItemId item = anItem();

        Result<Lease> result = leases.renew(granted(item, LeaseGeneration.first(), WORKER_A, EXPIRES));

        assertThat(result.isFailure()).isTrue();
        assertThat(result.getError()).isInstanceOf(LeaseNotPresent.class);
    }

    @Test
    @DisplayName("GIVEN the stored lease is held by a different worker WHEN a renewal names another holder THEN it fails with NotLeaseHolder")
    public void rejectsRenewal_whenHolderMismatch() {

        FakeLeaseRepository leases = new FakeLeaseRepository();
        WorkItemId item = anItem();
        assertThat(leases.create(granted(item, LeaseGeneration.first(), WORKER_A, EXPIRES)).isSuccess()).isTrue();

        Result<Lease> result = leases.renew(granted(item, LeaseGeneration.first(), WORKER_B, EXPIRES.plusSeconds(30)));

        assertThat(result.isFailure()).isTrue();
        assertThat(result.getError()).isInstanceOf(NotLeaseHolder.class);
    }

    @Test
    @DisplayName("GIVEN the observed lease still matches the stored row WHEN it is deleted THEN the row is removed")
    public void deletes_whenObservedRowUnchanged() {

        FakeLeaseRepository leases = new FakeLeaseRepository();
        WorkItemId item = anItem();
        Lease lease = granted(item, LeaseGeneration.first(), WORKER_A, EXPIRES);
        assertThat(leases.create(lease).isSuccess()).isTrue();

        assertThat(leases.delete(lease).isSuccess()).isTrue();
        assertThat(leases.findByWorkItem(item).getValue()).isEmpty();
    }

    @Test
    @DisplayName("GIVEN the lease was renewed after it was observed WHEN the original is deleted THEN the renewal is preserved")
    public void deleteIsNoOp_whenLeaseRenewedAfterObservation() {

        FakeLeaseRepository leases = new FakeLeaseRepository();
        WorkItemId item = anItem();
        Lease original = granted(item, LeaseGeneration.first(), WORKER_A, EXPIRES);
        assertThat(leases.create(original).isSuccess()).isTrue();

        Lease renewed = original.renew(EXPIRES.plusSeconds(30)).getValue();
        assertThat(leases.renew(renewed).isSuccess()).isTrue();

        assertThat(leases.delete(original).isSuccess()).isTrue();

        Lease remaining = leases.findByWorkItem(item).getValue().get(0);

        assertThat(remaining.expiresAt()).isEqualTo(EXPIRES.plusSeconds(30));
    }

    @Test
    @DisplayName("GIVEN no lease exists for the identity WHEN it is deleted THEN the delete is an idempotent success")
    public void deleteIsIdempotent_whenLeaseAbsent() {

        FakeLeaseRepository leases = new FakeLeaseRepository();
        WorkItemId item = anItem();

        assertThat(leases.delete(granted(item, LeaseGeneration.first(), WORKER_A, EXPIRES)).isSuccess()).isTrue();
    }
}
