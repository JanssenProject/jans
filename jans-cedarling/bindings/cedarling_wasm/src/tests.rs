// This software is available under the Apache-2.0 license.
// See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
//
// Copyright (c) 2024, Gluu, Inc.

// allow dead code to avoid highlight test functions (by linter) that is used only using WASM
#![allow(dead_code)]

use crate::*;
use cedarling::{
    AuthorizeMultiIssuerRequest, AuthorizeOptions, BatchAuthorizeMultiIssuerRequest,
    BatchAuthorizeUnsignedRequest, BatchItem, EntityData, RequestUnsigned, TokenInput,
};
use serde::Deserialize;
use serde_json::json;
use std::sync::LazyLock;
use test_utils::token_claims::generate_token_using_claims;
use wasm_bindgen_test::*;

wasm_bindgen_test_configure!(run_in_browser);

// Policy store YAML for WASM tests
static POLICY_STORE_RAW_YAML: &str = include_str!("../test_files/policy-store.yaml");

// Multi-issuer policy store for multi-issuer tests
static MULTI_ISSUER_POLICY_STORE_YAML: &str =
    include_str!("../../../test_files/policy-store-multi-issuer-test.yaml");

static BOOTSTRAP_CONFIG: LazyLock<serde_json::Value> = LazyLock::new(|| {
    json!({
        "CEDARLING_APPLICATION_NAME": "My App",
        "CEDARLING_POLICY_STORE_LOCAL": POLICY_STORE_RAW_YAML,
        "CEDARLING_LOG_TYPE": "std_out",
        "CEDARLING_LOG_LEVEL": "INFO",
        "CEDARLING_JWT_SIG_VALIDATION": "disabled",
        "CEDARLING_JWT_STATUS_VALIDATION": "disabled",
        "CEDARLING_JWT_SIGNATURE_ALGORITHMS_SUPPORTED": ["ES256"],
    })
});

static MULTI_ISSUER_BOOTSTRAP_CONFIG: LazyLock<serde_json::Value> = LazyLock::new(|| {
    json!({
        "CEDARLING_APPLICATION_NAME": "My App",
        "CEDARLING_POLICY_STORE_LOCAL": MULTI_ISSUER_POLICY_STORE_YAML,
        "CEDARLING_LOG_TYPE": "std_out",
        "CEDARLING_LOG_LEVEL": "INFO",
        "CEDARLING_JWT_SIG_VALIDATION": "disabled",
        "CEDARLING_JWT_STATUS_VALIDATION": "disabled",
        "CEDARLING_JWT_SIGNATURE_ALGORITHMS_SUPPORTED": ["ES256"],
    })
});

// Policy store without trusted issuers for no-principal / partial-eval tests.
// Policy 5: `permit(..., action UpdateForTestPrincipals) when { principal.is_ok }` (principal-dependent).
// Policy 6: allow-all for action `OpenPublicIssue` (schema declares `entity Any;` + `principal: [Any]`).
static NO_ISSUERS_POLICY_STORE_YAML: &str =
    include_str!("../../../test_files/policy-store_no_trusted_issuers.yaml");

static NO_ISSUERS_BOOTSTRAP_CONFIG: LazyLock<serde_json::Value> = LazyLock::new(|| {
    json!({
        "CEDARLING_APPLICATION_NAME": "My App",
        "CEDARLING_POLICY_STORE_LOCAL": NO_ISSUERS_POLICY_STORE_YAML,
        "CEDARLING_LOG_TYPE": "std_out",
        "CEDARLING_LOG_LEVEL": "INFO",
        "CEDARLING_JWT_SIG_VALIDATION": "disabled",
        "CEDARLING_JWT_STATUS_VALIDATION": "disabled",
        "CEDARLING_JWT_SIGNATURE_ALGORITHMS_SUPPORTED": ["ES256"],
    })
});

/// test init with map value using `Cedarling::new_from_map`
#[wasm_bindgen_test]
async fn test_cedarling_new_from_map() {
    let bootstrap_config_json = BOOTSTRAP_CONFIG.clone();
    let conf_map_js_value = serde_wasm_bindgen::to_value(&bootstrap_config_json)
        .expect("serde json value should be converted to JsValue");
    console_log!("conf_map_js_value: {conf_map_js_value:?}");

    let conf_js_map: Map = conf_map_js_value.unchecked_into();
    console_log!("conf_js_map: {conf_js_map:?}");
    let _instance = Cedarling::new_from_map(conf_js_map.clone())
        .await
        .inspect(|_| console_log!("Cedarling::new_from_map initialized successfully"))
        .expect("Cedarling::new_from_map should be initialized");
}

/// A retried HTTP request waits between attempts. In the browser there is no Tokio
/// runtime, so the wait must use a browser timer: a Tokio one panics, even for 0 s.
#[wasm_bindgen_test]
async fn test_http_retry_waits_in_browser() {
    // Port 1 is never listening, so every attempt fails without an answer.
    let config = json!({
        "CEDARLING_APPLICATION_NAME": "My App",
        "CEDARLING_POLICY_STORE_URI": "http://127.0.0.1:1/policy-store.cjar",
        "CEDARLING_HTTP_REQUEST_MAX_RETRIES": 1,
        "CEDARLING_HTTP_REQUEST_RETRY_DELAY": 0,
        "CEDARLING_LOG_TYPE": "std_out",
        "CEDARLING_JWT_SIG_VALIDATION": "disabled",
        "CEDARLING_JWT_STATUS_VALIDATION": "disabled",
    });
    let config = serde_wasm_bindgen::to_value(&config).expect("the config converts to JsValue");

    let err = init(config)
        .await
        .err()
        .expect("an unreachable policy store must fail startup");

    let message = format!("{err:?}");
    assert!(
        message.contains("gave up after 1 retries"),
        "startup must fail after its 1 retry, not panic while waiting: {message}"
    );
}

/// TRACE producer key, the same test key the native TRACE tests sign with.
static TRACE_KEY_PEM: &str = include_str!("../../../test_files/trace/producer_ed25519.pem");

/// Smallest configuration with TRACE enabled: Lock and the `.cjar` policy store
/// are on port 1, which never listens, so startup fails at the first request.
fn trace_config(key_property: &str, key: &str) -> JsValue {
    let mut config = json!({
        "CEDARLING_APPLICATION_NAME": "cedarling-browser",
        "CEDARLING_POLICY_STORE_URI": "http://127.0.0.1:1/policy-store.cjar",
        "CEDARLING_LOCK": "enabled",
        "CEDARLING_LOCK_SERVER_CONFIGURATION_URI":
            "http://127.0.0.1:1/.well-known/lock-server-configuration",
        "CEDARLING_TRACE": "enabled",
        "CEDARLING_HTTP_REQUEST_MAX_RETRIES": 0,
        "CEDARLING_LOG_TYPE": "std_out",
        "CEDARLING_JWT_SIG_VALIDATION": "disabled",
        "CEDARLING_JWT_STATUS_VALIDATION": "disabled",
    });
    config[key_property] = json!(key);
    serde_wasm_bindgen::to_value(&config).expect("the config converts to JsValue")
}

/// A configuration with an inline key passes the TRACE checks, and startup goes
/// on to Lock Server. Lock is unreachable here, so startup stops before the key
/// is read: that it parses and signs is covered by
/// `test_trace_signs_with_inline_key_in_browser`.
#[wasm_bindgen_test]
async fn test_trace_inline_key_passes_config_checks_in_browser() {
    let err = init(trace_config(
        "CEDARLING_TRACE_SIGNING_KEY_PEM",
        TRACE_KEY_PEM,
    ))
    .await
    .err()
    .expect("an unreachable Lock Server must fail startup");

    let message = format!("{err:?}");
    assert!(
        message.contains("lock-server-configuration"),
        "startup must get past the TRACE checks and fail on Lock Server: {message}"
    );
}

/// Policy store archive TRACE needs: its hash goes into every record.
static TRACE_ARCHIVE: &[u8] =
    include_bytes!("../../cedarling_uniffi/androidApp/app/src/main/assets/MyStore.cjar");

/// Origin of the fake Lock Server: never contacted, `fetch` answers for it. Not
/// the `127.0.0.1:1` of the unreachable-Lock tests, which run at the same time.
const FAKE_LOCK: &str = "http://localhost:1";

#[wasm_bindgen(inline_js = r#"
export function install_fake_lock(origin, jwks) {
    const realFetch = globalThis.fetch;
    const bodies = [];
    globalThis.fetch = async (input, init) => {
        const request = input instanceof Request ? input : new Request(input, init);
        const url = new URL(request.url);
        // By host: Cedarling asks for the OpenID configuration over https.
        if (url.host !== new URL(origin).host) {
            return realFetch(input, init);
        }
        // A built response has no URL, which reqwest reads.
        const answer = (response) =>
            Object.defineProperty(response, "url", { value: request.url });
        if (url.pathname === "/.well-known/lock-server-configuration") {
            return answer(Response.json({ version: "1.0", issuer: url.host }));
        }
        if (url.pathname === "/.well-known/govops-trace-configuration") {
            return answer(Response.json({
                version: "1.0",
                issuer: url.host,
                audit: { trace_bulk_endpoint: origin + "/audit/trace/bulk" },
            }));
        }
        if (url.pathname === "/.well-known/openid-configuration") {
            return answer(Response.json({
                issuer: origin,
                registration_endpoint: origin + "/register",
                token_endpoint: origin + "/token",
            }));
        }
        if (url.pathname === "/jans-auth/restv1/jwks") {
            return answer(new Response(jwks, { headers: { "content-type": "application/json" } }));
        }
        if (url.pathname === "/register") {
            return answer(Response.json({ client_id: "browser-client", client_secret: "secret" }));
        }
        if (url.pathname === "/token") {
            return answer(Response.json({ access_token: "browser-access-token" }));
        }
        if (url.pathname === "/audit/trace/bulk") {
            const body = await request.text();
            bodies.push(body);
            const results = JSON.parse(body).map((_, index) => ({ index, accepted: true }));
            return answer(Response.json({ results }, { status: 207 }));
        }
        return answer(new Response("", { status: 404 }));
    };
    return {
        bodies: () => bodies.slice(),
        restore: () => { globalThis.fetch = realFetch; },
    };
}
"#)]
extern "C" {
    /// Answers `fetch` for the host of `origin` as Lock Server and its Auth Server
    /// would: Lock's two well-known documents (the TRACE bulk endpoint is in
    /// govops-trace-configuration), `jwks` for the SSA, client registration and a
    /// token, and `207` accepting every record, keeping each body.
    fn install_fake_lock(origin: &str, jwks: &str) -> JsValue;
}

/// The fake Lock Server of [`install_fake_lock`], restored to the real `fetch` on
/// drop, with the SSA its Auth Server accepts.
struct FakeLock {
    js: JsValue,
    ssa: String,
}

impl FakeLock {
    fn install() -> Self {
        use test_utils::token_claims::{
            generate_jwks, generate_keypair_hs256, generate_token_using_claims_and_keypair,
        };

        let key = generate_keypair_hs256(Some("ssa-kid"));
        let ssa = generate_token_using_claims_and_keypair(
            &json!({
                "software_id": "browser-test",
                "grant_types": ["client_credentials"],
                "org_id": "test-org",
                "iss": FAKE_LOCK,
                "software_roles": ["cedarling"],
                "exp": 9_999_999_999_u64,
                "iat": 1_111_111_111_u64,
                "jti": "browser-test-jti",
            }),
            &key,
        );
        let jwks = serde_json::to_string(&generate_jwks(&[key])).expect("the JWKS serializes");
        Self {
            js: install_fake_lock(FAKE_LOCK, &jwks),
            ssa,
        }
    }

    /// The bulk request bodies Lock received, in order.
    fn bodies(&self) -> Vec<String> {
        let bodies = self.call("bodies");
        js_sys::Array::from(&bodies)
            .iter()
            .map(|body| body.as_string().expect("a bulk body is text"))
            .collect()
    }

    fn call(&self, method: &str) -> JsValue {
        Reflect::get(&self.js, &method.into())
            .expect("the fake Lock has the method")
            .dyn_into::<js_sys::Function>()
            .expect("the member is a function")
            .call0(&self.js)
            .expect("the fake Lock method does not throw")
    }
}

impl Drop for FakeLock {
    fn drop(&mut self) {
        self.call("restore");
    }
}

