/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.UUID;

final class KioskConfig {
    private static final String PREFS = "kiosk";
    private static final String DASHBOARD_URL = "dashboard_url";
    private static final String DEVICE_ID = "device_id";
    private static final String MQTT_HOST = "mqtt_host";
    private static final String MQTT_PORT = "mqtt_port";
    private static final String MQTT_USERNAME = "mqtt_username";
    private static final String MQTT_PASSWORD = "mqtt_password";
    private static final String MQTT_TLS = "mqtt_tls";
    private static final String APP_LOCK = "app_lock";
    private static final String APP_LOCK_LABEL = "app_lock_label";
    private static final String MQTT_TLS_PIN = "mqtt_tls_pin";
    static final String MQTT_CLIENT_CHAIN = "mqtt_client_chain";
    static final String MQTT_CLIENT_KEY = "mqtt_client_key";
    private static final String MQTT_CLIENT_NAME = "mqtt_client_name";
    private static final String MQTT_CLIENT_UNTIL = "mqtt_client_until";
    private static final String HTTP_PORT = "http_port";
    private static final String HTTP_ADMIN_PASSWORD = "http_admin_password";
    private static final String ESCAPE_PIN_HASH = "escape_pin_hash";
    private static final String STATS_OVERLAY = "stats_overlay";
    private static final String BROWSER_USER_AGENT = "browser_user_agent";
    private static final String BROWSER_TEXT_SIZE = "browser_text_size";
    private static final String BROWSER_PAGE_ZOOM = "browser_page_zoom";
    private static final String BROWSER_DARK = "browser_dark";
    private static final String BROWSER_BACK_AFTER = "browser_back_after_seconds";
    private static final String CERTIFICATE_PINS = "certificate_pins";
    private static final String CAMERAS = "cameras";
    private static final String CAMERA_LOGINS = "camera_logins";
    private static final String CAMERA_GROUPS = "camera_groups";
    private static final String DASHBOARD_CAMERAS = "dashboard_cameras";
    private static final String DASHBOARD_SHOWS = "dashboard_shows";
    private static final String CAMERA_LAYOUT = "camera_layout";
    private static final String CAMERA_BIG = "camera_big";
    private static final String CAMERA_NAMES = "camera_names";
    private static final String BROWSER_PAGE_CAMERA = "browser_page_camera";
    private static final String BROWSER_PAGE_MICROPHONE = "browser_page_microphone";
    private static final String BROWSER_USER = "browser_user";
    private static final String BROWSER_PASSWORD = "browser_password";
    private static final String STATUS_LIGHT_ON = "status_light_on";
    private static final String STATUS_LIGHT_COLOR = "status_light_color";
    private static final String STATUS_LIGHT_PERCENT = "status_light_percent";
    private static final String VOLUME_BUTTONS_DISABLED = "volume_buttons_disabled";
    private static final String STATS_OVERLAY_X = "stats_overlay_x";
    private static final String STATS_OVERLAY_Y = "stats_overlay_y";
    private static final String STATS_OVERLAY_ANCHOR = "stats_overlay_anchor";
    private static final String ORIENTATION = "orientation";
    private static final String DISPLAY_OFF_METHOD = "display_off_method";
    private static final String AMBIENT_MODE = "ambient_mode";
    private static final String AMBIENT_START_AFTER_SECONDS = "ambient_start_after_seconds";
    private static final String AMBIENT_OFF_SECONDS = "ambient_off_seconds";
    private static final String AMBIENT_URL = "ambient_url";
    private static final String AMBIENT_DIM_PERCENT = "ambient_dim_percent";
    private static final String AMBIENT_ON_WAKE = "ambient_on_wake";
    private static final String AMBIENT_PICTURE_SECONDS = "ambient_picture_seconds";
    private static final String AMBIENT_TRANSITION = "ambient_transition";
    private static final String AMBIENT_PICTURE_FIT = "ambient_picture_fit";
    private static final String AMBIENT_SHUFFLE = "ambient_shuffle";
    private static final String AMBIENT_ONE_PER_START = "ambient_one_per_start";
    private static final String AMBIENT_CREDIT = "ambient_credit";
    private static final String AMBIENT_CREDIT_CORNER = "ambient_credit_corner";
    private static final String PICTURE_VIEW = "picture_view";
    private static final String PORTRAIT = "portrait";
    private static final String KIOSK_STOPPED = "kiosk_stopped";
    private static final String VISUAL_OFF_BOOT_COUNT = "visual_off_boot_count";
    private static final String AMBIENT_BOOT_COUNT = "ambient_boot_count";
    private static final String LAST_DASHBOARD_RELAUNCH_AT = "last_dashboard_relaunch_at";
    private static final String WEB_ADMIN_ENABLED = "web_admin_enabled";
    private static final String HTTP_CERTIFICATE = "http_certificate";
    static final String CERTIFICATE_OWN = KioskCommandDispatcher.CERTIFICATE_OWN;
    static final String CERTIFICATE_UPLOADED = KioskCommandDispatcher.CERTIFICATE_UPLOADED;
    private static final String HTTP_UPLOAD_SHA256 = "http_certificate_upload";
    private static final String HTTP_UPLOAD_NAMES = "http_certificate_upload_names";
    private static final String HTTP_UPLOAD_NAME = "http_certificate_upload_name";
    private static final String HTTP_UPLOAD_UNTIL = "http_certificate_upload_until";
    private static final String LAST_NIGHTLY_RESTART_DAY = "last_nightly_restart_day";
    private static final String SETTINGS_SEQUENCE = "settings_sequence";
    private static final String LAUNCHER_SEQUENCE = "launcher_sequence";

    static final int DEFAULT_HTTP_PORT = 8080;
    static final int DEFAULT_FLEET_PORT = 8081;
    private static final String FLEET_PORT = "fleet_port";
    private static final String NETWORK_SPEAKER = "network_speaker";
    private static final String NETWORK_SPEAKER_PORT = "network_speaker_port";
    static final int DEFAULT_NETWORK_SPEAKER_PORT = 2325;
    /** Never in a settings file: two panels with one UDN would be one device to a controller. */
    private static final String NETWORK_SPEAKER_UDN = "network_speaker_udn";
    private static final String ESPHOME = "esphome";
    private static final String ESPHOME_PORT = "esphome_port";
    static final int DEFAULT_ESPHOME_PORT = 6053;
    static final String ESPHOME_KEY = "esphome_key";
    /** The smart home knows the device by it, so never in a settings file. */
    private static final String ESPHOME_MAC = "esphome_mac";
    private static final String ALERT_OFFLINE_MINUTES = "alert_offline_minutes";
    private static final String ALERT_PAGE_ERROR = "alert_page_error";
    private static final String ALERT_BATTERY_BELOW = "alert_battery_below";
    private static final String ALERT_TEMPERATURE_ABOVE = "alert_temperature_above";
    private static final String ALERT_COMBINATION_USED = "alert_combination_used";
    private static final String ALERT_PIN_LOCKOUT = "alert_pin_lockout";
    private static final String ALERT_MQTT_TOPIC = "alert_mqtt_topic";
    private static final String ALERT_WEBHOOK_URL = "alert_webhook_url";
    private static final String ALERT_BACK_ONLINE = "alert_back_online";
    private static final String ALERT_STORAGE_BELOW_MB = "alert_storage_below_mb";
    private static final String ALERT_UPDATE_AVAILABLE = "alert_update_available";
    private static final String ALERT_SHARED_REFUSED = "alert_shared_refused";
    private static final String ALERT_QUIET_DISPLAY_OFF = "alert_quiet_display_off";
    private static final String ALERT_NTFY_URL = "alert_ntfy_url";
    private static final String ALERT_NTFY_TOKEN = "alert_ntfy_token";
    private static final String ALERT_CHAT_URL = "alert_chat_url";

    static final String ORIENTATION_AUTO = "auto";
    static final String ORIENTATION_LANDSCAPE = "landscape";
    static final String ORIENTATION_PORTRAIT = "portrait";

    // A loaded KioskConfig is a snapshot to read. Writes go only through edit(), which touches only
    // the fields set on it: storing a whole object would revert what another surface changed
    // meanwhile.
    String dashboardUrl = "";
    String deviceId = "";
    String mqttHost = "";
    int mqttPort = 1883;
    String mqttUsername = "";
    String mqttPassword = "";
    boolean mqttTls;
    String appLockPackage = "";
    String mqttTlsPin = "";
    String mqttClientName = "";
    long mqttClientUntil;
    int httpPort = DEFAULT_HTTP_PORT;
    int fleetPort = DEFAULT_FLEET_PORT;
    boolean networkSpeaker;
    int networkSpeakerPort = DEFAULT_NETWORK_SPEAKER_PORT;
    boolean espHome;
    int espHomePort = DEFAULT_ESPHOME_PORT;
    FleetAlerts.Settings alerts = new FleetAlerts.Settings();
    String httpAdminPassword = "";
    boolean statsOverlay = false;
    boolean volumeButtonsDisabled;
    String orientation = ORIENTATION_AUTO;
    String displayOffMethod = DisplayOffPolicy.AUTO;
    ScreensaverPolicy.Settings screensaver = new ScreensaverPolicy.Settings(
            ScreensaverPolicy.OFF, ScreensaverPolicy.DEFAULT_IDLE_SECONDS,
            ScreensaverPolicy.DEFAULT_OFF_SECONDS, "", ScreensaverPolicy.DEFAULT_DIM_PERCENT,
            ScreensaverPolicy.WAKE_SCREENSAVER);
    boolean webAdminEnabled = true;
    String httpCertificate = CERTIFICATE_OWN;
    String httpUploadSha256 = "";
    String httpUploadNames = "";
    String httpUploadName = "";
    long httpUploadUntil;
    /** Empty until recorded: a default in the binary would open every panel in the world. */
    String settingsSequence = "";
    String launcherSequence = "";

