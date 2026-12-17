// This software is available under the Apache-2.0 license.
// See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
//
// Copyright (c) 2024, Gluu, Inc.

use std::collections::{BTreeSet, HashMap};

/// Primary keys grouped by index key. Each entry keeps its own index keys, so the
/// index never needs to look up which keys an entry has.
pub(super) struct HashMapIndex {
    /// Sorted, so lookups return entries in key order without sorting.
    buckets: HashMap<String, BTreeSet<String>>,
}

impl HashMapIndex {
    pub(super) fn new() -> Self {
        Self {
            buckets: HashMap::new(),
        }
    }

    pub(super) fn add(&mut self, index_key: &str, key: &str) {
        if let Some(bucket) = self.buckets.get_mut(index_key) {
            bucket.insert(key.to_owned());
        } else {
            self.buckets
                .insert(index_key.to_owned(), BTreeSet::from([key.to_owned()]));
        }
    }

    /// Removes `key` from the bucket of `index_key`, and the bucket once it is empty.
    pub(super) fn remove(&mut self, index_key: &str, key: &str) {
        if let Some(bucket) = self.buckets.get_mut(index_key)
            && bucket.remove(key)
            && bucket.is_empty()
        {
            self.buckets.remove(index_key);
        }
    }

    /// Primary keys under `index_key`, in key order.
    pub(super) fn get(&self, index_key: &str) -> impl Iterator<Item = &String> {
        self.buckets.get(index_key).into_iter().flatten()
    }

    /// Removes the bucket of `index_key` and returns its primary keys.
    pub(super) fn take(&mut self, index_key: &str) -> BTreeSet<String> {
        self.buckets.remove(index_key).unwrap_or_default()
    }

    pub(super) fn clear(&mut self) {
        self.buckets.clear();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn keys<'a>(index: &'a HashMapIndex, index_key: &str) -> Vec<&'a str> {
        index.get(index_key).map(String::as_str).collect()
    }

    #[test]
    fn get_returns_keys_in_order() {
        let mut index = HashMapIndex::new();
        index.add("tag", "b");
        index.add("tag", "a");
        index.add("other", "c");

        assert_eq!(
            keys(&index, "tag"),
            ["a", "b"],
            "the bucket should hold both keys, in key order"
        );
        assert!(
            keys(&index, "missing").is_empty(),
            "an unknown index key should have no keys"
        );
    }

    #[test]
    fn remove_drops_the_bucket_once_empty() {
        let mut index = HashMapIndex::new();
        index.add("tag", "a");
        index.add("tag", "b");

        index.remove("tag", "a");
        assert_eq!(keys(&index, "tag"), ["b"], "only `a` should be removed");

        index.remove("tag", "b");
        assert!(
            index.buckets.is_empty(),
            "removing the last key should drop the bucket"
        );
    }

    #[test]
    fn take_removes_the_bucket() {
        let mut index = HashMapIndex::new();
        index.add("tag", "a");

        assert_eq!(
            index.take("tag"),
            BTreeSet::from(["a".to_owned()]),
            "take should return the bucket's keys"
        );
        assert!(index.buckets.is_empty(), "take should drop the bucket");
        assert!(
            index.take("tag").is_empty(),
            "taking a missing bucket should return no keys"
        );
    }

    #[test]
    fn clear_drops_every_bucket() {
        let mut index = HashMapIndex::new();
        index.add("tag", "a");
        index.add("other", "b");

        index.clear();

        assert!(index.buckets.is_empty(), "clear should drop every bucket");
    }
}
