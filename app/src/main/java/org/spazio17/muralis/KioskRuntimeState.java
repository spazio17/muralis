/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Elapsed times use a monotonic clock: a tablet may have no RTC battery and pick up the time after
 * boot.
 */
final class KioskRuntimeState {
    private static final AtomicInteger rendererDeaths = new AtomicInteger();
    private static final AtomicInteger authLockouts = new AtomicInteger();

    private static volatile long lastRendererDeathAtMs = -1;
    private static volatile long lastAuthLockoutAtMs = -1;
    private static volatile String lastAuthLockoutHost = "";
    private static volatile long lastPageFinishedAtMs = -1;
    private static volatile long lastPageErrorAtMs = -1;
    private static volatile String lastPageError = "";
    private static volatile String lastPageUrl = "";
    private static volatile SystemStats.Sample lastSample;
    private static volatile SystemStats.RuntimeFacts lastFacts;
    private static volatile boolean httpAdminListening;
    private static volatile int httpAdminPort;
    private static volatile String httpAdminDownReason = "";
    private static volatile String overlayText = "";
    private static volatile String overlayHtml = "";
    private static final AtomicInteger openDashboards = new AtomicInteger();
    private static volatile boolean activityInFront;

    static void publishActivityInFront(boolean inFront) { activityInFront = inFront; }
    static boolean activityInFront() { return activityInFront; }

    private static volatile java.util.concurrent.CompletableFuture<byte[]> screenshotRequest;

    static void publishScreenshotRequest(java.util.concurrent.CompletableFuture<byte[]> request) {
        screenshotRequest = request;
    }

    static java.util.concurrent.CompletableFuture<byte[]> takeScreenshotRequest() {
        java.util.concurrent.CompletableFuture<byte[]> request = screenshotRequest;
        screenshotRequest = null;
        return request;
    }
    private static volatile long lastRecycleAtMs = -1;
    private static volatile String lastRecycleReason = "";
    private static final AtomicInteger recycles = new AtomicInteger();
    private static volatile boolean operatorOnScreen;

    private KioskRuntimeState() {
    }

    /**
     * System.nanoTime, the default, stops while the device is suspended, so MuralisApplication
     * installs SystemClock.elapsedRealtime.
     */
    static long nowMs() {
        return clock.getAsLong();
    }

    private static volatile java.util.function.LongSupplier clock =
            () -> System.nanoTime() / 1_000_000L;

    /** Before any component records: readings from two clocks would give garbage elapsed times. */
    static void useClock(java.util.function.LongSupplier realClock) {
        clock = realClock;
    }

    static void recordRendererDeath() {
        rendererDeaths.incrementAndGet();
        lastRendererDeathAtMs = nowMs();
    }

    static void recordPageFinished(String url) {
        lastPageFinishedAtMs = nowMs();
        lastPageUrl = url == null ? "" : url;
    }

    static void clearPage() {
        lastPageFinishedAtMs = -1;
        lastPageUrl = "";
        lastPageErrorAtMs = -1;
        lastPageError = "";
    }

    static void recordPageError(String description) {
        lastPageErrorAtMs = nowMs();
        lastPageError = description == null ? "" : description;
    }

    static void recordRecycle(String reason) {
        recycles.incrementAndGet();
        lastRecycleAtMs = nowMs();
        lastRecycleReason = reason == null ? "" : reason;
    }

    static int recycles() {
        return recycles.get();
    }

    static long lastRecycleAgoMs() {
        return lastRecycleAtMs < 0 ? -1 : nowMs() - lastRecycleAtMs;
    }

    static String lastRecycleReason() {
        return lastRecycleReason;
    }

    static void recordAuthLockout(String host) {
        authLockouts.incrementAndGet();
        lastAuthLockoutAtMs = nowMs();
        lastAuthLockoutHost = host == null ? "" : host;
    }

    static int authLockouts() {
        return authLockouts.get();
    }

    static long lastAuthLockoutAgoMs() {
        return lastAuthLockoutAtMs < 0 ? -1 : nowMs() - lastAuthLockoutAtMs;
    }

    static String lastAuthLockoutHost() {
        return lastAuthLockoutHost;
    }

    static int rendererDeaths() {
        return rendererDeaths.get();
    }

    static long lastRendererDeathAgoMs() {
        return lastRendererDeathAtMs < 0 ? -1 : nowMs() - lastRendererDeathAtMs;
    }

    static long lastPageFinishedAgoMs() {
        return lastPageFinishedAtMs < 0 ? -1 : nowMs() - lastPageFinishedAtMs;
    }

    static long lastPageErrorAgoMs() {
        return lastPageErrorAtMs < 0 ? -1 : nowMs() - lastPageErrorAtMs;
    }

    static String lastPageError() {
        return lastPageError;
    }

    static String lastPageUrl() {
        return lastPageUrl;
    }

    static void publish(SystemStats.Sample sample, SystemStats.RuntimeFacts facts,
            String overlay, String html) {
        lastSample = sample;
        lastFacts = facts;
        overlayText = overlay == null ? "" : overlay;
        overlayHtml = html == null ? "" : html;
    }

    static void publishHttpAdminState(boolean listening, int port, String downReason) {
        httpAdminListening = listening;
        httpAdminPort = port;
        httpAdminDownReason = listening || downReason == null ? "" : downReason;
        if (!listening) {
            httpAdminSecure = false;
            httpAdminFingerprint = "";
            httpAdminCertificate = "";
            httpAdminCertificateProblem = "";
        }
    }

