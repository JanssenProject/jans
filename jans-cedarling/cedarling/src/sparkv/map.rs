// This software is available under the Apache-2.0 license.
// See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
//
// Copyright (c) 2024, Gluu, Inc.

use std::collections::{BTreeMap, HashMap, btree_map, hash_map};
use std::hash::BuildHasher;

use super::kventry::KvEntry;

/// The entry [`Map::insert`] stored, and the one it replaced.
pub(crate) struct Inserted<'a, T> {
    pub(super) stored: &'a KvEntry<T>,
    pub(super) replaced: Option<KvEntry<T>>,
}

/// Abstraction over backing map implementations for [`super::SparKV`]. `pub(crate)` for
/// the same reason as [`KvEntry`].
pub(crate) trait Map<T> {
    /// Iterator over references to entries.
    type Iter<'a>: Iterator<Item = &'a KvEntry<T>>
    where
        Self: 'a,
        T: 'a;

    /// Owned iterator consuming the map.
    type IntoIter: Iterator<Item = KvEntry<T>>;

    fn new() -> Self;

    fn get(&self, key: &str) -> Option<&KvEntry<T>>;

    fn get_mut(&mut self, key: &str) -> Option<&mut KvEntry<T>>;

    /// One lookup, so the caller can still read the stored entry it moved in.
    fn insert(&mut self, key: String, value: KvEntry<T>) -> Inserted<'_, T>;

    fn remove(&mut self, key: &str) -> Option<KvEntry<T>>;

    fn contains_key(&self, key: &str) -> bool;

    fn len(&self) -> usize;

    fn is_empty(&self) -> bool;

    fn clear(&mut self);

    fn values(&self) -> Self::Iter<'_>;

    fn into_values(self) -> Self::IntoIter;
}

impl<T> Map<T> for BTreeMap<String, KvEntry<T>> {
    type Iter<'a>
        = btree_map::Values<'a, String, KvEntry<T>>
    where
        Self: 'a,
        T: 'a;
    type IntoIter = btree_map::IntoValues<String, KvEntry<T>>;

    #[inline]
    fn new() -> Self {
        BTreeMap::new()
    }

    #[inline]
    fn get(&self, key: &str) -> Option<&KvEntry<T>> {
        self.get(key)
    }

    #[inline]
    fn get_mut(&mut self, key: &str) -> Option<&mut KvEntry<T>> {
        self.get_mut(key)
    }

    #[inline]
    fn insert(&mut self, key: String, value: KvEntry<T>) -> Inserted<'_, T> {
        match self.entry(key) {
            btree_map::Entry::Occupied(mut slot) => {
                let replaced = slot.insert(value);
                Inserted {
                    stored: slot.into_mut(),
                    replaced: Some(replaced),
                }
            },
            btree_map::Entry::Vacant(slot) => Inserted {
                stored: slot.insert(value),
                replaced: None,
            },
        }
    }

    #[inline]
    fn remove(&mut self, key: &str) -> Option<KvEntry<T>> {
        self.remove(key)
    }

    #[inline]
    fn contains_key(&self, key: &str) -> bool {
        self.contains_key(key)
    }

    #[inline]
    fn len(&self) -> usize {
        self.len()
    }

    #[inline]
    fn is_empty(&self) -> bool {
        self.is_empty()
    }

    #[inline]
    fn clear(&mut self) {
        self.clear();
    }

    #[inline]
    fn values(&self) -> Self::Iter<'_> {
        self.values()
    }

    #[inline]
    fn into_values(self) -> Self::IntoIter {
        self.into_values()
    }
}

impl<T, S> Map<T> for HashMap<String, KvEntry<T>, S>
where
    S: BuildHasher + Default,
{
    type Iter<'a>
        = hash_map::Values<'a, String, KvEntry<T>>
    where
        Self: 'a,
        T: 'a;
    type IntoIter = hash_map::IntoValues<String, KvEntry<T>>;

    #[inline]
    fn new() -> Self {
        HashMap::default()
    }

    #[inline]
    fn get(&self, key: &str) -> Option<&KvEntry<T>> {
        self.get(key)
    }

    #[inline]
    fn get_mut(&mut self, key: &str) -> Option<&mut KvEntry<T>> {
        self.get_mut(key)
    }

    #[inline]
    fn insert(&mut self, key: String, value: KvEntry<T>) -> Inserted<'_, T> {
        match self.entry(key) {
            hash_map::Entry::Occupied(mut slot) => {
                let replaced = slot.insert(value);
                Inserted {
                    stored: slot.into_mut(),
                    replaced: Some(replaced),
                }
            },
            hash_map::Entry::Vacant(slot) => Inserted {
                stored: slot.insert(value),
                replaced: None,
            },
        }
    }

    #[inline]
    fn remove(&mut self, key: &str) -> Option<KvEntry<T>> {
        self.remove(key)
    }

    #[inline]
    fn contains_key(&self, key: &str) -> bool {
        self.contains_key(key)
    }

    #[inline]
    fn len(&self) -> usize {
        self.len()
    }

    #[inline]
    fn is_empty(&self) -> bool {
        self.is_empty()
    }

    #[inline]
    fn clear(&mut self) {
        self.clear();
    }

    #[inline]
    fn values(&self) -> Self::Iter<'_> {
        self.values()
    }

    #[inline]
    fn into_values(self) -> Self::IntoIter {
        self.into_values()
    }
}
