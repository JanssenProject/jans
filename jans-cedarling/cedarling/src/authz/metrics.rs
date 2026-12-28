// This software is available under the Apache-2.0 license.
// See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
//
// Copyright (c) 2024, Gluu, Inc.

//! Telemetry metrics collection following the Cedarling Telemetry RFC.
//!
//! Collects three categories of metrics:
//! - `policy_stats`: per-policy evaluation counts
//! - `error_counters`: classified error counts
//! - `operational_stats`: authorization, cache, JWT, data, lock, and instance metrics
//!
//! All counters reset at each telemetry interval. Gauges reflect point-in-time snapshots.

use chrono::{DateTime, Utc};
use hdrhistogram::Histogram;
use serde::Serialize;
use std::{
    collections::HashMap,
    sync::{
        Mutex, RwLock,
        atomic::{AtomicI64, Ordering},
    },
    time::Duration,
};

use crate::{
    authz::error_metrics::ErrorMetricKey,
    init::policy_store_refresh::{RefreshOutcome, RefreshStrategy},
    log::Decision,
    trace::{EmitterEvent, TraceRecordStatus},
};

const INTERVAL_LOCK_POISONED: &str = "interval lock poisoned";
const TIMING_LOCK_POISONED: &str = "timing recorder lock poisoned";
const POLICY_STATS_READ_LOCK_POISONED: &str = "policy_stats read lock poisoned";
const POLICY_STATS_WRITE_LOCK_POISONED: &str = "policy_stats write lock poisoned";
const ERROR_COUNTERS_LOCK_POISONED: &str = "error_counters lock poisoned";

/// Timing statistics using HDR histogram
#[derive(Debug)]
struct TimingRecorder {
    histogram: Histogram<u64>,
}

impl TimingRecorder {
    fn new() -> Self {
        Self {
            // 3 significant figures gives <0.1% error across the full range of
            // representable values. At microsecond granularity this is more than enough
            histogram: Histogram::new(3).expect("HDR histogram config valid"),
        }
    }

    /// Record eval time in microseconds
    fn record(&mut self, value: i64) {
        if value > 0 {
            let _ = self.histogram.record(value.cast_unsigned());
        }
    }

    /// Drain and compute percentiles, reset for next interval
    fn drain_and_compute(&mut self) -> (i64, i64, i64, i64) {
        if self.histogram.is_empty() {
            (0, 0, 0, 0)
        } else {
            let result = (
                self.histogram.value_at_quantile(0.50).cast_signed(),
                self.histogram.value_at_quantile(0.95).cast_signed(),
                self.histogram.value_at_quantile(0.99).cast_signed(),
                self.histogram.max().cast_signed(),
            );
            self.histogram.clear();
            result
        }
    }
}

/// Per-policy statistics tracking evaluation outcomes
#[derive(Debug, Default)]
pub(crate) struct PolicyStats {
    /// Number of times this policy contributed to a decision
    evaluations: AtomicI64,
    /// Number of times this policy contributed to an ALLOW decision
    allow_count: AtomicI64,
    /// Number of times this policy contributed to a DENY decision
    deny_count: AtomicI64,
}

impl PolicyStats {
    fn record(&self, decision: Decision) {
        self.evaluations.fetch_add(1, Ordering::Relaxed);
        match decision {
            Decision::Allow => self.allow_count.fetch_add(1, Ordering::Relaxed),
            Decision::Deny => self.deny_count.fetch_add(1, Ordering::Relaxed),
        };
    }

    fn snapshot(&self) -> PolicyStatsSnapshot {
        PolicyStatsSnapshot {
            evaluations: self.evaluations.load(Ordering::Relaxed),
            allow_count: self.allow_count.load(Ordering::Relaxed),
            deny_count: self.deny_count.load(Ordering::Relaxed),
        }
    }
}

/// Immutable snapshot of policy statistics
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct PolicyStatsSnapshot {
    evaluations: i64,
    allow_count: i64,
    deny_count: i64,
}

/// Serde helper writing [`MetricsSnapshot::interval`] as fractional seconds
/// under the `interval_secs` key.
///
/// This is the canonical JSON shape for the public Rust API. `Duration`'s own
/// `Serialize` emits a `{ secs, nanos }` object, which is a poor public JSON
/// shape, and whole seconds would silently report `0` for any interval shorter
/// than a second. Float seconds keep the field a single number without
/// discarding the sub-second part.
///
/// Language bindings that expose a native duration type set it directly rather
/// than reading this key (Go sends whole nanoseconds, Python and the rest
/// convert to their own type), and the Lock telemetry ticker builds its own
/// `MetricsLogEntry`. This impl is what Rust consumers get.
mod interval_serde {
    use serde::Serializer;
    use std::time::Duration;

    pub(super) fn serialize<S>(duration: &Duration, serializer: S) -> Result<S::Ok, S::Error>
    where
        S: Serializer,
    {
        serializer.serialize_f64(duration.as_secs_f64())
    }
}

/// Telemetry snapshot containing the three metric maps and interval duration.
///
/// Destructive read: produced by [`MetricsCollector::snapshot_and_reset`],
/// which returns the counters and resets them.
#[derive(Debug, Clone, Serialize)]
pub struct MetricsSnapshot {
    /// Per-policy evaluation counts (`policy_id`, `policy_id.allow`, `policy_id.deny`).
    /// Custom policies count per set, as `set_id/*`.
    pub policy_stats: HashMap<String, i64>,
    /// Classified error counters keyed by the error's metric key.
    pub error_counters: HashMap<String, i64>,
    /// Operational counters and gauges (authorization, cache, JWT, data, lock).
    pub operational_stats: HashMap<String, i64>,
    /// Duration of the snapshot interval with sub-second precision.
    /// Serialized as `interval_secs`, fractional seconds.
    #[serde(rename = "interval_secs", serialize_with = "interval_serde::serialize")]
    pub interval: Duration,
}

impl MetricsSnapshot {
    /// [`Self::interval`] as whole seconds, saturating, for the Lock proto
    /// `TelemetryEntry` field 8 (`audit.proto`), which is an `int64`.
    pub(crate) fn interval_secs_i64(&self) -> i64 {
        i64::try_from(self.interval.as_secs()).unwrap_or(i64::MAX)
    }
}

/// Error returned by [`crate::Cedarling::drain_metrics`] when
/// local metric snapshots are not available.
#[derive(Debug, thiserror::Error)]
pub enum MetricsError {
    /// Local metrics collection is disabled at bootstrap. Enable it by setting
    /// `CEDARLING_METRICS_COLLECTION=enabled`.
    #[error("metrics collection is disabled")]
    Disabled,
    /// The metrics collector is owned by the Lock telemetry ticker, so local
    /// snapshots would steal its counters. Enabling
    /// `CEDARLING_METRICS_COLLECTION` will not help.
    /// Returned whenever `CEDARLING_LOCK_TELEMETRY_INTERVAL` is set, even if
    /// the Lock server has no telemetry endpoint and metrics are not shipped
    /// anywhere: the ticker is spawned based on the interval alone.
    #[error("metrics collection is owned by the lock telemetry ticker")]
    LockTelemetry,
}

/// How metric snapshots are exposed. Computed once at bootstrap.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum MetricsMode {
    /// Metrics are not collected; local snapshots fail with
    /// [`MetricsError::Disabled`].
    Disabled,
    /// Metrics are collected locally and can be snapshotted by the caller.
    Local,
    /// A Lock telemetry ticker owns the collector; local snapshots fail with
    /// [`MetricsError::LockTelemetry`].
    LockTelemetry,
}

impl MetricsMode {
    /// Whether the collector records at all. [`MetricsMode::LockTelemetry`]
    /// collects like [`MetricsMode::Local`]; the two differ only in who is
    /// allowed to drain.
    pub(crate) fn collects(self) -> bool {
        !matches!(self, Self::Disabled)
    }
}

