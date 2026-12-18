/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.SystemClock;
import android.util.Base64;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * The panel as an ESPHome device on the network: the native API on its own port, announced over
 * mDNS as {@code _esphomelib._tcp}, beside MQTT and independent of it. The protocol and the
 * pairing rules are in {@link EspHomeSession}; this class owns the socket, the threads, the
 * announcement, the key in the {@link SecretStore} and the ten-minute pairing window that opens
 * when the server starts with no key.
 */
final class EspHomeServer {
    private static final String TAG = "MuralisEspHome";
    static final long PAIRING_MS = 10 * 60_000L;
    private static final int MAX_CLIENTS = 4;
    /** Home Assistant pings every 20 seconds or so; three minutes of silence is a dead client. */
    private static final int READ_TIMEOUT_MS = 180_000;
    /**
     * The time a connection has to get its hello accepted: one that never does (silent, pinging
     * or trickling bytes) must not hold one of the four places.
     */
    private static final int HELLO_TIMEOUT_MS = 10_000;
    /** A touch event at most this often: a swipe is one touch to the smart home, not twenty. */
    private static final long TOUCH_GAP_MS = 1_000L;

    private static volatile EspHomeServer running;
    /** The port the last start could not have, for the state line; 0 when none failed. */
    private static volatile int portRefused;

    private final KioskService service;
    private final int port;
    private final String deviceId;
    private final String mac;
    private final List<EspHomeEntities.SensorSpec> sensors;
    private final ServerSocket socket;
    private final Set<EspHomeSession> sessions = ConcurrentHashMap.newKeySet();
    /** Each session's socket, so the server can end a session blocked in a read. */
    private final Map<EspHomeSession, Socket> closers = new ConcurrentHashMap<>();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(
            runnable -> new Thread(runnable, "MuralisEspHomeTimer"));
    private final SecureRandom random = new SecureRandom();
    private final NoiseResponder.Primitives primitives = new BouncyNoisePrimitives();
    private final Map<Integer, byte[]> lastStates = new HashMap<>();
    private volatile byte[] key;
    /** A key stored but unreadable at start, until the first unlock; see {@link #readKey}. */
    private volatile boolean keyUnreadable;
    private volatile long pairingUntil;
    private volatile boolean stopped;
    private volatile List<EspHomeEntities.Entity> entities = Collections.emptyList();
    private volatile String signature = "";
    private volatile long lastTouchMs;
    private NsdManager.RegistrationListener announcement;
    private String announcedKey = "";

    private EspHomeServer(KioskService service, int port, String deviceId, ServerSocket socket) {
        this.service = service;
        this.port = port;
        this.deviceId = deviceId;
        this.mac = KioskConfig.espHomeMacOf(service);
        this.socket = socket;
        List<EspHomeEntities.SensorSpec> specs = new ArrayList<>();
        for (Sensors.Def def : Sensors.ALL) {
            if (def.kind != Sensors.Kind.PANEL) {
                specs.add(new EspHomeEntities.SensorSpec(def.id, def.name,
                        Sensors.BINARY.equals(def.platform), def.deviceClass, def.unit,
                        def.stateClass));
            }
        }
        this.sensors = Collections.unmodifiableList(specs);
    }

    /** Starts the server on {@code port}, or returns null when the port cannot be had. */
    static EspHomeServer start(KioskService service, int port, String deviceId) {
        ServerSocket socket;
        try {
            socket = new ServerSocket();
            socket.setReuseAddress(true);
            socket.bind(new InetSocketAddress(port));
        } catch (IOException | IllegalArgumentException taken) {
            Log.e(TAG, "ESPHome API off: port " + port + " cannot be used (" + taken.getMessage()
                    + "); it is probably in use, choose another");
            portRefused = port;
            return null;
        }
        portRefused = 0;
        EspHomeServer server = new EspHomeServer(service, port, deviceId, socket);
        server.key = server.readKey();
        if (server.key == null) {
            server.pairingUntil = SystemClock.elapsedRealtime() + PAIRING_MS;
        }
        server.publish(service.telemetryJson());
        Thread accept = new Thread(server::acceptLoop, "MuralisEspHomeAccept");
        accept.start();
        server.timer.scheduleWithFixedDelay(server::announce, 0, 60, TimeUnit.SECONDS);
        running = server;
        Log.i(TAG, "ESPHome API listening on port " + port
                + (server.key == null ? ", pairing for ten minutes" : ", paired"));
        return server;
    }

