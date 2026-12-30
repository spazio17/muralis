/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.spazio17.muralis.PictureSources.Picture;

final class PictureLibrary {
    private static final String TAG = "MuralisPictures";
    private static final String CREDITS_HIDDEN_FILE = "credits_hidden.json";
    private static final String LAST_NAMES_FILE = "last_names.json";
    private static final long LAST_NAMES_WRITE_DELAY_MS = 2_000;
    private static final String CAPTIONS_KEY_VERSION = "captions_key_version";
    private static final int CAPTIONS_KEY_TARGET = 2;

    private static volatile PictureLibrary instance;

    private final Context app;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final java.util.concurrent.ScheduledExecutorService deadlines =
            Executors.newSingleThreadScheduledExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile String unreadable;
    private volatile int localCount = -1;
    private volatile long localCountAtMs;
    private final PictureBrowser browser;
    private final PicturePlaylists playlists;
    private final java.util.concurrent.atomic.AtomicLong revision = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicBoolean counting = new java.util.concurrent.atomic.AtomicBoolean();

    private PictureLibrary(Context context) {
        app = context.getApplicationContext();
        browser = new PictureBrowser(app);
        playlists = new PicturePlaylists(app);
        run(this::ensurePlaylist);
    }

    static PictureLibrary get(Context context) {
        PictureLibrary library = instance;
        if (library == null) {
            synchronized (PictureLibrary.class) {
                library = instance;
                if (library == null) {
                    library = new PictureLibrary(context);
                    instance = library;
                }
            }
        }
        return library;
    }

    void run(Runnable work) {
        worker.execute(() -> {
            try { work.run(); }
            catch (RuntimeException | OutOfMemoryError failed) {
                Log.w(TAG, "Picture work failed; the panel remains available", failed);
            }
        });
    }

    void onMain(Runnable work) {
        main.post(work);
    }

    List<Picture> catalog() {
        return listLocal();
    }

    String state() {
        int count = localCount();
        String issue = problem();
        PlaylistDocument.Playlist active = playlists.load().active();
        if (active == null) {
            return "No album is in use." + (issue == null ? "" : " " + issue);
        }
        return (count < 0 ? "Reading the album"
                : count + (count == 1 ? " picture" : " pictures"))
                + " from " + active.name + "."
                + (issue == null ? "" : " " + issue);
    }

    private int localCount() {
        long now = android.os.SystemClock.elapsedRealtime();
        int cached = localCount;
        if (cached >= 0 && now - localCountAtMs < 5_000L) {
            return cached;
        }
        if (counting.compareAndSet(false, true)) run(() -> {
            try {
                localCount = listLocal().size();
                localCountAtMs = android.os.SystemClock.elapsedRealtime();
            } finally { counting.set(false); }
        });
        return cached;
    }

    void forgetLocalCount() {
        synchronized (knownNames) {
            knownNames.clear();
        }
        localCount = -1;
        revision.incrementAndGet();
    }

    long revision() { return revision.get(); }

    String problem() {
        String stored = playlists.problem();
        if (stored != null) {
            return stored;
        }
        String migration = playlists.migrationNote();
        if (migration != null) {
            return migration;
        }
        String dropped = deletedNote();
        if (dropped != null) {
            return dropped;
        }
        String browsing = browser.problem();
        if (browsing != null) {
            return browsing;
        }
        return unreadable;
    }

