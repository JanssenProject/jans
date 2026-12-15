/*
 * This software is available under the MIT License
 * See https://github.com/uzyn/sparkv/blob/main/LICENSE for full text.
 *
 * Copyright (c) 2024 U-Zyn Chua
 */
use super::expires_at::ExpiresAt;

#[derive(Debug, Clone)]
pub struct KvEntry<T> {
    pub key: String,
    pub value: T,
    pub expired_at: ExpiresAt,
    /// Set once with the value, so removing the entry finds its index keys here.
    pub index_keys: Box<[String]>,
}

impl<T> KvEntry<T> {
    pub fn new<S: AsRef<str>>(
        key: S,
        value: T,
        expired_at: ExpiresAt,
        index_keys: &[String],
    ) -> Self {
        Self {
            key: key.as_ref().into(),
            value,
            expired_at,
            index_keys: index_keys.into(),
        }
    }
}
