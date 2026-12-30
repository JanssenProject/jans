/*
 * This software is available under the Apache-2.0 license. 
 * See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
 *
 * Copyright (c) 2025, Gluu, Inc. 
 */

 #include<stdio.h>
 #include<stdlib.h>
 #include<string.h>
 #include<assert.h>
 
 #include "../target/include/cedarling_c.h"

static int count_occurrences(const char* haystack, const char* needle) {
    int count = 0;
    size_t needle_len = strlen(needle);
    const char* p = haystack;
    while ((p = strstr(p, needle)) != NULL) {
        count++;
        p += needle_len;
    }
    return count;
}
 
// Test configuration - uses policy-store_ok_2.yaml for unsigned authorization
const char* TEST_CONFIG = "{\n"
    "    \"CEDARLING_APPLICATION_NAME\": \"TestApp\",\n"
    "    \"CEDARLING_JWT_SIG_VALIDATION\": \"disabled\",\n"
    "    \"CEDARLING_JWT_STATUS_VALIDATION\": \"disabled\",\n"
    "    \"CEDARLING_LOG_TYPE\": \"std_out\",\n"
    "    \"CEDARLING_LOG_TTL\": 60,\n"
    "    \"CEDARLING_LOG_LEVEL\": \"DEBUG\",\n"
    "    \"CEDARLING_POLICY_STORE_LOCAL_FN\": \"../../../test_files/policy-store_ok_2.yaml\"\n"
    "}";
 
 static int test_run=0;
 static int test_passed=0;
 
 #define TEST_ASSERT(condition,message) do {\
 test_run++;\
 if (condition){\
     test_passed++;\
     printf(" [PASS] %s\n", message);\
 }else{\
     printf(" [FAIL] %s\n", message);\
    char* error = cedarling_get_last_error();\
     if (error) {\
         printf(" Error: %s\n", error);\
        cedarling_free_string(error);\
     }\
 }} while(0);
 
 
 void test_initialization(){
     printf("\nTEST: Library Initialization\n");
     printf("==============================\n");
 
     int result=cedarling_init();
     TEST_ASSERT(result==0,"Library Initialization");
 
     const char* version=cedarling_version();
     TEST_ASSERT(version!=NULL,"Version string available");
     TEST_ASSERT(strlen(version)>0,"Version string not empty");
 
     printf(" Version: %s\n",version);
 }
 
 void test_instance_creation(){
     printf("\nTest: Instance Creation\n");
     printf("=========================\n");
 
     CedarlingInstanceResult result;
     // Test valid configuration
     int ret = cedarling_new(TEST_CONFIG,&result);
 
     TEST_ASSERT(ret==0,"Create instance with valid config");
    TEST_ASSERT(result.instance_id>0,"Instance ID is valid");
    TEST_ASSERT(result.error_message==NULL,"No error message on success");
 
    uint64_t instance_id=result.instance_id;
     cedarling_free_instance_result(&result);
 
     // Test invalid configuration
     ret = cedarling_new("{invalid json}",&result);
     TEST_ASSERT(ret!=0,"Reject invalid JSON config");
    TEST_ASSERT(result.instance_id==0,"No Instance ID on error");
    TEST_ASSERT(result.error_message!=NULL,"Error message on provided");
 
     cedarling_free_instance_result(&result);
 
     // Test NULL parameters
     ret = cedarling_new(NULL,&result);
     TEST_ASSERT(ret!=0,"Reject NULL config");
 
     ret=cedarling_new(TEST_CONFIG,NULL);
     TEST_ASSERT(ret!=0,"Reject NULL result pointer");
 
     // Clean up
     cedarling_drop(instance_id);
 }
 
 void test_instance_with_env(){
     printf("\nTest: Instance Creation with Environment\n");
     printf("==========================================\n");
 
     CedarlingInstanceResult result;
 
     // Test with NULL config (environment only)
     int ret=cedarling_new_with_env(NULL,&result);
     // This might fail if environment variables are not set, which is expected
     if(ret==0){
        TEST_ASSERT(result.instance_id>0,"Instance created from environment");
        cedarling_drop(result.instance_id);
     }else{
        TEST_ASSERT(result.error_message!=NULL,"Error message for env failure");
         printf(" Note: Environment creation failed (expected if env vars not set)\n");
     }
     cedarling_free_instance_result(&result);
 
     // Test with a valid JSON config
     ret=cedarling_new_with_env(TEST_CONFIG,&result);
     TEST_ASSERT(ret==0,"Create instance with JSON config");
     if(ret==0){
        cedarling_drop(result.instance_id);
     }
     cedarling_free_instance_result(&result);
 }
 
void test_authorization(){
    printf("\nTest: Unsigned Authorization\n");
    printf("=============================\n");

    CedarlingInstanceResult instance_result;

    int ret=cedarling_new(TEST_CONFIG, &instance_result);
    if(ret!=0){
        printf("[FAIL] Failed to create instance for authorization tests\n");
        cedarling_free_instance_result(&instance_result);
        return;
    }

   uint64_t instance_id=instance_result.instance_id;
    cedarling_free_instance_result(&instance_result);

    // Test valid unsigned authorization request with TestPrincipal1
    // Uses TestPrincipal1 entity type from policy-store_ok_2.yaml
    // Policy permits when principal.is_ok == true
    // RequestUnsigned uses singular "principal" key (not "principals" array).
    const char* valid_request = "{\n"
        "    \"principal\": {\n"
        "        \"cedar_entity_mapping\": {\n"
        "            \"entity_type\": \"Jans::TestPrincipal1\",\n"
        "            \"id\": \"test_principal_1\"\n"
        "        },\n"
        "        \"is_ok\": true\n"
        "    },\n"
        "    \"action\": \"Jans::Action::\\\"UpdateForTestPrincipals\\\"\",\n"
        "    \"resource\": {\n"
        "        \"cedar_entity_mapping\": {\n"
        "            \"entity_type\": \"Jans::Issue\",\n"
        "            \"id\": \"random_id\"\n"
        "        },\n"
        "        \"org_id\": \"some_long_id\",\n"
        "        \"country\": \"US\"\n"
        "    },\n"
        "    \"context\": {}\n"
        "}";

    CedarlingResult auth_result;

    ret=cedarling_authorize(instance_id,valid_request,&auth_result);

    // Test the authorization result
    TEST_ASSERT(ret==0,"Authorization request executed successfully");
    if(ret==0){
       TEST_ASSERT(auth_result.data!=NULL,"Authorization result data provided");

       char* result_str = auth_result.data;
        printf(" Authorization result: %.200s...\n", result_str);

        // With is_ok=true the Cedar policy permits the request.
        // AuthorizeResult is a single-response struct: top-level "decision":true and
        // response.decision == "allow".  There is no per-principal breakdown.
        TEST_ASSERT(strstr(result_str, "\"decision\":true") != NULL,
                   "Top-level decision should be true (allow)");
        TEST_ASSERT(strstr(result_str, "\"decision\":\"allow\"") != NULL,
                   "Cedar response decision should be allow");
    }else{
       printf(" Authorization error: %s\n", auth_result.error_message ? auth_result.error_message : "unknown");
    }
    cedarling_free_result(&auth_result);

    // The deprecated cedarling_authorize_unsigned gives the same decision.
    CedarlingResult new_result;
    CedarlingResult old_result;
    int new_ret = cedarling_authorize(instance_id, valid_request, &new_result);
#pragma GCC diagnostic push
#pragma GCC diagnostic ignored "-Wdeprecated-declarations"
    int old_ret = cedarling_authorize_unsigned(instance_id, valid_request, &old_result);
#pragma GCC diagnostic pop
    TEST_ASSERT(new_ret == 0 && old_ret == 0,
                "cedarling_authorize and deprecated cedarling_authorize_unsigned both succeed");
    if (new_ret == 0 && old_ret == 0) {
        TEST_ASSERT((strstr(new_result.data, "\"decision\":true") != NULL)
                        == (strstr(old_result.data, "\"decision\":true") != NULL),
                    "cedarling_authorize and cedarling_authorize_unsigned agree on the decision");
    }
    cedarling_free_result(&new_result);
    cedarling_free_result(&old_result);

    // Test invalid JSON request
    ret=cedarling_authorize(instance_id,"{Invalid Json}",&auth_result);
    TEST_ASSERT(ret!=0,"Reject invalid JSON request");
    TEST_ASSERT(auth_result.error_message!=NULL,"Error message for invalid JSON");
    cedarling_free_result(&auth_result);

    // Test NULL parameters
    ret=cedarling_authorize(instance_id,NULL,&auth_result);
    TEST_ASSERT(ret!=0,"Reject NULL request");
    ret=cedarling_authorize(instance_id,valid_request,NULL);
    TEST_ASSERT(ret!=0,"Reject NULL result pointer");

    // Test invalid instance ID
    ret=cedarling_authorize(99999,valid_request,&auth_result);
    TEST_ASSERT(ret!=0,"Reject invalid instance ID");
    cedarling_free_result(&auth_result);

    // Clean up
    cedarling_drop(instance_id);
}

