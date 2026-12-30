package io.jans.cedarling.binding.wrapper;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.jans.cedarling.binding.wrapper.jwt.JWTCreator;
import io.jans.cedarling.binding.wrapper.utils.AppUtils;
import org.json.JSONObject;
import org.testng.Assert.ThrowingRunnable;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.Test;

import java.io.File;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import uniffi.cedarling_uniffi.BatchItem;
import uniffi.cedarling_uniffi.CompileCustomPoliciesException;
import uniffi.cedarling_uniffi.CustomPolicies;
import uniffi.cedarling_uniffi.TokenInput;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertThrows;
import static org.testng.Assert.assertTrue;
import static org.testng.Assert.expectThrows;

/** {@code CustomPolicies} are compiled once and decide together with the store's policies. */
public class CustomPoliciesTest {

    private static final String UNSIGNED_PATH = "./src/test/resources/config/unsigned/";
    private static final String MULTI_ISSUER_PATH = "./src/test/resources/config/multiIssuer/";
    private static final String JWT_SECRET =
            "-very-strong-shared-secret-of-at-least-32-bytes!";
    private static final String PERMIT = "@id(\"allow\") permit(principal, action, resource);";
    private static final String FORBID = "@id(\"deny\") forbid(principal, action, resource);";

    private final ObjectMapper mapper = new ObjectMapper();
    private CedarlingAdapter adapter;

    @AfterMethod(alwaysRun = true)
    public void tearDown() {
        if (adapter != null) {
            adapter.close();
            adapter = null;
        }
    }

    private CedarlingAdapter load(String basePath) throws Exception {
        return load(basePath, basePath + "policy-store");
    }

    private CedarlingAdapter load(String basePath, String store) throws Exception {
        ObjectNode bootstrap =
                (ObjectNode) mapper.readTree(AppUtils.readFile(basePath + "bootstrap.json"));
        bootstrap.put("CEDARLING_POLICY_STORE_LOCAL_FN",
                new File(store).getCanonicalPath());
        CedarlingAdapter loaded = new CedarlingAdapter();
        loaded.loadFromJson(bootstrap.toString());
        return loaded;
    }

    /** The store permits this principal only with the role. */
    private static String principal(String role) throws Exception {
        return new JSONObject(AppUtils.readFile(UNSIGNED_PATH + "principals.json"))
                .put("role", List.of(role))
                .toString();
    }

    private List<Boolean> unsignedDecisions(String principal, CustomPolicies policies)
            throws Exception {
        String action = AppUtils.readFile(UNSIGNED_PATH + "action.txt");
        JSONObject resource = new JSONObject(AppUtils.readFile(UNSIGNED_PATH + "resource.json"));
        JSONObject context = new JSONObject(AppUtils.readFile(UNSIGNED_PATH + "context.json"));
        List<BatchItem> items = List.of(adapter.batchItemFromJson(resource, action, context));
        return List.of(
                adapter.authorize(principal, action, resource, context, null, policies)
                        .getDecision(),
                CedarlingAdapter.unwrap(adapter.authorizeBatch(principal, items, null, policies)
                        .getResults().get(0)).getDecision());
    }

    private List<Boolean> multiIssuerDecisions(CustomPolicies policies) throws Exception {
        JWTCreator jwt = new JWTCreator(JWT_SECRET);
        Map<String, String> tokens = Map.of(
                "Jans::Access_token",
                jwt.createJwtFromJson(AppUtils.readFile(MULTI_ISSUER_PATH + "access_token.json")),
                "Jans::id_token",
                jwt.createJwtFromJson(AppUtils.readFile(MULTI_ISSUER_PATH + "id_token.json")),
                "Jans::Userinfo_token",
                jwt.createJwtFromJson(AppUtils.readFile(MULTI_ISSUER_PATH + "userinfo.json")));
        String action = AppUtils.readFile(MULTI_ISSUER_PATH + "action.txt");
        JSONObject resource =
                new JSONObject(AppUtils.readFile(MULTI_ISSUER_PATH + "resource.json"));
        List<BatchItem> items = List.of(adapter.batchItemFromJson(resource, action, null));
        return List.of(
                adapter.authorizeMultiIssuer(tokens, action, resource, null, null, policies)
                        .getDecision(),
                CedarlingAdapter.unwrap(
                        adapter.authorizeMultiIssuerBatch(tokens, items, null, policies)
                                .getResults().get(0)).getDecision());
    }