    static KioskConfig load(Context context) {
        Context storageContext = storageContext(context);
        boolean touchscreen = hasTouchscreen(context);
        SharedPreferences preferences = storageContext.getSharedPreferences(
                PREFS, Context.MODE_PRIVATE);
        SecretStore secrets = new SecretStore(storageContext);
        KioskConfig config = new KioskConfig();
        config.touchscreen = touchscreen;
        config.dashboardUrl = preferences.getString(DASHBOARD_URL, "").trim();
        config.deviceId = preferences.getString(DEVICE_ID, "").trim();
        if (config.deviceId.isEmpty()) {
            // Persisted at once: load() is called independently by several components, so an
            // unstored id would differ between them. commit(), because MqttController reads it back
            // immediately.
            config.deviceId = "panel-" + UUID.randomUUID().toString().substring(0, 8);
            preferences.edit().putString(DEVICE_ID, config.deviceId).commit();
        }
        config.mqttHost = preferences.getString(MQTT_HOST, "").trim();
        config.mqttPort = preferences.getInt(MQTT_PORT, 1883);
        String storedUsername = secrets.getOrNull(MQTT_USERNAME);
        config.mqttUsername = storedUsername == null ? "" : storedUsername;
        String storedPassword = secrets.getOrNull(MQTT_PASSWORD);
        config.mqttPassword = storedPassword == null ? "" : storedPassword;
        config.mqttTls = preferences.getBoolean(MQTT_TLS, false);
        config.appLockPackage = KioskCommandDispatcher.DASHBOARD_APP.equals(
                dashboardShowsIn(preferences))
                ? preferences.getString(APP_LOCK, "") : "";
        config.mqttTlsPin = preferences.getString(MQTT_TLS_PIN, "");
        config.mqttClientName = preferences.getString(MQTT_CLIENT_NAME, "");
        config.mqttClientUntil = preferences.getLong(MQTT_CLIENT_UNTIL, 0);
        config.httpPort = preferences.getInt(HTTP_PORT, DEFAULT_HTTP_PORT);
        config.fleetPort = preferences.getInt(FLEET_PORT, DEFAULT_FLEET_PORT);
        config.networkSpeaker = preferences.getBoolean(NETWORK_SPEAKER, false);
        config.networkSpeakerPort = preferences.getInt(NETWORK_SPEAKER_PORT,
                DEFAULT_NETWORK_SPEAKER_PORT);
        config.espHome = preferences.getBoolean(ESPHOME, false);
        config.espHomePort = preferences.getInt(ESPHOME_PORT, DEFAULT_ESPHOME_PORT);
        config.alerts = alertsOf(preferences, secrets);
        String storedAdminPassword = secrets.getOrNull(HTTP_ADMIN_PASSWORD);
        config.httpAdminPassword = storedAdminPassword == null ? "" : storedAdminPassword;
        config.webAdminEnabled = preferences.getBoolean(WEB_ADMIN_ENABLED, true);
        KioskConfig certificate = certificateFacts(context);
        config.httpCertificate = certificate.httpCertificate;
        config.httpUploadSha256 = certificate.httpUploadSha256;
        config.httpUploadNames = certificate.httpUploadNames;
        config.httpUploadName = certificate.httpUploadName;
        config.httpUploadUntil = certificate.httpUploadUntil;
        config.statsOverlay = statsOverlayEnabled(context);
        config.volumeButtonsDisabled = volumeButtonsDisabled(context);
        config.orientation = orientationOf(context);
        config.displayOffMethod = displayOffMethodOf(context);
        config.screensaver = screensaverOf(context);
        config.settingsSequence = preferences.getString(SETTINGS_SEQUENCE, "");
        config.launcherSequence = preferences.getString(LAUNCHER_SEQUENCE, "");
        return config;
    }

    static boolean escapePinSet(Context context) {
        return escapePinHash(context) != null;
    }

    /** An unreadable Keystore counts as no PIN, so nobody is locked out for good. */
    static String escapePinHash(Context context) {
        String hash = new SecretStore(storageContext(context)).getOrNull(ESCAPE_PIN_HASH);
        return hash == null || hash.isEmpty() ? null : hash;
    }

    /**
     * Not through Editor, whose apply() skips an empty value while the stored one cannot be read.
     */
    static void setEscapePinHash(Context context, String hash) {
        SecretStore secrets = new SecretStore(storageContext(context));
        if (hash == null || hash.isEmpty()) {
            secrets.clear(ESCAPE_PIN_HASH);
        } else {
            secrets.put(ESCAPE_PIN_HASH, hash);
        }
    }

    /**
     * A pinned screen with no way out is a bricked panel. On a screen without touch (a TV box) the
     * remote's Menu button opens the settings.
     */
    boolean wayOutReady() {
        return !touchscreen || (EscapeSequence.isValid(EscapeSequence.parse(settingsSequence))
                && EscapeSequence.isValid(EscapeSequence.parse(launcherSequence)));
    }

    boolean touchscreen = true;

    static boolean hasTouchscreen(Context context) {
        return context.getPackageManager().hasSystemFeature(
                android.content.pm.PackageManager.FEATURE_TOUCHSCREEN);
    }

    static Editor edit(Context context) {
        return new Editor(storageContext(context));
    }

    static final class Editor {
        private final Context storageContext;
        private final SharedPreferences.Editor plain;
        private final java.util.LinkedHashMap<String, String> secrets =
                new java.util.LinkedHashMap<>();

        private Editor(Context storageContext) {
            this.storageContext = storageContext;
            plain = storageContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit();
        }

        Editor dashboardUrl(String value) {
            plain.putString(DASHBOARD_URL, value.trim());
            return this;
        }

        Editor deviceId(String value) {
            plain.putString(DEVICE_ID, value.trim());
            return this;
        }

        Editor mqttHost(String value) {
            plain.putString(MQTT_HOST, value.trim());
            return this;
        }

        Editor mqttPort(int value) {
            plain.putInt(MQTT_PORT, value);
            return this;
        }

        Editor appLock(String packageName) {
            String chosen = packageName == null ? "" : packageName.trim();
            plain.putString(APP_LOCK, chosen)
                    .putString(APP_LOCK_LABEL, chosen.isEmpty() ? ""
                            : AppLock.labelOf(storageContext, chosen));
            return this;
        }

        Editor dashboardShows(String value) {
            plain.putString(DASHBOARD_SHOWS, isDashboardShows(value) ? value
                    : KioskCommandDispatcher.DASHBOARD_PAGE);
            return this;
        }

        Editor cameraLayout(String layout, String big, boolean names) {
            plain.putString(CAMERA_LAYOUT, Cameras.isLayout(layout) ? layout : Cameras.LAYOUT_AUTO)
                    .putString(CAMERA_BIG, big == null ? "" : big.trim())
                    .putBoolean(CAMERA_NAMES, names);
            return this;
        }

        Editor dashboardCameras(String name) {
            plain.putString(DASHBOARD_CAMERAS, name == null ? "" : name.trim());
            return this;
        }

        Editor mqttTls(boolean value) {
            plain.putBoolean(MQTT_TLS, value);
            return this;
        }

        Editor mqttTlsPin(String value) {
            plain.putString(MQTT_TLS_PIN, value == null ? "" : value);
            return this;
        }

        Editor mqttClientShown(String names, long untilMs) {
            plain.putString(MQTT_CLIENT_NAME, names).putLong(MQTT_CLIENT_UNTIL, untilMs);
            return this;
        }

        Editor httpPort(int value) {
            plain.putInt(HTTP_PORT, value);
            return this;
        }

        Editor fleetPort(int value) {
            plain.putInt(FLEET_PORT, value);
            return this;
        }

        Editor networkSpeaker(boolean value) {
            plain.putBoolean(NETWORK_SPEAKER, value);
            return this;
        }

        Editor networkSpeakerPort(int value) {
            plain.putInt(NETWORK_SPEAKER_PORT, value);
            return this;
        }

        Editor espHome(boolean value) {
            plain.putBoolean(ESPHOME, value);
            return this;
        }

