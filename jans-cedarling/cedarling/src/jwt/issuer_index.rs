// This software is available under the Apache-2.0 license.
// See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
//
// Copyright (c) 2024, Gluu, Inc.

use crate::common::issuer_utils::IssClaim;
use crate::common::policy_store::IssuerName;

use super::IssuerConfig;
use super::validation::JwtValidator;
use ahash::HashMap;
use arc_swap::ArcSwap;
use std::{
    collections::HashSet,
    sync::{Arc, RwLock},
};

const MUTEX_POISONED_ERR: &str =
    "IssuerIndex RwLock poisoned due to another thread panicking while holding the lock";

/// A trusted issuer that finished loading, with the validator of its tokens,
/// which holds the issuer's own status list.
pub(super) struct LoadedIssuer {
    pub(super) config: IssuerConfig,
    pub(super) validator: JwtValidator,
}

/// The loaded issuers, by issuer id, and the `iss` values they cover. Several
/// issuers may share one `iss`, so it is kept as a set rather than a key.
///
/// Thread-safe for concurrent reads and writes; looking an issuer up takes no
/// lock, since every token validation does it.
pub(super) struct IssuerIndex {
    issuer_idx: ArcSwap<HashMap<IssuerName, Arc<LoadedIssuer>>>,
    iss_index: RwLock<HashSet<IssClaim>>,
}

impl IssuerIndex {
    /// Create a new, empty `IssuerIndex`
    pub(super) fn new() -> Self {
        Self {
            issuer_idx: ArcSwap::from_pointee(HashMap::default()),
            iss_index: RwLock::new(HashSet::new()),
        }
    }

    /// Adds a loaded issuer under its id and records its `iss`.
    pub(super) fn insert(&self, iss: IssClaim, issuer: LoadedIssuer) {
        let name = issuer.config.policy.name.clone();
        let issuer = Arc::new(issuer);
        // parallel loads insert concurrently; `rcu` retries so none is lost
        self.issuer_idx.rcu(|current| {
            let mut next = HashMap::clone(current);
            next.insert(name.clone(), issuer.clone());
            next
        });

        self.iss_index
            .write()
            .expect(MUTEX_POISONED_ERR)
            .insert(iss);
    }

    /// The loaded issuer with the given id; `None` while it loads or when it
    /// failed to load.
    pub(super) fn get(&self, name: &str) -> Option<Arc<LoadedIssuer>> {
        self.issuer_idx.load().get(name).cloned()
    }

    /// Get the number of issuer configurations in the index; counted by issuer
    /// id, since several issuers may share one `iss`.
    pub(super) fn len(&self) -> usize {
        self.issuer_idx.load().len()
    }

    /// Check if the index contains a specific iss claim
    pub(super) fn contains_iss(&self, iss: &IssClaim) -> bool {
        let index = self.iss_index.read().expect(MUTEX_POISONED_ERR);
        index.contains(iss)
    }

    /// Find the iss claim for a given issuer ID (policy store key)
    /// Returns `true` if issuer with the given ID is found
    pub(super) fn is_issuer_id_present(&self, issuer_id: &str) -> bool {
        self.issuer_idx.load().contains_key(issuer_id)
    }

    /// Get all issuer IDs in the index of loaded trusted issuers
    pub(super) fn loaded_issuer_ids(&self) -> HashSet<String> {
        self.issuer_idx
            .load()
            .keys()
            .map(ToString::to_string)
            .collect()
    }
}
