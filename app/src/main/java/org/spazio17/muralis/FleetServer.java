/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import android.content.Context;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * A caller is admitted only if the public key it presents is one this panel trusts and has not
 * revoked; nothing else authenticates a fleet call.
 */
final class FleetServer {
    private static final String TAG = "MuralisFleet";
    private static final int WORKERS = 2;
    private static final int QUEUE = 4;
    /**
     * Waiting ones included: one device could otherwise hold the two workers and the short queue
     * for the whole deadline.
     */
    private static final int PER_HOST_CONNECTIONS = 2;
    private static final int CONNECTION_DEADLINE_MS = 8_000;
    private static final int MAX_LINE = 2_048;
    private static final int MAX_HEADER_LINES = 50;
    private static final int MAX_BODY = 4_096;
    private static final int MAX_DOCUMENT = 65_536;
    static final int MAX_RELAY = 16 * 1024 * 1024;
    static final int MAX_RELAYED_BODY = 8 * 1024 * 1024;
    static final int MAX_VALUES = 65_536;
    private static final Object DOCUMENT_LOCK = new Object();

    private final Context context;
    private final FleetIdentity identity;
    private final SSLSocketFactory tls;
    private final ServerSocket serverSocket;
    private final int port;
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(WORKERS, WORKERS, 0L,
            TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(QUEUE));
    private final ScheduledExecutorService deadlines =
            Executors.newSingleThreadScheduledExecutor(work -> new Thread(work, "MuralisFleetDeadline"));
    private volatile boolean running = true;
    private final java.util.Map<String, Integer> hostConnections = new java.util.HashMap<>();

    private FleetServer(Context context, FleetIdentity identity, ServerSocket serverSocket) {
        this.context = context.getApplicationContext();
        this.identity = identity;
        this.serverSocket = serverSocket;
        this.port = serverSocket.getLocalPort();
        // While a join code or an invitation is open, an unknown key gets through the handshake
        // too; handle() then serves it only the join routes, for the right code, and the knock
        // route. A revoked key gets through as well, only to be told on the check-in route that it
        // was removed.
        this.tls = FleetTls.context(identity.key, identity.certificate,
                spki -> admits(spki) || FleetJoin.shared.isOpen(joinClock())
                        || FleetInvite.shared.isOpen(joinClock())
                        || KioskConfig.fleetRevoked(context).contains(spki))
                .getSocketFactory();
    }

    /** Read at every handshake, so a key trusted or revoked meanwhile counts at the next call. */
    private boolean admits(String spki) {
        return FleetTls.admits(spki, KioskConfig.fleetTrusted(context),
                KioskConfig.fleetRevoked(context));
    }

    static FleetServer start(Context context) {
        int port = KioskConfig.fleetPortOf(context);
        // A web admin that holds this port keeps it, listening right now or not: decided by the
        // stored ports, never by which server happens to bind first.
        if (port == KioskConfig.httpPortOf(context)) {
            KioskRuntimeState.publishFleetState(false, port, "the web admin uses port " + port);
            return null;
        }
        ServerSocket socket;
        try {
            socket = new ServerSocket();
            socket.setReuseAddress(true);
            socket.bind(new InetSocketAddress(port));
        } catch (IOException | IllegalArgumentException taken) {
            // A stored port no check let through must not crash the service at every start.
            Log.e(TAG, "The member endpoint cannot listen on port " + port, taken);
            KioskRuntimeState.publishFleetState(false, port,
                    "port " + port + " is in use on this device");
            return null;
        }
        FleetIdentity identity = FleetIdentity.load(context);
        if (identity == null) {
            KioskRuntimeState.publishFleetState(false, port, "the fleet key cannot be read");
            try {
                socket.close();
            } catch (IOException ignored) {
            }
            return null;
        }
        FleetServer server;
        try {
            server = new FleetServer(context, identity, socket);
        } catch (RuntimeException refused) {
            // A key TLS will not take must not crash the service at every start.
            Log.e(TAG, "The member endpoint cannot use the fleet key", refused);
            KioskRuntimeState.publishFleetState(false, port, "the fleet key cannot be used");
            try {
                socket.close();
            } catch (IOException ignored) {
            }
            return null;
        }
        Thread accept = new Thread(server::acceptLoop, "MuralisFleetAccept");
        accept.start();
        Log.i(TAG, "Member endpoint listening on port " + port + ", fleet key "
                + FleetTls.shortForm(identity.spki));
        KioskRuntimeState.publishFleetState(true, port, "");
        KioskRuntimeState.publishFleetKey(identity.spki);
        KioskConfig.rememberFleetSelfKey(context, identity.spki);
        return server;
    }

    static String summaryOf(Context context) {
        if (KioskConfig.fleetIdOf(context).isEmpty()) {
            return "Not in a fleet";
        }
        int panels = FleetDocument.members(KioskConfig.fleetDocumentOf(context)).size();
        return KioskConfig.fleetNameOf(context) + " · " + panels
                + (panels == 1 ? " panel" : " panels");
    }

    static String stateLine() {
        return KioskRuntimeState.fleetListening()
                ? "Listening on port " + KioskRuntimeState.fleetPort()
                : "Not listening: " + (KioskRuntimeState.fleetDownReason().isEmpty()
                        ? "not started yet" : KioskRuntimeState.fleetDownReason());
    }

    /** A change of the device's date cannot stretch or cut the time since boot. */
    static long joinClock() {
        return android.os.SystemClock.elapsedRealtime();
    }

    static void openJoinCode(Context context) {
        long now = joinClock();
        if (KioskConfig.fleetIdOf(context).isEmpty() && KioskRuntimeState.fleetListening()
                && FleetJoin.shared.code(now) == null) {
            FleetJoin.shared.open(now);
        }
    }

    static final class Adopted {
        final String refusal;
        final String unconfirmed;

        Adopted(String refusal, String unconfirmed) {
            this.refusal = refusal;
            this.unconfirmed = unconfirmed;
        }
    }

    /** Blocks, so never on the main thread. */
    static Adopted adopt(Context context, FleetJoin.Invitation invitation, String fleetId,
            String fleetName, String name) {
        String problem = addRefusal(context);
        if (problem != null) {
            return new Adopted(problem, null);
        }
        if (invitation.id.equalsIgnoreCase(KioskConfig.deviceIdOf(context))
                || nameTaken(context, invitation.id, invitation.spki) != null) {
            return new Adopted("a panel called " + invitation.id + " is already in the fleet;"
                    + " rename one of the two first", null);
        }
        // Checked here, before the code is spent: the joining panel does not hold the fleet's list
        // to check its new name against.
        String nameProblem = newNameProblem(context, name, invitation.spki);
        if (nameProblem != null) {
            return new Adopted(nameProblem, null);
        }
        FleetIdentity self = FleetIdentity.load(context);
        if (self == null) {
            return new Adopted("this panel's fleet key is not ready yet; try again in a moment",
                    null);
        }
        try {
            Spake2 exchange = new Spake2(true, invitation.code, new java.security.SecureRandom());
            Reply answered = call(context, invitation.address, invitation.port, invitation.spki,
                    "POST", "/fleet/exchange",
                    new org.json.JSONObject().put("share", exchange.share()));
            if (answered.status != 200) {
                return new Adopted(answered.reason(), null);
            }
            Spake2.Confirmations confirmations = exchange.finish(
                    answered.body.optString("share", ""), self.spki, invitation.spki);
            if (confirmations == null || !Spake2.matches(confirmations.panel,
                    answered.body.optString("confirmation", ""))) {
                return new Adopted(OTHER_CODE, null);
            }
            org.json.JSONObject request = new org.json.JSONObject()
                    .put("confirmation", Spake2.hex(confirmations.adopter))
                    .put("fleet", new org.json.JSONObject().put("id", fleetId)
                            .put("name", fleetName))
                    // The name given here becomes the panel's own; it would otherwise put its old
                    // one back in the list.
                    .put("name", name);
            Reply joined = call(context, invitation.address, invitation.port, invitation.spki,
                    "POST", "/fleet/join", request);
            if (joined.status != 200) {
                return new Adopted(joined.reason(), null);
            }
            // This panel's combinations and PIN, for a panel at its welcome screen: sent only now
            // that it is a member and asked, never with the code alone.
            if (joined.body.optBoolean("needs_setup", false)) {
                KioskConfig own = KioskConfig.load(context);
                org.json.JSONObject setup = new org.json.JSONObject()
                        .put("settings_sequence", own.settingsSequence)
                        .put("launcher_sequence", own.launcherSequence);
                String pinHash = KioskConfig.escapePinHash(context);
                if (pinHash != null) {
                    setup.put("escape_pin_hash", pinHash);
                }
                Reply given = call(context, invitation.address, invitation.port,
                        invitation.spki, "POST", "/fleet/setup", setup);
                Log.i(TAG, given.status == 200 ? "Gave the new panel the combinations"
                        : "The new panel did not take the combinations: " + given.reason());
            }
            java.util.Map<String, Object> member = new java.util.LinkedHashMap<>();
            // The id the invitation carried, checked when it was read; the reply's is not.
            member.put(FleetDocument.ID, invitation.id);
            member.put(FleetDocument.NAME, name);
            member.put(FleetDocument.SPKI, invitation.spki);
            member.put(FleetDocument.MANAGER, true);
            member.put("addresses", java.util.Collections.singletonList(invitation.address));
            member.put("port", (long) invitation.port);
            // Added whatever the delivery says: the other panel already took this one's key.
            String unconfirmed = addMember(context, fleetId, fleetName, member);
            Log.i(TAG, "Added " + name + " (" + FleetTls.shortForm(invitation.spki)
                    + ") to the fleet " + fleetName + (unconfirmed == null ? ", confirmed"
                    : ", not confirmed: " + unconfirmed));
            return new Adopted(null, unconfirmed);
        } catch (javax.net.ssl.SSLException refusedKey) {
            problem = "the other panel did not let this one in; the code may have expired or"
                    + " been closed. Make a new code there and try again";
        } catch (java.io.IOException failed) {
            problem = plainNetworkReason(failed);
        } catch (org.json.JSONException impossible) {
            problem = "the request could not be made";
        }
        Log.w(TAG, "Adding " + name + " refused: " + problem);
        return new Adopted(problem, null);
    }

    static String plainNetworkReason(java.io.IOException failed) {
        if (failed instanceof java.net.SocketTimeoutException) {
            return "the other panel did not answer in time";
        }
        if (failed instanceof java.net.ConnectException
                || failed instanceof java.net.NoRouteToHostException
                || failed instanceof java.net.UnknownHostException) {
            return "the other panel could not be reached; both must be on networks that reach"
                    + " each other";
        }
        return "the connection to the other panel broke off";
    }

    static String newFleetId() {
        byte[] bytes = new byte[8];
        new java.security.SecureRandom().nextBytes(bytes);
        StringBuilder id = new StringBuilder("fleet-");
        for (byte b : bytes) {
            id.append(Character.forDigit((b >> 4) & 0xF, 16))
                    .append(Character.forDigit(b & 0xF, 16));
        }
        return id.toString();
    }

    private static final String OTHER_CODE = "that panel shows another code";

    static final long CODE_SEARCH_MS = 30_000L;

    private static final int MAX_CODE_PROOFS = 3;

