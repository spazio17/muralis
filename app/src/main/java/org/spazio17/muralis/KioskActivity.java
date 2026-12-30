/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.StatusBarManager;
import android.app.admin.DevicePolicyManager;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.UserManager;
import android.provider.Settings;
import android.text.Html;
import android.text.InputType;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.RelativeSizeSpan;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.util.Log;
import android.webkit.ConsoleMessage;
import android.webkit.CookieManager;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

public final class KioskActivity extends Activity {
    private static final String TAG = "MuralisActivity";
    private static final long SUPERVISOR_INTERVAL_MS = 2_000L;
    private static final long SERVER_PROBE_INTERVAL_MS = 15_000L;
    private static final int SERVER_PROBE_TIMEOUT_MS = 5_000;
    /** A SeekBar reports every pixel of a drag, and each report is a settings write. */
    private static final long BRIGHTNESS_APPLY_DELAY_MS = 150L;
    private static final long FROZEN_PAGE_CHECK_INTERVAL_MS = 5 * 60 * 1_000L;
    private static final long OVERLAY_REFRESH_MS = 1_000L;
    private static final int REQUEST_PICTURE_READ = 21;
    private static final long LIVE_SETTING_SYNC_INTERVAL_MS = 5_000L;
    private static final int OVERLAY_TEXT_SP = 15;
    static final int ADMIN_ESCAPE_ZONE_DP = 96;

    /** A fully transparent answer counts as none. Rec. 601 weights. */
    private static final String PAGE_LUMINANCE_PROBE =
            "(function(){function c(e){if(!e)return null;"
            + "var m=getComputedStyle(e).backgroundColor"
            + ".match(/rgba?\\(([\\d.]+)[ ,]+([\\d.]+)[ ,]+([\\d.]+)"
            + "(?:[ ,\\/]+([\\d.]+%?))?\\)/);"
            + "if(!m)return null;"
            + "if(m[4]!==undefined&&parseFloat(m[4])===0)return null;"
            + "return 0.299*m[1]+0.587*m[2]+0.114*m[3];}"
            + "var v=c(document.body);if(v===null)v=c(document.documentElement);"
            + "return v===null?-1:Math.round(v);})()";
    /** A navigation bar is around 48 dp, a keyboard several hundred. */
    private static final int MIN_KEYBOARD_INSET_DP = 120;
    /** HttpAdminServer's own floor: below it the web admin refuses to bind. */
    private static final int MIN_HTTP_ADMIN_PASSWORD_LENGTH = 8;
    private static final long LOCK_TASK_SETTLE_MS = 750L;
    /**
     * A package on this list can be brought to the front over the kiosk and stays there, so neither
     * Settings nor the launcher belongs on it.
     */
    private String[] lockTaskPackages() {
        String chosen = KioskConfig.load(this).appLockPackage;
        return chosen.isEmpty() || getPackageManager().getLaunchIntentForPackage(chosen) == null
                ? new String[] {getPackageName()} : new String[] {getPackageName(), chosen};
    }

    /**
     * Once Muralis is the default HOME it wins the resolution, so the other handlers are asked for.
     */
    private String systemLauncherPackage() {
        Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
        android.content.pm.ResolveInfo resolved = getPackageManager().resolveActivity(home, 0);
        if (resolved != null && resolved.activityInfo != null
                && !getPackageName().equals(resolved.activityInfo.packageName)) {
            return resolved.activityInfo.packageName;
        }
        for (android.content.pm.ResolveInfo candidate
                : getPackageManager().queryIntentActivities(home, 0)) {
            if (candidate.activityInfo != null
                    && !getPackageName().equals(candidate.activityInfo.packageName)) {
                return candidate.activityInfo.packageName;
            }
        }
        return null;
    }
    private static final String UI_PREFERENCES = "kiosk_ui";
    private static final String CONFIGURATION_THEME = "configuration_theme";
    /** The older switch, light or not, read once to carry a choice over. */
    private static final String LIGHT_CONFIGURATION_THEME = "light_configuration_theme";
    private static final String THEME_SYSTEM = "system";
    private static final String THEME_LIGHT = "light";
    private static final String THEME_DARK = "dark";

    private WebView webView;
    private View blackout;
    private boolean filmOn;
    private static final long SCREENSAVER_TICK_MS = 1_000L;
    private ScreensaverPolicy.Stage screensaverStage = ScreensaverPolicy.Stage.DASHBOARD;
    private long screensaverSinceMs = android.os.SystemClock.uptimeMillis();
    private FrameLayout screensaverLayer;
    private WebView screensaverWebView;
    private String screensaverShowing;
    private String screensaverShowingDetail = "";
    private boolean asleep;
    /**
     * The showing Ambient is a preview: the touch that ends it goes back to the page it was started
     * from, not to the dashboard. Ends with Ambient; a remote stop or the display going dark drops
     * it.
     */
    private boolean screensaverPreview;
    private Runnable screensaverPreviewReturn;
    private boolean previewTouch;
    private TextView screensaverPreviewCaption;
    private PictureFrame pictureFrame;
    private java.util.List<PictureSources.Picture> pictureSet;
    private int pictureIndex;
    private int pictureCycles;
    private ScreensaverPolicy.Settings pictureSettings;
    private volatile int pictureGeneration;
    private final Runnable pictureAdvance = this::advancePicture;
    /**
     * A wake from sleep reaches this activity twice, from onResume and from the display.wake
     * broadcast, in either order; the second one must not undo what the first decided.
     */
    private long lastWakeDecisionMs = -WAKE_GRACE_MS;
    private static final long WAKE_GRACE_MS = 3_000L;
    private final Runnable screensaverClock = new Runnable() {
        @Override
        public void run() {
            tickScreensaver();
            mainHandler.postDelayed(this, SCREENSAVER_TICK_MS);
        }
    };
    private TextView statsOverlay;
    private TextView statsOverApp;
    private TextView identifyOverlay;
    private boolean identifyTouch;
    private boolean identifyOverApp;
    private boolean popupOverApp;
    private StatusLightFrame statusLightFrame;
    private String pageHome;
    private boolean touchedSinceHome;
    private boolean pageAway;
    private boolean webViewDark;
    private int webViewZoom;
    private static final long IDENTIFY_MS = 10_000L;
    private final Runnable identifyEnd = this::endIdentify;
    private TextView configStatsView;
    private TextView networkWaitLabel;
    private NetworkGate dashboardGate;
    private TextView brightnessModeNote;
    private int pendingBrightnessPercent = -1;
    private final RecoveryPolicy recovery = new RecoveryPolicy();
    private int dashboardRetries;
    private final ServerProbePolicy serverProbePolicy = new ServerProbePolicy();
    /** Main thread only. */
    private boolean serverProbeInFlight;
    /**
     * A probe verdict that was in flight across a load must not be recorded against a page it never
     * observed.
     */
    private int serverProbeGeneration;
    private KioskTheme statusChipTheme;
    private StatusIcon batteryIcon;
    private TextView batteryValue;
    private TextView addressValue;
    private TextView ramValue;
    private TextView cpuValue;
    private boolean kioskStopped;
    private boolean userInterfaceInitialized;
    private boolean unlockReceiverRegistered;
    private boolean configurationVisible;
    /** The change listener must not save its own echo, or two surfaces would ping-pong. */
    private boolean syncingLiveControls;
    private Runnable liveSettingSyncTask;
    private String connectionBaseline = "";
    /** Kept for the activity's life, since the client holds a service binding. */
    private ProBilling proBilling;
    /** Null on the dashboard: a WebView reflows itself, and rebuilding it would reload the page. */
    private Runnable currentScreen;
    private android.app.AppOpsManager.OnOpChangedListener writeSettingsWatch;
    private android.database.ContentObserver brightnessWatch;
    private boolean syncingBrightness;
    private boolean draggingBrightness;
    private boolean inFront;
    private boolean launcherHandoff;
    private int launcherHandoffGeneration;
    private int carriedScrollY = -1;
    private final java.util.List<EscapeSequence.Tap> escapeTaps = new java.util.ArrayList<>();
    /**
     * In this process's memory, never as an intent extra: the activity is exported as the home
     * screen, so any app could send an extra and leave the kiosk without the combination.
     */
    private static volatile String pendingEscape;
    private static volatile long pendingEscapeAt;

    static void handEscape(String which) {
        pendingEscapeAt = android.os.SystemClock.elapsedRealtime();
        pendingEscape = which;
    }
    /** In memory, never an extra, as pendingEscape. */
    private static volatile String remoteAsk;
    private static volatile long remoteAskAt;

    static void handRemote(String uiCommand) {
        remoteAskAt = android.os.SystemClock.elapsedRealtime();
        remoteAsk = uiCommand;
    }

    private void takeRemoteAsk() {
        String ask = remoteAsk;
        long at = remoteAskAt;
        remoteAsk = null;
        if (ask != null && android.os.SystemClock.elapsedRealtime() - at < 10_000L) {
            handleUiCommand(ask, -1, null);
        }
    }
    static final String ESCAPE_SETTINGS = "settings";
    static final String ESCAPE_LAUNCHER = "launcher";
    private long appLockOpenedAtMs;
    private int appLockQuickReturns;
    private final Runnable appLockOpen = this::openLockedApp;
    private boolean appGoneShowing;
    private boolean appLockPlate;
    private boolean appLockShowSystem;
    private View unreachable;
    private String unreachableFor;
    private boolean appLockScheduled;
    private boolean recorderVisible;
    private boolean recordingForLauncher;
    private boolean recordingForWizard;
    private boolean wizardVisible;
    private boolean dashboardPageIsLight;
    private final java.util.List<String> recordedZones = new java.util.ArrayList<>();
    private TextView recorderReadout;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Runnable brightnessApplyTask = () -> {
        if (pendingBrightnessPercent < 0) {
            return;
        }
        String problem = KioskService.applyBrightness(this, pendingBrightnessPercent);
        if (problem != null) {
            // Said out loud: a device without a light sensor has nothing that disables the slider,
            // so without the grant it would move and the panel would not.
            Log.w(TAG, "Brightness not applied: " + problem);
            Toast.makeText(this, "Brightness not applied: " + problem, Toast.LENGTH_LONG).show();
        } else {
            KioskService.publishTelemetrySoon(this);
        }
    };

    private void applyBrightnessEnabledState(SeekBar slider, TextView value, KioskTheme theme) {
        boolean sensorInCharge = KioskService.isAutoBrightnessOn(this);
        slider.setEnabled(!sensorInCharge);
        slider.setAlpha(sensorInCharge ? 0.4f : 1f);
        value.setAlpha(sensorInCharge ? 0.4f : 1f);
        int percent = KioskService.currentBrightnessPercent(this);
        if (percent >= 1) {
            slider.setProgress(percent);
        }
        value.setText(Math.max(1, slider.getProgress()) + "%");
        if (brightnessModeNote != null) {
            brightnessModeNote.setVisibility(
                    KioskService.hasLightSensor(this) ? View.VISIBLE : View.GONE);
            brightnessModeNote.setText(sensorInCharge
                    ? "Set by the light sensor." : "Set by hand.");
            brightnessModeNote.setTextColor(theme.subtext);
        }
    }

    /**
     * Never cancelled by a page callback: the WebView reports an HTTP 502 as onReceivedHttpError,
     * onPageStarted, onPageFinished, so a callback that cancels a timer would cancel the retry the
     * error had just scheduled.
     */
    private final Runnable dashboardSupervisor = new Runnable() {
        @Override
        public void run() {
            mainHandler.postDelayed(this, SUPERVISOR_INTERVAL_MS);
            superviseDashboard();
        }
    };

    /**
     * Catches a page that loaded but whose websocket or poll loop died, so it shows its last state
     * for ever; no callback fires for that.
     */
    private final Runnable frozenPageCheckTask = new Runnable() {
        @Override
        public void run() {
            mainHandler.postDelayed(this, FROZEN_PAGE_CHECK_INTERVAL_MS);
            checkForFrozenPage();
        }
    };

    private void checkForFrozenPage() {
        if (webView == null || kioskStopped) {
            return;
        }
        if (!recovery.settled()) {
            return;
        }
        WebView probed = webView;
        probed.evaluateJavascript(
                "(function(){if(!document.body){return '0|0';}"
                        + "return document.body.innerText.length+'|'"
                        + "+document.getElementsByTagName('*').length;})()",
                result -> onFrozenPageProbeResult(probed, result));
    }

    private void onFrozenPageProbeResult(WebView probed, String result) {
        if (webView != probed || result == null) {
            // The dashboard was replaced or torn down while the probe was in flight.
            return;
        }
        String fingerprint = unquoteJavascriptResult(result);
        if (recovery.recordFingerprint(fingerprint)) {
            long minutes = FROZEN_PAGE_CHECK_INTERVAL_MS
                    * RecoveryPolicy.FROZEN_PAGE_STALE_CHECKS_TO_TRIGGER / 60_000L;
            Log.w(TAG, "Dashboard content has not changed in " + minutes
                    + "m; treating it as frozen and reloading");
            recordLoadFailure("page appears frozen");
        }
    }

    /** evaluateJavascript's callback receives a JSON-quoted string. */
    private static String unquoteJavascriptResult(String result) {
        if (result.length() >= 2 && result.startsWith("\"") && result.endsWith("\"")) {
            return result.substring(1, result.length() - 1);
        }
        return result;
    }

    /**
     * Catches a server restarted underneath a loaded page: the page reconnects by itself, but parts
     * of it can stay on an error.
     */
    private final Runnable serverProbeTask = new Runnable() {
        @Override
        public void run() {
            mainHandler.postDelayed(this, SERVER_PROBE_INTERVAL_MS);
            probeDashboardServer();
        }
    };

    private void probeDashboardServer() {
        if (webView == null || kioskStopped || serverProbeInFlight) {
            return;
        }
        if (!recovery.settled()) {
            return;
        }
        String url = KioskConfig.load(this).dashboardUrl;
        if (url.isEmpty()) {
            return;
        }
        int generation = serverProbeGeneration;
        serverProbeInFlight = true;
        new Thread(() -> {
            boolean serverUp = probeServerOnce(url);
            mainHandler.post(() -> onServerProbeResult(generation, serverUp));
        }, "MuralisServerProbe").start();
    }

    private static boolean probeServerOnce(String url) {
        java.net.HttpURLConnection connection = null;
        try {
            connection = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
            connection.setConnectTimeout(SERVER_PROBE_TIMEOUT_MS);
            connection.setReadTimeout(SERVER_PROBE_TIMEOUT_MS);
            connection.setRequestMethod("HEAD");
            return ServerProbePolicy.statusMeansServerUp(connection.getResponseCode());
        } catch (Exception e) {
            return false;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private void onServerProbeResult(int generation, boolean serverUp) {
        serverProbeInFlight = false;
        if (webView == null || kioskStopped) {
            return;
        }
        // The page this verdict describes is gone. Recording it could make the new page's first
        // healthy probe read as a recovery and reload a page that was never down.
        if (generation != serverProbeGeneration || !recovery.settled()) {
            return;
        }
        if (serverProbePolicy.recordResult(serverUp)) {
            Log.w(TAG, "Dashboard server is back after an outage; reloading");
            recordLoadFailure("server restored after an outage");
        }
    }

    private void resetServerProbeTracking() {
        serverProbePolicy.reset();
        serverProbeGeneration++;
    }

    private final Runnable overlayTask = new Runnable() {
        @Override
        public void run() {
            boolean anythingToRepaint = false;
            if (statsOverlay != null) {
                boolean covered = screensaverShowing != null
                        && !ScreensaverPolicy.DIM.equals(screensaverShowing);
                boolean enabled = KioskConfig.statsOverlayEnabled(KioskActivity.this) && !covered;
                statsOverlay.setVisibility(enabled ? View.VISIBLE : View.GONE);
                if (enabled) {
                    statsOverlay.setText(renderOverlay());
                }
                anythingToRepaint = true;
            }
            syncStatsOverApp();
            if (statsOverApp != null) {
                anythingToRepaint = true;
            }
            if (configStatsView != null) {
                configStatsView.setText(renderOverlay(currentTheme().light));
                anythingToRepaint = true;
            }
            if (updateStatusChip()) {
                anythingToRepaint = true;
            }
            if (repaintSensors()) {
                anythingToRepaint = true;
            }
            if (repaintSummaries()) {
                anythingToRepaint = true;
            }
            if (checkLists()) {
                anythingToRepaint = true;
            }
            if (anythingToRepaint) {
                // One tick at a time: a page drawn again from this run has posted the tick for
                // itself, and two would then each repaint every second.
                mainHandler.removeCallbacks(this);
                mainHandler.postDelayed(this, OVERLAY_REFRESH_MS);
            }
        }
    };

    private final BroadcastReceiver controlReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            handleUiCommand(
                    intent.getStringExtra(KioskActions.EXTRA_COMMAND),
                    intent.getIntExtra(KioskActions.EXTRA_BRIGHTNESS, -1),
                    intent.getStringExtra(KioskActions.EXTRA_URL),
                    intent.getStringExtra(KioskActions.EXTRA_DISPLAY_OFF_METHOD));
        }
    };

    private final BroadcastReceiver unlockReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (Intent.ACTION_USER_UNLOCKED.equals(intent.getAction())) {
                initializeUserInterface();
                unregisterReceiver(this);
                unlockReceiverRegistered = false;
            }
        }
    };

    // UnspecifiedRegisterReceiverFlag suppressed: the unflagged call is taken only below API 33,
    // where the flag does not exist. Lint does not follow the branch.
    @Override
    @android.annotation.SuppressLint("UnspecifiedRegisterReceiverFlag")
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        // First: the service's supervisor relaunches the dashboard when no instance exists, and
        // must not do so over one that is halfway through onCreate.
        KioskRuntimeState.publishDashboardAlive(true);
        mainHandler.postDelayed(screensaverClock, SCREENSAVER_TICK_MS);
        // The platform's own focused shade is too faint on a TV, so the control in focus wears a
        // ring.
        if (!KioskConfig.hasTouchscreen(this)) {
            getWindow().getDecorView().getViewTreeObserver().addOnGlobalFocusChangeListener(
                    (was, now) -> {
                        if (was != null && was.getForeground() instanceof FocusRing) {
                            was.setForeground(null);
                        }
                        if (wantsFocusRing(now)) {
                            now.setForeground(new FocusRing(currentTheme().accent, dp(3)));
                        }
                    });
        }
        // Every layout pass, so no screen has to remember the frame; the check reads memory only
        // and changes nothing when nothing changed.
        getWindow().getDecorView().getViewTreeObserver()
                .addOnGlobalLayoutListener(() -> {
                    syncStatusLight();
                    if (Popup.pending != null && popupView == null && !configurationVisible) {
                        mainHandler.post(this::showPendingPopup);
                    }
                    if (inFront && !appLockScheduled && lockedAppToOpen() != null) {
                        scheduleLockedApp();
                    }
                });
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        // A wall panel has nothing to protect behind a lock screen, and after a reboot the
        // dashboard would sit behind it.
        showWhenLocked();
        watchForRevealedSystemBars();
        keepDisplayAwake();
        // An edge swipe can still reveal the system bars; nothing public stops that. Lock task
        // removes Home and Overview, setStatusBarDisabled the shade, and Back is inert, so a
        // revealed bar has nothing working on it.
        enterImmersiveMode();
        applyOrientation();
        requestNotificationPermissionIfNeeded();
        keepBackInert();
        // A receiver registered here is exported on every Android without RECEIVER_NOT_EXPORTED
        // (API 33), so any app could otherwise send UI_CONTROL. The signature permission guards it
        // on every version; the flag stays because API 34 throws without one.
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(controlReceiver, new IntentFilter(KioskActions.UI_CONTROL),
                    KioskActions.PERMISSION_UI_CONTROL, null, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(controlReceiver, new IntentFilter(KioskActions.UI_CONTROL),
                    KioskActions.PERMISSION_UI_CONTROL, null);
        }
        KioskService.start(this);

        UserManager users = getSystemService(UserManager.class);
        if (users != null && !users.isUserUnlocked()) {
            View waiting = new View(this);
            waiting.setBackgroundColor(Color.BLACK);
            setContentView(waiting);
            registerReceiver(unlockReceiver, new IntentFilter(Intent.ACTION_USER_UNLOCKED));
            unlockReceiverRegistered = true;
            return;
        }
        initializeUserInterface();
    }

    private void initializeUserInterface() {
        if (userInterfaceInitialized) {
            return;
        }
        userInterfaceInitialized = true;
        // No hand-off to Android's setup wizard: Muralis becomes HOME only once it is installed and
        // provisioned, after setup has finished.
        KioskConfig config = KioskConfig.load(this);
        // The wizard outranks everything: without both combinations there is no way out, so nothing
        // may put a window in front of it.
        if (!config.wayOutReady()) {
            showFirstStartWizard();
            return;
        }
        startProBilling();
        if (config.dashboardUrl.isEmpty() && config.appLockPackage.isEmpty()) {
            showConfiguration(config);
        } else {
            showDashboard(config.dashboardUrl);
        }
    }

    /**
     * After the user unlock, because Play cannot answer for a locked user. Never before the
     * first-start wizard: nobody should meet a Google screen before there is a way out.
     */
    private void startProBilling() {
        if (proBilling == null) {
            proBilling = new ProBilling(this);
        }
        proBilling.refresh();
    }

    private void keepDisplayAwake() {
        DevicePolicyManager policy = getSystemService(DevicePolicyManager.class);
        boolean deviceOwner = policy != null && policy.isDeviceOwnerApp(getPackageName());
        Log.i(TAG, "Display stays awake via FLAG_KEEP_SCREEN_ON"
                + (deviceOwner ? " plus device-owner stay-on-while-plugged-in"
                        : "; NOT device owner, so the panel will sleep whenever Muralis is not in "
                                + "front"));
    }

    private boolean dashboardChangedAway;

    @Override
    protected void onResume() {
        super.onResume();
        takeRemoteAsk();
        KioskService.foregroundTypesSoon(this);
        if (orientationPending) {
            orientationPending = false;
            applyOrientation();
        }
        inFront = true;
        KioskRuntimeState.publishActivityInFront(true);
        if (dashboardChangedAway) {
            dashboardChangedAway = false;
            if (!configurationVisible) {
                applyKioskPolicy();
                showDashboard(KioskConfig.load(this).dashboardUrl);
            }
        }
        if (AppLock.appUp || AppLock.opening) {
            boolean quick = !AppLock.calledForward
                    && android.os.SystemClock.elapsedRealtime() - appLockOpenedAtMs < 5_000L;
            appLockQuickReturns = quick ? appLockQuickReturns + 1 : 0;
        }
        AppLock.appUp = false;
        AppLock.opening = false;
        AppLock.calledForward = false;
        AppLock.hideOverWindows(this);
        syncStatsOverApp();
        if (scanAfterResume) {
            scanAfterResume = false;
            if (configurationVisible) {
                showAddPanelScanner();
            }
        }
        // Every Muralis screen is full screen, the settings included: a navigation bar would hand
        // anyone at the panel a Back button.
        enterImmersiveMode();
        // Not while a launcher hand-over is pending: the keyguard's dismissal resumes this activity
        // for a moment, and pinning again would stop the hand-over.
        if (!launcherHandoff) {
            applyKioskPolicy();
        }
        if (webView != null) {
            webView.onResume();
        }
        // Google's guide asks for this in onResume: closing the purchase sheet resumes the
        // activity, so a purchase is confirmed at once.
        if (proBilling != null) {
            proBilling.refresh();
        }
        applyNfcReader();
        // Here and not in the watcher's callback, because this screen applies lock task as it is
        // built, which needs this task in the foreground.
        if (overlayWatch != null && AppLock.canDrawOver(this)) {
            stopWatchingOverlay();
            if (configurationVisible && currentScreen != null) {
                redrawInPlace(currentScreen);
            }
        }
        if (writeSettingsWatch != null && configurationVisible && currentScreen != null
                && KioskService.canWriteSystemSettings(this)) {
            stopWatchingWriteSettings();
            redrawInPlace(currentScreen);
        }
        PowerManager power = getSystemService(PowerManager.class);
        if (asleep && (power == null || power.isInteractive())) {
            // The screen came back by the power button or a remote wake; the display.wake broadcast
            // may follow, and both paths end in the same decision, once.
            asleep = false;
            onDisplayWoke();
        } else if (!asleep && screensaverStage == ScreensaverPolicy.Stage.DASHBOARD) {
            screensaverSinceMs = android.os.SystemClock.uptimeMillis();
        }
        scheduleLockedApp();
        if (!configurationVisible && !wizardVisible && !recorderVisible
                && (appGoneShowing != appLockGone() || appLockPlate != appLockOn())) {
            showDashboard(KioskConfig.load(this).dashboardUrl);
        }
    }

    @Override
    public boolean dispatchKeyEvent(android.view.KeyEvent event) {
        int code = event.getKeyCode();
        if ((code == android.view.KeyEvent.KEYCODE_VOLUME_UP
                || code == android.view.KeyEvent.KEYCODE_VOLUME_DOWN
                || code == android.view.KeyEvent.KEYCODE_VOLUME_MUTE)
                && KioskConfig.volumeButtonsDisabled(this)) {
            return true;
        }
        // No app may depend on a TV remote's Menu button (Google's TV-DM), so Back held opens the
        // settings too.
        boolean tvWayIn = !KioskConfig.hasTouchscreen(this) && !configurationVisible
                && !recorderVisible && !wizardVisible;
        if ((code == android.view.KeyEvent.KEYCODE_MENU
                || code == android.view.KeyEvent.KEYCODE_SETTINGS) && tvWayIn) {
            if (event.getAction() == android.view.KeyEvent.ACTION_UP) {
                escapeMatched(false);
            }
            return true;
        }
        if (code == android.view.KeyEvent.KEYCODE_BACK && backHeldFired) {
            // The hold opened the settings: its remaining repeats and its release are not also a
            // Back.
            if (event.getAction() == android.view.KeyEvent.ACTION_UP) {
                backHeldFired = false;
            }
            return true;
        }
        if (code == android.view.KeyEvent.KEYCODE_BACK && tvWayIn
                && event.getAction() == android.view.KeyEvent.ACTION_DOWN
                && event.getEventTime() - event.getDownTime() >= BACK_HOLD_MS) {
            backHeldFired = true;
            escapeMatched(false);
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    private static final long BACK_HOLD_MS = 3_000L;
    private boolean backHeldFired;

    @Override
    protected void onPause() {
        closeQrFull();
        inFront = false;
        KioskRuntimeState.publishActivityInFront(false);
        mainHandler.removeCallbacks(appLockOpen);
        appLockScheduled = false;
        if (AppLock.opening) {
            AppLock.opening = false;
            AppLock.appUp = true;
            AppLock.lastTouchUptimeMs = android.os.SystemClock.uptimeMillis();
            AppLock.showOverWindows(this);
            mainHandler.removeCallbacks(overlayTask);
            mainHandler.post(overlayTask);
        }
        applyNfcReader();
        scanAfterResume = scanner != null;
        stopScanner();
        // A bar disabled while nothing is pinned is a tablet nobody can use.
        disableStatusBarIfPinned();
        // Do not call WebView.onPause(): the page's JavaScript and WebSocket stay alive while the
        // display is off.
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        KioskRuntimeState.publishDashboardAlive(false);
        mainHandler.removeCallbacksAndMessages(null);
        if (statsOverApp != null) {
            AppLock.removeOver(this, statsOverApp);
            statsOverApp = null;
        }
        // No screen means no operator screen, or the pressure rebuild would stay deferred until the
        // app returns.
        KioskRuntimeState.publishOperatorOnScreen(false);
        releaseKioskPolicy();
        stopWatchingWriteSettings();
        stopWatchingBrightness();
        stopWatchingOverlay();
        AppLock.hideOverWindows(this);
        unregisterReceiver(controlReceiver);
        if (unlockReceiverRegistered) {
            unregisterReceiver(unlockReceiver);
            unlockReceiverRegistered = false;
        }
        if (proBilling != null) {
            proBilling.release();
            proBilling = null;
        }
        if (appLogThread != null) {
            appLogThread.quitSafely();
            appLogThread = null;
        }
        destroyWebView();
        super.onDestroy();
    }

    /**
     * Lock task has no feature flag for Back, so making it inert is the only way to stop a revealed
     * bar from being a way out. Never webView.goBack(), which would let anyone walk the dashboard's
     * history.
     */
    // GestureBackNavigation suppressed: lint asks for AndroidX's OnBackPressedDispatcher, which
    // this project does not use. This override covers below API 33, keepBackInert() from 33 on;
    // removing either reopens Back.
    @Override
    @SuppressWarnings("deprecation")
    @android.annotation.SuppressLint("GestureBackNavigation")
    public void onBackPressed() {
        // Below API 33 this is the only hook, so the decision lives here and in the
        // OnBackInvokedCallback both.
        if (putKeyboardAway() || closeQrFull() || isDeviceOwner()) {
            return;
        }
        if (!navigateBack()) {
            super.onBackPressed();
        }
    }

    /**
     * Called after every change of configurationVisible, recorderVisible and wizardVisible; not
     * derived in applyKioskPolicy(), because some screens set the flags after calling it.
     */
    private void publishOperatorScreenState() {
        KioskRuntimeState.publishOperatorOnScreen(
                configurationVisible || recorderVisible || wizardVisible);
        KioskRuntimeState.publishWizardOnScreen(wizardVisible);
        KioskRuntimeState.publishRecorderOnScreen(recorderVisible);
        applyBarIconContrast();
    }

    private void runPrecheck(EditText field, KioskTheme theme,
            java.util.function.Supplier<SettingProbe.Verdict> probe) {
        // Tagged with the field's generation, so a slow probe on a dead host cannot repaint a value
        // corrected since.
        int generation = precheckGeneration.merge(field, 1, Integer::sum);
        new Thread(() -> {
            SettingProbe.Verdict verdict = probe.get();
            mainHandler.post(() -> {
                Integer current = precheckGeneration.get(field);
                if (field.isAttachedToWindow() && current != null && current == generation) {
                    outlineField(field, theme, verdict.ok ? theme.ok : theme.bad, 2);
                }
            });
        }, "MuralisPrecheck").start();
    }

    private final java.util.Map<EditText, Integer> precheckGeneration =
            new java.util.IdentityHashMap<>();

    private void clearPrecheck(EditText field, KioskTheme theme) {
        precheckGeneration.merge(field, 1, Integer::sum);
        outlineField(field, theme, theme.border, 1);
    }

    private void paintCertificate(LinearLayout choice, TextView note, LinearLayout delete,
            KioskTheme theme) {
        KioskConfig config = KioskConfig.certificateFacts(this);
        String state = AdminCertificate.stateKey(config);
        if (state.equals(choice.getTag())) {
            return;
        }
        choice.setTag(state);
        boolean kept = !config.httpUploadSha256.isEmpty();
        boolean listening = KioskRuntimeState.httpAdminListening();
        boolean secure = KioskRuntimeState.httpAdminSecure();
        String problem = KioskRuntimeState.httpAdminCertificateProblem();
        note.setVisibility(listening ? View.VISIBLE : View.GONE);
        note.setTextColor(secure ? theme.subtext : theme.bad);
        note.setText(secure ? AdminCertificate.FINGERPRINT_SENTENCE
                : AdminCertificate.CLOSED_WITHOUT_TLS_SENTENCE);
        choice.removeAllViews();
        LinearLayout.LayoutParams captionParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        captionParams.topMargin = dp(14);
        choice.addView(fieldCaption(theme, "Certificate"), captionParams);
        RadioGroup group = new RadioGroup(this);
        radioChoice(theme, group, "This panel's own", KioskConfig.CERTIFICATE_OWN);
        RadioButton uploaded = radioChoice(theme, group, "Uploaded",
                KioskConfig.CERTIFICATE_UPLOADED);
        android.text.SpannableStringBuilder label = new android.text.SpannableStringBuilder("Uploaded\n");
        int start = label.length();
        label.append(AdminCertificate.uploadLine(config, System.currentTimeMillis()));
        label.setSpan(new android.text.style.AbsoluteSizeSpan(14, true), start, label.length(),
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        label.setSpan(new android.text.style.ForegroundColorSpan(
                AdminCertificate.uploadExpired(config, System.currentTimeMillis())
                        ? theme.bad : theme.subtext), start,
                label.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        uploaded.setText(label);
        uploaded.setEnabled(kept);
        uploaded.setAlpha(kept ? 1f : 0.38f);
        if (!kept) {
            uploaded.setTooltipText(AdminCertificate.NOTHING_UPLOADED_HERE);
            uploaded.setContentDescription("Uploaded. " + AdminCertificate.NOTHING_UPLOADED_HERE);
        }
        checkRadioIfChanged(group, config.httpCertificate);
        group.setOnCheckedChangeListener((radios, checkedId) -> {
            View checked = radios.findViewById(checkedId);
            if (checked == null || syncingLiveControls) {
                return;
            }
            String value = (String) checked.getTag();
            String refusal = KioskConfig.checkHttpCertificate(this, value);
            if (refusal != null) {
                Toast.makeText(this, "Not saved: " + refusal + ".", Toast.LENGTH_LONG).show();
                choice.setTag(null);
                paintCertificate(choice, note, delete, theme);
                return;
            }
            applyLiveSetting(editor -> editor.httpCertificate(value));
            KioskService.reloadAdminCertificate();
        });
        choice.addView(group, matchWrapClose());
        if (!problem.isEmpty()) {
            TextView why = new FlushText(this);
            why.setTextColor(theme.bad);
            why.setTextSize(12);
            why.setText(AdminCertificate.notServedSentence(problem, secure));
            choice.addView(why, matchWrapClose());
        }
        delete.removeAllViews();
        if (kept) {
            Button remove = dangerOutlinedButton(theme, "Delete");
            String asked = config.httpUploadSha256;
            remove.setOnClickListener(view -> {
                Runnable back = currentScreen;
                Runnable settings = back != null ? back
                        : () -> showConfiguration(KioskConfig.load(this));
                confirmDelete(AdminCertificate.mainName(config), AdminCertificate.DELETE_CONSEQUENCE,
                        () -> {
                            // It can wait for a Keystore round trip and ends in a blocking write.
                            new Thread(() -> {
                                String refusal = AdminCertificate.removeUpload(this, asked);
                                if (refusal == null) {
                                    KioskService.reloadAdminCertificate();
                                    KioskService.publishTelemetrySoon(this);
                                }
                                mainHandler.post(() -> {
                                    settings.run();
                                    if (refusal != null) {
                                        Toast.makeText(this, "Not deleted: " + refusal + ".",
                                                Toast.LENGTH_LONG).show();
                                    }
                                });
                            }, "MuralisCertificateDelete").start();
                        },
                        settings);
            });
            LinearLayout.LayoutParams deleteParams = matchWrap();
            deleteParams.topMargin = dp(8);
            delete.addView(buttonRow(remove), deleteParams);
        }
    }

    private void refreshWebAdminControls(Button toggle, TextView httpState,
            TextView fingerprintView, KioskTheme theme) {
        boolean enabled = KioskConfig.webAdminEnabled(this);
        toggle.setText(enabled ? "Turn web admin off" : "Turn web admin on");
        // In a block of its own: 95 characters with no space to break at.
        String fingerprint = KioskRuntimeState.httpAdminFingerprint();
        boolean showFingerprint = KioskRuntimeState.httpAdminListening() && !fingerprint.isEmpty();
        fingerprintView.setVisibility(showFingerprint ? View.VISIBLE : View.GONE);
        if (showFingerprint) {
            fingerprintView.setText(fingerprint);
        }
        if (KioskRuntimeState.httpAdminListening()) {
            SystemStats.RuntimeFacts httpFacts = KioskRuntimeState.lastFacts();
            String address = httpFacts == null ? "" : httpFacts.ipAddress;
            if (address.isEmpty()) {
                httpState.setTextColor(theme.warn);
                httpState.setText("Web admin is on, port " + KioskRuntimeState.httpAdminPort()
                        + ", but this device has no network connection");
            } else {
                httpState.setTextColor(theme.ok);
                httpState.setText("Listening at " + KioskRuntimeState.httpAdminScheme() + address
                        + ":" + KioskRuntimeState.httpAdminPort());
            }
        } else if (!enabled) {
            httpState.setTextColor(theme.subtext);
            httpState.setText("Web admin disabled");
        } else if ("port unavailable".equals(KioskRuntimeState.httpAdminDownReason())) {
            httpState.setTextColor(theme.warn);
            httpState.setText("Not listening, port " + KioskRuntimeState.httpAdminPort()
                    + " is unavailable");
        } else {
            httpState.setTextColor(theme.warn);
            httpState.setText("Not listening, set a password of at least "
                    + MIN_HTTP_ADMIN_PASSWORD_LENGTH + " characters");
        }
    }

    private boolean navigateBack() {
        if (recorderVisible) {
            recorderVisible = false;
            if (recordingForWizard) {
                showFirstStartWizard();
            } else {
                showEscapeSequences(KioskConfig.load(this));
            }
            return true;
        }
        if (wizardVisible) {
            // Until the combinations exist the wizard is this app's home state: leaving would
            // reveal a kiosk with no way out.
            return true;
        }
        if (screensaverPreview && screensaverShowing != null) {
            endPreview("back");
            return true;
        }
        if (configurationVisible && pageBack != null) {
            // A box that stores on blur stores first, or the page above is built from the old
            // value.
            View focused = getCurrentFocus();
            if (focused != null) {
                focused.clearFocus();
            }
            pageBack.run();
            return true;
        }
        if (configurationVisible) {
            String url = KioskConfig.load(this).dashboardUrl;
            if (url.isEmpty()) {
                return false;
            }
            showDashboard(url);
            return true;
        }
        return false;
    }

    /**
     * From API 33 this app's Back callback outranks the keyboard's own. Below API 30 there is no
     * way to ask, and none needed: the keyboard takes Back first.
     */
    private boolean putKeyboardAway() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return false;
        }
        android.view.WindowInsets insets = getWindow().getDecorView().getRootWindowInsets();
        if (insets == null || !insets.isVisible(android.view.WindowInsets.Type.ime())) {
            return false;
        }
        // The box lets go of the focus first, so one that stores itself on blur does.
        hideKeyboardIfShown();
        getWindow().getInsetsController().hide(android.view.WindowInsets.Type.ime());
        return true;
    }

    /**
     * From API 33, with predictive back, the framework goes through OnBackInvokedDispatcher and no
     * longer calls onBackPressed, so Back would work again.
     */
    private void keepBackInert() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.TIRAMISU) {
            return;
        }
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_OVERLAY,
                () -> {
                    if (putKeyboardAway() || closeQrFull()) {
                        return;
                    }
                    if (isDeviceOwner()) {
                        return;
                    }
                    // A registered callback consumes the gesture whatever it does, so finishing has
                    // to be explicit here.
                    if (!navigateBack()) {
                        finish();
                    }
                });
    }

    /**
     * No FLAG_TURN_SCREEN_ON: every relaunch of this activity, the nightly restart included, would
     * switch the panel on.
     */
    @SuppressWarnings("deprecation")
    private void showWhenLocked() {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true);
        } else {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                    | WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD);
        }
    }

    /**
     * The manifest's configChanges keeps Android from recreating this activity. Not recreate():
     * this activity is HOME and holds lock task.
     */
    @Override
    public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        Runnable redraw = currentScreen;
        if (redraw == null) {
            return;
        }
        // Posted: getConfiguration() is updated before this callback, but the window has not been
        // resized yet.
        mainHandler.post(() -> {
            if (currentScreen == redraw) {
                redrawInPlace(redraw);
            }
        });
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        if (identifyTouch && action != MotionEvent.ACTION_DOWN) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                identifyTouch = false;
            }
            return true;
        }
        if (previewTouch && action != MotionEvent.ACTION_DOWN) {
            // At the lift, not the touch down, since a cancel is the system taking the touch for
            // its Back gesture, which ends the preview itself. In a kiosk Back does nothing, so
            // there the cancel ends it.
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                previewTouch = false;
                boolean ends = action == MotionEvent.ACTION_UP || isDeviceOwner();
                if (ends && screensaverPreview && screensaverShowing != null) {
                    endPreview("touch");
                }
            }
            return true;
        }
        if (action == MotionEvent.ACTION_DOWN) {
            previewTouch = false;
            identifyTouch = false;
            tapAwayFromBox = false;
            // Screen coordinates, because cornerZoneAt compares against the content view's position
            // on screen; getX/getY are off by the system bars.
            String zone = cornerZoneAt(event.getRawX(), event.getRawY());
            if (recorderVisible) {
                if (zone != null) {
                    recordZone(zone);
                }
                return super.dispatchTouchEvent(event);
            }
            if (identifyOverlay != null && !identifyOverApp) {
                endIdentify();
                identifyTouch = true;
                if (zone != null) {
                    handleEscapeTap(zone, event.getEventTime());
                }
                return true;
            }
            EspHomeServer.touched();
            // A touch proves the screen is on: a sleep that never darkened must not leave Ambient's
            // clock blocked.
            asleep = false;
            if (screensaverStage == ScreensaverPolicy.Stage.DASHBOARD) {
                screensaverSinceMs = event.getEventTime();
            }
            if (!configurationVisible) {
                touchedSinceHome = true;
            }
            if (screensaverShowing != null) {
                if (screensaverPreview) {
                    previewTouch = true;
                    return true;
                }
                stopScreensaver("touch");
                if (zone != null) {
                    handleEscapeTap(zone, event.getEventTime());
                }
                return true;
            }
            // Consumed: the first touch must not also press whatever sits under the finger.
            if (filmOn) {
                handleUiCommand("display.wake", -1, null);
                return true;
            }
            // Not gated on configurationVisible: the way out works from every screen, the settings
            // included.
            if (zone != null && handleEscapeTap(zone, event.getEventTime())) {
                return true;
            }
            // After the corner tap, which may just have opened the PIN prompt: the lift must not
            // close its keyboard.
            tapAwayFromBox = configurationVisible && outsideFocusedBox(event);
        }
        if (tapAwayFromBox && action == MotionEvent.ACTION_UP) {
            tapAwayFromBox = false;
            hideKeyboardIfShown();
        }
        if (overlayTouch(event)) {
            return true;
        }
        return super.dispatchTouchEvent(event);
    }

    private Runnable overlayPickUp;
    private boolean overlayDragging;
    private float overlayDownX;
    private float overlayDownY;
    private float overlayGrabDx;
    private float overlayGrabDy;

    private boolean overlayTouch(MotionEvent event) {
        TextView block = statsOverlay;
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                if (block == null || !block.isShown() || !touchInside(block, event)) {
                    return false;
                }
                overlayDownX = event.getRawX();
                overlayDownY = event.getRawY();
                final long downTime = event.getDownTime();
                overlayPickUp = () -> pickUpOverlay(downTime);
                // A little before the platform's long press, so the page gets its cancel before its
                // own long press can open a menu.
                mainHandler.postDelayed(overlayPickUp,
                        android.view.ViewConfiguration.getLongPressTimeout() * 4L / 5);
                return false;
            }
            case MotionEvent.ACTION_POINTER_DOWN:
                cancelOverlayPickUp();
                return overlayDragging;
            case MotionEvent.ACTION_MOVE: {
                if (overlayDragging) {
                    moveOverlay(event.getRawX(), event.getRawY());
                    return true;
                }
                if (overlayPickUp != null) {
                    float slop = android.view.ViewConfiguration.get(this).getScaledTouchSlop();
                    if (Math.hypot(event.getRawX() - overlayDownX,
                            event.getRawY() - overlayDownY) > slop) {
                        cancelOverlayPickUp();
                    }
                }
                return false;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                cancelOverlayPickUp();
                if (overlayDragging) {
                    overlayDragging = false;
                    dropOverlay();
                    return true;
                }
                return false;
            }
            default:
                return overlayDragging;
        }
    }

    private static boolean touchInside(View view, MotionEvent event) {
        int[] origin = new int[2];
        view.getLocationOnScreen(origin);
        float x = event.getRawX();
        float y = event.getRawY();
        return x >= origin[0] && x <= origin[0] + view.getWidth()
                && y >= origin[1] && y <= origin[1] + view.getHeight();
    }

    private void cancelOverlayPickUp() {
        if (overlayPickUp != null) {
            mainHandler.removeCallbacks(overlayPickUp);
            overlayPickUp = null;
        }
    }

    private void pickUpOverlay(long downTime) {
        overlayPickUp = null;
        TextView block = statsOverlay;
        if (block == null || !block.isShown()) {
            return;
        }
        overlayDragging = true;
        // Told that the touch is over, so the page neither scrolls nor opens a menu while the block
        // moves.
        MotionEvent cancel = MotionEvent.obtain(downTime, android.os.SystemClock.uptimeMillis(),
                MotionEvent.ACTION_CANCEL, overlayDownX, overlayDownY, 0);
        super.dispatchTouchEvent(cancel);
        cancel.recycle();
        block.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
        // Pinned by its top left: laid out from the right, every line that grows or shrinks would
        // move the block under the hand.
        FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) block.getLayoutParams();
        params.gravity = Gravity.TOP | Gravity.START;
        params.setMargins(block.getLeft(), block.getTop(), 0, 0);
        block.setLayoutParams(params);
        block.animate().scaleX(OVERLAY_LIFT).scaleY(OVERLAY_LIFT).alpha(0.85f).setDuration(120)
                .start();
        int[] origin = new int[2];
        block.getLocationOnScreen(origin);
        overlayGrabDx = overlayDownX - origin[0];
        overlayGrabDy = overlayDownY - origin[1];
    }

    private static final float OVERLAY_LIFT = 1.04f;

    private void moveOverlay(float rawX, float rawY) {
        TextView block = statsOverlay;
        if (block == null || !(block.getParent() instanceof View)) {
            return;
        }
        View parent = (View) block.getParent();
        int[] origin = new int[2];
        parent.getLocationOnScreen(origin);
        float growX = block.getWidth() * (OVERLAY_LIFT - 1) / 2;
        float growY = block.getHeight() * (OVERLAY_LIFT - 1) / 2;
        float left = Math.max(growX, Math.min(parent.getWidth() - block.getWidth() - growX,
                rawX - overlayGrabDx - origin[0]));
        float top = Math.max(growY, Math.min(parent.getHeight() - block.getHeight() - growY,
                rawY - overlayGrabDy - origin[1]));
        block.setTranslationX(left - block.getLeft());
        block.setTranslationY(top - block.getTop());
    }

    private void dropOverlay() {
        TextView block = statsOverlay;
        if (block == null || !(block.getParent() instanceof View)) {
            return;
        }
        View parent = (View) block.getParent();
        float left = block.getLeft() + block.getTranslationX();
        float top = block.getTop() + block.getTranslationY();
        boolean right = left + block.getWidth() / 2f > parent.getWidth() / 2f;
        boolean bottom = top + block.getHeight() / 2f > parent.getHeight() / 2f;
        float gapX = right ? parent.getWidth() - left - block.getWidth() : left;
        float gapY = bottom ? parent.getHeight() - top - block.getHeight() : top;
        float x = parent.getWidth() <= 0 ? 0 : gapX / parent.getWidth();
        float y = parent.getHeight() <= 0 ? 0 : gapY / parent.getHeight();
        KioskConfig.edit(this).statsOverlayPlace(right, bottom,
                Math.max(0f, Math.min(1f, x)), Math.max(0f, Math.min(1f, y))).apply();
        block.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(120).start();
        block.setTranslationX(0);
        block.setTranslationY(0);
        placeStatsOverlay();
    }

    private boolean tapAwayFromBox;

    /**
     * At the lift, because the system's Back gesture cancels the touch and puts the keyboard away
     * itself. Judged where the touch goes down, so a drag that starts in the box does not close it.
     */
    private boolean outsideFocusedBox(MotionEvent event) {
        View focused = getCurrentFocus();
        if (!(focused instanceof EditText)) {
            return false;
        }
        int[] origin = new int[2];
        focused.getLocationOnScreen(origin);
        float x = event.getRawX();
        float y = event.getRawY();
        return x < origin[0] || x > origin[0] + focused.getWidth()
                || y < origin[1] || y > origin[1] + focused.getHeight();
    }


    /**
     * Against the content view, in screen coordinates, as the recorder draws its targets: where the
     * system bars are visible, the decor view is a different rectangle.
     */
    private String cornerZoneAt(float x, float y) {
        View content = findViewById(android.R.id.content);
        if (content == null || content.getWidth() == 0 || content.getHeight() == 0) {
            return null;
        }
        int[] origin = new int[2];
        content.getLocationOnScreen(origin);
        x -= origin[0];
        y -= origin[1];
        if (x < 0 || y < 0 || x > content.getWidth() || y > content.getHeight()) {
            return null;
        }
        int zone = dp(ADMIN_ESCAPE_ZONE_DP);
        Rect overlap = systemBarOverlap();
        boolean left = x <= overlap.left + zone;
        boolean right = x >= content.getWidth() - overlap.right - zone;
        boolean top = y <= overlap.top + zone;
        boolean bottom = y >= content.getHeight() - overlap.bottom - zone;
        if (left && top) {
            return EscapeSequence.TOP_LEFT;
        }
        if (right && top) {
            return EscapeSequence.TOP_RIGHT;
        }
        if (left && bottom) {
            return EscapeSequence.BOTTOM_LEFT;
        }
        if (right && bottom) {
            return EscapeSequence.BOTTOM_RIGHT;
        }
        return null;
    }

    private boolean handleEscapeTap(String zone, long eventTimeMs) {
        List<EscapeSequence.Tap> trimmed = EscapeSequence.trim(
                escapeTaps, eventTimeMs, EscapeSequence.MAX_GAP_MS, EscapeSequence.MAX_LENGTH);
        escapeTaps.clear();
        escapeTaps.addAll(trimmed);
        escapeTaps.add(new EscapeSequence.Tap(zone, eventTimeMs));

        KioskConfig config = KioskConfig.load(this);
        List<String> toLauncher = EscapeSequence.parse(config.launcherSequence);
        List<String> toSettings = EscapeSequence.parse(config.settingsSequence);

        // Longer first: if one combination is a suffix of the other, the more specific one wins.
        boolean launcherLonger = toLauncher.size() >= toSettings.size();
        for (int pass = 0; pass < 2; pass++) {
            boolean checkLauncher = (pass == 0) == launcherLonger;
            List<String> sequence = checkLauncher ? toLauncher : toSettings;
            if (EscapeSequence.matchesTail(escapeTaps, sequence, EscapeSequence.MAX_GAP_MS)) {
                escapeTaps.clear();
                escapeMatched(checkLauncher);
                return true;
            }
        }
        return false;
    }

    private void escapeMatched(boolean toLauncher) {
        KioskService alerting = KioskService.liveService();
        if (alerting != null) {
            alerting.alertEvent(FleetAlerts.COMBINATION_USED, true,
                    toLauncher ? "to the home screen" : "to the settings");
        }
        if (toLauncher) {
            gateBehindPin("To go to the home screen", true, this::openSystemLauncher);
        } else {
            gateBehindPin("To open settings", false, () -> {
                openSection = "";
                showConfiguration(KioskConfig.load(this));
                Toast.makeText(this, R.string.configuration_escape_opened,
                        Toast.LENGTH_SHORT).show();
            });
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        String escape = pendingEscape;
        boolean fresh = android.os.SystemClock.elapsedRealtime() - pendingEscapeAt < 5_000L;
        pendingEscape = null;
        takeRemoteAsk();
        if (escape != null && fresh && KioskConfig.load(this).wayOutReady()) {
            escapeMatched(ESCAPE_LAUNCHER.equals(escape));
        }
    }

    private void scheduleLockedApp() {
        mainHandler.removeCallbacks(appLockOpen);
        appLockScheduled = false;
        if (lockedAppToOpen() == null) {
            return;
        }
        long delay = Math.min(60_000L, 600L << Math.min(appLockQuickReturns, 7));
        appLockScheduled = mainHandler.postDelayed(appLockOpen, delay);
    }

    private String lockedAppToOpen() {
        boolean busy = !inFront || configurationVisible || recorderVisible || wizardVisible
                || kioskStopped || launcherHandoff || filmOn || asleep
                || screensaverShowing != null || popupView != null || Popup.pending != null
                || identifyOverlay != null;
        // Cheap first: this runs on every layout pass, and the full settings read decrypts.
        String chosen = busy ? "" : KioskConfig.appLockOf(this);
        if (chosen.isEmpty() || AppLock.problem(this, chosen) != null) {
            return null;
        }
        return chosen;
    }

    private boolean appLockOn() {
        String chosen = KioskConfig.appLockOf(this);
        return !chosen.isEmpty() && AppLock.problem(this, chosen) == null;
    }

    private boolean appLockGone() {
        String locked = KioskConfig.appLockOf(this);
        return !locked.isEmpty() && getPackageManager().getLaunchIntentForPackage(locked) == null;
    }

    private void showUnreachable(String url) {
        if (webView == null || !(webView.getParent() instanceof FrameLayout)) {
            return;
        }
        FrameLayout dashboard = (FrameLayout) webView.getParent();
        String shown = shownAddress(url);
        if (unreachable != null && (unreachable.getParent() != dashboard
                || !shown.equals(unreachableFor))) {
            if (unreachable.getParent() instanceof ViewGroup) {
                ((ViewGroup) unreachable.getParent()).removeView(unreachable);
            }
            unreachable = null;
        }
        if (unreachable == null) {
            unreachableFor = shown;
            unreachable = parkingScene(KioskTheme.of(false), "Can't reach " + shown
                    + ", trying again", "The page comes back as soon as the address answers.", false);
            unreachable.setClickable(true);
            dashboard.addView(unreachable, dashboard.indexOfChild(webView) + 1,
                    new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT));
        }
        unreachable.setVisibility(View.VISIBLE);
    }

    private void hideUnreachable() {
        if (unreachable != null) {
            unreachable.setVisibility(View.GONE);
        }
    }

    private static String shownAddress(String url) {
        android.net.Uri uri = android.net.Uri.parse(url == null ? "" : url);
        if (uri.getHost() == null) {
            return url == null ? "" : url;
        }
        return uri.getScheme() + "://" + uri.getHost()
                + (uri.getPort() > 0 ? ":" + uri.getPort() : "")
                + (uri.getPath() == null || uri.getPath().equals("/") ? "" : uri.getPath());
    }

    private void openLockedApp() {
        appLockScheduled = false;
        String chosen = lockedAppToOpen();
        if (chosen != null && AppLock.open(this, chosen)) {
            appLockOpenedAtMs = android.os.SystemClock.elapsedRealtime();
        }
    }

    private final AuthThrottle pinThrottle = new AuthThrottle();
    private static final String PIN_THROTTLE_KEY = "pin";

    private void gateBehindPin(String purpose, boolean leavesTheApp, Runnable action) {
        if (!KioskConfig.escapePinSet(this)) {
            action.run();
            return;
        }
        Runnable backToDashboard = () -> showDashboard(KioskConfig.load(this).dashboardUrl);
        // An action that leaves the app does not replace the screen, so the prompt would still be
        // there when the panel comes back; the dashboard is restored first.
        showPinPrompt(purpose, leavesTheApp ? () -> {
            backToDashboard.run();
            action.run();
        } : action, backToDashboard);
    }

    private static final long PIN_PROMPT_TIMEOUT_MS = 60_000L;

    private void showPinPrompt(String purpose, Runnable onSuccess, Runnable onCancel) {
        configurationVisible = true;
        recorderVisible = false;
        publishOperatorScreenState();
        applyKioskPolicy();
        KioskTheme theme = currentTheme();
        LinearLayout page = pageColumn(theme);
        LinearLayout panel = card(theme, "Enter the PIN");
        TextView why = new FlushText(this);
        why.setText(purpose);
        why.setTextColor(theme.subtext);
        why.setTextSize(14);
        panel.addView(why, matchWrap());
        EditText input = themedInput(theme, "", true);
        input.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        input.setTypeface(Typeface.DEFAULT);
        input.setHint(EscapePin.MIN_LENGTH + " to " + EscapePin.MAX_LENGTH + " digits");
        panel.addView(input, matchWrap());
        TextView verdict = new FlushText(this);
        verdict.setTextColor(theme.bad);
        verdict.setTextSize(14);
        verdict.setVisibility(View.GONE);
        panel.addView(verdict, matchWrap());
        long waitNow = pinThrottle.lockedOutFor(PIN_THROTTLE_KEY, android.os.SystemClock.elapsedRealtime());
        if (waitNow > 0) {
            verdict.setText("Too many wrong PINs. Try again in " + (waitNow + 999) / 1000 + " s.");
            verdict.setVisibility(View.VISIBLE);
        }
        Runnable thisPrompt = () -> showPinPrompt(purpose, onSuccess, onCancel);
        Runnable expire = () -> {
            if (currentScreen == thisPrompt) {
                hideKeyboard(input);
                onCancel.run();
            }
        };
        mainHandler.postDelayed(expire, PIN_PROMPT_TIMEOUT_MS);
        // The minute counts from the last digit or try, not from the prompt's opening, or the next
        // digits would go into the page behind.
        Runnable stillHere = () -> {
            mainHandler.removeCallbacks(expire);
            mainHandler.postDelayed(expire, PIN_PROMPT_TIMEOUT_MS);
        };
        input.addTextChangedListener(new android.text.TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence text, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence text, int start, int before, int count) {
                stillHere.run();
            }

            @Override
            public void afterTextChanged(android.text.Editable text) {
            }
        });
        Runnable cancelPrompt = () -> {
            mainHandler.removeCallbacks(expire);
            hideKeyboard(input);
            onCancel.run();
        };
        pendingBack = cancelPrompt;
        Button unlock = primaryButton(theme, "Unlock");
        unlock.setOnClickListener(view -> {
            stillHere.run();
            long now = android.os.SystemClock.elapsedRealtime();
            long wait = pinThrottle.lockedOutFor(PIN_THROTTLE_KEY, now);
            if (wait > 0) {
                verdict.setText("Too many wrong PINs. Try again in " + (wait + 999) / 1000 + " s.");
                verdict.setVisibility(View.VISIBLE);
                return;
            }
            if (EscapePin.matches(input.getText().toString(), KioskConfig.escapePinHash(this))) {
                pinThrottle.recordSuccess(PIN_THROTTLE_KEY, now);
                mainHandler.removeCallbacks(expire);
                hideKeyboard(input);
                onSuccess.run();
                return;
            }
            input.setText("");
            if (pinThrottle.recordFailure(PIN_THROTTLE_KEY, now)) {
                long locked = pinThrottle.lockedOutFor(PIN_THROTTLE_KEY, now);
                verdict.setText("Too many wrong PINs. Try again in " + (locked + 999) / 1000 + " s.");
                KioskService alerting = KioskService.liveService();
                if (alerting != null) {
                    alerting.alertEvent(FleetAlerts.PIN_LOCKOUT, true,
                            "wrong PINs, locked for " + (locked + 999) / 1000 + " s");
                }
                mainHandler.postDelayed(() -> {
                    KioskService over = KioskService.liveService();
                    if (over != null) {
                        over.alertEvent(FleetAlerts.PIN_LOCKOUT, false, "");
                    }
                }, locked);
            } else {
                verdict.setText("Wrong PIN.");
            }
            verdict.setVisibility(View.VISIBLE);
        });
        Button cancel = secondaryButton(theme, "Cancel");
        cancel.setOnClickListener(view -> cancelPrompt.run());
        panel.addView(buttonRow(unlock, cancel), matchWrap());
        int screenWidth = getResources().getDisplayMetrics().widthPixels;
        LinearLayout.LayoutParams panelParams = new LinearLayout.LayoutParams(
                Math.min(dp(480), screenWidth - dp(40)), ViewGroup.LayoutParams.WRAP_CONTENT);
        panelParams.gravity = Gravity.CENTER_HORIZONTAL;
        panelParams.topMargin = dp(48);
        page.addView(panel, panelParams);
        setContentView(scrollPage(theme, page));
        currentScreen = thisPrompt;
        pinPrompt = thisPrompt;
        input.requestFocus();
    }

    /**
     * lockNow under lock task leaves Android with a keyguard to show again, and stopLockTask()
     * brings it up over the launcher. It cannot be dismissed while hidden, so the pin is dropped
     * first. Some vendors never deliver a dismissal result, so a timer hands the screen over
     * regardless.
     */
    private void openSystemLauncher() {
        stopScreensaver("leaving for the launcher");
        liftVisualOff();
        if (blackout != null && !kioskStopped) {
            blackout.setVisibility(View.GONE);
        }
        launcherHandoff = true;
        int generation = ++launcherHandoffGeneration;
        releaseForOtherApp();
        Runnable finish = () -> {
            if (!launcherHandoff || generation != launcherHandoffGeneration
                    || isFinishing() || isDestroyed()) {
                return;
            }
            launcherHandoff = false;
            startSystemLauncher();
        };
        android.app.KeyguardManager keyguard = getSystemService(android.app.KeyguardManager.class);
        if (keyguard == null || keyguard.isKeyguardSecure() || !KioskService.isDeviceOwner(this)) {
            finish.run();
            return;
        }
        mainHandler.postDelayed(finish, KEYGUARD_HANDOVER_DEADLINE_MS);
        dismissKeyguardForLauncher(keyguard, generation, finish);
    }

    private static final long KEYGUARD_HANDOVER_DEADLINE_MS = 1_200L;
    private static final long KEYGUARD_POLL_MS = 100L;

    /**
     * isKeyguardLocked turns true a moment before the keyguard is showing, and a dismissal asked
     * then is refused, so both are retried.
     */
    private void dismissKeyguardForLauncher(android.app.KeyguardManager keyguard,
            int generation, Runnable finish) {
        if (!launcherHandoff || generation != launcherHandoffGeneration
                || isFinishing() || isDestroyed()) {
            return;
        }
        Runnable retry = () -> mainHandler.postDelayed(
                () -> dismissKeyguardForLauncher(keyguard, generation, finish), KEYGUARD_POLL_MS);
        if (!keyguard.isKeyguardLocked()) {
            retry.run();
            return;
        }
        try {
            keyguard.requestDismissKeyguard(this,
                    new android.app.KeyguardManager.KeyguardDismissCallback() {
                        @Override public void onDismissSucceeded() { finish.run(); }
                        @Override public void onDismissCancelled() { finish.run(); }
                        @Override public void onDismissError() { retry.run(); }
                    });
        } catch (RuntimeException refused) {
            Log.w(TAG, "Keyguard dismissal refused; handing over with Android's lock intact");
            finish.run();
        }
    }

    private void startSystemLauncher() {
        // Lock task would refuse the launch, and the launcher needs its bars. Resolved, not
        // hardcoded: naming a missing component would make the way out fail when someone needs it.
        String launcherPackage = systemLauncherPackage();
        if (launcherPackage == null) {
            Toast.makeText(this, R.string.admin_escape_unavailable, Toast.LENGTH_LONG).show();
            return;
        }
        Intent launcher = new Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_HOME)
                .setPackage(launcherPackage)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            startActivity(launcher);
            Toast.makeText(this, R.string.admin_escape_opened, Toast.LENGTH_SHORT).show();
        } catch (ActivityNotFoundException unavailable) {
            Toast.makeText(this, R.string.admin_escape_unavailable, Toast.LENGTH_LONG).show();
        }
    }

    /** Lock task is released first, since it would refuse the launch. */
    private void offerWriteSettingsGrant() {
        Toast.makeText(this, R.string.brightness_needs_permission, Toast.LENGTH_LONG).show();
        releaseForOtherApp();
        try {
            startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_WRITE_SETTINGS)
                    .setData(android.net.Uri.parse("package:" + getPackageName()))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (ActivityNotFoundException unavailable) {
            // Some OEM builds hide this screen. adb is then the only route, so name it in the log.
            Log.w(TAG, "No WRITE_SETTINGS grant screen; use `adb shell appops set "
                    + getPackageName() + " WRITE_SETTINGS allow`", unavailable);
        }
    }

    /**
     * A panel's Settings has no navigation bar, so the operator is brought back once the grant is
     * made. On an ordinary install from Android 10 that start is refused silently. The callback
     * arrives on a binder thread.
     */
    private void watchForWriteSettingsGrant() {
        if (writeSettingsWatch != null) {
            return;
        }
        android.app.AppOpsManager appOps = getSystemService(android.app.AppOpsManager.class);
        if (appOps == null) {
            return;
        }
        writeSettingsWatch = (op, packageName) -> mainHandler.post(this::onWriteSettingsChanged);
        appOps.startWatchingMode(android.app.AppOpsManager.OPSTR_WRITE_SETTINGS, getPackageName(),
                writeSettingsWatch);
    }

    private void watchBrightness(CompoundButton autoSwitch, SeekBar slider, TextView value,
            KioskTheme theme) {
        stopWatchingBrightness();
        // A screen torn down under a finger never reports the release; a new card starts free.
        draggingBrightness = false;
        brightnessWatch = new android.database.ContentObserver(mainHandler) {
            @Override
            public void onChange(boolean selfChange) {
                if (!configurationVisible || !slider.isAttachedToWindow()) {
                    stopWatchingBrightness();
                    return;
                }
                boolean auto = KioskService.isAutoBrightnessOn(KioskActivity.this);
                if (autoSwitch != null && autoSwitch.isChecked() != auto) {
                    syncingBrightness = true;
                    autoSwitch.setChecked(auto);
                    syncingBrightness = false;
                }
                if (!draggingBrightness) {
                    applyBrightnessEnabledState(slider, value, theme);
                }
            }
        };
        getContentResolver().registerContentObserver(
                Settings.System.getUriFor(Settings.System.SCREEN_BRIGHTNESS), false,
                brightnessWatch);
        getContentResolver().registerContentObserver(
                Settings.System.getUriFor(Settings.System.SCREEN_BRIGHTNESS_MODE), false,
                brightnessWatch);
    }

    private void stopWatchingBrightness() {
        if (brightnessWatch != null) {
            getContentResolver().unregisterContentObserver(brightnessWatch);
            brightnessWatch = null;
        }
    }

    private void stopWatchingWriteSettings() {
        if (writeSettingsWatch == null) {
            return;
        }
        android.app.AppOpsManager appOps = getSystemService(android.app.AppOpsManager.class);
        if (appOps != null) {
            appOps.stopWatchingMode(writeSettingsWatch);
        }
        writeSettingsWatch = null;
    }

    private void onWriteSettingsChanged() {
        if (isDestroyed() || isFinishing() || !KioskService.canWriteSystemSettings(this)) {
            return;
        }
        if (!configurationVisible || currentScreen == null) {
            stopWatchingWriteSettings();
            return;
        }
        if (inFront) {
            stopWatchingWriteSettings();
            redrawInPlace(currentScreen);
            return;
        }
        // Settings is in front: only come back here. The redraw waits for onResume, since the
        // settings screen applies lock task as it is built, which Android refuses in the
        // background.
        startActivity(new Intent(this, KioskActivity.class));
    }

    /** A fresh KioskConfig, so it cannot overwrite another field changed since. */
    private void applyHttpAdminPassword(String typed) {
        KioskConfig config = KioskConfig.load(this);
        if (typed.equals(config.httpAdminPassword)) {
            return;
        }
        if (!typed.isEmpty() && typed.length() < MIN_HTTP_ADMIN_PASSWORD_LENGTH) {
            Toast.makeText(this, "Not saved: the web admin password must be at least "
                    + MIN_HTTP_ADMIN_PASSWORD_LENGTH + " characters",
                    Toast.LENGTH_LONG).show();
            return;
        }
        if (typed.isEmpty()) {
            // The field only sets a new password; on and off is its own switch, so an empty value
            // says nothing.
            return;
        }
        KioskConfig.edit(this).httpAdminPassword(typed).apply();
        KioskService.reloadConfiguration(this);
        KioskService.publishTelemetrySoon(this);
        Toast.makeText(this, "Web admin password updated", Toast.LENGTH_SHORT).show();
    }

    private void applyLiveSetting(java.util.function.Consumer<KioskConfig.Editor> change) {
        if (syncingLiveControls) {
            return;
        }
        KioskConfig.Editor editor = KioskConfig.edit(this);
        change.accept(editor);
        editor.apply();
        KioskService.publishTelemetrySoon(this);
    }


    private static void setCheckedIfChanged(CompoundButton box, boolean value) {
        if (box.isChecked() != value) {
            box.setChecked(value);
        }
    }

    private void paintDisplayOffNote(TextView note, KioskTheme theme) {
        boolean warning = KioskService.displayOffWarning(this);
        note.setText(warning ? KioskService.describeDisplayOff(this) : "");
        note.setTextColor(theme.bad);
        note.setVisibility(warning ? View.VISIBLE : View.GONE);
    }


    private void showBrowserOptionsPage() {
        currentScreen = this::showBrowserOptionsPage;
        LinearLayout page = subPage("Page options", this::showSettings);
        KioskTheme theme = currentTheme();
        BrowserOptions.Settings browser = KioskConfig.browserOf(this);
        LinearLayout pageCard = card(theme, "The page");
        EditText agentInput = themedInput(theme, browser.userAgent, false);
        agentInput.setHint("Empty: the browser's own, with Muralis");
        agentInput.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        addField(pageCard, theme, "User agent", agentInput);
        EditText textInput = themedInput(theme, String.valueOf(browser.textSize), false);
        textInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        addField(pageCard, theme, "Text size (percent)", textInput);
        EditText zoomInput = themedInput(theme, String.valueOf(browser.pageZoom), false);
        zoomInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        addField(pageCard, theme, "Page zoom (percent, 0 = automatic)", zoomInput);
        EditText backInput = themedInput(theme, String.valueOf(browser.backAfterSeconds), false);
        backInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        addField(pageCard, theme, "Back to the dashboard after (seconds, 0 = never)", backInput);
        CompoundButton darkInput = themedSwitch(theme, "Dark look for the page", browser.dark);
        pageCard.addView(darkInput, matchWrapClose());
        if (!BrowserOptions.darkLookPossible(Build.VERSION.SDK_INT)) {
            darkInput.setEnabled(false);
            TextView darkNote = new FlushText(this);
            darkNote.setTextColor(theme.subtext);
            darkNote.setTextSize(13);
            darkNote.setText("Needs Android 10 or newer.");
            pageCard.addView(darkNote, matchWrapClose());
        }

        LinearLayout useCard = card(theme, "Permissions");
        CompoundButton cameraInput = themedSwitch(theme, "The camera", browser.pageCamera);
        CompoundButton microphoneInput = themedSwitch(theme, "The microphone",
                browser.pageMicrophone);
        useCard.addView(cameraInput, matchWrapClose());
        useCard.addView(microphoneInput, matchWrapClose());
        cameraInput.setOnCheckedChangeListener((button, on) -> setPagePermission(button, on,
                android.Manifest.permission.CAMERA,
                editor -> editor.browserPageCamera(on)));
        microphoneInput.setOnCheckedChangeListener((button, on) -> setPagePermission(button, on,
                android.Manifest.permission.RECORD_AUDIO,
                editor -> editor.browserPageMicrophone(on)));

        LinearLayout signInCard = card(theme, "Page sign-in");
        EditText userInput = themedInput(theme, browser.signInUser, false);
        userInput.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        addField(signInCard, theme, "Name", userInput, "Empty: no sign-in.");
        // A stored password in a masked box is one input-type switch away from being read.
        EditText passwordInput = themedInput(theme, "", true);
        addField(signInCard, theme, "Password", passwordInput, "Blank keeps the current one.");

        Button save = primaryButton(theme, "Save");
        save.setOnClickListener(view -> {
            BrowserOptions.Settings now = KioskConfig.browserOf(this);
            if (!browserBaseline(now).equals(browserBaseline(browser))) {
                Toast.makeText(this, "Not saved: these settings were changed from another "
                        + "surface while this screen was open. Showing the current values.",
                        Toast.LENGTH_LONG).show();
                redrawInPlace(this::showBrowserOptionsPage);
                return;
            }
            String problem = BrowserOptions.checkUserAgent(agentInput.getText().toString());
            Integer text = BrowserOptions.parseTextSize(textInput.getText().toString());
            Integer zoom = BrowserOptions.parsePageZoom(zoomInput.getText().toString());
            Integer back = BrowserOptions.parseBackAfter(backInput.getText().toString());
            String user = userInput.getText().toString().trim();
            if (problem == null && text == null) {
                problem = BrowserOptions.TEXT_SIZE_RULE;
            }
            if (problem == null && zoom == null) {
                problem = BrowserOptions.ZOOM_RULE;
            }
            if (problem == null && back == null) {
                problem = BrowserOptions.BACK_AFTER_RULE;
            }
            if (problem == null) {
                problem = BrowserOptions.checkSignInUser(user);
            }
            if (problem == null && darkInput.isChecked()
                    && !BrowserOptions.darkLookPossible(Build.VERSION.SDK_INT)) {
                problem = BrowserOptions.DARK_RULE;
            }
            if (problem != null) {
                Toast.makeText(this, "Not saved: " + problem + ".", Toast.LENGTH_LONG).show();
                return;
            }
            KioskConfig.Editor editor = KioskConfig.edit(this)
                    .browserUserAgent(agentInput.getText().toString())
                    .browserTextSize(text)
                    .browserPageZoom(zoom)
                    .browserBackAfter(back)
                    .browserDark(darkInput.isChecked())
                    .browserUser(user);
            String password = passwordInput.getText().toString();
            if (!password.isEmpty() && !user.isEmpty()) {
                editor.browserPassword(password);
            }
            editor.apply();
            KioskService.publishTelemetrySoon(this);
            Toast.makeText(this, "Saved", Toast.LENGTH_SHORT).show();
            redrawInPlace(this::showBrowserOptionsPage);
        });
        LinearLayout pinsCard = card(theme, "Trusted certificates");
        java.util.Map<String, String> pins = KioskConfig.certificatePinsOf(this);
        if (pins.isEmpty()) {
            TextView none = new FlushText(this);
            none.setTextColor(theme.subtext);
            none.setTextSize(13);
            none.setText("None yet");
            pinsCard.addView(none, matchWrapClose());
        }
        for (java.util.Map.Entry<String, String> pin : pins.entrySet()) {
            TextView row = new FlushText(this);
            row.setTextColor(theme.text);
            row.setTextSize(14);
            row.setText(pin.getKey() + "\nSHA-256 " + pin.getValue());
            pinsCard.addView(row, matchWrapClose());
            Button remove = textButton(theme, "Remove");
            String host = pin.getKey();
            remove.setOnClickListener(view -> confirmRemove("Remove the certificate for " + host + "?",
                    CertificatePins.REMOVED, () -> {
                        KioskService.forgetCertificate(this, host);
                        showBrowserOptionsPage();
                    }));
            pinsCard.addView(buttonRow(remove), matchWrap());
        }
        if (!pins.isEmpty()) {
            TextView later = new FlushText(this);
            later.setTextColor(theme.subtext);
            later.setTextSize(13);
            later.setText("A removed certificate is refused from the browser's next connection, "
                    + "at the latest after the nightly restart.");
            pinsCard.addView(later, matchWrapClose());
        }
        page.addView(cardGrid(theme, java.util.Arrays.<View>asList(pageCard, useCard,
                signInCard, pinsCard)), matchWrap());
        page.addView(buttonRow(save), matchWrap());
        setContentView(scrollPage(theme, page));
    }

    private void setPagePermission(CompoundButton button, boolean on, String permission,
            java.util.function.Consumer<KioskConfig.Editor> store) {
        if (syncingLiveControls) {
            return;
        }
        if (on && checkSelfPermission(permission)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            syncingLiveControls = true;
            button.setChecked(false);
            syncingLiveControls = false;
            try {
                requestPermissions(new String[] {permission}, REQUEST_PAGE_PERMISSION);
                Toast.makeText(this, "Allow the permission, then switch the option on again.",
                        Toast.LENGTH_LONG).show();
            } catch (RuntimeException refused) {
                Toast.makeText(this, "This device would not show the permission request.",
                        Toast.LENGTH_LONG).show();
            }
            return;
        }
        KioskConfig.Editor editor = KioskConfig.edit(this);
        store.accept(editor);
        editor.apply();
        KioskService.publishTelemetrySoon(this);
    }

    private static final int REQUEST_PAGE_PERMISSION = 7_301;

    private void showCameraViewPage() {
        currentScreen = this::showCameraViewPage;
        LinearLayout page = subPage("Dashboard cameras", this::showSettings);
        KioskTheme theme = currentTheme();
        String chosen = KioskConfig.dashboardCamerasOf(this);
        LinearLayout card = card(theme, "The cameras this panel shows");
        TextView about = new FlushText(this);
        about.setTextSize(13);
        about.setTextColor(theme.subtext);
        about.setText("A camera, or a group as a grid, instead of the web page. A tap opens one"
                + " camera of a grid, pinch to zoom; a tap brings the grid back.");
        card.addView(about, matchWrapClose());
        RadioGroup choices = new RadioGroup(this);
        for (Cameras.Camera camera : KioskConfig.camerasOf(this)) {
            radioChoice(theme, choices, camera.name, camera.name);
        }
        for (Cameras.Group group : KioskConfig.cameraGroupsOf(this)) {
            radioChoice(theme, choices, group.name + " (group)", group.name);
        }
        if (choices.getChildCount() == 0) {
            card.addView(emptyState(theme, "No cameras yet",
                    "Add one in Cameras, under Panel."), matchWrapClose());
        }
        checkRadioIfChanged(choices, KioskConfig.dashboardCamerasOf(this));
        choices.setOnCheckedChangeListener((group, id) -> {
            View checked = group.findViewById(id);
            String value = checked == null ? "" : (String) checked.getTag();
            if (value.isEmpty() || value.equals(KioskConfig.dashboardCamerasOf(this))) {
                return;
            }
            KioskService service = KioskService.liveService();
            String refused = service == null ? "the service is not running"
                    : service.setDashboardCameras(value);
            if (refused != null) {
                Toast.makeText(this, "Not saved: " + refused + ".", Toast.LENGTH_LONG).show();
                return;
            }
            draftDashboard(KioskCommandDispatcher.DASHBOARD_CAMERAS);
            Toast.makeText(this, "Cameras: " + value, Toast.LENGTH_SHORT).show();
        });
        card.addView(choices, matchWrapClose());
        java.util.List<View> cards = new java.util.ArrayList<>();
        cards.add(card);
        if (Cameras.resolve(KioskConfig.camerasOf(this), KioskConfig.cameraGroupsOf(this), chosen)
                .size() > 1) {
            cards.add(cameraLayoutCard(theme, chosen));
        }
        page.addView(cardGrid(theme, cards), matchWrap());
        setContentView(scrollPage(theme, page));
    }

    private LinearLayout cameraLayoutCard(KioskTheme theme, String chosen) {
        LinearLayout card = card(theme, "Layout");
        String layout = KioskConfig.cameraLayoutOf(this);
        RadioGroup layouts = new RadioGroup(this);
        for (String[] one : Cameras.LAYOUTS) {
            radioChoice(theme, layouts, one[1], one[0]);
        }
        checkRadioIfChanged(layouts, layout);
        card.addView(layouts, matchWrapClose());
        java.util.List<Cameras.Camera> members = Cameras.resolve(KioskConfig.camerasOf(this),
                KioskConfig.cameraGroupsOf(this), chosen);
        MenuField bigMenu = new MenuField(card, theme, "Big tile");
        for (Cameras.Camera camera : members) {
            bigMenu.add(camera.name, camera.name);
        }
        bigMenu.select(KioskConfig.cameraBigOf(this));
        View bigBox = (View) bigMenu.box.getParent();
        bigBox.setVisibility(members.size() > 1 && Cameras.hasBigTile(layout)
                ? View.VISIBLE : View.GONE);
        CompoundButton names = themedSwitch(theme, "Names on the tiles",
                KioskConfig.cameraNamesOf(this));
        card.addView(names, matchWrap());
        Runnable store = () -> {
            View checked = layouts.findViewById(layouts.getCheckedRadioButtonId());
            String picked = checked == null ? Cameras.LAYOUT_AUTO : (String) checked.getTag();
            KioskConfig.edit(this).cameraLayout(picked, bigMenu.value(), names.isChecked()).apply();
            bigBox.setVisibility(members.size() > 1 && Cameras.hasBigTile(picked)
                    ? View.VISIBLE : View.GONE);
            KioskService.publishTelemetrySoon(this);
            KioskService.cameraViewMayHaveChanged(this);
        };
        layouts.setOnCheckedChangeListener((group, id) -> store.run());
        bigMenu.onChange = store;
        names.setOnCheckedChangeListener((button, on) -> store.run());
        return card;
    }

    private void showAppLockPage() {
        currentScreen = this::showAppLockPage;
        LinearLayout page = subPage("App", this::showSettings);
        KioskTheme theme = currentTheme();
        String chosen = KioskConfig.chosenAppOf(this);
        LinearLayout card = card(theme, "The app this panel shows");
        TextView about = new FlushText(this);
        about.setTextSize(13);
        about.setTextColor(theme.subtext);
        about.setText("Opened again whenever the app closes.");
        card.addView(about, matchWrapClose());
        if (!AppLock.canDrawOver(this)) {
            TextView needs = new FlushText(this);
            needs.setTextSize(13);
            needs.setTextColor(theme.bad);
            needs.setText("Needs \"Display over other apps\": Allow, then turn on Muralis.");
            card.addView(needs, matchWrapClose());
            Button allow = primaryButton(theme, "Allow");
            allow.setOnClickListener(view -> offerOverlayGrant());
            card.addView(buttonRow(allow), matchWrap());
        }
        CompoundButton system = themedSwitch(theme, "Show the apps that came with the device",
                appLockShowSystem);
        system.setOnCheckedChangeListener((button, checked) -> {
            appLockShowSystem = checked;
            redrawInPlace(this::showAppLockPage);
        });
        card.addView(system, matchWrapClose());
        RadioGroup apps = new RadioGroup(this);
        boolean listed = chosen.isEmpty();
        for (AppLock.App app : AppLock.launchable(this, appLockShowSystem)) {
            radioChoice(theme, apps, app.label, app.packageName);
            listed |= app.packageName.equals(chosen);
        }
        if (!listed) {
            boolean installed = getPackageManager().getLaunchIntentForPackage(chosen) != null;
            radioChoice(theme, apps, KioskConfig.appLockLabelOf(this)
                    + (installed ? "" : " (not installed)"), chosen);
        }
        if (apps.getChildCount() == 0) {
            card.addView(emptyState(theme, "No apps of your own on this panel",
                    "Install one, or show the apps that came with the device."), matchWrapClose());
        }
        checkRadioIfChanged(apps, KioskConfig.chosenAppOf(this));
        apps.setOnCheckedChangeListener((group, id) -> {
            View checked = group.findViewById(id);
            String value = checked == null ? "" : (String) checked.getTag();
            if (value.isEmpty() || value.equals(KioskConfig.chosenAppOf(this))) {
                return;
            }
            KioskConfig.edit(this).appLock(value).apply();
            applyKioskPolicy();
            KioskService.publishTelemetrySoon(this);
            draftDashboard(KioskCommandDispatcher.DASHBOARD_APP);
            Toast.makeText(this, "App: " + AppLock.labelOf(this, value), Toast.LENGTH_SHORT).show();
        });
        card.addView(apps, matchWrapClose());
        page.addView(card, matchWrap());
        setContentView(scrollPage(theme, page));
        if (!AppLock.canDrawOver(this)) {
            watchForOverlayGrant();
        }
    }

    private void offerOverlayGrant() {
        releaseForOtherApp();
        watchForOverlayGrant();
        try {
            startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
                    .setData(android.net.Uri.parse("package:" + getPackageName()))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (ActivityNotFoundException unavailable) {
            Log.w(TAG, "No overlay grant screen; use `adb shell appops set " + getPackageName()
                    + " SYSTEM_ALERT_WINDOW allow`", unavailable);
        }
    }

    private android.app.AppOpsManager.OnOpChangedListener overlayWatch;

    private void watchForOverlayGrant() {
        if (overlayWatch != null) {
            return;
        }
        android.app.AppOpsManager appOps = getSystemService(android.app.AppOpsManager.class);
        if (appOps == null) {
            return;
        }
        overlayWatch = (op, packageName) -> mainHandler.post(() -> {
            if (isDestroyed() || isFinishing() || !AppLock.canDrawOver(this)) {
                return;
            }
            if (inFront) {
                stopWatchingOverlay();
                if (configurationVisible && currentScreen != null) {
                    redrawInPlace(currentScreen);
                }
            } else {
                startActivity(new Intent(this, KioskActivity.class));
            }
        });
        appOps.startWatchingMode(android.app.AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW,
                getPackageName(), overlayWatch);
    }

    private void stopWatchingOverlay() {
        if (overlayWatch == null) {
            return;
        }
        android.app.AppOpsManager appOps = getSystemService(android.app.AppOpsManager.class);
        if (appOps != null) {
            appOps.stopWatchingMode(overlayWatch);
        }
        overlayWatch = null;
    }

    private static String integrationsSummary() {
        org.json.JSONArray block = KioskRuntimeState.integrations();
        if (block.length() == 0) {
            return "None yet";
        }
        int on = 0;
        for (int index = 0; index < block.length(); index++) {
            org.json.JSONObject entry = block.optJSONObject(index);
            if (entry != null && entry.optBoolean("enabled")) {
                on++;
            }
        }
        return on + " of " + block.length() + " on";
    }

    private static String integrationLine(org.json.JSONObject entry) {
        if (!entry.optBoolean("enabled")) {
            return "Off";
        }
        if (!"ok".equals(entry.optString("state"))) {
            return entry.optString("status");
        }
        org.json.JSONObject values = entry.optJSONObject("values");
        java.util.Iterator<String> ids = values == null
                ? java.util.Collections.emptyIterator() : values.keys();
        while (ids.hasNext()) {
            org.json.JSONObject value = values.optJSONObject(ids.next());
            if (value != null) {
                return (values.length() > 1 ? value.optString("name") + " " : "")
                        + integrationValueWords(value);
            }
        }
        return entry.optString("status");
    }

    private static String integrationValueWords(org.json.JSONObject value) {
        if (!value.optBoolean("available") || value.isNull("value")) {
            return "unknown";
        }
        switch (value.optString("type")) {
            case "flag":
                return value.optBoolean("value") ? "on" : "off";
            case "text":
                return "\"" + value.optString("value") + "\"";
            case "time":
                return IntegrationSettings.timeWords((long) value.optDouble("value"));
            default: {
                double number = value.optDouble("value");
                String figure = number == Math.rint(number) && Math.abs(number) < 1e15
                        ? Long.toString((long) number) : Double.toString(number);
                String unit = value.optString("unit");
                return unit.isEmpty() ? figure : figure + " " + unit;
            }
        }
    }

    private String selectedIntegrationItem;

    private void showIntegrationsPage(String select) {
        boolean wide = widthClass() == 2;
        if (!wide && select != null) {
            showIntegrationItemPage(select);
            return;
        }
        currentScreen = () -> showIntegrationsPage(null);
        LinearLayout page = subPage("Integrations", this::showSettings);
        KioskTheme theme = currentTheme();
        java.util.List<Integrations.Instance> instances = KioskConfig.integrationsOf(this);
        String chosen = null;
        if (wide) {
            chosen = integrationItemOrFirst(select != null ? select : selectedIntegrationItem,
                    instances);
            selectedIntegrationItem = chosen;
        }
        java.util.Map<String, org.json.JSONObject> status = integrationStatus();
        LinearLayout list = wide ? navPanel(theme) : card(theme, null);
        TextView count = new FlushText(this);
        count.setText(integrationsSummary());
        list.addView(listHead(theme, "Integrations", count), listHeadParams(wide));
        if (instances.isEmpty()) {
            TextView none = new FlushText(this);
            none.setText("No integrations yet.");
            none.setTextColor(theme.subtext);
            none.setTextSize(14);
            if (wide) {
                none.setPadding(dp(12), dp(12), dp(12), dp(12));
            }
            list.addView(none, matchWrap());
        }
        for (Integrations.Instance instance : instances) {
            org.json.JSONObject entry = status.get(instance.id);
            addIntegrationRow(list, theme, wide, "i:" + instance.id, instance.name,
                    entry == null ? "" : integrationLine(entry), instance == instances.get(0),
                    chosen, integrationSwitch(theme, instance.id, instance.name, instance.enabled));
        }
        if (instances.size() < Integrations.MAX_INSTANCES) {
            Button add = withPlus(tonalButton(theme, "Add an integration"));
            add.setOnClickListener(view -> openIntegrationItem(wide, "add"));
            LinearLayout addRow = buttonRow(add);
            if (wide) {
                addRow.setPadding(dp(12), dp(8), dp(12), dp(4));
            }
            list.addView(addRow, matchWrap());
        }
        LinearLayout.LayoutParams params = matchWrap();
        params.topMargin = dp(16);
        if (wide) {
            final String shown = chosen;
            currentScreen = () -> showIntegrationsPage(shown);
            page.addView(listDetailPair(list, integrationBox(theme, chosen, true), chosen), params);
        } else {
            page.addView(paneOf(list), params);
        }
        setContentView(scrollPage(theme, page));
        Runnable redraw = currentScreen;
        watchLists("integrations", page, () -> redrawInPlace(redraw));
    }

    private java.util.Map<String, org.json.JSONObject> integrationStatus() {
        java.util.Map<String, org.json.JSONObject> status = new java.util.HashMap<>();
        org.json.JSONArray block = KioskRuntimeState.integrations();
        for (int index = 0; index < block.length(); index++) {
            org.json.JSONObject entry = block.optJSONObject(index);
            if (entry != null) {
                status.put(entry.optString("id"), entry);
            }
        }
        return status;
    }

    private void addIntegrationRow(LinearLayout list, KioskTheme theme, boolean wide,
            String item, String name, String sub, boolean first, String chosen, View trailing) {
        Runnable open = () -> openIntegrationItem(wide, item);
        LinearLayout row = glyphRow(theme, R.drawable.ic_integrations, name, sub, trailing, open,
                false, !wide);
        if (wide) {
            addMenuRow(list, theme, row, first, item.equals(chosen), open);
        } else {
            addListRow(list, theme, row, first);
        }
    }

    private CompoundButton integrationSwitch(KioskTheme theme, String id, String name,
            boolean enabled) {
        CompoundButton toggle = themedSwitch(theme, "", enabled);
        toggle.setContentDescription(name);
        toggle.setOnCheckedChangeListener((button, checked) -> {
            if (syncingLiveControls) {
                return;
            }
            String problem = IntegrationSettings.setEnabled(this, id, checked);
            if (problem != null) {
                Toast.makeText(this, "Not changed: " + problem + ".", Toast.LENGTH_LONG).show();
                syncingLiveControls = true;
                try {
                    button.setChecked(!checked);
                } finally {
                    syncingLiveControls = false;
                }
            }
        });
        return toggle;
    }

    private void openIntegrationItem(boolean wide, String item) {
        hideKeyboardIfShown();
        if (wide) {
            redrawInPlace(() -> showIntegrationsPage(item));
        } else {
            showIntegrationItemPage(item);
        }
    }

    private static String integrationItemOrFirst(String item,
            java.util.List<Integrations.Instance> instances) {
        boolean room = instances.size() < Integrations.MAX_INSTANCES;
        if (item != null) {
            if (room && (item.equals("add") || item.startsWith("d:")
                    && Integrations.DEFINITIONS.containsKey(item.substring(2)))) {
                return item;
            }
            for (Integrations.Instance instance : instances) {
                if (item.equals("i:" + instance.id)) {
                    return item;
                }
            }
        }
        return instances.isEmpty() ? "add" : "i:" + instances.get(0).id;
    }

    private void showIntegrationItemPage(String select) {
        if (widthClass() == 2) {
            showIntegrationsPage(select);
            return;
        }
        String item = integrationItemOrFirst(select, KioskConfig.integrationsOf(this));
        currentScreen = () -> showIntegrationItemPage(item);
        LinearLayout page = subPage(item.equals("add") ? "Add an integration"
                : item.startsWith("d:") ? "New integration" : "Edit integration",
                () -> showIntegrationsPage(null));
        KioskTheme theme = currentTheme();
        page.addView(paneOf(integrationBox(theme, item, false)), matchWrap());
        setContentView(scrollPage(theme, page));
        Runnable redraw = currentScreen;
        watchLists("integrations", page, () -> redrawInPlace(redraw));
    }

    private void afterIntegrationChange(boolean wide, String item) {
        if (wide) {
            redrawInPlace(() -> showIntegrationsPage(item));
        } else if (item != null) {
            showIntegrationItemPage(item);
        } else {
            showIntegrationsPage(null);
        }
    }

    private LinearLayout integrationBox(KioskTheme theme, String item, boolean wide) {
        if (item.equals("add")) {
            LinearLayout card = card(theme, "Add an integration");
            boolean first = true;
            for (Integrations.Definition definition : Integrations.DEFINITIONS.values()) {
                if ("business".equals(definition.edition)) {
                    continue;
                }
                String kind = "d:" + definition.id;
                addListRow(card, theme, glyphRow(theme, R.drawable.ic_integrations,
                        definition.name, definition.summary, null,
                        () -> openIntegrationItem(wide, kind), false), first);
                first = false;
            }
            return card;
        }
        Integrations.Instance instance = null;
        Integrations.Definition definition;
        if (item.startsWith("i:")) {
            for (Integrations.Instance one : KioskConfig.integrationsOf(this)) {
                if (item.equals("i:" + one.id)) {
                    instance = one;
                }
            }
            definition = instance == null ? null
                    : Integrations.DEFINITIONS.get(instance.definition);
        } else {
            definition = Integrations.DEFINITIONS.get(item.substring(2));
        }
        boolean fresh = instance == null;
        if (definition == null) {
            LinearLayout card = card(theme, instance == null ? "Integration" : instance.name);
            TextView note = new FlushText(this);
            note.setText("This version of Muralis does not have this integration: it comes"
                    + " from a newer version, or it was removed.");
            note.setTextColor(theme.subtext);
            card.addView(note, matchWrap());
            if (instance != null) {
                String id = instance.id;
                String name = instance.name;
                Button remove = textButton(theme, "Remove");
                remove.setOnClickListener(view -> confirmRemove("Remove \"" + name + "\"?",
                        IntegrationSettings.REMOVED, () -> {
                            IntegrationSettings.remove(this, id);
                            afterIntegrationChange(wide, null);
                        }));
                card.addView(fittingButtonRow(remove), matchWrap());
            }
            return card;
        }
        org.json.JSONObject entry = fresh ? null : integrationStatus().get(instance.id);
        LinearLayout card = card(theme, fresh ? definition.name : instance.name);
        TextView about = new FlushText(this);
        about.setText(fresh ? definition.summary
                : (instance.name.equals(definition.name) ? "" : definition.name + " · ")
                        + (entry == null ? "" : entry.optString("status")));
        about.setTextColor(theme.subtext);
        about.setTextSize(14);
        card.addView(about, matchWrap());
        if (entry != null && "ok".equals(entry.optString("state"))) {
            org.json.JSONObject values = entry.optJSONObject("values");
            java.util.Iterator<String> ids = values == null
                    ? java.util.Collections.emptyIterator() : values.keys();
            while (ids.hasNext()) {
                org.json.JSONObject value = values.optJSONObject(ids.next());
                if (value != null) {
                    addListRow(card, theme, glyphRow(theme, R.drawable.ic_integrations,
                            integrationValueWords(value), value.optString("name") + " · "
                                    + value.optString("sensor"), null, null, false, false),
                            false);
                }
            }
        }
        EditText nameInput = proseInput(theme, fresh ? definition.name : instance.name);
        addField(card, theme, "Name", nameInput);
        java.util.Map<String, java.util.function.Supplier<String>> readers =
                new java.util.LinkedHashMap<>();
        for (Integrations.Field field : definition.fields) {
            boolean optional = !field.required && field.fallback.isEmpty();
            String label = field.label + (optional ? " (optional)" : "");
            boolean stored = entry != null && integrationSecretSet(entry, field.id);
            String support = field.secret && stored ? "Stored. Empty keeps the stored one."
                    : !field.hint.isEmpty() ? field.hint : null;
            if (field.kind == Integrations.Kind.CHOICE) {
                MenuField menu = new MenuField(card, theme, label);
                for (String option : field.options) {
                    menu.add(option, option);
                }
                String current = fresh ? "" : instance.settings.getOrDefault(field.id, "");
                menu.select(current.isEmpty() ? field.fallback : current);
                readers.put(field.id, menu::value);
                continue;
            }
            EditText input = themedInput(theme, field.secret || fresh ? ""
                    : instance.settings.getOrDefault(field.id, ""), field.secret);
            if (field.kind == Integrations.Kind.URL) {
                input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI
                        | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            } else if (field.kind == Integrations.Kind.NUMBER) {
                input.setInputType(InputType.TYPE_CLASS_NUMBER);
            }
            if (!field.secret && !field.fallback.isEmpty()) {
                input.setHint(field.fallback);
            }
            if (support == null) {
                addField(card, theme, label, input);
            } else {
                addField(card, theme, label, input, support);
            }
            readers.put(field.id, () -> input.getText().toString());
        }
        TextView answer = new FlushText(this);
        answer.setTextColor(theme.subtext);
        answer.setTextSize(14);
        answer.setVisibility(View.GONE);
        String id = fresh ? "" : instance.id;
        String kind = definition.id;
        java.util.function.Supplier<java.util.Map<String, String>> typed = () -> {
            java.util.Map<String, String> values = new java.util.LinkedHashMap<>();
            for (java.util.Map.Entry<String, java.util.function.Supplier<String>> reader
                    : readers.entrySet()) {
                values.put(reader.getKey(), reader.getValue().get());
            }
            return values;
        };
        Button save = primaryButton(theme, fresh ? "Add" : "Save");
        save.setOnClickListener(view -> {
            IntegrationSettings.Saved saved = IntegrationSettings.save(this, id, kind,
                    nameInput.getText().toString(), typed.get());
            if (saved.problem != null) {
                Toast.makeText(this, "Not saved: " + saved.problem + ".", Toast.LENGTH_LONG)
                        .show();
                if (saved.problem.endsWith("removed meanwhile")) {
                    afterIntegrationChange(wide, null);
                }
                return;
            }
            Toast.makeText(this, fresh ? "Added. The first values arrive shortly." : "Saved.",
                    Toast.LENGTH_SHORT).show();
            afterIntegrationChange(wide, "i:" + saved.id);
        });
        Button tryIt = textButton(theme, "Try");
        tryIt.setOnClickListener(view -> {
            java.util.Map<String, String> values = typed.get();
            tryIt.setEnabled(false);
            answer.setText("Asking…");
            answer.setVisibility(View.VISIBLE);
            new Thread(() -> {
                String said = IntegrationSettings.test(this, id, kind, values);
                runOnUiThread(() -> {
                    answer.setText(said);
                    tryIt.setEnabled(true);
                });
            }, "MuralisIntegrationTry").start();
        });
        java.util.List<Button> buttons = new java.util.ArrayList<>();
        buttons.add(save);
        buttons.add(tryIt);
        if (!fresh) {
            String name = instance.name;
            Button remove = textButton(theme, "Remove");
            remove.setOnClickListener(view -> confirmRemove("Remove \"" + name + "\"?",
                    IntegrationSettings.REMOVED, () -> {
                        IntegrationSettings.remove(this, id);
                        afterIntegrationChange(wide, null);
                    }));
            buttons.add(remove);
        }
        card.addView(fittingButtonRow(buttons.toArray(new Button[0])), matchWrap());
        LinearLayout.LayoutParams answerParams = matchWrap();
        answerParams.topMargin = dp(8);
        card.addView(answer, answerParams);
        return card;
    }

    private static boolean integrationSecretSet(org.json.JSONObject entry, String fieldId) {
        org.json.JSONArray set = entry.optJSONArray("secrets_set");
        for (int index = 0; set != null && index < set.length(); index++) {
            if (fieldId.equals(set.optString(index))) {
                return true;
            }
        }
        return false;
    }

    private static String speakerSummary(KioskConfig config) {
        String state = KioskRuntimeState.speakerState();
        return (!config.networkSpeaker ? "Speaker off" : "on".equals(state) ? "Speaker on"
                : "Speaker not on") + (config.volumeButtonsDisabled ? " · buttons off"
                        : " · buttons on");
    }

    private String selectedCameraItem;

    private void showCamerasPage() {
        showCamerasPage(null);
    }

    private void showCamerasPage(String select) {
        boolean wide = widthClass() == 2;
        if (!wide && select != null) {
            showCameraItemPage(select);
            return;
        }
        currentScreen = this::showCamerasPage;
        LinearLayout page = subPage("Cameras", this::showSettings);
        KioskTheme theme = currentTheme();
        java.util.List<Cameras.Camera> cameras = KioskConfig.camerasOf(this);
        java.util.List<Cameras.Group> groups = KioskConfig.cameraGroupsOf(this);
        String chosen = null;
        if (wide) {
            chosen = cameraItemOrFirst(select != null ? select : selectedCameraItem, cameras,
                    groups);
            selectedCameraItem = chosen;
        }
        LinearLayout list = wide ? navPanel(theme) : card(theme, null);
        TextView count = new FlushText(this);
        count.setText(camerasSummary());
        list.addView(listHead(theme, "Cameras", count), listHeadParams(wide));
        if (cameras.isEmpty()) {
            TextView none = new FlushText(this);
            none.setText("No cameras yet.");
            none.setTextColor(theme.subtext);
            none.setTextSize(14);
            if (wide) {
                none.setPadding(dp(12), dp(12), dp(12), dp(12));
            }
            list.addView(none, matchWrap());
        }
        for (Cameras.Camera camera : cameras) {
            addCameraItemRow(list, theme, wide, "c:" + camera.name, camera.name, Cameras.rowLine(camera.url),
                    camera == cameras.get(0), chosen);
        }
        if (!groups.isEmpty()) {
            TextView groupCount = new FlushText(this);
            groupCount.setText(Cameras.groupsSummary(groups));
            LinearLayout.LayoutParams groupHead = listHeadParams(wide);
            groupHead.topMargin = dp(24);
            list.addView(listHead(theme, "Groups", groupCount), groupHead);
            list.setTag(null);
            for (Cameras.Group group : groups) {
                int members = Cameras.resolve(cameras, groups, group.name).size();
                addCameraItemRow(list, theme, wide, "g:" + group.name, group.name,
                        members == 1 ? "1 camera" : members + " cameras",
                        group == groups.get(0), chosen);
            }
        }
        java.util.List<Button> adds = new java.util.ArrayList<>();
        if (cameras.size() < Cameras.MAX_CAMERAS && !"c:".equals(chosen)) {
            Button addCamera = tonalButton(theme, "Add a camera");
            addCamera.setOnClickListener(view -> openCameraItem(wide, "c:"));
            adds.add(addCamera);
        }
        if (!cameras.isEmpty() && groups.size() < Cameras.MAX_GROUPS) {
            Button addGroup = tonalButton(theme, "Add a group");
            addGroup.setOnClickListener(view -> openCameraItem(wide, "g:"));
            adds.add(addGroup);
        }
        if (!adds.isEmpty()) {
            LinearLayout addRow = fittingButtonRow(adds.toArray(new Button[0]));
            if (wide) {
                addRow.setPadding(dp(12), dp(8), dp(12), dp(4));
            }
            list.addView(addRow, matchWrap());
        }
        LinearLayout.LayoutParams params = matchWrap();
        params.topMargin = dp(16);
        if (wide) {
            final String shown = chosen;
            currentScreen = () -> showCamerasPage(shown);
            page.addView(listDetailPair(list, cameraItemBox(theme, chosen, true), chosen), params);
        } else {
            page.addView(paneOf(list), params);
        }
        setContentView(scrollPage(theme, page));
        Runnable redraw = currentScreen;
        watchLists("cameras", page, () -> redrawInPlace(redraw));
    }

    private void addCameraItemRow(LinearLayout list, KioskTheme theme, boolean wide, String item,
            String name, String sub, boolean first, String chosen) {
        Runnable open = () -> openCameraItem(wide, item);
        LinearLayout row = glyphRow(theme, R.drawable.ic_cameras, name, sub, null, open, false,
                !wide);
        if (wide) {
            addMenuRow(list, theme, row, first, item.equals(chosen), open);
        } else {
            addListRow(list, theme, row, first);
        }
    }

    private void openCameraItem(boolean wide, String item) {
        hideKeyboardIfShown();
        if (wide) {
            redrawInPlace(() -> showCamerasPage(item));
        } else {
            showCameraItemPage(item);
        }
    }

    private static String cameraItemOrFirst(String item, java.util.List<Cameras.Camera> cameras,
            java.util.List<Cameras.Group> groups) {
        if (item != null) {
            if (item.equals("c:") || (item.equals("g:") && !cameras.isEmpty())) {
                return item;
            }
            if (item.startsWith("c:") && Cameras.find(cameras, item.substring(2)) != null) {
                return "c:" + Cameras.find(cameras, item.substring(2)).name;
            }
            if (item.startsWith("g:") && Cameras.findGroup(groups, item.substring(2)) != null) {
                return "g:" + Cameras.findGroup(groups, item.substring(2)).name;
            }
        }
        return cameras.isEmpty() ? "c:" : "c:" + cameras.get(0).name;
    }

    private void showCameraItemPage(String select) {
        if (widthClass() == 2) {
            showCamerasPage(select);
            return;
        }
        java.util.List<Cameras.Camera> cameras = KioskConfig.camerasOf(this);
        String item = cameraItemOrFirst(select, cameras, KioskConfig.cameraGroupsOf(this));
        currentScreen = () -> showCameraItemPage(item);
        boolean group = item.startsWith("g:");
        boolean fresh = item.length() == 2;
        LinearLayout page = subPage(fresh ? (group ? "New group" : "New camera")
                : (group ? "Edit group" : "Edit camera"), () -> showCamerasPage(null));
        KioskTheme theme = currentTheme();
        page.addView(paneOf(cameraItemBox(theme, item, false)), matchWrap());
        setContentView(scrollPage(theme, page));
    }

    private void addRtspBrands(LinearLayout card, KioskTheme theme) {
        LinearLayout brands = new LinearLayout(this);
        brands.setOrientation(LinearLayout.VERTICAL);
        brands.setVisibility(View.GONE);
        for (String[] brand : Cameras.RTSP_BRANDS) {
            TextView name = new FlushText(this);
            name.setTextSize(14);
            name.setTextColor(theme.text);
            name.setTypeface(MEDIUM);
            name.setText(brand[0]);
            LinearLayout.LayoutParams nameParams = matchWrapClose();
            nameParams.topMargin = dp(10);
            brands.addView(name, nameParams);
            TextView line = new FlushText(this);
            line.setTextSize(13);
            line.setTextColor(theme.subtext);
            line.setTextIsSelectable(true);
            line.setText(brand[1] + (brand[2].isEmpty() ? "" : "\n" + brand[2]));
            brands.addView(line, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        Button toggle = textButton(theme, "RTSP addresses by brand");
        android.graphics.drawable.Drawable more = getDrawable(R.drawable.ic_expand_more).mutate();
        more.setTint(theme.accent);
        more.setBounds(0, 0, dp(18), dp(18));
        toggle.setCompoundDrawablesRelative(null, null, more, null);
        toggle.setCompoundDrawablePadding(dp(4));
        toggle.setOnClickListener(view -> brands.setVisibility(
                brands.getVisibility() == View.GONE ? View.VISIBLE : View.GONE));
        card.addView(fittingButtonRow(toggle), matchWrapClose());
        card.addView(brands, matchWrapClose());
    }

    private LinearLayout cameraItemBox(KioskTheme theme, String item, boolean wide) {
        java.util.List<Cameras.Camera> cameras = KioskConfig.camerasOf(this);
        String name = item.substring(2);
        if (item.startsWith("g:")) {
            return cameraGroupCard(theme, cameras,
                    name.isEmpty() ? null : Cameras.findGroup(KioskConfig.cameraGroupsOf(this), name),
                    wide);
        }
        Cameras.Camera camera = name.isEmpty() ? null : Cameras.find(cameras, name);
        return cameraCard(theme, camera, camera == null ? null : KioskConfig.cameraLoginsOf(this)
                .get(camera.name.toLowerCase(java.util.Locale.ROOT)), wide);
    }

    private void afterCameraChange(boolean wide, String item) {
        if (wide) {
            redrawInPlace(() -> showCamerasPage(item));
        } else {
            showCamerasPage(null);
        }
    }

    private LinearLayout cameraCard(KioskTheme theme, Cameras.Camera camera, Cameras.Login login,
            boolean wide) {
        boolean fresh = camera == null;
        LinearLayout card = card(theme, fresh ? "Add a camera" : camera.name);
        EditText nameInput = proseInput(theme, fresh ? "" : camera.name);
        addField(card, theme, "Name", nameInput);
        EditText urlInput = themedInput(theme, fresh ? "" : camera.url, false);
        urlInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        addField(card, theme, "Address", urlInput, Cameras.ADDRESS_HINT);
        addRtspBrands(card, theme);
        EditText fullInput = themedInput(theme, fresh ? "" : camera.full, false);
        fullInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        addField(card, theme, "Full-screen address (optional)", fullInput);
        EditText userInput = themedInput(theme, login == null ? "" : login.user, false);
        addField(card, theme, "User", userInput);
        EditText passwordInput = themedInput(theme, "", true);
        addField(card, theme, "Password", passwordInput,
                login != null && !login.password.isEmpty() ? "Stored. Empty keeps the stored one." : null);
        Button save = primaryButton(theme, fresh ? "Add" : "Save");
        String was = fresh ? "" : camera.name;
        save.setOnClickListener(view -> {
            String problem = KioskService.saveCamera(this, was, nameInput.getText().toString(),
                    urlInput.getText().toString(), fullInput.getText().toString(),
                    userInput.getText().toString(), passwordInput.getText().toString());
            if (problem != null) {
                Toast.makeText(this, "Not saved: " + problem + ".", Toast.LENGTH_LONG).show();
                if (problem.endsWith("removed meanwhile")) {
                    afterCameraChange(wide, null);
                }
                return;
            }
            afterCameraChange(wide, "c:" + nameInput.getText().toString().trim());
        });
        if (fresh) {
            card.addView(fittingButtonRow(save), matchWrap());
        } else {
            Button show = textButton(theme, "Show");
            show.setOnClickListener(view -> {
                KioskService service = KioskService.liveService();
                String refused = service == null ? "the service is not running"
                        : service.cameraShow(was, Automations.SHOW_POPUP);
                if (refused != null) {
                    Toast.makeText(this, "Not shown: " + refused + ".", Toast.LENGTH_LONG).show();
                    return;
                }
                showDashboard(KioskConfig.load(this).dashboardUrl);
            });
            Button remove = textButton(theme, "Remove");
            remove.setOnClickListener(view -> confirmRemove("Remove \"" + was + "\"?",
                    Cameras.REMOVED, () -> {
                        KioskService.removeCamera(this, was);
                        afterCameraChange(wide, null);
                    }));
            card.addView(fittingButtonRow(save, show, remove), matchWrap());
        }
        return card;
    }

    private LinearLayout cameraGroupCard(KioskTheme theme, java.util.List<Cameras.Camera> cameras,
            Cameras.Group group, boolean wide) {
        boolean fresh = group == null;
        LinearLayout card = card(theme, fresh ? "Add a group" : group.name);
        EditText nameInput = proseInput(theme, fresh ? "" : group.name);
        addField(card, theme, "Name", nameInput);
        card.addView(fieldCaption(theme, "Cameras"), matchWrapClose());
        java.util.List<CompoundButton> ticks = new java.util.ArrayList<>();
        for (Cameras.Camera camera : cameras) {
            CheckBox tick = new CheckBox(this);
            tick.setText(camera.name);
            tick.setTextColor(theme.text);
            tick.setTextSize(16);
            tick.setButtonTintList(ColorStateList.valueOf(theme.accent));
            tick.setMinHeight(dp(48));
            tick.setTag(camera.name);
            boolean member = false;
            if (!fresh) {
                for (String one : group.cameras) {
                    member |= one.equalsIgnoreCase(camera.name);
                }
            }
            tick.setChecked(member);
            ticks.add(tick);
            card.addView(tick, matchWrap());
        }
        Button save = primaryButton(theme, fresh ? "Add" : "Save");
        String was = fresh ? "" : group.name;
        save.setOnClickListener(view -> {
            java.util.List<String> members = new java.util.ArrayList<>();
            for (CompoundButton tick : ticks) {
                if (tick.isChecked()) {
                    members.add((String) tick.getTag());
                }
            }
            String problem = KioskService.saveCameraGroup(this, was,
                    nameInput.getText().toString(), members);
            if (problem != null) {
                Toast.makeText(this, "Not saved: " + problem + ".", Toast.LENGTH_LONG).show();
                if (problem.endsWith("removed meanwhile")) {
                    afterCameraChange(wide, null);
                }
                return;
            }
            afterCameraChange(wide, "g:" + nameInput.getText().toString().trim());
        });
        if (fresh) {
            card.addView(fittingButtonRow(save), matchWrap());
        } else {
            Button show = textButton(theme, "Show");
            show.setOnClickListener(view -> {
                KioskService service = KioskService.liveService();
                String refused = service == null ? "the service is not running"
                        : service.cameraShow(was, Automations.SHOW_POPUP);
                if (refused != null) {
                    Toast.makeText(this, "Not shown: " + refused + ".", Toast.LENGTH_LONG).show();
                    return;
                }
                showDashboard(KioskConfig.load(this).dashboardUrl);
            });
            Button remove = textButton(theme, "Remove");
            remove.setOnClickListener(view -> confirmRemove("Remove \"" + was + "\"?",
                    Cameras.GROUP_REMOVED, () -> {
                        KioskService.removeCameraGroup(this, was);
                        afterCameraChange(wide, null);
                    }));
            card.addView(fittingButtonRow(save, show, remove), matchWrap());
        }
        return card;
    }

    private MenuField cameraTargetMenu(LinearLayout card, KioskTheme theme, String label,
            java.util.List<String> cameras, java.util.List<String> groups, String chosen) {
        MenuField menu = new MenuField(card, theme, label);
        for (String name : cameras) {
            menu.add(name, name);
        }
        for (String name : groups) {
            menu.add(name + " (group)", name);
        }
        if (!chosen.isEmpty() && !menu.values.contains(chosen)) {
            // A camera or group removed since: kept, so saving the rule does not move it.
            menu.add(chosen + " (gone)", chosen);
        }
        menu.select(chosen);
        return menu;
    }

    private static String browserBaseline(BrowserOptions.Settings browser) {
        return browser.userAgent + "|" + browser.textSize + "|" + browser.pageZoom + "|"
                + browser.dark + "|" + browser.backAfterSeconds + "|" + browser.signInUser;
    }

    private void showLightColour(KioskTheme theme, RadioGroup group, int color) {
        String rgb = StatusLight.formatColor(color);
        if (group.findViewWithTag(rgb) == null) {
            View first = group.getChildAt(0);
            if (first != null && StatusLight.nameOf(
                    StatusLight.parseColor(String.valueOf(first.getTag()))) == null) {
                group.removeView(first);
            }
            RadioButton raw = radioChoice(theme, group, rgb, rgb);
            group.removeView(raw);
            group.addView(raw, 0, raw.getLayoutParams());
        }
        checkRadioIfChanged(group, rgb);
    }

    private RadioButton radioChoice(
            KioskTheme theme, RadioGroup group, String label, String value) {
        RadioButton radio = new RadioButton(this);
        radio.setText(label);
        radio.setTextColor(theme.text);
        radio.setTextSize(16);
        radio.setMinHeight(dp(48));
        radio.setMinimumHeight(dp(48));
        radio.setButtonTintList(selectionTint(theme));
        radio.setId(View.generateViewId());
        radio.setTag(value);
        LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        group.addView(radio, rowParams);
        return radio;
    }

    /**
     * Only when it is not checked already, so following an external change never fires the
     * listener.
     */
    private static void checkRadioIfChanged(RadioGroup group, String value) {
        for (int index = 0; index < group.getChildCount(); index++) {
            View child = group.getChildAt(index);
            if (value.equals(child.getTag())) {
                if (group.getCheckedRadioButtonId() != child.getId()) {
                    group.check(child.getId());
                }
                return;
            }
        }
    }

    private KioskTheme currentTheme() {
        String mode = themeMode();
        boolean light = THEME_SYSTEM.equals(mode)
                ? (getResources().getConfiguration().uiMode
                        & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                        != android.content.res.Configuration.UI_MODE_NIGHT_YES
                : THEME_LIGHT.equals(mode);
        return KioskTheme.of(light);
    }

    private String themeMode() {
        android.content.SharedPreferences prefs = KioskConfig.storageContext(this)
                .getSharedPreferences(UI_PREFERENCES, MODE_PRIVATE);
        String mode = prefs.getString(CONFIGURATION_THEME, null);
        if (mode == null && prefs.contains(LIGHT_CONFIGURATION_THEME)) {
            mode = prefs.getBoolean(LIGHT_CONFIGURATION_THEME, false) ? THEME_LIGHT : THEME_DARK;
            prefs.edit().putString(CONFIGURATION_THEME, mode)
                    .remove(LIGHT_CONFIGURATION_THEME).apply();
        }
        boolean canFollow = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q;
        if (mode == null || THEME_SYSTEM.equals(mode) && !canFollow) {
            return canFollow ? THEME_SYSTEM : THEME_LIGHT;
        }
        return mode;
    }

    private static final class FocusRing extends android.graphics.drawable.Drawable {
        private final android.graphics.Paint paint =
                new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.RectF box = new android.graphics.RectF();

        FocusRing(int color, int width) {
            paint.setStyle(android.graphics.Paint.Style.STROKE);
            paint.setColor(color);
            paint.setStrokeWidth(width);
        }

        @Override
        public void draw(android.graphics.Canvas canvas) {
            float half = paint.getStrokeWidth() / 2f;
            box.set(getBounds());
            box.inset(half, half);
            float radius = Math.min(box.height() / 2f, paint.getStrokeWidth() * 16f / 3f);
            canvas.drawRoundRect(box, radius, radius, paint);
        }

        @Override
        public void setAlpha(int alpha) {
            paint.setAlpha(alpha);
        }

        @Override
        public void setColorFilter(android.graphics.ColorFilter filter) {
            paint.setColorFilter(filter);
        }

        @Override
        public int getOpacity() {
            return android.graphics.PixelFormat.TRANSLUCENT;
        }
    }

    /** A control, never a web page, which draws its own focus and fills the screen. */
    private static boolean wantsFocusRing(View view) {
        return view != null && view.getForeground() == null
                && !(view instanceof android.webkit.WebView);
    }

    private Runnable pinPrompt;

    /**
     * A new screen takes a pop-up with it, so the pop-up is closed properly first, or its camera
     * would keep streaming.
     */
    @Override
    public void setContentView(View view) {
        if (popupView != null && !popupOverApp) {
            closePopup();
        }
        super.setContentView(view);
        pageBack = pendingBack;
        pendingBack = null;
        // The control focused while the screen was built gets its ring too: the focus listener
        // hears only later changes.
        if (!KioskConfig.hasTouchscreen(this)) {
            view.post(() -> {
                View focused = getCurrentFocus();
                if (wantsFocusRing(focused)) {
                    focused.setForeground(new FocusRing(currentTheme().accent, dp(3)));
                }
            });
        }
    }

    /** Joined on NUL, which none of them can contain. */
    private static String connectionBaselineOf(KioskConfig config) {
        return config.dashboardUrl + '\u0000' + config.deviceId + '\u0000' + config.mqttHost
                + '\u0000' + config.mqttPort + '\u0000' + config.mqttUsername + '\u0000'
                + config.mqttPassword + '\u0000' + config.mqttTls + '\u0000' + config.httpPort
                + '\u0000' + config.fleetPort;
    }

    private void showConfiguration(KioskConfig config) {
        // Loaded fresh: after a rotation the passed object carries half-typed values.
        connectionBaseline = connectionBaselineOf(KioskConfig.load(this));
        // setStatusBarDisabled has no effect outside lock task.
        applyKioskPolicy();
        setDashboardFullscreen(true);
        recorderVisible = false;
        wizardVisible = false;
        // The record goes too, so the dashboard opened afterwards is the page and not Ambient
        // coming back.
        stopScreensaver("settings opened");
        destroyWebView();
        kioskStopped = false;
        configurationVisible = true;
        publishOperatorScreenState();
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        enterImmersiveMode();

        KioskTheme theme = currentTheme();
        LinearLayout page = pageColumn(theme);
        page.addView(pageHeading(theme, titleText(theme, "Muralis"), config.deviceId, null, null,
                themeToggle(theme), true), matchWrap());
        LinearLayout provisioningNotice = provisioningNotice(theme);
        Button launcherPrompt = defaultLauncherPrompt(theme);
        if (provisioningNotice != null) {
            if (launcherPrompt != null) {
                provisioningNotice.addView(buttonRow(launcherPrompt), matchWrapClose());
            }
            page.addView(provisioningNotice, matchWrap());
        } else if (launcherPrompt != null) {
            page.addView(buttonRow(launcherPrompt), matchWrap());
        }

        LinearLayout dashboardCard = sectionBody(theme);
        String storedKey = KioskConfig.dashboardShowsOf(this);
        String draftKey = dashboardDraft != null ? dashboardDraft : storedKey;
        boolean showsApp = KioskCommandDispatcher.DASHBOARD_APP.equals(draftKey);
        boolean showsCameras = KioskCommandDispatcher.DASHBOARD_CAMERAS.equals(draftKey);
        boolean showsPage = !showsApp && !showsCameras;
        String chosenApp = KioskConfig.chosenAppOf(this);
        String chosenCameras = KioskConfig.dashboardCamerasOf(this);
        boolean offerCameras = KioskCommandDispatcher.DASHBOARD_CAMERAS.equals(storedKey)
                || !KioskConfig.camerasOf(this).isEmpty()
                || !KioskConfig.cameraGroupsOf(this).isEmpty();
        LinearLayout.LayoutParams showsParams = matchWrapClose();
        showsParams.topMargin = dp(8);
        java.util.List<String[]> offered = new java.util.ArrayList<>();
        for (String[] choice : KioskCommandDispatcher.DASHBOARD_WORDS) {
            if (!KioskCommandDispatcher.DASHBOARD_CAMERAS.equals(choice[0]) || offerCameras) {
                offered.add(choice);
            }
        }
        String[] offeredWords = new String[offered.size()];
        int shownIndex = 0;
        for (int index = 0; index < offered.size(); index++) {
            offeredWords[index] = offered.get(index)[1];
            if (offered.get(index)[0].equals(draftKey)) {
                shownIndex = index;
            }
        }
        dashboardCard.addView(segmentedChoice(theme, offeredWords, shownIndex, index -> {
            draftDashboard(offered.get(index)[0]);
            redrawThisScreen();
        }), showsParams);
        if (dashboardPending()) {
            TextView now = new FlushText(this);
            now.setTextColor(theme.subtext);
            now.setTextSize(13);
            now.setText("Shows now: " + dashboardSummary(config));
            dashboardCard.addView(now, matchWrapClose());
        }
        if (showsPage) {
            addSharedLine(dashboardCard, theme, "dashboard");
        }
        if (showsCameras) {
            dashboardCard.addView(glyphRow(theme, R.drawable.ic_cameras,
                    chosenCameras.isEmpty() ? "No camera chosen yet" : chosenCameras,
                    "Choose the cameras", null, this::showCameraViewPage, false, true),
                    matchWrapClose());
        }
        // The box holds what is stored and nothing else; the example is a hint, or a fresh panel
        // would save and load it.
        EditText urlInput = themedInput(theme, config.dashboardUrl, false);
        urlInput.setHint("For example " + KioskCommandDispatcher.EXAMPLE_DASHBOARD_URL);
        urlInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        if (showsPage) {
            addField(dashboardCard, theme, "Dashboard URL", urlInput);
        }
        EditText deviceIdInput = themedInput(theme, config.deviceId, false);
        Button openOnce = secondaryButton(theme, "Open once");
        openOnce.setOnClickListener(view -> {
            String once = normalizeUrl(urlInput.getText().toString());
            String problem = KioskCommandDispatcher.validateDashboardUrl(once);
            if (problem != null) {
                Toast.makeText(this, "Not opened: " + problem + ".", Toast.LENGTH_LONG).show();
                return;
            }
            Toast.makeText(this, "Opened once, not saved as the dashboard",
                    Toast.LENGTH_SHORT).show();
            showDashboard(once);
            pageAway = true;
            touchedSinceHome = true;
        });
        if (showsApp) {
            TextView appLine = new FlushText(this);
            appLine.setTextColor(chosenApp.isEmpty() ? theme.subtext : theme.text);
            appLine.setTextSize(16);
            appLine.setText(chosenApp.isEmpty() ? "No app chosen yet"
                    : KioskConfig.appLockLabelOf(this));
            dashboardCard.addView(appLine, matchWrapClose());
            String appProblem = chosenApp.isEmpty() ? null : AppLock.problem(this, chosenApp);
            if (appProblem != null) {
                TextView problemLine = new FlushText(this);
                problemLine.setTextColor(theme.bad);
                problemLine.setTextSize(14);
                problemLine.setText(Character.toUpperCase(appProblem.charAt(0))
                        + appProblem.substring(1) + ".");
                dashboardCard.addView(problemLine, matchWrapClose());
            }
            Button appLockMore = textButtonOnward(theme, "Choose the app");
            appLockMore.setOnClickListener(view -> showAppLockPage());
            dashboardCard.addView(buttonRow(appLockMore), matchWrap());
        } else if (showsPage) {
            dashboardCard.addView(buttonRow(openOnce), matchWrap());
            TextView openOnceMeaning = new FlushText(this);
            openOnceMeaning.setTextSize(13);
            openOnceMeaning.setTextColor(theme.subtext);
            openOnceMeaning.setText(HttpAdminServer.OPEN_ONCE_MEANING);
            dashboardCard.addView(openOnceMeaning, matchWrapClose());
            Button browserMore = textButtonOnward(theme, "Page options");
            browserMore.setOnClickListener(view -> showBrowserOptionsPage());
            dashboardCard.addView(buttonRow(browserMore), matchWrap());
        }
        Button saveDashboard = primaryButton(theme, "Save");
        TextView notSaved = new FlushText(this);
        notSaved.setText("Not saved");
        notSaved.setTextColor(theme.subtext);
        notSaved.setTextSize(14);
        LinearLayout saveRow = new LinearLayout(this);
        saveRow.setGravity(Gravity.CENTER_VERTICAL);
        saveRow.addView(saveDashboard);
        LinearLayout.LayoutParams notSavedParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        notSavedParams.leftMargin = dp(16);
        saveRow.addView(notSaved, notSavedParams);
        String storedUrl = config.dashboardUrl;
        Runnable paintSave = () -> saveRow.setVisibility(dashboardPending()
                || !normalizeUrl(urlInput.getText().toString()).equals(storedUrl)
                && !urlInput.getText().toString().trim().equals(storedUrl)
                ? View.VISIBLE : View.GONE);
        urlInput.addTextChangedListener(new android.text.TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence text, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence text, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(android.text.Editable text) {
                paintSave.run();
            }
        });
        saveDashboard.setOnClickListener(view -> {
            hideKeyboard(urlInput);
            String refused = saveDashboardChoice(urlInput.getText().toString());
            if (refused != null) {
                Toast.makeText(this, "Not saved: " + refused + ".", Toast.LENGTH_LONG).show();
                redrawThisScreen();
                return;
            }
            Toast.makeText(this, "Saved", Toast.LENGTH_SHORT).show();
            applyKioskPolicy();
            redrawThisScreen();
        });
        paintSave.run();
        dashboardCard.addView(saveRow, matchWrap());


        LinearLayout mqttCard = sectionBody(theme);
        addSharedLine(mqttCard, theme, "mqtt");
        EditText brokerInput = themedInput(theme, config.mqttHost, false);
        brokerInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        addField(mqttCard, theme, "Broker host", brokerInput);
        EditText portInput = themedInput(theme, Integer.toString(config.mqttPort), false);
        portInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        addField(mqttCard, theme, "Broker port", portInput);
        EditText usernameInput = themedInput(theme, config.mqttUsername, false);
        addField(mqttCard, theme, "Username", usernameInput);
        // A stored password in a masked box is one input-type switch away from being read.
        EditText passwordInput = themedInput(theme, "", true);
        addField(mqttCard, theme, "Password", passwordInput, "Blank keeps the current one.");
        CompoundButton tlsSwitch = themedSwitch(theme, "Encrypted (TLS)", config.mqttTls);
        mqttCard.addView(tlsSwitch, matchWrapClose());
        addMqttTrust(mqttCard, theme, config);
        TextView mqttState = new FlushText(this);
        mqttState.setTextSize(13);
        mqttState.setTextColor(theme.subtext);
        LinearLayout.LayoutParams mqttStateParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mqttStateParams.topMargin = dp(10);
        mqttCard.addView(mqttState, mqttStateParams);



        LinearLayout httpCard = sectionBody(theme);
        addSharedLine(httpCard, theme, "web_admin");
        EditText httpPortInput = themedInput(theme, Integer.toString(config.httpPort), false);
        httpPortInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        addField(httpCard, theme, "Port", httpPortInput);
        urlInput.setOnFocusChangeListener((view, hasFocus) -> {
            clearPrecheck(urlInput, theme);
            String typed = normalizeUrl(urlInput.getText().toString());
            if (!hasFocus && !typed.isEmpty()) {
                runPrecheck(urlInput, theme, () -> SettingProbe.dashboardUrl(
                        FleetProfile.fillPlaceholders(this, typed)));
            }
        });
        Runnable checkBroker = () -> {
            clearPrecheck(brokerInput, theme);
            String host = brokerInput.getText().toString().trim();
            Integer brokerPort = parsePortStrict(portInput.getText().toString());
            if (host.isEmpty()) {
                mqttState.setTextColor(theme.subtext);
                mqttState.setText("No broker configured");
                return;
            }
            if (brokerPort == null) {
                clearPrecheck(portInput, theme);
                outlineField(portInput, theme, theme.bad, 2);
                mqttState.setTextColor(theme.bad);
                mqttState.setText("Broker port must be a number between 1 and 65535");
                return;
            }
            mqttState.setTextColor(theme.subtext);
            mqttState.setText("Checking " + host + ":" + brokerPort + "...");
            int generation = precheckGeneration.merge(brokerInput, 1, Integer::sum);
            new Thread(() -> {
                SettingProbe.Verdict verdict = SettingProbe.mqttHost(host, brokerPort);
                mainHandler.post(() -> {
                    Integer current = precheckGeneration.get(brokerInput);
                    // The page, not the box: from 840 dp only the open section's body is in the
                    // view tree, so a detached box would drop the answer and leave "Checking ...".
                    if (!page.isAttachedToWindow() || current == null || current != generation) {
                        return;
                    }
                    outlineField(brokerInput, theme, verdict.ok ? theme.ok : theme.bad, 2);
                    mqttState.setTextColor(verdict.ok ? theme.ok : theme.bad);
                    mqttState.setText(verdict.ok
                            ? "Broker reachable at " + host + ":" + brokerPort
                            : "Broker unreachable: " + verdict.detail);
                });
            }, "MuralisPrecheck").start();
        };
        brokerInput.setOnFocusChangeListener((view, hasFocus) -> {
            if (!hasFocus) {
                checkBroker.run();
            }
        });
        portInput.setOnFocusChangeListener((view, hasFocus) -> {
            if (!hasFocus) {
                clearPrecheck(portInput, theme);
                checkBroker.run();
            }
        });
        int memberPortNow = KioskConfig.fleetPortOf(this);
        httpPortInput.setOnFocusChangeListener((view, hasFocus) -> {
            clearPrecheck(httpPortInput, theme);
            String typed = httpPortInput.getText().toString().trim();
            int bound = KioskRuntimeState.httpAdminListening()
                    ? KioskRuntimeState.httpAdminPort() : -1;
            if (!hasFocus && !typed.isEmpty()) {
                runPrecheck(httpPortInput, theme,
                        () -> SettingProbe.adminPort(typed, bound, memberPortNow));
            }
        });
        EditText httpAdminPasswordInput = themedInput(theme, "", true);
        addField(httpCard, theme, "Admin password", httpAdminPasswordInput,
                config.httpAdminPassword.isEmpty()
                        ? "None set. Saved when the keyboard closes."
                        : "Blank keeps the current one. Saved when the keyboard closes.");
        // Applied on blur, or the web admin would keep the old password until somebody leaves the
        // screen. The server binds on the service's queue, so the status line is read again later.
        Runnable[] refreshWebAdmin = new Runnable[1];
        httpAdminPasswordInput.setOnFocusChangeListener((view, hasFocus) -> {
            String typed = httpAdminPasswordInput.getText().toString();
            if (!hasFocus && !typed.isEmpty()) {
                applyHttpAdminPassword(typed);
                mainHandler.postDelayed(refreshWebAdmin[0], 700);
                mainHandler.postDelayed(refreshWebAdmin[0], 2_000);
            }
        });
        TextView httpState = new FlushText(this);
        httpState.setTextSize(13);
        TextView certificateNote = new FlushText(this);
        certificateNote.setTextColor(theme.subtext);
        certificateNote.setTextSize(12);
        LinearLayout certificateChoice = new LinearLayout(this);
        certificateChoice.setOrientation(LinearLayout.VERTICAL);
        LinearLayout certificateDelete = new LinearLayout(this);
        certificateDelete.setOrientation(LinearLayout.VERTICAL);
        TextView fingerprintView = new FlushText(this);
        fingerprintView.setTypeface(Typeface.MONOSPACE);
        fingerprintView.setTextSize(12);
        fingerprintView.setTextColor(theme.subtext);
        fingerprintView.setBackground(theme.panel(theme.lowest(), dp(8)));
        int monoPad = dp(12);
        fingerprintView.setPadding(monoPad, monoPad, monoPad, monoPad);
        fingerprintView.setVisibility(View.GONE);
        Button webAdminToggle = secondaryButton(theme,
                config.webAdminEnabled ? "Turn web admin off" : "Turn web admin on");
        webAdminToggle.setOnClickListener(view -> {
            KioskConfig current = KioskConfig.load(this);
            boolean enable = !current.webAdminEnabled;
            KioskConfig.edit(this).webAdminEnabled(enable).apply();
            KioskService.reloadConfiguration(this);
            KioskService.publishTelemetrySoon(this);
            if (enable && current.httpAdminPassword.length() < MIN_HTTP_ADMIN_PASSWORD_LENGTH) {
                Toast.makeText(this, "Web admin on, but the web admin will not start until an admin "
                        + "password of at least " + MIN_HTTP_ADMIN_PASSWORD_LENGTH
                        + " characters is set", Toast.LENGTH_LONG).show();
            } else {
                Toast.makeText(this, enable ? "Web admin on" : "Web admin off",
                        Toast.LENGTH_SHORT).show();
            }
            refreshWebAdminControls(webAdminToggle, httpState, fingerprintView, theme);
            mainHandler.postDelayed(() -> refreshWebAdminControls(webAdminToggle, httpState,
                    fingerprintView, theme), 700);
        });
        httpCard.addView(buttonRow(webAdminToggle), matchWrap());
        refreshWebAdmin[0] = () -> refreshWebAdminControls(webAdminToggle, httpState,
                fingerprintView, theme);
        refreshWebAdmin[0].run();
        checkBroker.run();
        LinearLayout.LayoutParams httpStateParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        httpStateParams.topMargin = dp(10);
        httpCard.addView(httpState, httpStateParams);
        httpCard.addView(certificateChoice, matchWrap());
        LinearLayout.LayoutParams noteParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        noteParams.topMargin = dp(12);
        httpCard.addView(certificateNote, noteParams);
        LinearLayout.LayoutParams fingerprintParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        fingerprintParams.topMargin = dp(8);
        httpCard.addView(fingerprintView, fingerprintParams);
        httpCard.addView(certificateDelete, matchWrap());
        paintCertificate(certificateChoice, certificateNote, certificateDelete, theme);


        LinearLayout displayCard = sectionBody(theme);
        addSharedLine(displayCard, theme, "display");
        final CompoundButton autoBrightnessInput;
        // So saving the form can tell a change from an unchanged switch: applying the current value
        // again would open Android's Settings on every save without WRITE_SETTINGS.
        final boolean autoBrightnessWasOn = KioskService.isAutoBrightnessOn(this);
        final SeekBar brightnessInput = new SeekBar(this);
        final TextView brightnessValue = new FlushText(this);
        TextView brightnessCaption = fieldCaption(theme, "Brightness");
        LinearLayout.LayoutParams brightnessCaptionParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        brightnessCaptionParams.topMargin = dp(14);
        displayCard.addView(brightnessCaption, brightnessCaptionParams);
        if (!KioskService.canWriteSystemSettings(this)) {
            TextView needsGrant = new FlushText(this);
            needsGrant.setTextColor(theme.bad);
            needsGrant.setTextSize(13);
            needsGrant.setText("Needs the \"Modify system settings\" permission.");
            displayCard.addView(needsGrant, matchWrapClose());
            Button grantWriteSettings = secondaryButton(theme, "Grant now");
            grantWriteSettings.setOnClickListener(view -> offerWriteSettingsGrant());
            displayCard.addView(buttonRow(grantWriteSettings), matchWrap());
            watchForWriteSettingsGrant();
        } else {
            stopWatchingWriteSettings();
        }
        if (KioskService.hasLightSensor(this)) {
            autoBrightnessInput = themedSwitch(theme,
                    "Automatic brightness",
                    autoBrightnessWasOn);
            autoBrightnessInput.setOnCheckedChangeListener((button, checked) -> {
                if (syncingBrightness) {
                    return;
                }
                if (KioskService.applyAutoBrightness(this, checked)) {
                    // Automatic mode does nothing until any window override is out of the way.
                    setWindowBrightness(-1);
                    KioskService.publishTelemetrySoon(this);
                } else if (!KioskService.canWriteSystemSettings(this)) {
                    button.setChecked(!checked);
                    offerWriteSettingsGrant();
                    return;
                }
                applyBrightnessEnabledState(brightnessInput, brightnessValue, theme);
            });
            displayCard.addView(autoBrightnessInput, matchWrapClose());
        } else {
            autoBrightnessInput = null;
            TextView noSensor = new FlushText(this);
            noSensor.setTextColor(theme.subtext);
            noSensor.setTextSize(13);
            noSensor.setText("No light sensor: brightness is set by hand.");
            displayCard.addView(noSensor, matchWrapClose());
        }

        LinearLayout brightnessRow = new LinearLayout(this);
        brightnessRow.setOrientation(LinearLayout.HORIZONTAL);
        brightnessRow.setGravity(Gravity.CENTER_VERTICAL);
        brightnessInput.setMax(100);
        int startingPercent = KioskService.currentBrightnessPercent(this);
        brightnessInput.setProgress(startingPercent < 1 ? 50 : startingPercent);
        brightnessInput.getProgressDrawable().setColorFilter(
                theme.accent, android.graphics.PorterDuff.Mode.SRC_IN);
        brightnessInput.getThumb().setColorFilter(
                theme.accent, android.graphics.PorterDuff.Mode.SRC_IN);
        brightnessValue.setTextColor(theme.text);
        brightnessValue.setTextSize(14);
        brightnessValue.setMinWidth(dp(52));
        brightnessValue.setGravity(Gravity.END);
        brightnessInput.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                brightnessValue.setText(Math.max(1, progress) + "%");
                if (!fromUser) {
                    return;
                }
                // Coalesced while the finger is moving: a SeekBar reports every pixel, and each
                // report is a settings write.
                mainHandler.removeCallbacks(brightnessApplyTask);
                pendingBrightnessPercent = Math.max(1, progress);
                mainHandler.postDelayed(brightnessApplyTask, BRIGHTNESS_APPLY_DELAY_MS);
            }

            @Override
            public void onStartTrackingTouch(SeekBar bar) {
                draggingBrightness = true;
            }

            @Override
            public void onStopTrackingTouch(SeekBar bar) {
                draggingBrightness = false;
                // The final position always lands, whatever the coalescing did with the ones
                // before.
                mainHandler.removeCallbacks(brightnessApplyTask);
                pendingBrightnessPercent = Math.max(1, bar.getProgress());
                brightnessApplyTask.run();
            }
        });
        LinearLayout.LayoutParams barParams = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        brightnessRow.addView(brightnessInput, barParams);
        brightnessRow.addView(brightnessValue, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        displayCard.addView(brightnessRow, matchWrapClose());

        TextView brightnessNote = new FlushText(this);
        brightnessNote.setTextColor(theme.subtext);
        brightnessNote.setTextSize(12);
        displayCard.addView(brightnessNote, matchWrapClose());
        brightnessModeNote = brightnessNote;
        applyBrightnessEnabledState(brightnessInput, brightnessValue, theme);
        watchBrightness(autoBrightnessInput, brightnessInput, brightnessValue, theme);

        TextView orientationLabel = fieldCaption(theme, "Orientation");
        LinearLayout.LayoutParams orientationLabelParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        orientationLabelParams.topMargin = dp(14);
        displayCard.addView(orientationLabel, orientationLabelParams);

        RadioGroup orientationInput = new RadioGroup(this);
        for (String[] choice : KioskCommandDispatcher.ORIENTATION_WORDS) {
            if (!KioskConfig.ORIENTATION_AUTO.equals(choice[0])
                    || KioskService.hasAccelerometer(this)) {
                radioChoice(theme, orientationInput, choice[1], choice[0]);
            }
        }
        checkRadioIfChanged(orientationInput, config.orientation);
        orientationInput.setOnCheckedChangeListener((group, checkedId) -> {
            View checked = group.findViewById(checkedId);
            if (checked == null) {
                return;
            }
            String value = (String) checked.getTag();
            applyLiveSetting(editor -> editor.orientation(value));
            // Applied here as well as saved: this screen does not go through KioskService, so it
            // never receives the broadcast that turns the window.
            applyOrientation();
        });
        displayCard.addView(orientationInput, matchWrapClose());

        TextView displayOffLabel = fieldCaption(theme, "Display off method");
        LinearLayout.LayoutParams displayOffLabelParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        displayOffLabelParams.topMargin = dp(14);
        displayCard.addView(displayOffLabel, displayOffLabelParams);

        RadioGroup displayOffInput = new RadioGroup(this);
        if (KioskService.isDeviceOwner(this)) {
            for (String[] choice : KioskCommandDispatcher.DISPLAY_OFF_WORDS) {
                radioChoice(theme, displayOffInput, choice[1], choice[0]);
            }
            checkRadioIfChanged(displayOffInput, config.displayOffMethod);
        } else {
            RadioButton film = radioChoice(theme, displayOffInput,
                    KioskCommandDispatcher.wordOf(KioskCommandDispatcher.DISPLAY_OFF_WORDS,
                            DisplayOffPolicy.FILM), DisplayOffPolicy.FILM);
            displayOffInput.check(film.getId());
            film.setEnabled(false);
            film.setTextColor(theme.subtext);
        }
        displayCard.addView(displayOffInput, matchWrapClose());
        if (KioskService.isDeviceOwner(this)) {
            TextView displayOffMeaning = new FlushText(this);
            displayOffMeaning.setTextSize(13);
            displayOffMeaning.setTextColor(theme.subtext);
            displayOffMeaning.setText(HttpAdminServer.DISPLAY_OFF_MEANING);
            displayCard.addView(displayOffMeaning, matchWrapClose());
        }

        TextView displayOffNote = new FlushText(this);
        displayOffNote.setTextSize(12);
        paintDisplayOffNote(displayOffNote, theme);
        displayCard.addView(displayOffNote, matchWrapClose());

        displayOffInput.setOnCheckedChangeListener((group, checkedId) -> {
            View checked = group.findViewById(checkedId);
            if (checked == null || syncingLiveControls) {
                return;
            }
            // Through DarkWatch: setting the method also forgets a recorded bad sleep, and the two
            // must never be stored apart.
            DarkWatch.setMethod(this, (String) checked.getTag());
            KioskService.publishTelemetrySoon(this);
            paintDisplayOffNote(displayOffNote, theme);
        });

        StatusLight.State light = KioskConfig.statusLightOf(this);
        CompoundButton lightInput = themedSwitch(theme,
                "Status light", light.on);
        displayCard.addView(lightInput, matchWrapClose());
        TextView lightColourLabel = fieldCaption(theme, "Status light colour");
        LinearLayout.LayoutParams lightColourParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lightColourParams.topMargin = dp(14);
        displayCard.addView(lightColourLabel, lightColourParams);
        RadioGroup lightColourInput = new RadioGroup(this);
        for (String[] named : StatusLight.NAMED) {
            radioChoice(theme, lightColourInput, named[0], named[1]);
        }
        showLightColour(theme, lightColourInput, light.color);
        displayCard.addView(lightColourInput, matchWrapClose());
        lightInput.setOnCheckedChangeListener((button, on) -> {
            if (!syncingLiveControls) {
                setStatusLightHere(on, null);
            }
        });
        lightColourInput.setOnCheckedChangeListener((group, checkedId) -> {
            View checked = group.findViewById(checkedId);
            if (checked == null || syncingLiveControls) {
                return;
            }
            setStatusLightHere(KioskConfig.statusLightOf(this).on,
                    StatusLight.parseColor((String) checked.getTag()));
        });

        LinearLayout screensaverCard = sectionBody(theme);
        addSharedLine(screensaverCard, theme, "ambient");
        ScreensaverControls screensaverControls =
                addScreensaverControls(screensaverCard, screensaverCard, null, theme, false);
        Button screensaverMore = textButtonOnward(theme, "More Ambient settings");
        screensaverMore.setOnClickListener(view -> showScreensaverSettings());
        LinearLayout screensaverMoreRow = buttonRow(screensaverMore);
        screensaverCard.addView(screensaverMoreRow, matchWrap());
        screensaverControls.moreRow = screensaverMoreRow;
        screensaverControls.applyMode(KioskConfig.screensaverOf(this).mode);

        LinearLayout sensorsCard = sectionBody(theme);
        sensorReadouts.clear();
        sensorSwitches.clear();
        sensorActions.clear();
        automationSwitches.clear();
        org.json.JSONObject sensorBlock = KioskRuntimeState.sensors();
        for (Sensors.Def def : Sensors.ALL) {
            org.json.JSONObject one = sensorBlock.optJSONObject(def.id);
            if (one == null || !one.optBoolean("active")) {
                continue;
            }
            CompoundButton toggle = sensorSwitch(theme, def, one, this::redrawSettingsSoon);
            addListRow(sensorsCard, theme, sensorRow(theme, def, one, toggle, null),
                    sensorsCard.getChildCount() == 0);
        }
        Button sensorsMore = textButtonOnward(theme, "More sensor settings");
        sensorsMore.setOnClickListener(view -> showSensorsPage());
        sensorsCard.addView(buttonRow(sensorsMore), matchWrap());

        LinearLayout automationsCard = sectionBody(theme);
        for (Automations.Rule rule : KioskConfig.automationsOf(this)) {
            if (rule.enabled) {
                CompoundButton toggle = automationSwitch(theme, rule, this::redrawSettingsSoon);
                Runnable open = () -> {
                    selectedAutomation = rule.id;
                    if (widthClass() == 2) {
                        showAutomationsPage();
                    } else {
                        openAutomationEditor(rule);
                    }
                };
                addListRow(automationsCard, theme, automationRow(theme, rule, toggle, open, true),
                        automationsCard.getChildCount() == 0);
            }
        }
        Button automationsMore = textButtonOnward(theme, "More automation settings");
        automationsMore.setOnClickListener(view -> showAutomationsPage());
        automationsCard.addView(buttonRow(automationsMore), matchWrap());

        CompoundButton speakerInput = themedSwitch(theme, "Network speaker", config.networkSpeaker);
        TextView speakerState = new FlushText(this);
        speakerState.setTextSize(14);
        speakerState.setTextColor(theme.bad);
        speakerInput.setOnCheckedChangeListener((button, checked) -> {
            if (syncingLiveControls) {
                return;
            }
            String refused = KioskService.setNetworkSpeaker(this, checked);
            if (refused != null) {
                Toast.makeText(this, "Not switched on: " + refused + ".", Toast.LENGTH_LONG)
                        .show();
                syncingLiveControls = true;
                button.setChecked(false);
                syncingLiveControls = false;
            }
        });
        EditText speakerPortInput = themedInput(theme,
                Integer.toString(config.networkSpeakerPort), false);
        speakerPortInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        CompoundButton espHomeInput = themedSwitch(theme, "ESPHome API", config.espHome);
        TextView espHomeState = new FlushText(this);
        espHomeState.setTextSize(14);
        espHomeState.setTextColor(theme.subtext);
        espHomeInput.setOnCheckedChangeListener((button, checked) -> {
            if (syncingLiveControls) {
                return;
            }
            String refused = KioskService.setEspHome(this, checked);
            if (refused != null) {
                Toast.makeText(this, "Not switched on: " + refused + ".", Toast.LENGTH_LONG)
                        .show();
                syncingLiveControls = true;
                button.setChecked(false);
                syncingLiveControls = false;
            }
        });
        EditText espHomePortInput = themedInput(theme, Integer.toString(config.espHomePort),
                false);
        espHomePortInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        CompoundButton volumeButtonsInput = themedSwitch(theme, "Disable volume buttons",
                config.volumeButtonsDisabled);
        volumeButtonsInput.setOnCheckedChangeListener((button, checked) ->
                applyLiveSetting(editor -> editor.volumeButtonsDisabled(checked)));
        TextView fleetMember = new FlushText(this);
        fleetMember.setTextSize(14);
        Button fleetJoinButton = tonalButton(theme, "Join");
        fleetJoinButton.setOnClickListener(view -> {
            FleetServer.openJoinCode(this);
            showJoinPage();
        });
        Button fleetLeaveButton = dangerOutlinedButton(theme, "Leave");
        fleetLeaveButton.setOnClickListener(view -> {
            if (!KioskConfig.fleetIdOf(this).isEmpty()) {
                confirmLeaveFleet();
            }
        });
        Button fleetAddButton = tonalButton(theme, ADD_PANEL);
        fleetAddButton.setOnClickListener(view -> showAddPanelScanner());
        paintFleetMembership(fleetMember, fleetJoinButton, fleetLeaveButton, fleetAddButton,
                theme);

        if (liveSettingSyncTask != null) {
            mainHandler.removeCallbacks(liveSettingSyncTask);
        }
        liveSettingSyncTask = new Runnable() {
            @Override
            public void run() {
                // The attachment test matters: About, the legal pages and the combinations' screen
                // leave configurationVisible true, and this would keep a detached view tree. The
                // page, not one control: on a wide screen only the open section's body is attached.
                if (!configurationVisible || !page.isAttachedToWindow()) {
                    return;
                }
                syncingLiveControls = true;
                try {
                    setCheckedIfChanged(volumeButtonsInput,
                            KioskConfig.volumeButtonsDisabled(KioskActivity.this));
                    boolean speakerOn = KioskConfig.load(KioskActivity.this).networkSpeaker;
                    setCheckedIfChanged(speakerInput, speakerOn);
                    KioskConfig espHomeNow = KioskConfig.load(KioskActivity.this);
                    setCheckedIfChanged(espHomeInput, espHomeNow.espHome);
                    espHomeState.setText(EspHomeServer.stateLine(espHomeNow) + ".");
                    String speaking = KioskRuntimeState.speakerState();
                    speakerState.setText(speakerOn && !"on".equals(speaking)
                            ? "Not on: " + speaking + "." : "");
                    speakerState.setVisibility(speakerState.getText().length() == 0
                            ? View.GONE : View.VISIBLE);
                    paintFleetMembership(fleetMember, fleetJoinButton, fleetLeaveButton,
                            fleetAddButton, theme);
                    paintInviteLine();
                    checkRadioIfChanged(orientationInput,
                            KioskConfig.orientationOf(KioskActivity.this));
                    checkRadioIfChanged(displayOffInput,
                            KioskConfig.displayOffMethodOf(KioskActivity.this));
                    StatusLight.State lit = KioskConfig.statusLightOf(KioskActivity.this);
                    setCheckedIfChanged(lightInput, lit.on);
                    showLightColour(theme, lightColourInput, lit.color);
                    paintDisplayOffNote(displayOffNote, theme);
                    screensaverControls.sync();
                } finally {
                    syncingLiveControls = false;
                }
                refreshWebAdminControls(webAdminToggle, httpState, fingerprintView, theme);
                paintCertificate(certificateChoice, certificateNote, certificateDelete, theme);
                mainHandler.postDelayed(this, LIVE_SETTING_SYNC_INTERVAL_MS);
            }
        };
        mainHandler.postDelayed(liveSettingSyncTask, LIVE_SETTING_SYNC_INTERVAL_MS);
        watchLists("home", page, this::redrawSettingsSoon);


        LinearLayout escapeCard = sectionBody(theme);
        TextView escapeSummary = new FlushText(this);
        escapeSummary.setTextColor(theme.subtext);
        escapeSummary.setTextSize(14);
        escapeSummary.setText((config.touchscreen ? "Open settings: "
                + EscapeSequence.describe(EscapeSequence.parse(config.settingsSequence))
                + "\nGo to home screen: "
                + EscapeSequence.describe(EscapeSequence.parse(config.launcherSequence))
                : HttpAdminServer.NO_TOUCH_WAY_IN)
                + "\nPIN: " + (KioskConfig.escapePinSet(this) ? "set" : "not set"));
        escapeCard.addView(escapeSummary, matchWrap());
        Button manageSequences = textButtonOnward(theme, config.touchscreen
                ? "Change the combinations" : "Set the PIN");
        if (!config.touchscreen) {
            Button home = textButton(theme, "Go to home screen");
            home.setOnClickListener(view -> openSystemLauncher());
            escapeCard.addView(buttonRow(home), matchWrap());
        }
        manageSequences.setOnClickListener(view -> showEscapeSequences(KioskConfig.load(this)));
        escapeCard.addView(buttonRow(manageSequences), matchWrap());

        LinearLayout camerasCard = sectionBody(theme);
        for (Cameras.Camera camera : KioskConfig.camerasOf(this)) {
            String item = "c:" + camera.name;
            addListRow(camerasCard, theme, glyphRow(theme, R.drawable.ic_cameras, camera.name,
                    Cameras.rowLine(camera.url), null, () -> showCamerasPage(item), false, false),
                    camerasCard.getChildCount() == 0);
        }
        Button camerasMore = textButtonOnward(theme, "More camera settings");
        camerasMore.setOnClickListener(view -> showCamerasPage());
        camerasCard.addView(buttonRow(camerasMore), matchWrap());

        LinearLayout speakerCard = sectionBody(theme);
        addSharedLine(speakerCard, theme, "speaker");
        speakerCard.addView(speakerInput, matchWrap());
        TextView speakerNote = new FlushText(this);
        speakerNote.setText("While the speaker is on, anyone on your network can play sound here.");
        speakerNote.setTextColor(theme.subtext);
        speakerNote.setTextSize(14);
        speakerCard.addView(speakerNote, matchWrapClose());
        speakerState.setVisibility(View.GONE);
        speakerCard.addView(speakerState, matchWrapClose());
        addField(speakerCard, theme, "Port", speakerPortInput);
        Button speakerSave = primaryButton(theme, "Save");
        speakerSave.setOnClickListener(view -> {
            String refused = KioskService.saveNetworkSpeakerPort(this,
                    speakerPortInput.getText().toString());
            Toast.makeText(this, refused == null ? "Saved." : "Not saved: " + refused + ".",
                    refused == null ? Toast.LENGTH_SHORT : Toast.LENGTH_LONG).show();
        });
        speakerCard.addView(fittingButtonRow(speakerSave), matchWrap());
        LinearLayout.LayoutParams volumeButtonsParams = matchWrapClose();
        volumeButtonsParams.topMargin = dp(14);
        speakerCard.addView(volumeButtonsInput, volumeButtonsParams);

        LinearLayout espHomeCard = sectionBody(theme);
        espHomeCard.addView(espHomeInput, matchWrap());
        TextView espHomeNote = new FlushText(this);
        espHomeNote.setText(HttpAdminServer.ESPHOME_NOTE);
        espHomeNote.setTextColor(theme.subtext);
        espHomeNote.setTextSize(14);
        espHomeCard.addView(espHomeNote, matchWrapClose());
        espHomeState.setText(EspHomeServer.stateLine(config) + ".");
        espHomeCard.addView(espHomeState, matchWrapClose());
        addField(espHomeCard, theme, "Port", espHomePortInput);
        Button espHomeSave = primaryButton(theme, "Save");
        espHomeSave.setOnClickListener(view -> {
            String refused = KioskService.saveEspHomePort(this,
                    espHomePortInput.getText().toString());
            Toast.makeText(this, refused == null ? "Saved." : "Not saved: " + refused + ".",
                    refused == null ? Toast.LENGTH_SHORT : Toast.LENGTH_LONG).show();
        });
        Button espHomePair = dangerOutlinedButton(theme, "Pair again");
        espHomePair.setOnClickListener(view -> {
            Runnable stay = currentScreen != null ? currentScreen : this::showSettings;
            showConfirm("Pair again?", HttpAdminServer.ESPHOME_PAIR_AGAIN, "Pair again", true,
                    () -> {
                        EspHomeServer.pairAgain(this);
                        stay.run();
                    }, stay);
        });
        espHomeCard.addView(fittingButtonRow(espHomeSave, espHomePair), matchWrap());

        LinearLayout integrationsCard = sectionBody(theme);
        org.json.JSONArray integrationBlock = KioskRuntimeState.integrations();
        for (int index = 0; index < integrationBlock.length(); index++) {
            org.json.JSONObject entry = integrationBlock.optJSONObject(index);
            if (entry == null) {
                continue;
            }
            String item = "i:" + entry.optString("id");
            addListRow(integrationsCard, theme, glyphRow(theme, R.drawable.ic_integrations,
                    entry.optString("name"), integrationLine(entry),
                    integrationSwitch(theme, entry.optString("id"), entry.optString("name"),
                            entry.optBoolean("enabled")),
                    () -> showIntegrationsPage(item), false, false),
                    integrationsCard.getChildCount() == 0);
        }
        if (integrationBlock.length() == 0) {
            integrationsCard.addView(emptyState(theme, "No integrations yet", null), matchWrap());
        }
        Button integrationsMore = textButtonOnward(theme, integrationBlock.length() == 0
                ? "Add an integration" : "More integration settings");
        integrationsMore.setOnClickListener(view -> showIntegrationsPage(null));
        integrationsCard.addView(buttonRow(integrationsMore), matchWrap());

        LinearLayout aboutCard = sectionBody(theme);
        addField(aboutCard, theme, "Name", deviceIdInput);
        TextView nameProblem = new FlushText(this);
        nameProblem.setTextColor(theme.bad);
        nameProblem.setTextSize(12);
        nameProblem.setVisibility(View.GONE);
        LinearLayout.LayoutParams nameProblemParams = matchWrapClose();
        nameProblemParams.leftMargin = dp(16);
        aboutCard.addView(nameProblem, nameProblemParams);
        Runnable storeName = () -> {
            String deviceId = deviceIdInput.getText().toString().trim();
            if (deviceId.equals(KioskConfig.load(this).deviceId)) {
                nameProblem.setVisibility(View.GONE);
                return;
            }
            String idProblem = FleetServer.nameProblem(this, deviceId);
            if (idProblem != null) {
                nameProblem.setText("Not saved: " + idProblem.replace("device id", "the name")
                        + ".");
                nameProblem.setVisibility(View.VISIBLE);
                return;
            }
            nameProblem.setVisibility(View.GONE);
            String before = KioskConfig.load(this).deviceId;
            KioskConfig.edit(this).deviceId(deviceId).apply();
            KioskService.reloadConfiguration(this);
            KioskService.publishTelemetrySoon(this);
            View root = findViewById(android.R.id.content);
            if (root instanceof ViewGroup) {
                retitle((ViewGroup) root, before, deviceId);
            }
        };
        deviceIdInput.setOnFocusChangeListener((view, focused) -> {
            if (!focused) {
                storeName.run();
            }
        });
        deviceIdInput.setOnEditorActionListener((view, actionId, event) -> {
            // hideKeyboard clears the focus, and the focus listener stores; storing here too would
            // show a refusal twice.
            hideKeyboard(view);
            return true;
        });
        LinearLayout diagnosticsCard = sectionBody(theme);
        diagnosticsCard.addView(glyphRow(theme, R.drawable.ic_stats, "System stats and log",
                config.statsOverlay ? "Stats overlay on" : "Stats overlay off", null, this::showStatsPage,
                false), matchWrap());
        diagnosticsCard.addView(glyphRow(theme, R.drawable.ic_folder, "Settings file",
                "In the web admin", null, null, true), matchWrap());
        diagnosticsCard.addView(glyphRow(theme, R.drawable.ic_sensor_display, "Screenshot",
                "In the web admin", null, null, true), matchWrap());
        diagnosticsCard.addView(glyphRow(theme, R.drawable.ic_info, "Download diagnostics",
                "In the web admin", null, null, true), matchWrap());
        TextView buildLine = new FlushText(this);
        buildLine.setTextColor(theme.subtext);
        buildLine.setTextSize(13);
        buildLine.setText(appVersionSummary());
        aboutCard.addView(buildLine, matchWrap());
        TextView proCaption = fieldCaption(theme, "Muralis Pro");
        LinearLayout.LayoutParams proCaptionParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        proCaptionParams.topMargin = dp(14);
        aboutCard.addView(proCaption, proCaptionParams);
        TextView proWhat = new FlushText(this);
        proWhat.setTextColor(theme.subtext);
        proWhat.setTextSize(14);
        proWhat.setText("Up to " + FleetTier.MAX_PANELS + " panels, managed from any panel.");
        aboutCard.addView(proWhat, matchWrapClose());
        TextView proLease = new FlushText(this);
        proLease.setTextColor(theme.text);
        proLease.setTextSize(14);
        proLease.setText(FleetServer.proLine(this));
        aboutCard.addView(proLease, matchWrapClose());
        TextView proState = new FlushText(this);
        proState.setTextColor(theme.subtext);
        proState.setTextSize(14);
        proState.setText("Checking Google Play…");
        aboutCard.addView(proState, matchWrapClose());
        Button buyPro = primaryButton(theme, "Buy Muralis Pro");
        buyPro.setVisibility(View.GONE);
        buyPro.setOnClickListener(view -> proBilling.buy(this));
        aboutCard.addView(buttonRow(buyPro), matchWrap());
        // setListener publishes what is known synchronously, while this tree is still being built
        // and not attached, so the attachment guard below must not run for that paint.
        final boolean[] proCardBuilt = {false};
        proBilling.setListener((proDetail, buyable) -> {
            if (proCardBuilt[0] && !page.isAttachedToWindow()) {
                return;
            }
            String override = ProEntitlement.overrideDetail();
            proState.setText(override != null ? override : proDetail);
            proLease.setText(FleetServer.proLine(this));
            buyPro.setVisibility(buyable && override == null && !FleetServer.proStatus(this).pro
                    ? View.VISIBLE : View.GONE);
        });
        proCardBuilt[0] = true;

        aboutCard.addView(listRow(theme, getString(R.string.privacy_policy_title),
                () -> showLegalDocument(R.string.privacy_policy_title, R.raw.privacy)),
                matchWrap());
        aboutCard.addView(listRow(theme, getString(R.string.terms_title),
                () -> showLegalDocument(R.string.terms_title, R.raw.terms)), matchWrapClose());
        aboutCard.addView(listRow(theme, "Version and device details", this::showAbout),
                matchWrapClose());

        LinearLayout fleetCard = sectionBody(theme);
        EditText memberPortInput = themedInput(theme, Integer.toString(config.fleetPort), false);
        memberPortInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        TextView fleetState = new FlushText(this);
        fleetState.setTextSize(13);
        boolean fleetListening = KioskRuntimeState.fleetListening();
        fleetState.setTextColor(fleetListening ? theme.subtext : theme.bad);
        fleetState.setText(FleetServer.stateLine());
        LinearLayout.LayoutParams fleetStateParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        fleetStateParams.topMargin = dp(10);
        LinearLayout.LayoutParams fleetMemberParams = wideRow();
        fleetCard.addView(fleetMember, fleetMemberParams);
        Button fleetCodeButton = textButton(theme, "Add by code");
        fleetCodeButton.setVisibility(KioskConfig.fleetIdOf(this).isEmpty() ? View.VISIBLE
                : View.GONE);
        fleetCodeButton.setOnClickListener(view -> showAddByCode());
        fleetCodeButton.setEnabled(KioskRuntimeState.fleetListening()
                && FleetServer.proStatus(this).pro);
        fleetCard.addView(fittingButtonRow(fleetJoinButton, fleetAddButton, fleetCodeButton),
                matchWrapClose());
        fleetInviteLine = new FlushText(this);
        fleetInviteLine.setTextSize(14);
        fleetInviteLine.setTextColor(theme.subtext);
        fleetCard.addView(fleetInviteLine, matchWrapClose());
        paintInviteLine();
        boolean pro = FleetServer.proStatus(this).pro;
        fleetCard.addView(sectionTitle(theme, "Connection", 18), matchWrap());
        addField(fleetCard, theme, "Member port", memberPortInput);
        fleetCard.addView(fleetState, fleetStateParams);
        if (!KioskConfig.fleetIdOf(this).isEmpty()) {
            if (!pro) {
                fleetCard.addView(fittingButtonRow(fleetLeaveButton), matchWrap());
            }
            LinearLayout manage = glyphRow(theme, R.drawable.ic_fleet, "Manage all panels",
                    pro ? "Panels, groups, shared settings"
                            : "Muralis Pro. Shared settings still arrive here.", null,
                    pro ? this::openFleetPage : null, !pro);
            fleetCard.addView(manage, matchWrapClose());
        }
        int adminPortNow = config.httpPort;
        memberPortInput.setOnFocusChangeListener((view, hasFocus) -> {
            clearPrecheck(memberPortInput, theme);
            String typed = memberPortInput.getText().toString().trim();
            int bound = KioskRuntimeState.fleetListening() ? KioskRuntimeState.fleetPort() : -1;
            if (!hasFocus && !typed.isEmpty()) {
                runPrecheck(memberPortInput, theme,
                        () -> SettingProbe.memberPort(typed, bound, adminPortNow));
            }
        });

        final List<Section> sections = java.util.Arrays.asList(
                new Section(GROUP_SHOWS, R.drawable.ic_dashboard, "Dashboard",
                        c -> dashboardSummary(c), dashboardCard),
                new Section(GROUP_SHOWS, R.drawable.ic_screensaver, "Ambient",
                        c -> screensaverSummary(), screensaverCard),
                new Section(GROUP_SHOWS, R.drawable.ic_cameras, "Cameras",
                        c -> camerasSummary(), camerasCard),
                new Section(GROUP_SHOWS, R.drawable.ic_folder, "Gallery",
                        c -> HttpAdminServer.gallerySummary(this), galleryCard()),
                new Section(GROUP_SCREEN, R.drawable.ic_display, "Display",
                        c -> displaySummary(), displayCard),
                new Section(GROUP_SCREEN, R.drawable.ic_sensor_audio, "Sound",
                        c -> speakerSummary(c), speakerCard),
                new Section(GROUP_AUTOMATION, R.drawable.ic_sensors, "Sensors",
                        c -> sensorsSummary(), sensorsCard),
                new Section(GROUP_AUTOMATION, R.drawable.ic_automations, "Automations",
                        c -> automationsSummary(), automationsCard),
                new Section(GROUP_AUTOMATION, R.drawable.ic_integrations, "Integrations",
                        c -> integrationsSummary(), integrationsCard),
                new Section(GROUP_CONNECTIONS, R.drawable.ic_mqtt, "MQTT",
                        c -> c.mqttHost.isEmpty() ? "Not configured"
                                : c.mqttHost + ":" + c.mqttPort, mqttCard),
                new Section(GROUP_CONNECTIONS, R.drawable.ic_esphome, "ESPHome",
                        c -> c.espHome ? "On · port " + c.espHomePort : "Off", espHomeCard),
                new Section(GROUP_CONNECTIONS, R.drawable.ic_web, "Web admin",
                        c -> webAdminSummary(c), httpCard),
                new Section(GROUP_CONNECTIONS, R.drawable.ic_fleet, "All panels",
                        c -> FleetServer.summaryOf(this), fleetCard),
                new Section(GROUP_SECURITY, R.drawable.ic_escape, "Way out",
                        c -> sequencesSummary(c), escapeCard),
                new Section(GROUP_SYSTEM, R.drawable.ic_storage, "Backup and diagnostics",
                        c -> c.statsOverlay ? "Stats overlay on" : "Stats overlay off",
                        diagnosticsCard),
                new Section(GROUP_SYSTEM, R.drawable.ic_sensor_panel, "About this panel",
                        c -> c.deviceId, aboutCard));

        Runnable openDashboard = () -> {
            String url = normalizeUrl(urlInput.getText().toString());
            // Writing back the values from when the screen was built would revert a change made
            // elsewhere since.
            KioskConfig current = KioskConfig.load(this);
            if (!connectionBaselineOf(current).equals(connectionBaseline)) {
                Toast.makeText(this, "Not saved: these settings were changed from another "
                        + "surface while this screen was open. Showing the current values.",
                        Toast.LENGTH_LONG).show();
                redrawInPlace(() -> showConfiguration(current));
                return;
            }
            // An emptied box is the one input this button accepts and the dispatcher refuses: it
            // stores the empty URL and shows the parking page.
            String urlProblem = url.isEmpty() ? null : KioskCommandDispatcher.validateDashboardUrl(url);
            if (urlProblem != null) {
                Toast.makeText(this, "Not saved: " + urlProblem + ".",
                        Toast.LENGTH_LONG).show();
                return;
            }
            String deviceId = deviceIdInput.getText().toString().trim();
            String idProblem = FleetServer.nameProblem(this, deviceId);
            if (idProblem != null) {
                Toast.makeText(this, "Not saved: " + idProblem + ".",
                        Toast.LENGTH_LONG).show();
                return;
            }
            Integer typedAdminPort = parsePortStrict(httpPortInput.getText().toString());
            if (typedAdminPort == null) {
                Toast.makeText(this, "Not saved: the web admin port must be a number "
                        + "between 1 and 65535", Toast.LENGTH_LONG).show();
                return;
            }
            int adminPort = typedAdminPort;
            Integer typedMemberPort = parsePortStrict(memberPortInput.getText().toString());
            if (typedMemberPort == null) {
                Toast.makeText(this, "Not saved: the member port must be a number "
                        + "between 1 and 65535", Toast.LENGTH_LONG).show();
                return;
            }
            int memberPort = typedMemberPort;
            KioskConfig storedNow = KioskConfig.load(this);
            String portProblem = KioskCommandDispatcher.validateAdminPort(adminPort,
                    storedNow.httpPort, memberPort);
            if (portProblem == null) {
                portProblem = KioskCommandDispatcher.validateMemberPort(memberPort,
                        storedNow.fleetPort, adminPort);
            }
            if (portProblem != null) {
                Toast.makeText(this, "Not saved: " + portProblem + ".",
                        Toast.LENGTH_LONG).show();
                return;
            }
            if (adminPort != storedNow.httpPort && !SettingProbe.portFree(adminPort)) {
                Toast.makeText(this, "Not saved: port " + adminPort + " is already in use on "
                        + "this device", Toast.LENGTH_LONG).show();
                return;
            }
            if (memberPort != storedNow.fleetPort && !SettingProbe.portFree(memberPort)) {
                Toast.makeText(this, "Not saved: port " + memberPort + " is already in use on "
                        + "this device", Toast.LENGTH_LONG).show();
                return;
            }
            Integer typedBrokerPort = parsePortStrict(portInput.getText().toString());
            if (typedBrokerPort == null) {
                Toast.makeText(this, "Not saved: the broker port must be a number between 1 "
                        + "and 65535", Toast.LENGTH_LONG).show();
                return;
            }
            KioskConfig.Editor editor = KioskConfig.edit(this)
                    .dashboardUrl(url)
                    .deviceId(deviceId)
                    .mqttHost(brokerInput.getText().toString())
                    .mqttPort(typedBrokerPort)
                    .mqttUsername(usernameInput.getText().toString())
                    .mqttTls(tlsSwitch.isChecked())
                    .httpPort(adminPort)
                    .fleetPort(memberPort);
            String mqttPassword = passwordInput.getText().toString();
            if (!mqttPassword.isEmpty()) {
                // The box renders blank and blank means "keep": writing the empty string would wipe
                // the stored password.
                editor.mqttPassword(mqttPassword);
            }
            editor.apply();
            KioskService.reloadConfiguration(this);
            KioskService.publishTelemetrySoon(this);
            if (dashboardPending()) {
                String refused = saveDashboardChoice(null);
                if (refused != null) {
                    Toast.makeText(this, "Not saved: " + refused + ".", Toast.LENGTH_LONG).show();
                    redrawThisScreen();
                    return;
                }
                applyKioskPolicy();
            }
            showDashboard(url);
        };
        // No "Configure Wi-Fi" button: on some devices Android's Settings draws no navigation bar,
        // so there would be no way back.
        View menu = settingsMenu(theme, sections, openDashboard);
        page.addView(menu, matchWrap());

        // Otherwise the first box owns the focus, and the first tap elsewhere runs a check on a
        // field nobody visited. On a TV the remote's arrows need it on a control.
        if (KioskConfig.hasTouchscreen(this)) {
            page.setFocusableInTouchMode(true);
            // Otherwise the scroller brings the focused page "into view" at its first layout, which
            // hides the title under the status bar.
            page.setRevealOnFocusHint(false);
            page.requestFocus();
        }
        setContentView(scrollPage(theme, page));
        if (!KioskConfig.hasTouchscreen(this)) {
            // Asked earlier, the page or the menu's scroller takes the focus and wears the ring.
            List<View> rows = clickables(menu, new ArrayList<>());
            (rows.isEmpty() ? menu : rows.get(0)).requestFocus();
        }
        // A fresh load with the half-typed boxes laid over it, since another surface may have
        // written meanwhile.
        currentScreen = () -> {
            KioskConfig pending = KioskConfig.load(this);
            pending.dashboardUrl = urlInput.getText().toString();
            pending.deviceId = deviceIdInput.getText().toString();
            pending.mqttHost = brokerInput.getText().toString();
            pending.mqttPort = parsePort(portInput.getText().toString(), pending.mqttPort);
            pending.mqttUsername = usernameInput.getText().toString();
            pending.mqttTls = tlsSwitch.isChecked();
            // The password does not ride across a rotation: the box renders blank, and a half-typed
            // secret would be drawn again.
            pending.httpPort = parsePort(httpPortInput.getText().toString(), pending.httpPort);
            pending.fleetPort = parsePort(memberPortInput.getText().toString(), pending.fleetPort);
            showConfiguration(pending);
        };
    }

    private static final class Section {
        final String group;
        final int icon;
        final String title;
        final java.util.function.Function<KioskConfig, String> summary;
        final LinearLayout body;

        Section(String group, int icon, String title,
                java.util.function.Function<KioskConfig, String> summary, LinearLayout body) {
            this.group = group;
            this.icon = icon;
            this.title = title;
            this.summary = summary;
            this.body = body;
        }
    }

    private String fleetTab = "panels";
    private String fleetPanel = "";
    private String fleetScope = FleetDocument.EVERYONE;
    private String fleetSection = "";
    private String fleetShow = "all";
    private String fleetGroupFilter = "";
    private String fleetSearch = "";
    private boolean fleetPictures;
    private String fleetOpenPage = "";
    private String fleetFreshShot = "";
    private final java.util.Set<String> fleetTicked = new java.util.LinkedHashSet<>();
    private final java.util.Map<String, android.graphics.Bitmap> fleetShots =
            new java.util.HashMap<>();
    private final java.util.Map<String, Long> fleetShotTimes = new java.util.HashMap<>();

    private void openFleetPage() {
        fleetTicked.clear();
        fleetOpenPage = "";
        fleetFreshShot = "";
        showFleetPage();
    }

    private void showFleetPage() {
        if (widthClass() != 2 && fleetOpenPage.equals("panel")) {
            showFleetPanelPage(fleetPanel);
            return;
        }
        if (widthClass() != 2 && fleetOpenPage.equals("section")) {
            showFleetSectionPage(fleetSection);
            return;
        }
        currentScreen = this::showFleetPage;
        LinearLayout page = subPage("All panels", KioskConfig.fleetNameOf(this),
                this::showSettings);
        KioskTheme theme = currentTheme();
        java.util.Map<String, Object> list = KioskConfig.fleetDocumentOf(this);
        if (list == null || !FleetServer.proStatus(this).pro) {
            LinearLayout column = card(theme, null);
            TextView none = new FlushText(this);
            none.setTextColor(theme.text);
            none.setText(list == null
                    ? "This panel is not in a fleet, or the list of panels has not arrived yet."
                    : "The All panels page is Muralis Pro. " + FleetServer.proLine(this));
            column.addView(none, matchWrap());
            page.addView(column, singlePanelParams());
            setContentView(scrollPage(theme, page));
            return;
        }
        boolean wide = widthClass() == 2;
        java.util.List<FleetHealth.Member> health = FleetServer.healthMembers(this);
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.VERTICAL);
        head.addView(fleetHead(theme, health), matchWrapClose());
        if (FleetServer.proStatus(this).warn) {
            TextView lapsing = new FlushText(this);
            lapsing.setTextColor(theme.warn);
            lapsing.setText(FleetServer.proLine(this));
            head.addView(lapsing, matchWrapClose());
        }
        LinearLayout.LayoutParams tabsParams = matchWrap();
        tabsParams.topMargin = dp(4);
        head.addView(fleetTabs(theme), tabsParams);
        page.addView(paneOf(head), matchWrapClose());
        LinearLayout.LayoutParams params = matchWrap();
        params.topMargin = dp(16);
        switch (fleetTab) {
            case "groups":
                page.addView(paneOf(fleetGroupsCard(theme, list)), params);
                break;
            case "shared":
                fleetSharedTab(page, theme, list, wide, params);
                break;
            case "alerts":
                fleetAlertsTab(page, theme, list, wide, params);
                break;
            case "history":
                page.addView(paneOf(fleetSectionBox(theme, list, fleetScope, "history", true)),
                        params);
                break;
            default:
                fleetPanelsTab(page, theme, list, health, wide, params);
        }
        setContentView(scrollPage(theme, page));
        watchLists("fleet", page, () -> redrawInPlace(this::showFleetPage));
    }

    private LinearLayout fleetHead(KioskTheme theme, java.util.List<FleetHealth.Member> health) {
        int online = 0;
        for (FleetHealth.Member member : health) {
            online += member.online ? 1 : 0;
        }
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView counts = new FlushText(this);
        counts.setTextSize(14);
        counts.setTextColor(theme.subtext);
        counts.setText((health.size() == 1 ? "1 panel" : health.size() + " panels") + ", "
                + online + " online");
        head.addView(counts, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button add = withPlus(primaryButton(theme, "Add a panel"));
        add.setOnClickListener(view -> showFleetAddPage());
        head.addView(add, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        return head;
    }

    private LinearLayout fleetTabs(KioskTheme theme) {
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        LinearLayout tabs = new LinearLayout(this);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        String[][] all = {{"panels", "Panels"}, {"groups", "Groups"},
            {"shared", "Shared settings"}, {"alerts", "Alerts"}, {"history", "History"}};
        for (String[] tab : all) {
            boolean on = tab[0].equals(fleetTab);
            LinearLayout one = new LinearLayout(this);
            one.setOrientation(LinearLayout.VERTICAL);
            one.setGravity(Gravity.CENTER_HORIZONTAL);
            TextView words = new FlushText(this);
            words.setText(tab[1]);
            words.setTextSize(14);
            words.setTypeface(MEDIUM);
            words.setSingleLine(true);
            words.setGravity(Gravity.CENTER);
            words.setTextColor(on ? theme.accent : theme.subtext);
            one.addView(words, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                    dp(45)));
            View indicator = new View(this);
            android.graphics.drawable.GradientDrawable bar =
                    new android.graphics.drawable.GradientDrawable();
            bar.setColor(on ? theme.accent : Color.TRANSPARENT);
            bar.setCornerRadii(new float[] {dp(3), dp(3), dp(3), dp(3), 0, 0, 0, 0});
            indicator.setBackground(bar);
            one.addView(indicator, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(3)));
            LinearLayout holder = new LinearLayout(this);
            holder.setGravity(Gravity.CENTER_HORIZONTAL);
            holder.addView(one, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)));
            holder.setSelected(on);
            holder.setContentDescription(tab[1]);
            holder.setBackground(theme.ripple(new android.graphics.drawable.ColorDrawable(
                    Color.TRANSPARENT), new android.graphics.drawable.ColorDrawable(Color.WHITE),
                    theme.text));
            holder.setOnClickListener(view -> {
                if (!on) {
                    fleetOpenPage = "";
                    fleetTab = tab[0];
                    showFleetPage();
                }
            });
            holder.setPadding(dp(16), 0, dp(16), 0);
            tabs.addView(holder, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)));
        }
        android.widget.HorizontalScrollView tabRow = new android.widget.HorizontalScrollView(this);
        tabRow.setHorizontalScrollBarEnabled(false);
        tabRow.addView(tabs);
        tabRow.setHorizontalFadingEdgeEnabled(true);
        tabRow.setFadingEdgeLength(dp(32));
        tabRow.post(() -> {
            for (int index = 0; index < tabs.getChildCount(); index++) {
                View cell = tabs.getChildAt(index);
                if (cell.isSelected()) {
                    tabRow.scrollTo(Math.max(0, cell.getLeft() - dp(48)), 0);
                }
            }
        });
        column.addView(tabRow, matchWrap());
        View divider = new View(this);
        divider.setBackgroundColor(theme.outlineVariant);
        column.addView(divider, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
        return column;
    }

    private static String fleetStatusLine(FleetHealth.Member member) {
        if (member.self) {
            return "This panel";
        }
        if (member.online) {
            return "Online";
        }
        return fleetReasonWords(member, FleetHealth.OFFLINE)
                + ": check that the panel is on, on this network, with Muralis open.";
    }

    private static String fleetReasonWords(FleetHealth.Member member, String reason) {
        switch (reason) {
            case FleetHealth.OFFLINE:
                return member.seenAgoMs < 0 ? "Not heard from yet" : "Offline since "
                        + FleetServer.readableTime(java.time.Instant.now()
                                .minusMillis(member.seenAgoMs).toString());
            case FleetHealth.PAGE_ERROR:
                return "Page error";
            case FleetHealth.UPDATE:
                return "Update available";
            default:
                return "Not following the fleet";
        }
    }

    private void fleetPanelsTab(LinearLayout page, KioskTheme theme,
            java.util.Map<String, Object> list, java.util.List<FleetHealth.Member> health,
            boolean wide, LinearLayout.LayoutParams params) {
        Context app = getApplicationContext();
        java.util.Map<String, String> groups = FleetDocument.groups(list);
        boolean shares = FleetServer.fleetShares(list);
        String newest = FleetHealth.newest(health);
        java.util.List<FleetHealth.Member> sorted = FleetHealth.sorted(health, newest, shares);
        java.util.Map<String, java.util.Map<String, Object>> entries = new java.util.HashMap<>();
        for (java.util.Map<String, Object> entry : FleetDocument.members(list)) {
            entries.put(TinyJson.string(entry, FleetDocument.ID, ""), entry);
        }
        // Opened on this panel unless one is chosen: the first in the list is often one that does
        // not answer, and each opening asks for a picture.
        String self = "";
        for (FleetHealth.Member member : sorted) {
            self = member.self ? member.id : self;
        }
        if (!entries.containsKey(fleetPanel)) {
            fleetPanel = !self.isEmpty() ? self : sorted.isEmpty() ? "" : sorted.get(0).id;
        }
        java.util.Map<String, String> keys = new java.util.HashMap<>();
        for (java.util.Map<String, Object> entry : FleetDocument.members(list)) {
            keys.put(TinyJson.string(entry, FleetDocument.SPKI, ""),
                    TinyJson.string(entry, FleetDocument.ID, ""));
        }
        fleetTicked.retainAll(keys.keySet());
        int unhealthy = 0;
        for (FleetHealth.Member member : sorted) {
            unhealthy += FleetHealth.reasons(member, newest, shares).isEmpty() ? 0 : 1;
        }
        LinearLayout nav = wide ? navPanel(theme) : card(theme, null);
        LinearLayout tools = new LinearLayout(this);
        tools.setOrientation(LinearLayout.VERTICAL);
        if (wide) {
            tools.setPadding(dp(8), 0, dp(8), 0);
        }
        java.util.List<Runnable> filters = new java.util.ArrayList<>();
        Runnable applyFilter = () -> {
            for (Runnable filter : filters) {
                filter.run();
            }
        };
        WrapRow chips = new WrapRow();
        String[][] shows = {{"all", "All", Integer.toString(sorted.size())},
            {"healthy", "Healthy", Integer.toString(sorted.size() - unhealthy)},
            {"unhealthy", "Not healthy", Integer.toString(unhealthy)}};
        java.util.List<CheckBox> showChips = new java.util.ArrayList<>();
        for (String[] show : shows) {
            CheckBox chip = dayChip(theme, show[1] + " " + show[2], show[1] + ", " + show[2],
                    show[0].equals(fleetShow));
            chip.setTag(show[0]);
            chip.setOnClickListener(view -> {
                fleetShow = show[0];
                for (CheckBox each : showChips) {
                    each.setChecked(fleetShow.equals(each.getTag()));
                }
                applyFilter.run();
            });
            showChips.add(chip);
            chips.addView(chip);
        }
        tools.addView(chips, navRowParams());
        EditText search = themedInput(theme, fleetSearch, false);
        search.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        search.setTypeface(Typeface.DEFAULT);
        search.addTextChangedListener(new SimpleWatcher(text -> {
            fleetSearch = text;
            applyFilter.run();
        }));
        addField(tools, theme, "Search panels", search);
        if (!groups.isEmpty()) {
            MenuField groupMenu = new MenuField(tools, theme, "Group");
            groupMenu.add("All", "");
            for (java.util.Map.Entry<String, String> group : groups.entrySet()) {
                groupMenu.add(group.getValue(), group.getKey());
            }
            groupMenu.select(fleetGroupFilter);
            fleetGroupFilter = groupMenu.value();
            groupMenu.onChange = () -> {
                fleetGroupFilter = groupMenu.value();
                applyFilter.run();
            };
        }
        LinearLayout.LayoutParams viewParams = navRowParams();
        viewParams.topMargin = dp(8);
        tools.addView(segmentedChoice(theme, new String[] {"List", "Pictures"},
                fleetPictures ? 1 : 0, index -> {
                    if ((index == 1) != fleetPictures) {
                        fleetPictures = index == 1;
                        if (fleetPictures) {
                            fleetShots.clear();
                            fleetShotTimes.clear();
                        }
                        redrawInPlace(this::showFleetPage);
                    }
                }), viewParams);
        nav.addView(tools, navRowParams());
        LinearLayout selection = new LinearLayout(this);
        selection.setOrientation(LinearLayout.HORIZONTAL);
        selection.setGravity(Gravity.CENTER_VERTICAL);
        selection.setMinimumHeight(dp(56));
        android.graphics.drawable.GradientDrawable barFill =
                new android.graphics.drawable.GradientDrawable();
        barFill.setCornerRadius(dp(12));
        selection.setBackground(barFill);
        selection.setPadding(dp(4), 0, dp(4), 0);
        TextView selected = new FlushText(this);
        selected.setTextSize(16);
        selected.setTypeface(MEDIUM);
        selected.setTextColor(theme.text);
        selected.setSingleLine(true);
        selected.setEllipsize(android.text.TextUtils.TruncateAt.END);
        java.util.List<CheckBox> ticks = new java.util.ArrayList<>();
        Runnable[] paintSelection = new Runnable[1];
        CheckBox tickAll = new CheckBox(this);
        tickAll.setButtonTintList(ColorStateList.valueOf(theme.accent));
        tickAll.setContentDescription("Tick every panel shown");
        tickAll.setMinWidth(dp(48));
        tickAll.setMinHeight(dp(48));
        tickAll.setOnClickListener(view -> {
            boolean on = tickAll.isChecked();
            for (CheckBox tick : ticks) {
                if (fleetRowShown(tick)) {
                    tick.setChecked(on);
                }
            }
        });
        selection.addView(tickAll);
        ImageButton closeSelection = iconButton(theme, R.drawable.ic_close, "Clear the ticks");
        closeSelection.setOnClickListener(view -> {
            fleetTicked.clear();
            for (CheckBox tick : ticks) {
                tick.setChecked(false);
            }
            paintSelection[0].run();
        });
        selection.addView(closeSelection);
        LinearLayout.LayoutParams countParams = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        countParams.leftMargin = dp(4);
        selection.addView(selected, countParams);
        View sayAction = iconButton(theme, R.drawable.ic_sensor_audio, "Announce");
        sayAction.setTooltipText("Announce");
        sayAction.setOnClickListener(view -> {
            speakersTicked.clear();
            for (String spki : fleetTicked) {
                speakersTicked.add(keys.get(spki));
            }
            speakersAll = false;
            showFleetSayPage();
        });
        java.util.function.Consumer<String> onTicked = action -> {
            for (String spki : new java.util.ArrayList<>(fleetTicked)) {
                java.util.Map<String, Object> member = entries.get(keys.get(spki));
                if (member != null) {
                    fleetWork(app, () -> FleetServer.panelActionOn(app, member, action));
                }
            }
        };
        View reloadAction = iconButton(theme, R.drawable.ic_reload, "Reload");
        reloadAction.setTooltipText("Reload");
        reloadAction.setOnClickListener(view -> onTicked.accept(FleetServer.RELOAD));
        ImageButton moreAction = iconButton(theme, R.drawable.ic_more_vert, "More");
        moreAction.setTooltipText("More");
        java.util.Set<String> statsShown = new java.util.HashSet<>();
        for (FleetHealth.Member member : sorted) {
            if (member.statsOverlay) {
                statsShown.add(member.id);
            }
        }
        moreAction.setOnClickListener(view -> {
            boolean hide = true;
            for (String spki : fleetTicked) {
                hide &= statsShown.contains(keys.get(spki));
            }
            boolean hiding = hide;
            String stats = hide ? FleetServer.STATS_OFF : FleetServer.STATS_ON;
            showMenu(theme, moreAction,
                new String[] {"Open dashboard", "Open settings", "Display on", "Display off",
                    hide ? "Hide system stats" : "Show system stats", "Restart app", "Reboot"},
                new Runnable[] {
                    () -> onTicked.accept(FleetServer.DASHBOARD),
                    () -> onTicked.accept(FleetServer.SETTINGS),
                    () -> onTicked.accept(FleetServer.DISPLAY_ON),
                    () -> onTicked.accept(FleetServer.DISPLAY_OFF),
                    () -> {
                        onTicked.accept(stats);
                        for (String spki : fleetTicked) {
                            if (hiding) {
                                statsShown.remove(keys.get(spki));
                            } else {
                                statsShown.add(keys.get(spki));
                            }
                        }
                    },
                    () -> onTicked.accept(FleetServer.RESTART),
                    () -> {
                        int count = fleetTicked.size();
                        confirmKeepingScreen("Reboot " + (count == 1 ? "1 panel"
                                : count + " panels") + "?", "Each device starts again and"
                                + " shows the dashboard after a minute or two.", "Reboot", true,
                                () -> {
                                    onTicked.accept(FleetServer.REBOOT);
                                    showFleetPage();
                                });
                    }});
        });
        selection.addView(sayAction, new LinearLayout.LayoutParams(dp(40), dp(40)));
        selection.addView(reloadAction, new LinearLayout.LayoutParams(dp(40), dp(40)));
        selection.addView(moreAction, new LinearLayout.LayoutParams(dp(40), dp(40)));
        LinearLayout.LayoutParams barParams = navRowParams();
        barParams.topMargin = dp(12);
        nav.addView(selection, barParams);
        paintSelection[0] = () -> {
            boolean any = !fleetTicked.isEmpty();
            int shown = 0;
            for (CheckBox tick : ticks) {
                shown += fleetRowShown(tick) ? 1 : 0;
            }
            selected.setText(any ? fleetTicked.size() + " selected" : shown == 1 ? "1 panel"
                    : shown + " panels");
            barFill.setColor(any ? theme.secondaryContainer : Color.TRANSPARENT);
            tickAll.setVisibility(any ? View.GONE : View.VISIBLE);
            closeSelection.setVisibility(any ? View.VISIBLE : View.GONE);
            sayAction.setVisibility(any ? View.VISIBLE : View.GONE);
            reloadAction.setVisibility(any ? View.VISIBLE : View.GONE);
            moreAction.setVisibility(any ? View.VISIBLE : View.GONE);
            boolean every = any;
            for (CheckBox tick : ticks) {
                every &= !fleetRowShown(tick) || tick.isChecked();
            }
            tickAll.setChecked(every);
        };
        paintSelection[0].run();
        boolean both = unhealthy > 0 && unhealthy < sorted.size();
        boolean firstGood = true;
        boolean firstBad = true;
        java.util.Map<Boolean, TextView> heads = new java.util.HashMap<>();
        java.util.Map<Boolean, java.util.List<View>> kinds = new java.util.HashMap<>();
        kinds.put(true, new java.util.ArrayList<>());
        kinds.put(false, new java.util.ArrayList<>());
        for (FleetHealth.Member member : sorted) {
            java.util.List<String> reasons = FleetHealth.reasons(member, newest, shares);
            boolean healthy = reasons.isEmpty();
            if (both && (healthy ? firstGood : firstBad)) {
                TextView label = fieldCaption(theme, healthy ? "Healthy" : "Not healthy");
                LinearLayout.LayoutParams labelParams = matchWrap();
                labelParams.topMargin = dp(16);
                labelParams.leftMargin = dp(wide ? 16 : 0);
                nav.addView(label, labelParams);
                nav.setTag(null);
                heads.put(healthy, label);
            }
            boolean first = healthy ? firstGood : firstBad;
            if (healthy) {
                firstGood = false;
            } else {
                firstBad = false;
            }
            java.util.Map<String, Object> entry = entries.get(member.id);
            String spki = TinyJson.string(entry, FleetDocument.SPKI, "");
            java.util.List<String> in = new java.util.ArrayList<>(
                    FleetDocument.memberGroups(list, entry));
            in.remove(FleetDocument.EVERYONE);
            LinearLayout row = fleetPanelRow(theme, member, reasons, in, groups, entry, ticks,
                    paintSelection[0]);
            String id = member.id;
            row.setOnClickListener(view -> {
                fleetPanel = id;
                if (wide) {
                    redrawInPlace(this::showFleetPage);
                } else {
                    showFleetPanelPage(id);
                }
            });
            if (wide && id.equals(fleetPanel)) {
                row.setTag(R.id.segment_state, new Object[] {first, theme.secondaryContainer});
            }
            addListRow(nav, theme, row, first);
            kinds.get(healthy).add(row);
            filters.add(() -> row.setVisibility((fleetShow.equals("all")
                    || fleetShow.equals("healthy") == healthy)
                    && (fleetGroupFilter.isEmpty() || in.contains(fleetGroupFilter))
                    && member.name.toLowerCase(java.util.Locale.ROOT).contains(
                            fleetSearch.trim().toLowerCase(java.util.Locale.ROOT))
                    ? View.VISIBLE : View.GONE));
            if (fleetPictures) {
                fleetPicture(theme, row, entry, id, dp(120), false);
            }
        }
        filters.add(() -> {
            for (boolean healthy : new boolean[] {false, true}) {
                java.util.List<View> shown = new java.util.ArrayList<>();
                for (View row : kinds.get(healthy)) {
                    if (row.getVisibility() == View.VISIBLE) {
                        shown.add(row);
                    }
                }
                if (heads.containsKey(healthy)) {
                    heads.get(healthy).setVisibility(shown.isEmpty() ? View.GONE : View.VISIBLE);
                }
                for (int index = 0; index < shown.size(); index++) {
                    ((Object[]) shown.get(index).getTag(R.id.segment_state))[0] = index == 0;
                    paintSegment(theme, shown.get(index), index == shown.size() - 1);
                }
            }
        });
        filters.add(paintSelection[0]);
        applyFilter.run();
        if (sorted.size() == 1) {
            LinearLayout next = new LinearLayout(this);
            next.setOrientation(LinearLayout.VERTICAL);
            next.setPadding(dp(wide ? 16 : 0), dp(16), dp(wide ? 16 : 0), dp(8));
            next.addView(cardTitle(theme, "Add your next panel"), matchWrap());
            TextView how = new FlushText(this);
            how.setTextSize(14);
            how.setTextColor(theme.subtext);
            how.setText("By the panel's Join code, or an invitation QR.");
            next.addView(how, matchWrapClose());
            Button add = withPlus(tonalButton(theme, "Add a panel"));
            add.setOnClickListener(view -> showFleetAddPage());
            next.addView(fittingButtonRow(add), matchWrapClose());
            nav.addView(next, matchWrap());
        }
        if (wide) {
            FleetHealth.Member chosen = null;
            for (FleetHealth.Member member : sorted) {
                chosen = member.id.equals(fleetPanel) ? member : chosen;
            }
            View detail = chosen == null ? new View(this) : fleetPanelBox(theme, list, groups,
                    chosen, entries.get(chosen.id), newest, shares, true);
            page.addView(listDetailPair(nav, detail, chosen == null ? "" : chosen.id), params);
        } else {
            page.addView(paneOf(nav), params);
        }
    }

    private static boolean fleetRowShown(CheckBox tick) {
        return tick.getParent() != null && tick.getParent().getParent() instanceof View
                && ((View) tick.getParent().getParent()).getVisibility() == View.VISIBLE;
    }

    private LinearLayout fleetPanelRow(KioskTheme theme, FleetHealth.Member member,
            java.util.List<String> reasons, java.util.List<String> in,
            java.util.Map<String, String> groups, java.util.Map<String, Object> entry,
            java.util.List<CheckBox> ticks, Runnable paintSelection) {
        Context app = getApplicationContext();
        String spki = TinyJson.string(entry, FleetDocument.SPKI, "");
        LinearLayout outer = new LinearLayout(this);
        outer.setOrientation(LinearLayout.VERTICAL);
        outer.setPadding(dp(4), dp(4), dp(8), dp(4));
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(64));
        CheckBox tick = new CheckBox(this);
        tick.setButtonTintList(ColorStateList.valueOf(theme.accent));
        tick.setMinWidth(dp(48));
        tick.setMinHeight(dp(48));
        tick.setContentDescription(member.name);
        tick.setChecked(fleetTicked.contains(spki));
        tick.setOnCheckedChangeListener((button, checked) -> {
            if (checked) {
                fleetTicked.add(spki);
            } else {
                fleetTicked.remove(spki);
            }
            paintSelection.run();
        });
        tick.setTag(spki);
        ticks.add(tick);
        row.addView(tick);
        View dot = new View(this);
        android.graphics.drawable.GradientDrawable round =
                new android.graphics.drawable.GradientDrawable();
        round.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        round.setColor(reasons.isEmpty() ? theme.ok
                : reasons.get(0).equals(FleetHealth.OFFLINE) ? theme.subtext : theme.warn);
        dot.setBackground(round);
        LinearLayout.LayoutParams dotParams = new LinearLayout.LayoutParams(dp(10), dp(10));
        dotParams.rightMargin = dp(12);
        row.addView(dot, dotParams);
        LinearLayout words = new LinearLayout(this);
        words.setOrientation(LinearLayout.VERTICAL);
        TextView name = new FlushText(this);
        name.setText(member.name);
        name.setTextColor(theme.text);
        name.setTextSize(16);
        name.setSingleLine(true);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        words.addView(name, navRowParams());
        TextView line = new FlushText(this);
        line.setText(reasons.isEmpty() ? (member.self ? "This panel" : "Online")
                : fleetReasonWords(member, reasons.get(0)));
        line.setTextColor(theme.subtext);
        line.setTextSize(14);
        line.setSingleLine(true);
        line.setEllipsize(android.text.TextUtils.TruncateAt.END);
        words.addView(line, navRowParams());
        row.addView(words, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT,
                1f));
        if (!member.self) {
            ImageButton manage = iconButton(theme, R.drawable.ic_open_in_new,
                    "Manage " + member.name);
            String memberId = member.id;
            manage.setOnClickListener(view -> showFleetManagePage(memberId));
            row.addView(manage);
        }
        outer.addView(row, navRowParams());
        return outer;
    }

    private void fleetPicture(KioskTheme theme, LinearLayout into,
            java.util.Map<String, Object> entry, String id, int heightPx, boolean refresh) {
        Context app = getApplicationContext();
        ImageView image = new ImageView(this);
        image.setAdjustViewBounds(true);
        image.setMaxHeight(heightPx);
        image.setContentDescription("The screen of " + TinyJson.string(entry, FleetDocument.NAME,
                id));
        image.setVisibility(View.GONE);
        LinearLayout.LayoutParams imageParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        imageParams.topMargin = dp(8);
        into.addView(image, imageParams);
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        TextView words = new FlushText(this);
        words.setTextSize(13);
        words.setTextColor(theme.subtext);
        bar.addView(words, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT,
                1f));
        Runnable[] fetch = new Runnable[1];
        if (refresh) {
            ImageButton again = iconButton(theme, R.drawable.ic_reload, "Take a new picture");
            again.setOnClickListener(view -> fetch[0].run());
            bar.addView(again);
        }
        into.addView(bar, navRowParams());
        java.util.function.Consumer<String> show = problem -> {
            android.graphics.Bitmap bitmap = fleetShots.get(id);
            if (problem != null || bitmap == null) {
                image.setImageDrawable(null);
                image.setVisibility(View.GONE);
                words.setText(problem != null ? problem : FleetServer.NO_PICTURE);
                return;
            }
            image.setImageBitmap(bitmap);
            image.setVisibility(View.VISIBLE);
            words.setText("Taken " + new java.text.SimpleDateFormat("HH:mm", java.util.Locale.ROOT)
                    .format(new java.util.Date(fleetShotTimes.get(id))));
        };
        fetch[0] = () -> {
            words.setText("Asking the panel...");
            new Thread(() -> {
                FleetServer.Picture picture = FleetServer.screenshotOf(app, entry);
                android.graphics.Bitmap bitmap = picture.jpeg == null ? null
                        : thumbnailOf(picture.jpeg, dp(200));
                mainHandler.post(() -> {
                    if (bitmap != null) {
                        fleetShots.put(id, bitmap);
                        fleetShotTimes.put(id, System.currentTimeMillis());
                    }
                    if (into.isAttachedToWindow()) {
                        show.accept(bitmap != null ? null : picture.problem == null
                                ? FleetServer.NO_PICTURE : picture.problem);
                    }
                });
            }, "MuralisFleetShot").start();
        };
        boolean opening = refresh && !id.equals(fleetFreshShot);
        if (refresh) {
            fleetFreshShot = id;
        }
        if (fleetShots.containsKey(id) && !opening) {
            show.accept(null);
        } else {
            fetch[0].run();
        }
    }

    private void leaveFleetPage() {
        fleetOpenPage = "";
        fleetFreshShot = "";
        showFleetPage();
    }

    /** Only this panel's own certificate at the device's own address is accepted. */
    private void showFleetManagePage(String id) {
        java.util.Map<String, Object> entry = FleetServer.memberById(this, id);
        if (entry == null || !FleetServer.proStatus(this).pro) {
            showFleetPage();
            return;
        }
        String name = TinyJson.string(entry, FleetDocument.NAME, id);
        KioskConfig config = KioskConfig.load(this);
        KioskTheme theme = currentTheme();
        if (!config.webAdminEnabled || config.httpAdminPassword.isEmpty()
                || !KioskRuntimeState.httpAdminListening()) {
            LinearLayout page = subPage("Manage " + name, this::showFleetPage);
            TextView why = new FlushText(this);
            why.setTextColor(theme.text);
            why.setText("Manage opens " + name + "'s web admin through this panel's own: switch"
                    + " on this panel's web admin, with a password, under Web admin.");
            LinearLayout card = card(theme, null);
            card.addView(why, matchWrap());
            page.addView(paneOf(card), matchWrap());
            setContentView(scrollPage(theme, page));
            return;
        }
        currentScreen = () -> showFleetManagePage(id);
        AdminCertificate certificate = AdminCertificate.load(this);
        String base = (certificate.secure() ? "https" : "http") + "://127.0.0.1:"
                + config.httpPort;
        String ownFingerprint = certificate.fingerprint.replace(":", "")
                .toLowerCase(java.util.Locale.ROOT);
        android.webkit.CookieManager cookies = android.webkit.CookieManager.getInstance();
        cookies.setCookie(base, "muralis_manage=" + android.net.Uri.encode(id) + "; Path=/");
        WebView web = new WebView(this);
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true);
        String password = config.httpAdminPassword;
        web.setWebViewClient(new WebViewClient() {
            @Override
            public void onReceivedHttpAuthRequest(WebView view,
                    android.webkit.HttpAuthHandler handler, String host, String realm) {
                // This panel's own web admin only, never another host.
                if ("127.0.0.1".equals(host)) {
                    handler.proceed("admin", password);
                } else {
                    handler.cancel();
                }
            }

            @Override
            public void onReceivedSslError(WebView view, android.webkit.SslErrorHandler handler,
                    android.net.http.SslError error) {
                byte[] der = certificateBytes(error.getCertificate());
                String fingerprint = der == null ? "" : CertificatePins.fingerprint(der)
                        .replace(":", "").toLowerCase(java.util.Locale.ROOT);
                if ("127.0.0.1".equals(android.net.Uri.parse(error.getUrl()).getHost())
                        && !ownFingerprint.isEmpty() && ownFingerprint.equals(fingerprint)) {
                    handler.proceed();
                } else {
                    handler.cancel();
                }
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view,
                    android.webkit.WebResourceRequest request) {
                // The relayed pages only: a link out of them stays unopened here.
                return !"127.0.0.1".equals(request.getUrl().getHost());
            }
        });
        // A WebView without this answers the browser's confirm() No at once.
        web.setWebChromeClient(new android.webkit.WebChromeClient() {
            @Override
            public boolean onJsConfirm(WebView view, String url, String message,
                    android.webkit.JsResult result) {
                String[] parts = message.split("\n\n", 2);
                ViewGroup content = findViewById(android.R.id.content);
                View shown = content.getChildAt(0);
                Runnable screen = currentScreen;
                Runnable back = pageBack;
                java.util.function.Consumer<Boolean> answer = yes -> {
                    pendingBack = back;
                    setContentView(shown);
                    currentScreen = screen;
                    if (yes) {
                        result.confirm();
                    } else {
                        result.cancel();
                    }
                };
                showConfirm(parts[0], parts.length > 1 ? parts[1] : "", "OK", false,
                        () -> answer.accept(true), () -> answer.accept(false));
                return true;
            }
        });
        Runnable leave = () -> {
            cookies.setCookie(base, "muralis_manage=; Max-Age=0; Path=/");
            web.destroy();
            showFleetPage();
        };
        LinearLayout page = subPage("Managing " + name, leave);
        page.addView(web, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0,
                1f));
        setContentView(screenPage(theme, page));
        web.loadUrl(base + "/");
    }

    private void showFleetPanelPage(String id) {
        if (widthClass() == 2) {
            fleetPanel = id;
            showFleetPage();
            return;
        }
        java.util.Map<String, Object> list = KioskConfig.fleetDocumentOf(this);
        java.util.Map<String, Object> entry = null;
        for (java.util.Map<String, Object> member : FleetDocument.members(list)) {
            entry = id.equals(TinyJson.string(member, FleetDocument.ID, "")) ? member : entry;
        }
        if (entry == null || !FleetServer.proStatus(this).pro) {
            fleetOpenPage = "";
            showFleetPage();
            return;
        }
        fleetPanel = id;
        fleetOpenPage = "panel";
        currentScreen = () -> showFleetPanelPage(id);
        java.util.List<FleetHealth.Member> health = FleetServer.healthMembers(this);
        FleetHealth.Member member = null;
        for (FleetHealth.Member each : health) {
            member = each.id.equals(id) ? each : member;
        }
        LinearLayout page = subPage(member.name, this::leaveFleetPage);
        KioskTheme theme = currentTheme();
        page.addView(paneOf(fleetPanelBox(theme, list, FleetDocument.groups(list), member, entry,
                FleetHealth.newest(health), FleetServer.fleetShares(list), false)), matchWrap());
        setContentView(scrollPage(theme, page));
        watchLists("fleet", page, () -> redrawInPlace(() -> showFleetPanelPage(id)));
    }

    private LinearLayout fleetPanelBox(KioskTheme theme, java.util.Map<String, Object> list,
            java.util.Map<String, String> groups, FleetHealth.Member member,
            java.util.Map<String, Object> entry, String newest, boolean shares, boolean titled) {
        Context app = getApplicationContext();
        String id = member.id;
        String spki = TinyJson.string(entry, FleetDocument.SPKI, "");
        LinearLayout box = card(theme, titled ? member.name : null);
        TextView status = new FlushText(this);
        status.setTextSize(14);
        status.setTextColor(theme.subtext);
        status.setText(fleetStatusLine(member));
        box.addView(status, matchWrapClose());
        fleetPicture(theme, box, entry, id, dp(200), true);
        box.addView(fieldCaption(theme, "Health"), fleetLabelParams());
        WrapRow chips = new WrapRow();
        for (String reason : FleetHealth.reasons(member, newest, shares)) {
            chips.addView(healthChip(theme, R.drawable.ic_info, reason.equals(
                    FleetHealth.PAGE_ERROR) ? "Page error: " + member.pageError
                    : fleetReasonWords(member, reason), true));
        }
        if (member.batteryPercent >= 0) {
            chips.addView(healthChip(theme, member.charging ? R.drawable.ic_sensor_bolt
                    : R.drawable.ic_sensor_battery, member.batteryPercent + "%"
                    + (member.charging ? ", charging" : ""), false));
        }
        String wifi = FleetHealth.wifiWord(member.wifiRssiDbm);
        if (!wifi.isEmpty()) {
            chips.addView(healthChip(theme, R.drawable.ic_sensor_network, "Wi-Fi " + wifi, false));
        }
        if (!member.appVersion.isEmpty()) {
            chips.addView(healthChip(theme, R.drawable.ic_info, "Muralis " + member.appVersion,
                    false));
        }
        if (!member.android.isEmpty()) {
            chips.addView(healthChip(theme, R.drawable.ic_sensor_panel, "Android "
                    + member.android, false));
        }
        if (chips.getChildCount() == 0) {
            TextView none = new FlushText(this);
            none.setTextSize(14);
            none.setTextColor(theme.subtext);
            none.setText("Not heard from yet");
            box.addView(none, matchWrapClose());
        } else {
            box.addView(chips, navRowParams());
        }
        if (!groups.isEmpty()) {
            box.addView(fieldCaption(theme, "Groups"), fleetLabelParams());
            java.util.List<String> in = FleetDocument.memberGroups(list, entry);
            WrapRow groupChips = new WrapRow();
            java.util.Map<String, CheckBox> picked = new java.util.LinkedHashMap<>();
            for (java.util.Map.Entry<String, String> group : groups.entrySet()) {
                CheckBox chip = dayChip(theme, group.getValue(), group.getValue(),
                        in.contains(group.getKey()));
                picked.put(group.getKey(), chip);
                chip.setOnClickListener(view -> {
                    java.util.Map<String, Boolean> want = new java.util.HashMap<>();
                    for (java.util.Map.Entry<String, CheckBox> each : picked.entrySet()) {
                        want.put(each.getKey(), each.getValue().isChecked());
                    }
                    fleetWork(app, () -> {
                        java.util.Map<String, Object> now = KioskConfig.fleetDocumentOf(app);
                        java.util.List<String> mine = new java.util.ArrayList<>(
                                FleetDocument.memberGroups(now,
                                        FleetDocument.memberByKey(now, spki)));
                        for (java.util.Map.Entry<String, Boolean> each : want.entrySet()) {
                            mine.remove(each.getKey());
                            if (each.getValue()) {
                                mine.add(each.getKey());
                            }
                        }
                        String refused = FleetServer.setMemberGroups(app, spki, mine);
                        if (refused != null) {
                            mainHandler.post(() -> redrawInPlace(currentScreen));
                        }
                        return refused;
                    });
                });
                groupChips.addView(chip);
            }
            box.addView(groupChips, navRowParams());
        }
        box.addView(fieldCaption(theme, "Settings"), fleetLabelParams());
        LinearLayout ownSettings = new LinearLayout(this);
        ownSettings.setOrientation(LinearLayout.VERTICAL);
        TextView asking = new FlushText(this);
        asking.setText("Asking the panel...");
        asking.setTextColor(theme.subtext);
        asking.setTextSize(14);
        ownSettings.addView(asking, matchWrapClose());
        box.addView(ownSettings, matchWrapClose());
        new Thread(() -> {
            org.json.JSONObject answer = FleetServer.settingsOf(app, entry);
            mainHandler.post(() -> {
                if (!ownSettings.isAttachedToWindow()) {
                    return;
                }
                ownSettings.removeAllViews();
                org.json.JSONObject sections = answer == null ? null
                        : answer.optJSONObject("sections");
                if (sections == null) {
                    asking.setText("Not reached: " + (answer == null ? "the panel did not answer"
                            : answer.optString("error", "the panel did not answer")) + ".");
                    ownSettings.addView(asking, matchWrapClose());
                    return;
                }
                boolean first = true;
                for (String section : FleetServer.OWN_SECTIONS) {
                    org.json.JSONObject one = sections.optJSONObject(section);
                    if (one == null) {
                        continue;
                    }
                    String from = one.optString("from", "");
                    String words = from.isEmpty() ? "Not shared"
                            : FleetDocument.EVERYONE.equals(from) ? "Whole fleet"
                            : FleetDocument.groupName(list, from);
                    Runnable open = from.isEmpty() ? null : () -> {
                        fleetOpenPage = "";
                        fleetTab = "shared";
                        fleetScope = from;
                        fleetSection = section;
                        showFleetPage();
                    };
                    addListRow(ownSettings, theme, glyphRow(theme, R.drawable.ic_sensor_tune,
                            FleetDocument.sectionLabel(section), words + " · "
                                    + one.optString("summary"), null, open, false), first);
                    first = false;
                }
            });
        }, "MuralisFleetSettings").start();
        Button identify = textButton(theme, "Identify");
        identify.setOnClickListener(view -> fleetWork(app,
                () -> FleetServer.identifyOn(app, entry)));
        if (member.self) {
            CompoundButton follows = themedSwitch(theme, "Follow the fleet's shared settings",
                    FleetDocument.followsFleet(entry));
            follows.setOnCheckedChangeListener((button, checked) -> {
                if (button.isPressed()) {
                    fleetWork(app, () -> FleetServer.setFollowsFleet(app, checked));
                }
            });
            box.addView(follows, matchWrapClose());
            Button leaveFleet = textButton(theme, "Leave the fleet");
            leaveFleet.setTextColor(theme.bad);
            leaveFleet.setOnClickListener(view -> confirmLeaveFleet());
            box.addView(fittingButtonRow(identify, leaveFleet), matchWrapClose());
        } else {
            TextView followsLine = new FlushText(this);
            followsLine.setTextSize(13);
            followsLine.setTextColor(theme.subtext);
            followsLine.setText(HttpAdminServer.followsLine(entry));
            box.addView(followsLine, matchWrapClose());
            Button remove = textButton(theme, "Remove");
            remove.setTextColor(theme.bad);
            remove.setOnClickListener(view -> confirmRemove("Remove " + member.name + "?",
                    HttpAdminServer.REMOVE_CONSEQUENCE,
                    () -> fleetWork(app, () -> {
                        String refused = FleetServer.removeMember(app, spki, true);
                        mainHandler.post(() -> {
                            fleetPanel = "";
                            fleetOpenPage = "";
                            fleetTicked.remove(spki);
                            showFleetPage();
                        });
                        return refused;
                    })));
            // Not for this panel: here they would be a way out past its own combinations and PIN.
            Button settings = textButton(theme, "Open settings");
            settings.setOnClickListener(view -> fleetWork(app,
                    () -> FleetServer.panelActionOn(app, entry, FleetServer.SETTINGS)));
            Button dashboard = textButton(theme, "Open dashboard");
            dashboard.setOnClickListener(view -> fleetWork(app,
                    () -> FleetServer.panelActionOn(app, entry, FleetServer.DASHBOARD)));
            Button leave = textButton(theme, "Go to home screen");
            leave.setOnClickListener(view -> confirmKeepingScreen(
                    HttpAdminServer.leaveTitle(member.name), HttpAdminServer.LEAVE_CONSEQUENCE,
                    "Go to home screen", false, () -> fleetWork(app,
                            () -> FleetServer.panelActionOn(app, entry, FleetServer.HOME_SCREEN))));
            WrapRow actions = new WrapRow();
            for (Button action : new Button[] {identify, dashboard, settings, leave, remove}) {
                actions.addView(action);
            }
            box.addView(actions, matchWrapClose());
        }
        return box;
    }

    private LinearLayout.LayoutParams fleetLabelParams() {
        LinearLayout.LayoutParams params = matchWrap();
        params.topMargin = dp(16);
        params.bottomMargin = dp(4);
        return params;
    }

    private LinearLayout healthChip(KioskTheme theme, int glyph, String words, boolean bad) {
        LinearLayout chip = new LinearLayout(this);
        chip.setOrientation(LinearLayout.HORIZONTAL);
        chip.setGravity(Gravity.CENTER_VERTICAL);
        chip.setMinimumHeight(dp(40));
        android.graphics.drawable.GradientDrawable shape = theme.panel(Color.TRANSPARENT, dp(8));
        shape.setStroke(dp(1), bad ? theme.bad : theme.border);
        chip.setBackground(new android.graphics.drawable.InsetDrawable(shape, 0, dp(4), 0,
                dp(4)));
        // After the background, which sets the padding to its insets.
        chip.setPadding(dp(8), dp(8), dp(12), dp(8));
        ImageView icon = new ImageView(this);
        icon.setImageResource(glyph);
        icon.setImageTintList(ColorStateList.valueOf(bad ? theme.bad : theme.subtext));
        LinearLayout.LayoutParams iconParams = new LinearLayout.LayoutParams(dp(18), dp(18));
        iconParams.rightMargin = dp(8);
        chip.addView(icon, iconParams);
        TextView text = new FlushText(this);
        text.setText(words);
        text.setTextSize(14);
        text.setTextColor(bad ? theme.bad : theme.text);
        chip.addView(text);
        return chip;
    }

    private void moveGroupTo(Context app, String id, int to) {
        fleetWork(app, () -> {
            String refused = FleetServer.moveGroup(app, id, to);
            mainHandler.post(() -> redrawInPlace(this::showFleetPage));
            return refused;
        });
    }

    private LinearLayout fleetGroupsCard(KioskTheme theme, java.util.Map<String, Object> list) {
        Context app = getApplicationContext();
        java.util.Map<String, String> groups = FleetDocument.groups(list);
        LinearLayout card = card(theme, null);
        TextView count = new FlushText(this);
        count.setText(groups.size() == 1 ? "1 group" : groups.size() + " groups");
        card.addView(listHead(theme, "Groups", count), matchWrap());
        if (groups.isEmpty()) {
            TextView none = new FlushText(this);
            none.setTextSize(14);
            none.setTextColor(theme.subtext);
            none.setText("No groups yet.");
            card.addView(none, matchWrapClose());
        }
        LinearLayout rows = new LinearLayout(this);
        rows.setOrientation(LinearLayout.VERTICAL);
        card.addView(rows, matchWrap());
        boolean first = true;
        int place = 0;
        for (java.util.Map.Entry<String, String> group : groups.entrySet()) {
            String id = group.getKey();
            String name = group.getValue();
            int at = place;
            place++;
            WrapRow names = new WrapRow();
            int members = 0;
            for (java.util.Map<String, Object> member : FleetDocument.members(list)) {
                if (FleetDocument.memberGroups(list, member).contains(id)) {
                    members++;
                    names.addView(readOnlyChip(theme, TinyJson.string(member,
                            FleetDocument.NAME, "")));
                }
            }
            LinearLayout trailing = new LinearLayout(this);
            trailing.setOrientation(LinearLayout.HORIZONTAL);
            for (boolean up : new boolean[] {true, false}) {
                ImageButton move = iconButton(theme, up ? R.drawable.ic_arrow_up
                        : R.drawable.ic_arrow_down, "Move " + name + (up ? " up" : " down"));
                boolean can = up ? place > 1 : place < groups.size();
                move.setEnabled(can);
                move.setAlpha(can ? 1f : 0.38f);
                move.setOnClickListener(view -> moveGroupTo(app, id, up ? at - 1 : at + 1));
                trailing.addView(move, new LinearLayout.LayoutParams(dp(40), dp(40)));
            }
            ImageButton shared = iconButton(theme, R.drawable.ic_sensor_tune,
                    "Shared settings of " + name);
            shared.setOnClickListener(view -> {
                fleetTab = "shared";
                fleetScope = id;
                showFleetPage();
            });
            trailing.addView(shared, new LinearLayout.LayoutParams(dp(40), dp(40)));
            ImageButton remove = iconButton(theme, R.drawable.ic_trash, "Remove " + name);
            remove.setOnClickListener(view -> confirmRemove("Remove the group " + name + "?",
                    "The group's shared settings stop; the group's panels keep the current settings.",
                    () -> fleetWork(app, () -> {
                        String refused = FleetServer.removeGroup(app, id);
                        mainHandler.post(() -> redrawInPlace(this::showFleetPage));
                        return refused;
                    })));
            trailing.addView(remove, new LinearLayout.LayoutParams(dp(40), dp(40)));
            LinearLayout row = glyphRow(theme, groups.size() > 1 ? R.drawable.ic_drag_indicator
                    : R.drawable.ic_fleet, name, members == 1 ? "1 panel" : members + " panels",
                    trailing, null, false, false);
            View grip = row.getChildAt(0);
            if (names.getChildCount() > 0) {
                LinearLayout whole = new LinearLayout(this);
                whole.setOrientation(LinearLayout.VERTICAL);
                whole.addView(row, matchWrap());
                // A margin, not padding: WrapRow lays its chips out from its own edge.
                LinearLayout.LayoutParams namesParams = matchWrap();
                namesParams.leftMargin = dp(56);
                namesParams.rightMargin = dp(8);
                namesParams.bottomMargin = dp(8);
                whole.addView(names, namesParams);
                row = whole;
            }
            if (groups.size() > 1) {
                LinearLayout.LayoutParams gripParams = new LinearLayout.LayoutParams(dp(40),
                        dp(40));
                gripParams.leftMargin = -dp(8);
                gripParams.rightMargin = dp(8);
                grip.setPadding(dp(8), dp(8), dp(8), dp(8));
                grip.setLayoutParams(gripParams);
                grip.setOnTouchListener(new RowDrag(theme, rows, row,
                        to -> moveGroupTo(app, id, to)));
            }
            addListRow(rows, theme, row, first);
            first = false;
        }
        if (groups.size() > 1) {
            TextView order = new FlushText(this);
            order.setTextSize(13);
            order.setTextColor(theme.subtext);
            order.setText(HttpAdminServer.GROUP_ORDER);
            card.addView(order, matchWrapClose());
        }
        EditText newGroup = themedInput(theme, "", false);
        newGroup.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        newGroup.setTypeface(Typeface.DEFAULT);
        // A fixed gap above the field: a bare View asked to wrap takes all the room it is given.
        card.addView(new View(this), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(16)));
        addField(card, theme, "New group", newGroup);
        LinearLayout suggestions = new LinearLayout(this);
        suggestions.setOrientation(LinearLayout.HORIZONTAL);
        android.widget.HorizontalScrollView suggestionsScroll =
                new android.widget.HorizontalScrollView(this);
        suggestionsScroll.setHorizontalScrollBarEnabled(false);
        for (String suggestion : FleetDocument.GROUP_SUGGESTIONS) {
            if (!groups.containsValue(suggestion)) {
                Button chip = textButton(theme, suggestion);
                chip.setOnClickListener(view -> newGroup.setText(suggestion));
                suggestions.addView(chip, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            }
        }
        suggestionsScroll.addView(suggestions);
        card.addView(suggestionsScroll, matchWrapClose());
        Button addGroup = tonalButton(theme, "Add group");
        addGroup.setOnClickListener(view -> {
            String name = newGroup.getText().toString();
            fleetWork(app, () -> {
                String refused = FleetServer.createGroup(app, name, new String[1]);
                if (refused == null) {
                    mainHandler.post(() -> redrawInPlace(this::showFleetPage));
                }
                return refused;
            });
        });
        card.addView(fittingButtonRow(addGroup), matchWrapClose());
        return card;
    }

    private TextView readOnlyChip(KioskTheme theme, String words) {
        TextView chip = new FlushText(this);
        chip.setText(words);
        chip.setTextSize(13);
        chip.setTextColor(theme.subtext);
        chip.setGravity(Gravity.CENTER_VERTICAL);
        chip.setMinHeight(dp(28));
        chip.setPadding(dp(10), 0, dp(10), 0);
        android.graphics.drawable.GradientDrawable shape = theme.panel(Color.TRANSPARENT, dp(8));
        shape.setStroke(dp(1), theme.border);
        chip.setBackground(shape);
        return chip;
    }

    private void fleetSharedTab(LinearLayout page, KioskTheme theme,
            java.util.Map<String, Object> list, boolean wide, LinearLayout.LayoutParams params) {
        java.util.Map<String, String> groups = FleetDocument.groups(list);
        if (!FleetDocument.EVERYONE.equals(fleetScope) && !groups.containsKey(fleetScope)) {
            fleetScope = FleetDocument.EVERYONE;
        }
        java.util.List<String> ids = new java.util.ArrayList<>(
                java.util.Arrays.asList(FleetDocument.SECTIONS));
        ids.remove("alerts");
        if (!ids.contains(fleetSection)) {
            fleetSection = ids.get(0);
        }
        LinearLayout nav = wide ? navPanel(theme) : card(theme, null);
        nav.addView(fleetScopeChips(theme, groups, wide), navRowParams());
        boolean first = true;
        for (String section : ids) {
            java.util.Map<String, Object> values = FleetDocument.sectionValues(list, fleetScope,
                    section);
            String summary = FleetProfile.summary(this, section, values);
            if (FleetDocument.EVERYONE.equals(fleetScope)) {
                java.util.List<String> winners = new java.util.ArrayList<>();
                for (java.util.Map.Entry<String, String> group : groups.entrySet()) {
                    if (FleetDocument.sectionValues(list, group.getKey(), section) != null) {
                        winners.add(group.getValue());
                    }
                }
                if (values != null && !winners.isEmpty()) {
                    summary += " · not for " + String.join(", ", winners);
                }
            }
            addFleetSectionRow(nav, theme, wide, section, values == null
                    ? R.drawable.ic_remove_circle : R.drawable.ic_check,
                    FleetDocument.sectionLabel(section), summary, first);
            first = false;
        }
        if (wide) {
            page.addView(listDetailPair(nav, fleetSectionBox(theme, list, fleetScope,
                    fleetSection, true), fleetScope + "/" + fleetSection), params);
        } else {
            page.addView(paneOf(nav), params);
        }
    }

    private View fleetScopeChips(KioskTheme theme, java.util.Map<String, String> groups,
            boolean wide) {
        WrapRow scopes = new WrapRow();
        java.util.Map<String, String> scopeNames = new java.util.LinkedHashMap<>();
        scopeNames.put(FleetDocument.EVERYONE, FleetDocument.EVERYONE_NAME);
        scopeNames.putAll(groups);
        for (java.util.Map.Entry<String, String> scope : scopeNames.entrySet()) {
            CheckBox chip = dayChip(theme, scope.getValue(), scope.getValue(),
                    scope.getKey().equals(fleetScope));
            chip.setOnClickListener(view -> {
                fleetScope = scope.getKey();
                redrawInPlace(this::showFleetPage);
            });
            scopes.addView(chip);
        }
        if (!wide) {
            return scopes;
        }
        LinearLayout inset = new LinearLayout(this);
        inset.setPadding(dp(8), 0, dp(8), 0);
        inset.addView(scopes, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return inset;
    }

    private void fleetAlertsTab(LinearLayout page, KioskTheme theme,
            java.util.Map<String, Object> list, boolean wide, LinearLayout.LayoutParams params) {
        java.util.Map<String, String> groups = FleetDocument.groups(list);
        if (!FleetDocument.EVERYONE.equals(fleetScope) && !groups.containsKey(fleetScope)) {
            fleetScope = FleetDocument.EVERYONE;
        }
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.addView(fleetScopeChips(theme, groups, false), matchWrap());
        LinearLayout.LayoutParams boxParams = matchWrap();
        boxParams.topMargin = dp(12);
        column.addView(fleetSectionBox(theme, list, fleetScope, "alerts", true), boxParams);
        LinearLayout.LayoutParams latelyParams = matchWrap();
        latelyParams.topMargin = dp(12);
        column.addView(latelyCard(theme), latelyParams);
        page.addView(paneOf(column), params);
    }

    private void addFleetSectionRow(LinearLayout nav, KioskTheme theme, boolean wide,
            String section, int glyph, String label, String summary, boolean first) {
        Runnable open = () -> {
            fleetSection = section;
            if (wide) {
                redrawInPlace(this::showFleetPage);
            } else {
                showFleetSectionPage(section);
            }
        };
        LinearLayout row = glyphRow(theme, glyph, label, summary, null, open, false, !wide);
        if (wide) {
            addMenuRow(nav, theme, row, first, section.equals(fleetSection), open);
        } else {
            addListRow(nav, theme, row, first);
        }
    }

    private void showFleetSectionPage(String section) {
        if (widthClass() == 2) {
            fleetSection = section;
            showFleetPage();
            return;
        }
        java.util.Map<String, Object> list = KioskConfig.fleetDocumentOf(this);
        if (list == null || !FleetServer.proStatus(this).pro) {
            fleetOpenPage = "";
            showFleetPage();
            return;
        }
        fleetSection = section;
        fleetOpenPage = "section";
        currentScreen = () -> showFleetSectionPage(section);
        LinearLayout page = subPage(section.equals("history") ? "History"
                : FleetDocument.sectionLabel(section), this::leaveFleetPage);
        KioskTheme theme = currentTheme();
        page.addView(paneOf(fleetSectionBox(theme, list, fleetScope, section, false)),
                matchWrap());
        setContentView(scrollPage(theme, page));
        watchLists("fleet", page, () -> redrawInPlace(() -> showFleetSectionPage(section)));
    }

    private LinearLayout fleetSectionBox(KioskTheme theme, java.util.Map<String, Object> list,
            String scope, String section, boolean titled) {
        if (section.equals("history")) {
            return fleetHistoryBox(theme, titled);
        }
        Context app = getApplicationContext();
        java.util.Map<String, Object> values = FleetDocument.sectionValues(list, scope, section);
        String in = FleetDocument.EVERYONE.equals(scope) ? "the whole fleet"
                : "the group " + FleetDocument.groupName(list, scope);
        LinearLayout card = card(theme, titled ? FleetDocument.sectionLabel(section) : null);
        CompoundButton shared = themedSwitch(theme, "Shared in " + in, values != null);
        shared.setOnCheckedChangeListener((button, on) -> fleetWork(app, () -> {
            String refused = FleetServer.shareSection(app, scope, section,
                    on ? FleetProfile.read(app, section) : null);
            if (refused != null) {
                mainHandler.post(() -> redrawInPlace(currentScreen));
            }
            return refused;
        }));
        card.addView(shared, matchWrapClose());
        TextView rule = new FlushText(this);
        rule.setTextSize(13);
        rule.setTextColor(theme.subtext);
        rule.setText(values == null ? (section.equals("alerts")
                ? "Not shared: no alerts are raised for " + in + ". Switched on, this panel's"
                        + " alerts are shared."
                : "Not shared: each panel keeps a separate setting.")
                : "Shared with every panel of " + in + ".");
        card.addView(rule, matchWrapClose());
        if (values == null) {
            return card;
        }
        if (section.equals("integrations")) {
            addFleetValue(card, theme, "Integrations",
                    FleetProfile.summary(this, section, values));
        } else {
            addSharedForm(card, theme, scope, section, values,
                    FleetDocument.EVERYONE.equals(scope) ? "the whole fleet"
                            : FleetDocument.groupName(list, scope));
        }
        if (!section.equals("alerts")) {
            addSharedWho(card, theme, list, scope, section);
        }
        return card;
    }

    private void addSharedWho(LinearLayout card, KioskTheme theme,
            java.util.Map<String, Object> list, String scope, String section) {
        Long stamp = FleetDocument.sharedBy(list, section).get(scope);
        String in = FleetDocument.EVERYONE.equals(scope) ? "the whole fleet"
                : FleetDocument.groupName(list, scope);
        card.addView(fieldCaption(theme, "On the panels of " + in), fleetLabelParams());
        java.util.Map<String, java.util.Map<String, Object>> entries = new java.util.HashMap<>();
        for (java.util.Map<String, Object> entry : FleetDocument.members(list)) {
            entries.put(TinyJson.string(entry, FleetDocument.ID, ""), entry);
        }
        boolean any = false;
        for (FleetHealth.Member member : FleetServer.healthMembers(this)) {
            java.util.Map<String, Object> entry = entries.get(member.id);
            String wins = entry == null ? null
                    : FleetDocument.winsOver(list, entry, scope, section);
            if (wins == null && (entry == null
                    || !scope.equals(FleetDocument.sourceGroup(list, entry, section)))) {
                continue;
            }
            addListRow(card, theme, glyphRow(theme, R.drawable.ic_fleet, member.name,
                    wins != null ? FleetDocument.groupName(list, wins) + " wins"
                            : FleetHealth.sharedStateWords(member, section,
                                    stamp == null ? 0 : stamp),
                    null, null, false), !any);
            any = true;
        }
        TextView rule = new FlushText(this);
        rule.setTextSize(13);
        rule.setTextColor(theme.subtext);
        rule.setText((any ? "" : "No panel takes this setting from here. ") + "A saved shared setting"
                + " reaches every panel automatically; a panel that was offline catches up when"
                + " back online.");
        LinearLayout.LayoutParams ruleParams = matchWrapClose();
        ruleParams.topMargin = dp(8);
        card.addView(rule, ruleParams);
    }

    private void addFleetValue(LinearLayout card, KioskTheme theme, String label, String value) {
        TextView name = fieldCaption(theme, label);
        LinearLayout.LayoutParams nameParams = matchWrap();
        nameParams.topMargin = dp(12);
        card.addView(name, nameParams);
        TextView shown = new FlushText(this);
        shown.setTextSize(15);
        shown.setTextColor(theme.text);
        shown.setText(value);
        card.addView(shown, matchWrap());
    }

    private void addSharedForm(LinearLayout card, KioskTheme theme, String scope,
            String section, java.util.Map<String, Object> values, String scopeName) {
        Context app = getApplicationContext();
        LinearLayout ready = null;
        java.util.Map<String, java.util.function.Supplier<String>> readers =
                new java.util.LinkedHashMap<>();
        java.util.Map<String, RadioGroup> menus = new java.util.HashMap<>();
        java.util.List<LinearLayout> depending = new java.util.ArrayList<>();
        for (FleetProfile.Field field : FleetProfile.fields(app, section)) {
            Object value = values.get(field.key);
            String text = FleetProfile.shown(value);
            if (field.key.equals("alert_ntfy_url")) {
                card.addView(formPart(theme, HttpAdminServer.ALERTS_SEND_TO), matchWrapClose());
                if (!FleetProfile.alertChannelSet(values)) {
                    TextView none = new FlushText(this);
                    none.setTextSize(13);
                    none.setTextColor(theme.subtext);
                    none.setText(HttpAdminServer.ALERTS_NO_CHANNEL);
                    card.addView(none, matchWrapClose());
                }
            } else if (field.key.equals(FleetProfile.ALERTS_READY_MADE)) {
                card.addView(formPart(theme, HttpAdminServer.ALERTS_READY), matchWrapClose());
                ready = new LinearLayout(this);
                ready.setOrientation(LinearLayout.VERTICAL);
                ready.setAlpha(FleetProfile.alertChannelSet(values) ? 1f : 0.5f);
                card.addView(ready, matchWrapClose());
            }
            LinearLayout into = ready != null ? ready : card;
            if (field.whenKey != null) {
                into = new LinearLayout(this);
                into.setOrientation(LinearLayout.VERTICAL);
                into.setTag(field);
                card.addView(into, matchWrapClose());
                depending.add(into);
            }
            switch (field.type) {
                case "switch": {
                    CompoundButton box = themedSwitch(theme, field.label,
                            Boolean.TRUE.equals(value));
                    into.addView(box, matchWrapClose());
                    readers.put(field.key, () -> box.isChecked() ? "1" : "0");
                    break;
                }
                case "select": {
                    TextView caption = new FlushText(this);
                    caption.setTextSize(13);
                    caption.setTextColor(theme.subtext);
                    caption.setText(field.label);
                    LinearLayout.LayoutParams captionParams = matchWrap();
                    captionParams.topMargin = dp(8);
                    into.addView(caption, captionParams);
                    RadioGroup choices = new RadioGroup(this);
                    for (int i = 0; i + 1 < field.options.length; i += 2) {
                        radioChoice(theme, choices, field.options[i + 1], field.options[i]);
                    }
                    if (field.options.length == 0) {
                        TextView none = new FlushText(this);
                        none.setTextColor(theme.subtext);
                        none.setText("None on this panel.");
                        into.addView(none, matchWrapClose());
                    }
                    checkRadioIfChanged(choices, text.isEmpty() && field.options.length > 0
                            ? field.options[0] : text);
                    into.addView(choices, matchWrapClose());
                    menus.put(field.key, choices);
                    readers.put(field.key, () -> {
                        View picked = choices.findViewById(choices.getCheckedRadioButtonId());
                        return picked == null ? text : (String) picked.getTag();
                    });
                    break;
                }
                default: {
                    boolean secret = "password".equals(field.type);
                    EditText input = themedInput(theme, secret ? "" : text, secret);
                    if ("number".equals(field.type)) {
                        input.setInputType(InputType.TYPE_CLASS_NUMBER);
                    } else if ("url".equals(field.type) || "host".equals(field.type)) {
                        input.setInputType(InputType.TYPE_CLASS_TEXT
                                | InputType.TYPE_TEXT_VARIATION_URI
                                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
                    }
                    if (secret) {
                        addField(into, theme, field.label, input,
                                text.isEmpty() ? "None shared." : "Blank keeps the current one.");
                    } else {
                        addField(into, theme, field.label, input);
                    }
                    readers.put(field.key, () -> input.getText().toString());
                    if (secret && !text.isEmpty() && field.key.startsWith("alert_")) {
                        CompoundButton clear = themedSwitch(theme,
                                HttpAdminServer.removeSaved(field.label), false);
                        into.addView(clear, matchWrapClose());
                        readers.put(field.key + "_clear", () -> clear.isChecked() ? "1" : "0");
                    }
                }
            }
        }
        Runnable showDepending = () -> {
            for (LinearLayout box : depending) {
                FleetProfile.Field field = (FleetProfile.Field) box.getTag();
                RadioGroup menu = menus.get(field.whenKey);
                View picked = menu == null ? null
                        : menu.findViewById(menu.getCheckedRadioButtonId());
                Object held = picked != null ? picked.getTag() : values.get(field.whenKey);
                box.setVisibility(field.shownFor(FleetProfile.shown(held))
                        ? View.VISIBLE : View.GONE);
            }
        };
        for (RadioGroup menu : menus.values()) {
            menu.setOnCheckedChangeListener((group, checked) -> showDepending.run());
        }
        showDepending.run();
        Button save = primaryButton(theme, "Save for " + scopeName);
        save.setOnClickListener(view -> {
            java.util.Map<String, String> form = new java.util.HashMap<>();
            for (java.util.Map.Entry<String, java.util.function.Supplier<String>> reader
                    : readers.entrySet()) {
                form.put(reader.getKey(), reader.getValue().get());
            }
            fleetWork(app, () -> {
                String[] problem = new String[1];
                java.util.Map<String, Object> typed = FleetProfile.fromForm(app, section, form,
                        values, problem);
                return typed == null ? problem[0]
                        : FleetServer.shareSection(app, scope, section, typed);
            });
        });
        card.addView(buttonRow(save), matchWrap());
        if ("alerts".equals(section)) {
            Button test = tonalButton(theme, "Send a test alert");
            TextView result = new FlushText(this);
            result.setTextSize(13);
            result.setTextColor(theme.subtext);
            result.setText(HttpAdminServer.ALERTS_TEST);
            test.setOnClickListener(view -> {
                test.setEnabled(false);
                result.setText("Sending…");
                new Thread(() -> {
                    String said = KioskService.testAlert(app, values);
                    mainHandler.post(() -> {
                        test.setEnabled(true);
                        result.setText(said);
                    });
                }, "MuralisAlertTest").start();
            });
            card.addView(buttonRow(test), matchWrap());
            card.addView(result, matchWrapClose());
        }
    }

    private LinearLayout latelyCard(KioskTheme theme) {
        LinearLayout lately = card(theme, "Lately");
        java.util.List<String[]> rows = FleetServer.lately(this);
        if (rows.isEmpty()) {
            TextView none = new FlushText(this);
            none.setTextSize(13);
            none.setTextColor(theme.subtext);
            none.setText("No alerts yet.");
            lately.addView(none, matchWrap());
        }
        for (String[] row : rows) {
            TextView what = new FlushText(this);
            what.setTextSize(15);
            what.setTextColor(theme.text);
            what.setText(row[0]);
            LinearLayout.LayoutParams whatParams = matchWrap();
            whatParams.topMargin = dp(10);
            lately.addView(what, whatParams);
            TextView detail = new FlushText(this);
            detail.setTextSize(13);
            detail.setTextColor(theme.subtext);
            detail.setText(row[1]);
            lately.addView(detail, matchWrap());
        }
        return lately;
    }

    private LinearLayout fleetHistoryBox(KioskTheme theme, boolean titled) {
        Context app = getApplicationContext();
        LinearLayout historyCard = card(theme, titled ? "History" : null);
        java.util.List<FleetServer.HistoryEntry> history = FleetServer.history(this);
        if (history.isEmpty()) {
            TextView none = new FlushText(this);
            none.setTextSize(13);
            none.setTextColor(theme.subtext);
            none.setText("No changes kept yet.");
            historyCard.addView(none, matchWrap());
        }
        LinearLayout older = new LinearLayout(this);
        older.setOrientation(LinearLayout.VERTICAL);
        older.setVisibility(View.GONE);
        int shownCount = 0;
        for (FleetServer.HistoryEntry entry : history) {
            LinearLayout into = shownCount++ < FleetServer.HISTORY_SHOWN ? historyCard : older;
            TextView line = new FlushText(this);
            line.setTextSize(15);
            line.setTextColor(theme.text);
            String changes = String.join("; ", entry.changes);
            line.setText(entry.changes.isEmpty()
                    ? "No change to the fleet's name, panels, groups or shared settings"
                    : Character.toUpperCase(changes.charAt(0)) + changes.substring(1));
            LinearLayout.LayoutParams lineParams = matchWrap();
            lineParams.topMargin = dp(10);
            into.addView(line, lineParams);
            TextView detail = new FlushText(this);
            detail.setTextSize(13);
            detail.setTextColor(theme.subtext);
            detail.setText(entry.author + ", " + FleetServer.readableTime(entry.updated)
                    + (entry.held ? " · now" : ""));
            into.addView(detail, matchWrapClose());
            boolean panelsOnly = !entry.changes.isEmpty();
            for (String change : entry.changes) {
                panelsOnly &= change.startsWith("panel ");
            }
            if (!entry.held && !panelsOnly) {
                Button restore = textButton(theme, "Restore");
                long version = entry.version;
                String when = FleetServer.readableTime(entry.updated);
                restore.setOnClickListener(view -> confirmKeepingScreen("Restore the fleet"
                        + " settings of " + when + "?", "The fleet name, groups and shared settings"
                        + " are set again for every panel; the list of panels stays unchanged.",
                        "Restore", false, () -> fleetWork(app, () -> {
                            String refused = FleetServer.restoreVersion(app, version);
                            mainHandler.post(() -> redrawInPlace(currentScreen));
                            return refused;
                        })));
                into.addView(fittingButtonRow(restore), matchWrapClose());
            }
        }
        if (older.getChildCount() > 0) {
            Button showOlder = textButton(theme, "Older changes");
            showOlder.setOnClickListener(view -> {
                older.setVisibility(View.VISIBLE);
                showOlder.setVisibility(View.GONE);
            });
            historyCard.addView(fittingButtonRow(showOlder), matchWrapClose());
            historyCard.addView(older, wideRow());
        }
        TextView historyRule = new FlushText(this);
        historyRule.setTextSize(13);
        historyRule.setTextColor(theme.subtext);
        historyRule.setText("The last " + KioskConfig.FLEET_HISTORY_SIZE + " changes. Restore sets"
                + " the fleet name, groups and shared settings back to that moment; the list of"
                + " panels stays.");
        LinearLayout.LayoutParams historyRuleParams = matchWrap();
        historyRuleParams.topMargin = dp(12);
        historyCard.addView(historyRule, historyRuleParams);
        return historyCard;
    }

    private void showFleetAddPage() {
        currentScreen = this::showFleetAddPage;
        LinearLayout page = subPage("Add a panel", this::showFleetPage);
        KioskTheme theme = currentTheme();
        boolean ready = KioskRuntimeState.fleetListening() && FleetServer.proStatus(this).pro;
        LinearLayout card = card(theme, null);
        boolean camera = !JoinScanner.lenses(this).isEmpty();
        Object[][] ways = {
            {R.drawable.ic_sensor_camera, "Scan the panel's Join QR", camera
                    ? "With this panel's camera" : "This panel has no camera",
                    (Runnable) this::showAddPanelScanner, camera},
            {R.drawable.ic_pencil, "By the panel's code", "The code under the Join QR",
                    (Runnable) this::showAddByCode, true},
            {R.drawable.ic_add, "Invitation QR", "Sets up a new panel in this fleet",
                    (Runnable) () -> showInvitePage(true), true}};
        boolean first = true;
        for (Object[] way : ways) {
            boolean usable = ready && (Boolean) way[4];
            LinearLayout row = glyphRow(theme, (Integer) way[0], (String) way[1],
                    (String) way[2], null, null, !usable);
            if (usable) {
                Runnable open = (Runnable) way[3];
                row.setOnClickListener(view -> open.run());
            }
            addListRow(card, theme, row, first);
            first = false;
        }
        if (!FleetServer.proStatus(this).pro) {
            TextView pro = new FlushText(this);
            pro.setTextSize(13);
            pro.setTextColor(theme.subtext);
            pro.setText(FleetServer.proLine(this));
            card.addView(pro, matchWrapClose());
        }
        page.addView(paneOf(card), matchWrap());
        setContentView(scrollPage(theme, page));
    }

    private void showFleetSayPage() {
        currentScreen = this::showFleetSayPage;
        int count = speakersTicked.size();
        LinearLayout page = subPage("Announce to " + (speakersAll ? "all " : "")
                + (count == 1 ? "1 panel" : count + " panels"), this::showFleetPage);
        KioskTheme theme = currentTheme();
        if (KioskConfig.fleetDocumentOf(this) == null) {
            showFleetPage();
            return;
        }
        LinearLayout speakers = new LinearLayout(this);
        speakers.setOrientation(LinearLayout.VERTICAL);
        fillSpeakersCard(speakers, theme);
        page.addView(paneOf(speakers), matchWrap());
        setContentView(scrollPage(theme, page));
    }

    private static String speakersSentence = "";
    private static String speakersSound = "";

    private static final class SimpleWatcher implements android.text.TextWatcher {
        private final java.util.function.Consumer<String> after;

        SimpleWatcher(java.util.function.Consumer<String> after) {
            this.after = after;
        }

        @Override
        public void beforeTextChanged(CharSequence text, int start, int count, int added) {
        }

        @Override
        public void onTextChanged(CharSequence text, int start, int removed, int count) {
        }

        @Override
        public void afterTextChanged(android.text.Editable text) {
            after.accept(text.toString());
        }
    }
    private final java.util.Set<String> speakersTicked = new java.util.HashSet<>();
    private boolean speakersAll;

    private void fillSpeakersCard(LinearLayout into, KioskTheme theme) {
        into.removeAllViews();
        Context app = getApplicationContext();
        LinearLayout card = card(theme, null);
        into.addView(card, matchWrap());
        TextView result = new FlushText(this);
        result.setTextSize(14);
        result.setTextColor(theme.subtext);
        result.setVisibility(View.GONE);
        String target = "panels:" + String.join(",", speakersTicked);
        Runnable[] reload = new Runnable[1];
        java.util.function.Consumer<String[]> send = what -> {
            result.setText("Sending...");
            result.setVisibility(View.VISIBLE);
            new Thread(() -> {
                org.json.JSONObject done = FleetSpeakers.act(app, target, what[0], what[1]);
                String line = done.optString("detail", done.optString("error", ""));
                mainHandler.post(() -> {
                    result.setText(line);
                    reload[0].run();
                });
            }, "MuralisFleetSpeakers").start();
        };
        EditText sentence = proseInput(theme, speakersSentence);
        sentence.addTextChangedListener(new SimpleWatcher(text -> speakersSentence = text));
        addField(card, theme, "Sentence", sentence);
        EditText sound = themedInput(theme, speakersSound, false);
        sound.addTextChangedListener(new SimpleWatcher(text -> speakersSound = text));
        sound.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        addField(card, theme, "Sound or stream address", sound);
        Button say = primaryButton(theme, "Say");
        say.setOnClickListener(view -> send.accept(
                new String[] {"say", sentence.getText().toString()}));
        Button play = tonalButton(theme, "Play");
        play.setOnClickListener(view -> send.accept(
                new String[] {"play", sound.getText().toString()}));
        Button stop = textButton(theme, "Stop all");
        stop.setOnClickListener(view -> send.accept(new String[] {"stop", null}));
        card.addView(fittingButtonRow(say, play, stop), matchWrapClose());
        TextView volumeCaption = fieldCaption(theme, "Volume");
        LinearLayout.LayoutParams captionParams = matchWrapClose();
        captionParams.topMargin = dp(12);
        card.addView(volumeCaption, captionParams);
        SeekBar volume = speakerSlider(theme, 50, percent ->
                send.accept(new String[] {"volume", Integer.toString(percent)}));
        card.addView(volume, matchWrapClose());
        card.addView(result, matchWrapClose());
        TextView speakersOn = new FlushText(this);
        speakersOn.setTextSize(13);
        speakersOn.setTextColor(theme.subtext);
        speakersOn.setText("Only panels with the network speaker on play the sound. Stop all"
                + " reaches every panel; a panel not reached does not play the sound later.");
        LinearLayout.LayoutParams hintParams = matchWrap();
        hintParams.topMargin = dp(10);
        card.addView(speakersOn, hintParams);
        java.util.Map<String, Boolean> on = new java.util.concurrent.ConcurrentHashMap<>();
        reload[0] = () -> {
            for (String asked : speakersTicked) {
                new Thread(() -> {
                    org.json.JSONArray panels = FleetSpeakers.states(app, asked)
                            .optJSONArray("panels");
                    org.json.JSONObject one = panels == null ? null : panels.optJSONObject(0);
                    on.put(asked, one != null && one.optBoolean("reached")
                            && one.optBoolean("on"));
                    mainHandler.post(() -> {
                        if (!card.isAttachedToWindow()) {
                            return;
                        }
                        int lit = 0;
                        for (boolean speaker : on.values()) {
                            lit += speaker ? 1 : 0;
                        }
                        speakersOn.setText("Only panels with the network speaker on play the sound: "
                                + lit + " of " + speakersTicked.size() + ". Stop all reaches every"
                                + " panel; a panel not reached does not play the sound later.");
                    });
                }, "MuralisFleetSpeakers").start();
            }
        };
        reload[0].run();
    }

    private SeekBar speakerSlider(KioskTheme theme, int percent,
            java.util.function.IntConsumer onSet) {
        SeekBar slider = new SeekBar(this);
        slider.setMax(100);
        slider.setProgress(percent);
        slider.getProgressDrawable().setColorFilter(theme.accent,
                android.graphics.PorterDuff.Mode.SRC_IN);
        slider.getThumb().setColorFilter(theme.accent, android.graphics.PorterDuff.Mode.SRC_IN);
        slider.setMinimumHeight(dp(48));
        slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
            }

            @Override
            public void onStartTrackingTouch(SeekBar bar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar bar) {
                onSet.accept(bar.getProgress());
            }
        });
        return slider;
    }

    private void fleetWork(Context app, java.util.function.Supplier<String> work) {
        new Thread(() -> {
            String refused = work.get();
            if (refused != null) {
                mainHandler.post(() -> {
                    if (!isFinishing()) {
                        Toast.makeText(app, "Not changed: " + refused + ".", Toast.LENGTH_LONG)
                                .show();
                    }
                });
            }
        }, "MuralisFleetChange").start();
    }

    /**
     * Sampled down to about twice {@code heightPx}, so several panels' pictures do not hold whole
     * screens of pixels. Null when it cannot be decoded.
     */
    private static android.graphics.Bitmap thumbnailOf(byte[] jpeg, int heightPx) {
        try {
            android.graphics.BitmapFactory.Options bounds =
                    new android.graphics.BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, bounds);
            android.graphics.BitmapFactory.Options options =
                    new android.graphics.BitmapFactory.Options();
            options.inSampleSize = 1;
            while (bounds.outHeight / (options.inSampleSize * 2) >= heightPx * 2) {
                options.inSampleSize *= 2;
            }
            return android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, options);
        } catch (RuntimeException | OutOfMemoryError failed) {
            return null;
        }
    }

    private String pageUrl(String stored) {
        return FleetProfile.fillPlaceholders(this, stored);
    }

    private TextView formPart(KioskTheme theme, String text) {
        TextView part = sectionTitle(theme, text, 16);
        part.setTextSize(16);
        part.setTypeface(MEDIUM);
        return part;
    }

    private TextView sectionTitle(KioskTheme theme, String text, int topDp) {
        TextView title = new FlushText(this);
        title.setTextSize(14);
        title.setTextColor(theme.text);
        title.setText(text);
        title.setPadding(0, dp(topDp), 0, 0);
        return title;
    }

    private void addSharedLine(LinearLayout card, KioskTheme theme, String section) {
        String line = FleetProfile.sharedLine(this, section);
        if (line == null) {
            return;
        }
        TextView shared = new FlushText(this);
        shared.setTextSize(13);
        shared.setTextColor(theme.subtext);
        shared.setText(line);
        LinearLayout.LayoutParams params = matchWrap();
        params.bottomMargin = FleetProfile.fromWholeFleet(section) ? 0 : dp(10);
        card.addView(shared, params);
        if (FleetProfile.fromWholeFleet(section)) {
            Context app = getApplicationContext();
            Button stop = textButton(theme, "Stop following the whole fleet");
            stop.setOnClickListener(view -> fleetWork(app, () -> {
                String refused = FleetServer.setFollowsFleet(app, false);
                if (refused == null) {
                    mainHandler.post(this::redrawThisScreen);
                }
                return refused;
            }));
            card.addView(buttonRow(stop), matchWrapClose());
        }
    }

    private LinearLayout sectionBody(KioskTheme theme) {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        return body;
    }

    private String openSection = "";
    private static final String GROUP_SHOWS = "Panel";
    private static final String GROUP_SCREEN = "Screen and sound";
    private static final String GROUP_AUTOMATION = "Automation";
    private static final String GROUP_CONNECTIONS = "Connections";
    private static final String GROUP_SECURITY = "Security";
    private static final String GROUP_SYSTEM = "System";

    private static List<View> clickables(View view, List<View> into) {
        if (view.getVisibility() != View.VISIBLE) {
            return into;
        }
        if (view.isClickable() && view.isFocusable()) {
            into.add(view);
        } else if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                clickables(group.getChildAt(i), into);
            }
        }
        return into;
    }

    private View settingsMenu(KioskTheme theme, List<Section> sections, Runnable onOpenDashboard) {
        boolean wide = getResources().getConfiguration().screenWidthDp >= 840;
        LinearLayout footer = new LinearLayout(this);
        footer.setOrientation(LinearLayout.VERTICAL);
        footer.addView(openDashboardRow(theme, onOpenDashboard, wide), matchWrap());
        // Ordinary installs only: on a device-owner panel Muralis is HOME and would come back at
        // once, and the escape combination is the way out. Not on the web admin or MQTT either: a
        // remote close could not be undone from afar.
        if (!isDeviceOwner()) {
            LinearLayout.LayoutParams closeParams = matchWrap();
            closeParams.topMargin = dp(8);
            footer.addView(closeMuralisRow(theme, wide), closeParams);
        }
        return wide ? listDetail(theme, sections, footer) : accordion(theme, sections, footer);
    }

    private LinearLayout openDashboardRow(KioskTheme theme, Runnable onOpen, boolean inList) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(72));
        int side = dp(inList ? 24 : 16);
        row.setPadding(side, dp(8), side, dp(8));
        row.setBackground(theme.ripple(theme.panel(theme.accent, dp(12)),
                theme.panel(Color.WHITE, dp(12)), theme.onAccent()));
        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.ic_dashboard);
        icon.setImageTintList(ColorStateList.valueOf(theme.onAccent()));
        LinearLayout.LayoutParams iconParams = new LinearLayout.LayoutParams(dp(24), dp(24));
        iconParams.rightMargin = dp(20);
        row.addView(icon, iconParams);
        TextView label = new FlushText(this);
        label.setText("Open dashboard");
        label.setTextColor(theme.onAccent());
        label.setTextSize(16);
        label.setTypeface(MEDIUM);
        row.addView(label, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.setContentDescription("Open dashboard: save these settings and show the page");
        row.setOnClickListener(view -> onOpen.run());
        return row;
    }

    private LinearLayout closeMuralisRow(KioskTheme theme, boolean inList) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(72));
        int side = dp(inList ? 24 : 16);
        row.setPadding(side, dp(8), side, dp(8));
        android.graphics.drawable.GradientDrawable outline =
                new android.graphics.drawable.GradientDrawable();
        outline.setCornerRadius(dp(12));
        outline.setStroke(dp(1), theme.border);
        row.setBackground(theme.ripple(outline, theme.panel(Color.WHITE, dp(12)), theme.accent));
        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.ic_sensor_power_button);
        icon.setImageTintList(ColorStateList.valueOf(theme.accent));
        LinearLayout.LayoutParams iconParams = new LinearLayout.LayoutParams(dp(24), dp(24));
        iconParams.rightMargin = dp(20);
        row.addView(icon, iconParams);
        TextView label = new FlushText(this);
        label.setText("Close Muralis");
        label.setTextColor(theme.accent);
        label.setTextSize(16);
        label.setTypeface(MEDIUM);
        row.addView(label, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.setContentDescription("Close Muralis");
        row.setOnClickListener(view -> closeCompletely());
        return row;
    }

    private LinearLayout sectionRow(KioskTheme theme, Section section, boolean chevron) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(chevron ? 72 : 64));
        row.setPadding(dp(16), dp(8), dp(16), dp(8));
        ImageView icon = new ImageView(this);
        icon.setImageResource(section.icon);
        icon.setImageTintList(ColorStateList.valueOf(theme.subtext));
        LinearLayout.LayoutParams iconParams = new LinearLayout.LayoutParams(dp(24), dp(24));
        iconParams.rightMargin = dp(20);
        row.addView(icon, iconParams);
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView title = new FlushText(this);
        title.setText(section.title);
        title.setTextColor(theme.text);
        title.setTextSize(16);
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        texts.addView(title);
        TextView summary = new FlushText(this);
        summary.setText(section.summary.apply(KioskConfig.load(this)));
        liveSummaries.put(summary, section.summary);
        summary.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View view) {
            }

            @Override
            public void onViewDetachedFromWindow(View view) {
                liveSummaries.remove(view);
            }
        });
        summary.setTextColor(theme.subtext);
        summary.setTextSize(14);
        summary.setSingleLine(true);
        summary.setEllipsize(android.text.TextUtils.TruncateAt.END);
        texts.addView(summary);
        row.addView(texts, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (chevron) {
            ImageView arrow = new ImageView(this);
            arrow.setImageResource(R.drawable.ic_expand_more);
            arrow.setImageTintList(ColorStateList.valueOf(theme.subtext));
            arrow.setTag("chevron");
            LinearLayout.LayoutParams arrowParams = new LinearLayout.LayoutParams(dp(24), dp(24));
            arrowParams.leftMargin = dp(12);
            row.addView(arrow, arrowParams);
        }
        row.setBackground(theme.ripple(new android.graphics.drawable.ColorDrawable(
                Color.TRANSPARENT), new android.graphics.drawable.ColorDrawable(Color.WHITE),
                theme.text));
        return row;
    }

    private View accordion(KioskTheme theme, List<Section> sections, View footer) {
        int width = contentWidthDp();
        LinearLayout stack = new LinearLayout(this);
        stack.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams stackParams = new LinearLayout.LayoutParams(
                width > 720 ? dp(720) : ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        stackParams.gravity = Gravity.CENTER_HORIZONTAL;
        stack.setLayoutParams(stackParams);
        List<LinearLayout> rows = new ArrayList<>();
        List<LinearLayout> bodies = new ArrayList<>();
        boolean phone = width < 600;
        String group = null;
        LinearLayout list = null;
        View previous = null;
        for (int index = 0; index < sections.size(); index++) {
            Section section = sections.get(index);
            boolean first = !section.group.equals(group);
            if (first) {
                group = section.group;
                if (!group.isEmpty()) {
                    stack.addView(groupHeading(theme, group, stack.getChildCount() == 0),
                            wideRow());
                }
                list = new LinearLayout(this);
                list.setOrientation(LinearLayout.VERTICAL);
                LinearLayout.LayoutParams listParams = wideRow();
                listParams.topMargin = group.isEmpty() ? dp(16) : 0;
                stack.addView(list, listParams);
                previous = null;
            }
            LinearLayout row = sectionRow(theme, section, true);
            LinearLayout body = new LinearLayout(this);
            body.setOrientation(LinearLayout.VERTICAL);
            body.setPadding(dp(phone ? 16 : 68), dp(8), dp(16), dp(24));
            body.addView(section.body, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            boolean open = section.title.equals(openSection);
            body.setVisibility(open ? View.VISIBLE : View.GONE);
            rows.add(row);
            bodies.add(body);
            LinearLayout segment = new LinearLayout(this);
            segment.setOrientation(LinearLayout.VERTICAL);
            segment.addView(row, wideRow());
            segment.addView(body, wideRow());
            segment.setTag(R.id.segment_state, new Object[] {first, theme.card});
            paintAccordionRow(theme, row, open);
            if (previous != null) {
                paintSegment(theme, previous, false);
            }
            paintSegment(theme, segment, true);
            LinearLayout.LayoutParams segmentParams = wideRow();
            segmentParams.topMargin = first ? 0 : dp(2);
            list.addView(segment, segmentParams);
            previous = segment;
            final int mine = index;
            row.setOnClickListener(view -> {
                boolean opening = bodies.get(mine).getVisibility() != View.VISIBLE;
                keepInPlace(row);
                for (int other = 0; other < bodies.size(); other++) {
                    boolean on = opening && other == mine;
                    bodies.get(other).setVisibility(on ? View.VISIBLE : View.GONE);
                    paintAccordionRow(theme, rows.get(other), on);
                }
                openSection = opening ? section.title : "";
                if (opening) {
                    hideKeyboardIfShown();
                }
            });
        }
        if (footer != null) {
            LinearLayout.LayoutParams footerParams = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            footerParams.topMargin = dp(16);
            stack.addView(footer, footerParams);
        }
        return stack;
    }

    /**
     * Otherwise closing a section above pulls the tapped row up, and the next tap lands on another
     * one.
     */
    private void keepInPlace(View view) {
        ScrollView scroll = null;
        for (android.view.ViewParent parent = view.getParent(); parent != null;
                parent = parent.getParent()) {
            if (parent instanceof ScrollView) {
                scroll = (ScrollView) parent;
            }
        }
        if (scroll == null) {
            return;
        }
        int[] where = new int[2];
        view.getLocationOnScreen(where);
        int before = where[1];
        ScrollView page = scroll;
        page.getViewTreeObserver().addOnPreDrawListener(
                new android.view.ViewTreeObserver.OnPreDrawListener() {
                    @Override
                    public boolean onPreDraw() {
                        page.getViewTreeObserver().removeOnPreDrawListener(this);
                        int[] now = new int[2];
                        view.getLocationOnScreen(now);
                        page.scrollBy(0, now[1] - before);
                        return true;
                    }
                });
    }

    private LinearLayout segmentedChoice(KioskTheme theme, String[] labels, int chosen,
            java.util.function.IntConsumer onChoose) {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        int height = dp(40);
        float radius = height / 2f;
        android.graphics.drawable.GradientDrawable outline =
                new android.graphics.drawable.GradientDrawable();
        outline.setCornerRadius(radius);
        outline.setStroke(dp(1), theme.border);
        bar.setBackground(new android.graphics.drawable.InsetDrawable(outline, 0, dp(4), 0,
                dp(4)));
        bar.setPadding(dp(1), 0, dp(1), 0);
        for (int index = 0; index < labels.length; index++) {
            boolean on = index == chosen;
            if (index > 0) {
                View divider = new View(this);
                divider.setBackgroundColor(theme.border);
                LinearLayout.LayoutParams dividerParams = new LinearLayout.LayoutParams(dp(1),
                        height - dp(2));
                dividerParams.gravity = Gravity.CENTER_VERTICAL;
                bar.addView(divider, dividerParams);
            }
            LinearLayout segment = new LinearLayout(this);
            segment.setOrientation(LinearLayout.HORIZONTAL);
            segment.setGravity(Gravity.CENTER);
            if (on) {
                ImageView check = new ImageView(this);
                check.setImageResource(R.drawable.ic_check);
                check.setImageTintList(ColorStateList.valueOf(theme.onSecondaryContainer));
                LinearLayout.LayoutParams checkParams = new LinearLayout.LayoutParams(dp(18),
                        dp(18));
                checkParams.rightMargin = dp(8);
                segment.addView(check, checkParams);
            }
            TextView words = new FlushText(this);
            words.setText(labels[index]);
            words.setTextSize(14);
            words.setTypeface(MEDIUM);
            words.setSingleLine(true);
            words.setTextColor(on ? theme.onSecondaryContainer : theme.text);
            segment.addView(words);
            segment.setContentDescription(labels[index]);
            float left = index == 0 ? radius : 0;
            float right = index == labels.length - 1 ? radius : 0;
            float[] radii = {left, left, right, right, right, right, left, left};
            android.graphics.drawable.GradientDrawable fill =
                    new android.graphics.drawable.GradientDrawable();
            fill.setCornerRadii(radii);
            fill.setColor(on ? theme.secondaryContainer : Color.TRANSPARENT);
            android.graphics.drawable.GradientDrawable mask =
                    new android.graphics.drawable.GradientDrawable();
            mask.setCornerRadii(radii);
            mask.setColor(Color.WHITE);
            segment.setBackground(theme.ripple(
                    new android.graphics.drawable.InsetDrawable(fill, 0, dp(5), 0, dp(5)),
                    new android.graphics.drawable.InsetDrawable(mask, 0, dp(5), 0, dp(5)),
                    theme.text));
            // After the background, whose inset would otherwise become the padding.
            segment.setPadding(dp(8), 0, dp(8), 0);
            segment.setSelected(on);
            final int mine = index;
            segment.setOnClickListener(view -> onChoose.accept(mine));
            bar.addView(segment, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(48), 1f));
        }
        return bar;
    }

    private TextView groupHeading(KioskTheme theme, String name, boolean top) {
        TextView heading = new FlushText(this);
        heading.setText(name);
        heading.setTextColor(theme.accent);
        heading.setTextSize(14);
        heading.setTypeface(MEDIUM);
        heading.setPadding(dp(16), dp(top ? 4 : 20), dp(16), dp(8));
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            heading.setAccessibilityHeading(true);
        }
        return heading;
    }

    private static LinearLayout.LayoutParams wideRow() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private LinearLayout emptyState(KioskTheme theme, String title, String line) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, dp(8), 0, dp(8));
        TextView heading = new FlushText(this);
        heading.setText(title);
        heading.setTextColor(theme.text);
        heading.setTextSize(16);
        box.addView(heading, wideRow());
        if (line == null || line.isEmpty()) {
            return box;
        }
        TextView body = new FlushText(this);
        body.setText(line);
        body.setTextColor(theme.subtext);
        body.setTextSize(14);
        LinearLayout.LayoutParams bodyParams = wideRow();
        bodyParams.topMargin = dp(4);
        box.addView(body, bodyParams);
        return box;
    }

    /** The lift has the segment's top corners, since a segment does not clip what it holds. */
    private void paintAccordionRow(KioskTheme theme, LinearLayout row, boolean open) {
        Object state = row.getParent() instanceof View
                ? ((View) row.getParent()).getTag(R.id.segment_state) : null;
        float top = state instanceof Object[] && Boolean.TRUE.equals(((Object[]) state)[0])
                ? dp(16) : dp(4);
        float[] radii = {top, top, top, top, 0, 0, 0, 0};
        android.graphics.drawable.GradientDrawable fill =
                new android.graphics.drawable.GradientDrawable();
        fill.setCornerRadii(radii);
        fill.setColor(open ? theme.cardHigh : Color.TRANSPARENT);
        android.graphics.drawable.GradientDrawable mask =
                new android.graphics.drawable.GradientDrawable();
        mask.setCornerRadii(radii);
        mask.setColor(Color.WHITE);
        row.setBackground(theme.ripple(fill, mask, theme.text));
        View chevron = row.findViewWithTag("chevron");
        if (chevron != null) {
            chevron.setRotation(open ? 180f : 0f);
        }
    }

    private View listDetail(KioskTheme theme, List<Section> sections, View footer) {
        PanesRow pair = new PanesRow();
        LinearLayout navColumn = new LinearLayout(this);
        navColumn.setOrientation(LinearLayout.VERTICAL);
        LinearLayout nav = new LinearLayout(this);
        nav.setOrientation(LinearLayout.VERTICAL);
        nav.setBackground(theme.panel(theme.card, dp(12)));
        nav.setPadding(dp(8), dp(8), dp(8), dp(8));
        navColumn.addView(nav, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        if (footer != null) {
            LinearLayout.LayoutParams footerParams = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            footerParams.topMargin = dp(16);
            navColumn.addView(footer, footerParams);
        }
        LinearLayout.LayoutParams navParams = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        navParams.rightMargin = dp(24);
        pair.addView(navColumn, navParams);

        LinearLayout detail = card(theme, null);
        TextView detailTitle = cardTitle(theme, "");
        detail.addView(detailTitle, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        pair.addView(detail, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 2f));

        int openIndex = 0;
        for (int index = 0; index < sections.size(); index++) {
            if (sections.get(index).title.equals(openSection)) {
                openIndex = index;
            }
        }
        List<LinearLayout> rows = new ArrayList<>();
        String group = null;
        for (int index = 0; index < sections.size(); index++) {
            Section section = sections.get(index);
            if (!section.group.equals(group)) {
                group = section.group;
                if (group.isEmpty()) {
                    View gap = new View(this);
                    nav.addView(gap, new LinearLayout.LayoutParams(1, dp(12)));
                } else {
                    TextView heading = groupHeading(theme, group, index == 0);
                    heading.setPadding(dp(16), dp(index == 0 ? 8 : 16), dp(16), dp(4));
                    nav.addView(heading, wideRow());
                }
            }
            LinearLayout row = sectionRow(theme, section, false);
            rows.add(row);
            LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            nav.addView(row, rowParams);
            final int mine = index;
            row.setOnClickListener(view -> {
                showDetail(theme, detail, detailTitle, sections, rows, mine);
                openSection = section.title;
                pair.item = section.title;
                hideKeyboardIfShown();
            });
        }
        showDetail(theme, detail, detailTitle, sections, rows, openIndex);
        pair.first = navColumn;
        pair.second = detail;
        pair.item = sections.get(openIndex).title;
        return pair;
    }

    private void showDetail(KioskTheme theme, LinearLayout detail, TextView detailTitle,
            List<Section> sections, List<LinearLayout> rows, int index) {
        for (int other = 0; other < rows.size(); other++) {
            boolean on = other == index;
            LinearLayout row = rows.get(other);
            row.setBackground(theme.ripple(theme.pill(on ? theme.secondaryContainer
                    : Color.TRANSPARENT), theme.pill(Color.WHITE), theme.text));
            TextView title = (TextView) ((ViewGroup) row.getChildAt(1)).getChildAt(0);
            title.setTextColor(on ? theme.onSecondaryContainer : theme.text);
            title.setTypeface(on ? MEDIUM : Typeface.DEFAULT);
        }
        Section section = sections.get(index);
        while (detail.getChildCount() > 1) {
            detail.removeViewAt(1);
        }
        if (section.body.getParent() instanceof ViewGroup) {
            ((ViewGroup) section.body.getParent()).removeView(section.body);
        }
        detailTitle.setText(section.title);
        detail.addView(section.body, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        if (detail.getParent() instanceof ScrollView) {
            detail.getParent().requestLayout();
            ((ScrollView) detail.getParent()).scrollTo(0, 0);
        }
    }

    /**
     * Also takes the focus out of the box that has it, so a box that stores itself when it lets go
     * does so before the screen changes.
     */
    private void hideKeyboardIfShown() {
        View focused = getCurrentFocus();
        if (focused instanceof EditText) {
            hideKeyboard(focused);
        }
    }

    private LinearLayout listRow(KioskTheme theme, String label, Runnable onOpen) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(48));
        TextView text = new FlushText(this);
        text.setText(label);
        text.setTextColor(theme.accent);
        text.setTextSize(16);
        row.addView(text, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        ImageView chevron = new ImageView(this);
        chevron.setImageResource(R.drawable.ic_chevron_right);
        chevron.setImageTintList(ColorStateList.valueOf(theme.subtext));
        row.addView(chevron, new LinearLayout.LayoutParams(dp(24), dp(24)));
        row.setBackground(theme.ripple(new android.graphics.drawable.ColorDrawable(
                Color.TRANSPARENT), new android.graphics.drawable.ColorDrawable(Color.WHITE),
                theme.text));
        row.setOnClickListener(view -> onOpen.run());
        return row;
    }

    private ImageButton themeToggle(KioskTheme theme) {
        String mode = themeMode();
        boolean canFollow = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q;
        String next = THEME_LIGHT.equals(mode) ? THEME_DARK
                : THEME_DARK.equals(mode) && canFollow ? THEME_SYSTEM : THEME_LIGHT;
        int glyph = THEME_SYSTEM.equals(mode) ? R.drawable.ic_theme_auto
                : THEME_LIGHT.equals(mode) ? R.drawable.ic_theme_sun : R.drawable.ic_theme_moon;
        String now = THEME_SYSTEM.equals(mode) ? "Follow the device"
                : THEME_LIGHT.equals(mode) ? "Light" : "Dark";
        String then = THEME_SYSTEM.equals(next) ? "follow the device"
                : THEME_LIGHT.equals(next) ? "light" : "dark";
        ImageButton button = iconButton(theme, glyph, "Day and night: " + now + ". Tap for "
                + then);
        button.setOnClickListener(view -> {
            KioskConfig.storageContext(this).getSharedPreferences(UI_PREFERENCES, MODE_PRIVATE)
                    .edit().putString(CONFIGURATION_THEME, next).apply();
            redrawThisScreen();
        });
        return button;
    }


    private String dashboardSummary(KioskConfig config) {
        if (!KioskConfig.appLockOf(this).isEmpty()) {
            return "App: " + KioskConfig.appLockLabelOf(this)
                    + (AppLock.problem(this, KioskConfig.appLockOf(this)) == null ? ""
                            : ", not shown yet");
        }
        if (!KioskConfig.shownCamerasOf(this).isEmpty()) {
            return "Cameras: " + KioskConfig.shownCamerasOf(this);
        }
        String host = config.dashboardUrl.replaceFirst("^[a-z]+://", "").replaceFirst("/.*$", "");
        return host.isEmpty() ? "No dashboard yet" : host;
    }

    private String webAdminSummary(KioskConfig config) {
        return "Port " + config.httpPort
                + (!KioskRuntimeState.httpAdminListening() ? ""
                        : KioskRuntimeState.httpAdminSecure() ? " · HTTPS" : " · closed")
                + (config.webAdminEnabled ? "" : " · off");
    }

    private String sequencesSummary(KioskConfig config) {
        if (!config.touchscreen) {
            return "Back held or Menu" + (KioskConfig.escapePinSet(this) ? " · PIN" : " · no PIN");
        }
        if (config.settingsSequence.isEmpty() || config.launcherSequence.isEmpty()) {
            return "Not recorded yet";
        }
        return "2 combinations" + (KioskConfig.escapePinSet(this) ? " · PIN" : " · no PIN");
    }

    private String displaySummary() {
        String orientation = KioskConfig.orientationOf(this);
        return (KioskConfig.ORIENTATION_AUTO.equals(orientation) ? "Auto-rotate"
                : KioskConfig.ORIENTATION_PORTRAIT.equals(orientation) ? "Portrait" : "Landscape")
                + (KioskService.isAutoBrightnessOn(this) ? " · auto brightness"
                        : " · manual brightness");
    }

    private String screensaverSummary() {
        ScreensaverPolicy.Settings saver = KioskConfig.screensaverOf(this);
        return ScreensaverPolicy.OFF.equals(saver.mode) ? "Off"
                : ScreensaverPolicy.modeName(saver.mode) + " · after "
                        + ScreensaverPolicy.describeDuration(saver.idleSeconds);
    }

    private String camerasSummary() {
        return Cameras.summary(KioskConfig.camerasOf(this));
    }

    private String sensorsSummary() {
        return Sensors.summary(KioskRuntimeState.sensors());
    }

    private String automationsSummary() {
        java.util.List<Automations.Rule> rules = KioskConfig.automationsOf(this);
        int on = 0;
        for (Automations.Rule rule : rules) {
            if (rule.enabled) {
                on++;
            }
        }
        return rules.isEmpty() ? "None yet" : on + " of " + rules.size() + " on";
    }

    private final java.util.Map<TextView, java.util.function.Function<KioskConfig, String>>
            liveSummaries = new java.util.WeakHashMap<>();

    private boolean repaintSummaries() {
        if (liveSummaries.isEmpty()) {
            return false;
        }
        KioskConfig now = KioskConfig.load(this);
        for (java.util.Map.Entry<TextView, java.util.function.Function<KioskConfig, String>> row
                : liveSummaries.entrySet()) {
            if (!row.getKey().isAttachedToWindow()) {
                continue;
            }
            String line = row.getValue().apply(now);
            if (!line.contentEquals(row.getKey().getText())) {
                row.getKey().setText(line);
            }
        }
        return true;
    }

    private final java.util.Map<String, java.util.List<TextView>> sensorReadouts =
            new java.util.HashMap<>();
    private final java.util.Map<String, java.util.List<View>> sensorActions =
            new java.util.HashMap<>();

    private void paintSensorActions(String id, boolean on) {
        java.util.List<View> buttons = sensorActions.get(id);
        if (buttons == null) {
            return;
        }
        for (View button : buttons) {
            button.setEnabled(on);
            button.setAlpha(on ? 1f : 0.38f);
        }
    }

    private final java.util.Map<String, java.util.List<CompoundButton>> automationSwitches =
            new java.util.HashMap<>();

    private String listsKind;
    private String listsKey;
    private View listsRoot;
    private Runnable listsRefresh;

    private void watchLists(String kind, View root, Runnable refresh) {
        listsKind = kind;
        listsRoot = root;
        listsRefresh = refresh;
        listsKey = currentListsKey(kind);
    }

    private String currentListsKey(String kind) {
        if ("cameras".equals(kind)) {
            StringBuilder key = new StringBuilder();
            for (Cameras.Camera camera : KioskConfig.camerasOf(this)) {
                key.append(camera.name).append('\n').append(camera.url).append('\n')
                        .append(camera.full).append('\n');
            }
            for (Cameras.Group group : KioskConfig.cameraGroupsOf(this)) {
                key.append(group.name).append('\t').append(group.cameras).append('\n');
            }
            return key.toString();
        }
        if ("integrations".equals(kind)) {
            return IntegrationRunner.panelListKey(KioskRuntimeState.integrations());
        }
        if ("fleet".equals(kind)) {
            return FleetServer.fleetListKey(this);
        }
        org.json.JSONObject keys = Sensors.listKeys(KioskRuntimeState.sensors(),
                Automations.statusJson(KioskConfig.automationsOf(this)));
        return "home".equals(kind)
                ? keys.optString("sensors_home") + keys.optString("automations_home")
                        + IntegrationRunner.panelListKey(KioskRuntimeState.integrations())
                : keys.optString(kind + "_page");
    }

    private boolean checkLists() {
        View root = listsRoot;
        if (root == null || !root.isAttachedToWindow()) {
            return false;
        }
        repaintAutomationSwitches();
        String now = currentListsKey(listsKind);
        if (now.equals(listsKey) || getCurrentFocus() instanceof EditText) {
            return true;
        }
        listsKey = now;
        listsRefresh.run();
        return true;
    }

    private void repaintAutomationSwitches() {
        if (automationSwitches.isEmpty()) {
            return;
        }
        java.util.Map<String, Boolean> stored = new java.util.HashMap<>();
        for (Automations.Rule rule : KioskConfig.automationsOf(this)) {
            stored.put(rule.id, rule.enabled);
        }
        for (java.util.Map.Entry<String, java.util.List<CompoundButton>> entry
                : automationSwitches.entrySet()) {
            Boolean on = stored.get(entry.getKey());
            if (on == null) {
                continue;
            }
            for (CompoundButton toggle : entry.getValue()) {
                if (toggle.isAttachedToWindow() && toggle.isChecked() != on) {
                    syncingLiveControls = true;
                    try {
                        toggle.setChecked(on);
                    } finally {
                        syncingLiveControls = false;
                    }
                }
            }
        }
    }

    private final java.util.Map<String, java.util.List<CompoundButton>> sensorSwitches =
            new java.util.HashMap<>();

    private TextView sensorCountView;

    private boolean repaintSensors() {
        if (sensorReadouts.isEmpty()) {
            return false;
        }
        // A detached row is left alone but not forgotten: on the wide settings page only the open
        // section's body is in the window.
        boolean alive = false;
        org.json.JSONObject block = KioskRuntimeState.sensors();
        for (java.util.Map.Entry<String, java.util.List<TextView>> entry : sensorReadouts.entrySet()) {
            org.json.JSONObject one = block.optJSONObject(entry.getKey());
            String text = one == null ? "" : one.optString("reading", "");
            for (TextView reading : entry.getValue()) {
                if (!reading.isAttachedToWindow()) {
                    continue;
                }
                alive = true;
                if (!text.contentEquals(reading.getText())) {
                    reading.setText(text);
                }
            }
            // Against what is stored, not the block, which follows a flip on this page by a tick or
            // two: the switch would snap back and forth.
            Sensors.Def stored_def = Sensors.byId(entry.getKey());
            boolean stored = stored_def != null && Sensors.enabled(this, stored_def);
            paintSensorActions(entry.getKey(), stored);
            java.util.List<CompoundButton> toggles = sensorSwitches.get(entry.getKey());
            for (CompoundButton toggle : toggles == null ? java.util.Collections.<CompoundButton>emptyList() : toggles) {
                if (toggle.isAttachedToWindow() && toggle.isChecked() != stored) {
                    syncingLiveControls = true;
                    try {
                        toggle.setChecked(stored);
                    } finally {
                        syncingLiveControls = false;
                    }
                }
            }
        }
        if (sensorCountView != null && sensorCountView.isAttachedToWindow()) {
            String count = sensorsSummary();
            if (!count.contentEquals(sensorCountView.getText())) {
                sensorCountView.setText(count);
            }
        }
        repaintBeaconLines();
        return alive;
    }

    private LinearLayout beaconList;
    private final java.util.Map<String, TextView> beaconLines = new java.util.HashMap<>();
    private String beaconListKey = "";

    private void repaintBeaconLines() {
        LinearLayout list = beaconList;
        if (list == null) {
            return;
        }
        if (!list.isAttachedToWindow()) {
            beaconList = null;
            beaconLines.clear();
            return;
        }
        Beacons beacons = KioskService.beaconsOf(this);
        java.util.Map<String, String> lines = beacons == null
                ? java.util.Collections.<String, String>emptyMap() : beacons.lines();
        for (java.util.Map.Entry<String, TextView> entry : beaconLines.entrySet()) {
            String line = lines.get(entry.getKey());
            TextView view = entry.getValue();
            if (line != null && !line.contentEquals(view.getText())) {
                view.setText(line);
            }
        }
        if (!Beacons.listKey(lines.keySet()).equals(beaconListKey)
                && !(getCurrentFocus() instanceof EditText) && currentScreen != null) {
            beaconList = null;
            redrawInPlace(currentScreen);
        }
    }

    private static final int REQUEST_SENSOR_PERMISSION = 22;
    private static final int REQUEST_SCAN_CAMERA = 23;
    private String permissionAskedFor;

    private static int sensorGlyph(String glyph) {
        switch (glyph) {
            case "proximity": return R.drawable.ic_sensor_proximity;
            case "light": return R.drawable.ic_sensor_light;
            case "movement": return R.drawable.ic_sensor_movement;
            case "bluetooth": return R.drawable.ic_sensor_bluetooth;
            case "nfc": return R.drawable.ic_sensor_nfc;
            case "audio": return R.drawable.ic_sensor_audio;
            case "camera": return R.drawable.ic_sensor_camera;
            case "microphone": return R.drawable.ic_sensor_microphone;
            case "pressure": return R.drawable.ic_sensor_pressure;
            case "temperature": return R.drawable.ic_sensor_temperature;
            case "humidity": return R.drawable.ic_sensor_humidity;
            case "display": return R.drawable.ic_sensor_display;
            case "ambient": return R.drawable.ic_sensor_screensaver;
            case "integrations": return R.drawable.ic_integrations;
            case "speaker": return R.drawable.ic_sensor_audio;
            case "battery": return R.drawable.ic_sensor_battery;
            case "power": return R.drawable.ic_sensor_power;
            case "network": return R.drawable.ic_sensor_network;
            case "memory": return R.drawable.ic_sensor_memory;
            case "processor": return R.drawable.ic_sensor_processor;
            case "tag": return R.drawable.ic_sensor_tag;
            case "cameras": return R.drawable.ic_cameras;
            default: return R.drawable.ic_sensor_bolt;
        }
    }

    private LinearLayout glyphRow(KioskTheme theme, int glyph, String head, String sub,
            View trailing, Runnable onOpen, boolean dim) {
        return glyphRow(theme, glyph, head, sub, trailing, onOpen, dim, true);
    }

    private LinearLayout glyphRow(KioskTheme theme, int glyph, String head, String sub,
            View trailing, Runnable onOpen, boolean dim, boolean chevron) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(sub == null || sub.isEmpty() ? 56 : 72));
        ImageView icon = new ImageView(this);
        icon.setImageResource(glyph);
        icon.setImageTintList(ColorStateList.valueOf(theme.subtext));
        LinearLayout.LayoutParams iconParams = new LinearLayout.LayoutParams(dp(24), dp(24));
        iconParams.rightMargin = dp(16);
        row.addView(icon, iconParams);
        LinearLayout words = new LinearLayout(this);
        words.setOrientation(LinearLayout.VERTICAL);
        TextView name = new FlushText(this);
        name.setText(head);
        name.setTextColor(theme.text);
        name.setTextSize(16);
        name.setSingleLine(true);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        words.addView(name, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        TextView reading = new FlushText(this);
        reading.setText(sub);
        reading.setTextColor(theme.subtext);
        reading.setTextSize(14);
        reading.setSingleLine(true);
        reading.setEllipsize(android.text.TextUtils.TruncateAt.END);
        reading.setVisibility(sub == null || sub.isEmpty() ? View.GONE : View.VISIBLE);
        words.addView(reading, matchWrapClose());
        words.setTag(reading);
        if (onOpen != null) {
            words.setBackground(theme.ripple(new android.graphics.drawable.ColorDrawable(
                    Color.TRANSPARENT), new android.graphics.drawable.ColorDrawable(Color.WHITE),
                    theme.text));
            words.setOnClickListener(view -> onOpen.run());
            words.setMinimumHeight(dp(56));
            words.setGravity(Gravity.CENTER_VERTICAL);
        }
        row.addView(words, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (onOpen != null && chevron) {
            ImageView arrow = new ImageView(this);
            arrow.setImageResource(R.drawable.ic_chevron_right);
            arrow.setImageTintList(ColorStateList.valueOf(theme.subtext));
            LinearLayout.LayoutParams chevronParams = new LinearLayout.LayoutParams(dp(24), dp(24));
            chevronParams.leftMargin = dp(8);
            row.addView(arrow, chevronParams);
            if (trailing != null) {
                View divider = new View(this);
                divider.setBackgroundColor(theme.outlineVariant);
                LinearLayout.LayoutParams dividerParams = new LinearLayout.LayoutParams(dp(1), dp(32));
                dividerParams.leftMargin = dp(12);
                dividerParams.rightMargin = dp(4);
                row.addView(divider, dividerParams);
            }
        }
        if (trailing != null) {
            row.addView(trailing, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        if (dim) {
            row.setAlpha(0.55f);
        }
        return row;
    }

    private static TextView readingOf(LinearLayout row) {
        return (TextView) row.getChildAt(1).getTag();
    }

    private LinearLayout sensorRow(KioskTheme theme, Sensors.Def def, org.json.JSONObject one,
            View trailing, Runnable onOpen) {
        return sensorRow(theme, def, one, trailing, onOpen, true);
    }

    private LinearLayout sensorRow(KioskTheme theme, Sensors.Def def, org.json.JSONObject one,
            View trailing, Runnable onOpen, boolean chevron) {
        LinearLayout row = glyphRow(theme, sensorGlyph(def.glyph), def.name,
                one.optString("reading", ""), trailing, onOpen, !one.optBoolean("available"),
                chevron);
        viewsOf(sensorReadouts, def.id).add(readingOf(row));
        return row;
    }

    private CompoundButton sensorSwitch(KioskTheme theme, Sensors.Def def,
            org.json.JSONObject one) {
        return sensorSwitch(theme, def, one, null);
    }

    private CompoundButton sensorSwitch(KioskTheme theme, Sensors.Def def,
            org.json.JSONObject one, Runnable after) {
        CompoundButton toggle = themedSwitch(theme, "", Sensors.enabled(this, def));
        toggle.setContentDescription(def.name);
        toggle.setOnCheckedChangeListener((button, checked) -> {
            if (syncingLiveControls) {
                return;
            }
            KioskConfig.edit(this).sensorEnabled(def.id, checked).apply();
            KioskService.refreshSensorsSoon(this);
            paintSensorActions(def.id, checked);
            if (def == Sensors.NFC) {
                applyNfcReader();
            }
            if (after != null) {
                after.run();
            }
        });
        viewsOf(sensorSwitches, def.id).add(toggle);
        return toggle;
    }

    private CompoundButton automationSwitch(KioskTheme theme, Automations.Rule rule) {
        return automationSwitch(theme, rule, null);
    }

    private CompoundButton automationSwitch(KioskTheme theme, Automations.Rule rule,
            Runnable after) {
        CompoundButton toggle = themedSwitch(theme, "", rule.enabled);
        toggle.setContentDescription(rule.name);
        viewsOf(automationSwitches, rule.id).add(toggle);
        toggle.setOnCheckedChangeListener((button, checked) -> {
            if (syncingLiveControls) {
                return;
            }
            synchronized (Automations.STORE) {
                java.util.List<Automations.Rule> fresh = KioskConfig.automationsOf(this);
                Automations.Rule stored = Automations.find(fresh, rule.id);
                if (stored != null) {
                    stored.enabled = checked;
                    KioskConfig.storeAutomations(this, fresh);
                }
            }
            KioskService.refreshSensorsSoon(this);
            if (after != null) {
                after.run();
            }
        });
        return toggle;
    }

    /** Posted, so the switch has finished its own change. */
    private void redrawSettingsSoon() {
        mainHandler.post(() -> {
            Runnable screen = currentScreen;
            if (screen != null && configurationVisible) {
                redrawInPlace(screen);
            }
        });
    }

    private void redrawThisScreen() {
        Runnable screen = currentScreen;
        redrawInPlace(screen != null ? screen : () -> showConfiguration(KioskConfig.load(this)));
    }

    private static <V> java.util.List<V> viewsOf(java.util.Map<String, java.util.List<V>> map,
            String id) {
        java.util.List<V> list = map.get(id);
        if (list == null) {
            list = new java.util.ArrayList<>();
            map.put(id, list);
        }
        return list;
    }

    private LinearLayout automationRow(KioskTheme theme, Automations.Rule rule, View trailing,
            Runnable onOpen, boolean chevron) {
        LinearLayout row = glyphRow(theme, R.drawable.ic_automations,
                rule.name, Automations.sentence(rule, Sensors.names(this)), trailing, onOpen,
                false, chevron);
        boolean stops = false;
        for (String sensor : rule.sensors()) {
            stops |= KioskService.stopsWhileAsleep(this, sensor);
        }
        if (stops) {
            TextView sentence = readingOf(row);
            android.graphics.drawable.Drawable mark =
                    getDrawable(R.drawable.ic_asleep_disabled).mutate();
            mark.setTint(theme.warn);
            mark.setBounds(0, 0, dp(16), dp(16));
            sentence.setCompoundDrawablesRelative(mark, null, null, null);
            sentence.setCompoundDrawablePadding(dp(8));
            sentence.setContentDescription("Not running while the display is off. "
                    + sentence.getText());
        }
        return row;
    }

    private Runnable pageBack;

    private Runnable pendingBack;

    private LinearLayout subPage(String title, Runnable back) {
        return subPage(title, null, back);
    }

    private LinearLayout subPage(String title, String subtitle, Runnable back) {
        destroyWebView();
        setDashboardFullscreen(true);
        configurationVisible = true;
        recorderVisible = false;
        wizardVisible = false;
        publishOperatorScreenState();
        applyKioskPolicy();
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        enterImmersiveMode();
        KioskTheme theme = currentTheme();
        LinearLayout page = pageColumn(theme);
        page.addView(pageHeading(theme, title, subtitle, back), matchWrap());
        return page;
    }

    private void showSettings() {
        showConfiguration(KioskConfig.load(this));
    }

    private String dashboardDraft;
    private String dashboardDraftBase;

    private void draftDashboard(String shows) {
        String stored = KioskConfig.dashboardShowsOf(this);
        if (dashboardDraftBase == null) {
            dashboardDraftBase = stored;
        }
        dashboardDraft = shows.equals(stored) ? null : shows;
        if (dashboardDraft == null) {
            dashboardDraftBase = null;
        }
    }

    private boolean dashboardPending() {
        return dashboardDraft != null;
    }

    private void dropDashboardDraft() {
        dashboardDraft = null;
        dashboardDraftBase = null;
    }

    private String saveDashboardChoice(String typedUrl) {
        KioskService service = KioskService.liveService();
        if (service == null) {
            return "the service is not running";
        }
        String stored = KioskConfig.dashboardShowsOf(this);
        if (dashboardDraftBase != null && !dashboardDraftBase.equals(stored)) {
            dropDashboardDraft();
            return "the dashboard was changed elsewhere while this page was open. The dashboard now shows "
                    + KioskCommandDispatcher.wordOf(KioskCommandDispatcher.DASHBOARD_WORDS, stored);
        }
        String key = dashboardDraft != null ? dashboardDraft : stored;
        if (KioskCommandDispatcher.DASHBOARD_PAGE.equals(key) && typedUrl != null) {
            String url = normalizeUrl(typedUrl);
            if (!url.equals(KioskConfig.load(this).dashboardUrl)) {
                String problem = url.isEmpty() ? null
                        : KioskCommandDispatcher.validateDashboardUrl(url);
                if (problem != null) {
                    return problem;
                }
                service.setDashboardUrl(url);
            }
        }
        if (!key.equals(stored)) {
            String refused = service.setDashboardShows(key);
            if (KioskCommandDispatcher.NO_APP_CHOSEN.equals(refused)) {
                return "choose the app first, under App";
            }
            if (KioskCommandDispatcher.NO_CAMERA_CHOSEN.equals(refused)) {
                return "choose the cameras first, under Cameras";
            }
            if (refused != null) {
                return refused;
            }
        }
        dropDashboardDraft();
        return null;
    }

    private String selectedSensor = "";

    private void showSensorsPage() {
        currentScreen = this::showSensorsPage;
        LinearLayout page = subPage("Sensors", this::showSettings);
        KioskTheme theme = currentTheme();
        boolean wide = widthClass() == 2;
        sensorReadouts.clear();
        sensorSwitches.clear();
        sensorActions.clear();
        automationSwitches.clear();
        org.json.JSONObject block = KioskRuntimeState.sensors();
        Sensors.Def chosen = null;
        if (wide) {
            for (Sensors.Def def : Sensors.ALL) {
                org.json.JSONObject one = block.optJSONObject(def.id);
                if (one == null) {
                    continue;
                }
                if (def.id.equals(selectedSensor)) {
                    chosen = def;
                    break;
                }
                if (chosen == null && one.optBoolean("available")) {
                    chosen = def;
                }
            }
        }
        LinearLayout list = wide ? navPanel(theme) : card(theme, null);
        TextView count = new FlushText(this);
        count.setText(sensorsSummary());
        sensorCountView = count;
        list.addView(listHead(theme, "Sensors", count), listHeadParams(wide));
        java.util.List<LinearLayout> absent = new java.util.ArrayList<>();
        final boolean[] firstRow = {true};
        java.util.function.Consumer<LinearLayout> addRow = row -> {
            if (wide) {
                addMenuRow(list, theme, row, firstRow[0],
                        Boolean.TRUE.equals(row.getTag(R.id.menu_chosen)),
                        (Runnable) row.getTag(R.id.menu_open));
            } else {
                addListRow(list, theme, row, firstRow[0]);
            }
            firstRow[0] = false;
        };
        for (Sensors.Def def : Sensors.ALL) {
            org.json.JSONObject one = block.optJSONObject(def.id);
            if (one == null) {
                continue;
            }
            Runnable open = wide ? () -> {
                selectedSensor = def.id;
                hideKeyboardIfShown();
                redrawInPlace(this::showSensorsPage);
            } : def.page ? () -> showSensorPage(def) : null;
            LinearLayout row;
            boolean here = true;
            if (!one.optBoolean("available")) {
                CompoundButton off = themedSwitch(theme, "", false);
                off.setEnabled(false);
                row = sensorRow(theme, def, one, off, open, !wide);
                here = false;
            } else if (def.kind == Sensors.Kind.PERMISSION && !permittedNow(def)) {
                Button allow = secondaryButton(theme, "Allow");
                allow.setOnClickListener(view -> requestSensorPermission(def));
                row = sensorRow(theme, def, one, allow, open, !wide);
            } else {
                row = sensorRow(theme, def, one, sensorSwitch(theme, def, one), open, !wide);
            }
            if (wide) {
                row.setTag(R.id.menu_chosen, def == chosen);
                row.setTag(R.id.menu_open, open);
            }
            if (here) {
                addRow.accept(row);
            } else {
                absent.add(row);
            }
        }
        for (LinearLayout row : absent) {
            addRow.accept(row);
        }
        LinearLayout.LayoutParams params = matchWrap();
        params.topMargin = dp(16);
        if (wide) {
            LinearLayout detail = new LinearLayout(this);
            detail.setOrientation(LinearLayout.VERTICAL);
            if (chosen != null) {
                boolean first = true;
                for (View one : sensorCards(theme, chosen, block.optJSONObject(chosen.id), true)) {
                    LinearLayout.LayoutParams cardParams = matchWrap();
                    cardParams.topMargin = first ? 0 : dp(16);
                    first = false;
                    detail.addView(one, cardParams);
                }
            }
            page.addView(listDetailPair(list, detail, chosen == null ? "" : chosen.id), params);
        } else {
            page.addView(paneOf(list), params);
        }
        setContentView(scrollPage(theme, page));
        watchLists("sensors", page, () -> redrawInPlace(this::showSensorsPage));
    }

    /**
     * Some devices stop every sensor once the display is asleep, and a rule on one cannot wake the
     * panel.
     */
    private LinearLayout asleepCard(KioskTheme theme, Sensors.Def def, org.json.JSONObject one) {
        String asleep = one.optString("asleep", "");
        boolean silent = "silent".equals(asleep);
        boolean reports = "reports".equals(asleep);
        LinearLayout card = card(theme, "While the display is off");
        if (KioskService.chooseDisplayOff(this).method != DisplayOffPolicy.Method.SLEEP) {
            card.addView(glyphRow(theme, R.drawable.ic_asleep_active, "Running", "", null, null,
                    false), matchWrapClose());
            return card;
        }
        card.addView(glyphRow(theme, silent ? R.drawable.ic_asleep_disabled
                : reports ? R.drawable.ic_asleep_active : R.drawable.ic_asleep_untested,
                silent ? "Not running" : reports ? "Running" : "Not tested", "", null, null,
                false), matchWrapClose());
        Button test = tonalButton(theme, "Test");
        viewsOf(sensorActions, def.id).add(test);
        paintSensorActions(def.id, Sensors.enabled(this, def));
        test.setOnClickListener(view -> {
            final Runnable screen = currentScreen;
            Runnable back = () -> {
                if (screen != null) {
                    screen.run();
                }
            };
            showConfirm("Test with the display off", "The display goes off for 20 seconds. Five "
                    + "seconds after the screen goes dark, " + asleepAction(def) + ". The display comes"
                    + " back on automatically and shows the result.", "Start", false, () -> {
                        KioskService service = KioskService.liveService();
                        String problem = service == null ? "the service is not running"
                                : service.sleepTest(def.id);
                        if (problem != null) {
                            showNotice("Not done", capital(problem) + ".", back);
                            return;
                        }
                        back.run();
                    }, back);
        });
        card.addView(buttonRow(test), tightParams());
        return card;
    }

    /**
     * The test counts only a reading that changed, since some drivers repeat the last value when
     * asked.
     */
    private static String asleepAction(Sensors.Def def) {
        if (def == Sensors.PROXIMITY) {
            return "hold your hand over the proximity sensor and take the hand away again";
        }
        if (def == Sensors.LIGHT) {
            return "cover the light sensor with your hand, or switch a lamp on or off";
        }
        if (def == Sensors.MOVEMENT) {
            return "tap or move the panel";
        }
        if (def == Sensors.TEMPERATURE || def == Sensors.HUMIDITY) {
            return "breathe on the sensor";
        }
        if (def == Sensors.PRESSURE) {
            return "carry the panel up or down a floor, or leave the panel still: air pressure"
                    + " changes over time anyway";
        }
        return "change what the sensor measures";
    }

    private LinearLayout calibrationCard(KioskTheme theme, Sensors.Def def,
            org.json.JSONObject one, Runnable procedure) {
        boolean calibrated = one.optBoolean("calibrated");
        LinearLayout calibration = card(theme, "Calibration");
        calibration.addView(glyphRow(theme, R.drawable.ic_sensor_tune,
                calibrated ? "Calibrated" : "Not calibrated", "", null, null, false),
                matchWrapClose());
        Button calibrate = tonalButton(theme, "Calibrate");
        calibrate.setOnClickListener(view -> procedure.run());
        viewsOf(sensorActions, def.id).add(calibrate);
        paintSensorActions(def.id, Sensors.enabled(this, def));
        calibration.addView(buttonRow(calibrate), tightParams());
        return calibration;
    }

    private LinearLayout.LayoutParams tightParams() {
        LinearLayout.LayoutParams params = matchWrap();
        params.topMargin = 0;
        return params;
    }

    private void showNotice(String title, String message, Runnable back) {
        showNotice(title, message, back, back);
    }

    private void showNotice(String title, String message, Runnable onOk, Runnable back) {
        KioskTheme theme = currentTheme();
        enterImmersiveMode();
        LinearLayout page = pageColumn(theme);
        page.addView(pageHeading(theme, title, ""), matchWrap());
        pendingBack = back;
        LinearLayout box = card(theme, null);
        TextView text = new FlushText(this);
        text.setTextColor(theme.text);
        text.setTextSize(16);
        text.setText(message);
        box.addView(text, matchWrapClose());
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.addView(box, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        page.addView(column, singlePanelParams());
        Button ok = tonalButton(theme, "OK");
        ok.setOnClickListener(view -> onOk.run());
        column.addView(buttonRow(ok), matchWrap());
        setContentView(scrollPage(theme, page));
        currentScreen = () -> showNotice(title, message, onOk, back);
    }

    private static String capital(String text) {
        return text.isEmpty() ? text : Character.toUpperCase(text.charAt(0)) + text.substring(1);
    }

    private final java.util.Map<String, TextView> calibratedBeaconNames =
            new java.util.HashMap<>();

    private LinearLayout beaconCalibrationCard(KioskTheme theme, Sensors.Def def,
            Beacons beacons) {
        calibratedBeaconNames.clear();
        LinearLayout calibration = card(theme, "Calibration");
        java.util.List<String> ids = beacons == null
                ? java.util.Collections.<String>emptyList() : beacons.calibratedIds();
        if (ids.isEmpty()) {
            calibration.addView(glyphRow(theme, R.drawable.ic_sensor_tune, "Not calibrated", "",
                    null, null, false), matchWrapClose());
        }
        NamedList names = KioskConfig.beaconNames(this);
        for (String id : ids) {
            String name = names.name(id);
            String shown = name.isEmpty() ? id : name;
            LinearLayout row = glyphRow(theme, R.drawable.ic_sensor_tune, shown,
                    "Calibrated at " + beacons.calibratedSteps(id), null, null, false);
            calibratedBeaconNames.put(id,
                    (TextView) ((LinearLayout) row.getChildAt(1)).getChildAt(0));
            calibration.addView(row, matchWrapClose());
        }
        Button near = tonalButton(theme, "At 1 m");
        near.setOnClickListener(view -> calibrateBeacons("near"));
        Button far = tonalButton(theme, "At 3 m");
        far.setOnClickListener(view -> calibrateBeacons("far"));
        viewsOf(sensorActions, def.id).add(near);
        viewsOf(sensorActions, def.id).add(far);
        paintSensorActions(def.id, Sensors.enabled(this, def));
        calibration.addView(pairedButtonRow(near, far), tightParams());
        return calibration;
    }

    private void calibrateBeacons(String step) {
        final Runnable screen = currentScreen;
        Runnable back = () -> {
            if (screen != null) {
                screen.run();
            }
        };
        String metres = step.equals("near") ? "1 m" : "3 m";
        showConfirm("Place a beacon " + metres + " away", "Place one beacon " + metres
                + " from the panel, with nothing in between, then tap Start and keep the beacon "
                + "still for 10 seconds. The strongest beacon in reach is the one calibrated.",
                "Start", false, () -> {
                    Beacons beacons = KioskService.beaconsOf(this);
                    if (beacons != null) {
                        beacons.listenClosely(Beacons.READY_WAIT_MS + Beacons.CALIBRATION_MS
                                + 2_000);
                    }
                    showBeaconCountdown(step, new long[] {0, 0}, back);
                }, back);
    }

    /**
     * The time starts once the scan really listens all the time, since Android may hold a new scan
     * back.
     */
    private void showBeaconCountdown(String step, long[] started, Runnable back) {
        KioskTheme theme = currentTheme();
        enterImmersiveMode();
        String metres = step.equals("near") ? "1 m" : "3 m";
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setGravity(android.view.Gravity.CENTER);
        page.setBackgroundColor(theme.base);
        int side = dp(gutterDp());
        page.setPadding(side, dp(24), side, dp(24));
        TextView title = new FlushText(this);
        title.setText("Keep the beacon " + metres + " away");
        title.setTextColor(theme.text);
        title.setTextSize(24);
        title.setGravity(android.view.Gravity.CENTER);
        page.addView(title, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        CountdownRing ring = new CountdownRing(this, theme.accent, theme.cardHigh, theme.text);
        ring.setKeepScreenOn(true);
        android.content.res.Configuration configuration = getResources().getConfiguration();
        int ringDp = Math.max(120, Math.min(320, Math.min(
                Math.round(Math.min(configuration.screenWidthDp,
                        configuration.screenHeightDp) * 0.45f),
                configuration.screenHeightDp - 230)));
        LinearLayout.LayoutParams ringParams = new LinearLayout.LayoutParams(dp(ringDp),
                dp(ringDp));
        ringParams.topMargin = dp(24);
        ringParams.bottomMargin = dp(24);
        page.addView(ring, ringParams);
        TextView signal = new FlushText(this);
        signal.setTextColor(theme.subtext);
        signal.setTextSize(16);
        signal.setGravity(android.view.Gravity.CENTER);
        page.addView(signal, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        Runnable stop = () -> {
            Beacons beacons = KioskService.beaconsOf(this);
            if (beacons != null) {
                beacons.listenClosely(0);
            }
            back.run();
        };
        pendingBack = stop;
        Button cancel = secondaryButton(theme, "Cancel");
        cancel.setOnClickListener(view -> stop.run());
        LinearLayout.LayoutParams cancelParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cancelParams.topMargin = dp(24);
        page.addView(cancel, cancelParams);
        long total = Beacons.CALIBRATION_MS;
        Runnable tick = new Runnable() {
            private int shown = -1;

            @Override
            public void run() {
                if (!ring.isAttachedToWindow()) {
                    return;
                }
                Beacons listening = KioskService.beaconsOf(KioskActivity.this);
                if (started[0] == 0) {
                    long now = android.os.SystemClock.elapsedRealtime();
                    if (started[1] == 0) {
                        started[1] = now;
                    }
                    String stuck = listening == null ? "the service is not running"
                            : listening.radioOff() ? "Bluetooth is off in Android"
                            : listening.locationOff() ? "Location is off in Android"
                            : !listening.sensorOn() ? "Bluetooth beacons is off"
                            : now - started[1] > Beacons.READY_WAIT_MS
                                    ? "the panel could not start listening; try again" : null;
                    if (stuck != null) {
                        if (listening != null) {
                            listening.listenClosely(0);
                        }
                        showNotice("Not done", capital(stuck) + ".", back);
                        return;
                    }
                    if (!listening.listeningAllTheTime()) {
                        ring.show(1f);
                        if (shown != -2) {
                            shown = -2;
                            ring.seconds((int) (total / 1000));
                            signal.setText("Getting ready to listen");
                        }
                        ring.postOnAnimation(this);
                        return;
                    }
                    started[0] = android.os.SystemClock.elapsedRealtime();
                    listening.listenClosely(total + 2_000);
                }
                long startedAt = started[0];
                long elapsed = android.os.SystemClock.elapsedRealtime() - startedAt;
                if (elapsed >= total) {
                    finishBeaconStep(step, startedAt, back);
                    return;
                }
                int secondsLeft = (int) Math.ceil((total - elapsed) / 1000.0);
                ring.show(1f - elapsed / (float) total);
                if (secondsLeft != shown) {
                    shown = secondsLeft;
                    ring.seconds(secondsLeft);
                    Beacons beacons = KioskService.beaconsOf(KioskActivity.this);
                    int dbm = beacons == null ? 0 : beacons.strongestSignal(startedAt);
                    signal.setText(dbm == 0 ? "Not hearing a beacon yet"
                            : "Hearing the beacon at " + dbm + " dBm");
                }
                ring.postOnAnimation(this);
            }
        };
        setContentView(scrollPage(theme, page));
        ring.post(tick);
        currentScreen = () -> showBeaconCountdown(step, started, back);
    }

    private void finishBeaconStep(String step, long startedAt, Runnable back) {
        Beacons listening = KioskService.beaconsOf(this);
        if (listening != null) {
            listening.listenClosely(0);
        }
        KioskService service = KioskService.liveService();
        Beacons.Outcome outcome = new Beacons.Outcome();
        String problem = service == null ? "the service is not running"
                : service.calibrateBeacons(step, null, startedAt, outcome);
        if (problem != null) {
            showNotice("Not done", capital(problem) + ".", back);
            return;
        }
        if (outcome.id == null) {
            back.run();
            return;
        }
        String name = KioskConfig.beaconNames(this).name(outcome.id);
        showNotice("Calibrated", "\"" + (name.isEmpty() ? outcome.id : name)
                + "\" is calibrated at " + (step.equals("near") ? "1 m" : "3 m") + "."
                + (outcome.farDropped ? " The 3 m step no longer fitted and was forgotten: "
                        + "calibrate 3 m again." : ""), back);
    }

    private String microphoneStep(String step) {
        KioskService service = KioskService.liveService();
        return service == null ? "the service is not running" : service.calibrateMicrophone(step);
    }

    private void calibrateMicrophone() {
        final Runnable screen = currentScreen;
        Runnable back = () -> {
            if (screen != null) {
                screen.run();
            }
        };
        showConfirm("Keep the room quiet", "Keep the room as quiet as possible for a few "
                + "seconds, then tap Quiet.", "Quiet", false, () -> {
                    String problem = microphoneStep("quiet");
                    if (problem != null) {
                        showNotice("Not done", capital(problem) + ".", back);
                        return;
                    }
                    showConfirm("Make a loud sound", "Make the loudest sound that should read 100: "
                            + "talk loudly or play music near the panel, and tap Loud while the sound "
                            + "goes on.", "Loud", false, () -> {
                                String done = microphoneStep("loud");
                                if (done != null) {
                                    showNotice("Not done", capital(done) + ".", back);
                                    return;
                                }
                                back.run();
                                redrawSoon();
                            }, back);
                }, back);
    }

    private String proximityStep(String step) {
        KioskService service = KioskService.liveService();
        return service == null ? "the service is not running" : service.calibrateProximity(step);
    }

    private static final long REDRAW_AFTER_TICK_MS = 2_200;

    private void redrawSoon() {
        mainHandler.postDelayed(() -> {
            Runnable screen = currentScreen;
            if (screen != null) {
                redrawInPlace(screen);
            }
        }, REDRAW_AFTER_TICK_MS);
    }

    private void calibrateProximity() {
        // Taken now: the confirm screens put themselves in currentScreen for a rotation.
        final Runnable screen = currentScreen;
        Runnable back = () -> {
            if (screen != null) {
                screen.run();
            }
        };
        showConfirm("Cover the sensor", "Hold your hand over the proximity sensor and keep the hand "
                + "there while you tap Covered.", "Covered", false,
                () -> {
                    String problem = proximityStep("covered");
                    if (problem != null) {
                        showNotice("Not done", capital(problem) + ".", back);
                        return;
                    }
                    showConfirm("Take your hand away", "With nothing in front of the sensor, "
                            + "tap Clear.", "Clear", false, () -> {
                                String done = proximityStep("clear");
                                if (done != null) {
                                    showNotice("Not done", capital(done) + ".", back);
                                    return;
                                }
                                back.run();
                                redrawSoon();
                            }, back);
                }, back);
    }

    private static void retitle(ViewGroup root, String from, String to) {
        if (from.isEmpty() || from.equals(to)) {
            return;
        }
        for (int index = 0; index < root.getChildCount(); index++) {
            View child = root.getChildAt(index);
            if (child instanceof EditText) {
                continue;
            }
            if (child instanceof TextView) {
                String text = ((TextView) child).getText().toString();
                if (text.contains(from)) {
                    ((TextView) child).setText(text.replace(from, to));
                }
            } else if (child instanceof ViewGroup) {
                retitle((ViewGroup) child, from, to);
            }
        }
    }

    private boolean permittedNow(Sensors.Def def) {
        boolean permitted = Sensors.permitted(this, def);
        if (permitted) {
            // Granted: a later refusal is judged afresh, so Allow asks Android again before it
            // sends anyone to the settings.
            android.content.SharedPreferences ui = KioskConfig.storageContext(this)
                    .getSharedPreferences(UI_PREFERENCES, MODE_PRIVATE);
            if (ui.getBoolean("permission_blocked_" + def.id, false)) {
                ui.edit().remove("permission_blocked_" + def.id).apply();
            }
        }
        return permitted;
    }

    /**
     * Once refused for good Android shows no dialog, so the next press opens this app's page in
     * Android's settings. Judged from the answer: a guess before asking would also match a dialog
     * closed with Back.
     */
    private void requestSensorPermission(Sensors.Def def) {
        android.content.SharedPreferences ui = KioskConfig.storageContext(this)
                .getSharedPreferences(UI_PREFERENCES, MODE_PRIVATE);
        if (ui.getBoolean("permission_blocked_" + def.id, false) && !permittedNow(def)) {
            Runnable screen = currentScreen;
            showNotice("Blocked in Android settings", "Android will not ask for this permission "
                    + "again. OK opens Muralis's page in Android's settings: allow the permission in "
                    + "Permissions.", () -> {
                        try {
                            startActivity(new Intent(
                                    android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                    android.net.Uri.parse("package:" + getPackageName())));
                        } catch (android.content.ActivityNotFoundException noSettings) {
                            Log.w(TAG, "No settings page to open", noSettings);
                        }
                        if (screen != null) {
                            screen.run();
                        }
                    }, screen != null ? screen : this::showSettings);
            return;
        }
        permissionAskedFor = def.id;
        try {
            requestPermissions(Sensors.permissionsFor(def), REQUEST_SENSOR_PERMISSION);
        } catch (RuntimeException refused) {
            Log.w(TAG, "Cannot ask for the permission", refused);
            Toast.makeText(this, "This device would not show the permission request.",
                    Toast.LENGTH_LONG).show();
        }
    }

    private void addOptionField(LinearLayout card, KioskTheme theme, String label, String key,
            String fallback, boolean number) {
        addOptionField(card, theme, label, key, fallback, number, false);
    }

    private void addOptionField(LinearLayout card, KioskTheme theme, String label, String key,
            String fallback, boolean number, boolean words) {
        EditText input = words ? proseInput(theme, KioskConfig.sensorOption(this, key, fallback))
                : themedInput(theme, KioskConfig.sensorOption(this, key, fallback), false);
        if (number) {
            input.setInputType(InputType.TYPE_CLASS_NUMBER);
        }
        addField(card, theme, label, input);
        TextView problem = new FlushText(this);
        problem.setTextColor(theme.bad);
        problem.setTextSize(12);
        problem.setVisibility(View.GONE);
        LinearLayout.LayoutParams problemParams = matchWrapClose();
        problemParams.leftMargin = dp(16);
        card.addView(problem, problemParams);
        Runnable store = () -> {
            String value = input.getText().toString().trim();
            if (value.isEmpty()) {
                value = fallback;
            }
            String stored = KioskConfig.sensorOption(this, key, fallback);
            if (value.equals(stored)) {
                problem.setVisibility(View.GONE);
                return;
            }
            String refusal = Sensors.checkOption(key, value);
            if (refusal != null) {
                problem.setText("Not saved: " + refusal + ".");
                problem.setVisibility(View.VISIBLE);
                input.setText(stored);
                return;
            }
            problem.setVisibility(View.GONE);
            KioskConfig.edit(this).sensorOption(key, Sensors.cleanOption(key, value)).apply();
            KioskService.refreshSensorsSoon(this);
        };
        input.setOnFocusChangeListener((view, focused) -> {
            if (!focused) {
                store.run();
            }
        });
        input.setOnEditorActionListener((view, actionId, event) -> {
            // hideKeyboard clears the focus, and the focus listener stores.
            hideKeyboard(view);
            return true;
        });
    }

    private void addOptionSwitch(LinearLayout card, KioskTheme theme, String label, String key,
            boolean fallback) {
        CompoundButton toggle = themedSwitch(theme, label,
                KioskConfig.sensorOptionOn(this, key, fallback));
        toggle.setOnCheckedChangeListener((button, checked) -> {
            KioskConfig.edit(this).sensorOption(key, Boolean.toString(checked)).apply();
            KioskService.refreshSensorsSoon(this);
        });
        card.addView(toggle, matchWrap());
    }

    private void addOptionRadios(LinearLayout card, KioskTheme theme, String label, String key,
            String fallback, String... valuesAndLabels) {
        addOptionRadios(card, theme, label, key, fallback, null, valuesAndLabels);
    }

    private void addOptionRadios(LinearLayout card, KioskTheme theme, String label, String key,
            String fallback, Runnable after, String... valuesAndLabels) {
        TextView caption = fieldCaption(theme, label);
        LinearLayout.LayoutParams captionParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        captionParams.topMargin = dp(16);
        card.addView(caption, captionParams);
        RadioGroup group = new RadioGroup(this);
        for (int index = 0; index + 1 < valuesAndLabels.length; index += 2) {
            radioChoice(theme, group, valuesAndLabels[index + 1], valuesAndLabels[index]);
        }
        checkRadioIfChanged(group, KioskConfig.sensorOption(this, key, fallback));
        group.setOnCheckedChangeListener((radios, checkedId) -> {
            View checked = radios.findViewById(checkedId);
            if (checked != null) {
                KioskConfig.edit(this).sensorOption(key, (String) checked.getTag()).apply();
                KioskService.refreshSensorsSoon(this);
                if (after != null) {
                    after.run();
                }
            }
        });
        card.addView(group, matchWrapClose());
    }

    private void showSensorPage(Sensors.Def def) {
        currentScreen = () -> showSensorPage(def);
        LinearLayout page = subPage(def.name, this::showSensorsPage);
        KioskTheme theme = currentTheme();
        org.json.JSONObject one = KioskRuntimeState.sensors().optJSONObject(def.id);
        sensorReadouts.clear();
        sensorSwitches.clear();
        sensorActions.clear();
        automationSwitches.clear();
        LinearLayout.LayoutParams gridParams = matchWrap();
        gridParams.topMargin = dp(16);
        page.addView(paneOf(cardGrid(theme, sensorCards(theme, def, one))), gridParams);
        setContentView(scrollPage(theme, page));
    }

    private java.util.List<View> sensorCards(KioskTheme theme, Sensors.Def def,
            org.json.JSONObject one) {
        return sensorCards(theme, def, one, false);
    }

    private java.util.List<View> sensorCards(KioskTheme theme, Sensors.Def def,
            org.json.JSONObject one, boolean beside) {
        if (one == null) {
            one = new org.json.JSONObject();
        }
        LinearLayout card = card(theme, null);
        String switchLabel = def == Sensors.MOVEMENT ? "Report movement"
                : def == Sensors.NFC ? "Read tags"
                : def == Sensors.BLUETOOTH ? "Listen for beacons"
                : def == Sensors.CAMERA ? "Use the camera" : def.name;
        View trailing;
        if (!one.optBoolean("available")) {
            CompoundButton off = themedSwitch(theme, "", false);
            off.setEnabled(false);
            trailing = off;
            switchLabel = def.name;
        } else if (def.kind == Sensors.Kind.PERMISSION && !permittedNow(def)) {
            Button allow = secondaryButton(theme, "Allow");
            allow.setOnClickListener(view -> requestSensorPermission(def));
            trailing = allow;
        } else {
            trailing = sensorSwitch(theme, def, one);
        }
        if (beside) {
            trailing = null;
            switchLabel = def.name;
        }
        card.addView(glyphRow(theme, sensorGlyph(def.glyph), switchLabel,
                one.optString("reading", ""), trailing, null, !one.optBoolean("available")),
                matchWrapClose());
        viewsOf(sensorReadouts, def.id).add(readingOf((LinearLayout) card.getChildAt(card.getChildCount() - 1)));
        java.util.List<View> cards = new java.util.ArrayList<>();
        cards.add(card);
        if (!one.optBoolean("available") || def.kind == Sensors.Kind.PANEL
                || (def.kind == Sensors.Kind.PERMISSION && !permittedNow(def))) {
            return cards;
        }
        if (def.androidType != 0) {
            cards.add(asleepCard(theme, def, one));
        }
        if (def == Sensors.MOVEMENT) {
            addOptionRadios(card, theme, "Sensitivity", "device_movement_sensitivity", "normal",
                    "heavy", "Low", "normal", "Normal", "light", "High");
            addOptionField(card, theme, "Still after (seconds)", "device_movement_still_seconds",
                    "5", true);
        } else if (def == Sensors.PROXIMITY) {
            cards.add(calibrationCard(theme, def, one, this::calibrateProximity));
        } else if (def == Sensors.MICROPHONE) {
            cards.add(calibrationCard(theme, def, one, this::calibrateMicrophone));
        } else if (def == Sensors.NFC) {
            LinearLayout tags = card(theme, "Tags");
            java.util.Map<String, Long> seen = KioskConfig.seenTags(this);
            if (seen.isEmpty()) {
                TextView none = new FlushText(this);
                none.setText("No tag has been held to the panel yet.");
                none.setTextColor(theme.subtext);
                none.setTextSize(14);
                tags.addView(none, matchWrap());
            }
            boolean firstTag = true;
            for (java.util.Map.Entry<String, Long> tag : seen.entrySet()) {
                addListRow(tags, theme, glyphRow(theme, R.drawable.ic_sensor_tag, tag.getKey(),
                        "Read " + android.text.format.DateUtils.getRelativeTimeSpanString(
                                tag.getValue()), null, null, false), firstTag);
                firstTag = false;
            }
            cards.add(tags);
        } else if (def == Sensors.BLUETOOTH) {
            addOptionField(card, theme, "Out of reach after (seconds)", "beacons_reach_seconds",
                    "30",
                    true);
            addOptionRadios(card, theme, "Listening", Beacons.LISTENING_KEY, "low",
                    "low", "Low, saves battery", "high", "High, listens all the time");
            LinearLayout list = card(theme, "Beacons");
            Beacons beacons = KioskService.beaconsOf(this);
            java.util.Map<String, String> heard = beacons == null
                    ? java.util.Collections.<String, String>emptyMap() : beacons.lines();
            beaconLines.clear();
            beaconList = list;
            beaconListKey = Beacons.listKey(heard.keySet());
            if (heard.isEmpty()) {
                TextView none = new FlushText(this);
                none.setText("No beacon has been heard yet.");
                none.setTextColor(theme.subtext);
                none.setTextSize(14);
                LinearLayout.LayoutParams noneParams = matchWrap();
                list.addView(none, noneParams);
            } else {
                NamedList beaconNames = KioskConfig.beaconNames(this);
                for (java.util.Map.Entry<String, String> line : heard.entrySet()) {
                    String id = line.getKey();
                    EditText name = proseInput(theme, beaconNames.name(id));
                    addField(list, theme, "Name", name, line.getValue());
                    beaconLines.put(id, (TextView) list.getChildAt(list.getChildCount() - 1));
                    TextView nameProblem = new FlushText(this);
                    nameProblem.setTextColor(theme.bad);
                    nameProblem.setTextSize(12);
                    nameProblem.setVisibility(View.GONE);
                    LinearLayout.LayoutParams nameProblemParams = matchWrapClose();
                    nameProblemParams.leftMargin = dp(16);
                    list.addView(nameProblem, nameProblemParams);
                    Runnable store = () -> {
                        String typed = name.getText().toString().trim();
                        String problem = Sensors.checkBeaconName(id, typed);
                        if (problem != null) {
                            nameProblem.setText("Not saved: " + problem + ".");
                            nameProblem.setVisibility(View.VISIBLE);
                            return;
                        }
                        nameProblem.setVisibility(View.GONE);
                        KioskConfig.beaconName(this, id, typed);
                        TextView calibrated = calibratedBeaconNames.get(id);
                        if (calibrated != null) {
                            calibrated.setText(typed.isEmpty() ? id : typed);
                        }
                        KioskService.publishTelemetrySoon(this);
                    };
                    name.setOnFocusChangeListener((view, focused) -> {
                        if (!focused) {
                            store.run();
                        }
                    });
                    name.setOnEditorActionListener((view, actionId, event) -> {
                        // hideKeyboard clears the focus, and the focus listener stores.
                        hideKeyboard(view);
                        return true;
                    });
                }
            }
            cards.add(list);
            cards.add(beaconCalibrationCard(theme, def, beacons));
        } else if (def == Sensors.CAMERA) {
            addOptionField(card, theme, "Name", "camera_name", PanelCamera.defaultName(this),
                    false, true);
            addOptionRadios(card, theme, "Lens", "camera_lens", "front",
                    "front", "Front", "back", "Back");
            java.util.List<String> sizes = new java.util.ArrayList<>();
            for (String size : PanelCamera.SIZES) {
                sizes.add(size);
                sizes.add(size.replace("x", " × "));
            }
            addOptionRadios(card, theme, "Size", "camera_size", "640x480",
                    sizes.toArray(new String[0]));
            java.util.List<String> rates = new java.util.ArrayList<>();
            for (int rate : PanelCamera.RATES) {
                rates.add(Integer.toString(rate));
                rates.add(Integer.toString(rate));
            }
            addOptionRadios(card, theme, "Frames per second", "camera_fps", "5",
                    rates.toArray(new String[0]));
            addOptionRadios(card, theme, "Orientation", "camera_orientation", "device",
                    "device", "Follow the device", "portrait", "Portrait", "landscape",
                    "Landscape");
            addOptionSwitch(card, theme, "Mirror", "camera_mirror", false);
            addOptionSwitch(card, theme, "Upside down", "camera_flip", false);
            addOptionSwitch(card, theme, "Watermark, name and time", "camera_watermark", true);
            LinearLayout motion = card(theme, "Motion");
            addOptionSwitch(motion, theme, "Detect motion", "camera_motion", true);
            addOptionRadios(motion, theme, "Sensitivity", "camera_sensitivity", "normal",
                    "low", "Low", "normal", "Normal", "high", "High");
            addOptionField(motion, theme, "Still after (seconds)", "camera_still_seconds", "30",
                    true);
            addOptionSwitch(motion, theme, "Picture to MQTT", "camera_mqtt", false);
            cards.add(motion);
            LinearLayout stream = card(theme, "Stream");
            boolean serving = KioskRuntimeState.httpAdminListening();
            String address = KioskRuntimeState.httpAdminAddress();
            for (String[] link : new String[][] {{"Live stream", "/camera/stream"},
                    {"Snapshot", "/camera/snapshot.jpg"}}) {
                LinearLayout row = glyphRow(theme, R.drawable.ic_web, link[0],
                        serving ? address + link[1] : "Needs the web admin", null, null,
                        !serving);
                TextView sub = readingOf(row);
                sub.setSingleLine(false);
                sub.setEllipsize(null);
                sub.setMaxLines(3);
                stream.addView(row, matchWrap());
            }
            cards.add(stream);
        }
        return cards;
    }

    private String selectedAutomation = "";

    private String automationPristine;

    private void showAutomationsPage() {
        showAutomationsPage(null);
    }

    private void openAutomationEditor(Automations.Rule rule) {
        automationPristine = null;
        showAutomationEditor(rule);
    }

    private void showAutomationsPage(Automations.Rule editing) {
        boolean wide = widthClass() == 2;
        if (!wide && editing != null) {
            showAutomationEditor(editing);
            return;
        }
        currentScreen = this::showAutomationsPage;
        final Runnable[] back = {this::showSettings};
        LinearLayout page = subPage("Automations", () -> back[0].run());
        automationSwitches.clear();
        KioskTheme theme = currentTheme();
        java.util.List<Automations.Rule> rules = KioskConfig.automationsOf(this);
        Automations.Rule draft = null;
        if (wide) {
            if (editing != null) {
                draft = editing;
            } else {
                Automations.Rule stored = Automations.find(rules, selectedAutomation);
                draft = stored != null ? stored.copy()
                        : rules.isEmpty() ? new Automations.Rule() : rules.get(0).copy();
                automationPristine = null;
            }
            selectedAutomation = draft.id;
        }
        final Automations.Rule editingNow = draft;
        final Runnable[] again = new Runnable[1];
        final Runnable[] collectEditor = new Runnable[1];
        java.util.function.Consumer<Runnable> leaveTo = go -> {
            if (collectEditor[0] == null) {
                go.run();
            } else {
                leaveAutomationEditor(collectEditor[0], editingNow, go, again[0]);
            }
        };
        LinearLayout list = wide ? navPanel(theme) : card(theme, null);
        TextView count = new FlushText(this);
        count.setText(automationsSummary());
        list.addView(listHead(theme, "Automations", count), listHeadParams(wide));
        String readyMade = HttpAdminServer.readyMadeSummary(this);
        if (readyMade != null) {
            Runnable openAlerts = () -> leaveTo.accept(() -> {
                fleetOpenPage = "";
                fleetTab = "alerts";
                showFleetPage();
            });
            LinearLayout alertsRow = glyphRow(theme, R.drawable.ic_fleet,
                    HttpAdminServer.ALERTS_READY, readyMade, null, openAlerts, false, !wide);
            if (wide) {
                addMenuRow(list, theme, alertsRow, true, false, openAlerts);
            } else {
                addListRow(list, theme, alertsRow, true);
            }
        }
        if (rules.isEmpty()) {
            TextView none = new FlushText(this);
            none.setText("No automations yet.");
            none.setTextColor(theme.subtext);
            none.setTextSize(14);
            if (wide) {
                none.setPadding(dp(12), dp(12), dp(12), dp(12));
            }
            list.addView(none, matchWrap());
        }
        for (Automations.Rule rule : rules) {
            CompoundButton toggle = automationSwitch(theme, rule);
            Runnable open = wide ? () -> {
                if (rule.id.equals(editingNow.id)) {
                    return;
                }
                leaveTo.accept(() -> {
                    selectedAutomation = rule.id;
                    hideKeyboardIfShown();
                    redrawInPlace(() -> showAutomationsPage(null));
                });
            } : () -> openAutomationEditor(rule);
            LinearLayout row = automationRow(theme, rule, toggle, open, !wide);
            boolean first = rule == rules.get(0) && readyMade == null;
            if (wide) {
                addMenuRow(list, theme, row, first, rule.id.equals(draft.id), open);
            } else {
                addListRow(list, theme, row, first);
            }
        }
        Button add = withPlus(tonalButton(theme, "Add an automation"));
        if (wide) {
            add.setOnClickListener(view -> leaveTo.accept(() -> {
                hideKeyboardIfShown();
                automationPristine = null;
                redrawInPlace(() -> showAutomationsPage(new Automations.Rule()));
            }));
            LinearLayout addRow = buttonRow(add);
            addRow.setPadding(dp(12), dp(8), dp(12), dp(4));
            list.addView(addRow, matchWrap());
        } else {
            add.setOnClickListener(view -> openAutomationEditor(new Automations.Rule()));
            list.addView(buttonRow(add), matchWrap());
        }
        LinearLayout.LayoutParams params = matchWrap();
        params.topMargin = dp(16);
        if (wide) {
            LinearLayout detail = new LinearLayout(this);
            detail.setOrientation(LinearLayout.VERTICAL);
            Runnable collect = automationEditor(detail, theme, editingNow, true,
                    () -> showAutomationsPage(null), () -> again[0].run());
            collectEditor[0] = collect;
            again[0] = () -> {
                collect.run();
                showAutomationsPage(editingNow);
            };
            back[0] = () -> leaveTo.accept(this::showSettings);
            currentScreen = again[0];
            page.addView(listDetailPair(list, detail, editingNow.id), params);
            setContentView(scrollPage(theme, page));
            watchLists("automations", page, () -> redrawInPlace(() -> {
                collect.run();
                showAutomationsPage(automationEdited(editingNow) ? editingNow : null);
            }));
            return;
        } else {
            page.addView(paneOf(list), params);
        }
        setContentView(scrollPage(theme, page));
        watchLists("automations", page, () -> redrawInPlace(() -> showAutomationsPage(null)));
    }

    private void showAutomationEditor(Automations.Rule original) {
        if (widthClass() == 2) {
            showAutomationsPage(original);
            return;
        }
        final Automations.Rule draft = original.copy();
        currentScreen = () -> showAutomationEditor(draft);
        boolean fresh = draft.id.isEmpty();
        final Runnable[] again = new Runnable[1];
        final Runnable[] collectEditor = new Runnable[1];
        LinearLayout page = subPage(fresh ? "New automation" : "Edit automation",
                () -> leaveAutomationEditor(collectEditor[0], draft, this::showAutomationsPage,
                        again[0]));
        KioskTheme theme = currentTheme();
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        Runnable collect = automationEditor(body, theme, draft, false,
                this::showAutomationsPage, () -> again[0].run());
        collectEditor[0] = collect;
        again[0] = () -> {
            collect.run();
            showAutomationEditor(draft);
        };
        currentScreen = again[0];
        page.addView(paneOf(body), matchWrap());
        setContentView(scrollPage(theme, page));
    }

    private boolean automationEdited(Automations.Rule draft) {
        return automationPristine != null && !automationPristine.equals(
                Automations.store(java.util.Collections.singletonList(draft)));
    }

    private void leaveAutomationEditor(Runnable collect, Automations.Rule draft, Runnable go,
            Runnable stay) {
        collect.run();
        if (!automationEdited(draft)) {
            go.run();
            return;
        }
        hideKeyboardIfShown();
        showConfirm("Discard your changes?",
                draft.id.isEmpty() ? "The automation has not been saved, so nothing will be kept."
                        : "The changes you made will not be kept.",
                "Discard", true, go, stay);
    }

    private final class AutomationEditorData {
        final KioskTheme theme;
        final org.json.JSONObject block = KioskRuntimeState.sensors();
        final java.util.List<String> cameraNames = new java.util.ArrayList<>();
        final java.util.List<String> groupNames = new java.util.ArrayList<>();
        final boolean anyCamera;
        final boolean alertChannel = KioskConfig.alertsOf(KioskActivity.this).anyChannel()
                && FleetServer.proStatus(KioskActivity.this).pro;
        final java.util.Map<String, String> values = IntegrationRunner.sensorNames(
                KioskRuntimeState.integrations());
        final java.util.Set<String> tagsRead = KioskConfig.seenTags(KioskActivity.this).keySet();
        final java.util.Map<String, String> beacons = Beacons.choices(KioskActivity.this);
        final java.util.List<Runnable> collects = new java.util.ArrayList<>();
        final java.util.function.Consumer<String> change;

        AutomationEditorData(KioskTheme theme, java.util.function.Consumer<String> change) {
            this.theme = theme;
            this.change = change;
            for (Cameras.Camera camera : KioskConfig.camerasOf(KioskActivity.this)) {
                cameraNames.add(camera.name);
            }
            for (Cameras.Group group : KioskConfig.cameraGroupsOf(KioskActivity.this)) {
                groupNames.add(group.name);
            }
            anyCamera = !cameraNames.isEmpty() || !groupNames.isEmpty();
        }
    }

    private Runnable automationEditor(LinearLayout into, KioskTheme theme,
            final Automations.Rule draft, boolean stacked, Runnable done, Runnable reopen) {
        // Callers keep the returned reader across changes of shape, which rebuild the editor's
        // views in place: it always reads the boxes on screen.
        final Runnable[] live = new Runnable[1];
        live[0] = buildAutomationEditor(into, theme, draft, stacked, done, reopen, live);
        return () -> live[0].run();
    }

    private Runnable buildAutomationEditor(LinearLayout into, KioskTheme theme,
            final Automations.Rule draft, boolean stacked, Runnable done, Runnable reopen,
            final Runnable[] live) {
        boolean fresh = draft.id.isEmpty();
        Automations.firstWhen(draft);
        for (Automations.When when : draft.whens) {
            Automations.firstStep(when);
        }
        final Runnable[] collectAll = new Runnable[1];
        // No transition: every view is new, so one would fade the editor out and back. The rebuild
        // waits so the tapped button's ripple can end.
        AutomationEditorData data = new AutomationEditorData(theme, op -> {
            hideKeyboardIfShown();
            collectAll[0].run();
            Automations.applyOp(draft, op);
            into.postDelayed(() -> {
                if (!into.isAttachedToWindow()) {
                    return;
                }
                into.removeAllViews();
                live[0] = buildAutomationEditor(into, theme, draft, stacked, done, reopen, live);
            }, 100);
        });

        LinearLayout nameCard = card(theme, null);
        EditText nameInput = themedInput(theme, draft.name, false);
        nameInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        addField(nameCard, theme, "Name", nameInput);

        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.addView(nameCard, navRowParams());
        int whenCount = draft.whens.size();
        int steps = Automations.stepCount(draft);
        for (int index = 0; index < whenCount; index++) {
            LinearLayout.LayoutParams whenParams = matchWrap();
            if (index > 0) {
                column.addView(orWord(theme), orParams());
                whenParams.topMargin = 0;
            }
            column.addView(whenCard(data, draft, index, steps), whenParams);
        }
        if (whenCount < Automations.MAX_WHENS && steps < Automations.MAX_STEPS) {
            LinearLayout more = new LinearLayout(this);
            more.setOrientation(LinearLayout.HORIZONTAL);
            more.setGravity(Gravity.CENTER);
            more.addView(orWord(theme));
            Button addWhen = withPlus(textButton(theme, "Add a When"));
            addWhen.setOnClickListener(view -> data.change.accept("add_when"));
            LinearLayout.LayoutParams addParams = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            addParams.leftMargin = dp(4);
            more.addView(addWhen, addParams);
            column.addView(more, orParams());
        }
        column.addView(ifCard(data, draft), matchWrap());
        LinearLayout.LayoutParams columnParams = matchWrap();
        columnParams.topMargin = stacked ? 0 : dp(16);
        into.addView(column, columnParams);

        Runnable collect = () -> {
            draft.name = nameInput.getText().toString();
            for (Runnable part : data.collects) {
                part.run();
            }
        };
        collectAll[0] = collect;
        TextView refused = new FlushText(this);
        refused.setTextColor(theme.bad);
        refused.setTextSize(12);
        refused.setVisibility(View.GONE);
        final View[] buttonRow = new View[1];
        java.util.function.Consumer<String> refuse = why -> {
            refused.setText("Not saved: " + why + ".");
            refused.setVisibility(View.VISIBLE);
            refused.post(() -> refused.requestRectangleOnScreen(new android.graphics.Rect(0, 0,
                    refused.getWidth(), buttonRow[0].getBottom() - refused.getTop()), false));
        };
        Button save = primaryButton(theme, "Save");
        save.setOnClickListener(view -> {
            collect.run();
            String problem = Automations.validate(draft, Sensors.names(this));
            if (problem != null) {
                refuse.accept(problem);
                return;
            }
            synchronized (Automations.STORE) {
                java.util.List<Automations.Rule> rules = KioskConfig.automationsOf(this);
                Automations.Rule stored = Automations.find(rules, draft.id);
                if (stored == null) {
                    if (!draft.id.isEmpty()) {
                        refuse.accept("that automation was deleted");
                        return;
                    }
                    if (rules.size() >= Automations.MAX_RULES) {
                        refuse.accept("there are already " + Automations.MAX_RULES
                                + " automations");
                        return;
                    }
                    draft.id = Automations.newId(rules);
                    rules.add(draft);
                } else {
                    // The switch beside the editor may have been flipped meanwhile: the stored
                    // state stands, the editor never carried it.
                    draft.enabled = stored.enabled;
                    rules.set(rules.indexOf(stored), draft);
                }
                String tooMuch = Automations.checkList(rules);
                if (tooMuch != null) {
                    if (stored == null) {
                        draft.id = "";
                    }
                    refuse.accept(tooMuch);
                    return;
                }
                KioskConfig.storeAutomations(this, rules);
            }
            selectedAutomation = draft.id;
            KioskService.refreshSensorsSoon(this);
            done.run();
        });
        Button delete = null;
        if (!fresh) {
            delete = dangerOutlinedButton(theme, "Remove");
            delete.setOnClickListener(view -> {
                Automations.Rule named = Automations.find(KioskConfig.automationsOf(this), draft.id);
                String quoted = "\"" + (named != null ? named.name : draft.name) + "\"";
                showConfirm("Remove " + quoted + "?", quoted + " will be removed.", "Remove",
                        true, () -> {
                synchronized (Automations.STORE) {
                    java.util.List<Automations.Rule> rules = KioskConfig.automationsOf(this);
                    Automations.Rule stored = Automations.find(rules, draft.id);
                    if (stored != null) {
                        rules.remove(stored);
                        KioskConfig.storeAutomations(this, rules);
                    }
                }
                KioskService.refreshSensorsSoon(this);
                done.run();
            }, reopen);
            });
        }
        LinearLayout.LayoutParams refusedParams = matchWrapClose();
        refusedParams.topMargin = dp(16);
        refusedParams.leftMargin = dp(16);
        into.addView(refused, refusedParams);
        buttonRow[0] = editorButtonRow(save, delete);
        into.addView(buttonRow[0], matchWrap());
        collect.run();
        if (automationPristine == null) {
            automationPristine = Automations.store(java.util.Collections.singletonList(draft));
        }
        return collect;
    }

    private TextView orWord(KioskTheme theme) {
        TextView or = new FlushText(this);
        or.setText("or");
        or.setTextColor(theme.subtext);
        or.setTextSize(14);
        or.setTypeface(MEDIUM);
        or.setGravity(Gravity.CENTER);
        return or;
    }

    private LinearLayout.LayoutParams orParams() {
        LinearLayout.LayoutParams params = matchWrap();
        params.topMargin = dp(8);
        params.bottomMargin = dp(8);
        return params;
    }

    private LinearLayout dashedBox(KioskTheme theme) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        android.graphics.drawable.GradientDrawable outline =
                theme.panel(Color.TRANSPARENT, dp(12));
        outline.setStroke(dp(1), theme.border, dp(4), dp(4));
        box.setBackground(outline);
        box.setPadding(dp(12), dp(4), dp(12), dp(8));
        return box;
    }

    private ImageButton opIcon(AutomationEditorData data, int drawable, String label, String op,
            boolean enabled) {
        ImageButton button = iconButton(data.theme, drawable, label);
        button.setEnabled(enabled);
        button.setAlpha(enabled ? 1f : 0.38f);
        button.setOnClickListener(view -> data.change.accept(op));
        return button;
    }

    private static String missingSensorName(String sensor) {
        Sensors.Def missing = Sensors.byId(sensor);
        return (missing == null ? sensor : missing.name) + " (not on this device)";
    }

    private static double typedLevel(String typed) {
        String level = typed.trim();
        try {
            // A German keyboard offers the comma on a number box.
            return level.isEmpty() ? Double.NaN : Double.parseDouble(level.replace(',', '.'));
        } catch (NumberFormatException notANumber) {
            return Double.NaN;
        }
    }

    private static int conditionTime(String typed) {
        if (typed.trim().isEmpty()) {
            return -1;
        }
        int minutes = Automations.minutesOf(typed);
        return minutes < 0 ? 24 * 60 + 1 : minutes;
    }

    private View whenCard(AutomationEditorData data, Automations.Rule draft, int index,
            int steps) {
        KioskTheme theme = data.theme;
        Automations.When when = draft.whens.get(index);
        int whenCount = draft.whens.size();
        LinearLayout whenCard = card(theme, null);
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(partGlyph(theme, R.drawable.ic_sensor_bolt),
                new LinearLayout.LayoutParams(dp(20), dp(20)));
        TextView title = cardTitle(theme, whenCount > 1 && index == 0 ? "When (any of these)"
                : "When");
        title.setPadding(0, 0, 0, 0);
        LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        titleParams.leftMargin = dp(8);
        head.addView(title, titleParams);
        if (whenCount > 1) {
            ImageButton remove = opIcon(data, R.drawable.ic_remove_circle, "Remove",
                    "remove_when:" + index, true);
            LinearLayout.LayoutParams removeParams = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            removeParams.topMargin = -dp(12);
            removeParams.bottomMargin = -dp(12);
            removeParams.rightMargin = -dp(12);
            head.addView(remove, removeParams);
        }
        LinearLayout.LayoutParams headParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        headParams.bottomMargin = dp(4);
        whenCard.addView(head, headParams);

        MenuField sensorMenu = new MenuField(whenCard, theme, "Sensor");
        for (Sensors.Def def : Sensors.ALL) {
            org.json.JSONObject one = data.block.optJSONObject(def.id);
            if (!Automations.EVENTS.containsKey(def.id) || one == null
                    || !one.optBoolean("available")) {
                continue;
            }
            sensorMenu.add(def.name, def.id);
        }
        sensorMenu.add(Automations.TIME_NAME, Automations.TIME);
        if (data.anyCamera || Automations.CAMERAS.equals(when.sensor)) {
            sensorMenu.add(Automations.CAMERAS_NAME, Automations.CAMERAS);
        }
        for (java.util.Map.Entry<String, String> value : data.values.entrySet()) {
            java.util.List<Automations.Event> list = Automations.events(value.getKey());
            if (list != null && !list.isEmpty()) {
                sensorMenu.add(value.getValue(), value.getKey());
            }
        }
        if (!when.sensor.isEmpty() && !sensorMenu.values.contains(when.sensor)) {
            // A rule on a sensor this device lacks keeps it: saving the rule must not move it to
            // the first sensor in the menu.
            sensorMenu.add(missingSensorName(when.sensor), when.sensor);
        }
        LinearLayout stopsNote = glyphRow(theme, R.drawable.ic_asleep_disabled,
                "Not running while the display is off", "The black film keeps the automation running", null,
                null, false);
        ((ImageView) stopsNote.getChildAt(0)).setImageTintList(ColorStateList.valueOf(theme.warn));
        whenCard.addView(stopsNote, matchWrapClose());
        RadioGroup eventGroup = new RadioGroup(this);
        LinearLayout.LayoutParams eventParams = matchWrapClose();
        eventParams.topMargin = dp(8);
        whenCard.addView(eventGroup, eventParams);
        TextView onlyEvent = new FlushText(this);
        onlyEvent.setTextColor(theme.text);
        onlyEvent.setTextSize(16);
        onlyEvent.setMinHeight(dp(48));
        onlyEvent.setGravity(Gravity.CENTER_VERTICAL);
        onlyEvent.setVisibility(View.GONE);
        whenCard.addView(onlyEvent, matchWrapClose());
        EditText levelInput = themedInput(theme, Double.isNaN(when.level) ? ""
                : Automations.TIME.equals(when.sensor) ? Automations.clock((int) when.level)
                : Automations.number(when.level), false);
        levelInput.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        TextView levelCaption = addField(whenCard, theme, "Level", levelInput);
        View levelBox = (View) levelInput.getParent();
        EditText minutesInput = themedInput(theme,
                when.minutes == 0 ? "" : Integer.toString(when.minutes), false);
        minutesInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        addField(whenCard, theme, "For (minutes)", minutesInput);
        View minutesBox = (View) minutesInput.getParent();
        MenuField tagMenu = new MenuField(whenCard, theme, "Tag");
        tagMenu.add("Any tag", "");
        for (String tag : data.tagsRead) {
            tagMenu.add(tag, tag);
        }
        if (!when.match.isEmpty() && !data.tagsRead.contains(when.match)) {
            tagMenu.add(when.match, when.match);
        }
        tagMenu.select(when.match);
        View tagBox = (View) tagMenu.box.getParent();
        MenuField beaconMenu = beaconMenu(whenCard, data,
                Automations.BEACONS.equals(when.sensor) ? when.match : "");
        View beaconBox = (View) beaconMenu.box.getParent();
        MenuField cameraMenu = cameraTargetMenu(whenCard, theme, "Camera or group",
                data.cameraNames, data.groupNames,
                Automations.CAMERAS.equals(when.sensor) ? when.match : "");
        View cameraBox = (View) cameraMenu.box.getParent();
        EditText textInput = proseInput(theme,
                Integrations.isSensorId(when.sensor) ? when.match : "");
        LinearLayout textBox = new LinearLayout(this);
        textBox.setOrientation(LinearLayout.VERTICAL);
        addField(textBox, theme, "Text", textInput, "Upper and lower case count the same.");
        whenCard.addView(textBox, matchWrapClose());
        EditText cooldownInput = themedInput(theme, Integer.toString(when.cooldown), false);
        cooldownInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        addField(whenCard, theme, "Not again within (seconds)", cooldownInput);
        View cooldownBox = (View) cooldownInput.getParent();

        // By sensor and id: an integration's events are made anew on every lookup.
        final String[] lastEvent = new String[1];
        Runnable paintEvent = () -> {
            View checked = eventGroup.findViewById(eventGroup.getCheckedRadioButtonId());
            String sensor = sensorMenu.value();
            Automations.Event event = checked == null ? null
                    : Automations.event(sensor, (String) checked.getTag());
            boolean level = event != null && event.levelUnit != null;
            levelBox.setVisibility(level ? View.VISIBLE : View.GONE);
            boolean time = level && Automations.TIME_UNIT.equals(event.levelUnit);
            if (time) {
                levelCaption.setText("At (hours:minutes)");
                levelInput.setInputType(InputType.TYPE_CLASS_DATETIME
                        | InputType.TYPE_DATETIME_VARIATION_TIME);
            } else if (level) {
                levelCaption.setText(event.levelUnit.isEmpty() ? "Level"
                        : "Level (" + event.levelUnit + ")");
                levelInput.setInputType(InputType.TYPE_CLASS_NUMBER
                        | InputType.TYPE_NUMBER_FLAG_DECIMAL);
            }
            minutesBox.setVisibility(event != null && event.holds ? View.VISIBLE : View.GONE);
            boolean tag = event != null && event.oneShot;
            boolean camera = tag && Automations.CAMERAS.equals(sensor);
            tagBox.setVisibility(tag && !camera ? View.VISIBLE : View.GONE);
            cameraBox.setVisibility(camera ? View.VISIBLE : View.GONE);
            beaconBox.setVisibility(Automations.BEACONS.equals(sensor) ? View.VISIBLE : View.GONE);
            boolean cools = event != null && Automations.cools(event);
            cooldownBox.setVisibility(cools ? View.VISIBLE : View.GONE);
            String shownEvent = event == null ? null : sensor + "/" + event.id;
            if (cools && lastEvent[0] != null && !lastEvent[0].equals(shownEvent)) {
                cooldownInput.setText(Integer.toString(Automations.defaultCooldown(event)));
            }
            if (shownEvent != null) {
                lastEvent[0] = shownEvent;
            }
            textBox.setVisibility(event != null && event.matches && !event.oneShot
                    ? View.VISIBLE : View.GONE);
        };
        Runnable paintSensor = () -> {
            String sensor = sensorMenu.value();
            stopsNote.setVisibility(KioskService.stopsWhileAsleep(this, sensor)
                    ? View.VISIBLE : View.GONE);
            eventGroup.removeAllViews();
            java.util.List<Automations.Event> events = Automations.events(sensor);
            if (events != null && !events.isEmpty()) {
                for (Automations.Event event : events) {
                    radioChoice(theme, eventGroup, event.label, event.id);
                }
                checkRadioIfChanged(eventGroup, sensor.equals(when.sensor) ? when.event
                        : events.get(0).id);
                boolean one = events.size() == 1;
                eventGroup.setVisibility(one ? View.GONE : View.VISIBLE);
                onlyEvent.setText(one ? events.get(0).label : "");
                onlyEvent.setVisibility(one ? View.VISIBLE : View.GONE);
            } else {
                eventGroup.setVisibility(View.GONE);
                onlyEvent.setVisibility(View.GONE);
            }
            paintEvent.run();
        };
        sensorMenu.onChange = paintSensor;
        eventGroup.setOnCheckedChangeListener((group, id) -> paintEvent.run());
        sensorMenu.select(when.sensor.isEmpty() ? "proximity" : when.sensor);
        paintSensor.run();

        LinearLayout thenCard = card(theme, null);
        TextView thenTitle = cardTitle(theme, when.then.size() > 1 ? "Then, in order" : "Then");
        thenTitle.setPadding(0, 0, 0, 0);
        thenCard.addView(partHead(theme, R.drawable.ic_then, thenTitle), matchWrapClose());
        for (int step = 0; step < when.then.size(); step++) {
            LinearLayout.LayoutParams stepParams = matchWrap();
            stepParams.topMargin = dp(12);
            thenCard.addView(stepRow(data, index, step, when.then.get(step), when.then.size()),
                    stepParams);
        }
        if (when.then.size() < Automations.MAX_STEPS_PER_WHEN && steps < Automations.MAX_STEPS) {
            Button addAction = withPlus(textButton(theme, "Add an action"));
            addAction.setOnClickListener(view -> data.change.accept("add_action:" + index));
            thenCard.addView(buttonRow(addAction), matchWrapClose());
        }

        data.collects.add(() -> {
            when.sensor = sensorMenu.value();
            View event = eventGroup.findViewById(eventGroup.getCheckedRadioButtonId());
            when.event = event == null ? "" : (String) event.getTag();
            String level = levelInput.getText().toString();
            if (Automations.TIME.equals(when.sensor)) {
                int at = Automations.minutesOf(level);
                when.level = at < 0 || at >= 24 * 60 ? Double.NaN : at;
            } else {
                when.level = typedLevel(level);
            }
            String minutes = minutesInput.getText().toString().trim();
            // Blank is "at once"; anything else that is not a number is refused by validate and
            // never means 0.
            when.minutes = minutes.isEmpty() ? 0
                    : minutes.matches("\\d{1,4}") ? Integer.parseInt(minutes) : -1;
            when.match = (Automations.CAMERAS.equals(when.sensor) ? cameraMenu.value()
                    : Automations.BEACONS.equals(when.sensor) ? beaconMenu.value()
                    : Integrations.isSensorId(when.sensor) ? textInput.getText().toString()
                    : tagMenu.value()).trim();
            String cooldown = cooldownInput.getText().toString().trim();
            when.cooldown = cooldown.isEmpty() ? 0
                    : cooldown.matches("\\d{1,5}") ? Integer.parseInt(cooldown) : -1;
        });
        LinearLayout pair = new LinearLayout(this);
        pair.setOrientation(LinearLayout.VERTICAL);
        pair.addView(whenCard, navRowParams());
        pair.addView(thenCard, matchWrap());
        return pair;
    }

    private View stepRow(AutomationEditorData data, int whenIndex, int index,
            Automations.Step step, int count) {
        KioskTheme theme = data.theme;
        LinearLayout row = dashedBox(theme);
        boolean beside = count > 1 && getResources().getConfiguration().screenWidthDp >= 600;
        LinearLayout menuRow = new LinearLayout(this);
        menuRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout menuColumn = new LinearLayout(this);
        menuColumn.setOrientation(LinearLayout.VERTICAL);
        menuRow.addView(menuColumn, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(menuRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        MenuField actionMenu = new MenuField(menuColumn, theme, "Action");
        for (Automations.Action action : Automations.ACTIONS) {
            if (action.id.equals("camera") && !data.anyCamera && !"camera".equals(step.action)) {
                continue;
            }
            if (action.id.equals("alert") && !data.alertChannel && !"alert".equals(step.action)) {
                continue;
            }
            actionMenu.add(action.label, action.id);
        }
        actionMenu.select(step.action.isEmpty() ? "display_on" : step.action);
        EditText argumentInput = themedInput(theme, step.argument, false);
        argumentInput.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        TextView argumentCaption = addField(row, theme, "Sentence", argumentInput);
        View argumentBox = (View) argumentInput.getParent();
        MenuField targetMenu = cameraTargetMenu(row, theme, "Camera or group", data.cameraNames,
                data.groupNames, "camera".equals(step.action) ? step.argument : "");
        View targetBox = (View) targetMenu.box.getParent();
        RadioGroup showGroup = new RadioGroup(this);
        radioChoice(theme, showGroup, "Pop-up", Automations.SHOW_POPUP);
        radioChoice(theme, showGroup, "Full screen", Automations.SHOW_FULLSCREEN);
        checkRadioIfChanged(showGroup, step.show);
        row.addView(showGroup, matchWrapClose());
        EditText secondsInput = themedInput(theme, Integer.toString(step.seconds), false);
        secondsInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        TextView secondsCaption = addField(row, theme, POPUP_SECONDS, secondsInput);
        View secondsBox = (View) secondsInput.getParent();
        android.graphics.drawable.Drawable timer = getDrawable(R.drawable.ic_timer).mutate();
        timer.setTint(theme.subtext);
        timer.setBounds(0, 0, dp(24), dp(24));
        CompoundButton chimeSwitch = themedSwitch(theme, "Chime", step.chime);
        row.addView(chimeSwitch, matchWrap());
        if (count > 1) {
            String op = whenIndex + ":" + index;
            View[] moves = {
                opIcon(data, R.drawable.ic_arrow_up, "Move up", "up:" + op, index > 0),
                opIcon(data, R.drawable.ic_arrow_down, "Move down", "down:" + op,
                        index < count - 1),
                opIcon(data, R.drawable.ic_remove_circle, "Remove", "remove_action:" + op, true)};
            if (beside) {
                addBesideBox(menuRow, moves);
            } else {
                LinearLayout moveRow = new LinearLayout(this);
                moveRow.setOrientation(LinearLayout.HORIZONTAL);
                moveRow.setGravity(Gravity.END);
                for (View move : moves) {
                    moveRow.addView(move);
                }
                LinearLayout.LayoutParams moveParams = matchWrapClose();
                moveParams.rightMargin = -dp(8);
                row.addView(moveRow, moveParams);
            }
        }
        Runnable paintShows = () -> {
            boolean wait = Automations.waits(actionMenu.value());
            secondsCaption.setText(wait ? "Seconds" : POPUP_SECONDS);
            secondsInput.setCompoundDrawablesRelative(wait ? timer : null, null, null, null);
            secondsInput.setCompoundDrawablePadding(dp(12));
        };
        Runnable paintAction = () -> {
            Automations.Action action = Automations.action(actionMenu.value());
            boolean camera = action != null && action.id.equals("camera");
            boolean shows = action != null && Automations.shows(action.id);
            boolean argument = action != null && action.argumentLabel != null && !camera;
            targetBox.setVisibility(camera ? View.VISIBLE : View.GONE);
            showGroup.setVisibility(camera ? View.VISIBLE : View.GONE);
            secondsBox.setVisibility(shows || action != null && Automations.waits(action.id)
                    ? View.VISIBLE : View.GONE);
            chimeSwitch.setVisibility(shows ? View.VISIBLE : View.GONE);
            paintShows.run();
            argumentBox.setVisibility(argument ? View.VISIBLE : View.GONE);
            if (argument) {
                argumentCaption.setText(action.argumentLabel);
                boolean address = action.id.equals("play_sound") || action.id.equals("open_page")
                        || action.id.equals("call_url");
                argumentInput.setInputType(address
                        ? InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI
                        : InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
            }
        };
        actionMenu.onChange = paintAction;
        paintAction.run();

        data.collects.add(() -> {
            step.action = actionMenu.value();
            step.argument = "camera".equals(step.action) ? targetMenu.value()
                    : argumentInput.getText().toString();
            String seconds = secondsInput.getText().toString().trim();
            step.seconds = seconds.isEmpty() ? Popup.DEFAULT_SECONDS
                    : seconds.matches("\\d{1,4}") ? Integer.parseInt(seconds) : -1;
            step.chime = chimeSwitch.isChecked();
            View shown = showGroup.findViewById(showGroup.getCheckedRadioButtonId());
            step.show = shown == null ? Automations.SHOW_POPUP : (String) shown.getTag();
        });
        return row;
    }

    private ImageView partGlyph(KioskTheme theme, int drawable) {
        ImageView glyph = new ImageView(this);
        glyph.setImageResource(drawable);
        glyph.setImageTintList(ColorStateList.valueOf(theme.accent));
        glyph.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return glyph;
    }

    private LinearLayout partHead(KioskTheme theme, int drawable, TextView title) {
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(partGlyph(theme, drawable), new LinearLayout.LayoutParams(dp(20), dp(20)));
        LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        titleParams.leftMargin = dp(8);
        head.addView(title, titleParams);
        return head;
    }

    private View ifCard(AutomationEditorData data, Automations.Rule draft) {
        KioskTheme theme = data.theme;
        LinearLayout ifCard = card(theme, null);
        TextView ifTitle = cardTitle(theme, "If");
        ifTitle.setPadding(0, 0, 0, 0);
        ifCard.addView(partHead(theme, R.drawable.ic_if, ifTitle), matchWrap());
        int count = draft.conditions.size();
        RadioGroup join = new RadioGroup(this);
        if (count > 1) {
            radioChoice(theme, join, "All of these", "all");
            radioChoice(theme, join, "Any of these", "any");
            checkRadioIfChanged(join, draft.anyCondition ? "any" : "all");
            ifCard.addView(join, matchWrapClose());
        }
        for (int index = 0; index < count; index++) {
            LinearLayout.LayoutParams rowParams = matchWrap();
            rowParams.topMargin = dp(12);
            ifCard.addView(conditionRow(data, index, draft.conditions.get(index)), rowParams);
        }
        if (count < Automations.MAX_CONDITIONS) {
            Button addCondition = withPlus(textButton(theme, "Add a condition"));
            addCondition.setOnClickListener(view -> data.change.accept("add_condition"));
            ifCard.addView(buttonRow(addCondition), matchWrapClose());
        }
        data.collects.add(() -> {
            // One condition or none is "all", as the web reads a form without the choice.
            View chosen = join.findViewById(join.getCheckedRadioButtonId());
            draft.anyCondition = count > 1 && chosen != null && "any".equals(chosen.getTag());
        });
        return ifCard;
    }

    private static final String POPUP_SECONDS = "For (seconds, 0 = until touched or closed)";

    private static final String[] DAY_CHIPS = {"Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"};
    private static final String[] DAY_SPOKEN = {
        "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday"};

    private View conditionRow(AutomationEditorData data, int index,
            Automations.Condition condition) {
        KioskTheme theme = data.theme;
        LinearLayout row = dashedBox(theme);
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout sensorColumn = new LinearLayout(this);
        sensorColumn.setOrientation(LinearLayout.VERTICAL);
        head.addView(sensorColumn, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        MenuField sensorMenu = new MenuField(sensorColumn, theme, "Sensor");
        sensorMenu.add(Automations.TIME_NAME, Automations.TIME);
        java.util.Map<String, String> sensors = new java.util.LinkedHashMap<>();
        for (Sensors.Def def : Sensors.ALL) {
            org.json.JSONObject one = data.block.optJSONObject(def.id);
            if (Automations.EVENTS.containsKey(def.id) && one != null
                    && one.optBoolean("available")) {
                sensors.put(def.id, def.name);
            }
        }
        sensors.putAll(data.values);
        for (java.util.Map.Entry<String, String> sensor : sensors.entrySet()) {
            if (!stateEvents(sensor.getKey()).isEmpty()) {
                sensorMenu.add(sensor.getValue(), sensor.getKey());
            }
        }
        if (!condition.sensor.isEmpty() && !sensorMenu.values.contains(condition.sensor)) {
            sensorMenu.add(missingSensorName(condition.sensor), condition.sensor);
        }
        addBesideBox(head, opIcon(data, R.drawable.ic_remove_circle, "Remove",
                "remove_condition:" + index, true));
        row.addView(head, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        RadioGroup stateGroup = new RadioGroup(this);
        LinearLayout.LayoutParams stateParams = matchWrapClose();
        stateParams.topMargin = dp(8);
        row.addView(stateGroup, stateParams);
        TextView onlyState = new FlushText(this);
        onlyState.setTextColor(theme.text);
        onlyState.setTextSize(16);
        onlyState.setMinHeight(dp(48));
        onlyState.setGravity(Gravity.CENTER_VERTICAL);
        onlyState.setVisibility(View.GONE);
        row.addView(onlyState, matchWrapClose());
        EditText levelInput = themedInput(theme, Double.isNaN(condition.level) ? ""
                : Automations.number(condition.level), false);
        levelInput.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        TextView levelCaption = addField(row, theme, "Level", levelInput);
        View levelBox = (View) levelInput.getParent();
        EditText textInput = proseInput(theme, condition.match);
        LinearLayout textBox = new LinearLayout(this);
        textBox.setOrientation(LinearLayout.VERTICAL);
        addField(textBox, theme, "Text", textInput, "Upper and lower case count the same.");
        row.addView(textBox, matchWrapClose());
        MenuField conditionBeacon = beaconMenu(row, data,
                Automations.BEACONS.equals(condition.sensor) ? condition.match : "");
        View conditionBeaconBox = (View) conditionBeacon.box.getParent();
        LinearLayout timeBox = new LinearLayout(this);
        timeBox.setOrientation(LinearLayout.VERTICAL);
        LinearLayout times = new LinearLayout(this);
        times.setOrientation(LinearLayout.HORIZONTAL);
        boolean time = Automations.TIME.equals(condition.sensor);
        EditText fromInput = timeField(theme, times, "From",
                time && condition.from >= 0 ? Automations.clock(condition.from) : "");
        EditText toInput = timeField(theme, times, "To",
                time && condition.to >= 0 ? Automations.clock(condition.to) : "");
        timeBox.addView(times, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        WrapRow days = new WrapRow();
        CheckBox[] dayChips = new CheckBox[7];
        for (int day = 0; day < 7; day++) {
            dayChips[day] = dayChip(theme, DAY_CHIPS[day], DAY_SPOKEN[day],
                    !time || (condition.days & 1 << day) != 0);
            days.addView(dayChips[day]);
        }
        LinearLayout.LayoutParams daysParams = matchWrapClose();
        daysParams.topMargin = dp(8);
        timeBox.addView(days, daysParams);
        row.addView(timeBox, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        Runnable paintState = () -> {
            View checked = stateGroup.findViewById(stateGroup.getCheckedRadioButtonId());
            String sensor = sensorMenu.value();
            Automations.Event state = checked == null ? null
                    : Automations.event(sensor, (String) checked.getTag());
            boolean level = state != null && state.levelUnit != null;
            levelBox.setVisibility(level ? View.VISIBLE : View.GONE);
            if (level) {
                levelCaption.setText(state.levelUnit.isEmpty() ? "Level"
                        : "Level (" + state.levelUnit + ")");
            }
            textBox.setVisibility(state != null && state.matches ? View.VISIBLE : View.GONE);
            conditionBeaconBox.setVisibility(Automations.BEACONS.equals(sensor)
                    ? View.VISIBLE : View.GONE);
        };
        Runnable paintSensor = () -> {
            String sensor = sensorMenu.value();
            boolean timeOfDay = Automations.TIME.equals(sensor);
            timeBox.setVisibility(timeOfDay ? View.VISIBLE : View.GONE);
            stateGroup.removeAllViews();
            java.util.List<Automations.Event> states = timeOfDay
                    ? java.util.Collections.<Automations.Event>emptyList() : stateEvents(sensor);
            String valueName = data.values.get(sensor);
            for (Automations.Event state : states) {
                radioChoice(theme, stateGroup, valueName == null ? state.stateLabel
                        : valueName + " " + state.stateLabel, state.id);
            }
            if (!states.isEmpty()) {
                checkRadioIfChanged(stateGroup, sensor.equals(condition.sensor)
                        && !condition.state.isEmpty() ? condition.state : states.get(0).id);
                if (stateGroup.getCheckedRadioButtonId() == View.NO_ID) {
                    checkRadioIfChanged(stateGroup, states.get(0).id);
                }
            }
            boolean one = states.size() == 1;
            stateGroup.setVisibility(states.size() > 1 ? View.VISIBLE : View.GONE);
            onlyState.setText(one ? ((RadioButton) stateGroup.getChildAt(0)).getText() : "");
            onlyState.setVisibility(one ? View.VISIBLE : View.GONE);
            paintState.run();
        };
        sensorMenu.onChange = paintSensor;
        stateGroup.setOnCheckedChangeListener((group, id) -> paintState.run());
        sensorMenu.select(condition.sensor.isEmpty() ? Automations.TIME : condition.sensor);
        paintSensor.run();

        data.collects.add(() -> {
            condition.sensor = sensorMenu.value();
            if (Automations.TIME.equals(condition.sensor)) {
                condition.from = conditionTime(fromInput.getText().toString());
                condition.to = conditionTime(toInput.getText().toString());
                int chosen = 0;
                for (int day = 0; day < 7; day++) {
                    if (dayChips[day].isChecked()) {
                        chosen |= 1 << day;
                    }
                }
                condition.days = chosen;
                return;
            }
            View checked = stateGroup.findViewById(stateGroup.getCheckedRadioButtonId());
            condition.state = checked == null ? "" : (String) checked.getTag();
            condition.level = typedLevel(levelInput.getText().toString());
            condition.match = (Automations.BEACONS.equals(condition.sensor)
                    ? conditionBeacon.value() : textInput.getText().toString()).trim();
        });
        return row;
    }

    private MenuField beaconMenu(LinearLayout parent, AutomationEditorData data, String match) {
        MenuField menu = new MenuField(parent, data.theme, "Beacon");
        menu.add(Automations.ANY_BEACON, "");
        for (java.util.Map.Entry<String, String> beacon : data.beacons.entrySet()) {
            menu.add(beacon.getValue(), beacon.getKey());
        }
        if (!match.isEmpty() && !data.beacons.containsKey(match)) {
            menu.add(Automations.beaconName(match, java.util.Collections.emptyMap()), match);
        }
        menu.select(match);
        return menu;
    }

    private static java.util.List<Automations.Event> stateEvents(String sensor) {
        java.util.List<Automations.Event> states = new java.util.ArrayList<>();
        java.util.List<Automations.Event> events = Automations.events(sensor);
        if (events != null) {
            for (Automations.Event event : events) {
                if (Automations.conditionEvent(event)) {
                    states.add(event);
                }
            }
        }
        return states;
    }

    private EditText timeField(KioskTheme theme, LinearLayout row, String label, String value) {
        LinearLayout half = new LinearLayout(this);
        half.setOrientation(LinearLayout.VERTICAL);
        EditText input = themedInput(theme, value, false);
        input.setInputType(InputType.TYPE_CLASS_DATETIME | InputType.TYPE_DATETIME_VARIATION_TIME);
        addField(half, theme, label, input);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        params.leftMargin = row.getChildCount() == 0 ? 0 : dp(16);
        row.addView(half, params);
        return input;
    }

    private CheckBox dayChip(KioskTheme theme, String label, String spoken, boolean checked) {
        CheckBox chip = new CheckBox(this);
        chip.setButtonDrawable(null);
        chip.setText(label);
        chip.setContentDescription(spoken);
        chip.setTextSize(14);
        chip.setTypeface(MEDIUM);
        chip.setGravity(Gravity.CENTER_VERTICAL);
        chip.setMinHeight(dp(48));
        chip.setMinimumHeight(dp(48));
        chip.setCompoundDrawablePadding(dp(8));
        Runnable paint = () -> {
            boolean on = chip.isChecked();
            android.graphics.drawable.GradientDrawable shape =
                    theme.panel(on ? theme.secondaryContainer : Color.TRANSPARENT, dp(8));
            if (!on) {
                shape.setStroke(dp(1), theme.border);
            }
            int ink = on ? theme.onSecondaryContainer : theme.subtext;
            chip.setBackground(new android.graphics.drawable.InsetDrawable(theme.ripple(shape,
                    theme.panel(Color.WHITE, dp(8)), ink), 0, dp(8), 0, dp(8)));
            chip.setTextColor(ink);
            android.graphics.drawable.Drawable tick = null;
            if (on) {
                tick = getDrawable(R.drawable.ic_check).mutate();
                tick.setTint(ink);
                tick.setBounds(0, 0, dp(18), dp(18));
            }
            chip.setCompoundDrawablesRelative(tick, null, null, null);
            chip.setPaddingRelative(on ? dp(8) : dp(16), 0, dp(16), 0);
        };
        chip.setChecked(checked);
        chip.setOnCheckedChangeListener((button, on) -> paint.run());
        paint.run();
        return chip;
    }

    private final class WrapRow extends ViewGroup {
        WrapRow() {
            super(KioskActivity.this);
        }

        @Override
        protected void onMeasure(int widthSpec, int heightSpec) {
            int room = MeasureSpec.getMode(widthSpec) == MeasureSpec.UNSPECIFIED
                    ? Integer.MAX_VALUE : MeasureSpec.getSize(widthSpec);
            int gap = dp(8);
            int x = 0;
            int y = 0;
            int line = 0;
            int widest = 0;
            for (int index = 0; index < getChildCount(); index++) {
                View child = getChildAt(index);
                if (child.getVisibility() == GONE) {
                    continue;
                }
                measureChild(child, widthSpec, heightSpec);
                if (x > 0 && x + child.getMeasuredWidth() > room) {
                    x = 0;
                    y += line + gap;
                    line = 0;
                }
                x += child.getMeasuredWidth();
                widest = Math.max(widest, x);
                x += gap;
                line = Math.max(line, child.getMeasuredHeight());
            }
            setMeasuredDimension(resolveSize(widest, widthSpec), resolveSize(y + line, heightSpec));
        }

        @Override
        protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
            int room = right - left;
            int gap = dp(8);
            boolean rtl = getLayoutDirection() == LAYOUT_DIRECTION_RTL;
            int x = 0;
            int y = 0;
            int line = 0;
            for (int index = 0; index < getChildCount(); index++) {
                View child = getChildAt(index);
                if (child.getVisibility() == GONE) {
                    continue;
                }
                int width = child.getMeasuredWidth();
                if (x > 0 && x + width > room) {
                    x = 0;
                    y += line + gap;
                    line = 0;
                }
                int start = rtl ? room - x - width : x;
                child.layout(start, y, start + width, y + child.getMeasuredHeight());
                x += width + gap;
                line = Math.max(line, child.getMeasuredHeight());
            }
        }
    }

    private final class MenuField {
        final EditText box;
        final TextView caption;
        final java.util.List<String> labels = new java.util.ArrayList<>();
        final java.util.List<String> values = new java.util.ArrayList<>();
        private final KioskTheme theme;
        private String value = "";
        Runnable onChange;

        MenuField(LinearLayout parent, KioskTheme theme, String label) {
            this.theme = theme;
            box = themedInput(theme, "", false);
            box.setFocusable(false);
            box.setFocusableInTouchMode(false);
            box.setCursorVisible(false);
            box.setKeyListener(null);
            box.setLongClickable(false);
            // Not the machine-value boxes' visible-password type, which draws in monospace.
            box.setInputType(InputType.TYPE_NULL);
            box.setTypeface(Typeface.DEFAULT);
            android.graphics.drawable.Drawable chevron =
                    getDrawable(R.drawable.ic_expand_more).mutate();
            chevron.setTint(theme.subtext);
            box.setCompoundDrawablesRelativeWithIntrinsicBounds(null, null, chevron, null);
            box.setOnClickListener(view -> open());
            caption = addField(parent, theme, label, box);
            this.label = label;
            describe();
        }

        private final String label;

        private void describe() {
            box.setContentDescription(box.getText().length() == 0 ? label
                    : label + ", " + box.getText());
        }

        void add(String label, String itemValue) {
            labels.add(label);
            values.add(itemValue);
        }

        void select(String wanted) {
            int index = values.indexOf(wanted);
            if (index < 0) {
                index = values.isEmpty() ? -1 : 0;
            }
            value = index < 0 ? "" : values.get(index);
            box.setText(index < 0 ? "" : labels.get(index));
            describe();
        }

        String value() {
            return value;
        }

        private void open() {
            android.widget.ListPopupWindow menu = new android.widget.ListPopupWindow(
                    KioskActivity.this);
            menu.setAnchorView(box);
            menu.setModal(true);
            menu.setBackgroundDrawable(theme.panel(theme.cardHigh, dp(4)));
            menu.setVerticalOffset(dp(4));
            menu.setAdapter(new android.widget.BaseAdapter() {
                @Override
                public int getCount() {
                    return labels.size();
                }

                @Override
                public Object getItem(int position) {
                    return labels.get(position);
                }

                @Override
                public long getItemId(int position) {
                    return position;
                }

                @Override
                public View getView(int position, View reuse, ViewGroup parentGroup) {
                    TextView item = reuse instanceof TextView ? (TextView) reuse
                            : new FlushText(KioskActivity.this);
                    boolean chosen = values.get(position).equals(value);
                    item.setText(labels.get(position));
                    item.setTextSize(16);
                    item.setSingleLine(true);
                    item.setEllipsize(android.text.TextUtils.TruncateAt.END);
                    item.setGravity(Gravity.CENTER_VERTICAL);
                    item.setMinHeight(dp(48));
                    item.setPadding(dp(16), 0, dp(16), 0);
                    item.setTextColor(chosen ? theme.onSecondaryContainer : theme.text);
                    item.setBackgroundColor(chosen ? theme.secondaryContainer : Color.TRANSPARENT);
                    return item;
                }
            });
            menu.setOnItemClickListener((list, item, position, id) -> {
                menu.dismiss();
                String chosen = values.get(position);
                if (!chosen.equals(value)) {
                    select(chosen);
                    if (onChange != null) {
                        onChange.run();
                    }
                }
            });
            menu.show();
            int chosenIndex = values.indexOf(value);
            if (chosenIndex > 0) {
                menu.setSelection(chosenIndex);
            }
            android.widget.ListView list = menu.getListView();
            if (list != null) {
                list.setDivider(null);
                list.setSelector(theme.ripple(new android.graphics.drawable.ColorDrawable(
                        Color.TRANSPARENT), new android.graphics.drawable.ColorDrawable(
                                Color.WHITE), theme.text));
            }
        }
    }

    private void showStatsPage() {
        currentScreen = this::showStatsPage;
        LinearLayout page = subPage("System stats and log", this::showSettings);
        KioskTheme theme = currentTheme();
        LinearLayout statsCard = card(theme, "System stats");
        TextView statsReadout = new FlushText(this);
        statsReadout.setTypeface(Typeface.MONOSPACE);
        statsReadout.setTextSize(13);
        statsReadout.setTextColor(theme.text);
        statsReadout.setLineSpacing(dp(2), 1.1f);
        statsReadout.setBackground(theme.panel(theme.lowest(), dp(10)));
        int statsPad = dp(10);
        statsReadout.setPadding(statsPad, statsPad, statsPad, statsPad);
        statsReadout.setText(renderOverlay(theme.light));
        LinearLayout.LayoutParams readoutParams = matchWrap();
        readoutParams.topMargin = dp(8);
        statsCard.addView(statsReadout, readoutParams);
        configStatsView = statsReadout;
        statsReadout.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View view) {
            }

            @Override
            public void onViewDetachedFromWindow(View view) {
                if (configStatsView == view) {
                    configStatsView = null;
                }
            }
        });
        CompoundButton statsOverlayInput = themedSwitch(theme,
                "Stats overlay", KioskConfig.statsOverlayEnabled(this));
        statsOverlayInput.setOnCheckedChangeListener(
                (button, checked) -> {
                    applyLiveSetting(editor -> editor.statsOverlay(checked));
                    FleetServer.heartbeatSoon(getApplicationContext(), "system stats switched");
                });
        statsCard.addView(statsOverlayInput, matchWrap());
        // No scroller of its own: a block that scrolls inside a page that scrolls fights the
        // finger.
        LinearLayout logCard = card(theme, "Log");
        addAppLog(logCard, theme, statsPad);
        page.addView(cardGrid(theme, java.util.Arrays.<View>asList(statsCard, logCard)),
                matchWrap());
        setContentView(scrollPage(theme, page));
        mainHandler.removeCallbacks(overlayTask);
        mainHandler.post(overlayTask);
    }

    private TextView fleetInviteLine;

    private void paintInviteLine() {
        if (fleetInviteLine == null) {
            return;
        }
        String left = KioskConfig.fleetIdOf(this).isEmpty() ? "" : FleetServer.inviteTimeLeft();
        String text = left.isEmpty() ? "" : "Invitation: " + left.replace("Valid for ", "") + " left";
        if (!text.contentEquals(fleetInviteLine.getText())) {
            fleetInviteLine.setText(text);
        }
        fleetInviteLine.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private void paintFleetMembership(TextView line, Button join, Button leave, Button add,
            KioskTheme theme) {
        boolean member = !KioskConfig.fleetIdOf(this).isEmpty();
        String text = FleetServer.memberLine(this);
        if (!text.contentEquals(line.getText())) {
            line.setText(text);
        }
        line.setTextColor(member ? theme.text : theme.subtext);
        join.setVisibility(member ? View.GONE : View.VISIBLE);
        join.setEnabled(KioskRuntimeState.fleetListening());
        add.setVisibility(member ? View.GONE : View.VISIBLE);
        leave.setVisibility(member ? View.VISIBLE : View.GONE);
        String addLabel = ADD_PANEL;
        if (!addLabel.contentEquals(add.getText())) {
            add.setText(addLabel);
        }
        add.setEnabled(KioskRuntimeState.fleetListening() && !JoinScanner.lenses(this).isEmpty()
                && FleetServer.proStatus(this).pro);
    }

    private static final String ADD_PANEL = "Add a panel";

    private void leaveAddFlow() {
        if (KioskConfig.fleetIdOf(this).isEmpty()) {
            showSettings();
        } else {
            showFleetPage();
        }
    }

    private void addMqttTrust(LinearLayout card, KioskTheme theme, KioskConfig config) {
        CertificatePins.Waiting refused = MqttTls.waiting;
        // Only while TLS is on: a certificate refused before TLS was switched off asks nothing.
        boolean asking = config.mqttTls && refused != null
                && refused.host.equalsIgnoreCase(config.mqttHost)
                && !refused.fingerprint.equals(config.mqttTlsPin);
        if (asking || !config.mqttTlsPin.isEmpty()) {
            TextView line = new FlushText(this);
            line.setTextSize(13);
            line.setTextColor(asking ? theme.bad : theme.subtext);
            line.setText(asking ? MqttTls.waitingLine(refused)
                    : "Trusted broker certificate, SHA-256 " + config.mqttTlsPin);
            card.addView(line, matchWrapClose());
            Button act = textButton(theme, asking ? "Trust" : "Remove");
            Runnable store = () -> {
                KioskConfig.edit(this).mqttTlsPin(asking ? refused.fingerprint : "").apply();
                MqttTls.waiting = null;
                KioskService.reloadConfiguration(this);
                KioskService.publishTelemetrySoon(this);
                if (currentScreen != null) {
                    currentScreen.run();
                }
            };
            act.setOnClickListener(view -> {
                if (asking) {
                    store.run();
                    return;
                }
                Runnable screen = currentScreen;
                confirmRemove("Remove the trusted broker certificate?", MqttTls.REMOVED, () -> {
                    currentScreen = screen != null ? screen
                            : () -> showConfiguration(KioskConfig.load(this));
                    store.run();
                });
            });
            card.addView(fittingButtonRow(act), matchWrapClose());
        }
        TextView client = new FlushText(this);
        client.setTextSize(13);
        client.setTextColor(theme.subtext);
        client.setText(MqttTls.clientLine(config.mqttClientName, config.mqttClientUntil));
        card.addView(client, matchWrapClose());
    }

    private void confirmLeaveFleet() {
        String fleet = KioskConfig.fleetNameOf(this);
        Runnable stay = currentScreen != null ? currentScreen : this::showSettings;
        showConfirm("Leave the fleet " + fleet + "?",
                "This panel stops trusting the fleet's panels and keeps the current settings."
                        + " Joining again takes a new code.",
                "Leave", true, () -> {
                    FleetServer.leaveFleet(this, "from the panel", true);
                    showSettings();
                }, stay);
    }

    private static final int JOIN_CLOSE_SECONDS = 5;

    private void showJoinPage() {
        showJoinPage(false);
    }

    private void showJoinPage(boolean fromWizard) {
        currentScreen = () -> showJoinPage(fromWizard);
        Runnable close = () -> {
            FleetJoin.shared.close();
            KioskConfig.dropInvite(this);
            if (fromWizard) {
                showFirstStartWizard();
            } else {
                showSettings();
            }
        };
        LinearLayout page = subPage("Join a fleet", close);
        if (fromWizard) {
            // Still the wizard for the service: no Ambient and no automation may run over a panel
            // whose way out is not recorded yet.
            wizardVisible = true;
            configurationVisible = false;
            publishOperatorScreenState();
        }
        KioskTheme theme = currentTheme();
        LinearLayout box = card(theme, null);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        // Dark on white with its quiet zone in both themes: what a camera reads.
        ImageView qr = new ImageView(this);
        qr.setScaleType(ImageView.ScaleType.CENTER);
        qr.setContentDescription("Join QR");
        box.addView(qr, wrapCentred());
        Runnable fullJoin = () -> {
            String shown = FleetServer.joinQrContent(this);
            if (shown != null) {
                showQrFullScreen(shown, true, "Join QR",
                        () -> FleetServer.joinTimeLeft(this),
                        () -> shown.equals(FleetServer.joinQrContent(this)));
            }
        };
        qr.setOnClickListener(view -> fullJoin.run());
        Button full = fullScreenButton(theme);
        full.setOnClickListener(view -> fullJoin.run());
        box.addView(full, wrapCentred());
        TextView code = new FlushText(this);
        code.setTextSize(34);
        code.setTextColor(theme.text);
        code.setFontFeatureSettings("tnum");
        code.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams codeParams = matchWrap();
        codeParams.topMargin = dp(12);
        box.addView(code, codeParams);
        TextView detail = new FlushText(this);
        detail.setTextSize(13);
        detail.setTextColor(theme.subtext);
        detail.setGravity(Gravity.CENTER);
        box.addView(detail, matchWrap());
        TextView state = new FlushText(this);
        state.setTextSize(16);
        state.setTextColor(theme.text);
        state.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams stateParams = matchWrap();
        stateParams.topMargin = dp(16);
        box.addView(state, stateParams);
        Button again = tonalButton(theme, "New code");
        again.setOnClickListener(view -> {
            KioskConfig.dropInvite(this);
            FleetServer.openJoinCode(this);
            showJoinPage(fromWizard);
        });
        Button done = textButton(theme, "Close");
        done.setOnClickListener(view -> close.run());
        LinearLayout buttons = buttonRow(done, again);
        box.addView(buttons, matchWrapClose());
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.addView(box, matchWrap());
        page.addView(column, singlePanelParams());
        String[] drawn = {null};
        int[] closing = {-1};
        Runnable paint = new Runnable() {
            @Override
            public void run() {
                if (!page.isAttachedToWindow() && drawn[0] != null) {
                    return;
                }
                long at = FleetServer.joinClock();
                boolean member = !KioskConfig.fleetIdOf(KioskActivity.this).isEmpty();
                if (member && drawn[0] != null) {
                    if (closing[0] < 0) {
                        closing[0] = JOIN_CLOSE_SECONDS;
                    } else if (--closing[0] <= 0) {
                        FleetJoin.shared.close();
                        if (fromWizard) {
                            showFirstStartWizard();
                        } else {
                            showDashboard(KioskConfig.load(KioskActivity.this).dashboardUrl);
                        }
                        return;
                    }
                    done.setText("Close (" + closing[0] + ")");
                } else if (closing[0] >= 0) {
                    closing[0] = -1;
                    done.setText("Close");
                }
                String content = member ? null : FleetServer.joinQrContent(KioskActivity.this);
                String open = member ? null : FleetJoin.shared.code(at);
                if (content == null) {
                    qr.setImageDrawable(null);
                } else if (!content.equals(drawn[0])) {
                    qr.setImageBitmap(qrBitmap(content, dp(240), true));
                }
                drawn[0] = content == null ? "" : content;
                qr.setVisibility(content == null ? View.GONE : View.VISIBLE);
                full.setVisibility(content == null ? View.GONE : View.VISIBLE);
                code.setText(open == null ? "" : FleetJoin.grouped(open));
                code.setVisibility(open == null ? View.GONE : View.VISIBLE);
                detail.setText(FleetServer.joinDetail(KioskRuntimeState.fleetKey(),
                        KioskRuntimeState.lastFacts() == null ? ""
                                : KioskRuntimeState.lastFacts().ipAddress,
                        KioskRuntimeState.fleetPort()));
                detail.setVisibility(open == null ? View.GONE : View.VISIBLE);
                String line = FleetServer.joinLine(KioskActivity.this);
                if (!line.contentEquals(state.getText())) {
                    state.setText(line);
                }
                again.setVisibility(member || open != null || FleetJoin.shared.lockedUntil(at) > 0
                        || !KioskRuntimeState.fleetListening() ? View.GONE : View.VISIBLE);
                mainHandler.postDelayed(this, 1_000);
            }
        };
        paint.run();
        setContentView(scrollPage(theme, page));
    }

    /**
     * Enough for a camera a hand's width away, and not too large to frame on a wall-sized screen.
     */
    static final float QR_FULL_MAX_CM = 12f;

    private FrameLayout qrFull;
    private float qrFullBrightness;
    private boolean qrFullKeptOn;
    private final Runnable qrFullTick = new Runnable() {
        @Override
        public void run() {
            if (qrFull == null) {
                return;
            }
            Runnable paint = (Runnable) qrFull.getTag();
            paint.run();
            if (qrFull != null) {
                mainHandler.postDelayed(this, 1_000);
            }
        }
    };

    private Button fullScreenButton(KioskTheme theme) {
        Button button = textButton(theme, "Show full screen");
        android.graphics.drawable.Drawable corners = getDrawable(R.drawable.ic_fullscreen).mutate();
        corners.setTint(theme.accent);
        corners.setBounds(0, 0, dp(18), dp(18));
        button.setCompoundDrawablesRelative(corners, null, null, null);
        button.setCompoundDrawablePadding(dp(8));
        return button;
    }

    private LinearLayout.LayoutParams wrapCentred() {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.gravity = Gravity.CENTER_HORIZONTAL;
        params.topMargin = dp(4);
        return params;
    }

    /** A child view of this activity, so lock task and the corner escape stay as they are. */
    private void showQrFullScreen(String content, boolean withIcon, String description,
            java.util.function.Supplier<String> timeLeft,
            java.util.function.BooleanSupplier valid) {
        closeQrFull();
        ViewGroup root = findViewById(android.R.id.content);
        if (root == null) {
            return;
        }
        FrameLayout layer = new FrameLayout(this);
        layer.setBackgroundColor(Color.WHITE);
        layer.setClickable(true);
        layer.setOnClickListener(view -> closeQrFull());
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setGravity(Gravity.CENTER);
        ImageView code = new ImageView(this);
        code.setScaleType(ImageView.ScaleType.CENTER);
        code.setContentDescription(description);
        // Takes the tap so it does not reach the layer: brushing the code while scanning.
        code.setClickable(true);
        column.addView(code, new LinearLayout.LayoutParams(dp(240), dp(240)));
        TextView left = new FlushText(this);
        left.setPadding(0, dp(12), 0, 0);
        left.setTextSize(14);
        left.setTextColor(0x99000000);
        left.setGravity(Gravity.CENTER);
        left.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        column.addView(left, matchWrap());
        layer.addView(column, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        Button close = new PillButton(this);
        pillShaped(close, "Close", 12);
        close.setTextColor(0xDE000000);
        close.setBackground(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        android.graphics.drawable.Drawable cross = getDrawable(R.drawable.ic_close).mutate();
        cross.setTint(0xDE000000);
        cross.setBounds(0, 0, dp(18), dp(18));
        close.setCompoundDrawablesRelative(cross, null, null, null);
        close.setCompoundDrawablePadding(dp(8));
        close.setMinimumHeight(dp(48));
        close.setOnClickListener(view -> closeQrFull());
        FrameLayout.LayoutParams closeParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.START);
        closeParams.setMargins(dp(8), dp(8), dp(8), dp(8));
        layer.addView(close, closeParams);
        // Some devices report an xdpi of 160 whatever the glass, so one far from the density
        // Android works with is not believed.
        android.util.DisplayMetrics metrics = getResources().getDisplayMetrics();
        float dpi = metrics.xdpi > 0.75f * metrics.densityDpi
                && metrics.xdpi < 1.33f * metrics.densityDpi ? metrics.xdpi : metrics.densityDpi;
        float pxPerCm = dpi / 2.54f;
        int widest = Math.round(QR_FULL_MAX_CM * pxPerCm);
        int[] drawnSide = {0};
        layer.addOnLayoutChangeListener((view, l, t, r, b, ol, ot, or, ob) -> {
            int side = Math.min(Math.min(r - l - dp(32), b - t - dp(176)), widest);
            if (side > 0 && side != drawnSide[0]) {
                drawnSide[0] = side;
                Bitmap bitmap = qrBitmap(content, side, withIcon);
                code.setImageBitmap(bitmap);
                ViewGroup.LayoutParams params = code.getLayoutParams();
                params.width = side;
                params.height = side;
                code.setLayoutParams(params);
            }
        });
        layer.setTag((Runnable) () -> {
            if (!valid.getAsBoolean()) {
                closeQrFull();
                return;
            }
            String text = timeLeft.get();
            if (!text.contentEquals(left.getText())) {
                left.setText(text);
            }
            left.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
        });
        root.addView(layer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        qrFull = layer;
        android.view.WindowManager.LayoutParams window = getWindow().getAttributes();
        qrFullBrightness = window.screenBrightness;
        qrFullKeptOn = (window.flags & android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                != 0;
        window.screenBrightness = 1f;
        window.flags |= android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON;
        getWindow().setAttributes(window);
        close.requestFocus();
        mainHandler.removeCallbacks(qrFullTick);
        qrFullTick.run();
    }

    private boolean closeQrFull() {
        if (qrFull == null) {
            return false;
        }
        mainHandler.removeCallbacks(qrFullTick);
        ViewGroup parent = (ViewGroup) qrFull.getParent();
        if (parent != null) {
            parent.removeView(qrFull);
        }
        qrFull = null;
        android.view.WindowManager.LayoutParams window = getWindow().getAttributes();
        window.screenBrightness = qrFullBrightness;
        if (!qrFullKeptOn) {
            window.flags &= ~android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON;
        }
        getWindow().setAttributes(window);
        return true;
    }

    private JoinScanner scanner;
    private int scanLens;
    private boolean scanAfterResume;

    private void stopScanner() {
        if (scanner != null) {
            scanner.stop();
            scanner = null;
        }
    }

    private void showAddPanelScanner() {
        currentScreen = this::showAddPanelScanner;
        stopScanner();
        LinearLayout page = subPage(ADD_PANEL, () -> {
            stopScanner();
            leaveAddFlow();
        });
        KioskTheme theme = currentTheme();
        LinearLayout box = card(theme, null);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        TextView hint = new FlushText(this);
        hint.setTextSize(16);
        hint.setTextColor(theme.text);
        hint.setGravity(Gravity.CENTER);
        hint.setText("On the other panel, open Fleet and tap Join, then point this camera at"
                + " the Join QR.");
        box.addView(hint, matchWrap());
        ImageView preview = new ImageView(this);
        preview.setScaleType(ImageView.ScaleType.FIT_CENTER);
        preview.setContentDescription("What the camera sees");
        LinearLayout.LayoutParams previewParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(320));
        previewParams.topMargin = dp(12);
        box.addView(preview, previewParams);
        TextView problem = new FlushText(this);
        problem.setTextSize(14);
        problem.setTextColor(theme.bad);
        problem.setGravity(Gravity.CENTER);
        problem.setVisibility(View.GONE);
        LinearLayout.LayoutParams problemParams = matchWrap();
        problemParams.topMargin = dp(12);
        box.addView(problem, problemParams);
        Button cancel = textButton(theme, "Cancel");
        cancel.setOnClickListener(view -> {
            stopScanner();
            leaveAddFlow();
        });
        List<String> lenses = JoinScanner.lenses(this);
        Button switchLens = tonalButton(theme, "Switch camera");
        switchLens.setOnClickListener(view -> {
            scanLens++;
            showAddPanelScanner();
        });
        switchLens.setVisibility(lenses.size() > 1 ? View.VISIBLE : View.GONE);
        Button allow = primaryButton(theme, "Allow the camera");
        allow.setOnClickListener(view -> askScanCamera());
        boolean permitted = checkSelfPermission(android.Manifest.permission.CAMERA)
                == android.content.pm.PackageManager.PERMISSION_GRANTED;
        allow.setVisibility(permitted ? View.GONE : View.VISIBLE);
        Button byCode = textButton(theme, "Add by code");
        byCode.setOnClickListener(view -> {
            stopScanner();
            showAddByCode();
        });
        box.addView(buttonRow(cancel, byCode, switchLens, allow), matchWrapClose());
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.addView(box, matchWrap());
        page.addView(column, singlePanelParams());
        if (!permitted || lenses.isEmpty()) {
            preview.setVisibility(View.GONE);
            problem.setText(lenses.isEmpty() ? "This device has no camera."
                    : "Muralis needs the camera to read the code.");
            problem.setVisibility(View.VISIBLE);
            setContentView(scrollPage(theme, page));
            return;
        }
        int rotation = getWindowManager().getDefaultDisplay().getRotation() * 90;
        JoinScanner reading = new JoinScanner(this, rotation, new JoinScanner.Listener() {
            @Override
            public void preview(Bitmap frame) {
                preview.setImageBitmap(frame);
            }

            @Override
            public void found(String text) {
                FleetJoin.Invitation invitation = FleetJoin.parseQr(text);
                if (invitation == null) {
                    problem.setText("This is not the code of a Muralis Join screen.");
                    problem.setVisibility(View.VISIBLE);
                    return;
                }
                if (invitation.spki.equals(KioskRuntimeState.fleetKey())) {
                    problem.setText("This is this panel's own code. Scan the other panel's.");
                    problem.setVisibility(View.VISIBLE);
                    return;
                }
                stopScanner();
                showAddPanelForm(invitation);
            }

            @Override
            public void failed(String reason) {
                problem.setText(reason);
                problem.setVisibility(View.VISIBLE);
            }
        });
        scanner = reading;
        page.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View view) {
            }

            @Override
            public void onViewDetachedFromWindow(View view) {
                if (scanner == reading) {
                    stopScanner();
                }
            }
        });
        setContentView(scrollPage(theme, page));
        reading.start(lenses.get(scanLens % lenses.size()));
    }

    private void showAddPanelForm(FleetJoin.Invitation invitation) {
        currentScreen = () -> showAddPanelForm(invitation);
        LinearLayout page = subPage(ADD_PANEL, this::leaveAddFlow);
        KioskTheme theme = currentTheme();
        LinearLayout box = card(theme, null);
        boolean founding = KioskConfig.fleetIdOf(this).isEmpty();
        String suggested = "Muralis-" + (1000 + new java.security.SecureRandom().nextInt(9000));
        // Made once for this form, so Add tapped again after a lost answer founds the same fleet.
        String foundingId = newFleetId();
        EditText fleetName = proseInput(theme, "");
        fleetName.setHint(suggested);
        if (founding) {
            addField(box, theme, "Name of the new fleet", fleetName);
        }
        EditText panelName = themedInput(theme, invitation.id, false);
        addField(box, theme, "Name of the panel", panelName);
        TextView about = new FlushText(this);
        about.setTextSize(13);
        about.setTextColor(theme.subtext);
        about.setText("Panel " + invitation.id + ". "
                + FleetServer.joinDetail(invitation.spki, invitation.address, invitation.port));
        LinearLayout.LayoutParams aboutParams = matchWrap();
        aboutParams.topMargin = dp(8);
        box.addView(about, aboutParams);
        TextView problem = new FlushText(this);
        problem.setTextSize(14);
        problem.setTextColor(theme.bad);
        problem.setVisibility(View.GONE);
        LinearLayout.LayoutParams problemParams = matchWrap();
        problemParams.topMargin = dp(12);
        box.addView(problem, problemParams);
        Button cancel = textButton(theme, "Cancel");
        cancel.setOnClickListener(view -> leaveAddFlow());
        Button add = primaryButton(theme, "Add");
        add.setOnClickListener(view -> {
            String joined = KioskConfig.fleetIdOf(this);
            String fleet = joined.isEmpty() ? fleetName.getText().toString().trim()
                    : KioskConfig.fleetNameOf(this);
            if (fleet.isEmpty()) {
                fleet = suggested;
            }
            String name = panelName.getText().toString().trim();
            String invalid = FleetJoin.validateName("the fleet name", fleet);
            if (invalid == null) {
                invalid = FleetServer.newNameProblem(this, name, invitation.spki);
            }
            if (invalid != null) {
                problem.setText("Not added: " + invalid + ".");
                problem.setVisibility(View.VISIBLE);
                return;
            }
            add.setEnabled(false);
            problem.setVisibility(View.GONE);
            addPanel(invitation, joined.isEmpty() ? foundingId : joined, fleet, name, page,
                    reason -> {
                        add.setEnabled(true);
                        problem.setText("Not added: " + reason + ".");
                        problem.setVisibility(View.VISIBLE);
                    });
        });
        box.addView(buttonRow(cancel, add), matchWrapClose());
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.addView(box, matchWrap());
        page.addView(column, singlePanelParams());
        setContentView(scrollPage(theme, page));
    }

    private void askScanCamera() {
        android.content.SharedPreferences ui = KioskConfig.storageContext(this)
                .getSharedPreferences(UI_PREFERENCES, MODE_PRIVATE);
        if (ui.getBoolean("permission_blocked_" + Sensors.CAMERA.id, false)) {
            showNotice("Blocked in Android settings", "Android will not ask for this permission "
                    + "again. OK opens Muralis's page in Android's settings: allow the permission in "
                    + "Permissions.", () -> {
                        try {
                            startActivity(new Intent(
                                    android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                    android.net.Uri.parse("package:" + getPackageName())));
                        } catch (android.content.ActivityNotFoundException noSettings) {
                            Log.w(TAG, "No settings page to open", noSettings);
                        }
                        showAddPanelScanner();
                    }, this::showAddPanelScanner);
            return;
        }
        try {
            requestPermissions(new String[] {android.Manifest.permission.CAMERA},
                    REQUEST_SCAN_CAMERA);
        } catch (RuntimeException refused) {
            Log.w(TAG, "Cannot ask for the permission", refused);
            Toast.makeText(this, "This device would not show the permission request.",
                    Toast.LENGTH_LONG).show();
        }
    }

    private static String newFleetId() {
        return FleetServer.newFleetId();
    }

    private void addPanel(FleetJoin.Invitation invitation, String fleetId, String fleetName,
            String name, View form, java.util.function.Consumer<String> refused) {
        new Thread(() -> {
            FleetServer.Adopted adopted = FleetServer.adopt(this, invitation, fleetId, fleetName,
                    name);
            if (adopted.refusal != null) {
                mainHandler.post(() -> refused.accept(adopted.refusal));
                return;
            }
            mainHandler.post(() -> {
                if (form.isAttachedToWindow()) {
                    showPanelAdded(name + " joined the fleet " + fleetName + "."
                            + (adopted.unconfirmed == null ? ""
                            : " The panel did not confirm afterwards: " + adopted.unconfirmed
                                    + "."));
                }
            });
        }, "MuralisAddPanel").start();
    }

    private void showAddByCode() {
        currentScreen = this::showAddByCode;
        LinearLayout page = subPage(ADD_PANEL, this::leaveAddFlow);
        KioskTheme theme = currentTheme();
        LinearLayout box = card(theme, null);
        boolean founding = KioskConfig.fleetIdOf(this).isEmpty();
        String suggested = "Muralis-" + (1000 + new java.security.SecureRandom().nextInt(9000));
        String foundingId = newFleetId();
        EditText codeInput = themedInput(theme, "", false);
        codeInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        addField(box, theme, "Code under the other panel's Join QR", codeInput);
        EditText fleetName = proseInput(theme, "");
        fleetName.setHint(suggested);
        if (founding) {
            addField(box, theme, "Name of the new fleet", fleetName);
        }
        TextView state = new FlushText(this);
        state.setTextSize(14);
        state.setTextColor(theme.subtext);
        box.addView(state, matchWrap());
        Button cancel = textButton(theme, "Cancel");
        cancel.setOnClickListener(view -> leaveAddFlow());
        Button add = primaryButton(theme, "Add");
        add.setOnClickListener(view -> {
            String joined = KioskConfig.fleetIdOf(this);
            String fleet = joined.isEmpty() ? fleetName.getText().toString().trim()
                    : KioskConfig.fleetNameOf(this);
            if (fleet.isEmpty()) {
                fleet = suggested;
            }
            String invalid = FleetJoin.validateName("the fleet name", fleet);
            if (invalid != null) {
                state.setText("Not added: " + invalid + ".");
                state.setTextColor(theme.bad);
                return;
            }
            add.setEnabled(false);
            state.setTextColor(theme.subtext);
            state.setText("Looking for the panel on this network, up to 30 seconds...");
            String code = codeInput.getText().toString();
            String fleetId = joined.isEmpty() ? foundingId : joined;
            String fleetLabel = fleet;
            new Thread(() -> {
                String[] added = new String[1];
                FleetServer.Adopted adopted = FleetServer.adoptByCode(this, code, fleetId,
                        fleetLabel, added);
                mainHandler.post(() -> {
                    if (adopted.refusal == null) {
                        if (page.isAttachedToWindow()) {
                            showPanelAdded(added[0] + " joined the fleet " + fleetLabel + "."
                                    + (adopted.unconfirmed == null ? "" : " The panel did not confirm"
                                    + " afterwards: " + adopted.unconfirmed + "."));
                        }
                        return;
                    }
                    add.setEnabled(true);
                    state.setTextColor(theme.bad);
                    state.setText("Not added: " + adopted.refusal + ".");
                });
            }, "MuralisAddByCode").start();
        });
        box.addView(buttonRow(cancel, add), matchWrapClose());
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.addView(box, matchWrap());
        page.addView(column, singlePanelParams());
        setContentView(scrollPage(theme, page));
    }

    private void showInvitePage(boolean mayOpen) {
        // Drawn again (a rotation, a return to the screen), the page shows what there is: a new
        // invitation opens only from a button.
        currentScreen = () -> showInvitePage(false);
        String refusal = mayOpen && FleetServer.inviteQrContent(this) == null
                ? FleetServer.openInvite(this) : null;
        LinearLayout page = subPage("Invite a new panel", this::leaveAddFlow);
        KioskTheme theme = currentTheme();
        LinearLayout box = card(theme, null);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        ImageView qr = new ImageView(this);
        qr.setScaleType(ImageView.ScaleType.CENTER);
        qr.setContentDescription("Invitation QR");
        box.addView(qr, wrapCentred());
        Runnable fullInvite = () -> {
            String shown = FleetServer.inviteQrContent(this);
            if (shown != null) {
                showQrFullScreen(shown, true, "Invitation QR",
                        FleetServer::inviteTimeLeft,
                        () -> shown.equals(FleetServer.inviteQrContent(this)));
            }
        };
        qr.setOnClickListener(view -> fullInvite.run());
        Button full = fullScreenButton(theme);
        full.setOnClickListener(view -> fullInvite.run());
        LinearLayout.LayoutParams fullParams = wrapCentred();
        fullParams.topMargin = dp(8);
        box.addView(full, fullParams);
        TextView state = new FlushText(this);
        state.setTextSize(16);
        state.setTextColor(theme.text);
        state.setGravity(Gravity.CENTER);
        state.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        LinearLayout.LayoutParams stateParams = matchWrap();
        stateParams.topMargin = dp(4);
        box.addView(state, stateParams);
        Button cancel = textButton(theme, "Cancel invitation");
        cancel.setOnClickListener(view -> {
            FleetInvite.shared.cancel();
            leaveAddFlow();
        });
        Button again = tonalButton(theme, "Invite again");
        again.setOnClickListener(view -> {
            FleetInvite.shared.cancel();
            showInvitePage(true);
        });
        LinearLayout actions = buttonRow(cancel, again);
        actions.setGravity(Gravity.CENTER_HORIZONTAL | Gravity.TOP);
        box.addView(actions, matchWrapClose());
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.addView(box, matchWrap());
        page.addView(column, singlePanelParams());
        String[] drawn = {null};
        Runnable paint = new Runnable() {
            @Override
            public void run() {
                if (!page.isAttachedToWindow() && drawn[0] != null) {
                    return;
                }
                String content = FleetServer.inviteQrContent(KioskActivity.this);
                if (content == null) {
                    qr.setImageDrawable(null);
                } else if (!content.equals(drawn[0])) {
                    qr.setImageBitmap(qrBitmap(content, dp(240), true));
                }
                drawn[0] = content == null ? "" : content;
                boolean open = content != null;
                qr.setVisibility(open ? View.VISIBLE : View.GONE);
                full.setVisibility(open ? View.VISIBLE : View.GONE);
                String line = open ? FleetServer.inviteTimeLeft()
                        : refusal != null ? "Not invited: " + refusal + "."
                        : FleetInvite.shared.result();
                if (!line.contentEquals(state.getText())) {
                    state.setText(line);
                }
                state.setVisibility(line.isEmpty() ? View.GONE : View.VISIBLE);
                state.setTextColor(!open && refusal != null ? theme.bad : theme.text);
                cancel.setVisibility(open ? View.VISIBLE : View.GONE);
                again.setVisibility(open || refusal != null ? View.GONE : View.VISIBLE);
                mainHandler.postDelayed(this, 1_000);
            }
        };
        paint.run();
        setContentView(scrollPage(theme, page));
    }

    private void showPanelAdded(String message) {
        leaveAddFlow();
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }

    private static Bitmap qrBitmap(String content, int width, boolean withIcon) {
        com.google.zxing.common.BitMatrix modules = QrCodes.matrix(content, withIcon);
        if (modules == null) {
            return null;
        }
        int count = modules.getWidth();
        int scale = Math.max(1, width / count);
        int size = count * scale;
        int[] pixels = new int[size * size];
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                pixels[y * size + x] = modules.get(x / scale, y / scale) ? Color.BLACK : Color.WHITE;
            }
        }
        Bitmap bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        bitmap.setPixels(pixels, 0, size, 0, 0, size, size);
        if (!withIcon) {
            return bitmap;
        }
        int side = QrCodes.iconModules(modules);
        float start = (count - side) / 2f * scale;
        float tile = (side - 1f) * scale;
        float origin = start + scale / 2f;
        float unit = tile / QrCodes.ICON_UNITS;
        android.graphics.Canvas canvas = new android.graphics.Canvas(bitmap);
        android.graphics.Paint paint = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        paint.setColor(Color.WHITE);
        canvas.drawRect(start, start, start + side * scale, start + side * scale, paint);
        canvas.translate(origin, origin);
        canvas.scale(unit, unit);
        paint.setColor(QrCodes.ICON_TILE);
        canvas.drawRoundRect(0, 0, QrCodes.ICON_UNITS, QrCodes.ICON_UNITS, 24, 24, paint);
        canvas.scale(QrCodes.ICON_GLYPH_SCALE, QrCodes.ICON_GLYPH_SCALE, 54, 54);
        float[] outline = QrCodes.ICON_OUTLINE;
        paint.setColor(QrCodes.ICON_LIGHT);
        paint.setStyle(android.graphics.Paint.Style.STROKE);
        paint.setStrokeWidth(outline[5]);
        canvas.drawRoundRect(outline[0], outline[1], outline[2], outline[3], outline[4], outline[4],
                paint);
        paint.setStyle(android.graphics.Paint.Style.FILL);
        paint.setColor(QrCodes.ICON_TILE);
        canvas.drawCircle(QrCodes.ICON_DOT[0], QrCodes.ICON_DOT[1], QrCodes.ICON_DOT[2], paint);
        float corner = QrCodes.ICON_PANE_CORNER;
        for (float[] pane : QrCodes.ICON_PANES) {
            paint.setColor(pane[4] > 0 ? QrCodes.ICON_LIGHT : QrCodes.ICON_DEEP);
            canvas.drawRoundRect(pane[0], pane[1], pane[2], pane[3], corner, corner, paint);
        }
        return bitmap;
    }

    private static String tagContent(android.nfc.Tag tag) {
        android.nfc.tech.Ndef ndef = android.nfc.tech.Ndef.get(tag);
        android.nfc.NdefMessage message = ndef == null ? null : ndef.getCachedNdefMessage();
        if (message == null) {
            return "";
        }
        StringBuilder text = new StringBuilder();
        for (android.nfc.NdefRecord record : message.getRecords()) {
            String part = null;
            byte[] payload = record.getPayload();
            if (record.getTnf() == android.nfc.NdefRecord.TNF_WELL_KNOWN
                    && java.util.Arrays.equals(record.getType(), android.nfc.NdefRecord.RTD_TEXT)
                    && payload.length > 0) {
                // NFC Forum text record: a status byte (the encoding, the language's length), the
                // language, then the text.
                int language = payload[0] & 0x3f;
                if (1 + language <= payload.length) {
                    part = new String(payload, 1 + language, payload.length - 1 - language,
                            (payload[0] & 0x80) != 0 ? java.nio.charset.StandardCharsets.UTF_16
                                    : java.nio.charset.StandardCharsets.UTF_8);
                }
            } else if (record.toUri() != null) {
                part = record.toUri().toString();
            } else if (record.getTnf() == android.nfc.NdefRecord.TNF_MIME_MEDIA) {
                part = new String(record.getType(), java.nio.charset.StandardCharsets.US_ASCII)
                        + ", " + payload.length + " bytes";
            }
            if (part != null && !part.isEmpty()) {
                text.append(text.length() == 0 ? "" : " | ").append(part);
            }
        }
        return text.length() > 200 ? text.substring(0, 200) : text.toString();
    }

    private static String tagHex(android.nfc.Tag tag) {
        StringBuilder hex = new StringBuilder();
        for (byte b : tag.getId()) {
            hex.append(String.format(java.util.Locale.ROOT, "%02X", b));
        }
        return hex.toString();
    }

    /** Reader mode also keeps Android's own tag handling out of the way. */
    private void applyNfcReader() {
        android.nfc.NfcAdapter nfc = android.nfc.NfcAdapter.getDefaultAdapter(this);
        if (nfc == null) {
            return;
        }
        boolean wanted = inFront && Sensors.enabled(this, Sensors.NFC);
        Log.i(TAG, "NFC reader mode " + (wanted ? "on" : "off") + (nfc.isEnabled() ? "" : ", adapter off"));
        try {
            if (wanted) {
                nfc.enableReaderMode(this, tag -> KioskService.tagReadSoon(this, tagHex(tag),
                                tagContent(tag)),
                        android.nfc.NfcAdapter.FLAG_READER_NFC_A
                        | android.nfc.NfcAdapter.FLAG_READER_NFC_B
                        | android.nfc.NfcAdapter.FLAG_READER_NFC_F
                        | android.nfc.NfcAdapter.FLAG_READER_NFC_V
                        | android.nfc.NfcAdapter.FLAG_READER_NO_PLATFORM_SOUNDS, null);
            } else {
                nfc.disableReaderMode(this);
            }
        } catch (RuntimeException refused) {
            Log.w(TAG, "NFC reader mode refused", refused);
        }
    }

    private void showScreensaverSettings() {
        // The page never sits over a live WebView and its clocks.
        destroyWebView();
        setDashboardFullscreen(true);
        configurationVisible = true;
        recorderVisible = false;
        wizardVisible = false;
        publishOperatorScreenState();
        applyKioskPolicy();
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        enterImmersiveMode();
        KioskTheme theme = currentTheme();
        LinearLayout page = pageColumn(theme);
        page.addView(pageHeading(theme, "Ambient", null,
                this::showSettings), matchWrap());

        LinearLayout optionsCard = card(theme, null);
        TextView optionsTitle = new FlushText(this);
        optionsTitle.setTextColor(theme.text);
        optionsTitle.setTextSize(18);
        optionsCard.addView(optionsTitle);
        LinearLayout playlistCard = card(theme, "Album");
        boolean wide = widthClass() == 2;
        ScreensaverControls controls =
                addScreensaverControls(null, optionsCard, playlistCard, theme, true);
        controls.optionsTitle = optionsTitle;
        controls.optionsCard = optionsCard;
        controls.playlistCard = playlistCard;
        LinearLayout.LayoutParams params = matchWrap();
        if (wide) {
            PanesRow pair = listDetailPair(playlistCard, optionsCard, "");
            pair.scrollEach = false;
            pair.setGravity(Gravity.CENTER_HORIZONTAL);
            controls.afterPlaylist = () -> {
                boolean alone = playlistCard.getVisibility() != View.VISIBLE;
                LinearLayout.LayoutParams options =
                        (LinearLayout.LayoutParams) optionsCard.getLayoutParams();
                int width = alone ? singlePanelWidth() : 0;
                float weight = alone ? 0f : 2f;
                if (options.width != width || options.weight != weight) {
                    options.width = width;
                    options.weight = weight;
                    optionsCard.setLayoutParams(options);
                }
            };
            page.addView(pair, params);
        } else {
            LinearLayout column = new LinearLayout(this);
            column.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams playlistParams = navRowParams();
            playlistParams.bottomMargin = dp(16);
            column.addView(playlistCard, playlistParams);
            column.addView(optionsCard, navRowParams());
            page.addView(paneOf(column), params);
        }
        controls.paintOptionsTitle(KioskConfig.screensaverOf(this).mode);
        controls.applyMode(KioskConfig.screensaverOf(this).mode);

        Button showNow = tonalButton(theme, "Preview");
        showNow.setOnClickListener(view -> {
            ScreensaverPolicy.Settings settings = KioskConfig.screensaverOf(this);
            String problem = !settings.enabled() ? "the Ambient mode is off"
                    : KioskConfig.kioskStopped(this) ? "the kiosk is stopped"
                    : ScreensaverPolicy.modeProblem(settings.mode, settings.url);
            if (problem != null) {
                Toast.makeText(this, "Not shown: " + problem + ".", Toast.LENGTH_LONG).show();
                return;
            }
            showDashboard(KioskConfig.load(this).dashboardUrl);
            if (startScreensaver(settings, "show it now")) {
                screensaverPreview = true;
                showScreensaverPreviewCaption(settings);
            } else {
                Toast.makeText(this, "Not shown: the display is off.", Toast.LENGTH_LONG).show();
            }
        });
        optionsCard.addView(buttonRow(showNow), matchWrap());

        setContentView(scrollPage(theme, page));
        currentScreen = this::showScreensaverSettings;

        Runnable sync = new Runnable() {
            @Override
            public void run() {
                if (!configurationVisible || !controls.summary.isAttachedToWindow()) {
                    return;
                }
                controls.sync();
                mainHandler.postDelayed(this, LIVE_SETTING_SYNC_INTERVAL_MS);
            }
        };
        mainHandler.postDelayed(sync, LIVE_SETTING_SYNC_INTERVAL_MS);
    }

    private final class ScreensaverControls {
        final KioskTheme theme;
        final RadioGroup modeInput;
        final EditText idleInput;
        final EditText offInput;
        final EditText urlInput;
        final EditText dimInput;
        final RadioGroup onWakeInput;
        final TextView summary;
        TextView urlCaption;
        TextView dimCaption;
        TextView onWakeLabel;
        LinearLayout picturesGroup;
        TextView pictureState;
        TextView optionsTitle;
        LinearLayout optionsCard;
        LinearLayout playlistCard;
        Runnable afterPlaylist;
        View moreRow;
        EditText pictureSecondsInput;
        RadioGroup transitionInput;
        RadioGroup fitInput;
        CompoundButton shuffleBox;
        CompoundButton onePerCycleBox;
        CompoundButton creditBox;
        RadioGroup cornerInput;
        RadioGroup albumInput;

        ScreensaverControls(KioskTheme theme, RadioGroup modeInput, EditText idleInput,
                EditText offInput, EditText urlInput, EditText dimInput, RadioGroup onWakeInput,
                TextView summary) {
            this.theme = theme;
            this.modeInput = modeInput;
            this.idleInput = idleInput;
            this.offInput = offInput;
            this.urlInput = urlInput;
            this.dimInput = dimInput;
            this.onWakeInput = onWakeInput;
            this.summary = summary;
        }

        void applyMode(String mode) {
            if (moreRow != null) {
                moreRow.setVisibility(ScreensaverPolicy.OFF.equals(mode) ? View.GONE : View.VISIBLE);
            }
            if (urlInput == null) {
                return;
            }
            int url = ScreensaverPolicy.URL.equals(mode) ? View.VISIBLE : View.GONE;
            fieldOf(urlCaption).setVisibility(url);
            int dim = ScreensaverPolicy.DIM.equals(mode) ? View.VISIBLE : View.GONE;
            fieldOf(dimCaption).setVisibility(dim);
            int wake = ScreensaverPolicy.wakeChoiceApplies(mode) ? View.VISIBLE : View.GONE;
            onWakeInput.setVisibility(wake);
            if (onWakeLabel != null) {
                onWakeLabel.setVisibility(wake);
            }

            picturesGroup.setVisibility(
                    ScreensaverPolicy.PICTURES.equals(mode) ? View.VISIBLE : View.GONE);
            if (optionsCard != null) {
                optionsCard.setVisibility(
                        ScreensaverPolicy.OFF.equals(mode) ? View.GONE : View.VISIBLE);
            }
            if (playlistCard != null) {
                playlistCard.setVisibility(ScreensaverPolicy.PICTURES.equals(mode)
                        ? View.VISIBLE : View.GONE);
            }
            if (afterPlaylist != null) {
                afterPlaylist.run();
            }
        }

        void paintOptionsTitle(String mode) {
            if (optionsTitle == null) {
                return;
            }
            optionsTitle.setText(ScreensaverPolicy.optionsTitle(mode));
        }

        void paintPictureState() {
            if (pictureState == null) {
                return;
            }
            PictureLibrary library = PictureLibrary.get(KioskActivity.this);
            TextView target = pictureState;
            library.run(() -> {
                String sentence = library.state();
                boolean bad = library.problem() != null;
                library.onMain(() -> {
                    if (target.isAttachedToWindow()) {
                        target.setText(sentence);
                        target.setTextColor(bad ? theme.bad : theme.subtext);
                    }
                });
            });
        }

        void sync() {
            if (albumInput != null) {
                RadioGroup albums = albumInput;
                PictureLibrary library = PictureLibrary.get(KioskActivity.this);
                library.run(() -> {
                    PlaylistDocument.Playlist playing = library.playlists().load().active();
                    String name = playing == null ? "" : playing.name;
                    library.onMain(() -> {
                        boolean was = syncingLiveControls;
                        syncingLiveControls = true;
                        try {
                            checkRadioIfChanged(albums, name);
                        } finally {
                            syncingLiveControls = was;
                        }
                    });
                });
            }
            ScreensaverPolicy.Settings settings = KioskConfig.screensaverOf(KioskActivity.this);
            boolean wasSyncing = syncingLiveControls;
            syncingLiveControls = true;
            try {
                if (modeInput != null) {
                    checkRadioIfChanged(modeInput, settings.mode);
                }
                followIfIdle(idleInput, String.valueOf(settings.idleSeconds));
                followIfIdle(offInput, String.valueOf(settings.offSeconds));
                followIfIdle(urlInput, settings.url);
                followIfIdle(dimInput, String.valueOf(settings.dimPercent));
                if (onWakeInput != null) {
                    checkRadioIfChanged(onWakeInput, settings.onWake);
                }
                if (picturesGroup != null) {
                    followIfIdle(pictureSecondsInput, String.valueOf(settings.pictureSeconds));
                    checkRadioIfChanged(transitionInput, settings.transition);
                    checkRadioIfChanged(fitInput, settings.pictureFit);
                    setCheckedIfChanged(shuffleBox, settings.shuffle);
                    setCheckedIfChanged(onePerCycleBox, settings.onePerCycle);
                    setCheckedIfChanged(creditBox, settings.credit);
                    checkRadioIfChanged(cornerInput, settings.creditCorner);
                    paintPictureState();
                }
                applyMode(settings.mode);
                paintOptionsTitle(settings.mode);
            } finally {
                syncingLiveControls = wasSyncing;
            }
            paintSummary();
        }

        void paintSummary() {
            ScreensaverPolicy.Settings settings = KioskConfig.screensaverOf(KioskActivity.this);
            summary.setText(ScreensaverPolicy.describe(settings,
                    KioskRuntimeState.screensaverActive()));
            boolean problem = settings.enabled()
                    && ScreensaverPolicy.modeProblem(settings.mode, settings.url) != null;
            summary.setTextColor(problem ? theme.bad : theme.subtext);
        }

        private void followIfIdle(EditText input, String value) {
            if (input == null || input.hasFocus()) {
                return;
            }
            if (!value.equals(input.getText().toString())) {
                input.setText(value);
            }
        }
    }

    private ScreensaverControls addScreensaverControls(LinearLayout parent, LinearLayout options,
            LinearLayout playlists, KioskTheme theme, boolean full) {
        ScreensaverPolicy.Settings settings = KioskConfig.screensaverOf(this);
        TextView summary = new FlushText(this);
        summary.setTextSize(14);

        RadioGroup modeInput = null;
        if (parent != null) {
            parent.addView(fieldCaption(theme, "Mode"), matchWrapClose());
            modeInput = new RadioGroup(this);
            for (String[] choice : KioskCommandDispatcher.AMBIENT_MODE_WORDS) {
                radioChoice(theme, modeInput, choice[1], choice[0]);
            }
            checkRadioIfChanged(modeInput, settings.mode);
            LinearLayout.LayoutParams modeParams = matchWrapClose();
            modeParams.topMargin = dp(6);
            parent.addView(modeInput, modeParams);
        }

        EditText idleInput = null;
        EditText offInput = null;
        EditText urlInput = null;
        EditText dimInput = null;
        RadioGroup onWakeInput = null;
        TextView urlCaption = null;
        TextView dimCaption = null;
        TextView onWakeLabel = null;
        if (full) {
            idleInput = secondsInput(theme, settings.idleSeconds);
            addField(options, theme, "Start after (seconds, 0 = never)", idleInput);
            offInput = secondsInput(theme, settings.offSeconds);
            addField(options, theme, "Display off after (seconds of Ambient, 0 = never)",
                    offInput);
            urlInput = themedInput(theme, settings.url, false);
            urlInput.setHint("For example " + KioskCommandDispatcher.EXAMPLE_DASHBOARD_URL);
            urlInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI
                    | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            urlCaption = addField(options, theme, "Web page address", urlInput);
            dimInput = themedInput(theme, String.valueOf(settings.dimPercent), false);
            dimInput.setInputType(InputType.TYPE_CLASS_NUMBER);
            dimCaption = addField(options, theme, "Dim brightness (percent)", dimInput);

            onWakeLabel = fieldCaption(theme, "On wake");
            LinearLayout.LayoutParams onWakeLabelParams = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            onWakeLabelParams.topMargin = dp(14);
            options.addView(onWakeLabel, onWakeLabelParams);
            onWakeInput = new RadioGroup(this);
            for (String[] choice : KioskCommandDispatcher.AMBIENT_ON_WAKE_WORDS) {
                radioChoice(theme, onWakeInput, choice[1], choice[0]);
            }
            TextView onWakeMeaning = new FlushText(this);
            onWakeMeaning.setTextSize(13);
            onWakeMeaning.setTextColor(theme.subtext);
            onWakeMeaning.setText(HttpAdminServer.ON_WAKE_MEANING);
            onWakeInput.addView(onWakeMeaning);
            checkRadioIfChanged(onWakeInput, settings.onWake);
            options.addView(onWakeInput, matchWrapClose());
        }
        LinearLayout picturesGroup = full ? new LinearLayout(this) : null;
        if (full) {
            picturesGroup.setOrientation(LinearLayout.VERTICAL);
            options.addView(picturesGroup, matchWrapClose());
        }

        LinearLayout.LayoutParams summaryParams = matchWrapClose();
        summaryParams.topMargin = dp(12);
        options.addView(summary, summaryParams);

        ScreensaverControls controls = new ScreensaverControls(theme, modeInput, idleInput,
                offInput, urlInput, dimInput, onWakeInput, summary);
        controls.urlCaption = urlCaption;
        controls.dimCaption = dimCaption;
        controls.onWakeLabel = onWakeLabel;
        if (full) {
            addPicturesControls(picturesGroup, playlists, theme, settings, controls);
        }
        controls.applyMode(settings.mode);
        controls.paintSummary();

        if (modeInput != null) {
            modeInput.setOnCheckedChangeListener((group, checkedId) -> {
                View checked = group.findViewById(checkedId);
                if (checked == null || syncingLiveControls) {
                    return;
                }
                KioskConfig.edit(this).screensaverMode((String) checked.getTag()).apply();
                KioskService.publishTelemetrySoon(this);
                controls.applyMode((String) checked.getTag());
                controls.paintOptionsTitle((String) checked.getTag());
                controls.paintSummary();
            });
        }
        if (full) {
            EditText idle = idleInput;
            onApply(idle, () -> {
                Integer seconds = ScreensaverPolicy.parseSeconds(idle.getText().toString());
                if (seconds == null) {
                    Toast.makeText(this, "Not saved: Start after "
                            + ScreensaverPolicy.SECONDS_RULE + ".", Toast.LENGTH_LONG).show();
                    idle.setText(String.valueOf(KioskConfig.screensaverOf(this).idleSeconds));
                    return;
                }
                if (seconds != KioskConfig.screensaverOf(this).idleSeconds) {
                    KioskConfig.edit(this).screensaverIdleSeconds(seconds).apply();
                    KioskService.publishTelemetrySoon(this);
                }
                controls.paintSummary();
            });
            EditText off = offInput;
            onApply(off, () -> {
                Integer seconds = ScreensaverPolicy.parseSeconds(off.getText().toString());
                if (seconds == null) {
                    Toast.makeText(this, "Not saved: Display off after "
                            + ScreensaverPolicy.SECONDS_RULE + ".", Toast.LENGTH_LONG).show();
                    off.setText(String.valueOf(KioskConfig.screensaverOf(this).offSeconds));
                    return;
                }
                if (seconds != KioskConfig.screensaverOf(this).offSeconds) {
                    KioskConfig.edit(this).screensaverOffSeconds(seconds).apply();
                    KioskService.publishTelemetrySoon(this);
                }
                controls.paintSummary();
            });
            EditText url = urlInput;
            onApply(url, () -> {
                String typed = url.getText().toString().trim();
                String value = typed.isEmpty() ? "" : normalizeUrl(typed);
                if (!value.isEmpty()) {
                    String problem = KioskCommandDispatcher.validateDashboardUrl(value);
                    if (problem != null) {
                        Toast.makeText(this, "Not saved: " + problem + ".", Toast.LENGTH_LONG)
                                .show();
                        url.setText(KioskConfig.screensaverOf(this).url);
                        return;
                    }
                }
                if (!value.equals(KioskConfig.screensaverOf(this).url)) {
                    KioskConfig.edit(this).screensaverUrl(value).apply();
                    KioskService.publishTelemetrySoon(this);
                    url.setText(value);
                }
                controls.paintSummary();
            });
            EditText dim = dimInput;
            onApply(dim, () -> {
                Integer percent = ScreensaverPolicy.parseDimPercent(dim.getText().toString());
                if (percent == null) {
                    Toast.makeText(this, "Not saved: Dim brightness "
                            + ScreensaverPolicy.DIM_RULE + ".", Toast.LENGTH_LONG).show();
                    dim.setText(String.valueOf(KioskConfig.screensaverOf(this).dimPercent));
                    return;
                }
                if (percent != KioskConfig.screensaverOf(this).dimPercent) {
                    KioskConfig.edit(this).screensaverDimPercent(percent).apply();
                    KioskService.publishTelemetrySoon(this);
                }
            });
            onWakeInput.setOnCheckedChangeListener((group, checkedId) -> {
                View checked = group.findViewById(checkedId);
                if (checked == null || syncingLiveControls) {
                    return;
                }
                KioskConfig.edit(this).screensaverOnWake((String) checked.getTag()).apply();
                KioskService.publishTelemetrySoon(this);
            });
        }
        return controls;
    }

    private void addPicturesControls(LinearLayout group, LinearLayout playlistCard,
            KioskTheme theme, ScreensaverPolicy.Settings settings, ScreensaverControls controls) {
        controls.picturesGroup = group;
        TextView pictureState = new FlushText(this);
        pictureState.setTextColor(theme.subtext);
        pictureState.setTextSize(12);
        LinearLayout.LayoutParams stateParams = matchWrapClose();
        stateParams.topMargin = dp(14);
        group.addView(pictureState, stateParams);
        controls.pictureState = pictureState;

        LinearLayout playlists = new LinearLayout(this);
        playlists.setOrientation(LinearLayout.VERTICAL);
        (playlistCard == null ? group : playlistCard).addView(playlists, matchWrapClose());
        controls.albumInput = addAlbumPick(playlists, theme);

        EditText pictureSeconds = themedInput(theme, String.valueOf(settings.pictureSeconds), false);
        pictureSeconds.setInputType(InputType.TYPE_CLASS_NUMBER);
        addField(group, theme, "Picture duration (seconds)", pictureSeconds);
        controls.pictureSecondsInput = pictureSeconds;

        TextView transitionCaption = fieldCaption(theme, "Transition");
        LinearLayout.LayoutParams transitionParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        transitionParams.topMargin = dp(14);
        group.addView(transitionCaption, transitionParams);
        RadioGroup transitionInput = new RadioGroup(this);
        for (String[] choice : KioskCommandDispatcher.AMBIENT_TRANSITION_WORDS) {
            radioChoice(theme, transitionInput, choice[1], choice[0]);
        }
        checkRadioIfChanged(transitionInput, settings.transition);
        group.addView(transitionInput, matchWrapClose());
        controls.transitionInput = transitionInput;

        TextView fitCaption = fieldCaption(theme, "Picture fit");
        LinearLayout.LayoutParams fitParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        fitParams.topMargin = dp(14);
        group.addView(fitCaption, fitParams);
        RadioGroup fitInput = new RadioGroup(this);
        for (String[] choice : KioskCommandDispatcher.AMBIENT_FIT_WORDS) {
            radioChoice(theme, fitInput, choice[1], choice[0]);
        }
        checkRadioIfChanged(fitInput, settings.pictureFit);
        group.addView(fitInput, matchWrapClose());
        controls.fitInput = fitInput;

        CompoundButton shuffle = themedSwitch(theme, "Shuffle", settings.shuffle);
        LinearLayout.LayoutParams boxParams = matchWrapClose();
        boxParams.topMargin = dp(8);
        group.addView(shuffle, boxParams);
        controls.shuffleBox = shuffle;
        CompoundButton onePerCycle = themedSwitch(theme,
                "One picture per start", settings.onePerCycle);
        group.addView(onePerCycle, matchWrapClose());
        controls.onePerCycleBox = onePerCycle;
        CompoundButton credit = themedSwitch(theme,
                "Credit line", settings.credit);
        group.addView(credit, matchWrapClose());
        controls.creditBox = credit;

        TextView cornerCaption = fieldCaption(theme, "Credit corner");
        LinearLayout.LayoutParams cornerParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cornerParams.topMargin = dp(14);
        group.addView(cornerCaption, cornerParams);
        RadioGroup cornerInput = new RadioGroup(this);
        for (String[] choice : KioskCommandDispatcher.AMBIENT_CORNER_WORDS) {
            radioChoice(theme, cornerInput, choice[1], choice[0]);
        }
        checkRadioIfChanged(cornerInput, settings.creditCorner);
        group.addView(cornerInput, matchWrapClose());
        controls.cornerInput = cornerInput;

        onApply(pictureSeconds, () -> {
            Integer seconds = ScreensaverPolicy.parsePictureSeconds(pictureSeconds.getText().toString());
            if (seconds == null) {
                Toast.makeText(this, "Not saved: Picture duration "
                        + ScreensaverPolicy.PICTURE_SECONDS_RULE + ".", Toast.LENGTH_LONG).show();
                pictureSeconds.setText(String.valueOf(KioskConfig.screensaverOf(this).pictureSeconds));
                return;
            }
            if (seconds != KioskConfig.screensaverOf(this).pictureSeconds) {
                KioskConfig.edit(this).screensaverPictureSeconds(seconds).apply();
                KioskService.publishTelemetrySoon(this);
            }
        });
        transitionInput.setOnCheckedChangeListener((radios, checkedId) -> {
            View checked = radios.findViewById(checkedId);
            if (checked == null || syncingLiveControls) {
                return;
            }
            KioskConfig.edit(this).screensaverTransition((String) checked.getTag()).apply();
            KioskService.publishTelemetrySoon(this);
        });
        fitInput.setOnCheckedChangeListener((radios, checkedId) -> {
            View checked = radios.findViewById(checkedId);
            if (checked == null || syncingLiveControls) {
                return;
            }
            KioskConfig.edit(this).screensaverPictureFit((String) checked.getTag()).apply();
            KioskService.publishTelemetrySoon(this);
        });
        shuffle.setOnCheckedChangeListener((box, on) -> {
            if (!syncingLiveControls) {
                KioskConfig.edit(this).screensaverShuffle(on).apply();
                KioskService.publishTelemetrySoon(this);
            }
        });
        onePerCycle.setOnCheckedChangeListener((box, on) -> {
            if (!syncingLiveControls) {
                KioskConfig.edit(this).screensaverOnePerCycle(on).apply();
                KioskService.publishTelemetrySoon(this);
            }
        });
        credit.setOnCheckedChangeListener((box, on) -> {
            if (!syncingLiveControls) {
                KioskConfig.edit(this).screensaverCredit(on).apply();
                KioskService.publishTelemetrySoon(this);
            }
        });
        cornerInput.setOnCheckedChangeListener((radios, checkedId) -> {
            View checked = radios.findViewById(checkedId);
            if (checked == null || syncingLiveControls) {
                return;
            }
            KioskConfig.edit(this).screensaverCreditCorner((String) checked.getTag()).apply();
            KioskService.publishTelemetrySoon(this);
        });
        controls.paintPictureState();
    }

    private void addPlaylistRows(LinearLayout group, KioskTheme theme) {
        group.removeAllViews();
        PictureLibrary library = PictureLibrary.get(this);
        if (!library.browsesOwnStorage()) {
            TextView why = new FlushText(this);
            why.setTextColor(theme.subtext);
            why.setTextSize(12);
            why.setText(PictureLibrary.OWN_PICTURES_NEED_PERMISSION);
            group.addView(why, matchWrapClose());
            Button allow = secondaryButton(theme, "Allow Muralis to read pictures");
            allow.setOnClickListener(view -> requestPicturePermission());
            group.addView(buttonRow(allow), matchWrap());
        }
        PlaylistDocument document = library.playlists().load();
        List<PlaylistDocument.Playlist> all = document.all();
        if (all.isEmpty()) {
            TextView none = new FlushText(this);
            none.setTextColor(theme.subtext);
            none.setTextSize(12);
            none.setText("No albums yet.");
            group.addView(none, matchWrapClose());
        }
        for (int index = 0; index < all.size(); index++) {
            PlaylistDocument.Playlist playlist = all.get(index);
            LinearLayout row = playlistRow(theme, playlist);
            if (widthClass() == 2) {
                addMenuRow(group, theme, row, index == 0, false, () -> editPlaylist(playlist));
            } else {
                row.setBackground(theme.ripple(new android.graphics.drawable.ColorDrawable(
                        Color.TRANSPARENT), new android.graphics.drawable.ColorDrawable(
                                Color.WHITE), theme.text));
                row.setOnClickListener(view -> editPlaylist(playlist));
                addListRow(group, theme, row, index == 0);
            }
        }

        LinearLayout maker = new LinearLayout(this);
        maker.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout fieldColumn = new LinearLayout(this);
        fieldColumn.setOrientation(LinearLayout.VERTICAL);
        EditText newName = proseInput(theme, "");
        newName.setFilters(new android.text.InputFilter[] {
                new android.text.InputFilter.LengthFilter(PlaylistDocument.MAX_NAME_LENGTH)});
        addField(fieldColumn, theme, "New album name", newName);
        maker.addView(fieldColumn, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView problem = new FlushText(this);
        problem.setTextColor(theme.bad);
        problem.setTextSize(12);
        problem.setVisibility(View.GONE);
        Button create = primaryButton(theme, "Create");
        Runnable createIt = () -> {
            String typed = newName.getText().toString().trim();
            String refusal = library.playlists().load().nameProblem(typed, null);
            if (refusal != null) {
                problem.setText(PictureLibrary.capitalise(refusal));
                problem.setVisibility(View.VISIBLE);
                return;
            }
            hideKeyboard(newName);
            changePlaylists(edited -> edited.create(library.playlists().newId(), typed,
                    System.currentTimeMillis()));
        };
        create.setOnClickListener(view -> createIt.run());
        newName.setOnEditorActionListener((view, actionId, event) -> {
            createIt.run();
            return true;
        });
        addBesideBox(maker, create);
        group.addView(maker, matchWrapClose());
        group.addView(problem, matchWrapClose());
    }


    private LinearLayout playlistRow(KioskTheme theme, PlaylistDocument.Playlist playlist) {
        int pictures = playlist.items.size();
        String countText = pictures + (pictures == 1 ? " picture" : " pictures");
        LinearLayout row = glyphRow(theme, R.drawable.ic_screensaver, playlist.name,
                countText + (playlist.active ? " · Ambient plays this album" : ""), null, null, false,
                widthClass() != 2);
        if (playlist.active) {
            TextView count = (TextView) row.getChildAt(1).getTag();
            SpannableString styled = new SpannableString(countText + " · Ambient plays this album");
            styled.setSpan(new android.text.style.ForegroundColorSpan(theme.ok),
                    countText.length() + 3, styled.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            count.setText(styled);
        }
        return row;
    }

    private RadioGroup addAlbumPick(LinearLayout group, KioskTheme theme) {
        group.removeAllViews();
        PlaylistDocument document = PictureLibrary.get(this).playlists().load();
        RadioGroup albums = new RadioGroup(this);
        radioChoice(theme, albums, "No album", "");
        for (PlaylistDocument.Playlist album : document.all()) {
            radioChoice(theme, albums, album.name, album.name);
        }
        PlaylistDocument.Playlist playing = document.active();
        checkRadioIfChanged(albums, playing == null ? "" : playing.name);
        albums.setOnCheckedChangeListener((radios, checkedId) -> {
            View checked = radios.findViewById(checkedId);
            KioskService service = KioskService.liveService();
            if (checked == null || service == null || syncingLiveControls) {
                return;
            }
            String refused = service.setScreensaverPlaylist((String) checked.getTag());
            if (refused != null) {
                Toast.makeText(this, "Not changed: " + refused + ".", Toast.LENGTH_LONG).show();
            }
        });
        group.addView(albums, matchWrapClose());
        Button gallery = textButtonOnward(theme, "Edit in Gallery");
        gallery.setOnClickListener(view -> showGalleryPage());
        group.addView(buttonRow(gallery), matchWrap());
        return albums;
    }

    private LinearLayout galleryCard() {
        KioskTheme theme = currentTheme();
        LinearLayout card = sectionBody(theme);
        List<PlaylistDocument.Playlist> albums = PictureLibrary.get(this).playlists().load().all();
        if (albums.isEmpty()) {
            card.addView(paneNote(theme, "No albums yet.", false), matchWrapClose());
        }
        for (int index = 0; index < albums.size(); index++) {
            PlaylistDocument.Playlist album = albums.get(index);
            LinearLayout row = playlistRow(theme, album);
            row.setOnClickListener(view -> editPlaylist(album));
            addListRow(card, theme, row, index == 0);
        }
        Button open = textButtonOnward(theme, "Open Gallery");
        open.setOnClickListener(view -> showGalleryPage());
        card.addView(buttonRow(open), matchWrap());
        return card;
    }

    private void showGalleryPage() {
        currentScreen = this::showGalleryPage;
        LinearLayout page = subPage("Gallery", this::showSettings);
        KioskTheme theme = currentTheme();
        LinearLayout albums = card(theme, "Albums");
        LinearLayout albumRows = new LinearLayout(this);
        albumRows.setOrientation(LinearLayout.VERTICAL);
        albums.addView(albumRows, matchWrapClose());
        addPlaylistRows(albumRows, theme);
        LinearLayout pictures = card(theme, "Pictures");
        LinearLayout open = glyphRow(theme, R.drawable.ic_folder, "Browse pictures",
                PictureLibrary.get(this).uploadCount() + " added here",
                null, () -> {
                    PlaylistDraft draft = new PlaylistDraft();
                    draft.gallery = true;
                    showPlaylistPage(draft);
                }, false);
        addListRow(pictures, theme, open, true);
        addListRow(pictures, theme, glyphRow(theme, R.drawable.ic_upload, "Add pictures",
                "In the web admin", null, null, true), false);
        page.addView(cardGrid(theme, java.util.Arrays.<View>asList(albums, pictures)),
                matchWrap());
        setContentView(scrollPage(theme, page));
    }

    private void showPicturePage(String uri, Runnable back) {
        currentScreen = () -> showPicturePage(uri, back);
        PictureLibrary library = PictureLibrary.get(this);
        String label = library.displayPath(uri);
        LinearLayout page = subPage(label.substring(label.lastIndexOf('/') + 1), back);
        KioskTheme theme = currentTheme();
        LinearLayout pictureCard = card(theme, null);
        ImageView picture = new ImageView(this);
        picture.setAdjustViewBounds(true);
        picture.setScaleType(ImageView.ScaleType.FIT_CENTER);
        pictureCard.addView(picture, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(320)));
        library.run(() -> {
            android.graphics.Bitmap large = library.preview(uri, 1280);
            library.onMain(() -> {
                if (large != null && picture.isAttachedToWindow()) {
                    picture.setImageBitmap(large);
                }
            });
        });

        LinearLayout about = card(theme, "Credit");
        EditText caption = proseInput(theme, library.captions().getOrDefault(uri, ""));
        caption.setFilters(new android.text.InputFilter[] {
                new android.text.InputFilter.LengthFilter(200)});
        caption.setHint(PictureSources.creditFromLabel(label));
        addField(about, theme, "Name for the credit", caption);
        boolean off = library.hiddenCredits().contains(uri);
        Button saveCaption = primaryButton(theme, "Save");
        saveCaption.setOnClickListener(view -> {
            hideKeyboard(caption);
            saveCredit(uri, caption.getText().toString().trim(), () -> { });
            Toast.makeText(this, "Saved", Toast.LENGTH_SHORT).show();
        });
        about.addView(buttonRow(saveCaption), matchWrap());
        Button credit = textButton(theme, off ? "Show credits" : "Hide credits");
        credit.setOnClickListener(view -> library.run(() -> {
            String refusal = library.setCreditHidden(uri, !off);
            library.onMain(() -> afterPictureChange(refusal));
        }));
        about.addView(buttonRow(credit), matchWrap());

        PlaylistDocument document = library.playlists().load();
        LinearLayout inAlbums = card(theme, "In albums");
        RadioGroup others = new RadioGroup(this);
        boolean any = false;
        for (PlaylistDocument.Playlist album : document.all()) {
            if (album.items.contains(uri)) {
                any = true;
                ImageButton out = iconButton(theme, R.drawable.ic_remove_circle,
                        "Take out of " + album.name);
                out.setOnClickListener(view -> library.run(() -> {
                    String refusal = library.selectPicture(album.id, uri, false);
                    library.onMain(() -> afterPictureChange(refusal));
                }));
                addListRow(inAlbums, theme, glyphRow(theme, R.drawable.ic_screensaver,
                        album.name, null, out, null, false, false), inAlbums.getChildCount() <= 1);
            } else {
                radioChoice(theme, others, album.name, album.id);
            }
        }
        if (!any) {
            inAlbums.addView(paneNote(theme, "In no album.", false), matchWrapClose());
        }
        if (others.getChildCount() > 0) {
            inAlbums.addView(fieldCaption(theme, "Add to album"), matchWrapClose());
            inAlbums.addView(others, matchWrapClose());
            Button add = tonalButton(theme, "Add to album");
            add.setOnClickListener(view -> {
                View checked = others.findViewById(others.getCheckedRadioButtonId());
                if (checked == null) {
                    Toast.makeText(this, "Pick an album first.", Toast.LENGTH_SHORT).show();
                    return;
                }
                String album = (String) checked.getTag();
                library.run(() -> {
                    String refusal = library.selectPicture(album, uri, true);
                    library.onMain(() -> afterPictureChange(refusal));
                });
            });
            inAlbums.addView(buttonRow(add), matchWrap());
        }

        java.util.List<String> users = library.usersOf(uri, document);
        LinearLayout usedBy = card(theme, "Used by");
        if (users.isEmpty()) {
            usedBy.addView(paneNote(theme, "Nothing.", false), matchWrapClose());
        }
        for (String user : users) {
            TextView line = new FlushText(this);
            line.setText(user);
            line.setTextColor(theme.text);
            line.setTextSize(16);
            line.setMinHeight(dp(40));
            usedBy.addView(line, matchWrapClose());
        }
        if (library.isUpload(uri)) {
            Button delete = dangerOutlinedButton(theme, "Delete");
            delete.setOnClickListener(view -> confirmDelete(
                    label.substring(label.lastIndexOf('/') + 1),
                    (users.isEmpty() ? "" : "Used by " + String.join(", ", users) + ". ")
                            + "The picture leaves every album.",
                    () -> library.run(() -> {
                        String refusal = library.deleteLocal(uri);
                        library.onMain(() -> {
                            KioskService.publishTelemetrySoon(this);
                            if (refusal != null) {
                                Toast.makeText(this, PictureLibrary.capitalise(refusal),
                                        Toast.LENGTH_LONG).show();
                            }
                            back.run();
                        });
                    }), () -> showPicturePage(uri, back)));
            usedBy.addView(buttonRow(delete), matchWrap());
        } else {
            usedBy.addView(paneNote(theme, "This panel's own picture: never deleted here.",
                    false), matchWrapClose());
        }
        page.addView(cardGrid(theme, java.util.Arrays.<View>asList(pictureCard, about,
                inAlbums, usedBy)), matchWrap());
        setContentView(scrollPage(theme, page));
    }

    private void afterPictureChange(String refusal) {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        if (refusal != null) {
            Toast.makeText(this, PictureLibrary.capitalise(refusal), Toast.LENGTH_LONG).show();
        }
        KioskService.publishTelemetrySoon(this);
        if (currentScreen != null) {
            redrawInPlace(currentScreen);
        }
    }

    private void editPlaylist(PlaylistDocument.Playlist playlist) {
        PlaylistDraft draft = new PlaylistDraft();
        draft.id = playlist.id;
        draft.name = playlist.name;
        draft.items.addAll(playlist.items);
        showPlaylistPage(draft);
    }

    /**
     * Not an AlertDialog: on Android 8 a system dialog ends the immersive mode, and a navigation
     * bar appears on a locked kiosk.
     */
    private void showConfirm(String title, String message, String confirmLabel,
            boolean destructive, Runnable onConfirm, Runnable onCancel) {
        KioskTheme theme = currentTheme();
        enterImmersiveMode();
        LinearLayout page = pageColumn(theme);
        page.addView(pageHeading(theme, title, ""), matchWrap());
        pendingBack = onCancel;
        LinearLayout box = card(theme, null);
        TextView text = new FlushText(this);
        text.setTextColor(theme.text);
        text.setTextSize(16);
        text.setText(message);
        box.addView(text, matchWrapClose());
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.addView(box, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        page.addView(column, singlePanelParams());
        Button keep = textButton(theme, "Cancel");
        keep.setOnClickListener(view -> onCancel.run());
        Button go = destructive ? dangerButton(theme, confirmLabel)
                : primaryButton(theme, confirmLabel);
        go.setOnClickListener(view -> onConfirm.run());
        column.addView(fittingButtonRow(keep, go), matchWrap());
        setContentView(scrollPage(theme, page));
        currentScreen = () ->
                showConfirm(title, message, confirmLabel, destructive, onConfirm, onCancel);
    }

    private void showMenu(KioskTheme theme, View anchor, String[] labels, Runnable[] actions) {
        android.widget.ListPopupWindow menu = new android.widget.ListPopupWindow(this);
        menu.setAnchorView(anchor);
        menu.setModal(true);
        menu.setBackgroundDrawable(theme.panel(theme.cardHigh, dp(4)));
        menu.setContentWidth(dp(224));
        menu.setAdapter(new android.widget.ArrayAdapter<String>(this, 0, labels) {
            @Override
            public View getView(int position, View reuse, ViewGroup parentGroup) {
                TextView item = reuse instanceof TextView ? (TextView) reuse
                        : new FlushText(KioskActivity.this);
                item.setText(labels[position]);
                item.setTextSize(16);
                item.setTextColor(theme.text);
                item.setSingleLine(true);
                item.setGravity(Gravity.CENTER_VERTICAL);
                item.setMinHeight(dp(48));
                item.setPadding(dp(16), 0, dp(16), 0);
                return item;
            }
        });
        menu.setOnItemClickListener((list, item, position, id) -> {
            menu.dismiss();
            actions[position].run();
        });
        menu.show();
    }

    private void confirmRemove(String title, String consequence, Runnable onRemove) {
        confirmKeepingScreen(title, consequence, "Remove", true, onRemove);
    }

    private void confirmKeepingScreen(String title, String message, String confirmLabel,
            boolean destructive, Runnable onConfirm) {
        ViewGroup content = findViewById(android.R.id.content);
        View shown = content != null && content.getChildCount() > 0 ? content.getChildAt(0) : null;
        Runnable screen = currentScreen;
        Runnable back = pageBack;
        int width = widthClass();
        showConfirm(title, message, confirmLabel, destructive, onConfirm, () -> {
            if (shown != null && widthClass() == width) {
                pendingBack = back;
                setContentView(shown);
                currentScreen = screen;
            } else if (screen != null) {
                screen.run();
            } else {
                showConfiguration(KioskConfig.load(this));
            }
        });
    }

    private void confirmDelete(String name, String consequence, Runnable onDelete,
            Runnable onCancel) {
        String quoted = "\"" + name + "\"";
        showConfirm("Delete " + quoted + "?",
                quoted + " will be deleted." + (consequence == null ? "" : " " + consequence),
                "Delete", true, onDelete, onCancel);
    }

    private void confirmDeletePlaylist(PlaylistDocument.Playlist playlist, Runnable back) {
        confirmDelete(playlist.name,
                playlist.active
                        ? "The album is in use: Ambient will have no album. The pictures stay."
                        : "The pictures stay.",
                () -> {
                    showGalleryPage();
                    changePlaylists(document -> {
                        document.delete(playlist.id);
                        return null;
                    });
                },
                back);
    }

    private void changePlaylists(java.util.function.Function<PlaylistDocument, String> change) {
        PictureLibrary library = PictureLibrary.get(this);
        library.run(() -> {
            final String said = library.editPlaylists(change);
            library.onMain(() -> {
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                if (said != null) {
                    Toast.makeText(this, PictureLibrary.capitalise(said), Toast.LENGTH_LONG).show();
                }
                KioskService.publishTelemetrySoon(this);
                if (currentScreen != null) {
                    redrawInPlace(currentScreen);
                }
            });
        });
    }

    private void requestPicturePermission() {
        try {
            requestPermissions(PictureBrowser.permissionsToRequest(), REQUEST_PICTURE_READ);
        } catch (RuntimeException refused) {
            Log.w(TAG, "Cannot ask for the picture permission", refused);
            Toast.makeText(this, "This device would not show the permission request.",
                    Toast.LENGTH_LONG).show();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] granted) {
        super.onRequestPermissionsResult(requestCode, permissions, granted);
        if (requestCode == REQUEST_SENSOR_PERMISSION) {
            Sensors.Def def = Sensors.byId(permissionAskedFor == null ? "" : permissionAskedFor);
            permissionAskedFor = null;
            boolean allowed = true;
            for (int answer : granted) {
                allowed &= answer == android.content.pm.PackageManager.PERMISSION_GRANTED;
            }
            if (def != null && allowed && granted.length > 0) {
                KioskConfig.edit(this).sensorEnabled(def.id, true).apply();
            }
            if (def != null) {
                boolean blocked = false;
                for (int index = 0; index < granted.length && index < permissions.length; index++) {
                    if (granted[index] != android.content.pm.PackageManager.PERMISSION_GRANTED
                            && !shouldShowRequestPermissionRationale(permissions[index])) {
                        blocked = true;
                    }
                }
                KioskConfig.storageContext(this).getSharedPreferences(UI_PREFERENCES, MODE_PRIVATE)
                        .edit().putBoolean("permission_blocked_" + def.id, blocked).apply();
            }
            KioskService.refreshSensorsSoon(this);
            if (currentScreen != null && configurationVisible) {
                mainHandler.postDelayed(() -> redrawInPlace(currentScreen), 400);
            }
            return;
        }
        if (requestCode == REQUEST_SCAN_CAMERA) {
            boolean blocked = granted.length > 0
                    && granted[0] != android.content.pm.PackageManager.PERMISSION_GRANTED
                    && !shouldShowRequestPermissionRationale(android.Manifest.permission.CAMERA);
            KioskConfig.storageContext(this).getSharedPreferences(UI_PREFERENCES, MODE_PRIVATE)
                    .edit().putBoolean("permission_blocked_" + Sensors.CAMERA.id, blocked).apply();
            if (currentScreen != null && configurationVisible) {
                redrawInPlace(currentScreen);
            }
            return;
        }
        if (requestCode != REQUEST_PICTURE_READ) {
            return;
        }
        PictureLibrary library = PictureLibrary.get(this);
        library.browser().refresh();
        library.forgetLocalCount();
        // Judged by what the browser can now do: Android 14's "Select photos" grants the second
        // permission asked for and denies the first.
        boolean allowed = library.browser().canReadStorage();
        Toast.makeText(this, allowed
                ? "Muralis can read this panel's pictures now."
                : PictureLibrary.OWN_PICTURES_NEED_PERMISSION,
                Toast.LENGTH_LONG).show();
        if (currentScreen != null && configurationVisible) {
            redrawInPlace(currentScreen);
        }
    }

    private static final class PlaylistDraft {
        String id;
        String name = "";
        final List<String> items = new ArrayList<>();
        String folder;
        int offset;
        int pageSize = PictureBrowser.DEFAULT_PAGE_SIZE;
        boolean edited;
        boolean gallery;
    }

    private PlaylistDraft playlistDraft;

    private final class Pane {
        final LinearLayout card;
        final TextView heading;
        final LinearLayout head;
        final LinearLayout body;

        Pane(KioskTheme theme, String title) {
            card = card(theme, null);
            head = new LinearLayout(KioskActivity.this);
            head.setOrientation(LinearLayout.HORIZONTAL);
            head.setGravity(Gravity.CENTER_VERTICAL);
            heading = cardTitle(theme, title);
            head.addView(heading, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            card.addView(head, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            body = new LinearLayout(KioskActivity.this);
            body.setOrientation(LinearLayout.VERTICAL);
            card.addView(body, matchWrapClose());
        }

        void trailing(View control) {
            while (head.getChildCount() > 1) {
                head.removeViewAt(1);
            }
            if (control != null) {
                LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                params.topMargin = -dp(8);
                params.bottomMargin = -dp(8);
                head.addView(control, params);
            }
        }

        void title(String title) {
            heading.setText(title);
        }

        void clear() {
            body.removeAllViews();
        }
    }

    private final class PlaylistPage {
        final PlaylistDraft draft;
        final KioskTheme theme;
        final Pane folders;
        final Pane pictures;
        final Pane selected;
        final java.util.Map<String, CheckBox> boxes = new java.util.LinkedHashMap<>();
        /** Looked up once on the worker: it is two MediaStore queries per picture. */
        final java.util.Map<String, String> paths = new java.util.HashMap<>();
        boolean syncing;
        CheckBox selectAll;
        TextView selectAllWords;
        android.graphics.drawable.Drawable selectAllDefault;
        PictureBrowser.Page listing;
        List<PictureBrowser.Folder> tree = new ArrayList<>();
        final java.util.Set<String> expanded = new java.util.HashSet<>();
        final java.util.Set<String> parents = new java.util.HashSet<>();
        boolean treeSeeded;
        int uploadCount;
        String treeProblem;

        PlaylistPage(PlaylistDraft draft, KioskTheme theme) {
            this.draft = draft;
            this.theme = theme;
            folders = new Pane(theme, "Folders");
            pictures = new Pane(theme, "Content");
            selected = new Pane(theme, "In this album");
        }

        boolean gone() {
            return playlistPage != this || !folders.body.isAttachedToWindow();
        }
    }

    private PlaylistPage playlistPage;

    private void showPlaylistPage(PlaylistDraft draft) {
        playlistDraft = draft;
        stopScreensaver("choosing pictures");
        destroyWebView();
        configurationVisible = true;
        recorderVisible = false;
        wizardVisible = false;
        publishOperatorScreenState();
        setDashboardFullscreen(true);
        applyKioskPolicy();
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        enterImmersiveMode();
        KioskTheme theme = currentTheme();
        LinearLayout page = pageColumn(theme);
        PlaylistPage screen = new PlaylistPage(draft, theme);
        playlistPage = screen;
        page.addView(draft.gallery ? pageHeading(theme, "Pictures", null, this::showGalleryPage)
                : playlistHeading(screen), matchWrap());
        paintViewButton(screen);
        if (draft.gallery) {
            page.addView(cardGrid(theme, java.util.Arrays.<View>asList(
                    screen.folders.card, screen.pictures.card)), matchWrap());
            setContentView(scrollPage(theme, page));
            currentScreen = () -> showPlaylistPage(draft);
            screen.folders.body.addView(paneNote(theme, "Add pictures in the web admin.", false),
                    matchWrapClose());
            loadFolderPane(screen);
            loadPicturePane(screen);
            return;
        }
        page.addView(cardGrid(theme, java.util.Arrays.<View>asList(
                screen.folders.card, screen.pictures.card, screen.selected.card)), matchWrap());

        Button save = primaryButton(theme, "Save");
        save.setOnClickListener(view -> savePlaylist(draft));
        Button delete = null;
        if (draft.id != null) {
            delete = dangerOutlinedButton(theme, "Delete");
            delete.setOnClickListener(view -> {
                PictureLibrary library = PictureLibrary.get(this);
                // The answer comes back only to the page that asked: after a Cancel or Back
                // meanwhile it would ask over the Ambient page.
                final Runnable asking = currentScreen;
                library.run(() -> {
                    PlaylistDocument.Playlist stored = library.playlists().load().byId(draft.id);
                    library.onMain(() -> {
                        if (isFinishing() || isDestroyed() || currentScreen != asking) {
                            return;
                        }
                        if (stored == null) {
                            showNotice("Not done", "\"" + draft.name + "\" is already gone.",
                                    this::showGalleryPage);
                            return;
                        }
                        confirmDeletePlaylist(stored, () -> showPlaylistPage(draft));
                    });
                });
            });
        }
        page.addView(editorButtonRow(save, delete), matchWrap());

        setContentView(scrollPage(theme, page));
        currentScreen = () -> showPlaylistPage(draft);

        screen.folders.body.addView(
                paneNote(theme, "Reading this panel's pictures...", false), matchWrapClose());
        loadFolderPane(screen);
        loadPicturePane(screen);
        paintSelectedPane(screen);
    }

    private LinearLayout playlistHeading(PlaylistPage screen) {
        KioskTheme theme = screen.theme;
        PlaylistDraft draft = screen.draft;
        PictureLibrary library = PictureLibrary.get(this);
        LinearLayout heading = new LinearLayout(this);
        heading.setOrientation(LinearLayout.VERTICAL);

        TextView title = titleText(theme, draft.name.isEmpty() ? "New album" : draft.name);
        ImageButton pencil = iconButton(theme, R.drawable.ic_pencil, "Rename this album");
        LinearLayout shown = pageHeading(theme, title,
                draft.id == null ? "Name the album, then pick the pictures"
                        : "Change which pictures the album shows", pencil,
                () -> leavePlaylistPage(draft), null);

        LinearLayout editor = new LinearLayout(this);
        editor.setOrientation(LinearLayout.VERTICAL);
        editor.setVisibility(View.GONE);
        LinearLayout boxRow = new LinearLayout(this);
        boxRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout nameColumn = new LinearLayout(this);
        nameColumn.setOrientation(LinearLayout.VERTICAL);
        EditText name = proseInput(theme, draft.name);
        name.setTextSize(20);
        addField(nameColumn, theme, "Album name", name);
        boxRow.addView(nameColumn, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button keep = primaryButton(theme, "Save");
        Button drop = textButton(theme, "Cancel");
        addBesideBox(boxRow, keep, drop);
        TextView problem = new FlushText(this);
        problem.setTextColor(theme.bad);
        problem.setTextSize(12);
        problem.setVisibility(View.GONE);
        editor.addView(boxRow, matchWrapClose());
        editor.addView(problem, matchWrapClose());
        heading.addView(shown, matchWrapClose());
        heading.addView(editor, matchWrapClose());

        Runnable open = () -> {
            name.setText(draft.name);
            name.setSelection(name.getText().length());
            problem.setVisibility(View.GONE);
            shown.setVisibility(View.GONE);
            editor.setVisibility(View.VISIBLE);
            name.requestFocus();
            showKeyboard(name);
        };
        Runnable close = () -> {
            hideKeyboard(name);
            editor.setVisibility(View.GONE);
            shown.setVisibility(View.VISIBLE);
        };
        pencil.setOnClickListener(view -> open.run());
        drop.setOnClickListener(view -> close.run());
        keep.setOnClickListener(view -> {
            String typed = name.getText().toString().trim();
            String refusal = library.playlists().load().nameProblem(typed, draft.id);
            if (refusal != null) {
                problem.setText(PictureLibrary.capitalise(refusal));
                problem.setVisibility(View.VISIBLE);
                return;
            }
            draft.name = typed;
            draft.edited = true;
            title.setText(typed);
            close.run();
        });
        if (draft.id == null && draft.name.isEmpty()) {
            open.run();
        }
        return heading;
    }

    private String openFolderName(PlaylistDraft draft) {
        return draft.folder == null ? "Pictures"
                : PictureBrowser.UPLOADS.equals(draft.folder) ? "Added here"
                : draft.folder.isEmpty() ? "Internal storage" : trimSlash(draft.folder);
    }

    private void paintWhere(PlaylistPage screen) {
        TextView where = new FlushText(this);
        where.setText(openFolderName(screen.draft));
        where.setTextColor(screen.theme.subtext);
        where.setTextSize(14);
        where.setTypeface(MEDIUM);
        where.setPadding(0, 0, 0, dp(4));
        screen.pictures.body.addView(where, matchWrapClose());
    }

    private static String trimSlash(String path) {
        return path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
    }

    private TextView paneNote(KioskTheme theme, String text, boolean bad) {
        TextView note = new FlushText(this);
        note.setTextColor(bad ? theme.bad : theme.subtext);
        note.setTextSize(12);
        note.setText(text);
        return note;
    }

    private void loadFolderPane(PlaylistPage screen) {
        PictureLibrary library = PictureLibrary.get(this);
        library.run(() -> {
            List<PictureBrowser.Folder> tree = library.browser().folders();
            int uploads = library.uploadCount();
            String problem = library.browser().problem();
            library.onMain(() -> {
                if (screen.gone()) {
                    return;
                }
                screen.tree = tree;
                screen.uploadCount = uploads;
                screen.treeProblem = library.browsesOwnStorage() || problem == null ? problem
                        : PictureLibrary.OWN_PICTURES_NEED_PERMISSION;
                paintFolderPane(screen);
            });
        });
    }

    private void paintFolderPane(PlaylistPage screen) {
        seedTree(screen);
        screen.folders.trailing(screen.tree.isEmpty() ? null : collapseAllButton(screen));
        screen.folders.clear();
        screen.folders.body.addView(folderRow(screen, "Added here",
                PictureBrowser.UPLOADS, 0, screen.uploadCount, false, false), matchWrapClose());
        if (screen.tree.isEmpty()) {
            screen.folders.body.addView(paneNote(screen.theme,
                    screen.treeProblem != null ? screen.treeProblem
                            : "No pictures on this panel yet.",
                    screen.treeProblem != null), matchWrapClose());
            return;
        }
        for (PictureBrowser.Folder folder : screen.tree) {
            if (!folderShown(screen, folder.path)) {
                continue;
            }
            screen.folders.body.addView(folderRow(screen, folder.name, folder.path, folder.depth,
                    folder.pictures, screen.parents.contains(folder.path),
                    screen.expanded.contains(folder.path)), matchWrapClose());
        }
    }

    private void seedTree(PlaylistPage screen) {
        if (screen.treeSeeded || screen.tree.isEmpty()) {
            return;
        }
        screen.treeSeeded = true;
        for (PictureBrowser.Folder folder : screen.tree) {
            if (!folder.path.isEmpty()) {
                screen.parents.add(PictureBrowser.parentOf(folder.path));
            }
        }
        screen.expanded.add("");
        String walk = screen.draft.folder;
        while (walk != null && !walk.isEmpty() && !PictureBrowser.UPLOADS.equals(walk)) {
            walk = PictureBrowser.parentOf(walk);
            screen.expanded.add(walk);
        }
    }

    private boolean folderShown(PlaylistPage screen, String path) {
        String walk = path;
        while (!walk.isEmpty()) {
            walk = PictureBrowser.parentOf(walk);
            if (!screen.expanded.contains(walk)) {
                return false;
            }
        }
        return true;
    }

    private boolean treeAllExpanded(PlaylistPage screen) {
        return screen.expanded.containsAll(screen.parents);
    }

    private ImageButton collapseAllButton(PlaylistPage screen) {
        boolean all = treeAllExpanded(screen);
        ImageButton button = iconButton(screen.theme,
                all ? R.drawable.ic_unfold_less : R.drawable.ic_unfold_more,
                all ? "Close every folder" : "Open every folder");
        button.setOnClickListener(view -> {
            if (all) {
                screen.expanded.clear();
            } else {
                screen.expanded.addAll(screen.parents);
            }
            // The top of the volume stays open: closing it would leave nothing to reach the
            // pictures with.
            screen.expanded.add("");
            paintFolderPane(screen);
        });
        return button;
    }


    private LinearLayout folderRow(PlaylistPage screen, String label, String path, int depth,
            int count, boolean hasChildren, boolean branchOpen) {
        KioskTheme theme = screen.theme;
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(44));
        boolean open = path.equals(screen.draft.folder);
        row.setBackground(theme.ripple(theme.pill(open ? theme.secondaryContainer
                : Color.TRANSPARENT), theme.pill(Color.WHITE), theme.text));
        row.setPadding(dp(4) + dp(20) * Math.min(depth, 6), 0, dp(8), 0);
        if (hasChildren) {
            ImageButton caret = new ImageButton(this);
            caret.setImageResource(R.drawable.ic_expand_more);
            caret.setImageTintList(ColorStateList.valueOf(open ? theme.onSecondaryContainer
                    : theme.subtext));
            caret.setRotation(branchOpen ? 0f : -90f);
            caret.setScaleType(ImageView.ScaleType.CENTER);
            caret.setBackground(theme.ripple(new android.graphics.drawable.ColorDrawable(
                    Color.TRANSPARENT), theme.pill(Color.WHITE), theme.text));
            caret.setContentDescription((branchOpen ? "Close " : "Open ") + label);
            caret.setOnClickListener(view -> {
                if (!screen.expanded.remove(path)) {
                    screen.expanded.add(path);
                }
                paintFolderPane(screen);
            });
            row.addView(caret, new LinearLayout.LayoutParams(dp(32), dp(40)));
        } else {
            row.addView(new View(this), new LinearLayout.LayoutParams(dp(32), dp(1)));
        }
        ImageView glyph = new ImageView(this);
        glyph.setImageResource(PictureBrowser.UPLOADS.equals(path) ? R.drawable.ic_upload
                : path.isEmpty() ? R.drawable.ic_storage : R.drawable.ic_folder);
        glyph.setImageTintList(ColorStateList.valueOf(open ? theme.onSecondaryContainer
                : theme.subtext));
        LinearLayout.LayoutParams glyphParams = new LinearLayout.LayoutParams(dp(24), dp(24));
        glyphParams.rightMargin = dp(12);
        row.addView(glyph, glyphParams);
        TextView text = new FlushText(this);
        text.setText(label);
        text.setTextColor(open ? theme.onSecondaryContainer : theme.text);
        text.setTypeface(open ? MEDIUM : Typeface.DEFAULT);
        text.setTextSize(14);
        text.setSingleLine(true);
        text.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        row.addView(text, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView number = new FlushText(this);
        number.setText(String.valueOf(count));
        number.setTextSize(11);
        number.setTypeface(MEDIUM);
        number.setGravity(Gravity.CENTER);
        number.setMinWidth(dp(16));
        number.setPadding(dp(4), 0, dp(4), 0);
        if (count == 0) {
            number.setTextColor(theme.subtext);
        } else {
            number.setTextColor(theme.text);
            number.setBackground(theme.pill(theme.surfaceAlt));
        }
        LinearLayout.LayoutParams numberParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(16));
        numberParams.leftMargin = dp(8);
        row.addView(number, numberParams);
        row.setOnClickListener(view -> {
            if (hasChildren) {
                if (path.equals(screen.draft.folder) && screen.expanded.contains(path)) {
                    screen.expanded.remove(path);
                } else {
                    screen.expanded.add(path);
                }
            }
            openFolder(screen, path);
        });
        return row;
    }

    private void openFolder(PlaylistPage screen, String path) {
        if (path.equals(screen.draft.folder)) {
            paintFolderPane(screen);
            return;
        }
        screen.draft.folder = path;
        screen.draft.offset = 0;
        paintFolderPane(screen);
        loadPicturePane(screen);
    }

    private void loadPicturePane(PlaylistPage screen) {
        PlaylistDraft draft = screen.draft;
        screen.pictures.clear();
        screen.boxes.clear();
        if (draft.folder == null) {
            screen.pictures.body.addView(paneNote(screen.theme, "Pick a folder to begin.", false),
                    matchWrapClose());
            return;
        }
        paintWhere(screen);
        screen.pictures.body.addView(paneNote(screen.theme, "Reading...", false), matchWrapClose());
        final String folder = draft.folder;
        final int offset = draft.offset;
        final int size = draft.pageSize;
        PictureLibrary library = PictureLibrary.get(this);
        library.run(() -> {
            PictureBrowser.Page listing = PictureBrowser.UPLOADS.equals(folder)
                    ? library.uploads(offset, size)
                    : library.browser().pictures(folder, offset, size);
            library.onMain(() -> {
                if (screen.gone() || !folder.equals(draft.folder) || offset != draft.offset
                        || size != draft.pageSize) {
                    return;
                }
                screen.listing = listing;
                screen.pictures.clear();
                paintWhere(screen);
                paintPicturePane(screen, listing);
            });
        });
    }


    private void paintPicturePane(PlaylistPage screen, PictureBrowser.Page listing) {
        KioskTheme theme = screen.theme;
        PlaylistDraft draft = screen.draft;
        if (listing.problem != null) {
            screen.pictures.body.addView(paneNote(theme, listing.problem, true), matchWrapClose());
            return;
        }
        if (listing.entries.isEmpty()) {
            screen.pictures.body.addView(
                    paneNote(theme, "No pictures directly in this folder.", false),
                    matchWrapClose());
            return;
        }
        String view = KioskConfig.pictureViewOf(this);
        boolean tiles = PictureBrowser.VIEW_SMALL.equals(view) || PictureBrowser.VIEW_BIG.equals(view);
        if (!draft.gallery) {
            screen.pictures.body.addView(selectAllRow(screen, listing), matchWrapClose());
        }
        if (tiles) {
            paintTiles(screen, listing, PictureBrowser.VIEW_BIG.equals(view));
        } else {
            boolean details = PictureBrowser.VIEW_DETAILS.equals(view);
            for (int index = 0; index < listing.entries.size(); index++) {
                PictureBrowser.Entry entry = listing.entries.get(index);
                screen.pictures.body.addView(pictureRow(screen, entry, details),
                        new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT));
                if (index < listing.entries.size() - 1) {
                    View rule = new View(this);
                    rule.setBackgroundColor(theme.outlineVariant);
                    screen.pictures.body.addView(rule, new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
                }
            }
        }
        if (listing.available > listing.entries.size()) {
            LinearLayout pager = new LinearLayout(this);
            pager.setOrientation(LinearLayout.HORIZONTAL);
            pager.setGravity(Gravity.CENTER_VERTICAL);
            ImageButton previous = iconButton(theme, R.drawable.ic_chevron_left, "Previous page");
            previous.setEnabled(draft.offset > 0);
            previous.setAlpha(draft.offset > 0 ? 1f : 0.38f);
            previous.setOnClickListener(v -> {
                draft.offset = Math.max(0, draft.offset - draft.pageSize);
                loadPicturePane(screen);
            });
            pager.addView(previous, new LinearLayout.LayoutParams(dp(48), dp(48)));
            TextView count = paneNote(theme, (draft.offset + 1) + " to "
                    + (draft.offset + listing.entries.size()) + " of " + listing.available, false);
            count.setTextSize(14);
            count.setGravity(Gravity.CENTER);
            pager.addView(count, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            ImageButton next = iconButton(theme, R.drawable.ic_chevron_right, "Next page");
            next.setEnabled(listing.more);
            next.setAlpha(listing.more ? 1f : 0.38f);
            next.setOnClickListener(v -> {
                draft.offset += draft.pageSize;
                loadPicturePane(screen);
            });
            pager.addView(next, new LinearLayout.LayoutParams(dp(48), dp(48)));
            screen.pictures.body.addView(pager, matchWrapClose());
        }
        if (listing.available > PictureBrowser.PAGE_SIZES[0]) {
            screen.pictures.body.addView(pageSizeRow(screen), matchWrapClose());
        }
    }

    private LinearLayout pictureRow(PlaylistPage screen, PictureBrowser.Entry entry,
            boolean details) {
        KioskTheme theme = screen.theme;
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(details ? 72 : 56));
        boolean gallery = screen.draft.gallery;
        CheckBox box = gallery ? null : pictureBox(screen, entry);
        if (box != null) {
            row.addView(box, new LinearLayout.LayoutParams(dp(48), dp(48)));
        }
        if (details) {
            ImageView thumb = thumbnailView(theme, dp(48));
            LinearLayout.LayoutParams thumbParams = new LinearLayout.LayoutParams(dp(48), dp(48));
            thumbParams.rightMargin = dp(12);
            row.addView(thumb, thumbParams);
            loadThumbnail(thumb, entry.uri);
        }
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView name = new FlushText(this);
        name.setText(entry.name);
        name.setTextColor(theme.text);
        name.setTextSize(16);
        name.setSingleLine(true);
        name.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        texts.addView(name);
        if (details && !entry.details().isEmpty()) {
            TextView meta = paneNote(theme, entry.details(), false);
            meta.setTextSize(14);
            meta.setSingleLine(true);
            meta.setEllipsize(android.text.TextUtils.TruncateAt.END);
            texts.addView(meta);
        }
        row.addView(texts, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.setOnClickListener(v -> {
            if (box == null) {
                showPicturePage(entry.uri, () -> showPlaylistPage(screen.draft));
            } else {
                box.toggle();
            }
        });
        if (PictureLibrary.get(this).isUpload(entry.uri)) {
            ImageButton bin = iconButton(theme, R.drawable.ic_trash, "Delete the file");
            bin.setOnClickListener(v -> confirmDeleteUpload(screen, entry));
            row.addView(bin, new LinearLayout.LayoutParams(dp(48), dp(48)));
        }
        return row;
    }

    private CheckBox pictureBox(PlaylistPage screen, PictureBrowser.Entry entry) {
        PlaylistDraft draft = screen.draft;
        CheckBox box = new CheckBox(this);
        box.setChecked(draft.items.contains(entry.uri));
        box.setButtonTintList(selectionTint(screen.theme));
        box.setContentDescription("In the album");
        box.setOnCheckedChangeListener((button, checked) -> {
            if (screen.syncing) {
                return;
            }
            if (checked) {
                if (!draft.items.contains(entry.uri)) {
                    draft.items.add(entry.uri);
                }
            } else {
                draft.items.remove(entry.uri);
            }
            draft.edited = true;
            paintSelectedPane(screen);
            paintSelectAll(screen);
        });
        screen.boxes.put(entry.uri, box);
        return box;
    }

    private void paintTiles(PlaylistPage screen, PictureBrowser.Page listing, boolean big) {
        KioskTheme theme = screen.theme;
        int gap = dp(10);
        int paneWidth = paneWidthPx();
        int minTile = dp(big ? 150 : 96);
        int columns = Math.max(2, (paneWidth + gap) / (minTile + gap));
        int tile = (paneWidth - gap * (columns - 1)) / columns;
        LinearLayout row = null;
        for (int index = 0; index < listing.entries.size(); index++) {
            if (index % columns == 0) {
                row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rowParams.topMargin = index == 0 ? dp(8) : gap;
                screen.pictures.body.addView(row, rowParams);
            }
            PictureBrowser.Entry entry = listing.entries.get(index);
            LinearLayout.LayoutParams tileParams = new LinearLayout.LayoutParams(tile,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            tileParams.leftMargin = index % columns == 0 ? 0 : gap;
            row.addView(tileView(screen, entry, tile, big), tileParams);
        }
    }

    private int paneWidthPx() {
        int room = contentWidthDp();
        int paneDp = getResources().getConfiguration().screenWidthDp >= 840
                ? (room - 16) / 2 : room;
        return dp(paneDp - 32);
    }

    private LinearLayout tileView(PlaylistPage screen, PictureBrowser.Entry entry, int tile,
            boolean big) {
        KioskTheme theme = screen.theme;
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        FrameLayout pic = new FrameLayout(this);
        ImageView thumb = thumbnailView(theme, tile);
        int height = big ? tile * 3 / 4 : tile;
        pic.addView(thumb, new FrameLayout.LayoutParams(tile, height));
        loadThumbnail(thumb, entry.uri);
        CheckBox box = screen.draft.gallery ? null : pictureBox(screen, entry);
        if (box != null) {
            box.setButtonDrawable(R.drawable.check_circle);
            box.setButtonTintList(new ColorStateList(new int[][] {
                    new int[] {android.R.attr.state_checked}, new int[0]},
                    new int[] {theme.accent, Color.WHITE}));
            box.setBackground(theme.pill(Color.argb(0x66, 0x1e, 0x1e, 0x2e)));
            FrameLayout.LayoutParams boxParams = new FrameLayout.LayoutParams(dp(40), dp(40));
            boxParams.gravity = Gravity.TOP | Gravity.START;
            boxParams.leftMargin = dp(2);
            boxParams.topMargin = dp(2);
            pic.addView(box, boxParams);
        }
        if (PictureLibrary.get(this).isUpload(entry.uri)) {
            ImageButton bin = iconButton(theme, R.drawable.ic_trash, "Delete the file");
            bin.setImageTintList(ColorStateList.valueOf(Color.WHITE));
            bin.setBackground(theme.ripple(theme.pill(Color.argb(0x8c, 0x1e, 0x1e, 0x2e)),
                    theme.pill(Color.WHITE), Color.WHITE));
            bin.setPadding(dp(8), dp(8), dp(8), dp(8));
            bin.setOnClickListener(v -> confirmDeleteUpload(screen, entry));
            FrameLayout.LayoutParams binParams = new FrameLayout.LayoutParams(dp(36), dp(36));
            binParams.gravity = Gravity.TOP | Gravity.END;
            binParams.rightMargin = dp(4);
            binParams.topMargin = dp(4);
            pic.addView(bin, binParams);
        }
        pic.setOnClickListener(v -> {
            if (box == null) {
                showPicturePage(entry.uri, () -> showPlaylistPage(screen.draft));
            } else {
                box.toggle();
            }
        });
        column.addView(pic, new LinearLayout.LayoutParams(tile, height));
        TextView name = new FlushText(this);
        name.setText(entry.name);
        name.setTextColor(theme.text);
        name.setTextSize(12);
        name.setSingleLine(true);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        name.setPadding(0, dp(4), 0, 0);
        column.addView(name, new LinearLayout.LayoutParams(tile, ViewGroup.LayoutParams.WRAP_CONTENT));
        if (big && !entry.details().isEmpty()) {
            TextView meta = paneNote(theme, entry.details(), false);
            meta.setTextSize(11);
            meta.setSingleLine(true);
            meta.setEllipsize(android.text.TextUtils.TruncateAt.END);
            column.addView(meta, new LinearLayout.LayoutParams(tile,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        return column;
    }

    private ImageView thumbnailView(KioskTheme theme, int size) {
        ImageView view = new ImageView(this);
        view.setScaleType(ImageView.ScaleType.CENTER_CROP);
        view.setBackground(theme.panel(theme.surfaceAlt, dp(8)));
        view.setClipToOutline(true);
        return view;
    }

    private final android.util.LruCache<String, android.graphics.Bitmap> thumbnails =
            new android.util.LruCache<String, android.graphics.Bitmap>(6 * 1024 * 1024) {
                @Override
                protected int sizeOf(String key, android.graphics.Bitmap value) {
                    return value.getByteCount();
                }
            };

    /**
     * Never into a view that has since been given another picture: the tag says which one it is
     * waiting for.
     */
    private void loadThumbnail(ImageView view, String uri) {
        view.setTag(uri);
        android.graphics.Bitmap known = thumbnails.get(uri);
        if (known != null) {
            view.setImageBitmap(known);
            return;
        }
        view.setImageDrawable(null);
        PictureLibrary library = PictureLibrary.get(this);
        library.run(() -> {
            java.io.File file = library.thumbnail(uri);
            android.graphics.Bitmap bitmap = file == null ? null
                    : android.graphics.BitmapFactory.decodeFile(file.getPath());
            if (bitmap == null) {
                return;
            }
            thumbnails.put(uri, bitmap);
            library.onMain(() -> {
                if (uri.equals(view.getTag()) && view.isAttachedToWindow()) {
                    view.setImageBitmap(bitmap);
                }
            });
        });
    }

    private LinearLayout selectAllRow(PlaylistPage screen, PictureBrowser.Page listing) {
        KioskTheme theme = screen.theme;
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(40));
        CheckBox all = new CheckBox(this);
        all.setButtonTintList(selectionTint(theme));
        all.setContentDescription("Select all on this page");
        all.setOnClickListener(v -> {
            boolean want = all.isChecked();
            for (PictureBrowser.Entry entry : listing.entries) {
                if (want) {
                    if (!screen.draft.items.contains(entry.uri)) {
                        screen.draft.items.add(entry.uri);
                    }
                } else {
                    screen.draft.items.remove(entry.uri);
                }
                tickBox(screen, entry.uri, want);
            }
            screen.draft.edited = true;
            if (screen.draft.items.size() > PlaylistDocument.MAX_PICTURES) {
                Toast.makeText(this, "An album holds at most "
                        + PlaylistDocument.MAX_PICTURES + " pictures.", Toast.LENGTH_LONG).show();
            }
            paintSelectedPane(screen);
            paintSelectAll(screen);
        });
        row.addView(all, new LinearLayout.LayoutParams(dp(48), dp(48)));
        TextView words = paneNote(theme, "", false);
        words.setTextSize(14);
        row.addView(words, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        View rule = new View(this);
        rule.setBackgroundColor(theme.outlineVariant);
        rule.setVisibility(View.VISIBLE);
        LinearLayout wrapper = new LinearLayout(this);
        wrapper.setOrientation(LinearLayout.VERTICAL);
        wrapper.addView(row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        wrapper.addView(rule, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
        screen.selectAll = all;
        screen.selectAllDefault = all.getButtonDrawable();
        screen.selectAllWords = words;
        screen.listing = listing;
        paintSelectAll(screen);
        return wrapper;
    }

    private void paintSelectAll(PlaylistPage screen) {
        if (screen.selectAll == null || screen.listing == null) {
            return;
        }
        int held = 0;
        for (PictureBrowser.Entry entry : screen.listing.entries) {
            if (screen.draft.items.contains(entry.uri)) {
                held++;
            }
        }
        int shown = screen.listing.entries.size();
        boolean all = held == shown && shown > 0;
        boolean some = held > 0 && !all;
        screen.selectAll.setChecked(all);
        // The platform box has no third state, so the dash is a drawable of its own.
        if (some) {
            screen.selectAll.setButtonDrawable(R.drawable.ic_check_indeterminate);
            screen.selectAll.setButtonTintList(ColorStateList.valueOf(screen.theme.accent));
        } else if (screen.selectAll.getButtonDrawable() != screen.selectAllDefault) {
            screen.selectAll.setButtonDrawable(screen.selectAllDefault);
            screen.selectAll.setButtonTintList(selectionTint(screen.theme));
        }
        screen.selectAllWords.setText("Select all"
                + (screen.listing.available > shown ? " on this page" : "")
                + " · " + held + " of " + screen.listing.available + " in the album");
    }

    private void paintViewButton(PlaylistPage screen) {
        String view = KioskConfig.pictureViewOf(this);
        String next = PictureBrowser.nextView(view);
        int glyph = PictureBrowser.VIEW_DETAILS.equals(view) ? R.drawable.ic_view_details
                : PictureBrowser.VIEW_SMALL.equals(view) ? R.drawable.ic_view_small
                : PictureBrowser.VIEW_BIG.equals(view) ? R.drawable.ic_view_big
                : R.drawable.ic_view_list;
        ImageButton button = iconButtonSelected(screen.theme, glyph,
                PictureBrowser.viewLabel(view) + ". Switch to "
                        + PictureBrowser.viewLabel(next).toLowerCase(java.util.Locale.ROOT));
        button.setOnClickListener(v -> {
            KioskConfig.edit(this).pictureView(next).apply();
            paintViewButton(screen);
            if (screen.listing != null && screen.draft.folder != null) {
                screen.boxes.clear();
                screen.pictures.clear();
                paintWhere(screen);
                paintPicturePane(screen, screen.listing);
            } else if (screen.draft.folder != null) {
                loadPicturePane(screen);
            }
        });
        screen.pictures.trailing(button);
    }

    private void confirmDeleteUpload(PlaylistPage screen, PictureBrowser.Entry entry) {
        PlaylistDraft draft = screen.draft;
        confirmDelete(entry.name, "The picture leaves every album.",
                () -> {
                    PictureLibrary library = PictureLibrary.get(this);
                    library.run(() -> {
                        String refusal = library.deleteLocal(entry.uri);
                        library.onMain(() -> {
                            if (isFinishing() || isDestroyed()) {
                                return;
                            }
                            if (refusal != null) {
                                Toast.makeText(this, PictureLibrary.capitalise(refusal),
                                        Toast.LENGTH_LONG).show();
                            } else {
                                draft.items.remove(entry.uri);
                            }
                            KioskService.publishTelemetrySoon(this);
                            showPlaylistPage(draft);
                        });
                    });
                },
                () -> showPlaylistPage(draft));
    }

    private LinearLayout pageSizeRow(PlaylistPage screen) {
        KioskTheme theme = screen.theme;
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(8), 0, 0);
        for (int size : PictureBrowser.PAGE_SIZES) {
            Button choice = size == screen.draft.pageSize
                    ? rowButton(theme, String.valueOf(size), RowColour.MAIN)
                    : rowButton(theme, String.valueOf(size));
            choice.setOnClickListener(view -> {
                screen.draft.pageSize = size;
                screen.draft.offset = 0;
                loadPicturePane(screen);
            });
            LinearLayout.LayoutParams gap = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            gap.rightMargin = dp(8);
            row.addView(choice, gap);
        }
        return row;
    }

    private void tickBox(PlaylistPage screen, String uri, boolean on) {
        CheckBox box = screen.boxes.get(uri);
        if (box == null || box.isChecked() == on) {
            return;
        }
        boolean wasSyncing = screen.syncing;
        screen.syncing = true;
        try {
            box.setChecked(on);
        } finally {
            screen.syncing = wasSyncing;
        }
    }






    private void paintSelectedPane(PlaylistPage screen) {
        KioskTheme theme = screen.theme;
        PlaylistDraft draft = screen.draft;
        // Only this pane's: the heading's name box must keep its keyboard.
        View focused = getCurrentFocus();
        for (android.view.ViewParent up = focused == null ? null : focused.getParent(); up != null;
                up = up.getParent()) {
            if (up == screen.selected.body) {
                hideKeyboard(focused);
                break;
            }
        }
        screen.selected.clear();
        ScreensaverPolicy.Settings saver = KioskConfig.screensaverOf(this);
        screen.selected.trailing(saver.shuffle ? shuffleMark(theme) : null);
        if (draft.items.isEmpty()) {
            screen.selected.body.addView(
                    paneNote(theme, "Nothing picked yet. Open a folder and tick the pictures.",
                            false), matchWrapClose());
            return;
        }
        screen.selected.body.addView(paneNote(theme, draft.items.size()
                + (draft.items.size() == 1 ? " picture" : " pictures"), false), matchWrapClose());
        PictureLibrary library = PictureLibrary.get(this);
        List<String> unnamed = new ArrayList<>();
        List<String> items = new ArrayList<>(draft.items);
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setClipChildren(false);
        screen.selected.body.setClipChildren(false);
        for (int index = 0; index < items.size(); index++) {
            String uri = items.get(index);
            LinearLayout entry = new LinearLayout(this);
            entry.setOrientation(LinearLayout.VERTICAL);
            if (index > 0) {
                View rule = new View(this);
                rule.setBackgroundColor(theme.outlineVariant);
                entry.addView(rule, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
            }
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setPadding(0, dp(10), 0, dp(10));
            entry.addView(row, matchWrapClose());
            ImageView grip = null;
            if (items.size() > 1) {
                grip = new ImageView(this);
                grip.setImageResource(R.drawable.ic_drag_indicator);
                grip.setImageTintList(ColorStateList.valueOf(theme.subtext));
                grip.setScaleType(ImageView.ScaleType.FIT_CENTER);
                LinearLayout.LayoutParams gripParams = new LinearLayout.LayoutParams(dp(20), dp(40));
                gripParams.rightMargin = dp(4);
                gripParams.topMargin = dp(2);
                row.addView(grip, gripParams);
            }
            ImageView thumb = thumbnailView(theme, dp(40));
            LinearLayout.LayoutParams thumbParams = new LinearLayout.LayoutParams(dp(40), dp(40));
            thumbParams.rightMargin = dp(12);
            thumbParams.topMargin = dp(2);
            row.addView(thumb, thumbParams);
            loadThumbnail(thumb, uri);

            LinearLayout column = new LinearLayout(this);
            column.setOrientation(LinearLayout.VERTICAL);
            TextView path = new FlushText(this);
            String shown = screen.paths.get(uri);
            if (shown == null) {
                unnamed.add(uri);
                shown = uri.substring(uri.lastIndexOf('/') + 1);
            }
            path.setText(shown);
            path.setTextColor(theme.text);
            path.setTextSize(14);
            path.setSingleLine(true);
            path.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
            column.addView(path, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            if (grip != null) {
                grip.setOnTouchListener(
                        new RowDrag(theme, list, entry, to -> moveHeld(screen, uri, to)));
                grip.setContentDescription("Move " + shown);
                grip.setAccessibilityDelegate(new HeldMoveActions(screen, uri));
            }

            LinearLayout acts = new LinearLayout(this);
            acts.setOrientation(LinearLayout.HORIZONTAL);
            acts.setGravity(Gravity.CENTER_VERTICAL);
            path.setOnClickListener(view -> showPicturePage(uri, () -> showPlaylistPage(draft)));
            path.setMinHeight(dp(40));
            path.setGravity(Gravity.CENTER_VERTICAL);
            ImageButton drop = iconButton(theme, R.drawable.ic_remove_circle,
                    "Remove from the album");
            drop.setOnClickListener(view -> {
                draft.items.remove(uri);
                draft.edited = true;
                tickBox(screen, uri, false);
                paintSelectedPane(screen);
                paintSelectAll(screen);
            });
            LinearLayout.LayoutParams dropParams = new LinearLayout.LayoutParams(dp(48), dp(48));
            dropParams.topMargin = dp(4);
            acts.addView(drop, dropParams);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.addView(column, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            row.addView(acts, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            list.addView(entry, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        screen.selected.body.addView(list, matchWrapClose());
        if (!unnamed.isEmpty()) {
            // Every name is in the map by the second paint, so that one asks for nothing and this
            // ends.
            library.run(() -> {
                java.util.Map<String, String> named = new java.util.HashMap<>();
                for (String uri : unnamed) {
                    named.put(uri, library.displayPath(uri));
                }
                library.onMain(() -> {
                    if (screen.gone()) {
                        return;
                    }
                    screen.paths.putAll(named);
                    paintSelectedPane(screen);
                });
            });
        }
    }

    private ImageView shuffleMark(KioskTheme theme) {
        ImageView mark = new ImageView(this);
        mark.setImageResource(R.drawable.ic_shuffle);
        mark.setImageTintList(ColorStateList.valueOf(theme.subtext));
        mark.setScaleType(ImageView.ScaleType.CENTER);
        mark.setMinimumWidth(dp(48));
        mark.setMinimumHeight(dp(48));
        String says = "Shuffle is on, so Ambient does not follow this order";
        mark.setContentDescription(says);
        mark.setTooltipText(says);
        return mark;
    }

    private void moveHeld(PlaylistPage screen, String uri, int to) {
        List<String> items = screen.draft.items;
        int from = items.indexOf(uri);
        if (from < 0 || to < 0 || to >= items.size() || to == from) {
            return;
        }
        items.remove(from);
        items.add(to, uri);
        screen.draft.edited = true;
        paintSelectedPane(screen);
    }

    /**
     * The handle claims the touch the moment it lands, because the scroll view would otherwise take
     * any vertical movement.
     */
    private final class RowDrag implements View.OnTouchListener {
        private final KioskTheme theme;
        private final LinearLayout list;
        private final View entry;
        private final java.util.function.IntConsumer drop;
        private final int slop;
        private final Runnable edgeScroll = this::scrollAtEdge;
        private float startY;
        private float lastY;
        private int scrolled;
        private boolean moving;
        private int from;
        private int to;
        private int[] tops = new int[0];
        private int[] heights = new int[0];
        private ScrollView scroller;
        private android.graphics.drawable.Drawable background;

        RowDrag(KioskTheme theme, LinearLayout list, View entry,
                java.util.function.IntConsumer drop) {
            this.theme = theme;
            this.list = list;
            this.entry = entry;
            this.drop = drop;
            slop = android.view.ViewConfiguration.get(KioskActivity.this).getScaledTouchSlop();
        }

        @Override
        public boolean onTouch(View handle, MotionEvent event) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    startY = event.getRawY();
                    lastY = startY;
                    scrolled = 0;
                    moving = false;
                    handle.getParent().requestDisallowInterceptTouchEvent(true);
                    return true;
                case MotionEvent.ACTION_MOVE:
                    lastY = event.getRawY();
                    if (!moving) {
                        if (Math.abs(lastY - startY) < slop) {
                            return true;
                        }
                        begin();
                    }
                    place();
                    scheduleEdgeScroll();
                    return true;
                case MotionEvent.ACTION_UP:
                    if (!moving) {
                        handle.performClick();
                    }
                    finish(false);
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    finish(true);
                    return true;
                default:
                    return true;
            }
        }

        private void begin() {
            moving = true;
            from = list.indexOfChild(entry);
            to = from;
            int count = list.getChildCount();
            tops = new int[count];
            heights = new int[count];
            background = entry.getBackground();
            for (int i = 0; i < count; i++) {
                View child = list.getChildAt(i);
                tops[i] = child.getTop();
                heights[i] = child.getHeight();
            }
            entry.setBackground(theme.panel(theme.cardHigh, dp(8)));
            entry.setTranslationZ(dp(6));
            scroller = null;
            for (android.view.ViewParent up = list.getParent(); up != null; up = up.getParent()) {
                if (up instanceof ScrollView) {
                    scroller = (ScrollView) up;
                    break;
                }
            }
        }

        private void place() {
            if (from < 0) {
                return;
            }
            int last = tops.length - 1;
            float dy = lastY - startY + scrolled;
            // The place it lands is judged from the finger, not from the clamped row, or the first
            // place could never be reached.
            entry.setTranslationY(Math.max(tops[0] - tops[from],
                    Math.min(tops[last] + heights[last] - heights[from] - tops[from], dy)));
            float centre = tops[from] + heights[from] / 2f + dy;
            int target = from;
            for (int i = from + 1; i <= last; i++) {
                if (centre > tops[i] + heights[i] / 2f) {
                    target = i;
                }
            }
            for (int i = from - 1; i >= 0; i--) {
                if (centre < tops[i] + heights[i] / 2f) {
                    target = i;
                }
            }
            if (target == to) {
                return;
            }
            to = target;
            for (int i = 0; i <= last; i++) {
                if (i == from) {
                    continue;
                }
                float shift = i > from && i <= to ? -heights[from]
                        : i < from && i >= to ? heights[from] : 0;
                list.getChildAt(i).animate().translationY(shift).setDuration(120).start();
            }
        }

        private int edgeStep() {
            if (scroller == null || !moving) {
                return 0;
            }
            int[] at = new int[2];
            scroller.getLocationOnScreen(at);
            float y = lastY - at[1];
            int edge = dp(56);
            int height = scroller.getHeight();
            if (y < edge) {
                return -Math.max(2, Math.round((edge - y) / 3));
            }
            if (y > height - edge) {
                return Math.max(2, Math.round((y - height + edge) / 3));
            }
            return 0;
        }

        private void scheduleEdgeScroll() {
            mainHandler.removeCallbacks(edgeScroll);
            if (edgeStep() != 0) {
                mainHandler.postDelayed(edgeScroll, 16);
            }
        }

        private void scrollAtEdge() {
            int step = edgeStep();
            if (step == 0) {
                return;
            }
            int before = scroller.getScrollY();
            scroller.scrollBy(0, step);
            scrolled += scroller.getScrollY() - before;
            place();
            scheduleEdgeScroll();
        }

        private void finish(boolean cancelled) {
            mainHandler.removeCallbacks(edgeScroll);
            if (!moving) {
                return;
            }
            moving = false;
            for (int i = 0; i < list.getChildCount(); i++) {
                View child = list.getChildAt(i);
                child.animate().cancel();
                child.setTranslationY(0);
            }
            entry.setTranslationZ(0);
            entry.setBackground(background);
            if (!cancelled && to != from) {
                drop.accept(to);
            }
        }
    }

    private final class HeldMoveActions extends View.AccessibilityDelegate {
        private final PlaylistPage screen;
        private final String uri;

        HeldMoveActions(PlaylistPage screen, String uri) {
            this.screen = screen;
            this.uri = uri;
        }

        @Override
        public void onInitializeAccessibilityNodeInfo(View host,
                android.view.accessibility.AccessibilityNodeInfo info) {
            super.onInitializeAccessibilityNodeInfo(host, info);
            int at = screen.draft.items.indexOf(uri);
            if (at > 0) {
                info.addAction(new android.view.accessibility.AccessibilityNodeInfo
                        .AccessibilityAction(R.id.held_move_up, "Move up"));
            }
            if (at >= 0 && at < screen.draft.items.size() - 1) {
                info.addAction(new android.view.accessibility.AccessibilityNodeInfo
                        .AccessibilityAction(R.id.held_move_down, "Move down"));
            }
        }

        @Override
        public boolean performAccessibilityAction(View host, int action, Bundle arguments) {
            int at = screen.draft.items.indexOf(uri);
            if (action == R.id.held_move_up) {
                moveHeld(screen, uri, at - 1);
                return true;
            }
            if (action == R.id.held_move_down) {
                moveHeld(screen, uri, at + 1);
                return true;
            }
            return super.performAccessibilityAction(host, action, arguments);
        }
    }

    private void saveCredit(String uri, String typed, Runnable onRefused) {
        PictureLibrary library = PictureLibrary.get(this);
        library.run(() -> {
            String refusal = library.setCaption(uri, typed);
            library.onMain(() -> {
                if (refusal == null) {
                    return;
                }
                onRefused.run();
                if (!isFinishing() && !isDestroyed()) {
                    Toast.makeText(this, PictureLibrary.capitalise(refusal), Toast.LENGTH_LONG)
                            .show();
                }
            });
        });
    }

    private void leavePlaylistPage(PlaylistDraft draft) {
        hideKeyboardIfShown();
        if (!draft.edited) {
            playlistDraft = null;
            showGalleryPage();
            return;
        }
        showConfirm(draft.id == null ? "Discard the new album?" : "Leave without saving?",
                draft.id == null
                        ? "The album has not been saved, so nothing will be kept."
                        : "The changes you made will not be kept.",
                "Discard",
                true,
                () -> {
                    playlistDraft = null;
                    showGalleryPage();
                },
                () -> showPlaylistPage(draft));
    }

    private void savePlaylist(PlaylistDraft draft) {
        hideKeyboardIfShown();
        PictureLibrary library = PictureLibrary.get(this);
        if (draft.items.isEmpty()) {
            Toast.makeText(this, "Tick at least one picture first.", Toast.LENGTH_LONG).show();
            return;
        }
        library.run(() -> {
            // One edit under the library's lock: loaded, changed and stored on its own, it could
            // overwrite a switch the smart home made meanwhile.
            final String said = library.editPlaylists(document -> {
                String refusal = document.nameProblem(draft.name, draft.id);
                String id = draft.id;
                long now = System.currentTimeMillis();
                if (refusal == null && id == null) {
                    id = library.playlists().newId();
                    refusal = document.create(id, draft.name, now);
                } else if (refusal == null) {
                    refusal = document.rename(id, draft.name, now);
                }
                if (refusal != null) {
                    return refusal;
                }
                PlaylistDocument.Playlist playlist = document.byId(id);
                List<String> gone = new ArrayList<>(playlist.items);
                gone.removeAll(draft.items);
                document.remove(id, gone, now);
                refusal = document.add(id, draft.items, now);
                if (refusal == null) {
                    refusal = document.reorder(id, draft.items, now);
                }
                if (document.active() == null) {
                    document.activate(id);
                }
                return refusal;
            });
            library.onMain(() -> {
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                if (said != null) {
                    Toast.makeText(this, PictureLibrary.capitalise(said), Toast.LENGTH_LONG).show();
                    return;
                }
                playlistDraft = null;
                KioskService.publishTelemetrySoon(this);
                Toast.makeText(this, "Album saved.", Toast.LENGTH_SHORT).show();
                showGalleryPage();
            });
        });
    }

    private EditText secondsInput(KioskTheme theme, int seconds) {
        EditText input = themedInput(theme, String.valueOf(seconds), false);
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        return input;
    }

    private void onApply(EditText input, Runnable apply) {
        input.setOnFocusChangeListener((view, hasFocus) -> {
            if (!hasFocus) {
                apply.run();
            }
        });
        input.setOnEditorActionListener((view, actionId, event) -> {
            hideKeyboard(view);
            view.clearFocus();
            return true;
        });
    }

    private void showEscapeSequences(KioskConfig config) {
        configurationVisible = true;
        recorderVisible = false;
        publishOperatorScreenState();
        applyKioskPolicy();
        KioskTheme theme = currentTheme();
        LinearLayout page = pageColumn(theme);
        page.addView(pageHeading(theme, "Way out", config.touchscreen
                ? "Tap combinations that unlock the kiosk" : "The PIN behind the remote's way in",
                this::showSettings), matchWrap());

        page.addView(cardGrid(theme, config.touchscreen ? java.util.Arrays.<View>asList(
                sequenceCard(theme, "Open settings", config.settingsSequence, false),
                sequenceCard(theme, "Go to home screen", config.launcherSequence, true),
                pinCard(theme)) : java.util.Collections.<View>singletonList(pinCard(theme))),
                matchWrap());

        setContentView(scrollPage(theme, page));
        currentScreen = () -> showEscapeSequences(KioskConfig.load(this));
    }

    private LinearLayout pinCard(KioskTheme theme) {
        boolean set = KioskConfig.escapePinSet(this);
        LinearLayout item = card(theme, "PIN after a combination");
        TextView current = new FlushText(this);
        current.setTextColor(set ? theme.accentAlt : theme.subtext);
        current.setTextSize(14);
        current.setText(set
                ? "A PIN is asked after either combination."
                : "Optional. None is set.");
        item.addView(current, matchWrap());
        EditText pin = themedInput(theme, "", true);
        pin.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        pin.setTypeface(Typeface.DEFAULT);
        addField(item, theme, "New PIN", pin,
                EscapePin.MIN_LENGTH + " to " + EscapePin.MAX_LENGTH + " digits");
        EditText again = themedInput(theme, "", true);
        again.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        again.setTypeface(Typeface.DEFAULT);
        addField(item, theme, "Repeat the PIN", again);
        Button save = secondaryButton(theme, set ? "Change the PIN" : "Set the PIN");
        save.setOnClickListener(view -> {
            String typed = pin.getText().toString();
            String problem = EscapePin.validationProblem(typed);
            if (problem != null) {
                Toast.makeText(this, "Not saved: " + problem + ".", Toast.LENGTH_LONG).show();
                return;
            }
            if (!typed.equals(again.getText().toString())) {
                Toast.makeText(this, "Not saved: the two PINs differ.", Toast.LENGTH_LONG).show();
                return;
            }
            KioskConfig.setEscapePinHash(this, EscapePin.hash(typed));
            hideKeyboard(pin);
            Toast.makeText(this, "PIN set.", Toast.LENGTH_SHORT).show();
            redrawInPlace(() -> showEscapeSequences(KioskConfig.load(this)));
        });
        if (!set) {
            item.addView(buttonRow(save), matchWrap());
        }
        if (set) {
            // Confirmed with the PIN itself: a settings screen left open must not be enough to take
            // the second lock away. The web admin's removal is unconfirmed on purpose, as the reset
            // for a forgotten PIN.
            Button remove = dangerOutlinedButton(theme, "Remove the PIN");
            remove.setOnClickListener(view -> showPinPrompt("To remove the PIN", () -> {
                KioskConfig.setEscapePinHash(this, null);
                Toast.makeText(this, "PIN removed.", Toast.LENGTH_SHORT).show();
                showEscapeSequences(KioskConfig.load(this));
            }, () -> showEscapeSequences(KioskConfig.load(this))));
            item.addView(buttonRow(save, remove), matchWrap());
        }
        return item;
    }

    private LinearLayout sequenceCard(KioskTheme theme, String title, String sequence,
            boolean forLauncher) {
        LinearLayout item = card(theme, title);
        TextView current = new FlushText(this);
        current.setTextColor(theme.accentAlt);
        current.setTextSize(16);
        current.setText(EscapeSequence.describe(EscapeSequence.parse(sequence)));
        item.addView(current, matchWrap());
        Button record = secondaryButton(theme, "Record a new combination");
        record.setOnClickListener(view -> showSequenceRecorder(forLauncher));
        item.addView(buttonRow(record), matchWrap());
        return item;
    }

    private void showSequenceRecorder(boolean forLauncher) {
        recordedZones.clear();
        recordingForWizard = false;
        renderSequenceRecorder(forLauncher);
    }

    /**
     * The combinations are the only way off the kiosk once it locks, and there is no built-in
     * default.
     */
    private void showFirstStartWizard() {
        String invite = KioskConfig.pendingInvite(this);
        if (invite != null) {
            FleetJoin.Invitation inviter = FleetJoin.parseQr(invite);
            long now = FleetServer.joinClock();
            if (inviter != null && FleetJoin.shared.code(now) == null) {
                FleetJoin.shared.openGiven(inviter.code, now,
                        FleetInvite.until(invite) - System.currentTimeMillis());
            }
            showJoinPage(true);
            return;
        }
        KioskConfig config = KioskConfig.load(this);
        if (config.wayOutReady()) {
            continueAfterFirstStartWizard();
            return;
        }
        wizardVisible = true;
        recorderVisible = false;
        configurationVisible = false;
        publishOperatorScreenState();
        applyKioskPolicy();
        setDashboardFullscreen(true);
        enterImmersiveMode();

        KioskTheme theme = currentTheme();
        LinearLayout page = pageColumn(theme);
        page.addView(pageHeading(theme, "Welcome to Muralis",
                "First, your way back out"), matchWrap());

        TextView lead = new FlushText(this);
        lead.setTextColor(theme.text);
        lead.setTextSize(15);
        lead.setText("Muralis covers the whole screen. Tapping the corners in your own order is "
                + "how you get back out.");
        page.addView(lead, matchWrap());

        TextView listCaption = new FlushText(this);
        listCaption.setTextColor(theme.subtext);
        listCaption.setTextSize(14);
        listCaption.setText("Record two combinations now:");
        page.addView(listCaption, matchWrap());

        TextView list = new FlushText(this);
        list.setTextColor(theme.text);
        list.setTextSize(15);
        list.setLineSpacing(dp(6), 1f);
        list.setText("1.   opens the settings\n2.   goes to the home screen");
        page.addView(list, matchWrapClose());

        Button start = primaryButton(theme, "Record the first one");
        start.setOnClickListener(view -> showWizardRecorder(false));
        page.addView(buttonRow(start), matchWrap());
        LinearLayout or = new LinearLayout(this);
        or.setOrientation(LinearLayout.HORIZONTAL);
        or.setGravity(Gravity.CENTER_VERTICAL);
        for (int side = 0; side < 2; side++) {
            if (side == 1) {
                TextView word = new FlushText(this);
                word.setTextColor(theme.subtext);
                word.setTextSize(13);
                word.setText("or");
                word.setPadding(dp(12), 0, dp(12), 0);
                or.addView(word, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            }
            View rule = new View(this);
            rule.setBackgroundColor(theme.outlineVariant);
            or.addView(rule, new LinearLayout.LayoutParams(0, dp(1), 1));
        }
        LinearLayout.LayoutParams orParams = matchWrap();
        orParams.topMargin = dp(20);
        orParams.bottomMargin = dp(4);
        page.addView(or, orParams);
        Button join = tonalButton(theme, "Join a fleet");
        join.setOnClickListener(view -> {
            FleetServer.openJoinCode(this);
            showJoinPage(true);
        });
        page.addView(buttonRow(join), matchWrap());
        TextView joined = new FlushText(this);
        joined.setTextColor(theme.subtext);
        joined.setTextSize(13);
        page.addView(joined, matchWrap());
        boolean[] attached = {false};
        Runnable follow = new Runnable() {
            @Override
            public void run() {
                // Stops once the page has been on screen and left it; before the first layout pass
                // it is not attached yet.
                attached[0] |= page.isAttachedToWindow();
                if (attached[0] && !page.isAttachedToWindow()) {
                    return;
                }
                if (KioskConfig.load(KioskActivity.this).wayOutReady()) {
                    continueAfterFirstStartWizard();
                    return;
                }
                String fleet = KioskConfig.fleetNameOf(KioskActivity.this);
                boolean canJoin = fleet.isEmpty() && KioskRuntimeState.fleetListening();
                join.setVisibility(canJoin ? View.VISIBLE : View.GONE);
                or.setVisibility(canJoin ? View.VISIBLE : View.GONE);
                String line = fleet.isEmpty() ? "" : FleetProfile.joinedLine(KioskActivity.this);
                if (!line.contentEquals(joined.getText())) {
                    joined.setText(line);
                }
                joined.setVisibility(line.isEmpty() ? View.GONE : View.VISIBLE);
                mainHandler.postDelayed(this, 1_000);
            }
        };

        setContentView(scrollPage(theme, page));
        follow.run();
        currentScreen = this::showFirstStartWizard;
    }

    private void showWizardRecorder(boolean forLauncher) {
        recordedZones.clear();
        recordingForWizard = true;
        wizardVisible = false;
        renderSequenceRecorder(forLauncher);
    }

    private void continueAfterFirstStartWizard() {
        wizardVisible = false;
        startProBilling();
        KioskConfig config = KioskConfig.load(this);
        if (config.dashboardUrl.isEmpty() && KioskConfig.appLockOf(this).isEmpty()) {
            showWhatToShow();
        } else {
            showDashboard(config.dashboardUrl);
        }
    }

    private void showWhatToShow() {
        currentScreen = this::showWhatToShow;
        wizardVisible = false;
        configurationVisible = true;
        publishOperatorScreenState();
        applyKioskPolicy();
        setDashboardFullscreen(true);
        enterImmersiveMode();
        KioskTheme theme = currentTheme();
        LinearLayout page = pageColumn(theme);
        page.addView(pageHeading(theme, "What should this panel show?", "Your way out is set"),
                matchWrap());
        Button web = primaryButton(theme, KioskCommandDispatcher.wordOf(
                KioskCommandDispatcher.DASHBOARD_WORDS, KioskCommandDispatcher.DASHBOARD_PAGE));
        web.setOnClickListener(view -> {
            openSection = "Dashboard";
            showConfiguration(KioskConfig.load(this));
        });
        Button app = tonalButton(theme, KioskCommandDispatcher.wordOf(
                KioskCommandDispatcher.DASHBOARD_WORDS, KioskCommandDispatcher.DASHBOARD_APP));
        app.setOnClickListener(view -> showAppLockPage());
        Button later = textButton(theme, "Choose later");
        later.setOnClickListener(view -> showDashboard(KioskConfig.load(this).dashboardUrl));
        page.addView(fittingButtonRow(web, app, later), matchWrap());
        TextView hint = new FlushText(this);
        hint.setTextColor(theme.subtext);
        hint.setTextSize(13);
        hint.setText("A web page can also be set from a computer, in the web admin.");
        page.addView(hint, matchWrap());
        KioskConfig stored = KioskConfig.load(this);
        if (stored.touchscreen) {
            TextView wayOut = new FlushText(this);
            wayOut.setTextColor(theme.subtext);
            wayOut.setTextSize(13);
            wayOut.setText("Settings: "
                    + EscapeSequence.describe(EscapeSequence.parse(stored.settingsSequence))
                    + ". Home screen: "
                    + EscapeSequence.describe(EscapeSequence.parse(stored.launcherSequence))
                    + ". A PIN for both is added in Settings, Way out.");
            LinearLayout.LayoutParams wayOutParams = matchWrap();
            wayOutParams.topMargin = dp(8);
            page.addView(wayOut, wayOutParams);
        }
        setContentView(scrollPage(theme, page));
    }

    private void renderSequenceRecorder(boolean forLauncher) {
        clearStatusChip();
        recorderVisible = true;
        publishOperatorScreenState();
        recordingForLauncher = forLauncher;
        applyKioskPolicy();
        setDashboardFullscreen(true);
        enterImmersiveMode();

        KioskTheme theme = currentTheme();
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(theme.base);

        int size = dp(ADMIN_ESCAPE_ZONE_DP);
        addCornerTarget(root, theme, Gravity.TOP | Gravity.START, size, "top-left");
        addCornerTarget(root, theme, Gravity.TOP | Gravity.END, size, "top-right");
        addCornerTarget(root, theme, Gravity.BOTTOM | Gravity.START, size, "bottom-left");
        addCornerTarget(root, theme, Gravity.BOTTOM | Gravity.END, size, "bottom-right");
        // Now for a window already attached, and again from the listener for the first render,
        // where the insets are not known yet.
        offsetCornerTargets(root);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            offsetCornerTargets(root);
            return insets;
        });

        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setGravity(Gravity.CENTER);
        panel.setBackground(theme.outlinedPanel(theme.surface, dp(18), dp(1)));
        int pad = dp(24);
        panel.setPadding(pad, pad, pad, pad);

        if (recordingForWizard) {
            TextView step = new FlushText(this);
            step.setText(forLauncher ? "Step 2 of 2" : "Step 1 of 2");
            step.setTextColor(theme.accentAlt);
            step.setTextSize(13);
            step.setGravity(Gravity.CENTER);
            panel.addView(step, matchWrap());
        }

        TextView title = new FlushText(this);
        title.setText(forLauncher ? "Go to home screen" : "Open settings");
        title.setTextColor(theme.text);
        title.setTextSize(22);
        title.setGravity(Gravity.CENTER);
        panel.addView(title, matchWrap());

        TextView hint = new FlushText(this);
        hint.setText("Tap the highlighted corners in the order you want. Between "
                + EscapeSequence.MIN_LENGTH + " and " + EscapeSequence.MAX_LENGTH
                + " taps, and do not stop for more than "
                + (EscapeSequence.MAX_GAP_MS / 1000) + " seconds.");
        hint.setTextColor(theme.subtext);
        hint.setTextSize(14);
        hint.setGravity(Gravity.CENTER);
        panel.addView(hint, matchWrap());

        recorderReadout = new FlushText(this);
        recorderReadout.setTextColor(theme.text);
        recorderReadout.setTextSize(18);
        recorderReadout.setGravity(Gravity.CENTER);
        recorderReadout.setText("nothing recorded yet");
        panel.addView(recorderReadout, matchWrap());

        Button save = primaryButton(theme, "Save this combination");
        save.setOnClickListener(view -> saveRecordedSequence());
        panel.addView(centeredButtonRow(save), matchWrap());

        Button clear = secondaryButton(theme, "Start over");
        clear.setOnClickListener(view -> {
            recordedZones.clear();
            updateRecorderReadout();
        });
        panel.addView(centeredButtonRow(clear), matchWrap());

        Button cancel = secondaryButton(theme, recordingForWizard ? "Back" : "Cancel");
        cancel.setOnClickListener(view -> {
            recorderVisible = false;
            if (recordingForWizard) {
                showFirstStartWizard();
            } else {
                showEscapeSequences(KioskConfig.load(this));
            }
        });
        panel.addView(centeredButtonRow(cancel), matchWrap());

        // As wide as it wants up to 460 dp, never wider than the viewport less a margin, and in a
        // scroller, or a phone would cut off Save. The corner targets stay reachable: taps are
        // matched by coordinate in dispatchTouchEvent.
        int margin = dp(16);
        int panelWidth = Math.min(dp(460),
                Math.max(dp(240), dp(getResources().getConfiguration().screenWidthDp) - 2 * margin));
        ScrollView panelScroll = new ScrollView(this);
        panelScroll.addView(panel, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        FrameLayout.LayoutParams panelParams = new FrameLayout.LayoutParams(
                panelWidth, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        root.addView(panelScroll, panelParams);
        setContentView(root);
        currentScreen = () -> renderSequenceRecorder(forLauncher);
        updateRecorderReadout();
    }

    private void addCornerTarget(FrameLayout root, KioskTheme theme, int gravity, int size,
            String label) {
        TextView target = new FlushText(this);
        target.setText(label);
        target.setTextColor(theme.onAccent());
        target.setTextSize(12);
        target.setGravity(Gravity.CENTER);
        target.setBackground(theme.panel(theme.accentAlt, dp(14)));
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(size, size);
        params.gravity = gravity;
        int margin = dp(8);
        params.setMargins(margin, margin, margin, margin);
        // The gravity doubles as the tag, so offsetCornerTargets can tell which edges this square
        // hangs from.
        target.setTag(gravity);
        root.addView(target, params);
    }

    /**
     * On an ordinary install from Android 15 the status bar is drawn over the top band of both top
     * squares and the system eats every tap there.
     */
    private void offsetCornerTargets(FrameLayout root) {
        Rect overlap = systemBarOverlap();
        int margin = dp(8);
        for (int index = 0; index < root.getChildCount(); index++) {
            View child = root.getChildAt(index);
            if (!(child.getTag() instanceof Integer)) {
                continue;
            }
            int gravity = (Integer) child.getTag();
            boolean top = (gravity & Gravity.VERTICAL_GRAVITY_MASK) == Gravity.TOP;
            boolean start = (gravity & Gravity.RELATIVE_HORIZONTAL_GRAVITY_MASK) == Gravity.START;
            FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) child.getLayoutParams();
            params.setMargins(
                    margin + (start ? overlap.left : 0),
                    margin + (top ? overlap.top : 0),
                    margin + (start ? 0 : overlap.right),
                    margin + (top ? 0 : overlap.bottom));
            child.setLayoutParams(params);
        }
    }

    /**
     * The tappable-element insets, not the bar heights: gesture navigation's bottom strip passes
     * taps through and reports zero. Below API 30 never getSystemWindowInsets:
     * SYSTEM_UI_FLAG_LAYOUT_STABLE freezes those at the bar heights whether or not a bar is on
     * screen.
     */
    @SuppressWarnings("deprecation")
    private Rect systemBarOverlap() {
        Rect overlap = new Rect();
        View content = findViewById(android.R.id.content);
        View decor = getWindow().getDecorView();
        android.view.WindowInsets insets = decor.getRootWindowInsets();
        if (content == null || insets == null || content.getWidth() == 0) {
            return overlap;
        }
        int[] contentOrigin = new int[2];
        int[] decorOrigin = new int[2];
        content.getLocationOnScreen(contentOrigin);
        decor.getLocationOnScreen(decorOrigin);
        int left;
        int top;
        int right;
        int bottom;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            android.graphics.Insets bars = insets.getInsets(
                    android.view.WindowInsets.Type.tappableElement()
                            | android.view.WindowInsets.Type.displayCutout());
            left = bars.left;
            top = bars.top;
            right = bars.right;
            bottom = bars.bottom;
        } else {
            // Each edge's cap is zero while that bar is hidden, or the cap alone would report a
            // full bar whenever the keyboard shrinks the visible frame.
            Rect visible = new Rect();
            decor.getWindowVisibleDisplayFrame(visible);
            int visibility = decor.getWindowSystemUiVisibility();
            boolean navigationHidden = (visibility & View.SYSTEM_UI_FLAG_HIDE_NAVIGATION) != 0;
            boolean statusHidden = (visibility & View.SYSTEM_UI_FLAG_FULLSCREEN) != 0
                    || (getWindow().getAttributes().flags
                            & WindowManager.LayoutParams.FLAG_FULLSCREEN) != 0;
            left = SystemBarOverlap.leading(decorOrigin[0], visible.left,
                    navigationHidden ? 0 : insets.getStableInsetLeft());
            top = SystemBarOverlap.leading(decorOrigin[1], visible.top,
                    statusHidden ? 0 : insets.getStableInsetTop());
            right = SystemBarOverlap.trailing(decorOrigin[0] + decor.getWidth(), visible.right,
                    navigationHidden ? 0 : insets.getStableInsetRight());
            bottom = SystemBarOverlap.trailing(decorOrigin[1] + decor.getHeight(), visible.bottom,
                    navigationHidden ? 0 : insets.getStableInsetBottom());
        }
        // The insets are window-relative. Where the content view already sits below a bar, the
        // subtraction lands at zero and nothing moves.
        overlap.left = Math.max(0, decorOrigin[0] + left - contentOrigin[0]);
        overlap.top = Math.max(0, decorOrigin[1] + top - contentOrigin[1]);
        overlap.right = Math.max(0, contentOrigin[0] + content.getWidth()
                - (decorOrigin[0] + decor.getWidth() - right));
        overlap.bottom = Math.max(0, contentOrigin[1] + content.getHeight()
                - (decorOrigin[1] + decor.getHeight() - bottom));
        return overlap;
    }

    private void recordZone(String zone) {
        if (recordedZones.size() >= EscapeSequence.MAX_LENGTH) {
            Toast.makeText(this, "That is the longest combination allowed",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        recordedZones.add(zone);
        updateRecorderReadout();
    }

    private void updateRecorderReadout() {
        if (recorderReadout == null) {
            return;
        }
        recorderReadout.setText(recordedZones.isEmpty()
                ? "nothing recorded yet"
                : EscapeSequence.describe(recordedZones)
                        + "  (" + recordedZones.size() + " taps)");
    }

    private void saveRecordedSequence() {
        if (!EscapeSequence.isValid(recordedZones)) {
            Toast.makeText(this, "Record between " + EscapeSequence.MIN_LENGTH + " and "
                    + EscapeSequence.MAX_LENGTH + " corner taps first", Toast.LENGTH_LONG).show();
            return;
        }
        KioskConfig config = KioskConfig.load(this);
        String recorded = EscapeSequence.format(recordedZones);
        // Two identical combinations would make one of the two escapes unreachable.
        String other = recordingForLauncher ? config.settingsSequence : config.launcherSequence;
        if (recorded.equals(other)) {
            Toast.makeText(this, "That is already the other combination, record a different one",
                    Toast.LENGTH_LONG).show();
            return;
        }
        if (recordingForLauncher) {
            config.launcherSequence = recorded;
        } else {
            config.settingsSequence = recorded;
        }
        config.saveEscapeSequences(this);
        recorderVisible = false;
        if (!recordingForWizard) {
            Toast.makeText(this, "Saved: " + EscapeSequence.describe(recordedZones),
                    Toast.LENGTH_LONG).show();
        }
        if (recordingForWizard) {
            if (recordingForLauncher) {
                recordingForWizard = false;
                continueAfterFirstStartWizard();
            } else {
                showWizardRecorder(true);
            }
            return;
        }
        showEscapeSequences(KioskConfig.load(this));
    }

    /** For a box the page itself put the focus in, which alone does not open the keyboard. */
    private void showKeyboard(View focused) {
        android.view.inputmethod.InputMethodManager keyboard = (android.view.inputmethod
                .InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (keyboard != null) {
            keyboard.showSoftInput(focused, 0);
        }
    }

    private void hideKeyboard(View focused) {
        android.view.inputmethod.InputMethodManager manager =
                getSystemService(android.view.inputmethod.InputMethodManager.class);
        if (manager != null && focused != null) {
            manager.hideSoftInputFromWindow(focused.getWindowToken(), 0);
        }
        focused.clearFocus();
    }

    private ScrollView screenPage(KioskTheme theme, LinearLayout content) {
        PageScroll scroll = (PageScroll) scrollPage(theme, content);
        scroll.fixedContent = true;
        return scroll;
    }

    private ScrollView scrollPage(KioskTheme theme, LinearLayout content) {
        PageScroll scroll = new PageScroll(this);
        scroll.setBackgroundColor(theme.base);
        scroll.setFillViewport(true);
        scroll.addView(content, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        View last = content.getChildCount() == 0 ? null
                : content.getChildAt(content.getChildCount() - 1);
        if (last instanceof PanesRow && ((PanesRow) last).scrollEach) {
            PanesRow panes = (PanesRow) last;
            scroll.fixedContent = true;
            panes.scrollEachPane();
            restoreCarriedPaneScrolls(panes);
        }
        keepFocusedFieldAboveKeyboard(scroll);
        restoreCarriedScroll(scroll);
        return scroll;
    }

    /** logcat is a process spawn each time. */
    private static final long APP_LOG_REFRESH_MS = 3_000L;

    private static final int PANEL_LOG_LINES = 30;

    private static final class LogView {
        char level = 'V';
        boolean own = true;
        String query = "";
        boolean paused;
        String since = "";
        List<AppLog.Entry> entries = new ArrayList<>();
    }

    private void addAppLog(LinearLayout card, KioskTheme theme, int pad) {
        final LogView view = new LogView();
        final Handler worker = new Handler(readerThread().getLooper());
        final boolean[] gone = {false};
        final Runnable[] read = new Runnable[1];

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rowParams = matchWrap();
        rowParams.topMargin = dp(8);
        card.addView(row, rowParams);

        final Button[] chips = new Button[4];
        final char[] levels = {'V', 'E', 'W', 'V'};
        final boolean[] owns = {true, false, false, false};
        final String[] labels = {"Muralis", "E", "W", "All"};
        final String[] spoken = {"Muralis", "Errors", "Warnings", "All"};
        final Runnable paintChips = () -> {
            for (int i = 0; i < chips.length; i++) {
                boolean on = levels[i] == view.level && owns[i] == view.own;
                chips[i].setSelected(on);
                chips[i].setTextColor(on ? theme.onSecondaryContainer : theme.accent);
                chips[i].setBackground(on
                        ? theme.ripple(theme.pill(theme.secondaryContainer), null,
                                theme.onSecondaryContainer)
                        : theme.ripple(theme.pillOutlined(dp(1), theme.border),
                                theme.pill(Color.WHITE), theme.accent));
            }
        };
        for (int i = 0; i < chips.length; i++) {
            final char level = levels[i];
            final boolean own = owns[i];
            chips[i] = pillShaped(new PillButton(this), labels[i], 12);
            chips[i].setContentDescription(spoken[i]);
            chips[i].setMinWidth(dp(40));
            chips[i].setMinimumWidth(dp(40));
            chips[i].setOnClickListener(v -> {
                view.level = level;
                view.own = own;
                view.since = "";
                paintChips.run();
                worker.removeCallbacks(read[0]);
                worker.post(read[0]);
            });
            LinearLayout.LayoutParams chipParams = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            chipParams.rightMargin = dp(8);
            row.addView(chips[i], chipParams);
        }
        paintChips.run();
        TextView count = new FlushText(this);
        count.setTextColor(theme.subtext);
        count.setTextSize(12);
        count.setGravity(Gravity.END);
        row.addView(count, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout searchRow = new LinearLayout(this);
        searchRow.setOrientation(LinearLayout.HORIZONTAL);
        searchRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams searchRowParams = matchWrap();
        searchRowParams.topMargin = dp(8);
        card.addView(searchRow, searchRowParams);

        TextView block = new FlushText(this);
        block.setTypeface(Typeface.MONOSPACE);
        block.setTextSize(11);
        block.setTextColor(theme.subtext);
        block.setLineSpacing(dp(1), 1.05f);
        block.setPadding(pad, pad, pad, pad);
        block.setBackground(theme.panel(theme.lowest(), dp(10)));
        block.setMinHeight(dp(56));

        ImageButton pause = iconButton(theme, R.drawable.ic_pause, "Pause");
        pause.setOnClickListener(v -> {
            view.paused = !view.paused;
            pause.setImageResource(view.paused ? R.drawable.ic_play : R.drawable.ic_pause);
            pause.setContentDescription(view.paused ? "Follow" : "Pause");
            pause.setTooltipText(pause.getContentDescription());
            if (!view.paused) {
                worker.removeCallbacks(read[0]);
                worker.post(read[0]);
            }
        });
        LinearLayout.LayoutParams pauseParams = new LinearLayout.LayoutParams(dp(48), dp(48));
        pauseParams.leftMargin = dp(8);
        searchRow.addView(pause, pauseParams);
        ImageButton copy = iconButton(theme, R.drawable.ic_content_copy, "Copy");
        copy.setOnClickListener(v -> {
            android.content.ClipboardManager clipboard =
                    getSystemService(android.content.ClipboardManager.class);
            if (clipboard != null) {
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText(
                        "Muralis log", block.getText()));
            }
        });
        searchRow.addView(copy, new LinearLayout.LayoutParams(dp(48), dp(48)));
        ImageButton clear = iconButton(theme, R.drawable.ic_block, "Clear");
        searchRow.addView(clear, new LinearLayout.LayoutParams(dp(48), dp(48)));

        EditText search = themedInput(theme, "", false);
        // A hint, not a content description: on an EditText the description replaces the typed text
        // for a screen reader.
        search.setHint("Search");
        search.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_search, 0, 0, 0);
        search.setCompoundDrawablePadding(dp(8));
        search.setCompoundDrawableTintList(android.content.res.ColorStateList.valueOf(
                theme.subtext));
        searchRow.addView(search, 0, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout.LayoutParams blockParams = matchWrap();
        blockParams.topMargin = dp(8);
        card.addView(block, blockParams);

        final Runnable paint = () -> {
            android.text.SpannableStringBuilder text = new android.text.SpannableStringBuilder();
            int shown = 0;
            for (AppLog.Entry entry : AppLog.matching(view.entries, view.query)) {
                if (entry.time.compareTo(view.since) <= 0) {
                    continue;
                }
                int start = text.length();
                String line = entry.line();
                text.append(line).append('\n');
                int colour = entry.level == 'E' || entry.level == 'F' ? theme.bad
                        : entry.level == 'W' ? theme.warn
                        : entry.level == 'I' ? theme.text : theme.subtext;
                text.setSpan(new android.text.style.ForegroundColorSpan(colour), start,
                        text.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                int head = line.indexOf(": ", 11);
                text.setSpan(new android.text.style.StyleSpan(Typeface.BOLD), start,
                        start + (head < 0 ? line.length() : head + 1),
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                shown++;
            }
            block.setText(text);
            count.setText(shown + " of " + view.entries.size());
        };
        search.addTextChangedListener(new android.text.TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void onTextChanged(CharSequence s, int a, int b, int c) {
                view.query = s.toString();
                paint.run();
            }

            @Override
            public void afterTextChanged(android.text.Editable s) {
            }
        });
        clear.setOnClickListener(v -> {
            if (!view.entries.isEmpty()) {
                view.since = view.entries.get(view.entries.size() - 1).time;
            }
            paint.run();
        });

        read[0] = () -> {
            if (gone[0]) {
                return;
            }
            List<AppLog.Entry> fresh = AppLog.tail(PANEL_LOG_LINES, view.level, view.own);
            mainHandler.post(() -> {
                if (gone[0]) {
                    return;
                }
                if (!view.paused) {
                    view.entries = fresh;
                    paint.run();
                }
                worker.postDelayed(read[0], APP_LOG_REFRESH_MS);
            });
        };
        block.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View v) {
                gone[0] = false;
                worker.removeCallbacks(read[0]);
                worker.post(read[0]);
            }

            @Override
            public void onViewDetachedFromWindow(View v) {
                gone[0] = true;
                worker.removeCallbacks(read[0]);
            }
        });
    }

    private android.os.HandlerThread appLogThread;

    private android.os.HandlerThread readerThread() {
        if (appLogThread == null) {
            appLogThread = new android.os.HandlerThread("MuralisAppLog");
            appLogThread.start();
        }
        return appLogThread;
    }

    /**
     * From Android 15 the window is laid out edge to edge. Hidden bars report zero, and a decor
     * that fits the bars (Android 11 to 14) consumes them first. Below API 30 nothing is read: the
     * kiosk's flags report a bar that is not on screen.
     */
    private static final class PageScroll extends ScrollView {
        boolean fixedContent;
        /**
         * Inside another PageScroll, which already keeps the page clear of the bars and the
         * keyboard: no padding of its own, or both would be taken twice.
         */
        boolean nested;
        private int barLeft;
        private int barTop;
        private int barRight;
        private int barBottom;
        private int keyboard;

        PageScroll(android.content.Context context) {
            super(context);
        }

        @Override
        public android.view.WindowInsets dispatchApplyWindowInsets(
                android.view.WindowInsets insets) {
            int left = 0;
            int top = 0;
            int right = 0;
            int bottom = 0;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                android.graphics.Insets bars = insets.getInsets(
                        android.view.WindowInsets.Type.systemBars()
                                | android.view.WindowInsets.Type.displayCutout());
                left = bars.left;
                top = bars.top;
                right = bars.right;
                bottom = bars.bottom;
            }
            if (left != barLeft || top != barTop || right != barRight || bottom != barBottom) {
                barLeft = left;
                barTop = top;
                barRight = right;
                barBottom = bottom;
                applyPadding();
            }
            return super.dispatchApplyWindowInsets(insets);
        }

        void keyboard(int covered) {
            if (covered != keyboard) {
                keyboard = covered;
                applyPadding();
            }
        }

        private void applyPadding() {
            if (nested) {
                setPadding(0, 0, 0, 0);
            } else {
                setPadding(barLeft, barTop, barRight, Math.max(keyboard, barBottom));
            }
        }

        @Override
        protected void measureChildWithMargins(View child, int parentWidthMeasureSpec,
                int widthUsed, int parentHeightMeasureSpec, int heightUsed) {
            if (!fixedContent) {
                super.measureChildWithMargins(child, parentWidthMeasureSpec, widthUsed,
                        parentHeightMeasureSpec, heightUsed);
                return;
            }
            MarginLayoutParams params = (MarginLayoutParams) child.getLayoutParams();
            int width = getChildMeasureSpec(parentWidthMeasureSpec, getPaddingLeft()
                    + getPaddingRight() + params.leftMargin + params.rightMargin + widthUsed,
                    params.width);
            int height = Math.max(0, MeasureSpec.getSize(parentHeightMeasureSpec)
                    - getPaddingTop() - getPaddingBottom() - params.topMargin
                    - params.bottomMargin);
            child.measure(width, MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY));
        }
    }

    private void redrawInPlace(Runnable redraw) {
        carriedScrollY = currentPageScrollY();
        PanesRow panesUp = currentPanes();
        carriedPaneScrolls = panesUp == null ? null : panesUp.paneScrolls();
        carriedDetailItem = panesUp == null ? null : panesUp.item;
        // A box that stores on blur stores now, before the new page reads what is stored: replacing
        // the tree blurs it too, but only after the rebuild.
        View focused = getCurrentFocus();
        View content = findViewById(android.R.id.content);
        // By its name where it has one, because a flipped sensor moves down its list and the same
        // position is then another sensor's switch.
        int focusIndex = focused == null || content == null || KioskConfig.hasTouchscreen(this)
                ? -1 : clickables(content, new ArrayList<>()).indexOf(focused);
        CharSequence focusName = focusIndex < 0 ? null : focused.getContentDescription();
        if (focused != null) {
            focused.clearFocus();
        }
        try {
            redraw.run();
            if (focusIndex >= 0) {
                List<View> controls = clickables(findViewById(android.R.id.content),
                        new ArrayList<>());
                View again = focusIndex < controls.size() ? controls.get(focusIndex) : null;
                if (focusName != null) {
                    for (View control : controls) {
                        if (focusName.toString().equals(String.valueOf(
                                control.getContentDescription()))) {
                            again = control;
                            break;
                        }
                    }
                }
                if (again != null) {
                    again.requestFocus();
                }
            }
        } finally {
            // Cleared whether or not it was used: a screen that does not scroll, or one reached by
            // navigating away, must not inherit this offset.
            carriedScrollY = -1;
            carriedPaneScrolls = null;
            carriedDetailItem = null;
        }
    }

    private int[] carriedPaneScrolls;

    private String carriedDetailItem;

    private PanesRow currentPanes() {
        View content = findViewById(android.R.id.content);
        if (content instanceof ViewGroup && ((ViewGroup) content).getChildCount() > 0
                && ((ViewGroup) content).getChildAt(0) instanceof ScrollView) {
            View page = ((ScrollView) ((ViewGroup) content).getChildAt(0)).getChildAt(0);
            if (page instanceof ViewGroup && ((ViewGroup) page).getChildCount() > 0) {
                View last = ((ViewGroup) page).getChildAt(((ViewGroup) page).getChildCount() - 1);
                if (last instanceof PanesRow) {
                    return (PanesRow) last;
                }
            }
        }
        return null;
    }

    private void restoreCarriedPaneScrolls(PanesRow panes) {
        if (carriedPaneScrolls == null) {
            return;
        }
        final int[] offsets = carriedPaneScrolls;
        final String item = carriedDetailItem;
        panes.getViewTreeObserver().addOnGlobalLayoutListener(
                new android.view.ViewTreeObserver.OnGlobalLayoutListener() {
                    @Override
                    public void onGlobalLayout() {
                        panes.getViewTreeObserver().removeOnGlobalLayoutListener(this);
                        ((ScrollView) panes.first.getParent()).scrollTo(0, offsets[0]);
                        ((ScrollView) panes.second.getParent()).scrollTo(0,
                                panes.item.equals(item) ? offsets[1] : 0);
                    }
                });
    }

    private int currentPageScrollY() {
        View content = findViewById(android.R.id.content);
        if (content instanceof ViewGroup && ((ViewGroup) content).getChildCount() > 0) {
            View top = ((ViewGroup) content).getChildAt(0);
            if (top instanceof ScrollView) {
                return ((ScrollView) top).getScrollY();
            }
        }
        return -1;
    }

    /**
     * After layout: a runnable posted to a view runs before the first measure, when a ScrollView
     * clamps every offset to zero.
     */
    private void restoreCarriedScroll(ScrollView scroll) {
        if (carriedScrollY <= 0) {
            return;
        }
        final int offset = carriedScrollY;
        scroll.getViewTreeObserver().addOnGlobalLayoutListener(
                new android.view.ViewTreeObserver.OnGlobalLayoutListener() {
                    @Override
                    public void onGlobalLayout() {
                        scroll.getViewTreeObserver().removeOnGlobalLayoutListener(this);
                        scroll.scrollTo(0, offset);
                    }
                });
    }

    /**
     * Android ignores SOFT_INPUT_ADJUST_RESIZE on a window with FLAG_FULLSCREEN and draws the
     * keyboard on top. Against the content view, not the decor: where the system already resized
     * the content, the gap is then zero. From API 30 WindowInsets.Type.ime(), because an
     * edge-to-edge window gets no resize.
     */
    private void trackKeyboardInset(View anchor, java.util.function.IntConsumer onInset) {
        // Remembers the last value so the listener, which fires on every layout pass, does not
        // re-trigger itself by changing layout.
        final int[] applied = {-1};
        final Runnable measure = () -> {
            View decor = getWindow().getDecorView();
            View content = findViewById(android.R.id.content);
            int[] location = new int[2];
            content.getLocationOnScreen(location);
            int contentBottom = location[1] + content.getHeight();
            int keyboardTop;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                android.view.WindowInsets rootInsets = decor.getRootWindowInsets();
                int ime = rootInsets == null ? 0
                        : rootInsets.getInsets(android.view.WindowInsets.Type.ime()).bottom;
                if (ime == 0) {
                    keyboardTop = Integer.MAX_VALUE;
                } else {
                    decor.getLocationOnScreen(location);
                    keyboardTop = location[1] + decor.getHeight() - ime;
                }
            } else {
                Rect visible = new Rect();
                decor.getWindowVisibleDisplayFrame(visible);
                keyboardTop = visible.bottom;
            }
            int inset = Math.max(0, contentBottom - keyboardTop);
            // A navigation bar or display cutout also shrinks the visible frame; only a gap big
            // enough to be a keyboard counts.
            if (inset < dp(MIN_KEYBOARD_INSET_DP)) {
                inset = 0;
            }
            if (inset != applied[0]) {
                applied[0] = inset;
                Log.d(TAG, "Keyboard covers " + inset + "px of the content (content bottom "
                        + contentBottom + ", keyboard top " + keyboardTop + ")");
                onInset.accept(inset);
            }
        };
        // The observer belongs to the window and not the view, so every screen visit would
        // otherwise leave a listener firing against a dead view.
        final android.view.ViewTreeObserver.OnGlobalLayoutListener layoutListener = measure::run;
        // The insets pass is the only signal an edge-to-edge window gets when the keyboard opens or
        // closes, so measure after it too. Nothing is consumed.
        anchor.setOnApplyWindowInsetsListener((view, insets) -> {
            view.post(measure);
            return insets;
        });
        anchor.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View view) {
                view.getViewTreeObserver().addOnGlobalLayoutListener(layoutListener);
            }

            @Override
            public void onViewDetachedFromWindow(View view) {
                view.getViewTreeObserver().removeOnGlobalLayoutListener(layoutListener);
            }
        });
    }

    private void keepFocusedFieldAboveKeyboard(PageScroll scroll) {
        final Runnable revealFocused = () -> {
            View focused = getCurrentFocus();
            // Only a text box: the settings column takes the focus itself when the screen is built,
            // and revealing that would scroll the title under the status bar.
            if (!(focused instanceof EditText)) {
                return;
            }
            // ScrollView's own requestRectangleOnScreen judges against its full height and ignores
            // the bottom padding.
            scroll.post(() -> {
                if (focused.getWindowToken() == null || scroll.getWindowToken() == null) {
                    return;
                }
                int[] fieldAt = new int[2];
                focused.getLocationInWindow(fieldAt);
                int[] scrollAt = new int[2];
                scroll.getLocationInWindow(scrollAt);
                int visibleTop = scrollAt[1] + scroll.getPaddingTop();
                int visibleBottom = scrollAt[1] + scroll.getHeight() - scroll.getPaddingBottom();
                int fieldTop = fieldAt[1];
                int fieldBottom = fieldAt[1] + focused.getHeight() + dp(24);
                if (fieldBottom > visibleBottom) {
                    scroll.smoothScrollBy(0, fieldBottom - visibleBottom);
                } else if (fieldTop < visibleTop) {
                    scroll.smoothScrollBy(0, fieldTop - visibleTop - dp(24));
                }
            });
        };
        trackKeyboardInset(scroll, inset -> {
            scroll.keyboard(inset);
            if (inset > 0) {
                revealFocused.run();
            }
        });
        // On an ordinary install the window itself shrinks for the keyboard (see
        // trackKeyboardInset), so ScrollView's own onSizeChanged does the scrolling, flush against
        // the keyboard. Same margin as the fullscreen case.
        scroll.addOnLayoutChangeListener((view, left, top, right, bottom,
                oldLeft, oldTop, oldRight, oldBottom) -> {
            if (bottom - top < oldBottom - oldTop) {
                revealFocused.run();
            }
        });
        final android.view.ViewTreeObserver.OnGlobalFocusChangeListener focusListener =
                (oldFocus, newFocus) -> scroll.post(revealFocused);
        scroll.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View view) {
                view.getViewTreeObserver().addOnGlobalFocusChangeListener(focusListener);
            }

            @Override
            public void onViewDetachedFromWindow(View view) {
                view.getViewTreeObserver().removeOnGlobalFocusChangeListener(focusListener);
            }
        });
    }


    private ViewGroup cardGrid(KioskTheme theme, List<View> cards) {
        int columns = getResources().getConfiguration().screenWidthDp >= 840 ? 2 : 1;
        if (columns == 1) {
            LinearLayout single = new LinearLayout(this);
            single.setOrientation(LinearLayout.VERTICAL);
            for (View card : cards) {
                single.addView(card, single.getChildCount() == 0 ? navRowParams() : matchWrap());
            }
            return single;
        }
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout[] lanes = new LinearLayout[columns];
        for (int index = 0; index < columns; index++) {
            lanes[index] = new LinearLayout(this);
            lanes[index].setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams laneParams = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            int gap = dp(8);
            laneParams.leftMargin = index == 0 ? 0 : gap;
            laneParams.rightMargin = index == columns - 1 ? 0 : gap;
            row.addView(lanes[index], laneParams);
        }
        for (int index = 0; index < cards.size(); index++) {
            lanes[index % columns].addView(cards.get(index),
                    index < columns ? navRowParams() : matchWrap());
        }
        return row;
    }

    private LinearLayout provisioningNotice(KioskTheme theme) {
        String installer = installerPackageName();
        Provisioning.Advice advice = Provisioning.adviceForInstaller(installer, isDeviceOwner());
        if (advice == Provisioning.Advice.NONE) {
            return null;
        }
        Log.w(TAG, advice == Provisioning.Advice.PLAY_INSTALL_NOT_PROVISIONED
                ? "Installed from Play (" + installer + ") and not device owner. This cannot be "
                        + "fixed in place: Android only accepts a device owner while no accounts are "
                        + "signed in. Factory reset, then enrol during setup by QR, or run "
                        + "`adb shell dpm set-device-owner "
                        + "org.spazio17.muralis/.KioskDeviceAdminReceiver` before signing in."
                : "Not device owner (installer=" + installer + "). Fix with `adb shell dpm "
                        + "set-device-owner org.spazio17.muralis/.KioskDeviceAdminReceiver`, which "
                        + "requires that no accounts are signed in on the device.");

        LinearLayout notice = new LinearLayout(this);
        notice.setOrientation(LinearLayout.VERTICAL);
        TextView words = new FlushText(this);
        words.setText(getString(R.string.provisioning_warning));
        words.setTextSize(15f);
        words.setTextColor(theme.warn);
        notice.addView(words, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        notice.setPadding(dp(20), dp(16), dp(20), dp(16));
        notice.setBackground(theme.outlinedPanel(theme.surface, dp(12), dp(1)));
        return notice;
    }

    /** A device owner claims HOME silently in pinAsHomeActivity. */
    private Button defaultLauncherPrompt(KioskTheme theme) {
        // The package manager may not have applied the policy yet. A TV chooses its home app
        // itself, and its settings answer this request with an empty stub.
        if (KioskDeviceAdminReceiver.isDeviceOwner(this)
                || getPackageName().equals(resolvedHomePackage())
                || !KioskConfig.hasTouchscreen(this)) {
            return null;
        }
        Button setDefault = secondaryButton(theme, getString(R.string.set_default_launcher));
        setDefault.setOnClickListener(view -> {
            // Lock task would refuse the launch outright.
            releaseForOtherApp();
            try {
                startActivity(new Intent(android.provider.Settings.ACTION_HOME_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (ActivityNotFoundException unavailable) {
                // Some OEM builds bury or omit this screen; say where to go.
                Toast.makeText(this, R.string.set_default_launcher_unavailable,
                        Toast.LENGTH_LONG).show();
            }
        });
        return setDefault;
    }

    private String resolvedHomePackage() {
        android.content.pm.ResolveInfo resolved = getPackageManager().resolveActivity(
                new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0);
        return resolved == null || resolved.activityInfo == null
                ? null : resolved.activityInfo.packageName;
    }

    private boolean isDeviceOwner() {
        try {
            DevicePolicyManager policy = getSystemService(DevicePolicyManager.class);
            return policy != null && policy.isDeviceOwnerApp(getPackageName());
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    /** None is normal for a sideloaded APK. */
    @SuppressWarnings("deprecation")
    private String installerPackageName() {
        try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                return getPackageManager().getInstallSourceInfo(getPackageName())
                        .getInstallingPackageName();
            }
            return getPackageManager().getInstallerPackageName(getPackageName());
        } catch (Exception unavailable) {
            // An OEM package manager throwing here must not stop the kiosk from starting.
            Log.w(TAG, "Could not determine the install source", unavailable);
            return null;
        }
    }

    private void showAbout() {
        currentScreen = this::showAbout;
        configurationVisible = true;
        recorderVisible = false;
        publishOperatorScreenState();
        applyKioskPolicy();
        KioskTheme theme = currentTheme();
        LinearLayout page = pageColumn(theme);
        page.addView(pageHeading(theme, "About", appVersionSummary(),
                this::showSettings), matchWrap());

        List<View> cards = new ArrayList<>();
        for (String[][] facts : aboutCards(this)) {
            LinearLayout card = card(theme, facts[0][0]);
            for (int row = 1; row < facts.length; row++) {
                addAboutRow(card, theme, facts[row][0], facts[row][1]);
            }
            cards.add(card);
        }

        page.addView(cardGrid(theme, cards), matchWrap());

        setContentView(scrollPage(theme, page));
    }

    static String[][][] aboutCards(Context context) {
        String version = "unknown";
        long code = -1;
        try {
            android.content.pm.PackageInfo info = context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), 0);
            version = info.versionName == null ? "unknown" : info.versionName;
            code = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P
                    ? info.getLongVersionCode() : info.versionCode;
        } catch (Exception unavailable) {
            Log.w(TAG, "Could not read the app version", unavailable);
        }
        String engine = "unknown";
        try {
            android.content.pm.PackageInfo provider = WebView.getCurrentWebViewPackage();
            if (provider != null) {
                engine = provider.packageName + " " + provider.versionName;
            }
        } catch (RuntimeException unavailable) {
            Log.w(TAG, "Could not read the WebView provider version", unavailable);
        }
        return new String[][][] {
                {{context.getString(R.string.app_name)},
                        {"Version", version},
                        {"Build", Long.toString(code)},
                        {"Package", context.getPackageName()}},
                {{"This panel"},
                        {"Model", android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL},
                        {"Android", android.os.Build.VERSION.RELEASE + " (API "
                                + android.os.Build.VERSION.SDK_INT + ")"},
                        {"Rendering engine", engine},
                        {"Device owner", KioskService.isDeviceOwner(context) ? "yes" : "no"}},
                // The Android robot is shared by Google under CC BY 3.0, and this is its credit;
                // every glyph is drawn after Google's Material Symbols.
                {{"Credits"},
                        {"Eclipse Paho", "MQTT client (EPL/EDL)"},
                        {"ZXing", "QR codes (Apache 2.0)"},
                        {"Bouncy Castle", "ESPHome encryption (Bouncy Castle Licence)"},
                        {"AndroidX Media3", "RTSP cameras (Apache 2.0)"},
                        {"Android robot", context.getString(R.string.android_robot_attribution)},
                        {"Icons", "After Material Symbols by Google (Apache 2.0)"}},
        };
    }

    private int singlePanelWidth() {
        return getResources().getConfiguration().screenWidthDp >= 720
                ? dp(640) : ViewGroup.LayoutParams.MATCH_PARENT;
    }

    private LinearLayout.LayoutParams singlePanelParams() {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                singlePanelWidth(), ViewGroup.LayoutParams.WRAP_CONTENT);
        params.gravity = Gravity.CENTER_HORIZONTAL;
        params.topMargin = dp(16);
        return params;
    }

    /**
     * Under lock task there is no browser to open a link in. The canonical text is shown byte for
     * byte.
     */
    private void showLegalDocument(int titleRes, int bodyRes) {
        currentScreen = () -> showLegalDocument(titleRes, bodyRes);
        configurationVisible = true;
        recorderVisible = false;
        publishOperatorScreenState();
        applyKioskPolicy();
        KioskTheme theme = currentTheme();
        LinearLayout page = pageColumn(theme);
        // The version: the terms themselves say "the version they apply to is shown on the About
        // screen".
        page.addView(pageHeading(theme, getString(titleRes), appVersionSummary(),
                this::showSettings), matchWrap());

        int documentWidth = singlePanelWidth();

        LinearLayout bodyCard = card(theme, "");
        addDocumentBlocks(bodyCard, theme, readRawText(bodyRes));
        page.addView(bodyCard, singlePanelParams());

        TextView published = new FlushText(this);
        published.setText(getString(R.string.legal_also_published, getString(
                bodyRes == R.raw.privacy
                        ? R.string.legal_privacy_url : R.string.legal_terms_url)) + ".");
        published.setTextSize(13);
        published.setTextColor(theme.subtext);
        published.setPadding(dp(18), 0, dp(18), 0);
        LinearLayout.LayoutParams publishedParams = new LinearLayout.LayoutParams(
                documentWidth, ViewGroup.LayoutParams.WRAP_CONTENT);
        publishedParams.gravity = Gravity.CENTER_HORIZONTAL;
        publishedParams.topMargin = dp(8);
        page.addView(published, publishedParams);

        setContentView(scrollPage(theme, page));
    }

    /** From res/raw, because aapt collapses the newlines of a <string>. */
    private void addDocumentBlocks(LinearLayout parent, KioskTheme theme, String text) {
        for (String block : text.trim().split("\n\\s*\n")) {
            String content = block.trim();
            if (content.isEmpty()) {
                continue;
            }
            TextView view = new FlushText(this);
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (isDocumentHeading(content)) {
                view.setText(content);
                view.setTextSize(13);
                view.setTextColor(theme.accent);
                view.setLetterSpacing(0.10f);
                params.topMargin = dp(26);
            } else {
                view.setText(content);
                view.setTextSize(14);
                view.setTextColor(theme.text);
                view.setLineSpacing(dp(4), 1.0f);
                view.setTextIsSelectable(true);
                params.topMargin = dp(8);
            }
            parent.addView(view, params);
        }
    }

    /**
     * At least one real letter is required, so a bullet line or a bare number is not taken for a
     * heading.
     */
    private static boolean isDocumentHeading(String block) {
        if (block.length() > 60 || block.indexOf('\n') >= 0) {
            return false;
        }
        boolean sawLetter = false;
        for (char c : block.toCharArray()) {
            if (Character.isLetter(c)) {
                sawLetter = true;
                if (Character.isLowerCase(c)) {
                    return false;
                }
            }
        }
        return sawLetter;
    }

    private String readRawText(int rawRes) {
        try (java.io.InputStream in = getResources().openRawResource(rawRes);
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
            return new String(out.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
        } catch (java.io.IOException | RuntimeException unavailable) {
            Log.w(TAG, "Could not read document resource", unavailable);
            return "This document could not be loaded.";
        }
    }

    private void addAboutRow(LinearLayout parent, KioskTheme theme, String label, String value) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);

        TextView labelView = new FlushText(this);
        labelView.setText(label);
        labelView.setTextSize(14);
        labelView.setTextColor(theme.subtext);
        row.addView(labelView, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 4f));

        TextView valueView = new FlushText(this);
        valueView.setText(value);
        valueView.setTextSize(14);
        valueView.setTextColor(theme.text);
        row.addView(valueView, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 6f));

        LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowParams.topMargin = dp(10);
        parent.addView(row, rowParams);
    }

    private String appVersionSummary() {
        return getString(R.string.app_name) + " " + appVersionName()
                + " (build " + appVersionCode() + ")";
    }

    private String appVersionName() {
        try {
            String name = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            return name == null ? "unknown" : name;
        } catch (Exception unavailable) {
            Log.w(TAG, "Could not read the app version name", unavailable);
            return "unknown";
        }
    }

    @SuppressWarnings("deprecation")
    private long appVersionCode() {
        try {
            android.content.pm.PackageInfo info =
                    getPackageManager().getPackageInfo(getPackageName(), 0);
            return android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P
                    ? info.getLongVersionCode() : info.versionCode;
        } catch (Exception unavailable) {
            Log.w(TAG, "Could not read the app version code", unavailable);
            return -1;
        }
    }


    private static final int MAX_CONTENT_DP = 1000;

    private LinearLayout pageColumn(KioskTheme theme) {
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setBackgroundColor(theme.base);
        int side = dp(gutterDp());
        column.setPadding(side, dp(12), side, dp(32));
        return column;
    }

    private int gutterDp() {
        int widthDp = getResources().getConfiguration().screenWidthDp;
        int sideDp = Math.max(widthDp >= 600 ? 24 : 16, Math.round(widthDp * 0.05f));
        return widthDp - sideDp * 2 > MAX_CONTENT_DP
                ? (widthDp - MAX_CONTENT_DP) / 2 : sideDp;
    }

    private int contentWidthDp() {
        return getResources().getConfiguration().screenWidthDp - gutterDp() * 2;
    }

    private int widthClass() {
        int widthDp = getResources().getConfiguration().screenWidthDp;
        return widthDp >= 840 ? 2 : widthDp >= 600 ? 1 : 0;
    }

    private View paneOf(View content) {
        if (widthClass() != 1) {
            return content;
        }
        // Capped at measure time, against the width the holder really gets: screenWidthDp does not
        // count the cutout and the navigation bar of a phone laid on its side.
        FrameLayout holder = new FrameLayout(this) {
            @Override
            protected void onMeasure(int widthSpec, int heightSpec) {
                int width = MeasureSpec.getSize(widthSpec);
                if (getChildCount() > 0) {
                    getChildAt(0).getLayoutParams().width = Math.min(width, dp(640));
                }
                super.onMeasure(widthSpec, heightSpec);
            }
        };
        holder.addView(content, new FrameLayout.LayoutParams(dp(640),
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL));
        return holder;
    }

    private LinearLayout listHead(KioskTheme theme, String title, TextView count) {
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(cardTitle(theme, title), new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        count.setTextColor(theme.subtext);
        count.setTextSize(12);
        head.addView(count, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return head;
    }

    private LinearLayout.LayoutParams listHeadParams(boolean wide) {
        LinearLayout.LayoutParams params = matchWrap();
        if (wide) {
            params.topMargin = dp(8);
            params.bottomMargin = dp(8);
            params.leftMargin = dp(16);
            params.rightMargin = dp(16);
        }
        return params;
    }

    private LinearLayout navPanel(KioskTheme theme) {
        LinearLayout nav = new LinearLayout(this);
        nav.setOrientation(LinearLayout.VERTICAL);
        nav.setBackground(theme.panel(theme.card, dp(12)));
        nav.setPadding(dp(8), dp(8), dp(8), dp(8));
        return nav;
    }

    private PanesRow listDetailPair(View nav, View detail, String item) {
        PanesRow pair = new PanesRow();
        LinearLayout.LayoutParams navParams = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 2f);
        navParams.rightMargin = dp(24);
        pair.addView(nav, navParams);
        pair.addView(detail, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 3f));
        pair.first = nav;
        pair.second = detail;
        pair.item = item;
        return pair;
    }

    private final class PanesRow extends LinearLayout {
        View first;
        View second;
        String item = "";
        boolean scrollEach = true;

        PanesRow() {
            super(KioskActivity.this);
            setOrientation(LinearLayout.HORIZONTAL);
            setBaselineAligned(false);
        }

        void scrollEachPane() {
            LinearLayout.LayoutParams own = (LinearLayout.LayoutParams) getLayoutParams();
            own.height = 0;
            own.weight = 1f;
            setLayoutParams(own);
            for (View pane : new View[] {first, second}) {
                int at = indexOfChild(pane);
                ViewGroup.LayoutParams params = pane.getLayoutParams();
                removeView(pane);
                ScrollView scroller = new ScrollView(KioskActivity.this);
                scroller.setVerticalScrollBarEnabled(false);
                scroller.setClipToPadding(false);
                scroller.setPadding(0, 0, 0, dp(16));
                scroller.addView(pane, new ScrollView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                LinearLayout.LayoutParams paneParams = new LinearLayout.LayoutParams(
                        (LinearLayout.LayoutParams) params);
                paneParams.height = ViewGroup.LayoutParams.MATCH_PARENT;
                addView(scroller, at, paneParams);
            }
        }

        int[] paneScrolls() {
            if (!(first.getParent() instanceof ScrollView)) {
                return null;
            }
            return new int[] {((ScrollView) first.getParent()).getScrollY(),
                ((ScrollView) second.getParent()).getScrollY()};
        }


    }

    private void addListRow(LinearLayout list, KioskTheme theme, View row, boolean first) {
        LinearLayout.LayoutParams params = navRowParams();
        params.topMargin = first ? dp(8) : 0;
        View previous = list.getTag() instanceof View ? (View) list.getTag() : null;
        if (previous != null && previous.getParent() == list) {
            paintSegment(theme, previous, false);
        }
        Object[] state = row.getTag(R.id.segment_state) instanceof Object[]
                ? (Object[]) row.getTag(R.id.segment_state) : new Object[] {first, null};
        state[0] = first;
        row.setTag(R.id.segment_state, state);
        paintSegment(theme, row, true);
        if (row.getPaddingLeft() == 0 && row.getPaddingRight() == 0) {
            row.setPadding(dp(16), row.getPaddingTop(), dp(16), row.getPaddingBottom());
        }
        if (!first) {
            params.topMargin = dp(2);
        }
        list.setTag(row);
        list.addView(row, params);
    }

    private void paintSegment(KioskTheme theme, View row, boolean last) {
        Object[] state = (Object[]) row.getTag(R.id.segment_state);
        boolean first = Boolean.TRUE.equals(state[0]);
        int fill = state[1] instanceof Integer ? (Integer) state[1] : theme.cardHigh;
        android.graphics.drawable.Drawable shape = segment(theme, first, last, fill);
        row.setBackground(row.hasOnClickListeners()
                ? theme.ripple(shape, segment(theme, first, last, Color.WHITE), theme.text)
                : shape);
    }

    private void addMenuRow(LinearLayout list, KioskTheme theme, LinearLayout row,
            boolean first, boolean chosen, Runnable open) {
        sizeMenuRow(row);
        row.setTag(R.id.segment_state,
                new Object[] {first, chosen ? theme.secondaryContainer : theme.cardHigh});
        if (open != null) {
            row.setOnClickListener(view -> open.run());
        }
        TextView name = (TextView) ((ViewGroup) row.getChildAt(1)).getChildAt(0);
        name.setTextColor(chosen ? theme.onSecondaryContainer : theme.text);
        name.setTypeface(chosen ? MEDIUM : Typeface.DEFAULT);
        addListRow(list, theme, row, first);
    }

    private void sizeMenuRow(LinearLayout row) {
        row.setMinimumHeight(dp(64));
        row.setPadding(dp(16), dp(8), dp(16), dp(8));
        row.getChildAt(1).setMinimumHeight(dp(48));
        ((LinearLayout.LayoutParams) row.getChildAt(0).getLayoutParams()).rightMargin = dp(20);
    }

    private android.graphics.drawable.Drawable segment(KioskTheme theme, boolean first,
            boolean last, int fill) {
        android.graphics.drawable.GradientDrawable shape =
                new android.graphics.drawable.GradientDrawable();
        shape.setColor(fill);
        float big = dp(16);
        float small = dp(4);
        shape.setCornerRadii(new float[] {first ? big : small, first ? big : small,
            first ? big : small, first ? big : small, last ? big : small, last ? big : small,
            last ? big : small, last ? big : small});
        return shape;
    }

    private static LinearLayout.LayoutParams navRowParams() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private void markChosen(KioskTheme theme, LinearLayout row, boolean on, Runnable open) {
        sizeMenuRow(row);
        row.setBackground(theme.ripple(theme.pill(on ? theme.secondaryContainer
                : Color.TRANSPARENT), theme.pill(Color.WHITE), theme.text));
        if (open != null) {
            row.setOnClickListener(view -> open.run());
        }
        TextView name = (TextView) ((ViewGroup) row.getChildAt(1)).getChildAt(0);
        name.setTextColor(on ? theme.onSecondaryContainer : theme.text);
        name.setTypeface(on ? MEDIUM : Typeface.DEFAULT);
    }

    private LinearLayout pageHeading(KioskTheme theme, String title, String subtitle) {
        return pageHeading(theme, titleText(theme, title), subtitle, null, null, null);
    }

    private LinearLayout pageHeading(KioskTheme theme, String title, String subtitle,
            Runnable back) {
        return pageHeading(theme, titleText(theme, title), subtitle, null, back, null);
    }


    private TextView titleText(KioskTheme theme, String title) {
        TextView main = new FlushText(this);
        main.setText(title);
        main.setTextColor(theme.text);
        main.setTextSize(24);
        return main;
    }


    private LinearLayout pageHeading(KioskTheme theme, TextView main, String subtitle,
            View beside) {
        return pageHeading(theme, main, subtitle, beside, null, null);
    }

    private LinearLayout pageHeading(KioskTheme theme, TextView main, String subtitle,
            View beside, Runnable back, View trailing) {
        return pageHeading(theme, main, subtitle, beside, back, trailing, false);
    }

    private LinearLayout pageHeading(KioskTheme theme, TextView main, String subtitle,
            View beside, Runnable back, View trailing, boolean readings) {
        pendingBack = back;
        LinearLayout heading = new LinearLayout(this);
        heading.setOrientation(LinearLayout.HORIZONTAL);
        heading.setGravity(Gravity.CENTER_VERTICAL);
        heading.setMinimumHeight(dp(64));

        if (back != null) {
            ImageButton arrow = iconButton(theme, R.drawable.ic_back, "Back");
            arrow.setOnClickListener(view -> back.run());
            LinearLayout.LayoutParams arrowParams = new LinearLayout.LayoutParams(dp(48), dp(48));
            arrowParams.rightMargin = dp(8);
            heading.addView(arrow, arrowParams);
        }

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        if (beside == null) {
            titles.addView(main);
        } else {
            // A horizontal LinearLayout measures in order, and a long name would push the pencil
            // off the row.
            LinearLayout titleRow = new LinearLayout(this);
            titleRow.setOrientation(LinearLayout.HORIZONTAL);
            titleRow.setGravity(Gravity.CENTER_VERTICAL);
            titleRow.addView(main, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            LinearLayout.LayoutParams besideParams = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            besideParams.leftMargin = dp(4);
            titleRow.addView(beside, besideParams);
            titleRow.addOnLayoutChangeListener((view, l, t, r, b, ol, ot, or, ob) -> {
                int room = (r - l) - beside.getWidth() - besideParams.leftMargin;
                if (room > 0 && main.getMaxWidth() != room) {
                    main.setMaxWidth(room);
                }
            });
            titles.addView(titleRow);
        }
        if (subtitle != null && !subtitle.isEmpty()) {
            TextView sub = new FlushText(this);
            sub.setText(subtitle);
            sub.setTextColor(theme.subtext);
            sub.setTextSize(readings ? 16 : 12);
            titles.addView(sub);
        }
        LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        titleParams.rightMargin = dp(12);
        heading.addView(titles, titleParams);

        if (readings) {
            heading.addView(buildStatusChip(theme), new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        if (trailing != null) {
            LinearLayout.LayoutParams trailingParams = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            trailingParams.leftMargin = dp(8);
            heading.addView(trailing, trailingParams);
        }
        mainHandler.removeCallbacks(overlayTask);
        mainHandler.post(overlayTask);
        return heading;
    }

    /**
     * Updated in place: rebuilding it every second would lay out the heading again and again, and
     * the window would never be idle.
     */
    private View buildStatusChip(KioskTheme theme) {
        LinearLayout chip = new LinearLayout(this);
        chip.setOrientation(LinearLayout.VERTICAL);
        chip.setGravity(Gravity.END);

        batteryIcon = new StatusIcon(this, theme, StatusIcon.Kind.BATTERY);
        batteryValue = chipValue(theme, "--", 14);
        addChipRow(chip, chipRow(dp(17), batteryIcon, batteryValue));

        addressValue = chipValue(theme, "--", 14);
        addChipRow(chip, chipRow(dp(17),
                new StatusIcon(this, theme, StatusIcon.Kind.ADDRESS), addressValue));

        LinearLayout load = new LinearLayout(this);
        load.setOrientation(LinearLayout.HORIZONTAL);
        load.setGravity(Gravity.CENTER_VERTICAL | Gravity.END);
        ramValue = chipValue(theme, "--", 14);
        load.addView(chipRow(dp(17),
                new StatusIcon(this, theme, StatusIcon.Kind.MEMORY), ramValue));
        cpuValue = chipValue(theme, "--", 14);
        LinearLayout cpu = chipRow(dp(17),
                new StatusIcon(this, theme, StatusIcon.Kind.CPU), cpuValue);
        LinearLayout.LayoutParams cpuParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cpuParams.leftMargin = dp(12);
        load.addView(cpu, cpuParams);
        LinearLayout.LayoutParams loadParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        loadParams.topMargin = dp(2);
        loadParams.gravity = Gravity.END;
        chip.addView(load, loadParams);

        statusChipTheme = theme;
        updateStatusChip();
        return chip;
    }

    private boolean updateStatusChip() {
        if (batteryValue == null || statusChipTheme == null) {
            return false;
        }
        if (batteryValue.getParent() == null) {
            clearStatusChip();
            return false;
        }
        KioskTheme theme = statusChipTheme;
        SystemStats.RuntimeFacts facts = KioskRuntimeState.lastFacts();
        SystemStats.Sample sample = KioskRuntimeState.lastSample();

        int percent = facts != null && facts.batteryPercent >= 0
                ? (int) Math.round(facts.batteryPercent) : -1;
        boolean charging = facts != null && facts.charging;
        batteryValue.setText(percent < 0 || facts == null
                ? "--" : percent + "% " + SystemStats.chargeStateLabel(facts));
        batteryValue.setTextColor(
                percent >= 0 && percent < StatusIcon.LOW_BATTERY_PERCENT && !charging
                        ? theme.bad : theme.subtext);
        batteryIcon.battery(percent, facts != null && facts.plugged);

        addressValue.setText(facts == null || facts.ipAddress.isEmpty() ? "--" : facts.ipAddress);

        if (sample != null && sample.memTotalKb != SystemStats.UNKNOWN) {
            long used = SystemStats.usedPercent(sample.memUsedKb(), sample.memTotalKb);
            ramValue.setText(used < 0 ? "--" : used + "%");
            cpuValue.setText(SystemStats.percent(sample.cpuBusyPercent));
        }
        return true;
    }

    private void clearStatusChip() {
        batteryValue = null;
        batteryIcon = null;
        addressValue = null;
        ramValue = null;
        cpuValue = null;
        statusChipTheme = null;
    }

    /**
     * A vertical LinearLayout hands out MATCH_PARENT by default, and such a child does not widen a
     * wrap-content parent, so a long network name would be cut.
     */
    private void addChipRow(LinearLayout chip, LinearLayout row) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.gravity = Gravity.END;
        chip.addView(row, params);
    }

    private LinearLayout chipRow(int iconSize, StatusIcon icon, TextView value) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL | Gravity.END);
        row.addView(value);
        LinearLayout.LayoutParams iconParams = new LinearLayout.LayoutParams(iconSize, iconSize);
        iconParams.leftMargin = dp(6);
        row.addView(icon, iconParams);
        return row;
    }

    private TextView chipValue(KioskTheme theme, String text, int textSize) {
        TextView view = new FlushText(this);
        view.setText(text);
        view.setTextSize(textSize);
        view.setTextColor(textSize >= 18 ? theme.text : theme.subtext);
        return view;
    }


    private LinearLayout card(KioskTheme theme, String title) {
        LinearLayout group = new LinearLayout(this);
        group.setOrientation(LinearLayout.VERTICAL);
        group.setBackground(theme.panel(theme.card, dp(12)));
        int pad = dp(16);
        group.setPadding(pad, pad, pad, dp(20));
        if (title != null && !title.isEmpty()) {
            group.addView(cardTitle(theme, title));
        }
        return group;
    }

    private TextView cardTitle(KioskTheme theme, String title) {
        TextView heading = new FlushText(this);
        heading.setText(title);
        heading.setTextColor(theme.text);
        heading.setTextSize(16);
        heading.setTypeface(MEDIUM);
        heading.setPadding(0, 0, 0, dp(4));
        return heading;
    }


    private TextView fieldCaption(KioskTheme theme, String label) {
        TextView caption = new FlushText(this);
        int aside = label.indexOf(" (");
        if (aside >= 0) {
            SpannableString styled = new SpannableString(label);
            styled.setSpan(new RelativeSizeSpan(12f / 13f), aside, label.length(),
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            caption.setText(styled);
        } else {
            caption.setText(label);
        }
        caption.setTextColor(theme.subtext);
        caption.setTextSize(13);
        caption.setTypeface(MEDIUM);
        return caption;
    }


    private TextView addField(LinearLayout parent, KioskTheme theme, String label,
            EditText input) {
        FrameLayout frame = new FrameLayout(this);
        FrameLayout.LayoutParams inputParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        inputParams.topMargin = dp(8);
        frame.addView(input, inputParams);
        TextView caption = new FlushText(this);
        caption.setText(label);
        caption.setTextColor(theme.subtext);
        caption.setTextSize(12);
        caption.setSingleLine(true);
        caption.setEllipsize(android.text.TextUtils.TruncateAt.END);
        caption.setBackgroundColor(theme.card);
        caption.setPadding(dp(4), 0, dp(4), 0);
        FrameLayout.LayoutParams captionParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        captionParams.gravity = Gravity.TOP | Gravity.START;
        captionParams.leftMargin = dp(12);
        frame.addView(caption, captionParams);
        if (input.getId() == View.NO_ID) {
            input.setId(View.generateViewId());
        }
        caption.setLabelFor(input.getId());
        LinearLayout.LayoutParams frameParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        frameParams.topMargin = dp(16);
        parent.addView(frame, frameParams);
        return caption;
    }

    private TextView addField(LinearLayout parent, KioskTheme theme, String label,
            EditText input, String support) {
        TextView caption = addField(parent, theme, label, input);
        TextView note = new FlushText(this);
        note.setText(support);
        note.setTextColor(theme.subtext);
        note.setTextSize(12);
        note.setPadding(dp(16), 0, dp(16), 0);
        LinearLayout.LayoutParams noteParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        noteParams.topMargin = dp(4);
        parent.addView(note, noteParams);
        return caption;
    }

    private static final int FIELD_BOX_TOP_DP = 24;

    private void addBesideBox(LinearLayout row, View... buttons) {
        LinearLayout slot = new LinearLayout(this);
        slot.setOrientation(LinearLayout.HORIZONTAL);
        slot.setGravity(Gravity.CENTER_VERTICAL);
        for (View button : buttons) {
            LinearLayout.LayoutParams gap = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            gap.leftMargin = dp(8);
            slot.addView(button, gap);
        }
        LinearLayout.LayoutParams slotParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT);
        slotParams.topMargin = dp(FIELD_BOX_TOP_DP);
        row.addView(slot, slotParams);
    }

    private static View fieldOf(TextView caption) {
        return caption.getParent() instanceof View ? (View) caption.getParent() : caption;
    }

    private void outlineField(EditText field, KioskTheme theme, int colour, int strokeDp) {
        field.setBackground(theme.outlinedPanel(Color.TRANSPARENT, dp(4), dp(strokeDp), colour));
    }


    private EditText themedInput(KioskTheme theme, String value, boolean secret) {
        EditText input = new EditText(this);
        input.setText(value);
        input.setSingleLine(true);
        // With no navigation bar there is no Back key to dismiss the keyboard, so every field
        // offers Done.
        input.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE);
        input.setOnEditorActionListener((view, actionId, event) -> {
            hideKeyboard(view);
            return true;
        });
        // Some keyboards read a full stop as the end of a sentence, add a space after it and
        // correct words, which silently corrupts a host name. TYPE_TEXT_FLAG_NO_SUGGESTIONS does
        // not stop the space, so the plain boxes use the visible-password variation.
        input.setInputType(InputType.TYPE_CLASS_TEXT | (secret
                ? InputType.TYPE_TEXT_VARIATION_PASSWORD
                : InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                        | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS));
        // The password variations switch Android to monospace.
        input.setTypeface(Typeface.DEFAULT);
        input.setTextColor(theme.text);
        input.setTextSize(16);
        input.setHintTextColor(theme.subtext);
        outlineField(input, theme, theme.border, 1);
        input.setMinHeight(dp(56));
        input.setMinimumHeight(dp(56));
        input.setGravity(Gravity.CENTER_VERTICAL);
        input.setPadding(dp(16), 0, dp(16), 0);
        return input;
    }

    private EditText proseInput(KioskTheme theme, String value) {
        EditText input = themedInput(theme, value, false);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        return input;
    }


    private static ColorStateList selectionTint(KioskTheme theme) {
        return new ColorStateList(new int[][] {
                new int[] {-android.R.attr.state_enabled},
                new int[] {android.R.attr.state_checked}, new int[0]},
                new int[] {theme.subtext, theme.accent, theme.subtext});
    }

    /** The platform's own track is a translucent bar that muddies the accent. */
    private Switch themedSwitch(KioskTheme theme, String label, boolean checked) {
        Switch toggle = new Switch(this);
        toggle.setText(label);
        toggle.setTextColor(theme.text);
        toggle.setTextSize(16);
        toggle.setChecked(checked);
        toggle.setMinHeight(dp(48));
        toggle.setMinimumHeight(dp(48));
        toggle.setShowText(false);
        // Nothing to tint: the two drawables carry their own colours, and a tint left over from the
        // platform theme would paint over them.
        toggle.setThumbTintList(null);
        toggle.setTrackTintList(null);
        toggle.setTrackDrawable(switchTrack(theme));
        toggle.setThumbDrawable(switchThumb(theme));
        toggle.setSwitchMinWidth(dp(52));
        toggle.setSwitchPadding(dp(16));
        toggle.setThumbTextPadding(0);
        return toggle;
    }

    /**
     * The side padding tells the platform's Switch where the handle may travel. The Switch sizes
     * itself as twice the handle layer's width plus this padding: 22 dp makes Material's 52.
     */
    private android.graphics.drawable.Drawable switchTrack(KioskTheme theme) {
        android.graphics.drawable.StateListDrawable track =
                new android.graphics.drawable.StateListDrawable();
        track.addState(new int[] {android.R.attr.state_checked}, switchTrackPill(theme, true));
        track.addState(new int[0], switchTrackPill(theme, false));
        return track;
    }

    private android.graphics.drawable.Drawable switchTrackPill(KioskTheme theme, boolean on) {
        android.graphics.drawable.GradientDrawable pill =
                theme.pill(on ? theme.accent : theme.surface);
        if (!on) {
            pill.setStroke(dp(2), theme.border);
        }
        pill.setSize(dp(52), dp(32));
        android.graphics.drawable.LayerDrawable held =
                new android.graphics.drawable.LayerDrawable(
                        new android.graphics.drawable.Drawable[] {pill});
        held.setPadding(dp(4), 0, dp(4), 0);
        return held;
    }

    private android.graphics.drawable.Drawable switchThumb(KioskTheme theme) {
        android.graphics.drawable.StateListDrawable thumb =
                new android.graphics.drawable.StateListDrawable();
        thumb.addState(new int[] {android.R.attr.state_checked},
                switchHandle(theme.onAccent(), R.drawable.ic_check, theme.onPrimaryContainer));
        thumb.addState(new int[0],
                switchHandle(theme.subtext, R.drawable.ic_close, theme.surface));
        return thumb;
    }

    /**
     * The Switch hands the handle the whole height of the track, and a bare oval there becomes an
     * ellipse. A layer with an inset and not an InsetDrawable, whose inset counts as padding, which
     * the Switch takes off the track.
     */
    private android.graphics.drawable.Drawable switchHandle(int fill, int glyph, int ink) {
        android.graphics.drawable.GradientDrawable handle =
                new android.graphics.drawable.GradientDrawable();
        handle.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        handle.setColor(fill);
        handle.setSize(dp(24), dp(24));
        android.graphics.drawable.Drawable mark = getDrawable(glyph).mutate();
        mark.setTint(ink);
        android.graphics.drawable.LayerDrawable held =
                new android.graphics.drawable.LayerDrawable(
                        new android.graphics.drawable.Drawable[] {handle, mark});
        held.setLayerInset(0, -dp(1), dp(4), -dp(1), dp(4));
        held.setLayerSize(1, dp(16), dp(16));
        held.setLayerGravity(1, Gravity.CENTER);
        return held;
    }

    /** sans-serif-medium (500) is the nearest family on API 26 to the web admin's 600. */
    private static final Typeface MEDIUM = Typeface.create("sans-serif-medium", Typeface.NORMAL);


    private final class PillButton extends Button {
        PillButton(Context context) {
            super(context);
        }

        @Override
        public void setBackground(android.graphics.drawable.Drawable background) {
            // The inset would become the padding: the pill's own is kept.
            int left = getPaddingLeft();
            int top = getPaddingTop();
            int right = getPaddingRight();
            int bottom = getPaddingBottom();
            super.setBackground(background == null ? null
                    : new android.graphics.drawable.InsetDrawable(background, 0, dp(4), 0, dp(4)));
            setPadding(left, top, right, bottom);
        }

        @Override
        public void setEnabled(boolean enabled) {
            super.setEnabled(enabled);
            setAlpha(enabled ? 1f : 0.38f);
        }
    }

    private Button pillShaped(Button button, String label, int padXdp) {
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(14);
        button.setTypeface(MEDIUM);
        button.setPadding(dp(padXdp), 0, dp(padXdp), 0);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setMinHeight(dp(48));
        button.setMinimumHeight(dp(48));
        button.setStateListAnimator(null);
        button.setElevation(0);
        return button;
    }

    private Button primaryButton(KioskTheme theme, String label) {
        return filledButton(theme, label, theme.accent);
    }

    private Button filledButton(KioskTheme theme, String label, int fill) {
        int ink = fill == theme.bad ? theme.onBad : theme.onAccent();
        Button button = pillShaped(new PillButton(this), label, 24);
        button.setTextColor(ink);
        button.setBackground(theme.ripple(theme.pill(fill), null, ink));
        return button;
    }

    private Button dangerButton(KioskTheme theme, String label) {
        return filledButton(theme, label, theme.bad);
    }

    private Button dangerOutlinedButton(KioskTheme theme, String label) {
        Button button = pillShaped(new PillButton(this), label, 24);
        button.setTextColor(theme.bad);
        button.setBackground(theme.ripple(theme.pillOutlined(dp(1), theme.bad),
                theme.pill(Color.WHITE), theme.bad));
        return button;
    }

    private Button tonalButton(KioskTheme theme, String label) {
        Button button = pillShaped(new PillButton(this), label, 24);
        button.setTextColor(theme.onSecondaryContainer);
        button.setBackground(theme.ripple(theme.pill(theme.secondaryContainer), null,
                theme.onSecondaryContainer));
        return button;
    }

    private Button secondaryButton(KioskTheme theme, String label) {
        Button button = pillShaped(new PillButton(this), label, 24);
        button.setTextColor(theme.accent);
        button.setBackground(theme.ripple(theme.pillOutlined(dp(1), theme.border),
                theme.pill(Color.WHITE), theme.accent));
        return button;
    }

    private Button textButton(KioskTheme theme, String label) {
        Button button = pillShaped(new PillButton(this), label, 12);
        button.setTextColor(theme.accent);
        button.setBackground(theme.ripple(new android.graphics.drawable.ColorDrawable(
                Color.TRANSPARENT), theme.pill(Color.WHITE), theme.accent));
        return button;
    }

    private Button withPlus(Button button) {
        boolean text = button.getPaddingEnd() < dp(24);
        android.graphics.drawable.Drawable plus = getDrawable(R.drawable.ic_add).mutate();
        plus.setTint(button.getCurrentTextColor());
        plus.setBounds(0, 0, dp(18), dp(18));
        button.setCompoundDrawablesRelative(plus, null, null, null);
        button.setCompoundDrawablePadding(dp(8));
        button.setPaddingRelative(dp(text ? 12 : 16), 0, dp(text ? 16 : 24), 0);
        return button;
    }

    private Button textButtonOnward(KioskTheme theme, String label) {
        Button button = textButton(theme, label);
        android.graphics.drawable.Drawable chevron =
                getDrawable(R.drawable.ic_chevron_right).mutate();
        chevron.setTint(theme.accent);
        chevron.setBounds(0, 0, dp(18), dp(18));
        button.setCompoundDrawablesRelative(null, null, chevron, null);
        button.setCompoundDrawablePadding(dp(4));
        button.setPadding(dp(12), 0, dp(8), 0);
        return button;
    }

    private ImageButton iconButton(KioskTheme theme, int drawable, String description) {
        ImageButton button = new ImageButton(this);
        button.setImageResource(drawable);
        button.setImageTintList(ColorStateList.valueOf(theme.subtext));
        button.setContentDescription(description);
        button.setTooltipText(description);
        button.setScaleType(ImageView.ScaleType.CENTER);
        button.setBackground(theme.ripple(new android.graphics.drawable.ColorDrawable(
                Color.TRANSPARENT), theme.pill(Color.WHITE), theme.text));
        button.setMinimumWidth(dp(48));
        button.setMinimumHeight(dp(48));
        button.setPadding(dp(12), dp(12), dp(12), dp(12));
        return button;
    }

    private ImageButton iconButtonPrimary(KioskTheme theme, int drawable, String description) {
        ImageButton button = iconButton(theme, drawable, description);
        button.setImageTintList(ColorStateList.valueOf(theme.accent));
        return button;
    }

    private ImageButton iconButtonSelected(KioskTheme theme, int drawable, String description) {
        ImageButton button = iconButton(theme, drawable, description);
        button.setImageTintList(ColorStateList.valueOf(theme.onPrimaryContainer));
        android.graphics.drawable.GradientDrawable disc = theme.pill(theme.primaryContainer);
        android.graphics.drawable.LayerDrawable inset =
                new android.graphics.drawable.LayerDrawable(new android.graphics.drawable.Drawable[] {disc});
        inset.setLayerInset(0, dp(4), dp(4), dp(4), dp(4));
        button.setBackground(theme.ripple(inset, theme.pill(Color.WHITE), theme.onPrimaryContainer));
        return button;
    }

    private FrameLayout parkingScene(KioskTheme theme, String titleText, String bodyText,
            boolean withAdmin) {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(theme.base);
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setGravity(Gravity.CENTER);
        int pad = dp(28);
        column.setPadding(pad, pad, pad, pad);

        // The text first, because the picture gets whatever height the text leaves.
        android.util.DisplayMetrics metrics = getResources().getDisplayMetrics();
        int textWidth = metrics.widthPixels - 2 * pad;
        java.util.List<View> lines = new java.util.ArrayList<>();
        TextView title = new FlushText(this);
        title.setText(titleText);
        title.setTextColor(theme.text);
        title.setTextSize(30);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        title.setGravity(Gravity.CENTER);
        title.setLayoutParams(matchWrap());
        lines.add(title);
        TextView body = new FlushText(this);
        body.setText(bodyText);
        body.setTextColor(theme.subtext);
        body.setTextSize(18);
        body.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams bodyParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bodyParams.topMargin = dp(10);
        body.setLayoutParams(bodyParams);
        lines.add(body);
        if (withAdmin && KioskRuntimeState.httpAdminListening()) {
            SystemStats.RuntimeFacts facts = KioskRuntimeState.lastFacts();
            String address = facts == null ? "" : facts.ipAddress;
            TextView admin = new FlushText(this);
            admin.setText(address.isEmpty()
                    ? "The web admin is on, but this device has no network connection."
                    : "Or from another device: " + KioskRuntimeState.httpAdminScheme() + address
                            + ":" + KioskRuntimeState.httpAdminPort());
            admin.setTextColor(address.isEmpty() ? theme.warn : theme.subtext);
            admin.setTextSize(16);
            admin.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams adminParams = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            adminParams.topMargin = dp(22);
            admin.setLayoutParams(adminParams);
            lines.add(admin);
        }
        // The picture is capped to the rest: on a phone held sideways a fixed share would push the
        // text off the screen.
        int textHeight = 0;
        for (View line : lines) {
            line.measure(View.MeasureSpec.makeMeasureSpec(textWidth, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            LinearLayout.LayoutParams params = (LinearLayout.LayoutParams) line.getLayoutParams();
            textHeight += line.getMeasuredHeight() + (params == null ? 0 : params.topMargin);
        }
        int sceneGap = dp(24);
        int sceneRoom = metrics.heightPixels - 2 * pad - textHeight - sceneGap;

        ImageView scene = new ImageView(this);
        scene.setImageResource(R.drawable.parking_billboard);
        scene.setAdjustViewBounds(true);
        scene.setScaleType(ImageView.ScaleType.FIT_CENTER);
        scene.setMaxWidth((int) (metrics.widthPixels * 0.86f));
        scene.setMaxHeight(Math.max(dp(48),
                Math.min((int) (metrics.heightPixels * 0.58f), sceneRoom)));
        LinearLayout.LayoutParams sceneParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sceneParams.gravity = Gravity.CENTER_HORIZONTAL;
        sceneParams.bottomMargin = sceneGap;
        column.addView(scene, sceneParams);
        for (View line : lines) {
            column.addView(line);
        }
        root.addView(column, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        return root;
    }

    private void showParkingPage() {
        showParkingPage("No dashboard yet.", KioskConfig.hasTouchscreen(this)
                ? "Open the Muralis settings and enter one. The panel does the rest."
                : "Hold Back for three seconds, or press Menu, to open the settings and enter"
                        + " one. The panel does the rest.");
    }

    private void showParkingPage(String titleText, String bodyText) {
        currentScreen = () -> showParkingPage(titleText, bodyText);
        clearStatusChip();
        destroyWebView();
        configurationVisible = false;
        if (proBilling != null) {
            proBilling.detachListener();
        }
        recorderVisible = false;
        wizardVisible = false;
        publishOperatorScreenState();
        setDashboardFullscreen(true);
        disableStatusBarIfPinned();
        enterImmersiveMode();

        KioskTheme theme = KioskTheme.of(false);
        FrameLayout root = parkingScene(theme, titleText, bodyText, true);

        addScreensaverLayer(root);
        blackout = new View(this);
        blackout.setBackgroundColor(Color.BLACK);
        blackout.setVisibility(View.GONE);
        blackout.setOnTouchListener((view, event) -> {
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                handleUiCommand("display.wake", -1, null);
            }
            return true;
        });
        root.addView(blackout, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        addScreensaverPreviewCaption(root);
        setContentView(root);
        applyKioskPolicy();
        kioskStopped = KioskConfig.kioskStopped(this);
        if (kioskStopped) {
            blackout.setVisibility(View.VISIBLE);
        }
        int visualOffBoot = KioskConfig.visualOffBootCount(this);
        if (visualOffBoot >= 0 && visualOffBoot == currentBootCount()) {
            blackout.setVisibility(View.VISIBLE);
            setWindowBrightness(1);
            filmOn = true;
        } else {
            setWindowBrightness(-1);
        }
        restoreScreensaverAfterRebuild();
    }

    private void showDashboard(String url) {
        dropDashboardDraft();
        appGoneShowing = false;
        appLockPlate = false;
        if (appLockGone()) {
            appGoneShowing = true;
            showParkingPage(KioskConfig.appLockLabelOf(this) + " is not installed",
                    "Choose another app, or Web page, in the Muralis settings: Dashboard.");
            return;
        }
        appLockPlate = appLockOn();
        String cameras = appLockPlate ? "" : KioskConfig.shownCamerasOf(this);
        java.util.List<Cameras.Tile> cameraTiles = !cameras.isEmpty() && (url == null
                || url.trim().isEmpty() || url.equals(KioskConfig.load(this).dashboardUrl))
                ? KioskService.cameraTiles(this, cameras) : null;
        if (cameraTiles != null && cameraTiles.isEmpty()) {
            showParkingPage("No camera to show",
                    "The camera or group chosen in Dashboard is gone. Choose another in the"
                            + " Muralis settings.");
            return;
        }
        boolean cameraPlate = cameraTiles != null;
        if (!appLockPlate && !cameraPlate
                && (url == null || url.trim().isEmpty())) {
            showParkingPage();
            return;
        }
        // A WebView reflows itself on rotation, and rebuilding this screen would reload the
        // dashboard.
        currentScreen = null;
        clearStatusChip();
        destroyWebView();
        configurationVisible = false;
        if (proBilling != null) {
            proBilling.detachListener();
        }
        recorderVisible = false;
        wizardVisible = false;
        publishOperatorScreenState();
        setDashboardFullscreen(true);
        disableStatusBarIfPinned();
        enterImmersiveMode();
        BrowserOptions.Settings browser = KioskConfig.browserOf(this);
        // The WebView reads isLightTheme from the context it is built with, and Muralis's own theme
        // is a light one. Algorithmic darkening stays off, so a page without a dark look is left as
        // it is.
        webViewDark = browser.dark;
        webView = new WebView(browser.dark ? new android.view.ContextThemeWrapper(this,
                android.R.style.Theme_Material_NoActionBar) : this);
        webView.setBackgroundColor(Color.BLACK);
        webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false);

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);
        // setOffscreenPreRaster stays off: it costs memory and only helps an offscreen WebView.
        applyBrowserOptions(webView, browser);

        // Never in a release: on a userdebug ROM it would let anyone with adb read the dashboard's
        // cookies and stored logins.
        if (BuildConfig.DEBUG) {
            WebView.setWebContentsDebuggingEnabled(true);
        }

        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true);
        webView.setWebViewClient(new KioskWebViewClient());
        webView.setWebChromeClient(new KioskWebChromeClient());

        FrameLayout dashboard = new FrameLayout(this);
        dashboard.addView(webView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        if (cameraPlate) {
            cameraDashboard = new WebView(this);
            cameraDashboard.setBackgroundColor(Color.BLACK);
            CameraView.show(cameraDashboard, cameraTiles, KioskConfig.certificatePinsOf(this),
                    cameraViewOptions(cameraTiles));
            cameraDashboardPaused = false;
            dashboard.addView(cameraDashboard, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        // The page's viewport gets smaller, and Chromium scrolls the focused input into view by
        // itself.
        trackKeyboardInset(dashboard,
                inset -> dashboard.setPadding(0, 0, 0, inset));
        addScreensaverLayer(dashboard);
        blackout = new View(this);
        blackout.setBackgroundColor(Color.BLACK);
        blackout.setVisibility(View.GONE);
        blackout.setOnTouchListener((view, event) -> {
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                handleUiCommand("display.wake", -1, null);
            }
            return true;
        });
        dashboard.addView(blackout, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        addScreensaverPreviewCaption(dashboard);
        addStatsOverlay(dashboard);
        addNetworkWaitLabel(dashboard);
        setContentView(dashboard);
        applyKioskPolicy();
        // Restored, not reset: the nightly restart and the pressure rebuild come through here and
        // must not undo a deliberate dashboard.stop.
        kioskStopped = KioskConfig.kioskStopped(this);
        if (kioskStopped) {
            blackout.setVisibility(View.VISIBLE);
        }
        // Only within the boot it was engaged in, so the panel always boots lit. A dimming restored
        // alone would leave the panel dark while every brightness command is accepted.
        int visualOffBoot = KioskConfig.visualOffBootCount(this);
        if (visualOffBoot >= 0 && visualOffBoot == currentBootCount()) {
            blackout.setVisibility(View.VISIBLE);
            setWindowBrightness(1);
            filmOn = true;
        } else {
            setWindowBrightness(-1);
        }
        restoreScreensaverAfterRebuild();
        resetLoadTracking();
        mainHandler.removeCallbacks(dashboardSupervisor);
        mainHandler.removeCallbacks(frozenPageCheckTask);
        mainHandler.removeCallbacks(serverProbeTask);
        cancelDashboardGate();
        if (appLockPlate || cameraPlate) {
            KioskRuntimeState.clearPage();
            KioskService.publishTelemetrySoon(this);
            if (cameraPlate) {
                mainHandler.postDelayed(cameraDashboardWatch, CAMERA_WATCH_MS);
            }
            return;
        }
        mainHandler.postDelayed(dashboardSupervisor, SUPERVISOR_INTERVAL_MS);
        mainHandler.postDelayed(frozenPageCheckTask, FROZEN_PAGE_CHECK_INTERVAL_MS);
        mainHandler.postDelayed(serverProbeTask, SERVER_PROBE_INTERVAL_MS);
        loadWhenOnline(url);
    }

    /**
     * Muralis is on screen before Wi-Fi associates, and an immediate load would show a Chromium
     * error page.
     */
    private void loadWhenOnline(String url) {
        cancelDashboardGate();
        homeLoad();
        if (NetworkGate.isOnline(this)) {
            beginLoad();
            loadPage(pageUrl(url));
            return;
        }
        showNetworkWaitLabel(true);
        dashboardGate = NetworkGate.whenOnline(this, mainHandler, "The dashboard", () -> {
            showNetworkWaitLabel(false);
            if (webView != null && !kioskStopped) {
                beginLoad();
                loadPage(pageUrl(url));
            }
        });
    }

    private void cancelDashboardGate() {
        if (dashboardGate != null) {
            dashboardGate.cancel();
            dashboardGate = null;
        }
    }

    private void addNetworkWaitLabel(FrameLayout dashboard) {
        networkWaitLabel = new FlushText(this);
        networkWaitLabel.setText("Waiting for the network");
        networkWaitLabel.setTextColor(
                KioskTheme.of(false).subtext);
        networkWaitLabel.setTextSize(18);
        networkWaitLabel.setGravity(Gravity.CENTER);
        networkWaitLabel.setClickable(false);
        networkWaitLabel.setFocusable(false);
        networkWaitLabel.setVisibility(View.GONE);
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.gravity = Gravity.CENTER;
        dashboard.addView(networkWaitLabel, params);
    }

    private void showNetworkWaitLabel(boolean visible) {
        if (networkWaitLabel != null) {
            networkWaitLabel.setVisibility(visible ? View.VISIBLE : View.GONE);
        }
    }

    /**
     * A child of the WebView's own FrameLayout, so it needs no overlay permission. Not clickable,
     * so touches fall through to the dashboard.
     */
    private void addStatsOverlay(FrameLayout dashboard) {
        statsOverlay = addStatsReadout(dashboard);
        statsOverlay.setVisibility(KioskConfig.statsOverlayEnabled(this) ? View.VISIBLE : View.GONE);

        mainHandler.removeCallbacks(overlayTask);
        mainHandler.post(overlayTask);
    }

    private void placeStatsOverlay() {
        placeStatsReadout(statsOverlay);
    }

    private TextView newStatsReadout() {
        TextView readout = new FlushText(this);
        readout.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        readout.setTextSize(OVERLAY_TEXT_SP);
        readout.setBackgroundColor(Color.argb(150, 0, 0, 0));
        int padding = dp(10);
        readout.setPadding(padding, padding, padding, padding);
        readout.setLineSpacing(dp(2), 1.1f);
        readout.setShadowLayer(dp(2), 0, 0, Color.BLACK);
        readout.setClickable(false);
        readout.setFocusable(false);
        readout.setText(renderOverlay());
        return readout;
    }

    private TextView addStatsReadout(FrameLayout frame) {
        TextView readout = newStatsReadout();
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.gravity = Gravity.TOP | Gravity.END;
        params.topMargin = 1;
        params.rightMargin = dp(4);
        frame.addView(readout, params);
        // Placed once the view is attached and knows its insets, and again whenever the insets
        // change.
        readout.setOnApplyWindowInsetsListener((view, insets) -> {
            view.post(() -> placeStatsReadout(readout));
            return insets;
        });
        readout.post(() -> placeStatsReadout(readout));
        // Not on its own size, which changes with every line and would make it flicker.
        frame.addOnLayoutChangeListener((view, l, t, r, b, ol, ot, or, ob) -> {
            if (r - l != or - ol || b - t != ob - ot) {
                view.post(() -> placeStatsReadout(readout));
            }
        });
        return readout;
    }

    private void syncStatsOverApp() {
        boolean wanted = AppLock.appUp && KioskConfig.statsOverlayEnabled(this);
        if (!wanted) {
            if (statsOverApp != null) {
                AppLock.removeOver(this, statsOverApp);
                statsOverApp = null;
            }
            // A drag cut short by Muralis coming forward never sees its lift.
            readoutOverAppDragging = false;
            if (readoutOverAppPickUp != null) {
                mainHandler.removeCallbacks(readoutOverAppPickUp);
                readoutOverAppPickUp = null;
            }
            return;
        }
        if (statsOverApp == null) {
            TextView readout = newStatsReadout();
            readout.setOnTouchListener(this::readoutOverAppTouch);
            int[] at = readoutOverAppPlace(readout);
            if (!AppLock.showReadout(this, readout, at[0], at[1])) {
                return;
            }
            statsOverApp = readout;
        }
        statsOverApp.setText(renderOverlay());
        if (!readoutOverAppDragging) {
            int[] at = readoutOverAppPlace(statsOverApp);
            AppLock.moveReadout(this, statsOverApp, at[0], at[1]);
        }
    }

    private int[] readoutOverAppPlace(TextView readout) {
        android.util.DisplayMetrics screen = new android.util.DisplayMetrics();
        getWindowManager().getDefaultDisplay().getRealMetrics(screen);
        readout.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED);
        // The window's own size once it has one: the unconstrained measure runs a little short.
        int width = Math.max(readout.getMeasuredWidth(), readout.getWidth());
        int height = Math.max(readout.getMeasuredHeight(), readout.getHeight());
        int id = getResources().getIdentifier("status_bar_height", "dimen", "android");
        int bar = id == 0 ? dp(24) : getResources().getDimensionPixelSize(id);
        KioskConfig.OverlayPlace place = KioskConfig.statsOverlayPlace(this);
        int x;
        int y;
        if (place == null) {
            x = screen.widthPixels - width - dp(4);
            y = bar + 1;
        } else {
            int gapX = Math.round(place.x * screen.widthPixels);
            int gapY = Math.round(place.y * screen.heightPixels);
            x = place.right ? screen.widthPixels - width - gapX : gapX;
            y = place.bottom ? screen.heightPixels - height - gapY : gapY;
        }
        x = Math.max(0, Math.min(screen.widthPixels - width, x));
        y = Math.max(0, Math.min(screen.heightPixels - height, y));
        return new int[] {x, y};
    }

    private boolean readoutOverAppDragging;
    private Runnable readoutOverAppPickUp;

    private boolean readoutOverAppTouch(View view, MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                overlayDownX = event.getRawX();
                overlayDownY = event.getRawY();
                overlayGrabDx = event.getX();
                overlayGrabDy = event.getY();
                readoutOverAppPickUp = () -> {
                    readoutOverAppPickUp = null;
                    readoutOverAppDragging = true;
                    view.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
                    view.setAlpha(0.85f);
                };
                mainHandler.postDelayed(readoutOverAppPickUp,
                        android.view.ViewConfiguration.getLongPressTimeout() * 4L / 5);
                return true;
            case MotionEvent.ACTION_MOVE:
                if (readoutOverAppDragging) {
                    android.util.DisplayMetrics screen = new android.util.DisplayMetrics();
                    getWindowManager().getDefaultDisplay().getRealMetrics(screen);
                    int x = Math.round(event.getRawX() - overlayGrabDx);
                    int y = Math.round(event.getRawY() - overlayGrabDy);
                    x = Math.max(0, Math.min(screen.widthPixels - view.getWidth(), x));
                    y = Math.max(0, Math.min(screen.heightPixels - view.getHeight(), y));
                    AppLock.moveReadout(this, view, x, y);
                } else if (readoutOverAppPickUp != null && Math.hypot(
                        event.getRawX() - overlayDownX, event.getRawY() - overlayDownY)
                        > android.view.ViewConfiguration.get(this).getScaledTouchSlop()) {
                    mainHandler.removeCallbacks(readoutOverAppPickUp);
                    readoutOverAppPickUp = null;
                }
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (readoutOverAppPickUp != null) {
                    mainHandler.removeCallbacks(readoutOverAppPickUp);
                    readoutOverAppPickUp = null;
                }
                if (readoutOverAppDragging) {
                    readoutOverAppDragging = false;
                    view.setAlpha(1f);
                    dropReadoutOverApp(view);
                }
                return true;
            default:
                return true;
        }
    }

    private void dropReadoutOverApp(View view) {
        if (!(view.getLayoutParams() instanceof WindowManager.LayoutParams)) {
            return;
        }
        WindowManager.LayoutParams params = (WindowManager.LayoutParams) view.getLayoutParams();
        android.util.DisplayMetrics screen = new android.util.DisplayMetrics();
        getWindowManager().getDefaultDisplay().getRealMetrics(screen);
        boolean right = params.x + view.getWidth() / 2f > screen.widthPixels / 2f;
        boolean bottom = params.y + view.getHeight() / 2f > screen.heightPixels / 2f;
        float gapX = right ? screen.widthPixels - params.x - view.getWidth() : params.x;
        float gapY = bottom ? screen.heightPixels - params.y - view.getHeight() : params.y;
        KioskConfig.edit(this).statsOverlayPlace(right, bottom,
                Math.max(0f, Math.min(1f, gapX / screen.widthPixels)),
                Math.max(0f, Math.min(1f, gapY / screen.heightPixels))).apply();
    }

    private void placeStatsReadout(TextView readout) {
        if (readout == null || readout.getParent() == null) {
            return;
        }
        if (overlayDragging) {
            return;
        }
        FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) readout.getLayoutParams();
        KioskConfig.OverlayPlace place = KioskConfig.statsOverlayPlace(this);
        if (place != null) {
            View parent = (View) readout.getParent();
            int gapX = Math.round(place.x * parent.getWidth());
            int gapY = Math.round(place.y * parent.getHeight());
            // Kept whole on the screen by its natural size, measured unconstrained: its laid-out
            // width is what the last margins left it, and clamping by that squeezes a block at the
            // edge into a narrow column.
            readout.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED);
            gapX = Math.max(0, Math.min(parent.getWidth() - readout.getMeasuredWidth(), gapX));
            gapY = Math.max(0, Math.min(parent.getHeight() - readout.getMeasuredHeight(), gapY));
            int gravity = (place.right ? Gravity.END : Gravity.START)
                    | (place.bottom ? Gravity.BOTTOM : Gravity.TOP);
            int leftMargin = place.right ? 0 : gapX;
            int rightMargin = place.right ? gapX : 0;
            int topMargin = place.bottom ? 0 : gapY;
            int bottomMargin = place.bottom ? gapY : 0;
            if (params.gravity != gravity || params.leftMargin != leftMargin
                    || params.rightMargin != rightMargin || params.topMargin != topMargin
                    || params.bottomMargin != bottomMargin) {
                params.gravity = gravity;
                params.setMargins(leftMargin, topMargin, rightMargin, bottomMargin);
                readout.setLayoutParams(params);
            }
            return;
        }
        View content = (View) readout.getParent();
        int[] location = new int[2];
        content.getLocationOnScreen(location);
        android.view.WindowInsets insets = readout.getRootWindowInsets();
        int bar;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            bar = insets == null ? 0
                    : insets.getInsets(android.view.WindowInsets.Type.statusBars()).top;
        } else {
            bar = insets == null ? 0 : insets.getSystemWindowInsetTop();
        }
        if (location[1] > 0) {
            bar = 0;
        } else if (bar == 0) {
            // Content from the very top and no bar reported: the kiosk, bars hidden. Where the bar
            // would be, from the system's own dimension.
            int id = getResources().getIdentifier("status_bar_height", "dimen", "android");
            bar = id == 0 ? dp(24) : getResources().getDimensionPixelSize(id);
        }
        int margin = bar + 1;
        if (params.topMargin != margin) {
            params.topMargin = margin;
            readout.setLayoutParams(params);
        }
    }

    private CharSequence renderOverlay() {
        return renderOverlay(false);
    }

    private CharSequence renderOverlay(boolean onALightCard) {
        String html = KioskRuntimeState.overlayHtml();
        if (html.isEmpty()) {
            return KioskRuntimeState.overlayText();
        }
        if (onALightCard) {
            html = SystemStats.forLightSurface(html);
        }
        CharSequence rendered = Html.fromHtml(html, Html.FROM_HTML_MODE_LEGACY);
        return rendered == null || rendered.length() == 0
                ? KioskRuntimeState.overlayText() : rendered;
    }

    /** KioskService's notification and sockets would keep Muralis running. */
    private void closeCompletely() {
        stopService(new Intent(this, KioskService.class));
        finishAndRemoveTask();
    }

    private void destroyWebView() {
        unreachable = null;
        releaseCameraFromPage();
        mainHandler.removeCallbacks(overlayTask);
        cancelOverlayPickUp();
        overlayDragging = false;
        mainHandler.removeCallbacks(dashboardSupervisor);
        mainHandler.removeCallbacks(frozenPageCheckTask);
        mainHandler.removeCallbacks(serverProbeTask);
        cancelDashboardGate();
        statsOverlay = null;
        networkWaitLabel = null;
        mainHandler.removeCallbacks(cameraDashboardWatch);
        if (cameraDashboard != null) {
            ViewGroup holder = cameraDashboard.getParent() instanceof ViewGroup
                    ? (ViewGroup) cameraDashboard.getParent() : null;
            if (holder != null) {
                holder.removeView(cameraDashboard);
            }
            CameraView.close(cameraDashboard);
            cameraDashboard = null;
        }
        if (webView != null) {
            webView.stopLoading();
            // Detach before destroying, as Android's contract asks: destroying in place leaves the
            // old tree to deliver onDetachedFromWindow to a dead WebView, which crashes or leaks
            // depending on the provider.
            ViewGroup parent = webView.getParent() instanceof ViewGroup
                    ? (ViewGroup) webView.getParent() : null;
            if (parent != null) {
                parent.removeView(webView);
            }
            // Drop the HTTP disk cache while a WebView still exists to do it: the cache is
            // app-global and survives even the nightly process exit. Cache only: cookies and
            // WebStorage hold the dashboard's login.
            webView.clearCache(true);
            webView.destroy();
            webView = null;
        }
        hideScreensaverSurface();
        screensaverLayer = null;
        screensaverPreviewCaption = null;
        screensaverStage = ScreensaverPolicy.Stage.DASHBOARD;
        screensaverSinceMs = android.os.SystemClock.uptimeMillis();
        blackout = null;
    }

    private void handleUiCommand(String command, int brightnessPercent, String url) {
        handleUiCommand(command, brightnessPercent, url, null);
    }

    /**
     * PixelCopy needs no consent. A request taken while this activity is not in front is refused,
     * never answered with a stale picture.
     */
    private void answerScreenshot() {
        java.util.concurrent.CompletableFuture<byte[]> request =
                KioskRuntimeState.takeScreenshotRequest();
        if (request == null) {
            return;
        }
        View decor = getWindow().getDecorView();
        if (!inFront || decor.getWidth() <= 0 || decor.getHeight() <= 0) {
            request.completeExceptionally(
                    new IllegalStateException(KioskService.SCREEN_NOT_SHOWING));
            return;
        }
        try {
            android.graphics.Bitmap bitmap = android.graphics.Bitmap.createBitmap(
                    decor.getWidth(), decor.getHeight(), android.graphics.Bitmap.Config.ARGB_8888);
            android.view.PixelCopy.request(getWindow(), bitmap, result -> {
                if (result != android.view.PixelCopy.SUCCESS) {
                    bitmap.recycle();
                    request.completeExceptionally(new IllegalStateException(
                            "The panel could not capture the screen (PixelCopy error " + result
                                    + ")"));
                    return;
                }
                new Thread(() -> {
                    try {
                        java.io.ByteArrayOutputStream png = new java.io.ByteArrayOutputStream();
                        bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, png);
                        request.complete(png.toByteArray());
                    } catch (RuntimeException failed) {
                        request.completeExceptionally(new IllegalStateException(
                                "The panel could not encode the screen: " + failed.getMessage()));
                    } finally {
                        bitmap.recycle();
                    }
                }, "MuralisScreenshot").start();
            }, mainHandler);
        } catch (RuntimeException | OutOfMemoryError failed) {
            request.completeExceptionally(new IllegalStateException(
                    "The panel could not capture the screen: " + failed.getMessage()));
        }
    }

    private void showIdentify() {
        boolean overApp = !inFront && AppLock.appUp;
        if (!inFront && !overApp) {
            return;
        }
        FrameLayout content = findViewById(android.R.id.content);
        if (content == null) {
            return;
        }
        if (identifyOverlay != null && identifyOverApp != overApp) {
            endIdentify();
        } else if (identifyOverlay != null && !overApp && identifyOverlay.getParent() != content) {
            endIdentify();
        }
        if (identifyOverlay == null) {
            TextView label = new FlushText(this);
            label.setGravity(Gravity.CENTER);
            label.setTextSize(64);
            label.setTypeface(Typeface.DEFAULT_BOLD);
            label.setTextColor(Color.WHITE);
            label.setBackgroundColor(Color.argb(170, 0, 0, 0));
            label.setShadowLayer(dp(3), 0, 0, Color.BLACK);
            int pad = dp(32);
            label.setPadding(pad, pad, pad, pad);
            label.setFocusable(false);
            if (overApp) {
                label.setOnTouchListener((view, touch) -> {
                    if (touch.getActionMasked() == MotionEvent.ACTION_DOWN) {
                        endIdentify();
                    }
                    return true;
                });
                if (!AppLock.showOver(this, label)) {
                    return;
                }
            } else {
                content.addView(label, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            }
            identifyOverlay = label;
            identifyOverApp = overApp;
        }
        identifyOverlay.setText(FleetProfile.panelName(this));
        identifyOverlay.bringToFront();
        mainHandler.removeCallbacks(identifyEnd);
        mainHandler.postDelayed(identifyEnd, IDENTIFY_MS);
    }

    private void endIdentify() {
        mainHandler.removeCallbacks(identifyEnd);
        TextView label = identifyOverlay;
        identifyOverlay = null;
        if (label != null && identifyOverApp) {
            AppLock.removeOver(this, label);
        } else if (label != null && label.getParent() instanceof ViewGroup) {
            ((ViewGroup) label.getParent()).removeView(label);
        }
        identifyOverApp = false;
        if (inFront) {
            scheduleLockedApp();
        }
    }

    /** Runs on every layout pass, so it touches the views only when something changed. */
    private void syncStatusLight() {
        AppLock.syncLight(this);
        FrameLayout content = findViewById(android.R.id.content);
        StatusLight.State light = KioskConfig.statusLightOf(this);
        boolean dark = blackout != null && blackout.isShown();
        boolean show = content != null && light.on && !dark;
        StatusLightFrame frame = statusLightFrame;
        if (!show) {
            if (frame != null && frame.getParent() instanceof ViewGroup) {
                ((ViewGroup) frame.getParent()).removeView(frame);
            }
            return;
        }
        if (frame == null) {
            frame = new StatusLightFrame(this, dp(16));
            statusLightFrame = frame;
        }
        if (frame.getParent() != content) {
            if (frame.getParent() instanceof ViewGroup) {
                ((ViewGroup) frame.getParent()).removeView(frame);
            }
            content.addView(frame, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        } else if (content.getChildAt(content.getChildCount() - 1) != frame
                && content.getChildAt(content.getChildCount() - 1) != identifyOverlay) {
            frame.bringToFront();
        }
        frame.setColor(StatusLight.argb(light));
    }

    private void goBackIfIdle() {
        if (webView == null || configurationVisible || kioskStopped || !pageAway) {
            return;
        }
        long idle = android.os.SystemClock.uptimeMillis() - screensaverSinceMs;
        if (!BrowserOptions.timeToGoBack(pageAway, idle, KioskConfig.browserBackAfterOf(this))) {
            return;
        }
        String home = KioskConfig.load(this).dashboardUrl;
        if (home.isEmpty()) {
            return;
        }
        Log.i(TAG, "Back to the dashboard after " + (idle / 1000) + " s without a touch");
        beginLoad();
        homeLoad();
        loadPage(pageUrl(home));
    }

    /** The camera sensor cannot share the camera, so it hands it over first. */
    private void grantPagePermissions(android.webkit.PermissionRequest request) {
        BrowserOptions.Settings browser = KioskConfig.browserOf(this);
        java.util.List<String> allowed = new java.util.ArrayList<>();
        // Only the dashboard's own host: a frame from another site, or a site the dashboard links
        // to, gets nothing.
        android.net.Uri origin = request.getOrigin();
        boolean ownHost = origin != null && BrowserOptions.signInHost(
                FleetProfile.fillPlaceholders(this, KioskConfig.load(this).dashboardUrl),
                origin.getHost());
        for (String resource : ownHost ? request.getResources() : new String[0]) {
            if (android.webkit.PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(resource)
                    && browser.pageCamera && checkSelfPermission(
                            android.Manifest.permission.CAMERA)
                            == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                allowed.add(resource);
            } else if (android.webkit.PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(resource)
                    && browser.pageMicrophone && checkSelfPermission(
                            android.Manifest.permission.RECORD_AUDIO)
                            == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                allowed.add(resource);
            }
        }
        Log.i(TAG, "The page asked for " + java.util.Arrays.toString(request.getResources())
                + ", given " + allowed);
        if (allowed.isEmpty()) {
            request.deny();
            return;
        }
        String[] grant = allowed.toArray(new String[0]);
        if (allowed.contains(android.webkit.PermissionRequest.RESOURCE_VIDEO_CAPTURE)
                && !PanelCamera.heldByPage) {
            holdCameraForPage();
            // A moment for the sensor to close the camera, or the page's open finds it busy.
            // Dropped if the camera goes back to the sensor first (the page went or reloaded).
            pendingCameraGrant = () -> {
                pendingCameraGrant = null;
                pageCameraGrantedAt = android.os.SystemClock.uptimeMillis();
                request.grant(grant);
            };
            mainHandler.postDelayed(pendingCameraGrant, CAMERA_HANDOVER_MS);
        } else {
            request.grant(grant);
        }
    }

    private static final long CAMERA_HANDOVER_MS = 1_500;
    private static final long CAMERA_UNUSED_MS = 15_000;
    private long pageCameraGrantedAt;
    private Runnable pendingCameraGrant;
    private final java.util.Set<String> camerasTakenByPage = new java.util.HashSet<>();
    private android.hardware.camera2.CameraManager.AvailabilityCallback pageCameraWatch;

    /**
     * It gets the camera back when Android says the camera is free again, since the WebView says
     * nothing when the page stops its stream.
     */
    private void holdCameraForPage() {
        PanelCamera.heldByPage = true;
        KioskService.refreshSensorsSoon(this);
        pageCameraGrantedAt = Long.MAX_VALUE;
        camerasTakenByPage.clear();
        android.hardware.camera2.CameraManager manager =
                getSystemService(android.hardware.camera2.CameraManager.class);
        if (manager == null) {
            return;
        }
        pageCameraWatch = new android.hardware.camera2.CameraManager.AvailabilityCallback() {
            @Override
            public void onCameraUnavailable(String id) {
                if (android.os.SystemClock.uptimeMillis() >= pageCameraGrantedAt) {
                    camerasTakenByPage.add(id);
                }
            }

            @Override
            public void onCameraAvailable(String id) {
                if (camerasTakenByPage.remove(id) && camerasTakenByPage.isEmpty()) {
                    Log.i(TAG, "The page let go of the camera; the sensor may take it again");
                    releaseCameraFromPage();
                }
            }
        };
        manager.registerAvailabilityCallback(pageCameraWatch, mainHandler);
        mainHandler.removeCallbacks(cameraUnusedCheck);
        mainHandler.postDelayed(cameraUnusedCheck, CAMERA_HANDOVER_MS + CAMERA_UNUSED_MS);
    }

    private final Runnable cameraUnusedCheck = () -> {
        if (PanelCamera.heldByPage && camerasTakenByPage.isEmpty()) {
            releaseCameraFromPage();
        }
    };

    private void releaseCameraFromPage() {
        mainHandler.removeCallbacks(cameraUnusedCheck);
        if (pendingCameraGrant != null) {
            mainHandler.removeCallbacks(pendingCameraGrant);
            pendingCameraGrant = null;
        }
        android.hardware.camera2.CameraManager manager =
                getSystemService(android.hardware.camera2.CameraManager.class);
        if (pageCameraWatch != null && manager != null) {
            manager.unregisterAvailabilityCallback(pageCameraWatch);
        }
        pageCameraWatch = null;
        camerasTakenByPage.clear();
        if (PanelCamera.heldByPage) {
            PanelCamera.heldByPage = false;
            KioskService.refreshSensorsSoon(this);
        }
    }

    /** Android 10 hands the bytes over, older ones keep them in a bundle. */
    private static byte[] certificateBytes(android.net.http.SslCertificate certificate) {
        if (certificate == null) {
            return null;
        }
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                java.security.cert.X509Certificate x509 = certificate.getX509Certificate();
                return x509 == null ? null : x509.getEncoded();
            }
            return android.net.http.SslCertificate.saveState(certificate)
                    .getByteArray("x509-certificate");
        } catch (java.security.cert.CertificateEncodingException | RuntimeException unreadable) {
            return null;
        }
    }

    private View certificateQuestion;

    private void askAboutCertificate(CertificatePins.Waiting offered) {
        CertificatePins.Waiting before = CertificatePins.waiting;
        CertificatePins.waiting = offered;
        KioskService.publishTelemetrySoon(this);
        if (before != null && before.host.equals(offered.host)
                && before.fingerprint.equals(offered.fingerprint) && certificateDismissed) {
            return;
        }
        certificateDismissed = false;
        FrameLayout content = findViewById(android.R.id.content);
        if (content == null || configurationVisible || !inFront) {
            return;
        }
        removeCertificateQuestion();
        KioskTheme theme = currentTheme();
        FrameLayout shade = new FrameLayout(this);
        shade.setBackgroundColor(Color.argb(170, 0, 0, 0));
        shade.setClickable(true);
        LinearLayout box = card(theme, "This page's certificate is not trusted");
        TextView facts = new FlushText(this);
        facts.setTextColor(theme.text);
        facts.setTextSize(15);
        facts.setText(offered.host + "\n"
                + (offered.issuedTo.isEmpty() ? "" : "Issued to " + offered.issuedTo
                        + (offered.validUntil.isEmpty() ? "" : ", valid until "
                                + offered.validUntil) + "\n")
                + "SHA-256 " + offered.fingerprint);
        facts.setTextIsSelectable(false);
        box.addView(facts, matchWrapClose());
        TextView why = new FlushText(this);
        why.setTextColor(theme.subtext);
        why.setTextSize(13);
        why.setText("Trust the certificate only if this is your own server and the fingerprint is the"
                + " one the server shows. A different certificate on this address will be asked about again.");
        box.addView(why, matchWrapClose());
        Button trust = primaryButton(theme, "Trust this certificate");
        Button notNow = secondaryButton(theme, "Not now");
        trust.setOnClickListener(view -> {
            String refused = KioskService.trustCertificate(this, offered.host,
                    offered.fingerprint);
            if (refused != null) {
                Toast.makeText(this, "Not trusted: " + refused + ".", Toast.LENGTH_LONG).show();
            }
        });
        notNow.setOnClickListener(view -> {
            certificateDismissed = true;
            removeCertificateQuestion();
        });
        box.addView(buttonRow(trust, notNow), matchWrap());
        FrameLayout.LayoutParams boxParams = new FrameLayout.LayoutParams(
                Math.min(dp(560), getResources().getDisplayMetrics().widthPixels - dp(32)),
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        shade.addView(box, boxParams);
        content.addView(shade, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        certificateQuestion = shade;
    }

    /**
     * Set when a load is asked for and when a link is followed, not only when a page starts: a
     * newer WebView starts nothing for a load whose certificate was refused.
     */
    private String lastPageStarted;

    private void loadPage(String url) {
        if (appLockPlate) {
            return;
        }
        lastPageStarted = url;
        webView.loadUrl(url);
    }

    private boolean certificateDismissed;

    private void removeCertificateQuestion() {
        View question = certificateQuestion;
        certificateQuestion = null;
        if (question != null && question.getParent() instanceof ViewGroup) {
            ((ViewGroup) question.getParent()).removeView(question);
        }
    }

    private void certificatesChanged() {
        removeCertificateQuestion();
        if (configurationVisible) {
            if (currentScreen != null) {
                redrawInPlace(currentScreen);
            }
            return;
        }
        if (webView != null) {
            String home = KioskConfig.load(this).dashboardUrl;
            String retry = lastPageStarted;
            boolean away = retry != null && !retry.isEmpty() && !home.isEmpty()
                    && BrowserOptions.awayFrom(retry, pageUrl(home));
            String target = retry != null && !retry.isEmpty() ? retry : pageUrl(home);
            // The WebView remembers a certificate it was told to accept; forgotten here. A
            // connection the browser engine keeps open still carries it, so a removed pin is
            // refused from the next new connection, at the latest after the nightly restart.
            webView.clearSslPreferences();
            if (!target.isEmpty()) {
                beginLoad();
                homeLoad();
                loadPage(target);
                if (away) {
                    pageAway = true;
                    touchedSinceHome = true;
                }
            }
        }
    }

    private View popupView;
    private WebView popupWeb;
    private final Runnable popupEnd = this::closePopup;

    private void showPendingPopup() {
        Popup.Request request = Popup.pending;
        FrameLayout content = findViewById(android.R.id.content);
        boolean overApp = !inFront && AppLock.appUp;
        if (request == null || content == null || configurationVisible || (!inFront && !overApp)) {
            return;
        }
        Popup.pending = null;
        if (Popup.stale(request)) {
            Log.i(TAG, "A pop-up waited more than a minute for the screen and was dropped");
            return;
        }
        closePopup();
        KioskTheme theme = currentTheme();
        FrameLayout shade = request.fullscreen ? fullscreenCameras(request)
                : popupCard(request, theme);
        if (overApp) {
            if (!AppLock.showOver(this, shade)) {
                if (popupWeb != null) {
                    CameraView.close(popupWeb);
                    popupWeb = null;
                }
                return;
            }
        } else {
            content.addView(shade, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        popupOverApp = overApp;
        popupView = shade;
        if (!request.tiles.isEmpty()) {
            mainHandler.postDelayed(cameraWatch, CAMERA_WATCH_MS);
        }
        if (request.seconds > 0) {
            mainHandler.postDelayed(popupEnd, request.seconds * 1000L);
        }
        if (request.chime) {
            try {
                android.media.Ringtone chime = android.media.RingtoneManager.getRingtone(this,
                        android.media.RingtoneManager.getDefaultUri(
                                android.media.RingtoneManager.TYPE_NOTIFICATION));
                if (chime != null) {
                    chime.play();
                }
            } catch (RuntimeException silent) {
                Log.w(TAG, "The pop-up's chime could not play", silent);
            }
        }
        Log.i(TAG, "Pop-up shown" + (request.seconds > 0 ? " for " + request.seconds + " s" : ""));
    }

    private FrameLayout popupCard(Popup.Request request, KioskTheme theme) {
        FrameLayout shade = new FrameLayout(this);
        shade.setBackgroundColor(Color.argb(150, 0, 0, 0));
        shade.setClickable(true);
        shade.setOnClickListener(view -> closePopup());
        LinearLayout box = card(theme, request.title.isEmpty() ? null : request.title);
        box.setOnClickListener(view -> closePopup());
        if (!request.message.isEmpty()) {
            TextView message = new FlushText(this);
            message.setTextColor(theme.text);
            message.setTextSize(20);
            message.setText(request.message);
            box.addView(message, matchWrapClose());
        }
        android.util.DisplayMetrics metrics = getResources().getDisplayMetrics();
        if (!request.tiles.isEmpty()) {
            WebView web = new WebView(this);
            web.setOnTouchListener((view, event) -> {
                if (event.getActionMasked() == MotionEvent.ACTION_UP) {
                    closePopup();
                }
                return true;
            });
            CameraView.Options card = new CameraView.Options();
            card.gone = this::closePopup;
            CameraView.show(web, request.tiles, KioskConfig.certificatePinsOf(this), card);
            LinearLayout.LayoutParams webParams = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, (int) (metrics.heightPixels * 0.55f));
            webParams.topMargin = dp(12);
            box.addView(web, webParams);
            popupWeb = web;
        }
        FrameLayout.LayoutParams boxParams = new FrameLayout.LayoutParams(
                Math.min(dp(720), metrics.widthPixels - dp(32)),
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        shade.addView(box, boxParams);
        return shade;
    }

    private FrameLayout fullscreenCameras(Popup.Request request) {
        FrameLayout shade = new FrameLayout(this);
        shade.setBackgroundColor(Color.BLACK);
        shade.setClickable(true);
        WebView web = new WebView(this);
        CameraView.Options full = new CameraView.Options();
        full.zoom = true;
        full.focus = request.tiles.size() > 1;
        full.big = true;
        full.gone = this::closePopup;
        CameraView.show(web, request.tiles, KioskConfig.certificatePinsOf(this), full);
        shade.addView(web, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        popupWeb = web;
        android.widget.ImageButton close = new android.widget.ImageButton(this);
        close.setImageResource(R.drawable.ic_close);
        close.setImageTintList(ColorStateList.valueOf(Color.WHITE));
        android.graphics.drawable.GradientDrawable round =
                new android.graphics.drawable.GradientDrawable();
        round.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        round.setColor(Color.argb(150, 0, 0, 0));
        close.setBackground(round);
        close.setContentDescription("Close");
        close.setOnClickListener(view -> closePopup());
        // Inside the 64 dp corners of the way out, so a corner tap is never taken for Close.
        FrameLayout.LayoutParams closeParams = new FrameLayout.LayoutParams(dp(56), dp(56),
                Gravity.TOP | Gravity.END);
        closeParams.topMargin = dp(80);
        closeParams.rightMargin = dp(16);
        shade.addView(close, closeParams);
        return shade;
    }

    private static final long CAMERA_WATCH_MS = 2_000L;

    private CameraView.Options cameraViewOptions(java.util.List<Cameras.Tile> tiles) {
        CameraView.Options options = new CameraView.Options();
        options.zoom = true;
        options.focus = tiles.size() > 1;
        options.big = true;
        options.layout = tiles.size() > 1 ? KioskConfig.cameraLayoutOf(this) : Cameras.LAYOUT_AUTO;
        String big = KioskConfig.cameraBigOf(this);
        for (int i = 0; i < tiles.size(); i++) {
            if (tiles.get(i).name.equalsIgnoreCase(big)) {
                options.bigTile = i;
            }
        }
        options.names = KioskConfig.cameraNamesOf(this);
        options.gone = this::rebuildCameraDashboard;
        return options;
    }

    private void rebuildCameraDashboard() {
        if (cameraDashboard != null && !configurationVisible) {
            showDashboard(KioskConfig.load(this).dashboardUrl);
        }
    }

    private WebView cameraDashboard;
    private boolean plateShown() {
        return cameraDashboard != null;
    }

    private boolean cameraDashboardPaused;

    private final Runnable cameraDashboardWatch = new Runnable() {
        @Override
        public void run() {
            WebView web = cameraDashboard;
            if (web == null) {
                return;
            }
            android.os.PowerManager power = getSystemService(android.os.PowerManager.class);
            boolean hidden = (power != null && !power.isInteractive())
                    || (blackout != null && blackout.getVisibility() == View.VISIBLE)
                    || screensaverStage != ScreensaverPolicy.Stage.DASHBOARD
                    || !inFront || configurationVisible;
            if (hidden && !cameraDashboardPaused) {
                cameraDashboardPaused = true;
                web.loadUrl("about:blank");
            } else if (!hidden && cameraDashboardPaused) {
                java.util.List<Cameras.Tile> tiles = KioskService.cameraTiles(KioskActivity.this,
                        KioskConfig.shownCamerasOf(KioskActivity.this));
                if (!tiles.isEmpty()) {
                    cameraDashboardPaused = false;
                    CameraView.show(web, tiles, KioskConfig.certificatePinsOf(KioskActivity.this),
                            cameraViewOptions(tiles));
                }
            }
            mainHandler.postDelayed(this, CAMERA_WATCH_MS);
        }
    };

    /** It would otherwise stream all night behind a dark screen. */
    private final Runnable cameraWatch = new Runnable() {
        @Override
        public void run() {
            if (popupView == null || popupWeb == null) {
                return;
            }
            android.os.PowerManager power = getSystemService(android.os.PowerManager.class);
            boolean asleep = power != null && !power.isInteractive();
            boolean dark = blackout != null && blackout.getVisibility() == View.VISIBLE;
            boolean ambient = screensaverStage != ScreensaverPolicy.Stage.DASHBOARD;
            boolean away = !inFront && !popupOverApp;
            if (asleep || dark || ambient || away) {
                Log.i(TAG, "A camera on screen was closed: nobody can see it now");
                closePopup();
                return;
            }
            mainHandler.postDelayed(this, CAMERA_WATCH_MS);
        }
    };

    private void closePopup() {
        mainHandler.removeCallbacks(popupEnd);
        mainHandler.removeCallbacks(cameraWatch);
        View popup = popupView;
        popupView = null;
        if (popup != null && popupOverApp) {
            AppLock.removeOver(this, popup);
        } else if (popup != null && popup.getParent() instanceof ViewGroup) {
            ((ViewGroup) popup.getParent()).removeView(popup);
        }
        popupOverApp = false;
        WebView web = popupWeb;
        popupWeb = null;
        if (web != null) {
            CameraView.close(web);
        }
        if (inFront) {
            scheduleLockedApp();
        }
    }

    private void homeLoad() {
        releaseCameraFromPage();
        pageHome = null;
        touchedSinceHome = false;
        pageAway = false;
    }

    /**
     * Before anybody has touched it, that is where the dashboard settles: a redirect, a login, a
     * first view.
     */
    private void pageMoved(String url) {
        if (url == null || url.isEmpty() || url.startsWith("about:")) {
            return;
        }
        if (!touchedSinceHome) {
            pageHome = url;
        } else if (pageHome == null || BrowserOptions.awayFrom(url, pageHome)) {
            pageAway = true;
        }
    }

    private void applyBrowserOptions(WebView view, BrowserOptions.Settings browser) {
        WebSettings settings = view.getSettings();
        settings.setUserAgentString(BrowserOptions.userAgent(browser.userAgent,
                WebSettings.getDefaultUserAgent(this), appVersionName()));
        settings.setTextZoom(browser.textSize);
        view.setInitialScale(browser.pageZoom);
        webViewZoom = browser.pageZoom;
    }

    /**
     * The dark look needs a WebView built with the other theme; the zoom and the user agent need a
     * new load.
     */
    private void browserOptionsChanged() {
        if (webView == null || configurationVisible) {
            return;
        }
        BrowserOptions.Settings browser = KioskConfig.browserOf(this);
        if (browser.dark != webViewDark) {
            showDashboard(KioskConfig.load(this).dashboardUrl);
            return;
        }
        WebSettings settings = webView.getSettings();
        String before = settings.getUserAgentString();
        int zoomBefore = webViewZoom;
        applyBrowserOptions(webView, browser);
        if (!before.equals(settings.getUserAgentString()) || zoomBefore != webViewZoom) {
            webView.reload();
        }
    }

    private void setStatusLightHere(boolean on, Integer color) {
        KioskConfig.edit(this).statusLight(on, color, -1).apply();
        syncStatusLight();
        KioskService.publishTelemetrySoon(this);
    }

    static final class StatusLightFrame extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        StatusLightFrame(Context context, int width) {
            super(context);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(width);
            setClickable(false);
            setFocusable(false);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        void setColor(int argb) {
            if (paint.getColor() != argb) {
                paint.setColor(argb);
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float half = paint.getStrokeWidth() / 2f;
            canvas.drawRect(half, half, getWidth() - half, getHeight() - half, paint);
        }
    }

    private void handleUiCommand(String command, int brightnessPercent, String url,
            String displayOffMethod) {
        if (command == null) {
            return;
        }
        switch (command) {
            case "sensors.redraw":
                if (configurationVisible) {
                    Runnable screen = currentScreen;
                    if (screen != null) {
                        redrawInPlace(screen);
                    }
                }
                break;
            case "sensors.readings":
                if (configurationVisible) {
                    repaintSensors();
                }
                break;
            case "sensors.nfc":
                applyNfcReader();
                break;
            case "panel.screenshot":
                answerScreenshot();
                break;
            case "panel.identify":
                showIdentify();
                break;
            case "panel.settings":
                // Asked from the web admin, which is already signed in: no PIN.
                if (AppLock.appUp) {
                    AppLock.bringMuralisForward(this);
                }
                openSection = "";
                showConfiguration(KioskConfig.load(this));
                break;
            case "panel.home_screen":
                openSystemLauncher();
                break;
            case "applock.changed":
                if (AppLock.appUp) {
                    AppLock.bringMuralisForward(this);
                } else if (!inFront && !configurationVisible) {
                    dashboardChangedAway = true;
                } else if (inFront && configurationVisible) {
                    redrawSettingsSoon();
                } else if (inFront) {
                    applyKioskPolicy();
                    if (appLockPlate != appLockOn() || (cameraDashboard != null)
                            == KioskConfig.shownCamerasOf(this).isEmpty()) {
                        showDashboard(KioskConfig.load(this).dashboardUrl);
                    }
                    scheduleLockedApp();
                }
                break;
            case "dashboard.changed":
                applyKioskPolicy();
                if (!configurationVisible) {
                    showDashboard(KioskConfig.load(this).dashboardUrl);
                } else if (inFront) {
                    redrawSettingsSoon();
                }
                break;
            case "light.changed":
                syncStatusLight();
                break;
            case "browser.changed":
                browserOptionsChanged();
                break;
            case "certificates.changed":
                certificatesChanged();
                break;
            case "popup.show":
                showPendingPopup();
                break;
            case "dashboard.start":
                kioskStopped = false;
                KioskConfig.edit(this).kioskStopped(false).apply();
                liftVisualOff();
                stopScreensaver("kiosk started");
                if (blackout != null) {
                    blackout.setVisibility(View.GONE);
                }
                if (webView != null && !plateShown()) {
                    beginLoad();
                    homeLoad();
                    loadPage(pageUrl(KioskConfig.load(this).dashboardUrl));
                }
                break;
            case "dashboard.url":
                kioskStopped = false;
                KioskConfig.edit(this).kioskStopped(false).apply();
                liftVisualOff();
                stopScreensaver("page shown");
                if (blackout != null) {
                    blackout.setVisibility(View.GONE);
                }
                if (webView == null) {
                    showDashboard(url);
                } else if (!plateShown()) {
                    beginLoad();
                    homeLoad();
                    loadPage(pageUrl(url));
                }
                break;
            case "dashboard.open_once":
            case "dashboard.open": {
                String target = "dashboard.open".equals(command)
                        ? KioskConfig.load(this).dashboardUrl
                        : url;
                if (target == null || target.trim().isEmpty()) {
                    showDashboard("");
                    break;
                }
                kioskStopped = false;
                KioskConfig.edit(this).kioskStopped(false).apply();
                liftVisualOff();
                stopScreensaver("page shown");
                if (blackout != null) {
                    blackout.setVisibility(View.GONE);
                }
                if (webView == null || plateShown()
                        || !KioskConfig.shownCamerasOf(this).isEmpty()) {
                    showDashboard(target);
                } else {
                    beginLoad();
                    homeLoad();
                    loadPage(pageUrl(target));
                }
                if ("dashboard.open_once".equals(command)) {
                    pageAway = true;
                    touchedSinceHome = true;
                }
                break;
            }
            case "dashboard.stop":
                kioskStopped = true;
                KioskConfig.edit(this).kioskStopped(true).apply();
                // A stop supersedes a visual-off: the later dashboard.start must come back at
                // system brightness, not at 1%.
                liftVisualOff();
                stopScreensaver("kiosk stopped");
                resetLoadTracking();
                if (webView != null) {
                    webView.stopLoading();
                }
                if (blackout != null) {
                    blackout.setVisibility(View.VISIBLE);
                }
                break;
            case "dashboard.reload":
                if (webView != null && !appLockPlate) {
                    beginLoad();
                    webView.reload();
                }
                break;
            case "app.restart":
                showDashboard(KioskConfig.load(this).dashboardUrl);
                break;
            case "display.visual_off":
                screensaverStage = ScreensaverPolicy.Stage.DARK;
                screensaverPreview = false;
                screensaverPreviewReturn = null;
                if (DisplayOffPolicy.SLEEP.equals(displayOffMethod)) {
                    // A film as well would greet the power button with black and a second tap.
                    asleep = true;
                    pictureGeneration++;
                    mainHandler.removeCallbacks(pictureAdvance);
                    KioskRuntimeState.publishScreensaver(false);
                    KioskConfig.recordScreensaverBootCount(this, -1);
                    if (screensaverWebView != null) {
                        screensaverWebView.onPause();
                    }
                    break;
                }
                // filmOn first: hideScreensaverSurface leaves the brightness alone under the film,
                // so the dim floor is not written back to the system level and then to 1%.
                filmOn = true;
                hideScreensaverSurface();
                KioskConfig.recordScreensaverBootCount(this, -1);
                if (blackout != null) {
                    blackout.setVisibility(View.VISIBLE);
                }
                setWindowBrightness(1);
                KioskConfig.recordVisualOffBootCount(this, currentBootCount());
                break;
            case "display.wake": {
                // "Display on" reaching a lit panel that is showing its Ambient brings the page
                // back, as a touch would. A broadcast that follows an onResume already judged as
                // the wake is the same wake.
                boolean wasDark = asleep || filmOn
                        || screensaverStage == ScreensaverPolicy.Stage.DARK
                        || android.os.SystemClock.uptimeMillis() - lastWakeDecisionMs
                                < WAKE_GRACE_MS;
                asleep = false;
                if (blackout != null && !kioskStopped) {
                    blackout.setVisibility(View.GONE);
                }
                liftVisualOff();
                if (wasDark) {
                    onDisplayWoke();
                } else {
                    stopScreensaver("display on");
                }
                break;
            }
            case "ambient.start": {
                if (wizardVisible || recorderVisible) {
                    break;
                }
                ScreensaverPolicy.Settings settings = KioskConfig.screensaverOf(this);
                if (configurationVisible) {
                    Runnable back = currentScreen;
                    showDashboard(KioskConfig.load(this).dashboardUrl);
                    if (startScreensaver(settings, "asked for")) {
                        screensaverPreview = true;
                        screensaverPreviewReturn = back;
                        showScreensaverPreviewCaption(settings);
                    } else if (back != null) {
                        back.run();
                    }
                    break;
                }
                startScreensaver(settings, "asked for");
                break;
            }
            case "ambient.stop":
                stopScreensaver("asked for");
                break;
            case "display.orientation":
                applyOrientation();
                break;
            case "display.auto_brightness_on":
            case "display.auto_brightness_off":
                setWindowBrightness(-1);
                break;
            // No display.brightness case: KioskService writes Settings.System.SCREEN_BRIGHTNESS
            // directly. A per-window override here would outrank automatic mode.
            default:
                break;
        }
    }

    /** -1 fails toward a lit panel, never toward restoring a blackout from an earlier boot. */
    private int currentBootCount() {
        try {
            return Settings.Global.getInt(getContentResolver(), Settings.Global.BOOT_COUNT);
        } catch (Settings.SettingNotFoundException missing) {
            Log.w(TAG, "BOOT_COUNT unavailable; a visual-off will not survive a restart");
            return -1;
        }
    }

    private void liftVisualOff() {
        filmOn = false;
        KioskConfig.recordVisualOffBootCount(this, -1);
        setWindowBrightness(-1);
        KioskService.publishTelemetrySoon(this);
    }

    private void tickScreensaver() {
        goBackIfIdle();
        ScreensaverPolicy.Settings settings = KioskConfig.screensaverOf(this);
        if (screensaverShowing != null && !screensaverShowing.equals(settings.mode)) {
            if (screensaverStage == ScreensaverPolicy.Stage.DARK) {
                hideScreensaverSurface();
            } else {
                stopScreensaver("mode changed");
            }
        } else if (screensaverShowing != null
                && screensaverStage == ScreensaverPolicy.Stage.SCREENSAVER
                && !screensaverDetailOf(settings).equals(screensaverShowingDetail)) {
            long since = screensaverSinceMs;
            hideScreensaverSurface();
            startScreensaver(settings, "settings changed");
            screensaverSinceMs = since;
            KioskConfig.recordScreensaverSinceMs(this, since);
        }
        boolean blocked = configurationVisible || recorderVisible || wizardVisible || kioskStopped
                || launcherHandoff
                || filmOn || asleep || (!inFront && !AppLock.appUp) || screensaverLayer == null;
        if (AppLock.appUp && screensaverStage == ScreensaverPolicy.Stage.DASHBOARD) {
            screensaverSinceMs = Math.max(screensaverSinceMs, AppLock.lastTouchUptimeMs);
        }
        long now = android.os.SystemClock.uptimeMillis();
        switch (ScreensaverPolicy.next(settings, screensaverStage, blocked, screensaverSinceMs,
                now)) {
            case START:
                startScreensaver(settings, "idle for "
                        + ScreensaverPolicy.describeDuration(settings.idleSeconds));
                break;
            case DISPLAY_OFF:
                if (screensaverPreview) {
                    // A preview stays until the tap its caption asks for; the display going off
                    // under it would lose the way back.
                    break;
                }
                // Set here, before the service answers with display.visual_off, so the next tick
                // does not ask twice; the answer sets it again and settles sleep or film.
                screensaverStage = ScreensaverPolicy.Stage.DARK;
                Log.i(TAG, "Ambient showing for "
                        + ScreensaverPolicy.describeDuration(settings.offSeconds)
                        + ", asking for display off");
                KioskService.displayOff(this);
                break;
            case NONE:
            default:
                break;
        }
    }

    private boolean startScreensaver(ScreensaverPolicy.Settings settings, String reason) {
        if (!ScreensaverPolicy.runnable(settings) || screensaverLayer == null || kioskStopped
                || filmOn || asleep) {
            // Nothing goes over a dark panel: the dim floor would lift the film's brightness and
            // the page would draw under the black view while reporting itself active.
            return false;
        }
        // App lock: Ambient would report itself showing behind the app and later turn the display
        // off under someone using it.
        AppLock.bringMuralisForward(this);
        if (settings.mode.equals(screensaverShowing) && screensaverWebView != null) {
            screensaverWebView.onResume();
        }
        if (!settings.mode.equals(screensaverShowing)
                || !screensaverDetailOf(settings).equals(screensaverShowingDetail)) {
            hideScreensaverSurface();
            switch (settings.mode) {
                case ScreensaverPolicy.DIM:
                    setWindowBrightness(settings.dimPercent);
                    break;
                case ScreensaverPolicy.FILM:
                    if (blackout != null) {
                        blackout.setVisibility(View.VISIBLE);
                    }
                    setWindowBrightness(1);
                    break;
                case ScreensaverPolicy.URL:
                    showScreensaverPage(settings.url);
                    break;
                case ScreensaverPolicy.PICTURES:
                    showPictures(settings);
                    break;
                default:
                    return false;
            }
            screensaverShowing = settings.mode;
            screensaverShowingDetail = screensaverDetailOf(settings);
            KioskConfig.recordScreensaverBootCount(this, currentBootCount());
            Log.i(TAG, "Ambient on: " + settings.mode + " (" + reason + ")");
        }
        screensaverStage = ScreensaverPolicy.Stage.SCREENSAVER;
        // display.wake clears the window override before it reaches here, so it is applied again
        // even when the same dim surface is kept.
        if (ScreensaverPolicy.DIM.equals(settings.mode)) setWindowBrightness(settings.dimPercent);
        if (ScreensaverPolicy.FILM.equals(settings.mode)) setWindowBrightness(1);
        if (pictureFrame != null) {
            mainHandler.removeCallbacks(pictureAdvance);
            if (pictureSet == null) loadPictureSet(settings);
            else if (!pictureSet.isEmpty() && !pictureFrame.hasPicture()) {
                // Sleep may invalidate the first decode after the catalogue has arrived, and
                // one-per-cycle has no advance timer to recover that otherwise empty surface.
                showPictureAt(pictureIndex, settings, false, 0);
            }
            else if (!settings.onePerCycle) mainHandler.postDelayed(pictureAdvance,
                    settings.pictureSeconds * 1000L);
        }
        screensaverSinceMs = android.os.SystemClock.uptimeMillis();
        KioskConfig.recordScreensaverSinceMs(this, screensaverSinceMs);
        KioskRuntimeState.publishScreensaver(true);
        KioskService.publishTelemetrySoon(this);
        return true;
    }

    private String screensaverDetailOf(ScreensaverPolicy.Settings settings) {
        switch (settings.mode) {
            case ScreensaverPolicy.URL:
                return settings.url;
            case ScreensaverPolicy.DIM:
                return String.valueOf(settings.dimPercent);
            case ScreensaverPolicy.PICTURES:
                return settings.pictureSeconds + "|" + settings.transition
                        + "|" + settings.shuffle + "|" + settings.onePerCycle + "|"
                        + settings.credit + "|" + settings.creditCorner + "|"
                        + PictureLibrary.get(this).revision();
            default:
                return "";
        }
    }

    private void restoreScreensaverAfterRebuild() {
        int recorded = KioskConfig.screensaverBootCount(this);
        if (recorded >= 0 && recorded == currentBootCount() && !filmOn && !kioskStopped) {
            long since = KioskConfig.screensaverSinceMs(this);
            startScreensaver(KioskConfig.screensaverOf(this), "restored after a rebuild");
            if (since >= 0 && since <= android.os.SystemClock.uptimeMillis()) {
                screensaverSinceMs = since;
                KioskConfig.recordScreensaverSinceMs(this, since);
            }
        }
    }

    private void endPreview(String reason) {
        Runnable back = screensaverPreviewReturn;
        stopScreensaver(reason);
        if (back != null) {
            back.run();
        } else {
            showScreensaverSettings();
        }
    }

    private void stopScreensaver(String reason) {
        boolean shown = screensaverShowing != null;
        screensaverPreview = false;
        screensaverPreviewReturn = null;
        hideScreensaverSurface();
        KioskConfig.recordScreensaverBootCount(this, -1);
        screensaverStage = ScreensaverPolicy.Stage.DASHBOARD;
        screensaverSinceMs = android.os.SystemClock.uptimeMillis();
        if (shown) {
            Log.i(TAG, "Ambient off (" + reason + ")");
            KioskService.publishTelemetrySoon(this);
        }
    }

    private void hideScreensaverSurface() {
        String mode = screensaverShowing;
        screensaverShowing = null;
        KioskRuntimeState.publishScreensaver(false);
        if (screensaverPreviewCaption != null) {
            screensaverPreviewCaption.setVisibility(View.GONE);
        }
        if (mode == null) {
            return;
        }
        if (screensaverWebView != null) {
            screensaverWebView.stopLoading();
            if (screensaverLayer != null) {
                screensaverLayer.removeAllViews();
            }
            screensaverWebView.destroy();
            screensaverWebView = null;
        }
        if (pictureFrame != null) {
            pictureGeneration++;
            mainHandler.removeCallbacks(pictureAdvance);
            pictureFrame.release();
            if (screensaverLayer != null) {
                screensaverLayer.removeAllViews();
            }
            pictureFrame = null;
            pictureSet = null;
            pictureSettings = null;
            KioskRuntimeState.publishScreensaverPicture("", "");
        }
        if (screensaverLayer != null) {
            screensaverLayer.setVisibility(View.GONE);
        }
        if (ScreensaverPolicy.FILM.equals(mode) && blackout != null && !kioskStopped && !filmOn) {
            blackout.setVisibility(View.GONE);
        }
        if (!ScreensaverPolicy.URL.equals(mode) && !filmOn) {
            setWindowBrightness(-1);
        }
    }

    /**
     * Idempotent, because a wake from sleep reaches here twice, from onResume and from the
     * display.wake broadcast, in either order.
     */
    private void onDisplayWoke() {
        lastWakeDecisionMs = android.os.SystemClock.uptimeMillis();
        ScreensaverPolicy.Settings settings = KioskConfig.screensaverOf(this);
        if (ScreensaverPolicy.screensaverFirst(settings) && startScreensaver(settings, "wake")) {
            return;
        }
        stopScreensaver("wake");
    }

    /** A page that hands control to another app is an exit from the kiosk. */
    @android.annotation.SuppressLint("SetJavaScriptEnabled")
    private void showScreensaverPage(String url) {
        screensaverWebView = new WebView(this);
        screensaverWebView.setBackgroundColor(Color.BLACK);
        WebSettings settings = screensaverWebView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        screensaverWebView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                if (view != screensaverWebView) return true;
                screensaverWebView = null;
                if (view.getParent() instanceof ViewGroup) {
                    ((ViewGroup) view.getParent()).removeView(view);
                }
                view.destroy();
                stopScreensaver("Ambient renderer ended");
                return true;
            }
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                String scheme = request.getUrl() != null ? request.getUrl().getScheme() : null;
                if ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)) {
                    return false;
                }
                Log.w(TAG, "Blocked Ambient navigation to a non-web scheme: " + scheme);
                return true;
            }
        });
        screensaverLayer.addView(screensaverWebView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        screensaverLayer.setVisibility(View.VISIBLE);
        screensaverWebView.loadUrl(pageUrl(url));
    }

    /**
     * Each result is checked against the frame it was meant for, so Ambient that ended meanwhile
     * gets nothing drawn over the page.
     */
    private void showPictures(ScreensaverPolicy.Settings settings) {
        pictureSettings = settings;
        pictureFrame = new PictureFrame(this, settings.creditCorner, settings.pictureFit);
        screensaverLayer.addView(pictureFrame, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        screensaverLayer.setVisibility(View.VISIBLE);
        pictureCycles++;
    }

    private void loadPictureSet(ScreensaverPolicy.Settings settings) {
        PictureLibrary library = PictureLibrary.get(this);
        PictureFrame frame = pictureFrame;
        int generation = ++pictureGeneration;
        library.run(() -> {
            if (pictureGeneration != generation) return;
            java.util.List<PictureSources.Picture> set = library.catalog();
            if (settings.shuffle) {
                java.util.Collections.shuffle(set);
            }
            String empty = set.isEmpty() ? library.state() : null;
            library.onMain(() -> {
                if (pictureFrame != frame || pictureGeneration != generation) {
                    return;
                }
                pictureSet = set;
                if (set.isEmpty()) {
                    frame.showMessage(empty);
                    return;
                }
                pictureIndex = settings.onePerCycle ? (pictureCycles - 1) % set.size() : 0;
                showPictureAt(pictureIndex, settings, false, 0);
            });
        });
    }

    private void showPictureAt(int index, ScreensaverPolicy.Settings settings, boolean animate,
            int failures) {
        java.util.List<PictureSources.Picture> set = pictureSet;
        PictureFrame frame = pictureFrame;
        if (frame == null || set == null || set.isEmpty()) {
            return;
        }
        PictureSources.Picture picture = set.get(index % set.size());
        int generation = ++pictureGeneration;
        PictureLibrary library = PictureLibrary.get(this);
        android.util.DisplayMetrics metrics = getResources().getDisplayMetrics();
        library.run(() -> {
            if (pictureGeneration != generation) return;
            android.graphics.Bitmap bitmap = library.decode(picture,
                    metrics.widthPixels, metrics.heightPixels);
            library.onMain(() -> {
                if (pictureFrame != frame || pictureSet != set || pictureGeneration != generation) {
                    if (bitmap != null) {
                        bitmap.recycle();
                    }
                    return;
                }
                if (bitmap == null) {
                    if (failures + 1 >= set.size()) {
                        frame.showMessage("None of the pictures can be shown.");
                        KioskRuntimeState.publishScreensaverPicture("", "");
                        mainHandler.postDelayed(pictureAdvance, 30_000L);
                        return;
                    }
                    pictureIndex = (index + 1) % set.size();
                    showPictureAt(pictureIndex, settings, animate, failures + 1);
                    return;
                }
                if (!frame.show(bitmap, creditLineFor(picture, settings), settings.transition, animate)) {
                    bitmap.recycle();
                    KioskRuntimeState.publishScreensaverPicture("", "");
                    mainHandler.removeCallbacks(pictureAdvance);
                    mainHandler.postDelayed(pictureAdvance, 30_000L);
                    return;
                }
                KioskRuntimeState.publishScreensaverPicture(picture.title, picture.credit);
                KioskService.publishTelemetrySoon(this);
                mainHandler.removeCallbacks(pictureAdvance);
                if (!settings.onePerCycle && set.size() > 1) {
                    mainHandler.postDelayed(pictureAdvance, settings.pictureSeconds * 1000L);
                }
            });
        });
    }

    private void advancePicture() {
        if (pictureFrame == null || pictureSet == null || pictureSet.isEmpty()) {
            return;
        }
        if (asleep || !inFront) {
            return;
        }
        pictureIndex = (pictureIndex + 1) % pictureSet.size();
        showPictureAt(pictureIndex, pictureSettings, true, 0);
    }

    private static String creditLineFor(PictureSources.Picture picture,
            ScreensaverPolicy.Settings settings) {
        if (!settings.credit) {
            return null;
        }
        return picture.creditLine();
    }

    private static ImageView.ScaleType scaleTypeOf(String fit) {
        if (ScreensaverPolicy.FIT_FILL.equals(fit)) {
            return ImageView.ScaleType.CENTER_CROP;
        }
        if (ScreensaverPolicy.FIT_STRETCH.equals(fit)) {
            return ImageView.ScaleType.FIT_XY;
        }
        if (ScreensaverPolicy.FIT_ACTUAL.equals(fit)) {
            return ImageView.ScaleType.CENTER;
        }
        return ImageView.ScaleType.FIT_CENTER;
    }

    /**
     * A TextView starts a glyph's side bearing to the right of its edge, a distance that grows with
     * the type size, so labels of two sizes under each other do not line up.
     */
    private static final class FlushText extends TextView {
        private final Rect ink = new Rect();
        private String bearingGlyph;
        private float bearingSize;
        private Typeface bearingFace;
        private int bearing;

        FlushText(Context context) {
            super(context);
        }

        @Override
        public int getCompoundPaddingLeft() {
            return super.getCompoundPaddingLeft() - bearing();
        }

        private int bearing() {
            // Reached from TextView's own constructor, before this class's fields exist.
            if (ink == null) {
                return 0;
            }
            CharSequence text = getText();
            if (text == null || text.length() == 0 || getLayoutDirection() == LAYOUT_DIRECTION_RTL) {
                return 0;
            }
            int horizontal = getGravity() & Gravity.RELATIVE_HORIZONTAL_GRAVITY_MASK;
            if (horizontal != Gravity.START && horizontal != Gravity.LEFT
                    && horizontal != Gravity.NO_GRAVITY) {
                return 0;
            }
            String glyph = text.subSequence(0, Character.charCount(
                    Character.codePointAt(text, 0))).toString();
            float size = getTextSize();
            Typeface face = getTypeface();
            if (!glyph.equals(bearingGlyph) || size != bearingSize || face != bearingFace) {
                getPaint().getTextBounds(glyph, 0, glyph.length(), ink);
                bearing = ink.left;
                bearingGlyph = glyph;
                bearingSize = size;
                bearingFace = face;
            }
            return bearing;
        }
    }

    private final class PictureFrame extends FrameLayout {
        private final ImageView[] views = new ImageView[2];
        private int front;
        private final TextView caption;
        private final TextView message;
        private String displayedCredit;

        PictureFrame(Context context, String corner, String fit) {
            super(context);
            setBackgroundColor(Color.BLACK);
            for (int i = 0; i < 2; i++) {
                views[i] = new ImageView(context);
                views[i].setScaleType(scaleTypeOf(fit));
                views[i].setAlpha(0f);
                addView(views[i], new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            }
            message = new TextView(context);
            message.setTextColor(0xFFB8B8C8);
            message.setTextSize(16);
            message.setGravity(Gravity.CENTER);
            int pad = dp(32);
            message.setPadding(pad, pad, pad, pad);
            message.setVisibility(View.GONE);
            addView(message, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER));
            caption = new TextView(context);
            caption.setTextColor(Color.WHITE);
            caption.setTextSize(13);
            // Set again on every size change: a rotation makes the old limit wrong.
            caption.setMaxWidth((int) (getResources().getDisplayMetrics().widthPixels * 0.7f));
            int padX = dp(12);
            int padY = dp(7);
            caption.setPadding(padX, padY, padX, padY);
            android.graphics.drawable.GradientDrawable pill =
                    new android.graphics.drawable.GradientDrawable();
            pill.setColor(0x99000000);
            pill.setCornerRadius(dp(10));
            caption.setBackground(pill);
            caption.setVisibility(View.GONE);
            FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            params.gravity = gravityFor(corner);
            int margin = dp(16);
            params.setMargins(margin, margin, margin, margin);
            addView(caption, params);
        }

        @Override
        protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
            super.onSizeChanged(width, height, oldWidth, oldHeight);
            caption.setMaxWidth((int) (width * 0.7f));
        }

        private int gravityFor(String corner) {
            switch (corner) {
                case ScreensaverPolicy.CORNER_TOP_LEFT:
                    return Gravity.TOP | Gravity.START;
                case ScreensaverPolicy.CORNER_TOP_RIGHT:
                    return Gravity.TOP | Gravity.END;
                case ScreensaverPolicy.CORNER_BOTTOM_RIGHT:
                    return Gravity.BOTTOM | Gravity.END;
                case ScreensaverPolicy.CORNER_BOTTOM_LEFT:
                default:
                    return Gravity.BOTTOM | Gravity.START;
            }
        }

        boolean hasPicture() {
            return views[0].getDrawable() != null || views[1].getDrawable() != null;
        }

        boolean show(android.graphics.Bitmap bitmap, String credit, String transition,
                boolean animate) {
            if (!captionFits(credit)) {
                showMessage("This picture's full credit does not fit on this screen.");
                return false;
            }
            // One credit at a time, always of a picture that is visible.
            boolean firstPicture = displayedCredit == null || displayedCredit.isEmpty();
            message.setVisibility(View.GONE);
            int back = 1 - front;
            ImageView in = views[back];
            ImageView out = views[front];
            in.animate().cancel();
            out.animate().cancel();
            in.setImageBitmap(bitmap);
            in.setTranslationX(0f);
            if (!animate || ScreensaverPolicy.TRANSITION_CUT.equals(transition)) {
                in.setAlpha(1f);
                out.setAlpha(0f);
                out.setImageDrawable(null);
            } else if (ScreensaverPolicy.TRANSITION_SLIDE.equals(transition)) {
                in.setAlpha(1f);
                in.setTranslationX(getWidth());
                in.animate().translationX(0f).setDuration(650);
                out.animate().translationX(-getWidth()).setDuration(650).withEndAction(() -> {
                    out.setAlpha(0f);
                    out.setTranslationX(0f);
                    out.setImageDrawable(null);
                    setCaption(credit);
                });
            } else {
                in.setAlpha(0f);
                in.animate().alpha(1f).setDuration(700).withEndAction(() -> {
                    out.setAlpha(0f);
                    out.setImageDrawable(null);
                    setCaption(credit);
                });
            }
            front = back;
            caption.animate().cancel();
            caption.setAlpha(1f);
            if (firstPicture || !animate || ScreensaverPolicy.TRANSITION_CUT.equals(transition)) {
                setCaption(credit);
            }
            displayedCredit = credit;
            return true;
        }

        private boolean captionFits(String credit) {
            if (credit == null || credit.isEmpty()) return true;
            // Refuse oversized remote metadata before Android lays it out: a truncated credit is
            // not one.
            if (credit.length() > 8192) return false;
            // Measure the actual text at the current font scale. Ellipsizing is not attribution.
            TextView measure = new TextView(getContext());
            measure.setTextSize(13);
            measure.setPadding(caption.getPaddingLeft(), caption.getPaddingTop(),
                    caption.getPaddingRight(), caption.getPaddingBottom());
            measure.setText(credit);
            int width = getWidth() > 0 ? getWidth() : getResources().getDisplayMetrics().widthPixels;
            int height = getHeight() > 0 ? getHeight() : getResources().getDisplayMetrics().heightPixels;
            measure.measure(View.MeasureSpec.makeMeasureSpec((int) (width * 0.7f), View.MeasureSpec.AT_MOST),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            return measure.getMeasuredHeight() <= height - dp(32);
        }

        private void setCaption(String credit) {
            if (credit == null || credit.isEmpty()) {
                caption.setVisibility(View.GONE);
            } else {
                caption.setText(credit);
                caption.setVisibility(View.VISIBLE);
            }
        }

        void showMessage(String text) {
            release();
            caption.setVisibility(View.GONE);
            message.setText(text);
            message.setVisibility(View.VISIBLE);
        }

        void release() {
            displayedCredit = null;
            caption.animate().cancel();
            for (ImageView view : views) {
                view.animate().cancel();
                view.setImageDrawable(null);
            }
        }
    }

    private void addScreensaverLayer(FrameLayout root) {
        screensaverLayer = new FrameLayout(this);
        screensaverLayer.setBackgroundColor(Color.BLACK);
        screensaverLayer.setVisibility(View.GONE);
        root.addView(screensaverLayer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private void addScreensaverPreviewCaption(FrameLayout root) {
        TextView caption = new FlushText(this);
        caption.setTextColor(Color.WHITE);
        caption.setTextSize(15);
        caption.setGravity(Gravity.CENTER);
        int padX = dp(18);
        int padY = dp(10);
        caption.setPadding(padX, padY, padX, padY);
        android.graphics.drawable.GradientDrawable pill =
                new android.graphics.drawable.GradientDrawable();
        pill.setColor(0xCC12131D);
        pill.setCornerRadius(dp(14));
        caption.setBackground(pill);
        caption.setVisibility(View.GONE);
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        // At the bottom it would cover a picture's own credit line, which a licence asks for.
        params.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        params.topMargin = dp(28);
        params.leftMargin = dp(24);
        params.rightMargin = dp(24);
        root.addView(caption, params);
        screensaverPreviewCaption = caption;
    }

    private void showScreensaverPreviewCaption(ScreensaverPolicy.Settings settings) {
        if (screensaverPreviewCaption == null) {
            return;
        }
        String what = ScreensaverPolicy.modeName(settings.mode);
        if (ScreensaverPolicy.DIM.equals(settings.mode)) {
            what += " at " + settings.dimPercent + " %";
        }
        screensaverPreviewCaption.setText("Ambient preview: " + what
                + ". Tap anywhere to go back to the settings.");
        screensaverPreviewCaption.setVisibility(View.VISIBLE);
    }

    /** A shared preference, because KioskService reads it and has no handle on this window. */
    private void setWindowBrightness(int percent) {
        WindowManager.LayoutParams attributes = getWindow().getAttributes();
        attributes.screenBrightness = percent < 0
                ? WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                : Math.max(0.01f, Math.min(1.0f, percent / 100.0f));
        getWindow().setAttributes(attributes);
        KioskConfig.storageContext(this).getSharedPreferences("kiosk_runtime", MODE_PRIVATE)
                .edit()
                .putInt(KioskService.APPLIED_BRIGHTNESS_KEY, percent < 0 ? -1 : percent)
                .apply();
    }

    /**
     * One load can report its failure more than once and in any order, and recording a time is
     * idempotent.
     */
    private void recordLoadFailure(String description) {
        KioskRuntimeState.recordPageError(description);
        showUnreachable(lastPageStarted != null ? lastPageStarted
                : KioskConfig.load(this).dashboardUrl);
        recovery.recordLoadFailure(android.os.SystemClock.uptimeMillis());
        KioskService.publishTelemetrySoon(this);
    }

    /**
     * KioskConfig.load decrypts secrets, so the conditions are checked only once an attempt is due.
     */
    private void superviseDashboard() {
        if (kioskStopped || webView == null) {
            return;
        }
        long now = android.os.SystemClock.uptimeMillis();
        String hung = recovery.checkHungLoad(now);
        if (hung != null) {
            Log.w(TAG, "Dashboard " + hung + "; retrying");
            KioskRuntimeState.recordPageError(hung);
            showUnreachable(lastPageStarted != null ? lastPageStarted
                    : KioskConfig.load(this).dashboardUrl);
            KioskService.publishTelemetrySoon(this);
        }
        if (!recovery.retryDue(now) || !NetworkGate.isOnline(this)) {
            return;
        }
        String url = KioskConfig.load(this).dashboardUrl;
        if (url.isEmpty()) {
            return;
        }
        dashboardRetries++;
        Log.i(TAG, "Dashboard retry " + dashboardRetries + ": " + AppLog.withoutSecrets(url));
        recovery.issueLoad(now);
        resetServerProbeTracking();
        homeLoad();
        // loadUrl, not reload(): reload() runs the last request again, which after an error is the
        // one that produced the cached error page.
        loadPage(pageUrl(url));
    }

    private void resetLoadTracking() {
        recovery.reset();
        resetServerProbeTracking();
    }

    /**
     * Not left to onPageStarted: for a server that accepts the connection and never answers it may
     * not fire at all.
     */
    private void beginLoad() {
        recovery.beginLoad(android.os.SystemClock.uptimeMillis());
        // The probe state too: an outage observed before this load would make the new page's first
        // healthy probe read as a recovery and ask for a second reload.
        resetServerProbeTracking();
    }

    private final class KioskWebViewClient extends WebViewClient {
        private final java.util.Set<String> signedIn = new java.util.HashSet<>();

        /**
         * For the dashboard address's own host only and once per load, so another site's frame
         * never receives it and a wrong password ends on the server's refusal.
         */
        @Override
        public void onReceivedHttpAuthRequest(WebView view, android.webkit.HttpAuthHandler handler,
                String host, String realm) {
            String user = KioskConfig.browserOf(KioskActivity.this).signInUser;
            if (!user.isEmpty()
                    && BrowserOptions.signInHost(KioskConfig.load(KioskActivity.this).dashboardUrl,
                            host)
                    && signedIn.add(host)) {
                handler.proceed(user, KioskConfig.browserPasswordOf(KioskActivity.this));
                return;
            }
            Log.w(TAG, "Page sign-in not given for " + host
                    + (user.isEmpty() ? ": none is stored" : ""));
            handler.cancel();
        }

        /** Accepted only when the person pinned that very fingerprint for that host. */
        @Override
        public void onReceivedSslError(WebView view, android.webkit.SslErrorHandler handler,
                android.net.http.SslError error) {
            String host = android.net.Uri.parse(error.getUrl()).getHost();
            byte[] der = certificateBytes(error.getCertificate());
            String fingerprint = der == null ? null : CertificatePins.fingerprint(der);
            if (CertificatePins.trusted(KioskConfig.certificatePinsOf(KioskActivity.this), host,
                    fingerprint)) {
                handler.proceed();
                return;
            }
            handler.cancel();
            Log.w(TAG, "Certificate not trusted for " + host + " (error " + error.getPrimaryError()
                    + ")");
            if (host != null && fingerprint != null) {
                android.net.http.SslCertificate certificate = error.getCertificate();
                java.util.Date until = certificate.getValidNotAfterDate();
                askAboutCertificate(new CertificatePins.Waiting(host, fingerprint,
                        certificate.getIssuedTo() == null ? ""
                                : certificate.getIssuedTo().getCName(),
                        until == null ? "" : java.text.DateFormat.getDateInstance(
                                java.text.DateFormat.MEDIUM).format(until)));
            }
        }

        @Override
        public void doUpdateVisitedHistory(WebView view, String url, boolean isReload) {
            if (view == webView) {
                pageMoved(url);
            }
        }

        /**
         * intent://, tel:, market: and their kind hand control to another app, which on a kiosk is
         * an escape hatch.
         */
        @Override
        public boolean shouldOverrideUrlLoading(WebView view,
                android.webkit.WebResourceRequest request) {
            String scheme = request.getUrl() != null ? request.getUrl().getScheme() : null;
            if ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)) {
                if (request.isForMainFrame()) {
                    lastPageStarted = request.getUrl().toString();
                }
                return false;
            }
            Log.w(TAG, "Blocked dashboard navigation to a non-web scheme: " + scheme);
            return true;
        }

        /**
         * Records the time and nothing else: this callback can arrive after the error for the same
         * load, and cancelling the retry here would stop the recovery.
         */
        @Override
        public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
            recovery.pageStarted(android.os.SystemClock.uptimeMillis());
            lastPageStarted = url;
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            if (recovery.pageFinished(android.os.SystemClock.uptimeMillis())) {
                KioskRuntimeState.recordPageFinished(url);
                hideUnreachable();
            }
            signedIn.clear();
            probePageLuminance(view);
        }

        @Override
        public void onReceivedError(
                WebView view, WebResourceRequest request, WebResourceError error) {
            if (request.isForMainFrame()) {
                String description = error.getErrorCode() + " " + error.getDescription();
                Log.w(TAG, "Dashboard load failed: " + description + " "
                        + AppLog.withoutSecrets(request.getUrl().toString()));
                recordLoadFailure(description);
            }
        }

        @Override
        public void onReceivedHttpError(
                WebView view, WebResourceRequest request, WebResourceResponse response) {
            // Without this an HTTP 502 from a reverse proxy is a blank page with nothing in the
            // log.
            if (request.isForMainFrame()) {
                String description = "HTTP " + response.getStatusCode();
                Log.w(TAG, "Dashboard " + description + " for "
                        + AppLog.withoutSecrets(request.getUrl().toString()));
                recordLoadFailure(description);
            }
        }

        @Override
        public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
            if (view != webView) {
                return true;
            }
            KioskRuntimeState.recordRendererDeath();
            KioskService.publishTelemetrySoon(KioskActivity.this);
            Log.w(TAG, "WebView renderer gone, crashed=" + detail.didCrash()
                    + " priorityAtExit=" + detail.rendererPriorityAtExit()
                    + " deaths=" + KioskRuntimeState.rendererDeaths());
            webView = null;
            mainHandler.post(() -> {
                if (view.getParent() instanceof ViewGroup) {
                    ((ViewGroup) view.getParent()).removeView(view);
                }
                view.destroy();
                if (!isFinishing() && !isDestroyed() && !kioskStopped) {
                    showDashboard(KioskConfig.load(KioskActivity.this).dashboardUrl);
                    // After showDashboard, which resets the load bookkeeping this belongs to.
                    recovery.markLoadFollowsRendererDeath();
                }
            });
            return true;
        }
    }

    private final class KioskWebChromeClient extends WebChromeClient {
        @Override
        public void onPermissionRequest(android.webkit.PermissionRequest request) {
            runOnUiThread(() -> grantPagePermissions(request));
        }

        @Override
        public void onPermissionRequestCanceled(android.webkit.PermissionRequest request) {
            runOnUiThread(KioskActivity.this::releaseCameraFromPage);
        }

        /**
         * The WebView's own dialog is a system window over the panel, under which the corner taps
         * never reach this activity.
         */
        @Override
        public boolean onJsAlert(WebView view, String url, String message,
                android.webkit.JsResult result) {
            logPageDialog("alert", message);
            result.confirm();
            return true;
        }

        @Override
        public boolean onJsConfirm(WebView view, String url, String message,
                android.webkit.JsResult result) {
            logPageDialog("confirm", message);
            result.cancel();
            return true;
        }

        @Override
        public boolean onJsPrompt(WebView view, String url, String message, String defaultValue,
                android.webkit.JsPromptResult result) {
            logPageDialog("prompt", message);
            result.cancel();
            return true;
        }

        @Override
        public boolean onJsBeforeUnload(WebView view, String url, String message,
                android.webkit.JsResult result) {
            result.confirm();
            return true;
        }

        private void logPageDialog(String kind, String message) {
            Log.i(TAG, "The page's " + kind + " was answered without showing it: "
                    + AppLog.secretsCut(message));
        }

        @Override
        public boolean onConsoleMessage(ConsoleMessage message) {
            if (message.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                // Not recorded as the kiosk's last error: smart-home dashboards emit console errors
                // routinely, which would hide a real load failure.
                Log.w(TAG, "console error: " + AppLog.secretsCut(message.message()) + " ("
                        + AppLog.withoutSecrets(message.sourceId()) + ":" + message.lineNumber() + ")");
            }
            return true;
        }
    }

    /**
     * The fixed choices are the sensor variants: a panel mounted the other way up still renders the
     * right way round.
     */
    private void applyOrientation() {
        String orientation = KioskConfig.orientationOf(this);
        int request;
        switch (orientation) {
            case KioskConfig.ORIENTATION_PORTRAIT:
                request = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT;
                break;
            case KioskConfig.ORIENTATION_LANDSCAPE:
                request = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE;
                break;
            default:
                request = KioskService.hasAccelerometer(this)
                        ? android.content.pm.ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
                        : android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE;
                break;
        }
        try {
            setRequestedOrientation(request);
        } catch (IllegalStateException refused) {
            // Android 8.0 throws "Only fullscreen activities can request orientation" while the
            // window is not full screen, which it is not with the keyboard up over a resized page;
            // the request is kept for the next resume.
            Log.w(TAG, "Orientation not applied now: " + refused.getMessage());
            orientationPending = true;
        }
    }

    private boolean orientationPending;

    /**
     * Immersive-sticky draws the bars back transiently on an edge swipe, even under lock task.
     * FLAG_FULLSCREEN removes the status bar at the window level, so there is nothing left to
     * reveal.
     */
    private void setDashboardFullscreen(boolean fullscreen) {
        // Same gate as enterImmersiveMode, and needed separately: FLAG_FULLSCREEN would keep the
        // bar gone on an ordinary install whatever the immersive flags said.
        if (fullscreen && !isDeviceOwner()) {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
            return;
        }
        if (fullscreen) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        }
    }

    /**
     * SYSTEM_UI_FLAG_* is deprecated from API 30, while WindowInsetsController does not exist
     * before it.
     */
    @SuppressWarnings("deprecation")
    private void enterImmersiveMode() {
        // On an ordinary install lock task never engages, and hiding the bars would only look
        // broken.
        if (!isDeviceOwner()) {
            showSystemBars();
            return;
        }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            android.view.WindowInsetsController insets =
                    getWindow().getInsetsController();
            if (insets != null) {
                getWindow().setDecorFitsSystemWindows(false);
                insets.hide(android.view.WindowInsets.Type.systemBars());
                // The modern spelling of IMMERSIVE_STICKY: a swipe still reveals a transient bar,
                // which is why onBackPressed is inert.
                insets.setSystemBarsBehavior(android.view.WindowInsetsController
                        .BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                return;
            }
        }
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }

    @SuppressWarnings("deprecation")
    private void showSystemBars() {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            android.view.WindowInsetsController insets = getWindow().getInsetsController();
            if (insets != null) {
                getWindow().setDecorFitsSystemWindows(true);
                insets.show(android.view.WindowInsets.Type.systemBars());
                return;
            }
        }
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
        applyBarIconContrast();
    }

    /** White icons on a light dashboard would not be seen. */
    private void probePageLuminance(WebView view) {
        if (isDeviceOwner()) {
            return;
        }
        view.evaluateJavascript(PAGE_LUMINANCE_PROBE, result -> {
            double luminance;
            try {
                luminance = Double.parseDouble(result);
            } catch (NumberFormatException | NullPointerException unanswered) {
                return;
            }
            if (luminance < 0) {
                return;
            }
            dashboardPageIsLight = luminance >= 128;
            applyBarIconContrast();
        });
    }

    /**
     * Below Android 15 the window's theme paints both bars black, from then on they are transparent
     * over the page.
     */
    @SuppressWarnings("deprecation")
    private void applyBarIconContrast() {
        if (isDeviceOwner()) {
            return;
        }
        boolean dashboardShowing = !configurationVisible && !recorderVisible && !wizardVisible;
        boolean darkIcons = dashboardShowing ? dashboardPageIsLight
                : currentTheme().light
                        && Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            android.view.WindowInsetsController insets = getWindow().getInsetsController();
            if (insets != null) {
                int mask = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                insets.setSystemBarsAppearance(darkIcons ? mask : 0, mask);
                return;
            }
        }
        View decor = getWindow().getDecorView();
        int visibility = decor.getSystemUiVisibility();
        int flags = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        decor.setSystemUiVisibility(darkIcons ? visibility | flags : visibility & ~flags);
    }

    /**
     * The notification {@link KioskService} posts needs a runtime grant from API 33. A denial must
     * stay survivable: the service still runs, the notification is just not shown.
     */
    private void requestNotificationPermissionIfNeeded() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.TIRAMISU) {
            return;
        }
        if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            return;
        }
        // A device owner grants this to itself in KioskService.grantOwnRuntimePermissions(). On a
        // wall panel with nobody in front of it a dialog is a hang, so the log says which of the
        // two paths this device is on.
        DevicePolicyManager policy = getSystemService(DevicePolicyManager.class);
        if (policy != null && policy.isDeviceOwnerApp(getPackageName())) {
            Log.i(TAG, "POST_NOTIFICATIONS not granted yet; device-owner auto-grant should cover "
                    + "it on the next service start rather than prompting");
            return;
        }
        try {
            requestPermissions(new String[] {android.Manifest.permission.POST_NOTIFICATIONS}, 1);
        } catch (RuntimeException refused) {
            Log.w(TAG, "Could not ask for POST_NOTIFICATIONS", refused);
        }
    }

    /**
     * Hides the bars again the moment the system reports them visible: every flag combination lets
     * an edge swipe reveal a bar.
     */
    private void watchForRevealedSystemBars() {
        getWindow().getDecorView().setOnSystemUiVisibilityChangeListener(visibility -> {
            // The same gate again: on an ordinary install this watcher would undo showSystemBars()
            // and make the bars flicker.
            if (!isDeviceOwner()) {
                return;
            }
            if ((visibility & View.SYSTEM_UI_FLAG_FULLSCREEN) != 0) {
                return;
            }
            mainHandler.removeCallbacks(rehideBarsTask);
            // A short delay, because reasserting inside the callback is ignored while the system is
            // still animating the bar in.
            mainHandler.postDelayed(rehideBarsTask, 400L);
        });
    }

    private final Runnable rehideBarsTask = new Runnable() {
        @Override
        public void run() {
            if (isFinishing() || isDestroyed()) {
                return;
            }
            enterImmersiveMode();
        }
    };

    /**
     * Lock task alone does not remove the bars: an edge swipe still brings a navigation bar with a
     * working Back button, since no lock-task feature covers Back. So the policy,
     * policy_control=immersive.full where the permission exists, and an inert onBackPressed are
     * needed together.
     */
    private void applyKioskPolicy() {
        DevicePolicyManager policy = getSystemService(DevicePolicyManager.class);
        if (policy == null || !policy.isDeviceOwnerApp(getPackageName())) {
            return;
        }
        ComponentName admin = KioskDeviceAdminReceiver.componentName(this);
        try {
            policy.setLockTaskPackages(admin, lockTaskPackages());
            // setLockTaskFeatures is API 28. On API 26 and 27 the bare startLockTask() below blocks
            // Home and Overview by itself.
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                policy.setLockTaskFeatures(admin, DevicePolicyManager.LOCK_TASK_FEATURE_NONE);
            } else {
                Log.i(TAG, "API " + android.os.Build.VERSION.SDK_INT + " predates "
                        + "setLockTaskFeatures; using bare startLockTask, which still blocks Home "
                        + "and Overview");
            }
            // Survives a data wipe, unlike `locksettings set-disabled`, so a re-provisioned tablet
            // still boots straight to the dashboard.
            policy.setKeyguardDisabled(admin, true);
        } catch (SecurityException notOwner) {
            Log.w(TAG, "Device-owner policy refused; kiosk hardening unavailable", notOwner);
            return;
        }
        // No recorded way out, no pin and no HOME: a pinned screen would be a bricked panel, and as
        // the only HOME nothing short of a factory reset would lead out.
        if (!KioskConfig.load(this).wayOutReady()) {
            return;
        }
        // Only claimed when it is not already ours: this runs from onResume, and
        // addPersistentPreferredActivity appends, so an unconditional call would grow the package
        // manager's list without bound.
        if (!getPackageName().equals(resolvedHomePackage())) {
            KioskDeviceAdminReceiver.pinAsHomeActivity(this);
        }
        // Safe mode starts the device with every installed app disabled, so on a finished panel it
        // is an escape without the combination. Behind this gate because until the wizard has
        // recorded a way out, safe mode is one.
        try {
            policy.addUserRestriction(admin, android.os.UserManager.DISALLOW_SAFE_BOOT);
        } catch (SecurityException | IllegalArgumentException refused) {
            Log.w(TAG, "Could not block safe-mode boot", refused);
        }
        ActivityManager activityManager = getSystemService(ActivityManager.class);
        if (activityManager != null
                && activityManager.getLockTaskModeState()
                        == ActivityManager.LOCK_TASK_MODE_NONE) {
            try {
                startLockTask();
            } catch (IllegalStateException | IllegalArgumentException notNow) {
                // Thrown when the activity is not resumed, as while the configuration screen is
                // built during onCreate. The pin is attempted again from onResume; an uncaught
                // throw here would restart the app.
                Log.w(TAG, "Lock task could not start yet; will retry on resume", notNow);
            }
        }
        // Only once the pin is actually in place: outside lock task the policy can no longer be
        // undone from here, and the launcher would be left with a dead bar.
        disableStatusBarIfPinned();
        mainHandler.postDelayed(this::disableStatusBarIfPinned, LOCK_TASK_SETTLE_MS);
    }

    /**
     * The status bar is disabled if and only if Muralis holds the lock-task pin, which is not
     * always in place by the time startLockTask() returns.
     */
    private void disableStatusBarIfPinned() {
        ActivityManager activityManager = getSystemService(ActivityManager.class);
        boolean pinned = activityManager != null
                && activityManager.getLockTaskModeState() != ActivityManager.LOCK_TASK_MODE_NONE;
        setStatusBarDisabled(pinned);
    }

    /** A working shade on the configuration screen would be a route into Android's Settings. */
    private void setStatusBarDisabled(boolean disabled) {
        DevicePolicyManager policy = getSystemService(DevicePolicyManager.class);
        if (policy == null || !policy.isDeviceOwnerApp(getPackageName())) {
            return;
        }
        try {
            policy.setStatusBarDisabled(KioskDeviceAdminReceiver.componentName(this), disabled);
        } catch (SecurityException notOwner) {
            Log.w(TAG, "Status-bar policy refused", notOwner);
        }
    }

    private void releaseKioskPolicy() {
        DevicePolicyManager policy = getSystemService(DevicePolicyManager.class);
        if (policy == null || !policy.isDeviceOwnerApp(getPackageName())) {
            return;
        }
        ActivityManager activityManager = getSystemService(ActivityManager.class);
        if (activityManager != null
                && activityManager.getLockTaskModeState()
                        != ActivityManager.LOCK_TASK_MODE_NONE) {
            try {
                stopLockTask();
            } catch (IllegalStateException alreadyReleased) {
                // The state check above can race the system's own release.
                Log.w(TAG, "Lock task was already released", alreadyReleased);
            }
        }
    }

    /**
     * setStatusBarDisabled only takes effect in lock-task mode, so the bar is enabled first and the
     * pin dropped after. The other way round leaves the launcher with bars that are drawn but dead.
     */
    private void releaseForOtherApp() {
        setStatusBarDisabled(false);
        releaseKioskPolicy();
    }

    private static String normalizeUrl(String value) {
        String url = value.trim();
        if (url.isEmpty()) {
            return "";
        }
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            return "http://" + url;
        }
        return url;
    }


    private LinearLayout buttonRow(Button... buttons) {
        LinearLayout row = new LinearLayout(this);
        boolean wide = getResources().getConfiguration().screenWidthDp >= 600;
        row.setOrientation(wide ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        // Start, not centred: LinearLayout adds half a centred child's top margin to its offset,
        // which pushes every button below the row and cuts off its bottom edge.
        row.setBaselineAligned(false);
        row.setGravity(Gravity.START | Gravity.TOP);
        // LinearLayout draws a divider only between visible children, so a hidden button leaves no
        // gap behind.
        android.graphics.drawable.GradientDrawable gap =
                new android.graphics.drawable.GradientDrawable();
        gap.setSize(dp(8), 0);
        row.setDividerDrawable(gap);
        row.setShowDividers(LinearLayout.SHOW_DIVIDER_MIDDLE);
        for (int i = 0; i < buttons.length; i++) {
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            params.topMargin = dp(8);
            row.addView(buttons[i], params);
        }
        return row;
    }

    private LinearLayout fittingButtonRow(Button... buttons) {
        LinearLayout built = buttonRow(buttons);
        LinearLayout row = new LinearLayout(this) {
            @Override
            protected void onMeasure(int widthSpec, int heightSpec) {
                int needed = getPaddingLeft() + getPaddingRight();
                boolean first = true;
                for (int i = 0; i < getChildCount(); i++) {
                    View child = getChildAt(i);
                    if (child.getVisibility() == View.GONE) {
                        continue;
                    }
                    needed += first || getDividerDrawable() == null ? 0
                            : getDividerDrawable().getIntrinsicWidth();
                    first = false;
                    child.measure(MeasureSpec.UNSPECIFIED, MeasureSpec.UNSPECIFIED);
                    LayoutParams params = (LayoutParams) child.getLayoutParams();
                    needed += child.getMeasuredWidth() + params.leftMargin + params.rightMargin;
                }
                boolean fits = MeasureSpec.getMode(widthSpec) == MeasureSpec.UNSPECIFIED
                        || needed <= MeasureSpec.getSize(widthSpec);
                setOrientation(fits ? HORIZONTAL : VERTICAL);
                super.onMeasure(widthSpec, heightSpec);
            }
        };
        row.setBaselineAligned(false);
        row.setGravity(built.getGravity());
        row.setDividerDrawable(built.getDividerDrawable());
        row.setShowDividers(built.getShowDividers());
        while (built.getChildCount() > 0) {
            View child = built.getChildAt(0);
            ViewGroup.LayoutParams params = child.getLayoutParams();
            built.removeViewAt(0);
            row.addView(child, params);
        }
        return row;
    }

    /** Horizontal only: vertical centring cuts off the buttons' bottom edge. */
    private LinearLayout centeredButtonRow(Button... buttons) {
        LinearLayout row = buttonRow(buttons);
        row.setGravity(Gravity.CENTER_HORIZONTAL | Gravity.TOP);
        return row;
    }

    private LinearLayout editorButtonRow(Button save, Button remove) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setBaselineAligned(false);
        row.setGravity(Gravity.START | Gravity.TOP);
        for (Button button : new Button[] {save, remove}) {
            if (button == null) {
                continue;
            }
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            params.rightMargin = dp(8);
            params.topMargin = dp(8);
            row.addView(button, params);
        }
        return row;
    }

    private LinearLayout pairedButtonRow(Button... buttons) {
        if (buttons.length < 2 || getResources().getConfiguration().screenWidthDp >= 600) {
            return buttonRow(buttons);
        }
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        // Both off, for the reason buttonRow gives: a centred child's margin lands in the row's own
        // offset and cuts the bottom edge off every button in it.
        row.setBaselineAligned(false);
        row.setGravity(Gravity.START | Gravity.TOP);
        for (int i = 0; i < buttons.length; i++) {
            // A weighted child is given its share whatever its minimum says, and a 160 dp minimum
            // would make the pair wider than a phone's card.
            buttons[i].setMinWidth(0);
            buttons[i].setMinimumWidth(0);
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) {
                params.leftMargin = dp(12);
            }
            params.topMargin = dp(10);
            row.addView(buttons[i], params);
        }
        return row;
    }

    private enum RowColour { PLAIN, MAIN, DANGER, ADD }

    /** A platform Button carries a 48 dp minimum height that padding alone cannot get under. */
    private Button rowButton(KioskTheme theme, String label) {
        return rowButton(theme, label, RowColour.PLAIN);
    }


    private Button rowButton(KioskTheme theme, String label, RowColour colour) {
        Button chip = pillShaped(new PillButton(this), label, 12);
        chip.setMinHeight(dp(32));
        chip.setMinimumHeight(dp(32));
        boolean on = colour != RowColour.PLAIN;
        chip.setTextColor(on ? theme.onSecondaryContainer : theme.subtext);
        android.graphics.drawable.GradientDrawable face = theme.panel(
                on ? theme.secondaryContainer : Color.TRANSPARENT, dp(8));
        if (!on) {
            face.setStroke(dp(1), theme.border);
        }
        chip.setBackground(theme.ripple(face, theme.panel(Color.WHITE, dp(8)), theme.text));
        if (on) {
            chip.setText("✓ " + label);
        }
        return chip;
    }

    private LinearLayout.LayoutParams matchWrap() {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(16);
        return params;
    }

    private LinearLayout.LayoutParams matchWrapClose() {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(6);
        return params;
    }



    /** parsePort clamps, which would silently store another port than the one typed. */
    private static Integer parsePortStrict(String value) {
        if (value == null) {
            return null;
        }
        try {
            int port = Integer.parseInt(value.trim());
            return port >= 1 && port <= 65535 ? port : null;
        } catch (NumberFormatException invalid) {
            return null;
        }
    }

    private static int parsePort(String value, int fallback) {
        try {
            int port = Integer.parseInt(value.trim());
            if (port >= 1 && port <= 65535) {
                return port;
            }
        } catch (NumberFormatException ignored) {
        }
        return fallback;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
