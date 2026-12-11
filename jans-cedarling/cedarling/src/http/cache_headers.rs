// This software is available under the Apache-2.0 license.
// See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
//
// Copyright (c) 2024, Gluu, Inc.

//! Parses HTTP cache validation headers used by the policy-store refresh worker.
//!
//! Recognized headers (RFC 7234 / RFC 9111):
//! - `Cache-Control` — `max-age=N`; `no-cache`/`no-store` suppress the hint
//! - `Expires` — RFC 7231 IMF-fixdate
//! - `Age` — seconds the response has already aged in upstream caches
//!   (RFC 9111 §4.2.3); subtracted from the `max-age` / `Expires − Date`
//!   lifetime so remaining freshness is correct. An unreadable/absent `Age`
//!   counts as zero.
//! - `ETag` — opaque validator quoted-string
//! - `Last-Modified` — RFC 7231 IMF-fixdate (stored verbatim for echoing back)
//!
//! `no-cache`/`no-store` suppress the timing hint: a response carrying either
//! directive yields no `fresh_for`, even when it also carries `max-age` or
//! `Expires`. Cedarling never serves from a persistent cache and always
//! re-fetches on its own schedule, so the configured or current interval
//! applies instead of forcing minimum-interval polling. A stale response
//! without those directives (for example `max-age=0`) still yields a zero
//! hint so the caller can react to it.
//!
//! All malformed values are treated as absent. The worker never panics on a
//! surprising header value — it falls back to its configured interval.

use chrono::{DateTime, Utc};
use reqwest::header::HeaderMap;
use std::time::Duration;

/// Cache state extracted from a single HTTP response.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub(crate) struct CacheHeadersState {
    /// Strong or weak `ETag`, including the quote marks and any `W/` prefix.
    pub etag: Option<String>,
    /// `Last-Modified` value as the server sent it. Stored verbatim for echoing
    /// in a subsequent `If-Modified-Since` request.
    pub last_modified: Option<String>,
    /// How long the response is still fresh, as a *refresh-scheduling hint*.
    /// Derived from `Cache-Control: max-age` (preferred) or `Expires − Date`,
    /// with the `Age` header subtracted (RFC 9111 §4.2.3). `None` means the
    /// server sent neither `max-age` nor a parseable `Expires`, or it sent
    /// `no-cache`/`no-store`, which suppress the hint.
    pub fresh_for: Option<Duration>,
}

