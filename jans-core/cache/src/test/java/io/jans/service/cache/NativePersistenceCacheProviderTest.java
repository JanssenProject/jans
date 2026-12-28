package io.jans.service.cache;

import io.jans.orm.PersistenceEntryManager;
import org.testng.annotations.Test;

import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicReference;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertTrue;

public class NativePersistenceCacheProviderTest {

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
