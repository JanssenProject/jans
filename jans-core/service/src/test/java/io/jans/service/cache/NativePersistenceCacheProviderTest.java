/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.service.cache;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;

import java.util.Date;

import org.apache.commons.lang3.SerializationUtils;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import io.jans.orm.PersistenceEntryManager.PERSITENCE_TYPES;
import io.jans.service.test.orm.InMemoryEntryManager;

public class NativePersistenceCacheProviderTest {

    @DataProvider
    public Object[][] persistenceTypes() {
        return new Object[][] {
                { PERSITENCE_TYPES.sql, false },
                { PERSITENCE_TYPES.sql, true },
                { PERSITENCE_TYPES.ldap, false },
                { PERSITENCE_TYPES.couchbase, false },
                { PERSITENCE_TYPES.spanner, false }
        };
    }

    @Test(dataProvider = "persistenceTypes")
    public void writesToTheFieldForTheConfiguredBackend(PERSITENCE_TYPES type, boolean disableUpdateBeforeInsert) {
        InMemoryEntryManager store = new InMemoryEntryManager(type.name());
        NativePersistenceConfiguration nativeConfig = new NativePersistenceConfiguration();
        nativeConfig.setBaseDn("o=jans");
        nativeConfig.setDisableAttemptUpdateBeforeInsert(disableUpdateBeforeInsert);
        CacheConfiguration cacheConfig = new CacheConfiguration();
        cacheConfig.setNativePersistenceConfiguration(nativeConfig);
        NativePersistenceCacheProvider provider = new NativePersistenceCacheProvider();
        provider.configure(cacheConfig, store.getEntryManager());
        provider.create();

        String key = "test-key";
        String dn = "uuid=" + NativePersistenceCacheProvider.hashKey(key) + "," + nativeConfig.getBaseDn();
        NativePersistenceCacheEntity existing = new NativePersistenceCacheEntity();
        existing.setDn(dn);
        existing.setExpirationDate(new Date(System.currentTimeMillis() + 60_000L));
        existing.setLegacyData(SerializationUtils.serialize("existing value"));
        store.put(existing);
        assertEquals(provider.get(key), "existing value");

        provider.put(60, key, "new value");
        NativePersistenceCacheEntity stored = store.get(dn, NativePersistenceCacheEntity.class);
        assertNotNull(stored);
        if (type == PERSITENCE_TYPES.sql) {
            assertNotNull(stored.getData());
            assertNull(stored.getLegacyData());
        } else {
            assertNotNull(stored.getLegacyData());
            assertNull(stored.getData());
        }
        assertEquals(provider.get(key), "new value");
    }
}
