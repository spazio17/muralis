/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class FleetAlerts {
    static final String OFFLINE = "offline";
    static final String PAGE_ERROR = "page_error";
    static final String BATTERY = "battery";
    static final String TEMPERATURE = "temperature";
    static final String COMBINATION_USED = "combination_used";
    static final String PIN_LOCKOUT = "pin_lockout";
    static final String STORAGE = "storage";
    static final String UPDATE = "update";
    static final String SHARED_REFUSED = "shared_refused";
    static final String TEST = "test";
    static final String AUTOMATION = "automation";

    static final String SLACK = "Slack";
    static final String DISCORD = "Discord";
    static final String GOOGLE_CHAT = "Google Chat";
    static final String TEAMS = "Teams";

    static final int HEARTBEAT_MINUTES = 3;
    static final int MIN_OFFLINE_MINUTES = 2 * HEARTBEAT_MINUTES + 1;

    static final int READY_MADE = 10;

    static final class Settings {
        long offlineMinutes = 10;
        boolean backOnline = true;
        boolean pageError = true;
        long batteryBelow = 15;
        long temperatureAbove = 45;
        /** Android's own low-storage mark is 10% capped at 500 MB. */
        long storageBelowMb = 500;
        boolean updateAvailable;
        boolean sharedRefused = true;
        boolean combinationUsed;
        boolean pinLockout = true;
        boolean quietDisplayOff = true;
        String ntfyUrl = "";
        String ntfyToken = "";
        /** A chat's incoming webhook carries its own key. */
        String chatUrl = "";
        String mqttTopic = "";
        String webhookUrl = "";

        boolean anyChannel() {
            return !ntfyUrl.isEmpty() || !chatUrl.isEmpty() || !mqttTopic.isEmpty()
                    || !webhookUrl.isEmpty();
        }

        int readyMadeOn() {
            boolean[] on = {offlineMinutes > 0, backOnline, pageError, batteryBelow > 0,
                temperatureAbove > 0, storageBelowMb > 0, updateAvailable, sharedRefused,
                combinationUsed, pinLockout};
            int count = 0;
            for (boolean one : on) {
                count += one ? 1 : 0;
            }
            return count;
        }
    }

    static final class Facts {
        boolean pageError;
        String pageErrorDetail = "";
        double batteryPercent = -1;
        double temperatureC = Double.NaN;
        long storageFreeMb = -1;
        String updateTo = "";
        String refused = "";
        boolean displayOff;
    }

    static final class Peer {
        final String id;
        final String name;
        final long seenAgoMs;
        final boolean displayOff;

        Peer(String id, String name, long seenAgoMs) {
            this(id, name, seenAgoMs, false);
        }

        Peer(String id, String name, long seenAgoMs, boolean displayOff) {
            this.id = id;
            this.name = name;
            this.seenAgoMs = seenAgoMs;
            this.displayOff = displayOff;
        }
    }

    static final class Alert {
        final String kind;
        final String panelId;
        final String panelName;
        final boolean on;
        final String detail;

        Alert(String kind, String panelId, String panelName, boolean on, String detail) {
            this.kind = kind;
            this.panelId = panelId;
            this.panelName = panelName;
            this.on = on;
            this.detail = detail;
        }

        String key() {
            return kind + "/" + panelId;
        }
    }

    static String problem(String key, String value) {
        String text = value == null ? "" : value.trim();
        switch (key) {
            case "alert_offline_minutes":
            case "alert_battery_below":
            case "alert_temperature_above":
            case "alert_storage_below_mb": {
                long number;
                try {
                    number = Long.parseLong(text);
                } catch (NumberFormatException notANumber) {
                    return "must be a whole number, 0 for off";
                }
                if (number < 0) {
                    return "must be 0 or more";
                }
                if (key.equals("alert_offline_minutes") && number > 0
                        && number < MIN_OFFLINE_MINUTES) {
                    return "at least " + MIN_OFFLINE_MINUTES + ": the panels tell each other every "
                            + HEARTBEAT_MINUTES + " minutes, and one may be late";
                }
                if (key.equals("alert_battery_below") && number > 100) {
                    return "a percentage, 100 at most";
                }
                if (key.equals("alert_temperature_above") && number > 150) {
                    return "a temperature in degrees Celsius, 150 at most";
                }
                if (key.equals("alert_storage_below_mb") && number > 1_000_000) {
                    return "megabytes, 1000000 at most";
                }
                return null;
            }
            case "alert_mqtt_topic":
                if (text.isEmpty()) {
                    return null;
                }
                if (text.length() > 200 || text.contains("#") || text.contains("+")
                        || text.contains(" ") || text.startsWith("$") || text.startsWith("/")) {
                    return "a plain topic such as kiosk/fleet/alerts, without wildcards";
                }
                return null;
            case "alert_webhook_url":
                if (text.isEmpty() || text.startsWith("http://") || text.startsWith("https://")) {
                    return null;
                }
                return "a web address starting with http:// or https://, or empty for off";
            case "alert_ntfy_url":
                if (text.isEmpty()) {
                    return null;
                }
                if ((!text.startsWith("http://") && !text.startsWith("https://"))
                        || text.contains(" ") || !text.matches("https?://[^/]+/[^/?#]+/?")) {
                    return "the topic's whole address, such as https://ntfy.sh/hall-alerts";
                }
                return null;
            case "alert_chat_url":
                if (text.isEmpty() || chatKind(text) != null) {
                    return null;
                }
                return "a Slack, Discord, Google Chat or Teams (Power Automate) webhook address;"
                        + " any other service goes under Web address";
            case "alert_ntfy_token":
            case "alert_back_online":
            case "alert_update_available":
            case "alert_shared_refused":
            case "alert_quiet_display_off":
            case "alert_page_error":
            case "alert_combination_used":
            case "alert_pin_lockout":
                return null;
            default:
                return "no such alert setting";
        }
    }

    private final Map<String, String> active = new LinkedHashMap<>();

    List<String> activeKeys() {
        return new ArrayList<>(active.keySet());
    }

    void reset() {
        active.clear();
    }

    List<Alert> judge(Settings settings, Facts facts, String selfId, String selfName,
            List<Peer> peers, long upMs) {
        List<Alert> alerts = new ArrayList<>();
        if (!(settings.quietDisplayOff && facts.displayOff)) {
            condition(alerts, PAGE_ERROR, selfId, selfName,
                    settings.pageError && facts.pageError, facts.pageErrorDetail);
        }
        boolean battery = settings.batteryBelow > 0 && facts.batteryPercent >= 0
                && facts.batteryPercent < settings.batteryBelow;
        condition(alerts, BATTERY, selfId, selfName, battery,
                facts.batteryPercent < 0 ? "" : Math.round(facts.batteryPercent) + "%");
        boolean hot = settings.temperatureAbove > 0 && !Double.isNaN(facts.temperatureC)
                && facts.temperatureC > settings.temperatureAbove;
        condition(alerts, TEMPERATURE, selfId, selfName, hot,
                Double.isNaN(facts.temperatureC) ? "" : Math.round(facts.temperatureC) + " °C");
        condition(alerts, STORAGE, selfId, selfName, settings.storageBelowMb > 0
                && facts.storageFreeMb >= 0 && facts.storageFreeMb < settings.storageBelowMb,
                facts.storageFreeMb < 0 ? "" : facts.storageFreeMb + " MB free");
        condition(alerts, SHARED_REFUSED, selfId, selfName,
                settings.sharedRefused && !facts.refused.isEmpty(), facts.refused);
        String update = UPDATE + "/" + selfId;
        boolean newer = settings.updateAvailable && !facts.updateTo.isEmpty();
        if (newer && active.containsKey(update) && !facts.updateTo.equals(active.get(update))) {
            active.put(update, facts.updateTo);
            alerts.add(new Alert(UPDATE, selfId, selfName, true, facts.updateTo));
        } else {
            condition(alerts, UPDATE, selfId, selfName, newer, facts.updateTo);
        }
        long limit = settings.offlineMinutes * 60_000L;
        boolean leads = settings.offlineMinutes > 0 && leads(selfId, peers, limit, upMs);
        for (Peer peer : peers) {
            long unheard = peer.seenAgoMs < 0 ? upMs : peer.seenAgoMs;
            // A handover must never say a panel is back while it is gone.
            String key = OFFLINE + "/" + peer.id;
            boolean offline = settings.offlineMinutes > 0 && unheard >= limit
                    && (leads || active.containsKey(key));
            if (settings.quietDisplayOff && peer.displayOff && !active.containsKey(key)) {
                continue;
            }
            int before = alerts.size();
            condition(alerts, OFFLINE, peer.id, peer.name, offline,
                    "not heard from for " + (unheard / 60_000L) + " min");
            if (!settings.backOnline && alerts.size() > before && !alerts.get(before).on) {
                alerts.remove(before);
            }
        }
        return alerts;
    }

    /** Its id sorts first among the online panels, which every panel can work out by itself. */
    static boolean leads(String selfId, List<Peer> peers, long limitMs, long upMs) {
        for (Peer peer : peers) {
            long unheard = peer.seenAgoMs < 0 ? upMs : peer.seenAgoMs;
            if (unheard < limitMs && peer.id.compareTo(selfId) < 0) {
                return false;
            }
        }
        return true;
    }

    List<Alert> event(Settings settings, String kind, boolean on, String selfId, String selfName,
            String detail) {
        List<Alert> alerts = new ArrayList<>();
        if (COMBINATION_USED.equals(kind) && settings.combinationUsed && on) {
            alerts.add(new Alert(kind, selfId, selfName, true, detail));
        } else if (PIN_LOCKOUT.equals(kind) && settings.pinLockout) {
            condition(alerts, kind, selfId, selfName, on, detail);
        }
        return alerts;
    }

    private void condition(List<Alert> alerts, String kind, String panelId, String panelName,
            boolean on, String detail) {
        String key = kind + "/" + panelId;
        boolean was = active.containsKey(key);
        if (on && !was) {
            active.put(key, detail);
            alerts.add(new Alert(kind, panelId, panelName, true, detail));
        } else if (!on && was) {
            active.remove(key);
            alerts.add(new Alert(kind, panelId, panelName, false, detail));
        }
    }

    static String json(String fleetName, Alert alert, String at) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("fleet", fleetName);
        body.put("panel", alert.panelName);
        body.put("panel_id", alert.panelId);
        body.put("kind", alert.kind);
        body.put("state", alert.on ? "on" : "off");
        body.put("detail", alert.detail == null ? "" : alert.detail);
        body.put("at", at);
        return TinyJson.write(body);
    }

    static String title(Alert alert) {
        switch (alert.kind) {
            case AUTOMATION: return alert.panelName + ": " + alert.detail;
            case OFFLINE: return alert.on ? alert.panelName + " is offline"
                    : alert.panelName + " is back";
            case PAGE_ERROR: return alert.on ? alert.panelName + ": the page failed to load"
                    : alert.panelName + ": the page loads again";
            case BATTERY: return alert.on ? alert.panelName + ": battery low"
                    : alert.panelName + ": battery fine again";
            case TEMPERATURE: return alert.on ? alert.panelName + ": too hot"
                    : alert.panelName + ": cooled down";
            case STORAGE: return alert.on ? alert.panelName + ": storage almost full"
                    : alert.panelName + ": storage fine again";
            case UPDATE: return alert.on ? alert.panelName + ": update available"
                    : alert.panelName + ": up to date";
            case SHARED_REFUSED: return alert.on ? alert.panelName + ": shared settings refused"
                    : alert.panelName + ": shared settings applied";
            case TEST: return "Test from " + alert.panelName;
            case COMBINATION_USED: return alert.panelName + ": a combination was used";
            case PIN_LOCKOUT: return alert.on ? alert.panelName + ": PIN locked out"
                    : alert.panelName + ": PIN lockout over";
            default: return alert.panelName + ": " + alert.kind;
        }
    }

    static String detailOf(Alert alert) {
        return alert.detail == null || AUTOMATION.equals(alert.kind) ? "" : alert.detail;
    }

    static String text(String fleetName, Alert alert) {
        String detail = detailOf(alert).isEmpty() ? "" : " (" + detailOf(alert) + ")";
        return title(alert) + detail + (fleetName.isEmpty() ? "" : ", " + fleetName);
    }

    static String chatKind(String url) {
        java.net.URI uri;
        try {
            uri = new java.net.URI(url.trim());
        } catch (java.net.URISyntaxException notAnAddress) {
            return null;
        }
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(java.util.Locale.ROOT);
        String path = uri.getPath() == null ? "" : uri.getPath();
        if (!"https".equalsIgnoreCase(uri.getScheme())) {
            return null;
        }
        if (host.equals("hooks.slack.com") && path.startsWith("/services/")) {
            return SLACK;
        }
        if ((host.equals("discord.com") || host.equals("discordapp.com")
                || host.endsWith(".discord.com")) && path.startsWith("/api/webhooks/")) {
            return DISCORD;
        }
        if (host.equals("chat.googleapis.com") && path.startsWith("/v1/spaces/")) {
            return GOOGLE_CHAT;
        }
        // Power Automate's "When a Teams webhook request is received": the old Logic Apps addresses
        // and the Power Platform ones that replace them.
        if ((host.endsWith(".logic.azure.com") && path.contains("/workflows/"))
                || (host.endsWith(".powerplatform.com") && path.contains("/powerautomate/"))) {
            return TEAMS;
        }
        return null;
    }

    /** The Power Automate template loops over cards, and plain text makes that flow fail. */
    static String chatBody(String kind, String fleetName, Alert alert) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (DISCORD.equals(kind)) {
            String text = text(fleetName, alert);
            body.put("content", text.length() > 2000 ? text.substring(0, 2000) : text);
        } else if (TEAMS.equals(kind)) {
            List<Object> blocks = new ArrayList<>();
            Map<String, Object> head = new LinkedHashMap<>();
            head.put("type", "TextBlock");
            head.put("text", title(alert));
            head.put("weight", "Bolder");
            head.put("wrap", true);
            blocks.add(head);
            String detail = detailOf(alert);
            Map<String, Object> line = new LinkedHashMap<>();
            line.put("type", "TextBlock");
            line.put("text", detail.isEmpty() ? fleetName : fleetName + ", " + detail);
            line.put("wrap", true);
            blocks.add(line);
            Map<String, Object> card = new LinkedHashMap<>();
            card.put("$schema", "http://adaptivecards.io/schemas/adaptive-card.json");
            card.put("type", "AdaptiveCard");
            card.put("version", "1.4");
            card.put("body", blocks);
            Map<String, Object> attachment = new LinkedHashMap<>();
            attachment.put("contentType", "application/vnd.microsoft.card.adaptive");
            attachment.put("content", card);
            List<Object> attachments = new ArrayList<>();
            attachments.add(attachment);
            body.put("type", "message");
            body.put("attachments", attachments);
        } else {
            body.put("text", text(fleetName, alert));
        }
        return TinyJson.write(body);
    }

    /**
     * ntfy takes a JSON message at the server's root. JSON and not headers, so a name with accents
     * arrives as written.
     */
    static String ntfyServer(String topicUrl) {
        String url = topicUrl.trim();
        if (url.endsWith("/")) {
            url = url.substring(0, url.length() - 1);
        }
        return url.substring(0, url.lastIndexOf('/') + 1);
    }

    static String ntfyBody(String topicUrl, String fleetName, Alert alert) {
        String url = topicUrl.trim();
        if (url.endsWith("/")) {
            url = url.substring(0, url.length() - 1);
        }
        String detail = detailOf(alert);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("topic", url.substring(url.lastIndexOf('/') + 1));
        body.put("title", title(alert));
        body.put("message", detail.isEmpty() ? fleetName : fleetName.isEmpty() ? detail
                : fleetName + ", " + detail);
        body.put("priority", alert.on && !TEST.equals(alert.kind) ? 4L : 3L);
        List<Object> tags = new ArrayList<>();
        tags.add(alert.on ? "warning" : "white_check_mark");
        body.put("tags", tags);
        return TinyJson.write(body);
    }
}
