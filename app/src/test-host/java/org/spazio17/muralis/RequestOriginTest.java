/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

public final class RequestOriginTest {

    public static void main(String[] args) {
        automationPasses();
        ownPagePasses();
        crossSiteIsRefused();
        mismatchedOriginIsRefused();
        opaqueOriginIsRefused();
        portAndSchemeAreHandled();
        System.out.println("RequestOriginTest passed");
    }

    /** curl and a smart-home system send neither header. */
    private static void automationPasses() {
        expectAllowed(null, null, "192.0.2.51:8080");
        expectAllowed(null, "", "panel.local:8080");
    }

    private static void ownPagePasses() {
        expectAllowed("same-origin", "http://192.0.2.51:8080", "192.0.2.51:8080");
        expectAllowed("none", null, "192.0.2.51:8080");
        // Safari has left out Origin on a same-origin POST; Sec-Fetch-Site carries it.
        expectAllowed("same-origin", null, "192.0.2.51:8080");
    }

    private static void crossSiteIsRefused() {
        expectRefused("cross-site", null, "192.0.2.51:8080");
        expectRefused("same-site", null, "192.0.2.51:8080");
        expectRefused("Cross-Site", null, "192.0.2.51:8080");
    }

    private static void mismatchedOriginIsRefused() {
        expectRefused(null, "http://evil.example", "192.0.2.51:8080");
        expectRefused(null, "http://192.0.2.51:9999", "192.0.2.51:8080");
        expectRefused(null, "http://192.0.2.51:8080.evil.example", "192.0.2.51:8080");
    }

    private static void opaqueOriginIsRefused() {
        expectRefused(null, "null", "192.0.2.51:8080");
        expectRefused(null, "NULL", "192.0.2.51:8080");
    }

    private static void portAndSchemeAreHandled() {
        expectAllowed(null, "https://panel.local", "panel.local");
        expectAllowed(null, "http://Panel.Local:8080", "panel.local:8080");
        expectAllowed(null, "http://panel.local:8080", " panel.local:8080 ");
    }

    private static void expectAllowed(String site, String origin, String host) {
        String refusal = RequestOrigin.crossSiteRefusal(site, origin, host);
        if (refusal != null) {
            throw new AssertionError("expected allowed for site=" + site + " origin=" + origin
                    + " host=" + host + " but got: " + refusal);
        }
    }

    private static void expectRefused(String site, String origin, String host) {
        String refusal = RequestOrigin.crossSiteRefusal(site, origin, host);
        if (refusal == null) {
            throw new AssertionError("expected refusal for site=" + site + " origin=" + origin
                    + " host=" + host);
        }
    }
}
