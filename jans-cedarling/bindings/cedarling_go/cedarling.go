// Package cedarling_go provides Golang bindings for the [cedarling] project
//
// [cedarling]: https://docs.jans.io/stable/cedarling/
package cedarling_go

//if you want to use static linking, you need to compile with `go build -tags=static`.

/*
// For static linking: #cgo LDFLAGS: ./lcedarling_go.a
// For dynamic linking: #cgo LDFLAGS: -L. -lcedarling_go
// to use static linking use tag `static`: go build -tags=static .
#cgo static LDFLAGS: ./libcedarling_go.a
#cgo !static LDFLAGS: -L. -lcedarling_go
*/

// #cgo LDFLAGS: -L. -lcedarling_go
import "C"

import (
	"runtime"
	"time"
	"unsafe"

	json "github.com/goccy/go-json"

	"github.com/JanssenProject/jans/jans-cedarling/bindings/cedarling_go/internal"
)

// unsafeString returns a string aliasing b's backing array without copying
func unsafeString(b []byte) string {
	if len(b) == 0 {
		return ""
	}
	return unsafe.String(&b[0], len(b))
}

// unsafeBytes returns a []byte aliasing s's backing array without copying
func unsafeBytes(s string) []byte {
	if len(s) == 0 {
		return nil
	}
	return unsafe.Slice(unsafe.StringData(s), len(s))
}

// Struct representing a cedarling instance
type Cedarling struct {
	instance_id uint
}

func cedarlingFinalizer(cedarling *Cedarling) {
	internal.DropInstance(cedarling.instance_id)
}

// Creates cedarling instance given bootstrap configuration
func NewCedarling(bootstrap_config map[string]any) (*Cedarling, error) {
	instance_id, err := internal.NewInstance(bootstrap_config)
	if err != nil {
		return nil, err
	}
	instance := &Cedarling{instance_id: instance_id}
	runtime.SetFinalizer(instance, cedarlingFinalizer)

	return instance, nil
}

// Creates cedarling instance from environment variables merged with the optional bootstrap
// configuration. Environment variables (CEDARLING_*) take precedence over the corresponding
// bootstrap configuration values, including security settings such as CEDARLING_JWT_SIG_VALIDATION.
func NewCedarlingWithEnv(bootstrap_config *map[string]any) (*Cedarling, error) {
	instance_id, err := internal.NewInstanceWithEnv(bootstrap_config)
	if err != nil {
		return nil, err
	}
	instance := &Cedarling{instance_id: instance_id}
	runtime.SetFinalizer(instance, cedarlingFinalizer)
	return instance, nil
}

// Authorize evaluates a request whose principal (optional), action, resource
// and context the caller supplies as entity data.
func (c *Cedarling) Authorize(request RequestUnsigned) (AuthorizeResult, error) {
	request_json, err := json.Marshal(request)
	if err != nil {
		return AuthorizeResult{}, err
	}
	result := internal.CallAuthorize(c.instance_id, unsafeString(request_json))
	err = result.Error()
	if err != nil {
		return AuthorizeResult{}, err
	}
	var authorize_result AuthorizeResult
	err = json.Unmarshal(unsafeBytes(result.JsonValue()), &authorize_result)
	if err != nil {
		return AuthorizeResult{}, err
	}
	return authorize_result, nil
}

// AuthorizeUnsigned is the old name of [Cedarling.Authorize].
//
// Deprecated: since 2.8.0, removed in 2.10.0: use [Cedarling.Authorize].
func (c *Cedarling) AuthorizeUnsigned(request RequestUnsigned) (AuthorizeResult, error) {
	return c.Authorize(request)
}

