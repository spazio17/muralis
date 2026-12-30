/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

/**
 * There is no memory threshold: the renderer is an isolated process whose footprint no app can
 * read, and system-wide memory says nothing about the dashboard.
 */
final class RecyclePolicy {
    static final int QUIET_HOUR = 4;
    static final long PRESSURE_MIN_INTERVAL_MS = 30L * 60 * 1000;

    private RecyclePolicy() {
    }

    enum Action {
        NONE,
        NIGHTLY_RESTART,
        /**
         * A rebuild in place, never System.exit: a relaunch alarm would need an exact-alarm
         * permission this app does not hold, and nothing else brings an ordinary install back.
         */
        NIGHTLY_REBUILD,
        REBUILD_DASHBOARD
    }

    static final class Decision {
        final Action action;
        final String reason;

        private Decision(Action action, String reason) {
            this.action = action;
            this.reason = reason;
        }

        static final Decision NOTHING = new Decision(Action.NONE, "");

        boolean act() {
            return action != Action.NONE;
        }
    }

    /**
     * String.hashCode is specified by the language; Object.hashCode would move the schedule on
     * every restart.
     */
    static int scheduledMinuteOf(String deviceId) {
        if (deviceId == null || deviceId.isEmpty()) {
            return 0;
        }
        // floorMod: Math.abs of Integer.MIN_VALUE is still negative.
        return Math.floorMod(deviceId.hashCode(), 60);
    }

    /** The nightly pass ignores operatorOnScreen, or a screen left open would starve it. */
    static Decision decide(long nowMs, long lastRebuildMs, int hourOfDay, int minuteOfHour,
            int scheduledHour, int scheduledMinute, long todayEpochDay, long lastRestartDay,
            boolean systemLowMemory, boolean operatorOnScreen, boolean deviceOwner) {
        if (systemLowMemory && !operatorOnScreen) {
            long sinceRebuild = nowMs - lastRebuildMs;
            // A backwards monotonic clock counts as "just rebuilt", so it cannot cause a reload
            // loop.
            if (lastRebuildMs != 0 && (sinceRebuild < 0 || sinceRebuild < PRESSURE_MIN_INTERVAL_MS)) {
                return Decision.NOTHING;
            }
            return new Decision(Action.REBUILD_DASHBOARD, "the system reported low memory");
        }

        if (hourOfDay == scheduledHour && minuteOfHour == scheduledMinute
                && todayEpochDay != lastRestartDay) {
            return deviceOwner
                    ? new Decision(Action.NIGHTLY_RESTART, "nightly restart")
                    : new Decision(Action.NIGHTLY_REBUILD,
                            "nightly rebuild, ordinary install");
        }

        return Decision.NOTHING;
    }
}
