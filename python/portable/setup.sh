#!/usr/bin/env bash
# Sets Handy up inside this folder (Linux/macOS): no root, nothing outside this folder.
# Uses a Python 3.10-3.13 from PATH; if there is none and `uv` is installed, uv puts a
# portable Python into runtime/.   Usage: ./setup.sh [--python /path/to/python3]
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
PROJECT="$(dirname "$HERE")"
LIB="$HERE/lib"

ok() { "$1" -c 'import sys; sys.exit(not ((3,10) <= sys.version_info[:2] <= (3,13)))' 2>/dev/null; }

PY=""
if [ "${1:-}" = "--python" ]; then PY="$2"; fi
if [ -z "$PY" ]; then
  for c in "$HERE"/runtime/*/bin/python3 python3.12 python3.13 python3.11 python3.10 python3; do
    if command -v "$c" >/dev/null 2>&1 && ok "$c"; then PY="$(command -v "$c")"; break; fi
  done
fi
if [ -z "$PY" ]; then
  if command -v uv >/dev/null 2>&1; then
    echo "==> No Python 3.10-3.13 found; fetching a portable Python 3.12 into runtime/ with uv"
    UV_PYTHON_INSTALL_DIR="$HERE/runtime" uv python install 3.12
    PY="$(ls "$HERE"/runtime/*/bin/python3 | head -1)"
  else
    echo "No Python 3.10-3.13 found. Install one, or install uv (https://docs.astral.sh/uv/)." >&2
    exit 1
  fi
fi
ok "$PY" || { echo "$PY is not Python 3.10-3.13" >&2; exit 1; }
echo "==> Using $("$PY" --version) at $PY"

if ! "$PY" -m pip --version >/dev/null 2>&1; then
  if command -v uv >/dev/null 2>&1; then PIP=(uv pip install --python "$PY" --target "$LIB")
  else echo "This Python has no pip; install python3-pip or uv." >&2; exit 1; fi
else
  PIP=("$PY" -m pip install --target "$LIB" --disable-pip-version-check --no-warn-script-location)
fi

echo "==> Installing Handy's libraries into lib/"
rm -rf "$LIB"
"${PIP[@]}" -r "$HERE/requirements.txt"
rm -rf "$LIB"/bin   # Handy itself runs straight from ../src

case "$PY" in "$HERE"/*) echo "${PY#"$HERE"/}" > "$HERE/python.txt" ;; *) echo "$PY" > "$HERE/python.txt" ;; esac

PYTHONPATH="$PROJECT/src:$LIB" "$PY" -c "import faster_whisper, PySide6, sounddevice, pynput, handy; print('==> Import check ok')"
echo "==> Done. Start Handy with ./handy.sh   (settings and models stay in $HERE/data)"
