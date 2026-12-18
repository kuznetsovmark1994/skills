#!/usr/bin/env python3
"""Verify both paths to the exit server (direct and via an SSH jump host) and select the transport for new Xray connections."""

import asyncio
from copy import deepcopy
from dataclasses import dataclass
from ipaddress import IPv4Address
import json
import os
from pathlib import Path
import resource
import socket
import tempfile
import time


SUPPORT = Path.home() / "Library/Application Support/Brain Hub"
PRIVATE = SUPPORT / "Private"
XRAY = SUPPORT / "bin/xray"
STATE = PRIVATE / "proxy-route.json"
PROBE_CONFIG = PRIVATE / "xray-route-probes.json"
EXIT_IP = os.environ.get("BRAINHUB_EXIT_IP", "203.0.113.10")  # public IPv4 of your Xray server
JUMP_HOST = os.environ.get("BRAINHUB_SSH_HOST", "proxy-jump")  # ssh alias of a fallback host (optional)
EXIT = (EXIT_IP, 443)
SSH = ("127.0.0.1", 18443)
TRANSPORT = ("127.0.0.1", 18444)
PORTS = {"direct": 18186, "ssh": 18187, "provider": 18188}
INTERFACE = "en0"
IP_BOUND_IF = 25  # Darwin <netinet/in.h>
CHECK_INTERVAL = 20
CONFIRMATIONS = 2
IDLE_TIMEOUT = 600
HALF_CLOSE_TIMEOUT = 30
TRACE = "https://1.1.1.1/cdn-cgi/trace"


def atomic_write(path, data):
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as pending:
        temporary = Path(pending.name)
    try:
        temporary.write_bytes(data)
        temporary.replace(path)
    finally:
        temporary.unlink(missing_ok=True)


def json_bytes(value):
    return (json.dumps(value, indent=2) + "\n").encode()


def local_transport(outbound):
    for server in outbound["settings"]["vnext"]:
        endpoint = server["address"], server["port"]
        if endpoint not in (EXIT, SSH, TRANSPORT):
            raise ValueError(f"Unexpected Xray endpoint {endpoint}")
        server["address"], server["port"] = TRANSPORT
    outbound.get("streamSettings", {}).get("sockopt", {}).pop("interface", None)


def application_profile(profile):
    for outbound in profile["outbounds"]:
        if outbound.get("protocol") == "vless":
            local_transport(outbound)
    return profile


def probes_profile(profile):
    source = next(o for o in profile["outbounds"] if o.get("tag") == "brain-hub-chrome-exit")
    direct, ssh = deepcopy(source), deepcopy(source)
    for route, outbound, destination in (("direct", direct, EXIT), ("ssh", ssh, SSH)):
        local_transport(outbound)
        outbound["tag"] = route
        for server in outbound["settings"]["vnext"]:
            server["address"], server["port"] = destination
    direct["streamSettings"].setdefault("sockopt", {})["interface"] = INTERFACE
    provider = {
        "tag": "provider",
        "protocol": "freedom",
        "streamSettings": {"sockopt": {"interface": INTERFACE}},
    }
    return {
        "log": {"loglevel": "warning"},
        "inbounds": [
            {"tag": route, "protocol": "http", "listen": "127.0.0.1", "port": port}
            for route, port in PORTS.items()
        ],
        "outbounds": [direct, ssh, provider],
        "routing": {
            "rules": [
                {"type": "field", "inboundTag": [route], "outboundTag": route}
                for route in PORTS
            ],
        },
    }


@dataclass
class Route:
    mode: str = "direct"
    fallback_provider: str = ""
    streak: int = 0
    sampled_provider: str = ""

    def observe(self, provider, direct_ok, ssh_ok):
        if provider != self.sampled_provider:
            self.streak, self.sampled_provider = 0, provider
        if self.mode == "direct":
            failed = bool(provider) and not direct_ok and ssh_ok
            self.streak = self.streak + 1 if failed else 0
            if self.streak >= CONFIRMATIONS:
                self.mode, self.fallback_provider, self.streak = "ssh", provider, 0
                return "direct_failed_ssh_verified"
            return ""
        if provider and not self.fallback_provider:
            self.fallback_provider = provider
        changed = bool(provider) and provider != self.fallback_provider
        self.streak = self.streak + 1 if changed and direct_ok else 0
        if self.streak >= CONFIRMATIONS:
            self.mode, self.fallback_provider, self.streak = "direct", "", 0
            return "provider_changed_direct_verified"
        return ""


async def probe(port):
    result = await asyncio.create_subprocess_exec(
        "/usr/bin/curl", "-qfsS", "--noproxy", "",
        "--proxy", f"http://127.0.0.1:{port}",
        "--connect-timeout", "4", "--max-time", "8", TRACE,
        stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.DEVNULL,
    )
    output, _ = await result.communicate()
    if result.returncode == 0:
        for line in output.decode("utf-8", "replace").splitlines():
            if line.startswith("ip="):
                try:
                    ip = IPv4Address(line[3:])
                    return str(ip) if ip.is_global else ""
                except ValueError:
                    break
    return ""


