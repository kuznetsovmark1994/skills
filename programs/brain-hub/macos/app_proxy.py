#!/usr/bin/env python3
"""Configure separate loopback listeners for the Brain Hub Xray launch agent."""

import argparse
import concurrent.futures
import copy
import json
import os
import socket
import stat
import subprocess
import tempfile
import time
from pathlib import Path


APP_PORTS = {"Chrome": 18081, "Claude": 18082, "Codex": 18083}
STATUS_PORT = 18080
HOME_DIR = Path.home()
SUPPORT = HOME_DIR / "Library" / "Application Support" / "Brain Hub"
PRIVATE = SUPPORT / "Private"
PROFILE = PRIVATE / "xray-exit.json"
BACKUP = PRIVATE / "xray-exit.before-app-ports.json"
CHROME_INTERFACE_BACKUP = PRIVATE / "xray-exit.before-chrome-interface.json"
EXIT_IP = os.environ.get("BRAINHUB_EXIT_IP", "203.0.113.10")  # public IPv4 of your Xray server
JUMP_HOST = os.environ.get("BRAINHUB_SSH_HOST", "proxy-jump")  # ssh alias of a fallback host (optional)
CHROME_OUTBOUND = "brain-hub-chrome-exit"
XRAY = SUPPORT / "bin" / "xray"
SERVICE = f"gui/{os.getuid()}/org.example.brainhub.xray"


def read_private(path, mode=0o600):
    with os.fdopen(os.open(path, os.O_RDONLY | os.O_NOFOLLOW), "rb") as stream:
        info = os.fstat(stream.fileno())
        if not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid() or stat.S_IMODE(info.st_mode) != mode:
            raise ValueError(f"Unexpected owner or permissions: {path}")
        return stream.read()


def with_listeners(original):
    profile = json.loads(original)
    if not isinstance(profile, dict):
        raise ValueError("Unexpected Xray profile.")
    listeners = profile.get("inbounds")
    if not isinstance(listeners, list) or len(listeners) != 1:
        raise ValueError("Expected the original profile with a single HTTP listener.")
    inbound = listeners[0]
    if not isinstance(inbound, dict) or any(inbound.get(key) != value for key, value in (
        ("protocol", "http"), ("listen", "127.0.0.1"), ("port", STATUS_PORT),
    )):
        raise ValueError("The original local HTTP listener has changed.")
    listeners.extend(
        {**inbound, "port": port, "tag": f"brain-hub-{app.lower()}"}
        for app, port in APP_PORTS.items()
    )
    return (json.dumps(profile, indent=2) + "\n").encode()


def set_profile(data):
    with tempfile.TemporaryDirectory(dir=PRIVATE, prefix=".xray-config-") as directory:
        staged = Path(directory) / "client.json"
        staged.write_bytes(data)
        result = subprocess.run((XRAY, "run", "-test", "-config", staged), capture_output=True)
        if result.returncode:
            raise ValueError("Xray rejected the staged client profile.")
        staged.replace(PROFILE)


def verify_exit(port):
    result = subprocess.run((
        "/usr/bin/curl", "-qfsS", "--noproxy", "", "--proxy", f"http://127.0.0.1:{port}",
        "--connect-timeout", "2", "--max-time", "5", "https://www.cloudflare.com/cdn-cgi/trace",
    ), capture_output=True)
    return result.returncode == 0 and ("ip=" + EXIT_IP).encode() in set(result.stdout.splitlines())


def verify_ports(ports):
    with concurrent.futures.ThreadPoolExecutor(max_workers=len(ports)) as pool:
        for _ in range(3):
            if all(list(pool.map(verify_exit, ports))):
                return
            time.sleep(0.5)
    raise ValueError("One or more Xray listeners did not confirm the expected exit.")


def restart():
    subprocess.run(("/bin/launchctl", "kickstart", "-k", SERVICE), check=True)


def with_chrome_interface(data, interface, codex=False):
    profile = json.loads(data)
    listeners = {entry["port"]: entry for entry in profile["inbounds"]}
    if listeners.keys() != {STATUS_PORT, *APP_PORTS.values()} or "routing" in profile:
        raise ValueError("Expected the Brain Hub listeners without custom routing.")
    outbound, = profile["outbounds"]
    if outbound.get("protocol") != "vless":
        raise ValueError("Expected the VLESS outbound to the exit server.")
    peer, = outbound["settings"]["vnext"]
    if (peer.get("address"), peer.get("port")) != (EXIT_IP, 443):
        raise ValueError("The exit endpoint has changed.")
    chrome = copy.deepcopy(outbound)
    chrome["tag"] = CHROME_OUTBOUND
    chrome["streamSettings"].setdefault("sockopt", {})["interface"] = interface
    profile["outbounds"].append(chrome)
    health = listeners[STATUS_PORT]
    health.setdefault("tag", "brain-hub-health")
    tags = [health["tag"], listeners[APP_PORTS["Chrome"]]["tag"]]
    if codex:
        tags.append(listeners[APP_PORTS["Codex"]]["tag"])
    profile["routing"] = {"rules": [{
        "type": "field",
        "inboundTag": tags,
        "outboundTag": CHROME_OUTBOUND,
    }]}
    return (json.dumps(profile, indent=2) + "\n").encode()


