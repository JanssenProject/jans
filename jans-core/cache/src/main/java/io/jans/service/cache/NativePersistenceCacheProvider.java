/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2020, Janssen Project
 */

package io.jans.service.cache;

import java.util.function.Predicate;
import java.util.Optional;
import io.jans.orm.PersistenceEntryManager;
import io.jans.orm.PersistenceEntryManager.PERSITENCE_TYPES;
import io.jans.orm.exception.EntryPersistenceException;
import io.jans.orm.exception.operation.DuplicateEntryException;
import io.jans.orm.model.base.SimpleBranch;
import io.jans.orm.search.filter.Filter;
import org.apache.commons.codec.digest.DigestUtils;
import org.apache.commons.lang3.SerializationUtils;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.Serializable;
import java.util.Calendar;
import java.util.Date;

@ApplicationScoped
public class NativePersistenceCacheProvider extends AbstractCacheProvider<PersistenceEntryManager> {

    @Inject
    private Logger log;

    @Inject
    private CacheConfiguration cacheConfiguration;

    @Inject
    private PersistenceEntryManager entryManager;

    private String baseDn;

    private boolean sqlPersistence;

	private boolean deleteExpiredOnGetRequest;

	private boolean skipRemoveBeforePut;

	private boolean attemptUpdateBeforeInsert;

	private boolean insertRejectsDuplicate;

    @PostConstruct
    public void init() {
    }

    @Override
    public void create() {
        try {
            baseDn = cacheConfiguration.getNativePersistenceConfiguration().getBaseDn();
            deleteExpiredOnGetRequest = cacheConfiguration.getNativePersistenceConfiguration().isDeleteExpiredOnGetRequest();

            if (StringUtils.isBlank(baseDn)) {
                log.error("Failed to create NATIVE_PERSISTENCE cache provider. 'baseDn' in CacheConfiguration is not initialized. It has to be set by client application (e.g. oxAuth has to set it in ApplicationFactory.)");
                throw new RuntimeException("Failed to create NATIVE_PERSISTENCE cache provider. 'baseDn' in CacheConfiguration is not initialized. It has to be set by client application.");
            }

            String branchDn = String.format("ou=cache,%s", baseDn);
            if (entryManager.hasBranchesSupport(branchDn)) {
	            if (!entryManager.contains(branchDn, SimpleBranch.class)) {
	                SimpleBranch branch = new SimpleBranch();
	                branch.setOrganizationalUnitName("cache");
	                branch.setDn(branchDn);
	
	                entryManager.persist(branch);
	            }
            }

            baseDn = branchDn;
            cacheConfiguration.getNativePersistenceConfiguration().setBaseDn(baseDn);

            String persistenceType = entryManager.getPersistenceType(baseDn);
            sqlPersistence = PERSITENCE_TYPES.sql.name().equals(persistenceType);
            skipRemoveBeforePut = PERSITENCE_TYPES.couchbase.name().equals(persistenceType);
            insertRejectsDuplicate = sqlPersistence || PERSITENCE_TYPES.ldap.name().equals(persistenceType);
            attemptUpdateBeforeInsert = sqlPersistence
                    && !cacheConfiguration.getNativePersistenceConfiguration().isDisableAttemptUpdateBeforeInsert();

            log.info("Created NATIVE_PERSISTENCE cache provider. `baseDn`: " + baseDn);
        } catch (Exception e) {
            log.error("Failed to create NATIVE_PERSISTENCE cache provider.", e);
            throw new RuntimeException("Failed to create NATIVE_PERSISTENCE cache provider.", e);
        }
    }

	public void configure(CacheConfiguration cacheConfiguration, PersistenceEntryManager entryManager) {
		this.log = LoggerFactory.getLogger(NativePersistenceCacheProvider.class);
		this.cacheConfiguration = cacheConfiguration;
		this.entryManager = entryManager;
	}

    @Override
    public void destroy() {
    }

    @Override
    public PersistenceEntryManager getDelegate() {
        return entryManager;
    }

	@Override
	public boolean hasKey(String key) {
        try {
            key = hashKey(key);
            NativePersistenceCacheEntity entity = entryManager.find(NativePersistenceCacheEntity.class, createDn(key));
            if (entity == null) {
                return false;
            }
            return !(isExpired(entity.getExpirationDate()) && entity.isDeletable());
        } catch (Exception e) {
            // ignore, we call cache first which is empty and then fill it in
            // log.trace("No entry with key: " + originalKey + ", message: " + e.getMessage() + ", hashedKey: " + key);
        }

        return false;
	}

