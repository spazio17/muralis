/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

public final class BeaconDistanceTest {
    private BeaconDistanceTest() {
    }

    public static void main(String[] args) {
        require(Double.isNaN(BeaconDistance.average(new int[0])), "no readings, no average");
        require(BeaconDistance.average(new int[] {-60, -62}) == -61, "few readings: all of them");
        int[] tenWithOutliers = {-90, -60, -60, -60, -60, -60, -60, -60, -60, -30};
        require(BeaconDistance.average(tenWithOutliers) == -60,
                "the highest and lowest tenth are left out");
        double nan = Double.NaN;
        require(BeaconDistance.metres(-59, -59, nan, nan) == 1.0, "heard as announced: 1 m");
        require(BeaconDistance.metres(-69, -59, nan, nan) == 2.5,
                "uncalibrated, 10 dB weaker than announced is 2.5 m");
        require(BeaconDistance.metres(-65, -59, -50, -65) == 3.0, "both steps: 3 m reads 3.0");
        require(BeaconDistance.metres(-50, -59, -50, -65) == 1.0, "both steps: 1 m reads 1.0");
        require(BeaconDistance.farProblem(-50, -65) == null, "a room's fade is kept");
        require(BeaconDistance.metres(-75, -59, -75, nan) == 1.0,
                "a beacon announcing too much reads right once calibrated at 1 m");
        require(BeaconDistance.farProblem(-75, -80) != null, "too weak a fade is refused");
        require(BeaconDistance.farProblem(-50, -90) != null, "too steep a fade is refused");
        require(BeaconDistance.metres(-65, -59, -50, -51) == BeaconDistance.metres(-65, -59,
                -50, nan), "a three-metre step no room gives is left out");
        require(BeaconDistance.farProblem(nan, -65) != null, "no power known, no far step");
        require(BeaconDistance.metres(-60, 0, -60, nan) == 1.0,
                "no announced power, calibrated at 1 m: a distance");
        require(Double.isNaN(BeaconDistance.metres(-60, 0, nan, nan)),
                "no announced power, uncalibrated: no distance");
        require(Double.isNaN(BeaconDistance.metres(nan, -59, nan, nan)),
                "nothing heard, no distance");
        System.out.println("BeaconDistanceTest passed");
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
