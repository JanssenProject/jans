/*
 * This software is available under the MIT License
 * See https://github.com/uzyn/sparkv/blob/main/LICENSE for full text.
 *
 * Copyright (c) 2024 U-Zyn Chua
 */
use std::collections::{BTreeMap, BTreeSet, HashMap};
use std::num::NonZeroUsize;

mod config;
mod error;
mod expentry;
mod expires_at;
mod index;
mod item_size;
mod kventry;
mod map;

pub(crate) use config::Config;
pub(crate) use error::Error;
use expentry::ExpEntry;
pub(crate) use expires_at::{ExpiresAt, InvalidTtl};
use index::HashMapIndex;
pub(crate) use item_size::ItemSize;
use kventry::KvEntry;
use map::{Inserted, Map};

use chrono::Utc;

/// BTreeMap-backed `SparKV`. Provides sorted iteration for consumers like `MemoryLogger`.
pub(crate) type BTreeSparKV<T> = SparKV<BTreeMap<String, KvEntry<T>>, T>;

/// HashMap-backed `SparKV`. Provides O(1) lookups for consumers that do not need sorted iteration.
pub(crate) type HashMapSparKV<T> = SparKV<HashMap<String, KvEntry<T>, ahash::RandomState>, T>;

pub(crate) struct SparKV<M, T>
where
    M: Map<T>,
{
    config: Config,
    data: M,
    index: HashMapIndex,
    /// One entry per stored key, earliest expiry first.
    expiries: BTreeSet<ExpEntry>,
    item_size_limit: ItemSizeLimit<T>,
}

/// A live entry from [`SparKV::iter`] (borrowed) or [`SparKV::drain`] (owned).
pub(crate) struct KeyValue<K, V> {
    pub(crate) key: K,
    pub(crate) value: V,
}

/// The limit and how to measure a value come together, so a limit always has a sizer.
enum ItemSizeLimit<T> {
    Unlimited,
    Max {
        bytes: NonZeroUsize,
        size_of: fn(&T) -> usize,
    },
}

