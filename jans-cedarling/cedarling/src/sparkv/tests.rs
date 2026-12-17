// This software is available under the Apache-2.0 license.
// See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
//
// Copyright (c) 2024, Gluu, Inc.

use chrono::Duration;

use super::*;

impl ItemSize for String {
    fn item_size(&self) -> usize {
        self.len()
    }
}

fn expiry_in(ttl: Duration) -> ExpiresAt {
    ExpiresAt::after(Utc::now(), ttl).expect("a positive TTL")
}

/// Far enough ahead that no test outlives it.
fn later() -> ExpiresAt {
    expiry_in(Duration::minutes(5))
}

impl<M: Map<T>, T> SparKV<M, T> {
    /// For tests outside sparkv that check the expiry a user stored.
    pub(crate) fn expiry_of(&self, key: &str) -> Option<ExpiresAt> {
        Some(self.get_item(key)?.expired_at)
    }
}

macro_rules! sparkv_tests {
    ($sparkv_type:ty) => {
        #[test]
        fn test_sparkv_config() {
            let config: Config = Config::new();
            assert_eq!(
                config.max_items, 10_000,
                "default max_items should be 10_000"
            );
            assert_eq!(
                config.max_ttl,
                Duration::seconds(60 * 60),
                "default max_ttl should be 1 hour"
            );
        }

        #[test]
        fn test_sparkv_new_with_config() {
            let config: Config = Config::new();
            let sparkv = <$sparkv_type>::new(config);
            assert_eq!(
                sparkv.config, config,
                "sparkv should use the provided config"
            );
        }

        #[test]
        fn test_len_is_empty() {
            let mut sparkv = <$sparkv_type>::default();
            assert_eq!(sparkv.len(), 0, "new sparkv should have length 0");
            assert!(sparkv.is_empty(), "new sparkv should be empty");

            _ = sparkv.set("keyA", "value".to_string(), later(), Vec::new());
            assert_eq!(sparkv.len(), 1, "after insert, length should be 1");
            assert!(
                !sparkv.is_empty(),
                "after insert, sparkv should not be empty"
            );
        }

        #[test]
        fn test_set_get() {
            let mut sparkv = <$sparkv_type>::default();
            _ = sparkv.set("keyA", "value".into(), later(), Vec::new());
            assert_eq!(
                sparkv.get("keyA"),
                Some(&String::from("value")),
                "should get back the inserted value"
            );
            assert_eq!(sparkv.expiries.len(), 1, "should have one expiry entry");

            // Overwrite the value
            _ = sparkv.set("keyA", "value2".into(), later(), Vec::new());
            assert_eq!(
                sparkv.get("keyA"),
                Some(&String::from("value2")),
                "overwritten value should be returned"
            );
            assert_eq!(
                sparkv.expiries.len(),
                1,
                "an overwrite should replace the key's expiry"
            );

            assert!(
                sparkv.get("non-existent").is_none(),
                "non-existent key should return None"
            );
        }

        #[test]
        fn test_get_item() {
            let mut sparkv = <$sparkv_type>::default();
            let item = KvEntry::new("keyARaw", "value99".to_string(), later(), Vec::new());
            sparkv.data.insert(item.key.clone(), item);
            let get_result = sparkv.get_item("keyARaw");
            let unwrapped = get_result.unwrap();

            assert!(
                get_result.is_some(),
                "get_item should return Some for existing key"
            );
            assert_eq!(unwrapped.key, "keyARaw", "item key should match");
            assert_eq!(
                unwrapped.value,
                "value99".to_string(),
                "item value should match"
            );

            assert!(
                sparkv.get_item("non-existent").is_none(),
                "get_item should return None for missing key"
            );
        }

        #[test]
        fn test_get_item_return_none_if_expired() {
            let mut sparkv = <$sparkv_type>::default();
            // Use milliseconds instead of microseconds for more reliable timing
            let val = "value".to_string();
            _ = sparkv.set(
                "key",
                val,
                expiry_in(Duration::milliseconds(10)),
                Vec::new(),
            );
            assert_eq!(
                sparkv.get("key"),
                Some(&String::from("value")),
                "key should exist before expiration"
            );

            // Sleep longer than TTL to account for timing precision and ensure expiration
            std::thread::sleep(std::time::Duration::from_millis(20));
            assert_eq!(sparkv.get("key"), None, "expired item should return None");
        }

        #[test]
        fn test_set_should_fail_if_capacity_exceeded() {
            let mut config: Config = Config::new();
            config.max_items = 2;

            let mut sparkv = <$sparkv_type>::new(config);
            let mut set_result = sparkv.set("keyA", "value".to_string(), later(), Vec::new());
            set_result.expect("first insert should succeed within capacity");
            assert_eq!(
                sparkv.get("keyA"),
                Some(&String::from("value")),
                "first value should be stored"
            );

            set_result = sparkv.set("keyB", "value2".to_string(), later(), Vec::new());
            set_result.expect("second insert should succeed within capacity");

            set_result = sparkv.set("keyC", "value3".to_string(), later(), Vec::new());
            assert_eq!(
                set_result.unwrap_err(),
                Error::CapacityExceeded,
                "third insert should exceed capacity"
            );
            assert!(
                sparkv.get("keyC").is_none(),
                "keyC should not exist after capacity failure"
            );

            // Overwrite existing key should not err
            set_result = sparkv.set("keyB", "newValue1234".to_string(), later(), Vec::new());
            set_result.expect("overwriting existing key should succeed even at capacity");
            assert_eq!(
                sparkv.get("keyB"),
                Some(&String::from("newValue1234")),
                "overwritten value should be stored"
            );
        }

        #[test]
        fn max_item_size_refuses_only_values_over_it() {
            let max = NonZeroUsize::new(20).expect("20 is not zero");
            let mut sparkv = <$sparkv_type>::with_max_item_size(Config::new(), max);

            assert_eq!(
                Ok(()),
                sparkv.set("exact", "x".repeat(20), later(), Vec::new()),
                "a value of exactly max_item_size should be stored"
            );
            assert_eq!(
                Err(Error::ItemSizeExceeded),
                sparkv.set(
                    "long",
                    "This is a value that exceeds 20 characters".to_string(),
                    later(),
                    Vec::new()
                ),
                "long value exceeding max_item_size should fail"
            );
        }

        #[test]
        fn test_set_with_expiry() {
            let mut sparkv = <$sparkv_type>::default();
            _ = sparkv.set("longest", "value".into(), later(), Vec::new());
            _ = sparkv.set(
                "longer",
                "value".into(),
                expiry_in(Duration::seconds(2)),
                Vec::new(),
            );
            _ = sparkv.set(
                "shorter",
                "value".into(),
                expiry_in(Duration::seconds(1)),
                Vec::new(),
            );

            assert_eq!(
                sparkv.get("longer"),
                Some(&String::from("value")),
                "longer key should be storable"
            );
            assert_eq!(
                sparkv.get("shorter"),
                Some(&String::from("value")),
                "shorter key should be storable"
            );
            assert!(
                sparkv.get_item("longer").unwrap().expired_at
                    > sparkv.get_item("shorter").unwrap().expired_at,
                "longer TTL item should have later expiry than shorter TTL item"
            );
            assert!(
                sparkv.get_item("longest").unwrap().expired_at
                    > sparkv.get_item("longer").unwrap().expired_at,
                "a 5-minute item should have later expiry than shorter TTL item"
            );
        }

        #[test]
        fn test_ensure_max_ttl() {
            let mut config: Config = Config::new();
            config.max_ttl = Duration::seconds(3600);
            let mut sparkv = <$sparkv_type>::new(config);

            let set_result_ok = sparkv.set(
                "shorter",
                "ok".into(),
                expiry_in(Duration::seconds(3599)),
                Vec::new(),
            );
            set_result_ok.expect("TTL within max should succeed");

            let set_result_ok_2 = sparkv.set(
                "exact",
                "ok".into(),
                expiry_in(Duration::seconds(3600)),
                Vec::new(),
            );
            set_result_ok_2.expect("TTL equal to max should succeed");

            let set_result_not_ok = sparkv.set(
                "not",
                "not ok".into(),
                expiry_in(Duration::seconds(3600) + Duration::nanoseconds(1)),
                Vec::new(),
            );
            assert_eq!(
                set_result_not_ok.unwrap_err(),
                Error::TtlTooLong,
                "a TTL one tick over max should fail"
            );
        }

        #[test]
        fn test_delete() {
            let mut sparkv = <$sparkv_type>::default();
            _ = sparkv.set("keyA", "value".to_string(), later(), Vec::new());
            assert_eq!(
                sparkv.get("keyA"),
                Some(&String::from("value")),
                "keyA should exist before delete"
            );
            assert_eq!(sparkv.expiries.len(), 1, "should have one expiry entry");

            let deleted_value = sparkv.remove("keyA");
            assert_eq!(
                deleted_value,
                Some(String::from("value")),
                "pop should return the deleted value"
            );
            assert!(
                sparkv.get("keyA").is_none(),
                "keyA should be gone after pop"
            );
            assert_eq!(
                sparkv.expiries.len(),
                0,
                "pop should remove the key's expiry"
            );
        }

        #[test]
        fn test_clear_expired() {
            let mut config: Config = Config::new();
            config.auto_clear_expired = false;
            let mut sparkv = <$sparkv_type>::new(config);
            _ = sparkv.set(
                "not-yet-expired",
                "v".into(),
                expiry_in(Duration::seconds(90)),
                Vec::new(),
            );
            _ = sparkv.set(
                "expiring",
                "value".into(),
                expiry_in(Duration::milliseconds(10)),
                Vec::new(),
            );
            _ = sparkv.set(
                "not-expired",
                "value".into(),
                expiry_in(Duration::seconds(60)),
                Vec::new(),
            );
            std::thread::sleep(std::time::Duration::from_millis(20));
            assert_eq!(
                sparkv.len(),
                3,
                "should have 3 items before clearing expired"
            );

            let cleared_count = sparkv.clear_expired();
            assert_eq!(
                cleared_count, 1,
                "should have cleared exactly 1 expired item"
            );
            assert_eq!(
                sparkv.len(),
                2,
                "should have 2 items after clearing expired"
            );

            assert_eq!(
                sparkv.clear_expired(),
                0,
                "no more expired items should remain"
            );
        }

        #[test]
        fn test_clear_expired_with_overwritten_key() {
            let mut config: Config = Config::new();
            config.auto_clear_expired = false;
            let mut sparkv = <$sparkv_type>::new(config);
            _ = sparkv.set(
                "no-longer",
                "value".into(),
                expiry_in(Duration::milliseconds(10)),
                Vec::new(),
            );
            _ = sparkv.set(
                "no-longer",
                "v".into(),
                expiry_in(Duration::seconds(90)),
                Vec::new(),
            );
            _ = sparkv.set(
                "not-expired",
                "value".into(),
                expiry_in(Duration::seconds(60)),
                Vec::new(),
            );
            std::thread::sleep(std::time::Duration::from_millis(20));
            assert_eq!(
                sparkv.expiries.len(),
                2,
                "overwriting a key should replace its old expiry"
            );
            assert_eq!(sparkv.len(), 2, "should have 2 unique keys");

            let cleared_count = sparkv.clear_expired();
            assert_eq!(
                cleared_count, 0,
                "overwritten entry should no longer be expiring"
            );
            assert_eq!(
                sparkv.expiries.len(),
                2,
                "both live keys should keep their expiry"
            );
            assert_eq!(sparkv.len(), 2, "items should not be deleted");
        }

        #[test]
        fn test_capacity_disabled() {
            let mut config: Config = Config::new();
            config.max_items = 0; // disabled
            let mut sparkv = <$sparkv_type>::new(config);

            // Should be able to add unlimited items
            for i in 0..1000 {
                sparkv
                    .set(&format!("key{i}"), format!("value{i}"), later(), Vec::new())
                    .unwrap();
            }
            assert_eq!(
                sparkv.len(),
                1000,
                "should be able to add 1000 items when capacity is disabled"
            );
        }

        #[test]
        fn new_has_no_item_size_limit() {
            let mut sparkv = <$sparkv_type>::new(Config::new());

            sparkv
                .set("huge", "a".repeat(1_000_000), later(), Vec::new())
                .expect("a store built with `new` should take a value of any size");
            assert_eq!(sparkv.len(), 1, "the huge value should be stored");
        }

        #[test]
        fn test_clear_expired_with_auto_clear_expired_enabled() {
            let mut config: Config = Config::new();
            config.auto_clear_expired = true; // explicitly setting it to true
            let mut sparkv = <$sparkv_type>::new(config);
            _ = sparkv.set(
                "no-longer",
                "value".into(),
                expiry_in(Duration::milliseconds(10)),
                Vec::new(),
            );
            _ = sparkv.set(
                "no-longer",
                "v".into(),
                expiry_in(Duration::seconds(90)),
                Vec::new(),
            );
            std::thread::sleep(std::time::Duration::from_millis(20));
            _ = sparkv.set(
                "not-expired",
                "value".into(),
                expiry_in(Duration::seconds(60)),
                Vec::new(),
            );
            assert_eq!(
                sparkv.expiries.len(),
                2,
                "the overwrite should have replaced the expiring entry"
            );
            assert_eq!(sparkv.len(), 2, "should have 2 items after auto clear");

            // auto clear 2
            _ = sparkv.set(
                "new-",
                "value".into(),
                expiry_in(Duration::seconds(60)),
                Vec::new(),
            );
            assert_eq!(
                sparkv.expiries.len(),
                3,
                "new set should add a new expiry entry"
            );
            assert_eq!(sparkv.len(), 3, "new set should add a new item");
        }

        #[test]
        fn iterator() {
            let mut sparkv = <$sparkv_type>::default();
            sparkv
                .set("this", "town".into(), later(), Vec::new())
                .unwrap();
            sparkv
                .set("woo", "oooo".into(), later(), Vec::new())
                .unwrap();
            sparkv
                .set("is", "coming".into(), later(), Vec::new())
                .unwrap();
            sparkv.set("like", "a".into(), later(), Vec::new()).unwrap();
            sparkv
                .set("ghost", "town".into(), later(), Vec::new())
                .unwrap();
            sparkv
                .set("oh", "yeah".into(), later(), Vec::new())
                .unwrap();

            let iter = sparkv.iter();
            assert!(!sparkv.is_empty(), "sparkv should be not empty");
            assert_eq!(
                sparkv.get("ghost").unwrap(),
                "town",
                "ghost value should be correct"
            );

            let mut entries: Vec<_> = iter.collect();
            entries.sort_by(|a, b| a.key.cmp(&b.key));
            let keys: Vec<&str> = entries.iter().map(|entry| entry.key.as_ref()).collect();
            let values: Vec<&str> = entries.iter().map(|entry| entry.value.as_ref()).collect();
            assert_eq!(
                keys,
                ["ghost", "is", "like", "oh", "this", "woo"],
                "iterator should return sorted keys"
            );
            assert_eq!(
                values,
                vec!["town", "coming", "a", "yeah", "town", "oooo"],
                "iterator should return values in key order"
            );
        }

        #[test]
        fn drain() {
            let mut sparkv = <$sparkv_type>::default();
            sparkv
                .set("this", "town".into(), later(), Vec::new())
                .unwrap();
            sparkv
                .set("woo", "oooo".into(), later(), Vec::new())
                .unwrap();
            sparkv
                .set("is", "coming".into(), later(), Vec::new())
                .unwrap();
            sparkv.set("like", "a".into(), later(), Vec::new()).unwrap();
            sparkv
                .set("ghost", "town".into(), later(), Vec::new())
                .unwrap();
            sparkv
                .set("oh", "yeah".into(), later(), Vec::new())
                .unwrap();

            let iter = sparkv.drain();
            assert!(sparkv.is_empty(), "sparkv should be empty");

            let mut entries: Vec<_> = iter.collect();
            entries.sort_by(|a, b| a.key.cmp(&b.key));
            let keys: Vec<&str> = entries.iter().map(|entry| entry.key.as_ref()).collect();
            let values: Vec<&str> = entries.iter().map(|entry| entry.value.as_ref()).collect();
            assert_eq!(
                keys,
                ["ghost", "is", "like", "oh", "this", "woo"],
                "drain should return sorted keys"
            );
            assert_eq!(
                values,
                vec!["town", "coming", "a", "yeah", "town", "oooo"],
                "drain should return values in key order"
            );
        }

        #[test]
        fn earliest_expiry_is_first_in_the_expiry_set() {
            let mut sparkv = <$sparkv_type>::default();

            // Add items with different TTLs
            sparkv
                .set(
                    "short",
                    "short_value".into(),
                    expiry_in(Duration::seconds(1)),
                    Vec::new(),
                )
                .unwrap();
            sparkv
                .set(
                    "medium",
                    "medium_value".into(),
                    expiry_in(Duration::seconds(5)),
                    Vec::new(),
                )
                .unwrap();
            sparkv
                .set(
                    "long",
                    "long_value".into(),
                    expiry_in(Duration::seconds(10)),
                    Vec::new(),
                )
                .unwrap();

            assert_eq!(
                sparkv.expiries.first().map(|first| first.key.as_str()),
                Some("short"),
                "the shortest TTL should expire first"
            );
        }

        #[test]
        fn test_get_keys() {
            let mut sparkv = <$sparkv_type>::default();
            assert_eq!(
                sparkv.get_keys(),
                Vec::<String>::new(),
                "empty sparkv should return empty keys"
            );

            sparkv
                .set("key1", "value1".into(), later(), Vec::new())
                .unwrap();
            sparkv
                .set("key2", "value2".into(), later(), Vec::new())
                .unwrap();
            sparkv
                .set("key3", "value3".into(), later(), Vec::new())
                .unwrap();

            let mut keys = sparkv.get_keys();
            keys.sort();

            assert_eq!(
                keys,
                vec!["key1", "key2", "key3"],
                "should return all inserted keys"
            );
        }

        #[test]
        fn test_get_by_index_key() {
            let mut sparkv = <$sparkv_type>::default();

            // Add items with same index
            sparkv
                .set(
                    "key1",
                    "value1".into(),
                    later(),
                    vec!["common_index".to_string()],
                )
                .unwrap();
            sparkv
                .set(
                    "key2",
                    "value2".into(),
                    later(),
                    vec!["common_index".to_string()],
                )
                .unwrap();
            sparkv
                .set(
                    "key3",
                    "value3".into(),
                    later(),
                    vec!["common_index".to_string()],
                )
                .unwrap();

            // Add item with different index
            sparkv
                .set(
                    "key4",
                    "value4".into(),
                    later(),
                    vec!["other_index".to_string()],
                )
                .unwrap();

            // Get by common index
            let common_results: Vec<_> = sparkv.get_by_index_key("common_index").collect();
            assert_eq!(
                common_results.len(),
                3,
                "common index should return 3 items"
            );
            assert!(
                common_results.contains(&&"value1".to_string()),
                "common index should contain value1"
            );
            assert!(
                common_results.contains(&&"value2".to_string()),
                "common index should contain value2"
            );
            assert!(
                common_results.contains(&&"value3".to_string()),
                "common index should contain value3"
            );

            // Get by other index
            let other_results: Vec<_> = sparkv.get_by_index_key("other_index").collect();
            assert_eq!(
                other_results,
                vec![&"value4".to_string()],
                "other index should return value4"
            );

            // Get by non-existent index
            let non_existent_results: Vec<_> = sparkv.get_by_index_key("non_existent").collect();
            assert_eq!(
                non_existent_results,
                Vec::<&String>::new(),
                "non-existent index should return empty"
            );
        }

        #[test]
        fn test_remove_by_index() {
            let mut sparkv = <$sparkv_type>::default();

            // Add items with same index
            sparkv
                .set(
                    "key1",
                    "value1".into(),
                    later(),
                    vec!["index_to_remove".to_string()],
                )
                .unwrap();
            sparkv
                .set(
                    "key2",
                    "value2".into(),
                    later(),
                    vec!["index_to_remove".to_string()],
                )
                .unwrap();
            sparkv
                .set(
                    "key3",
                    "value3".into(),
                    later(),
                    vec!["other_index".to_string()],
                )
                .unwrap();
            sparkv
                .set(
                    "key4",
                    "value4".into(),
                    later(),
                    vec!["index_to_remove".to_string()],
                )
                .unwrap();

            assert_eq!(sparkv.len(), 4, "should have 4 items before removal");

            // Remove by index
            let removed_count = sparkv.remove_by_index("index_to_remove");
            assert_eq!(removed_count, 3, "should remove 3 items by index");
            assert_eq!(sparkv.len(), 1, "should have 1 item after removal");

            // Verify remaining item
            assert!(
                sparkv.get("key3").is_some(),
                "key3 with different index should remain"
            );
            assert_eq!(
                sparkv.get("key3"),
                Some(&"value3".to_string()),
                "key3 value should be unchanged"
            );

            // Remove by non-existent index
            let removed_count = sparkv.remove_by_index("non_existent");
            assert_eq!(removed_count, 0, "non-existent index should remove nothing");
            assert_eq!(sparkv.len(), 1, "length should remain unchanged");
        }

        #[test]
        fn overwrite_replaces_the_index_keys() {
            let mut sparkv = <$sparkv_type>::default();
            sparkv
                .set("k", "v1".into(), later(), vec!["tag_a".into()])
                .expect("the first write should be stored");
            sparkv
                .set("k", "v2".into(), later(), vec!["tag_b".into()])
                .expect("the overwrite should be stored");

            assert!(
                sparkv.get_by_index_key("tag_a").next().is_none(),
                "the old index key should no longer find the entry"
            );
            assert_eq!(
                sparkv.get_by_index_key("tag_b").collect::<Vec<_>>(),
                [&"v2".to_string()],
                "the new index key should find the new value"
            );
        }

        #[test]
        fn overwrite_with_the_same_index_key_keeps_it() {
            let mut sparkv = <$sparkv_type>::default();
            sparkv
                .set("k", "v1".into(), later(), vec!["tag".into()])
                .expect("the first write should be stored");
            sparkv
                .set("k", "v2".into(), later(), vec!["tag".into()])
                .expect("the overwrite should be stored");

            assert_eq!(
                sparkv.get_by_index_key("tag").collect::<Vec<_>>(),
                [&"v2".to_string()],
                "an index key in both writes should still find the entry"
            );
            assert_eq!(
                sparkv.remove_by_index("tag"),
                1,
                "the overwritten key should be removed once"
            );
            assert!(
                sparkv.is_empty(),
                "nothing should be left after the removal"
            );
        }

        #[test]
        fn primary_key_is_not_an_index_key() {
            let mut sparkv = <$sparkv_type>::default();
            sparkv
                .set("tag", "primary".into(), later(), Vec::new())
                .expect("the entry keyed `tag` should be stored");
            sparkv
                .set("other", "indexed".into(), later(), vec!["tag".into()])
                .expect("the entry indexed under `tag` should be stored");

            assert_eq!(
                sparkv.get_by_index_key("tag").collect::<Vec<_>>(),
                [&"indexed".to_string()],
                "an index lookup should not find an entry by its primary key"
            );
            assert_eq!(
                sparkv.remove_by_index("tag"),
                1,
                "only the entry indexed under `tag` should be removed"
            );
            assert_eq!(
                sparkv.get("tag"),
                Some(&"primary".to_string()),
                "the entry keyed `tag` should stay"
            );
        }

        #[test]
        fn test_clear() {
            let mut sparkv = <$sparkv_type>::default();

            // Add items
            sparkv
                .set("key1", "value1".into(), later(), vec!["index1".to_string()])
                .unwrap();
            sparkv
                .set("key2", "value2".into(), later(), vec!["index2".to_string()])
                .unwrap();
            sparkv
                .set("key3", "value3".into(), later(), vec!["index3".to_string()])
                .unwrap();

            assert_eq!(sparkv.len(), 3, "should have 3 items before clear");
            assert!(
                !sparkv.is_empty(),
                "sparkv should not be empty before clear"
            );

            // Clear all
            sparkv.clear();

            assert_eq!(sparkv.len(), 0, "sparkv should be empty after clear");
            assert!(sparkv.is_empty(), "is_empty should return true after clear");

            // Verify indexes are also cleared
            let index_results: Vec<_> = sparkv.get_by_index_key("index1").collect();
            assert_eq!(
                index_results,
                Vec::<&String>::new(),
                "indexes should also be cleared"
            );
        }

        #[test]
        fn test_default_implementation() {
            let sparkv = <$sparkv_type>::default();
            assert_eq!(sparkv.len(), 0, "default Sparkv should be empty");
            assert!(sparkv.is_empty(), "default Sparkv should be empty");

            // Verify it has default config
            assert_eq!(
                sparkv.config.max_items, 10_000,
                "default config should have 10_000 max_items"
            );
        }

        #[test]
        fn test_set_with_index_keys() {
            let mut sparkv = <$sparkv_type>::default();

            // Set with multiple index keys
            let index_keys = vec![
                "index1".to_string(),
                "index2".to_string(),
                "index3".to_string(),
            ];
            sparkv
                .set("key1", "value1".into(), later(), index_keys)
                .unwrap();

            // Verify all indexes work
            let index1_results: Vec<_> = sparkv.get_by_index_key("index1").collect();
            let index2_results: Vec<_> = sparkv.get_by_index_key("index2").collect();
            let index3_results: Vec<_> = sparkv.get_by_index_key("index3").collect();

            assert_eq!(
                index1_results,
                vec![&"value1".to_string()],
                "index1 should return value1"
            );
            assert_eq!(
                index2_results,
                vec![&"value1".to_string()],
                "index2 should return value1"
            );
            assert_eq!(
                index3_results,
                vec![&"value1".to_string()],
                "index3 should return value1"
            );
        }

        #[test]
        fn test_earliest_expiration_eviction() {
            let mut config: Config = Config::new();
            config.max_items = 2;
            config.earliest_expiration_eviction = true;

            let mut sparkv = <$sparkv_type>::new(config);

            // Add first item with short TTL
            sparkv
                .set(
                    "short",
                    "short_value".into(),
                    expiry_in(Duration::seconds(1)),
                    Vec::new(),
                )
                .unwrap();

            // Add second item with longer TTL
            sparkv
                .set(
                    "long",
                    "long_value".into(),
                    expiry_in(Duration::seconds(10)),
                    Vec::new(),
                )
                .unwrap();

            assert_eq!(sparkv.len(), 2, "should have 2 items before eviction");

            // Try to add third item - should trigger eviction of earliest expiring item
            sparkv
                .set(
                    "new",
                    "new_value".into(),
                    expiry_in(Duration::seconds(5)),
                    Vec::new(),
                )
                .unwrap();

            // "short" should be evicted, "long" and "new" should remain
            assert_eq!(sparkv.len(), 2, "should still have 2 items after eviction");
            assert!(
                sparkv.get("short").is_none(),
                "shortest TTL item should be evicted"
            );
            assert!(sparkv.get("long").is_some(), "long TTL item should remain");
            assert!(sparkv.get("new").is_some(), "new item should exist");
        }

        #[test]
        fn test_auto_clear_with_expired_entry() {
            let mut config: Config = Config::new();
            config.auto_clear_expired = true;
            let mut sparkv = <$sparkv_type>::new(config);

            sparkv
                .set(
                    "expired",
                    "v".into(),
                    expiry_in(Duration::milliseconds(10)),
                    Vec::new(),
                )
                .unwrap();

            std::thread::sleep(std::time::Duration::from_millis(20));

            // This should clear the expired entry without panicking/recursing
            sparkv
                .set("other", "x".into(), later(), Vec::new())
                .unwrap();

            assert!(
                sparkv.get("expired").is_none(),
                "expired entry should be auto-cleared"
            );
            assert!(
                sparkv.get("other").is_some(),
                "newly set entry should exist"
            );
            assert_eq!(
                sparkv.len(),
                1,
                "the expired entry should be purged from storage, not only hidden"
            );
        }

        #[test]
        fn one_expiry_per_stored_key() {
            let mut sparkv = <$sparkv_type>::default();
            for _ in 0..100 {
                sparkv
                    .set("same", "v".into(), later(), Vec::new())
                    .expect("an overwrite should be stored");
            }
            for i in 0..100 {
                let key = format!("gone{i}");
                sparkv
                    .set(&key, "v".into(), later(), Vec::new())
                    .expect("the entry should be stored");
                sparkv.remove(&key).expect("the entry should be removed");
            }

            assert_eq!(sparkv.len(), 1, "only the overwritten key should remain");
            assert_eq!(
                sparkv.expiries.len(),
                1,
                "overwrites and removals should leave no stale expiry"
            );
        }

        #[test]
        fn expired_write_is_refused_before_eviction() {
            let config = Config {
                max_items: 1,
                earliest_expiration_eviction: true,
                ..Config::new()
            };
            let mut sparkv = <$sparkv_type>::new(config);
            sparkv
                .set("live", "v".into(), later(), Vec::new())
                .expect("the live entry should be stored");
            let already_past =
                ExpiresAt::after(Utc::now() - Duration::seconds(2), Duration::seconds(1))
                    .expect("a positive TTL");

            assert_eq!(
                sparkv.set("dead", "v".into(), already_past, Vec::new()),
                Err(Error::Expired),
                "an expiry already past should be refused"
            );
            assert!(
                sparkv.get("live").is_some(),
                "the refused write should not evict a live entry"
            );
        }

        #[test]
        fn max_ttl_checks_the_requested_ttl_not_the_clock() {
            let config = Config {
                max_ttl: Duration::minutes(5),
                ..Config::new()
            };
            let mut sparkv = <$sparkv_type>::new(config);
            // Built from a reading 1 s ahead of `set`'s, as after the clock steps back.
            let built_at = Utc::now() + Duration::seconds(1);
            let at_max = ExpiresAt::after(built_at, config.max_ttl).expect("a positive TTL");
            let over_max = ExpiresAt::after(Utc::now(), config.max_ttl + Duration::seconds(1))
                .expect("a positive TTL");

            sparkv
                .set("at_max", "v".into(), at_max, Vec::new())
                .expect("a TTL of exactly max_ttl should be stored");
            assert_eq!(
                sparkv.set("over_max", "v".into(), over_max, Vec::new()),
                Err(Error::TtlTooLong),
                "a TTL over max_ttl should be refused"
            );
        }

        #[test]
        fn overwrite_with_the_same_expiry_keeps_it() {
            let mut sparkv = <$sparkv_type>::default();
            let expired_at = later();
            for value in ["v1", "v2"] {
                sparkv
                    .set("key", value.into(), expired_at, Vec::new())
                    .expect("the write should be stored");
            }

            assert_eq!(
                sparkv.expiries.first().map(|first| first.key.as_str()),
                Some("key"),
                "the overwrite should keep the key's expiry"
            );
        }

        #[test]
        fn get_mut_changes_the_value_and_keeps_the_entry() {
            let mut sparkv = <$sparkv_type>::default();
            let expired_at = later();
            sparkv
                .set("key", "old".into(), expired_at, vec!["tag".to_string()])
                .expect("the entry should be stored");

            *sparkv.get_mut("key").expect("a live entry can be changed") = "new".into();

            let item = sparkv
                .get_item("key")
                .expect("the entry should still be live");
            assert_eq!(item.value, "new", "the value should change in place");
            assert_eq!(item.expired_at, expired_at, "the expiry should stay");
            assert_eq!(
                sparkv.get_by_index_key("tag").collect::<Vec<_>>(),
                vec!["new"],
                "the index key should still find the entry"
            );
            assert_eq!(
                sparkv.get_mut("missing"),
                None,
                "a missing key has no value"
            );
        }

        #[test]
        fn expired_entry_is_not_read() {
            let mut config: Config = Config::new();
            config.auto_clear_expired = false;
            let mut sparkv = <$sparkv_type>::new(config);
            let tag = vec!["tag".to_string()];
            sparkv
                .set(
                    "expired",
                    "old".into(),
                    expiry_in(Duration::milliseconds(10)),
                    tag.clone(),
                )
                .expect("the expiring entry should be stored");
            sparkv
                .set("live", "new".into(), later(), tag)
                .expect("the live entry should be stored");
            std::thread::sleep(std::time::Duration::from_millis(20));

            assert_eq!(sparkv.get("expired"), None, "get should skip it");
            assert_eq!(sparkv.get_mut("expired"), None, "get_mut should skip it");
            assert!(
                sparkv.get_item("expired").is_none(),
                "get_item should skip it"
            );
            assert_eq!(
                sparkv.get_keys(),
                vec!["live".to_string()],
                "get_keys should skip it"
            );
            assert_eq!(
                sparkv.iter().map(|entry| entry.key).collect::<Vec<_>>(),
                vec!["live"],
                "iter should skip it"
            );
            assert_eq!(
                sparkv.get_by_index_key("tag").collect::<Vec<_>>(),
                vec!["new"],
                "get_by_index_key should skip it"
            );
            assert_eq!(
                sparkv.len(),
                2,
                "len should count an expired entry until it is purged"
            );
            assert_eq!(
                sparkv.drain().map(|entry| entry.key).collect::<Vec<_>>(),
                vec!["live".to_string()],
                "drain should skip it"
            );
        }

        #[test]
        fn overwriting_an_unpurged_expired_key_needs_no_capacity() {
            let mut config: Config = Config::new();
            config.max_items = 1;
            config.auto_clear_expired = false;
            let mut sparkv = <$sparkv_type>::new(config);
            sparkv
                .set(
                    "key",
                    "old".into(),
                    expiry_in(Duration::milliseconds(10)),
                    Vec::new(),
                )
                .expect("the first entry should be stored");
            std::thread::sleep(std::time::Duration::from_millis(20));

            sparkv
                .set("key", "new".into(), later(), Vec::new())
                .expect("an overwrite should not count against capacity");
            assert_eq!(
                sparkv.get("key"),
                Some(&"new".to_string()),
                "the new value is read"
            );
        }
    };
}

mod btree_tests {
    use super::*;

    sparkv_tests!(BTreeSparKV<String>);
}

mod hashmap_tests {
    use super::*;

    sparkv_tests!(HashMapSparKV<String>);
}
