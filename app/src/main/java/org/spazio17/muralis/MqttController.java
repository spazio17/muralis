/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.eclipse.paho.client.mqttv3.IMqttActionListener;
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken;
import org.eclipse.paho.client.mqttv3.IMqttToken;
import org.eclipse.paho.client.mqttv3.MqttAsyncClient;
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.json.JSONException;
import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/**
 * What is authenticated is the connection, not the single message: the broker's username and
 * password, TLS, and an ACL on this device's topic prefix protect it.
 */
final class MqttController implements MqttCallbackExtended {
    interface CommandListener {
        void onCommand(String id, String command, JSONObject arguments);
    }

    private static final String TAG = "MuralisMqtt";
    private static final Pattern BROKER_HOST = Pattern.compile("[A-Za-z0-9.-]{1,253}");
    private static final Pattern SAFE_COMMAND = Pattern.compile("[A-Za-z0-9._:-]{1,96}");
    /** Mirrors HttpAdminServer.MAX_BODY_BYTES, so neither transport accepts what the other caps. */
    static final int MAX_COMMAND_BYTES = 16_384;
    private static final int MAX_COMMAND_ID_LENGTH = 96;

    /** Missing or non-boolean telemetry resets an MQTT switch to unknown, never confidently off. */
    private static String screensaverBooleanTemplate(String field) {
        return "{% set s = value_json.get('ambient', {}) %}{% if s is mapping %}"
                + "{{ 'ON' if s.get('" + field + "') is sameas true else 'OFF' if s.get('"
                + field + "') is sameas false else 'None' }}{% else %}None{% endif %}";
    }

    private final KioskConfig config;
    private final CommandListener commandListener;
    private final String topicPrefix;
    static final long HEARTBEAT_INTERVAL_MS = 30_000L;
    private static final int HEARTBEAT_EXPIRY_SECONDS = 90;
    private static final long FAREWELL_TIMEOUT_MS = 1_000L;

    private final String deviceManufacturer;
    private final String deviceModel;
    private final String appVersion;
    private final boolean hasLightSensor;
    private final boolean hasBattery;
    /** Paho's callback thread reads it while the main thread replaces it. */
    private volatile MqttAsyncClient client;
    private final Context appContext;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    /**
     * Discovery and the state publish run here, one at a time and in order. The fields below are
     * touched only on this thread.
     */
    private final java.util.concurrent.ScheduledExecutorService discoveryWorker =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(
                    work -> new Thread(work, "MuralisDiscovery"));
    private boolean discoveryReady;
    private boolean discoveryStale;
    private java.util.concurrent.ScheduledFuture<?> retainedWait;
    private final java.util.Map<String, String> announced = new java.util.LinkedHashMap<>();
    /**
     * The broker sends it straight after the acknowledgement, so this runs out only where there is
     * none: a new panel, or a broker that keeps nothing.
     */
    private static final long RETAINED_WAIT_MS = 5_000L;
    private MqttConnectOptions connectOptions;
    private final AtomicInteger connectFailures = new AtomicInteger();

    MqttController(Context context, CommandListener commandListener) {
        config = KioskConfig.load(context);
        this.commandListener = commandListener;
        appContext = context.getApplicationContext();
        topicPrefix = "kiosk/" + config.deviceId + "/";
        deviceManufacturer = android.os.Build.MANUFACTURER;
        deviceModel = android.os.Build.MODEL;
        appVersion = TelemetryCollector.appVersionName(context);
        hasLightSensor = KioskService.hasLightSensor(context);
        hasBattery = KioskService.hasBattery(context);
    }

    private static final Object CLIENT_STORE = new Object();

    static CertificateUpload clientCertificate(Context context) {
        SecretStore secrets = new SecretStore(KioskConfig.storageContext(context));
        return CertificateUpload.restore(secrets.getOrNull(KioskConfig.MQTT_CLIENT_CHAIN),
                secrets.getOrNull(KioskConfig.MQTT_CLIENT_KEY));
    }

    static String keepClientCertificate(Context context, String certificateText, String keyText) {
        CertificateUpload.Result read = CertificateUpload.parseClient(certificateText, keyText);
        if (read.problem != null) {
            return read.problem;
        }
        String chain = read.upload.chainText();
        String key = read.upload.keyText();
        java.security.cert.X509Certificate first = read.upload.chain[0];
        synchronized (CLIENT_STORE) {
            SecretStore secrets = new SecretStore(KioskConfig.storageContext(context));
            secrets.put(KioskConfig.MQTT_CLIENT_CHAIN, chain);
            secrets.put(KioskConfig.MQTT_CLIENT_KEY, key);
            // Read back: SecretStore leaves the old value when it cannot encrypt.
            if (!chain.equals(secrets.getOrNull(KioskConfig.MQTT_CLIENT_CHAIN))
                    || !key.equals(secrets.getOrNull(KioskConfig.MQTT_CLIENT_KEY))) {
                forgetClientCertificate(context);
                return "this panel could not keep the certificate; upload the certificate again";
            }
            KioskConfig.edit(context).mqttClientShown(CertificateUpload.names(first),
                    first.getNotAfter().getTime()).apply();
        }
        return null;
    }

    static void forgetClientCertificate(Context context) {
        synchronized (CLIENT_STORE) {
            SecretStore secrets = new SecretStore(KioskConfig.storageContext(context));
            secrets.clear(KioskConfig.MQTT_CLIENT_CHAIN);
            secrets.clear(KioskConfig.MQTT_CLIENT_KEY);
            KioskConfig.edit(context).mqttClientShown("", 0).apply();
        }
    }