/// Resolve the collector mode from the lock-telemetry and local-collection flags.
///
/// Lock telemetry always takes precedence: when it is active, the ticker owns
/// the collector and local snapshotting would steal its counters.
pub(crate) fn resolve_metrics_mode(
    lock_telemetry_active: bool,
    metrics_collection: bool,
) -> MetricsMode {
    if lock_telemetry_active {
        MetricsMode::LockTelemetry
    } else if metrics_collection {
        MetricsMode::Local
    } else {
        MetricsMode::Disabled
    }
}

/// All state that resets at each telemetry interval.
///
/// Swapped atomically in [`MetricsCollector::snapshot_and_reset`], so any new
/// counter added here is guaranteed to be reset — no manual zeroing required.
#[derive(Debug)]
struct IntervalState {
    start: DateTime<Utc>,

    authz_requests_total: AtomicI64,
    authz_requests_unsigned: AtomicI64,
    authz_requests_multi_issuer: AtomicI64,
    authz_decision_allow: AtomicI64,
    authz_decision_deny: AtomicI64,
    authz_errors_total: AtomicI64,
    /// Total number of batch authorization calls in this interval (all flows).
    authz_batch_total: AtomicI64,
    /// Cumulative item count across all batch calls in this interval;
    /// divide by [`Self::authz_batch_total`] for the mean batch size.
    authz_batch_items: AtomicI64,
    /// Number of unsigned batch authorization calls in this interval.
    authz_batch_unsigned: AtomicI64,
    /// Cumulative item count across unsigned batch calls in this interval.
    authz_batch_unsigned_items: AtomicI64,
    /// Number of multi-issuer batch authorization calls in this interval.
    authz_batch_multi_issuer: AtomicI64,
    /// Cumulative item count across multi-issuer batch calls in this interval.
    authz_batch_multi_issuer_items: AtomicI64,

    timing_recorder: Mutex<TimingRecorder>,
    last_eval_time_us: AtomicI64,

    token_cache_hits: AtomicI64,
    token_cache_misses: AtomicI64,
    token_cache_evictions: AtomicI64,

    jwt_validations_total: AtomicI64,
    jwt_validations_success: AtomicI64,
    jwt_validations_failed: AtomicI64,

    custom_token_total: AtomicI64,
    custom_token_success: AtomicI64,
    custom_token_failed: AtomicI64,
    custom_token_timing_recorder: Mutex<TimingRecorder>,
    last_custom_token_time_us: AtomicI64,

    data_push_ops: AtomicI64,
    data_get_ops: AtomicI64,
    data_remove_ops: AtomicI64,

    /// One counter per [`TraceRecordStatus::ALL`] entry, in the same order.
    trace_record_statuses: [AtomicI64; TraceRecordStatus::ALL.len()],
    /// One counter per [`EmitterEvent::ALL`] entry, in the same order.
    trace_emitter_events: [AtomicI64; EmitterEvent::ALL.len()],

    policy_stats: RwLock<HashMap<String, PolicyStats>>,
    error_counters: RwLock<HashMap<String, i64>>,
}

impl IntervalState {
    fn new(start: DateTime<Utc>) -> Self {
        Self {
            start,
            authz_requests_total: AtomicI64::new(0),
            authz_requests_unsigned: AtomicI64::new(0),
            authz_requests_multi_issuer: AtomicI64::new(0),
            authz_decision_allow: AtomicI64::new(0),
            authz_decision_deny: AtomicI64::new(0),
            authz_errors_total: AtomicI64::new(0),
            authz_batch_total: AtomicI64::new(0),
            authz_batch_items: AtomicI64::new(0),
            authz_batch_unsigned: AtomicI64::new(0),
            authz_batch_unsigned_items: AtomicI64::new(0),
            authz_batch_multi_issuer: AtomicI64::new(0),
            authz_batch_multi_issuer_items: AtomicI64::new(0),
            timing_recorder: Mutex::new(TimingRecorder::new()),
            last_eval_time_us: AtomicI64::new(0),
            token_cache_hits: AtomicI64::new(0),
            token_cache_misses: AtomicI64::new(0),
            token_cache_evictions: AtomicI64::new(0),
            jwt_validations_total: AtomicI64::new(0),
            jwt_validations_success: AtomicI64::new(0),
            jwt_validations_failed: AtomicI64::new(0),
            custom_token_total: AtomicI64::new(0),
            custom_token_success: AtomicI64::new(0),
            custom_token_failed: AtomicI64::new(0),
            custom_token_timing_recorder: Mutex::new(TimingRecorder::new()),
            last_custom_token_time_us: AtomicI64::new(0),
            data_push_ops: AtomicI64::new(0),
            data_get_ops: AtomicI64::new(0),
            data_remove_ops: AtomicI64::new(0),
            trace_record_statuses: Default::default(),
            trace_emitter_events: Default::default(),
            policy_stats: RwLock::new(HashMap::new()),
            error_counters: RwLock::new(HashMap::new()),
        }
    }

    /// Builds the `operational_stats` map from all counters in this interval.
    ///
    /// Accepts pre-computed values that require context outside `IntervalState`
    /// (eval-time percentiles, uptime, policy count).
    #[allow(clippy::too_many_lines)] // flat metric-map literal; splitting hurts readability
    fn to_operational_stats(
        &self,
        now: DateTime<Utc>,
        init_time: DateTime<Utc>,
        policy_count_atomic: &AtomicI64,
    ) -> HashMap<String, i64> {
        let (p50, p95, p99, max_time) = self
            .timing_recorder
            .lock()
            .expect(TIMING_LOCK_POISONED)
            .drain_and_compute();
        let (ct_p50, ct_p95, ct_p99, ct_max) = self
            .custom_token_timing_recorder
            .lock()
            .expect(TIMING_LOCK_POISONED)
            .drain_and_compute();
        let uptime_secs = now.signed_duration_since(init_time).num_seconds();
        let policy_count = policy_count_atomic.load(Ordering::Relaxed);

        let load = |a: &AtomicI64| a.load(Ordering::Relaxed);
        HashMap::from([
            (
                "authz.requests_total".to_string(),
                load(&self.authz_requests_total),
            ),
            (
                "authz.requests_unsigned".to_string(),
                load(&self.authz_requests_unsigned),
            ),
            (
                "authz.requests_multi_issuer".to_string(),
                load(&self.authz_requests_multi_issuer),
            ),
            (
                "authz.decision_allow".to_string(),
                load(&self.authz_decision_allow),
            ),
            (
                "authz.decision_deny".to_string(),
                load(&self.authz_decision_deny),
            ),
            (
                "authz.errors_total".to_string(),
                load(&self.authz_errors_total),
            ),
            (
                "authz.batch_total".to_string(),
                load(&self.authz_batch_total),
            ),
            (
                "authz.batch_items".to_string(),
                load(&self.authz_batch_items),
            ),
            (
                "authz.batch_unsigned".to_string(),
                load(&self.authz_batch_unsigned),
            ),
            (
                "authz.batch_unsigned_items".to_string(),
                load(&self.authz_batch_unsigned_items),
            ),
            (
                "authz.batch_multi_issuer".to_string(),
                load(&self.authz_batch_multi_issuer),
            ),
            (
                "authz.batch_multi_issuer_items".to_string(),
                load(&self.authz_batch_multi_issuer_items),
            ),
            (
                "authz.last_eval_time_us".to_string(),
                load(&self.last_eval_time_us),
            ),
            ("authz.eval_time_p50_us".to_string(), p50),
            ("authz.eval_time_p95_us".to_string(), p95),
            ("authz.eval_time_p99_us".to_string(), p99),
            ("authz.eval_time_max_us".to_string(), max_time),
            ("token_cache.hits".to_string(), load(&self.token_cache_hits)),
            (
                "token_cache.misses".to_string(),
                load(&self.token_cache_misses),
            ),
            (
                "token_cache.evictions".to_string(),
                load(&self.token_cache_evictions),
            ),
            (
                "jwt.validations_total".to_string(),
                load(&self.jwt_validations_total),
            ),
            (
                "jwt.validations_success".to_string(),
                load(&self.jwt_validations_success),
            ),
            (
                "jwt.validations_failed".to_string(),
                load(&self.jwt_validations_failed),
            ),
            (
                "multi_issuer.custom_token_total".to_string(),
                load(&self.custom_token_total),
            ),
            (
                "multi_issuer.custom_token_success".to_string(),
                load(&self.custom_token_success),
            ),
            (
                "multi_issuer.custom_token_failed".to_string(),
                load(&self.custom_token_failed),
            ),
            (
                "multi_issuer.custom_token_last_time_us".to_string(),
                load(&self.last_custom_token_time_us),
            ),
            ("multi_issuer.custom_token_time_p50_us".to_string(), ct_p50),
            ("multi_issuer.custom_token_time_p95_us".to_string(), ct_p95),
            ("multi_issuer.custom_token_time_p99_us".to_string(), ct_p99),
            ("multi_issuer.custom_token_time_max_us".to_string(), ct_max),
            ("data.push_ops".to_string(), load(&self.data_push_ops)),
            ("data.get_ops".to_string(), load(&self.data_get_ops)),
            ("data.remove_ops".to_string(), load(&self.data_remove_ops)),
            ("instance.uptime_secs".to_string(), uptime_secs),
            ("instance.policy_count".to_string(), policy_count),
        ])
    }
}

