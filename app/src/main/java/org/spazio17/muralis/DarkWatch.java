/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;

/**
 * Written with commit, because the record has to outlive a kill that may follow within the second.
 */
final class DarkWatch {
    private static final String PREFS = "kiosk_runtime";
    private static final String DARK_BOOT_COUNT = "dark_boot_count";
    private static final String DARK_SINCE_MS = "dark_since_ms";
    private static final String DARK_HEARTBEAT_ELAPSED_MS = "dark_heartbeat_elapsed_ms";
    private static final String DARK_INSTALL_STAMP = "dark_install_stamp";
    private static final String INTENTIONAL_EXIT = "intentional_exit";
    private static final String STOPPED_AT_MS = "sleep_stopped_at_ms";
    private static final String STOPPED_WHY = "sleep_stopped_why";
    private static final String REFUSED_BOOT_COUNT = "sleep_refused_boot_count";

    static final String WHY_STOPPED = "stopped";
    static final String WHY_FROZEN = "frozen";

    private DarkWatch() {
    }

    private static SharedPreferences prefs(Context context) {
        return KioskConfig.storageContext(context)
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static void begin(Context context, int bootCount, long installStamp, long nowElapsedMs) {
        prefs(context).edit()
                .putInt(DARK_BOOT_COUNT, bootCount)
                .putLong(DARK_SINCE_MS, System.currentTimeMillis())
                .putLong(DARK_HEARTBEAT_ELAPSED_MS, nowElapsedMs)
                .putLong(DARK_INSTALL_STAMP, installStamp)
                .putBoolean(INTENTIONAL_EXIT, false)
                .commit();
    }

    static boolean active(Context context) {
        return prefs(context).getInt(DARK_BOOT_COUNT, -1) >= 0;
    }

    static long lastBeatElapsedMs(Context context) {
        return prefs(context).getLong(DARK_HEARTBEAT_ELAPSED_MS, 0L);
    }

    /** Asynchronous on purpose: a beat lost to a kill is what the judge looks for. */
    static void beat(Context context, long nowElapsedMs) {
        prefs(context).edit().putLong(DARK_HEARTBEAT_ELAPSED_MS, nowElapsedMs).apply();
    }

    static void end(Context context) {
        prefs(context).edit()
                .remove(DARK_BOOT_COUNT)
                .remove(DARK_SINCE_MS)
                .remove(DARK_HEARTBEAT_ELAPSED_MS)
                .remove(DARK_INSTALL_STAMP)
                .remove(INTENTIONAL_EXIT)
                .commit();
    }

    static void markIntentionalExit(Context context) {
        prefs(context).edit().putBoolean(INTENTIONAL_EXIT, true).commit();
    }

    static DisplayOffPolicy.Exit judgeAndClear(Context context, int currentBoot,
            long currentInstall) {
        SharedPreferences prefs = prefs(context);
        DisplayOffPolicy.Exit exit = DisplayOffPolicy.judgeExit(
                prefs.getInt(DARK_BOOT_COUNT, -1), currentBoot,
                prefs.getLong(DARK_INSTALL_STAMP, 0L), currentInstall,
                prefs.getBoolean(INTENTIONAL_EXIT, false));
        if (exit != DisplayOffPolicy.Exit.NONE) {
            end(context);
        }
        return exit;
    }

    static void recordStopped(Context context, long atMs, String why) {
        prefs(context).edit()
                .putLong(STOPPED_AT_MS, atMs)
                .putString(STOPPED_WHY, why)
                .commit();
    }

    static long stoppedAtMs(Context context) {
        return prefs(context).getLong(STOPPED_AT_MS, 0L);
    }

    static String stoppedWhy(Context context) {
        return prefs(context).getString(STOPPED_WHY, "");
    }

    /** Keyed to the boot count, so it expires at the reboot that also grants the policy. */
    static void recordRefusal(Context context, int bootCount) {
        prefs(context).edit().putInt(REFUSED_BOOT_COUNT, bootCount).commit();
    }

    static boolean refusedThisBoot(Context context, int bootCount) {
        int recorded = prefs(context).getInt(REFUSED_BOOT_COUNT, -1);
        return recorded >= 0 && recorded == bootCount;
    }

    static void forgetStopped(Context context) {
        prefs(context).edit().remove(STOPPED_AT_MS).remove(STOPPED_WHY).commit();
    }

    static void setMethod(Context context, String method) {
        KioskConfig.edit(context).displayOffMethod(method).apply();
        forgetStopped(context);
    }

    /**
     * The installer moves this stamp on every update, so an update's kill while the screen is off
     * is never read as the system stopping Muralis.
     */
    static long installStamp(Context context) {
        try {
            return context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), 0).lastUpdateTime;
        } catch (PackageManager.NameNotFoundException impossible) {
            return 0L;
        }
    }
}
