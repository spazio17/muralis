/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

final class Beacons implements Sensors.Reading {
    private static final String TAG = "MuralisBeacons";
    private static final int APPLE = 0x004C;

    static final class Seen {
        final String id;
        int txPower;
        long heardAtMs;
        private final java.util.ArrayDeque<long[]> readings = new java.util.ArrayDeque<>();

        Seen(String id) {
            this.id = id;
        }

        private void heard(int rssi, long nowMs) {
            readings.addLast(new long[] {nowMs, rssi});
            while (!readings.isEmpty()
                    && nowMs - readings.peekFirst()[0] > BeaconDistance.WINDOW_MS) {
                readings.removeFirst();
            }
        }

        double rssi() {
            return rssi(Long.MIN_VALUE);
        }

        double rssi(long sinceMs) {
            int[] values = new int[readings(sinceMs)];
            int index = 0;
            for (long[] one : readings) {
                if (one[0] >= sinceMs) {
                    values[index++] = (int) one[1];
                }
            }
            return BeaconDistance.average(values);
        }

        int readings(long sinceMs) {
            int count = 0;
            for (long[] one : readings) {
                if (one[0] >= sinceMs) {
                    count++;
                }
            }
            return count;
        }
    }

    /**
     * {signal at one metre, at three, the power announced at the three-metre step}, NaN for a step
     * not done.
     */
    private final Map<String, double[]> calibrations = new LinkedHashMap<>();

    static final String CALIBRATION_KEY = "beacons_calibration";

    private void loadCalibrations() {
        synchronized (calibrations) {
            calibrations.clear();
            try {
                JSONObject stored = new JSONObject(
                        KioskConfig.sensorOption(context, CALIBRATION_KEY, "{}"));
                java.util.Iterator<String> ids = stored.keys();
                while (ids.hasNext()) {
                    String id = ids.next();
                    JSONObject one = stored.optJSONObject(id);
                    if (one != null) {
                        calibrations.put(id, new double[] {
                            one.optDouble("near", Double.NaN), one.optDouble("far", Double.NaN),
                            one.optDouble("far_announced", Double.NaN)});
                    }
                }
            } catch (JSONException unreadable) {
                Log.w(TAG, "Beacon calibrations unreadable, left out", unreadable);
            }
        }
    }

    private void storeCalibrations() {
        JSONObject stored = new JSONObject();
        synchronized (calibrations) {
            try {
                for (Map.Entry<String, double[]> entry : calibrations.entrySet()) {
                    JSONObject one = new JSONObject();
                    if (!Double.isNaN(entry.getValue()[0])) {
                        one.put("near", Math.round(entry.getValue()[0] * 10) / 10.0);
                    }
                    if (!Double.isNaN(entry.getValue()[1])) {
                        one.put("far", Math.round(entry.getValue()[1] * 10) / 10.0);
                    }
                    if (!Double.isNaN(entry.getValue()[2])) {
                        one.put("far_announced", (int) entry.getValue()[2]);
                    }
                    stored.put(entry.getKey(), one);
                }
            } catch (JSONException impossible) {
                throw new IllegalStateException(impossible);
            }
            if (calibrations.isEmpty()) {
                KioskConfig.edit(context).removeSensorOption(CALIBRATION_KEY).apply();
            } else {
                KioskConfig.edit(context).sensorOption(CALIBRATION_KEY, stored.toString())
                        .apply();
            }
        }
    }

    private double[] calibration(String id) {
        synchronized (calibrations) {
            double[] one = calibrations.get(id);
            return one == null ? new double[] {Double.NaN, Double.NaN, Double.NaN} : one.clone();
        }
    }

    /**
     * A three-metre step without a one-metre step was measured against the power announced then, so
     * it no longer holds once that changes.
     */
    private double[] inForce(String id, int announced) {
        double[] one = calibration(id);
        if (Double.isNaN(one[0]) && !Double.isNaN(one[1]) && announced != 0
                && !Double.isNaN(one[2]) && (int) one[2] != announced) {
            one[1] = Double.NaN;
        }
        return one;
    }

    private int announcedNow(String id) {
        synchronized (seen) {
            Seen one = seen.get(id);
            return one == null ? 0 : one.txPower;
        }
    }

    boolean calibrated() {
        synchronized (calibrations) {
            return !calibrations.isEmpty();
        }
    }

    List<String> calibratedIds() {
        synchronized (calibrations) {
            return new ArrayList<>(calibrations.keySet());
        }
    }