async def check_routes(route):
    while True:
        direct, ssh, provider = await asyncio.gather(*(probe(PORTS[name]) for name in ("direct", "ssh", "provider")))
        provider = provider if provider != EXIT[0] else ""
        direct_ok, ssh_ok = direct == EXIT[0], ssh == EXIT[0]
        reason = route.observe(provider, direct_ok, ssh_ok)
        if reason:
            print(f"{route.mode}: {reason}", flush=True)
        atomic_write(STATE, json_bytes({
            "mode": route.mode, "fallback_provider": route.fallback_provider,
            "checked_at": time.time(), "provider": provider,
            "direct_ok": direct_ok, "ssh_ok": ssh_ok,
        }))
        await asyncio.sleep(CHECK_INTERVAL)


async def copy_stream(reader, writer, last_activity):
    while True:
        remaining = last_activity[0] + IDLE_TIMEOUT - time.monotonic()
        if remaining <= 0:
            raise asyncio.TimeoutError
        try:
            data = await asyncio.wait_for(reader.read(65536), timeout=remaining)
        except asyncio.TimeoutError:
            continue
        if not data:
            writer.write_eof()
            return
        last_activity[0] = time.monotonic()
        writer.write(data)
        await asyncio.wait_for(writer.drain(), timeout=HALF_CLOSE_TIMEOUT)


async def forward_streams(client_reader, client_writer, server_reader, server_writer):
    last_activity = [time.monotonic()]
    transfers = [
        asyncio.create_task(copy_stream(client_reader, server_writer, last_activity)),
        asyncio.create_task(copy_stream(server_reader, client_writer, last_activity)),
    ]
    completed = False
    try:
        done, pending = await asyncio.wait(transfers, return_when=asyncio.FIRST_COMPLETED)
        for transfer in done:
            transfer.result()
        last_activity[0] = time.monotonic()
        while pending:
            remaining = last_activity[0] + HALF_CLOSE_TIMEOUT - time.monotonic()
            if remaining <= 0:
                raise asyncio.TimeoutError
            done, pending = await asyncio.wait(pending, timeout=remaining)
            for transfer in done:
                transfer.result()
        completed = True
    except (OSError, asyncio.TimeoutError):
        pass
    finally:
        for transfer in transfers:
            transfer.cancel()
        writers = (client_writer, server_writer)
        if completed:
            for writer in writers:
                writer.close()
            try:
                await asyncio.wait_for(
                    asyncio.gather(*(writer.wait_closed() for writer in writers), return_exceptions=True),
                    timeout=2,
                )
            except asyncio.TimeoutError:
                completed = False
        if not completed:
            for writer in writers:
                writer.transport.abort()
        await asyncio.gather(*transfers, return_exceptions=True)


async def relay(route, client_reader, client_writer):
    upstream = None
    try:
        upstream = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        upstream.setblocking(False)
        target = SSH
        if route.mode == "direct":
            upstream.setsockopt(socket.IPPROTO_IP, IP_BOUND_IF, socket.if_nametoindex(INTERFACE))
            target = EXIT
        await asyncio.wait_for(asyncio.get_running_loop().sock_connect(upstream, target), timeout=8)
        server_reader, server_writer = await asyncio.open_connection(sock=upstream)
    except (OSError, asyncio.TimeoutError, asyncio.CancelledError):
        client_writer.transport.abort()
        if upstream is not None:
            upstream.close()
        return
    await forward_streams(client_reader, client_writer, server_reader, server_writer)


def connection_limit():
    soft, hard = resource.getrlimit(resource.RLIMIT_NOFILE)
    desired = 2048 if hard == resource.RLIM_INFINITY else min(2048, hard)
    if soft != resource.RLIM_INFINITY and soft < desired:
        try:
            resource.setrlimit(resource.RLIMIT_NOFILE, (desired, hard))
            soft = desired
        except (OSError, ValueError):
            pass
    # Two sockets per relay. Reserve descriptors for accepts, probes and logs.
    return 512 if soft == resource.RLIM_INFINITY else min(512, max(0, (soft - 64) // 2))


async def main():
    limit = connection_limit()
    route = Route()
    if STATE.is_file():
        existing = json.loads(STATE.read_bytes())
        if existing["mode"] == "ssh":
            route = Route("ssh", existing.get("fallback_provider", ""))
    health_xray = await asyncio.create_subprocess_exec(str(XRAY), "run", "-config", str(PROBE_CONFIG))
    active = set()

    def accept(reader, writer):
        if len(active) >= limit:
            writer.transport.abort()
            return
        task = asyncio.create_task(relay(route, reader, writer))
        active.add(task)
        task.add_done_callback(active.discard)

    try:
        server = await asyncio.start_server(accept, *TRANSPORT, backlog=16)
        async with server:
            guard = asyncio.create_task(health_xray.wait())
            checks = asyncio.create_task(check_routes(route))
            _, pending = await asyncio.wait((guard, checks), return_when=asyncio.FIRST_COMPLETED)
            for task in pending:
                task.cancel()
            if checks.done():
                checks.result()
            raise RuntimeError(f"Xray route probes exited ({health_xray.returncode})")
    finally:
        for task in active:
            task.cancel()
        await asyncio.gather(*active, return_exceptions=True)
        if health_xray.returncode is None:
            health_xray.terminate()
            await health_xray.wait()


if __name__ == "__main__":
    os.umask(0o077)
    asyncio.run(main())
