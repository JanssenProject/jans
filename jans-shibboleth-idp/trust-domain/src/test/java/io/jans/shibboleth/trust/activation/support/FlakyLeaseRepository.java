package io.jans.shibboleth.trust.activation.support;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import io.jans.shibboleth.trust.activation.lease.Lease;
import io.jans.shibboleth.trust.activation.model.WorkItemId;
import io.jans.shibboleth.trust.activation.repository.LeaseRepository;
import io.jans.kernel.Result;

public final class FlakyLeaseRepository implements LeaseRepository {

    private static final String CREATE = "create";
    private static final String FIND_BY_WORK_ITEM = "findByWorkItem";
    private static final String RENEW = "renew";
    private static final String DELETE = "delete";

    private final LeaseRepository delegate;
    private final Map<String, Integer> failures = new HashMap<>();

    public FlakyLeaseRepository() {
        this(new FakeLeaseRepository());
    }

    public FlakyLeaseRepository(LeaseRepository delegate) {
        this.delegate = delegate;
    }

    public FlakyLeaseRepository failNextCreate() {
        return failNext(CREATE, 1);
    }

    public FlakyLeaseRepository failNextFindByWorkItem() {
        return failNext(FIND_BY_WORK_ITEM, 1);
    }

    public FlakyLeaseRepository failNextRenew() {
        return failNext(RENEW, 1);
    }

    public FlakyLeaseRepository failNextDelete() {
        return failNext(DELETE, 1);
    }

    private FlakyLeaseRepository failNext(String operation, int count) {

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
    public Result<Lease> create(Lease lease) {

        if (trips(CREATE)) {
            return Result.failure(TestStorageError.instance());
        }

        return delegate.create(lease);
    }

    @Override
    public Result<List<Lease>> findByWorkItem(WorkItemId workItemId) {

        if (trips(FIND_BY_WORK_ITEM)) {
            return Result.failure(TestStorageError.instance());
        }

        return delegate.findByWorkItem(workItemId);
    }

    @Override
    public Result<Lease> renew(Lease lease) {

        if (trips(RENEW)) {
            return Result.failure(TestStorageError.instance());
        }

        return delegate.renew(lease);
    }

    @Override
    public Result<Void> delete(Lease lease) {

        if (trips(DELETE)) {
            return Result.failure(TestStorageError.instance());
        }

        return delegate.delete(lease);
    }
}