        Editor espHomePort(int value) {
            plain.putInt(ESPHOME_PORT, value);
            return this;
        }

        Editor alertOfflineMinutes(long value) {
            plain.putLong(ALERT_OFFLINE_MINUTES, value);
            return this;
        }

        Editor alertPageError(boolean value) {
            plain.putBoolean(ALERT_PAGE_ERROR, value);
            return this;
        }

        Editor alertBatteryBelow(long value) {
            plain.putLong(ALERT_BATTERY_BELOW, value);
            return this;
        }

        Editor alertTemperatureAbove(long value) {
            plain.putLong(ALERT_TEMPERATURE_ABOVE, value);
            return this;
        }

        Editor alertCombinationUsed(boolean value) {
            plain.putBoolean(ALERT_COMBINATION_USED, value);
            return this;
        }

        Editor alertPinLockout(boolean value) {
            plain.putBoolean(ALERT_PIN_LOCKOUT, value);
            return this;
        }

        Editor alertMqttTopic(String value) {
            plain.putString(ALERT_MQTT_TOPIC, value.trim());
            return this;
        }

        Editor alertWebhookUrl(String value) {
            plain.putString(ALERT_WEBHOOK_URL, value.trim());
            return this;
        }

        Editor alertNumber(String key, long value) {
            plain.putLong(key, value);
            return this;
        }

        Editor alertSwitch(String key, boolean value) {
            plain.putBoolean(key, value);
            return this;
        }

        Editor alertNtfyUrl(String value) {
            plain.putString(ALERT_NTFY_URL, value.trim());
            return this;
        }

        Editor alertNtfyToken(String value) {
            secrets.put(ALERT_NTFY_TOKEN, value.trim());
            return this;
        }

        Editor alertChatUrl(String value) {
            secrets.put(ALERT_CHAT_URL, value.trim());
            return this;
        }

        Editor statsOverlay(boolean value) {
            plain.putBoolean(STATS_OVERLAY, value);
            return this;
        }

        Editor browserUserAgent(String value) {
            plain.putString(BROWSER_USER_AGENT, value.trim());
            return this;
        }

        Editor browserTextSize(int percent) {
            plain.putInt(BROWSER_TEXT_SIZE, percent);
            return this;
        }

        Editor browserPageZoom(int percent) {
            plain.putInt(BROWSER_PAGE_ZOOM, percent);
            return this;
        }

        Editor browserDark(boolean value) {
            plain.putBoolean(BROWSER_DARK, value);
            return this;
        }

        Editor browserBackAfter(int seconds) {
            plain.putInt(BROWSER_BACK_AFTER, seconds);
            return this;
        }

        Editor imported(String key, Object value) {
            Character type = SettingsTransfer.typeOf(key);
            if (type == null) {
                return this;
            }
            switch (type) {
                case 'b': plain.putBoolean(key, (Boolean) value); break;
                case 'i': plain.putInt(key, (Integer) value); break;
                case 'l': plain.putLong(key, ((Number) value).longValue()); break;
                default: plain.putString(key, (String) value); break;
            }
            return this;
        }

        Editor importedSecret(String key, String value) {
            if (java.util.Arrays.asList(SettingsTransfer.SECRETS).contains(key)
                    && !value.isEmpty()) {
                secrets.put(key, value);
            }
            return this;
        }

        Editor cameras(java.util.List<Cameras.Camera> cameras) {
            plain.putString(CAMERAS, Cameras.format(cameras));
            return this;
        }

        Editor cameraGroups(java.util.List<Cameras.Group> groups) {
            plain.putString(CAMERA_GROUPS, Cameras.formatGroups(groups));
            return this;
        }

        Editor cameraLogins(java.util.Map<String, Cameras.Login> logins) {
            secrets.put(CAMERA_LOGINS, Cameras.formatLogins(logins));
            return this;
        }

        Editor certificatePins(java.util.Map<String, String> pins) {
            plain.putString(CERTIFICATE_PINS, CertificatePins.format(pins));
            return this;
        }

        Editor browserPageCamera(boolean value) {
            plain.putBoolean(BROWSER_PAGE_CAMERA, value);
            return this;
        }

        Editor browserPageMicrophone(boolean value) {
            plain.putBoolean(BROWSER_PAGE_MICROPHONE, value);
            return this;
        }

        Editor browserUser(String value) {
            secrets.put(BROWSER_USER, value);
            if (value.isEmpty()) {
                secrets.put(BROWSER_PASSWORD, "");
            }
            return this;
        }

        Editor browserPassword(String value) {
            secrets.put(BROWSER_PASSWORD, value);
            return this;
        }

        Editor statusLight(boolean on, Integer color, int percent) {
            plain.putBoolean(STATUS_LIGHT_ON, on);
            if (color != null) {
                plain.putInt(STATUS_LIGHT_COLOR, color & 0xFFFFFF);
            }
            if (percent != -1) {
                plain.putInt(STATUS_LIGHT_PERCENT, percent);
            }
            return this;
        }

        Editor joinFleet(String id, String name, String managerSpki) {
            plain.putString(FLEET_ID, id);
            plain.putString(FLEET_NAME, name.trim());
            plain.putString(FLEET_TRUSTED, managerSpki);
            plain.putString(FLEET_REVOKED, "");
            plain.remove(FLEET_DOCUMENT);
            writeFleetHistory(storageContext, new java.util.ArrayList<String>());
            return this;
        }

        Editor leaveFleet(Context context) {
            plain.remove(FLEET_ID);
            plain.remove(FLEET_NAME);
            plain.remove(FLEET_TRUSTED);
            plain.remove(FLEET_REVOKED);
            plain.remove(FLEET_DOCUMENT);
            writeFleetHistory(storageContext, new java.util.ArrayList<String>());
            for (String key : FleetDocument.stripSecrets(fleetDocumentOf(context)).keySet()) {
                secrets.put(FLEET_SECRET + key, "");
            }
            return this;
        }

        /**
         * The secrets and the Pro block's receipt go to the SecretStore and are blanked in the
         * stored copy; fleetDocumentText puts them back for the wire.
         */
        Editor fleetDocument(Context context, String text) {
            java.util.Map<String, Object> document = FleetDocument.parse(text);
            if (document == null) {
                return this;
            }
            java.util.Set<String> revoked = FleetDocument.revoked(document);
            plain.putString(FLEET_ID, FleetDocument.fleetId(document));
            plain.putString(FLEET_NAME, FleetDocument.fleetName(document));
            plain.putString(FLEET_TRUSTED, String.join(",", FleetDocument.trustedKeys(document)));
            plain.putString(FLEET_REVOKED, String.join(",", revoked));
            java.util.Map<String, String> carried = FleetDocument.stripSecrets(document);
            for (String key : FleetDocument.stripSecrets(fleetDocumentOf(context)).keySet()) {
                secrets.put(FLEET_SECRET + key, "");
            }
            for (java.util.Map.Entry<String, String> secret : carried.entrySet()) {
                secrets.put(FLEET_SECRET + secret.getKey(), secret.getValue());
            }
            String stored = FleetDocument.canonical(document);
            plain.putString(FLEET_DOCUMENT, stored);
            java.util.List<String> history = fleetHistory(storageContext);
            if (history.isEmpty() || !history.get(0).equals(stored)) {
                history.add(0, stored);
                while (history.size() > FLEET_HISTORY_SIZE) {
                    history.remove(history.size() - 1);
                }
                writeFleetHistory(storageContext, history);
            }
            return this;
        }

        Editor volumeButtonsDisabled(boolean value) {
            plain.putBoolean(VOLUME_BUTTONS_DISABLED, value);
            return this;
        }

        Editor sensorEnabled(String id, boolean value) {
            stampSensor("sensor_" + id, value);
            plain.putBoolean("sensor_" + id, value);
            return this;
        }

        Editor sensorOption(String key, String value) {
            // A tag read is no setting: a change time would leave one line per tag for ever.
            if (!key.startsWith("tag_seen_")) {
                stampSensor("sensor_option_" + key, value);
            }
            plain.putString("sensor_option_" + key, value);
            return this;
        }

        Editor removeSensorOption(String key) {
            stampSensor("sensor_option_" + key, null);
            plain.remove("sensor_option_" + key);
            return this;
        }

        private void stampSensor(String key, Object value) {
            Object stored = storageContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getAll().get(key);
            if (!java.util.Objects.equals(stored, value)) {
                plain.putLong("changed_" + key, System.currentTimeMillis());
            }
        }

        Editor orientation(String value) {
            plain.putString(ORIENTATION, value);
            plain.remove(PORTRAIT);
            return this;
        }

        Editor displayOffMethod(String value) {
            plain.putString(DISPLAY_OFF_METHOD, value);
            return this;
        }

        Editor screensaverMode(String value) {
            plain.putString(AMBIENT_MODE, value);
            return this;
        }

