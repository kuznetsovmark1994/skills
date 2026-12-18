r"""Brain Hub Windows capture: live endpoint recovery + durable stereo journal.

One native Hub owns the pythonw recorder (no shell watchdogs). COM reads current
Windows endpoint IDs, not PortAudio's frozen device catalogue. On endpoint change,
suspend/resume or stalled callbacks, all old streams are closed and PortAudio is
reinitialised on its owner thread. Render keep-alive is rebuilt together with capture.
Captured samples are drained before and after each reset; never trimmed to 120s.

PCM is checkpointed and fsynced every second in C:\brain-hub\spool. Complete WAVs
retain the existing 16 kHz L=mic/R=system format and go to Syncthing inbox atomically.
Incomplete journals are recovered on startup. Quiet speech is no longer discarded
by a local volume gate. A final partial chunk is flushed on normal stop.
"""

from __future__ import annotations

import json
import logging
import os
import queue
import signal
import sys
import threading
import time
import shutil
from datetime import datetime, timezone
from logging.handlers import RotatingFileHandler
from pathlib import Path

import numpy as np
import pyaudiowpatch as pyaudio
import soxr

# Чистые функции/пороги вынесены в audio_utils (numpy-only, тестируемо без pyaudio).
# sys.path нужен, чтобы импорт работал при прямом запуске pythonw recorder.py.
sys.path.insert(0, str(Path(__file__).parent))
from recorder_storage import CaptureJournal as Journal, recover
from windows_endpoints import DefaultEndpoints

from audio_utils import (  # noqa: E402
    TARGET_RATE,
    _fit,
    _interleave_stereo_i16,
)

# Runtime paths can move without changing capture code or global environment.
RUNTIME_ROOT = (
    Path(__file__).resolve().parents[1] if Path(__file__).parent.name.lower() == "recorder"
    else Path(r"C:\brain-hub")
)
CONFIG_PATH = Path(os.environ.get("RECORDER_CONFIG", RUNTIME_ROOT / "recorder.json"))
SETTINGS = json.loads(CONFIG_PATH.read_text(encoding="utf-8-sig")) if CONFIG_PATH.exists() else {}
INBOX = Path(os.environ.get("INBOX", SETTINGS.get("inbox", RUNTIME_ROOT / "inbox")))
SPOOL = Path(os.environ.get("RECORDER_SPOOL", SETTINGS.get("spool", RUNTIME_ROOT / "spool")))
LOG_DIR = Path(os.environ.get("RECORDER_LOG_DIR", RUNTIME_ROOT / "logs"))
CHUNK_SECONDS = int(os.environ.get("CHUNK_SECONDS", "120"))
HOSTNAME = os.environ.get("COMPUTERNAME", "win").replace(" ", "-")
SYSTEM_AUDIO = os.environ.get("SYSTEM_AUDIO", "auto")
OPEN_TIMEOUT = 6.0
INIT_TIMEOUT = 15.0
STOP_FLAG = Path(os.environ.get("RECORDER_STOP_FLAG", RUNTIME_ROOT / "stop.flag"))
STATUS_PATH = LOG_DIR / "status.json"

# --- Логирование (UTF-8, ротация) ------------------------------------------
LOG_DIR.mkdir(parents=True, exist_ok=True)
_handler = RotatingFileHandler(
    LOG_DIR / "recorder.log", maxBytes=5_000_000, backupCount=3, encoding="utf-8"
)
_handler.setFormatter(logging.Formatter("%(asctime)s %(levelname)s %(message)s"))
log = logging.getLogger("recorder")
log.setLevel(logging.INFO)
log.addHandler(_handler)

_stop = threading.Event()


