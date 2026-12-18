package org.example.proxy;

import static org.junit.Assert.*;
import java.net.*;
import java.io.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.SocketFactory;
import org.junit.Test;

public class SocketRelayTest {
    @Test public void transportsBytesBothWaysThroughTheSelectedSocketFactory() throws Exception {
        var executor = Executors.newSingleThreadExecutor();
        AtomicInteger created = new AtomicInteger();
        SocketFactory selected = new SocketFactory() {
            public Socket createSocket() { created.incrementAndGet(); return new Socket(); }
            public Socket createSocket(String h, int p) { throw new UnsupportedOperationException(); }
            public Socket createSocket(String h, int p, InetAddress l, int q) { throw new UnsupportedOperationException(); }
            public Socket createSocket(InetAddress h, int p) { throw new UnsupportedOperationException(); }
            public Socket createSocket(InetAddress h, int p, InetAddress l, int q) { throw new UnsupportedOperationException(); }
        };
        byte[] sent = new byte[128 * 1024]; new java.util.Random(40).nextBytes(sent);
        try (ServerSocket server = new ServerSocket(0, 4, InetAddress.getLoopbackAddress());
             SocketRelay relay = new SocketRelay(selected,
                     new InetSocketAddress(InetAddress.getLoopbackAddress(), server.getLocalPort()))) {
            assertTrue(relay.port() > 0);
            Future<?> peer = executor.submit(() -> {
                try (Socket s = server.accept()) {
                    s.setSoTimeout(3000);
                    byte[] received = s.getInputStream().readAllBytes();
                    assertArrayEquals(sent, received);
                    s.getOutputStream().write(received);
                    s.shutdownOutput();
                } catch (IOException e) { throw new RuntimeException(e); }
            });
            try (Socket client = new Socket(InetAddress.getLoopbackAddress(), relay.port())) {
                client.setSoTimeout(4000);
                client.getOutputStream().write(sent); client.shutdownOutput();
                assertArrayEquals(sent, client.getInputStream().readAllBytes());
            }
            peer.get(4, TimeUnit.SECONDS);
            assertEquals(1, created.get());
        } finally { executor.shutdownNow(); }
    }

    @Test public void closeTerminatesBothEndsOfAnActiveTransport() throws Exception {
        var executor = Executors.newSingleThreadExecutor(); CountDownLatch connected = new CountDownLatch(1);
        try (ServerSocket server = new ServerSocket(0, 4, InetAddress.getLoopbackAddress());
             SocketRelay relay = new SocketRelay(SocketFactory.getDefault(),
                     new InetSocketAddress(InetAddress.getLoopbackAddress(), server.getLocalPort()))) {
            Future<Integer> peer = executor.submit(() -> {
                try (Socket s = server.accept()) {
                    s.setSoTimeout(3000); assertEquals(40, s.getInputStream().read());
                    connected.countDown(); return s.getInputStream().read();
                }
            });
            try (Socket client = new Socket(InetAddress.getLoopbackAddress(), relay.port())) {
                client.setSoTimeout(3000); client.getOutputStream().write(40);
                assertTrue(connected.await(3, TimeUnit.SECONDS));
                relay.close(); relay.close();
                assertEquals(-1, client.getInputStream().read());
                assertEquals(Integer.valueOf(-1), peer.get(3, TimeUnit.SECONDS));
            }
        } finally { executor.shutdownNow(); }
    }
}
