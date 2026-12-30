/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * Refuses at once instead of delaying the answer: a delay would hold one of the few worker threads
 * and let a guesser take the server down. The table is bounded, because its keys come from outside.
 */
final class AuthThrottle {

    static final int FAILURES_BEFORE_LOCKOUT = 5;
    static final long BASE_LOCKOUT_MS = 30_000L;
    static final long MAX_LOCKOUT_MS = 15 * 60 * 1_000L;
    static final long FORGET_AFTER_MS = 60 * 60 * 1_000L;
    static final int MAX_TRACKED_HOSTS = 64;
    /** Keeps the shift in recordFailure from overflowing. */
    private static final int MAX_ROUNDS = 10;

    private static final class Record {
        int consecutiveFailures;
        int lockoutRounds;
        long lockedUntilMs;
        long lastSeenMs;
    }

    private final Map<String, Record> records = new HashMap<>();

    synchronized long lockedOutFor(String host, long nowMs) {
        Record record = records.get(host);
        if (record == null) {
            return 0L;
        }
        // Also on a refusal, so the record does not age out while the guessing goes on.
        record.lastSeenMs = nowMs;
        long remaining = record.lockedUntilMs - nowMs;
        return remaining > 0L ? remaining : 0L;
    }

    synchronized boolean recordFailure(String host, long nowMs) {
        forgetStale(nowMs);
        Record record = records.get(host);
        if (record == null) {
            if (records.size() >= MAX_TRACKED_HOSTS) {
                evictOne();
            }
            record = new Record();
            records.put(host, record);
        }
        record.lastSeenMs = nowMs;
        record.consecutiveFailures++;
        if (record.consecutiveFailures < FAILURES_BEFORE_LOCKOUT) {
            return false;
        }
        record.consecutiveFailures = 0;
        if (record.lockoutRounds < MAX_ROUNDS) {
            record.lockoutRounds++;
        }
        long lockout = BASE_LOCKOUT_MS << (record.lockoutRounds - 1);
        if (lockout > MAX_LOCKOUT_MS) {
            lockout = MAX_LOCKOUT_MS;
        }
        record.lockedUntilMs = nowMs + lockout;
        return true;
    }

    synchronized void recordSuccess(String host, long nowMs) {
        records.remove(host);
        forgetStale(nowMs);
    }

    synchronized int trackedHosts() {
        return records.size();
    }

    private void forgetStale(long nowMs) {
        Iterator<Map.Entry<String, Record>> entries = records.entrySet().iterator();
        while (entries.hasNext()) {
            Record record = entries.next().getValue();
            boolean lockedOut = record.lockedUntilMs > nowMs;
            if (!lockedOut && nowMs - record.lastSeenMs >= FORGET_AFTER_MS) {
                entries.remove();
            }
        }
    }

    private void evictOne() {
        String victim = null;
        boolean victimLocked = true;
        long victimLastSeen = Long.MAX_VALUE;
        long now = Long.MIN_VALUE;
        for (Map.Entry<String, Record> entry : records.entrySet()) {
            Record record = entry.getValue();
            now = Math.max(now, record.lastSeenMs);
        }
        for (Map.Entry<String, Record> entry : records.entrySet()) {
            Record record = entry.getValue();
            boolean locked = record.lockedUntilMs > now;
            if (victim == null
                    || (victimLocked && !locked)
                    || (victimLocked == locked && record.lastSeenMs < victimLastSeen)) {
                victim = entry.getKey();
                victimLocked = locked;
                victimLastSeen = record.lastSeenMs;
            }
        }
        if (victim != null) {
            records.remove(victim);
        }
    }
}