    private static byte[] readAll(InputStream in, int max) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[16 * 1024];
        int read;
        while ((read = in.read(buffer)) != -1) {
            if (out.size() + read > max) {
                throw new IOException("answer larger than " + max + " bytes");
            }
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private static String readText(File file) throws IOException {
        try (InputStream in = new FileInputStream(file)) {
            return new String(readAll(in, 1024 * 1024), StandardCharsets.UTF_8);
        }
    }

    private static String sha1(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-1")
                    .digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : digest) {
                hex.append(String.format(Locale.ROOT, "%02x", b));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /** Worker thread only. Bounds first, so a 4000 px photo costs only the screen's memory. */
    Bitmap decode(Picture picture, int maxWidth, int maxHeight) {
        return decode(picture, maxWidth, maxHeight, true);
    }

    private Bitmap decode(Picture picture, int maxWidth, int maxHeight, boolean forSlideshow) {
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            try (InputStream in = openPicture(picture)) {
                BitmapFactory.decodeStream(in, null, bounds);
            }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                return null;
            }
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = PictureSources.decodeSample(bounds.outWidth, bounds.outHeight,
                    maxWidth, maxHeight);
            try (InputStream in = openPicture(picture)) {
                android.graphics.Bitmap bitmap = BitmapFactory.decodeStream(in, null, options);
                if (bitmap != null && forSlideshow) {
                    unreadable = null;
                }
                return bitmap;
            }
        } catch (IOException | OutOfMemoryError | RuntimeException failed) {
            if (forSlideshow) {
                unreadable = "A selected picture cannot be read. Check the storage or remove the picture from the album.";
            }
            Log.w(TAG, "Cannot decode " + picture.url + ": " + failed.getMessage());
            return null;
        }
    }

    private InputStream openPicture(Picture picture) throws IOException {
        if (isUpload(picture.url)) {
            return new FileInputStream(Uri.parse(picture.url).getPath());
        }
        // Checked again here: a stored selection outlives the grant that made it. Only for the
        // panel's own pictures, since an older document URI opens on its own persisted grant.
        if (PictureBrowser.isMedia(picture.url) && !browser.canReadStorage()) {
            throw new IOException("this panel may not read the device's pictures");
        }
        InputStream own = app.getContentResolver().openInputStream(Uri.parse(picture.url));
        if (own == null) {
            throw new IOException("no stream for " + picture.url);
        }
        return own;
    }

    static final int THUMBNAIL_PX = 256;

    /** Worker thread only. Keyed by the address alone: a stale thumbnail is the smaller fault. */
    File thumbnail(String uri) {
        if (!servable(uri)) {
            return null;
        }
        File dir = new File(app.getCacheDir(), "thumbs");
        File target = new File(dir, sha1(uri) + ".jpg");
        if (target.isFile() && target.length() > 0) {
            return target;
        }
        if (!dir.isDirectory() && !dir.mkdirs()) {
            return null;
        }
        Picture picture = new Picture(uri, "", "");
        Bitmap full = decode(picture, THUMBNAIL_PX, THUMBNAIL_PX, false);
        if (full == null) {
            return null;
        }
        try {
            float scale = Math.min(1f, THUMBNAIL_PX / (float) Math.max(full.getWidth(),
                    full.getHeight()));
            Bitmap small = scale < 1f ? Bitmap.createScaledBitmap(full,
                    Math.max(1, Math.round(full.getWidth() * scale)),
                    Math.max(1, Math.round(full.getHeight() * scale)), true) : full;
            File partial = new File(target.getPath() + ".part");
            try (OutputStream out = new FileOutputStream(partial)) {
                if (!small.compress(Bitmap.CompressFormat.JPEG, 82, out)) {
                    throw new IOException("cannot encode the thumbnail");
                }
            }
            if (small != full) {
                small.recycle();
            }
            if (!partial.renameTo(target)) {
                throw new IOException("cannot store the thumbnail");
            }
            return target;
        } catch (IOException | RuntimeException failed) {
            Log.w(TAG, "Cannot make a thumbnail for " + uri + ": " + failed.getMessage());
            return null;
        } finally {
            full.recycle();
        }
    }

    /** A thumbnail made while the permission was there is not served once it is gone. */
    boolean servable(String uri) {
        if (uri == null || !(isUpload(uri) || PictureBrowser.isMedia(uri))) {
            return false;
        }
        if (isUpload(uri)) {
            String path = Uri.parse(uri).getPath();
            return path != null && new File(path).isFile();
        }
        if (PictureBrowser.isMedia(uri) && !browser.readsEveryPicture()) {
            if (!browser.canReadStorage()) {
                return false;
            }
            try {
                return browser.mediaLabel(uri) != null;
            } catch (PictureBrowser.Unavailable notNow) {
                return false;
            }
        }
        return true;
    }

    java.util.List<String> usersOf(String uri, PlaylistDocument document) {
        java.util.List<String> users = new java.util.ArrayList<>();
        PlaylistDocument.Playlist active = document.active();
        if (active != null && active.items.contains(uri)) {
            users.add("Ambient, through " + active.name);
        }
        return users;
    }

