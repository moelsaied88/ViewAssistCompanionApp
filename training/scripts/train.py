"""Trains, calibrates and exports the model with the livekit-wakeword 2.1.4 trainer, on our clips,
music/TV-heavy noise at low SNR, far-field rooms and a simulated noise suppressor.

    python scripts/train.py [--steps N] [--device cuda|mps|cpu]

Output: work/models/<model_name>.onnx, the same livekit-wakeword-v2 streaming format as the
app's bundled hey_jarvis.onnx (input `chunk` (1, 1280) + state, output `score` + state), so it
loads in LiveKitWakeWordEngine unchanged.

How it hooks in (all in this process; nothing in the installed package is edited):
- datasets: work/extra_clips (build_clipsets.py), plus LiveKit's generated sets when
  tts.livekit_tts is enabled;
- `data.noise_pool` -> our mix (music, TV, AEC residual, Portal ambient, LiveKit's default pool);
- `data.rir_pool` -> far-field simulated + real rooms + LiveKit's MIT rooms;
- `loop.augment` -> the trainer's own augment with the SNR drawn from `noise.snr_buckets`, then a
  simulated noise suppressor on a share of rows. Calibration uses the same, so a score of 0.5
  means about `target_fpph` false alarms per hour on music/TV-heavy audio.
These functions run in the main process (the data-loader workers only read clips), so the
patches also hold where workers are spawned rather than forked (macOS).
"""

from __future__ import annotations

import json
import logging
import time
from dataclasses import replace
from pathlib import Path

import numpy as np

from common import SR, arg_parser, load_config, work_paths


def build_noise_pool(cfg: dict, paths: dict, default_pool) -> np.ndarray:
    """One float16 array; each part's share of the total length follows `noise.mix`."""
    mix = dict(cfg["noise"]["mix"])
    total = int(cfg["noise"]["pool_hours"] * 3600 * SR)
    parts = {k: np.load(paths["pools"] / f"{k}.npy", mmap_mode="r")
             for k in ("music", "tv", "aec_residual", "portal_ambient")}
    parts["livekit_default"] = default_pool()
    if len(parts["portal_ambient"]) == 0 and mix.get("portal_ambient", 0) > 0:
        mix["aec_residual"] = mix.get("aec_residual", 0) + mix.pop("portal_ambient")
    weights = {k: w for k, w in mix.items() if w > 0 and len(parts.get(k, ())) > SR}
    s = sum(weights.values())
    rng = np.random.default_rng(cfg["seed"])
    out = []
    for k, w in weights.items():
        n = int(total * w / s)
        src = parts[k]
        if len(src) >= n:  # a random contiguous stretch
            st = int(rng.integers(0, len(src) - n + 1))
            out.append(np.asarray(src[st : st + n], np.float16))
        else:  # repeat what there is
            out.append(np.resize(np.asarray(src, np.float16), n))
        logging.info("noise pool: %-16s %5.1f%%  %.2f h (source %.2f h)",
                     k, 100 * w / s, n / SR / 3600, len(src) / SR / 3600)
    pool = np.concatenate(out)
    return pool


def build_rirs(cfg: dict, paths: dict, default_rirs) -> np.ndarray:
    """(N, 16000) RIRs; the share of each kind in N follows `rir.mix`."""
    src = {"far_field_sim": np.load(paths["pools"] / "rir_farfield.npy"),
           "real": np.load(paths["pools"] / "rir_real.npy"),
           "mit": np.asarray(default_rirs())}
    mix = {k: w for k, w in cfg["rir"]["mix"].items() if w > 0 and len(src[k])}
    s = sum(mix.values())
    n = sum(len(v) for v in src.values())
    rng = np.random.default_rng(cfg["seed"])
    out = []
    for k, w in mix.items():
        m = int(n * w / s)
        idx = rng.integers(0, len(src[k]), m) if m > len(src[k]) else rng.permutation(len(src[k]))[:m]
        out.append(src[k][idx])
        logging.info("rooms: %-14s %5.1f%% (%d of %d)", k, 100 * w / s, m, len(src[k]))
    return np.concatenate(out).astype(np.float32)