        Editor statsOverlayPlace(boolean right, boolean bottom, float x, float y) {
            plain.putString(STATS_OVERLAY_ANCHOR, (bottom ? "b" : "t") + (right ? "r" : "l"));
            plain.putFloat(STATS_OVERLAY_X, x);
            plain.putFloat(STATS_OVERLAY_Y, y);
            return this;
        }

        Editor pictureView(String value) {
            plain.putString(PICTURE_VIEW, PictureBrowser.view(value));
            return this;
        }

        Editor screensaverIdleSeconds(int value) {
            plain.putInt(AMBIENT_START_AFTER_SECONDS, value);
            return this;
        }

        Editor screensaverOffSeconds(int value) {
            plain.putInt(AMBIENT_OFF_SECONDS, value);
            return this;
        }

        Editor screensaverUrl(String value) {
            plain.putString(AMBIENT_URL, value.trim());
            return this;
        }

        Editor screensaverDimPercent(int value) {
            plain.putInt(AMBIENT_DIM_PERCENT, value);
            return this;
        }

        Editor screensaverOnWake(String value) {
            plain.putString(AMBIENT_ON_WAKE, value);
            return this;
        }


        Editor screensaverPictureSeconds(int value) {
            plain.putInt(AMBIENT_PICTURE_SECONDS, value);
            return this;
        }

        Editor screensaverTransition(String value) {
            plain.putString(AMBIENT_TRANSITION, value);
            return this;
        }

        Editor screensaverPictureFit(String value) {
            plain.putString(AMBIENT_PICTURE_FIT, value);
            return this;
        }

        Editor screensaverShuffle(boolean value) {
            plain.putBoolean(AMBIENT_SHUFFLE, value);
            return this;
        }

        Editor screensaverOnePerCycle(boolean value) {
            plain.putBoolean(AMBIENT_ONE_PER_START, value);
            return this;
        }

        Editor screensaverCredit(boolean value) {
            plain.putBoolean(AMBIENT_CREDIT, value);
            return this;
        }

        Editor screensaverCreditCorner(String value) {
            plain.putString(AMBIENT_CREDIT_CORNER, value);
            return this;
        }

        Editor kioskStopped(boolean value) {
            plain.putBoolean(KIOSK_STOPPED, value);
            return this;
        }

        Editor webAdminEnabled(boolean value) {
            plain.putBoolean(WEB_ADMIN_ENABLED, value);
            return this;
        }

        Editor httpCertificate(String value) {
            plain.putString(HTTP_CERTIFICATE, value);
            return this;
        }

        Editor httpUpload(String sha256, String name, String names, long untilMs) {
            plain.putString(HTTP_UPLOAD_SHA256, sha256);
            plain.putString(HTTP_UPLOAD_NAME, name);
            plain.putString(HTTP_UPLOAD_NAMES, names);
            plain.putLong(HTTP_UPLOAD_UNTIL, untilMs);
            return this;
        }

        Editor mqttUsername(String value) {
            secrets.put(MQTT_USERNAME, value);
            return this;
        }

        Editor mqttPassword(String value) {
            secrets.put(MQTT_PASSWORD, value);
            return this;
        }

        Editor httpAdminPassword(String value) {
            secrets.put(HTTP_ADMIN_PASSWORD, value);
            return this;
        }

        void apply() {
            plain.apply();
            if (secrets.isEmpty()) {
                return;
            }
            SecretStore store = new SecretStore(storageContext);
            try {
                writeSecrets(store);
            } finally {
                // A copy cached between the two writes above would carry the old secret.
                synchronized (FleetDocument.class) {
                    fleetDocumentStored = null;
                }
            }
        }

        private void writeSecrets(SecretStore store) {
            for (java.util.Map.Entry<String, String> secret : secrets.entrySet()) {
                // A fleet secret the new list carries empty is cleared, so what comes back for the
                // wire is what was signed.
                if (secret.getKey().startsWith(FLEET_SECRET) && secret.getValue().isEmpty()) {
                    store.clear(secret.getKey());
                    continue;
                }
                // An empty value while the stored secret is unreadable is almost certainly the echo
                // of that unreadable read, a form prefilled blank, so it is skipped and does not
                // destroy the credential.
                if (secret.getValue().isEmpty() && store.getOrNull(secret.getKey()) == null) {
                    continue;
                }
                store.put(secret.getKey(), secret.getValue());
            }
        }
    }

    static String displayOffMethodOf(Context context) {
        String stored = storageContext(context)
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(DISPLAY_OFF_METHOD, DisplayOffPolicy.AUTO);
        return DisplayOffPolicy.isMethod(stored) ? stored : DisplayOffPolicy.AUTO;
    }

