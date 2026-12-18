/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * What the panel shows a smart home over the ESPHome API: its entities, each one's state read
 * from the telemetry document MQTT publishes, and the panel commands a light command becomes.
 * The names are the ones MQTT discovery uses, so one panel's entities read the same on both
 * routes. No Android imports; the Android side hands in the sensors' descriptions.
 */
final class EspHomeEntities {
    // Message types (api.proto).
    static final int LIST_BINARY_SENSOR = 12;
    static final int LIST_LIGHT = 15;
    static final int LIST_SENSOR = 16;
    static final int LIST_TEXT_SENSOR = 18;
    static final int LIST_EVENT = 107;
    static final int STATE_BINARY_SENSOR = 21;
    static final int STATE_LIGHT = 24;
    static final int STATE_SENSOR = 25;
    static final int STATE_TEXT_SENSOR = 27;
    static final int EVENT = 108;

    private static final int COLOR_MODE_BRIGHTNESS = 3;
    private static final int COLOR_MODE_RGB = 35;
    private static final int STATE_CLASS_MEASUREMENT = 1;
    private static final int CATEGORY_DIAGNOSTIC = 2;

    static final String SCREEN = "Screen";
    static final String STATUS_LIGHT = "Status light";
    static final String TOUCH = "Screen touch";
    static final String TOUCH_EVENT = "touch";

    enum Kind { LIGHT, SENSOR, BINARY_SENSOR, TEXT_SENSOR, EVENT }

    /** A sensor of the Sensors page, as the Android side describes it. */
    static final class SensorSpec {
        final String id;
        final String name;
        final boolean binary;
        final String deviceClass;
        final String unit;
        final String stateClass;

        SensorSpec(String id, String name, boolean binary, String deviceClass, String unit,
                String stateClass) {
            this.id = id;
            this.name = name;
            this.binary = binary;
            this.deviceClass = deviceClass;
            this.unit = unit;
            this.stateClass = stateClass;
        }
    }

    /** One entity: how it is listed, and where its state comes from. */
    static final class Entity {
        final Kind kind;
        final String name;
        final int key;
        final String deviceClass;
        final String unit;
        final int decimals;
        final boolean diagnostic;
        /** A path into the telemetry document, dots between the parts. */
        final String source;

        Entity(Kind kind, String name, String deviceClass, String unit, int decimals,
                boolean diagnostic, String source) {
            this.kind = kind;
            this.name = name;
            this.key = keyOf(objectId(name));
            this.deviceClass = deviceClass;
            this.unit = unit;
            this.decimals = decimals;
            this.diagnostic = diagnostic;
            this.source = source;
        }
    }

    /** A panel command, as KioskCommandDispatcher takes it from MQTT. */
    static final class Command {
        final String name;
        final JSONObject arguments;

        Command(String name, JSONObject arguments) {
            this.name = name;
            this.arguments = arguments;
        }
    }

    private EspHomeEntities() {
    }

    /**
     * The entities for this telemetry: the two lights, the readings MQTT also announces, every
     * sensor of the Sensors page that is on, and the touch event. The list changes when a sensor
     * is switched on or off; the server then drops its clients so they list again.
     */
    static List<Entity> catalogue(JSONObject state, List<SensorSpec> sensors) {
        List<Entity> entities = new ArrayList<>();
        entities.add(new Entity(Kind.LIGHT, SCREEN, null, null, 0, false, null));
        entities.add(new Entity(Kind.LIGHT, STATUS_LIGHT, null, null, 0, false, null));
        JSONObject battery = state.optJSONObject("battery");
        if (battery != null && battery.optBoolean("present")) {
            entities.add(new Entity(Kind.SENSOR, "Battery level", "battery", "%", 0, false,
                    "battery.percent"));
            entities.add(new Entity(Kind.SENSOR, "Battery temperature", "temperature", "°C", 1,
                    false, "battery.temperature_c"));
            entities.add(new Entity(Kind.TEXT_SENSOR, "Battery state", null, null, 0, false,
                    "battery.charge_state"));
        }
        entities.add(new Entity(Kind.SENSOR, "Available memory", "data_size", "MiB", 1, false,
                "memory.available_bytes"));
        entities.add(new Entity(Kind.SENSOR, "Available storage", "data_size", "MiB", 1, false,
                "storage.available_bytes"));
        entities.add(new Entity(Kind.TEXT_SENSOR, "Power source", null, null, 0, false,
                "power.source"));
        entities.add(new Entity(Kind.TEXT_SENSOR, "App version", null, null, 0, true,
                "app_version"));
        JSONObject block = state.optJSONObject("sensors");
        for (SensorSpec spec : sensors) {
            JSONObject one = block == null ? null : block.optJSONObject(spec.id);
            if (one == null || !one.optBoolean("active")) {
                continue;
            }
            String source = "sensors." + spec.id + ".value";
            if (spec.binary) {
                entities.add(new Entity(Kind.BINARY_SENSOR, spec.name, spec.deviceClass, null, 0,
                        false, source));
            } else if (spec.stateClass != null) {
                entities.add(new Entity(Kind.SENSOR, spec.name, spec.deviceClass, spec.unit, 1,
                        false, source));
            } else {
                entities.add(new Entity(Kind.TEXT_SENSOR, spec.name, null, null, 0, false,
                        source));
            }
        }
        entities.add(new Entity(Kind.EVENT, TOUCH, "button", null, 0, false, null));
        return Collections.unmodifiableList(entities);
    }