def make_augment(orig, cfg: dict):
    import torch

    import dsp_sim

    buckets = torch.tensor(cfg["noise"]["snr_buckets"], dtype=torch.float32)  # (K, 3)
    d = cfg["dsp_sim"]

    def augment(speech, acfg, noise, rirs, babble=None, gen=None, noise_only=None, snr_override=None):
        B, dev = speech.shape[0], speech.device
        if snr_override is None:
            b = buckets.to(dev)
            cum = torch.cumsum(b[:, 2], 0) / b[:, 2].sum()
            pick = torch.rand(B, device=dev, generator=gen)
            k = torch.searchsorted(cum, pick).clamp(max=len(b) - 1)
            u = torch.rand(B, device=dev, generator=gen)
            snr_override = b[k, 0] + u * (b[k, 1] - b[k, 0])
        out, clean = orig(speech, acfg, noise, rirs, babble=babble, gen=gen,
                          noise_only=noise_only, snr_override=snr_override)
        out = dsp_sim.ns_torch(out, d["p_ns"], tuple(d["ns_floor_db"]), tuple(d["ns_oversub"]),
                               gen=gen, quantize=acfg.quantize)
        return out, clean

    return augment


def main() -> None:
    ap = arg_parser(__doc__)
    ap.add_argument("--steps", type=int)
    ap.add_argument("--device")
    a = ap.parse_args()
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(message)s")
    cfg = load_config(a.config)
    paths = work_paths(cfg)
    t = cfg["train"]

    import torch
    from livekit.wakeword_train import data as D
    from livekit.wakeword_train import loop as L
    from livekit.wakeword_train.encoders import load_pretrained
    from livekit.wakeword_train.export import calibrate, export_streaming

    device = a.device or (None if t["device"] == "auto" else t["device"]) or L.default_device()
    if device == "cpu":
        logging.warning("training on CPU: expect days, not hours (see README)")

    datasets = []
    if cfg["tts"]["livekit_tts"]["enabled"]:
        from gen_tts import livekit_config
        from livekit.wakeword_train.pipeline import train_datasets

        datasets += train_datasets(livekit_config(cfg, paths))
        if not datasets:
            raise SystemExit("tts.livekit_tts is enabled but its speech is missing: gen_tts.py --only livekit")
    extra = str(paths["extra"].resolve())
    from build_clipsets import cache_dir

    if not (cache_dir(Path(extra)) / "positive" / "ends.npy").exists():
        raise SystemExit("no clip set: run build_clipsets.py")
    datasets.append(extra)

    pool = build_noise_pool(cfg, paths, D.noise_pool)
    rirs = build_rirs(cfg, paths, D.rir_pool)
    D.noise_pool = lambda: pool
    D.rir_pool = lambda max_len=SR: rirs
    L.augment = make_augment(L.augment, cfg)

    start = load_pretrained("standard").bake(cfg["wakeword"])
    d = cfg["dsp_sim"]
    aug = replace(L.default_aug(start), p_rir=cfg["rir"]["p_rir"], p_noise=0.95,
                  level_dbfs=tuple(d["level_dbfs"]))
    train_aug = replace(aug, p_party=t["p_party"])
    steps = a.steps or t["steps"]
    tc = L.TrainConfig(steps=steps, aug=train_aug, workers=t["workers"], seed=cfg["seed"])
    logging.info("training %s on %s for %d steps: %s", cfg["wakeword"], device, steps, datasets)
    t0 = time.time()
    det = L.train(start, datasets if len(datasets) > 1 else datasets[0], tc, device=device)
    run = paths["runs"] / cfg["model_name"]
    run.mkdir(parents=True, exist_ok=True)
    torch.save(det.state_dict(), run / "standard.pt")
    t1 = time.time()
    c = L.calibration_logit(det, target_fpph=t["target_fpph"], device=device, aug=aug)
    logging.info("calibration: score 0.5 = %.2f false alarms/hour (logit %.2f)", t["target_fpph"], c)
    out = paths["models"] / f"{cfg['model_name']}.onnx"
    meta = {"wake_word": cfg["wakeword"], "language": cfg.get("language", "en"), "threshold": "0.5",
            "format": "livekit-wakeword-v2", "recipe": "vaca training/ music+far-field"}
    export_streaming(calibrate(det.cpu(), c), out, metadata=meta)
    info = {"model": str(out), "device": device, "steps": steps,
            "train_minutes": round((t1 - t0) / 60, 1),
            "calibrate_export_minutes": round((time.time() - t1) / 60, 1),
            "calibration_logit": c, "datasets": datasets}
    (run / "train_info.json").write_text(json.dumps(info, indent=1))
    logging.info("wrote %s (%s)", out, info)


if __name__ == "__main__":
    main()
