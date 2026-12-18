"""Ship finished recordings from the local inbox to wherever you want.

The recorder only ever writes complete WAV files into the inbox (atomic rename), so anything
that is not a hidden temp file is safe to send. Three delivery options, pick one:

  1. Syncthing: point a Syncthing folder at the inbox and skip this script entirely.
  2. HTTP:      UPLOAD_URL=https://your-server/ingest  (multipart POST, field "file").
  3. Folder:    UPLOAD_DIR=\\\\nas\\share\\audio or a mounted cloud-drive folder.

Sent files move to inbox/sent/ (kept locally; delete with your own retention policy).
Runs forever with a short sleep; start it next to the recorder (Task Scheduler / launchd).

    python uploader.py --inbox C:\\brain-hub\\inbox
    UPLOAD_URL=... UPLOAD_TOKEN=... python uploader.py --inbox ~/Library/Application\\ Support/BrainHub/inbox
"""

from __future__ import annotations

import argparse
import os
import shutil
import time
import urllib.request
import uuid
from pathlib import Path


def post_file(url: str, token: str | None, path: Path) -> None:
    boundary = uuid.uuid4().hex
    head = (
        f"--{boundary}\r\nContent-Disposition: form-data; name=\"file\"; filename=\"{path.name}\"\r\n"
        "Content-Type: audio/wav\r\n\r\n"
    ).encode()
    tail = f"\r\n--{boundary}--\r\n".encode()
    body = head + path.read_bytes() + tail
    request = urllib.request.Request(url, data=body, method="POST")
    request.add_header("Content-Type", f"multipart/form-data; boundary={boundary}")
    if token:
        request.add_header("Authorization", f"Bearer {token}")
    # Goes direct: recordings should not depend on the proxy being up. Set HTTPS_PROXY if you want otherwise.
    with urllib.request.urlopen(request, timeout=120) as response:
        if response.status >= 300:
            raise RuntimeError(f"HTTP {response.status}")


def deliver(path: Path) -> None:
    url, folder = os.environ.get("UPLOAD_URL"), os.environ.get("UPLOAD_DIR")
    if url:
        post_file(url, os.environ.get("UPLOAD_TOKEN"), path)
    elif folder:
        target = Path(folder)
        target.mkdir(parents=True, exist_ok=True)
        temporary = target / (".part_" + path.name)
        shutil.copy2(path, temporary)
        temporary.replace(target / path.name)
    else:
        raise SystemExit("Set UPLOAD_URL or UPLOAD_DIR (or use Syncthing instead of this script).")


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--inbox", required=True, type=Path)
    parser.add_argument("--interval", type=int, default=30)
    args = parser.parse_args()
    sent = args.inbox / "sent"
    sent.mkdir(parents=True, exist_ok=True)
    while True:
        for path in sorted(args.inbox.glob("*.wav")):
            if path.name.startswith("."):
                continue
            try:
                deliver(path)
                path.replace(sent / path.name)
            except Exception as error:  # keep the file, retry next round
                print(f"{path.name}: {error}", flush=True)
                break
        time.sleep(args.interval)


if __name__ == "__main__":
    main()