void test_context_data_api(void) {
    printf("\nTest: Context Data API\n");
    printf("======================\n");

    CedarlingInstanceResult instance_result;
    int ret = cedarling_new(TEST_CONFIG, &instance_result);
    if (ret != 0) {
        printf("[FAIL] Failed to create instance for context data tests\n");
        cedarling_free_instance_result(&instance_result);
        return;
    }

    uint64_t instance_id = instance_result.instance_id;
    cedarling_free_instance_result(&instance_result);

    CedarlingResult r;

    ret = cedarling_context_push(instance_id, "c_test_key", "{\"x\":42}", 3600, &r);
    TEST_ASSERT(ret == 0, "context_push succeeds with TTL");
    TEST_ASSERT(r.data != NULL, "context_push returns data pointer");
    cedarling_free_result(&r);

    ret = cedarling_context_push(instance_id, "c_test_key", "not json", 0, &r);
    TEST_ASSERT(ret != 0, "context_push rejects invalid value JSON");
    cedarling_free_result(&r);

    ret = cedarling_context_push(instance_id, "", "{}", 0, &r);
    TEST_ASSERT(ret != 0, "context_push rejects empty key");
    /* CedarlingErrorCode::InvalidArgument == 1 (see cedarling_c.h) */
    TEST_ASSERT((int)r.error_code == 1, "empty key maps to InvalidArgument");
    cedarling_free_result(&r);

    ret = cedarling_context_get(instance_id, "c_test_key", &r);
    TEST_ASSERT(ret == 0, "context_get succeeds");
    if (ret == 0 && r.data != NULL) {
        TEST_ASSERT(strstr((char*)r.data, "42") != NULL, "context_get JSON contains pushed value");
    }
    cedarling_free_result(&r);

    ret = cedarling_context_get_entry(instance_id, "c_test_key", &r);
    TEST_ASSERT(ret == 0, "context_get_entry succeeds");
    if (ret == 0 && r.data != NULL) {
        TEST_ASSERT(strstr((char*)r.data, "c_test_key") != NULL,
                    "context_get_entry JSON includes key");
        TEST_ASSERT(strstr((char*)r.data, "access_count") != NULL,
                    "context_get_entry JSON includes access_count");
        TEST_ASSERT(strstr((char*)r.data, "data_type") != NULL,
                    "context_get_entry JSON includes data_type");
        TEST_ASSERT(strstr((char*)r.data, "42") != NULL,
                    "context_get_entry JSON includes value");
    }
    cedarling_free_result(&r);

    ret = cedarling_context_get(instance_id, "no_such_context_key", &r);
    TEST_ASSERT(ret == 0, "context_get missing key returns success code");
    if (ret == 0 && r.data != NULL) {
        TEST_ASSERT(strcmp((char*)r.data, "null") == 0, "context_get missing key returns null JSON");
    }
    cedarling_free_result(&r);

    ret = cedarling_context_get_entry(instance_id, "no_such_context_key", &r);
    TEST_ASSERT(ret == 0, "context_get_entry missing key returns success code");
    if (ret == 0 && r.data != NULL) {
        TEST_ASSERT(strcmp((char*)r.data, "null") == 0,
                    "context_get_entry missing key returns null JSON");
    }
    cedarling_free_result(&r);

    ret = cedarling_context_list(instance_id, &r);
    TEST_ASSERT(ret == 0, "context_list succeeds");
    if (ret == 0 && r.data != NULL) {
        TEST_ASSERT(strstr((char*)r.data, "c_test_key") != NULL, "context_list JSON includes key");
    }
    cedarling_free_result(&r);

    ret = cedarling_context_stats(instance_id, &r);
    TEST_ASSERT(ret == 0, "context_stats succeeds");
    if (ret == 0 && r.data != NULL) {
        TEST_ASSERT(strstr((char*)r.data, "entry_count") != NULL, "context_stats JSON has entry_count");
    }
    cedarling_free_result(&r);

    ret = cedarling_context_remove(instance_id, "c_test_key", &r);
    TEST_ASSERT(ret == 0, "context_remove succeeds");
    if (ret == 0 && r.data != NULL) {
        TEST_ASSERT(strstr((char*)r.data, "true") != NULL, "context_remove reports removed");
    }
    cedarling_free_result(&r);

    ret = cedarling_context_remove(instance_id, "c_test_key", &r);
    TEST_ASSERT(ret == 0, "context_remove on missing key still succeeds");
    if (ret == 0 && r.data != NULL) {
        TEST_ASSERT(strstr((char*)r.data, "false") != NULL, "context_remove reports not removed");
    }
    cedarling_free_result(&r);

    ret = cedarling_context_push(instance_id, "k2", "{}", 0, &r);
    TEST_ASSERT(ret == 0, "context_push for clear test");
    cedarling_free_result(&r);

    ret = cedarling_context_clear(instance_id, &r);
    TEST_ASSERT(ret == 0, "context_clear succeeds");
    cedarling_free_result(&r);

    ret = cedarling_context_list(instance_id, &r);
    TEST_ASSERT(ret == 0, "context_list after clear succeeds");
    if (ret == 0 && r.data != NULL) {
        TEST_ASSERT(strcmp((char*)r.data, "[]") == 0, "context_list is empty array after clear");
    }
    cedarling_free_result(&r);

    ret = cedarling_context_push(instance_id, "k", "{}", 0, NULL);
    TEST_ASSERT(ret != 0, "context_push rejects NULL result");

    ret = cedarling_context_get(instance_id, "k", NULL);
    TEST_ASSERT(ret != 0, "context_get rejects NULL result");

    ret = cedarling_context_get_entry(instance_id, "k", NULL);
    TEST_ASSERT(ret != 0, "context_get_entry rejects NULL result");

    ret = cedarling_context_remove(instance_id, "k", NULL);
    TEST_ASSERT(ret != 0, "context_remove rejects NULL result");

    ret = cedarling_context_clear(instance_id, NULL);
    TEST_ASSERT(ret != 0, "context_clear rejects NULL result");

    ret = cedarling_context_list(instance_id, NULL);
    TEST_ASSERT(ret != 0, "context_list rejects NULL result");

    ret = cedarling_context_stats(instance_id, NULL);
    TEST_ASSERT(ret != 0, "context_stats rejects NULL result");

    ret = cedarling_context_push(instance_id, NULL, "{}", 0, &r);
    TEST_ASSERT(ret != 0, "context_push rejects NULL key");
    cedarling_free_result(&r);

    ret = cedarling_context_push(instance_id, "k", NULL, 0, &r);
    TEST_ASSERT(ret != 0, "context_push rejects NULL value_json");
    cedarling_free_result(&r);

    ret = cedarling_context_get(instance_id, NULL, &r);
    TEST_ASSERT(ret != 0, "context_get rejects NULL key");
    cedarling_free_result(&r);

    ret = cedarling_context_get_entry(instance_id, NULL, &r);
    TEST_ASSERT(ret != 0, "context_get_entry rejects NULL key");
    cedarling_free_result(&r);

    ret = cedarling_context_remove(instance_id, NULL, &r);
    TEST_ASSERT(ret != 0, "context_remove rejects NULL key");
    cedarling_free_result(&r);

    ret = cedarling_context_push(99999, "k", "{}", 0, &r);
    TEST_ASSERT(ret != 0, "context_push rejects invalid instance id");
    cedarling_free_result(&r);

    ret = cedarling_context_get_entry(99999, "k", &r);
    TEST_ASSERT(ret != 0, "context_get_entry rejects invalid instance id");
    cedarling_free_result(&r);

    cedarling_drop(instance_id);
}
 
 void test_logging_functions(){
     printf("\nTest: Logging Functions\n");
     printf("=========================\n");
 
     CedarlingInstanceResult instance_result;
 
     int ret=cedarling_new(TEST_CONFIG,&instance_result);
     if(ret!=0){
         printf("[FAIL] Failed to create instance for logging tests\n");
         cedarling_free_instance_result(&instance_result);
         return;
     }
    uint64_t instance_id=instance_result.instance_id;
     cedarling_free_instance_result(&instance_result);
 
     // Test get log IDs
     CedarlingStringArray log_ids;
     ret=cedarling_get_log_ids(instance_id,&log_ids);
     TEST_ASSERT(ret==0,"Get log IDs function executes");
    // TEST_ASSERT(log_ids.count >= 0, "Log IDs count is valid");
    printf(" Found %zu log IDs\n", log_ids.count);
     cedarling_free_string_array(&log_ids);
 
     // Test pop logs
     CedarlingStringArray logs;
     ret=cedarling_pop_logs(instance_id,&logs);
     TEST_ASSERT(ret==0,"Pop logs function executes");
    // TEST_ASSERT(logs.count >= 0, "Logs count is valid");
    printf(" Found %zu logs\n", logs.count);
     cedarling_free_string_array(&logs);
 
     // Test get logs by Tag
     ret=cedarling_get_logs_by_tag(instance_id, "test_tag", &logs);
     TEST_ASSERT(ret==0,"Get logs by tag function executes");
     cedarling_free_string_array(&logs);
 
     // Test get logs by request ID
     ret=cedarling_get_logs_by_request_id(instance_id,"test_request_id", &logs);
     TEST_ASSERT(ret==0,"Get logs by request ID function executes");
     cedarling_free_string_array(&logs);
 
     // Test get log request ID and Tag
     ret=cedarling_get_logs_by_request_id_and_tag(instance_id,"test_request_id", "test_tag", &logs);
     TEST_ASSERT(ret==0,"Get logs by request ID and tag function executes");
     cedarling_free_string_array(&logs);
 
     // Test get log by ID — unknown id is an error, not empty success
     CedarlingResult log_result;
     ret = cedarling_get_log_by_id(instance_id, "nonexistent_log_id_xyz", &log_result);
     TEST_ASSERT(ret != 0, "Get log by ID returns error for unknown id");
     TEST_ASSERT(log_result.data == NULL, "No log data for unknown id");
     TEST_ASSERT(log_result.error_message != NULL, "Error message for unknown id");
     TEST_ASSERT(log_result.error_code == KEY_NOT_FOUND, "Unknown log id uses KeyNotFound, not InstanceNotFound");
     cedarling_free_result(&log_result);

     // If any logs remain, get by id succeeds for a real id
     ret = cedarling_get_log_ids(instance_id, &log_ids);
     TEST_ASSERT(ret == 0, "Get log IDs for get_log_by_id success path");
     if (log_ids.count > 0 && log_ids.items != NULL && log_ids.items[0] != NULL) {
         ret = cedarling_get_log_by_id(instance_id, log_ids.items[0], &log_result);
         TEST_ASSERT(ret == 0, "Get log by ID with real id succeeds");
         TEST_ASSERT(log_result.data != NULL, "Log data is not NULL for real id");
         printf(" Log data: %.200s...\n", (char*)log_result.data);
         cedarling_free_result(&log_result);
     }
     cedarling_free_string_array(&log_ids);
 
     // Test with invalid instance ID
    ret=cedarling_get_log_ids(99999, &logs);
    TEST_ASSERT(ret!=0,"Reject invalid instance ID for get log IDs");
    TEST_ASSERT(logs.count == 0, "No log IDs for invalid instance");
     cedarling_free_string_array(&logs);
 
    ret=cedarling_pop_logs(99999, &logs);
    TEST_ASSERT(ret!=0,"Reject invalid instance ID for pop logs");
    TEST_ASSERT(logs.count == 0, "No log IDs for invalid instance");
     cedarling_free_string_array(&logs);
 
    ret=cedarling_get_logs_by_tag(99999, "test_tag", &logs);
    TEST_ASSERT(ret!=0,"Reject invalid instance ID for get logs by tag");
    TEST_ASSERT(logs.count == 0, "No log IDs for invalid instance");
     cedarling_free_string_array(&logs);
 
    ret=cedarling_get_logs_by_request_id(99999, "test_request_id", &logs);
    TEST_ASSERT(ret!=0,"Reject invalid instance ID for get logs by request ID");
    TEST_ASSERT(logs.count == 0, "No log IDs for invalid instance");
     cedarling_free_string_array(&logs);
 
    ret=cedarling_get_logs_by_request_id_and_tag(99999, "test_request_id", "test_tag", &logs);
    TEST_ASSERT(ret!=0,"Reject invalid instance ID for get logs by request ID and tag");
    TEST_ASSERT(logs.count == 0, "No log IDs for invalid instance");
     cedarling_free_string_array(&logs);
 
     ret=cedarling_get_log_by_id(99999, "test_log_id", &log_result);
     TEST_ASSERT(ret!=0,"Reject invalid instance ID for get log by ID");
   TEST_ASSERT(log_result.data == NULL, "No log data for invalid instance");
   TEST_ASSERT(log_result.error_message != NULL, "Error message provided for invalid instance");
     TEST_ASSERT(log_result.error_code == INSTANCE_NOT_FOUND, "Invalid instance uses InstanceNotFound");
     cedarling_free_result(&log_result);
 
     // Clean up
     cedarling_drop(instance_id);
 }
 
