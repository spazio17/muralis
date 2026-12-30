/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

final class RelaunchPolicy {
    /**
     * A killer that strikes the moment the dashboard reappears would otherwise have the panel start
     * and die forever.
     */
    static final long RELAUNCH_FLOOR_MS = 60_000L;
    /**
     * At boot and after an update the activity's creation is queued behind the service's, so a
     * relaunch at once comes too early. The wait also outlasts the force-stop's own finishing pass,
     * which kills a relaunch.
     */
    static final long SETTLE_MS = 1_500L;

    enum Verdict {
        NOT_A_KIOSK,
        SETTLING,
        ON_SCREEN,
        NOT_READY,
        TOO_SOON,
        RELAUNCH
    }

    private RelaunchPolicy() {
    }

    static Verdict decide(boolean deviceOwner, long serviceAgeMs, boolean dashboardAlive,
            boolean deviceReady, long nowMs, long lastRelaunchMs) {
        if (!deviceOwner) {
            return Verdict.NOT_A_KIOSK;
        }
        if (serviceAgeMs < SETTLE_MS) {
            return Verdict.SETTLING;
        }
        if (dashboardAlive) {
            return Verdict.ON_SCREEN;
        }
        if (!deviceReady) {
            return Verdict.NOT_READY;
        }
        long sinceLast = nowMs - lastRelaunchMs;
        // A clock that went backwards counts as "long ago": a wrong guess the other way would keep
        // a kiosk off its screen.
        if (lastRelaunchMs > 0 && sinceLast >= 0 && sinceLast < RELAUNCH_FLOOR_MS) {
            return Verdict.TOO_SOON;
        }
        return Verdict.RELAUNCH;
    }
}
