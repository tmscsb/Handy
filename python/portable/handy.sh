#!/usr/bin/env bash
# Runs Handy from this folder. Any options go to Handy:
#   ./handy.sh                       start the app
#   ./handy.sh --toggle-transcription
#   ./handy.sh transcribe memo.m4a --language en
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
[ -f "$HERE/python.txt" ] || { echo "Run ./setup.sh first." >&2; exit 1; }
PY="$(cat "$HERE/python.txt")"
case "$PY" in /*) ;; *) PY="$HERE/$PY" ;; esac
export HANDY_CONFIG_DIR="$HERE/data/config" HANDY_DATA_DIR="$HERE/data" HF_HOME="$HERE/data/huggingface"
export PYTHONNOUSERSITE=1 PYTHONPATH="$HERE/../src:$HERE/lib"
exec "$PY" -m handy "$@"