/// Atomics for the long-running policy-store-refresh worker.
#[derive(Debug, Default)]
struct PolicyStoreRefreshMetrics {
    last_attempt_secs: AtomicI64,
    last_success_secs: AtomicI64,
    consecutive_failures: AtomicI64,
    last_outcome: AtomicI64,
    strategy_current: AtomicI64,
    /// Cumulative count of `Conditional → HeadThenGet` transitions.
    conditional_to_head_transitions: AtomicI64,
    /// Cumulative count of `HeadThenGet → PlainGet` transitions.
    head_to_plain_transitions: AtomicI64,
    /// Cumulative count of probes that upgraded `PlainGet → HeadThenGet`.
    upgrade_to_head_transitions: AtomicI64,
    /// Cumulative count of probes that upgraded back to `Conditional`.
    upgrade_to_conditional_transitions: AtomicI64,
    outcome_success: AtomicI64,
    outcome_not_modified: AtomicI64,
    outcome_http_error: AtomicI64,
    outcome_network_error: AtomicI64,
    outcome_parse_error: AtomicI64,
    outcome_rebuild_error: AtomicI64,
    outcome_decode_error: AtomicI64,
    outcome_verification_error: AtomicI64,
}

impl PolicyStoreRefreshMetrics {
    fn record(&self, outcome: RefreshOutcome) {
        let now_secs = Utc::now().timestamp();
        self.last_attempt_secs.store(now_secs, Ordering::Relaxed);
        self.last_outcome
            .store(outcome.metric_value(), Ordering::Relaxed);

        let per_outcome = match outcome {
            RefreshOutcome::Success => &self.outcome_success,
            RefreshOutcome::NotModified => &self.outcome_not_modified,
            RefreshOutcome::HttpError => &self.outcome_http_error,
            RefreshOutcome::NetworkError => &self.outcome_network_error,
            RefreshOutcome::ParseError => &self.outcome_parse_error,
            RefreshOutcome::RebuildError => &self.outcome_rebuild_error,
            RefreshOutcome::DecodeError => &self.outcome_decode_error,
            RefreshOutcome::VerificationError => &self.outcome_verification_error,
        };
        per_outcome.fetch_add(1, Ordering::Relaxed);

        match outcome {
            RefreshOutcome::Success | RefreshOutcome::NotModified => {
                self.last_success_secs.store(now_secs, Ordering::Relaxed);
                self.consecutive_failures.store(0, Ordering::Relaxed);
            },
            RefreshOutcome::HttpError
            | RefreshOutcome::NetworkError
            | RefreshOutcome::ParseError
            | RefreshOutcome::RebuildError
            | RefreshOutcome::DecodeError
            | RefreshOutcome::VerificationError => {
                self.consecutive_failures.fetch_add(1, Ordering::Relaxed);
            },
        }
    }

    fn set_strategy_state(
        &self,
        current_strategy: RefreshStrategy,
        conditional_to_head_transitions: u32,
        head_to_plain_transitions: u32,
        upgrade_to_head_transitions: u32,
        upgrade_to_conditional_transitions: u32,
    ) {
        self.strategy_current
            .store(current_strategy.metric_value(), Ordering::Relaxed);
        self.conditional_to_head_transitions.store(
            i64::from(conditional_to_head_transitions),
            Ordering::Relaxed,
        );
        self.head_to_plain_transitions
            .store(i64::from(head_to_plain_transitions), Ordering::Relaxed);
        self.upgrade_to_head_transitions
            .store(i64::from(upgrade_to_head_transitions), Ordering::Relaxed);
        self.upgrade_to_conditional_transitions.store(
            i64::from(upgrade_to_conditional_transitions),
            Ordering::Relaxed,
        );
    }

    /// Injects non-zero counters into `ops` using the canonical `policy_store_refresh.*` keys.
    fn inject_if_nonzero(&self, ops: &mut HashMap<String, i64>) {
        insert_if_nonzero(
            ops,
            "policy_store_refresh.last_attempt_secs",
            &self.last_attempt_secs,
        );
        insert_if_nonzero(
            ops,
            "policy_store_refresh.last_success_secs",
            &self.last_success_secs,
        );
        insert_if_nonzero(
            ops,
            "policy_store_refresh.consecutive_failures",
            &self.consecutive_failures,
        );
        insert_if_nonzero(ops, "policy_store_refresh.last_outcome", &self.last_outcome);
        insert_if_nonzero(
            ops,
            "policy_store_refresh.strategy_current",
            &self.strategy_current,
        );
        insert_if_nonzero(
            ops,
            "policy_store_refresh.conditional_to_head_transitions",
            &self.conditional_to_head_transitions,
        );
        insert_if_nonzero(
            ops,
            "policy_store_refresh.head_to_plain_transitions",
            &self.head_to_plain_transitions,
        );
        insert_if_nonzero(
            ops,
            "policy_store_refresh.upgrade_to_head_transitions",
            &self.upgrade_to_head_transitions,
        );
        insert_if_nonzero(
            ops,
            "policy_store_refresh.upgrade_to_conditional_transitions",
            &self.upgrade_to_conditional_transitions,
        );
        insert_if_nonzero(
            ops,
            "policy_store_refresh.outcome_success",
            &self.outcome_success,
        );
        insert_if_nonzero(
            ops,
            "policy_store_refresh.outcome_not_modified",
            &self.outcome_not_modified,
        );
        insert_if_nonzero(
            ops,
            "policy_store_refresh.outcome_http_error",
            &self.outcome_http_error,
        );
        insert_if_nonzero(
            ops,
            "policy_store_refresh.outcome_network_error",
            &self.outcome_network_error,
        );
        insert_if_nonzero(
            ops,
            "policy_store_refresh.outcome_parse_error",
            &self.outcome_parse_error,
        );
        insert_if_nonzero(
            ops,
            "policy_store_refresh.outcome_rebuild_error",
            &self.outcome_rebuild_error,
        );
        insert_if_nonzero(
            ops,
            "policy_store_refresh.outcome_decode_error",
            &self.outcome_decode_error,
        );
        insert_if_nonzero(
            ops,
            "policy_store_refresh.outcome_verification_error",
            &self.outcome_verification_error,
        );
    }
}

