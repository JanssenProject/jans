package io.jans.shibboleth.trust.activation.support;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.jans.shibboleth.trust.activation.error.LeaseAlreadyHeld;
import io.jans.shibboleth.trust.activation.error.LeaseNotPresent;
import io.jans.shibboleth.trust.activation.error.LeaseSuperseded;
import io.jans.shibboleth.trust.activation.error.NotLeaseHolder;
import io.jans.shibboleth.trust.activation.lease.Lease;
import io.jans.shibboleth.trust.activation.model.WorkItemId;
import io.jans.shibboleth.trust.activation.repository.LeaseRepository;
import io.jans.kernel.Result;

/**
 * In-memory {@link LeaseRepository} for domain tests. Its {@code create} keys on {@code (workItemId,
 * generation)} — the same tuple the persistence adapter folds into a deterministic id — so a second create
 * for that tuple collides exactly as a duplicate primary key would, exercising the lock without a database.
 */
public final class FakeLeaseRepository implements LeaseRepository {

    private final Map<String, Lease> leasesByIdentity = new LinkedHashMap<>();

    @Override
    public Result<Lease> create(Lease lease) {

        String key = identity(lease.workItemId(), lease.generation().getValue());

        if (leasesByIdentity.containsKey(key)) {

            return Result.failure(LeaseAlreadyHeld.instance());
        }

        leasesByIdentity.put(key, lease);

        return Result.success(lease);
    }

    @Override
    public Result<List<Lease>> findByWorkItem(WorkItemId workItemId) {

        List<Lease> found = new ArrayList<>();

        for (Lease lease : leasesByIdentity.values()) {

            if (lease.workItemId().equals(workItemId)) {

                found.add(lease);
            }
        }

        return Result.success(found);
    }

    @Override
    public Result<Lease> renew(Lease lease) {

        String key = identity(lease.workItemId(), lease.generation().getValue());

        Lease stored = leasesByIdentity.get(key);

        if (stored == null) {

            return Result.failure(LeaseNotPresent.instance());
        }

        for (Lease other : leasesByIdentity.values()) {

            if (other.workItemId().equals(lease.workItemId())
                && other.generation().isAfter(lease.generation())) {

                return Result.failure(LeaseSuperseded.instance());
            }
        }

        if (!stored.isHeldBy(lease.holder())) {

            return Result.failure(NotLeaseHolder.instance());
        }

        leasesByIdentity.put(key, lease);

        return Result.success(lease);
    }

    @Override
    public Result<Void> delete(Lease lease) {

        String key = identity(lease.workItemId(), lease.generation().getValue());

        Lease stored = leasesByIdentity.get(key);

        if (stored != null && stored.expiresAt().equals(lease.expiresAt())) {

            leasesByIdentity.remove(key);
        }

        return Result.success(null);
    }

    private static String identity(WorkItemId workItemId, int generation) {

        return workItemId.value() + ":" + generation;
    }
}
