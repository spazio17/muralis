/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

public final class RelaunchPolicyTest {
    private static final long SETTLED = RelaunchPolicy.SETTLE_MS;

    public static void main(String[] args) {
        testOrdinaryInstallIsLeftAlone();
        testYoungServiceWaits();
        testLiveActivityIsLeftAlone();
        testOneOfTwoScreensClosingIsNotGone();
        testWaitsForSetupAndUnlock();
        testRelaunchesAfterForceStop();
        testFloorStopsAThrash();
        testBackwardsClockDoesNotStrandThePanel();
        System.out.println("RelaunchPolicyTest passed");
    }

    private static void testOrdinaryInstallIsLeftAlone() {
        require(RelaunchPolicy.decide(false, SETTLED, false, true, 1_000_000L, 0L)
                == RelaunchPolicy.Verdict.NOT_A_KIOSK, "an ordinary install was relaunched");
    }

    private static void testYoungServiceWaits() {
        // At boot and after an update the activity is queued right behind the service. Judged
        // before it lands, the relaunch comes too early and its stamp blocks the real one.
        require(RelaunchPolicy.decide(true, 0L, false, true, 1_000_000L, 0L)
                == RelaunchPolicy.Verdict.SETTLING, "judged at service start");
        require(RelaunchPolicy.decide(true, RelaunchPolicy.SETTLE_MS - 1, false, true, 1_000_000L, 0L)
                == RelaunchPolicy.Verdict.SETTLING, "judged one millisecond early");
        require(RelaunchPolicy.decide(true, RelaunchPolicy.SETTLE_MS, false, true, 1_000_000L, 0L)
                == RelaunchPolicy.Verdict.RELAUNCH, "a settled service with no screen did nothing");
        require(RelaunchPolicy.decide(false, 0L, false, true, 1_000_000L, 0L)
                == RelaunchPolicy.Verdict.NOT_A_KIOSK, "an ordinary install was told to settle");
    }

    private static void testLiveActivityIsLeftAlone() {
        require(RelaunchPolicy.decide(true, SETTLED, true, true, 1_000_000L, 0L)
                == RelaunchPolicy.Verdict.ON_SCREEN, "a live activity was relaunched over");
    }

    private static void testOneOfTwoScreensClosingIsNotGone() {
        KioskRuntimeState.dashboardCreated();
        KioskRuntimeState.dashboardCreated();
        KioskRuntimeState.dashboardDestroyed();
        require(RelaunchPolicy.decide(true, SETTLED, KioskRuntimeState.dashboardAlive(), true,
                1_000_000L, 0L) == RelaunchPolicy.Verdict.ON_SCREEN,
                "one of two screens closed and the other was relaunched over");
        KioskRuntimeState.dashboardDestroyed();
        require(RelaunchPolicy.decide(true, SETTLED, KioskRuntimeState.dashboardAlive(), true,
                1_000_000L, 0L) == RelaunchPolicy.Verdict.RELAUNCH,
                "the last screen closed and nothing brought the dashboard back");
    }

    private static void testWaitsForSetupAndUnlock() {
        // During QR enrolment this process starts before the setup wizard is done.
        require(RelaunchPolicy.decide(true, SETTLED, false, false, 1_000_000L, 0L)
                == RelaunchPolicy.Verdict.NOT_READY, "relaunched over the setup wizard");
    }

    private static void testRelaunchesAfterForceStop() {
        require(RelaunchPolicy.decide(true, SETTLED, false, true, 1_000_000L, 0L)
                == RelaunchPolicy.Verdict.RELAUNCH, "a never-relaunched kiosk with no screen stayed off");
        long longAgo = 1_000_000L - RelaunchPolicy.RELAUNCH_FLOOR_MS;
        require(RelaunchPolicy.decide(true, SETTLED, false, true, 1_000_000L, longAgo)
                == RelaunchPolicy.Verdict.RELAUNCH, "exactly one floor later should relaunch");
    }

    private static void testFloorStopsAThrash() {
        long justNow = 1_000_000L - 1_500L;
        require(RelaunchPolicy.decide(true, SETTLED, false, true, 1_000_000L, justNow)
                == RelaunchPolicy.Verdict.TOO_SOON, "relaunched 1.5 s after the previous relaunch");
        long almostAFloor = 1_000_000L - RelaunchPolicy.RELAUNCH_FLOOR_MS + 1;
        require(RelaunchPolicy.decide(true, SETTLED, false, true, 1_000_000L, almostAFloor)
                == RelaunchPolicy.Verdict.TOO_SOON, "relaunched one millisecond inside the floor");
    }

    private static void testBackwardsClockDoesNotStrandThePanel() {
        // After a time sync the stored stamp can lie in the future; that must not keep the kiosk
        // off its screen.
        require(RelaunchPolicy.decide(true, SETTLED, false, true, 1_000_000L, 5_000_000L)
                == RelaunchPolicy.Verdict.RELAUNCH, "a backwards clock stranded the panel");
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
