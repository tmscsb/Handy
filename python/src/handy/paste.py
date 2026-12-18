"""Deliver text to the focused app. Port of clipboard.rs / input.rs.

Methods: clipboard + Ctrl+V / Shift+Insert / Ctrl+Shift+V, direct typing,
external script, or none. On Linux the wtype/kwtype/dotool/ydotool/xdotool
tools are used (Wayland can't be driven through pynput); elsewhere pynput.
Call from a worker thread: it sleeps between steps.
"""

from __future__ import annotations

import logging
import os
import shutil
import subprocess
import sys
import time

from .settings import AppSettings

log = logging.getLogger(__name__)

IS_LINUX = sys.platform.startswith("linux")
IS_MAC = sys.platform == "darwin"


def is_wayland() -> bool:
    return IS_LINUX and (os.environ.get("XDG_SESSION_TYPE") == "wayland" or bool(os.environ.get("WAYLAND_DISPLAY")))


def _has(tool: str) -> bool:
    return shutil.which(tool) is not None


def available_typing_tools() -> list[str]:
    if not IS_LINUX:
        return ["auto"]
    return ["auto"] + [t for t in ("wtype", "kwtype", "dotool", "ydotool", "xdotool") if _has(t)]


def _env_for(tool: str) -> dict[str, str] | None:
    """ydotool talks to ydotoold over a socket; find the per-user one if unset."""
    if tool != "ydotool" or os.environ.get("YDOTOOL_SOCKET"):
        return None
    runtime = os.environ.get("XDG_RUNTIME_DIR")
    if runtime and os.path.exists(os.path.join(runtime, ".ydotool_socket")):
        return {**os.environ, "YDOTOOL_SOCKET": os.path.join(runtime, ".ydotool_socket")}
    return None


def _run(args: list[str], input_text: str | None = None) -> None:
    r = subprocess.run(args, input=input_text, text=True, capture_output=True, timeout=10, env=_env_for(args[0]))
    if r.returncode != 0:
        raise RuntimeError(f"{args[0]} failed: {r.stderr.strip()}")


# ---------------------------------------------------------------- clipboard


