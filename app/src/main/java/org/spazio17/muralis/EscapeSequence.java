/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

final class EscapeSequence {
    static final String TOP_LEFT = "TL";
    static final String TOP_RIGHT = "TR";
    static final String BOTTOM_LEFT = "BL";
    static final String BOTTOM_RIGHT = "BR";

    static final int MIN_LENGTH = 3;
    static final int MAX_LENGTH = 12;
    static final long MAX_GAP_MS = 2_000L;

    private static final List<String> ZONES =
            Arrays.asList(TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT);

    private EscapeSequence() {
    }

    static final class Tap {
        final String zone;
        final long timeMs;

        Tap(String zone, long timeMs) {
            this.zone = zone;
            this.timeMs = timeMs;
        }
    }

    static boolean isZone(String value) {
        return ZONES.contains(value);
    }

    static List<String> parse(String spec) {
        List<String> zones = new ArrayList<>();
        if (spec == null) {
            return zones;
        }
        for (String part : spec.split(",")) {
            String zone = part.trim().toUpperCase(Locale.US);
            if (zone.isEmpty()) {
                continue;
            }
            if (!isZone(zone)) {
                return new ArrayList<>();
            }
            zones.add(zone);
        }
        return zones;
    }

    static String format(List<String> zones) {
        StringBuilder text = new StringBuilder();
        for (String zone : zones) {
            if (text.length() > 0) {
                text.append(',');
            }
            text.append(zone);
        }
        return text.toString();
    }

    static String describe(List<String> zones) {
        if (zones.isEmpty()) {
            return "not set";
        }
        StringBuilder text = new StringBuilder();
        int index = 0;
        while (index < zones.size()) {
            int run = 1;
            while (index + run < zones.size() && zones.get(index + run).equals(zones.get(index))) {
                run++;
            }
            if (text.length() > 0) {
                text.append(", ");
            }
            text.append(name(zones.get(index)));
            if (run > 1) {
                text.append(" x").append(run);
            }
            index += run;
        }
        return text.toString();
    }

    static String name(String zone) {
        switch (zone) {
            case TOP_LEFT: return "top-left";
            case TOP_RIGHT: return "top-right";
            case BOTTOM_LEFT: return "bottom-left";
            case BOTTOM_RIGHT: return "bottom-right";
            default: return zone;
        }
    }

    static boolean isValid(List<String> zones) {
        if (zones.size() < MIN_LENGTH || zones.size() > MAX_LENGTH) {
            return false;
        }
        for (String zone : zones) {
            if (!isZone(zone)) {
                return false;
            }
        }
        return true;
    }

    static boolean matchesTail(List<Tap> taps, List<String> sequence, long maxGapMs) {
        if (sequence.isEmpty() || taps.size() < sequence.size()) {
            return false;
        }
        int offset = taps.size() - sequence.size();
        for (int index = 0; index < sequence.size(); index++) {
            Tap tap = taps.get(offset + index);
            if (!tap.zone.equals(sequence.get(index))) {
                return false;
            }
            if (index > 0) {
                long gap = tap.timeMs - taps.get(offset + index - 1).timeMs;
                if (gap < 0 || gap > maxGapMs) {
                    return false;
                }
            }
        }
        return true;
    }

    static List<Tap> trim(List<Tap> taps, long nowMs, long maxGapMs, int maxLength) {
        List<Tap> kept = new ArrayList<>();
        for (Tap tap : taps) {
            if (nowMs - tap.timeMs <= maxGapMs * maxLength) {
                kept.add(tap);
            }
        }
        while (kept.size() > maxLength) {
            kept.remove(0);
        }
        return kept;
    }
}
