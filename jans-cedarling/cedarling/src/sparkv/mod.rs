/*
 * This software is available under the MIT License
 * See https://github.com/uzyn/sparkv/blob/main/LICENSE for full text.
 *
 * Copyright (c) 2024 U-Zyn Chua
 */
use std::collections::{BTreeMap, BinaryHeap, HashMap};

mod config;
mod error;
mod expentry;
mod expires_at;
mod index;
mod kventry;
mod map;

pub use config::Config;
pub use error::Error;
pub use expentry::ExpEntry;
pub use expires_at::{ExpiresAt, InvalidTtl};
use index::HashMapIndex;
pub use kventry::KvEntry;
pub use map::Map;

use chrono::{DateTime, Utc};

/// BTreeMap-backed `SparKV`. Provides sorted iteration for consumers like `MemoryLogger`.
pub type BTreeSparKV<T> = SparKV<BTreeMap<String, KvEntry<T>>, T>;

/// HashMap-backed `SparKV`. Provides O(1) lookups for consumers that do not need sorted iteration.
pub type HashMapSparKV<T> = SparKV<HashMap<String, KvEntry<T>, ahash::RandomState>, T>;

pub struct SparKV<M, T>
where
    M: Map<T>,
{
    pub config: Config,
    data: M,
    index: HashMapIndex,
    expiries: BinaryHeap<ExpEntry>,
    /// An optional function that calculates the memory size of a value.
    ///
    /// Used by `ensure_item_size`.
    ///
    /// If this function is not provided, the container will enforce
    /// `Config.max_item_size` on the basis of `std::mem::size_of_val` which
    /// probably won't be what you expect.
    size_calculator: Option<fn(&T) -> usize>,
}

/// See the [`SparKV::iter`] function
pub struct Iter<'a, T, M>
where
    M: Map<T> + 'a,
{
    entries: M::Iter<'a>,
    now: DateTime<Utc>,
    // Required for the compiler to prove T: 'a on this struct.
    // The GAT bound `where T: 'a` on Map::Iter<'a> constrains the
    // associated type but does not propagate to Iter's own well-formedness.
    _phantom: std::marker::PhantomData<&'a T>,
}

impl<'a, T, M> Iterator for Iter<'a, T, M>
where
    M: Map<T> + 'a,
{
    type Item = (&'a String, &'a T);

    fn next(&mut self) -> Option<Self::Item> {
        let now = self.now;
        self.entries
            .find(|kventry| kventry.expired_at.is_live(now))
            .map(|kventry| (&kventry.key, &kventry.value))
    }

    fn size_hint(&self) -> (usize, Option<usize>) {
        (0, self.entries.size_hint().1)
    }
}

/// See the [`SparKV::drain`] function
pub struct DrainIter<T, M>
where
    M: Map<T>,
{
    entries: M::IntoIter,
    now: DateTime<Utc>,
}

impl<T, M> Iterator for DrainIter<T, M>
where
    M: Map<T>,
{
    type Item = (String, T);

    fn next(&mut self) -> Option<Self::Item> {
        let now = self.now;
        self.entries
            .find(|kventry| kventry.expired_at.is_live(now))
            .map(|kventry| (kventry.key, kventry.value))
    }

    fn size_hint(&self) -> (usize, Option<usize>) {
        (0, self.entries.size_hint().1)
    }
}