/// Thread-safe telemetry metrics collector.
///
/// Uses atomic operations for hot-path counters (lock-free within each interval).
/// `record_*` methods acquire a read lock on the current [`IntervalState`] so
/// they can proceed concurrently. `snapshot_and_reset` acquires a write lock
/// once per interval and swaps the entire state for a fresh instance, guaranteeing
/// every counter is reset by construction.
#[derive(Debug)]
pub(crate) struct MetricsCollector {
    /// Resolved once at bootstrap. Decides both whether `record_*` does
    /// anything and who may drain, so the two can never disagree.
    mode: MetricsMode,
    /// State that persists across intervals
    init_time: DateTime<Utc>,
    policy_count: AtomicI64,

    /// Swapped wholesale on each snapshot; read lock for record_*, write lock for snapshot
    interval: RwLock<Box<IntervalState>>,

    // Long-running refresh-worker counters — emitted on every snapshot regardless
    // of telemetry interval (they reflect worker state, not per-interval activity).
    refresh: PolicyStoreRefreshMetrics,
}

impl MetricsCollector {
    /// The `instance.policy_count` gauge starts at zero; callers publish the
    /// real count with [`Self::set_policy_count`] once the policy store is
    /// loaded, and again after every refresh.
    pub(crate) fn new(mode: MetricsMode) -> Self {
        let now = Utc::now();
        Self {
            mode,
            init_time: now,
            policy_count: AtomicI64::new(0),
            interval: RwLock::new(Box::new(IntervalState::new(now))),
            refresh: PolicyStoreRefreshMetrics::default(),
        }
    }

    /// The mode this collector was built with, used by
    /// [`crate::Cedarling::drain_metrics`] to decide whether a local drain is
    /// allowed and which error to return when it is not.
    pub(crate) fn mode(&self) -> MetricsMode {
        self.mode
    }

    /// Records a refresh-worker tick outcome. Always runs regardless of
    /// the collector mode, since refresh state should be observable even if telemetry
    /// emission to Lock is disabled.
    pub(crate) fn record_policy_store_refresh(&self, outcome: RefreshOutcome) {
        self.refresh.record(outcome);
    }

    /// Records the current strategy and cumulative transition counts after a
    /// refresh tick. Always runs regardless of the collector mode for the same reason as
    /// [`Self::record_policy_store_refresh`].
    pub(crate) fn record_policy_store_refresh_strategy(
        &self,
        current_strategy: RefreshStrategy,
        conditional_to_head_transitions: u32,
        head_to_plain_transitions: u32,
        upgrade_to_head_transitions: u32,
        upgrade_to_conditional_transitions: u32,
    ) {
        self.refresh.set_strategy_state(
            current_strategy,
            conditional_to_head_transitions,
            head_to_plain_transitions,
            upgrade_to_head_transitions,
            upgrade_to_conditional_transitions,
        );
    }

    /// Records a completed authorization evaluation with timing and policy data.
    pub(crate) fn record_evaluation<'a>(
        &self,
        decision_time_us: i64,
        decision: Decision,
        is_unsigned: bool,
        evaluated_policies: impl Iterator<Item = (&'a str, Decision)>,
    ) {
        if !self.mode.collects() {
            return;
        }

        let interval = self.interval.read().expect(INTERVAL_LOCK_POISONED);

        interval
            .authz_requests_total
            .fetch_add(1, Ordering::Relaxed);

        if is_unsigned {
            interval
                .authz_requests_unsigned
                .fetch_add(1, Ordering::Relaxed);
        } else {
            interval
                .authz_requests_multi_issuer
                .fetch_add(1, Ordering::Relaxed);
        }

        match decision {
            Decision::Allow => interval
                .authz_decision_allow
                .fetch_add(1, Ordering::Relaxed),
            Decision::Deny => interval.authz_decision_deny.fetch_add(1, Ordering::Relaxed),
        };

        interval
            .last_eval_time_us
            .store(decision_time_us, Ordering::Relaxed);

        interval
            .timing_recorder
            .lock()
            .expect(TIMING_LOCK_POISONED)
            .record(decision_time_us);

        let policies: Vec<(&str, Decision)> = evaluated_policies.collect();
        let untracked_policies: Vec<(&str, Decision)> = {
            let stats = interval
                .policy_stats
                .read()
                .expect(POLICY_STATS_READ_LOCK_POISONED);
            policies
                .iter()
                .filter_map(|(id, pol_decision)| {
                    if let Some(entry) = stats.get(*id) {
                        entry.record(*pol_decision);
                        None
                    } else {
                        Some((*id, *pol_decision))
                    }
                })
                .collect()
        };

        if !untracked_policies.is_empty() {
            let mut stats = interval
                .policy_stats
                .write()
                .expect(POLICY_STATS_WRITE_LOCK_POISONED);
            for (id, pol_decision) in untracked_policies {
                stats
                    .entry(id.to_string())
                    .or_default()
                    .record(pol_decision);
            }
        }
    }

    /// Records a batch authorization call. Increments the aggregate
    /// `authz.batch_total` / `authz.batch_items` counters and the
    /// flow-specific pair (`authz.batch_unsigned{,_items}` or
    /// `authz.batch_multi_issuer{,_items}`).
    pub(crate) fn record_batch(&self, item_count: usize, is_unsigned: bool) {
        if !self.mode.collects() {
            return;
        }

        let items = saturating_usize_to_i64(item_count);
        let interval = self.interval.read().expect(INTERVAL_LOCK_POISONED);
        interval.authz_batch_total.fetch_add(1, Ordering::Relaxed);
        interval
            .authz_batch_items
            .fetch_add(items, Ordering::Relaxed);
        if is_unsigned {
            interval
                .authz_batch_unsigned
                .fetch_add(1, Ordering::Relaxed);
            interval
                .authz_batch_unsigned_items
                .fetch_add(items, Ordering::Relaxed);
        } else {
            interval
                .authz_batch_multi_issuer
                .fetch_add(1, Ordering::Relaxed);
            interval
                .authz_batch_multi_issuer_items
                .fetch_add(items, Ordering::Relaxed);
        }
    }

    /// Increments `authz.errors_total` and the classified counter of `err`.
    pub(crate) fn record_authz_error(&self, err: &impl ErrorMetricKey) {
        if !self.mode.collects() {
            return;
        }

        self.interval
            .read()
            .expect(INTERVAL_LOCK_POISONED)
            .authz_errors_total
            .fetch_add(1, Ordering::Relaxed);
        self.increment_error(err.metric_key());
    }

    /// Increments a classified error counter using a typed error that implements [`ErrorMetricKey`]
    pub(crate) fn record_error(&self, err: &impl ErrorMetricKey) {
        if !self.mode.collects() {
            return;
        }
        self.increment_error(err.metric_key());
    }

    /// Increments a classified error counter by raw key string.
    pub(crate) fn increment_error(&self, key: &str) {
        if !self.mode.collects() {
            return;
        }

        let interval = self.interval.read().expect(INTERVAL_LOCK_POISONED);
        let mut counters = interval
            .error_counters
            .write()
            .expect(ERROR_COUNTERS_LOCK_POISONED);
        *counters.entry(key.to_string()).or_insert(0) += 1;
    }

    pub(crate) fn record_cache_hit(&self) {
        if !self.mode.collects() {
            return;
        }

        self.interval
            .read()
            .expect(INTERVAL_LOCK_POISONED)
            .token_cache_hits
            .fetch_add(1, Ordering::Relaxed);
    }

    pub(crate) fn record_cache_miss(&self) {
        if !self.mode.collects() {
            return;
        }

        self.interval
            .read()
            .expect(INTERVAL_LOCK_POISONED)
            .token_cache_misses
            .fetch_add(1, Ordering::Relaxed);
    }

    pub(crate) fn record_cache_eviction(&self, count: usize) {
        if !self.mode.collects() {
            return;
        }

        self.interval
            .read()
            .expect(INTERVAL_LOCK_POISONED)
            .token_cache_evictions
            .fetch_add(saturating_usize_to_i64(count), Ordering::Relaxed);
    }

