#!/usr/bin/env python3
"""Install or roll back the user launch agents for Brain Hub and Xray."""

import argparse
import filecmp
import os
import plistlib
import shutil
import stat
import subprocess
import tempfile
from pathlib import Path


HOME_DIR = Path.home()
SUPPORT = HOME_DIR / "Library" / "Application Support" / "Brain Hub"
PRIVATE = SUPPORT / "Private"
AGENTS = HOME_DIR / "Library" / "LaunchAgents"
MENU = HOME_DIR / "Applications" / "Brain Hub.app"
XRAY = SUPPORT / "bin" / "xray"
AUDIT = SUPPORT / "bin" / "network-audit.py"
DOMAIN = f"gui/{os.getuid()}"
LABELS = {"proxy": "org.example.brainhub.xray", "menu": "org.example.brainhub",
          "audit": "org.example.brainhub.network-audit"}


def launchctl(*args, check=True):
    return subprocess.run(("/bin/launchctl", *map(str, args)), check=check)


def ensure_directory(path):
    path.mkdir(mode=0o700, parents=True, exist_ok=True)
    metadata = path.lstat()
    if not stat.S_ISDIR(metadata.st_mode) or metadata.st_uid != os.getuid():
        raise ValueError(f"Expected a directory owned by the current user: {path}")


def put_new_file(path, contents, mode=0o600):
    with tempfile.TemporaryDirectory(dir=path.parent, prefix=".brain-hub-") as directory:
        staged = Path(directory) / path.name
        staged.write_bytes(contents)
        staged.chmod(mode)
        os.link(staged, path)


def proxy_config():
    profile = PRIVATE / "xray-exit.json"
    for path, mode in ((PRIVATE, 0o700), (profile, 0o600)):
        metadata = path.lstat()
        if metadata.st_uid != os.getuid() or stat.S_IMODE(metadata.st_mode) != mode or path.is_symlink():
            raise ValueError(f"Expected a private, user-owned path: {path}")
    if not profile.is_file():
        raise ValueError(f"Expected a regular file: {profile}")
    return profile


def definition(component):
    label = LABELS[component]
    values = {"Label": label, "RunAtLoad": True, "LimitLoadToSessionType": "Aqua"}
    if component == "proxy":
        values.update({
            "ProgramArguments": [str(XRAY), "run", "-config", str(PRIVATE / "xray-exit.json")],
            "KeepAlive": True,
            "ThrottleInterval": 10,
            "Umask": 0o077,
            "StandardOutPath": str(PRIVATE / "xray.log"),
            "StandardErrorPath": str(PRIVATE / "xray.log"),
        })
    elif component == "audit":
        values.update({"ProgramArguments": ["/usr/bin/python3", str(AUDIT)],
                       "KeepAlive": True, "ThrottleInterval": 10, "Umask": 0o077})
    else:
        values["ProgramArguments"] = [str(MENU / "Contents" / "MacOS" / "Brain Hub")]
    return AGENTS / f"{label}.plist", plistlib.dumps(values)


def installed(path, contents):
    if not os.path.lexists(path):
        return False
    info = path.lstat()
    if not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid() or path.read_bytes() != contents:
        raise ValueError(f"Existing launch agent retained: {path}")
    return True


def register(component, agent, contents):
    service = f"{DOMAIN}/{LABELS[component]}"
    put_new_file(agent, contents)
    try:
        launchctl("enable", service)
        launchctl("bootstrap", DOMAIN, agent)
    except (OSError, subprocess.CalledProcessError):
        launchctl("bootout", service, check=False)
        agent.unlink()
        raise
    print(agent)


def install(component, source):
    ensure_directory(AGENTS)
    agent, contents = definition(component)
    if installed(agent, contents):
        raise ValueError(f"Already installed: {agent}")
    target = {"proxy": XRAY, "audit": AUDIT, "menu": MENU}[component]
    ensure_directory(target.parent)
    if os.path.lexists(target):
        raise ValueError(f"Existing installation retained: {target}")
    if component == "proxy":
        profile = proxy_config()
        subprocess.run((source, "run", "-test", "-config", profile), check=True)
        put_new_file(target, source.read_bytes(), 0o700)
    elif component == "audit":
        data = source.read_bytes()
        compile(data, str(source), "exec")
        put_new_file(target, data, 0o700)
    else:
        subprocess.run(("/usr/bin/codesign", "--verify", "--strict", source), check=True)
        with tempfile.TemporaryDirectory(dir=target.parent, prefix=".brain-hub-") as directory:
            staged = Path(directory) / target.name
            shutil.copytree(source, staged, symlinks=True)
            staged.rename(target)
    try:
        register(component, agent, contents)
    except (OSError, subprocess.CalledProcessError):
        if component in ("proxy", "audit") and filecmp.cmp(target, source, shallow=False):
            target.unlink()
        elif component == "menu":
            shutil.rmtree(target)
        raise


def restore(component):
    agent, contents = definition(component)
    if installed(agent, contents):
        raise ValueError(f"Launch agent is already present: {agent}")
    if component == "proxy":
        subprocess.run((XRAY, "run", "-test", "-config", proxy_config()), check=True)
    elif component == "audit":
        if not AUDIT.is_file() or AUDIT.is_symlink() or AUDIT.stat().st_uid != os.getuid():
            raise ValueError("The installed audit program must be owned by the current user.")
    else:
        subprocess.run(("/usr/bin/codesign", "--verify", "--strict", MENU), check=True)
    register(component, agent, contents)


def rollback(component):
    agent, contents = definition(component)
    if not installed(agent, contents):
        print(f"Launch agent already absent: {agent}")
        return
    service = f"{DOMAIN}/{LABELS[component]}"
    launchctl("disable", service)
    stopped = launchctl("bootout", service, check=False)
    if stopped.returncode:
        probe = subprocess.run(("/bin/launchctl", "print", service), capture_output=True)
        if probe.returncode == 0:
            raise ValueError(f"Launch agent is still loaded: {service}")
    agent.unlink()
    # Keep the app, credentials, and local data for review or reuse.
    print(f"Removed autostart and stopped: {service}")


def main():
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    subcommands = parser.add_subparsers(dest="action", required=True)
    install_command = subcommands.add_parser("install")
    install_command.add_argument("component", choices=LABELS)
    install_command.add_argument("source", type=Path)
    rollback_command = subcommands.add_parser("rollback")
    rollback_command.add_argument("component", choices=LABELS)
    restore_command = subcommands.add_parser("restore")
    restore_command.add_argument("component", choices=LABELS)
    args = parser.parse_args()
    try:
        if args.action == "install":
            install(args.component, args.source.resolve(strict=True))
        elif args.action == "rollback":
            rollback(args.component)
        else:
            restore(args.component)
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        parser.exit(1, f"{error}\n")


if __name__ == "__main__":
    main()
