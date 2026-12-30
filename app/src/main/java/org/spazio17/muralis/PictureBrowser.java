/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Through MediaStore and not File.listFiles(), which returns null under scoped storage; real paths
 * would need MANAGE_EXTERNAL_STORAGE, which Play restricts.
 */
final class PictureBrowser {
    static final int[] PAGE_SIZES = {10, 25, 50, 100};
    static final int DEFAULT_PAGE_SIZE = PAGE_SIZES[0];

    static int pageSize(String value) {
        try {
            return pageSize(Integer.parseInt(value == null ? "" : value.trim()));
        } catch (NumberFormatException notANumber) {
            return DEFAULT_PAGE_SIZE;
        }
    }

    static int pageSize(int value) {
        for (int size : PAGE_SIZES) {
            if (size == value) {
                return size;
            }
        }
        return DEFAULT_PAGE_SIZE;
    }
    static final String MEDIA = "media:";
    static final String UPLOADS = "uploads";
    private static final long INDEX_FRESH_MS = 30_000L;
    private static final Set<String> IMAGE_MIMES = new HashSet<>(
            java.util.Arrays.asList("image/jpeg", "image/png", "image/webp"));

    private static final String[] COLUMNS_MODERN = {
            android.provider.MediaStore.Images.Media._ID,
            android.provider.MediaStore.Images.Media.DISPLAY_NAME,
            android.provider.MediaStore.Images.Media.MIME_TYPE,
            android.provider.MediaStore.Images.Media.RELATIVE_PATH,
            android.provider.MediaStore.Images.Media.SIZE,
            android.provider.MediaStore.Images.Media.DATE_MODIFIED,
            android.provider.MediaStore.Images.Media.WIDTH,
            android.provider.MediaStore.Images.Media.HEIGHT};
    private static final String[] COLUMNS_LEGACY = {
            android.provider.MediaStore.Images.Media._ID,
            android.provider.MediaStore.Images.Media.DISPLAY_NAME,
            android.provider.MediaStore.Images.Media.MIME_TYPE,
            android.provider.MediaStore.Images.Media.DATA,
            android.provider.MediaStore.Images.Media.SIZE,
            android.provider.MediaStore.Images.Media.DATE_MODIFIED,
            android.provider.MediaStore.Images.Media.WIDTH,
            android.provider.MediaStore.Images.Media.HEIGHT};

    static final String VIEW_LIST = "list";
    static final String VIEW_DETAILS = "details";
    static final String VIEW_SMALL = "small";
    static final String VIEW_BIG = "big";
    static final String[] VIEWS = {VIEW_LIST, VIEW_DETAILS, VIEW_SMALL, VIEW_BIG};
    static final String DEFAULT_VIEW = VIEW_LIST;

    static String view(String value) {
        for (String view : VIEWS) {
            if (view.equals(value)) {
                return view;
            }
        }
        return DEFAULT_VIEW;
    }

    static String nextView(String current) {
        for (int i = 0; i < VIEWS.length; i++) {
            if (VIEWS[i].equals(current)) {
                return VIEWS[(i + 1) % VIEWS.length];
            }
        }
        return DEFAULT_VIEW;
    }

    static String viewLabel(String view) {
        switch (view(view)) {
            case VIEW_DETAILS:
                return "Details";
            case VIEW_SMALL:
                return "Small thumbnails";
            case VIEW_BIG:
                return "Big thumbnails";
            default:
                return "List";
        }
    }

    private final Context app;
    private volatile String browseProblem;
    private volatile List<Folder> index;
    private volatile long indexedAt;

    static final class Folder {
        final String path;
        final String name;
        final int depth;
        final int pictures;
        final int total;

        Folder(String path, int pictures, int total) {
            this.path = path;
            String trimmed = path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
            int slash = trimmed.lastIndexOf('/');
            this.name = trimmed.isEmpty() ? "Internal storage"
                    : slash < 0 ? trimmed : trimmed.substring(slash + 1);
            int segments = 0;
            for (int i = 0; i < path.length(); i++) {
                if (path.charAt(i) == '/') {
                    segments++;
                }
            }
            this.depth = segments;
            this.pictures = pictures;
            this.total = total;
        }
    }