class Source:
    """Один источник (микрофон или системный loopback) в callback-режиме.

    Копит пришедшие int16-кадры в память; drain() отдаёт mono float32 в TARGET_RATE.
    Ничего не блокирует: если устройство молчит/тормозит — просто меньше данных.

    ВАЖНО: конструктор (pa.open) выполняется ТОЛЬКО внутри потока AudioWorker.
    drain() же не делает НИ ОДНОГО PyAudio-вызова (читает буфер под lock) — его
    безопасно звать из main-потока напрямую, даже если worker завис.
    """

    def __init__(self, pa: pyaudio.PyAudio, dev: dict):
        self.rate = int(dev["defaultSampleRate"])
        self.ch = min(2, int(dev["maxInputChannels"])) or 1
        self.name = dev["name"]
        self.last_callback = time.monotonic()
        self.callback_count = 0
        self.callback_errors = 0
        self._closed = False
        self._resample_finished = False
        self._resampler = soxr.ResampleStream(self.rate, TARGET_RATE, 1, dtype="float32") if self.rate != TARGET_RATE else None
        self._frames: list[np.ndarray] = []
        self._lock = threading.Lock()
        self._stream = pa.open(
            format=pyaudio.paInt16,
            channels=self.ch,
            rate=self.rate,
            input=True,
            input_device_index=dev["index"],
            frames_per_buffer=2048,
            stream_callback=self._cb,
        )

    def _cb(self, in_data, frame_count, time_info, status):  # noqa: ANN001
        self.last_callback = time.monotonic()
        self.callback_count += 1
        if status:
            self.callback_errors += 1
        a = np.frombuffer(in_data, dtype=np.int16).astype(np.float32) / 32768.0
        if self.ch > 1:
            a = a.reshape(-1, self.ch).mean(axis=1)
        with self._lock:
            self._frames.append(a)
        return (None, pyaudio.paContinue)

    def drain(self) -> np.ndarray:
        with self._lock:
            frames, self._frames = self._frames, []
        mono = np.concatenate(frames) if frames else np.zeros(0, dtype=np.float32)
        if self._resampler is not None:
            if self._resample_finished:
                return np.zeros(0, dtype=np.float32)
            mono = self._resampler.resample_chunk(mono, last=self._closed)
            self._resample_finished = self._closed
        return mono.astype(np.float32)

    def close(self) -> None:
        # Вызывается ТОЛЬКО внутри потока AudioWorker (команда close).
        try:
            self._stream.stop_stream()
        except Exception as error:  # stopped/invalid endpoint still MUST be released
            log.warning("stop_stream %s: %s", self.name, error)
        finally:
            try:
                self._stream.close()
            except Exception as error:
                log.warning("close_stream %s: %s", self.name, error)
            self._closed = True


class KeepAlive:
    """Keep-alive render (трюк OBS): output-стрим в базовый output-эндпоинт с тишиной.

    BT-эндпоинт в простое «голодает» — loopback отдаёт нули/мало кадров, пока в
    эндпоинт ничего не рендерится. Постоянно рендерим чистые нули → эндпоинт
    остаётся «тёплым» и loopback стабильно отдаёт кадры. Открывается на ТОТ ЖЕ
    базовый output-девайс (index базового вывода, не loopback-двойника).

    ВАЖНО: конструктор (pa.open) и close() выполняются ТОЛЬКО внутри потока
    AudioWorker. Колбек живёт в PortAudio callback-треде и PyAudio не трогает.
    """

    def __init__(self, pa: pyaudio.PyAudio, dev: dict):
        self.rate = int(dev["defaultSampleRate"])
        self.ch = min(2, int(dev["maxOutputChannels"])) or 1
        self.name = dev["name"]
        self.last_callback = time.monotonic()
        self.callback_count = 0
        self._silence = b"\x00" * (2048 * self.ch * 2)  # paInt16 = 2 байта/сэмпл
        self._stream = pa.open(
            format=pyaudio.paInt16,
            channels=self.ch,
            rate=self.rate,
            output=True,
            output_device_index=dev["index"],
            frames_per_buffer=2048,
            stream_callback=self._cb,
        )

    def _cb(self, in_data, frame_count, time_info, status):  # noqa: ANN001
        self.last_callback = time.monotonic()
        self.callback_count += 1
        # Отдаём ровно frame_count кадров тишины (буфер под запрошенный размер).
        need = frame_count * self.ch * 2
        buf = self._silence if need == len(self._silence) else b"\x00" * need
        return (buf, pyaudio.paContinue)

    def close(self) -> None:
        # Вызывается ТОЛЬКО внутри потока AudioWorker (команда close).
        try:
            self._stream.stop_stream()
        except Exception as error:  # stopped/invalid endpoint still MUST be released
            log.warning("stop_stream %s: %s", self.name, error)
        finally:
            try:
                self._stream.close()
            except Exception as error:
                log.warning("close_stream %s: %s", self.name, error)
            self._closed = True


