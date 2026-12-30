/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

final class ScreensaverPolicy {
    static final String OFF = "off";
    static final String DIM = "dim";
    static final String FILM = "film";
    static final String URL = "url";
    static final String PICTURES = "pictures";

    static final String TRANSITION_CUT = "cut";
    static final String TRANSITION_FADE = "fade";
    static final String TRANSITION_SLIDE = "slide";

    static final String FIT_WHOLE = "fit";
    static final String FIT_FILL = "fill";
    static final String FIT_STRETCH = "stretch";
    static final String FIT_ACTUAL = "actual";

    static final String CORNER_BOTTOM_LEFT = "bottom_left";
    static final String CORNER_BOTTOM_RIGHT = "bottom_right";
    static final String CORNER_TOP_LEFT = "top_left";
    static final String CORNER_TOP_RIGHT = "top_right";

    static final String WAKE_SCREENSAVER = "ambient";
    static final String WAKE_DASHBOARD = "dashboard";

    static final int DEFAULT_IDLE_SECONDS = 120;
    static final int DEFAULT_OFF_SECONDS = 900;
    static final int DEFAULT_DIM_PERCENT = 20;
    static final int DEFAULT_PICTURE_SECONDS = 20;
    static final int MAX_SECONDS = 86_400;
    static final String SECONDS_RULE = "must be a whole number of seconds, 0 to " + MAX_SECONDS;
    static final String DIM_RULE = "must be a whole number from 1 to 100";
    static final String PICTURE_SECONDS_RULE = "must be a whole number of seconds, 1 to " + MAX_SECONDS;

    enum Stage { DASHBOARD, SCREENSAVER, DARK }

    enum Step { NONE, START, DISPLAY_OFF }

    static final class Settings {
        final String mode;
        final int idleSeconds;
        final int offSeconds;
        final String url;
        final int dimPercent;
        final String onWake;
        final int pictureSeconds;
        final String transition;
        final boolean shuffle;
        final boolean onePerCycle;
        final boolean credit;
        final String creditCorner;
        final String pictureFit;

        Settings(String mode, int idleSeconds, int offSeconds, String url, int dimPercent,
                String onWake) {
            this(mode, idleSeconds, offSeconds, url, dimPercent, onWake,
                    DEFAULT_PICTURE_SECONDS, TRANSITION_FADE, false, false, true,
                    CORNER_BOTTOM_LEFT, FIT_WHOLE);
        }

        Settings(String mode, int idleSeconds, int offSeconds, String url, int dimPercent,
                String onWake, int pictureSeconds, String transition,
                boolean shuffle, boolean onePerCycle, boolean credit, String creditCorner,
                String pictureFit) {
            this.mode = mode;
            this.idleSeconds = idleSeconds;
            this.offSeconds = offSeconds;
            this.url = url == null ? "" : url;
            this.dimPercent = dimPercent;
            this.onWake = onWake;
            this.pictureSeconds = pictureSeconds;
            this.transition = transition;
            this.shuffle = shuffle;
            this.onePerCycle = onePerCycle;
            this.credit = credit;
            this.creditCorner = creditCorner;
            this.pictureFit = pictureFit;
        }

        boolean enabled() {
            return !OFF.equals(mode);
        }
    }

    private ScreensaverPolicy() {
    }

    static boolean isMode(String value) {
        return OFF.equals(value) || DIM.equals(value) || FILM.equals(value) || URL.equals(value)
                || PICTURES.equals(value);
    }

    static boolean isTransition(String value) {
        return TRANSITION_CUT.equals(value) || TRANSITION_FADE.equals(value)
                || TRANSITION_SLIDE.equals(value);
    }

    static boolean isFit(String value) {
        return FIT_WHOLE.equals(value) || FIT_FILL.equals(value) || FIT_STRETCH.equals(value)
                || FIT_ACTUAL.equals(value);
    }

    static boolean isCorner(String value) {
        return CORNER_BOTTOM_LEFT.equals(value) || CORNER_BOTTOM_RIGHT.equals(value)
                || CORNER_TOP_LEFT.equals(value) || CORNER_TOP_RIGHT.equals(value);
    }

