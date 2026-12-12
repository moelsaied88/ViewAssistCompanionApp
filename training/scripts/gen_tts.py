"""Generates synthetic "hey jarvis" clips and close-sounding negatives with several TTS engines.

    python scripts/gen_tts.py                 # Piper + Kokoro, as enabled in the config
    python scripts/gen_tts.py --only piper
    python scripts/gen_tts.py --only livekit  # LiveKit Inference TTS (needs credentials; spends credit)

Output: work/tts/<train|eval>/<positive|adversarial>/<engine>/*.wav, 16 kHz mono.
Kokoro's British voices are held out for evaluation, so the test speakers come from an engine
and voices the model never trained on.
"""

from __future__ import annotations

import hashlib
import itertools
import random
import shutil
import subprocess
import sys
import urllib.request
from pathlib import Path

import numpy as np

from common import SR, arg_parser, load_config, read_wav, resample, wavs, work_paths, write_wav


def piper(cfg: dict, paths: dict[str, Path]) -> None:
    p = cfg["tts"]["piper"]
    gen = paths["downloads"] / "en_US-libritts_r-medium.pt"
    if not gen.exists():
        print(f"downloading the Piper generator to {gen}")
        urllib.request.urlretrieve(p["generator_url"], gen)
    raw = paths["downloads"] / "piper_raw"

    def run(text: str, n: int, out: Path) -> None:
        # one stem per exact text ("hey jarvis." and "hey jarvis" must not share one)
        stem = "".join(c if c.isalnum() else "_" for c in text).strip("_") + "_" + \
            hashlib.md5(text.encode()).hexdigest()[:6]
        if len(list(out.glob(f"{stem}_*.wav"))) >= n:
            return
        tmp = raw / out.relative_to(paths["tts"]) / stem
        shutil.rmtree(tmp, ignore_errors=True)
        cmd = [sys.executable, "-m", "piper_sample_generator", text, "--model", str(gen),
               "--max-samples", str(n), "--batch-size", str(p["batch_size"]),
               "--max-speakers", str(p["max_speakers"]), "--output-dir", str(tmp),
               "--length-scales", *map(str, p["length_scales"]),
               "--noise-scales", *map(str, p["noise_scales"]),
               "--noise-scale-ws", *map(str, p["noise_scale_ws"]),
               "--slerp-weights", *map(str, p["slerp_weights"])]
        subprocess.run(cmd, check=True)
        for i, f in enumerate(sorted(tmp.glob("*.wav"))):
            write_wav(out / f"{stem}_{i:05d}.wav", read_wav(f))

    texts = p["texts"]
    per_text = -(-p["positives"] // len(texts))
    for t in texts:
        run(t, per_text, paths["tts"] / "train" / "positive" / "piper")
    for phrase in cfg["adversarial_phrases"]:
        run(phrase, p["adversarial_per_phrase"], paths["tts"] / "train" / "adversarial" / "piper")


def kokoro(cfg: dict, paths: dict[str, Path]) -> None:
    from kokoro import KPipeline

    k = cfg["tts"]["kokoro"]
    rng = random.Random(cfg["seed"])
    pipes: dict[str, KPipeline] = {}

    def say(text: str, voice: str, speed: float) -> np.ndarray:
        lang = voice.split(",")[0][0]  # a = American, b = British
        if lang not in pipes:
            pipes[lang] = KPipeline(lang_code=lang)
        chunks = [np.asarray(a.cpu() if hasattr(a, "cpu") else a, np.float32)
                  for _, _, a in pipes[lang](text, voice=voice, speed=speed) if a is not None]
        return resample(np.concatenate(chunks), 24000, SR) if chunks else np.zeros(0, np.float32)

    texts = cfg["tts"]["piper"]["texts"]

    def batch(voices: list[str], n_each: int, out: Path, phrases: list[str]) -> None:
        for v in voices:
            for i in range(n_each):
                f = out / f"{v.replace(',', '+')}_{i:04d}.wav"
                if f.exists():
                    continue
                x = say(rng.choice(phrases), v, rng.choice(k["speeds"]))
                if len(x) > SR // 4:
                    write_wav(f, x)

    pos_tr = paths["tts"] / "train" / "positive" / "kokoro"
    batch(k["train_voices"], k["per_voice"], pos_tr, texts)
    pairs = list(itertools.combinations(k["train_voices"], 2))
    rng.shuffle(pairs)
    try:  # Kokoro averages comma-separated voices
        batch([f"{a},{b}" for a, b in pairs[: max(1, k["blends"] // 4)]], 4, pos_tr, texts)
    except Exception as e:  # noqa: BLE001
        print(f"kokoro voice blends skipped: {e}")
    batch(k["eval_voices"], k["per_voice"], paths["tts"] / "eval" / "positive" / "kokoro", texts)
    adv = paths["tts"] / "train" / "adversarial" / "kokoro"
    for phrase in cfg["adversarial_phrases"]:
        for i in range(k["adversarial_per_phrase"]):
            v = rng.choice(k["train_voices"])
            f = adv / f"{phrase.replace(' ', '_')}_{i:04d}.wav"
            if not f.exists():
                write_wav(f, say(phrase, v, rng.choice(k["speeds"])))
    # evaluation negatives with held-out voices: the confusables the model must reject
    adv_ev = paths["tts"] / "eval" / "adversarial" / "kokoro"
    for phrase in cfg["adversarial_phrases"]:
        for v in k["eval_voices"][:4]:
            f = adv_ev / f"{phrase.replace(' ', '_')}_{v}.wav"
            if not f.exists():
                write_wav(f, say(phrase, v, 1.0))


def livekit_config(cfg: dict, paths: dict[str, Path]):
    from livekit.wakeword_train import WakeWordConfig

    m = float(cfg["tts"]["livekit_tts"].get("clips", 1.0))
    return WakeWordConfig(
        wakeword=cfg["wakeword"], model_name=cfg["model_name"], language=cfg.get("language", "en"),
        output_dir=paths["models"], data_dir=cfg["work"] / "livekit_data",
        n_positive=round(500 * m), n_confusable=round(500 * m), n_sentence=round(150 * m),
    )


def livekit(cfg: dict, paths: dict[str, Path]) -> None:
    """LiveKit's own speech generator (paid LiveKit Inference TTS). Writes bench datasets that
    train.py merges in, and the held-out bench test set `livekit-wakeword eval` scores on."""
    from livekit.wakeword_train import run_setup

    run_setup(livekit_config(cfg, paths), eval=True)


def main() -> None:
    ap = arg_parser(__doc__)
    ap.add_argument("--only", choices=["piper", "kokoro", "livekit"])
    a = ap.parse_args()
    cfg = load_config(a.config)
    paths = work_paths(cfg)
    t = cfg["tts"]
    if a.only in (None, "piper") and t["piper"]["enabled"]:
        piper(cfg, paths)
    if a.only in (None, "kokoro") and t["kokoro"]["enabled"]:
        kokoro(cfg, paths)
    if a.only == "livekit" or (a.only is None and t["livekit_tts"]["enabled"]):
        livekit(cfg, paths)
    for split in ("train", "eval"):
        for kind in ("positive", "adversarial"):
            print(f"{split}/{kind}: {len(wavs(paths['tts'] / split / kind))} clips")


if __name__ == "__main__":
    main()
