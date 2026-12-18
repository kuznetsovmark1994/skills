package org.example.proxy;

import org.json.JSONArray;
import org.json.JSONObject;

final class CoreConfig {
    static final class Endpoint {
        final String host; final int port;
        Endpoint(String host, int port) { this.host = host; this.port = port; }
    }
    static Endpoint endpoint(String client) throws Exception {
        JSONObject proxy = outbound(client);
        JSONObject server = proxy.getJSONObject("settings").getJSONArray("vnext").getJSONObject(0);
        String host = server.getString("address"); int port = server.getInt("port");
        if (host.isEmpty() || port < 1 || port > 65535) throw new IllegalArgumentException("Invalid server endpoint");
        return new Endpoint(host, port);
    }
    /** Core config whose proxy dials the local relay instead of the server itself. */
    static String relayed(String client, int port) throws Exception {
        JSONObject config = new JSONObject(create(client));
        JSONObject proxy = config.getJSONArray("outbounds").getJSONObject(0);
        JSONObject stream = proxy.getJSONObject("streamSettings");
        String network = stream.optString("network", "raw");
        if (!"raw".equals(network) && !"tcp".equals(network))
            throw new IllegalArgumentException("This relay requires raw TCP transport");
        JSONObject server = proxy.getJSONObject("settings").getJSONArray("vnext").getJSONObject(0);
        String settingsName = stream.getString("security") + "Settings";
        JSONObject security = stream.optJSONObject(settingsName);
        if (security == null) { security = new JSONObject(); stream.put(settingsName, security); }
        if (security.optString("serverName").isEmpty()) security.put("serverName", server.getString("address"));
        server.put("address", "127.0.0.1").put("port", port);
        return config.toString();
    }
    /**
     * Test-build additions on top of a relayed config: Xray writes its access and warning logs to
     * files the journal tails, and a password-protected loopback SOCKS inbound lets the probes
     * measure the tunnel itself. Only the probe client knows the random login.
     */
    static String diagnostic(String relayedConfig, String accessLog, String errorLog,
                             int socksPort, String user, String pass) throws Exception {
        JSONObject config = new JSONObject(relayedConfig);
        config.put("log", new JSONObject().put("loglevel", "warning").put("access", accessLog)
                .put("error", errorLog).put("dnsLog", false));
        config.getJSONArray("inbounds").put(new JSONObject().put("tag", "probe")
                .put("listen", "127.0.0.1").put("port", socksPort).put("protocol", "socks")
                .put("settings", new JSONObject().put("auth", "password").put("udp", false)
                        .put("accounts", new JSONArray().put(new JSONObject().put("user", user).put("pass", pass)))));
        return config.toString();
    }
    /**
     * Accepts VLESS over REALITY/TLS (TCP exits), or VLESS over mKCP without TLS for UDP exits:
     * those always go to a loopback relay, which is the only place Xray allows them to go.
     */
    static void check(JSONObject outbound, boolean udp) {
        String protocol = outbound.optString("protocol");
        JSONObject stream = outbound.optJSONObject("streamSettings");
        if (stream == null) throw new IllegalArgumentException("Transport settings required");
        String security = stream.optString("security", "none"), network = stream.optString("network", "raw");
        JSONObject settings = outbound.optJSONObject("settings");
        if (settings == null) throw new IllegalArgumentException("Settings required");
        if ("hysteria".equals(protocol)) {
            // Hysteria 2 runs over QUIC/UDP with its own TLS; it reaches the server through UdpRelay.
            if (!udp) throw new IllegalArgumentException("Hysteria exit must be UDP");
            if (!"hysteria".equals(network) || !"tls".equals(security)) throw new IllegalArgumentException("Hysteria needs TLS");
            if (settings.optString("address").isEmpty() || settings.optInt("port") <= 0) throw new IllegalArgumentException("Hysteria address required");
            return;
        }
        if (!"vless".equals(protocol)) throw new IllegalArgumentException("VLESS or Hysteria exit required");
        if (udp) {
            if (!"kcp".equals(network) && !"mkcp".equals(network)) throw new IllegalArgumentException("UDP VLESS exit must be mKCP");
        } else {
            if (!"reality".equals(security) && !"tls".equals(security)) throw new IllegalArgumentException("Encrypted transport required");
            if (!"raw".equals(network) && !"tcp".equals(network)) throw new IllegalArgumentException("TCP exit must be RAW/TCP");
        }
        if (settings.optJSONArray("vnext") == null) throw new IllegalArgumentException("vnext required");
    }