    static final class Entry {
        final String uri;
        final String name;
        final long size;
        final long modifiedMs;
        final int width;
        final int height;

        Entry(String uri, String name) {
            this(uri, name, 0L, 0L, 0, 0);
        }

        Entry(String uri, String name, long size, long modifiedMs, int width, int height) {
            this.uri = uri;
            this.name = name;
            this.size = size;
            this.modifiedMs = modifiedMs;
            this.width = width;
            this.height = height;
        }

        String details() {
            StringBuilder text = new StringBuilder();
            if (width > 0 && height > 0) {
                text.append(width).append(" \u00d7 ").append(height);
            }
            if (size > 0) {
                text.append(text.length() > 0 ? " \u00b7 " : "").append(sizeLabel(size));
            }
            if (modifiedMs > 0) {
                text.append(text.length() > 0 ? " \u00b7 " : "").append(
                        new java.text.SimpleDateFormat("d MMM yyyy", Locale.getDefault())
                                .format(new java.util.Date(modifiedMs)));
            }
            return text.toString();
        }

        static String sizeLabel(long bytes) {
            if (bytes >= 1024L * 1024L) {
                return String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0));
            }
            return Math.max(1, Math.round(bytes / 1024.0)) + " kB";
        }
    }

    static final class Page {
        final List<Entry> entries = new ArrayList<>();
        String problem;
        boolean more;
        int available;
    }

    PictureBrowser(Context context) {
        app = context.getApplicationContext();
    }

    static String permission() {
        return android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU
                ? android.Manifest.permission.READ_MEDIA_IMAGES
                : android.Manifest.permission.READ_EXTERNAL_STORAGE;
    }

    boolean canReadStorage() {
        if (app.checkSelfPermission(permission())
                == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            return true;
        }
        // Android 14's "Select photos and videos": a partial grant, enough to browse what the
        // person chose.
        return android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE
                && app.checkSelfPermission(
                        android.Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
                == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    /**
     * Under Android 14's partial grant a picture without a row is one nobody picked, not a deleted
     * file.
     */
    boolean readsEveryPicture() {
        return app.checkSelfPermission(permission())
                == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    /**
     * From Android 14 the partial permission beside it: undeclared, the partial answer would last
     * only the session.
     */
    static String[] permissionsToRequest() {
        return android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE
                ? new String[] {permission(),
                        android.Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED}
                : new String[] {permission()};
    }

    static final class Unavailable extends RuntimeException {
        Unavailable(Throwable cause) {
            super("MediaStore did not answer", cause);
        }
    }

    private static boolean hasRelativePath() {
        return android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q;
    }

    private static String relativePathOf(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        if (hasRelativePath()) {
            return value.endsWith("/") ? value : value + "/";
        }
        // DATA is an absolute path; everything after the volume root is the relative one.
        int slash = value.lastIndexOf('/');
        if (slash < 0) {
            return "";
        }
        String parent = value.substring(0, slash + 1);
        int marker = parent.indexOf("/0/");
        if (marker >= 0) {
            return parent.substring(marker + 3);
        }
        int storage = parent.indexOf("/storage/");
        if (storage < 0) {
            return parent.startsWith("/") ? parent.substring(1) : parent;
        }
        int after = parent.indexOf('/', storage + 9);
        return after < 0 ? "" : parent.substring(after + 1);
    }

    void refresh() {
        index = null;
        indexedAt = 0L;
    }

    List<Folder> folders() {
        List<Folder> known = index;
        if (known != null && android.os.SystemClock.elapsedRealtime() - indexedAt < INDEX_FRESH_MS) {
            return known;
        }
        if (!canReadStorage()) {
            browseProblem = "This panel may not read the device's pictures yet.";
            return new ArrayList<>();
        }
        Map<String, int[]> direct = new TreeMap<>();
        try (Cursor cursor = app.getContentResolver().query(
                android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                hasRelativePath() ? COLUMNS_MODERN : COLUMNS_LEGACY, null, null, null)) {
            if (cursor == null) {
                browseProblem = "This panel's pictures could not be read.";
                return new ArrayList<>();
            }
            while (cursor.moveToNext()) {
                String mime = cursor.getString(2);
                if (mime == null || !IMAGE_MIMES.contains(mime.toLowerCase(Locale.ROOT))) {
                    continue;
                }
                String path = relativePathOf(cursor.getString(3));
                int[] counts = direct.get(path);
                if (counts == null) {
                    direct.put(path, new int[] {1});
                } else {
                    counts[0]++;
                }
            }
        } catch (RuntimeException unreadable) {
            browseProblem = "This panel's pictures could not be read.";
            return new ArrayList<>();
        }
        Map<String, int[]> totals = new TreeMap<>();
        for (Map.Entry<String, int[]> entry : direct.entrySet()) {
            String path = entry.getKey();
            int count = entry.getValue()[0];
            String walk = path;
            while (true) {
                int[] carried = totals.get(walk);
                if (carried == null) {
                    totals.put(walk, new int[] {count});
                } else {
                    carried[0] += count;
                }
                if (walk.isEmpty()) {
                    break;
                }
                walk = parentOf(walk);
            }
        }
        List<Folder> built = new ArrayList<>();
        for (Map.Entry<String, int[]> entry : totals.entrySet()) {
            int[] own = direct.get(entry.getKey());
            built.add(new Folder(entry.getKey(), own == null ? 0 : own[0], entry.getValue()[0]));
        }
        browseProblem = null;
        index = built;
        indexedAt = android.os.SystemClock.elapsedRealtime();
        return built;
    }

    static String parentOf(String path) {
        String trimmed = path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
        int slash = trimmed.lastIndexOf('/');
        return slash < 0 ? "" : trimmed.substring(0, slash + 1);
    }

    /**
     * Below API 29 RELATIVE_PATH does not exist, so the rows are filtered here by DATA's parent.
     */
    Page pictures(String relativePath, int offset, int size) {
        Page page = new Page();
        if (!canReadStorage()) {
            page.problem = "This panel may not read the device's pictures yet.";
            return page;
        }
        String folder = relativePath == null ? "" : relativePath;
        List<Entry> found = new ArrayList<>();
        String selection = hasRelativePath()
                ? android.provider.MediaStore.Images.Media.RELATIVE_PATH + " = ?" : null;
        String[] arguments = hasRelativePath() ? new String[] {folder} : null;
        try (Cursor cursor = app.getContentResolver().query(
                android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                hasRelativePath() ? COLUMNS_MODERN : COLUMNS_LEGACY,
                selection, arguments,
                android.provider.MediaStore.Images.Media.DISPLAY_NAME + " ASC")) {
            if (cursor == null) {
                page.problem = "This panel's pictures could not be read.";
                browseProblem = page.problem;
                return page;
            }
            while (cursor.moveToNext()) {
                String mime = cursor.getString(2);
                if (mime == null || !IMAGE_MIMES.contains(mime.toLowerCase(Locale.ROOT))) {
                    continue;
                }
                if (!hasRelativePath() && !relativePathOf(cursor.getString(3)).equals(folder)) {
                    continue;
                }
                String name = cursor.getString(1);
                // DATE_MODIFIED is in seconds.
                found.add(new Entry(android.content.ContentUris.withAppendedId(
                        android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                        cursor.getLong(0)).toString(),
                        name == null || name.isEmpty() ? "Unnamed picture" : name,
                        cursor.getLong(4), cursor.getLong(5) * 1000L,
                        cursor.getInt(6), cursor.getInt(7)));
            }
        } catch (RuntimeException unreadable) {
            page.problem = "This panel's pictures could not be read.";
            browseProblem = page.problem;
            return page;
        }
        // Settled once for both paths, the provider's own sort and the filtering below API 29.
        Collections.sort(found, (a, b) -> a.name.compareToIgnoreCase(b.name));
        page.available = found.size();
        int start = Math.max(0, Math.min(offset, found.size()));
        int end = Math.min(found.size(), start + size);
        page.entries.addAll(found.subList(start, end));
        page.more = end < found.size();
        browseProblem = null;
        return page;
    }

    static boolean isMedia(String uri) {
        return uri != null && uri.startsWith("content://media/");
    }

    /**
     * Asked of MediaStore, not taken from the caller: a web request only proves somebody typed an
     * address.
     */
    String mediaName(String uri) {
        try (Cursor cursor = app.getContentResolver().query(Uri.parse(uri), new String[] {
                android.provider.MediaStore.Images.Media.DISPLAY_NAME,
                android.provider.MediaStore.Images.Media.MIME_TYPE}, null, null, null)) {
            if (cursor == null || !cursor.moveToFirst()) {
                return null;
            }
            String mime = cursor.getString(1);
            if (mime == null || !IMAGE_MIMES.contains(mime.toLowerCase(Locale.ROOT))) {
                return null;
            }
            String name = cursor.getString(0);
            return name == null || name.isEmpty() ? "picture" : name;
        } catch (RuntimeException unreadable) {
            // Not null, which means "no such picture": the caller would drop the picture from its
            // playlist.
            throw new Unavailable(unreadable);
        }
    }

    String mediaLabel(String uri) {
        try (Cursor cursor = app.getContentResolver().query(Uri.parse(uri), new String[] {
                android.provider.MediaStore.Images.Media.DISPLAY_NAME,
                android.provider.MediaStore.Images.Media.MIME_TYPE,
                hasRelativePath() ? android.provider.MediaStore.Images.Media.RELATIVE_PATH
                        : android.provider.MediaStore.Images.Media.DATA}, null, null, null)) {
            if (cursor == null || !cursor.moveToFirst()) {
                return null;
            }
            String mime = cursor.getString(1);
            if (mime == null || !IMAGE_MIMES.contains(mime.toLowerCase(Locale.ROOT))) {
                return null;
            }
            String name = cursor.getString(0);
            if (name == null || name.isEmpty()) {
                name = "picture";
            }
            String folder = relativePathOf(cursor.getString(2));
            return folder.isEmpty() ? name : "./" + folder + name;
        } catch (RuntimeException unreadable) {
            throw new Unavailable(unreadable);
        }
    }

    /** A document URI's id (primary:Pictures/Holidays/one.jpg) holds the same path. */
    Map<String, String> idsByPath() {
        Map<String, String> byPath = new LinkedHashMap<>();
        if (!canReadStorage()) {
            return byPath;
        }
        try (Cursor cursor = app.getContentResolver().query(
                android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                hasRelativePath() ? COLUMNS_MODERN : COLUMNS_LEGACY, null, null, null)) {
            if (cursor == null) {
                return byPath;
            }
            while (cursor.moveToNext()) {
                String name = cursor.getString(1);
                if (name == null || name.isEmpty()) {
                    continue;
                }
                String key = (relativePathOf(cursor.getString(3)) + name).toLowerCase(Locale.ROOT);
                byPath.put(key, android.content.ContentUris.withAppendedId(
                        android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                        cursor.getLong(0)).toString());
            }
        } catch (RuntimeException unreadable) {
            return byPath;
        }
        return byPath;
    }

    /**
     * A name that matches several pictures maps to none: guessing is worse than asking the person
     * to tick the picture again.
     */
    Map<String, String> idsByName() {
        Map<String, String> unique = new LinkedHashMap<>();
        Set<String> ambiguous = new HashSet<>();
        if (!canReadStorage()) {
            return unique;
        }
        try (Cursor cursor = app.getContentResolver().query(
                android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                hasRelativePath() ? COLUMNS_MODERN : COLUMNS_LEGACY, null, null, null)) {
            if (cursor == null) {
                return unique;
            }
            while (cursor.moveToNext()) {
                String name = cursor.getString(1);
                if (name == null || name.isEmpty()) {
                    continue;
                }
                String key = name.toLowerCase(Locale.ROOT);
                if (ambiguous.contains(key)) {
                    continue;
                }
                if (unique.containsKey(key)) {
                    unique.remove(key);
                    ambiguous.add(key);
                    continue;
                }
                unique.put(key, android.content.ContentUris.withAppendedId(
                        android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                        cursor.getLong(0)).toString());
            }
        } catch (RuntimeException unreadable) {
            return unique;
        }
        return unique;
    }

    String problem() {
        return browseProblem;
    }
}
