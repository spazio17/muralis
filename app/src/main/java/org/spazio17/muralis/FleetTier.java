/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import java.util.LinkedHashMap;
import java.util.Map;

/** A modified build can write any block, so every member judges it itself. */
final class FleetTier {
    static final long LEASE_MS = 30L * 24 * 60 * 60 * 1000;
    static final int WARN_AFTER_DAYS = 20;
    static final long RECONFIRM_MS = 12L * 60 * 60 * 1000;
    /** A confirmation further ahead comes from a wrong clock, and would win every later merge. */
    static final long CLOCK_SKEW_MS = 24L * 60 * 60 * 1000;
    static final int MAX_PANELS = 6;
    static final String PACKAGE = "org.spazio17.muralis";
    static final String PRODUCT = "muralis_pro";

    private FleetTier() {
    }

    enum Source { OWN, FLEET, NONE }

    static final class Status {
        final boolean pro;
        final Source source;
        final String confirmedBy;
        final long confirmedMs;
        final long validUntilMs;
        final int daysSinceConfirmed;
        final boolean warn;
        final boolean lapsed;
        final boolean ended;
        String why = "";

        Status(boolean pro, Source source, String confirmedBy, long confirmedMs, long validUntilMs,
                int daysSinceConfirmed, boolean warn) {
            this(pro, source, confirmedBy, confirmedMs, validUntilMs, daysSinceConfirmed, warn,
                    false, false);
        }

        Status(boolean pro, Source source, String confirmedBy, long confirmedMs, long validUntilMs,
                int daysSinceConfirmed, boolean warn, boolean lapsed, boolean ended) {
            this.lapsed = lapsed;
            this.ended = ended;
            this.pro = pro;
            this.source = source;
            this.confirmedBy = confirmedBy;
            this.confirmedMs = confirmedMs;
            this.validUntilMs = validUntilMs;
            this.daysSinceConfirmed = daysSinceConfirmed;
            this.warn = warn;
        }
    }

    /** purchaseJson is kept byte for byte, as signed. */
    static Map<String, Object> confirmed(boolean owned, String panelId, String panelKey,
            long nowMs, String purchaseJson, String purchaseSignature) {
        Map<String, Object> block = new LinkedHashMap<>();
        block.put("tier", owned ? "pro" : "free");
        block.put("confirmed_by", panelId);
        block.put("confirmed_key", panelKey);
        block.put("confirmed", nowMs);
        block.put("valid_until", owned ? nowMs + LEASE_MS : nowMs);
        if (owned) {
            block.put("purchase", purchaseJson);
            block.put("purchase_signature", purchaseSignature);
        }
        return block;
    }

    static String purchaseProblem(Map<String, Object> block, String licenseKey) {
        Object json = block == null ? null : block.get("purchase");
        Object signature = block == null ? null : block.get("purchase_signature");
        if (!(json instanceof String) || !(signature instanceof String)
                || !PurchaseSignature.verify(licenseKey, (String) json, (String) signature)) {
            return "the fleet's Pro carries no purchase Google Play signed";
        }
        Object parsed;
        try {
            parsed = TinyJson.parse((String) json);
        } catch (RuntimeException malformed) {
            return "the fleet's Pro carries no purchase Google Play signed";
        }
        Map<String, Object> purchase = TinyJson.object(parsed);
        if (!PACKAGE.equals(purchase.get("packageName"))
                || !PRODUCT.equals(purchase.get("productId"))
                || !(purchase.get("purchaseState") instanceof Number)
                || ((Number) purchase.get("purchaseState")).intValue() != 0) {
            return "the fleet's Pro carries no purchase of Muralis Pro";
        }
        return null;
    }

    /**
     * A newer confirmation that the wall clock agrees with starts the last time seen again. Without
     * this, a clock that once ran far ahead would keep the panel out of Pro until real time catches
     * up.
     */
    static boolean restartsClock(long confirmedMs, long lastConfirmedMs, long wallMs) {
        return confirmedMs > lastConfirmedMs && Math.abs(wallMs - confirmedMs) <= CLOCK_SKEW_MS;
    }