impl CacheHeadersState {
    /// Parse a [`HeaderMap`] into [`CacheHeadersState`].
    ///
    /// `now` is injected so callers can test deterministically. In production
    /// pass [`Utc::now()`].
    pub(crate) fn from_headers(headers: &HeaderMap, now: DateTime<Utc>) -> Self {
        let etag = header_str(headers, reqwest::header::ETAG).map(str::to_owned);
        let last_modified = header_str(headers, reqwest::header::LAST_MODIFIED).map(str::to_owned);

        // RFC 9110 §5.3: a recipient MUST handle multiple field-values for the
        // same header (sent either as one comma-separated line or as separate
        // header lines). Merge across all `Cache-Control` field-values so a
        // directive on the second line still gets honored — `headers.get(...)`
        // alone would silently drop them.
        let mut cc = CacheControl::default();
        for value in headers.get_all(reqwest::header::CACHE_CONTROL) {
            let Ok(s) = value.to_str() else { continue };
            cc.merge(parse_cache_control(s));
        }

        // RFC 9111 §4.2.3: a response may have already aged in upstream caches.
        // Subtract the `Age` header from the freshness lifetime so we schedule
        // against time *remaining*, not the original lifetime. An unreadable or
        // absent `Age` counts as zero (subtract nothing).
        let age_secs = header_str(headers, reqwest::header::AGE)
            .and_then(|s| s.parse::<u64>().ok())
            .unwrap_or(0);

        // `no-cache`/`no-store` suppress the timing hint even when the same
        // response carries `max-age` or `Expires`: they control freshness
        // reuse, and without a hint the caller keeps its configured or current
        // interval instead of being forced into minimum-interval polling.
        let fresh_for = if cc.no_cache || cc.no_store {
            None
        } else if let Some(max_age) = cc.max_age {
            // Cache-Control: max-age wins over Expires when both are present.
            Some(Duration::from_secs(max_age.saturating_sub(age_secs)))
        } else if let Some(expires_at) =
            header_str(headers, reqwest::header::EXPIRES).and_then(parse_http_date)
        {
            // RFC 9111 §5.3: freshness lifetime from `Expires` is computed
            // against the response's `Date` header — not the client's wall
            // clock — so clock skew between client and origin doesn't
            // (mis)classify a fresh response as stale or vice versa. Fall back
            // to `now` only when the server omitted `Date` (allowed by RFC
            // 7231 §7.1.1.2 for origins with no reliable clock).
            let reference_time = header_str(headers, reqwest::header::DATE)
                .and_then(parse_http_date)
                .unwrap_or(now);
            let delta = expires_at.signed_duration_since(reference_time);
            // Negative or zero ⇒ already stale. Subtract `Age` from the
            // remaining lifetime; `saturating_sub` floors at zero so the worker
            // revalidates immediately on its next tick.
            let lifetime = u64::try_from(delta.num_seconds()).unwrap_or(0);
            Some(Duration::from_secs(lifetime.saturating_sub(age_secs)))
        } else {
            None
        };

        Self {
            etag,
            last_modified,
            fresh_for,
        }
    }

    /// True if any conditional-request validator (`ETag` or `Last-Modified`) is
    /// present. Used by the HEAD-then-GET refresh strategy to decide whether
    /// HEAD added enough information to skip the body fetch.
    pub(crate) fn has_validator(&self) -> bool {
        self.etag.is_some() || self.last_modified.is_some()
    }

    /// Apply cache headers from a fresh response (typically a `304`) to
    /// `self`. Field semantics differ on purpose:
    ///
    /// - **Validators** (`etag`, `last_modified`) identify the *resource
    ///   version*. Per RFC 9110 §15.4.5 a `304` only carries them when
    ///   refreshed; an omitted field must not erase our cached value, or the
    ///   next conditional GET would have nothing to send.
    ///
    /// - **`fresh_for`** is a *per-response* property — "this specific
    ///   response is fresh for N seconds". A new response that omits
    ///   `Cache-Control` / `Expires` is making no freshness claim, and
    ///   carrying forward an old value would pin the worker cadence to a
    ///   long-ago `max-age` indefinitely. We always overwrite, including
    ///   with `None`.
    pub(crate) fn merge_from(&mut self, other: Self) {
        if other.etag.is_some() {
            self.etag = other.etag;
        }
        if other.last_modified.is_some() {
            self.last_modified = other.last_modified;
        }
        // Per-response, not per-resource — overwrite unconditionally (a `None`
        // means "no freshness claim this time", which the worker should honor
        // rather than pretending an earlier max-age still applies).
        self.fresh_for = other.fresh_for;
    }
}

/// Fetch a header's value as a trimmed, non-empty `&str`, or `None` if the
/// header is absent, non-ASCII, or blank. Single-value headers only — use
/// `headers.get_all(..)` for `Cache-Control`, which may repeat.
fn header_str(headers: &HeaderMap, name: reqwest::header::HeaderName) -> Option<&str> {
    headers
        .get(name)
        .and_then(|v| v.to_str().ok())
        .map(str::trim)
        .filter(|s| !s.is_empty())
}

/// The directives we act on from a single `Cache-Control` field-value.
#[derive(Debug, Default, Clone, Copy)]
struct CacheControl {
    /// `max-age=<seconds>`, if present and parseable.
    max_age: Option<u64>,
    /// `no-cache` was present, with or without an argument.
    no_cache: bool,
    /// `no-store` was present.
    no_store: bool,
}

