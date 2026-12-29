/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2020, Janssen Project
 */

package io.jans.service.cache;

import java.util.function.Predicate;
import redis.clients.jedis.HostAndPort;
import redis.clients.jedis.JedisPoolConfig;

/**
 * @author yuriyz
 */
public abstract class AbstractRedisProvider {

	protected CacheConfiguration cacheConfiguration;
	protected RedisConfiguration redisConfiguration;

	public AbstractRedisProvider(CacheConfiguration cacheConfiguration) {
		this.cacheConfiguration = cacheConfiguration;
		this.redisConfiguration = cacheConfiguration.getRedisConfiguration();
        HostAndPort.setLocalhost("127.0.0.1");
	}

	public JedisPoolConfig createPoolConfig() {
        JedisPoolConfig poolConfig = new JedisPoolConfig();
        poolConfig.setMaxTotal(redisConfiguration.getMaxTotalConnections());
        poolConfig.setMaxIdle(redisConfiguration.getMaxIdleConnections());
        poolConfig.setMinIdle(2);
        return poolConfig;
    }

	public RedisConfiguration getRedisConfiguration() {
		return redisConfiguration;
	}

	private String getTestKey() {
		String keyPrefix = cacheConfiguration.getKeyPrefix();
		if (keyPrefix == null) {
			keyPrefix = "";
		}
		return keyPrefix + "testKey";
	}

	public void testConnection() {
		String key = getTestKey();
		put(2, key, "testValue");
		if (!"testValue".equals(get(key))) {
			throw new RuntimeException("Failed to connect to redis server. Configuration: " + redisConfiguration);
		}
	}

	public boolean isConnected() {
		String key = getTestKey();
		put(2, key, "testValue");
		if (!"testValue".equals(get(key))) {
			return false;
		}
		return true;
	}

	public abstract void create();

	public abstract void destroy();

	public abstract Object getDelegate();
	
	public abstract boolean hasKey(String key);

	public abstract Object get(String key);

	public abstract void remove(String key);

	public abstract void clear();

    private static final byte[] DELETE_UNCHANGED = ("if redis.call('get', KEYS[1]) == ARGV[1] then "
            + "return redis.call('del', KEYS[1]) else return 0 end").getBytes(java.nio.charset.StandardCharsets.US_ASCII);

    public abstract boolean removeIf(String key, Predicate<Object> matches);

    @FunctionalInterface
    protected interface DeleteScript {
        Object eval(byte[] script, int keys, byte[]... args);
    }

    protected static boolean deleteUnchanged(byte[] key, Predicate<Object> matches,
            java.util.function.Function<byte[], byte[]> read, DeleteScript script) {
        for (int attempt = 0; attempt < CacheProvider.MAX_CONDITIONAL_REMOVE_ATTEMPTS; attempt++) {
            byte[] current = read.apply(key);
            if (current == null || !matches.test(org.apache.commons.lang3.SerializationUtils.deserialize(current))) {
                return false;
            }
            if (Long.valueOf(1L).equals(script.eval(DELETE_UNCHANGED, 1, key, current))) {
                return true;
            }
            // A concurrent write may have changed unrelated fields. Recheck the new value.
        }
        return false;
    }

	public abstract boolean replace(int expirationInSeconds, String key, Object object);

	public abstract void put(int expirationInSeconds, String key, Object object);

	public abstract boolean putIfAbsent(int expirationInSeconds, String key, Object object);

	public abstract void put(String key, Object object);

}
