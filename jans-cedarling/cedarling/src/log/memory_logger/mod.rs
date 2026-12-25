// This software is available under the Apache-2.0 license.
// See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
//
// Copyright (c) 2024, Gluu, Inc.

use std::num::NonZeroUsize;
use std::sync::{Mutex, MutexGuard};

use chrono::{Duration, Utc};

use crate::sparkv::{
    BTreeSparKV, Config as ConfigSparKV, Error as SparKVError, ExpiresAt, InvalidTtl,
};

use super::LogLevel;
use super::err_log_entry::ErrorLogEntry;
use super::interface::{LogStorage, LogWriter, Loggable, composite_key};
use super::log_json::LogJson;
use crate::app_types::{ApplicationName, PdpID};
use crate::bootstrap_config::log_config::MemoryLogConfig;
use crate::log::BaseLogEntry;
use crate::log::loggable_fn::LoggableFn;

const STORAGE_MUTEX_EXPECT_MESSAGE: &str = "MemoryLogger storage mutex should unlock";

/// Bytes of JSON a log may take when `CEDARLING_LOG_MAX_ITEM_SIZE` is not set.
const DEFAULT_MAX_ITEM_SIZE: usize = 500_000;

/// A logger that store logs in-memory.
pub(crate) struct MemoryLogger {
    storage: Mutex<BTreeSparKV<LogJson>>,
    log_ttl: Duration,
    log_level: LogLevel,
    pdp_id: PdpID,
    app_name: Option<ApplicationName>,
}

/// Why a log was not stored in memory.
#[derive(Debug, thiserror::Error)]
enum NotStored {
    #[error(transparent)]
    Expiry(InvalidTtl),
    #[error(transparent)]
    Storage(SparKVError),
}

impl MemoryLogger {
    pub(crate) fn new(
        config: MemoryLogConfig,
        log_level: LogLevel,
        pdp_id: PdpID,
        app_name: Option<ApplicationName>,
    ) -> Self {
        let default_config: ConfigSparKV = ConfigSparKV::default();
        let log_ttl = config.log_ttl.as_duration();

        let sparkv_config = ConfigSparKV {
            // Every entry is stored with `log_ttl`, so it is also the longest TTL
            // allowed; the sparkv default of one hour would reject longer ones.
            max_ttl: log_ttl,
            max_items: config.max_items.unwrap_or(default_config.max_items),
            // When full, SparKV evicts the log that expires first, so a new log
            // (decision telemetry included) is stored instead of dropped.
            earliest_expiration_eviction: true,
            ..Default::default()
        };

        // `CEDARLING_LOG_MAX_ITEM_SIZE = 0` means no limit.
        let storage = match NonZeroUsize::new(config.max_item_size.unwrap_or(DEFAULT_MAX_ITEM_SIZE))
        {
            Some(max) => BTreeSparKV::with_max_item_size(sparkv_config, max),
            None => BTreeSparKV::new(sparkv_config),
        };

        MemoryLogger {
            storage: Mutex::new(storage),
            log_ttl,
            log_level,
            pdp_id,
            app_name,
        }
    }

    fn log_entry<T: Loggable>(&self, entry: &T) {
        let entry_id = entry.get_id().to_string();
        let index_keys = entry.get_index_keys();
        let json = LogJson::from_loggable(entry);

        let stored = {
            let mut storage = self.storage();
            // Read the clock under the lock, so `log_ttl` starts when the log is stored.
            ExpiresAt::after(Utc::now(), self.log_ttl)
                .map_err(NotStored::Expiry)
                .and_then(|expired_at| {
                    storage
                        .set(&entry_id, json, expired_at, index_keys)
                        .map_err(NotStored::Storage)
                })
        };
        if let Err(err) = stored {
            self.log_not_stored(entry, &err);
        }
    }

    /// Surfaces the original entry's id and request id via `ErrorLogEntry`, so a
    /// dropped entry stays correlatable in fallback output.
    fn log_not_stored<T: Loggable>(&self, entry: &T, err: &NotStored) {
        let err_entry = ErrorLogEntry::from_loggable(
            entry,
            format!("could not store LogEntry to memory: {err}"),
        );
        fallback::log(err_entry, &self.pdp_id, self.app_name.as_ref());
    }

    fn storage(&self) -> MutexGuard<'_, BTreeSparKV<LogJson>> {
        self.storage.lock().expect(STORAGE_MUTEX_EXPECT_MESSAGE)
    }
}

