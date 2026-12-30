/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import java.util.Arrays;

/**
 * The log-distance model: d = 10^((t - r) / (10 n)), with r the averaged signal, t the signal at
 * one metre and n how fast the signal fades.
 */
final class BeaconDistance {
    private BeaconDistance() {
    }

    static final long WINDOW_MS = 20_000;
    static final double TRIM = 0.1;
    /** 2 in open air, more indoors. */
    static final double ROOM_FADE = 2.5;
    static final double LEAST_FADE = 1.5;
    static final double MOST_FADE = 5;
    static final double FAR_METRES = 3;

    static double average(int[] readings) {
        if (readings == null || readings.length == 0) {
            return Double.NaN;
        }
        int[] sorted = readings.clone();
        Arrays.sort(sorted);
        int drop = (int) Math.floor(sorted.length * TRIM);
        double sum = 0;
        int count = 0;
        for (int index = drop; index < sorted.length - drop; index++) {
            sum += sorted[index];
            count++;
        }
        return sum / count;
    }

    static double atOneMetre(int announced, double heardAtOneMetre) {
        if (!Double.isNaN(heardAtOneMetre)) {
            return heardAtOneMetre;
        }
        return announced == 0 ? Double.NaN : announced;
    }

    static double fade(double atOneMetre, double heardAtThreeMetres) {
        return (atOneMetre - heardAtThreeMetres) / (10 * Math.log10(FAR_METRES));
    }

    static String farProblem(double atOneMetre, double heardAtThreeMetres) {
        if (Double.isNaN(atOneMetre)) {
            return "the beacon announces no power; calibrate the beacon at 1 m first";
        }
        double fade = fade(atOneMetre, heardAtThreeMetres);
        if (fade < LEAST_FADE) {
            return "the signal at 3 m is hardly weaker than at 1 m: check both distances, or "
                    + "raise the beacon's transmit power and calibrate all distances again";
        }
        if (fade > MOST_FADE) {
            return "the signal at 3 m is far weaker than at 1 m: check both distances, and "
                    + "that nothing stands between the beacon and the panel";
        }
        return null;
    }

    static double metres(double rssi, int announced, double heardAtOneMetre,
            double heardAtThreeMetres) {
        if (Double.isNaN(rssi) || rssi == 0) {
            return Double.NaN;
        }
        double atOneMetre = atOneMetre(announced, heardAtOneMetre);
        if (Double.isNaN(atOneMetre) || atOneMetre >= 0) {
            return Double.NaN;
        }
        double fade = Double.isNaN(heardAtThreeMetres)
                || farProblem(atOneMetre, heardAtThreeMetres) != null
                ? ROOM_FADE : fade(atOneMetre, heardAtThreeMetres);
        double metres = Math.pow(10, (atOneMetre - rssi) / (10 * fade));
        return Math.round(metres * 10) / 10.0;
    }
}
