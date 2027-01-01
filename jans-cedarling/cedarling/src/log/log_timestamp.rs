// This software is available under the Apache-2.0 license.
// See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
//
// Copyright (c) 2024, Gluu, Inc.

//! The creation time of a log entry.

use std::fmt;
use std::str::FromStr;

use chrono::{DateTime, SecondsFormat, SubsecRound, Utc};
use serde::{Deserialize, Deserializer, Serialize, Serializer, de};

/// When a log entry was created, always in UTC. Whole milliseconds, the precision of the
/// text form, so an entry read back from its JSON equals the one that was logged.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct LogTimestamp(DateTime<Utc>);

impl LogTimestamp {
    pub(super) fn now() -> Self {
        Self::new(Utc::now())
    }

    fn new(instant: DateTime<Utc>) -> Self {
        Self(instant.trunc_subsecs(3))
    }
}

/// Writes RFC 3339 with milliseconds and `Z`, for example `2024-11-27T10:10:50.654Z`.
impl fmt::Display for LogTimestamp {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.0.to_rfc3339_opts(SecondsFormat::Millis, true))
    }
}

impl FromStr for LogTimestamp {
    type Err = chrono::ParseError;

    /// Accepts any RFC 3339 offset and converts it to UTC.
    fn from_str(text: &str) -> Result<Self, Self::Err> {
        DateTime::parse_from_rfc3339(text).map(|instant| Self::new(instant.to_utc()))
    }
}

/// Serializes as the `Display` text: the default format of [`DateTime`] has a variable
/// number of fractional digits.
impl Serialize for LogTimestamp {
    fn serialize<S: Serializer>(&self, serializer: S) -> Result<S::Ok, S::Error> {
        serializer.collect_str(self)
    }
}

impl<'de> Deserialize<'de> for LogTimestamp {
    fn deserialize<D: Deserializer<'de>>(deserializer: D) -> Result<Self, D::Error> {
        String::deserialize(deserializer)?
            .parse()
            .map_err(de::Error::custom)
    }
}

#[cfg(test)]
mod tests {
    use chrono::TimeDelta;
    use serde_json::json;

    use super::*;

    #[test]
    fn serializes_as_utc_with_exactly_three_fractional_digits() {
        let second = DateTime::from_timestamp(1_732_702_250, 0).expect("a valid timestamp");
        for (nanos, expected) in [
            (0, "2024-11-27T10:10:50.000Z"),
            (500_000_000, "2024-11-27T10:10:50.500Z"),
            (654_000_000, "2024-11-27T10:10:50.654Z"),
            (654_999_999, "2024-11-27T10:10:50.654Z"),
        ] {
            let timestamp = LogTimestamp::new(second + TimeDelta::nanoseconds(nanos));

            assert_eq!(
                json!(timestamp),
                json!(expected),
                "{nanos} ns past the second should be written in milliseconds"
            );
        }
    }

    #[test]
    fn round_trips_through_json() {
        let timestamp = LogTimestamp::now();

        let parsed: LogTimestamp =
            serde_json::from_value(json!(timestamp)).expect("a serialized timestamp should parse");

        assert_eq!(
            parsed, timestamp,
            "the parsed timestamp should equal the serialized one"
        );
    }

    #[test]
    fn other_offsets_are_converted_to_utc() {
        let timestamp: LogTimestamp = "2026-11-06T03:53:23.090+09:00"
            .parse()
            .expect("an RFC 3339 timestamp with an offset should parse");

        assert_eq!(
            timestamp.to_string(),
            "2026-11-05T18:53:23.090Z",
            "the instant should be kept and written in UTC"
        );
    }

    #[test]
    fn text_without_an_offset_is_rejected() {
        let err = serde_json::from_value::<LogTimestamp>(json!("2024-11-27T10:10:50.654"))
            .expect_err("a timestamp without an offset does not name an instant");

        assert!(
            err.is_data(),
            "the text should be rejected as invalid data, got {err}"
        );
    }
}
