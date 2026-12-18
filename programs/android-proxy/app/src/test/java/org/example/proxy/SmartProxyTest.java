package org.example.proxy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public class SmartProxyTest {
    static String reality(String address) {
        return "{\"protocol\":\"vless\",\"settings\":{\"vnext\":[{\"address\":\"" + address + "\",\"port\":443,"
                + "\"users\":[{\"id\":\"test-only-not-a-credential\",\"encryption\":\"none\",\"flow\":\"xtls-rprx-vision\"}]}]},"
                + "\"streamSettings\":{\"network\":\"raw\",\"security\":\"reality\",\"realitySettings\":{\"serverName\":\"www.example.com\"},"
                + "\"sockopt\":{\"interface\":\"en0\"}}}";
    }
    static String kcp(String address) {
        return "{\"protocol\":\"vless\",\"settings\":{\"vnext\":[{\"address\":\"" + address + "\",\"port\":443,"
                + "\"users\":[{\"id\":\"test-only-not-a-credential\",\"encryption\":\"none\"}]}]},"
                + "\"streamSettings\":{\"network\":\"kcp\",\"security\":\"none\",\"kcpSettings\":{\"congestion\":true}}}";
    }
    static String serversJson() {
        return "[{\"tag\":\"own\",\"label\":\"Own server\",\"remote\":\"203.0.113.1:443\",\"outbound\":" + reality("203.0.113.1") + "},"
                + "{\"tag\":\"own_udp\",\"label\":\"Own server UDP\",\"remote\":\"203.0.113.2:443\",\"transport\":\"udp\",\"outbound\":" + kcp("203.0.113.2") + "},"
                + "{\"tag\":\"own2\",\"label\":\"Own server 2\",\"remote\":\"203.0.113.3:443\",\"outbound\":" + reality("203.0.113.3") + "}]";
    }

    @Test public void parsesExitsInPriorityOrder() throws Exception {
        List<Servers.Server> servers = Servers.parse(serversJson());
        assertEquals(3, servers.size());
        assertEquals("own", servers.get(0).tag);
        assertTrue(servers.get(1).udp);
        assertEquals("203.0.113.3", servers.get(2).host);
        assertEquals("Own server 2", Servers.find(servers, "own2").label);
    }

    @Test public void rejectsUnencryptedTcpExitsAndBadTags() {
        String[] bad = {
            "[{\"tag\":\"x\",\"remote\":\"203.0.113.1:443\",\"outbound\":" + kcp("203.0.113.1").replace("\"kcp\"", "\"raw\"") + "}]",
            "[{\"tag\":\"Bad Tag\",\"remote\":\"203.0.113.1:443\",\"outbound\":" + reality("203.0.113.1") + "}]",
            "[{\"tag\":\"x\",\"remote\":\"203.0.113.1:443\",\"transport\":\"udp\",\"outbound\":" + reality("203.0.113.1") + "}]",
            "[]"};
        for (String json : bad) {
            try { Servers.parse(json); fail("accepted " + json); } catch (Exception expected) { /* ok */ }
        }
    }

    @Test public void coreRoutesTunToActiveExitAndEachProbeToItsOwnExit() throws Exception {
        List<Servers.Server> servers = Servers.parse(serversJson());
        Map<String, Integer> ports = new LinkedHashMap<>();
        ports.put("own", 40001); ports.put("own_udp", 40002); ports.put("own2", 40003);
        Map<String, Probe.Socks> socks = new LinkedHashMap<>();
        socks.put("own", new Probe.Socks(41001, "a", "1")); socks.put("own_udp", new Probe.Socks(41002, "b", "2"));
        socks.put("own2", new Probe.Socks(41003, "c", "3"));
        JSONObject config = new JSONObject(CoreConfig.multi(servers, ports, socks, "own_udp", "/d/a", "/d/e"));
        JSONArray outbounds = config.getJSONArray("outbounds");
        assertEquals(3, outbounds.length());
        for (int i = 0; i < 3; i++) {
            JSONObject vnext = outbounds.getJSONObject(i).getJSONObject("settings").getJSONArray("vnext").getJSONObject(0);
            assertEquals("Every exit dials its loopback relay", "127.0.0.1", vnext.getString("address"));
            assertEquals(40001 + i, vnext.getInt("port"));
            assertFalse(outbounds.getJSONObject(i).getJSONObject("streamSettings").has("sockopt"));
        }
        assertEquals("www.example.com", outbounds.getJSONObject(0).getJSONObject("streamSettings")
                .getJSONObject("realitySettings").getString("serverName"));
        JSONArray inbounds = config.getJSONArray("inbounds");
        assertEquals(4, inbounds.length());
        JSONObject sniffing = inbounds.getJSONObject(0).getJSONObject("sniffing");
        assertTrue(sniffing.getBoolean("enabled"));
        assertFalse("Exit gets the site name, so exits without IPv6 still work", sniffing.getBoolean("routeOnly"));
        for (int i = 1; i < 4; i++) {
            assertEquals("127.0.0.1", inbounds.getJSONObject(i).getString("listen"));
            assertEquals("password", inbounds.getJSONObject(i).getJSONObject("settings").getString("auth"));
        }
        JSONArray rules = config.getJSONObject("routing").getJSONArray("rules");
        JSONObject last = rules.getJSONObject(rules.length() - 1);
        assertEquals("tun", last.getJSONArray("inboundTag").getString(0));
        assertEquals("own_udp", last.getString("outboundTag"));
        assertEquals("own2", rules.getJSONObject(2).getString("outboundTag"));
        assertEquals("probe_own2", rules.getJSONObject(2).getJSONArray("inboundTag").getString(0));
        assertEquals("/d/a", config.getJSONObject("log").getString("access"));
    }

    @Test public void hysteriaExitGoesThroughItsLoopbackRelay() throws Exception {
        String hysteria = "{\"protocol\":\"hysteria\",\"settings\":{\"address\":\"203.0.113.9\",\"port\":27020,\"version\":2},"
                + "\"streamSettings\":{\"network\":\"hysteria\",\"hysteriaSettings\":{\"version\":2,\"auth\":\"test-only\"},"
                + "\"security\":\"tls\",\"tlsSettings\":{\"serverName\":\"hy.example.com\",\"alpn\":[\"h3\"]},"
                + "\"finalmask\":{\"udp\":[{\"type\":\"salamander\",\"settings\":{\"password\":\"test-only\"}}]}}}";
        List<Servers.Server> servers = Servers.parse("[{\"tag\":\"de_udp\",\"label\":\"UDP\",\"remote\":\"203.0.113.9:27020\","
                + "\"transport\":\"udp\",\"outbound\":" + hysteria + "}]");
        assertTrue(servers.get(0).udp);
        Map<String, Integer> ports = new LinkedHashMap<>(); ports.put("de_udp", 40100);
        Map<String, Probe.Socks> socks = new LinkedHashMap<>(); socks.put("de_udp", new Probe.Socks(41100, "u", "p"));
        JSONObject outbound = new JSONObject(CoreConfig.multi(servers, ports, socks, "de_udp", "/a", "/e"))
                .getJSONArray("outbounds").getJSONObject(0);
        assertEquals("127.0.0.1", outbound.getJSONObject("settings").getString("address"));
        assertEquals(40100, outbound.getJSONObject("settings").getInt("port"));
        assertEquals("hy.example.com", outbound.getJSONObject("streamSettings").getJSONObject("tlsSettings").getString("serverName"));
        assertTrue("The UDP mask stays", outbound.getJSONObject("streamSettings").has("finalmask"));
        try {
            Servers.parse("[{\"tag\":\"x\",\"remote\":\"203.0.113.9:27020\",\"outbound\":" + hysteria + "}]");
            fail("Hysteria over the TCP relay must be refused");
        } catch (IllegalArgumentException expected) { /* ok */ }
    }

    @Test public void staysOnAHealthyExit() {
        ServerChoice choice = new ServerChoice();
        List<String> order = Arrays.asList("own", "own_udp", "own2");
        choice.record("own", true, 120, -1, "");
        choice.record("own_udp", true, 40, -1, "");
        assertEquals("own", choice.decide("own", order, "", false).next);
        assertEquals("healthy", choice.decide("own", order, "", false).reason);
    }

    @Test public void movesAfterTwoFailedRoundsToTheFastestHealthyExit() {
        ServerChoice choice = new ServerChoice();
        List<String> order = Arrays.asList("own", "own_udp", "own2");
        for (int i = 0; i < 2; i++) {
            choice.record("own", true, 100, -1, "");
            choice.record("own_udp", true, 90, -1, "");
            choice.record("own2", true, 150, -1, "");
        }
        choice.record("own", false, -1, 18000, "stall");
        choice.record("own_udp", true, 90, -1, "");
        choice.record("own2", true, 60, -1, "");
        ServerChoice.Decision first = choice.decide("own", order, "", false);
        assertEquals("One failure alone is only watched", "own", first.next);
        assertEquals("watching", first.reason);
        choice.record("own", false, -1, -1, "SocketTimeoutException");
        choice.record("own_udp", true, 90, -1, "");
        choice.record("own2", true, 60, -1, "");
        ServerChoice.Decision second = choice.decide("own", order, "", false);
        assertEquals("own2", second.next);
        assertEquals("probes_failed", second.reason);
    }

    @Test public void oneFailureConfirmedByLiveTrafficOrRightAfterStartMovesAtOnce() {
        ServerChoice choice = new ServerChoice();
        List<String> order = Arrays.asList("own", "own_udp");
        choice.record("own", true, 100, -1, "");
        choice.record("own_udp", true, 80, -1, "");
        choice.record("own", false, -1, -1, "stall");
        choice.record("own_udp", true, 80, -1, "");
        assertEquals("own_udp", choice.decide("own", order, "", true).next);

        ServerChoice fresh = new ServerChoice();
        fresh.record("own", false, -1, -1, "stall");
        fresh.record("own_udp", true, 80, -1, "");
        assertEquals("own_udp", fresh.decide("own", order, "", false).next);
    }

    @Test public void keepsTheExitWhenNothingElseIsHealthyAndObeysThePin() {
        ServerChoice choice = new ServerChoice();
        List<String> order = Arrays.asList("own", "own_udp");
        choice.record("own", false, -1, -1, "stall"); choice.record("own", false, -1, -1, "stall");
        choice.record("own_udp", false, -1, -1, "timeout");
        assertEquals("own", choice.decide("own", order, "", false).next);
        assertEquals("no_healthy_alternative", choice.decide("own", order, "", false).reason);
        assertEquals("own_udp", choice.decide("own", order, "own_udp", false).next);
        assertEquals("own", choice.decide("own", order, "unknown", false).next);
    }

    /** 0.9.2 «careful return»: order like 0.7.0 — provider exits first, then our own servers. */
    private static final List<String> ORDER = Arrays.asList("de", "fi", "de2", "de_udp", "own_udp", "own_relay");

    private static void round(ServerChoice choice, boolean de, boolean fi, boolean own_udp) {
        choice.record("de", de, de ? 120 : -1, -1, de ? "" : "timeout");
        choice.record("fi", fi, fi ? 110 : -1, -1, fi ? "" : "timeout");
        choice.record("de2", true, 130, -1, "");
        choice.record("de_udp", true, 160, -1, "");
        choice.record("own_udp", own_udp, own_udp ? 60 : -1, -1, own_udp ? "" : "timeout");
        choice.record("own_relay", true, 140, -1, "");
    }

    /** Check through a candidate: records which exits were checked, passes for the given ones. */
    private static java.util.function.Predicate<String> check(List<String> calls, String... passing) {
        List<String> ok = Arrays.asList(passing);
        return tag -> { calls.add(tag); return ok.contains(tag); };
    }

    @Test public void staysOnAProviderExitAndNeverHopsBetweenProviderExits() {
        AtomicLong now = new AtomicLong(0);
        ServerChoice choice = new ServerChoice(now::get);
        List<String> calls = new java.util.ArrayList<>();
        for (int i = 0; i < 8; i++) {
            round(choice, true, true, true);
            now.addAndGet(90_000);
            assertEquals("de", choice.decide("de", ORDER, "", false, check(calls, "de", "fi")).next);
            // on fi with de healthy: no return between provider exits (finding 6)
            ServerChoice.Decision d = choice.decide("fi", ORDER, "", false, check(calls, "de", "fi"));
            assertEquals("fi", d.next);
            assertEquals("healthy", d.reason);
        }
        assertTrue("no checks at all", calls.isEmpty());
    }

    @Test public void fallsBackOnFailureAsBefore() {
        AtomicLong now = new AtomicLong(0);
        ServerChoice choice = new ServerChoice(now::get);
        round(choice, true, true, true);
        round(choice, false, false, true);
        assertEquals("watching", choice.decide("de", ORDER, "", false, t -> true).reason);
        round(choice, false, false, true);
        ServerChoice.Decision d = choice.decide("de", ORDER, "", false, t -> true);
        assertEquals("probes_failed", d.reason);
        assertEquals("own_udp", d.next);   // the fastest healthy one, unchanged 0.7.0 rule
    }

    @Test public void returnsFromAFallbackAfterHealthyRoundsAndAPassedCheck() {
        AtomicLong now = new AtomicLong(0);
        ServerChoice choice = new ServerChoice(now::get);
        List<String> calls = new java.util.ArrayList<>();
        for (int i = 1; i < ServerChoice.PRIMARY_STREAK; i++) {
            round(choice, true, true, true);
            now.addAndGet(90_000);
            assertEquals("own_udp", choice.decide("own_udp", ORDER, "", false, check(calls, "de")).next);
        }
        assertTrue(calls.isEmpty());
        round(choice, true, true, true);
        now.addAndGet(90_000);
        ServerChoice.Decision d = choice.decide("own_udp", ORDER, "", false, check(calls, "de"));
        assertEquals("de", d.next);
        assertEquals("prefer_primary", d.reason);
        assertEquals(Arrays.asList("de"), calls);
        // without a way to check, no return at all
        ServerChoice other = new ServerChoice(now::get);
        for (int i = 0; i < 5; i++) round(other, true, true, true);
        assertEquals("own_udp", other.decide("own_udp", ORDER, "", false).next);
    }

    @Test public void failedCheckBlocksTheExitAndBacksOffGlobally() {
        AtomicLong now = new AtomicLong(0);
        ServerChoice choice = new ServerChoice(now::get);
        List<String> calls = new java.util.ArrayList<>();
        for (int i = 0; i < 3; i++) round(choice, true, true, true);
        ServerChoice.Decision d = choice.decide("own_udp", ORDER, "", false, check(calls, "de_udp"));
        assertEquals("own_udp", d.next);
        assertEquals("primary_check_failed", d.reason);
        assertEquals(Arrays.asList("de"), calls);
        // global back-off 15 min: no checks of any exit meanwhile
        for (int i = 0; i < 9; i++) {
            now.addAndGet(90_000);
            round(choice, true, true, true);
            assertEquals("own_udp", choice.decide("own_udp", ORDER, "", false, check(calls, "de_udp")).next);
        }
        assertEquals(1, calls.size());
        now.addAndGet(90_000);
        round(choice, true, true, true);
        choice.decide("own_udp", ORDER, "", false, check(calls, "de_udp"));
        assertEquals("de is blocked for 30 min, fi is next", "fi", calls.get(1));
    }

    @Test public void probationSendsTheTrafficStraightBack() {
        AtomicLong now = new AtomicLong(0);
        ServerChoice choice = new ServerChoice(now::get);
        for (int i = 0; i < 3; i++) round(choice, true, true, true);
        assertEquals("de", choice.decide("own_udp", ORDER, "", false, t -> true).next);
        now.addAndGet(90_000);
        round(choice, true, true, true);
        ServerChoice.Decision back = choice.decide("de", ORDER, "", true, t -> true);   // live traffic dies on de
        assertEquals("own_udp", back.next);
        assertEquals("return_failed", back.reason);
        // de is blocked now; later returns go elsewhere, and only after the holds
        List<String> calls = new java.util.ArrayList<>();
        for (int i = 0; i < 6; i++) {
            now.addAndGet(90_000);
            round(choice, true, true, true);
            assertEquals("own_udp", choice.decide("own_udp", ORDER, "", false, check(calls)).next);
        }
        assertTrue("10 min hold after the failed return", calls.isEmpty());
    }

    @Test public void probationEndsQuietlyWhenTheReturnHolds() {
        AtomicLong now = new AtomicLong(0);
        ServerChoice choice = new ServerChoice(now::get);
        for (int i = 0; i < 3; i++) round(choice, true, true, true);
        assertEquals("de", choice.decide("own_udp", ORDER, "", false, t -> true).next);
        for (int i = 0; i < 10; i++) {
            now.addAndGet(90_000);
            round(choice, true, true, true);
            assertEquals("de", choice.decide("de", ORDER, "", false, t -> true).next);
        }
        // after probation a single failed round is only watched again (0.7.0 rule)
        round(choice, false, true, true);
        assertEquals("watching", choice.decide("de", ORDER, "", false, t -> true).reason);
    }

    @Test public void bestSkipsExitsWithRecentlyBrokenLiveTraffic() {
        AtomicLong now = new AtomicLong(0);
        ServerChoice choice = new ServerChoice(now::get);
        round(choice, true, true, true);
        choice.decide("own_udp", ORDER, "", true, null);   // own_udp: probes ok, live broken
        round(choice, false, true, true);
        round(choice, false, true, true);
        ServerChoice.Decision d = choice.decide("de", ORDER, "", false, null);
        assertEquals("probes_failed", d.reason);
        assertEquals("fi", d.next);   // own_udp is the fastest, but its live traffic broke a moment ago
        // nothing else left: the broken one still counts
        ServerChoice lonely = new ServerChoice(now::get);
        List<String> two = Arrays.asList("de", "own_udp");
        lonely.record("de", true, 100, -1, ""); lonely.record("own_udp", true, 60, -1, "");
        lonely.decide("own_udp", two, "", true, null);
        lonely.record("de", false, -1, -1, "x"); lonely.record("own_udp", true, 60, -1, "");
        lonely.record("de", false, -1, -1, "x"); lonely.record("own_udp", true, 60, -1, "");
        assertEquals("own_udp", lonely.decide("de", two, "", false, null).next);
    }

    @Test public void networkChangeRestartsTheStreaks() {
        AtomicLong now = new AtomicLong(0);
        ServerChoice choice = new ServerChoice(now::get);
        List<String> calls = new java.util.ArrayList<>();
        for (int i = 0; i < 3; i++) round(choice, true, true, true);
        choice.networkChanged();
        round(choice, true, true, true);
        assertEquals("own_udp", choice.decide("own_udp", ORDER, "", false, check(calls, "de")).next);
        assertTrue(calls.isEmpty());
    }

    @Test public void pinStillOverridesEverything() {
        AtomicLong now = new AtomicLong(0);
        ServerChoice choice = new ServerChoice(now::get);
        for (int i = 0; i < 5; i++) round(choice, true, true, true);
        ServerChoice.Decision d = choice.decide("own_udp", ORDER, "own_udp", false, t -> true);
        assertEquals("own_udp", d.next);
        assertEquals("pinned", d.reason);
        assertEquals("fi", choice.decide("de", ORDER, "fi", false, t -> true).next);
    }

    @Test public void blocksAndHoldsSurviveARestart() {
        AtomicLong now = new AtomicLong(0);
        ServerChoice choice = new ServerChoice(now::get);
        for (int i = 0; i < 3; i++) round(choice, true, true, true);
        choice.decide("own_udp", ORDER, "", false, t -> false);   // de check fails: block + back-off
        String state = choice.exportState();
        ServerChoice restarted = new ServerChoice(now::get);
        restarted.importState(state);
        List<String> calls = new java.util.ArrayList<>();
        now.addAndGet(16 * 60_000L);   // global back-off over, de still blocked (30 min)
        for (int i = 0; i < 3; i++) round(restarted, true, true, true);
        restarted.decide("own_udp", ORDER, "", false, check(calls));
        assertEquals(Arrays.asList("fi"), calls);
        restarted.importState("garbage;b.x=1");   // a damaged record is ignored
    }

    @Test public void brokenLiveTrafficRightAfterANetworkChangeMovesOnlyIfTheActiveExitFailsTheCheck() {
        AtomicLong now = new AtomicLong(0);
        ServerChoice choice = new ServerChoice(now::get);
        for (int i = 0; i < 3; i++) round(choice, true, true, true);
        choice.decide("own_udp", ORDER, "", true, null);   // own_udp's live traffic broke long ago
        now.addAndGet(20 * 60_000L);
        choice.networkChanged();                         // Wi-Fi -> LTE
        now.addAndGet(90_000);
        round(choice, true, true, true);
        List<String> calls = new java.util.ArrayList<>();
        // noise only: live window broken, but the 256 KB check through de passes — stay (0.9.4)
        ServerChoice.Decision noise = choice.decide("de", ORDER, "", true, check(calls, "de"));
        assertEquals("de", noise.next);
        assertEquals(Arrays.asList("de"), calls);
        // really broken: the check through de fails too — move at once
        now.addAndGet(90_000);
        round(choice, true, true, true);
        ServerChoice.Decision d = choice.decide("de", ORDER, "", true, check(calls));
        assertEquals("live_broken_after_net_change", d.reason);
        assertEquals("own_udp", d.next);   // fastest healthy; own_udp's old live break (20 min ago) no longer counts
        // without a check no escape at all
        now.addAndGet(90_000);
        round(choice, true, true, true);
        assertEquals("fi", choice.decide("fi", ORDER, "", true, null).next);
        // outside the 10 min window the 0.7.0 rule is back: a broken live window alone only watches
        now.addAndGet(ServerChoice.NET_ESCAPE_MS);
        round(choice, true, true, true);
        ServerChoice.Decision later = choice.decide("fi", ORDER, "", true, check(calls));
        assertEquals("fi", later.next);
        assertEquals("live_bad_probe_ok", later.reason);
    }

    @Test public void aFallbackNeverEscapesToAProviderExit() {
        AtomicLong now = new AtomicLong(0);
        ServerChoice choice = new ServerChoice(now::get);
        for (int i = 0; i < 3; i++) round(choice, true, true, true);
        choice.networkChanged();
        now.addAndGet(90_000);
        round(choice, true, true, true);
        ServerChoice.Decision d = choice.decide("own_udp", ORDER, "", true, t -> false);
        assertEquals("own_relay", d.next);   // only another fallback, never de/fi
        assertEquals("live_broken_after_net_change", d.reason);
        ServerChoice onlyOne = new ServerChoice(now::get);
        List<String> order = Arrays.asList("de", "own_udp");
        onlyOne.record("de", true, 100, -1, ""); onlyOne.record("own_udp", true, 60, -1, "");
        onlyOne.networkChanged();
        assertEquals("own_udp", onlyOne.decide("own_udp", order, "", true, t -> false).next);   // no fallback left — stay
    }

    @Test public void probationSurvivesARestart() {
        AtomicLong now = new AtomicLong(0);
        ServerChoice choice = new ServerChoice(now::get);
        for (int i = 0; i < 3; i++) round(choice, true, true, true);
        assertEquals("de", choice.decide("own_udp", ORDER, "", false, t -> true).next);
        ServerChoice restarted = new ServerChoice(now::get);
        restarted.importState(choice.exportState());
        now.addAndGet(90_000);
        round(restarted, true, true, true);
        ServerChoice.Decision back = restarted.decide("de", ORDER, "", true, t -> true);
        assertEquals("own_udp", back.next);
        assertEquals("return_failed", back.reason);
        ServerChoice clean = new ServerChoice(now::get);
        clean.importState("failover=1;rfrom=own_udp");   // half a probation record is dropped
        round(clean, true, true, true);
        assertEquals("live_bad_probe_ok", clean.decide("de", ORDER, "", true, null).reason);
    }

    /** Like the reviewer's harness: primary TCP exits pass the tiny probe but carry nothing (seen on LTE). */
    @Test public void deadInPracticeExitsCauseNoBouncing() {
        java.util.Set<String> dead = new java.util.HashSet<>(Arrays.asList("de", "fi", "de2", "own_relay"));
        AtomicLong now = new AtomicLong(0);
        ServerChoice choice = new ServerChoice(now::get);
        String active = "own_udp";
        int switches = 0; long broken = 0;
        while (now.get() < 3 * 3600_000L) {
            for (String tag : ORDER) choice.record(tag, true, 140, -1, "");
            ServerChoice.Decision d = choice.decide(active, ORDER, "", dead.contains(active), tag -> !dead.contains(tag));
            if (d.switches(active)) { switches++; active = d.next; }
            long step = 90_000;
            if (dead.contains(active)) broken += step;
            now.addAndGet(step);
        }
        assertEquals("one move to the working provider exit (de_udp)", 1, switches);
        assertEquals("de_udp", active);
        assertEquals(0, broken);
    }

    @Test public void liveWindowNeedsClearlyMoreBadThanGood() {
        ServerChoice choice = new ServerChoice();
        for (int i = 0; i < 7; i++) choice.live("own", true);
        choice.live("own", false);
        assertTrue(ServerChoice.liveLooksBroken(choice.takeLive("own")));
        assertFalse("Window resets", ServerChoice.liveLooksBroken(choice.takeLive("own")));
        for (int i = 0; i < 6; i++) { choice.live("own", true); choice.live("own", false); }
        assertFalse(ServerChoice.liveLooksBroken(choice.takeLive("own")));
    }

    @Test public void udpRelayCarriesDatagramsBothWaysAndCounts() throws Exception {
        try (DatagramSocket echo = new DatagramSocket(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))) {
            Thread server = new Thread(() -> {
                byte[] buffer = new byte[2048];
                try {
                    for (int i = 0; i < 3; i++) {
                        DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                        echo.receive(packet);
                        echo.send(new DatagramPacket(packet.getData(), packet.getLength(), packet.getSocketAddress()));
                    }
                } catch (Exception ignored) { /* test ends */ }
            });
            server.setDaemon(true); server.start();
            AtomicLong reported = new AtomicLong(-1);
            UdpRelay relay = new UdpRelay(socket -> { }, new InetSocketAddress("127.0.0.1", echo.getLocalPort()),
                    (up, down, ms, end) -> reported.set(down));
            try (DatagramSocket client = new DatagramSocket()) {
                client.setSoTimeout(3000);
                for (int i = 0; i < 3; i++) {
                    byte[] data = ("kcp-" + i).getBytes();
                    client.send(new DatagramPacket(data, data.length, InetAddress.getByName("127.0.0.1"), relay.port()));
                    DatagramPacket back = new DatagramPacket(new byte[64], 64);
                    client.receive(back);
                    assertEquals("kcp-" + i, new String(back.getData(), 0, back.getLength()));
                }
                assertEquals("One upstream per local source", 1, relay.sessions());
            } finally { relay.close(); }
        }
    }
}