// AuthorizeWithTokens evaluates a request using tokens from one or more
// issuers.
func (c *Cedarling) AuthorizeWithTokens(request AuthorizeMultiIssuerRequest) (MultiIssuerAuthorizeResult, error) {
	request_json, err := json.Marshal(request)
	if err != nil {
		return MultiIssuerAuthorizeResult{}, err
	}
	result := internal.CallAuthorizeWithTokens(c.instance_id, unsafeString(request_json))
	err = result.Error()
	if err != nil {
		return MultiIssuerAuthorizeResult{}, err
	}
	var authorize_result MultiIssuerAuthorizeResult
	err = json.Unmarshal(unsafeBytes(result.JsonValue()), &authorize_result)
	if err != nil {
		return MultiIssuerAuthorizeResult{}, err
	}
	return authorize_result, nil
}

// AuthorizeMultiIssuer is the old name of [Cedarling.AuthorizeWithTokens].
//
// Deprecated: since 2.8.0, removed in 2.10.0: use [Cedarling.AuthorizeWithTokens].
func (c *Cedarling) AuthorizeMultiIssuer(request AuthorizeMultiIssuerRequest) (MultiIssuerAuthorizeResult, error) {
	return c.AuthorizeWithTokens(request)
}

// AuthorizeBatch runs a batch of authorize requests with caller-supplied
// entity data against one shared principal. Setup work (principal build +
// pushed-data snapshot) runs once and each item is evaluated in input order.
// Batch-level failures (validation, principal parse) return an error; per-item
// failures are returned as BatchItemError entries that callers must inspect
// without failing the whole batch.
func (c *Cedarling) AuthorizeBatch(request BatchAuthorizeUnsignedRequest) (BatchAuthorizeUnsignedResponse, error) {
	request_json, err := json.Marshal(request)
	if err != nil {
		return BatchAuthorizeUnsignedResponse{}, err
	}
	result := internal.CallAuthorizeBatch(c.instance_id, unsafeString(request_json))
	if err = result.Error(); err != nil {
		return BatchAuthorizeUnsignedResponse{}, err
	}
	var response BatchAuthorizeUnsignedResponse
	if err = json.Unmarshal(unsafeBytes(result.JsonValue()), &response); err != nil {
		return BatchAuthorizeUnsignedResponse{}, err
	}
	return response, nil
}

// AuthorizeUnsignedBatch is the old name of [Cedarling.AuthorizeBatch].
//
// Deprecated: since 2.8.0, removed in 2.10.0: use [Cedarling.AuthorizeBatch].
func (c *Cedarling) AuthorizeUnsignedBatch(request BatchAuthorizeUnsignedRequest) (BatchAuthorizeUnsignedResponse, error) {
	return c.AuthorizeBatch(request)
}

// AuthorizeWithTokensBatch runs a batch of authorize requests against a shared
// token set from one or more issuers. Tokens are validated and token/issuer entities
// built once, then each item is evaluated in input order. Batch-level failures
// (validation, JWT verification, status-list refresh) return an error;
// per-item failures are returned as BatchItemError entries that callers must inspect.
func (c *Cedarling) AuthorizeWithTokensBatch(request BatchAuthorizeMultiIssuerRequest) (BatchAuthorizeMultiIssuerResponse, error) {
	request_json, err := json.Marshal(request)
	if err != nil {
		return BatchAuthorizeMultiIssuerResponse{}, err
	}
	result := internal.CallAuthorizeWithTokensBatch(c.instance_id, unsafeString(request_json))
	if err = result.Error(); err != nil {
		return BatchAuthorizeMultiIssuerResponse{}, err
	}
	var response BatchAuthorizeMultiIssuerResponse
	if err = json.Unmarshal(unsafeBytes(result.JsonValue()), &response); err != nil {
		return BatchAuthorizeMultiIssuerResponse{}, err
	}
	return response, nil
}

// AuthorizeMultiIssuerBatch is the old name of [Cedarling.AuthorizeWithTokensBatch].
//
// Deprecated: since 2.8.0, removed in 2.10.0: use [Cedarling.AuthorizeWithTokensBatch].
func (c *Cedarling) AuthorizeMultiIssuerBatch(request BatchAuthorizeMultiIssuerRequest) (BatchAuthorizeMultiIssuerResponse, error) {
	return c.AuthorizeWithTokensBatch(request)
}