def _find_devices(pa: pyaudio.PyAudio) -> tuple[dict | None, dict | None, dict | None]:
    """(loopback вывода | None, базовый output вывода | None, микрофон | None).

    loopback — с чего пишем системный звук; base_out — тот же эндпоинт, но обычное
    render-устройство (для keep-alive); mic — дефолтный вход WASAPI. Выбор вывода —
    по SYSTEM_AUDIO (auto = текущий дефолт, подстрока = по имени, off = без loopback).

    Перечисление устройств — РУЧНЫМ перебором get_device_info_by_index; генератор
    get_loopback_device_info_generator() ЗАПРЕЩЁН (ломает WASAPI-состояние процесса
    → -9999 на всех последующих open). loopback-двойник ищем по флагу isLoopbackDevice.

    Вызывается ТОЛЬКО внутри потока AudioWorker.
    """
    wasapi = pa.get_host_api_info_by_type(pyaudio.paWASAPI)
    mic = None
    if wasapi["defaultInputDevice"] >= 0:
        mic = pa.get_device_info_by_index(wasapi["defaultInputDevice"])

    loopback = None
    base_out = None
    if SYSTEM_AUDIO != "off":
        want = None
        if SYSTEM_AUDIO == "auto" and wasapi["defaultOutputDevice"] >= 0:
            base_out = pa.get_device_info_by_index(wasapi["defaultOutputDevice"])
            want = base_out["name"]
        elif SYSTEM_AUDIO != "auto":
            want = SYSTEM_AUDIO
        if want:
            # Ручной перебор: первый loopback-двойник (isLoopbackDevice), чьё имя
            # содержит нужную подстроку. Без генератора — он отравляет WASAPI.
            for i in range(pa.get_device_count()):
                d = pa.get_device_info_by_index(i)
                if d.get("isLoopbackDevice") and want.lower() in d["name"].lower():
                    loopback = d
                    break
        # base_out для keep-alive: если auto — уже взяли дефолт; для подстроки ищем
        # обычное (не loopback) output-устройство с тем же именем-подстрокой.
        if loopback is not None and base_out is None and want:
            for i in range(pa.get_device_count()):
                d = pa.get_device_info_by_index(i)
                if (
                    d.get("maxOutputChannels", 0) > 0
                    and not d.get("isLoopbackDevice")
                    and "loopback" not in d["name"].lower()
                    and want.lower() in d["name"].lower()
                ):
                    base_out = d
                    break
    return loopback, base_out, mic


