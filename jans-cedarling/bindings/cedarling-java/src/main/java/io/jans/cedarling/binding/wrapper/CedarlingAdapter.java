package io.jans.cedarling.binding.wrapper;

import uniffi.cedarling_uniffi.*;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * High-level wrapper around the Cedarling UniFFI binding.
 *
 * <p>This adapter hides the UniFFI-generated types from application code by
 * providing convenience methods that accept standard Java types ({@code Map},
 * {@code String}, {@code JSONObject}).  The lower-level overloads that accept
 * {@link EntityData} and {@link TokenInput} directly are still available for
 * advanced use cases.</p>
 *
 * <h3>Migration from v16.0</h3>
 * <p>The legacy {@code authorize(Map&lt;String,String&gt; tokens, ...)} method
 * has been replaced by two dedicated methods:</p>
 * <ul>
 *   <li>{@link #authorizeMultiIssuer(Map, String, JSONObject, JSONObject)} –
 *       drop-in replacement that takes a token map, validates JWTs, and evaluates
 *       policies.</li>
 *   <li>{@link #authorize(String, String, JSONObject, JSONObject)} and
 *       {@link #authorizeEntity(EntityData, String, JSONObject, JSONObject)} –
 *       for entity data supplied by the caller (omit the principal or pass null
 *       for partial evaluation when no asserted principal is supplied).</li>
 * </ul>
 */
public class CedarlingAdapter implements AutoCloseable {

    Cedarling cedarling;

    public CedarlingAdapter() {}

    public void loadFromJson(String bootstrapConfigJson) throws CedarlingException {
        this.cedarling = Cedarling.Companion.loadFromJson(bootstrapConfigJson);
    }

    public void loadFromFile(String path) throws CedarlingException {
        this.cedarling = Cedarling.Companion.loadFromFile(path);
    }

    private List<TokenInput> toTokenInputs(Map<String, String> tokens) {
        if (tokens == null) {
            throw new IllegalArgumentException("tokens must not be null");
        }
        List<TokenInput> tokenInputs = new ArrayList<>();
        for (Map.Entry<String, String> entry : tokens.entrySet()) {
            if (entry.getKey() == null) {
                throw new IllegalArgumentException("tokens map must not contain a null key");
            }
            if (entry.getValue() == null) {
                throw new IllegalArgumentException(
                        "tokens map must not contain a null value for key: " + entry.getKey());
            }
            tokenInputs.add(new TokenInput(entry.getKey(), entry.getValue()));
        }
        return tokenInputs;
    }

    /** UniFFI does not check arguments: a closed handle would be read after it is freed. */
    private static void requireOpen(CustomPolicies customPolicies) {
        if (customPolicies != null && customPolicies.getUniffiIsDestroyed()) {
            throw new IllegalStateException("customPolicies must not be closed");
        }
    }

    // ── authorize_multi_issuer ──────────────────────────────────────────

    /**
     * Authorize using JWT tokens from multiple issuers.
     *
     * <p>This is the recommended replacement for the removed
     * {@code authorize(Map&lt;String,String&gt;, ...)} method.  Each map entry
     * is a token mapping name (e.g. {@code "Jans::Access_Token"}) to the raw
     * JWT string.</p>
     *
     * @param tokens  mapping name → JWT string (must not be null; no null keys or values)
     * @param action  Cedar action (e.g. {@code "Jans::Action::\"Read\""})
     * @param resource resource as JSONObject (must not be null)
     * @param context  context as JSONObject (may be null; sent as empty JSON object to the engine)
     * @return authorization result
     */
    public MultiIssuerAuthorizeResult authorizeMultiIssuer(
            Map<String, String> tokens,
            String action,
            JSONObject resource,
            JSONObject context) throws AuthorizeException, EntityException {
        return authorizeMultiIssuer(tokens, action, resource, context, null);
    }

    /**
     * Same as {@link #authorizeMultiIssuer(Map, String, JSONObject, JSONObject)},
     * with per-call options.
     *
     * @param options per-call options such as a TRACE context (may be null); they
     *     never change the decision
     */
    public MultiIssuerAuthorizeResult authorizeMultiIssuer(
            Map<String, String> tokens,
            String action,
            JSONObject resource,
            JSONObject context,
            AuthorizeOptions options) throws AuthorizeException, EntityException {

        return authorizeMultiIssuer(tokens, action, resource, context, options, null);
    }

    /**
     * Same as {@link #authorizeMultiIssuer(Map, String, JSONObject, JSONObject, AuthorizeOptions)}, with
     * policies for this request only.
     *
     * @param customPolicies compiled policies that decide together with the policy
     *     store (may be null)
     */
    public MultiIssuerAuthorizeResult authorizeMultiIssuer(
            Map<String, String> tokens,
            String action,
            JSONObject resource,
            JSONObject context,
            AuthorizeOptions options,
            CustomPolicies customPolicies) throws AuthorizeException, EntityException {

        List<TokenInput> tokenInputs = toTokenInputs(tokens);
        return authorizeMultiIssuer(
                tokenInputs, action, resource, context, options, customPolicies);
    }

    /**
     * Authorize using pre-built {@link TokenInput} objects.
     *
     * @param resource resource as JSONObject (must not be null)
     */
    public MultiIssuerAuthorizeResult authorizeMultiIssuer(
            List<TokenInput> tokens,
            String action,
            JSONObject resource,
            JSONObject context) throws AuthorizeException, EntityException {
        return authorizeMultiIssuer(tokens, action, resource, context, null);
    }

    /**
     * Same as {@link #authorizeMultiIssuer(List, String, JSONObject, JSONObject)},
     * with per-call options.
     *
     * @param options per-call options such as a TRACE context (may be null); they
     *     never change the decision
     */
    public MultiIssuerAuthorizeResult authorizeMultiIssuer(
            List<TokenInput> tokens,
            String action,
            JSONObject resource,
            JSONObject context,
            AuthorizeOptions options) throws AuthorizeException, EntityException {
        return authorizeMultiIssuer(tokens, action, resource, context, options, null);
    }

    /**
     * Same as {@link #authorizeMultiIssuer(List, String, JSONObject, JSONObject, AuthorizeOptions)}, with
     * policies for this request only.
     *
     * @param customPolicies compiled policies that decide together with the policy
     *     store (may be null)
     */
    public MultiIssuerAuthorizeResult authorizeMultiIssuer(
            List<TokenInput> tokens,
            String action,
            JSONObject resource,
            JSONObject context,
            AuthorizeOptions options,
            CustomPolicies customPolicies) throws AuthorizeException, EntityException {

        if (resource == null) {
            throw new IllegalArgumentException("resource must not be null");
        }
        EntityData resourceObj = EntityData.Companion.fromJson(resource.toString());
        JsonValue contextJson = context != null ? new JsonValue(context.toString()) : null;
        requireOpen(customPolicies);
        return cedarling.authorizeMultiIssuer(
                tokens, action, resourceObj, contextJson, options, customPolicies);
    }

    // ── authorize ───────────────────────────────────────────────────────

    /**
     * Authorize with an optional principal provided as a JSON string.
     *
     * <p>This is the simplest way to call {@code authorize} without
     * importing any UniFFI types. When {@code principalJson} is non-null it is
     * parsed into {@link EntityData}; when null, the engine runs without an asserted
     * principal (partial evaluation / Cedar partial mode), matching core
     * {@code RequestUnsigned.principal == None}.</p>
     *
     * @param principalJson principal as a JSON string, or null for no asserted principal
     * @param action  Cedar action
     * @param resource resource as JSONObject (must not be null)
     * @param context  context as JSONObject (may be null; sent as empty JSON object to the engine)
     * @return authorization result
     */
    public AuthorizeResult authorize(
            String principalJson,
            String action,
            JSONObject resource,
            JSONObject context) throws AuthorizeException, EntityException {
        return authorize(principalJson, action, resource, context, null);
    }

    /**
     * Same as {@link #authorize(String, String, JSONObject, JSONObject)},
     * with per-call options.
     *
     * @param options per-call options such as a TRACE context (may be null); they
     *     never change the decision
     */
    public AuthorizeResult authorize(
            String principalJson,
            String action,
            JSONObject resource,
            JSONObject context,
            AuthorizeOptions options) throws AuthorizeException, EntityException {
        return authorize(principalJson, action, resource, context, options, null);
    }

    /**
     * Same as {@link #authorize(String, String, JSONObject, JSONObject, AuthorizeOptions)}, with
     * policies for this request only.
     *
     * @param customPolicies compiled policies that decide together with the policy
     *     store (may be null)
     */
    public AuthorizeResult authorize(
            String principalJson,
            String action,
            JSONObject resource,
            JSONObject context,
            AuthorizeOptions options,
            CustomPolicies customPolicies) throws AuthorizeException, EntityException {

        EntityData principal =
                principalJson != null ? EntityData.Companion.fromJson(principalJson) : null;
        return authorizeEntity(
                principal, action, resource, context, options, customPolicies);
    }

    /**
     * Authorize with an optional pre-built {@link EntityData} principal.
     *
     * <p>Use this when you already have an {@link EntityData} instance (e.g. from UniFFI
     * or advanced integration code). Pass null for {@code principal} when no asserted
     * principal should be supplied. A null {@code context} is sent as an empty JSON
     * object to the engine.</p>
     *
     * <p>This method is named {@code authorizeEntity} (rather than an overload of
     * {@link #authorize(String, String, JSONObject, JSONObject)}) so that a null
     * principal does not make overload resolution ambiguous in Java.</p>
     *
     * @param principal optional principal entity, or null for partial evaluation without one
     * @param resource resource as JSONObject (must not be null)
     */
    public AuthorizeResult authorizeEntity(
            EntityData principal,
            String action,
            JSONObject resource,
            JSONObject context) throws AuthorizeException, EntityException {
        return authorizeEntity(principal, action, resource, context, null);
    }

    /**
     * Same as {@link #authorizeEntity(EntityData, String, JSONObject, JSONObject)},
     * with per-call options.
     *
     * @param options per-call options such as a TRACE context (may be null); they
     *     never change the decision
     */
    public AuthorizeResult authorizeEntity(
            EntityData principal,
            String action,
            JSONObject resource,
            JSONObject context,
            AuthorizeOptions options) throws AuthorizeException, EntityException {
        return authorizeEntity(principal, action, resource, context, options, null);
    }

    /**
     * Same as {@link #authorizeEntity(EntityData, String, JSONObject, JSONObject, AuthorizeOptions)}, with
     * policies for this request only.
     *
     * @param customPolicies compiled policies that decide together with the policy
     *     store (may be null)
     */
    public AuthorizeResult authorizeEntity(
            EntityData principal,
            String action,
            JSONObject resource,
            JSONObject context,
            AuthorizeOptions options,
            CustomPolicies customPolicies) throws AuthorizeException, EntityException {

        if (resource == null) {
            throw new IllegalArgumentException("resource must not be null");
        }
        EntityData resourceObj = EntityData.Companion.fromJson(resource.toString());
        String contextStr = context != null ? context.toString() : "{}";
        requireOpen(customPolicies);
        return cedarling.authorize(
                principal, action, resourceObj, new JsonValue(contextStr), options, customPolicies);
    }

    /**
     * Old name of {@link #authorize(String, String, JSONObject, JSONObject)}.
     *
     * @deprecated Deprecated since 2.8.0, removed in 2.10.0: use
     *     {@link #authorize(String, String, JSONObject, JSONObject)}
     */
    @Deprecated(since = "2.8.0", forRemoval = true)
    public AuthorizeResult authorizeUnsigned(
            String principalJson,
            String action,
            JSONObject resource,
            JSONObject context) throws AuthorizeException, EntityException {
        return authorize(principalJson, action, resource, context);
    }

    /**
     * Old name of {@link #authorize(String, String, JSONObject, JSONObject, AuthorizeOptions)}.
     *
     * @deprecated Deprecated since 2.8.0, removed in 2.10.0: use
     *     {@link #authorize(String, String, JSONObject, JSONObject, AuthorizeOptions)}
     */
    @Deprecated(since = "2.8.0", forRemoval = true)
    public AuthorizeResult authorizeUnsigned(
            String principalJson,
            String action,
            JSONObject resource,
            JSONObject context,
            AuthorizeOptions options) throws AuthorizeException, EntityException {
        return authorize(principalJson, action, resource, context, options);
    }

    /**
     * Old name of {@link #authorizeEntity(EntityData, String, JSONObject, JSONObject)}.
     *
     * @deprecated Deprecated since 2.8.0, removed in 2.10.0: use
     *     {@link #authorizeEntity(EntityData, String, JSONObject, JSONObject)}
     */
    @Deprecated(since = "2.8.0", forRemoval = true)
    public AuthorizeResult authorizeUnsignedEntity(
            EntityData principal,
            String action,
            JSONObject resource,
            JSONObject context) throws AuthorizeException, EntityException {
        return authorizeEntity(principal, action, resource, context);
    }

    /**
     * Old name of
     * {@link #authorizeEntity(EntityData, String, JSONObject, JSONObject, AuthorizeOptions)}.
     *
     * @deprecated Deprecated since 2.8.0, removed in 2.10.0: use
     *     {@link #authorizeEntity(EntityData, String, JSONObject, JSONObject, AuthorizeOptions)}
     */
    @Deprecated(since = "2.8.0", forRemoval = true)
    public AuthorizeResult authorizeUnsignedEntity(
            EntityData principal,
            String action,
            JSONObject resource,
            JSONObject context,
            AuthorizeOptions options) throws AuthorizeException, EntityException {
        return authorizeEntity(principal, action, resource, context, options);
    }

    // ── authorize_batch ─────────────────────────────────────────────────

    /**
     * Authorize a batch of requests against a pre-built {@link EntityData}
     * principal, with entity data supplied by the caller.
     *
     * <p>Setup work (principal build + pushed-data snapshot) runs once and each
     * item is evaluated in input order. Batch-level failures (validation,
     * principal parse) throw; per-item failures return failed outcomes containing
     * {@code BatchItemError}, while only successful outcomes with {@code decision=false}
     * represent Cedar {@code Deny} decisions without affecting other items.</p>
     *
     * <p>Named {@code ...Entity} rather than overloaded so a null principal
     * isn't ambiguous — mirrors {@link #authorizeEntity}.</p>
     *
     * @param principal optional principal entity, or null for partial evaluation
     * @param items list of {@link BatchItem} objects evaluated in input order
     * @return response with {@code batch_id} and per-item results
     */
    public BatchAuthorizeUnsignedResponse authorizeBatchEntity(
            EntityData principal,
            List<BatchItem> items) throws AuthorizeException {
        return authorizeBatchEntity(principal, items, null);
    }

    /**
     * Same as {@link #authorizeBatchEntity(EntityData, List)}, with
     * per-call options that apply to the whole batch.
     *
     * @param options per-call options such as a TRACE context (may be null); they
     *     never change the decision
     */
    public BatchAuthorizeUnsignedResponse authorizeBatchEntity(
            EntityData principal,
            List<BatchItem> items,
            AuthorizeOptions options) throws AuthorizeException {
        return authorizeBatchEntity(principal, items, options, null);
    }

    /**
     * Same as {@link #authorizeBatchEntity(EntityData, List, AuthorizeOptions)}, with
     * policies for this batch only.
     *
     * @param customPolicies compiled policies that decide together with the policy
     *     store (may be null)
     */
    public BatchAuthorizeUnsignedResponse authorizeBatchEntity(
            EntityData principal,
            List<BatchItem> items,
            AuthorizeOptions options,
            CustomPolicies customPolicies) throws AuthorizeException {
        if (items == null) {
            throw new IllegalArgumentException("items must not be null");
        }
        requireOpen(customPolicies);
        return cedarling.authorizeBatch(principal, items, options, customPolicies);
    }

    /**
     * Authorize a batch of requests with a JSON-string principal.
     * Parses {@code principalJson} into {@link EntityData}; pass null for
     * partial evaluation. If you already have an {@link EntityData}, use
     * {@link #authorizeBatchEntity(EntityData, List)}.
     *
     * @param principalJson principal as a JSON string, or null for no asserted principal
     * @param items list of {@link BatchItem} objects
     */
    public BatchAuthorizeUnsignedResponse authorizeBatch(
            String principalJson,
            List<BatchItem> items) throws AuthorizeException, EntityException {
        return authorizeBatch(principalJson, items, null);
    }

    /**
     * Same as {@link #authorizeBatch(String, List)}, with per-call
     * options that apply to the whole batch.
     *
     * @param options per-call options such as a TRACE context (may be null); they
     *     never change the decision
     */
    public BatchAuthorizeUnsignedResponse authorizeBatch(
            String principalJson,
            List<BatchItem> items,
            AuthorizeOptions options) throws AuthorizeException, EntityException {
        return authorizeBatch(principalJson, items, options, null);
    }

    /**
     * Same as {@link #authorizeBatch(String, List, AuthorizeOptions)}, with
     * policies for this batch only.
     *
     * @param customPolicies compiled policies that decide together with the policy
     *     store (may be null)
     */
    public BatchAuthorizeUnsignedResponse authorizeBatch(
            String principalJson,
            List<BatchItem> items,
            AuthorizeOptions options,
            CustomPolicies customPolicies) throws AuthorizeException, EntityException {
        EntityData principal =
                principalJson != null ? EntityData.Companion.fromJson(principalJson) : null;
        return authorizeBatchEntity(principal, items, options, customPolicies);
    }

    /**
     * Old name of {@link #authorizeBatchEntity(EntityData, List)}.
     *
     * @deprecated Deprecated since 2.8.0, removed in 2.10.0: use
     *     {@link #authorizeBatchEntity(EntityData, List)}
     */
    @Deprecated(since = "2.8.0", forRemoval = true)
    public BatchAuthorizeUnsignedResponse authorizeUnsignedBatchEntity(
            EntityData principal,
            List<BatchItem> items) throws AuthorizeException {
        return authorizeBatchEntity(principal, items);
    }

    /**
     * Old name of {@link #authorizeBatchEntity(EntityData, List, AuthorizeOptions)}.
     *
     * @deprecated Deprecated since 2.8.0, removed in 2.10.0: use
     *     {@link #authorizeBatchEntity(EntityData, List, AuthorizeOptions)}
     */
    @Deprecated(since = "2.8.0", forRemoval = true)
    public BatchAuthorizeUnsignedResponse authorizeUnsignedBatchEntity(
            EntityData principal,
            List<BatchItem> items,
            AuthorizeOptions options) throws AuthorizeException {
        return authorizeBatchEntity(principal, items, options);
    }

    /**
     * Old name of {@link #authorizeBatch(String, List)}.
     *
     * @deprecated Deprecated since 2.8.0, removed in 2.10.0: use
     *     {@link #authorizeBatch(String, List)}
     */
    @Deprecated(since = "2.8.0", forRemoval = true)
    public BatchAuthorizeUnsignedResponse authorizeUnsignedBatch(
            String principalJson,
            List<BatchItem> items) throws AuthorizeException, EntityException {
        return authorizeBatch(principalJson, items);
    }

    /**
     * Old name of {@link #authorizeBatch(String, List, AuthorizeOptions)}.
     *
     * @deprecated Deprecated since 2.8.0, removed in 2.10.0: use
     *     {@link #authorizeBatch(String, List, AuthorizeOptions)}
     */
    @Deprecated(since = "2.8.0", forRemoval = true)
    public BatchAuthorizeUnsignedResponse authorizeUnsignedBatch(
            String principalJson,
            List<BatchItem> items,
            AuthorizeOptions options) throws AuthorizeException, EntityException {
        return authorizeBatch(principalJson, items, options);
    }

    // ── authorize_multi_issuer_batch ────────────────────────────────────

    /**
     * Authorize a batch of multi-issuer requests against one shared token set.
     *
     * <p>Tokens are validated and token/issuer entities built once, then each
     * item is evaluated in input order. Batch-level failures (validation, JWT
     * verification, status-list refresh) throw; per-item failures return failed
     * outcomes containing {@code BatchItemError}, while only successful outcomes with
     * {@code decision=false} represent Cedar {@code Deny} decisions.</p>
     *
     * @param tokens shared {@link TokenInput} list
     * @param items list of {@link BatchItem} objects
     * @return response with {@code batch_id} and per-item results
     */
    public BatchAuthorizeMultiIssuerResponse authorizeMultiIssuerBatch(
            List<TokenInput> tokens,
            List<BatchItem> items) throws AuthorizeException {
        return authorizeMultiIssuerBatch(tokens, items, null);
    }

    /**
     * Same as {@link #authorizeMultiIssuerBatch(List, List)}, with per-call
     * options that apply to the whole batch.
     *
     * @param options per-call options such as a TRACE context (may be null); they
     *     never change the decision
     */
    public BatchAuthorizeMultiIssuerResponse authorizeMultiIssuerBatch(
            List<TokenInput> tokens,
            List<BatchItem> items,
            AuthorizeOptions options) throws AuthorizeException {
        return authorizeMultiIssuerBatch(tokens, items, options, null);
    }

    /**
     * Same as {@link #authorizeMultiIssuerBatch(List, List, AuthorizeOptions)}, with
     * policies for this batch only.
     *
     * @param customPolicies compiled policies that decide together with the policy
     *     store (may be null)
     */
    public BatchAuthorizeMultiIssuerResponse authorizeMultiIssuerBatch(
            List<TokenInput> tokens,
            List<BatchItem> items,
            AuthorizeOptions options,
            CustomPolicies customPolicies) throws AuthorizeException {
        if (tokens == null) {
            throw new IllegalArgumentException("tokens must not be null");
        }
        if (items == null) {
            throw new IllegalArgumentException("items must not be null");
        }
        requireOpen(customPolicies);
        return cedarling.authorizeMultiIssuerBatch(tokens, items, options, customPolicies);
    }

    /**
     * Convenience overload: build the token list from a mapping-name →
     * JWT-string {@code Map}. Same rules apply as
     * {@link #authorizeMultiIssuer(Map, String, JSONObject, JSONObject)}.
     *
     * @param tokens map of token mapping name → JWT string
     * @param items list of {@link BatchItem} objects
     */
    public BatchAuthorizeMultiIssuerResponse authorizeMultiIssuerBatch(
            Map<String, String> tokens,
            List<BatchItem> items) throws AuthorizeException {
        return authorizeMultiIssuerBatch(tokens, items, null);
    }

    /**
     * Same as {@link #authorizeMultiIssuerBatch(Map, List)}, with per-call
     * options that apply to the whole batch.
     *
     * @param options per-call options such as a TRACE context (may be null); they
     *     never change the decision
     */
    public BatchAuthorizeMultiIssuerResponse authorizeMultiIssuerBatch(
            Map<String, String> tokens,
            List<BatchItem> items,
            AuthorizeOptions options) throws AuthorizeException {
        return authorizeMultiIssuerBatch(tokens, items, options, null);
    }

    /**
     * Same as {@link #authorizeMultiIssuerBatch(Map, List, AuthorizeOptions)}, with
     * policies for this batch only.
     *
     * @param customPolicies compiled policies that decide together with the policy
     *     store (may be null)
     */
    public BatchAuthorizeMultiIssuerResponse authorizeMultiIssuerBatch(
            Map<String, String> tokens,
            List<BatchItem> items,
            AuthorizeOptions options,
            CustomPolicies customPolicies) throws AuthorizeException {
        List<TokenInput> tokenInputs = toTokenInputs(tokens);
        return authorizeMultiIssuerBatch(tokenInputs, items, options, customPolicies);
    }

    /**
     * Build a single {@link BatchItem} from JSON pieces. Convenience helper so
     * callers can construct items without importing UniFFI types.
     *
     * @param resource resource as JSONObject (must not be null)
     * @param action Cedar action (e.g. {@code "Jans::Action::\"Read\""})
     * @param context context as JSONObject (may be null; sent as {@code null} to
     *     the engine, which defaults it to {@code {}})
     */
    public BatchItem batchItemFromJson(
            JSONObject resource, String action, JSONObject context) throws EntityException {
        if (resource == null) {
            throw new IllegalArgumentException("resource must not be null");
        }
        EntityData resourceObj = EntityData.Companion.fromJson(resource.toString());
        JsonValue contextJson = context != null ? new JsonValue(context.toString()) : null;
        return new BatchItem(resourceObj, action, contextJson);
    }

    /**
     * Returns {@code true} when the batch item was evaluated by Cedar (Allow or
     * Deny); {@code false} when it failed to build.
     */
    public static boolean isOk(BatchItemUnsignedOutcome outcome) {
        return outcome instanceof BatchItemUnsignedOutcome.Success;
    }

    /**
     * Extract the {@link AuthorizeResult} from a Success outcome.
     *
     * @throws IllegalStateException when the outcome is Failed (call
     *     {@link #getError(BatchItemUnsignedOutcome)} to inspect the error).
     */
    public static AuthorizeResult unwrap(BatchItemUnsignedOutcome outcome) {
        if (outcome instanceof BatchItemUnsignedOutcome.Success) {
            return ((BatchItemUnsignedOutcome.Success) outcome).getResult();
        }
        throw new IllegalStateException("BatchItemUnsignedOutcome is Failed");
    }

    /**
     * Return the {@link BatchItemError} when the outcome is Failed, or
     * {@code null} on Success.
     */
    public static BatchItemError getError(BatchItemUnsignedOutcome outcome) {
        if (outcome instanceof BatchItemUnsignedOutcome.Failed) {
            return ((BatchItemUnsignedOutcome.Failed) outcome).getError();
        }
        return null;
    }

    /** Multi-issuer analog of {@link #isOk(BatchItemUnsignedOutcome)}. */
    public static boolean isOk(BatchItemMultiIssuerOutcome outcome) {
        return outcome instanceof BatchItemMultiIssuerOutcome.Success;
    }

    /** Multi-issuer analog of {@link #unwrap(BatchItemUnsignedOutcome)}. */
    public static MultiIssuerAuthorizeResult unwrap(BatchItemMultiIssuerOutcome outcome) {
        if (outcome instanceof BatchItemMultiIssuerOutcome.Success) {
            return ((BatchItemMultiIssuerOutcome.Success) outcome).getResult();
        }
        throw new IllegalStateException("BatchItemMultiIssuerOutcome is Failed");
    }

    /** Multi-issuer analog of {@link #getError(BatchItemUnsignedOutcome)}. */
    public static BatchItemError getError(BatchItemMultiIssuerOutcome outcome) {
        if (outcome instanceof BatchItemMultiIssuerOutcome.Failed) {
            return ((BatchItemMultiIssuerOutcome.Failed) outcome).getError();
        }
        return null;
    }

    public String getLogById(String id) throws LogException {
        return cedarling.getLogById(id);
    }

    public List<String> getLogIds() {
        return cedarling.getLogIds();
    }

    public List<String> getLogsByRequestId(String requestId) throws LogException {
        return cedarling.getLogsByRequestId(requestId);
    }

    public List<String> getLogsByRequestIdAndTag(String requestId, String tag) throws LogException {
        return cedarling.getLogsByRequestIdAndTag(requestId, tag);
    }

    public List<String> getLogsByTag(String tag) throws LogException {
        return cedarling.getLogsByTag(tag);
    }

    public List<String> popLogs() throws LogException {
        return cedarling.popLogs();
    }

    /**
     * Push a value into the data store with an optional TTL.
     * If the key already exists, the value will be replaced.
     * If TTL is not provided, the default TTL from configuration is used.
     *
     * @param key The key for the data entry
     * @param value The value to store (as JSONObject)
     * @param ttlSecs Optional TTL in seconds (null uses default from config)
     * @throws DataException If the operation fails
     */
    public void pushDataCtx(String key, JSONObject value, Long ttlSecs) throws DataException {
        if (key == null || key.isEmpty()) {
            throw new DataException.InvalidKey();
        }
        if (value == null) {
            throw new DataException.SerializationException("value cannot be null");
        }
        cedarling.pushDataCtx(key, new JsonValue(value.toString()), ttlSecs);
    }

    /**
     * Push a value into the data store with an optional TTL.
     * If the key already exists, the value will be replaced.
     * If TTL is not provided, the default TTL from configuration is used.
     *
     * @param key The key for the data entry
     * @param value The value to store (as JSON string)
     * @param ttlSecs Optional TTL in seconds (null uses default from config)
     * @throws DataException If the operation fails
     */
    public void pushDataCtx(String key, String value, Long ttlSecs) throws DataException {
        if (key == null || key.isEmpty()) {
            throw new DataException.InvalidKey();
        }
        if (value == null) {
            throw new DataException.SerializationException("value cannot be null");
        }
        cedarling.pushDataCtx(key, new JsonValue(value), ttlSecs);
    }

    /**
     * Push a value into the data store without TTL (uses default from config).
     *
     * @param key The key for the data entry
     * @param value The value to store (as JSONObject)
     * @throws DataException If the operation fails
     */
    public void pushDataCtx(String key, JSONObject value) throws DataException {
        pushDataCtx(key, value, null);
    }

    /**
     * Push a value into the data store without TTL (uses default from config).
     *
     * @param key The key for the data entry
     * @param value The value to store (as JSON string)
     * @throws DataException If the operation fails
     */
    public void pushDataCtx(String key, String value) throws DataException {
        pushDataCtx(key, value, null);
    }

    /**
     * Get a value from the data store by key.
     * Returns null if the key doesn't exist or the entry has expired.
     *
     * @param key The key to retrieve
     * @return The value as an Object (JSONObject, JSONArray, String, Number, Boolean, or null), or null if not found
     * @throws DataException If the operation fails
     */
    public Object getDataCtx(String key) throws DataException {
        JsonValue result = cedarling.getDataCtx(key);
        if (result == null) {
            return null;
        }
        try {
            org.json.JSONTokener tokener = new org.json.JSONTokener(result.getValue());
            Object value = tokener.nextValue();
            if (value == org.json.JSONObject.NULL) {
                return null;
            }
            return value;
        } catch (org.json.JSONException e) {
            throw new DataException.SerializationException("Failed to parse JSON result: " + e.getMessage());
        }
    }

    /**
     * Get a data entry with full metadata by key.
     * Returns null if the key doesn't exist or the entry has expired.
     *
     * @param key The key to retrieve
     * @return A DataEntry object with metadata, or null if not found
     * @throws DataException If the operation fails
     */
    public DataEntry getDataEntryCtx(String key) throws DataException {
        return cedarling.getDataEntryCtx(key);
    }

    /**
     * Remove a value from the data store by key.
     *
     * @param key The key to remove
     * @return True if the key existed and was removed, False otherwise
     * @throws DataException If the operation fails
     */
    public boolean removeDataCtx(String key) throws DataException {
        return cedarling.removeDataCtx(key);
    }

    /**
     * Clear all entries from the data store.
     *
     * @throws DataException If the operation fails
     */
    public void clearDataCtx() throws DataException {
        cedarling.clearDataCtx();
    }

    /**
     * List all entries with their metadata.
     *
     * @return A list of DataEntry objects
     * @throws DataException If the operation fails
     */
    public List<DataEntry> listDataCtx() throws DataException {
        return cedarling.listDataCtx();
    }

    /**
     * Get statistics about the data store.
     *
     * @return A DataStoreStats object
     * @throws DataException If the operation fails
     */
    public DataStoreStats getStatsCtx() throws DataException {
        return cedarling.getStatsCtx();
    }

    @Override
    public void close() {
        cedarling.close();
    }

    public Cedarling getCedarling() {
        return cedarling;
    }

    public boolean isTrustedIssuerLoadedByName(String issuerName) {
        return cedarling.isTrustedIssuerLoadedByName(issuerName);
    }

    public boolean isTrustedIssuerLoadedByIss(String issClaim) {
        return cedarling.isTrustedIssuerLoadedByIss(issClaim);
    }

    public long totalIssuers() {
        return cedarling.totalIssuers();
    }

    public long loadedTrustedIssuersCount() {
        return cedarling.loadedTrustedIssuersCount();
    }

    public List<String> loadedTrustedIssuerIds() {
        return cedarling.loadedTrustedIssuerIds();
    }

    public List<String> failedTrustedIssuerIds() {
        return cedarling.failedTrustedIssuerIds();
    }
}