/// Cedarling signs TRACE records in the browser with the inline key. The records
/// are signed by `rt::run_steps`, whose WASM branch hands the thread back to the
/// browser every 16 ms: enough records go in one batch to cross that, and the
/// chain it threads through the steps must still come out whole, every record
/// verifying with the key, in one chain, numbered and linked in decision order.
#[wasm_bindgen_test]
async fn test_trace_signs_with_inline_key_in_browser() {
    use jans_trace_core::assertion::{parse_batch, VerificationContext};
    use jans_trace_core::signature::Ed25519Signer;
    use jans_trace_core::Limits;

    const DECISIONS: usize = 500;
    const KID: &str = "browser-test-kid";
    let fake_lock = FakeLock::install();
    let config = json!({
        "CEDARLING_APPLICATION_NAME": "cedarling-browser",
        "CEDARLING_LOG_TYPE": "off",
        "CEDARLING_JWT_SIG_VALIDATION": "disabled",
        "CEDARLING_JWT_STATUS_VALIDATION": "disabled",
        "CEDARLING_LOCK": "enabled",
        "CEDARLING_LOCK_SERVER_CONFIGURATION_URI":
            format!("{FAKE_LOCK}/.well-known/lock-server-configuration"),
        "CEDARLING_LOCK_SSA_JWT": fake_lock.ssa,
        "CEDARLING_LOCK_LOG_CHANNEL_CAPACITY": DECISIONS,
        "CEDARLING_TRACE": "enabled",
        "CEDARLING_TRACE_SIGNING_KEY_PEM": TRACE_KEY_PEM,
        "CEDARLING_TRACE_SIGNING_KID": KID,
        "CEDARLING_TRACE_BULK_MAX_RECORDS": DECISIONS,
    });
    let config = serde_wasm_bindgen::to_value(&config).expect("the config converts to JsValue");
    let cedarling = init_from_archive_bytes(config, js_sys::Uint8Array::from(TRACE_ARCHIVE))
        .await
        .expect("Cedarling starts with TRACE against the fake Lock");

    for index in 0..DECISIONS {
        let request = json!({
            "principal": {"cedar_entity_mapping": {"entity_type": "Jans::Any", "id": "browser"}},
            "action": "Jans::Action::\"Read\"",
            "resource": {"cedar_entity_mapping": {"entity_type": "Jans::Application", "id": "app"}},
            "context": {},
            "options": {"trace": {
                "execution_id": "browser-execution",
                "execution_authority": "https://test.example.com",
                "workload_id": "browser-test"
            }},
        });
        if let Err(err) = cedarling.authorize(&request.to_string(), None).await {
            panic!("decision {index} must succeed: {err:?}");
        }
    }
    cedarling.shut_down().await;

    let signer = Ed25519Signer::from_pkcs8_pem(KID, TRACE_KEY_PEM).expect("the test key parses");
    let verification = VerificationContext {
        expected_producer: "cedarling-browser".to_string(),
        expected_kid: KID.to_string(),
        public_key: signer.public_key(),
    };
    let records: Vec<_> = fake_lock
        .bodies()
        .iter()
        .flat_map(|body| {
            parse_batch(body, &Limits::default())
                .expect("a bulk body is a record array")
                .into_iter()
                .map(|record| record.expect("each record parses"))
        })
        .collect();
    assert_eq!(
        records.len(),
        DECISIONS,
        "Lock must receive one record per decision"
    );
    let mut chain_id = None;
    let mut prev = jans_trace_core::Digest::GENESIS.to_string();
    for (expected, record) in (1_u64..).zip(&records) {
        record
            .verify(&verification)
            .expect("each record must verify with the inline key");
        let json: serde_json::Value =
            serde_json::from_str(record.as_str()).expect("a record is JSON");
        let chain = &json["producer_chain"];
        let id = chain["producer_chain_id"]
            .as_str()
            .expect("chain id")
            .to_string();
        assert_eq!(
            chain_id.get_or_insert_with(|| id.clone()),
            &id,
            "all records must be in one chain"
        );
        assert_eq!(
            chain["sequence_number"].as_u64(),
            Some(expected),
            "sequence numbers must follow the decision order"
        );
        assert_eq!(
            chain["prev_record_hash"].as_str(),
            Some(prev.as_str()),
            "record {expected} must link to the one before"
        );
        prev = record.content_digest().to_string();
    }
}

/// The browser has no file system, so a key file is refused when the
/// configuration is read, naming the property to use instead.
#[wasm_bindgen_test]
async fn test_trace_key_file_is_refused_in_browser() {
    let err = init(trace_config(
        "CEDARLING_TRACE_SIGNING_KEY",
        "/etc/cedarling/trace-key.pem",
    ))
    .await
    .err()
    .expect("a TRACE key file must fail startup in the browser");

    let message = format!("{err:?}");
    assert!(
        message.contains("is not supported on WASM")
            && message.contains("CEDARLING_TRACE_SIGNING_KEY_PEM"),
        "the error must refuse the key file and name the inline key property: {message}"
    );
}

/// The browser refuses a URL with credentials and quotes it in its error, which
/// reqwest keeps as the cause: the startup error must not show them.
#[wasm_bindgen_test]
async fn test_http_error_hides_url_credentials() {
    let config = json!({
        "CEDARLING_APPLICATION_NAME": "My App",
        "CEDARLING_POLICY_STORE_URI": "http://alice:hunter2@127.0.0.1:1/policy-store.cjar?sig=abc",
        "CEDARLING_HTTP_REQUEST_MAX_RETRIES": 0,
        "CEDARLING_LOG_TYPE": "std_out",
        "CEDARLING_JWT_SIG_VALIDATION": "disabled",
        "CEDARLING_JWT_STATUS_VALIDATION": "disabled",
    });
    let config = serde_wasm_bindgen::to_value(&config).expect("the config converts to JsValue");

    let err = init(config)
        .await
        .err()
        .expect("a policy store URL with credentials must fail startup");

    let message = format!("{err:?}");
    for secret in ["alice", "hunter2", "sig=abc"] {
        assert!(
            !message.contains(secret),
            "the error must not show `{secret}`: {message}"
        );
    }
    assert!(
        message.contains("127.0.0.1:1/policy-store.cjar"),
        "the error must still name the URL: {message}"
    );
}

/// test init with map value using `init`
#[wasm_bindgen_test]
async fn test_init_conf_as_map() {
    let bootstrap_config_json = BOOTSTRAP_CONFIG.clone();
    let conf_map_js_value = serde_wasm_bindgen::to_value(&bootstrap_config_json)
        .expect("serde json value should be converted to JsValue");
    console_log!("conf_map_js_value: {conf_map_js_value:?}");

    let _instance = init(conf_map_js_value)
        .await
        .inspect(|_| console_log!("init initialized successfully"))
        .expect("init function should be initialized with js map");
}

/// test init with object value using `Cedarling::new`
#[wasm_bindgen_test]
async fn test_cedarling_new_from_object() {
    let bootstrap_config_json = BOOTSTRAP_CONFIG.clone();
    let conf_map_js_value = serde_wasm_bindgen::to_value(&bootstrap_config_json)
        .expect("serde json value should be converted to JsValue");

    let conf_object =
        Object::from_entries(&conf_map_js_value).expect("map value should be converted to object");

    let _instance = Cedarling::new(&conf_object)
        .await
        .expect("Cedarling::new_from_map should be initialized");
}

/// test init with object value using `init`
#[wasm_bindgen_test]
async fn test_init_conf_as_object() {
    let bootstrap_config_json = BOOTSTRAP_CONFIG.clone();
    let conf_map_js_value = serde_wasm_bindgen::to_value(&bootstrap_config_json)
        .expect("serde json value should be converted to JsValue");

    let conf_object =
        Object::from_entries(&conf_map_js_value).expect("map value should be converted to object");

    let _instance = init(conf_object.into())
        .await
        .expect("init function should be initialized with js map");
}

/// Test execution of cedarling with unsigned request.
/// Policy store from python example; principals provided as entity data.
///
/// Policies used:
/// ```text
/// permit(principal is Jans::Workload, action in [Jans::Action::"Read"], resource is Jans::Application) when { resource.name == "Some Application" };
/// permit(principal is Jans::User, action in [Jans::Action::"Read"], resource is Jans::Application) when { resource.name == "Some Application" };
/// ```
#[wasm_bindgen_test]
async fn test_run_cedarling() {
    let bootstrap_config_json = BOOTSTRAP_CONFIG.clone();
    let conf_map_js_value = serde_wasm_bindgen::to_value(&bootstrap_config_json)
        .expect("serde json value should be converted to JsValue");

    let conf_object =
        Object::from_entries(&conf_map_js_value).expect("map value should be converted to object");

    let instance = init(conf_object.into())
        .await
        .expect("init function should be initialized with js map");

    let request = RequestUnsigned {
        principal: Some(
            EntityData::deserialize(json!({
                "cedar_entity_mapping": {
                    "entity_type": "Jans::User",
                    "id": "qzxn1Scrb9lWtGxVedMCky-Ql_ILspZaQA6fyuYktw0"
                },
                "sub": "qzxn1Scrb9lWtGxVedMCky-Ql_ILspZaQA6fyuYktw0"
            }))
            .expect("Principal EntityData should be deserialized correctly"),
        ),
        context: json!({
            "current_time": 1_735_349_685,
            "device_health": ["Healthy"],
            "fraud_indicators": ["Allowed"],
            "geolocation": ["America"],
            "network": "127.0.0.1",
            "network_type": "Local",
            "operating_system": "Linux",
            "user_agent": "Linux"
        }),
        action: "Jans::Action::\"Read\"".to_string(),
        resource: EntityData::deserialize(json!({
            "cedar_entity_mapping": {
                "entity_type": "Jans::Application",
                "id": "some_id"
            },
            "app_id": "application_id",
            "name": "Some Application",
            "url": {
                "host": "jans.test",
                "path": "/protected-endpoint",
                "protocol": "http"
            }
        }))
        .expect("ResourceData should be deserialized correctly"),
        options: AuthorizeOptions::default(),
        custom_policies: None,
    };

    let request_str =
        serde_json::to_string(&request).expect("RequestUnsigned should serialize to JSON");

    let result = instance
        .authorize(&request_str, None)
        .await
        .expect("authorize request should be executed");

    assert!(result.decision, "decision should be allowed");
}

#[wasm_bindgen_test]
async fn test_authorize_unsigned_js_shaped_payload() {
    let bootstrap_config_json = BOOTSTRAP_CONFIG.clone();
    let conf_map_js_value = serde_wasm_bindgen::to_value(&bootstrap_config_json)
        .expect("serde json value should be converted to JsValue");

    let conf_object =
        Object::from_entries(&conf_map_js_value).expect("map value should be converted to object");

    let instance = init(conf_object.into())
        .await
        .expect("init function should be initialized with js map");

    let js_serializer = serde_wasm_bindgen::Serializer::json_compatible();
    let request_js = json!({
        "principal": {
            "cedar_entity_mapping": {
                "entity_type": "Jans::User",
                "id": "qzxn1Scrb9lWtGxVedMCky-Ql_ILspZaQA6fyuYktw0"
            },
            "sub": "qzxn1Scrb9lWtGxVedMCky-Ql_ILspZaQA6fyuYktw0"
        },
        "context": {
            "current_time": 1_735_349_685,
            "device_health": ["Healthy"],
            "fraud_indicators": ["Allowed"],
            "geolocation": ["America"],
            "network": "127.0.0.1",
            "network_type": "Local",
            "operating_system": "Linux",
            "user_agent": "Linux"
        },
        "action": "Jans::Action::\"Read\"",
        "resource": {
            "cedar_entity_mapping": {
                "entity_type": "Jans::Application",
                "id": "some_id"
            },
            "app_id": "application_id",
            "name": "Some Application",
            "url": {
                "host": "jans.test",
                "path": "/protected-endpoint",
                "protocol": "http"
            }
        }
    })
    .serialize(&js_serializer)
    .expect("request should be converted to a JS object");

    let request_str: String = js_sys::JSON::stringify(&request_js)
        .expect("JSON.stringify should succeed")
        .into();

    // JS integers must survive as integers in the JSON text (no trailing `.0`),
    // so the Cedar-side attribute type matches what a JS caller sends.
    assert!(
        request_str.contains("\"current_time\":1735349685"),
        "JSON.stringify should keep integer attributes integral, got: {request_str}"
    );

    let result = instance
        .authorize(&request_str, None)
        .await
        .expect("authorize should accept a JSON.stringify'd JS object");

    assert!(result.decision, "decision should be allowed");
}

