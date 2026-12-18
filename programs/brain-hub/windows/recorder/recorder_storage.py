"""Durable PCM journal -> compatible stereo WAV. No capture or network dependencies.

Every append is fsynced. Publishing retries retain the journal; a crash between
publish and cleanup is idempotent. No silence gate discards quiet speech.
"""
from __future__ import annotations

import hashlib
import json
import os
import struct
import zlib

import numpy as np
import uuid
import wave
from datetime import datetime, timedelta, timezone
from pathlib import Path


def atomic_json(path: Path, value: dict):
    temporary = path.with_suffix(path.suffix + ".tmp")
    with temporary.open("w", encoding="utf-8") as handle:
        json.dump(value, handle, ensure_ascii=False)
        handle.flush()
        os.fsync(handle.fileno())
    os.replace(temporary, path)


def digest(path):
    with Path(path).open("rb") as handle:
        return hashlib.file_digest(handle, "sha256").hexdigest()


class Journal:
    def __init__(self, folder, inbox, hostname, rate=16000):
        self.folder, self.inbox = Path(folder), Path(inbox)
        self.hostname, self.rate = hostname, rate
        self.folder.mkdir(parents=True, exist_ok=True)
        self.inbox.mkdir(parents=True, exist_ok=True)
        self.meta_path = None
        self.raw_path = None
        self.meta = None
        self.frames = 0

    def begin(self, started=None):
        started = started or datetime.now(timezone.utc)
        ident = uuid.uuid4().hex
        self.raw_path = self.folder / (ident + ".pcm")
        self.meta_path = self.folder / (ident + ".json")
        self.meta = {"version": 1, "started": started.isoformat(),
                     "hostname": self.hostname, "rate": self.rate}
        atomic_json(self.meta_path, self.meta)
        self.frames = 0

    def append(self, pcm: bytes):
        if len(pcm) % 4:
            raise ValueError("PCM must contain complete stereo int16 frames")
        if not pcm:
            return
        if self.meta is None:
            self.begin()
        # Retry cannot duplicate a partial append: truncate only this failed transaction.
        with self.raw_path.open("a+b") as handle:
            offset = handle.tell()
            try:
                count = handle.write(pcm)
                if count != len(pcm):
                    raise OSError("Short PCM journal write")
                handle.flush()
                os.fsync(handle.fileno())
            except BaseException:
                handle.seek(offset)
                handle.truncate()
                raise
        self.frames += len(pcm) // 4

    @classmethod
    def load(cls, meta_path, inbox):
        meta_path = Path(meta_path)
        meta = json.loads(meta_path.read_text(encoding="utf-8"))
        if meta.get("version") not in (1, 2) or meta.get("rate") != 16000:
            raise ValueError("Unsupported journal format")
        result = cls(meta_path.parent, inbox, meta["hostname"], meta["rate"])
        result.meta, result.meta_path = meta, meta_path
        result.raw_path = meta_path.with_suffix(".pcm")
        result.frames = result.raw_path.stat().st_size // 4 if result.raw_path.exists() else 0
        return result

    def publish(self):
        if self.meta is None:
            return None
        if not self.frames:
            # Empty journal has no captured samples; no recording is discarded.
            self._cleanup()
            return None
        if "destination" not in self.meta:
            end = datetime.fromisoformat(self.meta["started"])  # server filename contract: chunk START
            # Preserve the established filename format and never overwrite existing audio.
            while True:
                name = "win_%s_%s_st.wav" % (self.hostname, end.astimezone(timezone.utc).strftime("%Y%m%dT%H%M%SZ"))
                if not (self.inbox / name).exists():
                    break
                end += timedelta(seconds=1)
            self.meta["destination"] = name
            atomic_json(self.meta_path, self.meta)
        name = self.meta["destination"]
        if Path(name).name != name:
            raise ValueError("Invalid journal destination")
        destination = self.inbox / name
        temporary = self.inbox / (".tmp_" + self.raw_path.stem + ".wav")
        with temporary.open("wb") as handle:
            with wave.open(handle, "wb") as output:
                output.setnchannels(2)
                output.setsampwidth(2)
                output.setframerate(self.rate)
                for block in self.pcm_blocks():
                    output.writeframesraw(block)
            handle.flush()
            os.fsync(handle.fileno())
        if destination.exists():
            if digest(destination) != digest(temporary):
                raise FileExistsError("Different recording at journal destination; retained for recovery")
            temporary.unlink()
        else:
            # Windows rename refuses overwrite; the raw journal survives a failed rename.
            os.rename(temporary, destination)
        self._cleanup()
        return destination

    def pcm_blocks(self):
        with self.raw_path.open("rb") as source:
            remaining = self.frames * 4
            while remaining:
                block = source.read(min(1024 * 1024, remaining))
                if not block:
                    raise OSError("Truncated PCM journal")
                yield block
                remaining -= len(block)

    def _cleanup(self):
        # Once committed, leave metadata until raw removal succeeds (retry is safe).
        if self.raw_path and self.raw_path.exists():
            self.raw_path.unlink()
        if self.meta_path and self.meta_path.exists():
            self.meta_path.unlink()
        self.meta = self.meta_path = self.raw_path = None
        self.frames = 0


