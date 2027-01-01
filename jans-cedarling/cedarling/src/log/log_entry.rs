// This software is available under the Apache-2.0 license.
// See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
//
// Copyright (c) 2024, Gluu, Inc.

//! # Log entry
//! The module contains structs for logging events.

use std::collections::{HashMap, HashSet};
use std::fmt::Display;
use std::hash::Hash;

use super::LogLevel;
use super::interface::{Indexed, Loggable};
use super::log_timestamp::LogTimestamp;
use crate::authz::DroppedToken;
use crate::common::policy_store::PoliciesContainer;
use crate::lock::AuditPayload;
use crate::log::loggable_fn::LoggableFn;
use crate::trace::TraceRecordStatus;
use cedar_policy::EntityUid;
use jans_trace_core::Digest;
use rand::Rng;
use rand::{SeedableRng, rngs::StdRng};
use smol_str::{SmolStr, ToSmolStr};
use std::sync::{LazyLock, Mutex};
use uuid7::Uuid;

/// [`LogEntry`] is a struct that encapsulates all relevant data for logging events.
#[derive(Debug, Clone, PartialEq, serde::Serialize, serde::Deserialize)]
pub struct LogEntry {
    /// base information of entry
    /// it is unwrap to flatten structure
    #[serde(flatten)]
    pub base: BaseLogEntry,

    /// message of the event
    pub msg: String,
    /// authorization information of the event
    #[serde(flatten)]
    pub auth_info: Option<AuthorizationLogInfo>,
    /// error message
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error_msg: Option<String>,
    /// cedar-policy language  version
    #[serde(skip_serializing_if = "Option::is_none")]
    pub cedar_lang_version: Option<semver::Version>,
    /// cedar-policy sdk  version
    #[serde(skip_serializing_if = "Option::is_none")]
    pub cedar_sdk_version: Option<semver::Version>,
    /// Git commit hash at build time
    #[serde(skip_serializing_if = "Option::is_none")]
    pub build_commit: Option<String>,
    /// Build timestamp in RFC 3339 format
    #[serde(skip_serializing_if = "Option::is_none")]
    pub build_timestamp: Option<String>,
    /// Shared batch correlation id, indexed for lookup via
    /// [`LogStorage::get_logs_by_request_id`].
    #[serde(skip_serializing_if = "Option::is_none")]
    pub batch_id: Option<Uuid>,
}

impl LogEntry {
    pub(crate) fn new(base: BaseLogEntry) -> LogEntry {
        Self {
            base,
            auth_info: None,
            msg: String::new(),
            error_msg: None,
            cedar_lang_version: None,
            cedar_sdk_version: None,
            build_commit: None,
            build_timestamp: None,
            batch_id: None,
        }
    }

    pub(crate) fn set_message(mut self, message: String) -> Self {
        self.msg = message;
        self
    }

    pub(crate) fn set_error(mut self, error: String) -> Self {
        self.error_msg = Some(error);
        self
    }

    pub(crate) fn set_auth_info(mut self, auth_info: AuthorizationLogInfo) -> Self {
        self.auth_info = Some(auth_info);
        self
    }

    pub(crate) fn set_cedar_version(mut self) -> Self {
        self.cedar_lang_version = Some(cedar_policy::get_lang_version());
        self.cedar_sdk_version = Some(cedar_policy::get_sdk_version());
        self
    }

    pub(crate) fn set_build_info(
        mut self,
        build_commit: Option<&str>,
        build_timestamp: Option<&str>,
    ) -> Self {
        self.build_commit = build_commit.map(ToString::to_string);
        self.build_timestamp = build_timestamp.map(ToString::to_string);
        self
    }

    /// Attach a `batch_id` to this entry for indexing and audit correlation.
    pub(crate) fn set_batch_id(mut self, batch_id: Uuid) -> Self {
        self.batch_id = Some(batch_id);
        self
    }
}

impl Indexed for LogEntry {
    fn get_id(&self) -> Uuid {
        self.base.get_id()
    }

    fn get_additional_ids(&self) -> Vec<Uuid> {
        let mut ids = self.base.get_additional_ids();
        ids.extend(self.batch_id);
        ids
    }

