/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.server.attestation;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertTrue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import io.jans.as.model.attestation.AttestationPurpose;

public class KeyGenerationServiceTest {

    private AttestationTestFixture f;
    private KeyGenerationService service;

    @BeforeMethod
    public void setUp() {
        f = new AttestationTestFixture();
        service = f.keyGenerationService;
    }

    @Test
    public void next_firstAllocationIsOneAndThenStrictlyIncreasing() {
        assertEquals(service.next("jkt-a"), 1L);
        assertEquals(service.next("jkt-a"), 2L);
        assertEquals(service.next("jkt-a"), 3L);
    }

    @Test
    public void next_isIndependentPerKey() {
        service.next("jkt-a");
        service.next("jkt-a");

        assertEquals(service.next("jkt-b"), 1L);
    }

    @Test
    public void next_concurrentAllocations_areUniqueAndGapFree() throws Exception {
        int threads = 10;
        int perThread = 20;
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        try {
            List<Future<List<Long>>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(executor.submit(() -> {
                    start.await(5, TimeUnit.SECONDS);
                    List<Long> values = new ArrayList<>();
                    for (int j = 0; j < perThread; j++) {
                        values.add(service.next("jkt-race"));
                    }
                    return values;
                }));
            }
            start.countDown();

            Set<Long> all = new HashSet<>();
            for (Future<List<Long>> future : futures) {
                all.addAll(future.get(30, TimeUnit.SECONDS));
            }
            assertEquals(all.size(), threads * perThread);
            for (long g = 1; g <= threads * perThread; g++) {
                assertTrue(all.contains(g), "missing generation " + g);
            }
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void recoverHighestGeneration_usesChallengesAssessmentsAndStates() {
        f.challengeService.create("jkt-r", null, AttestationPurpose.ENROLL, 41);
        f.seedKeyState("client", "jkt-r", "affirming", 57);

        assertEquals(service.recoverHighestGeneration("jkt-r"), 57L);
        assertEquals(service.next("jkt-r"), 58L);
    }
}
