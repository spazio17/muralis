/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import org.spazio17.muralis.DisplayOffPolicy.Choice;
import org.spazio17.muralis.DisplayOffPolicy.Exit;
import org.spazio17.muralis.DisplayOffPolicy.Method;
import org.spazio17.muralis.DisplayOffPolicy.Why;

public final class DisplayOffPolicyTest {
    public static void main(String[] args) {
        testVocabulary();
        testFilmWhenChosen();
        testOrdinaryInstallAlwaysGetsTheFilm();
        testSleepWhenInsisted();
        testAutomaticOnMains();
        testAutomaticOnBattery();
        testAutomaticAfterABadSleep();
        testUnknownSettingReadsAsAutomatic();
        testRefusedUntilReboot();
        testExitJudgement();
        testFrozen();
        System.out.println("DisplayOffPolicyTest passed");
    }

    private static void testVocabulary() {
        require(DisplayOffPolicy.isMethod("auto") && DisplayOffPolicy.isMethod("sleep")
                && DisplayOffPolicy.isMethod("film"), "the three methods must be accepted");
        require(!DisplayOffPolicy.isMethod("off") && !DisplayOffPolicy.isMethod("")
                && !DisplayOffPolicy.isMethod(null), "anything else must be refused");
    }

    private static void testFilmWhenChosen() {
        Choice choice = DisplayOffPolicy.choose(DisplayOffPolicy.FILM, true, true, true, 0, false);
        require(choice.method == Method.FILM && choice.why == Why.CHOSEN,
                "film chosen on a trusted panel must still be the film");
        choice = DisplayOffPolicy.choose(DisplayOffPolicy.FILM, false, false, false, 1, false);
        require(choice.method == Method.FILM && choice.why == Why.CHOSEN,
                "film chosen must not be explained away by other reasons");
    }

    private static void testOrdinaryInstallAlwaysGetsTheFilm() {
        for (String setting : new String[] {DisplayOffPolicy.AUTO, DisplayOffPolicy.SLEEP}) {
            Choice choice = DisplayOffPolicy.choose(setting, false, true, true, 0, false);
            require(choice.method == Method.FILM && choice.why == Why.NOT_DEVICE_OWNER,
                    "a non-owner must get the film with the owner reason, setting " + setting);
        }
    }

    private static void testSleepWhenInsisted() {
        Choice choice = DisplayOffPolicy.choose(DisplayOffPolicy.SLEEP, true, false, false, 5, false);
        require(choice.method == Method.SLEEP && choice.why == Why.CHOSEN,
                "sleep insisted on must sleep, on battery and after a bad sleep alike");
    }

    /** On a charger Doze never engages, so sleep is trusted. */
    private static void testAutomaticOnMains() {
        Choice choice = DisplayOffPolicy.choose(DisplayOffPolicy.AUTO, true, true, false, 0, false);
        require(choice.method == Method.SLEEP && choice.why == Why.TRUSTED,
                "on mains the allowlist does not matter and sleep is trusted");
    }

    /** On battery, Doze would cut the network of a sleeping panel that is not on the allowlist. */
    private static void testAutomaticOnBattery() {
        Choice choice = DisplayOffPolicy.choose(DisplayOffPolicy.AUTO, true, false, false, 0, false);
        require(choice.method == Method.FILM && choice.why == Why.ON_BATTERY_WITHOUT_EXEMPTION,
                "on battery without the allowlist the film must be used, and say why");
        choice = DisplayOffPolicy.choose(DisplayOffPolicy.AUTO, true, false, true, 0, false);
        require(choice.method == Method.SLEEP && choice.why == Why.TRUSTED,
                "on battery with the allowlist sleep is trusted");
    }

    private static void testAutomaticAfterABadSleep() {
        Choice choice = DisplayOffPolicy.choose(DisplayOffPolicy.AUTO, true, true, true,
                1_700_000_000_000L, false);
        require(choice.method == Method.FILM && choice.why == Why.STOPPED_WHILE_DARK,
                "after a bad sleep automatic must use the film and say the system stopped it");
    }

    /**
     * Android reads an admin's policies at activation and at boot, not at an update, so force-lock
     * gained by an update is refused until a reboot.
     */
    private static void testRefusedUntilReboot() {
        for (String setting : new String[] {DisplayOffPolicy.AUTO, DisplayOffPolicy.SLEEP}) {
            Choice choice = DisplayOffPolicy.choose(setting, true, true, true, 0, true);
            require(choice.method == Method.FILM && choice.why == Why.AWAITING_REBOOT,
                    "a refusal in this boot must give the film and name the reboot, setting "
                            + setting);
        }
        Choice film = DisplayOffPolicy.choose(DisplayOffPolicy.FILM, true, true, true, 0, true);
        require(film.why == Why.CHOSEN, "film chosen needs no reboot story");
        Choice ordinary = DisplayOffPolicy.choose(DisplayOffPolicy.AUTO, false, true, true, 0, true);
        require(ordinary.why == Why.NOT_DEVICE_OWNER,
                "a non-owner is told about the owner, not about a reboot");
    }

    private static void testUnknownSettingReadsAsAutomatic() {
        Choice choice = DisplayOffPolicy.choose("whatever", true, true, true, 0, false);
        require(choice.method == Method.SLEEP && choice.why == Why.TRUSTED,
                "an unknown setting must behave as automatic");
    }

    private static void testExitJudgement() {
        require(DisplayOffPolicy.judgeExit(-1, 12, 0, 0, false) == Exit.NONE,
                "no dark record means nothing to judge");
        require(DisplayOffPolicy.judgeExit(11, 12, 500, 500, false) == Exit.REBOOTED,
                "a moved boot count is a reboot");
        require(DisplayOffPolicy.judgeExit(12, 12, 500, 900, false) == Exit.UPDATED,
                "a moved install stamp is an update");
        require(DisplayOffPolicy.judgeExit(12, 12, 500, 500, true) == Exit.INTENTIONAL,
                "the nightly restart marks itself");
        require(DisplayOffPolicy.judgeExit(12, 12, 500, 500, false) == Exit.STOPPED,
                "nothing innocent left means the system stopped Muralis");
        require(DisplayOffPolicy.judgeExit(11, 12, 500, 900, true) == Exit.REBOOTED,
                "a reboot outranks every other explanation");
    }

    private static void testFrozen() {
        long interval = DisplayOffPolicy.HEARTBEAT_MS;
        require(!DisplayOffPolicy.frozen(0, 10 * interval, interval),
                "no beat yet cannot be frozen");
        require(!DisplayOffPolicy.frozen(1_000, 1_000 + interval, interval),
                "one interval late is on time");
        require(!DisplayOffPolicy.frozen(1_000, 1_000 + 3 * interval, interval),
                "exactly three intervals is the boundary, not past it");
        require(DisplayOffPolicy.frozen(1_000, 1_001 + 3 * interval, interval),
                "past three intervals is frozen");
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