    pub(crate) fn record_jwt_validation(&self, success: bool) {
        if !self.mode.collects() {
            return;
        }

        let interval = self.interval.read().expect(INTERVAL_LOCK_POISONED);
        interval
            .jwt_validations_total
            .fetch_add(1, Ordering::Relaxed);
        if success {
            interval
                .jwt_validations_success
                .fetch_add(1, Ordering::Relaxed);
        } else {
            interval
                .jwt_validations_failed
                .fetch_add(1, Ordering::Relaxed);
        }
    }

    pub(crate) fn record_custom_token(&self, success: bool, elapsed_us: i64) {
        if !self.mode.collects() {
            return;
        }

        let interval = self.interval.read().expect(INTERVAL_LOCK_POISONED);
        interval.custom_token_total.fetch_add(1, Ordering::Relaxed);
        if success {
            interval
                .custom_token_success
                .fetch_add(1, Ordering::Relaxed);
        } else {
            interval.custom_token_failed.fetch_add(1, Ordering::Relaxed);
        }
        interval
            .last_custom_token_time_us
            .store(elapsed_us, Ordering::Relaxed);
        interval
            .custom_token_timing_recorder
            .lock()
            .expect(TIMING_LOCK_POISONED)
            .record(elapsed_us);
    }

    pub(crate) fn record_data_push(&self) {
        if !self.mode.collects() {
            return;
        }

        self.interval
            .read()
            .expect(INTERVAL_LOCK_POISONED)
            .data_push_ops
            .fetch_add(1, Ordering::Relaxed);
    }

    pub(crate) fn record_data_get(&self) {
        if !self.mode.collects() {
            return;
        }

        self.interval
            .read()
            .expect(INTERVAL_LOCK_POISONED)
            .data_get_ops
            .fetch_add(1, Ordering::Relaxed);
    }

    pub(crate) fn record_data_remove(&self) {
        if !self.mode.collects() {
            return;
        }

        self.interval
            .read()
            .expect(INTERVAL_LOCK_POISONED)
            .data_remove_ops
            .fetch_add(1, Ordering::Relaxed);
    }

    /// Counts the TRACE record status of one decision.
    pub(crate) fn record_trace_status(&self, status: TraceRecordStatus) {
        if !self.mode.collects() {
            return;
        }

        let interval = self.interval.read().expect(INTERVAL_LOCK_POISONED);
        if let Some((_, counter)) = TraceRecordStatus::ALL
            .iter()
            .zip(&interval.trace_record_statuses)
            .find(|(known, _)| **known == status)
        {
            counter.fetch_add(1, Ordering::Relaxed);
        }
    }

    /// Counts `count` occurrences of what the TRACE emitter did.
    pub(crate) fn record_trace_emitter(&self, event: EmitterEvent, count: usize) {
        if !self.mode.collects() {
            return;
        }

        let interval = self.interval.read().expect(INTERVAL_LOCK_POISONED);
        if let Some((_, counter)) = EmitterEvent::ALL
            .iter()
            .zip(&interval.trace_emitter_events)
            .find(|(known, _)| **known == event)
        {
            counter.fetch_add(saturating_usize_to_i64(count), Ordering::Relaxed);
        }
    }

    pub(crate) fn set_policy_count(&self, count: usize) {
        if !self.mode.collects() {
            return;
        }

        self.policy_count
            .store(saturating_usize_to_i64(count), Ordering::Relaxed);
    }

    /// Captures a snapshot of all metrics and resets counters for the next interval.
    ///
    /// The entire [`IntervalState`] is swapped for a fresh instance under a write lock,
    /// guaranteeing every counter is reset by construction.
    ///
    /// # Consistency
    ///
    /// A concurrent [`MetricsCollector::record_evaluation`] that lands between acquiring
    /// the write lock and completing the swap will block until the swap finishes, then
    /// record into the new interval. Derived invariants (e.g. `requests_total ==
    /// decision_allow + decision_deny`) may still be off by one across a snapshot boundary.
    pub(crate) fn snapshot_and_reset(&self) -> MetricsSnapshot {
        let now = Utc::now();

        let old = {
            let mut guard = self.interval.write().expect(INTERVAL_LOCK_POISONED);
            std::mem::replace(&mut *guard, Box::new(IntervalState::new(now)))
        };

        let interval = now
            .signed_duration_since(old.start)
            .to_std()
            .unwrap_or(Duration::ZERO);

        let policy_stats = {
            let map = old
                .policy_stats
                .read()
                .expect(POLICY_STATS_READ_LOCK_POISONED);
            map.iter()
                .flat_map(|(id, stats)| {
                    let snap = stats.snapshot();
                    [
                        (id.clone(), snap.evaluations),
                        (format!("{id}.allow"), snap.allow_count),
                        (format!("{id}.deny"), snap.deny_count),
                    ]
                })
                .collect()
        };

        let error_counters = old
            .error_counters
            .read()
            .expect(ERROR_COUNTERS_LOCK_POISONED)
            .clone();

        let mut ops = old.to_operational_stats(now, self.init_time, &self.policy_count);
        self.refresh.inject_if_nonzero(&mut ops);
        // Only non-zero, so a Cedarling without TRACE reports no `trace.*` keys.
        for (status, counter) in TraceRecordStatus::ALL
            .iter()
            .zip(&old.trace_record_statuses)
        {
            insert_if_nonzero(&mut ops, status.metric_key(), counter);
        }
        for (event, counter) in EmitterEvent::ALL.iter().zip(&old.trace_emitter_events) {
            insert_if_nonzero(&mut ops, event.metric_key(), counter);
        }

        MetricsSnapshot {
            policy_stats,
            error_counters,
            operational_stats: ops,
            interval,
        }
    }
}

/// Reads `atomic` with `Relaxed` ordering and inserts the value into `map`
/// under `key` only when it's non-zero. Used to keep "no observation yet"
/// indistinguishable from missing in the emitted metric map. Taking the
/// `AtomicI64` directly drops the per-call `.load(Ordering::Relaxed)`
/// boilerplate and pins the ordering choice to one place.
fn insert_if_nonzero(map: &mut HashMap<String, i64>, key: &str, atomic: &AtomicI64) {
    let value = atomic.load(Ordering::Relaxed);
    if value != 0 {
        map.insert(key.to_string(), value);
    }
}

fn saturating_usize_to_i64(value: usize) -> i64 {
    i64::try_from(value).unwrap_or(i64::MAX)
}

#[cfg(test)]
mod tests {
    use super::*;

    struct TestError(&'static str);
    impl ErrorMetricKey for TestError {
        fn metric_key(&self) -> &'static str {
            self.0
        }
    }

    #[test]
    fn record_evaluation_increments_authz_counters() {
        let collector = MetricsCollector::new(MetricsMode::Local);

        collector.record_evaluation(100, Decision::Allow, false, std::iter::empty());
        collector.record_evaluation(200, Decision::Deny, true, std::iter::empty());
        collector.record_evaluation(300, Decision::Allow, false, std::iter::empty());

        let snap = collector.snapshot_and_reset();

        assert_eq!(
            snap.operational_stats.get("authz.requests_total"),
            Some(&3),
            "total requests must be 3"
        );
        assert_eq!(
            snap.operational_stats.get("authz.requests_unsigned"),
            Some(&1),
            "unsigned requests must be 1"
        );
        assert_eq!(
            snap.operational_stats.get("authz.requests_multi_issuer"),
            Some(&2),
            "multi-issuer requests must be 2"
        );
        assert_eq!(
            snap.operational_stats.get("authz.decision_allow"),
            Some(&2),
            "allow decisions must be 2"
        );
        assert_eq!(
            snap.operational_stats.get("authz.decision_deny"),
            Some(&1),
            "deny decisions must be 1"
        );
    }

