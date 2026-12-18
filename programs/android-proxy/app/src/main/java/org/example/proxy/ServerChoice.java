package org.example.proxy;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/**
 * The smart part: per-exit health from probes through the real tunnel plus what the live
 * connections show, and the rule for when to move the phone's traffic to another exit.
 * Pure Java, so every decision can be tested and every reason logged.
 *
 * <p>Exits come in two kinds: primary exits (for example a rented VPN subscription with many
 * locations) and fallbacks (own servers, last resort). From a fallback the traffic returns to a
 * primary exit, carefully. Only from a fallback,
 * only after {@link #PRIMARY_STREAK} healthy rounds, a 256 KB check through the candidate, a probation
 * that sends the traffic straight back, escalating per-exit blocks and a global back-off. Exits of the
 * primary exits never hand traffic to each other by this rule.
 */
final class ServerChoice {
    /** A higher-priority primary exit healthy for this many rounds in a row (~4.5 min at probeSec 90). */
    static final int PRIMARY_STREAK = 3;
    /** No return sooner than this after a failure switch; also how long a broken live window counts. */
    static final long RETURN_HOLD_MS = 10 * 60_000L;
    /** After a return, a failed probe or a broken live window sends the traffic straight back. */
    static final long PROBATION_MS = 10 * 60_000L;
    /** Per-exit block after a failed return: 30 min, doubling up to 12 h; forgiven after 1 h clean. */
    static final long BLOCK_FIRST_MS = 30 * 60_000L;
    static final long BLOCK_MAX_MS = 12 * 3600_000L;
    static final long CLEAN_RESET_MS = 3600_000L;
    /**
     * Exception to the normal failover: for this long after the
     * phone's network really changes, a broken live window alone is enough to move.
     */
    static final long NET_ESCAPE_MS = 10 * 60_000L;
    /** Global back-off after any failed return: 15 min, doubling up to 12 h; reset by a return that holds. */
    static final long GLOBAL_FIRST_MS = 15 * 60_000L;
    /**
     * Own servers: the last resort after the primary exits. Tags own, own2, own_relay, own_udp by
     * convention, plus any servers.json item with "fallback": true.
     */
    static final Set<String> FALLBACKS = java.util.concurrent.ConcurrentHashMap.newKeySet();
    static { FALLBACKS.addAll(java.util.Arrays.asList("own_udp", "own_relay", "own", "own2")); }
    private static final long NEVER = Long.MIN_VALUE;

    static final class Health {
        int fails;              // consecutive failed rounds
        int okStreak;           // consecutive successful rounds (reset on a network change)
        int rounds;             // rounds measured
        long latencyMs = -1;    // last successful small probe
        boolean lastOk;
        long lastBulkStall = -1;
        String lastError = "";
        long liveBrokenAt = NEVER;   // live traffic through this exit last looked broken
        long blockedUntil = NEVER;   // no returns to this exit before
        long blockMs;                // current block step
        long cleanSince = NEVER;     // active here without trouble since
    }

    static final class Decision {
        final String next, reason;
        Decision(String next, String reason) { this.next = next; this.reason = reason; }
        boolean switches(String active) { return !next.equals(active); }
    }

    final Map<String, Health> health = new HashMap<>();
    private final Map<String, int[]> passive = new HashMap<>();   // tag -> {good, bad} in the current window
    private final LongSupplier clock;
    private long lastFailoverAt = NEVER;
    private long globalBlockUntil = NEVER, globalStep;
    private String returnedFrom, returnTarget;
    private long returnedAt = NEVER;
    private long netChangedAt = NEVER;

    ServerChoice() { this(System::currentTimeMillis); }
    ServerChoice(LongSupplier clock) { this.clock = clock; }

    Health of(String tag) { return health.computeIfAbsent(tag, t -> new Health()); }

    void record(String tag, boolean ok, long latencyMs, long stallAfter, String error) {
        Health h = of(tag);
        h.rounds++;
        h.lastOk = ok;
        h.lastError = error == null ? "" : error;
        if (ok) { h.fails = 0; h.okStreak++; h.latencyMs = latencyMs; } else { h.fails++; h.okStreak = 0; }
        if (stallAfter >= 0) h.lastBulkStall = stallAfter;
    }

    /** The phone's network really changed (Wi-Fi ↔ LTE): healthy streaks start over. */
    void networkChanged() {
        for (Health h : health.values()) h.okStreak = 0;
        netChangedAt = clock.getAsLong();
    }

