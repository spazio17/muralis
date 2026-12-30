/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

final class PicturePlaylists {
    private static final String TAG = "MuralisPlaylists";
    private static final String FILE = "playlists.json";
    private static final int MIGRATION_TARGET = 2;
    private static final String MIGRATION_KEY = "playlists_migration";

    private final Context app;
    private final SharedPreferences prefs;
    private volatile String persistenceProblem;
    private volatile String damagedNote;
    private volatile long damagedAt;
    private static final long DAMAGED_NOTE_MS = 24 * 60 * 60 * 1000L;
    private volatile List<String> unmatched = new ArrayList<>();
    private long repointedAt;
    private static final long REPOINT_RETRY_MS = 60_000L;
    private volatile String namesKey;

    PicturePlaylists(Context context) {
        app = context.getApplicationContext();
        prefs = KioskConfig.storageContext(app).getSharedPreferences("picture_playlist", 0);
    }

    private File file() {
        return new File(app.getFilesDir(), "pictures/" + FILE);
    }

    /**
     * An unreadable file is moved aside: left in place, the next save would overwrite it with an
     * empty document.
     */
    synchronized PlaylistDocument load() {
        File file = file();
        if (!file.isFile()) {
            namesKey = namesOf(PlaylistDocument.empty());
            return PlaylistDocument.empty();
        }
        try {
            PlaylistDocument document = PlaylistDocument.parse(readText(file));
            namesKey = namesOf(document);
            return document;
        } catch (IOException | IllegalArgumentException unreadable) {
            File kept = new File(file.getPath() + ".damaged-" + System.currentTimeMillis());
            boolean moved = file.renameTo(kept);
            Log.w(TAG, "Unreadable playlists, " + (moved ? "kept as " + kept.getName()
                    : "could not be moved aside"), unreadable);
            damagedNote = moved
                    ? "The albums could not be read; the file was kept as " + kept.getName()
                            + " and a fresh start was made."
                    : "The albums could not be read.";
            damagedAt = android.os.SystemClock.elapsedRealtime();
            // The names of what was returned: the old key would differ from the empty document's
            // forever, and every MQTT state publish would announce again.
            namesKey = namesOf(PlaylistDocument.empty());
            return PlaylistDocument.empty();
        }
    }

