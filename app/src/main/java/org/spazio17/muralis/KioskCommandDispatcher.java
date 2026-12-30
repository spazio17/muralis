/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

final class KioskCommandDispatcher {
    private static final int MAX_URL_LENGTH = 2_048;
    /** MQTT's alphabet: the id becomes the topic prefix and every discovery unique_id. */
    private static final java.util.regex.Pattern DEVICE_ID =
            java.util.regex.Pattern.compile("[A-Za-z0-9._-]{1,64}");

    private KioskCommandDispatcher() {
    }

    enum ScreensaverSetting {
        MODE, START_AFTER_SECONDS, OFF_SECONDS, PICTURE_SECONDS, DIM_PERCENT, URL, TRANSITION,
        PICTURE_FIT, CREDIT_CORNER, ON_WAKE, SHUFFLE, ONE_PER_START, CREDIT
    }

    enum BrowserOption {
        USER_AGENT, TEXT_SIZE, PAGE_ZOOM, DARK, BACK_AFTER, PAGE_CAMERA, PAGE_MICROPHONE
    }

    static final class Result {
        final String status;
        final String detail;

        Result(String status, String detail) {
            this.status = status;
            this.detail = detail;
        }
    }

    static final class CommandArgs {
        static final CommandArgs EMPTY = new CommandArgs(-1, null, null, null);

        final int brightnessPercent;
        final String url;
        final Boolean enabled;
        final String value;
        final String beacon;

        CommandArgs(int brightnessPercent, String url) {
            this(brightnessPercent, url, null, null);
        }

        CommandArgs(int brightnessPercent, String url, Boolean enabled) {
            this(brightnessPercent, url, enabled, null);
        }

        CommandArgs(int brightnessPercent, String url, Boolean enabled, String value) {
            this(brightnessPercent, url, enabled, value, null);
        }

        CommandArgs(int brightnessPercent, String url, Boolean enabled, String value,
                String beacon) {
            this(brightnessPercent, url, enabled, value, beacon,
                    java.util.Collections.<String, String>emptyMap());
        }

        CommandArgs(int brightnessPercent, String url, Boolean enabled, String value,
                String beacon, java.util.Map<String, String> extra) {
            this.brightnessPercent = brightnessPercent;
            this.url = url;
            this.enabled = enabled;
            this.value = value;
            this.beacon = beacon;
            this.extra = extra;
        }

        final java.util.Map<String, String> extra;
    }

    interface Executor {
        void kioskStart();

        void kioskStop();

        void kioskReload();

        void kioskRestart();

        void displayWake();

        void displayVisualOff();

        String setBrightness(int percent);

        String setAutoBrightness(boolean enabled);

        boolean setOrientation(String value);

        boolean setDisplayOffMethod(String value);

        void setDashboardUrl(String url);

        String setDashboardCameras(String name);

        String setDashboardShows(String value);

        void openUrlOnce(String url);

        void showMainDashboard();

        void setWebAdminEnabled(boolean enabled);

        void setStatusLight(boolean on, Integer color, int percent);

        void showPopup(Popup.Request request);

        String cameraShow(String name, String show);

        String cameraTrigger(String name);

        String setBrowserOption(BrowserOption option, String value);

        String screensaverStart();

        void screensaverStop();

        String setScreensaverPlaylist(String name);

        void setScreensaverSetting(ScreensaverSetting setting, String value);

        String publishTelemetry();

        String setSensorEnabled(String id, boolean enabled);

        void setMediaVolume(int percent);

        String playAudio(String url);

        String say(String text);

        String setAutomationEnabled(String id, boolean enabled);

        String setCameraMotion(boolean enabled);

        String cameraSnapshot();

        String screenshot();

        String identify();

        String openDashboard();

        String openSettings();

        String leaveForHomeScreen();

        String calibrateProximity(String step);

        String calibrateMicrophone(String step);

        String calibrateBeacons(String step, String beacon);

        String sleepTest(String sensorId);

        boolean reboot();

    }

