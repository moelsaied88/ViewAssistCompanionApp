"""Measures false rejects under music and false accepts per hour, for the new model and a baseline.

    python scripts/evaluate.py --model work/models/hey_jarvis_music.onnx \
        --baseline /path/to/app/src/main/assets/livekit/wakeWords/hey_jarvis.onnx [--dsp]

False rejects: held-out voices (Kokoro British voices, never trained on) saying "hey jarvis" in
held-out far-field rooms, mixed with held-out music (MUSAN test split) at each `eval.snr_db`
(speech active power over music power, at the device), peak level -30..-6 dBFS, 16-bit. `--dsp`
also runs the simulated noise suppressor on the mix. The headline is 10 dB.
Real Portal clips (work/portal/holdout) are scored as recorded: they already went through the
device's DSP.
False accepts per hour: held-out music, TV-like audio and read speech (and Portal ambient
captures when present) streamed continuously, debounced by the app's 2 s cooldown; plus the
confusable phrases spoken by held-out voices.

Writes work/eval/report.md and report.json (report_dsp.* with --dsp). Every model is scored on identical audio.
"""

from __future__ import annotations

import json
from concurrent.futures import ProcessPoolExecutor
from pathlib import Path

import numpy as np

import dsp_sim
from common import SR, arg_parser, load_config, mix_at_snr, read_wav, wavs, work_paths

STEP = 1280
_MODELS: dict = {}


def _init(paths: dict[str, str]) -> None:
    from livekit.wakeword import WakeWordModel

    for name, p in paths.items():
        _MODELS[name] = WakeWordModel(models=[p])


def _clip_scores(x: np.ndarray) -> dict[str, float]:
    return {n: float(list(m.predict_clip(x).values())[0]) for n, m in _MODELS.items()}


def _stream_scores(x: np.ndarray) -> dict[str, np.ndarray]:
    out = {}
    for n, m in _MODELS.items():
        m.reset()
        k = len(x) // STEP
        out[n] = np.array([list(m.predict(x[i * STEP : (i + 1) * STEP]).values())[0] for i in range(k)],
                          np.float32)
    return out