class Clipboard:
    """System clipboard via platform tools, falling back to Qt if a getter/setter is injected."""

    qt_get = None  # set by the app: callable() -> str
    qt_set = None  # callable(str) -> None

    @classmethod
    def get(cls) -> str | None:
        try:
            if IS_MAC:
                return subprocess.run(["pbpaste"], capture_output=True, text=True, timeout=3).stdout
            if is_wayland() and _has("wl-paste"):
                return subprocess.run(["wl-paste", "-n"], capture_output=True, text=True, timeout=3).stdout
            if IS_LINUX and _has("xclip"):
                return subprocess.run(["xclip", "-selection", "clipboard", "-o"], capture_output=True, text=True, timeout=3).stdout
        except Exception:
            log.debug("clipboard read failed", exc_info=True)
        return cls.qt_get() if cls.qt_get else None

    @classmethod
    def set(cls, text: str) -> None:
        if IS_MAC:
            return _run(["pbcopy"], text)
        if is_wayland() and _has("wl-copy"):
            # wl-copy forks a daemon that keeps the selection; don't wait on its stdio.
            subprocess.run(["wl-copy", "--", text], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=5, check=True)
            return
        if IS_LINUX and _has("xclip"):
            p = subprocess.Popen(["xclip", "-selection", "clipboard"], stdin=subprocess.PIPE, text=True,
                                 stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            p.communicate(text, timeout=5)
            return
        if cls.qt_set:
            return cls.qt_set(text)
        raise RuntimeError("No clipboard backend available (install wl-clipboard or xclip)")


# ---------------------------------------------------------------- key combos

_COMBOS = {
    "ctrl_v": (("ctrl",), "v"),
    "shift_insert": (("shift",), "insert"),
    "ctrl_shift_v": (("ctrl", "shift"), "v"),
}
_YDOTOOL_RAW = {
    "ctrl_v": ["29:1", "47:1", "47:0", "29:0"],
    "ctrl_shift_v": ["29:1", "42:1", "47:1", "47:0", "42:0", "29:0"],
    "shift_insert": ["42:1", "110:1", "110:0", "42:0"],
    "enter": ["28:1", "28:0"],
    "ctrl_enter": ["29:1", "28:1", "28:0", "29:0"],
}


def _pick_tool(settings: AppSettings, for_typing: bool) -> str | None:
    if not IS_LINUX:
        return None
    if settings.typing_tool != "auto":
        return settings.typing_tool if _has(settings.typing_tool) else None
    order = ("wtype", "kwtype", "dotool", "ydotool") if is_wayland() else ("xdotool", "dotool", "ydotool")
    for t in order:
        if t == "kwtype" and not for_typing:
            continue
        if _has(t):
            return t
    return None  # X11 without tools → pynput


def _pynput_combo(mods: tuple[str, ...], key: str) -> None:
    from pynput.keyboard import Controller, Key

    kb = Controller()
    mod_keys = [{"ctrl": Key.ctrl, "shift": Key.shift, "alt": Key.alt, "cmd": Key.cmd}[m] for m in mods]
    k = {"insert": Key.insert, "enter": Key.enter}.get(key, key)
    for m in mod_keys:
        kb.press(m)
    kb.press(k)
    kb.release(k)
    for m in reversed(mod_keys):
        kb.release(m)


def send_combo(method: str, settings: AppSettings) -> None:
    mods, key = _COMBOS[method] if method in _COMBOS else (
        {"enter": ((), "enter"), "ctrl_enter": (("ctrl",), "enter"), "cmd_enter": (("cmd",), "enter")}[method]
    )
    if IS_MAC and method == "ctrl_v":
        mods = ("cmd",)
    tool = _pick_tool(settings, for_typing=False)
    if tool == "wtype":
        args = ["wtype"]
        for m in mods:
            args += ["-M", m]
        args += ["-k", {"insert": "Insert", "enter": "Return"}.get(key, key)]
        for m in reversed(mods):
            args += ["-m", m]
        return _run(args)
    if tool == "dotool":
        return _run(["dotool"], f"key {'+'.join(mods + (key,))}\n")
    if tool == "ydotool" and method in _YDOTOOL_RAW:
        return _run(["ydotool", "key", *_YDOTOOL_RAW[method]])
    if tool == "xdotool":
        return _run(["xdotool", "key", "--clearmodifiers", "+".join(mods + ({"insert": "Insert", "enter": "Return"}.get(key, key),))])
    _pynput_combo(mods, key)


def type_text(text: str, settings: AppSettings) -> None:
    tool = _pick_tool(settings, for_typing=True)
    if tool == "wtype":
        return _run(["wtype", "--", text])
    if tool == "kwtype":
        return _run(["kwtype", "--", text])
    if tool == "dotool":
        script = "".join(f"type {line}\nkey enter\n" for line in text.split("\n"))
        return _run(["dotool"], script.removesuffix("key enter\n"))
    if tool == "ydotool":
        return _run(["ydotool", "type", "--", text])
    if tool == "xdotool":
        return _run(["xdotool", "type", "--clearmodifiers", "--", text])
    from pynput.keyboard import Controller

    Controller().type(text)


# ---------------------------------------------------------------- paste


def paste(text: str, settings: AppSettings) -> None:
    if settings.append_trailing_space and text:
        text += " "
    method = settings.paste_method

    if settings.clipboard_handling == "copy_to_clipboard" and method not in ("ctrl_v", "shift_insert", "ctrl_shift_v"):
        Clipboard.set(text)

    if method == "none":
        return
    if method == "external_script":
        if not settings.external_script_path:
            raise RuntimeError("External script path is not configured")
        # Don't capture stdio: wl-copy inside the script may fork a daemon.
        subprocess.run([settings.external_script_path, text], check=True, timeout=30)
    elif method == "direct":
        type_text(text, settings)
    else:
        previous = Clipboard.get() if settings.clipboard_handling == "dont_modify" else None
        Clipboard.set(text)
        time.sleep(settings.paste_delay_ms / 1000)
        send_combo(method, settings)
        if previous is not None:
            time.sleep(settings.paste_delay_after_ms / 1000)
            try:
                Clipboard.set(previous)
            except Exception:
                log.warning("Could not restore clipboard", exc_info=True)

    if settings.auto_submit and method not in ("none", "external_script"):
        time.sleep(0.05)
        send_combo(settings.auto_submit_key, settings)
