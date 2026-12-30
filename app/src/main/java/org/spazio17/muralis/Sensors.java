/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import android.content.Context;
import android.content.pm.PackageManager;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.media.AudioManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

final class Sensors implements SensorEventListener {
    private static final String TAG = "MuralisSensors";

    static final String SENSOR = "sensor";
    static final String BINARY = "binary_sensor";

    enum Kind {
        SWITCH,
        PERMISSION,
        PANEL
    }

    static final class Def {
        final String id;
        final String name;
        final String platform;
        final String deviceClass;
        final String unit;
        final String stateClass;
        final int androidType;
        final Kind kind;
        final boolean page;
        final String glyph;

        Def(String id, String name, String platform, String deviceClass, String unit,
                String stateClass, int androidType, Kind kind, boolean page, String glyph) {
            this.id = id;
            this.name = name;
            this.platform = platform;
            this.deviceClass = deviceClass;
            this.unit = unit;
            this.stateClass = stateClass;
            this.androidType = androidType;
            this.kind = kind;
            this.page = page;
            this.glyph = glyph;
        }
    }

    static final Def AUDIO = new Def("media_playing", "Media playing", SENSOR, "enum", null,
            null, 0, Kind.SWITCH, false, "audio");
    static final Def BATTERY = new Def("battery", "Battery", SENSOR, "battery", "%",
            "measurement", 0, Kind.PANEL, false, "battery");
    static final Def BLUETOOTH = new Def("bluetooth_beacons", "Bluetooth beacons", SENSOR, null, null,
            "measurement", 0, Kind.PERMISSION, true, "bluetooth");
    static final Def CAMERA = new Def("camera_motion", "Camera motion", BINARY, "motion", null,
            null, 0, Kind.PERMISSION, true, "camera");
    static final Def DISPLAY = new Def("display", "Display", BINARY, null, null, null, 0,
            Kind.PANEL, false, "display");
    static final Def HUMIDITY = new Def("humidity", "Humidity", SENSOR, "humidity", "%",
            "measurement", Sensor.TYPE_RELATIVE_HUMIDITY, Kind.SWITCH, true, "humidity");
    static final Def LIGHT = new Def("illuminance", "Illuminance", SENSOR, "illuminance", "lx",
            "measurement", Sensor.TYPE_LIGHT, Kind.SWITCH, true, "light");
    static final Def MEMORY = new Def("memory", "Memory", SENSOR, null, "%", "measurement", 0,
            Kind.PANEL, false, "memory");
    static final Def MICROPHONE = new Def("sound_level", "Sound level", SENSOR, null, "%",
            "measurement", 0, Kind.PERMISSION, true, "microphone");
    static final Def MOVEMENT = new Def("device_movement", "Device movement", BINARY, "moving",
            null, null, Sensor.TYPE_ACCELEROMETER, Kind.SWITCH, true, "movement");
    static final Def NETWORK = new Def("network", "Network", SENSOR, "enum", null, null, 0,
            Kind.PANEL, false, "network");
    static final Def NFC = new Def("nfc_tag", "NFC tag", SENSOR, null, null, null, 0, Kind.SWITCH, true,
            "nfc");
    static final Def POWER = new Def("power", "Power", SENSOR, "enum", null, null, 0,
            Kind.PANEL, false, "power");
    static final Def PRESSURE = new Def("pressure", "Pressure", SENSOR, "atmospheric_pressure",
            "hPa", "measurement", Sensor.TYPE_PRESSURE, Kind.SWITCH, true, "pressure");
    static final Def PROCESSOR = new Def("processor", "Processor", SENSOR, null, "%",
            "measurement", 0, Kind.PANEL, false, "processor");
    static final Def PROXIMITY = new Def("proximity", "Proximity", SENSOR, "distance", "cm",
            "measurement", Sensor.TYPE_PROXIMITY, Kind.SWITCH, true, "proximity");
    static final Def SCREENSAVER = new Def("ambient", "Ambient", BINARY, "running", null,
            null, 0, Kind.PANEL, false, "ambient");
    static final Def TEMPERATURE = new Def("temperature", "Temperature", SENSOR,
            "temperature", "°C", "measurement", Sensor.TYPE_AMBIENT_TEMPERATURE, Kind.SWITCH,
            true, "temperature");

    static final List<Def> ALL = Collections.unmodifiableList(Arrays.asList(
            SCREENSAVER, TEMPERATURE, AUDIO, BATTERY, BLUETOOTH, CAMERA, DISPLAY, HUMIDITY, LIGHT,
            MEMORY, MICROPHONE, MOVEMENT, NETWORK, NFC, POWER, PRESSURE, PROCESSOR, PROXIMITY));

    interface Reading {
        void fill(JSONObject one) throws JSONException;

        Automations.Sample sample();

        /**
         * The two-second poll would miss a short sound. A reading that tells feeds the engine
         * itself and is left out of the poll.
         */
        default void onSample(Runnable listener) {
        }

        default boolean feedsItself() {
            return false;
        }

        /**
         * The beacons seed "none in reach", so the first beacon heard fires "in reach" and does not
         * become the seed.
         */
        default Automations.Sample seedSample() {
            return null;
        }
    }

