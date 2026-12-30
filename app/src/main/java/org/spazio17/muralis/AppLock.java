/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.PixelFormat;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

final class AppLock {
    private static final String TAG = "MuralisAppLock";
    static final int CORNER_DP = KioskActivity.ADMIN_ESCAPE_ZONE_DP;

    static volatile boolean appUp;
    static volatile boolean opening;
    static volatile boolean calledForward;
    static volatile long lastTouchUptimeMs;

    private static final List<View> windows = new ArrayList<>();
    private static KioskActivity.StatusLightFrame lightFrame;
    private static final List<EscapeSequence.Tap> taps = new ArrayList<>();

    private AppLock() {
    }

    static final class App {
        final String label;
        final String packageName;

        App(String label, String packageName) {
            this.label = label;
            this.packageName = packageName;
        }
    }

    /** Never Settings, a home screen or the Play Store, which would hand over the whole device. */
    static List<App> launchable(Context context, boolean withSystem) {
        PackageManager packages = context.getPackageManager();
        List<ResolveInfo> found = packages.queryIntentActivities(
                new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0);
        List<App> apps = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        java.util.Set<String> doors = doors(context);
        for (ResolveInfo info : found) {
            String name = info.activityInfo == null ? null : info.activityInfo.packageName;
            if (name == null || name.equals(context.getPackageName()) || !seen.add(name)
                    || doors.contains(name)
                    || (!withSystem && info.activityInfo.applicationInfo != null
                            && (info.activityInfo.applicationInfo.flags
                                    & android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0)) {
                continue;
            }
            apps.add(new App(String.valueOf(info.loadLabel(packages)), name));
        }
        Collections.sort(apps, (a, b) -> a.label.compareToIgnoreCase(b.label));
        return apps;
    }

    static java.util.Set<String> doors(Context context) {
        PackageManager packages = context.getPackageManager();
        java.util.Set<String> doors = new java.util.HashSet<>();
        doors.add("com.android.vending");
        for (Intent door : new Intent[] {
            new Intent(android.provider.Settings.ACTION_SETTINGS),
            new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)}) {
            for (ResolveInfo info : packages.queryIntentActivities(door, 0)) {
                if (info.activityInfo != null) {
                    doors.add(info.activityInfo.packageName);
                }
            }
        }
        doors.remove(context.getPackageName());
        return doors;
    }

    static String labelOf(Context context, String packageName) {
        try {
            PackageManager packages = context.getPackageManager();
            return String.valueOf(packages.getApplicationLabel(
                    packages.getApplicationInfo(packageName, 0)));
        } catch (PackageManager.NameNotFoundException gone) {
            return packageName;
        }
    }

    static boolean canDrawOver(Context context) {
        return android.provider.Settings.canDrawOverlays(context);
    }

    static String problem(Context context, String packageName) {
        if (packageName.isEmpty()) {
            return null;
        }
        if (context.getPackageManager().getLaunchIntentForPackage(packageName) == null) {
            return "the app " + packageName + " is not installed, or has nothing to open";
        }
        if (!canDrawOver(context)) {
            return "Muralis may not display over other apps yet; without that permission the corner taps"
                    + " could not reach Muralis over the app";
        }
        return null;
    }

    static boolean open(Context context, String packageName) {
        Intent launch = context.getPackageManager().getLaunchIntentForPackage(packageName);
        if (launch == null) {
            return false;
        }
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        opening = true;
        try {
            context.startActivity(launch);
        } catch (RuntimeException refused) {
            opening = false;
            Log.w(TAG, "The app " + packageName + " could not be opened", refused);
            return false;
        }
        Log.i(TAG, "Opened " + packageName);
        return true;
    }

