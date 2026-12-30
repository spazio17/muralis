/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * SELinux denies an ordinary app /proc/stat, /proc/loadavg and the thermal zones on most devices,
 * so a read that fails is the normal case.
 */
final class SystemStats {
    static final long UNKNOWN = -1L;

    private static final String PROC_STAT = "/proc/stat";
    private static final String PROC_MEMINFO = "/proc/meminfo";
    private static final String PROC_LOADAVG = "/proc/loadavg";
    private static final String THERMAL_ROOT = "/sys/class/thermal";
    private static final String CPU_ROOT = "/sys/devices/system/cpu";
    private static final int MAX_PROC_BYTES = 128 * 1024;

    /**
     * More than one, because a procfs entry can vanish during a read; few, because a denial is
     * permanent.
     */
    private static final int MAX_READ_FAILURES = 3;

    private final String procRoot;
    private final String sysRoot;

    private final java.util.Set<String> abandonedPaths = new java.util.HashSet<>();
    private final Map<String, Integer> consecutiveFailures = new java.util.HashMap<>();

    private CpuTicks previousTicks;
    private List<String> cpuTemperaturePaths;
    private List<String> gpuTemperaturePaths;
    private List<String> cpuFrequencyPaths;

    SystemStats() {
        this("", "");
    }

    SystemStats(String procRoot, String sysRoot) {
        this.procRoot = procRoot;
        this.sysRoot = sysRoot;
    }

    Sample sample() {
        Sample sample = new Sample();

        CpuTicks ticks = parseCpuTicks(readOrNull(procRoot + PROC_STAT));
        sample.cpuBusyPercent = busyPercent(previousTicks, ticks);
        if (ticks != null) {
            previousTicks = ticks;
        }

        Map<String, Long> meminfo = parseMeminfoKb(readOrNull(procRoot + PROC_MEMINFO));
        sample.memTotalKb = valueOrUnknown(meminfo, "MemTotal");
        sample.memAvailableKb = valueOrUnknown(meminfo, "MemAvailable");
        sample.swapTotalKb = valueOrUnknown(meminfo, "SwapTotal");
        sample.swapFreeKb = valueOrUnknown(meminfo, "SwapFree");

        sample.loadAverage = parseLoadAverage(readOrNull(procRoot + PROC_LOADAVG));

        if (cpuTemperaturePaths == null) {
            // Zone types never change at runtime, and there can be about 30.
            classifyThermalZones();
        }
        sample.cpuTemperatureC = maxTemperature(cpuTemperaturePaths);
        sample.gpuTemperatureC = maxTemperature(gpuTemperaturePaths);

        if (cpuFrequencyPaths == null) {
            cpuFrequencyPaths = findCpuFrequencyPaths();
        }
        sample.cpuMaxFrequencyKhz = maxLong(cpuFrequencyPaths);

        return sample;
    }

    static final class Sample {
        double cpuBusyPercent = Double.NaN;
        long memTotalKb = UNKNOWN;
        long memAvailableKb = UNKNOWN;
        long swapTotalKb = UNKNOWN;
        long swapFreeKb = UNKNOWN;
        double cpuTemperatureC = Double.NaN;
        double gpuTemperatureC = Double.NaN;
        long cpuMaxFrequencyKhz = UNKNOWN;
        double[] loadAverage;

        long memUsedKb() {
            if (memTotalKb == UNKNOWN || memAvailableKb == UNKNOWN) {
                return UNKNOWN;
            }
            return memTotalKb - memAvailableKb;
        }

        long swapUsedKb() {
            if (swapTotalKb == UNKNOWN || swapFreeKb == UNKNOWN) {
                return UNKNOWN;
            }
            return swapTotalKb - swapFreeKb;
        }
    }

    static final class CpuTicks {
        final long total;
        final long idle;

        CpuTicks(long total, long idle) {
            this.total = total;
            this.idle = idle;
        }
    }

    static CpuTicks parseCpuTicks(String procStat) {
        if (procStat == null) {
            return null;
        }
        for (String line : procStat.split("\n")) {
            if (!line.startsWith("cpu ")) {
                continue;
            }
            String[] fields = line.trim().split("\\s+");
            long total = 0;
            long idle = 0;
            for (int index = 1; index < fields.length; index++) {
                long value;
                try {
                    value = Long.parseLong(fields[index]);
                } catch (NumberFormatException malformed) {
                    return null;
                }
                total += value;
                // Fields 4 and 5 are idle and iowait; a core waiting on I/O is not doing work.
                if (index == 4 || index == 5) {
                    idle += value;
                }
            }
            return total > 0 ? new CpuTicks(total, idle) : null;
        }
        return null;
    }