    /** A finished live connection: bad when the exit answered nothing useful. */
    synchronized void live(String tag, boolean bad) {
        int[] counts = passive.computeIfAbsent(tag, t -> new int[2]);
        counts[bad ? 1 : 0]++;
    }
    /** Returns {good, bad} since the last call and starts a new window. */
    synchronized int[] takeLive(String tag) {
        int[] counts = passive.remove(tag);
        return counts == null ? new int[2] : counts;
    }
    static boolean liveLooksBroken(int[] window) {
        int good = window[0], bad = window[1];
        return bad >= 6 && bad > 2 * good;
    }

    /** Without a check through the candidate there are no returns. */
    Decision decide(String active, List<String> order, String pin, boolean liveBroken) {
        return decide(active, order, pin, liveBroken, null);
    }

    /**
     * @param order exits in priority order
     * @param pin   exit forced from the server config, or empty for automatic
     * @param check 256 KB probe through a return candidate (true = passed); null — no returns
     */
    Decision decide(String active, List<String> order, String pin, boolean liveBroken, Predicate<String> check) {
        if (pin != null && !pin.isEmpty() && order.contains(pin))
            return new Decision(pin, pin.equals(active) ? "pinned" : "pin");
        if (!order.contains(active)) return new Decision(best(order, active, order.get(0)), "unknown_active");
        long now = clock.getAsLong();
        Health current = of(active);
        if (liveBroken) current.liveBrokenAt = now;
        boolean trouble = liveBroken || current.fails > 0;
        current.cleanSince = trouble ? NEVER : current.cleanSince == NEVER ? now : current.cleanSince;
        if (current.cleanSince != NEVER && now - current.cleanSince >= CLEAN_RESET_MS) current.blockMs = 0;

        // Probation after a return: any trouble on the returned-to exit sends the traffic straight back.
        if (returnTarget != null) {
            if (!active.equals(returnTarget)) clearProbation();
            else if (now - returnedAt >= PROBATION_MS) { clearProbation(); globalStep = 0; }
            else if (trouble && order.contains(returnedFrom)) {
                String back = returnedFrom;
                failedReturn(current, now);
                lastFailoverAt = now;
                clearProbation();
                return new Decision(back, "return_failed");
            }
        }

        // Two failed rounds, or one failed round confirmed by the live connections, or a failure
        // on the very first round after a start (nothing to lose by moving at once).
        boolean failing = current.fails >= 2 || (current.fails >= 1 && liveBroken)
                || (current.fails >= 1 && current.rounds <= 1) || (current.rounds == 0 && liveBroken);
        // 0.9.3/0.9.4: right after a network change the probes lag behind; broken live traffic moves — but
        // only if the 256 KB check through the ACTIVE exit fails too (live noise alone, e.g. Telegram reconnect
        // bursts after joining Wi-Fi, must not hop through every exit), and from a fallback only to a fallback
        // (back to a primary exit only through the careful return).
        boolean netEscape = false;
        String escapeTo = null;
        if (!failing && liveBroken && netChangedAt != NEVER && now - netChangedAt < NET_ESCAPE_MS && check != null) {
            escapeTo = FALLBACKS.contains(active) ? bestFallback(order, active) : best(order, active, null);
            netEscape = escapeTo != null && !check.test(active);
        }
        if (failing || netEscape) {
            String next = netEscape ? escapeTo : best(order, active, null);
            if (next == null) return new Decision(active, "no_healthy_alternative");
            lastFailoverAt = now;
            return new Decision(next, current.fails >= 2 ? "probes_failed" : netEscape ? "live_broken_after_net_change" : "live_broken");
        }
        String reason = current.fails > 0 ? "watching" : liveBroken ? "live_bad_probe_ok" : "healthy";
        String candidate = returnCandidate(active, order, now);
        if (candidate == null || check == null) return new Decision(active, reason);
        if (check.test(candidate)) {
            returnedFrom = active; returnTarget = candidate; returnedAt = now;
            of(candidate).cleanSince = NEVER;
            return new Decision(candidate, "prefer_primary");
        }
        failedReturn(of(candidate), now);
        return new Decision(active, "primary_check_failed");
    }

    /**
     * A primary exit above the active fallback: healthy for {@link #PRIMARY_STREAK} rounds, live traffic
     * not broken lately, not blocked; none while the holds after a failure switch or a failed return run.
     * Among those, the one with the fewest failed returns, then the highest priority.
     */
    private String returnCandidate(String active, List<String> order, long now) {
        if (!FALLBACKS.contains(active)) return null;   // never between primary exits
        if (lastFailoverAt != NEVER && now - lastFailoverAt < RETURN_HOLD_MS) return null;
        if (globalBlockUntil != NEVER && now < globalBlockUntil) return null;
        // Exits that never failed a return go first, then by priority — so one dead exit is not retried
        // over and over while a working one further down the list was never tried.
        String chosen = null; long chosenBlock = Long.MAX_VALUE;
        for (String tag : order) {
            if (tag.equals(active)) break;
            if (FALLBACKS.contains(tag)) continue;
            Health h = health.get(tag);
            if (h == null || !h.lastOk || h.fails > 0 || h.okStreak < PRIMARY_STREAK) continue;
            if (recentlyBroken(h, now) || (h.blockedUntil != NEVER && now < h.blockedUntil)) continue;
            if (h.blockMs < chosenBlock) { chosen = tag; chosenBlock = h.blockMs; }
        }
        return chosen;
    }