impl<M, T> SparKV<M, T>
where
    M: Map<T>,
{
    /// A store with no item-size limit.
    #[must_use]
    pub(crate) fn new(config: Config) -> Self {
        Self::with_item_size_limit(config, ItemSizeLimit::Unlimited)
    }

    /// A store that refuses a value whose [`ItemSize`] is over `max` bytes.
    #[must_use]
    pub(crate) fn with_max_item_size(config: Config, max: NonZeroUsize) -> Self
    where
        T: ItemSize,
    {
        let limit = ItemSizeLimit::Max {
            bytes: max,
            size_of: T::item_size,
        };
        Self::with_item_size_limit(config, limit)
    }

    fn with_item_size_limit(config: Config, item_size_limit: ItemSizeLimit<T>) -> Self {
        SparKV {
            config,
            data: M::new(),
            expiries: BTreeSet::new(),
            index: HashMapIndex::new(),
            item_size_limit,
        }
    }

    /// Stores `value` until `expired_at`, which the caller builds so it owns the TTL
    /// and can store the same instant next to the value. An overwrite replaces the index keys.
    pub(crate) fn set(
        &mut self,
        key: &str,
        value: T,
        expired_at: ExpiresAt,
        index_keys: Vec<String>,
    ) -> Result<(), Error> {
        self.clear_expired_if_auto();
        self.ensure_item_size(&value)?;
        self.ensure_max_ttl(expired_at)?;
        // Refused before eviction, so a dead entry never takes a live one's place.
        if !expired_at.is_live(Utc::now()) {
            return Err(Error::Expired);
        }

        if let Err(err) = self.ensure_capacity_ignore_key(key) {
            // check if we have no capacity and config parameter is active
            // we remove last element, like lru cache
            if err == Error::CapacityExceeded && self.config.earliest_expiration_eviction {
                self.remove_last();
                // If nothing could be evicted (or invariants are broken), keep signaling capacity error.
                self.ensure_capacity_ignore_key(key)?;
            } else {
                return Err(err);
            }
        }

        let item = KvEntry::new(key, value, expired_at, index_keys);
        let exp_entry = ExpEntry::from_kv_entry(&item);

        let Inserted { stored, replaced } = self.data.insert(key.to_owned(), item);
        // Unindex the old entry before indexing the new one, so an index key in both stays.
        if let Some(replaced) = replaced {
            for index_key in &replaced.index_keys {
                self.index.remove(index_key, key);
            }
            self.expiries.remove(&ExpEntry {
                expired_at: replaced.expired_at,
                key: replaced.key,
            });
        }
        self.expiries.insert(exp_entry);
        for index_key in &stored.index_keys {
            self.index.add(index_key, key);
        }
        Ok(())
    }

    /// The value, if the entry has not expired.
    #[must_use]
    pub(crate) fn get(&self, key: &str) -> Option<&T> {
        Some(&self.get_item(key)?.value)
    }

    /// The entry, if it has not expired.
    #[must_use]
    fn get_item(&self, key: &str) -> Option<&KvEntry<T>> {
        let item = self.data.get(key)?;
        item.expired_at.is_live(Utc::now()).then_some(item)
    }

    /// The value of a live entry, to change in place. Its expiry and index keys stay,
    /// and the new value is not checked against the item-size limit.
    pub(crate) fn get_mut(&mut self, key: &str) -> Option<&mut T> {
        let item = self.data.get_mut(key)?;
        item.expired_at
            .is_live(Utc::now())
            .then_some(&mut item.value)
    }

    /// The keys of entries that have not expired.
    #[must_use]
    pub(crate) fn get_keys(&self) -> Vec<String> {
        self.iter().map(|entry| entry.key.to_owned()).collect()
    }

    /// The entries that have not expired.
    pub(crate) fn iter(&self) -> impl Iterator<Item = KeyValue<&str, &T>> {
        let now = Utc::now();
        self.data
            .values()
            .filter(move |entry| entry.expired_at.is_live(now))
            .map(|entry| KeyValue {
                key: entry.key.as_str(),
                value: &entry.value,
            })
    }

    /// Empties the container and yields the entries that had
    /// not expired; expired entries are dropped with the rest.
    pub(crate) fn drain(&mut self) -> impl Iterator<Item = KeyValue<String, T>> + use<M, T> {
        self.expiries.clear();
        self.index.clear();
        let now = Utc::now();
        std::mem::replace(&mut self.data, M::new())
            .into_values()
            .filter(move |entry| entry.expired_at.is_live(now))
            .map(|entry| KeyValue {
                key: entry.key,
                value: entry.value,
            })
    }

    /// Removes `key`, expired or not, and returns its value.
    pub(crate) fn remove(&mut self, key: &str) -> Option<T> {
        let KvEntry {
            key,
            value,
            expired_at,
            ..
        } = self.remove_entry(key)?;
        self.expiries.remove(&ExpEntry { expired_at, key });
        Some(value)
    }

    /// Removes `key` from the map and the index; the caller removes its expiry.
    fn remove_entry(&mut self, key: &str) -> Option<KvEntry<T>> {
        let item = self.data.remove(key)?;
        for index_key in &item.index_keys {
            self.index.remove(index_key, key);
        }
        Some(item)
    }

    /// Entries stored, including expired ones not yet purged: counting only live
    /// entries would scan the whole map.
    #[must_use]
    pub(crate) fn len(&self) -> usize {
        self.data.len()
    }

    /// Whether nothing is stored, including expired entries not yet purged.
    #[must_use]
    pub(crate) fn is_empty(&self) -> bool {
        self.data.is_empty()
    }

    /// Removes the entry that expires first, even if it is live.
    /// Is used when [`Config::earliest_expiration_eviction`] is true
    fn remove_last(&mut self) {
        if let Some(first) = self.expiries.pop_first() {
            self.remove_entry(&first.key);
        }
    }

    pub(crate) fn clear_expired(&mut self) -> usize {
        let now = Utc::now();
        let mut cleared_count: usize = 0;
        while self
            .expiries
            .first()
            .is_some_and(|first| !first.expired_at.is_live(now))
            && let Some(expired) = self.expiries.pop_first()
        {
            self.remove_entry(&expired.key);
            cleared_count += 1;
        }
        cleared_count
    }

    /// Values of entries under `index_key` that have not expired, sorted by key.
    pub(crate) fn get_by_index_key(&self, index_key: &str) -> impl Iterator<Item = &T> {
        let now = Utc::now();
        self.index.get(index_key).filter_map(move |key| {
            let entry = self.data.get(key)?;
            entry.expired_at.is_live(now).then_some(&entry.value)
        })
    }

    /// Removes every entry under `index_key`, expired ones included, and returns how many.
    pub(crate) fn remove_by_index(&mut self, index_key: &str) -> usize {
        let keys = self.index.take(index_key);
        keys.iter().filter_map(|key| self.remove(key)).count()
    }

    /// Empty the container. That is, remove all key-values and expiries.
    pub(crate) fn clear(&mut self) {
        self.data.clear();
        self.expiries.clear();
        self.index.clear();
    }

    fn clear_expired_if_auto(&mut self) {
        if self.config.auto_clear_expired {
            self.clear_expired();
        }
    }

    fn ensure_capacity(&self) -> Result<(), Error> {
        if self.config.max_items == 0 {
            // no limit
            return Ok(());
        }

        if self.len() >= self.config.max_items {
            return Err(Error::CapacityExceeded);
        }
        Ok(())
    }

    fn ensure_capacity_ignore_key(&self, key: &str) -> Result<(), Error> {
        // An overwrite does not grow the map, even when the old entry has expired.
        if self.data.contains_key(key) {
            return Ok(());
        }
        self.ensure_capacity()
    }

    fn ensure_item_size(&self, value: &T) -> Result<(), Error> {
        match self.item_size_limit {
            ItemSizeLimit::Max { bytes, size_of } if size_of(value) > bytes.get() => {
                Err(Error::ItemSizeExceeded)
            },
            ItemSizeLimit::Unlimited | ItemSizeLimit::Max { .. } => Ok(()),
        }
    }

    fn ensure_max_ttl(&self, expired_at: ExpiresAt) -> Result<(), Error> {
        if expired_at.ttl() > self.config.max_ttl {
            return Err(Error::TtlTooLong);
        }
        Ok(())
    }
}

impl<M, T> Default for SparKV<M, T>
where
    M: Map<T>,
{
    fn default() -> Self {
        Self::new(Config::default())
    }
}

#[cfg(test)]
mod tests;

#[cfg(test)]
mod test_json_value;