    static double busyPercent(CpuTicks previous, CpuTicks current) {
        if (previous == null || current == null) {
            return Double.NaN;
        }
        long totalDelta = current.total - previous.total;
        long idleDelta = current.idle - previous.idle;
        if (totalDelta <= 0 || idleDelta < 0) {
            // Counters only advance; anything else means the track was lost (suspend, wrap,
            // reorder).
            return Double.NaN;
        }
        double busy = 100.0 * (totalDelta - idleDelta) / totalDelta;
        return Math.max(0.0, Math.min(100.0, busy));
    }

    static Map<String, Long> parseMeminfoKb(String meminfo) {
        Map<String, Long> values = new HashMap<>();
        if (meminfo == null) {
            return values;
        }
        for (String line : meminfo.split("\n")) {
            int colon = line.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            String key = line.substring(0, colon).trim();
            String[] fields = line.substring(colon + 1).trim().split("\\s+");
            if (fields.length == 0) {
                continue;
            }
            try {
                values.put(key, Long.parseLong(fields[0]));
            } catch (NumberFormatException malformed) {
            }
        }
        return values;
    }

    static double[] parseLoadAverage(String loadavg) {
        if (loadavg == null) {
            return null;
        }
        String[] fields = loadavg.trim().split("\\s+");
        if (fields.length < 3) {
            return null;
        }
        try {
            return new double[] {
                Double.parseDouble(fields[0]),
                Double.parseDouble(fields[1]),
                Double.parseDouble(fields[2]),
            };
        } catch (NumberFormatException malformed) {
            return null;
        }
    }

    /**
     * A raw zone reading in Celsius. Devices report millidegrees ({@code 37000}), tenths or whole
     * degrees through the same interface, and only the magnitude tells them apart.
     */
    static double thermalZoneToCelsius(long raw) {
        double value = raw;
        if (Math.abs(value) >= 10_000) {
            return value / 1000.0;
        }
        if (Math.abs(value) >= 1_000) {
            return value / 100.0;
        }
        if (Math.abs(value) >= 200) {
            return value / 10.0;
        }
        return value;
    }

    static String formatOverlay(Sample sample, RuntimeFacts runtime) {
        StringBuilder text = new StringBuilder();
        text.append("CPU ").append(percent(sample.cpuBusyPercent));
        if (sample.cpuMaxFrequencyKhz != UNKNOWN) {
            text.append("  ").append(String.format(Locale.US, "%.2fGHz",
                    sample.cpuMaxFrequencyKhz / 1_000_000.0));
        }
        if (sample.loadAverage != null) {
            text.append("  load ").append(String.format(Locale.US, "%.2f", sample.loadAverage[0]));
        }

        long memPercent = usedPercent(sample.memUsedKb(), sample.memTotalKb);
        text.append('\n').append("RAM ").append(mib(sample.memUsedKb()))
                .append('/').append(mib(sample.memTotalKb));
        if (memPercent >= 0) {
            text.append("  ").append(memPercent).append('%');
        }

        text.append('\n').append("ZRAM ").append(mib(sample.swapUsedKb()))
                .append('/').append(mib(sample.swapTotalKb));

        text.append('\n').append("TEMP ").append(celsius(sample.cpuTemperatureC)).append("cpu  ")
                .append(celsius(sample.gpuTemperatureC)).append("gpu");

        if (runtime.batteryPresent) {
            text.append('\n').append("BAT ").append(runtime.batteryPercent < 0
                    ? "--" : Math.round(runtime.batteryPercent) + "% " + chargeStateLabel(runtime));
        } else {
            text.append('\n').append("MAINS").append(mainsReadings(runtime));
        }

        text.append('\n').append("IP ")
                .append(runtime.ipAddress == null || runtime.ipAddress.isEmpty()
                        ? "--" : runtime.ipAddress)
                .append("  ").append(runtime.wifiRssiDbm == UNKNOWN
                        ? "--" : runtime.wifiRssiDbm + "dBm");

        text.append('\n').append("WEB ").append(runtime.rendererDeaths).append(" deaths  ")
                .append(runtime.lastRendererDeathAgoMs < 0
                        ? "never" : duration(runtime.lastRendererDeathAgoMs) + " ago");

        text.append('\n').append("UP ").append(duration(runtime.appUptimeMs));

        if (pageErrorIsCurrent(runtime)) {
            text.append('\n').append("ERR ").append(runtime.lastPageError);
        }
        return text.toString();
    }

