#!/usr/bin/env bash
set -euo pipefail

if [[ $EUID != 0 || $# != 1 ]]; then
    echo "Usage: sudo bash $0 <server public IPv4>" >&2
    exit 2
fi

public_ip=$1
python3 - "$public_ip" <<'PY'
import ipaddress
import sys

address = ipaddress.ip_address(sys.argv[1])
if address.version != 4 or not address.is_global:
    raise SystemExit("Expected a public IPv4 address")
PY

if ! command -v curl >/dev/null || ! command -v unzip >/dev/null; then
    apt-get update
    DEBIAN_FRONTEND=noninteractive apt-get -o DPkg::Lock::Timeout=120 install -y ca-certificates curl unzip
fi

version=v26.11.9
sha256=b651f7e1d9966ee2c1b1ee1bf8b52c72771824d3065dce96bbc8bcc19ed95f82
temporary=$(mktemp -d)
staging=
trap 'rm -rf "$temporary"; if [[ -n "$staging" ]]; then rm -rf "$staging"; fi' EXIT

curl --proto '=https' --tlsv1.2 -fLsS --retry 3 --max-time 120 \
    "https://github.com/XTLS/Xray-core/releases/download/$version/Xray-linux-64.zip" \
    -o "$temporary/xray.zip"
printf '%s  %s\n' "$sha256" "$temporary/xray.zip" | sha256sum --check
unzip -q "$temporary/xray.zip" xray geoip.dat -d "$temporary"

getent passwd xray >/dev/null || useradd --system --user-group --no-create-home --shell /usr/sbin/nologin xray
install -m 0755 "$temporary/xray" /usr/local/bin/xray
install -D -m 0644 "$temporary/geoip.dat" /usr/local/share/xray/geoip.dat

if [[ ! -e /etc/xray ]]; then
    staging=$(mktemp -d /etc/xray.new.XXXXXX)
    chown root:xray "$staging"
    chmod 0750 "$staging"
    umask 077
    python3 - "$staging" "$public_ip" <<'PY'
import json
from pathlib import Path
import subprocess
import sys
import uuid

directory = Path(sys.argv[1])
public_ip = sys.argv[2]
result = subprocess.check_output(["/usr/local/bin/xray", "x25519"], text=True)
keys = {name.strip(): value.strip()
        for line in result.splitlines()
        for name, _, value in [line.partition(":")]}
private_key = keys["PrivateKey"]
public_key = keys.get("Password (PublicKey)") or keys.get("Password") or keys.get("PublicKey")
if not public_key:
    raise SystemExit("Could not derive the Xray client public key")

server_name = "www.cloudflare.com"
client_id = str(uuid.uuid4())
short_id = uuid.uuid4().hex[:16]
flow = "xtls-rprx-vision"
log = {"access": "none", "loglevel": "warning"}

server = {
    "log": log,
    "inbounds": [{
        "listen": "0.0.0.0",
        "port": 443,
        "protocol": "vless",
        "settings": {"decryption": "none", "clients": [{"id": client_id, "flow": flow}]},
        "streamSettings": {
            "network": "raw", "security": "reality",
            "realitySettings": {
                "target": server_name + ":443", "serverNames": [server_name],
                "privateKey": private_key, "shortIds": [short_id],
            },
        },
    }],
    "outbounds": [{"tag": "direct", "protocol": "freedom"}, {"tag": "blocked", "protocol": "blackhole"}],
    "routing": {
        "domainStrategy": "IPIfNonMatch",
        "rules": [{
            "type": "field", "ip": ["geoip:private", "224.0.0.0/4", "ff00::/8"], "outboundTag": "blocked",
        }],
    },
}
client = {
    "log": log,
    "inbounds": [{"listen": "127.0.0.1", "port": 18082, "protocol": "http"}],
    "outbounds": [{
        "protocol": "vless",
        "settings": {"vnext": [{
            "address": public_ip, "port": 443,
            "users": [{"id": client_id, "encryption": "none", "flow": flow}],
        }]},
        "streamSettings": {
            "network": "raw", "security": "reality",
            "realitySettings": {
                "serverName": server_name, "fingerprint": "chrome",
                "password": public_key, "shortId": short_id,
            },
        },
    }],
}

for name, settings in (("config.json", server), ("client.json", client)):
    (directory / name).write_text(json.dumps(settings, indent=2) + "\n", encoding="utf-8")
PY
    chown root:xray "$staging/config.json"
    chmod 0640 "$staging/config.json"
    for config in config client; do
        /usr/local/bin/xray run -test -config "$staging/$config.json" >"$temporary/test.log" 2>&1 ||
            { echo "Xray rejected the $config configuration" >&2; exit 1; }
    done
    mv -T "$staging" /etc/xray
    staging=
fi

python3 - "$public_ip" <<'PY'
import json
from pathlib import Path
import sys

client = json.loads(Path("/etc/xray/client.json").read_text())
if client["outbounds"][0]["settings"]["vnext"][0]["address"] != sys.argv[1]:
    raise SystemExit("The existing Xray profile uses a different static IP")
PY

install -m 0644 /dev/stdin /etc/systemd/system/xray.service <<'UNIT'
[Unit]
Description=Xray VLESS proxy
After=network-online.target
Wants=network-online.target

[Service]
User=xray
ExecStart=/usr/local/bin/xray run -config /etc/xray/config.json
Restart=on-failure
RestartSec=5
NoNewPrivileges=true
CapabilityBoundingSet=CAP_NET_BIND_SERVICE
AmbientCapabilities=CAP_NET_BIND_SERVICE
PrivateTmp=true
ProtectHome=true
ProtectSystem=strict

[Install]
WantedBy=multi-user.target
UNIT

systemctl daemon-reload
systemctl enable --now xray.service
for _ in {1..10}; do
    listener=$(ss -H -ltn 'sport = :443')
    if [[ -n "$listener" ]]; then
        systemctl is-active xray.service
        printf '%s\n' "$listener"
        exit 0
    fi
    sleep 1
done
echo "Xray did not bind TCP port 443" >&2
exit 1