    static final String STORED_NOT_ADDED = "stored in the Gallery, but not added to the album: ";

    Bitmap preview(String uri, int maxPx) {
        return servable(uri) ? decode(new Picture(uri, "", ""), maxPx, maxPx, false) : null;
    }

    /** So a deleted upload's name cannot bring its thumbnail back. */
    private void forgetThumbnail(String uri) {
        File thumb = new File(new File(app.getCacheDir(), "thumbs"), sha1(uri) + ".jpg");
        if (thumb.isFile() && !thumb.delete()) {
            Log.w(TAG, "Could not remove a thumbnail: " + thumb.getName());
        }
    }

    private File storeDir() {
        return new File(app.getFilesDir(), "pictures");
    }

    static final String OWN_PICTURES_NEED_PERMISSION = "This panel may not read the device's pictures "
            + "yet, so only uploaded pictures can go in an album.";

    boolean browsesOwnStorage() {
        return browser.canReadStorage();
    }

    PictureBrowser browser() {
        return browser;
    }

    PicturePlaylists playlists() {
        return playlists;
    }

    /**
     * The web admin, the smart home and the panel run on different threads, and two
     * load-modify-store passes at once would lose one of the changes.
     */
    synchronized String editPlaylists(
            java.util.function.Function<PlaylistDocument, String> change) {
        PlaylistDocument document = playlists.load();
        String refusal = change.apply(document);
        if (refusal == null) {
            refusal = playlists.store(document);
        }
        forgetLocalCount();
        return refusal;
    }

    List<Picture> listLocal() {
        ensurePlaylist();
        return listOf(playlists.load().active());
    }

    private List<Picture> listOf(PlaylistDocument.Playlist active) {
        List<Picture> pictures = new ArrayList<>();
        if (active == null) {
            return pictures;
        }
        Map<String, String> captions = captions();
        Set<String> hidden = hiddenCredits();
        List<String> gone = new ArrayList<>();
        boolean unsure = false;
        for (String uri : active.items) {
            String name;
            try {
                name = cachedLocalName(uri);
            } catch (PictureBrowser.Unavailable notNow) {
                // The store did not answer, which is not a missing file.
                unsure = true;
                name = lastSegmentOf(uri);
            }
            if (name == null) {
                gone.add(uri);
                continue;
            }
            pictures.add(localPicture(uri, name, captions, hidden));
        }
        // All of them vanishing at once is what an ejected card looks like, and under Android 14's
        // partial grant a picture nobody picked has no row either.
        if (!gone.isEmpty() && !unsure && browser.readsEveryPicture()
                && (gone.size() < active.items.size() || active.items.size() == 1)) {
            dropDeleted(active.id, gone);
        } else if (!gone.isEmpty() && browser.readsEveryPicture()) {
            Log.i(TAG, gone.size() + " picture(s) not found and nothing removed: the store may "
                    + "not be answering for them");
        }
        return pictures;
    }

    private void dropDeleted(String playlistId, List<String> gone) {
        String refusal = editPlaylists(document -> {
            if (document.byId(playlistId) == null) {
                return PlaylistDocument.GONE;
            }
            document.remove(playlistId, gone, System.currentTimeMillis());
            return null;
        });
        if (refusal == null) {
            deleted = gone.size();
            deletedAt = android.os.SystemClock.elapsedRealtime();
            Log.i(TAG, "Removed " + gone.size() + " deleted picture(s) from the playlist");
        }
    }

    private volatile int deleted;
    private volatile long deletedAt;
    private static final long DELETED_NOTE_MS = 10 * 60 * 1000L;

    /** Clearing it on the first read would lose it to the telemetry publish. */
    String deletedNote() {
        int count = deleted;
        if (count == 0 || android.os.SystemClock.elapsedRealtime() - deletedAt > DELETED_NOTE_MS) {
            return null;
        }
        return count == 1
                ? "One picture was removed from the album because the file is gone."
                : count + " pictures were removed from the album because the files are gone.";
    }