    /**
     * Only tags TextView honours (font color, b, br); the platform silently drops others. An
     * unavailable figure is --, never a missing line, which would move the rows under it.
     */
    static String formatOverlayHtml(Sample sample, RuntimeFacts runtime) {
        StringBuilder html = new StringBuilder();

        row(html, "CPU", colored(percent(sample.cpuBusyPercent), cpuColor(sample.cpuBusyPercent))
                + (sample.cpuMaxFrequencyKhz == UNKNOWN ? "" : dim("  ")
                        + colored(String.format(Locale.US, "%.2fGHz",
                                sample.cpuMaxFrequencyKhz / 1_000_000.0), VALUE))
                + (sample.loadAverage == null ? "" : dim("  load ")
                        + colored(String.format(Locale.US, "%.2f", sample.loadAverage[0]), VALUE)));

        long memPercent = usedPercent(sample.memUsedKb(), sample.memTotalKb);
        row(html, "RAM", colored(mib(sample.memUsedKb()) + "/" + mib(sample.memTotalKb),
                memoryColor(memPercent))
                + (memPercent < 0 ? "" : dim("  ") + colored(memPercent + "%",
                        memoryColor(memPercent))));

        long swapPercent = usedPercent(sample.swapUsedKb(), sample.swapTotalKb);
        row(html, "ZRAM", colored(mib(sample.swapUsedKb()) + "/" + mib(sample.swapTotalKb),
                swapColor(swapPercent)));

        row(html, "TEMP", colored(celsius(sample.cpuTemperatureC),
                temperatureColor(sample.cpuTemperatureC))
                + dim("cpu  ") + colored(celsius(sample.gpuTemperatureC),
                        temperatureColor(sample.gpuTemperatureC)) + dim("gpu"));

        if (runtime.batteryPresent) {
            row(html, "BAT", runtime.batteryPercent < 0
                    ? colored("--", LABEL)
                    : colored(Math.round(runtime.batteryPercent) + "%",
                            batteryColor(runtime.batteryPercent, runtime.charging))
                            + dim(" " + chargeStateLabel(runtime)));
        } else {
            row(html, "MAINS", colored(mainsReadings(runtime).trim(), VALUE));
        }

        row(html, "IP", colored(runtime.ipAddress == null || runtime.ipAddress.isEmpty()
                        ? "--" : escapeHtml(runtime.ipAddress), VALUE)
                + dim("   ")
                + (runtime.wifiRssiDbm == UNKNOWN
                        ? colored("--", LABEL)
                        : colored(runtime.wifiRssiDbm + "dBm", wifiColor(runtime.wifiRssiDbm))));

        row(html, "WEB", colored(Integer.toString(runtime.rendererDeaths),
                runtime.rendererDeaths == 0 ? OK : BAD)
                + dim(" deaths   ")
                + colored(runtime.lastRendererDeathAgoMs < 0
                        ? "never" : duration(runtime.lastRendererDeathAgoMs) + " ago",
                        runtime.lastRendererDeathAgoMs < 0 ? VALUE : WARN));

        row(html, "UP", colored(duration(runtime.appUptimeMs), VALUE));

        if (pageErrorIsCurrent(runtime)) {
            row(html, "ERR", colored(escapeHtml(clip(runtime.lastPageError, 40)), BAD));
        }
        return html.toString();
    }

    private static final String OK = "#8EE88A";
    private static final String WARN = "#FFDF8F";
    private static final String BAD = "#FF6F91";
    private static final String VALUE = "#CDD6F4";
    private static final String LABEL = "#9399B2";
    private static final String[][] LIGHT = {
        {OK, "#227212"}, {WARN, "#905600"}, {BAD, "#c60e36"},
        {VALUE, "#4c4f69"}, {LABEL, "#606276"},
    };

    static String forLightSurface(String html) {
        for (String[] pair : LIGHT) {
            html = html.replace(pair[0], pair[1]);
        }
        return html;
    }

    private static void row(StringBuilder html, String label, String value) {
        if (html.length() > 0) {
            html.append("<br>");
        }
        html.append("<font color=\"").append(LABEL).append("\">").append(label)
                .append(' ').append("</font>").append(value);
    }