def save_backup(path, data):
    with tempfile.TemporaryDirectory(dir=PRIVATE, prefix=".xray-backup-") as directory:
        staged = Path(directory) / "client.json"
        staged.write_bytes(data)
        os.link(staged, path)


def change_chrome_interface(interface=None, rollback=False, codex_route=None):
    current = read_private(PROFILE)
    try:
        original = read_private(CHROME_INTERFACE_BACKUP)
    except FileNotFoundError:
        if rollback or codex_route is not None:
            raise ValueError("The profile backup before Chrome routing is absent.") from None
        original = current
    previous_interface = None
    codex_bound = False
    if current != original:
        profile = json.loads(current)
        active = next((entry for entry in profile["outbounds"]
                       if entry.get("tag") == CHROME_OUTBOUND), {})
        previous_interface = active.get("streamSettings", {}).get("sockopt", {}).get("interface")
        codex_bound = any("brain-hub-codex" in rule.get("inboundTag", [])
                          for rule in profile.get("routing", {}).get("rules", []))
        if not previous_interface or current != with_chrome_interface(original, previous_interface, codex_bound):
            raise ValueError("The live profile changed since the Chrome routing backup. Both files were retained.")
    if rollback:
        desired = original
    else:
        interface = interface or previous_interface
        if not interface or not interface.startswith("en"):
            raise ValueError("Select a physical macOS interface, such as en0.")
        socket.if_nametoindex(interface)
        codex_bound = codex_bound if codex_route is None else codex_route
        desired = with_chrome_interface(original, interface, codex_bound)
        if not CHROME_INTERFACE_BACKUP.exists():
            save_backup(CHROME_INTERFACE_BACKUP, original)
    ports = (STATUS_PORT, APP_PORTS["Chrome"])
    if codex_bound:
        ports += (APP_PORTS["Codex"],)
    if desired != current:
        set_profile(desired)
        try:
            restart()
            if not rollback:
                verify_ports(ports)
        except (OSError, ValueError, subprocess.CalledProcessError):
            set_profile(current)
            restart()
            raise
    elif not rollback:
        verify_ports(ports)
    if rollback:
        print("Restored the Xray profile before the Chrome interface binding.")
    else:
        apps = "Chrome, Codex and" if codex_bound else "Chrome and"
        print(f"{apps} the Brain Hub health check reach the exit through {interface}.")


def change(rollback):
    info = PRIVATE.lstat()
    if not stat.S_ISDIR(info.st_mode) or info.st_uid != os.getuid() or stat.S_IMODE(info.st_mode) != 0o700:
        raise ValueError("Expected the private Brain Hub directory with permissions 0700.")
    result = subprocess.run(("/bin/launchctl", "print", SERVICE), capture_output=True)
    if result.returncode:
        raise ValueError("Start the Brain Hub Xray launch agent before changing its profile.")
    current = read_private(PROFILE)
    try:
        original = read_private(BACKUP)
    except FileNotFoundError:
        if rollback:
            raise ValueError("The original profile backup is absent.") from None
        original = current
    expanded = with_listeners(original)
    if current not in (original, expanded):
        raise ValueError("The live profile changed since the backup. Both files were retained.")
    desired = original if rollback else expanded
    ports = (STATUS_PORT,) if rollback else (STATUS_PORT, *APP_PORTS.values())
    if desired != current:
        if not BACKUP.exists():
            save_backup(BACKUP, original)
        set_profile(desired)
        try:
            restart()
            verify_ports(ports)
        except (ValueError, subprocess.CalledProcessError):
            set_profile(current)
            restart()
            verify_ports((STATUS_PORT,) if current == original else (STATUS_PORT, *APP_PORTS.values()))
            raise
    else:
        verify_ports(ports)
    for port in ports:
        print(f"127.0.0.1:{port} -> {EXIT_IP}")


if __name__ == "__main__":
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--rollback", action="store_true", help="restore the saved single-listener profile")
    mode.add_argument("--chrome-interface", help="bind the Chrome and health exit outbound to this physical interface")
    mode.add_argument("--rollback-chrome-interface", action="store_true", help="restore Xray routing before binding Chrome")
    mode.add_argument("--enable-codex-route", action="store_true", help="route the Codex listener through the configured physical interface")
    mode.add_argument("--rollback-codex-route", action="store_true", help="restore the original outbound for the Codex listener only")
    options = parser.parse_args()
    try:
        if options.enable_codex_route or options.rollback_codex_route:
            change_chrome_interface(codex_route=options.enable_codex_route)
        elif options.chrome_interface is not None or options.rollback_chrome_interface:
            change_chrome_interface(options.chrome_interface, options.rollback_chrome_interface)
        else:
            change(options.rollback)
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        parser.exit(1, f"{error}\n")
