/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

final class PlaylistDocument {
    static final int MAX_PLAYLISTS = 32;
    static final int MAX_PICTURES = 1000;
    static final int MAX_NAME_LENGTH = 60;
    static final String GONE = "that album is gone";
    private static final int VERSION = 1;

    static final class Playlist {
        final String id;
        String name;
        long createdAt;
        long updatedAt;
        boolean active;
        final List<String> items = new ArrayList<>();

        Playlist(String id, String name, long createdAt) {
            this.id = id;
            this.name = name;
            this.createdAt = createdAt;
            this.updatedAt = createdAt;
        }
    }

    private final List<Playlist> playlists = new ArrayList<>();

    static PlaylistDocument empty() {
        return new PlaylistDocument();
    }

    /**
     * Malformed JSON throws: the caller must keep the file, since starting again would throw away
     * somebody's playlists.
     */
    static PlaylistDocument parse(String text) {
        Map<String, Object> root = TinyJson.object(TinyJson.parse(text));
        PlaylistDocument document = new PlaylistDocument();
        for (Object entry : TinyJson.array(root.get("playlists"))) {
            Map<String, Object> stored = TinyJson.object(entry);
            String id = TinyJson.string(stored, "id", "");
            String name = TinyJson.string(stored, "name", "");
            if (id.isEmpty() || name.trim().isEmpty()) {
                continue;
            }
            long created = TinyJson.number(stored, "createdAt", 0L);
            Playlist playlist = new Playlist(id, name.trim(), created);
            playlist.updatedAt = TinyJson.number(stored, "updatedAt", created);
            playlist.active = TinyJson.flag(stored, "active", false);
            for (Object item : TinyJson.array(stored.get("items"))) {
                if (item instanceof String && !((String) item).isEmpty()) {
                    playlist.items.add((String) item);
                }
            }
            document.playlists.add(playlist);
        }
        document.normalise();
        return document;
    }