    @Override
    public Object get(String key) {
        try {
            key = hashKey(key);
            NativePersistenceCacheEntity entity = entryManager.find(NativePersistenceCacheEntity.class, createDn(key));
            if (entity != null) {
                if (isExpired(entity.getExpirationDate()) && entity.isDeletable()) {
                    log.trace("Cache entity exists but expired, return null, expirationDate:" + entity.getExpirationDate() + ", key: " + key);
                    if (deleteExpiredOnGetRequest && !skipRemoveBeforePut) {
                    	remove(key);
                    }
                    return null;
                }
                // An older node can write dat after a newer node has written datBin.
                byte[] data = entity.getLegacyData() != null ? entity.getLegacyData() : entity.getData();
                return data == null ? null : deserialize(data);
            }
        } catch (Exception e) {
            // ignore, we call cache first which is empty and then fill it in
            // log.trace("No entry with key: " + originalKey + ", message: " + e.getMessage() + ", hashedKey: " + key);
        }
        return null;
    }

    private String createDn(String key) {
        return String.format("uuid=%s,%s", key, baseDn);
    }

    public static String hashKey(String key) {
        return DigestUtils.sha256Hex(key);
    }

    @Override
    public void put(int expirationInSeconds, String key, Object object) {
        Date creationDate = new Date();

        putImpl(key, object, creationDate, expirationInSeconds, false);
    }

    @Override
    public boolean isAbsent(String key) {
        return entryManager.isEntryAbsent(NativePersistenceCacheEntity.class, createDn(hashKey(key)));
    }

    @Override
    public Optional<Boolean> removeIf(String key, Predicate<Object> matches) {
        return entryManager.removeIf(createDn(hashKey(key)), NativePersistenceCacheEntity.class, entity -> {
            byte[] data = entity.getLegacyData() != null ? entity.getLegacyData() : entity.getData();
            return data != null && matches.test(deserialize(data));
        });
    }

    @Override
    public boolean replace(int expirationInSeconds, String key, Object object) {
        putImpl(key, object, new Date(), expirationInSeconds, true);
        return true;
    }

    /**
     * On SQL and LDAP the insert relies on the unique DN to reject a second writer, so the check and the write are
     * atomic across nodes. An expired entry that the cleanup timer has not removed yet still blocks the key.
     * <p>
     * Couchbase and Spanner insert by upsert, which overwrites an existing entry. On those backends a live entry is
     * looked up first, so a repeated key is rejected, but two concurrent writers of the same key can both succeed.
     */
    @Override
    public boolean putIfAbsent(int expirationInSeconds, String key, Object object) {
        expirationInSeconds = expirationInSeconds > 0 ? expirationInSeconds : cacheConfiguration.getNativePersistenceConfiguration().getDefaultPutExpiration();

        if (!insertRejectsDuplicate && get(key) != null) {
            return false;
        }

        NativePersistenceCacheEntity entity = buildEntity(hashKey(key), object, new Date(), expirationInSeconds);
        try {
            entryManager.persist(entity);
            return true;
        } catch (EntryPersistenceException e) {
            if (!(e.getCause() instanceof DuplicateEntryException)) {
                log.error("Failed to put entry if absent, key: " + key + ", message: " + e.getMessage(), e);
            }
        } catch (Exception e) {
            log.error("Failed to put entry if absent, key: " + key + ", message: " + e.getMessage(), e);
        }
        return false;
    }

    private void putImpl(String key, Object object, Date creationDate, int expirationInSeconds, boolean updateOnly) {
        if (expirationInSeconds <= 0) {
            expirationInSeconds = cacheConfiguration.getNativePersistenceConfiguration().getDefaultPutExpiration();
        }
		String originalKey = key;

        key = hashKey(key);

        NativePersistenceCacheEntity entity = buildEntity(key, object, creationDate, expirationInSeconds);

        if (updateOnly) {
            entryManager.merge(entity);
            return;
        }

        try {
        	if (attemptUpdateBeforeInsert) {
                entryManager.merge(entity);
        	} else {
				if (!skipRemoveBeforePut) {
					silentlyRemoveEntityIfExists(entity.getDn());
				}
				entryManager.persist(entity);
        	}
        } catch (EntryPersistenceException e) {
            if (e.getCause() instanceof DuplicateEntryException) { // on duplicate, remove entry and try to persist again
                try {
                    silentlyRemoveEntityIfExists(entity.getDn());
                    entryManager.persist(entity);
                    return;
                } catch (Exception ex) {
                    log.error("Failed to retry put entry, key: " + originalKey + ", hashedKey: " + key + ", message: " + ex.getMessage(), ex);
                }
            }

			if (attemptUpdateBeforeInsert) {
				try {
					entryManager.persist(entity);
					return;
				} catch (Exception ex) {
					log.error("Failed to retry put entry, key: " + originalKey + ", hashedKey: " + key + ", message: " + ex.getMessage(), ex);
				}
			}

            log.error("Failed to put entry, key: " + originalKey + ", hashedKey: " + key + ", message: " + e.getMessage(), e);
        } catch (Exception e) {
        	log.error("Failed to put entry, key: " + originalKey + ", hashedKey: " + key + ", message: " + e.getMessage(), e); // log as trace since it is perfectly valid that entry is removed by timer for example
        }
	}

