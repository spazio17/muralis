/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

public final class SystemBarOverlapTest {
    public static void main(String[] args) {
        testHiddenBarsCollapseToNothing();
        testVisibleBarsAreMeasured();
        testWindowLaidOutBelowTheBars();
        testKeyboardCannotInflateAnEdge();
        testDensityIsNeverAssumed();
        testGarbageIsClamped();
        System.out.println("SystemBarOverlapTest passed");
    }

    private static void testHiddenBarsCollapseToNothing() {
        require(SystemBarOverlap.trailing(800, 800, 0) == 0, "hidden bottom bar must be zero");
        require(SystemBarOverlap.leading(0, 0, 0) == 0, "hidden status bar must be zero");
        // Also where the frame still reports the old height, as SYSTEM_UI_FLAG_LAYOUT_STABLE makes
        // it.
        require(SystemBarOverlap.trailing(800, 752, 0) == 0,
                "a hidden bar must be zero even if something still reports its height");
    }

    private static void testVisibleBarsAreMeasured() {
        require(SystemBarOverlap.leading(0, 24, 24) == 24, "a visible status bar must measure 24");
        require(SystemBarOverlap.trailing(800, 752, 48) == 48,
                "a visible navigation bar must measure 48");
        require(SystemBarOverlap.trailing(1280, 1232, 48) == 48,
                "a side navigation bar must measure the same way");
        require(SystemBarOverlap.leading(0, 48, 48) == 48, "a left-hand bar must measure too");
    }

    /**
     * Before Android 15 the window itself begins below the status bar and ends above the navigation
     * bar.
     */
    private static void testWindowLaidOutBelowTheBars() {
        require(SystemBarOverlap.leading(24, 24, 24) == 0,
                "a window that starts below the bar must not be shifted again");
        require(SystemBarOverlap.trailing(752, 752, 48) == 0,
                "a window that ends above the bar must not be shifted again");
    }

    /** Below API 30 the soft keyboard shrinks the visible frame too, while the bars are hidden. */
    private static void testKeyboardCannotInflateAnEdge() {
        require(SystemBarOverlap.trailing(800, 448, 0) == 0,
                "a keyboard must not conjure a bar that is hidden");
        require(SystemBarOverlap.trailing(800, 448, 48) == 48,
                "a keyboard must not inflate a visible bar past its own height");
    }

    private static void testDensityIsNeverAssumed() {
        require(SystemBarOverlap.trailing(600, 552, 48) == 48, "160dpi bar");
        require(SystemBarOverlap.trailing(1200, 1128, 72) == 72, "240dpi bar");
        require(SystemBarOverlap.trailing(2000, 1940, 60) == 60, "an edge-to-edge phone's figure");
    }

    private static void testGarbageIsClamped() {
        require(SystemBarOverlap.leading(100, 40, 24) == 0,
                "a visible region starting before the window must clamp to zero");
        require(SystemBarOverlap.trailing(800, 900, 48) == 0,
                "a visible region ending after the window must clamp to zero");
        require(SystemBarOverlap.leading(0, 500, 24) == 24, "an absurd frame must cap at one bar");
        require(SystemBarOverlap.trailing(800, 300, -5) == 0, "a negative cap must not go negative");
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
