package io.jans.service.cache;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.apache.commons.lang3.SerializationUtils;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

public class ConditionalRemovalTest {

    @Test
    public void redisRetriesWhenOnlyLastAccessChanges() {
        AtomicReference<byte[]> current = new AtomicReference<>(SerializationUtils.serialize("secret:1"));
        AtomicInteger attempts = new AtomicInteger();
        assertTrue(AbstractRedisProvider.deleteUnchanged(new byte[]{1},
                value -> value.toString().startsWith("secret:"), key -> current.get(), (script, keys, args) -> {
                    if (attempts.incrementAndGet() == 1) {
                        current.set(SerializationUtils.serialize("secret:2"));
                        return 0L;
                    }
                    assertEquals(args[1], current.get());
                    return 1L;
                }));
        assertEquals(attempts.get(), 2);
    }

    @Test
    public void redisRechecksTheSecretBeforeRetrying() {
        AtomicReference<byte[]> current = new AtomicReference<>(SerializationUtils.serialize("old"));
        AtomicInteger attempts = new AtomicInteger();
        assertFalse(AbstractRedisProvider.deleteUnchanged(new byte[]{1}, "old"::equals,
                key -> current.get(), (script, keys, args) -> {
                    attempts.incrementAndGet();
                    current.set(SerializationUtils.serialize("new"));
                    return 0L;
                }));
        assertEquals(attempts.get(), 1);
    }

    @Test
    public void redisStopsOnPersistentContention() {
        AtomicInteger attempts = new AtomicInteger();
        assertFalse(AbstractRedisProvider.deleteUnchanged(new byte[]{1}, value -> true,
                key -> SerializationUtils.serialize(attempts.get()), (script, keys, args) -> {
                    attempts.incrementAndGet();
                    return 0L;
                }));
        assertEquals(attempts.get(), CacheProvider.MAX_CONDITIONAL_REMOVE_ATTEMPTS);
    }
}
