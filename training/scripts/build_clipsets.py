"""Packs the Piper/Kokoro clips and the real Portal clips into the clip-set cache that the
livekit-wakeword trainer reads, so it trains on them like on its own generated speech.

    python scripts/build_clipsets.py

The trainer's `data.load_clipsets(dir)` loads a ready cache from
~/.cache/livekit-wakeword/clipsets/<dir path with / as _>/<category>/*.npy when the folder holds
no newer parquet files. Writing that cache for work/extra_clips (which holds no parquet) makes the
folder a dataset every data-loader worker can open, also where workers are spawned (macOS), with
no change to the trainer. Rebuild after adding clips.
"""

from __future__ import annotations

import json
import shutil
from pathlib import Path

import numpy as np

from common import SR, arg_parser, load_config, read_wav, speech_span, wavs, work_paths

KEYS = ("audio", "offsets", "lengths", "starts", "ends")


def cache_dir(dataset: Path) -> Path:
    try:
        from livekit.wakeword_train.data import CACHE
    except ImportError:
        CACHE = Path.home() / ".cache" / "livekit-wakeword"
    return CACHE / "clipsets" / str(dataset).strip("/").replace("/", "_")


class Packer:
    def __init__(self) -> None:
        self.audio: list[np.ndarray] = []
        self.rows: list[tuple[int, int, int, int]] = []  # offset, length, start, end
        self.pos = 0

    def add(self, x: np.ndarray, start: int, end: int, repeat: int = 1) -> None:
        pcm = (np.clip(x, -1, 1) * 32767).astype(np.int16)
        for _ in range(repeat):  # oversampling: same audio, several index rows
            self.rows.append((self.pos, len(pcm), start, min(end, len(pcm))))
        self.audio.append(pcm)
        self.pos += len(pcm)

    def save(self, d: Path) -> int:
        d.mkdir(parents=True, exist_ok=True)
        audio = np.concatenate(self.audio) if self.audio else np.zeros(0, np.int16)
        r = np.array(self.rows, np.int64).reshape(-1, 4)
        np.save(d / "audio.npy", audio)
        for i, k in enumerate(KEYS[1:]):
            np.save(d / f"{k}.npy", r[:, i].copy())
        return len(r)


def tts_clip(f: Path) -> tuple[np.ndarray, int, int]:
    x = read_wav(f)
    s, e = speech_span(x)
    pad = int(0.15 * SR)  # keep a little lead-in, cut long trailing silence
    x = x[max(0, s - pad) : e + pad]
    return x, min(pad, s), min(len(x), e - max(0, s - pad))


def main() -> None:
    a = arg_parser(__doc__).parse_args()
    cfg = load_config(a.config)
    paths = work_paths(cfg)
    extra = paths["extra"].resolve()
    (extra / "README.txt").write_text("Clip set built by build_clipsets.py; the data is in the "
                                      "livekit-wakeword clip-set cache.\n")
    pos, adv, speech = Packer(), Packer(), Packer()
    for f in wavs(paths["tts"] / "train" / "positive"):
        x, s, e = tts_clip(f)
        pos.add(x, s, e)
    n_tts = len(pos.rows)
    labels_path = paths["portal"] / "train" / "labels.json"
    labels = json.loads(labels_path.read_text()) if labels_path.exists() else {}
    for name, lab in labels.items():
        x = read_wav(paths["portal"] / "train" / name)
        end = int(lab["end"])
        pos.add(x, max(0, end - SR), end, repeat=int(cfg["train"]["portal_oversample"]))
    for f in wavs(paths["tts"] / "train" / "adversarial"):
        x, s, e = tts_clip(f)
        adv.add(x, s, e)
    out = cache_dir(extra)
    tmp = out.with_name(out.name + ".tmp")
    shutil.rmtree(tmp, ignore_errors=True)
    n = {c: p.save(tmp / c) for c, p in (("positive", pos), ("adversarial", adv), ("speech", speech))}
    shutil.rmtree(out, ignore_errors=True)
    tmp.rename(out)
    print(f"positive rows: {n['positive']} ({n_tts} TTS, {len(labels)} Portal clips x "
          f"{cfg['train']['portal_oversample']}), adversarial: {n['adversarial']}")
    print(f"dataset: {extra}\ncache:   {out}")
    if n["positive"] == 0 or n["adversarial"] == 0:
        raise SystemExit("no clips: run gen_tts.py first")


if __name__ == "__main__":
    main()
