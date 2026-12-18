#!/usr/bin/env python3
"""Fetch client-only profiles from your Xray server over verified SSH."""

import argparse
import json
import os
import re
import stat
import subprocess
import tempfile
from pathlib import Path


import os
SERVER = os.environ.get("XRAY_SERVER", "203.0.113.10")  # public IPv4 of your Xray server
JUMP = os.environ.get("XRAY_SSH_JUMP", "")  # optional ssh jump-host alias
SSH = (
    "ssh", "-o", "BatchMode=yes", "-o", "StrictHostKeyChecking=yes",
    "-o", "ConnectTimeout=10",
) + (("-J", JUMP) if JUMP else ())


def read_remote(ssh_options: list[str], *command: str) -> bytes:
    result = subprocess.run(
        (*SSH, *ssh_options, f"admin@{SERVER}", *command),
        capture_output=True, check=True, timeout=25,
    )
    return result.stdout


def xray_profile(raw: bytes, port: int) -> bytes:
    config = json.loads(raw)
    try:
        inbound, = config["inbounds"]
        outbound, = config["outbounds"]
        peer, = outbound["settings"]["vnext"]
        user, = peer["users"]
        stream = outbound["streamSettings"]
        reality = stream["realitySettings"]
        valid = (
            inbound["listen"] == "127.0.0.1" and inbound["protocol"] == "http"
            and outbound["protocol"] == "vless"
            and peer["address"] == SERVER and peer["port"] == 443
            and user["id"] and user["flow"] == "xtls-rprx-vision"
            and stream["security"] == "reality" and reality["publicKey"]
            and "privateKey" not in reality
        )
    except (KeyError, TypeError, ValueError):
        raise ValueError("Unexpected Xray client profile structure.") from None
    if not valid:
        raise ValueError("Unexpected Xray client profile or server address.")
    inbound["port"] = port
    return (json.dumps(config, indent=2) + "\n").encode()


def telegram_profile(raw: bytes) -> bytes:
    match = re.fullmatch(rb'secret = "(ee[0-9a-f]{32,})"\s*', raw)
    if not match:
        raise ValueError("Unexpected Telegram client key format.")
    key = match[1].decode("ascii")
    return (
        f"Тип: MTPROTO\nХост: {SERVER}\nПорт: 8443\nКлюч: {key}\n"
        f"tg://proxy?server={SERVER}&port=8443&secret={key}\n"
    ).encode()


def save_private(path: Path, data: bytes) -> None:
    fd, name = tempfile.mkstemp(dir=path.parent, prefix=".profile-")
    temporary = Path(name)
    try:
        with os.fdopen(fd, "wb") as stream:
            stream.write(data)
        try:
            os.link(temporary, path)
        except FileExistsError:
            info = path.lstat()
            if (
                not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid()
                or stat.S_IMODE(info.st_mode) & 0o077 or path.read_bytes() != data
            ):
                raise ValueError(f"Existing file retained: {path}") from None
    finally:
        temporary.unlink()


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, default=18080)
    parser.add_argument("--telegram", action="store_true", help="also export Telegram settings")
    parser.add_argument("--known-hosts", type=Path, help="file with the verified server ED25519 host key")
    parser.add_argument("--identity", type=Path, help="existing SSH identity for the server")
    parser.add_argument(
        "--directory", type=Path,
        default=Path.home() / "Library" / "Application Support" / "Brain Hub" / "Private",
    )
    args = parser.parse_args()
    if os.name != "posix":
        parser.error("Run on macOS or another POSIX host.")
    if not 1024 <= args.port <= 65535:
        parser.error("Choose a local port between 1024 and 65535.")
    ssh_options = []
    if args.known_hosts:
        ssh_options.extend((
            "-o", "HostKeyAlgorithms=ssh-ed25519",
            "-o", f"UserKnownHostsFile={args.known_hosts.expanduser()}",
            "-o", "GlobalKnownHostsFile=/dev/null",
        ))
    if args.identity:
        ssh_options.extend(("-o", "IdentitiesOnly=yes", "-i", str(args.identity.expanduser())))
    os.umask(0o077)
    directory = args.directory.expanduser()
    directory.mkdir(mode=0o700, parents=True, exist_ok=True)
    info = directory.lstat()
    if not stat.S_ISDIR(info.st_mode) or info.st_uid != os.getuid() or info.st_mode & 0o077:
        parser.error("The destination must be a private directory owned by the current user.")
    try:
        config = xray_profile(
            read_remote(ssh_options, "sudo", "-n", "cat", "/etc/xray/client.json"), args.port,
        )
        telegram = None
        if args.telegram:
            telegram = telegram_profile(
                read_remote(ssh_options, "sudo", "-n", "sed", "-n", "1p", "/etc/mtg/config.toml"),
            )
        save_private(directory / "xray-exit.json", config)
        print(directory / "xray-exit.json")
        if telegram is not None:
            save_private(directory / "telegram.txt", telegram)
            print(directory / "telegram.txt")
    except subprocess.SubprocessError:
        parser.exit(1, "SSH failed. Verify the jump host (if any), server host key and client access.\n")
    except json.JSONDecodeError:
        parser.exit(1, "The server returned an invalid client configuration.\n")
    except (OSError, ValueError) as error:
        parser.exit(1, f"{error}\n")


if __name__ == "__main__":
    main()
