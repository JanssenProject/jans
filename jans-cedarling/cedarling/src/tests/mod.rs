// This software is available under the Apache-2.0 license.
// See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
//
// Copyright (c) 2024, Gluu, Inc.

//! This module is used for integration tests.

mod utils;

mod authorize_custom_policies;
mod authorize_multi_issuer;
mod authorize_multi_issuer_batch;
mod authorize_options;
mod authorize_unsigned;
mod authorize_unsigned_batch;
mod authorize_without_schema;
mod batch_contract;
mod context_data_api;
mod custom_token_processor;
mod metrics_snapshot;
mod policy_store_loader;
mod policy_store_migration;
mod ssa_validation_integration;
mod success_test_json;
#[cfg(not(target_arch = "wasm32"))]
mod trace_emission;
#[cfg(not(target_arch = "wasm32"))]
mod trace_key;
mod validate;
