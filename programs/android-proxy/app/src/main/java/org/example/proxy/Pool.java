package org.example.proxy;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The exits the core runs with, picked from the catalog (can be ~100 exits) by ping.
 * Order = priority for {@link ServerChoice}: regular primary exits first (fastest TCP connect
 * first, at most two per address), then LTE-entry exits (whitelisted domestic addresses,
 * ranked by ping, UDP ones after TCP), then our own fallbacks. Exits that just failed are left out
 * while others remain, so a rebuild after "everything is down" really tries new exits.
 */
final class Pool {
    static final int REGULAR = 6, REGULAR_UDP = 1, LTE_TCP = 4, LTE_UDP = 2, PER_HOST = 2;

    private Pool() {}

    static List<Servers.Server> build(List<Servers.Server> catalog, Map<String, Long> ping, String keep,
                                      Set<String> avoid) {
        List<Servers.Server> regular = new ArrayList<>(), regularUdp = new ArrayList<>(),
                lteTcp = new ArrayList<>(), lteUdp = new ArrayList<>(), own = new ArrayList<>();
        for (Servers.Server server : catalog) {
            if (ServerChoice.FALLBACKS.contains(server.tag)) own.add(server);
            else if (server.lte > 0) (server.udp ? lteUdp : lteTcp).add(server);
            else (server.udp ? regularUdp : regular).add(server);
        }
        List<Servers.Server> head = new ArrayList<>(pick(regular, ping, avoid, REGULAR));
        head.addAll(pick(regularUdp, ping, avoid, REGULAR_UDP));
        List<Servers.Server> lte = new ArrayList<>(pick(lteTcp, ping, avoid, LTE_TCP));
        lte.addAll(pick(lteUdp, ping, avoid, LTE_UDP));
        // The exit in use stays while the catalog still has it: no needless switch on a rebuild.
        Servers.Server kept = keep == null ? null : Servers.find(catalog, keep);
        if (kept != null && !avoid.contains(keep) && !own.contains(kept)
                && !head.contains(kept) && !lte.contains(kept)) {
            (kept.lte > 0 ? lte : head).add(kept);
        }
        List<Servers.Server> out = new ArrayList<>();
        for (Servers.Server server : head) out.add(withRank(server, 0));
        int rank = 1;
        for (Servers.Server server : lte) out.add(withRank(server, rank++));
        for (Servers.Server server : own) out.add(withRank(server, 0));
        if (out.isEmpty()) throw new IllegalArgumentException("Empty pool");
        return Collections.unmodifiableList(out);
    }

    /**
     * Up to {@code n} exits: reachable ones by ping (catalog order on a tie), at most {@link #PER_HOST}
     * per address. With nothing reachable (UDP exits, a whitelist, no ping yet) catalog order is used.
     */
    static List<Servers.Server> pick(List<Servers.Server> list, Map<String, Long> ping, Set<String> avoid, int n) {
        List<Servers.Server> fresh = new ArrayList<>();
        for (Servers.Server server : list) if (!avoid.contains(server.tag)) fresh.add(server);
        if (fresh.isEmpty()) fresh = list;
        List<Servers.Server> reachable = new ArrayList<>();
        for (Servers.Server server : fresh) {
            Long ms = ping.get(server.tag);
            if (ms != null && ms >= 0) reachable.add(server);
        }
        reachable.sort(Comparator.comparingLong(server -> ping.get(server.tag)));   // stable: ties keep catalog order
        List<Servers.Server> source = reachable.isEmpty() ? fresh : reachable;
        Map<String, Integer> perHost = new HashMap<>();
        List<Servers.Server> out = new ArrayList<>();
        for (Servers.Server server : source) {
            if (out.size() >= n) break;
            int used = perHost.getOrDefault(server.host, 0);
            if (used >= PER_HOST) continue;
            perHost.put(server.host, used + 1);
            out.add(server);
        }
        return out;
    }

    private static Servers.Server withRank(Servers.Server s, int rank) {
        return s.lte == rank ? s : new Servers.Server(s.tag, s.label, s.host, s.port, s.udp, s.outbound, rank);
    }
}
