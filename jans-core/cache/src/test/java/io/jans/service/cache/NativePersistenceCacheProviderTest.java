/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.service.cache;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

import java.lang.reflect.Proxy;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;

import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import io.jans.orm.PersistenceEntryManager;
import io.jans.orm.exception.EntryPersistenceException;
import io.jans.orm.exception.operation.DuplicateEntryException;

public class NativePersistenceCacheProviderTest {

    private static final String BASE_DN = "o=jans";

    private final Map<String, NativePersistenceCacheEntity> store = new HashMap<>();
    private int persistCalls;

    @BeforeMethod
    public void setUp() {
        store.clear();
        persistCalls = 0;
    }

    @Test
    public void putIfAbsent_sqlFreshKey_insertsAndReturnsTrue() {
        NativePersistenceCacheProvider provider = provider("sql");

        assertTrue(provider.putIfAbsent(60, "key", "first"));

        assertEquals(provider.get("key"), "first");
    }

    @Test
    public void putIfAbsent_sqlDuplicateKey_returnsFalseAndKeepsFirstValue() {
        NativePersistenceCacheProvider provider = provider("sql");
        provider.putIfAbsent(60, "key", "first");

        assertFalse(provider.putIfAbsent(60, "key", "second"));

        assertEquals(provider.get("key"), "first");
    }

    @Test
    public void putIfAbsent_upsertBackendLiveKey_returnsFalseWithoutOverwriting() {
        NativePersistenceCacheProvider provider = provider("couchbase");
        assertTrue(provider.putIfAbsent(60, "key", "first"));

        assertFalse(provider.putIfAbsent(60, "key", "second"));

        assertEquals(provider.get("key"), "first");
        assertEquals(persistCalls, 1);
    }

    @Test
    public void putIfAbsent_upsertBackendExpiredKey_overwritesAndReturnsTrue() {
        NativePersistenceCacheProvider provider = provider("spanner");
        provider.putIfAbsent(60, "key", "first");
        store.values().forEach(entity -> entity.setExpirationDate(new Date(System.currentTimeMillis() - 1000)));

        assertTrue(provider.putIfAbsent(60, "key", "second"));

        assertEquals(provider.get("key"), "second");
    }

    private NativePersistenceCacheProvider provider(String persistenceType) {
        NativePersistenceConfiguration nativeConfiguration = new NativePersistenceConfiguration();
        nativeConfiguration.setBaseDn(BASE_DN);
        CacheConfiguration cacheConfiguration = new CacheConfiguration();
        cacheConfiguration.setNativePersistenceConfiguration(nativeConfiguration);

        NativePersistenceCacheProvider provider = new NativePersistenceCacheProvider();
        provider.configure(cacheConfiguration, entryManager(persistenceType));
        provider.create();
        return provider;
    }

    private PersistenceEntryManager entryManager(String persistenceType) {
        boolean upsert = !"sql".equals(persistenceType) && !"ldap".equals(persistenceType);
        return (PersistenceEntryManager) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {PersistenceEntryManager.class}, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "hasBranchesSupport":
                            return false;
                        case "getPersistenceType":
                            return persistenceType;
                        case "persist":
                            NativePersistenceCacheEntity entity = (NativePersistenceCacheEntity) args[0];
                            persistCalls++;
                            if (!upsert && store.containsKey(entity.getDn())) {
                                throw new EntryPersistenceException("Failed to persist entry",
                                        new DuplicateEntryException(entity.getDn()));
                            }
                            store.put(entity.getDn(), entity);
                            return null;
                        case "find":
                            return store.get((String) args[1]);
                        default:
                            throw new UnsupportedOperationException(method.getName());
                    }
                });
    }
}
