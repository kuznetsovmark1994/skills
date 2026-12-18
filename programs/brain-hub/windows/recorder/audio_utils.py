"""Чистые аудио-функции рекордера Brain Hub (только numpy, без pyaudio).

Вынесены отдельно, чтобы их можно было юнит-тестить без импорта PyAudioWPatch
(аудио-стек на машине легко «отравить», а PyAudio() умеет виснуть на импорте
устройств). Здесь только чистая арифметика над numpy-массивами.

Пороговые константы гейта тишины тоже здесь — это единственное место правды,
recorder.py импортирует их отсюда.
"""

from __future__ import annotations

import os

import numpy as np

# Гейт тишины: чанк без звука не пишем и не шлём (тишину режет ещё тачка-VAD).
# FLOOR — порог RMS 20мс-кадра «есть звук»; речь ~0.05–0.3, тихая комната ~0.001.
# ACTIVE_SEC — сколько активного звука в чанке нужно, чтобы его оставить.
SILENCE_FLOOR = float(os.environ.get("SILENCE_FLOOR", "0.01"))
MIN_ACTIVE_SEC = float(os.environ.get("MIN_ACTIVE_SEC", "0.2"))
# Целевая частота WAV (whisper любит 16k mono) — нужна для расчёта длины 20мс-кадра.
TARGET_RATE = int(os.environ.get("SAMPLE_RATE", "16000"))


def _fit(x: np.ndarray, n: int) -> np.ndarray:
    """Подгоняем источник ровно под длину чанка: добьём тишиной / обрежем."""
    if len(x) >= n:
        return x[:n]
    out = np.zeros(n, dtype=np.float32)
    out[: len(x)] = x
    return out


def _active_seconds(mono: np.ndarray) -> float:
    """Сколько секунд «звука» в чанке — по 20мс-кадрам с RMS выше порога.

    Держит и голос, и системный звук/музыку (любой сигнал выше SILENCE_FLOOR);
    режет только настоящую тишину. Тонкая речь-vs-шум VAD — уже на тачке.
    Кусок короче одного 20мс-кадра считаем нулём активности.
    """
    fl = int(0.02 * TARGET_RATE)
    if len(mono) < fl:
        return 0.0
    fr = mono[: len(mono) // fl * fl].reshape(-1, fl)
    rms = np.sqrt((fr.astype(np.float32) ** 2).mean(axis=1))
    return float((rms > SILENCE_FLOOR).sum()) * 0.02


def _active_seconds_any(left: np.ndarray, right: np.ndarray) -> float:
    """Активные секунды по ДВУМ каналам: кадр активен, если ЛЮБОЙ канал выше порога.

    Стерео-чанк = микрофон (владелец) слева + системный звук (собеседники) справа.
    Речь только в одном канале (говорю я ИЛИ отвечает собеседник) НЕ должна
    выкидываться гейтом тишины — поэтому кадр считаем активным по OR двух каналов.
    Каналы уже подогнаны _fit под одну длину; на всякий случай режем по min.
    """
    fl = int(0.02 * TARGET_RATE)
    n = min(len(left), len(right))
    if n < fl:
        return 0.0
    m = n // fl * fl
    lf = left[:m].reshape(-1, fl)
    rf = right[:m].reshape(-1, fl)
    l_rms = np.sqrt((lf.astype(np.float32) ** 2).mean(axis=1))
    r_rms = np.sqrt((rf.astype(np.float32) ** 2).mean(axis=1))
    active = (l_rms > SILENCE_FLOOR) | (r_rms > SILENCE_FLOOR)
    return float(active.sum()) * 0.02


def _interleave_stereo_i16(left: np.ndarray, right: np.ndarray) -> np.ndarray:
    """Два float32 mono канала [-1..1] → interleaved little-endian int16 (L,R,L,R…).

    left  = микрофон (владелец)  → левый канал стерео-WAV,
    right = системный звук   → правый канал.
    Оба уже в TARGET_RATE (ресемпл сделан в Source.drain) и подогнаны _fit под
    длину чанка. Клипуем каждый канал в [-1..1] перед квантованием, чтобы громкий
    источник не заворачивался (wrap-around) в int16.
    """
    n = min(len(left), len(right))
    lc = np.clip(left[:n], -1.0, 1.0)
    rc = np.clip(right[:n], -1.0, 1.0)
    stereo = np.empty(n * 2, dtype="<i2")
    stereo[0::2] = (lc * 32767.0).astype("<i2")
    stereo[1::2] = (rc * 32767.0).astype("<i2")
    return stereo