    /** Escalating block of one exit plus the global back-off, so dead exits don't each get a cycle. */
    private void failedReturn(Health exit, long now) {
        exit.blockMs = exit.blockMs == 0 ? BLOCK_FIRST_MS : Math.min(exit.blockMs * 2, BLOCK_MAX_MS);
        exit.blockedUntil = now + exit.blockMs;
        exit.cleanSince = NEVER;
        globalStep = globalStep == 0 ? GLOBAL_FIRST_MS : Math.min(globalStep * 2, BLOCK_MAX_MS);
        globalBlockUntil = now + globalStep;
    }

    private void clearProbation() { returnedFrom = null; returnTarget = null; returnedAt = NEVER; }

    private boolean recentlyBroken(Health h, long now) {
        return h.liveBrokenAt != NEVER && now - h.liveBrokenAt < RETURN_HOLD_MS;
    }

    /** Among our own servers only (a fallback never escapes to a primary exit). */
    private String bestFallback(List<String> order, String exclude) {
        List<String> own = new java.util.ArrayList<>();
        for (String tag : order) if (FALLBACKS.contains(tag)) own.add(tag);
        return best(own, exclude, null);
    }

    /** Healthy exit with the lowest latency; priority order breaks ties within 20%. Exits whose live
     *  traffic looked broken lately count only when nothing else is left. */
    String best(List<String> order, String exclude, String fallback) {
        String chosen = pick(order, exclude, true);
        if (chosen == null) chosen = pick(order, exclude, false);
        return chosen == null ? fallback : chosen;
    }

    private String pick(List<String> order, String exclude, boolean skipBroken) {
        long now = clock.getAsLong();
        String chosen = null; long chosenLatency = Long.MAX_VALUE;
        for (String tag : order) {
            if (tag.equals(exclude)) continue;
            Health h = health.get(tag);
            if (h == null || !h.lastOk || h.fails > 0) continue;
            if (skipBroken && recentlyBroken(h, now)) continue;
            long latency = Math.max(1, h.latencyMs);
            if (chosen == null || latency * 10 < chosenLatency * 8) { chosen = tag; chosenLatency = latency; }
        }
        return chosen;
    }

    /** Blocks and holds that must survive a service restart (same boot; times are elapsedRealtime). */
    synchronized String exportState() {
        StringBuilder out = new StringBuilder();
        out.append("failover=").append(lastFailoverAt).append(";global=").append(globalBlockUntil)
                .append(";gstep=").append(globalStep);
        if (returnTarget != null && returnedFrom != null)   // probation survives a restart too
            out.append(";rfrom=").append(returnedFrom).append(";rto=").append(returnTarget).append(";rat=").append(returnedAt);
        for (Map.Entry<String, Health> e : health.entrySet()) {
            Health h = e.getValue();
            if (h.blockMs == 0 && h.blockedUntil == NEVER) continue;
            out.append(";b.").append(e.getKey()).append('=').append(h.blockedUntil).append(',').append(h.blockMs);
        }
        return out.toString();
    }

    synchronized void importState(String state) {
        if (state == null || state.isEmpty()) return;
        try {
            for (String part : state.split(";")) {
                int eq = part.indexOf('=');
                if (eq < 0) continue;
                String key = part.substring(0, eq), value = part.substring(eq + 1);
                switch (key) {
                    case "failover": lastFailoverAt = Long.parseLong(value); break;
                    case "global": globalBlockUntil = Long.parseLong(value); break;
                    case "gstep": globalStep = Long.parseLong(value); break;
                    case "rfrom": returnedFrom = value; break;
                    case "rto": returnTarget = value; break;
                    case "rat": returnedAt = Long.parseLong(value); break;
                    default:
                        if (key.startsWith("b.")) {
                            String[] v = value.split(",");
                            Health h = of(key.substring(2));
                            h.blockedUntil = Long.parseLong(v[0]);
                            h.blockMs = Long.parseLong(v[1]);
                        }
                }
            }
        } catch (RuntimeException broken) { /* a damaged record only loses the holds */ }
        if (returnedFrom == null || returnTarget == null || returnedAt == NEVER) clearProbation();
    }
}
