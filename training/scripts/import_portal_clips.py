"""Imports real "hey jarvis" clips recorded on the Portal (see PORTAL_CLIPS.md).

    python scripts/import_portal_clips.py --src ~/portal_clips --speaker owner
    python scripts/import_portal_clips.py --src ~/portal_ambient --ambient

Takes the app's recordings (`ww_rec_<id>.pcm`: raw 16 kHz mono int16, 2 s before the detection
plus the request) or WAV files. For wake word clips it finds where "hey jarvis" ends with the
current model (first 80 ms step scoring >= 0.5; else 2.0 s, where the app's pre-roll ends) and
splits the clips into work/portal/train/ and work/portal/holdout/, with labels.json giving each
clip's wake word end. `--ambient` copies captures with no wake word in them (the device playing
music or TV) to work/portal/ambient/, which prepare_noise.py and evaluate.py pick up.

Clips are only of people who agreed to be recorded; the default speaker label is the owner.
"""

from __future__ import annotations

import json
import random
from pathlib import Path

import numpy as np

from common import SR, arg_parser, load_config, read_pcm16, read_wav, work_paths, write_wav

STEP = 1280


def wake_end(x: np.ndarray, model_path: str | None) -> tuple[int, float]:
    """(end sample, max score) of the wake word, from the reference model's first step >= 0.5."""
    if model_path:
        from livekit.wakeword import WakeWordModel

        m = WakeWordModel(models=[model_path])
        m.reset()
        best, end = 0.0, None
        for i in range(0, len(x) - STEP + 1, STEP):
            s = list(m.predict(x[i : i + STEP]).values())[0]
            best = max(best, s)
            if end is None and s >= 0.5:
                end = i + STEP
        if end is not None:
            return end, best
        return int(2.0 * SR), best
    return int(2.0 * SR), float("nan")


def main() -> None:
    ap = arg_parser(__doc__)
    ap.add_argument("--src", required=True, help="folder with ww_rec_*.pcm and/or *.wav")
    ap.add_argument("--speaker", default="owner", help="who is speaking (for the split)")
    ap.add_argument("--ambient", action="store_true", help="captures with no wake word")
    ap.add_argument("--reference-model", help="a LiveKit hey_jarvis.onnx to locate the wake word")
    a = ap.parse_args()
    cfg = load_config(a.config)
    paths = work_paths(cfg)
    src = sorted([*Path(a.src).expanduser().rglob("*.pcm"), *Path(a.src).expanduser().rglob("*.wav")])
    if not src:
        raise SystemExit(f"no .pcm or .wav files in {a.src}")

    def load(f: Path) -> np.ndarray:
        return read_pcm16(f) if f.suffix == ".pcm" else read_wav(f)

    if a.ambient:
        for f in src:
            write_wav(paths["portal"] / "ambient" / f"{f.stem}.wav", load(f))
        print(f"{len(src)} ambient captures -> {paths['portal'] / 'ambient'}")
        return

    rng = random.Random(cfg["seed"])
    rng.shuffle(src)
    p = cfg["portal"]
    n_hold = max(p["min_holdout"], round(len(src) * p["holdout_share"]))
    n_hold = min(n_hold, max(0, len(src) - 1))
    for split, files in (("holdout", src[:n_hold]), ("train", src[n_hold:])):
        d = paths["portal"] / split
        labels_path = d / "labels.json"
        labels = json.loads(labels_path.read_text()) if labels_path.exists() else {}
        for f in files:
            x = load(f)
            end, score = wake_end(x, a.reference_model)
            x = x[: min(len(x), end + SR)]  # keep 1 s after the wake word, drop the long request
            name = f"{a.speaker}_{f.stem}.wav"
            write_wav(d / name, x)
            labels[name] = {"end": end, "speaker": a.speaker, "reference_score": round(score, 3)}
        d.mkdir(parents=True, exist_ok=True)
        labels_path.write_text(json.dumps(labels, indent=1))
        print(f"{split}: {len(files)} clips -> {d}")
    print("Listen to a few: each should hold one 'hey jarvis' ending near its labeled end.")


if __name__ == "__main__":
    main()
