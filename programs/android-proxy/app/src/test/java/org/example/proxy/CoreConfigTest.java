package org.example.proxy;

import static org.junit.Assert.*;
import org.json.JSONObject;
import org.junit.Test;

public class CoreConfigTest {
    private String client(String protocol, String security) {
        return "{\"inbounds\":[{\"listen\":\"0.0.0.0\",\"protocol\":\"socks\",\"port\":1080}],"
                + "\"outbounds\":[{\"protocol\":\"" + protocol + "\",\"sendThrough\":\"en0\","
                + "\"settings\":{\"vnext\":[{\"address\":\"203.0.113.1\",\"port\":443,"
                + "\"users\":[{\"id\":\"test-only-not-a-credential\",\"encryption\":\"none\"}]}]},"
                + "\"streamSettings\":{\"network\":\"raw\",\"security\":\"" + security + "\","
                + "\"sockopt\":{\"interface\":\"en0\",\"mark\":255}}}]}";
    }
    @Test public void hasOnlyTheTunInbound() throws Exception {
        JSONObject config = new JSONObject(CoreConfig.create(client("vless", "reality")));
        assertEquals(1, config.getJSONArray("inbounds").length());
        JSONObject tun = config.getJSONArray("inbounds").getJSONObject(0);
        assertEquals("tun", tun.getString("protocol")); assertFalse(tun.has("port")); assertFalse(tun.has("listen"));
        assertFalse("No local proxy port any more", config.toString().contains("\"socks\""));
        assertEquals("none", config.getJSONObject("log").getString("loglevel"));
    }

    @Test public void diagnosticBuildAddsLogFilesAndAPasswordProtectedLoopbackSocks() throws Exception {
        String relayed = CoreConfig.relayed(client("vless", "reality"), 40000);
        JSONObject config = new JSONObject(CoreConfig.diagnostic(relayed, "/d/a.log", "/d/e.log", 41000, "u", "p"));
        assertEquals("warning", config.getJSONObject("log").getString("loglevel"));
        assertEquals("/d/a.log", config.getJSONObject("log").getString("access"));
        assertEquals(2, config.getJSONArray("inbounds").length());
        assertEquals("tun", config.getJSONArray("inbounds").getJSONObject(0).getString("protocol"));
        JSONObject socks = config.getJSONArray("inbounds").getJSONObject(1);
        assertEquals("127.0.0.1", socks.getString("listen"));
        assertEquals(41000, socks.getInt("port"));
        assertEquals("password", socks.getJSONObject("settings").getString("auth"));
        assertEquals(1, config.getJSONArray("outbounds").length());
        assertEquals("127.0.0.1", config.getJSONArray("outbounds").getJSONObject(0).getJSONObject("settings")
                .getJSONArray("vnext").getJSONObject(0).getString("address"));
    }

    @Test public void neverExposesTheClientProfilesOwnOpenSocksInbound() throws Exception {
        JSONObject config = new JSONObject(CoreConfig.create(client("vless", "reality")));
        for (int i = 0; i < config.getJSONArray("inbounds").length(); i++) {
            JSONObject inbound = config.getJSONArray("inbounds").getJSONObject(i);
            assertNotEquals("0.0.0.0", inbound.optString("listen"));
            assertNotEquals(1080, inbound.optInt("port"));
        }
    }

    @Test public void removesDesktopInterfaceBindingsButKeepsTheEncryptedProxy() throws Exception {
        JSONObject config = new JSONObject(CoreConfig.create(client("vless", "reality")));
        JSONObject outbound = config.getJSONArray("outbounds").getJSONObject(0);
        assertEquals("vless", outbound.getString("protocol"));
        assertFalse(outbound.has("sendThrough"));
        assertFalse(outbound.getJSONObject("streamSettings").has("sockopt"));
        assertEquals("reality", outbound.getJSONObject("streamSettings").getString("security"));
        assertEquals(1, config.getJSONArray("outbounds").length());
    }
    @Test(expected = IllegalArgumentException.class)
    public void rejectsUnencryptedTransport() throws Exception {
        CoreConfig.create(client("vless", "none"));
    }
    @Test(expected = IllegalArgumentException.class)
    public void refusesADirectOutboundAsTheProxy() throws Exception {
        CoreConfig.create(client("freedom", "reality"));
    }

    @Test public void relayChangesOnlyTheDialAddressAndPreservesRealitySettings() throws Exception {
        String original = client("vless", "reality");
        JSONObject source = new JSONObject(original);
        source.getJSONArray("outbounds").getJSONObject(0).getJSONObject("streamSettings")
                .put("realitySettings", new JSONObject().put("serverName", "example.test")
                        .put("publicKey", "test-public-key"));
        JSONObject config = new JSONObject(CoreConfig.relayed(source.toString(), 40040));
        assertEquals("tun", config.getJSONArray("inbounds").getJSONObject(0).getString("protocol"));
        JSONObject outbound = config.getJSONArray("outbounds").getJSONObject(0);
        JSONObject server = outbound.getJSONObject("settings").getJSONArray("vnext").getJSONObject(0);
        assertEquals("127.0.0.1", server.getString("address")); assertEquals(40040, server.getInt("port"));
        assertEquals("example.test", outbound.getJSONObject("streamSettings").getJSONObject("realitySettings").getString("serverName"));
        assertEquals("test-public-key", outbound.getJSONObject("streamSettings").getJSONObject("realitySettings").getString("publicKey"));
        assertEquals("203.0.113.1", CoreConfig.endpoint(source.toString()).host);
        assertEquals(443, CoreConfig.endpoint(source.toString()).port);
    }
}