void test_trusted_issuer_loading_info() {
    printf("\nTest: Trusted Issuer Loading Info\n");
    printf("===================================\n");

    CedarlingInstanceResult instance_result;
    int ret = cedarling_new(TEST_CONFIG, &instance_result);
    if (ret != 0) {
        printf("[FAIL] Failed to create instance for trusted issuer tests\n");
        cedarling_free_instance_result(&instance_result);
        return;
    }

   uint64_t instance_id = instance_result.instance_id;
    cedarling_free_instance_result(&instance_result);

    bool loaded_by_name = true;
    ret = cedarling_is_trusted_issuer_loaded_by_name(instance_id, "missing_issuer", &loaded_by_name);
    TEST_ASSERT(ret == 0, "Trusted issuer by name call succeeds");
    TEST_ASSERT(loaded_by_name == false, "Trusted issuer by name returns false for missing issuer");

    bool loaded_by_iss = true;
    ret = cedarling_is_trusted_issuer_loaded_by_iss(instance_id, "https://missing.example.org", &loaded_by_iss);
    TEST_ASSERT(ret == 0, "Trusted issuer by iss call succeeds");
    TEST_ASSERT(loaded_by_iss == false, "Trusted issuer by iss returns false for missing issuer");

    size_t total = 0;
    size_t loaded_count = 0;
    ret = cedarling_total_issuers(instance_id, &total);
    TEST_ASSERT(ret == 0, "Total issuers call succeeds");
    ret = cedarling_loaded_trusted_issuers_count(instance_id, &loaded_count);
    TEST_ASSERT(ret == 0, "Loaded trusted issuers count call succeeds");
    TEST_ASSERT(total >= loaded_count, "Total issuers is greater than or equal to loaded count");

    CedarlingStringArray loaded_ids;
    ret = cedarling_loaded_trusted_issuer_ids(instance_id, &loaded_ids);
    TEST_ASSERT(ret == 0, "Get loaded trusted issuer IDs executes");
   TEST_ASSERT(loaded_ids.count == loaded_count, "Loaded IDs count matches loaded trusted issuers count");
    cedarling_free_string_array(&loaded_ids);

    CedarlingStringArray failed_ids;
    ret = cedarling_failed_trusted_issuer_ids(instance_id, &failed_ids);
    TEST_ASSERT(ret == 0, "Get failed trusted issuer IDs executes");
   TEST_ASSERT(total == loaded_count + failed_ids.count, "Total issuers equals loaded + failed issuer counts");
    cedarling_free_string_array(&failed_ids);

    // NULL parameter handling for issuer lookup methods
    loaded_by_name = true;
    ret = cedarling_is_trusted_issuer_loaded_by_name(instance_id, NULL, &loaded_by_name);
    TEST_ASSERT(ret != 0, "Reject NULL issuer_id parameter");
    TEST_ASSERT(loaded_by_name == false, "Output reset on NULL issuer_id");

    loaded_by_iss = true;
    ret = cedarling_is_trusted_issuer_loaded_by_iss(instance_id, NULL, &loaded_by_iss);
    TEST_ASSERT(ret != 0, "Reject NULL iss_claim parameter");
    TEST_ASSERT(loaded_by_iss == false, "Output reset on NULL iss_claim");

    // Invalid instance handling
    loaded_by_name = true;
    ret = cedarling_is_trusted_issuer_loaded_by_name(99999, "any", &loaded_by_name);
    TEST_ASSERT(ret != 0, "Invalid instance is rejected for issuer-by-name lookup");
    TEST_ASSERT(loaded_by_name == false, "Invalid instance returns false for issuer-by-name lookup");

    loaded_by_iss = true;
    ret = cedarling_is_trusted_issuer_loaded_by_iss(99999, "https://example.org", &loaded_by_iss);
    TEST_ASSERT(ret != 0, "Invalid instance is rejected for issuer-by-iss lookup");
    TEST_ASSERT(loaded_by_iss == false, "Invalid instance returns false for issuer-by-iss lookup");

    total = 999;
    ret = cedarling_total_issuers(99999, &total);
    TEST_ASSERT(ret != 0, "Invalid instance rejects total issuers");
    TEST_ASSERT(total == 0, "Invalid instance resets total issuers output to 0");

    loaded_count = 999;
    ret = cedarling_loaded_trusted_issuers_count(99999, &loaded_count);
    TEST_ASSERT(ret != 0, "Invalid instance rejects loaded issuers count");
    TEST_ASSERT(loaded_count == 0, "Invalid instance resets loaded issuers count output to 0");

    ret = cedarling_is_trusted_issuer_loaded_by_name(instance_id, "any", NULL);
    TEST_ASSERT(ret != 0, "Reject NULL out_result for issuer-by-name lookup");

    ret = cedarling_is_trusted_issuer_loaded_by_iss(instance_id, "https://example.org", NULL);
    TEST_ASSERT(ret != 0, "Reject NULL out_result for issuer-by-iss lookup");

    ret = cedarling_total_issuers(instance_id, NULL);
    TEST_ASSERT(ret != 0, "Reject NULL out_count for total issuers");

    ret = cedarling_loaded_trusted_issuers_count(instance_id, NULL);
    TEST_ASSERT(ret != 0, "Reject NULL out_count for loaded issuers count");

    ret = cedarling_loaded_trusted_issuer_ids(99999, &loaded_ids);
    TEST_ASSERT(ret != 0, "Loaded trusted issuer IDs rejects invalid instance");
   TEST_ASSERT(loaded_ids.count == 0, "No loaded trusted issuer IDs for invalid instance");
    cedarling_free_string_array(&loaded_ids);

    ret = cedarling_failed_trusted_issuer_ids(99999, &failed_ids);
    TEST_ASSERT(ret != 0, "Failed trusted issuer IDs rejects invalid instance");
   TEST_ASSERT(failed_ids.count == 0, "No failed trusted issuer IDs for invalid instance");
    cedarling_free_string_array(&failed_ids);

    // NULL result pointers for array-returning methods
    ret = cedarling_loaded_trusted_issuer_ids(instance_id, NULL);
    TEST_ASSERT(ret != 0, "Reject NULL result pointer for loaded trusted issuer IDs");

    ret = cedarling_failed_trusted_issuer_ids(instance_id, NULL);
    TEST_ASSERT(ret != 0, "Reject NULL result pointer for failed trusted issuer IDs");

    cedarling_drop(instance_id);
}