/// Test memory log interface.
/// In this scenario we check that memory log interface return some data
#[wasm_bindgen_test]
async fn test_memory_log_interface() {
    let bootstrap_config_json = json!({
        "CEDARLING_APPLICATION_NAME": "My App",
        "CEDARLING_POLICY_STORE_LOCAL": POLICY_STORE_RAW_YAML,
        "CEDARLING_LOG_TYPE": "memory",
        "CEDARLING_LOG_TTL": 120,
        "CEDARLING_LOG_LEVEL": "DEBUG",
        "CEDARLING_JWT_SIG_VALIDATION": "disabled",
        "CEDARLING_JWT_STATUS_VALIDATION": "disabled",
        "CEDARLING_JWT_SIGNATURE_ALGORITHMS_SUPPORTED": ["ES256"],
    });

    let conf_map_js_value = serde_wasm_bindgen::to_value(&bootstrap_config_json)
        .expect("serde json value should be converted to JsValue");

    let conf_object =
        Object::from_entries(&conf_map_js_value).expect("map value should be converted to object");

    let instance = init(conf_object.into())
        .await
        .expect("init function should be initialized with js map");

    let request = RequestUnsigned {
        principal: Some(
            EntityData::deserialize(json!({
                "cedar_entity_mapping": {
                    "entity_type": "Jans::User",
                    "id": "qzxn1Scrb9lWtGxVedMCky-Ql_ILspZaQA6fyuYktw0"
                },
                "sub": "qzxn1Scrb9lWtGxVedMCky-Ql_ILspZaQA6fyuYktw0"
            }))
            .expect("Principal EntityData should be deserialized correctly"),
        ),
        context: json!({
            // Above 2^53, and logged at DEBUG: one such number must not fail the reads.
            "current_time": 9_007_199_254_740_993_i64,
            "device_health": ["Healthy"],
            "fraud_indicators": ["Allowed"],
            "geolocation": ["America"],
            "network": "127.0.0.1",
            "network_type": "Local",
            "operating_system": "Linux",
            "user_agent": "Linux"
        }),
        action: "Jans::Action::\"Read\"".to_string(),
        resource: EntityData::deserialize(json!({
            "cedar_entity_mapping": {
                "entity_type": "Jans::Application",
                "id": "some_id"
            },
            "app_id": "application_id",
            "name": "Some Application",
            "url": {
                "host": "jans.test",
                "path": "/protected-endpoint",
                "protocol": "http"
            }
        }))
        .expect("ResourceData should be deserialized correctly"),
        options: AuthorizeOptions::default(),
        custom_policies: None,
    };

    let request_str =
        serde_json::to_string(&request).expect("RequestUnsigned should serialize to JSON");

    let _result = instance
        .authorize(&request_str, None)
        .await
        .expect("authorize request should be executed");

    let js_log_ids = instance.get_log_ids();
    let logs_count = js_log_ids.length();

    for js_log_id in js_log_ids {
        let log_id_str = js_log_id.as_string().expect("js_log_id should be string");

        let log_val = instance
            .get_log_by_id(log_id_str.as_str())
            .expect("get_log_by_id should not throw error");

        assert_ne!(log_val, JsValue::NULL, "log result should be not null");

        // Verify log entry has expected structure
        let log_id = Reflect::get(&log_val, &"id".into())
            .expect("log should have id field")
            .as_string()
            .expect("id should be a string");
        assert_eq!(log_id, log_id_str, "log id should match the requested id");

        // Verify log has log_kind field
        let log_kind = Reflect::get(&log_val, &"log_kind".into())
            .expect("log should have log_kind field")
            .as_string()
            .expect("log_kind should be a string");
        assert!(!log_kind.is_empty(), "log_kind should not be empty");
    }

    let pop_logs_result = instance.pop_logs().expect("pop_logs not throw error");
    assert_eq!(
        logs_count,
        pop_logs_result.length(),
        "length of ids and logs should be the same"
    );

    let pop_logs_result2 = instance.pop_logs().expect("pop_logs not throw error");
    assert_eq!(
        pop_logs_result2.length(),
        0,
        "logs should be removed from storage, storage should be empty"
    );
}

/// Test `authorize` with a concrete single principal satisfying the
/// `principal.is_ok` guard of policy 5 in `policy-store_no_trusted_issuers.yaml`.
#[wasm_bindgen_test]
async fn test_authorize_unsigned_single_principal_allow() {
    let bootstrap_config = NO_ISSUERS_BOOTSTRAP_CONFIG.clone();
    let conf_map_js_value = serde_wasm_bindgen::to_value(&bootstrap_config)
        .expect("serde json value should be converted to JsValue");
    let conf_object =
        Object::from_entries(&conf_map_js_value).expect("map value should be converted to object");
    let instance = init(conf_object.into())
        .await
        .expect("init function should be initialized with js map");

    let request = RequestUnsigned {
        principal: Some(
            EntityData::deserialize(json!({
                "cedar_entity_mapping": {
                    "entity_type": "Jans::TestPrincipal1",
                    "id": "1"
                },
                "is_ok": true
            }))
            .expect("EntityData should be deserialized correctly"),
        ),
        action: "Jans::Action::\"UpdateForTestPrincipals\"".to_string(),
        resource: EntityData::deserialize(json!({
            "cedar_entity_mapping": {
                "entity_type": "Jans::Issue",
                "id": "random_id"
            },
            "org_id": "some_long_id",
            "country": "US"
        }))
        .expect("ResourceData should be deserialized correctly"),
        context: json!({}),
        options: AuthorizeOptions::default(),
        custom_policies: None,
    };

    let result = instance
        .authorize(
            &serde_json::to_string(&request).expect("request should serialize to JSON"),
            None,
        )
        .await
        .expect("authorize should be executed successfully");

    assert!(result.decision, "decision should be Allow");
    assert!(
        result.response.decision(),
        "underlying response decision should be Allow"
    );
}

/// Feed the determining policy IDs from `diagnostics().reason()` into the
/// annotation lookup methods. Policy 5 in `policy-store_no_trusted_issuers.yaml`
/// carries `@redirect("/upgrade")` and `@tier("premium")`.
#[wasm_bindgen_test]
async fn test_annotations_of_determining_policies() {
    use wasm_bindgen_futures::js_sys::Reflect;

    let bootstrap_config = NO_ISSUERS_BOOTSTRAP_CONFIG.clone();
    let conf_map_js_value = serde_wasm_bindgen::to_value(&bootstrap_config)
        .expect("serde json value should be converted to JsValue");
    let conf_object =
        Object::from_entries(&conf_map_js_value).expect("map value should be converted to object");
    let instance = init(conf_object.into())
        .await
        .expect("init function should be initialized with js map");

    let request = RequestUnsigned {
        principal: Some(
            EntityData::deserialize(json!({
                "cedar_entity_mapping": {
                    "entity_type": "Jans::TestPrincipal1",
                    "id": "1"
                },
                "is_ok": true
            }))
            .expect("EntityData should be deserialized correctly"),
        ),
        action: "Jans::Action::\"UpdateForTestPrincipals\"".to_string(),
        resource: EntityData::deserialize(json!({
            "cedar_entity_mapping": {
                "entity_type": "Jans::Issue",
                "id": "random_id"
            },
            "org_id": "some_long_id",
            "country": "US"
        }))
        .expect("ResourceData should be deserialized correctly"),
        context: json!({}),
        options: AuthorizeOptions::default(),
        custom_policies: None,
    };

    let result = instance
        .authorize(
            &serde_json::to_string(&request).expect("request should serialize to JSON"),
            None,
        )
        .await
        .expect("authorize should be executed successfully");
    assert!(result.decision, "decision should be Allow");

    let reasons = result.response.diagnostics().reason();
    assert!(
        !reasons.is_empty(),
        "allow decision should have a reason set"
    );

    let annotations = instance
        .annotations_map(reasons.clone())
        .expect("annotations_map should not throw");
    let redirect = Reflect::get(&annotations, &"redirect".into())
        .expect("annotations object should be readable");
    assert_eq!(redirect.as_string().as_deref(), Some("/upgrade"));
    let tier =
        Reflect::get(&annotations, &"tier".into()).expect("annotations object should be readable");
    assert_eq!(tier.as_string().as_deref(), Some("premium"));

    let redirects = instance.annotation_values(reasons.clone(), "redirect");
    assert_eq!(redirects, ["/upgrade"]);
    assert!(
        instance
            .annotation_values(reasons.clone(), "absent")
            .is_empty(),
        "unknown annotation key should yield no values"
    );

    let by_policy = instance
        .annotations_by_policy(reasons)
        .expect("annotations_by_policy should not throw");
    let policy_5 =
        Reflect::get(&by_policy, &"5".into()).expect("by-policy object should be readable");
    let redirect = Reflect::get(&policy_5, &"redirect".into())
        .expect("policy 5 annotations should be readable");
    assert_eq!(redirect.as_string().as_deref(), Some("/upgrade"));

    // Unknown policy IDs are silently skipped.
    let empty = instance
        .annotations_map(vec!["no_such_policy".to_string()])
        .expect("annotations_map should not throw");
    assert_eq!(Object::keys(&Object::from(empty)).length(), 0);
}

/// `principal = None` with an allow-all action (schema uses `entity Any;` +
/// `principal: [Any]`, policy 6 permits unconditionally). Partial evaluation
/// should resolve to Allow.
#[wasm_bindgen_test]
async fn test_authorize_unsigned_no_principal_public_action_allow() {
    let bootstrap_config = NO_ISSUERS_BOOTSTRAP_CONFIG.clone();
    let conf_map_js_value = serde_wasm_bindgen::to_value(&bootstrap_config)
        .expect("serde json value should be converted to JsValue");
    let conf_object =
        Object::from_entries(&conf_map_js_value).expect("map value should be converted to object");
    let instance = init(conf_object.into())
        .await
        .expect("init function should be initialized with js map");

    let request = RequestUnsigned {
        principal: None,
        action: "Jans::Action::\"OpenPublicIssue\"".to_string(),
        resource: EntityData::deserialize(json!({
            "cedar_entity_mapping": {
                "entity_type": "Jans::Issue",
                "id": "random_id"
            },
            "org_id": "some_long_id",
            "country": "US"
        }))
        .expect("ResourceData should be deserialized correctly"),
        context: json!({}),
        options: AuthorizeOptions::default(),
        custom_policies: None,
    };

    let result = instance
        .authorize(
            &serde_json::to_string(&request).expect("request should serialize to JSON"),
            None,
        )
        .await
        .expect("authorize should be executed successfully");

    assert!(
        result.decision,
        "decision should be Allow via partial evaluation"
    );
}

/// `principal = None` against a principal-dependent policy (policy 5 guards on
/// `principal.is_ok`). Request must fail closed (Deny) and the residual policy
/// id `"5"` must surface in `response.diagnostics().reason()`.
#[wasm_bindgen_test]
async fn test_authorize_unsigned_no_principal_principal_dependent_deny() {
    let bootstrap_config = NO_ISSUERS_BOOTSTRAP_CONFIG.clone();
    let conf_map_js_value = serde_wasm_bindgen::to_value(&bootstrap_config)
        .expect("serde json value should be converted to JsValue");
    let conf_object =
        Object::from_entries(&conf_map_js_value).expect("map value should be converted to object");
    let instance = init(conf_object.into())
        .await
        .expect("init function should be initialized with js map");

    let request = RequestUnsigned {
        principal: None,
        action: "Jans::Action::\"UpdateForTestPrincipals\"".to_string(),
        resource: EntityData::deserialize(json!({
            "cedar_entity_mapping": {
                "entity_type": "Jans::Issue",
                "id": "random_id"
            },
            "org_id": "some_long_id",
            "country": "US"
        }))
        .expect("ResourceData should be deserialized correctly"),
        context: json!({}),
        options: AuthorizeOptions::default(),
        custom_policies: None,
    };

    let result = instance
        .authorize(
            &serde_json::to_string(&request).expect("request should serialize to JSON"),
            None,
        )
        .await
        .expect("authorize should be executed successfully");

    assert!(
        !result.decision,
        "residual-dependent request must fail closed with Deny"
    );
    let reasons = result.response.diagnostics().reason();
    assert!(
        reasons.iter().any(|r| r == "5"),
        "residual policy id \"5\" should surface in diagnostics.reason(), got: {reasons:?}"
    );
}

