// This software is available under the Apache-2.0 license.
// See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
//
// Copyright (c) 2024, Gluu, Inc.

use serde_json::Value;

use super::{LogJson, LogStorage};

pub(crate) trait PopLogValues: LogStorage {
    /// `pop_logs`, parsed for tests that check fields.
    fn pop_log_values(&self) -> Vec<Value> {
        self.pop_logs().iter().map(LogJson::to_value).collect()
    }
}

impl<T: LogStorage> PopLogValues for T {}
