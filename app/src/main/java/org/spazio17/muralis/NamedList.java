/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A name taken away leaves a marker, so that two copies merge, the newer winning, and a deletion
 * carries over.
 */
final class NamedList {
    static final int MAX_DELETED = 100;

    private final Map<String, String> names = new LinkedHashMap<>();
    private final Map<String, Long> changedAt = new LinkedHashMap<>();
    private final Map<String, Long> deleted = new LinkedHashMap<>();

    static NamedList parse(String json) {
        NamedList list = new NamedList();
        if (json == null || json.isEmpty()) {
            return list;
        }
        try {
            JSONObject document = new JSONObject(json);
            JSONArray entries = document.optJSONArray("names");
            for (int index = 0; entries != null && index < entries.length(); index++) {
                JSONObject one = entries.optJSONObject(index);
                if (one != null && !one.optString("id", "").isEmpty()
                        && !one.optString("name", "").isEmpty()) {
                    list.names.put(one.optString("id", ""), one.optString("name", ""));
                    list.changedAt.put(one.optString("id", ""), one.optLong("changed_at", 0));
                }
            }
            JSONArray gone = document.optJSONArray("deleted");
            for (int index = 0; gone != null && index < gone.length(); index++) {
                JSONObject one = gone.optJSONObject(index);
                if (one != null && !one.optString("id", "").isEmpty()) {
                    list.deleted.put(one.optString("id", ""), one.optLong("deleted_at", 0));
                }
            }
        } catch (JSONException broken) {
            return new NamedList();
        }
        return list;
    }

    String name(String id) {
        String name = names.get(id);
        return name == null ? "" : name;
    }

    Map<String, String> names() {
        return new LinkedHashMap<>(names);
    }

    void set(String id, String name, long now) {
        String clean = name == null ? "" : name.trim();
        if (clean.isEmpty()) {
            if (names.remove(id) != null) {
                changedAt.remove(id);
                deleted.remove(id);
                deleted.put(id, now);
            }
            return;
        }
        if (!clean.equals(names.get(id))) {
            names.put(id, clean);
            changedAt.put(id, now);
            deleted.remove(id);
        }
    }

    String store() {
        JSONObject document = new JSONObject();
        try {
            JSONArray entries = new JSONArray();
            for (Map.Entry<String, String> one : names.entrySet()) {
                JSONObject entry = new JSONObject();
                entry.put("id", one.getKey());
                entry.put("name", one.getValue());
                Long at = changedAt.get(one.getKey());
                entry.put("changed_at", at == null ? 0L : at);
                entries.put(entry);
            }
            document.put("names", entries);
            List<Map.Entry<String, Long>> markers = new ArrayList<>(deleted.entrySet());
            JSONArray gone = new JSONArray();
            for (int index = Math.max(0, markers.size() - MAX_DELETED); index < markers.size();
                    index++) {
                JSONObject marker = new JSONObject();
                marker.put("id", markers.get(index).getKey());
                marker.put("deleted_at", markers.get(index).getValue());
                gone.put(marker);
            }
            document.put("deleted", gone);
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
        return document.toString();
    }
}
