/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

/**
 * For an HTTP 502 the WebView reports onReceivedHttpError, onPageStarted and onPageFinished, so no
 * callback may cancel or issue a load: only KioskActivity's supervisor starts a reload. A failure
 * is a timestamp, because the failed load's own later callbacks would clear a boolean.
 */
final class RecoveryPolicy {
    static final long RELOAD_BACKOFF_MS = 10_000L;
    /** A server that accepts the connection and never answers fires no callback. */
    static final long LOAD_TIMEOUT_MS = 60_000L;
    /**
     * For the one load after a renderer's death. Every retry after it uses LOAD_TIMEOUT_MS, so a
     * slow dashboard is not caught in a reload loop.
     */
    static final long RENDERER_DEATH_LOAD_TIMEOUT_MS = 25_000L;
    /**
     * The page must also have changed once, because a static page looks the same as a frozen one.
     */
    static final int FROZEN_PAGE_STALE_CHECKS_TO_TRIGGER = 3;
    static final long LOAD_FAILURE_WINDOW_MS = 5_000L;

    private long loadStartedAtMs;
    private long nextRetryAtMs;
    private long loadFailedAtMs;
    private boolean loadFollowsRendererDeath;
    private String lastPageFingerprint;
    private int unchangedPageChecks;
    private boolean sawPageChange;

    void beginLoad(long nowMs) {
        loadStartedAtMs = nowMs;
        nextRetryAtMs = 0;
        loadFailedAtMs = 0;
        resetFingerprintTracking();
    }

    void reset() {
        loadStartedAtMs = 0;
        nextRetryAtMs = 0;
        loadFailedAtMs = 0;
        loadFollowsRendererDeath = false;
        resetFingerprintTracking();
    }

    void recordLoadFailure(long nowMs) {
        loadFailedAtMs = nowMs;
        nextRetryAtMs = nowMs + RELOAD_BACKOFF_MS;
    }

    /** Not beginLoad: clearing nextRetryAtMs here would cancel a pending recovery. */
    void pageStarted(long nowMs) {
        loadStartedAtMs = nowMs;
        resetFingerprintTracking();
    }

    /** A proxy's 502 error page loads perfectly well. */
    boolean pageFinished(long nowMs) {
        if (nowMs - loadFailedAtMs < LOAD_FAILURE_WINDOW_MS) {
            return false;
        }
        loadStartedAtMs = 0;
        nextRetryAtMs = 0;
        loadFollowsRendererDeath = false;
        return true;
    }

    /** Called after the rebuild, never before: the rebuild runs {@link #reset()}. */
    void markLoadFollowsRendererDeath() {
        loadFollowsRendererDeath = true;
    }

    boolean settled() {
        return loadStartedAtMs == 0 && nextRetryAtMs == 0;
    }

    String checkHungLoad(long nowMs) {
        long loadTimeoutMs = loadFollowsRendererDeath
                ? RENDERER_DEATH_LOAD_TIMEOUT_MS : LOAD_TIMEOUT_MS;
        if (nextRetryAtMs == 0 && loadStartedAtMs != 0
                && nowMs - loadStartedAtMs > loadTimeoutMs) {
            loadFailedAtMs = nowMs;
            nextRetryAtMs = nowMs;
            return "load timed out after " + loadTimeoutMs + "ms";
        }
        return null;
    }

    boolean retryDue(long nowMs) {
        return nextRetryAtMs != 0 && nowMs >= nextRetryAtMs;
    }

    /** The fingerprints go too, or a frozen-page reload would repeat every fifteen minutes. */
    void issueLoad(long nowMs) {
        loadFollowsRendererDeath = false;
        beginLoad(nowMs);
    }

    boolean recordFingerprint(String fingerprint) {
        if (fingerprint.equals(lastPageFingerprint)) {
            unchangedPageChecks++;
        } else {
            if (lastPageFingerprint != null) {
                sawPageChange = true;
            }
            lastPageFingerprint = fingerprint;
            unchangedPageChecks = 0;
        }
        if (sawPageChange && unchangedPageChecks >= FROZEN_PAGE_STALE_CHECKS_TO_TRIGGER) {
            unchangedPageChecks = 0;
            return true;
        }
        return false;
    }

    private void resetFingerprintTracking() {
        lastPageFingerprint = null;
        unchangedPageChecks = 0;
        sawPageChange = false;
    }
}
