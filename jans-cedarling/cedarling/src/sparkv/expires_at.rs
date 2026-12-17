// This software is available under the Apache-2.0 license.
// See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
//
// Copyright (c) 2024, Gluu, Inc.

//! When an entry expires, and the one rule for whether it is still live.

use chrono::{DateTime, Duration, Utc};

/// The instant an entry expires. Built only from a positive TTL, so a stored
/// entry was live when it was written and a TTL cannot be passed in its place.
/// Ordered by instant first; the TTL is kept so a limit is checked without reading the clock.
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub(crate) struct ExpiresAt {
    instant: DateTime<Utc>,
    ttl: Duration,
}

/// Why a TTL gives no expiry.
#[derive(Debug, Clone, Copy, PartialEq, Eq, thiserror::Error)]
pub(crate) enum InvalidTtl {
    #[error("the TTL must be positive")]
    NotPositive,
    #[error("the TTL is too long to give an expiry")]
    Overflow,
}

impl ExpiresAt {
    pub(crate) fn after(now: DateTime<Utc>, ttl: Duration) -> Result<Self, InvalidTtl> {
        if ttl <= Duration::zero() {
            return Err(InvalidTtl::NotPositive);
        }
        let instant = now.checked_add_signed(ttl).ok_or(InvalidTtl::Overflow)?;
        Ok(Self { instant, ttl })
    }

    /// Live strictly before the expiry instant, gone from it on.
    pub(crate) fn is_live(self, now: DateTime<Utc>) -> bool {
        now < self.instant
    }

    pub(crate) fn instant(self) -> DateTime<Utc> {
        self.instant
    }

    /// The TTL the expiry was built from.
    pub(crate) fn ttl(self) -> Duration {
        self.ttl
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn fixed_now() -> DateTime<Utc> {
        DateTime::from_timestamp(1_700_000_000, 0).expect("a valid timestamp")
    }

    #[test]
    fn expiry_is_now_plus_ttl() {
        let now = fixed_now();
        let expires_at = ExpiresAt::after(now, Duration::seconds(10)).expect("a positive TTL");
        assert_eq!(
            expires_at.instant(),
            now + Duration::seconds(10),
            "the expiry should be the TTL after now"
        );
        assert_eq!(
            expires_at.ttl(),
            Duration::seconds(10),
            "the expiry should keep the TTL it was built from"
        );
    }

    #[test]
    fn live_until_the_expiry_instant() {
        let now = fixed_now();
        let expires_at = ExpiresAt::after(now, Duration::seconds(10)).expect("a positive TTL");
        let at = expires_at.instant();
        assert!(
            expires_at.is_live(at - Duration::nanoseconds(1)),
            "an entry should be live just before its expiry"
        );
        assert!(
            !expires_at.is_live(at),
            "an entry should be gone at its expiry instant"
        );
        assert!(
            !expires_at.is_live(at + Duration::nanoseconds(1)),
            "an entry should be gone after its expiry"
        );
    }

    struct RefusedTtl {
        ttl: Duration,
        expected: InvalidTtl,
    }

    #[test]
    fn ttl_without_an_expiry_is_refused() {
        let cases = [
            RefusedTtl {
                ttl: Duration::zero(),
                expected: InvalidTtl::NotPositive,
            },
            RefusedTtl {
                ttl: Duration::seconds(-5),
                expected: InvalidTtl::NotPositive,
            },
            RefusedTtl {
                ttl: Duration::MAX,
                expected: InvalidTtl::Overflow,
            },
        ];
        for RefusedTtl { ttl, expected } in cases {
            assert_eq!(
                ExpiresAt::after(fixed_now(), ttl),
                Err(expected),
                "a TTL of {ttl} should be refused with {expected:?}"
            );
        }
    }
}