    private final Context context;
    private final SensorManager manager;
    private final Automations.Engine engine;
    private final Map<String, Float> readings = new HashMap<>();
    private final Map<String, Float> shown = new HashMap<>();
    private final Map<String, Long> shownAtMs = new HashMap<>();
    static final long SHOWN_EVERY_MS = 3_000L;

    /**
     * Some drivers never move the first value, Android's distance, so a calibrated panel reads the
     * value that moves under a hand.
     */
    static final class Calibration {
        final int slot;
        final float threshold;
        final boolean nearHigh;

        Calibration(int slot, float threshold, boolean nearHigh) {
            this.slot = slot;
            this.threshold = threshold;
            this.nearHigh = nearHigh;
        }

        boolean near(float[] values) {
            if (slot >= values.length) {
                return false;
            }
            return nearHigh ? values[slot] > threshold : values[slot] < threshold;
        }

        static Calibration of(Context context) {
            int slot = KioskConfig.sensorOptionInt(context, "proximity_slot", -1);
            if (slot < 0) {
                return null;
            }
            try {
                return new Calibration(slot, Float.parseFloat(
                        KioskConfig.sensorOption(context, "proximity_threshold", "")),
                        KioskConfig.sensorOptionOn(context, "proximity_near_high", false));
            } catch (NumberFormatException broken) {
                return null;
            }
        }

        static Calibration derive(float[] covered, float[] clear) {
            int best = -1;
            float bestRelative = 0;
            for (int slot = 0; slot < Math.min(covered.length, clear.length); slot++) {
                float gap = Math.abs(covered[slot] - clear[slot]);
                float scale = Math.max(Math.max(Math.abs(covered[slot]), Math.abs(clear[slot])),
                        0.001f);
                float relative = gap / scale;
                if (relative > bestRelative) {
                    bestRelative = relative;
                    best = slot;
                }
            }
            if (best < 0 || bestRelative < 0.2f) {
                return null;
            }
            return new Calibration(best, (covered[best] + clear[best]) / 2,
                    covered[best] > clear[best]);
        }
    }

    private final Map<String, Long> lastEventAt = new HashMap<>();
    private final Map<String, float[]> lastValues = new HashMap<>();

    float[] lastValues(String id) {
        synchronized (this) {
            float[] values = lastValues.get(id);
            return values == null ? null : values.clone();
        }
    }

    /**
     * Not the whole event: a driver may answer a registration with a different count in an
     * undefined slot, which is no sensor watching.
     */
    boolean readingMovedSince(Def def, float[] before) {
        float[] after = lastValues(def.id);
        if (after == null || before == null) {
            return after != null;
        }
        Calibration calibration = def == PROXIMITY ? proximityCalibration : null;
        int slot = calibration == null ? 0 : calibration.slot;
        if (slot >= after.length || slot >= before.length) {
            return false;
        }
        return after[slot] != before[slot];
    }

    long lastEventAt(String id) {
        synchronized (this) {
            Long at = lastEventAt.get(id);
            return at == null ? 0 : at;
        }
    }

    private void noteEvent(Def def, float[] values) {
        synchronized (this) {
            lastEventAt.put(def.id, SystemClock.elapsedRealtime());
            lastValues.put(def.id, values.clone());
        }
    }

    private volatile Calibration proximityCalibration;
    private final java.util.ArrayDeque<float[]> proximityRecent = new java.util.ArrayDeque<>();
    private static final int PROXIMITY_RECENT_MAX = 64;
    private static final long RECENT_MS = 4_000;
    private final Map<String, Boolean> registered = new HashMap<>();
    private float lastMagnitude = Float.NaN;
    // Far in the past, not minus the hold: elapsed time is small right after a boot, and would read
    // as "Moving".
    private volatile long movedAtMs = Long.MIN_VALUE / 2;
    private volatile boolean near;
    private String lastTag = "";
    private String lastTagContent = "";
    private long lastTagAtMs;

    /**
     * Home Assistant's companion app writes the address https://www.home-assistant.io/tag/<tag id>,
     * so a tag works the same held to a phone or to the panel.
     */
    static String homeAssistantTagId(String content) {
        if (content == null) {
            return null;
        }
        java.util.regex.Matcher found = java.util.regex.Pattern
                .compile("https?://www\\.home-assistant\\.io/tag/([0-9A-Za-z_-]{1,64})")
                .matcher(content);
        return found.find() ? found.group(1) : null;
    }
    private final Map<String, Reading> sources = new HashMap<>();
    private volatile Runnable onEdge;
    private volatile Runnable onReading;
    private boolean wasMoving;

    void onEdge(Runnable listener) {
        onEdge = listener;
    }

    void onReading(Runnable listener) {
        onReading = listener;
    }

    private void edge() {
        Runnable listener = onEdge;
        if (listener != null) {
            listener.run();
        }
    }

    private void movingEdge() {
        boolean now;
        boolean changed;
        // The sensor's events (main thread) and the poll (telemetry thread) both come here; read,
        // compared and fed under one lock, or the engine could get false and true out of order. A
        // lock of its own, since feeding runs the rules' actions.
        synchronized (movementEdgeLock) {
            now = moving();
            synchronized (this) {
                changed = now != wasMoving;
                wasMoving = now;
            }
            if (changed) {
                feed(MOVEMENT, Automations.Sample.of(now));
            }
        }
        if (changed) {
            edge();
        }
    }