void test_policy_store_id(void) {
    printf("\nTest: Policy Store ID\n");
    printf("=======================\n");

    CedarlingInstanceResult instance_result;
    int ret = cedarling_new(TEST_CONFIG, &instance_result);
    if (ret != 0) {
        printf("[FAIL] Failed to create instance for policy store ID tests\n");
        cedarling_free_instance_result(&instance_result);
        return;
    }

    uint64_t instance_id = instance_result.instance_id;
    cedarling_free_instance_result(&instance_result);

    // Legacy YAML store reports the policy_stores map key
    char* id = NULL;
    ret = cedarling_get_policy_store_id(instance_id, &id);
    TEST_ASSERT(ret == 0, "Get policy store ID succeeds");
    TEST_ASSERT(id != NULL && strcmp(id, "a1bf93115de86de760ee0bea1d529b521489e5a11747") == 0,
        "Policy store ID equals policy_stores map key");
    cedarling_free_string(id);

    id = (char*)"sentinel";
    ret = cedarling_get_policy_store_id(99999, &id);
    TEST_ASSERT(ret != 0, "Invalid instance rejects policy store ID");
    TEST_ASSERT(id == NULL, "Invalid instance resets policy store ID output to NULL");

    ret = cedarling_get_policy_store_id(instance_id, NULL);
    TEST_ASSERT(ret != 0, "Reject NULL out_id for policy store ID");

    cedarling_drop(instance_id);
}

// The signature properties pass through the C JSON config: a YAML store
// cannot be signed, so enforcing the check must fail at init.
void test_sigstore_enforce_requires_cjar(void) {
    printf("\nTest: Policy Store Signature Check\n");
    printf("====================================\n");

    const char* config = "{\n"
        "    \"CEDARLING_APPLICATION_NAME\": \"TestApp\",\n"
        "    \"CEDARLING_LOG_TYPE\": \"off\",\n"
        "    \"CEDARLING_POLICY_STORE_LOCAL_FN\": \"../../../test_files/policy-store_ok_2.yaml\",\n"
        "    \"CEDARLING_POLICY_STORE_SIGSTORE_MODE\": \"enforce\",\n"
        "    \"CEDARLING_POLICY_STORE_SIGSTORE_CERT_IDENTITY\": \"signer@example.com\",\n"
        "    \"CEDARLING_POLICY_STORE_SIGSTORE_CERT_OIDC_ISSUER\": \"https://accounts.google.com\"\n"
        "}";

    CedarlingInstanceResult result;
    int ret = cedarling_new(config, &result);
    TEST_ASSERT(ret != 0, "Reject signature enforcement for a YAML policy store");
    TEST_ASSERT(result.error_message != NULL
        && strstr(result.error_message, "is not a `.cjar` archive") != NULL,
        "Error says the policy store is not a .cjar archive");
    cedarling_free_instance_result(&result);
}

 void test_memory_management(){
     printf("\nTest: Memory Management\n");
     printf("=========================\n");
 
     // Test string freeing (should not crash)
     char* test_str=NULL;
     cedarling_free_string(test_str);
     TEST_ASSERT(1,"Free NULL string pointer");
 
     // Test Array freeing (should not crash)
     CedarlingStringArray empty_array = {NULL, 0};
     cedarling_free_string_array(&empty_array);
     TEST_ASSERT(1,"Free empty string array");
 
     // Test result freeing (should not crash)
     CedarlingResult empty_result = {0, NULL, NULL};
     cedarling_free_result(&empty_result);
     TEST_ASSERT(1,"Free empty result");
 
     // Test instance result freeing (should not crash)
     CedarlingInstanceResult empty_instance_result = {0, 0, NULL};
     cedarling_free_instance_result(&empty_instance_result);
     TEST_ASSERT(1,"Free empty instance result");
 }
 
 void test_error_handling(){
     printf("\nTest: Error Handling\n");
     printf("======================\n");
 
     cedarling_clear_last_error();
    char* error = cedarling_get_last_error();
     TEST_ASSERT(error == NULL, "No error after clear");
 
     // Trigger an error — detail is in CedarlingInstanceResult, not duplicated in get_last_error
     CedarlingInstanceResult result;
     int bad_ret = cedarling_new("{invalid}", &result);
     TEST_ASSERT(bad_ret != 0, "Invalid JSON config rejected");
     TEST_ASSERT(result.error_message != NULL, "Error message in result struct after failure");
     if (result.error_message) {
         TEST_ASSERT(strlen(result.error_message) > 0, "Result error message is not empty");
         printf(" Error message: %s\n", result.error_message);
     }
     error = cedarling_get_last_error();
     TEST_ASSERT(error == NULL, "get_last_error not duplicated for instance result errors");
     if (error) {
         cedarling_free_string(error);
     }
 
     cedarling_free_instance_result(&result);
 
     // Clear error
     cedarling_clear_last_error();
     error = cedarling_get_last_error();
     TEST_ASSERT(error == NULL, "Error cleared successfully");
 }
 
 void test_instance_lifecycle(){
     printf("\nTest: Instance Lifecycle\n");
     printf("=========================\n");
 
     // Create an instance
     CedarlingInstanceResult result;
     int ret = cedarling_new(TEST_CONFIG, &result);
     TEST_ASSERT(ret == 0, "Create instance successfully");
 
     if(ret!=0){
         cedarling_free_instance_result(&result);
         return;
     }
 
    uint64_t instance_id = result.instance_id;
     cedarling_free_instance_result(&result);
 
     // Shutdown the instance (also removes it from the registry)
     ret = cedarling_shutdown(instance_id);
     TEST_ASSERT(ret == 0, "Shutdown instance successfully");
 
     // Drop after shutdown should return InstanceNotFound since shutdown already removed it
     ret = cedarling_drop(instance_id);
     TEST_ASSERT(ret == INSTANCE_NOT_FOUND, "Drop after shutdown returns InstanceNotFound");
 
     // Try to use dropped instance (should fail gracefully)
     CedarlingStringArray logs;
    ret=cedarling_get_log_ids(instance_id, &logs);
    TEST_ASSERT(ret!=0,"Dropped instance reports not found");
    TEST_ASSERT(logs.count == 0, "No logs from dropped instance");
     cedarling_free_string_array(&logs);
 
 }
 
