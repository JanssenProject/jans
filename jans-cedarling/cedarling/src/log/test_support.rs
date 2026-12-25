// This software is available under the Apache-2.0 license.
// See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
//
// Copyright (c) 2024, Gluu, Inc.

use serde_json::Value;

use super::LogStorage;

pub(crate) trait PopLogValues: LogStorage {
    /// The popped logs as values, for tests that check fields.
    fn pop_log_values(&self) -> Vec<Value> {
        self.pop_logs()
    }
}

impl<T: LogStorage> PopLogValues for T {}