/// In case of failure in [`MemoryLogger`], log to stdout.
/// On WASM, log to the browser console, as the WASM stdout logger does.
mod fallback {
    use super::ErrorLogEntry;
    use crate::LogLevel;
    use crate::app_types::{ApplicationName, PdpID};
    use crate::log::StdOutLoggerMode;
    use crate::log::log_strategy::LogStrategyLogger;
    use crate::log::stdout_logger::StdOutLogger;

    /// Fetch the correct logger. That takes some work, and it's done on every
    /// call. But this is a fallback logger, so it is not intended to be used
    /// often, and in this case correctness and non-fallibility are far more
    /// important than performance.
    ///
    /// # Panics
    ///
    /// Panics when:
    /// - A runtime to initialize a new [`LogStrategy`] could not be built.
    /// - A fallback logger could not be initialized.
    pub(super) fn log(entry: ErrorLogEntry, pdp_id: &PdpID, app_name: Option<&ApplicationName>) {
        use crate::log::interface::LogWriter;

        let logger = StdOutLogger::new(LogLevel::TRACE, StdOutLoggerMode::Immediate);

        let log_strategy = crate::log::LogStrategy::new_with_logger(
            LogStrategyLogger::StdOut(logger),
            *pdp_id,
            app_name.cloned(),
            None,
        );

        log_strategy.log_any(entry);
    }
}

// Implementation of LogWriter
impl LogWriter for MemoryLogger {
    fn log_any<T: Loggable>(&self, entry: T) {
        if !entry.can_log(self.log_level) {
            // do nothing
            return;
        }

        self.log_entry(&entry);
    }

    fn log_fn<F, R>(&self, log_fn: LoggableFn<F>)
    where
        R: Loggable,
        F: Fn(BaseLogEntry) -> R,
    {
        if log_fn.can_log(self.log_level) {
            let entry = log_fn.build();
            self.log_entry(&entry);
        }
    }
}

// Implementation of LogStorage
impl LogStorage for MemoryLogger {
    fn pop_logs(&self) -> Vec<LogJson> {
        // Bound first, so the lock is released before the logs are collected.
        let drained = self.storage().drain();
        drained.map(|stored| stored.value).collect()
    }

    fn get_log_by_id(&self, id: &str) -> Option<LogJson> {
        self.storage().get(id).cloned()
    }

    fn get_log_ids(&self) -> Vec<String> {
        self.storage().get_keys()
    }

    fn get_logs_by_tag(&self, tag: &str) -> Vec<LogJson> {
        self.storage().get_by_index_key(tag).cloned().collect()
    }

    fn get_logs_by_request_id(&self, request_id: &str) -> Vec<LogJson> {
        self.storage()
            .get_by_index_key(request_id)
            .cloned()
            .collect()
    }

    fn get_logs_by_request_id_and_tag(&self, request_id: &str, tag: &str) -> Vec<LogJson> {
        let key = composite_key(request_id, tag);

        self.storage().get_by_index_key(&key).cloned().collect()
    }
}

#[cfg(test)]
mod tests {
    use super::super::interface::Indexed;
    use super::super::{AuthorizationLogInfo, LogEntry, LogType};
    use super::*;
    use crate::bootstrap_config::log_config::LogTtl;
    use crate::log::gen_uuid7;
    use serde_json::json;
    use test_utils::assert_eq;

    fn create_memory_logger(pdp_id: PdpID, app_name: Option<ApplicationName>) -> MemoryLogger {
        let config = MemoryLogConfig {
            log_ttl: LogTtl::from_secs(60),
            max_items: None,
            max_item_size: None,
        };
        MemoryLogger::new(config, LogLevel::TRACE, pdp_id, app_name)
    }