    #[test]
    fn record_custom_token_tracks_totals_and_latency() {
        let collector = MetricsCollector::new(MetricsMode::Local);

        collector.record_custom_token(true, 120);
        collector.record_custom_token(true, 240);
        collector.record_custom_token(false, 60);

        let snap = collector.snapshot_and_reset();
        let ops = &snap.operational_stats;

        assert_eq!(ops.get("multi_issuer.custom_token_total"), Some(&3));
        assert_eq!(ops.get("multi_issuer.custom_token_success"), Some(&2));
        assert_eq!(ops.get("multi_issuer.custom_token_failed"), Some(&1));
        assert_eq!(ops.get("multi_issuer.custom_token_last_time_us"), Some(&60));
        // Latency histogram populated (max is the slowest recorded sample).
        assert_eq!(ops.get("multi_issuer.custom_token_time_max_us"), Some(&240));
    }

    #[test]
    fn record_evaluation_updates_policy_stats() {
        let collector = MetricsCollector::new(MetricsMode::Local);

        collector.record_evaluation(
            50,
            Decision::Allow,
            false,
            vec![("policy_a", Decision::Allow), ("policy_b", Decision::Deny)].into_iter(),
        );
        collector.record_evaluation(
            60,
            Decision::Deny,
            false,
            vec![("policy_a", Decision::Allow), ("policy_b", Decision::Deny)].into_iter(),
        );

        let snap = collector.snapshot_and_reset();

        assert_eq!(
            snap.policy_stats.get("policy_a"),
            Some(&2),
            "policy_a evaluations must be 2"
        );
        assert_eq!(
            snap.policy_stats.get("policy_a.allow"),
            Some(&2),
            "policy_a allow count must be 2"
        );
        assert_eq!(
            snap.policy_stats.get("policy_b"),
            Some(&2),
            "policy_b evaluations must be 2"
        );
        assert_eq!(
            snap.policy_stats.get("policy_b.deny"),
            Some(&2),
            "policy_b deny count must be 2"
        );
    }

    #[test]
    fn record_authz_error_counts_total_and_class() {
        let collector = MetricsCollector::new(MetricsMode::Local);

        collector.record_authz_error(&TestError("authz.test_error"));

        let snap = collector.snapshot_and_reset();
        assert_eq!(
            snap.operational_stats.get("authz.errors_total"),
            Some(&1),
            "an authorization error must increment authz.errors_total"
        );
        assert_eq!(
            snap.error_counters.get("authz.test_error"),
            Some(&1),
            "an authorization error must increment its classified counter"
        );
    }

    #[test]
    fn record_error_aggregates_by_metric_key() {
        use crate::authz::MultiIssuerValidationError;

        let collector = MetricsCollector::new(MetricsMode::Local);

        collector.record_error(&TestError("jwt.decode_failed"));
        collector.record_error(&TestError("jwt.decode_failed"));
        collector.record_error(&TestError("data.invalid_key"));
        collector.record_error(&MultiIssuerValidationError::EmptyTokenArray);
        collector.record_error(&MultiIssuerValidationError::InvalidContextJson);
        collector.increment_error("data.invalid_key");

        let snap = collector.snapshot_and_reset();

        assert_eq!(
            snap.error_counters.get("jwt.decode_failed"),
            Some(&2),
            "jwt.decode_failed count must be 2"
        );
        assert_eq!(
            snap.error_counters.get("data.invalid_key"),
            Some(&2),
            "data.invalid_key count must be 2"
        );
        assert_eq!(
            snap.error_counters.get("multi_issuer.empty_token_array"),
            Some(&1),
            "multi_issuer.empty_token_array count must be 1"
        );
        assert_eq!(
            snap.error_counters.get("multi_issuer.invalid_context"),
            Some(&1),
            "multi_issuer.invalid_context count must be 1"
        );
    }

    #[test]
    fn snapshot_and_reset_zeros_counters_preserves_gauges() {
        let collector = MetricsCollector::new(MetricsMode::Local);
        collector.set_policy_count(10);
        collector.record_evaluation(500, Decision::Allow, false, std::iter::empty());
        collector.record_cache_hit();
        collector.record_jwt_validation(true);

        let snap1 = collector.snapshot_and_reset();

        assert_eq!(
            snap1.operational_stats.get("authz.requests_total"),
            Some(&1),
            "first snapshot has 1 request"
        );
        assert_eq!(
            snap1.operational_stats.get("token_cache.hits"),
            Some(&1),
            "token_cache hit must be 1"
        );
        assert_eq!(
            snap1.operational_stats.get("instance.policy_count"),
            Some(&10),
            "policy_count gauge must be 10"
        );

        let snap2 = collector.snapshot_and_reset();
        assert_eq!(
            snap2.operational_stats.get("authz.requests_total"),
            Some(&0),
            "counters zeroed after reset"
        );
        assert_eq!(
            snap2.operational_stats.get("token_cache.hits"),
            Some(&0),
            "token_cache hits zeroed"
        );
        assert_eq!(
            snap2.operational_stats.get("instance.policy_count"),
            Some(&10),
            "policy_count gauge preserved"
        );
    }

    #[test]
    fn set_policy_count_updates_gauge_for_next_snapshot() {
        // Refresh-worker contract: after a successful policy-store swap with a
        // different policy count, the `instance.policy_count` gauge must
        // reflect the new value on subsequent snapshots. Without this the
        // gauge would stay pinned at the bootstrap value indefinitely while
        // authorization decisions used the new set.
        let collector = MetricsCollector::new(MetricsMode::Local);
        collector.set_policy_count(5);
        let snap_initial = collector.snapshot_and_reset();
        assert_eq!(
            snap_initial.operational_stats.get("instance.policy_count"),
            Some(&5),
            "initial gauge must report the count published at bootstrap",
        );

        collector.set_policy_count(50);
        let snap_after_swap = collector.snapshot_and_reset();
        assert_eq!(
            snap_after_swap
                .operational_stats
                .get("instance.policy_count"),
            Some(&50),
            "snapshot after set_policy_count(50) must report 50, not the stale bootstrap value",
        );

        // Another swap to a smaller set — gauge must move both directions,
        // not just monotonically grow.
        collector.set_policy_count(3);
        let snap_after_shrink = collector.snapshot_and_reset();
        assert_eq!(
            snap_after_shrink
                .operational_stats
                .get("instance.policy_count"),
            Some(&3),
            "gauge must reflect a shrunk policy set as well, got {:?}",
            snap_after_shrink
                .operational_stats
                .get("instance.policy_count"),
        );
    }

    #[test]
    fn timing_recorder_empty_returns_zeros() {
        let mut recorder = TimingRecorder::new();
        let (p50, p95, p99, max) = recorder.drain_and_compute();
        assert_eq!(p50, 0, "p50 must be 0 for empty");
        assert_eq!(p95, 0, "p95 must be 0 for empty");
        assert_eq!(p99, 0, "p99 must be 0 for empty");
        assert_eq!(max, 0, "max must be 0 for empty");
    }

    #[test]
    fn timing_recorder_single_element() {
        let mut recorder = TimingRecorder::new();
        recorder.record(42);
        let (p50, p95, p99, max) = recorder.drain_and_compute();
        assert_eq!(p50, 42, "p50 must be 42");
        assert_eq!(p95, 42, "p95 must be 42");
        assert_eq!(p99, 42, "p99 must be 42");
        assert_eq!(max, 42, "max must be 42");
    }

    #[test]
    fn timing_recorder_multiple_elements() {
        let mut recorder = TimingRecorder::new();
        let times = vec![10, 20, 30, 33, 40, 70, 49, 55, 55, 90, 110];
        for time in times {
            recorder.record(time);
        }
        let (p50, p95, p99, max) = recorder.drain_and_compute();
        assert_eq!(p50, 49, "p50 must be median");
        assert_eq!(p95, 110, "p95 must be 110");
        assert_eq!(p99, 110, "p99 must be 110");
        assert_eq!(max, 110, "max must be 110");
    }

