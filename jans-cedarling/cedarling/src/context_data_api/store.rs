// This software is available under the Apache-2.0 license.
// See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
//
// Copyright (c) 2024, Gluu, Inc.

use std::collections::HashMap;
use std::sync::{Arc, RwLock};
use std::time::Duration as StdDuration;

use crate::sparkv::{
    Config as SparKVConfig, Error as SparKVError, ExpiresAt, HashMapSparKV, InvalidTtl,
};
use chrono::{DateTime, Duration as ChronoDuration, Utc};
use serde_json::Value;

use crate::authz::metrics::MetricsCollector;
use crate::common::MAX_TTL_SECS;

use super::config::{ConfigValidationError, DataStoreConfig};
use super::entry::DataEntry;
use super::error::DataError;

const RWLOCK_EXPECT_MESSAGE: &str = "DataStore storage lock should not be poisoned";

/// Maximum safe seconds value for duration conversion.
/// `i64::MAX / 1000` ensures we can safely add nanoseconds without overflow.
/// This is approximately 9.2 quadrillion seconds (~292 billion years).
const MAX_SAFE_DURATION_SECS: u64 = (i64::MAX / 1000) as u64;

/// Thread-safe key-value data store with TTL support and capacity management.
///
/// Built on top of `SparKV` in-memory store for consistency with other Cedarling components.
/// Provides automatic expiration, capacity limits, and thread-safe concurrent access.
///
/// ## TTL Semantics
///
/// - `config.default_ttl = None` means entries without explicit TTL will effectively never expire (10 years)
/// - `config.max_ttl = None` means no upper limit on TTL values (10 years max)
/// - When both `ttl` parameter and `config.default_ttl` are `None`, entries use the infinite TTL
pub(crate) struct DataStore {
    storage: RwLock<HashMapSparKV<DataEntry>>,
    config: DataStoreConfig,
    metrics: Arc<MetricsCollector>,
}

impl DataStore {
    /// Create a new `DataStore` with the given configuration.
    ///
    /// ## TTL Defaults
    ///
    /// - If `config.max_ttl` is `None`, uses 10 years (effectively infinite)
    /// - If `config.default_ttl` is `None`, uses 10 years (effectively infinite)
    ///
    /// Returns `ConfigValidationError` if the configuration is invalid.
    pub(crate) fn new(
        config: DataStoreConfig,
        metrics: Arc<MetricsCollector>,
    ) -> Result<Self, ConfigValidationError> {
        // Validate configuration before creating the store
        config.validate()?;

        let sparkv_config = SparKVConfig {
            max_items: config.max_entries,
            max_ttl: config.max_ttl.map_or_else(
                || ChronoDuration::seconds(MAX_TTL_SECS),
                std_duration_to_chrono_duration,
            ),
            auto_clear_expired: true,
            earliest_expiration_eviction: false,
        };

        // No sparkv item-size limit: `push` checks `max_entry_size` on the JSON it builds.
        Ok(Self {
            storage: RwLock::new(HashMapSparKV::new(sparkv_config)),
            config,
            metrics,
        })
    }

    /// Push a value into the store with an optional TTL.
    ///
    /// If the key already exists, the value will be replaced.
    /// If TTL is not provided, the default TTL from config will be used.
    /// If both are `None`, uses infinite TTL (10 years).
    ///
    /// # Errors
    ///
    /// Returns `DataError` if:
    /// - Key is empty
    /// - Value serialization fails
    /// - Value size exceeds `max_entry_size`
    /// - Storage capacity is exceeded
    /// - TTL exceeds `max_ttl`
    pub(crate) fn push(
        &self,
        key: &str,
        value: Value,
        ttl: Option<StdDuration>,
    ) -> Result<(), DataError> {
        // Validate key
        if key.is_empty() {
            let err = DataError::InvalidKey;
            self.metrics.record_error(&err);
            return Err(err);
        }

        // Validate explicit TTL against max_ttl before calculating effective TTL
        if let Some(explicit_ttl) = ttl
            && let Some(max_ttl) = self.config.max_ttl
            && explicit_ttl > max_ttl
        {
            let err = DataError::TTLExceeded {
                requested: explicit_ttl,
                max: max_ttl,
            };
            self.metrics.record_error(&err);
            return Err(err);
        }

        // Calculate effective TTL using the helper function
        let effective_ttl = get_effective_ttl(ttl, self.config.default_ttl, self.config.max_ttl);

        let now = Utc::now();
        let expired_at = match ExpiresAt::after(now, std_duration_to_chrono_duration(effective_ttl))
        {
            Ok(expired_at) => expired_at,
            // A zero TTL expires the entry at once: the previous value goes and
            // nothing takes capacity.
            Err(InvalidTtl::NotPositive) => {
                self.storage
                    .write()
                    .expect(RWLOCK_EXPECT_MESSAGE)
                    .remove(key);
                self.metrics.record_data_push();
                return Ok(());
            },
            Err(InvalidTtl::Overflow) => {
                let err = DataError::TTLExceeded {
                    requested: effective_ttl,
                    max: longest_ttl_from(now).min(self.storage_max_ttl()),
                };
                self.metrics.record_error(&err);
                return Err(err);
            },
        };

        let entry = DataEntry::new(key.to_string(), value, now, expired_at.instant());

        // Check entry size before storing (including metadata)
        let entry_size = serde_json::to_string(&entry)
            .map_err(|e| {
                let err = DataError::from(e);
                self.metrics.record_error(&err);
                err
            })?
            .len();

        if self.config.max_entry_size > 0 && entry_size > self.config.max_entry_size {
            let err = DataError::ValueTooLarge {
                size: entry_size,
                max: self.config.max_entry_size,
            };
            self.metrics.record_error(&err);
            return Err(err);
        }

        let mut storage = self.storage.write().expect(RWLOCK_EXPECT_MESSAGE);

        // Use empty index keys since we don't need indexing for data store
        let refused = match storage.set(key, entry, expired_at, Vec::new()) {
            Ok(()) => None,
            // Expired before it was stored: as with a zero TTL, the previous value goes.
            Err(SparKVError::Expired) => {
                storage.remove(key);
                None
            },
            Err(SparKVError::CapacityExceeded) => Some(DataError::StorageLimitExceeded {
                max: self.config.max_entries,
            }),
            Err(SparKVError::ItemSizeExceeded) => Some(DataError::ValueTooLarge {
                size: entry_size,
                max: self.config.max_entry_size,
            }),
            Err(SparKVError::TtlTooLong) => Some(DataError::TTLExceeded {
                requested: ttl.unwrap_or_default(),
                max: self.storage_max_ttl(),
            }),
        };
        if let Some(err) = refused {
            self.metrics.record_error(&err);
            return Err(err);
        }

        self.metrics.record_data_push();
        Ok(())
    }

