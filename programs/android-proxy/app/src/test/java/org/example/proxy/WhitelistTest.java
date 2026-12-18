package org.example.proxy;

import static org.junit.Assert.*;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.Test;

/** Mobile internet under an operator whitelist (modelled on a real field log). */
public class WhitelistTest {
    private static final String OUT = "{\"protocol\":\"vless\",\"settings\":{\"vnext\":[{\"address\":\"127.0.0.1\",\"port\":1,"
            + "\"users\":[{\"id\":\"00000000-0000-0000-0000-000000000000\",\"encryption\":\"none\"}]}]},"
            + "\"streamSettings\":{\"network\":\"tcp\",\"security\":\"reality\",\"realitySettings\":{\"serverName\":\"a.b\","
            + "\"publicKey\":\"k\",\"shortId\":\"\",\"fingerprint\":\"qq\"}}}";

    @Test public void uncheckedCellIsUsedOnlyWhenNothingIsChecked() {
        NetworkPolicy.Link cell = new NetworkPolicy.Link(2, false, false, false, true);
        NetworkPolicy.Link wifi = new NetworkPolicy.Link(1, false, false, true, false);
        List<NetworkPolicy.Link> links = Arrays.asList(wifi, cell);
        assertEquals(-1, NetworkPolicy.choose(links, 2));          // the old rule: "waiting for internet"
        assertEquals(2, NetworkPolicy.restrictedCell(links));       // 0.10.0: go through LTE exits instead
        assertEquals(-1, NetworkPolicy.restrictedCell(Collections.singletonList(wifi)));
        assertEquals(-1, NetworkPolicy.restrictedCell(Collections.singletonList(
                new NetworkPolicy.Link(3, false, true, false, true))));   // never another VPN
    }

    private static Servers.Server server(String tag, int lte) {
        return new Servers.Server(tag, tag, "127.0.0.1", 1, false, "{}", lte);
    }

    @Test public void lteExitsInRankOrderAndTheFirstWorkingWins() {
        List<Servers.Server> list = Arrays.asList(server("de", 0), server("de2", 3), server("de_ru", 1),
                server("se", 0), server("fi_ru", 2));
        List<String> lte = Whitelist.order(list);
        assertEquals(Arrays.asList("de_ru", "fi_ru", "de2"), lte);
        assertEquals("de_ru", Whitelist.start(lte, "de"));
        assertEquals("fi_ru", Whitelist.start(lte, "fi_ru"));
        Map<String, Long> ok = new HashMap<>();
        assertEquals("de_ru", Whitelist.pick(lte, "de", ok));       // nothing works yet: stay on an LTE exit
        ok.put("de2", 400L); ok.put("fi_ru", 900L); ok.put("de", 100L);
        assertEquals("de2", Whitelist.pick(lte, "de_ru", ok));      // the fastest working LTE exit
        assertEquals("fi_ru", Whitelist.pick(lte, "fi_ru", ok));    // the current one works: keep it
        assertEquals("de", Whitelist.pick(Collections.emptyList(), "de", ok));
    }

    @Test public void lteRankIsReadFromServersJson() throws Exception {
        List<Servers.Server> list = Servers.parse("[{\"tag\":\"de\",\"remote\":\"203.0.113.4:443\",\"outbound\":" + OUT + "},"
                + "{\"tag\":\"de_ru\",\"remote\":\"203.0.113.5:443\",\"lte\":1,\"outbound\":" + OUT + "}]");
        assertEquals(0, list.get(0).lte);
        assertEquals(1, list.get(1).lte);
    }

    @Test public void startFailuresAreDescribedWithoutForeignText() {
        Exception own = new IllegalStateException("Native session setup failed",
                new IllegalStateException("VPN consent revoked"));
        assertEquals("Native session setup failed < VPN consent revoked", ConnectionController.describe(own));
        Exception core = new IllegalStateException("Native session setup failed",
                new RuntimeException("uuid 1234 secret host"));
        assertEquals("Native session setup failed < RuntimeException", ConnectionController.describe(core));
        assertEquals("No validated physical network",
                ConnectionController.describe(new IllegalStateException("No validated physical network")));
    }
}
