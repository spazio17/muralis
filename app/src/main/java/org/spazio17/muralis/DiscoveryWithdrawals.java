/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The smart home keeps a component left out of the payload as "unavailable" forever. The documented
 * removal is the component once more with only its platform ("p"), then an update without it.
 */
final class DiscoveryWithdrawals {

    private DiscoveryWithdrawals() {
    }

    static final class Plan {
        final Map<String, String> removed;
        final Map<String, String> replaced;
        final Map<String, String> stubs;

        Plan(Map<String, String> removed, Map<String, String> replaced) {
            this.removed = removed;
            this.replaced = replaced;
            Map<String, String> both = new LinkedHashMap<>(replaced);
            both.putAll(removed);
            this.stubs = both;
        }
    }

    static Plan plan(Map<String, String> announced, Map<String, String> now) {
        Map<String, String> removed = new LinkedHashMap<>();
        Map<String, String> replaced = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : announced.entrySet()) {
            String platformNow = now.get(entry.getKey());
            if (platformNow == null) {
                removed.put(entry.getKey(), entry.getValue());
            } else if (!platformNow.equals(entry.getValue())) {
                replaced.put(entry.getKey(), entry.getValue());
            }
        }
        return new Plan(removed, replaced);
    }
}
