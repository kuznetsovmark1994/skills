#!/usr/bin/env python3
"""Stage or activate the exit route monitor in the current Mac login."""

import argparse
import asyncio
import json
import os
from pathlib import Path
import plistlib
import re
import subprocess
import tempfile
import time

from proxy_failover import (
    EXIT, JUMP_HOST, PRIVATE, PROBE_CONFIG, SSH, STATE, SUPPORT, XRAY,
    application_profile, atomic_write, json_bytes, probe, probes_profile,
)


AGENTS = Path.home() / "Library/LaunchAgents"
DOMAIN = f"gui/{os.getuid()}"
PREFIX = "org.example.brainhub"
PROXY = f"{PREFIX}.xray"
RELAY = f"{PREFIX}.ssh-relay"
MONITOR = f"{PREFIX}.proxy-route"
PROFILE = PRIVATE / "xray-exit.json"
ROLLBACK = PRIVATE / "proxy-route-rollback.json"


def launch(*args, check=True):
    return subprocess.run(["/bin/launchctl", *args], check=check, capture_output=True, text=True)


def service(label):
    return launch("print", f"{DOMAIN}/{label}", check=False)


def bootstrap(label, path):
    launch("bootstrap", DOMAIN, str(path))
    if service(label).returncode:
        raise RuntimeError(f"Launch agent unavailable: {label}")


def install_agent(label, command, log):
    path = AGENTS / f"{label}.plist"
    values = {
        "Label": label, "ProgramArguments": command, "RunAtLoad": True, "KeepAlive": True,
        "LimitLoadToSessionType": "Aqua", "Umask": 0o077, "ThrottleInterval": 5,
        "StandardOutPath": str(PRIVATE / log), "StandardErrorPath": str(PRIVATE / log),
    }
    data = plistlib.dumps(values)
    if path.exists() and path.read_bytes() != data:
        raise ValueError(f"Existing launch agent retained: {path}")
    atomic_write(path, data)
    if service(label).returncode:
        bootstrap(label, path)


def validate(data):
    with tempfile.NamedTemporaryFile(dir=PRIVATE, suffix=".json") as config:
        config.write(data)
        config.flush()
        subprocess.run([XRAY, "run", "-test", "-config", config.name], check=True)


def stage(start_ssh):
    config = json_bytes(probes_profile(json.loads(PROFILE.read_bytes())))
    validate(config)
    atomic_write(PROBE_CONFIG, config)
    script = SUPPORT / "bin/proxy_failover.py"
    atomic_write(script, Path(__file__).with_name("proxy_failover.py").read_bytes())
    forward = f"{SSH[0]}:{SSH[1]}:{EXIT[0]}:{EXIT[1]}"
    install_agent(RELAY, [
        "/usr/bin/ssh", "-N", "-T", "-n", "-L", forward,
        "-o", "BatchMode=yes", "-o", "ExitOnForwardFailure=yes",
        "-o", "ConnectTimeout=10", "-o", "ServerAliveInterval=15",
        "-o", "ServerAliveCountMax=3", "-o", "TCPKeepAlive=yes", JUMP_HOST,
    ], "ssh-relay.log")
    if start_ssh and not STATE.exists():
        atomic_write(STATE, json_bytes({"mode": "ssh"}))
    install_agent(MONITOR, ["/usr/bin/python3", str(script)], "proxy-route.log")


def checked_route():
    state = json.loads(STATE.read_bytes())
    if time.time() - state.get("checked_at", 0) > 40 or not state.get(f"{state['mode']}_ok"):
        raise RuntimeError("The selected exit route has no fresh HTTPS confirmation")
    return state["mode"]


def restart_proxy(path):
    if service(PROXY).returncode == 0:
        launch("bootout", f"{DOMAIN}/{PROXY}")
        for _ in range(50):
            if service(PROXY).returncode:
                break
            time.sleep(0.1)
        else:
            raise RuntimeError("The previous Brain Hub launch agent is still unloading")
    bootstrap(PROXY, path)


def activate():
    mode = checked_route()
    current = service(PROXY)
    match = re.search(r"^\s*path = (.+\.plist)$", current.stdout, re.MULTILINE)
    if not match:
        raise RuntimeError("The Brain Hub proxy must already be running")
    old_agent = Path(match.group(1).strip())
    old_profile = PROFILE.read_bytes()
    updated = json_bytes(application_profile(json.loads(old_profile)))
    validate(updated)
    if old_agent == AGENTS / f"{PROXY}.plist" and json.loads(updated) == json.loads(old_profile):
        return
    with ROLLBACK.open("xb") as snapshot:
        snapshot.write(json_bytes({"agent": str(old_agent), "profile": json.loads(old_profile)}))
    try:
        atomic_write(PROFILE, updated)
        restart_proxy(AGENTS / f"{PROXY}.plist")
        for _ in range(3):
            if asyncio.run(probe(18083)) == EXIT[0]:
                print(f"Brain Hub is using the exit via {mode}")
                return
            time.sleep(2)
        raise RuntimeError("The application proxy did not pass its exit HTTPS check")
    except (OSError, RuntimeError, subprocess.SubprocessError):
        restore()
        raise


def restore():
    snapshot = json.loads(ROLLBACK.read_bytes())
    atomic_write(PROFILE, json_bytes(snapshot["profile"]))
    restart_proxy(Path(snapshot["agent"]))
    ROLLBACK.unlink()


def main():
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("stage", "activate", "restore"))
    parser.add_argument("--start-ssh", action="store_true")
    args = parser.parse_args()
    if args.action == "stage":
        stage(args.start_ssh)
    elif args.action == "activate":
        activate()
    else:
        restore()


if __name__ == "__main__":
    main()