void test_authorize_unsigned_batch(void) {
    printf("\nTest: Unsigned Batch Authorization\n");
    printf("===================================\n");

    CedarlingInstanceResult instance_result;
    int ret = cedarling_new(TEST_CONFIG, &instance_result);
    if (ret != 0 || instance_result.instance_id == 0) {
        TEST_ASSERT(0, "Failed to create instance for batch test");
        cedarling_free_instance_result(&instance_result);
        return;
    }
    uint64_t instance_id = instance_result.instance_id;
    cedarling_free_instance_result(&instance_result);

    // N=3 items, same allowing principal + action + resource.
    const char* valid_batch =
        "{\n"
        "  \"principal\": {\n"
        "    \"cedar_entity_mapping\": {\"entity_type\": \"Jans::TestPrincipal1\", \"id\": \"test_principal_1\"},\n"
        "    \"is_ok\": true\n"
        "  },\n"
        "  \"items\": [\n"
        "    {\n"
        "      \"resource\": {\"cedar_entity_mapping\": {\"entity_type\": \"Jans::Issue\", \"id\": \"a\"}, \"org_id\": \"some_long_id\", \"country\": \"US\"},\n"
        "      \"action\": \"Jans::Action::\\\"UpdateForTestPrincipals\\\"\",\n"
        "      \"context\": {}\n"
        "    },\n"
        "    {\n"
        "      \"resource\": {\"cedar_entity_mapping\": {\"entity_type\": \"Jans::Issue\", \"id\": \"b\"}, \"org_id\": \"some_long_id\", \"country\": \"US\"},\n"
        "      \"action\": \"Jans::Action::\\\"UpdateForTestPrincipals\\\"\",\n"
        "      \"context\": {}\n"
        "    },\n"
        "    {\n"
        "      \"resource\": {\"cedar_entity_mapping\": {\"entity_type\": \"Jans::Issue\", \"id\": \"c\"}, \"org_id\": \"some_long_id\", \"country\": \"US\"},\n"
        "      \"action\": \"Jans::Action::\\\"UpdateForTestPrincipals\\\"\",\n"
        "      \"context\": {}\n"
        "    }\n"
        "  ]\n"
        "}";

    CedarlingResult auth_result;
    ret = cedarling_authorize_batch(instance_id, valid_batch, &auth_result);
    TEST_ASSERT(ret == 0, "Batch call executes successfully");
    if (ret == 0) {
        TEST_ASSERT(auth_result.data != NULL, "Batch response has data");
        char* result_str = auth_result.data;
        printf(" Batch response: %.200s...\n", result_str);
        TEST_ASSERT(strstr(result_str, "\"batch_id\"") != NULL, "Response carries batch_id");
        // Each item lands as {"Ok":{decision:true,...}}; expect three envelopes.
        int ok_count = count_occurrences(result_str, "\"Ok\":{");
        TEST_ASSERT(ok_count == 3, "3 Ok items in the response");
        TEST_ASSERT(strstr(result_str, "\"Err\":{") == NULL,
                    "No Err items in an all-Allow batch");
        // Every Ok decision must be true (Cedar's nested response.decision
        // uses the string "allow"/"deny" so no collision with the bool).
        int allow_count = count_occurrences(result_str, "\"decision\":true");
        TEST_ASSERT(allow_count == 3, "3 per-item Allow decisions");
    }
    cedarling_free_result(&auth_result);

    // The deprecated cedarling_authorize_unsigned_batch gives the same per-item decisions.
    CedarlingResult new_batch;
    CedarlingResult old_batch;
    int new_ret = cedarling_authorize_batch(instance_id, valid_batch, &new_batch);
#pragma GCC diagnostic push
#pragma GCC diagnostic ignored "-Wdeprecated-declarations"
    int old_ret = cedarling_authorize_unsigned_batch(instance_id, valid_batch, &old_batch);
#pragma GCC diagnostic pop
    TEST_ASSERT(new_ret == 0 && old_ret == 0,
                "cedarling_authorize_batch and deprecated cedarling_authorize_unsigned_batch both succeed");
    if (new_ret == 0 && old_ret == 0) {
        TEST_ASSERT(count_occurrences(new_batch.data, "\"decision\":true")
                        == count_occurrences(old_batch.data, "\"decision\":true"),
                    "cedarling_authorize_batch and cedarling_authorize_unsigned_batch agree on per-item decisions");
    }
    cedarling_free_result(&new_batch);
    cedarling_free_result(&old_batch);

    // Empty items — batch-level validation error.
    const char* empty_items =
        "{\"principal\": {\"cedar_entity_mapping\": {\"entity_type\": \"Jans::TestPrincipal1\", \"id\": \"x\"}, \"is_ok\": true}, \"items\": []}";
    ret = cedarling_authorize_batch(instance_id, empty_items, &auth_result);
    TEST_ASSERT(ret != 0, "Empty items batch is rejected");
    TEST_ASSERT(auth_result.error_message != NULL, "Empty items error has message");
    if (auth_result.error_message != NULL) {
        // Rust-side error string includes "Empty items array".
        TEST_ASSERT(strstr(auth_result.error_message, "mpty") != NULL,
                    "Error mentions empty items");
    }
    cedarling_free_result(&auth_result);

    // NULL guards. First call writes to auth_result; free before reuse.
    ret = cedarling_authorize_batch(instance_id, NULL, &auth_result);
    TEST_ASSERT(ret != 0, "Reject NULL batch JSON");
    cedarling_free_result(&auth_result);
    ret = cedarling_authorize_batch(instance_id, valid_batch, NULL);
    TEST_ASSERT(ret != 0, "Reject NULL result pointer");

    // Unknown instance id.
    ret = cedarling_authorize_batch(99999, valid_batch, &auth_result);
    TEST_ASSERT(ret != 0, "Reject unknown instance id");
    cedarling_free_result(&auth_result);

    cedarling_drop(instance_id);
}

