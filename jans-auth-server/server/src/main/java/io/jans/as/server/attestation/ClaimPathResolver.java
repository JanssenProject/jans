/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.server.attestation;

import org.apache.commons.lang3.StringUtils;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Resolves dotted claim paths ({@code x-ms-runtime.keys}, {@code submods.container.image_digest}, {@code cnf.jwk},
 * {@code keys[0].kid}) over already-verified verifier result claims. A member whose value is a JSON-encoded object or
 * array string is traversed as that object or array.
 */
public final class ClaimPathResolver {

    private ClaimPathResolver() {
    }

    /**
     * @return the value at {@code path}, or {@code null} when the path is blank or any segment is missing
     */
    public static Object resolve(JSONObject claims, String path) {
        if (claims == null || StringUtils.isBlank(path)) {
            return null;
        }

        Object current = claims;
        for (String segment : path.split("\\.")) {
            if (segment.isEmpty()) {
                return null;
            }

            String name = segment;
            Integer index = null;
            int bracket = segment.indexOf('[');
            if (bracket >= 0) {
                if (!segment.endsWith("]")) {
                    return null;
                }
                name = segment.substring(0, bracket);
                try {
                    index = Integer.parseInt(segment.substring(bracket + 1, segment.length() - 1));
                } catch (NumberFormatException e) {
                    return null;
                }
            }

            current = unwrapJsonString(current);
            if (!name.isEmpty()) {
                if (!(current instanceof JSONObject) || !((JSONObject) current).has(name)) {
                    return null;
                }
                current = ((JSONObject) current).get(name);
            }

            if (index != null) {
                current = unwrapJsonString(current);
                if (!(current instanceof JSONArray)) {
                    return null;
                }
                JSONArray array = (JSONArray) current;
                if (index < 0 || index >= array.length()) {
                    return null;
                }
                current = array.get(index);
            }

            if (current == JSONObject.NULL) {
                return null;
            }
        }
        return current;
    }

    public static String resolveString(JSONObject claims, String path) {
        Object value = resolve(claims, path);
        if (value == null || value instanceof JSONObject || value instanceof JSONArray) {
            return null;
        }
        return value.toString();
    }

    public static JSONObject resolveObject(JSONObject claims, String path) {
        Object value = unwrapJsonString(resolve(claims, path));
        return value instanceof JSONObject ? (JSONObject) value : null;
    }

    public static JSONArray resolveArray(JSONObject claims, String path) {
        Object value = unwrapJsonString(resolve(claims, path));
        return value instanceof JSONArray ? (JSONArray) value : null;
    }

    /**
     * @return {@code Boolean.TRUE}/{@code FALSE} for boolean or "true"/"false" string values, otherwise {@code null}
     */
    public static Boolean resolveBoolean(JSONObject claims, String path) {
        Object value = resolve(claims, path);
        if (value instanceof Boolean) {
            return (Boolean) value;
        }
        if (value instanceof String) {
            if ("true".equalsIgnoreCase((String) value)) {
                return Boolean.TRUE;
            }
            if ("false".equalsIgnoreCase((String) value)) {
                return Boolean.FALSE;
            }
        }
        return null;
    }

    private static Object unwrapJsonString(Object value) {
        if (value instanceof String) {
            String trimmed = ((String) value).trim();
            try {
                if (trimmed.startsWith("{")) {
                    return new JSONObject(trimmed);
                }
                if (trimmed.startsWith("[")) {
                    return new JSONArray(trimmed);
                }
            } catch (JSONException e) {
                return value;
            }
        }
        return value;
    }
}