#[wasm_bindgen_test]
async fn test_multi_issuer_authorize_single_token() {
    let bootstrap_config_json = MULTI_ISSUER_BOOTSTRAP_CONFIG.clone();
    let conf_map_js_value = serde_wasm_bindgen::to_value(&bootstrap_config_json)
        .expect("serde json value should be converted to JsValue");

    let conf_object =
        Object::from_entries(&conf_map_js_value).expect("map value should be converted to object");

    let instance = init(conf_object.into())
        .await
        .expect("init function should be initialized with js map");

    // Create single access token
    let access_token = generate_token_using_claims(json!({
        "sub": "boG8dfc5MKTn37o7gsdCeyqL8LpWQtgoO41m1KZwdq0",
        "code": "bf1934f6-3905-420a-8299-6b2e3ffddd6e",
        "iss": "https://test.jans.org",
        "token_type": "Bearer",
        "client_id": "5b4487c4-8db1-409d-a653-f907b8094039",
        "aud": "5b4487c4-8db1-409d-a653-f907b8094039",
        "acr": "basic",
        "x5t#S256": "",
        "scope": ["openid", "profile"],
        "org_id": "some_long_id",
        "auth_time": 1_724_830_746,
        "exp": 2_000_000_000,
        "iat": 1_724_832_259,
        "jti": "lxTmCVRFTxOjJgvEEpozMQ",
        "name": "Default Admin User",
        "status": {
            "status_list": {
                "idx": 201,
                "uri": "https://test.jans.org/jans-auth/restv1/status_list"
            }
        }
    }));

    let multi_issuer_request = AuthorizeMultiIssuerRequest {
        tokens: vec![TokenInput::new(
            "Jans::Access_Token".to_string(),
            access_token,
        )],
        resource: EntityData::deserialize(json!({
            "cedar_entity_mapping": {
                "entity_type": "Jans::Issue",
                "id": "random_id"
            },
            "org_id": "some_long_id",
            "country": "US"
        }))
        .expect("Resource should be deserialized correctly"),
        action: "Jans::Action::\"Update\"".to_string(),
        context: Some(json!({})),
        options: AuthorizeOptions::default(),
        custom_policies: None,
    };

    let request_str = serde_json::to_string(&multi_issuer_request)
        .expect("Multi-issuer request should serialize to JSON");

    let result = instance
        .authorize_multi_issuer(&request_str, None)
        .await
        .expect("authorize_multi_issuer request should be executed");

    assert!(
        result.decision,
        "Authorization should be ALLOW for single token"
    );
    assert!(
        !result.request_id.is_empty(),
        "request_id should be present"
    );
}

/// Test multiple tokens from different issuers (matches Rust `test_multiple_tokens_from_different_issuers`)
#[wasm_bindgen_test]
#[allow(clippy::too_many_lines, reason = "one end-to-end scenario")]
async fn test_multi_issuer_authorize_multiple_tokens() {
    let bootstrap_config_json = MULTI_ISSUER_BOOTSTRAP_CONFIG.clone();
    let conf_map_js_value = serde_wasm_bindgen::to_value(&bootstrap_config_json)
        .expect("serde json value should be converted to JsValue");

    let conf_object =
        Object::from_entries(&conf_map_js_value).expect("map value should be converted to object");

    let instance = init(conf_object.into())
        .await
        .expect("init function should be initialized with js map");

    let access_token = generate_token_using_claims(json!({
        "sub": "boG8dfc5MKTn37o7gsdCeyqL8LpWQtgoO41m1KZwdq0",
        "code": "bf1934f6-3905-420a-8299-6b2e3ffddd6e",
        "iss": "https://test.jans.org",
        "token_type": "Bearer",
        "client_id": "5b4487c4-8db1-409d-a653-f907b8094039",
        "aud": "5b4487c4-8db1-409d-a653-f907b8094039",
        "acr": "basic",
        "x5t#S256": "",
        "scope": ["openid", "profile"],
        "org_id": "some_long_id",
        "auth_time": 1_724_830_746,
        "exp": 2_000_000_000,
        "iat": 1_724_832_259,
        "jti": "lxTmCVRFTxOjJgvEEpozMQ",
        "name": "Default Admin User",
        "status": {
            "status_list": {
                "idx": 201,
                "uri": "https://test.jans.org/jans-auth/restv1/status_list"
            }
        }
    }));

    let id_token = generate_token_using_claims(json!({
        "acr": "basic",
        "amr": "10",
        "aud": ["5b4487c4-8db1-409d-a653-f907b8094039"],
        "exp": 2_000_000_000,
        "iat": 1_724_832_259,
        "sub": "boG8dfc5MKTn37o7gsdCeyqL8LpWQtgoO41m1KZwdq0",
        "iss": "https://test.jans.org",
        "jti": "sk3T40NYSYuk5saHZNpkZw",
        "nonce": "c3872af9-a0f5-4c3f-a1af-f9d0e8846e81",
        "sid": "6a7fe50a-d810-454d-be5d-549d29595a09",
        "jansOpenIDConnectVersion": "openidconnect-1.0",
        "c_hash": "pGoK6Y_RKcWHkUecM9uw6Q",
        "auth_time": 1_724_830_746,
        "grant": "authorization_code",
        "status": {
            "status_list": {
                "idx": 202,
                "uri": "https://test.jans.org/jans-auth/restv1/status_list"
            }
        },
        "role": "Admin"
    }));

    let userinfo_token = generate_token_using_claims(json!({
        "country": "US",
        "email": "user@example.com",
        "username": "UserNameExample",
        "sub": "boG8dfc5MKTn37o7gsdCeyqL8LpWQtgoO41m1KZwdq0",
        "iss": "https://test.jans.org",
        "given_name": "Admin",
        "middle_name": "Admin",
        "inum": "8d1cde6a-1447-4766-b3c8-16663e13b458",
        "aud": "5b4487c4-8db1-409d-a653-f907b8094039",
        "updated_at": 1_724_778_591,
        "name": "Default Admin User",
        "nickname": "Admin",
        "family_name": "User",
        "jti": "faiYvaYIT0cDAT7Fow0pQw",
        "jansAdminUIRole": ["api-admin"],
        "exp": 2_000_000_000
    }));

    let multi_issuer_request = AuthorizeMultiIssuerRequest {
        tokens: vec![
            TokenInput::new("Jans::Access_Token".to_string(), access_token),
            TokenInput::new("Jans::Id_Token".to_string(), id_token),
            TokenInput::new("Jans::Userinfo_Token".to_string(), userinfo_token),
        ],
        resource: EntityData::deserialize(json!({
            "cedar_entity_mapping": {
                "entity_type": "Jans::Issue",
                "id": "random_id"
            },
            "org_id": "some_long_id",
            "country": "US"
        }))
        .expect("Resource should be deserialized correctly"),
        action: "Jans::Action::\"Update\"".to_string(),
        context: Some(json!({})),
        options: AuthorizeOptions::default(),
        custom_policies: None,
    };

    let request_str = serde_json::to_string(&multi_issuer_request)
        .expect("Multi-issuer request should serialize to JSON");

    let result = instance
        .authorize_multi_issuer(&request_str, None)
        .await
        .expect("authorize_multi_issuer request should be executed");

    assert!(
        result.decision,
        "Authorization should be ALLOW for multi-token request"
    );
    assert!(
        !result.request_id.is_empty(),
        "request_id should be present"
    );
}

/// Test validation - graceful degradation when invalid token is present
/// (matches Rust `test_validation_graceful_degradation_invalid_token`)
#[wasm_bindgen_test]
async fn test_multi_issuer_authorize_validation_graceful_degradation_invalid_token() {
    let bootstrap_config_json = MULTI_ISSUER_BOOTSTRAP_CONFIG.clone();
    let conf_map_js_value = serde_wasm_bindgen::to_value(&bootstrap_config_json)
        .expect("serde json value should be converted to JsValue");

    let conf_object =
        Object::from_entries(&conf_map_js_value).expect("map value should be converted to object");

    let instance = init(conf_object.into())
        .await
        .expect("init function should be initialized with js map");

    let valid_token = generate_token_using_claims(json!({
        "sub": "boG8dfc5MKTn37o7gsdCeyqL8LpWQtgoO41m1KZwdq0",
        "code": "bf1934f6-3905-420a-8299-6b2e3ffddd6e",
        "iss": "https://test.jans.org",
        "token_type": "Bearer",
        "client_id": "5b4487c4-8db1-409d-a653-f907b8094039",
        "aud": "5b4487c4-8db1-409d-a653-f907b8094039",
        "acr": "basic",
        "x5t#S256": "",
        "scope": ["openid", "profile"],
        "org_id": "some_long_id",
        "auth_time": 1_724_830_746,
        "exp": 2_000_000_000,
        "iat": 1_724_832_259,
        "jti": "lxTmCVRFTxOjJgvEEpozMQ",
        "name": "Default Admin User",
        "status": {
            "status_list": {
                "idx": 201,
                "uri": "https://test.jans.org/jans-auth/restv1/status_list"
            }
        }
    }));

    // Create request with both valid and invalid tokens
    let multi_issuer_request = AuthorizeMultiIssuerRequest {
        tokens: vec![
            TokenInput::new("Jans::Access_Token".to_string(), valid_token),
            TokenInput::new("Invalid::Token".to_string(), "not-a-valid-jwt".to_string()),
        ],
        resource: EntityData::deserialize(json!({
            "cedar_entity_mapping": {
                "entity_type": "Jans::Issue",
                "id": "random_id"
            },
            "org_id": "some_long_id",
            "country": "US"
        }))
        .expect("Resource should be deserialized correctly"),
        action: "Jans::Action::\"Update\"".to_string(),
        context: Some(json!({})),
        options: AuthorizeOptions::default(),
        custom_policies: None,
    };

    let request_str = serde_json::to_string(&multi_issuer_request)
        .expect("Multi-issuer request should serialize to JSON");

    // Graceful degradation: invalid tokens are ignored, valid tokens are processed
    let result = instance
        .authorize_multi_issuer(&request_str, None)
        .await
        .expect("Should succeed gracefully when some tokens are invalid");

    assert!(
        result.decision,
        "Should be ALLOW - valid token has required attributes despite invalid token"
    );
    assert!(
        !result.request_id.is_empty(),
        "request_id should be present"
    );
}

/// `droppedTokens()` exposes typed getters backed by the core values, and
/// `JSON.stringify` yields the same object as the core JSON form.
#[wasm_bindgen_test]
async fn test_multi_issuer_dropped_tokens_expose_core_values() {
    let bootstrap_config_json = MULTI_ISSUER_BOOTSTRAP_CONFIG.clone();
    let conf_map_js_value = serde_wasm_bindgen::to_value(&bootstrap_config_json)
        .expect("serde json value should be converted to JsValue");
    let conf_object =
        Object::from_entries(&conf_map_js_value).expect("map value should be converted to object");
    let instance = init(conf_object.into())
        .await
        .expect("init function should be initialized with js map");

    let valid_token = generate_token_using_claims(json!({
        "sub": "boG8dfc5MKTn37o7gsdCeyqL8LpWQtgoO41m1KZwdq0",
        "code": "bf1934f6-3905-420a-8299-6b2e3ffddd6e",
        "iss": "https://test.jans.org",
        "token_type": "Bearer",
        "client_id": "5b4487c4-8db1-409d-a653-f907b8094039",
        "aud": "5b4487c4-8db1-409d-a653-f907b8094039",
        "acr": "basic",
        "x5t#S256": "",
        "scope": ["openid", "profile"],
        "org_id": "some_long_id",
        "auth_time": 1_724_830_746,
        "exp": 2_000_000_000,
        "iat": 1_724_832_259,
        "jti": "lxTmCVRFTxOjJgvEEpozMQ",
        "name": "Default Admin User",
        "status": {
            "status_list": {
                "idx": 201,
                "uri": "https://test.jans.org/jans-auth/restv1/status_list"
            }
        }
    }));

    let multi_issuer_request = AuthorizeMultiIssuerRequest::new_with_fields(
        vec![
            TokenInput::new("Jans::Access_Token".to_string(), valid_token),
            TokenInput::new("Invalid::Token".to_string(), "not-a-valid-jwt".to_string()),
        ],
        EntityData::deserialize(json!({
            "cedar_entity_mapping": {
                "entity_type": "Jans::Issue",
                "id": "random_id"
            },
            "org_id": "some_long_id",
            "country": "US"
        }))
        .expect("Resource should be deserialized correctly"),
        "Jans::Action::\"Update\"".to_string(),
        Some(json!({})),
    );
    let request_str = serde_json::to_string(&multi_issuer_request)
        .expect("Multi-issuer request should serialize to JSON");
    let result = instance
        .authorize_multi_issuer(&request_str, None)
        .await
        .expect("Should succeed gracefully when some tokens are invalid");

    let dropped = result.dropped_tokens();
    assert_eq!(dropped.len(), 1, "one invalid token should be dropped");
    let first = &dropped[0];
    assert_eq!(
        first.mapping(),
        "Invalid::Token",
        "mapping of the dropped input"
    );
    assert_eq!(first.index(), 1, "index of the dropped input");

    let reason = first.reason();
    assert_eq!(
        reason.kind(),
        "jwt_validation_failed",
        "dropped invalid mapping should report jwt_validation_failed"
    );
    assert_eq!(
        reason.detail(),
        None,
        "detail is undefined for unit reasons"
    );
    assert_eq!(
        reason.message(),
        "JWT validation failed",
        "message is the claim-free Display text"
    );

    // `toJSON` makes `JSON.stringify` produce the core JSON form instead of `{}`.
    let json_str: String =
        wasm_bindgen_futures::js_sys::JSON::stringify(&JsValue::from(first.clone()))
            .expect("JSON.stringify(droppedToken) should succeed")
            .into();
    let json: serde_json::Value =
        serde_json::from_str(&json_str).expect("stringified dropped token is valid JSON");
    assert_eq!(
        json,
        json!({
            "mapping": "Invalid::Token",
            "index": 1,
            "reason": {
                "kind": "jwt_validation_failed",
                "message": "JWT validation failed"
            }
        }),
        "JSON.stringify(droppedToken) must match the core JSON form"
    );
}