class AudioWorker:
    """Выделенный долгоживущий daemon-поток, владеющий ВСЕМ PyAudio.

    Внутри своего потока: pyaudio.PyAudio() при старте и обработка команд из
    очереди (request-reply). Каждая команда — кортеж (name, args, reply_queue);
    поток кладёт ответ (value, err) в reply_queue данной команды. Вызывающая
    сторона (main) ждёт ответ методом call(name, args, timeout).

    Поддерживаемые команды:
      find_devices                 → (loopback|None, base_out|None, mic|None)
      open_mic(dev)                → Source | None (открыть и запомнить mic-стрим)
      open_loopback(dev)           → Source | None (открыть и запомнить loopback-стрим)
      open_keepalive(dev)          → KeepAlive | None
      close(kind)                  → None (kind: "sys" | "mic" | "keep")
      close_all                    → None (закрыть все три стрима)
      terminate                    → None (закрыть всё + pa.terminate(), выход потока)

    ВАЖНО: сами объекты Source/KeepAlive возвращаются в main только чтобы main мог
    звать их drain() (drain PyAudio не трогает). Конструирование и close() стримов
    происходят ИСКЛЮЧИТЕЛЬНО внутри этого потока.
    """

    def __init__(self) -> None:
        self._pa: pyaudio.PyAudio | None = None
        self._cmds: queue.Queue = queue.Queue()
        self._streams: dict[str, object] = {"sys": None, "mic": None, "keep": None}
        self._ready = threading.Event()  # взведён после успешного PyAudio()
        self._init_err: Exception | None = None
        self._thread = threading.Thread(target=self._run, name="audio-worker", daemon=True)

    def start(self, init_timeout: float) -> bool:
        """Запустить поток и дождаться инициализации PyAudio. True если готов."""
        self._thread.start()
        if not self._ready.wait(init_timeout):
            # PyAudio() завис на импорте устройств — считаем worker непригодным.
            self._init_err = TimeoutError(f"PyAudio init exceeded {init_timeout}s")
            return False
        return self._init_err is None

    @property
    def init_err(self) -> Exception | None:
        return self._init_err

    def _run(self) -> None:
        """Тело worker-потока: init PyAudio, затем цикл обработки команд."""
        try:
            self._pa = pyaudio.PyAudio()
        except Exception as e:  # noqa: BLE001
            self._init_err = e
            self._ready.set()
            return
        self._ready.set()
        while True:
            name, args, reply = self._cmds.get()
            try:
                value = self._handle(name, args)
                err = None
            except Exception as e:  # noqa: BLE001
                value, err = None, e
            if reply is not None:
                reply.put((value, err))
            if name == "terminate":
                return

    def _handle(self, name: str, args: tuple):  # noqa: ANN001
        """Диспетчер команд — исполняется в worker-потоке (все PyAudio-вызовы тут)."""
        pa = self._pa
        if name == "reset":
            # Release BOTH capture and render, then discard the cached device list.
            # Never initialise a second PyAudio object while the old one is alive.
            for kind in ("sys", "mic", "keep"):
                self._close_stream(kind)
            pa.terminate()
            self._pa = pyaudio.PyAudio()
            return _find_devices(self._pa)
        if name == "find_devices":
            return _find_devices(pa)
        if name == "open_mic":
            self._close_stream("mic")
            src = Source(pa, args[0])
            self._streams["mic"] = src
            return src
        if name == "open_loopback":
            self._close_stream("sys")
            src = Source(pa, args[0])
            self._streams["sys"] = src
            return src
        if name == "open_keepalive":
            self._close_stream("keep")
            ka = KeepAlive(pa, args[0])
            self._streams["keep"] = ka
            return ka
        if name == "close":
            self._close_stream(args[0])
            return None
        if name == "close_all":
            for kind in ("sys", "mic", "keep"):
                self._close_stream(kind)
            return None
        if name == "terminate":
            for kind in ("sys", "mic", "keep"):
                self._close_stream(kind)
            try:
                pa.terminate()
            except Exception:  # noqa: BLE001
                pass
            return None
        raise ValueError(f"unknown audio command: {name}")

    def _close_stream(self, kind: str) -> None:
        s = self._streams.get(kind)
        if s is not None:
            s.close()
            self._streams[kind] = None

    def call(self, name: str, args: tuple = (), timeout: float = OPEN_TIMEOUT):
        """Отправить команду worker'у и дождаться ответа. Возвращает (value, err).

        Если ответ не пришёл за timeout — команда считается зависшей: возвращаем
        (None, TimeoutError). Вызывающая сторона трактует это как worker_hung и
        больше команд не шлёт (стрим мог наглухо повесить WASAPI в этом потоке).
        """
        reply: queue.Queue = queue.Queue(maxsize=1)
        self._cmds.put((name, args, reply))
        try:
            return reply.get(timeout=timeout)
        except queue.Empty:
            return None, TimeoutError(f"audio command '{name}' exceeded {timeout}s")

    def terminate_async(self) -> None:
        """Послать terminate без ожидания (для atexit — не блокируем выход)."""
        self._cmds.put(("terminate", (), None))


def _write_status(payload: dict) -> None:
    """Атомарно (tmp + os.replace) пишем хартбит статуса в logs/status.json."""
    try:
        tmp = STATUS_PATH.with_name(".tmp_status.json")
        tmp.write_text(json.dumps(payload, ensure_ascii=False), encoding="utf-8")
        os.replace(tmp, STATUS_PATH)
    except Exception:  # noqa: BLE001
        pass  # хартбит — не критичный путь, никогда не роняем им запись



class RestartCapture(RuntimeError):
    pass


class CaptureSession:
    """Own stream lifecycle; capture buffers remain readable across every reset."""
    def __init__(self, worker):
        self.worker = worker
        self.mic = self.system = self.keep = None
        self.error = ""
        self.hung = False

    def command(self, name, args=(), timeout=OPEN_TIMEOUT):
        value, error = self.worker.call(name, args, timeout)
        if isinstance(error, TimeoutError):
            self.hung = True
            raise RestartCapture(str(error))
        return value, error

    def drain(self):
        left = self.mic.drain() if self.mic else np.zeros(0, np.float32)
        right = self.system.drain() if self.system else np.zeros(0, np.float32)
        return left, right

    def rebuild(self, reset, checkpoint):
        # Checkpoint before native calls (which can fail/block), and after closing:
        # callbacks between the first drain and actual close are retained as well.
        checkpoint(*self.drain(), pad=False)
        devices, error = self.command("reset" if reset else "find_devices", timeout=INIT_TIMEOUT)
        checkpoint(*self.drain(), pad=False)
        self.mic = self.system = self.keep = None
        if error or not devices:
            self.error = "device refresh: " + str(error)
            return False
        loop, render, mic = devices
        errors = []
        if mic:
            self.mic, error = self.command("open_mic", (mic,))
            if error:
                errors.append("microphone: " + str(error))
        else:
            errors.append("No default microphone")
        if SYSTEM_AUDIO != "off":
            if render:
                self.keep, error = self.command("open_keepalive", (render,))
                if error:
                    errors.append("render keep-alive: " + str(error))
            if loop:
                self.system, error = self.command("open_loopback", (loop,))
                if error:
                    errors.append("loopback: " + str(error))
            else:
                errors.append("No default loopback device")
        self.error = "; ".join(errors)
        log.info("audio opened mic=%s system=%s keep=%s errors=%s",
                 self.mic.name if self.mic else None,
                 self.system.name if self.system else None,
                 self.keep.name if self.keep else None, self.error)
        return not errors

    def stalled(self, now):
        for name, source in (("microphone", self.mic), ("system", self.system), ("render", self.keep)):
            if name != "microphone" and SYSTEM_AUDIO == "off":
                continue
            if source is None:
                return name + " is unavailable"
            if now - source.last_callback > 5:
                return name + " callbacks stopped"
        return ""

    def close(self):
        if not self.hung:
            _, error = self.worker.call("terminate", (), OPEN_TIMEOUT)
            if error:
                log.error("audio shutdown: %s", error)