    static void bringMuralisForward(Context context) {
        if (!appUp) {
            return;
        }
        // From the application: started by the paused activity itself, Android 8 delivers the
        // intent but leaves the app's task in front.
        Context app = context.getApplicationContext();
        calledForward = true;
        try {
            app.startActivity(new Intent(app, KioskActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                            | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
        } catch (RuntimeException refused) {
            Log.w(TAG, "Muralis could not come forward over the app", refused);
        }
    }

    static void showOverWindows(Context context) {
        Context app = context.getApplicationContext();
        WindowManager manager = app.getSystemService(WindowManager.class);
        if (manager == null || !windows.isEmpty() || !canDrawOver(app)) {
            return;
        }
        int size = Math.round(CORNER_DP * app.getResources().getDisplayMetrics().density);
        String[][] corners = {
            {EscapeSequence.TOP_LEFT, String.valueOf(Gravity.TOP | Gravity.START)},
            {EscapeSequence.TOP_RIGHT, String.valueOf(Gravity.TOP | Gravity.END)},
            {EscapeSequence.BOTTOM_LEFT, String.valueOf(Gravity.BOTTOM | Gravity.START)},
            {EscapeSequence.BOTTOM_RIGHT, String.valueOf(Gravity.BOTTOM | Gravity.END)},
        };
        for (int i = 0; i < corners.length; i++) {
            String zone = corners[i][0];
            boolean watcher = i == 0;
            View corner = new View(app);
            corner.setOnTouchListener((view, event) -> {
                lastTouchUptimeMs = SystemClock.uptimeMillis();
                if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                    cornerTapped(app, zone, event.getEventTime());
                }
                return event.getActionMasked() != MotionEvent.ACTION_OUTSIDE;
            });
            WindowManager.LayoutParams params = new WindowManager.LayoutParams(size, size,
                    overlayType(),
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                            | (watcher ? WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH : 0),
                    PixelFormat.TRANSLUCENT);
            params.gravity = Integer.parseInt(corners[i][1]);
            params.setTitle("Muralis App lock corner");
            wholeScreen(params);
            if (add(manager, corner, params)) {
                windows.add(corner);
            }
        }
        syncLight(app);
        Log.i(TAG, "Corners laid over the app");
    }

    static void hideOverWindows(Context context) {
        WindowManager manager = context.getApplicationContext()
                .getSystemService(WindowManager.class);
        for (View window : windows) {
            remove(manager, window);
        }
        windows.clear();
        if (lightFrame != null) {
            remove(manager, lightFrame);
            lightFrame = null;
        }
        synchronized (taps) {
            taps.clear();
        }
    }

    static void syncLight(Context context) {
        Context app = context.getApplicationContext();
        WindowManager manager = app.getSystemService(WindowManager.class);
        StatusLight.State light = KioskConfig.statusLightOf(app);
        if (manager == null || windows.isEmpty() || !light.on) {
            if (lightFrame != null) {
                remove(manager, lightFrame);
                lightFrame = null;
            }
            return;
        }
        if (lightFrame == null) {
            KioskActivity.StatusLightFrame frame = new KioskActivity.StatusLightFrame(app,
                    Math.round(16 * app.getResources().getDisplayMetrics().density));
            WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT, overlayType(),
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT);
            params.setTitle("Muralis status light");
            wholeScreen(params);
            if (!add(manager, frame, params)) {
                return;
            }
            lightFrame = frame;
        }
        lightFrame.setColor(StatusLight.argb(light));
    }

