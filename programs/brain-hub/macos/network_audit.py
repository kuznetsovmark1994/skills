#!/usr/bin/env python3
"""Record observed Chrome and Codex sockets and LuLu blocks on this Mac."""

import datetime as dt
import ipaddress
import json
import os
import re
import signal
import stat
import subprocess
import sys
import threading
import time
from pathlib import Path


HOME = Path.home()
PRIVATE = HOME / "Library" / "Application Support" / "Brain Hub" / "Private"
ROOTS = {
    "Chrome": ("/Applications/Google Chrome.app",),
    "Codex": ("/Applications/ChatGPT.app", str(HOME / ".codex/computer-use/Codex Computer Use.app")),
}
PORTS = {"Chrome": 18081, "Codex": 18083}
INTERVAL = 10


def app_for(path):
    for app, roots in ROOTS.items():
        if any(path == root or path.startswith(root + "/") for root in roots):
            return app
    return None


def record(event, **fields):
    now = dt.datetime.now(dt.timezone.utc)
    path = PRIVATE / f"network-audit-{now:%Y-%m-%d}.jsonl"
    line = json.dumps({"at": now.isoformat(timespec="milliseconds"), "event": event, **fields})
    fd = os.open(path, os.O_WRONLY | os.O_APPEND | os.O_CREAT | os.O_NOFOLLOW, 0o600)
    with os.fdopen(fd, "ab") as stream:
        info = os.fstat(stream.fileno())
        if not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid() or stat.S_IMODE(info.st_mode) != 0o600:
            raise ValueError("The network audit log must be a private file owned by the current user.")
        stream.write(line.encode() + b"\n")


def processes():
    result = subprocess.run(("/bin/ps", "-axo", "pid=,ppid=,comm="), check=True,
                            capture_output=True, text=True, timeout=5)
    rows = [row.split(maxsplit=2) for row in result.stdout.splitlines() if row.strip()]
    paths = {pid: path for pid, _, path in rows}
    scoped = {pid: (app, False) for pid, path in paths.items() if (app := app_for(path))}
    while True:
        children = {pid: (scoped[parent][0], True) for pid, parent, _ in rows
                    if parent in scoped and pid not in scoped}
        if not children:
            return paths, scoped
        scoped.update(children)


def endpoint(value):
    host, _, port = value.rpartition(":")
    try:
        address = ipaddress.ip_address(host.strip("[]"))
    except ValueError:
        address = None
    scope = "loopback" if address and address.is_loopback else "external" if address else "hostname"
    return {"scope": scope, "ip": str(address) if address else None, "port": int(port) if port.isdecimal() else None}


def sample():
    paths, scoped = processes()
    counters = {app: {"processes": 0, "proxy_tcp": 0, "unconnected_udp": 0, "other_peers": []} for app in ROOTS}
    for app, _ in scoped.values():
        counters[app]["processes"] += 1
    if scoped:
        result = subprocess.run(("/usr/sbin/lsof", "-nP", "-a", "-p", ",".join(scoped), "-i", "-FpfPn"),
                                capture_output=True, text=True, timeout=7)
        if result.returncode not in (0, 1) or (result.returncode == 1 and result.stderr.strip()):
            raise ValueError("lsof could not enumerate scoped sockets.")
        pid, protocol = None, None
        for row in result.stdout.splitlines():
            field, value = row[:1], row[1:]
            if field == "p":
                pid = value
            elif field == "f":
                protocol = None
            elif field == "P":
                protocol = value
            elif field == "n" and pid in scoped and protocol in ("TCP", "UDP"):
                app, child = scoped[pid]
                current = counters[app]
                _, arrow, peer = value.partition("->")
                if not arrow:
                    if protocol == "UDP":
                        current["unconnected_udp"] += 1
                    continue
                if protocol == "TCP" and peer == f"127.0.0.1:{PORTS[app]}":
                    current["proxy_tcp"] += 1
                else:
                    current["other_peers"].append({"process": Path(paths[pid]).name,
                                                   "child": child, "protocol": protocol, **endpoint(peer)})
    record("socket_sample", apps=counters)


def blocks(stream):
    for line in stream:
        try:
            event = json.loads(line)
        except ValueError:
            continue
        if not isinstance(event, dict):
            continue
        message = event.get("eventMessage", "")
        path, arrow, destination = message.removeprefix("blocked ").partition(" -> ")
        peer, _, rule = destination.partition(" (rule:")
        app = app_for(path)
        child = app is None
        if child:
            match = re.search(r", path: (.+?), name: ", rule)
            app = app_for(match[1]) if match else None
        if arrow and app:
            record("lulu_block", app=app, process=Path(path).name, child=child, **endpoint(peer))


def stop(_signal, _frame):
    raise SystemExit(0)


def run():
    predicate = 'subsystem == "com.objective-see.lulu" AND eventMessage BEGINSWITH "blocked "'
    signal.signal(signal.SIGTERM, stop)
    with subprocess.Popen(("/usr/bin/log", "stream", "--style", "ndjson", "--predicate", predicate),
                          stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True) as stream:
        reader = threading.Thread(target=blocks, args=(stream.stdout,), daemon=True)
        reader.start()
        record("audit_started", sample_seconds=INTERVAL)
        try:
            while reader.is_alive() and stream.poll() is None:
                try:
                    sample()
                except (ValueError, subprocess.SubprocessError) as error:
                    record("sample_error", error=type(error).__name__)
                time.sleep(INTERVAL)
            record("lulu_stream_stopped", status=stream.poll())
        finally:
            if stream.poll() is None:
                stream.terminate()


if __name__ == "__main__":
    info = PRIVATE.lstat()
    if not stat.S_ISDIR(info.st_mode) or info.st_uid != os.getuid() or stat.S_IMODE(info.st_mode) != 0o700:
        raise ValueError("The Brain Hub Private directory must be owned by the current user with mode 0700.")
    sample() if sys.argv[1:] == ["--once"] else run()