    String calibratedSteps(String id) {
        double[] one = inForce(id, announcedNow(id));
        boolean near = !Double.isNaN(one[0]);
        boolean far = !Double.isNaN(one[1]);
        return near && far ? "1 m and 3 m" : near ? "1 m" : far ? "3 m"
                : "3 m, which no longer holds: the beacon announces another power now";
    }

    double distance(Seen one) {
        double[] calibration = inForce(one.id, one.txPower);
        synchronized (seen) {
            return BeaconDistance.metres(one.rssi(), one.txPower, calibration[0], calibration[1]);
        }
    }

    int signal(Seen one) {
        synchronized (seen) {
            double rssi = one.rssi();
            return Double.isNaN(rssi) ? 0 : (int) Math.round(rssi);
        }
    }

    String describe(Seen one, boolean inReach) {
        if (!inReach) {
            return "out of reach";
        }
        double metres = distance(one);
        int dbm = signal(one);
        return "in reach" + (Double.isNaN(metres) ? "" : ", " + metres + " m")
                + (dbm == 0 ? "" : ", " + dbm + " dBm");
    }

    static final int CALIBRATION_READINGS = 5;

    static final class Outcome {
        String id;
        boolean farDropped;
    }

    int strongestSignal(long sinceMs) {
        double strongest = Double.NaN;
        synchronized (seen) {
            for (Seen one : inReach()) {
                double rssi = one.rssi(sinceMs);
                if (!Double.isNaN(rssi) && (Double.isNaN(strongest) || rssi > strongest)) {
                    strongest = rssi;
                }
            }
        }
        return Double.isNaN(strongest) ? 0 : (int) Math.round(strongest);
    }

    String calibrate(String step, String beaconId, long sinceMs, Outcome outcome) {
        String wanted = beaconId == null || beaconId.trim().isEmpty() ? null : beaconId.trim();
        String kind = step == null ? "" : step;
        if (kind.equals("reset")) {
            synchronized (calibrations) {
                if (wanted == null) {
                    calibrations.clear();
                } else if (calibrations.remove(wanted) == null) {
                    return "that beacon is not calibrated on this panel";
                }
            }
            storeCalibrations();
            Log.i(TAG, "Beacon calibration reset: " + (wanted == null ? "every beacon" : wanted));
            return null;
        }
        if (!kind.equals("near") && !kind.equals("far")) {
            return "the step must be near, far or reset";
        }
        Seen chosen = null;
        double heard = Double.NaN;
        synchronized (seen) {
            for (Seen one : inReach()) {
                double rssi = one.rssi(sinceMs);
                if (Double.isNaN(rssi)) {
                    continue;
                }
                if (wanted != null ? one.id.equals(wanted)
                        : chosen == null || rssi > heard) {
                    chosen = one;
                    heard = rssi;
                }
            }
            if (chosen == null) {
                return wanted == null ? "no beacon is in reach" : "that beacon is not in reach";
            }
            if (chosen.readings(sinceMs) < CALIBRATION_READINGS) {
                return "the beacon was heard too few times to calibrate; keep the beacon in place and "
                        + "try again";
            }
        }
        // To a tenth of a dB, as it is stored, so farProblem judges the same before and after a
        // restart.
        heard = Math.round(heard * 10) / 10.0;
        synchronized (calibrations) {
            double[] calibration = calibration(chosen.id);
            boolean farDropped = false;
            if (kind.equals("near")) {
                calibration[0] = heard;
                if (!Double.isNaN(calibration[1])
                        && BeaconDistance.farProblem(heard, calibration[1]) != null) {
                    calibration[1] = Double.NaN;
                    calibration[2] = Double.NaN;
                    farDropped = true;
                }
            } else {
                String problem = BeaconDistance.farProblem(
                        BeaconDistance.atOneMetre(chosen.txPower, calibration[0]), heard);
                if (problem != null) {
                    return problem;
                }
                calibration[1] = heard;
                calibration[2] = chosen.txPower == 0 ? Double.NaN : chosen.txPower;
            }
            calibrations.put(chosen.id, calibration);
            storeCalibrations();
            if (outcome != null) {
                outcome.id = chosen.id;
                outcome.farDropped = farDropped;
            }
            Log.i(TAG, String.format(java.util.Locale.ROOT,
                    "Beacon %s calibrated at %s: heard %.1f dBm, announcing %d", chosen.id,
                    kind.equals("near") ? "1 m" : "3 m", heard, chosen.txPower));
        }
        return null;
    }