    @Test
    public void customPoliciesDecideOnEveryUnsignedMethod() throws Exception {
        adapter = load(UNSIGNED_PATH);
        List<Boolean> allow = Collections.nCopies(2, true);
        List<Boolean> deny = Collections.nCopies(2, false);

        assertEquals(unsignedDecisions(principal("Teacher"), null), allow,
                "the store alone should allow a teacher");
        assertEquals(unsignedDecisions(principal("Student"), null), deny,
                "the store alone should deny a student");
        try (CustomPolicies permit = CustomPolicies.Companion.compile("tenant-1", PERMIT);
                CustomPolicies forbid = CustomPolicies.Companion.compile("tenant-1", FORBID)) {
            assertEquals(unsignedDecisions(principal("Student"), permit), allow,
                    "the custom permit should allow a student");
            assertEquals(unsignedDecisions(principal("Teacher"), forbid), deny,
                    "the custom forbid should deny a teacher");
        }
    }

    @Test
    public void customForbidDeniesOnEveryMultiIssuerMethod() throws Exception {
        adapter = load(MULTI_ISSUER_PATH);

        assertEquals(multiIssuerDecisions(null), Collections.nCopies(2, true),
                "the store alone should allow");
        try (CustomPolicies forbid = CustomPolicies.Companion.compile("tenant-1", FORBID)) {
            assertEquals(multiIssuerDecisions(forbid), Collections.nCopies(2, false),
                    "the custom forbid should deny");
        }
    }

    @Test
    public void storeForbidWinsOverACustomPermit() throws Exception {
        adapter = load(UNSIGNED_PATH, "../../test_files/policy-store_forbid.yaml");
        JSONObject resource = new JSONObject()
                .put("cedar_entity_mapping",
                        Map.of("entity_type", "Jans::Issue", "id", "1"))
                .put("org_id", "some_long_id")
                .put("country", "US");

        try (CustomPolicies permit = CustomPolicies.Companion.compile("tenant-1", PERMIT)) {
            for (boolean isOk : new boolean[] {true, false}) {
                String principal = new JSONObject()
                        .put("cedar_entity_mapping",
                                Map.of("entity_type", "Jans::TestPrincipal1", "id", "1"))
                        .put("is_ok", isOk)
                        .toString();
                assertEquals(
                        adapter.authorize(principal,
                                "Jans::Action::\"UpdateForTestPrincipals\"",
                                resource, null, null, permit).getDecision(),
                        isOk,
                        "the store should forbid only when is_ok is false");
            }
        }
    }

    @Test
    public void everyMethodRejectsAClosedHandle() throws Exception {
        adapter = load(UNSIGNED_PATH);
        JSONObject resource = new JSONObject(AppUtils.readFile(UNSIGNED_PATH + "resource.json"));
        CustomPolicies closed = CustomPolicies.Companion.compile("tenant-1", FORBID);
        closed.close();

        List<ThrowingRunnable> calls = List.of(
                () -> adapter.authorizeEntity(null, "", resource, null, null, closed),
                () -> adapter.authorizeBatchEntity(null, List.of(), null, closed),
                () -> adapter.authorizeMultiIssuer(List.of(), "", resource, null, null, closed),
                () -> adapter.authorizeMultiIssuerBatch(
                        List.<TokenInput>of(), List.of(), null, closed));
        for (ThrowingRunnable call : calls) {
            assertThrows("a closed handle should be rejected before the native call",
                    IllegalStateException.class, call);
        }
    }

    @Test
    public void compileErrorsNameTheProblem() {
        CompileCustomPoliciesException.InvalidSetId badSetId = expectThrows(
                "a set id with a space should be rejected",
                CompileCustomPoliciesException.InvalidSetId.class,
                () -> CustomPolicies.Companion.compile("bad id", PERMIT));
        assertEquals(badSetId.getSetId(), "bad id", "the rejected set id should be kept");

        CompileCustomPoliciesException.Parse parse = expectThrows(
                "broken Cedar text should be rejected",
                CompileCustomPoliciesException.Parse.class,
                () -> CustomPolicies.Companion.compile("t", "permit(;"));
        assertTrue(parse.getErrorMsg().contains("unexpected token"),
                "the message should say what is wrong with the text: " + parse.getErrorMsg());

        CompileCustomPoliciesException.DuplicatePolicyId duplicate = expectThrows(
                "a repeated policy id should be rejected",
                CompileCustomPoliciesException.DuplicatePolicyId.class,
                () -> CustomPolicies.Companion.compile("t", PERMIT + PERMIT));
        assertEquals(duplicate.getId(), "allow", "the repeated policy id should be kept");
    }
}
