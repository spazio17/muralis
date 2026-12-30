/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;

final class AppLog {
    static final int LINES = 200;

    /** Some vendors' frameworks write a line a second under this pid. */
    private static final int RAW_LINES = 2000;

    private static final int MAX_BYTES = 512 * 1024;

    static final class Entry {
        final String time;
        final char level;
        final String tag;
        final String message;

        Entry(String time, char level, String tag, String message) {
            this.time = time;
            this.level = level;
            this.tag = tag;
            this.message = message;
        }

        String line() {
            return time.length() >= 14 ? time.substring(6, 14) + " " + level + "/" + tag + ": "
                    + message : level + "/" + tag + ": " + message;
        }
    }

    private AppLog() {
    }

    static int rank(char level) {
        switch (level) {
            case 'V': return 0;
            case 'D': return 1;
            case 'I': return 2;
            case 'W': return 3;
            case 'E': return 4;
            case 'F': return 5;
            default: return 2;
        }
    }

    static char levelOf(String asked) {
        if (asked == null || asked.isEmpty()) {
            return 'V';
        }
        char first = Character.toUpperCase(asked.charAt(0));
        return "VDIWEF".indexOf(first) < 0 ? 'V' : first;
    }

    /**
     * The two Pro tags in full, since a "Pro" prefix would let ProfileInstaller and ProcessState
     * through.
     */
    static boolean own(Entry entry) {
        return entry.tag.startsWith("Muralis") || entry.tag.equals("ProBilling")
                || entry.tag.equals("ProEntitlement");
    }

    static String secretsCut(String text) {
        if (text == null) {
            return "";
        }
        java.util.regex.Matcher url = java.util.regex.Pattern
                .compile("[A-Za-z][A-Za-z0-9+.-]*://[^\\s\"]+").matcher(text);
        StringBuffer out = new StringBuffer();
        while (url.find()) {
            url.appendReplacement(out,
                    java.util.regex.Matcher.quoteReplacement(withoutSecrets(url.group())));
        }
        url.appendTail(out);
        return out.toString();
    }

    /**
     * The log leaves the panel (Copy, Download, /api/log), and an address often carries a token.
     */
    static String withoutSecrets(String url) {
        if (url == null) {
            return "";
        }
        try {
            java.net.URI uri = new java.net.URI(url.trim());
            if (uri.getScheme() != null && uri.getHost() != null) {
                return new java.net.URI(uri.getScheme(), null, uri.getHost(), uri.getPort(),
                        uri.getPath(), null, null).toString();
            }
        } catch (java.net.URISyntaxException notAUrl) {
        }
        String text = url.trim();
        int cut = text.length();
        for (char end : new char[] {'?', '#'}) {
            int at = text.indexOf(end);
            if (at >= 0 && at < cut) {
                cut = at;
            }
        }
        text = text.substring(0, cut);
        int scheme = text.indexOf("://");
        int start = scheme < 0 ? 0 : scheme + 3;
        int slash = text.indexOf('/', start);
        int at = text.lastIndexOf('@', slash < 0 ? text.length() : slash);
        return at >= start ? text.substring(0, start) + text.substring(at + 1) : text;
    }

    static List<Entry> tail(int lines, char minLevel, boolean ownOnly) {
        Process logcat;
        try {
            logcat = new ProcessBuilder("logcat", "-d", "-v", "time",
                    "--pid=" + android.os.Process.myPid(), "-t", String.valueOf(RAW_LINES))
                    .redirectErrorStream(true)
                    .start();
        } catch (IOException | RuntimeException unavailable) {
            return new ArrayList<>();
        }
        int floor = rank(minLevel);
        Deque<Entry> kept = new ArrayDeque<>(lines);
        int read = 0;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                logcat.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null && read < MAX_BYTES) {
                read += line.length() + 1;
                Entry entry = parse(line);
                if (entry == null || rank(entry.level) < floor || (ownOnly && !own(entry))) {
                    continue;
                }
                if (kept.size() == lines) {
                    kept.removeFirst();
                }
                kept.addLast(entry);
            }
        } catch (IOException interrupted) {
        } finally {
            logcat.destroy();
        }
        return new ArrayList<>(kept);
    }

    static List<Entry> matching(List<Entry> entries, String query) {
        if (query == null || query.trim().isEmpty()) {
            return entries;
        }
        String needle = query.trim().toLowerCase(Locale.ROOT);
        List<Entry> found = new ArrayList<>();
        for (Entry entry : entries) {
            if (entry.line().toLowerCase(Locale.ROOT).contains(needle)) {
                found.add(entry);
            }
        }
        return found;
    }

    static String text(List<Entry> entries) {
        StringBuilder text = new StringBuilder();
        for (Entry entry : entries) {
            text.append(entry.line()).append('\n');
        }
        return text.toString();
    }

    static Entry parse(String line) {
        // logcat -v time: "MM-DD HH:MM:SS.mmm I/Tag( 1234): message".
        if (line.length() < 22 || line.charAt(2) != '-' || line.charAt(5) != ' '
                || line.charAt(18) != ' ' || line.charAt(20) != '/') {
            return null;
        }
        int paren = line.indexOf("): ", 21);
        if (paren < 0) {
            return null;
        }
        String tag = line.substring(21, line.lastIndexOf('(', paren)).trim();
        return new Entry(line.substring(0, 18), line.charAt(19),
                tag.isEmpty() ? "-" : tag, line.substring(paren + 3));
    }
}
