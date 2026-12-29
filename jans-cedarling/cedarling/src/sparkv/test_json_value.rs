// This software is available under the Apache-2.0 license.
// See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
//
// Copyright (c) 2024, Gluu, Inc.

use chrono::{Duration, Utc};

use std::num::NonZeroUsize;

use super::{BTreeSparKV, Config, ExpiresAt, ItemSize};

fn later() -> ExpiresAt {
    ExpiresAt::after(Utc::now(), Duration::minutes(5)).expect("a positive TTL")
}

impl ItemSize for serde_json::Value {
    fn item_size(&self) -> usize {
        json_value_size(self)
    }
}

fn json_value_size(value: &serde_json::Value) -> usize {
    std::mem::size_of::<serde_json::Value>()
        + match value {
            serde_json::Value::Null | serde_json::Value::Bool(_) | serde_json::Value::Number(_) => {
                0
            }, // Incorrect if arbitrary_precision is enabled. oh well
            serde_json::Value::String(s) => s.capacity(),
            serde_json::Value::Array(a) => {
                a.iter().map(json_value_size).sum::<usize>()
                    + a.capacity() * std::mem::size_of::<serde_json::Value>()
            },
            serde_json::Value::Object(o) => o
                .iter()
                .map(|(k, v)| {
                    std::mem::size_of::<String>()
                        + k.capacity()
                        + json_value_size(v)
                        + std::mem::size_of::<usize>() * 3 // As a crude approximation, I pretend each map entry has 3 words of overhead
                })
                .sum(),
        }
}

fn first_json() -> serde_json::Value {
    serde_json::json!({
        "name" : "first_json",
        "compile_kind": 0,
        "config": 3_355_035_640_151_825_893usize,
        "declared_features": ["bstr", "bytes", "default", "inline", "serde", "text", "unicode", "unicode-segmentation"],
        "deps": [],
        "features": ["default", "text"],
        "local": [
            {
                "CheckDepInfo": {
                    "checksum": false,
                    "dep_info": "debug/.fingerprint/similar-056a66f4ad898c88/dep-lib-similar"
                }
            }
        ],
        "metadata": 943_206_097_653_546_126i64,
        "path": 7_620_609_427_446_831_929u64,
        "profile": 10_243_973_527_296_709_326usize,
        "rustc": 11_594_289_678_289_209_806usize,
        "rustflags": [
            "-C",
            "link-arg=-fuse-ld=/usr/bin/mold"
        ],
        "target": 15_605_724_903_113_465_739u64
    })
}

fn second_json() -> serde_json::Value {
    serde_json::json!({
        "name" : "second_json",
        "compile_kind": 0,
        "config": 5_533_035_641_051_825_893usize,
        "declared_features": ["bstr", "bytes", "default", "inline", "serde", "text", "unicode", "unicode-segmentation"],
        "deps": [],
        "features": ["default", "text"],
        "local": [
            {
                "CheckDepInfo": {
                    "checksum": false,
                    "dep_info": "debug/.fingerprint/utterly-different-0a6664d898c8f8a5/dep-lib-utterly-different"
                }
            }
        ],
        "metadata": 943_206_097_653_546_126i64,
        "path": 7_620_609_427_446_831_929u64,
        "profile": 10_243_973_527_296_709_326usize,
        "rustc": 11_594_289_678_289_209_806usize,
        "rustflags": [
            "-C",
            "link-arg=-fuse-ld=/usr/bin/mold"
        ],
        "target": 15_605_724_903_113_465_739u64
    })
}

#[test]
fn simple_serde_json() {
    let mut sparkv = BTreeSparKV::<serde_json::Value>::new(Config::new());
    let json = first_json();
    sparkv
        .set("first", json.clone(), later(), Vec::new())
        .unwrap();
    let stored_first = sparkv.get("first").unwrap();
    assert_eq!(
        &json, stored_first,
        "stored json value should match original"
    );
}

#[test]
fn type_serde_json() {
    use std::any::{Any, TypeId};

    let mut sparkv = BTreeSparKV::<serde_json::Value>::new(Config::new());
    let json = first_json();
    sparkv
        .set("first", json.clone(), later(), Vec::new())
        .unwrap();

    // now make sure it's actually stored as the value, not as a String
    let kv = sparkv.get_item("first").unwrap();
    assert_eq!(
        kv.value.type_id(),
        TypeId::of::<serde_json::Value>(),
        "stored value should be serde_json::Value type, not String"
    );
}

#[test]
fn value_over_max_item_size_is_refused() {
    // create this first, so we know what item size is too large
    let json = first_json();

    // half the item's size, so it is over the limit
    let max = NonZeroUsize::new(json_value_size(&json) / 2).expect("the JSON is not empty");
    let mut sparkv = BTreeSparKV::<serde_json::Value>::with_max_item_size(Config::new(), max);

    let error = sparkv
        .set("first", json.clone(), later(), Vec::new())
        .expect_err("setting a value larger than max_item_size should return ItemSizeExceeded");
    assert!(
        matches!(error, super::Error::ItemSizeExceeded),
        "expected ItemSizeExceeded, got {error:?}"
    );
}

#[test]
fn two_json_items() {
    let mut sparkv = BTreeSparKV::<serde_json::Value>::default();
    sparkv
        .set("first", first_json(), later(), Vec::new())
        .unwrap();
    sparkv
        .set("second", second_json(), later(), Vec::new())
        .unwrap();

    let fj = sparkv.get("first").unwrap();
    assert_eq!(
        fj.pointer("/name").unwrap(),
        &serde_json::Value::String("first_json".into()),
        "first item name should be first_json"
    );

    let sj = sparkv.get("second").unwrap();
    assert_eq!(
        sj.pointer("/name").unwrap(),
        &serde_json::Value::String("second_json".into()),
        "second item name should be second_json"
    );
}

#[test]
fn drain_all_json_items() {
    let mut sparkv = BTreeSparKV::<serde_json::Value>::default();
    sparkv
        .set("first", first_json(), later(), Vec::new())
        .unwrap();
    sparkv
        .set("second", second_json(), later(), Vec::new())
        .unwrap();

    let all_items = sparkv.drain();
    let all_values = all_items.map(|entry| entry.value).collect::<Vec<_>>();
    assert_eq!(
        all_values,
        vec![first_json(), second_json()],
        "drain should return all items in insertion order"
    );

    assert!(sparkv.is_empty(), "sparkv not empty");
}

#[test]
fn rc_json_items() {
    use std::rc::Rc;
    let mut sparkv = BTreeSparKV::<Rc<serde_json::Value>>::default();
    sparkv
        .set("first", Rc::new(first_json()), later(), Vec::new())
        .unwrap();
    sparkv
        .set("second", Rc::new(second_json()), later(), Vec::new())
        .unwrap();

    let all_items = sparkv.drain();
    let all_values = all_items.map(|entry| entry.value).collect::<Vec<_>>();
    assert_eq!(
        all_values,
        vec![Rc::new(first_json()), Rc::new(second_json())],
        "drain should return all Rc items in insertion order"
    );

    assert!(sparkv.is_empty(), "sparkv not empty");
}
