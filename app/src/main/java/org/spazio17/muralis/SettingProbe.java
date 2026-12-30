/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;

/** Blocks on the network, so never on the main thread. */
final class SettingProbe {
    private static final int TIMEOUT_MS = 3_000;

    static final class Verdict {
        final boolean ok;
        final String detail;
        final String reason;

        Verdict(boolean ok, String detail) {
            this(ok, detail, "");
        }

        Verdict(boolean ok, String detail, String reason) {
            this.ok = ok;
            this.detail = detail;
            this.reason = reason == null ? "" : reason;
        }
    }

    private SettingProbe() {
    }

    static Verdict adminPort(String value, int boundPort, int memberPort) {
        Integer port = portNumber(value);
        if (port == null) {
            return new Verdict(false, "not a port number");
        }
        String problem = KioskCommandDispatcher.validateAdminPort(port, boundPort, memberPort);
        if (problem != null) {
            return new Verdict(false, problem);
        }
        if (port == boundPort) {
            return new Verdict(true, "the web admin is serving on this port right now");
        }
        return freeVerdict(port);
    }

    static Verdict memberPort(String value, int boundPort, int adminPort) {
        Integer port = portNumber(value);
        if (port == null) {
            return new Verdict(false, "not a port number");
        }
        String problem = KioskCommandDispatcher.validateMemberPort(port, boundPort, adminPort);
        if (problem != null) {
            return new Verdict(false, problem);
        }
        if (port == boundPort) {
            return new Verdict(true, "the member endpoint is listening on this port right now");
        }
        return freeVerdict(port);
    }

    private static Integer portNumber(String value) {
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException invalid) {
            return null;
        }
    }

    private static Verdict freeVerdict(int port) {
        if (portFree(port)) {
            return new Verdict(true, "port " + port + " is free");
        }
        return new Verdict(false, "port " + port + " is already in use on this device");
    }

    static Verdict dashboardUrl(String value) {
        String problem = KioskCommandDispatcher.validateDashboardUrl(value);
        if (problem != null) {
            return new Verdict(false, problem);
        }
        java.net.HttpURLConnection probe = null;
        try {
            probe = (java.net.HttpURLConnection) new java.net.URL(value.trim()).openConnection();
            probe.setRequestMethod("HEAD");
            probe.setConnectTimeout(TIMEOUT_MS);
            probe.setReadTimeout(TIMEOUT_MS);
            probe.setInstanceFollowRedirects(false);
            return new Verdict(true, "answered HTTP " + probe.getResponseCode());
        } catch (IOException | RuntimeException unreachable) {
            return new Verdict(false, "no HTTP answer", briefReason(unreachable));
        } finally {
            if (probe != null) {
                probe.disconnect();
            }
        }
    }

    /** A plain TCP connect, not an MQTT handshake: the form may hold no credentials. */
    static Verdict mqttHost(String host, int port) {
        if (host == null || host.trim().isEmpty()) {
            return new Verdict(false, "host is empty");
        }
        try (java.net.Socket probe = new java.net.Socket()) {
            probe.connect(new InetSocketAddress(host.trim(), port), TIMEOUT_MS);
            return new Verdict(true, "accepts TCP on port " + port);
        } catch (IOException | RuntimeException unreachable) {
            return new Verdict(false, "no TCP answer on port " + port,
                    briefReason(unreachable));
        }
    }

    static boolean portFree(int port) {
        try (ServerSocket probe = new ServerSocket()) {
            probe.setReuseAddress(true);
            probe.bind(new InetSocketAddress(port));
            return true;
        } catch (IOException | RuntimeException unusable) {
            return false;
        }
    }

    private static String briefReason(Exception failure) {
        String message = failure.getMessage();
        if (message == null || message.isEmpty()) {
            return failure.getClass().getSimpleName();
        }
        return message.length() > 120 ? message.substring(0, 120) : message;
    }
}