    private final Context context;
    private final Map<String, Seen> seen = new LinkedHashMap<>();
    /**
     * Anyone in radio range can advertise a new id every second, and an unbounded list would fill
     * the heap.
     */
    static final int MAX_SEEN = 100;
    private static final long FORGET_MS = 10 * 60_000L;
    private BluetoothLeScanner scanner;
    private boolean scanning;
    private int scanMode = -1;
    private boolean sensorOnLast;
    private long closeUntilMs;
    private final android.os.Handler main =
            new android.os.Handler(android.os.Looper.getMainLooper());
    static final String LISTENING_KEY = "beacons_listening";
    static final long CALIBRATION_MS = 10_000;
    private long scanStartedAtMs;
    private long retryAtMs;
    private static final long RETRY_MS = 7_000;
    /**
     * Android refuses a sixth start within 30 s, and a calibration's switch to listening all the
     * time and back is two of them.
     */
    private final java.util.ArrayDeque<Long> startedAt = new java.util.ArrayDeque<>();
    private static final int STARTS_IN_WINDOW = 4;
    private static final long START_WINDOW_MS = 30_000;
    static final long READY_WAIT_MS = START_WINDOW_MS + 2_000;
    private final Runnable retry = () -> refresh(sensorOnLast);
    /** Separate from retry, which would otherwise cancel it. */
    private final Runnable closeEnd = () -> refresh(sensorOnLast);

    Beacons(Context context) {
        this.context = context;
        loadCalibrations();
    }

    private BluetoothAdapter adapter() {
        BluetoothManager manager = context.getSystemService(BluetoothManager.class);
        return manager == null ? null : manager.getAdapter();
    }

    private int wantedMode() {
        if (SystemClock.elapsedRealtime() < closeUntilMs
                || "high".equals(KioskConfig.sensorOption(context, LISTENING_KEY, "low"))) {
            return ScanSettings.SCAN_MODE_LOW_LATENCY;
        }
        return ScanSettings.SCAN_MODE_LOW_POWER;
    }

    /**
     * Reached only up to Android 11, where BLUETOOTH_ADMIN is what enable() needs; lint asks for
     * the later BLUETOOTH_CONNECT.
     */
    @android.annotation.SuppressLint("MissingPermission")
    private void switchRadioOn(BluetoothAdapter adapter) {
        try {
            adapter.enable();
            main.removeCallbacks(retry);
            main.postDelayed(retry, 3_000);
        } catch (SecurityException refused) {
            Log.w(TAG, "Bluetooth could not be switched on: " + refused.getMessage());
        }
    }

    synchronized void refresh(boolean sensorOn) {
        boolean switchedOn = sensorOn && !sensorOnLast;
        sensorOnLast = sensorOn;
        BluetoothAdapter adapter = adapter();
        if (switchedOn && adapter != null && !adapter.isEnabled()
                && android.os.Build.VERSION.SDK_INT <= android.os.Build.VERSION_CODES.R) {
            switchRadioOn(adapter);
        }
        if (adapter == null || !adapter.isEnabled() || locationOff()) {
            stopScan();
            return;
        }
        long now = SystemClock.elapsedRealtime();
        while (!startedAt.isEmpty() && now - startedAt.peekFirst() > START_WINDOW_MS) {
            startedAt.removeFirst();
        }
        boolean ready = now >= retryAtMs && startedAt.size() < STARTS_IN_WINDOW;
        boolean wanted = sensorOn && (!scanning || scanMode != wantedMode());
        if (wanted && ready) {
            if (scanning) {
                long began = scanStartedAtMs;
                stopScanOnly();
                startScan(adapter);
                scanStartedAtMs = began;
            } else {
                startScan(adapter);
            }
        } else if (wanted) {
            long wait = Math.max(retryAtMs - now,
                    startedAt.isEmpty() ? 0 : START_WINDOW_MS - (now - startedAt.peekFirst()));
            main.removeCallbacks(retry);
            main.postDelayed(retry, wait + 100);
        } else if (!sensorOn && scanning) {
            stopScan();
        }
    }

    void listenClosely(long durationMs) {
        synchronized (this) {
            closeUntilMs = durationMs <= 0 ? 0 : SystemClock.elapsedRealtime() + durationMs;
        }
        refresh(sensorOnLast);
        main.removeCallbacks(closeEnd);
        if (durationMs > 0) {
            main.postDelayed(closeEnd, durationMs + 100);
        }
    }

