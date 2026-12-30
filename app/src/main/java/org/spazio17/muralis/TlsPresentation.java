/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;

final class TlsPresentation {
    private TlsPresentation() {
    }

    static String fingerprint(byte[] der) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(der);
            StringBuilder text = new StringBuilder(digest.length * 3);
            for (byte b : digest) {
                if (text.length() > 0) {
                    text.append(':');
                }
                text.append(String.format(Locale.ROOT, "%02X", b & 0xff));
            }
            return text.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /** The path and the Host header are lost in the failed handshake. */
    static String redirectLocation(String localAddress, int port) {
        // A link-local IPv6 address carries its interface ("fe80::1%wlan0"), which no browser
        // accepts in a URL.
        int zone = localAddress.indexOf('%');
        if (zone >= 0) {
            localAddress = localAddress.substring(0, zone);
        }
        String host = localAddress.indexOf(':') >= 0 ? "[" + localAddress + "]" : localAddress;
        return "https://" + host + ":" + port + "/";
    }
}
