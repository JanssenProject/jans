/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2020, Janssen Project
 */

package io.jans.service.cache;

import io.jans.orm.PersistenceEntryManager;
import io.jans.orm.PersistenceEntryManager.PERSITENCE_TYPES;
import io.jans.orm.exception.EntryPersistenceException;
import io.jans.orm.exception.operation.ConnectionException;
import io.jans.orm.exception.operation.DuplicateEntryException;
import io.jans.orm.exception.operation.EntryNotFoundException;
import io.jans.orm.model.base.SimpleBranch;
import io.jans.orm.search.filter.Filter;
import org.apache.commons.codec.digest.DigestUtils;
import org.apache.commons.lang3.SerializationUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.Serializable;
import java.sql.SQLException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTransientConnectionException;
import java.util.Calendar;
import java.util.Date;
import java.util.NoSuchElementException;

@ApplicationScoped
public class NativePersistenceCacheProvider extends AbstractCacheProvider<PersistenceEntryManager> {

    /**
     * SQLState values of a failed connection: class 08 = connection exception, class 28 = invalid
     * authorization (raised at login), class 53 = insufficient resources (for example too many
     * connections), and the PostgreSQL codes 57P01 = admin shutdown, 57P02 = crash shutdown,
     * 57P03 = cannot connect now. Other class 57 codes, such as the PostgreSQL 57014 (query canceled),
     * are not connection failures.
     * A new connection that cannot be opened arrives from jans-orm-sql as
     * SQLTransientConnectionException while the jans-orm-sql circuit breaker is enabled; these values
     * cover errors on established connections, and logins with the breaker disabled or through an older
     * jans-orm-sql.
     */
    private static final String[] CONNECTION_FAILURE_SQL_STATES = { "08", "28", "53", "57P01", "57P02", "57P03" };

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
            logAndRethrowConnectionFailure(e);
            // Any other failure is a miss: we call cache first which is empty and then fill it in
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
            logAndRethrowConnectionFailure(e);
            // Any other failure is a miss: we call cache first which is empty and then fill it in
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

        expirationInSeconds = expirationInSeconds > 0 ? expirationInSeconds : cacheConfiguration.getNativePersistenceConfiguration().getDefaultPutExpiration();

        putImpl(key, object, creationDate, expirationInSeconds);
    }

	private void putImpl(String key, Object object, Date creationDate, int expirationInSeconds) {
        Calendar expirationDate = Calendar.getInstance();
		expirationDate.setTime(creationDate);
		expirationDate.add(Calendar.SECOND, expirationInSeconds);

		
		String originalKey = key;

        key = hashKey(key);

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

        try {
        	if (attemptUpdateBeforeInsert) {
                entryManager.merge(entity);
        	} else {
				if (!skipRemoveBeforePut) {
					removeEntityIfExists(entity.getDn());
				}
				entryManager.persist(entity);
        	}
        } catch (EntryPersistenceException e) {
            // An outage must reach the caller: it is not retried as an insert and not logged as a failed put
            rethrowConnectionFailure(e);
            if (e.getCause() instanceof DuplicateEntryException) { // on duplicate, remove entry and try to persist again
                try {
                    removeEntityIfExists(entity.getDn());
                    entryManager.persist(entity);
                    return;
                } catch (Exception ex) {
                    rethrowConnectionFailure(ex);
                    log.error("Failed to retry put entry, key: " + originalKey + ", hashedKey: " + key + ", message: " + ex.getMessage(), ex);
                }
            }

			boolean isEntryMissing = ExceptionUtils.indexOfType(e, EntryNotFoundException.class) >= 0;
			if (attemptUpdateBeforeInsert && isEntryMissing) {
				try {
					entryManager.persist(entity);
					return;
				} catch (Exception ex) {
					rethrowConnectionFailure(ex);
					log.error("Failed to retry put entry, key: " + originalKey + ", hashedKey: " + key + ", message: " + ex.getMessage(), ex);
				}
			}

            log.error("Failed to put entry, key: " + originalKey + ", hashedKey: " + key + ", message: " + e.getMessage(), e);
        } catch (Exception e) {
            rethrowConnectionFailure(e);
        	log.error("Failed to put entry, key: " + originalKey + ", hashedKey: " + key + ", message: " + e.getMessage(), e); // log as trace since it is perfectly valid that entry is removed by timer for example
        }
	}

    /**
     * Returns whether an entry was removed. A database connection failure is rethrown as a
     * {@link ConnectionException} (SQL only); any other failure is ignored and the entry is treated as absent.
     */
    private boolean removeEntityIfExists(String dn) {
        try {
            if (entryManager.find(NativePersistenceCacheEntity.class, dn) != null) {
                entryManager.remove(dn, NativePersistenceCacheEntity.class);
                return true;
            }
        } catch (Exception e) {
            rethrowConnectionFailure(e);
            // Any other failure: treat the entry as absent
        }
        return false;
    }

    /**
     * If the failure is a SQL connection failure, logs it without the key, the exception message or a stack trace
     * and rethrows it; otherwise returns.
     */
    private void logAndRethrowConnectionFailure(Exception failure) {
        try {
            rethrowConnectionFailure(failure);
        } catch (ConnectionException ex) {
            log.warn("Failed to read cache entry, database unavailable, cause: {}",
                    ExceptionUtils.getRootCause(ex).getClass().getName());
            throw ex;
        }
    }

    /**
     * Connection failures to a SQL database are raised to the caller so that a database outage does
     * not look like a cache miss. Other persistence types and other failures
     * return normally; the calling method treats them as a miss or logs them.
     * A {@link ConnectionException} is rethrown as is, so it is never wrapped twice.
     */
    private void rethrowConnectionFailure(Exception failure) {
        if (!sqlPersistence) {
            return;
        }
        if (ExceptionUtils.getThrowableList(failure).stream()
                .anyMatch(NativePersistenceCacheProvider::isConnectionFailure)) {
            if (failure instanceof ConnectionException) {
                throw (ConnectionException) failure;
            }
            throw new ConnectionException("Native persistence cache database unavailable", failure);
        }
    }

    /**
     * A throwable is a connection failure when it is a connection-related exception type or an
     * SQLException with a SQLState listed in {@link #CONNECTION_FAILURE_SQL_STATES}.
     */
    private static boolean isConnectionFailure(Throwable throwable) {
        if (throwable instanceof ConnectionException || throwable instanceof SQLTransientConnectionException
                || throwable instanceof SQLNonTransientConnectionException
                || throwable instanceof SQLRecoverableException) {
            return true;
        }
        if (!(throwable instanceof SQLException)) {
            return false;
        }
        String sqlState = ((SQLException) throwable).getSQLState();
        if (sqlState != null) {
            return Strings.CS.startsWithAny(sqlState, CONNECTION_FAILURE_SQL_STATES);
        }
        // DBCP reports a pool that cannot lend a connection without a SQLState: the borrow timed out
        // or a new connection failed validation
        return throwable.getCause() instanceof NoSuchElementException;
    }

    private static boolean isExpired(Date expiredAt) {
        return expiredAt == null || expiredAt.before(new Date());
    }

    @Override
    public void remove(String key) {
        try {
            if (removeEntityIfExists(createDn(hashKey(key)))) {
                log.trace("Removed entity, key: " + key);
            }
        } catch (ConnectionException ex) {
            log.warn("Failed to remove cache entry, database unavailable, cause: {}",
                    ExceptionUtils.getRootCause(ex).getClass().getName());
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