    #[test]
    fn test_log_and_get_logs() {
        let pdp_id = PdpID::new();
        let app_name = None;
        let logger = create_memory_logger(pdp_id, app_name.clone());

        // create log entries
        let entry1 = LogEntry::new(BaseLogEntry::new_decision_opt_request_id(None))
            .set_message("some message".to_string())
            .set_auth_info(AuthorizationLogInfo {
                action: "test_action".to_string(),
                resource: "test_resource".to_string(),
                context: serde_json::json!({}),
                authorize_info: Vec::default(),
                authorized: true,
                entities: serde_json::json!({}),
            });

        let entry2 = LogEntry::new(BaseLogEntry::new_system_opt_request_id(
            LogLevel::INFO,
            None,
        ));

        assert!(
            entry1.base.id < entry2.base.id,
            "entry1.base.id should be lower than in entry2"
        );

        // log entries
        logger.log_any(entry1.clone());
        logger.log_any(entry2.clone());

        let entry1_json = json!(entry1).to_string();
        let entry2_json = json!(entry2).to_string();

        // check that we have two entries in the log database
        assert_eq!(logger.get_log_ids().len(), 2);
        assert_eq!(
            logger
                .get_log_by_id(&entry1.get_id().to_string())
                .unwrap()
                .into_string(),
            entry1_json,
            "Failed to get log entry by id"
        );
        assert_eq!(
            logger
                .get_log_by_id(&entry2.get_id().to_string())
                .unwrap()
                .into_string(),
            entry2_json,
            "Failed to get log entry by id"
        );

        // get logs using `pop_logs`
        let logs = logger.pop_logs();
        assert_eq!(logs.len(), 2);
        assert_eq!(
            logs[0].as_str(),
            entry1_json,
            "First log entry is incorrect"
        );
        assert_eq!(
            logs[1].as_str(),
            entry2_json,
            "Second log entry is incorrect"
        );

        // check that we have no entries in the log database
        assert!(
            logger.get_log_ids().is_empty(),
            "Logs were not fully popped"
        );
    }

    #[test]
    fn test_pop_logs() {
        let pdp_id = PdpID::new();
        let app_name = None;
        let logger = create_memory_logger(pdp_id, app_name.clone());

        // create log entries
        let entry1 = LogEntry::new(BaseLogEntry::new_decision_opt_request_id(None));
        let entry2 = LogEntry::new(BaseLogEntry::new_metric_opt_request_id(None));

        // log entries
        logger.log_any(entry1.clone());
        logger.log_any(entry2.clone());

        let entry1_json = json!(entry1).to_string();
        let entry2_json = json!(entry2).to_string();

        // check that we have two entries in the log database
        let logs = logger.pop_logs();
        assert_eq!(logs.len(), 2);
        assert_eq!(
            logs[0].as_str(),
            entry1_json,
            "First log entry is incorrect"
        );
        assert_eq!(
            logs[1].as_str(),
            entry2_json,
            "Second log entry is incorrect"
        );

        // check that we have no entries in the log database
        assert!(
            logger.get_log_ids().is_empty(),
            "Logs were not fully popped"
        );
    }

    #[test]
    fn test_log_index() {
        let request_id = gen_uuid7();

        let logger = MemoryLogger::new(
            MemoryLogConfig {
                log_ttl: LogTtl::from_secs(10),
                max_item_size: None,
                max_items: None,
            },
            LogLevel::DEBUG,
            PdpID::new(),
            None,
        );

        let entry_decision = LogEntry::new(BaseLogEntry::new_decision_opt_request_id(None));
        logger.log_any(entry_decision);

        let entry_system_info = LogEntry::new(BaseLogEntry::new_system_opt_request_id(
            LogLevel::INFO,
            Some(request_id),
        ));
        logger.log_any(entry_system_info.clone());

        let entry_system_debug = LogEntry::new(BaseLogEntry::new_system_opt_request_id(
            LogLevel::DEBUG,
            Some(request_id),
        ));
        logger.log_any(entry_system_debug.clone());

        let entry_metric = LogEntry::new(BaseLogEntry::new_metric_opt_request_id(None));
        logger.log_any(entry_metric);

        // without request id
        let entry_system_warn = LogEntry::new(BaseLogEntry::new_system_opt_request_id(
            LogLevel::WARN,
            None,
        ));
        logger.log_any(entry_system_warn.clone());

        let info_json = json!(entry_system_info).to_string();
        let debug_json = json!(entry_system_debug).to_string();
        let warn_json = json!(entry_system_warn).to_string();
        let texts = |logs: Vec<LogJson>| -> Vec<String> {
            logs.into_iter().map(LogJson::into_string).collect()
        };
        let request_id = request_id.to_string();

        // The index returns ids in order, and uuid7 ids grow, so logs come in logging order.
        assert_eq!(
            texts(logger.get_logs_by_request_id(&request_id)),
            [info_json.clone(), debug_json.clone()],
            "both logs of request id {request_id} should be returned as stored"
        );
        assert_eq!(
            texts(logger.get_logs_by_tag(&LogType::System.to_string())),
            [info_json, debug_json.clone(), warn_json.clone()],
            "all system logs should be returned as stored"
        );
        assert_eq!(
            texts(logger.get_logs_by_request_id_and_tag(&request_id, &LogLevel::DEBUG.to_string())),
            [debug_json],
            "the DEBUG log of request id {request_id} should be returned as stored"
        );
        assert_eq!(
            texts(logger.get_logs_by_tag(&LogLevel::WARN.to_string())),
            [warn_json],
            "the WARN log should be returned as stored"
        );
    }

