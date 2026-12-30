/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Locale;

/**
 * The code never travels: the caller proves it with a Spake2 exchange. Its first two digits are
 * announced on the network, so a typed code is tried only on the panel that shows it. Times are on
 * FleetServer.joinClock, which a change of the date cannot move.
 */
final class FleetJoin {
    static final long CODE_LIFETIME_MS = 10 * 60_000L;
    static final int MAX_WRONG_CODES = 5;
    static final long LOCKOUT_MS = 10 * 60_000L;
    private static final int NAME_LIMIT = 64;

    static final FleetJoin shared = new FleetJoin(new SecureRandom());

    enum Outcome {
        ADMITTED,
        WRONG,
        LOCKED,
        CLOSED
    }

    private final SecureRandom random;
    private String code;
    private long expiresAt;
    private int wrong;
    private long lockedUntil;
    private String pendingCaller;
    private byte[] pendingConfirmation;

    FleetJoin(SecureRandom random) {
        this.random = random;
    }

    synchronized String open(long now) {
        if (now < lockedUntil) {
            return null;
        }
        code = String.format(Locale.ROOT, "%08d", random.nextInt(100_000_000));
        expiresAt = now + CODE_LIFETIME_MS;
        wrong = 0;
        pendingCaller = null;
        return code;
    }

    synchronized String openGiven(String given, long now, long lifetimeMs) {
        if (now < lockedUntil || given == null || !given.matches("[0-9]{8}") || lifetimeMs <= 0) {
            return null;
        }
        code = given;
        expiresAt = now + Math.min(lifetimeMs, FleetInvite.LIFETIME_MS);
        wrong = 0;
        pendingCaller = null;
        return code;
    }

    synchronized void close() {
        code = null;
        pendingCaller = null;
    }

    synchronized String tag(long now) {
        String current = code(now);
        return current == null ? "" : current.substring(0, 2);
    }

    synchronized String code(long now) {
        if (code != null && now >= expiresAt) {
            code = null;
        }
        return code;
    }

    boolean isOpen(long now) {
        return code(now) != null;
    }

    synchronized long expiresAt() {
        return expiresAt;
    }

    synchronized long lockedUntil(long now) {
        return now < lockedUntil ? lockedUntil : 0;
    }

    synchronized int wrongCodes() {
        return wrong;
    }

    static final class Answer {
        final Outcome refused;
        final String share;
        final String confirmation;

        Answer(Outcome refused, String share, String confirmation) {
            this.refused = refused;
            this.share = share;
            this.confirmation = confirmation;
        }
    }

    /** Counts as a try at once, since it lets the caller test one guess. */
    synchronized Answer exchange(String offered, String caller, String own, long now) {
        if (now < lockedUntil) {
            return new Answer(Outcome.LOCKED, null, null);
        }
        String current = code(now);
        if (current == null) {
            return new Answer(Outcome.CLOSED, null, null);
        }
        pendingCaller = null;
        wrong++;
        if (wrong > MAX_WRONG_CODES) {
            code = null;
            wrong = 0;
            lockedUntil = now + LOCKOUT_MS;
            return new Answer(Outcome.LOCKED, null, null);
        }
        Spake2 panel = new Spake2(false, current, random);
        Spake2.Confirmations confirmations = panel.finish(offered, caller, own);
        if (confirmations == null) {
            return new Answer(Outcome.WRONG, null, null);
        }
        pendingCaller = caller;
        pendingConfirmation = confirmations.adopter;
        return new Answer(null, panel.share(), Spake2.hex(confirmations.panel));
    }

    synchronized Outcome confirm(String offered, String caller, long now) {
        if (now < lockedUntil) {
            return Outcome.LOCKED;
        }
        if (code(now) == null) {
            return Outcome.CLOSED;
        }
        boolean right = pendingCaller != null && pendingCaller.equals(caller)
                && Spake2.matches(pendingConfirmation, offered);
        pendingCaller = null;
        if (!right) {
            return Outcome.WRONG;
        }
        code = null;
        wrong = 0;
        return Outcome.ADMITTED;
    }

    static String grouped(String code) {
        return code.length() == 8 ? code.substring(0, 4) + " " + code.substring(4) : code;
    }

    static String qrContent(String id, String address, int port, String spki, String code) {
        return "muralis-join:2;id=" + id + ";addr=" + address + ";port=" + port + ";spki=" + spki
                + ";code=" + code;
    }

    static final class Invitation {
        final String id;
        final String address;
        final int port;
        final String spki;
        final String code;

        Invitation(String id, String address, int port, String spki, String code) {
            this.id = id;
            this.address = address;
            this.port = port;
            this.spki = spki;
            this.code = code;
        }
    }

    private static final String OCTET = "(25[0-5]|2[0-4][0-9]|1[0-9][0-9]|[1-9]?[0-9])";

    static Invitation parseQr(String text) {
        if (text == null || !text.startsWith("muralis-join:2;")) {
            return null;
        }
        java.util.Map<String, String> fields = new java.util.HashMap<>();
        for (String part : text.substring("muralis-join:2;".length()).split(";")) {
            int equals = part.indexOf('=');
            if (equals > 0) {
                fields.put(part.substring(0, equals), part.substring(equals + 1));
            }
        }
        String id = fields.get("id");
        String[] addresses = fields.get("addr") == null ? new String[0]
                : fields.get("addr").split(",");
        String address = addresses.length == 0 ? null : addresses[0];
        String port = fields.get("port");
        String spki = fields.get("spki");
        String code = fields.get("code");
        // A literal address only, never a name a lookup would resolve.
        if (id == null || !id.matches("[A-Za-z0-9._-]{1,64}") || address == null
                || !(address.matches("(" + OCTET + "\\.){3}" + OCTET)
                        || address.matches("[0-9A-Fa-f:]{2,39}") && address.contains(":"))
                || port == null
                || !port.matches("[0-9]{1,5}") || Integer.parseInt(port) < 1
                || Integer.parseInt(port) > 65535 || spki == null || !spki.matches("[0-9a-f]{64}")
                || code == null || !code.matches("[0-9]{8}")) {
            return null;
        }
        return new Invitation(id, address, Integer.parseInt(port), spki, code);
    }

    static String validateFleet(String id, String name) {
        if (id == null || !id.matches("[A-Za-z0-9._-]{1,64}")) {
            return "the fleet id may only use letters, digits, dot, underscore and hyphen, up to 64"
                    + " characters";
        }
        return validateName("the fleet name", name);
    }

    static String validateName(String what, String name) {
        String trimmed = name == null ? "" : name.trim();
        if (trimmed.isEmpty() || trimmed.length() > NAME_LIMIT) {
            return what + " must have 1 to " + NAME_LIMIT + " characters";
        }
        for (int i = 0; i < trimmed.length(); i++) {
            if (Character.isISOControl(trimmed.charAt(i))) {
                return what + " must not contain control characters";
            }
        }
        return null;
    }
}
