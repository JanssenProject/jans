package io.jans.service.cache;

import io.jans.orm.PersistenceEntryManager;
import io.jans.orm.exception.EntryPersistenceException;
import io.jans.orm.exception.operation.MissingEntrySearchException;
import io.jans.orm.exception.operation.SearchException;
import org.testng.annotations.Test;

import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicReference;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertSame;
import static org.testng.Assert.expectThrows;
import static org.testng.Assert.assertTrue;

public class NativePersistenceCacheProviderTest {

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
}
