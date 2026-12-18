import socket, threading

LISTEN = ("0.0.0.0", 8443)
import os
TARGET = (os.environ.get("RELAY_TARGET", "203.0.113.10"), 443)  # your Xray server


def pipe(a, b):
    try:
        while True:
            data = a.recv(65536)
            if not data:
                break
            b.sendall(data)
    except OSError:
        pass
    finally:
        for s, how in ((a, socket.SHUT_RD), (b, socket.SHUT_WR)):
            try:
                s.shutdown(how)
            except OSError:
                pass


def handle(client):
    try:
        enable_keepalive(client)
        upstream = socket.create_connection(TARGET, timeout=10)
    except OSError:
        client.close()
        return
    with client, upstream:
        upstream.settimeout(None)
        enable_keepalive(upstream)
        threading.Thread(target=pipe, args=(upstream, client), daemon=True).start()
        pipe(client, upstream)


def enable_keepalive(sock):
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_KEEPALIVE, 1)
    sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_KEEPIDLE, 60)
    sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_KEEPINTVL, 15)
    sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_KEEPCNT, 4)


srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
srv.bind(LISTEN)
srv.listen(256)
while True:
    c, _ = srv.accept()
    threading.Thread(target=handle, args=(c,), daemon=True).start()
