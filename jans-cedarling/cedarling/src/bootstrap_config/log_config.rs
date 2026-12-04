// This software is available under the Apache-2.0 license.
// See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
//
// Copyright (c) 2024, Gluu, Inc.

use super::{BootstrapConfigLoadingError, BootstrapConfigRaw};
use crate::common::MAX_TTL_SECS;
use crate::log::LogLevel;
use serde::{Deserialize, Deserializer, Serialize, Serializer};
use std::time::Duration;
use url::Url;

pub use crate::log::StdOutLoggerMode;

/// A set of properties used to configure logging in the `Cedarling` application.
#[derive(Debug, Clone, PartialEq)]
pub struct LogConfig {
    /// `CEDARLING_LOG_TYPE` in [bootstrap properties](https://github.com/JanssenProject/jans/wiki/Cedarling-Nativity-Plan#bootstrap-properties) documentation.
    pub log_type: LogTypeConfig,

    /// Log level filter for logging. TRACE is lowest. FATAL is highest.
    /// `CEDARLING_LOG_LEVEL` in [bootstrap properties](https://github.com/JanssenProject/jans/wiki/Cedarling-Nativity-Plan#bootstrap-properties) documentation.
    pub log_level: LogLevel,
}

///  Log type configuration.
///  `CEDARLING_LOG_TYPE` in [bootstrap properties](https://github.com/JanssenProject/jans/wiki/Cedarling-Nativity-Plan#bootstrap-properties) documentation.
///   Current type represent this value.
#[derive(Debug, Clone, PartialEq)]
pub enum LogTypeConfig {
    /// Logger do nothing. It means that all logs will be ignored.
    Off,
    /// Logger holds all logs in database (in memory) with eviction policy.
    Memory(MemoryLogConfig),
    /// Logger writes log information to std output stream.
    StdOut(StdOutLoggerMode),
}

/// Configuration for memory log.
#[derive(Debug, Copy, Clone, PartialEq, Serialize, Deserialize)]
pub struct MemoryLogConfig {
    /// `CEDARLING_LOG_TTL` in [bootstrap properties](https://github.com/JanssenProject/jans/wiki/Cedarling-Nativity-Plan#bootstrap-properties) documentation.
    /// The time to live of the log entries.
    pub log_ttl: LogTtl,

    /// `CEDARLING_LOG_MAX_ITEMS` in [bootstrap properties](https://github.com/JanssenProject/jans/wiki/Cedarling-Nativity-Plan#bootstrap-properties) documentation.
    /// The maximum number of log entries to keep in memory.
    pub max_items: Option<usize>,

    /// `CEDARLING_LOG_MAX_ITEM_SIZE` in [bootstrap properties](https://github.com/JanssenProject/jans/wiki/Cedarling-Nativity-Plan#bootstrap-properties) documentation.
    /// The maximum size of a log entry in bytes.
    pub max_item_size: Option<usize>,
}

/// Time to live of memory log entries, at least 1 second.
///
/// Values above 10 years are capped to 10 years: that is "forever" for logs,
/// and keeps the expiry time of an entry from overflowing.
#[derive(Debug, Copy, Clone, PartialEq, Eq)]
pub struct LogTtl(chrono::Duration);

impl LogTtl {
    /// Creates a TTL of `secs` seconds. `0` is raised to 1 second, and values
    /// above 10 years are capped to 10 years.
    #[must_use]
    pub fn from_secs(secs: u64) -> Self {
        let secs = i64::try_from(secs).map_or(MAX_TTL_SECS, |secs| secs.clamp(1, MAX_TTL_SECS));
        Self(chrono::Duration::seconds(secs))
    }

    pub(crate) fn as_duration(self) -> chrono::Duration {
        self.0
    }
}

impl Serialize for LogTtl {
    fn serialize<S: Serializer>(&self, serializer: S) -> Result<S::Ok, S::Error> {
        serializer.serialize_i64(self.0.num_seconds())
    }
}

impl<'de> Deserialize<'de> for LogTtl {
    fn deserialize<D: Deserializer<'de>>(deserializer: D) -> Result<Self, D::Error> {
        u64::deserialize(deserializer).map(Self::from_secs)
    }
}

/// Mode for stdout logging.
/// Is used in [`BootstrapConfigRaw`]
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "lowercase")]
pub enum StdOutMode {
    /// Asynchronous logging with configurable timeout and buffer.
    #[cfg(not(target_arch = "wasm32"))]
    Async,
    /// Immediate synchronous logging (no buffering).
    #[default]
    Immediate,
}

#[cfg(not(target_arch = "wasm32"))]
const PARSE_STDOUT_MODE_ERR: &str = "Invalid stdout mode. Must be 'async' or 'immediate'";

#[cfg(target_arch = "wasm32")]
const PARSE_STDOUT_MODE_ERR: &str = "Invalid stdout mode. Must be 'immediate'";

impl std::str::FromStr for StdOutMode {
    type Err = String;

    fn from_str(s: &str) -> Result<Self, Self::Err> {
        match s.to_lowercase().as_str() {
            #[cfg(not(target_arch = "wasm32"))]
            "async" => Ok(StdOutMode::Async),
            "immediate" => Ok(StdOutMode::Immediate),
            _ => Err(PARSE_STDOUT_MODE_ERR.to_string()),
        }
    }
}

impl std::fmt::Display for StdOutMode {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            #[cfg(not(target_arch = "wasm32"))]
            StdOutMode::Async => write!(f, "async"),
            StdOutMode::Immediate => write!(f, "immediate"),
        }
    }
}