    void stop() {
        stopped = true;
        if (running == this) {
            running = null;
        }
        try {
            socket.close();
        } catch (IOException ignored) {
            // Closing is all that was wanted.
        }
        closeAll();
        submit(this::withdraw);
        timer.shutdown();
    }

    /** What both settings surfaces say of it: off, its port taken, pairing, paired. */
    static String stateLine(KioskConfig config) {
        if (!config.espHome) {
            return "Off";
        }
        EspHomeServer server = running;
        if (server == null) {
            return portRefused == config.espHomePort
                    ? "Port " + config.espHomePort + " is in use by another service"
                    : "Starting";
        }
        if (server.keyUnreadable) {
            return "Paired, waiting for the first unlock to read the key";
        }
        if (server.key != null) {
            int clients = 0;
            for (EspHomeSession session : server.sessions) {
                if (session.access() == EspHomeSession.Access.FULL) {
                    clients++;
                }
            }
            return clients == 0 ? "Paired, no smart home connected"
                    : clients == 1 ? "Paired, connected" : "Paired, " + clients + " connections";
        }
        long left = server.pairingUntil - SystemClock.elapsedRealtime();
        if (left > 0) {
            long minutes = Math.max(1, (left + 59_999) / 60_000);
            return "Ready to pair for " + minutes + (minutes == 1 ? " minute" : " minutes")
                    + ": add the panel in the smart home's ESPHome integration";
        }
        return "Not paired: pair again to let a smart home add the panel";
    }

    /**
     * Forgets the key and opens the pairing window again; the smart home that had the key loses
     * the panel. From both settings surfaces.
     */
    static void pairAgain(Context context) {
        new SecretStore(KioskConfig.storageContext(context)).clear(KioskConfig.ESPHOME_KEY);
        EspHomeServer server = running;
        if (server != null) {
            server.key = null;
            server.pairingUntil = SystemClock.elapsedRealtime() + PAIRING_MS;
            server.closeAll();
            server.submit(server::announce);
        }
    }

    /** The network came back: announce again, since a dropped network drops the announcement. */
    static void reannounce() {
        EspHomeServer server = running;
        if (server != null) {
            server.submit(() -> {
                server.announcedKey = "";
                server.announce();
            });
        }
    }

    /** Whether the key was stored but could not be read at start; the unlock restarts it. */
    static boolean keyUnreadable() {
        EspHomeServer server = running;
        return server != null && server.keyUnreadable;
    }

    /** Work for the timer thread; after stop() it is dropped rather than thrown at the caller. */
    private void submit(Runnable work) {
        try {
            timer.execute(work);
        } catch (java.util.concurrent.RejectedExecutionException stopped) {
            // The server stopped meanwhile: nothing left to tell anyone.
        }
    }

    /** The newest telemetry: entities listed again when they changed, otherwise new states. */
    static void publishState(JSONObject state) {
        EspHomeServer server = running;
        if (server != null) {
            server.submit(() -> server.publish(state));
        }
    }

    /** A touch on the screen, from the activity. */
    static void touched() {
        EspHomeServer server = running;
        if (server == null) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (now - server.lastTouchMs < TOUCH_GAP_MS) {
            return;
        }
        server.lastTouchMs = now;
        server.submit(() -> {
            for (EspHomeSession session : server.sessions) {
                try {
                    session.pushEvent(EspHomeEntities.touched());
                } catch (IOException gone) {
                    session.close();
                }
            }
        });
    }

    /** A tag held to the panel, to Home Assistant's Tags. */
    static void tagRead(String tagId) {
        EspHomeServer server = running;
        if (server == null || tagId.isEmpty()) {
            return;
        }
        server.submit(() -> {
            for (EspHomeSession session : server.sessions) {
                try {
                    session.pushTag(tagId);
                } catch (IOException gone) {
                    session.close();
                }
            }
        });
    }

    static boolean isRunning() {
        return running != null;
    }

    private void publish(JSONObject state) {
        List<EspHomeEntities.Entity> now = EspHomeEntities.catalogue(state, sensors);
        String nowSignature = EspHomeEntities.signature(now);
        entities = now;
        if (!nowSignature.equals(signature)) {
            boolean first = signature.isEmpty();
            signature = nowSignature;
            synchronized (lastStates) {
                lastStates.clear();
            }
            if (!first) {
                // ESPHome clients list entities once per connection: a new list needs a new one.
                closeAll();
            }
            return;
        }
        List<EspHomeWire.Packet> changed = new ArrayList<>();
        synchronized (lastStates) {
            for (EspHomeEntities.Entity entity : now) {
                EspHomeWire.Packet packet = EspHomeEntities.state(entity, state);
                if (packet == null) {
                    continue;
                }
                byte[] before = lastStates.put(entity.key, packet.payload);
                if (before == null || !java.util.Arrays.equals(before, packet.payload)) {
                    changed.add(packet);
                }
            }
        }
        if (changed.isEmpty()) {
            return;
        }
        for (EspHomeSession session : sessions) {
            try {
                session.pushStates(changed);
            } catch (IOException gone) {
                session.close();
            }
        }
    }