    private final Object movementEdgeLock = new Object();

    Sensors(Context context, Automations.Engine engine) {
        this.context = context;
        this.manager = context.getSystemService(SensorManager.class);
        this.engine = engine;
    }

    void source(Def def, Reading reading) {
        synchronized (sources) {
            if (reading == null) {
                sources.remove(def.id);
            } else {
                sources.put(def.id, reading);
            }
        }
        if (reading != null) {
            reading.onSample(() -> {
                if (on(def)) {
                    feed(def, reading.sample());
                }
            });
        }
    }

    private Automations.Sample seedOf(Def def) {
        Reading source;
        synchronized (sources) {
            source = sources.get(def.id);
        }
        return source == null ? null : source.seedSample();
    }

    private boolean feedsItself(Def def) {
        Reading source;
        synchronized (sources) {
            source = sources.get(def.id);
        }
        return source != null && source.feedsItself();
    }

    private Reading sourceOf(Def def) {
        synchronized (sources) {
            return sources.get(def.id);
        }
    }

    static Def byId(String id) {
        for (Def def : ALL) {
            if (def.id.equals(id)) {
                return def;
            }
        }
        return null;
    }

    static Map<String, String> names() {
        Map<String, String> names = new java.util.LinkedHashMap<>();
        for (Def def : ALL) {
            names.put(def.id, def.name);
        }
        names.put(Automations.TIME, Automations.TIME_NAME);
        names.put(Automations.CAMERAS, Automations.CAMERAS_NAME);
        names.putAll(IntegrationRunner.sensorNames(KioskRuntimeState.integrations()));
        return names;
    }

    static Map<String, String> names(android.content.Context context) {
        Map<String, String> names = names();
        names.putAll(KioskConfig.beaconNames(context).names());
        return names;
    }