impl<M, T> SparKV<M, T>
where
    M: Map<T>,
{
    #[must_use]
    pub fn new() -> Self {
        let config = Config::new();
        SparKV::with_config(config)
    }

    #[must_use]
    pub fn with_config(config: Config) -> Self {
        SparKV {
            config,
            data: M::new(),
            expiries: BinaryHeap::new(),
            index: HashMapIndex::new(),
            // This will underestimate the size of most things.
            size_calculator: Some(|v| std::mem::size_of_val(v)),
        }
    }

    /// Provide optional size function. See [`SparKV::size_calculator`] comments.
    #[must_use]
    pub fn with_config_and_sizer(config: Config, sizer: Option<fn(&T) -> usize>) -> Self {
        SparKV {
            config,
            data: M::new(),
            expiries: BinaryHeap::new(),
            index: HashMapIndex::new(),
            size_calculator: sizer,
        }
    }

    /// Stores `value` until `expired_at`, which the caller builds so it owns the TTL
    /// and can store the same instant next to the value.
    pub fn set(
        &mut self,
        key: &str,
        value: T,
        expired_at: ExpiresAt,
        index_keys: &[String],
    ) -> Result<(), Error> {
        self.clear_expired_if_auto();
        self.ensure_item_size(&value)?;
        self.ensure_max_ttl(expired_at, Utc::now())?;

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

        let item: KvEntry<T> = KvEntry::new(key, value, expired_at);
        let exp_item: ExpEntry = ExpEntry::from_kv_entry(&item);

        self.expiries.push(exp_item);
        self.index
            .add_key_value(index::IndexKey(key.into()), index::ValueKey(key.into()));
        self.data.insert(key.into(), item);

        for index_key in index_keys {
            self.add_additional_index(key, index_key);
        }
        Ok(())
    }

    /// The value, if the entry has not expired.
    #[must_use]
    pub fn get(&self, key: &str) -> Option<&T> {
        Some(&self.get_item(key)?.value)
    }

    /// The entry, if it has not expired.
    #[must_use]
    pub fn get_item(&self, key: &str) -> Option<&KvEntry<T>> {
        let item = self.data.get(key)?;
        item.expired_at.is_live(Utc::now()).then_some(item)
    }

    /// The value of a live entry, to change in place. Its expiry and index keys stay,
    /// and the new value is not checked against `max_item_size`.
    pub fn get_mut(&mut self, key: &str) -> Option<&mut T> {
        let item = self.data.get_mut(key)?;
        item.expired_at
            .is_live(Utc::now())
            .then_some(&mut item.value)
    }

    #[must_use]
    pub fn get_oldest_key_by_expiration(&self) -> Option<&ExpEntry> {
        self.expiries.peek()
    }

    /// The keys of entries that have not expired.
    #[must_use]
    pub fn get_keys(&self) -> Vec<String> {
        self.iter().map(|(key, _)| key.clone()).collect()
    }

    /// The (key, value) pairs of entries that have not expired.
    #[must_use]
    pub fn iter(&self) -> Iter<'_, T, M> {
        Iter {
            entries: self.data.values(),
            now: Utc::now(),
            _phantom: std::marker::PhantomData,
        }
    }

    /// Empties the container and yields the (key, value) pairs of entries that had
    /// not expired; expired entries are dropped with the rest.
    pub fn drain(&mut self) -> DrainIter<T, M> {
        self.expiries.clear();
        self.index.clear();
        let data_only = std::mem::replace(&mut self.data, M::new());
        DrainIter {
            entries: data_only.into_values(),
            now: Utc::now(),
        }
    }

    pub fn pop(&mut self, key: &str) -> Option<T> {
        let item = self.data.remove(key)?;
        self.index.remove_value_key(&index::ValueKey(item.key));

        // Does not delete expiry entry from BinaryHeap as it's expensive.
        Some(item.value)
    }

    /// Entries stored, including expired ones not yet purged: counting only live
    /// entries would scan the whole map.
    #[must_use]
    pub fn len(&self) -> usize {
        self.data.len()
    }

    /// Whether nothing is stored, including expired entries not yet purged.
    #[must_use]
    pub fn is_empty(&self) -> bool {
        self.data.is_empty()
    }

    /// Whether the key holds an entry that has not expired.
    #[must_use]
    pub fn contains_key(&self, key: &str) -> bool {
        self.get_item(key).is_some()
    }

    /// Removes only last element from expires `BinaryHeap`, even if value is not expired.
    /// Is used when [`Config::earliest_expiration_eviction`] is true
    fn remove_last(&mut self) {
        while let Some(exp_item) = self.expiries.pop() {
            if let Some(kv_entry) = self.data.get(&exp_item.key)
                && kv_entry.key == exp_item.key
                && kv_entry.expired_at == exp_item.expired_at
            {
                self.pop(&exp_item.key);
                return;
            }
        }
    }

    pub fn clear_expired(&mut self) -> usize {
        let now = Utc::now();
        let mut cleared_count: usize = 0;
        while let Some(exp_item) = self.expiries.peek().cloned() {
            if exp_item.expired_at.is_live(now) {
                break;
            }
            let should_pop = match self.data.get(&exp_item.key) {
                Some(kv_entry) => {
                    kv_entry.key == exp_item.key && kv_entry.expired_at == exp_item.expired_at
                },
                None => false,
            };

            if should_pop {
                cleared_count += 1;
                self.pop(&exp_item.key);
            }
            // remove current item from expiries
            self.expiries.pop();
        }
        cleared_count
    }

    /// Add additional index key for an existing value.
    /// If key not found do nothing.
    pub fn add_additional_index(&mut self, key: &str, index_key: &str) {
        if !self.data.contains_key(key) {
            return;
        }
        let value_key = index::ValueKey(key.into());
        self.index
            .add_key_value(index::IndexKey(index_key.into()), value_key);
    }

    /// Values of entries under `index_key` that have not expired, sorted by key.
    pub fn get_by_index_key<'a>(&'a self, index_key: &'a str) -> impl Iterator<Item = &'a T> {
        let mut keys = self
            .index
            .get_by_index_key(&index::IndexKey(index_key.into()))
            .collect::<Vec<_>>();
        keys.sort();

        let now = Utc::now();
        keys.into_iter().filter_map(move |value_key| {
            let entry = self.data.get(&value_key.0)?;
            entry.expired_at.is_live(now).then_some(&entry.value)
        })
    }

    /// Remove all values in database by index key
    pub fn remove_by_index<'a>(&'a mut self, index_key: &'a str) -> usize {
        // keys is cloned to avoid borrowing issues of mutable `self`
        let keys: Vec<_> = self
            .index
            .get_by_index_key(&index::IndexKey(index_key.into()))
            .cloned()
            .collect();

        keys.into_iter().filter_map(|key| self.pop(&key.0)).count()
    }

    /// Empty the container. That is, remove all key-values and expiries.
    pub fn clear(&mut self) {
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
        if self.config.max_item_size == 0 {
            // no limit
            return Ok(());
        }

        if let Some(calc) = self.size_calculator
            && calc(value) > self.config.max_item_size
        {
            return Err(Error::ItemSizeExceeded);
        }
        Ok(())
    }

    fn ensure_max_ttl(&self, expired_at: ExpiresAt, now: DateTime<Utc>) -> Result<(), Error> {
        if expired_at.instant() - now > self.config.max_ttl {
            return Err(Error::TTLTooLong);
        }
        Ok(())
    }
}

impl<'a, M, T> IntoIterator for &'a SparKV<M, T>
where
    M: Map<T>,
{
    type Item = (&'a String, &'a T);
    type IntoIter = Iter<'a, T, M>;

    fn into_iter(self) -> Self::IntoIter {
        self.iter()
    }
}

impl<M, T> Default for SparKV<M, T>
where
    M: Map<T>,
{
    fn default() -> Self {
        Self::new()
    }
}

#[cfg(test)]
mod tests;

#[cfg(test)]
mod test_json_value;
