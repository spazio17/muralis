/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

final class CertificatePins {
    static final int MAX_PINS = 32;

    static final class Waiting {
        final String host;
        final String fingerprint;
        final String issuedTo;
        final String validUntil;

        Waiting(String host, String fingerprint, String issuedTo, String validUntil) {
            this.host = host;
            this.fingerprint = fingerprint;
            this.issuedTo = issuedTo == null ? "" : issuedTo;
            this.validUntil = validUntil == null ? "" : validUntil;
        }
    }

    static volatile Waiting waiting;

    static final String REMOVED = "This panel no longer trusts the certificate: the page is refused"
            + " from the next connection, at the latest after the nightly restart.";

    private CertificatePins() {
    }

    static Map<String, String> parse(String stored) {
        Map<String, String> pins = new LinkedHashMap<>();
        if (stored == null) {
            return pins;
        }
        for (String line : stored.split("\n")) {
            String[] parts = line.trim().split(" ");
            if (parts.length == 2 && isHost(parts[0]) && isFingerprint(parts[1])) {
                pins.put(parts[0].toLowerCase(Locale.ROOT), parts[1]);
            }
        }
        return pins;
    }

    static String format(Map<String, String> pins) {
        StringBuilder out = new StringBuilder();
        for (Map.Entry<String, String> pin : pins.entrySet()) {
            out.append(pin.getKey()).append(' ').append(pin.getValue()).append('\n');
        }
        return out.toString();
    }

    static String fingerprint(byte[] der) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(der);
            StringBuilder out = new StringBuilder();
            for (byte b : digest) {
                if (out.length() > 0) {
                    out.append(':');
                }
                out.append(String.format(Locale.ROOT, "%02X", b));
            }
            return out.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static boolean trusted(Map<String, String> pins, String host, String fingerprint) {
        return host != null && fingerprint != null
                && fingerprint.equals(pins.get(host.toLowerCase(Locale.ROOT)));
    }

    /**
     * Null when the list is full and the host is new, so a page cannot push a person's own pins
     * out.
     */
    static Map<String, String> with(Map<String, String> pins, String host, String fingerprint) {
        String key = host.toLowerCase(Locale.ROOT);
        if (!pins.containsKey(key) && pins.size() >= MAX_PINS) {
            return null;
        }
        Map<String, String> next = new LinkedHashMap<>(pins);
        next.put(key, fingerprint);
        return next;
    }

    static boolean isHost(String value) {
        return value != null && value.matches("[A-Za-z0-9.:\\[\\]-]{1,253}");
    }

    static boolean isFingerprint(String value) {
        return value != null && value.matches("([0-9A-F]{2}:){31}[0-9A-F]{2}");
    }
}