    synchronized void stop() {
        main.removeCallbacks(retry);
        main.removeCallbacks(closeEnd);
        sensorOnLast = false;
        closeUntilMs = 0;
        stopScan();
    }

    synchronized boolean sensorOn() {
        return sensorOnLast;
    }

    synchronized boolean listeningAllTheTime() {
        return scanning && scanMode == ScanSettings.SCAN_MODE_LOW_LATENCY;
    }

    private final ScanCallback scanCallback = new ScanCallback() {
        @Override
        public void onScanResult(int callbackType, ScanResult result) {
            heard(result);
        }

        @Override
        public void onBatchScanResults(List<ScanResult> results) {
            for (ScanResult result : results) {
                heard(result);
            }
        }

        @Override
        public void onScanFailed(int errorCode) {
            Log.w(TAG, "Scan failed: " + errorCode);
            synchronized (Beacons.this) {
                scanning = false;
                retryAtMs = SystemClock.elapsedRealtime() + RETRY_MS;
            }
        }
    };

    private void startScan(BluetoothAdapter adapter) {
        scanner = adapter.getBluetoothLeScanner();
        if (scanner == null) {
            return;
        }
        // From Android 8.1 the system stops an unfiltered scan while the screen is off.
        List<ScanFilter> filters = new ArrayList<>();
        filters.add(new ScanFilter.Builder().setManufacturerData(APPLE,
                new byte[] {0x02, 0x15}, new byte[] {(byte) 0xff, (byte) 0xff}).build());
        try {
            int mode = wantedMode();
            scanner.startScan(filters, new ScanSettings.Builder().setScanMode(mode).build(),
                    scanCallback);
            scanning = true;
            scanMode = mode;
            scanStartedAtMs = SystemClock.elapsedRealtime();
            startedAt.addLast(scanStartedAtMs);
            Log.i(TAG, "Listening for beacons"
                    + (scanMode == ScanSettings.SCAN_MODE_LOW_LATENCY ? ", all the time" : ""));
        } catch (SecurityException | IllegalStateException refused) {
            Log.w(TAG, "Cannot scan for beacons", refused);
            retryAtMs = SystemClock.elapsedRealtime() + RETRY_MS;
        }
    }

    private void stopScan() {
        stopScanOnly();
        synchronized (seen) {
            seen.clear();
        }
    }

    private void stopScanOnly() {
        if (scanning && scanner != null) {
            try {
                scanner.stopScan(scanCallback);
            } catch (SecurityException | IllegalStateException gone) {
            }
            Log.i(TAG, "Stopped listening for beacons");
        }
        scanning = false;
        scanMode = -1;
    }

    private void heard(ScanResult result) {
        if (result.getScanRecord() == null) {
            return;
        }
        byte[] apple = result.getScanRecord().getManufacturerSpecificData(APPLE);
        if (apple == null || apple.length < 23 || apple[0] != 0x02 || apple[1] != 0x15) {
            return;
        }
        ByteBuffer buffer = ByteBuffer.wrap(apple, 2, 20);
        UUID uuid = new UUID(buffer.getLong(), buffer.getLong());
        int major = ((apple[18] & 0xff) << 8) | (apple[19] & 0xff);
        int minor = ((apple[20] & 0xff) << 8) | (apple[21] & 0xff);
        String id = uuid + ":" + major + ":" + minor;
        synchronized (seen) {
            Seen one = seen.get(id);
            if (one == null) {
                if (seen.size() >= MAX_SEEN) {
                    Seen oldest = null;
                    for (Seen each : seen.values()) {
                        if (oldest == null || each.heardAtMs < oldest.heardAtMs) {
                            oldest = each;
                        }
                    }
                    if (oldest != null) {
                        seen.remove(oldest.id);
                    }
                }
                one = new Seen(id);
                seen.put(id, one);
            }
            long now = SystemClock.elapsedRealtime();
            one.heard(result.getRssi(), now);
            one.txPower = apple[22];
            one.heardAtMs = now;
        }
    }

    private long reachMs() {
        return KioskConfig.sensorOptionInt(context, "beacons_reach_seconds", 30) * 1000L;
    }

    List<Seen> inReach() {
        long now = SystemClock.elapsedRealtime();
        long reach = reachMs();
        List<Seen> list = new ArrayList<>();
        synchronized (seen) {
            java.util.Iterator<Seen> each = seen.values().iterator();
            while (each.hasNext()) {
                Seen one = each.next();
                if (now - one.heardAtMs <= reach) {
                    list.add(one);
                } else if (now - one.heardAtMs > reach + FORGET_MS) {
                    each.remove();
                }
            }
        }
        return list;
    }