    /** Without the secrets a full load decrypts: the activity's clock reads these every second. */
    static ScreensaverPolicy.Settings screensaverOf(Context context) {
        SharedPreferences preferences = storageContext(context)
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String mode = preferences.getString(AMBIENT_MODE, ScreensaverPolicy.OFF);
        String onWake = preferences.getString(AMBIENT_ON_WAKE,
                ScreensaverPolicy.WAKE_SCREENSAVER);
        String transition = preferences.getString(AMBIENT_TRANSITION,
                ScreensaverPolicy.TRANSITION_FADE);
        String fit = preferences.getString(AMBIENT_PICTURE_FIT, ScreensaverPolicy.FIT_WHOLE);
        String corner = preferences.getString(AMBIENT_CREDIT_CORNER,
                ScreensaverPolicy.CORNER_BOTTOM_LEFT);
        return new ScreensaverPolicy.Settings(
                ScreensaverPolicy.isMode(mode) ? mode : ScreensaverPolicy.OFF,
                clamp(preferences.getInt(AMBIENT_START_AFTER_SECONDS,
                        ScreensaverPolicy.DEFAULT_IDLE_SECONDS), 0, ScreensaverPolicy.MAX_SECONDS),
                clamp(preferences.getInt(AMBIENT_OFF_SECONDS,
                        ScreensaverPolicy.DEFAULT_OFF_SECONDS), 0, ScreensaverPolicy.MAX_SECONDS),
                preferences.getString(AMBIENT_URL, ""),
                clamp(preferences.getInt(AMBIENT_DIM_PERCENT,
                        ScreensaverPolicy.DEFAULT_DIM_PERCENT), 1, 100),
                ScreensaverPolicy.isOnWake(onWake) ? onWake : ScreensaverPolicy.WAKE_SCREENSAVER,
                clamp(preferences.getInt(AMBIENT_PICTURE_SECONDS,
                        ScreensaverPolicy.DEFAULT_PICTURE_SECONDS), 1, ScreensaverPolicy.MAX_SECONDS),
                ScreensaverPolicy.isTransition(transition) ? transition
                        : ScreensaverPolicy.TRANSITION_FADE,
                preferences.getBoolean(AMBIENT_SHUFFLE, false),
                preferences.getBoolean(AMBIENT_ONE_PER_START, false),
                preferences.getBoolean(AMBIENT_CREDIT, true),
                ScreensaverPolicy.isCorner(corner) ? corner : ScreensaverPolicy.CORNER_BOTTOM_LEFT,
                ScreensaverPolicy.isFit(fit) ? fit : ScreensaverPolicy.FIT_WHOLE);
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    static boolean sensorEnabled(Context context, String id, boolean fallback) {
        SharedPreferences prefs = storageContext(context)
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return prefs.getBoolean("sensor_" + id, fallback);
    }

    private static final String AUTOMATIONS = "automations";
    private static final String AUTOMATIONS_DELETED = "automations_deleted";

    static String sensorOption(Context context, String key, String fallback) {
        return storageContext(context)
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString("sensor_option_" + key, fallback);
    }

    private static final String BEACON_NAMES = "beacon_names";
    private static final Object BEACON_NAMES_LOCK = new Object();

    static NamedList beaconNames(Context context) {
        android.content.SharedPreferences prefs = storageContext(context)
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        NamedList names = NamedList.parse(prefs.getString(BEACON_NAMES, null));
        for (java.util.Map.Entry<String, ?> entry : prefs.getAll().entrySet()) {
            if (entry.getKey().startsWith("sensor_option_beacon_")
                    && entry.getValue() instanceof String) {
                String id = entry.getKey().substring("sensor_option_beacon_".length());
                if (names.name(id).isEmpty()) {
                    names.set(id, (String) entry.getValue(), 0);
                }
            }
        }
        return names;
    }

    static void beaconName(Context context, String id, String name) {
        synchronized (BEACON_NAMES_LOCK) {
            android.content.SharedPreferences prefs = storageContext(context)
                    .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            NamedList names = beaconNames(context);
            names.set(id, name, System.currentTimeMillis());
            android.content.SharedPreferences.Editor editor = prefs.edit()
                    .putString(BEACON_NAMES, names.store());
            for (String key : prefs.getAll().keySet()) {
                if (key.startsWith("sensor_option_beacon_")) {
                    editor.remove(key);
                }
            }
            editor.apply();
        }
    }

    static org.json.JSONObject sensorSettingsDocument(Context context) {
        android.content.SharedPreferences prefs = storageContext(context)
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        org.json.JSONObject switches = new org.json.JSONObject();
        org.json.JSONObject shared = new org.json.JSONObject();
        org.json.JSONObject thisPanel = new org.json.JSONObject();
        try {
            for (Sensors.Def def : Sensors.ALL) {
                org.json.JSONObject one = new org.json.JSONObject();
                one.put("on", Sensors.enabled(context, def));
                one.put("changed_at", prefs.getLong("changed_sensor_" + def.id, 0));
                switches.put(def.id, one);
            }
            for (java.util.Map.Entry<String, ?> entry : new java.util.TreeMap<>(prefs.getAll())
                    .entrySet()) {
                String key = entry.getKey();
                if (key.startsWith("sensor_option_")) {
                    String option = key.substring("sensor_option_".length());
                    if (option.startsWith("beacon_") || option.startsWith("tag_seen_")) {
                        continue;
                    }
                    org.json.JSONObject one = new org.json.JSONObject();
                    one.put("value", String.valueOf(entry.getValue()));
                    one.put("changed_at", prefs.getLong("changed_" + key, 0));
                    (SensorSettings.shared(option) ? shared : thisPanel).put(option, one);
                }
            }
            org.json.JSONObject document = new org.json.JSONObject();
            document.put("switches", switches);
            document.put("shared", shared);
            document.put("this_panel", thisPanel);
            return document;
        } catch (org.json.JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static int sensorOptionInt(Context context, String key, int fallback) {
        try {
            return Integer.parseInt(sensorOption(context, key, Integer.toString(fallback)).trim());
        } catch (NumberFormatException notANumber) {
            return fallback;
        }
    }

    static boolean sensorOptionOn(Context context, String key, boolean fallback) {
        return "true".equals(sensorOption(context, key, Boolean.toString(fallback)));
    }

    /** A sensor settings document that carried them would be refused when posted back. */
    static void dropRetiredSettings(Context context) {
        java.util.Set<String> retired = new java.util.HashSet<>();
        retired.add("automations_announced");
        for (String option : new String[] {"beacons_transmit", "beacons_uuid", "beacons_major",
                "beacons_minor", "beacons_correction_db"}) {
            retired.add("sensor_option_" + option);
            retired.add("changed_sensor_option_" + option);
        }
        android.content.SharedPreferences prefs = storageContext(context)
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        android.content.SharedPreferences.Editor editor = null;
        for (String key : prefs.getAll().keySet()) {
            if (retired.contains(key)) {
                if (editor == null) {
                    editor = prefs.edit();
                }
                editor.remove(key);
            }
        }
        if (editor != null) {
            editor.apply();
        }
    }

    /** A panel in a public place reads tags all day. */
    static void pruneSeenTags(Context context, int keep) {
        android.content.SharedPreferences prefs = storageContext(context)
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        java.util.List<String[]> unnamed = new java.util.ArrayList<>();
        android.content.SharedPreferences.Editor leftovers = prefs.edit();
        boolean stale = false;
        for (java.util.Map.Entry<String, ?> entry : prefs.getAll().entrySet()) {
            if (entry.getKey().startsWith("nfc_tag_")
                    || entry.getKey().startsWith("changed_sensor_option_tag_seen_")) {
                leftovers.remove(entry.getKey());
                stale = true;
                continue;
            }
            if (!entry.getKey().startsWith("sensor_option_tag_seen_")) {
                continue;
            }
            String id = entry.getKey().substring("sensor_option_tag_seen_".length());
            long at;
            try {
                at = Long.parseLong(String.valueOf(entry.getValue()));
            } catch (NumberFormatException notATime) {
                at = 0;
            }
            unnamed.add(new String[] {String.format(java.util.Locale.ROOT, "%020d", at), id});
        }
        if (stale) {
            leftovers.apply();
        }
        if (unnamed.size() <= keep) {
            return;
        }
        java.util.Collections.sort(unnamed, (a, b) -> a[0].compareTo(b[0]));
        android.content.SharedPreferences.Editor editor = prefs.edit();
        for (int index = 0; index < unnamed.size() - keep; index++) {
            editor.remove("sensor_option_tag_seen_" + unnamed.get(index)[1]);
        }
        editor.apply();
    }

    static java.util.LinkedHashMap<String, Long> seenTags(Context context) {
        java.util.List<java.util.Map.Entry<String, Long>> seen = new java.util.ArrayList<>();
        for (java.util.Map.Entry<String, ?> entry : storageContext(context)
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE).getAll().entrySet()) {
            if (entry.getKey().startsWith("sensor_option_tag_seen_")) {
                try {
                    seen.add(new java.util.AbstractMap.SimpleEntry<>(
                            entry.getKey().substring("sensor_option_tag_seen_".length()),
                            Long.parseLong(String.valueOf(entry.getValue()))));
                } catch (NumberFormatException notATime) {
                }
            }
        }
        java.util.Collections.sort(seen, (a, b) -> Long.compare(b.getValue(), a.getValue()));
        java.util.LinkedHashMap<String, Long> ordered = new java.util.LinkedHashMap<>();
        for (java.util.Map.Entry<String, Long> one : seen) {
            ordered.put(one.getKey(), one.getValue());
        }
        return ordered;
    }


    /** The caller holds Automations.STORE across its read and this write. */
    static void storeAutomations(Context context, java.util.List<Automations.Rule> rules) {
        android.content.SharedPreferences prefs = storageContext(context)
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        java.util.List<Automations.Rule> stored = automationsOf(context);
        long now = System.currentTimeMillis();
        Automations.stamp(stored, rules, now);
        prefs.edit()
                .putString(AUTOMATIONS, Automations.store(rules))
                .putString(AUTOMATIONS_DELETED, Automations.deleted(
                        prefs.getString(AUTOMATIONS_DELETED, "[]"), stored, rules, now))
                .apply();
    }

    static String automationsDeleted(Context context) {
        return storageContext(context).getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(AUTOMATIONS_DELETED, "[]");
    }

    private static final String INTEGRATIONS = "integrations";
    static final Object INTEGRATIONS_STORE = new Object();

    static java.util.List<Integrations.Instance> integrationsOf(Context context) {
        return Integrations.parseInstances(storageContext(context)
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(INTEGRATIONS, null));
    }

    /** The caller holds INTEGRATIONS_STORE across its read and this write. */
    static void storeIntegrations(Context context, java.util.List<Integrations.Instance> list) {
        storageContext(context).getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(INTEGRATIONS, Integrations.storeInstances(list))
                .apply();
    }

    static java.util.List<Automations.Rule> automationsOf(Context context) {
        return Automations.parse(storageContext(context)
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(AUTOMATIONS, null));
    }

    static java.util.Set<String> fleetTrusted(Context context) {
        return keyHashes(context, FLEET_TRUSTED);
    }

    static java.util.Set<String> fleetRevoked(Context context) {
        return keyHashes(context, FLEET_REVOKED);
    }

    private static java.util.Set<String> keyHashes(Context context, String name) {
        java.util.Set<String> hashes = new java.util.HashSet<>();
        String stored = storageContext(context).getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(name, "");
        for (String hash : stored.split(",")) {
            if (hash.matches("[0-9a-f]{64}")) {
                hashes.add(hash);
            }
        }
        return hashes;
    }

    static String fleetIdOf(Context context) {
        return storageContext(context).getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(FLEET_ID, "");
    }

    static String fleetNameOf(Context context) {
        return storageContext(context).getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(FLEET_NAME, "");
    }

    private static final String FLEET_TRUSTED = "fleet_trusted";
    private static final String FLEET_REVOKED = "fleet_revoked";
    private static final String FLEET_ID = "fleet_id";
    private static final String FLEET_DOCUMENT = "fleet_document";

    private static final String FLEET_SECRET = "fleet_";
    private static String fleetDocumentStored = null;
    private static String fleetDocumentFilled = "";
    static volatile boolean fleetSecretsUnread;

    static String fleetDocumentText(Context context) {
        String stored = storageContext(context).getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(FLEET_DOCUMENT, "");
        synchronized (FleetDocument.class) {
            if (stored.equals(fleetDocumentStored)) {
                return fleetDocumentFilled;
            }
            java.util.Map<String, Object> document = stored.isEmpty() ? null
                    : FleetDocument.parse(stored);
            String filled = "";
            boolean unread = false;
            if (document != null) {
                java.util.Map<String, String> secrets = new java.util.LinkedHashMap<>();
                SecretStore store = new SecretStore(storageContext(context));
                for (String group : FleetDocument.profileGroups(document)) {
                    for (String key : FleetDocument.SECRET_KEYS) {
                        String value = store.getOrNull(FLEET_SECRET + group + "/" + key);
                        unread |= value == null && store.has(FLEET_SECRET + group + "/" + key);
                        if (value != null && !value.isEmpty()) {
                            secrets.put(group + "/" + key, value);
                        }
                    }
                }
                for (String key : FleetDocument.RECEIPT_KEYS) {
                    String value = store.getOrNull(FLEET_SECRET + FleetDocument.RECEIPT_PREFIX
                            + key);
                    unread |= value == null
                            && store.has(FLEET_SECRET + FleetDocument.RECEIPT_PREFIX + key);
                    if (value != null && !value.isEmpty()) {
                        secrets.put(FleetDocument.RECEIPT_PREFIX + key, value);
                    }
                }
                FleetDocument.fillSecrets(document, secrets);
                filled = FleetDocument.canonical(document);
            }
            // Not kept while a secret could not be read, and no list is written from it: that would
            // hand the fleet a list without its secrets.
            fleetSecretsUnread = unread;
            if (!unread) {
                fleetDocumentStored = stored;
                fleetDocumentFilled = filled;
            }
            return filled;
        }
    }

    static java.util.Map<String, Object> fleetDocumentOf(Context context) {
        String text = fleetDocumentText(context);
        return text.isEmpty() ? null : FleetDocument.parse(text);
    }

    static final int FLEET_HISTORY_SIZE = 20;
    private static final String FLEET_HISTORY_FILE = "fleet_history.jsonl";

    static java.util.List<String> fleetHistory(Context context) {
        java.util.List<String> history = new java.util.ArrayList<>();
        java.io.File file = new java.io.File(storageContext(context).getFilesDir(),
                FLEET_HISTORY_FILE);
        if (!file.exists()) {
            return history;
        }
        try (java.io.BufferedReader reader = new java.io.BufferedReader(
                new java.io.InputStreamReader(new java.io.FileInputStream(file),
                        java.nio.charset.StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.trim().isEmpty()) {
                    history.add(line);
                }
            }
        } catch (java.io.IOException unreadable) {
            android.util.Log.w("MuralisFleet", "The fleet history could not be read", unreadable);
        }
        return history;
    }

    private static void writeFleetHistory(Context storageContext, java.util.List<String> history) {
        java.io.File file = new java.io.File(storageContext.getFilesDir(), FLEET_HISTORY_FILE);
        java.io.File fresh = new java.io.File(storageContext.getFilesDir(),
                FLEET_HISTORY_FILE + ".tmp");
        try (java.io.Writer writer = new java.io.OutputStreamWriter(
                new java.io.FileOutputStream(fresh), java.nio.charset.StandardCharsets.UTF_8)) {
            for (String text : history) {
                writer.write(text);
                writer.write('\n');
            }
        } catch (java.io.IOException failed) {
            android.util.Log.w("MuralisFleet", "The fleet history could not be written", failed);
            return;
        }
        if (!fresh.renameTo(file)) {
            android.util.Log.w("MuralisFleet", "The fleet history could not be replaced");
        }
    }

    static FleetAlerts.Settings alertsOf(Context context) {
        Context storage = storageContext(context);
        return alertsOf(storage.getSharedPreferences(PREFS, Context.MODE_PRIVATE),
                new SecretStore(storage));
    }

    private static FleetAlerts.Settings alertsOf(SharedPreferences preferences,
            SecretStore secrets) {
        FleetAlerts.Settings alerts = new FleetAlerts.Settings();
        alerts.offlineMinutes = preferences.getLong(ALERT_OFFLINE_MINUTES, alerts.offlineMinutes);
        alerts.pageError = preferences.getBoolean(ALERT_PAGE_ERROR, alerts.pageError);
        alerts.batteryBelow = preferences.getLong(ALERT_BATTERY_BELOW, alerts.batteryBelow);
        alerts.temperatureAbove = preferences.getLong(ALERT_TEMPERATURE_ABOVE,
                alerts.temperatureAbove);
        alerts.combinationUsed = preferences.getBoolean(ALERT_COMBINATION_USED,
                alerts.combinationUsed);
        alerts.pinLockout = preferences.getBoolean(ALERT_PIN_LOCKOUT, alerts.pinLockout);
        alerts.mqttTopic = preferences.getString(ALERT_MQTT_TOPIC, "");
        alerts.webhookUrl = preferences.getString(ALERT_WEBHOOK_URL, "");
        alerts.backOnline = preferences.getBoolean(ALERT_BACK_ONLINE, alerts.backOnline);
        alerts.storageBelowMb = preferences.getLong(ALERT_STORAGE_BELOW_MB,
                alerts.storageBelowMb);
        alerts.updateAvailable = preferences.getBoolean(ALERT_UPDATE_AVAILABLE,
                alerts.updateAvailable);
        alerts.sharedRefused = preferences.getBoolean(ALERT_SHARED_REFUSED, alerts.sharedRefused);
        alerts.quietDisplayOff = preferences.getBoolean(ALERT_QUIET_DISPLAY_OFF,
                alerts.quietDisplayOff);
        alerts.ntfyUrl = preferences.getString(ALERT_NTFY_URL, "");
        String token = secrets.getOrNull(ALERT_NTFY_TOKEN);
        alerts.ntfyToken = token == null ? "" : token;
        String chat = secrets.getOrNull(ALERT_CHAT_URL);
        alerts.chatUrl = chat == null ? "" : chat;
        return alerts;
    }

    static String saveAlertSetting(Context context, String key, String value) {
        if ((value != null && !value.trim().isEmpty()) && !FleetServer.proStatus(context).pro) {
            return "alerts are Muralis Pro";
        }
        String problem = FleetAlerts.problem(key, value);
        if (problem != null) {
            return problem;
        }
        String text = value == null ? "" : value.trim();
        Editor editor = edit(context);
        switch (key) {
            case ALERT_OFFLINE_MINUTES: editor.alertOfflineMinutes(Long.parseLong(text)); break;
            case ALERT_BATTERY_BELOW: editor.alertBatteryBelow(Long.parseLong(text)); break;
            case ALERT_TEMPERATURE_ABOVE:
                editor.alertTemperatureAbove(Long.parseLong(text));
                break;
            case ALERT_PAGE_ERROR: editor.alertPageError(isOn(text)); break;
            case ALERT_COMBINATION_USED: editor.alertCombinationUsed(isOn(text)); break;
            case ALERT_PIN_LOCKOUT: editor.alertPinLockout(isOn(text)); break;
            case ALERT_MQTT_TOPIC: editor.alertMqttTopic(text); break;
            case ALERT_STORAGE_BELOW_MB: editor.alertNumber(key, Long.parseLong(text)); break;
            case ALERT_BACK_ONLINE:
            case ALERT_UPDATE_AVAILABLE:
            case ALERT_SHARED_REFUSED:
            case ALERT_QUIET_DISPLAY_OFF:
                editor.alertSwitch(key, isOn(text));
                break;
            case ALERT_NTFY_URL: editor.alertNtfyUrl(text); break;
            case ALERT_NTFY_TOKEN: editor.alertNtfyToken(text); break;
            case ALERT_CHAT_URL: editor.alertChatUrl(text); break;
            default: editor.alertWebhookUrl(text);
        }
        editor.apply();
        return null;
    }

    private static boolean isOn(String text) {
        return "1".equals(text) || "true".equalsIgnoreCase(text) || "on".equalsIgnoreCase(text);
    }

    private static final String FLEET_NAME = "fleet_name";
    private static final String FLEET_SELF_KEY = "fleet_self_key";

    static void rememberFleetSelfKey(Context context, String spki) {
        storageContext(context).getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(FLEET_SELF_KEY, spki).apply();
    }

    static String fleetSelfKeyOf(Context context) {
        String runtime = KioskRuntimeState.fleetKey();
        return runtime.isEmpty() ? storageContext(context)
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(FLEET_SELF_KEY, "")
                : runtime;
    }

    static final class OverlayPlace {
        final boolean right;
        final boolean bottom;
        final float x;
        final float y;

        OverlayPlace(boolean right, boolean bottom, float x, float y) {
            this.right = right;
            this.bottom = bottom;
            this.x = x;
            this.y = y;
        }
    }

    /**
     * Shares of the screen, not of the room left over: the block's own size changes with every line
     * it draws, and the place would move with it.
     */
    static OverlayPlace statsOverlayPlace(Context context) {
        android.content.SharedPreferences prefs = storageContext(context)
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (!prefs.contains(STATS_OVERLAY_ANCHOR) || !prefs.contains(STATS_OVERLAY_X)
                || !prefs.contains(STATS_OVERLAY_Y)) {
            return null;
        }
        String anchor = prefs.getString(STATS_OVERLAY_ANCHOR, "tl");
        return new OverlayPlace(anchor.endsWith("r"), anchor.startsWith("b"),
                prefs.getFloat(STATS_OVERLAY_X, 0f), prefs.getFloat(STATS_OVERLAY_Y, 0f));
    }

    static boolean volumeButtonsDisabled(Context context) {
        return storageContext(context)
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(VOLUME_BUTTONS_DISABLED, false);
    }

    /** load() would decrypt every secret, and the dashboard ticker asks on every redraw. */
    static boolean statsOverlayEnabled(Context context) {
        return storageContext(context)
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(STATS_OVERLAY, false);
    }

    static BrowserOptions.Settings browserOf(Context context) {
        SharedPreferences prefs = storageContext(context)
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        int text = prefs.getInt(BROWSER_TEXT_SIZE, BrowserOptions.DEFAULT_TEXT_SIZE);
        int zoom = prefs.getInt(BROWSER_PAGE_ZOOM, BrowserOptions.AUTO_ZOOM);
        int back = prefs.getInt(BROWSER_BACK_AFTER, 0);
        String user = new SecretStore(storageContext(context)).getOrNull(BROWSER_USER);
        return new BrowserOptions.Settings(prefs.getString(BROWSER_USER_AGENT, ""),
                BrowserOptions.parseTextSize(String.valueOf(text)) != null
                        ? text : BrowserOptions.DEFAULT_TEXT_SIZE,
                BrowserOptions.parsePageZoom(String.valueOf(zoom)) != null
                        ? zoom : BrowserOptions.AUTO_ZOOM,
                prefs.getBoolean(BROWSER_DARK, false),
                BrowserOptions.parseBackAfter(String.valueOf(back)) != null ? back : 0,
                user == null ? "" : user,
                prefs.getBoolean(BROWSER_PAGE_CAMERA, false),
                prefs.getBoolean(BROWSER_PAGE_MICROPHONE, false));
    }

    private static final String PROVISIONED_SETTINGS = "provisioned_settings";
    private static final String PROVISIONED_SETTINGS_KEPT = "provisioned_settings_kept";

    static void keepProvisionedSettings(Context context, android.content.Intent intent) {
        if (intent == null) {
            return;
        }
        android.os.PersistableBundle extras = intent.getParcelableExtra(
                android.app.admin.DevicePolicyManager.EXTRA_PROVISIONING_ADMIN_EXTRAS_BUNDLE);
        keepInvite(context, extras == null ? null : extras.getString("muralis_invite"));
        String packed = extras == null ? null : extras.getString("muralis_settings_z");
        String text = packed == null ? null : SettingsTransfer.unpacked(packed);
        SharedPreferences prefs = storageContext(context)
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        // Kept once: the setup may hand the extras over twice, and a second copy would put the QR's
        // settings back over the person's changes at the next start.
        if (text != null && !text.isEmpty() && !prefs.getBoolean(PROVISIONED_SETTINGS_KEPT, false)) {
            prefs.edit().putString(PROVISIONED_SETTINGS, text)
                    .putBoolean(PROVISIONED_SETTINGS_KEPT, true).commit();
            reloadOnOwner(context);
        }
    }

    private static final String FLEET_INVITE = "fleet_invite";

    /** Never logged: the extra carries the invitation's code. */
    private static void keepInvite(Context context, String extra) {
        if (extra == null || FleetJoin.parseQr(extra) == null || FleetInvite.until(extra) == 0) {
            return;
        }
        SharedPreferences runtime = storageContext(context)
                .getSharedPreferences("kiosk_runtime", Context.MODE_PRIVATE);
        if (!runtime.contains(FLEET_INVITE)) {
            runtime.edit().putString(FLEET_INVITE, extra).commit();
            reloadOnOwner(context);
        }
    }

    /**
     * Not before Muralis is the owner: the setup's first question comes earlier, and the service
     * onEnabled starts reads it then.
     */
    private static void reloadOnOwner(Context context) {
        if (KioskDeviceAdminReceiver.isDeviceOwner(context)) {
            KioskService.reloadConfiguration(context);
        }
    }

    static String pendingInvite(Context context) {
        SharedPreferences runtime = storageContext(context)
                .getSharedPreferences("kiosk_runtime", Context.MODE_PRIVATE);
        String extra = runtime.getString(FLEET_INVITE, null);
        if (extra != null && (!fleetIdOf(context).isEmpty()
                || System.currentTimeMillis() >= FleetInvite.until(extra))) {
            dropInvite(context);
            return null;
        }
        return extra;
    }

    static void dropInvite(Context context) {
        storageContext(context).getSharedPreferences("kiosk_runtime", Context.MODE_PRIVATE)
                .edit().remove(FLEET_INVITE).apply();
    }

    static String takeProvisionedSettings(Context context) {
        SharedPreferences prefs = storageContext(context)
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String text = prefs.getString(PROVISIONED_SETTINGS, null);
        if (text != null) {
            prefs.edit().remove(PROVISIONED_SETTINGS).commit();
        }
        return text;
    }

    static java.util.Map<String, ?> storedSettings(Context context) {
        return storageContext(context).getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getAll();
    }

    /** Another panel's import would refuse the calibrations a sensor keeps for its own hardware. */
    static java.util.Map<String, Object> transferableSettings(Context context) {
        java.util.Map<String, Object> settings = new java.util.HashMap<>(storedSettings(context));
        for (String key : new java.util.ArrayList<>(settings.keySet())) {
            if (key.startsWith("sensor_option_") && !key.startsWith("sensor_option_beacon_")
                    && String.valueOf(Sensors.checkOption(key.substring("sensor_option_".length()),
                            String.valueOf(settings.get(key)))).startsWith("no sensor setting")) {
                settings.remove(key);
            }
        }
        return settings;
    }

    static String integrationSecretsOf(Context context, SecretStore store) {
        java.util.Map<String, Object> all = new java.util.LinkedHashMap<>();
        for (Integrations.Instance instance : integrationsOf(context)) {
            Integrations.Definition definition = Integrations.DEFINITIONS.get(instance.definition);
            if (definition == null) {
                continue;
            }
            for (Integrations.Field field : definition.fields) {
                if (!field.secret) {
                    continue;
                }
                String value = store.getOrNull(Integrations.secretName(instance.id, field.id));
                if (value != null && !value.isEmpty()) {
                    all.put(instance.id + "_" + field.id, value);
                }
            }
        }
        return all.isEmpty() ? "" : TinyJson.write(all);
    }

    static java.util.Map<String, String> transferableSecrets(Context context) {
        SecretStore store = new SecretStore(storageContext(context));
        java.util.Map<String, String> secrets = new java.util.LinkedHashMap<>();
        for (String key : SettingsTransfer.SECRETS) {
            if ("integration_secrets".equals(key)) {
                String all = integrationSecretsOf(context, store);
                if (!all.isEmpty()) {
                    secrets.put(key, all);
                }
                continue;
            }
            String value = store.getOrNull(key);
            if (value != null && !value.isEmpty()) {
                secrets.put(key, value);
            }
        }
        return secrets;
    }

    static java.util.List<Cameras.Camera> camerasOf(Context context) {
        return Cameras.parse(storageContext(context)
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(CAMERAS, ""));
    }

    static String cameraLayoutOf(Context context) {
        String layout = storageContext(context).getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(CAMERA_LAYOUT, Cameras.LAYOUT_AUTO);
        return Cameras.isLayout(layout) ? layout : Cameras.LAYOUT_AUTO;
    }

    static String cameraBigOf(Context context) {
        return storageContext(context).getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(CAMERA_BIG, "");
    }

    static boolean cameraNamesOf(Context context) {
        return storageContext(context).getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(CAMERA_NAMES, false);
    }

    static String dashboardCamerasOf(Context context) {
        return storageContext(context).getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(DASHBOARD_CAMERAS, "");
    }

    static String shownCamerasOf(Context context) {
        SharedPreferences prefs = storageContext(context)
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return KioskCommandDispatcher.DASHBOARD_CAMERAS.equals(dashboardShowsIn(prefs))
                ? prefs.getString(DASHBOARD_CAMERAS, "") : "";
    }

    static String dashboardShowsOf(Context context) {
        return dashboardShowsIn(storageContext(context)
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE));
    }

    /**
     * A settings file can carry the choice without the app or the cameras, and the dashboard must
     * never wait on nothing.
     */
    private static String dashboardShowsIn(SharedPreferences prefs) {
        String shows = prefs.getString(DASHBOARD_SHOWS, KioskCommandDispatcher.DASHBOARD_PAGE);
        if (KioskCommandDispatcher.DASHBOARD_APP.equals(shows)
                && prefs.getString(APP_LOCK, "").isEmpty()) {
            return KioskCommandDispatcher.DASHBOARD_PAGE;
        }
        if (KioskCommandDispatcher.DASHBOARD_CAMERAS.equals(shows)
                && prefs.getString(DASHBOARD_CAMERAS, "").isEmpty()) {
            return KioskCommandDispatcher.DASHBOARD_PAGE;
        }
        return isDashboardShows(shows) ? shows : KioskCommandDispatcher.DASHBOARD_PAGE;
    }

    static boolean isDashboardShows(String value) {
        return KioskCommandDispatcher.DASHBOARD_PAGE.equals(value)
                || KioskCommandDispatcher.DASHBOARD_APP.equals(value)
                || KioskCommandDispatcher.DASHBOARD_CAMERAS.equals(value);
    }

    static java.util.List<Cameras.Group> cameraGroupsOf(Context context) {
        return Cameras.parseGroups(storageContext(context)
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(CAMERA_GROUPS, ""));
    }

    static java.util.Map<String, Cameras.Login> cameraLoginsOf(Context context) {
        return Cameras.parseLogins(new SecretStore(storageContext(context))
                .getOrNull(CAMERA_LOGINS));
    }

    static java.util.Map<String, String> certificatePinsOf(Context context) {
        return CertificatePins.parse(storageContext(context)
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(CERTIFICATE_PINS, ""));
    }

    static int browserBackAfterOf(Context context) {
        int back = storageContext(context).getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getInt(BROWSER_BACK_AFTER, 0);
        return BrowserOptions.parseBackAfter(String.valueOf(back)) != null ? back : 0;
    }

    static String browserPasswordOf(Context context) {
        String stored = new SecretStore(storageContext(context)).getOrNull(BROWSER_PASSWORD);
        return stored == null ? "" : stored;
    }

    static String appLockOf(Context context) {
        SharedPreferences prefs = storageContext(context)
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return KioskCommandDispatcher.DASHBOARD_APP.equals(dashboardShowsIn(prefs))
                ? prefs.getString(APP_LOCK, "") : "";
    }

    static String chosenAppOf(Context context) {
        return storageContext(context).getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(APP_LOCK, "");
    }

    static String appLockLabelOf(Context context) {
        SharedPreferences prefs = storageContext(context)
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String label = prefs.getString(APP_LOCK_LABEL, "");
        return label.isEmpty() ? prefs.getString(APP_LOCK, "") : label;
    }

    static StatusLight.State statusLightOf(Context context) {
        SharedPreferences prefs = storageContext(context)
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        int percent = prefs.getInt(STATUS_LIGHT_PERCENT, StatusLight.DEFAULT_PERCENT);
        return new StatusLight.State(prefs.getBoolean(STATUS_LIGHT_ON, false),
                prefs.getInt(STATUS_LIGHT_COLOR, StatusLight.DEFAULT_COLOR),
                StatusLight.isPercent(percent) ? percent : StatusLight.DEFAULT_PERCENT);
    }

    static String pictureViewOf(Context context) {
        return PictureBrowser.view(storageContext(context)
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(PICTURE_VIEW, PictureBrowser.DEFAULT_VIEW));
    }

    static String orientationOf(Context context) {
        SharedPreferences preferences = storageContext(context)
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String stored = preferences.getString(ORIENTATION, null);
        if (ORIENTATION_LANDSCAPE.equals(stored) || ORIENTATION_PORTRAIT.equals(stored)
                || ORIENTATION_AUTO.equals(stored)) {
            return stored;
        }
        if (preferences.contains(PORTRAIT)) {
            return preferences.getBoolean(PORTRAIT, false)
                    ? ORIENTATION_PORTRAIT : ORIENTATION_LANDSCAPE;
        }
        return ORIENTATION_AUTO;
    }

    static boolean kioskStopped(Context context) {
        return storageContext(context)
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KIOSK_STOPPED, false);
    }