/// Test validation - empty token array (matches Rust `test_validation_empty_token_array`)
#[wasm_bindgen_test]
async fn test_multi_issuer_authorize_validation_empty_token_array() {
    let bootstrap_config_json = MULTI_ISSUER_BOOTSTRAP_CONFIG.clone();
    let conf_map_js_value = serde_wasm_bindgen::to_value(&bootstrap_config_json)
        .expect("serde json value should be converted to JsValue");

    let conf_object =
        Object::from_entries(&conf_map_js_value).expect("map value should be converted to object");

    let instance = init(conf_object.into())
        .await
        .expect("init function should be initialized with js map");

    // Create request with empty tokens
    let multi_issuer_request = AuthorizeMultiIssuerRequest {
        tokens: vec![],
        resource: EntityData::deserialize(json!({
            "cedar_entity_mapping": {
                "entity_type": "Jans::Issue",
                "id": "random_id"
            },
            "org_id": "some_long_id",
            "country": "US"
        }))
        .expect("Resource should be deserialized correctly"),
        action: "Jans::Action::\"Update\"".to_string(),
        context: Some(json!({})),
        options: AuthorizeOptions::default(),
        custom_policies: None,
    };

    let request_str = serde_json::to_string(&multi_issuer_request)
        .expect("Multi-issuer request should serialize to JSON");

    // This should fail due to empty tokens
    let result = instance.authorize_multi_issuer(&request_str, None).await;
    assert!(result.is_err(), "Should fail with empty token array");
}

/// Test Data API - push and get operations
#[wasm_bindgen_test]
async fn test_data_api_push_and_get() {
    let bootstrap_config_json = BOOTSTRAP_CONFIG.clone();
    let conf_map_js_value = serde_wasm_bindgen::to_value(&bootstrap_config_json)
        .expect("serde json value should be converted to JsValue");

    let conf_object =
        Object::from_entries(&conf_map_js_value).expect("map value should be converted to object");

    let instance = init(conf_object.into())
        .await
        .expect("init function should be initialized with js map");

    // Push data without TTL
    let value1 = serde_wasm_bindgen::to_value(&json!("value1"))
        .expect("value should be converted to JsValue");
    instance
        .push_data_ctx("key1", value1, None)
        .expect("push_data_ctx should succeed");

    let result1 = instance
        .get_data_ctx("key1")
        .expect("get_data_ctx should succeed");
    assert_ne!(result1, JsValue::NULL, "result should not be null");
    let result_str: String =
        serde_wasm_bindgen::from_value(result1).expect("result should be deserializable to string");
    assert_eq!(
        result_str, "value1",
        "retrieved value should match pushed value"
    );

    // Push data with TTL
    let value2 = serde_wasm_bindgen::to_value(&json!({"nested": "data"}))
        .expect("value should be converted to JsValue");
    instance
        .push_data_ctx("key2", value2, Some(60))
        .expect("push_data_ctx with TTL should succeed");

    let result2 = instance
        .get_data_ctx("key2")
        .expect("get_data_ctx should succeed");
    assert_ne!(result2, JsValue::NULL, "result should not be null");
    let result_obj: serde_json::Value =
        serde_wasm_bindgen::from_value(result2).expect("result should be deserializable to object");
    assert_eq!(
        result_obj,
        json!({"nested": "data"}),
        "retrieved value should match pushed value"
    );

    // Push array
    let value3 = serde_wasm_bindgen::to_value(&json!([1, 2, 3]))
        .expect("value should be converted to JsValue");
    instance
        .push_data_ctx("key3", value3, None)
        .expect("push_data_ctx should succeed");

    let result3 = instance
        .get_data_ctx("key3")
        .expect("get_data_ctx should succeed");
    assert_ne!(result3, JsValue::NULL, "result should not be null");
    let result_array: serde_json::Value =
        serde_wasm_bindgen::from_value(result3).expect("result should be deserializable to array");
    assert_eq!(
        result_array,
        json!([1, 2, 3]),
        "retrieved value should match pushed value"
    );
}

/// Test Data API - get data entry with metadata
#[wasm_bindgen_test]
async fn test_data_api_get_data_entry_ctx() {
    let bootstrap_config_json = BOOTSTRAP_CONFIG.clone();
    let conf_map_js_value = serde_wasm_bindgen::to_value(&bootstrap_config_json)
        .expect("serde json value should be converted to JsValue");

    let conf_object =
        Object::from_entries(&conf_map_js_value).expect("map value should be converted to object");

    let instance = init(conf_object.into())
        .await
        .expect("init function should be initialized with js map");

    let value = serde_wasm_bindgen::to_value(&json!({"foo": "bar"}))
        .expect("value should be converted to JsValue");
    instance
        .push_data_ctx("test_key", value, None)
        .expect("push_data_ctx should succeed");

    let entry_opt = instance
        .get_data_entry_ctx("test_key")
        .expect("get_data_entry_ctx should succeed");
    assert!(entry_opt.is_some(), "entry should not be null");
    let entry = entry_opt.unwrap();

    // Verify entry has expected fields
    assert_eq!(entry.key, "test_key", "entry key should match");
    // After one get_data_entry_ctx call, access_count should be 1
    assert_eq!(
        entry.access_count, 1,
        "access_count should be 1 after one access"
    );
}

/// Test Data API - remove data
#[wasm_bindgen_test]
async fn test_data_api_remove_data_ctx() {
    let bootstrap_config_json = BOOTSTRAP_CONFIG.clone();
    let conf_map_js_value = serde_wasm_bindgen::to_value(&bootstrap_config_json)
        .expect("serde json value should be converted to JsValue");

    let conf_object =
        Object::from_entries(&conf_map_js_value).expect("map value should be converted to object");

    let instance = init(conf_object.into())
        .await
        .expect("init function should be initialized with js map");

    let value =
        serde_wasm_bindgen::to_value(&json!("data")).expect("value should be converted to JsValue");
    instance
        .push_data_ctx("to_remove", value, None)
        .expect("push_data_ctx should succeed");

    let result = instance
        .get_data_ctx("to_remove")
        .expect("get_data_ctx should succeed");
    assert_ne!(result, JsValue::NULL, "data should exist before removal");

    let removed = instance
        .remove_data_ctx("to_remove")
        .expect("remove_data_ctx should succeed");
    assert!(
        removed,
        "remove_data_ctx should return true for existing key"
    );

    let result_after = instance
        .get_data_ctx("to_remove")
        .expect("get_data_ctx should succeed");
    assert_eq!(
        result_after,
        JsValue::NULL,
        "data should be null after removal"
    );

    // Try removing non-existent key
    let removed_nonexistent = instance
        .remove_data_ctx("non_existent")
        .expect("remove_data_ctx should succeed");
    assert!(
        !removed_nonexistent,
        "remove_data_ctx should return false for non-existent key"
    );
}

/// Test Data API - clear all data
#[wasm_bindgen_test]
async fn test_data_api_clear_data_ctx() {
    let bootstrap_config_json = BOOTSTRAP_CONFIG.clone();
    let conf_map_js_value = serde_wasm_bindgen::to_value(&bootstrap_config_json)
        .expect("serde json value should be converted to JsValue");

    let conf_object =
        Object::from_entries(&conf_map_js_value).expect("map value should be converted to object");

    let instance = init(conf_object.into())
        .await
        .expect("init function should be initialized with js map");

    let value1 = serde_wasm_bindgen::to_value(&json!("value1"))
        .expect("value should be converted to JsValue");
    let value2 = serde_wasm_bindgen::to_value(&json!("value2"))
        .expect("value should be converted to JsValue");
    let value3 = serde_wasm_bindgen::to_value(&json!("value3"))
        .expect("value should be converted to JsValue");

    instance
        .push_data_ctx("key1", value1, None)
        .expect("push_data_ctx should succeed");
    instance
        .push_data_ctx("key2", value2, None)
        .expect("push_data_ctx should succeed");
    instance
        .push_data_ctx("key3", value3, None)
        .expect("push_data_ctx should succeed");

    assert_ne!(
        instance
            .get_data_ctx("key1")
            .expect("get_data_ctx should succeed"),
        JsValue::NULL,
        "key1 should exist"
    );
    assert_ne!(
        instance
            .get_data_ctx("key2")
            .expect("get_data_ctx should succeed"),
        JsValue::NULL,
        "key2 should exist"
    );
    assert_ne!(
        instance
            .get_data_ctx("key3")
            .expect("get_data_ctx should succeed"),
        JsValue::NULL,
        "key3 should exist"
    );

    instance
        .clear_data_ctx()
        .expect("clear_data_ctx should succeed");

    assert_eq!(
        instance
            .get_data_ctx("key1")
            .expect("get_data_ctx should succeed"),
        JsValue::NULL,
        "key1 should be null after clear"
    );
    assert_eq!(
        instance
            .get_data_ctx("key2")
            .expect("get_data_ctx should succeed"),
        JsValue::NULL,
        "key2 should be null after clear"
    );
    assert_eq!(
        instance
            .get_data_ctx("key3")
            .expect("get_data_ctx should succeed"),
        JsValue::NULL,
        "key3 should be null after clear"
    );
}

/// Test Data API - list all data entries
#[wasm_bindgen_test]
async fn test_data_api_list_data_ctx() {
    let bootstrap_config_json = BOOTSTRAP_CONFIG.clone();
    let conf_map_js_value = serde_wasm_bindgen::to_value(&bootstrap_config_json)
        .expect("serde json value should be converted to JsValue");

    let conf_object =
        Object::from_entries(&conf_map_js_value).expect("map value should be converted to object");

    let instance = init(conf_object.into())
        .await
        .expect("init function should be initialized with js map");

    let value1 = serde_wasm_bindgen::to_value(&json!("value1"))
        .expect("value should be converted to JsValue");
    let value2 = serde_wasm_bindgen::to_value(&json!({"nested": "data"}))
        .expect("value should be converted to JsValue");
    let value3 = serde_wasm_bindgen::to_value(&json!([1, 2, 3]))
        .expect("value should be converted to JsValue");

    instance
        .push_data_ctx("key1", value1, None)
        .expect("push_data_ctx should succeed");
    instance
        .push_data_ctx("key2", value2, None)
        .expect("push_data_ctx should succeed");
    instance
        .push_data_ctx("key3", value3, None)
        .expect("push_data_ctx should succeed");

    let entries = instance
        .list_data_ctx()
        .expect("list_data_ctx should succeed");
    assert_eq!(entries.length(), 3, "should have 3 entries");

    // Collect keys from entries
    let mut keys = Vec::new();
    for i in 0..entries.length() {
        let entry_js = entries.get(i);
        let key = Reflect::get(&entry_js, &"key".into())
            .expect("entry should have key field")
            .as_string()
            .expect("key should be a string");
        keys.push(key);
    }

    assert!(
        keys.contains(&"key1".to_string()),
        "entries should contain key1"
    );
    assert!(
        keys.contains(&"key2".to_string()),
        "entries should contain key2"
    );
    assert!(
        keys.contains(&"key3".to_string()),
        "entries should contain key3"
    );
}

