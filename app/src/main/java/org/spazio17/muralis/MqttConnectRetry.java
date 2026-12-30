/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

/**
 * Paho reconnects only a connection that once stood: after a first connect that fails, as when a
 * panel boots faster than its broker, it never tries again.
 */
final class MqttConnectRetry {
    static final long FIRST_DELAY_MS = 15_000L;
    static final long MAX_DELAY_MS = 300_000L;

    private MqttConnectRetry() {
    }

    static long delayMs(int failures) {
        if (failures < 1) {
            throw new IllegalArgumentException("failures must be at least 1");
        }
        // Capped before the shift could overflow.
        int doublings = Math.min(failures - 1, 10);
        return Math.min(FIRST_DELAY_MS << doublings, MAX_DELAY_MS);
    }
}