    static Integer parsePictureSeconds(String text) {
        return parseWhole(text, 1, MAX_SECONDS);
    }

    static boolean isOnWake(String value) {
        return WAKE_SCREENSAVER.equals(value) || WAKE_DASHBOARD.equals(value);
    }

    static Integer parseSeconds(String text) {
        return parseWhole(text, 0, MAX_SECONDS);
    }

    static Integer parseDimPercent(String text) {
        return parseWhole(text, 1, 100);
    }

    private static Integer parseWhole(String text, int min, int max) {
        if (text == null) {
            return null;
        }
        String trimmed = text.trim();
        if (trimmed.isEmpty() || trimmed.length() > 6) {
            return null;
        }
        for (int i = 0; i < trimmed.length(); i++) {
            if (trimmed.charAt(i) < '0' || trimmed.charAt(i) > '9') {
                return null;
            }
        }
        int value = Integer.parseInt(trimmed);
        return value < min || value > max ? null : value;
    }

    static String modeProblem(String mode, String url) {
        if (URL.equals(mode) && (url == null || url.trim().isEmpty())) {
            return "the web page mode needs a page address";
        }
        return null;
    }

    static boolean runnable(Settings settings) {
        return settings.enabled() && modeProblem(settings.mode, settings.url) == null;
    }

    static Step next(Settings settings, Stage stage, boolean blocked, long sinceMs, long nowMs) {
        if (blocked || !runnable(settings)) {
            return Step.NONE;
        }
        long idle = nowMs - sinceMs;
        switch (stage) {
            case DASHBOARD:
                return settings.idleSeconds > 0 && idle >= settings.idleSeconds * 1000L
                        ? Step.START : Step.NONE;
            case SCREENSAVER:
                return settings.offSeconds > 0 && idle >= settings.offSeconds * 1000L
                        ? Step.DISPLAY_OFF : Step.NONE;
            case DARK:
            default:
                return Step.NONE;
        }
    }

    static boolean screensaverFirst(Settings settings) {
        return runnable(settings) && wakeChoiceApplies(settings.mode)
                && WAKE_SCREENSAVER.equals(settings.onWake);
    }

    static String optionsTitle(String mode) {
        return (PICTURES.equals(mode) ? "Picture" : modeName(mode)) + " options";
    }

    static boolean wakeChoiceApplies(String mode) {
        return URL.equals(mode) || DIM.equals(mode) || PICTURES.equals(mode);
    }

    static String modeName(String mode) {
        switch (mode == null ? "" : mode) {
            case DIM:
                return "Dimmed page";
            case FILM:
                return "Black screen";
            case URL:
                return "Web page";
            case PICTURES:
                return "Pictures";
            case OFF:
            default:
                return "Off";
        }
    }

    static String describeDuration(int seconds) {
        if (seconds < 60) {
            return seconds + " s";
        }
        int hours = seconds / 3600;
        int minutes = (seconds % 3600) / 60;
        int rest = seconds % 60;
        StringBuilder text = new StringBuilder();
        if (hours > 0) {
            text.append(hours).append(" h");
        }
        if (minutes > 0) {
            text.append(text.length() > 0 ? " " : "").append(minutes).append(" min");
        }
        if (rest > 0) {
            text.append(text.length() > 0 ? " " : "").append(rest).append(" s");
        }
        return text.toString();
    }

    static String describe(Settings settings, boolean active) {
        if (!settings.enabled()) {
            return "Ambient off.";
        }
        String problem = modeProblem(settings.mode, settings.url);
        if (problem != null) {
            return modeName(settings.mode) + ": " + problem + ".";
        }
        StringBuilder text = new StringBuilder(modeName(settings.mode));
        if (settings.idleSeconds > 0) {
            text.append(" after ").append(describeDuration(settings.idleSeconds));
        } else {
            text.append(", only when asked for");
        }
        if (settings.offSeconds > 0) {
            text.append(", display off ").append(describeDuration(settings.offSeconds))
                    .append(" after Ambient starts.");
        } else {
            text.append(", the display stays on.");
        }
        if (active) {
            text.append(" Showing now.");
        }
        return text.toString();
    }
}
