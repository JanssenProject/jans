/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.service.cache;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

public class InMemoryCacheProviderTest {

    private InMemoryCacheProvider provider;

    @BeforeMethod
    public void setUp() {
        provider = new InMemoryCacheProvider();
        provider.configure(new CacheConfiguration());
        provider.init();
        provider.create();
    }

    @Test
    public void putIfAbsent_emptyKey_storesAndReturnsTrue() {
        assertTrue(provider.putIfAbsent(60, "key", "first"));

        assertEquals(provider.get("key"), "first");
    }

    @Test
    public void putIfAbsent_existingKey_keepsFirstValueAndReturnsFalse() {
        provider.putIfAbsent(60, "key", "first");

        assertFalse(provider.putIfAbsent(60, "key", "second"));
        assertEquals(provider.get("key"), "first");
    }

    @Test
    public void putIfAbsent_afterRemove_storesAgain() {
        provider.putIfAbsent(60, "key", "first");
        provider.remove("key");

        assertTrue(provider.putIfAbsent(60, "key", "second"));
        assertEquals(provider.get("key"), "second");
    }

    @Test
    public void putIfAbsent_concurrentCallers_exactlyOneSucceeds() throws Exception {
        int callers = 16;
        ExecutorService executor = Executors.newFixedThreadPool(callers);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Boolean>> results = new ArrayList<>();
            for (int i = 0; i < callers; i++) {
                final String value = "value" + i;
                Callable<Boolean> call = () -> {
                    start.await();
                    return provider.putIfAbsent(60, "key", value);
                };
                results.add(executor.submit(call));
            }
            start.countDown();

            int stored = 0;
            for (Future<Boolean> result : results) {
                if (result.get()) {
                    stored++;
                }
            }
            assertEquals(stored, 1);
        } finally {
            executor.shutdownNow();
        }
    }
}
