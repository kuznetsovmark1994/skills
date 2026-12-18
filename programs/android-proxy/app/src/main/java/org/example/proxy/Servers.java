package org.example.proxy;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The exits the smart proxy chooses from, in priority order (private asset servers.json):
 * [{"tag","label","remote":"ip:port","transport":"tcp"|"udp","outbound":{VLESS outbound},"lte":rank}].
 * "lte": exits whose entry address is on the mobile operator's whitelist (domestic addresses), tried
 * first when the cell network has no open internet; 1 = first.
 * "fallback": true flags an own server, used as the last resort (see {@link ServerChoice#FALLBACKS}).
 * The phone always dials a loopback relay; the relay reaches "remote" over the chosen network.
 */
final class Servers {
    static final class Server {
        final String tag, label, host, outbound;
        final int port;
        final boolean udp;
        /** 0.10.0: rank among LTE-entry exits (Russian entry address, for operator whitelists); 0 = not one. */
        final int lte;
        Server(String tag, String label, String host, int port, boolean udp, String outbound) {
            this(tag, label, host, port, udp, outbound, 0);
        }
        Server(String tag, String label, String host, int port, boolean udp, String outbound, int lte) {
            this.tag = tag; this.label = label; this.host = host; this.port = port; this.udp = udp; this.outbound = outbound;
            this.lte = lte;
        }
    }

    private Servers() {}

    static List<Server> parse(String json) throws Exception {
        JSONArray items = new JSONArray(json);
        List<Server> servers = new ArrayList<>();
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.getJSONObject(i);
            String tag = item.getString("tag");
            if (!tag.matches("[a-z0-9_]{1,16}")) throw new IllegalArgumentException("Bad server tag");
            for (Server known : servers) if (known.tag.equals(tag)) throw new IllegalArgumentException("Duplicate server tag");
            String remote = item.getString("remote");
            int colon = remote.lastIndexOf(':');
            if (colon <= 0) throw new IllegalArgumentException("Bad remote");
            int port = Integer.parseInt(remote.substring(colon + 1));
            if (port < 1 || port > 65535) throw new IllegalArgumentException("Bad remote port");
            boolean udp = "udp".equals(item.optString("transport", "tcp"));
            JSONObject outbound = item.getJSONObject("outbound");
            CoreConfig.check(outbound, udp);
            if (item.optBoolean("fallback", false)) ServerChoice.FALLBACKS.add(tag);
            servers.add(new Server(tag, item.optString("label", tag), remote.substring(0, colon), port, udp,
                    outbound.toString(), Math.max(0, item.optInt("lte", 0))));
        }
        if (servers.isEmpty()) throw new IllegalArgumentException("No servers");
        return Collections.unmodifiableList(servers);
    }

    /** Builds the single-server list from client.json when there is no servers.json. */
    static List<Server> fromClient(String client) throws Exception {
        CoreConfig.Endpoint endpoint = CoreConfig.endpoint(client);
        JSONObject outbound = CoreConfig.outbound(client);
        return Collections.singletonList(new Server("own", "Main server", endpoint.host, endpoint.port, false,
                outbound.toString()));
    }

    static Server find(List<Server> servers, String tag) {
        for (Server server : servers) if (server.tag.equals(tag)) return server;
        return null;
    }
}
