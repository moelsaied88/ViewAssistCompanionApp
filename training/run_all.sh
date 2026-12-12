#!/usr/bin/env bash
# The whole recipe, start to finish, on one machine with a CUDA GPU or Apple silicon.
# Free to run on your own hardware. On paid cloud compute, see hf_job.sh and the README first.
#
#   pip install -r requirements.txt      # Python 3.12 or 3.13
#   bash run_all.sh
#
# Optional environment:
#   CONFIG=config/hey_jarvis.yaml   recipe
#   PORTAL_CLIPS=/path              real "hey jarvis" recordings from the Portal (PORTAL_CLIPS.md)
#   PORTAL_AMBIENT=/path            Portal captures with music/TV and no wake word
#   BASELINE=/path/hey_jarvis.onnx  model to compare with (default: LiveKit's released one)
set -euo pipefail
cd "$(dirname "$0")"
CONFIG=${CONFIG:-config/hey_jarvis.yaml}
NAME=$(python -c "import yaml,sys; print(yaml.safe_load(open('$CONFIG'))['model_name'])")
mkdir -p work/downloads
t0=$SECONDS
stamp() { echo "== $1 ($(( (SECONDS - t0) / 60 )) min so far)"; }

stamp "environment";        python scripts/check_env.py
stamp "synthetic speech";   python scripts/gen_tts.py --config "$CONFIG"
if [ -n "${PORTAL_CLIPS:-}" ]; then
  stamp "Portal clips";     python scripts/import_portal_clips.py --config "$CONFIG" --src "$PORTAL_CLIPS"
fi
if [ -n "${PORTAL_AMBIENT:-}" ]; then
  stamp "Portal ambient";   python scripts/import_portal_clips.py --config "$CONFIG" --src "$PORTAL_AMBIENT" --ambient
fi
stamp "noise and rooms";    python scripts/prepare_noise.py --config "$CONFIG"
stamp "clip set";           python scripts/build_clipsets.py --config "$CONFIG"
stamp "train";              python scripts/train.py --config "$CONFIG"
if [ -z "${BASELINE:-}" ]; then
  BASELINE=work/downloads/hey_jarvis_livekit.onnx
  [ -f "$BASELINE" ] || curl -fsSL -o "$BASELINE" \
    https://github.com/livekit/livekit-wakeword/releases/latest/download/hey_jarvis.onnx
fi
stamp "evaluate";           python scripts/evaluate.py --config "$CONFIG" --model "work/models/$NAME.onnx" --baseline "$BASELINE"
stamp "evaluate (+NS sim)"; python scripts/evaluate.py --config "$CONFIG" --model "work/models/$NAME.onnx" --baseline "$BASELINE" --dsp
stamp "done: work/models/$NAME.onnx, work/eval/report.md, work/eval/report_dsp.md"
