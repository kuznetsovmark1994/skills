package org.example.proxy;

import java.util.List;

final class NetworkPolicy {
    static final class Link {
        final long id;
        final boolean validated, vpn, wifi, cell;
        Link(long id, boolean validated, boolean vpn, boolean wifi) { this(id, validated, vpn, wifi, false); }
        Link(long id, boolean validated, boolean vpn, boolean wifi, boolean cell) {
            this.id = id; this.validated = validated; this.vpn = vpn; this.wifi = wifi; this.cell = cell;
        }
    }
    static long choose(List<Link> links, long activeId) {
        long fallback = -1;
        for (Link link : links) {
            if (!link.validated || link.vpn) continue;
            if (link.id == activeId) return link.id;
            if (fallback == -1 || link.wifi) fallback = link.id;
        }
        return fallback;
    }

    /**
     * The "waiting for internet" case on LTE: no validated network, but the cell one is up without
     * Android's check: operator whitelists cut Google's check while domestic (whitelisted) addresses still pass.
     * Then the tunnel runs over that cell network through LTE-entry exits instead of waiting.
     */
    static long restrictedCell(List<Link> links) {
        for (Link link : links) if (link.cell && !link.vpn && !link.validated) return link.id;
        return -1;
    }
}