void test_authorize_unsigned_batch_mixed_ordering(void) {
    printf("\nTest: Unsigned Batch — Mixed Decision Ordering\n");
    printf("=================================================\n");

    CedarlingInstanceResult instance_result;
    int ret = cedarling_new(TEST_CONFIG, &instance_result);
    if (ret != 0 || instance_result.instance_id == 0) {
        TEST_ASSERT(0, "Failed to create instance for mixed-ordering test");
        cedarling_free_instance_result(&instance_result);
        return;
    }
    uint64_t instance_id = instance_result.instance_id;
    cedarling_free_instance_result(&instance_result);

    // N=3 items: [ok, bad-action-Err, ok]. Item[1] carries a malformed action
    // UID → produces a per-item Err with the action_parse error and no decision:false
    // value. Verifies results[i] carries the decision produced by items[i], not a
    // uniform pass/fail across the batch.
    const char* mixed_batch =
        "{\n"
        "  \"principal\": {\n"
        "    \"cedar_entity_mapping\": {\"entity_type\": \"Jans::TestPrincipal1\", \"id\": \"test_principal_1\"},\n"
        "    \"is_ok\": true\n"
        "  },\n"
        "  \"items\": [\n"
        "    {\n"
        "      \"resource\": {\"cedar_entity_mapping\": {\"entity_type\": \"Jans::Issue\", \"id\": \"a\"}, \"org_id\": \"some_long_id\", \"country\": \"US\"},\n"
        "      \"action\": \"Jans::Action::\\\"UpdateForTestPrincipals\\\"\",\n"
        "      \"context\": {}\n"
        "    },\n"
        "    {\n"
        "      \"resource\": {\"cedar_entity_mapping\": {\"entity_type\": \"Jans::Issue\", \"id\": \"b\"}, \"org_id\": \"some_long_id\", \"country\": \"US\"},\n"
        "      \"action\": \"this is not a valid uid\",\n"
        "      \"context\": {}\n"
        "    },\n"
        "    {\n"
        "      \"resource\": {\"cedar_entity_mapping\": {\"entity_type\": \"Jans::Issue\", \"id\": \"c\"}, \"org_id\": \"some_long_id\", \"country\": \"US\"},\n"
        "      \"action\": \"Jans::Action::\\\"UpdateForTestPrincipals\\\"\",\n"
        "      \"context\": {}\n"
        "    }\n"
        "  ]\n"
        "}";

    CedarlingResult auth_result;
    ret = cedarling_authorize_batch(instance_id, mixed_batch, &auth_result);
    TEST_ASSERT(ret == 0, "Mixed-item batch itself succeeds");
    if (ret == 0) {
        TEST_ASSERT(auth_result.data != NULL, "Response has data");
        const char* r = auth_result.data;
        // Wire shape per item is either {"Ok":{decision,...}} or
        // {"Err":{variant,message,item_index,...}}. Two Ok slots (items 0/2)
        // and one Err slot (item 1) — count each envelope key.
        int ok_count = count_occurrences(r, "\"Ok\":{");
        int err_count = count_occurrences(r, "\"Err\":{");
        TEST_ASSERT(ok_count == 2, "2 Ok items (positions 0 and 2)");
        TEST_ASSERT(err_count == 1, "1 Err item (position 1, bad action)");
        // The Err's variant + item_index must land in the response.
        TEST_ASSERT(strstr(r, "\"variant\":\"action_parse\"") != NULL,
                    "Err carries variant=action_parse");
        TEST_ASSERT(strstr(r, "\"item_index\":1") != NULL,
                    "Err carries item_index=1");
        // Both Ok items must be Allow.
        int allow_count = count_occurrences(r, "\"decision\":true");
        TEST_ASSERT(allow_count == 2, "Both Ok items decision=true");
        TEST_ASSERT(strstr(r, "\"decision\":false") == NULL,
                    "No fail-closed Deny anywhere in the response");
        // Envelope: shared batch_id + one request_id per Ok item.
        TEST_ASSERT(strstr(r, "\"batch_id\"") != NULL, "batch_id present");
        int request_ids = count_occurrences(r, "\"request_id\"");
        TEST_ASSERT(request_ids == 2, "2 per-item request_ids (one per Ok item)");
    }
    cedarling_free_result(&auth_result);

    cedarling_drop(instance_id);
}

void test_authorize_multi_issuer_batch(void) {
    printf("\nTest: Multi-Issuer Batch Authorization\n");
    printf("=======================================\n");

    CedarlingInstanceResult instance_result;
    int ret = cedarling_new(TEST_CONFIG, &instance_result);
    if (ret != 0 || instance_result.instance_id == 0) {
        TEST_ASSERT(0, "Failed to create instance for multi-issuer batch test");
        cedarling_free_instance_result(&instance_result);
        return;
    }
    uint64_t instance_id = instance_result.instance_id;
    cedarling_free_instance_result(&instance_result);

    // We only exercise the FFI boundary here: send an empty-tokens payload
    // and expect a validate-time rejection. Full happy-path multi-issuer
    // decisions require a JWT-generating harness (not present in the C
    // test fixture); core lib + WASM/Python/UniFFI/Java suites cover that.
    const char* empty_tokens =
        "{\"tokens\": [], \"items\": [{\"resource\": {\"cedar_entity_mapping\": {\"entity_type\": \"Jans::Issue\", \"id\": \"a\"}}, \"action\": \"Jans::Action::\\\"Update\\\"\", \"context\": {}}]}";

    CedarlingResult auth_result;
    ret = cedarling_authorize_multi_issuer_batch(instance_id, empty_tokens, &auth_result);
    TEST_ASSERT(ret != 0, "Empty tokens batch is rejected");
    TEST_ASSERT(auth_result.error_message != NULL, "Empty tokens error has message");
    if (auth_result.error_message != NULL) {
        TEST_ASSERT(strstr(auth_result.error_message, "mpty") != NULL,
                    "Error mentions empty tokens");
    }
    cedarling_free_result(&auth_result);

    // NULL guards. First call writes to auth_result; free before reuse.
    ret = cedarling_authorize_multi_issuer_batch(instance_id, NULL, &auth_result);
    TEST_ASSERT(ret != 0, "Reject NULL batch JSON");
    cedarling_free_result(&auth_result);
    ret = cedarling_authorize_multi_issuer_batch(instance_id, empty_tokens, NULL);
    TEST_ASSERT(ret != 0, "Reject NULL result pointer");

    cedarling_drop(instance_id);
}

// Unsigned request for TestPrincipal1 with `is_ok` and an optional trailing
// member (e.g. `options`), as a C host would send it.
#define UNSIGNED_REQUEST(IS_OK, EXTRA) \
    "{\"principal\":{\"cedar_entity_mapping\":{\"entity_type\":\"Jans::TestPrincipal1\"," \
    "\"id\":\"test_principal_1\"},\"is_ok\":" IS_OK "}," \
    "\"action\":\"Jans::Action::\\\"UpdateForTestPrincipals\\\"\"," \
    "\"resource\":{\"cedar_entity_mapping\":{\"entity_type\":\"Jans::Issue\",\"id\":\"random_id\"}," \
    "\"org_id\":\"some_long_id\",\"country\":\"US\"},\"context\":{}" EXTRA "}"

#define TRACE_OPTIONS \
    ",\"options\":{\"trace\":{\"execution_id\":\"exec-1\"," \
    "\"execution_authority\":\"https://gateway.example.com\",\"workload_id\":\"workload-1\"}}"

// 1 for allow, 0 for deny, -1 when the call failed.
static int unsigned_decision(uint64_t instance_id, const char* request) {
    CedarlingResult auth_result;
    int ret = cedarling_authorize(instance_id, request, &auth_result);
    int decision = -1;
    if (ret == 0 && auth_result.data != NULL) {
        decision = strstr(auth_result.data, "\"decision\":true") != NULL ? 1 : 0;
    }
    cedarling_free_result(&auth_result);
    return decision;
}

// `options` travels in the request JSON through the C ABI unchanged and never
// changes the decision; a malformed trace context is rejected like bad JSON.
void test_authorize_unsigned_with_options(void) {
    printf("\nTest: Unsigned Authorization with AuthorizeOptions\n");
    printf("==================================================\n");

    CedarlingInstanceResult instance_result;
    int ret = cedarling_new(TEST_CONFIG, &instance_result);
    if (ret != 0) {
        printf("[FAIL] Failed to create instance for options tests\n");
        cedarling_free_instance_result(&instance_result);
        return;
    }
    uint64_t instance_id = instance_result.instance_id;
    cedarling_free_instance_result(&instance_result);

    TEST_ASSERT(unsigned_decision(instance_id, UNSIGNED_REQUEST("true", "")) == 1,
                "Baseline request without options allows");
    TEST_ASSERT(unsigned_decision(instance_id, UNSIGNED_REQUEST("true", TRACE_OPTIONS)) == 1,
                "Request with trace options still allows");
    TEST_ASSERT(unsigned_decision(instance_id, UNSIGNED_REQUEST("false", "")) == 0,
                "Baseline request without options denies");
    TEST_ASSERT(unsigned_decision(instance_id, UNSIGNED_REQUEST("false", TRACE_OPTIONS)) == 0,
                "Request with trace options still denies");

    const char* missing_workload = UNSIGNED_REQUEST("true",
        ",\"options\":{\"trace\":{\"execution_id\":\"exec-1\","
        "\"execution_authority\":\"https://gateway.example.com\"}}");
    CedarlingResult auth_result;
    ret = cedarling_authorize(instance_id, missing_workload, &auth_result);
    TEST_ASSERT(ret == JSON_ERROR,
                "Trace context without workload_id is a JSON error");
    TEST_ASSERT(auth_result.error_message != NULL &&
                    strstr(auth_result.error_message, "workload_id") != NULL,
                "Error message names the missing workload_id");
    cedarling_free_result(&auth_result);

    cedarling_drop(instance_id);
}