    fn get_tags(&self) -> Vec<&str> {
        self.base.get_tags()
    }
}

impl Loggable for LogEntry {
    fn get_log_level(&self) -> Option<LogLevel> {
        self.base.get_log_level()
    }
}

/// Type of log entry
#[derive(
    Debug,
    Clone,
    Copy,
    PartialEq,
    serde::Serialize,
    serde::Deserialize,
    strum::IntoStaticStr,
    derive_more::Display,
)]
pub enum LogType {
    Decision,
    System,
    Metric,
}

/// Log information about authorization request
#[derive(Debug, Clone, PartialEq, serde::Serialize, serde::Deserialize)]
pub struct AuthorizationLogInfo {
    /// cedar-policy action
    pub action: String,
    /// cedar-policy resource
    pub resource: String,
    /// cedar-policy context
    pub context: serde_json::Value,
    /// cedar-policy entities json presentation for forensic analysis
    pub entities: serde_json::Value,
    /// List of authorize info entries for debug
    pub authorize_info: Vec<AuthorizeInfo>,
    /// is authorized
    pub authorized: bool,
}

/// Workload authorize info
#[derive(Debug, Clone, PartialEq, serde::Serialize, serde::Deserialize)]
pub struct AuthorizeInfo {
    /// cedar-policy principal
    pub principal: String,
    /// cedar-policy diagnostics information
    pub diagnostics: Diagnostics,
    /// cedar-policy decision
    pub decision: Decision,
}

/// Cedar-policy decision of the authorization
#[derive(
    Debug, Clone, PartialEq, Eq, Copy, serde::Serialize, serde::Deserialize, strum::AsRefStr,
)]
#[serde(rename_all = "UPPERCASE")]
pub enum Decision {
    /// Determined that the request should be allowed
    Allow,
    /// Determined that the request should be denied.
    Deny,
}

impl Display for Decision {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Decision::Allow => f.write_str("ALLOW"),
            Decision::Deny => f.write_str("DENY"),
        }
    }
}

#[doc(hidden)]
impl From<cedar_policy::Decision> for Decision {
    fn from(value: cedar_policy::Decision) -> Self {
        match value {
            cedar_policy::Decision::Allow => Decision::Allow,
            cedar_policy::Decision::Deny => Decision::Deny,
        }
    }
}

impl From<bool> for Decision {
    fn from(value: bool) -> Self {
        if value { Self::Allow } else { Self::Deny }
    }
}

/// An error occurred when evaluating a policy
#[derive(Debug, Clone, PartialEq, serde::Serialize, serde::Deserialize)]
pub struct PolicyEvaluationError {
    /// Id of the policy with an error
    pub id: String,
    /// Underlying evaluation error string representation
    pub error: String,
}

#[doc(hidden)]
impl From<&cedar_policy::AuthorizationError> for PolicyEvaluationError {
    fn from(value: &cedar_policy::AuthorizationError) -> Self {
        match value {
            cedar_policy::AuthorizationError::PolicyEvaluationError(policy_evaluation_error) => {
                Self {
                    id: policy_evaluation_error.policy_id().to_string(),
                    error: policy_evaluation_error.inner().to_string(),
                }
            },
        }
    }
}

/// Diagnostics providing more information on how a `Decision` was reached
#[derive(Debug, Default, Clone, PartialEq, serde::Serialize, serde::Deserialize)]
pub struct Diagnostics {
    /// `PolicyId`s of the policies that contributed to the decision.
    /// If no policies applied to the request, this set will be empty.
    pub reason: HashSet<PolicyInfo>,
    /// Errors that occurred during authorization. The errors should be
    /// treated as unordered, since policies may be evaluated in any order.
    pub errors: Vec<PolicyEvaluationError>,
}

#[derive(Debug, Default, Clone, PartialEq, serde::Serialize)]
pub(crate) struct DiagnosticsSummary {
    /// `PolicyId`s of the policies that contributed to the decision.
    pub reason: HashSet<PolicyInfo>,
    /// Errors that occurred during authorization.
    pub errors: Vec<PolicyEvaluationError>,
}

