/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

/**
 * With HTTP Basic a browser attaches the stored credentials to any request to this origin,
 * including one a foreign page caused. A caller that sends neither header, such as curl or a smart
 * home, is not a browser and passes. A CSRF token would need a session, which Basic auth has not.
 */
final class RequestOrigin {

    private RequestOrigin() {
    }

    static String crossSiteRefusal(String secFetchSite, String origin, String host) {
        if (secFetchSite != null) {
            String site = secFetchSite.trim();
            // "none" is a typed address or a bookmark.
            if (!site.equalsIgnoreCase("same-origin") && !site.equalsIgnoreCase("none")) {
                return "Sec-Fetch-Site: " + site;
            }
        }
        if (origin == null || origin.isEmpty()) {
            // Not a browser, or Safari, which has left out Origin on a same-origin POST;
            // Sec-Fetch-Site covers that one.
            return null;
        }
        // A sandboxed iframe, a data: URL or a file:// page sends "null"; nothing of this panel is
        // served from one.
        if (origin.equalsIgnoreCase("null")) {
            return "Origin: null";
        }
        int schemeEnd = origin.indexOf("://");
        String authority = schemeEnd < 0 ? origin : origin.substring(schemeEnd + 3);
        if (!authority.trim().equalsIgnoreCase(host == null ? "" : host.trim())) {
            return "Origin does not match Host";
        }
        return null;
    }
}
