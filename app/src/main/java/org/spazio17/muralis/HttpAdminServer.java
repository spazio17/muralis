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
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/** Fails closed: no socket is bound until an admin password has been set. */
final class HttpAdminServer {
    private static final String TAG = "MuralisHttp";
    static final int MIN_ADMIN_PASSWORD_LENGTH = 8;
    private static final java.util.Set<String> BOXED_SECTIONS = Collections.unmodifiableSet(
            new java.util.HashSet<>(java.util.Arrays.asList(
                    "dashboard", "mqtt", "esphome", "webadmin", "fleet", "sequences", "panel",
                    "certificate", "adopt")));
    private static final int SOCKET_TIMEOUT_MS = 10_000;

    private static String boxOf(String noticeSection) {
        return "certificate".equals(noticeSection) ? "webadmin"
                : "adopt".equals(noticeSection) ? "fleet" : noticeSection;
    }
    /**
     * On a poor Wi-Fi link a lost segment waits a second or more for its resend, so not much
     * shorter.
     */
    private static final int HANDSHAKE_TIMEOUT_MS = 8_000;
    private static final int SHUTDOWN_WAIT_MS = 1_000;
    private static final int MAX_REQUEST_LINE_LENGTH = 4_096;
    private static final int MAX_HEADER_LINES = 40;
    private static final int MAX_BODY_BYTES = 16_384;
    private static final int MAX_UPLOAD_BYTES = 24 * 1024 * 1024;
    private static final int MAX_ORDER_BYTES = 256 * 1024;
    /** The rules are bounded in characters, of up to three bytes each as UTF-8. */
    private static final int MAX_DOCUMENT_BYTES = 640 * 1024;
    private static final int MAX_CERTIFICATE_BYTES = 64 * 1024;
    private static final int MAX_PICTURE_BYTES = 12 * 1024 * 1024;
    private static final int UPLOAD_DEADLINE_MS = 120_000;
    private static final int FLEET_PROXY_DEADLINE_MS = 20_000;
    private static final int ADOPT_DEADLINE_MS = (int) FleetServer.CODE_SEARCH_MS + 20_000;
    private static final int INTEGRATION_DEADLINE_MS = (int) IntegrationRunner.TRY_DEADLINE_MS
            + 5_000;
    private static final int WORKER_THREADS = 16;
    private static final int PER_HOST_CONNECTIONS = 12;
    /**
     * Bounded, because every waiting socket holds a file descriptor: with an unbounded queue anyone
     * on the network could use them all up before a password is asked, and MQTT could then open no
     * socket either.
     */
    private static final int ACCEPT_QUEUE_DEPTH = 8;
    /**
     * SOCKET_TIMEOUT_MS is per read, so a client that dribbles one byte at a time would reset it
     * and hold a worker for ever.
     */
    private static final int REQUEST_DEADLINE_MS = 8_000;
    /** Short, because an idle connection holds a worker. */
    private static final int KEEP_ALIVE_IDLE_MS = 3_000;
    private static final int KEEP_ALIVE_MAX_REQUESTS = 100;
    /** Only for a request read whole, so nothing of it is left unread. */
    private static final ThreadLocal<Boolean> keepOpen = ThreadLocal.withInitial(() -> false);
    private static final ThreadLocal<Boolean> answeredOpen = ThreadLocal.withInitial(() -> false);
    private static final long STREAM_STALL_MS = 15_000;
    private static final long ACCEPT_RETRY_DELAY_MS = 250L;

    private final String commandScript;
    private final String settingScript;
    private final String checkScript;
    private final String statsScript;
    private final String automationScript;
    private final String listDetailScript;
    private final String themeScript;
    private final String pictureScript;
    private final String playlistScript;
    private final String menuScript;
    private final String fleetScript;
    private final String speakersScript;
    private final String qrScript;
    private final String cameraScript;
    private final String pageCss;
    private final String pageIcon;


    private final Context context;
    private final KioskService kioskService;

    private ServerSocket serverSocket;
    /**
     * One object, so a reload never pairs one certificate's words with another's fingerprint. Its
     * socket factory is null when no key can be read; the server then answers every request closed
     * and never asks for the password.
     */
    private volatile AdminCertificate served;
    /** A reload finishing late must not speak for a stopped server. */
    private final Object tlsLock = new Object();
    private final java.util.concurrent.atomic.AtomicLong reloads =
            new java.util.concurrent.atomic.AtomicLong();
    private final java.util.Set<Socket> idleKept =
            java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static final ThreadLocal<Boolean> answered = ThreadLocal.withInitial(() -> false);
    private static final long RELOAD_RETRY_MS = 5_000;
    /** A worker blocked in a socket read cannot be interrupted, so stop() closes these. */
    private final java.util.Set<Socket> liveSockets =
            Collections.synchronizedSet(new java.util.HashSet<>());
    /** Counted from accept(), since one waiting in the queue holds a descriptor too. */
    private final Map<String, Integer> hostConnections = new java.util.HashMap<>();
    /** Lives as long as the server, since an attacker gets a fresh connection per attempt. */
    private final AuthThrottle authThrottle = new AuthThrottle();
    // Process-wide: a controller reload must not overlap two upload bodies of the full size.
    private static final java.util.concurrent.Semaphore uploadSlot =
            new java.util.concurrent.Semaphore(1);
    private final java.util.concurrent.ScheduledExecutorService connectionDeadlines =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
    private long lastCapacityLogMs;
    private ExecutorService workers;
    private Thread acceptThread;
    private volatile boolean running;
    private String boundAdminPassword = "";
    private volatile int boundPort = -1;

    HttpAdminServer(Context context, KioskService kioskService) {
        this.context = context;
        this.kioskService = kioskService;
        commandScript = script(R.raw.admin_command);
        settingScript = script(R.raw.admin_setting);
        checkScript = script(R.raw.admin_check);
        statsScript = script(R.raw.admin_stats);
        automationScript = script(R.raw.admin_automation);
        listDetailScript = script(R.raw.admin_listdetail);
        themeScript = script(R.raw.admin_theme);
        pictureScript = script(R.raw.admin_pictures);
        playlistScript = script(R.raw.admin_albums);
        menuScript = script(R.raw.admin_menu);
        fleetScript = script(R.raw.admin_fleet);
        speakersScript = script(R.raw.admin_speakers);
        qrScript = script(R.raw.admin_qr);
        cameraScript = script(R.raw.admin_camera);
        pageCss = readRawText(R.raw.admin) + "\n" + readRawText(R.raw.admin_palettes);
        pageIcon = "data:image/svg+xml;base64," + android.util.Base64.encodeToString(
                readRawText(R.raw.admin_icon).trim().getBytes(StandardCharsets.UTF_8),
                android.util.Base64.NO_WRAP);
    }

    private String script(int rawRes) {
        return "<script>\n" + readRawText(rawRes) + "</script>";
    }

    void start() {
        KioskConfig config = KioskConfig.load(context);
        if (!config.webAdminEnabled) {
            Log.i(TAG, "HTTP admin disabled by the operator");
            KioskRuntimeState.publishHttpAdminState(false, config.httpPort, "disabled");
            return;
        }
        if (config.httpAdminPassword.length() < MIN_ADMIN_PASSWORD_LENGTH) {
            Log.i(TAG, "HTTP admin disabled: no admin password of sufficient length is configured");
            KioskRuntimeState.publishHttpAdminState(false, config.httpPort, "no password");
            return;
        }
        served = AdminCertificate.load(context);
        try {
            serverSocket = new ServerSocket();
            serverSocket.setReuseAddress(true);
            serverSocket.bind(new InetSocketAddress(config.httpPort));
        } catch (IOException exception) {
            Log.e(TAG, "Unable to bind HTTP admin port " + config.httpPort, exception);
            serverSocket = null;
            KioskRuntimeState.publishHttpAdminState(false, config.httpPort, "port unavailable");
            return;
        }
        boundAdminPassword = config.httpAdminPassword;
        boundPort = config.httpPort;
        // Not Executors.newFixedThreadPool, whose queue is unbounded.
        workers = new java.util.concurrent.ThreadPoolExecutor(
                WORKER_THREADS, WORKER_THREADS, 0L, TimeUnit.MILLISECONDS,
                new java.util.concurrent.ArrayBlockingQueue<>(ACCEPT_QUEUE_DEPTH));
        running = true;
        acceptThread = new Thread(this::acceptLoop, "MuralisHttpAccept");
        acceptThread.start();
        KioskRuntimeState.publishHttpAdminState(true, config.httpPort, "");
        publish(served);
        Log.i(TAG, (served.secure() ? "HTTPS" : "HTTP (no certificate)")
                + " admin listening on port " + config.httpPort);
    }

    private static void publish(AdminCertificate certificate) {
        KioskRuntimeState.publishHttpAdminTls(certificate.secure(), certificate.fingerprint,
                !certificate.secure() ? "" : certificate.uploaded
                        ? KioskConfig.CERTIFICATE_UPLOADED : KioskConfig.CERTIFICATE_OWN,
                certificate.uploadProblem);
    }

    private boolean secure() {
        AdminCertificate certificate = served;
        return certificate != null && certificate.secure();
    }

    /**
     * Without closing the listening socket: a restart would cut the answer that says the upload was
     * kept.
     */
    void reloadCertificate() {
        reloadCertificate(true);
    }

    private void reloadCertificate(boolean mayRetry) {
        if (!running) {
            return;
        }
        long ticket = reloads.incrementAndGet();
        // Outside the lock: a Keystore round trip must not hold up stop().
        AdminCertificate loaded = AdminCertificate.load(context);
        synchronized (tlsLock) {
            if (!running || ticket != reloads.get()) {
                return;
            }
            AdminCertificate current = served;
            if (!loaded.secure() && current != null && current.secure()) {
                // A Keystore briefly away: the certificate already serving stays, and the read is
                // tried once more, so a deleted one is not served until the next restart.
                Log.w(TAG, "No certificate could be read; the one served stays"
                        + (mayRetry ? " and the read is tried again" : ""));
                if (mayRetry) {
                    try {
                        // On a thread of its own: the deadline thread must not wait on the
                        // Keystore.
                        connectionDeadlines.schedule(() -> new Thread(
                                () -> reloadCertificate(false), "MuralisCertificateRetry").start(),
                                RELOAD_RETRY_MS, TimeUnit.MILLISECONDS);
                    } catch (java.util.concurrent.RejectedExecutionException stopping) {
                    }
                }
                return;
            }
            served = loaded;
            publish(loaded);
        }
        // This request's connection closes after its answer and the kept ones close now, so the
        // browser's next fetch shakes hands with the new certificate.
        keepOpen.set(false);
        for (Socket idle : idleKept) {
            closeQuietly(idle);
        }
        Log.i(TAG, "Web admin now serves " + (!loaded.secure() ? "nothing (closed until a certificate can be used)"
                : loaded.uploaded ? "the uploaded certificate" : "this panel's own certificate"));
    }

    void stop() {
        synchronized (tlsLock) {
            running = false;
        }
        connectionDeadlines.shutdownNow();
        KioskRuntimeState.publishHttpAdminState(false, KioskRuntimeState.httpAdminPort(),
                "stopped");
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException ignored) {
            }
        }
        // Closing the accepted sockets is what unblocks the workers: a thread in a socket read
        // ignores interrupt(), and stop() runs on the main thread.
        synchronized (liveSockets) {
            for (Socket socket : liveSockets) {
                closeQuietly(socket);
            }
            liveSockets.clear();
        }
        if (acceptThread != null) {
            try {
                acceptThread.join(SHUTDOWN_WAIT_MS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        if (workers != null) {
            workers.shutdownNow();
            try {
                workers.awaitTermination(SHUTDOWN_WAIT_MS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void acceptLoop() {
        while (running) {
            Socket socket;
            try {
                socket = serverSocket.accept();
            } catch (IOException exception) {
                if (running) {
                    Log.w(TAG, "HTTP admin accept failed", exception);
                    // accept() failing usually means the process is out of file descriptors, which
                    // persists: retrying at once would spin this thread.
                    try {
                        Thread.sleep(ACCEPT_RETRY_DELAY_MS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
                continue;
            }
            String host = remoteHostOf(socket);
            if (!reserveHostSlot(host)) {
                logCapacityRefusal();
                closeQuietly(socket);
                continue;
            }
            try {
                liveSockets.add(socket);
                workers.execute(() -> {
                    try {
                        handleConnection(socket);
                    } finally {
                        releaseHostSlot(host);
                    }
                });
            } catch (RejectedExecutionException busy) {
                liveSockets.remove(socket);
                logCapacityRefusal();
                releaseHostSlot(host);
                closeQuietly(socket);
            }
        }
    }

    private void logCapacityRefusal() {
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - lastCapacityLogMs >= 30_000L) {
            lastCapacityLogMs = now;
            Log.w(TAG, "Web admin connection capacity reached; refusing new connections");
        }
    }

    private static String remoteHostOf(Socket socket) {
        java.net.InetAddress address = socket.getInetAddress();
        return address == null ? "unknown" : address.getHostAddress();
    }

    private boolean reserveHostSlot(String host) {
        synchronized (hostConnections) {
            int held = hostConnections.containsKey(host) ? hostConnections.get(host) : 0;
            if (held >= PER_HOST_CONNECTIONS) {
                return false;
            }
            hostConnections.put(host, held + 1);
            return true;
        }
    }

    private void releaseHostSlot(String host) {
        synchronized (hostConnections) {
            Integer held = hostConnections.get(host);
            if (held == null) {
                return;
            }
            if (held <= 1) {
                hostConnections.remove(host);
            } else {
                hostConnections.put(host, held - 1);
            }
        }
    }

    private void handleConnection(Socket socket) {
        liveSockets.add(socket);
        // The channel a reply goes down: the TLS socket once the handshake is done, the raw one
        // before. A 500 written to the raw socket under TLS would be plaintext inside the encrypted
        // stream.
        Socket channel = socket;
        // Held apart from the channel, so a wrapper whose handshake failed is still released.
        // autoClose is false: closing it never touches the raw socket, which the redirect below
        // still needs.
        SSLSocket tlsToRelease = null;
        OutputStream output = null;
        boolean uploadHeld = false;
        java.util.concurrent.ScheduledFuture<?> deadline = null;
        try {
            socket.setSoTimeout(HANDSHAKE_TIMEOUT_MS);
            deadline = connectionDeadlines.schedule(() -> closeQuietly(socket),
                    HANDSHAKE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            // Every connection is handed to TLS first: Android's Conscrypt wraps the file
            // descriptor, so nothing can be peeked before it. BoringSSL names a plain HTTP request
            // it was fed, and that one case is answered on the raw socket with a redirect to the
            // https address, never asking for a password in plain text.
            InputStream plain;
            AdminCertificate certificate = served;
            SSLSocketFactory tlsFactory = certificate == null ? null : certificate.socketFactory;
            if (tlsFactory != null) {
                SSLSocket tls = (SSLSocket) tlsFactory.createSocket(
                        socket, null, socket.getPort(), false);
                tls.setUseClientMode(false);
                tls.setSoTimeout(HANDSHAKE_TIMEOUT_MS);
                tlsToRelease = tls;
                // Assigned only once the handshake has succeeded: otherwise the barrier at the end
                // closes this wrapper over the same file descriptor, and Conscrypt's teardown cuts
                // off the redirect just written.
                try {
                    tls.startHandshake();
                } catch (IOException refused) {
                    if (looksLikePlainHttp(refused)) {
                        redirectToHttps(socket);
                    } else {
                        Log.d(TAG, "TLS handshake did not complete: " + refused.getMessage()
                                + (refused.getCause() == null ? "" : " / " + refused.getCause().getMessage()));
                    }
                    return;
                }
                channel = tls;
                plain = tls.getInputStream();
            } else {
                // No certificate can be used right now: the admin stays closed and never takes the
                // password over plain text. Nothing of the request is read.
                answerClosed(socket);
                return;
            }
            DeadlineInputStream input = new DeadlineInputStream(plain, REQUEST_DEADLINE_MS);
            output = channel.getOutputStream();

            for (int requests = 0; ; requests++) {
                if (requests > 0) {
                    idleKept.add(socket);
                    if (served != certificate) {
                        return;
                    }
                    if (uploadHeld) {
                        uploadSlot.release();
                        uploadHeld = false;
                    }
                    deadline.cancel(false);
                    deadline = connectionDeadlines.schedule(() -> closeQuietly(socket),
                            KEEP_ALIVE_IDLE_MS + 1_000, TimeUnit.MILLISECONDS);
                    input.extend(KEEP_ALIVE_IDLE_MS + 1_000);
                    try {
                        channel.setSoTimeout(KEEP_ALIVE_IDLE_MS);
                    } catch (IOException closedMeanwhile) {
                        return;
                    }
                }
                String requestLine;
                try {
                    requestLine = readLine(input, MAX_REQUEST_LINE_LENGTH);
                    idleKept.remove(socket);
                } catch (IOException idle) {
                    if (requests > 0) {
                        return;
                    }
                    throw idle;
                }
                if (requestLine == null || requestLine.isEmpty()) {
                    return;
                }
                answered.set(false);
                input.extend(REQUEST_DEADLINE_MS);
                deadline.cancel(false);
                deadline = connectionDeadlines.schedule(() -> closeQuietly(socket),
                        REQUEST_DEADLINE_MS, TimeUnit.MILLISECONDS);
                channel.setSoTimeout(SOCKET_TIMEOUT_MS);
                String[] parts = requestLine.split(" ", 3);
                if (parts.length < 2) {
                    writeResponse(output, 400, "text/plain", bytes("Bad Request"));
                    return;
                }
                String method = parts[0];
                // HEAD is answered as GET without the body, as monitors and link checkers expect.
                headOnly.set(method.equals("HEAD"));
                if (method.equals("HEAD")) {
                    method = "GET";
                }
                String target = parts[1];

                Map<String, String> headers = new HashMap<>();
                boolean headersWhole = false;
                boolean lengthsDiffer = false;
                for (int i = 0; i < MAX_HEADER_LINES; i++) {
                    String line = readLine(input, MAX_REQUEST_LINE_LENGTH);
                    if (line == null || line.isEmpty()) {
                        headersWhole = line != null;
                        break;
                    }
                    int colon = line.indexOf(':');
                    if (colon > 0) {
                        String name = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                        String value = line.substring(colon + 1).trim();
                        lengthsDiffer |= name.equals("content-length")
                                && headers.containsKey(name) && !headers.get(name).equals(value);
                        headers.put(name, value);
                    }
                }
                String declaredLength = headers.get("content-length");
                if (lengthsDiffer || (declaredLength != null
                        && !declaredLength.matches("[0-9]{1,10}"))) {
                    // A length that is not one plain number cannot say where this request ends, and
                    // on a kept connection the rest would be read as the next request.
                    writeResponse(output, 400, "text/plain", bytes("Bad Request: Content-Length"));
                    return;
                }

                // Credentials first, body second, always: otherwise anyone on the network could
                // have this panel allocate a full upload per worker. Every answer written before
                // the body is read closes the connection.
                String remoteHost = remoteHostOf(socket);
                // elapsedRealtime: a lockout must not be escapable by setting the clock, and must
                // not stall while the device is suspended.
                long nowMs = android.os.SystemClock.elapsedRealtime();
                long lockedForMs = authThrottle.lockedOutFor(remoteHost, nowMs);
                if (lockedForMs > 0L) {
                    // Refusing holds no worker, as sleeping would.
                    Map<String, String> extra = new HashMap<>();
                    extra.put("Retry-After", Long.toString((lockedForMs + 999L) / 1000L));
                    writeResponse(output, 429, "text/plain",
                            bytes("Too Many Requests"), extra);
                    return;
                }
                if (!isAuthorized(headers.get("authorization"))) {
                    if (authThrottle.recordFailure(remoteHost, nowMs)) {
                        KioskRuntimeState.recordAuthLockout(remoteHost);
                        // Only when a lockout begins, or anyone on the network could fill the log
                        // by guessing. Never logs the credential that was tried.
                        Log.w(TAG, "Web admin authentication failed "
                                + AuthThrottle.FAILURES_BEFORE_LOCKOUT + " times from " + remoteHost
                                + "; that address is now refused for "
                                + (authThrottle.lockedOutFor(remoteHost, nowMs) / 1000L) + "s");
                    }
                    Map<String, String> extra = new HashMap<>();
                    extra.put("WWW-Authenticate", "Basic realm=\"Muralis\"");
                    writeResponse(output, 401, "text/plain", bytes("Unauthorized"), extra);
                    return;
                }
                authThrottle.recordSuccess(remoteHost, nowMs);
                // Every state-changing route is POST, so this one check before the routing covers
                // all of them.
                if (method.equals("POST")) {
                    String refusal = crossSiteRefusal(headers);
                    if (refusal != null) {
                        Log.w(TAG, "Refused a state-changing request: " + refusal);
                        writeResponse(output, 403, "text/plain", bytes("Forbidden: " + refusal));
                        return;
                    }
                }
                String requestPath = target.split("\\?", 2)[0];
                if (method.equals("GET") && requestPath.equals("/camera/stream")) {
                    // The stream lasts as long as the viewer does; the request deadline would cut
                    // it.
                    deadline.cancel(false);
                }
                if (method.equals("GET") && requestPath.equals("/api/camera/picture")) {
                    deadline.cancel(false);
                    deadline = connectionDeadlines.schedule(() -> closeQuietly(socket),
                            CAMERA_PICTURE_DEADLINE_MS, TimeUnit.MILLISECONDS);
                }
                boolean upload = method.equals("POST") && requestPath.equals("/api/pictures");
                if (upload) {
                    uploadHeld = uploadSlot.tryAcquire();
                    if (!uploadHeld) {
                        writeResponse(output, 503, "text/plain",
                                bytes("Another upload is in progress"),
                                Collections.singletonMap("Retry-After", "5"));
                        return;
                    }
                    input.extend(UPLOAD_DEADLINE_MS);
                    deadline.cancel(false);
                    deadline = connectionDeadlines.schedule(() -> closeQuietly(socket),
                            UPLOAD_DEADLINE_MS, TimeUnit.MILLISECONDS);
                }
                if (method.equals("POST") && requestPath.equals("/adopt")) {
                    input.extend(ADOPT_DEADLINE_MS);
                    deadline.cancel(false);
                    deadline = connectionDeadlines.schedule(() -> closeQuietly(socket),
                            ADOPT_DEADLINE_MS, TimeUnit.MILLISECONDS);
                }
                if (method.equals("POST") && requestPath.equals("/integrations")) {
                    input.extend(INTEGRATION_DEADLINE_MS);
                    deadline.cancel(false);
                    deadline = connectionDeadlines.schedule(() -> closeQuietly(socket),
                            INTEGRATION_DEADLINE_MS, TimeUnit.MILLISECONDS);
                }
                if (requestPath.equals("/api/fleet/screenshot")
                        || requestPath.equals("/api/fleet/identify")
                        || requestPath.equals("/api/fleet/panel")) {
                    input.extend(FLEET_PROXY_DEADLINE_MS);
                    deadline.cancel(false);
                    deadline = connectionDeadlines.schedule(() -> closeQuietly(socket),
                            FLEET_PROXY_DEADLINE_MS, TimeUnit.MILLISECONDS);
                }
                byte[] body;
                try {
                    boolean order = method.equals("POST")
                            && requestPath.equals("/api/albums/order");
                    boolean document = method.equals("POST")
                            && (requestPath.equals("/api/automations")
                                    || requestPath.equals("/api/automations/save")
                                    || requestPath.equals("/settings-file")
                                    || requestPath.equals("/api/sensors/settings")
                                    || requestPath.equals("/api/beacons/names"));
                    boolean certificateUpload = method.equals("POST")
                            && (requestPath.equals("/api/certificate")
                                    || requestPath.equals("/mqtt-certificate")
                                    || (requestPath.equals("/") && isMultipart(headers)));
                    body = readBody(input, headers, upload ? MAX_UPLOAD_BYTES
                            : order ? MAX_ORDER_BYTES : document ? MAX_DOCUMENT_BYTES
                            : certificateUpload ? MAX_CERTIFICATE_BYTES : MAX_BODY_BYTES);
                } catch (BodyTooLargeException tooLarge) {
                    if (requestPath.equals("/") && method.equals("POST") && isMultipart(headers)) {
                        // What the browser is sending is read first: answered before that, the
                        // connection ends in a reset and the browser shows no page.
                        if (tooLarge.declared <= MAX_UPLOAD_BYTES) {
                            input.extend(UPLOAD_DEADLINE_MS);
                            deadline.cancel(false);
                            deadline = connectionDeadlines.schedule(() -> closeQuietly(socket),
                                    UPLOAD_DEADLINE_MS, TimeUnit.MILLISECONDS);
                            drain(input, tooLarge.declared);
                        }
                        writeResponse(output, 413, "text/html; charset=utf-8",
                                bytes(buildSettingsPage("Not uploaded: the files are larger than "
                                        + (MAX_CERTIFICATE_BYTES / 1024) + " KB, and a certificate "
                                        + "with the key takes a few.", "certificate")));
                        return;
                    }
                    writeResponse(output, 413, "text/plain",
                            bytes("Payload Too Large: " + tooLarge.getMessage()));
                    return;
                }


                keepOpen.set(mayKeepOpen(method, parts, headers, headersWhole, requests));
                answeredOpen.set(false);
                try {
                    route(method, target, headers, body, output, socket);
                } finally {
                    keepOpen.set(false);
                }
                // Closed too when the certificate changed since this connection's handshake, so the
                // page that announces a new one is fetched with it.
                if (!answeredOpen.get() || served != certificate) {
                    return;
                }
                answeredOpen.set(false);
            }
        } catch (IOException exception) {
            Log.w(TAG, "HTTP admin connection error", exception);
        } catch (RuntimeException | OutOfMemoryError unexpected) {
            // Keeps a bad request from killing the panel: a RuntimeException that escapes this
            // worker would take the whole process down, and a malformed query string is enough
            // (URLDecoder throws on "100%"). OutOfMemoryError too, because the upload allocates a
            // body of its own size.
            Log.w(TAG, "HTTP admin request failed", unexpected);
            try {
                // Only where nothing was answered yet: a 500 after a whole answer could be read as
                // the answer to the next request.
                if (!answered.get()) {
                    writeResponse(output != null ? output : channel.getOutputStream(), 500,
                            "text/plain", bytes("Internal Server Error"));
                }
            } catch (IOException | RuntimeException ignored) {
            }
        } finally {
            if (deadline != null) deadline.cancel(false);
            if (uploadHeld) uploadSlot.release();
            liveSockets.remove(socket);
            idleKept.remove(socket);
            keepOpen.set(false);
            answeredOpen.set(false);
            answered.set(false);
            if (tlsToRelease != null) {
                // The raw socket below is still ours: the FIN and the drain come after this.
                closeQuietly(tlsToRelease);
            }
            lingeringClose(socket);
        }
    }

    private static boolean isMultipart(Map<String, String> headers) {
        String type = headers.get("content-type");
        return type != null && type.toLowerCase(Locale.ROOT).startsWith("multipart/form-data");
    }

    /** A camera stream lasts as long as its viewer, so it is not relayed. */
    byte[] answerRelayed(String method, String target, String contentType, byte[] body) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        Map<String, String> headers = new HashMap<>();
        if (contentType != null && !contentType.isEmpty()) {
            headers.put("content-type", contentType);
        }
        keepOpen.set(false);
        try {
            if (target.split("\\?", 2)[0].equals("/camera/stream")) {
                writeResponse(out, 501, "text/plain",
                        bytes("A live camera stream is shown on the panel only, not relayed."));
            } else {
                route(method, target, headers, body, out, null);
            }
        } catch (IOException | RuntimeException failed) {
            Log.w(TAG, "A relayed request failed", failed);
            out.reset();
            try {
                writeResponse(out, 500, "text/plain", bytes("Not answered: " + failed));
            } catch (IOException impossible) {
            }
        }
        return out.toByteArray();
    }

    private static final String MANAGE_COOKIE = "muralis_manage";

    private static String managedPanel(Map<String, String> headers) {
        String cookies = headers == null ? null : headers.get("cookie");
        if (cookies == null) {
            return null;
        }
        for (String one : cookies.split(";")) {
            String[] pair = one.trim().split("=", 2);
            if (pair.length == 2 && pair[0].equals(MANAGE_COOKIE) && !pair[1].isEmpty()) {
                return urlDecodeQuietly(pair[1]);
            }
        }
        return null;
    }

    private static String urlDecodeQuietly(String text) {
        try {
            return java.net.URLDecoder.decode(text, "UTF-8");
        } catch (java.io.UnsupportedEncodingException | IllegalArgumentException bad) {
            return text;
        }
    }

    private void relayManaged(String panel, String method, String target,
            Map<String, String> headers, byte[] body, OutputStream output) throws IOException {
        java.util.Map<String, Object> member = FleetServer.memberById(context, panel);
        if (member == null || !FleetServer.proStatus(context).pro
                || FleetServer.isSelf(context, member)) {
            writeResponse(output, 303, "text/plain", bytes("back"), manageCookieGone("/fleet"));
            return;
        }
        String name = TinyJson.string(member, FleetDocument.NAME, panel);
        String[] why = new String[1];
        byte[] raw = FleetServer.relayOn(context, member, method, target,
                headers.get("content-type"), body, why);
        if (raw == null) {
            writeResponse(output, 502, "text/html; charset=utf-8", bytes(pageStart("Managing "
                    + name, null, "/fleet") + manageBar(name) + "<div class=\"card\"><p>"
                    + escapeHtml(why[0].equals("the panel did not answer") ? name + " did not"
                            + " answer. Check that the panel is on, on this network, with Muralis"
                            + " open." : "Not reached: " + why[0] + ".")
                    + "</p><div class=\"actions\"><a class=\"btn tonal\" href=\""
                    + escapeHtml(method.equals("GET") ? target : "/") + "\">Retry</a></div></div>"
                    + pageEnd()));
            return;
        }
        // Read and written again through this server, so this connection's own rules (keep-alive,
        // frames) hold.
        int split = indexOf(raw, "\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
        if (split < 0) {
            writeResponse(output, 502, "text/plain", bytes("A broken answer came back."));
            return;
        }
        String[] head = new String(raw, 0, split, StandardCharsets.ISO_8859_1).split("\r\n");
        byte[] content = java.util.Arrays.copyOfRange(raw, split + 4, raw.length);
        int status;
        try {
            status = Integer.parseInt(head[0].split(" ")[1]);
        } catch (RuntimeException unreadable) {
            writeResponse(output, 502, "text/plain", bytes("A broken answer came back."));
            return;
        }
        String type = "application/octet-stream";
        Map<String, String> extra = new HashMap<>();
        for (int line = 1; line < head.length; line++) {
            int colon = head[line].indexOf(':');
            if (colon <= 0) {
                continue;
            }
            String key = head[line].substring(0, colon).trim();
            String value = head[line].substring(colon + 1).trim();
            String lower = key.toLowerCase(Locale.ROOT);
            if (lower.equals("content-type")) {
                type = value;
            } else if (lower.equals("location") || lower.equals("retry-after")
                    || lower.equals("content-disposition") || lower.equals("cache-control")) {
                extra.put(key, value);
            } else if (lower.equals("x-frame-options") && value.equals("SAMEORIGIN")) {
                extra.put(FRAMED_BY_SELF, "1");
            }
        }
        // Inside the panel's own Manage page the title and the arrow already say it: no second bar
        // there. That page's WebView names this app.
        boolean onOwnPanel = BuildConfig.APPLICATION_ID.equals(headers.get("x-requested-with"));
        if (type.startsWith("text/html") && !onOwnPanel) {
            String page = new String(content, StandardCharsets.UTF_8);
            int tag = page.indexOf("<body");
            int open = tag < 0 ? -1 : page.indexOf('>', tag);
            if (open >= 0) {
                page = page.substring(0, open + 1) + manageBar(name) + page.substring(open + 1);
                content = page.getBytes(StandardCharsets.UTF_8);
            }
        }
        writeResponse(output, status, type, content, extra);
    }

    private static int indexOf(byte[] data, byte[] part) {
        for (int at = 0; at + part.length <= data.length; at++) {
            boolean same = true;
            for (int i = 0; i < part.length && same; i++) {
                same = data[at + i] == part[i];
            }
            if (same) {
                return at;
            }
        }
        return -1;
    }

    private static String manageBar(String name) {
        return "<div class=\"managebar\" role=\"status\"><span>Managing <b>" + escapeHtml(name)
                + "</b></span><form method=\"post\" action=\"/fleet/manage/stop\"><button"
                + " type=\"submit\" class=\"text\">Back to this panel</button></form></div>";
    }

    private Map<String, String> manageCookieGone(String to) {
        Map<String, String> extra = new HashMap<>();
        extra.put("Location", to);
        extra.put("Set-Cookie", MANAGE_COOKIE + "=; Path=/; Max-Age=0; HttpOnly; SameSite=Strict"
                + (secure() ? "; Secure" : ""));
        return extra;
    }

    private void route(
            String method, String target, Map<String, String> headers, byte[] body,
            OutputStream output, java.net.Socket socket) throws IOException {
        String path = target;
        String query = "";
        int questionMark = target.indexOf('?');
        if (questionMark >= 0) {
            path = target.substring(0, questionMark);
            query = target.substring(questionMark + 1);
        }
        if (path.equals("/fleet/manage") && method.equals("POST")) {
            String panel = parseFormBody(headers, body).getOrDefault("panel", "");
            Map<String, String> extra = new HashMap<>();
            extra.put("Location", "/");
            extra.put("Set-Cookie", MANAGE_COOKIE + "=" + urlEncode(panel)
                    + "; Path=/; HttpOnly; SameSite=Strict" + (secure() ? "; Secure" : ""));
            writeResponse(output, 303, "text/plain", bytes("managing"), extra);
            return;
        }
        if (path.equals("/fleet/manage/stop") && method.equals("POST")) {
            writeResponse(output, 303, "text/plain", bytes("back"), manageCookieGone("/fleet"));
            return;
        }
        String managed = socket == null ? null : managedPanel(headers);
        if (managed != null) {
            relayManaged(managed, method, target, headers, body, output);
            return;
        }

        if (path.equals("/") && method.equals("GET")) {
            writeResponse(output, 200, "text/html; charset=utf-8", bytes(buildSettingsPage()));
        } else if (path.equals("/") && method.equals("POST") && isMultipart(headers)) {
            handleCertificateUpload(headers, body, output, true);
        } else if (path.equals("/") && method.equals("POST")
                && "certificate".equals(parseFormBody(headers, body).get("section"))) {
            handleCertificateDelete(parseFormBody(headers, body), output, true);
        } else if (path.equals("/") && method.equals("POST")) {
            Map<String, String> form = parseFormBody(headers, body);
            String refusal = saveSettings(form);
            writeResponse(output, refusal == null ? 200 : 400, "text/html; charset=utf-8",
                    bytes(buildSettingsPage(refusal, form.getOrDefault("section", ""))));
            if (refusal == null) {
                // Through the service's own message queue: inline, this worker thread would join
                // the very executor it is running on.
                KioskService.reloadConfiguration(context);
            }
        } else if (path.equals("/api/setting") && method.equals("POST")) {
            handleSetting(parseFormBody(headers, body), output);
        } else if (path.equals("/api/certificate") && method.equals("POST")) {
            handleCertificateUpload(headers, body, output, false);
        } else if (path.equals("/mqtt-certificate") && method.equals("POST")) {
            handleMqttClientUpload(headers, body, output);
        } else if (path.equals("/api/certificate/delete") && method.equals("POST")) {
            handleCertificateDelete(parseFormBody(headers, body), output, false);
        } else if (path.equals("/sensors") && method.equals("GET")) {
            writeResponse(output, 200, "text/html; charset=utf-8",
                    bytes(buildSensorsPage(queryValue(query, "id"), false)));
        } else if (path.equals("/sensor") && method.equals("GET")) {
            writeResponse(output, 200, "text/html; charset=utf-8",
                    bytes(buildSensorPage(queryValue(query, "id"))));
        } else if (path.equals("/automations") && method.equals("GET")) {
            writeResponse(output, 200, "text/html; charset=utf-8",
                    bytes(buildAutomationsPage(null, queryValue(query, "id"), null, false)));
        } else if (path.equals("/automation") && method.equals("GET")) {
            String wanted = queryValue(query, "id");
            Automations.Rule rule = Automations.find(KioskConfig.automationsOf(context), wanted);
            if (rule == null && wanted != null && !wanted.isEmpty()) {
                writeResponse(output, 200, "text/html; charset=utf-8",
                        bytes(buildAutomationsPage("No automation is called that.")));
            } else {
                writeResponse(output, 200, "text/html; charset=utf-8",
                        bytes(buildAutomationPage(rule == null ? new Automations.Rule() : rule,
                                null)));
            }
        } else if (path.equals("/api/automations") && method.equals("GET")) {
            writeJson(output, 200, automationsDocument());
        } else if (path.equals("/api/automations") && method.equals("POST")) {
            replaceAutomations(headers, body, output);
        } else if (path.equals("/api/sensors/settings") && method.equals("GET")) {
            writeJson(output, 200, KioskConfig.sensorSettingsDocument(context));
        } else if (path.equals("/api/sensors/settings") && method.equals("POST")) {
            applySensorSettings(headers, body, output);
        } else if (path.equals("/api/beacons/names") && method.equals("GET")) {
            writeResponse(output, 200, "application/json",
                    bytes(KioskConfig.beaconNames(context).store()));
        } else if (path.equals("/api/beacons/names") && method.equals("POST")) {
            applyBeaconNames(headers, body, output);
        } else if (path.equals("/api/automations/save") && method.equals("POST")) {
            saveAutomation(parseFormBody(headers, body), output);
        } else if (path.equals("/api/automations/delete") && method.equals("POST")) {
            deleteAutomation(parseFormBody(headers, body), output);
        } else if (path.equals("/stats") && method.equals("GET")) {
            writeResponse(output, 200, "text/html; charset=utf-8", bytes(buildStatsPage()));
        } else if (path.equals("/api/camera/picture") && method.equals("GET")) {
            serveCameraPicture(queryValue(query, "name"), output);
        } else if (path.equals("/camera/snapshot.jpg") && method.equals("GET")) {
            serveSnapshot(output);
        } else if (path.equals("/camera/stream") && method.equals("GET")) {
            serveStream(output, socket);
        } else if (path.equals("/settings-file") && method.equals("GET")) {
            writeResponse(output, 200, "text/html; charset=utf-8",
                    bytes(buildSettingsFilePage(null, null)));
        } else if (path.equals("/settings-file") && method.equals("POST")) {
            handleSettingsFile(headers, body, output);
        } else if (path.equals("/api/setup-qr.svg") && method.equals("GET")) {
            String content = setupQrContent();
            String svg = content == null ? null : QrCodes.svg(content);
            if (svg == null) {
                writeResponse(output, 413, "text/plain", bytes("The settings do not fit in a QR"));
            } else {
                writeResponse(output, 200, "image/svg+xml", bytes(svg),
                        java.util.Collections.singletonMap("Cache-Control", "no-store"));
            }
        } else if (path.equals("/app-lock") && method.equals("GET")) {
            writeResponse(output, 200, "text/html; charset=utf-8", bytes(buildAppLockPage(null,
                    "1".equals(queryValue(query, "system")))));
        } else if (path.equals("/app-lock") && method.equals("POST")) {
            String refused = saveAppLock(parseFormBody(headers, body));
            if (refused == null) {
                writeResponse(output, 303, "text/plain", bytes("saved"),
                        Collections.singletonMap("Location", "/?draft=app"
                                + settingsAt("dashboard").substring(1)));
            } else {
                writeResponse(output, 400, "text/html; charset=utf-8",
                        bytes(buildAppLockPage(refused, false)));
            }
        } else if (path.equals("/alerts") && method.equals("GET")) {
            writeResponse(output, 303, "text/plain", bytes("moved"),
                    Collections.singletonMap("Location", "/fleet?tab=alerts"));
        } else if (path.equals("/alerts") && method.equals("POST")) {
            Map<String, String> form = parseFormBody(headers, body);
            String refused = saveShared(form, "alerts");
            FleetView alerts = FleetView.of(Collections.singletonMap("tab", "alerts"));
            alerts.scope = form.getOrDefault("scope", FleetDocument.EVERYONE);
            if (refused == null) {
                writeResponse(output, 303, "text/plain", bytes("saved"),
                        Collections.singletonMap("Location", alerts.address()));
            } else {
                writeResponse(output, 400, "text/html; charset=utf-8",
                        bytes(buildFleetPage(refused, alerts)));
            }
        } else if (path.equals("/alerts/test") && method.equals("POST")) {
            Map<String, String> form = parseFormBody(headers, body);
            FleetView alerts = FleetView.of(Collections.singletonMap("tab", "alerts"));
            alerts.scope = form.getOrDefault("scope", FleetDocument.EVERYONE);
            java.util.Map<String, Object> values = FleetDocument.sectionValues(
                    KioskConfig.fleetDocumentOf(context), alerts.scope, "alerts");
            String result = !FleetServer.proStatus(context).pro
                    ? "Not sent: the All panels page is Muralis Pro. " + FleetServer.proLine(context)
                    : values == null ? "Not sent: the alerts are not shared here."
                    : KioskService.testAlert(context, values);
            writeResponse(output, 200, "text/html; charset=utf-8",
                    bytes(buildFleetPage(result, alerts)));
        } else if (path.equals("/fleet/shared") && method.equals("POST")) {
            Map<String, String> form = parseFormBody(headers, body);
            String section = form.getOrDefault("section", "");
            String refused = java.util.Arrays.asList(FleetDocument.SECTIONS).contains(section)
                    && !section.equals("integrations") ? saveShared(form, section)
                    : "Not saved: no such shared section.";
            FleetView shared = FleetView.of(Collections.singletonMap("tab",
                    section.equals("alerts") ? "alerts" : "shared"));
            shared.scope = form.getOrDefault("scope", FleetDocument.EVERYONE);
            shared.section = section;
            if (refused == null) {
                writeResponse(output, 303, "text/plain", bytes("saved"),
                        Collections.singletonMap("Location", shared.address()));
            } else {
                shared.posted = form;
                writeResponse(output, 400, "text/html; charset=utf-8",
                        bytes(buildFleetPage(refused, shared)));
            }
        } else if (path.equals("/page-options") && method.equals("GET")) {
            writeResponse(output, 200, "text/html; charset=utf-8",
                    bytes(buildPageOptionsPage(null, null)));
        } else if (path.equals("/page-options") && method.equals("POST")) {
            Map<String, String> form = parseFormBody(headers, body);
            String refusal = saveSettings(form);
            String section = form.getOrDefault("section", "");
            writeResponse(output, refusal == null ? 200 : 400, "text/html; charset=utf-8",
                    bytes(buildPageOptionsPage(refusal, section)));
            if (refusal == null) {
                KioskService.reloadConfiguration(context);
            }
        } else if (path.equals("/camera-groups") && method.equals("POST")) {
            Map<String, String> form = parseFormBody(headers, body);
            String notice = saveCameraGroup(form);
            writeResponse(output, notice == null || !notice.startsWith("Not ") ? 200 : 400,
                    "text/html; charset=utf-8", bytes(buildCamerasPage(notice,
                            savedItem("g:", form, notice), false)));
        } else if (path.equals("/camera-view") && method.equals("GET")) {
            writeResponse(output, 200, "text/html; charset=utf-8", bytes(buildCameraViewPage(null)));
        } else if (path.equals("/camera-view") && method.equals("POST")) {
            Map<String, String> form = parseFormBody(headers, body);
            String refused = kioskService.setDashboardCameras(
                    form.getOrDefault("dashboard_cameras", ""));
            if (refused == null && form.containsKey("camera_layout")) {
                KioskConfig.edit(context).cameraLayout(form.get("camera_layout"),
                        form.getOrDefault("camera_big", ""),
                        isTrue(form.getOrDefault("camera_names", "0"))).apply();
                KioskService.publishTelemetrySoon(context);
                KioskService.cameraViewMayHaveChanged(context);
            }
            writeResponse(output, refused == null ? 200 : 400, "text/html; charset=utf-8",
                    bytes(buildCameraViewPage(refused == null ? "Saved." : "Not saved: " + refused
                            + ".")));
        } else if (path.equals("/integrations") && method.equals("GET")) {
            writeResponse(output, 200, "text/html; charset=utf-8",
                    bytes(buildIntegrationsPage(null, queryValue(query, "id"), false, null)));
        } else if (path.equals("/integration") && method.equals("GET")) {
            writeResponse(output, 200, "text/html; charset=utf-8",
                    bytes(buildIntegrationsPage(null, queryValue(query, "id"), true, null)));
        } else if (path.equals("/integrations") && method.equals("POST")) {
            postIntegration(parseFormBody(headers, body), output);
        } else if (path.equals("/cameras") && method.equals("GET")) {
            writeResponse(output, 200, "text/html; charset=utf-8",
                    bytes(buildCamerasPage(null, queryValue(query, "id"), false)));
        } else if (path.equals("/camera") && method.equals("GET")) {
            String item = queryValue(query, "id");
            writeResponse(output, 200, "text/html; charset=utf-8",
                    bytes(buildCamerasPage(null, item == null ? "c:" : item, true)));
        } else if (path.equals("/adopt") && method.equals("POST")) {
            adoptByCode(parseFormBody(headers, body), output);
        } else if (path.equals("/cameras") && method.equals("POST")) {
            Map<String, String> form = parseFormBody(headers, body);
            String notice = saveCamera(form);
            writeResponse(output, notice == null || !notice.startsWith("Not ") ? 200 : 400,
                    "text/html; charset=utf-8", bytes(buildCamerasPage(notice,
                            savedItem("c:", form, notice), false)));
        } else if (path.equals("/fleet") && method.equals("GET")) {
            writeResponse(output, 200, "text/html; charset=utf-8",
                    bytes(buildFleetPage(fleetNotice(parseQuery(query)),
                            FleetView.of(parseQuery(query)))));
        } else if (path.equals("/fleet") && method.equals("POST")) {
            Map<String, String> form = parseFormBody(headers, body);
            String refused = saveFleetPage(form);
            // It goes into the Location header, so a Fleet page address and nothing else.
            String back = form.getOrDefault("return", "/fleet");
            if (!back.matches("/fleet([?][A-Za-z0-9/?&=%._-]*)?")) {
                back = "/fleet";
            }
            if (refused == null) {
                writeResponse(output, 303, "text/plain", bytes("done"),
                        Collections.singletonMap("Location", back));
            } else {
                int question = back.indexOf('?');
                writeResponse(output, 400, "text/html; charset=utf-8", bytes(buildFleetPage(
                        refused, FleetView.of(question < 0 ? Collections.emptyMap()
                                : parseQuery(back.substring(question + 1))))));
            }
        } else if (path.equals("/gallery") && method.equals("GET")) {
            writeResponse(output, 200, "text/html; charset=utf-8",
                    bytes(buildGalleryPage(queryValue(query, "said"), queryValue(query, "tab"),
                            browseTarget(query),
                            PictureBrowser.pageSize(queryValue(query, "n")))));
        } else if (path.equals("/picture") && method.equals("GET")) {
            writeResponse(output, 200, "text/html; charset=utf-8",
                    bytes(buildPicturePage(queryValue(query, "uri"),
                            queryValue(query, "said"))));
        } else if (path.equals("/api/pictures/large") && method.equals("GET")) {
            android.graphics.Bitmap large = PictureLibrary.get(context)
                    .preview(queryValue(query, "uri"), 1280);
            if (large == null) {
                writeResponse(output, 404, "text/plain", bytes("No such picture"));
            } else {
                java.io.ByteArrayOutputStream jpeg = new java.io.ByteArrayOutputStream();
                large.compress(android.graphics.Bitmap.CompressFormat.JPEG, 85, jpeg);
                large.recycle();
                writeResponse(output, 200, "image/jpeg", jpeg.toByteArray(),
                        Collections.singletonMap("Cache-Control", "private, max-age=600"));
            }
        } else if ((path.equals("/api/gallery/add") || path.equals("/api/gallery/delete"))
                && method.equals("POST")) {
            Map<String, String> form = parseFormBody(headers, body);
            answerGallerySelection(path.endsWith("/add"), form, query, output);
        } else if (path.equals("/ambient") && method.equals("GET")) {
            writeResponse(output, 200, "text/html; charset=utf-8",
                    bytes(buildScreensaverPage(null, browseTarget(query))));
        } else if (path.equals("/album") && method.equals("GET")) {
            writeResponse(output, 200, "text/html; charset=utf-8",
                    bytes(buildPlaylistPage(null, queryValue(query, "id"), browseTarget(query),
                            PictureBrowser.pageSize(queryValue(query, "n")))));
        } else if (path.equals("/api/albums/table") && method.equals("GET")) {
            writeResponse(output, 200, "text/html; charset=utf-8",
                    bytes(playlistTable(PictureLibrary.get(context).playlists().load())));
        } else if (path.equals("/api/albums/items") && method.equals("GET")) {
            PictureLibrary itemLibrary = PictureLibrary.get(context);
            PlaylistDocument.Playlist edited = itemLibrary.playlists().load()
                    .byId(queryValue(query, "album"));
            writeResponse(output, 200, "text/html; charset=utf-8",
                    bytes(edited == null ? "<p class=\"hint bad\">That album is gone.</p>"
                            : playlistItems(edited, itemLibrary)));
        } else if (path.equals("/api/pictures/folders") && method.equals("GET")) {
            writeResponse(output, 200, "text/html; charset=utf-8",
                    bytes(folderList(browseLocation(browseTarget(query)),
                            queryValue(query, "album"),
                            PictureBrowser.pageSize(queryValue(query, "n")))));
        } else if (path.equals("/api/pictures/content") && method.equals("GET")) {
            writeResponse(output, 200, "text/html; charset=utf-8",
                    bytes(folderContent(browseTarget(query), queryValue(query, "album"),
                            PictureBrowser.pageSize(queryValue(query, "n")))));
        } else if (path.equals("/api/pictures/thumb") && method.equals("GET")) {
            serveThumbnail(queryValue(query, "uri"), output);
        } else if (path.equals("/api/pictures/view") && method.equals("POST")) {
            Map<String, String> form = parseFormBody(headers, body);
            KioskConfig.edit(context).pictureView(form.get("view")).apply();
            answerPictureChange(query, form, "", true, output);
        } else if (path.equals("/api/pictures") && method.equals("POST")) {
            handlePictureUpload(headers, body, query, output);
        } else if (path.equals("/api/pictures/delete") && method.equals("POST")) {
            Map<String, String> form = parseFormBody(headers, body);
            String refusal = PictureLibrary.get(context).deleteLocal(form.get("uri"));
            KioskService.publishTelemetrySoon(context);
            answerPictureChange(query, form, refusal == null ? "Picture deleted."
                    : refused("Not deleted", refusal), refusal == null, output);
        } else if (path.equals("/api/pictures/caption") && method.equals("POST")) {
            Map<String, String> form = parseFormBody(headers, body);
            String refusal = PictureLibrary.get(context)
                    .setCaption(form.get("name"), form.getOrDefault("caption", ""));
            answerPictureChange(query, form, refusal == null ? "Name saved."
                    : refused("Not saved", refusal), refusal == null, output);
        } else if (path.equals("/api/pictures/credit") && method.equals("POST")) {
            Map<String, String> form = parseFormBody(headers, body);
            Boolean shown = KioskCommandDispatcher.parseEnabledFlag(form.get("shown"));
            String refusal = shown == null ? "Supply shown as true or false"
                    : PictureLibrary.get(context).setCreditHidden(form.get("name"), !shown);
            answerPictureChange(query, form, refusal == null ? ""
                    : refused("Not changed", refusal), refusal == null, output);
        } else if (path.equals("/api/pictures/select") && method.equals("POST")) {
            Map<String, String> form = parseFormBody(headers, body);
            Boolean selected = KioskCommandDispatcher.parseEnabledFlag(form.get("selected"));
            String refusal = selected == null ? "Supply a boolean selection"
                    : PictureLibrary.get(context).selectPicture(
                            form.get("album"), form.get("uri"), selected);
            answerPictureChange(query, form, refusal == null ? "Album updated."
                    : refused("Not changed", refusal), refusal == null, output);
        } else if (path.startsWith("/api/albums") && method.equals("POST")) {
            handlePlaylistChange(path, query, parseFormBody(headers, body), output);
        } else if (path.equals("/api/albums") && method.equals("GET")) {
            writeResponse(output, 200, "application/json; charset=utf-8",
                    bytes(playlistsJson()));
        } else if (path.equals("/api/command") && method.equals("POST")) {
            handleCommand(method, query, headers, body, output);
        } else if (path.equals("/api/command") && method.equals("GET")) {
            // Commands are POST only: a browser attaches Basic credentials to an image address on
            // any page, so a GET would let another site run a command.
            writeResponse(output, 405, "application/json", bytes(
                    "{\"status\":\"rejected\",\"detail\":\"use POST; GET cannot change state\"}"),
                    java.util.Collections.singletonMap("Allow", "POST"));
        } else if (path.equals("/api/fleet/code") && method.equals("POST")) {
            FleetServer.openJoinCode(context);
            writeResponse(output, 200, "application/json",
                    bytes(FleetServer.joinState(context).toString()));
        } else if (path.equals("/api/fleet/code/close") && method.equals("POST")) {
            FleetJoin.shared.close();
            writeResponse(output, 200, "application/json",
                    bytes(FleetServer.joinState(context).toString()));
        } else if (path.equals("/api/fleet/invite") && method.equals("GET")) {
            writeResponse(output, 200, "application/json",
                    bytes(FleetServer.inviteState(context).toString()));
        } else if (path.equals("/api/fleet/invite") && method.equals("POST")) {
            FleetInvite.shared.cancel();
            String refusal = FleetServer.openInvite(context);
            if (refusal != null) {
                writeResponse(output, 409, "application/json", bytes(rejectedJson(
                        "Not invited: " + refusal + ".")));
            } else {
                writeResponse(output, 200, "application/json",
                        bytes(FleetServer.inviteState(context).toString()));
            }
        } else if (path.equals("/api/fleet/invite/cancel") && method.equals("POST")) {
            FleetInvite.shared.cancel();
            writeResponse(output, 200, "application/json",
                    bytes(FleetServer.inviteState(context).toString()));
        } else if (path.equals("/api/fleet/invite.svg") && method.equals("GET")) {
            String content = FleetServer.inviteQrContent(context);
            String svg = content == null ? null : QrCodes.svg(content, true);
            if (svg == null) {
                writeResponse(output, 404, "text/plain", bytes("No invitation is open"));
            } else {
                writeResponse(output, 200, "image/svg+xml", bytes(svg),
                        java.util.Collections.singletonMap("Cache-Control", "no-store"));
            }
        } else if (path.equals("/api/fleet/code.svg") && method.equals("GET")) {
            String content = FleetServer.joinQrContent(context);
            String svg = content == null ? null : QrCodes.svg(content, true);
            if (svg == null) {
                writeResponse(output, 404, "text/plain", bytes("No join code is open"));
            } else {
                writeResponse(output, 200, "image/svg+xml", bytes(svg),
                        java.util.Collections.singletonMap("Cache-Control", "no-store"));
            }
        } else if (path.equals("/api/fleet/leave") && method.equals("POST")) {
            FleetServer.leaveFleet(context, "from the web admin", true);
            writeResponse(output, 200, "application/json",
                    bytes(FleetServer.joinState(context).toString()));
        } else if (path.startsWith("/api/fleet/") && !FleetServer.proStatus(context).pro
                && (path.equals("/api/fleet/screenshot") || path.equals("/api/fleet/identify")
                        || path.equals("/api/fleet/speaker") || path.equals("/api/fleet/panel")
                        || path.equals("/api/fleet/settings"))) {
            writeResponse(output, 403, "application/json", bytes(rejectedJson(
                    "the All panels page is Muralis Pro. " + FleetServer.proLine(context))));
        } else if (path.equals("/api/fleet/screenshot") && method.equals("GET")) {
            serveFleetScreenshot(queryValue(query, "panel"), output);
        } else if (path.equals("/api/fleet/speaker") && method.equals("GET")) {
            writeResponse(output, 200, "application/json",
                    bytes(FleetSpeakers.states(context, queryValue(query, "panel").isEmpty() ? null
                            : queryValue(query, "panel")).toString()));
        } else if (path.equals("/api/fleet/speaker") && method.equals("POST")) {
            Map<String, String> form = new java.util.HashMap<>(parseQuery(query));
            form.putAll(parseFormBody(headers, body));
            org.json.JSONObject done = FleetSpeakers.act(context, form.getOrDefault("target", ""),
                    form.getOrDefault("action", ""), form.get("value"));
            writeResponse(output, done.has("error") ? 400 : 200, "application/json",
                    bytes(done.toString()));
        } else if (path.equals("/api/fleet/panel") && method.equals("POST")) {
            Map<String, String> form = new java.util.HashMap<>(parseQuery(query));
            form.putAll(parseFormBody(headers, body));
            java.util.Map<String, Object> member = FleetServer.memberById(context,
                    form.getOrDefault("panel", ""));
            String action = form.getOrDefault("action", "");
            String problem = member == null ? "no such panel is in this fleet"
                    : !FleetServer.isPanelAction(action) ? FleetServer.PANEL_ACTION_RULE
                    : FleetServer.panelActionOn(context, member, action);
            writeResponse(output, problem == null ? 200 : 409, "application/json",
                    bytes(problem == null ? "{\"status\":\"accepted\",\"detail\":\"\"}"
                            : rejectedJson(problem)));
        } else if (path.equals("/api/fleet/settings") && method.equals("GET")) {
            java.util.Map<String, Object> member = FleetServer.memberById(context,
                    queryValue(query, "panel"));
            org.json.JSONObject answer = member == null ? null
                    : FleetServer.settingsOf(context, member);
            String refusal = answer == null ? (member == null ? "no such panel is in this fleet"
                    : "the panel did not answer") : answer.optString("error", null);
            writeResponse(output, refusal != null ? 409 : 200, "application/json",
                    bytes(refusal != null ? rejectedJson(refusal)
                            : namedSettings(answer).toString()));
        } else if (path.equals("/api/fleet/identify") && method.equals("POST")) {
            Map<String, String> form = new java.util.HashMap<>(parseQuery(query));
            form.putAll(parseFormBody(headers, body));
            serveFleetIdentify(form.getOrDefault("panel", ""), output);
        } else if (path.equals("/api/stats") && method.equals("GET")) {
            JSONObject stats = kioskService.statsJson();
            try {
                stats.put("summaries", new JSONObject(sectionSummaries(KioskConfig.load(context))));
            } catch (JSONException impossible) {
                throw new IllegalStateException(impossible);
            }
            writeResponse(output, 200, "application/json", bytes(stats.toString()));
        } else if (path.equals("/api/log") && method.equals("GET")) {
            writeResponse(output, 200, "text/plain; charset=utf-8", bytes(AppLog.text(
                    AppLog.matching(AppLog.tail(AppLog.LINES,
                            AppLog.levelOf(queryValue(query, "level")),
                            KioskCommandDispatcher.parseEnabledFlag(queryValue(query, "own"))
                                    == Boolean.TRUE), queryValue(query, "q")))));
        } else if (path.equals("/api/screenshot") && method.equals("GET")) {
            serveScreenshot(output);
        } else if (path.equals("/api/diagnostics") && method.equals("GET")) {
            Map<String, String> extra = new HashMap<>();
            extra.put("Content-Disposition",
                    "attachment; filename=\"" + kioskService.diagnosticsFileName() + "\"");
            extra.put("Cache-Control", "no-store");
            writeResponse(output, 200, "text/plain; charset=utf-8",
                    bytes(kioskService.diagnosticsText()), extra);
        } else if (path.equals("/api/check") && method.equals("POST")) {
            // POST although it changes nothing here: it makes the panel connect to a caller-chosen
            // address, and as a GET any page could use it to scan the network. POST puts it behind
            // crossSiteRefusal.
            writeResponse(output, 200, "application/json",
                    bytes(checkValue(checkParams(query, headers, body))));
        } else if (path.equals("/privacy") && method.equals("GET")) {
            writeResponse(output, 200, "text/html; charset=utf-8", bytes(renderLegalPage(
                    context.getString(R.string.privacy_policy_title), R.raw.privacy)));
        } else if (path.equals("/about") && method.equals("GET")) {
            writeResponse(output, 200, "text/html; charset=utf-8", bytes(renderAboutPage()));
        } else if (path.equals("/terms") && method.equals("GET")) {
            writeResponse(output, 200, "text/html; charset=utf-8", bytes(renderLegalPage(
                    context.getString(R.string.terms_title), R.raw.terms)));
        } else {
            writeResponse(output, 404, "text/plain", bytes("Not Found"));
        }
    }

    private static String crossSiteRefusal(Map<String, String> headers) {
        return RequestOrigin.crossSiteRefusal(
                headers.get("sec-fetch-site"),
                headers.get("origin"),
                headers.getOrDefault("host", ""));
    }

    private void handleCommand(
            String method, String query, Map<String, String> headers, byte[] body,
            OutputStream output) throws IOException {
        String command;
        int percent = -1;
        String url = null;
        Boolean enabled = null;
        String value = null;
        String beacon = null;
        Map<String, String> extra = new java.util.HashMap<>();

        String contentType = headers.getOrDefault("content-type", "");
        if (method.equals("POST") && contentType.contains("application/json") && body.length > 0) {
            try {
                JSONObject envelope = new JSONObject(new String(body, StandardCharsets.UTF_8));
                command = envelope.optString("command", "");
                JSONObject args = envelope.optJSONObject("args");
                if (args != null) {
                    java.util.Iterator<String> names = args.keys();
                    while (names.hasNext()) {
                        String name = names.next();
                        if (!args.isNull(name)) {
                            extra.put(name, String.valueOf(args.opt(name)));
                        }
                    }
                    percent = args.optInt("percent", -1);
                    url = args.has("url") ? args.optString("url", null) : null;
                    value = args.has("value") ? args.optString("value", null) : null;
                    // isNull covers a missing key and a JSON null, which optString would turn into
                    // the beacon id "null".
                    beacon = args.isNull("beacon") ? null : args.optString("beacon", null);
                    if (args.has("enabled")) {
                        // The shared parser: optBoolean would read the number 1 as false.
                        enabled = KioskCommandDispatcher.parseEnabledFlag(args.opt("enabled"));
                        if (enabled == null) {
                            writeResponse(output, 400, "application/json", bytes(
                                    "{\"status\":\"rejected\","
                                    + "\"detail\":\"enabled must be true or false\"}"));
                            return;
                        }
                    }
                }
            } catch (JSONException malformed) {
                writeResponse(output, 400, "application/json",
                        bytes("{\"status\":\"rejected\",\"detail\":\"malformed json\"}"));
                return;
            }
        } else {
            Map<String, String> params = new java.util.HashMap<>(parseQuery(query));
            String formType = headers.getOrDefault("content-type", "");
            if (formType.contains("application/x-www-form-urlencoded") && body.length > 0) {
                params.putAll(parseFormBody(headers, body));
            }
            command = params.getOrDefault("cmnd", "");
            extra.putAll(params);
            if (params.containsKey("percent")) {
                try {
                    percent = Integer.parseInt(params.get("percent"));
                } catch (NumberFormatException ignored) {
                    percent = -1;
                }
            }
            url = params.get("url");
            if (url == null && "dashboard.open_once".equals(command)) {
                url = params.get("dashboard_url");
            }
            value = params.get("value");
            beacon = params.get("beacon");
            if (params.containsKey("enabled")) {
                enabled = KioskCommandDispatcher.parseEnabledFlag(params.get("enabled"));
                if (enabled == null) {
                    writeResponse(output, 400, "application/json", bytes(
                            "{\"status\":\"rejected\","
                            + "\"detail\":\"enabled must be true or false\"}"));
                    return;
                }
            }
        }

        if (command.isEmpty()) {
            writeResponse(output, 400, "application/json",
                    bytes("{\"status\":\"rejected\",\"detail\":\"missing command: send JSON"
                            + " {\\\"command\\\": ..., \\\"args\\\": {...}} or a form field cmnd\"}"));
            return;
        }

        KioskCommandDispatcher.Result result = kioskService.dispatch(
                command, new KioskCommandDispatcher.CommandArgs(percent, url, enabled, value,
                        beacon, extra));
        JSONObject response = new JSONObject();
        try {
            response.put("status", result.status);
            response.put("detail", result.detail);
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
        writeResponse(output, 200, "application/json", bytes(response.toString()));
    }

    private void handleSetting(Map<String, String> form, OutputStream output) throws IOException {
        String section = form.getOrDefault("section", "");
        if (!section.equals("behaviour")) {
            writeResponse(output, 400, "application/json",
                    bytes("{\"status\":\"rejected\",\"detail\":\"section must be behaviour,"
                            + " the instantly applied settings\"}"));
            return;
        }
        String refusal = saveSettings(form);
        if (refusal == null) {
            // These controls bypass the dispatcher, so without this the smart home would not hear
            // of the change until the next telemetry tick.
            KioskService.publishTelemetrySoon(context);
        }
        JSONObject response = new JSONObject();
        try {
            response.put("status", refusal == null ? "accepted" : "rejected");
            response.put("detail", refusal == null ? "saved" : refusal);
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
        writeResponse(output, refusal == null ? 200 : 400, "application/json",
                bytes(response.toString()));
    }

    private String saveSettings(Map<String, String> form) {
        KioskConfig fresh = KioskConfig.load(context);
        String section = form.getOrDefault("section", "main");

        // Applying everything from every post would read a partial form as "all checkboxes
        // unchecked".
        switch (section) {
            case "sequences":
                return saveEscapeSequences(form, fresh);
            case "dashboard": {
                String stale = staleFormRefusal(form, fresh.dashboardUrl);
                if (stale != null) {
                    return stale;
                }
                String storedShows = KioskConfig.dashboardShowsOf(context);
                if (form.containsKey("shows_baseline")
                        && !storedShows.equals(form.get("shows_baseline"))) {
                    return "Not saved: the dashboard was changed elsewhere while this page was"
                            + " open. The dashboard now shows " + wordOf(storedShows) + ".";
                }
                String shows = form.getOrDefault("dashboard_shows", storedShows);
                String url = form.getOrDefault("dashboard_url", fresh.dashboardUrl).trim();
                if (!KioskCommandDispatcher.DASHBOARD_PAGE.equals(shows)
                        && url.equals(fresh.dashboardUrl)) {
                    return saveDashboardShows(shows);
                }
                // The dispatcher's rules, or this box would store what dashboard.url refuses with a
                // reason.
                String urlProblem = KioskCommandDispatcher.validateDashboardUrl(url);
                if (urlProblem != null) {
                    return "Not saved: " + urlProblem + ".";
                }
                KioskConfig.edit(context)
                        .dashboardUrl(url)
                        .apply();
                if (!url.equals(fresh.dashboardUrl)) {
                    kioskService.setDashboardUrl(url);
                }
                return saveDashboardShows(shows);
            }
            case "certificates": {
                String host = form.getOrDefault("host", "");
                if (!CertificatePins.isHost(host)) {
                    return "Not done: no such host.";
                }
                if ("trust".equals(form.get("action"))) {
                    String refused = KioskService.trustCertificate(context, host,
                            form.getOrDefault("sha256", ""));
                    return refused == null ? null : "Not trusted: " + refused + ".";
                }
                if ("forget".equals(form.get("action"))) {
                    KioskService.forgetCertificate(context, host);
                    return null;
                }
                return "Not done: nothing to do.";
            }
            case "browser": {
                String stale = staleFormRefusal(form, browserBaseline(KioskConfig.browserOf(context)));
                if (stale != null) {
                    return stale;
                }
                String agent = form.getOrDefault("browser_user_agent", "");
                String problem = BrowserOptions.checkUserAgent(agent);
                Integer text = BrowserOptions.parseTextSize(form.get("browser_text_size"));
                Integer zoom = BrowserOptions.parsePageZoom(form.get("browser_page_zoom"));
                Integer back = BrowserOptions.parseBackAfter(form.get("browser_back_after"));
                String user = form.getOrDefault("browser_user", "").trim();
                if (problem == null && text == null) {
                    problem = BrowserOptions.TEXT_SIZE_RULE;
                }
                if (problem == null && zoom == null) {
                    problem = BrowserOptions.ZOOM_RULE;
                }
                if (problem == null && back == null) {
                    problem = BrowserOptions.BACK_AFTER_RULE;
                }
                if (problem == null) {
                    problem = BrowserOptions.checkSignInUser(user);
                }
                if (problem == null && isTrue(form.getOrDefault("browser_dark", "0"))
                        && !BrowserOptions.darkLookPossible(android.os.Build.VERSION.SDK_INT)) {
                    problem = BrowserOptions.DARK_RULE;
                }
                boolean camera = isTrue(form.getOrDefault("browser_page_camera", "0"));
                boolean microphone = isTrue(form.getOrDefault("browser_page_microphone", "0"));
                if (problem == null && ((camera && context.checkSelfPermission(
                        android.Manifest.permission.CAMERA)
                        != android.content.pm.PackageManager.PERMISSION_GRANTED)
                        || (microphone && context.checkSelfPermission(
                                android.Manifest.permission.RECORD_AUDIO)
                                != android.content.pm.PackageManager.PERMISSION_GRANTED))) {
                    problem = BrowserOptions.PERMISSION_RULE;
                }
                if (problem != null) {
                    return "Not saved: " + problem + ".";
                }
                KioskConfig.Editor editor = KioskConfig.edit(context)
                        .browserUserAgent(agent)
                        .browserTextSize(text)
                        .browserPageZoom(zoom)
                        .browserBackAfter(back)
                        .browserDark(isTrue(form.getOrDefault("browser_dark", "0")))
                        .browserPageCamera(camera)
                        .browserPageMicrophone(microphone)
                        .browserUser(user);
                String password = form.getOrDefault("browser_password", "");
                if (!password.isEmpty() && !user.isEmpty()) {
                    editor.browserPassword(password);
                }
                editor.apply();
                kioskService.browserOptionsSaved();
                return null;
            }
            case "panel": {
                String stale = staleFormRefusal(form, fresh.deviceId);
                if (stale != null) {
                    return stale;
                }
                String deviceId = form.getOrDefault("device_id", fresh.deviceId).trim();
                String idProblem = FleetServer.nameProblem(context, deviceId);
                if (idProblem != null) {
                    return "Not saved: " + idProblem.replace("device id", "the name") + ".";
                }
                KioskConfig.edit(context).deviceId(deviceId).apply();
                return null;
            }
            case "mqtt": {
                String action = form.get("mqtt_action");
                if (action != null) {
                    return saveMqttTrust(action, form, fresh);
                }
                String stale = staleFormRefusal(form, mqttBaseline(fresh));
                if (stale != null) {
                    return stale;
                }
                Integer brokerPort = parsePort(form.get("mqtt_port"), fresh.mqttPort);
                if (brokerPort == null) {
                    return "Not saved: the broker port must be between 1 and 65535.";
                }
                KioskConfig.Editor editor = KioskConfig.edit(context)
                        .mqttHost(form.getOrDefault("mqtt_host", fresh.mqttHost))
                        .mqttPort(brokerPort)
                        .mqttUsername(form.getOrDefault("mqtt_username", fresh.mqttUsername))
                        .mqttTls(isTrue(form.getOrDefault("mqtt_tls", "0")));
                String mqttPassword = form.get("mqtt_password");
                if (mqttPassword != null && !mqttPassword.isEmpty()) {
                    editor.mqttPassword(mqttPassword);
                }
                editor.apply();
                return null;
            }
            case "speaker": {
                String refused = KioskService.saveNetworkSpeakerPort(context,
                        form.get("network_speaker_port"));
                return refused == null ? null : "Not saved: " + refused + ".";
            }
            case "esphome": {
                if ("pair_again".equals(form.get("esphome_action"))) {
                    EspHomeServer.pairAgain(context);
                    return null;
                }
                String refused = KioskService.saveEspHomePort(context, form.get("esphome_port"));
                return refused == null ? null : "Not saved: " + refused + ".";
            }
            case "webadmin": {
                String stale = staleFormRefusal(form, Integer.toString(fresh.httpPort));
                if (stale != null) {
                    return stale;
                }
                // Refused, never clamped or stored: ServerSocket.bind throws
                // IllegalArgumentException for a port outside 1 to 65535, which start() does not
                // catch, and the panel would crash at every start.
                Integer adminPort = parsePortDigits(form.get("http_port"), fresh.httpPort);
                if (adminPort == null) {
                    return "Not saved: the web admin port must be a number.";
                }
                // At least 1024, see validateAdminPort. A port another service holds is refused
                // too; the one it already serves on is not a conflict, the holder is us.
                String portProblem = KioskCommandDispatcher.validateAdminPort(adminPort,
                        fresh.httpPort, fresh.fleetPort);
                if (portProblem != null) {
                    return "Not saved: " + portProblem + ".";
                }
                if (adminPort != fresh.httpPort && !SettingProbe.portFree(adminPort)) {
                    return "Not saved: port " + adminPort
                            + " is already in use by another service on this device.";
                }
                KioskConfig.Editor editor = KioskConfig.edit(context).httpPort(adminPort);
                String adminPassword = form.get("http_admin_password");
                if (adminPassword != null && !adminPassword.isEmpty()) {
                    if (adminPassword.length() < MIN_ADMIN_PASSWORD_LENGTH) {
                        return "Not saved: the password must be at least "
                                + MIN_ADMIN_PASSWORD_LENGTH + " characters. A shorter one would "
                                + "switch this page off, and only the panel itself could switch the page "
                                + "back on.";
                    }
                    editor.httpAdminPassword(adminPassword);
                }
                editor.apply();
                return null;
            }
            case "fleet": {
                String stale = staleFormRefusal(form, Integer.toString(fresh.fleetPort));
                if (stale != null) {
                    return stale;
                }
                Integer memberPort = parsePortDigits(form.get("fleet_port"), fresh.fleetPort);
                if (memberPort == null) {
                    return "Not saved: the member port must be a number.";
                }
                String portProblem = KioskCommandDispatcher.validateMemberPort(memberPort,
                        fresh.fleetPort, fresh.httpPort);
                if (portProblem != null) {
                    return "Not saved: " + portProblem + ".";
                }
                if (memberPort != fresh.fleetPort && !SettingProbe.portFree(memberPort)) {
                    return "Not saved: port " + memberPort
                            + " is already in use by another service on this device.";
                }
                KioskConfig.edit(context).fleetPort(memberPort).apply();
                return null;
            }
            case "behaviour":
                // These controls post one at a time, so an absent key is not being set, and there
                // is no stale-form guard. A request with several keys gets the earlier ones applied
                // and the first refusal reported. Ambient keys are the exception, checked as a set
                // before any is stored.
                for (Map.Entry<String, String> entry : form.entrySet()) {
                    if (isSwitchKey(entry.getKey())
                            && KioskCommandDispatcher.parseEnabledFlag(entry.getValue()) == null) {
                        return "Not saved: " + entry.getKey() + " must be 1 or 0 (true or false,"
                                + " on or off).";
                    }
                }
                for (String key : form.keySet()) {
                    if (!isBehaviourKey(key)) {
                        return "Not saved: no setting is called " + key + ".";
                    }
                }
                for (String key : form.keySet()) {
                    if (key.startsWith("sensor_") && !key.startsWith("sensor_option_")
                            && Sensors.byId(key.substring("sensor_".length())) == null) {
                        return "no sensor is called " + key.substring("sensor_".length());
                    }
                }
                for (Sensors.Def def : Sensors.ALL) {
                    String key = "sensor_" + def.id;
                    if (form.containsKey(key)) {
                        String problem = kioskService.setSensorEnabled(def.id, isTrue(form.get(key)));
                        if (problem != null) {
                            return problem;
                        }
                    }
                }
                for (Map.Entry<String, String> entry : form.entrySet()) {
                    if (entry.getKey().startsWith("sensor_option_")) {
                        String problem = saveSensorOption(
                                entry.getKey().substring("sensor_option_".length()),
                                entry.getValue());
                        if (problem != null) {
                            return problem;
                        }
                    } else if (entry.getKey().equals("ambient_album")) {
                        String problem = kioskService.setScreensaverPlaylist(entry.getValue());
                        if (problem != null) {
                            return "Not changed: " + problem + ".";
                        }
                    } else if (entry.getKey().startsWith("integration_")) {
                        String problem = IntegrationSettings.setEnabled(context,
                                entry.getKey().substring("integration_".length()),
                                isTrue(entry.getValue()));
                        if (problem != null) {
                            return "Not changed: " + problem + ".";
                        }
                    } else if (entry.getKey().startsWith("automation_")) {
                        String problem = kioskService.setAutomationEnabled(
                                entry.getKey().substring("automation_".length()),
                                isTrue(entry.getValue()));
                        if (problem != null) {
                            return problem;
                        }
                    }
                }
                for (String key : form.keySet()) {
                    if (key.equals("fleet_follows")) {
                        String refused = FleetServer.setFollowsFleet(context, isTrue(form.get(key)));
                        if (refused != null) {
                            return "Not changed: " + refused + ".";
                        }
                    } else if (key.startsWith("fleet_group_")) {
                        String id = key.substring("fleet_group_".length());
                        java.util.Map<String, Object> list = KioskConfig.fleetDocumentOf(context);
                        java.util.List<String> groups = new java.util.ArrayList<>(
                                FleetDocument.memberGroups(list, FleetDocument.memberByKey(list,
                                        KioskRuntimeState.fleetKey())));
                        groups.remove(id);
                        if (isTrue(form.get(key))) {
                            groups.add(id);
                        }
                        String refused = FleetServer.setMyGroups(context, groups);
                        if (refused != null) {
                            return "Not changed: " + refused + ".";
                        }
                    } else if (key.startsWith("alert_")) {
                        String refused = KioskConfig.saveAlertSetting(context, key, form.get(key));
                        if (refused != null) {
                            return "Not saved: " + refused + ".";
                        }
                        KioskService.alertsChanged(context);
                    }
                }
                if (form.containsKey("volume_buttons_disabled")) {
                    KioskConfig.edit(context)
                            .volumeButtonsDisabled(isTrue(form.get("volume_buttons_disabled")))
                            .apply();
                }
                if (form.containsKey("status_light") || form.containsKey("status_light_color")) {
                    Integer color = null;
                    if (form.containsKey("status_light_color")) {
                        color = StatusLight.parseColor(form.get("status_light_color"));
                        if (color == null) {
                            return "Not saved: the " + StatusLight.COLOR_RULE + ".";
                        }
                    }
                    kioskService.setStatusLight(form.containsKey("status_light")
                            ? isTrue(form.get("status_light"))
                            : KioskConfig.statusLightOf(context).on, color, -1);
                }
                if (form.containsKey("network_speaker")) {
                    String refused = KioskService.setNetworkSpeaker(context,
                            isTrue(form.get("network_speaker")));
                    if (refused != null) {
                        return "Not switched on: " + refused + ".";
                    }
                }
                if (form.containsKey("esphome")) {
                    String refused = KioskService.setEspHome(context,
                            isTrue(form.get("esphome")));
                    if (refused != null) {
                        return "Not switched on: " + refused + ".";
                    }
                }
                if (form.containsKey("stats_overlay")) {
                    KioskConfig.edit(context)
                            .statsOverlay(isTrue(form.get("stats_overlay")))
                            .apply();
                    FleetServer.heartbeatSoon(context, "system stats switched");
                }
                if (form.containsKey("http_certificate")) {
                    String value = form.get("http_certificate").trim();
                    String problem = KioskConfig.checkHttpCertificate(context, value);
                    if (problem != null) {
                        return "Not saved: " + problem + ".";
                    }
                    if (!value.equals(KioskConfig.httpCertificateOf(context))) {
                        KioskConfig.edit(context).httpCertificate(value).apply();
                        reloadCertificate();
                    }
                }
                if (form.containsKey("device_id")) {
                    String deviceId = form.get("device_id").trim();
                    String idProblem = FleetServer.nameProblem(context, deviceId);
                    if (idProblem != null) {
                        return "Not saved: " + idProblem.replace("device id", "the name") + ".";
                    }
                    if (!deviceId.equals(KioskConfig.load(context).deviceId)) {
                        KioskConfig.edit(context).deviceId(deviceId).apply();
                        KioskService.reloadConfiguration(context);
                    }
                }
                if (form.containsKey("display_off_method")) {
                    String method = form.get("display_off_method");
                    if (!DisplayOffPolicy.isMethod(method)) {
                        return "Not saved: Display off method must be auto, sleep or film.";
                    }
                    if (DisplayOffPolicy.SLEEP.equals(method)
                            && !KioskService.isDeviceOwner(context)) {
                        return "Not saved: a real screen-off needs the device-owner install.";
                    }
                    DarkWatch.setMethod(context, method);
                }
                return saveScreensaverSettings(form);
            default:
                Log.i(TAG, "Ignoring a settings post with no known section");
                return null;
        }
    }

    /**
     * A page keeps the values that were current when it loaded, and submitting it later would
     * silently revert a change made on another surface. A missing baseline is stale.
     */
    private static String staleFormRefusal(Map<String, String> form, String currentBaseline) {
        String baseline = form.get("baseline");
        if (baseline != null && baseline.equals(currentBaseline)) {
            return null;
        }
        return "Not saved: these settings were changed elsewhere after this page loaded. "
                + "The page now shows the current values; please re-apply your edit.";
    }

    private static Map<String, String> checkParams(
            String query, Map<String, String> headers, byte[] body) {
        Map<String, String> params = new java.util.HashMap<>(parseQuery(query));
        if (headers.getOrDefault("content-type", "").contains("application/x-www-form-urlencoded")
                && body.length > 0) {
            params.putAll(parseFormBody(headers, body));
        }
        return params;
    }

    private String checkValue(Map<String, String> params) {
        String kind = params.getOrDefault("kind", "");
        String value = params.getOrDefault("value", "").trim();
        SettingProbe.Verdict verdict;
        switch (kind) {
            case "http_port":
                verdict = SettingProbe.adminPort(value, boundPort,
                        KioskConfig.fleetPortOf(context));
                break;
            case "fleet_port":
                verdict = SettingProbe.memberPort(value, KioskRuntimeState.fleetListening()
                        ? KioskRuntimeState.fleetPort() : -1, boundPort);
                break;
            case "dashboard_url":
                verdict = SettingProbe.dashboardUrl(FleetProfile.fillPlaceholders(context, value));
                break;
            case "mqtt_host":
                verdict = SettingProbe.mqttHost(value,
                        parseIntOrDefault(params.get("port"), 1883));
                break;
            default:
                verdict = new SettingProbe.Verdict(false, "unknown check kind");
        }
        org.json.JSONObject result = new org.json.JSONObject();
        try {
            result.put("ok", verdict.ok);
            result.put("detail", verdict.detail);
            result.put("reason", verdict.reason);
        } catch (org.json.JSONException impossible) {
        }
        return result.toString();
    }

    private static boolean isTrue(String value) {
        return Boolean.TRUE.equals(KioskCommandDispatcher.parseEnabledFlag(value));
    }

    private static boolean isBehaviourKey(String key) {
        return key.equals("section") || key.startsWith("sensor_") || key.startsWith("automation_")
                || key.startsWith("integration_") || key.startsWith("fleet_group_")
                || key.startsWith("alert_")
                || java.util.Arrays.asList("device_id", "display_off_method", "http_certificate",
                        "network_speaker", "esphome", "stats_overlay", "status_light",
                        "status_light_color",
                        "volume_buttons_disabled", "fleet_follows", "ambient_album",
                        "ambient_credit", "ambient_credit_corner", "ambient_dim_percent",
                        "ambient_mode", "ambient_off_seconds", "ambient_one_per_start",
                        "ambient_on_wake", "ambient_picture_fit", "ambient_picture_seconds",
                        "ambient_shuffle", "ambient_start_after_seconds", "ambient_transition",
                        "ambient_url").contains(key);
    }

    /** isTrue reads every other word as "off". */
    private static boolean isSwitchKey(String key) {
        return (key.startsWith("sensor_") && !key.startsWith("sensor_option_"))
                || key.startsWith("automation_") || key.startsWith("integration_")
                || key.startsWith("fleet_group_")
                || key.equals("fleet_follows") || key.equals("volume_buttons_disabled")
                || key.equals("status_light") || key.equals("stats_overlay")
                || key.equals("ambient_shuffle") || key.equals("ambient_one_per_start")
                || key.equals("ambient_credit") || key.equals("network_speaker")
                || key.equals("esphome");
    }

    private String saveEscapeSequences(Map<String, String> form, KioskConfig fresh) {
        String baseline = form.get("sequence_baseline");
        String current = fresh.settingsSequence + "|" + fresh.launcherSequence;
        if (baseline == null || !baseline.equals(current)) {
            return "Not saved: the sequences were changed elsewhere after this page loaded. "
                    + "The page now shows the current values; please re-apply your edit.";
        }

        // On equal combinations the tap handler goes to the launcher, and the settings could no
        // longer be reached.
        String settingsSequence = fresh.settingsSequence;
        String posted = form.get("settings_sequence");
        if (posted != null && EscapeSequence.isValid(EscapeSequence.parse(posted))) {
            settingsSequence = EscapeSequence.format(EscapeSequence.parse(posted));
        }
        String launcherSequence = fresh.launcherSequence;
        posted = form.get("launcher_sequence");
        if (posted != null && EscapeSequence.isValid(EscapeSequence.parse(posted))) {
            launcherSequence = EscapeSequence.format(EscapeSequence.parse(posted));
        }
        if (settingsSequence.isEmpty() && launcherSequence.isEmpty()) {
            return "Not saved: neither field holds a valid combination. Between "
                    + EscapeSequence.MIN_LENGTH + " and " + EscapeSequence.MAX_LENGTH
                    + " corner taps, TL, TR, BL, BR separated by commas.";
        }
        if (settingsSequence.equals(launcherSequence)) {
            return "Not saved: Open settings and Go to home screen must be different"
                    + " combinations, or Open settings cannot be reached.";
        }
        // Judged before anything is written, so a refused PIN saves nothing at all.
        String pin = form.get("escape_pin");
        boolean clearPin = "1".equals(form.get("escape_pin_clear"));
        if (!clearPin && pin != null && !pin.isEmpty()) {
            String pinProblem = EscapePin.validationProblem(pin);
            if (pinProblem != null) {
                return "Not saved: " + pinProblem + ".";
            }
        }
        fresh.settingsSequence = settingsSequence;
        fresh.launcherSequence = launcherSequence;
        fresh.saveEscapeSequences(context);
        if (clearPin) {
            KioskConfig.setEscapePinHash(context, null);
        } else if (pin != null && !pin.isEmpty()) {
            KioskConfig.setEscapePinHash(context, EscapePin.hash(pin));
        }
        return null;
    }

    private boolean isAuthorized(String authorizationHeader) {
        // Never rely on start() refusing to bind without a password: in the comparison below an
        // empty one would match an empty one and let everyone in.
        if (boundAdminPassword.isEmpty()) {
            return false;
        }
        if (authorizationHeader == null || !authorizationHeader.startsWith("Basic ")) {
            return false;
        }
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(authorizationHeader.substring(6).trim());
        } catch (IllegalArgumentException invalid) {
            return false;
        }
        String credentials = new String(decoded, StandardCharsets.UTF_8);
        int colon = credentials.indexOf(':');
        String password = colon >= 0 ? credentials.substring(colon + 1) : credentials;
        byte[] expected = boundAdminPassword.getBytes(StandardCharsets.UTF_8);
        byte[] actual = password.getBytes(StandardCharsets.UTF_8);
        return expected.length == actual.length && MessageDigest.isEqual(expected, actual);
    }

    private String buildSettingsPage() {
        return buildSettingsPage(null, "");
    }


    private String pageStart(String title, String subtitle) {
        return pageStart(title, subtitle, null);
    }


    private static String settingsAt(String section) {
        return "/#box-" + section;
    }

    private String pageStart(String title, String subtitle, String backTo) {
        String titles = "<div class=\"titles\"><h1>" + escapeHtml(title) + "</h1>"
                + (subtitle == null ? "" : "<p class=\"sub\">" + escapeHtml(subtitle) + "</p>")
                + "</div>";
        return pageStartWith(titles, backTo, subtitle != null);
    }


    /**
     * Set before the first paint: the list-detail layout needs scripting, and every other browser
     * gets the accordion.
     */
    private String pageStartWith(String titles, String backTo, boolean chip) {
        return "<!doctype html><html lang=\"en\"><head><meta charset=\"utf-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                + "<title>Muralis admin</title><link rel=\"icon\" type=\"image/svg+xml\" href=\""
                + pageIcon + "\"><style>" + pageCss + "</style>"
                + "<script>document.documentElement.className+=' js';</script></head>"
                + "<body><main><header class=\"appbar\">"
                + (backTo == null ? "" : iconLink(backTo, "back", "Back"))
                + titles
                + (chip ? statusChip() : "")
                + (chip && backTo == null ? themeToggle() + commandsMenu() : "")
                + "</header>";
    }

    private static final Map<String, String> GLYPHS = glyphs();

    private static Map<String, String> glyphs() {
        Map<String, String> paths = new HashMap<>();
        paths.put("back", "<path d=\"M19 12H5M12 19l-7-7 7-7\"/>");
        paths.put("pencil", "<path d=\"M12 20h9M16.5 3.5a2.1 2.1 0 013 3L7 19l-4 1 1-4z\"/>");
        paths.put("trash", "<path d=\"M4 7h16M10 11v6M14 11v6M6 7l1 13h10l1-13M9 7V4h6v3\"/>");
        paths.put("minus", "<circle cx=\"12\" cy=\"12\" r=\"9\"/><path d=\"M8 12h8\"/>");
        paths.put("check", "<path d=\"M5 12l5 5L20 7\"/>");
        paths.put("drag", "<path d=\"M9 5h.01M15 5h.01M9 12h.01M15 12h.01M9 19h.01M15 19h.01\"/>");
        paths.put("shuffle", "<path d=\"M16 3h5v5M4 20L21 3M21 16v5h-5M15 15l6 6M4 4l5 5\"/>");
        paths.put("eye", "<path d=\"M2 12s3.6-7 10-7 10 7 10 7-3.6 7-10 7S2 12 2 12z\"/>"
                + "<circle cx=\"12\" cy=\"12\" r=\"3\"/>");
        paths.put("eye_off", "<path d=\"M2 12s3.6-7 10-7 10 7 10 7-3.6 7-10 7S2 12 2 12z\"/>"
                + "<circle cx=\"12\" cy=\"12\" r=\"3\"/><path d=\"M4 4l16 16\"/>");
        paths.put("prev", "<path d=\"M15 6l-6 6 6 6\"/>");
        paths.put("next", "<path d=\"M9 6l6 6-6 6\"/>");
        paths.put("plus", "<path d=\"M12 5v14M5 12h14\"/>");
        paths.put("sensors", "<circle cx=\"12\" cy=\"12\" r=\"1\"/><path d=\"M7.8 16.2a6 6 0 010-8.4M16.2 7.8a6 6 0 010 8.4M5 19a10 10 0 010-14M19 5a10 10 0 010 14\"/>");
        paths.put("panel", "<rect x=\"4\" y=\"2\" width=\"16\" height=\"20\" rx=\"2\"/><path d=\"M9 18h6\"/>");
        paths.put("tag", "<path d=\"M3 12V4h8l10 10-8 8z\"/><circle cx=\"7.5\" cy=\"8.5\" r=\"1.5\"/>");
        paths.put("proximity", "<circle cx=\"12\" cy=\"10\" r=\"2.5\"/><path d=\"M7.5 17.5a4.5 3.5 0 019 0M3.13 8.6A9.5 9.5 0 018.6 3.13M15.4 3.13A9.5 9.5 0 0120.87 8.6M20.87 15.4A9.5 9.5 0 0115.4 20.87M8.6 20.87A9.5 9.5 0 013.13 15.4\"/>");
        paths.put("light", "<circle cx=\"12\" cy=\"12\" r=\"4\"/><path d=\"M12 2v2M12 20v2M2 12h2M20 12h2M4.9 4.9l1.4 1.4M17.7 17.7l1.4 1.4M4.9 19.1l1.4-1.4M17.7 6.3l1.4-1.4\"/>");
        paths.put("movement", "<path d=\"M3 12h3l3-7 4 14 3-7h5\"/>");
        paths.put("bluetooth", "<path d=\"M7 7l10 10-5 5V2l5 5L7 17\"/>");
        paths.put("nfc", "<rect x=\"3\" y=\"3\" width=\"18\" height=\"18\" rx=\"3\"/><path d=\"M8 8v8M12 8v8M16 8v8\"/>");
        paths.put("audio", "<path d=\"M4 10v4h4l5 4V6L8 10zM16 9a4 4 0 010 6M18.5 6.5a8 8 0 010 11\"/>");
        paths.put("camera", "<path d=\"M4 8h4l2-3h4l2 3h4v11H4z\"/><circle cx=\"12\" cy=\"13\" r=\"3.5\"/>");
        paths.put("microphone", "<rect x=\"9\" y=\"3\" width=\"6\" height=\"11\" rx=\"3\"/><path d=\"M5 11a7 7 0 0014 0M12 18v3M9 21h6\"/>");
        paths.put("pressure", "<circle cx=\"12\" cy=\"13\" r=\"8\"/><path d=\"M12 13l4-4M12 5V3\"/>");
        paths.put("temperature", "<path d=\"M10 4a2 2 0 014 0v9.5a4 4 0 11-4 0z\"/>");
        paths.put("humidity", "<path d=\"M12 3s6 7 6 11a6 6 0 01-12 0c0-4 6-11 6-11z\"/>");
        paths.put("display", "<rect x=\"3\" y=\"4\" width=\"18\" height=\"13\" rx=\"2\"/><path d=\"M8 21h8\"/>");
        paths.put("automations", "<path d=\"M17 21H7a3 3 0 01-3-3v-1h10v1a3 3 0 006 0V5a2 2 0 00-2-2H9a2 2 0 00-2 2v12M11 8h5M11 12h5\"/>");
        paths.put("asleep_off", "<circle cx=\"12\" cy=\"12\" r=\"1\"/><path d=\"M7.8 16.2a6 6 0 010-8.4M16.2 7.8a6 6 0 010 8.4M5 19a10 10 0 010-14M19 5a10 10 0 010 14M3 3l18 18\"/>");
        paths.put("ambient", "<rect x=\"3\" y=\"5\" width=\"18\" height=\"14\" rx=\"2\"/><path d=\"M3 15l5-5 4 4 3-3 6 6\"/><circle cx=\"16\" cy=\"9\" r=\"1.5\"/>");
        paths.put("battery", "<rect x=\"3\" y=\"7\" width=\"16\" height=\"10\" rx=\"2\"/><path d=\"M21 11v2M6 10v4M9 10v4\"/>");
        paths.put("power", "<path d=\"M9 3v5M15 3v5M6 8h12v4a6 6 0 01-12 0zM12 18v3\"/>");
        paths.put("network", "<path d=\"M2 9a15 15 0 0120 0M5.5 12.5a10 10 0 0113 0M9 16a5 5 0 016 0\"/><circle cx=\"12\" cy=\"19\" r=\"1\"/>");
        paths.put("memory", "<rect x=\"5\" y=\"5\" width=\"14\" height=\"14\" rx=\"2\"/><rect x=\"9\" y=\"9\" width=\"6\" height=\"6\"/><path d=\"M9 2v3M15 2v3M9 19v3M15 19v3M2 9h3M2 15h3M19 9h3M19 15h3\"/>");
        paths.put("processor", "<path d=\"M4 20V10M10 20V4M16 20v-7M22 20H2\"/>");
        paths.put("down", "<path d=\"M6 9l6 6 6-6\"/>");
        paths.put("list", "<path d=\"M4 6h16M4 12h16M4 18h16\"/>");
        paths.put("details", "<rect x=\"3\" y=\"4\" width=\"5\" height=\"5\" rx=\"1\"/>"
                + "<path d=\"M11 6.5h10\"/><rect x=\"3\" y=\"14\" width=\"5\" height=\"5\" rx=\"1\"/>"
                + "<path d=\"M11 16.5h10M11 19.5h6\"/>");
        StringBuilder small = new StringBuilder();
        for (String y : new String[] {"3", "9.5", "16"}) {
            for (String x : new String[] {"3", "9.5", "16"}) {
                small.append("<rect x=\"").append(x).append("\" y=\"").append(y)
                        .append("\" width=\"5\" height=\"5\" rx=\"1\"/>");
            }
        }
        paths.put("small", small.toString());
        paths.put("big", "<rect x=\"3\" y=\"3\" width=\"8\" height=\"8\" rx=\"1.5\"/>"
                + "<rect x=\"13\" y=\"3\" width=\"8\" height=\"8\" rx=\"1.5\"/>"
                + "<rect x=\"3\" y=\"13\" width=\"8\" height=\"8\" rx=\"1.5\"/>"
                + "<rect x=\"13\" y=\"13\" width=\"8\" height=\"8\" rx=\"1.5\"/>");
        paths.put("upload", "<path d=\"M12 16V4M6 10l6-6 6 6M4 20h16\"/>");
        paths.put("folder", "<path d=\"M3 7h6l2 2h10v10H3z\"/>");
        paths.put("storage", "<rect x=\"3\" y=\"6\" width=\"18\" height=\"14\" rx=\"2\"/>"
                + "<path d=\"M3 10h18\"/>");
        paths.put("dash", "<path d=\"M4 4h6v7H4zM14 4h6v4h-6zM4 15h6v5H4zM14 12h6v8h-6z\"/>");
        paths.put("mqtt", "<circle cx=\"12\" cy=\"12\" r=\"3\"/><circle cx=\"5\" cy=\"5\" r=\"1.5\"/>"
                + "<circle cx=\"19\" cy=\"5\" r=\"1.5\"/><circle cx=\"5\" cy=\"19\" r=\"1.5\"/>"
                + "<circle cx=\"19\" cy=\"19\" r=\"1.5\"/>"
                + "<path d=\"M9.9 9.9L6.2 6.2M14.1 9.9l3.7-3.7M9.9 14.1l-3.7 3.7M14.1 14.1l3.7 3.7\"/>");
        paths.put("web", "<circle cx=\"12\" cy=\"12\" r=\"9\"/>"
                + "<path d=\"M3 12h18M12 3a14 14 0 010 18M12 3a14 14 0 000 18\"/>");
        paths.put("esphome", "<path d=\"M7 7h10v10H7zM10 3v4M14 3v4M10 17v4M14 17v4M3 10h4M3 14h4"
                + "M17 10h4M17 14h4\"/>");
        paths.put("fleet", "<circle cx=\"5\" cy=\"7\" r=\"2.5\"/><circle cx=\"19\" cy=\"7\" r=\"2.5\"/>"
                + "<circle cx=\"12\" cy=\"18\" r=\"2.5\"/>"
                + "<path d=\"M7.5 7h9M6.3 9.2l4.5 6.6M17.7 9.2l-4.5 6.6\"/>");
        paths.put("esc", "<rect x=\"3\" y=\"3\" width=\"18\" height=\"18\" rx=\"3\"/>"
                + "<path d=\"M7 7h.01M17 7h.01M7 17h.01M17 17h.01\"/>");
        paths.put("disp", "<circle cx=\"12\" cy=\"12\" r=\"4\"/><path d=\"M12 2v2M12 20v2M2 12h2"
                + "M20 12h2M4.9 4.9l1.4 1.4M17.7 17.7l1.4 1.4M4.9 19.1l1.4-1.4M17.7 6.3l1.4-1.4\"/>");
        paths.put("saver", "<rect x=\"3\" y=\"5\" width=\"18\" height=\"14\" rx=\"2\"/>"
                + "<path d=\"M3 15l5-5 4 4 3-3 6 6\"/><circle cx=\"16\" cy=\"9\" r=\"1.5\"/>");
        paths.put("cameras", "<path d=\"M4 7h10a1 1 0 011 1v8a1 1 0 01-1 1H4a1 1 0 01-1-1V8a1 1 0 011-1zM15 11l6-3.5v9L15 13z\"/>");
        paths.put("integrations", "<path d=\"M10 5V4a2 2 0 014 0v1h4a1 1 0 011 1v4h1a2 2 0 010 4h-1v4a1 1 0 01-1 1H6a1 1 0 01-1-1v-4h1a2 2 0 000-4H5V6a1 1 0 011-1z\"/>");
        paths.put("more", "<path d=\"M12 5h.01M12 12h.01M12 19h.01\" stroke-width=\"3\"/>");
        paths.put("tune", "<path d=\"M4 6h9M17 6h3M4 12h3M11 12h9M4 18h11M19 18h1M13 6a2 2 0 1 0 4 0a2 2 0 1 0-4 0M7 12a2 2 0 1 0 4 0a2 2 0 1 0-4 0M15 18a2 2 0 1 0 4 0a2 2 0 1 0-4 0\"/>");
        paths.put("stats", "<path d=\"M4 20V10M10 20V4M16 20v-7M22 20H2\"/>");
        paths.put("close", "<path d=\"M6 6l12 12M18 6L6 18\"/>");
        paths.put("bolt", "<path d=\"M13 2L4 14h7l-1 8 9-12h-7z\"/>");
        paths.put("then", "<path d=\"M5 12h14M13 5l7 7-7 7\"/>");
        paths.put("if", "<path d=\"M4 5h16l-6 7.5V19l-4-2v-4.5z\"/>");
        paths.put("arrow_up", "<path d=\"M12 19V5M5 12l7-7 7 7\"/>");
        paths.put("arrow_down", "<path d=\"M12 5v14M19 12l-7 7-7-7\"/>");
        paths.put("timer", "<circle cx=\"12\" cy=\"13\" r=\"8\"/><path d=\"M12 13V9M9 2h6M18 7l1.5-1.5\"/>");
        paths.put("info", "<circle cx=\"12\" cy=\"12\" r=\"9\"/><path d=\"M12 11v5M12 8h.01\"/>");
        paths.put("reboot", "<path d=\"M4 4v6h6M20 20v-6h-6M20 9A8 8 0 006.3 5.3L4 10"
                + "M4 15a8 8 0 0013.7 3.7L20 14\"/>");
        paths.put("reload", "<path d=\"M21 12a9 9 0 11-3-6.7M21 3v6h-6\"/>");
        paths.put("search", "<circle cx=\"11\" cy=\"11\" r=\"7\"/><path d=\"M20 20l-4-4\"/>");
        paths.put("pause", "<path d=\"M8 5v14M16 5v14\"/>");
        paths.put("play", "<path d=\"M7 5l12 7-12 7z\"/>");
        paths.put("copy", "<rect x=\"9\" y=\"9\" width=\"11\" height=\"11\" rx=\"1.5\"/>"
                + "<path d=\"M15 9V5.5A1.5 1.5 0 0013.5 4h-8A1.5 1.5 0 004 5.5v8A1.5 1.5 0 005.5 15H9\"/>");
        paths.put("clear", "<circle cx=\"12\" cy=\"12\" r=\"9\"/><path d=\"M5.6 5.6l12.8 12.8\"/>");
        paths.put("download", "<path d=\"M12 4v11M7 10l5 5 5-5M5 20h14\"/>");
        paths.put("power", "<path d=\"M12 3v9M18.4 6.6a8 8 0 11-12.8 0\"/>");
        paths.put("open", "<path d=\"M14 4h6v6M20 4l-9 9M18 14v5a1 1 0 01-1 1H5a1 1 0 01-1-1V7"
                + "a1 1 0 011-1h5\"/>");
        paths.put("unfold_less", "<path d=\"M7 4l5 5 5-5M7 20l5-5 5 5\"/>");
        paths.put("fullscreen", "<path d=\"M4 9V4h5M15 4h5v5M20 15v5h-5M9 20H4v-5\"/>");
        paths.put("unfold_more", "<path d=\"M7 9l5-5 5 5M7 15l5 5 5-5\"/>");
        paths.put("sun", "<path fill=\"currentColor\" stroke=\"none\" d=\"M12,7c-2.76,0 -5,2.24 -5,5s2.24,5 5,5 5,-2.24 5,-5 -2.24,-5 -5,-5zM2,13h2c0.55,0 1,-0.45 1,-1s-0.45,-1 -1,-1L2,11c-0.55,0 -1,0.45 -1,1s0.45,1 1,1zM20,13h2c0.55,0 1,-0.45 1,-1s-0.45,-1 -1,-1h-2c-0.55,0 -1,0.45 -1,1s0.45,1 1,1zM11,2v2c0,0.55 0.45,1 1,1s1,-0.45 1,-1L13,2c0,-0.55 -0.45,-1 -1,-1s-1,0.45 -1,1zM11,20v2c0,0.55 0.45,1 1,1s1,-0.45 1,-1v-2c0,-0.55 -0.45,-1 -1,-1s-1,0.45 -1,1zM5.99,4.58c-0.39,-0.39 -1.03,-0.39 -1.41,0 -0.39,0.39 -0.39,1.03 0,1.41l1.06,1.06c0.39,0.39 1.03,0.39 1.41,0s0.39,-1.03 0,-1.41L5.99,4.58zM18.36,16.95c-0.39,-0.39 -1.03,-0.39 -1.41,0 -0.39,0.39 -0.39,1.03 0,1.41l1.06,1.06c0.39,0.39 1.03,0.39 1.41,0 0.39,-0.39 0.39,-1.03 0,-1.41l-1.06,-1.06zM19.42,5.99c0.39,-0.39 0.39,-1.03 0,-1.41 -0.39,-0.39 -1.03,-0.39 -1.41,0l-1.06,1.06c-0.39,0.39 -0.39,1.03 0,1.41s1.03,0.39 1.41,0l1.06,-1.06zM7.05,18.36c0.39,-0.39 0.39,-1.03 0,-1.41 -0.39,-0.39 -1.03,-0.39 -1.41,0l-1.06,1.06c-0.39,0.39 -0.39,1.03 0,1.41s1.03,0.39 1.41,0l1.06,-1.06z\"/>");
        paths.put("auto", "<path fill=\"currentColor\" stroke=\"none\" d=\"M20 15.31L23.31 12 20 8.69V4h-4.69L12 .69 8.69 4H4v4.69L.69 12 4 15.31V20h4.69L12 23.31 15.31 20H20v-4.69zM12 18V6c3.31 0 6 2.69 6 6s-2.69 6-6 6z\"/>");
        paths.put("moon", "<path fill=\"currentColor\" stroke=\"none\" d=\"M12,3c-4.97,0 -9,4.03 -9,9s4.03,9 9,9 9,-4.03 9,-9c0,-0.46 -0.04,-0.92 -0.1,-1.36 -0.98,1.37 -2.58,2.26 -4.4,2.26 -2.98,0 -5.4,-2.42 -5.4,-5.4 0,-1.81 0.89,-3.42 2.26,-4.4C12.92,3.04 12.46,3 12,3z\"/>");
        paths.put("theme", "<circle cx=\"12\" cy=\"12\" r=\"9\"/>"
                + "<path d=\"M12 3a9 9 0 010 18z\" fill=\"currentColor\"/>");
        return Collections.unmodifiableMap(paths);
    }

    private static String glyph(String name) {
        return "<svg viewBox=\"0 0 24 24\" aria-hidden=\"true\">" + GLYPHS.get(name) + "</svg>";
    }

    private static String fullScreenButton(String imageId, String leftId) {
        return "<div class=\"actions\"><button type=\"button\" class=\"text\" data-qr-full=\""
                + imageId + "\"" + (leftId == null ? "" : " data-qr-left=\"" + leftId + "\"") + ">"
                + glyph("fullscreen") + "Show full screen</button></div>";
    }

    private static String iconButton(String glyphName, String label, String extraClass) {
        return iconButton(glyphName, label, extraClass, false);
    }

    private static String iconButton(String glyphName, String label, String extraClass,
            boolean disabled) {
        return "<button type=\"submit\" class=\"ib" + (extraClass.isEmpty() ? "" : " " + extraClass)
                + "\" title=\"" + escapeHtml(label) + "\" aria-label=\"" + escapeHtml(label) + "\""
                + (disabled ? " disabled" : "") + ">" + glyph(glyphName) + "</button>";
    }

    private static String iconLink(String href, String glyphName, String label) {
        return "<a class=\"ib\" href=\"" + escapeHtml(href) + "\" title=\"" + escapeHtml(label)
                + "\" aria-label=\"" + escapeHtml(label) + "\">" + glyph(glyphName) + "</a>";
    }


    private String buildSettingsPage(String notice, String noticeSection) {
        KioskConfig config = KioskConfig.load(context);
        StringBuilder html = new StringBuilder(pageStart("Muralis", config.deviceId));

        if (notice != null && !BOXED_SECTIONS.contains(noticeSection)) {
            html.append(noticeHtml(notice));
        }

        java.util.List<String[]> sections = new java.util.ArrayList<>();
        java.util.Map<String, String> sums = sectionSummaries(config);
        sections.add(new String[] {"dashboard", "dash", "Dashboard", sums.get("dashboard"),
                dashboardBody(config, notice, noticeSection), "Panel"});
        sections.add(new String[] {"ambient", "saver", "Ambient", sums.get("ambient"),
                screensaverBody(), "Panel"});
        sections.add(new String[] {"cameras", "cameras", "Cameras", sums.get("cameras"),
                camerasBody(), "Panel"});
        sections.add(new String[] {"gallery", "folder", "Gallery", sums.get("gallery"),
                galleryBody(), "Panel"});
        sections.add(new String[] {"display", "disp", "Display", sums.get("display"),
                displayBody(), "Screen and sound"});
        sections.add(new String[] {"speaker", "audio", "Sound", sums.get("speaker"),
                speakerBody(config, notice, noticeSection), "Screen and sound"});
        sections.add(new String[] {"sensors", "sensors", "Sensors", sums.get("sensors"),
                sensorsSectionBody(), "Automation"});
        sections.add(new String[] {"automations", "automations", "Automations",
                sums.get("automations"), automationsSectionBody(), "Automation"});
        sections.add(new String[] {"integrations", "integrations", "Integrations",
                sums.get("integrations"), integrationsBody(), "Automation"});
        sections.add(new String[] {"mqtt", "mqtt", "MQTT", sums.get("mqtt"),
                mqttBody(config, notice, noticeSection), "Connections"});
        sections.add(new String[] {"esphome", "esphome", "ESPHome", sums.get("esphome"),
                espHomeBody(config, notice, noticeSection), "Connections"});
        sections.add(new String[] {"webadmin", "web", "Web admin", sums.get("webadmin"),
                webAdminBody(config, notice, noticeSection), "Connections"});
        sections.add(new String[] {"fleet", "fleet", "All panels", sums.get("fleet"),
                fleetBody(config, notice, noticeSection), "Connections"});
        sections.add(new String[] {"sequences", "esc", "Way out", sums.get("sequences"),
                sequencesBody(config, notice, noticeSection), "Security"});
        sections.add(new String[] {"backup", "storage", "Backup and diagnostics",
                sums.get("backup"), backupBody(config), "System"});
        sections.add(new String[] {"panel", "panel", "About this panel", sums.get("panel"),
                panelBody(config, notice, noticeSection), "System"});

        StringBuilder nav = new StringBuilder("<nav class=\"sections\" aria-label=\"Sections\">");
        StringBuilder boxes = new StringBuilder("<div class=\"boxes\">");
        String group = null;
        for (String[] section : sections) {
            String key = section[0];
            if (!section[5].equals(group)) {
                boxes.append(group == null ? "" : "</div>").append("<div class=\"grp\">");
                group = section[5];
                if (!group.isEmpty()) {
                    nav.append("<p class=\"subhead\">").append(escapeHtml(group)).append("</p>");
                    boxes.append("<h2 class=\"subhead\">").append(escapeHtml(group)).append("</h2>");
                } else {
                    nav.append("<p class=\"subhead gap\"></p>");
                }
            }
            boolean open = notice != null && key.equals(boxOf(noticeSection));
            nav.append("<a class=\"item\" href=\"#box-").append(key).append("\" data-box=\"box-")
                    .append(key).append("\">").append(summaryRow(section[1], section[2],
                            section[3], key)).append("</a>");
            boxes.append("<details class=\"box\" id=\"box-").append(key).append("\"")
                    .append(open ? " open" : "").append("><summary>")
                    .append(summaryRow(section[1], section[2], section[3], key))
                    .append("<span class=\"chev\">").append(glyph("down")).append("</span>")
                    .append("</summary><div class=\"body\" data-title=\"")
                    .append(escapeHtml(section[2])).append("\">")
                    .append(section[4]).append("</div></details>");
        }
        nav.append("</nav>");
        boxes.append("</div></div>");
        html.append("<div class=\"menu\">").append(nav).append(boxes).append("</div>");

        html.append(commandScript);
        html.append(settingScript);
        html.append(checkScript);
        html.append(statsScript);
        html.append(themeScript);
        html.append(menuScript);
        html.append(qrScript);
        html.append("</main></body></html>");
        return html.toString();
    }

    private static String summaryRow(String glyphName, String title, String summary, String sumKey) {
        return "<span class=\"lead\">" + glyph(glyphName) + "</span><span class=\"text\">"
                + "<span class=\"h\">" + escapeHtml(title) + "</span><span class=\"s\""
                + " data-sum=\"" + sumKey + "\">" + escapeHtml(summary) + "</span></span>";
    }

    java.util.Map<String, String> sectionSummaries(KioskConfig config) {
        java.util.Map<String, String> sums = new java.util.LinkedHashMap<>();
        sums.put("dashboard", dashboardSummary(config));
        sums.put("ambient", screensaverSummary());
        sums.put("cameras", Cameras.summary(KioskConfig.camerasOf(context)));
        sums.put("gallery", gallerySummary(context));
        sums.put("display", displaySummary());
        sums.put("speaker", speakerSummary(config));
        sums.put("sensors", sensorsSummary());
        sums.put("automations", automationsSummary());
        sums.put("integrations", integrationsSummary());
        sums.put("mqtt", config.mqttHost.isEmpty() ? "Not configured"
                : config.mqttHost + ":" + config.mqttPort);
        sums.put("esphome", config.espHome ? "On · port " + config.espHomePort : "Off");
        sums.put("webadmin", "Port " + config.httpPort + (!secure() ? " · HTTP" : " · HTTPS")
                + (config.webAdminEnabled ? "" : " · off"));
        sums.put("fleet", FleetServer.summaryOf(context));
        sums.put("sequences", sequencesSummary(config));
        sums.put("backup", config.statsOverlay ? "Stats overlay on" : "Stats overlay off");
        sums.put("panel", config.deviceId);
        return sums;
    }


    private String dashboardSummary(KioskConfig config) {
        return dashboardSummary(context, config);
    }

    static String dashboardSummary(Context context, KioskConfig config) {
        if (!KioskConfig.appLockOf(context).isEmpty()) {
            return "App: " + KioskConfig.appLockLabelOf(context)
                    + (AppLock.problem(context, KioskConfig.appLockOf(context)) == null ? ""
                            : ", not shown yet");
        }
        if (!KioskConfig.shownCamerasOf(context).isEmpty()) {
            return "Cameras: " + KioskConfig.shownCamerasOf(context);
        }
        String host = config.dashboardUrl.replaceFirst("^[a-z]+://", "").replaceFirst("/.*$", "");
        return host.isEmpty() ? "No dashboard yet" : host;
    }

    private String sequencesSummary(KioskConfig config) {
        if (!config.touchscreen) {
            return "Back held or Menu" + (KioskConfig.escapePinSet(context) ? " · PIN" : " · no PIN");
        }
        if (config.settingsSequence.isEmpty() || config.launcherSequence.isEmpty()) {
            return "Not recorded yet";
        }
        return "2 combinations" + (KioskConfig.escapePinSet(context) ? " · PIN" : " · no PIN");
    }

    private String displaySummary() {
        String orientation = KioskConfig.orientationOf(context);
        return (KioskConfig.ORIENTATION_AUTO.equals(orientation) ? "Auto-rotate"
                : KioskConfig.ORIENTATION_PORTRAIT.equals(orientation) ? "Portrait" : "Landscape")
                + (KioskService.isAutoBrightnessOn(context) ? " · auto brightness"
                        : " · manual brightness");
    }

    private String screensaverSummary() {
        ScreensaverPolicy.Settings saver = KioskConfig.screensaverOf(context);
        return ScreensaverPolicy.OFF.equals(saver.mode) ? "Off"
                : ScreensaverPolicy.modeName(saver.mode) + " · after "
                        + ScreensaverPolicy.describeDuration(saver.idleSeconds);
    }

    private String sensorsSummary() {
        return Sensors.summary(KioskRuntimeState.sensors());
    }

    private String automationsSummary() {
        org.json.JSONArray rules = KioskRuntimeState.automations();
        int on = 0;
        for (int index = 0; index < rules.length(); index++) {
            org.json.JSONObject rule = rules.optJSONObject(index);
            if (rule != null && rule.optBoolean("enabled")) {
                on++;
            }
        }
        return rules.length() == 0 ? "None yet" : on + " of " + rules.length() + " on";
    }

    private static String listRow(String glyphName, String head, String headId, String sub,
            String subId, String trail, boolean dim) {
        return listRow(glyphName, head, headId, sub, subId, trail, dim, "");
    }

    private static String listRow(String glyphName, String head, String headId, String sub,
            String subId, String trail, boolean dim, String mark) {
        return "<li class=\"two" + (dim ? " dim" : "") + "\"><span class=\"lead\">"
                + glyph(glyphName) + "</span><span class=\"text\"><span class=\"h\""
                + (headId == null ? "" : " id=\"" + headId + "\"") + ">" + escapeHtml(head)
                + "</span><span class=\"s\"" + (subId == null ? "" : " id=\"" + subId + "\"")
                + ">" + mark + escapeHtml(sub) + "</span></span>"
                + (trail.isEmpty() ? "" : "<span class=\"trail\">" + trail + "</span>") + "</li>";
    }

    private static String linkRow(String href, String glyphName, String head, String sub,
            String subId, String trail) {
        return linkRow(href, glyphName, head, sub, subId, trail, "");
    }

    private static String linkRow(String href, String glyphName, String head, String sub,
            String subId, String trail, String mark) {
        boolean two = !sub.isEmpty() || subId != null || !mark.isEmpty();
        return "<li" + (two ? " class=\"two\"" : "") + "><a class=\"rowlink plain\" href=\""
                + href + "\"><span class=\"lead\">" + glyph(glyphName) + "</span><span class=\"text\">"
                + "<span class=\"h\">" + escapeHtml(head) + "</span>" + (two ? "<span class=\"s\""
                + (subId == null ? "" : " id=\"" + subId + "\"") + ">" + mark + escapeHtml(sub)
                + "</span>" : "") + "</span></a>"
                + (trail.isEmpty() ? "" : "<span class=\"trail\">" + trail + "</span>") + "</li>";
    }

    private String stopsMarkAny(java.util.Collection<String> sensorIds) {
        boolean stops = false;
        for (String sensorId : sensorIds) {
            stops |= KioskService.stopsWhileAsleep(context, sensorId);
        }
        return stops
                ? "<span class=\"stops\" title=\"Not running while the display is off\">"
                        + glyph("asleep_off") + "<span class=\"sr\">Not running while the display"
                        + " is off. </span></span>"
                : "";
    }

    private static String sensorSwitch(Sensors.Def def, boolean on) {
        return sensorSwitch(def, on, "");
    }

    private static String sensorSwitch(Sensors.Def def, boolean on, String suffix) {
        return "<input type=\"checkbox\" class=\"sw\" id=\"sensor-" + def.id + suffix
                + "\" data-setting=\"sensor_" + def.id + "\" aria-label=\"" + escapeHtml(def.name)
                + "\"" + (on ? " checked" : "") + ">";
    }

    private static String navRow(String li, String id, boolean on) {
        java.util.regex.Matcher tag = java.util.regex.Pattern.compile("<li( class=\"([^\"]*)\")?")
                .matcher(li);
        if (!tag.find()) {
            return li;
        }
        String classes = (tag.group(2) == null ? "" : tag.group(2)) + (on ? " on" : "");
        return li.substring(0, tag.start()) + "<li data-id=\"" + escapeHtml(id) + "\" class=\""
                + classes.trim() + "\"" + li.substring(tag.end());
    }

    private String listDetail(String kind, boolean detailPage, String nav, String detail) {
        return listDetail(kind, detailPage, nav, detail, "");
    }

    private String listDetail(String kind, boolean detailPage, String nav, String detail,
            String attributes) {
        return "<div class=\"ld\" id=\"ld-" + kind + "\" data-kind=\"" + kind + "\" data-page=\""
                + (detailPage ? "detail" : "list") + "\" data-title=\""
                + escapeHtml(kind.equals("fleet") ? "All panels"
                        : Character.toUpperCase(kind.charAt(0)) + kind.substring(1)) + "\""
                + attributes + listsAttributes(kind + "_page") + ">"
                + nav + "<div class=\"detail\">" + detail + "</div></div>" + listDetailScript;
    }

    private String listsAttributes(String kind) {
        String key = kind.equals("fleet") ? FleetServer.fleetListKey(context)
                : kind.startsWith("integrations_")
                ? IntegrationRunner.listKey(KioskRuntimeState.integrations())
                : Sensors.listKeys(KioskRuntimeState.sensors(),
                        Automations.statusJson(KioskConfig.automationsOf(context)))
                        .optString(kind, "");
        return " data-lists-kind=\"" + kind + "\" data-lists=\"" + escapeHtml(key) + "\"";
    }

    private String sensorsSectionBody() {
        org.json.JSONObject block = KioskRuntimeState.sensors();
        StringBuilder rows = new StringBuilder();
        for (Sensors.Def def : Sensors.ALL) {
            org.json.JSONObject one = block.optJSONObject(def.id);
            if (one == null || !one.optBoolean("active")) {
                continue;
            }
            rows.append(navRow(listRow(def.glyph, def.name, null, one.optString("reading", ""),
                    "sensor-" + def.id + "-value", sensorSwitch(def, true, "-home"), false),
                    def.id, false));
        }
        return "<div id=\"sensors-body\"" + listsAttributes("sensors_home") + ">"
                + (rows.length() == 0 ? "" : "<ul class=\"list seg\" id=\"sensors-home\">" + rows + "</ul>")
                + "<div class=\"actions" + (rows.length() == 0 ? " tight" : "") + "\">"
                + "<a class=\"btn text\" href=\"/sensors\">More sensor settings" + glyph("next")
                + "</a></div></div>";
    }

    private String automationsSectionBody() {
        // As stored, not the status document's copy, which follows a tick later: the list's key is
        // taken from what is stored, and the two must agree.
        StringBuilder rows = new StringBuilder();
        for (Automations.Rule rule : KioskConfig.automationsOf(context)) {
            if (!rule.enabled) {
                continue;
            }
            String id = escapeHtml(rule.id);
            rows.append(navRow(linkRow("/automation?id=" + urlEncode(rule.id), "automations",
                    rule.name, Automations.sentence(rule, Sensors.names(context)), null,
                    "<input type=\"checkbox\" class=\"sw\" id=\"automation-" + id
                            + "-home\" data-setting=\"automation_" + id + "\" aria-label=\""
                            + escapeHtml(rule.name) + "\" checked>",
                    stopsMarkAny(rule.sensors())),
                    rule.id, false));
        }
        return "<div id=\"automations-body\"" + listsAttributes("automations_home") + ">"
                + (rows.length() == 0 ? "" : "<ul class=\"list seg\" id=\"automations-home\">" + rows + "</ul>")
                + "<div class=\"actions" + (rows.length() == 0 ? " top0" : "") + "\">"
                + "<a class=\"btn text\" href=\"/automations\">More automation settings"
                + glyph("next") + "</a></div></div>";
    }

    private String panelBody(KioskConfig config, String notice, String noticeSection) {
        return sectionFormStart("panel", notice, noticeSection)
                + baselineField(config.deviceId)
                + field("text", "device_id", "Name", config.deviceId,
                        " data-setting=\"device_id\"", null)
                + "<div class=\"actions nojs\"><button class=\"primary\" type=\"submit\">Save"
                + "</button></div></form>"
                + "<ul class=\"list gap\">"
                + "<li class=\"two\"><span class=\"lead\">" + glyph("check") + "</span>"
                + "<span class=\"text\"><span class=\"h\">Muralis Pro</span><span class=\"s wrap\">"
                + escapeHtml(FleetServer.proLine(context)) + "</span></span></li>"
                + linkRow("/about", "info", "Version and device details", appVersionName(), null,
                        glyph("next"))
                + linkRow("/privacy", "details", context.getString(R.string.privacy_policy_title),
                        "", null, glyph("next"))
                + linkRow("/terms", "details", context.getString(R.string.terms_title), "", null,
                        glyph("next"))
                + "</ul>";
    }

    private String renderAboutPage() {
        // No subtitle: it would turn on the stats chip, which this page has no script to fill.
        StringBuilder html = new StringBuilder(pageStart("About", null, settingsAt("panel")));
        html.append("<div class=\"doc one\">");
        for (String[][] card : KioskActivity.aboutCards(context)) {
            html.append("<section class=\"card\"><h2>").append(escapeHtml(card[0][0]))
                    .append("</h2><dl class=\"values\">");
            for (int row = 1; row < card.length; row++) {
                html.append("<dt>").append(escapeHtml(card[row][0])).append("</dt><dd>")
                        .append(escapeHtml(card[row][1])).append("</dd>");
            }
            html.append("</dl></section>");
        }
        html.append("</div>").append(themeScript).append("</main></body></html>");
        return html.toString();
    }

    private String backupBody(KioskConfig config) {
        return "<ul class=\"list\">"
                + linkRow("/settings-file", "folder", "Settings file",
                        "Export, import, a setup QR", null, glyph("next"))
                + linkRow("/stats", "stats", "System stats and log",
                        config.statsOverlay ? "Stats overlay on" : "Stats overlay off", null,
                        glyph("next"))
                + linkRow("/api/screenshot", "display", "Screenshot", "The screen now", null,
                        glyph("open"))
                + linkRow("/api/diagnostics", "info", "Download diagnostics",
                        "A file for a bug report", null, glyph("download"))
                + "</ul>";
    }

    private String buildSensorsPage(String selectedId, boolean detailPage) {
        org.json.JSONObject block = KioskRuntimeState.sensors();
        Sensors.Def chosen = null;
        for (Sensors.Def def : Sensors.ALL) {
            org.json.JSONObject one = block.optJSONObject(def.id);
            if (one == null) {
                continue;
            }
            if (def.id.equals(selectedId)) {
                chosen = def;
                break;
            }
            if (chosen == null && one.optBoolean("available")) {
                chosen = def;
            }
        }
        StringBuilder rows = new StringBuilder();
        StringBuilder absent = new StringBuilder();
        for (Sensors.Def def : Sensors.ALL) {
            org.json.JSONObject one = block.optJSONObject(def.id);
            if (one == null) {
                continue;
            }
            String reading = one.optString("reading", "");
            String readingId = "sensor-" + def.id + "-value";
            boolean on = def == chosen;
            if (!one.optBoolean("available")) {
                absent.append(navRow(listRow(def.glyph, def.name, null, reading, null,
                        "<input type=\"checkbox\" class=\"sw\" disabled aria-label=\""
                                + escapeHtml(def.name) + "\">", true), def.id, on));
                continue;
            }
            String row;
            if (def.kind == Sensors.Kind.PERMISSION && !one.optBoolean("permitted")) {
                row = listRow(def.glyph, def.name, null, reading, readingId,
                        "<span class=\"allow\">Allow on the panel</span>", false);
            } else if (webPage(def)) {
                row = linkRow("/sensor?id=" + def.id, def.glyph, def.name, reading, readingId,
                        "<span class=\"chev\">" + glyph("next") + "</span><span class=\"divider\"></span>"
                                + sensorSwitch(def, one.optBoolean("enabled")));
            } else {
                row = listRow(def.glyph, def.name, null, reading, readingId,
                        sensorSwitch(def, one.optBoolean("enabled")), false);
            }
            rows.append(navRow(row, def.id, on));
        }
        String nav = "<section class=\"card nav\"><div class=\"cardhead\"><h2>Sensors</h2>"
                + "<span class=\"count\" data-sum=\"sensors\">" + escapeHtml(sensorsSummary())
                + "</span></div><ul class=\"list seg\">" + rows + absent + "</ul></section>";
        StringBuilder detail = new StringBuilder();
        for (Sensors.Def def : Sensors.ALL) {
            org.json.JSONObject one = block.optJSONObject(def.id);
            if (one == null) {
                continue;
            }
            detail.append("<div class=\"pane\" data-id=\"").append(def.id).append("\"")
                    .append(def == chosen ? "" : " hidden").append(">")
                    .append(sensorCards(def, one)).append("</div>");
        }
        return pageStart(detailPage && chosen != null ? chosen.name : "Sensors", null,
                detailPage ? "/sensors" : settingsAt("sensors"))
                + listDetail("sensors", detailPage, nav, detail.toString()) + pageEnd();
    }

    private static boolean webPage(Sensors.Def def) {
        return def.page && (def == Sensors.MOVEMENT || def == Sensors.CAMERA
                || def == Sensors.BLUETOOTH || def == Sensors.NFC);
    }

    private static String choice(String key, String label, String radios) {
        return "<div class=\"choice\"><p class=\"label\" id=\"opt-" + key + "-label\">" + label
                + "</p>" + radioGroup(key, radios) + "</div>";
    }

    private static String radioGroup(String key, String radios) {
        return "<div class=\"radios\" role=\"radiogroup\" aria-labelledby=\"opt-" + key
                + "-label\">" + radios + "</div>";
    }

    private static String radioOf(String dataSetting, String key, String value, String current,
            String labelHtml) {
        return radioOf(dataSetting, key, value, current, labelHtml, null);
    }

    private static String radioOf(String dataSetting, String key, String value, String current,
            String labelHtml, String disabledReason) {
        String reason = disabledReason == null ? ""
                : " title=\"" + escapeHtml(disabledReason) + "\"";
        return "<label class=\"radio\"" + reason + "><input type=\"radio\" name=\"opt-" + key
                + "\" id=\"opt-" + key + "-" + escapeHtml(value) + "\" value=\"" + escapeHtml(value)
                + "\" data-setting=\"" + dataSetting + "\""
                + (value.equals(current) ? " checked" : "")
                + (disabledReason == null ? "" : " disabled" + reason) + ">"
                + labelHtml + "</label>";
    }

    private static String optionRadios(String key, String label, String current,
            String... valuesAndLabels) {
        StringBuilder radios = new StringBuilder();
        for (int index = 0; index + 1 < valuesAndLabels.length; index += 2) {
            radios.append(radioOf("sensor_option_" + key, key, valuesAndLabels[index], current,
                    escapeHtml(valuesAndLabels[index + 1])));
        }
        return choice(key, escapeHtml(label), radios.toString());
    }

    private static String optionSelect(String key, String label, String current,
            String... valuesAndLabels) {
        StringBuilder options = new StringBuilder();
        for (int index = 0; index + 1 < valuesAndLabels.length; index += 2) {
            options.append(selectOption(valuesAndLabels[index], valuesAndLabels[index + 1],
                    current));
        }
        return selectField("opt-" + key, null, label, "sensor_option_" + key, options.toString(),
                null);
    }

    private static String optionField(String key, String label, String current, String type) {
        return fieldWithId("opt-" + key, type, null, label, current,
                " data-setting=\"sensor_option_" + key + "\"", null);
    }

    private static String optionSwitch(String key, String label, boolean on) {
        return switchRow("opt-" + key, label, " data-setting=\"sensor_option_" + key + "\"", on);
    }

    private String buildSensorPage(String id) {
        Sensors.Def def = Sensors.byId(id == null ? "" : id);
        if (def == null || KioskRuntimeState.sensors().optJSONObject(def.id) == null) {
            return pageStart("Sensors", null, "/sensors")
                    + "<p class=\"hint bad\">No sensor page is called that.</p>" + pageEnd();
        }
        return buildSensorsPage(def.id, true);
    }

    private String sensorCards(Sensors.Def def, org.json.JSONObject one) {
        boolean on = one.optBoolean("enabled");
        StringBuilder html = new StringBuilder();
        String reading = one.optString("reading", "");
        String trailing;
        String label = switchLabel(def);
        if (!one.optBoolean("available")) {
            trailing = "<input type=\"checkbox\" class=\"sw\" disabled aria-label=\""
                    + escapeHtml(def.name) + "\">";
            label = def.name;
        } else if (def.kind == Sensors.Kind.PERMISSION && !one.optBoolean("permitted")) {
            trailing = "<span class=\"allow\">Allow on the panel</span>";
        } else {
            trailing = sensorSwitch(def, on, "-page").replace("class=\"sw\"", "class=\"sw pageswitch\"");
        }
        String words = label.equals(def.name) ? escapeHtml(def.name)
                : "<span class=\"switchname\">" + escapeHtml(label) + "</span><span class=\"pagename\">"
                        + escapeHtml(def.name) + "</span>";
        String head = "<section class=\"card\"><ul class=\"list\">"
                + listRow(def.glyph, label, null, reading, "sensor-" + def.id + "-page-value",
                        trailing, !one.optBoolean("available"))
                        .replaceFirst("<span class=\"h\">" + java.util.regex.Matcher.quoteReplacement(escapeHtml(label)),
                                java.util.regex.Matcher.quoteReplacement("<span class=\"h\">" + words)) + "</ul>";
        if (!one.optBoolean("available") || def.kind == Sensors.Kind.PANEL
                || (def.kind == Sensors.Kind.PERMISSION && !one.optBoolean("permitted"))) {
            html.append(head).append("</section>");
        } else if (def == Sensors.PROXIMITY) {
            html.append(head).append("</section>");
        } else if (def == Sensors.MOVEMENT) {
            html.append(head)
                    .append(optionRadios("device_movement_sensitivity", "Sensitivity",
                            KioskConfig.sensorOption(context, "device_movement_sensitivity", "normal"),
                            "heavy", "Low", "normal", "Normal", "light", "High"))
                    .append(optionField("device_movement_still_seconds", "Still after (seconds)",
                            KioskConfig.sensorOption(context, "device_movement_still_seconds",
                                    "5"), "number"))
                    .append("</section>");
        } else if (def == Sensors.NFC) {
            html.append(head).append("</section>")
                    .append("<section class=\"card\"><h2>Tags</h2>").append(tagRows())
                    .append("</section>");
        } else if (def == Sensors.BLUETOOTH) {
            html.append(head)
                    .append(optionField("beacons_reach_seconds", "Out of reach after (seconds)",
                            KioskConfig.sensorOption(context, "beacons_reach_seconds", "30"),
                            "number"))
                    .append(optionRadios(Beacons.LISTENING_KEY, "Listening",
                            KioskConfig.sensorOption(context, Beacons.LISTENING_KEY, "low"),
                            "low", "Low, saves battery", "high", "High, listens all the time"))
                    .append("</section><section class=\"card\"><h2>Beacons</h2>")
                    .append(beaconRows()).append("</section>");
        } else if (def == Sensors.CAMERA) {
            StringBuilder sizes = new StringBuilder();
            for (String size : PanelCamera.SIZES) {
                sizes.append(size).append(',').append(size.replace("x", " × ")).append(',');
            }
            StringBuilder rates = new StringBuilder();
            for (int rate : PanelCamera.RATES) {
                rates.append(rate).append(',').append(rate).append(',');
            }
            String address = KioskRuntimeState.httpAdminAddress();
            html.append(head)
                    .append(optionField("camera_name", "Name",
                            KioskConfig.sensorOption(context, "camera_name",
                                    PanelCamera.defaultName(context)), "text"))
                    .append(optionRadios("camera_lens", "Lens",
                            KioskConfig.sensorOption(context, "camera_lens", "front"),
                            "front", "Front", "back", "Back"))
                    .append(optionRadios("camera_size", "Size",
                            KioskConfig.sensorOption(context, "camera_size", "640x480"),
                            sizes.toString().split(",")))
                    .append(optionRadios("camera_fps", "Frames per second",
                            KioskConfig.sensorOption(context, "camera_fps", "5"),
                            rates.toString().split(",")))
                    .append(optionRadios("camera_orientation", "Orientation",
                            KioskConfig.sensorOption(context, "camera_orientation", "device"),
                            "device", "Follow the device", "portrait", "Portrait",
                            "landscape", "Landscape"))
                    .append("<div class=\"switches\">")
                    .append(optionSwitch("camera_mirror", "Mirror",
                            KioskConfig.sensorOptionOn(context, "camera_mirror", false)))
                    .append(optionSwitch("camera_flip", "Upside down",
                            KioskConfig.sensorOptionOn(context, "camera_flip", false)))
                    .append(optionSwitch("camera_watermark", "Watermark, name and time",
                            KioskConfig.sensorOptionOn(context, "camera_watermark", true)))
                    .append("</div></section>")
                    .append("<section class=\"card\"><h2>Motion</h2><div class=\"switches\">")
                    .append(optionSwitch("camera_motion", "Detect motion",
                            KioskConfig.sensorOptionOn(context, "camera_motion", true)))
                    .append("</div>")
                    .append(optionRadios("camera_sensitivity", "Sensitivity",
                            KioskConfig.sensorOption(context, "camera_sensitivity", "normal"),
                            "low", "Low", "normal", "Normal", "high", "High"))
                    .append(optionField("camera_still_seconds", "Still after (seconds)",
                            KioskConfig.sensorOption(context, "camera_still_seconds", "30"),
                            "number"))
                    .append("<div class=\"switches\">")
                    .append(optionSwitch("camera_mqtt", "Picture to MQTT",
                            KioskConfig.sensorOptionOn(context, "camera_mqtt", false)))
                    .append("</div></section>")
                    // An address cut with dots cannot be copied.
                    .append("<section class=\"card\"><h2>Stream</h2><ul class=\"list\">")
                    .append(linkRow("/camera/stream", "open", "Live stream",
                            address + "/camera/stream", null, "")
                            .replace("<span class=\"s\"", "<span class=\"s wrap\""))
                    .append(linkRow("/camera/snapshot.jpg", "open", "Snapshot",
                            address + "/camera/snapshot.jpg", null, "")
                            .replace("<span class=\"s\"", "<span class=\"s wrap\""))
                    .append("</ul></section>");
        } else {
            html.append(head).append("</section>");
        }
        return html.toString();
    }

    private static String switchLabel(Sensors.Def def) {
        if (def == Sensors.MOVEMENT) {
            return "Report movement";
        }
        if (def == Sensors.NFC) {
            return "Read tags";
        }
        if (def == Sensors.BLUETOOTH) {
            return "Listen for beacons";
        }
        if (def == Sensors.CAMERA) {
            return "Use the camera";
        }
        return def.name;
    }

    private String tagRows() {
        Map<String, Long> seen = KioskConfig.seenTags(context);
        if (seen.isEmpty()) {
            return "<p class=\"hint\">No tag has been held to the panel yet.</p>";
        }
        StringBuilder rows = new StringBuilder("<ul class=\"list seg\">");
        for (Map.Entry<String, Long> tag : seen.entrySet()) {
            rows.append(listRow("tag", tag.getKey(), null, "Read "
                    + android.text.format.DateUtils.getRelativeTimeSpanString(tag.getValue()),
                    null, "", false));
        }
        return rows.append("</ul>").toString();
    }

    private String beaconRows() {
        Beacons beacons = kioskService.beacons();
        java.util.Map<String, String> heard = beacons == null
                ? Collections.<String, String>emptyMap() : beacons.lines();
        StringBuilder rows = new StringBuilder("<div id=\"beacon-rows\" data-lists-kind=\"beacons\""
                + " data-lists=\"" + escapeHtml(Beacons.listKey(heard.keySet())) + "\">");
        if (heard.isEmpty()) {
            return rows.append("<p class=\"hint\">No beacon has been heard yet.</p></div>")
                    .toString();
        }
        rows.append("<ul class=\"list gap\">");
        NamedList names = KioskConfig.beaconNames(context);
        for (Map.Entry<String, String> line : heard.entrySet()) {
            String id = line.getKey();
            rows.append("<li class=\"two\"><span class=\"lead\">").append(glyph("bluetooth"))
                    .append("</span><span class=\"text\">")
                    .append(fieldWithId("beacon-" + id.hashCode(), "text", null, "Name",
                            names.name(id),
                            " data-setting=\"sensor_option_beacon_" + escapeHtml(id) + "\"",
                            line.getValue(), " data-beacon=\"" + escapeHtml(id) + "\""))
                    .append("</span></li>");
        }
        return rows.append("</ul></div>").toString();
    }

    private String saveSensorOption(String key, String value) {
        String problem = Sensors.checkOption(key, value);
        if (problem != null) {
            return problem;
        }
        if (key.startsWith("beacon_")) {
            KioskConfig.beaconName(context, key.substring("beacon_".length()), value);
            KioskService.publishTelemetrySoon(context);
            return null;
        }
        KioskConfig.edit(context).sensorOption(key, Sensors.cleanOption(key, value)).apply();
        KioskService.refreshSensorsSoon(context);
        return null;
    }

    private String buildAutomationsPage(String notice) {
        return buildAutomationsPage(notice, null, null, false);
    }

    private String buildAutomationsPage(String notice, String selectedId,
            Automations.Rule editing, boolean detailPage) {
        return buildAutomationsPage(notice, selectedId, editing, detailPage, null, null);
    }

    private String buildAutomationsPage(String notice, String selectedId,
            Automations.Rule editing, boolean detailPage, String baseline, AutomationForm typed) {
        java.util.List<Automations.Rule> rules = KioskConfig.automationsOf(context);
        Automations.Rule rule = editing;
        if (rule == null) {
            Automations.Rule stored = Automations.find(rules, selectedId);
            rule = stored != null ? stored : rules.isEmpty() ? new Automations.Rule() : rules.get(0);
        }
        StringBuilder rows = new StringBuilder();
        for (Automations.Rule each : rules) {
            String id = escapeHtml(each.id);
            rows.append(navRow(linkRow("/automation?id=" + urlEncode(each.id), "automations",
                    each.name, Automations.sentence(each, Sensors.names(context)), null,
                    "<input type=\"checkbox\" class=\"sw\" id=\"automation-" + id
                            + "\" data-setting=\"automation_" + id + "\" aria-label=\""
                            + escapeHtml(each.name) + "\"" + (each.enabled ? " checked" : "") + ">",
                    stopsMarkAny(each.sensors())),
                    each.id, each.id.equals(rule.id)));
        }
        String nav = "<section class=\"card nav\"><div class=\"cardhead\"><h2>Automations</h2>"
                + "<span class=\"count\" data-sum=\"automations\">" + escapeHtml(automationsSummary())
                + "</span></div>"
                + (readyMadeSummary(context) == null ? ""
                        : "<ul class=\"list seg\">" + linkRow("/fleet?tab=alerts", "fleet",
                                ALERTS_READY, readyMadeSummary(context), null, "") + "</ul>")
                + (rows.length() == 0 ? "<p class=\"hint\">No automations yet.</p>"
                        : "<ul class=\"list seg\">" + rows + "</ul>")
                + "<div class=\"actions\"><a class=\"btn tonal\" href=\"/automation\">" + glyph("plus")
                + "Add an automation</a></div></section>";
        boolean fresh = rule.id.isEmpty();
        // One editor is tens of kilobytes, and every rule's at once would make the page megabytes
        // long.
        String detail = "<div class=\"pane\" data-id=\"" + escapeHtml(rule.id) + "\">"
                + automationEditor(rule, baseline, typed) + "</div>";
        return pageStart(!detailPage ? "Automations" : fresh ? "New automation" : "Edit automation",
                null, detailPage ? "/automations" : settingsAt("automations"))
                + (notice == null ? "" : noticeHtml(notice))
                + listDetail("automations", detailPage, nav, detail) + pageEnd();
    }

    private String buildAutomationPage(Automations.Rule rule, String notice) {
        return buildAutomationsPage(notice, rule.id, rule, true, null, null);
    }

    private String buildAutomationPage(Automations.Rule rule, String notice, String baseline,
            AutomationForm typed) {
        return buildAutomationsPage(notice, rule.id, rule, true, baseline, typed);
    }

    /** The browser's confirm() has no title. */
    private static String deleteQuestion(String name) {
        String quoted = "\"" + name + "\"";
        return "Delete " + quoted + "?\n\n" + quoted + " will be deleted.";
    }

    private static String removeQuestion(String name) {
        String quoted = "\"" + name + "\"";
        return "Remove " + quoted + "?\n\n" + quoted + " will be removed.";
    }

    private static final class AutomationForm {
        final Automations.Rule rule;
        final Map<String, String> form;
        final Map<Object, String> prefixes = new java.util.IdentityHashMap<>();

        AutomationForm(Automations.Rule rule, Map<String, String> form) {
            this.rule = rule;
            this.form = form;
        }

        String typed(Object part, String box) {
            String prefix = prefixes.get(part);
            return prefix == null ? null : form.get(prefix + "_" + box);
        }
    }

    private static final class EditorData {
        String sfx;
        org.json.JSONObject block;
        java.util.List<Cameras.Camera> cameras;
        java.util.List<Cameras.Group> groups;
        boolean anyCamera;
        boolean alertChannel;
        Map<String, String> values;
        java.util.Set<String> tagsRead;
        Map<String, String> beacons;
        AutomationForm typed;

        String shown(Object part, String box, String drawn) {
            String typedText = typed == null ? null : typed.typed(part, box);
            return typedText != null ? typedText : drawn;
        }
    }

    /**
     * Add, Remove, Move up and Move down are submit buttons that post the whole form, so the editor
     * works without scripting.
     */
    private String automationEditor(Automations.Rule rule, String baseline, AutomationForm typed) {
        boolean fresh = rule.id.isEmpty();
        Automations.Rule stored = Automations.find(KioskConfig.automationsOf(context), rule.id);
        if (baseline == null) {
            baseline = stored == null ? "" : Automations.baseline(stored);
        }
        EditorData data = new EditorData();
        data.sfx = "-" + (fresh ? "new" : escapeHtml(rule.id));
        data.block = KioskRuntimeState.sensors();
        data.cameras = KioskConfig.camerasOf(context);
        data.groups = KioskConfig.cameraGroupsOf(context);
        data.anyCamera = !data.cameras.isEmpty() || !data.groups.isEmpty();
        data.alertChannel = KioskConfig.alertsOf(context).anyChannel()
                && FleetServer.proStatus(context).pro;
        data.values = IntegrationRunner.sensorNames(KioskRuntimeState.integrations());
        data.tagsRead = KioskConfig.seenTags(context).keySet();
        data.beacons = Beacons.choices(context);
        data.typed = typed;
        java.util.List<Automations.When> whens = rule.whens;
        if (whens.isEmpty()) {
            Automations.When blank = new Automations.When();
            blank.then.add(new Automations.Step());
            whens = Collections.singletonList(blank);
        }
        int steps = 0;
        for (Automations.When when : whens) {
            steps += Math.max(1, when.then.size());
        }
        StringBuilder html = new StringBuilder();
        html.append("<form method=\"post\" action=\"/api/automations/save\" class=\"automation\" id=\"editor")
                .append(data.sfx).append("\"")
                // A draft drawn again from its form looks unedited in the browser: marked, so the
                // stats poll never swaps it for the stored rule (admin_stats.js editingIn).
                .append(typed == null ? "" : " data-draft=\"1\"").append(">")
                // Enter in a box submits with the form's first submit button, which would otherwise
                // be a Remove or a move: this hidden Save comes first.
                .append("<button type=\"submit\" class=\"enter\" tabindex=\"-1\" aria-hidden=\"true\">Save</button>")
                .append("<input type=\"hidden\" name=\"id\" value=\"").append(escapeHtml(rule.id)).append("\">")
                .append(baselineField(baseline))
                .append("<input type=\"hidden\" name=\"whens\" value=\"").append(whens.size()).append("\">")
                .append("<input type=\"hidden\" name=\"conditions\" value=\"")
                .append(rule.conditions.size()).append("\">")
                .append("<section class=\"card\">")
                .append(fieldWithId("a-name" + data.sfx, "text", "name", "Name", rule.name, "", null)
                        .replace(MACHINE_TEXT, ""))
                .append("</section>");
        for (int index = 0; index < whens.size(); index++) {
            if (index > 0) {
                html.append("<p class=\"or\">or</p>");
            }
            html.append(whenBlock(index, whens.get(index), whens.size(), steps, data));
        }
        if (whens.size() < Automations.MAX_WHENS && steps < Automations.MAX_STEPS) {
            html.append("<div class=\"or more\">or")
                    .append(addButton("add_when", "w" + whens.size() + data.sfx, "Add a When"))
                    .append("</div>");
        }
        html.append(ifCard(rule, data))
                .append("<div class=\"actions\">")
                .append("<button type=\"submit\" class=\"primary\">Save</button>")
                .append(fresh ? "" : "<button type=\"submit\" class=\"danger\""
                        + " formaction=\"/api/automations/delete\""
                        + " data-confirm=\"" + escapeHtml(removeQuestion(
                                stored == null ? rule.name : stored.name)) + "\">Remove</button>")
                .append("</div></form>");
        return html.toString();
    }

    /**
     * Not held up by a box the browser finds wrong, since removing that box's part must stay
     * possible.
     */
    private static String opButton(String op, String anchor, String classes, String label,
            String inner, boolean disabled) {
        return "<button type=\"submit\" name=\"op\" value=\"" + escapeHtml(op) + "\" formnovalidate"
                + " formaction=\"/api/automations/save#" + escapeHtml(anchor) + "\" class=\""
                + classes + "\" aria-label=\"" + escapeHtml(label) + "\""
                + (classes.startsWith("ib") ? " title=\"" + escapeHtml(label) + "\"" : "")
                + (disabled ? " disabled" : "") + ">" + inner + "</button>";
    }

    private static String opIcon(String op, String anchor, String glyphName, String label,
            boolean disabled) {
        return opButton(op, anchor, "ib", label, glyph(glyphName), disabled);
    }

    private static String addButton(String op, String anchor, String words) {
        return opButton(op, anchor, "text", words, glyph("plus") + escapeHtml(words), false);
    }

    private String whenBlock(int index, Automations.When when, int whenCount, int steps,
            EditorData data) {
        String prefix = "w" + index;
        java.util.List<Automations.Step> then = when.then;
        if (then.isEmpty()) {
            then = Collections.singletonList(new Automations.Step());
        }
        StringBuilder card = new StringBuilder();
        card.append("<section class=\"card when\" id=\"").append(prefix).append(data.sfx)
                .append("\" data-p=\"").append(prefix).append("\"><div class=\"cardhead\"><h2>")
                .append(glyph("bolt"))
                .append(whenCount > 1 && index == 0 ? "When (any of these)" : "When").append("</h2>");
        if (whenCount > 1) {
            card.append(opIcon("remove_when:" + index, "w" + Math.max(index - 1, 0) + data.sfx,
                    "minus", "Remove", false));
        }
        card.append("</div>")
                .append("<input type=\"hidden\" name=\"").append(prefix).append("_steps\" value=\"")
                .append(then.size()).append("\">")
                .append(triggerFields(prefix, when, data))
                .append("</section><section class=\"card gap\"><h2 class=\"part\">")
                .append(glyph("then")).append(then.size() > 1 ? "Then, in order" : "Then")
                .append("</h2>");
        for (int step = 0; step < then.size(); step++) {
            card.append(stepRow(index, step, then.get(step), then.size(), data));
        }
        if (then.size() < Automations.MAX_STEPS_PER_WHEN && steps < Automations.MAX_STEPS) {
            card.append("<div class=\"actions tight\">")
                    .append(addButton("add_action:" + index,
                            prefix + "-a" + then.size() + data.sfx, "Add an action"))
                    .append("</div>");
        }
        return card.append("</section>").toString();
    }

    private String triggerFields(String prefix, Automations.When when, EditorData data) {
        String sfx = data.sfx;
        // A chosen option is always drawn, so the stats poll never takes a fresh editor for one
        // being edited.
        String chosenSensor = when.sensor;
        if (chosenSensor.isEmpty()) {
            chosenSensor = available(data.block, "proximity") ? "proximity"
                    : firstAvailableSensor(data.block);
        }
        if (chosenSensor.isEmpty()) {
            chosenSensor = Automations.TIME;
        }
        StringBuilder sensorOptions = new StringBuilder();
        boolean offered = false;
        for (Sensors.Def def : Sensors.ALL) {
            if (Automations.EVENTS.containsKey(def.id) && available(data.block, def.id)) {
                offered |= def.id.equals(chosenSensor);
                sensorOptions.append(selectOption(def.id, def.name, chosenSensor));
            }
        }
        offered |= Automations.TIME.equals(chosenSensor);
        sensorOptions.append(selectOption(Automations.TIME, Automations.TIME_NAME, chosenSensor));
        if (data.anyCamera || Automations.CAMERAS.equals(when.sensor)) {
            offered |= Automations.CAMERAS.equals(chosenSensor);
            sensorOptions.append(selectOption(Automations.CAMERAS, Automations.CAMERAS_NAME,
                    chosenSensor));
        }
        for (Map.Entry<String, String> value : data.values.entrySet()) {
            java.util.List<Automations.Event> list = Automations.events(value.getKey());
            if (list != null && !list.isEmpty()) {
                offered |= value.getKey().equals(chosenSensor);
                sensorOptions.append(selectOption(value.getKey(), value.getValue(), chosenSensor));
            }
        }
        if (!offered) {
            // A rule on a sensor this device lacks keeps it: saving the rule must not move it to
            // the first sensor of the menu.
            sensorOptions.append(selectOption(chosenSensor, missingName(chosenSensor),
                    chosenSensor));
        }
        java.util.List<Automations.Event> list = Automations.events(chosenSensor);
        if (list == null) {
            list = Collections.emptyList();
        }
        // The chosen event, or the sensor's first: a form posted without scripting carries an event
        // even where the radio is hidden (label.radio.one).
        boolean known = false;
        for (Automations.Event event : list) {
            known |= event.id.equals(when.event);
        }
        boolean camera = Automations.CAMERAS.equals(chosenSensor);
        boolean level = false, at = false, holds = false, tag = false, text = false, cools = false;
        String one_ = list.size() == 1 ? " one" : "";
        StringBuilder events = new StringBuilder("<div class=\"radios events\" data-sensor=\"")
                .append(escapeHtml(chosenSensor)).append("\" role=\"radiogroup\" aria-label=\"")
                .append("Events\">");
        for (int index = 0; index < list.size(); index++) {
            Automations.Event event = list.get(index);
            boolean checked = known ? event.id.equals(when.event) : index == 0;
            level |= event.levelUnit != null && !Automations.TIME_UNIT.equals(event.levelUnit);
            at |= Automations.TIME_UNIT.equals(event.levelUnit);
            holds |= event.holds;
            tag |= event.oneShot && !camera;
            text |= event.matches && !event.oneShot;
            cools |= Automations.cools(event);
            events.append("<label class=\"radio").append(one_).append("\"><input type=\"radio\" name=\"")
                    .append(prefix).append("_event_").append(escapeHtml(chosenSensor))
                    .append("\" value=\"").append(event.id).append("\"")
                    .append(checked ? " checked" : "")
                    .append(event.levelUnit == null ? "" : " data-level=\""
                            + escapeHtml(event.levelUnit) + "\"")
                    .append(" data-holds=\"").append(event.holds ? "1" : "")
                    .append("\" data-tag=\"").append(event.oneShot ? "1" : "")
                    .append("\" data-camera=\"").append(camera ? "1" : "")
                    .append("\" data-text=\"").append(event.matches && !event.oneShot ? "1" : "")
                    .append("\"").append(coolsAttributes(event)).append(">")
                    .append(escapeHtml(event.label)).append("</label>");
        }
        events.append("</div>");
        String id = "a-" + prefix + "-";
        StringBuilder html = new StringBuilder("<div class=\"menurow\">")
                .append(selectField(id + "sensor" + sfx, prefix + "_sensor", "Sensor", null,
                        sensorOptions.toString(), null))
                .append(chooseButton("sensor:" + prefix.substring(1), prefix + sfx))
                .append("</div>")
                .append(stopsNote(chosenSensor))
                .append(events);
        if (level) {
            html.append(fieldWithId(id + "level" + sfx, "number", prefix + "_level", "Level",
                    data.shown(when, "level",
                            Double.isNaN(when.level) ? "" : Automations.number(when.level)),
                    " step=\"any\"", null));
        }
        if (at) {
            html.append(fieldWithId(id + "at" + sfx, "time", prefix + "_at", "At",
                    data.shown(when, "at", Automations.TIME.equals(when.sensor)
                            && !Double.isNaN(when.level)
                            ? Automations.clock((int) when.level) : "07:00"), "", null));
        }
        if (holds) {
            html.append(fieldWithId(id + "minutes" + sfx, "number", prefix + "_minutes",
                    "For (minutes)", data.shown(when, "minutes",
                            when.minutes == 0 ? "" : Integer.toString(when.minutes)),
                    " min=\"0\" max=\"" + Automations.MAX_MINUTES + "\"", null));
        }
        if (tag) {
            StringBuilder tags = new StringBuilder(selectOption("", "Any tag", when.match));
            for (String seen : data.tagsRead) {
                tags.append(selectOption(seen, seen, when.match));
            }
            if (!when.match.isEmpty() && !data.tagsRead.contains(when.match)) {
                tags.append(selectOption(when.match, when.match, when.match));
            }
            html.append(selectField(id + "tag" + sfx, prefix + "_tag", "Tag", null,
                    tags.toString(), null));
        }
        if (text) {
            html.append(fieldWithId(id + "text" + sfx, "text", prefix + "_match_text", "Text",
                    Integrations.isSensorId(when.sensor) ? when.match : "", "",
                    "Upper and lower case count the same.").replace(MACHINE_TEXT, ""));
        }
        if (Automations.BEACONS.equals(chosenSensor)) {
            html.append(selectField(id + "beacon" + sfx, prefix + "_beacon", "Beacon", null,
                    beaconOptions(data.beacons,
                            Automations.BEACONS.equals(when.sensor) ? when.match : ""), null));
        }
        if (camera) {
            html.append(selectField(id + "camera" + sfx, prefix + "_camera_tag",
                    "Camera or group", null, cameraOptions(data.cameras, data.groups,
                            Automations.CAMERAS.equals(when.sensor) ? when.match : ""), null));
        }
        if (cools) {
            html.append(fieldWithId(id + "cooldown" + sfx, "number", prefix + "_cooldown",
                    "Not again within (seconds)",
                    data.shown(when, "cooldown", Integer.toString(when.cooldown)),
                    " min=\"0\" max=\"" + Automations.MAX_COOLDOWN + "\"", null));
        }
        return html.toString();
    }

    private static String chooseButton(String op, String anchor) {
        return opButton(op, anchor, "choose", "Choose", "Choose", false);
    }

    private static boolean available(org.json.JSONObject block, String sensorId) {
        org.json.JSONObject one = block.optJSONObject(sensorId);
        return one != null && one.optBoolean("available");
    }

    private static String missingName(String sensor) {
        Sensors.Def missing = Sensors.byId(sensor);
        return (missing == null ? sensor : missing.name) + " (not on this device)";
    }

    private String stepRow(int whenIndex, int index, Automations.Step step, int count,
            EditorData data) {
        String prefix = "w" + whenIndex + "_a" + index;
        String row = "w" + whenIndex + "-a";
        String id = "a-" + prefix + "-";
        String sfx = data.sfx;
        String chosenAction = step.action.isEmpty() ? "display_on" : step.action;
        StringBuilder actionOptions = new StringBuilder();
        for (Automations.Action action : Automations.ACTIONS) {
            boolean camera = action.id.equals("camera");
            if (camera && !data.anyCamera && !camera(chosenAction)) {
                continue;
            }
            if (action.id.equals("alert") && !data.alertChannel && !"alert".equals(chosenAction)) {
                continue;
            }
            actionOptions.append(selectOption(action.id, action.label, chosenAction));
        }
        Automations.Action chosen = Automations.action(chosenAction);
        boolean waiting = Automations.waits(chosenAction);
        boolean cameraAction = camera(chosenAction);
        boolean shows = Automations.shows(chosenAction);
        StringBuilder html = new StringBuilder();
        html.append("<div class=\"step").append(count > 1 ? " moving" : "").append("\" id=\"")
                .append(row).append(index).append(sfx)
                .append("\" data-p=\"").append(prefix).append("\"><div class=\"menurow\">")
                .append(selectField(id + "action" + sfx, prefix + "_action", "Action", null,
                        actionOptions.toString(), null))
                .append(chooseButton("action:" + whenIndex + ":" + index, row + index + sfx))
                .append("</div>");
        if (chosen != null && chosen.argumentLabel != null && !cameraAction) {
            boolean address = chosenAction.equals("play_sound") || chosenAction.equals("open_page")
                    || chosenAction.equals("call_url");
            boolean words = chosenAction.equals("say") || chosenAction.equals("popup");
            String argument = fieldWithId(id + "argument" + sfx, "text", prefix + "_argument",
                    chosen.argumentLabel, step.argument, address ? " inputmode=\"url\"" : "", null);
            html.append(words ? argument.replace(MACHINE_TEXT, "") : argument);
        }
        if (cameraAction) {
            html.append(selectField(id + "target" + sfx, prefix + "_target", "Camera or group",
                    null, cameraOptions(data.cameras, data.groups,
                            camera(step.action) ? step.argument : ""), null))
                    .append(selectField(id + "show" + sfx, prefix + "_show", "Show as", null,
                            selectOption(Automations.SHOW_POPUP, "Pop-up", step.show)
                                    + selectOption(Automations.SHOW_FULLSCREEN, "Full screen",
                                            step.show), null));
        }
        if (waiting || shows) {
            html.append(fieldWithId(id + "seconds" + sfx, "number", prefix + "_seconds",
                    waiting ? "Seconds" : "For (seconds, 0 = until touched or closed)",
                    data.shown(step, "seconds", Integer.toString(step.seconds)), waiting
                            ? " min=\"" + Automations.MIN_WAIT + "\" max=\"" + Automations.MAX_WAIT + "\""
                            : " min=\"0\" max=\"" + Popup.MAX_SECONDS + "\"", null)
                    .replace("<div class=\"field\">", "<div class=\"field" + (waiting ? " wait" : "")
                            + "\"><span class=\"lead\">" + glyph("timer") + "</span>"));
        }
        if (shows) {
            html.append(switchRow(id + "chime" + sfx, "Chime",
                    " name=\"" + prefix + "_chime\" value=\"1\"", step.chime));
        }
        if (count > 1) {
            String op = whenIndex + ":" + index;
            html.append("<div class=\"moves\">")
                    .append(opIcon("up:" + op, row + (index - 1) + sfx, "arrow_up", "Move up",
                            index == 0))
                    .append(opIcon("down:" + op, row + (index + 1) + sfx, "arrow_down",
                            "Move down", index == count - 1))
                    .append(opIcon("remove_action:" + op, row + Math.max(index - 1, 0) + sfx,
                            "minus", "Remove", false))
                    .append("</div>");
        }
        return html.append("</div>").toString();
    }

    private String ifCard(Automations.Rule rule, EditorData data) {
        int count = rule.conditions.size();
        StringBuilder card = new StringBuilder();
        card.append("<section class=\"card gap\" id=\"if").append(data.sfx).append("\"><h2 class=\"part\">")
                .append(glyph("if")).append("If</h2>");
        if (count > 1) {
            card.append("<div class=\"radios join\" role=\"radiogroup\" aria-label=\"If\">")
                    .append("<label class=\"radio\"><input type=\"radio\" name=\"if_any\" value=\"0\"")
                    .append(rule.anyCondition ? "" : " checked").append(">All of these</label>")
                    .append("<label class=\"radio\"><input type=\"radio\" name=\"if_any\" value=\"1\"")
                    .append(rule.anyCondition ? " checked" : "").append(">Any of these</label>")
                    .append("</div>");
        }
        for (int index = 0; index < count; index++) {
            card.append(conditionRow(index, rule.conditions.get(index), data));
        }
        if (count < Automations.MAX_CONDITIONS) {
            card.append("<div class=\"actions tight\">")
                    .append(addButton("add_condition", "c" + count + data.sfx,
                            "Add a condition"))
                    .append("</div>");
        }
        return card.append("</section>").toString();
    }

    private static final String[] DAY_CHIPS = {"Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"};

    private String conditionRow(int index, Automations.Condition condition, EditorData data) {
        String prefix = "c" + index;
        String id = "a-" + prefix + "-";
        String sfx = data.sfx;
        String chosen = condition.sensor.isEmpty() ? Automations.TIME : condition.sensor;
        StringBuilder sensorOptions = new StringBuilder(
                selectOption(Automations.TIME, Automations.TIME_NAME, chosen));
        boolean offered = Automations.TIME.equals(chosen);
        Map<String, String> sensors = new java.util.LinkedHashMap<>();
        for (Sensors.Def def : Sensors.ALL) {
            if (Automations.EVENTS.containsKey(def.id) && available(data.block, def.id)) {
                sensors.put(def.id, def.name);
            }
        }
        sensors.putAll(data.values);
        for (Map.Entry<String, String> sensor : sensors.entrySet()) {
            if (!stateEvents(sensor.getKey()).isEmpty()) {
                offered |= sensor.getKey().equals(chosen);
                sensorOptions.append(selectOption(sensor.getKey(), sensor.getValue(), chosen));
            }
        }
        if (!offered) {
            sensorOptions.append(selectOption(chosen, missingName(chosen), chosen));
        }
        StringBuilder html = new StringBuilder("<div class=\"cond\" id=\"").append(prefix)
                .append(sfx).append("\" data-p=\"").append(prefix).append("\">")
                .append("<div class=\"condhead\">")
                .append(selectField(id + "sensor" + sfx, prefix + "_sensor", "Sensor", null,
                        sensorOptions.toString(), null))
                .append(chooseButton("csensor:" + index, prefix + sfx))
                .append(opIcon("remove_condition:" + index, "if" + sfx, "minus", "Remove", false))
                .append("</div>");
        if (Automations.TIME.equals(chosen)) {
            StringBuilder days = new StringBuilder();
            for (int day = 1; day <= 7; day++) {
                boolean on = (condition.days & 1 << (day - 1)) != 0;
                days.append("<label class=\"fchip\"><input type=\"checkbox\" name=\"").append(prefix)
                        .append("_day_").append(day).append("\" value=\"1\"")
                        .append(on ? " checked" : "").append(">").append(glyph("check"))
                        .append("<span>").append(DAY_CHIPS[day - 1]).append("</span></label>");
            }
            return html.append("<div class=\"two\">")
                    .append(fieldWithId(id + "from" + sfx, "time", prefix + "_from", "From",
                            data.shown(condition, "from", condition.timed()
                                    ? Automations.clock(condition.from) : ""), "", null))
                    .append(fieldWithId(id + "to" + sfx, "time", prefix + "_to", "To",
                            data.shown(condition, "to", condition.timed()
                                    ? Automations.clock(condition.to) : ""), "", null))
                    .append("</div><div class=\"days\" role=\"group\" aria-label=\"Days\">")
                    .append(days).append("</div></div>").toString();
        }
        java.util.List<Automations.Event> states = stateEvents(chosen);
        boolean known = false;
        for (Automations.Event event : states) {
            known |= event.id.equals(condition.state);
        }
        boolean integration = Integrations.isSensorId(chosen);
        String valueName = sensors.containsKey(chosen) ? sensors.get(chosen) : chosen;
        boolean level = false, text = false;
        String one_ = states.size() == 1 ? " one" : "";
        html.append("<div class=\"radios events\" data-sensor=\"").append(escapeHtml(chosen))
                .append("\" role=\"radiogroup\" aria-label=\"States\">");
        for (int at = 0; at < states.size(); at++) {
            Automations.Event event = states.get(at);
            boolean checked = known ? event.id.equals(condition.state) : at == 0;
            level |= event.levelUnit != null;
            text |= event.matches;
            html.append("<label class=\"radio").append(one_).append("\"><input type=\"radio\" name=\"")
                    .append(prefix).append("_state_").append(escapeHtml(chosen))
                    .append("\" value=\"").append(event.id).append("\"")
                    .append(checked ? " checked" : "")
                    .append(event.levelUnit == null ? "" : " data-level=\""
                            + escapeHtml(event.levelUnit) + "\"")
                    .append(" data-text=\"").append(event.matches ? "1" : "").append("\">")
                    .append(escapeHtml(integration ? valueName + " " + event.stateLabel
                            : event.stateLabel))
                    .append("</label>");
        }
        html.append("</div>");
        if (level) {
            html.append(fieldWithId(id + "level" + sfx, "number", prefix + "_level", "Level",
                    data.shown(condition, "level", Double.isNaN(condition.level) ? ""
                            : Automations.number(condition.level)),
                    " step=\"any\"", null));
        }
        if (text) {
            html.append(fieldWithId(id + "text" + sfx, "text", prefix + "_text", "Text",
                    condition.match, "", "Upper and lower case count the same.")
                    .replace(MACHINE_TEXT, ""));
        }
        if (Automations.BEACONS.equals(chosen)) {
            html.append(selectField(id + "beacon" + sfx, prefix + "_beacon", "Beacon", null,
                    beaconOptions(data.beacons,
                            Automations.BEACONS.equals(condition.sensor) ? condition.match : ""),
                    null));
        }
        return html.append("</div>").toString();
    }

    private static String beaconOptions(Map<String, String> beacons, String match) {
        StringBuilder options = new StringBuilder(selectOption("", Automations.ANY_BEACON, match));
        for (Map.Entry<String, String> beacon : beacons.entrySet()) {
            options.append(selectOption(beacon.getKey(), beacon.getValue(), match));
        }
        if (!match.isEmpty() && !beacons.containsKey(match)) {
            options.append(selectOption(match,
                    Automations.beaconName(match, Collections.<String, String>emptyMap()), match));
        }
        return options.toString();
    }

    private static java.util.List<Automations.Event> stateEvents(String sensor) {
        java.util.List<Automations.Event> states = new java.util.ArrayList<>();
        java.util.List<Automations.Event> list = Automations.events(sensor);
        for (Automations.Event event : list == null
                ? Collections.<Automations.Event>emptyList() : list) {
            if (Automations.conditionEvent(event)) {
                states.add(event);
            }
        }
        return states;
    }

    private static boolean choose(AutomationForm draft, String op) {
        String[] parts = op.split(":", -1);
        boolean kind = parts[0].equals("sensor") || parts[0].equals("csensor")
                || parts[0].equals("action");
        for (int part = 1; part < parts.length; part++) {
            if (!parts[part].matches("\\d{1,2}")) {
                return kind;
            }
        }
        if (parts[0].equals("action")) {
            if (parts.length == 3 && Integer.parseInt(parts[1]) < draft.rule.whens.size()) {
                java.util.List<Automations.Step> then =
                        draft.rule.whens.get(Integer.parseInt(parts[1])).then;
                int index = Integer.parseInt(parts[2]);
                if (index < then.size()) {
                    Automations.Step step = then.get(index);
                    step.argument = "";
                    step.seconds = Popup.DEFAULT_SECONDS;
                    step.chime = false;
                    step.show = Automations.SHOW_POPUP;
                    draft.prefixes.remove(step);
                }
            }
            return true;
        }
        if (parts.length != 2) {
            return kind;
        }
        int index = Integer.parseInt(parts[1]);
        if (parts[0].equals("sensor")) {
            if (index < draft.rule.whens.size()) {
                Automations.When when = draft.rule.whens.get(index);
                java.util.List<Automations.Event> list = Automations.events(when.sensor);
                Automations.Event first = list == null || list.isEmpty() ? null : list.get(0);
                when.event = first == null ? "" : first.id;
                when.level = Double.NaN;
                when.minutes = 0;
                when.match = "";
                when.cooldown = Automations.defaultCooldown(first);
                draft.prefixes.remove(when);
            }
            return true;
        }
        if (parts[0].equals("csensor")) {
            if (index < draft.rule.conditions.size()) {
                Automations.Condition condition = draft.rule.conditions.get(index);
                java.util.List<Automations.Event> states = stateEvents(condition.sensor);
                condition.state = states.isEmpty() ? "" : states.get(0).id;
                condition.level = Double.NaN;
                condition.match = "";
                condition.from = -1;
                condition.to = -1;
                condition.days = Automations.ALL_DAYS;
                draft.prefixes.remove(condition);
            }
            return true;
        }
        return false;
    }

    private static String coolsAttributes(Automations.Event event) {
        return Automations.cools(event) ? " data-cools=\"1\" data-cooldown=\""
                + Automations.defaultCooldown(event) + "\"" : "";
    }

    private static boolean camera(String action) {
        return "camera".equals(action);
    }

    private static String cameraOptions(java.util.List<Cameras.Camera> cameras,
            java.util.List<Cameras.Group> groups, String chosen) {
        StringBuilder options = new StringBuilder();
        boolean found = false;
        for (Cameras.Camera camera : cameras) {
            options.append(selectOption(camera.name, camera.name, chosen));
            found |= camera.name.equalsIgnoreCase(chosen);
        }
        for (Cameras.Group group : groups) {
            options.append(selectOption(group.name, group.name + " (group)", chosen));
            found |= group.name.equalsIgnoreCase(chosen);
        }
        if (!chosen.isEmpty() && !found) {
            // Removed since: kept, so saving the rule does not move it to another camera.
            options.append(selectOption(chosen, chosen + " (gone)", chosen));
        }
        return options.toString();
    }

    private static double timeLevel(String typed) {
        int minutes = Automations.minutesOf(typed);
        return minutes < 0 || minutes >= 24 * 60 ? Double.NaN : minutes;
    }

    private static String firstAvailableSensor(org.json.JSONObject block) {
        for (Sensors.Def def : Sensors.ALL) {
            org.json.JSONObject one = block.optJSONObject(def.id);
            if (Automations.EVENTS.containsKey(def.id) && one != null
                    && one.optBoolean("available")) {
                return def.id;
            }
        }
        return "";
    }

    private String stopsNote(String chosen) {
        return !KioskService.stopsWhileAsleep(context, chosen) ? ""
                : "<ul class=\"list stopsnote\">"
                        + listRow("asleep_off", "Not running while the display is off", null,
                                "The black film keeps the automation running", null, "", false)
                        + "</ul>";
    }


    private void writeJson(OutputStream output, int status, JSONObject document)
            throws IOException {
        writeResponse(output, status, "application/json", bytes(document.toString()));
    }

    private void refuseJson(OutputStream output, String detail) throws IOException {
        writeResponse(output, 400, "application/json", bytes("{\"status\":\"rejected\","
                + "\"detail\":" + JSONObject.quote(detail) + "}"));
    }

    private JSONObject jsonBody(Map<String, String> headers, byte[] body, OutputStream output)
            throws IOException {
        if (!headers.getOrDefault("content-type", "").contains("application/json")) {
            refuseJson(output, "send the document as application/json");
            return null;
        }
        try {
            return new JSONObject(new String(body, StandardCharsets.UTF_8));
        } catch (JSONException malformed) {
            refuseJson(output, "malformed json");
            return null;
        }
    }

    private JSONObject automationsDocument() {
        JSONObject document = new JSONObject();
        try {
            document.put("rules", Automations.toJson(KioskConfig.automationsOf(context)));
            document.put("deleted", new org.json.JSONArray(KioskConfig.automationsDeleted(context)));
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
        return document;
    }

    private void replaceAutomations(Map<String, String> headers, byte[] body, OutputStream output)
            throws IOException {
        JSONObject document = jsonBody(headers, body, output);
        if (document == null) {
            return;
        }
        org.json.JSONArray array = document.optJSONArray("rules");
        if (array == null) {
            refuseJson(output, "the document needs a rules array");
            return;
        }
        if (array.length() > Automations.MAX_RULES) {
            refuseJson(output, "at most " + Automations.MAX_RULES + " automations");
            return;
        }
        java.util.List<Automations.Rule> rules = new java.util.ArrayList<>();
        for (int index = 0; index < array.length(); index++) {
            JSONObject one = array.optJSONObject(index);
            if (one == null) {
                refuseJson(output, "rule " + (index + 1) + " is not an object");
                return;
            }
            rules.add(Automations.parseRule(one));
        }
        synchronized (Automations.STORE) {
            java.util.Set<String> ids = new java.util.HashSet<>();
            for (Automations.Rule rule : rules) {
                if (rule.id.isEmpty() || !ids.add(rule.id)) {
                    rule.id = Automations.newId(rules);
                    ids.add(rule.id);
                }
                String problem = Automations.validate(rule, Sensors.names(context));
                if (problem != null) {
                    refuseJson(output, "\"" + rule.name + "\": " + problem);
                    return;
                }
            }
            String tooMuch = Automations.checkList(rules);
            if (tooMuch != null) {
                refuseJson(output, tooMuch);
                return;
            }
            KioskConfig.storeAutomations(context, rules);
        }
        KioskService.refreshSensorsSoon(context);
        writeJson(output, 200, automationsDocument());
    }

    private void applySensorSettings(Map<String, String> headers, byte[] body,
            OutputStream output) throws IOException {
        JSONObject document = jsonBody(headers, body, output);
        if (document == null) {
            return;
        }
        Map<String, String> values = new java.util.LinkedHashMap<>();
        JSONObject shared = document.optJSONObject("shared");
        java.util.Iterator<String> keys = shared == null ? null : shared.keys();
        while (keys != null && keys.hasNext()) {
            String key = keys.next();
            if (key.startsWith("beacon_")) {
                refuseJson(output, "beacon names go through /api/beacons/names");
                return;
            }
            if (!SensorSettings.shared(key)) {
                refuseJson(output, key + " belongs to this panel alone");
                return;
            }
            JSONObject one = shared.optJSONObject(key);
            Object value = one == null ? null : one.opt("value");
            if (!(value instanceof String)) {
                refuseJson(output, key + " needs {\"value\": \"...\"}");
                return;
            }
            String problem = Sensors.checkOption(key, (String) value);
            if (problem != null) {
                refuseJson(output, key + ": " + problem);
                return;
            }
            values.put(key, Sensors.cleanOption(key, (String) value));
        }
        Map<String, Boolean> switchesWanted = new java.util.LinkedHashMap<>();
        JSONObject switches = document.optJSONObject("switches");
        java.util.Iterator<String> ids = switches == null ? null : switches.keys();
        while (ids != null && ids.hasNext()) {
            String id = ids.next();
            JSONObject one = switches.optJSONObject(id);
            Object on = one == null ? null : one.opt("on");
            if (!(on instanceof Boolean)) {
                refuseJson(output, id + " needs {\"on\": true} or {\"on\": false}");
                return;
            }
            Sensors.Def def = Sensors.byId(id);
            // Against the switch as it stands: the panel's own values are on with nothing stored,
            // and a stored-or-false default would misread them.
            if (def != null && (Boolean) on == Sensors.enabled(context, def)) {
                continue;
            }
            String problem = kioskService.sensorSwitchProblem(id, (Boolean) on);
            if (problem != null) {
                refuseJson(output, problem);
                return;
            }
            switchesWanted.put(id, (Boolean) on);
        }
        KioskConfig.Editor editor = KioskConfig.edit(context);
        for (Map.Entry<String, String> value : values.entrySet()) {
            editor.sensorOption(value.getKey(), value.getValue());
        }
        for (Map.Entry<String, Boolean> wanted : switchesWanted.entrySet()) {
            editor.sensorEnabled(wanted.getKey(), wanted.getValue());
        }
        editor.apply();
        KioskService.refreshSensorsSoon(context);
        writeJson(output, 200, KioskConfig.sensorSettingsDocument(context));
    }

    private static final int MAX_BEACON_NAMES = 200;

    private void applyBeaconNames(Map<String, String> headers, byte[] body, OutputStream output)
            throws IOException {
        JSONObject document = jsonBody(headers, body, output);
        if (document == null) {
            return;
        }
        org.json.JSONArray names = document.optJSONArray("names");
        if (names == null) {
            refuseJson(output, "the document needs a names array");
            return;
        }
        if (names.length() > MAX_BEACON_NAMES) {
            refuseJson(output, "at most " + MAX_BEACON_NAMES + " names in one document");
            return;
        }
        Map<String, String> wanted = new java.util.LinkedHashMap<>();
        for (int index = 0; index < names.length(); index++) {
            JSONObject one = names.optJSONObject(index);
            String id = one == null ? "" : one.optString("id", "");
            if (id.isEmpty()) {
                refuseJson(output, "name " + (index + 1) + " needs an id");
                return;
            }
            String name = one.optString("name", "");
            String problem = Sensors.checkBeaconName(id, name);
            if (problem != null) {
                refuseJson(output, id + ": " + problem);
                return;
            }
            wanted.put(id, name);
        }
        for (Map.Entry<String, String> name : wanted.entrySet()) {
            KioskConfig.beaconName(context, name.getKey(), name.getValue());
        }
        KioskService.publishTelemetrySoon(context);
        writeResponse(output, 200, "application/json",
                bytes(KioskConfig.beaconNames(context).store()));
    }

    private void saveAutomation(Map<String, String> form, OutputStream output)
            throws IOException {
        java.util.List<Automations.Rule> rules = KioskConfig.automationsOf(context);
        String id = form.getOrDefault("id", "").trim();
        Automations.Rule existing = Automations.find(rules, id);
        if (!id.isEmpty() && existing == null) {
            // Saved from a page whose rule was deleted meanwhile: not brought back under a new id.
            writeResponse(output, 200, "text/html; charset=utf-8", bytes(
                    buildAutomationsPage("Not saved: that automation was deleted.")));
            return;
        }
        if (existing != null) {
            String stale = staleFormRefusal(form, Automations.baseline(existing));
            if (stale != null) {
                writeResponse(output, 200, "text/html; charset=utf-8",
                        bytes(buildAutomationPage(existing, stale)));
                return;
            }
        }
        AutomationForm draft = readAutomationForm(form, existing);
        Automations.Rule rule = draft.rule;
        // The baseline goes on with the draft, so the Save at the end is still judged against the
        // rule as it was when the page loaded.
        String baseline = form.getOrDefault("baseline", "");
        String op = form.getOrDefault("op", "");
        if (!op.isEmpty()) {
            if (!choose(draft, op)) {
                Automations.applyOp(rule, op);
            }
            writeResponse(output, 200, "text/html; charset=utf-8",
                    bytes(buildAutomationPage(rule, null, baseline, draft)));
            return;
        }
        String problem = Automations.validate(rule, Sensors.names(context));
        if (problem != null) {
            writeResponse(output, 200, "text/html; charset=utf-8", bytes(buildAutomationPage(
                    rule, "Not saved: " + problem + ".", baseline, draft)));
            return;
        }
        synchronized (Automations.STORE) {
            rules = KioskConfig.automationsOf(context);
            existing = Automations.find(rules, id);
            if (existing == null) {
                // The cap judged under the lock, so two adds at once cannot pass it together.
                if (rules.size() >= Automations.MAX_RULES) {
                    writeResponse(output, 200, "text/html; charset=utf-8", bytes(
                            buildAutomationPage(rule, "Not saved: there are already "
                                    + Automations.MAX_RULES + " automations.", baseline, draft)));
                    return;
                }
                rule.id = Automations.newId(rules);
                rules.add(rule);
            } else {
                // The switch beside the editor may have been flipped meanwhile: the stored state
                // stands, the editor never carried it.
                rule.enabled = existing.enabled;
                rules.set(rules.indexOf(existing), rule);
            }
            String tooMuch = Automations.checkList(rules);
            if (tooMuch != null) {
                if (existing == null) {
                    rule.id = "";
                }
                writeResponse(output, 200, "text/html; charset=utf-8", bytes(buildAutomationPage(
                        rule, "Not saved: " + tooMuch + ".", baseline, draft)));
                return;
            }
            KioskConfig.storeAutomations(context, rules);
        }
        KioskService.refreshSensorsSoon(context);
        writeResponse(output, 303, "text/plain", bytes("saved"),
                Collections.singletonMap("Location", "/automations?id=" + rule.id));
    }

    /** A count is read one past its limit at most, so validate can name the limit. */
    private static AutomationForm readAutomationForm(Map<String, String> form,
            Automations.Rule existing) {
        Automations.Rule rule = new Automations.Rule();
        if (existing != null) {
            rule.id = existing.id;
            rule.enabled = existing.enabled;
            rule.changedAt = existing.changedAt;
        }
        rule.name = form.getOrDefault("name", "");
        AutomationForm draft = new AutomationForm(rule, form);
        int whens = formCount(form, "whens", Automations.MAX_WHENS);
        for (int index = 0; index < whens; index++) {
            String prefix = "w" + index;
            Automations.When when = readWhen(form, prefix);
            draft.prefixes.put(when, prefix);
            int steps = formCount(form, prefix + "_steps", Automations.MAX_STEPS_PER_WHEN);
            for (int step = 0; step < steps; step++) {
                String stepPrefix = prefix + "_a" + step;
                Automations.Step read = readStep(form, stepPrefix);
                draft.prefixes.put(read, stepPrefix);
                when.then.add(read);
            }
            rule.whens.add(when);
        }
        int conditions = formCount(form, "conditions", Automations.MAX_CONDITIONS);
        for (int index = 0; index < conditions; index++) {
            String prefix = "c" + index;
            Automations.Condition condition = readCondition(form, prefix);
            draft.prefixes.put(condition, prefix);
            rule.conditions.add(condition);
        }
        rule.anyCondition = "1".equals(form.get("if_any"));
        return draft;
    }

    private static int formCount(Map<String, String> form, String key, int limit) {
        String text = form.getOrDefault(key, "").trim();
        return text.matches("\\d{1,3}") ? Math.min(Integer.parseInt(text), limit + 1) : 0;
    }

    private static Automations.When readWhen(Map<String, String> form, String prefix) {
        Automations.When when = new Automations.When();
        when.sensor = form.getOrDefault(prefix + "_sensor", "");
        when.event = form.getOrDefault(prefix + "_event_" + when.sensor, "");
        when.level = Automations.TIME.equals(when.sensor)
                ? timeLevel(form.get(prefix + "_at")) : parseLevel(form.get(prefix + "_level"));
        when.minutes = parseMinutes(form.get(prefix + "_minutes"));
        when.match = (Automations.CAMERAS.equals(when.sensor)
                ? form.getOrDefault(prefix + "_camera_tag", "")
                : Automations.BEACONS.equals(when.sensor)
                        ? form.getOrDefault(prefix + "_beacon", "")
                : Integrations.isSensorId(when.sensor)
                        ? form.getOrDefault(prefix + "_match_text", "")
                        : form.getOrDefault(prefix + "_tag", "")).trim();
        String cooldown = form.getOrDefault(prefix + "_cooldown", "").trim();
        when.cooldown = cooldown.isEmpty() ? 0 : cooldown.matches("\\d{1,5}")
                ? Integer.parseInt(cooldown) : -1;
        return when;
    }

    private static Automations.Step readStep(Map<String, String> form, String prefix) {
        Automations.Step step = new Automations.Step();
        step.action = form.getOrDefault(prefix + "_action", "");
        step.argument = camera(step.action) ? form.getOrDefault(prefix + "_target", "")
                : form.getOrDefault(prefix + "_argument", "");
        String seconds = form.getOrDefault(prefix + "_seconds", "").trim();
        step.seconds = seconds.isEmpty() ? Popup.DEFAULT_SECONDS : seconds.matches("\\d{1,4}")
                ? Integer.parseInt(seconds) : -1;
        step.chime = isTrue(form.getOrDefault(prefix + "_chime", "0"));
        step.show = form.getOrDefault(prefix + "_show", Automations.SHOW_POPUP);
        return step;
    }

    private static Automations.Condition readCondition(Map<String, String> form, String prefix) {
        Automations.Condition condition = new Automations.Condition();
        condition.sensor = form.getOrDefault(prefix + "_sensor", "");
        if (Automations.TIME.equals(condition.sensor)) {
            condition.from = conditionTime(form.get(prefix + "_from"));
            condition.to = conditionTime(form.get(prefix + "_to"));
            condition.days = 0;
            for (int day = 1; day <= 7; day++) {
                if (isTrue(form.getOrDefault(prefix + "_day_" + day, "0"))) {
                    condition.days |= 1 << (day - 1);
                }
            }
            return condition;
        }
        condition.state = form.getOrDefault(prefix + "_state_" + condition.sensor, "");
        condition.level = parseLevel(form.get(prefix + "_level"));
        condition.match = form.getOrDefault(Automations.BEACONS.equals(condition.sensor)
                ? prefix + "_beacon" : prefix + "_text", "").trim();
        return condition;
    }

    private static int conditionTime(String typed) {
        if (typed == null || typed.trim().isEmpty()) {
            return -1;
        }
        int minutes = Automations.minutesOf(typed);
        return minutes < 0 ? 24 * 60 + 1 : minutes;
    }

    private void deleteAutomation(Map<String, String> form, OutputStream output)
            throws IOException {
        synchronized (Automations.STORE) {
            java.util.List<Automations.Rule> rules = KioskConfig.automationsOf(context);
            Automations.Rule rule = Automations.find(rules, form.getOrDefault("id", "").trim());
            if (rule != null) {
                rules.remove(rule);
                KioskConfig.storeAutomations(context, rules);
                KioskService.refreshSensorsSoon(context);
            }
        }
        writeResponse(output, 303, "text/plain", bytes("deleted"),
                Collections.singletonMap("Location", "/automations"));
    }

    private static double parseLevel(String text) {
        if (text == null || text.trim().isEmpty()) {
            return Double.NaN;
        }
        try {
            return Double.parseDouble(text.trim());
        } catch (NumberFormatException notANumber) {
            return Double.NaN;
        }
    }

    private static int parseMinutes(String text) {
        if (text == null || text.trim().isEmpty()) {
            return 0;
        }
        return text.trim().matches("\\d{1,4}") ? Integer.parseInt(text.trim()) : -1;
    }

    private String buildStatsPage() {
        KioskConfig config = KioskConfig.load(context);
        return pageStart("System stats and log", null, settingsAt("backup"))
                + "<div class=\"two stats\"><section class=\"card\"><h2>System stats</h2>"
                + statsBody(config) + "</section>"
                + "<section class=\"card\"><h2>Log</h2>" + logBody() + "</section></div>"
                + pageEnd();
    }

    private void serveScreenshot(OutputStream output) throws IOException {
        KioskService.Screenshot shot = kioskService.captureScreen();
        if (shot.png == null) {
            writeResponse(output, 409, "application/json", bytes("{\"status\":\"rejected\","
                    + "\"detail\":" + JSONObject.quote(shot.problem) + "}"));
            return;
        }
        writeResponse(output, 200, "image/png", shot.png,
                Collections.singletonMap("Cache-Control", "no-store"));
    }

    private void serveFleetScreenshot(String panel, OutputStream output) throws IOException {
        java.util.Map<String, Object> member = FleetServer.memberById(context, panel);
        if (member == null) {
            writeResponse(output, 404, "application/json", bytes(rejectedJson(
                    "no panel with the id " + panel + " is in this fleet")));
            return;
        }
        FleetServer.Picture picture = FleetServer.screenshotOf(context, member);
        if (picture.jpeg == null) {
            writeResponse(output, 409, "application/json", bytes(rejectedJson(picture.problem)));
            return;
        }
        writeResponse(output, 200, "image/jpeg", picture.jpeg,
                Collections.singletonMap("Cache-Control", "no-store"));
    }

    private void serveFleetIdentify(String panel, OutputStream output) throws IOException {
        java.util.List<java.util.Map<String, Object>> asked = new java.util.ArrayList<>();
        if ("all".equals(panel)) {
            asked.addAll(FleetDocument.members(KioskConfig.fleetDocumentOf(context)));
        } else {
            java.util.Map<String, Object> member = FleetServer.memberById(context, panel);
            if (member != null) {
                asked.add(member);
            }
        }
        if (asked.isEmpty()) {
            writeResponse(output, 404, "application/json", bytes(rejectedJson("all".equals(panel)
                    ? "this panel is not in a fleet"
                    : "no panel with the id " + panel + " is in this fleet")));
            return;
        }
        String[] lines = new String[asked.size()];
        boolean[] refused = {false};
        java.util.List<Thread> calls = new java.util.ArrayList<>();
        for (int i = 0; i < asked.size(); i++) {
            java.util.Map<String, Object> member = asked.get(i);
            int at = i;
            Thread call = new Thread(() -> {
                String problem = FleetServer.identifyOn(context, member);
                String name = TinyJson.string(member, FleetDocument.NAME,
                        TinyJson.string(member, FleetDocument.ID, ""));
                synchronized (refused) {
                    refused[0] |= problem != null;
                    lines[at] = asked.size() == 1 ? (problem == null ? "" : problem)
                            : name + ": " + (problem == null ? "accepted" : problem);
                }
            }, "MuralisFleetIdentify");
            call.start();
            calls.add(call);
        }
        for (Thread call : calls) {
            try {
                call.join();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        JSONObject response = new JSONObject();
        try {
            response.put("status", refused[0] ? "rejected" : "accepted");
            response.put("detail", String.join("\n", lines));
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
        writeResponse(output, refused[0] ? 409 : 200, "application/json",
                bytes(response.toString()));
    }

    private static String rejectedJson(String detail) {
        return "{\"status\":\"rejected\",\"detail\":" + JSONObject.quote(detail) + "}";
    }

    private void serveSnapshot(OutputStream output) throws IOException {
        PanelCamera camera = kioskService.camera();
        byte[] jpeg = camera == null ? null : camera.snapshot();
        if (jpeg == null) {
            writeResponse(output, 503, "text/plain",
                    bytes(camera != null && camera.open() ? "No picture yet." : "The camera is off."));
            return;
        }
        writeResponse(output, 200, "image/jpeg", jpeg,
                Collections.singletonMap("Cache-Control", "no-store"));
    }

    private static final long STREAM_WRITE_MS = 10_000;

    /**
     * Each frame's write has its own deadline, or a viewer that stops reading would hold a worker
     * until TCP gives up.
     */
    private void serveStream(OutputStream output, java.net.Socket socket) throws IOException {
        PanelCamera camera = kioskService.camera();
        if (camera == null || !camera.open()) {
            writeResponse(output, 503, "text/plain", bytes("The camera is off."));
            return;
        }
        // Counted before the check, so requests arriving together cannot all pass it.
        if (camera.viewerJoined() > PanelCamera.MAX_VIEWERS) {
            camera.viewerLeft();
            writeResponse(output, 503, "text/plain", bytes("The stream has "
                    + PanelCamera.MAX_VIEWERS + " viewers already; close one first."),
                    Collections.singletonMap("Retry-After", "10"));
            return;
        }
        long shown = -1;
        java.util.concurrent.ScheduledFuture<?> writeDeadline = null;
        try {
            output.write(("HTTP/1.1 200 OK\r\nContent-Type: multipart/x-mixed-replace; "
                    + "boundary=frame\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            // Answered: a failure from here on ends the stream, never adds a 500 to it.
            answered.set(true);
            long waitingSinceMs = System.currentTimeMillis();
            while (camera.open()) {
                byte[] jpeg = camera.snapshot();
                long at = camera.lastFrameAtMs();
                if (jpeg == null || at == shown) {
                    if (System.currentTimeMillis() - waitingSinceMs > STREAM_STALL_MS) {
                        break;
                    }
                    Thread.sleep(50);
                    continue;
                }
                waitingSinceMs = System.currentTimeMillis();
                shown = at;
                // The deadline covers the write alone, so a gap between frames never closes a
                // healthy stream.
                writeDeadline = connectionDeadlines.schedule(() -> closeQuietly(socket),
                        STREAM_WRITE_MS, TimeUnit.MILLISECONDS);
                output.write(("--frame\r\nContent-Type: image/jpeg\r\nContent-Length: "
                        + jpeg.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                output.write(jpeg);
                output.write("\r\n".getBytes(StandardCharsets.US_ASCII));
                output.flush();
                writeDeadline.cancel(false);
                writeDeadline = null;
            }
        } catch (InterruptedException ended) {
            Thread.currentThread().interrupt();
        } finally {
            if (writeDeadline != null) {
                writeDeadline.cancel(false);
            }
            camera.viewerLeft();
        }
    }

    private String appVersionName() {
        try {
            String name = context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), 0).versionName;
            return name == null ? "" : name;
        } catch (android.content.pm.PackageManager.NameNotFoundException impossible) {
            return "";
        }
    }


    private String saveDashboardShows(String shows) {
        // A value outside the three is refused, as dashboard.show refuses it; the editor would
        // store the page.
        if (!KioskConfig.isDashboardShows(shows)) {
            return "Not saved: the choice must be page, app or cameras.";
        }
        if (shows.equals(KioskConfig.dashboardShowsOf(context))) {
            return null;
        }
        String refused = kioskService.setDashboardShows(shows);
        if (KioskCommandDispatcher.NO_APP_CHOSEN.equals(refused)) {
            return "Not saved: choose the app first, under App.";
        }
        if (KioskCommandDispatcher.NO_CAMERA_CHOSEN.equals(refused)) {
            return "Not saved: choose the cameras first, under Cameras.";
        }
        return refused == null ? null : "Not saved: " + refused + ".";
    }

    private static String wordOf(String shows) {
        for (String[] word : KioskCommandDispatcher.DASHBOARD_WORDS) {
            if (word[0].equals(shows)) {
                return word[1];
            }
        }
        return shows;
    }

    private String dashboardBody(KioskConfig config, String notice, String noticeSection) {
        String stored = KioskConfig.dashboardShowsOf(context);
        String chosenApp = KioskConfig.chosenAppOf(context);
        String chosenCameras = KioskConfig.dashboardCamerasOf(context);
        boolean offerCameras = KioskCommandDispatcher.DASHBOARD_CAMERAS.equals(stored)
                || !KioskConfig.camerasOf(context).isEmpty()
                || !KioskConfig.cameraGroupsOf(context).isEmpty();
        StringBuilder answers = new StringBuilder();
        for (String[] word : KioskCommandDispatcher.DASHBOARD_WORDS) {
            if (KioskCommandDispatcher.DASHBOARD_CAMERAS.equals(word[0]) && !offerCameras) {
                continue;
            }
            answers.append("<label><input type=\"radio\" name=\"dashboard_shows\" value=\"")
                    .append(word[0]).append('"').append(word[0].equals(stored) ? " checked" : "")
                    .append('>').append(escapeHtml(word[1])).append("</label>");
        }
        String problem = chosenApp.isEmpty() ? null : AppLock.problem(context, chosenApp);
        return sectionFormStart("dashboard", notice, noticeSection)
                // The baseline strings here must mirror saveSettings exactly.
                + baselineField(config.dashboardUrl)
                + hidden("shows_baseline", stored)
                + "<div class=\"segradios\" role=\"radiogroup\" aria-label=\"Dashboard\""
                + " id=\"dashboard-answers\">" + answers + "</div>"
                + "<p class=\"hint\" id=\"dashboard-now\" hidden>Shows now: "
                + escapeHtml(dashboardSummary(config)) + "</p>"
                + "<div data-answer=\"page\">" + sharedLine("dashboard")
                + urlField("dashboard_url", "Dashboard URL", config.dashboardUrl)
                // A submit with its own formaction, so without scripting the browser still posts
                // the box to /api/command.
                + "<div class=\"actions\"><button type=\"submit\" class=\"tonal\" id=\"open-once\""
                + " name=\"cmnd\" value=\"dashboard.open_once\" formaction=\"/api/command\""
                + " formmethod=\"post\">Open once</button><a class=\"btn text\" href=\"/page-options\">"
                + "Page options" + glyph("next") + "</a></div>"
                + "<p class=\"hint\">" + escapeHtml(OPEN_ONCE_MEANING) + "</p></div>"
                + "<div data-answer=\"app\"><p class=\"appline\">"
                + escapeHtml(chosenApp.isEmpty() ? "No app chosen yet"
                        : KioskConfig.appLockLabelOf(context)) + "</p>"
                + (problem == null ? "" : "<p class=\"hint bad\">"
                        + escapeHtml(Character.toUpperCase(problem.charAt(0))
                                + problem.substring(1)) + ".</p>")
                + "<div class=\"actions\"><a class=\"btn text\" href=\"/app-lock\">Choose the app"
                + glyph("next") + "</a></div></div>"
                + "<div data-answer=\"cameras\"><ul class=\"list\">" + linkRow("/camera-view",
                        "cameras", chosenCameras.isEmpty() ? "No camera chosen yet" : chosenCameras,
                        "Choose the cameras", null, glyph("next")) + "</ul></div>"
                + "<div class=\"actions\" id=\"dashboard-save\"><button class=\"primary\""
                + " type=\"submit\">Save</button><span class=\"hint\" id=\"dashboard-unsaved\""
                + " hidden>Not saved</span></div></form>";
    }

    private String buildPageOptionsPage(String notice, String noticeSection) {
        return pageStart("Page options", null, settingsAt("dashboard"))
                + "<div class=\"card\">" + browserForm(notice, noticeSection) + "</div>"
                + "<div class=\"card gap\">" + certificatesBox(notice, noticeSection) + "</div>"
                + pageEnd();
    }

    private String buildAppLockPage(String notice, boolean withSystem) {
        StringBuilder html = new StringBuilder(pageStart("App", null,
                settingsAt("dashboard")));
        if (notice != null) {
            html.append(noticeHtml(notice));
        }
        String chosen = KioskConfig.chosenAppOf(context);
        html.append("<form method=\"post\" action=\"/app-lock\" class=\"card\">"
                + "<h2>The app this panel shows</h2><p class=\"hint\">Opened again whenever the"
                + " app closes.</p>");
        if (!AppLock.canDrawOver(context)) {
            html.append("<p class=\"hint bad\">Needs \"Display over other apps\": allow the"
                    + " permission on the panel.</p>");
        }
        html.append("<div class=\"switches\">").append(switchRow("app-lock-system",
                "Show the apps that came with the device",
                " data-go=\"/app-lock" + (withSystem ? "" : "?system=1") + "\"", withSystem))
                .append("</div>");
        StringBuilder radios = new StringBuilder();
        boolean listed = chosen.isEmpty();
        for (AppLock.App app : AppLock.launchable(context, withSystem)) {
            radios.append(plainRadio("app_lock", app.packageName, chosen, app.label));
            listed |= app.packageName.equals(chosen);
        }
        if (!listed) {
            boolean installed = context.getPackageManager()
                    .getLaunchIntentForPackage(chosen) != null;
            radios.append(plainRadio("app_lock", chosen, chosen, KioskConfig.appLockLabelOf(context)
                    + (installed ? "" : " (not installed)")));
        }
        if (radios.length() == 0) {
            html.append("<div class=\"empty\"><p class=\"h\">No apps of your own on this panel</p>"
                    + "<p class=\"s\">Install one, or show the apps that came with the device."
                    + "</p></div>");
        }
        html.append("<div class=\"radios\" role=\"radiogroup\" aria-label=\"The app\">")
                .append(radios).append("</div><div class=\"actions\"><button type=\"submit\""
                        + " class=\"primary\">Save</button></div></form>");
        return html.append(pageEnd()).toString();
    }

    private static String plainRadio(String name, String value, String current, String label) {
        return "<label class=\"radio\"><input type=\"radio\" name=\"" + name + "\" value=\""
                + escapeHtml(value) + "\"" + (value.equals(current) ? " checked" : "") + ">"
                + escapeHtml(label) + "</label>";
    }

    private String saveAppLock(Map<String, String> form) {
        String chosen = form.getOrDefault("app_lock", "").trim();
        if (chosen.isEmpty()) {
            return "Not saved: choose an app.";
        }
        if (context.getPackageName().equals(chosen)) {
            return "Not saved: the locked app cannot be Muralis.";
        }
        if (context.getPackageManager().getLaunchIntentForPackage(chosen) == null) {
            return "Not saved: no installed app " + chosen + " has anything to open.";
        }
        if (AppLock.doors(context).contains(chosen)) {
            return "Not saved: " + chosen + " opens Android's settings, a home screen or the"
                    + " Play Store, which would hand the panel's whole device to anyone.";
        }
        KioskConfig.edit(context).appLock(chosen).apply();
        KioskService.appLockChanged();
        KioskService.publishTelemetrySoon(context);
        return null;
    }

    private String buildCamerasPage(String notice, String selected, boolean detailPage) {
        java.util.List<Cameras.Camera> cameras = KioskConfig.camerasOf(context);
        java.util.List<Cameras.Group> groups = KioskConfig.cameraGroupsOf(context);
        java.util.Map<String, Cameras.Login> logins = KioskConfig.cameraLoginsOf(context);
        String chosen = cameraItemOrFirst(selected, cameras, groups);
        StringBuilder rows = new StringBuilder();
        for (Cameras.Camera camera : cameras) {
            String id = "c:" + camera.name;
            rows.append(navRow(linkRow("/camera?id=" + urlEncode(id), "cameras", camera.name,
                    Cameras.rowLine(camera.url), null, ""), id, id.equals(chosen)));
        }
        StringBuilder groupRows = new StringBuilder();
        for (Cameras.Group group : groups) {
            String id = "g:" + group.name;
            int members = Cameras.resolve(cameras, groups, group.name).size();
            groupRows.append(navRow(linkRow("/camera?id=" + urlEncode(id), "cameras", group.name,
                    members == 1 ? "1 camera" : members + " cameras", null, ""),
                    id, id.equals(chosen)));
        }
        String nav = "<section class=\"card nav\"><div class=\"cardhead\"><h2>Cameras</h2>"
                + "<span class=\"count\">" + escapeHtml(Cameras.summary(cameras)) + "</span></div>"
                + (rows.length() == 0 ? "<p class=\"hint\">No cameras yet.</p>"
                        : "<ul class=\"list seg\">" + rows + "</ul>")
                + (groupRows.length() == 0 ? "" : "<div class=\"cardhead groups\"><h2>Groups</h2>"
                        + "<span class=\"count\">" + escapeHtml(Cameras.groupsSummary(groups))
                        + "</span></div><ul class=\"list seg\">" + groupRows + "</ul>")
                + "<div class=\"actions\">"
                + (cameras.size() >= Cameras.MAX_CAMERAS ? ""
                        : "<a class=\"btn tonal\" href=\"/camera?id=c%3A\" data-pane=\"c:\">"
                                + glyph("plus") + "Add a camera</a>")
                + (cameras.isEmpty() || groups.size() >= Cameras.MAX_GROUPS ? ""
                        : "<a class=\"btn tonal\" href=\"/camera?id=g%3A\" data-pane=\"g:\">"
                                + glyph("plus") + "Add a group</a>")
                + "</div></section>";
        StringBuilder detail = new StringBuilder();
        for (Cameras.Camera camera : cameras) {
            detail.append(pane("c:" + camera.name, chosen, cameraForm(camera,
                    logins.get(camera.name.toLowerCase(java.util.Locale.ROOT)))));
        }
        if (cameras.size() < Cameras.MAX_CAMERAS) {
            detail.append(pane("c:", chosen, cameraForm(null, null)));
        }
        for (Cameras.Group group : groups) {
            detail.append(pane("g:" + group.name, chosen, cameraGroupForm(cameras, group)));
        }
        if (!cameras.isEmpty() && groups.size() < Cameras.MAX_GROUPS) {
            detail.append(pane("g:", chosen, cameraGroupForm(cameras, null)));
        }
        boolean group = chosen.startsWith("g:");
        boolean fresh = chosen.length() == 2;
        return pageStart(!detailPage ? "Cameras" : fresh ? (group ? "New group" : "New camera")
                        : (group ? "Edit group" : "Edit camera"),
                null, detailPage ? "/cameras" : settingsAt("cameras"))
                + (notice == null ? "" : noticeHtml(notice))
                + listDetail("cameras", detailPage, nav, detail.toString(),
                        " data-base=\"/cameras?id=\" data-list=\"/cameras\"")
                + cameraScript + pageEnd();
    }

    private static String pane(String id, String chosen, String content) {
        return "<div class=\"pane\" data-id=\"" + escapeHtml(id) + "\""
                + (id.equals(chosen) ? "" : " hidden") + ">" + content + "</div>";
    }

    private static String cameraItemOrFirst(String item, java.util.List<Cameras.Camera> cameras,
            java.util.List<Cameras.Group> groups) {
        if (item != null) {
            if (item.equals("c:") || (item.equals("g:") && !cameras.isEmpty())) {
                return item;
            }
            if (item.startsWith("c:") && Cameras.find(cameras, item.substring(2)) != null) {
                return "c:" + Cameras.find(cameras, item.substring(2)).name;
            }
            if (item.startsWith("g:") && Cameras.findGroup(groups, item.substring(2)) != null) {
                return "g:" + Cameras.findGroup(groups, item.substring(2)).name;
            }
        }
        return cameras.isEmpty() ? "c:" : "c:" + cameras.get(0).name;
    }

    private static String savedItem(String kind, Map<String, String> form, String notice) {
        if (notice == null || !notice.startsWith("Not ")) {
            return "remove".equals(form.get("what")) ? null
                    : kind + form.getOrDefault("name", form.getOrDefault("was", "")).trim();
        }
        return kind + form.getOrDefault("was", "").trim();
    }

    private static String cameraForm(Cameras.Camera camera, Cameras.Login login) {
        boolean fresh = camera == null;
        String sfx = fresh ? "-new" : "-" + Integer.toHexString(camera.name.hashCode());
        return "<form method=\"post\" action=\"/cameras\" class=\"card\">"
                + "<h2>" + (fresh ? "Add a camera" : escapeHtml(camera.name)) + "</h2>"
                + "<input type=\"hidden\" name=\"was\" value=\""
                + (fresh ? "" : escapeHtml(camera.name)) + "\">"
                + fieldWithId("c-name" + sfx, "text", "name", "Name", fresh ? "" : camera.name,
                        "", null).replace(MACHINE_TEXT, "")
                + fieldWithId("c-url" + sfx, "text", "url", "Address", fresh ? "" : camera.url,
                        " inputmode=\"url\"", Cameras.ADDRESS_HINT)
                + rtspBrands()
                + fieldWithId("c-full" + sfx, "text", "full", "Full-screen address (optional)",
                        fresh ? "" : camera.full, " inputmode=\"url\"", null)
                + fieldWithId("c-user" + sfx, "text", "user", "User",
                        login == null ? "" : login.user, "", null)
                + fieldWithId("c-password" + sfx, "password", "password", "Password", "", "",
                        login != null && !login.password.isEmpty() ? BLANK_KEEPS : null)
                // A browser cannot play RTSP: the panel plays it and sends one picture on request.
                + (fresh || !Cameras.isRtsp(camera.url) ? "" : "<div class=\"camera-picture\">"
                        + "<img alt=\"A picture from " + escapeHtml(camera.name) + "\" hidden>"
                        + "<p class=\"hint\">Plays on the panel. A picture shows here on"
                        + " request.</p><div class=\"shotbar\"><span class=\"hint\" data-taken>"
                        + "</span><button type=\"button\" class=\"tonal\" data-camera-picture=\""
                        + escapeHtml(camera.name) + "\">Show a picture</button></div></div>")
                + "<div class=\"actions\"><button type=\"submit\" class=\"primary\" name=\"what\""
                + " value=\"save\">" + (fresh ? "Add" : "Save") + "</button>"
                + (fresh ? "" : "<button type=\"submit\" name=\"what\" value=\"show\">Show"
                        + "</button><button type=\"submit\" class=\"danger\" name=\"what\""
                        + " value=\"remove\" data-confirm=\""
                        + escapeHtml(removeQuestion("Remove \"" + camera.name + "\"?",
                                Cameras.REMOVED))
                        + "\">Remove</button>")
                + "</div></form>";
    }

    private static String rtspBrands() {
        StringBuilder html = new StringBuilder("<details class=\"brands\"><summary>RTSP"
                + " addresses by brand</summary><dl>");
        for (String[] brand : Cameras.RTSP_BRANDS) {
            html.append("<dt>").append(escapeHtml(brand[0])).append("</dt><dd><code>")
                    .append(escapeHtml(brand[1])).append("</code>")
                    .append(brand[2].isEmpty() ? "" : " " + escapeHtml(brand[2])).append("</dd>");
        }
        return html.append("</dl></details>").toString();
    }

    static final String NO_TOUCH_WAY_IN = "No touch here: hold Back for three seconds, or press"
            + " Menu, to open the settings.";

    static String leaveQuestion(String name) {
        return leaveTitle(name) + "\n\n" + LEAVE_CONSEQUENCE;
    }

    static String leaveTitle(String name) {
        return name == null ? "Go to the home screen?" : "Go to the home screen on " + name + "?";
    }

    static final String LEAVE_CONSEQUENCE = "The panel shows the device's home screen and apps"
            + " until Muralis is opened again.";

    private static String removeQuestion(String title, String consequence) {
        return title + "\n\n" + consequence;
    }

    private static final long CAMERA_PICTURE_WAIT_MS = 15_000;
    private static final long CAMERA_PICTURE_DEADLINE_MS = 20_000;

    private void serveCameraPicture(String name, OutputStream output) throws IOException {
        Cameras.Camera camera = Cameras.find(KioskConfig.camerasOf(context),
                name == null ? "" : name);
        if (camera == null || !Cameras.isRtsp(camera.url)) {
            writeResponse(output, 404, "text/plain; charset=utf-8",
                    bytes("No RTSP camera of that name"));
            return;
        }
        RtspFrames frames = RtspFrames.acquire(context, Cameras.rtspAddress(camera.url,
                KioskConfig.cameraLoginsOf(context).get(camera.name.toLowerCase(Locale.ROOT))),
                camera.name, false);
        RtspFrames.Frame frame;
        String problem;
        try {
            frame = frames.next(0, CAMERA_PICTURE_WAIT_MS);
            problem = frames.problem();
        } finally {
            frames.release();
        }
        if (frame == null) {
            writeResponse(output, 502, "text/plain; charset=utf-8", bytes("denied".equals(problem)
                    ? "No picture: the camera refused the sign-in"
                    : "No picture: the camera did not answer"));
            return;
        }
        writeResponse(output, 200, "image/jpeg", frame.jpeg,
                Collections.singletonMap("Cache-Control", "no-store"));
    }

    private volatile SettingsTransfer.Contents pendingImport;
    private volatile String pendingImportToken;

    /** What a QR at error correction M holds with room to spare. */
    private static final int SETUP_QR_MAX_BYTES = 2_300;

    private String setupQrContent() {
        try {
            JSONObject extras = new JSONObject().put("muralis_settings_z",
                    SettingsTransfer.packed(SettingsTransfer.export(
                            KioskConfig.transferableSettings(context), null, null, appVersionName())));
            String content = KioskDeviceAdminReceiver.provisioningQr(context, extras);
            return content == null || content.getBytes(StandardCharsets.UTF_8).length
                    > SETUP_QR_MAX_BYTES ? null : content;
        } catch (JSONException impossible) {
            return null;
        }
    }

    private String buildSettingsFilePage(String notice, String preview) {
        StringBuilder html = new StringBuilder(pageStart("Settings file", null,
                settingsAt("backup")));
        if (notice != null) {
            html.append(noticeHtml(notice));
        }
        if (preview != null) {
            html.append(preview);
        }
        html.append("<form method=\"post\" action=\"/settings-file\" class=\"card\">"
                + "<h2>Export</h2><input type=\"hidden\" name=\"what\" value=\"export\">"
                + "<p class=\"hint\">All settings, without the name, keys, fleet, certificates or"
                + " pictures.</p>"
                + "<div class=\"switches\">" + switchRow("include-passwords", "Include passwords",
                        " name=\"include_passwords\" value=\"1\"", false) + "</div>"
                + field("password", "passphrase", "Passphrase for the passwords", "", "",
                        "At least " + SettingsTransfer.MIN_PASSPHRASE + " characters.")
                + field("password", "passphrase_again", "The passphrase again", "", "", null)
                + "<div class=\"actions\"><button type=\"submit\" class=\"primary\">Export"
                + "</button></div></form>");
        html.append("<form method=\"post\" action=\"/settings-file\" enctype=\"multipart/form-data\""
                + " class=\"card\"><h2>Import</h2>"
                + "<input type=\"hidden\" name=\"what\" value=\"read\">"
                + "<p class=\"hint\">Nothing changes until Apply.</p>"
                + fileRow("settings-file-input", "file", "Settings file", ".json,application/json")
                + field("password", "passphrase", "Passphrase, when the file carries passwords",
                        "", "", null)
                + "<div class=\"actions\"><button type=\"submit\" class=\"primary\">Read the file"
                + "</button></div></form>");
        boolean fits = setupQrContent() != null;
        boolean downloadable = KioskDeviceAdminReceiver.provisioningQr(context, new JSONObject())
                != null;
        html.append("<div class=\"card\"><h2>Setup QR for a new panel</h2>"
                + "<p class=\"hint\">Scan the QR during a new panel's setup. Passwords stay out.</p>"
                + (fits ? "<img id=\"setup-qr\" src=\"/api/setup-qr.svg\""
                        + " alt=\"Setup QR\" width=\"320\" height=\"320\">"
                        + fullScreenButton("setup-qr", null)
                        : !downloadable ? "<p class=\"hint bad\">No download address in this build.</p>"
                        : "<p class=\"hint bad\">These settings do not fit in a QR (a QR holds about"
                        + " 2 KB packed, the rules take the most). Set the panel up with the plain QR on"
                        + " the website, then import the file here.</p>")
                + "</div>");
        return html.append(pageEnd()).toString();
    }

    private void handleSettingsFile(Map<String, String> headers, byte[] body, OutputStream output)
            throws IOException {
        Map<String, String> form;
        String fileText = null;
        if (isMultipart(headers)) {
            form = new HashMap<>();
            String boundary = MultipartForm.boundaryOf(headers.get("content-type"));
            for (MultipartForm.Part part : boundary == null
                    ? java.util.Collections.<MultipartForm.Part>emptyList()
                    : MultipartForm.parse(body, boundary)) {
                if ("file".equals(part.name)) {
                    fileText = new String(part.data, StandardCharsets.UTF_8);
                } else {
                    form.put(part.name, new String(part.data, StandardCharsets.UTF_8));
                }
            }
        } else {
            form = parseFormBody(headers, body);
        }
        String what = form.getOrDefault("what", "");
        if ("export".equals(what)) {
            boolean withPasswords = isTrue(form.getOrDefault("include_passwords", "0"));
            String passphrase = form.getOrDefault("passphrase", "");
            if (withPasswords && passphrase.length() < SettingsTransfer.MIN_PASSPHRASE) {
                writeResponse(output, 400, "text/html; charset=utf-8", bytes(buildSettingsFilePage(
                        "Not exported: the passphrase needs at least "
                                + SettingsTransfer.MIN_PASSPHRASE + " characters.", null)));
                return;
            }
            if (withPasswords && !passphrase.equals(form.getOrDefault("passphrase_again", ""))) {
                writeResponse(output, 400, "text/html; charset=utf-8", bytes(buildSettingsFilePage(
                        "Not exported: the two passphrases differ.", null)));
                return;
            }
            String file = SettingsTransfer.export(KioskConfig.transferableSettings(context),
                    withPasswords ? KioskConfig.transferableSecrets(context) : null,
                    withPasswords ? passphrase : null, appVersionName());
            Map<String, String> extra = new HashMap<>();
            extra.put("Content-Disposition", "attachment; filename=\"muralis-settings-"
                    + KioskConfig.deviceIdOf(context) + ".json\"");
            extra.put("Cache-Control", "no-store");
            writeResponse(output, 200, "application/json; charset=utf-8",
                    bytes(TinyJson.writeIndented(TinyJson.parse(file))), extra);
            return;
        }
        if ("read".equals(what)) {
            if (fileText == null || fileText.isEmpty()) {
                writeResponse(output, 400, "text/html; charset=utf-8", bytes(buildSettingsFilePage(
                        "Not read: no file was chosen.", null)));
                return;
            }
            SettingsTransfer.Contents contents = SettingsTransfer.read(fileText,
                    form.getOrDefault("passphrase", ""));
            if (contents.problem != null) {
                writeResponse(output, 400, "text/html; charset=utf-8", bytes(buildSettingsFilePage(
                        "Not read: " + contents.problem + ".", null)));
                return;
            }
            Map<String, String> changes = SettingsImport.changes(context, contents);
            String token = Long.toHexString(new java.security.SecureRandom().nextLong());
            pendingImport = contents;
            pendingImportToken = token;
            StringBuilder list = new StringBuilder("<div class=\"card\"><h2>What would change</h2>");
            if (changes.isEmpty()) {
                list.append("<p class=\"hint\">Nothing: this panel has these settings already.</p>");
            } else {
                list.append("<ul class=\"plain\">");
                for (Map.Entry<String, String> change : changes.entrySet()) {
                    list.append("<li><code>").append(escapeHtml(change.getKey())).append("</code>: ")
                            .append(escapeHtml(change.getValue())).append("</li>");
                }
                list.append("</ul><form method=\"post\" action=\"/settings-file\">"
                        + "<input type=\"hidden\" name=\"what\" value=\"apply\">"
                        + "<input type=\"hidden\" name=\"token\" value=\"" + token + "\">"
                        + "<div class=\"actions\"><button type=\"submit\" class=\"primary\">Apply"
                        + "</button><a class=\"btn text\" href=\"/settings-file\">Cancel</a></div>"
                        + "</form>");
            }
            writeResponse(output, 200, "text/html; charset=utf-8",
                    bytes(buildSettingsFilePage(null, list.append("</div>").toString())));
            return;
        }
        if ("apply".equals(what)) {
            SettingsTransfer.Contents contents = pendingImport;
            String token = pendingImportToken;
            if (contents == null || token == null
                    || !token.equals(form.getOrDefault("token", ""))) {
                writeResponse(output, 400, "text/html; charset=utf-8", bytes(buildSettingsFilePage(
                        "Not applied: read the file again; another import came in between.",
                        null)));
                return;
            }
            pendingImport = null;
            pendingImportToken = null;
            java.util.List<String> refused = SettingsImport.apply(context, contents);
            writeResponse(output, 200, "text/html; charset=utf-8", bytes(buildSettingsFilePage(
                    refused.isEmpty() ? "Applied." : "Applied, except: " + String.join("; ",
                            refused) + ".", null)));
            return;
        }
        writeResponse(output, 400, "text/html; charset=utf-8",
                bytes(buildSettingsFilePage("Not done: nothing to do.", null)));
    }

    private String buildCameraViewPage(String notice) {
        StringBuilder html = new StringBuilder(pageStart("Dashboard cameras", null,
                settingsAt("dashboard")));
        if (notice != null) {
            html.append(noticeHtml(notice));
        }
        String chosen = KioskConfig.dashboardCamerasOf(context);
        html.append("<form method=\"post\" action=\"/camera-view\" class=\"card\">"
                + "<h2>The cameras this panel shows</h2><p class=\"hint\">A camera, or a group as"
                + " a grid, instead of the web page. A tap opens one camera of a grid, pinch to"
                + " zoom; a tap brings the grid back.</p><div class=\"radios\">");
        int count = 0;
        for (Cameras.Camera camera : KioskConfig.camerasOf(context)) {
            html.append(radioRow("cv-" + count++, camera.name, camera.name, chosen));
        }
        for (Cameras.Group group : KioskConfig.cameraGroupsOf(context)) {
            html.append(radioRow("cv-" + count++, group.name, group.name + " (group)", chosen));
        }
        html.append("</div>");
        java.util.List<Cameras.Camera> shownNow = Cameras.resolve(KioskConfig.camerasOf(context),
                KioskConfig.cameraGroupsOf(context), chosen);
        if (count == 0) {
            html.append("<p class=\"hint\">No cameras yet. Add one in Cameras, under Panel.</p>");
        } else if (shownNow.size() > 1) {
            String layout = KioskConfig.cameraLayoutOf(context);
            StringBuilder layouts = new StringBuilder();
            for (String[] one : Cameras.LAYOUTS) {
                layouts.append(selectOption(one[0], one[1], layout));
            }
            StringBuilder bigs = new StringBuilder();
            java.util.List<Cameras.Camera> members = Cameras.resolve(KioskConfig.camerasOf(context),
                    KioskConfig.cameraGroupsOf(context), chosen);
            for (Cameras.Camera camera : members) {
                bigs.append(selectOption(camera.name, camera.name, KioskConfig.cameraBigOf(context)));
            }
            html.append("<h2>Layout</h2>")
                    .append(selectField("cv-layout", "camera_layout", "Layout", null,
                            layouts.toString(), null));
            if (members.size() > 1) {
                html.append(selectField("cv-big", "camera_big", "Big tile (one big layouts)", null,
                        bigs.toString(), null));
            }
            html.append(switchRow("cv-names", "Names on the tiles",
                    " name=\"camera_names\" value=\"1\"", KioskConfig.cameraNamesOf(context)));
        }
        html.append("<div class=\"actions\"><button type=\"submit\" class=\"primary\">Save</button>"
                + "</div></form>");
        return html.append(pageEnd()).toString();
    }

    private static String radioRow(String id, String value, String label, String chosen) {
        return "<label class=\"radio\" for=\"" + id + "\"><input type=\"radio\" id=\"" + id
                + "\" name=\"dashboard_cameras\" value=\"" + escapeHtml(value) + "\""
                + (value.equalsIgnoreCase(chosen) ? " checked" : "") + ">" + escapeHtml(label)
                + "</label>";
    }

    private static String cameraGroupForm(java.util.List<Cameras.Camera> cameras,
            Cameras.Group group) {
        boolean fresh = group == null;
        String sfx = fresh ? "-new" : "-" + Integer.toHexString(group.name.hashCode());
        String labelId = "g-cams" + sfx;
        StringBuilder ticks = new StringBuilder("<div role=\"group\" aria-labelledby=\"" + labelId
                + "\"><p class=\"label\" id=\"" + labelId + "\">Cameras</p>");
        for (int i = 0; i < cameras.size(); i++) {
            Cameras.Camera camera = cameras.get(i);
            boolean member = false;
            if (!fresh) {
                for (String one : group.cameras) {
                    member |= one.equalsIgnoreCase(camera.name);
                }
            }
            String id = "g-cam" + sfx + "-" + i;
            ticks.append("<label class=\"check\" for=\"").append(id).append("\"><input type=\"checkbox\" id=\"")
                    .append(id).append("\" name=\"cam").append(i).append("\" value=\"")
                    .append(escapeHtml(camera.name)).append("\"").append(member ? " checked" : "")
                    .append("> ").append(escapeHtml(camera.name)).append("</label>");
        }
        ticks.append("</div>");
        return "<form method=\"post\" action=\"/camera-groups\" class=\"card\">"
                + "<h2>" + (fresh ? "Add a group" : escapeHtml(group.name)) + "</h2>"
                + "<input type=\"hidden\" name=\"was\" value=\""
                + (fresh ? "" : escapeHtml(group.name)) + "\">"
                + fieldWithId("g-name" + sfx, "text", "name", "Name", fresh ? "" : group.name,
                        "", null).replace(MACHINE_TEXT, "")
                + ticks
                + "<div class=\"actions\"><button type=\"submit\" class=\"primary\" name=\"what\""
                + " value=\"save\">" + (fresh ? "Add" : "Save") + "</button>"
                + (fresh ? "" : "<button type=\"submit\" name=\"what\" value=\"show\">Show"
                        + "</button><button type=\"submit\" class=\"danger\" name=\"what\""
                        + " value=\"remove\" data-confirm=\""
                        + escapeHtml(removeQuestion("Remove \"" + group.name + "\"?",
                                Cameras.GROUP_REMOVED))
                        + "\">Remove</button>")
                + "</div></form>";
    }

    private String saveCameraGroup(Map<String, String> form) {
        String was = form.getOrDefault("was", "").trim();
        if ("remove".equals(form.get("what"))) {
            KioskService.removeCameraGroup(context, was);
            return null;
        }
        if ("show".equals(form.get("what"))) {
            String refused = kioskService.cameraShow(was, Automations.SHOW_POPUP);
            return refused == null ? "Shown on the panel." : "Not shown: " + refused + ".";
        }
        java.util.List<String> members = new java.util.ArrayList<>();
        for (int i = 0; i < Cameras.MAX_CAMERAS; i++) {
            String member = form.get("cam" + i);
            if (member != null && !member.trim().isEmpty()) {
                members.add(member.trim());
            }
        }
        String problem = KioskService.saveCameraGroup(context, was, form.getOrDefault("name", ""),
                members);
        return problem == null ? null : "Not saved: " + problem + ".";
    }

    private String saveCamera(Map<String, String> form) {
        String was = form.getOrDefault("was", "").trim();
        if ("remove".equals(form.get("what"))) {
            KioskService.removeCamera(context, was);
            return null;
        }
        if ("show".equals(form.get("what"))) {
            String refused = kioskService.cameraShow(was, Automations.SHOW_POPUP);
            return refused == null ? "Shown on the panel." : "Not shown: " + refused + ".";
        }
        String problem = KioskService.saveCamera(context, was, form.getOrDefault("name", ""),
                form.getOrDefault("url", ""), form.getOrDefault("full", ""),
                form.getOrDefault("user", ""), form.getOrDefault("password", ""));
        return problem == null ? null : "Not saved: " + problem + ".";
    }

    private String certificatesBox(String notice, String noticeSection) {
        StringBuilder html = new StringBuilder("<h2>Trusted certificates</h2>");
        String message = notice != null && "certificates".equals(noticeSection)
                ? noticeHtml(notice) : "";
        html.append(message);
        CertificatePins.Waiting waiting = CertificatePins.waiting;
        if (waiting != null) {
            html.append("<p class=\"hint bad\">Waiting for an answer: ")
                    .append(escapeHtml(waiting.host))
                    .append(waiting.issuedTo.isEmpty() ? ""
                            : ", issued to " + escapeHtml(waiting.issuedTo))
                    .append(waiting.validUntil.isEmpty() ? ""
                            : ", valid until " + escapeHtml(waiting.validUntil))
                    .append("<br>SHA-256 ").append(escapeHtml(waiting.fingerprint)).append("</p>")
                    .append(certificateForm("trust", waiting.host, waiting.fingerprint,
                            "Trust this certificate", "tonal"));
        }
        java.util.Map<String, String> pins = KioskConfig.certificatePinsOf(context);
        if (pins.isEmpty() && waiting == null) {
            html.append("<p class=\"hint\">None yet</p>");
        }
        for (java.util.Map.Entry<String, String> pin : pins.entrySet()) {
            html.append("<p class=\"hint\">").append(escapeHtml(pin.getKey()))
                    .append("<br>SHA-256 ").append(escapeHtml(pin.getValue())).append("</p>")
                    .append(certificateForm("forget", pin.getKey(), "", "Remove", "text",
                            removeQuestion("Remove the certificate for " + pin.getKey() + "?",
                                    CertificatePins.REMOVED)));
        }
        if (!pins.isEmpty()) {
            html.append("<p class=\"hint\">A removed certificate is refused from the browser's"
                    + " next connection, at the latest after the nightly restart.</p>");
        }
        return html.toString();
    }

    private static String certificateForm(String action, String host, String fingerprint,
            String label, String buttonClass) {
        return certificateForm(action, host, fingerprint, label, buttonClass, null);
    }

    private static String certificateForm(String action, String host, String fingerprint,
            String label, String buttonClass, String question) {
        return "<form method=\"post\" action=\"/page-options\">"
                + "<input type=\"hidden\" name=\"section\" value=\"certificates\">"
                + "<input type=\"hidden\" name=\"action\" value=\"" + action + "\">"
                + "<input type=\"hidden\" name=\"host\" value=\"" + escapeHtml(host) + "\">"
                + "<input type=\"hidden\" name=\"sha256\" value=\"" + escapeHtml(fingerprint)
                + "\"><div class=\"actions tight\"><button type=\"submit\""
                + (question == null ? "" : " data-confirm=\"" + escapeHtml(question) + "\"")
                + " class=\"" + buttonClass + "\">" + escapeHtml(label) + "</button></div></form>";
    }

    private String browserForm(String notice, String noticeSection) {
        BrowserOptions.Settings browser = KioskConfig.browserOf(context);
        return "<h2>The page</h2>"
                + sectionFormStart("browser", notice, noticeSection)
                        .replace(settingsAt("browser"), "/page-options")
                + baselineField(browserBaseline(browser))
                + field("text", "browser_user_agent", "User agent", browser.userAgent, "",
                        "Empty: the browser's own, with Muralis.")
                + field("number", "browser_text_size", "Text size (percent)",
                        String.valueOf(browser.textSize))
                + field("number", "browser_page_zoom", "Page zoom (percent, 0 = automatic)",
                        String.valueOf(browser.pageZoom))
                + field("number", "browser_back_after", "Back to the dashboard after (seconds, 0 = never)",
                        String.valueOf(browser.backAfterSeconds))
                + "<div class=\"switches\">"
                + switchRow("browser-dark", "Dark look for the page",
                        " name=\"browser_dark\" value=\"1\""
                                + (BrowserOptions.darkLookPossible(android.os.Build.VERSION.SDK_INT)
                                        ? "" : " disabled"), browser.dark)
                + "</div>"
                + (BrowserOptions.darkLookPossible(android.os.Build.VERSION.SDK_INT) ? ""
                        : "<p class=\"hint\">The dark look needs Android 10 or newer.</p>")
                + "<p class=\"label\">Permissions</p><div class=\"switches\">"
                + switchRow("browser-page-camera", "The camera",
                        " name=\"browser_page_camera\" value=\"1\"", browser.pageCamera)
                + switchRow("browser-page-microphone", "The microphone",
                        " name=\"browser_page_microphone\" value=\"1\"", browser.pageMicrophone)
                + "</div>"
                + field("text", "browser_user", "Page sign-in name", browser.signInUser, "",
                        "Empty: no sign-in.")
                + field("password", "browser_password", "Page sign-in password", "", "",
                        BLANK_KEEPS)
                + sectionFormEnd("Save");
    }

    private static String browserBaseline(BrowserOptions.Settings browser) {
        return browser.userAgent + "|" + browser.textSize + "|" + browser.pageZoom + "|"
                + browser.dark + "|" + browser.backAfterSeconds + "|" + browser.signInUser;
    }

    private static String mqttBaseline(KioskConfig config) {
        return config.mqttHost + "|" + config.mqttPort + "|" + config.mqttUsername + "|"
                + config.mqttTls;
    }

    private String mqttBody(KioskConfig config, String notice, String noticeSection) {
        CertificatePins.Waiting refused = MqttTls.waiting;
        boolean asking = config.mqttTls && refused != null
                && refused.host.equalsIgnoreCase(config.mqttHost)
                && !refused.fingerprint.equals(config.mqttTlsPin);
        StringBuilder trust = new StringBuilder();
        if (asking || !config.mqttTlsPin.isEmpty()) {
            trust.append("<form method=\"post\" action=\"").append(settingsAt("mqtt"))
                    .append("\"><input type=\"hidden\" name=\"section\" value=\"mqtt\">"
                            + "<input type=\"hidden\" name=\"mqtt_action\" value=\"")
                    .append(asking ? "trust" : "forget").append("\"><input type=\"hidden\""
                            + " name=\"sha256\" value=\"")
                    .append(escapeHtml(asking ? refused.fingerprint : config.mqttTlsPin))
                    .append("\"><p class=\"hint").append(asking ? " bad" : "").append("\">")
                    .append(escapeHtml(asking ? MqttTls.waitingLine(refused)
                            : "Trusted broker certificate, SHA-256 " + config.mqttTlsPin))
                    .append("</p><div class=\"actions tight\"><button type=\"submit\"")
                    .append(asking ? "" : " data-confirm=\"" + escapeHtml(removeQuestion(
                            "Remove the trusted broker certificate?", MqttTls.REMOVED)) + "\"")
                    .append(" class=\"text\">").append(asking ? "Trust" : "Remove")
                    .append("</button></div></form>");
        }
        trust.append("<p class=\"hint\">")
                .append(escapeHtml(MqttTls.clientLine(config.mqttClientName,
                        config.mqttClientUntil))).append("</p>")
                .append("<form method=\"post\" action=\"/mqtt-certificate\""
                        + " enctype=\"multipart/form-data\">")
                .append(fileRow("mqtt-client-file", "certificate", "Client certificate"))
                .append(fileRow("mqtt-client-key", "key", "Private key"))
                .append("<div class=\"actions\"><button class=\"tonal\" type=\"submit\">")
                .append("Upload</button></div></form>");
        if (!config.mqttClientName.isEmpty()) {
            trust.append("<form method=\"post\" action=\"").append(settingsAt("mqtt"))
                    .append("\" class=\"actions\"><input type=\"hidden\" name=\"section\""
                            + " value=\"mqtt\"><input type=\"hidden\" name=\"mqtt_action\""
                            + " value=\"client_delete\"><button type=\"submit\" class=\"danger\""
                            + " data-confirm=\"")
                    .append(escapeHtml("Delete the client certificate?\n\nThe broker is then"
                            + " reached without one."))
                    .append("\">Delete</button></form>");
        }
        return sharedLine("mqtt") + sectionFormStart("mqtt", notice, noticeSection)
                + baselineField(mqttBaseline(config))
                + urlField("mqtt_host", "Broker host", config.mqttHost)
                + field("number", "mqtt_port", "Broker port", Integer.toString(config.mqttPort))
                + field("text", "mqtt_username", "Username", config.mqttUsername)
                + field("password", "mqtt_password", "Password", "", "", BLANK_KEEPS)
                + "<div class=\"switches\">" + switchRow("mqtt-tls", "Encrypted (TLS)",
                        " name=\"mqtt_tls\" value=\"1\"", config.mqttTls) + "</div>"
                + sectionFormEnd("Save") + trust;
    }

    /**
     * Trust takes only the certificate the page showed, and only while it is still the one refused.
     */
    private String saveMqttTrust(String action, Map<String, String> form, KioskConfig fresh) {
        String sha256 = form.getOrDefault("sha256", "");
        switch (action) {
            case "trust": {
                CertificatePins.Waiting refused = MqttTls.waiting;
                if (refused == null || !refused.fingerprint.equals(sha256)) {
                    return "Not trusted: the broker now shows another certificate, or none;"
                            + " look at the one shown now.";
                }
                KioskConfig.edit(context).mqttTlsPin(sha256).apply();
                MqttTls.waiting = null;
                break;
            }
            case "forget":
                if (!sha256.equals(fresh.mqttTlsPin)) {
                    return "Not removed: the trusted certificate changed meanwhile.";
                }
                KioskConfig.edit(context).mqttTlsPin("").apply();
                break;
            case "client_delete":
                MqttController.forgetClientCertificate(context);
                break;
            default:
                return "Not changed: no such action.";
        }
        KioskService.reloadConfiguration(context);
        KioskService.publishTelemetrySoon(context);
        return null;
    }

    private String fleetBody(KioskConfig config, String notice, String noticeSection) {
        boolean member = !KioskConfig.fleetIdOf(context).isEmpty();
        boolean pro = FleetServer.proStatus(context).pro;
        return fleetMembership()
                + (member ? "" : addByCodeForm(notice, noticeSection))
                + "<p class=\"label\">Connection</p>"
                + sectionFormStart("fleet", notice, noticeSection)
                + baselineField(Integer.toString(config.fleetPort))
                + field("number", "fleet_port", "Member port", Integer.toString(config.fleetPort))
                + "<p class=\"hint" + (KioskRuntimeState.fleetListening() ? "" : " bad")
                + "\" id=\"fleet-state\">" + escapeHtml(FleetServer.stateLine()) + "</p>"
                + sectionFormEnd("Save", member && pro ? "" : "<button type=\"button\""
                        + " class=\"danger\" id=\"fleet-leave\"" + (member ? "" : " hidden")
                        + ">Leave</button>")
                + (!member ? "" : "<ul class=\"list\">" + (pro
                        ? linkRow("/fleet", "fleet", "Manage all panels",
                                "Panels, groups, shared settings", null, glyph("next"))
                        : "<li class=\"two dim\"><span class=\"lead\">" + glyph("fleet")
                                + "</span><span class=\"text\"><span class=\"h\">Manage all"
                                + " panels</span><span class=\"s\">Muralis Pro. Shared settings"
                                + " still arrive here.</span></span></li>") + "</ul>");
    }

    private String sharedLine(String section) {
        String line = FleetProfile.sharedLine(context, section);
        return line == null ? "" : "<p class=\"hint shared\">" + escapeHtml(line)
                + (FleetProfile.fromWholeFleet(section) ? " <button type=\"button\""
                        + " class=\"text\" data-stop-following=\"1\">Stop following the whole fleet</button>" : "")
                + "</p>";
    }

    private String fleetMembership() {
        boolean member = !KioskConfig.fleetIdOf(context).isEmpty();
        return "<div class=\"fleet-member\"><p id=\"fleet-member\">"
                + escapeHtml(FleetServer.memberLine(context)) + "</p>"
                + "<div class=\"actions\">"
                + "<button type=\"button\" class=\"tonal\" id=\"fleet-join-open\""
                + (member ? " hidden" : "")
                + (KioskRuntimeState.fleetListening() ? "" : " disabled") + ">Join</button>"
                + "</div>"
                + "<p class=\"hint bad\" id=\"fleet-error\" role=\"alert\" hidden></p>"
                + "<div class=\"fleet-join\" id=\"fleet-join\" hidden>"
                + "<img id=\"fleet-join-qr\" alt=\"Join QR\" width=\"240\""
                + " height=\"240\" hidden>"
                + fullScreenButton("fleet-join-qr", "fleet-join-left")
                + "<p class=\"join-code\" id=\"fleet-join-code\"></p>"
                + "<p class=\"hint\" id=\"fleet-join-detail\"></p>"
                + "<p class=\"hint\" id=\"fleet-join-left\"></p>"
                + "<p id=\"fleet-join-line\"></p>"
                + "<div class=\"actions\">"
                + "<button type=\"button\" class=\"text\" id=\"fleet-join-close\">Close</button>"
                + "<button type=\"button\" class=\"tonal\" id=\"fleet-join-new\" hidden>New"
                + " code</button></div></div></div>";
    }

    /** On a path of its own so the connection is given the search's time. */
    private void adoptByCode(Map<String, String> form, OutputStream output) throws IOException {
        String joined = KioskConfig.fleetIdOf(context);
        String fleet = joined.isEmpty() ? form.getOrDefault("fleet_name", "").trim()
                : KioskConfig.fleetNameOf(context);
        if (fleet.isEmpty()) {
            fleet = "Muralis-" + (1000 + new java.security.SecureRandom().nextInt(9000));
        }
        String answer;
        boolean added = false;
        String invalid = FleetJoin.validateName("the fleet name", fleet);
        if (invalid != null) {
            answer = "Not added: " + invalid + ".";
        } else {
            String[] panel = new String[1];
            FleetServer.Adopted adopted = FleetServer.adoptByCode(context,
                    form.getOrDefault("join_code", ""),
                    joined.isEmpty() ? FleetServer.newFleetId() : joined, fleet, panel);
            added = adopted.refusal == null;
            answer = !added ? "Not added: " + adopted.refusal + "."
                    : panel[0] + " joined the fleet " + fleet + "."
                            + (adopted.unconfirmed == null ? "" : " The panel did not confirm"
                            + " afterwards: " + adopted.unconfirmed + ".");
        }
        if ("fleet".equals(form.get("back")) && added && !answer.contains("The panel did not confirm")) {
            writeResponse(output, 303, "text/plain", bytes("added"), Collections.singletonMap(
                    "Location", "/fleet?added=" + urlEncode(answer.replaceAll(" joined the fleet .*", ""))));
            return;
        }
        writeResponse(output, added ? 200 : 400, "text/html; charset=utf-8",
                bytes("fleet".equals(form.get("back"))
                        ? buildFleetPage(answer, FleetView.of(Collections.emptyMap()))
                        : buildSettingsPage(answer, "adopt")));
    }

    private String addByCodeForm(String notice, String noticeSection) {
        if (!KioskRuntimeState.fleetListening()) {
            return "";
        }
        boolean founding = KioskConfig.fleetIdOf(context).isEmpty();
        boolean pro = FleetServer.proStatus(context).pro;
        return "<p class=\"hint\">" + (pro ? "Add a panel by the code under the panel's Join QR"
                : escapeHtml(FleetServer.proLine(context))) + "</p>"
                + sectionFormStart("adopt", notice, noticeSection)
                        .replace(settingsAt("adopt"), "/adopt")
                + (pro ? "" : "<fieldset disabled style=\"border:0;margin:0;padding:0\">")
                + field("text", "join_code", "Code under the other panel's Join QR", "",
                        " inputmode=\"numeric\" autocomplete=\"off\"", null)
                + (founding ? fieldWithId("f-fleet_name", "text", "fleet_name",
                        "Name of the new fleet", "", "", null).replace(MACHINE_TEXT, "") : "")
                + "<p class=\"hint\">Add looks for the panel on this network for up to 30"
                + " seconds.</p>"
                + (pro ? sectionFormEnd("Add")
                        : sectionFormEnd("Add").replace("</form>", "</fieldset></form>"));
    }

    private String inviteBlock() {
        if (!KioskRuntimeState.fleetListening() || KioskConfig.fleetIdOf(context).isEmpty()) {
            return "";
        }
        boolean pro = FleetServer.proStatus(context).pro;
        return "<div class=\"fleet-invite\" id=\"fleet-invite\">"
                + (pro ? "" : "<p class=\"hint\">" + escapeHtml(FleetServer.proLine(context))
                        + "</p>")
                + "<div class=\"actions\"><button type=\"button\" class=\"tonal\""
                + " id=\"fleet-invite-open\"" + (pro ? "" : " disabled")
                + ">Invite a new panel</button></div>"
                + "<div class=\"fleet-join\" id=\"fleet-invite-box\" hidden>"
                + "<img id=\"fleet-invite-qr\" alt=\"Invitation QR\""
                + " width=\"240\" height=\"240\" hidden>"
                + fullScreenButton("fleet-invite-qr", "fleet-invite-left")
                + "<p id=\"fleet-invite-left\" aria-live=\"polite\"></p>"
                + "<p id=\"fleet-invite-line\" aria-live=\"polite\"></p>"
                + "<div class=\"actions\">"
                + "<button type=\"button\" class=\"text\" id=\"fleet-invite-cancel\">Cancel"
                + " invitation</button></div></div>"
                + "<p class=\"hint bad\" id=\"fleet-invite-error\" role=\"alert\" hidden></p>"
                + "</div>";
    }

    private static final String BLANK_KEEPS = "Blank keeps the current one.";
    static final String DISPLAY_OFF_MEANING = "Automatic turns the screen off if this device"
            + " wakes reliably, else shows the black film. A screen turned off wakes with the"
            + " power key or Display on, not a touch. The timing is set in Ambient.";

    static String followsLine(java.util.Map<String, Object> entry) {
        return (FleetDocument.followsFleet(entry) ? "Follows" : "Does not follow")
                + " the fleet's shared settings; set on that panel, in All panels.";
    }

    static final String REMOVE_CONSEQUENCE = "The panel is taken off the fleet's list on every"
            + " panel and no longer trusted. Joining again takes a new code, and the panel then"
            + " belongs to no group.";

    static final String OPEN_ONCE_MEANING = "Open once shows the address now, until the next"
            + " restart; a saved address stays the dashboard.";

    static final String ON_WAKE_MEANING = "When the display comes back on, Ambient first shows"
            + " Ambient and a touch opens the dashboard; Dashboard at once goes straight to the dashboard.";

    static final String ALERTS_SEND_TO = "Send alerts to";
    static final String ALERTS_READY = "Ready-made alerts";
    static String readyMadeSummary(Context context) {
        if (KioskConfig.fleetIdOf(context).isEmpty()) {
            return null;
        }
        FleetAlerts.Settings alerts = KioskConfig.alertsOf(context);
        return !alerts.anyChannel() ? "No channel yet"
                : alerts.readyMadeOn() + " of " + FleetAlerts.READY_MADE + " on";
    }

    static final String ALERTS_NO_CHANNEL = "No channel yet. With a channel set, the ready-made"
            + " alerts start sending.";
    static String removeSaved(String label) {
        String name = label.replaceAll(" \\(.*\\)$", "");
        return "Remove the saved " + Character.toLowerCase(name.charAt(0)) + name.substring(1);
    }

    static final String ALERTS_TEST = "Sends to the addresses saved above, from this panel.";

    private static String speakerSummary(KioskConfig config) {
        String state = KioskRuntimeState.speakerState();
        return (!config.networkSpeaker ? "Speaker off" : "on".equals(state) ? "Speaker on"
                : "Speaker not on") + (config.volumeButtonsDisabled ? " · buttons off"
                        : " · buttons on");
    }

    private String speakerBody(KioskConfig config, String notice, String noticeSection) {
        String state = KioskRuntimeState.speakerState();
        return sharedLine("speaker") + "<div class=\"switches\">"
                + switchRow("network-speaker", "Network speaker",
                        " data-setting=\"network_speaker\"", config.networkSpeaker)
                + "</div>"
                + "<p class=\"hint\">While the speaker is on, anyone on your network can play sound"
                + " here.</p>"
                + (config.networkSpeaker && !"on".equals(state)
                        ? "<p class=\"hint bad\">Not on: " + escapeHtml(state) + ".</p>" : "")
                + sectionFormStart("speaker", notice, noticeSection)
                + field("number", "network_speaker_port", "Port",
                        Integer.toString(config.networkSpeakerPort))
                + sectionFormEnd("Save")
                + "<div class=\"switches\">"
                + switchRow("volume-buttons-disabled", "Disable volume buttons",
                        " data-setting=\"volume_buttons_disabled\"",
                        KioskConfig.volumeButtonsDisabled(context))
                + "</div>";
    }

    static final String ESPHOME_NOTE = "Lets a smart home with an ESPHome integration add this"
            + " panel: the screen and status lights, the sensors, touches and NFC tags. After"
            + " switching on, the panel waits ten minutes to be added.";
    static final String ESPHOME_PAIR_AGAIN = "The smart home that added this panel loses the"
            + " connection, and for ten minutes a smart home can add the panel again.";

    private String espHomeBody(KioskConfig config, String notice, String noticeSection) {
        return "<div class=\"switches\">"
                + switchRow("esphome", "ESPHome API", " data-setting=\"esphome\"",
                        config.espHome)
                + "</div>"
                + "<p class=\"hint\">" + escapeHtml(ESPHOME_NOTE) + "</p>"
                + "<p class=\"hint\" id=\"esphome-state\">"
                + escapeHtml(EspHomeServer.stateLine(config)) + ".</p>"
                + sectionFormStart("esphome", notice, noticeSection)
                + field("number", "esphome_port", "Port", Integer.toString(config.espHomePort))
                + sectionFormEnd("Save")
                + "<form method=\"post\" action=\"" + settingsAt("esphome") + "\">"
                + "<input type=\"hidden\" name=\"section\" value=\"esphome\">"
                + "<input type=\"hidden\" name=\"esphome_action\" value=\"pair_again\">"
                + "<div class=\"actions tight\"><button type=\"submit\" class=\"danger\""
                + " data-confirm=\"" + escapeHtml(ESPHOME_PAIR_AGAIN) + "\">Pair again</button>"
                + "</div></form>";
    }

    private String webAdminBody(KioskConfig config, String notice, String noticeSection) {
        return sharedLine("web_admin") + sectionFormStart("webadmin", notice, noticeSection)
                + baselineField(Integer.toString(config.httpPort))
                + field("number", "http_port", "Port", Integer.toString(config.httpPort))
                + field("password", "http_admin_password", "Admin password", "", "",
                        "At least " + MIN_ADMIN_PASSWORD_LENGTH + " characters. " + BLANK_KEEPS)
                + sectionFormEnd("Save")
                + certificateControls(notice, noticeSection);
    }

    /** Outside the form of port and password, since forms do not nest. */
    private String certificateControls(String notice, String noticeSection) {
        KioskConfig facts = KioskConfig.certificateFacts(context);
        AdminCertificate certificate = served;
        boolean kept = !facts.httpUploadSha256.isEmpty();
        long now = System.currentTimeMillis();
        String radios = radioOf("http_certificate", "http_certificate",
                KioskConfig.CERTIFICATE_OWN, facts.httpCertificate,
                "<span class=\"text\"><span class=\"h\">This panel's own</span></span>")
                + radioOf("http_certificate", "http_certificate",
                        KioskConfig.CERTIFICATE_UPLOADED, facts.httpCertificate,
                        "<span class=\"text\"><span class=\"h\">Uploaded</span><span class=\"s"
                                + (AdminCertificate.uploadExpired(facts, now) ? " bad" : "") + "\">"
                                + escapeHtml(AdminCertificate.uploadLine(facts, now))
                                + "</span></span>", kept ? null : AdminCertificate.NOTHING_UPLOADED);
        String problem = certificate == null || certificate.uploadProblem == null ? ""
                : certificate.uploadProblem;
        return "<div class=\"certificate\" id=\"certificate\" data-lists-kind=\"certificate\" "
                + "data-lists=\"" + escapeHtml(AdminCertificate.stateKey(facts)) + "\">"
                + (notice != null && "certificate".equals(noticeSection)
                        ? noticeHtml(notice) : "")
                + choice("http_certificate", "Certificate", radios)
                + (problem.isEmpty() ? "" : "<p class=\"hint bad\">"
                        + escapeHtml(AdminCertificate.notServedSentence(problem, true)) + "</p>")
                + certificateHint(certificate)
                + "<form method=\"post\" action=\"" + settingsAt("webadmin") + "\" "
                + "enctype=\"multipart/form-data\" id=\"certificate-upload\">"
                + fileRow("certificate-file", "certificate", "Certificate")
                + fileRow("certificate-key", "key", "Private key")
                + "<div class=\"actions\"><button class=\"tonal\" type=\"submit\">"
                + "Upload</button></div></form>"
                + (kept ? "<form method=\"post\" action=\"" + settingsAt("webadmin") + "\" "
                        + "class=\"actions\" data-native=\"1\">"
                        + "<input type=\"hidden\" name=\"section\" value=\"certificate\">"
                        + "<input type=\"hidden\" name=\"sha256\" value=\""
                        + escapeHtml(facts.httpUploadSha256) + "\">"
                        + "<button type=\"submit\" class=\"danger\" data-confirm=\""
                        + escapeHtml(deleteQuestion(AdminCertificate.mainName(facts)) + " "
                                + AdminCertificate.DELETE_CONSEQUENCE)
                        + "\">Delete</button></form>"
                        : "")
                + "</div>";
    }

    private static String fileRow(String id, String name, String label) {
        return fileRow(id, name, label, ".pem,.crt,.cer,.key,.txt");
    }

    private static String fileRow(String id, String name, String label, String accept) {
        return "<div class=\"uploadrow\">"
                + "<input type=\"file\" id=\"" + id + "\" name=\"" + name + "\" "
                + "accept=\"" + accept + "\" class=\"offscreen\" "
                + "data-chosen=\"" + id + "-chosen\">"
                + "<label class=\"filebutton\" for=\"" + id + "\">" + glyph("upload")
                + label + "</label>"
                + "<span class=\"chosen\" id=\"" + id + "-chosen\">No file chosen</span>"
                + "</div>";
    }

    private void handleCertificateUpload(Map<String, String> headers, byte[] body,
            OutputStream output, boolean fromPage) throws IOException {
        String boundary = MultipartForm.boundaryOf(headers.get("content-type"));
        java.util.List<MultipartForm.Part> parts = boundary == null
                ? java.util.Collections.emptyList() : MultipartForm.parse(body, boundary);
        String certificateText = "";
        String keyText = "";
        for (MultipartForm.Part part : parts) {
            if (part.name.equals("certificate")) {
                certificateText = new String(part.data, StandardCharsets.UTF_8);
            } else if (part.name.equals("key")) {
                keyText = new String(part.data, StandardCharsets.UTF_8);
            }
        }
        String problem;
        if (boundary == null) {
            problem = "the request was not a file upload";
        } else if (parts.isEmpty() && body.length > 0) {
            problem = "the upload did not arrive complete; please try again";
        } else {
            problem = AdminCertificate.upload(context, certificateText, keyText);
            // Read again whatever the answer: a pair that could not be kept was forgotten.
            reloadCertificate();
            KioskService.publishTelemetrySoon(context);
        }
        answerCertificateChange(fromPage, problem == null ? null : "Not uploaded: " + problem + ".",
                output);
    }

    private void handleMqttClientUpload(Map<String, String> headers, byte[] body,
            OutputStream output) throws IOException {
        String boundary = MultipartForm.boundaryOf(headers.get("content-type"));
        java.util.List<MultipartForm.Part> parts = boundary == null
                ? java.util.Collections.emptyList() : MultipartForm.parse(body, boundary);
        String certificateText = "";
        String keyText = "";
        for (MultipartForm.Part part : parts) {
            if (part.name.equals("certificate")) {
                certificateText = new String(part.data, StandardCharsets.UTF_8);
            } else if (part.name.equals("key")) {
                keyText = new String(part.data, StandardCharsets.UTF_8);
            }
        }
        String problem;
        if (boundary == null) {
            problem = "the request was not a file upload";
        } else if (parts.isEmpty() && body.length > 0) {
            problem = "the upload did not arrive complete; please try again";
        } else {
            problem = MqttController.keepClientCertificate(context, certificateText, keyText);
        }
        if (problem == null) {
            KioskService.reloadConfiguration(context);
            KioskService.publishTelemetrySoon(context);
            writeResponse(output, 303, "text/plain", bytes("done"),
                    Collections.singletonMap("Location", settingsAt("mqtt")));
        } else {
            writeResponse(output, 400, "text/html; charset=utf-8",
                    bytes(buildSettingsPage("Not uploaded: " + problem + ".", "mqtt")));
        }
    }

    /**
     * The page's form carries the SHA-256 of the upload it showed, so a renewal that landed
     * meanwhile is not deleted in its place.
     */
    private void handleCertificateDelete(Map<String, String> form, OutputStream output,
            boolean fromPage) throws IOException {
        String problem = AdminCertificate.removeUpload(context, form.get("sha256"));
        if (problem == null) {
            reloadCertificate();
            KioskService.publishTelemetrySoon(context);
        }
        answerCertificateChange(fromPage, problem == null ? null : "Not deleted: " + problem + ".",
                output);
    }

    private void answerCertificateChange(boolean fromPage, String refusal, OutputStream output)
            throws IOException {
        if (fromPage && refusal == null) {
            writeResponse(output, 303, "text/plain", bytes("done"),
                    Collections.singletonMap("Location", settingsAt("webadmin")));
        } else if (fromPage) {
            writeResponse(output, 400, "text/html; charset=utf-8",
                    bytes(buildSettingsPage(refusal, "certificate")));
        } else {
            JSONObject response = new JSONObject();
            try {
                response.put("status", refusal == null ? "accepted" : "rejected");
                response.put("detail", refusal == null ? "saved" : refusal);
            } catch (JSONException impossible) {
                throw new IllegalStateException(impossible);
            }
            writeResponse(output, refusal == null ? 200 : 400, "application/json",
                    bytes(response.toString()));
        }
    }

    private String sequencesBody(KioskConfig config, String notice, String noticeSection) {
        return sectionFormStart("sequences", notice, noticeSection)
                + "<input type=\"hidden\" name=\"sequence_baseline\" value=\""
                + escapeHtml(config.settingsSequence + "|" + config.launcherSequence) + "\">"
                + (config.touchscreen
                        ? "<p class=\"hint\">Corner taps: TL, TR, BL, BR, separated by commas, "
                                + EscapeSequence.MIN_LENGTH + " to " + EscapeSequence.MAX_LENGTH
                                + ".</p>"
                                + field("text", "settings_sequence", "Open settings",
                                        config.settingsSequence)
                                + field("text", "launcher_sequence", "Go to home screen",
                                        config.launcherSequence)
                        : "<p class=\"hint\">" + escapeHtml(NO_TOUCH_WAY_IN) + "</p>")
                + "<p class=\"hint\">Optional PIN, asked after either combination: "
                + EscapePin.MIN_LENGTH + " to " + EscapePin.MAX_LENGTH
                + " digits. " + (KioskConfig.escapePinSet(context) ? "One is set." : "None is set.")
                + "</p>"
                + field("password", "escape_pin", "PIN", "", "", BLANK_KEEPS)
                + (KioskConfig.escapePinSet(context)
                        ? sectionFormEnd("Save", "<button type=\"submit\" class=\"danger\""
                                + " name=\"escape_pin_clear\" value=\"1\">Remove the PIN</button>")
                        : sectionFormEnd("Save"));
    }

    private String camerasBody() {
        StringBuilder rows = new StringBuilder();
        for (Cameras.Camera camera : KioskConfig.camerasOf(context)) {
            rows.append(linkRow("/cameras?id=" + urlEncode("c:" + camera.name), "cameras",
                    camera.name, Cameras.rowLine(camera.url), null, ""));
        }
        return (rows.length() == 0 ? "" : "<ul class=\"list seg\">" + rows + "</ul>")
                + "<div class=\"actions" + (rows.length() == 0 ? " top0" : "") + "\">"
                + "<a class=\"btn text\" href=\"/cameras\">More camera settings" + glyph("next")
                + "</a></div>";
    }

    private static String integrationsSummary() {
        org.json.JSONArray block = KioskRuntimeState.integrations();
        if (block.length() == 0) {
            return "None yet";
        }
        int running = 0;
        for (int index = 0; index < block.length(); index++) {
            org.json.JSONObject entry = block.optJSONObject(index);
            if (entry != null && entry.optBoolean("enabled")) {
                running++;
            }
        }
        return running + " of " + block.length() + " on";
    }

    private static String integrationSwitch(String id, String name, boolean on, String suffix) {
        String key = escapeHtml(id);
        return "<input type=\"checkbox\" class=\"sw\" id=\"integration-" + key + suffix
                + "\" data-setting=\"integration_" + key + "\" aria-label=\"" + escapeHtml(name)
                + "\"" + (on ? " checked" : "") + ">";
    }

    private String integrationsBody() {
        org.json.JSONArray block = KioskRuntimeState.integrations();
        StringBuilder rows = new StringBuilder();
        for (int index = 0; index < block.length(); index++) {
            org.json.JSONObject entry = block.optJSONObject(index);
            if (entry == null) {
                continue;
            }
            rows.append(linkRow("/integrations?id=" + urlEncode("i:" + entry.optString("id")),
                    "integrations", entry.optString("name"), integrationLine(entry), null,
                    integrationSwitch(entry.optString("id"), entry.optString("name"),
                            entry.optBoolean("enabled"), "-home")));
        }
        return "<div id=\"integrations-body\"" + listsAttributes("integrations_home") + ">"
                + (rows.length() == 0 ? "<div class=\"empty\"><p class=\"h\">No integrations"
                        + " yet</p></div>"
                        : "<ul class=\"list seg\">" + rows + "</ul>")
                + "<div class=\"actions\"><a class=\"btn text\" href=\"/integrations\">"
                + (rows.length() == 0 ? "Add an integration" : "More integration settings")
                + glyph("next") + "</a></div></div>";
    }

    private static String integrationLine(org.json.JSONObject entry) {
        if (!entry.optBoolean("enabled")) {
            return "Off";
        }
        if (!"ok".equals(entry.optString("state"))) {
            return entry.optString("status");
        }
        org.json.JSONObject values = entry.optJSONObject("values");
        java.util.Iterator<String> ids = values == null
                ? java.util.Collections.emptyIterator() : values.keys();
        while (ids.hasNext()) {
            org.json.JSONObject value = values.optJSONObject(ids.next());
            if (value != null) {
                return (values.length() > 1 ? value.optString("name") + " " : "")
                        + valueWords(value);
            }
        }
        return entry.optString("status");
    }

    private static String valueWords(org.json.JSONObject value) {
        if (!value.optBoolean("available") || value.isNull("value")) {
            return "unknown";
        }
        switch (value.optString("type")) {
            case "flag":
                return value.optBoolean("value") ? "on" : "off";
            case "text":
                return "\"" + value.optString("value") + "\"";
            case "time":
                return IntegrationSettings.timeWords((long) value.optDouble("value"));
            default: {
                double number = value.optDouble("value");
                String figure = number == Math.rint(number) && Math.abs(number) < 1e15
                        ? Long.toString((long) number) : Double.toString(number);
                String unit = value.optString("unit");
                return unit.isEmpty() ? figure : figure + " " + unit;
            }
        }
    }

    private String buildIntegrationsPage(String notice, String selected, boolean detailPage,
            Map<String, String> typed) {
        java.util.List<Integrations.Instance> instances = KioskConfig.integrationsOf(context);
        org.json.JSONArray block = KioskRuntimeState.integrations();
        java.util.Map<String, org.json.JSONObject> status = new java.util.HashMap<>();
        for (int index = 0; index < block.length(); index++) {
            org.json.JSONObject entry = block.optJSONObject(index);
            if (entry != null) {
                status.put(entry.optString("id"), entry);
            }
        }
        String chosen = integrationItemOrFirst(selected, instances);
        StringBuilder rows = new StringBuilder();
        for (Integrations.Instance instance : instances) {
            String id = "i:" + instance.id;
            org.json.JSONObject entry = status.get(instance.id);
            rows.append(navRow(linkRow("/integration?id=" + urlEncode(id), "integrations",
                    instance.name, entry == null ? "" : integrationLine(entry), null,
                    integrationSwitch(instance.id, instance.name, instance.enabled, "")),
                    id, id.equals(chosen)));
        }
        StringBuilder offered = new StringBuilder();
        for (Integrations.Definition definition : Integrations.DEFINITIONS.values()) {
            if ("business".equals(definition.edition)) {
                continue;
            }
            String id = "d:" + definition.id;
            offered.append(linkRow("/integration?id=" + urlEncode(id), "integrations",
                    definition.name, definition.summary, null, glyph("next"))
                    .replace("<a class=\"rowlink plain\"", "<a data-pane=\"" + id
                            + "\" class=\"rowlink plain\""));
        }
        String nav = "<section class=\"card nav\" id=\"integrations-nav\""
                + listsAttributes("integrations_page") + "><div class=\"cardhead\">"
                + "<h2>Integrations</h2><span class=\"count\">"
                + escapeHtml(integrationsSummary()) + "</span></div>"
                + (rows.length() == 0 ? "<p class=\"hint\">No integrations yet.</p>"
                        : "<ul class=\"list seg\">" + rows + "</ul>")
                + (instances.size() >= Integrations.MAX_INSTANCES ? ""
                        : "<div class=\"actions\"><a class=\"btn tonal\" href=\"/integration?id=add\""
                                + " data-pane=\"add\">" + glyph("plus") + "Add an integration</a></div>")
                + "</section>";
        StringBuilder detail = new StringBuilder();
        for (Integrations.Instance instance : instances) {
            String id = "i:" + instance.id;
            detail.append(pane(id, chosen, integrationForm(instance,
                    Integrations.DEFINITIONS.get(instance.definition), status.get(instance.id),
                    id.equals(chosen) ? typed : null)));
        }
        if (instances.size() < Integrations.MAX_INSTANCES) {
            detail.append(pane("add", chosen, "<section class=\"card\"><h2>Add an integration"
                    + "</h2><ul class=\"list\">" + offered + "</ul></section>"));
            for (Integrations.Definition definition : Integrations.DEFINITIONS.values()) {
                if ("business".equals(definition.edition)) {
                    continue;
                }
                String id = "d:" + definition.id;
                detail.append(pane(id, chosen, integrationForm(null, definition, null,
                        id.equals(chosen) ? typed : null)));
            }
        }
        boolean fresh = chosen.startsWith("d:");
        return pageStart(!detailPage ? "Integrations" : chosen.equals("add")
                        ? "Add an integration" : fresh ? "New integration" : "Edit integration",
                null, detailPage ? "/integrations" : settingsAt("integrations"))
                + (notice == null ? "" : noticeHtml(notice))
                + listDetail("integrations", detailPage, nav, detail.toString(),
                        " data-base=\"/integrations?id=\" data-list=\"/integrations\"")
                + pageEnd();
    }

    private static String integrationItemOrFirst(String item,
            java.util.List<Integrations.Instance> instances) {
        boolean room = instances.size() < Integrations.MAX_INSTANCES;
        if (item != null) {
            if (room && (item.equals("add") || item.startsWith("d:")
                    && Integrations.DEFINITIONS.containsKey(item.substring(2)))) {
                return item;
            }
            for (Integrations.Instance instance : instances) {
                if (item.equals("i:" + instance.id)) {
                    return item;
                }
            }
        }
        return instances.isEmpty() ? "add" : "i:" + instances.get(0).id;
    }

    private static String integrationForm(Integrations.Instance instance,
            Integrations.Definition definition, org.json.JSONObject entry,
            Map<String, String> typed) {
        boolean fresh = instance == null;
        if (definition == null) {
            return "<section class=\"card\"><h2>" + escapeHtml(instance.name) + "</h2>"
                    + "<p class=\"hint\">This version of Muralis does not have the "
                    + escapeHtml(instance.definition) + " integration: it comes from a newer version, or it was removed."
                    + "</p><form method=\"post\" action=\"/integrations\"><input type=\"hidden\""
                    + " name=\"id\" value=\"" + escapeHtml(instance.id) + "\"><div class=\"actions\">"
                    + "<button type=\"submit\" class=\"danger\" name=\"what\" value=\"remove\""
                    + " data-confirm=\"" + escapeHtml(removeQuestion("Remove \"" + instance.name
                            + "\"?", IntegrationSettings.REMOVED)) + "\">Remove</button></div>"
                    + "</form></section>";
        }
        String sfx = fresh ? "-" + definition.id : "-" + instance.id;
        StringBuilder form = new StringBuilder();
        form.append("<form method=\"post\" action=\"/integrations\" class=\"card\">")
                .append("<h2>").append(escapeHtml(fresh ? definition.name : instance.name))
                .append("</h2>");
        if (fresh) {
            form.append("<p class=\"hint\">").append(escapeHtml(definition.summary))
                    .append("</p>");
        } else if (entry != null) {
            form.append("<p class=\"hint\">").append(instance.name.equals(definition.name) ? ""
                    : escapeHtml(definition.name) + " · ")
                    .append(escapeHtml(entry.optString("status"))).append("</p>");
            org.json.JSONObject values = entry.optJSONObject("values");
            if (values != null && values.length() > 0 && "ok".equals(entry.optString("state"))) {
                StringBuilder list = new StringBuilder();
                java.util.Iterator<String> ids = values.keys();
                while (ids.hasNext()) {
                    org.json.JSONObject value = values.optJSONObject(ids.next());
                    if (value != null) {
                        list.append("<li class=\"two\"><span class=\"text\"><span class=\"h\">")
                                .append(escapeHtml(valueWords(value)))
                                .append("</span><span class=\"s\">")
                                .append(escapeHtml(value.optString("name") + " · "
                                        + value.optString("sensor")))
                                .append("</span></span></li>");
                    }
                }
                form.append("<ul class=\"list seg values\">").append(list).append("</ul>");
            }
        }
        form.append("<input type=\"hidden\" name=\"id\" value=\"")
                .append(fresh ? "" : escapeHtml(instance.id)).append("\">")
                .append("<input type=\"hidden\" name=\"definition\" value=\"")
                .append(escapeHtml(definition.id)).append("\">");
        String name = typed != null ? typed.getOrDefault("name", "")
                : fresh ? definition.name : instance.name;
        form.append(fieldWithId("n" + sfx, "text", "name", "Name", name, "", null)
                .replace(MACHINE_TEXT, ""));
        for (Integrations.Field field : definition.fields) {
            String id = "f" + sfx + "-" + field.id;
            String key = "f_" + field.id;
            // A secret box renders empty, also after a Try or a refusal: what was typed into it is
            // never sent back to the browser.
            String value = field.secret ? "" : typed != null ? typed.getOrDefault(key, "")
                    : fresh ? "" : instance.settings.getOrDefault(field.id, "");
            boolean stored = !fresh && entry != null && jsonArrayHas(
                    entry.optJSONArray("secrets_set"), field.id);
            String support = field.secret && stored ? BLANK_KEEPS
                    : !field.hint.isEmpty() ? field.hint : null;
            if (field.kind == Integrations.Kind.CHOICE) {
                String current = value.isEmpty() ? field.fallback : value;
                StringBuilder options = new StringBuilder();
                for (String option : field.options) {
                    options.append("<option value=\"").append(escapeHtml(option)).append("\"")
                            .append(option.equals(current) ? " selected" : "").append(">")
                            .append(escapeHtml(option)).append("</option>");
                }
                form.append(selectField(id, key, field.label, null, options.toString(),
                        support));
            } else {
                String type = field.secret ? "password"
                        : field.kind == Integrations.Kind.NUMBER ? "number" : "text";
                String extra = field.kind == Integrations.Kind.URL ? " inputmode=\"url\""
                        : field.kind == Integrations.Kind.NUMBER
                                ? " min=\"" + field.min + "\" max=\"" + field.max + "\"" : "";
                if (!field.secret && !field.fallback.isEmpty()) {
                    extra += " placeholder=\"" + escapeHtml(field.fallback) + "\"";
                }
                boolean optional = !field.required && field.fallback.isEmpty();
                form.append(fieldWithId(id, type, key, field.label
                        + (optional ? " (optional)" : ""), value, extra, support));
            }
        }
        form.append("<div class=\"actions\"><button type=\"submit\" class=\"primary\""
                + " name=\"what\" value=\"save\">").append(fresh ? "Add" : "Save")
                .append("</button><button type=\"submit\" name=\"what\" value=\"test\">Try"
                        + "</button>");
        if (!fresh) {
            form.append("<button type=\"submit\" class=\"danger\" name=\"what\""
                            + " value=\"remove\" data-confirm=\"")
                    .append(escapeHtml(removeQuestion("Remove \"" + instance.name + "\"?",
                            IntegrationSettings.REMOVED)))
                    .append("\">Remove</button>");
        }
        form.append("</div>");
        return form.append("</form>").toString();
    }

    private static boolean jsonArrayHas(org.json.JSONArray array, String value) {
        for (int index = 0; array != null && index < array.length(); index++) {
            if (value.equals(array.optString(index))) {
                return true;
            }
        }
        return false;
    }

    private void postIntegration(Map<String, String> form, OutputStream output)
            throws IOException {
        String what = form.getOrDefault("what", "");
        String id = form.getOrDefault("id", "").trim();
        String definition = form.getOrDefault("definition", "").trim();
        Map<String, String> values = new java.util.LinkedHashMap<>();
        for (Map.Entry<String, String> entry : form.entrySet()) {
            if (entry.getKey().startsWith("f_")) {
                values.put(entry.getKey().substring(2), entry.getValue());
            }
        }
        String item = id.isEmpty() ? "d:" + definition : "i:" + id;
        String notice;
        boolean refused;
        Map<String, String> keep = null;
        switch (what) {
            case "save": {
                IntegrationSettings.Saved saved = IntegrationSettings.save(context, id,
                        definition, form.getOrDefault("name", ""), values);
                refused = saved.problem != null;
                notice = refused ? "Not saved: " + saved.problem + "." : id.isEmpty()
                        ? "Added. The first values arrive shortly." : "Saved.";
                if (refused) {
                    keep = form;
                } else {
                    item = "i:" + saved.id;
                }
                break;
            }
            case "test":
                notice = IntegrationSettings.test(context, id, definition, values);
                refused = notice.startsWith("Not ");
                keep = form;
                break;
            case "remove": {
                String problem = IntegrationSettings.remove(context, id);
                refused = problem != null;
                notice = refused ? "Not removed: " + problem + "." : "Removed.";
                item = null;
                break;
            }
            default:
                notice = "Not done: unknown action.";
                refused = true;
        }
        writeResponse(output, refused ? 400 : 200, "text/html; charset=utf-8",
                bytes(buildIntegrationsPage(notice, item, false, keep)));
    }

    private static String themeToggle() {
        return "<button type=\"button\" class=\"ib themetoggle\" id=\"theme-toggle\""
                + " title=\"Day and night\" aria-label=\"Day and night\">"
                + "<span class=\"m-light\">" + glyph("sun") + "</span>"
                + "<span class=\"m-dark\">" + glyph("moon") + "</span>"
                + "<span class=\"m-system\">" + glyph("auto") + "</span></button>";
    }

    private String displayBody() {
        return sharedLine("display")
                + brightnessControl()
                + autoBrightnessControl()
                + writeSettingsHint()
                + orientationControl()
                + displayOffControl()
                + statusLightControl();
    }

    private String statusLightControl() {
        StatusLight.State light = KioskConfig.statusLightOf(context);
        String current = StatusLight.formatColor(light.color);
        StringBuilder colours = new StringBuilder();
        if (StatusLight.nameOf(light.color) == null) {
            colours.append(selectOption(current, current, current));
        }
        for (String[] named : StatusLight.NAMED) {
            colours.append(selectOption(named[1], named[0], current));
        }
        return "<div class=\"switches\">"
                + switchRow("status-light", "Status light",
                        " data-setting=\"status_light\"", light.on)
                + "</div>"
                + selectField("status-light-color", null, "Status light colour",
                        "status_light_color", colours.toString(), null);
    }

    private String screensaverBody() {
        ScreensaverPolicy.Settings saver = KioskConfig.screensaverOf(context);
        boolean problem = saver.enabled()
                && ScreensaverPolicy.modeProblem(saver.mode, saver.url) != null;
        return sharedLine("ambient")
                + choice("ambient_mode", "Mode", screensaverModeOptions(saver))
                + "<p class=\"hint" + (problem ? " bad" : "") + "\" id=\"ambient-note\">"
                + escapeHtml(ScreensaverPolicy.describe(saver, KioskRuntimeState.screensaverActive()))
                + "</p>"
                + "<div class=\"actions\">"
                + "<a class=\"btn text" + (ScreensaverPolicy.OFF.equals(saver.mode) ? " gone" : "")
                + "\" id=\"ambient-more\" href=\"/ambient\">More Ambient settings"
                + glyph("next") + "</a></div>";
    }

    private String statsBody(KioskConfig config) {
        return "<pre id=\"stats\">loading...</pre>"
                + switchRow("stats-overlay", "Stats overlay",
                        " data-setting=\"stats_overlay\"", config.statsOverlay);
    }

    /** Empty until the first poll, since a "loading" word in a log would read as a log line. */
    private String logBody() {
        return "<div class=\"logbar\" id=\"logbar\">"
                + "<div class=\"levels\" role=\"group\" aria-label=\"What the log shows\">"
                + "<button type=\"button\" class=\"lvl\" data-level=\"V\" data-own=\"1\""
                + " aria-pressed=\"true\">Muralis</button>"
                + "<button type=\"button\" class=\"lvl\" data-level=\"E\" aria-pressed=\"false\" aria-label=\"Errors\" title=\"Errors\">E</button>"
                + "<button type=\"button\" class=\"lvl\" data-level=\"W\" aria-pressed=\"false\" aria-label=\"Warnings\" title=\"Warnings\">W</button>"
                + "<button type=\"button\" class=\"lvl\" data-level=\"V\" aria-pressed=\"false\">All</button>"
                + "</div>"
                + "<span class=\"logcount\" id=\"log-count\"></span>"
                + "<label class=\"logsearch\">" + glyph("search")
                + "<input type=\"search\" id=\"log-q\" autocomplete=\"off\""
                + " aria-label=\"Search the log\"></label>"
                + "<button type=\"button\" class=\"ib\" id=\"log-pause\" title=\"Pause\""
                + " aria-label=\"Pause\">" + glyph("pause") + glyph("play") + "</button>"
                + "<button type=\"button\" class=\"ib\" id=\"log-copy\" title=\"Copy\""
                + " aria-label=\"Copy\">" + glyph("copy") + "</button>"
                + "<button type=\"button\" class=\"ib\" id=\"log-download\" title=\"Download\""
                + " aria-label=\"Download\">" + glyph("download") + "</button>"
                + "<button type=\"button\" class=\"ib\" id=\"log-clear\" title=\"Clear\""
                + " aria-label=\"Clear\">" + glyph("clear") + "</button>"
                + "</div>"
                + "<pre id=\"log\" role=\"log\" tabindex=\"0\" aria-label=\"The app's log\"></pre>";
    }

    private static String commandsMenu() {
        return "<div class=\"overflow\"><button type=\"button\" class=\"ib\" id=\"commands-button\""
                + " aria-haspopup=\"menu\" aria-expanded=\"false\" aria-controls=\"commands-menu\""
                + " title=\"Commands\" aria-label=\"Commands\">"
                + glyph("more") + "</button>"
                + "<div class=\"m3menu\" id=\"commands-menu\" role=\"menu\">"
                + quickAction("panel.dashboard", "Open dashboard", "", "dash")
                + quickAction("panel.settings", "Open settings", "", "esc")
                + "<form class=\"cmd\" method=\"post\" action=\"/api/command\">"
                + "<input type=\"hidden\" name=\"cmnd\" value=\"panel.home_screen\">"
                + "<button type=\"submit\" data-confirm=\"" + escapeHtml(leaveQuestion(null))
                + "\">" + glyph("open") + "Go to home screen</button></form>"
                + quickAction("display.wake", "Display on", "", "sun")
                + quickAction("display.visual_off", "Display off", "", "moon")
                + quickAction("dashboard.reload", "Reload dashboard", "", "reload")
                + quickAction("app.restart", "Restart app", "", "power")
                + quickAction("system.reboot", "Reboot", "", "reboot")
                + "</div></div>";
    }



    /** Nothing is added to the document, so it reads as the published one. */
    private String renderLegalPage(String title, int rawRes) {
        StringBuilder html = new StringBuilder(pageStart(title, null, settingsAt("panel")));
        html.append("<div class=\"doc one\">");
        for (String block : readRawText(rawRes).trim().split("\n\\s*\n")) {
            String content = block.trim();
            if (content.isEmpty()) {
                continue;
            }
            boolean heading = content.equals(content.toUpperCase(Locale.ROOT))
                    && content.chars().anyMatch(Character::isLetter);
            html.append(heading ? "<h2>" : "<p class=\"doc\">")
                    .append(escapeHtml(content))
                    .append(heading ? "</h2>" : "</p>");
        }
        // Where the public copy lives. Sentence and URLs come from legal.xml, so this page and the
        // About screen cannot drift; the %1$s placeholder is replaced by a link, which is why the
        // two halves are escaped separately around it.
        String template = context.getString(R.string.legal_also_published);
        String publicUrl = context.getString(rawRes == R.raw.privacy
                ? R.string.legal_privacy_url : R.string.legal_terms_url);
        int urlAt = template.indexOf("%1$s");
        html.append("<p class=\"hint\">")
                .append(escapeHtml(template.substring(0, urlAt)))
                .append("<a href=\"").append(escapeHtml(publicUrl)).append("\">")
                .append(escapeHtml(publicUrl)).append("</a>")
                .append(escapeHtml(template.substring(urlAt + 4))).append(".</p>");
        html.append("</div>").append(themeScript).append("</main></body></html>");
        return html.toString();
    }

    private String readRawText(int rawRes) {
        try (InputStream in = context.getResources().openRawResource(rawRes);
                ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException unavailable) {
            Log.w(TAG, "Could not read document resource", unavailable);
            return "This document could not be loaded.";
        }
    }

    private String brightnessControl() {
        int percent = 70;
        String mode = "manual";
        boolean sensorInCharge = false;
        try {
            org.json.JSONObject display = kioskService.statsJson().optJSONObject("display");
            if (display != null) {
                sensorInCharge = display.optBoolean("auto", false);
                mode = describeBrightnessMode(display.optString("source"), sensorInCharge);
                // A dark panel reports zero, which this slider cannot show (its floor is 1%); the
                // mode label says "display off" and the slider keeps its resting position.
                if (!"display off".equals(mode)) {
                    percent = display.optInt("brightness_percent", 70);
                }
            }
        } catch (RuntimeException unavailable) {
        }
        percent = Math.max(1, Math.min(100, percent));
        // Stacked, not one flex row: a range input has an intrinsic minimum width, and the row
        // would be wider than a narrow phone's column.
        return "<label class=\"slider\">Brightness"
                + "<span class=\"readout\"><output id=\"brightness-value\">" + percent
                + "%</output> <small id=\"brightness-mode\">(" + mode + ")</small></span>"
                + "<input type=\"range\" id=\"brightness\" min=\"1\" max=\"100\" value=\""
                + percent + "\"" + (sensorInCharge ? " disabled" : "") + "></label>";
    }

    private static String describeBrightnessMode(String source, boolean autoMode) {
        if ("display_off".equals(source)) {
            return "display off";
        }
        if ("ambient".equals(source)) {
            return "ambient";
        }
        return autoMode ? "automatic" : "manual";
    }


    /**
     * A command and not a data-setting: a setting post only stores, while this has to turn the
     * panel now.
     */
    private String orientationControl() {
        String current = KioskConfig.orientationOf(context);
        StringBuilder options = new StringBuilder();
        for (String[] choice : KioskCommandDispatcher.ORIENTATION_WORDS) {
            if (!KioskConfig.ORIENTATION_AUTO.equals(choice[0])
                    || KioskService.hasAccelerometer(context)) {
                options.append(selectOption(choice[0], choice[1], current));
            }
        }
        return selectField("orientation", null, "Orientation", null, options.toString(), null);
    }

    /**
     * Any other address is refused before a file is opened, so this route cannot be pointed at a
     * file on the device.
     */
    private void serveThumbnail(String uri, OutputStream output) throws IOException {
        File thumb = PictureLibrary.get(context).thumbnail(uri);
        if (thumb == null) {
            writeResponse(output, 404, "text/plain", bytes("No thumbnail"));
            return;
        }
        byte[] data = java.nio.file.Files.readAllBytes(thumb.toPath());
        writeResponse(output, 200, "image/jpeg", data,
                Collections.singletonMap("Cache-Control", "private, max-age=86400"));
    }

    private void handlePictureUpload(Map<String, String> headers, byte[] body, String query,
            OutputStream output) throws IOException {
        Map<String, String> none = java.util.Collections.emptyMap();
        String boundary = MultipartForm.boundaryOf(headers.get("content-type"));
        if (boundary == null) {
            answerPictureChange(query, none,
                    "Not uploaded: the request was not a file upload.", false, output);
            return;
        }
        PictureLibrary library = PictureLibrary.get(context);
        int stored = 0;
        StringBuilder problems = new StringBuilder();
        java.util.List<MultipartForm.Part> parts = MultipartForm.parse(body, boundary);
        if (parts.isEmpty() && body.length > 0) {
            answerPictureChange(query, none,
                    "Not uploaded: the upload did not arrive complete. Please try again.",
                    false, output);
            return;
        }
        for (MultipartForm.Part part : parts) {
            if (part.filename.isEmpty() || part.data.length == 0) {
                continue;
            }
            String problem = part.data.length > MAX_PICTURE_BYTES
                    ? "larger than " + (MAX_PICTURE_BYTES / (1024 * 1024)) + " MB"
                    : library.saveLocal(queryValue(query, "album"), part.filename, part.data);
            if (problem == null) {
                stored++;
            } else if (problem.startsWith(PictureLibrary.STORED_NOT_ADDED)) {
                stored++;
                problems.append(problems.length() > 0 ? " " : "")
                        .append(part.filename).append(": ").append(problem).append('.');
            } else {
                problems.append(problems.length() > 0 ? " " : "")
                        .append(part.filename).append(": ").append(problem).append('.');
            }
        }
        KioskService.publishTelemetrySoon(context);
        String notice = stored == 0 && problems.length() == 0
                ? "Not uploaded: no file was chosen."
                : (stored > 0 ? stored + (stored == 1 ? " picture" : " pictures") + " stored."
                        : "Not uploaded.")
                        + (problems.length() > 0 ? " " + problems : "");
        answerPictureChange(query, none, notice, stored > 0, output);
    }


    private String pictureOptions(ScreensaverPolicy.Settings saver) {
        PictureLibrary library = PictureLibrary.get(context);
        StringBuilder transitions = new StringBuilder();
        for (String[] choice : KioskCommandDispatcher.AMBIENT_TRANSITION_WORDS) {
            transitions.append(selectOption(choice[0], choice[1], saver.transition));
        }
        StringBuilder fits = new StringBuilder();
        for (String[] choice : KioskCommandDispatcher.AMBIENT_FIT_WORDS) {
            fits.append(selectOption(choice[0], choice[1], saver.pictureFit));
        }
        StringBuilder corners = new StringBuilder();
        for (String[] choice : KioskCommandDispatcher.AMBIENT_CORNER_WORDS) {
            corners.append(selectOption(choice[0], choice[1], saver.creditCorner));
        }

        String picturesProblem = library.problem();
        return "<div id=\"ambient-pictures\""
                + (ScreensaverPolicy.PICTURES.equals(saver.mode) ? "" : " class=\"gone\"") + ">"
                + "<p class=\"hint" + (picturesProblem != null ? " bad" : "") + "\" id=\"ambient-pictures-note\">"
                + escapeHtml(library.state()) + "</p>"
                + fieldWithId("ambient-picture-s", "number", null,
                        "Picture duration (seconds)", String.valueOf(saver.pictureSeconds),
                        " data-setting=\"ambient_picture_seconds\" min=\"1\" max=\""
                                + ScreensaverPolicy.MAX_SECONDS + "\" step=\"1\"", null)
                + selectField("ambient-transition", null, "Transition",
                        "ambient_transition", transitions.toString(), null)
                + selectField("ambient-fit", null, "Picture fit",
                        "ambient_picture_fit", fits.toString(), null)
                + "<div class=\"switches\">"
                + switchRow("ambient-shuffle", "Shuffle",
                        " data-setting=\"ambient_shuffle\"", saver.shuffle)
                + switchRow("ambient-one", "One picture per start",
                        " data-setting=\"ambient_one_per_start\"", saver.onePerCycle)
                + switchRow("ambient-credit", "Credit line",
                        " data-setting=\"ambient_credit\"", saver.credit)
                + "</div>"
                + selectField("ambient-corner", null, "Credit corner",
                        "ambient_credit_corner", corners.toString(), null)
                + "</div>";
    }


    private String pictureLibraryBox() {
        ScreensaverPolicy.Settings saver = KioskConfig.screensaverOf(context);
        boolean shown = ScreensaverPolicy.PICTURES.equals(saver.mode);
        PlaylistDocument document = PictureLibrary.get(context).playlists().load();
        PlaylistDocument.Playlist playing = document.active();
        String current = playing == null ? "" : playing.name;
        StringBuilder albums = new StringBuilder(selectOption("", "No album", current));
        for (PlaylistDocument.Playlist album : document.all()) {
            albums.append(selectOption(album.name, album.name, current));
        }
        return "<div" + (shown ? "" : " class=\"gone\"") + " id=\"ambient-library\">"
                + "<section class=\"card\"><h2>Album</h2>"
                + selectField("ambient-album", null, "Ambient plays", "ambient_album",
                        albums.toString(), document.size() == 0 ? "No albums yet." : null)
                + "<div class=\"actions\"><a class=\"btn text\" href=\"/gallery\">Edit in Gallery"
                + glyph("next") + "</a></div></section></div>";
    }


    static String gallerySummary(Context context) {
        PictureLibrary library = PictureLibrary.get(context);
        int pictures = library.uploadCount();
        int albums = library.playlists().load().size();
        return pictures + (pictures == 1 ? " picture · " : " pictures · ") + albums
                + (albums == 1 ? " album" : " albums");
    }

    private String galleryBody() {
        PlaylistDocument document = PictureLibrary.get(context).playlists().load();
        StringBuilder rows = new StringBuilder();
        for (PlaylistDocument.Playlist album : document.all()) {
            int count = album.items.size();
            rows.append(linkRow("/album?id=" + urlEncode(album.id), "saver", album.name,
                    count + (count == 1 ? " picture" : " pictures")
                            + (album.active ? " · Ambient plays this album" : ""), null, glyph("next")));
        }
        return (rows.length() == 0 ? "<p class=\"hint\">No albums yet.</p>"
                : "<ul class=\"list\">" + rows + "</ul>")
                + "<div class=\"actions\"><a class=\"btn tonal\" href=\"/gallery?tab=pictures\">"
                + glyph("plus") + "Add pictures</a><a class=\"btn text\" href=\"/gallery\">"
                + "Open Gallery" + glyph("next") + "</a></div>";
    }

    private String buildGalleryPage(String notice, String tab, String at, int size) {
        boolean pictures = "pictures".equals(tab);
        PictureLibrary library = PictureLibrary.get(context);
        StringBuilder html = new StringBuilder(pageStart("Gallery", null, settingsAt("gallery")));
        if (notice != null && !notice.isEmpty()) {
            html.append(noticeHtml(notice));
        }
        html.append("<div class=\"segmented\" role=\"group\" aria-label=\"Gallery\">")
                .append("<a href=\"/gallery\" role=\"button\" aria-pressed=\"").append(!pictures)
                .append("\">").append(pictures ? "" : glyph("check")).append("Albums</a>")
                .append("<a href=\"/gallery?tab=pictures\" role=\"button\" aria-pressed=\"")
                .append(pictures).append("\">").append(pictures ? glyph("check") : "")
                .append("Pictures</a></div>");
        if (!pictures) {
            html.append("<section class=\"card\"><div id=\"album-table\">")
                    .append(playlistTable(library.playlists().load())).append("</div>")
                    .append("<p class=\"banner bad gone\" id=\"album-banner\" role=\"status\">")
                    .append("<span></span><button type=\"button\" class=\"dismiss\" ")
                    .append("aria-label=\"Close\">&times;</button></p></section>");
            return html.append(playlistScript).append(pageEnd()).toString();
        }
        html.append("<div class=\"two album gallery\">")
                .append("<section class=\"card\" id=\"album-folders\">")
                .append("<div class=\"cardhead\"><h2>Folders</h2>")
                .append("<button type=\"button\" class=\"ib\" id=\"tree-toggle\" title=\"Close every "
                        + "folder\" aria-label=\"Close every folder\">").append(glyph("unfold_less"))
                .append("</button></div>")
                .append("<div id=\"folder-list\">").append(folderList(browseLocation(at), "", size))
                .append("</div>").append(uploadForm(""))
                .append("</section>")
                .append("<section class=\"card\" id=\"album-content\">")
                .append("<div id=\"folder-content\">").append(folderContent(at, "", size))
                .append("</div></section></div>");
        return html.append(pictureScript).append(pageEnd()).toString();
    }

    private String buildPicturePage(String uri, String notice) {
        PictureLibrary library = PictureLibrary.get(context);
        if (!library.servable(uri)) {
            return pageStart("Picture", null, "/gallery?tab=pictures")
                    + "<p class=\"hint bad\">That picture is gone, or this panel may not read the picture.</p>"
                    + pageEnd();
        }
        String label = library.displayPath(uri);
        String name = label.substring(label.lastIndexOf('/') + 1);
        StringBuilder html = new StringBuilder(pageStart(name, null, "/gallery?tab=pictures"));
        if (notice != null && !notice.isEmpty()) {
            html.append(noticeHtml(notice));
        }
        PlaylistDocument document = library.playlists().load();
        java.util.List<String> usedBy = library.usersOf(uri, document);
        boolean off = library.hiddenCredits().contains(uri);
        String fallback = PictureSources.creditFromLabel(label);
        html.append("<div class=\"two picture\"><section class=\"card\">")
                .append("<img class=\"large\" src=\"/api/pictures/large?uri=").append(urlEncode(uri))
                .append("\" alt=\"\"></section><section class=\"card\"><h2>Credit</h2>")
                .append("<form method=\"post\" action=\"/api/pictures/caption\">")
                .append(hidden("name", uri)).append(hidden("back", uri))
                .append(fieldWithId("picture-caption", "text", "caption", "Name for the credit",
                        library.captions().getOrDefault(uri, ""),
                        " maxlength=\"200\" placeholder=\"" + escapeHtml(fallback.isEmpty() ? " "
                                : fallback) + "\"", null))
                .append("<div class=\"actions\"><button class=\"primary\" type=\"submit\">Save"
                        + "</button></div></form>")
                .append("<form method=\"post\" action=\"/api/pictures/credit\">")
                .append(hidden("name", uri)).append(hidden("back", uri))
                .append(hidden("shown", off ? "true" : "false"))
                .append("<div class=\"actions\"><button class=\"text\" type=\"submit\">")
                .append(glyph(off ? "eye" : "eye_off")).append(off ? "Show credits"
                        : "Hide credits").append("</button></div></form>")
                .append("<h2>In albums</h2>");
        StringBuilder chips = new StringBuilder();
        StringBuilder others = new StringBuilder();
        for (PlaylistDocument.Playlist album : document.all()) {
            if (album.items.contains(uri)) {
                chips.append("<li><a class=\"rowlink plain\" href=\"/album?id=")
                        .append(urlEncode(album.id)).append("\"><span class=\"text\"><span class=\"h\">")
                        .append(escapeHtml(album.name)).append("</span></span></a>")
                        .append("<span class=\"trail\"><form method=\"post\" action=\"/api/pictures/select\">")
                        .append(hidden("uri", uri)).append(hidden("album", album.id))
                        .append(hidden("back", uri)).append(hidden("selected", "false"))
                        .append(iconButton("minus", "Take out of " + album.name, ""))
                        .append("</form></span></li>");
            } else {
                others.append(selectOption(album.id, album.name, ""));
            }
        }
        html.append(chips.length() == 0 ? "<p class=\"hint\">In no album.</p>"
                : "<ul class=\"list seg\">" + chips + "</ul>");
        if (others.length() > 0) {
            html.append("<form class=\"beside\" method=\"post\" action=\"/api/pictures/select\">")
                    .append(hidden("uri", uri)).append(hidden("back", uri))
                    .append(hidden("selected", "true"))
                    .append(selectField("picture-album", "album", "Album", null, others.toString(),
                            null))
                    .append("<button class=\"tonal\" type=\"submit\">Add to album</button></form>");
        }
        html.append("<h2>Used by</h2>");
        if (usedBy.isEmpty()) {
            html.append("<p class=\"hint\">Nothing.</p>");
        } else {
            html.append("<ul class=\"list\">");
            for (String user : usedBy) {
                html.append("<li><span class=\"text\"><span class=\"h\">").append(escapeHtml(user))
                        .append("</span></span></li>");
            }
            html.append("</ul>");
        }
        if (library.isUpload(uri)) {
            html.append("<form method=\"post\" action=\"/api/pictures/delete\" class=\"actions\""
                    + " data-native=\"1\">").append(hidden("uri", uri)).append(hidden("back", ""))
                    .append("<button type=\"submit\" class=\"danger\" data-confirm=\"")
                    .append(escapeHtml(deleteQuestion(name) + (usedBy.isEmpty() ? ""
                            : " Used by " + String.join(", ", usedBy) + ".")
                            + " The picture leaves every album."))
                    .append("\">Delete</button></form>");
        } else {
            html.append("<p class=\"hint\">This panel's own picture: never deleted here.</p>");
        }
        return html.append("</section></div>").append(pageEnd()).toString();
    }

    private String buildPlaylistPage(String notice, String id, String at, int size) {
        PictureLibrary library = PictureLibrary.get(context);
        PlaylistDocument document = library.playlists().load();
        PlaylistDocument.Playlist playlist = document.byId(id);
        String said = notice == null || notice.isEmpty() ? ""
                : noticeHtml(notice);
        if (playlist == null) {
            return pageStart("Album", null, "/gallery")
                    + said + "<p class=\"hint bad\">That album is gone.</p>" + pageEnd();
        }
        StringBuilder html = new StringBuilder(pageStartWith(playlistHeading(playlist),
                "/gallery", false));
        html.append(said)
                .append("<div class=\"two album\">")
                .append("<section class=\"card\" id=\"album-folders\">")
                .append("<div class=\"cardhead\"><h2>Folders</h2>")
                .append("<button type=\"button\" class=\"ib\" id=\"tree-toggle\" title=\"Close every "
                        + "folder\" aria-label=\"Close every folder\">").append(glyph("unfold_less"))
                .append("</button></div>")
                .append("<div id=\"folder-list\">")
                .append(folderList(browseLocation(at), playlist.id, size))
                .append("</div>")
                .append(uploadForm(playlist.id))
                .append("</section>")
                .append("<section class=\"card\" id=\"album-content\">")
                .append("<div id=\"folder-content\">")
                .append(folderContent(at, playlist.id, size))
                .append("</div>")
                .append("</section>")
                .append("<section class=\"card\" id=\"album-held\">")
                .append("<div class=\"cardhead\"><h2>In this album</h2>")
                .append(shuffleMark())
                .append("</div>")
                .append("<div id=\"album-items\">")
                .append(playlistItems(playlist, library))
                .append("</div>")
                .append("</section>")
                .append("</div>")
                .append("<form method=\"post\" action=\"/api/albums/delete\" class=\"actions\" data-native=\"1\">")
                .append(hidden("id", playlist.id))
                .append(hidden("album", playlist.id))
                .append("<button type=\"submit\" class=\"danger\" data-confirm=\"")
                .append(escapeHtml(deleteQuestion(playlist.name) + (playlist.active
                        ? " The album is in use: Ambient will have no album." : "")
                        + " The pictures stay."))
                .append("\">Delete</button></form>");
        return html.append(pageEnd()).toString();
    }


    private static String nameOf(String path) {
        return path.substring(path.lastIndexOf('/') + 1);
    }

    private String shuffleMark() {
        if (!KioskConfig.screensaverOf(context).shuffle) {
            return "";
        }
        String says = "Shuffle is on, so Ambient does not follow this order";
        return "<span class=\"mark\" role=\"img\" title=\"" + says + "\" aria-label=\"" + says
                + "\">" + glyph("shuffle") + "</span>";
    }

    private String playlistHeading(PlaylistDocument.Playlist playlist) {
        return "<div class=\"titles\"><div class=\"titlerow\"><h1 id=\"album-name\">"
                + escapeHtml(playlist.name) + "</h1>"
                + "<details class=\"rename\">"
                + "<summary class=\"ib\" aria-label=\"Rename this album\" title=\"Rename\">"
                + glyph("pencil") + "</summary>"
                + "<form method=\"post\" action=\"/api/albums/rename\">"
                + hidden("id", playlist.id)
                + hidden("album", playlist.id)
                + fieldWithId("rename-name", "text", "name", "Album name", playlist.name,
                        " maxlength=\"" + PlaylistDocument.MAX_NAME_LENGTH + "\" required", null)
                + "<button class=\"primary\" type=\"submit\">Save</button>"
                + "<button type=\"button\" class=\"text cancel\">Cancel</button>"
                + "<span class=\"hint bad gone\" role=\"alert\"></span>"
                + "</form></details>"
                + "<noscript><style>details.rename .cancel{display:none}</style></noscript>"
                + "</div></div>";
    }



    private String playlistItems(PlaylistDocument.Playlist playlist, PictureLibrary library) {
        StringBuilder html = new StringBuilder();
        html.append("<p class=\"hint\">")
                .append(playlist.items.size()).append(playlist.items.size() == 1
                        ? " picture" : " pictures")
                .append(playlist.active ? ", and this is the album in use." : ".")
                .append("</p>");
        if (playlist.items.isEmpty()) {
            return html.append("<p class=\"hint\">Nothing picked yet. Open a folder and add the")
                    .append(" pictures.</p>").toString();
        }
        boolean movable = playlist.items.size() > 1;
        html.append("<ul class=\"pictures held\" id=\"held-list\">");
        for (String uri : playlist.items) {
            html.append("<li data-uri=\"").append(escapeHtml(uri)).append("\">")
                    .append("<span class=\"grab\">")
                    .append(movable ? "<span class=\"grip\">" + glyph("drag") + "</span>" : "")
                    .append(thumbnail(uri)).append("</span>")
                    .append("<a class=\"name\" href=\"/picture?uri=").append(urlEncode(uri))
                    .append("\" title=\"").append(escapeHtml(library.displayPath(uri)))
                    .append("\">").append(escapeHtml(nameOf(library.displayPath(uri))))
                    .append("</a>")
                    .append("<span class=\"acts\">")
                    .append("<form method=\"post\" action=\"/api/pictures/select\">")
                    .append(hidden("uri", uri)).append(hidden("album", playlist.id))
                    .append(hidden("selected", "false"))
                    .append(iconButton("minus", "Take out of the album", ""))
                    .append("</form></span></li>");
        }
        return html.append("</ul>").toString();
    }

    private static String thumbnail(String uri) {
        return "<img class=\"thumb\" src=\"/api/pictures/thumb?uri=" + urlEncode(uri)
                + "\" alt=\"\" loading=\"lazy\" onerror=\"this.style.visibility='hidden'\">";
    }


    private String uploadForm(String playlistId) {
        // The playlist rides in the action because an upload is multipart, whose fields this server
        // does not read.
        return "<form id=\"picture-upload\" method=\"post\" action=\"/api/pictures?album="
                + urlEncode(playlistId) + "\" enctype=\"multipart/form-data\">"
                + "<p class=\"hint\">Add pictures (JPEG, PNG or WebP; up to "
                + (MAX_UPLOAD_BYTES / (1024 * 1024)) + " MB per upload)</p>"
                + "<div class=\"uploadrow\">"
                + "<input type=\"file\" id=\"picture-file\" name=\"picture\""
                + " accept=\"image/jpeg,image/png,image/webp\" multiple class=\"offscreen\">"
                + "<label class=\"filebutton\" for=\"picture-file\">" + glyph("upload")
                + "Browse</label>"
                + "<span class=\"chosen\" id=\"picture-chosen\">No file chosen</span>"
                + "<button class=\"primary\" type=\"submit\">Upload</button>"
                + "</div></form>"
                + "<p class=\"banner gone\" id=\"picture-banner\" role=\"status\"><span></span>"
                + "<button type=\"button\" class=\"dismiss\" aria-label=\"Close\">&times;</button>"
                + "</p>";
    }

    private String pageEnd() {
        return commandScript + settingScript + pictureScript + statsScript + automationScript
                + themeScript + qrScript + "</main></body></html>";
    }

    private static String browseLocation(String token) {
        int separator = token == null ? -1 : token.indexOf('|');
        return separator < 0 ? token : token.substring(separator + 1);
    }

    private static int browseOffset(String token) {
        int separator = token == null ? -1 : token.indexOf('|');
        return separator < 0 ? 0 : boundedToken(token.substring(0, separator), 100_000);
    }

    private static String ownPicturesHint() {
        return "<p class=\"hint bad\">" + escapeHtml(PictureLibrary.OWN_PICTURES_NEED_PERMISSION)
                + " Allow the permission on the panel, in Gallery; Android only asks there.</p>";
    }

    private static String browserRefusal(PictureLibrary library, String playlistId) {
        if (playlistId == null || playlistId.isEmpty()) {
            return null;
        }
        if (library.playlists().load().byId(playlistId) == null) {
            return "<p class=\"hint bad\">That album is gone.</p>";
        }
        return null;
    }

    private String folderList(String location, String playlistId, int size) {
        PictureLibrary library = PictureLibrary.get(context);
        String refusal = browserRefusal(library, playlistId);
        if (refusal != null) {
            return refusal;
        }
        java.util.List<PictureBrowser.Folder> tree = library.browser().folders();
        boolean readable = library.browsesOwnStorage();
        java.util.Set<String> parents = new java.util.HashSet<>();
        for (PictureBrowser.Folder folder : tree) {
            if (!folder.path.isEmpty()) {
                parents.add(PictureBrowser.parentOf(folder.path));
            }
        }
        java.util.Set<String> open = new java.util.HashSet<>();
        open.add("");
        String walk = location;
        while (walk != null && !walk.isEmpty() && !PictureBrowser.UPLOADS.equals(walk)) {
            walk = PictureBrowser.parentOf(walk);
            open.add(walk);
        }
        StringBuilder html = new StringBuilder("<ul class=\"folders\">");
        html.append(folderLink(PictureBrowser.UPLOADS, "Added here",
                library.uploadCount(), 0, location, playlistId, size, false, false, true));
        for (PictureBrowser.Folder folder : tree) {
            boolean shown = true;
            for (String above = folder.path; !above.isEmpty(); ) {
                above = PictureBrowser.parentOf(above);
                if (!open.contains(above)) {
                    shown = false;
                    break;
                }
            }
            html.append(folderLink(folder.path, folder.name, folder.pictures, folder.depth,
                    location, playlistId, size, parents.contains(folder.path),
                    open.contains(folder.path), shown));
        }
        return html.append("</ul>").append(readable ? "" : ownPicturesHint()).toString();
    }


    private String folderContent(String token, String playlistId, int size) {
        PictureLibrary library = PictureLibrary.get(context);
        String refusal = browserRefusal(library, playlistId);
        String view = KioskConfig.pictureViewOf(context);
        StringBuilder html = new StringBuilder(contentHead(view, token, playlistId, size));
        if (refusal != null) {
            return html.append(refusal).toString();
        }
        String location = browseLocation(token);
        if (location == null) {
            return html.append("<p class=\"hint\">Pick a folder to begin.</p>").toString();
        }
        boolean gallery = playlistId == null || playlistId.isEmpty();
        PlaylistDocument.Playlist target = gallery ? null
                : library.playlists().load().byId(playlistId);
        if (!gallery && target == null) {
            return html.append("<p class=\"hint bad\">That album is gone.</p>").toString();
        }
        int offset = browseOffset(token);
        html.append("<p class=\"where\">")
                .append(escapeHtml(PictureBrowser.UPLOADS.equals(location) ? "Added here"
                        : location.isEmpty() ? "Internal storage" : trimSlash(location)))
                .append("</p>");
        PictureBrowser.Page page = PictureBrowser.UPLOADS.equals(location)
                ? library.uploads(offset, size)
                : library.browser().pictures(location, offset, size);
        if (page.problem != null) {
            html.append("<p class=\"hint bad\">").append(escapeHtml(page.problem)).append("</p>");
        }
        if (page.entries.isEmpty() && page.problem == null) {
            html.append("<p class=\"hint\">No pictures directly in this folder.</p>");
        }
        if (!page.entries.isEmpty()) {
            int held = 0;
            for (PictureBrowser.Entry entry : page.entries) {
                if (!gallery && target.items.contains(entry.uri)) {
                    held++;
                }
            }
            html.append(gallery ? galleryAllRow(page.entries.size(), page.available)
                    : selectAllRow(held, page.entries.size(), page.available));
            boolean tiles = PictureBrowser.VIEW_SMALL.equals(view) || PictureBrowser.VIEW_BIG.equals(view);
            html.append(tiles ? "<div class=\"tiles " + view + "\">"
                    : "<ul class=\"pictures " + view + "\">");
            for (PictureBrowser.Entry entry : page.entries) {
                boolean selected = !gallery && target.items.contains(entry.uri);
                String pick = gallery ? galleryPick(entry)
                        : pickForm(entry.uri, selected, token, size, target.id);
                // Only an upload gets a bin: a file in the person's own storage leaves the playlist
                // but is never removed from disk here.
                String bin = library.isUpload(entry.uri)
                        ? "<form method=\"post\" action=\"/api/pictures/delete\" class=\"bin\">"
                                + hidden("uri", entry.uri) + hidden("at", token)
                                + hidden("n", String.valueOf(size))
                                + hidden("album", gallery ? "" : target.id)
                                + iconButton("trash", "Delete the file", "") + "</form>"
                        : "";
                String name = gallery ? "<a class=\"name\" href=\"/picture?uri="
                        + urlEncode(entry.uri) + "\">" + escapeHtml(entry.name) + "</a>"
                        : "<span class=\"name\">" + escapeHtml(entry.name) + "</span>";
                String thumb = gallery ? "<a href=\"/picture?uri=" + urlEncode(entry.uri)
                        + "\" tabindex=\"-1\">" + thumbnail(entry.uri) + "</a>"
                        : thumbnail(entry.uri);
                if (tiles) {
                    html.append("<div class=\"tile").append(selected ? " in" : "").append("\">")
                            .append("<span class=\"pic\">").append(thumb)
                            .append(pick).append(bin).append("</span>")
                            .append(name);
                    if (PictureBrowser.VIEW_BIG.equals(view) && !entry.details().isEmpty()) {
                        html.append("<small>").append(escapeHtml(entry.details())).append("</small>");
                    }
                    html.append("</div>");
                } else {
                    html.append("<li>").append(pick);
                    if (PictureBrowser.VIEW_DETAILS.equals(view)) {
                        html.append(thumb)
                                .append("<span class=\"text\"><span class=\"h\">")
                                .append(gallery ? name : escapeHtml(entry.name))
                                .append("</span><span class=\"s\">")
                                .append(escapeHtml(entry.details())).append("</span></span>");
                    } else {
                        html.append(name);
                    }
                    if (!bin.isEmpty()) {
                        html.append("<span class=\"acts\">").append(bin).append("</span>");
                    }
                    html.append("</li>");
                }
            }
            html.append(tiles ? "</div>" : "</ul>");
            if (gallery) {
                html.append(gallerySelectionBar(library));
            }
        }
        if (page.available > page.entries.size()) {
            html.append("<div class=\"pager\">")
                    .append(pageLink(Math.max(0, offset - size) + "|" + location, "prev",
                            "Previous page", playlistId, size, offset > 0))
                    .append("<span>").append(offset + 1).append(" to ")
                    .append(offset + page.entries.size()).append(" of ").append(page.available)
                    .append("</span>")
                    .append(pageLink((offset + size) + "|" + location, "next", "Next page",
                            playlistId, size, page.more))
                    .append("</div>");
        }
        if (page.available > PictureBrowser.PAGE_SIZES[0]) {
            html.append("<div class=\"sizes\">");
            for (int choice : PictureBrowser.PAGE_SIZES) {
                html.append("<a class=\"size").append(choice == size ? " on" : "")
                        .append("\" href=\"").append(browseHref(playlistId))
                        .append("&amp;at=").append(urlEncode(location))
                        .append("&amp;n=").append(choice)
                        .append("\" data-n=\"").append(choice).append("\">").append(choice)
                        .append("</a>");
            }
            html.append("</div>");
        }
        return html.toString();
    }

    private static String contentHead(String view, String token, String playlistId, int size) {
        String next = PictureBrowser.nextView(view);
        return "<div class=\"cardhead\"><h2>Content</h2>"
                + "<form method=\"post\" action=\"/api/pictures/view\" class=\"view\">"
                + hidden("view", next) + hidden("album", playlistId) + hidden("at", token)
                + hidden("n", String.valueOf(size))
                + iconButton(view, PictureBrowser.viewLabel(view) + ". Switch to "
                        + PictureBrowser.viewLabel(next).toLowerCase(Locale.ROOT), "selected")
                + "</form></div>";
    }

    private static String selectAllRow(int held, int shown, int available) {
        String state = held == 0 ? "" : held == shown ? " checked" : " data-some=\"1\"";
        return "<ul class=\"pictures selecthead\"><li>"
                + "<span class=\"lead\"><input type=\"checkbox\" id=\"select-all\"" + state
                + " aria-label=\"Select all on this page\"></span>"
                + "<span class=\"text\"><span class=\"s\">Select all"
                + (available > shown ? " on this page" : "") + " · " + held + " of "
                + available + " in the album</span></span></li></ul>";
    }

    private void answerGallerySelection(boolean add, Map<String, String> form, String query,
            OutputStream output) throws IOException {
        PictureLibrary library = PictureLibrary.get(context);
        int done = 0;
        int kept = 0;
        String problem = null;
        for (String uri : PlaylistDocument.parseOrder(form.get("uris"))) {
            String refusal = add ? library.selectPicture(form.getOrDefault("album", ""), uri, true)
                    : library.isUpload(uri) ? library.deleteLocal(uri) : "own";
            if (refusal == null) {
                done++;
            } else if ("own".equals(refusal)) {
                kept++;
            } else if (problem == null) {
                problem = refusal;
            }
        }
        KioskService.publishTelemetrySoon(context);
        String said = (add ? done + (done == 1 ? " picture added." : " pictures added.")
                : done + (done == 1 ? " picture deleted." : " pictures deleted."))
                + (kept > 0 ? " " + kept + " of this panel's own " + (kept == 1 ? "was" : "were")
                        + " kept: never deleted here." : "")
                + (problem == null ? "" : " Not done for the rest: " + problem);
        answerPictureChange(query, form, said, problem == null, output);
    }

    private static String galleryAllRow(int shown, int available) {
        return "<ul class=\"pictures selecthead\"><li>"
                + "<span class=\"lead\"><input type=\"checkbox\" id=\"gallery-all\""
                + " aria-label=\"Select all on this page\"></span>"
                + "<span class=\"text\"><span class=\"s\">Select all"
                + (available > shown ? " on this page" : "") + "</span></span></li></ul>";
    }

    private static String galleryPick(PictureBrowser.Entry entry) {
        return "<span class=\"lead\"><input type=\"checkbox\" class=\"gsel\" data-uri=\""
                + escapeHtml(entry.uri) + "\" aria-label=\"Select " + escapeHtml(entry.name)
                + "\"></span>";
    }

    private String gallerySelectionBar(PictureLibrary library) {
        StringBuilder albums = new StringBuilder();
        for (PlaylistDocument.Playlist album : library.playlists().load().all()) {
            albums.append(selectOption(album.id, album.name, ""));
        }
        return "<div class=\"selbar\" id=\"gallery-bar\" hidden><span id=\"gallery-count\"></span>"
                + (albums.length() == 0 ? "<span class=\"hint\">Make an album to add the pictures to.</span>"
                        : "<select id=\"gallery-album\" aria-label=\"Album\">" + albums
                                + "</select><button type=\"button\" class=\"tonal\""
                                + " id=\"gallery-add\">Add to album</button>")
                + "<button type=\"button\" class=\"danger\" id=\"gallery-delete\">Delete</button>"
                + "</div>";
    }

    private static String pickForm(String uri, boolean selected, String token, int size,
            String playlistId) {
        return "<form method=\"post\" action=\"/api/pictures/select\" class=\"pick\">"
                + hidden("uri", uri) + hidden("at", token) + hidden("n", String.valueOf(size))
                + hidden("album", playlistId) + hidden("selected", String.valueOf(!selected))
                + "<span class=\"lead\"><input type=\"checkbox\"" + (selected ? " checked" : "")
                + " aria-label=\"In the album\"></span>"
                + "<noscript><button class=\"text\" type=\"submit\">"
                + (selected ? "Remove" : "Add") + "</button></noscript></form>";
    }


    private static String folderLink(String path, String label, int count, int depth,
            String openPath, String playlistId, int size, boolean hasChildren,
            boolean branchOpen, boolean shown) {
        boolean open = path.equals(openPath);
        String glyphName = PictureBrowser.UPLOADS.equals(path) ? "upload"
                : path.isEmpty() ? "storage" : "folder";
        return "<li class=\"row" + (shown ? "" : " hidden") + (branchOpen ? " open" : "")
                + "\" style=\"padding-left:" + (Math.min(depth, 6) * 20) + "px\""
                + " data-at=\"" + escapeHtml(path) + "\""
                + (hasChildren ? " data-kids=\"1\"" : "")
                + (PictureBrowser.UPLOADS.equals(path) ? " data-top=\"1\"" : "") + ">"
                + (hasChildren ? "<span class=\"caret\" role=\"button\" tabindex=\"0\" aria-label=\""
                        + (branchOpen ? "Close " : "Open ") + escapeHtml(label) + "\">"
                        + glyph("down") + "</span>" : "<span class=\"caret none\"></span>")
                + "<a class=\"folder" + (open ? " open" : "") + "\" href=\""
                + browseHref(playlistId) + "&amp;at=" + urlEncode(path) + "&amp;n=" + size
                + "\" data-at=\"" + escapeHtml(path) + "\">"
                + "<span class=\"lead\">" + glyph(glyphName) + "</span>"
                + "<span class=\"name\">" + escapeHtml(label) + "</span>"
                + "<span class=\"badge" + (count == 0 ? " zero" : "") + "\">" + count
                + "</span></a></li>";
    }


    private static String pageLink(String token, String glyphName, String label, String playlistId,
            int size, boolean enabled) {
        return "<a class=\"ib pager" + (enabled ? "" : " dis") + "\" href=\""
                + browseHref(playlistId) + "&amp;at=" + urlEncode(token) + "&amp;n=" + size
                + "\" data-at=\"" + escapeHtml(token) + "\" title=\"" + label + "\" aria-label=\""
                + label + "\"" + (enabled ? "" : " aria-disabled=\"true\"") + ">" + glyph(glyphName)
                + "</a>";
    }

    private static String browseHref(String playlistId) {
        return playlistId == null || playlistId.isEmpty() ? "/gallery?tab=pictures"
                : "/album?id=" + urlEncode(playlistId);
    }

    private static String trimSlash(String path) {
        return path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
    }

    private static String urlEncode(String value) {
        try {
            return java.net.URLEncoder.encode(value, "UTF-8");
        } catch (java.io.UnsupportedEncodingException impossible) {
            // UTF-8 is required of every JVM; this cannot happen and must not fail a page.
            return "";
        }
    }

    private void handlePlaylistChange(String path, String query, Map<String, String> form,
            OutputStream output) throws IOException {
        PictureLibrary library = PictureLibrary.get(context);
        String id = form.getOrDefault("id", "");
        long now = System.currentTimeMillis();
        java.util.function.Function<PlaylistDocument, String> change;
        String done;
        switch (path) {
            case "/api/albums/activate":
                change = document -> document.activate(id);
                done = null;
                break;
            case "/api/albums/rename":
                change = document -> document.rename(id, form.getOrDefault("name", ""), now);
                done = "Album renamed.";
                break;
            case "/api/albums/delete":
                change = document -> document.delete(id);
                done = "Album deleted. The pictures are not deleted.";
                break;
            case "/api/albums":
                change = document -> document.create(library.playlists().newId(),
                        form.getOrDefault("name", ""), now);
                done = "Album created. Open the album to pick pictures.";
                break;
            case "/api/albums/order": {
                // A list that is not exactly the playlist's pictures is refused whole, so an old
                // page cannot scramble it.
                java.util.List<String> order = PlaylistDocument.parseOrder(form.get("order"));
                change = document -> order.isEmpty() ? "no order was sent"
                        : document.reorder(id, order, now);
                done = null;
                break;
            }
            default:
                writeResponse(output, 404, "text/plain; charset=utf-8", bytes("Unknown\n"));
                return;
        }
        // Under the library's lock, with the other surfaces' edits, or one of them would be lost.
        String refusal = library.editPlaylists(change);
        KioskService.publishTelemetrySoon(context);
        if (path.equals("/api/albums/delete")
                && !"1".equals(queryValue(query, "fragment"))
                && (refusal == null || PlaylistDocument.GONE.equals(refusal))) {
            writeResponse(output, 303, "text/plain", bytes("deleted"),
                    Collections.singletonMap("Location", "/gallery"));
            return;
        }
        answerPictureChange(query, form,
                refusal == null ? done : refused("Not changed", refusal), refusal == null, output);
    }

    private String playlistsJson() {
        PlaylistDocument document = PictureLibrary.get(context).playlists().load();
        PlaylistDocument.Playlist active = document.active();
        java.util.List<Object> rows = new java.util.ArrayList<>();
        for (PlaylistDocument.Playlist playlist : document.all()) {
            java.util.Map<String, Object> row = new java.util.LinkedHashMap<>();
            row.put("id", playlist.id);
            row.put("name", playlist.name);
            row.put("count", playlist.items.size());
            row.put("updatedAt", playlist.updatedAt);
            row.put("active", playlist.active);
            rows.add(row);
        }
        java.util.Map<String, Object> answer = new java.util.LinkedHashMap<>();
        answer.put("active", active == null ? null : active.id);
        answer.put("albums", rows);
        return TinyJson.write(answer);
    }


    private String playlistTable(PlaylistDocument document) {
        StringBuilder html = new StringBuilder();
        if (document.size() == 0) {
            html.append("<p class=\"hint\">No albums yet.</p>");
        } else {
            html.append("<ul class=\"list seg\">");
            for (PlaylistDocument.Playlist playlist : document.all()) {
                int count = playlist.items.size();
                String cover = playlist.items.isEmpty() ? "<span class=\"lead\">"
                        + glyph("saver") + "</span>"
                        : "<span class=\"lead cover\">" + thumbnail(playlist.items.get(0))
                                + "</span>";
                html.append("<li class=\"two\">")
                        .append("<a class=\"rowlink plain\" href=\"/album?id=").append(urlEncode(playlist.id))
                        .append("\">").append(cover)
                        .append("<span class=\"text\"><span class=\"h\">").append(escapeHtml(playlist.name))
                        .append("</span><span class=\"s\">").append(count)
                        .append(count == 1 ? " picture" : " pictures")
                        .append(playlist.active ? " · <span class=\"inuse\">Ambient plays this album</span>" : "")
                        .append("</span></span></a>")
                        .append("<span class=\"trail\">").append(glyph("next")).append("</span></li>");
            }
            html.append("</ul>");
        }
        html.append("<form class=\"beside newalbum\" method=\"post\" action=\"/api/albums\">")
                .append(fieldWithId("new-album-name", "text", "name", "New album name", "",
                        " maxlength=\"" + PlaylistDocument.MAX_NAME_LENGTH + "\"", null))
                .append("<button class=\"primary\" type=\"submit\">Create</button></form>");
        return html.toString();
    }

    private void answerPictureChange(String query, Map<String, String> form, String message,
            boolean ok, OutputStream output) throws IOException {
        if ("1".equals(queryValue(query, "fragment"))) {
            java.util.Map<String, Object> answer = new java.util.LinkedHashMap<>();
            answer.put("ok", ok);
            answer.put("message", message == null ? "" : message);
            writeResponse(output, ok ? 200 : 400, "application/json; charset=utf-8",
                    bytes(TinyJson.write(answer)));
            return;
        }
        if (form.containsKey("back")) {
            String said = message == null ? "" : "&said=" + urlEncode(message);
            String back = form.get("back");
            writeResponse(output, 303, "text/plain", bytes("done"),
                    Collections.singletonMap("Location", back.isEmpty()
                            ? "/gallery?tab=pictures" + said
                            : "/picture?uri=" + urlEncode(back) + said));
            return;
        }
        String playlist = form.containsKey("album")
                ? form.get("album") : queryValue(query, "album");
        writeResponse(output, ok ? 200 : 400, "text/html; charset=utf-8",
                playlist == null || playlist.isEmpty()
                        ? bytes(buildGalleryPage(message, "pictures", form.get("at"),
                                PictureBrowser.pageSize(form.get("n"))))
                        : bytes(buildPlaylistPage(message, playlist, form.get("at"),
                                PictureBrowser.pageSize(form.get("n")))));
    }

    private static String queryValue(String query, String name) {
        return parseQuery(query).getOrDefault(name, "");
    }

    private static String browseTarget(String query) {
        Map<String, String> parameters = parseQuery(query);
        return parameters.containsKey("at") ? parameters.get("at") : null;
    }

    private static int boundedToken(String value, int ceiling) {
        try {
            return Math.max(0, Math.min(ceiling, Integer.parseInt(value.trim())));
        } catch (NumberFormatException notANumber) {
            return 0;
        }
    }

    private static String refused(String prefix, String refusal) {
        String said = refusal.endsWith(".") ? refusal.substring(0, refusal.length() - 1) : refusal;
        return prefix + ": " + said + ".";
    }

    private static String hidden(String name, String value) {
        return value == null ? ""
                : "<input type=\"hidden\" name=\"" + name + "\" value=\"" + escapeHtml(value)
                        + "\">";
    }



    private String screensaverModeOptions(ScreensaverPolicy.Settings saver) {
        StringBuilder options = new StringBuilder();
        for (String[] choice : KioskCommandDispatcher.AMBIENT_MODE_WORDS) {
            options.append(radioOf("ambient_mode", "ambient_mode", choice[0], saver.mode,
                    escapeHtml(choice[1])));
        }
        return options.toString();
    }

    private static String speakersCard(java.util.Map<String, Object> list) {
        StringBuilder rows = new StringBuilder();
        for (java.util.Map<String, Object> member : FleetDocument.members(list)) {
            String id = TinyJson.string(member, FleetDocument.ID, "");
            String name = TinyJson.string(member, FleetDocument.NAME, id);
            rows.append("<li class=\"two speaker\" data-id=\"").append(escapeHtml(id))
                    .append("\"><label class=\"tick\" hidden><input type=\"checkbox\""
                            + " data-tick aria-label=\"").append(escapeHtml(name))
                    .append("\"></label><span class=\"lead\">").append(glyph("audio"))
                    .append("</span><span class=\"text\"><span class=\"h\">")
                    .append(escapeHtml(name)).append("</span><span class=\"s\" data-state>"
                            + "Asking the panel...</span><label class=\"slider small\">"
                            + "<span class=\"sr\">Volume of ").append(escapeHtml(name))
                    .append("</span><input type=\"range\" min=\"0\" max=\"100\" value=\"0\""
                            + " data-volume disabled></label></span>"
                            + "<span class=\"trail\"><input type=\"checkbox\" class=\"sw\""
                            + " data-switch disabled aria-label=\"Network speaker of ")
                    .append(escapeHtml(name)).append("\"></span></li>");
        }
        return "<div class=\"card\" id=\"speakers\"><div class=\"cardhead\"><h2>Speakers</h2>"
                + "<span class=\"count\" id=\"speakers-count\"></span></div>"
                + "<div class=\"row-field\">" + fieldWithId("speakers-sentence", "text", null,
                        "Sentence", "", "", null).replace(MACHINE_TEXT, "")
                + "<button type=\"button\" class=\"primary\" data-action=\"say\">Say</button>"
                + "</div><div class=\"row-field\">" + fieldWithId("speakers-sound", "text", null,
                        "Sound or stream address", "", " inputmode=\"url\"", null)
                + "<button type=\"button\" class=\"tonal\" data-action=\"play\">Play</button>"
                + "<button type=\"button\" class=\"text\" data-action=\"stop\">Stop all"
                + "</button></div>"
                + "<label class=\"slider\">Volume<span class=\"readout\"><output"
                + " id=\"speakers-volume-value\">50%</output></span><input type=\"range\""
                + " id=\"speakers-volume\" min=\"0\" max=\"100\" value=\"50\"></label>"
                + "<p class=\"hint\" id=\"speakers-result\" hidden></p>"
                + "<ul class=\"list seg\" id=\"speakers-list\" hidden>" + rows + "</ul>"
                + "<p class=\"hint\">Only a panel with the network speaker on takes Say, Play and"
                + " the volume; Stop all reaches every panel. A panel not reached does not play"
                + " the sound later. Each panel's network speaker is switched in Settings, under"
                + " Sound.</p></div>";
    }

    private static final class FleetView {
        String tab = "panels";
        String panel = "";
        String scope = FleetDocument.EVERYONE;
        String section = "";
        String show = "all";
        String group = "";
        boolean detail;
        Map<String, String> posted;

        static FleetView of(Map<String, String> query) {
            FleetView view = new FleetView();
            String tab = query.getOrDefault("tab", "");
            view.tab = tab.equals("groups") || tab.equals("shared") || tab.equals("alerts")
                    || tab.equals("history") ? tab : "panels";
            view.panel = query.getOrDefault("panel", "");
            view.scope = query.getOrDefault("scope", FleetDocument.EVERYONE);
            view.section = query.getOrDefault("section", "");
            String show = query.getOrDefault("show", "all");
            view.show = show.equals("healthy") || show.equals("unhealthy") ? show : "all";
            view.group = query.getOrDefault("group", "");
            view.detail = "1".equals(query.get("detail"));
            return view;
        }

        String address() {
            StringBuilder at = new StringBuilder("/fleet");
            char join = '?';
            if (!tab.equals("panels")) {
                at.append(join).append("tab=").append(tab);
                join = '&';
            }
            if (tab.equals("panels") && !panel.isEmpty()) {
                at.append(join).append("panel=").append(urlEncode(panel));
                join = '&';
            }
            if (tab.equals("shared") || tab.equals("alerts")) {
                at.append(join).append("scope=").append(urlEncode(scope));
                join = '&';
                if (tab.equals("shared") && !section.isEmpty()) {
                    at.append("&section=").append(urlEncode(section));
                }
            }
            if (detail) {
                at.append(join).append("detail=1");
            }
            return at.toString();
        }
    }

    private String buildFleetPage(String notice, FleetView view) {
        java.util.Map<String, Object> list = KioskConfig.fleetDocumentOf(context);
        String noticeHtml = notice == null || notice.isEmpty() ? ""
                : noticeHtml(notice);
        if (list == null) {
            return pageStart("All panels", null, settingsAt("fleet")) + noticeHtml
                    + "<div class=\"card\"><p>This panel is not in a fleet, or the list of panels"
                    + " has not arrived yet.</p></div>" + pageEnd();
        }
        if (!FleetServer.proStatus(context).pro) {
            return pageStart("All panels", KioskConfig.fleetNameOf(context), settingsAt("fleet"))
                    + noticeHtml + "<div class=\"card\"><p>The All panels page is Muralis Pro. "
                    + escapeHtml(FleetServer.proLine(context)) + "</p></div>" + pageEnd();
        }
        java.util.List<FleetHealth.Member> health = FleetServer.healthMembers(context);
        int online = 0;
        for (FleetHealth.Member member : health) {
            online += member.online ? 1 : 0;
        }
        String key = FleetServer.fleetListKey(context);
        StringBuilder html = new StringBuilder(pageStart("All panels", KioskConfig.fleetNameOf(context),
                view.detail ? FleetView.of(java.util.Collections.singletonMap("tab", view.tab))
                        .address() : settingsAt("fleet")));
        html.append(noticeHtml);
        if (FleetServer.proStatus(context).warn) {
            html.append("<p class=\"notice\">").append(escapeHtml(FleetServer.proLine(context)))
                    .append("</p>");
        }
        html.append("<div class=\"fleethead\"><p id=\"fleet-counts\" class=\"counts\"")
                .append(fleetLists(key)).append(">").append(fleetCounts(health.size(), online))
                .append("</p><div class=\"fleetactions\">");
        html.append("<a class=\"btn primary\" href=\"#add-panel\" data-dialog=\"add-panel\">")
                .append(glyph("plus")).append("Add a panel</a></div></div>");
        html.append("<nav class=\"tabs\" aria-label=\"Fleet\">")
                .append(fleetTab("/fleet", "Panels", view.tab.equals("panels")))
                .append(fleetTab("/fleet?tab=groups", "Groups", view.tab.equals("groups")))
                .append(fleetTab("/fleet?tab=shared", "Shared settings", view.tab.equals("shared")))
                .append(fleetTab("/fleet?tab=alerts", "Alerts", view.tab.equals("alerts")))
                .append(fleetTab("/fleet?tab=history", "History", view.tab.equals("history")))
                .append("</nav>");
        switch (view.tab) {
            case "groups":
                html.append(fleetGroupsTab(list, view, key));
                break;
            case "shared":
                html.append(fleetSharedTab(list, view, key));
                break;
            case "alerts":
                html.append(fleetAlertsTab(list, view));
                break;
            case "history":
                html.append(fleetHistoryDetail(view));
                break;
            default:
                html.append(fleetPanelsTab(list, health, view, key));
        }
        html.append(fleetDialogs(list));
        html.append(fleetScript).append(speakersScript);
        return html.append(pageEnd()).toString();
    }

    /** The name is read back from the fleet's list, never shown as the address gives it. */
    private String fleetNotice(Map<String, String> query) {
        String added = query.get("added");
        if (added != null) {
            for (java.util.Map<String, Object> member
                    : FleetDocument.members(KioskConfig.fleetDocumentOf(context))) {
                if (added.equals(TinyJson.string(member, FleetDocument.NAME, ""))) {
                    return added + " joined the fleet " + KioskConfig.fleetNameOf(context) + ".";
                }
            }
        }
        return null;
    }

    private static String fleetLists(String key) {
        return " data-lists-kind=\"fleet\" data-lists=\"" + escapeHtml(key) + "\"";
    }

    private static String fleetCounts(int panels, int online) {
        return (panels == 1 ? "1 panel" : panels + " panels") + ", " + online + " online";
    }

    private static String fleetTab(String href, String label, boolean on) {
        return "<a href=\"" + href + "\"" + (on ? " aria-current=\"page\"" : "") + ">"
                + escapeHtml(label) + "</a>";
    }

    private static String fleetRowLine(FleetHealth.Member member, java.util.List<String> reasons) {
        if (reasons.isEmpty()) {
            return member.self ? "This panel" : "Online";
        }
        return fleetReasonWords(member, reasons.get(0));
    }

    private static String fleetReasonWords(FleetHealth.Member member, String reason) {
        switch (reason) {
            case FleetHealth.OFFLINE:
                return member.seenAgoMs < 0 ? "Not heard from yet" : "Offline since "
                        + FleetServer.readableTime(java.time.Instant.now()
                                .minusMillis(member.seenAgoMs).toString());
            case FleetHealth.PAGE_ERROR:
                return "Page error";
            case FleetHealth.UPDATE:
                return "Update available";
            default:
                return "Not following the fleet";
        }
    }

    private String fleetPanelsTab(java.util.Map<String, Object> list,
            java.util.List<FleetHealth.Member> health, FleetView view, String key) {
        java.util.Map<String, String> groups = FleetDocument.groups(list);
        boolean shares = FleetServer.fleetShares(list);
        String newest = FleetHealth.newest(health);
        java.util.List<FleetHealth.Member> sorted = FleetHealth.sorted(health, newest, shares);
        java.util.Map<String, java.util.Map<String, Object>> entries = new java.util.HashMap<>();
        for (java.util.Map<String, Object> entry : FleetDocument.members(list)) {
            entries.put(TinyJson.string(entry, FleetDocument.ID, ""), entry);
        }
        // Opened on this panel unless one is asked for: each panel opened is asked for its picture,
        // and the first in the list is often one that does not answer.
        String self = "";
        for (FleetHealth.Member member : sorted) {
            self = member.self ? member.id : self;
        }
        String chosen = entries.containsKey(view.panel) ? view.panel
                : !self.isEmpty() ? self : sorted.isEmpty() ? "" : sorted.get(0).id;
        int unhealthy = 0;
        for (FleetHealth.Member member : sorted) {
            unhealthy += FleetHealth.reasons(member, newest, shares).isEmpty() ? 0 : 1;
        }
        StringBuilder nav = new StringBuilder("<section class=\"card nav fleetnav\">");
        nav.append("<div class=\"fleettools\" id=\"fleet-tools\"><div class=\"chips\""
                + " role=\"group\" aria-label=\"Show\">")
                .append(fleetChip("all", "All", sorted.size(), view.show))
                .append(fleetChip("healthy", "Healthy", sorted.size() - unhealthy, view.show))
                .append(fleetChip("unhealthy", "Not healthy", unhealthy, view.show))
                .append("</div><div class=\"fleetfind\"><input type=\"search\" id=\"fleet-search\""
                        + " placeholder=\"Search panels\" aria-label=\"Search panels\""
                        + MACHINE_TEXT + ">");
        if (!groups.isEmpty()) {
            nav.append("<select id=\"fleet-group-menu\" aria-label=\"Group\"><option value=\"\">"
                    + "Group: All</option>");
            for (java.util.Map.Entry<String, String> group : groups.entrySet()) {
                nav.append("<option value=\"").append(escapeHtml(group.getKey())).append("\"")
                        .append(group.getKey().equals(view.group) ? " selected" : "").append(">")
                        .append(escapeHtml(group.getValue())).append("</option>");
            }
            nav.append("</select>");
        }
        nav.append("<div class=\"segmented small\" role=\"group\" aria-label=\"View\">"
                + "<button type=\"button\" data-view=\"list\" aria-pressed=\"true\">List</button>"
                + "<button type=\"button\" data-view=\"pictures\" aria-pressed=\"false\">Pictures"
                + "</button></div></div></div>");
        nav.append("<div class=\"listhead\" id=\"fleet-selbar\"><label class=\"tick\""
                + " data-when=\"none\"><input type=\"checkbox\" id=\"fleet-tick-all\""
                + " aria-label=\"Tick every panel shown\"></label><button type=\"button\""
                + " class=\"ib\" data-sel=\"close\" data-when=\"ticked\" aria-label=\"Clear"
                + " the ticks\" title=\"Clear the ticks\" hidden>").append(glyph("close"))
                .append("</button><span id=\"fleet-selcount\">")
                .append(sorted.size() == 1 ? "1 panel" : sorted.size() + " panels")
                .append("</span><button type=\"button\" class=\"ib\" data-sel=\"say\""
                        + " data-when=\"ticked\" hidden title=\"Announce\" aria-label=\"Announce\">")
                .append(glyph("audio")).append("</button><button type=\"button\" class=\"ib\""
                        + " data-sel=\"reload\" data-when=\"ticked\" hidden title=\"Reload\""
                        + " aria-label=\"Reload\">").append(glyph("reload")).append("</button>"
                        + "<div class=\"overflow\" data-when=\"ticked\" hidden><button"
                        + " type=\"button\" class=\"ib\" aria-haspopup=\"menu\""
                        + " aria-expanded=\"false\" aria-controls=\"fleet-sel-menu\" title=\"More\""
                        + " aria-label=\"More\">").append(glyph("more"))
                .append("</button><div class=\"m3menu\" id=\"fleet-sel-menu\" role=\"menu\">")
                .append(selAction("dashboard", "Open dashboard", "dash"))
                .append(selAction("settings", "Open settings", "esc"))
                .append(selAction("display_on", "Display on", "sun"))
                .append(selAction("display_off", "Display off", "moon"))
                .append(selAction("stats_on", "Show system stats", "stats"))
                .append(selAction("restart", "Restart app", "power"))
                .append(selAction("reboot", "Reboot", "reboot"))
                .append("</div></div><p class=\"hint\" id=\"fleet-sel-result\" hidden></p></div>");
        nav.append("<div id=\"fleet-rows\"").append(fleetLists(key)).append(">");
        StringBuilder bad = new StringBuilder();
        StringBuilder good = new StringBuilder();
        for (FleetHealth.Member member : sorted) {
            java.util.List<String> reasons = FleetHealth.reasons(member, newest, shares);
            java.util.Map<String, Object> entry = entries.get(member.id);
            java.util.List<String> in = FleetDocument.memberGroups(list, entry);
            in.remove(FleetDocument.EVERYONE);
            String state = reasons.isEmpty() ? "ok" : reasons.get(0).equals(FleetHealth.OFFLINE)
                    ? "off" : "warn";
            boolean shown = view.show.equals("all")
                    || view.show.equals("healthy") == reasons.isEmpty();
            String row = "<li class=\"two fleetrow\" data-health=\""
                    + (reasons.isEmpty() ? "healthy" : "unhealthy") + "\" data-groups=\"|"
                    + escapeHtml(String.join("|", in)) + "|\" data-name=\""
                    + escapeHtml(member.name.toLowerCase(java.util.Locale.ROOT)) + "\""
                    + " data-stats=\"" + (member.statsOverlay ? "1" : "0") + "\""
                    + (shown ? "" : " hidden") + "><label class=\"tick\"><input type=\"checkbox\""
                    + " data-tick value=\"" + escapeHtml(TinyJson.string(entry, FleetDocument.SPKI,
                            "")) + "\" data-name=\"" + escapeHtml(member.name) + "\""
                    + (member.self ? " data-self=\"1\"" : "") + " aria-label=\""
                    + escapeHtml(member.name) + "\"></label><a class=\"rowlink plain\" href=\"/fleet"
                    + "?panel=" + urlEncode(member.id) + "&amp;detail=1\"><span class=\"lead\">"
                    + "<span class=\"dot " + state + "\"></span></span><span class=\"text\">"
                    + "<span class=\"h\">" + escapeHtml(member.name) + "</span><span class=\"s\">"
                    + escapeHtml(fleetRowLine(member, reasons)) + "</span></span></a>"
                    + "<span class=\"trail\">"
                    + (member.self ? "" : "<form method=\"post\" action=\"/fleet/manage\">"
                            + hidden("panel", member.id) + "<button type=\"submit\" class=\"ib\""
                            + " aria-label=\"Manage " + escapeHtml(member.name) + "\" title=\"Manage "
                            + escapeHtml(member.name) + "\">" + glyph("open") + "</button></form>")
                    + "</span></li>";
            (reasons.isEmpty() ? good : bad).append(navRow(row, member.id,
                    member.id.equals(chosen)));
        }
        boolean both = bad.length() > 0 && good.length() > 0;
        if (bad.length() > 0) {
            nav.append(both ? "<p class=\"label\">Not healthy</p>" : "")
                    .append("<ul class=\"list seg\">").append(bad).append("</ul>");
        }
        if (good.length() > 0) {
            nav.append(both ? "<p class=\"label\">Healthy</p>" : "")
                    .append("<ul class=\"list seg\">").append(good).append("</ul>");
        }
        nav.append("</div>");
        if (sorted.size() == 1) {
            nav.append("<div class=\"firstrun\"><h3>Add your next panel</h3><p class=\"hint\">By the"
                    + " panel's Join code, or an invitation QR.</p>"
                    + "<div class=\"actions\"><a class=\"btn tonal\" href=\"#add-panel\""
                    + " data-dialog=\"add-panel\">").append(glyph("plus"))
                    .append("Add a panel</a></div></div>");
        }
        nav.append("</section>");
        StringBuilder detail = new StringBuilder();
        for (FleetHealth.Member member : sorted) {
            detail.append(pane(member.id, chosen, fleetPanelDetail(list, groups, member,
                    entries.get(member.id), newest, shares, view, key)));
        }
        return listDetail("fleet", view.detail, nav.toString(), detail.toString(),
                " data-base=\"/fleet?panel=\" data-list=\"/fleet\"");
    }

    private static String selAction(String action, String label, String glyphName) {
        return "<button type=\"button\" data-sel=\"" + action + "\">" + glyph(glyphName)
                + escapeHtml(label) + "</button>";
    }

    private static String fleetChip(String show, String label, int count, String chosen) {
        return "<a class=\"fchip\" href=\"/fleet" + (show.equals("all") ? "" : "?show=" + show)
                + "\" data-show=\"" + show + "\"" + (show.equals(chosen) ? " aria-current=\"true\""
                        : "") + ">"
                + escapeHtml(label) + " <span data-count=\"" + show + "\">" + count
                + "</span></a>";
    }

    private String fleetPanelDetail(java.util.Map<String, Object> list,
            java.util.Map<String, String> groups, FleetHealth.Member member,
            java.util.Map<String, Object> entry, String newest, boolean shares, FleetView view,
            String key) {
        String id = escapeHtml(member.id);
        String name = escapeHtml(member.name);
        String contact = fleetStatusLine(member);
        StringBuilder html = new StringBuilder("<section class=\"card fleetpanel\""
                + " data-panel=\"" + id + "\"><div class=\"cardhead\"><h2>" + name + "</h2></div>"
                + "<p class=\"hint\" id=\"fleet-status-" + id + "\"" + fleetLists(key) + ">"
                + escapeHtml(contact) + "</p>");
        html.append("<div class=\"fleet-shot\" data-panel=\"").append(id).append("\"><img alt=\"The"
                + " screen of ").append(name).append("\" hidden><p class=\"hint\" hidden></p>"
                + "<div class=\"shotbar\"><span class=\"hint\" data-taken></span><button"
                + " type=\"button\" class=\"ib\" data-shot=\"").append(id).append("\""
                + " aria-label=\"Take a new picture\" title=\"Take a new picture\">")
                .append(glyph("reload")).append("</button></div></div>");
        html.append("<p class=\"label\">Health</p><div class=\"health\" id=\"fleet-health-")
                .append(id).append("\"").append(fleetLists(key)).append(">")
                .append(fleetHealthChips(member, FleetHealth.reasons(member, newest, shares)))
                .append("</div>");
        if (!groups.isEmpty()) {
            java.util.List<String> in = FleetDocument.memberGroups(list, entry);
            html.append("<p class=\"label\">Groups</p><form method=\"post\" action=\"/fleet\""
                    + " class=\"groupchips\">").append(hidden("what", "panel"))
                    .append(hidden("spki", TinyJson.string(entry, FleetDocument.SPKI, "")))
                    .append(hidden("return", view.address())).append("<div class=\"chips\">");
            for (java.util.Map.Entry<String, String> group : groups.entrySet()) {
                html.append("<label class=\"fchip\"><input type=\"checkbox\" name=\"group_")
                        .append(escapeHtml(group.getKey())).append("\" value=\"1\" data-at-once")
                        .append(in.contains(group.getKey()) ? " checked" : "").append(">")
                        .append(glyph("check")).append("<span>")
                        .append(escapeHtml(group.getValue())).append("</span></label>");
            }
            html.append("</div><div class=\"actions nojs\"><button class=\"tonal\""
                    + " type=\"submit\">Save groups</button></div></form>");
        }
        html.append("<p class=\"label\">Settings</p><div class=\"psettings\" data-panel=\"")
                .append(id).append("\"><p class=\"hint\">Asking the panel...</p></div>");
        if (member.self) {
            html.append("<div class=\"switches\">").append(switchRow("fleet-follows",
                    "Follow the fleet's shared settings", " data-follow",
                    FleetDocument.followsFleet(entry))).append("</div>");
        } else {
            html.append("<p class=\"hint\">").append(escapeHtml(followsLine(entry)))
                    .append("</p>");
        }
        html.append("<div class=\"actions\"><button type=\"button\" class=\"text\" data-identify=\"")
                .append(id).append("\">Identify</button>")
                .append("<button type=\"button\" class=\"text\" data-panel-action=\"dashboard\""
                        + " data-panel=\"").append(id).append("\">Open dashboard</button>")
                .append("<button type=\"button\" class=\"text\" data-panel-action=\"settings\""
                        + " data-panel=\"").append(id).append("\">Open settings</button>")
                .append("<button type=\"button\" class=\"text\" data-panel-action=\"home_screen\""
                        + " data-panel=\"").append(id).append("\" data-confirm=\"")
                .append(escapeHtml(leaveQuestion(member.name)))
                .append("\">Go to home screen</button>");
        if (member.self) {
            html.append("<button type=\"button\" class=\"text danger\" data-leave=\"")
                    .append(escapeHtml(settingsAt("fleet"))).append("\" data-confirm=\"")
                    .append(escapeHtml("Leave the fleet " + KioskConfig.fleetNameOf(context)
                            + "?\n\nThis panel stops trusting the fleet's panels and keeps the"
                            + " current settings. Joining again takes a new code."))
                    .append("\">Leave the fleet</button>");
        } else {
            html.append("<form method=\"post\" action=\"/fleet\">").append(hidden("what", "panel"))
                    .append(hidden("remove", "1"))
                    .append(hidden("spki", TinyJson.string(entry, FleetDocument.SPKI, "")))
                    .append(hidden("return", "/fleet"))
                    .append("<button type=\"submit\" class=\"text danger\" data-confirm=\"")
                    .append(escapeHtml("Remove " + member.name + "?\n\n" + REMOVE_CONSEQUENCE))
                    .append("\">Remove</button></form>");
        }
        return html.append("</div><p class=\"hint\" data-identified hidden></p></section>")
                .toString();
    }

    /**
     * Words that do not move by the minute, or the page would be drawn again with every heartbeat.
     */
    private static String fleetStatusLine(FleetHealth.Member member) {
        if (member.self) {
            return "This panel";
        }
        if (member.online) {
            return "Online";
        }
        return fleetReasonWords(member, FleetHealth.OFFLINE)
                + ": check that the panel is on, on this network, with Muralis open.";
    }

    private static String fleetHealthChips(FleetHealth.Member member, java.util.List<String> reasons) {
        StringBuilder chips = new StringBuilder();
        for (String reason : reasons) {
            chips.append("<span class=\"hchip bad\">").append(glyph("info"))
                    .append(escapeHtml(reason.equals(FleetHealth.PAGE_ERROR)
                            ? "Page error: " + member.pageError : fleetReasonWords(member, reason)))
                    .append("</span>");
        }
        if (member.batteryPercent >= 0) {
            chips.append("<span class=\"hchip\">").append(glyph(member.charging ? "power" : "battery"))
                    .append(member.batteryPercent).append('%')
                    .append(member.charging ? ", charging" : "").append("</span>");
        }
        String wifi = FleetHealth.wifiWord(member.wifiRssiDbm);
        if (!wifi.isEmpty()) {
            chips.append("<span class=\"hchip\">").append(glyph("network")).append("Wi-Fi ")
                    .append(wifi).append("</span>");
        }
        if (!member.appVersion.isEmpty()) {
            chips.append("<span class=\"hchip\">").append(glyph("info")).append("Muralis ")
                    .append(escapeHtml(member.appVersion)).append("</span>");
        }
        if (!member.android.isEmpty()) {
            chips.append("<span class=\"hchip\">").append(glyph("panel")).append("Android ")
                    .append(escapeHtml(member.android)).append("</span>");
        }
        return chips.length() == 0 ? "<span class=\"hint\">Not heard from yet</span>"
                : chips.toString();
    }

    static final String GROUP_ORDER = "A panel in several groups takes each shared setting from"
            + " the highest group that shares the setting.";

    private static String moveGroupButton(String id, String name, boolean up, int to,
            boolean can, FleetView view) {
        return "<form method=\"post\" action=\"/fleet\">" + hidden("what", "move_group")
                + hidden("id", id) + hidden("to", Integer.toString(to))
                + hidden("return", view.address()) + "<button type=\"submit\" class=\"ib\""
                + (can ? "" : " disabled") + " aria-label=\"Move " + name + (up ? " up" : " down")
                + "\" title=\"" + (up ? "Move up" : "Move down") + "\">"
                + glyph(up ? "arrow_up" : "arrow_down") + "</button></form>";
    }

    private String fleetGroupsTab(java.util.Map<String, Object> list, FleetView view, String key) {
        java.util.Map<String, String> groups = FleetDocument.groups(list);
        StringBuilder html = new StringBuilder("<section class=\"card\"><div class=\"cardhead\">"
                + "<h2>Groups</h2><span class=\"count\">" + (groups.size() == 1 ? "1 group"
                        : groups.size() + " groups") + "</span></div><div id=\"fleet-groups\""
                + fleetLists(key) + ">");
        if (groups.isEmpty()) {
            html.append("<p class=\"hint\">No groups yet.</p>");
        } else {
            html.append("<ul class=\"list seg\" id=\"group-list\">");
            int place = 0;
            for (java.util.Map.Entry<String, String> group : groups.entrySet()) {
                place++;
                StringBuilder names = new StringBuilder();
                int count = 0;
                for (java.util.Map<String, Object> member : FleetDocument.members(list)) {
                    if (FleetDocument.memberGroups(list, member).contains(group.getKey())) {
                        count++;
                        names.append("<span class=\"rchip\">").append(escapeHtml(TinyJson.string(
                                member, FleetDocument.NAME, ""))).append("</span>");
                    }
                }
                String name = escapeHtml(group.getValue());
                html.append("<li class=\"two group\" data-id=\"").append(escapeHtml(group.getKey()))
                        .append("\"><span class=\"lead").append(groups.size() > 1 ? " grab\""
                                + " title=\"Drag to move\" aria-hidden=\"true\">" + glyph("drag")
                                : "\">" + glyph("fleet"))
                        .append("</span><span class=\"text\"><span class=\"h\">").append(name)
                        .append("</span><span class=\"s\">")
                        .append(count == 1 ? "1 panel" : count + " panels")
                        .append("</span><span class=\"chips\">").append(names)
                        .append("</span></span><span class=\"trail\">")
                        .append(moveGroupButton(group.getKey(), name, true, place - 2,
                                place > 1, view))
                        .append(moveGroupButton(group.getKey(), name, false, place,
                                place < groups.size(), view))
                        .append("<a class=\"ib\" href=\"/fleet"
                                + "?tab=shared&amp;scope=").append(escapeHtml(urlEncode(group.getKey())))
                        .append("\" aria-label=\"Shared settings of ").append(name)
                        .append("\" title=\"Shared settings\">").append(glyph("open"))
                        .append("</a><form method=\"post\" action=\"/fleet\">")
                        .append(hidden("what", "remove_group")).append(hidden("id", group.getKey()))
                        .append(hidden("return", view.address()))
                        .append("<button type=\"submit\" class=\"ib\" aria-label=\"Remove ")
                        .append(name).append("\" title=\"Remove\" data-confirm=\"")
                        .append(escapeHtml("Remove the group " + group.getValue() + "?\n\nThe group's shared"
                                + " settings stop; the group's panels keep the current"
                                + " settings."))
                        .append("\">").append(glyph("trash")).append("</button></form></span></li>");
            }
            html.append("</ul><p class=\"hint\">").append(escapeHtml(GROUP_ORDER)).append("</p>");
        }
        html.append("</div>");
        StringBuilder suggestions = new StringBuilder();
        for (String suggestion : FleetDocument.GROUP_SUGGESTIONS) {
            if (!groups.containsValue(suggestion)) {
                suggestions.append("<option value=\"").append(escapeHtml(suggestion)).append("\">");
            }
        }
        html.append("<form method=\"post\" action=\"/fleet\">").append(hidden("what", "add_group"))
                .append(hidden("return", view.address()))
                .append(fieldWithId("fleet-page-group-name", "text", "name", "New group", "",
                        " list=\"fleet-page-suggestions\" autocomplete=\"off\"", null))
                .append("<datalist id=\"fleet-page-suggestions\">").append(suggestions)
                .append("</datalist><div class=\"actions tight\"><button class=\"tonal\""
                        + " type=\"submit\">Add group</button></div></form></section>");
        return html.toString();
    }

    private String fleetSharedTab(java.util.Map<String, Object> list, FleetView view, String key) {
        java.util.Map<String, String> groups = FleetDocument.groups(list);
        String scope = FleetDocument.EVERYONE.equals(view.scope) || groups.containsKey(view.scope)
                ? view.scope : FleetDocument.EVERYONE;
        java.util.List<String> ids = new java.util.ArrayList<>(
                java.util.Arrays.asList(FleetDocument.SECTIONS));
        ids.remove("alerts");
        String chosen = ids.contains(view.section) ? view.section : ids.get(0);
        String base = "/fleet?tab=shared&amp;scope=" + escapeHtml(urlEncode(scope));
        StringBuilder nav = new StringBuilder("<section class=\"card nav\">"
                + unknownScope(view.scope, scope) + "<div class=\"chips\""
                + " role=\"group\" aria-label=\"Shared in\">");
        nav.append(scopeChip(FleetDocument.EVERYONE, FleetDocument.EVERYONE_NAME, scope));
        for (java.util.Map.Entry<String, String> group : groups.entrySet()) {
            nav.append(scopeChip(group.getKey(), group.getValue(), scope));
        }
        nav.append("</div><ul class=\"list seg\" id=\"fleet-shared\"").append(fleetLists(key))
                .append(">");
        for (String section : ids) {
            java.util.Map<String, Object> values = FleetDocument.sectionValues(list, scope, section);
            String summary = FleetProfile.summary(context, section, values);
            if (FleetDocument.EVERYONE.equals(scope)) {
                java.util.List<String> winners = new java.util.ArrayList<>();
                for (java.util.Map.Entry<String, String> group : groups.entrySet()) {
                    if (FleetDocument.sectionValues(list, group.getKey(), section) != null) {
                        winners.add(group.getValue());
                    }
                }
                if (values != null && !winners.isEmpty()) {
                    summary += " · not for " + String.join(", ", winners);
                }
            }
            nav.append(navRow("<li class=\"two\"><a class=\"rowlink plain\" href=\"" + base
                    + "&amp;section=" + section + "&amp;detail=1\"><span class=\"lead\">"
                    + glyph(values == null ? "minus" : "check") + "</span><span class=\"text\">"
                    + "<span class=\"h\">" + escapeHtml(FleetDocument.sectionLabel(section))
                    + "</span><span class=\"s\">" + escapeHtml(summary) + "</span></span></a></li>",
                    section, section.equals(chosen)));
        }
        nav.append("</ul></section>");
        StringBuilder detail = new StringBuilder();
        for (String section : ids) {
            detail.append(pane(section, chosen, fleetSectionDetail(list, scope, section, view)));
        }
        return listDetail("fleet", view.detail, nav.toString(), detail.toString(),
                " data-base=\"/fleet?tab=shared&scope=" + escapeHtml(urlEncode(scope))
                        + "&section=\" data-list=\"/fleet?tab=shared&scope="
                        + escapeHtml(urlEncode(scope)) + "\"");
    }

    private String fleetAlertsTab(java.util.Map<String, Object> list, FleetView view) {
        java.util.Map<String, String> groups = FleetDocument.groups(list);
        String scope = FleetDocument.EVERYONE.equals(view.scope) || groups.containsKey(view.scope)
                ? view.scope : FleetDocument.EVERYONE;
        StringBuilder chips = new StringBuilder("<div class=\"chips scopes\" role=\"group\""
                + " aria-label=\"Shared in\">");
        chips.append(scopeChip(FleetDocument.EVERYONE, FleetDocument.EVERYONE_NAME, scope,
                "alerts"));
        for (java.util.Map.Entry<String, String> group : groups.entrySet()) {
            chips.append(scopeChip(group.getKey(), group.getValue(), scope, "alerts"));
        }
        return chips.append("</div>").append(unknownScope(view.scope, scope))
                + fleetSectionDetail(list, scope, "alerts", view) + latelyCard();
    }

    private java.util.Map<String, Object> asPosted(String section,
            java.util.Map<String, Object> values, Map<String, String> posted) {
        if (posted == null) {
            return values;
        }
        java.util.Map<String, Object> shown = new java.util.LinkedHashMap<>(values);
        for (FleetProfile.Field field : FleetProfile.fields(context, section)) {
            String typed = posted.get(field.key);
            if ("switch".equals(field.type)) {
                shown.put(field.key, typed != null && !"0".equals(typed));
            } else if (typed != null && !"password".equals(field.type)) {
                shown.put(field.key, typed);
            }
        }
        return shown;
    }

    /**
     * For an address with a group no longer there: the page shows the whole fleet, and a Save would
     * share there, so it says so.
     */
    private static String unknownScope(String asked, String shown) {
        return asked.equals(shown) ? "" : "<p class=\"notice\">No group is called "
                + escapeHtml(asked) + ": the whole fleet is shown, and a Save shares there.</p>";
    }

    private String latelyCard() {
        java.util.List<String[]> rows = FleetServer.lately(context);
        StringBuilder html = new StringBuilder("<section class=\"card\"><div class=\"cardhead\">"
                + "<h2>Lately</h2></div>");
        if (rows.isEmpty()) {
            return html.append("<p class=\"hint\">No alerts yet.</p></section>").toString();
        }
        html.append("<ul class=\"list\">");
        for (String[] row : rows) {
            html.append("<li class=\"two\"><span class=\"text\"><span class=\"h\">")
                    .append(escapeHtml(row[0])).append("</span><span class=\"s\">")
                    .append(escapeHtml(row[1])).append("</span></span></li>");
        }
        return html.append("</ul></section>").toString();
    }

    private static String scopeChip(String scope, String label, String chosen) {
        return scopeChip(scope, label, chosen, "shared");
    }

    private static String scopeChip(String scope, String label, String chosen, String tab) {
        return "<a class=\"fchip\" href=\"/fleet?tab=" + tab + "&amp;scope=" + escapeHtml(urlEncode(scope))
                + "\"" + (scope.equals(chosen) ? " aria-current=\"true\"" : "") + ">"
                + escapeHtml(label) + "</a>";
    }

    private String fleetSectionDetail(java.util.Map<String, Object> list, String scope,
            String section, FleetView view) {
        java.util.Map<String, Object> values = FleetDocument.sectionValues(list, scope, section);
        String label = FleetDocument.sectionLabel(section);
        String in = FleetDocument.EVERYONE.equals(scope) ? "the whole fleet"
                : "the group " + FleetDocument.groupName(list, scope);
        FleetView back = FleetView.of(java.util.Collections.emptyMap());
        back.tab = section.equals("alerts") ? "alerts" : "shared";
        back.scope = scope;
        back.section = section;
        back.detail = view.detail;
        StringBuilder html = new StringBuilder("<section class=\"card\"><div class=\"cardhead\">"
                + "<h2>" + escapeHtml(label) + "</h2></div>");
        html.append("<form method=\"post\" action=\"/fleet\">").append(hidden("what", "share"))
                .append(hidden("scope", scope)).append(hidden("section", section))
                .append(hidden("return", back.address())).append("<div class=\"switches\">")
                .append(switchRow("fleet-share-" + section, "Shared in " + in,
                        " name=\"shared\" value=\"1\" data-submit=\"1\"", values != null))
                .append("</div><div class=\"actions nojs\"><button class=\"tonal\" type=\"submit\">"
                        + "Save</button></div></form>");
        html.append("<p class=\"hint\">").append(values == null ? (section.equals("alerts")
                ? "Not shared: no alerts are raised for " + escapeHtml(in) + ". Switched on, this"
                        + " panel's alerts are shared."
                : "Not shared: each panel keeps a separate setting.") : "Shared with every panel of "
                + escapeHtml(in) + ".").append("</p>");
        if (section.equals("alerts")) {
            return html.append(values == null ? "" : fleetAlertsForm(scope,
                    asPosted(section, values, view.posted)))
                    .append("</section>").toString();
        }
        if (values != null && section.equals("integrations")) {
            html.append("<dl class=\"values\"><dt>Integrations</dt><dd>")
                    .append(escapeHtml(FleetProfile.summary(context, section, values)))
                    .append("</dd></dl>");
        } else if (values != null) {
            String scopeName = FleetDocument.EVERYONE.equals(scope) ? "the whole fleet"
                    : FleetDocument.groupName(list, scope);
            html.append("<form method=\"post\" action=\"/fleet/shared\">")
                    .append(hidden("scope", scope)).append(hidden("section", section))
                    .append(profileFields(context, "shared-" + section, section,
                            asPosted(section, values, view.posted)))
                    .append("<div class=\"actions\"><button class=\"primary\" type=\"submit\">Save for ")
                    .append(escapeHtml(scopeName)).append("</button></div></form>");
        }
        if (values != null) {
            html.append(sharedWho(list, scope, section));
        }
        return html.append("</section>").toString();
    }

    private String sharedWho(java.util.Map<String, Object> list, String scope, String section) {
        Long stamp = FleetDocument.sharedBy(list, section).get(scope);
        java.util.Map<String, java.util.Map<String, Object>> entries = new java.util.HashMap<>();
        for (java.util.Map<String, Object> entry : FleetDocument.members(list)) {
            entries.put(TinyJson.string(entry, FleetDocument.ID, ""), entry);
        }
        StringBuilder rows = new StringBuilder();
        for (FleetHealth.Member member : FleetServer.healthMembers(context)) {
            java.util.Map<String, Object> entry = entries.get(member.id);
            String wins = entry == null ? null
                    : FleetDocument.winsOver(list, entry, scope, section);
            if (wins != null) {
                rows.append("<li class=\"two\"><span class=\"lead\"><span class=\"dot off\">"
                        + "</span></span><span class=\"text\"><span class=\"h\">")
                        .append(escapeHtml(member.name)).append("</span><span class=\"s\">")
                        .append(escapeHtml(FleetDocument.groupName(list, wins) + " wins"))
                        .append("</span></span></li>");
                continue;
            }
            if (entry == null || !scope.equals(FleetDocument.sourceGroup(list, entry, section))) {
                continue;
            }
            String state = FleetHealth.sharedState(member, section, stamp == null ? 0 : stamp);
            rows.append("<li class=\"two\"><span class=\"lead\"><span class=\"dot ")
                    .append(FleetHealth.APPLIED.equals(state) ? "ok" : FleetHealth.REFUSED
                            .equals(state) ? "warn" : "off").append("\"></span></span><span"
                            + " class=\"text\"><span class=\"h\">").append(escapeHtml(member.name))
                    .append("</span><span class=\"s\">").append(escapeHtml(FleetHealth
                            .sharedStateWords(member, section, stamp == null ? 0 : stamp)))
                    .append("</span></span></li>");
        }
        String in = FleetDocument.EVERYONE.equals(scope) ? "the whole fleet"
                : FleetDocument.groupName(list, scope);
        return "<p class=\"label\">On the panels of " + escapeHtml(in) + "</p>"
                + (rows.length() == 0 ? "<p class=\"hint\">No panel takes this setting from here.</p>"
                        : "<ul class=\"list\">" + rows + "</ul>")
                + "<p class=\"hint\">A saved shared setting reaches every panel automatically; a"
                + " panel that was offline catches up when back online.</p>";
    }

    private String fleetAlertsForm(String scope, java.util.Map<String, Object> values) {
        return "<form method=\"post\" action=\"/alerts\">" + hidden("scope", scope)
                + profileFields(context, "alerts-alerts", "alerts", values)
                + "<div class=\"actions\"><button class=\"primary\" type=\"submit\">Save"
                + "</button></div></form><form method=\"post\" action=\"/alerts/test\">"
                + hidden("scope", scope) + "<div class=\"actions\"><button class=\"tonal\""
                + " type=\"submit\">Send a test alert</button></div><p class=\"hint\">"
                + escapeHtml(ALERTS_TEST) + "</p></form>";
    }

    private org.json.JSONObject namedSettings(org.json.JSONObject answer) {
        java.util.Map<String, Object> list = KioskConfig.fleetDocumentOf(context);
        org.json.JSONObject sections = answer.optJSONObject("sections");
        if (sections == null) {
            return answer;
        }
        try {
            for (String section : FleetServer.OWN_SECTIONS) {
                org.json.JSONObject one = sections.optJSONObject(section);
                if (one == null) {
                    continue;
                }
                String from = one.optString("from", "");
                one.put("label", FleetDocument.sectionLabel(section));
                one.put("from_words", from.isEmpty() ? "Not shared"
                        : FleetDocument.EVERYONE.equals(from) ? "Whole fleet"
                        : FleetDocument.groupName(list, from));
            }
        } catch (org.json.JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
        return answer;
    }

    private static String profileFields(Context context, String prefix, String section,
            java.util.Map<String, Object> values) {
        StringBuilder html = new StringBuilder("<div class=\"switches\">");
        for (FleetProfile.Field field : FleetProfile.fields(context, section)) {
            Object value = values.get(field.key);
            String text = FleetProfile.shown(value);
            String id = prefix + "-" + field.key;
            if (field.whenKey != null) {
                html.append("</div><div data-when-key=\"").append(field.whenKey)
                        .append("\" data-when=\"").append(String.join(" ", field.whenValues))
                        .append("\"").append(field.shownFor(FleetProfile.shown(
                                values.get(field.whenKey))) ? "" : " hidden")
                        .append("><div class=\"switches\">");
            }
            if (field.key.equals("alert_ntfy_url")) {
                html.append("</div><h3 class=\"formpart\">").append(ALERTS_SEND_TO)
                        .append("</h3>").append(FleetProfile.alertChannelSet(values) ? ""
                                : "<p class=\"hint\">" + escapeHtml(ALERTS_NO_CHANNEL) + "</p>")
                        .append("<div class=\"switches\">");
            } else if (field.key.equals(FleetProfile.ALERTS_READY_MADE)) {
                html.append("</div><h3 class=\"formpart\">").append(ALERTS_READY)
                        .append("</h3><div").append(FleetProfile.alertChannelSet(values) ? ""
                                : " class=\"greyed\"").append("><div class=\"switches\">");
            }
            switch (field.type) {
                case "switch":
                    html.append(switchRow(id, field.label, " name=\"" + field.key
                            + "\" value=\"1\"", Boolean.TRUE.equals(value)));
                    break;
                case "select": {
                    StringBuilder choices = new StringBuilder();
                    boolean held = false;
                    for (int i = 0; i + 1 < field.options.length; i += 2) {
                        choices.append(selectOption(field.options[i], field.options[i + 1],
                                text));
                        held |= field.options[i].equals(text);
                    }
                    if (!held && !text.isEmpty()) {
                        // Chosen on another panel and missing here: kept, not swapped silently.
                        choices.insert(0, selectOption(text, text, text));
                    } else if (field.options.length == 0) {
                        choices.insert(0, selectOption("", "None here", text));
                    }
                    html.append("</div>").append(selectField(id, field.key, field.label, null,
                            choices.toString(), null)).append("<div class=\"switches\">");
                    break;
                }
                case "password": {
                    boolean set = Boolean.TRUE.equals(values.get(field.key + "_set"))
                            || !text.isEmpty();
                    html.append("</div>").append(fieldWithId(id, "password", field.key,
                            field.label, "", "", set ? BLANK_KEEPS : "None set."))
                            .append("<div class=\"switches\">");
                    if (set && field.key.startsWith("alert_")) {
                        html.append(switchRow(id + "-clear", removeSaved(field.label),
                                " name=\"" + field.key + "_clear\" value=\"1\"", false));
                    }
                    break;
                }
                default:
                    html.append("</div>").append(fieldWithId(id, "number".equals(field.type)
                            ? "number" : "text", field.key, field.label, text, "", null))
                            .append("<div class=\"switches\">");
            }
            if (field.whenKey != null) {
                html.append("</div></div><div class=\"switches\">");
            }
        }
        return html.append("alerts".equals(section) ? "</div></div>" : "</div>").toString();
    }

    private String fleetHistoryDetail(FleetView view) {
        FleetView back = FleetView.of(java.util.Collections.emptyMap());
        back.tab = "history";
        StringBuilder html = new StringBuilder("<section class=\"card\"><h2>History</h2>");
        java.util.List<FleetServer.HistoryEntry> history = FleetServer.history(context);
        if (history.isEmpty()) {
            html.append("<p class=\"hint\">No changes kept yet.</p>");
        }
        int shownCount = 0;
        html.append("<ul class=\"list seg\">");
        for (FleetServer.HistoryEntry entry : history) {
            if (shownCount++ == FleetServer.HISTORY_SHOWN) {
                html.append("</ul><details class=\"older\"><summary>Older changes</summary>"
                        + "<ul class=\"list seg\">");
            }
            html.append("<li class=\"two\"><span class=\"text\"><span class=\"h wrap\">")
                    .append(entry.changes.isEmpty() ? "No change to the fleet's name, panels,"
                            + " groups or shared settings"
                            : escapeHtml(capitalized(String.join("; ", entry.changes))))
                    .append("</span><span class=\"s\">").append(escapeHtml(entry.author))
                    .append(", ").append(escapeHtml(FleetServer.readableTime(entry.updated)))
                    .append(entry.held ? " · now" : "").append("</span></span>");
            boolean panelsOnly = !entry.changes.isEmpty();
            for (String change : entry.changes) {
                panelsOnly &= change.startsWith("panel ");
            }
            if (!entry.held && !panelsOnly) {
                html.append("<span class=\"trail\"><form method=\"post\" action=\"/fleet\">")
                        .append(hidden("what", "restore"))
                        .append(hidden("version", Long.toString(entry.version)))
                        .append(hidden("return", back.address()))
                        .append("<button class=\"ib\" type=\"submit\" aria-label=\"Restore\""
                                + " title=\"Restore\""
                                + " data-confirm=\"").append(escapeHtml("Restore the fleet settings of "
                                + FleetServer.readableTime(entry.updated) + "?\n\nThe fleet name,"
                                + " groups and shared settings are set again for every panel; the"
                                + " list of panels stays unchanged."))
                        .append("\">").append(glyph("reload")).append("</button></form></span>");
            }
            html.append("</li>");
        }
        html.append("</ul>");
        if (shownCount > FleetServer.HISTORY_SHOWN) {
            html.append("</details>");
        }
        html.append("<p class=\"hint\">The last ").append(KioskConfig.FLEET_HISTORY_SIZE)
                .append(" changes. Restore sets the fleet name, groups and shared settings back"
                        + " to that moment; the list of panels stays.</p></section>");
        return html.toString();
    }

    private String fleetDialogs(java.util.Map<String, Object> list) {
        String byCode = addByCodeForm(null, null).replaceFirst("^<p class=\"hint\">[^<]*</p>", "")
                .replaceFirst("(<form[^>]*>)",
                        "$1" + java.util.regex.Matcher.quoteReplacement(hidden("back", "fleet")));
        return "<dialog id=\"add-panel\" class=\"sheet\" aria-labelledby=\"add-panel-title\">"
                + "<div class=\"cardhead\"><h2 id=\"add-panel-title\">Add a panel</h2>"
                + "<a class=\"ib\" href=\"#\" data-close aria-label=\"Close\" title=\"Close\">"
                + glyph("close") + "</a></div>"
                + "<div class=\"segmented\" role=\"group\" aria-label=\"How\">"
                + "<button type=\"button\" data-way=\"code\" aria-pressed=\"true\">By the panel's code"
                + "</button><button type=\"button\" data-way=\"invite\" aria-pressed=\"false\">"
                + "Invitation QR</button></div>"
                + "<div data-way-pane=\"code\">" + byCode + "</div>"
                + "<div data-way-pane=\"invite\">" + inviteBlock() + "</div></dialog>"
                + (FleetDocument.members(list).size() > 1
                        ? "<dialog id=\"announce\" class=\"sheet\" aria-label=\"Announce\">"
                                + speakersCard(list)
                                        .replaceFirst("<h2>Speakers</h2>", "<h2>Announce</h2>")
                                        .replaceFirst("(id=\"speakers-count\"></span>)", "$1"
                                                + "<a class=\"ib\" href=\"#\" data-close"
                                                + " aria-label=\"Close\" title=\"Close\">"
                                                + java.util.regex.Matcher.quoteReplacement(
                                                        glyph("close")) + "</a>")
                                + "</dialog>" : "");
    }

    private String saveShared(Map<String, String> form, String section) {
        if (!FleetServer.proStatus(context).pro) {
            return "Not changed: the All panels page is Muralis Pro. " + FleetServer.proLine(context);
        }
        java.util.Map<String, Object> list = KioskConfig.fleetDocumentOf(context);
        String asked = form.getOrDefault("scope", "");
        if (list != null && !asked.isEmpty() && !FleetDocument.EVERYONE.equals(asked)
                && !FleetDocument.groups(list).containsKey(asked)) {
            // Never another scope than the one asked for: an unknown group is refused.
            return "Not saved: no group is called " + asked + ".";
        }
        String scope = list != null && (FleetDocument.EVERYONE.equals(asked)
                || FleetDocument.groups(list).containsKey(asked)) ? asked
                : section.equals("alerts") ? FleetProfile.alertsScope(list) : FleetDocument.EVERYONE;
        java.util.Map<String, Object> shared = list == null ? null
                : FleetDocument.sectionValues(list, scope, section);
        String[] problem = new String[1];
        java.util.Map<String, Object> values = FleetProfile.fromForm(context, section, form,
                shared != null ? shared : FleetProfile.read(context, section), problem);
        String refused = values == null ? problem[0]
                : FleetServer.shareSection(context, scope, section, values);
        return refused == null ? null : "Not saved: " + refused + ".";
    }

    /**
     * Every refusal on these pages opens with "Not" or "No" (keep it so), and a partial success
     * says "except" or "did not".
     */
    static String noticeHtml(String notice) {
        boolean bad = notice.startsWith("Not ") || notice.startsWith("No ")
                || notice.contains("except") || notice.contains("did not")
                || notice.contains("could not") || notice.contains("cannot");
        return "<p class=\"notice" + (bad ? "" : " ok") + "\">" + escapeHtml(notice) + "</p>";
    }

    private static String capitalized(String line) {
        return line.isEmpty() ? line : Character.toUpperCase(line.charAt(0)) + line.substring(1);
    }

    private String saveFleetPage(Map<String, String> form) {
        if (!FleetServer.proStatus(context).pro) {
            return "Not changed: the All panels page is Muralis Pro. " + FleetServer.proLine(context);
        }
        String what = form.getOrDefault("what", "");
        String refused;
        switch (what) {
            case "panel": {
                java.util.List<String> groups = new java.util.ArrayList<>();
                for (String key : form.keySet()) {
                    if (key.startsWith("group_") && isTrue(form.get(key))) {
                        groups.add(key.substring("group_".length()));
                    }
                }
                refused = isTrue(form.get("remove"))
                        ? FleetServer.removeMember(context, form.getOrDefault("spki", ""), true)
                        : FleetServer.setMemberGroups(context, form.getOrDefault("spki", ""),
                                groups);
                break;
            }
            case "add_group":
                refused = FleetServer.createGroup(context, form.getOrDefault("name", ""),
                        new String[1]);
                break;
            case "move_group": {
                int to;
                try {
                    to = Integer.parseInt(form.getOrDefault("to", "").trim());
                } catch (NumberFormatException notANumber) {
                    refused = "the place to move the group to is missing";
                    break;
                }
                refused = FleetServer.moveGroup(context, form.getOrDefault("id", ""), to);
                break;
            }
            case "remove_group":
                refused = FleetServer.removeGroup(context, form.getOrDefault("id", ""));
                break;
            case "restore": {
                long version;
                try {
                    version = Long.parseLong(form.getOrDefault("version", "").trim());
                } catch (NumberFormatException notANumber) {
                    refused = "no such version";
                    break;
                }
                refused = FleetServer.restoreVersion(context, version);
                break;
            }
            case "share": {
                String scope = form.getOrDefault("scope", FleetDocument.EVERYONE);
                String section = form.getOrDefault("section", "");
                if (!java.util.Arrays.asList(FleetDocument.SECTIONS).contains(section)) {
                    refused = "no such section";
                    break;
                }
                boolean on = isTrue(form.getOrDefault("shared", "0"));
                boolean was = FleetDocument.sectionValues(KioskConfig.fleetDocumentOf(context),
                        scope, section) != null;
                // On already, nothing changes, so a stale page cannot overwrite what the scope
                // shares now.
                refused = on == was ? null : FleetServer.shareSection(context, scope, section,
                        on ? FleetProfile.read(context, section) : null);
                break;
            }
            default:
                refused = "nothing to do";
        }
        return refused == null ? null : "Not done: " + refused + ".";
    }

    private String buildScreensaverPage(String notice, String at) {
        ScreensaverPolicy.Settings saver = KioskConfig.screensaverOf(context);
        boolean problem = saver.enabled()
                && ScreensaverPolicy.modeProblem(saver.mode, saver.url) != null;
        StringBuilder onWake = new StringBuilder();
        for (String[] choice : KioskCommandDispatcher.AMBIENT_ON_WAKE_WORDS) {
            onWake.append(selectOption(choice[0], choice[1], saver.onWake));
        }
        StringBuilder html = new StringBuilder(pageStart("Ambient", null,
                settingsAt("ambient")));
        if (notice != null && !notice.isEmpty()) {
            html.append(noticeHtml(notice));
        }
        org.json.JSONObject titles = new org.json.JSONObject();
        for (String mode : new String[] {ScreensaverPolicy.DIM, ScreensaverPolicy.FILM,
                ScreensaverPolicy.URL, ScreensaverPolicy.PICTURES}) {
            try {
                titles.put(mode, ScreensaverPolicy.optionsTitle(mode));
            } catch (org.json.JSONException ignored) {
            }
        }
        boolean library = ScreensaverPolicy.PICTURES.equals(saver.mode);
        html.append("<div class=\"ld").append(library ? "" : " one")
                .append("\" id=\"ambient-page\" data-mode=\"")
                .append(escapeHtml(saver.mode)).append("\" data-titles=\"")
                .append(escapeHtml(titles.toString())).append("\">")
                .append(pictureLibraryBox())
                .append("<div class=\"detail\"><section class=\"card")
                .append(ScreensaverPolicy.OFF.equals(saver.mode) ? " gone" : "")
                .append("\" id=\"ambient-options\"><h2 id=\"ambient-options-title\">")
                .append(escapeHtml(ScreensaverPolicy.optionsTitle(saver.mode))).append("</h2>")
                .append(fieldWithId("ambient-idle", "number", null,
                        "Start after (seconds, 0 = never)",
                        String.valueOf(saver.idleSeconds),
                        " data-setting=\"ambient_start_after_seconds\" min=\"0\" max=\""
                                + ScreensaverPolicy.MAX_SECONDS + "\" step=\"1\"", null))
                .append(fieldWithId("ambient-off", "number", null,
                        "Display off after (seconds of Ambient, 0 = never)",
                        String.valueOf(saver.offSeconds),
                        " data-setting=\"ambient_off_seconds\" min=\"0\" max=\""
                                + ScreensaverPolicy.MAX_SECONDS + "\" step=\"1\"", null))
                .append("<div id=\"ambient-url-field\"")
                .append(ScreensaverPolicy.URL.equals(saver.mode) ? "" : " class=\"gone\"").append(">")
                .append(fieldWithId("ambient-url", "text", null, "Web page address", saver.url,
                        " data-setting=\"ambient_url\" inputmode=\"url\"", null))
                .append("</div>")
                .append("<div id=\"ambient-dim-field\"")
                .append(ScreensaverPolicy.DIM.equals(saver.mode) ? "" : " class=\"gone\"").append(">")
                .append(fieldWithId("ambient-dim", "number", null,
                        "Dim brightness (percent)", String.valueOf(saver.dimPercent),
                        " data-setting=\"ambient_dim_percent\" min=\"1\" max=\"100\" step=\"1\"",
                        null))
                .append("</div>")
                .append("<div id=\"ambient-wake-field\"")
                .append(ScreensaverPolicy.wakeChoiceApplies(saver.mode) ? "" : " class=\"gone\"")
                .append(">")
                .append(selectField("ambient-on-wake", null, "On wake",
                        "ambient_on_wake", onWake.toString(), null))
                .append("<p class=\"hint\">").append(escapeHtml(ON_WAKE_MEANING)).append("</p>")
                .append("</div>")
                .append(pictureOptions(saver))
                .append("<p class=\"hint").append(problem ? " bad" : "").append("\" id=\"ambient-note\">")
                .append(escapeHtml(ScreensaverPolicy.describe(saver,
                        KioskRuntimeState.screensaverActive())))
                .append("</p>")
                .append("<div class=\"actions\">")
                .append(quickAction("ambient.start", "Preview", "tonal", null))
                .append("</div>")
                .append("</section></div>")
                .append("</div>");
        html.append(commandScript);
        html.append(settingScript);
        html.append(statsScript);
        html.append(themeScript);
        html.append("</main></body></html>");
        return html.toString();
    }

    private String saveScreensaverSettings(Map<String, String> form) {
        KioskConfig.Editor editor = KioskConfig.edit(context);
        boolean changed = false;
        if (form.containsKey("ambient_mode")) {
            String mode = form.get("ambient_mode");
            if (!ScreensaverPolicy.isMode(mode)) {
                return "Not saved: Mode must be off, dim, film, url or pictures.";
            }
            editor.screensaverMode(mode);
            changed = true;
        }
        if (form.containsKey("ambient_start_after_seconds")) {
            Integer seconds = ScreensaverPolicy.parseSeconds(
                    form.get("ambient_start_after_seconds"));
            if (seconds == null) {
                return "Not saved: Start after " + ScreensaverPolicy.SECONDS_RULE + ".";
            }
            editor.screensaverIdleSeconds(seconds);
            changed = true;
        }
        if (form.containsKey("ambient_off_seconds")) {
            Integer seconds = ScreensaverPolicy.parseSeconds(form.get("ambient_off_seconds"));
            if (seconds == null) {
                return "Not saved: Display off after "
                        + ScreensaverPolicy.SECONDS_RULE + ".";
            }
            editor.screensaverOffSeconds(seconds);
            changed = true;
        }
        if (form.containsKey("ambient_url")) {
            String url = form.get("ambient_url").trim();
            if (!url.isEmpty()) {
                String problem = KioskCommandDispatcher.validateDashboardUrl(url);
                if (problem != null) {
                    return "Not saved: " + problem + ".";
                }
            }
            editor.screensaverUrl(url);
            changed = true;
        }
        if (form.containsKey("ambient_dim_percent")) {
            Integer percent = ScreensaverPolicy.parseDimPercent(form.get("ambient_dim_percent"));
            if (percent == null) {
                return "Not saved: Dim brightness " + ScreensaverPolicy.DIM_RULE + ".";
            }
            editor.screensaverDimPercent(percent);
            changed = true;
        }
        if (form.containsKey("ambient_on_wake")) {
            String onWake = form.get("ambient_on_wake");
            if (!ScreensaverPolicy.isOnWake(onWake)) {
                return "Not saved: On wake must be ambient or dashboard.";
            }
            editor.screensaverOnWake(onWake);
            changed = true;
        }
        if (form.containsKey("ambient_picture_seconds")) {
            Integer seconds = ScreensaverPolicy.parsePictureSeconds(
                    form.get("ambient_picture_seconds"));
            if (seconds == null) {
                return "Not saved: Picture duration " + ScreensaverPolicy.PICTURE_SECONDS_RULE + ".";
            }
            editor.screensaverPictureSeconds(seconds);
            changed = true;
        }
        if (form.containsKey("ambient_transition")) {
            String transition = form.get("ambient_transition");
            if (!ScreensaverPolicy.isTransition(transition)) {
                return "Not saved: Transition must be cut, fade or slide.";
            }
            editor.screensaverTransition(transition);
            changed = true;
        }
        if (form.containsKey("ambient_picture_fit")) {
            String fit = form.get("ambient_picture_fit");
            if (!ScreensaverPolicy.isFit(fit)) {
                return "Not saved: Picture fit must be fit, fill, stretch or actual.";
            }
            editor.screensaverPictureFit(fit);
            changed = true;
        }
        if (form.containsKey("ambient_shuffle")) {
            editor.screensaverShuffle(isTrue(form.get("ambient_shuffle")));
            changed = true;
        }
        if (form.containsKey("ambient_one_per_start")) {
            editor.screensaverOnePerCycle(isTrue(form.get("ambient_one_per_start")));
            changed = true;
        }
        if (form.containsKey("ambient_credit")) {
            editor.screensaverCredit(isTrue(form.get("ambient_credit")));
            changed = true;
        }
        if (form.containsKey("ambient_credit_corner")) {
            String corner = form.get("ambient_credit_corner");
            if (!ScreensaverPolicy.isCorner(corner)) {
                return "Not saved: Credit corner must be bottom_left, bottom_right, top_left or top_right.";
            }
            editor.screensaverCreditCorner(corner);
            changed = true;
        }
        if (changed) {
            editor.apply();
        }
        return null;
    }

    private static String selectOption(String value, String label, String current) {
        return "<option value=\"" + escapeHtml(value) + "\""
                + (value.equals(current) ? " selected" : "") + ">" + escapeHtml(label)
                + "</option>";
    }


    /**
     * An ordinary install gets a disabled menu, which the poll leaves alone and the settings script
     * never posts.
     */
    private String displayOffControl() {
        String current = KioskConfig.displayOffMethodOf(context);
        boolean deviceOwner = KioskService.isDeviceOwner(context);
        StringBuilder options = new StringBuilder();
        if (deviceOwner) {
            for (String[] choice : KioskCommandDispatcher.DISPLAY_OFF_WORDS) {
                options.append(selectOption(choice[0], choice[1], current));
            }
        } else {
            options.append(selectOption(DisplayOffPolicy.FILM, KioskCommandDispatcher.wordOf(
                    KioskCommandDispatcher.DISPLAY_OFF_WORDS, DisplayOffPolicy.FILM),
                    DisplayOffPolicy.FILM));
        }
        return selectField("display-off-method", null, "Display off method",
                deviceOwner ? "display_off_method" : null, options.toString(),
                deviceOwner ? DISPLAY_OFF_MEANING : null, !deviceOwner)
                + "<p class=\"hint bad\" id=\"display-off-note\""
                + (KioskService.displayOffWarning(context) ? "" : " hidden") + ">"
                + (KioskService.displayOffWarning(context)
                        ? escapeHtml(KioskService.describeDisplayOff(context)) : "") + "</p>";
    }


    private String autoBrightnessControl() {
        if (!KioskService.hasLightSensor(context)) {
            return "";
        }
        return switchRow("auto-brightness", "Automatic brightness", "",
                KioskService.isAutoBrightnessOn(context));
    }

    private String writeSettingsHint() {
        if (KioskService.canWriteSystemSettings(context)) {
            return "";
        }
        return "<p class=\"hint\">Brightness needs the \"Modify system settings\" permission:"
                + " grant the permission on the panel, in Display.</p>";
    }

    /**
     * The shapes StatusIcon draws on the tablet, at the same 24-unit geometry. Keep the two sets in
     * step when either changes.
     */
    private static String statusChip() {
        return "<div class=\"chip\">"
                + "<div class=\"row\"><span id=\"chip-battery\">--</span>"
                + BATTERY_SVG + "</div>"
                + "<div class=\"row\"><span id=\"chip-address\">--</span>"
                + ADDRESS_SVG + "</div>"
                + "<div class=\"row pair\">"
                + "<span class=\"row\"><span id=\"chip-ram\">--</span>" + MEMORY_SVG + "</span>"
                + "<span class=\"row\"><span id=\"chip-cpu\">--</span>" + CPU_SVG + "</span>"
                + "</div></div>";
    }

    private static final String SVG_OPEN =
            "<svg class=\"ico\" viewBox=\"0 0 24 24\" fill=\"none\" "
            + "stroke=\"currentColor\" stroke-width=\"1.7\" stroke-linecap=\"round\" "
            + "stroke-linejoin=\"round\" aria-hidden=\"true\">";

    private static final String BATTERY_SVG =
            "<svg class=\"ico\" id=\"chip-battery-icon\" viewBox=\"0 0 24 24\" "
            + "fill=\"none\" stroke=\"currentColor\" stroke-width=\"1.7\" "
            + "stroke-linejoin=\"round\" role=\"img\" aria-label=\"battery\">"
            + "<rect x=\"10\" y=\"1.9\" width=\"4\" height=\"2.3\" rx=\"1\" "
            + "fill=\"currentColor\" stroke=\"none\"/>"
            + "<rect x=\"6.5\" y=\"4\" width=\"11\" height=\"18\" rx=\"3\"/>"
            + "<rect id=\"chip-battery-fill\" x=\"8.4\" y=\"20.1\" width=\"7.2\" "
            + "height=\"0\" rx=\"1\" fill=\"currentColor\" stroke=\"none\"/>"
            + "</svg>";

    private static final String ADDRESS_SVG = SVG_OPEN
            + "<circle cx=\"12\" cy=\"12\" r=\"9\"/><path d=\"M3 12h18\"/>"
            + "<ellipse cx=\"12\" cy=\"12\" rx=\"4.2\" ry=\"9\"/></svg>";

    private static final String MEMORY_SVG = SVG_OPEN
            + "<rect x=\"6\" y=\"6\" width=\"12\" height=\"12\" rx=\"2\"/>"
            + "<rect x=\"9.5\" y=\"9.5\" width=\"5\" height=\"5\" rx=\"1\" "
            + "fill=\"currentColor\" stroke=\"none\"/>"
            + "<path stroke-width=\"1.4\" d=\"M9 3v3M12 3v3M15 3v3M9 18v3M12 18v3M15 18v3"
            + "M3 9h3M3 12h3M3 15h3M18 9h3M18 12h3M18 15h3\"/></svg>";

    private static final String CPU_SVG = SVG_OPEN
            + "<path d=\"M3.5 16 A8.5 8.5 0 0 1 20.5 16\"/><path d=\"M12 16 L16.6 10\"/>"
            + "<circle cx=\"12\" cy=\"16\" r=\"1.5\" fill=\"currentColor\" "
            + "stroke=\"none\"/></svg>";


    private static String sectionFormStart(String section, String notice, String noticeSection) {
        String message = notice != null && section.equals(noticeSection)
                ? noticeHtml(notice)
                : "";
        return "<form method=\"post\" action=\"" + settingsAt(section) + "\">" + message
                + "<input type=\"hidden\" name=\"section\" value=\"" + section + "\">";
    }


    private static String sectionFormEnd(String label) {
        return "<div class=\"actions\"><button class=\"primary\" type=\"submit\">"
                + escapeHtml(label) + "</button></div></form>";
    }


    private static String sectionFormEnd(String label, String besideHtml) {
        return "<div class=\"actions\"><button class=\"primary\" type=\"submit\">"
                + escapeHtml(label) + "</button>" + besideHtml + "</div></form>";
    }

    private static String baselineField(String value) {
        return "<input type=\"hidden\" name=\"baseline\" value=\"" + escapeHtml(value) + "\">";
    }


    /**
     * A phone's keyboard would add a space and a capital after a full stop. Not type="url": the
     * browser would refuse a host without a scheme before the server could add one.
     */
    private static String field(String type, String name, String label, String value) {
        return field(type, name, label, value, "", null);
    }


    private static String field(String type, String name, String label, String value,
            String extraAttributes, String support) {
        return fieldWithId("f-" + name, type, name, label, value, extraAttributes, support);
    }

    /**
     * The placeholder is one space, so :placeholder-shown can tell an empty box from a filled one.
     */
    private static String fieldWithId(String id, String type, String name, String label,
            String value, String extraAttributes, String support) {
        return fieldWithId(id, type, name, label, value, extraAttributes, support, "");
    }

    private static String fieldWithId(String id, String type, String name, String label,
            String value, String extraAttributes, String support, String supportAttributes) {
        return "<div class=\"field\"><input type=\"" + type + "\" id=\"" + id + "\""
                + (name == null ? "" : " name=\"" + name + "\"")
                // A caller's own placeholder replaces the blank one; a browser keeps only the first
                // of two.
                + " value=\"" + escapeHtml(value) + "\""
                + (extraAttributes.contains(" placeholder=") ? "" : " placeholder=\" \"")
                + (type.equals("text") ? MACHINE_TEXT : "") + extraAttributes + ">"
                + "<label for=\"" + id + "\">" + escapeHtml(label) + "</label>"
                + (support == null ? "" : "<p class=\"support\"" + supportAttributes + ">"
                        + escapeHtml(support) + "</p>")
                + "</div>";
    }

    private static String selectField(String id, String name, String label, String dataSetting,
            String options, String support) {
        return selectField(id, name, label, dataSetting, options, support, false);
    }

    private static String selectField(String id, String name, String label, String dataSetting,
            String options, String support, boolean disabled) {
        return "<div class=\"field\"><select id=\"" + id + "\""
                + (name == null ? "" : " name=\"" + name + "\"")
                + (dataSetting == null ? "" : " data-setting=\"" + dataSetting + "\"")
                + (disabled ? " disabled" : "") + ">"
                + options + "</select><label for=\"" + id + "\">" + escapeHtml(label) + "</label>"
                + (support == null ? "" : "<p class=\"support\">" + escapeHtml(support) + "</p>")
                + "</div>";
    }

    private static String switchRow(String id, String label, String attributes, boolean on) {
        return "<label class=\"switch\"><span>" + escapeHtml(label) + "</span>"
                + "<input type=\"checkbox\" id=\"" + id + "\"" + attributes
                + (on ? " checked" : "") + "></label>";
    }

    private static String urlField(String name, String label, String value) {
        return field("text", name, label, value, " inputmode=\"url\"", null);
    }

    private static final String MACHINE_TEXT =
            " autocapitalize=\"off\" autocorrect=\"off\" spellcheck=\"false\"";


    private static String quickAction(String command, String label, String buttonClass,
            String glyphName) {
        return "<form class=\"cmd\" method=\"post\" action=\"/api/command\">"
                + "<input type=\"hidden\" name=\"cmnd\" value=\"" + command + "\">"
                + "<button type=\"submit\"" + (buttonClass.isEmpty() ? "" : " class=\"" + buttonClass + "\"")
                + ">" + (glyphName == null ? "" : glyph(glyphName)) + escapeHtml(label)
                + "</button></form>";
    }



    private static String escapeHtml(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;");
    }

    private static Integer parsePortDigits(String value, int fallback) {
        if (value == null) {
            return fallback;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException invalid) {
            return null;
        }
    }

    private static Integer parsePort(String value, int fallback) {
        if (value == null) {
            return fallback;
        }
        try {
            int port = Integer.parseInt(value.trim());
            return port >= 1 && port <= 65535 ? port : null;
        } catch (NumberFormatException invalid) {
            return null;
        }
    }

    private static int parseIntOrDefault(String value, int fallback) {
        if (value == null) {
            return fallback;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException invalid) {
            return fallback;
        }
    }

    private static Map<String, String> parseQuery(String raw) {
        Map<String, String> result = new HashMap<>();
        if (raw == null || raw.isEmpty()) {
            return result;
        }
        for (String pair : raw.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int equals = pair.indexOf('=');
            String key = equals >= 0 ? pair.substring(0, equals) : pair;
            String value = equals >= 0 ? pair.substring(equals + 1) : "";
            String decodedKey = decodeOrNull(key);
            String decodedValue = decodeOrNull(value);
            if (decodedKey != null && decodedValue != null) {
                result.put(decodedKey, decodedValue);
            }
        }
        return result;
    }

    /** URLDecoder.decode throws IllegalArgumentException on "100%" or "%zz". */
    private static String decodeOrNull(String raw) {
        try {
            return URLDecoder.decode(raw, "UTF-8");
        } catch (java.io.UnsupportedEncodingException impossible) {
            throw new IllegalStateException(impossible);
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }

    private static Map<String, String> parseFormBody(Map<String, String> headers, byte[] body) {
        String contentType = headers.getOrDefault("content-type", "");
        if (!contentType.contains("application/x-www-form-urlencoded")) {
            return Collections.emptyMap();
        }
        return parseQuery(new String(body, StandardCharsets.UTF_8));
    }

    /** elapsedRealtime advances during suspend and cannot jump when the clock is set. */
    private static final class DeadlineInputStream extends java.io.FilterInputStream {
        private long deadlineAtMs;

        DeadlineInputStream(InputStream wrapped, int budgetMs) {
            super(wrapped);
            this.deadlineAtMs = android.os.SystemClock.elapsedRealtime() + budgetMs;
        }

        void extend(int budgetMs) {
            deadlineAtMs = android.os.SystemClock.elapsedRealtime() + budgetMs;
        }

        private void checkDeadline() throws IOException {
            if (android.os.SystemClock.elapsedRealtime() > deadlineAtMs) {
                throw new IOException("request exceeded its deadline");
            }
        }

        @Override
        public int read() throws IOException {
            checkDeadline();
            return super.read();
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            checkDeadline();
            return super.read(buffer, offset, length);
        }
    }

    private String certificateHint(AdminCertificate certificate) {
        if (certificate == null || !certificate.secure()) {
            return "";
        }
        // The fingerprint in a block of its own: 95 characters with no space to break at.
        return "<p class=\"hint\">"
                + escapeHtml(AdminCertificate.FINGERPRINT_SENTENCE)
                + "</p><p class=\"mono wrap\">" + escapeHtml(certificate.fingerprint) + "</p>";
    }

    private static boolean looksLikePlainHttp(IOException handshakeFailure) {
        // Conscrypt keeps BoringSSL's reason in the cause; on Android 16 the words are "Unable to
        // parse TLS packet header".
        for (Throwable step = handshakeFailure; step != null; step = step.getCause()) {
            String message = String.valueOf(step.getMessage()).toUpperCase(Locale.ROOT);
            if (message.contains("HTTP_REQUEST") || message.contains("HTTP REQUEST")
                    || message.contains("WRONG_VERSION_NUMBER") || message.contains("WRONG VERSION")
                    || message.contains("UNABLE TO PARSE TLS PACKET HEADER")) {
                return true;
            }
        }
        return false;
    }

    /** No WWW-Authenticate, so a browser never offers to send the password in clear. */
    private void answerClosed(Socket socket) throws IOException {
        writeResponse(socket.getOutputStream(), 503, "text/plain; charset=utf-8",
                bytes(AdminCertificate.CLOSED_WITHOUT_TLS_SENTENCE),
                Collections.singletonMap("Retry-After", "30"));
    }

    private void redirectToHttps(Socket socket) throws IOException {
        String location = TlsPresentation.redirectLocation(
                socket.getLocalAddress().getHostAddress(), boundPort);
        writeResponse(socket.getOutputStream(), 301, "text/plain",
                bytes("This panel speaks HTTPS: " + location),
                Collections.singletonMap("Location", location));
    }

    private static String readLine(InputStream input, int maxLength) throws IOException {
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
            if (buffer.size() > maxLength) {
                throw new IOException("request line too long");
            }
        }
        return buffer.size() == 0 ? null : buffer.toString("UTF-8");
    }

    private static final class BodyTooLargeException extends IOException {
        final int declared;

        BodyTooLargeException(String message, int declared) {
            super(message);
            this.declared = declared;
        }
    }

    private static void drain(InputStream input, int length) throws IOException {
        byte[] sink = new byte[8192];
        int left = length;
        while (left > 0) {
            int chunk = input.read(sink, 0, Math.min(sink.length, left));
            if (chunk == -1) {
                return;
            }
            left -= chunk;
        }
    }

    private static byte[] readBody(InputStream input, Map<String, String> headers, int limit)
            throws IOException {
        String lengthHeader = headers.get("content-length");
        if (lengthHeader == null) {
            return new byte[0];
        }
        long declared;
        try {
            declared = Long.parseLong(lengthHeader.trim());
        } catch (NumberFormatException invalid) {
            return new byte[0];
        }
        if (declared <= 0) {
            return new byte[0];
        }
        // Read as a long: a length past an int's range must not read as no body at all, or a kept
        // connection would take the body for the next request.
        if (declared > limit) {
            throw new BodyTooLargeException("the request carries " + declared
                    + " bytes, the limit is " + limit, (int) Math.min(declared, Integer.MAX_VALUE));
        }
        int length = (int) declared;
        byte[] body = new byte[length];
        int read = 0;
        while (read < length) {
            int chunk = input.read(body, read, length - read);
            if (chunk == -1) {
                throw new IOException("unexpected end of body");
            }
            read += chunk;
        }
        return body;
    }

    private static void writeResponse(
            OutputStream output, int status, String contentType, byte[] body) throws IOException {
        writeResponse(output, status, contentType, body, Collections.emptyMap());
    }

    /** Anything left unread would be taken for the next request. */
    private static boolean mayKeepOpen(String method, String[] requestLine,
            Map<String, String> headers, boolean headersWhole, int requests) {
        return (method.equals("GET") || method.equals("POST"))
                && requestLine.length > 2 && requestLine[2].trim().equals("HTTP/1.1")
                && !"close".equalsIgnoreCase(String.valueOf(headers.get("connection")).trim())
                && !headers.containsKey("transfer-encoding")
                && headersWhole && requests + 1 < KEEP_ALIVE_MAX_REQUESTS;
    }

    private static final ThreadLocal<Boolean> headOnly = ThreadLocal.withInitial(() -> false);

    private static final String FRAMED_BY_SELF = "x-muralis-framed-by-self";

    private static void writeResponse(
            OutputStream output, int status, String contentType, byte[] body,
            Map<String, String> extraHeaders) throws IOException {
        StringBuilder header = new StringBuilder();
        header.append("HTTP/1.1 ").append(status).append(' ').append(reasonPhrase(status))
                .append("\r\n");
        header.append("Content-Type: ").append(contentType).append("\r\n");
        header.append("Content-Length: ").append(body.length).append("\r\n");
        // Never inside another site's frame, where a signed-in browser's clicks would pass the
        // same-origin check, and never a type guessed from the bytes. FRAMED_BY_SELF lets this
        // server's own pages frame one.
        boolean ownFrame = extraHeaders.containsKey(FRAMED_BY_SELF);
        header.append(ownFrame ? "X-Frame-Options: SAMEORIGIN\r\nContent-Security-Policy:"
                + " frame-ancestors 'self'\r\n" : "X-Frame-Options: DENY\r\n"
                + "Content-Security-Policy: frame-ancestors 'none'\r\n");
        header.append("X-Content-Type-Options: nosniff\r\n");
        boolean open = keepOpen.get();
        answered.set(true);
        header.append(open ? "Connection: keep-alive\r\nKeep-Alive: timeout="
                + (KEEP_ALIVE_IDLE_MS / 1000) + "\r\n" : "Connection: close\r\n");
        answeredOpen.set(open);
        for (Map.Entry<String, String> entry : extraHeaders.entrySet()) {
            if (!entry.getKey().equals(FRAMED_BY_SELF)) {
                header.append(entry.getKey()).append(": ").append(entry.getValue())
                        .append("\r\n");
            }
        }
        header.append("\r\n");
        // Header and body in one write, so a close cannot race a second one.
        byte[] head = header.toString().getBytes(StandardCharsets.US_ASCII);
        int bodyLength = headOnly.get() ? 0 : body.length;
        byte[] whole = new byte[head.length + bodyLength];
        System.arraycopy(head, 0, whole, 0, head.length);
        System.arraycopy(body, 0, whole, head.length, bodyLength);
        output.write(whole);
        output.flush();
    }

    private static String reasonPhrase(int status) {
        switch (status) {
            case 200:
                return "OK";
            case 301:
                return "Moved Permanently";
            case 400:
                return "Bad Request";
            case 401:
                return "Unauthorized";
            case 403:
                return "Forbidden";
            case 303:
                return "See Other";
            case 404:
                return "Not Found";
            case 405:
                return "Method Not Allowed";
            case 409:
                return "Conflict";
            case 413:
                return "Payload Too Large";
            case 429:
                return "Too Many Requests";
            case 503:
                return "Service Unavailable";
            default:
                return "Error";
        }
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }

    private static final int LINGER_DRAIN_MS = 500;

    /**
     * FIN first, then drain, then close. Several answers are written before the request body is
     * read, and closing a socket with unread data makes the kernel send an RST, which throws away
     * the reply (RFC 1122).
     */
    private static void lingeringClose(Socket socket) {
        try {
            if (socket.isClosed()) {
                return;
            }
            try {
                socket.shutdownOutput();
            } catch (IOException | UnsupportedOperationException noHalfClose) {
                // A TLS socket refuses this; its own close already sent close_notify.
            }
            socket.setSoTimeout(LINGER_DRAIN_MS);
            byte[] scratch = new byte[4096];
            long deadline = android.os.SystemClock.elapsedRealtime() + LINGER_DRAIN_MS;
            InputStream in = socket.getInputStream();
            while (android.os.SystemClock.elapsedRealtime() < deadline) {
                if (in.read(scratch) < 0) {
                    break;
                }
            }
        } catch (IOException | RuntimeException done) {
        }
        closeQuietly(socket);
    }
}