    /**
     * A boot count and not a boolean: the blackout survives the nightly restart, but a reboot can
     * never leave the panel dark.
     */
    static int visualOffBootCount(Context context) {
        return storageContext(context)
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getInt(VISUAL_OFF_BOOT_COUNT, -1);
    }

    static long lastDashboardRelaunchAt(Context context) {
        return storageContext(context)
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getLong(LAST_DASHBOARD_RELAUNCH_AT, 0L);
    }

    static void recordDashboardRelaunch(Context context, long atMs) {
        // commit: this must survive the very kill that can follow a relaunch.
        storageContext(context).getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putLong(LAST_DASHBOARD_RELAUNCH_AT, atMs)
                .commit();
    }

    static void recordScreensaverBootCount(Context context, int bootCount) {
        storageContext(context).getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putInt(AMBIENT_BOOT_COUNT, bootCount)
                .commit();
    }

    static int screensaverBootCount(Context context) {
        return storageContext(context)
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getInt(AMBIENT_BOOT_COUNT, -1);
    }

    static long screensaverSinceMs(Context context) {
        return storageContext(context).getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getLong("ambient_since_ms", -1L);
    }

    static void recordScreensaverSinceMs(Context context, long sinceMs) {
        storageContext(context).getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putLong("ambient_since_ms", sinceMs).commit();
    }