    static Result dispatch(String command, CommandArgs args, Executor executor) {
        switch (command) {
            case "dashboard.start":
                executor.kioskStart();
                return accepted();
            case "dashboard.stop":
                executor.kioskStop();
                return accepted();
            case "dashboard.reload":
                executor.kioskReload();
                return accepted();
            case "app.restart":
                executor.kioskRestart();
                return accepted();
            case "dashboard.url": {
                String error = validateDashboardUrl(args.url);
                if (error != null) {
                    return rejected(error);
                }
                executor.setDashboardUrl(args.url.trim());
                return accepted();
            }
            case "dashboard.open_once": {
                String error = validateDashboardUrl(args.url);
                if (error != null) {
                    return rejected(error);
                }
                executor.openUrlOnce(args.url.trim());
                return accepted();
            }
            case "dashboard.show": {
                if (!DASHBOARD_PAGE.equals(args.value) && !DASHBOARD_APP.equals(args.value)
                        && !DASHBOARD_CAMERAS.equals(args.value)) {
                    return rejected("value must be page, app or cameras");
                }
                String problem = executor.setDashboardShows(args.value);
                return problem == null ? accepted() : rejected(problem);
            }
            case "dashboard.cameras": {
                if (args.value == null || args.value.trim().isEmpty()) {
                    return rejected("value must name the camera or group");
                }
                String problem = executor.setDashboardCameras(args.value.trim());
                return problem == null ? accepted() : rejected(problem);
            }
            case "dashboard.open":
                executor.showMainDashboard();
                return accepted();
            case "display.wake":
                executor.displayWake();
                return accepted();
            case "display.visual_off":
                executor.displayVisualOff();
                return accepted();
            case "display.brightness": {
                if (args.brightnessPercent < 0 || args.brightnessPercent > 100) {
                    return rejected("percent must be between 0 and 100");
                }
                String problem = executor.setBrightness(args.brightnessPercent);
                if (problem != null) {
                    return rejected(problem);
                }
                return accepted();
            }
            case "display.auto_brightness":
                if (args.enabled == null) {
                    return rejected("enabled must be true or false");
                }
                String noAuto = executor.setAutoBrightness(args.enabled);
                return noAuto == null ? accepted() : rejected(noAuto);
            case "display.orientation":
                if (!"auto".equals(args.value) && !"landscape".equals(args.value)
                        && !"portrait".equals(args.value)) {
                    return rejected("value must be auto, landscape or portrait");
                }
                if (!executor.setOrientation(args.value)) {
                    return rejected("this device has no accelerometer to follow");
                }
                return accepted();
            case "display.off_method":
                if (!DisplayOffPolicy.isMethod(args.value)) {
                    return rejected("value must be auto, sleep or film");
                }
                if (!executor.setDisplayOffMethod(args.value)) {
                    return rejected("a real screen-off needs the device-owner install");
                }
                return accepted();
            case "light.on": {
                Integer color = null;
                if (args.value != null && !args.value.trim().isEmpty()) {
                    color = StatusLight.parseColor(args.value);
                    if (color == null) {
                        return rejected(StatusLight.COLOR_RULE);
                    }
                }
                if (args.brightnessPercent != -1 && !StatusLight.isPercent(args.brightnessPercent)) {
                    return rejected(StatusLight.PERCENT_RULE);
                }
                executor.setStatusLight(true, color, args.brightnessPercent);
                return accepted();
            }
            case "light.off":
                executor.setStatusLight(false, null, -1);
                return accepted();
            case "camera.show": {
                if (args.value == null || args.value.trim().isEmpty()) {
                    return rejected("value must name the camera or group");
                }
                String show = args.extra.get("as");
                show = show == null || show.trim().isEmpty() ? "popup" : show.trim();
                if (!show.equals("popup") && !show.equals("fullscreen")) {
                    return rejected("as must be popup or fullscreen");
                }
                String problem = executor.cameraShow(args.value.trim(), show);
                return problem == null ? accepted() : rejected(problem);
            }
            case "camera.trigger": {
                if (args.value == null || args.value.trim().isEmpty()) {
                    return rejected("value must name the camera or group");
                }
                String problem = executor.cameraTrigger(args.value.trim());
                return problem == null ? accepted() : rejected(problem);
            }
            case "panel.notify": {
                java.util.Map<String, String> named = new java.util.HashMap<>(args.extra);
                if (args.url != null) {
                    named.put("url", args.url);
                }
                String[] problem = new String[1];
                Popup.Request request = Popup.parse(args.value, named, problem);
                if (request == null) {
                    return rejected(problem[0]);
                }
                if (request.wake) {
                    executor.displayWake();
                }
                executor.showPopup(request);
                return accepted();
            }
            case "browser.user_agent": {
                String agent = args.value == null ? "" : args.value;
                String problem = BrowserOptions.checkUserAgent(agent);
                if (problem != null) {
                    return rejected(problem);
                }
                executor.setBrowserOption(BrowserOption.USER_AGENT, agent.trim());
                return accepted();
            }
            case "browser.text_size": {
                Integer percent = BrowserOptions.parseTextSize(args.value);
                if (percent == null) {
                    return rejected(BrowserOptions.TEXT_SIZE_RULE);
                }
                executor.setBrowserOption(BrowserOption.TEXT_SIZE, String.valueOf(percent));
                return accepted();
            }
            case "browser.page_zoom": {
                Integer percent = BrowserOptions.parsePageZoom(args.value);
                if (percent == null) {
                    return rejected(BrowserOptions.ZOOM_RULE);
                }
                executor.setBrowserOption(BrowserOption.PAGE_ZOOM, String.valueOf(percent));
                return accepted();
            }
            case "browser.back_after": {
                Integer seconds = BrowserOptions.parseBackAfter(args.value);
                if (seconds == null) {
                    return rejected(BrowserOptions.BACK_AFTER_RULE);
                }
                executor.setBrowserOption(BrowserOption.BACK_AFTER, String.valueOf(seconds));
                return accepted();
            }
            case "browser.page_camera":
            case "browser.page_microphone": {
                if (args.enabled == null) {
                    return rejected("enabled must be true or false");
                }
                String problem = executor.setBrowserOption("browser.page_camera".equals(command)
                        ? BrowserOption.PAGE_CAMERA : BrowserOption.PAGE_MICROPHONE,
                        String.valueOf(args.enabled));
                return problem == null ? accepted() : rejected(problem);
            }
            case "browser.dark_look":
                if (args.enabled == null) {
                    return rejected("enabled must be true or false");
                }
                String darkProblem = executor.setBrowserOption(BrowserOption.DARK,
                        String.valueOf(args.enabled));
                return darkProblem == null ? accepted() : rejected(darkProblem);
            case "webadmin.enabled":
                if (args.enabled == null) {
                    return rejected("enabled must be true or false");
                }
                executor.setWebAdminEnabled(args.enabled);
                return accepted();
            case "ambient.start": {
                String problem = executor.screensaverStart();
                if (problem != null) {
                    return rejected(problem);
                }
                return accepted();
            }
            case "ambient.stop":
                executor.screensaverStop();
                return accepted();
            case "ambient.mode":
                if (!ScreensaverPolicy.isMode(args.value)) {
                    return rejected("value must be off, dim, film, url or pictures");
                }
                executor.setScreensaverSetting(ScreensaverSetting.MODE, args.value);
                return accepted();
            case "ambient.album":
                if (args.value == null) {
                    return rejected("value must be an album name, or empty for none");
                }
                String refusal = executor.setScreensaverPlaylist(args.value);
                if (refusal != null) {
                    return rejected(refusal);
                }
                return accepted();
            case "ambient.start_after_seconds":
            case "ambient.off_seconds": {
                Integer seconds = ScreensaverPolicy.parseSeconds(args.value);
                if (seconds == null) {
                    return rejected("value " + ScreensaverPolicy.SECONDS_RULE);
                }
                executor.setScreensaverSetting(command.endsWith("start_after_seconds")
                        ? ScreensaverSetting.START_AFTER_SECONDS : ScreensaverSetting.OFF_SECONDS,
                        String.valueOf(seconds));
                return accepted();
            }
            case "ambient.picture_seconds": {
                Integer seconds = ScreensaverPolicy.parsePictureSeconds(args.value);
                if (seconds == null) {
                    return rejected("value " + ScreensaverPolicy.PICTURE_SECONDS_RULE);
                }
                executor.setScreensaverSetting(ScreensaverSetting.PICTURE_SECONDS,
                        String.valueOf(seconds));
                return accepted();
            }
            case "ambient.dim_percent": {
                Integer percent = ScreensaverPolicy.parseDimPercent(args.value);
                if (percent == null) {
                    return rejected("value " + ScreensaverPolicy.DIM_RULE);
                }
                executor.setScreensaverSetting(ScreensaverSetting.DIM_PERCENT,
                        String.valueOf(percent));
                return accepted();
            }
            case "ambient.url": {
                String url = args.url != null ? args.url : args.value;
                if (url != null && url.trim().isEmpty()) {
                    executor.setScreensaverSetting(ScreensaverSetting.URL, "");
                    return accepted();
                }
                String error = validateDashboardUrl(url);
                if (error != null) {
                    return rejected(error);
                }
                executor.setScreensaverSetting(ScreensaverSetting.URL, url.trim());
                return accepted();
            }
            case "ambient.on_wake":
                if (!ScreensaverPolicy.isOnWake(args.value)) {
                    return rejected("value must be ambient or dashboard");
                }
                executor.setScreensaverSetting(ScreensaverSetting.ON_WAKE, args.value);
                return accepted();
            case "ambient.transition":
                if (!ScreensaverPolicy.isTransition(args.value)) {
                    return rejected("value must be cut, fade or slide");
                }
                executor.setScreensaverSetting(ScreensaverSetting.TRANSITION, args.value);
                return accepted();
            case "ambient.picture_fit":
                if (!ScreensaverPolicy.isFit(args.value)) {
                    return rejected("value must be fit, fill, stretch or actual");
                }
                executor.setScreensaverSetting(ScreensaverSetting.PICTURE_FIT, args.value);
                return accepted();
            case "ambient.credit_corner":
                if (!ScreensaverPolicy.isCorner(args.value)) {
                    return rejected(
                            "value must be bottom_left, bottom_right, top_left or top_right");
                }
                executor.setScreensaverSetting(ScreensaverSetting.CREDIT_CORNER, args.value);
                return accepted();
            case "ambient.shuffle":
            case "ambient.one_per_start":
            case "ambient.credit": {
                if (args.enabled == null) {
                    return rejected("enabled must be true or false");
                }
                ScreensaverSetting which = command.endsWith("shuffle") ? ScreensaverSetting.SHUFFLE
                        : command.endsWith("credit") ? ScreensaverSetting.CREDIT
                                : ScreensaverSetting.ONE_PER_START;
                executor.setScreensaverSetting(which, args.enabled ? "true" : "false");
                return accepted();
            }
            case "sensor.enabled": {
                if (args.enabled == null) {
                    return rejected("enabled must be true or false");
                }
                if (args.value == null || args.value.isEmpty()) {
                    return rejected("value must name a sensor");
                }
                String problem = executor.setSensorEnabled(args.value, args.enabled);
                return problem == null ? accepted() : rejected(problem);
            }
            case "automation.enabled": {
                if (args.enabled == null) {
                    return rejected("enabled must be true or false");
                }
                if (args.value == null || args.value.isEmpty()) {
                    return rejected("value must name an automation");
                }
                String problem = executor.setAutomationEnabled(args.value, args.enabled);
                return problem == null ? accepted() : rejected(problem);
            }
            case "camera.motion": {
                if (args.enabled == null) {
                    return rejected("enabled must be true or false");
                }
                String problem = executor.setCameraMotion(args.enabled);
                return problem == null ? accepted() : rejected(problem);
            }
            case "camera.snapshot": {
                String problem = executor.cameraSnapshot();
                return problem == null ? accepted() : rejected(problem);
            }
            case "panel.screenshot": {
                String problem = executor.screenshot();
                return problem == null ? accepted() : rejected(problem);
            }
            case "panel.identify": {
                String problem = executor.identify();
                return problem == null ? accepted() : rejected(problem);
            }
            case "panel.dashboard": {
                String problem = executor.openDashboard();
                return problem == null ? accepted() : rejected(problem);
            }
            case "panel.settings": {
                String problem = executor.openSettings();
                return problem == null ? accepted() : rejected(problem);
            }
            case "panel.home_screen": {
                String problem = executor.leaveForHomeScreen();
                return problem == null ? accepted() : rejected(problem);
            }
            case "proximity.calibrate": {
                String problem = executor.calibrateProximity(args.value);
                return problem == null ? accepted() : rejected(problem);
            }
            case "sound_level.calibrate": {
                String problem = executor.calibrateMicrophone(args.value);
                return problem == null ? accepted() : rejected(problem);
            }
            case "bluetooth_beacons.calibrate": {
                String problem = executor.calibrateBeacons(args.value, args.beacon);
                return problem == null ? accepted() : rejected(problem);
            }
            case "sensor.sleep_test": {
                String problem = executor.sleepTest(args.value);
                return problem == null ? accepted() : rejected(problem);
            }
            case "audio.volume": {
                if (args.brightnessPercent < 0 || args.brightnessPercent > 100) {
                    return rejected("percent must be between 0 and 100");
                }
                executor.setMediaVolume(args.brightnessPercent);
                return accepted();
            }
            case "audio.play": {
                if (args.url == null || args.url.isEmpty()) {
                    return rejected("url is required");
                }
                String problem = executor.playAudio(args.url);
                return problem == null ? accepted() : rejected(problem);
            }
            case "audio.stop": {
                executor.playAudio(null);
                return accepted();
            }
            case "audio.say": {
                if (args.value == null || args.value.trim().isEmpty()) {
                    return rejected("value must hold the sentence to say");
                }
                String problem = executor.say(args.value.trim());
                return problem == null ? accepted() : rejected(problem);
            }
            case "telemetry.publish": {
                String problem = executor.publishTelemetry();
                if (problem != null) {
                    return rejected(problem);
                }
                return accepted();
            }
            // No "system.shutdown": Android has no API to power a device off, not even for the
            // device owner. Never add it as a no-op, or callers believe the panel is off.
            case "system.reboot":
                if (!executor.reboot()) {
                    return new Result("unsupported",
                            "reboot needs device-owner status; provision Muralis as device owner");
                }
                return new Result("accepted", "rebooting");
            default:
                return new Result("unsupported", "unknown command");
        }
    }


