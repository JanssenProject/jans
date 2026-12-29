/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.service.cache;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.testng.Assert.assertSame;
import static org.testng.Assert.expectThrows;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

import java.lang.reflect.Proxy;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import io.jans.orm.PersistenceEntryManager;
import io.jans.orm.exception.EntryPersistenceException;
import io.jans.orm.exception.operation.DuplicateEntryException;
import io.jans.orm.exception.operation.MissingEntrySearchException;
import io.jans.orm.exception.operation.SearchException;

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
    public void verifiesAbsenceWithoutSwallowingStorageFailures() {
        PersistenceEntryManager manager = mock(PersistenceEntryManager.class);
        NativePersistenceCacheProvider provider = new NativePersistenceCacheProvider();
        provider.configure(new CacheConfiguration(), manager);
        when(manager.isEntryAbsent(eq(NativePersistenceCacheEntity.class), anyString())).thenCallRealMethod();
        EntryPersistenceException failure = new EntryPersistenceException(new SearchException("read failed"));
        when(manager.find(eq(NativePersistenceCacheEntity.class), anyString()))
                .thenReturn(new NativePersistenceCacheEntity())
                .thenReturn(null)
                .thenThrow(new EntryPersistenceException(new MissingEntrySearchException("no row")))
                .thenThrow(failure);

        assertFalse(provider.isAbsent("session"));
        assertTrue(provider.isAbsent("session"));
        assertTrue(provider.isAbsent("session"));
        assertSame(expectThrows(EntryPersistenceException.class, () -> provider.isAbsent("session")), failure);
    }

    @Test
    public void replaceUsesConfiguredExpirationForNonPositiveTtl() {
        NativePersistenceConfiguration settings = new NativePersistenceConfiguration();
        settings.setDefaultPutExpiration(137);
        CacheConfiguration configuration = new CacheConfiguration();
        configuration.setNativePersistenceConfiguration(settings);
        AtomicReference<NativePersistenceCacheEntity> saved = new AtomicReference<>();
        PersistenceEntryManager manager = (PersistenceEntryManager) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{PersistenceEntryManager.class}, (proxy, method, args) -> {
                    assertEquals(method.getName(), "merge");
                    saved.set((NativePersistenceCacheEntity) args[0]);
                    return null;
                });
        NativePersistenceCacheProvider provider = new NativePersistenceCacheProvider();
        provider.configure(configuration, manager);
        for (int ttl : new int[]{-1, 0, 25}) {
            saved.set(null);
            assertTrue(provider.replace(ttl, "session", "value"));
            int expected = ttl > 0 ? ttl : 137;
            assertEquals(saved.get().getTtl().intValue(), expected);
            assertEquals(saved.get().getExpirationDate().getTime() - saved.get().getCreationDate().getTime(),
                    expected * 1000L);
        }
    }

    @Test
    public void replaceSqlOnlyUpdatesLiveRows() {
        NativePersistenceCacheProvider provider = provider("sql");
        assertFalse(provider.replace(60, "key", "missing"));
        provider.putIfAbsent(60, "key", "first");
        assertTrue(provider.replace(60, "key", "second"));
        assertEquals(provider.get("key"), "second");

        NativePersistenceCacheEntity row = store.values().iterator().next();
        row.setExpirationDate(new Date(0));
        assertFalse(provider.replace(60, "key", "expired"));
        assertSame(store.get(row.getDn()), row);
        assertEquals(persistCalls, 1);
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
                        case "mergeIfUnexpired":
                            assertEquals(args[1], "exp");
                            NativePersistenceCacheEntity replacement = (NativePersistenceCacheEntity) args[0];
                            NativePersistenceCacheEntity current = store.get(replacement.getDn());
                            if (current == null || !current.getExpirationDate().after(new Date())) {
                                return false;
                            }
                            store.put(replacement.getDn(), replacement);
                            return true;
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
