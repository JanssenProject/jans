/*
 * This software is available under the MIT License
 * See https://github.com/uzyn/sparkv/blob/main/LICENSE for full text.
 *
 * Copyright (c) 2024 U-Zyn Chua
 */

use super::expires_at::ExpiresAt;
use super::kventry::KvEntry;

/// Ordered by expiry, then key: the set holds one entry per key, and its first
/// entry expires next.
#[derive(Debug, Clone, PartialEq, Eq, PartialOrd, Ord)]
pub(super) struct ExpEntry {
    pub(super) expired_at: ExpiresAt,
    pub(super) key: String,
}

impl ExpEntry {
    pub(super) fn from_kv_entry<T>(kv_entry: &KvEntry<T>) -> Self {
        Self {
            key: kv_entry.key.clone(),
            expired_at: kv_entry.expired_at,
        }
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
        let kv_entry = KvEntry::new("keyFromKV", "value from KV", expired_at, Vec::new());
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
    fn earlier_expiry_comes_first() {
        let soon = expiring_in("b", Duration::seconds(10));
        let late = expiring_in("a", Duration::seconds(8000));
        assert!(
            soon < late,
            "the earlier expiry should sort first, whatever the key"
        );
    }

    #[test]
    fn same_expiry_orders_by_key() {
        let expired_at = ExpiresAt::after(Utc::now(), Duration::seconds(10)).expect("positive");
        let a = ExpEntry {
            expired_at,
            key: "a".into(),
        };
        let b = ExpEntry {
            expired_at,
            key: "b".into(),
        };
        assert!(a < b, "the same expiry should order by key");
        assert_ne!(a, b, "entries for two keys are not equal");
    }
}
