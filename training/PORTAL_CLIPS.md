# Collecting real clips on the Portal

20 to 50 real "hey jarvis" recordings from the Portal itself are the most valuable data this
recipe can get: they carry the real microphone, the real Meta DSP and the real echo-cancelling
residual of the Portal's own music. They are used three ways:

1. **Fine-tuning:** about 70% go into training, each counted 10 times (`train.portal_oversample`).
2. **Evaluation:** about 30% (at least 8) are held out. `evaluate.py` reports each model's median
   score and detection rate on them, which is the closest offline stand-in for the field problem.
3. **Threshold choice:** with the false-accept numbers, they show which threshold to set.

openWakeWord's custom verifier models are not an option here: they are logistic regressions on
openWakeWord's own embeddings, so they only work behind openWakeWord models, and the app has no
verifier stage for any engine. Fine-tuning gets the same benefit for the LiveKit model.

## Whose voice

Record the owner's own voice by default. Record anyone else only after they agree, and for a
child only on the parent's decision. Label each clip with who speaks (`--speaker`), so clips can be
removed later. Keep the clips private: they stay on the training machine. A cloud run that should
use them has to upload them (for example to a private Hugging Face dataset), so decide that first.

## What the app already offers (test build)

Checked in the code of the `livekit-wakeword` branch:

- **Wake word recordings.** In the test build (package `com.msp1974.vacompanion.mictest`), the
  diagnostics overlay has a recording toggle (`toggleRecording`, setting
  `recordingWakewordEnabled`, off by default and not kept across restarts). While it is on, each
  detection saves `cache/audioLogs/ww_rec_<event id>.pcm`: raw 16-bit little-endian PCM, 16 kHz
  mono, from 2 s before the detection to the end of the request (`AudioPipelineRecorder`). The
  audio is exactly what the wake word engine sees: after Meta's DSP, WebRTC AEC3/NS/AGC2 and the
  mic gain. Only the last **15** are kept, and each can be played back from the overlay's audio log.
- **Send wake word audio** (`send_wake_word_audio`, on by default in the test build) sends the
  wake word's pre-roll to Home Assistant with the request. Home Assistant can keep that audio if
  its `assist_pipeline: debug_recording_dir:` option is set (a Home Assistant feature, not checked
  here).
- **Mic report** (`MicReport`) only writes microphone details and levels to logcat; it saves no audio.

Gaps: only wake words that *fired* are saved, so misses are not; the cap of 15 means pulling often;
and there is no continuous capture for music/TV with no wake word in it.

## Protocol (about 45 minutes, one person)

1. Install the test build and turn on recording in the diagnostics overlay.
2. For the sessions, set the LiveKit threshold to **0.5** in Home Assistant (its calibrated point),
   so soft and far utterances that score under 0.85 are still saved. Put it back afterwards.
3. Say "hey jarvis" in a normal voice, wait for the response to finish, repeat. Pull the clips after
   every 12 utterances (step 4), since only 15 are kept.

   | Session | Background | Distance and position | Clips |
   |---|---|---|---|
   | A | Quiet | 1 m, 2.5 m, 4 m, facing the Portal | 6 |
   | B | Portal playing music at the usual volume | 1.5 m, 3 m, 5 m; facing and side-on | 12 |
   | C | Portal playing music, louder than usual | 2 m, 4 m | 6 |
   | D | TV playing in the room (Portal silent) | 2 m, 4 m | 6 |
   | E | Kitchen or other everyday noise | anywhere | 4 |

4. Pull and clear (USB debugging on, run from a computer):

   ```bash
   adb exec-out run-as com.msp1974.vacompanion.mictest \
     sh -c 'cd cache/audioLogs && tar cf - ww_rec_*.pcm' > session_B1.tar
   adb shell run-as com.msp1974.vacompanion.mictest sh -c 'rm cache/audioLogs/ww_rec_*.pcm'
   mkdir -p portal_clips/B1 && tar xf session_B1.tar -C portal_clips/B1
   ```

   `run-as` works because the test build is a debuggable debug build.
5. Listen to each clip; delete any without a clear "hey jarvis" in it.
6. Import (finds where the wake word ends with the current model, splits train/holdout):

   ```bash
   python scripts/import_portal_clips.py --src portal_clips --speaker owner \
     --reference-model /path/to/hey_jarvis.onnx
   ```

## Ambient captures (music/TV with no wake word)

Real recordings of the Portal playing music, with no one saying the wake word, show the true
echo-cancelling residual. `import_portal_clips.py --ambient` puts them in the training noise pool
(`noise.mix.portal_ambient`, replacing part of the simulated residual) and in the false-accept test.

- **Without app changes:** with recording on and the threshold at about 0.3, let the Portal play
  music for 30 to 60 minutes with nobody talking. Every false trigger saves a clip (2 s before it
  plus the request that follows): real false accepts, the most useful negatives there are. Each
  trigger also starts a Home Assistant request.
- **Better, needs a small test-build change (not made):** a "capture microphone" switch that
  writes the processed mic stream to 10-minute WAV files in the app's files folder while on, to
  record 30 to 60 minutes of music and 30 minutes of TV.