    #[test]
    fn max_items_defaults_to_sparkv_and_zero_means_no_limit() {
        struct Case {
            max_items: Option<usize>,
            logged: usize,
            kept: usize,
        }
        let default_max = ConfigSparKV::default().max_items;
        let cases = [
            Case {
                max_items: None,
                logged: default_max + 1,
                kept: default_max,
            },
            Case {
                max_items: Some(0),
                logged: default_max + 1,
                kept: default_max + 1,
            },
            Case {
                max_items: Some(500),
                logged: 501,
                kept: 500,
            },
        ];

        for Case {
            max_items,
            logged,
            kept,
        } in cases
        {
            let logger = MemoryLogger::new(
                MemoryLogConfig {
                    log_ttl: LogTtl::from_secs(10),
                    max_items,
                    max_item_size: None,
                },
                LogLevel::DEBUG,
                PdpID::new(),
                None,
            );
            for _ in 0..logged {
                logger.log_any(LogEntry::new(BaseLogEntry::new_decision_opt_request_id(
                    None,
                )));
            }
            assert_eq!(
                logger.get_log_ids().len(),
                kept,
                "max_items {max_items:?} should keep {kept} of {logged} logs"
            );
        }
    }

    #[test]
    fn max_item_size_defaults_to_500_000_and_zero_means_no_limit() {
        let logger_with_max_item_size = |max_item_size| {
            MemoryLogger::new(
                MemoryLogConfig {
                    log_ttl: LogTtl::from_secs(10),
                    max_items: None,
                    max_item_size,
                },
                LogLevel::DEBUG,
                PdpID::new(),
                None,
            )
        };
        let entry = LogEntry::new(BaseLogEntry::new_decision_opt_request_id(None))
            .set_message("x".repeat(DEFAULT_MAX_ITEM_SIZE));
        let id = entry.get_id().to_string();

        let logger = logger_with_max_item_size(None);
        logger.log_any(entry.clone());
        assert_eq!(
            logger.get_log_by_id(&id).map(LogJson::into_string),
            None,
            "a log over the 500_000 byte default should not be stored"
        );

        let logger = logger_with_max_item_size(Some(0));
        logger.log_any(entry.clone());
        assert_eq!(
            logger.get_log_by_id(&id).map(LogJson::into_string),
            Some(json!(entry).to_string()),
            "a max_item_size of 0 should store a log of any size"
        );
    }

    #[test]
    fn max_item_size_counts_json_length() {
        let entry = LogEntry::new(BaseLogEntry::new_decision_opt_request_id(None))
            .set_message("some message".to_string());
        let json_len = json!(entry).to_string().len();
        let logger_with_max_item_size = |max_item_size| {
            MemoryLogger::new(
                MemoryLogConfig {
                    log_ttl: LogTtl::from_secs(60),
                    max_items: None,
                    max_item_size: Some(max_item_size),
                },
                LogLevel::TRACE,
                PdpID::new(),
                None,
            )
        };
        let id = entry.get_id().to_string();

        let logger = logger_with_max_item_size(json_len);
        logger.log_any(entry.clone());
        assert_eq!(
            logger.get_log_by_id(&id).map(LogJson::into_string),
            Some(json!(entry).to_string()),
            "an entry as long as max_item_size should be stored"
        );

        let logger = logger_with_max_item_size(json_len - 1);
        logger.log_any(entry);
        assert_eq!(
            logger.get_log_by_id(&id).map(LogJson::into_string),
            None,
            "an entry longer than max_item_size should not be stored"
        );
    }

    #[test]
    fn keeps_logs_with_ttl_above_one_hour() {
        // u64::MAX is capped to 10 years, so the expiry time cannot overflow.
        for secs in [3601, 86_400, u64::MAX] {
            let logger = MemoryLogger::new(
                MemoryLogConfig {
                    log_ttl: LogTtl::from_secs(secs),
                    max_items: None,
                    max_item_size: None,
                },
                LogLevel::TRACE,
                PdpID::new(),
                None,
            );
            let entry = LogEntry::new(BaseLogEntry::new_decision_opt_request_id(None));
            let id = entry.get_id().to_string();

            logger.log_any(entry.clone());

            assert_eq!(
                logger.get_log_by_id(&id).map(LogJson::into_string),
                Some(json!(entry).to_string()),
                "an entry logged with log_ttl={secs} should be stored"
            );
        }
    }

