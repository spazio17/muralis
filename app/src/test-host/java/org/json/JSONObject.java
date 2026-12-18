/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.json;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The host tests' stand-in for Android's org.json: the handful of calls Automations makes,
 * over TinyJson, so the rules' vocabulary, storage and engine run without the SDK.
 */
public class JSONObject {
    public static final Object NULL = new Object();
    final Map<String, Object> map;

    public JSONObject() {
        map = new LinkedHashMap<>();
    }

    JSONObject(Map<String, Object> map) {
        this.map = map;
    }

    public JSONObject(String text) throws JSONException {
        try {
            map = org.spazio17.muralis.HostJson.object(org.spazio17.muralis.HostJson.parse(text));
        } catch (RuntimeException malformed) {
            throw new JSONException(malformed.getMessage());
        }
    }

    public JSONObject put(String key, Object value) throws JSONException {
        map.put(key, value instanceof JSONArray ? ((JSONArray) value).list
                : value instanceof JSONObject ? ((JSONObject) value).map : value);
        return this;
    }

    public JSONObject put(String key, int value) throws JSONException {
        map.put(key, (long) value);
        return this;
    }

    public JSONObject put(String key, long value) throws JSONException {
        map.put(key, value);
        return this;
    }

    public JSONObject put(String key, double value) throws JSONException {
        map.put(key, value);
        return this;
    }

    public JSONObject put(String key, boolean value) throws JSONException {
        map.put(key, value);
        return this;
    }

    public boolean has(String key) {
        return map.containsKey(key);
    }

    public String optString(String key, String fallback) {
        Object value = map.get(key);
        return value == null ? fallback : String.valueOf(value);
    }

    public int optInt(String key, int fallback) {
        Object value = map.get(key);
        return value instanceof Number ? ((Number) value).intValue() : fallback;
    }

    public long optLong(String key, long fallback) {
        Object value = map.get(key);
        return value instanceof Number ? ((Number) value).longValue() : fallback;
    }

    public double optDouble(String key, double fallback) {
        Object value = map.get(key);
        return value instanceof Number ? ((Number) value).doubleValue() : fallback;
    }

    public boolean optBoolean(String key, boolean fallback) {
        Object value = map.get(key);
        return value instanceof Boolean ? (Boolean) value : fallback;
    }

    public boolean optBoolean(String key) {
        return optBoolean(key, false);
    }

    public JSONArray optJSONArray(String key) {
        Object value = map.get(key);
        if (!(value instanceof List)) {
            return null;
        }
        JSONArray array = new JSONArray();
        for (Object one : (List<?>) value) {
            array.list.add(one);
        }
        return array;
    }

    /** The value as org.json hands it out: a nested object as a JSONObject, a list as an array. */
    public Object opt(String key) {
        Object value = map.get(key);
        if (value instanceof Map) {
            return optJSONObject(key);
        }
        return value instanceof List ? optJSONArray(key) : value;
    }

    public JSONObject optJSONObject(String key) {
        Object value = map.get(key);
        return value instanceof Map ? new JSONObject(org.spazio17.muralis.HostJson.object(value)) : null;
    }

    @Override
    public String toString() {
        return org.spazio17.muralis.HostJson.write(map);
    }
}