    private static void cornerTapped(Context context, String zone, long eventTimeMs) {
        KioskConfig config = KioskConfig.load(context);
        List<String> toLauncher = EscapeSequence.parse(config.launcherSequence);
        List<String> toSettings = EscapeSequence.parse(config.settingsSequence);
        String matched = null;
        synchronized (taps) {
            List<EscapeSequence.Tap> trimmed = EscapeSequence.trim(taps, eventTimeMs,
                    EscapeSequence.MAX_GAP_MS, EscapeSequence.MAX_LENGTH);
            taps.clear();
            taps.addAll(trimmed);
            taps.add(new EscapeSequence.Tap(zone, eventTimeMs));
            // The longer first, because the shorter can be the end of the longer.
            boolean launcherFirst = toLauncher.size() >= toSettings.size();
            for (int pass = 0; pass < 2 && matched == null; pass++) {
                boolean launcher = (pass == 0) == launcherFirst;
                if (EscapeSequence.matchesTail(taps, launcher ? toLauncher : toSettings,
                        EscapeSequence.MAX_GAP_MS)) {
                    matched = launcher ? KioskActivity.ESCAPE_LAUNCHER : KioskActivity.ESCAPE_SETTINGS;
                }
            }
            if (matched != null) {
                taps.clear();
            }
        }
        if (matched == null) {
            return;
        }
        Log.i(TAG, "A combination over the app: " + matched);
        calledForward = true;
        KioskActivity.handEscape(matched);
        try {
            context.startActivity(new Intent(context, KioskActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                            | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
        } catch (RuntimeException refused) {
            Log.w(TAG, "Muralis could not come forward for the combination", refused);
        }
    }

    /**
     * Android 11 and newer fit an overlay inside even a gesture navigation bar, and the corners
     * would sit above the corner a person taps.
     */
    private static void wholeScreen(WindowManager.LayoutParams params) {
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            params.setFitInsetsTypes(android.view.WindowInsets.Type.tappableElement());
            params.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        } else if (android.os.Build.VERSION.SDK_INT >= 28) {
            params.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }
    }

    static boolean showOver(Context context, View view) {
        WindowManager manager = context.getApplicationContext()
                .getSystemService(WindowManager.class);
        if (manager == null || !canDrawOver(context)) {
            return false;
        }
        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT, overlayType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        wholeScreen(params);
        params.setTitle("Muralis over the app");
        if (!add(manager, view, params)) {
            return false;
        }
        // The corners again on top: the pop-up would otherwise take the first tap of a combination.
        for (View corner : windows) {
            WindowManager.LayoutParams own =
                    (WindowManager.LayoutParams) corner.getLayoutParams();
            remove(manager, corner);
            add(manager, corner, own);
        }
        return true;
    }

    static boolean showReadout(Context context, View view, int x, int y) {
        WindowManager manager = context.getApplicationContext()
                .getSystemService(WindowManager.class);
        if (manager == null || !canDrawOver(context)) {
            return false;
        }
        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT, overlayType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        params.gravity = android.view.Gravity.TOP | android.view.Gravity.LEFT;
        params.x = x;
        params.y = y;
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            params.setFitInsetsTypes(0);
        }
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            params.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }
        params.setTitle("Muralis stats over the app");
        if (!add(manager, view, params)) {
            return false;
        }
        // The corners again on top, so a combination tapped there is still theirs.
        for (View corner : windows) {
            WindowManager.LayoutParams own =
                    (WindowManager.LayoutParams) corner.getLayoutParams();
            remove(manager, corner);
            add(manager, corner, own);
        }
        return true;
    }

    static void moveReadout(Context context, View view, int x, int y) {
        if (!(view.getLayoutParams() instanceof WindowManager.LayoutParams)) {
            return;
        }
        WindowManager.LayoutParams params = (WindowManager.LayoutParams) view.getLayoutParams();
        if (params.x == x && params.y == y) {
            return;
        }
        params.x = x;
        params.y = y;
        try {
            context.getApplicationContext().getSystemService(WindowManager.class)
                    .updateViewLayout(view, params);
        } catch (RuntimeException gone) {
            Log.d(TAG, "The readout over the app was already gone");
        }
    }

    static void removeOver(Context context, View view) {
        remove(context.getApplicationContext().getSystemService(WindowManager.class), view);
    }

    private static int overlayType() {
        return WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
    }

    private static boolean add(WindowManager manager, View view,
            WindowManager.LayoutParams params) {
        try {
            manager.addView(view, params);
            return true;
        } catch (RuntimeException refused) {
            Log.w(TAG, "A window over the app was refused", refused);
            return false;
        }
    }

    private static void remove(WindowManager manager, View view) {
        if (manager == null || view == null) {
            return;
        }
        try {
            manager.removeView(view);
        } catch (RuntimeException alreadyGone) {
            Log.d(TAG, "A window over the app was already gone");
        }
    }
}