    boolean available(Def def) {
        if (def.androidType != 0) {
            return manager != null && manager.getDefaultSensor(def.androidType) != null;
        }
        PackageManager packages = context.getPackageManager();
        if (def == BLUETOOTH) {
            return packages.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE);
        }
        if (def == NFC) {
            return packages.hasSystemFeature(PackageManager.FEATURE_NFC);
        }
        if (def == CAMERA) {
            return packages.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY);
        }
        if (def == MICROPHONE) {
            return packages.hasSystemFeature(PackageManager.FEATURE_MICROPHONE);
        }
        if (def == BATTERY) {
            SystemStats.RuntimeFacts facts = KioskRuntimeState.lastFacts();
            return facts == null || facts.batteryPresent;
        }
        return true;
    }

    static String[] permissionsFor(Def def) {
        if (def == CAMERA) {
            return new String[] {android.Manifest.permission.CAMERA};
        }
        if (def == MICROPHONE) {
            return new String[] {android.Manifest.permission.RECORD_AUDIO};
        }
        if (def == BLUETOOTH) {
            // Declared "never for location", Android 12 and newer hides every iBeacon from a scan,
            // so it needs the location permission on every version. Android 12 requires coarse to
            // be asked with fine, but only fine lets the scan hear.
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                return new String[] {android.Manifest.permission.BLUETOOTH_SCAN,
                        android.Manifest.permission.ACCESS_FINE_LOCATION,
                        android.Manifest.permission.ACCESS_COARSE_LOCATION};
            }
            return new String[] {android.Manifest.permission.ACCESS_FINE_LOCATION,
                    android.Manifest.permission.ACCESS_COARSE_LOCATION};
        }
        return new String[0];
    }

    static String checkOption(String key, String value) {
        String clean = value == null ? "" : value.trim();
        switch (key) {
            case "device_movement_sensitivity":
                if (!clean.equals("light") && !clean.equals("normal") && !clean.equals("heavy")) {
                    return "sensitivity must be light, normal or heavy";
                }
                return null;
            case "camera_sensitivity":
                if (!clean.equals("low") && !clean.equals("normal") && !clean.equals("high")) {
                    return "sensitivity must be low, normal or high";
                }
                return null;
            case "device_movement_still_seconds":
            case "camera_still_seconds":
            case "beacons_reach_seconds":
                if (!clean.matches("\\d{1,5}") || Integer.parseInt(clean) < 1) {
                    return "the seconds must be 1 or more";
                }
                return null;
            case "beacons_listening":
                if (!clean.equals("low") && !clean.equals("high")) {
                    return "listening must be low or high";
                }
                return null;
            case "camera_lens":
                if (!clean.equals("front") && !clean.equals("back")) {
                    return "the lens is front or back";
                }
                return null;
            case "camera_size":
                if (!PanelCamera.SIZES.contains(clean)) {
                    return "that size is not offered";
                }
                return null;
            case "camera_fps":
                if (!clean.matches("\\d{1,2}")
                        || !PanelCamera.RATES.contains(Integer.parseInt(clean))) {
                    return "that frame rate is not offered";
                }
                return null;
            case "camera_orientation":
                if (!PanelCamera.ORIENTATIONS.contains(clean)) {
                    return "the orientation is device, portrait or landscape";
                }
                return null;
            case "camera_name":
                return clean.length() > 40 ? "the name is too long" : null;
            case "camera_mirror": case "camera_flip":
            case "camera_watermark": case "camera_motion": case "camera_mqtt":
                return isSwitchWord(clean) ? null : key + " must be true or false";
            default:
                if (key.startsWith("beacon_")) {
                    return checkBeaconName(key.substring("beacon_".length()), clean);
                }
                return "no sensor setting is called " + key;
        }
    }

    private static boolean isSwitchWord(String clean) {
        switch (clean.toLowerCase(java.util.Locale.ROOT)) {
            case "true": case "false": case "on": case "off": case "1": case "0":
                return true;
            default:
                return false;
        }
    }

    static String cleanOption(String key, String value) {
        String clean = value == null ? "" : value.trim();
        switch (key) {
            case "camera_mirror": case "camera_flip":
            case "camera_watermark": case "camera_motion": case "camera_mqtt":
                return Boolean.toString(clean.equalsIgnoreCase("true") || clean.equalsIgnoreCase("on")
                        || clean.equals("1"));
            default:
                return clean;
        }
    }

    static String checkBeaconName(String id, String name) {
        if (!id.matches("[0-9a-fA-F-]{36}:\\d{1,5}:\\d{1,5}")) {
            return "no beacon has that id";
        }
        if (name != null && name.trim().length() > 40) {
            return "the name is too long";
        }
        return null;
    }

    boolean permitted(Def def) {
        return permitted(context, def);
    }

    static boolean permitted(Context context, Def def) {
        for (String permission : permissionsFor(def)) {
            if (context.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
                return false;
            }
        }
        return true;
    }

    static boolean enabled(Context context, Def def) {
        return KioskConfig.sensorEnabled(context, def.id, def.kind == Kind.PANEL);
    }

    boolean on(Def def) {
        return enabled(context, def) && permitted(def);
    }

    private final Map<String, Boolean> wasOn = new HashMap<>();

    synchronized void refresh() {
        proximityCalibration = Calibration.of(context);
        for (Def def : ALL) {
            boolean now = available(def) && on(def);
            if (Boolean.TRUE.equals(wasOn.get(def.id)) && !now && engine != null) {
                engine.reset(def.id);
            }
            wasOn.put(def.id, now);
        }
        for (Def def : ALL) {
            if (def.androidType == 0 || !available(def)) {
                continue;
            }
            boolean wanted = on(def);
            boolean have = Boolean.TRUE.equals(registered.get(def.id));
            if (wanted == have) {
                continue;
            }
            if (wanted) {
                register(def);
                Log.i(TAG, def.name + " on");
            } else {
                unregister(def);
                readings.remove(def.id);
                shown.remove(def.id);
                shownAtMs.remove(def.id);
                Log.i(TAG, def.name + " off");
            }
            registered.put(def.id, wanted);
        }
    }

    /**
     * The wake-up variant where there is one, so proximity still answers while the panel sleeps;
     * the ordinary one works under the black film.
     */
    private void register(Def def) {
        Sensor sensor = manager.getDefaultSensor(def.androidType);
        Sensor waking = manager.getDefaultSensor(def.androidType, true);
        manager.registerListener(this, waking != null ? waking : sensor,
                def == MOVEMENT ? SensorManager.SENSOR_DELAY_UI : SensorManager.SENSOR_DELAY_NORMAL);
    }

    private void unregister(Def def) {
        manager.unregisterListener(this, manager.getDefaultSensor(def.androidType));
        Sensor waking = manager.getDefaultSensor(def.androidType, true);
        if (waking != null) {
            manager.unregisterListener(this, waking);
        }
    }

    /**
     * An on-change sensor that is alive answers a registration with its current value, one the
     * device stopped answers nothing.
     */
    synchronized void reRegister(Def def) {
        if (manager == null || def.androidType == 0 || !Boolean.TRUE.equals(registered.get(def.id))) {
            return;
        }
        unregister(def);
        register(def);
    }

    synchronized void stop() {
        if (manager != null) {
            manager.unregisterListener(this);
        }
        registered.clear();
        readings.clear();
        shown.clear();
        shownAtMs.clear();
    }

    /** Caller holds the lock. */
    private Float shownReading(String id) {
        Float latest = readings.get(id);
        if (latest == null) {
            shown.remove(id);
            shownAtMs.remove(id);
            return null;
        }
        long now = android.os.SystemClock.elapsedRealtime();
        Long at = shownAtMs.get(id);
        if (at == null || now - at >= SHOWN_EVERY_MS) {
            shown.put(id, latest);
            shownAtMs.put(id, now);
        }
        return shown.get(id);
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        float value = event.values[0];
        switch (event.sensor.getType()) {
            case Sensor.TYPE_PROXIMITY: {
                noteEvent(PROXIMITY, event.values);
                long now = SystemClock.elapsedRealtime();
                synchronized (this) {
                    readings.put(PROXIMITY.id, value);
                    float[] raw = new float[event.values.length + 1];
                    raw[0] = now;
                    System.arraycopy(event.values, 0, raw, 1, event.values.length);
                    proximityRecent.addLast(raw);
                    while (proximityRecent.size() > PROXIMITY_RECENT_MAX) {
                        proximityRecent.removeFirst();
                    }
                }
                // Most phones answer 0 or the range only.
                Calibration calibration = proximityCalibration;
                boolean nowNear = calibration != null ? calibration.near(event.values)
                        : value < event.sensor.getMaximumRange();
                boolean flipped = nowNear != near;
                near = nowNear;
                feed(PROXIMITY, Automations.Sample.of(value, nowNear));
                if (flipped) {
                    edge();
                }
                break;
            }
            case Sensor.TYPE_ACCELEROMETER: {
                noteEvent(MOVEMENT, event.values);
                float magnitude = (float) Math.sqrt(event.values[0] * event.values[0]
                        + event.values[1] * event.values[1] + event.values[2] * event.values[2]);
                if (!Float.isNaN(lastMagnitude)
                        && Math.abs(magnitude - lastMagnitude) > movementThreshold()) {
                    movedAtMs = SystemClock.elapsedRealtime();
                }
                lastMagnitude = magnitude;
                movingEdge();
                break;
            }
            default: {
                Def def = byType(event.sensor.getType());
                if (def != null) {
                    noteEvent(def, event.values);
                    Float before;
                    synchronized (this) {
                        before = readings.put(def.id, value);
                    }
                    feed(def, Automations.Sample.of(value));
                    Runnable listener = onReading;
                    if (listener != null && (before == null || before != value)) {
                        listener.run();
                    }
                }
            }
        }
    }

    private float movementThreshold() {
        switch (KioskConfig.sensorOption(context, "device_movement_sensitivity", "normal")) {
            case "light": return 0.6f;
            case "heavy": return 4f;
            default: return 1.5f;
        }
    }

    private long movementHoldMs() {
        return KioskConfig.sensorOptionInt(context, "device_movement_still_seconds", 5) * 1000L;
    }

    boolean moving() {
        return SystemClock.elapsedRealtime() - movedAtMs < movementHoldMs();
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
    }

    private static Def byType(int type) {
        for (Def def : ALL) {
            if (def.androidType == type) {
                return def;
            }
        }
        return null;
    }

    private void feed(Def def, Automations.Sample sample) {
        if (engine == null || sample == null) {
            return;
        }
        engine.sample(def.id, sample);
    }

    /**
     * The sensor reports on change alone, and a hand held still sends nothing new, so the last
     * event counts by itself.
     */
    private float[] recentProximityAverage() {
        synchronized (this) {
            long now = SystemClock.elapsedRealtime();
            float[] last = proximityRecent.peekLast();
            if (last == null) {
                return null;
            }
            float[] sum = null;
            int count = 0;
            for (float[] raw : proximityRecent) {
                if (now - raw[0] > RECENT_MS && raw != last) {
                    continue;
                }
                if (sum == null) {
                    sum = new float[raw.length - 1];
                }
                for (int slot = 0; slot < sum.length && slot + 1 < raw.length; slot++) {
                    sum[slot] += raw[slot + 1];
                }
                count++;
            }
            if (sum == null) {
                return null;
            }
            for (int slot = 0; slot < sum.length; slot++) {
                sum[slot] /= count;
            }
            return sum;
        }
    }

    String calibrateProximity(String step) {
        switch (step == null ? "" : step) {
            case "reset":
                KioskConfig.edit(context).removeSensorOption("proximity_slot")
                        .removeSensorOption("proximity_threshold")
                        .removeSensorOption("proximity_near_high")
                        .removeSensorOption("proximity_covered").apply();
                proximityCalibration = null;
                Log.i(TAG, "Proximity calibration reset");
                return null;
            case "covered": {
                float[] covered = recentProximityAverage();
                if (covered == null) {
                    return "the sensor has not reported in the last seconds";
                }
                KioskConfig.edit(context).sensorOption("proximity_covered", join(covered)).apply();
                return null;
            }
            case "clear": {
                float[] covered = split(KioskConfig.sensorOption(context, "proximity_covered", ""));
                if (covered == null) {
                    return "cover the sensor first";
                }
                float[] clear = recentProximityAverage();
                if (clear == null) {
                    return "the sensor has not reported in the last seconds";
                }
                Calibration derived = Calibration.derive(covered, clear);
                KioskConfig.edit(context).removeSensorOption("proximity_covered").apply();
                if (derived == null) {
                    return "the sensor read the same covered and clear";
                }
                KioskConfig.edit(context)
                        .sensorOption("proximity_slot", Integer.toString(derived.slot))
                        .sensorOption("proximity_threshold", Float.toString(derived.threshold))
                        .sensorOption("proximity_near_high", Boolean.toString(derived.nearHigh))
                        .apply();
                proximityCalibration = derived;
                Log.i(TAG, "Proximity calibrated: value " + derived.slot + ", near "
                        + (derived.nearHigh ? "above " : "below ") + derived.threshold);
                return null;
            }
            default:
                return "the step must be covered, clear or reset";
        }
    }

    private static String join(float[] values) {
        StringBuilder text = new StringBuilder();
        for (float value : values) {
            text.append(text.length() == 0 ? "" : ",").append(value);
        }
        return text.toString();
    }

    private static float[] split(String text) {
        if (text.isEmpty()) {
            return null;
        }
        try {
            String[] parts = text.split(",");
            float[] values = new float[parts.length];
            for (int index = 0; index < parts.length; index++) {
                values[index] = Float.parseFloat(parts[index]);
            }
            return values;
        } catch (NumberFormatException broken) {
            return null;
        }
    }

    void tagRead(String id, String content) {
        synchronized (this) {
            lastTag = id == null ? "" : id;
            lastTagContent = content == null ? "" : content;
            lastTagAtMs = System.currentTimeMillis();
        }
        if (engine != null) {
            engine.event(NFC.id, java.util.Collections.singleton(id == null ? "" : id));
        }
    }

    int[] cameraTriggered(java.util.Set<String> names) {
        return engine == null ? new int[2] : engine.event(Automations.CAMERAS, names);
    }

    void poll() {
        if (available(MOVEMENT) && on(MOVEMENT)) {
            movingEdge();
        }
        if (engine == null) {
            return;
        }
        // The hardware sensors and movement feed the engine from their own events; fed again here,
        // an older sample could follow a newer one and fire a rule twice. The display's state is
        // noted whether or not its sensor is on: an If on it must not depend on a switch elsewhere.
        engine.note(DISPLAY.id, sampleOf(DISPLAY));
        for (Def def : ALL) {
            if (!available(def) || !on(def)) {
                continue;
            }
            Automations.Sample sample = sampleOf(def);
            if (sample == null) {
                Automations.Sample seed = seedOf(def);
                if (seed != null) {
                    engine.seed(def.id, seed);
                }
                continue;
            }
            if (def.androidType != 0 || def == MOVEMENT || feedsItself(def)) {
                engine.seed(def.id, sample);
            } else {
                feed(def, sample);
            }
        }
        engine.tick();
    }

    private Automations.Sample sampleOf(Def def) {
        if (def == MOVEMENT) {
            return Automations.Sample.of(moving());
        }
        if (def == AUDIO) {
            AudioManager audio = context.getSystemService(AudioManager.class);
            return audio == null ? null : Automations.Sample.of(audio.isMusicActive());
        }
        if (def == DISPLAY) {
            PowerManager power = context.getSystemService(PowerManager.class);
            return Automations.Sample.of(power == null || power.isInteractive());
        }
        if (def == SCREENSAVER) {
            return Automations.Sample.of(KioskRuntimeState.screensaverActive());
        }
        if (def == BATTERY) {
            SystemStats.RuntimeFacts facts = KioskRuntimeState.lastFacts();
            return facts == null || facts.batteryPercent < 0 ? null
                    : Automations.Sample.of(facts.batteryPercent, facts.plugged);
        }
        if (def == NETWORK) {
            return Automations.Sample.of(networkKind() != null);
        }
        if (def == PROCESSOR) {
            SystemStats.Sample sample = KioskRuntimeState.lastSample();
            return sample == null ? null : new Automations.Sample(sample.cpuBusyPercent, null,
                    sample.cpuTemperatureC);
        }
        if (def.androidType != 0) {
            // Light in a steady room sends no event.
            Float value;
            synchronized (this) {
                value = readings.get(def.id);
            }
            if (value == null) {
                return null;
            }
            return def == PROXIMITY ? Automations.Sample.of(value, near)
                    : Automations.Sample.of(value);
        }
        Reading source = sourceOf(def);
        return source == null ? null : source.sample();
    }

    private String networkKind() {
        ConnectivityManager connectivity = context.getSystemService(ConnectivityManager.class);
        if (connectivity == null) {
            return null;
        }
        Network active = connectivity.getActiveNetwork();
        NetworkCapabilities capabilities = active == null ? null
                : connectivity.getNetworkCapabilities(active);
        if (capabilities == null) {
            return null;
        }
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
            return "wifi";
        }
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
            return "ethernet";
        }
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
            return "mobile";
        }
        return "other";
    }

    JSONObject snapshot() {
        JSONObject block = new JSONObject();
        try {
            for (Def def : ALL) {
                JSONObject one = new JSONObject();
                one.put("name", def.name);
                one.put("kind", def.kind.name().toLowerCase(java.util.Locale.ROOT));
                one.put("page", def.page);
                one.put("glyph", def.glyph);
                boolean available = available(def);
                one.put("available", available);
                boolean permitted = available && permitted(def);
                one.put("permitted", permitted);
                boolean on = available && on(def);
                one.put("enabled", enabled(context, def));
                one.put("active", on);
                if (on) {
                    fill(def, one);
                }
                if (def == NFC && on) {
                    android.nfc.NfcAdapter nfc = android.nfc.NfcAdapter.getDefaultAdapter(context);
                    if (nfc != null && !nfc.isEnabled()) {
                        one.put("radio_off", true);
                    }
                }
                String reading = describe(def, one);
                if (def.androidType != 0) {
                    one.put("asleep", KioskConfig.sensorOption(context, def.id + "_asleep", ""));
                }
                one.put("reading", reading);
                block.put(def.id, one);
            }
        } catch (JSONException impossible) {
        }
        return block;
    }

    private void fill(Def def, JSONObject one) throws JSONException {
        if (def == MOVEMENT) {
            one.put("value", moving());
            return;
        }
        if (def == AUDIO) {
            AudioManager audio = context.getSystemService(AudioManager.class);
            if (audio == null) {
                one.put("value", JSONObject.NULL);
                return;
            }
            one.put("value", audio.isMusicActive() ? "playing" : "idle");
            JSONObject attributes = new JSONObject();
            attributes.put("volume_music", volumePercent(audio, AudioManager.STREAM_MUSIC));
            attributes.put("volume_alarm", volumePercent(audio, AudioManager.STREAM_ALARM));
            attributes.put("volume_notification",
                    volumePercent(audio, AudioManager.STREAM_NOTIFICATION));
            one.put("attributes", attributes);
            return;
        }
        if (def == NFC) {
            String tag;
            String content;
            long at;
            synchronized (this) {
                tag = lastTag;
                content = lastTagContent;
                at = lastTagAtMs;
            }
            one.put("value", !tag.isEmpty() ? tag : !content.isEmpty() ? content
                    : JSONObject.NULL);
            if (!tag.isEmpty() || !content.isEmpty()) {
                JSONObject attributes = new JSONObject();
                if (!content.isEmpty()) {
                    attributes.put("content", content);
                }
                attributes.put("read_at_ms", at);
                one.put("attributes", attributes);
            }
            return;
        }
        if (def == DISPLAY) {
            PowerManager power = context.getSystemService(PowerManager.class);
            one.put("value", power == null || power.isInteractive());
            return;
        }
        if (def == SCREENSAVER) {
            one.put("value", KioskRuntimeState.screensaverActive());
            return;
        }
        if (def == BATTERY) {
            SystemStats.RuntimeFacts facts = KioskRuntimeState.lastFacts();
            if (facts == null || facts.batteryPercent < 0) {
                one.put("value", JSONObject.NULL);
                return;
            }
            one.put("value", Math.round(facts.batteryPercent));
            JSONObject attributes = new JSONObject();
            attributes.put("state", SystemStats.chargeStateLabel(facts));
            attributes.put("plugged", facts.plugged);
            one.put("attributes", attributes);
            return;
        }
        if (def == POWER) {
            SystemStats.RuntimeFacts facts = KioskRuntimeState.lastFacts();
            if (facts == null) {
                one.put("value", JSONObject.NULL);
                return;
            }
            one.put("value", !facts.batteryPresent || facts.plugged ? "mains" : "battery");
            if (!Double.isNaN(facts.mainsWatts)) {
                JSONObject attributes = new JSONObject();
                attributes.put("watts", Math.round(facts.mainsWatts * 10) / 10.0);
                one.put("attributes", attributes);
            }
            return;
        }
        if (def == NETWORK) {
            String kind = networkKind();
            one.put("value", kind == null ? "none" : kind);
            SystemStats.RuntimeFacts facts = KioskRuntimeState.lastFacts();
            if (facts != null) {
                JSONObject attributes = new JSONObject();
                attributes.put("ip_address", facts.ipAddress);
                if (facts.wifiRssiDbm != SystemStats.UNKNOWN) {
                    attributes.put("wifi_rssi_dbm", facts.wifiRssiDbm);
                }
                one.put("attributes", attributes);
            }
            return;
        }
        if (def == PROCESSOR) {
            SystemStats.Sample sample = KioskRuntimeState.lastSample();
            if (sample == null || Double.isNaN(sample.cpuBusyPercent)) {
                one.put("value", JSONObject.NULL);
            } else {
                one.put("value", Math.round(sample.cpuBusyPercent));
            }
            if (sample != null && !Double.isNaN(sample.cpuTemperatureC)) {
                JSONObject attributes = new JSONObject();
                attributes.put("temperature_c", Math.round(sample.cpuTemperatureC * 10) / 10.0);
                one.put("attributes", attributes);
            }
            return;
        }
        if (def == MEMORY) {
            SystemStats.Sample sample = KioskRuntimeState.lastSample();
            if (sample == null || sample.memTotalKb == SystemStats.UNKNOWN) {
                one.put("value", JSONObject.NULL);
                return;
            }
            one.put("value", SystemStats.usedPercent(sample.memUsedKb(), sample.memTotalKb));
            JSONObject attributes = new JSONObject();
            attributes.put("used_kb", sample.memUsedKb());
            attributes.put("total_kb", sample.memTotalKb);
            one.put("attributes", attributes);
            return;
        }
        Reading source = sourceOf(def);
        if (source != null) {
            source.fill(one);
            return;
        }
        Float reading;
        synchronized (this) {
            reading = def == PROXIMITY ? readings.get(def.id) : shownReading(def.id);
        }
        if (reading == null) {
            one.put("value", JSONObject.NULL);
        } else if (def == PROXIMITY) {
            one.put("value", Math.round(reading * 10) / 10.0);
            one.put("near", near);
            one.put("calibrated", proximityCalibration != null);
        } else {
            one.put("value", Math.round(reading * 10) / 10.0);
        }
    }

    static int volumePercent(AudioManager audio, int stream) {
        int max = audio.getStreamMaxVolume(stream);
        return max <= 0 ? 0 : Math.round(100f * audio.getStreamVolume(stream) / max);
    }

    static String describe(Def def, JSONObject one) {
        if (!one.optBoolean("available")) {
            return "Not on this device";
        }
        if (!one.optBoolean("active")) {
            if (def.kind == Kind.PERMISSION && !one.optBoolean("permitted")) {
                return "Needs permission";
            }
            return "Off";
        }
        Object value = one.opt("value");
        JSONObject attributes = one.optJSONObject("attributes");
        if (value == null || value == JSONObject.NULL) {
            return "--";
        }
        if (def == PROXIMITY) {
            return one.optBoolean("near") ? "Near" : "Far";
        }
        if (def == MOVEMENT) {
            return (Boolean) value ? "Moving" : "Still";
        }
        if (def == DISPLAY) {
            return (Boolean) value ? "On" : "Off";
        }
        if (def == SCREENSAVER) {
            return (Boolean) value ? "Showing" : "Not showing";
        }
        if (def == CAMERA) {
            return (Boolean) value ? "Motion" : "Nothing moving";
        }
        if (def == AUDIO) {
            int volume = attributes == null ? -1 : attributes.optInt("volume_music", -1);
            return ("playing".equals(value) ? "Playing" : "Idle")
                    + (volume < 0 ? "" : ", media volume " + volume + "%");
        }
        if (def == BATTERY) {
            String state = attributes == null ? "" : attributes.optString("state", "");
            return value + "%" + (state.isEmpty() ? "" : ", " + state);
        }
        if (def == POWER) {
            double watts = attributes == null ? Double.NaN : attributes.optDouble("watts");
            return ("mains".equals(value) ? "Mains" : "Battery")
                    + (Double.isNaN(watts) ? "" : ", " + watts + " W");
        }
        if (def == NETWORK) {
            String ip = attributes == null ? "" : attributes.optString("ip_address", "");
            String kind = "wifi".equals(value) ? "Wi-Fi" : "ethernet".equals(value) ? "Ethernet"
                    : "mobile".equals(value) ? "Mobile" : "none".equals(value) ? "None" : "Other";
            return kind + (ip.isEmpty() ? "" : ", " + ip);
        }
        if (def == PROCESSOR) {
            double celsius = attributes == null ? Double.NaN : attributes.optDouble("temperature_c");
            return value + "% busy" + (Double.isNaN(celsius) ? "" : ", " + celsius + " °C");
        }
        if (def == MEMORY) {
            return value + "% used";
        }
        if (one.optBoolean("radio_off")) {
            return def == NFC ? "NFC is off in Android" : "Bluetooth is off in Android";
        }
        if (one.optBoolean("location_off")) {
            return "Location is off in Android";
        }
        if (def == NFC) {
            String content = attributes == null ? "" : attributes.optString("content", "");
            if (value.equals(content)) {
                return "Last tag \u201c" + content + "\u201d";
            }
            return "Last tag " + value
                    + (content.isEmpty() ? "" : ": \u201c" + content + "\u201d");
        }
        if (def == BLUETOOTH) {
            int count = one.optInt("value", 0);
            return count == 0 ? "None in reach" : count + " in reach";
        }
        if (def == MICROPHONE) {
            return value + "%";
        }
        return value + (def.unit == null ? "" : " " + def.unit);
    }

    static JSONObject listKeys(JSONObject sensors, JSONArray rules) {
        StringBuilder on = new StringBuilder();
        StringBuilder all = new StringBuilder();
        for (Def def : ALL) {
            JSONObject one = sensors == null ? null : sensors.optJSONObject(def.id);
            if (one == null) {
                continue;
            }
            if (one.optBoolean("active")) {
                on.append(def.id).append(',');
            }
            all.append(def.id).append(one.optBoolean("available") ? 'a' : '-')
                    .append(one.optBoolean("permitted") ? 'p' : '-').append(',');
        }
        StringBuilder rulesOn = new StringBuilder();
        StringBuilder rulesAll = new StringBuilder();
        for (int index = 0; rules != null && index < rules.length(); index++) {
            JSONObject rule = rules.optJSONObject(index);
            if (rule == null) {
                continue;
            }
            String line = rule.optString("id", "") + '|' + rule.optString("name", "") + '|'
                    + rule.optString("digest", "") + '|' + rule.optString("sentence", "") + '\n';
            rulesAll.append(line);
            if (rule.optBoolean("enabled")) {
                rulesOn.append(line);
            }
        }
        JSONObject keys = new JSONObject();
        try {
            keys.put("sensors_home", Integer.toHexString(on.toString().hashCode()));
            keys.put("sensors_page", Integer.toHexString(all.toString().hashCode()));
            keys.put("automations_home", Integer.toHexString(rulesOn.toString().hashCode()));
            keys.put("automations_page", Integer.toHexString(rulesAll.toString().hashCode()));
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
        return keys;
    }

    static String summary(JSONObject block) {
        int have = 0;
        int on = 0;
        for (Def def : ALL) {
            JSONObject one = block == null ? null : block.optJSONObject(def.id);
            if (one == null || !one.optBoolean("available")) {
                continue;
            }
            have++;
            if (one.optBoolean("active")) {
                on++;
            }
        }
        return have == 0 ? "None on this device" : on + " of " + have + " on";
    }
}
