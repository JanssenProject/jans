// This software is available under the Apache-2.0 license.
// See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
//
// Copyright (c) 2024, Gluu, Inc.

//! When the refresh task of a status list fetches it next: from the list's
//! `ttl` and `exp`, the configured maximum, and the fetches that failed.

use std::time::Duration;

use super::StatusListExpiry;
use crate::common::retry::{Backoff, RefreshSchedule};

/// Floor for an issuer-requested `ttl` and for a retry while a list nears its
/// expiry, so a small `ttl` or an outage cannot turn the refresh task into a busy
/// loop ([draft-ietf-oauth-status-list-21 §11.5] asks clients to bound these
/// values). It is the same floor as for `CEDARLING_JWT_STATUS_LIST_REFRESH_INTERVAL_MAX`.
///
/// [draft-ietf-oauth-status-list-21 §11.5]: https://www.ietf.org/archive/id/draft-ietf-oauth-status-list-21.html#section-11.5
pub(super) const MIN_REFRESH_INTERVAL: Duration =
    Duration::from_secs(crate::jwt_config::MIN_STATUS_LIST_REFRESH_SECS);

/// Resolve effective refresh interval as `min(jwt_ttl, refresh_interval_max)`,
/// or `refresh_interval_max` when the JWT omits `ttl`. Never below
/// [`MIN_REFRESH_INTERVAL`] unless the configured max itself is lower.
pub(super) fn effective_refresh_interval(jwt_ttl_secs: Option<u64>, max: Duration) -> Duration {
    match jwt_ttl_secs {
        Some(t) => Duration::from_secs(t).max(MIN_REFRESH_INTERVAL).min(max),
        None => max,
    }
}

/// Waits the refresh interval, but no longer than until the cached list's `exp`,
/// so a list is refreshed by its `exp` even without a `ttl`
/// ([draft-ietf-oauth-status-list-21 §13.7]). The clock-skew leeway after `exp`
/// then covers the fetch and its retries, so a healthy issuer never leaves a
/// window in which tokens are rejected.
///
/// [draft-ietf-oauth-status-list-21 §13.7]: https://www.ietf.org/archive/id/draft-ietf-oauth-status-list-21.html#section-13.7
fn next_refresh_in(
    refresh_interval: Duration,
    expiry: Option<StatusListExpiry>,
    now: u64,
) -> Duration {
    match expiry {
        Some(expiry) => refresh_interval.min(expiry.until_exp(now).max(MIN_REFRESH_INTERVAL)),
        None => refresh_interval,
    }
}

/// How a status list's refresh task backs off after a failed fetch: from
/// [`MIN_REFRESH_INTERVAL`], so a list that could not be loaded is soon retried.
pub(super) const RETRY_BACKOFF: Backoff = Backoff::exponential(MIN_REFRESH_INTERVAL);

/// How long the refresh task waits before fetching the list next: the regular wait
/// (see [`next_refresh_in`]), shortened by the backoff after a failure.
pub(super) fn next_refresh_wait(
    schedule: &RefreshSchedule,
    expiry: Option<StatusListExpiry>,
    now: u64,
) -> Duration {
    schedule.next_wait_within(next_refresh_in(schedule.interval(), expiry, now))
}

#[cfg(test)]
mod test {
    use super::*;

    /// A list is refreshed no later than its `exp` ([draft-ietf-oauth-status-list-21 §13.7]):
    /// the refresh waits the interval, cut short at `exp`, and never less than
    /// [`MIN_REFRESH_INTERVAL`].
    ///
    /// [draft-ietf-oauth-status-list-21 §13.7]: https://www.ietf.org/archive/id/draft-ietf-oauth-status-list-21.html#section-13.7
    #[test]
    fn next_refresh_is_cut_short_by_expiry() {
        let interval = Duration::from_secs(300);
        let now = 1_000;
        let expiry = |exp| {
            Some(StatusListExpiry {
                exp,
                leeway_secs: 60,
            })
        };

        assert_eq!(
            next_refresh_in(interval, None, now),
            interval,
            "a list without `exp` is refreshed by the interval alone"
        );
        assert_eq!(
            next_refresh_in(interval, expiry(1_010), now),
            Duration::from_secs(10),
            "the list is refreshed at its `exp`, while the leeway still covers the fetch"
        );
        assert_eq!(
            next_refresh_in(interval, expiry(1_002), now),
            MIN_REFRESH_INTERVAL,
            "a refresh, or a retry near `exp`, waits at least the floor"
        );
        assert_eq!(
            next_refresh_in(interval, expiry(5_000), now),
            interval,
            "a list that expires after the interval is refreshed by the interval"
        );
        assert_eq!(
            next_refresh_in(interval, expiry(900), now),
            MIN_REFRESH_INTERVAL,
            "an already expired list is refreshed after the floor, not in a busy loop"
        );
    }

    #[test]
    fn zero_ttl_is_floored() {
        let max = Duration::from_secs(300);
        assert_eq!(
            effective_refresh_interval(Some(0), max),
            MIN_REFRESH_INTERVAL
        );
        assert_eq!(
            effective_refresh_interval(Some(1), max),
            Duration::from_secs(5),
            "an issuer's `ttl` below the 5 s floor of the bootstrap max is raised to it"
        );
        assert_eq!(
            effective_refresh_interval(Some(0), Duration::from_millis(200)),
            Duration::from_millis(200)
        );
        assert_eq!(
            effective_refresh_interval(Some(60), max),
            Duration::from_secs(60)
        );
    }

    /// Each failed fetch doubles the wait from `MIN_REFRESH_INTERVAL`, never past
    /// the regular interval, and a successful fetch restores the interval.
    #[test]
    fn refresh_schedule_backs_off_after_failures_and_resets_on_success() {
        let interval = Duration::from_secs(300);
        let mut schedule = RefreshSchedule::after_failed_load(interval, RETRY_BACKOFF);
        let waits: Vec<u64> = (0..8)
            .map(|_| {
                let wait = next_refresh_wait(&schedule, None, 0).as_secs();
                schedule.record_failure();
                wait
            })
            .collect();
        assert_eq!(
            waits,
            [5, 10, 20, 40, 80, 160, 300, 300],
            "retries back off from 5 s and are capped by the interval"
        );

        schedule.record_success(interval);
        assert_eq!(
            next_refresh_wait(&schedule, None, 0),
            interval,
            "a successful fetch restores the regular interval"
        );
        assert_eq!(
            next_refresh_wait(
                &RefreshSchedule::after_load(Duration::from_millis(200), RETRY_BACKOFF),
                None,
                0
            ),
            Duration::from_millis(200),
            "a list that loaded waits the regular interval, even below 5 s"
        );
    }
}
