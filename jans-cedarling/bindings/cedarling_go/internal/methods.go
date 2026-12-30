package internal

import (
	"encoding/json"
	"errors"
)

var G2R = G2RCallImpl{}

func (ri *ResultInstance) Error() error {
	if ri.error == "" {
		return nil
	}
	return errors.New(ri.error)
}

func (r *Result) JsonValue() string {
	return r.value
}

func (r *Result) Error() error {
	if r.error == "" {
		return nil
	}
	return errors.New(r.error)
}

func NewInstance(bootstrap_config_raw map[string]interface{}) (uint, error) {
	bootstrap_config_raw_json_b, err := json.Marshal(bootstrap_config_raw)
	if err != nil {
		return 0, err
	}
	bootstrap_config_raw_json := string(bootstrap_config_raw_json_b)

	result := G2R.new_instance(&bootstrap_config_raw_json)

	return result.instance_id, result.Error()
}

func NewInstanceWithEnv(bootstrap_config_raw *map[string]interface{}) (uint, error) {
	bootstrap_config_raw_json_b, err := json.Marshal(bootstrap_config_raw)
	if err != nil {
		return 0, err
	}
	bootstrap_config_raw_json := string(bootstrap_config_raw_json_b)
	result := G2R.new_with_env_instance(&bootstrap_config_raw_json)
	return result.instance_id, result.Error()
}

func DropInstance(instance_id uint) {
	G2R.drop_instance(&instance_id)
}

// CallAuthorize and the calls below take the id of the custom policies, or nil for none.
func CallAuthorize(instance_id uint, custom_policies_id *uint, request_json string) Result {
	if custom_policies_id == nil {
		return G2R.authorize(&instance_id, &request_json)
	}
	return G2R.authorize_with_custom_policies(&instance_id, custom_policies_id, &request_json)
}

func CallAuthorizeMultiIssuer(instance_id uint, custom_policies_id *uint, request_json string) Result {
	if custom_policies_id == nil {
		return G2R.authorize_multi_issuer(&instance_id, &request_json)
	}
	return G2R.authorize_multi_issuer_with_custom_policies(&instance_id, custom_policies_id, &request_json)
}

func CallAuthorizeBatch(instance_id uint, custom_policies_id *uint, request_json string) Result {
	if custom_policies_id == nil {
		return G2R.authorize_batch(&instance_id, &request_json)
	}
	return G2R.authorize_batch_with_custom_policies(&instance_id, custom_policies_id, &request_json)
}

func CallAuthorizeMultiIssuerBatch(instance_id uint, custom_policies_id *uint, request_json string) Result {
	if custom_policies_id == nil {
		return G2R.authorize_multi_issuer_batch(&instance_id, &request_json)
	}
	return G2R.authorize_multi_issuer_batch_with_custom_policies(&instance_id, custom_policies_id, &request_json)
}

// CustomPoliciesResult is the id of compiled policies, or the error when ErrorKind is set.
type CustomPoliciesResult struct {
	ID        uint
	ErrorKind string
	SetID     string
	PolicyID  string
	Message   string
}

func CallCompileCustomPolicies(set_id string, policy_text string) CustomPoliciesResult {
	result := G2R.compile_custom_policies(&set_id, &policy_text)
	return CustomPoliciesResult{
		ID:        result.custom_policies_id,
		ErrorKind: result.error_kind,
		SetID:     result.set_id,
		PolicyID:  result.policy_id,
		Message:   result.error,
	}
}

func CallFreeCustomPolicies(custom_policies_id uint) {
	G2R.free_custom_policies(&custom_policies_id)
}

func CallPopLogs(instance_id uint) []string {
	logs := G2R.pop_logs(&instance_id)
	return logs
}

func CallGetLogById(instance_id uint, log_id string) string {
	result := G2R.get_log_by_id(&instance_id, &log_id)
	return result
}

func CallGetLogIds(instance_id uint) []string {
	log_ids := G2R.get_log_ids(&instance_id)
	return log_ids
}

func CallGetLogsByTag(instance_id uint, tag string) []string {
	logs := G2R.get_logs_by_tag(&instance_id, &tag)
	return logs
}

func CallGetLogsByRequestId(instance_id uint, request_id string) []string {
	logs := G2R.get_logs_by_request_id(&instance_id, &request_id)
	return logs
}

func CallGetLogsByRequestIdAndTag(instance_id uint, request_id string, tag string) []string {
	logs := G2R.get_logs_by_request_id_and_tag(&instance_id, &request_id, &tag)
	return logs
}

func CallShutDown(instance_id uint) {
	G2R.shut_down(&instance_id)
}

func CallPushDataCtx(instance_id uint, key string, value_json string, ttl_nanos int64) Result {
	result := G2R.push_data_ctx(&instance_id, &key, &value_json, &ttl_nanos)
	return result
}

func CallGetDataCtx(instance_id uint, key string) Result {
	result := G2R.get_data_ctx(&instance_id, &key)
	return result
}

func CallGetDataEntryCtx(instance_id uint, key string) Result {
	result := G2R.get_data_entry_ctx(&instance_id, &key)
	return result
}

func CallRemoveDataCtx(instance_id uint, key string) Result {
	result := G2R.remove_data_ctx(&instance_id, &key)
	return result
}

func CallClearDataCtx(instance_id uint) Result {
	result := G2R.clear_data_ctx(&instance_id)
	return result
}

func CallListDataCtx(instance_id uint) Result {
	result := G2R.list_data_ctx(&instance_id)
	return result
}

func CallGetStatsCtx(instance_id uint) Result {
	result := G2R.get_stats_ctx(&instance_id)
	return result
}

func CallDrainMetrics(instance_id uint) Result {
	result := G2R.drain_metrics(&instance_id)
	return result
}

func CallPolicyStoreId(instance_id uint) string { return G2R.policy_store_id(&instance_id) }

func CallIsTrustedIssuerLoadedByName(instance_id uint, issuerName string) bool {
	return G2R.is_trusted_issuer_loaded_by_name(&instance_id, &issuerName)
}

func CallIsTrustedIssuerLoadedByIss(instance_id uint, issClaim string) bool {
	return G2R.is_trusted_issuer_loaded_by_iss(&instance_id, &issClaim)
}

func CallTotalIssuers(instance_id uint) uint {
	return G2R.total_issuers(&instance_id)
}

func CallLoadedTrustedIssuersCount(instance_id uint) uint {
	return G2R.loaded_trusted_issuers_count(&instance_id)
}

func CallLoadedTrustedIssuerIds(instance_id uint) []string {
	return G2R.loaded_trusted_issuer_ids(&instance_id)
}

func CallFailedTrustedIssuerIds(instance_id uint) []string {
	return G2R.failed_trusted_issuer_ids(&instance_id)
}