def scene(clean: np.ndarray, snr: float | None, rir: np.ndarray, music: np.ndarray,
          rng: np.random.Generator, dsp: bool) -> np.ndarray:
    x = np.concatenate([np.zeros(SR, np.float32), clean, np.zeros(SR // 2, np.float32)])
    x = dsp_sim.reverberate(x, rir)
    if snr is not None:
        st = int(rng.integers(0, len(music) - len(x)))
        x = mix_at_snr(x, np.asarray(music[st : st + len(x)], np.float32), snr)
    if dsp:
        x = dsp_sim.ns_numpy(x, rng)
    x = x / (np.abs(x).max() + 1e-9) * 10 ** (rng.uniform(-30, -6) / 20)
    return np.round(x * 32767) / 32767


def _frr_job(args) -> tuple[str, float | None, dict[str, float]]:
    path, snr, seed, rirs_path, music_path, dsp = args
    rng = np.random.default_rng(seed)
    rirs = np.load(rirs_path, mmap_mode="r")
    music = np.load(music_path, mmap_mode="r")
    x = scene(read_wav(path), snr, np.asarray(rirs[int(rng.integers(len(rirs)))]), music, rng, dsp)
    return path, snr, _clip_scores(x)


def _plain_job(path: str) -> tuple[str, dict[str, float]]:
    return path, _clip_scores(read_wav(path))


def _fa_job(args) -> tuple[str, dict[str, np.ndarray]]:
    src, npy, start, n, seed, dsp = args
    rng = np.random.default_rng(seed)
    x = np.asarray(np.load(npy, mmap_mode="r")[start : start + n], np.float32)
    if dsp:
        x = dsp_sim.ns_numpy(x, rng)
    x = x / (np.abs(x).max() + 1e-9) * 10 ** (rng.uniform(-20, -6) / 20)
    return src, _stream_scores(np.round(x * 32767) / 32767)


def events(scores: np.ndarray, thr: float, debounce_s: float) -> int:
    t = np.flatnonzero(scores >= thr) * STEP / SR
    n, last = 0, -1e9
    for ti in t:
        if ti - last >= debounce_s:
            n, last = n + 1, ti
    return n


def table(rows: list[str], cols: list[float], cell) -> str:
    head = "| | " + " | ".join(f"{c:g}" for c in cols) + " |\n|---|" + "---|" * len(cols) + "\n"
    return head + "".join(f"| {r} | " + " | ".join(cell(r, c) for c in cols) + " |\n" for r in rows)


def main() -> None:
    ap = arg_parser(__doc__)
    ap.add_argument("--model", required=True, action="append", help="model(s) to score")
    ap.add_argument("--baseline", action="append", default=[], help="baseline model(s)")
    ap.add_argument("--dsp", action="store_true", help="simulated noise suppressor on test audio")
    ap.add_argument("--max-positives", type=int, default=400)
    a = ap.parse_args()
    cfg = load_config(a.config)
    paths = work_paths(cfg)
    e = cfg["eval"]
    ev = paths["eval"]
    models = {Path(p).stem + ("" if i == 0 else f"_{i}"): str(Path(p).resolve())
              for i, p in enumerate([*a.model, *a.baseline])}
    thresholds = e["thresholds"]
    rng = np.random.default_rng(cfg["seed"] + 7)
    pos = [str(p) for p in wavs(paths["tts"] / "eval" / "positive")]
    rng.shuffle(pos)
    pos = pos[: a.max_positives]
    if not pos:
        raise SystemExit("no held-out positives: run gen_tts.py")
    snrs = e["snr_db"]
    frr_jobs = [(p, s, int(rng.integers(1 << 31)), str(ev / "rirs.npy"), str(ev / "music.npy"), a.dsp)
                for p in pos for s in snrs]
    seg = 10 * 60 * SR
    fa_sources = {k: ev / f"{k}.npy" for k in ("music", "tv", "speech")}
    amb = paths["pools"] / "portal_ambient.npy"
    if amb.exists() and len(np.load(amb, mmap_mode="r")) > SR:
        fa_sources["portal_ambient"] = amb
    fa_jobs, hours = [], {}
    for src, npy in fa_sources.items():
        n = len(np.load(npy, mmap_mode="r"))
        hours[src] = n / SR / 3600
        fa_jobs += [(src, str(npy), s, min(seg, n - s), int(rng.integers(1 << 31)), a.dsp)
                    for s in range(0, n - SR, seg)]
    portal = [str(p) for p in wavs(paths["portal"] / "holdout")]
    adv = [str(p) for p in wavs(paths["tts"] / "eval" / "adversarial")]

    with ProcessPoolExecutor(e["workers"], initializer=_init, initargs=(models,)) as ex:
        frr = list(ex.map(_frr_job, frr_jobs, chunksize=8))
        portal_s = list(ex.map(_plain_job, portal))
        adv_s = list(ex.map(_plain_job, adv))
        fa = list(ex.map(_fa_job, fa_jobs))

    report: dict = {"models": models, "dsp_sim": a.dsp, "positives": len(pos),
                    "portal_holdout": len(portal), "fa_hours": hours, "per_model": {}}
    md = [f"# Wake word evaluation\n\nPositives: {len(pos)} held-out TTS clips, far-field held-out "
          f"rooms, held-out music{' + simulated NS' if a.dsp else ''}. Real Portal holdout clips: "
          f"{len(portal)}. False-accept audio: " + ", ".join(f"{k} {v:.1f} h" for k, v in hours.items()) + ".\n"]
    for name in models:
        r: dict = {}
        r["frr"] = {str(s): {str(t): float(np.mean([sc[name] < t for _, ss, sc in frr if ss == s]))
                             for t in thresholds} for s in snrs}
        fa_counts = {src: {str(t): 0 for t in thresholds} for src in fa_sources}
        for src, sc in fa:
            for t in thresholds:
                fa_counts[src][str(t)] += events(sc[name], t, e["debounce_s"])
        r["fa_per_hour"] = {src: {t: c / hours[src] for t, c in d.items()} for src, d in fa_counts.items()}
        tot_h = sum(hours.values())
        r["fa_per_hour_all"] = {str(t): sum(fa_counts[s][str(t)] for s in fa_sources) / tot_h for t in thresholds}
        r["confusable_accepts"] = {str(t): int(sum(sc[name] >= t for _, sc in adv_s)) for t in thresholds}
        if portal_s:
            ps = np.array([sc[name] for _, sc in portal_s])
            r["portal_detect"] = {str(t): float(np.mean(ps >= t)) for t in thresholds}
            r["portal_median_score"] = float(np.median(ps))
        ok = [t for t in thresholds if r["fa_per_hour_all"][str(t)] <= e["target_fa_per_hour"]]
        r["suggested_threshold"] = min(ok) if ok else None
        report["per_model"][name] = r

        md.append(f"\n## {name}\n")
        md.append(f"Suggested threshold (lowest with at most {e['target_fa_per_hour']} false accepts per hour "
                  f"overall): **{r['suggested_threshold']}**\n")
        md.append("\nFalse reject rate (%) by music SNR in dB (rows; None = no music) and threshold (columns):\n\n")
        md.append(table([str(s) for s in snrs], thresholds,
                        lambda row, t: f"{100 * r['frr'][row][str(t)]:.1f}"))
        md.append("\nFalse accepts per hour:\n\n")
        md.append(table([*fa_sources, "all"], thresholds,
                        lambda row, t: f"{(r['fa_per_hour'][row] if row != 'all' else r['fa_per_hour_all'])[str(t)]:.2f}"))
        md.append(f"\nConfusable phrases accepted (of {len(adv_s)}): " +
                  ", ".join(f"{t}: {r['confusable_accepts'][str(t)]}" for t in thresholds) + "\n")
        if portal_s:
            md.append(f"\nReal Portal holdout: median score {r['portal_median_score']:.2f}; detected (%): " +
                      ", ".join(f"{t}: {100 * r['portal_detect'][str(t)]:.0f}" for t in thresholds) + "\n")
    tag = "report_dsp" if a.dsp else "report"
    (ev / f"{tag}.json").write_text(json.dumps(report, indent=1))
    (ev / f"{tag}.md").write_text("".join(md))
    print("".join(md))


if __name__ == "__main__":
    main()