    static void recordVisualOffBootCount(Context context, int bootCount) {
        // commit: the nightly restart ends in System.exit, which does not wait for asynchronous
        // writes.
        storageContext(context).getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putInt(VISUAL_OFF_BOOT_COUNT, bootCount)
                .commit();
    }

    static String httpCertificateOf(Context context) {
        SharedPreferences preferences = storageContext(context)
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return CERTIFICATE_UPLOADED.equals(preferences.getString(HTTP_CERTIFICATE, null))
                && !preferences.getString(HTTP_UPLOAD_SHA256, "").isEmpty()
                ? CERTIFICATE_UPLOADED : CERTIFICATE_OWN;
    }

    /** load() would decrypt every secret, and the panel's live sync reads these every tick. */
    static KioskConfig certificateFacts(Context context) {
        SharedPreferences preferences = storageContext(context)
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        KioskConfig facts = new KioskConfig();
        facts.httpCertificate = httpCertificateOf(context);
        facts.httpUploadSha256 = preferences.getString(HTTP_UPLOAD_SHA256, "");
        facts.httpUploadNames = preferences.getString(HTTP_UPLOAD_NAMES, "");
        facts.httpUploadName = preferences.getString(HTTP_UPLOAD_NAME, "");
        facts.httpUploadUntil = preferences.getLong(HTTP_UPLOAD_UNTIL, 0);
        return facts;
    }