    /** A clock set back cannot turn this back. After a reboot the time since boot starts again. */
    static long monotonicNow(long wallMs, long elapsedMs, long lastSeenMs, long lastElapsedMs) {
        long carried = elapsedMs >= lastElapsedMs ? lastSeenMs + (elapsedMs - lastElapsedMs)
                : lastSeenMs;
        return Math.max(wallMs, carried);
    }

    /**
     * A panel that does not own Pro writes "free" only over a block it confirmed itself, so that
     * two anchors do not undo each other.
     */
    static boolean shouldWrite(boolean owned, String panelId, String panelKey,
            Map<String, Object> held, long nowMs) {
        boolean heldPro = held != null && "pro".equals(held.get("tier"));
        if (owned) {
            // A confirmation from the future is not trusted by the members: an anchor whose clock
            // ran ahead writes again once the clock is right.
            return !heldPro || nowMs - number(held, "confirmed") >= RECONFIRM_MS
                    || number(held, "confirmed") > nowMs + CLOCK_SKEW_MS;
        }
        Object key = held == null ? null : held.get("confirmed_key");
        return heldPro && (key != null ? panelKey.equals(key)
                : panelId.equals(held.get("confirmed_by")));
    }

    static Status status(boolean ownPurchase, Map<String, Object> block, long nowMs,
            String licenseKey, int panels) {
        if (ownPurchase) {
            boolean leasing = block != null && "pro".equals(block.get("tier"));
            long confirmed = leasing ? number(block, "confirmed") : 0;
            int days = leasing ? (int) Math.max(0, (nowMs - confirmed) / (24L * 60 * 60 * 1000))
                    : 0;
            return new Status(true, Source.OWN, "", confirmed, 0, days,
                    leasing && days >= WARN_AFTER_DAYS);
        }
        if (block == null) {
            return new Status(false, Source.NONE, "", 0, 0, 0, false);
        }
        if (!"pro".equals(block.get("tier"))) {
            return new Status(false, Source.NONE, String.valueOf(block.getOrDefault(
                    "confirmed_by", "")), number(block, "confirmed"), 0, 0, false, false, true);
        }
        long confirmed = number(block, "confirmed");
        long until = Math.min(number(block, "valid_until"), confirmed + LEASE_MS);
        int days = (int) Math.max(0, (nowMs - confirmed) / (24L * 60 * 60 * 1000));
        String purchase = purchaseProblem(block, licenseKey);
        boolean pro = nowMs < until && confirmed <= nowMs + CLOCK_SKEW_MS
                && panels <= MAX_PANELS && purchase == null;
        String by = String.valueOf(block.getOrDefault("confirmed_by", ""));
        Status status = new Status(pro, pro ? Source.FLEET : Source.NONE, by, confirmed, until,
                days, pro && days >= WARN_AFTER_DAYS, !pro, false);
        if (!pro) {
            status.why = purchase != null ? purchase : panels > MAX_PANELS ? "the fleet lists "
                    + panels + " panels; Pro covers " + MAX_PANELS : "";
        }
        return status;
    }

    static Map<String, Object> newer(Map<String, Object> a, Map<String, Object> b, long nowMs) {
        if (a == null || a.isEmpty()) {
            return b;
        }
        if (b == null || b.isEmpty()) {
            return a;
        }
        boolean aAhead = number(a, "confirmed") > nowMs + CLOCK_SKEW_MS;
        boolean bAhead = number(b, "confirmed") > nowMs + CLOCK_SKEW_MS;
        if (aAhead != bAhead) {
            return aAhead ? b : a;
        }
        return number(b, "confirmed") > number(a, "confirmed") ? b : a;
    }

    private static long number(Map<String, Object> block, String key) {
        Object value = block == null ? null : block.get(key);
        return value instanceof Number ? ((Number) value).longValue() : 0;
    }
}
