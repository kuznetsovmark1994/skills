package org.example.proxy;

import java.util.concurrent.Executor;

final class ConnectionController implements AutoCloseable {
    enum State { STOPPED, STARTING, RUNNING, ERROR }
    interface Session {
        void close() throws Exception;
        void reconnect() throws Exception;
    }
    interface Factory { Session open() throws Exception; }
    private final Executor executor;
    private final Factory factory;
    private final Runnable changed;
    private final Object lock = new Object();
    private volatile State state = State.STOPPED;
    private volatile boolean wanted, closed;
    private volatile long revision;
    private volatile String failureClass = "", failureWhy = "";
    // Owned exclusively by the serial executor.
    private Session session;
    private long sessionRevision;

    ConnectionController(Executor executor, Factory factory, Runnable changed) {
        this.executor = executor; this.factory = factory; this.changed = changed;
    }
    State state() { return state; }
    boolean wantsConnection() { return wanted; }
    String failureClass() { return failureClass; }
    /** 0.10.0: where the start failed, safe for the journal (our own messages only, class names otherwise). */
    String failureWhy() { return failureWhy; }

    /** Messages thrown by this app itself; anything else (core, config) may carry profile data. */
    static final java.util.Set<String> SAFE = java.util.Collections.unmodifiableSet(new java.util.HashSet<>(
            java.util.Arrays.asList("No validated physical network", "Network lost during setup", "VPN consent revoked",
                    "No physical network", "Core did not start", "Native session setup failed", "Core cleanup failed")));

    static String describe(Throwable failure) {
        StringBuilder out = new StringBuilder();
        Throwable t = failure;
        for (int depth = 0; t != null && depth < 4; depth++, t = t.getCause()) {
            if (out.length() > 0) out.append(" < ");
            String message = t.getMessage();
            out.append(message != null && SAFE.contains(message) ? message : t.getClass().getSimpleName());
            if (t.getCause() == t) break;
        }
        return out.toString();
    }

    void start() {
        synchronized (lock) {
            if (closed) return;
            if (!wanted) { wanted = true; revision++; }
            executor.execute(this::reconcile);
        }
    }
    void stop() {
        synchronized (lock) {
            if (closed) return;
            if (wanted) { wanted = false; revision++; }
            executor.execute(this::reconcile);
        }
    }
    void reconnect() {
        synchronized (lock) {
            if (closed || !wanted) return;
            revision++;
            executor.execute(this::reconcile);
        }
    }
    public void close() {
        synchronized (lock) {
            if (closed) return;
            closed = true; wanted = false; revision++;
            executor.execute(this::reconcile);
        }
    }
    private void emit(State next) { state = next; changed.run(); }

    private void reconcile() {
        while (true) {
            long expected = revision;
            try {
                if (session != null && !wanted) {
                    // Retain ownership if cleanup fails; never start a second native core.
                    session.close();
                    session = null;
                }
                if (!wanted) { emit(State.STOPPED); return; }
                if (session != null) {
                    if (sessionRevision == expected) return;
                    emit(State.STARTING);
                    // A handover replaces the transport, never the TUN. Failed reloads
                    // keep the selected apps captured until retry or explicit stop.
                    session.reconnect();
                    synchronized (lock) {
                        if (wanted && revision == expected) {
                            sessionRevision = expected;
                            failureClass = "";
                            emit(State.RUNNING);
                            return;
                        }
                    }
                    continue;
                }
                emit(State.STARTING);
                Session candidate = java.util.Objects.requireNonNull(factory.open());
                synchronized (lock) {
                    session = candidate;
                    sessionRevision = expected;
                    if (wanted && revision == expected) {
                        failureClass = "";
                        emit(State.RUNNING);
                        return;
                    }
                }
                // A stop or handover during setup invalidates the candidate before RUNNING.
            } catch (Exception failure) {
                failureClass = failure.getClass().getSimpleName();
                failureWhy = describe(failure);
                if (revision != expected) continue;
                emit(State.ERROR);
                return;
            }
        }
    }
}