#define PERMIT_ALL "@id(\"allow\") permit(principal, action, resource);"
#define FORBID_ALL "@id(\"deny\") forbid(principal, action, resource);"

typedef int (*authorize_fn)(uint64_t, const char*, CedarlingResult*);
typedef int (*authorize_with_fn)(uint64_t, uint64_t, const char*, CedarlingResult*);

#define NO_SINGLE_DECISION -1000

// 1 for allow, 0 for deny, minus the error code when the call failed. A response with
// a failed batch item, or without exactly one decision, is NO_SINGLE_DECISION.
static int take_decision(int ret, CedarlingResult* result) {
    int decision = ret == 0 ? NO_SINGLE_DECISION : -ret;
    if (ret == 0 && result->data != NULL && strstr(result->data, "\"Err\":") == NULL) {
        int allowed = count_occurrences(result->data, "\"decision\":true");
        int denied = count_occurrences(result->data, "\"decision\":false");
        if (allowed + denied == 1) {
            decision = allowed;
        }
    }
    cedarling_free_result(result);
    return decision;
}

static int decide(authorize_fn authorize, uint64_t instance_id, const char* request) {
    CedarlingResult result;
    int ret = authorize(instance_id, request, &result);
    return take_decision(ret, &result);
}

static int decide_with(authorize_with_fn authorize, uint64_t instance_id,
                       uint64_t custom_policies_id, const char* request) {
    CedarlingResult result;
    int ret = authorize(instance_id, custom_policies_id, request, &result);
    return take_decision(ret, &result);
}

static uint64_t compile_policies(const char* text) {
    CedarlingCustomPoliciesResult result;
    int ret = cedarling_custom_policies_compile("tenant-1", text, &result);
    uint64_t id = result.custom_policies_id;
    TEST_ASSERT(ret == SUCCESS && id != 0 && result.rejected_id == NULL &&
                    result.error_message == NULL,
                "Policies compile to an id without error fields");
    cedarling_free_custom_policies_result(&result);
    return id;
}

static uint64_t new_instance(const char* config) {
    CedarlingInstanceResult result;
    int ret = cedarling_new(config, &result);
    uint64_t id = result.instance_id;
    TEST_ASSERT(ret == 0 && id != 0, "Create instance for custom policies test");
    cedarling_free_instance_result(&result);
    return id;
}

#define ISSUE \
    "{\"cedar_entity_mapping\":{\"entity_type\":\"Jans::Issue\",\"id\":\"a\"}," \
    "\"org_id\":\"some_long_id\",\"country\":\"US\"}"

#define UNSIGNED_BATCH(IS_OK) \
    "{\"principal\":{\"cedar_entity_mapping\":{\"entity_type\":\"Jans::TestPrincipal1\"," \
    "\"id\":\"1\"},\"is_ok\":" IS_OK "},\"items\":[{\"resource\":" ISSUE "," \
    "\"action\":\"Jans::Action::\\\"UpdateForTestPrincipals\\\"\",\"context\":{}}]}"

// Test-only token: signature validation is disabled in this config.
#define TOKENS \
    "\"tokens\":[{\"mapping\":\"Jans::Access_Token\",\"payload\":\"" \
    "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiJib0c4ZGZjNU1LVG4zN283Z3NkQ2V5cUw4THBXUXRnb080MW0xS1p3ZHEwIiwiY29kZSI6ImJmMTkzNGY2LTM5MDUtNDIwYS04Mjk5LTZiMmUzZmZkZGQ2ZSIsImlzcyI6Imh0dHBzOi8vdGVzdC5qYW5zLm9yZyIsInRva2VuX3R5cGUiOiJCZWFyZXIiLCJjbGllbnRfaWQiOiI1YjQ0ODdjNC04ZGIxLTQwOWQtYTY1My1mOTA3YjgwOTQwMzkiLCJhdWQiOiI1YjQ0ODdjNC04ZGIxLTQwOWQtYTY1My1mOTA3YjgwOTQwMzkiLCJhY3IiOiJiYXNpYyIsIng1dCNTMjU2IjoiIiwic2NvcGUiOlsib3BlbmlkIiwicHJvZmlsZSJdLCJvcmdfaWQiOiJzb21lX2xvbmdfaWQiLCJhdXRoX3RpbWUiOjE3MjQ4MzA3NDYsImV4cCI6NDA3MDkwODgwMCwiaWF0IjoxNzI0ODMyMjU5LCJqdGkiOiJseFRtQ1ZSRlR4T2pKZ3ZFRXBvek1RIiwibmFtZSI6IkRlZmF1bHQgQWRtaW4gVXNlciIsInN0YXR1cyI6eyJzdGF0dXNfbGlzdCI6eyJpZHgiOjIwMSwidXJpIjoiaHR0cHM6Ly90ZXN0LmphbnMub3JnL2phbnMtYXV0aC9yZXN0djEvc3RhdHVzX2xpc3QifX19.7n4vE60lisFLnEFhVwYMOPh5loyLLtPc07sCvaFI-Ik" /* gitleaks:allow */ \
    "\"}]"

#define CONFIG_WITH_STORE(FILE) \
    "{\"CEDARLING_APPLICATION_NAME\":\"TestApp\"," \
    "\"CEDARLING_JWT_SIG_VALIDATION\":\"disabled\"," \
    "\"CEDARLING_JWT_STATUS_VALIDATION\":\"disabled\"," \
    "\"CEDARLING_LOG_TYPE\":\"off\"," \
    "\"CEDARLING_POLICY_STORE_LOCAL_FN\":" \
    "\"../../../test_files/" FILE "\"}"

#define UPDATE "\"Jans::Action::\\\"Update\\\"\""

void test_custom_policies_decide_on_every_method(void) {
    printf("\nTest: Custom Policies on Every Authorize Function\n");
    printf("==================================================\n");

    uint64_t unsigned_id = new_instance(TEST_CONFIG);
    uint64_t multi_id = new_instance(CONFIG_WITH_STORE("policy-store-multi-issuer-test.yaml"));
    uint64_t permit = compile_policies(PERMIT_ALL);
    uint64_t forbid = compile_policies(FORBID_ALL);

    const char* denied = UNSIGNED_REQUEST("false", "");
    TEST_ASSERT(decide(cedarling_authorize, unsigned_id, denied) == 0,
                "The store alone denies");
    for (int i = 0; i < 2; i++) {
        TEST_ASSERT(decide_with(cedarling_authorize_with_custom_policies, unsigned_id, permit,
                                denied) == 1,
                    "The custom permit allows each request");
    }
    TEST_ASSERT(decide_with(cedarling_authorize_batch_with_custom_policies, unsigned_id, permit,
                            UNSIGNED_BATCH("false")) == 1,
                "The same handle allows a batch");

    const struct {
        const char* name;
        uint64_t instance_id;
        authorize_fn plain;
        authorize_with_fn with_policies;
        const char* request;
    } cases[] = {
        {"authorize", unsigned_id, cedarling_authorize,
         cedarling_authorize_with_custom_policies, UNSIGNED_REQUEST("true", "")},
        {"authorize_batch", unsigned_id, cedarling_authorize_batch,
         cedarling_authorize_batch_with_custom_policies, UNSIGNED_BATCH("true")},
        {"authorize_multi_issuer", multi_id, cedarling_authorize_multi_issuer,
         cedarling_authorize_multi_issuer_with_custom_policies,
         "{" TOKENS ",\"action\":" UPDATE ",\"resource\":" ISSUE "}"},
        {"authorize_multi_issuer_batch", multi_id, cedarling_authorize_multi_issuer_batch,
         cedarling_authorize_multi_issuer_batch_with_custom_policies,
         "{" TOKENS ",\"items\":[{\"action\":" UPDATE ",\"resource\":" ISSUE "}]}"},
    };
    for (size_t i = 0; i < sizeof(cases) / sizeof(cases[0]); i++) {
        printf(" %s\n", cases[i].name);
        TEST_ASSERT(decide(cases[i].plain, cases[i].instance_id, cases[i].request) == 1,
                    "The store alone allows");
        TEST_ASSERT(decide_with(cases[i].with_policies, cases[i].instance_id, forbid,
                                cases[i].request) == 0,
                    "The custom forbid denies");
    }

    cedarling_custom_policies_free(permit);
    cedarling_custom_policies_free(forbid);
    cedarling_drop(unsigned_id);
    cedarling_drop(multi_id);
}