    String toJson() {
        List<Object> stored = new ArrayList<>();
        for (Playlist playlist : playlists) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("id", playlist.id);
            entry.put("name", playlist.name);
            entry.put("createdAt", playlist.createdAt);
            entry.put("updatedAt", playlist.updatedAt);
            entry.put("active", playlist.active);
            entry.put("items", new ArrayList<Object>(playlist.items));
            stored.add(entry);
        }
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("version", VERSION);
        root.put("playlists", stored);
        return TinyJson.write(root);
    }

    private void normalise() {
        Set<String> ids = new LinkedHashSet<>();
        Set<String> names = new LinkedHashSet<>();
        boolean activeSeen = false;
        for (int i = 0; i < playlists.size(); i++) {
            Playlist playlist = playlists.get(i);
            if (!ids.add(playlist.id) || !names.add(key(playlist.name))
                    || ids.size() > MAX_PLAYLISTS) {
                playlists.remove(i--);
                continue;
            }
            Set<String> seen = new LinkedHashSet<>(playlist.items);
            if (seen.size() != playlist.items.size() || seen.size() > MAX_PICTURES) {
                playlist.items.clear();
                for (String uri : seen) {
                    if (playlist.items.size() >= MAX_PICTURES) {
                        break;
                    }
                    playlist.items.add(uri);
                }
            }
            if (playlist.active && activeSeen) {
                playlist.active = false;
            }
            activeSeen |= playlist.active;
        }
    }

    private static String key(String name) {
        return name.trim().toLowerCase(Locale.ROOT);
    }

    List<Playlist> all() {
        return new ArrayList<>(playlists);
    }

    int size() {
        return playlists.size();
    }

    Playlist byId(String id) {
        for (Playlist playlist : playlists) {
            if (playlist.id.equals(id)) {
                return playlist;
            }
        }
        return null;
    }

    Playlist byName(String name) {
        for (Playlist playlist : playlists) {
            if (key(playlist.name).equals(key(name == null ? "" : name))) {
                return playlist;
            }
        }
        return null;
    }

    Playlist active() {
        for (Playlist playlist : playlists) {
            if (playlist.active) {
                return playlist;
            }
        }
        return null;
    }

    String nameProblem(String name, String exceptId) {
        String trimmed = name == null ? "" : name.trim();
        if (trimmed.isEmpty()) {
            return "an album needs a name";
        }
        if (trimmed.length() > MAX_NAME_LENGTH) {
            return "a name is at most " + MAX_NAME_LENGTH + " characters";
        }
        Playlist existing = byName(trimmed);
        if (existing != null && !existing.id.equals(exceptId)) {
            return "there is already an album called " + existing.name;
        }
        return null;
    }

    String create(String id, String name, long now) {
        if (id == null || id.isEmpty()) {
            return "an album needs an identifier";
        }
        if (byId(id) != null) {
            return "that album already exists";
        }
        if (playlists.size() >= MAX_PLAYLISTS) {
            return "there is room for " + MAX_PLAYLISTS + " albums";
        }
        String problem = nameProblem(name, null);
        if (problem != null) {
            return problem;
        }
        playlists.add(new Playlist(id, name.trim(), now));
        normalise();
        return null;
    }

    String rename(String id, String name, long now) {
        Playlist playlist = byId(id);
        if (playlist == null) {
            return GONE;
        }
        String problem = nameProblem(name, id);
        if (problem != null) {
            return problem;
        }
        playlist.name = name.trim();
        playlist.updatedAt = now;
        normalise();
        return null;
    }

    String delete(String id) {
        Playlist playlist = byId(id);
        if (playlist == null) {
            return GONE;
        }
        playlists.remove(playlist);
        return null;
    }

    String activate(String id) {
        if (id != null && byId(id) == null) {
            return GONE;
        }
        for (Playlist playlist : playlists) {
            playlist.active = id != null && playlist.id.equals(id);
        }
        return null;
    }

    String add(String id, List<String> uris, long now) {
        Playlist playlist = byId(id);
        if (playlist == null) {
            return GONE;
        }
        Set<String> present = new LinkedHashSet<>(playlist.items);
        int added = 0;
        for (String uri : uris) {
            if (uri == null || uri.isEmpty() || present.contains(uri)) {
                continue;
            }
            if (playlist.items.size() >= MAX_PICTURES) {
                return "an album holds at most " + MAX_PICTURES + " pictures"
                        + (added > 0 ? "; " + added + " were added" : "");
            }
            playlist.items.add(uri);
            present.add(uri);
            added++;
        }
        if (added > 0) {
            playlist.updatedAt = now;
        }
        return null;
    }

    String remove(String id, List<String> uris, long now) {
        Playlist playlist = byId(id);
        if (playlist == null) {
            return GONE;
        }
        if (playlist.items.removeAll(uris)) {
            playlist.updatedAt = now;
        }
        return null;
    }

    /** The whole order, not a move, so two screens cannot half-apply one between them. */
    String reorder(String id, List<String> uris, long now) {
        Playlist playlist = byId(id);
        if (playlist == null) {
            return GONE;
        }
        Set<String> arrived = new LinkedHashSet<>(uris);
        if (arrived.size() != uris.size()) {
            return "the same picture appears twice in that order";
        }
        if (!arrived.equals(new LinkedHashSet<>(playlist.items))) {
            return "the album changed while being reordered";
        }
        playlist.items.clear();
        playlist.items.addAll(uris);
        playlist.updatedAt = now;
        return null;
    }

    /**
     * One field, because the form reader keeps one value per name and an address holds no line
     * break.
     */
    static List<String> parseOrder(String text) {
        List<String> uris = new ArrayList<>();
        if (text == null) {
            return uris;
        }
        for (String line : text.split("\\r?\\n")) {
            String uri = line.trim();
            if (!uri.isEmpty()) {
                uris.add(uri);
            }
        }
        return uris;
    }

    String repoint(String id, String from, String to, long now) {
        Playlist playlist = byId(id);
        if (playlist == null) {
            return GONE;
        }
        int at = playlist.items.indexOf(from);
        if (at < 0) {
            return null;
        }
        if (playlist.items.contains(to)) {
            playlist.items.remove(at);
            playlist.updatedAt = now;
            return null;
        }
        playlist.items.set(at, to);
        playlist.updatedAt = now;
        return null;
    }

    static PlaylistDocument migrate(String id, String name, List<String> selection, long now) {
        PlaylistDocument document = new PlaylistDocument();
        if (selection == null || selection.isEmpty()) {
            return document;
        }
        document.create(id, name, now);
        document.add(id, selection, now);
        document.activate(id);
        return document;
    }
}