    /**
     * Smart-proxy core config: one outbound per exit (each dials its loopback relay), one
     * password-protected loopback SOCKS per exit for the health probes, the TUN routed to the
     * active exit, Xray access and warning logs into files for the journal.
     */
    static String multi(java.util.List<Servers.Server> servers, java.util.Map<String, Integer> relayPorts,
                        java.util.Map<String, Probe.Socks> probes, String active,
                        String accessLog, String errorLog) throws Exception {
        JSONArray inbounds = new JSONArray().put(tunInbound());
        JSONArray outbounds = new JSONArray();
        JSONArray rules = new JSONArray();
        boolean activeKnown = false;
        for (Servers.Server server : servers) {
            JSONObject outbound = new JSONObject(server.outbound);
            check(outbound, server.udp);
            outbound.remove("sendThrough");
            JSONObject stream = outbound.getJSONObject("streamSettings");
            stream.remove("sockopt");
            outbound.remove("mux");
            outbound.put("tag", server.tag);
            boolean hysteria = "hysteria".equals(outbound.optString("protocol"));
            // VLESS keeps the server in settings.vnext[0]; Hysteria in settings itself.
            JSONObject vnext = hysteria ? outbound.getJSONObject("settings")
                    : outbound.getJSONObject("settings").getJSONArray("vnext").getJSONObject(0);
            if (!server.udp || hysteria) {
                String settingsName = stream.getString("security") + "Settings";
                JSONObject security = stream.optJSONObject(settingsName);
                if (security == null) { security = new JSONObject(); stream.put(settingsName, security); }
                if (security.optString("serverName").isEmpty()) security.put("serverName", vnext.getString("address"));
            }
            Integer port = relayPorts.get(server.tag);
            if (port == null) throw new IllegalArgumentException("Relay missing");
            vnext.put("address", "127.0.0.1").put("port", port);
            outbounds.put(outbound);
            Probe.Socks socks = probes.get(server.tag);
            if (socks != null) {
                inbounds.put(new JSONObject().put("tag", "probe_" + server.tag).put("listen", "127.0.0.1")
                        .put("port", socks.port).put("protocol", "socks")
                        .put("settings", new JSONObject().put("auth", "password").put("udp", false)
                                .put("accounts", new JSONArray().put(new JSONObject().put("user", socks.user).put("pass", socks.pass)))));
                rules.put(new JSONObject().put("type", "field").put("inboundTag", new JSONArray().put("probe_" + server.tag))
                        .put("outboundTag", server.tag));
            }
            if (server.tag.equals(active)) activeKnown = true;
        }
        if (!activeKnown) throw new IllegalArgumentException("Active exit unknown");
        rules.put(new JSONObject().put("type", "field").put("inboundTag", new JSONArray().put("tun")).put("outboundTag", active));
        return new JSONObject()
                .put("log", new JSONObject().put("loglevel", "warning").put("access", accessLog)
                        .put("error", errorLog).put("dnsLog", false))
                .put("inbounds", inbounds).put("outbounds", outbounds)
                .put("routing", new JSONObject().put("domainStrategy", "AsIs").put("rules", rules)).toString();
    }

    /**
     * 0.11.3: the TUN sends the exit the site name it sniffed (TLS SNI, HTTP Host, QUIC), not the IP
     * the phone resolved. On a mobile network the phone mostly gets IPv6 addresses (in one field log
     * 173 of 187 connections), and some exits have no IPv6 at all (IPv4 answers in 0.4 s, IPv6 fails) — they accept the tunnel, then drop every connection, so YouTube never loads while
     * the health probes (by name) stay green. With the name the exit resolves it itself, as common Xray clients do.
     */
    static JSONObject tunInbound() throws Exception {
        return new JSONObject().put("tag", "tun").put("protocol", "tun")
                .put("settings", new JSONObject().put("name", "tun0").put("MTU", 1500))
                .put("sniffing", new JSONObject().put("enabled", true).put("routeOnly", false)
                        .put("destOverride", new JSONArray().put("http").put("tls").put("quic")));
    }

    /** The encrypted VLESS outbound of a client profile, without desktop-only bindings. */
    static JSONObject outbound(String client) throws Exception {
        JSONArray outbounds = new JSONObject(client).getJSONArray("outbounds");
        JSONObject proxy = null;
        for (int i = 0; i < outbounds.length(); i++) {
            JSONObject item = outbounds.getJSONObject(i);
            if ("vless".equals(item.optString("protocol"))) { proxy = item; break; }
        }
        if (proxy == null) throw new IllegalArgumentException("Encrypted VLESS profile required");
        JSONObject stream = proxy.getJSONObject("streamSettings");
        String security = stream.optString("security");
        if (!"reality".equals(security) && !"tls".equals(security)) {
            throw new IllegalArgumentException("Encrypted transport required");
        }
        // A desktop client may pin a Linux/macOS interface, which is invalid on Android.
        proxy.remove("sendThrough");
        stream.remove("sockopt");
        proxy.put("tag", "proxy");
        return proxy;
    }

    /** The VPN interface feeds the core; the only outbound is the encrypted proxy. */
    static String create(String client) throws Exception {
        JSONObject proxy = outbound(client);
        JSONArray inbounds = new JSONArray().put(tunInbound());
        return new JSONObject().put("log", new JSONObject().put("loglevel", "none"))
                .put("inbounds", inbounds)
                .put("outbounds", new JSONArray().put(proxy))
                .put("routing", new JSONObject().put("domainStrategy", "AsIs")
                        .put("rules", new JSONArray())).toString();
    }
}