    String localName(String uri) {
        if (isUpload(uri)) {
            String path = Uri.parse(uri).getPath();
            int slash = path == null ? -1 : path.lastIndexOf('/');
            if (path == null) {
                return "picture";
            }
            String name = slash < 0 ? path : path.substring(slash + 1);
            return new File(path).isFile() ? name : null;
        }
        if (!PictureBrowser.isMedia(uri)) {
            // An older document URI, still opening on its own grant. Nothing here can tell whether
            // it is gone, so it is never called gone.
            String stored = prefs().getString("name:" + uri, "");
            return stored.isEmpty() ? "picture" : stored;
        }
        // Without the permission every answer is null (on API 26 and 28 the store throws), which
        // would read as "every picture was deleted".
        String name;
        try {
            name = browser.mediaName(uri);
        } catch (PictureBrowser.Unavailable notNow) {
            if (!browser.canReadStorage()) {
                return "picture";
            }
            throw notNow;
        }
        return name == null && !browser.canReadStorage() ? "picture" : name;
    }

    private final java.util.Map<String, String> knownNames = new java.util.HashMap<>();
    private long knownNamesAt;
    private static final long KNOWN_NAMES_MS = 30_000L;

    private String cachedLocalName(String uri) {
        long now = android.os.SystemClock.elapsedRealtime();
        synchronized (knownNames) {
            if (now - knownNamesAt > KNOWN_NAMES_MS) {
                knownNames.clear();
                knownNamesAt = now;
            }
            if (knownNames.containsKey(uri)) {
                return knownNames.get(uri);
            }
        }
        String name = localName(uri);
        synchronized (knownNames) {
            knownNames.put(uri, name);
        }
        return name;
    }

    private synchronized void ensurePlaylist() {
        android.os.UserManager user = app.getSystemService(android.os.UserManager.class);
        if (user != null && !user.isUserUnlocked()) return;
        try {
            playlists.migrate(browser, storedUploads());
        } catch (RuntimeException unavailable) {
            Log.w(TAG, "Playlists not migrated yet", unavailable);
            return;
        }
        migrateCaptionKeys();
    }

    private void migrateCaptionKeys() {
        // A version, so the second sweep also reaches panels that had the first.
        if (prefs().getInt(CAPTIONS_KEY_VERSION,
                prefs().getBoolean("captions_migrated", false) ? 1 : 0) >= CAPTIONS_KEY_TARGET) {
            return;
        }
        try {
            Map<String, String> captions = captions();
            if (captions.isEmpty()) {
                prefs().edit().putInt(CAPTIONS_KEY_VERSION, CAPTIONS_KEY_TARGET).commit();
                return;
            }
            Map<String, String> moved = new java.util.LinkedHashMap<>(captions);
            java.util.Set<String> consumed = new java.util.HashSet<>();
            for (PlaylistDocument.Playlist list : playlists.load().all()) {
                for (String uri : list.items) {
                    String name = localName(uri);
                    String caption = captions.get(name);
                    if (caption == null || caption.isEmpty() || moved.containsKey(uri)) {
                        continue;
                    }
                    moved.put(uri, caption);
                    consumed.add(name);
                }
            }
            consumed.addAll(captions.keySet());
            for (String name : consumed) {
                if (!name.startsWith("content:") && !name.startsWith("file:")) {
                    moved.remove(name);
                }
            }
            if (moved.equals(captions) || writeCaptions(moved) == null) {
                prefs().edit().putInt(CAPTIONS_KEY_VERSION, CAPTIONS_KEY_TARGET).commit();
                forgetLocalCount();
            }
        } catch (RuntimeException unavailable) {
            Log.w(TAG, "Caption keys not migrated yet", unavailable);
        }
    }

    private SharedPreferences prefs() {
        return KioskConfig.storageContext(app).getSharedPreferences("picture_playlist", 0);
    }

    private List<Picture> storedUploads() {
        List<Picture> pictures = new ArrayList<>();
        Map<String, String> captions = captions();
        Set<String> hidden = hiddenCredits();
        File[] stored = storeDir().listFiles();
        if (stored != null) {
            for (File file : stored) {
                if (file.isFile() && !file.getName().endsWith(".part")
                        && PictureSources.imageMime(header(file)) != null) {
                    pictures.add(localPicture(Uri.fromFile(file).toString(), file.getName(),
                            captions, hidden));
                }
            }
        }
        java.util.Collections.sort(pictures, (left, right) -> left.credit.compareToIgnoreCase(
                right.credit));
        return pictures;
    }

