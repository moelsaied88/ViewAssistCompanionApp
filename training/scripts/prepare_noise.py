"""Downloads music, TV-like speech and room impulse responses, and builds the training noise pools
and the held-out evaluation sets.

    python scripts/prepare_noise.py

Writes work/pools/{music,tv,aec_residual,portal_ambient}.npy (float16, 16 kHz, each segment at
RMS 0.1, sized to its share of `noise.pool_hours`), work/pools/rir_{farfield,real}.npy, and
work/eval/{music,tv,speech,rirs}.npy. Training and evaluation use disjoint tracks, speech
files and rooms.
"""

from __future__ import annotations

import io
import random
import zipfile
from concurrent.futures import ProcessPoolExecutor
from pathlib import Path

import numpy as np

import dsp_sim
from common import SR, arg_parser, load_config, mix_at_snr, read_audio_bytes, rms_normalize, read_wav, wavs, work_paths

SEG = 30 * SR  # pools are built from 30 s segments


def hf_files(repo: str, pattern: str | list[str]) -> list[str]:
    from huggingface_hub import HfFileSystem

    if isinstance(pattern, list):
        return pattern
    fs = HfFileSystem()
    root = f"datasets/{repo}/"
    return sorted(p[len(root):] for p in fs.glob(root + pattern))


def fetch(repo: str, path: str) -> Path:
    from huggingface_hub import hf_hub_download

    return Path(hf_hub_download(repo, path, repo_type="dataset"))


def parquet_audio(repo: str, path: str, column: str = "audio"):
    """Decoded 16 kHz clips from one parquet shard, one row group at a time."""
    import pyarrow.parquet as pq

    pf = pq.ParquetFile(fetch(repo, path))
    for rg in range(pf.metadata.num_row_groups):
        for row in pf.read_row_group(rg, columns=[column]).column(column).to_pylist():
            if isinstance(row, dict) and row.get("bytes"):
                try:
                    yield read_audio_bytes(row["bytes"])
                except Exception:  # noqa: BLE001 - one undecodable file is not fatal
                    continue