    private void acceptLoop() {
        while (!stopped) {
            Socket client;
            try {
                client = socket.accept();
            } catch (IOException closed) {
                if (!stopped) {
                    Log.w(TAG, "ESPHome API stopped accepting: " + closed.getMessage());
                }
                return;
            }
            if (sessions.size() >= MAX_CLIENTS) {
                closeQuietly(client);
                continue;
            }
            Thread thread = new Thread(() -> serve(client), "MuralisEspHomeClient");
            thread.start();
        }
    }

    private void serve(Socket client) {
        EspHomeSession session = null;
        try {
            client.setSoTimeout(READ_TIMEOUT_MS);
            client.setTcpNoDelay(true);
            session = new EspHomeSession(new Host(), new BufferedInputStream(
                    client.getInputStream()), new BufferedOutputStream(client.getOutputStream()),
                    primitives, random);
            sessions.add(session);
            EspHomeSession admitting = session;
            try {
                timer.schedule(() -> {
                    if (admitting.access() == EspHomeSession.Access.NONE) {
                        admitting.close();
                        closeQuietly(client);
                    }
                }, HELLO_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            } catch (java.util.concurrent.RejectedExecutionException stopped) {
                // The server stopped meanwhile; closing it closes this connection too.
            }
            closers.put(session, client);
            session.run();
        } catch (IOException ended) {
            // A client leaving, timing out or breaking the protocol: nothing to tell anyone.
        } catch (RuntimeException broken) {
            Log.w(TAG, "An ESPHome client was dropped: " + broken);
        } finally {
            if (session != null) {
                sessions.remove(session);
                closers.remove(session);
                if (session.access() != EspHomeSession.Access.NONE) {
                    Log.i(TAG, "ESPHome client \"" + session.clientName() + "\" left");
                }
            }
            closeQuietly(client);
            service.publishStateSoon();
        }
    }

    private void closeAll() {
        for (Map.Entry<EspHomeSession, Socket> entry : closers.entrySet()) {
            entry.getKey().close();
            closeQuietly(entry.getValue());
        }
    }

    private static void closeQuietly(Socket client) {
        try {
            client.close();
        } catch (IOException ignored) {
            // Closing is all that was wanted.
        }
    }

    private byte[] readKey() {
        String stored = new SecretStore(KioskConfig.storageContext(service))
                .getOrNull(KioskConfig.ESPHOME_KEY);
        if (stored == null) {
            // Stored but unreadable now (the Keystore before the first unlock): fail closed with
            // a key nobody has, rather than reopen pairing over a key that still exists.
            Log.w(TAG, "The ESPHome key cannot be read yet; no client can connect until it can");
            keyUnreadable = true;
            byte[] unknown = new byte[32];
            random.nextBytes(unknown);
            return unknown;
        }
        if (stored.isEmpty()) {
            return null;
        }
        return EspHomeSession.decodeKey(stored.getBytes(StandardCharsets.US_ASCII));
    }

    /** The name ESPHome devices go by: lower case, digits and dashes, at most 31. */
    String deviceName() {
        String name = deviceId.toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9-]", "-");
        return name.length() > 31 ? name.substring(0, 31) : name;
    }

    /** The panel's MAC address to the smart home: stored once, see KioskConfig.espHomeMacOf. */
    String mac() {
        return mac;
    }

