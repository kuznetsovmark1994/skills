package org.example.proxy;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Loopback UDP relay for UDP exits (VLESS over mKCP). Xray refuses unencrypted VLESS to a public
 * address but allows it to loopback; the relay then sends the datagrams over the chosen network.
 * One upstream socket per local source port (mKCP opens one per connection).
 */
final class UdpRelay implements AutoCloseable {
    interface Binder { void bind(DatagramSocket socket) throws IOException; }
    /** Called once per finished session with its byte counts. */
    interface Listener { void closed(long up, long down, long durationMs, String end); }

    private static final int MAX_SESSIONS = 256;
    private static final long IDLE_MS = 120_000;
    private final DatagramSocket listener;
    private final InetSocketAddress remote;
    private final Binder binder;
    private final Listener report;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Map<SocketAddress, Session> sessions = new HashMap<>();

    private final class Session {
        final SocketAddress source; final DatagramSocket upstream;
        final long started = System.currentTimeMillis();
        volatile long up, down, last = System.currentTimeMillis();
        Session(SocketAddress source, DatagramSocket upstream) { this.source = source; this.upstream = upstream; }
    }

    UdpRelay(Binder binder, InetSocketAddress remote, Listener report) throws IOException {
        this.binder = binder; this.remote = remote; this.report = report;
        listener = new DatagramSocket(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
        daemon(this::accept, "proxy-udp").start();
        daemon(this::sweep, "proxy-udp-sweep").start();
    }
    int port() { return listener.getLocalPort(); }

    private static Thread daemon(Runnable action, String name) {
        Thread thread = new Thread(action, name); thread.setDaemon(true); return thread;
    }

    private void accept() {
        byte[] buffer = new byte[65535];
        DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
        while (!closed.get()) {
            try {
                packet.setData(buffer);
                listener.receive(packet);
                Session session = session(packet.getSocketAddress());
                if (session == null) continue;
                session.upstream.send(new DatagramPacket(packet.getData(), packet.getOffset(), packet.getLength()));
                session.up += packet.getLength(); session.last = System.currentTimeMillis();
            } catch (IOException ended) {
                if (closed.get()) return;
            }
        }
    }

    private Session session(SocketAddress source) throws IOException {
        synchronized (sessions) {
            Session known = sessions.get(source);
            if (known != null) return known;
            if (sessions.size() >= MAX_SESSIONS || closed.get()) return null;
            DatagramSocket upstream = new DatagramSocket();
            try {
                binder.bind(upstream);
                upstream.connect(remote);
            } catch (IOException | RuntimeException failed) { upstream.close(); throw failed; }
            Session session = new Session(source, upstream);
            sessions.put(source, session);
            daemon(() -> back(session), "proxy-udp-back").start();
            return session;
        }
    }

    private void back(Session session) {
        byte[] buffer = new byte[65535];
        DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
        String end = "closed";
        while (!closed.get()) {
            try {
                packet.setData(buffer);
                session.upstream.receive(packet);
                listener.send(new DatagramPacket(packet.getData(), packet.getOffset(), packet.getLength(), session.source));
                session.down += packet.getLength(); session.last = System.currentTimeMillis();
            } catch (IOException ended) {
                end = session.upstream.isClosed() ? "idle" : ended.getClass().getSimpleName();
                break;
            }
        }
        finish(session, end);
    }

    private void finish(Session session, String end) {
        boolean removed;
        synchronized (sessions) { removed = sessions.remove(session.source, session); }
        session.upstream.close();
        if (removed && report != null && !closed.get()) {
            try { report.closed(session.up, session.down, System.currentTimeMillis() - session.started, end); }
            catch (RuntimeException ignored) { /* Diagnostics never break the relay. */ }
        }
    }

    private void sweep() {
        while (!closed.get()) {
            try { Thread.sleep(10_000); } catch (InterruptedException stop) { return; }
            long now = System.currentTimeMillis();
            ArrayList<Session> idle = new ArrayList<>();
            synchronized (sessions) {
                for (Session session : sessions.values()) if (now - session.last > IDLE_MS) idle.add(session);
            }
            for (Session session : idle) session.upstream.close();   // its reader thread reports and removes it
        }
    }

    int sessions() { synchronized (sessions) { return sessions.size(); } }

    @Override public void close() {
        if (!closed.compareAndSet(false, true)) return;
        listener.close();
        synchronized (sessions) {
            for (Session session : sessions.values()) session.upstream.close();
            sessions.clear();
        }
    }
}
