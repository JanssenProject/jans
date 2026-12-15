/*
 * This software is available under the MIT License
 * See https://github.com/uzyn/sparkv/blob/main/LICENSE for full text.
 *
 * Copyright (c) 2024 U-Zyn Chua
 */
use super::expires_at::ExpiresAt;

/// `pub(crate)` because the store aliases name it; the module is private, so only
/// sparkv can.
#[derive(Debug, Clone)]
pub(crate) struct KvEntry<T> {
    pub(super) key: String,
    pub(super) value: T,
    pub(super) expired_at: ExpiresAt,
    /// Set once with the value, so removing the entry finds its index keys here.
    pub(super) index_keys: Vec<String>,
}

impl<T> KvEntry<T> {
    pub(super) fn new(key: &str, value: T, expired_at: ExpiresAt, index_keys: Vec<String>) -> Self {
        Self {
            key: key.to_owned(),
            value,
            expired_at,
            index_keys,
        }
    }
}