    /// The longest TTL the storage accepts, as `new` configures it.
    fn storage_max_ttl(&self) -> StdDuration {
        self.config
            .max_ttl
            .unwrap_or(StdDuration::from_secs(MAX_TTL_SECS as u64))
    }

    /// Get a value from the store by key.
    ///
    /// Returns `None` if the key doesn't exist or the entry has expired.
    /// If metrics are enabled, increments the access count for the entry.
    pub(crate) fn get(&self, key: &str) -> Option<Value> {
        self.get_entry(key).map(|entry| entry.value)
    }

    /// Get a data entry with full metadata by key.
    ///
    /// Returns `None` if the key doesn't exist or the entry has expired.
    /// With metrics on, the access count rises in place, so the expiry stays as stored.
    pub(crate) fn get_entry(&self, key: &str) -> Option<DataEntry> {
        let entry = if self.config.enable_metrics {
            let mut storage = self.storage.write().expect(RWLOCK_EXPECT_MESSAGE);
            let entry = storage.get_mut(key)?;
            entry.increment_access();
            entry.clone()
        } else {
            let storage = self.storage.read().expect(RWLOCK_EXPECT_MESSAGE);
            storage.get(key)?.clone()
        };
        self.metrics.record_data_get();
        Some(entry)
    }

    /// Remove a value from the store by key.
    ///
    /// Returns `true` if the key existed and was removed, `false` otherwise.
    /// Uses write lock for exclusive access.
    pub(crate) fn remove(&self, key: &str) -> bool {
        let mut storage = self.storage.write().expect(RWLOCK_EXPECT_MESSAGE);
        let removed = storage.remove(key).is_some();
        if removed {
            self.metrics.record_data_remove();
        }
        removed
    }

    /// Clear all entries from the store.
    /// Uses write lock for exclusive access.
    pub(crate) fn clear(&self) {
        let mut storage = self.storage.write().expect(RWLOCK_EXPECT_MESSAGE);
        storage.clear();
    }

    /// The number of live entries; the storage counts expired ones until it purges them.
    pub(crate) fn count(&self) -> usize {
        let storage = self.storage.read().expect(RWLOCK_EXPECT_MESSAGE);
        storage.iter().count()
    }

    /// Get all active (non-expired) entries as a `HashMap`.
    ///
    /// This is used for context injection during authorization.
    /// Returns only the values, not the metadata. The storage leaves out expired
    /// entries, so none reaches an authorization context.
    pub(crate) fn get_all(&self) -> HashMap<String, Value> {
        let storage = self.storage.read().expect(RWLOCK_EXPECT_MESSAGE);

        // Early return if storage is empty
        if storage.is_empty() {
            return HashMap::new();
        }

        storage
            .iter()
            .map(|stored| (stored.key.to_owned(), stored.value.value.clone()))
            .collect()
    }

    /// List all entries with their full metadata, excluding expired entries.
    pub(crate) fn list_entries(&self) -> Vec<DataEntry> {
        let storage = self.storage.read().expect(RWLOCK_EXPECT_MESSAGE);

        // Early return if storage is empty
        if storage.is_empty() {
            return Vec::new();
        }

        storage.iter().map(|stored| stored.value.clone()).collect()
    }

    /// Get the configuration for this store.
    pub(crate) fn config(&self) -> &DataStoreConfig {
        &self.config
    }

    /// Calculate the total size of all entries in bytes.
    ///
    /// Size is computed based on JSON serialization of each live entry.
    pub(crate) fn total_size(&self) -> usize {
        let storage = self.storage.read().expect(RWLOCK_EXPECT_MESSAGE);
        storage
            .iter()
            .map(|stored| serde_json::to_string(stored.value).map_or(0, |s| s.len()))
            .sum()
    }
}