    private static volatile boolean fleetListening;
    private static volatile int fleetPort;
    private static volatile String fleetDownReason = "";

    static void publishFleetState(boolean listening, int port, String downReason) {
        fleetListening = listening;
        fleetPort = port;
        fleetDownReason = listening || downReason == null ? "" : downReason;
    }

    static boolean fleetListening() {
        return fleetListening;
    }

    static int fleetPort() {
        return fleetPort;
    }

    static String fleetDownReason() {
        return fleetDownReason;
    }

    private static final java.util.concurrent.ConcurrentHashMap<String, java.util.List<String>>
            fleetProfileRefused = new java.util.concurrent.ConcurrentHashMap<>();

    static void publishFleetProfileRefused(String section, java.util.List<String> refused) {
        fleetProfileRefused.put(section, new java.util.ArrayList<>(refused));
    }

    static java.util.List<String> fleetProfileRefused(String section) {
        java.util.List<String> refused = fleetProfileRefused.get(section);
        return refused == null ? java.util.Collections.emptyList() : refused;
    }

    private static volatile String fleetKey = "";

    static void publishFleetKey(String spki) {
        fleetKey = spki == null ? "" : spki;
    }

    static String fleetKey() {
        return fleetKey;
    }

    private static volatile boolean httpAdminSecure;
    private static volatile String httpAdminFingerprint = "";
    private static volatile String httpAdminCertificate = "";
    private static volatile String httpAdminCertificateProblem = "";

    static void publishHttpAdminTls(boolean secure, String fingerprint, String certificate,
            String problem) {
        httpAdminSecure = secure;
        httpAdminFingerprint = fingerprint == null ? "" : fingerprint;
        httpAdminCertificate = certificate == null ? "" : certificate;
        httpAdminCertificateProblem = problem == null ? "" : problem;
    }

    static String httpAdminCertificate() {
        return httpAdminCertificate;
    }

    static String httpAdminCertificateProblem() {
        return httpAdminCertificateProblem;
    }

    static boolean httpAdminSecure() {
        return httpAdminSecure;
    }

    static String httpAdminFingerprint() {
        return httpAdminFingerprint;
    }

    static String httpAdminScheme() {
        return httpAdminSecure ? "https://" : "http://";
    }

    static String httpAdminAddress() {
        SystemStats.RuntimeFacts facts = lastFacts;
        String host = facts == null || facts.ipAddress.isEmpty() ? "<panel>" : facts.ipAddress;
        return httpAdminScheme() + host + ":" + httpAdminPort;
    }

    static String httpAdminDownReason() {
        return httpAdminDownReason;
    }

    static boolean httpAdminListening() {
        return httpAdminListening;
    }

    static void publishOperatorOnScreen(boolean onScreen) {
        operatorOnScreen = onScreen;
    }

    private static volatile String speakerState = "off";

    static void publishSpeakerState(String state) {
        speakerState = state;
    }

    static String speakerState() {
        return speakerState;
    }

    private static volatile org.json.JSONObject sensors = new org.json.JSONObject();

    static void publishSensors(org.json.JSONObject block) {
        sensors = block == null ? new org.json.JSONObject() : block;
    }

    static org.json.JSONObject sensors() {
        return sensors;
    }

    private static volatile org.json.JSONArray integrations = new org.json.JSONArray();

    static void publishIntegrations(org.json.JSONArray block) {
        integrations = block == null ? new org.json.JSONArray() : block;
    }

    static org.json.JSONArray integrations() {
        return integrations;
    }

    private static volatile org.json.JSONArray automations = new org.json.JSONArray();

    static void publishAutomations(org.json.JSONArray block) {
        automations = block == null ? new org.json.JSONArray() : block;
    }

    static org.json.JSONArray automations() {
        return automations;
    }

    /** Counted, because Android can create a second dashboard before it destroys the first. */
    static void dashboardCreated() {
        openDashboards.incrementAndGet();
    }

    static void dashboardDestroyed() {
        openDashboards.decrementAndGet();
    }

    private static volatile boolean screensaverActive;
    private static volatile boolean wizardOnScreen;

    static void publishWizardOnScreen(boolean onScreen) {
        wizardOnScreen = onScreen;
    }

    static boolean wizardOnScreen() {
        return wizardOnScreen;
    }

    private static volatile boolean recorderOnScreen;

    static void publishRecorderOnScreen(boolean onScreen) {
        recorderOnScreen = onScreen;
    }

    static boolean recorderOnScreen() {
        return recorderOnScreen;
    }

    static void publishScreensaver(boolean active) {
        screensaverActive = active;
    }

    static boolean screensaverActive() {
        return screensaverActive;
    }

    private static volatile String screensaverPictureTitle = "";
    private static volatile String screensaverPictureCredit = "";

    static void publishScreensaverPicture(String title, String credit) {
        screensaverPictureTitle = title == null ? "" : title;
        screensaverPictureCredit = credit == null ? "" : credit;
    }

    static String screensaverPictureTitle() {
        return screensaverPictureTitle;
    }

    static String screensaverPictureCredit() {
        return screensaverPictureCredit;
    }

    static boolean dashboardAlive() {
        return openDashboards.get() > 0;
    }

    static boolean operatorOnScreen() {
        return operatorOnScreen;
    }

    static int httpAdminPort() {
        return httpAdminPort;
    }

    static SystemStats.Sample lastSample() {
        return lastSample;
    }

    static SystemStats.RuntimeFacts lastFacts() {
        return lastFacts;
    }

    static String overlayText() {
        return overlayText;
    }

    static String overlayHtml() {
        return overlayHtml;
    }
}
