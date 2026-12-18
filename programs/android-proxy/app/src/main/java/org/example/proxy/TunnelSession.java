package org.example.proxy;

/**
 * One running core plus the VPN interface feeding it. Every (re)connect first stops the old
 * core (it holds a duplicate of the TUN fd), keeps an existing interface and starts the core
 * again with it. A network handover therefore never opens a gap where the selected apps
 * could go out directly, even when the new core fails to start.
 */
final class TunnelSession implements ConnectionController.Session {
    interface Tun extends AutoCloseable { int fd(); }
    interface Platform {
        Tun establish() throws Exception;
        /** Starts relay and core; the returned handle stops the core first, then the relay. */
        AutoCloseable startCore(int tunFd) throws Exception;
    }
    private final Platform platform;
    private Tun tun;
    private AutoCloseable core;

    TunnelSession(Platform platform) { this.platform = platform; }

    boolean hasTun() { return tun != null; }

    @Override public void reconnect() throws Exception {
        stopCore();
        if (tun == null) tun = platform.establish();
        core = platform.startCore(tun.fd());
    }

    private void stopCore() throws Exception {
        AutoCloseable running = core;
        core = null;
        if (running != null) running.close();
    }

    private void closeTun() throws Exception {
        Tun open = tun;
        tun = null;
        if (open != null) open.close();
    }

    @Override public void close() throws Exception {
        Exception failure = null;
        try { stopCore(); } catch (Exception problem) { failure = problem; }
        try { closeTun(); } catch (Exception problem) { if (failure == null) failure = problem; }
        if (failure != null) throw failure;
    }
}
