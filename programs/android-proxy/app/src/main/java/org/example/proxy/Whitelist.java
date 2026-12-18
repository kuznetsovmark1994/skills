package org.example.proxy;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * 0.10.0: mobile internet under an operator whitelist. The cell network is up but Android flags it
 * unvalidated; foreign addresses are cut, domestic (whitelisted) ones pass. Exits with a domestic entry
 * address (servers.json "lte" rank) are used first; every probe round
 * checks all of them at once through the running core and the tunnel moves to a working one.
 */
final class Whitelist {
    private Whitelist() {}

    /** LTE-entry exits in rank order; empty when the list has none. */
    static List<String> order(List<Servers.Server> list) {
        List<Servers.Server> lte = new ArrayList<>();
        for (Servers.Server server : list) if (server.lte > 0) lte.add(server);
        lte.sort(Comparator.comparingInt(s -> s.lte));
        List<String> tags = new ArrayList<>();
        for (Servers.Server server : lte) tags.add(server.tag);
        return tags;
    }

    /** Exit to start on when the whitelist mode begins: the current one if it is an LTE exit, else the first. */
    static String start(List<String> lte, String active) {
        if (lte.isEmpty() || lte.contains(active)) return active;
        return lte.get(0);
    }

    /**
     * After a probe round: keep the current LTE exit while it works; otherwise the fastest working LTE exit;
     * none works: stay on (or go to) an LTE exit and probe again soon.
     *
     * @param latency probe time of the exits that passed (ms); exits that failed are absent
     */
    static String pick(List<String> lte, String active, Map<String, Long> latency) {
        if (lte.isEmpty()) return active;
        if (lte.contains(active) && latency.containsKey(active)) return active;
        String best = null;
        for (String tag : lte) {
            Long ms = latency.get(tag);
            if (ms != null && (best == null || ms < latency.get(best))) best = tag;
        }
        if (best != null) return best;
        return start(lte, active);
    }
}
