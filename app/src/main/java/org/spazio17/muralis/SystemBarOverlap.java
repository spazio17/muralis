/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

/**
 * Below API 30 the platform gives only the visible display frame, which the soft keyboard shrinks
 * as well, so the result is capped at the edge's stable inset.
 */
public final class SystemBarOverlap {

    private SystemBarOverlap() {
    }

    public static int leading(int windowStart, int visibleStart, int stable) {
        return clamp(visibleStart - windowStart, stable);
    }

    public static int trailing(int windowEnd, int visibleEnd, int stable) {
        return clamp(windowEnd - visibleEnd, stable);
    }

    private static int clamp(int measured, int stable) {
        if (stable <= 0 || measured <= 0) {
            return 0;
        }
        return Math.min(measured, stable);
    }
}
