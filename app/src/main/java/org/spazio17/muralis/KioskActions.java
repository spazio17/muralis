/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

final class KioskActions {
    static final String UI_CONTROL = "org.spazio17.muralis.action.UI_CONTROL";
    /**
     * RECEIVER_NOT_EXPORTED exists only from API 33, and before Android 14 a context-registered
     * receiver was exported without it, so any app could have blanked or repointed the panel.
     */
    static final String PERMISSION_UI_CONTROL = "org.spazio17.muralis.permission.UI_CONTROL";
    static final String EXTRA_COMMAND = "command";
    static final String EXTRA_BRIGHTNESS = "brightness_percent";
    static final String EXTRA_URL = "url";
    /** The film is drawn only for FILM, or the power button would light up a black screen. */
    static final String EXTRA_DISPLAY_OFF_METHOD = "display_off_method";

    private KioskActions() {
    }
}