    #[test]
    fn test_capacity_overflow_evicts_oldest_and_keeps_logging() {
        // Regression: prior to enabling earliest_expiration_eviction in SparKV,
        // a manual single-shot eviction in MemoryLogger could no-op against
        // stale heap entries, silently dropping log entries past max_items.
        let max_items = 3;
        let logger = MemoryLogger::new(
            MemoryLogConfig {
                log_ttl: LogTtl::from_secs(60),
                max_items: Some(max_items),
                max_item_size: None,
            },
            LogLevel::TRACE,
            PdpID::new(),
            None,
        );

        // Push well past capacity. None of these should fail; the store should
        // stay at max_items and the latest entries should be present.
        let total = max_items * 4;
        let mut entries = Vec::with_capacity(total);
        for _ in 0..total {
            let entry = LogEntry::new(BaseLogEntry::new_decision_opt_request_id(None));
            logger.log_any(entry.clone());
            entries.push(entry);
        }

        let ids = logger.get_log_ids();
        assert_eq!(
            ids.len(),
            max_items,
            "storage should cap at max_items={max_items}, got {}",
            ids.len()
        );

        // The most recent `max_items` entries must all be retrievable by id
        // (i.e. the eviction kept the newest, not silently dropped them).
        for entry in entries.iter().rev().take(max_items) {
            let id = entry.get_id().to_string();
            assert!(
                logger.get_log_by_id(&id).is_some(),
                "expected most-recent entry {id} to be retained after overflow"
            );
        }
    }

    #[test]
    fn retention_starts_when_the_log_is_stored() {
        let logger = MemoryLogger::new(
            MemoryLogConfig {
                log_ttl: LogTtl::from_secs(1),
                max_items: None,
                max_item_size: None,
            },
            LogLevel::TRACE,
            PdpID::new(),
            None,
        );
        let entry = LogEntry::new(BaseLogEntry::new_decision_opt_request_id(None));
        let id = entry.get_id().to_string();

        std::thread::scope(|scope| {
            let storage = logger.storage();
            scope.spawn(|| logger.log_any(entry));
            // The write waits for the lock; its 1 s retention should start after it.
            std::thread::sleep(std::time::Duration::from_millis(600));
            drop(storage);
        });
        std::thread::sleep(std::time::Duration::from_millis(600));

        assert!(
            logger.get_log_by_id(&id).is_some(),
            "the log should live log_ttl from when it was stored, not from the call"
        );
    }

    /// Stores `entry` as `log_entry` does, but expiring after `ttl`: `log_ttl` is in
    /// whole seconds, too long for a test to wait.
    fn store_expiring(logger: &MemoryLogger, entry: &LogEntry, ttl: Duration) {
        let expired_at = ExpiresAt::after(Utc::now(), ttl).expect("a positive TTL");
        logger
            .storage()
            .set(
                &entry.get_id().to_string(),
                LogJson::from_loggable(entry),
                expired_at,
                entry.get_index_keys(),
            )
            .expect("the log should be stored");
    }

    #[test]
    fn expired_logs_are_not_read_and_reads_do_not_purge() {
        let request_id = gen_uuid7();
        let logger = create_memory_logger(PdpID::new(), None);
        let entry = LogEntry::new(BaseLogEntry::new_system_opt_request_id(
            LogLevel::INFO,
            Some(request_id),
        ));
        store_expiring(&logger, &entry, Duration::milliseconds(10));
        std::thread::sleep(std::time::Duration::from_millis(20));

        let request_id = request_id.to_string();
        let tag = LogType::System.to_string();
        assert!(
            logger.get_log_ids().is_empty(),
            "get_log_ids should skip an expired log"
        );
        assert!(
            logger.get_log_by_id(&entry.get_id().to_string()).is_none(),
            "get_log_by_id should skip an expired log"
        );
        assert!(
            logger.get_logs_by_tag(&tag).is_empty(),
            "get_logs_by_tag should skip an expired log"
        );
        assert!(
            logger.get_logs_by_request_id(&request_id).is_empty(),
            "get_logs_by_request_id should skip an expired log"
        );
        assert!(
            logger
                .get_logs_by_request_id_and_tag(&request_id, &tag)
                .is_empty(),
            "get_logs_by_request_id_and_tag should skip an expired log"
        );
        assert_eq!(
            logger.storage().len(),
            1,
            "reads should not purge the expired log"
        );
        assert!(
            logger.pop_logs().is_empty(),
            "pop_logs should skip an expired log"
        );
    }
}