impl DiagnosticsSummary {
    pub(crate) fn from_diagnostics(diagnostics: &[Diagnostics]) -> Self {
        let mut reason: HashSet<PolicyInfo> = HashSet::new();
        let mut errors = Vec::new();

        for diagnostic in diagnostics {
            reason.extend(diagnostic.reason.iter().cloned());
            errors.extend(diagnostic.errors.iter().cloned());
        }

        Self { reason, errors }
    }
}

/// Policy diagnostic info
#[derive(Debug, Default, Clone, Eq, PartialEq, serde::Serialize, serde::Deserialize)]
pub struct PolicyInfo {
    pub id: SmolStr,
    pub description: Option<SmolStr>,
}

impl Hash for PolicyInfo {
    fn hash<H: std::hash::Hasher>(&self, state: &mut H) {
        self.id.hash(state);
    }
}

impl Diagnostics {
    /// Create new [`Diagnostics`] info structure for logging based on [`cedar_policy::Diagnostics`]
    pub(crate) fn new(
        cedar_diagnostic: &cedar_policy::Diagnostics,
        policies: &PoliciesContainer,
    ) -> Self {
        let errors = cedar_diagnostic
            .errors()
            .map(std::convert::Into::into)
            .collect();

        let reason = cedar_diagnostic
            .reason()
            .map(|policy_id| {
                let id: SmolStr = policy_id.to_string().into();

                PolicyInfo {
                    description: policies
                        .get_policy_description(id.as_str())
                        .map(SmolStr::from),
                    id,
                }
            })
            .collect::<HashSet<_>>();

        Self { reason, errors }
    }
}

/// log entry for decision
#[derive(Debug, Clone, PartialEq, serde::Serialize)]
pub(crate) struct DecisionLogEntry {
    /// base information of entry
    /// it is unwrap to flatten structure
    #[serde(flatten)]
    pub base: BaseLogEntry,
    /// id of policy store
    pub policystore_id: SmolStr,
    /// version of policy store
    pub policystore_version: SmolStr,
    /// SHA-256 digest of the policy archive used for this decision.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub bundle_hash: Option<Digest>,
    /// `bundle_hash` covers only the store, so the request's own policies are named here.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub custom_policies: Option<CustomPoliciesLogInfo>,
    /// describe what principal was active on authorization request
    pub principal: Vec<SmolStr>,
    /// If this Cedarling has registered with a Lock Server, what is the `client_id` it received
    #[serde(skip_serializing_if = "Option::is_none")]
    pub lock_client_id: Option<String>,
    /// diagnostic info about policy and errors as result of cedarling
    pub diagnostics: DiagnosticsSummary,
    /// action UID for request
    pub action: String,
    /// resource UID for request
    pub resource: String,
    /// decision for request
    pub decision: Decision,
    /// Dictionary with the token type and claims which should be included in the log
    #[serde(skip_serializing_if = "LogTokensInfo::is_empty")]
    pub tokens: LogTokensInfo,
    /// time in micro-seconds spent for decision
    pub decision_time_micro_sec: i64,
    /// Information about pushed data that was injected into the context
    #[serde(skip_serializing_if = "Option::is_none")]
    pub pushed_data: Option<PushedDataInfo>,
    /// Shared correlation id when this entry was produced from a batch
    /// authorization call. `None` for single-item calls.
    ///
    /// Indexed via [`get_additional_ids`](Indexed::get_additional_ids) — use
    /// [`LogStorage::get_logs_by_request_id`] to retrieve all decision entries
    /// belonging to one batch.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub batch_id: Option<Uuid>,
    /// Tokens dropped from a multi-issuer decision (claim-free; every reason
    /// serializes a non-empty `message`). Absent from
    /// the serialized entry when empty, so single-issuer and unsigned decision
    /// logs are unchanged.
    #[serde(skip_serializing_if = "Vec::is_empty")]
    pub dropped_tokens: Vec<DroppedToken>,
    /// What happened to the TRACE record of this decision. Absent when TRACE is
    /// disabled.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub trace_record_status: Option<TraceRecordStatus>,
}