/// Convert `std::time::Duration` to `chrono::Duration`.
///
/// Uses saturating conversion to prevent overflow for very large durations.
/// Durations exceeding `i64::MAX` seconds will be capped at a safe maximum.
fn std_duration_to_chrono_duration(d: StdDuration) -> ChronoDuration {
    let secs = d.as_secs();
    let nanos = d.subsec_nanos();

    // Saturating conversion: cap at MAX_SAFE_DURATION_SECS to prevent chrono panics.
    // After capping, the value is guaranteed to fit in i64.
    let secs_capped = secs.min(MAX_SAFE_DURATION_SECS);

    // SAFETY: secs_capped <= MAX_SAFE_DURATION_SECS < i64::MAX, so this cast is safe
    #[allow(clippy::cast_possible_wrap)]
    let secs_i64 = secs_capped as i64;

    ChronoDuration::seconds(secs_i64) + ChronoDuration::nanoseconds(i64::from(nanos))
}

/// The longest TTL that still gives an expiry from `now`.
fn longest_ttl_from(now: DateTime<Utc>) -> StdDuration {
    (DateTime::<Utc>::MAX_UTC - now)
        .to_std()
        .unwrap_or_default()
}

/// Get the effective TTL to use, respecting `max_ttl` constraints.
///
/// # TTL Resolution Logic
///
/// 1. If `ttl` is provided explicitly, use it (subject to `max_ttl` cap)
/// 2. Otherwise, use `default_ttl` from config (subject to `max_ttl` cap)
/// 3. If both are None, use effectively infinite duration (10 years)
/// 4. Always respect `max_ttl` if set, capping the result
///
/// This ensures that the effective TTL always respects `max_ttl` constraints,
/// even when using default or infinite TTLs.
fn get_effective_ttl(
    ttl: Option<StdDuration>,
    default_ttl: Option<StdDuration>,
    max_ttl: Option<StdDuration>,
) -> StdDuration {
    // Determine the requested TTL
    let requested_ttl = ttl.or(default_ttl);

    // If no TTL is specified, use effectively infinite duration (10 years)
    let effective = requested_ttl.unwrap_or(StdDuration::from_secs(MAX_TTL_SECS as u64));

    // Respect max_ttl if set, capping the result
    if let Some(max) = max_ttl {
        effective.min(max)
    } else {
        effective
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::authz::metrics::MetricsMode;
    use serde_json::json;
    #[cfg(not(target_arch = "wasm32"))]
    use std::thread;
    use std::time::Duration as StdDuration;
    use test_utils::assert_eq;

    fn create_test_store() -> DataStore {
        let metrics = Arc::new(MetricsCollector::new(MetricsMode::Local));
        DataStore::new(DataStoreConfig::default(), metrics).expect("should create store")
    }

    #[test]
    fn test_push_and_get() {
        let store = create_test_store();

        // Push a simple value
        store
            .push("key1", json!("value1"), None)
            .expect("failed to push simple value");
        assert_eq!(store.get("key1"), Some(json!("value1")));

        // Push a complex value
        let complex_value = json!({
            "name": "test",
            "count": 42,
            "active": true
        });
        store
            .push("key2", complex_value.clone(), None)
            .expect("failed to push complex value");
        assert_eq!(store.get("key2"), Some(complex_value));
    }

    #[test]
    fn test_push_replace_existing_key() {
        let store = create_test_store();

        store
            .push("key1", json!("value1"), None)
            .expect("failed to push initial value");
        assert_eq!(store.get("key1"), Some(json!("value1")));

        // Replace with new value
        store
            .push("key1", json!("value2"), None)
            .expect("failed to replace value");
        assert_eq!(store.get("key1"), Some(json!("value2")));
    }

    #[test]
    fn test_push_empty_key() {
        let store = create_test_store();

        let result = store.push("", json!("value"), None);
        assert!(
            matches!(result, Err(DataError::InvalidKey)),
            "push with empty key should return DataError::InvalidKey"
        );
        assert!(matches!(result, Err(DataError::InvalidKey)));
    }

    #[test]
    fn test_get_nonexistent_key() {
        let store = create_test_store();

        assert_eq!(store.get("nonexistent"), None);
    }

    #[test]
    fn test_remove() {
        let store = create_test_store();

        store
            .push("key1", json!("value1"), None)
            .expect("failed to push value for remove test");
        assert_eq!(store.get("key1"), Some(json!("value1")));

        // Remove existing key
        assert!(store.remove("key1"));
        assert_eq!(store.get("key1"), None);

        // Remove non-existent key
        assert!(!store.remove("nonexistent"));
    }

    #[test]
    fn test_clear() {
        let store = create_test_store();

        store
            .push("key1", json!("value1"), None)
            .expect("failed to push key1 for clear test");
        store
            .push("key2", json!("value2"), None)
            .expect("failed to push key2 for clear test");
        assert_eq!(store.count(), 2);

        store.clear();
        assert_eq!(store.count(), 0);
        assert_eq!(store.get("key1"), None);
        assert_eq!(store.get("key2"), None);
    }

    #[test]
    fn test_count() {
        let store = create_test_store();

        assert_eq!(store.count(), 0);

        store
            .push("key1", json!("value1"), None)
            .expect("failed to push key1 for count test");
        assert_eq!(store.count(), 1);

        store
            .push("key2", json!("value2"), None)
            .expect("failed to push key2 for count test");
        assert_eq!(store.count(), 2);

        store.remove("key1");
        assert_eq!(store.count(), 1);
    }

    #[test]
    fn test_get_all() {
        let store = create_test_store();

        store
            .push("key1", json!("value1"), None)
            .expect("failed to push key1 for get_all test");
        store
            .push("key2", json!("value2"), None)
            .expect("failed to push key2 for get_all test");

        let all = store.get_all();
        assert_eq!(all.len(), 2);
        assert_eq!(all.get("key1"), Some(&json!("value1")));
        assert_eq!(all.get("key2"), Some(&json!("value2")));
    }

    #[test]
    #[cfg(not(target_arch = "wasm32"))]
    fn test_ttl_expiration() {
        let store = create_test_store();

        // Push with very short TTL
        store
            .push("key1", json!("value1"), Some(StdDuration::from_millis(100)))
            .expect("failed to push value with TTL");
        assert_eq!(store.get("key1"), Some(json!("value1")));

        // Wait for expiration (add extra margin to account for timing)
        thread::sleep(StdDuration::from_millis(200));

        // Entry should be expired
        assert_eq!(store.get("key1"), None);
    }

    #[test]
    fn test_max_entries() {
        let config = DataStoreConfig {
            max_entries: 2,
            ..Default::default()
        };
        let store = DataStore::new(config, Arc::new(MetricsCollector::new(MetricsMode::Local)))
            .expect("should create store");

        store
            .push("key1", json!("value1"), None)
            .expect("failed to push key1 for max_entries test");
        store
            .push("key2", json!("value2"), None)
            .expect("failed to push key2 for max_entries test");

        // Third entry should fail
        let result = store.push("key3", json!("value3"), None);
        assert!(
            matches!(result, Err(DataError::StorageLimitExceeded { max: 2 })),
            "push with max_entries=2 should fail with StorageLimitExceeded when adding third entry"
        );
    }

    #[test]
    fn test_max_entry_size() {
        let config = DataStoreConfig {
            max_entry_size: 200,
            ..Default::default()
        };
        let store = DataStore::new(config, Arc::new(MetricsCollector::new(MetricsMode::Local)))
            .expect("should create store");

        // Small value should work (use a very short string to ensure it's under 200 bytes with metadata)
        store
            .push("key1", json!("x"), None)
            .expect("failed to push small value for max_entry_size test");

        // Large value should fail
        let large_value = json!(
            "this is a very long string that exceeds the limit and it needs to be even longer to exceed 200 bytes including metadata"
        );
        let result = store.push("key2", large_value, None);
        assert!(
            matches!(result, Err(DataError::ValueTooLarge { .. })),
            "push with value exceeding max_entry_size should fail with ValueTooLarge"
        );
    }

    #[test]
    fn test_max_ttl() {
        let config = DataStoreConfig {
            max_ttl: Some(StdDuration::from_secs(60)),
            ..Default::default()
        };
        let store = DataStore::new(config, Arc::new(MetricsCollector::new(MetricsMode::Local)))
            .expect("should create store");

        // TTL within limit should work
        store
            .push("key1", json!("value1"), Some(StdDuration::from_secs(30)))
            .expect("failed to push value with valid TTL");

        // TTL exceeding limit should fail
        let result = store.push("key2", json!("value2"), Some(StdDuration::from_secs(120)));
        assert!(
            matches!(result, Err(DataError::TTLExceeded { .. })),
            "push with TTL exceeding max_ttl should fail with TTLExceeded"
        );
    }

    #[test]
    #[cfg(not(target_arch = "wasm32"))]
    fn test_default_ttl() {
        let config = DataStoreConfig {
            default_ttl: Some(StdDuration::from_millis(100)),
            ..Default::default()
        };
        let store = DataStore::new(config, Arc::new(MetricsCollector::new(MetricsMode::Local)))
            .expect("should create store");

        // Push without explicit TTL should use default
        store
            .push("key1", json!("value1"), None)
            .expect("failed to push value with default TTL");
        assert_eq!(store.get("key1"), Some(json!("value1")));

        // Wait for expiration (add extra margin to account for timing)
        thread::sleep(StdDuration::from_millis(200));

        // Entry should be expired
        assert_eq!(store.get("key1"), None);
    }

    #[test]
    fn test_various_json_types() {
        let store = create_test_store();

        // String
        store
            .push("str", json!("test"), None)
            .expect("failed to push string value");
        assert_eq!(store.get("str"), Some(json!("test")));

        // Number
        store
            .push("num", json!(42), None)
            .expect("failed to push number value");
        assert_eq!(store.get("num"), Some(json!(42)));

        // Boolean
        store
            .push("bool", json!(true), None)
            .expect("failed to push boolean value");
        assert_eq!(store.get("bool"), Some(json!(true)));

        // Array
        store
            .push("arr", json!([1, 2, 3]), None)
            .expect("failed to push array value");
        assert_eq!(store.get("arr"), Some(json!([1, 2, 3])));

        // Object
        let obj = json!({
            "a": 1,
            "b": "test",
            "c": [1, 2, 3]
        });
        store
            .push("obj", obj.clone(), None)
            .expect("failed to push object value");
        assert_eq!(store.get("obj"), Some(obj));
    }

    #[test]
    #[cfg(not(target_arch = "wasm32"))]
    fn test_thread_safety() {
        let store = create_test_store();
        let store = std::sync::Arc::new(store);

        let mut handles = vec![];

        // Spawn multiple threads pushing values
        for i in 0..10 {
            let store_clone = store.clone();
            let handle = thread::spawn(move || {
                for j in 0..10 {
                    let key = format!("key_{i}_{j}");
                    store_clone
                        .push(&key, json!(format!("value_{}_{}", i, j)), None)
                        .expect("failed to push value in thread");
                }
            });
            handles.push(handle);
        }

        // Wait for all threads
        for handle in handles {
            handle.join().expect("thread panicked");
        }

        // Verify all entries are present
        assert_eq!(store.count(), 100);

        // Verify we can read from all threads
        let mut read_handles = vec![];
        for i in 0..10 {
            let store_clone = store.clone();
            let handle = thread::spawn(move || {
                for j in 0..10 {
                    let key = format!("key_{i}_{j}");
                    let expected = json!(format!("value_{}_{}", i, j));
                    assert_eq!(store_clone.get(&key), Some(expected));
                }
            });
            read_handles.push(handle);
        }

        for handle in read_handles {
            handle.join().expect("read thread panicked");
        }
    }

    #[test]
    #[cfg(not(target_arch = "wasm32"))]
    fn test_concurrent_remove() {
        let store = create_test_store();
        let store = std::sync::Arc::new(store);

        // Populate store
        for i in 0..20 {
            let key = format!("key_{i}");
            store
                .push(&key, json!(i), None)
                .expect("failed to populate store for concurrent remove test");
        }

        let mut handles = vec![];

        // Spawn threads that remove entries
        for i in 0..10 {
            let store_clone = store.clone();
            let handle = thread::spawn(move || {
                store_clone.remove(&format!("key_{i}"));
            });
            handles.push(handle);
        }

        for handle in handles {
            handle.join().expect("remove thread panicked");
        }

        // Verify some entries were removed
        assert!(store.count() < 20);
    }

    #[test]
    fn test_get_entry_with_metadata() {
        let store = create_test_store();

        store
            .push("key1", json!("value1"), Some(StdDuration::from_secs(60)))
            .expect("failed to push value");

        let entry = store.get_entry("key1").expect("entry should exist");
        assert_eq!(entry.key, "key1");
        assert_eq!(entry.value, json!("value1"));
        assert_eq!(entry.data_type, crate::CedarType::String);
        assert_eq!(entry.access_count, 1); // Incremented by get_entry
        assert!(entry.expires_at.is_some());
    }

    #[test]
    fn test_metrics_tracking() {
        let config = DataStoreConfig {
            enable_metrics: true,
            ..Default::default()
        };
        let store = DataStore::new(config, Arc::new(MetricsCollector::new(MetricsMode::Local)))
            .expect("should create store");

        store
            .push("key1", json!("value1"), None)
            .expect("failed to push value");

        // First access
        let entry1 = store.get_entry("key1").expect("entry should exist");
        assert_eq!(entry1.access_count, 1);

        // Second access
        let entry2 = store.get_entry("key1").expect("entry should exist");
        assert_eq!(entry2.access_count, 2);

        // Third access
        let entry3 = store.get_entry("key1").expect("entry should exist");
        assert_eq!(entry3.access_count, 3);
    }

    #[test]
    fn test_metrics_disabled() {
        let config = DataStoreConfig {
            enable_metrics: false,
            ..Default::default()
        };
        let store = DataStore::new(config, Arc::new(MetricsCollector::new(MetricsMode::Local)))
            .expect("should create store");

        store
            .push("key1", json!("value1"), None)
            .expect("failed to push value");

        // Access multiple times
        let entry1 = store.get_entry("key1").expect("entry should exist");
        assert_eq!(entry1.access_count, 0); // Not incremented

        let entry2 = store.get_entry("key1").expect("entry should exist");
        assert_eq!(entry2.access_count, 0); // Still not incremented
    }

    #[test]
    fn test_cedar_type_inference() {
        use crate::CedarType;
        let store = create_test_store();

        store
            .push("string", json!("test"), None)
            .expect("failed to push string");
        store
            .push("number", json!(42), None)
            .expect("failed to push number");
        store
            .push("bool", json!(true), None)
            .expect("failed to push bool");
        store
            .push("array", json!([1, 2, 3]), None)
            .expect("failed to push array");
        store
            .push("object", json!({"key": "value"}), None)
            .expect("failed to push object");
        store
            .push("entity", json!({"type": "User", "id": "123"}), None)
            .expect("failed to push entity");

        assert_eq!(
            store.get_entry("string").unwrap().data_type,
            CedarType::String
        );
        assert_eq!(
            store.get_entry("number").unwrap().data_type,
            CedarType::Long
        );
        assert_eq!(store.get_entry("bool").unwrap().data_type, CedarType::Bool);
        assert_eq!(store.get_entry("array").unwrap().data_type, CedarType::Set);
        assert_eq!(
            store.get_entry("object").unwrap().data_type,
            CedarType::Record
        );
        assert_eq!(
            store.get_entry("entity").unwrap().data_type,
            CedarType::Entity
        );
    }

    #[test]
    fn test_config_validation() {
        // Valid config
        let valid_config = DataStoreConfig {
            default_ttl: Some(StdDuration::from_secs(300)),
            max_ttl: Some(StdDuration::from_secs(3600)),
            ..Default::default()
        };
        assert!(
            DataStore::new(
                valid_config,
                Arc::new(MetricsCollector::new(MetricsMode::Local))
            )
            .is_ok(),
            "expected DataStore::new() to succeed with valid DataStoreConfig"
        );

        // Invalid config: default_ttl > max_ttl
        let invalid_config = DataStoreConfig {
            default_ttl: Some(StdDuration::from_secs(7200)),
            max_ttl: Some(StdDuration::from_secs(3600)),
            ..Default::default()
        };
        assert!(
            matches!(
                DataStore::new(
                    invalid_config,
                    Arc::new(MetricsCollector::new(MetricsMode::Local))
                ),
                Err(ConfigValidationError::DefaultTtlExceedsMax { .. })
            ),
            "expected DataStore::new() to return ConfigValidationError when default_ttl exceeds max_ttl"
        );
    }

    // ==========================================================================
    // Additional store method tests
    // ==========================================================================

    #[test]
    fn test_list_entries() {
        let store = create_test_store();

        store
            .push("alpha", json!("a"), None)
            .expect("push should succeed");
        store
            .push("beta", json!("b"), None)
            .expect("push should succeed");

        let entries = store.list_entries();

        assert_eq!(entries.len(), 2);

        let keys: Vec<&str> = entries.iter().map(|e| e.key.as_str()).collect();
        assert!(keys.contains(&"alpha"));
        assert!(keys.contains(&"beta"));
    }

    #[test]
    fn test_config_accessor() {
        let config = DataStoreConfig {
            max_entries: 100,
            max_entry_size: 512,
            enable_metrics: true,
            ..Default::default()
        };
        let store = DataStore::new(config, Arc::new(MetricsCollector::new(MetricsMode::Local)))
            .expect("should create store");

        let retrieved_config = store.config();

        assert_eq!(retrieved_config.max_entries, 100);
        assert_eq!(retrieved_config.max_entry_size, 512);
        assert!(retrieved_config.enable_metrics);
    }

    // ==========================================================================
    // Context injection tests
    // ==========================================================================

    #[test]
    fn test_get_all_returns_all_values() {
        let store = create_test_store();

        store
            .push("user_role", json!("admin"), None)
            .expect("push should succeed");
        store
            .push(
                "feature_flags",
                json!({"dark_mode": true, "beta": false}),
                None,
            )
            .expect("push should succeed");
        store
            .push("rate_limit", json!(100), None)
            .expect("push should succeed");

        let all_data = store.get_all();

        assert_eq!(all_data.len(), 3);
        assert_eq!(all_data.get("user_role"), Some(&json!("admin")));
        assert_eq!(
            all_data.get("feature_flags"),
            Some(&json!({"dark_mode": true, "beta": false}))
        );
        assert_eq!(all_data.get("rate_limit"), Some(&json!(100)));
    }

    #[test]
    fn test_get_all_empty_store() {
        let store = create_test_store();
        let all_data = store.get_all();
        assert!(all_data.is_empty());
    }

    #[test]
    fn test_get_all_returns_values_not_metadata() {
        let store = create_test_store();

        store
            .push("key", json!({"nested": {"value": 42}}), None)
            .expect("push should succeed");

        let all_data = store.get_all();

        // get_all should return just the value, not the DataEntry wrapper
        let value = all_data.get("key").expect("key should exist");
        assert_eq!(value, &json!({"nested": {"value": 42}}));
    }

    #[test]
    fn test_get_all_suitable_for_context_injection() {
        let store = create_test_store();

        // Simulate typical context data
        store
            .push("device_type", json!("mobile"), None)
            .expect("push should succeed");
        store
            .push("geo", json!({"country": "US", "region": "CA"}), None)
            .expect("push should succeed");
        store
            .push("permissions", json!(["read", "write"]), None)
            .expect("push should succeed");

        let all_data = store.get_all();

        // Convert to JSON Value (as would be done in context building)
        let data_value: Value = Value::Object(all_data.into_iter().collect());

        // Verify structure is suitable for Cedar context
        assert!(data_value.is_object());
        let obj = data_value.as_object().unwrap();
        assert_eq!(obj.get("device_type"), Some(&json!("mobile")));
        assert_eq!(
            obj.get("geo"),
            Some(&json!({"country": "US", "region": "CA"}))
        );
        assert_eq!(obj.get("permissions"), Some(&json!(["read", "write"])));
    }

    #[test]
    fn test_total_size_calculation() {
        let store = create_test_store();

        // Empty store should have 0 size
        assert_eq!(store.total_size(), 0);

        // Add some entries
        store
            .push("key1", json!("short"), None)
            .expect("push should succeed");
        let size_after_one = store.total_size();
        assert!(
            size_after_one > 0,
            "size should be positive after adding entry"
        );

        store
            .push("key2", json!({"nested": {"data": "value"}}), None)
            .expect("push should succeed");
        let size_after_two = store.total_size();
        assert!(
            size_after_two > size_after_one,
            "size should increase after adding more entries"
        );

        // Remove an entry, size should decrease
        store.remove("key1");
        let size_after_remove = store.total_size();
        assert!(
            size_after_remove < size_after_two,
            "size should decrease after removing entry"
        );
    }

    #[test]
    fn test_memory_alert_threshold_validation() {
        // Valid threshold
        let config = DataStoreConfig {
            memory_alert_threshold: 80.0,
            ..Default::default()
        };
        assert!(config.validate().is_ok());

        // Edge case: 0%
        let config_zero = DataStoreConfig {
            memory_alert_threshold: 0.0,
            ..Default::default()
        };
        assert!(config_zero.validate().is_ok());

        // Edge case: 100%
        let config_hundred = DataStoreConfig {
            memory_alert_threshold: 100.0,
            ..Default::default()
        };
        assert!(config_hundred.validate().is_ok());

        // Invalid: negative
        let config_negative = DataStoreConfig {
            memory_alert_threshold: -1.0,
            ..Default::default()
        };
        assert!(
            config_negative.validate().is_err(),
            "memory_alert_threshold = -1.0 should fail validation"
        );

        // Invalid: over 100%
        let config_over = DataStoreConfig {
            memory_alert_threshold: 101.0,
            ..Default::default()
        };
        assert!(
            config_over.validate().is_err(),
            "memory_alert_threshold = 101.0 should fail validation"
        );
    }

    // ============================================================
    // Concurrent Access and Stress Tests
    // ============================================================

    #[test]
    #[cfg(not(target_arch = "wasm32"))]
    fn test_stress_concurrent_read_write() {
        use std::sync::Arc;
        use std::thread;

        let store = Arc::new(create_test_store());
        let mut handles = vec![];

        // 5 writer threads, each writing 100 entries
        for writer_id in 0..5 {
            let store_clone = store.clone();
            let handle = thread::spawn(move || {
                for i in 0..100 {
                    let key = format!("writer_{writer_id}_key_{i}");
                    store_clone
                        .push(&key, json!({"writer": writer_id, "value": i}), None)
                        .expect("concurrent push should succeed");
                }
            });
            handles.push(handle);
        }

        // 10 reader threads, each doing 200 reads
        for reader_id in 0..10 {
            let store_clone = store.clone();
            let handle = thread::spawn(move || {
                for i in 0..200 {
                    // Try to read various keys (some may exist, some may not)
                    let key = format!("writer_{}_key_{}", reader_id % 5, i % 100);
                    let _ = store_clone.get(&key);
                    // Also read count
                    let _ = store_clone.count();
                }
            });
            handles.push(handle);
        }

        // Wait for all threads
        for handle in handles {
            handle.join().expect("thread should not panic");
        }

        // Verify final state
        let count = store.count();
        assert_eq!(
            count, 500,
            "should have 5 writers * 100 entries = 500 entries"
        );
    }

    #[test]
    #[cfg(not(target_arch = "wasm32"))]
    fn test_stress_concurrent_mixed_operations() {
        use std::sync::Arc;
        use std::sync::atomic::{AtomicUsize, Ordering};
        use std::thread;

        let store = Arc::new(create_test_store());
        let successful_pushes = Arc::new(AtomicUsize::new(0));
        let successful_removes = Arc::new(AtomicUsize::new(0));

        // Pre-populate with some data
        for i in 0..50 {
            store
                .push(&format!("pre_{i}"), json!(i), None)
                .expect("pre-populate should succeed");
        }

        let mut handles = vec![];

        // Writers
        for writer_id in 0..3 {
            let store_clone = store.clone();
            let pushes = successful_pushes.clone();
            let handle = thread::spawn(move || {
                for i in 0..50 {
                    let key = format!("writer_{writer_id}_item_{i}");
                    if store_clone.push(&key, json!({"id": i}), None).is_ok() {
                        pushes.fetch_add(1, Ordering::SeqCst);
                    }
                }
            });
            handles.push(handle);
        }

        // Removers
        for remover_id in 0..2 {
            let store_clone = store.clone();
            let removes = successful_removes.clone();
            let handle = thread::spawn(move || {
                for i in 0..25 {
                    // Try to remove pre-populated entries
                    let key = format!("pre_{}", remover_id * 25 + i);
                    if store_clone.remove(&key) {
                        removes.fetch_add(1, Ordering::SeqCst);
                    }
                }
            });
            handles.push(handle);
        }

        // Readers
        for _ in 0..5 {
            let store_clone = store.clone();
            let handle = thread::spawn(move || {
                for i in 0..100 {
                    let _ = store_clone.get(&format!("pre_{}", i % 50));
                    let _ = store_clone.get(&format!("writer_0_item_{}", i % 50));
                    let _ = store_clone.list_entries();
                }
            });
            handles.push(handle);
        }

        // Wait for all threads
        for handle in handles {
            handle.join().expect("thread should not panic");
        }

        // Log results (not strictly asserting due to race conditions in counts)
        let final_pushes = successful_pushes.load(Ordering::SeqCst);
        let final_removes = successful_removes.load(Ordering::SeqCst);
        let final_count = store.count();

        // Basic sanity check
        assert!(final_pushes > 0, "should have completed some pushes");
        assert!(final_removes > 0, "should have completed some removes");
        assert!(final_count > 0, "store should not be empty");
    }

    #[test]
    #[cfg(not(target_arch = "wasm32"))]
    fn test_stress_rapid_clear_while_writing() {
        use std::sync::Arc;
        use std::thread;

        let store = Arc::new(create_test_store());
        let mut handles = vec![];

        // Writers continuously adding
        for writer_id in 0..3 {
            let store_clone = store.clone();
            let handle = thread::spawn(move || {
                for i in 0..200 {
                    let key = format!("key_{writer_id}_{i}");
                    let _ = store_clone.push(&key, json!(i), None);
                    // Small yield to allow interleaving
                    thread::yield_now();
                }
            });
            handles.push(handle);
        }

        // Clearer periodically clearing
        let store_clone = store.clone();
        let clear_handle = thread::spawn(move || {
            for _ in 0..10 {
                thread::sleep(StdDuration::from_micros(100));
                store_clone.clear();
            }
        });
        handles.push(clear_handle);

        // Wait for all threads
        for handle in handles {
            handle.join().expect("thread should not panic");
        }

        // Store may or may not be empty depending on timing - main test is no panics
    }

    #[test]
    #[cfg(not(target_arch = "wasm32"))]
    fn test_concurrent_get_all_for_context() {
        use std::sync::Arc;
        use std::thread;

        let store = Arc::new(create_test_store());

        // Pre-populate
        for i in 0..10 {
            store
                .push(&format!("data_{i}"), json!({"index": i}), None)
                .expect("pre-populate should succeed");
        }

        let mut handles = vec![];

        // Multiple threads calling get_all (simulating concurrent authorization requests)
        for _ in 0..10 {
            let store_clone = store.clone();
            let handle = thread::spawn(move || {
                for _ in 0..100 {
                    let data = store_clone.get_all();
                    // Verify data is consistent (has entries)
                    assert!(
                        !data.is_empty() || store_clone.count() == 0,
                        "get_all should return data or store is empty"
                    );
                }
            });
            handles.push(handle);
        }

        // One writer thread modifying data
        let store_clone = store.clone();
        let write_handle = thread::spawn(move || {
            for i in 0..50 {
                let key = format!("new_data_{i}");
                let _ = store_clone.push(&key, json!({"new_index": i}), None);
            }
        });
        handles.push(write_handle);

        // Wait for all threads
        for handle in handles {
            handle.join().expect("thread should not panic");
        }
    }

    #[test]
    fn zero_ttl_push_removes_the_key() {
        let store = create_test_store();
        store
            .push("key", json!("old"), None)
            .expect("the first value should be stored");

        store
            .push("key", json!("new"), Some(StdDuration::ZERO))
            .expect("a zero TTL should be accepted as 'expires at once'");

        assert_eq!(store.get("key"), None, "the key should hold nothing");
        assert_eq!(store.count(), 0, "the key should not be counted");
        assert_eq!(
            store.storage.read().expect(RWLOCK_EXPECT_MESSAGE).len(),
            0,
            "a dead entry should not take capacity"
        );
    }

    #[test]
    fn ttl_that_runs_out_before_storing_drops_the_old_value() {
        let store = create_test_store();
        store
            .push("key", json!("old"), Some(StdDuration::from_secs(60)))
            .expect("the old value should be stored");

        store
            .push("key", json!("new"), Some(StdDuration::from_nanos(1)))
            .expect("a TTL that runs out before storing acts like a zero TTL");

        assert_eq!(store.get("key"), None, "the key should hold nothing");
        assert_eq!(
            store.storage.read().expect(RWLOCK_EXPECT_MESSAGE).len(),
            0,
            "a dead entry should not take capacity"
        );
    }

    #[test]
    fn ttl_past_the_latest_expiry_is_refused() {
        let config = DataStoreConfig {
            max_ttl: Some(StdDuration::from_secs(u64::MAX)),
            ..DataStoreConfig::default()
        };
        let metrics = Arc::new(MetricsCollector::new(MetricsMode::Local));
        let store = DataStore::new(config, metrics).expect("should create store");

        let err = store
            .push(
                "key",
                json!("value"),
                Some(StdDuration::from_secs(u64::MAX)),
            )
            .expect_err("no expiry can be that far ahead");
        assert!(
            matches!(
                &err,
                DataError::TTLExceeded { requested, max }
                    if *requested == StdDuration::from_secs(u64::MAX) && requested > max
            ),
            "expected TTLExceeded with the requested TTL as given, got {err:?}"
        );
    }

    #[test]
    fn overflowing_ttl_without_max_ttl_reports_the_store_limit() {
        let config = DataStoreConfig {
            max_ttl: None,
            ..DataStoreConfig::default()
        };
        let metrics = Arc::new(MetricsCollector::new(MetricsMode::Local));
        let store = DataStore::new(config, metrics).expect("should create store");

        let err = store
            .push(
                "key",
                json!("value"),
                Some(StdDuration::from_secs(u64::MAX)),
            )
            .expect_err("no expiry can be that far ahead");
        assert!(
            matches!(
                &err,
                DataError::TTLExceeded { requested, max }
                    if *requested == StdDuration::from_secs(u64::MAX)
                        && *max == StdDuration::from_secs(MAX_TTL_SECS as u64)
            ),
            "expected TTLExceeded with the store's 10-year limit as max, got {err:?}"
        );
    }

    /// The instant the storage expires `key` at.
    fn stored_expiry(store: &DataStore, key: &str) -> DateTime<Utc> {
        store
            .storage
            .read()
            .expect(RWLOCK_EXPECT_MESSAGE)
            .expiry_of(key)
            .expect("the entry should be live")
            .instant()
    }

    #[test]
    fn entry_expires_when_the_storage_drops_it() {
        let store = create_test_store();
        store
            .push("key", json!("value"), Some(StdDuration::from_secs(60)))
            .expect("the value should be stored");

        let entry = store.get_entry("key").expect("the entry should be live");

        assert_eq!(
            entry.expires_at,
            Some(stored_expiry(&store, "key")),
            "the entry should report the instant the storage drops it"
        );
        assert_eq!(
            entry.expires_at,
            Some(entry.created_at + ChronoDuration::seconds(60)),
            "the expiry should be the TTL after creation"
        );
    }

    #[test]
    fn metric_reads_keep_the_expiry() {
        let config = DataStoreConfig {
            enable_metrics: true,
            ..Default::default()
        };
        let store = DataStore::new(config, Arc::new(MetricsCollector::new(MetricsMode::Local)))
            .expect("should create store");
        store
            .push("key", json!("value"), Some(StdDuration::from_secs(60)))
            .expect("the value should be stored");
        let pushed = stored_expiry(&store, "key");

        for _ in 0..3 {
            store.get_entry("key").expect("the entry should be live");
        }

        assert_eq!(
            stored_expiry(&store, "key"),
            pushed,
            "reads should not move the expiry"
        );
        let stored = store
            .storage
            .read()
            .expect(RWLOCK_EXPECT_MESSAGE)
            .get("key")
            .expect("the entry should be live")
            .access_count;
        assert_eq!(stored, 3, "each read should count in the stored entry");
    }
}