    static String checkHttpCertificate(Context context, String value) {
        return KioskCommandDispatcher.validateCertificateChoice(value,
                !certificateFacts(context).httpUploadSha256.isEmpty());
    }

    static boolean webAdminEnabled(Context context) {
        return storageContext(context)
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(WEB_ADMIN_ENABLED, true);
    }

    /** Not in Editor: a screen built before a recording must not revert it. */
    void saveEscapeSequences(Context context) {
        // commit: within milliseconds the device owner pins HOME, blocks safe mode and starts lock
        // task. A combination lost to a kill in that window would leave a panel with no way out.
        storageContext(context).getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(SETTINGS_SEQUENCE, settingsSequence)
                .putString(LAUNCHER_SEQUENCE, launcherSequence)
                .commit();
    }

    /** A date, because a monotonic "time since the last one" ends with the process. */
    static long lastNightlyRestartDay(Context context) {
        return storageContext(context)
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getLong(LAST_NIGHTLY_RESTART_DAY, -1L);
    }

    /**
     * commit: System.exit follows at once, and an unrecorded day would restart the panel again and
     * again.
     */
    static void recordNightlyRestartDay(Context context, long epochDay) {
        storageContext(context).getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putLong(LAST_NIGHTLY_RESTART_DAY, epochDay)
                .commit();
    }

    /** Empty, never minted here: minting writes to disk, and the sampler asks on every tick. */
    static String deviceIdOf(Context context) {
        return storageContext(context)
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(DEVICE_ID, "").trim();
    }

    static int fleetPortOf(Context context) {
        return storageContext(context).getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getInt(FLEET_PORT, DEFAULT_FLEET_PORT);
    }

    /** commit(), because the caller announces it at once. */
    static String networkSpeakerUdnOf(Context context) {
        SharedPreferences preferences = storageContext(context)
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String udn = preferences.getString(NETWORK_SPEAKER_UDN, "");
        if (!DlnaProtocol.isUdn(udn)) {
            udn = DlnaProtocol.newUdn();
            preferences.edit().putString(NETWORK_SPEAKER_UDN, udn).commit();
        }
        return udn;
    }

    /** Android hides the real MAC address, and Home Assistant drops a device whose MAC changes. */
    static String espHomeMacOf(Context context) {
        SharedPreferences preferences = storageContext(context)
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String mac = preferences.getString(ESPHOME_MAC, "");
        if (!mac.matches("[0-9a-f]{12}")) {
            byte[] bytes = new byte[6];
            new java.security.SecureRandom().nextBytes(bytes);
            bytes[0] = (byte) ((bytes[0] & 0xFC) | 0x02);
            StringBuilder made = new StringBuilder();
            for (byte b : bytes) {
                made.append(String.format(java.util.Locale.ROOT, "%02x", b & 0xFF));
            }
            mac = made.toString();
            preferences.edit().putString(ESPHOME_MAC, mac).commit();
        }
        return mac;
    }

    static int httpPortOf(Context context) {
        return storageContext(context).getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getInt(HTTP_PORT, DEFAULT_HTTP_PORT);
    }


    /** The service starts before the first unlock, and a credential-encrypted read then throws. */
    static Context storageContext(Context context) {
        return context.createDeviceProtectedStorageContext();
    }
}
