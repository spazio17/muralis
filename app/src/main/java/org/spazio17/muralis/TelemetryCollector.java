/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.os.Debug;
import android.os.Environment;
import android.os.PowerManager;
import android.os.StatFs;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.FileReader;
import java.io.IOException;

final class TelemetryCollector {
    private final Context context;
    private final String appVersion;

    TelemetryCollector(Context context) {
        this.context = context.getApplicationContext();
        appVersion = appVersionName(this.context);
    }

    static String appVersionName(Context context) {
        try {
            String name = context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), 0).versionName;
            return name == null ? "unknown" : name;
        } catch (Exception unavailable) {
            return "unknown";
        }
    }

    JSONObject snapshot() {
        JSONObject root = new JSONObject();
        try {
            root.put("schema", 1);
            root.put("app_version", appVersion);
            root.put("uptime_ms", SystemClock.elapsedRealtime());
            root.put("app_uptime_ms", KioskService.appUptimeMs());
            root.put("battery", batterySnapshot());
            root.put("power", powerSnapshot());
            root.put("memory", memorySnapshot());
            root.put("storage", storageSnapshot());
            root.put("network", networkSnapshot());
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                PowerManager power = context.getSystemService(PowerManager.class);
                root.put("thermal_status",
                        power == null ? JSONObject.NULL : power.getCurrentThermalStatus());
            } else {
                root.put("thermal_status", JSONObject.NULL);
            }
            root.put("load_average", readLoadAverage());
            root.put("system", systemSnapshot());
            root.put("runtime", runtimeSnapshot());
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
        return root;
    }

    static final class Watch {
        final double batteryPercent;
        final int batteryStatus;
        final boolean memoryLow;
        final Integer thermalStatus;

        Watch(double batteryPercent, int batteryStatus, boolean memoryLow, Integer thermalStatus) {
            this.batteryPercent = batteryPercent;
            this.batteryStatus = batteryStatus;
            this.memoryLow = memoryLow;
            this.thermalStatus = thermalStatus;
        }

        /** Whole percents, or a reading around Xx.5 would publish every two seconds. */
        boolean differsFrom(Watch previous) {
            if (previous == null) {
                return true;
            }
            if (Math.round(batteryPercent) != Math.round(previous.batteryPercent)) {
                return true;
            }
            if (batteryStatus != previous.batteryStatus) {
                return true;
            }
            if (memoryLow != previous.memoryLow) {
                return true;
            }
            return !java.util.Objects.equals(thermalStatus, previous.thermalStatus);
        }
    }

    Watch readWatch() {
        Intent state = context.registerReceiver(null,
                new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        double percent = Double.NaN;
        int status = BatteryManager.BATTERY_STATUS_UNKNOWN;
        if (state != null && state.getBooleanExtra(BatteryManager.EXTRA_PRESENT, true)) {
            int level = state.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = state.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            if (scale > 0) {
                percent = level * 100.0 / scale;
            }
            status = state.getIntExtra(
                    BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN);
        }
        ActivityManager.MemoryInfo info = new ActivityManager.MemoryInfo();
        context.getSystemService(ActivityManager.class).getMemoryInfo(info);
        Integer thermal = null;
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            PowerManager power = context.getSystemService(PowerManager.class);
            if (power != null) {
                thermal = power.getCurrentThermalStatus();
            }
        }
        return new Watch(percent, status, info.lowMemory, thermal);
    }

    private JSONObject batterySnapshot() throws JSONException {
        Intent state = context.registerReceiver(null,
                new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        JSONObject battery = new JSONObject();
        if (state == null) {
            return battery;
        }

        // A panel with no battery reports every battery reading as null: the platform still says 0
        // % and "charging". Plugged stays, since it is about the power source.
        boolean present = state.getBooleanExtra(BatteryManager.EXTRA_PRESENT, true);
        battery.put("present", present);
        if (!present) {
            for (String field : new String[] {"percent", "status", "health"}) {
                battery.put(field, JSONObject.NULL);
            }
            battery.put("plugged", state.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0));
            for (String field : new String[] {"charge_state", "temperature_c", "voltage_mv",
                    "charge_counter_uah", "current_now_ua", "current_average_ua",
                    "energy_counter_nwh"}) {
                battery.put(field, JSONObject.NULL);
            }
            return battery;
        }
        int level = state.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = state.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
        battery.put("percent", scale > 0 ? level * 100.0 / scale : JSONObject.NULL);
        battery.put("status", state.getIntExtra(BatteryManager.EXTRA_STATUS,
                BatteryManager.BATTERY_STATUS_UNKNOWN));
        battery.put("health", state.getIntExtra(BatteryManager.EXTRA_HEALTH,
                BatteryManager.BATTERY_HEALTH_UNKNOWN));
        battery.put("plugged", state.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0));
        SystemStats.RuntimeFacts batteryFacts = KioskRuntimeState.lastFacts();
        battery.put("charge_state", batteryFacts == null
                ? JSONObject.NULL : SystemStats.chargeStateLabel(batteryFacts));
        battery.put("temperature_c",
                number(state.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0));
        battery.put("voltage_mv", state.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0));
        BatteryManager manager = context.getSystemService(BatteryManager.class);
        battery.put("charge_counter_uah", nullableBatteryProperty(
                manager, BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER));
        battery.put("current_now_ua", nullableBatteryProperty(
                manager, BatteryManager.BATTERY_PROPERTY_CURRENT_NOW));
        battery.put("current_average_ua", nullableBatteryProperty(
                manager, BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE));
        battery.put("energy_counter_nwh", nullableBatteryProperty(
                manager, BatteryManager.BATTERY_PROPERTY_ENERGY_COUNTER));
        return battery;
    }

    private JSONObject powerSnapshot() throws JSONException {
        Intent state = context.registerReceiver(null,
                new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        JSONObject power = new JSONObject();
        if (state == null) {
            power.put("source", JSONObject.NULL);
            return power;
        }
        power.put("source", SystemStats.powerSource(
                state.getBooleanExtra(BatteryManager.EXTRA_PRESENT, true),
                state.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)));
        PowerSupply.Mains mains = PowerSupply.readMains(KioskService.POWER_SUPPLY_CLASS);
        power.put("volts", mains == null || Double.isNaN(mains.volts)
                ? JSONObject.NULL : number(mains.volts));
        power.put("watts", mains == null || Double.isNaN(mains.watts)
                ? JSONObject.NULL : number(mains.watts));
        return power;
    }

    private JSONObject memorySnapshot() throws JSONException {
        ActivityManager.MemoryInfo info = new ActivityManager.MemoryInfo();
        context.getSystemService(ActivityManager.class).getMemoryInfo(info);
        JSONObject memory = new JSONObject();
        memory.put("available_bytes", info.availMem);
        memory.put("total_bytes", info.totalMem);
        memory.put("low", info.lowMemory);
        memory.put("threshold_bytes", info.threshold);
        memory.put("process_pss_kib", Debug.getPss());
        return memory;
    }

    static JSONObject systemSnapshot() throws JSONException {
        JSONObject system = new JSONObject();
        SystemStats.Sample sample = KioskRuntimeState.lastSample();
        if (sample == null) {
            return system;
        }
        system.put("cpu_busy_percent", number(sample.cpuBusyPercent));
        system.put("cpu_max_frequency_khz", number(sample.cpuMaxFrequencyKhz));
        system.put("mem_total_kb", number(sample.memTotalKb));
        system.put("mem_available_kb", number(sample.memAvailableKb));
        system.put("mem_used_kb", number(sample.memUsedKb()));
        system.put("swap_total_kb", number(sample.swapTotalKb));
        system.put("swap_used_kb", number(sample.swapUsedKb()));
        system.put("cpu_temperature_c", number(sample.cpuTemperatureC));
        system.put("gpu_temperature_c", number(sample.gpuTemperatureC));
        if (sample.loadAverage != null) {
            JSONArray load = new JSONArray();
            for (double value : sample.loadAverage) {
                load.put(number(value));
            }
            system.put("load_average", load);
        } else {
            system.put("load_average", JSONObject.NULL);
        }
        return system;
    }

    /**
     * The renderer runs under its own uid and /proc is mounted {@code hidepid=2}, so its memory
     * cannot be read here, but its deaths can be counted.
     */
    static JSONObject runtimeSnapshot() throws JSONException {
        JSONObject runtime = new JSONObject();
        runtime.put("renderer_deaths", KioskRuntimeState.rendererDeaths());
        runtime.put("last_renderer_death_ago_ms",
                number(KioskRuntimeState.lastRendererDeathAgoMs()));
        runtime.put("last_page_finished_ago_ms",
                number(KioskRuntimeState.lastPageFinishedAgoMs()));
        runtime.put("last_page_error_ago_ms", number(KioskRuntimeState.lastPageErrorAgoMs()));
        runtime.put("last_page_error", KioskRuntimeState.lastPageError());
        // Without its query or sign-in: a page's address can carry a token.
        runtime.put("last_page_url", AppLog.withoutSecrets(KioskRuntimeState.lastPageUrl()));
        runtime.put("auth_lockouts", KioskRuntimeState.authLockouts());
        runtime.put("last_auth_lockout_ago_ms",
                number(KioskRuntimeState.lastAuthLockoutAgoMs()));
        runtime.put("last_auth_lockout_host", KioskRuntimeState.lastAuthLockoutHost());
        runtime.put("recycles", KioskRuntimeState.recycles());
        runtime.put("last_recycle_ago_ms", number(KioskRuntimeState.lastRecycleAgoMs()));
        runtime.put("last_recycle_reason", KioskRuntimeState.lastRecycleReason());
        return runtime;
    }

    private static Object number(long value) {
        return value == SystemStats.UNKNOWN ? JSONObject.NULL : value;
    }

    /**
     * org.json throws on NaN and both infinities, which would end the process, so every
     * floating-point value goes through here.
     */
    private static Object number(double value) {
        return Double.isFinite(value) ? (Object) value : JSONObject.NULL;
    }

    private JSONObject storageSnapshot() throws JSONException {
        JSONObject storage = new JSONObject();
        try {
            // The data filesystem, not this app's own directory, which may not exist yet on the
            // first boot after a reset.
            StatFs stats = new StatFs(Environment.getDataDirectory().getAbsolutePath());
            storage.put("available_bytes", stats.getAvailableBytes());
            storage.put("total_bytes", stats.getTotalBytes());
        } catch (IllegalArgumentException unavailable) {
            storage.put("available_bytes", JSONObject.NULL);
            storage.put("total_bytes", JSONObject.NULL);
        }
        return storage;
    }

    private JSONObject networkSnapshot() throws JSONException {
        ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
        NetworkCapabilities capabilities = manager.getNetworkCapabilities(manager.getActiveNetwork());
        JSONObject network = new JSONObject();
        SystemStats.RuntimeFacts facts = KioskRuntimeState.lastFacts();
        network.put("connected", capabilities != null);
        network.put("ip_address", facts == null || facts.ipAddress.isEmpty()
                ? JSONObject.NULL : facts.ipAddress);
        network.put("metered", manager.isActiveNetworkMetered());
        if (capabilities != null) {
            network.put("validated", capabilities.hasCapability(
                    NetworkCapabilities.NET_CAPABILITY_VALIDATED));
            network.put("wifi", capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI));
            network.put("ethernet", capabilities.hasTransport(
                    NetworkCapabilities.TRANSPORT_ETHERNET));
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                WifiManager wifiManager = context.getSystemService(WifiManager.class);
                WifiInfo wifi = wifiManager == null ? null : wifiManager.getConnectionInfo();
                if (wifi != null) {
                    network.put("wifi_rssi_dbm", wifi.getRssi());
                    network.put("wifi_signal_level",
                            WifiManager.calculateSignalLevel(wifi.getRssi(), 5));
                    network.put("wifi_link_speed_mbps", wifi.getLinkSpeed());
                    network.put("wifi_frequency_mhz", wifi.getFrequency());
                }
            }
        }
        return network;
    }

    private static Object nullableBatteryProperty(BatteryManager manager, int property) {
        long value = manager.getLongProperty(property);
        return value == Long.MIN_VALUE ? JSONObject.NULL : value;
    }

    /**
     * SELinux denies /proc/loadavg on most devices, and every denial writes a kernel audit record.
     * More than one, because a procfs entry can vanish during a read.
     */
    private static final int MAX_LOAD_AVERAGE_FAILURES = 3;
    private static int loadAverageFailures;

    private static Object readLoadAverage() {
        if (loadAverageFailures >= MAX_LOAD_AVERAGE_FAILURES) {
            return JSONObject.NULL;
        }
        try (BufferedReader reader = new BufferedReader(new FileReader("/proc/loadavg"))) {
            String line = reader.readLine();
            if (line != null) {
                String[] fields = line.trim().split("\\s+");
                if (fields.length >= 3) {
                    JSONArray load = new JSONArray();
                    load.put(number(Double.parseDouble(fields[0])));
                    load.put(number(Double.parseDouble(fields[1])));
                    load.put(number(Double.parseDouble(fields[2])));
                    loadAverageFailures = 0;
                    return load;
                }
            }
        } catch (IOException | NumberFormatException ignored) {
        }
        loadAverageFailures++;
        return JSONObject.NULL;
    }
}
