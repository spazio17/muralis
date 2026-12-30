/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

/**
 * A sleeping panel can miss its wake: Doze cuts the network on battery unless the app is on the
 * battery-optimisation allowlist, and a vendor's power manager may stop or freeze the process,
 * which no API announces.
 */
final class DisplayOffPolicy {
    static final String AUTO = "auto";
    static final String SLEEP = "sleep";
    static final String FILM = "film";

    static final long HEARTBEAT_MS = 30_000L;

    enum Method { SLEEP, FILM }

    enum Why {
        CHOSEN,
        TRUSTED,
        NOT_DEVICE_OWNER,
        ON_BATTERY_WITHOUT_EXEMPTION,
        STOPPED_WHILE_DARK,
        /**
         * Android reads an admin's policies at activation and at boot, not at an update, so
         * force-lock gained by an update works only after a restart.
         */
        AWAITING_REBOOT
    }

    static final class Choice {
        final Method method;
        final Why why;

        Choice(Method method, Why why) {
            this.method = method;
            this.why = why;
        }
    }

    enum Exit {
        NONE,
        REBOOTED,
        UPDATED,
        INTENTIONAL,
        STOPPED
    }

    private DisplayOffPolicy() {
    }

    static boolean isMethod(String value) {
        return AUTO.equals(value) || SLEEP.equals(value) || FILM.equals(value);
    }

    static Choice choose(String setting, boolean deviceOwner, boolean plugged, boolean dozeExempt,
            long stoppedAtMs, boolean refusedThisBoot) {
        if (FILM.equals(setting)) {
            return new Choice(Method.FILM, Why.CHOSEN);
        }
        if (!deviceOwner) {
            return new Choice(Method.FILM, Why.NOT_DEVICE_OWNER);
        }
        if (refusedThisBoot) {
            // Before the setting: the call will throw again until the reboot.
            return new Choice(Method.FILM, Why.AWAITING_REBOOT);
        }
        if (SLEEP.equals(setting)) {
            return new Choice(Method.SLEEP, Why.CHOSEN);
        }
        if (stoppedAtMs > 0) {
            return new Choice(Method.FILM, Why.STOPPED_WHILE_DARK);
        }
        if (!plugged && !dozeExempt) {
            return new Choice(Method.FILM, Why.ON_BATTERY_WITHOUT_EXEMPTION);
        }
        return new Choice(Method.SLEEP, Why.TRUSTED);
    }

    static Exit judgeExit(int darkBoot, int currentBoot, long darkInstall, long currentInstall,
            boolean intentional) {
        if (darkBoot < 0) {
            return Exit.NONE;
        }
        if (darkBoot != currentBoot) {
            return Exit.REBOOTED;
        }
        if (darkInstall != currentInstall) {
            return Exit.UPDATED;
        }
        if (intentional) {
            return Exit.INTENTIONAL;
        }
        return Exit.STOPPED;
    }

    static boolean frozen(long lastBeatElapsedMs, long nowElapsedMs, long intervalMs) {
        return lastBeatElapsedMs > 0 && nowElapsedMs - lastBeatElapsedMs > 3 * intervalMs;
    }
}