    private static String colored(String text, String color) {
        return "<font color=\"" + color + "\"><b>" + text + "</b></font>";
    }

    private static String dim(String text) {
        return "<font color=\"" + LABEL + "\">" + text.replace(" ", "&nbsp;") + "</font>";
    }

    static long usedPercent(long used, long total) {
        if (used == UNKNOWN || total <= 0) {
            return -1;
        }
        return Math.round(100.0 * used / total);
    }

    static String cpuColor(double busyPercent) {
        if (Double.isNaN(busyPercent)) {
            return LABEL;
        }
        return busyPercent < 60 ? OK : busyPercent < 85 ? WARN : BAD;
    }

    static String memoryColor(long usedPercent) {
        if (usedPercent < 0) {
            return LABEL;
        }
        return usedPercent < 70 ? OK : usedPercent < 88 ? WARN : BAD;
    }

    static String swapColor(long usedPercent) {
        if (usedPercent < 0) {
            return LABEL;
        }
        return usedPercent < 50 ? OK : usedPercent < 80 ? WARN : BAD;
    }

    static String temperatureColor(double celsius) {
        if (Double.isNaN(celsius)) {
            return LABEL;
        }
        return celsius < 55 ? OK : celsius < 70 ? WARN : BAD;
    }

    static String batteryColor(double percent, boolean charging) {
        if (percent < 0) {
            return LABEL;
        }
        if (charging) {
            return OK;
        }
        return percent > 50 ? WARN : BAD;
    }


    static String wifiColor(long rssiDbm) {
        if (rssiDbm == UNKNOWN) {
            return LABEL;
        }
        return rssiDbm > -67 ? OK : rssiDbm > -75 ? WARN : BAD;
    }

    private static String clip(String text, int maxLength) {
        return text.length() <= maxLength ? text : text.substring(0, maxLength - 1) + "…";
    }

