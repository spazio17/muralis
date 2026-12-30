/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

public final class RecyclePolicyTest {
    private static final long MINUTE = 60_000L;
    private static final long HOUR = 60 * MINUTE;
    private static final long TODAY = 20_687L;
    private static final long YESTERDAY = TODAY - 1;
    private static final long NEVER = -1L;

    public static void main(String[] args) {
        testNothingHappensByDefault();
        testNightlyRestart();
        testPressureRebuild();
        testPressureBeatsTheSchedule();
        testScheduleJitter();
        testOperatorScreenDefersTheRebuild();
        testOrdinaryInstallRebuildsInsteadOfExiting();
        System.out.println("RecyclePolicyTest passed");
    }

    private static void testNothingHappensByDefault() {
        require(decide(13, 0, 4, 0, TODAY, YESTERDAY, false).action == RecyclePolicy.Action.NONE,
                "a healthy panel outside the quiet hour should be left alone");
        require(decide(4, 0, 4, 37, TODAY, YESTERDAY, false).action == RecyclePolicy.Action.NONE,
                "04:00 fired when this panel is scheduled for 04:37");
    }

    private static void testNightlyRestart() {
        require(decide(4, 37, 4, 37, TODAY, YESTERDAY, false).action
                == RecyclePolicy.Action.NIGHTLY_RESTART, "the nightly restart did not fire");
        require(decide(4, 37, 4, 37, TODAY, NEVER, false).action
                == RecyclePolicy.Action.NIGHTLY_RESTART,
                "a panel that has never restarted should still do its first one");

        // The process dies and comes back inside the same minute and must not restart again. A
        // monotonic "time since last" resets with the process, hence a calendar day.
        require(decide(4, 37, 4, 37, TODAY, TODAY, false).action == RecyclePolicy.Action.NONE,
                "restarted twice in one night");

        require(decide(4, 37, 4, 37, TODAY + 1, TODAY, false).action
                == RecyclePolicy.Action.NIGHTLY_RESTART, "the next night was skipped");

        require(decide(4, 37, 4, 37, TODAY, YESTERDAY, false).action
                == RecyclePolicy.Action.NIGHTLY_RESTART,
                "an unrelated restart should not cost the panel its nightly clean");
    }

    private static void testPressureRebuild() {
        long now = 100 * HOUR;
        RecyclePolicy.Decision first = RecyclePolicy.decide(now, 0, 13, 0, 4, 37,
                TODAY, YESTERDAY, true, false, true);
        require(first.action == RecyclePolicy.Action.REBUILD_DASHBOARD,
                "system low memory did not trigger a rebuild");

        require(RecyclePolicy.decide(now, now - MINUTE, 13, 0, 4, 37, TODAY, YESTERDAY, true, false,
                true)
                .action == RecyclePolicy.Action.NONE, "pressure rebuilds must be rate limited");
        require(RecyclePolicy.decide(now, now - 31 * MINUTE, 13, 0, 4, 37, TODAY, YESTERDAY, true,
                false, true)
                .action == RecyclePolicy.Action.REBUILD_DASHBOARD,
                "a rebuild should be allowed again once the floor has passed");
        require(RecyclePolicy.decide(now, now - RecyclePolicy.PRESSURE_MIN_INTERVAL_MS,
                13, 0, 4, 37, TODAY, YESTERDAY, true, false, true).action
                == RecyclePolicy.Action.REBUILD_DASHBOARD,
                "the floor should be inclusive");

        require(RecyclePolicy.decide(now, now + HOUR, 13, 0, 4, 37, TODAY, YESTERDAY, true, false, true)
                .action == RecyclePolicy.Action.NONE, "a backwards clock triggered a rebuild");
    }

    private static void testPressureBeatsTheSchedule() {
        require(decide(4, 37, 4, 37, TODAY, YESTERDAY, true).action
                == RecyclePolicy.Action.REBUILD_DASHBOARD,
                "pressure should outrank the nightly pass");
    }

