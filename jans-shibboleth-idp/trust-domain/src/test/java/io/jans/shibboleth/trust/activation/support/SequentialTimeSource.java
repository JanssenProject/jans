package io.jans.shibboleth.trust.activation.support;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;

import io.jans.shibboleth.trust.activation.coordination.TimeSource;

public final class SequentialTimeSource implements TimeSource {

    private final Deque<Instant> values;
    private Instant last;

    public SequentialTimeSource(Instant first, Instant... rest) {

        this.values = new ArrayDeque<>();
        this.values.addLast(first);
        this.last = first;

        for (Instant value : rest) {
            this.values.addLast(value);
        }
    }

    @Override
    public Instant now() {

        if (!values.isEmpty()) {
            last = values.pollFirst();
        }

        return last;
    }
}