    /** The credit field carries the file name here: it is what both surfaces list a picture by. */
    private Picture localPicture(String url, String name, Map<String, String> captions,
            Set<String> hidden) {
        // By URI alone: a file name would cross captions between same-named pictures in different
        // folders.
        String caption = captions.get(url);
        String title = caption != null && !caption.isEmpty()
                ? caption : PictureSources.fileTitleToWords(name);
        return new Picture(url, title, name, hidden.contains(url));
    }

    private static byte[] header(File file) {
        byte[] head = new byte[16];
        try (InputStream in = new FileInputStream(file)) {
            int read = in.read(head);
            return read <= 0 ? new byte[0] : head;
        } catch (IOException unreadable) {
            return new byte[0];
        }
    }

    static boolean isStored(String url) {
        return url != null && url.startsWith("file:");
    }

    /**
     * An older playlist may hold one of the person's own files by path: that can leave a playlist
     * and is never deleted from here.
     */
    boolean isUpload(String url) {
        if (!isStored(url)) {
            return false;
        }
        String path = Uri.parse(url).getPath();
        if (path == null) {
            return false;
        }
        return storeDir().equals(new File(path).getParentFile());
    }

    synchronized String saveLocal(String playlistId, String filename, byte[] data) {
        String mime = PictureSources.imageMime(data);
        if (mime == null) {
            return "not a JPEG, PNG or WebP picture";
        }
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(data, 0, data.length, bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            return "the picture cannot be decoded";
        }
        File dir = storeDir();
        if (!dir.isDirectory() && !dir.mkdirs()) {
            return "cannot create the picture store";
        }
        String name = PictureSources.safeName(filename, mime, System.currentTimeMillis());
        File target = new File(dir, name);
        int copy = 1;
        while (target.exists()) {
            int dot = name.lastIndexOf('.');
            target = new File(dir, name.substring(0, dot) + " (" + copy++ + ")"
                    + name.substring(dot));
        }
        File partial = new File(target.getPath() + ".part");
        try {
            try (OutputStream out = new FileOutputStream(partial)) {
                out.write(data);
            }
            if (!partial.renameTo(target)) {
                throw new IOException("cannot store the picture");
            }
            forgetLocalCount();
            if (playlistId == null || playlistId.isEmpty()) {
                return null;
            }
            String selection = selectPicture(playlistId, Uri.fromFile(target).toString(), true);
            return selection == null ? null : STORED_NOT_ADDED
                    + selection.replaceAll("\\.$", "").toLowerCase(java.util.Locale.ROOT);
        } catch (IOException | RuntimeException failed) {
            if (partial.exists() && !partial.delete()) {
                Log.w(TAG, "Could not remove a partial upload: " + partial.getName());
            }
            Log.w(TAG, "Cannot store " + name, failed);
            return "cannot store the picture: " + failed.getMessage();
        }
    }

    /** A picture from the panel's own storage is the person's file and is never deleted here. */
    synchronized String deleteLocal(String url) {
        if (!isUpload(url)) {
            return "this picture is in your own folder; remove the picture there";
        }
        String path = Uri.parse(url).getPath();
        if (path == null) return "not a picture of the store";
        File file = new File(path);
        if (!file.getParentFile().equals(storeDir())) {
            return "not a picture of the store";
        }
        if (!file.isFile()) {
            return "the picture was not found";
        }
        if (file.getName().endsWith(".part") || PictureSources.imageMime(header(file)) == null) {
            return "not a stored picture";
        }
        if (!file.delete()) {
            return "the picture could not be removed";
        }
        removeEverywhere(url);
        forgetThumbnail(url);
        forgetLocalCount();
        return null;
    }

    Map<String, String> captions() {
        Map<String, String> captions = new java.util.LinkedHashMap<>();
        File file = new File(storeDir(), "captions.json");
        if (!file.isFile()) {
            return captions;
        }
        try {
            JSONObject stored = new JSONObject(readText(file));
            for (java.util.Iterator<String> keys = stored.keys(); keys.hasNext();) {
                String key = keys.next();
                captions.put(key, stored.optString(key, ""));
            }
        } catch (IOException | JSONException unreadable) {
            Log.w(TAG, "Unreadable captions, treated as none", unreadable);
        }
        return captions;
    }