/// Config for the lock logger that are set using the bootstrap configs.
#[derive(Debug, Clone, PartialEq)]
pub struct LockServiceConfig {
    /// The logging level
    pub log_level: LogLevel,
    /// URI where Cedarling can get metadata about the lock server.
    /// i.e. `.well-known/lock-server-configuration`
    ///  
    /// This is set using the `CEDARLING_LOCK_SERVER_CONFIGURATION_URI` bootstrap property.
    pub config_uri: Url,
    /// Toggles whether Cedarling should listen for SSE config updates.
    ///
    /// This is set using the `CEDARLING_LOCK_DYNAMIC_CONFIGURATION ` bootstrap property.
    //  TODO: This feature is not yet implemented
    pub dynamic_config: bool,
    /// Software Statement Assertion Json Web Token that Cedarling will use for Dynamic
    /// Client Registration.
    ///
    /// This is set using the `CEDARLING_LOCK_SSA_JWT` bootstrap property.
    pub ssa_jwt: Option<String>,
    /// Intervals to send log messges to the lock server.
    /// Set this to [`None`] to disable transmission.
    ///
    /// This is set using the `CEDARLING_LOCK_LOG_INTERVAL` bootstrap property.
    pub log_interval: Option<Duration>,
    /// Intervals to send health messges to the lock server.
    /// Set this to [`None`] to disable transmission.
    ///
    /// This is set using the `CEDARLING_LOCK_HEALTH_INTERVAL` bootstrap property.
    //  TODO: This feature is not yet implemented
    pub health_interval: Option<Duration>,
    /// Intervals to send telemetry messges to the lock server.
    /// Set this to [`None`] to disable transmission.
    ///
    /// This is set using the `CEDARLING_LOCK_TELEMETRY_INTERVAL` bootstrap property.
    //  TODO: This feature is not yet implemented
    pub telemetry_interval: Option<Duration>,
    /// Controls whether Cedarling should listen for updates from the Lock Server.
    ///
    /// This is set using the `CEDARLING_LOCK_LISTEN_SSE` bootstrap property.
    //  TODO: This feature is not yet implemented
    pub listen_sse: bool,
    /// Allow interaction with a Lock server with invalid certificates. Used for testing.
    pub accept_invalid_certs: bool,
}

impl TryFrom<&BootstrapConfigRaw> for LockServiceConfig {
    type Error = BootstrapConfigLoadingError;

    fn try_from(raw: &BootstrapConfigRaw) -> Result<Self, Self::Error> {
        let config_uri = raw
            .lock_server_configuration_uri
            .clone()
            .ok_or(BootstrapConfigLoadingError::MissingLockServerConfigUri)?
            .parse()?;

        let ssa_jwt = raw.lock_ssa_jwt.clone();

        let log_interval =
            (raw.audit_log_interval > 0).then(|| Duration::from_secs(raw.audit_log_interval));
        let health_interval =
            (raw.audit_health_interval > 0).then(|| Duration::from_secs(raw.audit_health_interval));
        let telemetry_interval = (raw.audit_telemetry_interval > 0)
            .then(|| Duration::from_secs(raw.audit_telemetry_interval));

        let listen_sse = raw.listen_sse.into();

        Ok(LockServiceConfig {
            config_uri,
            dynamic_config: raw.dynamic_configuration.into(),
            ssa_jwt,
            log_interval,
            health_interval,
            telemetry_interval,
            listen_sse,
            log_level: raw.log_level,
            accept_invalid_certs: raw.accept_invalid_certs.into(),
        })
    }
}

/// Raw memory log config
pub struct MemoryLogConfigRaw {
    /// Log TTL
    pub log_ttl: u64,
    /// Max item size
    pub max_item_size: Option<usize>,
    /// Max items
    pub max_items: Option<usize>,
}

#[cfg(test)]
mod tests {
    use super::*;
    use test_utils::assert_eq;

    #[test]
    fn log_ttl_is_kept_between_one_second_and_ten_years() {
        let ten_years = chrono::Duration::seconds(MAX_TTL_SECS);
        let max_secs = u64::try_from(MAX_TTL_SECS).expect("MAX_TTL_SECS is positive");

        assert_eq!(
            LogTtl::from_secs(u64::MAX).as_duration(),
            ten_years,
            "u64::MAX should be capped to 10 years"
        );
        assert_eq!(
            LogTtl::from_secs(max_secs + 1).as_duration(),
            ten_years,
            "a TTL just above 10 years should be capped to 10 years"
        );
        assert_eq!(
            LogTtl::from_secs(max_secs).as_duration(),
            ten_years,
            "a TTL of exactly 10 years should be kept"
        );
        assert_eq!(
            LogTtl::from_secs(1).as_duration(),
            chrono::Duration::seconds(1),
            "a TTL of 1 second should be kept"
        );
        assert_eq!(
            LogTtl::from_secs(0).as_duration(),
            chrono::Duration::seconds(1),
            "a TTL of 0 should be raised to 1 second"
        );
    }

    #[test]
    fn log_ttl_serializes_as_seconds() {
        assert_eq!(
            serde_json::to_value(LogTtl::from_secs(86_400)).expect("LogTtl should serialize"),
            serde_json::json!(86_400),
            "LogTtl should serialize as a number of seconds"
        );
        assert_eq!(
            serde_json::from_value::<LogTtl>(serde_json::json!(u64::MAX))
                .expect("u64::MAX should deserialize"),
            LogTtl::from_secs(u64::MAX),
            "a deserialized TTL should be capped like LogTtl::from_secs"
        );
        assert_eq!(
            serde_json::from_value::<LogTtl>(serde_json::json!(0))
                .expect("a TTL of 0 should deserialize"),
            LogTtl::from_secs(1),
            "a deserialized TTL of 0 should be raised to 1 second"
        );
    }
}
