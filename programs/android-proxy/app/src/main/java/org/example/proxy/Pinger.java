package org.example.proxy;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.net.SocketFactory;

/**
 * 0.11.0: "ping" of the catalog exits — the TCP connect time to each entry address over the phone's
 * real network, all at once (one SYN per address, nothing sent). UDP exits can't be measured this way
 * and get no value. The tunnel probes then check which of the fastest really pass traffic.
 */
final class Pinger {
    private Pinger() {}

    /** Tag → connect time in ms, for the TCP exits that answered within {@code timeoutMs}. */
    static Map<String, Long> ping(List<Servers.Server> list, SocketFactory factory, int timeoutMs) {
        Map<String, List<String>> byEndpoint = new LinkedHashMap<>();
        for (Servers.Server server : list) {
            if (server.udp) continue;
            byEndpoint.computeIfAbsent(server.host + "\n" + server.port, k -> new ArrayList<>()).add(server.tag);
        }
        Map<String, Long> result = new HashMap<>();
        if (byEndpoint.isEmpty()) return result;
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(16, byEndpoint.size()), r -> {
            Thread t = new Thread(r, "proxy-ping"); t.setDaemon(true); return t; });
        try {
            Map<String, Future<Long>> pending = new LinkedHashMap<>();
            for (String endpoint : byEndpoint.keySet()) {
                String[] parts = endpoint.split("\n");
                pending.put(endpoint, pool.submit(() -> connectMs(factory, parts[0], Integer.parseInt(parts[1]), timeoutMs)));
            }
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs + 1500L);
            for (Map.Entry<String, Future<Long>> entry : pending.entrySet()) {
                long ms;
                try {
                    ms = entry.getValue().get(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                } catch (Exception late) {
                    entry.getValue().cancel(true);
                    ms = -1;
                }
                if (ms >= 0) for (String tag : byEndpoint.get(entry.getKey())) result.put(tag, ms);
            }
        } finally {
            pool.shutdownNow();
        }
        return result;
    }

    static long connectMs(SocketFactory factory, String host, int port, int timeoutMs) {
        long start = System.nanoTime();
        try (Socket socket = factory.createSocket()) {
            socket.connect(new InetSocketAddress(host, port), timeoutMs);
            return Math.max(1, (System.nanoTime() - start) / 1_000_000);
        } catch (IOException | RuntimeException failed) {
            return -1;
        }
    }
}