/// Test Data API - get statistics
#[wasm_bindgen_test]
async fn test_data_api_get_stats_ctx() {
    let bootstrap_config_json = BOOTSTRAP_CONFIG.clone();
    let conf_map_js_value = serde_wasm_bindgen::to_value(&bootstrap_config_json)
        .expect("serde json value should be converted to JsValue");

    let conf_object =
        Object::from_entries(&conf_map_js_value).expect("map value should be converted to object");

    let instance = init(conf_object.into())
        .await
        .expect("init function should be initialized with js map");

    let stats = instance
        .get_stats_ctx()
        .expect("get_stats_ctx should succeed");
    assert_eq!(stats.entry_count, 0, "initial entry count should be 0");

    let value1 = serde_wasm_bindgen::to_value(&json!("value1"))
        .expect("value should be converted to JsValue");
    let value2 = serde_wasm_bindgen::to_value(&json!("value2"))
        .expect("value should be converted to JsValue");

    instance
        .push_data_ctx("key1", value1, None)
        .expect("push_data_ctx should succeed");
    instance
        .push_data_ctx("key2", value2, None)
        .expect("push_data_ctx should succeed");

    let stats_after = instance
        .get_stats_ctx()
        .expect("get_stats_ctx should succeed");
    assert_eq!(
        stats_after.entry_count, 2,
        "entry count should be 2 after pushing data"
    );
    // total_size_bytes should be greater than 0 after pushing data
    assert!(
        stats_after.total_size_bytes > 0,
        "total_size_bytes should be greater than 0 after pushing data"
    );
}

/// Test Data API - invalid key error
#[wasm_bindgen_test]
async fn test_data_api_invalid_key() {
    let bootstrap_config_json = BOOTSTRAP_CONFIG.clone();
    let conf_map_js_value = serde_wasm_bindgen::to_value(&bootstrap_config_json)
        .expect("serde json value should be converted to JsValue");

    let conf_object =
        Object::from_entries(&conf_map_js_value).expect("map value should be converted to object");

    let instance = init(conf_object.into())
        .await
        .expect("init function should be initialized with js map");

    let value = serde_wasm_bindgen::to_value(&json!("value"))
        .expect("value should be converted to JsValue");
    let result = instance.push_data_ctx("", value, None);
    assert!(result.is_err(), "push_data_ctx with empty key should fail");
}

#[wasm_bindgen_test]
async fn test_trusted_issuer_loading_info_defaults() {
    let bootstrap_config_json = BOOTSTRAP_CONFIG.clone();
    let conf_map_js_value = serde_wasm_bindgen::to_value(&bootstrap_config_json)
        .expect("serde json value should be converted to JsValue");
    let conf_object =
        Object::from_entries(&conf_map_js_value).expect("map value should be converted to object");
    let instance = init(conf_object.into())
        .await
        .expect("init function should be initialized with js map");

    assert!(
        !instance.is_trusted_issuer_loaded_by_name("missing_issuer"),
        "unknown issuer id should not be loaded"
    );
    assert!(
        !instance.is_trusted_issuer_loaded_by_iss("https://missing.example.org"),
        "unknown issuer iss should not be loaded"
    );

    let total = instance.total_issuers();
    let loaded = instance.loaded_trusted_issuers_count();
    assert!(
        loaded <= total,
        "loaded count {loaded} should not exceed total {total}"
    );

    let loaded_ids = instance.loaded_trusted_issuer_ids();
    assert_eq!(
        loaded_ids.length() as usize,
        loaded,
        "loaded ids length should match loaded_trusted_issuers_count"
    );
    for i in 0..loaded_ids.length() {
        let id = loaded_ids
            .get(i)
            .as_string()
            .expect("loaded trusted issuer id should be a string");
        assert!(
            instance.is_trusted_issuer_loaded_by_name(&id),
            "loaded id {id:?} should satisfy is_trusted_issuer_loaded_by_name"
        );
    }
}

#[wasm_bindgen_test]
async fn test_policy_store_id_defaults() {
    let bootstrap_config_json = BOOTSTRAP_CONFIG.clone();
    let conf_map_js_value = serde_wasm_bindgen::to_value(&bootstrap_config_json)
        .expect("serde json value should be converted to JsValue");
    let conf_object =
        Object::from_entries(&conf_map_js_value).expect("map value should be converted to object");
    let instance = init(conf_object.into())
        .await
        .expect("init function should be initialized with js map");

    assert_eq!(
        instance.policy_store_id(),
        Some("gICAgcHJpbmNpcGFsIGlz".to_string()),
        "legacy store should report policy_stores map key"
    );
}

/// Test that function `spawn_task` works as expected
#[wasm_bindgen_test]
async fn test_spawn_task() {
    let handle = cedarling::bindings::spawn_task(async { 42 });
    let result = handle.await_result().await;
    assert_eq!(result, 42);
}

/// Batch unsigned authorize: N=3 items where item[1] has a malformed action
/// UID (synthesizes fail-closed `Deny`) and items 0 and 2 allow. Verifies
/// per-position ordering — same input positions produce distinguishable
/// decisions — plus `batch_id` presence.
#[wasm_bindgen_test]
async fn test_authorize_unsigned_batch_allow_ordered() {
    let bootstrap_config = NO_ISSUERS_BOOTSTRAP_CONFIG.clone();
    let conf_map_js_value = serde_wasm_bindgen::to_value(&bootstrap_config)
        .expect("serde json value should be converted to JsValue");
    let conf_object =
        Object::from_entries(&conf_map_js_value).expect("map value should be converted to object");
    let instance = init(conf_object.into())
        .await
        .expect("init function should be initialized with js map");

    let principal = EntityData::deserialize(json!({
        "cedar_entity_mapping": { "entity_type": "Jans::TestPrincipal1", "id": "1" },
        "is_ok": true,
    }))
    .expect("principal EntityData should build");
    let ok_action = "Jans::Action::\"UpdateForTestPrincipals\"".to_string();
    let bad_action = "this is not a valid uid".to_string();
    let make_resource = |id: &str| {
        EntityData::deserialize(json!({
            "cedar_entity_mapping": { "entity_type": "Jans::Issue", "id": id },
            "org_id": "some_long_id",
            "country": "US",
        }))
        .expect("resource EntityData should build")
    };
    let items = vec![
        BatchItem {
            resource: make_resource("ok-0"),
            action: ok_action.clone(),
            context: json!({}),
        },
        BatchItem {
            resource: make_resource("bad-1"),
            action: bad_action,
            context: json!({}),
        },
        BatchItem {
            resource: make_resource("ok-2"),
            action: ok_action,
            context: json!({}),
        },
    ];
    let batch_request = BatchAuthorizeUnsignedRequest::new(Some(principal), items);
    let js_request =
        serde_json::to_string(&batch_request).expect("batch request should serialize to JSON");

    let response = instance
        .authorize_batch(&js_request, None)
        .await
        .expect("authorize_batch should succeed");

    let results = response.results();
    assert_eq!(results.len(), 3, "N=3 items produce N=3 results");
    assert!(results[0].is_ok(), "item 0 must be Ok");
    assert!(
        results[0].unwrap().expect("item 0 Ok").decision,
        "item 0 must allow"
    );
    assert!(
        !results[1].is_ok(),
        "item 1 with bad action must surface as Err"
    );
    let err = results[1]
        .error()
        .expect("item 1 must carry BatchItemError");
    assert_eq!(
        err.category(),
        "action_parse",
        "error category must be action_parse for invalid action"
    );
    assert_eq!(
        err.item_index(),
        1,
        "error index must match malformed batch item position"
    );
    assert!(results[2].is_ok(), "item 2 must be Ok");
    assert!(
        results[2].unwrap().expect("item 2 Ok").decision,
        "item 2 must allow"
    );
    assert!(!response.batch_id().is_empty(), "batch_id must be set");
}

/// Batch unsigned: empty items rejected at validate-time.
#[wasm_bindgen_test]
async fn test_authorize_unsigned_batch_empty_items_rejected() {
    let bootstrap_config = NO_ISSUERS_BOOTSTRAP_CONFIG.clone();
    let conf_map_js_value = serde_wasm_bindgen::to_value(&bootstrap_config)
        .expect("serde json value should be converted to JsValue");
    let conf_object =
        Object::from_entries(&conf_map_js_value).expect("map value should be converted to object");
    let instance = init(conf_object.into())
        .await
        .expect("init function should be initialized with js map");

    let principal = EntityData::deserialize(json!({
        "cedar_entity_mapping": { "entity_type": "Jans::TestPrincipal1", "id": "1" },
        "is_ok": true,
    }))
    .expect("principal EntityData should build");
    let batch_request = BatchAuthorizeUnsignedRequest::new(Some(principal), Vec::new());
    let js_request =
        serde_json::to_string(&batch_request).expect("batch request should serialize to JSON");
    let err = instance
        .authorize_batch(&js_request, None)
        .await
        .expect_err("empty items must be rejected at validate-time");
    let msg = format!("{err:?}");
    assert!(
        msg.to_lowercase().contains("empty"),
        "error should mention empty items, got: {msg}"
    );
}

/// Batch multi-issuer authorize: N=3 items with a single access token; item[1]
/// carries a malformed action UID so it must fail-close to Deny while items 0
/// and 2 marshal through cleanly. Verifies per-item ordering across the WASM
/// boundary.
#[wasm_bindgen_test]
#[allow(clippy::too_many_lines, reason = "one end-to-end scenario")]
async fn test_authorize_multi_issuer_batch_ordered() {
    let bootstrap_config_json = MULTI_ISSUER_BOOTSTRAP_CONFIG.clone();
    let conf_map_js_value = serde_wasm_bindgen::to_value(&bootstrap_config_json)
        .expect("serde json value should be converted to JsValue");
    let conf_object =
        Object::from_entries(&conf_map_js_value).expect("map value should be converted to object");
    let instance = init(conf_object.into())
        .await
        .expect("init function should be initialized with js map");

    let access_token = generate_token_using_claims(json!({
        "sub": "boG8dfc5MKTn37o7gsdCeyqL8LpWQtgoO41m1KZwdq0",
        "code": "bf1934f6-3905-420a-8299-6b2e3ffddd6e",
        "iss": "https://test.jans.org",
        "token_type": "Bearer",
        "client_id": "5b4487c4-8db1-409d-a653-f907b8094039",
        "aud": "5b4487c4-8db1-409d-a653-f907b8094039",
        "acr": "basic",
        "x5t#S256": "",
        "scope": ["openid", "profile"],
        "org_id": "some_long_id",
        "auth_time": 1_724_830_746,
        "exp": 2_000_000_000,
        "iat": 1_724_832_259,
        "jti": "lxTmCVRFTxOjJgvEEpozMQ",
        "name": "Default Admin User",
        "status": {
            "status_list": {
                "idx": 201,
                "uri": "https://test.jans.org/jans-auth/restv1/status_list"
            }
        }
    }));

    let make_resource = |id: &str| {
        EntityData::deserialize(json!({
            "cedar_entity_mapping": { "entity_type": "Jans::Issue", "id": id },
            "org_id": "some_long_id",
            "country": "US",
        }))
        .expect("resource EntityData should build")
    };
    let ok_action = "Jans::Action::\"Update\"".to_string();
    let bad_action = "this is not a valid uid".to_string();
    // Mixed items: 0=valid, 1=malformed action (Err(BatchItemError) with action_parse category), 2=valid.
    // Verifies results[i] maps to items[i] by producing distinguishable
    // decisions instead of a uniform result set.
    let batch_request = BatchAuthorizeMultiIssuerRequest::new(
        vec![TokenInput::new(
            "Jans::Access_Token".to_string(),
            access_token,
        )],
        vec![
            BatchItem {
                resource: make_resource("ok-0"),
                action: ok_action.clone(),
                context: json!({}),
            },
            BatchItem {
                resource: make_resource("bad-1"),
                action: bad_action,
                context: json!({}),
            },
            BatchItem {
                resource: make_resource("ok-2"),
                action: ok_action,
                context: json!({}),
            },
        ],
    );
    let js_request =
        serde_json::to_string(&batch_request).expect("batch request should serialize to JSON");

    let response = instance
        .authorize_multi_issuer_batch(&js_request, None)
        .await
        .expect("authorize_multi_issuer_batch should succeed");

    let results = response.results();
    assert_eq!(results.len(), 3, "N=3 items produce N=3 results");
    assert!(results[0].is_ok(), "item 0 must be Ok");
    assert!(
        results[0].unwrap().expect("item 0 Ok").decision,
        "item 0 must allow"
    );
    assert!(
        !results[1].is_ok(),
        "item 1 with bad action must surface as Err"
    );
    let err = results[1]
        .error()
        .expect("item 1 must carry BatchItemError");
    assert_eq!(
        err.category(),
        "action_parse",
        "error category must be action_parse for invalid action"
    );
    assert_eq!(
        err.item_index(),
        1,
        "error index must match malformed batch item position"
    );
    assert!(results[2].is_ok(), "item 2 must be Ok");
    assert!(
        results[2].unwrap().expect("item 2 Ok").decision,
        "item 2 must allow"
    );
    assert!(!response.batch_id().is_empty(), "batch_id must be set");
}

