package org.example.proxy;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.SocketFactory;

final class SocketRelay implements AutoCloseable {
    /** One direction of a bridged connection: bytes, first and last byte, how it ended. */
    static final class Flow {
        volatile long bytes, firstNs, lastNs, endNs;
        volatile String end = "";
    }
    /** Called once per bridged connection; connectMs is -1 when the server was not reached. */
    interface Listener { void closed(long connectMs, String connectError, long startNs, Flow up, Flow down); }

    private final ServerSocket listener;
    private final Listener report;
    private final SocketFactory selected;
    private final InetSocketAddress remote;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Set<Socket> live = new HashSet<>();
    private final Semaphore transports = new Semaphore(512);
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(0, 1026, 30, TimeUnit.SECONDS,
            new SynchronousQueue<>(), r -> daemon(r, "proxy-transfer"));

    SocketRelay(SocketFactory selected, InetSocketAddress remote) throws IOException {
        this(selected, remote, null);
    }
    SocketRelay(SocketFactory selected, InetSocketAddress remote, Listener report) throws IOException {
        this.selected = selected; this.remote = remote; this.report = report;
        listener = new ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"));
        daemon(this::accept, "proxy-relay").start();
    }
    private static Thread daemon(Runnable action, String name) {
        Thread thread = new Thread(action, name); thread.setDaemon(true); return thread;
    }
    int port() { return listener.getLocalPort(); }

    private void accept() {
        while (!closed.get()) {
            Socket socket = null;
            try {
                socket = listener.accept();
                if (!transports.tryAcquire()) { socket.close(); continue; }
                Socket client = socket;
                if (!register(client)) { transports.release(); continue; }
                try { workers.execute(() -> bridge(client)); }
                catch (RuntimeException rejected) { dispose(client); transports.release(); }
            } catch (IOException ended) {
                if (socket != null) dispose(socket);
                if (!closed.get()) close();
            }
        }
    }
    private boolean register(Socket socket) {
        synchronized (live) {
            if (closed.get()) { quietClose(socket); return false; }
            live.add(socket); return true;
        }
    }
    private void dispose(Socket socket) {
        synchronized (live) { live.remove(socket); }
        quietClose(socket);
    }
    private static void quietClose(Socket socket) {
        try { socket.close(); } catch (IOException alreadyClosed) { /* Terminal cleanup. */ }
    }
    private void bridge(Socket client) {
        Socket upstream = null;
        long startNs = System.nanoTime(), connectMs = -1;
        String connectError = "";
        Flow up = new Flow(), down = new Flow();
        try {
            // Android's Network-bound SocketFactory attaches the chosen network before
            // connect(). Native Go sockets cannot do this through the packaged AAR.
            upstream = selected.createSocket();
            if (!register(upstream)) return;
            upstream.setTcpNoDelay(true); upstream.setKeepAlive(true); client.setTcpNoDelay(true);
            try { upstream.connect(remote, 8000); }
            catch (IOException failed) { connectError = failed.getClass().getSimpleName(); throw failed; }
            connectMs = (System.nanoTime() - startNs) / 1_000_000;
            Socket server = upstream;
            Future<?> reverse = workers.submit(() -> pump(server, client, down));
            pump(client, server, up);
            reverse.get();
        } catch (Exception ended) {
            // A closed transport is retried by Xray; errors never contain profile data.
        } finally {
            dispose(client); if (upstream != null) dispose(upstream);
            transports.release();
            Listener listener = report;
            if (listener != null && !closed.get()) {
                try { listener.closed(connectMs, connectError, startNs, up, down); }
                catch (RuntimeException ignored) { /* Diagnostics never break the relay. */ }
            }
        }
    }
    private static void pump(Socket from, Socket to, Flow flow) {
        try {
            InputStream input = from.getInputStream(); OutputStream output = to.getOutputStream();
            byte[] buffer = new byte[32768]; int size;
            while ((size = input.read(buffer)) != -1) {
                long now = System.nanoTime();
                if (flow.firstNs == 0) flow.firstNs = now;
                flow.lastNs = now; flow.bytes += size;
                output.write(buffer, 0, size);
            }
            flow.end = "eof";
            try { to.shutdownOutput(); } catch (IOException alreadyClosed) { /* Peer is gone. */ }
        } catch (IOException ended) {
            flow.end = ended.getClass().getSimpleName();
            quietClose(from); quietClose(to);
        } finally {
            flow.endNs = System.nanoTime();
        }
    }
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        try { listener.close(); } catch (IOException alreadyClosed) { /* Terminal cleanup. */ }
        synchronized (live) { for (Socket socket : live) quietClose(socket); live.clear(); }
        workers.shutdownNow();
    }
}
