/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

/** Times are on a clock that a change of the date cannot move. */
final class IntegrationSchedule {
    static final int FAILURES_UNAVAILABLE = 3;
    static final long RETRY_AFTER_MAX_MS = 60 * 60_000L;

    private final long intervalMs;
    private final long floorMs;
    private long nextAtMs;
    private long lastStartMs = Long.MIN_VALUE / 2;
    private int failures;
    private boolean credentialsRefused;
    private boolean hasData;
    private long requestedAtMs = Long.MIN_VALUE;
    private long retryUntilMs = Long.MIN_VALUE;

    IntegrationSchedule(long intervalMs, long floorMs, long nowMs) {
        this.floorMs = Math.max(1_000L, floorMs);
        this.intervalMs = Math.max(this.floorMs, intervalMs);
        this.nextAtMs = nowMs;
    }

    synchronized boolean start(long nowMs) {
        if (credentialsRefused || nowMs < nextAtMs || nowMs - lastStartMs < floorMs) {
            return false;
        }
        lastStartMs = nowMs;
        nextAtMs = nowMs + intervalMs;
        requestedAtMs = Long.MIN_VALUE;
        return true;
    }

    synchronized void succeeded() {
        failures = 0;
        hasData = true;
        retryUntilMs = Long.MIN_VALUE;
        nextAtMs = lastStartMs + intervalMs;
        keepRequest();
    }

    /**
     * A poll asked for while one was running still runs, at the floor: that poll's answer may
     * predate a change just written.
     */
    private void keepRequest() {
        if (requestedAtMs != Long.MIN_VALUE) {
            nextAtMs = Math.min(nextAtMs, Math.max(Math.max(requestedAtMs, lastStartMs + floorMs),
                    retryUntilMs));
        }
    }

    synchronized boolean failed(long nowMs, long retryAfterMs) {
        failures++;
        long retry = Math.min(Math.max(0, retryAfterMs), RETRY_AFTER_MAX_MS);
        retryUntilMs = retryAfterMs > 0 ? nowMs + retry : Long.MIN_VALUE;
        nextAtMs = nowMs + Math.max(intervalMs, retry);
        keepRequest();
        return failures >= FAILURES_UNAVAILABLE;
    }

    synchronized void credentialsRefused() {
        credentialsRefused = true;
    }

    synchronized void credentialsReplaced(long nowMs) {
        credentialsRefused = false;
        failures = 0;
        hasData = false;
        retryUntilMs = Long.MIN_VALUE;
        nextAtMs = nowMs;
    }

    synchronized boolean needsCredentials() {
        return credentialsRefused;
    }

    synchronized boolean unavailable() {
        return !hasData || credentialsRefused || failures >= FAILURES_UNAVAILABLE;
    }

    synchronized boolean pollNow(long nowMs) {
        if (credentialsRefused) {
            return false;
        }
        nextAtMs = Math.max(Math.max(nowMs, lastStartMs + floorMs), retryUntilMs);
        requestedAtMs = nowMs;
        return nextAtMs == nowMs;
    }

    synchronized long nextAtMs() {
        return nextAtMs;
    }
}
