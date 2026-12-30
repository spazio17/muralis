/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import java.util.Collections;
import java.util.List;
import java.util.Set;

/** After a network split each side has its own asker for a while, which only doubles reads. */
final class FleetAsker {
    static final long NEVER = -1;

    private FleetAsker() {
    }

    static final class Member {
        final String id;
        final long heardAtMs;
        final Set<String> runnable;

        Member(String id, long heardAtMs, Set<String> runnable) {
            this.id = id;
            this.heardAtMs = heardAtMs;
            this.runnable = runnable == null ? Collections.<String>emptySet() : runnable;
        }
    }

    static String asker(List<Member> inOrder, String selfId, String instanceId, long nowMs,
            long freshMs) {
        for (Member member : inOrder) {
            boolean self = member.id.equals(selfId);
            boolean fresh = self || (member.heardAtMs != NEVER
                    && nowMs - member.heardAtMs <= freshMs);
            if (fresh && member.runnable.contains(instanceId)) {
                return member.id;
            }
        }
        return null;
    }

    /**
     * Too old after two of the instance's intervals plus one check-in interval, so one missed push
     * or a takeover at the next check-in does not blank the values.
     */
    static boolean stale(long lastArrivalMs, long intervalMs, long checkInIntervalMs,
            long nowMs) {
        return nowMs - lastArrivalMs > 2 * intervalMs + checkInIntervalMs;
    }
}
