# "Hey Jarvis" that holds up under music and TV

A training recipe for a custom LiveKit WakeWord model for the app's `livekit` engine. The goal is
fewer false rejects when someone says "hey jarvis" from across the room while the Portal plays
music or a TV is on, without more false accepts.

Nothing here has been run yet. The cost and time figures below are estimates (see
[What is verified](#what-is-verified-and-what-is-estimated)).

## Why the LiveKit format, not microWakeWord

The app runs three engines (`wakeword/`): LiveKit (stateful streaming ONNX, `livekit/`),
microWakeWord (TFLite + the native micro frontend) and openWakeWord. This recipe trains a
**LiveKit standard model**:

- **It drops in.** The trainer exports the `livekit-wakeword-v2` streaming format, the same as the
  bundled `hey_jarvis.onnx` (its metadata says `format: livekit-wakeword-v2`): input `chunk`
  (1, 1280) plus state tensors, output `score` plus `<state>_out`. That is exactly what
  `OnnxLiveKitSession` and `LiveKitWakeWordStream` run. No app code changes.
- **It is the stronger detector.** On LiveKit's benchmark (TV, music, podcasts, rooms, codecs),
  LiveKit's standard models detected about 89% of wake words at 0.5 false alarms per hour; its
  micro model 78%, openWakeWord 46% and microWakeWord 0% at that operating point. LiveKit's own
  `hey_jarvis.onnx` scores 0.914 against 0.716 for its micro version. LiveKit ran that benchmark
  and its TTS, so treat the gap as indicative, but it is large.
- **It needs far less data and compute.** The trainer fine-tunes a pretrained encoder: LiveKit's
  "hey livekit" model took 5 minutes of training on one GPU from about 1,000 generated clips.
  microWakeWord's scaled-up recipe uses 25,000 samples, 40,000 steps and 21 to 35 GB of downloads.
- **The Portal does not need a micro model.** microWakeWord exists for ESP32 microcontrollers.
  The standard model costs about 1 ms of one CPU core per 80 ms step, which the Portal's phone-class
  CPU already runs today.

What the stock LiveKit trainer lacks for our problem: its noise pool is MUSAN noise plus DNS
noise with **no music**, its rooms are the 270 MIT impulse responses (mostly small rooms), RIRs are
applied to half the clips, SNRs are uniform over -5 to 25 dB, and speech generation requires
LiveKit Cloud. `scripts/train.py` fills those gaps from outside the package (it patches the
trainer's data hooks in its own process; nothing installed is edited).

## The recipe

| Part | What | Where |
|---|---|---|
| Positives | Piper LibriTTS-R generator, 800 voices, 3,000 clips, varied speed/noise/blends; Kokoro-82M, 19 American voices + blends, ~1,000 clips; optional LiveKit Inference TTS; real Portal clips x10 | `gen_tts.py`, `import_portal_clips.py` |
| Held-out positives | Kokoro's 8 British voices (engine and voices unseen in training); Portal holdout clips | `gen_tts.py` |
| Negatives | 16 close-sounding phrases from both engines (not "jarvis" alone: see the config), LiveKit's streamed multilingual speech (LibriSpeech, FLEURS, Common Voice), party babble, noise-only rows | config `adversarial_phrases`, trainer |
| Noise pool (12 h) | 40% music (MUSAN + FMA, half reverberated), 20% TV-like (People's Speech over music beds), 15% simulated residual of the Portal's own playback after AEC, 25% LiveKit's default; real Portal ambient captures when present | `prepare_noise.py`, `dsp_sim.py` |
| SNR | per row: 60% 0-10 dB, 10% -5-0, 20% 10-20, 10% 20-30 (Amazon's 1808.00563 used 0-40 dB SIR music/TV and cut false rejects during playback by 40-47%) | `noise.snr_buckets` |
| Rooms | RIR on 85% of positives (LiveKit: 50%); 60% simulated far-field (talker 1.5-5 m, RT60 0.25-0.9 s, device by a wall), 20% real (OpenSLR 28), 20% MIT | `rir`, `dsp_sim.simulate_rirs` |
| Device path | simulated noise suppressor (spectral subtraction, random strength and floor) on 50% of rows; level -32 to -3 dBFS as after AGC2; LiveKit's codec, EQ, band-limit, high-pass and quantization stay on | `dsp_sim`, `dsp_sim.ns_torch` |
| Training | livekit-wakeword 2.1.4, standard encoder, 8,000 steps (default 5,000), batch 256, top 2 encoder blocks fine-tuned, EMA, party scenes 30% | `train.py` |
| Calibration | on the same music-heavy mix: score 0.5 = 0.5 false alarms per hour | `train.py` |
| Evaluation | false rejects at clean/20/10/5/0 dB held-out music in held-out far-field rooms (headline: 10 dB), with and without the NS simulation; false accepts per hour on 6 h music, 3 h TV-like, 3 h read speech, Portal ambient; held-out confusables; Portal holdout; same audio for the new model and the baseline | `evaluate.py` |

Train and test never share music tracks (MUSAN `other` vs `test` split), speech shards, rooms
(different simulation seed; OpenSLR 28 shards 0, 3 and 7 skipped because LiveKit's bench tests on
them) or voices.

## Run it

```bash
cd training
python3.12 -m venv .venv && . .venv/bin/activate
pip install -r requirements.txt
python scripts/check_env.py          # accelerator, cores, RAM, disk, network
bash run_all.sh                      # PORTAL_CLIPS=... PORTAL_AMBIENT=... to include real audio
```

Or step by step: `gen_tts.py`, `import_portal_clips.py`, `prepare_noise.py`, `build_clipsets.py`,
`train.py`, `evaluate.py`. Each is restartable and skips work already done. Everything lands in
`work/` (about 15 GB with the Hugging Face cache).

The model is `work/models/hey_jarvis_music.onnx`; the reports are `work/eval/report.md` and
`report_dsp.md`. Ship it only if, against the baseline, false rejects at 10 dB are clearly lower
and false accepts per hour are no higher at the thresholds you would use.

## Put it in the app

- Through Home Assistant: deliver it as a custom wake word; the app stores it at
  `custom/wakewords/livekit/hey_jarvis_music.onnx` (`LiveKitCustomProvider`) and lists it as
  "Hey Jarvis Music".
- Or bundle it in `app/src/main/assets/livekit/wakeWords/` (on the `livekit-wakeword` branch).
- Threshold: start at the report's suggested threshold, not 0.85. Scores are calibrated so 0.5
  means about 0.5 false alarms per hour on music-heavy audio. The current field setting of 0.85
  is well above the calibrated point and is itself part of why far speech (about 0.88) is
  marginal. Running `evaluate.py` with only the baseline shows what a lower threshold alone would
  give, at no cost.

## Where to run it and what it costs

Times are for the whole recipe: installs, about 8 GB of one-time downloads, speech generation,
noise and room preparation, training, calibration and both evaluations.

| Option | Hardware | Estimated time | Cost |
|---|---|---|---|
| This cloud container | 4 vCPU Xeon 2.1 GHz, 15 GB RAM, 30 GB free disk, **no GPU**; its proxy blocks huggingface.co and download.pytorch.org | Cannot run: the datasets and the trainer's streamed speech come from huggingface.co. With the network opened, CPU training is roughly 1 to 2 days | $0 |
| Hugging Face Jobs, `l4x1` (recommended) | 1x L4 24 GB, 8 vCPU, 30 GB | 1.25 to 2 h (training about 30 to 40 min) | $0.80/h: **about $1.00 to $1.60**; a 3 h timeout caps it at $2.40 |
| Hugging Face Jobs, `a10g-large` | 1x A10G 24 GB, 12 vCPU, 46 GB | 1.2 to 1.7 h | $1.50/h: about $1.80 to $2.50 |
| Hugging Face Jobs, `rtx-pro-6000` | 96 GB, 23 vCPU | 0.7 to 1 h (training about 10 min) | $2.75/h: about $2.00 to $2.75 |
| Hugging Face Jobs, `t4-medium` | 1x T4 16 GB, 8 vCPU | 2.25 to 3.5 h | $0.60/h: about $1.35 to $2.10 (slowest) |
| Mac Studio (Apple silicon) | MPS GPU | 1.5 to 2.5 h (training 15 to 55 min depending on the chip) | $0 |

Hugging Face prices and flavor names are from its Jobs docs (billed per minute while starting or
running; needs a positive credit balance, which PRO monthly credits count toward). The docs listed
`l4x1` availability as "low" (a job may wait for hardware); `hf jobs hardware` shows it now. `hf_job.sh` submits the
run; it needs the branch pushed where the job can clone it and a private model repo for the
results. Real Portal clips would have to be uploaded for a cloud run; on the Mac they stay local.

Optional LiveKit Inference TTS (`tts.livekit_tts.enabled`): about 2,800 clips (1,650 training,
1,150 test), roughly 60,000 to 90,000 characters, at $15 to $50 per million characters on the
free Build plan: about $1 to $4.50. The Build plan includes $2.50 of inference credit. Off by
default; Piper and Kokoro are free.

The Mac Studio: the trainer uses MPS when CUDA is absent (`loop.default_device`), and the Piper
generator moves to MPS too. LiveKit reports 36 minutes for a standard model (5,000 steps) on an
M4 Pro (20 GPU cores), about 0.4 s per step; a Max or Ultra chip has 1.5 to 4 times the GPU
cores. Set `tts.piper.batch_size` to 8-16 there. macOS starts data-loader workers by spawning;
the patches in `train.py` live in the main process only, which is where the trainer calls them.

## What is verified and what is estimated

Verified by reading code or running it:

- App: engines, the LiveKit model format and loading path, the custom-model folder, the
  recording feature and what audio it holds (see `PORTAL_CLIPS.md`).
- livekit-wakeword 2.1.4 (main at 2026-12-08): data sources, augmentation, training loop,
  calibration, export, MPS support, the clip-set cache `build_clipsets.py` writes.
- Piper generator flags and MPS support; Kokoro voice names; the Hugging Face dataset files named
  in the config (listed on the Hub).
- This container's hardware and its blocked hosts.
- The numpy parts of these scripts (speech span, SNR mixing, RIR simulation, AEC-residual and NS
  simulation, clip-set packing, noise/RIR pool mixing, false-accept counting) ran on synthetic
  audio. The torch parts (`ns_torch`, the augment wrapper) and the full pipeline have not run:
  no GPU or Hugging Face access here.

Estimated: every time and cost above (from LiveKit's published timings scaled by GPU class),
LiveKit TTS character counts, and how much the recipe will help. The AEC-residual and noise
suppressor simulations are approximations of Meta's DSP; real Portal ambient captures replace
them where available.
