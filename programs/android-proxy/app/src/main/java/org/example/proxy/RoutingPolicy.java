package org.example.proxy;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

final class RoutingPolicy {
    static final List<String> PACKAGES = Collections.unmodifiableList(Arrays.asList(
            "org.telegram.messenger", "org.telegram.messenger.web", "com.google.android.youtube",
            "com.instagram.android", "com.openai.chatgpt"));

    static Set<String> targets(Set<String> installed) {
        Set<String> result = new LinkedHashSet<>(PACKAGES);
        result.retainAll(installed);
        // Android treats an empty allowed list as all apps, including Android Auto.
        if (result.isEmpty()) throw new IllegalStateException("No target apps installed");
        return Collections.unmodifiableSet(result);
    }

    /**
     * Never sent into the TUN: private LANs (car Wi-Fi, Wi-Fi Direct 192.168.49.0/24 of
     * wireless Android Auto), link-local and multicast. 100.64.0.0/10 (carrier NAT) is
     * not local and stays routed.
     */
    static final List<String> LOCAL_V4 = Collections.unmodifiableList(Arrays.asList(
            "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "169.254.0.0/16", "224.0.0.0/4"));
    static final List<String> LOCAL_V6 = Collections.unmodifiableList(Arrays.asList(
            "fc00::/7", "fe80::/10", "ff00::/8"));

    /**
     * Android before 13 has no excludeRoute: the IPv4 routes are 0.0.0.0/0 minus LOCAL_V4
     * as a minimal CIDR list. IPv6 uses global unicast 2000::/3, which excludes LOCAL_V6.
     */
    static List<String> ipv4RoutesWithoutLocal() {
        List<long[]> excluded = new ArrayList<>();
        for (String prefix : LOCAL_V4) {
            String[] parts = prefix.split("/");
            int length = Integer.parseInt(parts[1]);
            long start = ipv4(parts[0]);
            excluded.add(new long[]{start, start + (1L << (32 - length)) - 1});
        }
        List<String> routes = new ArrayList<>();
        split(0, 0, excluded, routes);
        return Collections.unmodifiableList(routes);
    }
    static final String IPV6_GLOBAL = "2000::/3";

    private static void split(long start, int length, List<long[]> excluded, List<String> out) {
        long end = start + (1L << (32 - length)) - 1;
        boolean overlaps = false;
        for (long[] range : excluded) {
            if (range[0] <= start && end <= range[1]) return;
            if (range[0] <= end && start <= range[1]) overlaps = true;
        }
        if (!overlaps) { out.add(text(start) + "/" + length); return; }
        split(start, length + 1, excluded, out);
        split(start + (1L << (31 - length)), length + 1, excluded, out);
    }
    private static long ipv4(String address) {
        long value = 0;
        for (String part : address.split("\\.")) value = (value << 8) | Integer.parseInt(part);
        return value;
    }
    private static String text(long value) {
        return ((value >> 24) & 255) + "." + ((value >> 16) & 255) + "." + ((value >> 8) & 255) + "." + (value & 255);
    }
}