    /**
     * A hint, never a value: prefilled text would be one press from being stored. example.com is
     * reserved for this (RFC 2606).
     */
    static final String EXAMPLE_DASHBOARD_URL = "https://example.com/dashboard";

    static final String DASHBOARD_PAGE = "page";
    static final String DASHBOARD_APP = "app";
    static final String DASHBOARD_CAMERAS = "cameras";

    static final String NO_APP_CHOSEN = "choose an app on the panel or in the web admin first";
    static final String NO_CAMERA = "add a camera first";
    static final String NO_CAMERA_CHOSEN = "choose the dashboard cameras first";

    static String dashboardShowProblem(String value, String chosenApp, boolean anyCamera,
            boolean chosenCameraExists) {
        if (DASHBOARD_APP.equals(value) && (chosenApp == null || chosenApp.isEmpty())) {
            return NO_APP_CHOSEN;
        }
        if (DASHBOARD_CAMERAS.equals(value) && !anyCamera) {
            return NO_CAMERA;
        }
        if (DASHBOARD_CAMERAS.equals(value) && !chosenCameraExists) {
            return NO_CAMERA_CHOSEN;
        }
        return null;
    }


    static final String[][] DASHBOARD_WORDS = {
            {DASHBOARD_PAGE, "Web page"}, {DASHBOARD_APP, "App"}, {DASHBOARD_CAMERAS, "Cameras"}};
    /** The keys mirror KioskConfig's ORIENTATION_* constants, which need Android to compile. */
    static final String[][] ORIENTATION_WORDS = {
            {"auto", "Auto-rotate"}, {"landscape", "Landscape"}, {"portrait", "Portrait"}};
    static final String[][] DISPLAY_OFF_WORDS = {
            {DisplayOffPolicy.AUTO, "Automatic"}, {DisplayOffPolicy.SLEEP, "Turn the screen off"},
            {DisplayOffPolicy.FILM, "Black film"}};
    static final String[][] AMBIENT_MODE_WORDS = {
            {ScreensaverPolicy.OFF, "Off"}, {ScreensaverPolicy.DIM, "Dimmed page"},
            {ScreensaverPolicy.FILM, "Black screen"}, {ScreensaverPolicy.URL, "Web page"},
            {ScreensaverPolicy.PICTURES, "Pictures"}};
    static final String[][] AMBIENT_ON_WAKE_WORDS = {
            {ScreensaverPolicy.WAKE_SCREENSAVER, "Ambient first"},
            {ScreensaverPolicy.WAKE_DASHBOARD, "Dashboard at once"}};
    static final String[][] AMBIENT_TRANSITION_WORDS = {
            {ScreensaverPolicy.TRANSITION_CUT, "Cut"}, {ScreensaverPolicy.TRANSITION_FADE, "Fade"},
            {ScreensaverPolicy.TRANSITION_SLIDE, "Slide"}};
    static final String[][] AMBIENT_FIT_WORDS = {
            {ScreensaverPolicy.FIT_WHOLE, "Fit"}, {ScreensaverPolicy.FIT_FILL, "Fill"},
            {ScreensaverPolicy.FIT_STRETCH, "Stretch"}, {ScreensaverPolicy.FIT_ACTUAL, "Actual size"}};
    static final String[][] AMBIENT_CORNER_WORDS = {
            {ScreensaverPolicy.CORNER_BOTTOM_LEFT, "Bottom left"},
            {ScreensaverPolicy.CORNER_BOTTOM_RIGHT, "Bottom right"},
            {ScreensaverPolicy.CORNER_TOP_LEFT, "Top left"},
            {ScreensaverPolicy.CORNER_TOP_RIGHT, "Top right"}};

