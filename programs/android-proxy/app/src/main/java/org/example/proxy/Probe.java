package org.example.proxy;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import javax.net.SocketFactory;
import java.util.Collections;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * One timed HTTPS GET with full control over the path: which address the TCP connection goes to,
 * an optional local SOCKS5 hop (the tunnel), the TLS name, and how many body bytes to read.
 * The result shows where a connection dies: connect, TLS, first byte, or a freeze mid-body.
 */
final class Probe {
    static final class Result {
        long connectMs = -1, tlsMs = -1, firstByteMs = -1, totalMs = -1, bytes, stallAfter = -1;
        int status = -1;
        String error = "";
        boolean complete;

        Object[] fields(String name, String path) {
            return new Object[]{"name", name, "path", path, "ok", error.isEmpty() && status > 0,
                    "status", status, "conn", connectMs, "tls", tlsMs, "ttfb", firstByteMs, "ms", totalMs,
                    "bytes", bytes, "done", complete, "stall", stallAfter, "err", error};
        }
    }

    static final class Socks {
        final int port; final String user, pass;
        Socks(int port, String user, String pass) { this.port = port; this.user = user; this.pass = pass; }
    }

    private Probe() {}

    /**
     * @param connectHost address to open TCP to (ignored with SOCKS)
     * @param tlsName     SNI and certificate name; also the Host header
     * @param limit       stop after this many body bytes
     */
    static Result get(SocketFactory factory, String connectHost, int connectPort, Socks socks,
                      String tlsName, String target, String token, int limit, int readTimeoutMs) {
        Result result = new Result();
        long start = System.nanoTime();
        Socket raw = null;
        try {
            raw = factory.createSocket();
            raw.setSoTimeout(readTimeoutMs);
            raw.setTcpNoDelay(true);
            if (socks == null) {
                raw.connect(new InetSocketAddress(connectHost, connectPort), 8000);
            } else {
                raw.connect(new InetSocketAddress("127.0.0.1", socks.port), 3000);
                socks5(raw, socks, tlsName, 443);
            }
            result.connectMs = ms(start);
            SSLSocket tls = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault())
                    .createSocket(raw, tlsName, socks == null ? connectPort : 443, true);
            tls.setSoTimeout(readTimeoutMs);
            // Standard certificate and name check; a mismatch fails the handshake (DPI/MITM shows here).
            SSLParameters params = tls.getSSLParameters();
            params.setEndpointIdentificationAlgorithm("HTTPS");
            params.setServerNames(Collections.singletonList(new SNIHostName(tlsName)));
            tls.setSSLParameters(params);
            tls.startHandshake();
            result.tlsMs = ms(start);
            OutputStream out = tls.getOutputStream();
            String request = "GET " + target + " HTTP/1.1\r\nHost: " + tlsName + "\r\n"
                    + "User-Agent: Mozilla/5.0 (Linux; Android 16) SelectiveProxyProbe/1.0\r\n"
                    + "Accept: */*\r\nAccept-Encoding: identity\r\nConnection: close\r\n"
                    + (token == null ? "" : "X-Token: " + token + "\r\n") + "\r\n";
            out.write(request.getBytes(StandardCharsets.US_ASCII)); out.flush();
            InputStream in = tls.getInputStream();
            byte[] buffer = new byte[16384];
            long total = 0, length = -1; int headerEnd = -1;
            StringBuilder head = new StringBuilder();
            while (true) {
                int size;
                try { size = in.read(buffer); }
                catch (SocketTimeoutException frozen) {
                    result.stallAfter = total; result.error = "stall"; break;
                }
                if (size == -1) { result.complete = true; break; }
                if (result.firstByteMs < 0) result.firstByteMs = ms(start);
                if (headerEnd < 0) {
                    head.append(new String(buffer, 0, size, StandardCharsets.ISO_8859_1));
                    int at = head.indexOf("\r\n\r\n");
                    if (at >= 0) {
                        headerEnd = at + 4;
                        String first = head.substring(0, Math.max(0, head.indexOf("\r\n")));
                        String[] parts = first.split(" ");
                        if (parts.length > 1) try { result.status = Integer.parseInt(parts[1]); } catch (NumberFormatException ignored) { /* raw */ }
                        total = head.length() - headerEnd;
                        length = contentLength(head.substring(0, headerEnd));
                        if (result.status == 204 || result.status == 304) length = 0;
                    }
                } else total += size;
                // Done at the limit or at the end of the body; no waiting for the server to close.
                if (total >= limit || (length >= 0 && total >= length)) { result.complete = true; break; }
            }
            result.bytes = total;
            tls.close();
        } catch (IOException | RuntimeException failed) {
            result.error = failed.getClass().getSimpleName();
        } finally {
            if (raw != null) try { raw.close(); } catch (IOException ignored) { /* closed */ }
        }
        result.totalMs = ms(start);
        return result;
    }

    static long contentLength(String head) {
        for (String line : head.split("\r\n")) {
            int colon = line.indexOf(':');
            if (colon > 0 && line.substring(0, colon).trim().equalsIgnoreCase("content-length")) {
                try { return Long.parseLong(line.substring(colon + 1).trim()); } catch (NumberFormatException bad) { return -1; }
            }
        }
        return -1;
    }

    /** Plain TCP connect, nothing sent. */
    static Result connect(SocketFactory factory, String host, int port) {
        Result result = new Result();
        long start = System.nanoTime();
        try (Socket socket = factory.createSocket()) {
            socket.connect(new InetSocketAddress(host, port), 8000);
            result.connectMs = ms(start); result.status = 1; result.complete = true;
        } catch (IOException | RuntimeException failed) {
            result.error = failed.getClass().getSimpleName();
        }
        result.totalMs = ms(start);
        return result;
    }

    /** RFC 1928/1929 CONNECT with a domain name, so the name is resolved on the server side. */
    static void socks5(Socket socket, Socks socks, String host, int port) throws IOException {
        OutputStream out = socket.getOutputStream(); InputStream in = socket.getInputStream();
        out.write(new byte[]{5, 1, 2}); out.flush();
        byte[] two = readFully(in, 2);
        if (two[0] != 5 || two[1] != 2) throw new IOException("socks method");
        byte[] user = socks.user.getBytes(StandardCharsets.UTF_8), pass = socks.pass.getBytes(StandardCharsets.UTF_8);
        byte[] auth = new byte[3 + user.length + pass.length];
        auth[0] = 1; auth[1] = (byte) user.length;
        System.arraycopy(user, 0, auth, 2, user.length);
        auth[2 + user.length] = (byte) pass.length;
        System.arraycopy(pass, 0, auth, 3 + user.length, pass.length);
        out.write(auth); out.flush();
        two = readFully(in, 2);
        if (two[1] != 0) throw new IOException("socks auth");
        byte[] name = host.getBytes(StandardCharsets.US_ASCII);
        byte[] request = new byte[7 + name.length];
        request[0] = 5; request[1] = 1; request[2] = 0; request[3] = 3; request[4] = (byte) name.length;
        System.arraycopy(name, 0, request, 5, name.length);
        request[5 + name.length] = (byte) (port >> 8); request[6 + name.length] = (byte) port;
        out.write(request); out.flush();
        byte[] reply = readFully(in, 4);
        if (reply[1] != 0) throw new IOException("socks connect " + reply[1]);
        int skip = reply[3] == 1 ? 4 : reply[3] == 4 ? 16 : (readFully(in, 1)[0] & 0xff);
        readFully(in, skip + 2);
    }

    private static byte[] readFully(InputStream in, int size) throws IOException {
        byte[] data = new byte[size]; int at = 0;
        while (at < size) {
            int got = in.read(data, at, size - at);
            if (got < 0) throw new IOException("socks eof");
            at += got;
        }
        return data;
    }

    private static long ms(long start) { return (System.nanoTime() - start) / 1_000_000; }
}