impl CacheControl {
    /// Combine another field-value into this one (RFC 9110 §5.3 multi-value).
    /// The most-restrictive `max-age` (smallest) wins — RFC 9111 §5.2.1.1 lets
    /// caches pick any value, but the safer choice is the minimum. Presence
    /// flags accumulate, since a directive on any line applies to the response.
    fn merge(&mut self, other: CacheControl) {
        self.max_age = match (self.max_age, other.max_age) {
            (Some(a), Some(b)) => Some(a.min(b)),
            (a, b) => a.or(b),
        };
        self.no_cache |= other.no_cache;
        self.no_store |= other.no_store;
    }
}

/// Split a `Cache-Control` value on commas that separate directives, not on
/// commas inside quoted-string arguments (RFC 9110 §5.6.4). Backslash escapes
/// inside a quoted string are honored, so a quoted comma stays part of the same
/// directive.
fn split_cache_control_directives(value: &str) -> Vec<&str> {
    let mut directives = Vec::new();
    let mut start = 0;
    let mut in_quotes = false;
    let mut escaped = false;

    for (index, ch) in value.char_indices() {
        if escaped {
            escaped = false;
            continue;
        }
        match ch {
            '\\' if in_quotes => escaped = true,
            '"' => in_quotes = !in_quotes,
            ',' if !in_quotes => {
                directives.push(&value[start..index]);
                start = index + ch.len_utf8();
            },
            _ => {},
        }
    }

    directives.push(&value[start..]);
    directives
}

/// Parse a single `Cache-Control` header value. Tolerant: malformed directives
/// are skipped.
fn parse_cache_control(value: &str) -> CacheControl {
    let mut cc = CacheControl::default();

    for directive in split_cache_control_directives(value) {
        let directive = directive.trim();
        if directive.is_empty() {
            continue;
        }
        // Split before matching so whitespace around `=` is tolerated
        // (`max-age = 300`). Directive names are case-insensitive per RFC 9111.
        // Directives without an `=` (`no-cache`, `no-store`) carry an empty
        // value, which is enough to record their presence.
        let (name, raw_value) = directive
            .split_once('=')
            .map_or((directive, ""), |(name, value)| (name, value));
        let name = name.trim();
        if name.eq_ignore_ascii_case("no-cache") {
            cc.no_cache = true;
            continue;
        }
        if name.eq_ignore_ascii_case("no-store") {
            cc.no_store = true;
            continue;
        }
        if !name.eq_ignore_ascii_case("max-age") {
            continue;
        }
        // Strip optional quotes; ignore unparseable / negative values.
        let trimmed = raw_value.trim().trim_matches('"');
        if let Ok(secs) = trimmed.parse::<u64>() {
            // Repeated `max-age` directives on one line follow the same
            // minimum-selection rule as `merge` across header lines.
            cc.max_age = Some(cc.max_age.map_or(secs, |existing| existing.min(secs)));
        }
    }

    cc
}