func (c *Cedarling) PopLogs() []string {
	return internal.CallPopLogs(c.instance_id)
}

// Retrieves specific log by ID
func (c *Cedarling) GetLogById(id string) string {
	return internal.CallGetLogById(c.instance_id, id)
}

// Returns an array of log IDs
func (c *Cedarling) GetLogIds() []string {
	return internal.CallGetLogIds(c.instance_id)
}

// Retrieves specific log by tag i.e. "info"
func (c *Cedarling) GetLogsByTag(tag string) []string {
	return internal.CallGetLogsByTag(c.instance_id, tag)
}

// Retrieves specific log by request ID obtained from authorization request
func (c *Cedarling) GetLogsByRequestId(request_id string) []string {
	return internal.CallGetLogsByRequestId(c.instance_id, request_id)
}

// Retrieves specific log by request ID and tag
func (c *Cedarling) GetLogsByRequestIdAndTag(request_id string, tag string) []string {
	return internal.CallGetLogsByRequestIdAndTag(c.instance_id, request_id, tag)
}

// Closes the cedarling instance
func (c *Cedarling) ShutDown() {
	internal.CallShutDown(c.instance_id)
}

// PushDataCtx stores a value in the data store with an optional TTL.
// If ttl is nil or zero, the default TTL from configuration is used.
// The value can be any JSON-serializable Go value.
func (c *Cedarling) PushDataCtx(key string, value any, ttl *time.Duration) error {
	value_json, err := json.Marshal(value)
	if err != nil {
		return err
	}

	var ttl_nanos int64 = 0
	if ttl != nil && *ttl > 0 {
		// Use nanoseconds to preserve full sub-second precision
		ttl_nanos = ttl.Nanoseconds()
	}

	result := internal.CallPushDataCtx(c.instance_id, key, unsafeString(value_json), ttl_nanos)
	return result.Error()
}

// GetDataCtx retrieves a value from the data store by key.
// Returns nil if the key doesn't exist or the entry has expired.
func (c *Cedarling) GetDataCtx(key string) (any, error) {
	result := internal.CallGetDataCtx(c.instance_id, key)
	err := result.Error()
	if err != nil {
		return nil, err
	}

	json_value := result.JsonValue()
	if json_value == "" || json_value == "null" {
		return nil, nil
	}

	var value any
	err = json.Unmarshal(unsafeBytes(json_value), &value)
	if err != nil {
		return nil, err
	}

	return value, nil
}

// GetDataEntryCtx retrieves a data entry with full metadata by key.
// Returns a zero value DataEntry if the key doesn't exist or the entry has expired.
// Check if entry.Key is empty to determine if the entry was found.
func (c *Cedarling) GetDataEntryCtx(key string) (DataEntry, error) {
	result := internal.CallGetDataEntryCtx(c.instance_id, key)
	err := result.Error()
	if err != nil {
		return DataEntry{}, err
	}

	json_value := result.JsonValue()
	if json_value == "" || json_value == "null" {
		return DataEntry{}, nil
	}

	var entry DataEntry
	err = json.Unmarshal(unsafeBytes(json_value), &entry)
	if err != nil {
		return DataEntry{}, err
	}

	return entry, nil
}

// RemoveDataCtx removes a value from the data store by key.
// Returns true if the key existed and was removed, false otherwise.
func (c *Cedarling) RemoveDataCtx(key string) (bool, error) {
	result := internal.CallRemoveDataCtx(c.instance_id, key)
	err := result.Error()
	if err != nil {
		return false, err
	}

	json_value := result.JsonValue()
	if json_value == "" || json_value == "null" {
		return false, nil
	}

	var removed bool
	err = json.Unmarshal(unsafeBytes(json_value), &removed)
	if err != nil {
		return false, err
	}

	return removed, nil
}

