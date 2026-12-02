/*
 * This software is available under the MIT License
 * See https://github.com/uzyn/sparkv/blob/main/LICENSE for full text.
 *
 * Copyright (c) 2024 U-Zyn Chua
 */

use super::expires_at::ExpiresAt;
use super::kventry::KvEntry;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ExpEntry {
    pub key: String,
    pub expired_at: ExpiresAt,
}

impl ExpEntry {
    pub fn from_kv_entry<T>(kv_entry: &KvEntry<T>) -> Self {
        Self {
            key: kv_entry.key.clone(),
            expired_at: kv_entry.expired_at,
        }
    }
}

impl Ord for ExpEntry {
    // Match in opposite direction (min-heap), so that the smallest element is at the top.
    fn cmp(&self, other: &Self) -> std::cmp::Ordering {
        match self.expired_at.cmp(&other.expired_at) {
            std::cmp::Ordering::Less => std::cmp::Ordering::Greater,
            std::cmp::Ordering::Equal => std::cmp::Ordering::Equal,
            std::cmp::Ordering::Greater => std::cmp::Ordering::Less,
        }
    }
}

impl PartialOrd for ExpEntry {
    fn partial_cmp(&self, other: &Self) -> Option<std::cmp::Ordering> {
        Some(self.cmp(other))
    }
}

#[cfg(test)]
mod tests {
    use chrono::{Duration, Utc};

    use super::*;

    fn expiring_in(key: &str, ttl: Duration) -> ExpEntry {
        ExpEntry {
            key: key.into(),
            expired_at: ExpiresAt::after(Utc::now(), ttl).expect("a positive TTL"),
        }
    }

    #[test]
    fn test_from_kventry() {
        let expired_at = ExpiresAt::after(Utc::now(), Duration::seconds(10)).expect("positive");
        let kv_entry = KvEntry::new("keyFromKV", "value from KV", expired_at);
        let exp_item = ExpEntry::from_kv_entry(&kv_entry);
        assert_eq!(
            exp_item.key, "keyFromKV",
            "ExpEntry key should match KvEntry key"
        );
        assert_eq!(
            exp_item.expired_at, kv_entry.expired_at,
            "ExpEntry expiry should match KvEntry expiry"
        );
    }

    #[test]
    fn test_cmp() {
        let item_small = expiring_in("k1", Duration::seconds(10));
        let item_big = expiring_in("k2", Duration::seconds(8000));
        assert!(
            item_small > item_big,
            "min-heap: smaller TTL should be greater in ordering"
        );
        assert!(
            item_big < item_small,
            "min-heap: larger TTL should be smaller in ordering"
        );
    }
}