    static String entityKey(String name) {
        String key = name.toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9]+", "_")
                .replaceAll("^_+|_+$", "");
        return key.isEmpty() ? "entity" : key;
    }

    static String wordOf(String[][] words, String key) {
        for (String[] pair : words) {
            if (pair[0].equals(key)) {
                return pair[1];
            }
        }
        return key;
    }

    static String keyOf(String[][] words, String word) {
        for (String[] pair : words) {
            if (pair[1].equals(word)) {
                return pair[0];
            }
        }
        return null;
    }

    private static String jinjaMap(String[][] words, int from) {
        StringBuilder map = new StringBuilder("{");
        for (String[] pair : words) {
            if (map.length() > 1) {
                map.append(", ");
            }
            map.append('\'').append(pair[from]).append("': '").append(pair[1 - from]).append('\'');
        }
        return map.append('}').toString();
    }

    static String selectCommandTemplate(String command, String[][] words) {
        return "{% set m = " + jinjaMap(words, 1) + " %}{% set v = m[value] if value in m"
                + " else value %}{\"command\":\"" + command
                + "\",\"args\":{\"value\":{{ v | tojson }}}}";
    }

    static String selectValueTemplate(String field, String[][] words) {
        return "{% set m = " + jinjaMap(words, 0) + " %}{% set k = " + field + " %}"
                + "{{ m[k] if k in m else k }}";
    }

    static String validateDashboardUrl(String url) {
        if (url == null || url.trim().isEmpty()) {
            return "url must not be empty";
        }
        String trimmed = url.trim();
        if (trimmed.length() > MAX_URL_LENGTH) {
            return "url is too long";
        }
        if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) {
            return "url must start with http:// or https://";
        }
        return null;
    }

    /** optBoolean would read the number 1 as false. */
    static Boolean parseEnabledFlag(Object value) {
        if (value instanceof Boolean) {
            return (Boolean) value;
        }
        if (value instanceof Number) {
            double number = ((Number) value).doubleValue();
            if (number == 1d) {
                return Boolean.TRUE;
            }
            if (number == 0d) {
                return Boolean.FALSE;
            }
            return null;
        }
        if (value instanceof String) {
            String flag = ((String) value).trim();
            if (flag.equals("1") || flag.equalsIgnoreCase("true") || flag.equalsIgnoreCase("on")) {
                return Boolean.TRUE;
            }
            if (flag.equals("0") || flag.equalsIgnoreCase("false")
                    || flag.equalsIgnoreCase("off")) {
                return Boolean.FALSE;
            }
            return null;
        }
        return null;
    }

    /**
     * From 1024, because an unprivileged app cannot bind below, and a failed bind would switch the
     * web admin off. A pair that already collides can still be saved unchanged.
     */
    static String validateAdminPort(int port, int currentPort, int memberPort) {
        return ownPortProblem(port, currentPort, memberPort, "web admin port", "member port");
    }

    static String validateMemberPort(int port, int currentPort, int adminPort) {
        return ownPortProblem(port, currentPort, adminPort, "member port", "web admin port");
    }

    static String validateSpeakerPort(int port, int currentPort, int adminPort, int memberPort) {
        String problem = ownPortProblem(port, currentPort, adminPort, "network speaker port",
                "web admin port");
        return problem != null ? problem : ownPortProblem(port, currentPort, memberPort,
                "network speaker port", "member port");
    }

    static String validateEspHomePort(int port, int currentPort, int adminPort, int memberPort,
            int speakerPort) {
        String name = "ESPHome port";
        String problem = ownPortProblem(port, currentPort, adminPort, name, "web admin port");
        if (problem == null) {
            problem = ownPortProblem(port, currentPort, memberPort, name, "member port");
        }
        return problem != null ? problem
                : ownPortProblem(port, currentPort, speakerPort, name, "network speaker port");
    }

    private static String ownPortProblem(int port, int current, int other, String name,
            String otherName) {
        if (port < 1024 || port > 65535) {
            return name + " must be between 1024 and 65535";
        }
        if (port == other && port != current) {
            return "port " + port + " is the " + otherName + "; choose another " + name;
        }
        return null;
    }

    /**
     * An empty id is refused because KioskConfig.load would mint a new one and orphan every MQTT
     * entity.
     */
    static String validateDeviceId(String id) {
        if (id == null || id.trim().isEmpty()) {
            return "device id must not be empty";
        }
        if (!DEVICE_ID.matcher(id.trim()).matches()) {
            return "device id may only use letters, digits, dot, underscore and hyphen,"
                    + " up to 64 characters";
        }
        return null;
    }

    static final String CERTIFICATE_OWN = "own";
    static final String CERTIFICATE_UPLOADED = "uploaded";

    static String validateCertificateChoice(String value, boolean uploadKept) {
        if (!CERTIFICATE_OWN.equals(value) && !CERTIFICATE_UPLOADED.equals(value)) {
            return "the certificate must be own or uploaded";
        }
        if (CERTIFICATE_UPLOADED.equals(value) && !uploadKept) {
            return "no certificate is uploaded";
        }
        return null;
    }

    private static Result accepted() {
        return new Result("accepted", "");
    }

    private static Result rejected(String detail) {
        return new Result("rejected", detail);
    }
}