/// `drain_metrics` must fail when `CEDARLING_METRICS_COLLECTION` is disabled.
#[wasm_bindgen_test]
async fn test_drain_metrics_disabled_returns_error() {
    let bootstrap_config_json = BOOTSTRAP_CONFIG.clone();
    let conf_map_js_value = serde_wasm_bindgen::to_value(&bootstrap_config_json)
        .expect("serde json value should be converted to JsValue");
    let conf_object =
        Object::from_entries(&conf_map_js_value).expect("map value should be converted to object");

    let instance = init(conf_object.into())
        .await
        .expect("init function should be initialized");

    let err = instance
        .drain_metrics()
        .expect_err("drain_metrics must fail when metrics collection is disabled");
    assert!(
        err.to_string().contains("metrics collection is disabled"),
        "error message must mention disabled collection, got: {err}"
    );
}

/// `drain_metrics` must return a snapshot when `CEDARLING_METRICS_COLLECTION`
/// is enabled, count a subsequent authorization, and reset on the next drain.
#[wasm_bindgen_test]
async fn test_drain_metrics_local_mode_snapshot_and_reset() {
    let mut bootstrap_config_json = BOOTSTRAP_CONFIG.clone();
    bootstrap_config_json["CEDARLING_METRICS_COLLECTION"] = json!("enabled");
    let conf_map_js_value = serde_wasm_bindgen::to_value(&bootstrap_config_json)
        .expect("serde json value should be converted to JsValue");
    let conf_object =
        Object::from_entries(&conf_map_js_value).expect("map value should be converted to object");

    let instance = init(conf_object.into())
        .await
        .expect("init function should be initialized");

    let snapshot = instance
        .drain_metrics()
        .expect("drain_metrics should succeed when metrics collection is enabled");
    assert!(
        snapshot
            .operational_stats
            .has(&"instance.policy_count".into()),
        "operational stats must include the policy count gauge"
    );

    let request = RequestUnsigned {
        principal: Some(
            EntityData::deserialize(json!({
                "cedar_entity_mapping": {
                    "entity_type": "Jans::User",
                    "id": "qzxn1Scrb9lWtGxVedMCky-Ql_ILspZaQA6fyuYktw0"
                },
                "sub": "qzxn1Scrb9lWtGxVedMCky-Ql_ILspZaQA6fyuYktw0"
            }))
            .expect("principal EntityData should be deserialized correctly"),
        ),
        context: json!({
            "current_time": 1_735_349_685,
            "device_health": ["Healthy"],
            "fraud_indicators": ["Allowed"],
            "geolocation": ["America"],
            "network": "127.0.0.1",
            "network_type": "Local",
            "operating_system": "Linux",
            "user_agent": "Linux"
        }),
        action: "Jans::Action::\"Read\"".to_string(),
        resource: EntityData::deserialize(json!({
            "cedar_entity_mapping": {
                "entity_type": "Jans::Application",
                "id": "some_id"
            },
            "app_id": "application_id",
            "name": "Some Application",
            "url": {
                "host": "jans.test",
                "path": "/protected-endpoint",
                "protocol": "http"
            }
        }))
        .expect("resource EntityData should be deserialized correctly"),
        options: AuthorizeOptions::default(),
        custom_policies: None,
    };
    let request_str =
        serde_json::to_string(&request).expect("RequestUnsigned should serialize to JSON");
    let result = instance
        .authorize(&request_str, None)
        .await
        .expect("authorize request should be executed");
    assert!(result.decision, "decision should be allowed");

    let snapshot_after = instance
        .drain_metrics()
        .expect("drain_metrics should succeed after authorization");
    assert_eq!(
        snapshot_after
            .operational_stats
            .get(&"authz.requests_total".into())
            .as_f64(),
        Some(1.0),
        "the authorized request must be counted in the drained interval"
    );

    let snapshot_reset = instance
        .drain_metrics()
        .expect("drain_metrics should succeed after reset");
    assert_eq!(
        snapshot_reset
            .operational_stats
            .get(&"authz.requests_total".into())
            .as_f64(),
        Some(0.0),
        "counters must reset to a fresh zeroed window after a snapshot"
    );
}

/// `MetricsSnapshot::json_string` must emit the three metric maps as plain
/// objects plus a numeric `interval_secs`.
#[wasm_bindgen_test]
async fn test_metrics_snapshot_json_string() {
    let mut bootstrap_config_json = BOOTSTRAP_CONFIG.clone();
    bootstrap_config_json["CEDARLING_METRICS_COLLECTION"] = json!("enabled");
    let conf_map_js_value = serde_wasm_bindgen::to_value(&bootstrap_config_json)
        .expect("serde json value should be converted to JsValue");
    let conf_object =
        Object::from_entries(&conf_map_js_value).expect("map value should be converted to object");

    let instance = init(conf_object.into())
        .await
        .expect("init function should be initialized");

    let snapshot = instance
        .drain_metrics()
        .expect("drain_metrics should succeed when metrics collection is enabled");
    assert!(
        snapshot.interval_secs >= 0.0,
        "interval_secs must be a non-negative duration, got: {}",
        snapshot.interval_secs
    );

    let json = snapshot.json_string().expect("json_string should succeed");
    let parsed: serde_json::Value =
        serde_json::from_str(&json).expect("json_string output should be valid JSON");
    assert!(
        parsed.get("policy_stats").is_some(),
        "json must contain policy_stats, got: {json}"
    );
    assert!(
        parsed.get("error_counters").is_some(),
        "json must contain error_counters, got: {json}"
    );
    assert!(
        parsed.get("operational_stats").is_some(),
        "json must contain operational_stats, got: {json}"
    );
    assert!(
        parsed.get("interval_secs").is_some(),
        "json must contain interval_secs, got: {json}"
    );
}

/// Archive bytes have no location to derive a bundle from, so enforcing the
/// signature check without `CEDARLING_POLICY_STORE_SIGSTORE_BUNDLE_URI` must
/// fail and say which property to set.
#[wasm_bindgen_test]
async fn test_init_from_archive_bytes_enforce_requires_bundle_uri() {
    let config = json!({
        "CEDARLING_APPLICATION_NAME": "My App",
        "CEDARLING_LOG_TYPE": "off",
        "CEDARLING_POLICY_STORE_SIGSTORE_MODE": "enforce",
        "CEDARLING_POLICY_STORE_SIGSTORE_CERT_IDENTITY": "signer@example.com",
        "CEDARLING_POLICY_STORE_SIGSTORE_CERT_OIDC_ISSUER": "https://accounts.google.com",
    });
    let config = serde_wasm_bindgen::to_value(&config)
        .expect("serde json value should be converted to JsValue");
    let config = Object::from_entries(&config).expect("map value should be converted to object");
    let archive = js_sys::Uint8Array::from(&b"archive bytes"[..]);

    let err = init_from_archive_bytes(config.into(), archive)
        .await
        .err()
        .expect("enforce without a bundle URI must fail");
    assert!(
        err.to_string()
            .contains("CEDARLING_POLICY_STORE_SIGSTORE_BUNDLE_URI"),
        "error must name the bundle URI property, got: {err}"
    );
}

/// Unsigned request JSON as a JS host sends it, with `principal.is_ok` and an
/// optional `options` member.
fn unsigned_request_json(is_ok: bool, options: Option<serde_json::Value>) -> String {
    let mut request = json!({
        "principal": {
            "cedar_entity_mapping": {"entity_type": "Jans::TestPrincipal1", "id": "1"},
            "is_ok": is_ok
        },
        "action": "Jans::Action::\"UpdateForTestPrincipals\"",
        "resource": {
            "cedar_entity_mapping": {"entity_type": "Jans::Issue", "id": "random_id"},
            "org_id": "some_long_id",
            "country": "US"
        },
        "context": {}
    });
    if let Some(options) = options {
        request["options"] = options;
    }
    request.to_string()
}

async fn no_issuers_instance() -> Cedarling {
    let conf_map_js_value = serde_wasm_bindgen::to_value(&*NO_ISSUERS_BOOTSTRAP_CONFIG)
        .expect("serde json value should be converted to JsValue");
    let conf_object =
        Object::from_entries(&conf_map_js_value).expect("map value should be converted to object");
    init(conf_object.into())
        .await
        .expect("init function should be initialized with js map")
}

/// `options` passes through the JSON boundary without binding code and never
/// changes the decision, allow or deny.
#[wasm_bindgen_test]
async fn authorize_unsigned_accepts_options_field() {
    let instance = no_issuers_instance().await;
    let options = json!({"trace": {
        "execution_id": "exec-1",
        "execution_authority": "https://gateway.example.com",
        "workload_id": "workload-1",
        "workload_instance_id": "workload-1-a"
    }});

    for is_ok in [true, false] {
        let plain = instance
            .authorize(&unsigned_request_json(is_ok, None), None)
            .await
            .expect("request without options should be authorized");
        let traced = instance
            .authorize(&unsigned_request_json(is_ok, Some(options.clone())), None)
            .await
            .expect("request with options should be authorized");
        assert_eq!(
            plain.decision, is_ok,
            "baseline decision should follow is_ok"
        );
        assert_eq!(
            traced.decision, plain.decision,
            "options must not change the decision (is_ok = {is_ok})"
        );
    }
}

/// A trace context without a mandatory member is malformed input, rejected
/// like any other invalid request JSON.
#[wasm_bindgen_test]
async fn invalid_trace_context_in_json_is_error() {
    let instance = no_issuers_instance().await;
    let options = json!({"trace": {
        "execution_id": "exec-1",
        "execution_authority": "https://gateway.example.com"
    }});

    let err = instance
        .authorize(&unsigned_request_json(true, Some(options)), None)
        .await
        .expect_err("trace context without workload_id should be rejected");
    assert!(
        err.to_string().contains("workload_id"),
        "error should name the missing member, got: {err}"
    );
}

fn test_principal(is_ok: bool) -> EntityData {
    EntityData::deserialize(json!({
        "cedar_entity_mapping": { "entity_type": "Jans::TestPrincipal1", "id": "1" },
        "is_ok": is_ok,
    }))
    .expect("principal EntityData should build")
}

fn test_issue(id: &str) -> EntityData {
    EntityData::deserialize(json!({
        "cedar_entity_mapping": { "entity_type": "Jans::Issue", "id": id },
        "org_id": "some_long_id",
        "country": "US",
    }))
    .expect("resource EntityData should build")
}

fn request_json_with_is_ok(is_ok: bool) -> String {
    let request = RequestUnsigned {
        principal: Some(test_principal(is_ok)),
        action: "Jans::Action::\"UpdateForTestPrincipals\"".to_string(),
        resource: test_issue("random_id"),
        context: json!({}),
        options: AuthorizeOptions::default(),
        custom_policies: None,
    };
    serde_json::to_string(&request).expect("request should serialize to JSON")
}