/// Telemetry log entry following the 3-map model.
///
/// Contains per-policy evaluation counts, classified error counters, and
/// operational statistics for a single telemetry interval.
#[derive(Debug, Clone, PartialEq, serde::Serialize, serde::Deserialize)]
pub(crate) struct MetricsLogEntry {
    #[serde(flatten)]
    pub base: BaseLogEntry,
    /// Per-policy evaluation counts (`policy_id` → count)
    pub policy_stats: HashMap<String, i64>,
    /// Classified error counters (`error_key` → count)
    pub error_counters: HashMap<String, i64>,
    /// Operational metrics (`stat_key` → value)
    pub operational_stats: HashMap<String, i64>,
    /// Duration of the collection interval in seconds
    pub interval_secs: i64,
}

/// Which custom policies took part in a decision, without logging a tenant's rules.
#[derive(Debug, Clone, PartialEq, serde::Serialize)]
pub(crate) struct CustomPoliciesLogInfo {
    pub set_id: SmolStr,
    /// Tells apart two versions of one set.
    pub hash: Digest,
}

/// Information about pushed data injected into the authorization context
#[derive(Debug, Clone, PartialEq, serde::Serialize)]
pub(crate) struct PushedDataInfo {
    /// Keys of the data entries that were injected
    pub keys: Vec<SmolStr>,
}

impl DecisionLogEntry {
    pub(crate) fn principal(user: bool, workload: bool) -> Vec<SmolStr> {
        let mut tags = Vec::with_capacity(2);
        if user {
            tags.push("User".into());
        }
        if workload {
            tags.push("Workload".into());
        }
        tags
    }

    pub(crate) fn all_principals(principals: &[EntityUid]) -> Vec<SmolStr> {
        principals
            .iter()
            .map(|uid| uid.type_name().to_smolstr())
            .collect()
    }
}

impl Indexed for DecisionLogEntry {
    fn get_id(&self) -> Uuid {
        self.base.get_id()
    }

    fn get_additional_ids(&self) -> Vec<Uuid> {
        let mut ids = self.base.get_additional_ids();
        ids.extend(self.batch_id);
        ids
    }

    fn get_tags(&self) -> Vec<&str> {
        self.base.get_tags()
    }
}

impl Loggable for DecisionLogEntry {
    fn get_log_level(&self) -> Option<LogLevel> {
        self.base.get_log_level()
    }

    fn to_audit_payload(&self) -> Option<AuditPayload> {
        Some(AuditPayload::Decision(Box::new(self.clone())))
    }
}

impl Indexed for MetricsLogEntry {
    fn get_id(&self) -> Uuid {
        self.base.get_id()
    }

    fn get_additional_ids(&self) -> Vec<Uuid> {
        self.base.get_additional_ids()
    }

    fn get_tags(&self) -> Vec<&str> {
        self.base.get_tags()
    }
}

impl Loggable for MetricsLogEntry {
    fn get_log_level(&self) -> Option<LogLevel> {
        self.base.get_log_level()
    }

    fn to_audit_payload(&self) -> Option<AuditPayload> {
        Some(AuditPayload::Metric(Box::new(self.clone())))
    }
}

fn get_std_rng() -> StdRng {
    StdRng::try_from_rng(&mut rand::rngs::SysRng).expect("failed to seed StdRng from OS RNG")
}

/// Custom uuid generation function to avoid using [`std::time`] because it makes panic in WASM
//
// TODO: maybe using wasm we can use `js_sys::Date::now()`
// Static variable initialize only once at start of program and available during all program live cycle.
// Import inside function guarantee that it is used only inside function.
pub(crate) fn gen_uuid7() -> Uuid {
    use std::cell::RefCell;
    use uuid7::V7Generator;

    // from docs uuid7 crate
    // The rollback_allowance parameter specifies the amount of unix_ts_ms rollback that is considered significant.
    // A suggested value is 10_000 (milliseconds).
    const ROLLBACK_ALLOWANCE: u64 = 10_000;

    // Thread-local generator avoids the global `Mutex::lock` on the request-id hot path.
    // Monotonicity is preserved per-thread; UUIDs remain time-ordered across threads via the
    // millisecond timestamp, which is sufficient for unique identifiers (no documented global
    // monotonic-ordering guarantee). Under `wasm32-unknown-unknown` this collapses to a single
    // static slot (single-threaded), still removing the lock.
    thread_local! {
        static V7_GENERATOR: RefCell<
            V7Generator<uuid7::generator::with_rand010::Adapter<StdRng>>,
        > = {
            let mut g = V7Generator::with_rand010(get_std_rng());
            g.set_rollback_allowance(ROLLBACK_ALLOWANCE);
            RefCell::new(g)
        };
    }

    let custom_unix_ts_ms = chrono::Utc::now().timestamp_millis();

    V7_GENERATOR.with(|g| {
        g.borrow_mut()
            .generate_or_reset_with_ts(custom_unix_ts_ms.cast_unsigned())
    })
}

