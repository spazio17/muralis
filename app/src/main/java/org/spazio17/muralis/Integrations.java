/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class Integrations {
    private Integrations() {
    }

    public enum Type { NUMBER, FLAG, TEXT, TIME }

    public enum Scope { SHARED, PANEL }

    public enum Kind { TEXT, URL, NUMBER, CHOICE }

    public static final int MAX_SETTING_LENGTH = 2048;

    public static final class Field {
        public final String id;
        public final String label;
        public final Scope scope;
        public final boolean secret;
        public final boolean required;
        public final Kind kind;
        public final List<String> options;
        public final String fallback;
        public final long min;
        public final long max;
        public final String hint;

        public Field(String id, String label, Scope scope, boolean secret, boolean required) {
            this(id, label, scope, secret, required, Kind.TEXT, Collections.emptyList(), "", 0, 0,
                    "");
        }

        public Field(String id, String label, Scope scope, boolean secret, boolean required, Kind kind,
                List<String> options, String fallback, long min, long max, String hint) {
            this.id = id;
            this.label = label;
            this.scope = scope;
            this.secret = secret;
            this.required = required;
            this.kind = kind;
            this.options = Collections.unmodifiableList(options);
            this.fallback = fallback;
            this.min = min;
            this.max = max;
            this.hint = hint;
        }

        String check(String value) {
            if (value.length() > MAX_SETTING_LENGTH) {
                return label + " is longer than " + MAX_SETTING_LENGTH + " characters";
            }
            if (value.isEmpty()) {
                return required && fallback.isEmpty() ? label + " is needed" : null;
            }
            switch (kind) {
                case URL:
                    if (!value.startsWith("http://") && !value.startsWith("https://")) {
                        return label + " must start with http:// or https://";
                    }
                    if (value.matches(".*[\\s\\p{Cntrl}].*")) {
                        return label + " must not contain spaces";
                    }
                    return null;
                case NUMBER:
                    if (!value.matches("-?\\d{1,12}")) {
                        return label + " must be a whole number";
                    }
                    long number = Long.parseLong(value);
                    return number < min || number > max
                            ? label + " must be between " + min + " and " + max : null;
                case CHOICE:
                    return options.contains(value) ? null
                            : label + " must be one of " + String.join(", ", options);
                default:
                    return value.matches(".*\\p{Cntrl}.*")
                            ? label + " must be one line of text" : null;
            }
        }
    }

    public static final class ValueSpec {
        public final String id;
        public final String label;
        public final Type type;
        public final String unit;

        public ValueSpec(String id, String label, Type type, String unit) {
            this.id = id;
            this.label = label;
            this.type = type;
            this.unit = unit;
        }
    }

    public static final class Definition {
        public final String id;
        public final String name;
        public final String edition;
        public final List<Field> fields;
        public final List<ValueSpec> values;
        public final long intervalMs;
        public final long floorMs;
        public final String summary;
        public final Source source;
        public final String capability;

        public Definition(String id, String name, String edition, List<Field> fields,
                List<ValueSpec> values, long intervalMs, long floorMs) {
            this(id, name, edition, "", fields, values, intervalMs, floorMs, null);
        }

        public Definition(String id, String name, String edition, String summary, List<Field> fields,
                List<ValueSpec> values, long intervalMs, long floorMs, Source source) {
            this(id, name, edition, summary, fields, values, intervalMs, floorMs, source, VALUES);
        }

        public Definition(String id, String name, String edition, String summary,
                List<Field> fields, List<ValueSpec> values, long intervalMs, long floorMs,
                Source source, String capability) {
            this.capability = capability;
            this.id = id;
            this.name = name;
            this.edition = edition;
            this.summary = summary;
            this.fields = Collections.unmodifiableList(fields);
            this.values = Collections.unmodifiableList(values);
            this.intervalMs = intervalMs;
            this.floorMs = floorMs;
            this.source = source;
        }

        public Field field(String fieldId) {
            for (Field field : fields) {
                if (field.id.equals(fieldId)) {
                    return field;
                }
            }
            return null;
        }

        public List<ValueSpec> valuesOf(Instance instance) {
            return source == null ? values : source.values(this, instance);
        }

        public long intervalOf(Instance instance) {
            String seconds = instance.setting(this, "interval_seconds");
            long ms = seconds.matches("\\d{1,9}") ? Long.parseLong(seconds) * 1000L : intervalMs;
            return Math.max(floorMs, ms);
        }

        public ValueSpec value(String valueId) {
            for (ValueSpec spec : values) {
                if (spec.id.equals(valueId)) {
                    return spec;
                }
            }
            return null;
        }
    }

    public static final class Value {
        public final Type type;
        public final boolean available;
        public final double number;
        public final Boolean flag;
        public final String text;
        public final Map<String, String> attributes;

        private Value(Type type, boolean available, double number, Boolean flag, String text,
                Map<String, String> attributes) {
            this.type = type;
            this.available = available;
            this.number = number;
            this.flag = flag;
            this.text = text;
            this.attributes = Collections.unmodifiableMap(new LinkedHashMap<>(attributes));
        }

        public static Value of(double number) {
            return new Value(Type.NUMBER, true, number, null, null, Collections.emptyMap());
        }

        public static Value of(boolean flag) {
            return new Value(Type.FLAG, true, Double.NaN, flag, null, Collections.emptyMap());
        }

        public static Value of(String text) {
            return new Value(Type.TEXT, true, Double.NaN, null, text, Collections.emptyMap());
        }

        public static Value at(long epochMs) {
            return new Value(Type.TIME, true, epochMs, null, null, Collections.emptyMap());
        }

        public static Value unavailable(Type type) {
            return new Value(type, false, Double.NaN, null, null, Collections.emptyMap());
        }

        public Value with(Map<String, String> details) {
            return new Value(type, available, number, flag, text, details);
        }

        /**
         * Empty while unavailable: no rule decides anything on it, so the state a rule last saw
         * stands.
         */
        Automations.Sample sample() {
            if (!available) {
                return new Automations.Sample(Double.NaN, null, Double.NaN);
            }
            switch (type) {
                case FLAG:
                    return Automations.Sample.of(flag);
                case TEXT:
                    return Automations.Sample.ofText(text);
                default:
                    return Automations.Sample.of(number);
            }
        }
    }

    /**
     * Secret settings live in SecretStore, never here, so this list can travel in the status and
     * the settings file.
     */
    public static final class Instance {
        public final String id;
        public final String definition;
        public final String name;
        public final boolean enabled;
        public final Map<String, String> settings;

        public Instance(String id, String definition, String name, boolean enabled,
                Map<String, String> settings) {
            this.id = id;
            this.definition = definition;
            this.name = name;
            this.enabled = enabled;
            this.settings = Collections.unmodifiableMap(new LinkedHashMap<>(settings));
        }

        public String setting(Definition definition, String fieldId) {
            String value = settings.getOrDefault(fieldId, "");
            Field field = definition.field(fieldId);
            return value.isEmpty() && field != null ? field.fallback : value;
        }

        Instance withEnabled(boolean on) {
            return new Instance(id, definition, name, on, settings);
        }
    }

    public static final String VALUES = "values";
    public static final String WEATHER = "weather";
    public static final String AGENDA = "agenda";

    public static volatile java.util.function.LongSupplier clock = System::currentTimeMillis;

    public static long now() {
        return clock.getAsLong();
    }

    /**
     * Never the platform's own message, which names internal classes and can carry the address with
     * its key.
     */
    public static String why(java.io.IOException failed) {
        if (failed instanceof PlainFailure) {
            return " (" + failed.getMessage() + ")";
        }
        if (failed instanceof java.net.MalformedURLException) {
            return " (the address is not valid)";
        }
        if (failed instanceof java.net.SocketTimeoutException) {
            return " (no answer in time)";
        }
        if (failed instanceof java.net.UnknownHostException) {
            return " (that name is not found on the network)";
        }
        if (failed instanceof java.net.ConnectException
                || failed instanceof java.net.NoRouteToHostException) {
            return " (nothing answers at that address)";
        }
        if (failed instanceof javax.net.ssl.SSLException) {
            return " (the secure connection failed)";
        }
        return " (the connection broke off)";
    }

    static final class PlainFailure extends java.io.IOException {
        PlainFailure(String reason) {
            super(reason);
        }
    }

    static String secretName(String instance, String fieldId) {
        return "integration_" + instance + "_" + fieldId;
    }

    public static final class Result {
        public final Map<String, Value> values;
        public final String problem;
        public final long retryAfterMs;
        public final boolean credentialsRefused;

        private Result(Map<String, Value> values, String problem, long retryAfterMs,
                boolean credentialsRefused) {
            this.values = Collections.unmodifiableMap(new LinkedHashMap<>(values));
            this.problem = problem;
            this.retryAfterMs = retryAfterMs;
            this.credentialsRefused = credentialsRefused;
        }

        public static Result of(Map<String, Value> values) {
            return new Result(values, null, 0, false);
        }

        public static Result failed(String problem, long retryAfterMs) {
            return new Result(Collections.emptyMap(), problem, retryAfterMs, false);
        }

        public static Result refused(String problem) {
            return new Result(Collections.emptyMap(), problem, 0, true);
        }
    }

    public static final class Response {
        public final int status;
        public final String body;
        public final long retryAfterMs;

        public Response(int status, String body, long retryAfterMs) {
            this.status = status;
            this.body = body;
            this.retryAfterMs = retryAfterMs;
        }
    }

    /**
     * The only way a source reaches its service, so every integration has the same timeouts, size
     * cap and redirect checks.
     */
    public interface Http {
        Response get(String url, Map<String, String> headers) throws java.io.IOException;
    }

    public interface Source {
        default List<ValueSpec> values(Definition definition, Instance instance) {
            return definition.values;
        }

        default String check(Definition definition, Map<String, String> settings) {
            return null;
        }

        Result fetch(Definition definition, Instance instance, Map<String, String> secrets,
                Http http);
    }

    public static String check(Definition definition, Map<String, String> settings,
            java.util.Set<String> secretsKept) {
        for (Field field : definition.fields) {
            String value = settings.getOrDefault(field.id, "");
            if (field.secret && value.isEmpty() && secretsKept.contains(field.id)) {
                continue;
            }
            String problem = field.check(value);
            if (problem != null) {
                return problem;
            }
        }
        for (String key : settings.keySet()) {
            if (definition.field(key) == null) {
                return definition.name + " has no setting called " + key;
            }
        }
        return definition.source == null ? null : definition.source.check(definition, settings);
    }

    public static final int MAX_NAME_LENGTH = 40;
    public static final int MAX_INSTANCES = 30;

    public static String checkName(String name) {
        if (name.trim().isEmpty()) {
            return "the name is needed";
        }
        if (name.length() > MAX_NAME_LENGTH) {
            return "the name is longer than " + MAX_NAME_LENGTH + " characters";
        }
        return name.matches(".*\\p{Cntrl}.*") ? "the name must be one line" : null;
    }

    /**
     * An entry for a definition this app does not know, as another version wrote it, is kept and
     * left alone.
     */
    static List<Instance> parseInstances(String json) {
        List<Instance> instances = new java.util.ArrayList<>();
        if (json == null || json.isEmpty()) {
            return instances;
        }
        List<Object> array;
        try {
            array = TinyJson.array(TinyJson.parse(json));
        } catch (IllegalArgumentException unreadable) {
            return instances;
        }
        if (array == null) {
            return instances;
        }
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (Object entry : array) {
            Map<String, Object> one = TinyJson.object(entry);
            if (one == null) {
                continue;
            }
            String id = TinyJson.string(one, "id", "");
            String definition = TinyJson.string(one, "definition", "");
            if (!id.matches(INSTANCE_SHAPE) || definition.isEmpty() || !seen.add(id)) {
                continue;
            }
            Map<String, String> settings = new LinkedHashMap<>();
            Map<String, Object> stored = TinyJson.object(one.get("settings"));
            if (stored != null) {
                for (Map.Entry<String, Object> setting : stored.entrySet()) {
                    if (setting.getValue() instanceof String) {
                        settings.put(setting.getKey(), (String) setting.getValue());
                    }
                }
            }
            instances.add(new Instance(id, definition, TinyJson.string(one, "name", definition),
                    TinyJson.flag(one, "enabled", true), settings));
        }
        return instances;
    }

    static String storeInstances(List<Instance> instances) {
        List<Object> array = new java.util.ArrayList<>();
        for (Instance instance : instances) {
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("id", instance.id);
            one.put("definition", instance.definition);
            one.put("name", instance.name);
            one.put("enabled", instance.enabled);
            one.put("settings", new LinkedHashMap<String, Object>(instance.settings));
            array.add(one);
        }
        return TinyJson.write(array);
    }

    static String newInstanceId(String definition, java.util.Set<String> taken) {
        String stem = definition.replaceAll("[^a-z0-9]", "");
        stem = stem.substring(0, Math.min(stem.length(), 8));
        if (stem.isEmpty()) {
            stem = "int";
        }
        for (int n = 1; ; n++) {
            String id = stem + n;
            if (!taken.contains(id) && id.matches(INSTANCE_SHAPE)) {
                return id;
            }
        }
    }

    static final String INSTANCE_SHAPE = "[a-z0-9]{1,12}";
    static final String VALUE_SHAPE = "[a-z0-9_]{1,24}";
    private static final String PREFIX = "int_";

    static String sensorId(String instance, String valueId) {
        return PREFIX + instance + "_" + valueId;
    }

    static boolean isSensorId(String id) {
        return parseSensorId(id) != null;
    }

    /** The instance has no underscore, so the first one after the prefix ends it. */
    static String[] parseSensorId(String id) {
        if (id == null || !id.startsWith(PREFIX)) {
            return null;
        }
        String rest = id.substring(PREFIX.length());
        int cut = rest.indexOf('_');
        if (cut < 0) {
            return null;
        }
        String instance = rest.substring(0, cut);
        String value = rest.substring(cut + 1);
        return instance.matches(INSTANCE_SHAPE) && value.matches(VALUE_SHAPE)
                ? new String[] {instance, value} : null;
    }

    interface Lookup {
        ValueSpec valueOf(String sensorId);
    }

    static volatile Lookup lookup = sensorId -> null;

    public static final Map<String, Definition> DEFINITIONS = definitions(IntegrationRegistry.ALL);

    private static Map<String, Definition> definitions(Definition... all) {
        Map<String, Definition> byId = new LinkedHashMap<>();
        for (int index = 0; index < all.length; index++) {
            Definition definition = all[index];
            if (!definition.id.equals(IntegrationRegistry.IDS[index])
                    || byId.put(definition.id, definition) != null) {
                throw new IllegalStateException("integration " + definition.id
                        + " does not match its folder " + IntegrationRegistry.IDS[index]);
            }
        }
        return Collections.unmodifiableMap(byId);
    }

    static List<Automations.Event> events(ValueSpec spec) {
        switch (spec.type) {
            case NUMBER:
                return Arrays.asList(
                        new Automations.Event("int_above", "Rises above", spec.unit, true, false)
                                .withState("above"),
                        new Automations.Event("int_below", "Falls below", spec.unit, true, false)
                                .withState("below"),
                        Automations.Event.changes("int_changes", "Changes"));
            case FLAG:
                return Arrays.asList(
                        new Automations.Event("int_on", "Turns on", null, true, false)
                                .withState("on"),
                        new Automations.Event("int_off", "Turns off", null, true, false)
                                .withState("off"));
            case TEXT:
                return Arrays.asList(
                        Automations.Event.text("int_becomes", "Becomes").withState("is"),
                        Automations.Event.changes("int_changes", "Changes"));
            default:
                return Collections.emptyList();
        }
    }
}