    #[test]
    fn saturating_usize_to_i64_normal_value() {
        assert_eq!(
            saturating_usize_to_i64(0),
            0,
            "values must pass through unchanged"
        );
        assert_eq!(
            saturating_usize_to_i64(100),
            100,
            "values must pass through unchanged"
        );
        assert_eq!(
            saturating_usize_to_i64(usize::MAX),
            i64::MAX,
            "usize::MAX must saturate to i64::MAX",
        );
    }

    #[test]
    fn policy_stats_snapshot_fields() {
        let stats = PolicyStats::default();
        stats.record(Decision::Allow);
        stats.record(Decision::Allow);
        stats.record(Decision::Deny);

        let snap = stats.snapshot();
        assert_eq!(snap.evaluations, 3, "evaluations must be 3");
        assert_eq!(snap.allow_count, 2, "allow_count must be 2");
        assert_eq!(snap.deny_count, 1, "deny_count must be 1");
    }

    #[test]
    fn record_evaluation_clears_eval_times_after_snapshot() {
        let collector = MetricsCollector::new(MetricsMode::Local);
        collector.record_evaluation(100, Decision::Allow, false, std::iter::empty());
        collector.record_evaluation(200, Decision::Allow, false, std::iter::empty());

        let snap1 = collector.snapshot_and_reset();
        assert_eq!(
            snap1.operational_stats.get("authz.eval_time_p50_us"),
            Some(&100),
            "p50 must be computed from collected times"
        );

        let snap2 = collector.snapshot_and_reset();
        assert_eq!(
            snap2.operational_stats.get("authz.eval_time_p50_us"),
            Some(&0),
            "eval times must be cleared after snapshot"
        );
    }

    #[test]
    fn record_cache_operations() {
        let collector = MetricsCollector::new(MetricsMode::Local);
        collector.record_cache_hit();
        collector.record_cache_hit();
        collector.record_cache_miss();
        collector.record_cache_eviction(5);

        let snap = collector.snapshot_and_reset();
        assert_eq!(
            snap.operational_stats.get("token_cache.hits"),
            Some(&2),
            "cache hits must be 2"
        );
        assert_eq!(
            snap.operational_stats.get("token_cache.misses"),
            Some(&1),
            "cache misses must be 1"
        );
        assert_eq!(
            snap.operational_stats.get("token_cache.evictions"),
            Some(&5),
            "cache evictions must be 5"
        );
    }

    #[test]
    fn record_jwt_validations() {
        let collector = MetricsCollector::new(MetricsMode::Local);
        collector.record_jwt_validation(true);
        collector.record_jwt_validation(true);
        collector.record_jwt_validation(false);

        let snap = collector.snapshot_and_reset();
        assert_eq!(
            snap.operational_stats.get("jwt.validations_total"),
            Some(&3),
            "total validations must be 3"
        );
        assert_eq!(
            snap.operational_stats.get("jwt.validations_success"),
            Some(&2),
            "successful validations must be 2"
        );
        assert_eq!(
            snap.operational_stats.get("jwt.validations_failed"),
            Some(&1),
            "failed validations must be 1"
        );
    }

    #[test]
    fn record_data_operations() {
        let collector = MetricsCollector::new(MetricsMode::Local);
        collector.record_data_push();
        collector.record_data_get();
        collector.record_data_get();
        collector.record_data_remove();

        let snap = collector.snapshot_and_reset();
        assert_eq!(
            snap.operational_stats.get("data.push_ops"),
            Some(&1),
            "push ops must be 1"
        );
        assert_eq!(
            snap.operational_stats.get("data.get_ops"),
            Some(&2),
            "get ops must be 2"
        );
        assert_eq!(
            snap.operational_stats.get("data.remove_ops"),
            Some(&1),
            "remove ops must be 1"
        );
    }

    #[test]
    fn policy_store_refresh_keys_omitted_when_zero() {
        let collector = MetricsCollector::new(MetricsMode::Local);
        let snap = collector.snapshot_and_reset();
        for key in snap.operational_stats.keys() {
            assert!(
                !key.starts_with("policy_store_refresh."),
                "expected no policy_store_refresh.* keys before any tick, got {key}"
            );
        }
    }

    #[test]
    fn policy_store_refresh_keys_emitted_after_tick() {
        let collector = MetricsCollector::new(MetricsMode::Local);
        collector.record_policy_store_refresh(RefreshOutcome::Success);
        collector.record_policy_store_refresh(RefreshOutcome::Success);
        collector.record_policy_store_refresh(RefreshOutcome::NotModified);
        let snap = collector.snapshot_and_reset();
        assert_eq!(
            snap.operational_stats
                .get("policy_store_refresh.last_outcome"),
            Some(&(RefreshOutcome::NotModified.metric_value()))
        );
        assert_eq!(
            snap.operational_stats
                .get("policy_store_refresh.outcome_success"),
            Some(&2),
        );
        assert_eq!(
            snap.operational_stats
                .get("policy_store_refresh.outcome_not_modified"),
            Some(&1),
        );
        assert!(
            !snap
                .operational_stats
                .contains_key("policy_store_refresh.outcome_http_error"),
            "zero per-outcome counters stay omitted"
        );
    }

    #[test]
    fn policy_store_refresh_strategy_keys_track_transitions() {
        let collector = MetricsCollector::new(MetricsMode::Local);
        collector.record_policy_store_refresh_strategy(RefreshStrategy::HeadThenGet, 1, 0, 0, 0);
        let snap = collector.snapshot_and_reset();
        assert_eq!(
            snap.operational_stats
                .get("policy_store_refresh.strategy_current"),
            Some(&2),
        );
        assert_eq!(
            snap.operational_stats
                .get("policy_store_refresh.conditional_to_head_transitions"),
            Some(&1),
        );
        assert!(
            !snap
                .operational_stats
                .contains_key("policy_store_refresh.head_to_plain_transitions"),
            "zero transitions stay omitted"
        );
    }

    #[test]
    fn policy_store_refresh_consecutive_failures_resets_on_success() {
        let collector = MetricsCollector::new(MetricsMode::Local);
        collector.record_policy_store_refresh(RefreshOutcome::HttpError);
        collector.record_policy_store_refresh(RefreshOutcome::HttpError);
        collector.record_policy_store_refresh(RefreshOutcome::HttpError);
        let snap = collector.snapshot_and_reset();
        assert_eq!(
            snap.operational_stats
                .get("policy_store_refresh.consecutive_failures"),
            Some(&3),
        );

        collector.record_policy_store_refresh(RefreshOutcome::Success);
        let snap = collector.snapshot_and_reset();
        assert!(
            !snap
                .operational_stats
                .contains_key("policy_store_refresh.consecutive_failures"),
            "consecutive_failures resets to 0 after success and disappears (sparse)"
        );
    }

    #[test]
    fn policy_store_refresh_consecutive_failures_increments_only_on_errors() {
        let collector = MetricsCollector::new(MetricsMode::Local);
        collector.record_policy_store_refresh(RefreshOutcome::NotModified);
        collector.record_policy_store_refresh(RefreshOutcome::NotModified);
        let snap = collector.snapshot_and_reset();
        assert!(
            !snap
                .operational_stats
                .contains_key("policy_store_refresh.consecutive_failures"),
            "NotModified is a non-error outcome and must not bump failures"
        );
    }

