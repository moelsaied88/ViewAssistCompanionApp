"""Shared helpers: config, paths, audio I/O and speech-span detection."""

from __future__ import annotations

import argparse
from pathlib import Path
from typing import Any

import numpy as np

SR = 16000
TRAINING_DIR = Path(__file__).resolve().parent.parent
DEFAULT_CONFIG = TRAINING_DIR / "config" / "hey_jarvis.yaml"


def load_config(path: str | Path = DEFAULT_CONFIG) -> dict[str, Any]:
    import yaml

    cfg: dict[str, Any] = yaml.safe_load(Path(path).read_text())
    work = Path(cfg.get("work_dir", "work"))
    cfg["work"] = (work if work.is_absolute() else TRAINING_DIR / work).resolve()
    return cfg


def arg_parser(doc: str | None) -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(description=doc)
    p.add_argument("--config", default=str(DEFAULT_CONFIG), help="recipe YAML")
    return p


def work_paths(cfg: dict[str, Any]) -> dict[str, Path]:
    w: Path = cfg["work"]
    paths = {
        "tts": w / "tts",                   # tts/<split>/<kind>/<engine>/*.wav, 16 kHz
        "pools": w / "pools",               # noise pools and RIRs for training (.npy)
        "eval": w / "eval",                 # held-out music/TV/speech, RIRs, reports
        "portal": w / "portal",             # real device clips: train/, holdout/, ambient/
        "extra": w / "extra_clips",         # the clip set the trainer reads (see build_clipsets)
        "models": w / "models",
        "runs": w / "runs",
        "downloads": w / "downloads",
    }
    for p in paths.values():
        p.mkdir(parents=True, exist_ok=True)
    return paths


def read_wav(path: str | Path, sr: int = SR) -> np.ndarray:
    """Mono float32 in [-1, 1] at `sr`."""
    import soundfile as sf

    x, r = sf.read(str(path), dtype="float32", always_2d=True)
    return resample(x.mean(1), r, sr)


def read_audio_bytes(blob: bytes, sr: int = SR) -> np.ndarray:
    import io

    import soundfile as sf

    x, r = sf.read(io.BytesIO(blob), dtype="float32", always_2d=True)
    return resample(x.mean(1), r, sr)


def read_pcm16(path: str | Path) -> np.ndarray:
    """The app's wake word recordings: raw little-endian int16, 16 kHz mono."""
    return np.fromfile(str(path), dtype="<i2").astype(np.float32) / 32768.0


def resample(x: np.ndarray, sr_in: int, sr_out: int = SR) -> np.ndarray:
    if sr_in == sr_out:
        return x.astype(np.float32, copy=False)
    import soxr

    return soxr.resample(x, sr_in, sr_out).astype(np.float32)


def write_wav(path: str | Path, x: np.ndarray, sr: int = SR) -> None:
    import soundfile as sf

    Path(path).parent.mkdir(parents=True, exist_ok=True)
    sf.write(str(path), np.clip(x, -1, 1), sr, subtype="PCM_16")


def speech_span(x: np.ndarray, sr: int = SR, floor_db: float = -45.0, below_peak_db: float = 35.0,
                frame_ms: float = 10.0) -> tuple[int, int]:
    """(start, end) samples of the audible speech in a clean TTS clip: the first and last 10 ms
    frames above max(floor_db, peak - below_peak_db)."""
    n = max(1, int(sr * frame_ms / 1000))
    k = len(x) // n
    if k == 0:
        return 0, len(x)
    e = 10 * np.log10((x[: k * n].reshape(k, n) ** 2).mean(1) + 1e-12)
    thr = max(floor_db, float(e.max()) - below_peak_db)
    on = np.flatnonzero(e > thr)
    if len(on) == 0:
        return 0, len(x)
    return int(on[0] * n), int(min(len(x), (on[-1] + 1) * n))


def active_power(x: np.ndarray, frame: int = 400) -> float:
    """Mean power of the louder half of frames (LiveKit's definition, for SNR)."""
    n = len(x) // frame
    if n == 0:
        return float((x**2).mean() + 1e-10)
    e = (x[: n * frame].reshape(n, frame) ** 2).mean(1)
    top = np.sort(e)[-max(1, n // 2):]
    return float(top.mean() + 1e-10)


def mix_at_snr(speech: np.ndarray, noise: np.ndarray, snr_db: float) -> np.ndarray:
    p_s, p_n = active_power(speech), float((noise**2).mean() + 1e-10)
    return speech + noise * np.sqrt(p_s / (p_n * 10 ** (snr_db / 10)))


def rms_normalize(x: np.ndarray, rms: float = 0.1) -> np.ndarray:
    r = float(np.sqrt((x**2).mean() + 1e-12))
    return (x / r * rms).astype(np.float32) if r > 1e-5 else x.astype(np.float32)


def wavs(d: Path) -> list[Path]:
    return sorted(d.rglob("*.wav")) if d.exists() else []
