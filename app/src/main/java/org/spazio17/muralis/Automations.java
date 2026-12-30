/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class Automations {
    private Automations() {
    }

    static final class Event {
        final String id;
        final String label;
        final String levelUnit;
        final boolean holds;
        final boolean matches;
        final boolean oneShot;
        final boolean changes;
        final String stateLabel;

        Event(String id, String label, String levelUnit, boolean holds, boolean tag) {
            this(id, label, levelUnit, holds, tag, tag, false, label);
        }

        private Event(String id, String label, String levelUnit, boolean holds, boolean matches,
                boolean oneShot, boolean changes, String stateLabel) {
            this.id = id;
            this.label = label;
            this.levelUnit = levelUnit;
            this.holds = holds;
            this.matches = matches;
            this.oneShot = oneShot;
            this.changes = changes;
            this.stateLabel = stateLabel;
        }

        static Event text(String id, String label) {
            return new Event(id, label, null, true, true, false, false, label);
        }

        static Event changes(String id, String label) {
            return new Event(id, label, null, false, false, false, true, label);
        }

        Event withState(String state) {
            return new Event(id, label, levelUnit, holds, matches, oneShot, changes, state);
        }
    }

    static final class Action {
        final String id;
        final String label;
        final String argumentLabel;

        Action(String id, String label, String argumentLabel) {
            this.id = id;
            this.label = label;
            this.argumentLabel = argumentLabel;
        }
    }

    static final Map<String, List<Event>> EVENTS = events();

    private static Map<String, List<Event>> events() {
        Map<String, List<Event>> map = new LinkedHashMap<>();
        map.put("proximity", Arrays.asList(
                new Event("near", "Something near", null, false, false).withState("Something near"),
                new Event("far", "Nothing near", null, false, false).withState("Nothing near")));
        map.put("illuminance", Arrays.asList(
                new Event("darker", "Darker than", "lx", true, false),
                new Event("brighter", "Brighter than", "lx", false, false)));
        map.put("device_movement", Arrays.asList(
                new Event("picked_up", "Picked up", null, false, false).withState("Being moved"),
                new Event("still", "Still again", null, false, false).withState("Still")));
        map.put(BEACONS, Arrays.asList(
                new Event("in_reach", "Comes in reach", null, false, false)
                        .withState("In reach"),
                new Event("out_of_reach", "Goes out of reach", null, false, false)
                        .withState("Not in reach")));
        map.put("nfc_tag", Collections.singletonList(
                new Event("tag", "A tag is read", null, false, true)));
        map.put("media_playing", Arrays.asList(
                new Event("playing", "Sound starts playing", null, false, false)
                        .withState("Sound playing"),
                new Event("stopped", "Sound stops", null, false, false)
                        .withState("No sound playing")));
        map.put("camera_motion", Arrays.asList(
                new Event("motion", "Motion in front of the panel", null, false, false),
                new Event("no_motion", "Nothing moving", null, true, false)));
        map.put("sound_level", Collections.singletonList(
                new Event("louder", "Louder than", "%", false, false)));
        map.put("display", Arrays.asList(
                new Event("on", "Display switched on", null, false, false)
                        .withState("Display on"),
                new Event("off", "Display switched off", null, false, false)
                        .withState("Display off")));
        map.put("ambient", Arrays.asList(
                new Event("started", "Ambient started", null, false, false)
                        .withState("Ambient showing"),
                new Event("ended", "Ambient ended", null, false, false)
                        .withState("Ambient not showing")));
        map.put("battery", Arrays.asList(
                new Event("below", "Battery below", "%", false, false),
                new Event("above", "Battery above", "%", false, false),
                new Event("plugged", "Charger plugged in", null, false, false),
                new Event("unplugged", "Charger unplugged", null, false, false)));
        map.put("network", Arrays.asList(
                new Event("connected", "Network connected", null, false, false),
                new Event("lost", "Network lost", null, false, false).withState("No network")));
        map.put("processor", Collections.singletonList(
                new Event("hotter", "Hotter than", "°C", false, false)));
        map.put(CAMERAS, Collections.singletonList(
                new Event("triggered", "A camera is triggered", null, false, true)));
        map.put(TIME, Collections.singletonList(
                new Event("at", "At", TIME_UNIT, false, false)));
        return Collections.unmodifiableMap(map);
    }

    static final String WAIT = "wait";

    static final List<Action> ACTIONS = Collections.unmodifiableList(Arrays.asList(
            new Action("display_on", "Display on", null),
            new Action("display_off", "Display off", null),
            new Action("dashboard", "Open dashboard", null),
            new Action("ambient", "Start Ambient", null),
            new Action("play_sound", "Play a sound", "Sound address"),
            new Action("say", "Say a sentence", "Sentence"),
            new Action("reload", "Reload dashboard", null),
            new Action("light_on", "Status light on", "Colour (r,g,b)"),
            new Action("light_off", "Status light off", null),
            new Action("open_page", "Open a page", "Address"),
            new Action("brightness", "Set brightness", "Percent"),
            new Action("ambient_mode", "Ambient mode", "Mode"),
            new Action("mqtt_publish", "Publish an MQTT message", "Topic and message"),
            new Action("call_url", "Call an address", "Address, called with GET"),
            new Action("alert", "Send an alert", "Alert"),
            new Action("popup", "Show a pop-up", "Message"),
            new Action("camera", "Show a camera", "Camera or group"),
            new Action(WAIT, "Wait", null)));

    static final String BEACONS = "bluetooth_beacons";
    static final String ANY_BEACON = "Any beacon (the first in, the last out)";
    static final String BEACON_ID_SHAPE = "[0-9a-f-]{36}:\\d{1,5}:\\d{1,5}";

    static final String CAMERAS = "cameras";
    static final String CAMERAS_NAME = "A camera";

    static final String SHOW_POPUP = "popup";
    static final String SHOW_FULLSCREEN = "fullscreen";
    static final int DEFAULT_COOLDOWN = 60;
    static final int MAX_COOLDOWN = 3600;

    static boolean shows(String action) {
        return "popup".equals(action) || "camera".equals(action);
    }

    static boolean waits(String action) {
        return WAIT.equals(action);
    }

    static boolean conditionEvent(Event event) {
        return !event.oneShot && !event.changes && !TIME_UNIT.equals(event.levelUnit);
    }

    static boolean cools(Event event) {
        return event.oneShot || event.changes;
    }

    static int defaultCooldown(Event event) {
        return event != null && event.changes ? 0 : DEFAULT_COOLDOWN;
    }

    static final String TIME = "time";
    static final String TIME_NAME = "Time of day";
    static final String TIME_UNIT = "time";

    static Event event(String sensor, String id) {
        List<Event> list = events(sensor);
        if (list == null) {
            return null;
        }
        for (Event event : list) {
            if (event.id.equals(id)) {
                return event;
            }
        }
        return null;
    }

    static List<Event> events(String sensor) {
        List<Event> own = EVENTS.get(sensor);
        if (own != null || !Integrations.isSensorId(sensor)) {
            return own;
        }
        Integrations.ValueSpec spec = Integrations.lookup.valueOf(sensor);
        return spec == null ? null : Integrations.events(spec);
    }

    static Action action(String id) {
        for (Action action : ACTIONS) {
            if (action.id.equals(id)) {
                return action;
            }
        }
        return null;
    }

    static final class Step {
        String action = "";
        String argument = "";
        int seconds = Popup.DEFAULT_SECONDS;
        boolean chime;
        String show = SHOW_POPUP;

        Step copy() {
            Step other = new Step();
            other.action = action;
            other.argument = argument;
            other.seconds = seconds;
            other.chime = chime;
            other.show = show;
            return other;
        }
    }

    static final class When {
        String sensor = "";
        String event = "";
        double level = Double.NaN;
        int minutes;
        String match = "";
        int cooldown = DEFAULT_COOLDOWN;
        final List<Step> then = new ArrayList<>();

        When copy() {
            When other = new When();
            other.sensor = sensor;
            other.event = event;
            other.level = level;
            other.minutes = minutes;
            other.match = match;
            other.cooldown = cooldown;
            for (Step step : then) {
                other.then.add(step.copy());
            }
            return other;
        }

        boolean sameTrigger(When other) {
            return sensor.equals(other.sensor) && event.equals(other.event)
                    && (Double.isNaN(level) ? Double.isNaN(other.level) : level == other.level)
                    && minutes == other.minutes && match.equals(other.match)
                    && cooldown == other.cooldown;
        }
    }

    static final class Condition {
        String sensor = "";
        String state = "";
        double level = Double.NaN;
        String match = "";
        int from = -1;
        int to = -1;
        int days = ALL_DAYS;

        Condition copy() {
            Condition other = new Condition();
            other.sensor = sensor;
            other.state = state;
            other.level = level;
            other.match = match;
            other.from = from;
            other.to = to;
            other.days = days;
            return other;
        }

        boolean timed() {
            return from >= 0 && to >= 0;
        }
    }

    static final class Rule {
        String id = "";
        String name = "";
        boolean enabled = true;
        long changedAt;
        final List<When> whens = new ArrayList<>();
        final List<Condition> conditions = new ArrayList<>();
        boolean anyCondition;

        Rule copy() {
            Rule other = new Rule();
            other.id = id;
            other.name = name;
            other.enabled = enabled;
            other.changedAt = changedAt;
            for (When when : whens) {
                other.whens.add(when.copy());
            }
            for (Condition condition : conditions) {
                other.conditions.add(condition.copy());
            }
            other.anyCondition = anyCondition;
            return other;
        }

        Set<String> sensors() {
            Set<String> sensors = new LinkedHashSet<>();
            for (When when : whens) {
                sensors.add(when.sensor);
            }
            for (Condition condition : conditions) {
                sensors.add(condition.sensor);
            }
            return sensors;
        }
    }

    static When firstWhen(Rule rule) {
        if (rule.whens.isEmpty()) {
            rule.whens.add(new When());
        }
        return rule.whens.get(0);
    }

    static Step firstStep(When when) {
        if (when.then.isEmpty()) {
            when.then.add(new Step());
        }
        return when.then.get(0);
    }

    static boolean applyOp(Rule rule, String op) {
        String[] parts = op == null ? new String[0] : op.split(":", -1);
        int[] at = new int[parts.length == 0 ? 0 : parts.length - 1];
        try {
            for (int index = 0; index < at.length; index++) {
                at[index] = Integer.parseInt(parts[index + 1]);
            }
        } catch (NumberFormatException notAnIndex) {
            return false;
        }
        String name = parts.length == 0 ? "" : parts[0];
        switch (name + "/" + at.length) {
            case "add_when/0":
                if (rule.whens.size() >= MAX_WHENS || stepCount(rule) >= MAX_STEPS) {
                    return false;
                }
                When when = new When();
                when.then.add(new Step());
                rule.whens.add(when);
                return true;
            case "remove_when/1":
                if (rule.whens.size() < 2 || !within(rule.whens, at[0])) {
                    return false;
                }
                rule.whens.remove(at[0]);
                return true;
            case "add_action/1":
                if (!within(rule.whens, at[0])
                        || rule.whens.get(at[0]).then.size() >= MAX_STEPS_PER_WHEN
                        || stepCount(rule) >= MAX_STEPS) {
                    return false;
                }
                rule.whens.get(at[0]).then.add(new Step());
                return true;
            case "remove_action/2":
            case "up/2":
            case "down/2": {
                if (!within(rule.whens, at[0]) || !within(rule.whens.get(at[0]).then, at[1])) {
                    return false;
                }
                List<Step> then = rule.whens.get(at[0]).then;
                int step = at[1];
                if (name.equals("remove_action")) {
                    if (then.size() < 2) {
                        return false;
                    }
                    then.remove(step);
                    return true;
                }
                int other = name.equals("up") ? step - 1 : step + 1;
                if (!within(then, other)) {
                    return false;
                }
                Collections.swap(then, step, other);
                return true;
            }
            case "add_condition/0":
                if (rule.conditions.size() >= MAX_CONDITIONS) {
                    return false;
                }
                Condition condition = new Condition();
                condition.sensor = TIME;
                rule.conditions.add(condition);
                return true;
            case "remove_condition/1":
                if (!within(rule.conditions, at[0])) {
                    return false;
                }
                rule.conditions.remove(at[0]);
                return true;
            default:
                return false;
        }
    }

    private static boolean within(List<?> list, int index) {
        return index >= 0 && index < list.size();
    }

    static int stepCount(Rule rule) {
        int steps = 0;
        for (When when : rule.whens) {
            steps += when.then.size();
        }
        return steps;
    }

    /** The shipped "wake" and older six-letter ids fit it too. */
    static final String ID_SHAPE = "[a-z0-9]{1,24}";

    static final int MAX_RULES = 64;
    static final int MAX_NAME = 60;
    static final int MAX_ARGUMENT = 500;
    static final int MAX_MINUTES = 24 * 60;
    static final int MAX_WHENS = 6;
    static final int MAX_STEPS_PER_WHEN = 10;
    static final int MAX_STEPS = 20;
    static final int MAX_CONDITIONS = 6;
    static final int MIN_WAIT = 1;
    static final int MAX_WAIT = 3600;
    static final int MAX_STORED_CHARS = 200_000;
    static final long LATE_MS = 30_000;
    static final int ALL_DAYS = 0x7F;

    static List<Rule> defaults() {
        Rule wake = new Rule();
        wake.id = "wake";
        wake.name = "Wake by hand";
        When when = new When();
        when.sensor = "proximity";
        when.event = "near";
        Step step = new Step();
        step.action = "display_on";
        when.then.add(step);
        wake.whens.add(when);
        List<Rule> list = new ArrayList<>();
        list.add(wake);
        return list;
    }

    static List<Rule> parse(String json) {
        if (json == null) {
            return defaults();
        }
        List<Rule> rules = new ArrayList<>();
        try {
            JSONArray array = new JSONArray(json);
            for (int index = 0; index < array.length() && rules.size() < MAX_RULES; index++) {
                JSONObject one = array.optJSONObject(index);
                if (one == null) {
                    continue;
                }
                Rule rule = parseRule(one);
                if (!rule.id.isEmpty()) {
                    rules.add(rule);
                }
            }
        } catch (JSONException malformed) {
            return new ArrayList<>();
        }
        return rules;
    }

    /**
     * The older flat shape (one sensor, one action, a window) is read as one When with one action
     * and a time condition every day.
     */
    static Rule parseRule(JSONObject one) {
        Rule rule = new Rule();
        rule.id = one.optString("id", "");
        rule.name = one.optString("name", "");
        rule.enabled = one.optBoolean("enabled", true);
        rule.changedAt = one.optLong("changed_at", 0);
        if (one.has("sensor") && !one.has("when")) {
            parseFlat(one, rule);
            return rule;
        }
        JSONArray whens = one.optJSONArray("when");
        for (int index = 0; whens != null && index < whens.length(); index++) {
            JSONObject entry = whens.optJSONObject(index);
            if (entry != null) {
                rule.whens.add(parseWhen(entry));
            }
        }
        JSONArray conditions = one.optJSONArray("if");
        for (int index = 0; conditions != null && index < conditions.length(); index++) {
            JSONObject entry = conditions.optJSONObject(index);
            if (entry != null) {
                rule.conditions.add(parseCondition(entry));
            }
        }
        rule.anyCondition = one.optBoolean("if_any", false);
        return rule;
    }

    private static void parseFlat(JSONObject one, Rule rule) {
        When when = new When();
        when.sensor = one.optString("sensor", "");
        when.event = one.optString("event", "");
        when.level = one.has("level") ? one.optDouble("level", Double.NaN) : Double.NaN;
        when.minutes = one.optInt("minutes", 0);
        when.match = one.optString("match", "");
        // A rule stored before the field existed runs every time.
        when.cooldown = one.optInt("cooldown", 0);
        Step step = new Step();
        step.action = one.optString("action", "");
        step.argument = one.optString("argument", "");
        step.seconds = one.optInt("seconds", Popup.DEFAULT_SECONDS);
        step.chime = one.optBoolean("chime", false);
        step.show = one.optString("show", SHOW_POPUP);
        when.then.add(step);
        rule.whens.add(when);
        int from = one.optInt("only_from", -1);
        int to = one.optInt("only_to", -1);
        if (from >= 0 && to >= 0) {
            Condition window = new Condition();
            window.sensor = TIME;
            window.from = from;
            window.to = to;
            rule.conditions.add(window);
        }
    }

    private static When parseWhen(JSONObject one) {
        When when = new When();
        when.sensor = one.optString("sensor", "");
        when.event = one.optString("event", "");
        when.level = one.has("level") ? one.optDouble("level", Double.NaN) : Double.NaN;
        when.minutes = one.optInt("minutes", 0);
        when.match = one.optString("match", "");
        when.cooldown = one.has("cooldown") ? one.optInt("cooldown", 0)
                : defaultCooldown(event(when.sensor, when.event));
        JSONArray steps = one.optJSONArray("then");
        for (int index = 0; steps != null && index < steps.length(); index++) {
            JSONObject entry = steps.optJSONObject(index);
            if (entry == null) {
                continue;
            }
            Step step = new Step();
            step.action = entry.optString("action", "");
            step.argument = entry.optString("argument", "");
            step.seconds = entry.optInt("seconds", Popup.DEFAULT_SECONDS);
            step.chime = entry.optBoolean("chime", false);
            step.show = entry.optString("show", SHOW_POPUP);
            when.then.add(step);
        }
        return when;
    }

    private static Condition parseCondition(JSONObject one) {
        Condition condition = new Condition();
        condition.sensor = one.optString("sensor", "");
        condition.state = one.optString("state", "");
        condition.level = one.has("level") ? one.optDouble("level", Double.NaN) : Double.NaN;
        condition.match = one.optString("match", "");
        condition.from = one.optInt("from", -1);
        condition.to = one.optInt("to", -1);
        JSONArray days = one.optJSONArray("days");
        if (days != null) {
            condition.days = 0;
            for (int index = 0; index < days.length(); index++) {
                int day = days.optInt(index, 0);
                if (day >= 1 && day <= 7) {
                    condition.days |= 1 << (day - 1);
                }
            }
        }
        return condition;
    }

    static String store(List<Rule> rules) {
        return toJson(rules).toString();
    }

    static JSONArray toJson(List<Rule> rules) {
        JSONArray array = new JSONArray();
        try {
            for (Rule rule : rules) {
                array.put(toJson(rule));
            }
        } catch (JSONException impossible) {
        }
        return array;
    }

    private static JSONObject toJson(Rule rule) throws JSONException {
        JSONObject one = new JSONObject();
        one.put("id", rule.id);
        one.put("name", rule.name);
        one.put("enabled", rule.enabled);
        one.put("changed_at", rule.changedAt);
        JSONArray whens = new JSONArray();
        for (When when : rule.whens) {
            JSONObject entry = new JSONObject();
            entry.put("sensor", when.sensor);
            entry.put("event", when.event);
            if (!Double.isNaN(when.level)) {
                entry.put("level", when.level);
            }
            entry.put("minutes", when.minutes);
            entry.put("match", when.match);
            entry.put("cooldown", when.cooldown);
            JSONArray steps = new JSONArray();
            for (Step step : when.then) {
                steps.put(toJson(step));
            }
            entry.put("then", steps);
            whens.put(entry);
        }
        one.put("when", whens);
        JSONArray conditions = new JSONArray();
        for (Condition condition : rule.conditions) {
            conditions.put(toJson(condition));
        }
        one.put("if", conditions);
        one.put("if_any", rule.anyCondition);
        return one;
    }

    private static JSONObject toJson(Step step) throws JSONException {
        JSONObject entry = new JSONObject();
        entry.put("action", step.action);
        Action action = action(step.action);
        // An action this version does not know keeps what it carried.
        if (action == null ? !step.argument.isEmpty() : action.argumentLabel != null) {
            entry.put("argument", step.argument);
        }
        if (action == null || shows(step.action) || waits(step.action)) {
            entry.put("seconds", step.seconds);
        }
        if (action == null || shows(step.action)) {
            entry.put("chime", step.chime);
        }
        if (action == null || "camera".equals(step.action)) {
            entry.put("show", step.show);
        }
        return entry;
    }

    private static JSONObject toJson(Condition condition) throws JSONException {
        JSONObject entry = new JSONObject();
        entry.put("sensor", condition.sensor);
        if (TIME.equals(condition.sensor)) {
            if (condition.from >= 0) {
                entry.put("from", condition.from);
            }
            if (condition.to >= 0) {
                entry.put("to", condition.to);
            }
            JSONArray days = new JSONArray();
            for (int day = 1; day <= 7; day++) {
                if ((condition.days & 1 << (day - 1)) != 0) {
                    days.put(day);
                }
            }
            entry.put("days", days);
            return entry;
        }
        entry.put("state", condition.state);
        if (!Double.isNaN(condition.level)) {
            entry.put("level", condition.level);
        }
        if (!condition.match.isEmpty()) {
            entry.put("match", condition.match);
        }
        return entry;
    }

    static JSONArray statusJson(List<Rule> rules) {
        JSONArray array = new JSONArray();
        try {
            for (Rule rule : rules) {
                JSONObject one = new JSONObject();
                one.put("id", rule.id);
                one.put("name", rule.name);
                one.put("enabled", rule.enabled);
                one.put("sentence", sentence(rule));
                JSONArray sensors = new JSONArray();
                for (String sensor : rule.sensors()) {
                    sensors.put(sensor);
                }
                one.put("sensors", sensors);
                one.put("digest", Integer.toHexString(baseline(rule).hashCode()));
                array.put(one);
            }
        } catch (JSONException impossible) {
        }
        return array;
    }

    static String validate(Rule rule, Map<String, String> sensorNames) {
        // The id is written into the pages' ids and links, the discovery templates and a
        // comma-joined list, so only newId's shape passes.
        if (!rule.id.isEmpty() && !rule.id.matches(ID_SHAPE)) {
            return "the id may only use lowercase letters and digits, 24 at most";
        }
        if (rule.whens.isEmpty()) {
            return "add a When";
        }
        if (rule.whens.size() > MAX_WHENS) {
            return "at most " + MAX_WHENS + " Whens";
        }
        int steps = 0;
        for (int index = 0; index < rule.whens.size(); index++) {
            When when = rule.whens.get(index);
            String where = rule.whens.size() > 1 ? "when " + (index + 1) : "";
            String problem = checkWhen(when, sensorNames);
            if (problem != null) {
                return prefixed(where, problem);
            }
            if (when.then.isEmpty()) {
                return prefixed(where, "add an action");
            }
            if (when.then.size() > MAX_STEPS_PER_WHEN) {
                return prefixed(where, "a When has at most " + MAX_STEPS_PER_WHEN + " actions");
            }
            steps += when.then.size();
            if (steps > MAX_STEPS) {
                return "at most " + MAX_STEPS + " actions in one automation";
            }
            for (int step = 0; step < when.then.size(); step++) {
                String place = when.then.size() > 1
                        ? (where.isEmpty() ? "" : where + ", ") + "action " + (step + 1) : where;
                problem = checkStep(when.then.get(step), sensorNames);
                if (problem == null && waits(when.then.get(step).action)
                        && step == when.then.size() - 1) {
                    problem = "a wait needs an action after the wait";
                }
                if (problem != null) {
                    return prefixed(place, problem);
                }
            }
        }
        if (rule.conditions.size() > MAX_CONDITIONS) {
            return "at most " + MAX_CONDITIONS + " conditions";
        }
        for (int index = 0; index < rule.conditions.size(); index++) {
            String problem = checkCondition(rule.conditions.get(index), sensorNames);
            if (problem != null) {
                return prefixed(rule.conditions.size() > 1 ? "if " + (index + 1) : "",
                        problem);
            }
        }
        // An If on a When's own sensor is checked against the very reading that started the When,
        // so one that contradicts it makes that When dead.
        for (int whenIndex = 0; whenIndex < rule.whens.size(); whenIndex++) {
            for (int index = 0; index < rule.conditions.size(); index++) {
                if (neverTogether(rule.whens.get(whenIndex), rule.conditions.get(index))) {
                    return (rule.conditions.size() > 1 ? "if " + (index + 1) : "the If")
                            + " can never hold when "
                            + (rule.whens.size() > 1 ? "when " + (whenIndex + 1) : "this When")
                            + " starts";
                }
            }
        }
        // The name is logged on every run: an embedded newline would forge a log line.
        rule.name = rule.name.replaceAll("\\p{Cntrl}", " ").trim();
        if (rule.name.isEmpty()) {
            rule.name = shortened(sentence(rule, sensorNames), MAX_NAME - 1);
        }
        if (rule.name.codePointCount(0, rule.name.length()) > MAX_NAME) {
            return "the name is too long, " + MAX_NAME + " characters at most";
        }
        return null;
    }

    /**
     * Tried on samples that cover every region the two levels cut the numbers into, both flags and
     * the texts named.
     */
    static boolean neverTogether(When when, Condition condition) {
        Event event = event(when.sensor, when.event);
        if (!when.sensor.equals(condition.sensor) || event == null || !conditionEvent(event)) {
            return false;
        }
        List<Double> numbers = new ArrayList<>(Arrays.asList(-1.0, 0.0, 1.0));
        for (double level : new double[] {when.level, condition.level}) {
            if (!Double.isNaN(level)) {
                numbers.addAll(Arrays.asList(level - 1, level, level + 1));
            }
        }
        if (!Double.isNaN(when.level) && !Double.isNaN(condition.level)) {
            numbers.add((when.level + condition.level) / 2);
        }
        List<String> texts = Arrays.asList(null, when.match, condition.match, "\u0000");
        for (Boolean flag : new Boolean[] {null, true, false}) {
            for (double number : numbers) {
                for (String text : texts) {
                    Sample sample = new Sample(number, flag, number, text);
                    if (Boolean.TRUE.equals(holds(when, sample))
                            && Boolean.TRUE.equals(holds(condition, sample))) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private static String prefixed(String where, String problem) {
        return where.isEmpty() ? problem : where + ": " + problem;
    }

    private static String checkWhen(When when, Map<String, String> sensorNames) {
        if (when.sensor.isEmpty() || !sensorNames.containsKey(when.sensor)) {
            return "choose a sensor";
        }
        Event event = event(when.sensor, when.event);
        if (event == null) {
            return "choose what the sensor should notice";
        }
        if (TIME_UNIT.equals(event.levelUnit)) {
            if (Double.isNaN(when.level) || when.level < 0 || when.level >= 24 * 60
                    || when.level != Math.rint(when.level)) {
                return "the time must be a time of day, 00:00 to 23:59";
            }
        } else if (event.levelUnit != null && !levelFits(when.sensor, when.level)) {
            return "the level must be a number";
        }
        if (event.levelUnit == null) {
            when.level = Double.NaN;
        }
        if (!event.holds) {
            when.minutes = 0;
        } else if (when.minutes < 0 || when.minutes > MAX_MINUTES) {
            return "the minutes must be between 0 and " + MAX_MINUTES;
        }
        when.match = when.match.replaceAll("\\p{Cntrl}", "").trim();
        if (when.match.length() > 64) {
            return event.oneShot ? "the tag id is too long" : "the text is too long";
        }
        if (BEACONS.equals(when.sensor)) {
            if (!when.match.isEmpty() && !when.match.matches(BEACON_ID_SHAPE)) {
                return "choose the beacon";
            }
        } else if (!event.matches) {
            when.match = "";
        }
        if (!cools(event)) {
            when.cooldown = 0;
        } else if (when.cooldown < 0 || when.cooldown > MAX_COOLDOWN) {
            return "\"not again within\" must be 0 to " + MAX_COOLDOWN + " seconds";
        }
        if (CAMERAS.equals(when.sensor) && when.match.isEmpty()) {
            return "choose the camera or group";
        }
        return null;
    }

    private static boolean levelFits(String sensor, double level) {
        return !Double.isNaN(level)
                && level >= (Integrations.isSensorId(sensor) ? -1_000_000 : 0)
                && level <= 1_000_000;
    }

    private static String checkStep(Step step, Map<String, String> sensorNames) {
        Action action = action(step.action);
        if (action == null) {
            return "choose what to do";
        }
        if (waits(action.id)) {
            if (step.seconds < MIN_WAIT || step.seconds > MAX_WAIT) {
                return "the wait must be " + MIN_WAIT + " to " + MAX_WAIT + " seconds";
            }
            step.chime = false;
        } else if (shows(action.id)) {
            if (step.seconds < 0 || step.seconds > Popup.MAX_SECONDS) {
                return "the time must be 0 to " + Popup.MAX_SECONDS + " seconds";
            }
        } else {
            step.seconds = Popup.DEFAULT_SECONDS;
            step.chime = false;
        }
        if (action.id.equals("camera")) {
            if (!SHOW_POPUP.equals(step.show) && !SHOW_FULLSCREEN.equals(step.show)) {
                return "show the camera as a pop-up or full screen";
            }
        } else {
            step.show = SHOW_POPUP;
        }
        if (action.argumentLabel == null) {
            step.argument = "";
            return null;
        }
        step.argument = step.argument.replaceAll("\\p{Cntrl}", " ").trim();
        if (step.argument.isEmpty() && !action.id.equals("light_on")) {
            return "the " + action.argumentLabel.toLowerCase(java.util.Locale.ROOT)
                    + " is missing";
        }
        if (step.argument.length() > MAX_ARGUMENT) {
            return "the " + action.argumentLabel.toLowerCase(java.util.Locale.ROOT)
                    + " is too long";
        }
        if (action.id.equals("play_sound") && !step.argument.startsWith("http://")
                && !step.argument.startsWith("https://")) {
            return "the sound address must start with http:// or https://";
        }
        String problem = checkArgument(action.id, step.argument);
        if (problem != null) {
            return problem;
        }
        if (action.id.equals("light_on") && !step.argument.isEmpty()) {
            Integer color = StatusLight.parseColor(step.argument);
            if (color == null) {
                return "the " + StatusLight.COLOR_RULE;
            }
            step.argument = StatusLight.formatColor(color);
        }
        return null;
    }

    private static String checkCondition(Condition condition, Map<String, String> sensorNames) {
        if (condition.sensor.isEmpty() || !TIME.equals(condition.sensor)
                && !sensorNames.containsKey(condition.sensor)) {
            return "choose a sensor for the condition";
        }
        if (TIME.equals(condition.sensor)) {
            condition.state = "";
            condition.level = Double.NaN;
            condition.match = "";
            if ((condition.from < 0) != (condition.to < 0)) {
                return "the times must be like 07:00";
            }
            if (condition.from < 0) {
                condition.from = -1;
                condition.to = -1;
            } else if (condition.from > 24 * 60 || condition.to > 24 * 60) {
                return "the time window is not a time of day";
            } else if (condition.from == condition.to) {
                return "the time window starts and ends at the same time";
            }
            if ((condition.days & ALL_DAYS) == 0) {
                return "choose at least one day";
            }
            condition.days &= ALL_DAYS;
            return null;
        }
        Event event = event(condition.sensor, condition.state);
        if (event == null || !conditionEvent(event)) {
            return "choose the state";
        }
        if (event.levelUnit != null && !levelFits(condition.sensor, condition.level)) {
            return "the level must be a number";
        }
        if (event.levelUnit == null) {
            condition.level = Double.NaN;
        }
        condition.match = condition.match.replaceAll("\\p{Cntrl}", "").trim();
        if (condition.match.length() > 64) {
            return "the text is too long";
        }
        if (BEACONS.equals(condition.sensor)) {
            if (!condition.match.isEmpty() && !condition.match.matches(BEACON_ID_SHAPE)) {
                return "choose the beacon";
            }
        } else if (!event.matches) {
            condition.match = "";
        }
        condition.from = -1;
        condition.to = -1;
        condition.days = ALL_DAYS;
        return null;
    }

    static String checkList(List<Rule> rules) {
        if (rules.size() > MAX_RULES) {
            return "at most " + MAX_RULES + " automations";
        }
        if (store(rules).length() > MAX_STORED_CHARS) {
            return "the automations are too long together: shorten or remove some";
        }
        return null;
    }

    static String checkArgument(String action, String argument) {
        switch (action) {
            case "open_page":
            case "call_url":
                return argument.startsWith("http://") || argument.startsWith("https://")
                        ? null : "the address must start with http:// or https://";
            case "alert":
                return argument.length() > 200 ? "the alert must be at most 200 characters"
                        : null;
            case "brightness":
                return argument.matches("\\d{1,3}") && Integer.parseInt(argument) <= 100
                        ? null : "the brightness must be a whole number from 0 to 100";
            case "ambient_mode":
                return ScreensaverPolicy.isMode(argument)
                        ? null : "the mode must be off, dim, film, url or pictures";
            case "mqtt_publish": {
                int space = argument.indexOf(' ');
                String topic = space < 0 ? argument : argument.substring(0, space);
                return topic.isEmpty() || topic.contains("#") || topic.contains("+")
                        || topic.startsWith("$") || space < 0
                        ? "the message must be a topic without wildcards, a space, then the text"
                        : null;
            }
            default:
                return null;
        }
    }

    static String sentence(Rule rule) {
        return sentence(rule, Collections.<String, String>emptyMap());
    }

    static String sentence(Rule rule, Map<String, String> sensorNames) {
        StringBuilder text = new StringBuilder();
        for (When when : rule.whens) {
            if (text.length() > 0) {
                text.append("; ");
            }
            text.append(sentence(when, sensorNames));
        }
        if (rule.conditions.size() == 1 && TIME.equals(rule.conditions.get(0).sensor)) {
            text.append(", if ").append(timeWords(rule.conditions.get(0)));
        } else if (!rule.conditions.isEmpty()) {
            int count = rule.conditions.size();
            text.append(", if ").append(count)
                    .append(count == 1 ? " condition holds" : " conditions hold");
        }
        return text.toString();
    }

    private static String sentence(When when, Map<String, String> sensorNames) {
        Event event = event(when.sensor, when.event);
        StringBuilder text = new StringBuilder();
        if (event == null) {
            text.append(sensorNames.containsKey(when.sensor) ? sensorNames.get(when.sensor)
                    : when.sensor);
        } else if (BEACONS.equals(when.sensor)) {
            boolean in = "in_reach".equals(when.event);
            String who = when.match.isEmpty() ? (in ? "The first beacon" : "The last beacon")
                    : beaconName(when.match, sensorNames);
            text.append(who).append(in ? " comes in reach" : " goes out of reach");
        } else {
            text.append(event.label);
            if (TIME_UNIT.equals(event.levelUnit) && !Double.isNaN(when.level)) {
                text.append(' ').append(clock((int) when.level));
            } else if (event.levelUnit != null && !Double.isNaN(when.level)) {
                text.append(' ').append(number(when.level));
                if (!event.levelUnit.isEmpty()) {
                    text.append(' ').append(event.levelUnit);
                }
            }
            if (event.holds && when.minutes > 0) {
                text.append(" for ").append(when.minutes).append(" min");
            }
            if (event.matches && !when.match.isEmpty()) {
                text.append(": ").append(when.match);
            }
        }
        if (!when.then.isEmpty()) {
            text.append(", then ").append(sentence(when.then.get(0)));
            if (when.then.size() > 1) {
                text.append(" and ").append(when.then.size() - 1).append(" more");
            }
        }
        if (event != null && cools(event) && when.cooldown > 0) {
            text.append(", not again within ").append(when.cooldown).append(" s");
        }
        return text.toString();
    }

    private static String sentence(Step step) {
        Action action = action(step.action);
        if (action == null) {
            return step.action;
        }
        if (waits(action.id)) {
            return "Wait " + step.seconds + " s";
        }
        StringBuilder text = new StringBuilder(action.label);
        if (action.argumentLabel != null && !step.argument.isEmpty()) {
            text.append(" \"").append(shortened(step.argument, 40)).append('"');
        }
        if (shows(action.id)) {
            if (action.id.equals("camera") && SHOW_FULLSCREEN.equals(step.show)) {
                text.append(" full screen");
            }
            text.append(step.seconds == 0 ? " until closed" : " for " + step.seconds + " s");
            if (step.chime) {
                text.append(" with a chime");
            }
        }
        return text.toString();
    }

    private static final String[] DAY_NAMES = {
            "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday"};

    static String timeWords(Condition condition) {
        if (!condition.timed()) {
            return dayWords(condition.days);
        }
        String window = clock(condition.from) + " to " + clock(condition.to);
        return (condition.days & ALL_DAYS) == ALL_DAYS ? window
                : window + ", " + dayWords(condition.days);
    }

    static String dayWords(int days) {
        if ((days & ALL_DAYS) == ALL_DAYS) {
            return "every day";
        }
        List<Integer> chosen = new ArrayList<>();
        for (int day = 0; day < 7; day++) {
            if ((days & 1 << day) != 0) {
                chosen.add(day);
            }
        }
        if (chosen.isEmpty()) {
            return "no day";
        }
        int first = chosen.get(0);
        int last = chosen.get(chosen.size() - 1);
        if (chosen.size() >= 3 && last - first + 1 == chosen.size()) {
            return DAY_NAMES[first] + " to " + DAY_NAMES[last];
        }
        StringBuilder text = new StringBuilder();
        for (int day : chosen) {
            text.append(text.length() == 0 ? "" : ", ").append(DAY_NAMES[day]);
        }
        return text.toString();
    }

    static String shortened(String text, int max) {
        if (text.codePointCount(0, text.length()) <= max) {
            return text;
        }
        return text.substring(0, text.offsetByCodePoints(0, max)) + "…";
    }

    /**
     * Everything but the switch, which can be flipped beside an open editor and must not block its
     * Save.
     */
    static String baseline(Rule stored) {
        Rule copy = stored.copy();
        copy.enabled = true;
        // The change time moves with the switch too.
        copy.changedAt = 0;
        return toJson(Collections.singletonList(copy)).toString();
    }

    static String number(double value) {
        return value == Math.rint(value) ? Long.toString((long) value) : Double.toString(value);
    }

    static String clock(int minutesOfDay) {
        return String.format(java.util.Locale.ROOT, "%02d:%02d", minutesOfDay / 60,
                minutesOfDay % 60);
    }

    static int minutesOf(String clock) {
        if (clock == null) {
            return -1;
        }
        String[] parts = clock.trim().split(":");
        if (parts.length != 2) {
            return -1;
        }
        try {
            int hours = Integer.parseInt(parts[0]);
            int minutes = Integer.parseInt(parts[1]);
            if (hours < 0 || hours > 24 || minutes < 0 || minutes > 59) {
                return -1;
            }
            return hours * 60 + minutes;
        } catch (NumberFormatException notATime) {
            return -1;
        }
    }

    /**
     * A window wraps past midnight, and its day is the day it started: Friday 23:00 to 06:00 covers
     * Saturday 02:00.
     */
    static boolean inWindow(Condition condition, int minuteOfDay, int isoDay) {
        int day = isoDay;
        if (condition.timed()) {
            if (condition.from <= condition.to) {
                if (minuteOfDay < condition.from || minuteOfDay >= condition.to) {
                    return false;
                }
            } else if (minuteOfDay < condition.to) {
                day = isoDay == 1 ? 7 : isoDay - 1;
            } else if (minuteOfDay < condition.from) {
                return false;
            }
        }
        return (condition.days & 1 << (day - 1)) != 0;
    }

    static final class Sample {
        final double number;
        final Boolean flag;
        final double extra;
        final String text;

        Sample(double number, Boolean flag, double extra) {
            this(number, flag, extra, null);
        }

        private Sample(double number, Boolean flag, double extra, String text) {
            this.number = number;
            this.flag = flag;
            this.extra = extra;
            this.text = text;
        }

        static Sample ofBeacons(int count, String ids) {
            return new Sample(count, null, Double.NaN, ids);
        }

        static Sample ofText(String text) {
            return new Sample(Double.NaN, null, Double.NaN, text);
        }

        static Sample of(boolean flag) {
            return new Sample(Double.NaN, flag, Double.NaN);
        }

        static Sample of(double number) {
            return new Sample(number, null, Double.NaN);
        }

        static Sample of(double number, boolean flag) {
            return new Sample(number, flag, Double.NaN);
        }
    }

    static Boolean holds(When when, Sample sample) {
        Event event = event(when.sensor, when.event);
        if (event == null || event.oneShot || event.changes) {
            return null;
        }
        return holds(when.event, when.level, when.match, sample);
    }

    static Boolean holds(Condition condition, Sample sample) {
        Event event = event(condition.sensor, condition.state);
        if (event == null || !conditionEvent(event)) {
            return null;
        }
        return holds(condition.state, condition.level, condition.match, sample);
    }

    private static boolean beaconInReach(String id, Sample sample) {
        if (id.isEmpty()) {
            return sample.number > 0;
        }
        return sample.text != null && Arrays.asList(sample.text.split("\n")).contains(id);
    }

    static String beaconName(String id, Map<String, String> names) {
        String name = names.get(id);
        return name == null || name.isEmpty() ? "Beacon " + id : name;
    }

    static Boolean holds(String event, double level, String match, Sample sample) {
        boolean flag = Boolean.TRUE.equals(sample.flag);
        boolean hasFlag = sample.flag != null;
        boolean hasNumber = !Double.isNaN(sample.number);
        switch (event) {
            case "near": case "picked_up": case "playing": case "motion": case "on":
            case "started": case "plugged": case "connected":
                return hasFlag ? flag : null;
            case "far": case "still": case "stopped": case "off": case "ended":
            case "unplugged": case "lost": case "no_motion":
                return hasFlag ? !flag : null;
            case "darker": case "below":
                return hasNumber ? sample.number < level : null;
            case "brighter": case "louder": case "above":
                return hasNumber ? sample.number > level : null;
            case "in_reach":
                return hasNumber ? beaconInReach(match, sample) : null;
            case "out_of_reach":
                return hasNumber ? !beaconInReach(match, sample) : null;
            case "hotter":
                return Double.isNaN(sample.extra) ? null : sample.extra > level;
            case "int_above":
                return hasNumber ? sample.number > level : null;
            case "int_below":
                return hasNumber ? sample.number < level : null;
            case "int_on":
                return hasFlag ? flag : null;
            case "int_off":
                return hasFlag ? !flag : null;
            case "int_becomes":
                return sample.text == null ? null : sample.text.equalsIgnoreCase(match);
            default:
                return null;
        }
    }

    private static boolean available(Sample sample) {
        return !Double.isNaN(sample.number) || sample.text != null;
    }

    interface Runner {
        void run(Rule rule, Step step);

        default void note(Rule rule, String why) {
        }
    }

    interface Scheduler {
        void after(long delayMs, Runnable task);
    }

    interface Clock {
        /** Monotonic, and keeps counting while the device sleeps. */
        long nowMs();

        int minuteOfDay();

        int isoDay();

        long epochDay();
    }

    /**
     * The first reading after a load only seeds the state, so a rule made while its condition
     * already holds does not fire on the spot.
     */
    static final class Engine {
        private static final class State {
            boolean seeded;
            boolean was;
            boolean fired;
            long trueSinceMs;
            long lastDay;
            boolean hasLast;
            double lastNumber = Double.NaN;
            String lastText;
        }

        private static final class Start {
            final Rule rule;
            final List<Integer> whens = new ArrayList<>();
            final long generation;
            final long atMs;

            Start(Rule rule, long generation, long atMs) {
                this.rule = rule;
                this.generation = generation;
                this.atMs = atMs;
            }
        }

        private final Runner runner;
        private final Scheduler scheduler;
        private final Clock clock;
        private List<Rule> rules = new ArrayList<>();
        private final Map<String, State> states = new HashMap<>();
        private final Map<String, Long> ranAt = new HashMap<>();
        private final Map<String, Sample> lastSamples = new HashMap<>();
        /**
         * A run asks before every action whether its number is still here, so a restart, an edit, a
         * switch off or a delete stops it, in a Wait or not.
         */
        private final Map<String, Long> running = new HashMap<>();
        private long generations;

        Engine(Runner runner, Scheduler scheduler, Clock clock) {
            this.runner = runner;
            this.scheduler = scheduler;
            this.clock = clock;
        }

        private static String key(Rule rule, int index) {
            return rule.id + "#" + index;
        }

        synchronized void rules(List<Rule> fresh) {
            // A When whose trigger changed is seeded again on its next sample, or "darker than 5
            // lx" edited to 50 lx would fire the moment it is saved.
            for (Rule rule : fresh) {
                Rule before = find(rules, rule.id);
                if (before == null) {
                    continue;
                }
                int most = Math.max(before.whens.size(), rule.whens.size());
                for (int index = 0; index < most; index++) {
                    if (index >= before.whens.size() || index >= rule.whens.size()
                            || !rule.whens.get(index).sameTrigger(before.whens.get(index))) {
                        states.remove(key(rule, index));
                        ranAt.remove(key(rule, index));
                    }
                }
                if (!rule.enabled || !baseline(before).equals(baseline(rule))) {
                    running.remove(rule.id);
                }
            }
            Set<String> keys = new HashSet<>();
            Set<String> ids = new HashSet<>();
            for (Rule rule : fresh) {
                ids.add(rule.id);
                for (int index = 0; index < rule.whens.size(); index++) {
                    keys.add(key(rule, index));
                }
            }
            states.keySet().retainAll(keys);
            ranAt.keySet().retainAll(keys);
            running.keySet().retainAll(ids);
            rules = new ArrayList<>(fresh);
        }

        synchronized List<Rule> rules() {
            return Collections.unmodifiableList(rules);
        }

        /**
         * Fires nothing, so the first event that changes the state fires and is not spent on the
         * seed.
         */
        synchronized void seed(String sensor, Sample sample) {
            lastSamples.put(sensor, sample);
            long now = clock.nowMs();
            for (Rule rule : rules) {
                for (int index = 0; index < rule.whens.size(); index++) {
                    When when = rule.whens.get(index);
                    Event event = Automations.event(when.sensor, when.event);
                    if (!when.sensor.equals(sensor) || event == null || event.oneShot) {
                        continue;
                    }
                    String key = key(rule, index);
                    State state = states.get(key);
                    if (event.changes) {
                        if ((state == null || !state.hasLast) && available(sample)) {
                            state = state == null ? new State() : state;
                            remember(state, sample);
                            states.put(key, state);
                        }
                        continue;
                    }
                    if (state != null && state.seeded) {
                        continue;
                    }
                    Boolean holds = Automations.holds(when, sample);
                    if (holds == null) {
                        continue;
                    }
                    state = new State();
                    state.seeded = true;
                    state.was = holds;
                    state.fired = holds;
                    state.trueSinceMs = now;
                    states.put(key, state);
                }
            }
        }

        synchronized void note(String sensor, Sample sample) {
            lastSamples.put(sensor, sample);
        }

        /**
         * A steady room sends no light event, so the minutes advance here. It takes no reading: an
         * older one after the callback's could fire a rule twice.
         */
        void tick() {
            for (Start start : due()) {
                launch(start);
            }
        }

        static final int LATE_MINUTES = 2;

        private synchronized List<Start> due() {
            long now = clock.nowMs();
            Map<String, Start> due = new LinkedHashMap<>();
            for (Rule rule : rules) {
                for (int index = 0; index < rule.whens.size(); index++) {
                    When when = rule.whens.get(index);
                    boolean ready = TIME.equals(when.sensor) ? dueAt(key(rule, index), when)
                            : heldLongEnough(states.get(key(rule, index)), when, now);
                    if (ready && allowed(rule)) {
                        join(due, rule, index, now);
                    }
                }
            }
            return new ArrayList<>(due.values());
        }

        private static boolean heldLongEnough(State state, When when, long now) {
            if (state == null || !state.seeded || !state.was || state.fired
                    || when.minutes <= 0 || now - state.trueSinceMs < when.minutes * 60_000L) {
                return false;
            }
            state.fired = true;
            return true;
        }

        /**
         * The first tick after a start counts a time already passed as run today, so a restart
         * never repeats a run; a day number that went back (the clock set right) seeds again.
         */
        private boolean dueAt(String key, When when) {
            if (Double.isNaN(when.level)) {
                return false;
            }
            long epochDay = clock.epochDay();
            int minuteOfDay = clock.minuteOfDay();
            int at = (int) when.level;
            State state = states.get(key);
            if (state == null || !state.seeded || epochDay < state.lastDay) {
                state = new State();
                state.seeded = true;
                state.lastDay = minuteOfDay >= at ? epochDay : epochDay - 1;
                states.put(key, state);
                return false;
            }
            if (epochDay > state.lastDay && minuteOfDay >= at) {
                state.lastDay = epochDay;
                return minuteOfDay - at <= LATE_MINUTES;
            }
            return false;
        }

        synchronized void reset(String sensor) {
            lastSamples.remove(sensor);
            for (Rule rule : rules) {
                for (int index = 0; index < rule.whens.size(); index++) {
                    if (rule.whens.get(index).sensor.equals(sensor)) {
                        states.remove(key(rule, index));
                    }
                }
            }
        }

        /**
         * Decided under the lock, run outside it: a slow action must not hold up the sensor
         * callbacks.
         */
        void sample(String sensor, Sample sample) {
            for (Start start : decide(sensor, sample)) {
                launch(start);
            }
        }

        private synchronized List<Start> decide(String sensor, Sample sample) {
            // Recorded before any condition is asked, so an If on this same sensor sees the reading
            // that starts the When, never the one before it.
            lastSamples.put(sensor, sample);
            long now = clock.nowMs();
            Map<String, Start> due = new LinkedHashMap<>();
            for (Rule rule : rules) {
                for (int index = 0; index < rule.whens.size(); index++) {
                    When when = rule.whens.get(index);
                    if (!when.sensor.equals(sensor)) {
                        continue;
                    }
                    Event event = Automations.event(when.sensor, when.event);
                    if (event == null || event.oneShot) {
                        continue;
                    }
                    String key = key(rule, index);
                    if (event.changes) {
                        if (changed(key, when, sample, now) && allowed(rule)) {
                            ranAt.put(key, now);
                            join(due, rule, index, now);
                        }
                        continue;
                    }
                    // The edge is spent whether or not the rule may run now (switched off, a
                    // condition not holding): a rule never runs later for what it missed.
                    if (edge(key, when, sample, now) && allowed(rule)) {
                        join(due, rule, index, now);
                    }
                }
            }
            return new ArrayList<>(due.values());
        }

        private boolean edge(String key, When when, Sample sample, long now) {
            Boolean holds = Automations.holds(when, sample);
            if (holds == null) {
                return false;
            }
            State state = states.get(key);
            if (state == null) {
                state = new State();
                states.put(key, state);
            }
            if (!state.seeded) {
                state.seeded = true;
                state.was = holds;
                state.fired = holds;
                state.trueSinceMs = now;
                return false;
            }
            if (!holds) {
                state.was = false;
                state.fired = false;
                return false;
            }
            if (!state.was) {
                state.was = true;
                state.trueSinceMs = now;
                state.fired = false;
            }
            if (state.fired
                    || when.minutes > 0 && now - state.trueSinceMs < when.minutes * 60_000L) {
                return false;
            }
            state.fired = true;
            return true;
        }

        /**
         * The last value moves on every reading, also one the "not again within" keeps from
         * running.
         */
        private boolean changed(String key, When when, Sample sample, long now) {
            if (!available(sample)) {
                return false;
            }
            State state = states.get(key);
            if (state == null) {
                state = new State();
                states.put(key, state);
            }
            if (!state.hasLast) {
                remember(state, sample);
                return false;
            }
            boolean differs = sample.text != null
                    ? state.lastText == null || !sample.text.equalsIgnoreCase(state.lastText)
                    : sample.number != state.lastNumber;
            remember(state, sample);
            if (!differs) {
                return false;
            }
            Long last = ranAt.get(key);
            return last == null || when.cooldown <= 0 || now - last >= when.cooldown * 1000L;
        }

        private static void remember(State state, Sample sample) {
            state.hasLast = true;
            state.lastNumber = sample.number;
            state.lastText = sample.text;
        }

        int[] event(String sensor, Set<String> ids) {
            int[] outcome = new int[2];
            for (Start start : dueFor(sensor, ids, outcome)) {
                launch(start);
            }
            return outcome;
        }

        private synchronized List<Start> dueFor(String sensor, Set<String> ids, int[] outcome) {
            long now = clock.nowMs();
            Map<String, Start> due = new LinkedHashMap<>();
            for (Rule rule : rules) {
                if (!rule.enabled) {
                    continue;
                }
                for (int index = 0; index < rule.whens.size(); index++) {
                    When when = rule.whens.get(index);
                    Event event = Automations.event(when.sensor, when.event);
                    if (!when.sensor.equals(sensor) || event == null || !event.oneShot) {
                        continue;
                    }
                    boolean named = when.match.isEmpty();
                    for (String id : ids) {
                        named |= when.match.equalsIgnoreCase(id);
                    }
                    if (!named || !conditionsHold(rule)) {
                        continue;
                    }
                    String key = key(rule, index);
                    Long last = ranAt.get(key);
                    if (last != null && when.cooldown > 0
                            && now - last < when.cooldown * 1000L) {
                        outcome[1]++;
                        continue;
                    }
                    ranAt.put(key, now);
                    outcome[0]++;
                    join(due, rule, index, now);
                }
            }
            return new ArrayList<>(due.values());
        }

        private boolean allowed(Rule rule) {
            return rule.enabled && conditionsHold(rule);
        }

        private boolean conditionsHold(Rule rule) {
            if (rule.conditions.isEmpty()) {
                return true;
            }
            for (Condition condition : rule.conditions) {
                boolean holds;
                if (TIME.equals(condition.sensor)) {
                    holds = inWindow(condition, clock.minuteOfDay(), clock.isoDay());
                } else {
                    Sample sample = lastSamples.get(condition.sensor);
                    holds = sample != null
                            && Boolean.TRUE.equals(Automations.holds(condition, sample));
                }
                if (holds == rule.anyCondition) {
                    return holds;
                }
            }
            return !rule.anyCondition;
        }

        /** Caller holds the lock. */
        private void join(Map<String, Start> pass, Rule rule, int when, long now) {
            Start start = pass.get(rule.id);
            if (start == null) {
                long generation = ++generations;
                running.put(rule.id, generation);
                start = new Start(rule, generation, now);
                pass.put(rule.id, start);
            }
            start.whens.add(when);
        }

        private void launch(Start start) {
            List<Integer> whens = new ArrayList<>(start.whens);
            scheduler.after(0, () -> {
                for (int when : whens) {
                    proceed(start.rule, start.generation, when, 0, start.atMs);
                }
            });
        }

        /**
         * Drops the rest when it comes too late: the panel slept through the Wait and never catches
         * up.
         */
        private void proceed(Rule rule, long generation, int whenIndex, int from, long dueAtMs) {
            boolean late;
            synchronized (this) {
                if (!Long.valueOf(generation).equals(running.get(rule.id))) {
                    return;
                }
                late = clock.nowMs() - dueAtMs > LATE_MS;
            }
            if (late) {
                runner.note(rule, "the rest dropped: the panel was asleep through the wait");
                return;
            }
            List<Step> steps = rule.whens.get(whenIndex).then;
            for (int index = from; index < steps.size(); index++) {
                synchronized (this) {
                    if (!Long.valueOf(generation).equals(running.get(rule.id))) {
                        return;
                    }
                }
                Step step = steps.get(index);
                if (waits(step.action)) {
                    long delay = step.seconds * 1000L;
                    long dueAt = clock.nowMs() + delay;
                    int next = index + 1;
                    scheduler.after(delay,
                            () -> proceed(rule, generation, whenIndex, next, dueAt));
                    return;
                }
                try {
                    runner.run(rule, step);
                } catch (RuntimeException failed) {
                    runner.note(rule, "action " + (index + 1) + " failed: " + failed);
                }
            }
            // The run number stays when a list ends: another list of the same run may still be in
            // its Wait.
        }
    }

    /**
     * The web save, the delete and a switch flipped from MQTT run on different threads, and two
     * load-modify-store passes at once would lose one of the changes.
     */
    static final Object STORE = new Object();

    /** About 59 bits: unique across the panels of a fleet too. */
    static String newId(List<Rule> existing) {
        java.util.Random random = new java.security.SecureRandom();
        while (true) {
            StringBuilder id = new StringBuilder();
            for (int index = 0; index < 12; index++) {
                id.append("abcdefghjkmnpqrstuvwxyz23456789".charAt(random.nextInt(31)));
            }
            boolean taken = false;
            for (Rule rule : existing) {
                if (rule.id.contentEquals(id)) {
                    taken = true;
                }
            }
            if (!taken) {
                return id.toString();
            }
        }
    }

    static final int MAX_DELETED = 100;

    static List<Rule> stamp(List<Rule> stored, List<Rule> next, long now) {
        for (Rule rule : next) {
            Rule before = find(stored, rule.id);
            rule.changedAt = before != null && sameRule(before, rule) ? before.changedAt : now;
        }
        return next;
    }

    private static boolean sameRule(Rule one, Rule other) {
        Rule a = one.copy();
        Rule b = other.copy();
        a.changedAt = 0;
        b.changedAt = 0;
        return toJson(Collections.singletonList(a)).toString()
                .equals(toJson(Collections.singletonList(b)).toString());
    }

    static String deleted(String storedMarkers, List<Rule> stored, List<Rule> next, long now) {
        JSONArray markers = new JSONArray();
        try {
            JSONArray old = storedMarkers == null || storedMarkers.isEmpty() ? new JSONArray()
                    : new JSONArray(storedMarkers);
            List<JSONObject> kept = new ArrayList<>();
            for (int index = 0; index < old.length(); index++) {
                JSONObject one = old.optJSONObject(index);
                if (one != null && find(next, one.optString("id", "")) == null) {
                    kept.add(one);
                }
            }
            for (Rule rule : stored) {
                if (find(next, rule.id) == null) {
                    JSONObject one = new JSONObject();
                    one.put("id", rule.id);
                    one.put("deleted_at", now);
                    kept.add(one);
                }
            }
            for (int index = Math.max(0, kept.size() - MAX_DELETED); index < kept.size(); index++) {
                markers.put(kept.get(index));
            }
        } catch (JSONException malformed) {
            return new JSONArray().toString();
        }
        return markers.toString();
    }

    static Rule find(List<Rule> rules, String id) {
        for (Rule rule : rules) {
            if (rule.id.equals(id)) {
                return rule;
            }
        }
        return null;
    }
}