fn batch_json_with_is_ok(is_ok: bool) -> String {
    let items = ["a", "b"]
        .into_iter()
        .map(|id| BatchItem {
            resource: test_issue(id),
            action: "Jans::Action::\"UpdateForTestPrincipals\"".to_string(),
            context: json!({}),
        })
        .collect();
    let request = BatchAuthorizeUnsignedRequest::new(Some(test_principal(is_ok)), items);
    serde_json::to_string(&request).expect("batch request should serialize to JSON")
}

fn batch_decisions(response: &BatchAuthorizeUnsignedResponse) -> Vec<bool> {
    response
        .results()
        .iter()
        .map(|r| r.unwrap().expect("batch item should be Ok").decision)
        .collect()
}

/// `authorize` is the primary name for authorization with caller-supplied entities.
#[wasm_bindgen_test]
async fn test_authorize_single_principal_allow() {
    let instance = no_issuers_instance().await;

    let result = instance
        .authorize(&request_json_with_is_ok(true), None)
        .await
        .expect("authorize should be executed successfully");

    assert!(result.decision, "decision should be Allow");
}

/// The deprecated `authorizeUnsigned` gives the same decision as `authorize`.
#[wasm_bindgen_test]
async fn test_deprecated_authorize_unsigned_matches_authorize() {
    let instance = no_issuers_instance().await;

    for is_ok in [true, false] {
        let request = request_json_with_is_ok(is_ok);
        let old = instance
            .authorize_unsigned(&request)
            .await
            .expect("deprecated call should be executed successfully");
        let new = instance
            .authorize(&request, None)
            .await
            .expect("new call should be executed successfully");

        assert_eq!(
            old.decision, is_ok,
            "deprecated call should decide {is_ok} for is_ok={is_ok}"
        );
        assert_eq!(
            old.decision, new.decision,
            "deprecated and new calls should agree for is_ok={is_ok}"
        );
    }
}

/// `authorizeBatch` is the primary name for batch authorization with caller-supplied entities.
#[wasm_bindgen_test]
async fn test_authorize_batch_allow() {
    let instance = no_issuers_instance().await;

    let response = instance
        .authorize_batch(&batch_json_with_is_ok(true), None)
        .await
        .expect("authorize_batch should succeed");

    assert_eq!(
        batch_decisions(&response),
        vec![true, true],
        "both items should allow"
    );
}

/// The deprecated `authorizeBatch` gives the same per-item decisions as
/// `authorizeBatch`.
#[wasm_bindgen_test]
async fn test_deprecated_authorize_unsigned_batch_matches_authorize_batch() {
    let instance = no_issuers_instance().await;

    for is_ok in [true, false] {
        let request = batch_json_with_is_ok(is_ok);
        let old = instance
            .authorize_unsigned_batch(&request)
            .await
            .expect("deprecated batch should succeed");
        let new = instance
            .authorize_batch(&request, None)
            .await
            .expect("new batch should succeed");

        assert_eq!(
            batch_decisions(&old),
            vec![is_ok, is_ok],
            "deprecated batch should decide {is_ok} for every item"
        );
        assert_eq!(
            batch_decisions(&old),
            batch_decisions(&new),
            "deprecated and new batch calls should agree for is_ok={is_ok}"
        );
    }
}

const PERMIT_ALL: &str = r#"@id("allow") @tier("gold") permit(principal, action, resource);"#;
const FORBID_ALL: &str = r#"@id("deny") forbid(principal, action, resource);"#;

/// The handle as JS code holds it, so tests cross the same boundary.
fn js_policies(policy_text: &str) -> JsValue {
    CustomPolicies::compile("tenant-1", policy_text)
        .expect("policies should compile")
        .into()
}

#[expect(
    clippy::unnecessary_wraps,
    reason = "matches the argument of the authorize methods"
)]
fn as_argument(handle: &JsValue) -> Option<CustomPoliciesRef> {
    Some(handle.clone().unchecked_into())
}

fn js_property(value: &JsValue, name: &str) -> JsValue {
    Reflect::get(value, &name.into()).expect("value should be an object")
}

#[wasm_bindgen_test]
async fn test_custom_policies_handle_is_reusable() {
    let instance = no_issuers_instance().await;
    let permit = js_policies(PERMIT_ALL);

    let alone = instance
        .authorize(&request_json_with_is_ok(false), None)
        .await
        .expect("authorize should succeed");
    assert!(!alone.decision, "the store alone should deny");

    for _ in 0..2 {
        let result = instance
            .authorize(&request_json_with_is_ok(false), as_argument(&permit))
            .await
            .expect("authorize should succeed");
        assert!(result.decision, "the permit should allow each request");
        assert_eq!(
            result.response.diagnostics().reason(),
            ["tenant-1/allow"],
            "the custom policy should be the reason"
        );
    }
    let batch = instance
        .authorize_batch(&batch_json_with_is_ok(false), as_argument(&permit))
        .await
        .expect("batch should succeed");
    assert_eq!(
        batch_decisions(&batch),
        [true, true],
        "the permit should allow every item"
    );
}

#[wasm_bindgen_test]
async fn test_store_forbid_wins_over_a_custom_permit() {
    let mut config = NO_ISSUERS_BOOTSTRAP_CONFIG.clone();
    config["CEDARLING_POLICY_STORE_LOCAL"] =
        json!(include_str!("../../../test_files/policy-store_forbid.yaml"));
    let config = serde_wasm_bindgen::to_value(&config).expect("config should convert to JsValue");
    let instance = init(
        Object::from_entries(&config)
            .expect("config should convert to an object")
            .into(),
    )
    .await
    .expect("Cedarling should load");
    let permit = js_policies(PERMIT_ALL);

    for is_ok in [true, false] {
        let result = instance
            .authorize(&request_json_with_is_ok(is_ok), as_argument(&permit))
            .await
            .expect("authorize should succeed");
        assert_eq!(
            result.decision, is_ok,
            "the store should forbid only when is_ok is false"
        );
    }
}

#[wasm_bindgen_test]
async fn test_custom_forbid_denies_on_every_authorize_method() {
    let unsigned = no_issuers_instance().await;
    let config = serde_wasm_bindgen::to_value(&*MULTI_ISSUER_BOOTSTRAP_CONFIG)
        .expect("config should convert to JsValue");
    let multi_issuer = init(
        Object::from_entries(&config)
            .expect("config should convert to an object")
            .into(),
    )
    .await
    .expect("Cedarling should load");
    let forbid = js_policies(FORBID_ALL);

    let token = || {
        TokenInput::new(
            "Jans::Access_Token".to_string(),
            generate_token_using_claims(json!({
                "iss": "https://test.jans.org",
                "jti": "test-jti",
                "org_id": "some_long_id",
                "exp": 2_000_000_000,
                "iat": 1_724_832_259,
            })),
        )
    };
    let action = "Jans::Action::\"Update\"";
    let multi_request = json!({
        "tokens": [token()],
        "action": action,
        "resource": test_issue("a"),
    })
    .to_string();
    let multi_batch_request = serde_json::to_string(&BatchAuthorizeMultiIssuerRequest::new(
        vec![token()],
        vec![BatchItem {
            resource: test_issue("a"),
            action: action.to_string(),
            context: json!({}),
        }],
    ))
    .expect("batch request should serialize to JSON");

    for allowed in [true, false] {
        let policies = || (!allowed).then(|| forbid.clone().unchecked_into());
        let single = unsigned
            .authorize(&request_json_with_is_ok(true), policies())
            .await
            .expect("authorize should succeed");
        let batch = unsigned
            .authorize_batch(&batch_json_with_is_ok(true), policies())
            .await
            .expect("batch should succeed");
        let multi = multi_issuer
            .authorize_multi_issuer(&multi_request, policies())
            .await
            .expect("multi-issuer authorize should succeed");
        let multi_batch = multi_issuer
            .authorize_multi_issuer_batch(&multi_batch_request, policies())
            .await
            .expect("multi-issuer batch should succeed");
        let multi_batch_decisions: Vec<bool> = multi_batch
            .results()
            .iter()
            .map(|r| r.unwrap().expect("batch item should be Ok").decision)
            .collect();

        assert_eq!(single.decision, allowed, "authorize");
        assert_eq!(batch_decisions(&batch), [allowed; 2], "authorizeBatch");
        assert_eq!(multi.decision, allowed, "authorizeMultiIssuer");
        assert_eq!(
            multi_batch_decisions,
            [allowed],
            "authorizeMultiIssuerBatch"
        );
    }
}

/// Dropping an unusable handle would drop its `forbid`, so the call must fail.
#[wasm_bindgen_test]
async fn test_unusable_custom_policies_reject_the_request() {
    let instance = no_issuers_instance().await;
    let request = request_json_with_is_ok(true);

    let freed = js_policies(FORBID_ALL);
    js_property(&freed, "free")
        .unchecked_into::<js_sys::Function>()
        .call0(&freed)
        .expect("free should succeed");
    let fake = js_sys::eval("({ clone() { return {}; } })").expect("fake should evaluate");

    for (label, handle) in [
        ("freed handle", freed),
        ("plain object", Object::new().into()),
        ("object with a clone method", fake),
        ("policy text", FORBID_ALL.into()),
        ("false", JsValue::FALSE),
    ] {
        let err = instance
            .authorize(&request, as_argument(&handle))
            .await
            .err()
            .unwrap_or_else(|| panic!("{label} should reject the request"));
        assert!(
            err.to_string().contains("not a CustomPolicies handle"),
            "{label} should be named as the problem, got: {err}"
        );
    }
}

#[wasm_bindgen_test]
fn test_custom_policies_annotations() {
    let policies =
        CustomPolicies::compile("tenant-1", PERMIT_ALL).expect("policies should compile");
    let ids = || vec!["tenant-1/allow".to_string(), "5".to_string()];

    assert_eq!(policies.set_id(), "tenant-1", "set_id should be readable");
    assert_eq!(
        policies.annotation_values(ids(), "tier"),
        ["gold"],
        "one policy has a tier"
    );
    let merged = policies
        .annotations_map(ids())
        .expect("annotations should convert");
    assert_eq!(
        js_property(&merged, "tier"),
        "gold",
        "the map should hold the annotation"
    );
    let by_policy = policies
        .annotations_by_policy(ids())
        .expect("annotations should convert");
    assert_eq!(
        Object::keys(&Object::from(by_policy)).to_vec(),
        ["tenant-1/allow"],
        "ids of the store should be skipped"
    );
}

#[wasm_bindgen_test]
fn test_custom_policies_compile_errors_carry_code_and_id() {
    struct Case<'a> {
        set_id: &'a str,
        text: &'a str,
        code: &'a str,
        rejected_set_id: Option<&'a str>,
        rejected_id: Option<&'a str>,
        message: &'a str,
    }
    let case = |text, code, message| Case {
        set_id: "t",
        text,
        code,
        rejected_set_id: None,
        rejected_id: None,
        message,
    };
    let twice = format!("{PERMIT_ALL}{PERMIT_ALL}");
    let cases = [
        Case {
            set_id: "bad id",
            rejected_set_id: Some("bad id"),
            ..case(PERMIT_ALL, "InvalidSetId", "bad id")
        },
        case("permit(;", "Parse", "unexpected token"),
        case("// nothing", "NoPolicies", "no custom policies"),
        Case {
            rejected_id: Some("x"),
            ..case(
                r#"@id("x") permit(principal == ?principal, action, resource);"#,
                "TemplateNotSupported",
                "template",
            )
        },
        Case {
            rejected_id: Some("a b"),
            ..case(
                r#"@id("a b") permit(principal, action, resource);"#,
                "InvalidPolicyId",
                "a b",
            )
        },
        Case {
            rejected_id: Some("allow"),
            ..case(&twice, "DuplicatePolicyId", "more than once")
        },
    ];

    for case in cases {
        let code = case.code;
        let err = CustomPolicies::compile(case.set_id, case.text)
            .err()
            .unwrap_or_else(|| panic!("{code} should be reported"));
        let property = |name| js_property(&err, name).as_string();

        assert!(err.is_instance_of::<js_sys::Error>(), "{code}: JS Error");
        assert_eq!(property("code").as_deref(), Some(code), "{code}: code");
        assert_eq!(
            property("set_id").as_deref(),
            case.rejected_set_id,
            "{code}: set_id"
        );
        assert_eq!(property("id").as_deref(), case.rejected_id, "{code}: id");
        let message = property("message").unwrap_or_default();
        assert!(
            message.contains(case.message),
            "{code}: message, got: {message}"
        );
    }
}