def segments(clips, hours: float, rng: np.random.Generator) -> list[np.ndarray]:
    """30 s RMS-normalized segments from `clips` until `hours` are collected."""
    out, total, need = [], 0, int(hours * 3600 * SR)
    for x in clips:
        for s in range(0, max(1, len(x) - SEG // 3), SEG):
            seg = x[s : s + SEG]
            if len(seg) < SR * 5 or np.sqrt((seg**2).mean()) < 1e-4:
                continue
            out.append(rms_normalize(seg))
            total += len(seg)
            if total >= need:
                return out
    print(f"  only {total / SR / 3600:.1f} of {hours:.1f} h available")
    return out


def music_clips(cfg: dict, key: str, rng: random.Random, fma: bool, paths):
    src = cfg["sources"][key]
    files = hf_files(src["repo"], src["files"])
    rng.shuffle(files)
    fma_clips = list(fma_xs(cfg, paths)) if fma else []
    for f in files:
        for x in parquet_audio(src["repo"], f):
            yield x
            if fma_clips and rng.random() < 0.3:
                yield fma_clips.pop()
    yield from fma_clips


def fma_xs(cfg: dict, paths) -> list[np.ndarray]:
    src = cfg["sources"]["fma_xs"]
    if not src.get("enabled", True):
        return []
    try:
        z = zipfile.ZipFile(fetch(src["repo"], src["file"]))
    except Exception as e:  # noqa: BLE001
        print(f"  FMA skipped: {e}")
        return []
    out = []
    for name in z.namelist():
        if name.lower().endswith(".mp3"):
            try:
                out.append(read_audio_bytes(z.read(name)))
            except Exception:  # noqa: BLE001 - mp3 needs libsndfile >= 1.1
                continue
    print(f"  FMA: {len(out)} tracks")
    return out


def load_beds(path: Path, n: int) -> list[np.ndarray]:
    x = np.load(path, mmap_mode="r")
    k = min(n, len(x) // SEG)
    return list(np.asarray(x[: k * SEG], np.float32).reshape(k, SEG))


def tv_mix(cfg: dict, split: str, beds: list[np.ndarray], hours: float,
           rirs: np.ndarray | None, rng: np.random.Generator) -> list[np.ndarray]:
    """Broadcast-style speech with music beds under it, some of it across a room. `split` is
    `train_files` or `eval_files` (disjoint shards)."""
    src = cfg["sources"]["tv_speech"]
    lo, hi = cfg["noise"]["tv_music_bed_db"]

    def clips():  # People's Speech rows are ~15 s; join a few into longer stretches
        buf: list[np.ndarray] = []
        for f in src[split]:
            for x in parquet_audio(src["repo"], f):
                buf.append(x)
                if sum(map(len, buf)) >= SEG:
                    yield np.concatenate(buf)
                    buf = []

    out = []
    for seg in segments(clips(), hours, rng):
        if beds and rng.random() < 0.7:
            bed = beds[int(rng.integers(len(beds)))]
            bed = np.resize(bed, len(seg))
            seg = mix_at_snr(seg, bed, -rng.uniform(lo, hi))  # bed lo..hi dB under speech
        if rirs is not None and rng.random() < cfg["noise"]["reverb_share"]:
            seg = dsp_sim.reverberate(seg, rirs[int(rng.integers(len(rirs)))])
        out.append(rms_normalize(seg))
    return out


def save_pool(path: Path, parts: list[np.ndarray]) -> None:
    arr = np.concatenate(parts).astype(np.float16) if parts else np.zeros(0, np.float16)
    np.save(path, arr)
    print(f"  {path.name}: {len(arr) / SR / 3600:.2f} h")


def _sim(args):
    return dsp_sim.simulate_rirs(*args)


def far_field_rirs(c: dict, n: int, seed: int, workers: int = 8) -> np.ndarray:
    per = -(-n // workers)
    jobs = [(per, seed * 100 + i, c["room_m"], c["rt60_s"], c["distance_m"], c["max_order"])
            for i in range(workers)]
    with ProcessPoolExecutor(workers) as ex:
        return np.concatenate(list(ex.map(_sim, jobs)))[:n]


def main() -> None:
    a = arg_parser(__doc__).parse_args()
    cfg = load_config(a.config)
    paths = work_paths(cfg)
    pools, ev = paths["pools"], paths["eval"]
    seed = cfg["seed"]
    rng = np.random.default_rng(seed)
    prng = random.Random(seed)
    mix, hours = cfg["noise"]["mix"], cfg["noise"]["pool_hours"]
    ff = cfg["rir"]["far_field_sim"]

    print("far-field rooms (pyroomacoustics)")
    if not (pools / "rir_farfield.npy").exists():
        np.save(pools / "rir_farfield.npy", far_field_rirs(ff, ff["count"], seed))
    if not (ev / "rirs.npy").exists():
        np.save(ev / "rirs.npy", far_field_rirs(ff, ff["eval_count"], seed + 1))
    rir_ff = np.load(pools / "rir_farfield.npy")

    print("real rooms (OpenSLR 28 shards outside the bench's test set)")
    if not (pools / "rir_real.npy").exists():
        src = cfg["sources"]["rir_real"]
        real = [dsp_sim.align_rir(x) for f in src["files"] for x in parquet_audio(src["repo"], f)]
        np.save(pools / "rir_real.npy", np.stack(real).astype(np.float32))

    print("music (MUSAN 'other' split + FMA)")
    need_music = hours * (mix["music"] + mix["aec_residual"]) * 1.05
    if not (pools / "music.npy").exists() or not (pools / "aec_residual.npy").exists():
        segs = segments(music_clips(cfg, "music_train", prng, True, paths), need_music, rng)
        prng.shuffle(segs)
        n_aec = int(len(segs) * mix["aec_residual"] / (mix["music"] + mix["aec_residual"]))
        music = [dsp_sim.reverberate(s, rir_ff[int(rng.integers(len(rir_ff)))])
                 if rng.random() < cfg["noise"]["reverb_share"] else s for s in segs[n_aec:]]
        save_pool(pools / "music.npy", [rms_normalize(s) for s in music])
        print("AEC residual of the device's own playback (simulated)")
        save_pool(pools / "aec_residual.npy",
                  [rms_normalize(dsp_sim.aec_residual(s, rng)) for s in segs[:n_aec]])
        beds = segs[n_aec : n_aec + 200]
    else:
        beds = load_beds(pools / "music.npy", 200)

    print("TV-like audio (broadcast speech over music beds)")
    if not (pools / "tv.npy").exists():
        save_pool(pools / "tv.npy", tv_mix(cfg, "train_files", beds, hours * mix["tv"], rir_ff, rng))

    amb = wavs(paths["portal"] / "ambient")
    print(f"real Portal ambient captures: {len(amb)} files")
    save_pool(pools / "portal_ambient.npy",
              segments((read_wav(f) for f in amb), 1e9, rng) if amb else [])

    fa = cfg["eval"]["fa_hours"]
    print("evaluation sets (held out)")
    if not (ev / "music.npy").exists():
        save_pool(ev / "music.npy", segments(music_clips(cfg, "music_eval", prng, False, paths), fa["music"], rng))
    if not (ev / "tv.npy").exists():
        ev_beds = load_beds(ev / "music.npy", 100)
        ev_rirs = np.load(ev / "rirs.npy")
        save_pool(ev / "tv.npy", tv_mix(cfg, "eval_files", ev_beds, fa["tv"], ev_rirs, rng))
    if not (ev / "speech.npy").exists():
        src = cfg["sources"]["speech_eval"]
        clips = (x for f in hf_files(src["repo"], src["files"]) for x in parquet_audio(src["repo"], f))
        save_pool(ev / "speech.npy", segments(clips, fa["speech"], rng))


if __name__ == "__main__":
    main()
