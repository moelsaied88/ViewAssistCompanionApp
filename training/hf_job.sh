#!/usr/bin/env bash
# Runs run_all.sh as a Hugging Face Job on a GPU.
#
# THIS COSTS MONEY: Jobs are billed per minute while starting or running (about $0.80/h on
# l4x1, see README). Run it only after the owner has approved the flavor and the timeout.
# The timeout caps the bill: the job is stopped when it is reached.
#
# Needs: `hf auth login` (huggingface_hub CLI), a positive credit balance on the account, this
# branch pushed somewhere the job can clone, and a private model repo for the results.
#
#   REPO_URL=https://github.com/<you>/ViewAssistCompanionApp OUT_REPO=<you>/hey-jarvis-music \
#     FLAVOR=l4x1 TIMEOUT=3h bash hf_job.sh
#
# Check flavor names first: `hf jobs hardware`. Follow with `hf jobs logs <id>`;
# stop it early with `hf jobs cancel <id>`.
set -euo pipefail
: "${REPO_URL:?git URL the job clones}"
: "${OUT_REPO:?private Hugging Face model repo for the results}"
BRANCH=${BRANCH:-feature/wakeword-training}
FLAVOR=${FLAVOR:-l4x1}
TIMEOUT=${TIMEOUT:-3h}

hf jobs run --flavor "$FLAVOR" --timeout "$TIMEOUT" --secrets HF_TOKEN \
  ghcr.io/astral-sh/uv:python3.12-bookworm \
  bash -c "set -e
    git clone --depth 1 -b '$BRANCH' '$REPO_URL' repo && cd repo/training
    uv venv -p 3.12 .venv && . .venv/bin/activate
    uv pip install -r requirements.txt
    bash run_all.sh
    hf upload '$OUT_REPO' work/models models --repo-type model --private
    hf upload '$OUT_REPO' work/eval eval --repo-type model --private --include '*.md' --include '*.json'
    hf upload '$OUT_REPO' work/runs runs --repo-type model --private --include '*.json'"
