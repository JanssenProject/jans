/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2020, Janssen Project
 */

package io.jans.service.cache;

import java.util.function.Predicate;
import java.util.Optional;
import java.util.Date;

public abstract class CacheProvider<T> implements CacheInterface {

    static final int MAX_CONDITIONAL_REMOVE_ATTEMPTS = 3;

    /**
     * @return - the cache the cache provider delegates to
     */
    public abstract T getDelegate();

    /*
     * Method to check if there is key in cache 
     */
    public abstract boolean hasKey(String key);

    /**
     * Fetches an object for the given key from the cache and returns it if found.
     * Only the specified cache region will be searched.
     *
     * @param key - a key to identify the object.
     * @return - the object if found or null if not
     */
    public abstract Object get(String key);

    /** Return true only on a confirmed miss. Providers must propagate read errors. */
    public boolean isAbsent(String key) {
        return get(key) == null;
    }

    /** Empty when this backend cannot test and remove a single entry atomically. */
    public Optional<Boolean> removeIf(String key, Predicate<Object> matches) {
        return Optional.empty();
    }

    public abstract boolean replace(int expirationInSeconds, String key, Object object);

    public abstract void put(int expirationInSeconds, String key, Object object);

    /**
     * Stores the object only when the key holds no live entry.
     * <p>
     * Providers backed by a shared store override this with an atomic operation. This default is atomic only
     * inside one JVM.
     *
     * @return true when this call stored the object, false when the key already held an entry
     */
    public synchronized boolean putIfAbsent(int expirationInSeconds, String key, Object object) {
        if (get(key) != null) {
            return false;
        }
        put(expirationInSeconds, key, object);
        return true;
    }

    /**
     * Removes an object from the cache. The object is removed from the specified
     * cache region under the given key.

     * @param key - a key to identify the object
     */
    public abstract void remove(String key);

    /**
     * Removes all objects from cache
     */
    public abstract void clear();

    /**
     * Clean objects from cache regions till specified date
     */
    public abstract void cleanup(final Date now);
	
	public abstract CacheProviderType getProviderType();

    public abstract CacheConfiguration getCacheConfiguration();

}
