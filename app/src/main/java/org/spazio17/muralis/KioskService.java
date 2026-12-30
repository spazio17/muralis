/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.admin.DevicePolicyManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.Sensor;
import android.hardware.SensorManager;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.NetworkCapabilities;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.os.SystemClock;
import android.util.Log;

public final class KioskService extends Service implements KioskCommandDispatcher.Executor,
        Automations.Clock {
    private static final String TAG = "MuralisService";
    private static final String ACTION_RELOAD_CONFIGURATION =
            "org.spazio17.muralis.action.RELOAD_CONFIGURATION";
    private static final String ACTION_PUBLISH_TELEMETRY_SOON =
            "org.spazio17.muralis.action.PUBLISH_TELEMETRY_SOON";
    private static final String ACTION_DISPLAY_OFF =
            "org.spazio17.muralis.action.DISPLAY_OFF";
    private static final String CHANNEL_ID = "kiosk_runtime";
    private static final int NOTIFICATION_ID = 505;
    private static final long REMOTE_POWER_DELAY_MS = 2_000L;
    private static final long RESTART_RELAUNCH_DELAY_MS = 3_000L;
    private static final long WAKE_HANDOVER_MS = 10_000L;
    private static final long RESTART_EXIT_DELAY_MS = 750L;
    private static final int RESTART_REQUEST_CODE = 7_301;
    private static final long STATS_SAMPLE_INTERVAL_MS = 2_000L;
    private static final long TELEMETRY_INTERVAL_MS = 60_000L;
    private static final long STATE_ECHO_DELAY_MS = 400L;
    /**
     * No public API reports the full scale of SCREEN_BRIGHTNESS, and a device may use 1023 or 4095.
     */
    private static final int SYSTEM_BRIGHTNESS_SCALE = 255;
    static final String APPLIED_BRIGHTNESS_KEY = "applied_brightness_percent";
    static final java.io.File POWER_SUPPLY_CLASS = new java.io.File("/sys/class/power_supply");

    private long createdAtMs;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private HandlerThread telemetryThread;
    private Handler telemetryHandler;
    private TelemetryCollector telemetryCollector;
    private volatile MqttController mqttController;
    private volatile HttpAdminServer httpAdminServer;

    HttpAdminServer webAdmin() {
        return httpAdminServer;
    }
    private volatile FleetServer fleetServer;
    private volatile NetworkSpeaker networkSpeaker;
    private volatile EspHomeServer espHome;
    private String espHomeInputs;
    private String speakerInputs;
    private android.net.nsd.NsdManager.RegistrationListener announcement;
    private String announcedKey = "";
    private android.net.ConnectivityManager.NetworkCallback networkWatch;
    private final Runnable networkBack = () -> {
        FleetServer.networkBack();
        EspHomeServer.reannounce();
        stopAnnouncement();
        refreshAnnouncement();
        FleetServer.heartbeatSoon(this, "network back");
    };
    private static final long ANNOUNCE_RETRY_MS = 60_000L;
    private SystemStats systemStats;
    private NetworkGate startupGate;
    private String mqttInputs;
    private String httpInputs;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private HardwareProperties hardwareProperties;
    private long lastRebuildAtMs;
    private TelemetryCollector.Watch lastPublishedWatch;

    private final Runnable statsTask = new Runnable() {
        @Override
        public void run() {
            SystemStats.Sample sample = systemStats.sample();
            fillFromHardwareHal(sample);
            SystemStats.RuntimeFacts facts = collectRuntimeFacts();
            KioskRuntimeState.publish(sample, facts,
                    SystemStats.formatOverlay(sample, facts),
                    SystemStats.formatOverlayHtml(sample, facts));

            long now = KioskRuntimeState.nowMs();
            maybeMaintainDashboard(now);

            MqttController heartbeatClient = mqttController;
            if (heartbeatClient != null
                    && now - lastHeartbeatMs >= MqttController.HEARTBEAT_INTERVAL_MS) {
                lastHeartbeatMs = now;
                heartbeatClient.heartbeat();
            }

            if (telemetryCollector != null) {
                TelemetryCollector.Watch watch = telemetryCollector.readWatch();
                if (watch.differsFrom(lastPublishedWatch)) {
                    lastPublishedWatch = watch;
                    publishStateSoon();
                }
            }
            beatWhileDark();
            Sensors hub = sensors;
            if (hub != null) {
                // On every tick, because Android can take the camera away or end a scan.
                refreshSensors();
                hub.poll();
            }
            mainHandler.post(KioskService.this::refreshAnnouncement);
            telemetryHandler.postDelayed(this, STATS_SAMPLE_INTERVAL_MS);
        }
    };

    private long lastHeartbeatMs;
    private long lastFleetHeartbeatMs;
    private String lastFleetHeartbeatAddress = "";
    private boolean lastFleetHeartbeatPageError;

    private final Runnable stateEchoTask = new Runnable() {
        @Override
        public void run() {
            MqttController mqtt = mqttController;
            org.json.JSONObject state = mqtt != null || EspHomeServer.isRunning()
                    ? telemetryJson() : null;
            if (state != null) {
                EspHomeServer.publishState(state);
            }
            if (mqtt != null) {
                mqtt.publishState(state);
                lastPublishedWatch = telemetryCollector == null
                        ? lastPublishedWatch : telemetryCollector.readWatch();
            }
        }
    };

    private final Runnable telemetryTask = new Runnable() {
        @Override
        public void run() {
            MqttController mqtt = mqttController;
            org.json.JSONObject state = mqtt != null || EspHomeServer.isRunning()
                    ? telemetryJson() : null;
            if (state != null) {
                EspHomeServer.publishState(state);
            }
            if (mqtt != null) {
                mqtt.publishState(state);
                lastPublishedWatch = telemetryCollector == null
                        ? lastPublishedWatch : telemetryCollector.readWatch();
            }
            ensureDashboardOnScreen("periodic check");
            SystemStats.RuntimeFacts facts = KioskRuntimeState.lastFacts();
            String address = facts == null ? "" : facts.ipAddress;
            boolean pageError = facts != null && SystemStats.pageErrorIsCurrent(facts);
            long now = android.os.SystemClock.elapsedRealtime();
            if (!address.isEmpty() && (!address.equals(lastFleetHeartbeatAddress)
                    || pageError != lastFleetHeartbeatPageError
                    || now - lastFleetHeartbeatMs >= FleetServer.HEARTBEAT_INTERVAL_MS)) {
                String why = !address.equals(lastFleetHeartbeatAddress) ? "address changed"
                        : pageError != lastFleetHeartbeatPageError ? "page error changed"
                        : "periodic";
                lastFleetHeartbeatMs = now;
                lastFleetHeartbeatAddress = address;
                lastFleetHeartbeatPageError = pageError;
                FleetServer.heartbeatSoon(KioskService.this, why);
            }
            FleetServer.syncProfileSoon(KioskService.this, "periodic");
            judgeFleetAlerts();
            telemetryHandler.postDelayed(this, TELEMETRY_INTERVAL_MS);
        }
    };

    private final FleetAlerts fleetAlerts = new FleetAlerts();
    private static final int WEBHOOK_TIMEOUT_MS = 8_000;
    static final int RECENT_ALERTS = 10;
    private static final java.util.ArrayDeque<org.json.JSONObject> RECENT =
            new java.util.ArrayDeque<>();

    static void alertsChanged(Context context) {
        publishTelemetrySoon(context);
    }

    private boolean alertsEnabled() {
        return !KioskConfig.fleetIdOf(this).isEmpty()
                && !FleetServer.profileSource("alerts").isEmpty()
                && FleetServer.proStatus(this).pro;
    }

    private long lastAlertJudgeMs;
    private long alertsListeningSinceMs;

    private void judgeFleetAlerts() {
        if (!alertsEnabled()) {
            forgetFleetAlerts();
            return;
        }
        FleetAlerts.Settings settings = KioskConfig.alertsOf(this);
        FleetAlerts.Facts facts = new FleetAlerts.Facts();
        SystemStats.RuntimeFacts runtime = KioskRuntimeState.lastFacts();
        SystemStats.Sample sample = KioskRuntimeState.lastSample();
        if (runtime != null) {
            facts.pageError = SystemStats.pageErrorIsCurrent(runtime);
            facts.pageErrorDetail = runtime.lastPageError == null ? "" : runtime.lastPageError;
            facts.batteryPercent = runtime.batteryPresent ? runtime.batteryPercent : -1;
        }
        if (sample != null) {
            facts.temperatureC = sample.cpuTemperatureC;
        }
        facts.storageFreeMb = new android.os.StatFs(android.os.Environment.getDataDirectory()
                .getPath()).getAvailableBytes() / (1024 * 1024);
        facts.displayOff = displayIsOff(this);
        StringBuilder refused = new StringBuilder();
        for (String section : FleetDocument.SECTIONS) {
            if (!KioskRuntimeState.fleetProfileRefused(section).isEmpty()) {
                refused.append(refused.length() == 0 ? "" : ", ")
                        .append(FleetDocument.sectionLabel(section));
            }
        }
        facts.refused = refused.toString();
        String newest = FleetHealth.newest(FleetServer.healthMembers(this));
        facts.updateTo = FleetHealth.older(BuildConfig.VERSION_NAME, newest) ? newest : "";
        // After a gap this panel slept or stalled, and would otherwise report the whole fleet
        // offline.
        long now = SystemClock.elapsedRealtime();
        if (lastAlertJudgeMs > 0 && now - lastAlertJudgeMs > 3 * TELEMETRY_INTERVAL_MS) {
            alertsListeningSinceMs = now;
        }
        lastAlertJudgeMs = now;
        long listening = now - Math.max(createdAtMs, alertsListeningSinceMs);
        java.util.List<FleetAlerts.Peer> peers = new java.util.ArrayList<>();
        org.json.JSONArray known = FleetServer.peersJson(this);
        for (int i = 0; i < known.length(); i++) {
            org.json.JSONObject peer = known.optJSONObject(i);
            if (peer != null) {
                org.json.JSONObject health = peer.optJSONObject("health");
                peers.add(new FleetAlerts.Peer(peer.optString("id"), peer.optString("name"),
                        peer.optLong("seen_ago_ms", -1) < 0 ? -1
                                : Math.min(peer.optLong("seen_ago_ms", -1), listening),
                        health != null && health.optBoolean("display_off")));
            }
        }
        deliverAlerts(fleetAlerts.judge(settings, facts, KioskConfig.deviceIdOf(this),
                fleetPanelName(), peers, listening));
    }

    void alertEvent(String kind, boolean on, String detail) {
        Handler handler = telemetryHandler;
        if (handler == null) {
            return;
        }
        handler.post(() -> {
            if (!alertsEnabled()) {
                return;
            }
            deliverAlerts(fleetAlerts.event(KioskConfig.alertsOf(this), kind, on,
                    KioskConfig.deviceIdOf(this), fleetPanelName(), detail));
        });
    }

    private String fleetPanelName() {
        java.util.Map<String, Object> member = FleetDocument.memberByKey(
                KioskConfig.fleetDocumentOf(this), KioskRuntimeState.fleetKey());
        String id = KioskConfig.deviceIdOf(this);
        return member == null ? id : TinyJson.string(member, FleetDocument.NAME, id);
    }

    private void forgetFleetAlerts() {
        fleetAlerts.reset();
    }

    private void deliverAlerts(java.util.List<FleetAlerts.Alert> alerts) {
        if (alerts.isEmpty()) {
            return;
        }
        FleetAlerts.Settings settings = KioskConfig.alertsOf(this);
        String fleet = KioskConfig.fleetNameOf(this);
        for (FleetAlerts.Alert alert : alerts) {
            Log.i(TAG, "Fleet alert: " + alert.kind + " " + (alert.on ? "on" : "off") + " for "
                    + alert.panelName);
        }
        new Thread(() -> {
            for (FleetAlerts.Alert alert : alerts) {
                remember(alert, sendAlert(this, settings, fleet, alert));
            }
        }, "MuralisAlertSend").start();
    }

    static boolean displayIsOff(Context context) {
        PowerManager power = context.getSystemService(PowerManager.class);
        return KioskConfig.visualOffBootCount(context) >= 0
                || (power != null && !power.isInteractive());
    }

    static java.util.List<String> sendAlert(Context context, FleetAlerts.Settings settings,
            String fleet, FleetAlerts.Alert alert) {
        java.util.List<String> told = new java.util.ArrayList<>();
        if (!settings.ntfyUrl.isEmpty()) {
            told.add(answer("ntfy", post(FleetAlerts.ntfyServer(settings.ntfyUrl),
                    FleetAlerts.ntfyBody(settings.ntfyUrl, fleet, alert), settings.ntfyToken)));
        }
        String kind = settings.chatUrl.isEmpty() ? null : FleetAlerts.chatKind(settings.chatUrl);
        if (kind != null) {
            told.add(answer(kind, post(settings.chatUrl, FleetAlerts.chatBody(kind, fleet, alert),
                    "")));
        }
        if (!settings.mqttTopic.isEmpty()) {
            KioskService service = liveService();
            MqttController mqtt = service == null ? null : service.mqttController;
            told.add(mqtt != null && mqtt.publishAlert(settings.mqttTopic, FleetAlerts.json(fleet,
                    alert, java.time.Instant.now().toString())) ? "MQTT"
                    : "MQTT not connected");
        }
        if (!settings.webhookUrl.isEmpty()) {
            told.add(answer("Web address", post(settings.webhookUrl, FleetAlerts.json(fleet,
                    alert, java.time.Instant.now().toString()), "")));
        }
        if (!told.isEmpty()) {
            Log.i(TAG, "Fleet alert told: " + String.join(", ", told));
        }
        return told;
    }

    private static String answer(String where, int status) {
        return status >= 200 && status < 300 ? where : status < 0 ? where + " not reached"
                : where + " answered " + status;
    }

    private static int post(String url, String json, String bearer) {
        java.net.HttpURLConnection connection = null;
        try {
            connection = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
            connection.setConnectTimeout(WEBHOOK_TIMEOUT_MS);
            connection.setReadTimeout(WEBHOOK_TIMEOUT_MS);
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            if (!bearer.isEmpty()) {
                connection.setRequestProperty("Authorization", "Bearer " + bearer);
            }
            byte[] body = json.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            connection.setFixedLengthStreamingMode(body.length);
            try (java.io.OutputStream out = connection.getOutputStream()) {
                out.write(body);
            }
            return connection.getResponseCode();
        } catch (java.io.IOException | RuntimeException failed) {
            return -1;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private static void remember(FleetAlerts.Alert alert, java.util.List<String> told) {
        try {
            org.json.JSONObject entry = new org.json.JSONObject()
                    .put("title", FleetAlerts.title(alert))
                    .put("detail", FleetAlerts.detailOf(alert))
                    .put("at", System.currentTimeMillis())
                    .put("told", new org.json.JSONArray(told));
            synchronized (RECENT) {
                RECENT.addFirst(entry);
                while (RECENT.size() > RECENT_ALERTS) {
                    RECENT.removeLast();
                }
            }
        } catch (org.json.JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static org.json.JSONArray recentAlerts() {
        synchronized (RECENT) {
            return new org.json.JSONArray(RECENT);
        }
    }

    static String testAlert(Context context, java.util.Map<String, Object> values) {
        FleetAlerts.Settings settings = new FleetAlerts.Settings();
        settings.ntfyUrl = FleetProfile.shown(values.get("alert_ntfy_url"));
        settings.ntfyToken = FleetProfile.shown(values.get("alert_ntfy_token"));
        settings.chatUrl = FleetProfile.shown(values.get("alert_chat_url"));
        settings.mqttTopic = FleetProfile.shown(values.get("alert_mqtt_topic"));
        settings.webhookUrl = FleetProfile.shown(values.get("alert_webhook_url"));
        String fleet = KioskConfig.fleetNameOf(context);
        String id = KioskConfig.deviceIdOf(context);
        java.util.Map<String, Object> self = FleetDocument.memberByKey(
                KioskConfig.fleetDocumentOf(context), KioskRuntimeState.fleetKey());
        FleetAlerts.Alert test = new FleetAlerts.Alert(FleetAlerts.TEST, id,
                self == null ? id : TinyJson.string(self, FleetDocument.NAME, id), true, "");
        java.util.List<String> told = sendAlert(context, settings, fleet, test);
        if (told.isEmpty()) {
            return "No address to send to: set ntfy, a chat, an MQTT topic or a web address,"
                    + " then Save.";
        }
        remember(test, told);
        java.util.List<String> failed = new java.util.ArrayList<>();
        java.util.List<String> reached = new java.util.ArrayList<>();
        for (String where : told) {
            (where.contains(" not ") || where.contains(" answered ") ? failed : reached)
                    .add(where);
        }
        if (!failed.isEmpty()) {
            return "Not sent everywhere: " + String.join(", ", failed)
                    + (reached.isEmpty() ? "." : "; sent to " + String.join(", ", reached) + ".");
        }
        return "Test sent: " + String.join(", ", told) + ".";
    }

    private static String refusalOf(KioskCommandDispatcher.Result result) {
        return "accepted".equals(result.status) ? null : result.detail;
    }

    private void callAddress(String rule, String address) {
        java.net.HttpURLConnection connection = null;
        try {
            connection = (java.net.HttpURLConnection) new java.net.URL(address).openConnection();
            connection.setConnectTimeout(WEBHOOK_TIMEOUT_MS);
            connection.setReadTimeout(WEBHOOK_TIMEOUT_MS);
            int status = connection.getResponseCode();
            try (java.io.InputStream in = status < 400 ? connection.getInputStream()
                    : connection.getErrorStream()) {
                if (in != null) {
                    byte[] buffer = new byte[4096];
                    int total = 0;
                    int read;
                    while (total < 65_536 && (read = in.read(buffer)) != -1) {
                        total += read;
                    }
                }
            }
            Log.i(TAG, "Automation \"" + rule + "\": the address answered " + status);
        } catch (java.io.IOException | RuntimeException failed) {
            Log.w(TAG, "Automation \"" + rule + "\": the address could not be reached: "
                    + failed.getMessage());
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    public static void start(Context context) {
        context.startForegroundService(new Intent(context, KioskService.class));
    }

    private void applyProvisionedSettings() {
        String provisioned = KioskConfig.takeProvisionedSettings(this);
        if (provisioned == null) {
            return;
        }
        SettingsTransfer.Contents contents = SettingsTransfer.read(provisioned, null);
        if (contents.problem != null) {
            Log.w(TAG, "The setup QR's settings were not applied: " + contents.problem);
        } else {
            java.util.List<String> refused = SettingsImport.apply(this, contents);
            Log.i(TAG, "Applied the setup QR's settings" + (refused.isEmpty() ? ""
                    : "; refused: " + refused));
        }
    }

    private volatile boolean knocking;

    private final Runnable inviteKnock = new Runnable() {
        @Override
        public void run() {
            String extra = KioskConfig.pendingInvite(KioskService.this);
            if (extra == null) {
                return;
            }
            if (!knocking) {
                knocking = true;
                Context app = getApplicationContext();
                new Thread(() -> {
                    try {
                        FleetServer.answerInvite(app, extra);
                    } catch (RuntimeException failure) {
                        Log.w(TAG, "Answering the invitation failed", failure);
                    } finally {
                        knocking = false;
                    }
                }, "MuralisInviteKnock").start();
            }
            mainHandler.postDelayed(this, 15_000);
        }
    };

    static final String OPEN_AFTER_SETUP = "open_after_setup";
    static final String COMPLIANCE_DUE = "compliance_due";
    private android.database.ContentObserver setupWatcher;

    /**
     * From Android 10 a device owner set up by QR is not told that provisioning is done, and the
     * system's launcher comes up instead of Muralis.
     */
    private void openFirstStartAfterSetup() {
        android.content.SharedPreferences runtime = KioskConfig.storageContext(this)
                .getSharedPreferences("kiosk_runtime", MODE_PRIVATE);
        if (!runtime.getBoolean(OPEN_AFTER_SETUP, false)) {
            return;
        }
        if (!isDeviceOwner()) {
            runtime.edit().remove(OPEN_AFTER_SETUP).apply();
            return;
        }
        // Android 10 marks the setup complete just before its last question to Muralis: opened
        // then, Muralis would cover the question and lose the QR's extras.
        if (runtime.getBoolean(COMPLIANCE_DUE, false)) {
            return;
        }
        if (android.provider.Settings.Secure.getInt(getContentResolver(),
                "user_setup_complete", 0) == 1) {
            runtime.edit().remove(OPEN_AFTER_SETUP).apply();
            Log.i(TAG, "The device's setup is done: opening Muralis's first start");
            // Before the setup's own last HOME, which otherwise asks the person to pick a launcher.
            if (KioskConfig.load(this).wayOutReady()) {
                KioskDeviceAdminReceiver.pinAsHomeActivity(this);
            }
            try {
                startActivity(new Intent(this, KioskActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (RuntimeException refused) {
                Log.w(TAG, "Muralis could not open itself after the setup", refused);
            }
            return;
        }
        if (setupWatcher == null) {
            setupWatcher = new android.database.ContentObserver(new Handler(getMainLooper())) {
                @Override
                public void onChange(boolean selfChange) {
                    openFirstStartAfterSetup();
                }
            };
            getContentResolver().registerContentObserver(android.provider.Settings.Secure
                    .getUriFor("user_setup_complete"), false, setupWatcher);
        }
    }

    public static void reloadConfiguration(Context context) {
        context.startForegroundService(new Intent(context, KioskService.class)
                .setAction(ACTION_RELOAD_CONFIGURATION));
    }

    static void publishTelemetrySoon(Context context) {
        context.startForegroundService(new Intent(context, KioskService.class)
                .setAction(ACTION_PUBLISH_TELEMETRY_SOON));
    }

    static void displayOff(Context context) {
        context.startForegroundService(new Intent(context, KioskService.class)
                .setAction(ACTION_DISPLAY_OFF));
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createdAtMs = SystemClock.elapsedRealtime();
        createNotificationChannel();
        // The base type alone: from Android 14 the camera and microphone types throw unless both
        // permissions are granted.
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, buildNotification(baseForegroundType()),
                    baseForegroundType());
        } else {
            startForeground(NOTIFICATION_ID, buildNotification(0));
        }
        foregroundTypesNow = baseForegroundType();
        // Before anything else reads the settings, and only now that the service is in the
        // foreground: applying them starts this service again, which Android refuses to an app in
        // the background.
        try {
            applyProvisionedSettings();
        } catch (RuntimeException failure) {
            Log.e(TAG, "The settings the setup QR carried could not be applied", failure);
        }
        openFirstStartAfterSetup();
        mainHandler.postDelayed(inviteKnock, 5_000);
        FleetServer.refreshSelfSoon(this);
        judgeLastDarkExit();
        registerReceiver(screenReceiver, screenFilter());
        watchNetwork();
        android.os.UserManager users = getSystemService(android.os.UserManager.class);
        if (users != null && !users.isUserUnlocked()) {
            registerReceiver(unlockReceiver, new IntentFilter(Intent.ACTION_USER_UNLOCKED));
            unlockReceiverRegistered = true;
        }
        applyResourceGuarantees();
        acquireRuntimeLocks();
        // Before the controllers and the telemetry: the first discovery and the first status
        // document must see the stored switches and rules.
        KioskConfig.dropRetiredSettings(this);
        automations = new Automations.Engine(new Automations.Runner() {
            @Override
            public void run(Automations.Rule rule, Automations.Step step) {
                runStep(rule, step);
            }

            @Override
            public void note(Automations.Rule rule, String why) {
                Log.i(TAG, "Automation \"" + rule.name + "\": " + why);
            }
        }, this::scheduleRuleStep, this);
        automations.rules(KioskConfig.automationsOf(this));
        sensors = new Sensors(this, automations);
        integrations = new IntegrationRunner(this, automations, this::publishStateSoon);
        integrations.start();
        beacons = new Beacons(this);
        microphone = new Microphone(this);
        camera = new PanelCamera(this, this::onCameraMotion);
        sensors.source(Sensors.BLUETOOTH, beacons);
        sensors.source(Sensors.MICROPHONE, microphone);
        sensors.source(Sensors.CAMERA, camera);
        sensors.onEdge(this::sensorEdge);
        sensors.onReading(this::sensorReading);
        refreshSensors();
        startControllers();
        startTelemetry();
        live = this;
        new Handler(Looper.getMainLooper()).postDelayed(
                () -> ensureDashboardOnScreen("service started"), RelaunchPolicy.SETTLE_MS);
    }

    /**
     * A vendor's battery manager can force-stop Muralis, which ends all scheduling of this app, and
     * another launcher's task then comes up. From Android 10 a device owner is exempt from the
     * limit on starting an activity from a service.
     */
    private void ensureDashboardOnScreen(String why) {
        long now = System.currentTimeMillis();
        RelaunchPolicy.Verdict verdict = RelaunchPolicy.decide(isDeviceOwner(),
                SystemClock.elapsedRealtime() - createdAtMs, KioskRuntimeState.dashboardAlive(),
                BootReceiver.deviceReadyForDashboard(this), now,
                KioskConfig.lastDashboardRelaunchAt(this));
        if (verdict == RelaunchPolicy.Verdict.NOT_READY
                || verdict == RelaunchPolicy.Verdict.TOO_SOON) {
            Log.i(TAG, "Dashboard is not on screen (" + why + "): " + verdict
                    + ", checking again at the next tick");
            return;
        }
        if (verdict != RelaunchPolicy.Verdict.RELAUNCH) {
            return;
        }
        // Before the start: if the start gets this process killed, the next one must already know
        // of it.
        KioskConfig.recordDashboardRelaunch(this, now);
        try {
            startActivity(new Intent(this, KioskActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            Log.w(TAG, "Dashboard was not on screen (" + why + "); relaunched it");
        } catch (RuntimeException refused) {
            Log.w(TAG, "Dashboard was not on screen (" + why + ") and could not be relaunched",
                    refused);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_RELOAD_CONFIGURATION.equals(intent.getAction())) {
            // Again, because Android's setup can hand over a QR's settings after this service has
            // started.
            applyProvisionedSettings();
            restartControllers();
            mainHandler.removeCallbacks(inviteKnock);
            mainHandler.post(inviteKnock);
            openFirstStartAfterSetup();
            FleetServer.refreshSelfSoon(this);
        } else if (intent != null
                && ACTION_PUBLISH_TELEMETRY_SOON.equals(intent.getAction())) {
            publishStateSoon();
            FleetServer.syncProfileSoon(this, "change");
        } else if (intent != null && ACTION_REFRESH_INTEGRATIONS.equals(intent.getAction())) {
            if (integrations != null) {
                integrations.reload();
                String renewed = intent.getStringExtra(EXTRA_INTEGRATION_RENEWED);
                if (renewed != null) {
                    integrations.credentialsReplaced(renewed);
                }
            }
        } else if (intent != null && ACTION_REFRESH_SENSORS.equals(intent.getAction())) {
            automations.rules(KioskConfig.automationsOf(this));
            refreshSensors();
            publishStateSoon();
        } else if (intent != null && ACTION_TAG_READ.equals(intent.getAction())) {
            tagRead(intent.getStringExtra(EXTRA_TAG_ID), intent.getStringExtra(EXTRA_TAG_CONTENT));
        } else if (intent != null && ACTION_DISPLAY_OFF.equals(intent.getAction())) {
            displayVisualOff();
            publishStateSoon();
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        mainHandler.removeCallbacks(networkBack);
        if (networkWatch != null) {
            try {
                getSystemService(android.net.ConnectivityManager.class)
                        .unregisterNetworkCallback(networkWatch);
            } catch (RuntimeException notRegistered) {
            }
            networkWatch = null;
        }
        if (setupWatcher != null) {
            getContentResolver().unregisterContentObserver(setupWatcher);
            setupWatcher = null;
        }
        try {
            unregisterReceiver(screenReceiver);
        } catch (IllegalArgumentException notRegistered) {
        }
        if (unlockReceiverRegistered) {
            unregisterReceiver(unlockReceiver);
            unlockReceiverRegistered = false;
        }
        stopControllers();
        stopTelemetry();
        if (integrations != null) {
            integrations.stop();
        }
        if (sensors != null) {
            sensors.stop();
        }
        if (beacons != null) {
            beacons.stop();
        }
        if (microphone != null) {
            microphone.stop();
        }
        if (camera != null) {
            camera.stop();
        }
        rulesThread.shutdownNow();
        live = null;
        stopAudio();
        stopSpeech();
        releaseRuntimeLocks();
        super.onDestroy();
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        android.app.admin.DevicePolicyManager policy =
                getSystemService(android.app.admin.DevicePolicyManager.class);
        if (policy == null || !policy.isDeviceOwnerApp(getPackageName())) {
            Log.i(TAG, "Task removed on a non-kiosk install; stopping with it");
            stopSelf();
        }
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    /** The transport has already authenticated the command. */
    KioskCommandDispatcher.Result dispatch(String command, KioskCommandDispatcher.CommandArgs args) {
        KioskCommandDispatcher.Result result = KioskCommandDispatcher.dispatch(command, args, this);
        if ("accepted".equals(result.status)) {
            publishStateSoon();
        }
        return result;
    }

    /** After a delay, or a smart home's control springs back to the last reported state. */
    void publishStateSoon() {
        Handler handler = telemetryHandler;
        if (handler == null) {
            return;
        }
        handler.removeCallbacks(stateEchoTask);
        handler.postDelayed(stateEchoTask, STATE_ECHO_DELAY_MS);
    }

    private void createNotificationChannel() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                getString(R.string.service_channel_name),
                NotificationManager.IMPORTANCE_MIN);
        channel.setShowBadge(false);
        manager.createNotificationChannel(channel);
    }

    /**
     * The text names the camera and the microphone while they are held: Google's foreground-service
     * policy asks for it, and Android 8 has no privacy dot.
     */
    private Notification buildNotification(int types) {
        PendingIntent openKiosk = PendingIntent.getActivity(
                this,
                0,
                new Intent(this, KioskActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP
                                | Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        java.util.List<String> inUse = new java.util.ArrayList<>();
        if (android.os.Build.VERSION.SDK_INT >= 29
                && (types & android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA) != 0) {
            inUse.add("Camera on");
        }
        if (android.os.Build.VERSION.SDK_INT >= 29
                && (types & android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) != 0) {
            inUse.add("Microphone on");
        }
        if (android.os.Build.VERSION.SDK_INT >= 29
                && (types & android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION) != 0) {
            inUse.add("Listening for beacons");
        }
        Notification.Builder builder = new Notification.Builder(this, CHANNEL_ID);
        if (!inUse.isEmpty()) {
            builder.setContentText(android.text.TextUtils.join(" · ", inUse));
        }
        return builder
                .setContentTitle(getString(R.string.service_notification_title))
                .setSmallIcon(R.drawable.ic_notification)
                .setContentIntent(openKiosk)
                .setOngoing(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .build();
    }

    private void applyResourceGuarantees() {
        PowerManager power = getSystemService(PowerManager.class);
        if (power != null && !power.isIgnoringBatteryOptimizations(getPackageName())) {
            // Only logged: Google Play restricts the dialog that asks for the exemption.
            Log.i(TAG, "Not exempt from battery optimisation");
        }

        DevicePolicyManager policy = getSystemService(DevicePolicyManager.class);
        if (policy == null || !policy.isDeviceOwnerApp(getPackageName())) {
            Log.w(TAG, "Not device owner: running at ordinary app priority with no resource "
                    + "guarantees. Provision with `adb shell dpm set-device-owner "
                    + "org.spazio17.muralis/.KioskDeviceAdminReceiver`.");
            return;
        }
        android.content.ComponentName admin = KioskDeviceAdminReceiver.componentName(this);

        try {
            policy.setGlobalSetting(admin, Settings.Global.STAY_ON_WHILE_PLUGGED_IN,
                    Integer.toString(BatteryManager.BATTERY_PLUGGED_AC
                            | BatteryManager.BATTERY_PLUGGED_USB
                            | BatteryManager.BATTERY_PLUGGED_WIRELESS));
        } catch (SecurityException | IllegalArgumentException refused) {
            Log.w(TAG, "Could not pin stay-on-while-plugged-in", refused);
        }

        // The settings show both combinations in plain text, and an accessibility service could
        // read them and make the taps. An empty list permits only those of the system image.
        try {
            policy.setPermittedAccessibilityServices(admin, java.util.Collections.emptyList());
        } catch (SecurityException | IllegalArgumentException refused) {
            Log.w(TAG, "Could not restrict accessibility services", refused);
        }

        // A third-party keyboard sees the passwords being typed, but blocking the one in use would
        // make the settings unusable.
        try {
            String activeIme = Settings.Secure.getString(getContentResolver(),
                    Settings.Secure.DEFAULT_INPUT_METHOD);
            java.util.List<String> permitted = new java.util.ArrayList<>();
            if (activeIme != null && activeIme.contains("/")) {
                permitted.add(activeIme.substring(0, activeIme.indexOf('/')));
            }
            policy.setPermittedInputMethods(admin, permitted);
        } catch (SecurityException | IllegalArgumentException refused) {
            Log.w(TAG, "Could not restrict input methods", refused);
        }
        grantOwnRuntimePermissions(policy, admin);
        Log.i(TAG, "Device-owner resource guarantees applied");
    }

    private void grantOwnRuntimePermissions(
            DevicePolicyManager policy, android.content.ComponentName admin) {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            grantOwnPermission(policy, admin, android.Manifest.permission.POST_NOTIFICATIONS);
        }
        grantOwnPermission(policy, admin,
                android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU
                        ? android.Manifest.permission.READ_MEDIA_IMAGES
                        : android.Manifest.permission.READ_EXTERNAL_STORAGE);
        for (Sensors.Def def : Sensors.ALL) {
            for (String permission : Sensors.permissionsFor(def)) {
                grantOwnPermission(policy, admin, permission);
            }
        }
    }

    private void grantOwnPermission(DevicePolicyManager policy,
            android.content.ComponentName admin, String permission) {
        try {
            boolean granted = policy.setPermissionGrantState(admin, getPackageName(), permission,
                    DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED);
            Log.i(TAG, permission + " auto-grant as device owner: "
                    + (granted ? "applied" : "refused"));
        } catch (SecurityException | IllegalArgumentException refused) {
            Log.w(TAG, "Could not auto-grant " + permission, refused);
        }
    }

    private void acquireRuntimeLocks() {
        PowerManager power = getSystemService(PowerManager.class);
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Muralis:runtime");
        wakeLock.setReferenceCounted(false);
        wakeLock.acquire();

        WifiManager wifi = getSystemService(WifiManager.class);
        if (wifi == null) {
            Log.i(TAG, "Runtime wake lock acquired; no Wi-Fi radio, so no Wi-Fi lock");
            return;
        }
        wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "Muralis:wifi");
        wifiLock.setReferenceCounted(false);
        wifiLock.acquire();
        Log.i(TAG, "Runtime wake and Wi-Fi locks acquired");
    }

    private void releaseRuntimeLocks() {
        if (wifiLock != null && wifiLock.isHeld()) {
            wifiLock.release();
        }
        if (wakeLock != null && wakeLock.isHeld()) {
            wakeLock.release();
        }
    }

    private void startTelemetry() {
        telemetryThread = new HandlerThread("MuralisTelemetry");
        telemetryThread.start();
        telemetryHandler = new Handler(telemetryThread.getLooper());
        telemetryCollector = new TelemetryCollector(this);
        systemStats = new SystemStats();
        hardwareProperties = new HardwareProperties(this);
        telemetryHandler.post(statsTask);
        telemetryHandler.post(telemetryTask);
    }

    private void fillFromHardwareHal(SystemStats.Sample sample) {
        if (hardwareProperties == null) {
            return;
        }
        if (Double.isNaN(sample.cpuBusyPercent)) {
            sample.cpuBusyPercent = hardwareProperties.cpuBusyPercent();
        }
        if (Double.isNaN(sample.cpuTemperatureC)) {
            sample.cpuTemperatureC = hardwareProperties.cpuTemperatureC();
        }
        if (Double.isNaN(sample.gpuTemperatureC)) {
            sample.gpuTemperatureC = hardwareProperties.gpuTemperatureC();
        }
    }

    private void startControllers() {
        cancelStartupGate();
        startupGate = NetworkGate.whenOnline(
                this, mainHandler, "MQTT and the web admin", this::startControllersNow);
    }

    private void startControllersNow() {
        KioskConfig config = KioskConfig.load(this);
        mqttInputs = mqttInputsOf(config);
        httpInputs = httpInputsOf(config);
        mqttController = new MqttController(this, this::handleMqttCommand);
        mqttController.start();
        httpAdminServer = new HttpAdminServer(this, this);
        httpAdminServer.start();
        startFleetServer();
        refreshAnnouncement();
        FleetServer.heartbeatSoon(this, "start");
        restartNetworkSpeaker(config);
        restartEspHome(config);
    }

    private static String speakerInputsOf(KioskConfig config) {
        return config.networkSpeaker + FIELD_SEPARATOR + config.networkSpeakerPort
                + FIELD_SEPARATOR + config.deviceId;
    }

    private void restartNetworkSpeaker(KioskConfig config) {
        String now = speakerInputsOf(config);
        if (now.equals(speakerInputs) && (networkSpeaker != null || !config.networkSpeaker)) {
            return;
        }
        stopNetworkSpeaker();
        speakerInputs = now;
        if (config.networkSpeaker) {
            networkSpeaker = NetworkSpeaker.start(this, config.networkSpeakerPort,
                    config.deviceId, KioskConfig.networkSpeakerUdnOf(this), this::stopAudio);
        }
        KioskRuntimeState.publishSpeakerState(!config.networkSpeaker ? "off"
                : networkSpeaker != null ? "on"
                : "port " + config.networkSpeakerPort + " is in use by another service");
        publishStateSoon();
    }

    private void stopNetworkSpeaker() {
        NetworkSpeaker speaker = networkSpeaker;
        networkSpeaker = null;
        if (speaker != null) {
            speaker.shutdown();
        }
        KioskRuntimeState.publishSpeakerState("off");
    }

    static String setNetworkSpeaker(Context context, boolean on) {
        KioskConfig config = KioskConfig.load(context);
        if (on && !speakerRunning() && !SettingProbe.portFree(config.networkSpeakerPort)) {
            return "port " + config.networkSpeakerPort + " is in use by another service on this"
                    + " device; choose another port first";
        }
        KioskConfig.edit(context).networkSpeaker(on).apply();
        reloadConfiguration(context);
        return null;
    }

    static String saveNetworkSpeakerPort(Context context, String typed) {
        KioskConfig config = KioskConfig.load(context);
        String digits = typed == null ? "" : typed.trim();
        if (!digits.matches("\\d{1,5}")) {
            return "the port must be a number";
        }
        int port = Integer.parseInt(digits);
        String problem = KioskCommandDispatcher.validateSpeakerPort(port,
                config.networkSpeakerPort, config.httpPort, config.fleetPort);
        if (problem != null) {
            return problem;
        }
        boolean ours = port == config.networkSpeakerPort && speakerRunning();
        if (!ours && config.networkSpeaker && !SettingProbe.portFree(port)) {
            return "port " + port + " is already in use by another service on this device";
        }
        KioskConfig.edit(context).networkSpeakerPort(port).apply();
        reloadConfiguration(context);
        return null;
    }

    static boolean speakerRunning() {
        KioskService service = liveService();
        return service != null && service.networkSpeaker != null;
    }

    private static String espHomeInputsOf(KioskConfig config) {
        return config.espHome + FIELD_SEPARATOR + config.espHomePort
                + FIELD_SEPARATOR + config.deviceId;
    }

    private void restartEspHome(KioskConfig config) {
        String now = espHomeInputsOf(config);
        if (now.equals(espHomeInputs) && (espHome != null || !config.espHome)) {
            return;
        }
        stopEspHome();
        espHomeInputs = now;
        if (config.espHome) {
            espHome = EspHomeServer.start(this, config.espHomePort, config.deviceId);
        }
        publishStateSoon();
    }

    private void stopEspHome() {
        EspHomeServer server = espHome;
        espHome = null;
        if (server != null) {
            server.stop();
        }
    }

    static String setEspHome(Context context, boolean on) {
        KioskConfig config = KioskConfig.load(context);
        if (on && !EspHomeServer.isRunning() && !SettingProbe.portFree(config.espHomePort)) {
            return "port " + config.espHomePort + " is in use by another service on this"
                    + " device; choose another port first";
        }
        KioskConfig.edit(context).espHome(on).apply();
        reloadConfiguration(context);
        return null;
    }

    static String saveEspHomePort(Context context, String typed) {
        KioskConfig config = KioskConfig.load(context);
        String digits = typed == null ? "" : typed.trim();
        if (!digits.matches("\\d{1,5}")) {
            return "the port must be a number";
        }
        int port = Integer.parseInt(digits);
        String problem = KioskCommandDispatcher.validateEspHomePort(port, config.espHomePort,
                config.httpPort, config.fleetPort, config.networkSpeakerPort);
        if (problem != null) {
            return problem;
        }
        boolean ours = port == config.espHomePort && EspHomeServer.isRunning();
        if (!ours && config.espHome && !SettingProbe.portFree(port)) {
            return "port " + port + " is already in use by another service on this device";
        }
        KioskConfig.edit(context).espHomePort(port).apply();
        reloadConfiguration(context);
        return null;
    }

    private void startFleetServer() {
        if (fleetServer == null) {
            fleetServer = FleetServer.start(this);
        }
    }

    /** Android's discovery daemon can drop an announcement with the network. */
    private void watchNetwork() {
        android.net.ConnectivityManager connectivity =
                getSystemService(android.net.ConnectivityManager.class);
        if (connectivity == null) {
            return;
        }
        networkWatch = new android.net.ConnectivityManager.NetworkCallback() {
            private boolean lost;

            @Override
            public void onLost(android.net.Network network) {
                lost = true;
            }

            @Override
            public void onAvailable(android.net.Network network) {
                if (!lost) {
                    return;
                }
                lost = false;
                mainHandler.removeCallbacks(networkBack);
                mainHandler.postDelayed(networkBack, 5_000);
            }
        };
        try {
            connectivity.registerDefaultNetworkCallback(networkWatch);
        } catch (RuntimeException refused) {
            networkWatch = null;
            Log.w(TAG, "The network cannot be watched; the announcement is not renewed", refused);
        }
    }

    private void refreshAnnouncement() {
        FleetServer server = fleetServer;
        String state = joinState(this);
        boolean on = server != null && !"alone".equals(state);
        String id = KioskConfig.deviceIdOf(this);
        String tag = FleetJoin.shared.tag(FleetServer.joinClock());
        // The address itself too: a host name such as Android.local is shared by many Android
        // devices on one network.
        SystemStats.RuntimeFacts facts = KioskRuntimeState.lastFacts();
        String address = facts == null || facts.ipAddress == null ? "" : facts.ipAddress;
        String key = on ? id + '\u0000' + server.port() + '\u0000' + server.spki() + '\u0000'
                + state + '\u0000' + tag + '\u0000' + address : "";
        if (key.equals(announcedKey)) {
            return;
        }
        stopAnnouncement();
        // The application's NsdManager: each one starts a thread that never ends on Android 8 to
        // 11, so one per service instance would leak.
        android.net.nsd.NsdManager nsd =
                getApplicationContext().getSystemService(android.net.nsd.NsdManager.class);
        if (!on || nsd == null) {
            return;
        }
        // A DNS-SD instance name holds at most 63 bytes.
        String name = "Muralis " + id;
        while (name.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 63) {
            name = name.substring(0, name.length() - 1);
        }
        android.net.nsd.NsdManager.RegistrationListener listener =
                new android.net.nsd.NsdManager.RegistrationListener() {
                    @Override
                    public void onServiceRegistered(android.net.nsd.NsdServiceInfo registered) {
                        Log.i(TAG, "Announced on the network as " + registered.getServiceName());
                    }

                    @Override
                    public void onRegistrationFailed(android.net.nsd.NsdServiceInfo failed,
                            int error) {
                        Log.w(TAG, "The network announcement failed: " + error
                                + "; trying again in a minute");
                        android.net.nsd.NsdManager.RegistrationListener self = this;
                        mainHandler.postDelayed(() -> {
                            if (announcement == self) {
                                announcement = null;
                                announcedKey = "";
                                refreshAnnouncement();
                            }
                        }, ANNOUNCE_RETRY_MS);
                    }

                    @Override
                    public void onServiceUnregistered(android.net.nsd.NsdServiceInfo gone) {
                        Log.i(TAG, "Network announcement withdrawn");
                    }

                    @Override
                    public void onUnregistrationFailed(android.net.nsd.NsdServiceInfo gone,
                            int error) {
                        Log.w(TAG, "The network announcement could not be withdrawn: " + error);
                    }
                };
        try {
            // Inside the try: a TXT entry past 255 bytes throws here.
            android.net.nsd.NsdServiceInfo info = new android.net.nsd.NsdServiceInfo();
            info.setServiceName(name);
            info.setServiceType("_muralis._tcp");
            info.setPort(server.port());
            info.setAttribute("id", id);
            info.setAttribute("name", id);
            info.setAttribute("port", Integer.toString(server.port()));
            info.setAttribute("spki", server.spki());
            if (!address.isEmpty()) {
                info.setAttribute("address", address);
            }
            info.setAttribute("v", "1");
            info.setAttribute("state", state);
            if (!tag.isEmpty()) {
                info.setAttribute("tag", tag);
            }
            nsd.registerService(info, android.net.nsd.NsdManager.PROTOCOL_DNS_SD, listener);
            announcement = listener;
            announcedKey = key;
        } catch (RuntimeException refused) {
            // Or the tick would repeat the refusal forever.
            announcedKey = key;
            Log.w(TAG, "The network announcement was refused", refused);
        }
    }

    static String joinState(Context context) {
        if (!KioskConfig.fleetIdOf(context).isEmpty()) {
            return "member";
        }
        return FleetJoin.shared.isOpen(FleetServer.joinClock()) ? "joining" : "alone";
    }

    private void stopAnnouncement() {
        if (announcement == null) {
            return;
        }
        android.net.nsd.NsdManager nsd =
                getApplicationContext().getSystemService(android.net.nsd.NsdManager.class);
        if (nsd != null) {
            try {
                nsd.unregisterService(announcement);
            } catch (RuntimeException alreadyGone) {
                Log.d(TAG, "Network announcement already withdrawn");
            }
        }
        announcement = null;
        announcedKey = "";
    }

    private void releaseMovedFleetServer(int memberPort) {
        if (fleetServer != null && fleetServer.port() != memberPort) {
            fleetServer.stop();
            fleetServer = null;
            Log.i(TAG, "Member port changed, member endpoint restarted");
        }
    }

    /** Escaped, because a raw NUL byte makes tools such as grep skip this file as binary. */
    private static final String FIELD_SEPARATOR = "\0";

    /** Holds passwords, so never logged. */
    private static String mqttInputsOf(KioskConfig config) {
        return config.mqttHost + FIELD_SEPARATOR + config.mqttPort + FIELD_SEPARATOR
                + config.mqttUsername + FIELD_SEPARATOR + config.mqttPassword + FIELD_SEPARATOR
                + config.deviceId + FIELD_SEPARATOR + config.mqttTls + FIELD_SEPARATOR
                + config.mqttTlsPin + FIELD_SEPARATOR + config.mqttClientName + FIELD_SEPARATOR
                + config.mqttClientUntil;
    }

    private static String httpInputsOf(KioskConfig config) {
        return config.httpPort + FIELD_SEPARATOR + config.httpAdminPassword
                + FIELD_SEPARATOR + config.webAdminEnabled;
    }

    private void cancelStartupGate() {
        if (startupGate != null) {
            startupGate.cancel();
            startupGate = null;
        }
    }

    /**
     * Stopping MQTT publishes "offline", so an unrelated save would make every entity of the panel
     * unavailable for a moment.
     */
    private void restartControllers() {
        if (startupGate != null && startupGate.isPending()) {
            return;
        }
        KioskConfig config = KioskConfig.load(this);
        String mqttNow = mqttInputsOf(config);
        String httpNow = httpInputsOf(config);

        if (!mqttNow.equals(mqttInputs) || mqttController == null) {
            if (mqttController != null) {
                mqttController.stop();
            }
            mqttInputs = mqttNow;
            mqttController = new MqttController(this, this::handleMqttCommand);
            mqttController.start();
            Log.i(TAG, "MQTT configuration changed, client restarted");
        }

        // The old member port is let go before the web admin restarts, so a web admin moving onto
        // that port finds it free.
        releaseMovedFleetServer(config.fleetPort);
        if (!httpNow.equals(httpInputs) || httpAdminServer == null) {
            if (httpAdminServer != null) {
                httpAdminServer.stop();
            }
            httpInputs = httpNow;
            httpAdminServer = new HttpAdminServer(this, this);
            httpAdminServer.start();
            Log.i(TAG, "Web admin configuration changed, server restarted");
        }
        startFleetServer();
        refreshAnnouncement();
        restartNetworkSpeaker(config);
        restartEspHome(config);
    }

    private void stopControllers() {
        // First: a gate still waiting would otherwise start the controllers again.
        cancelStartupGate();
        if (mqttController != null) {
            mqttController.stop();
        }
        if (httpAdminServer != null) {
            httpAdminServer.stop();
        }
        stopAnnouncement();
        if (fleetServer != null) {
            fleetServer.stop();
            fleetServer = null;
        }
        stopNetworkSpeaker();
        speakerInputs = null;
        stopEspHome();
        espHomeInputs = null;
    }

    private void stopTelemetry() {
        if (telemetryHandler != null) {
            telemetryHandler.removeCallbacksAndMessages(null);
        }
        if (telemetryThread != null) {
            telemetryThread.quitSafely();
        }
    }

    private void maybeMaintainDashboard(long nowMs) {
        java.util.Calendar clock = java.util.Calendar.getInstance();
        RecyclePolicy.Decision decision = RecyclePolicy.decide(nowMs, lastRebuildAtMs,
                clock.get(java.util.Calendar.HOUR_OF_DAY), clock.get(java.util.Calendar.MINUTE),
                RecyclePolicy.QUIET_HOUR, scheduledRecycleMinute(),
                localEpochDay(clock), KioskConfig.lastNightlyRestartDay(this),
                isSystemLowOnMemory(), KioskRuntimeState.operatorOnScreen(), isDeviceOwner());
        if (!decision.act()) {
            return;
        }
        Log.i(TAG, "Dashboard maintenance: " + decision.action + " (" + decision.reason + ")");
        KioskRuntimeState.recordRecycle(decision.reason);
        if (decision.action == RecyclePolicy.Action.NIGHTLY_RESTART) {
            restartApplication(localEpochDay(clock));
            return;
        }
        if (decision.action == RecyclePolicy.Action.NIGHTLY_REBUILD) {
            // The date first: an unrecorded pass fires again on every following tick.
            KioskConfig.recordNightlyRestartDay(this, localEpochDay(clock));
        }
        lastRebuildAtMs = nowMs;
        publishStateSoon();
        kioskRestart();
    }

    private static long localEpochDay(java.util.Calendar clock) {
        long offsetMs = clock.get(java.util.Calendar.ZONE_OFFSET)
                + clock.get(java.util.Calendar.DST_OFFSET);
        return Math.floorDiv(clock.getTimeInMillis() + offsetMs, 86_400_000L);
    }

    /**
     * The date is recorded first: an unrecorded restart fires again after the process returns. An
     * alarm brings the activity back, because START_STICKY and HOME are not enough: another
     * launcher's task underneath can win.
     */
    private void restartApplication(long epochDay) {
        KioskConfig.recordNightlyRestartDay(this, epochDay);
        // Without this the next process would read this exit as the system stopping Muralis.
        DarkWatch.markIntentionalExit(this);
        try {
            android.app.AlarmManager alarms = getSystemService(android.app.AlarmManager.class);
            android.app.PendingIntent relaunch = android.app.PendingIntent.getActivity(
                    this, RESTART_REQUEST_CODE,
                    new Intent(this, KioskActivity.class)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                                    | Intent.FLAG_ACTIVITY_CLEAR_TASK),
                    android.app.PendingIntent.FLAG_ONE_SHOT
                            | android.app.PendingIntent.FLAG_IMMUTABLE);
            if (alarms != null) {
                // From Android 12 setExact throws without an exact-alarm permission, which this app
                // does not hold.
                if (android.os.Build.VERSION.SDK_INT < 31 || alarms.canScheduleExactAlarms()) {
                    alarms.setExact(android.app.AlarmManager.RTC_WAKEUP,
                            System.currentTimeMillis() + RESTART_RELAUNCH_DELAY_MS, relaunch);
                } else {
                    alarms.set(android.app.AlarmManager.RTC_WAKEUP,
                            System.currentTimeMillis() + RESTART_RELAUNCH_DELAY_MS, relaunch);
                }
            }
        } catch (RuntimeException refused) {
            Log.w(TAG, "Could not schedule the post-restart relaunch; relying on START_STICKY",
                    refused);
        }
        Log.i(TAG, "Restarting Muralis for the nightly clean");
        new Handler(Looper.getMainLooper()).postDelayed(() -> System.exit(0),
                RESTART_EXIT_DELAY_MS);
    }

    private int scheduledRecycleMinute() {
        return RecyclePolicy.scheduledMinuteOf(KioskConfig.deviceIdOf(this));
    }

    private boolean isDeviceOwner() {
        DevicePolicyManager policy = getSystemService(DevicePolicyManager.class);
        return policy != null && policy.isDeviceOwnerApp(getPackageName());
    }

    private boolean isSystemLowOnMemory() {
        android.app.ActivityManager manager = getSystemService(android.app.ActivityManager.class);
        if (manager == null) {
            return false;
        }
        android.app.ActivityManager.MemoryInfo info = new android.app.ActivityManager.MemoryInfo();
        manager.getMemoryInfo(info);
        return info.lowMemory;
    }

    /**
     * Without the escape combinations, the admin port and the broker's address: everyone subscribed
     * to the broker can read this.
     */
    org.json.JSONObject telemetryJson() {
        return buildStats(false);
    }

    org.json.JSONObject statsJson() {
        return buildStats(true);
    }

    private org.json.JSONObject buildStats(boolean includeAdminDetail) {
        TelemetryCollector collector = telemetryCollector;
        org.json.JSONObject stats =
                collector == null ? new org.json.JSONObject() : collector.snapshot();
        try {
            // Without secrets: MQTT publishes this too.
            KioskConfig config = KioskConfig.load(this);
            org.json.JSONObject applied = new org.json.JSONObject();
            applied.put("dashboard_url", config.dashboardUrl);
            applied.put("dashboard_shows", KioskConfig.dashboardShowsOf(this));
            applied.put("network_speaker", config.networkSpeaker);
            applied.put("network_speaker_port", config.networkSpeakerPort);
            applied.put("network_speaker_state", KioskRuntimeState.speakerState());
            applied.put("esphome", config.espHome);
            applied.put("esphome_port", config.espHomePort);
            applied.put("esphome_state", EspHomeServer.stateLine(config));
            applied.put("dashboard_cameras", KioskConfig.dashboardCamerasOf(this));
            applied.put("camera_layout", KioskConfig.cameraLayoutOf(this));
            applied.put("camera_big", KioskConfig.cameraBigOf(this));
            applied.put("camera_names", KioskConfig.cameraNamesOf(this));
            applied.put("device_id", config.deviceId);
            if (includeAdminDetail) {
                applied.put("settings_sequence", config.settingsSequence);
                applied.put("launcher_sequence", config.launcherSequence);
                applied.put("escape_pin_set", KioskConfig.escapePinSet(this));
            }
            applied.put("stats_overlay", config.statsOverlay);
            applied.put("volume_buttons_disabled", config.volumeButtonsDisabled);
            applied.put("orientation", config.orientation);
            applied.put("display_off_method",
                    isDeviceOwner() ? config.displayOffMethod : DisplayOffPolicy.FILM);
            applied.put("has_light_sensor", hasLightSensor(this));
            applied.put("auto_brightness", isAutoBrightnessOn(this));
            // Not admin only: the MQTT "Web admin" switch reads this field, and Jinja renders a
            // missing one as OFF.
            applied.put("web_admin_enabled", config.webAdminEnabled);
            BrowserOptions.Settings browser = KioskConfig.browserOf(this);
            applied.put("browser", new org.json.JSONObject()
                    .put("user_agent", browser.userAgent)
                    .put("text_size", browser.textSize)
                    .put("page_zoom", browser.pageZoom)
                    .put("dark_look", browser.dark)
                    .put("back_after_seconds", browser.backAfterSeconds)
                    .put("sign_in", !browser.signInUser.isEmpty())
                    .put("page_camera", browser.pageCamera)
                    .put("page_microphone", browser.pageMicrophone));
            org.json.JSONArray pins = new org.json.JSONArray();
            for (java.util.Map.Entry<String, String> pin
                    : KioskConfig.certificatePinsOf(this).entrySet()) {
                pins.put(new org.json.JSONObject().put("host", pin.getKey())
                        .put("sha256", pin.getValue()));
            }
            applied.put("certificate_pins", pins);
            org.json.JSONArray cameras = new org.json.JSONArray();
            java.util.Map<String, Cameras.Login> logins = includeAdminDetail
                    ? KioskConfig.cameraLoginsOf(this) : java.util.Collections.emptyMap();
            for (Cameras.Camera camera : KioskConfig.camerasOf(this)) {
                org.json.JSONObject one = new org.json.JSONObject().put("name", camera.name);
                if (includeAdminDetail) {
                    // An address can carry a token, so it stays off MQTT.
                    one.put("url", camera.url);
                    one.put("full", camera.full);
                    one.put("sign_in", logins.containsKey(
                            camera.name.toLowerCase(java.util.Locale.ROOT)));
                }
                cameras.put(one);
            }
            applied.put("cameras", cameras);
            org.json.JSONArray groups = new org.json.JSONArray();
            for (Cameras.Group group : KioskConfig.cameraGroupsOf(this)) {
                groups.put(new org.json.JSONObject().put("name", group.name)
                        .put("cameras", new org.json.JSONArray(group.cameras)));
            }
            applied.put("camera_groups", groups);
            CertificatePins.Waiting waiting = CertificatePins.waiting;
            applied.put("certificate_waiting", waiting == null ? org.json.JSONObject.NULL
                    : new org.json.JSONObject().put("host", waiting.host)
                            .put("sha256", waiting.fingerprint)
                            .put("issued_to", waiting.issuedTo)
                            .put("valid_until", waiting.validUntil));
            stats.put("display", displaySnapshot());
            stats.put("ambient", screensaverSnapshot(includeAdminDetail));
            StatusLight.State light = KioskConfig.statusLightOf(this);
            stats.put("light", new org.json.JSONObject()
                    .put("on", light.on)
                    .put("color", StatusLight.formatColor(light.color))
                    .put("brightness", light.percent));
            String locked = KioskConfig.chosenAppOf(this);
            stats.put("app_lock", new org.json.JSONObject()
                    .put("package", locked)
                    .put("app", locked.isEmpty() ? "" : AppLock.labelOf(this, locked))
                    .put("showing", AppLock.appUp)
                    .put("problem", locked.isEmpty() ? ""
                            : String.valueOf(AppLock.problem(this, locked) == null ? ""
                                    : AppLock.problem(this, locked))));
            publishSensorBlock();
            stats.put("sensors", KioskRuntimeState.sensors());
            stats.put("automations", KioskRuntimeState.automations());
            org.json.JSONArray integrationBlock = KioskRuntimeState.integrations();
            // An address may carry a key in its query, and MQTT's state is retained on a broker
            // others read.
            stats.put("integrations", includeAdminDetail ? integrationBlock
                    : IntegrationRunner.withoutSettings(integrationBlock));
            org.json.JSONObject integrationValues = new org.json.JSONObject();
            for (int index = 0; index < integrationBlock.length(); index++) {
                org.json.JSONObject values = integrationBlock.getJSONObject(index)
                        .optJSONObject("values");
                java.util.Iterator<String> ids = values == null
                        ? java.util.Collections.emptyIterator() : values.keys();
                while (ids.hasNext()) {
                    org.json.JSONObject value = values.getJSONObject(ids.next());
                    integrationValues.put(value.getString("sensor"), value.opt("value"));
                }
            }
            stats.put("integration_values", integrationValues);
            if (includeAdminDetail) {
                org.json.JSONObject lists = Sensors.listKeys(KioskRuntimeState.sensors(),
                        Automations.statusJson(KioskConfig.automationsOf(this)));
                lists.put("certificate",
                        AdminCertificate.stateKey(KioskConfig.certificateFacts(this)));
                java.util.Map<String, String> beaconLines = beacons == null
                        ? java.util.Collections.<String, String>emptyMap() : beacons.lines();
                lists.put("beacons", Beacons.listKey(beaconLines.keySet()));
                String integrationsKey = IntegrationRunner.listKey(
                        KioskRuntimeState.integrations());
                lists.put("integrations_home", integrationsKey);
                lists.put("integrations_page", integrationsKey);
                lists.put("fleet", FleetServer.fleetListKey(this));
                stats.put("lists", lists);
                stats.put("beacon_lines", new org.json.JSONObject(beaconLines));
            }
            if (includeAdminDetail) {
                applied.put("http_port", config.httpPort);
                applied.put("fleet_port", config.fleetPort);
                applied.put("fleet_listening", KioskRuntimeState.fleetListening());
                applied.put("fleet_state", FleetServer.stateLine());
                applied.put("fleet_join", FleetServer.joinState(this));
                applied.put("fleet_peers", FleetServer.peersJson(this));
                applied.put("fleet_profile", FleetProfile.state(this));
                applied.put("alert_offline_minutes", config.alerts.offlineMinutes);
                applied.put("alert_page_error", config.alerts.pageError);
                applied.put("alert_battery_below", config.alerts.batteryBelow);
                applied.put("alert_temperature_above", config.alerts.temperatureAbove);
                applied.put("alert_combination_used", config.alerts.combinationUsed);
                applied.put("alert_pin_lockout", config.alerts.pinLockout);
                applied.put("alert_mqtt_topic", config.alerts.mqttTopic);
                applied.put("alert_webhook_url", config.alerts.webhookUrl);
                applied.put("alert_back_online", config.alerts.backOnline);
                applied.put("alert_storage_below_mb", config.alerts.storageBelowMb);
                applied.put("alert_update_available", config.alerts.updateAvailable);
                applied.put("alert_shared_refused", config.alerts.sharedRefused);
                applied.put("alert_quiet_display_off", config.alerts.quietDisplayOff);
                applied.put("alert_ntfy_url", config.alerts.ntfyUrl);
                applied.put("alert_ntfy_token_set", !config.alerts.ntfyToken.isEmpty());
                applied.put("alert_chat_url_set", !config.alerts.chatUrl.isEmpty());
                applied.put("http_tls", KioskRuntimeState.httpAdminSecure());
                applied.put("http_certificate_sha256", KioskRuntimeState.httpAdminFingerprint());
                applied.put("http_certificate", KioskRuntimeState.httpAdminCertificate());
                applied.put("http_certificate_problem",
                        KioskRuntimeState.httpAdminCertificateProblem());
                applied.put("http_certificate_upload",
                        KioskConfig.certificateFacts(this).httpUploadSha256);
                applied.put("mqtt_host", config.mqttHost);
                applied.put("mqtt_port", config.mqttPort);
            }
            stats.put("config", applied);
        } catch (org.json.JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
        return stats;
    }

    private org.json.JSONObject screensaverSnapshot(boolean includeAdminDetail) {
        org.json.JSONObject saver = new org.json.JSONObject();
        ScreensaverPolicy.Settings settings = KioskConfig.screensaverOf(this);
        boolean active = KioskRuntimeState.screensaverActive();
        String problem = settings.enabled()
                ? ScreensaverPolicy.modeProblem(settings.mode, settings.url) : null;
        try {
            saver.put("active", active);
            saver.put("mode", settings.mode);
            saver.put("start_after_seconds", settings.idleSeconds);
            saver.put("off_seconds", settings.offSeconds);
            saver.put("dim_percent", settings.dimPercent);
            saver.put("on_wake", settings.onWake);
            // Not admin only: the MQTT text entity reads this field, and Jinja renders a missing
            // one as empty.
            saver.put("url", settings.url);
            saver.put("picture_seconds", settings.pictureSeconds);
            saver.put("transition", settings.transition);
            saver.put("picture_fit", settings.pictureFit);
            saver.put("shuffle", settings.shuffle);
            saver.put("one_per_start", settings.onePerCycle);
            saver.put("credit", settings.credit);
            saver.put("credit_corner", settings.creditCorner);
            PictureLibrary library = PictureLibrary.get(this);
            saver.put("pictures_state", library.state());
            String picturesProblem = library.problem();
            saver.put("pictures_problem",
                    picturesProblem == null ? org.json.JSONObject.NULL : picturesProblem);
            saver.put("pictures_readable", library.browsesOwnStorage());
            PlaylistDocument playlists = library.playlists().load();
            PlaylistDocument.Playlist inUse = playlists.active();
            saver.put("album", inUse == null ? org.json.JSONObject.NULL : inUse.name);
            saver.put("albums", playlists.size());
            org.json.JSONObject picture = new org.json.JSONObject();
            picture.put("title", KioskRuntimeState.screensaverPictureTitle());
            picture.put("credit", KioskRuntimeState.screensaverPictureCredit());
            saver.put("picture", picture);
            saver.put("problem", problem == null ? org.json.JSONObject.NULL : problem);
            saver.put("summary", ScreensaverPolicy.describe(settings, active));
        } catch (org.json.JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
        return saver;
    }

    private org.json.JSONObject displaySnapshot() {
        org.json.JSONObject display = new org.json.JSONObject();
        try {
            boolean auto = isAutoBrightnessOn(this);
            int scale = SYSTEM_BRIGHTNESS_SCALE;
            int raw = -1;
            try {
                raw = Settings.System.getInt(getContentResolver(),
                        Settings.System.SCREEN_BRIGHTNESS, -1);
            } catch (RuntimeException unavailable) {
                Log.w(TAG, "Could not read the system brightness", unavailable);
            }
            int override = KioskConfig.storageContext(this)
                    .getSharedPreferences("kiosk_runtime", MODE_PRIVATE)
                    .getInt(APPLIED_BRIGHTNESS_KEY, -1);

            PowerManager power = getSystemService(PowerManager.class);
            boolean screenOn = power == null || power.isInteractive();
            String source;
            double percent;
            if (!screenOn) {
                // Before the override, which Ambient can leave behind. Zero and not null, which a
                // smart home shows as unknown.
                source = "display_off";
                percent = 0;
            } else if (override >= 0) {
                boolean saver = KioskRuntimeState.screensaverActive();
                source = saver ? "ambient" : "display_off";
                percent = saver ? override : 0;
            } else {
                source = auto ? "auto" : "manual";
                percent = raw < 0 ? -1 : Math.min(100.0, 100.0 * raw / scale);
            }

            DisplayOffPolicy.Choice choice = chooseDisplayOff(this);
            display.put("screen_on", screenOn);
            display.put("off_method_effective",
                    choice.method == DisplayOffPolicy.Method.SLEEP
                            ? DisplayOffPolicy.SLEEP : DisplayOffPolicy.FILM);
            display.put("off_method_reason", describeDisplayOff(this));
            display.put("off_method_warning", displayOffWarning(this));
            display.put("auto", auto);
            display.put("has_light_sensor", hasLightSensor(this));
            display.put("source", source);
            display.put("brightness_percent",
                    percent < 0 ? org.json.JSONObject.NULL : Math.round(percent));
            display.put("system_raw", raw < 0 ? org.json.JSONObject.NULL : raw);
            display.put("system_scale_assumed", scale);
        } catch (org.json.JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
        return display;
    }

    static long appUptimeMs() {
        return SystemClock.elapsedRealtime() - android.os.Process.getStartElapsedRealtime();
    }

    private SystemStats.RuntimeFacts collectRuntimeFacts() {
        SystemStats.RuntimeFacts facts = new SystemStats.RuntimeFacts();
        facts.appUptimeMs = appUptimeMs();
        facts.rendererDeaths = KioskRuntimeState.rendererDeaths();
        facts.lastRendererDeathAgoMs = KioskRuntimeState.lastRendererDeathAgoMs();
        facts.lastPageFinishedAgoMs = KioskRuntimeState.lastPageFinishedAgoMs();
        facts.lastPageError = KioskRuntimeState.lastPageError();
        facts.lastPageErrorAgoMs = KioskRuntimeState.lastPageErrorAgoMs();
        try {
            facts.batteryPresent = hasBattery(this);
            if (!facts.batteryPresent) {
                PowerSupply.Mains mains = PowerSupply.readMains(POWER_SUPPLY_CLASS);
                if (mains != null) {
                    facts.mainsVolts = mains.volts;
                    facts.mainsWatts = mains.watts;
                }
            }
            BatteryManager battery = getSystemService(BatteryManager.class);
            if (facts.batteryPresent && battery != null) {
                int capacity = battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
                facts.batteryPercent = capacity >= 0 ? capacity : -1;
            }
            // Not BatteryManager.isCharging(), which makes one boolean of "full on mains",
            // "charging" and "plugged in but not taking charge".
            Intent batteryState = registerReceiver(null,
                    new android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (batteryState != null) {
                int status = batteryState.getIntExtra(BatteryManager.EXTRA_STATUS,
                        BatteryManager.BATTERY_STATUS_UNKNOWN);
                // Everything derives from "plugged": some tablets report BATTERY_STATUS_CHARGING
                // after the charger is pulled.
                facts.plugged = batteryState.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0;
                facts.full = facts.batteryPresent && facts.plugged
                        && status == BatteryManager.BATTERY_STATUS_FULL;
                facts.charging = facts.batteryPresent && facts.plugged
                        && (status == BatteryManager.BATTERY_STATUS_CHARGING || facts.full);
                if (facts.batteryPresent && facts.batteryPercent < 0) {
                    int level = batteryState.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                    int scale = batteryState.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
                    facts.batteryPercent = level >= 0 && scale > 0 ? level * 100.0 / scale : -1;
                }
            }
            // WifiManager answers for an idle radio too, with an invalid signal.
            if (activeNetworkHasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                WifiManager wifi = getSystemService(WifiManager.class);
                WifiInfo info = wifi == null ? null : wifi.getConnectionInfo();
                if (info != null) {
                    facts.wifiRssiDbm = info.getRssi();
                }
            }
            facts.ipAddress = activeIpAddress();
        } catch (RuntimeException unavailable) {
        }
        return facts;
    }

    private boolean activeNetworkHasTransport(int transport) {
        ConnectivityManager connectivity = getSystemService(ConnectivityManager.class);
        if (connectivity == null) {
            return false;
        }
        NetworkCapabilities capabilities =
                connectivity.getNetworkCapabilities(connectivity.getActiveNetwork());
        return capabilities != null && capabilities.hasTransport(transport);
    }

    private String activeIpAddress() {
        ConnectivityManager connectivity = getSystemService(ConnectivityManager.class);
        if (connectivity == null) {
            return "";
        }
        LinkProperties link = connectivity.getLinkProperties(connectivity.getActiveNetwork());
        if (link == null) {
            return "";
        }
        String fallback = "";
        for (LinkAddress address : link.getLinkAddresses()) {
            java.net.InetAddress inet = address.getAddress();
            if (inet == null || inet.isLoopbackAddress() || inet.isLinkLocalAddress()) {
                continue;
            }
            if (inet instanceof java.net.Inet4Address) {
                return inet.getHostAddress();
            }
            if (fallback.isEmpty()) {
                fallback = inet.getHostAddress();
            }
        }
        return fallback;
    }

    private static java.util.Map<String, String> namedArguments(org.json.JSONObject arguments) {
        java.util.Map<String, String> named = new java.util.HashMap<>();
        java.util.Iterator<String> names = arguments.keys();
        while (names.hasNext()) {
            String name = names.next();
            if (!arguments.isNull(name)) {
                named.put(name, String.valueOf(arguments.opt(name)));
            }
        }
        return named;
    }

    private void handleMqttCommand(
            String id, String command, org.json.JSONObject arguments) {
        Log.i(TAG, "MQTT command " + command + " id=" + id);
        KioskCommandDispatcher.Result result = dispatchJson(command, arguments);
        mqttController.publishCommandResult(id, result.status, result.detail);
    }

    KioskCommandDispatcher.Result dispatchJson(String command, org.json.JSONObject arguments) {
        Boolean enabled = null;
        if (arguments.has("enabled")) {
            // The shared parser: optBoolean would read {"enabled":1} as false.
            enabled = KioskCommandDispatcher.parseEnabledFlag(arguments.opt("enabled"));
            if (enabled == null) {
                return new KioskCommandDispatcher.Result("rejected", "enabled must be true or false");
            }
        }
        KioskCommandDispatcher.CommandArgs args = new KioskCommandDispatcher.CommandArgs(
                arguments.optInt("percent", -1),
                arguments.optString("url", null),
                enabled,
                arguments.has("value") ? arguments.optString("value", null) : null,
                arguments.isNull("beacon") ? null : arguments.optString("beacon", null),
                namedArguments(arguments));
        return dispatch(command, args);
    }

    @Override
    public void kioskStart() {
        sendUiCommand("dashboard.start", -1, null);
    }

    @Override
    public void kioskStop() {
        sendUiCommand("dashboard.stop", -1, null);
    }

    @Override
    public void kioskReload() {
        sendUiCommand("dashboard.reload", -1, null);
    }

    @Override
    public void kioskRestart() {
        sendUiCommand("app.restart", -1, null);
    }

    @Override
    public void displayWake() {
        DarkWatch.end(this);
        wakeDisplay();
        sendUiCommand("display.wake", -1, null);
    }

    /**
     * The dark record is written before lockNow, so it is there for the next process if the system
     * kills this one.
     */
    @Override
    public void displayVisualOff() {
        DisplayOffPolicy.Choice choice = chooseDisplayOff(this);
        String method = DisplayOffPolicy.FILM;
        if (choice.method == DisplayOffPolicy.Method.SLEEP) {
            DevicePolicyManager policy = getSystemService(DevicePolicyManager.class);
            DarkWatch.begin(this, bootCount(this), DarkWatch.installStamp(this),
                    SystemClock.elapsedRealtime());
            try {
                if (policy == null) {
                    throw new SecurityException("no DevicePolicyManager");
                }
                policy.lockNow();
                method = DisplayOffPolicy.SLEEP;
                Log.i(TAG, "Display off: the screen is asleep (" + choice.why + ")");
            } catch (SecurityException refused) {
                DarkWatch.end(this);
                DarkWatch.recordRefusal(this, bootCount(this));
                Log.w(TAG, "Display off: sleep refused until the next reboot, using the black "
                        + "film", refused);
            }
        } else {
            Log.i(TAG, "Display off: black film (" + choice.why + ")");
        }
        lastDisplayOffMethod = method;
        sendUiCommand("display.visual_off", method);
        if (!DisplayOffPolicy.SLEEP.equals(method)) {
            AppLock.bringMuralisForward(this);
        }
    }

    private volatile String lastDisplayOffMethod = "";

    private void judgeLastDarkExit() {
        DisplayOffPolicy.Exit exit = DarkWatch.judgeAndClear(this, bootCount(this),
                DarkWatch.installStamp(this));
        if (exit == DisplayOffPolicy.Exit.NONE) {
            return;
        }
        if (exit == DisplayOffPolicy.Exit.STOPPED) {
            switchToFilmAfterBadSleep(DarkWatch.WHY_STOPPED);
            Log.w(TAG, "The previous process was stopped while the screen was asleep; "
                    + "Display off is switched to the black film");
            return;
        }
        Log.i(TAG, "The previous process ended while the screen was asleep: " + exit
                + ", which is not held against sleep");
    }

    private void beatWhileDark() {
        if (!DarkWatch.active(this)) {
            interactiveSamplesWhileDark = 0;
            return;
        }
        // Two samples, not ACTION_SCREEN_ON: some tablets send that while going to sleep.
        PowerManager power = getSystemService(PowerManager.class);
        if (power != null && power.isInteractive()) {
            if (++interactiveSamplesWhileDark >= 2) {
                interactiveSamplesWhileDark = 0;
                DarkWatch.end(this);
                Log.i(TAG, "The screen is on again; the sleep ended well");
                publishStateSoon();
            }
            return;
        }
        interactiveSamplesWhileDark = 0;
        long elapsed = SystemClock.elapsedRealtime();
        long lastBeat = DarkWatch.lastBeatElapsedMs(this);
        if (DisplayOffPolicy.frozen(lastBeat, elapsed, DisplayOffPolicy.HEARTBEAT_MS)) {
            switchToFilmAfterBadSleep(DarkWatch.WHY_FROZEN);
            Log.w(TAG, "The process was frozen for " + ((elapsed - lastBeat) / 1000)
                    + " s while the screen was asleep; Display off is switched to the black film");
            publishStateSoon();
        }
        if (elapsed - lastBeat >= DisplayOffPolicy.HEARTBEAT_MS) {
            DarkWatch.beat(this, elapsed);
        }
    }

    /** Not DarkWatch.setMethod, which would forget the record just made. */
    private void switchToFilmAfterBadSleep(String why) {
        DarkWatch.recordStopped(this, System.currentTimeMillis(), why);
        KioskConfig.edit(this).displayOffMethod(DisplayOffPolicy.FILM).apply();
    }

    private static IntentFilter screenFilter() {
        IntentFilter filter = new IntentFilter(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        return filter;
    }

    private boolean unlockReceiverRegistered;

    /**
     * Until the first unlock after a boot the Keystore and credential-encrypted storage cannot be
     * read, so a web admin started before may be closed for want of a key or a password.
     */
    private final BroadcastReceiver unlockReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (!Intent.ACTION_USER_UNLOCKED.equals(intent.getAction())) {
                return;
            }
            if (unlockReceiverRegistered) {
                unregisterReceiver(this);
                unlockReceiverRegistered = false;
            }
            if (httpAdminServer == null || !KioskRuntimeState.httpAdminSecure()) {
                httpInputs = null;
                restartControllers();
            } else if (!KioskRuntimeState.httpAdminCertificateProblem().isEmpty()) {
                reloadAdminCertificate();
            }
            if (startupGate == null || !startupGate.isPending()) {
                startFleetServer();
                refreshAnnouncement();
                if (EspHomeServer.keyUnreadable()) {
                    espHomeInputs = null;
                    restartEspHome(KioskConfig.load(KioskService.this));
                }
            }
        }
    };

    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (Intent.ACTION_SCREEN_ON.equals(intent.getAction()) && sleepTestRunning) {
                // Going to sleep can send a SCREEN_ON too, so the display must be on in two
                // readings.
                PowerManager power = getSystemService(PowerManager.class);
                if (power != null && power.isInteractive()) {
                    sleepTestHandler.postDelayed(() -> {
                        if (sleepTestRunning && power.isInteractive()) {
                            endSleepTestEarly();
                        }
                    }, 500);
                }
            }
            publishStateSoon();
        }
    };

    private int interactiveSamplesWhileDark;

    /** The system setting, not a window override, which would outrank automatic brightness. */
    @Override
    public String setBrightness(int percent) {
        return applyBrightness(this, percent);
    }

    static String applyBrightness(Context context, int percent) {
        if (!canWriteSystemSettings(context)) {
            Log.w(TAG, "Cannot set brightness: WRITE_SETTINGS has not been granted");
            return "brightness needs the WRITE_SETTINGS permission, which has not been granted";
        }
        if (isAutoBrightnessOn(context)) {
            Log.i(TAG, "Refusing a brightness of " + percent
                    + "%: automatic brightness owns the backlight");
            return "automatic brightness is on; turn automatic brightness off to set a level";
        }
        int value = Math.max(1, Math.min(SYSTEM_BRIGHTNESS_SCALE,
                Math.round(percent / 100.0f * SYSTEM_BRIGHTNESS_SCALE)));
        try {
            Settings.System.putInt(context.getContentResolver(),
                    Settings.System.SCREEN_BRIGHTNESS, value);
        } catch (SecurityException | IllegalArgumentException denied) {
            Log.w(TAG, "Could not set the system brightness", denied);
            return "the system refused the brightness write";
        }
        return null;
    }

    @Override
    public void setDashboardUrl(String url) {
        KioskConfig.edit(this).dashboardUrl(url).apply();
        if (KioskConfig.load(this).wayOutReady()
                && !KioskRuntimeState.wizardOnScreen()) {
            sendUiCommand("dashboard.url", -1, url);
        }
        publishTelemetrySoon(this);
    }

    @Override
    public String setDashboardCameras(String name) {
        String chosen = name == null ? "" : name.trim();
        if (chosen.isEmpty()) {
            return "value must name the camera or group";
        }
        Cameras.Camera camera = Cameras.find(KioskConfig.camerasOf(this), chosen);
        Cameras.Group group = Cameras.findGroup(KioskConfig.cameraGroupsOf(this), chosen);
        if (camera == null && group == null) {
            return "no camera or group has that name";
        }
        KioskConfig.edit(this).dashboardCameras(camera != null ? camera.name : group.name).apply();
        if (KioskCommandDispatcher.DASHBOARD_CAMERAS.equals(KioskConfig.dashboardShowsOf(this))
                && KioskConfig.load(this).wayOutReady()
                && !KioskRuntimeState.wizardOnScreen()) {
            sendUiCommand("dashboard.changed", -1, null);
        }
        publishTelemetrySoon(this);
        return null;
    }

    @Override
    public String setDashboardShows(String value) {
        java.util.List<Cameras.Camera> cameras = KioskConfig.camerasOf(this);
        java.util.List<Cameras.Group> groups = KioskConfig.cameraGroupsOf(this);
        String chosen = KioskConfig.dashboardCamerasOf(this);
        boolean exists = !chosen.isEmpty() && (Cameras.find(cameras, chosen) != null
                || Cameras.findGroup(groups, chosen) != null);
        String problem = KioskCommandDispatcher.dashboardShowProblem(value,
                KioskConfig.chosenAppOf(this), !cameras.isEmpty() || !groups.isEmpty(), exists);
        if (problem != null) {
            return problem;
        }
        KioskConfig.edit(this).dashboardShows(value).apply();
        if (KioskConfig.load(this).wayOutReady()
                && !KioskRuntimeState.wizardOnScreen()) {
            sendUiCommand("applock.changed", -1, null);
        }
        publishTelemetrySoon(this);
        return null;
    }

    @Override
    public boolean setOrientation(String value) {
        if (KioskConfig.ORIENTATION_AUTO.equals(value) && !hasAccelerometer(this)) {
            return false;
        }
        KioskConfig.edit(this).orientation(value).apply();
        sendUiCommand("display.orientation", -1, null);
        publishTelemetrySoon(this);
        return true;
    }

    @Override
    public boolean setDisplayOffMethod(String value) {
        if (DisplayOffPolicy.SLEEP.equals(value) && !isDeviceOwner(this)) {
            return false;
        }
        DarkWatch.setMethod(this, value);
        publishTelemetrySoon(this);
        return true;
    }

    static String saveCamera(Context context, String was, String typedName, String typedUrl,
            String typedFull, String typedUser, String typedPassword) {
        String name = typedName == null ? "" : typedName.trim();
        Object[] split = Cameras.splitLogin(typedUrl == null ? "" : typedUrl.trim());
        String url = (String) split[0];
        Cameras.Login inUrl = (Cameras.Login) split[1];
        Object[] splitFull = Cameras.splitLogin(typedFull == null ? "" : typedFull.trim());
        String full = (String) splitFull[0];
        if (inUrl == null) {
            inUrl = (Cameras.Login) splitFull[1];
        }
        String user = inUrl != null ? inUrl.user : typedUser == null ? "" : typedUser.trim();
        String password = inUrl != null ? inUrl.password : typedPassword;
        java.util.List<Cameras.Camera> cameras = KioskConfig.camerasOf(context);
        java.util.List<Cameras.Group> groups = KioskConfig.cameraGroupsOf(context);
        String problem = was != null && !was.isEmpty() && Cameras.find(cameras, was) == null
                ? "the camera was removed meanwhile" : null;
        if (problem == null) {
            problem = Cameras.saveProblem(cameras, groups, was, name, url, full, user, password);
        }
        if (problem != null) {
            return problem;
        }
        KioskConfig.Editor edit = KioskConfig.edit(context);
        if (was != null && !was.isEmpty()
                && was.equalsIgnoreCase(KioskConfig.dashboardCamerasOf(context))) {
            edit.dashboardCameras(name);
        }
        if (was != null && !was.isEmpty() && was.equalsIgnoreCase(KioskConfig.cameraBigOf(context))) {
            edit.cameraLayout(KioskConfig.cameraLayoutOf(context), name,
                    KioskConfig.cameraNamesOf(context));
        }
        edit.cameras(Cameras.with(cameras, was, new Cameras.Camera(name, url, full)))
                .cameraGroups(was == null || was.isEmpty() ? groups
                        : Cameras.afterCamera(groups, was, name))
                .cameraLogins(Cameras.withLogin(KioskConfig.cameraLoginsOf(context), was, name,
                        user, password))
                .apply();
        publishTelemetrySoon(context);
        cameraViewMayHaveChanged(context);
        return null;
    }

    static void cameraViewMayHaveChanged(Context context) {
        KioskService service = liveService();
        if (service != null && !KioskConfig.shownCamerasOf(context).isEmpty()) {
            service.sendUiCommand("dashboard.changed", -1, null);
        }
    }

    static void removeCamera(Context context, String name) {
        boolean chosen = name.equalsIgnoreCase(KioskConfig.dashboardCamerasOf(context));
        KioskConfig.Editor edit = KioskConfig.edit(context)
                .cameras(Cameras.without(KioskConfig.camerasOf(context), name))
                .cameraGroups(Cameras.afterCamera(KioskConfig.cameraGroupsOf(context), name, ""))
                .cameraLogins(Cameras.withoutLogin(KioskConfig.cameraLoginsOf(context), name));
        if (chosen) {
            edit.dashboardCameras("");
        }
        edit.apply();
        publishTelemetrySoon(context);
        dashboardCamerasRemoved(context, chosen);
    }

    private static void dashboardCamerasRemoved(Context context, boolean chosen) {
        KioskService service = liveService();
        if (chosen && service != null) {
            service.sendUiCommand("dashboard.changed", -1, null);
        } else {
            cameraViewMayHaveChanged(context);
        }
    }

    static String saveCameraGroup(Context context, String was, String typedName,
            java.util.List<String> members) {
        String name = typedName == null ? "" : typedName.trim();
        java.util.List<Cameras.Camera> cameras = KioskConfig.camerasOf(context);
        java.util.List<Cameras.Group> groups = KioskConfig.cameraGroupsOf(context);
        java.util.List<String> kept = new java.util.ArrayList<>();
        for (Cameras.Camera camera : cameras) {
            for (String member : members) {
                if (camera.name.equalsIgnoreCase(member)) {
                    kept.add(camera.name);
                    break;
                }
            }
        }
        String problem = was != null && !was.isEmpty() && Cameras.findGroup(groups, was) == null
                ? "the group was removed meanwhile"
                : Cameras.groupProblem(cameras, groups, was, name, kept);
        if (problem != null) {
            return problem;
        }
        KioskConfig.Editor edit = KioskConfig.edit(context);
        if (was != null && !was.isEmpty()
                && was.equalsIgnoreCase(KioskConfig.dashboardCamerasOf(context))) {
            edit.dashboardCameras(name);
        }
        edit.cameraGroups(Cameras.withGroup(groups, was, new Cameras.Group(name, kept))).apply();
        publishTelemetrySoon(context);
        cameraViewMayHaveChanged(context);
        return null;
    }

    static void removeCameraGroup(Context context, String name) {
        boolean chosen = name.equalsIgnoreCase(KioskConfig.dashboardCamerasOf(context));
        KioskConfig.Editor edit = KioskConfig.edit(context)
                .cameraGroups(Cameras.withoutGroup(KioskConfig.cameraGroupsOf(context), name));
        if (chosen) {
            edit.dashboardCameras("");
        }
        edit.apply();
        publishTelemetrySoon(context);
        dashboardCamerasRemoved(context, chosen);
    }

    static java.util.List<Cameras.Tile> cameraTiles(Context context, String name) {
        java.util.Map<String, Cameras.Login> logins = KioskConfig.cameraLoginsOf(context);
        java.util.List<Cameras.Tile> tiles = new java.util.ArrayList<>();
        for (Cameras.Camera camera : Cameras.resolve(KioskConfig.camerasOf(context),
                KioskConfig.cameraGroupsOf(context), name)) {
            tiles.add(new Cameras.Tile(camera.name, camera.url, camera.full,
                    logins.get(camera.name.toLowerCase(java.util.Locale.ROOT))));
        }
        return tiles;
    }

    @Override
    public String cameraShow(String name, String show) {
        return showCamera(name, Automations.SHOW_FULLSCREEN.equals(show), Popup.DEFAULT_SECONDS,
                false);
    }

    String showCamera(String name, boolean fullscreen, int seconds, boolean chime) {
        java.util.List<Cameras.Tile> tiles = cameraTiles(this, name);
        Cameras.Group group = Cameras.findGroup(KioskConfig.cameraGroupsOf(this), name);
        if (tiles.isEmpty()) {
            return group != null ? "the group has no camera" : "no camera or group has that name";
        }
        displayWake();
        showPopup(new Popup.Request(group != null && Cameras.find(KioskConfig.camerasOf(this),
                name) == null ? group.name : tiles.get(0).name, tiles, seconds, true, chime,
                fullscreen));
        return null;
    }

    @Override
    public String cameraTrigger(String name) {
        java.util.List<Cameras.Camera> cameras = KioskConfig.camerasOf(this);
        java.util.List<Cameras.Group> groups = KioskConfig.cameraGroupsOf(this);
        Cameras.Camera camera = Cameras.find(cameras, name);
        Cameras.Group named = Cameras.findGroup(groups, name);
        if (camera == null && named == null) {
            return "no camera or group has that name";
        }
        java.util.Set<String> names = new java.util.HashSet<>();
        names.add(camera != null ? camera.name : named.name);
        if (camera != null) {
            for (Cameras.Group group : groups) {
                for (String member : group.cameras) {
                    if (member.equalsIgnoreCase(camera.name)) {
                        names.add(group.name);
                    }
                }
            }
        }
        Sensors watching = sensors;
        int[] outcome = watching == null ? new int[2] : watching.cameraTriggered(names);
        if (outcome[0] > 0) {
            return null;
        }
        return outcome[1] > 0 ? "cooling down: an automation for this camera ran a moment ago"
                : "no automation waits for this camera";
    }

    @Override
    public void showPopup(Popup.Request request) {
        Popup.pending = request;
        sendUiCommand("popup.show", -1, null);
    }

    @Override
    public void setStatusLight(boolean on, Integer color, int percent) {
        KioskConfig.edit(this).statusLight(on, color, percent).apply();
        sendUiCommand("light.changed", -1, null);
    }

    static String trustCertificate(Context context, String host, String fingerprint) {
        CertificatePins.Waiting waiting = CertificatePins.waiting;
        if (waiting == null || !waiting.host.equalsIgnoreCase(host)
                || !waiting.fingerprint.equals(fingerprint)) {
            return "that certificate is not the one waiting for an answer";
        }
        java.util.Map<String, String> pins = CertificatePins.with(
                KioskConfig.certificatePinsOf(context), waiting.host, waiting.fingerprint);
        if (pins == null) {
            return "the list is full (" + CertificatePins.MAX_PINS + "): remove one first";
        }
        KioskConfig.edit(context).certificatePins(pins).apply();
        CertificatePins.waiting = null;
        Log.i(TAG, "Certificate trusted for " + waiting.host);
        certificatesChanged(context);
        return null;
    }

    static void forgetCertificate(Context context, String host) {
        java.util.Map<String, String> pins = KioskConfig.certificatePinsOf(context);
        if (pins.remove(host.toLowerCase(java.util.Locale.ROOT)) != null) {
            KioskConfig.edit(context).certificatePins(pins).apply();
            Log.i(TAG, "Certificate forgotten for " + host);
        }
        certificatesChanged(context);
    }

    private static void certificatesChanged(Context context) {
        context.sendBroadcast(new Intent(KioskActions.UI_CONTROL)
                .setPackage(context.getPackageName())
                .putExtra(KioskActions.EXTRA_COMMAND, "certificates.changed"),
                KioskActions.PERMISSION_UI_CONTROL);
        publishTelemetrySoon(context);
    }

    void browserOptionsSaved() {
        sendUiCommand("browser.changed", -1, null);
    }

    @Override
    public String setBrowserOption(KioskCommandDispatcher.BrowserOption option, String value) {
        if (option == KioskCommandDispatcher.BrowserOption.DARK && Boolean.parseBoolean(value)
                && !BrowserOptions.darkLookPossible(android.os.Build.VERSION.SDK_INT)) {
            return BrowserOptions.DARK_RULE;
        }
        String permission = option == KioskCommandDispatcher.BrowserOption.PAGE_CAMERA
                ? android.Manifest.permission.CAMERA
                : option == KioskCommandDispatcher.BrowserOption.PAGE_MICROPHONE
                        ? android.Manifest.permission.RECORD_AUDIO : null;
        if (permission != null && Boolean.parseBoolean(value)
                && checkSelfPermission(permission)
                        != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            return BrowserOptions.PERMISSION_RULE;
        }
        KioskConfig.Editor editor = KioskConfig.edit(this);
        switch (option) {
            case USER_AGENT: editor.browserUserAgent(value); break;
            case TEXT_SIZE: editor.browserTextSize(Integer.parseInt(value)); break;
            case PAGE_ZOOM: editor.browserPageZoom(Integer.parseInt(value)); break;
            case DARK: editor.browserDark(Boolean.parseBoolean(value)); break;
            case BACK_AFTER: editor.browserBackAfter(Integer.parseInt(value)); break;
            case PAGE_CAMERA: editor.browserPageCamera(Boolean.parseBoolean(value)); break;
            case PAGE_MICROPHONE: editor.browserPageMicrophone(Boolean.parseBoolean(value)); break;
            default: return null;
        }
        editor.apply();
        sendUiCommand("browser.changed", -1, null);
        return null;
    }

    @Override
    public String setAutoBrightness(boolean enabled) {
        if (!hasLightSensor(this)) {
            return "this device has no ambient light sensor";
        }
        if (!applyAutoBrightness(this, enabled)) {
            return "Muralis needs the \"Modify system settings\" permission to change the"
                    + " brightness";
        }
        sendUiCommand(enabled ? "display.auto_brightness_on" : "display.auto_brightness_off",
                -1, null);
        return null;
    }

    static boolean applyAutoBrightness(Context context, boolean enabled) {
        if (!hasLightSensor(context)) {
            return false;
        }
        if (!canWriteSystemSettings(context)) {
            Log.w(TAG, "Automatic brightness needs the WRITE_SETTINGS grant");
            return false;
        }
        try {
            Settings.System.putInt(context.getContentResolver(),
                    Settings.System.SCREEN_BRIGHTNESS_MODE,
                    enabled ? Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
                            : Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL);
        } catch (SecurityException | IllegalArgumentException denied) {
            Log.w(TAG, "Could not change the brightness mode", denied);
            return false;
        }
        Log.i(TAG, "Automatic brightness " + (enabled ? "enabled" : "disabled"));
        return true;
    }

    static int currentBrightnessPercent(Context context) {
        try {
            int raw = Settings.System.getInt(context.getContentResolver(),
                    Settings.System.SCREEN_BRIGHTNESS, -1);
            if (raw < 0) {
                return -1;
            }
            return Math.max(1, Math.min(100,
                    Math.round(raw * 100.0f / SYSTEM_BRIGHTNESS_SCALE)));
        } catch (RuntimeException unavailable) {
            return -1;
        }
    }

    static boolean isDeviceOwner(Context context) {
        DevicePolicyManager policy = context.getSystemService(DevicePolicyManager.class);
        return policy != null && policy.isDeviceOwnerApp(context.getPackageName());
    }

    static int bootCount(Context context) {
        return Settings.Global.getInt(context.getContentResolver(), Settings.Global.BOOT_COUNT, -1);
    }

    static boolean stopsWhileAsleep(Context context, String sensorId) {
        Sensors.Def def = Sensors.byId(sensorId == null ? "" : sensorId);
        return def != null && def.androidType != 0
                && "silent".equals(KioskConfig.sensorOption(context, def.id + "_asleep", ""))
                && chooseDisplayOff(context).method == DisplayOffPolicy.Method.SLEEP;
    }

    static DisplayOffPolicy.Choice chooseDisplayOff(Context context) {
        PowerManager power = context.getSystemService(PowerManager.class);
        boolean exempt = power != null
                && power.isIgnoringBatteryOptimizations(context.getPackageName());
        Intent battery = context.registerReceiver(null,
                new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        boolean plugged = battery != null
                && battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0;
        return DisplayOffPolicy.choose(KioskConfig.displayOffMethodOf(context),
                isDeviceOwner(context), plugged, exempt, DarkWatch.stoppedAtMs(context),
                DarkWatch.refusedThisBoot(context, bootCount(context)));
    }

    static boolean displayOffWarning(Context context) {
        return DarkWatch.stoppedAtMs(context) > 0;
    }

    static String describeDisplayOff(Context context) {
        if (displayOffWarning(context)) {
            String when = java.text.DateFormat.getDateTimeInstance(
                    java.text.DateFormat.SHORT, java.text.DateFormat.SHORT)
                    .format(new java.util.Date(DarkWatch.stoppedAtMs(context)));
            String how = DarkWatch.WHY_FROZEN.equals(DarkWatch.stoppedWhy(context))
                    ? "froze" : "stopped";
            return "Switched to Black film: Android " + how + " Muralis while the screen was off "
                    + "on " + when + ".";
        }
        DisplayOffPolicy.Choice choice = chooseDisplayOff(context);
        switch (choice.why) {
            case NOT_DEVICE_OWNER:
                return "Display off shows a black film. Turning the screen off needs the "
                        + "device-owner install.";
            case AWAITING_REBOOT:
                return "Display off shows a black film until the panel reboots: the permission "
                        + "to turn the screen off arrived with an update, and Android grants the permission "
                        + "at the next boot.";
            case ON_BATTERY_WITHOUT_EXEMPTION:
                return "Display off shows a black film while the panel runs on battery without "
                        + "a battery optimisation exemption, because Android would cut a sleeping "
                        + "panel off the network.";
            case STOPPED_WHILE_DARK:
            case TRUSTED:
            case CHOSEN:
            default:
                return choice.method == DisplayOffPolicy.Method.SLEEP
                        ? "Display off turns the screen off. A remote wake or the power button "
                                + "turns the screen back on."
                        : "Display off shows a black film at minimum brightness.";
        }
    }

    static boolean canWriteSystemSettings(Context context) {
        return Settings.System.canWrite(context);
    }

    /**
     * A panel powered over Ethernet reports EXTRA_PRESENT false, and its 0 % and "charging" mean
     * nothing.
     */
    static boolean hasBattery(Context context) {
        Intent state = context.registerReceiver(null,
                new android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        return state == null || state.getBooleanExtra(BatteryManager.EXTRA_PRESENT, true);
    }

    static boolean hasLightSensor(Context context) {
        SensorManager sensors = context.getSystemService(SensorManager.class);
        return sensors != null && sensors.getDefaultSensor(Sensor.TYPE_LIGHT) != null;
    }

    static boolean hasAccelerometer(Context context) {
        SensorManager sensors = context.getSystemService(SensorManager.class);
        return sensors != null && sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null;
    }

    static boolean isAutoBrightnessOn(Context context) {
        try {
            return Settings.System.getInt(context.getContentResolver(),
                    Settings.System.SCREEN_BRIGHTNESS_MODE,
                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
                    == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    @Override
    public void openUrlOnce(String url) {
        sendUiCommand("dashboard.open_once", -1, url);
    }

    @Override
    public void showMainDashboard() {
        sendUiCommand("dashboard.open", -1, null);
    }

    @Override
    public String openDashboard() {
        if (KioskRuntimeState.activityInFront() || AppLock.appUp || !isInteractive()) {
            showMainDashboard();
            return null;
        }
        return bringForward("dashboard.open") ? null : "Muralis could not come to the front";
    }

    private boolean isInteractive() {
        PowerManager power = getSystemService(PowerManager.class);
        return power == null || power.isInteractive();
    }

    private boolean bringForward(String uiCommand) {
        wakeDisplay();
        KioskActivity.handRemote(uiCommand);
        try {
            startActivity(new Intent(this, KioskActivity.class).addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
            return true;
        } catch (RuntimeException refused) {
            Log.w(TAG, "Muralis could not come forward for " + uiCommand, refused);
            return false;
        }
    }

    @Override
    public void setWebAdminEnabled(boolean enabled) {
        KioskConfig.edit(this).webAdminEnabled(enabled).apply();
        reloadConfiguration(this);
        publishTelemetrySoon(this);
    }

    @Override
    public String screensaverStart() {
        ScreensaverPolicy.Settings settings = KioskConfig.screensaverOf(this);
        if (!settings.enabled()) {
            return "the Ambient mode is off";
        }
        String problem = ScreensaverPolicy.modeProblem(settings.mode, settings.url);
        if (problem != null) {
            return problem;
        }
        if (KioskConfig.kioskStopped(this)) {
            return "the kiosk is stopped";
        }
        if (!KioskRuntimeState.dashboardAlive() || !KioskRuntimeState.activityInFront()) {
            return "Muralis is not on screen";
        }
        if (KioskRuntimeState.wizardOnScreen()) {
            return "the first-start wizard is on screen";
        }
        if (KioskRuntimeState.recorderOnScreen()) {
            return "the escape combination recorder is on screen";
        }
        PowerManager power = getSystemService(PowerManager.class);
        boolean screenOn = power == null || power.isInteractive();
        int visualOffBoot = KioskConfig.visualOffBootCount(this);
        if (!screenOn || (visualOffBoot >= 0 && visualOffBoot == bootCount(this))) {
            return "the display is off; Display on first";
        }
        sendUiCommand("ambient.start", -1, null);
        return null;
    }

    @Override
    public void screensaverStop() {
        sendUiCommand("ambient.stop", -1, null);
    }

    @Override
    public String setScreensaverPlaylist(String name) {
        PictureLibrary library = PictureLibrary.get(this);
        String asked = name == null ? "" : name.trim();
        String refusal = library.editPlaylists(document -> {
            String wanted = asked;
            PlaylistDocument.Playlist named = wanted.isEmpty() ? null : document.byName(wanted);
            // The MQTT select cannot hold an empty option, so its "No album" means none here. An
            // album really called that wins, which is why the lookup comes first.
            if (named == null && MqttController.PLAYLIST_NONE.equalsIgnoreCase(wanted)) {
                wanted = "";
            }
            if (wanted.isEmpty()) {
                return document.activate(null);
            }
            if (named == null) {
                StringBuilder known = new StringBuilder();
                for (PlaylistDocument.Playlist other : document.all()) {
                    known.append(known.length() == 0 ? "" : ", ").append(other.name);
                }
                return known.length() == 0
                        ? "there are no albums on this panel yet"
                        : "no album called " + wanted + "; this panel has " + known;
            }
            return document.activate(named.id);
        });
        publishTelemetrySoon(this);
        return refusal;
    }

    private Sensors sensors;
    private Automations.Engine automations;
    private IntegrationRunner integrations;
    private Beacons beacons;
    private Microphone microphone;
    private PanelCamera camera;
    static final String ACTION_TAG_READ = "org.spazio17.muralis.TAG_READ";
    static final String EXTRA_TAG_ID = "tag_id";
    static final String EXTRA_TAG_CONTENT = "tag_content";

    static void tagReadSoon(Context context, String chipId, String content) {
        Intent intent = new Intent(context, KioskService.class);
        intent.setAction(ACTION_TAG_READ);
        intent.putExtra(EXTRA_TAG_ID, chipId);
        intent.putExtra(EXTRA_TAG_CONTENT, content);
        context.startService(intent);
    }

    private void tagRead(String chipId, String content) {
        if (sensors == null || !sensors.on(Sensors.NFC)) {
            return;
        }
        String read = content == null ? "" : content;
        String companionTagId = Sensors.homeAssistantTagId(read);
        String tagId = companionTagId != null ? companionTagId : chipId == null ? "" : chipId;
        if (tagId.isEmpty() && read.isEmpty()) {
            Log.i(TAG, "Tag read, with nothing to report: no content on it");
            return;
        }
        // The content's length only: a tag can carry anything.
        Log.i(TAG, "Tag read: " + (tagId.isEmpty() ? "no id" : tagId)
                + (read.isEmpty() ? "" : ", content of " + read.length() + " characters"));
        if (!tagId.isEmpty()) {
            KioskConfig.edit(this).sensorOption("tag_seen_" + tagId,
                    Long.toString(System.currentTimeMillis())).apply();
            KioskConfig.pruneSeenTags(this, 20);
        }
        sensors.tagRead(tagId, read);
        MqttController mqtt = mqttController;
        if (mqtt != null && !tagId.isEmpty()) {
            mqtt.publishTagRead(tagId);
        }
        EspHomeServer.tagRead(tagId);
        publishStateSoon();
    }

    private final java.util.concurrent.ScheduledExecutorService rulesThread =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(
                    task -> new Thread(task, "MuralisRules"));

    private void scheduleRuleStep(long delayMs, Runnable task) {
        try {
            rulesThread.schedule(task, delayMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.RejectedExecutionException stopped) {
        }
    }

    /**
     * Counts while the device sleeps, unlike uptimeMillis, so a Wait the panel slept through is
     * seen as late.
     */
    @Override
    public long nowMs() {
        return SystemClock.elapsedRealtime();
    }

    @Override
    public int minuteOfDay() {
        java.time.LocalTime now = java.time.LocalTime.now();
        return now.getHour() * 60 + now.getMinute();
    }

    @Override
    public int isoDay() {
        return java.time.LocalDate.now().getDayOfWeek().getValue();
    }

    @Override
    public long epochDay() {
        return java.time.LocalDate.now().toEpochDay();
    }

    private void runStep(Automations.Rule rule, Automations.Step step) {
        if (KioskRuntimeState.wizardOnScreen() || KioskConfig.kioskStopped(this)) {
            Log.i(TAG, "Automation \"" + rule.name + "\" not run: the panel is being set up "
                    + "or the kiosk is stopped");
            return;
        }
        Log.i(TAG, "Automation \"" + rule.name + "\": " + step.action);
        String problem = null;
        switch (step.action) {
            case "display_on": displayWake(); break;
            case "display_off": displayVisualOff(); break;
            case "dashboard": showMainDashboard(); break;
            case "ambient": problem = screensaverStart(); break;
            case "play_sound": problem = playAudio(step.argument); break;
            case "say": problem = say(step.argument); break;
            case "reload": kioskReload(); break;
            case "light_on": {
                KioskCommandDispatcher.Result lit = dispatch("light.on",
                        new KioskCommandDispatcher.CommandArgs(-1, null, null, step.argument));
                problem = "accepted".equals(lit.status) ? null : lit.detail;
                break;
            }
            case "popup": {
                java.util.Map<String, String> named = new java.util.HashMap<>();
                named.put("seconds", Integer.toString(step.seconds));
                named.put("chime", step.chime ? "true" : "false");
                problem = refusalOf(dispatch("panel.notify", new KioskCommandDispatcher.CommandArgs(
                        -1, null, null, step.argument, null, named)));
                break;
            }
            case "camera":
                problem = showCamera(step.argument, Automations.SHOW_FULLSCREEN.equals(step.show),
                        step.seconds, step.chime);
                break;
            case "light_off":
                dispatch("light.off", KioskCommandDispatcher.CommandArgs.EMPTY);
                break;
            case "open_page":
                problem = refusalOf(dispatch("dashboard.open_once",
                        new KioskCommandDispatcher.CommandArgs(-1, step.argument)));
                break;
            case "brightness":
                problem = refusalOf(dispatch("display.brightness",
                        new KioskCommandDispatcher.CommandArgs(
                                Integer.parseInt(step.argument), null)));
                break;
            case "ambient_mode":
                problem = refusalOf(dispatch("ambient.mode",
                        new KioskCommandDispatcher.CommandArgs(-1, null, null, step.argument)));
                break;
            case "mqtt_publish": {
                int space = step.argument.indexOf(' ');
                MqttController mqtt = mqttController;
                if (mqtt == null || !mqtt.publishAlert(step.argument.substring(0, space),
                        step.argument.substring(space + 1))) {
                    problem = "MQTT is not connected";
                }
                break;
            }
            case "call_url": {
                String address = step.argument;
                new Thread(() -> callAddress(rule.name, address), "MuralisRuleCall").start();
                break;
            }
            case "alert":
                if (!FleetServer.proStatus(this).pro) {
                    problem = "alerts are Muralis Pro";
                } else if (!KioskConfig.alertsOf(this).anyChannel()) {
                    problem = "no alert channel is set in All panels, Alerts";
                } else {
                    deliverAlerts(java.util.Collections.singletonList(new FleetAlerts.Alert(
                            FleetAlerts.AUTOMATION, KioskConfig.deviceIdOf(this),
                            fleetPanelName(), true, step.argument)));
                }
                break;
            default: problem = "no action is called " + step.action;
        }
        if (problem != null) {
            Log.w(TAG, "Automation \"" + rule.name + "\" not done: " + problem);
        }
    }

    private void onCameraMotion() {
        if (KioskConfig.sensorOptionOn(this, "camera_mqtt", false)) {
            publishPictureSoon();
        }
        publishStateSoon();
    }

    private void publishPictureSoon() {
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            MqttController mqtt = mqttController;
            PanelCamera lens = camera;
            if (mqtt != null && lens != null) {
                mqtt.publishPicture(lens.snapshot());
            }
        }, 400);
    }

    @Override
    public String setAutomationEnabled(String id, boolean enabled) {
        synchronized (Automations.STORE) {
            java.util.List<Automations.Rule> rules = KioskConfig.automationsOf(this);
            Automations.Rule rule = Automations.find(rules, id);
            if (rule == null) {
                return "no automation is called " + id;
            }
            rule.enabled = enabled;
            KioskConfig.storeAutomations(this, rules);
            automations.rules(rules);
        }
        publishStateSoon();
        return null;
    }

    @Override
    public String setCameraMotion(boolean enabled) {
        if (sensors == null || !sensors.available(Sensors.CAMERA)) {
            return "this device has no camera";
        }
        KioskConfig.edit(this).sensorOption("camera_motion", Boolean.toString(enabled)).apply();
        publishStateSoon();
        return null;
    }

    private static final long SLEEP_TEST_MS = 20_000;
    private static final long SLEEP_TEST_ASK_MS = 3_000;
    /**
     * A sensor answers a registration with a fresh sample, which can differ a little with nobody
     * touching it.
     */
    private static final long SLEEP_TEST_SETTLE_MS = 1_500;
    private volatile boolean sleepTestRunning;
    private final Handler sleepTestHandler = new Handler(Looper.getMainLooper());

    private void endSleepTestEarly() {
        if (!sleepTestRunning) {
            return;
        }
        sleepTestRunning = false;
        sleepTestHandler.removeCallbacksAndMessages(null);
        Log.i(TAG, "Test while asleep ended early: the panel woke");
        sendUiCommand("sensors.redraw", -1, null);
    }

    /** Some devices stop every sensor while the display sleeps. */
    @Override
    public String sleepTest(String sensorId) {
        Sensors hub = sensors;
        Sensors.Def def = Sensors.byId(sensorId == null ? "" : sensorId);
        if (hub == null || def == null) {
            return "no sensor is called " + sensorId;
        }
        if (!hub.available(def)) {
            return "not on this device: " + def.name;
        }
        if (def.androidType == 0) {
            return "only the panel's own sensors can be tested";
        }
        if (!hub.on(def)) {
            return def.name + " is off";
        }
        if (chooseDisplayOff(this).method != DisplayOffPolicy.Method.SLEEP) {
            return "this panel darkens with the black film, which keeps the sensors awake";
        }
        if (sleepTestRunning) {
            return "a test is already running";
        }
        sleepTestRunning = true;
        final long start = SystemClock.elapsedRealtime();
        displayVisualOff();
        if (!DisplayOffPolicy.SLEEP.equals(lastDisplayOffMethod)) {
            sleepTestRunning = false;
            return "the display did not go off";
        }
        // Registered again, because some sensors only sample on registration.
        final float[][] baseline = {hub.lastValues(def.id)};
        final long[] baselineAt = {start + SLEEP_TEST_SETTLE_MS};
        sleepTestHandler.postDelayed(() -> {
            if (sleepTestRunning) {
                hub.reRegister(def);
            }
        }, SLEEP_TEST_ASK_MS);
        sleepTestHandler.postDelayed(() -> {
            if (sleepTestRunning) {
                float[] settled = hub.lastValues(def.id);
                if (settled != null) {
                    baseline[0] = settled;
                }
                baselineAt[0] = SystemClock.elapsedRealtime();
            }
        }, SLEEP_TEST_ASK_MS + SLEEP_TEST_SETTLE_MS);
        Runnable sleepTestVerdict = () -> {
            if (!sleepTestRunning) {
                return;
            }
            boolean reported = hub.lastEventAt(def.id) > baselineAt[0]
                    && hub.readingMovedSince(def, baseline[0]);
            KioskConfig.edit(this).sensorOption(def.id + "_asleep",
                    reported ? "reports" : "silent").apply();
            float[] last = hub.lastValues(def.id);
            long lastAt = hub.lastEventAt(def.id);
            Log.i(TAG, def.name + (reported ? " reported" : " was silent")
                    + " while the panel slept (reading " + firstOf(baseline[0]) + " at +"
                    + (baselineAt[0] - start) + " ms, last " + firstOf(last) + " at +"
                    + (lastAt - start) + " ms)");
            sleepTestRunning = false;
            displayWake();
            publishSensorBlock();
            publishStateSoon();
            sendUiCommand("sensors.redraw", -1, null);
        };
        sleepTestHandler.postDelayed(sleepTestVerdict, SLEEP_TEST_MS);
        return null;
    }

    private static String firstOf(float[] values) {
        return values == null || values.length == 0 ? "none" : Float.toString(values[0]);
    }

    @Override
    public String calibrateBeacons(String step, String beacon) {
        return calibrateBeacons(step, beacon, 0, null);
    }

    String calibrateBeacons(String step, String beacon, long sinceMs, Beacons.Outcome outcome) {
        Sensors hub = sensors;
        Beacons ears = beacons;
        if (hub == null || ears == null || !hub.available(Sensors.BLUETOOTH)) {
            return "not on this device: " + Sensors.BLUETOOTH.name;
        }
        if (!hub.on(Sensors.BLUETOOTH)) {
            return Sensors.BLUETOOTH.name + " is off";
        }
        String problem = ears.calibrate(step, beacon, sinceMs, outcome);
        if (problem == null) {
            publishSensorBlock();
            publishStateSoon();
        }
        return problem;
    }

    @Override
    public String calibrateMicrophone(String step) {
        Sensors hub = sensors;
        Microphone ears = microphone;
        if (hub == null || ears == null || !hub.available(Sensors.MICROPHONE)) {
            return "this device has no microphone";
        }
        if (!hub.on(Sensors.MICROPHONE) || !ears.running()) {
            return "the microphone is off";
        }
        String problem = ears.calibrate(step);
        if (problem == null) {
            publishSensorBlock();
            publishStateSoon();
        }
        return problem;
    }

    private static final long SENSOR_EDGE_DELAY_MS = 100L;

    private void sensorEdge() {
        Handler handler = telemetryHandler;
        if (handler == null) {
            return;
        }
        handler.removeCallbacks(sensorEdgeTask);
        handler.postDelayed(sensorEdgeTask, SENSOR_EDGE_DELAY_MS);
    }

    private static final long SENSOR_READING_EVERY_MS = Sensors.SHOWN_EVERY_MS;
    private volatile boolean sensorReadingPending;

    private void sensorReading() {
        Handler handler = telemetryHandler;
        if (handler == null || sensorReadingPending || !KioskRuntimeState.operatorOnScreen()) {
            return;
        }
        sensorReadingPending = true;
        handler.postDelayed(() -> {
            sensorReadingPending = false;
            publishSensorBlock();
            sendUiCommand("sensors.readings", -1, null);
        }, SENSOR_READING_EVERY_MS);
    }

    private final Runnable sensorEdgeTask = () -> {
        publishSensorBlock();
        sendUiCommand("sensors.readings", -1, null);
        publishStateSoon();
    };

    @Override
    public String calibrateProximity(String step) {
        Sensors hub = sensors;
        if (hub == null || !hub.available(Sensors.PROXIMITY)) {
            return "this device has no proximity sensor";
        }
        if (!hub.on(Sensors.PROXIMITY)) {
            return "the proximity sensor is off";
        }
        String problem = hub.calibrateProximity(step);
        if (problem == null) {
            publishStateSoon();
        }
        return problem;
    }

    @Override
    public String cameraSnapshot() {
        PanelCamera lens = camera;
        MqttController mqtt = mqttController;
        if (lens == null || !lens.open()) {
            return "the camera is off";
        }
        if (!KioskConfig.sensorOptionOn(this, "camera_mqtt", false)) {
            // The privacy policy promises that a picture goes to the broker only with this switched
            // on.
            return "pictures to MQTT are off";
        }
        if (lens.snapshot() == null) {
            return "the camera has not delivered a picture yet";
        }
        if (mqtt == null) {
            return "MQTT is not configured";
        }
        String problem = mqtt.publishProblem();
        if (problem != null) {
            return problem;
        }
        mqtt.publishPicture(lens.snapshot());
        return null;
    }

    @Override
    public String screenshot() {
        Screenshot shot = captureScreen();
        if (shot.problem != null) {
            return shot.problem;
        }
        MqttController mqtt = mqttController;
        if (mqtt != null) {
            byte[] jpeg = forBroker(shot.png);
            if (jpeg == null) {
                return "The panel could not encode the screen for the broker";
            }
            mqtt.publishScreenshot(jpeg);
        }
        return null;
    }

    @Override
    public String identify() {
        if (!KioskRuntimeState.activityInFront() && !AppLock.appUp) {
            return SCREEN_NOT_SHOWING;
        }
        sendUiCommand("panel.identify", -1, null);
        return null;
    }

    @Override
    public String openSettings() {
        wakeDisplay();
        if (KioskRuntimeState.activityInFront() || AppLock.appUp) {
            sendUiCommand("panel.settings", -1, null);
            return null;
        }
        return bringForward("panel.settings") ? null : "Muralis could not come to the front";
    }

    @Override
    public String leaveForHomeScreen() {
        if (!KioskRuntimeState.activityInFront() && !AppLock.appUp) {
            return SCREEN_NOT_SHOWING;
        }
        wakeDisplay();
        sendUiCommand("panel.home_screen", -1, null);
        return null;
    }

    private static final int BROKER_PICTURE_SIDE = 1280;

    /**
     * Scaled down, because Mosquitto since 2.1 drops the connection of a client whose packet
     * exceeds 2,000,000 bytes, which a full PNG can.
     */
    static byte[] forBroker(byte[] png) {
        try {
            android.graphics.Bitmap full =
                    android.graphics.BitmapFactory.decodeByteArray(png, 0, png.length);
            if (full == null) {
                return null;
            }
            int longSide = Math.max(full.getWidth(), full.getHeight());
            android.graphics.Bitmap sized = full;
            if (longSide > BROKER_PICTURE_SIDE) {
                float scale = BROKER_PICTURE_SIDE / (float) longSide;
                sized = android.graphics.Bitmap.createScaledBitmap(full,
                        Math.max(1, Math.round(full.getWidth() * scale)),
                        Math.max(1, Math.round(full.getHeight() * scale)), true);
            }
            java.io.ByteArrayOutputStream jpeg = new java.io.ByteArrayOutputStream();
            sized.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, jpeg);
            if (sized != full) {
                sized.recycle();
            }
            full.recycle();
            return jpeg.toByteArray();
        } catch (RuntimeException | OutOfMemoryError failed) {
            Log.w(TAG, "Screenshot for the broker failed", failed);
            return null;
        }
    }

    static final class Screenshot {
        final byte[] png;
        final String problem;

        private Screenshot(byte[] png, String problem) {
            this.png = png;
            this.problem = problem;
        }

        static Screenshot of(byte[] png) {
            return new Screenshot(png, null);
        }

        static Screenshot refused(String problem) {
            return new Screenshot(null, problem);
        }
    }

    static final String SCREEN_NOT_SHOWING = "Muralis is not on the panel's screen";
    static final String DISPLAY_OFF = "Display off";
    private static final long SCREENSHOT_TIMEOUT_MS = 5_000L;
    private final Object screenshotLock = new Object();
    private java.util.concurrent.CompletableFuture<byte[]> screenshotInFlight;

    Screenshot captureScreen() {
        if (!isInteractive()) {
            return Screenshot.refused(DISPLAY_OFF);
        }
        if (!KioskRuntimeState.activityInFront()) {
            return Screenshot.refused(SCREEN_NOT_SHOWING);
        }
        java.util.concurrent.CompletableFuture<byte[]> capture;
        synchronized (screenshotLock) {
            if (screenshotInFlight == null || screenshotInFlight.isDone()) {
                screenshotInFlight = new java.util.concurrent.CompletableFuture<>();
                KioskRuntimeState.publishScreenshotRequest(screenshotInFlight);
                sendUiCommand("panel.screenshot", -1, null);
            }
            capture = screenshotInFlight;
        }
        try {
            return Screenshot.of(capture.get(SCREENSHOT_TIMEOUT_MS,
                    java.util.concurrent.TimeUnit.MILLISECONDS));
        } catch (java.util.concurrent.ExecutionException refused) {
            Throwable cause = refused.getCause();
            return Screenshot.refused(cause == null || cause.getMessage() == null
                    ? SCREEN_NOT_SHOWING : cause.getMessage());
        } catch (java.util.concurrent.TimeoutException late) {
            KioskRuntimeState.takeScreenshotRequest();
            capture.completeExceptionally(new IllegalStateException(SCREEN_NOT_SHOWING));
            return Screenshot.refused(SCREEN_NOT_SHOWING);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return Screenshot.refused(SCREEN_NOT_SHOWING);
        }
    }

    String diagnosticsFileName() {
        String stamp = new java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.ROOT)
                .format(new java.util.Date());
        return "muralis-diagnostics-" + KioskConfig.deviceIdOf(this) + "-" + stamp + ".txt";
    }

    String diagnosticsText() {
        StringBuilder text = new StringBuilder();
        text.append("Muralis diagnostics\n");
        text.append("Taken: ").append(new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z",
                java.util.Locale.ROOT).format(new java.util.Date())).append('\n');
        text.append("Panel: ").append(KioskConfig.deviceIdOf(this)).append("\n\n");

        text.append("APP\n");
        text.append("Version: ").append(BuildConfig.VERSION_NAME).append(" (")
                .append(BuildConfig.VERSION_CODE).append(")\n");
        text.append("Build: ").append(BuildConfig.BUILD_TYPE).append("\n\n");

        text.append("DEVICE\n");
        text.append("Make: ").append(android.os.Build.MANUFACTURER).append('\n');
        text.append("Model: ").append(android.os.Build.MODEL).append('\n');
        text.append("Android: ").append(android.os.Build.VERSION.RELEASE).append(" (API ")
                .append(android.os.Build.VERSION.SDK_INT).append(")\n");
        text.append("WebView: ").append(webViewProvider()).append('\n');
        boolean owner = isDeviceOwner();
        text.append("Device owner: ").append(owner ? "yes" : "no").append('\n');
        android.app.ActivityManager activity = getSystemService(android.app.ActivityManager.class);
        boolean lockTask = activity != null && activity.getLockTaskModeState()
                != android.app.ActivityManager.LOCK_TASK_MODE_NONE;
        text.append("Lock task: ").append(lockTask ? "yes" : "no").append('\n');
        text.append("Window: ").append(owner ? "full screen, device owner"
                : android.os.Build.VERSION.SDK_INT >= 35 ? "edge to edge under transparent bars"
                : "ordinary install with system bars").append("\n\n");

        text.append("PERMISSIONS\n");
        try {
            android.content.pm.PackageInfo info = getPackageManager().getPackageInfo(
                    getPackageName(), android.content.pm.PackageManager.GET_PERMISSIONS);
            String[] names = info.requestedPermissions == null ? new String[0]
                    : info.requestedPermissions;
            int[] flags = info.requestedPermissionsFlags == null ? new int[0]
                    : info.requestedPermissionsFlags;
            for (int index = 0; index < names.length; index++) {
                boolean granted = index < flags.length && (flags[index]
                        & android.content.pm.PackageInfo.REQUESTED_PERMISSION_GRANTED) != 0;
                text.append(names[index]).append(": ").append(granted ? "granted" : "not granted")
                        .append('\n');
            }
        } catch (android.content.pm.PackageManager.NameNotFoundException | RuntimeException gone) {
            text.append("(could not be read: ").append(gone.getMessage()).append(")\n");
        }
        text.append('\n');

        text.append("COUNTERS\n");
        text.append("Renderer deaths: ").append(KioskRuntimeState.rendererDeaths())
                .append(ago(KioskRuntimeState.lastRendererDeathAgoMs())).append('\n');
        text.append("Recycles: ").append(KioskRuntimeState.recycles())
                .append(ago(KioskRuntimeState.lastRecycleAgoMs()));
        if (!KioskRuntimeState.lastRecycleReason().isEmpty()) {
            text.append(", ").append(KioskRuntimeState.lastRecycleReason());
        }
        text.append('\n');
        text.append("Web admin lockouts: ").append(KioskRuntimeState.authLockouts())
                .append(ago(KioskRuntimeState.lastAuthLockoutAgoMs()));
        if (!KioskRuntimeState.lastAuthLockoutHost().isEmpty()) {
            text.append(", ").append(KioskRuntimeState.lastAuthLockoutHost());
        }
        text.append('\n');
        text.append("Last page loaded: ").append(AppLog.withoutSecrets(KioskRuntimeState.lastPageUrl()))
                .append(ago(KioskRuntimeState.lastPageFinishedAgoMs())).append('\n');
        text.append("Last page error: ").append(AppLog.secretsCut(KioskRuntimeState.lastPageError()))
                .append(ago(KioskRuntimeState.lastPageErrorAgoMs())).append("\n\n");

        text.append("STATUS\n");
        // The file is meant for a support mail: an open join code or a webhook address is a key in
        // itself, and an address can carry a sign-in.
        org.json.JSONObject status = statsJson();
        org.json.JSONObject applied = status.optJSONObject("config");
        if (applied != null) {
            applied.remove("fleet_join");
            applied.remove("alert_webhook_url");
            // On ntfy.sh without a token the topic's name is the only key.
            applied.remove("alert_ntfy_url");
        }
        String shown;
        try {
            shown = status.toString(2);
        } catch (org.json.JSONException impossible) {
            shown = status.toString();
        }
        text.append(AppLog.secretsCut(shown.replace("\\/", "/")));
        text.append("\n\n");

        text.append("LOG (last ").append(AppLog.LINES).append(" lines of the app's own)\n");
        text.append(AppLog.text(AppLog.tail(AppLog.LINES, 'V', true)));
        return text.toString();
    }

    private static String ago(long agoMs) {
        if (agoMs < 0) {
            return "";
        }
        long minutes = agoMs / 60_000L;
        return minutes < 1 ? " (" + (agoMs / 1000L) + " s ago)"
                : minutes < 120 ? " (" + minutes + " min ago)"
                : " (" + (minutes / 60) + " h ago)";
    }

    private static String webViewProvider() {
        try {
            android.content.pm.PackageInfo provider =
                    android.webkit.WebView.getCurrentWebViewPackage();
            return provider == null ? "unknown" : provider.packageName + " " + provider.versionName;
        } catch (RuntimeException unavailable) {
            return "unknown";
        }
    }

    PanelCamera camera() {
        return camera;
    }

    Beacons beacons() {
        return beacons;
    }

    private static volatile KioskService live;

    static KioskService liveService() {
        return live;
    }

    static IntegrationRunner integrationsOf() {
        KioskService service = live;
        return service == null ? null : service.integrations;
    }

    static Beacons beaconsOf(Context context) {
        KioskService service = live;
        return service == null ? null : service.beacons;
    }

    static void reloadAdminCertificate() {
        KioskService service = live;
        HttpAdminServer server = service == null ? null : service.httpAdminServer;
        if (server != null) {
            new Thread(server::reloadCertificate, "MuralisCertificate").start();
        }
    }
    private android.media.MediaPlayer player;
    private android.speech.tts.TextToSpeech speech;
    private boolean speechReady;

    @Override
    public String setSensorEnabled(String id, boolean enabled) {
        String problem = sensorSwitchProblem(id, enabled);
        if (problem != null) {
            return problem;
        }
        KioskConfig.edit(this).sensorEnabled(id, enabled).apply();
        refreshSensors();
        publishStateSoon();
        return null;
    }

    String sensorSwitchProblem(String id, boolean enabled) {
        Sensors.Def def = Sensors.byId(id);
        if (def == null) {
            return "no sensor is called " + id;
        }
        Sensors hub = sensors;
        if (hub == null || !hub.available(def)) {
            return "not on this device: " + def.name;
        }
        if (enabled && !hub.permitted(def)) {
            return "allow " + def.name + " on the panel first";
        }
        return null;
    }

    static void refreshSensorsSoon(Context context) {
        Intent intent = new Intent(context, KioskService.class);
        intent.setAction(ACTION_REFRESH_SENSORS);
        context.startService(intent);
    }

    static final String ACTION_REFRESH_SENSORS = "org.spazio17.muralis.REFRESH_SENSORS";

    static final String ACTION_REFRESH_INTEGRATIONS = "org.spazio17.muralis.REFRESH_INTEGRATIONS";
    static final String EXTRA_INTEGRATION_RENEWED = "renewed";

    static void refreshIntegrationsSoon(Context context, String renewedInstance) {
        Intent intent = new Intent(context, KioskService.class);
        intent.setAction(ACTION_REFRESH_INTEGRATIONS);
        if (renewedInstance != null) {
            intent.putExtra(EXTRA_INTEGRATION_RENEWED, renewedInstance);
        }
        context.startService(intent);
    }

    private void publishSensorBlock() {
        Sensors hub = sensors;
        KioskRuntimeState.publishSensors(hub == null ? new org.json.JSONObject() : hub.snapshot());
        KioskRuntimeState.publishAutomations(Automations.statusJson(
                automations == null ? Automations.defaults() : automations.rules()));
    }

    /**
     * On the telemetry thread only, so two callers never run it side by side; inline before that
     * thread exists.
     */
    void refreshSensors() {
        Handler worker = telemetryHandler;
        if (worker != null && Looper.myLooper() != worker.getLooper()) {
            worker.post(this::refreshSensorsNow);
            return;
        }
        refreshSensorsNow();
    }

    private void refreshSensorsNow() {
        Sensors hub = sensors;
        if (hub == null) {
            return;
        }
        hub.refresh();
        boolean cameraOn = hub.available(Sensors.CAMERA) && hub.on(Sensors.CAMERA);
        boolean pictures = cameraOn && KioskConfig.sensorOptionOn(this, "camera_mqtt", false);
        MqttController mqtt = mqttController;
        if (picturesToBroker && !pictures && mqtt != null) {
            mqtt.clearPicture();
        }
        picturesToBroker = pictures;
        if (beacons != null) {
            beacons.refresh(hub.available(Sensors.BLUETOOTH) && hub.on(Sensors.BLUETOOTH));
        }
        if (microphone != null) {
            if (hub.available(Sensors.MICROPHONE) && hub.on(Sensors.MICROPHONE)) {
                microphone.start();
            } else {
                microphone.stop();
            }
        }
        if (camera != null) {
            camera.refresh(cameraOn);
        }
        refreshForegroundTypes();
        boolean nfcOn = hub.available(Sensors.NFC) && hub.on(Sensors.NFC);
        if (nfcApplied == null || nfcApplied != nfcOn) {
            nfcApplied = nfcOn;
            sendUiCommand("sensors.nfc", -1, null);
        }
        publishSensorBlock();
    }

    private Boolean nfcApplied;

    private int foregroundTypesNow;
    private boolean foregroundTypesRefused;

    private static int baseForegroundType() {
        return android.os.Build.VERSION.SDK_INT >= 34
                ? android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE : 0;
    }

    /**
     * From Android 11 a stopped activity may use the camera or the microphone only through a
     * foreground service of that type. Android refuses the types to an app in the background.
     */
    private void refreshForegroundTypes() {
        if (android.os.Build.VERSION.SDK_INT < 29) {
            return;
        }
        Sensors hub = sensors;
        int wanted = baseForegroundType();
        if (hub != null && hub.available(Sensors.CAMERA) && hub.on(Sensors.CAMERA)) {
            wanted |= android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA;
        }
        if (hub != null && hub.available(Sensors.MICROPHONE) && hub.on(Sensors.MICROPHONE)) {
            wanted |= android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
        }
        if (hub != null && hub.available(Sensors.BLUETOOTH) && hub.on(Sensors.BLUETOOTH)) {
            // The Bluetooth scan counts as location use: with this type held, "while using the app"
            // is enough for the scan to run with the display off.
            wanted |= android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION;
        }
        if (wanted == foregroundTypesNow) {
            return;
        }
        try {
            startForeground(NOTIFICATION_ID, buildNotification(wanted), wanted);
            foregroundTypesNow = wanted;
            foregroundTypesRefused = false;
            Log.i(TAG, "Foreground service types: " + wanted);
        } catch (SecurityException | IllegalArgumentException | IllegalStateException refused) {
            if (!foregroundTypesRefused) {
                foregroundTypesRefused = true;
                Log.w(TAG, "Foreground service types " + wanted + " refused for now: "
                        + refused.getMessage());
            }
        }
    }

    static void foregroundTypesSoon(Context context) {
        KioskService service = live;
        if (service != null) {
            service.foregroundTypesRefused = false;
            service.foregroundTypesNow = -1;
            new Handler(Looper.getMainLooper()).post(service::refreshForegroundTypes);
        }
    }

    private boolean picturesToBroker;

    @Override
    public void setMediaVolume(int percent) {
        android.media.AudioManager audio = getSystemService(android.media.AudioManager.class);
        if (audio == null) {
            return;
        }
        int max = audio.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC);
        audio.setStreamVolume(android.media.AudioManager.STREAM_MUSIC,
                Math.round(max * percent / 100f), 0);
        publishStateSoon();
    }

    @Override
    public synchronized String playAudio(String url) {
        stopAudio();
        if (url == null) {
            return null;
        }
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            return "url must start with http:// or https://";
        }
        NetworkSpeaker speaker = networkSpeaker;
        if (speaker != null) {
            speaker.stopPlayback();
        }
        try {
            android.media.MediaPlayer next = new android.media.MediaPlayer();
            next.setAudioAttributes(new android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build());
            next.setDataSource(url);
            next.setOnPreparedListener(android.media.MediaPlayer::start);
            next.setOnCompletionListener(done -> stopAudio());
            next.setOnErrorListener((failed, what, extra) -> {
                Log.w(TAG, "Audio failed (" + what + "/" + extra + "): "
                        + AppLog.withoutSecrets(url));
                stopAudio();
                return true;
            });
            next.prepareAsync();
            player = next;
            return null;
        } catch (java.io.IOException | RuntimeException unplayable) {
            Log.w(TAG, "Audio refused: " + AppLog.withoutSecrets(url), unplayable);
            return "the panel cannot play that address";
        }
    }

    private synchronized void stopAudio() {
        if (player != null) {
            try {
                player.stop();
            } catch (IllegalStateException notStarted) {
            }
            player.release();
            player = null;
        }
    }

    @Override
    public synchronized String say(String text) {
        if (text.length() > android.speech.tts.TextToSpeech.getMaxSpeechInputLength()) {
            return "the sentence is longer than the speech engine takes ("
                    + android.speech.tts.TextToSpeech.getMaxSpeechInputLength() + " characters)";
        }
        if (speech == null) {
            if (speechStarting != null) {
                return "the text-to-speech engine is not ready";
            }
            final android.speech.tts.TextToSpeech[] engine = new android.speech.tts.TextToSpeech[1];
            final boolean[] failedAtOnce = {false};
            engine[0] = new android.speech.tts.TextToSpeech(this, status -> {
                synchronized (KioskService.this) {
                    // Where no engine exists Android calls this inside the constructor, before
                    // engine[0] is set.
                    if (engine[0] == null) {
                        failedAtOnce[0] = true;
                        return;
                    }
                    if (speechStarting != engine[0]) {
                        return;
                    }
                    speechStarting = null;
                    if (status == android.speech.tts.TextToSpeech.SUCCESS) {
                        speech = engine[0];
                        speechReady = true;
                        speech.setOnUtteranceProgressListener(speechEnds);
                        speakNow(text);
                    } else {
                        Log.w(TAG, "No text-to-speech engine answered");
                        engine[0].shutdown();
                    }
                }
            });
            if (failedAtOnce[0]) {
                Log.w(TAG, "No text-to-speech engine on this device");
                engine[0].shutdown();
                return "this device has no text-to-speech engine";
            }
            speechStarting = engine[0];
            final android.speech.tts.TextToSpeech asked = engine[0];
            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                synchronized (KioskService.this) {
                    if (speechStarting == asked) {
                        Log.w(TAG, "The text-to-speech engine did not answer");
                        asked.shutdown();
                        speechStarting = null;
                    }
                }
            }, SPEECH_START_MS);
            return null;
        }
        if (!speechReady) {
            return "the text-to-speech engine is not ready";
        }
        speakNow(text);
        return null;
    }

    private int sentences;
    private String resumeAfter;

    /** Caller holds this service's lock. */
    private void speakNow(String text) {
        NetworkSpeaker speaker = networkSpeaker;
        String id = "muralis-say-" + (++sentences);
        resumeAfter = speaker != null && speaker.pauseForSpeech() ? id : null;
        speech.speak(text, android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, id);
    }

    private final android.speech.tts.UtteranceProgressListener speechEnds =
            new android.speech.tts.UtteranceProgressListener() {
                @Override
                public void onStart(String id) {
                }

                @Override
                public void onDone(String id) {
                    ended(id);
                }

                @Override
                public void onError(String id) {
                    ended(id);
                }

                @Override
                public void onStop(String id, boolean interrupted) {
                    ended(id);
                }

                private void ended(String id) {
                    NetworkSpeaker speaker;
                    synchronized (KioskService.this) {
                        if (id == null || !id.equals(resumeAfter)) {
                            return;
                        }
                        resumeAfter = null;
                        speaker = networkSpeaker;
                    }
                    if (speaker != null) {
                        speaker.resumeAfterSpeech();
                    }
                }
            };

    private static final long SPEECH_START_MS = 10_000;

    private android.speech.tts.TextToSpeech speechStarting;

    synchronized String speakerAction(String action, String value) {
        if ("switch".equals(action)) {
            if (!FleetServer.profileSource("speaker").isEmpty()) {
                return "the network speaker follows the fleet's shared setting; change the setting there";
            }
            return setNetworkSpeaker(this, "on".equals(value));
        }
        if (!"stop".equals(action) && !KioskConfig.load(this).networkSpeaker) {
            return "the network speaker is off";
        }
        switch (action) {
            case "say":
                return value == null || value.trim().isEmpty() ? "the sentence is empty"
                        : say(value.trim());
            case "play":
                return value == null || value.trim().isEmpty() ? "the address is empty"
                        : playAudio(value.trim());
            case "stop": {
                stopAudio();
                NetworkSpeaker speaker = networkSpeaker;
                if (speaker != null) {
                    speaker.stopPlayback();
                }
                if (speech != null) {
                    speech.stop();
                }
                return null;
            }
            case "volume": {
                String digits = value == null ? "" : value.trim();
                if (!digits.matches("\\d{1,3}") || Integer.parseInt(digits) > 100) {
                    return "the volume must be 0 to 100";
                }
                setMediaVolume(Integer.parseInt(digits));
                return null;
            }
            default:
                return "no such speaker action: " + action;
        }
    }

    synchronized org.json.JSONObject speakerState() {
        org.json.JSONObject state = new org.json.JSONObject();
        try {
            state.put("on", KioskConfig.load(this).networkSpeaker);
            boolean playing;
            try {
                playing = player != null && player.isPlaying();
            } catch (IllegalStateException notReady) {
                playing = false;
            }
            NetworkSpeaker speaker = networkSpeaker;
            playing |= speaker != null && speaker.playing();
            playing |= speech != null && speech.isSpeaking();
            state.put("playing", playing);
            android.media.AudioManager audio = getSystemService(android.media.AudioManager.class);
            int volume = -1;
            if (audio != null) {
                int max = audio.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC);
                volume = max <= 0 ? -1 : Math.round(100f
                        * audio.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) / max);
            }
            state.put("volume", volume);
        } catch (org.json.JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
        return state;
    }

    private synchronized void stopSpeech() {
        if (speech != null) {
            speech.shutdown();
            speech = null;
        }
        if (speechStarting != null) {
            speechStarting.shutdown();
            speechStarting = null;
        }
        speechReady = false;
    }

    @Override
    public void setScreensaverSetting(KioskCommandDispatcher.ScreensaverSetting setting,
            String value) {
        KioskConfig.Editor editor = KioskConfig.edit(this);
        switch (setting) {
            case MODE:
                editor.screensaverMode(value);
                break;
            case START_AFTER_SECONDS:
                editor.screensaverIdleSeconds(Integer.parseInt(value));
                break;
            case OFF_SECONDS:
                editor.screensaverOffSeconds(Integer.parseInt(value));
                break;
            case PICTURE_SECONDS:
                editor.screensaverPictureSeconds(Integer.parseInt(value));
                break;
            case DIM_PERCENT:
                editor.screensaverDimPercent(Integer.parseInt(value));
                break;
            case URL:
                editor.screensaverUrl(value);
                break;
            case TRANSITION:
                editor.screensaverTransition(value);
                break;
            case PICTURE_FIT:
                editor.screensaverPictureFit(value);
                break;
            case CREDIT_CORNER:
                editor.screensaverCreditCorner(value);
                break;
            case ON_WAKE:
                editor.screensaverOnWake(value);
                break;
            case SHUFFLE:
                editor.screensaverShuffle(Boolean.parseBoolean(value));
                break;
            case ONE_PER_START:
                editor.screensaverOnePerCycle(Boolean.parseBoolean(value));
                break;
            case CREDIT:
            default:
                editor.screensaverCredit(Boolean.parseBoolean(value));
                break;
        }
        editor.apply();
        publishTelemetrySoon(this);
    }

    @Override
    public String publishTelemetry() {
        MqttController mqtt = mqttController;
        if (mqtt == null) {
            return "MQTT is not configured";
        }
        String problem = mqtt.publishProblem();
        if (problem != null) {
            return problem;
        }
        mqtt.publishState(telemetryJson());
        return null;
    }

    @Override
    public boolean reboot() {
        DevicePolicyManager policy = getSystemService(DevicePolicyManager.class);
        if (policy == null || !policy.isDeviceOwnerApp(getPackageName())) {
            Log.w(TAG, "Refusing system.reboot: not device owner");
            return false;
        }
        new Handler(Looper.getMainLooper()).postDelayed(this::performReboot,
                REMOTE_POWER_DELAY_MS);
        return true;
    }

    private void performReboot() {
        DevicePolicyManager policy = getSystemService(DevicePolicyManager.class);
        if (policy == null || !policy.isDeviceOwnerApp(getPackageName())) {
            Log.w(TAG, "Device-owner status lost before the reboot could be issued");
            return;
        }
        try {
            policy.reboot(KioskDeviceAdminReceiver.componentName(this));
        } catch (SecurityException | IllegalStateException refused) {
            Log.w(TAG, "Device-owner reboot refused", refused);
        }
    }

    static void settingsImported(Context context) {
        KioskService service = liveService();
        if (service == null) {
            return;
        }
        KioskConfig config = KioskConfig.load(service);
        if (config.wayOutReady() && !KioskRuntimeState.wizardOnScreen()) {
            service.sendUiCommand("dashboard.url", -1, config.dashboardUrl);
        }
        service.sendUiCommand("applock.changed", -1, null);
        service.sendUiCommand("browser.changed", -1, null);
        service.sendUiCommand("light.changed", -1, null);
        certificatesChanged(context);
    }

    static void appLockChanged() {
        KioskService service = liveService();
        if (service != null) {
            service.sendUiCommand("applock.changed", -1, null);
        }
    }

    private void sendUiCommand(String command, int brightnessPercent, String url) {
        sendUiCommand(command, brightnessPercent, url, null);
    }

    private void sendUiCommand(String command, String displayOffMethod) {
        sendUiCommand(command, -1, null, displayOffMethod);
    }

    private void sendUiCommand(String command, int brightnessPercent, String url,
            String displayOffMethod) {
        Intent intent = new Intent(KioskActions.UI_CONTROL)
                .setPackage(getPackageName())
                .putExtra(KioskActions.EXTRA_COMMAND, command);
        if (displayOffMethod != null) {
            intent.putExtra(KioskActions.EXTRA_DISPLAY_OFF_METHOD, displayOffMethod);
        }
        if (brightnessPercent >= 0) {
            intent.putExtra(KioskActions.EXTRA_BRIGHTNESS, brightnessPercent);
        }
        if (url != null) {
            intent.putExtra(KioskActions.EXTRA_URL, url);
        }
        sendBroadcast(intent, KioskActions.PERMISSION_UI_CONTROL);
    }

    /**
     * FLAG_TURN_SCREEN_ON on the window would turn the screen on at every relaunch, the nightly
     * restart included. SCREEN_BRIGHT_WAKE_LOCK is deprecated but works on every supported level.
     */
    @SuppressWarnings("deprecation")
    private void wakeDisplay() {
        PowerManager power = getSystemService(PowerManager.class);
        if (power == null) {
            Log.w(TAG, "No PowerManager; cannot wake the screen");
            return;
        }
        PowerManager.WakeLock screenOn = power.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "Muralis:wake");
        screenOn.acquire(WAKE_HANDOVER_MS);
    }
}
