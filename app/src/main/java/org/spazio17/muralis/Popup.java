/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import java.util.Map;

final class Popup {
    static final int MAX_MESSAGE = 500;
    static final int MAX_TITLE = 80;
    static final int DEFAULT_SECONDS = 30;
    static final int MAX_SECONDS = 300;

    static final class Request {
        final String title;
        final String message;
        final String url;
        final int seconds;
        final boolean wake;
        final boolean chime;
        final java.util.List<Cameras.Tile> tiles;
        final boolean fullscreen;
        final long madeAtMs = clock.getAsLong();

        Request(String title, String message, String url, int seconds, boolean wake,
                boolean chime) {
            this(title, message, url, url == null || url.isEmpty()
                    ? java.util.Collections.<Cameras.Tile>emptyList()
                    : java.util.Collections.singletonList(new Cameras.Tile(title, url, null)),
                    seconds, wake, chime);
        }

        Request(String title, java.util.List<Cameras.Tile> tiles, int seconds, boolean wake,
                boolean chime, boolean fullscreen) {
            this(title, "", tiles.isEmpty() ? "" : tiles.get(0).url, tiles, seconds, wake, chime,
                    fullscreen);
        }

        private Request(String title, String message, String url,
                java.util.List<Cameras.Tile> tiles, int seconds, boolean wake, boolean chime) {
            this(title, message, url, tiles, seconds, wake, chime, false);
        }

        private Request(String title, String message, String url,
                java.util.List<Cameras.Tile> tiles, int seconds, boolean wake, boolean chime,
                boolean fullscreen) {
            this.fullscreen = fullscreen;
            this.tiles = java.util.Collections.unmodifiableList(new java.util.ArrayList<>(tiles));
            this.title = title;
            this.message = message;
            this.url = url;
            this.seconds = seconds;
            this.wake = wake;
            this.chime = chime;
        }
    }

    static volatile Request pending;

    static final long WAIT_MS = 60_000L;

    static boolean stale(Request request) {
        return clock.getAsLong() - request.madeAtMs > WAIT_MS;
    }

    /**
     * System.nanoTime stops while the device sleeps, and an old pop-up would still look fresh in
     * the morning, so the app installs SystemClock.elapsedRealtime.
     */
    private static volatile java.util.function.LongSupplier clock =
            () -> System.nanoTime() / 1_000_000L;

    static void useClock(java.util.function.LongSupplier realClock) {
        clock = realClock;
    }

    private Popup() {
    }

    static Request parse(String value, Map<String, String> extra, String[] problem) {
        String message = value == null ? "" : value.replace("\r", "")
                .replaceAll("[\\p{Cntrl}&&[^\n]]", " ").trim();
        String title = text(extra.get("title"));
        String url = extra.containsKey("url") ? extra.get("url").trim() : "";
        if (message.isEmpty() && url.isEmpty()) {
            problem[0] = "value must hold the message, or url an address to show";
            return null;
        }
        if (message.codePointCount(0, message.length()) > MAX_MESSAGE) {
            problem[0] = "the message is longer than " + MAX_MESSAGE + " characters";
            return null;
        }
        if (title.codePointCount(0, title.length()) > MAX_TITLE) {
            problem[0] = "the title is longer than " + MAX_TITLE + " characters";
            return null;
        }
        if (!url.isEmpty() && !url.startsWith("http://") && !url.startsWith("https://")) {
            problem[0] = "url must start with http:// or https://";
            return null;
        }
        int seconds = DEFAULT_SECONDS;
        String typed = extra.get("seconds");
        if (typed != null && !typed.trim().isEmpty()) {
            if (!typed.trim().matches("\\d{1,3}") || Integer.parseInt(typed.trim()) > MAX_SECONDS) {
                problem[0] = "seconds must be a whole number from 0 to " + MAX_SECONDS
                        + ", 0 for until touched";
                return null;
            }
            seconds = Integer.parseInt(typed.trim());
        }
        Boolean wake = flag(extra.get("wake"), true);
        Boolean chime = flag(extra.get("chime"), false);
        if (wake == null || chime == null) {
            problem[0] = "wake and chime must be true or false";
            return null;
        }
        return new Request(title, message, url, seconds, wake, chime);
    }

    private static String text(String value) {
        return value == null ? "" : value.replaceAll("\\p{Cntrl}", " ").trim();
    }

    private static Boolean flag(String value, boolean fallback) {
        if (value == null || value.isEmpty()) {
            return fallback;
        }
        return KioskCommandDispatcher.parseEnabledFlag(value);
    }
}