    void start() {
        if (config.mqttHost.isEmpty()) {
            Log.i(TAG, "MQTT is not configured");
            return;
        }
        // Catches an id stored before both settings surfaces refused it.
        String idProblem = KioskCommandDispatcher.validateDeviceId(config.deviceId);
        if (!BROKER_HOST.matcher(config.mqttHost).matches() || idProblem != null) {
            Log.e(TAG, "MQTT broker host or device ID is invalid"
                    + (idProblem != null ? ": " + idProblem : ""));
            return;
        }

        MqttTls.Connection tls = null;
        if (config.mqttTls) {
            try {
                tls = MqttTls.connection(config.mqttHost, config.mqttTlsPin,
                        clientCertificate(appContext));
            } catch (java.security.GeneralSecurityException failed) {
                Log.e(TAG, "MQTT over TLS could not be set up", failed);
                return;
            }
        }
        String uri = (tls == null ? "tcp://" : "ssl://") + config.mqttHost + ":" + config.mqttPort;
        try {
            client = new MqttAsyncClient(uri, config.deviceId, new MemoryPersistence());
            client.setCallback(this);

            MqttConnectOptions options = new MqttConnectOptions();
            options.setMqttVersion(MqttConnectOptions.MQTT_VERSION_3_1_1);
            options.setAutomaticReconnect(true);
            options.setCleanSession(true);
            options.setConnectionTimeout(15);
            options.setKeepAliveInterval(30);
            if (tls != null) {
                // The name is checked by MqttTls's verifier, which also accepts the trusted
                // certificate; Paho calls it only with its own check off.
                options.setSocketFactory(tls.socketFactory);
                options.setHttpsHostnameVerificationEnabled(false);
                options.setSSLHostnameVerifier(tls.hostnameVerifier);
            }
            options.setWill(topicPrefix + "availability",
                    "offline".getBytes(StandardCharsets.UTF_8), 1, true);
            if (!config.mqttUsername.isEmpty()) {
                options.setUserName(config.mqttUsername);
            }
            if (!config.mqttPassword.isEmpty()) {
                options.setPassword(config.mqttPassword.toCharArray());
            }
            connectOptions = options;
            connect(client);
        } catch (MqttException exception) {
            Log.e(TAG, "Unable to start MQTT client", exception);
        }
    }

    /**
     * target and not the field: by the time the failure arrives, stop may have replaced the field.
     */
    private void connect(MqttAsyncClient target) {
        if (target != client) {
            return;
        }
        try {
            target.connect(connectOptions, null, new IMqttActionListener() {
                @Override
                public void onSuccess(IMqttToken token) {
                }

                @Override
                public void onFailure(IMqttToken token, Throwable cause) {
                    if (target != client) {
                        return;
                    }
                    long delay = MqttConnectRetry.delayMs(connectFailures.incrementAndGet());
                    Log.w(TAG, "MQTT connect failed (" + (cause == null ? "no cause" : cause)
                            + "); retrying in " + delay / 1000 + " s");
                    mainHandler.postDelayed(() -> connect(target), delay);
                }
            });
        } catch (MqttException exception) {
            // Paho refuses a connect() on a client that is already connecting or connected; neither
            // needs a retry from here.
            Log.w(TAG, "MQTT connect not started: " + exception.getMessage());
        }
    }

    void stop() {
        discoveryWorker.shutdownNow();
        MqttAsyncClient stopping = client;
        if (stopping == null) {
            return;
        }
        // Null the field first: connectComplete runs on Paho's own thread and would otherwise see a
        // client being torn down.
        client = null;
        mainHandler.removeCallbacksAndMessages(null);
        try {
            if (stopping.isConnected()) {
                // On `stopping`, because publish() reads the field that is now null, and waited on,
                // because the socket is about to close. A DISCONNECT tells the broker not to send
                // the Last Will, so without this "offline" the smart home would show the panel
                // connected forever.
                publishAndWait(stopping, topicPrefix + "availability", "offline");
            }
            // Also when not connected: close() refuses a client caught mid-CONNECT, which would
            // then keep running and fight the next one over the client id. Forcing the disconnect
            // makes close() legal from any state.
            stopping.disconnectForcibly(1_000L, 1_000L);
        } catch (MqttException exception) {
            Log.w(TAG, "Error while disconnecting MQTT client", exception);
        }
        try {
            // The forcing overload also stops the reconnect cycle and releases the client's
            // threads.
            stopping.close(true);
        } catch (MqttException exception) {
            Log.w(TAG, "Error while closing MQTT client", exception);
        }
    }

    /** The executor would keep what the task throws in a future nobody reads. */
    private void onWorker(Runnable task) {
        try {
            discoveryWorker.execute(() -> guarded(task));
        } catch (java.util.concurrent.RejectedExecutionException stopped) {
        }
    }

    private static void guarded(Runnable task) {
        try {
            task.run();
        } catch (RuntimeException failure) {
            Log.e(TAG, "MQTT discovery work failed", failure);
        }
    }

    void publishState(JSONObject state) {
        if (client == null) {
            return;
        }
        onWorker(() -> {
            // Discovery goes before the state, so the state never mentions an entity the smart home
            // does not know.
            guarded(() -> {
                if (!discoveryReady) {
                    return;
                }
                String names = PictureLibrary.get(appContext).playlists().namesKey();
                if (discoveryStale
                        || (names != null && !names.equals(announcedPlaylists))
                        || !sensorsKey(KioskRuntimeState.sensors(),
                                KioskRuntimeState.automations()).equals(announcedSensors)
                        || !camerasKey().equals(announcedCameras)
                        || !integrationsKey(KioskRuntimeState.integrations())
                                .equals(announcedIntegrations)) {
                    runDiscovery();
                }
            });
            publish(topicPrefix + "state", state.toString(), 0, true);
        });
    }

    private volatile String announcedCameras = null;

    private String camerasKey() {
        StringBuilder key = new StringBuilder(
                KioskConfig.chosenAppOf(appContext).isEmpty() ? "no app|" : "app|");
        for (Cameras.Camera camera : KioskConfig.camerasOf(appContext)) {
            key.append(camera.name).append(',');
        }
        key.append('|');
        for (Cameras.Group group : KioskConfig.cameraGroupsOf(appContext)) {
            key.append(group.name).append(',');
        }
        return key.toString();
    }

    private volatile String announcedIntegrations = null;

    private static String integrationsKey(org.json.JSONArray block) {
        StringBuilder key = new StringBuilder();
        for (int index = 0; index < block.length(); index++) {
            JSONObject entry = block.optJSONObject(index);
            if (!announces(entry)) {
                continue;
            }
            JSONObject values = entry.optJSONObject("values");
            java.util.Iterator<String> ids = values == null
                    ? java.util.Collections.emptyIterator() : values.keys();
            while (ids.hasNext()) {
                JSONObject value = values.optJSONObject(ids.next());
                if (value != null) {
                    key.append(value.optString("sensor")).append('=')
                            .append(entry.optString("name")).append('/')
                            .append(value.optString("type")).append('/')
                            .append(value.optString("unit")).append(',');
                }
            }
        }
        return key.toString();
    }

    private static boolean announces(JSONObject entry) {
        if (entry == null || !entry.optBoolean("enabled")) {
            return false;
        }
        String state = entry.optString("state");
        return !"off".equals(state) && !"unknown".equals(state) && !"blocked".equals(state);
    }

    private volatile String announcedPlaylists = null;

    private volatile String announcedSensors = null;

