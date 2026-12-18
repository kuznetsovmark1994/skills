package org.example.proxy;

import static org.junit.Assert.*;
import java.util.Set;
import org.junit.Test;

public class RoutingPolicyTest {
    @Test public void capturesOnlyRequestedAppsAndKeepsCarAndRussianAppsDirect() {
        Set<String> installed = Set.of("org.telegram.messenger", "com.google.android.youtube",
                "com.instagram.android", "com.openai.chatgpt", "com.google.android.projection.gearhead",
                "com.google.android.gms", "ru.yandex.music", "ru.yandex.yandexnavi", "ru.oneme.app",
                "org.example.proxy", "com.android.chrome");
        assertEquals(Set.of("org.telegram.messenger", "com.google.android.youtube",
                "com.instagram.android", "com.openai.chatgpt"), RoutingPolicy.targets(installed));
    }

    @Test public void omitsMissingAppsInsteadOfBreakingVpnPreparation() {
        assertEquals(Set.of("com.instagram.android"),
                RoutingPolicy.targets(Set.of("com.instagram.android", "ru.yandex.music")));
    }

    @Test public void acceptsDirectlyDownloadedTelegramPackage() {
        assertEquals(Set.of("org.telegram.messenger.web"),
                RoutingPolicy.targets(Set.of("org.telegram.messenger.web")));
    }

    @Test(expected = IllegalStateException.class)
    public void refusesEmptyAllowedListWhichWouldTunnelTheWholePhone() {
        RoutingPolicy.targets(Set.of("ru.yandex.music"));
    }

    private static long ip(String text) {
        long value = 0;
        for (String part : text.split("\\.")) value = (value << 8) | Integer.parseInt(part);
        return value;
    }
    private static boolean covered(java.util.List<String> routes, String address) {
        for (String route : routes) {
            String[] parts = route.split("/");
            int length = Integer.parseInt(parts[1]);
            long mask = length == 0 ? 0 : (0xFFFFFFFFL << (32 - length)) & 0xFFFFFFFFL;
            if ((ip(address) & mask) == ip(parts[0])) return true;
        }
        return false;
    }

    @Test public void localNetworksIncludingAndroidAutoWifiDirectAreExcluded() {
        assertTrue(RoutingPolicy.LOCAL_V4.containsAll(java.util.List.of(
                "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "169.254.0.0/16")));
        assertTrue(RoutingPolicy.LOCAL_V6.containsAll(java.util.List.of("fc00::/7", "fe80::/10")));
        assertFalse("carrier NAT is not a local network", RoutingPolicy.LOCAL_V4.contains("100.64.0.0/10"));
    }

    @Test public void routesBeforeAndroid13CoverInternetButNotLocalNetworks() {
        java.util.List<String> routes = RoutingPolicy.ipv4RoutesWithoutLocal();
        for (String local : new String[]{"10.1.2.3", "172.16.0.1", "172.31.255.254", "192.168.49.1",
                "192.168.1.1", "169.254.10.10", "224.0.0.251", "239.255.255.250"})
            assertFalse(local, covered(routes, local));
        for (String internet : new String[]{"1.1.1.1", "8.8.8.8", "100.64.0.1", "172.15.255.255",
                "172.32.0.1", "192.167.255.255", "192.169.0.1", "149.154.167.50", "255.255.255.254"})
            assertTrue(internet, covered(routes, internet));
        assertTrue("minimal list: " + routes.size(), routes.size() < 64);
    }
}
