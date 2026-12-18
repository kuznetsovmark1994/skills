#!/usr/bin/env python3
"""Prepare the pinned native library and a private, ignored build-time profile."""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import tempfile
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent
CORE_URL = "https://github.com/2dust/AndroidLibXrayLite/releases/download/v26.10.31/libv2ray.aar"
CORE_SHA256 = "2efdf731b1ed624eb1cb0d5a4d0aa95c0672e89f9702226d1ba2dc90308630b6"


def prepare(profile: Path, sdk: Path) -> None:
    raw = json.loads(profile.read_text(encoding="utf-8"))
    candidates = [p for p in raw.get("outbounds", []) if p.get("protocol") == "vless"]
    if not candidates or candidates[0].get("streamSettings", {}).get("security") not in {
        "reality", "tls"
    }:
        raise ValueError("Нужен клиентский VLESS-профиль с шифрованным транспортом")
    if candidates[0].get("streamSettings", {}).get("network", "raw") not in {"raw", "tcp"}:
        raise ValueError("Для этой сборки нужен RAW/TCP-транспорт сервера")
    if not (sdk / "platforms/android-36/android.jar").is_file():
        raise ValueError("Нужна установленная платформа Android SDK 36")

    libs = ROOT / "app/libs"
    libs.mkdir(parents=True, exist_ok=True)
    target = libs / "libv2ray.aar"
    if not target.exists():
        temporary = None
        try:
            with tempfile.NamedTemporaryFile(dir=libs, delete=False) as output:
                temporary = Path(output.name)
                with urllib.request.urlopen(CORE_URL, timeout=60) as response:
                    while chunk := response.read(1024 * 1024):
                        output.write(chunk)
            if hashlib.sha256(temporary.read_bytes()).hexdigest() != CORE_SHA256:
                raise ValueError("Контрольная сумма сетевой библиотеки не совпала")
            temporary.replace(target)
        finally:
            if temporary is not None and temporary.exists():
                temporary.unlink()
    if hashlib.sha256(target.read_bytes()).hexdigest() != CORE_SHA256:
        raise ValueError("Контрольная сумма локальной сетевой библиотеки не совпала")

    assets = ROOT / "app/src/private/assets"
    assets.mkdir(mode=0o700, parents=True, exist_ok=True)
    private = assets / "client.json"
    descriptor = os.open(private, os.O_CREAT | os.O_WRONLY | os.O_TRUNC, 0o600)
    with os.fdopen(descriptor, "w", encoding="utf-8") as output:
        json.dump({"outbounds": [candidates[0]]}, output, ensure_ascii=False)
    os.chmod(private, 0o600)
    (ROOT / "local.properties").write_text(f"sdk.dir={sdk.resolve()}\n", encoding="utf-8")
    print("Библиотека проверена, личный профиль подготовлен. Данные доступа скрыты.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--profile", type=Path, required=True)
    parser.add_argument("--sdk", type=Path, default=Path.home() / ".local/android")
    args = parser.parse_args()
    prepare(args.profile, args.sdk)