/// Generates a new `UUIDv4` object utilizing the random number generator inside.
///
/// The implementation is based on the `uuid7::uuid4` function.
pub(crate) fn gen_uuid4() -> Uuid {
    static RND_UUID4: LazyLock<Mutex<StdRng>> = LazyLock::new(|| Mutex::new(get_std_rng()));

    let mut bytes = [0u8; 16];
    RND_UUID4
        .lock()
        .expect("RND_UUID4 should be locked")
        .fill_bytes(&mut bytes);

    bytes[6] = (bytes[6] & 0x0F) | 0x40;
    bytes[8] = (bytes[8] & 0x3F) | 0x80;
    Uuid::from(bytes)
}

#[derive(Debug, Clone, PartialEq, serde::Serialize, serde::Deserialize)]
pub struct BaseLogEntry {
    /// Unique identifier for this event.
    /// It should be uuid7
    pub id: Uuid,
    /// identifier for bunch of events (whole request)
    #[serde(skip_serializing_if = "Option::is_none")]
    pub request_id: Option<Uuid>,
    /// When this entry was created
    pub timestamp: LogTimestamp,
    /// kind of log entry
    pub log_kind: LogType,
    /// log level of entry
    #[serde(skip_serializing_if = "Option::is_none")]
    pub level: Option<LogLevel>,
}

impl BaseLogEntry {
    /// Create new [`BaseLogEntry`] for System log with required `request_id`
    pub(crate) fn new_system(log_level: LogLevel, request_id: Uuid) -> Self {
        Self::new_system_opt_request_id(log_level, Some(request_id))
    }

    /// Create new [`BaseLogEntry`] for Decision log with required `request_id`
    pub(crate) fn new_decision(request_id: Uuid) -> Self {
        Self::new_decision_opt_request_id(Some(request_id))
    }

    #[allow(dead_code)]
    /// Create new [`BaseLogEntry`] for Metric log with required `request_id`
    pub(crate) fn new_metric(request_id: Uuid) -> Self {
        Self::new_metric_opt_request_id(Some(request_id))
    }

    /// Create new [`BaseLogEntry`] for System log with optional `request_id`
    /// Only System log can have log level
    pub(crate) fn new_system_opt_request_id(log_level: LogLevel, request_id: Option<Uuid>) -> Self {
        Self::new_opt_request_id(LogType::System, Some(log_level), request_id)
    }

    /// Create new [`BaseLogEntry`] for Decision log with optional `request_id`
    pub(crate) fn new_decision_opt_request_id(request_id: Option<Uuid>) -> Self {
        Self::new_opt_request_id(LogType::Decision, None, request_id)
    }

    /// Create new [`BaseLogEntry`] for Metric log with optional `request_id`
    pub(crate) fn new_metric_opt_request_id(request_id: Option<Uuid>) -> Self {
        Self::new_opt_request_id(LogType::Metric, None, request_id)
    }

    fn new_opt_request_id(
        log_type: LogType,
        log_level: Option<LogLevel>,
        request_id: Option<Uuid>,
    ) -> Self {
        let default_log_level = if log_type == LogType::System {
            Some(if let Some(log_level_val) = log_level {
                log_level_val
            } else {
                LogLevel::TRACE
            })
        } else {
            None
        };

        Self {
            id: gen_uuid7(),
            request_id,
            timestamp: LogTimestamp::now(),
            log_kind: log_type,
            level: default_log_level,
        }
    }

