/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * No Android API describes a charger, and vendors fill different files, in micro-units throughout.
 * voltage_max is a rating, not a measurement, and is ignored.
 */
final class PowerSupply {
    static final class Mains {
        final double volts;
        final double watts;

        Mains(double volts, double watts) {
            this.volts = volts;
            this.watts = watts;
        }
    }

    private PowerSupply() {
    }

    static Mains readMains(File root) {
        File[] supplies = root.listFiles();
        if (supplies == null) {
            return null;
        }
        Mains best = null;
        int bestScore = -1;
        for (File supply : supplies) {
            String type = read(supply, "type");
            if (type == null || type.equalsIgnoreCase("Battery") || type.equalsIgnoreCase("BMS")) {
                continue;
            }
            if (!"1".equals(read(supply, "online"))) {
                continue;
            }
            double volts = positive(micro(read(supply, "voltage_now")));
            // Vendors differ in the sign of current and power; a zero reading is no reading.
            double watts = positive(Math.abs(micro(read(supply, "power_now"))));
            if (Double.isNaN(watts)) {
                double amps = positive(Math.abs(micro(read(supply, "current_now"))));
                if (!Double.isNaN(volts) && !Double.isNaN(amps)) {
                    watts = volts * amps;
                }
            }
            int score = (Double.isNaN(volts) ? 0 : 1) + (Double.isNaN(watts) ? 0 : 2);
            if (score > bestScore) {
                best = new Mains(volts, watts);
                bestScore = score;
            }
        }
        return best;
    }

    private static String read(File supply, String name) {
        try {
            return new String(Files.readAllBytes(new File(supply, name).toPath()),
                    StandardCharsets.US_ASCII).trim();
        } catch (IOException | RuntimeException unreadable) {
            return null;
        }
    }

    private static double micro(String text) {
        if (text == null || text.isEmpty()) {
            return Double.NaN;
        }
        try {
            return Long.parseLong(text) / 1_000_000.0;
        } catch (NumberFormatException notANumber) {
            return Double.NaN;
        }
    }

    private static double positive(double value) {
        return value > 0 ? value : Double.NaN;
    }
}