// ClearDataCtx removes all entries from the data store.
func (c *Cedarling) ClearDataCtx() error {
	result := internal.CallClearDataCtx(c.instance_id)
	return result.Error()
}

// ListDataCtx returns all entries in the data store with their metadata.
func (c *Cedarling) ListDataCtx() ([]DataEntry, error) {
	result := internal.CallListDataCtx(c.instance_id)
	err := result.Error()
	if err != nil {
		return nil, err
	}

	json_value := result.JsonValue()
	if json_value == "" || json_value == "null" {
		return make([]DataEntry, 0), nil
	}

	var entries []DataEntry
	err = json.Unmarshal(unsafeBytes(json_value), &entries)
	if err != nil {
		return nil, err
	}

	return entries, nil
}

// GetStatsCtx returns statistics about the data store.
func (c *Cedarling) GetStatsCtx() (DataStoreStats, error) {
	result := internal.CallGetStatsCtx(c.instance_id)
	err := result.Error()
	if err != nil {
		return DataStoreStats{}, err
	}

	json_value := result.JsonValue()
	if json_value == "" || json_value == "null" {
		return DataStoreStats{}, nil
	}

	var stats DataStoreStats
	err = json.Unmarshal(unsafeBytes(json_value), &stats)
	if err != nil {
		return DataStoreStats{}, err
	}

	return stats, nil
}

// DrainMetrics is a destructive read: it returns the telemetry metrics
// and resets the counters for the next interval, so there should be a
// single consumer.
// Returns an error when metrics collection is disabled, or
// when the collector is owned by the Lock telemetry ticker.
func (c *Cedarling) DrainMetrics() (MetricsSnapshot, error) {
	result := internal.CallDrainMetrics(c.instance_id)
	err := result.Error()
	if err != nil {
		return MetricsSnapshot{}, err
	}

	jsonValue := result.JsonValue()
	if jsonValue == "" || jsonValue == "null" {
		return MetricsSnapshot{}, nil
	}

	var snapshot MetricsSnapshot
	err = json.Unmarshal(unsafeBytes(jsonValue), &snapshot)
	if err != nil {
		return MetricsSnapshot{}, err
	}

	return snapshot, nil
}

// IsTrustedIssuerLoadedByName returns true if the trusted issuer with the given name finished loading successfully.
func (c *Cedarling) IsTrustedIssuerLoadedByName(issuerName string) bool {
	return internal.CallIsTrustedIssuerLoadedByName(c.instance_id, issuerName)
}

// IsTrustedIssuerLoadedByIss returns true if the trusted issuer for the given JWT iss claim finished loading successfully.
func (c *Cedarling) IsTrustedIssuerLoadedByIss(issClaim string) bool {
	return internal.CallIsTrustedIssuerLoadedByIss(c.instance_id, issClaim)
}

// TotalIssuers returns the number of trusted issuers configured in the policy store.
func (c *Cedarling) TotalIssuers() uint {
	return internal.CallTotalIssuers(c.instance_id)
}

// PolicyStoreID returns the ID of the currently published policy store.
// The bool is false when the store carries no ID. The value is opaque and
// can change after a background refresh.
func (c *Cedarling) PolicyStoreID() (string, bool) {
	id := internal.CallPolicyStoreId(c.instance_id)
	return id, id != ""
}

// LoadedTrustedIssuersCount returns how many trusted issuers loaded successfully.
func (c *Cedarling) LoadedTrustedIssuersCount() uint {
	return internal.CallLoadedTrustedIssuersCount(c.instance_id)
}

// LoadedTrustedIssuerIds returns ids of successfully loaded trusted issuers.
func (c *Cedarling) LoadedTrustedIssuerIds() []string {
	return internal.CallLoadedTrustedIssuerIds(c.instance_id)
}

// FailedTrustedIssuerIds returns ids of trusted issuers that failed to load.
func (c *Cedarling) FailedTrustedIssuerIds() []string {
	return internal.CallFailedTrustedIssuerIds(c.instance_id)
}