    /** Blocks, so never on the main thread. */
    static Adopted adoptByCode(Context context, String code, String fleetId, String fleetName,
            String[] added) {
        String refusal = addRefusal(context);
        if (refusal != null) {
            return new Adopted(refusal, null);
        }
        String digits = code == null ? "" : code.replaceAll("\\s", "");
        if (!digits.matches("\\d{8}")) {
            return new Adopted("the code is the eight digits under the panel's Join QR", null);
        }
        android.net.nsd.NsdManager nsd =
                context.getApplicationContext().getSystemService(android.net.nsd.NsdManager.class);
        if (nsd == null) {
            return new Adopted("this device cannot look for panels on the network", null);
        }
        java.util.concurrent.LinkedBlockingQueue<android.net.nsd.NsdServiceInfo> found =
                new java.util.concurrent.LinkedBlockingQueue<>();
        android.net.nsd.NsdManager.DiscoveryListener listener =
                new android.net.nsd.NsdManager.DiscoveryListener() {
                    @Override public void onStartDiscoveryFailed(String type, int error) { }
                    @Override public void onStopDiscoveryFailed(String type, int error) { }
                    @Override public void onDiscoveryStarted(String type) { }
                    @Override public void onDiscoveryStopped(String type) { }
                    @Override public void onServiceLost(android.net.nsd.NsdServiceInfo info) { }

                    @Override
                    public void onServiceFound(android.net.nsd.NsdServiceInfo info) {
                        found.add(info);
                    }
                };
        // A panel whose display sleeps hears no announcement unless it holds this lock.
        android.net.wifi.WifiManager wifi = context.getApplicationContext()
                .getSystemService(android.net.wifi.WifiManager.class);
        android.net.wifi.WifiManager.MulticastLock listening = wifi == null ? null
                : wifi.createMulticastLock("muralis-add-by-code");
        if (listening != null) {
            listening.setReferenceCounted(false);
            listening.acquire();
        }
        String self = KioskConfig.deviceIdOf(context);
        java.util.Set<String> tried = new java.util.HashSet<>();
        String lastProblem = null;
        int proofsFailed = 0;
        long deadline = android.os.SystemClock.elapsedRealtime() + CODE_SEARCH_MS;
        try {
            nsd.discoverServices("_muralis._tcp", android.net.nsd.NsdManager.PROTOCOL_DNS_SD,
                    listener);
            while (android.os.SystemClock.elapsedRealtime() < deadline) {
                android.net.nsd.NsdServiceInfo seen = found.poll(1, java.util.concurrent.TimeUnit.SECONDS);
                if (seen == null || !tried.add(seen.getServiceName())) {
                    continue;
                }
                android.net.nsd.NsdServiceInfo resolved = resolve(nsd, seen);
                if (resolved == null || resolved.getHost() == null) {
                    // Android 13 and older resolve one service at a time, refuse a second meanwhile
                    // and never report the service again: asked again after a pause.
                    tried.remove(seen.getServiceName());
                    Thread.sleep(500);
                    found.add(seen);
                    continue;
                }
                java.util.Map<String, byte[]> txt = resolved.getAttributes();
                String id = text(txt, "id");
                String spki = text(txt, "spki");
                if (id.isEmpty() || spki.isEmpty() || id.equals(self)) {
                    continue;
                }
                if (!"joining".equals(text(txt, "state"))
                        || !digits.substring(0, 2).equals(text(txt, "tag"))) {
                    // Not showing this code yet: asked again after a pause. Android 13 and older
                    // report no change of a found service's TXT.
                    tried.remove(seen.getServiceName());
                    Thread.sleep(1_000);
                    found.add(seen);
                    continue;
                }
                String address = resolved.getHost().getHostAddress();
                FleetJoin.Invitation invitation = new FleetJoin.Invitation(id, address,
                        resolved.getPort(), spki, digits);
                Adopted adopted = adopt(context, invitation, fleetId, fleetName, id);
                if (adopted.refusal == null) {
                    added[0] = id;
                    return adopted;
                }
                lastProblem = adopted.refusal;
                // Each panel with the right tag is a guess at the code's six secret digits; a few
                // are coincidences, more are someone announcing on purpose.
                if (++proofsFailed >= MAX_CODE_PROOFS) {
                    break;
                }
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException refused) {
            Log.w(TAG, "Looking for panels on the network failed", refused);
        } finally {
            if (listening != null) {
                listening.release();
            }
            try {
                nsd.stopServiceDiscovery(listener);
            } catch (RuntimeException alreadyStopped) {
                Log.d(TAG, "Discovery already stopped");
            }
        }
        return new Adopted(lastProblem != null ? lastProblem
                + (lastProblem.equals(OTHER_CODE) ? "; check the numbers" : "")
                : "no panel answered with that code in time: check that the other panel shows"
                + " the Join code and is on this network", null);
    }

    private static String text(java.util.Map<String, byte[]> txt, String key) {
        byte[] value = txt == null ? null : txt.get(key);
        return value == null ? "" : new String(value, java.nio.charset.StandardCharsets.UTF_8);
    }

    private static android.net.nsd.NsdServiceInfo resolve(android.net.nsd.NsdManager nsd,
            android.net.nsd.NsdServiceInfo info) throws InterruptedException {
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        android.net.nsd.NsdServiceInfo[] out = new android.net.nsd.NsdServiceInfo[1];
        android.net.nsd.NsdManager.ResolveListener listener =
                new android.net.nsd.NsdManager.ResolveListener() {
            @Override
            public void onResolveFailed(android.net.nsd.NsdServiceInfo failed, int error) {
                done.countDown();
            }

            @Override
            public void onServiceResolved(android.net.nsd.NsdServiceInfo resolved) {
                out[0] = resolved;
                done.countDown();
            }
        };
        nsd.resolveService(info, listener);
        if (!done.await(5, java.util.concurrent.TimeUnit.SECONDS)
                && android.os.Build.VERSION.SDK_INT >= 34) {
            // A resolve left running holds the slot the next one needs; Android 14 can stop it,
            // older ones end it themselves.
            try {
                nsd.stopServiceResolution(listener);
            } catch (RuntimeException alreadyEnded) {
                Log.d(TAG, "The resolve had already ended");
            }
        }
        return out[0];
    }

    static String memberLine(Context context) {
        if (KioskConfig.fleetIdOf(context).isEmpty()) {
            return "Not in a fleet";
        }
        if (!removedFrom.isEmpty()) {
            return "Removed from the fleet " + removedFrom + ". Tap Leave, then this panel can"
                    + " create or join a fleet.";
        }
        int others = FleetDocument.members(KioskConfig.fleetDocumentOf(context)).size() - 1;
        return KioskConfig.fleetNameOf(context) + " · " + (others <= 0 ? "Only this panel"
                : "This panel and " + others + (others == 1 ? " other" : " others"));
    }

    static final class Reply {
        final int status;
        final JSONObject body;
        final byte[] content;
        final String contentType;

        Reply(int status, JSONObject body) {
            this(status, body, new byte[0], "application/json");
        }

        Reply(int status, JSONObject body, byte[] content, String contentType) {
            this.status = status;
            this.body = body;
            this.content = content;
            this.contentType = contentType;
        }

        String reason() {
            return body.optString("error", "the other panel answered " + status);
        }
    }

    /**
     * Never on the main thread. Only the panel whose key hash is spki gets the call: the handshake
     * fails against any other, so an address taken over on the network gets nothing.
     */
    static Reply call(Context context, String address, int port, String spki, String method,
            String path, JSONObject body) throws IOException {
        return call(context, address, port, spki, method, path, body, MAX_DOCUMENT);
    }

    static Reply call(Context context, String address, int port, String spki, String method,
            String path, JSONObject body, int replyLimit) throws IOException {
        return call(context, address, port, spki, method, path, body, replyLimit, Long.MAX_VALUE,
                null);
    }

    static final class TooLate extends IOException {
        TooLate() {
            super("the deadline passed before the request could be sent");
        }
    }

    /**
     * sent[0] is set the moment the request went, so a caller can tell "never sent" from "sent, no
     * answer".
     */
    static Reply call(Context context, String address, int port, String spki, String method,
            String path, JSONObject body, int replyLimit, long sendBy, boolean[] sent)
            throws IOException {
        FleetIdentity identity = FleetIdentity.load(context);
        if (identity == null) {
            throw new IOException("this panel's fleet key cannot be read");
        }
        SSLSocketFactory factory = FleetTls.context(identity.key, identity.certificate,
                spki::equals).getSocketFactory();
        Socket raw = new Socket();
        try {
            raw.connect(new InetSocketAddress(address, port), CONNECTION_DEADLINE_MS);
            raw.setSoTimeout(CONNECTION_DEADLINE_MS);
            SSLSocket channel = (SSLSocket) factory.createSocket(raw, address, port, true);
            channel.setUseClientMode(true);
            channel.startHandshake();
            byte[] content = body == null ? new byte[0]
                    : body.toString().getBytes(StandardCharsets.UTF_8);
            OutputStream output = channel.getOutputStream();
            if (android.os.SystemClock.elapsedRealtime() >= sendBy) {
                throw new TooLate();
            }
            if (sent != null) {
                sent[0] = true;
            }
            output.write((method + " " + path + " HTTP/1.1\r\nHost: panel\r\n"
                    + "Content-Type: application/json\r\nContent-Length: " + content.length
                    + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            output.write(content);
            output.flush();
            InputStream input = channel.getInputStream();
            String statusLine = readLine(input);
            String[] parts = statusLine == null ? new String[0] : statusLine.split(" ");
            if (parts.length < 2 || !parts[1].matches("[0-9]{3}")) {
                throw new IOException("the other panel did not answer as a member endpoint");
            }
            int length = -1;
            String type = "application/json";
            for (int lines = 0; lines < MAX_HEADER_LINES; lines++) {
                String header = readLine(input);
                if (header == null || header.isEmpty()) {
                    break;
                }
                int colon = header.indexOf(':');
                String name = colon > 0 ? header.substring(0, colon).trim() : "";
                String value = colon > 0 ? header.substring(colon + 1).trim() : "";
                if (name.equalsIgnoreCase("Content-Length") && value.matches("[0-9]{1,8}")) {
                    length = Integer.parseInt(value);
                } else if (name.equalsIgnoreCase("Content-Type")) {
                    type = value;
                }
            }
            byte[] reply = length < 0 || length > replyLimit ? new byte[0]
                    : readBody(input, length);
            JSONObject json = new JSONObject();
            if (type.startsWith("application/json")) {
                try {
                    json = new JSONObject(new String(reply, StandardCharsets.UTF_8));
                } catch (JSONException notJson) {
                    json = new JSONObject();
                }
            }
            return new Reply(Integer.parseInt(parts[1]), json, reply, type);
        } finally {
            closeQuietly(raw);
        }
    }

    static String joinLine(Context context) {
        long now = joinClock();
        if (!KioskConfig.fleetIdOf(context).isEmpty()) {
            return "This panel joined the fleet " + KioskConfig.fleetNameOf(context) + "."
                    + (setupTakenFrom.isEmpty() ? ""
                    : " The fleet's combinations open the settings here too.");
        }
        if (!KioskRuntimeState.fleetListening()) {
            return stateLine() + ".";
        }
        long locked = FleetJoin.shared.lockedUntil(now);
        if (locked > 0) {
            return "Five wrong codes were tried. A new code can be made at "
                    + timeOf(context, locked, now) + ".";
        }
        if (FleetJoin.shared.code(now) == null) {
            return "The code expired or was closed.";
        }
        int wrong = FleetJoin.shared.wrongCodes();
        return (wrong == 0 ? "" : wrong + (wrong == 1 ? " wrong code was" : " wrong codes were")
                + " tried. ")
                + "Scan the code with the panel or phone that manages the fleet, or type the numbers"
                + " there. The code works once, until "
                + timeOf(context, FleetJoin.shared.expiresAt(), now) + ".";
    }

    static String openInvite(Context context) {
        if (KioskConfig.fleetIdOf(context).isEmpty()) {
            return "create the fleet first";
        }
        String refusal = addRefusal(context);
        if (refusal != null) {
            return refusal;
        }
        if (!KioskRuntimeState.fleetListening()) {
            return "the fleet port is off";
        }
        long now = joinClock();
        FleetInvite.shared.open(now);
        inviteUntilWallMs = System.currentTimeMillis() + (FleetInvite.shared.expiresAt() - now);
        if (inviteQrContent(context) == null) {
            FleetInvite.shared.cancel();
            Log.w(TAG, "No download address for an invitation: a debug build needs"
                    + " MURALIS_SETUP_APK_URL");
            return "no download address in this build";
        }
        return null;
    }

    /**
     * On the wall clock, fixed when the invitation opens: the QR carries it and must not change
     * each time it is worked out.
     */
    private static volatile long inviteUntilWallMs;

    static String inviteQrContent(Context context) {
        long now = joinClock();
        String code = FleetInvite.shared.code(now);
        SystemStats.RuntimeFacts facts = KioskRuntimeState.lastFacts();
        String address = facts == null ? "" : facts.ipAddress;
        if (code == null || !KioskRuntimeState.fleetListening() || address.isEmpty()) {
            return null;
        }
        try {
            return KioskDeviceAdminReceiver.provisioningQr(context, new JSONObject().put(
                    "muralis_invite", FleetInvite.extra(KioskConfig.deviceIdOf(context), address,
                            KioskRuntimeState.fleetPort(), KioskRuntimeState.fleetKey(), code,
                            inviteUntilWallMs)));
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /** Blocks, so never on the main thread. */
    static void answerInvite(Context context, String extra) {
        FleetJoin.Invitation inviter = FleetJoin.parseQr(extra);
        if (inviter == null || !KioskConfig.fleetIdOf(context).isEmpty()
                || !KioskRuntimeState.fleetListening()) {
            return;
        }
        long now = joinClock();
        if (FleetJoin.shared.code(now) == null) {
            FleetJoin.shared.openGiven(inviter.code, now,
                    FleetInvite.until(extra) - System.currentTimeMillis());
        }
        if (!inviter.code.equals(FleetJoin.shared.code(now))) {
            return;
        }
        try {
            Reply reply = call(context, inviter.address, inviter.port, inviter.spki, "POST",
                    "/fleet/knock", new JSONObject()
                            .put("id", KioskConfig.deviceIdOf(context))
                            .put("port", KioskRuntimeState.fleetPort()));
            if (reply.status != 202) {
                Log.i(TAG, "The inviting panel did not take the knock: " + reply.reason());
            }
        } catch (IOException | JSONException unreachable) {
            Log.i(TAG, "The inviting panel did not answer: " + unreachable.getMessage());
        }
    }

    static String inviteTimeLeft() {
        long now = joinClock();
        return FleetInvite.shared.code(now) == null ? ""
                : validFor(FleetInvite.shared.expiresAt() - now);
    }

    static JSONObject inviteState(Context context) {
        try {
            return new JSONObject()
                    .put("open", inviteQrContent(context) != null)
                    .put("left", inviteTimeLeft())
                    .put("result", FleetInvite.shared.result());
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static String joinTimeLeft(Context context) {
        long now = joinClock();
        if (FleetJoin.shared.code(now) == null) {
            return "";
        }
        return validFor(FleetJoin.shared.expiresAt() - now);
    }

    static String validFor(long leftMs) {
        long minutes = Math.max(1, (leftMs + 59_999) / 60_000);
        return "Valid for " + minutes + " min";
    }

    static String joinQrContent(Context context) {
        long now = joinClock();
        String code = FleetJoin.shared.code(now);
        SystemStats.RuntimeFacts facts = KioskRuntimeState.lastFacts();
        String address = facts == null ? "" : facts.ipAddress;
        if (code == null || !KioskRuntimeState.fleetListening() || address.isEmpty()) {
            return null;
        }
        return FleetJoin.qrContent(KioskConfig.deviceIdOf(context), address,
                KioskRuntimeState.fleetPort(), KioskRuntimeState.fleetKey(), code);
    }

    static JSONObject joinState(Context context) {
        long now = joinClock();
        try {
            String code = FleetJoin.shared.code(now);
            SystemStats.RuntimeFacts facts = KioskRuntimeState.lastFacts();
            return new JSONObject()
                    .put("member", !KioskConfig.fleetIdOf(context).isEmpty())
                    .put("member_line", memberLine(context))
                    .put("fleet", KioskConfig.fleetNameOf(context))
                    .put("can_join", KioskRuntimeState.fleetListening())
                    .put("code", code == null ? "" : FleetJoin.grouped(code))
                    .put("qr", joinQrContent(context) != null)
                    .put("detail", joinDetail(KioskRuntimeState.fleetKey(),
                            facts == null ? "" : facts.ipAddress, KioskRuntimeState.fleetPort()))
                    .put("locked", FleetJoin.shared.lockedUntil(now) > 0)
                    .put("line", joinLine(context))
                    .put("left", joinTimeLeft(context));
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static String joinDetail(String key, String address, int port) {
        return "Key " + FleetTls.shortForm(key) + (address.isEmpty() ? "" : ", at " + address)
                + " port " + port;
    }

    private static String timeOf(Context context, long at, long now) {
        return android.text.format.DateFormat.getTimeFormat(context)
                .format(new java.util.Date(System.currentTimeMillis() + (at - now)));
    }

    String spki() {
        return identity.spki;
    }

    int port() {
        return port;
    }

    void stop() {
        running = false;
        closeQuietly(serverSocket);
        workers.shutdownNow();
        deadlines.shutdownNow();
    }

    private void acceptLoop() {
        while (running) {
            Socket socket;
            try {
                socket = serverSocket.accept();
            } catch (IOException failed) {
                if (!running) {
                    return;
                }
                Log.w(TAG, "Member endpoint accept failed", failed);
                // An accept that fails usually keeps failing (no file descriptors), and retrying at
                // once spins a core.
                try {
                    Thread.sleep(1_000);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
                continue;
            }
            java.net.InetAddress address = socket.getInetAddress();
            String host = address == null ? "unknown" : address.getHostAddress();
            if (!reserveHostSlot(host)) {
                closeQuietly(socket);
                continue;
            }
            try {
                workers.execute(() -> {
                    try {
                        handle(socket);
                    } finally {
                        releaseHostSlot(host);
                    }
                });
            } catch (RejectedExecutionException busy) {
                releaseHostSlot(host);
                closeQuietly(socket);
            }
        }
    }

    private boolean reserveHostSlot(String host) {
        synchronized (hostConnections) {
            Integer held = hostConnections.get(host);
            if (held != null && held >= PER_HOST_CONNECTIONS) {
                return false;
            }
            hostConnections.put(host, held == null ? 1 : held + 1);
            return true;
        }
    }

    private void releaseHostSlot(String host) {
        synchronized (hostConnections) {
            Integer held = hostConnections.get(host);
            if (held == null || held <= 1) {
                hostConnections.remove(host);
            } else {
                hostConnections.put(host, held - 1);
            }
        }
    }

    private void handle(Socket socket) {
        ScheduledFuture<?> deadline = null;
        SSLSocket channel = null;
        try {
            deadline = deadlines.schedule(() -> closeQuietly(socket), CONNECTION_DEADLINE_MS,
                    TimeUnit.MILLISECONDS);
            socket.setSoTimeout(CONNECTION_DEADLINE_MS);
            channel = (SSLSocket) tls.createSocket(socket, null, socket.getPort(), true);
            channel.setUseClientMode(false);
            // Required, not wanted: a caller with no certificate, or one this panel does not trust,
            // never gets past the handshake.
            channel.setNeedClientAuth(true);
            try {
                channel.startHandshake();
            } catch (IOException refused) {
                Log.d(TAG, "Member endpoint handshake refused: " + refused.getMessage());
                return;
            }
            String caller = callerOf(channel);
            InputStream input = channel.getInputStream();
            OutputStream output = channel.getOutputStream();
            String requestLine = readLine(input);
            if (requestLine == null) {
                return;
            }
            int contentLength = 0;
            String lengthSeen = null;
            for (int lines = 0; ; lines++) {
                String header = readLine(input);
                if (header == null || header.isEmpty()) {
                    break;
                }
                if (lines >= MAX_HEADER_LINES) {
                    respond(output, 431, error("too many header lines"));
                    return;
                }
                int colon = header.indexOf(':');
                if (colon > 0 && header.substring(0, colon).trim()
                        .equalsIgnoreCase("Content-Length")) {
                    // Digits only, and one value however often sent, as the web admin reads it.
                    String value = header.substring(colon + 1).trim();
                    if (!value.matches("[0-9]{1,10}")
                            || (lengthSeen != null && !lengthSeen.equals(value))) {
                        respond(output, 400, error("Content-Length must be one whole number"));
                        return;
                    }
                    lengthSeen = value;
                    contentLength = (int) Math.min(Long.parseLong(value), Integer.MAX_VALUE);
                }
            }
            String[] parts = requestLine.split(" ");
            if (parts.length != 3 || !parts[2].startsWith("HTTP/1.")) {
                respond(output, 400, error("not an HTTP/1.1 request"));
                return;
            }
            boolean joinRoute = "/fleet/join".equals(parts[1])
                    || "/fleet/exchange".equals(parts[1]);
            boolean knockRoute = "/fleet/knock".equals(parts[1])
                    && FleetInvite.shared.isOpen(joinClock());
            if ("/fleet/checkin".equals(parts[1])
                    && KioskConfig.fleetRevoked(context).contains(caller)) {
                readBody(input, Math.min(contentLength, MAX_BODY));
                Log.i(TAG, "A removed panel checked in: key " + FleetTls.shortForm(caller));
                JSONObject removed = error("this panel was removed from the fleet "
                        + KioskConfig.fleetNameOf(context));
                try {
                    removed.put("removed", true);
                } catch (JSONException impossible) {
                    throw new IllegalStateException(impossible);
                }
                respond(output, 403, removed);
                return;
            }
            // Judged again after the handshake: a resumed TLS session presents no certificate and
            // never reaches the trust manager, so a revoked key would otherwise get back in. An
            // unknown key is served only on the join routes, where the code authenticates it, and
            // on a knock while an invitation is open.
            if ((joinRoute || knockRoute) && KioskConfig.fleetRevoked(context).contains(caller)) {
                respond(output, 403, error("this key was removed from this panel's fleet"));
                return;
            }
            if (!joinRoute && !knockRoute && !admits(caller)) {
                Log.i(TAG, "Member endpoint refused key " + FleetTls.shortForm(caller));
                respond(output, 403, error("this key is not a member of this panel's fleet"));
                return;
            }
            int limit = "/fleet/document".equals(parts[1]) ? MAX_DOCUMENT
                    : "/fleet/values".equals(parts[1]) ? MAX_VALUES
                    : "/fleet/relay".equals(parts[1]) ? MAX_RELAY : MAX_BODY;
            if (contentLength > limit) {
                respond(output, 413, error("the body must be at most " + limit + " bytes"));
                return;
            }
            byte[] body = readBody(input, contentLength);
            Log.i(TAG, "Fleet call " + parts[0] + " " + parts[1] + " from "
                    + FleetTls.shortForm(caller));
            // What a manager asks of this panel is Muralis Pro, judged here and not by the caller:
            // otherwise a free panel would obey any member. Membership itself (joining, the list,
            // the heartbeat, leaving) stays open.
            if (MANAGED_ROUTES.contains(parts[1]) && !proStatus(context).pro) {
                respond(output, 403, error("the panel asked has no Muralis Pro through its fleet"));
                return;
            }
            if ("/fleet".equals(parts[1])) {
                if ("GET".equals(parts[0])) {
                    respond(output, 200, fleetState());
                } else {
                    respond(output, 405, error("only GET"));
                }
            } else if (joinRoute) {
                if ("POST".equals(parts[0]) && "/fleet/exchange".equals(parts[1])) {
                    exchange(caller, body, output);
                } else if ("POST".equals(parts[0])) {
                    join(caller, body, output);
                } else {
                    respond(output, 405, error("only POST"));
                }
            } else if ("/fleet/document".equals(parts[1])) {
                if ("PUT".equals(parts[0])) {
                    takeDocument(caller, body, output);
                } else if ("GET".equals(parts[0])) {
                    String held = KioskConfig.fleetDocumentText(context);
                    if (held.isEmpty()) {
                        respond(output, 404, error("this panel holds no fleet list yet"));
                    } else {
                        try {
                            respond(output, 200, new JSONObject(held));
                        } catch (JSONException impossible) {
                            throw new IllegalStateException(impossible);
                        }
                    }
                } else {
                    respond(output, 405, error("only PUT or GET"));
                }
            } else if (knockRoute) {
                if ("POST".equals(parts[0])) {
                    knock(caller, socket.getInetAddress().getHostAddress(), body, output);
                } else {
                    respond(output, 405, error("only POST"));
                }
            } else if ("/fleet/setup".equals(parts[1])) {
                if ("POST".equals(parts[0])) {
                    setup(caller, body, output);
                } else {
                    respond(output, 405, error("only POST"));
                }
            } else if ("/fleet/checkin".equals(parts[1])) {
                if ("POST".equals(parts[0])) {
                    checkin(caller, socket.getInetAddress().getHostAddress(), body, output);
                } else {
                    respond(output, 405, error("only POST"));
                }
            } else if ("/fleet/left".equals(parts[1])) {
                if ("POST".equals(parts[0])) {
                    left(caller, output);
                } else {
                    respond(output, 405, error("only POST"));
                }
            } else if ("/fleet/screenshot".equals(parts[1])) {
                if ("GET".equals(parts[0])) {
                    screenshot(output);
                } else {
                    respond(output, 405, error("only GET"));
                }
            } else if ("/fleet/identify".equals(parts[1])) {
                if ("POST".equals(parts[0])) {
                    identify(output);
                } else {
                    respond(output, 405, error("only POST"));
                }
            } else if ("/fleet/panel".equals(parts[1])) {
                if ("POST".equals(parts[0])) {
                    panelAction(body, output);
                } else {
                    respond(output, 405, error("only POST"));
                }
            } else if ("/fleet/relay".equals(parts[1])) {
                if ("POST".equals(parts[0])) {
                    relayHere(caller, body, output);
                } else {
                    respond(output, 405, error("only POST"));
                }
            } else if ("/fleet/settings".equals(parts[1])) {
                if ("GET".equals(parts[0])) {
                    respond(output, 200, settingsHere(context));
                } else {
                    respond(output, 405, error("only GET"));
                }
            } else if ("/fleet/values".equals(parts[1])) {
                if ("POST".equals(parts[0])) {
                    takeValues(caller, body, output);
                } else {
                    respond(output, 405, error("only POST"));
                }
            } else if ("/fleet/speaker".equals(parts[1])) {
                if ("GET".equals(parts[0])) {
                    speakerState(output);
                } else if ("POST".equals(parts[0])) {
                    speakerAction(body, output);
                } else {
                    respond(output, 405, error("only GET or POST"));
                }
            } else {
                respond(output, 404, error("no such endpoint"));
            }
        } catch (IOException | RuntimeException failed) {
            Log.d(TAG, "Member endpoint connection ended: " + failed.getMessage());
        } finally {
            if (deadline != null) {
                deadline.cancel(false);
            }
            closeQuietly(channel != null ? channel : socket);
        }
    }

    /** The key and the address are the ones the caller called with, never what it claims. */
    private void knock(String caller, String from, byte[] body, OutputStream output)
            throws IOException {
        JSONObject request;
        try {
            request = new JSONObject(new String(body, StandardCharsets.UTF_8));
        } catch (JSONException malformed) {
            respond(output, 400, error("the body is not JSON"));
            return;
        }
        String code = FleetInvite.shared.take(joinClock());
        if (code == null) {
            respond(output, 429, error("this panel is already adding a panel; knock again in a"
                    + " few seconds"));
            return;
        }
        String id = request.optString("id", "");
        // An IPv4 caller on a dual-stack socket reads as ::ffff:a.b.c.d.
        if (from.startsWith("::ffff:") && from.indexOf('.') > 0) {
            from = from.substring("::ffff:".length());
        }
        FleetJoin.Invitation invitation = FleetJoin.parseQr(FleetJoin.qrContent(id, from,
                request.optInt("port", -1), caller, code));
        if (invitation == null) {
            FleetInvite.shared.failed("a knock without the panel's id");
            respond(output, 400, error("the knock must carry this panel's id and member port"));
            return;
        }
        respond(output, 202, new JSONObject());
        Context app = context;
        new Thread(() -> {
            try {
                Adopted adopted = adopt(app, invitation, KioskConfig.fleetIdOf(app),
                        KioskConfig.fleetNameOf(app), id);
                if (adopted.refusal == null) {
                    FleetInvite.shared.joined(id);
                    Log.i(TAG, "The invited tablet " + id + " joined the fleet");
                } else {
                    FleetInvite.shared.failed(adopted.refusal);
                    Log.w(TAG, "The invited tablet could not be added: " + adopted.refusal);
                }
            } catch (RuntimeException failure) {
                FleetInvite.shared.failed("this panel failed while adding the new panel");
                Log.w(TAG, "Adding the invited tablet failed", failure);
            }
        }, "MuralisInvite").start();
    }

    private JSONObject fleetState() {
        try {
            String fleetId = KioskConfig.fleetIdOf(context);
            return new JSONObject()
                    .put("id", KioskConfig.deviceIdOf(context))
                    .put("spki", identity.spki)
                    .put("fleet", fleetId.isEmpty() ? JSONObject.NULL : new JSONObject()
                            .put("id", fleetId)
                            .put("name", KioskConfig.fleetNameOf(context)))
                    .put("version", FleetDocument.version(KioskConfig.fleetDocumentOf(context)))
                    .put("needs_setup", !KioskConfig.load(context).wayOutReady());
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private void exchange(String caller, byte[] body, OutputStream output) throws IOException {
        if (!KioskConfig.fleetIdOf(context).isEmpty()) {
            respond(output, 409, error("this panel is already in the fleet "
                    + KioskConfig.fleetNameOf(context) + "; leave that fleet first"));
            return;
        }
        JSONObject request;
        try {
            request = new JSONObject(new String(body, StandardCharsets.UTF_8));
        } catch (JSONException notJson) {
            respond(output, 400, error("the body must be a JSON object"));
            return;
        }
        FleetJoin.Answer answer = FleetJoin.shared.exchange(request.optString("share", ""),
                caller, identity.spki, joinClock());
        if (answer.refused == null) {
            try {
                respond(output, 200, new JSONObject().put("share", answer.share)
                        .put("confirmation", answer.confirmation));
            } catch (JSONException impossible) {
                throw new IllegalStateException(impossible);
            }
            return;
        }
        joinRefused(answer.refused, caller, output);
    }

    private void join(String caller, byte[] body, OutputStream output) throws IOException {
        String joined = KioskConfig.fleetNameOf(context);
        if (!KioskConfig.fleetIdOf(context).isEmpty()) {
            respond(output, 409, error("this panel is already in the fleet " + joined
                    + "; leave that fleet first"));
            return;
        }
        JSONObject request;
        try {
            request = new JSONObject(new String(body, StandardCharsets.UTF_8));
        } catch (JSONException notJson) {
            respond(output, 400, error("the body must be a JSON object"));
            return;
        }
        JSONObject fleet = request.optJSONObject("fleet");
        String fleetId = fleet == null ? "" : fleet.optString("id", "");
        String fleetName = fleet == null ? "" : fleet.optString("name", "");
        String invalid = FleetJoin.validateFleet(fleetId, fleetName);
        String name = request.optString("name", "").trim();
        if (invalid == null && !name.isEmpty()) {
            invalid = KioskCommandDispatcher.validateDeviceId(name);
        }
        if (invalid != null) {
            respond(output, 400, error(invalid));
            return;
        }
        FleetJoin.Outcome outcome = FleetJoin.shared.confirm(
                request.optString("confirmation", ""), caller, joinClock());
        if (outcome == FleetJoin.Outcome.ADMITTED) {
            boolean renamed = !name.isEmpty() && !name.equals(KioskConfig.deviceIdOf(context));
            synchronized (DOCUMENT_LOCK) {
                KioskConfig.Editor editor = KioskConfig.edit(context)
                        .joinFleet(fleetId, fleetName, caller);
                if (renamed) {
                    editor.deviceId(name);
                }
                editor.apply();
            }
            if (renamed) {
                KioskService.reloadConfiguration(context);
            }
            KioskService.publishTelemetrySoon(context);
            Log.i(TAG, "Joined the fleet " + fleetName.trim() + ", manager key "
                    + FleetTls.shortForm(caller));
            respond(output, 200, fleetState());
            return;
        }
        joinRefused(outcome, caller, output);
    }

    private void joinRefused(FleetJoin.Outcome outcome, String caller, OutputStream output)
            throws IOException {
        switch (outcome) {
            case WRONG:
                Log.w(TAG, "Join refused: wrong code from key " + FleetTls.shortForm(caller));
                respond(output, 403, error("wrong code; after five, this panel takes no code for"
                        + " ten minutes"));
                return;
            case LOCKED:
                Log.w(TAG, "Join refused: too many wrong codes");
                respond(output, 429, error("too many wrong codes; this panel takes no code for"
                        + " ten minutes"));
                return;
            default:
                respond(output, 410, error("no join code is open on this panel; open one in the panel's"
                        + " All panels section"));
        }
    }

    /** Whoever delivers it, the signature decides. */
    private void takeDocument(String caller, byte[] body, OutputStream output) throws IOException {
        String text = new String(body, StandardCharsets.UTF_8);
        if (FleetDocument.parse(text) == null) {
            respond(output, 400, error("the body must be a fleet document, a JSON object"));
            return;
        }
        Taken taken = take(context, identity, text, caller);
        if (taken.refused != null) {
            respond(output, 409, error(taken.refused));
            return;
        }
        try {
            JSONObject reply = fleetState();
            if (taken.merged != null) {
                reply.put("document", taken.merged);
            }
            respond(output, 200, reply);
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static final class Taken {
        final String refused;
        final String merged;

        Taken(String refused, String merged) {
            this.refused = refused;
            this.merged = merged;
        }
    }

    /**
     * When the merge says more than either document, this panel signs it anew one version up, so
     * panels that changed the fleet apart end with the same list.
     */
    private static Taken take(Context context, FleetIdentity identity, String text, String from) {
        java.util.Map<String, Object> incoming = FleetDocument.parse(text);
        String rewritten = null;
        synchronized (DOCUMENT_LOCK) {
            java.util.Map<String, Object> held = KioskConfig.fleetDocumentOf(context);
            String refused = FleetDocument.refusal(held, incoming, FleetDocument.signer(incoming),
                    KioskConfig.fleetIdOf(context), KioskConfig.fleetTrusted(context),
                    KioskConfig.fleetRevoked(context));
            if (refused != null) {
                Log.w(TAG, "Fleet document refused from key " + FleetTls.shortForm(from) + ": "
                        + refused);
                return new Taken(refused, null);
            }
            java.util.Map<String, Object> merged = FleetDocument.merge(held, incoming);
            String kept;
            if (FleetDocument.sameContent(merged, incoming)) {
                kept = text;
            } else if (held != null && FleetDocument.sameContent(merged, held)) {
                kept = null;
            } else {
                long top = Math.max(FleetDocument.version(held), FleetDocument.version(incoming));
                merged.put("version", top + 1);
                merged.put("base_version", top);
                merged.put("author", KioskConfig.deviceIdOf(context));
                merged.put("updated", java.time.Instant.now().toString());
                try {
                    kept = FleetDocument.sign(merged, identity.key,
                            identity.certificate.getPublicKey());
                } catch (java.security.GeneralSecurityException failed) {
                    Log.w(TAG, "The merged fleet document could not be signed", failed);
                    return new Taken("this panel could not sign the merged document", null);
                }
                rewritten = kept;
                Log.i(TAG, "Fleet document merged: version " + FleetDocument.version(held)
                        + " held and " + FleetDocument.version(incoming) + " from key "
                        + FleetTls.shortForm(from) + " became " + (top + 1));
            }
            if (FleetDocument.revoked(merged).contains(identity.spki)) {
                leaveFleet(context, "by version " + FleetDocument.version(incoming)
                        + " of the fleet's list, which removed this panel");
                return new Taken(null, null);
            }
            if (kept == null) {
                Log.i(TAG, "Fleet document version " + FleetDocument.version(incoming)
                        + " from key " + FleetTls.shortForm(from) + " brought nothing new");
                return new Taken(null, null);
            }
            String before = pageWithFacts(context);
            KioskConfig.edit(context).fleetDocument(context, kept).apply();
            reloadPageIfFactsChanged(context, before);
        }
        KioskService.publishTelemetrySoon(context);
        Log.i(TAG, "Fleet document version " + FleetDocument.version(incoming) + " taken from key "
                + FleetTls.shortForm(from));
        heartbeatSoon(context, "list taken");
        syncProfileSoon(context, "list taken");
        return new Taken(null, rewritten);
    }

    /**
     * Under the same lock as the document changes, so a leave is never undone by a list being
     * merged at that moment.
     */
    static void leaveFleet(Context context, String how) {
        leaveFleet(context, how, false);
    }

    static void leaveFleet(Context context, String how, boolean tellFleet) {
        String name = KioskConfig.fleetNameOf(context);
        java.util.Map<String, Object> held = KioskConfig.fleetDocumentOf(context);
        FleetIdentity identity = tellFleet ? FleetIdentity.load(context) : null;
        if (held != null && identity != null && !KioskConfig.fleetIdOf(context).isEmpty()) {
            new Thread(() -> tellLeaving(context, identity, held), "MuralisFleetLeave").start();
        }
        synchronized (DOCUMENT_LOCK) {
            if (KioskConfig.fleetIdOf(context).isEmpty()) {
                return;
            }
            String before = pageWithFacts(context);
            KioskConfig.edit(context).leaveFleet(context).apply();
            reloadPageIfFactsChanged(context, before);
        }
        removedFrom = "";
        setupTakenFrom = "";
        peers.clear();
        profileApplied.clear();
        profileSource.clear();
        for (String section : FleetDocument.SECTIONS) {
            KioskRuntimeState.publishFleetProfileRefused(section,
                    java.util.Collections.emptyList());
        }
        KioskService.publishTelemetrySoon(context);
        Log.i(TAG, "Left the fleet " + name + " " + how);
    }

    private static void tellLeaving(Context context, FleetIdentity identity,
            java.util.Map<String, Object> held) {
        for (java.util.Map<String, Object> one : FleetDocument.members(held)) {
            String spki = TinyJson.string(one, FleetDocument.SPKI, "");
            String address = addressOf(one, spki);
            if (spki.equals(identity.spki) || address.isEmpty()) {
                continue;
            }
            try {
                Reply reply = call(context, address, portOf(one, spki), spki, "POST",
                        "/fleet/left", new JSONObject());
                if (reply.status == 200) {
                    Log.i(TAG, "Told " + TinyJson.string(one, FleetDocument.NAME, "")
                            + " that this panel left");
                    return;
                }
                Log.w(TAG, "Leaving: " + TinyJson.string(one, FleetDocument.NAME, "")
                        + " refused: " + reply.reason());
            } catch (IOException failed) {
                Log.d(TAG, "Leaving: a member did not answer", failed);
            }
        }
        Log.w(TAG, "Left without telling the fleet: no member answered");
    }

    static String removeMember(Context context, String spki, boolean removed) {
        java.util.Map<String, Object> held = KioskConfig.fleetDocumentOf(context);
        if (held == null) {
            return "this panel holds no fleet list yet";
        }
        java.util.Map<String, Object> member = FleetDocument.memberByKey(held, spki);
        if (member == null) {
            return "no such panel";
        }
        if (spki.equals(KioskRuntimeState.fleetKey())) {
            return "this panel leaves with Leave the fleet, not Remove";
        }
        String name = TinyJson.string(member, FleetDocument.NAME, "");
        String refused = writeList(context, null, null, (identity, list) ->
                FleetDocument.withoutMember(list, KioskConfig.deviceIdOf(context), spki,
                        java.time.Instant.now().toString()),
                (removed ? "Removed " : "Took off the list ") + name);
        if (refused == null && removed) {
            String text = KioskConfig.fleetDocumentText(context);
            new Thread(() -> deliver(context, member, text), "MuralisFleetRemoved").start();
        }
        return refused;
    }

    /** Blocks, so never on the main thread. */
    static String addMember(Context context, String fleetId, String fleetName,
            java.util.Map<String, Object> member) {
        FleetIdentity identity = FleetIdentity.load(context);
        if (identity == null) {
            return "this panel's fleet key cannot be read";
        }
        java.util.Map<String, Object> self = new java.util.LinkedHashMap<>();
        String id = KioskConfig.deviceIdOf(context);
        self.put(FleetDocument.ID, id);
        self.put(FleetDocument.NAME, id);
        self.put(FleetDocument.SPKI, identity.spki);
        self.put(FleetDocument.MANAGER, true);
        SystemStats.RuntimeFacts facts = KioskRuntimeState.lastFacts();
        String address = facts == null ? "" : facts.ipAddress;
        self.put("addresses", address.isEmpty() ? new java.util.ArrayList<>()
                : java.util.Collections.singletonList(address));
        self.put("port", (long) KioskConfig.fleetPortOf(context));
        String text;
        synchronized (DOCUMENT_LOCK) {
            java.util.Map<String, Object> held = KioskConfig.fleetDocumentOf(context);
            for (java.util.Map<String, Object> one : FleetDocument.members(held)) {
                if (identity.spki.equals(TinyJson.string(one, FleetDocument.SPKI, ""))) {
                    self.put(FleetDocument.NAME, TinyJson.string(one, FleetDocument.NAME, id));
                    if (address.isEmpty() && one.get("addresses") != null) {
                        self.put("addresses", one.get("addresses"));
                    }
                }
            }
            java.util.Map<String, Object> next = FleetDocument.withMember(
                    held, fleetId, fleetName, self, member,
                    java.time.Instant.now().toString());
            try {
                text = FleetDocument.sign(next, identity.key, identity.certificate.getPublicKey());
            } catch (java.security.GeneralSecurityException failed) {
                Log.w(TAG, "The fleet document could not be signed", failed);
                return "this panel could not sign the fleet's list";
            }
            KioskConfig.edit(context).fleetDocument(context, text).apply();
        }
        KioskService.publishTelemetrySoon(context);
        // Only the new panel before the answer: each member that is off would make the person
        // adding wait up to 8 s.
        String newcomerKey = TinyJson.string(member, FleetDocument.SPKI, "");
        String newcomer = null;
        for (java.util.Map<String, Object> one : FleetDocument.members(FleetDocument.parse(text))) {
            if (newcomerKey.equals(TinyJson.string(one, FleetDocument.SPKI, ""))) {
                newcomer = deliver(context, one, text);
            }
        }
        final String delivered = text;
        new Thread(() -> {
            for (java.util.Map<String, Object> one
                    : FleetDocument.members(FleetDocument.parse(delivered))) {
                String spki = TinyJson.string(one, FleetDocument.SPKI, "");
                if (spki.equals(identity.spki) || spki.equals(newcomerKey)) {
                    continue;
                }
                String outcome = deliver(context, one, delivered);
                if (outcome != null) {
                    Log.w(TAG, "Fleet document not delivered to "
                            + TinyJson.string(one, FleetDocument.NAME, "") + ": " + outcome);
                }
            }
        }, "MuralisFleetAdded").start();
        return newcomer;
    }

    /**
     * Asked before the code is sent, so the other panel is never left in a fleet that does not list
     * it.
     */
    static String addRefusal(Context context) {
        FleetTier.Status pro = proStatus(context);
        if (!pro.pro) {
            return pro.lapsed ? "the fleet's Muralis Pro has not been confirmed for 30 days: open"
                    + " Muralis on the panel or phone that holds the account"
                    : "adding panels is Muralis Pro: buy Pro on a panel signed in to Google, in"
                    + " Settings, About this panel";
        }
        java.util.Map<String, Object> held = KioskConfig.fleetDocumentOf(context);
        if (held != null && FleetDocument.members(held).size() >= FleetTier.MAX_PANELS) {
            return "a Pro fleet holds at most " + FleetTier.MAX_PANELS + " panels, this one"
                    + " included";
        }
        if (!KioskConfig.fleetIdOf(context).isEmpty()
                && KioskConfig.fleetDocumentOf(context) == null) {
            return "this panel has not received the fleet's list of panels yet; add the panel from"
                    + " the panel that added this one";
        }
        if (FleetIdentity.load(context) == null) {
            return "this panel's fleet key cannot be read";
        }
        SystemStats.RuntimeFacts facts = KioskRuntimeState.lastFacts();
        if (facts == null || facts.ipAddress.isEmpty()) {
            return "this panel has no network address yet";
        }
        return null;
    }

    static long fleetNow(Context context, java.util.Map<String, Object> tier) {
        android.content.SharedPreferences clock = KioskConfig.storageContext(context)
                .getSharedPreferences(CLOCK_PREFS, Context.MODE_PRIVATE);
        long elapsed = android.os.SystemClock.elapsedRealtime();
        long wall = System.currentTimeMillis();
        Object at = tier == null ? null : tier.get("confirmed");
        long confirmed = at instanceof Number ? ((Number) at).longValue() : 0;
        synchronized (CLOCK_PREFS) {
            if (FleetTier.restartsClock(confirmed, clock.getLong("confirmed", 0), wall)) {
                clockWrittenAt = elapsed;
                clock.edit().putLong("seen", wall).putLong("elapsed", elapsed)
                        .putLong("confirmed", confirmed).apply();
                return wall;
            }
            long now = FleetTier.monotonicNow(wall, elapsed, clock.getLong("seen", 0),
                    clock.getLong("elapsed", 0));
            if (elapsed - clockWrittenAt >= 3 * 60_000L || elapsed < clockWrittenAt) {
                clockWrittenAt = elapsed;
                clock.edit().putLong("seen", now).putLong("elapsed", elapsed).apply();
            }
            return now;
        }
    }

    private static final String CLOCK_PREFS = "fleet_clock";
    private static long clockWrittenAt = Long.MIN_VALUE / 2;

    private static final java.util.Set<String> MANAGED_ROUTES = new java.util.HashSet<>(
            java.util.Arrays.asList("/fleet/screenshot", "/fleet/identify", "/fleet/panel",
                    "/fleet/relay", "/fleet/settings", "/fleet/values", "/fleet/speaker"));

    static FleetTier.Status proStatus(Context context) {
        java.util.Map<String, Object> held = KioskConfig.fleetIdOf(context).isEmpty() ? null
                : KioskConfig.fleetDocumentOf(context);
        java.util.Map<String, Object> tier = FleetDocument.tierOf(held);
        return FleetTier.status(ProEntitlement.isActive(context), tier, fleetNow(context, tier),
                BuildConfig.LICENSE_KEY, FleetDocument.members(held).size());
    }

    /** Never on the main thread. */
    static void confirmTier(Context context, boolean owned) {
        if (KioskConfig.fleetIdOf(context).isEmpty()) {
            return;
        }
        java.util.Map<String, Object> held = KioskConfig.fleetDocumentOf(context);
        String self = KioskConfig.deviceIdOf(context);
        String key = KioskRuntimeState.fleetKey();
        long now = System.currentTimeMillis();
        String[] purchase = owned ? ProEntitlement.verifiedPurchase(context) : null;
        if (owned && purchase == null) {
            return;
        }
        java.util.Map<String, Object> heldTier = FleetDocument.tierOf(held);
        boolean unproven = owned && heldTier != null
                && FleetTier.purchaseProblem(heldTier, BuildConfig.LICENSE_KEY) != null;
        if (held == null || key.isEmpty()
                || !(unproven || FleetTier.shouldWrite(owned, self, key, heldTier, now))) {
            return;
        }
        String refused = writeList(context, null, null, (identity, list) -> FleetDocument.withTier(
                list, self, FleetTier.confirmed(owned, self, identity.spki, now,
                        owned ? purchase[0] : null, owned ? purchase[1] : null),
                java.time.Instant.now().toString()),
                owned ? "Confirmed Muralis Pro for the fleet" : "Muralis Pro ended for the fleet");
        if (refused != null) {
            Log.w(TAG, "The fleet's Pro could not be written: " + refused);
        }
    }

    static boolean wouldEndPro(Context context) {
        if (KioskConfig.fleetIdOf(context).isEmpty()) {
            return false;
        }
        return FleetTier.shouldWrite(false, KioskConfig.deviceIdOf(context),
                KioskRuntimeState.fleetKey(),
                FleetDocument.tierOf(KioskConfig.fleetDocumentOf(context)),
                System.currentTimeMillis());
    }

    static String proLine(Context context) {
        FleetTier.Status pro = proStatus(context);
        java.text.DateFormat date = java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM);
        switch (pro.source) {
            case OWN:
                return pro.warn ? "Muralis Pro is on this panel's Google account. The fleet's Pro"
                        + " was last confirmed " + pro.daysSinceConfirmed + " days ago: sign this"
                        + " panel in to Google again, or open Muralis on another panel or phone"
                        + " that holds the account."
                        : "Muralis Pro is on this panel's Google account.";
            case FLEET: {
                String line = "Muralis Pro through the fleet " + KioskConfig.fleetNameOf(context)
                        + ", confirmed by " + memberName(context, pro.confirmedBy) + " on "
                        + date.format(new java.util.Date(pro.confirmedMs)) + ", valid until "
                        + date.format(new java.util.Date(pro.validUntilMs)) + ".";
                return pro.warn ? line + " Pro was last confirmed " + pro.daysSinceConfirmed
                        + " days ago: open Muralis on the panel or phone that holds the account."
                        : line;
            }
            default:
                if (pro.lapsed && !pro.why.isEmpty()) {
                    return "Free: " + pro.why + ".";
                }
                if (pro.lapsed) {
                    return "Free: the fleet's Pro has not been confirmed for 30 days. Open Muralis"
                            + " on the panel or phone that holds the account.";
                }
                if (pro.ended) {
                    return "Free: the Google account that confirmed the fleet's Pro does not own"
                            + " Pro any more.";
                }
                return KioskConfig.fleetIdOf(context).isEmpty() ? "Free."
                        : "Free: buy Muralis Pro on a panel signed in to Google, in Settings,"
                                + " About this panel.";
        }
    }

    private static String memberName(Context context, String id) {
        for (java.util.Map<String, Object> member
                : FleetDocument.members(KioskConfig.fleetDocumentOf(context))) {
            if (id.equals(TinyJson.string(member, FleetDocument.ID, ""))) {
                return TinyJson.string(member, FleetDocument.NAME, id);
            }
        }
        return id;
    }

    private static String deliver(Context context, java.util.Map<String, Object> member,
            String text) {
        String spki = TinyJson.string(member, FleetDocument.SPKI, "");
        String address = addressOf(member, spki);
        if (address.isEmpty()) {
            return "no address is known for the panel";
        }
        try {
            Reply reply = call(context, address, portOf(member, spki), spki, "PUT",
                    "/fleet/document", new JSONObject(text));
            if (reply.status != 200) {
                return reply.reason();
            }
            Peer known = peers.get(spki);
            peers.put(spki, new Peer(address, portOf(member, spki),
                    reply.body.optLong("version", 0), android.os.SystemClock.elapsedRealtime(),
                    known == null ? new JSONObject() : known.health,
                    known == null ? 0 : known.clockSkewMs,
                    known == null ? java.util.Collections.emptySet() : known.runnable));
            String handedBack = reply.body.optString("document", "");
            FleetIdentity identity = FleetIdentity.load(context);
            if (!handedBack.isEmpty() && identity != null
                    && FleetDocument.parse(handedBack) != null) {
                take(context, identity, handedBack, spki);
            }
            return null;
        } catch (IOException | JSONException failed) {
            Log.d(TAG, "Fleet document delivery failed", failed);
            return "the panel did not answer";
        }
    }

    static final class Peer {
        final String address;
        final int port;
        final long version;
        /** SystemClock.elapsedRealtime, not the date. */
        final long seenAt;
        final JSONObject health;
        final long clockSkewMs;
        final java.util.Set<String> runnable;

        Peer(String address, int port, long version, long seenAt, JSONObject health,
                long clockSkewMs, java.util.Set<String> runnable) {
            this.address = address;
            this.port = port;
            this.version = version;
            this.seenAt = seenAt;
            this.health = health;
            this.clockSkewMs = clockSkewMs;
            this.runnable = runnable;
        }
    }

    private static final java.util.concurrent.ConcurrentHashMap<String, Peer> peers =
            new java.util.concurrent.ConcurrentHashMap<>();
    static final long HEARTBEAT_INTERVAL_MS = 3 * 60_000L;
    static final long OFFLINE_AFTER_MS = 10 * 60_000L;
    private static volatile String removedFrom = "";
    private static final java.util.concurrent.atomic.AtomicBoolean heartbeating =
            new java.util.concurrent.atomic.AtomicBoolean();
    private static volatile String heartbeatAgain;

    private void checkin(String caller, String address, byte[] body, OutputStream output)
            throws IOException {
        JSONObject request;
        try {
            request = new JSONObject(new String(body, StandardCharsets.UTF_8));
        } catch (JSONException notJson) {
            respond(output, 400, error("the body must be a JSON object"));
            return;
        }
        long clock = request.optLong("clock", System.currentTimeMillis());
        int port = request.optInt("port", KioskConfig.DEFAULT_FLEET_PORT);
        peers.put(caller, new Peer(address,
                port < 1 || port > 65535 ? KioskConfig.DEFAULT_FLEET_PORT : port,
                request.optLong("version", 0), android.os.SystemClock.elapsedRealtime(),
                request.optJSONObject("health") == null ? new JSONObject()
                        : request.optJSONObject("health"), clock - System.currentTimeMillis(),
                runnableOf(request)));
        JSONObject reply = fleetState();
        try {
            reply.put(RUNNABLE, new org.json.JSONArray(ownRunnable));
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
        respond(output, 200, reply);
        long held = FleetDocument.version(KioskConfig.fleetDocumentOf(context));
        if (request.optLong("version", 0) > held) {
            new Thread(() -> fetchFrom(context, identity, peers.get(caller), caller),
                    "MuralisFleetFetch").start();
        }
        KioskService.publishTelemetrySoon(context);
    }

    private static void fetchFrom(Context context, FleetIdentity identity, Peer peer,
            String spki) {
        if (peer == null) {
            return;
        }
        try {
            Reply reply = call(context, peer.address, peer.port, spki, "GET", "/fleet/document",
                    null);
            if (reply.status == 200 && FleetDocument.parse(reply.body.toString()) != null) {
                take(context, identity, reply.body.toString(), spki);
            } else {
                Log.w(TAG, "The newer fleet list could not be fetched from key "
                        + FleetTls.shortForm(spki) + ": " + reply.reason());
            }
        } catch (IOException failed) {
            Log.w(TAG, "The newer fleet list could not be fetched from key "
                    + FleetTls.shortForm(spki) + ": " + failed.getMessage());
        }
    }

    static void heartbeatSoon(Context context, String why) {
        if (KioskConfig.fleetIdOf(context).isEmpty()) {
            return;
        }
        if (!heartbeating.compareAndSet(false, true)) {
            // A round already under way may carry only part of what this one would say: one more
            // round follows it.
            heartbeatAgain = why;
            return;
        }
        new Thread(() -> {
            try {
                heartbeat(context.getApplicationContext(), why);
            } catch (RuntimeException failure) {
                // A round that fails is a round missed: an uncaught error here would end the
                // process at every start.
                Log.w(TAG, "A heartbeat round failed", failure);
            } finally {
                heartbeating.set(false);
                String again = heartbeatAgain;
                heartbeatAgain = null;
                if (again != null) {
                    heartbeatSoon(context, again);
                }
            }
        }, "MuralisFleetHeartbeat").start();
    }

    private static void heartbeat(Context context, String why) {
        FleetIdentity identity = FleetIdentity.load(context);
        java.util.Map<String, Object> held = KioskConfig.fleetDocumentOf(context);
        if (identity == null || held == null) {
            return;
        }
        refreshSelf(context);
        held = KioskConfig.fleetDocumentOf(context);
        JSONObject mine = checkinBody(context, FleetDocument.version(held));
        java.util.concurrent.atomic.AtomicInteger answered = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger removed = new java.util.concurrent.atomic.AtomicInteger();
        java.util.List<java.util.Map<String, Object>> others = new java.util.ArrayList<>();
        for (java.util.Map<String, Object> member : FleetDocument.members(held)) {
            if (!identity.spki.equals(TinyJson.string(member, FleetDocument.SPKI, ""))) {
                others.add(member);
            }
        }
        java.util.Set<String> silent = callAll(context, identity, others, mine, answered, removed);
        long now = android.os.SystemClock.elapsedRealtime();
        java.util.Set<String> due = new java.util.HashSet<>();
        for (String spki : silent) {
            long[] wait = searchAfter.get(spki);
            if (wait == null || now >= wait[0]) {
                due.add(spki);
                long next = wait == null ? HEARTBEAT_INTERVAL_MS
                        : Math.min(wait[1] * 2, SEARCH_BACKOFF_MAX_MS);
                searchAfter.put(spki, new long[] {now + next, next});
            }
        }
        if (!due.isEmpty() && !Thread.currentThread().isInterrupted()
                && findOnNetwork(context, due) > 0) {
            java.util.List<java.util.Map<String, Object>> found = new java.util.ArrayList<>();
            for (java.util.Map<String, Object> member : others) {
                if (announced.containsKey(TinyJson.string(member, FleetDocument.SPKI, ""))) {
                    found.add(member);
                }
            }
            callAll(context, identity, found, mine, answered, removed);
        }
        if (Thread.currentThread().isInterrupted()) {
            return;
        }
        // Removed only when every member that answered says so: one that fell behind still holds an
        // old removal of a panel that joined again.
        if (removed.get() > 0 && answered.get() == 0) {
            removedFrom = KioskConfig.fleetNameOf(context);
            Log.i(TAG, "Removed from the fleet " + removedFrom + ", say " + removed.get()
                    + " panels");
        } else if (answered.get() > 0) {
            removedFrom = "";
        }
        Log.i(TAG, "Heartbeat (" + why + ") to " + others.size() + " panels done, "
                + answered.get() + " answered");
        KioskService.publishTelemetrySoon(context);
    }

    private static java.util.Set<String> callAll(Context context, FleetIdentity identity,
            java.util.List<java.util.Map<String, Object>> members, JSONObject mine,
            java.util.concurrent.atomic.AtomicInteger answered,
            java.util.concurrent.atomic.AtomicInteger removed) {
        java.util.Set<String> silent = java.util.concurrent.ConcurrentHashMap.newKeySet();
        java.util.List<Thread> calls = new java.util.ArrayList<>();
        for (java.util.Map<String, Object> member : members) {
            String spki = TinyJson.string(member, FleetDocument.SPKI, "");
            Thread call = new Thread(() -> {
                try {
                    if (!heartbeatOne(context, identity, member, spki, mine, answered, removed)) {
                        silent.add(spki);
                    }
                } catch (RuntimeException failure) {
                    Log.w(TAG, "A heartbeat to " + FleetTls.shortForm(spki) + " failed", failure);
                    silent.add(spki);
                }
            }, "MuralisFleetHeartbeat-" + FleetTls.shortForm(spki));
            calls.add(call);
            call.start();
        }
        for (Thread call : calls) {
            try {
                call.join();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return silent;
    }

    private static final java.util.concurrent.ConcurrentHashMap<String, Peer> announced =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final long FIND_MS = 15_000L;
    /** When each silent member may be looked for again, and the wait after that. */
    private static final java.util.concurrent.ConcurrentHashMap<String, long[]> searchAfter =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final long SEARCH_BACKOFF_MAX_MS = 60 * 60_000L;

    static void networkBack() {
        searchAfter.clear();
    }

    /**
     * The address comes from the network, so it is only tried: the call admits nothing but that
     * member's key.
     */
    private static int findOnNetwork(Context context, java.util.Set<String> keys) {
        android.net.nsd.NsdManager nsd =
                context.getApplicationContext().getSystemService(android.net.nsd.NsdManager.class);
        if (nsd == null) {
            return 0;
        }
        java.util.concurrent.LinkedBlockingQueue<android.net.nsd.NsdServiceInfo> seenQueue =
                new java.util.concurrent.LinkedBlockingQueue<>();
        android.net.nsd.NsdManager.DiscoveryListener listener =
                new android.net.nsd.NsdManager.DiscoveryListener() {
                    @Override public void onStartDiscoveryFailed(String type, int error) { }
                    @Override public void onStopDiscoveryFailed(String type, int error) { }
                    @Override public void onDiscoveryStarted(String type) { }
                    @Override public void onDiscoveryStopped(String type) { }
                    @Override public void onServiceLost(android.net.nsd.NsdServiceInfo info) { }

                    @Override
                    public void onServiceFound(android.net.nsd.NsdServiceInfo info) {
                        seenQueue.add(info);
                    }
                };
        android.net.wifi.WifiManager wifi = context.getApplicationContext()
                .getSystemService(android.net.wifi.WifiManager.class);
        android.net.wifi.WifiManager.MulticastLock listening = wifi == null ? null
                : wifi.createMulticastLock("muralis-find-members");
        if (listening != null) {
            listening.setReferenceCounted(false);
            listening.acquire();
        }
        java.util.Map<String, Object> held = KioskConfig.fleetDocumentOf(context);
        // Android 8 to 13 resolve one service at a time, a few seconds each: only the services
        // named after a silent member, or after no member at all, are worth the time.
        java.util.Set<String> skipped = new java.util.HashSet<>();
        for (java.util.Map<String, Object> member : FleetDocument.members(held)) {
            if (!keys.contains(TinyJson.string(member, FleetDocument.SPKI, ""))) {
                skipped.add("Muralis " + TinyJson.string(member, FleetDocument.ID, ""));
            }
        }
        java.util.Set<String> tried = new java.util.HashSet<>();
        int moved = 0;
        long deadline = android.os.SystemClock.elapsedRealtime() + FIND_MS;
        try {
            nsd.discoverServices("_muralis._tcp", android.net.nsd.NsdManager.PROTOCOL_DNS_SD,
                    listener);
            while (android.os.SystemClock.elapsedRealtime() < deadline) {
                android.net.nsd.NsdServiceInfo seen =
                        seenQueue.poll(1, java.util.concurrent.TimeUnit.SECONDS);
                if (seen == null || skipped.contains(seen.getServiceName())
                        || !tried.add(seen.getServiceName())) {
                    continue;
                }
                android.net.nsd.NsdServiceInfo resolved = resolve(nsd, seen);
                if (resolved == null || resolved.getHost() == null) {
                    // Android 13 and older resolve one service at a time.
                    tried.remove(seen.getServiceName());
                    Thread.sleep(500);
                    seenQueue.add(seen);
                    continue;
                }
                String spki = text(resolved.getAttributes(), "spki");
                if (!keys.contains(spki)) {
                    continue;
                }
                java.util.Map<String, Object> member = FleetDocument.memberByKey(held, spki);
                // The address the member announces, else its host's: a host name such as
                // Android.local can belong to several devices.
                String address = text(resolved.getAttributes(), "address");
                if (!isLocalIpv4(address)) {
                    address = resolved.getHost().getHostAddress();
                }
                if (!isLocalIpv4(address)) {
                    continue;
                }
                int port = resolved.getPort();
                if (member != null && (!address.equals(addressOf(member, spki))
                        || port != portOf(member, spki))) {
                    Log.i(TAG, "Found key " + FleetTls.shortForm(spki) + " on the network at "
                            + address + " port " + port + ", not " + addressOf(member, spki)
                            + " port " + portOf(member, spki));
                    announced.put(spki, new Peer(address, port, 0, 0, new JSONObject(), 0,
                            java.util.Collections.emptySet()));
                    // A contact heard lately at the old place would still win over the new one.
                    String foundAddress = address;
                    peers.computeIfPresent(spki, (key, old) -> new Peer(foundAddress, port,
                            old.version, old.seenAt, old.health, old.clockSkewMs, old.runnable));
                    moved++;
                }
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException refused) {
            Log.w(TAG, "Looking for the fleet's panels on the network failed", refused);
        } finally {
            if (listening != null) {
                listening.release();
            }
            try {
                nsd.stopServiceDiscovery(listener);
            } catch (RuntimeException alreadyStopped) {
                Log.d(TAG, "Discovery already stopped");
            }
        }
        return moved;
    }

    /**
     * Anyone on the network can announce a member's key with any address, so one outside the local
     * ranges is not even tried.
     */
    static boolean isLocalIpv4(String text) {
        if (text == null || !text.matches("\\d{1,3}(\\.\\d{1,3}){3}")) {
            return false;
        }
        String[] parts = text.split("\\.");
        int a = Integer.parseInt(parts[0]);
        int b = Integer.parseInt(parts[1]);
        for (String part : parts) {
            if (Integer.parseInt(part) > 255) {
                return false;
            }
        }
        return a == 10 || (a == 172 && b >= 16 && b <= 31) || (a == 192 && b == 168)
                || (a == 169 && b == 254);
    }

    private static boolean heartbeatOne(Context context, FleetIdentity identity,
            java.util.Map<String, Object> member, String spki, JSONObject mine,
            java.util.concurrent.atomic.AtomicInteger answered,
            java.util.concurrent.atomic.AtomicInteger removed) {
        String address = addressOf(member, spki);
        if (address.isEmpty()) {
            return false;
        }
        int port = portOf(member, spki);
        try {
            Reply reply = call(context, address, port, spki, "POST", "/fleet/checkin", mine);
            if (reply.status == 200) {
                answered.incrementAndGet();
                announced.remove(spki);
                searchAfter.remove(spki);
                Peer known = peers.get(spki);
                peers.put(spki, new Peer(address, port, reply.body.optLong("version", 0),
                        android.os.SystemClock.elapsedRealtime(),
                        known == null ? new JSONObject() : known.health,
                        known == null ? 0 : known.clockSkewMs, runnableOf(reply.body)));
                if (reply.body.optLong("version", 0)
                        > FleetDocument.version(KioskConfig.fleetDocumentOf(context))) {
                    fetchFrom(context, identity, peers.get(spki), spki);
                }
            } else if (reply.status == 403 && reply.body.optBoolean("removed", false)) {
                removed.incrementAndGet();
                Log.i(TAG, "Removed from the fleet, says key " + FleetTls.shortForm(spki));
            } else {
                Log.d(TAG, "Heartbeat to key " + FleetTls.shortForm(spki) + " answered "
                        + reply.status + ": " + reply.reason());
            }
            return true;
        } catch (IOException failed) {
            Log.d(TAG, "Heartbeat to key " + FleetTls.shortForm(spki) + " failed: "
                    + failed.getMessage());
            announced.remove(spki);
            return false;
        }
    }

    private static final String RUNNABLE = "integrations_runnable";
    private static volatile java.util.Set<String> ownRunnable = java.util.Collections.emptySet();

    static void setOwnRunnable(java.util.Set<String> runnable) {
        ownRunnable = java.util.Collections.unmodifiableSet(new java.util.TreeSet<>(runnable));
    }

    private static java.util.Set<String> runnableOf(JSONObject message) {
        java.util.Set<String> ids = new java.util.HashSet<>();
        org.json.JSONArray list = message.optJSONArray(RUNNABLE);
        for (int i = 0; list != null && i < list.length() && i < Integrations.MAX_INSTANCES; i++) {
            String id = list.optString(i, "");
            if (!id.isEmpty()) {
                ids.add(id);
            }
        }
        return java.util.Collections.unmodifiableSet(ids);
    }

    static final class IntegrationsFleet {
        final String self;
        final java.util.Set<String> instances;
        final java.util.List<java.util.Map<String, Object>> members;

        IntegrationsFleet(String self, java.util.Set<String> instances,
                java.util.List<java.util.Map<String, Object>> members) {
            this.self = self;
            this.instances = instances;
            this.members = members;
        }

        java.util.List<FleetAsker.Member> candidates(java.util.Set<String> mine) {
            java.util.List<FleetAsker.Member> list = new java.util.ArrayList<>();
            for (java.util.Map<String, Object> member : members) {
                String spki = TinyJson.string(member, FleetDocument.SPKI, "");
                if (spki.equals(self)) {
                    list.add(new FleetAsker.Member(spki,
                            android.os.SystemClock.elapsedRealtime(), mine));
                    continue;
                }
                Peer known = peers.get(spki);
                list.add(known == null ? new FleetAsker.Member(spki, FleetAsker.NEVER, null)
                        : new FleetAsker.Member(spki, known.seenAt, known.runnable));
            }
            return list;
        }

        String nameOf(String spki) {
            for (java.util.Map<String, Object> member : members) {
                if (spki.equals(TinyJson.string(member, FleetDocument.SPKI, ""))) {
                    return TinyJson.string(member, FleetDocument.NAME, "");
                }
            }
            return "";
        }
    }

    static IntegrationsFleet integrationsFleet(Context context) {
        String self = KioskConfig.fleetSelfKeyOf(context);
        java.util.Map<String, Object> held = KioskConfig.fleetDocumentOf(context);
        if (KioskConfig.fleetIdOf(context).isEmpty() || held == null || self.isEmpty()) {
            return null;
        }
        java.util.Map<String, Object> me = FleetDocument.memberByKey(held, self);
        String group = me == null ? null
                : FleetDocument.sourceGroup(held, me, "integrations");
        java.util.Map<String, Object> values = group == null ? null
                : FleetDocument.sectionValues(held, group, "integrations");
        if (values == null) {
            return null;
        }
        java.util.Set<String> instances = new java.util.HashSet<>();
        Object stored = values.get("instances");
        for (Integrations.Instance instance
                : Integrations.parseInstances(stored == null ? "" : String.valueOf(stored))) {
            instances.add(instance.id);
        }
        java.util.List<java.util.Map<String, Object>> members = new java.util.ArrayList<>();
        for (java.util.Map<String, Object> member : FleetDocument.members(held)) {
            if (group.equals(FleetDocument.sourceGroup(held, member, "integrations"))) {
                members.add(member);
            }
        }
        return new IntegrationsFleet(self, instances, members);
    }

    private static final java.util.Map<String, java.util.LinkedHashMap<String, JSONObject>>
            waiting = new java.util.HashMap<>();
    private static final java.util.Set<String> sending = new java.util.HashSet<>();

    /**
     * One sender a member, so pushes never open more connections than a member admits. A failed
     * push is not retried, since the next read replaces it.
     */
    static void pushValues(Context context, String instanceId, JSONObject body) {
        int size = body.toString().getBytes(StandardCharsets.UTF_8).length;
        if (size > MAX_VALUES) {
            Log.w(TAG, "The values of " + instanceId + " are " + size + " bytes, over the "
                    + MAX_VALUES + " a member takes; not passed on");
            return;
        }
        IntegrationsFleet fleet = integrationsFleet(context);
        if (fleet == null) {
            return;
        }
        for (java.util.Map<String, Object> member : fleet.members) {
            String spki = TinyJson.string(member, FleetDocument.SPKI, "");
            if (spki.equals(fleet.self)) {
                continue;
            }
            synchronized (waiting) {
                waiting.computeIfAbsent(spki, key -> new java.util.LinkedHashMap<>())
                        .put(instanceId, body);
                if (!sending.add(spki)) {
                    continue;
                }
            }
            new Thread(() -> sendWaiting(context, member, spki), "MuralisFleetValues").start();
        }
    }

    private static void sendWaiting(Context context, java.util.Map<String, Object> member,
            String spki) {
        while (true) {
            String instanceId;
            JSONObject body;
            synchronized (waiting) {
                java.util.LinkedHashMap<String, JSONObject> mine = waiting.get(spki);
                if (mine == null || mine.isEmpty()) {
                    waiting.remove(spki);
                    sending.remove(spki);
                    return;
                }
                java.util.Map.Entry<String, JSONObject> next = mine.entrySet().iterator().next();
                instanceId = next.getKey();
                body = next.getValue();
                mine.remove(instanceId);
            }
            try {
                String address = addressOf(member, spki);
                if (address.isEmpty()) {
                    continue;
                }
                Reply reply = call(context, address, portOf(member, spki), spki, "POST",
                        "/fleet/values", body);
                if (reply.status != 200) {
                    Log.d(TAG, "Values of " + instanceId + " not taken by key "
                            + FleetTls.shortForm(spki) + ": " + reply.reason());
                }
            } catch (IOException | RuntimeException failed) {
                Log.d(TAG, "Values of " + instanceId + " did not reach key "
                        + FleetTls.shortForm(spki) + ": " + failed.getMessage());
            }
        }
    }

    /**
     * read_at is the caller's clock, put on this panel's by the difference its check-ins measure.
     */
    private void takeValues(String caller, byte[] body, OutputStream output) throws IOException {
        JSONObject request;
        try {
            request = new JSONObject(new String(body, StandardCharsets.UTF_8));
        } catch (JSONException notJson) {
            respond(output, 400, error("the body must be a JSON object"));
            return;
        }
        IntegrationsFleet fleet = integrationsFleet(context);
        boolean together = false;
        if (fleet != null) {
            for (java.util.Map<String, Object> member : fleet.members) {
                together |= caller.equals(TinyJson.string(member, FleetDocument.SPKI, ""));
            }
        }
        if (!together || caller.equals(fleet.self)) {
            respond(output, 409, error("this panel does not share integrations with the caller"));
            return;
        }
        IntegrationRunner runner = KioskService.integrationsOf();
        if (runner == null) {
            respond(output, 503, error("the integrations are not running on this panel"));
            return;
        }
        Peer known = peers.get(caller);
        long readAt = request.optLong("read_at", 0);
        String refused = readAt <= 0 ? "the values carry no read time"
                : runner.receive(request.optString("instance", ""),
                        readAt - (known == null ? 0 : known.clockSkewMs),
                        request.optString("state", ""), request.optString("problem", ""),
                        request.optString("asker", ""), request.optJSONObject("values"));
        if (refused != null) {
            respond(output, 409, error(refused));
            return;
        }
        try {
            respond(output, 200, new JSONObject().put("taken", true));
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static JSONObject ownHealth(Context context) {
        try {
            SystemStats.RuntimeFacts facts = KioskRuntimeState.lastFacts();
            JSONObject health = new JSONObject()
                    .put("app_version", BuildConfig.VERSION_NAME)
                    .put("android", android.os.Build.VERSION.RELEASE)
                    .put("device_owner", KioskService.isDeviceOwner(context))
                    .put("list_version", FleetDocument.version(KioskConfig.fleetDocumentOf(
                            context)));
            JSONObject refused = new JSONObject();
            for (String section : FleetDocument.SECTIONS) {
                java.util.List<String> why = KioskRuntimeState.fleetProfileRefused(section);
                if (!why.isEmpty()) {
                    refused.put(section, String.join("; ", why));
                }
            }
            health.put("refused", refused);
            health.put("display_off", KioskService.displayIsOff(context));
            health.put("stats_overlay", KioskConfig.statsOverlayEnabled(context));
            health.put("alerts", KioskService.recentAlerts());
            if (facts != null) {
                health.put("battery_percent", facts.batteryPercent)
                        .put("charging", facts.charging)
                        .put("wifi_rssi_dbm", facts.wifiRssiDbm)
                        .put("app_uptime_ms", facts.appUptimeMs)
                        .put("page_error", SystemStats.pageErrorIsCurrent(facts)
                                ? facts.lastPageError : "");
            }
            return health;
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static JSONObject checkinBody(Context context, long version) {
        try {
            JSONObject health = ownHealth(context);
            return new JSONObject()
                    .put("id", KioskConfig.deviceIdOf(context))
                    .put("version", version)
                    .put("port", KioskConfig.fleetPortOf(context))
                    .put("clock", System.currentTimeMillis())
                    .put(RUNNABLE, new org.json.JSONArray(ownRunnable))
                    .put("health", health);
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /** A stale contact must not shadow an entry a fresh join wrote. */
    private static String addressOf(java.util.Map<String, Object> member, String spki) {
        Peer known = recent(spki);
        if (known != null && !known.address.isEmpty()) {
            return known.address;
        }
        Peer found = announced.get(spki);
        if (found != null) {
            return found.address;
        }
        Object addresses = member.get("addresses");
        return addresses instanceof java.util.List && !((java.util.List<?>) addresses).isEmpty()
                ? String.valueOf(((java.util.List<?>) addresses).get(0)) : "";
    }

    private static int portOf(java.util.Map<String, Object> member, String spki) {
        Peer known = recent(spki);
        Peer found = known == null ? announced.get(spki) : null;
        return known != null ? known.port : found != null ? found.port
                : (int) TinyJson.number(member, "port", KioskConfig.DEFAULT_FLEET_PORT);
    }

    private static Peer recent(String spki) {
        Peer known = peers.get(spki);
        return known != null
                && android.os.SystemClock.elapsedRealtime() - known.seenAt < OFFLINE_AFTER_MS
                ? known : null;
    }

    static String agoWords(long ago) {
        long minutes = ago / 60_000;
        return minutes < 1 ? "just now" : minutes < 60 ? minutes + " min ago"
                : (minutes / 60) + " h " + (minutes % 60) + " min ago";
    }

    static String contactLine(Context context, java.util.Map<String, Object> member,
            org.json.JSONArray peers) {
        if (isSelf(context, member)) {
            return "this panel";
        }
        String spki = TinyJson.string(member, FleetDocument.SPKI, "");
        for (int i = 0; i < peers.length(); i++) {
            JSONObject peer = peers.optJSONObject(i);
            if (peer != null && spki.equals(peer.optString("spki"))) {
                long ago = peer.optLong("seen_ago_ms", -1);
                if (ago >= 0) {
                    return peer.optBoolean("online") ? "online, seen " + agoWords(ago)
                            : "offline, last seen " + agoWords(ago) + ": check that the panel is"
                                    + " on, on this network, with Muralis open";
                }
            }
        }
        return "not heard from yet: check that the panel is on, on this network, with Muralis open";
    }

    static org.json.JSONArray peersJson(Context context) {
        org.json.JSONArray list = new org.json.JSONArray();
        long now = android.os.SystemClock.elapsedRealtime();
        for (java.util.Map<String, Object> member
                : FleetDocument.members(KioskConfig.fleetDocumentOf(context))) {
            String spki = TinyJson.string(member, FleetDocument.SPKI, "");
            if (isSelf(context, member)) {
                continue;
            }
            Peer known = peers.get(spki);
            try {
                list.put(new JSONObject()
                        .put("id", TinyJson.string(member, FleetDocument.ID, ""))
                        .put("name", TinyJson.string(member, FleetDocument.NAME, ""))
                        .put("spki", spki)
                        .put("seen_ago_ms", known == null ? -1 : now - known.seenAt)
                        .put("online", known != null && now - known.seenAt < OFFLINE_AFTER_MS)
                        .put("address", known == null ? addressOf(member, spki) : known.address)
                        .put("version", known == null ? JSONObject.NULL : known.version)
                        .put("clock_skew_ms", known == null ? JSONObject.NULL : known.clockSkewMs)
                        .put("health", known == null ? new JSONObject() : known.health));
            } catch (JSONException impossible) {
                throw new IllegalStateException(impossible);
            }
        }
        return list;
    }

    static java.util.List<FleetHealth.Member> healthMembers(Context context) {
        java.util.Map<String, Object> list = KioskConfig.fleetDocumentOf(context);
        org.json.JSONArray peers = peersJson(context);
        java.util.List<FleetHealth.Member> members = new java.util.ArrayList<>();
        for (java.util.Map<String, Object> entry : FleetDocument.members(list)) {
            FleetHealth.Member member = new FleetHealth.Member();
            member.id = TinyJson.string(entry, FleetDocument.ID, "");
            member.name = TinyJson.string(entry, FleetDocument.NAME, member.id);
            member.followsFleet = FleetDocument.followsFleet(entry);
            member.self = isSelf(context, entry);
            JSONObject health = null;
            if (member.self) {
                member.online = true;
                member.seenAgoMs = 0;
                health = ownHealth(context);
            } else {
                String spki = TinyJson.string(entry, FleetDocument.SPKI, "");
                for (int i = 0; i < peers.length(); i++) {
                    JSONObject peer = peers.optJSONObject(i);
                    if (peer != null && spki.equals(peer.optString("spki"))) {
                        member.online = peer.optBoolean("online");
                        member.seenAgoMs = peer.optLong("seen_ago_ms", -1);
                        health = peer.optJSONObject("health");
                    }
                }
            }
            if (health != null) {
                member.appVersion = health.optString("app_version", "");
                member.android = health.optString("android", "");
                member.pageError = health.optString("page_error", "");
                member.statsOverlay = health.optBoolean("stats_overlay");
                member.batteryPercent = health.optInt("battery_percent", -1);
                member.charging = health.optBoolean("charging");
                member.wifiRssiDbm = health.optInt("wifi_rssi_dbm", 0);
                member.listVersion = health.optLong("list_version", -1);
                JSONObject refused = health.optJSONObject("refused");
                if (refused != null) {
                    for (java.util.Iterator<String> keys = refused.keys(); keys.hasNext(); ) {
                        String section = keys.next();
                        member.refused.put(section, refused.optString(section));
                    }
                }
            }
            members.add(member);
        }
        return members;
    }

    static boolean fleetShares(java.util.Map<String, Object> list) {
        for (String section : FleetDocument.SECTIONS) {
            if (list != null && FleetDocument.sectionValues(list, FleetDocument.EVERYONE,
                    section) != null) {
                return true;
            }
        }
        return false;
    }

    static String fleetListKey(Context context) {
        java.util.Map<String, Object> list = KioskConfig.fleetDocumentOf(context);
        return list == null ? "" : FleetHealth.listKey(FleetDocument.version(list),
                healthMembers(context), fleetShares(list));
    }

    static String shareSection(Context context, String group, String section,
            java.util.Map<String, Object> values) {
        java.util.Map<String, Object> held = KioskConfig.fleetDocumentOf(context);
        if (held == null) {
            return "this panel holds no fleet list yet";
        }
        if (!FleetDocument.EVERYONE.equals(group)
                && !FleetDocument.groups(held).containsKey(group)) {
            return "no such group";
        }
        // A person's values, not this panel's own: no group and section here, so the next sync
        // applies them on this panel too and does not push its old values back out.
        return writeList(context, null, null, (identity, list) -> FleetDocument.withSection(list,
                KioskConfig.deviceIdOf(context), group, section, values,
                java.time.Instant.now().toString()),
                (values != null ? "Shared " : "Stopped sharing ") + section + " in the group "
                        + FleetDocument.groupName(held, group));
    }

    static String createGroup(Context context, String name, String[] idOut) {
        String invalid = FleetDocument.validateGroupName(name);
        if (invalid != null) {
            return invalid;
        }
        java.util.Map<String, Object> held = KioskConfig.fleetDocumentOf(context);
        if (held == null) {
            return "this panel holds no fleet list yet";
        }
        for (String existing : FleetDocument.groups(held).values()) {
            if (existing.equalsIgnoreCase(name.trim())) {
                return "there is a group called " + existing + " already";
            }
        }
        byte[] bytes = new byte[6];
        new java.security.SecureRandom().nextBytes(bytes);
        String id = "group-" + FleetTls.hex(bytes);
        idOut[0] = id;
        return writeList(context, null, null, (identity, list) -> FleetDocument.withGroup(list,
                KioskConfig.deviceIdOf(context), id, name,
                java.time.Instant.now().toString()), "Made the group " + name.trim());
    }

    static String moveGroup(Context context, String id, int to) {
        java.util.Map<String, Object> held = KioskConfig.fleetDocumentOf(context);
        if (held == null) {
            return "this panel holds no fleet list yet";
        }
        java.util.List<String> order = new java.util.ArrayList<>(
                FleetDocument.groups(held).keySet());
        int at = order.indexOf(id);
        if (at < 0) {
            return "no such group";
        }
        if (to < 0 || to >= order.size() || to == at) {
            return null;
        }
        order.add(to, order.remove(at));
        return writeList(context, null, null, (identity, list) -> FleetDocument.withGroupOrder(list,
                KioskConfig.deviceIdOf(context), order, java.time.Instant.now().toString()),
                "Moved the group " + FleetDocument.groupName(held, id) + " to place " + (to + 1));
    }

    static String removeGroup(Context context, String id) {
        java.util.Map<String, Object> held = KioskConfig.fleetDocumentOf(context);
        if (held == null) {
            return "this panel holds no fleet list yet";
        }
        if (FleetDocument.EVERYONE.equals(id) || !FleetDocument.groups(held).containsKey(id)) {
            return "no such group";
        }
        String name = FleetDocument.groupName(held, id);
        return writeList(context, null, null, (identity, list) -> FleetDocument.withoutGroup(list,
                KioskConfig.deviceIdOf(context), id, java.time.Instant.now().toString()),
                "Removed the group " + name);
    }

    static String setMyGroups(Context context, java.util.List<String> groups) {
        return setMemberGroups(context, KioskRuntimeState.fleetKey(), groups);
    }

    static String setMemberGroups(Context context, String spki, java.util.List<String> groups) {
        if (!proStatus(context).pro) {
            return "a panel's groups are Muralis Pro. " + proLine(context).replaceAll("\\.$", "");
        }
        java.util.Map<String, Object> held = KioskConfig.fleetDocumentOf(context);
        if (held == null) {
            return "this panel holds no fleet list yet";
        }
        if (FleetDocument.memberByKey(held, spki) == null) {
            return "no such panel";
        }
        for (String group : groups) {
            if (!FleetDocument.EVERYONE.equals(group)
                    && !FleetDocument.groups(held).containsKey(group)) {
                return "no such group";
            }
        }
        return writeList(context, null, null, (identity, list) -> FleetDocument.withMemberGroups(list,
                KioskConfig.deviceIdOf(context), spki, groups,
                java.time.Instant.now().toString()), "A panel's groups set");
    }

    static String restoreVersion(Context context, long version) {
        java.util.Map<String, Object> old = null;
        for (String text : KioskConfig.fleetHistory(context)) {
            java.util.Map<String, Object> entry = FleetDocument.parse(text);
            if (entry != null && FleetDocument.version(entry) == version) {
                old = entry;
                break;
            }
        }
        if (old == null) {
            return "that change is no longer in this panel's history";
        }
        java.util.Map<String, Object> held = KioskConfig.fleetDocumentOf(context);
        if (held == null) {
            return "this panel holds no fleet list yet";
        }
        if (version == FleetDocument.version(held)) {
            return "nothing to restore: the fleet is already like that";
        }
        java.util.Map<String, Object> restored = old;
        return writeList(context, null, null, (identity, list) -> FleetDocument.restored(restored,
                list, KioskConfig.deviceIdOf(context), java.time.Instant.now().toString()),
                "Restored the earlier fleet settings");
    }

    private static java.util.List<String> restoreLine(java.util.Map<String, Object> entry,
            java.util.List<String> changes) {
        String from = TinyJson.string(entry, FleetDocument.RESTORED_FROM, "");
        if (from.isEmpty()) {
            return changes;
        }
        java.util.List<String> lines = new java.util.ArrayList<>();
        lines.add("Restored to " + readableTime(from));
        lines.addAll(changes);
        return lines;
    }

    static final int HISTORY_SHOWN = 5;

    static String readableTime(String iso) {
        try {
            java.time.ZonedDateTime at = java.time.Instant.parse(iso)
                    .atZone(java.time.ZoneId.systemDefault());
            boolean today = at.toLocalDate().equals(java.time.LocalDate.now());
            return at.format(java.time.format.DateTimeFormatter.ofPattern(
                    today ? "HH:mm" : "d MMM, HH:mm", java.util.Locale.ENGLISH));
        } catch (RuntimeException notATime) {
            return iso;
        }
    }

    static final int LATELY_SHOWN = 20;

    static java.util.List<String[]> lately(Context context) {
        java.util.List<JSONObject> all = new java.util.ArrayList<>();
        collect(all, KioskService.recentAlerts());
        org.json.JSONArray peers = peersJson(context);
        for (int i = 0; i < peers.length(); i++) {
            JSONObject peer = peers.optJSONObject(i);
            JSONObject health = peer == null ? null : peer.optJSONObject("health");
            if (health != null) {
                collect(all, health.optJSONArray("alerts"));
            }
        }
        all.sort((a, b) -> Long.compare(b.optLong("at"), a.optLong("at")));
        java.util.List<String[]> rows = new java.util.ArrayList<>();
        for (JSONObject entry : all.subList(0, Math.min(LATELY_SHOWN, all.size()))) {
            java.util.List<String> told = new java.util.ArrayList<>();
            org.json.JSONArray where = entry.optJSONArray("told");
            for (int i = 0; where != null && i < where.length(); i++) {
                told.add(where.optString(i));
            }
            String detail = entry.optString("detail", "");
            rows.add(new String[] {entry.optString("title", ""), (detail.isEmpty() ? ""
                    : detail + " · ") + readableTime(java.time.Instant.ofEpochMilli(
                            entry.optLong("at")).toString()) + " · " + (told.isEmpty()
                            ? "sent nowhere" : "to " + String.join(", ", told))});
        }
        return rows;
    }

    private static void collect(java.util.List<JSONObject> into, org.json.JSONArray from) {
        for (int i = 0; from != null && i < from.length(); i++) {
            JSONObject entry = from.optJSONObject(i);
            if (entry != null) {
                into.add(entry);
            }
        }
    }

    static final class HistoryEntry {
        final long version;
        final String author;
        final String updated;
        final java.util.List<String> changes;
        final boolean held;

        HistoryEntry(long version, String author, String updated, java.util.List<String> changes,
                boolean held) {
            this.version = version;
            this.author = author;
            this.updated = updated;
            this.changes = changes;
            this.held = held;
        }
    }

    static java.util.List<HistoryEntry> history(Context context) {
        java.util.List<java.util.Map<String, Object>> versions = new java.util.ArrayList<>();
        for (String text : KioskConfig.fleetHistory(context)) {
            java.util.Map<String, Object> entry = FleetDocument.parse(text);
            if (entry != null) {
                versions.add(entry);
            }
        }
        java.util.Map<String, Object> held = KioskConfig.fleetDocumentOf(context);
        java.util.Map<String, String> names = new java.util.HashMap<>();
        for (java.util.Map<String, Object> member : FleetDocument.members(held)) {
            names.put(TinyJson.string(member, FleetDocument.ID, ""),
                    TinyJson.string(member, FleetDocument.NAME, ""));
        }
        java.util.List<HistoryEntry> history = new java.util.ArrayList<>();
        for (int i = 0; i < versions.size(); i++) {
            java.util.Map<String, Object> entry = versions.get(i);
            java.util.Map<String, Object> before = i + 1 < versions.size() ? versions.get(i + 1)
                    : null;
            String author = FleetDocument.author(entry);
            String name = names.get(author);
            history.add(new HistoryEntry(FleetDocument.version(entry),
                    name == null || name.isEmpty() ? author : name,
                    TinyJson.string(entry, "updated", ""),
                    restoreLine(entry, FleetDocument.describeChange(before, entry)),
                    // Two panels that changed the fleet apart leave two entries of one version
                    // number.
                    held != null && i == 0
                            && FleetDocument.version(held) == FleetDocument.version(entry)));
        }
        return history;
    }

    static String setFollowsFleet(Context context, boolean follows) {
        if (!proStatus(context).pro) {
            return "what this panel follows is Muralis Pro. " + proLine(context).replaceAll("\\.$", "");
        }
        return writeList(context, null, null, (identity, list) -> FleetDocument
                .withMemberFollowsFleet(list, KioskConfig.deviceIdOf(context), identity.spki,
                        follows, java.time.Instant.now().toString()),
                follows ? "This panel follows the fleet's shared settings"
                        : "This panel keeps separate values for what the whole fleet shares");
    }

    static void refreshSelfSoon(Context context) {
        if (KioskConfig.fleetIdOf(context).isEmpty()) {
            return;
        }
        Context app = context.getApplicationContext();
        new Thread(() -> refreshSelf(app), "MuralisFleetSelf").start();
    }

    /** One at a time: a second refresh then sees the list the first wrote. */
    private static synchronized void refreshSelf(Context context) {
        try {
            String key = KioskRuntimeState.fleetKey();
            java.util.Map<String, Object> me = key.isEmpty() ? null
                    : FleetDocument.memberByKey(KioskConfig.fleetDocumentOf(context), key);
            if (me == null) {
                return;
            }
            String name = KioskConfig.deviceIdOf(context);
            SystemStats.RuntimeFacts facts = KioskRuntimeState.lastFacts();
            String address = facts == null || facts.ipAddress == null ? "" : facts.ipAddress;
            long port = KioskRuntimeState.fleetListening() ? KioskRuntimeState.fleetPort()
                    : TinyJson.number(me, "port", KioskConfig.DEFAULT_FLEET_PORT);
            Object listed = me.get("addresses");
            boolean moved = !address.isEmpty() && !(listed instanceof java.util.List
                    && !((java.util.List<?>) listed).isEmpty()
                    && address.equals(String.valueOf(((java.util.List<?>) listed).get(0))));
            if (name.equals(TinyJson.string(me, FleetDocument.ID, ""))
                    && name.equals(TinyJson.string(me, FleetDocument.NAME, ""))
                    && port == (long) TinyJson.number(me, "port", KioskConfig.DEFAULT_FLEET_PORT)
                    && !moved) {
                return;
            }
            String refused = writeList(context, null, null, (own, list) -> FleetDocument
                    .withMemberSelf(list, own.spki, name, address, port,
                            java.time.Instant.now().toString()),
                    "This panel's entry in the fleet is now " + name + " on port " + port);
            if (refused != null) {
                Log.w(TAG, "This panel's entry in the fleet could not be updated: " + refused);
            }
        } catch (RuntimeException failed) {
            Log.w(TAG, "This panel's entry in the fleet could not be updated", failed);
        }
    }

    static String newNameProblem(Context context, String name, String spki) {
        String trimmed = name == null ? "" : name.trim();
        String problem = KioskCommandDispatcher.validateDeviceId(trimmed);
        if (problem != null) {
            return problem.replace("device id", "the panel's name");
        }
        if (trimmed.equalsIgnoreCase(KioskConfig.deviceIdOf(context))) {
            return "this panel is already called " + trimmed;
        }
        return nameTaken(context, trimmed, spki);
    }

    static String nameProblem(Context context, String name) {
        String problem = KioskCommandDispatcher.validateDeviceId(name);
        return problem != null ? problem
                : nameTaken(context, name.trim(), KioskRuntimeState.fleetKey());
    }

    /** Two panels of one name would share their MQTT topics and their place in the list. */
    static String nameTaken(Context context, String name, String exceptKey) {
        for (java.util.Map<String, Object> member
                : FleetDocument.members(KioskConfig.fleetDocumentOf(context))) {
            if (!TinyJson.string(member, FleetDocument.SPKI, "").equals(exceptKey)
                    && (name.equalsIgnoreCase(TinyJson.string(member, FleetDocument.ID, ""))
                    || name.equalsIgnoreCase(TinyJson.string(member, FleetDocument.NAME, "")))) {
                return "another panel of the fleet is called "
                        + TinyJson.string(member, FleetDocument.NAME, name);
            }
        }
        return null;
    }

    private interface Change {
        java.util.Map<String, Object> next(FleetIdentity identity,
                java.util.Map<String, Object> held);
    }

    private static String writeList(Context context, String group, String section, Change change,
            String why) {
        FleetIdentity identity = FleetIdentity.load(context);
        if (identity == null) {
            return "this panel's fleet key cannot be read";
        }
        String text;
        synchronized (DOCUMENT_LOCK) {
            java.util.Map<String, Object> held = KioskConfig.fleetDocumentOf(context);
            if (held == null) {
                return "this panel holds no fleet list yet";
            }
            if (KioskConfig.fleetSecretsUnread) {
                return "this panel cannot read the fleet's secrets yet; unlock it once";
            }
            java.util.Map<String, Object> next = change.next(identity, held);
            try {
                text = FleetDocument.sign(next, identity.key, identity.certificate.getPublicKey());
            } catch (java.security.GeneralSecurityException failed) {
                Log.w(TAG, "The fleet list could not be signed", failed);
                return "this panel could not sign the fleet's list";
            }
            String before = pageWithFacts(context);
            KioskConfig.edit(context).fleetDocument(context, text).apply();
            reloadPageIfFactsChanged(context, before);
            if (section != null) {
                profileApplied.put(section, group + ":" + FleetDocument.version(next));
                KioskRuntimeState.publishFleetProfileRefused(section,
                        java.util.Collections.emptyList());
            }
        }
        Log.i(TAG, why + ", version " + FleetDocument.version(FleetDocument.parse(text)));
        KioskService.publishTelemetrySoon(context);
        new Thread(() -> {
            for (java.util.Map<String, Object> one
                    : FleetDocument.members(FleetDocument.parse(text))) {
                String spki = TinyJson.string(one, FleetDocument.SPKI, "");
                if (!spki.equals(identity.spki)) {
                    String outcome = deliver(context, one, text);
                    if (outcome != null) {
                        Log.w(TAG, "Fleet list not delivered to "
                                + TinyJson.string(one, FleetDocument.NAME, "") + ": " + outcome
                                + "; the panel catches up at the next heartbeat");
                    }
                }
            }
        }, "MuralisFleetDeliver").start();
        return null;
    }

    private static final java.util.concurrent.ConcurrentHashMap<String, String> profileApplied =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.atomic.AtomicBoolean syncingProfile =
            new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * A shared section of which something was refused here is not written into the list: that would
     * push a half-applied section back out.
     */
    static void syncProfileSoon(Context context, String why) {
        if (KioskConfig.fleetIdOf(context).isEmpty()
                || !syncingProfile.compareAndSet(false, true)) {
            return;
        }
        new Thread(() -> {
            try {
                syncProfile(context.getApplicationContext(), why);
            } catch (RuntimeException failed) {
                Log.w(TAG, "The fleet's shared settings could not be brought in step", failed);
            } finally {
                syncingProfile.set(false);
            }
        }, "MuralisFleetProfile").start();
    }

    private static void syncProfile(Context context, String why) {
        FleetIdentity identity = FleetIdentity.load(context);
        java.util.Map<String, Object> held = KioskConfig.fleetDocumentOf(context);
        if (identity == null || held == null) {
            return;
        }
        String self = KioskConfig.deviceIdOf(context);
        java.util.Map<String, Object> me = FleetDocument.memberByKey(held, identity.spki);
        boolean appliedAny = false;
        for (String section : FleetDocument.SECTIONS) {
            String group = FleetDocument.sourceGroup(held, me, section);
            long at = group == null ? 0 : FleetDocument.sharedBy(held, section).get(group);
            profileSource.put(section, group == null ? "" : group);
            String applied = profileApplied.get(section);
            if (group == null) {
                profileApplied.put(section, "");
                KioskRuntimeState.publishFleetProfileRefused(section,
                        java.util.Collections.emptyList());
                continue;
            }
            java.util.Map<String, Object> shared = FleetDocument.sectionValues(held, group, section);
            if (!(group + ":" + at).equals(applied) && !proStatus(context).pro) {
                continue;
            }
            if (!(group + ":" + at).equals(applied)) {
                java.util.List<String> refused = FleetProfile.apply(context, section, shared);
                profileApplied.put(section, group + ":" + at);
                KioskRuntimeState.publishFleetProfileRefused(section, refused);
                Log.i(TAG, "Applied the group " + FleetDocument.groupName(held, group) + "'s "
                        + section + " (version " + at + ", " + why + ")"
                        + (refused.isEmpty() ? "" : ", refused: " + refused));
                appliedAny = true;
                continue;
            }
            if (!KioskRuntimeState.fleetProfileRefused(section).isEmpty()) {
                continue;
            }
            if (!proStatus(context).pro) {
                continue;
            }
            java.util.Map<String, Object> own = FleetProfile.read(context, section);
            // A secret is a change only when both sides have one and they differ: one this panel
            // cannot read right now, or one the group shares empty, must not be pushed out as if a
            // person had typed it.
            for (String key : FleetDocument.SECRET_KEYS) {
                if (shared.containsKey(key) && (String.valueOf(own.get(key)).isEmpty()
                        || String.valueOf(shared.get(key)).isEmpty())) {
                    own.put(key, shared.get(key));
                }
            }
            // A key this version does not know (a newer panel's) is kept as the group shares it, or
            // an older panel would undo the newer panels' setting.
            for (java.util.Map.Entry<String, Object> entry : shared.entrySet()) {
                if (!own.containsKey(entry.getKey())) {
                    own.put(entry.getKey(), entry.getValue());
                }
            }
            if (!FleetProfile.same(own, shared)) {
                String name = FleetDocument.groupName(held, group);
                Log.i(TAG, "This panel changed the shared " + section + "; told the group " + name);
                String sharing = group;
                writeList(context, sharing, section, (who, list) -> FleetDocument.withSection(list,
                        self, sharing, section, own, java.time.Instant.now().toString()),
                        "Changed " + section + " in the group " + name);
                held = KioskConfig.fleetDocumentOf(context);
                if (held == null) {
                    return;
                }
            }
        }
        if (appliedAny) {
            heartbeatSoon(context, "shared settings applied");
        }
    }

    private static String pageWithFacts(Context context) {
        return FleetProfile.fillPlaceholders(context, KioskConfig.load(context).dashboardUrl);
    }

    private static void reloadPageIfFactsChanged(Context context, String before) {
        String url = KioskConfig.load(context).dashboardUrl;
        if (!before.equals(FleetProfile.fillPlaceholders(context, url))) {
            KioskService service = KioskService.liveService();
            if (service != null) {
                service.setDashboardUrl(url);
            }
        }
    }

    private static final java.util.concurrent.ConcurrentHashMap<String, String> profileSource =
            new java.util.concurrent.ConcurrentHashMap<>();

    static String profileSource(String section) {
        String group = profileSource.get(section);
        return group == null ? "" : group;
    }

    private static volatile String setupTakenFrom = "";

    static String setupTakenFrom() {
        return setupTakenFrom;
    }

    private void setup(String caller, byte[] body, OutputStream output) throws IOException {
        JSONObject setup;
        try {
            setup = new JSONObject(new String(body, StandardCharsets.UTF_8));
        } catch (JSONException notJson) {
            respond(output, 400, error("the body must be a JSON object"));
            return;
        }
        KioskConfig config = KioskConfig.load(context);
        if (config.wayOutReady()) {
            respond(output, 409, error("this panel has a way out already"));
            return;
        }
        String settings = setup.optString("settings_sequence", "");
        String launcher = setup.optString("launcher_sequence", "");
        if (!EscapeSequence.isValid(EscapeSequence.parse(settings))
                || !EscapeSequence.isValid(EscapeSequence.parse(launcher))
                || settings.equals(launcher)) {
            respond(output, 400, error("two valid, different combinations are needed"));
            return;
        }
        String pinHash = setup.optString("escape_pin_hash", "");
        if (!pinHash.isEmpty() && !EscapePin.wellFormed(pinHash)) {
            // A malformed PIN could never be matched, or make every try take minutes: a panel
            // locked in at its first start.
            respond(output, 400, error("not a PIN this app wrote"));
            return;
        }
        try {
            config.settingsSequence = settings;
            config.launcherSequence = launcher;
            config.saveEscapeSequences(context);
            KioskConfig.setEscapePinHash(context, pinHash.isEmpty() ? null : pinHash);
        } catch (RuntimeException failed) {
            Log.w(TAG, "The fleet's combinations could not be kept", failed);
            respond(output, 500, error("this panel could not keep the combinations"));
            return;
        }
        setupTakenFrom = KioskConfig.fleetNameOf(context);
        Log.i(TAG, "Took the fleet's combinations" + (pinHash.isEmpty() ? "" : " and PIN")
                + " at setup, from key " + FleetTls.shortForm(caller));
        KioskService.publishTelemetrySoon(context);
        respond(output, 200, fleetState());
    }

    private void left(String caller, OutputStream output) throws IOException {
        String refused = removeMember(context, caller, false);
        if (refused != null) {
            respond(output, 409, error(refused));
        } else {
            try {
                respond(output, 200, new JSONObject().put("status", "removed"));
            } catch (JSONException impossible) {
                throw new IllegalStateException(impossible);
            }
        }
    }

    private void screenshot(OutputStream output) throws IOException {
        Picture picture = ownPicture();
        if (picture.jpeg == null) {
            respond(output, 409, error(picture.problem));
        } else {
            respond(output, 200, "image/jpeg", picture.jpeg);
        }
    }

    private void identify(OutputStream output) throws IOException {
        String problem = ownIdentify();
        if (problem != null) {
            respond(output, 409, error(problem));
        } else {
            try {
                respond(output, 200, new JSONObject().put("status", "accepted"));
            } catch (JSONException impossible) {
                throw new IllegalStateException(impossible);
            }
        }
    }

    private void panelAction(byte[] body, OutputStream output) throws IOException {
        String action;
        try {
            action = new JSONObject(new String(body, StandardCharsets.UTF_8)).optString("action");
        } catch (JSONException notJson) {
            respond(output, 400, error("the body must be a JSON object"));
            return;
        }
        if (!isPanelAction(action)) {
            respond(output, 400, error(PANEL_ACTION_RULE));
            return;
        }
        String problem = ownPanelAction(action);
        if (problem != null) {
            respond(output, 409, error(problem));
            return;
        }
        try {
            respond(output, 200, new JSONObject().put("status", "accepted"));
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static final String SETTINGS = "settings";
    static final String HOME_SCREEN = "home_screen";
    static final String DASHBOARD = "dashboard";
    static final String RELOAD = "reload";
    static final String DISPLAY_ON = "display_on";
    static final String DISPLAY_OFF = "display_off";
    static final String RESTART = "restart";
    static final String REBOOT = "reboot";
    static final String STATS_ON = "stats_on";
    static final String STATS_OFF = "stats_off";
    private static final java.util.Map<String, String> PANEL_ACTIONS = new java.util.LinkedHashMap<>();
    static {
        PANEL_ACTIONS.put(DASHBOARD, "panel.dashboard");
        PANEL_ACTIONS.put(SETTINGS, "panel.settings");
        PANEL_ACTIONS.put(HOME_SCREEN, "panel.home_screen");
        PANEL_ACTIONS.put(DISPLAY_ON, "display.wake");
        PANEL_ACTIONS.put(DISPLAY_OFF, "display.visual_off");
        PANEL_ACTIONS.put(RELOAD, "dashboard.reload");
        PANEL_ACTIONS.put(RESTART, "app.restart");
        PANEL_ACTIONS.put(REBOOT, "system.reboot");
        PANEL_ACTIONS.put(STATS_ON, "");
        PANEL_ACTIONS.put(STATS_OFF, "");
    }
    static final String PANEL_ACTION_RULE = "action must be one of "
            + String.join(", ", PANEL_ACTIONS.keySet());

    static boolean isPanelAction(String action) {
        return action != null && PANEL_ACTIONS.containsKey(action);
    }

    private static String ownPanelAction(String action) {
        KioskService service = KioskService.liveService();
        if (service == null) {
            return SERVICE_DOWN;
        }
        if (DASHBOARD.equals(action)) {
            return service.openDashboard();
        }
        if (SETTINGS.equals(action)) {
            return service.openSettings();
        }
        if (HOME_SCREEN.equals(action)) {
            return service.leaveForHomeScreen();
        }
        if (STATS_ON.equals(action) || STATS_OFF.equals(action)) {
            KioskConfig.edit(service).statsOverlay(STATS_ON.equals(action)).apply();
            heartbeatSoon(service, "system stats switched");
            return null;
        }
        KioskCommandDispatcher.Result result = service.dispatch(PANEL_ACTIONS.get(action),
                KioskCommandDispatcher.CommandArgs.EMPTY);
        return "accepted".equals(result.status) ? null : result.detail;
    }

    /** Never on the main thread. */
    static String panelActionOn(Context context, java.util.Map<String, Object> member,
            String action) {
        if (isSelf(context, member)) {
            return ownPanelAction(action);
        }
        String spki = TinyJson.string(member, FleetDocument.SPKI, "");
        String address = addressOf(member, spki);
        if (address.isEmpty()) {
            return "the panel did not answer";
        }
        try {
            Reply reply = call(context, address, portOf(member, spki), spki, "POST",
                    "/fleet/panel", new JSONObject().put("action", action));
            return reply.status == 200 ? null : reply.status == 404
                    ? "the panel runs an older Muralis without this" : reply.reason();
        } catch (IOException | RuntimeException | JSONException failed) {
            Log.d(TAG, "Panel action not answered by key " + FleetTls.shortForm(spki) + ": "
                    + failed.getMessage());
            return "the panel did not answer";
        }
    }

    static final String[] OWN_SECTIONS = {"dashboard", "ambient", "display", "speaker", "mqtt",
            "web_admin"};

    static boolean isOwnSection(String section) {
        return java.util.Arrays.asList(OWN_SECTIONS).contains(section);
    }

    /** A password is never in it: the value is empty, and "_set" says whether one is stored. */
    static JSONObject settingsHere(Context context) {
        JSONObject sections = new JSONObject();
        java.util.Map<String, Object> list = KioskConfig.fleetDocumentOf(context);
        java.util.Map<String, Object> me = list == null ? null
                : FleetDocument.memberByKey(list, KioskRuntimeState.fleetKey());
        try {
            for (String section : OWN_SECTIONS) {
                java.util.Map<String, Object> values = FleetProfile.read(context, section);
                String summary = "dashboard".equals(section)
                        ? HttpAdminServer.dashboardSummary(context, KioskConfig.load(context))
                        : FleetProfile.summary(context, section, values);
                JSONObject shown = new JSONObject();
                for (FleetProfile.Field field : FleetProfile.fields(context, section)) {
                    Object value = values.get(field.key);
                    if ("password".equals(field.type)) {
                        shown.put(field.key + "_set", !FleetProfile.shown(value).isEmpty());
                        shown.put(field.key, "");
                    } else {
                        shown.put(field.key, value == null ? JSONObject.NULL : value);
                    }
                }
                String from = me == null ? null : FleetDocument.sourceGroup(list, me, section);
                sections.put(section, new JSONObject().put("values", shown)
                        .put("summary", summary).put("from", from == null ? "" : from));
            }
            return new JSONObject().put("sections", sections);
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static JSONObject settingsOf(Context context, java.util.Map<String, Object> member) {
        if (isSelf(context, member)) {
            return settingsHere(context);
        }
        String spki = TinyJson.string(member, FleetDocument.SPKI, "");
        String address = addressOf(member, spki);
        if (address.isEmpty()) {
            return null;
        }
        try {
            Reply reply = call(context, address, portOf(member, spki), spki, "GET",
                    "/fleet/settings", null);
            return reply.status == 200 || (reply.body != null && reply.body.has("error"))
                    ? reply.body : null;
        } catch (IOException | RuntimeException failed) {
            Log.d(TAG, "Settings not answered by key " + FleetTls.shortForm(spki) + ": "
                    + failed.getMessage());
            return null;
        }
    }

    /** Admitted by the caller's fleet key alone, and logged with who made it. */
    private void relayHere(String caller, byte[] body, OutputStream output) throws IOException {
        KioskService service = KioskService.liveService();
        HttpAdminServer server = service == null ? null : service.webAdmin();
        if (server == null) {
            respond(output, 409, error("the web admin is off on this panel"));
            return;
        }
        String method;
        String target;
        String type;
        byte[] content;
        try {
            JSONObject asked = new JSONObject(new String(body, StandardCharsets.UTF_8));
            method = asked.optString("method", "GET");
            target = asked.optString("target", "/");
            type = asked.optString("content_type", "");
            content = android.util.Base64.decode(asked.optString("body", ""),
                    android.util.Base64.DEFAULT);
        } catch (JSONException | IllegalArgumentException malformed) {
            respond(output, 400, error("the body must be a JSON object with a method and a target"));
            return;
        }
        if (!"GET".equals(method) && !"POST".equals(method) || !target.startsWith("/")) {
            respond(output, 400, error("only GET and POST of this web admin's own pages"));
            return;
        }
        if ("POST".equals(method)) {
            java.util.Map<String, Object> list = KioskConfig.fleetDocumentOf(context);
            java.util.Map<String, Object> from = list == null ? null : FleetDocument.memberByKey(list, caller);
            Log.i(TAG, "Web admin change made from "
                    + (from == null ? "key " + FleetTls.shortForm(caller)
                            : TinyJson.string(from, FleetDocument.NAME, "?"))
                    + " in manage mode: POST " + target.split("\\?", 2)[0]
                    + relayedSection(type, content));
        }
        byte[] answer = server.answerRelayed(method, target, type, content);
        try {
            output.write(("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\n"
                    + "Content-Length: " + answer.length + "\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.UTF_8));
            output.write(answer);
            output.flush();
        } catch (IOException gone) {
            Log.d(TAG, "Relayed answer not delivered: " + gone.getMessage());
        }
    }

    private static String relayedSection(String type, byte[] content) {
        if (type == null || !type.startsWith("application/x-www-form-urlencoded")
                || content.length > 65_536) {
            return "";
        }
        for (String pair : new String(content, StandardCharsets.UTF_8).split("&")) {
            if (pair.startsWith("section=")) {
                return " (" + pair.substring("section=".length()).replaceAll("[^a-z_]", "")
                        + ")";
            }
        }
        return "";
    }

    static byte[] relayOn(Context context, java.util.Map<String, Object> member, String method,
            String target, String contentType, byte[] body, String[] why) {
        if (body != null && body.length > MAX_RELAYED_BODY) {
            // Held three times over on both panels while relayed: an old tablet runs out of memory.
            why[0] = "too large to send through this panel; send fewer pictures at a time";
            return null;
        }
        String spki = TinyJson.string(member, FleetDocument.SPKI, "");
        String address = addressOf(member, spki);
        if (address.isEmpty()) {
            why[0] = "the panel did not answer";
            return null;
        }
        try {
            Reply reply = call(context, address, portOf(member, spki), spki, "POST",
                    "/fleet/relay", new JSONObject().put("method", method).put("target", target)
                            .put("content_type", contentType == null ? "" : contentType)
                            .put("body", android.util.Base64.encodeToString(body == null
                                    ? new byte[0] : body, android.util.Base64.NO_WRAP)),
                    MAX_RELAY);
            if (reply.status == 200) {
                return reply.content;
            }
            why[0] = reply.status == 404 ? "the panel runs an older Muralis without this"
                    : reply.reason();
            return null;
        } catch (IOException | RuntimeException | JSONException failed) {
            Log.d(TAG, "Relay not answered by key " + FleetTls.shortForm(spki) + ": "
                    + failed.getMessage());
            why[0] = "the panel did not answer";
            return null;
        }
    }

    private void speakerState(OutputStream output) throws IOException {
        KioskService service = KioskService.liveService();
        if (service == null) {
            respond(output, 409, error(SERVICE_DOWN));
        } else {
            respond(output, 200, service.speakerState());
        }
    }

    private void speakerAction(byte[] body, OutputStream output) throws IOException {
        String action;
        String value;
        try {
            JSONObject asked = new JSONObject(new String(body, StandardCharsets.UTF_8));
            action = asked.optString("action", "");
            value = asked.isNull("value") ? null : asked.optString("value", null);
        } catch (JSONException malformed) {
            respond(output, 400, error("the body must be a JSON object with an action"));
            return;
        }
        String problem = speakerActionHere(action, value);
        if (problem != null) {
            respond(output, 409, error(problem));
            return;
        }
        try {
            respond(output, 200, new JSONObject().put("status", "accepted"));
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static String speakerActionHere(String action, String value) {
        KioskService service = KioskService.liveService();
        return service == null ? SERVICE_DOWN : service.speakerAction(action, value);
    }

    /** Never on the main thread. */
    static JSONObject speakerStateOf(Context context, java.util.Map<String, Object> member) {
        if (isSelf(context, member)) {
            KioskService service = KioskService.liveService();
            return service == null ? null : service.speakerState();
        }
        String spki = TinyJson.string(member, FleetDocument.SPKI, "");
        String address = addressOf(member, spki);
        if (address.isEmpty()) {
            return null;
        }
        try {
            Reply reply = call(context, address, portOf(member, spki), spki, "GET",
                    "/fleet/speaker", null);
            if (reply.status == 404) {
                return new JSONObject().put("too_old", true);
            }
            return reply.status == 200 ? reply.body : null;
        } catch (IOException | RuntimeException | JSONException failed) {
            return null;
        }
    }

    /** Never on the main thread. */
    static String speakerActionOn(Context context, java.util.Map<String, Object> member,
            String action, String value, long sendBy) {
        if (isSelf(context, member)) {
            return speakerActionHere(action, value);
        }
        String spki = TinyJson.string(member, FleetDocument.SPKI, "");
        String address = addressOf(member, spki);
        if (address.isEmpty()) {
            return "not reached";
        }
        try {
            JSONObject asked = new JSONObject().put("action", action);
            if (value != null) {
                asked.put("value", value);
            }
            boolean[] sent = {false};
            Reply reply;
            try {
                reply = call(context, address, portOf(member, spki), spki, "POST",
                        "/fleet/speaker", asked, MAX_DOCUMENT, sendBy, sent);
            } catch (IOException failed) {
                return sent[0] ? "sent, no answer" : "not reached";
            }
            return reply.status == 200 ? null : reply.status == 404
                    ? "the panel's Muralis is too old for the Speakers card" : reply.reason();
        } catch (RuntimeException | JSONException failed) {
            Log.d(TAG, "Speaker action not answered by key " + FleetTls.shortForm(spki) + ": "
                    + failed.getMessage());
            return "not reached";
        }
    }

    static final class Picture {
        final byte[] jpeg;
        final String problem;

        Picture(byte[] jpeg, String problem) {
            this.jpeg = jpeg;
            this.problem = problem;
        }
    }

    static final String NO_PICTURE = "No picture: the panel did not answer";
    private static final String SERVICE_DOWN = "The panel's service is not running";
    private static final int MAX_PICTURE = 4 * 1024 * 1024;

    private static Picture ownPicture() {
        KioskService service = KioskService.liveService();
        if (service == null) {
            return new Picture(null, SERVICE_DOWN);
        }
        KioskService.Screenshot shot = service.captureScreen();
        if (shot.png == null) {
            return new Picture(null, shot.problem);
        }
        byte[] jpeg = KioskService.forBroker(shot.png);
        return jpeg == null ? new Picture(null, "The panel could not encode the screen")
                : new Picture(jpeg, null);
    }

    private static String ownIdentify() {
        KioskService service = KioskService.liveService();
        return service == null ? SERVICE_DOWN : service.identify();
    }

    static java.util.Map<String, Object> memberById(Context context, String id) {
        for (java.util.Map<String, Object> member
                : FleetDocument.members(KioskConfig.fleetDocumentOf(context))) {
            if (id != null && !id.isEmpty()
                    && id.equals(TinyJson.string(member, FleetDocument.ID, ""))) {
                return member;
            }
        }
        return null;
    }

    /** By the name only while the member endpoint has not read the key yet. */
    static boolean isSelf(Context context, java.util.Map<String, Object> member) {
        String key = KioskRuntimeState.fleetKey();
        String id = TinyJson.string(member, FleetDocument.ID, "");
        return key.isEmpty() ? KioskConfig.deviceIdOf(context).equals(id)
                : key.equals(TinyJson.string(member, FleetDocument.SPKI, ""));
    }

    /** Never on the main thread. */
    static Picture screenshotOf(Context context, java.util.Map<String, Object> member) {
        if (isSelf(context, member)) {
            return ownPicture();
        }
        String spki = TinyJson.string(member, FleetDocument.SPKI, "");
        String address = addressOf(member, spki);
        if (address.isEmpty()) {
            return new Picture(null, NO_PICTURE);
        }
        try {
            Reply reply = call(context, address, portOf(member, spki), spki, "GET",
                    "/fleet/screenshot", null, MAX_PICTURE);
            if (reply.status == 200 && reply.contentType.startsWith("image/jpeg")
                    && reply.content.length > 0) {
                return new Picture(reply.content, null);
            }
            return new Picture(null, reply.status == 200 ? NO_PICTURE : reply.reason());
        } catch (IOException | RuntimeException failed) {
            Log.d(TAG, "No picture from key " + FleetTls.shortForm(spki) + ": "
                    + failed.getMessage());
            return new Picture(null, NO_PICTURE);
        }
    }

    /** Never on the main thread. */
    static String identifyOn(Context context, java.util.Map<String, Object> member) {
        if (isSelf(context, member)) {
            return ownIdentify();
        }
        String spki = TinyJson.string(member, FleetDocument.SPKI, "");
        String address = addressOf(member, spki);
        if (address.isEmpty()) {
            return "the panel did not answer";
        }
        try {
            Reply reply = call(context, address, portOf(member, spki), spki, "POST",
                    "/fleet/identify", new JSONObject());
            return reply.status == 200 ? null : reply.reason();
        } catch (IOException | RuntimeException failed) {
            Log.d(TAG, "Identify not answered by key " + FleetTls.shortForm(spki) + ": "
                    + failed.getMessage());
            return "the panel did not answer";
        }
    }

    private static JSONObject error(String reason) {
        try {
            return new JSONObject().put("error", reason);
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static String callerOf(SSLSocket channel) throws IOException {
        Certificate[] presented = channel.getSession().getPeerCertificates();
        return FleetTls.spkiOf((X509Certificate) presented[0]);
    }

    private static void respond(OutputStream output, int status, JSONObject body) throws IOException {
        respond(output, status, "application/json; charset=utf-8",
                (body.toString() + "\n").getBytes(StandardCharsets.UTF_8));
    }

    private static void respond(OutputStream output, int status, String contentType,
            byte[] content) throws IOException {
        String head = "HTTP/1.1 " + status + " " + reason(status) + "\r\n"
                + "Content-Type: " + contentType + "\r\n"
                + "Content-Length: " + content.length + "\r\n"
                + "Connection: close\r\n\r\n";
        ByteArrayOutputStream whole = new ByteArrayOutputStream(head.length() + content.length);
        whole.write(head.getBytes(StandardCharsets.US_ASCII));
        whole.write(content);
        output.write(whole.toByteArray());
        output.flush();
    }

    private static String reason(int status) {
        switch (status) {
            case 200: return "OK";
            case 400: return "Bad Request";
            case 403: return "Forbidden";
            case 404: return "Not Found";
            case 405: return "Method Not Allowed";
            case 409: return "Conflict";
            case 410: return "Gone";
            case 413: return "Content Too Large";
            case 429: return "Too Many Requests";
            case 431: return "Request Header Fields Too Large";
            default: return "Error";
        }
    }

    private static byte[] readBody(InputStream input, int length) throws IOException {
        byte[] body = new byte[length];
        int read = 0;
        while (read < length) {
            int got = input.read(body, read, length - read);
            if (got == -1) {
                throw new IOException("the body ended early");
            }
            read += got;
        }
        return body;
    }

    private static String readLine(InputStream input) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(128);
        int b;
        while ((b = input.read()) != -1) {
            if (b == '\n') {
                byte[] bytes = buffer.toByteArray();
                int length = bytes.length;
                if (length > 0 && bytes[length - 1] == '\r') {
                    length--;
                }
                return new String(bytes, 0, length, StandardCharsets.UTF_8);
            }
            buffer.write(b);
            if (buffer.size() > MAX_LINE) {
                throw new IOException("line too long");
            }
        }
        return buffer.size() == 0 ? null : buffer.toString("UTF-8");
    }

    private static void closeQuietly(java.io.Closeable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (IOException ignored) {
        }
    }
}