    synchronized String store(PlaylistDocument document) {
        File file = file();
        File dir = file.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs()) {
            persistenceProblem = "The albums could not be saved; check the panel's storage.";
            return persistenceProblem;
        }
        File partial = new File(file.getPath() + ".part");
        try (OutputStream out = new FileOutputStream(partial)) {
            out.write(document.toJson().getBytes(StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException failed) {
            persistenceProblem = "The albums could not be saved: " + failed.getMessage();
            return persistenceProblem;
        }
        if (!partial.renameTo(file)) {
            persistenceProblem = "The albums could not be saved; check the panel's storage.";
            return persistenceProblem;
        }
        persistenceProblem = null;
        namesKey = namesOf(document);
        KioskService.publishTelemetrySoon(app);
        return null;
    }

    String namesKey() {
        return namesKey;
    }

    static String namesOf(PlaylistDocument document) {
        StringBuilder names = new StringBuilder();
        for (PlaylistDocument.Playlist playlist : document.all()) {
            names.append(playlist.name).append('\u0000');
        }
        return names.toString();
    }

    synchronized void migrate(PictureBrowser browser, List<PictureSources.Picture> uploads) {
        int done = prefs.getInt(MIGRATION_KEY, 0);
        if (done >= MIGRATION_TARGET) {
            return;
        }
        PlaylistDocument document = load();
        boolean changed = false;
        int reached = done;
        if (reached < 1) {
            PlaylistDocument carried = carryTheOldSelection(document, uploads);
            changed |= carried != document;
            document = carried;
            reached = 1;
        }
        long now = android.os.SystemClock.elapsedRealtime();
        if (reached < 2 && browser.canReadStorage()
                && (repointedAt == 0 || now - repointedAt > REPOINT_RETRY_MS)) {
            // Done only once everything matched, since MediaStore may not have indexed a picture
            // yet.
            repointedAt = now;
            changed |= repointDocumentUris(document, browser) > 0;
            if (unmatched.isEmpty()) {
                reached = 2;
            }
        }
        // Only when something changed: storing publishes telemetry, telemetry lists the pictures,
        // and that runs this again.
        if (changed && store(document) != null) {
            return;
        }
        prefs.edit().putInt(MIGRATION_KEY, reached).commit();
    }

    private PlaylistDocument carryTheOldSelection(PlaylistDocument document,
            List<PictureSources.Picture> uploads) {
        if (document.size() > 0) {
            return document;
        }
        List<String> selection = new ArrayList<>(
                prefs.getStringSet("selected", Collections.<String>emptySet()));
        // The old store was a Set without an order.
        final SharedPreferences names = prefs;
        Collections.sort(selection, (a, b) -> {
            String left = names.getString("name:" + a, a);
            String right = names.getString("name:" + b, b);
            int byName = left.compareToIgnoreCase(right);
            return byName == 0 ? a.compareTo(b) : byName;
        });
        for (PictureSources.Picture upload : uploads) {
            if (!selection.contains(upload.url)) {
                selection.add(upload.url);
            }
        }
        if (selection.isEmpty()) {
            return document;
        }
        return PlaylistDocument.migrate(newId(), "Pictures", selection, System.currentTimeMillis());
    }

    /**
     * What cannot be matched is kept: MediaStore may not have indexed the file yet, and a document
     * URI still opens on its own grant.
     */
    private int repointDocumentUris(PlaylistDocument document, PictureBrowser browser) {
        List<String> lost = new ArrayList<>();
        int repointed = 0;
        Map<String, String> byPath = null;
        Map<String, String> byName = null;
        long now = System.currentTimeMillis();
        for (PlaylistDocument.Playlist playlist : document.all()) {
            for (String uri : new ArrayList<>(playlist.items)) {
                if (PictureBrowser.isMedia(uri) || uri.startsWith("file:")
                        || !uri.startsWith("content://")) {
                    continue;
                }
                if (byPath == null) {
                    byPath = browser.idsByPath();
                    byName = browser.idsByName();
                }
                String name = prefs.getString("name:" + uri, "");
                String path = pathOfDocument(uri);
                String match = path == null ? null
                        : byPath.get(path.toLowerCase(java.util.Locale.ROOT));
                if (match == null && !name.isEmpty()) {
                    match = byName.get(name.toLowerCase(java.util.Locale.ROOT));
                }
                if (match == null) {
                    lost.add(name.isEmpty() ? uri : name);
                } else {
                    document.repoint(playlist.id, uri, match, now);
                    repointed++;
                }
            }
        }
        unmatched = lost;
        if (!lost.isEmpty()) {
            Log.i(TAG, "Migration could not match " + lost.size()
                    + " picture(s) to this panel yet; they are kept and will be retried");
        }
        return repointed;
    }

    /** Null when the id is opaque, as a cloud provider's is. */
    private static String pathOfDocument(String uri) {
        try {
            String id = android.provider.DocumentsContract.getDocumentId(
                    android.net.Uri.parse(uri));
            int colon = id.indexOf(':');
            String path = colon < 0 ? id : id.substring(colon + 1);
            return path.isEmpty() || path.startsWith("/") || !path.contains("/") ? null : path;
        } catch (RuntimeException opaque) {
            return null;
        }
    }

    String migrationNote() {
        List<String> lost = unmatched;
        if (lost.isEmpty()) {
            return null;
        }
        StringBuilder note = new StringBuilder(lost.size() == 1
                ? "One picture in an album" : lost.size() + " pictures in the albums");
        note.append(" could not be matched to this panel's own pictures (");
        note.append(lost.get(0));
        if (lost.size() > 1) {
            note.append(lost.size() == 2 ? " and " + lost.get(1)
                    : ", " + lost.get(1) + " and " + (lost.size() - 2) + " more");
        }
        note.append("). The album keeps and still shows the pictures; tick the pictures again if still unmatched.");
        return note.toString();
    }

    String newId() {
        long now = System.currentTimeMillis();
        int sequence = prefs.getInt("playlist_sequence", 0) + 1;
        prefs.edit().putInt("playlist_sequence", sequence).commit();
        return Long.toString(now, 36) + "-" + Integer.toString(sequence, 36);
    }

    String problem() {
        if (persistenceProblem != null) {
            return persistenceProblem;
        }
        String damaged = damagedNote;
        return damaged != null
                && android.os.SystemClock.elapsedRealtime() - damagedAt <= DAMAGED_NOTE_MS
                ? damaged : null;
    }

    private static String readText(File file) throws IOException {
        try (InputStream in = new FileInputStream(file)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
                if (out.size() > 4 * 1024 * 1024) {
                    throw new IOException("the album file is implausibly large");
                }
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }
}
