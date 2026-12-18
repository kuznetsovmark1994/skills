package org.example.proxy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import javax.net.SocketFactory;
import org.junit.Test;

public class PoolTest {
    private static String item(String tag, String host, int lte, boolean udp) {
        String outbound = udp
                ? "{\"protocol\":\"hysteria\",\"settings\":{\"address\":\"" + host + "\",\"port\":443,\"version\":2},"
                  + "\"streamSettings\":{\"network\":\"hysteria\",\"security\":\"tls\"}}"
                : SmartProxyTest.reality(host);
        return "{\"tag\":\"" + tag + "\",\"label\":\"" + tag + "\",\"remote\":\"" + host + ":443\","
                + "\"transport\":\"" + (udp ? "udp" : "tcp") + "\",\"lte\":" + lte + ",\"outbound\":" + outbound + "}";
    }

    /** 8 regular exits on 4 addresses, 3 LTE TCP, 2 LTE UDP, 1 bad item, our two fallbacks. */
    private static String catalogJson() {
        List<String> items = new ArrayList<>();
        for (int i = 0; i < 8; i++) items.add(item("r" + i, "198.51.100." + (i / 2), 0, false));
        for (int i = 0; i < 3; i++) items.add(item("l" + i, "192.0.2." + i, 1, false));
        for (int i = 0; i < 2; i++) items.add(item("u" + i, "192.0.2." + (10 + i), 1, true));
        items.add("{\"tag\":\"BAD TAG\",\"remote\":\"x\",\"outbound\":{}}");
        items.add(item("own_udp", "203.0.113.2", 0, false));
        items.add(item("own_relay", "203.0.113.3", 0, false));
        return "{\"version\":\"v1\",\"exits\":[" + String.join(",", items) + "]}";
    }

    private static List<String> tags(List<Servers.Server> list) {
        List<String> out = new ArrayList<>();
        for (Servers.Server s : list) out.add(s.tag);
        return out;
    }

    @Test public void catalogSkipsBadItemsAndKeepsOrder() throws Exception {
        List<Servers.Server> catalog = Catalog.parse(catalogJson());
        assertEquals(15, catalog.size());
        assertEquals("r0", catalog.get(0).tag);
        assertEquals(1, Servers.find(catalog, "l0").lte);
        assertTrue(Servers.find(catalog, "u0").udp);
    }

    @Test public void fastestRegularFirstThenLteThenOwn() throws Exception {
        List<Servers.Server> catalog = Catalog.parse(catalogJson());
        Map<String, Long> ping = new HashMap<>();
        long[] ms = {90, 90, 30, 30, 60, 60, 10, 10};
        for (int i = 0; i < 8; i++) ping.put("r" + i, ms[i]);
        ping.put("l0", 50L); ping.put("l1", 5L);                // l2 did not answer
        List<Servers.Server> pool = Pool.build(catalog, ping, "", Collections.emptySet());
        assertEquals(Arrays.asList("r6", "r7", "r2", "r3", "r4", "r5", "l1", "l0", "u0", "u1", "own_udp", "own_relay"), tags(pool));
        assertEquals(0, Servers.find(pool, "r6").lte);
        assertEquals("LTE ranks follow the ping", 1, Servers.find(pool, "l1").lte);
        assertEquals(2, Servers.find(pool, "l0").lte);
        assertEquals(Arrays.asList("l1", "l0", "u0", "u1"), Whitelist.order(pool));
    }

    @Test public void atMostTwoPerAddress() throws Exception {
        List<Servers.Server> catalog = Catalog.parse(catalogJson());
        Map<String, Long> ping = new HashMap<>();
        for (int i = 0; i < 8; i++) ping.put("r" + i, 10L);    // four addresses, two exits each
        List<Servers.Server> pool = Pool.build(catalog, ping, "", Collections.emptySet());
        Map<String, Integer> perHost = new HashMap<>();
        for (Servers.Server s : pool) perHost.merge(s.host, 1, Integer::sum);
        for (int n : perHost.values()) assertTrue(n <= Pool.PER_HOST);
    }

    @Test public void noPingFallsBackToCatalogOrderAndKeepsActive() throws Exception {
        List<Servers.Server> catalog = Catalog.parse(catalogJson());
        List<Servers.Server> pool = Pool.build(catalog, Collections.emptyMap(), "r7", Collections.emptySet());
        List<String> got = tags(pool);
        assertEquals(Arrays.asList("r0", "r1", "r2", "r3", "r4", "r5", "r7"), got.subList(0, 7));
        assertTrue(got.contains("own_udp"));
    }

    @Test public void failedExitsAreLeftOutWhileOthersRemain() throws Exception {
        List<Servers.Server> catalog = Catalog.parse(catalogJson());
        Map<String, Long> ping = new HashMap<>();
        for (int i = 0; i < 8; i++) ping.put("r" + i, 10L + i);
        List<Servers.Server> pool = Pool.build(catalog, ping, "r0",
                new HashSet<>(Arrays.asList("r0", "r1", "r2", "l0")));
        List<String> got = tags(pool);
        assertFalse(got.contains("r0"));
        assertFalse(got.contains("r1"));
        assertFalse(got.contains("l0"));
        assertEquals("r3", got.get(0));
        assertTrue("own fallbacks always stay", got.contains("own_udp") && got.contains("own_relay"));
    }

    @Test public void pingMeasuresReachableTcpOnly() throws Exception {
        try (ServerSocket open = new ServerSocket(0)) {
            String json = "[" + item("a", "127.0.0.1", 0, false).replace("127.0.0.1:443", "127.0.0.1:" + open.getLocalPort())
                    + "," + item("b", "127.0.0.1", 0, false).replace("127.0.0.1:443", "127.0.0.1:1")
                    + "," + item("c", "127.0.0.1", 1, true) + "]";
            Map<String, Long> ping = Pinger.ping(Servers.parse(json), SocketFactory.getDefault(), 1000);
            assertTrue(ping.containsKey("a"));
            assertFalse("closed port", ping.containsKey("b"));
            assertFalse("UDP exits are not pinged", ping.containsKey("c"));
        }
    }
}