    /// Create [`LoggableFn`] from [`BaseLogEntry`]
    pub(crate) fn with_fn<F, R>(self, builder: F) -> LoggableFn<F>
    where
        R: Loggable + Indexed,
        for<'a> F: Fn(BaseLogEntry) -> R,
    {
        LoggableFn::new(self, builder)
    }
}

impl Indexed for BaseLogEntry {
    fn get_id(&self) -> Uuid {
        self.id
    }

    fn get_additional_ids(&self) -> Vec<Uuid> {
        // return empty vec if value is None
        self.request_id.into_iter().collect()
    }

    fn get_tags(&self) -> Vec<&'static str> {
        let mut tags = Vec::with_capacity(2);
        tags.push(self.log_kind.into());

        if let Some(level) = self.level {
            tags.push(level.into());
        }

        tags
    }
}

impl Loggable for BaseLogEntry {
    fn get_log_level(&self) -> Option<LogLevel> {
        self.level
    }
}

#[derive(Debug, Clone, PartialEq, serde::Serialize)]
pub(crate) struct LogTokensInfo(pub HashMap<String, HashMap<String, serde_json::Value>>);

impl LogTokensInfo {
    /// Build the decision-log view of the tokens used in a decision, keyed by
    /// entity type.
    pub(crate) fn new(tokens: &[crate::jwt::ValidatedToken], decision_log_jwt_id: &str) -> Self {
        let tokens_logging_info = tokens
            .iter()
            .map(|entry| {
                (
                    entry.token_type.entity_type().to_string(),
                    entry.token.logging_info(decision_log_jwt_id),
                )
            })
            .collect::<HashMap<String, HashMap<String, serde_json::Value>>>();

        Self(tokens_logging_info)
    }

    pub(crate) fn empty() -> Self {
        Self(HashMap::new())
    }

    pub(crate) fn is_empty(&self) -> bool {
        self.0.is_empty()
    }
}

#[cfg(test)]
mod tests {
    use super::{BaseLogEntry, Uuid, gen_uuid7};
    use chrono::{DateTime, SubsecRound, Utc};
    use std::collections::HashSet;
    use std::sync::{Arc, Mutex};
    use std::thread;

    /// Reading the clock in local time fails this only on a host outside UTC, for example
    /// with `TZ=Asia/Tokyo`.
    #[test]
    fn new_entry_has_the_current_utc_time() {
        let before = Utc::now().trunc_subsecs(3);
        let entry = serde_json::to_value(BaseLogEntry::new_decision(gen_uuid7()))
            .expect("a log entry should serialize");
        let after = Utc::now();

        let timestamp: DateTime<Utc> = entry["timestamp"]
            .as_str()
            .expect("timestamp should be a string")
            .parse()
            .expect("timestamp should be RFC 3339");
        assert!(
            (before..=after).contains(&timestamp),
            "timestamp {timestamp} should be between {before} and {after}"
        );
    }

    #[test]
    fn gen_uuid7_thread_local_storm_is_unique() {
        const THREADS: usize = 32;
        const PER_THREAD: usize = 5_000;

        let collected: Arc<Mutex<Vec<Uuid>>> = Arc::new(Mutex::new(Vec::new()));

        thread::scope(|scope| {
            for _ in 0..THREADS {
                let collected = Arc::clone(&collected);
                scope.spawn(move || {
                    let mut local = Vec::with_capacity(PER_THREAD);
                    for _ in 0..PER_THREAD {
                        local.push(gen_uuid7());
                    }
                    collected.lock().expect("collect lock").extend(local);
                });
            }
        });

        let ids = collected.lock().expect("collect lock");
        assert_eq!(
            ids.len(),
            THREADS * PER_THREAD,
            "all UUIDs generated by worker threads should be collected"
        );

        assert!(
            ids.iter().all(|id| id.as_bytes()[6] >> 4 == 0x7),
            "all generated UUIDs should have the UUIDv7 version nibble"
        );

        let unique: HashSet<&Uuid> = ids.iter().collect();
        assert_eq!(
            unique.len(),
            ids.len(),
            "uuid7 collision under thread storm"
        );
    }
}