/// Parse an HTTP date (RFC 7231 IMF-fixdate, RFC 850, or ANSI C `asctime`).
/// Returns `None` on any parse failure.
fn parse_http_date(value: &str) -> Option<DateTime<Utc>> {
    let trimmed = value.trim();
    // Try in order: RFC 2822 (close to IMF-fixdate), RFC 3339, then a couple of
    // explicit format strings for the alternates.
    if let Ok(dt) = DateTime::parse_from_rfc2822(trimmed) {
        return Some(dt.with_timezone(&Utc));
    }
    if let Ok(dt) = DateTime::parse_from_rfc3339(trimmed) {
        return Some(dt.with_timezone(&Utc));
    }
    // RFC 850, e.g. "Sunday, 06-Nov-94 08:49:37 GMT"
    if let Ok(naive) = chrono::NaiveDateTime::parse_from_str(trimmed, "%A, %d-%b-%y %H:%M:%S GMT") {
        return Some(DateTime::<Utc>::from_naive_utc_and_offset(naive, Utc));
    }
    // ANSI C asctime(), e.g. "Sun Nov  6 08:49:37 1994"
    if let Ok(naive) = chrono::NaiveDateTime::parse_from_str(trimmed, "%a %b %e %H:%M:%S %Y") {
        return Some(DateTime::<Utc>::from_naive_utc_and_offset(naive, Utc));
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;
    use reqwest::header::{HeaderMap, HeaderName, HeaderValue};
    use std::str::FromStr;

    fn headers(pairs: &[(&str, &str)]) -> HeaderMap {
        let mut h = HeaderMap::new();
        for (k, v) in pairs {
            h.append(
                HeaderName::from_str(k).expect("valid header name"),
                HeaderValue::from_str(v).expect("valid header value"),
            );
        }
        h
    }

    fn t0() -> DateTime<Utc> {
        DateTime::parse_from_rfc3339("2026-05-22T12:00:00Z")
            .expect("valid rfc3339 timestamp")
            .with_timezone(&Utc)
    }

    #[test]
    fn empty_headers_produce_empty_validators() {
        let v = CacheHeadersState::from_headers(&HeaderMap::new(), t0());
        assert_eq!(v, CacheHeadersState::default());
        assert!(!v.has_validator());
    }

    #[test]
    fn etag_and_last_modified_are_captured() {
        let h = headers(&[
            ("etag", "\"abc123\""),
            ("last-modified", "Sun, 06 Nov 1994 08:49:37 GMT"),
        ]);
        let v = CacheHeadersState::from_headers(&h, t0());
        assert_eq!(v.etag.as_deref(), Some("\"abc123\""));
        assert_eq!(
            v.last_modified.as_deref(),
            Some("Sun, 06 Nov 1994 08:49:37 GMT")
        );
        assert!(v.has_validator());
    }

    #[test]
    fn weak_etag_preserved_verbatim() {
        let h = headers(&[("etag", "W/\"weak-tag\"")]);
        let v = CacheHeadersState::from_headers(&h, t0());
        assert_eq!(v.etag.as_deref(), Some("W/\"weak-tag\""));
    }

    #[test]
    fn cache_control_max_age_overrides_expires() {
        let h = headers(&[
            ("cache-control", "max-age=600"),
            ("expires", "Sun, 22 May 2027 12:00:00 GMT"),
        ]);
        let v = CacheHeadersState::from_headers(&h, t0());
        assert_eq!(v.fresh_for, Some(Duration::from_secs(600)));
    }

    #[test]
    fn no_cache_alone_gives_no_timing_hint() {
        let h = headers(&[("cache-control", "no-cache")]);
        let v = CacheHeadersState::from_headers(&h, t0());
        assert_eq!(
            v.fresh_for, None,
            "no-cache alone must not invent a timing hint",
        );
    }

    #[test]
    fn no_cache_suppresses_max_age() {
        let h = headers(&[("cache-control", "max-age=600, no-cache")]);
        let v = CacheHeadersState::from_headers(&h, t0());
        assert_eq!(
            v.fresh_for, None,
            "no-cache must suppress an explicit max-age hint",
        );
    }

    #[test]
    fn no_store_suppresses_max_age() {
        let h = headers(&[("cache-control", "no-store, max-age=600")]);
        let v = CacheHeadersState::from_headers(&h, t0());
        assert_eq!(
            v.fresh_for, None,
            "no-store must suppress an explicit max-age hint",
        );
    }

    #[test]
    fn no_cache_suppresses_expires() {
        let h = headers(&[
            ("cache-control", "no-cache"),
            ("expires", "Fri, 22 May 2026 13:00:00 GMT"),
        ]);
        let v = CacheHeadersState::from_headers(&h, t0());
        assert_eq!(
            v.fresh_for, None,
            "no-cache must suppress an Expires hint as well as max-age",
        );
    }

    #[test]
    fn no_cache_with_zero_max_age_still_suppresses_hint() {
        // A zero hint means "already stale" and makes JWKS clamp to
        // `min_interval`, so no-cache must not let max-age=0 through.
        let h = headers(&[("cache-control", "no-cache, max-age=0")]);
        let v = CacheHeadersState::from_headers(&h, t0());
        assert_eq!(
            v.fresh_for, None,
            "no-cache must suppress the timing hint, including max-age=0",
        );
    }

    #[test]
    fn no_cache_with_quoted_comma_argument_still_suppresses_hint() {
        let h = headers(&[(
            "cache-control",
            "no-cache=\"field,another-field\", max-age=600",
        )]);
        let v = CacheHeadersState::from_headers(&h, t0());
        assert_eq!(
            v.fresh_for, None,
            "a real no-cache directive must still suppress the hint when its argument contains a comma",
        );
    }

    #[test]
    fn comma_inside_quoted_argument_does_not_create_directive() {
        let h = headers(&[(
            "cache-control",
            "max-age=600, private=\"foo, no-cache = bar\"",
        )]);
        let v = CacheHeadersState::from_headers(&h, t0());
        assert_eq!(
            v.fresh_for,
            Some(Duration::from_secs(600)),
            "a comma inside a quoted argument must not create a no-cache directive",
        );
    }

    #[test]
    fn escaped_quote_inside_quoted_argument_does_not_create_directive() {
        let h = headers(&[("cache-control", "private=\"foo\\\", max-age=300\"")]);
        let v = CacheHeadersState::from_headers(&h, t0());
        assert_eq!(
            v.fresh_for, None,
            "a comma after an escaped quote must stay inside the quoted argument and must not create a max-age directive",
        );
    }

    #[test]
    fn zero_max_age_without_no_cache_keeps_zero_hint() {
        let h = headers(&[("cache-control", "max-age=0")]);
        let v = CacheHeadersState::from_headers(&h, t0());
        assert_eq!(
            v.fresh_for,
            Some(Duration::ZERO),
            "a stale response without no-cache/no-store must keep its zero hint",
        );
    }

    #[test]
    fn cache_control_split_across_multiple_header_lines_is_honored() {
        // RFC 9110 §5.3 permits sending multiple field-values either as one
        // comma-separated line or as separate header lines. We must honor
        // directives from every line — `headers.get(...).single()` would
        // silently drop the second one.
        let h = headers(&[
            ("cache-control", "public"),
            ("cache-control", "max-age=600"),
        ]);
        let v = CacheHeadersState::from_headers(&h, t0());
        assert_eq!(
            v.fresh_for,
            Some(Duration::from_secs(600)),
            "max-age on a second Cache-Control line must be honored",
        );
    }

    #[test]
    fn no_cache_on_any_line_suppresses_hint() {
        let h = headers(&[
            ("cache-control", "max-age=600"),
            ("cache-control", "no-cache"),
        ]);
        let v = CacheHeadersState::from_headers(&h, t0());
        assert_eq!(
            v.fresh_for, None,
            "no-cache on any Cache-Control line must suppress the hint",
        );
    }

    #[test]
    fn cache_control_min_max_age_wins_across_lines() {
        // When multiple Cache-Control lines each carry a max-age, the
        // smaller wins — RFC 9111 §5.2.1.1 lets caches pick any but the
        // safer choice is the most-restrictive.
        let h = headers(&[
            ("cache-control", "max-age=600"),
            ("cache-control", "max-age=60"),
        ]);
        let v = CacheHeadersState::from_headers(&h, t0());
        assert_eq!(
            v.fresh_for,
            Some(Duration::from_secs(60)),
            "smallest max-age across lines must win, got {:?}",
            v.fresh_for,
        );
    }

    #[test]
    fn merge_from_preserves_prior_validators_when_new_is_empty() {
        // Real 304 case: server replies "Cache-Control: max-age=120" and
        // omits ETag / Last-Modified. We must keep the prior validators so
        // the next conditional GET still has something to send — otherwise
        // we'd fall back to an unconditional fetch.
        let mut prior = CacheHeadersState {
            etag: Some("\"v1\"".to_string()),
            last_modified: Some("Mon, 01 Jan 2024 00:00:00 GMT".to_string()),
            fresh_for: Some(Duration::from_secs(60)),
        };
        let incoming = CacheHeadersState {
            fresh_for: Some(Duration::from_secs(120)),
            ..CacheHeadersState::default()
        };
        prior.merge_from(incoming);
        assert_eq!(
            prior.etag.as_deref(),
            Some("\"v1\""),
            "ETag must survive a 304 that omits the field",
        );
        assert_eq!(
            prior.last_modified.as_deref(),
            Some("Mon, 01 Jan 2024 00:00:00 GMT"),
            "Last-Modified must survive a 304 that omits the field",
        );
        assert_eq!(
            prior.fresh_for,
            Some(Duration::from_secs(120)),
            "fresh_for present in the new response must overwrite the prior value",
        );
    }

    #[test]
    fn merge_from_clears_stale_fresh_for_when_new_response_omits_it() {
        // Regression: prior to this fix `merge_from` kept the old `fresh_for`
        // when the new response omitted Cache-Control / Expires, pinning the
        // worker cadence to a long-ago max-age. Concrete scenario the
        // reviewer flagged: bootstrap response sent `Cache-Control:
        // max-age=10`, operator set `REFRESH_INTERVAL=3600`, every later 304
        // omits Cache-Control. Without overwrite-with-None semantics,
        // `next_delay`'s `min(server_fresh, base)` would keep choosing 10s
        // forever — ~360× more upstream traffic than configured.
        let mut prior = CacheHeadersState {
            etag: Some("\"v1\"".to_string()),
            last_modified: Some("Mon".to_string()),
            fresh_for: Some(Duration::from_secs(10)),
        };
        let incoming = CacheHeadersState {
            // No Cache-Control / Expires on this response — only validators.
            etag: Some("\"v1\"".to_string()),
            ..CacheHeadersState::default()
        };
        prior.merge_from(incoming);
        assert_eq!(
            prior.fresh_for, None,
            "fresh_for must clear when the new response makes no freshness claim — otherwise the old per-response max-age locks the worker cadence indefinitely",
        );
        // Validators must still survive — only fresh_for changes semantics.
        assert_eq!(
            prior.etag.as_deref(),
            Some("\"v1\""),
            "validators must remain sticky even when fresh_for clears",
        );
        assert_eq!(
            prior.last_modified.as_deref(),
            Some("Mon"),
            "Last-Modified must remain sticky even when fresh_for clears",
        );
    }

    #[test]
    fn merge_from_overwrites_when_new_provides_value() {
        // 304 with refreshed ETag (server rotated the validator).
        let mut prior = CacheHeadersState {
            etag: Some("\"v1\"".to_string()),
            ..CacheHeadersState::default()
        };
        let incoming = CacheHeadersState {
            etag: Some("\"v2\"".to_string()),
            ..CacheHeadersState::default()
        };
        prior.merge_from(incoming);
        assert_eq!(
            prior.etag.as_deref(),
            Some("\"v2\""),
            "new ETag must replace the prior one when present",
        );
    }

    #[test]
    fn expires_in_future_yields_positive_fresh_for() {
        let h = headers(&[("expires", "Fri, 22 May 2026 13:00:00 GMT")]);
        let v = CacheHeadersState::from_headers(&h, t0());
        assert_eq!(v.fresh_for, Some(Duration::from_secs(3600)));
    }

    #[test]
    fn expires_in_past_yields_zero_fresh_for() {
        let h = headers(&[("expires", "Mon, 01 Jan 1990 00:00:00 GMT")]);
        let v = CacheHeadersState::from_headers(&h, t0());
        assert_eq!(v.fresh_for, Some(Duration::ZERO));
    }

    #[test]
    fn expires_freshness_uses_response_date_when_present_per_rfc_9111() {
        // Server: Date=12:00, Expires=12:30 → freshness = 30 minutes
        // Client wall clock: t0()=12:00 here (matches origin), but the
        // assertion holds regardless of skew because we anchor on `Date`.
        let h = headers(&[
            ("date", "Fri, 22 May 2026 12:00:00 GMT"),
            ("expires", "Fri, 22 May 2026 12:30:00 GMT"),
        ]);
        let v = CacheHeadersState::from_headers(&h, t0());
        assert_eq!(
            v.fresh_for,
            Some(Duration::from_secs(1800)),
            "freshness must be Expires - Date (RFC 9111 §5.3), independent of client clock",
        );
    }

    #[test]
    fn expires_freshness_immune_to_client_clock_skew() {
        // Server-side timeline: Date=12:00, Expires=12:30 → 30 min freshness.
        // Client's clock is 10 minutes behind the origin (11:50). Without the
        // RFC 9111 fix, we'd compute Expires-now = 40 minutes (overestimated)
        // and the worker would refresh too late. With Date-anchored
        // arithmetic, we get the correct 30 minutes regardless.
        use chrono::TimeZone;
        let client_now_skewed = Utc.with_ymd_and_hms(2026, 5, 22, 11, 50, 0).unwrap();
        let h = headers(&[
            ("date", "Fri, 22 May 2026 12:00:00 GMT"),
            ("expires", "Fri, 22 May 2026 12:30:00 GMT"),
        ]);
        let v = CacheHeadersState::from_headers(&h, client_now_skewed);
        assert_eq!(
            v.fresh_for,
            Some(Duration::from_secs(1800)),
            "Date-anchored freshness must ignore client clock skew",
        );
    }

    #[test]
    fn expires_falls_back_to_client_now_when_date_header_missing() {
        // RFC 7231 §7.1.1.2 lets origins skip the Date header when they have
        // no reliable clock. In that case we fall back to the client's wall
        // clock — best effort.
        let h = headers(&[("expires", "Fri, 22 May 2026 13:00:00 GMT")]);
        let v = CacheHeadersState::from_headers(&h, t0());
        assert_eq!(
            v.fresh_for,
            Some(Duration::from_secs(3600)),
            "with no Date header, fall back to client `now`",
        );
    }

    #[test]
    fn malformed_max_age_is_ignored() {
        let h = headers(&[("cache-control", "max-age=banana")]);
        let v = CacheHeadersState::from_headers(&h, t0());
        assert_eq!(v.fresh_for, None);
    }

    #[test]
    fn negative_max_age_is_ignored() {
        let h = headers(&[("cache-control", "max-age=-30")]);
        let v = CacheHeadersState::from_headers(&h, t0());
        // u64::parse rejects "-30" so this is treated as absent.
        assert_eq!(v.fresh_for, None);
    }

    #[test]
    fn age_is_subtracted_from_max_age() {
        // RFC 9111 §4.2.3: a response aged 250s with a 300s lifetime has only
        // 50s of freshness left.
        let h = headers(&[("cache-control", "max-age=300"), ("age", "250")]);
        let v = CacheHeadersState::from_headers(&h, t0());
        assert_eq!(
            v.fresh_for,
            Some(Duration::from_secs(50)),
            "Age must be subtracted from max-age (300s - 250s = 50s)",
        );
    }

    #[test]
    fn age_greater_than_max_age_floors_at_zero() {
        // Age exceeds the lifetime ⇒ already stale; saturating_sub floors at 0
        // so the worker revalidates on its next tick (not None).
        let h = headers(&[("cache-control", "max-age=300"), ("age", "400")]);
        let v = CacheHeadersState::from_headers(&h, t0());
        assert_eq!(
            v.fresh_for,
            Some(Duration::ZERO),
            "Age exceeding max-age must floor freshness at zero, marking the response stale",
        );
    }

    #[test]
    fn unreadable_age_is_ignored() {
        // A non-numeric Age counts as zero — subtract nothing, keep full max-age.
        let h = headers(&[("cache-control", "max-age=300"), ("age", "banana")]);
        let v = CacheHeadersState::from_headers(&h, t0());
        assert_eq!(
            v.fresh_for,
            Some(Duration::from_secs(300)),
            "an unreadable Age must be ignored, keeping the full max-age",
        );
    }

    #[test]
    fn age_is_subtracted_from_expires_lifetime() {
        // Expires is 300s after Date; Age=100 ⇒ 200s remaining.
        let h = headers(&[
            ("date", "Fri, 22 May 2026 12:00:00 GMT"),
            ("expires", "Fri, 22 May 2026 12:05:00 GMT"),
            ("age", "100"),
        ]);
        let v = CacheHeadersState::from_headers(&h, t0());
        assert_eq!(
            v.fresh_for,
            Some(Duration::from_secs(200)),
            "Age must be subtracted from the Expires − Date lifetime",
        );
    }

    #[test]
    fn malformed_expires_is_ignored() {
        let h = headers(&[("expires", "not a date")]);
        let v = CacheHeadersState::from_headers(&h, t0());
        assert_eq!(v.fresh_for, None);
    }

    #[test]
    fn repeated_max_age_on_one_line_uses_minimum() {
        // A single header line may repeat a directive; apply the same
        // most-restrictive rule as `CacheControl::merge` across lines.
        let h = headers(&[("cache-control", "max-age=600, max-age=60")]);
        let v = CacheHeadersState::from_headers(&h, t0());
        assert_eq!(
            v.fresh_for,
            Some(Duration::from_secs(60)),
            "smallest max-age on one line must win, got {:?}",
            v.fresh_for,
        );
    }

    #[test]
    fn directives_are_case_insensitive() {
        let h = headers(&[("cache-control", "MAX-AGE=42, PUBLIC")]);
        let v = CacheHeadersState::from_headers(&h, t0());
        assert_eq!(
            v.fresh_for,
            Some(Duration::from_secs(42)),
            "directive names are case-insensitive",
        );
    }

    #[test]
    fn no_cache_is_case_insensitive() {
        let h = headers(&[("cache-control", "MAX-AGE=42, NO-CACHE")]);
        let v = CacheHeadersState::from_headers(&h, t0());
        assert_eq!(
            v.fresh_for, None,
            "no-cache must be recognized case-insensitively and suppress max-age",
        );
    }

    #[test]
    fn whitespace_around_max_age_equals_is_tolerated() {
        let h = headers(&[("cache-control", "max-age = 300")]);
        let v = CacheHeadersState::from_headers(&h, t0());
        assert_eq!(
            v.fresh_for,
            Some(Duration::from_secs(300)),
            "max-age with whitespace around '=' must be parsed",
        );
    }

    #[test]
    fn empty_directive_segments_skipped() {
        let h = headers(&[("cache-control", ",,max-age=15,,")]);
        let v = CacheHeadersState::from_headers(&h, t0());
        assert_eq!(v.fresh_for, Some(Duration::from_secs(15)));
    }

    #[test]
    fn whitespace_only_etag_is_treated_as_absent() {
        let h = headers(&[("etag", "   ")]);
        let v = CacheHeadersState::from_headers(&h, t0());
        assert!(v.etag.is_none());
        assert!(!v.has_validator());
    }

    #[test]
    fn rfc850_date_format_parsed() {
        // chrono parses with a 2-digit year extended to 19xx.
        let h = headers(&[("expires", "Sunday, 22-May-94 12:00:00 GMT")]);
        let v = CacheHeadersState::from_headers(&h, t0());
        // In the past, so fresh_for is zero (not None).
        assert_eq!(v.fresh_for, Some(Duration::ZERO));
    }
}
