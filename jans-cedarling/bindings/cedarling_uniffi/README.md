# Cedarling UniFFI binding

This module is designed to build Cedarling UniFFI bindings for iOS and Android apps. The Kotlin bindings can also be used from Java projects to run Cedarling authorization.

Read [this article](./docs/DetailBuildSteps.md) for detail steps.

## iOS

### Using Pre-Built iOS Release Assets

If you do not want to build from source, you can use the pre-built XCFramework published with each Janssen release. This is the recommended approach for most iOS app developers.

#### Prerequisites

- iOS 14+ deployment target
- Xcode 14 or later

#### Steps

1. Go to the Janssen [releases](https://github.com/JanssenProject/jans/releases) page and download the following two files for your target version:

|File|Purpose|
|----|-------|
|cedarling_uniffi-ios-{version}.zip|The XCFramework containing Cedarling's compiled libraries for device and simulator|
|cedarling_uniffi.swift|UniFFI-generated Swift source that exposes the Rust API|

2. Unzip cedarling_uniffi-ios-{version}.zip to get Cedarling.xcframework.

3. Open your project in Xcode and click the project name at the top of the file navigator. Select your app target (not the project) under Targets.

4. Open the General tab and scroll down to Frameworks, Libraries, and Embedded Content. Drag `Cedarling.xcframework` into the list. Set the embed option to **Do Not Embed** (the XCFramework contains static libraries — embedding will cause a codesigning error at archive time).

5. Drag `cedarling_uniffi.swift` into your project's source group in the file navigator. When prompted, ensure **Add to target** is checked for your app target.

6. Build and Run the project to verify the setup.

### Manually Built iOS Assets

#### Prerequisites

- Rust: Install it from [the official Rust website](https://www.rust-lang.org/tools/install).
- Xcode 14 or later

#### Steps

1. Ask toolchain manager to install support for compiling Rust code for iOS devices and iOS Simulator

```bash
rustup target add aarch64-apple-ios-sim aarch64-apple-ios
```

2. Run below command to build and import binding into iOS project.

```bash
make ios
```
Use `make ios BUILD_TYPE=release` or `make ios BUILD_TYPE=debug` to build in `release` or `debug` mode. If `BUILD_TYPE` is not specified, the `release` profile is used by default.

3. Open `./bindings/cedarling_uniffi/iOSApp` in Xcode. Import both the XCFramework from `./bindings/ios/Mobile.xcframework` and the Swift file bindings `./bindings/build/cedarling_uniffi.swift` files into your project (drag and drop should work).

4. Run iOS project (./bindings/cedarling_uniffi/iOSApp) on simulator.

## Android

### Prerequisites

- Rust: Install it from [the official Rust website](https://www.rust-lang.org/tools/install).
- Android Studio: Download from [the official site](https://developer.android.com/studio).

### Building

1. Ask toolchain manager to install support for compiling Rust code for aarch64-linux, armv7-linux, i686-linux and x86_64-linux.

```bash
	rustup target add \
		aarch64-linux-android \
		armv7-linux-androideabi \
		i686-linux-android \
		x86_64-linux-android
```

2. Run below command to build and import binding into Android project.

```bash
make android
```

Use `make android BUILD_TYPE=release` or `make android BUILD_TYPE=debug` to build in `release` or `debug` mode. If `BUILD_TYPE` is not specified, the `release` profile is used by default.

3. Open the `./bindings/cedarling_uniffi/androidApp` project on Android Studio.

4. Press ctrl key twice on Android Studio to open Run Anything dialog.

5. Enter `gradle wrapper --gradle-version 8.7` and press enter key. This will generate gradle wrapper at `{jans_monorep_path}/jans-cedarling/bindings/cedarling_uniffi/androidApp/gradle/wrapper`.

6. Run the project on simulator.

### TLS Setup (Required for JWT Validation)

Android has no built-in TLS backend for Rust's `rustls`, so Cedarling uses
[`rustls-platform-verifier`](https://github.com/rustls/rustls-platform-verifier)
to verify certificates via the Android platform trust store. This must be
initialized once with the app's `Context` **before** any HTTPS call — i.e.
before creating a `Cedarling` instance with `CEDARLING_JWT_SIG_VALIDATION` or
`CEDARLING_JWT_STATUS_VALIDATION` set to `enabled`. Skipping this causes a
crash on startup:

```text
uniffi.cedarling_uniffi.InternalException: Task panicked:
"Expect rustls-platform-verifier to be initialized"
```

#### Changes required in the Android app for HTTPS calls

##### 1. Add the rustls-platform-verifier Kotlin component

The Rust side calls into a small Kotlin component (`org.rustls.platformverifier`) to use Android's system trust store. It ships inside the `rustls-platform-verifier-android` crate in your local cargo registry, and Gradle can resolve it from there.

In `settings.gradle.kts`:

```kotlin
// Locates the Maven repository bundled inside the rustls-platform-verifier-android
// crate. See https://github.com/rustls/rustls-platform-verifier#android
fun rustlsPlatformVerifierMavenRepo(): File {
    val json = providers.exec {
        workingDir = rootDir
        commandLine(
            "cargo", "metadata",
            "--format-version", "1",
            "--filter-platform", "aarch64-linux-android",
            // Path to the Cargo.toml of cedarling_uniffi (or any crate that
            // depends on rustls-platform-verifier). Adjust for your layout:
            "--manifest-path", File(rootDir, "../Cargo.toml").absolutePath
        )
    }.standardOutput.asText.get()

    @Suppress("UNCHECKED_CAST")
    val packages = (groovy.json.JsonSlurper().parseText(json) as Map<String, Any>)["packages"] as List<Map<String, Any>>
    val manifestPath = File(packages.first { it["name"] == "rustls-platform-verifier-android" }["manifest_path"] as String)
    return File(manifestPath.parentFile, "maven")
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven {
            url = uri(rustlsPlatformVerifierMavenRepo())
            metadataSources { artifact() }
        }
    }
}
```

In `app/build.gradle.kts`:

```kotlin
implementation("rustls:rustls-platform-verifier:0.1.1@aar")
```

If your app uses R8/ProGuard, add the following to `proguard-rules.pro` (the component is only reached via JNI, so shrinkers see it as dead code):

```proguard
-keep, includedescriptorclasses class org.rustls.platformverifier.** { *; }
-keep class org.jans.cedarling.CedarlingAndroid { *; }
```

##### 2. Initialize TLS before using Cedarling

The Cedarling UniFFI binding exports a JNI entry point (`Java_org_jans_cedarling_CedarlingAndroid_initTls`, defined in the binding's `src/android.rs`). Add the matching Kotlin declaration — the package and classname must be exactly `org.jans.cedarling.CedarlingAndroid`:

```kotlin
package org.jans.cedarling

import android.content.Context

object CedarlingAndroid {
    @Volatile
    private var initialized = false

    init {
        System.loadLibrary("cedarling_uniffi")
    }

    @JvmStatic
    external fun initTls(context: Context)

    /** Idempotent convenience wrapper around [initTls]. */
    @JvmStatic
    fun ensureInitialized(context: Context) {
        if (!initialized) {
            synchronized(this) {
                if (!initialized) {
                    initTls(context.applicationContext)
                    initialized = true
                }
            }
        }
    }
}
```

Call it once before constructing any Cedarling instance, e.g. in `Application.onCreate()` or your main activity:

```kotlin
override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    CedarlingAndroid.ensureInitialized(applicationContext)
    // ...
}
```

##### 3. Enable JWT validation for testing

Test Cedarling authorization in the Android app with the `CEDARLING_JWT_SIG_VALIDATION` and `CEDARLING_JWT_STATUS_VALIDATION` bootstrap properties set to `enabled`.

## Kotlin Binding

Here we delve into the process of generating the Kotlin binding for cedarling and use it in a sample Java Maven project to run the authorization.

### Prerequisites

- Rust: Install it from [the official Rust website](https://www.rust-lang.org/tools/install).
- Java Development Kit (JDK): version 11
- Apache Maven: Install it from [Apache Maven Website](https://maven.apache.org/download.cgi)

### Building and Testing

1. Build Cedarling:

```bash
make java
```

Use `make java BUILD_TYPE=release` or `make java BUILD_TYPE=debug` to build in `release` or `debug` mode. If `BUILD_TYPE` is not specified, the `release` profile is used by default.

2. Change directory to sample Java project (`./bindings/cedarling_uniffi/javaApp`) and run below command to run the main method of a Maven project from the terminal.

```bash
 mvn clean install
 mvn exec:java -Dexec.mainClass="org.example.Main"
```

The method will execute the steps for Cedarling initialization with a sample bootstrap configuration, run authorization using `authorize` with an optional principal (first entry from the sample `principals.json` array if present), resource and context inputs, and call the log interface to print authorization logs on the console. The sample `principals`, `resource` and `context` input files used by the sample application are present at `./bindings/cedarling_uniffi/javaApp/src/main/resources/config`.

## Configuration

### Policy Store Sources

Cedarling supports multiple ways to load policy stores:

#### Policy Store Configuration

Choose either a local archive or a remote URI (they are mutually exclusive):

**Local Archive (`.cjar` or directory):**

```json
{
  "CEDARLING_POLICY_STORE_LOCAL_FN": "/path/to/policy-store.cjar"
}
```

**Remote URI (with optional background refresh):**

```json
{
  "CEDARLING_POLICY_STORE_URI": "https://lock-server.example.com/policy-store.cjar",
  "CEDARLING_POLICY_STORE_REFRESH_INTERVAL": 60
}
```

> The optional `CEDARLING_POLICY_STORE_REFRESH_INTERVAL` (seconds) enables periodic re-fetch and atomic swap of the policy store for URL-based sources. Default `0` keeps the load-once-at-startup behavior. See [`cedarling-properties.md`](../../../docs/cedarling/reference/cedarling-properties.md#refreshing-the-policy-store) for full semantics.

#### New Directory-Based Format

Policy stores can be structured as directories with human-readable Cedar files:

```text
policy-store/
├── metadata.json           # Required: Store metadata (id, name, version)
├── manifest.json           # Optional: File checksums for integrity validation
├── schema.cedarschema      # Required: Cedar schema (human-readable)
├── policies/               # Required: .cedar policy files
│   ├── allow-read.cedar
│   └── deny-guest.cedar
├── templates/              # Optional: .cedar template files
├── entities/               # Optional: .json entity files
└── trusted-issuers.json    # Optional: accepted token types and their issuers
```

**metadata.json structure:**

```json
{
  "policy_store_spec_version": 2,
  "cedar_version": "4.4.0",
  "policy_store": {
    "id": "abc123def456",
    "name": "My Application Policies",
    "version": "1.0.0"
  }
}
```

#### Cedar Archive (.cjar) Format

Policy stores can be packaged as `.cjar` files (ZIP archives) for easy distribution:

- Single file for versioning and deployment
- Works across all platforms
- Supports integrity validation via manifest

### Initializing Cedarling (UniFFI)

Regenerate Kotlin/Swift bindings from the library (`uniffi-bindgen generate …`) so these constructors match your checkout. Exact method names and argument labels are in the generated `cedarling_uniffi.kt` / `cedarling_uniffi.swift`; the table below is a rough map from the Rust API:

| Rust constructor | Kotlin (typical) | Swift (typical) |
| --- | --- | --- |
| `load_from_json` | `Cedarling.loadFromJson(...)` | `Cedarling.loadFromJson(config:)` |
| `load_from_file` | `Cedarling.loadFromFile(...)` | `Cedarling.loadFromFile(path:)` |
| `load_from_json_with_archive_bytes` | `Cedarling.loadFromJsonWithArchiveBytes(...)` | `Cedarling.loadFromJsonWithArchiveBytes(config:archiveBytes:)` |

- **`load_from_json`** — Policy store location comes from the JSON (`CEDARLING_POLICY_STORE_LOCAL_FN`, `CEDARLING_POLICY_STORE_URI`, or `CEDARLING_POLICY_STORE_LOCAL` for inline YAML; inline JSON is rejected), same as core Cedarling bootstrap rules.
- **`load_from_file`** — Load bootstrap from a path, then resolve the policy store from fields in that file.
- **`load_from_json_with_archive_bytes`** — Pass the bootstrap JSON as a string **and** the raw bytes of a `.cjar` archive. Fields `CEDARLING_POLICY_STORE_URI`, `CEDARLING_POLICY_STORE_LOCAL_FN`, `CEDARLING_POLICY_STORE_LOCAL`, and `CEDARLING_POLICY_STORE_CJAR_URL` in the JSON are **ignored**; the archive is the only policy source. This mirrors the WASM helper `initFromArchiveBytes` and fits **Android `assets/`**, where you open files with `AssetManager` (no ordinary filesystem path for native code), or any host that already has the archive in memory.
- **Signature check** — With `CEDARLING_POLICY_STORE_SIGSTORE_MODE` set to `enforce` (plus `CEDARLING_POLICY_STORE_SIGSTORE_CERT_IDENTITY` and `CEDARLING_POLICY_STORE_SIGSTORE_CERT_OIDC_ISSUER`), the archive loads only if its Sigstore bundle verifies. Archive bytes have no location to derive the bundle from, so also set `CEDARLING_POLICY_STORE_SIGSTORE_BUNDLE_URI` to an HTTPS URL or a file path (for example, the bundle copied from Android assets to `filesDir`, or a path from `Bundle.main` on iOS). See [`cedarling-properties.md`](../../../docs/cedarling/reference/cedarling-properties.md#verifying-policy-store-signatures).

**Kotlin (Android assets):**

```kotlin
val bootstrapJson =
    assets.open("bootstrap.json").bufferedReader().use { it.readText() }
val archiveBytes = assets.open("policy-store.cjar").readBytes()
val buffer = java.nio.ByteBuffer.allocateDirect(archiveBytes.size)
buffer.put(archiveBytes)
buffer.flip()
val cedarling = Cedarling.loadFromJsonWithArchiveBytes(bootstrapJson, buffer)
```

**Swift (bundle resources):**

```swift
let bootstrapUrl = Bundle.main.url(forResource: "bootstrap", withExtension: "json")!
let cjarUrl = Bundle.main.url(forResource: "policy-store", withExtension: "cjar")!
let bootstrapJson = try String(contentsOf: bootstrapUrl)
let archiveBytes = try Data(contentsOf: cjarUrl)
let cedarling = try Cedarling.loadFromJsonWithArchiveBytes(
    config: bootstrapJson,
    archiveBytes: archiveBytes
)
```

### Authorization APIs

The UniFFI binding exposes two authorization methods:

- **`authorize`**: Pass an optional principal (`EntityData?` in Kotlin), action, resource, and context (`JsonValue`, a JSON string). Use when you have at most one principal from your app or session and no JWTs. Pass null for the principal to run Cedar partial evaluation without a principal.
- **`authorizeMultiIssuer`**: Pass a list of token inputs (mapping + JWT payload), action, resource, and optional context. Use when you have multiple JWTs from different issuers.

`AuthorizeResult` contains `response` (Cedar decision and diagnostics), `decision`, and `requestId` (for log correlation). The legacy `authorize` that took a map of tokens was replaced by `authorizeMultiIssuer`; `authorize` now takes a principal.

Both methods, and their batch forms, take an optional `CustomPolicies` handle as the last argument: policies that decide together with the policy store for that request. Compile it once with `CustomPolicies.compile(setId, policyText)` and reuse it. See [Custom policies per request](https://github.com/JanssenProject/jans/blob/main/docs/cedarling/reference/cedarling-authz.md#custom-policies-per-request).

### Testing Configuration

For testing scenarios, you may want to disable JWT validation. You can configure this in your bootstrap configuration:

```json
{
  "CEDARLING_JWT_SIG_VALIDATION": "disabled",
  "CEDARLING_JWT_STATUS_VALIDATION": "disabled"
}
```

For complete configuration documentation, see [cedarling-properties.md](../../../docs/cedarling/cedarling-properties.md).

## Context Data API

The Context Data API allows you to push external data into the Cedarling evaluation context, making it available in Cedar policies through the `context.data` namespace.

**Note:** These Swift examples assume they are used inside a throwing context (e.g., within a function marked `throws`) or you can wrap calls in `do-catch` to handle errors. Methods like `getDataCtx`, `getDataEntryCtx`, `removeDataCtx`, `clearDataCtx`, `listDataCtx`, and `getStatsCtx` are throwing methods that can raise `DataException`.

### Push Data

Store data with an optional TTL (Time To Live):

**Kotlin:**

```kotlin
// JsonValue is represented as String in Kotlin/JVM bindings.
val value = """{"role":["admin","editor"],"country":"US"}"""

// Push data without TTL (uses default from config)
cedarling.pushDataCtx("user:123", value, null)

// Push data with TTL (5 minutes = 300 seconds)
cedarling.pushDataCtx("config:app", value, 300L)
```

**Swift:**

```swift
// Push data without TTL (uses default from config)
let value = JsonValue(value: "{\"role\":[\"admin\",\"editor\"],\"country\":\"US\"}")
try cedarling.pushDataCtx(key: "user:123", value: value, ttlSecs: nil)

// Push data with TTL (5 minutes = 300 seconds)
try cedarling.pushDataCtx(key: "config:app", value: value, ttlSecs: 300)
```

### Get Data

Retrieve stored data:

**Kotlin:**

```kotlin
val result = cedarling.getDataCtx("user:123")
if (result != null) {
    // result is already a JSON string
}
```

**Swift:**

```swift
if let result = try cedarling.getDataCtx(key: "user:123") {
    let jsonStr = result.inner()
    // Parse and use the JSON string
}
```

### Get Data Entry with Metadata

Get a data entry with full metadata including creation time, expiration, access count, and type:

**Kotlin:**

```kotlin
val entry = cedarling.getDataEntryCtx("user:123")
if (entry != null) {
    println("Key: ${entry.key}")
    println("Created at: ${entry.createdAt}")
    println("Expires at: ${entry.expiresAt}")
    println("Access count: ${entry.accessCount}")
    println("Data type: ${entry.dataType}")
}
```

**Swift:**

```swift
if let entry = try cedarling.getDataEntryCtx(key: "user:123") {
    print("Key: \(entry.key)")
    print("Created at: \(entry.createdAt)")
    print("Expires at: \(entry.expiresAt)")
    print("Access count: \(entry.accessCount)")
    print("Data type: \(entry.dataType)")
}
```

### Remove Data

Remove a specific entry:

**Kotlin:**

```kotlin
val removed = cedarling.removeDataCtx("user:123")
if (removed) {
    println("Entry was removed")
} else {
    println("Entry did not exist")
}
```

**Swift:**

```swift
let removed = try cedarling.removeDataCtx(key: "user:123")
if removed {
    print("Entry was removed")
} else {
    print("Entry did not exist")
}
```

### Clear All Data

Remove all entries from the data store:

**Kotlin:**

```kotlin
cedarling.clearDataCtx()
```

**Swift:**

```swift
try cedarling.clearDataCtx()
```

### List All Data

List all entries with their metadata:

**Kotlin:**

```kotlin
val entries = cedarling.listDataCtx()
entries.forEach { entry ->
    println("Key: ${entry.key}, Type: ${entry.dataType}, Created: ${entry.createdAt}")
}
```

**Swift:**

```swift
let entries = try cedarling.listDataCtx()
for entry in entries {
    print("Key: \(entry.key), Type: \(entry.dataType), Created: \(entry.createdAt)")
}
```

### Get Statistics

Get statistics about the data store:

**Kotlin:**

```kotlin
val stats = cedarling.getStatsCtx()
println("Entries: ${stats.entryCount}/${stats.maxEntries}")
println("Total size: ${stats.totalSizeBytes} bytes")
println("Capacity usage: ${stats.capacityUsagePercent}%")
```

**Swift:**

```swift
let stats = try cedarling.getStatsCtx()
print("Entries: \(stats.entryCount)/\(stats.maxEntries)")
print("Total size: \(stats.totalSizeBytes) bytes")
print("Capacity usage: \(stats.capacityUsagePercent)%")
```

### Drain Metrics

Destructive read: returns a `MetricsSnapshot` (`policyStats`,
`errorCounters`, `operationalStats`, `interval`) and resets the
counters.

**Kotlin:**

```kotlin
val snapshot = cedarling.drainMetrics()
println("Requests: ${snapshot.operationalStats["authz.requests_total"]}")
println("Interval: ${snapshot.interval}")
```

**Swift:**

```swift
let snapshot = try cedarling.drainMetrics()
print("Requests: \(snapshot.operationalStats["authz.requests_total"] ?? 0)")
print("Interval: \(snapshot.interval)s")
```

Requires `CEDARLING_METRICS_COLLECTION=enabled`. Fails with `LockTelemetry`
whenever `CEDARLING_LOCK_TELEMETRY_INTERVAL` is set, even if the Lock server
has no telemetry endpoint. `interval` is a Duration with sub-second
precision (Kotlin `java.time.Duration`, Swift `TimeInterval` seconds,
Python `datetime.timedelta`).

### Error Handling

The Context Data API methods throw `DataException`:

**Kotlin:**

```kotlin
try {
    cedarling.pushDataCtx("", """{"data":"value"}""", null) // Empty key
} catch (e: DataException.DataOperationFailed) {
    println("Data operation failed: ${e.message}")
}
```

**Swift:**

```swift
do {
    let value = JsonValue(value: "{\"data\":\"value\"}")
    try cedarling.pushDataCtx(key: "", value: value, ttlSecs: nil) // Empty key
} catch {
    print("Data operation failed: \(error)")
}
```

### Using Data in Cedar Policies

Data pushed via the Context Data API is automatically available in Cedar policies under the `context.data` namespace:

**Note:** The `context.data` symbol must be declared in your Cedar schema as a compatible map/record type for the example to validate. The schema should include an entry like a record/map keyed by resource identifiers (so expressions like `context.data["user:123"].role` are allowed). See the [Cedar schema documentation](https://docs.cedar-policy.com/schema/) for schema typing rules.

```cedar
permit(
    principal,
    action == Jans::Action::"read",
    resource
) when {
    context.data has "user:123" &&
    context.data["user:123"].role.contains("admin")
};
```

The data is injected into the evaluation context before policy evaluation, allowing policies to make decisions based on dynamically pushed data.

## Trusted Issuer Loading Info

UniFFI `Cedarling` exposes trusted issuer loading status methods:

- `isTrustedIssuerLoadedByName(issuerName: String): Boolean`
- `isTrustedIssuerLoadedByIss(issClaim: String): Boolean`
- `totalIssuers(): Long`
- `loadedTrustedIssuersCount(): Long`
- `loadedTrustedIssuerIds(): List<String>`
- `failedTrustedIssuerIds(): List<String>`

Use these APIs to inspect trusted issuer loading outcomes when your policy store declares JWT issuers in `trusted-issuers.json`. Issuers are identified by their `issuer` name in the policy store's `trusted-issuers.json`.