    String caption(String name) {
        String caption = captions().get(name);
        return caption == null ? "" : caption;
    }

    synchronized String setCaption(String name, String caption) {
        if (name == null || name.trim().isEmpty()) {
            return "no picture was named";
        }
        if (caption != null && caption.length() > 200) {
            return "a caption is at most 200 characters";
        }
        Map<String, String> captions = captions();
        if (name.length() > 4096 || (!captions.containsKey(name) && captions.size() >= 1000)) {
            return "the caption store is full or the picture identifier is too long";
        }
        if (caption == null || caption.trim().isEmpty()) {
            captions.remove(name);
        } else {
            captions.put(name, caption.trim());
        }
        String refusal = writeCaptions(captions);
        if (refusal != null) {
            return refusal;
        }
        KioskService.publishTelemetrySoon(app);
        forgetLocalCount();
        return null;
    }

    private String writeCaptions(Map<String, String> captions) {
        File dir = storeDir();
        if (!dir.isDirectory() && !dir.mkdirs()) {
            return "cannot create the picture store";
        }
        JSONObject document = new JSONObject();
        try {
            for (Map.Entry<String, String> entry : captions.entrySet()) {
                document.put(entry.getKey(), entry.getValue());
            }
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
        File target = new File(dir, "captions.json");
        File partial = new File(target.getPath() + ".part");
        try (OutputStream out = new FileOutputStream(partial)) {
            out.write(document.toString().getBytes(StandardCharsets.UTF_8));
        } catch (IOException failed) {
            return "cannot store the caption: " + failed.getMessage();
        }
        if (!partial.renameTo(target)) {
            return "cannot store the caption";
        }
        return null;
    }

    Set<String> hiddenCredits() {
        Set<String> hidden = new java.util.LinkedHashSet<>();
        File file = new File(storeDir(), CREDITS_HIDDEN_FILE);
        if (!file.isFile()) {
            return hidden;
        }
        try {
            JSONArray stored = new JSONArray(readText(file));
            for (int i = 0; i < stored.length(); i++) {
                String uri = stored.optString(i, "");
                if (!uri.isEmpty()) {
                    hidden.add(uri);
                }
            }
        } catch (IOException | JSONException unreadable) {
            Log.w(TAG, "Unreadable hidden credits, treated as none", unreadable);
        }
        return hidden;
    }

    synchronized String setCreditHidden(String uri, boolean hide) {
        if (uri == null || uri.trim().isEmpty()) {
            return "no picture was named";
        }
        Set<String> hidden = hiddenCredits();
        if (uri.length() > 4096 || (hide && !hidden.contains(uri) && hidden.size() >= 1000)) {
            return "the credit store is full or the picture identifier is too long";
        }
        boolean changed = hide ? hidden.add(uri) : hidden.remove(uri);
        if (!changed) {
            return null;
        }
        File dir = storeDir();
        if (!dir.isDirectory() && !dir.mkdirs()) {
            return "cannot create the picture store";
        }
        File target = new File(dir, CREDITS_HIDDEN_FILE);
        File partial = new File(target.getPath() + ".part");
        try (OutputStream out = new FileOutputStream(partial)) {
            out.write(new JSONArray(hidden).toString().getBytes(StandardCharsets.UTF_8));
        } catch (IOException failed) {
            return "cannot store the choice: " + failed.getMessage();
        }
        if (!partial.renameTo(target)) {
            return "cannot store the choice";
        }
        KioskService.publishTelemetrySoon(app);
        forgetLocalCount();
        return null;
    }

    /** Uploads are in the app's private files and so not in MediaStore. */
    PictureBrowser.Page uploads(int offset, int size) {
        PictureBrowser.Page page = new PictureBrowser.Page();
        List<PictureBrowser.Entry> found = uploadEntries();
        page.available = found.size();
        int start = Math.max(0, Math.min(offset, found.size()));
        int end = Math.min(found.size(), start + size);
        page.entries.addAll(found.subList(start, end));
        page.more = end < found.size();
        return page;
    }

    int uploadCount() {
        File[] files = storeDir().listFiles();
        int count = 0;
        for (File file : files == null ? new File[0] : files) {
            // The store also keeps its own small JSON files (captions, credits, names).
            if (file.isFile() && !file.getName().endsWith(".part")
                    && !file.getName().endsWith(".json")) {
                count++;
            }
        }
        return count;
    }

    private List<PictureBrowser.Entry> uploadEntries() {
        List<PictureBrowser.Entry> found = new ArrayList<>();
        File[] files = storeDir().listFiles();
        if (files == null) {
            return found;
        }
        java.util.Arrays.sort(files);
        for (File file : files) {
            if (!file.isFile() || file.getName().endsWith(".part")
                    || PictureSources.imageMime(header(file)) == null) {
                continue;
            }
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(file.getPath(), bounds);
            found.add(new PictureBrowser.Entry(Uri.fromFile(file).toString(), file.getName(),
                    file.length(), file.lastModified(),
                    Math.max(0, bounds.outWidth), Math.max(0, bounds.outHeight)));
        }
        return found;
    }

    synchronized String removeEverywhere(String url) {
        PlaylistDocument document = playlists.load();
        for (PlaylistDocument.Playlist list : document.all()) {
            document.remove(list.id, java.util.Collections.singletonList(url),
                    System.currentTimeMillis());
        }
        String refusal = playlists.store(document);
        forgetLocalCount();
        return refusal;
    }

    String displayPath(String url) {
        if (PictureBrowser.isMedia(url)) {
            String label;
            try {
                label = browser.mediaLabel(url);
            } catch (PictureBrowser.Unavailable notNow) {
                return browser.canReadStorage() ? lastSegmentOf(url) : remembered(url);
            }
            if (label == null) {
                if (!browser.readsEveryPicture()) {
                    return remembered(url);
                }
                String known = lastName(url);
                return (known != null ? known : lastSegmentOf(url)) + PictureSources.NOT_FOUND;
            }
            rememberName(url, label);
            return label;
        }
        String name;
        try {
            name = localName(url);
        } catch (PictureBrowser.Unavailable notNow) {
            return lastSegmentOf(url);
        }
        if (name == null) {
            return lastSegmentOf(url) + PictureSources.NOT_FOUND;
        }
        return isUpload(url) ? "./uploads/" + name : name;
    }

    private Map<String, String> lastNames;
    private boolean lastNamesWriteQueued;

    private synchronized String lastName(String url) {
        return lastNames().get(url);
    }

    private synchronized void rememberName(String url, String label) {
        if (lastNames == null && !userUnlocked()) {
            return;
        }
        Map<String, String> names = lastNames();
        if (label.equals(names.get(url))) {
            return;
        }
        names.put(url, label);
        if (!lastNamesWriteQueued) {
            lastNamesWriteQueued = true;
            deadlines.schedule(this::writeLastNames, LAST_NAMES_WRITE_DELAY_MS,
                    java.util.concurrent.TimeUnit.MILLISECONDS);
        }
    }

    private Map<String, String> lastNames() {
        if (lastNames == null && !userUnlocked()) {
            // This storage opens at the first unlock: read before, it would look empty, and the
            // empty map would be written over the names.
            return new java.util.LinkedHashMap<>();
        }
        if (lastNames == null) {
            lastNames = new java.util.LinkedHashMap<>();
            File file = new File(storeDir(), LAST_NAMES_FILE);
            if (file.isFile()) {
                try {
                    JSONObject stored = new JSONObject(readText(file));
                    for (java.util.Iterator<String> keys = stored.keys(); keys.hasNext();) {
                        String key = keys.next();
                        lastNames.put(key, stored.optString(key, ""));
                    }
                } catch (IOException | JSONException unreadable) {
                    Log.w(TAG, "Unreadable picture names, treated as none", unreadable);
                }
            }
        }
        return lastNames;
    }

    private boolean userUnlocked() {
        android.os.UserManager users = app.getSystemService(android.os.UserManager.class);
        return users == null || users.isUserUnlocked();
    }

    private void writeLastNames() {
        Set<String> held = new java.util.HashSet<>();
        for (PlaylistDocument.Playlist playlist : playlists.load().all()) {
            held.addAll(playlist.items);
        }
        // An empty document prunes nothing: a damaged playlists file reads as none, and pruning
        // against that would forget every name.
        boolean pruned = !held.isEmpty();
        JSONObject document = new JSONObject();
        synchronized (this) {
            lastNamesWriteQueued = false;
            Map<String, String> names = lastNames();
            if (pruned) {
                names.keySet().retainAll(held);
            }
            try {
                for (Map.Entry<String, String> entry : names.entrySet()) {
                    document.put(entry.getKey(), entry.getValue());
                }
            } catch (JSONException impossible) {
                throw new IllegalStateException(impossible);
            }
        }
        File dir = storeDir();
        if (!dir.isDirectory() && !dir.mkdirs()) {
            return;
        }
        File target = new File(dir, LAST_NAMES_FILE);
        File partial = new File(target.getPath() + ".part");
        try (OutputStream out = new FileOutputStream(partial)) {
            out.write(document.toString().getBytes(StandardCharsets.UTF_8));
        } catch (IOException failed) {
            Log.w(TAG, "Picture names not kept: " + failed.getMessage());
            return;
        }
        if (!partial.renameTo(target)) {
            Log.w(TAG, "Picture names not kept");
        }
    }

    private String remembered(String url) {
        String known = lastName(url);
        return known != null ? known : "picture";
    }

    private static String lastSegmentOf(String url) {
        String text = url == null ? "" : url;
        int slash = text.lastIndexOf('/');
        return slash < 0 || slash == text.length() - 1 ? text : text.substring(slash + 1);
    }

    synchronized String selectPicture(String url, boolean selected) {
        return selectPicture(null, url, selected);
    }

    synchronized String selectPicture(String playlistId, String url, boolean selected) {
        ensurePlaylist();
        if (url == null || url.isEmpty()) {
            return "No picture selected.";
        }
        if (selected) {
            if (isUpload(url)) {
                File file = new File(Uri.parse(url).getPath() == null
                        ? "" : Uri.parse(url).getPath());
                if (!file.isFile() || file.getName().endsWith(".part")
                        || PictureSources.imageMime(header(file)) == null) {
                    return "Not a stored picture.";
                }
            } else if (PictureBrowser.isMedia(url)) {
                if (!browser.canReadStorage()) {
                    return "This panel may not read the device's pictures.";
                }
                try {
                    if (browser.mediaName(url) == null) {
                        return "Not a supported picture.";
                    }
                } catch (PictureBrowser.Unavailable notNow) {
                    return "This panel's pictures could not be read just now.";
                }
            } else {
                return "That is not a picture this panel can read.";
            }
        }
        PlaylistDocument document = playlists.load();
        PlaylistDocument.Playlist active = playlistId == null
                ? document.active() : document.byId(playlistId);
        if (active == null && playlistId != null) {
            return "That album is gone.";
        }
        if (active == null) {
            if (!selected) {
                return null;
            }
            String id = playlists.newId();
            String refusal = document.create(id, uniqueName(document, "Pictures"),
                    System.currentTimeMillis());
            if (refusal != null) {
                return capitalise(refusal);
            }
            document.activate(id);
            active = document.byId(id);
        }
        String refusal = selected
                ? document.add(active.id, java.util.Collections.singletonList(url),
                        System.currentTimeMillis())
                : document.remove(active.id, java.util.Collections.singletonList(url),
                        System.currentTimeMillis());
        if (refusal != null) {
            return capitalise(refusal);
        }
        String stored = playlists.store(document);
        forgetLocalCount();
        KioskService.publishTelemetrySoon(app);
        return stored;
    }

    static String uniqueName(PlaylistDocument document, String wanted) {
        if (document.byName(wanted) == null) {
            return wanted;
        }
        for (int suffix = 2; suffix < 1000; suffix++) {
            String candidate = wanted + " " + suffix;
            if (document.byName(candidate) == null) {
                return candidate;
            }
        }
        return wanted + " " + System.currentTimeMillis();
    }

    static String capitalise(String reason) {
        return reason == null || reason.isEmpty() ? reason
                : Character.toUpperCase(reason.charAt(0)) + reason.substring(1) + ".";
    }
}