    /**
     * Given the very block and rules a payload was built from, so the key describes that payload
     * and not a newer reading.
     */
    private static String sensorsKey(org.json.JSONObject sensorBlock, org.json.JSONArray rules) {
        StringBuilder key = new StringBuilder();
        for (Sensors.Def def : Sensors.ALL) {
            org.json.JSONObject one = sensorBlock.optJSONObject(def.id);
            if (one != null && one.optBoolean("active")) {
                key.append(def.id).append(',');
            }
        }
        org.json.JSONObject cameraState = sensorBlock.optJSONObject(Sensors.CAMERA.id);
        org.json.JSONObject cameraAttributes = cameraState == null ? null
                : cameraState.optJSONObject("attributes");
        if (cameraAttributes != null && cameraAttributes.optBoolean("pictures")) {
            key.append("pictures,");
        }
        for (int index = 0; index < rules.length(); index++) {
            JSONObject rule = rules.optJSONObject(index);
            if (rule != null) {
                key.append(rule.optString("id", "")).append('=')
                        .append(rule.optString("name", "")).append(',');
            }
        }
        return key.toString();
    }

    void publishTagRead(String tagId) {
        try {
            JSONObject payload = new JSONObject();
            payload.put("tag_id", tagId);
            publish(topicPrefix + "tag", payload.toString(), 1, false);
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    void publishPicture(byte[] jpeg) {
        MqttAsyncClient activeClient = client;
        if (activeClient == null || !activeClient.isConnected() || jpeg == null) {
            return;
        }
        try {
            activeClient.publish(topicPrefix + "camera", jpeg, 0, true);
        } catch (MqttException exception) {
            Log.w(TAG, "MQTT picture publish failed", exception);
        }
    }

    void clearPicture() {
        MqttAsyncClient activeClient = client;
        if (activeClient == null || !activeClient.isConnected()) {
            return;
        }
        try {
            activeClient.publish(topicPrefix + "camera", new byte[0], 0, true);
        } catch (MqttException exception) {
            Log.w(TAG, "MQTT picture clear failed", exception);
        }
    }

    void publishScreenshot(byte[] jpeg) {
        MqttAsyncClient activeClient = client;
        if (activeClient == null || !activeClient.isConnected() || jpeg == null) {
            return;
        }
        try {
            activeClient.publish(topicPrefix + "screenshot", jpeg, 0, true);
        } catch (MqttException exception) {
            Log.w(TAG, "MQTT screenshot publish failed", exception);
        }
    }

    void publishCommandResult(String id, String status, String detail) {
        JSONObject result = new JSONObject();
        try {
            result.put("id", id);
            result.put("status", status);
            result.put("detail", detail);
            result.put("timestamp_ms", System.currentTimeMillis());
            publish(topicPrefix + "command/result", result.toString(), 1, false);
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    @Override
    public void connectComplete(boolean reconnect, String serverUri) {
        int failedAttempts = connectFailures.getAndSet(0);
        MqttTls.waiting = null;
        Log.i(TAG, reconnect ? "MQTT reconnected"
                : failedAttempts > 0 ? "MQTT connected after " + failedAttempts + " failed attempt(s)"
                : "MQTT connected");
        if (reconnect || failedAttempts > 0) {
            // The retained snapshot on the broker is as old as the outage was long, and the next
            // tick can be a minute away.
            KioskService.publishTelemetrySoon(appContext);
        }
        // Copied to a local: this runs on Paho's thread while stop() can null the field from the
        // main thread.
        MqttAsyncClient active = client;
        if (active == null) {
            return;
        }
        try {
            publish(topicPrefix + "availability", "online", 1, true);
            active.subscribe(topicPrefix + "command", 1);
            active.subscribe("homeassistant/status", 0);
            readRetainedDiscovery(active);
        } catch (MqttException exception) {
            Log.e(TAG, "Unable to initialize MQTT session", exception);
        }
    }

    @Override
    public void connectionLost(Throwable cause) {
        Log.w(TAG, "MQTT connection lost; automatic reconnect is enabled", cause);
    }

    @Override
    public void messageArrived(String topic, MqttMessage message) {
        if (topic.equals("homeassistant/status")) {
            String status = new String(message.getPayload(), StandardCharsets.UTF_8);
            if (status.equals("online")) {
                requestDiscovery();
            }
            return;
        }
        if (topic.equals(discoveryTopic())) {
            // The broker's copy of this panel's payload, asked for on connect. Only the retained
            // replay counts: our own publishes echo back live until the unsubscribe lands.
            if (message.isRetained()) {
                String payload = new String(message.getPayload(), StandardCharsets.UTF_8);
                stopReadingRetained();
                onWorker(() -> retainedArrived(payload));
            }
            return;
        }
        if (!topic.equals(topicPrefix + "command")) {
            return;
        }
        // A retained command is redelivered on every reconnect, so it would run again after every
        // network blip and reboot.
        if (message.isRetained()) {
            Log.w(TAG, "Rejected retained MQTT command");
            publishCommandResult("", "rejected",
                    "retained commands are refused; publish without the retain flag");
            // Cleared, or the refusal repeats on every reconnect.
            publish(topicPrefix + "command", "", 0, true);
            return;
        }
        if (message.getPayload().length > MAX_COMMAND_BYTES) {
            Log.w(TAG, "Rejected oversized MQTT command payload ("
                    + message.getPayload().length + " bytes)");
            publishCommandResult("", "rejected",
                    "payload exceeds " + MAX_COMMAND_BYTES + " bytes");
            return;
        }
        String payload = new String(message.getPayload(), StandardCharsets.UTF_8).trim();
        if (payload.isEmpty()) {
            // Must stay silent: an empty retained message is how a retained command is cleared,
            // also just above. A reply would make that trigger its own rejection.
            return;
        }
        String id = "";
        String command;
        JSONObject arguments = new JSONObject();
        if (payload.startsWith("{")) {
            try {
                JSONObject envelope = new JSONObject(payload);
                command = envelope.optString("command", "");
                // The id is echoed and logged, so it is bounded and stripped of control characters
                // before any use: a newline would forge a log line.
                id = sanitizeCommandId(envelope.optString("id", ""));
                JSONObject args = envelope.optJSONObject("args");
                if (args != null) {
                    arguments = args;
                }
            } catch (JSONException malformed) {
                // Not the exception itself: its message quotes the whole payload, which can carry
                // an address with a token.
                Log.w(TAG, "Rejected malformed MQTT command: not valid JSON");
                publishCommandResult("", "rejected", "malformed JSON payload");
                return;
            }
        } else {
            command = payload;
        }
        if (!SAFE_COMMAND.matcher(command).matches()) {
            Log.w(TAG, "Rejected MQTT command with an unusable name");
            // The offending name is not echoed back: it is text from outside, and dashboards read
            // this result.
            publishCommandResult(id, "rejected",
                    "command name must match [A-Za-z0-9._:-] and be 1 to 96 characters");
            return;
        }
        commandListener.onCommand(id, command, arguments);
    }

    @Override
    public void deliveryComplete(IMqttDeliveryToken token) {
    }

    private void publishAndWait(MqttAsyncClient target, String topic, String payload) {
        try {
            target.publish(topic, payload.getBytes(StandardCharsets.UTF_8), 1, true)
                    .waitForCompletion(FAREWELL_TIMEOUT_MS);
        } catch (MqttException exception) {
            Log.w(TAG, "Could not publish the offline notice before disconnecting", exception);
        }
    }

    private static String sanitizeCommandId(String id) {
        StringBuilder clean = new StringBuilder(Math.min(id.length(), MAX_COMMAND_ID_LENGTH));
        for (int i = 0; i < id.length() && clean.length() < MAX_COMMAND_ID_LENGTH; i++) {
            char c = id.charAt(i);
            if (!Character.isISOControl(c)) {
                clean.append(c);
            }
        }
        return clean.toString();
    }

    String publishProblem() {
        if (config.mqttHost.isEmpty()) {
            return "MQTT is not configured";
        }
        MqttAsyncClient activeClient = client;
        if (activeClient == null || !activeClient.isConnected()) {
            return "MQTT is not connected";
        }
        return null;
    }

    boolean publishAlert(String topic, String payload) {
        return publish(topic, payload, 1, false);
    }

    private boolean publish(String topic, String payload, int qos, boolean retained) {
        MqttAsyncClient activeClient = client;
        if (activeClient == null || !activeClient.isConnected()) {
            return false;
        }
        try {
            activeClient.publish(topic, payload.getBytes(StandardCharsets.UTF_8), qos, retained);
            return true;
        } catch (MqttException exception) {
            Log.w(TAG, "MQTT publish failed", exception);
            return false;
        }
    }

    private String discoveryTopic() {
        return "homeassistant/device/" + config.deviceId + "/config";
    }

    /**
     * The broker's copy is what the smart home was told. It covers a panel updated from an older
     * version and a publish that never arrived.
     */
    private void readRetainedDiscovery(MqttAsyncClient active) throws MqttException {
        onWorker(() -> {
            discoveryReady = false;
            if (retainedWait != null) {
                retainedWait.cancel(false);
                retainedWait = null;
            }
        });
        active.subscribe(discoveryTopic(), 1, null, new IMqttActionListener() {
            @Override
            public void onSuccess(IMqttToken token) {
                onWorker(() -> {
                    if (discoveryReady) {
                        return;
                    }
                    retainedWait = discoveryWorker.schedule(() -> guarded(() -> {
                        if (!discoveryReady) {
                            stopReadingRetained();
                            finishReadingRetained();
                        }
                    }), RETAINED_WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
                });
            }

            @Override
            public void onFailure(IMqttToken token, Throwable failure) {
                // A broker whose access list refuses this panel reading its own topic.
                Log.w(TAG, "Could not read back this panel's discovery from the broker", failure);
                onWorker(() -> {
                    if (!discoveryReady) {
                        finishReadingRetained();
                    }
                });
            }
        });
    }

    private void stopReadingRetained() {
        MqttAsyncClient active = client;
        if (active == null) {
            return;
        }
        try {
            active.unsubscribe(discoveryTopic());
        } catch (MqttException exception) {
            Log.w(TAG, "Could not stop reading the panel's own discovery topic", exception);
        }
    }

    /**
     * Worker thread only. The broker's platform wins over the one in memory: a publish handed to
     * the client can still have been lost.
     */
    private void retainedArrived(String payload) {
        if (discoveryReady) {
            Log.w(TAG, "This panel's discovery came back from the broker after the wait; "
                    + "anything only it recorded will not be removed");
            return;
        }
        try {
            JSONObject components = payload.isEmpty() ? null
                    : new JSONObject(payload).optJSONObject("cmps");
            if (components != null) {
                // An entry holding only its platform is an older removal, done long since.
                announced.putAll(announcedIn(components));
            }
        } catch (JSONException unreadable) {
            Log.w(TAG, "The broker's copy of this panel's discovery could not be read", unreadable);
        }
        finishReadingRetained();
    }

    /** Worker thread only. */
    private void finishReadingRetained() {
        if (retainedWait != null) {
            retainedWait.cancel(false);
            retainedWait = null;
        }
        discoveryReady = true;
        runDiscovery();
    }

    private void requestDiscovery() {
        onWorker(() -> {
            if (discoveryReady) {
                runDiscovery();
            }
        });
    }

    /** Worker thread only. */
    private void runDiscovery() {
        try {
            org.json.JSONObject sensorBlock = KioskRuntimeState.sensors();
            org.json.JSONArray rules = KioskRuntimeState.automations();
            org.json.JSONArray integrationBlock = KioskRuntimeState.integrations();
            JSONObject discovery = new JSONObject();
            JSONObject device = new JSONObject();
            device.put("ids", new JSONArray().put(config.deviceId));
            device.put("name", "Muralis " + config.deviceId);
            device.put("mf", deviceManufacturer);
            device.put("mdl", deviceModel);
            device.put("sw", "Muralis " + appVersion);
            discovery.put("dev", device);

            JSONObject origin = new JSONObject();
            origin.put("name", "Muralis");
            origin.put("sw", appVersion);
            discovery.put("o", origin);
            discovery.put("state_topic", topicPrefix + "state");
            discovery.put("availability_topic", topicPrefix + "availability");
            discovery.put("qos", 0);

            JSONObject components = new JSONObject();
            // `round` alone yields a float in Jinja, hence the int.
            if (hasBattery) {
                add(components, sensor(
                        "Battery level", "battery", "%", "measurement",
                        "{{ value_json.battery.percent | round | int }}"));
                add(components, sensor(
                        "Battery temperature", "temperature", "°C", "measurement",
                        "{{ value_json.battery.temperature_c | round(1) }}"));
            }
            add(components, sensor(
                    "Available memory", "data_size", "MiB", "measurement",
                    "{{ (value_json.memory.available_bytes / 1048576) | round(1) }}"));
            add(components, sensor(
                    "Available storage", "data_size", "MiB", "measurement",
                    "{{ (value_json.storage.available_bytes / 1048576) | round(1) }}"));
            boolean thermalSupported =
                    android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q;
            if (thermalSupported) {
                add(components, sensor(
                        "Thermal status", null, null, null,
                        "{{ value_json.thermal_status }}"));
            }
            // No live "Network state" entity: publishing "my network is down" needs the network.
            if (hasBattery) {
                add(components, sensor(
                        "Battery state", null, null, null,
                        "{{ value_json.battery.charge_state or 'unknown' }}"));
            }
            JSONObject powerSource = sensor(
                    "Power source", "enum", null, null,
                    "{{ value_json.power.source }}");
            powerSource.put("options",
                    new JSONArray().put("battery").put("wireless").put("mains"));
            add(components, powerSource);
            JSONObject appVersionSensor = sensor(
                    "App version", null, null, null,
                    "{{ value_json.app_version }}");
            appVersionSensor.put("entity_category", "diagnostic");
            add(components, appVersionSensor);
            add(components, sensor("Dashboard app", null, null, null,
                    "{{ value_json.app_lock.app if value_json.app_lock is defined"
                            + " else '' }}"));

            add(components, number(
                    "Brightness", 0, 100, "%",
                    "{\"command\":\"display.brightness\",\"args\":{\"percent\":{{ value }}}}",
                    "{{ value_json.display.brightness_percent }}"));

            if (hasLightSensor) {
                add(components, toggle(
                        "Automatic brightness",
                        "{\"command\":\"display.auto_brightness\",\"args\":{\"enabled\":true}}",
                        "{\"command\":\"display.auto_brightness\",\"args\":{\"enabled\":false}}",
                        "{{ 'ON' if value_json.config.auto_brightness else 'OFF' }}"));
            }


            java.util.List<String[]> orientations = new java.util.ArrayList<>();
            for (String[] choice : KioskCommandDispatcher.ORIENTATION_WORDS) {
                if (!KioskConfig.ORIENTATION_AUTO.equals(choice[0])
                        || KioskService.hasAccelerometer(appContext)) {
                    orientations.add(choice);
                }
            }
            add(components, wordSelect(
                    "Orientation",
                    "display.orientation",
                    orientations.toArray(new String[0][]),
                    "value_json.config.orientation"));
            String[][] displayOffWords = KioskService.isDeviceOwner(appContext)
                    ? KioskCommandDispatcher.DISPLAY_OFF_WORDS
                    : new String[][] {{DisplayOffPolicy.FILM, KioskCommandDispatcher.wordOf(
                            KioskCommandDispatcher.DISPLAY_OFF_WORDS, DisplayOffPolicy.FILM)}};
            add(components, wordSelect(
                    "Display off method",
                    "display.off_method",
                    displayOffWords,
                    "value_json.config.display_off_method"));
            // The template schema, so its commands are the panel's own light.on and light.off. The
            // MQTT light's brightness is 0 to 255, the panel's 1 to 100.
            add(components, statusLight());
            JSONObject popup = new JSONObject();
            popup.put("p", "notify");
            popup.put("name", "Pop-up");
            popup.put("command_topic", topicPrefix + "command");
            popup.put("command_template",
                    "{\"command\":\"panel.notify\",\"args\":{\"value\":{{ value | tojson }}}}");
            add(components, popup);
            add(components, wordSelect(
                    "Ambient mode",
                    "ambient.mode",
                    KioskCommandDispatcher.AMBIENT_MODE_WORDS,
                    "value_json.ambient.mode"));
            org.json.JSONArray playlistNames = new org.json.JSONArray();
            playlistNames.put(PLAYLIST_NONE);
            PlaylistDocument playlists = PictureLibrary.get(appContext).playlists().load();
            for (PlaylistDocument.Playlist playlist : playlists.all()) {
                playlistNames.put(playlist.name);
            }
            announcedPlaylists = PicturePlaylists.namesOf(playlists);
            add(components, select(
                    "Ambient album",
                    "ambient.album",
                    playlistNames,
                    "{{ value_json.ambient.album if value_json.ambient is mapping "
                            + "and value_json.ambient.album else '" + PLAYLIST_NONE + "' }}"));
            add(components, toggle(
                    "Ambient",
                    "{\"command\":\"ambient.start\"}",
                    "{\"command\":\"ambient.stop\"}",
                    screensaverBooleanTemplate("active")));
            add(components, number(
                    "Ambient start after",
                    "ambient.start_after_seconds",
                    0, ScreensaverPolicy.MAX_SECONDS, "s",
                    "{{ value_json.ambient.start_after_seconds }}"));
            add(components, number(
                    "Ambient display off after",
                    "ambient.off_seconds",
                    0, ScreensaverPolicy.MAX_SECONDS, "s",
                    "{{ value_json.ambient.off_seconds }}"));
            add(components, number(
                    "Ambient picture duration",
                    "ambient.picture_seconds",
                    1, ScreensaverPolicy.MAX_SECONDS, "s",
                    "{{ value_json.ambient.picture_seconds }}"));
            add(components, number(
                    "Ambient dim brightness",
                    "ambient.dim_percent",
                    1, 100, "%",
                    "{{ value_json.ambient.dim_percent }}"));
            add(components, wordSelect(
                    "Ambient transition",
                    "ambient.transition",
                    KioskCommandDispatcher.AMBIENT_TRANSITION_WORDS,
                    "value_json.ambient.transition"));
            add(components, wordSelect(
                    "Ambient picture fit",
                    "ambient.picture_fit",
                    KioskCommandDispatcher.AMBIENT_FIT_WORDS,
                    "value_json.ambient.picture_fit"));
            add(components, wordSelect(
                    "Ambient credit corner",
                    "ambient.credit_corner",
                    KioskCommandDispatcher.AMBIENT_CORNER_WORDS,
                    "value_json.ambient.credit_corner"));
            add(components, wordSelect(
                    "Ambient on wake",
                    "ambient.on_wake",
                    KioskCommandDispatcher.AMBIENT_ON_WAKE_WORDS,
                    "value_json.ambient.on_wake"));
            add(components, toggle(
                    "Ambient shuffle",
                    "{\"command\":\"ambient.shuffle\",\"args\":{\"enabled\":true}}",
                    "{\"command\":\"ambient.shuffle\",\"args\":{\"enabled\":false}}",
                    screensaverBooleanTemplate("shuffle")));
            add(components, toggle(
                    "Ambient one picture per start",
                    "{\"command\":\"ambient.one_per_start\",\"args\":{\"enabled\":true}}",
                    "{\"command\":\"ambient.one_per_start\",\"args\":{\"enabled\":false}}",
                    screensaverBooleanTemplate("one_per_start")));
            add(components, toggle(
                    "Ambient credit line",
                    "{\"command\":\"ambient.credit\",\"args\":{\"enabled\":true}}",
                    "{\"command\":\"ambient.credit\",\"args\":{\"enabled\":false}}",
                    screensaverBooleanTemplate("credit")));
            add(components, valueText(
                    "Ambient web page",
                    "ambient.url",
                    "{{ value_json.ambient.url }}"));
            add(components, sensor(
                    "Ambient picture", null, null, null,
                    "{{ value_json.ambient.picture.title | default('', true) }}"));
            for (Sensors.Def def : Sensors.ALL) {
                if (def.kind == Sensors.Kind.PANEL) {
                    continue;
                }
                org.json.JSONObject one = sensorBlock.optJSONObject(def.id);
                if (one == null || !one.optBoolean("active")) {
                    continue;
                }
                JSONObject entity = new JSONObject();
                entity.put("p", def.platform);
                entity.put("name", def.name);
                if (def.deviceClass != null && !"enum".equals(def.deviceClass)) {
                    entity.put("device_class", def.deviceClass);
                }
                if (def.unit != null) {
                    entity.put("unit_of_measurement", def.unit);
                }
                if (def.stateClass != null) {
                    entity.put("state_class", def.stateClass);
                }
                if (Sensors.BINARY.equals(def.platform)) {
                    entity.put("payload_on", "ON");
                    entity.put("payload_off", "OFF");
                    entity.put("value_template", "{{ 'ON' if value_json.sensors." + def.id
                            + ".value else 'OFF' }}");
                } else {
                    entity.put("value_template", "{{ value_json.sensors." + def.id + ".value }}");
                }
                if (def == Sensors.AUDIO || def == Sensors.BLUETOOTH || def == Sensors.NFC
                        || def == Sensors.CAMERA) {
                    entity.put("json_attributes_topic", topicPrefix + "state");
                    entity.put("json_attributes_template",
                            "{{ value_json.sensors." + def.id + ".attributes | tojson }}");
                }
                add(components, entity);
            }
            for (int index = 0; index < integrationBlock.length(); index++) {
                JSONObject entry = integrationBlock.optJSONObject(index);
                if (!announces(entry)) {
                    continue;
                }
                JSONObject values = entry.optJSONObject("values");
                if (values == null) {
                    continue;
                }
                boolean several = values.length() > 1;
                java.util.Iterator<String> ids = values.keys();
                while (ids.hasNext()) {
                    JSONObject value = values.optJSONObject(ids.next());
                    if (value == null) {
                        continue;
                    }
                    String sensorId = value.optString("sensor");
                    String reading = "value_json.integration_values." + sensorId;
                    JSONObject entity = new JSONObject();
                    entity.put("name", entry.optString("name")
                            + (several ? " " + value.optString("name") : ""));
                    if ("flag".equals(value.optString("type"))) {
                        entity.put("p", "binary_sensor");
                        entity.put("payload_on", "ON");
                        entity.put("payload_off", "OFF");
                        // None, not OFF, while the service does not answer: unknown, never "all
                        // up".
                        entity.put("value_template", "{{ 'ON' if " + reading + " == true else ("
                                + "'OFF' if " + reading + " == false else 'None') }}");
                    } else if ("time".equals(value.optString("type"))) {
                        entity.put("p", "sensor");
                        entity.put("device_class", "timestamp");
                        entity.put("value_template", "{{ (" + reading + " / 1000) | int"
                                + " | timestamp_local if " + reading + " is not none else 'None' }}");
                    } else {
                        entity.put("p", "sensor");
                        entity.put("value_template", "{{ " + reading + " }}");
                        String unit = value.optString("unit");
                        if ("number".equals(value.optString("type")) && !unit.isEmpty()) {
                            entity.put("unit_of_measurement", unit);
                            entity.put("state_class", "measurement");
                        }
                    }
                    // The instance's name may change, and the entity must stay the same.
                    components.put(sensorId, entity);
                }
            }
            org.json.JSONObject cameraState = sensorBlock.optJSONObject(Sensors.CAMERA.id);
            boolean cameraOn = cameraState != null && cameraState.optBoolean("active");
            org.json.JSONObject cameraAttributes = cameraState == null ? null
                    : cameraState.optJSONObject("attributes");
            // A photo of the room is retained on the broker, and the privacy policy promises this
            // switch.
            boolean pictures = cameraOn && cameraAttributes != null
                    && cameraAttributes.optBoolean("pictures");
            if (cameraOn) {
                add(components, toggle(
                        "Camera motion detection",
                        "{\"command\":\"camera.motion\",\"args\":{\"enabled\":true}}",
                        "{\"command\":\"camera.motion\",\"args\":{\"enabled\":false}}",
                        "{{ 'ON' if value_json.sensors." + Sensors.CAMERA.id
                                + ".attributes.detecting else 'OFF' }}"));
            }
            if (pictures) {
                add(components, button("Camera snapshot", "camera.snapshot"));
                JSONObject picture = new JSONObject();
                picture.put("p", "camera");
                picture.put("name", "Camera picture");
                picture.put("topic", topicPrefix + "camera");
                add(components, picture);
            } else if (!cameraOn) {
                clearPicture();
            }
            add(components, button("Take a screenshot", "panel.screenshot"));
            java.util.List<String> shown = new java.util.ArrayList<>();
            for (Cameras.Camera camera : KioskConfig.camerasOf(appContext)) {
                shown.add(camera.name);
            }
            for (Cameras.Group group : KioskConfig.cameraGroupsOf(appContext)) {
                shown.add(group.name);
            }
            java.util.List<String[]> dashboardWords = new java.util.ArrayList<>();
            for (String[] choice : KioskCommandDispatcher.DASHBOARD_WORDS) {
                if ((!KioskCommandDispatcher.DASHBOARD_APP.equals(choice[0])
                                || !KioskConfig.chosenAppOf(appContext).isEmpty())
                        && (!KioskCommandDispatcher.DASHBOARD_CAMERAS.equals(choice[0])
                                || !shown.isEmpty())) {
                    dashboardWords.add(choice);
                }
            }
            add(components, wordSelect("Dashboard", "dashboard.show",
                    dashboardWords.toArray(new String[0][]), "value_json.config.dashboard_shows"));
            if (!shown.isEmpty()) {
                org.json.JSONArray cameraNames = new org.json.JSONArray();
                for (String cameraName : shown) {
                    cameraNames.put(cameraName);
                }
                add(components, select("Dashboard cameras", "dashboard.cameras", cameraNames,
                        "{{ value_json.config.dashboard_cameras }}"));
            }
            for (String cameraName : shown) {
                String name = "Show " + cameraName;
                JSONObject show = button(name, new JSONObject().put("command", "camera.show")
                        .put("args", new JSONObject().put("value", cameraName)).toString());
                String key = KioskCommandDispatcher.entityKey(name);
                // "Door 1" and "Door-1" squeeze to one key: the second keeps its own button.
                for (int n = 2; components.has(key); n++) {
                    key = key.replaceAll("_\\d+$", "") + "_" + n;
                }
                components.put(key, show);
            }
            JSONObject screen = new JSONObject();
            screen.put("p", "image");
            screen.put("name", "Screenshot");
            screen.put("image_topic", topicPrefix + "screenshot");
            screen.put("content_type", "image/jpeg");
            add(components, screen);
            for (int index = 0; index < rules.length(); index++) {
                JSONObject rule = rules.optJSONObject(index);
                if (rule == null) {
                    continue;
                }
                String id = rule.optString("id", "");
                JSONObject ruleSwitch = toggle(
                        rule.optString("name", id),
                        "{\"command\":\"automation.enabled\",\"args\":{\"enabled\":true,\"value\":\""
                                + id + "\"}}",
                        "{\"command\":\"automation.enabled\",\"args\":{\"enabled\":false,\"value\":\""
                                + id + "\"}}",
                        "{{ 'ON' if (value_json.automations | selectattr('id', 'eq', '" + id
                                + "') | map(attribute='enabled') | first) else 'OFF' }}");
                // Keyed by the id: two rules may share a name, and a rename must keep the entity.
                components.put("automation_" + id, ruleSwitch);
            }
            announcedSensors = sensorsKey(sensorBlock, rules);
            announcedIntegrations = integrationsKey(integrationBlock);
            announcedCameras = camerasKey();
            add(components, toggle(
                    "Web admin",
                    "{\"command\":\"webadmin.enabled\",\"args\":{\"enabled\":true}}",
                    "{\"command\":\"webadmin.enabled\",\"args\":{\"enabled\":false}}",
                    "{{ 'ON' if value_json.config.web_admin_enabled else 'OFF' }}"));
            // Two different fields on purpose: the stored dashboard and the page on the glass. An
            // entity whose state cannot be read snaps back on every edit.
            add(components, text(
                    "Dashboard URL",
                    "dashboard.url",
                    "{{ value_json.config.dashboard_url }}"));
            add(components, text(
                    "Open once",
                    "dashboard.open_once",
                    "{{ value_json.runtime.last_page_url }}"));
            add(components, button("Open dashboard", "dashboard.open"));
            add(components, button("Reload dashboard", "dashboard.reload"));
            add(components, button("Restart app", "app.restart"));
            add(components, button("Display on", "display.wake"));
            add(components, button("Display off", "display.visual_off"));
            boolean deviceOwner = KioskService.isDeviceOwner(appContext);
            if (deviceOwner) {
                add(components, button("Reboot", "system.reboot"));
            }
            for (java.util.Iterator<String> keys = components.keys(); keys.hasNext(); ) {
                String key = keys.next();
                components.getJSONObject(key).put("unique_id", config.deviceId + "_" + key);
            }
            discovery.put("cmps", components);

            publishMqttStateEntity(device, origin);
            publishTagDiscovery(device);

            String topic = discoveryTopic();

            // The smart home acts on an empty config only for a component it has discovered since
            // it started. A key whose platform changed gets the old platform's empty config, since
            // both cannot stand under one key.
            java.util.Map<String, String> now = announcedIn(components);
            DiscoveryWithdrawals.Plan plan = DiscoveryWithdrawals.plan(announced, now);
            boolean handedOver = plan.stubs.isEmpty()
                    || publish(topic, withStubs(discovery, plan.stubs), 1, true);
            // Not without the removals: the plain payload would replace the broker's record of what
            // was announced.
            handedOver = handedOver && publish(topic, discovery.toString(), 1, true);
            discoveryStale = !handedOver;
            if (handedOver) {
                for (String key : plan.removed.keySet()) {
                    Log.i(TAG, "Removed from MQTT discovery: " + key);
                }
                announced.clear();
                announced.putAll(now);
            }
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static String withStubs(JSONObject discovery, java.util.Map<String, String> stubs)
            throws JSONException {
        JSONObject copy = new JSONObject();
        for (java.util.Iterator<String> keys = discovery.keys(); keys.hasNext(); ) {
            String key = keys.next();
            copy.put(key, discovery.get(key));
        }
        JSONObject components = new JSONObject();
        JSONObject announcedComponents = discovery.getJSONObject("cmps");
        for (java.util.Iterator<String> keys = announcedComponents.keys(); keys.hasNext(); ) {
            String key = keys.next();
            components.put(key, announcedComponents.get(key));
        }
        for (java.util.Map.Entry<String, String> entry : stubs.entrySet()) {
            components.put(entry.getKey(), new JSONObject().put("p", entry.getValue()));
        }
        copy.put("cmps", components);
        return copy.toString();
    }

    private static java.util.Map<String, String> announcedIn(JSONObject components) {
        java.util.Map<String, String> platforms = new java.util.LinkedHashMap<>();
        for (java.util.Iterator<String> keys = components.keys(); keys.hasNext(); ) {
            String key = keys.next();
            JSONObject component = components.optJSONObject(key);
            String platform = component == null ? "" : component.optString("p", "");
            if (!platform.isEmpty() && component.length() > 1) {
                platforms.put(key, platform);
            }
        }
        return platforms;
    }

    /**
     * Tags are discovered on their own topic, one per panel, not as a component of the device
     * document.
     */
    private void publishTagDiscovery(JSONObject device) throws JSONException {
        JSONObject tag = new JSONObject();
        tag.put("topic", topicPrefix + "tag");
        tag.put("value_template", "{{ value_json.tag_id }}");
        tag.put("device", device);
        publish("homeassistant/tag/" + config.deviceId + "/config", tag.toString(), 1, true);
    }

    /**
     * A discovery message of its own: a component of the device's bundle inherits its
     * availability_topic and would turn unavailable the moment the Last Will fires. The Last Will
     * covers only a session the broker had and lost, so the entity also expires after missed
     * heartbeats.
     */
    private void publishMqttStateEntity(JSONObject device, JSONObject origin) throws JSONException {
        JSONObject state = new JSONObject();
        state.put("name", "MQTT state");
        state.put("unique_id", config.deviceId + "_mqtt_state");
        state.put("state_topic", topicPrefix + "availability");
        state.put("device_class", "connectivity");
        state.put("payload_on", "online");
        state.put("payload_off", "offline");
        state.put("entity_category", "diagnostic");
        state.put("expire_after", HEARTBEAT_EXPIRY_SECONDS);
        state.put("dev", device);
        state.put("o", origin);
        state.put("qos", 0);
        publish("homeassistant/binary_sensor/" + config.deviceId + "_mqtt_state/config",
                state.toString(), 1, true);

    }

    void heartbeat() {
        MqttAsyncClient active = client;
        if (active == null || !active.isConnected()) {
            return;
        }
        publish(topicPrefix + "availability", "online", 1, true);
    }

    private JSONObject sensor(
            String name,
            String deviceClass,
            String unit,
            String stateClass,
            String valueTemplate) throws JSONException {
        JSONObject sensor = new JSONObject();
        sensor.put("p", "sensor");
        sensor.put("name", name);
        sensor.put("value_template", valueTemplate);
        if (deviceClass != null) {
            sensor.put("device_class", deviceClass);
        }
        if (unit != null) {
            sensor.put("unit_of_measurement", unit);
        }
        if (stateClass != null) {
            sensor.put("state_class", stateClass);
        }
        return sensor;
    }

    private JSONObject number(
            String name,
            int min,
            int max,
            String unit,
            String commandTemplate,
            String valueTemplate) throws JSONException {
        JSONObject number = new JSONObject();
        number.put("p", "number");
        number.put("name", name);
        number.put("command_topic", topicPrefix + "command");
        number.put("command_template", commandTemplate);
        number.put("value_template", valueTemplate);
        number.put("min", min);
        number.put("max", max);
        number.put("step", 1);
        number.put("unit_of_measurement", unit);
        number.put("mode", "slider");
        return number;
    }

    private JSONObject statusLight() throws JSONException {
        JSONObject light = new JSONObject();
        light.put("p", "light");
        light.put("name", "Status light");
        light.put("schema", "template");
        light.put("command_topic", topicPrefix + "command");
        light.put("command_on_template", "{\"command\":\"light.on\",\"args\":{\"value\":\""
                + "{% if red is defined %}{{ red }},{{ green }},{{ blue }}{% endif %}\","
                + "\"percent\":{% if brightness is defined %}"
                + "{{ [(brightness * 100 / 255) | round(0, 'ceil') | int, 1] | max }}"
                + "{% else %}-1{% endif %}}}");
        light.put("command_off_template", "{\"command\":\"light.off\"}");
        light.put("state_template",
                "{{ 'on' if value_json.light is defined and value_json.light.on else 'off' }}");
        light.put("brightness_template",
                "{{ (value_json.light.brightness * 2.55) | round | int }}");
        light.put("red_template", "{{ value_json.light.color.split(',')[0] | int }}");
        light.put("green_template", "{{ value_json.light.color.split(',')[1] | int }}");
        light.put("blue_template", "{{ value_json.light.color.split(',')[2] | int }}");
        return light;
    }

    /**
     * state_on and state_off must be stated: the payloads sent are command envelopes and would
     * never match the state the panel reports back.
     */
    private JSONObject toggle(
            String name,
            String payloadOn,
            String payloadOff,
            String valueTemplate) throws JSONException {
        JSONObject toggle = new JSONObject();
        toggle.put("p", "switch");
        toggle.put("name", name);
        toggle.put("command_topic", topicPrefix + "command");
        toggle.put("payload_on", payloadOn);
        toggle.put("payload_off", payloadOff);
        toggle.put("value_template", valueTemplate);
        toggle.put("state_on", "ON");
        toggle.put("state_off", "OFF");
        return toggle;
    }

    private JSONObject number(String name, String command, int min, int max, String unit,
            String valueTemplate) throws JSONException {
        JSONObject box = new JSONObject();
        box.put("p", "number");
        box.put("name", name);
        box.put("command_topic", topicPrefix + "command");
        box.put("command_template",
                "{\"command\":\"" + command + "\",\"args\":{\"value\":\"{{ value | int }}\"}}");
        box.put("min", min);
        box.put("max", max);
        box.put("step", 1);
        box.put("mode", "box");
        if (unit != null) {
            box.put("unit_of_measurement", unit);
        }
        box.put("value_template", valueTemplate);
        return box;
    }

    private JSONObject valueText(String name, String command, String valueTemplate)
            throws JSONException {
        JSONObject box = text(name, command, valueTemplate);
        box.put("command_template",
                "{\"command\":\"" + command + "\",\"args\":{\"value\":{{ value | tojson }}}}");
        return box;
    }

    /**
     * tojson, because a quote or a backslash in the URL would otherwise break the envelope. 255 is
     * the MQTT text entity's own ceiling.
     */
    private JSONObject text(String name, String command, String valueTemplate)
            throws JSONException {
        JSONObject box = new JSONObject();
        box.put("p", "text");
        box.put("name", name);
        box.put("command_topic", topicPrefix + "command");
        box.put("command_template",
                "{\"command\":\"" + command + "\",\"args\":{\"url\":{{ value | tojson }}}}");
        box.put("value_template", valueTemplate);
        box.put("max", 255);
        return box;
    }

    private JSONObject select(
            String name,
            String command,
            org.json.JSONArray options,
            String valueTemplate) throws JSONException {
        JSONObject select = new JSONObject();
        select.put("p", "select");
        select.put("name", name);
        select.put("command_topic", topicPrefix + "command");
        select.put("command_template",
                "{\"command\":\"" + command + "\",\"args\":{\"value\":{{ value | tojson }}}}");
        select.put("options", options);
        select.put("value_template", valueTemplate);
        return select;
    }

    /**
     * A select cannot hold an empty option. Never "None", which the MQTT select reads as no state
     * at all.
     */
    static final String PLAYLIST_NONE = "No album";

    private JSONObject button(String name, String command) throws JSONException {
        JSONObject button = new JSONObject();
        button.put("p", "button");
        button.put("name", name);
        button.put("command_topic", topicPrefix + "command");
        button.put("payload_press", command);
        return button;
    }

    private static void add(JSONObject components, JSONObject entity) throws JSONException {
        components.put(KioskCommandDispatcher.entityKey(entity.getString("name")), entity);
    }

    private JSONObject wordSelect(String name, String command, String[][] words, String field)
            throws JSONException {
        org.json.JSONArray options = new org.json.JSONArray();
        for (String[] choice : words) {
            options.put(choice[1]);
        }
        JSONObject select = select(name, command, options,
                KioskCommandDispatcher.selectValueTemplate(field, words));
        select.put("command_template",
                KioskCommandDispatcher.selectCommandTemplate(command, words));
        return select;
    }

}
