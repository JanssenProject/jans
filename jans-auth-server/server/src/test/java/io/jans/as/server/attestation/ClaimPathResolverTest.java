/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.server.attestation;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;

import org.json.JSONArray;
import org.json.JSONObject;
import org.testng.annotations.Test;

public class ClaimPathResolverTest {

    private final JSONObject claims = new JSONObject()
            .put("x-ms-sevsnpvm-launchmeasurement", "abc")
            .put("x-ms-sevsnpvm-is-debuggable", false)
            .put("debug_str", "true")
            .put("x-ms-runtime", new JSONObject().put("keys", new JSONArray()
                    .put(new JSONObject().put("kid", "HCLAkPub"))
                    .put(new JSONObject().put("kid", "HCLTransferKey"))))
            .put("submods", new JSONObject().put("container", new JSONObject().put("image_digest", "sha256:1")))
            .put("embedded", "{\"inner\":{\"value\":42}}")
            .put("nothing", JSONObject.NULL);

    @Test
    public void resolveString_topLevelAndNestedPaths() {
        assertEquals(ClaimPathResolver.resolveString(claims, "x-ms-sevsnpvm-launchmeasurement"), "abc");
        assertEquals(ClaimPathResolver.resolveString(claims, "submods.container.image_digest"), "sha256:1");
    }

    @Test
    public void resolve_arrayIndex() {
        assertEquals(ClaimPathResolver.resolveString(claims, "x-ms-runtime.keys[1].kid"), "HCLTransferKey");
    }

    @Test
    public void resolve_arrayIndexOutOfRange_returnsNull() {
        assertNull(ClaimPathResolver.resolve(claims, "x-ms-runtime.keys[5].kid"));
        assertNull(ClaimPathResolver.resolve(claims, "x-ms-runtime.keys[-1]"));
    }

    @Test
    public void resolve_jsonEncodedStringMember_isTraversed() {
        assertEquals(ClaimPathResolver.resolveString(claims, "embedded.inner.value"), "42");
    }

    @Test
    public void resolve_missingOrBlankPath_returnsNull() {
        assertNull(ClaimPathResolver.resolve(claims, "submods.missing.value"));
        assertNull(ClaimPathResolver.resolve(claims, ""));
        assertNull(ClaimPathResolver.resolve(claims, "a..b"));
        assertNull(ClaimPathResolver.resolve(null, "a"));
        assertNull(ClaimPathResolver.resolve(claims, "nothing"));
    }

    @Test
    public void resolveString_forObjectOrArray_returnsNull() {
        assertNull(ClaimPathResolver.resolveString(claims, "x-ms-runtime"));
        assertNull(ClaimPathResolver.resolveString(claims, "x-ms-runtime.keys"));
    }

    @Test
    public void resolveArrayAndObject() {
        assertNotNull(ClaimPathResolver.resolveArray(claims, "x-ms-runtime.keys"));
        assertNotNull(ClaimPathResolver.resolveObject(claims, "submods.container"));
        assertNull(ClaimPathResolver.resolveArray(claims, "submods"));
    }

    @Test
    public void resolveBoolean_booleanAndStringValues() {
        assertEquals(ClaimPathResolver.resolveBoolean(claims, "x-ms-sevsnpvm-is-debuggable"), Boolean.FALSE);
        assertEquals(ClaimPathResolver.resolveBoolean(claims, "debug_str"), Boolean.TRUE);
        assertNull(ClaimPathResolver.resolveBoolean(claims, "x-ms-sevsnpvm-launchmeasurement"));
    }

    @Test
    public void resolve_malformedIndex_returnsNull() {
        assertNull(ClaimPathResolver.resolve(claims, "x-ms-runtime.keys[a]"));
        assertNull(ClaimPathResolver.resolve(claims, "x-ms-runtime.keys[0"));
    }
}