class CaptureJournal(Journal):
    """Checkpoint both channel streams independently, without per-tick zero padding.

    Different WASAPI packet sizes/clocks must not stretch the recording each second.
    Packet lengths + CRC allow recovery of all complete checkpoints after a crash.
    """
    HEADER = struct.Struct("<4sIII")

    def __init__(self, *args, **kwargs):
        super().__init__(*args, **kwargs)
        self.left_frames = self.right_frames = 0

    def begin(self, started=None):
        super().begin(started)
        self.meta["version"] = 2
        atomic_json(self.meta_path, self.meta)
        self.left_frames = self.right_frames = 0

    def append_channels(self, left, right):
        if len(left) % 2 or len(right) % 2:
            raise ValueError("Incomplete mono int16 sample")
        if not left and not right:
            return
        if self.meta is None:
            self.begin()
        payload = left + right
        packet = self.HEADER.pack(b"DBP2", len(left), len(right), zlib.crc32(payload)) + payload
        with self.raw_path.open("a+b") as handle:
            offset = handle.tell()
            try:
                if handle.write(packet) != len(packet):
                    raise OSError("Short capture checkpoint write")
                handle.flush()
                os.fsync(handle.fileno())
            except BaseException:
                handle.seek(offset)
                handle.truncate()
                raise
        self.left_frames += len(left) // 2
        self.right_frames += len(right) // 2
        self.frames = max(self.left_frames, self.right_frames)

    def channels(self):
        left, right = bytearray(), bytearray()
        if not self.raw_path.exists():
            return left, right
        with self.raw_path.open("rb") as source:
            while True:
                header = source.read(self.HEADER.size)
                if len(header) < self.HEADER.size:
                    break  # incomplete uncommitted checkpoint after power loss
                magic, nl, nr, crc = self.HEADER.unpack(header)
                if magic != b"DBP2" or nl % 2 or nr % 2 or nl + nr > 128 * 1024 * 1024:
                    raise ValueError("Corrupt capture journal header; source retained")
                payload = source.read(nl + nr)
                if len(payload) < nl + nr:
                    break
                if zlib.crc32(payload) != crc:
                    raise ValueError("Capture journal checksum mismatch; source retained")
                left.extend(payload[:nl])
                right.extend(payload[nl:])
        return left, right

    @classmethod
    def load(cls, meta_path, inbox):
        result = super().load(meta_path, inbox)
        left, right = result.channels()
        result.left_frames, result.right_frames = len(left) // 2, len(right) // 2
        result.frames = max(result.left_frames, result.right_frames)
        return result

    def pcm_blocks(self):
        left, right = self.channels()
        a, b = np.frombuffer(left, dtype="<i2"), np.frombuffer(right, dtype="<i2")
        # Padding happens once at the end of a capture interval, never every poll.
        for start in range(0, max(len(a), len(b)), 16000):
            x, y = a[start:start + 16000], b[start:start + 16000]
            output = np.zeros((max(len(x), len(y)), 2), dtype="<i2")
            output[:len(x), 0] = x
            output[:len(y), 1] = y
            yield output.tobytes()


def recover(folder, inbox, exclude=None):
    folder = Path(folder)
    successes, failures = [], []
    for path in sorted(folder.glob("*.json")):
        if exclude is not None and path == exclude:
            continue
        try:
            version = json.loads(path.read_text(encoding="utf-8"))["version"]
            item = (CaptureJournal if version == 2 else Journal).load(path, inbox).publish()
            if item:
                successes.append(str(item))
        except Exception as error:
            failures.append((str(path), str(error)))
    return successes, failures