    private static void testScheduleJitter() {
        for (String id : new String[] {"kiosk-1a2b3c4d", "kiosk-deadbeef", "kiosk-00000000", ""}) {
            int minute = RecyclePolicy.scheduledMinuteOf(id);
            require(minute >= 0 && minute < 60, "minute out of range for \"" + id + "\": " + minute);
            // An equal but distinct instance: the same reference would pass even for
            // System.identityHashCode, which moves on every restart.
            require(minute == RecyclePolicy.scheduledMinuteOf(new String(id.toCharArray())),
                    "minute was not stable across instances for \"" + id + "\"");
        }
        require(RecyclePolicy.scheduledMinuteOf(null) == 0, "a null id should not throw");
        // Its hash is Integer.MIN_VALUE, whose Math.abs is still negative; hence floorMod.
        require(RecyclePolicy.scheduledMinuteOf("polygenelubricants") == 52,
                "Integer.MIN_VALUE hash was not folded into range");
        require(RecyclePolicy.scheduledMinuteOf("kiosk-1a2b3c4d") == 44,
                "the derived minute changed for a known id");

        int distinct = 0;
        boolean[] seen = new boolean[60];
        String[] ids = {"kiosk-11111111", "kiosk-22222222", "kiosk-33333333", "kiosk-44444444",
            "kiosk-55555555", "kiosk-66666666", "kiosk-77777777", "kiosk-88888888"};
        for (String id : ids) {
            int minute = RecyclePolicy.scheduledMinuteOf(id);
            if (!seen[minute]) {
                seen[minute] = true;
                distinct++;
            }
        }
        require(distinct >= ids.length - 2,
                "ids barely spread across the hour: " + distinct + " of " + ids.length);
    }

    private static RecyclePolicy.Decision decide(int hour, int minute, int scheduledHour,
            int scheduledMinute, long today, long lastRestartDay, boolean lowMemory) {
        return RecyclePolicy.decide(100 * HOUR, 0, hour, minute, scheduledHour, scheduledMinute,
                today, lastRestartDay, lowMemory, false, true);
    }

    private static void testOperatorScreenDefersTheRebuild() {
        long now = 100 * HOUR;
        require(RecyclePolicy.decide(now, 0, 13, 0, 4, 37, TODAY, YESTERDAY, true, true, true)
                .action == RecyclePolicy.Action.NONE,
                "the rebuild tore down an operator's open screen");
        require(RecyclePolicy.decide(now, 0, 13, 0, 4, 37, TODAY, YESTERDAY, true, false, true)
                .action == RecyclePolicy.Action.REBUILD_DASHBOARD,
                "the rebuild should fire as soon as the operator screen is gone");
        require(RecyclePolicy.decide(now, 0, 4, 37, 4, 37, TODAY, YESTERDAY, false, true, true)
                .action == RecyclePolicy.Action.NIGHTLY_RESTART,
                "the nightly restart must not be starved by a screen left open");
    }

    /** Nothing brings an ordinary install back without HOME or an exact-alarm permission. */
    private static void testOrdinaryInstallRebuildsInsteadOfExiting() {
        long now = 100 * HOUR;
        require(RecyclePolicy.decide(now, 0, 4, 37, 4, 37, TODAY, YESTERDAY, false, false, false)
                .action == RecyclePolicy.Action.NIGHTLY_REBUILD,
                "an ordinary install should rebuild in place, never exit");
        require(RecyclePolicy.decide(now, 0, 4, 37, 4, 37, TODAY, TODAY, false, false, false)
                .action == RecyclePolicy.Action.NONE,
                "the nightly rebuild looped within one night");
        require(RecyclePolicy.decide(now, 0, 4, 37, 4, 37, TODAY, YESTERDAY, false, true, false)
                .action == RecyclePolicy.Action.NIGHTLY_REBUILD,
                "the nightly rebuild must not be starved by a screen left open");
        require(RecyclePolicy.decide(now, now - MINUTE, 4, 37, 4, 37, TODAY, YESTERDAY, false,
                false, false)
                .action == RecyclePolicy.Action.NIGHTLY_REBUILD,
                "a recent pressure rebuild should not skip the nightly pass");
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