    private static String escapeHtml(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    static final class RuntimeFacts {
        long appUptimeMs;
        double batteryPercent = -1;
        boolean batteryPresent = true;
        double mainsVolts = Double.NaN;
        double mainsWatts = Double.NaN;
        boolean charging;
        boolean plugged;
        boolean full;
        long wifiRssiDbm = UNKNOWN;
        String ipAddress = "";
        int rendererDeaths;
        long lastRendererDeathAgoMs = -1;
        long lastPageFinishedAgoMs = -1;
        String lastPageError = "";
        long lastPageErrorAgoMs = -1;
    }

    /** Ages are "how long ago", so a smaller number is more recent. */
    static boolean pageErrorIsCurrent(RuntimeFacts runtime) {
        if (runtime.lastPageError == null || runtime.lastPageError.isEmpty()) {
            return false;
        }
        if (runtime.lastPageErrorAgoMs < 0) {
            return false;
        }
        if (runtime.lastPageFinishedAgoMs < 0) {
            return true;
        }
        return runtime.lastPageErrorAgoMs <= runtime.lastPageFinishedAgoMs;
    }

    /** Android reports full as a charging state. */
    static String chargeStateLabel(RuntimeFacts runtime) {
        if (runtime.batteryPercent < 0) {
            return "";
        }
        // No cable, no charging, whatever any status field claims.
        if (!runtime.plugged) {
            return "discharging";
        }
        if (runtime.full) {
            return "charged";
        }
        return runtime.charging ? "charging" : "on hold";
    }

    /** In EXTRA_PLUGGED 4 is the wireless pad. Android has no notion of PoE. */
    static String powerSource(boolean batteryPresent, int plugged) {
        if (batteryPresent && (plugged & 4) != 0) {
            return "wireless";
        }
        if (!batteryPresent || plugged != 0) {
            return "mains";
        }
        return "battery";
    }

    static String mainsReadings(RuntimeFacts runtime) {
        StringBuilder text = new StringBuilder();
        if (!Double.isNaN(runtime.mainsVolts)) {
            text.append(String.format(Locale.US, " %.1fV", runtime.mainsVolts));
        }
        if (!Double.isNaN(runtime.mainsWatts)) {
            text.append(String.format(Locale.US, " %.1fW", runtime.mainsWatts));
        }
        return text.toString();
    }

    static String percent(double value) {
        return Double.isNaN(value) ? "--%" : Math.round(value) + "%";
    }

    static String celsius(double value) {
        return Double.isNaN(value) ? "--" : String.format(Locale.US, "%.0f°", value);
    }

    static String mib(long kib) {
        return kib == UNKNOWN ? "--" : (kib / 1024) + "M";
    }

    static String duration(long millis) {
        if (millis < 0) {
            return "--";
        }
        long seconds = millis / 1000;
        long days = seconds / 86_400;
        long hours = (seconds % 86_400) / 3_600;
        long minutes = (seconds % 3_600) / 60;
        if (days > 0) {
            return days + "d" + hours + "h";
        }
        if (hours > 0) {
            return hours + "h" + minutes + "m";
        }
        return minutes + "m";
    }

    private void classifyThermalZones() {
        cpuTemperaturePaths = new ArrayList<>();
        gpuTemperaturePaths = new ArrayList<>();
        File root = new File(sysRoot + THERMAL_ROOT);
        File[] zones = root.listFiles();
        if (zones == null) {
            return;
        }
        for (File zone : zones) {
            if (!zone.getName().startsWith("thermal_zone")) {
                continue;
            }
            String type = readOrNull(new File(zone, "type").getPath());
            if (type == null) {
                continue;
            }
            type = type.trim().toLowerCase(Locale.US);
            String temperature = new File(zone, "temp").getPath();
            if (type.contains("gpu")) {
                gpuTemperaturePaths.add(temperature);
            } else if (type.contains("cpu")) {
                // Several zones track the same silicon at different trip points, so the maximum is
                // the honest number.
                cpuTemperaturePaths.add(temperature);
            }
        }
    }

    private List<String> findCpuFrequencyPaths() {
        List<String> paths = new ArrayList<>();
        File root = new File(sysRoot + CPU_ROOT);
        File[] entries = root.listFiles();
        if (entries == null) {
            return paths;
        }
        for (File entry : entries) {
            if (!entry.getName().matches("cpu[0-9]+")) {
                continue;
            }
            File frequency = new File(entry, "cpufreq/scaling_cur_freq");
            if (frequency.exists()) {
                paths.add(frequency.getPath());
            }
        }
        return paths;
    }

    private double maxTemperature(List<String> paths) {
        double highest = Double.NaN;
        if (paths == null) {
            return highest;
        }
        for (String path : paths) {
            long raw = readLong(path);
            if (raw == UNKNOWN) {
                continue;
            }
            double celsius = thermalZoneToCelsius(raw);
            if (Double.isNaN(highest) || celsius > highest) {
                highest = celsius;
            }
        }
        return highest;
    }

    private long maxLong(List<String> paths) {
        long highest = UNKNOWN;
        if (paths == null) {
            return highest;
        }
        for (String path : paths) {
            long value = readLong(path);
            if (value != UNKNOWN && value > highest) {
                highest = value;
            }
        }
        return highest;
    }

    private long readLong(String path) {
        String content = readOrNull(path);
        if (content == null) {
            return UNKNOWN;
        }
        try {
            return Long.parseLong(content.trim());
        } catch (NumberFormatException malformed) {
            return UNKNOWN;
        }
    }

    private static long valueOrUnknown(Map<String, Long> values, String key) {
        Long value = values.get(key);
        return value == null ? UNKNOWN : value;
    }

    /**
     * Several of these files report a size of 0, so the length is bounded explicitly. Each denied
     * read writes a kernel audit record, so a path is given up after a few.
     */
    String readOrNull(String path) {
        if (abandonedPaths.contains(path)) {
            return null;
        }
        StringBuilder content = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new FileReader(path))) {
            char[] buffer = new char[4096];
            int read;
            while ((read = reader.read(buffer)) > 0) {
                content.append(buffer, 0, read);
                if (content.length() > MAX_PROC_BYTES) {
                    break;
                }
            }
        } catch (IOException | RuntimeException unavailable) {
            noteReadFailure(path);
            return null;
        }
        consecutiveFailures.remove(path);
        return content.toString();
    }

    private void noteReadFailure(String path) {
        int failures = consecutiveFailures.getOrDefault(path, 0) + 1;
        if (failures >= MAX_READ_FAILURES) {
            consecutiveFailures.remove(path);
            abandonedPaths.add(path);
        } else {
            consecutiveFailures.put(path, failures);
        }
    }

    boolean hasAbandoned(String path) {
        return abandonedPaths.contains(path);
    }
}
