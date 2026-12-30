/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import android.content.Context;
import android.os.Build;
import android.os.CpuUsageInfo;
import android.os.HardwarePropertiesManager;
import android.util.Log;

/**
 * SELinux refuses an ordinary app /proc/stat, /proc/loadavg and /sys/class/thermal.
 * HardwarePropertiesManager throws SecurityException unless the app is device or profile owner, and
 * many devices implement none of it.
 */
final class HardwareProperties {

    private static final String TAG = "MuralisHwProps";

    private final HardwarePropertiesManager manager;

    private boolean unavailable;

    private long[] previousActive;
    private long[] previousTotal;

    HardwareProperties(Context context) {
        HardwarePropertiesManager found = null;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                found = context.getSystemService(HardwarePropertiesManager.class);
            } catch (RuntimeException missing) {
                Log.w(TAG, "No hardware properties service", missing);
            }
        }
        manager = found;
        unavailable = manager == null;
    }

    /** The first call has nothing to compare against, and 0% would claim an idle CPU. */
    double cpuBusyPercent() {
        if (unavailable) {
            return Double.NaN;
        }
        CpuUsageInfo[] cores;
        try {
            cores = manager.getCpuUsages();
        } catch (SecurityException notOwner) {
            Log.w(TAG, "CPU usage needs device-owner status; giving up on the HAL", notOwner);
            unavailable = true;
            return Double.NaN;
        } catch (RuntimeException | LinkageError noHal) {
            Log.w(TAG, "Hardware CPU usage unavailable", noHal);
            unavailable = true;
            return Double.NaN;
        }
        if (cores == null || cores.length == 0) {
            return Double.NaN;
        }

        long[] active = new long[cores.length];
        long[] total = new long[cores.length];
        for (int i = 0; i < cores.length; i++) {
            // A null entry is a core that is offline. Zero, not skipped, so the array indices keep
            // lining up.
            active[i] = cores[i] == null ? 0 : cores[i].getActive();
            total[i] = cores[i] == null ? 0 : cores[i].getTotal();
        }

        double busy = Double.NaN;
        if (previousActive != null && previousActive.length == active.length) {
            long activeDelta = 0;
            long totalDelta = 0;
            for (int i = 0; i < active.length; i++) {
                // A core coming online, or the HAL resetting its counters, can make a delta
                // negative.
                long a = active[i] - previousActive[i];
                long t = total[i] - previousTotal[i];
                if (a >= 0 && t > 0) {
                    activeDelta += a;
                    totalDelta += t;
                }
            }
            if (totalDelta > 0) {
                busy = Math.max(0.0, Math.min(100.0, 100.0 * activeDelta / totalDelta));
            }
        }
        previousActive = active;
        previousTotal = total;
        return busy;
    }

    double cpuTemperatureC() {
        return temperature(HardwarePropertiesManager.DEVICE_TEMPERATURE_CPU);
    }

    double gpuTemperatureC() {
        return temperature(HardwarePropertiesManager.DEVICE_TEMPERATURE_GPU);
    }

    /** Unavailable zones are NaN, and some HALs return an absolute-zero sentinel instead. */
    private double temperature(int deviceType) {
        if (unavailable) {
            return Double.NaN;
        }
        float[] readings;
        try {
            readings = manager.getDeviceTemperatures(deviceType,
                    HardwarePropertiesManager.TEMPERATURE_CURRENT);
        } catch (SecurityException notOwner) {
            Log.w(TAG, "Temperatures need device-owner status; giving up on the HAL", notOwner);
            unavailable = true;
            return Double.NaN;
        } catch (RuntimeException | LinkageError noHal) {
            Log.w(TAG, "Hardware temperatures unavailable", noHal);
            unavailable = true;
            return Double.NaN;
        }
        if (readings == null) {
            return Double.NaN;
        }
        double hottest = Double.NaN;
        for (float reading : readings) {
            if (Float.isNaN(reading) || reading <= -273.0f) {
                continue;
            }
            if (Double.isNaN(hottest) || reading > hottest) {
                hottest = reading;
            }
        }
        return hottest;
    }
}