    /** The names and kinds of a catalogue, one string, to notice when it changed. */
    static String signature(List<Entity> entities) {
        StringBuilder signature = new StringBuilder();
        for (Entity entity : entities) {
            signature.append(entity.kind).append(':').append(entity.name).append(',');
        }
        return signature.toString();
    }

    /** The entity's ListEntities message. */
    static EspHomeWire.Packet listing(Entity entity) {
        EspHomeWire.Writer out = new EspHomeWire.Writer();
        out.string(1, objectId(entity.name)).fixed32(2, entity.key).stringAlways(3, entity.name);
        switch (entity.kind) {
            case LIGHT: {
                int mode = SCREEN.equals(entity.name) ? COLOR_MODE_BRIGHTNESS : COLOR_MODE_RGB;
                out.varint(12, mode);
                out.bool(5, true);
                out.bool(6, mode == COLOR_MODE_RGB);
                return new EspHomeWire.Packet(LIST_LIGHT, out.toByteArray());
            }
            case SENSOR:
                out.string(6, entity.unit).varint(7, entity.decimals)
                        .string(9, entity.deviceClass).varint(10, STATE_CLASS_MEASUREMENT)
                        .varint(13, entity.diagnostic ? CATEGORY_DIAGNOSTIC : 0);
                return new EspHomeWire.Packet(LIST_SENSOR, out.toByteArray());
            case BINARY_SENSOR:
                out.string(5, entity.deviceClass)
                        .varint(9, entity.diagnostic ? CATEGORY_DIAGNOSTIC : 0);
                return new EspHomeWire.Packet(LIST_BINARY_SENSOR, out.toByteArray());
            case TEXT_SENSOR:
                out.varint(7, entity.diagnostic ? CATEGORY_DIAGNOSTIC : 0)
                        .string(8, entity.deviceClass);
                return new EspHomeWire.Packet(LIST_TEXT_SENSOR, out.toByteArray());
            case EVENT:
            default:
                out.string(8, entity.deviceClass).string(9, TOUCH_EVENT);
                return new EspHomeWire.Packet(LIST_EVENT, out.toByteArray());
        }
    }

    /** The entity's state message for this telemetry, or null for an event, which has none. */
    static EspHomeWire.Packet state(Entity entity, JSONObject state) {
        EspHomeWire.Writer out = new EspHomeWire.Writer().fixed32(1, entity.key);
        switch (entity.kind) {
            case LIGHT:
                if (SCREEN.equals(entity.name)) {
                    JSONObject display = state.optJSONObject("display");
                    Object on = read(state, "sensors.display.value");
                    boolean screenOn = on instanceof Boolean ? (Boolean) on
                            : display != null && display.optBoolean("screen_on");
                    int percent = display == null ? 100 : display.optInt("brightness_percent", 100);
                    out.bool(2, screenOn).floating(3, clampUnit(percent / 100f))
                            .varint(11, COLOR_MODE_BRIGHTNESS);
                } else {
                    JSONObject light = state.optJSONObject("light");
                    boolean on = light != null && light.optBoolean("on");
                    int percent = light == null ? 100 : light.optInt("brightness", 100);
                    int[] rgb = rgbOf(light == null ? "" : light.optString("color", ""));
                    out.bool(2, on).floating(3, clampUnit(percent / 100f))
                            .floating(4, rgb[0] / 255f).floating(5, rgb[1] / 255f)
                            .floating(6, rgb[2] / 255f).varint(11, COLOR_MODE_RGB)
                            .floating(10, 1f);
                }
                return new EspHomeWire.Packet(STATE_LIGHT, out.toByteArray());
            case SENSOR: {
                Object value = read(state, entity.source);
                if (!(value instanceof Number)) {
                    out.bool(3, true);
                } else {
                    double number = ((Number) value).doubleValue();
                    if (entity.source.endsWith("_bytes")) {
                        number = number / 1048576d;
                    }
                    out.floatingAlways(2, (float) number);
                }
                return new EspHomeWire.Packet(STATE_SENSOR, out.toByteArray());
            }
            case BINARY_SENSOR: {
                Object value = read(state, entity.source);
                if (value instanceof Boolean) {
                    out.bool(2, (Boolean) value);
                } else {
                    out.bool(3, true);
                }
                return new EspHomeWire.Packet(STATE_BINARY_SENSOR, out.toByteArray());
            }
            case TEXT_SENSOR: {
                Object value = read(state, entity.source);
                if (value == null || value == JSONObject.NULL) {
                    out.bool(3, true);
                } else {
                    out.string(2, String.valueOf(value));
                }
                return new EspHomeWire.Packet(STATE_TEXT_SENSOR, out.toByteArray());
            }
            case EVENT:
            default:
                return null;
        }
    }

