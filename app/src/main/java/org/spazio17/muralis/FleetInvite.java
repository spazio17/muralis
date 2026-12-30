/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import java.security.SecureRandom;
import java.util.Locale;

/** Times are on FleetServer.joinClock, which a change of the date cannot move. */
final class FleetInvite {
    static final long LIFETIME_MS = 10 * 60_000L;
    static final int MAX_FAILED = 5;
    /** A flood of knocks cannot run one adoption per call. */
    static final long KNOCK_SPACING_MS = 2_000L;

    static final FleetInvite shared = new FleetInvite(new SecureRandom());

    private final SecureRandom random;
    private String code;
    private long expiresAt;
    private int failed;
    private boolean adding;
    private long lastKnock = Long.MIN_VALUE / 2;
    private String result = "";

    FleetInvite(SecureRandom random) {
        this.random = random;
    }

    synchronized String open(long now) {
        code = String.format(Locale.ROOT, "%08d", random.nextInt(100_000_000));
        expiresAt = now + LIFETIME_MS;
        failed = 0;
        adding = false;
        lastKnock = Long.MIN_VALUE / 2;
        result = "";
        return code;
    }

    synchronized void cancel() {
        code = null;
        adding = false;
        result = "";
    }

    synchronized String code(long now) {
        if (code != null && now >= expiresAt) {
            code = null;
            adding = false;
            result = "Invitation ran out.";
        }
        return code;
    }

    synchronized boolean isOpen(long now) {
        return code(now) != null;
    }

    synchronized long expiresAt() {
        return expiresAt;
    }

    synchronized String take(long now) {
        if (code(now) == null || adding || now - lastKnock < KNOCK_SPACING_MS) {
            return null;
        }
        adding = true;
        lastKnock = now;
        return code;
    }

    synchronized void joined(String id) {
        code = null;
        adding = false;
        result = id + " joined the fleet.";
    }

    synchronized void failed(String why) {
        adding = false;
        if (code == null) {
            return;
        }
        if (++failed >= MAX_FAILED) {
            code = null;
            result = "Closed after " + MAX_FAILED + " failed tries.";
        }
    }

    synchronized String result() {
        return result;
    }

    static String extra(String id, String address, int port, String spki, String code,
            long untilWallMs) {
        return FleetJoin.qrContent(id, address, port, spki, code) + ";until=" + untilWallMs;
    }

    static long until(String extra) {
        if (extra == null) {
            return 0;
        }
        for (String part : extra.split(";")) {
            if (part.startsWith("until=") && part.substring(6).matches("[0-9]{1,15}")) {
                return Long.parseLong(part.substring(6));
            }
        }
        return 0;
    }
}