def recovery_reason(previous, current, now, last_poll, retry_at, stalled):
    if current != previous:
        return "Windows default endpoint changed"
    if now - last_poll > 10:
        return "resume / capture clock discontinuity"
    return stalled if now >= retry_at else ""


def _single_instance():
    import msvcrt
    handle = (LOG_DIR / "recorder.lock").open("a+b")
    if handle.tell() == 0:
        handle.write(b"0")
        handle.flush()
    handle.seek(0)
    try:
        msvcrt.locking(handle.fileno(), msvcrt.LK_NBLCK, 1)
    except OSError:
        handle.close()
        return None
    return handle


def main() -> int:
    instance = _single_instance()
    if instance is None:
        log.info("recorder is already running; duplicate skipped")
        return 0
    spool = SPOOL
    signal.signal(signal.SIGTERM, lambda *_: _stop.set())
    signal.signal(signal.SIGINT, lambda *_: _stop.set())
    journal = Journal(spool, INBOX, HOSTNAME, TARGET_RATE)
    saved, pending_errors = recover(spool, INBOX)
    for path in saved:
        log.info("recovered recording %s", path)
    for path, error in pending_errors:
        log.error("journal retained %s: %s", path, error)
    endpoints = None
    session = None
    pending = []
    storage_error = ""
    last_saved = saved[-1] if saved else None
    last_checkpoint = None
    last_collect = time.monotonic()
    last_left = last_right = 0.0
    frames_saved = 0

    def publish():
        nonlocal journal, last_saved, storage_error
        if journal.meta is None:
            return
        try:
            path = journal.publish()
            if path:
                last_saved = str(path)
                log.info("wrote %s (durable stereo L=mic R=sys)", path.name)
        except Exception as error:
            # Detach this journal for later retry. Never append to a possibly
            # committed-but-not-cleaned journal (would duplicate/overwrite audio).
            storage_error = str(error)
            log.error("WAV publish failed; PCM retained: %s", error)
        journal = Journal(spool, INBOX, HOSTNAME, TARGET_RATE)

    def checkpoint(left, right, pad=True):
        nonlocal last_collect, last_left, last_right, storage_error, last_checkpoint, frames_saved
        now = time.monotonic()
        last_left, last_right = len(left) / TARGET_RATE, len(right) / TARGET_RATE
        elapsed = now - last_collect
        # Save the two actual channel streams, without padding at each poll:
        # the devices have different packet sizes. Per-tick padding stretches time.
        if len(left) or len(right):
            left_pcm = (np.clip(left, -1, 1) * 32767).astype("<i2").tobytes()
            right_pcm = (np.clip(right, -1, 1) * 32767).astype("<i2").tobytes()
            pending.append((left_pcm, right_pcm))
        last_collect = now
        while pending:
            try:
                if journal.meta is None:
                    from datetime import timedelta
                    journal.begin(datetime.now(timezone.utc) - timedelta(seconds=max(map(len, pending[0])) / (2 * TARGET_RATE)))
                journal.append_channels(*pending[0])
                frames_saved += sum(map(len, pending[0])) // 4
                pending.pop(0)
                last_checkpoint = datetime.now(timezone.utc).isoformat()
                storage_error = ""
                if journal.frames >= CHUNK_SECONDS * TARGET_RATE:
                    publish()
            except Exception as error:
                storage_error = str(error)
                log.error("checkpoint failed; uncommitted audio retained in RAM: %s", error)
                break

    def report():
        now = time.monotonic()
        def age(source):
            return round(now - source.last_callback, 2) if source and source.callback_count else None
        mic_age = age(session.mic) if session else None
        sys_age = age(session.system) if session else None
        mic_ok = mic_age is not None and mic_age < 5
        sys_ok = sys_age is not None and sys_age < 5
        backlog = len(list(spool.glob("*.json"))) - (1 if journal.meta_path else 0)
        _write_status({
            "schema_version": 2, "ts": datetime.now(timezone.utc).isoformat(),
            "recorder_pid": os.getpid(), "mic_device": session.mic.name if session and session.mic else None,
            "sys_device": session.system.name if session and session.system else None,
            "mic_sec": round(last_left, 3), "sys_sec": round(last_right, 3),
            "mic_state": "ok" if mic_ok else "recovering",
            "loopback_state": "off" if SYSTEM_AUDIO == "off" else "ok" if sys_ok else "recovering",
            "mic_callback_age": mic_age, "sys_callback_age": sys_age,
            "keepalive": bool(session and session.keep and now - session.keep.last_callback < 5),
            "capture_error": session.error if session else "initialising",
            "storage_error": storage_error, "pending_journals": max(0, backlog),
            "disk_free_gb": round(shutil.disk_usage(spool).free / (1024 ** 3), 2),
            "inbox": str(INBOX),
            "pending_memory_bytes": sum(len(a) + len(b) for a, b in pending), "last_checkpoint": last_checkpoint,
            "wrote": last_saved, "frames_checkpointed": frames_saved,
        })

    exit_code = 0
    try:
        if STOP_FLAG.exists():
            return 0
        log.info("recorder v4 start host=%s inbox=%s spool=%s chunk=%s", HOSTNAME, INBOX, spool, CHUNK_SECONDS)
        endpoints = DefaultEndpoints()
        signature = endpoints.snapshot()
        worker = AudioWorker()
        if not worker.start(INIT_TIMEOUT):
            raise RestartCapture("PyAudio initialization: " + str(worker.init_err))
        session = CaptureSession(worker)
        session.rebuild(False, checkpoint)
        retry_at, failures = 0.0, 0
        last_poll = time.monotonic()
        last_recovery = last_poll
        while not _stop.is_set() and not STOP_FLAG.exists():
            if _stop.wait(1.0):
                break
            now = time.monotonic()
            checkpoint(*session.drain())
            current = endpoints.snapshot()
            reason = recovery_reason(signature, current, now, last_poll, retry_at, session.stalled(now))
            if now - last_poll > 10:
                publish()
            signature = current
            if reason:
                log.warning("audio recovery: %s", reason)
                session.error = reason
                report()
                success = session.rebuild(True, checkpoint)
                publish()  # terminate old capture timeline before the new endpoint
                failures = 0 if success else failures + 1
                retry_at = time.monotonic() + min(30, 2 ** min(5, failures + 1))
            if now - last_recovery > 30:
                restored, errors = recover(spool, INBOX, exclude=journal.meta_path)
                if restored:
                    log.info("published %s pending recordings", len(restored))
                if errors:
                    storage_error = errors[0][1]
                last_recovery = now
            report()
            last_poll = now
    except RestartCapture as error:
        exit_code = 1
        log.error("capture restart requested: %s", error)
    except Exception:
        exit_code = 1
        log.exception("recorder failure; preserving pending recordings before restart")
    finally:
        # Stop the native streams first, then drain their final callbacks, then commit.
        # The previous implementation broke out before draining on stop.flag.
        if session:
            checkpoint(*session.drain(), pad=False)
            session.close()
            checkpoint(*session.drain(), pad=False)
        publish()
        report()
        if pending:
            log.critical("storage unavailable: %s bytes remain in memory; waiting for disk recovery", sum(len(a) + len(b) for a, b in pending))
            # Exiting here would lose captured audio. Keep retrying without discarding it.
            while pending:
                time.sleep(5)
                checkpoint(np.zeros(0, np.float32), np.zeros(0, np.float32), pad=False)
            publish()
        if endpoints:
            endpoints.close()
        if STOP_FLAG.exists():
            STOP_FLAG.unlink()
        instance.close()
        log.info("recorder stopped; all captured buffers checkpointed")
    return exit_code


if __name__ == "__main__":
    sys.exit(main())