    #[test]
    fn policy_store_refresh_error_outcomes_distinguishable() {
        let collector = MetricsCollector::new(MetricsMode::Local);
        collector.record_policy_store_refresh(RefreshOutcome::HttpError);
        collector.record_policy_store_refresh(RefreshOutcome::HttpError);
        collector.record_policy_store_refresh(RefreshOutcome::NetworkError);
        collector.record_policy_store_refresh(RefreshOutcome::ParseError);
        collector.record_policy_store_refresh(RefreshOutcome::ParseError);
        collector.record_policy_store_refresh(RefreshOutcome::ParseError);
        collector.record_policy_store_refresh(RefreshOutcome::RebuildError);
        let snap = collector.snapshot_and_reset();
        assert_eq!(
            snap.operational_stats
                .get("policy_store_refresh.outcome_http_error"),
            Some(&2),
        );
        assert_eq!(
            snap.operational_stats
                .get("policy_store_refresh.outcome_network_error"),
            Some(&1),
        );
        assert_eq!(
            snap.operational_stats
                .get("policy_store_refresh.outcome_parse_error"),
            Some(&3),
        );
        assert_eq!(
            snap.operational_stats
                .get("policy_store_refresh.outcome_rebuild_error"),
            Some(&1),
        );
        assert_eq!(
            snap.operational_stats
                .get("policy_store_refresh.last_outcome"),
            Some(&(RefreshOutcome::RebuildError.metric_value())),
        );
    }

    #[test]
    fn policy_store_refresh_rebuild_error_bumps_consecutive_failures() {
        let collector = MetricsCollector::new(MetricsMode::Local);
        collector.record_policy_store_refresh(RefreshOutcome::RebuildError);
        collector.record_policy_store_refresh(RefreshOutcome::RebuildError);
        let snap = collector.snapshot_and_reset();
        assert_eq!(
            snap.operational_stats
                .get("policy_store_refresh.consecutive_failures"),
            Some(&2),
            "RebuildError counts as a failure for the streak"
        );
    }

    #[test]
    fn policy_store_refresh_verification_error_counts_as_failure() {
        let collector = MetricsCollector::new(MetricsMode::Local);
        collector.record_policy_store_refresh(RefreshOutcome::VerificationError);
        let snap = collector.snapshot_and_reset();
        assert_eq!(
            snap.operational_stats
                .get("policy_store_refresh.outcome_verification_error"),
            Some(&1),
            "VerificationError must increment its own per-outcome counter",
        );
        assert_eq!(
            snap.operational_stats
                .get("policy_store_refresh.consecutive_failures"),
            Some(&1),
            "VerificationError counts as a failure for the streak",
        );
    }

    #[test]
    fn policy_store_refresh_decode_error_distinct_from_network_error() {
        let collector = MetricsCollector::new(MetricsMode::Local);
        collector.record_policy_store_refresh(RefreshOutcome::DecodeError);
        collector.record_policy_store_refresh(RefreshOutcome::DecodeError);
        collector.record_policy_store_refresh(RefreshOutcome::NetworkError);
        let snap = collector.snapshot_and_reset();
        assert_eq!(
            snap.operational_stats
                .get("policy_store_refresh.outcome_decode_error"),
            Some(&2),
            "DecodeError must increment its own per-outcome counter",
        );
        assert_eq!(
            snap.operational_stats
                .get("policy_store_refresh.outcome_network_error"),
            Some(&1),
            "DecodeError must not increment outcome_network_error — the whole point of the variant is to distinguish them",
        );
        assert_eq!(
            snap.operational_stats
                .get("policy_store_refresh.consecutive_failures"),
            Some(&3),
            "DecodeError counts toward the failure streak (response read failed → the refresh did not succeed)",
        );
    }

    #[test]
    fn policy_store_refresh_per_outcome_counters_survive_snapshot() {
        // Per-outcome counters are *cumulative* (not interval-scoped) so they
        // must not zero on snapshot.

        let collector = MetricsCollector::new(MetricsMode::Local);
        collector.record_policy_store_refresh(RefreshOutcome::Success);
        collector.record_policy_store_refresh(RefreshOutcome::Success);
        let _ = collector.snapshot_and_reset();
        let snap = collector.snapshot_and_reset();
        assert_eq!(
            snap.operational_stats
                .get("policy_store_refresh.outcome_success"),
            Some(&2),
            "per-outcome counters persist across snapshots"
        );
    }

    #[test]
    fn policy_store_refresh_strategy_current_overwrites_on_each_call() {
        let collector = MetricsCollector::new(MetricsMode::Local);
        collector.record_policy_store_refresh_strategy(RefreshStrategy::Conditional, 0, 0, 0, 0);
        collector.record_policy_store_refresh_strategy(RefreshStrategy::HeadThenGet, 5, 1, 0, 2);
        let snap = collector.snapshot_and_reset();
        assert_eq!(
            snap.operational_stats
                .get("policy_store_refresh.strategy_current"),
            Some(&2),
            "strategy_current is a gauge — only the latest value is reported"
        );
        assert_eq!(
            snap.operational_stats
                .get("policy_store_refresh.upgrade_to_conditional_transitions"),
            Some(&2),
        );
    }

    #[test]
    fn policy_store_refresh_strategy_current_one_omitted_when_at_default_conditional() {
        // The "no observation yet" case (strategy_current == 0) is omitted,
        // but a worker that has actively reported "current = Conditional (1)"
        // MUST be visible — distinguishing "not running" from "running and
        // healthy" is the whole point of the sparse encoding.
        let collector = MetricsCollector::new(MetricsMode::Local);
        collector.record_policy_store_refresh_strategy(RefreshStrategy::Conditional, 0, 0, 0, 0);
        let snap = collector.snapshot_and_reset();
        assert_eq!(
            snap.operational_stats
                .get("policy_store_refresh.strategy_current"),
            Some(&1),
        );
    }

    #[test]
    fn disabled_collector_noops() {
        let collector = MetricsCollector::new(MetricsMode::Disabled);

        collector.record_evaluation(100, Decision::Allow, false, std::iter::empty());
        collector.record_authz_error(&TestError("authz.test_error"));
        collector.record_cache_hit();
        collector.record_cache_miss();
        collector.record_cache_eviction(5);
        collector.record_jwt_validation(true);
        collector.record_data_push();
        collector.record_data_get();
        collector.record_data_remove();
        collector.set_policy_count(10);

        let snap = collector.snapshot_and_reset();
        assert!(
            snap.operational_stats.values().all(|&v| v == 0),
            "all counters must be 0 when disabled"
        );
        assert!(
            snap.policy_stats.is_empty(),
            "policy_stats must be empty when disabled"
        );
        assert!(
            snap.error_counters.is_empty(),
            "error_counters must be empty when disabled"
        );
    }

    #[test]
    fn resolve_metrics_mode_lock_telemetry_wins() {
        assert_eq!(
            resolve_metrics_mode(true, true),
            MetricsMode::LockTelemetry,
            "lock telemetry must take precedence even when local collection is on"
        );
        assert_eq!(
            resolve_metrics_mode(true, false),
            MetricsMode::LockTelemetry,
            "lock telemetry must take precedence with local collection off"
        );
    }

    #[test]
    fn resolve_metrics_mode_local_requires_flag() {
        assert_eq!(
            resolve_metrics_mode(false, true),
            MetricsMode::Local,
            "local collection on and no lock telemetry must enable local snapshots"
        );
        assert_eq!(
            resolve_metrics_mode(false, false),
            MetricsMode::Disabled,
            "local collection off must disable snapshots"
        );
    }

    #[test]
    fn snapshot_interval_serializes_as_fractional_secs() {
        let snap = MetricsSnapshot {
            policy_stats: HashMap::new(),
            error_counters: HashMap::new(),
            operational_stats: HashMap::new(),
            interval: Duration::new(61, 500_000_000),
        };
        let json = serde_json::to_value(&snap).expect("snapshot must serialize");
        assert_eq!(
            json.get("interval_secs"),
            Some(&serde_json::json!(61.5)),
            "Duration must serialize as fractional seconds under the interval_secs key, keeping the sub-second part, got {json}"
        );
        assert!(
            json.get("interval").is_none(),
            "renamed field must not leak an interval key, got {json}"
        );
        assert_eq!(
            snap.interval_secs_i64(),
            61,
            "proto conversion must truncate sub-second part"
        );
    }
}
