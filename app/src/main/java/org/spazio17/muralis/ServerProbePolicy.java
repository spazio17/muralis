/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

/**
 * At most one reload per outage, and only on recovery: during the outage it would replace a page
 * that still looks right with an error page.
 */
final class ServerProbePolicy {
    private boolean serverWasUnreachable;

    /** Only 5xx is an outage: a reverse proxy says it while its backend restarts. */
    static boolean statusMeansServerUp(int httpStatus) {
        return httpStatus < 500;
    }

    boolean recordResult(boolean serverUp) {
        if (!serverUp) {
            serverWasUnreachable = true;
            return false;
        }
        boolean recovered = serverWasUnreachable;
        serverWasUnreachable = false;
        return recovered;
    }

    /** An outage carried over would ask for a second reload. */
    void reset() {
        serverWasUnreachable = false;
    }
}