void test_store_forbid_wins_over_a_custom_permit(void) {
    printf("\nTest: Store Forbid Wins over a Custom Permit\n");
    printf("=============================================\n");

    uint64_t instance_id = new_instance(CONFIG_WITH_STORE("policy-store_forbid.yaml"));
    uint64_t permit = compile_policies(PERMIT_ALL);
    authorize_with_fn authorize = cedarling_authorize_with_custom_policies;

    TEST_ASSERT(decide_with(authorize, instance_id, permit, UNSIGNED_REQUEST("true", "")) == 1,
                "The custom permit allows what the store does not forbid");
    TEST_ASSERT(decide_with(authorize, instance_id, permit, UNSIGNED_REQUEST("false", "")) == 0,
                "The store's forbid wins over the custom permit");

    cedarling_custom_policies_free(permit);
    cedarling_drop(instance_id);
}

void test_custom_policies_unknown_id(void) {
    printf("\nTest: Unknown Custom Policies Id\n");
    printf("=================================\n");

    uint64_t instance_id = new_instance(TEST_CONFIG);
    uint64_t forbid = compile_policies(FORBID_ALL);
    const char* allowed = UNSIGNED_REQUEST("true", "");
    authorize_with_fn authorize = cedarling_authorize_with_custom_policies;

    TEST_ASSERT(decide_with(authorize, instance_id, 0, allowed) == -CUSTOM_POLICIES_NOT_FOUND,
                "Id 0 fails the request");
    int shared_id = 0;
    for (int i = 0; i < 100; i++) {
        CedarlingCustomPoliciesResult compiled;
        cedarling_custom_policies_compile("t", FORBID_ALL, &compiled);
        shared_id |= compiled.custom_policies_id == instance_id;
        cedarling_custom_policies_free(compiled.custom_policies_id);
        cedarling_free_custom_policies_result(&compiled);
    }
    TEST_ASSERT(!shared_id, "Policies never get the id of an instance");
    TEST_ASSERT(decide_with(authorize, forbid, instance_id, allowed) == -INSTANCE_NOT_FOUND,
                "Swapped ids fail the request");

    TEST_ASSERT(cedarling_custom_policies_free(forbid) == SUCCESS, "Free the policies");
    TEST_ASSERT(decide_with(authorize, instance_id, forbid, allowed) ==
                    -CUSTOM_POLICIES_NOT_FOUND,
                "A freed id fails the request");
    TEST_ASSERT(cedarling_custom_policies_free(forbid) == CUSTOM_POLICIES_NOT_FOUND,
                "A second free reports an unknown id");
    char* error = cedarling_get_last_error();
    TEST_ASSERT(error != NULL, "A failed free sets the last error");
    cedarling_free_string(error);

    CedarlingResult result;
    int ret = authorize(instance_id, forbid, NULL, &result);
    TEST_ASSERT(ret == INVALID_ARGUMENT, "Reject NULL request JSON");
    cedarling_free_result(&result);

    cedarling_drop(instance_id);
}

void test_custom_policies_compile_errors(void) {
    printf("\nTest: Custom Policies Compile Errors\n");
    printf("=====================================\n");

    const struct {
        const char* set_id;
        const char* text;
        int code;
        const char* rejected_id;
        const char* message;
    } cases[] = {
        {"bad id", PERMIT_ALL, CUSTOM_POLICIES_INVALID_SET_ID, "bad id", "set id"},
        {"t", "permit(;", CUSTOM_POLICIES_PARSE_ERROR, NULL, "unexpected token"},
        {"t", "// nothing", CUSTOM_POLICIES_NO_POLICIES, NULL, "no custom policies"},
        {"t", "@id(\"x\") permit(principal == ?principal, action, resource);",
         CUSTOM_POLICIES_TEMPLATE_NOT_SUPPORTED, "x", "template"},
        {"t", "@id(\"a b\") permit(principal, action, resource);",
         CUSTOM_POLICIES_INVALID_POLICY_ID, "a b", "policy id"},
        {"t", "@id(\"a\\0b\") permit(principal, action, resource);",
         CUSTOM_POLICIES_INVALID_POLICY_ID, NULL, "policy id"},
        {"t", PERMIT_ALL PERMIT_ALL, CUSTOM_POLICIES_DUPLICATE_POLICY_ID, "allow",
         "more than once"},
        {NULL, PERMIT_ALL, INVALID_ARGUMENT, NULL, "set_id"},
        {"t", NULL, INVALID_ARGUMENT, NULL, "policy_text"},
    };
    for (size_t i = 0; i < sizeof(cases) / sizeof(cases[0]); i++) {
        CedarlingCustomPoliciesResult result;
        int ret = cedarling_custom_policies_compile(cases[i].set_id, cases[i].text, &result);
        printf(" %s\n", result.error_message ? result.error_message : "(no message)");
        TEST_ASSERT(ret == cases[i].code && (int)result.error_code == cases[i].code &&
                        result.custom_policies_id == 0,
                    "The error has its own code and no id");
        TEST_ASSERT(cases[i].rejected_id == NULL
                        ? result.rejected_id == NULL
                        : result.rejected_id != NULL &&
                              strcmp(result.rejected_id, cases[i].rejected_id) == 0,
                    "The rejected id is reported");
        TEST_ASSERT(result.error_message != NULL &&
                        strstr(result.error_message, cases[i].message) != NULL,
                    "The message describes the problem");
        cedarling_free_custom_policies_result(&result);
        TEST_ASSERT(result.rejected_id == NULL && result.error_message == NULL,
                    "Free clears the result");
    }
    TEST_ASSERT(cedarling_custom_policies_compile("t", PERMIT_ALL, NULL) == INVALID_ARGUMENT,
                "Reject NULL result pointer");
    cedarling_free_custom_policies_result(NULL);
}

void test_cleanup_frees_custom_policies(void) {
    printf("\nTest: Cleanup Frees Custom Policies\n");
    printf("====================================\n");

    uint64_t permit = compile_policies(PERMIT_ALL);
    cedarling_cleanup();
    TEST_ASSERT(cedarling_custom_policies_free(permit) == CUSTOM_POLICIES_NOT_FOUND,
                "Cleanup frees compiled policies");
}

 int main() {
     printf("Starting Cedarling C Binding Tests\n");
     printf("==================================\n");

     test_initialization();

     test_instance_creation();

     test_instance_with_env();

    test_authorization();

    test_authorize_unsigned_with_options();

    test_authorize_unsigned_batch();

    test_authorize_unsigned_batch_mixed_ordering();

    test_authorize_multi_issuer_batch();

    test_context_data_api();

    test_logging_functions();

    test_trusted_issuer_loading_info();

    test_policy_store_id();

    test_sigstore_enforce_requires_cjar();

     test_memory_management();

     test_error_handling();

     test_instance_lifecycle();

    test_custom_policies_decide_on_every_method();

    test_store_forbid_wins_over_a_custom_permit();

    test_custom_policies_unknown_id();

    test_custom_policies_compile_errors();

    test_cleanup_frees_custom_policies();
 
     // Final cleanup
     cedarling_cleanup();
 
     printf("\n");
     printf("Test Results\n");
     printf("============\n");
     printf("Tests run: %d\n", test_run);
     printf("Tests passed: %d\n", test_passed);
     printf("Tests failed: %d\n", test_run - test_passed);
 
     if(test_passed==test_run){
         printf("All tests passed successfully!\n");
         return 0;
     } else {
         printf("Some tests failed. Please check the output above for details.\n");
         return 1;
     }
 
 }