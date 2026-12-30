/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

final class PictureSources {
    static final class Picture {
        final String url;
        final String title;
        final String credit;
        final boolean creditHidden;

        Picture(String url, String title, String credit) {
            this(url, title, credit, false);
        }

        Picture(String url, String title, String credit, boolean creditHidden) {
            this.url = url == null ? "" : url;
            this.title = title == null ? "" : title;
            this.credit = credit == null ? "" : credit;
            this.creditHidden = creditHidden;
        }

        String creditLine() {
            return creditHidden ? null : title.isEmpty() ? credit : title;
        }
    }

    static final String NOT_FOUND = " (not found)";

    static String creditFromLabel(String label) {
        if (label == null || label.isEmpty() || label.endsWith(NOT_FOUND)) {
            return "";
        }
        String name = label.substring(label.lastIndexOf('/') + 1);
        if (!label.contains("/") && name.indexOf('.') < 0) {
            return "";
        }
        return fileTitleToWords(name);
    }

    private PictureSources() {
    }

    static int decodeSample(int width, int height, int screenWidth, int screenHeight) {
        int sample = 1;
        int targetWidth = Math.max(1, Math.min(1920, screenWidth));
        int targetHeight = Math.max(1, Math.min(1920, screenHeight));
        while (sample < (1 << 30)) {
            long pixels = ((width + (long) sample - 1) / sample)
                    * ((height + (long) sample - 1) / sample);
            if (pixels <= 2_097_152L && width / (sample * 2L) < targetWidth
                    && height / (sample * 2L) < targetHeight) break;
            sample *= 2;
        }
        return sample;
    }

    static String fileTitleToWords(String fileTitle) {
        String name = fileTitle;
        int dot = name.lastIndexOf('.');
        if (dot > 0) {
            name = name.substring(0, dot);
        }
        return name.replace('_', ' ').trim();
    }

    /** By its bytes: a browser's declared type is whatever the file was called. */
    static String imageMime(byte[] data) {
        if (data == null || data.length < 12) {
            return null;
        }
        if ((data[0] & 0xff) == 0xff && (data[1] & 0xff) == 0xd8 && (data[2] & 0xff) == 0xff) {
            return "image/jpeg";
        }
        if ((data[0] & 0xff) == 0x89 && data[1] == 'P' && data[2] == 'N' && data[3] == 'G') {
            return "image/png";
        }
        if (data[0] == 'R' && data[1] == 'I' && data[2] == 'F' && data[3] == 'F'
                && data[8] == 'W' && data[9] == 'E' && data[10] == 'B' && data[11] == 'P') {
            return "image/webp";
        }
        return null;
    }

    /**
     * With MultipartForm.baseName the defence of the path: no name can point to a directory, walk
     * up one or hide as a dotfile.
     */
    static String safeName(String filename, String mime, long nowMs) {
        String extension = "image/png".equals(mime) ? ".png"
                : "image/webp".equals(mime) ? ".webp" : ".jpg";
        String base = filename == null ? "" : filename;
        // The path goes first: in "../../etc/passwd" the last dot belongs to the path.
        int slash = Math.max(base.lastIndexOf('/'), base.lastIndexOf('\\'));
        if (slash >= 0) {
            base = base.substring(slash + 1);
        }
        int dot = base.lastIndexOf('.');
        if (dot > 0) {
            base = base.substring(0, dot);
        }
        StringBuilder clean = new StringBuilder();
        for (char c : base.toCharArray()) {
            if (Character.isLetterOrDigit(c) || c == '-' || c == '_' || c == ' ' || c == '.') {
                clean.append(c);
            }
        }
        String name = clean.toString().trim();
        while (name.startsWith(".")) {
            name = name.substring(1).trim();
        }
        if (name.length() > 80) {
            name = name.substring(0, 80).trim();
        }
        if (name.isEmpty()) {
            name = "picture-" + nowMs;
        }
        return name + extension;
    }
}
