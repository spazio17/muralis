/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * What is measured on a panel's hardware, or depends on how the panel is mounted, belongs to that
 * panel alone.
 */
final class SensorSettings {
    private SensorSettings() {
    }

    static final Set<String> THIS_PANEL = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "beacons_calibration", "beacons_listening",
            "camera_name", "camera_lens", "camera_size", "camera_orientation", "camera_mirror",
            "camera_flip")));

    static final List<String> THIS_PANEL_PREFIXES = Collections.unmodifiableList(Arrays.asList(
            "proximity_", "microphone_", "tag_seen_"));

    static final String ASLEEP_SUFFIX = "_asleep";

    /** The key comes without {@code sensor_option_}. */
    static boolean shared(String key) {
        if (key == null || THIS_PANEL.contains(key) || key.endsWith(ASLEEP_SUFFIX)) {
            return false;
        }
        for (String prefix : THIS_PANEL_PREFIXES) {
            if (key.startsWith(prefix)) {
                return false;
            }
        }
        return true;
    }
}