    private void announce() {
        if (stopped) {
            return;
        }
        boolean paired = key != null;
        String now = deviceName() + paired + port;
        if (now.equals(announcedKey)) {
            return;
        }
        withdraw();
        NsdManager nsd = service.getApplicationContext().getSystemService(NsdManager.class);
        if (nsd == null) {
            return;
        }
        NsdManager.RegistrationListener listener = new NsdManager.RegistrationListener() {
            @Override
            public void onServiceRegistered(NsdServiceInfo registered) {
                Log.i(TAG, "Announced as " + registered.getServiceName());
            }

            @Override
            public void onRegistrationFailed(NsdServiceInfo failed, int error) {
                Log.w(TAG, "The ESPHome announcement failed: " + error);
                announcedKey = "";
            }

            @Override
            public void onServiceUnregistered(NsdServiceInfo gone) {
            }

            @Override
            public void onUnregistrationFailed(NsdServiceInfo gone, int error) {
            }
        };
        try {
            NsdServiceInfo info = new NsdServiceInfo();
            info.setServiceName(deviceName());
            info.setServiceType("_esphomelib._tcp");
            info.setPort(port);
            info.setAttribute("friendly_name", "Muralis " + deviceId);
            info.setAttribute("version", BuildConfig.VERSION_NAME);
            info.setAttribute("mac", mac());
            info.setAttribute("network", "wifi");
            info.setAttribute(paired ? "api_encryption" : "api_encryption_supported",
                    NoiseResponder.PROTOCOL);
            if (!paired) {
                info.setAttribute("api_provisioning", "zero-psk");
            }
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener);
            announcement = listener;
            announcedKey = now;
        } catch (RuntimeException refused) {
            Log.w(TAG, "The ESPHome announcement was refused", refused);
            announcedKey = now;
        }
    }

    private void withdraw() {
        NsdManager.RegistrationListener listener = announcement;
        announcement = null;
        announcedKey = "";
        NsdManager nsd = service.getApplicationContext().getSystemService(NsdManager.class);
        if (listener != null && nsd != null) {
            try {
                nsd.unregisterService(listener);
            } catch (RuntimeException alreadyGone) {
                // Withdrawn already, or never registered.
            }
        }
    }

    /** The panel as each session sees it. */
    private final class Host implements EspHomeSession.Host {
        @Override
        public String name() {
            return deviceName();
        }

        @Override
        public String friendlyName() {
            return "Muralis " + deviceId;
        }

        @Override
        public String mac() {
            return EspHomeServer.this.mac();
        }

        @Override
        public String version() {
            return BuildConfig.VERSION_NAME;
        }

        @Override
        public String manufacturer() {
            return android.os.Build.MANUFACTURER;
        }

        @Override
        public String model() {
            return android.os.Build.MODEL;
        }

        @Override
        public int webAdminPort() {
            // Home Assistant links the device page here; the admin answers only with a password.
            KioskConfig config = KioskConfig.load(service);
            return config.webAdminEnabled && !config.httpAdminPassword.isEmpty()
                    ? config.httpPort : 0;
        }

        @Override
        public byte[] key() {
            return key;
        }

        @Override
        public boolean pairingOpen() {
            return key == null && SystemClock.elapsedRealtime() < pairingUntil;
        }

        @Override
        public boolean storeKey(byte[] newKey) {
            SecretStore store = new SecretStore(KioskConfig.storageContext(service));
            if (newKey.length == 0) {
                store.clear(KioskConfig.ESPHOME_KEY);
                key = null;
                // Removed by the smart home: closed until a person pairs it again or the panel
                // restarts, when it is open for ten minutes as every unpaired ESPHome device is.
                pairingUntil = 0;
                Log.i(TAG, "The smart home removed its ESPHome key");
            } else {
                String encoded = Base64.encodeToString(newKey, Base64.NO_WRAP);
                store.put(KioskConfig.ESPHOME_KEY, encoded);
                if (!encoded.equals(store.getOrNull(KioskConfig.ESPHOME_KEY))) {
                    Log.w(TAG, "The ESPHome key could not be stored");
                    return false;
                }
                key = newKey.clone();
                pairingUntil = 0;
                Log.i(TAG, "Paired: the smart home set its ESPHome key");
            }
            // Every connection made under the old rules ends, a moment after the answer left.
            try {
                timer.schedule(EspHomeServer.this::closeAll, 1, TimeUnit.SECONDS);
            } catch (java.util.concurrent.RejectedExecutionException stopped) {
                // Stopped meanwhile: every session is closed already.
            }
            submit(EspHomeServer.this::announce);
            service.publishStateSoon();
            return true;
        }

        @Override
        public List<EspHomeEntities.Entity> entities() {
            return entities;
        }

        @Override
        public JSONObject state() {
            return service.telemetryJson();
        }

        @Override
        public String run(EspHomeEntities.Command command) {
            KioskCommandDispatcher.Result result =
                    service.dispatchJson(command.name, command.arguments);
            if (!"accepted".equals(result.status)) {
                Log.i(TAG, "ESPHome " + command.name + " " + result.status + ": "
                        + result.detail);
                return result.detail;
            }
            return null;
        }
    }
}
