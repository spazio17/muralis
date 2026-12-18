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
    /** How long after System.exit the alarm brings the activity back. */
    private static final long RESTART_RELAUNCH_DELAY_MS = 3_000L;
    /** How long display.wake's timed lock holds the screen before FLAG_KEEP_SCREEN_ON takes over. */
    private static final long WAKE_HANDOVER_MS = 10_000L;
    /** Long enough for the log line and a pending MQTT publish to leave before the process dies. */
    private static final long RESTART_EXIT_DELAY_MS = 750L;
    private static final int RESTART_REQUEST_CODE = 7_301;
    /** Fast enough that the on-screen overlay reads as live rather than as a stale placard. */
    private static final long STATS_SAMPLE_INTERVAL_MS = 2_000L;
    /**
     * How often the full state document is published, and it is fixed rather than configurable.
     *
     * <p>There used to be four presets (10/30/60/300s) with a button row on the tablet and a menu in
     * the web admin. Both are gone, for the reason the "Auto recycle" switch and the "Recycle time"
     * clock went: it is a control nobody can set from an informed position, and it had to be kept in
     * step across three surfaces to do nothing an operator wanted.
     *
     * <p>Sixty seconds rather than the thirty it replaced, because of what this timer is actually
     * for. Everything that behaves like an <em>event</em> already publishes the moment it happens:
     * battery level, charge state, low memory and thermal status through the change watch in
     * {@link #statsTask}, and every accepted command through {@link #dispatch}. What is left to the
     * periodic tick is the handful of readings that drift rather than jump, battery temperature,
     * available memory, available storage and network state, and a minute is ample for those on a
     * panel bolted to a wall. Liveness detection does not ride on this at all: that is
     * {@link MqttController#heartbeat} on its own 30-second cadence with {@code expire_after} on the
     * one entity that needs it, so lengthening this cannot make anything read unavailable.
     */
    private static final long TELEMETRY_INTERVAL_MS = 60_000L;
    /**
     * How long after an accepted command the panel republishes its state. Long enough for the
     * command's effect to be readable, short enough that a smart-home control does not visibly
     * spring back before the truth arrives.
     */
    private static final long STATE_ECHO_DELAY_MS = 400L;
    /**
     * Assumed full-scale value of {@code Settings.System.SCREEN_BRIGHTNESS}.
     *
     * <p>There is no public API for this. {@code PowerManager.BRIGHTNESS_ON} is 255 and would be the
     * natural constant to use, but it is not in the public SDK, so the number is stated here instead
     * of reached for through a hidden field. A device may legitimately use 1023 or 4095, which would
     * make the derived percentage wrong though still monotonic; that is why the raw value and this
     * assumption are both published in the stats, so a wrong reading can be diagnosed.
     */
    private static final int SYSTEM_BRIGHTNESS_SCALE = 255;
    /**
     * Whether a window brightness override is in force, and at what percentage, or -1 for none.
     * Written by {@code KioskActivity.setWindowBrightness}; see the note there on why this is separate
     * from the stored "last chosen level".
     */
    static final String APPLIED_BRIGHTNESS_KEY = "applied_brightness_percent";
    /** Where the kernel describes what feeds the device; see {@link PowerSupply}. */
    static final java.io.File POWER_SUPPLY_CLASS = new java.io.File("/sys/class/power_supply");

    /** When {@link #onCreate} ran, on the monotonic clock, for {@link RelaunchPolicy#SETTLE_MS}. */
    private long createdAtMs;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private HandlerThread telemetryThread;
    private Handler telemetryHandler;
    private TelemetryCollector telemetryCollector;
    /**
     * Volatile for the same hazard MqttController.client documents: written on the main thread
     * (startControllersNow/restartControllers), read from the MuralisTelemetry thread and from
     * Paho's callback thread. The readers already copy to a local and null-check; without
     * volatile that copy had no visibility guarantee.
     */
    private volatile MqttController mqttController;
    private volatile HttpAdminServer httpAdminServer;

    /** The web admin while it runs, for a request relayed by another panel; null when off. */
    HttpAdminServer webAdmin() {
        return httpAdminServer;
    }
    /** The member endpoint; null until the fleet key can be read. */
    private volatile FleetServer fleetServer;
    /** The DLNA speaker while it is switched on and its port could be had; null otherwise. */
    private volatile NetworkSpeaker networkSpeaker;
    /** The ESPHome API server while switched on and its port could be had. */
    private volatile EspHomeServer espHome;
    /** What the ESPHome server was last started from; see {@link #restartEspHome}. */
    private String espHomeInputs;
    /** What the speaker was last started from; see {@link #restartNetworkSpeaker}. */
    private String speakerInputs;
    /** The panel's announcement on the local network while it stands, and what it announced. */
    private android.net.nsd.NsdManager.RegistrationListener announcement;
    private String announcedKey = "";
    /** Watches for the network coming back; see watchNetwork. */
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
    /**
     * The configuration each controller was last built from; see {@link #restartControllers}, which
     * compares against these so a save that changed neither leaves both running untouched.
     */
    private String mqttInputs;
    private String httpInputs;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private HardwareProperties hardwareProperties;
    /** When the last pressure-driven rebuild happened, on the monotonic clock. */
    private long lastRebuildAtMs;
    /**
     * The change-watch fields as of the last time state actually went out over MQTT, or null before
     * the first one. Compared against every two seconds; see {@link #statsTask}.
     */
    private TelemetryCollector.Watch lastPublishedWatch;

    /**
     * One sampler feeds three surfaces: the dashboard overlay, the HTTP stats page and MQTT
     * telemetry. Sampling per-surface would triple the procfs reads and let the numbers disagree.
     * Every sample is live and transient, nothing is accumulated or stored.
     */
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

            // Liveness for the smart home, on this 2-second sampler rather than on the telemetry
            // interval, because that interval is an operator preset that reaches five minutes and
            // nothing about detecting a dead panel should inherit it. See
            // MqttController.heartbeat, which is a no-op when there is no session, that silence
            // being exactly the signal.
            MqttController heartbeatClient = mqttController;
            if (heartbeatClient != null
                    && now - lastHeartbeatMs >= MqttController.HEARTBEAT_INTERVAL_MS) {
                lastHeartbeatMs = now;
                heartbeatClient.heartbeat();
            }

            // Battery, charging, low memory and thermal status are worth publishing the moment
            // they change rather than waiting for the periodic interval, which can now be set as
            // high as five minutes. Deliberately narrow: cpu/memory-available/Wi-Fi signal jitter on
            // nearly every sample and were excluded on purpose, since wiring them in here would
            // mean publishing every two seconds regardless of whatever interval was configured,
            // which defeats having one at all.
            if (telemetryCollector != null) {
                TelemetryCollector.Watch watch = telemetryCollector.readWatch();
                if (watch.differsFrom(lastPublishedWatch)) {
                    // Updated immediately, not when the publish actually lands: a value that keeps
                    // wobbling around its new level must not re-trigger this on every remaining
                    // 2-second tick before publishStateSoon's own debounce fires.
                    lastPublishedWatch = watch;
                    publishStateSoon();
                }
            }
            beatWhileDark();
            Sensors hub = sensors;
            if (hub != null) {
                // Refreshed on every tick, not only from a settings surface: every branch is a
                // no-op while the state matches, and it is what brings back a camera the
                // platform took, a scan that failed, or beacons switched on while the radio
                // was still off. Then the block the panel's rows read, with or without MQTT.
                refreshSensors();
                hub.poll();
            }
            // The announcement says whether a join code is open; refreshed when
            // that changes, a no-op otherwise.
            mainHandler.post(KioskService.this::refreshAnnouncement);
            telemetryHandler.postDelayed(this, STATS_SAMPLE_INTERVAL_MS);
        }
    };

    /** When {@link MqttController#heartbeat} last ran; see the sampler above. */
    private long lastHeartbeatMs;
    /** When the fleet's heartbeat last went out, and from which address; see telemetryTask. */
    private long lastFleetHeartbeatMs;
    private String lastFleetHeartbeatAddress = "";
    /** Whether the page was failing at the last heartbeat, so a change is told at once. */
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
            // The MQTT client is gated on the panel having a network; this sampler is not, and
            // deliberately so, because the overlay and /api/stats must work on a panel with no
            // network at all. So there may be nothing to publish to yet. Skipping a tick costs
            // nothing: the next tick carries a fresh snapshot anyway.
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
            // The same cadence also carries the one check that keeps a kiosk a kiosk. Cheap when
            // the dashboard is there, and a minute is the floor RelaunchPolicy wants anyway. The
            // first tick runs the instant the service is up; the policy's settling rule is what
            // stops it judging before the activity queued behind the service has been created.
            ensureDashboardOnScreen("periodic check");
            // The fleet's heartbeat: every few minutes, and at once when this panel's
            // address changed, which is also how a network that came back is noticed, or when
            // its page failed or loads again, so the All panels page says so within a minute.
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
            // The fleet's alerts, judged once a minute from the facts above.
            judgeFleetAlerts();
            telemetryHandler.postDelayed(this, TELEMETRY_INTERVAL_MS);
        }
    };

    /** The alerts' state, touched on the telemetry thread only; see FleetAlerts. */
    private final FleetAlerts fleetAlerts = new FleetAlerts();
    private static final int WEBHOOK_TIMEOUT_MS = 8_000;
    /** How many alerts this panel keeps for the Alerts tab's Lately, and hands its peers. */
    static final int RECENT_ALERTS = 10;
    /** The alerts this panel said lately, newest first, in memory; see {@link #recentAlerts}. */
    private static final java.util.ArrayDeque<org.json.JSONObject> RECENT =
            new java.util.ArrayDeque<>();

    /** An alert setting changed on a surface: the others follow by the next publish. */
    static void alertsChanged(Context context) {
        publishTelemetrySoon(context);
    }

    /**
     * Whether this panel raises alerts: in a fleet that has Pro, with the Alerts section shared
     * with it (by the whole fleet or one of its groups). Outside a fleet, unshared, or once Pro
     * lapsed, nothing is raised and what was in force is forgotten without a word.
     */
    private boolean alertsEnabled() {
        return !KioskConfig.fleetIdOf(this).isEmpty()
                && !FleetServer.profileSource("alerts").isEmpty()
                && FleetServer.proStatus(this).pro;
    }

    /** When the alerts were last judged, and since when this panel has listened without a gap. */
    private long lastAlertJudgeMs;
    private long alertsListeningSinceMs;

    /** This panel's own conditions and, when it is the one to say so, the peers offline. */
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
        // A gap of several rounds means this panel slept or stalled: it listens afresh from now,
        // and no peer counts as unheard for longer than that, so a panel back from sleep or
        // maintenance never says the whole fleet is offline in one go (2026-10-15).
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

    /**
     * An event of this panel, from the activity: a combination used, a PIN lockout on or off.
     * Judged on the telemetry thread, where the alerts' state lives.
     */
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

    /** The name the fleet knows this panel by, its id outside one. */
    private String fleetPanelName() {
        java.util.Map<String, Object> member = FleetDocument.memberByKey(
                KioskConfig.fleetDocumentOf(this), KioskRuntimeState.fleetKey());
        String id = KioskConfig.deviceIdOf(this);
        return member == null ? id : TinyJson.string(member, FleetDocument.NAME, id);
    }

    private void forgetFleetAlerts() {
        fleetAlerts.reset();
    }

    /**
     * Each alert to every channel set, on a thread of its own so a slow address never holds the
     * telemetry; what took it is kept for Lately. Nothing shows on this panel's screen.
     */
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

    /** Whether this panel's display is off now: asleep, or darkened by Display off. */
    static boolean displayIsOff(Context context) {
        PowerManager power = context.getSystemService(PowerManager.class);
        return KioskConfig.visualOffBootCount(context) >= 0
                || (power != null && !power.isInteractive());
    }

    /**
     * The alert to ntfy, the chat, the MQTT topic and the web address, each when set, one after
     * the other with a deadline and no retry: one line for each, what took the alert or what
     * answered instead.
     */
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

    /** "ntfy" when it took the alert, else what it answered or that it was not reached. */
    private static String answer(String where, int status) {
        return status >= 200 && status < 300 ? where : status < 0 ? where + " not reached"
                : where + " answered " + status;
    }

    /** One JSON POST with the alerts' deadline; the status, or -1 when not reached. */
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

    /** One alert said, kept for Lately: what, for which panel, when, and what took it. */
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

    /** The alerts this panel said lately, newest first, as its health hands them on. */
    static org.json.JSONArray recentAlerts() {
        synchronized (RECENT) {
            return new org.json.JSONArray(RECENT);
        }
    }

    /**
     * "Send a test alert" for the destinations {@code values} share (the Alerts form's scope),
     * from this panel: one sentence saying where it went. Run off the main thread.
     */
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
        // In Lately too, so the list shows what a test reached (QA, 2026-10-29).
        remember(test, told);
        // A destination that failed leads the line, which then opens with "Not" and reads as
        // the refusal it is, not as a success (review, 2026-10-29).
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

    /**
     * A rule's "Call an address": one GET with the alerts' deadline, the answer read
     * and dropped, no retry; what came back is logged.
     */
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

    /** Applies the settings a setup QR carried, if any are kept; they are kept only once. */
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

    /** Answering an invitation QR runs one knock at a time. */
    private volatile boolean knocking;

    /**
     * Every 15 seconds while an invitation QR's code waits on this panel: its Join code open and
     * a knock on the inviting panel (FleetServer.answerInvite), until it is in the fleet or the
     * invitation is over; nothing runs on a panel no invitation set up.
     */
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

    /** Set when Muralis became device owner: open the first-start screens after the setup. */
    static final String OPEN_AFTER_SETUP = "open_after_setup";
    /** Set while the setup's policy-compliance question is still to come. */
    static final String COMPLIANCE_DUE = "compliance_due";
    private android.database.ContentObserver setupWatcher;

    /**
     * Opens Muralis once, at the end of the device's own setup, after it became device owner.
     * Android sends a device owner set up the QR way no "provisioning done" from Android 10 on,
     * and the system's launcher comes up instead, so the person would have to find Muralis in
     * the app list to start the first-start screens. Watched on the setting the setup wizard
     * writes when it finishes. Without combinations it opens the first-start screens and HOME
     * waits for the way out; with combinations a setup QR carried, it claims HOME at once.
     */
    private void openFirstStartAfterSetup() {
        android.content.SharedPreferences runtime = KioskConfig.storageContext(this)
                .getSharedPreferences("kiosk_runtime", MODE_PRIVATE);
        if (!runtime.getBoolean(OPEN_AFTER_SETUP, false)) {
            return;
        }
        // Opened whether or not the combinations exist: a setup QR can carry them, and then
        // Muralis's first screen claims HOME and shows the dashboard at once, instead of the
        // device ending its setup on the system's launcher (2026-10-18). The mark is set only
        // when Muralis becomes device owner, so a panel already in use is never interrupted.
        if (!isDeviceOwner()) {
            runtime.edit().remove(OPEN_AFTER_SETUP).apply();
            return;
        }
        // Android 10 marks the setup complete just before its last question to Muralis: opened
        // then, Muralis covered the question, which never ran and never kept the QR's extras
        // (Lenovo, 2026-10-19). PolicyComplianceActivity asks again once it has answered.
        if (runtime.getBoolean(COMPLIANCE_DUE, false)) {
            return;
        }
        if (android.provider.Settings.Secure.getInt(getContentResolver(),
                "user_setup_complete", 0) == 1) {
            runtime.edit().remove(OPEN_AFTER_SETUP).apply();
            Log.i(TAG, "The device's setup is done: opening Muralis's first start");
            // With both combinations already here (from the setup QR or the fleet that added this
            // panel), HOME is claimed before the setup's own last HOME, which otherwise asks the
            // person to pick a launcher while Muralis is already open (Mi 9T, 2026-10-19).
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

    /**
     * Asks the running service to republish state shortly, from outside the service.
     *
     * <p>{@link KioskActivity} records a renderer death or a page load failure directly on
     * {@link KioskRuntimeState}, but only {@code KioskService} holds the MQTT client, so telling
     * the smart home about either needs this bridge. Same mechanism as
     * {@link #reloadConfiguration}, an intent the already-running service acts on in
     * {@link #onStartCommand}, rather than a new one: a service this app depends on staying alive
     * should have as few ways to be woken as possible.
     */
    static void publishTelemetrySoon(Context context) {
        context.startForegroundService(new Intent(context, KioskService.class)
                .setAction(ACTION_PUBLISH_TELEMETRY_SOON));
    }

    /**
     * Ambient's second timer ran out: darken the panel exactly as "Display off" would,
     * sleep or film by {@link DisplayOffPolicy}. The activity asks the service because the
     * dark record, {@code lockNow} and the method choice all live here.
     */
    static void displayOff(Context context) {
        context.startForegroundService(new Intent(context, KioskService.class)
                .setAction(ACTION_DISPLAY_OFF));
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createdAtMs = SystemClock.elapsedRealtime();
        createNotificationChannel();
        // The base type alone, named: the two-argument call asks for every type the manifest
        // lists, and from Android 14 the camera and microphone types throw a SecurityException
        // here unless both permissions are already granted, which a fresh install never has
        // (review, 2026-10-01; seen on the Pixel). refreshForegroundTypes adds them later, while
        // their sensors are on and allowed.
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, buildNotification(baseForegroundType()),
                    baseForegroundType());
        } else {
            startForeground(NOTIFICATION_ID, buildNotification(0));
        }
        foregroundTypesNow = baseForegroundType();
        // The settings a setup QR carried, once, before anything else reads them, and only now
        // the service is in the foreground: applying them starts this service again (the sensors'
        // refresh), which Android refuses to an app it counts as in the background, and a throw
        // here would also miss startForeground's deadline (review, 2026-10-18). A failure costs
        // the carried settings, never the start.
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
        // The sensors before the controllers and the telemetry: the first discovery a fast
        // broker asks for, and the first status document, must see the stored switches and
        // rules, not an empty hub (review, 2026-09-27).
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
        // The integrations feed the same engine, their values sensors of their own.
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
     * Puts the dashboard back on screen when a device-owner panel has lost it.
     *
     * <p>The loss this was written for, measured 2026-09-03 on the MediaPad: on battery with the
     * screen off at the power button, EMUI's PowerGenie force-stopped Muralis after five and a half
     * minutes. The system's own HOME relaunch died in the force-stop's finishing pass and the OEM
     * launcher's task, still underneath from the last manual launch, was resumed instead. A
     * force-stop leaves nothing of this app's own scheduling alive, so the only mechanism that can
     * work is the one that runs when the process next exists, which is why {@code MuralisApplication}
     * starts this service on a kiosk and why this runs from {@link #onCreate} and on every telemetry
     * tick. The decision itself is {@link RelaunchPolicy}, pure and host-tested; this method only
     * gathers its inputs and acts. Starting an activity from a service is unrestricted below
     * Android 10 and exempt for the device owner from Android 10 on (the platform's
     * background-start check returns early for the device owner's uid; the developer page on
     * background starts does not list it, the source does).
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
        // Recorded before the start, the same rule as the nightly date: if the start itself is
        // what gets this process killed, the floor must already be in force.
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
            // Setup may keep a QR's settings, or an invitation, after this service already started.
            applyProvisionedSettings();
            restartControllers();
            mainHandler.removeCallbacks(inviteKnock);
            mainHandler.post(inviteKnock);
            openFirstStartAfterSetup();
            // A new name or member port for this panel goes into the fleet's list.
            FleetServer.refreshSelfSoon(this);
        } else if (intent != null
                && ACTION_PUBLISH_TELEMETRY_SOON.equals(intent.getAction())) {
            publishStateSoon();
            // A change was made somewhere: a shared section changed here goes to the fleet.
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
            // Not a dispatched command, so nothing else republishes: without this the Ambient
            // switch and display.source stay stale in the smart home for up to a minute.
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
                // Registered by watchNetwork only when Android allowed it.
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
            // onCreate did not get as far as registering it.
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
        // A rule in the middle of a Wait ends with the service; nothing of it runs later.
        rulesThread.shutdownNow();
        live = null;
        stopAudio();
        stopSpeech();
        releaseRuntimeLocks();
        super.onDestroy();
    }

    /**
     * The other half of showing Muralis in recents (see the manifest comment on KioskActivity):
     * on an ordinary install, swiping the card away must close the app the way it closes any app,
     * and without this it only removed the task while this foreground service, START_STICKY and
     * notification and all, carried on as if nothing happened. On a device-owner panel the swipe
     * is not reachable (lock task disables Overview) and a kiosk must survive anything short of a
     * deliberate exit, so the service stays.
     */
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

    /** Dispatches a command already authenticated by whichever transport received it. */
    KioskCommandDispatcher.Result dispatch(String command, KioskCommandDispatcher.CommandArgs args) {
        KioskCommandDispatcher.Result result = KioskCommandDispatcher.dispatch(command, args, this);
        if ("accepted".equals(result.status)) {
            publishStateSoon();
        }
        return result;
    }

    /**
     * Publishes state shortly after a command changed something, instead of waiting for the next
     * 30-second tick.
     *
     * <p>The smart home's MQTT switch and number are not optimistic when a state topic is given:
     * after a toggle they keep showing the last state the device reported, so a control moved in
     * the smart home **visibly sprang back** and stayed wrong for up to thirty seconds. Reported
     * 2026-08-20. Nothing was actually wrong with the panel, it simply had not said so yet.
     *
     * <p>The short delay lets a command's effect land first; the write itself is synchronous but the
     * value is read back out of the system settings, not remembered. Coalesced, so a slider dragged
     * across a dozen values publishes once rather than a dozen times.
     */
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
     * The service's notification; {@code types} are the foreground types held, and the text
     * says when the camera or the microphone is among them, so a panel with no privacy dot (the
     * API 26 tablet) still shows what is in use, as Google's foreground-service policy asks.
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

    /**
     * The nearest available replacement for {@code android:persistent="true"}.
     *
     * <p>This is the one lost capability with no real equivalent, and it matters more here than
     * anywhere else: the privileged ROM build pinned the kiosk at {@code oom_score_adj -800} with
     * its WebView renderer at {@code -700}, and that is the main reason it survived memory pressure
     * that kills the interim Huawei tablet's generic browser kiosk daily. An ordinary app runs at
     * ordinary priority. A foreground service plus device owner plus lock task is as close as an
     * unprivileged build gets, so take every part of it that is available.
     *
     * <p>Every step is individually optional and individually fail-soft. A device that is not
     * provisioned as device owner simply keeps its defaults and the kiosk still runs.
     */
    private void applyResourceGuarantees() {
        PowerManager power = getSystemService(PowerManager.class);
        if (power != null && !power.isIgnoringBatteryOptimizations(getPackageName())) {
            // A diagnostic, and an honest one: nothing below grants this. There is no device-owner
            // API for the Doze allowlist; the only in-app route is REQUEST_IGNORE_BATTERY_OPTIMIZATIONS
            // plus a user dialog, which Play restricts. It matters on this hardware: on battery with
            // the screen off, EMUI's PowerGenie force-stopped the app after five minutes
            // (2026-09-03), and whether the allowlist would have spared it is being measured.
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

        // Screen stays on whenever a cable is attached, which for a wall panel is always. Preferred
        // over writing Settings.System.SCREEN_OFF_TIMEOUT, which needs WRITE_SETTINGS; as device
        // owner this global write needs no user grant. The bitmask covers every charger type.
        try {
            policy.setGlobalSetting(admin, Settings.Global.STAY_ON_WHILE_PLUGGED_IN,
                    Integer.toString(BatteryManager.BATTERY_PLUGGED_AC
                            | BatteryManager.BATTERY_PLUGGED_USB
                            | BatteryManager.BATTERY_PLUGGED_WIRELESS));
        } catch (SecurityException | IllegalArgumentException refused) {
            Log.w(TAG, "Could not pin stay-on-while-plugged-in", refused);
        }

        // DISALLOW_SAFE_BOOT used to be applied here, at every service start. It moved to
        // KioskActivity.applyKioskPolicy on 2026-09-03, behind the escape-combination gate with HOME
        // and lock task: until the wizard has recorded a way out, safe mode is one, and blocking it
        // at boot on a panel nobody had set up yet bought nothing. A user restriction persists, so
        // one application after the wizard covers every later boot.

        // Accessibility services: system-only. The configuration screen renders both corner-tap
        // combinations in plaintext, and an enabled accessibility service could read them and
        // synthesise the taps, which makes it a keyless escape from the kiosk. An empty list
        // permits only services bundled in the system image.
        try {
            policy.setPermittedAccessibilityServices(admin, java.util.Collections.emptyList());
        } catch (SecurityException | IllegalArgumentException refused) {
            Log.w(TAG, "Could not restrict accessibility services", refused);
        }

        // Keyboards: system ones plus whichever keyboard is active right now, resolved rather
        // than hardcoded (same rule as debloating: which IME a device uses varies, the MediaPad's
        // is SwiftKey). A third-party IME sees the broker and admin passwords being typed, so an
        // arbitrary sideloaded one must not be usable; but blocking the keyboard the operator
        // already types on would brick the settings screen, which is why the active one is kept.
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

    /**
     * Grants this app its own runtime permissions, with no dialog.
     *
     * <p>A capability the privileged ROM build never needed and never had: it was platform-signed, so
     * its permissions were granted at install. This build is an ordinary app, but a device owner can
     * set the grant state of a runtime permission for any package including itself, so it can arrive
     * at the same place by a different route.
     *
     * <p>Why this matters for the product rather than being a convenience: a wall-mounted panel has
     * nobody standing in front of it. A runtime permission dialog on such a device is not a prompt,
     * it is a hang, and after an unattended reboot it would sit there over the dashboard until
     * somebody noticed. Auto-granting removes that failure mode entirely.
     *
     * <p>Scope: the permissions this app declares and needs, which since the sensors (2026-09-27,
     * a product decision) include the camera, the microphone and, for the Bluetooth beacons,
     * location (2026-10-01), granted so a sensor's row shows a switch on a panel nobody
     * stands at; every sensor stays off until switched on, and neither a position nor the Wi-Fi
     * SSID is ever read. The ROM repo's docs/play-store-viability.md records the earlier,
     * narrower set.
     */
    private void grantOwnRuntimePermissions(
            DevicePolicyManager policy, android.content.ComponentName admin) {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            // POST_NOTIFICATIONS does not exist before API 33; on the API 26 MediaPad the
            // notification simply posts.
            grantOwnPermission(policy, admin, android.Manifest.permission.POST_NOTIFICATIONS);
        }
        // The pictures Ambient's folder browser (2026-09-10). Silent, which is the whole
        // reason it is acceptable on a panel with nobody in front of it, and the reason the
        // browser can stay inside Muralis instead of handing the screen to Android's picker.
        // An ordinary install cannot be granted anything silently; it asks once, with Android's
        // dialog, from the Ambient page (KioskActivity.requestPicturePermission).
        grantOwnPermission(policy, admin,
                android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU
                        ? android.Manifest.permission.READ_MEDIA_IMAGES
                        : android.Manifest.permission.READ_EXTERNAL_STORAGE);
        // The sensors' own permissions (Sensors.permissionsFor), so their rows show a switch on
        // a panel nobody stands at; every one of them stays off until switched on.
        for (Sensors.Def def : Sensors.ALL) {
            for (String permission : Sensors.permissionsFor(def)) {
                grantOwnPermission(policy, admin, permission);
            }
        }
    }

    /** Fail soft: KioskActivity still asks the user the ordinary way, and the service runs either way. */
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

        // Null on a device with no Wi-Fi radio, which the manifest now admits (an Ethernet-only
        // wall panel). There is nothing to hold awake in that case; the release path already
        // tolerates a lock that was never created.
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

    /**
     * Fills in CPU load and chip temperatures that procfs could not provide.
     *
     * <p>Only ever fills gaps, never overwrites: where the kernel does allow the procfs reads, those
     * stay authoritative, because they are the numbers the host unit tests cover and the ones the
     * privileged ROM build reported. On stock Android with SELinux enforcing they are all unknown, and
     * this is what puts real values back on the overlay. See {@link HardwareProperties}.
     */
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

    /**
     * Brings the remote surfaces up, but only once the panel actually has a network.
     *
     * <p>Muralis is running within a couple of seconds of boot, well before Wi-Fi has associated, so
     * both controllers used to start against no network at all: MQTT logged a connection failure it
     * then had to back off from, and the admin server bound a socket on a device with no address to
     * reach it at. Neither was fatal, and neither had to happen. {@link NetworkGate} gives up after
     * a minute and starts them anyway, so a panel with genuinely no network still ends up with a
     * running web admin, which is the surface somebody would use to diagnose exactly that.
     */
    private void startControllers() {
        cancelStartupGate();
        startupGate = NetworkGate.whenOnline(
                this, mainHandler, "MQTT and the web admin", this::startControllersNow);
    }

    private void startControllersNow() {
        // MQTT and the web admin are free on every panel; Pro is the fleet only.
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

    /**
     * Starts, moves or stops the network speaker when its switch, its port or the panel's name
     * changed. A speaker whose port was taken is tried again at every reload of the settings,
     * as the member endpoint is; another port is never taken in its place.
     */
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

    /**
     * The network speaker's switch, from either settings surface: on only while its port can be
     * had, so a switch never says on for a speaker that cannot start. Null when done.
     */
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

    /** The network speaker's port, typed on either surface; null when saved, else why not. */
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

    /** Whether the network speaker holds its port now, so a save of that port is no conflict. */
    static boolean speakerRunning() {
        KioskService service = liveService();
        return service != null && service.networkSpeaker != null;
    }

    private static String espHomeInputsOf(KioskConfig config) {
        return config.espHome + FIELD_SEPARATOR + config.espHomePort
                + FIELD_SEPARATOR + config.deviceId;
    }

    /**
     * Starts, moves or stops the ESPHome API server when its switch, its port or the panel's
     * name changed; a port that was taken is tried again at every reload of the settings.
     */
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

    /** The ESPHome switch, from either settings surface: on only while its port can be had. */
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

    /** The ESPHome port, typed on either surface; null when saved, else why not. */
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

    /**
     * The member endpoint, on every panel, whatever the web admin does, on the member port. A
     * fleet key that could not be read yet (before the first unlock on a device whose Keystore
     * waits for it) is tried again at the unlock, and a port that was taken at every reload of
     * the settings ({@link #restartControllers}).
     */
    private void startFleetServer() {
        if (fleetServer == null) {
            fleetServer = FleetServer.start(this);
        }
    }

    /**
     * When the network comes back after it was lost (a router restart, Wi-Fi off and on), the
     * panel announces itself again and calls the fleet at once: Android's discovery daemon can
     * drop an announcement with the network and never send it again (the Huawei tablet on
     * Android 8, 2026-10-19), and the router may have given the panel a new address.
     */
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
                // A few seconds for the new address to settle.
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

    /**
     * Announces this panel as {@code _muralis._tcp} on the local network (mDNS, Android's own
     * service discovery) while it is in a fleet or shows its Join code, with no switch, as Matter
     * devices and printers do, with its id, name, address, member port, key hash, the protocol
     * version and whether it is ready to be joined (with its code's first two digits as a tag),
     * so a console or another member can find it; a panel in no fleet with its Join code closed
     * announces nothing. Announced again when any of them changes, and a minute after Android
     * reports a failed announcement (its discovery daemon can fail while the device boots);
     * withdrawn when the endpoint stops. Main thread.
     */
    private void refreshAnnouncement() {
        FleetServer server = fleetServer;
        String state = joinState(this);
        // Only for the fleet (2026-10-14): a panel in none, its Join code closed, says
        // nothing on the network.
        boolean on = server != null && !"alone".equals(state);
        String id = KioskConfig.deviceIdOf(this);
        // The open code's first two digits, so a typed code is tried only on its panel.
        String tag = FleetJoin.shared.tag(FleetServer.joinClock());
        // The address itself too: a host name such as Android.local is shared by many Android
        // devices on one network, so a member found by its key is reached at this one.
        SystemStats.RuntimeFacts facts = KioskRuntimeState.lastFacts();
        String address = facts == null || facts.ipAddress == null ? "" : facts.ipAddress;
        String key = on ? id + '\u0000' + server.port() + '\u0000' + server.spki() + '\u0000'
                + state + '\u0000' + tag + '\u0000' + address : "";
        if (key.equals(announcedKey)) {
            return;
        }
        stopAnnouncement();
        // The application's NsdManager: each one starts a thread that never ends on Android 8 to
        // 11, so one per service instance would leak one at every Close and reopen.
        android.net.nsd.NsdManager nsd =
                getApplicationContext().getSystemService(android.net.nsd.NsdManager.class);
        if (!on || nsd == null) {
            return;
        }
        // A DNS-SD instance name holds at most 63 bytes and an id up to 64 characters; the name
        // is only for people browsing, the full id travels in the TXT record.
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
            // Inside the try: a TXT entry past 255 bytes (an id stored before ids were checked)
            // throws here, and an announcement is not worth a crash at every start.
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
            // Not tried again until something in it changes: the two-second tick would
            // otherwise repeat the refusal, and this warning, for as long as the panel runs.
            announcedKey = key;
            Log.w(TAG, "The network announcement was refused", refused);
        }
    }

    /**
     * What the announcement says of this panel: "joining" while it shows a join
     * code, "member" in a fleet, "alone" otherwise, which is not announced at all; a panel
     * adopting by a typed code asks only the ones ready to be joined.
     */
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

    /** Lets go of an old member port; {@link #restartControllers} starts the endpoint again. */
    private void releaseMovedFleetServer(int memberPort) {
        if (fleetServer != null && fleetServer.port() != memberPort) {
            fleetServer.stop();
            fleetServer = null;
            Log.i(TAG, "Member port changed, member endpoint restarted");
        }
    }

    /**
     * Separator for the fingerprints below. NUL cannot appear in a host, a port, a username or a
     * password, so joining on it cannot produce the same string from two different configurations
     * the way joining on ":" could.
     *
     * <p>Written as an escape on purpose. It used to be a raw NUL byte in the string literal, which
     * compiles fine and behaves identically, but it made this file "data" rather than "text" to
     * every tool that samples for binary content, so {@code grep -r} over the source tree skipped
     * KioskService entirely and silently, and a search for a method defined here came back empty.
     * Keep it escaped.
     */
    private static final String FIELD_SEPARATOR = "\0";

    /**
     * The configuration a controller is actually built from, so a reload can tell whether that
     * controller needs rebuilding at all.
     *
     * <p>Not a hash: a collision would mean silently failing to restart on a real change, and these
     * are short enough that exact comparison costs nothing. Never logged.
     */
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
     * Rebuilds only the controllers whose own configuration actually changed.
     *
     * <p>This used to stop and start both unconditionally. Stopping the MQTT client publishes a
     * retained {@code availability: offline}, so *every* settings save, including ones with
     * nothing to do with MQTT, like the escape sequences or the dashboard URL, made every MQTT
     * entity for the panel drop to unavailable and the "Connected" sensor read
     * disconnected, then recover a second or two later. On a panel whose whole job is to look
     * dependable, a save should not make it briefly look dead.
     *
     * <p>A gate still waiting counts as "not started yet", so anything pending is left alone to
     * come up with the current configuration on its own.
     */
    private void restartControllers() {
        // Still waiting for a network: the gate will start both with the current configuration when
        // it fires, so there is nothing to restart. Tested with isPending() rather than for a null
        // gate, because whenOnline never returns null and fires inline when already online, a
        // non-null gate is the normal running state, not evidence that anything is pending.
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

        // The old member port is let go before the web admin restarts, and the endpoint starts
        // after it, so a web admin moving onto that port finds it free.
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
        // Before the controllers themselves: a gate still waiting would otherwise start the very
        // things this is tearing down, a second or two later and with no one left to stop them.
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

    /**
     * The panel's two self-maintenance mechanisms, both unconditional.
     *
     * <p>A nightly <b>restart of the whole app</b>, and a <b>WebView rebuild</b> when the operating
     * system reports low memory. Deliberately different in scale: the nightly pass is routine
     * cleaning and can afford to take the process down, which reclaims the heap, the renderer,
     * native allocations and any leaked handler in a way rebuilding in place cannot. The pressure
     * path is a response to a live condition and has to be cheap enough to run at any hour.
     *
     * <p>The switch that used to gate this and the setting that chose its hour are both gone: these
     * are recovery mechanisms, not preferences. So is the learned memory model that briefly lived
     * here, see {@link RecyclePolicy} for why it could not work.
     */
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
            // The date first, same rule as restartApplication: an unrecorded pass fires again on
            // every following tick. The process survives this branch, but the write must not wait
            // for anything that could fail after the rebuild starts.
            KioskConfig.recordNightlyRestartDay(this, localEpochDay(clock));
        }
        lastRebuildAtMs = nowMs;
        // A rebuild is rare and worth knowing about promptly rather than at the next scheduled
        // publish, which could be up to five minutes away with the slowest preset.
        publishStateSoon();
        kioskRestart();
    }

    /** Local calendar date as a day number, which is what the once-a-night rule compares. */
    private static long localEpochDay(java.util.Calendar clock) {
        // Not Instant/LocalDate: those need java.time desugaring on API 26, and this is one
        // subtraction. Days since the epoch in the device's own timezone, which is the timezone the
        // quiet hour is expressed in.
        long offsetMs = clock.get(java.util.Calendar.ZONE_OFFSET)
                + clock.get(java.util.Calendar.DST_OFFSET);
        return Math.floorDiv(clock.getTimeInMillis() + offsetMs, 86_400_000L);
    }

    /**
     * Ends this process and comes back.
     *
     * <p>The date is recorded first, synchronously, because everything after it may not happen: an
     * unrecorded restart fires again on the next tick after the process returns, which is a restart
     * loop rather than a nightly clean.
     *
     * <p>An alarm relaunches the activity rather than relying on the service being recreated.
     * {@code START_STICKY} would bring KioskService back on its own schedule, and the activity would
     * usually follow because it is HOME, but "usually" is doing too much work for the mechanism
     * that has to survive unattended for months. An {@link android.app.AlarmManager} one-shot is
     * held by the system, not by this process, so it fires whether or not anything here comes back
     * by itself. "Usually" was measured on 2026-09-03: the system relaunches HOME only when no other
     * task in the home stack can be resumed, and an OEM launcher task underneath wins. Since then
     * the recreated service also relaunches the dashboard itself, see
     * {@link #ensureDashboardOnScreen}; the alarm stays as the belt to that brace.
     *
     * <p>{@code System.exit} rather than a graceful teardown: reclaiming everything is the entire
     * point, and a tidy shutdown that leaves the process alive would reclaim nothing.
     */
    private void restartApplication(long epochDay) {
        KioskConfig.recordNightlyRestartDay(this, epochDay);
        // A panel that sleeps every night restarts every night while asleep; without this the
        // next process would read its own predecessor's exit as the system stopping Muralis.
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
                // From Android 12, setExact needs an exact-alarm permission this app does not
                // hold and never will: SCHEDULE_EXACT_ALARM needs a user grant plus a Play
                // declaration, USE_EXACT_ALARM is reserved for alarm-clock and calendar apps
                // (see RecyclePolicy.Action.NIGHTLY_REBUILD). Where setExact would throw
                // SecurityException, a plain set() needs nothing; it may fire minutes late,
                // which is fine at 04:xx for an alarm that is belt and braces under the HOME
                // relaunch, this path being device-owner-only since the same change.
                if (android.os.Build.VERSION.SDK_INT < 31 || alarms.canScheduleExactAlarms()) {
                    alarms.setExact(android.app.AlarmManager.RTC_WAKEUP,
                            System.currentTimeMillis() + RESTART_RELAUNCH_DELAY_MS, relaunch);
                } else {
                    alarms.set(android.app.AlarmManager.RTC_WAKEUP,
                            System.currentTimeMillis() + RESTART_RELAUNCH_DELAY_MS, relaunch);
                }
            }
        } catch (RuntimeException refused) {
            // Fail soft, and say so. START_STICKY plus being the HOME activity is the fallback, and
            // it is a weaker guarantee rather than none.
            Log.w(TAG, "Could not schedule the post-restart relaunch; relying on START_STICKY",
                    refused);
        }
        Log.i(TAG, "Restarting Muralis for the nightly clean");
        // Give the log line and the pending MQTT publish a moment to leave.
        new Handler(Looper.getMainLooper()).postDelayed(() -> System.exit(0),
                RESTART_EXIT_DELAY_MS);
    }

    /** This panel's minute within {@link RecyclePolicy#QUIET_HOUR}, fixed for the device. */
    private int scheduledRecycleMinute() {
        return RecyclePolicy.scheduledMinuteOf(KioskConfig.deviceIdOf(this));
    }

    /** Whether this app is the device owner, which decides the nightly pass's shape. */
    private boolean isDeviceOwner() {
        DevicePolicyManager policy = getSystemService(DevicePolicyManager.class);
        return policy != null && policy.isDeviceOwnerApp(getPackageName());
    }

    /**
     * The device's own low-memory verdict rather than a fraction this app invented. The threshold
     * behind it is set per device by the vendor, which is the whole point: it is the only figure
     * available that already knows how much memory this hardware has.
     */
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
     * What MQTT publishes: the same document the HTTP surface serves, minus the fields that only
     * make sense to somebody already holding the admin password.
     *
     * <p>MQTT used to publish {@code telemetryCollector.snapshot()} raw, which meant the broker was
     * told strictly less than the web page: no {@code display} block and no {@code config} block at
     * all. So a smart-home brightness control or an auto-brightness switch had no state to read,
     * and could not be offered however willing MQTT was to carry it. Reported 2026-08-20.
     *
     * <p>The escape sequences, the admin port and the broker's own address are deliberately left
     * out. They are diagnostics for whoever administers the panel, and the escape sequences in
     * particular are the way out of the kiosk; the HTTP surface is authenticated one-to-one, while a
     * broker topic is readable by everything else subscribed to it.
     */
    org.json.JSONObject telemetryJson() {
        return buildStats(false);
    }

    /** Latest stats for the HTTP surface: a live snapshot, plus what is actually configured. */
    org.json.JSONObject statsJson() {
        return buildStats(true);
    }

    private org.json.JSONObject buildStats(boolean includeAdminDetail) {
        // The collector is created by startTelemetry(), which runs *after* startControllers() in
        // onCreate, and NetworkGate runs its work inline when a network is already up, the normal
        // case. So the HTTP accept thread is live and serving before this field is assigned, and a
        // browser polling /api/stats every five seconds will eventually land in that window. It
        // used to NPE on a worker thread and take the process down; the config block below needs no
        // collector, so report what is knowable and omit the rest for the fraction of a second it
        // takes the sampler to come up.
        TelemetryCollector collector = telemetryCollector;
        org.json.JSONObject stats =
                collector == null ? new org.json.JSONObject() : collector.snapshot();
        try {
            // What is actually applied on the device, so a page open in a browser can show the
            // truth rather than whatever was current when it was loaded. Secrets are excluded:
            // this is the same object MQTT publishes.
            KioskConfig config = KioskConfig.load(this);
            org.json.JSONObject applied = new org.json.JSONObject();
            applied.put("dashboard_url", config.dashboardUrl);
            applied.put("dashboard_shows", KioskConfig.dashboardShowsOf(this));
            // The network speaker: its switch, port and whether it actually runs.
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
            // What applies, which on an ordinary install is the film whatever is stored.
            applied.put("display_off_method",
                    isDeviceOwner() ? config.displayOffMethod : DisplayOffPolicy.FILM);
            // Live system state rather than a stored preference, so the web admin's checkbox tracks
            // the tablet's own auto-brightness toggle however it was changed.
            applied.put("has_light_sensor", hasLightSensor(this));
            applied.put("auto_brightness", isAutoBrightnessOn(this));
            // In the shared block, not behind includeAdminDetail: the MQTT "Web admin"
            // switch reads this field, and a redacted field is an undefined template, which Jinja
            // quietly renders as OFF, so the switch showed off against a running server and
            // snapped back on every toggle (reported from the smart home 2026-08-24). The flag says
            // only whether the surface is allowed to exist; the port and addresses stay admin-only.
            applied.put("web_admin_enabled", config.webAdminEnabled);
            // The page's browser options; of the sign-in only whether one is stored, since the
            // name and the password are secrets.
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
            // The trusted certificates and the one waiting for an answer: hosts and
            // fingerprints, which a certificate makes public anyway.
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
                    // An address can carry a token, so it stays off MQTT, like the escape
                    // combinations; of the sign-in only whether there is one, as for the page's.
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
            // App lock: the app chosen for the dashboard, whether or not it shows it now
            // (config.dashboard_shows says that), so a smart home can name it before switching.
            String locked = KioskConfig.chosenAppOf(this);
            stats.put("app_lock", new org.json.JSONObject()
                    .put("package", locked)
                    .put("app", locked.isEmpty() ? "" : AppLock.labelOf(this, locked))
                    .put("showing", AppLock.appUp)
                    .put("problem", locked.isEmpty() ? ""
                            : String.valueOf(AppLock.problem(this, locked) == null ? ""
                                    : AppLock.problem(this, locked))));
            // The sensors the person switched on, with their readings; see Sensors. The block
            // is kept where the panel's rows and discovery can read it without the service.
            publishSensorBlock();
            stats.put("sensors", KioskRuntimeState.sensors());
            stats.put("automations", KioskRuntimeState.automations());
            // The integrations added on this panel, their states and values; never a secret.
            org.json.JSONArray integrationBlock = KioskRuntimeState.integrations();
            // Their settings only to the web admin: an address may carry a key in its query, and
            // MQTT's state is retained on a broker others read, as camera addresses are kept off.
            stats.put("integrations", includeAdminDetail ? integrationBlock
                    : IntegrationRunner.withoutSettings(integrationBlock));
            // The same values flat by sensor id, what discovery's value templates read.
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
                // For the web page, which draws a list again when its key moves: see
                // Sensors.listKeys. The rules as stored, the same the page is drawn from.
                org.json.JSONObject lists = Sensors.listKeys(KioskRuntimeState.sensors(),
                        Automations.statusJson(KioskConfig.automationsOf(this)));
                // The web admin box's certificate block follows the panel and the server too.
                lists.put("certificate",
                        AdminCertificate.stateKey(KioskConfig.certificateFacts(this)));
                // The Bluetooth beacons page: each beacon's line, repainted where it stands,
                // and which beacons it lists, so one heard for the first time is drawn.
                java.util.Map<String, String> beaconLines = beacons == null
                        ? java.util.Collections.<String, String>emptyMap() : beacons.lines();
                lists.put("beacons", Beacons.listKey(beaconLines.keySet()));
                String integrationsKey = IntegrationRunner.listKey(
                        KioskRuntimeState.integrations());
                lists.put("integrations_home", integrationsKey);
                lists.put("integrations_page", integrationsKey);
                // The Fleet page: the panels' health, counts and groups (FleetHealth.listKey).
                lists.put("fleet", FleetServer.fleetListKey(this));
                stats.put("lists", lists);
                stats.put("beacon_lines", new org.json.JSONObject(beaconLines));
            }
            if (includeAdminDetail) {
                applied.put("http_port", config.httpPort);
                // The Fleet section's line: whether the member endpoint listens, and why not.
                applied.put("fleet_port", config.fleetPort);
                applied.put("fleet_listening", KioskRuntimeState.fleetListening());
                applied.put("fleet_state", FleetServer.stateLine());
                // Membership and the Join code as the panel shows them; admin only, never on MQTT.
                applied.put("fleet_join", FleetServer.joinState(this));
                applied.put("fleet_peers", FleetServer.peersJson(this));
                applied.put("fleet_profile", FleetProfile.state(this));
                // The alerts' thresholds and destinations, under the keys /api/setting takes.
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
                // The secrets themselves never: only whether one is set.
                applied.put("alert_ntfy_token_set", !config.alerts.ntfyToken.isEmpty());
                applied.put("alert_chat_url_set", !config.alerts.chatUrl.isEmpty());
                applied.put("http_tls", KioskRuntimeState.httpAdminSecure());
                applied.put("http_certificate_sha256", KioskRuntimeState.httpAdminFingerprint());
                applied.put("http_certificate", KioskRuntimeState.httpAdminCertificate());
                applied.put("http_certificate_problem",
                        KioskRuntimeState.httpAdminCertificateProblem());
                // The kept upload's fingerprint, served or not, so a script can name it to Delete.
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

    /**
     * Ambient as set and as showing. The page address is in the shared block, for the
     * reason at the field: the MQTT text entity reads it. The sentence is the one every surface
     * prints, so the web admin's box and the tablet's card cannot describe the rule differently.
     */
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
            // The page address is in the shared block, not behind includeAdminDetail: the MQTT
            // text entity reads it, and a redacted field is an undefined template,
            // which Jinja renders as empty and snaps back on every edit, the trap the web-admin
            // switch fell into in 2026-08. It is an address on the operator's own network, the
            // same class of value as the dashboard URL, which is shared for the same reason.
            saver.put("url", settings.url);
            saver.put("picture_seconds", settings.pictureSeconds);
            saver.put("transition", settings.transition);
            saver.put("picture_fit", settings.pictureFit);
            saver.put("shuffle", settings.shuffle);
            saver.put("one_per_start", settings.onePerCycle);
            saver.put("credit", settings.credit);
            saver.put("credit_corner", settings.creditCorner);
            // The playlist's own sentence and the picture on the glass, so the web admin and a
            // smart-home card can say "7 pictures from Kitchen" and name what is up.
            PictureLibrary library = PictureLibrary.get(this);
            saver.put("pictures_state", library.state());
            String picturesProblem = library.problem();
            saver.put("pictures_problem",
                    picturesProblem == null ? org.json.JSONObject.NULL : picturesProblem);
            // What replaced the folder-grant fields when the SAF path went (2026-09-10): whether
            // this panel may read its own pictures at all, and which playlist is playing.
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

    /**
     * What the backlight is actually doing, so a remote surface can show it instead of guessing.
     *
     * <p>The web admin's brightness slider used to be hardcoded to 70 and never moved, which was
     * actively misleading: with the ambient sensor covered the panel was almost black while the slider
     * still read 70%. Reported from the panel 2026-08-19.
     *
     * <p>Three cases, and which one applies matters, so {@code source} says which:
     *
     * <ul>
     *   <li><b>auto</b>: automatic mode is on. Android writes the sensor-driven result back into
     *       {@code Settings.System.SCREEN_BRIGHTNESS} on this hardware, verified by covering the
     *       sensor and watching it fall to 4, so that value is the truth and Muralis holds no override.
     *   <li><b>kiosk</b>: {@code display.brightness} has set a per-window override, which outranks the
     *       system value for this app's window. That percentage is exact, since Muralis chose it.
     *   <li><b>system</b>: manual mode with no override, so the system value is the truth.
     * </ul>
     *
     * <p><b>The scale is an assumption, and it is exposed rather than hidden.</b>
     * {@code SCREEN_BRIGHTNESS} has no public maximum: {@code PowerManager.BRIGHTNESS_ON} is 255 and
     * is the conventional full-scale value, but a device is free to use 1023 or 4095 and there is no
     * public API that reports which. The raw value and the assumed scale are both published so a wrong
     * percentage can be diagnosed rather than puzzled over, and the percentage stays monotonic either
     * way.
     */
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
                // Reading Settings.System needs no permission, but never let a stats read throw.
                Log.w(TAG, "Could not read the system brightness", unavailable);
            }
            // The APPLIED override, not the last level chosen. Reading the wrong preference reported
            // a stale manual level after automatic mode had cleared the override.
            int override = KioskConfig.storageContext(this)
                    .getSharedPreferences("kiosk_runtime", MODE_PRIVATE)
                    .getInt(APPLIED_BRIGHTNESS_KEY, -1);

            // Brightness now always comes from the system setting, so mode is simply the switch.
            // The only remaining window override is display.visual_off, which dims the panel to 1% as a
            // presentation state rather than as a brightness choice, and it is reported as its own
            // source so a 1% reading is not mistaken for a real level.
            // A sleeping screen is the other display-off presentation state, and since 2026-09-08
            // the default one on a device-owner panel: no override is in force then, the window is
            // simply not being shown, so the screen's own state is what says the panel is dark.
            PowerManager power = getSystemService(PowerManager.class);
            boolean screenOn = power == null || power.isInteractive();
            String source;
            double percent;
            if (!screenOn) {
                // Judged before the override: a dark screen reads as zero, whatever override the
                // Ambient's dim floor left behind on the way down. Zero rather than null
                // (2026-09-23): a smart-home number showing "unknown" for a panel that
                // is simply off looked like a fault, and a slider at zero is what a dark screen is.
                source = "display_off";
                percent = 0;
            } else if (override >= 0) {
                // Ambient's dim floor and its film are window overrides too; naming them
                // "display off" would report a lit, dimmed page as dark. The film itself is the
                // other dark state and reads zero like a sleeping screen, not the 1% its window
                // override happens to be.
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
            // Null only when the system setting itself could not be read; a dark panel is zero.
            display.put("brightness_percent",
                    percent < 0 ? org.json.JSONObject.NULL : Math.round(percent));
            display.put("system_raw", raw < 0 ? org.json.JSONObject.NULL : raw);
            display.put("system_scale_assumed", scale);
        } catch (org.json.JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
        return display;
    }

    /**
     * How long this process has been alive, on the same monotonic clock as everything else here.
     *
     * <p>{@code Process.getStartElapsedRealtime()} is API 24, below this app's minSdk, so it needs no
     * fallback branch. It is what makes the nightly restart visible: the process exits, so this drops
     * to zero while device uptime carries on climbing.
     */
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
            // Charge state comes from the sticky battery broadcast, the same source the telemetry
            // snapshot uses, rather than from BatteryManager.isCharging(): that collapses "full on
            // mains", "charging" and "plugged in but not taking charge" into one boolean, and it
            // reported charging for a while after the cable was pulled.
            Intent batteryState = registerReceiver(null,
                    new android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (batteryState != null) {
                int status = batteryState.getIntExtra(BatteryManager.EXTRA_STATUS,
                        BatteryManager.BATTERY_STATUS_UNKNOWN);
                // Whether a cable is attached is the one unambiguous fact here. EXTRA_STATUS is not:
                // this tablet reports BATTERY_STATUS_CHARGING with every power source false after the
                // charger is pulled, which is why the readout kept claiming "charging". Derive
                // everything from "plugged" and let the status only distinguish full from filling.
                facts.plugged = batteryState.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0;
                // Without a battery there is nothing to be full or charging; plugged still holds,
                // it is what makes a real screen-off trustworthy on such a panel.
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
            // Signal strength, and only while Wi-Fi is the network carrying the traffic. Asked
            // regardless, WifiManager still answers: a panel on Ethernet with its radio idle gets
            // -127 dBm, the platform's "no signal" marker, which the overlay would paint red as a
            // terrible signal, and one with the radio still associated gets the strength of a
            // link carrying nothing. The telemetry snapshot has gated on the transport all along.
            // The SSID is deliberately not read: Android 10 redacts it unless the caller holds a
            // location permission or one of the network-settings signature permissions, and a wall
            // panel should need neither. The IP address is the identifier that actually matters
            // here, and it needs no permission.
            if (activeNetworkHasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                WifiManager wifi = getSystemService(WifiManager.class);
                WifiInfo info = wifi == null ? null : wifi.getConnectionInfo();
                if (info != null) {
                    facts.wifiRssiDbm = info.getRssi();
                }
            }
            facts.ipAddress = activeIpAddress();
        } catch (RuntimeException unavailable) {
            // Same rule as the procfs reads: an unavailable figure stays unknown.
        }
        return facts;
    }

    /** Whether the network currently carrying traffic runs over the given transport. */
    private boolean activeNetworkHasTransport(int transport) {
        ConnectivityManager connectivity = getSystemService(ConnectivityManager.class);
        if (connectivity == null) {
            return false;
        }
        NetworkCapabilities capabilities =
                connectivity.getNetworkCapabilities(connectivity.getActiveNetwork());
        return capabilities != null && capabilities.hasTransport(transport);
    }

    /**
     * Address of whatever network is actually carrying traffic, read from {@link LinkProperties}
     * rather than from {@link WifiManager} so an Ethernet or USB-tethered panel reports its address
     * too. IPv4 wins when both families are present: it is the one somebody types into a browser.
     */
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

    /** Every argument of an MQTT command by name, as text. */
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

    /** A command with JSON arguments, as MQTT and the ESPHome API send them. */
    KioskCommandDispatcher.Result dispatchJson(String command, org.json.JSONObject arguments) {
        Boolean enabled = null;
        if (arguments.has("enabled")) {
            // Shared parser, shared refusal. optBoolean(..., false) coerced any non-boolean to
            // false, so {"enabled":1} turned auto-brightness off while ?enabled=1 over HTTP
            // turned it on, both "accepted".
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
        // A wake asked for is a sleep that ended well, whatever put the screen on in between.
        DarkWatch.end(this);
        wakeDisplay();
        sendUiCommand("display.wake", -1, null);
    }

    /**
     * Darkens the panel the way {@link DisplayOffPolicy} decides: a real sleep, or the film.
     *
     * <p>The dark record is written <em>before</em> {@code lockNow}, the same rule as the relaunch
     * floor and the nightly date: if the very next thing that happens is the system killing this
     * process, the record must already be there for the next process to judge. A refusal (the
     * admin policy missing, which cannot happen with {@code force-lock} declared, but the call
     * throws rather than returns) clears it again and takes the film instead, so the panel still
     * goes dark, only not the way that was asked.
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
            // App lock: the black film is Muralis's own screen, brought over the app.
            AppLock.bringMuralisForward(this);
        }
    }

    /** What the last Display off did, sleep or film; the test while asleep needs the sleep. */
    private volatile String lastDisplayOffMethod = "";

    /**
     * What ended the previous process, judged from the dark record it left, and remembered when
     * the answer is that the system stopped Muralis while the screen was asleep. Runs before
     * anything else in {@link #onCreate} so the record is judged exactly once per process.
     */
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

    /**
     * The heartbeat of a sleeping panel, on the 2-second sampler: a beat written every
     * {@link DisplayOffPolicy#HEARTBEAT_MS}, and a gap of three of them read as the process having
     * been frozen, which for a panel that has to hear its wake is as bad as being stopped.
     */
    private void beatWhileDark() {
        if (!DarkWatch.active(this)) {
            interactiveSamplesWhileDark = 0;
            return;
        }
        // The sleep ends when the screen is really on again, judged from the power manager on two
        // consecutive samples rather than from ACTION_SCREEN_ON. Measured on the Lenovo
        // 2026-09-08: going to sleep delivered a screen-on broadcast 1.1 s after "Sleeping" and a
        // screen-off 45 ms later, while wakefulness never left Asleep; a watch ended on that
        // broadcast never heartbeats and never judges anything. Two samples, four seconds, also
        // outlast the moment between lockNow and the panel actually going dark.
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

    /**
     * A sleep Android ended badly switches the stored method to the film, visibly: the radio
     * moves to Black film and the sentence under it turns red, so the operator learns why "Turn
     * the screen off" stopped working and that it was not Muralis (decided 2026-09-08).
     * Written directly rather than through DarkWatch.setMethod, which would forget the very
     * record the red sentence is made of; the operator's next method change forgets it.
     */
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
     * The first unlock after a boot, when credential-encrypted storage becomes readable, and on a
     * device whose Keystore waits for the unlock, the secrets too. This service starts on
     * {@code LOCKED_BOOT_COMPLETED}, and a web admin started then may have found no TLS key it
     * could read (see {@code AdminCertificate.load}) and be closed, or not have started
     * at all because the admin password could not be read either. Neither changes the web admin's own settings, so the fingerprint check in
     * {@link #restartControllers} would see nothing to do: the fingerprint is dropped here to force
     * the one restart that matters. A web admin serving its own certificate because the uploaded
     * one could not be read yet is told to read it again instead, with no restart.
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
                // The uploaded certificate could not be read before the unlock; it can now.
                reloadAdminCertificate();
            }
            // Only once the controllers have started: before that, startControllersNow does it.
            if (startupGate == null || !startupGate.isPending()) {
                startFleetServer();
                refreshAnnouncement();
                // An ESPHome key the Keystore would not give before the unlock: read it now.
                if (EspHomeServer.keyUnreadable()) {
                    espHomeInputs = null;
                    restartEspHome(KioskConfig.load(KioskService.this));
                }
            }
        }
    };

    /**
     * Either edge of the screen is worth telling the smart home about at once, since
     * {@code display.source} follows it. Nothing is decided here: the broadcast is not evidence of
     * the screen's state, see {@link #beatWhileDark}, only a reason to publish the state that is.
     */
    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (Intent.ACTION_SCREEN_ON.equals(intent.getAction()) && sleepTestRunning) {
                // Going to sleep sends a SCREEN_ON too (the Lenovo, 2026-09-08), so the test
                // ends early only when the display is really on, read twice half a second apart.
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

    /** Consecutive 2-second samples with the screen interactive while a sleep is recorded. */
    private int interactiveSamplesWhileDark;

    /**
     * Sets the panel brightness by writing the system setting, not a per-window override.
     *
     * <p>Deliberate design, decided with the user 2026-08-19, and it is what makes the two controls
     * coherent: <b>the automatic-brightness switch alone decides whether the sensor or the operator
     * is in charge.</b> In manual mode this write is the level, and it sticks. In automatic mode
     * Android's own auto-brightness overwrites {@code SCREEN_BRIGHTNESS} at its next sensor update, so
     * a slider nudge is momentary and the sensor takes control back by itself.
     *
     * <p>The previous implementation set a per-window override, which outranked automatic mode
     * indefinitely. That created a third state where the checkbox said automatic while the panel was
     * pinned to a fixed level, and no label could make two controls that contradict each other clear.
     * Writing the system setting removes the state rather than describing it.
     *
     * <p>Needs the {@code WRITE_SETTINGS} app-op, the same one automatic brightness needs, and fails
     * soft without it.
     */
    @Override
    public String setBrightness(int percent) {
        return applyBrightness(this, percent);
    }

    /**
     * Writes the system brightness, or says why it could not. Static so the configuration screen
     * uses the identical path rather than a second implementation that can drift, the same way
     * {@link #applyAutoBrightness} is shared.
     *
     * @return null when applied, otherwise a reason fit to show or publish
     */
    static String applyBrightness(Context context, int percent) {
        if (!canWriteSystemSettings(context)) {
            Log.w(TAG, "Cannot set brightness: WRITE_SETTINGS has not been granted");
            return "brightness needs the WRITE_SETTINGS permission, which has not been granted";
        }
        if (isAutoBrightnessOn(context)) {
            // Refusing keeps the model the user chose on 2026-08-19 intact: the automatic-brightness
            // switch is the mode and nothing else is. Writing anyway would report a level the panel
            // is not showing, which is worse than saying no.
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
        // Stored but not shown while the escape combinations are not recorded (the first-start
        // wizard is up): nothing may cover the wizard before the way out exists, whichever
        // surface sent the page, a fleet's shared settings, MQTT or the web admin. The wizard
        // shows the stored page when it is done.
        if (KioskConfig.load(this).wayOutReady()
                && !KioskRuntimeState.wizardOnScreen()) {
            sendUiCommand("dashboard.url", -1, url);
        }
        // dashboard_url rides in the telemetry document, and the web admin calls this method
        // directly, bypassing the dispatcher wrapper that republishes after accepted commands.
        // Without this line a URL saved on the page stayed stale in the smart home for up to a
        // minute; same rule as setOrientation below. The dispatcher path publishes twice as a
        // result, which publishStateSoon's debounce coalesces.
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
        // Shown at once only while the dashboard shows cameras; otherwise kept for the next
        // time it does. As dashboard.url: not over the first-start screens either, which show
        // the dashboard when they are done.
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
        // The panel follows as it does any App lock change: over the app it comes forward, in
        // front it shows the new view and hands the lock-task allowlist the app or takes it away.
        // Not over the first-start screens, which show the dashboard when they are done.
        if (KioskConfig.load(this).wayOutReady()
                && !KioskRuntimeState.wizardOnScreen()) {
            sendUiCommand("applock.changed", -1, null);
        }
        publishTelemetrySoon(this);
        return null;
    }

    /**
     * Stores the orientation and tells the activity to turn.
     *
     * <p>The activity owns the window, so it has to be told; it reads the stored setting back
     * rather than trusting a value carried in the broadcast, so there is one source of truth.
     * Telemetry is republished immediately because this is applied outside the dispatcher's own
     * republish path, and without it the smart home would show the old value for up to a full
     * publish interval.
     *
     * @return false when "auto" is asked of a device with no accelerometer, before anything is
     *         stored, so a rejected command leaves no half-applied state behind
     */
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

    /**
     * @return false when sleep is asked of an install that is not the device owner, before
     *         anything is stored; see {@link DisplayOffPolicy}
     */
    @Override
    public boolean setDisplayOffMethod(String value) {
        if (DisplayOffPolicy.SLEEP.equals(value) && !isDeviceOwner(this)) {
            return false;
        }
        DarkWatch.setMethod(this, value);
        publishTelemetrySoon(this);
        return true;
    }

    /**
     * Stores one camera from either surface by the checks both share; a sign-in typed into the
     * address is taken out of it and stored as the camera's secret, and an empty password keeps
     * the stored one. {@code was} is the camera being edited, empty for a new one. Null when
     * saved, otherwise the reason.
     */
    static String saveCamera(Context context, String was, String typedName, String typedUrl,
            String typedFull, String typedUser, String typedPassword) {
        String name = typedName == null ? "" : typedName.trim();
        Object[] split = Cameras.splitLogin(typedUrl == null ? "" : typedUrl.trim());
        String url = (String) split[0];
        Cameras.Login inUrl = (Cameras.Login) split[1];
        // The bigger stream's address loses its sign-in the same way; the camera has one.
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
            // The main view follows its camera's new name.
            edit.dashboardCameras(name);
        }
        if (was != null && !was.isEmpty() && was.equalsIgnoreCase(KioskConfig.cameraBigOf(context))) {
            // So does the big tile of the camera view's layout.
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

    /**
     * A camera or group changed while cameras are the main view: the view is drawn again, so a
     * removed group stops streaming and a camera added to it appears.
     */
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

    /**
     * After a removal: the chosen dashboard cameras gone, the dashboard falls back to its page and
     * is drawn again, so a deleted camera never keeps streaming; otherwise as any camera change.
     */
    private static void dashboardCamerasRemoved(Context context, boolean chosen) {
        KioskService service = liveService();
        if (chosen && service != null) {
            service.sendUiCommand("dashboard.changed", -1, null);
        } else {
            cameraViewMayHaveChanged(context);
        }
    }

    /** Stores one group from either surface; null when saved, otherwise the reason. */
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

    /** What a camera's or a group's name shows, with each camera's sign-in; empty when unknown. */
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

    /** {@code camera.show}: a camera or a group at once, 30 seconds, the screen woken. */
    @Override
    public String cameraShow(String name, String show) {
        return showCamera(name, Automations.SHOW_FULLSCREEN.equals(show), Popup.DEFAULT_SECONDS,
                false);
    }

    /**
     * A camera or a group shown as a pop-up or full screen, for {@code seconds} (0 until
     * touched or closed), the screen woken first; null when shown, otherwise why not.
     */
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

    /**
     * {@code camera.trigger}: the camera's event, which runs the automations waiting for it or
     * for a group it is in (a group's own name runs the group's). Refused with the reason when
     * nothing ran: no such name, no automation waiting, or each one inside its "not again
     * within".
     */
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

    /**
     * Trusts the certificate waiting for an answer, from the panel or the web admin:
     * only that host and that fingerprint, only while it is the one waiting. Returns why not,
     * or null; the page is loaded again.
     */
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

    /** Forgets a trusted certificate: the next load of that host asks again. */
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

    /** The web admin saved the browser box: the page takes it, as after a command. */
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

    /**
     * Hands brightness to the ambient-light sensor, or takes it back.
     *
     * <p>Two halves, and both are needed: the system-wide
     * {@code SCREEN_BRIGHTNESS_MODE} decides whether Android tracks the sensor at all, and Muralis's
     * own per-window brightness override outranks it, so leaving a manual override in place would
     * silently defeat automatic mode. Enabling therefore clears the override; disabling restores the
     * last level the user asked for.
     *
     * @return false when there is no light sensor, so no state is touched and the caller is told
     */
    @Override
    public String setAutoBrightness(boolean enabled) {
        if (!hasLightSensor(this)) {
            return "this device has no ambient light sensor";
        }
        if (!applyAutoBrightness(this, enabled)) {
            // The sensor is there: the system setting was not written, the grant it needs.
            return "Muralis needs the \"Modify system settings\" permission to change the"
                    + " brightness";
        }
        // The activity owns the window override, so it has to be told to drop or restore it.
        sendUiCommand(enabled ? "display.auto_brightness_on" : "display.auto_brightness_off",
                -1, null);
        return null;
    }

    /**
     * Writes the system brightness mode. Shared by the remote command above and the on-device
     * configuration screen, which applies its own window override directly rather than going
     * through a broadcast to itself.
     *
     * @return false when there is no light sensor or the write was refused, so no caller reports a
     *         mode change that did not happen
     */
    static boolean applyAutoBrightness(Context context, boolean enabled) {
        if (!hasLightSensor(context)) {
            return false;
        }
        // Checked before the write, not just caught after it. SCREEN_BRIGHTNESS_MODE lives in
        // Settings.System, which needs WRITE_SETTINGS; unlike the Global/Secure namespaces there is
        // no device-owner setter for it, so device-owner status does not help here. The permission
        // is user-grantable through ACTION_MANAGE_WRITE_SETTINGS, and separating "cannot" from
        // "refused" is what lets the caller offer that screen instead of failing mutely.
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
            // WRITE_SETTINGS is user-grantable, so an app build that has not been granted it lands
            // here. Report the failure rather than claiming a mode change that did not happen.
            Log.w(TAG, "Could not change the brightness mode", denied);
            return false;
        }
        Log.i(TAG, "Automatic brightness " + (enabled ? "enabled" : "disabled"));
        return true;
    }

    /** The system brightness as a percentage, or -1 when it cannot be read. */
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

    /** Whether this app is the device owner, for the surfaces that have no service instance. */
    static boolean isDeviceOwner(Context context) {
        DevicePolicyManager policy = context.getSystemService(DevicePolicyManager.class);
        return policy != null && policy.isDeviceOwnerApp(context.getPackageName());
    }

    /** The device's boot counter, or -1 when unreadable; see DarkWatch for what it is for. */
    static int bootCount(Context context) {
        return Settings.Global.getInt(context.getContentResolver(), Settings.Global.BOOT_COUNT, -1);
    }

    /**
     * Whether a rule on this sensor cannot run while the panel sleeps: its test found it not
     * running, and this panel sleeps rather than darkening with the film, which keeps sensors
     * running. Said on the rule's row and in its editor, where it matters: "Wake by hand" on
     * such a panel fails without a word otherwise (2026-09-28).
     */
    static boolean stopsWhileAsleep(Context context, String sensorId) {
        Sensors.Def def = Sensors.byId(sensorId == null ? "" : sensorId);
        return def != null && def.androidType != 0
                && "silent".equals(KioskConfig.sensorOption(context, def.id + "_asleep", ""))
                && chooseDisplayOff(context).method == DisplayOffPolicy.Method.SLEEP;
    }

    /**
     * What {@code display.visual_off} would do right now, from the stored method and the facts
     * {@link DisplayOffPolicy} asks for, all read live: the cable and the allowlist can change
     * between one press and the next.
     */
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

    /** Whether a sleep that Android ended is on record, which paints the sentence red. */
    static boolean displayOffWarning(Context context) {
        return DarkWatch.stoppedAtMs(context) > 0;
    }

    /**
     * The one sentence the Display card, the web admin and the stats all show for the display-off
     * method in force, so the three surfaces describe one rule. Plain words on purpose: this is
     * read by whoever wonders why the panel is not going dark the way they expected.
     */
    static String describeDisplayOff(Context context) {
        if (displayOffWarning(context)) {
            // Short on purpose: what changed, why, whose fault it is not, and the way back.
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
                // Only reachable with the method still on automatic and a record present, which
                // the switch above prevents from now on; the red sentence covered it already.
            case TRUSTED:
            case CHOSEN:
            default:
                // No "a tap wakes it" on the film: the film view exists on the dashboard and
                // the parking page only, so on the configuration screen Display off dims the
                // panel to 1% with nothing to tap (seen on the tablet, 2026-09-08).
                return choice.method == DisplayOffPolicy.Method.SLEEP
                        ? "Display off turns the screen off. A remote wake or the power button "
                                + "turns the screen back on."
                        : "Display off shows a black film at minimum brightness.";
        }
    }

    /**
     * Whether the {@code WRITE_SETTINGS} app-op has been granted to this package.
     *
     * <p>Declared in the manifest but not granted by installing: it is an "special" app op the user
     * allows from Settings, or that {@code adb shell appops set <pkg> WRITE_SETTINGS allow} sets
     * directly, which is the practical route on a wall-mounted panel being provisioned over a cable.
     */
    static boolean canWriteSystemSettings(Context context) {
        return Settings.System.canWrite(context);
    }

    /**
     * Whether this device has a battery at all. A PoE wall panel, or a screen fed from its mains
     * adapter with the cell removed, reports {@code EXTRA_PRESENT} false, and everything a battery
     * reading would then say about it (0 %, "charging") is noise. A missing extra reads as present,
     * which is what every consumer tablet is.
     */
    static boolean hasBattery(Context context) {
        Intent state = context.registerReceiver(null,
                new android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        return state == null || state.getBooleanExtra(BatteryManager.EXTRA_PRESENT, true);
    }

    /** True when this hardware can measure ambient light at all. */
    static boolean hasLightSensor(Context context) {
        SensorManager sensors = context.getSystemService(SensorManager.class);
        return sensors != null && sensors.getDefaultSensor(Sensor.TYPE_LIGHT) != null;
    }

    /**
     * True when this hardware can tell which way up it is, which is what the "auto" orientation
     * follows. The same gate {@link #hasLightSensor} is for auto-brightness: a device without the
     * sensor is never offered the mode.
     */
    static boolean hasAccelerometer(Context context) {
        SensorManager sensors = context.getSystemService(SensorManager.class);
        return sensors != null && sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null;
    }

    /** Whether Android is currently tracking the light sensor. */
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
        // Deliberately no KioskConfig write: that is the whole difference from setDashboardUrl.
        sendUiCommand("dashboard.open_once", -1, url);
    }

    @Override
    public void showMainDashboard() {
        sendUiCommand("dashboard.open", -1, null);
    }

    /**
     * The dashboard asked by a person, from the web admin's Way out or the Fleet page
     * (panel.dashboard): as dashboard.open, and after Muralis left for the home screen it comes
     * back to the front. dashboard.open itself, which automations and the smart home send, never
     * wakes the panel nor pulls Muralis over someone working in the launcher.
     */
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

    /** Muralis back to the front, doing {@code uiCommand} there; false when Android refused. */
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
        // Same shape as setOrientation: persist, act, republish. reloadConfiguration rebinds or
        // stops the server through the same fingerprint path a save takes; note a caller on the
        // web admin itself hears "accepted" and then loses the surface it asked to lose.
        reloadConfiguration(this);
        publishTelemetrySoon(this);
    }

    /**
     * @return why Ambient cannot show, or null once the activity has been told to show
     *         it; the accepted-no-op shape is refused here the way {@link #publishTelemetry} does
     */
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
        // The rest is where the activity would have to drop the request on the floor: each is
        // answered here instead, so no caller hears "accepted" for Ambient nobody sees.
        if (KioskConfig.kioskStopped(this)) {
            return "the kiosk is stopped";
        }
        if (!KioskRuntimeState.dashboardAlive() || !KioskRuntimeState.activityInFront()) {
            return "Muralis is not on screen";
        }
        if (KioskRuntimeState.wizardOnScreen()) {
            return "the first-start wizard is on screen";
        }
        // The settings being open is no longer a refusal (it was "Muralis settings are open on
        // the panel" until 2026-09-24, the owner: "Preview should work anyway"): the activity shows
        // Ambient over the page as a preview, exactly what the settings page's own
        // Preview button does, and a touch brings the settings back. The recorder is different:
        // it is capturing taps against a clock, and Ambient would take them.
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

    /**
     * Makes the named playlist the one in use, or none when the name is empty.
     *
     * <p>By name because that is what the caller has: the MQTT select carries the names it
     * was told about, and an id means nothing to anyone. An unknown name is refused with the names
     * that do exist, so a fleet operator who mistypes one is told what to type instead.
     */
    @Override
    public String setScreensaverPlaylist(String name) {
        PictureLibrary library = PictureLibrary.get(this);
        String asked = name == null ? "" : name.trim();
        // Under the library's lock with the web admin's and the panel's edits, so a tick in the
        // browser cannot store a copy that undoes this switch (review of 2026-09-19).
        String refusal = library.editPlaylists(document -> {
            String wanted = asked;
            PlaylistDocument.Playlist named = wanted.isEmpty() ? null : document.byName(wanted);
            // The MQTT select's own "no playlist" option is the words No playlist, because a
            // select cannot hold an empty option, so the word has to mean what the entity says
            // it means or clearing the playlist from a card is refused (measured over MQTT
            // 2026-09-10). A playlist actually called "No playlist" still wins, which is why the lookup
            // comes first.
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

    /** The panel's sensors; built in onCreate, dropped in onDestroy. */
    private Sensors sensors;
    private Automations.Engine automations;
    private IntegrationRunner integrations;
    private Beacons beacons;
    private Microphone microphone;
    private PanelCamera camera;
    static final String ACTION_TAG_READ = "org.spazio17.muralis.TAG_READ";
    static final String EXTRA_TAG_ID = "tag_id";
    static final String EXTRA_TAG_CONTENT = "tag_content";

    /**
     * The activity's reader mode saw a tag: the chip's id, and the tag's text and addresses.
     * The reading, the automations, MQTT.
     */
    static void tagReadSoon(Context context, String chipId, String content) {
        Intent intent = new Intent(context, KioskService.class);
        intent.setAction(ACTION_TAG_READ);
        intent.putExtra(EXTRA_TAG_ID, chipId);
        intent.putExtra(EXTRA_TAG_CONTENT, content);
        context.startService(intent);
    }

    /**
     * One tag, as a smart-home companion app reports it: the tag id a tag in the companion app's
     * format carries, else the chip's id; the tag's text and addresses ride along.
     */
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
        // The id, and the content's length only: a tag can carry anything.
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

    /**
     * The one thread every rule's actions run on, in order; a Wait is a task scheduled on it.
     * Shut down with the service, which drops whatever was still waiting.
     */
    private final java.util.concurrent.ScheduledExecutorService rulesThread =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(
                    task -> new Thread(task, "MuralisRules"));

    /** The engine's Scheduler: {@code task} on the rules thread after {@code delayMs}. */
    private void scheduleRuleStep(long delayMs, Runnable task) {
        try {
            rulesThread.schedule(task, delayMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.RejectedExecutionException stopped) {
            // The service is going: the rest of the rule is dropped with it.
        }
    }

    /** Counts while the device sleeps, so a Wait the panel slept through is seen as late. */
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

    /** Runs one action of an automation, on the rules thread; the engine decided it is due. */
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
                // The action's own time and chime; a pop-up always wakes the screen.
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
                // To the channels the fleet's alerts use, never quieted: a person's own rule.
                // Judged when it runs: a rule made with Pro stays after Pro lapses.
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

    /** A moment after motion, so the frame published is one with the movement in it. */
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

    /** How long the test while asleep keeps the panel asleep. */
    private static final long SLEEP_TEST_MS = 20_000;
    /** When, into the sleep, the sensor is registered again; see Sensors.reRegister. */
    private static final long SLEEP_TEST_ASK_MS = 3_000;
    /**
     * How long after the registration the reading is taken as the one to beat: a sensor
     * answers a registration with a fresh sample, and a light sensor's fresh sample differs
     * from the last by a lux or two, which read as "Active" with nobody touching it (the
     * tablet, 2026-09-28). Only a change after this counts.
     */
    private static final long SLEEP_TEST_SETTLE_MS = 1_500;
    private volatile boolean sleepTestRunning;
    private final Handler sleepTestHandler = new Handler(Looper.getMainLooper());

    /** The screen came on before the test's 20 s: whatever the sensor said, it said awake. */
    private void endSleepTestEarly() {
        if (!sleepTestRunning) {
            return;
        }
        sleepTestRunning = false;
        sleepTestHandler.removeCallbacksAndMessages(null);
        Log.i(TAG, "Test while asleep ended early: the panel woke");
        sendUiCommand("sensors.redraw", -1, null);
    }

    /**
     * Puts the panel to sleep for {@link #SLEEP_TEST_MS} and notes whether the sensor reported
     * meanwhile: some devices stop every sensor an app holds while the display sleeps (the
     * Huawei MediaPad, measured 2026-09-27), and no rule can wake such a panel. Measured on
     * the device rather than guessed, and told on the sensor's row.
     */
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
        // Registered again a few seconds in, so a sensor that samples on registration gets a
        // chance to say something. The verdict needs a value that differs from the one before
        // the sleep: the MediaPad answers a registration with the value it already had and
        // reports no change while asleep (measured 2026-09-27), and a repeated value is no
        // proof of a sensor watching. A live on-change sensor needs the hand the screen asks
        // for; a continuous one differs on its own.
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
            // With the numbers, so a verdict can be checked in the log: the reading to beat,
            // the last one, and when it came.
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

    /**
     * The same, counting only the packets heard from {@code sinceMs} on, with what a kept step
     * did written into {@code outcome}; see Beacons.
     */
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

    /** Coalesces a burst of changes of state into one publish; a hand is slower than this. */
    private static final long SENSOR_EDGE_DELAY_MS = 100L;

    /**
     * A sensor changed state (near, moving): the block the rows read is published now, the
     * panel repaints its readings, and the broker gets the state document, instead of the next
     * two-second tick and the next telemetry interval. Changes of state only: a light or a
     * sound level that moves all the time stays on the periodic publish, so a broker is not
     * sent a document for every flicker.
     */
    private void sensorEdge() {
        Handler handler = telemetryHandler;
        if (handler == null) {
            return;
        }
        handler.removeCallbacks(sensorEdgeTask);
        handler.postDelayed(sensorEdgeTask, SENSOR_EDGE_DELAY_MS);
    }

    /**
     * At most this often the rows hear of a reading that moves all the time: as often as the
     * surfaces show one (Sensors.SHOWN_EVERY_MS).
     */
    private static final long SENSOR_READING_EVERY_MS = Sensors.SHOWN_EVERY_MS;
    private volatile boolean sensorReadingPending;

    /**
     * A reading that moves all the time moved (light, pressure): the rows repaint within a
     * quarter of a second while a settings screen is on the panel, and only then; nothing goes
     * to the broker, which keeps the periodic publish for these.
     */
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
            // A picture of the room goes to the broker, retained, only where "Picture to MQTT"
            // is on, as the privacy text says; the button is announced only then too (review,
            // 2026-10-01).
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
        // When MQTT runs, the picture goes to the broker retained, like the camera's; without
        // a broker the capture itself is the whole command, so nothing is refused here.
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

    /**
     * Identify: the panel's name drawn over its screen by the activity (the same broadcast
     * every other order takes), so a person standing in front of several walls can tell which
     * is which; shown only, never said (2026-10-14). Refused like a capture when no
     * window of this app is in front.
     */
    @Override
    public String identify() {
        if (!KioskRuntimeState.activityInFront() && !AppLock.appUp) {
            return SCREEN_NOT_SHOWING;
        }
        sendUiCommand("panel.identify", -1, null);
        return null;
    }

    /**
     * The settings on the glass, asked from the web admin, the Fleet page, the API or MQTT,
     * without the corner taps: Muralis comes back to the front for them after it left for the
     * home screen.
     */
    @Override
    public String openSettings() {
        wakeDisplay();
        if (KioskRuntimeState.activityInFront() || AppLock.appUp) {
            sendUiCommand("panel.settings", -1, null);
            return null;
        }
        // Left for the home screen, or in the background: Muralis comes back to the front with
        // its settings.
        return bringForward("panel.settings") ? null : "Muralis could not come to the front";
    }

    /** The device's home screen, as the second combination leads there; see openSettings. */
    @Override
    public String leaveForHomeScreen() {
        if (!KioskRuntimeState.activityInFront() && !AppLock.appUp) {
            return SCREEN_NOT_SHOWING;
        }
        wakeDisplay();
        sendUiCommand("panel.home_screen", -1, null);
        return null;
    }

    /** The long side of the broker's copy of the screen, in pixels; see {@link #forBroker}. */
    private static final int BROKER_PICTURE_SIDE = 1280;

    /**
     * The broker's copy of a capture: a JPEG at the camera's quality, the long side at most
     * {@link #BROKER_PICTURE_SIDE}, because the full PNG of a photo on Ambient runs past
     * 2 MB and Mosquitto since 2.1 drops the connection of a client whose packet exceeds its
     * default max_packet_size of 2,000,000 bytes (measured: both test panels were cut off and
     * nothing arrived). The web admin's route keeps the full PNG. Null when the picture could
     * not be decoded or there was no memory for it.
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

    /** A capture of the screen: the PNG, or the reason there is none. */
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

    /** The refusal when no window of this app is on the glass: another app, the launcher. */
    static final String SCREEN_NOT_SHOWING = "Muralis is not on the panel's screen";
    /** The refusal when the display is off: there is nothing on the glass to show. */
    static final String DISPLAY_OFF = "Display off";
    /** How long a capture may take before the asker is answered without one. */
    private static final long SCREENSHOT_TIMEOUT_MS = 5_000L;
    private final Object screenshotLock = new Object();
    /** The capture under way, which every request arriving meanwhile shares. */
    private java.util.concurrent.CompletableFuture<byte[]> screenshotInFlight;

    /**
     * The panel's window as the wall shows it, whichever layer is up: the page, Ambient,
     * the parking screen or the black film. The activity owns the window, so this leaves a
     * request in {@link KioskRuntimeState} and asks over the UI_CONTROL broadcast, the way every
     * other order reaches it, then waits for the answer. One capture at a time: a request that
     * arrives while one runs waits for the same picture rather than starting a second copy.
     * Never a stale picture: with no activity in front the answer is a refusal.
     */
    Screenshot captureScreen() {
        // The display off, the commonest reason there is no picture, said as such (2026-10-28).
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
            // Closed here, so the next request starts a capture of its own instead of waiting on
            // one the activity never answered (it was paused or destroyed between the check above
            // and the broadcast); an answer arriving later lands on a completed future, harmlessly.
            KioskRuntimeState.takeScreenshotRequest();
            capture.completeExceptionally(new IllegalStateException(SCREEN_NOT_SHOWING));
            return Screenshot.refused(SCREEN_NOT_SHOWING);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return Screenshot.refused(SCREEN_NOT_SHOWING);
        }
    }

    /** The name the web admin's download gets, the device id and the minute in it. */
    String diagnosticsFileName() {
        String stamp = new java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.ROOT)
                .format(new java.util.Date());
        return "muralis-diagnostics-" + KioskConfig.deviceIdOf(this) + "-" + stamp + ".txt";
    }

    /**
     * The diagnostics file, plain text, from what the app already knows: the version and the
     * build, the device, every permission the manifest declares with whether it is granted, the
     * status document as the web admin has it (no password, join code or webhook, and every
     * address cut to scheme, host and path), the counters of
     * {@link KioskRuntimeState} and the app's own log. Built on request and never stored or sent
     * anywhere by the app; whoever holds the admin password downloads it.
     */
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
        // The three kinds of window the app draws into; see CLAUDE.md, Platform.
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
        // The status as the web admin has it, less what is a key in itself (an open join code, a
        // webhook address) and with every address cut to scheme, host and path, so a camera's or
        // a page's user, password or token does not leave in a file meant for a support mail.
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

    /** " (12 min ago)" for an age, or nothing while there is none. */
    private static String ago(long agoMs) {
        if (agoMs < 0) {
            return "";
        }
        long minutes = agoMs / 60_000L;
        return minutes < 1 ? " (" + (agoMs / 1000L) + " s ago)"
                : minutes < 120 ? " (" + minutes + " min ago)"
                : " (" + (minutes / 60) + " h ago)";
    }

    /** The browser engine's package and version, the one fact a strange-looking page needs. */
    private static String webViewProvider() {
        try {
            android.content.pm.PackageInfo provider =
                    android.webkit.WebView.getCurrentWebViewPackage();
            return provider == null ? "unknown" : provider.packageName + " " + provider.versionName;
        } catch (RuntimeException unavailable) {
            return "unknown";
        }
    }

    /** The camera, for the web admin's stream and snapshot. */
    PanelCamera camera() {
        return camera;
    }

    Beacons beacons() {
        return beacons;
    }

    /** The live service, for a screen that needs what only the service holds (the beacons). */
    private static volatile KioskService live;

    /** The live service, for the panel's calibration steps; null while it is not running. */
    static KioskService liveService() {
        return live;
    }

    /** The running integrations, for values the fleet passes on; null while not running. */
    static IntegrationRunner integrationsOf() {
        KioskService service = live;
        return service == null ? null : service.integrations;
    }

    static Beacons beaconsOf(Context context) {
        KioskService service = live;
        return service == null ? null : service.beacons;
    }

    /**
     * The web admin serves the certificate now chosen, after the panel's settings changed the
     * choice or deleted the upload, and at the first unlock when the upload could not be read
     * before it (unlockReceiver); see {@link HttpAdminServer#reloadCertificate}. Off the caller's
     * thread, since reading the key is a Keystore round trip.
     */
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

    /** Why a sensor's switch cannot be set so, or null when it can. */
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

    /** A settings surface changed a sensor's switch: re-register and publish. */
    static void refreshSensorsSoon(Context context) {
        Intent intent = new Intent(context, KioskService.class);
        intent.setAction(ACTION_REFRESH_SENSORS);
        context.startService(intent);
    }

    static final String ACTION_REFRESH_SENSORS = "org.spazio17.muralis.REFRESH_SENSORS";

    static final String ACTION_REFRESH_INTEGRATIONS = "org.spazio17.muralis.REFRESH_INTEGRATIONS";
    static final String EXTRA_INTEGRATION_RENEWED = "renewed";

    /**
     * A settings surface changed the stored integrations: the runner reads them again, and an
     * instance whose secrets were replaced asks its service at once.
     */
    static void refreshIntegrationsSoon(Context context, String renewedInstance) {
        Intent intent = new Intent(context, KioskService.class);
        intent.setAction(ACTION_REFRESH_INTEGRATIONS);
        if (renewedInstance != null) {
            intent.putExtra(EXTRA_INTEGRATION_RENEWED, renewedInstance);
        }
        context.startService(intent);
    }

    /** The sensors' readings and the rules, where the panel, the web page and discovery read them. */
    private void publishSensorBlock() {
        Sensors hub = sensors;
        KioskRuntimeState.publishSensors(hub == null ? new org.json.JSONObject() : hub.snapshot());
        KioskRuntimeState.publishAutomations(Automations.statusJson(
                automations == null ? Automations.defaults() : automations.rules()));
    }

    /**
     * Re-reads the stored switches and settings: on every tick, and at once for a change made
     * on a settings surface. Always on the telemetry thread (a web or MQTT worker and the main
     * thread post to it), so two surfaces changing switches at once cannot run it side by side,
     * and a stop that waits for a thread never waits on the main thread (review, 2026-10-01).
     * Inline only before the telemetry thread exists, at start, so the first discovery sees
     * the stored switches.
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
            // Reader mode belongs to the activity; told once per change, whichever surface
            // flipped the switch.
            nfcApplied = nfcOn;
            sendUiCommand("sensors.nfc", -1, null);
        }
        publishSensorBlock();
    }

    /** The NFC switch as last told to the activity; see refreshSensors. */
    private Boolean nfcApplied;

    /** The foreground service types in force; see {@link #refreshForegroundTypes}. */
    private int foregroundTypesNow;
    /** Logged once per refusal, not on every tick. */
    private boolean foregroundTypesRefused;

    private static int baseForegroundType() {
        return android.os.Build.VERSION.SDK_INT >= 34
                ? android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE : 0;
    }

    /**
     * Adds the camera and microphone foreground types while those sensors are on, and drops
     * them when they go off: from Android 11 a stopped activity may use either only through a
     * foreground service of that type, so without this a panel whose screen is off loses its
     * camera ("disabled by policy", the Pixel, 2026-09-27) and hears silence. Android refuses
     * the types to an app in the background; the activity asks again when it comes to the
     * front, which is where the switches are flipped anyway.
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
            // The Bluetooth scan counts as location use: with this type held, "while using the
            // app" location is enough for the scan to run with the display off
            // (2026-10-01, in place of the background location permission).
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

    /** The activity came to the front: the types Android refused in the background may pass now. */
    static void foregroundTypesSoon(Context context) {
        KioskService service = live;
        if (service != null) {
            service.foregroundTypesRefused = false;
            service.foregroundTypesNow = -1;
            new Handler(Looper.getMainLooper()).post(service::refreshForegroundTypes);
        }
    }

    /** Whether the last refresh had the camera's pictures going to the broker; see clearPicture. */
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

    /**
     * Plays a sound from a URL on the media stream, what Fully's playSound and Dashie's audio
     * commands do: a doorbell, a chime, a spoken file made elsewhere. One player at a time;
     * a new URL replaces what is playing, null stops it.
     */
    @Override
    public synchronized String playAudio(String url) {
        stopAudio();
        if (url == null) {
            return null;
        }
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            return "url must start with http:// or https://";
        }
        // Two sounds never play at once: this one replaces what the network speaker plays,
        // as the speaker's stops this one (NetworkSpeaker's beforeSound).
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
                // Stopped before it was prepared: releasing is all that is needed.
            }
            player.release();
            player = null;
        }
    }

    /**
     * Speaks through the device's own text-to-speech engine, the way Fully's textToSpeech does.
     *
     * <p>The engine is reached through the manifest's {@code queries} entry for
     * {@code TTS_SERVICE}, which an app targeting Android 11 or later needs to see one at all.
     * Where none exists, Android calls the listener with ERROR from inside the constructor,
     * before the engine is assigned: the listener only notes it, and this shuts the engine
     * down once the constructor returns and says so. One engine is asked at a time; one that
     * never answers is let go after {@link #SPEECH_START_MS}, so "not ready" does not last
     * until the service restarts (review, 2026-10-01). The engine refuses a sentence longer
     * than {@code getMaxSpeechInputLength()}, and so does this, rather than accepting and
     * saying nothing.
     */
    @Override
    public synchronized String say(String text) {
        if (text.length() > android.speech.tts.TextToSpeech.getMaxSpeechInputLength()) {
            return "the sentence is longer than the speech engine takes ("
                    + android.speech.tts.TextToSpeech.getMaxSpeechInputLength() + " characters)";
        }
        if (speech == null) {
            if (speechStarting != null) {
                // One engine at a time: a second request while the first is starting is told
                // so, rather than starting a second engine that speaks too and is never shut
                // down (review, 2026-10-01).
                return "the text-to-speech engine is not ready";
            }
            final android.speech.tts.TextToSpeech[] engine = new android.speech.tts.TextToSpeech[1];
            final boolean[] failedAtOnce = {false};
            engine[0] = new android.speech.tts.TextToSpeech(this, status -> {
                synchronized (KioskService.this) {
                    // Where no engine exists Android calls this inside the constructor, before
                    // engine[0] is set: noted, and handled after the constructor returns.
                    if (engine[0] == null) {
                        failedAtOnce[0] = true;
                        return;
                    }
                    // An engine let go meanwhile is no longer this one.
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
                        // Let go, so the next call asks the engine again rather than
                        // answering "not ready" until the service restarts.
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

    /** Numbers each sentence, so only the end of the latest plays the speaker on again. */
    private int sentences;
    /** The sentence after which the network speaker plays on, or null when it paused nothing. */
    private String resumeAfter;

    /**
     * Speaks on the ready engine. What the network speaker plays pauses for the sentence and
     * plays on when it ends, as a smart speaker does for an announcement; a played sound is
     * stopped instead, since it is the panel's own and short. Caller holds this service's lock.
     */
    private void speakNow(String text) {
        NetworkSpeaker speaker = networkSpeaker;
        String id = "muralis-say-" + (++sentences);
        resumeAfter = speaker != null && speaker.pauseForSpeech() ? id : null;
        speech.speak(text, android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, id);
    }

    /**
     * The engine's word that a sentence ended, however it ended. A sentence cut off by the next
     * one ends too: only the latest one's end plays the speaker on.
     */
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

    /** How long an engine has to answer before it is let go. */
    private static final long SPEECH_START_MS = 10_000;

    /** The engine asked for and not yet answered; see say. */
    private android.speech.tts.TextToSpeech speechStarting;

    /** Lets the speech engine go with the service: a connection to it leaked per restart. */
    /**
     * The fleet's Speakers card asks a panel to say, play, stop or set its volume, or switches its
     * network speaker. Only a panel whose network speaker is switched on takes sound (Juri,
     * 2026-10-22): the switch is the person's yes to being a speaker. Null when done, else why
     * not; runs now or never, nothing waits to be played later.
     */
    synchronized String speakerAction(String action, String value) {
        if ("switch".equals(action)) {
            if (!FleetServer.profileSource("speaker").isEmpty()) {
                // A shared section: one panel's switch would change every panel that shares it.
                return "the network speaker follows the fleet's shared setting; change the setting there";
            }
            return setNetworkSpeaker(this, "on".equals(value));
        }
        // Stop always: it plays nothing, and a sound started another way stops too.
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

    /** This panel as a speaker, for the fleet's Speakers card: on, playing, volume in percent. */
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
            // The controller object always exists once the service is up; null means the command
            // arrived over HTTP before startControllersNow ran. With no broker configured the
            // controller exists too, but its client never does, which publishProblem reports.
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
        // Capability is checked here, before the delay, so the caller gets a truthful answer in its
        // HTTP response or MQTT command result rather than silence two seconds later. The delay
        // exists so that response can actually be delivered before the device goes down.
        DevicePolicyManager policy = getSystemService(DevicePolicyManager.class);
        if (policy == null || !policy.isDeviceOwnerApp(getPackageName())) {
            Log.w(TAG, "Refusing system.reboot: not device owner");
            return false;
        }
        new Handler(Looper.getMainLooper()).postDelayed(this::performReboot,
                REMOTE_POWER_DELAY_MS);
        return true;
    }

    /**
     * Device-owner reboot, and nothing else.
     *
     * <p>The privileged build tried {@link DevicePolicyManager#reboot} first and fell back to
     * {@code PowerManager.reboot}. The fallback is gone: it needs the signature {@code REBOOT}
     * permission, which this build does not declare and could not be granted, so it could only ever
     * throw. {@code DevicePolicyManager.reboot} needs only device-owner status, which an ordinary
     * Play-Store-installed app can be granted out of band, and is API 24 so it works on the API 26
     * MediaPad.
     *
     * <p>{@link #reboot()} has already confirmed device-owner status before this runs, so reaching
     * here without it means the status was lost in the two-second window, which is worth a warning
     * rather than a crash.
     */
    private void performReboot() {
        DevicePolicyManager policy = getSystemService(DevicePolicyManager.class);
        if (policy == null || !policy.isDeviceOwnerApp(getPackageName())) {
            Log.w(TAG, "Device-owner status lost before the reboot could be issued");
            return;
        }
        try {
            policy.reboot(KioskDeviceAdminReceiver.componentName(this));
        } catch (SecurityException | IllegalStateException refused) {
            // IllegalStateException is documented for an ongoing call. Either way the panel stays up,
            // which is the right failure for a remote command.
            Log.w(TAG, "Device-owner reboot refused", refused);
        }
    }

    /**
     * A settings file was applied: the panel takes every part of it at once, the page, App lock,
     * the browser options, the trusted certificates and the status light, as it would after a
     * change on any surface; MQTT, the web admin and the fleet follow reloadConfiguration.
     */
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

    /** App lock's choice changed outside the panel's own page: the panel follows at once. */
    static void appLockChanged() {
        KioskService service = liveService();
        if (service != null) {
            service.sendUiCommand("applock.changed", -1, null);
        }
    }

    private void sendUiCommand(String command, int brightnessPercent, String url) {
        sendUiCommand(command, brightnessPercent, url, null);
    }

    /** {@code display.visual_off} with the method the service chose; see KioskActions. */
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
        // With the permission, so the receiver may demand it; see KioskActions.PERMISSION_UI_CONTROL
        // for why package-scoping alone was not enough on API 26.
        sendBroadcast(intent, KioskActions.PERMISSION_UI_CONTROL);
    }

    /**
     * Wakes the panel without {@code DEVICE_POWER}.
     *
     * <p>The privileged build called {@code PowerManager.wakeUp}, which needs the signature
     * {@code DEVICE_POWER} permission and whose {@code WAKE_REASON_APPLICATION} constant is not in
     * the public SDK at all. The first unprivileged replacement was {@code FLAG_TURN_SCREEN_ON} on
     * the activity window, brought forward by a {@code startActivity} from here. That shape had two
     * costs: background-activity-launch restrictions (API 29+) could refuse the launch, and the
     * flag had to sit on the window permanently, which made every relaunch of the activity turn the
     * screen on, the nightly restart above all (see {@code KioskActivity.showWhenLocked()}).
     *
     * <p>A timed wake lock with {@link PowerManager#ACQUIRE_CAUSES_WAKEUP} has neither cost: it
     * needs only {@code WAKE_LOCK}, which the manifest already holds, and it fires from a service
     * with nothing to bring forward. {@code SCREEN_BRIGHT_WAKE_LOCK} is deprecated since API 13 but
     * present and functional on every level this app supports. The lock is timed rather than held:
     * once the screen is on, the activity's own {@code FLAG_KEEP_SCREEN_ON} takes over, the same
     * regime as a screen switched on at the power button. The {@code display.wake} broadcast that
     * follows in {@link #displayWake()} is what clears any visual-off overlay.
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
