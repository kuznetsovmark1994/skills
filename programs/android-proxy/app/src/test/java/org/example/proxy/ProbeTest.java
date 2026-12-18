package org.example.proxy;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;

public class ProbeTest {
    @Test public void socksHandshakeUsesPasswordAndDomainName() throws Exception {
        AtomicReference<byte[]> request = new AtomicReference<>();
        AtomicReference<byte[]> auth = new AtomicReference<>();
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            Thread fake = new Thread(() -> {
                try (Socket peer = server.accept()) {
                    InputStream in = peer.getInputStream(); OutputStream out = peer.getOutputStream();
                    assertArrayEquals(new byte[]{5, 1, 2}, in.readNBytes(3));
                    out.write(new byte[]{5, 2}); out.flush();
                    byte[] head = in.readNBytes(2);
                    byte[] user = in.readNBytes(head[1]);
                    byte[] passLength = in.readNBytes(1);
                    byte[] pass = in.readNBytes(passLength[0]);
                    auth.set((new String(user, StandardCharsets.UTF_8) + ":" + new String(pass, StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8));
                    out.write(new byte[]{1, 0}); out.flush();
                    byte[] fixed = in.readNBytes(5);
                    byte[] rest = in.readNBytes(fixed[4] + 2);
                    byte[] all = new byte[fixed.length + rest.length];
                    System.arraycopy(fixed, 0, all, 0, 5); System.arraycopy(rest, 0, all, 5, rest.length);
                    request.set(all);
                    out.write(new byte[]{5, 0, 0, 1, 127, 0, 0, 1, 0, 80}); out.flush();
                } catch (Exception failed) { throw new RuntimeException(failed); }
            });
            fake.start();
            try (Socket socket = new Socket("127.0.0.1", server.getLocalPort())) {
                Probe.socks5(socket, new Probe.Socks(server.getLocalPort(), "u1", "secret"), "www.youtube.com", 443);
            }
            fake.join(5000);
        }
        assertEquals("u1:secret", new String(auth.get(), StandardCharsets.UTF_8));
        byte[] sent = request.get();
        assertEquals(5, sent[0]); assertEquals(1, sent[1]); assertEquals(3, sent[3]);
        assertEquals("www.youtube.com", new String(sent, 5, sent[4], StandardCharsets.US_ASCII));
        assertEquals(443, ((sent[sent.length - 2] & 0xff) << 8) | (sent[sent.length - 1] & 0xff));
    }

    @Test public void refusedConnectIsReportedNotThrown() throws Exception {
        int port;
        try (ServerSocket closed = new ServerSocket(0)) { port = closed.getLocalPort(); }
        Probe.Result result = Probe.connect(javax.net.SocketFactory.getDefault(), "127.0.0.1", port);
        assertEquals(-1, result.connectMs);
        assertEquals("ConnectException", result.error);
    }
    @Test public void readsContentLengthCaseInsensitively() {
        assertEquals(262144, Probe.contentLength("HTTP/1.1 200 OK\r\ncontent-LENGTH: 262144\r\nX: y\r\n\r\n"));
        assertEquals(-1, Probe.contentLength("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n"));
    }
}
