package org.example.proxy;

import static org.junit.Assert.*;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.Test;

public class TunnelSessionTest {
    private final List<String> log = new ArrayList<>();
    private int tuns;
    private final TunnelSession.Platform platform = new TunnelSession.Platform() {
        public TunnelSession.Tun establish() {
            int fd = 100 + ++tuns;
            log.add("establish " + fd);
            return new TunnelSession.Tun() {
                public int fd() { return fd; }
                public void close() { log.add("close tun " + fd); }
            };
        }
        public AutoCloseable startCore(int fd) {
            log.add("core fd=" + fd);
            return () -> log.add("stop core");
        }
    };

    @Test public void startsTheCoreWithTheVpnInterface() throws Exception {
        TunnelSession session = new TunnelSession(platform);
        session.reconnect();
        assertTrue(session.hasTun());
        assertEquals(List.of("establish 101", "core fd=101"), log);
    }

    @Test public void handoverKeepsTheInterfaceAndRestartsOnlyTheCore() throws Exception {
        TunnelSession session = new TunnelSession(platform);
        session.reconnect();
        log.clear();
        session.reconnect();
        // The core holds a duplicate of the TUN fd: it stops first, the interface stays.
        assertEquals(List.of("stop core", "core fd=101"), log);
    }

    @Test public void failedHandoverKeepsTheInterfaceSoAppsNeverGoDirect() throws Exception {
        AtomicBoolean fail = new AtomicBoolean();
        TunnelSession session = new TunnelSession(new TunnelSession.Platform() {
            public TunnelSession.Tun establish() throws Exception { return platform.establish(); }
            public AutoCloseable startCore(int fd) throws Exception {
                if (fail.get()) throw new IllegalStateException("server unreachable");
                return platform.startCore(fd);
            }
        });
        session.reconnect();
        fail.set(true);
        assertThrows(IllegalStateException.class, session::reconnect);
        assertTrue(session.hasTun());
        assertFalse(log.contains("close tun 101"));
    }

    @Test public void closeReleasesCoreAndTun() throws Exception {
        TunnelSession session = new TunnelSession(platform);
        session.reconnect();
        log.clear();
        session.close();
        assertEquals(List.of("stop core", "close tun 101"), log);
    }
}
