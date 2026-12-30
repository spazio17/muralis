/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

final class FleetHealth {
    static final String OFFLINE = "offline";
    static final String PAGE_ERROR = "page_error";
    static final String UPDATE = "update";
    static final String NOT_FOLLOWING = "not_following";

    private FleetHealth() {
    }

    static final class Member {
        String id = "";
        String name = "";
        boolean self;
        boolean online;
        long seenAgoMs = -1;
        String appVersion = "";
        String pageError = "";
        boolean statsOverlay;
        boolean followsFleet = true;
        int batteryPercent = -1;
        boolean charging;
        int wifiRssiDbm;
        String android = "";
        long listVersion = -1;
        java.util.Map<String, String> refused = new java.util.HashMap<>();
    }

    static final String APPLIED = "applied";
    static final String WAITING = "waiting";
    static final String REFUSED = "refused";

    static String sharedState(Member member, String section, long stamp) {
        if (member.refused.containsKey(section)) {
            return REFUSED;
        }
        if (!member.self && (member.listVersion < 0 || member.listVersion < stamp)) {
            return WAITING;
        }
        return APPLIED;
    }

    static String sharedStateWords(Member member, String section, long stamp) {
        switch (sharedState(member, section, stamp)) {
            case REFUSED:
                return "Refused: " + member.refused.get(section);
            case WAITING:
                return member.online ? "Waiting for the panel" : "Waiting: catches up when back";
            default:
                return "Applied";
        }
    }

    static List<String> reasons(Member member, String newest, boolean fleetShares) {
        List<String> reasons = new ArrayList<>();
        if (!member.self && !member.online) {
            reasons.add(OFFLINE);
        }
        if (!member.pageError.isEmpty()) {
            reasons.add(PAGE_ERROR);
        }
        if (older(member.appVersion, newest)) {
            reasons.add(UPDATE);
        }
        if (fleetShares && !member.followsFleet) {
            reasons.add(NOT_FOLLOWING);
        }
        return reasons;
    }

    static String newest(List<Member> members) {
        String newest = "";
        for (Member member : members) {
            if (parse(member.appVersion) != null
                    && (newest.isEmpty() || older(newest, member.appVersion))) {
                newest = member.appVersion;
            }
        }
        return newest;
    }

    /**
     * "0.7.1" before "0.7.1-3-g1234abc" before "0.7.2". A version that cannot be read is never
     * older, so a strange build never shows as out of date.
     */
    static boolean older(String a, String b) {
        long[] left = parse(a);
        long[] right = parse(b);
        if (left == null || right == null) {
            return false;
        }
        for (int i = 0; i < left.length; i++) {
            if (left[i] != right[i]) {
                return left[i] < right[i];
            }
        }
        return false;
    }

    private static long[] parse(String version) {
        if (version == null) {
            return null;
        }
        java.util.regex.Matcher match = java.util.regex.Pattern
                .compile("^(\\d+)\\.(\\d+)\\.(\\d+)(?:-(\\d+)-g[0-9a-f]+)?(?:-dirty)?$")
                .matcher(version.trim());
        if (!match.matches()) {
            return null;
        }
        return new long[] {Long.parseLong(match.group(1)), Long.parseLong(match.group(2)),
                Long.parseLong(match.group(3)),
                match.group(4) == null ? 0 : Long.parseLong(match.group(4))};
    }

    static List<Member> sorted(List<Member> members, String newest, boolean fleetShares) {
        List<String> order = java.util.Arrays.asList(OFFLINE, PAGE_ERROR, UPDATE, NOT_FOLLOWING);
        List<Member> sorted = new ArrayList<>(members);
        Collections.sort(sorted, Comparator.comparingInt((Member member) -> {
            List<String> why = reasons(member, newest, fleetShares);
            return why.isEmpty() ? order.size() + (member.self ? 0 : 1) : order.indexOf(why.get(0));
        }).thenComparing(member -> member.name.toLowerCase(Locale.ROOT)));
        return sorted;
    }

    static String wifiWord(int rssiDbm) {
        if (rssiDbm >= 0) {
            return "";
        }
        return rssiDbm >= -67 ? "good" : rssiDbm >= -80 ? "fair" : "weak";
    }

    /**
     * Without the time since a panel was seen, or the page would be fetched with every heartbeat.
     */
    static String listKey(long listVersion, List<Member> members, boolean fleetShares) {
        String newest = newest(members);
        StringBuilder key = new StringBuilder().append(listVersion);
        for (Member member : members) {
            key.append('|').append(member.id).append(',').append(member.online).append(',')
                    .append(String.join("+", reasons(member, newest, fleetShares))).append(',')
                    .append(member.batteryPercent < 0 ? -1 : member.batteryPercent / 10)
                    .append(member.charging ? 'c' : '-').append(',')
                    .append(wifiWord(member.wifiRssiDbm)).append(',').append(member.appVersion)
                    .append(member.statsOverlay ? ",s" : ",-");
        }
        return key.toString();
    }
}