    /** A touch on the screen, as the event entity's message. */
    static EspHomeWire.Packet touched() {
        return new EspHomeWire.Packet(EVENT, new EspHomeWire.Writer()
                .fixed32(1, keyOf(objectId(TOUCH))).string(2, TOUCH_EVENT).toByteArray());
    }

    /**
     * The panel commands a LightCommandRequest becomes, in order; empty when it names no light
     * of this panel or asks for nothing the light can do.
     */
    static List<Command> lightCommands(EspHomeWire.Message request) {
        int key = (int) request.number(1);
        boolean hasState = request.bool(2);
        boolean on = request.bool(3);
        boolean hasBrightness = request.bool(4);
        int percent = Math.max(1, Math.round(clampUnit(request.floating(5)) * 100));
        List<Command> commands = new ArrayList<>();
        try {
            if (key == keyOf(objectId(SCREEN))) {
                if (hasState && !on) {
                    commands.add(new Command("display.visual_off", new JSONObject()));
                    return commands;
                }
                if (hasBrightness) {
                    commands.add(new Command("display.brightness",
                            new JSONObject().put("percent", percent)));
                }
                if (hasState) {
                    commands.add(new Command("display.wake", new JSONObject()));
                }
            } else if (key == keyOf(objectId(STATUS_LIGHT))) {
                if (hasState && !on) {
                    commands.add(new Command("light.off", new JSONObject()));
                    return commands;
                }
                JSONObject arguments = new JSONObject();
                if (request.bool(6)) {
                    // Home Assistant sends the colour at full value and its darkness apart, as
                    // color_brightness; without it a dark colour would arrive bright.
                    float dim = request.bool(20) ? clampUnit(request.floating(21)) : 1f;
                    arguments.put("value", channel(request.floating(7) * dim) + ","
                            + channel(request.floating(8) * dim) + ","
                            + channel(request.floating(9) * dim));
                } else {
                    arguments.put("value", "");
                }
                arguments.put("percent", hasBrightness ? percent : -1);
                commands.add(new Command("light.on", arguments));
            }
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
        return commands;
    }

    /** ESPHome's object id: the name in lower case, anything but letters, digits and "-" as "_". */
    static String objectId(String name) {
        StringBuilder id = new StringBuilder();
        for (char c : name.toLowerCase(Locale.ROOT).toCharArray()) {
            id.append((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-' ? c : '_');
        }
        return id.toString();
    }

    /** ESPHome's entity key: the 32-bit FNV-1 hash of the object id. */
    static int keyOf(String objectId) {
        int hash = 0x811C9DC5;
        for (byte b : objectId.getBytes(StandardCharsets.UTF_8)) {
            hash *= 0x01000193;
            hash ^= (b & 0xFF);
        }
        return hash;
    }

    private static Object read(JSONObject state, String path) {
        Object node = state;
        for (String part : path.split("\\.")) {
            if (!(node instanceof JSONObject)) {
                return null;
            }
            node = ((JSONObject) node).opt(part);
        }
        return node == JSONObject.NULL ? null : node;
    }

    private static int[] rgbOf(String color) {
        String[] parts = color.split(",");
        int[] rgb = {255, 255, 255};
        if (parts.length == 3) {
            try {
                for (int index = 0; index < 3; index++) {
                    rgb[index] = Math.max(0, Math.min(255, Integer.parseInt(parts[index].trim())));
                }
            } catch (NumberFormatException notColor) {
                return new int[] {255, 255, 255};
            }
        }
        return rgb;
    }

    private static int channel(float value) {
        return Math.round(clampUnit(value) * 255);
    }

    private static float clampUnit(float value) {
        return Float.isNaN(value) ? 0f : Math.max(0f, Math.min(1f, value));
    }
}