    boolean radioOff() {
        BluetoothAdapter adapter = adapter();
        return adapter == null || !adapter.isEnabled();
    }

    /** A scan counts as location use, so it hears nothing with Location off. */
    boolean locationOff() {
        android.location.LocationManager location =
                context.getSystemService(android.location.LocationManager.class);
        if (location == null) {
            return false;
        }
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            return !location.isLocationEnabled();
        }
        try {
            return android.provider.Settings.Secure.getInt(context.getContentResolver(),
                    android.provider.Settings.Secure.LOCATION_MODE)
                    == android.provider.Settings.Secure.LOCATION_MODE_OFF;
        } catch (android.provider.Settings.SettingNotFoundException unknown) {
            return false;
        }
    }

    List<Seen> listed() {
        List<Seen> list;
        java.util.Set<String> ids = new java.util.HashSet<>();
        synchronized (seen) {
            list = new ArrayList<>(seen.values());
            ids.addAll(seen.keySet());
        }
        for (String id : calibratedIds()) {
            if (!ids.contains(id)) {
                list.add(new Seen(id));
            }
        }
        return list;
    }

    /** inReach() first: it forgets the beacons out of reach for too long. */
    LinkedHashMap<String, String> lines() {
        List<Seen> reach = inReach();
        LinkedHashMap<String, String> lines = new LinkedHashMap<>();
        for (Seen one : listed()) {
            lines.put(one.id, one.id + ", " + describe(one, reach.contains(one)));
        }
        return lines;
    }

    static String listKey(java.util.Collection<String> ids) {
        return ids.isEmpty() ? "" : Integer.toHexString(String.join("\n", ids).hashCode());
    }

    @Override
    public void fill(JSONObject one) throws JSONException {
        List<Seen> reach = inReach();
        one.put("value", reach.size());
        one.put("calibrated", calibrated());
        if (radioOff()) {
            one.put("radio_off", true);
        } else if (locationOff()) {
            one.put("location_off", true);
        }
        JSONObject attributes = new JSONObject();
        org.json.JSONArray list = new org.json.JSONArray();
        NamedList names = KioskConfig.beaconNames(context);
        for (Seen beacon : reach) {
            JSONObject entry = new JSONObject();
            entry.put("id", beacon.id);
            String name = names.name(beacon.id);
            if (!name.isEmpty()) {
                entry.put("name", name);
            }
            entry.put("rssi", signal(beacon));
            double metres = distance(beacon);
            if (!Double.isNaN(metres)) {
                entry.put("distance_m", metres);
            }
            double[] calibration = inForce(beacon.id, beacon.txPower);
            org.json.JSONArray steps = new org.json.JSONArray();
            if (!Double.isNaN(calibration[0])) {
                steps.put(1);
            }
            if (!Double.isNaN(calibration[1])) {
                steps.put(3);
            }
            if (steps.length() > 0) {
                entry.put("calibrated_m", steps);
            }
            list.put(entry);
        }
        attributes.put("beacons", list);
        one.put("attributes", attributes);
    }

    @Override
    public Automations.Sample seedSample() {
        synchronized (this) {
            return scanning ? Automations.Sample.of(0) : null;
        }
    }

    @Override
    public Automations.Sample sample() {
        // An empty list would read as "out of reach" and fire those rules.
        synchronized (this) {
            if (!scanning || SystemClock.elapsedRealtime() - scanStartedAtMs < reachMs()) {
                return null;
            }
        }
        List<Seen> reach = inReach();
        StringBuilder ids = new StringBuilder();
        for (Seen one : reach) {
            ids.append(ids.length() == 0 ? "" : "\n").append(one.id);
        }
        return Automations.Sample.ofBeacons(reach.size(), ids.toString());
    }

    static LinkedHashMap<String, String> choices(Context context) {
        NamedList names = KioskConfig.beaconNames(context);
        LinkedHashMap<String, String> choices = new LinkedHashMap<>();
        Beacons beacons = KioskService.beaconsOf(context);
        if (beacons != null) {
            for (Seen one : beacons.listed()) {
                choices.put(one.id, Automations.beaconName(one.id, names.names()));
            }
        }
        for (java.util.Map.Entry<String, String> named : names.names().entrySet()) {
            choices.put(named.getKey(), named.getValue());
        }
        return choices;
    }
}