    private NativePersistenceCacheEntity buildEntity(String key, Object object, Date creationDate, int expirationInSeconds) {
        Calendar expirationDate = Calendar.getInstance();
        expirationDate.setTime(creationDate);
        expirationDate.add(Calendar.SECOND, expirationInSeconds);

        NativePersistenceCacheEntity entity = new NativePersistenceCacheEntity();
        entity.setTtl(expirationInSeconds);
        byte[] data = serialize(object);
        if (sqlPersistence) {
            entity.setData(data);
        } else {
            entity.setLegacyData(data);
        }
        entity.setId(key);
        entity.setDn(createDn(key));
        entity.setCreationDate(creationDate);
        entity.setExpirationDate(expirationDate.getTime());
        entity.setDeletable(true);
        return entity;
    }

    private boolean silentlyRemoveEntityIfExists(String dn) {
        try {
            if (entryManager.find(NativePersistenceCacheEntity.class, dn) != null) {
                entryManager.remove(dn, NativePersistenceCacheEntity.class);
                return true;
            }
        } catch (Exception e) {
            // ignore
        }
        return false;
    }

    private static boolean isExpired(Date expiredAt) {
        return expiredAt == null || expiredAt.before(new Date());
    }

    @Override
    public void remove(String key) {
        if (silentlyRemoveEntityIfExists(createDn(hashKey(key)))) {
            log.trace("Removed entity, key: " + key);
        }
    }

    @Override
    public void clear() {
        // TODO: Implement all specific application objects removal
    }

    private Object deserialize(byte[] data) {
        try {
            return SerializationUtils.deserialize(data);
        } catch (Exception e) {
            log.error("Failed to deserialize cache entity", e);
            return null;
        }
    }

    private byte[] serialize(Object object) {
        try {
            return SerializationUtils.serialize((Serializable) object);
        } catch (Exception e) {
            log.error("Failed to serialize cache entity", e);
            return null;
        }
    }

    @Override
    public void cleanup(final Date now) {
    	NativePersistenceConfiguration nativePersistenceConfiguration = cacheConfiguration.getNativePersistenceConfiguration();
		if (!entryManager.hasExpirationSupport(nativePersistenceConfiguration.getBaseDn())) {
			cleanup(now, cacheConfiguration.getNativePersistenceConfiguration().getDefaultCleanupBatchSize());
		}
    }

    public void cleanup(final Date now, int batchSize) {
        log.debug("Start NATIVE_PERSISTENCE clean up");
        try {
            Filter filter = Filter.createANDFilter(
                    Filter.createEqualityFilter("del", true),
                    Filter.createLessOrEqualFilter("exp", entryManager.encodeTime(baseDn, now)));
            final int removedCount = entryManager.remove(baseDn, NativePersistenceCacheEntity.class, filter, batchSize);

            log.debug("End NATIVE_PERSISTENCE clean up, items removed: " + removedCount);
        } catch (Exception e) {
            log.error("Failed to perform clean up.", e);
        }

    }

    @Override
    public CacheProviderType getProviderType() {
        return CacheProviderType.NATIVE_PERSISTENCE;
    }

    /* required for tests */
    public void setEntryManager(PersistenceEntryManager entryManager) {
        this.entryManager = entryManager;
    }

    /* required for tests */
    public void setBaseDn(String baseDn) {
        this.baseDn = baseDn;
    }

    /* required for tests */
    public void setCacheConfiguration(CacheConfiguration cacheConfiguration) {
        this.cacheConfiguration = cacheConfiguration;
    }

    @Override
    public CacheConfiguration getCacheConfiguration() {
        return cacheConfiguration;
    }
}
