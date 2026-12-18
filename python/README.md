# Handy (Python port)

A Python port of [Handy](https://github.com/cjpais/Handy), the free, offline
speech-to-text app: press a shortcut, speak, and the text is pasted into
whatever app has focus.

The original is a Tauri app (Rust + React). This port is pure Python:

| Original (Rust/TS)                         | Python                                      |
| ------------------------------------------ | ------------------------------------------- |
| `transcribe-cpp` (GGUF Whisper/Parakeet)   | `faster-whisper` (CTranslate2 Whisper)      |
| Silero VAD in the recorder                 | Silero VAD inside faster-whisper            |
| `handy-recorder` / cpal                    | `sounddevice`                               |
| `rdev` / `handy-keys` shortcuts            | `pynput` (+ CLI/signals for Wayland)        |
| `enigo` + wtype/ydotool/xdotool paste      | `pynput` + the same Linux tools             |
| React settings UI, overlay, Tauri tray     | PySide6 (Qt)                                |
| rusqlite history                           | `sqlite3` (same schema)                     |

## Portable (no install, no admin)

Everything lives in one folder: Python libraries in `portable/lib`, settings,
history and models in `portable/data`. Nothing is installed, the registry and
your user profile are untouched, and no `.exe` of Handy's own is involved; the
app runs as `python -m handy`.

**Windows**

1. Download this folder (for example the repository zip from GitHub) and unzip it.
2. Double-click `portable\Setup.cmd`. It uses the Python already on the PC (the
   `py` launcher or `python` on PATH, 3.10–3.13, 64-bit). With none, it offers
   to download the official portable ("embeddable") Python from python.org into
   `portable\runtime`; nothing gets installed.
   - `Setup.cmd -DownloadPython` always keeps Python inside the folder.
   - `Setup.cmd -ProxyUrl http://proxy:8080` for a company proxy.
   - `Setup.cmd -Python C:\path\to\python.exe` to pick one yourself.
3. Double-click `portable\Handy.cmd` to start it. `handy-cli.cmd` is the
   command line (`handy-cli.cmd models list`, `handy-cli.cmd --debug`).

The `.cmd` files only call `powershell -ExecutionPolicy Bypass` for this one
script, which needs no admin rights and changes no policy.

To carry it to a PC without internet access, or one where pip is blocked:
run `Setup.cmd -DownloadPython` on a PC that has internet, then
`Make-Zip.cmd` (add `-IncludeModels` to bring your downloaded models and settings).
Unzip the result anywhere and double-click `Handy\portable\Handy.cmd`.

**Linux / macOS**

```bash
cd python/portable
./setup.sh        # uses python3.10–3.13 from PATH, or fetches a portable one with uv
./handy.sh        # start; ./handy.sh transcribe memo.m4a works too
```

## Install (developer setup)

Python 3.10–3.13. On Linux you also need PortAudio (`libportaudio2`) and, for
pasting, `wl-clipboard` (Wayland) or `xclip` (X11); `wtype`/`ydotool`/`xdotool`
are used when present.

```bash
cd python
uv venv -p 3.12 && uv pip install -e .
```

## Use

```bash
handy                          # start the app (tray + settings window)
handy models list              # see models
handy models download small    # download one from the CLI
handy transcribe memo.m4a      # headless: print a file's transcript
handy transcribe memo.m4a --language en --language hu   # only consider these languages
handy --toggle-transcription   # toggle recording on the running instance
handy --cancel
```

On first run the settings window opens on **Models**; download one (Whisper
Small is a good default). Then press the shortcut (default `Ctrl+Alt+Space` on
Linux, `Ctrl+Space` on Windows, `Option+Space` on macOS), speak, and release.

Activation modes match Handy: **hold or toggle** (hold = push-to-talk, tap =
stays on until next press), **toggle**, **push to talk**. `Esc` cancels.

## Platform notes

**Windows:** works out of the box (`pip`/`uv` install the PortAudio, Qt and
pycaw wheels). Pasting uses Ctrl+V through the Qt clipboard; output muting uses
pycaw. CUDA is used if its runtime DLLs (cuBLAS 12, cuDNN 9) are installed;
otherwise Handy falls back to CPU automatically.

**macOS:** the default shortcut is Option+Space and pasting uses Cmd+V. With the
tray on, Handy lives in the menu bar only (no Dock icon). On first run macOS
asks for **Accessibility**. Also allow **Input Monitoring** and
**Microphone** for the app that runs Handy (Terminal, iTerm, or your Python),
in System Settings → Privacy & Security, then restart Handy.

**Linux / X11:** shortcuts and typing work via pynput; `xclip` is used for the
clipboard.

**Linux / Wayland:** apps can't see global keys through the compositor, so
Handy reads keyboards from `/dev/input` (evdev). Add yourself to the `input`
group once:

```bash
sudo usermod -aG input $USER   # then log out and back in
```

Alternatively bind `handy --toggle-transcription` to a key in your compositor,
or send `SIGUSR2` (`pkill -USR2 -f handy`), the same signal Handy uses. Install
`wl-clipboard` plus one of `wtype` (wlroots), `kwtype` (KDE), `dotool` or
`ydotool` (GNOME) for pasting. The overlay runs through XWayland so it can
position itself (`HANDY_NATIVE_WAYLAND=1` to opt out).

Force a shortcut backend with `HANDY_HOTKEY_BACKEND=evdev|pynput`.

## What's ported

Shortcuts and activation modes, recording, VAD, transcription with
preferred languages (tick the languages you speak in Settings → General;
Whisper then only picks among those) and translate-to-English, model catalog/download/delete/auto-unload,
custom-word fuzzy correction and filler-word removal (line-for-line ports of
`text.rs`), paste methods (clipboard combos, direct typing, external script, auto-submit,
clipboard restore), feedback sounds, mute-while-recording, history with
retention policies, recording overlay, tray, single instance + remote-control
flags.

Removed on purpose: LLM post-processing. Everything runs locally; the only
network access is downloading models.

Not ported (yet): Parakeet/Moonshine/SenseVoice and other non-Whisper models,
live streaming transcription, Apple Intelligence, Chinese script conversion,
onboarding screens, i18n, auto-update, portable mode, secure-input detection.

## Tests

```bash
uv pip install -e '.[dev]' && pytest
```
