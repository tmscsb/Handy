"""Global shortcuts. Port of shortcut/ (handy_keys / rdev backends).

Backends:
  * pynput  — Windows, macOS, Linux/X11.
  * evdev   — Linux/Wayland, where apps can't see global keys through the
              compositor. Reads /dev/input directly; the user must be in the
              `input` group (see README).

Shortcuts are strings like "ctrl+alt+space". Each binding reports press and
release so the coordinator can do push-to-talk and hold-or-toggle.
"""

from __future__ import annotations

import logging
import os
import sys
import threading
from typing import Callable

log = logging.getLogger(__name__)

_ALIASES = {
    "control": "ctrl", "ctl": "ctrl", "option": "alt", "opt": "alt", "altgr": "alt",
    "command": "cmd", "super": "cmd", "meta": "cmd", "win": "cmd", "escape": "esc",
    "return": "enter", "del": "delete", "spacebar": "space",
    "capslock": "caps_lock", "caps": "caps_lock", "scrolllock": "scroll_lock", "numlock": "num_lock",
    "sysrq": "print", "print_screen": "print",
}

# Raw codes pynput sometimes hands back instead of a named Key (seen under
# XWayland for Caps Lock): X11 keysyms, Windows VKs, macOS keycodes.
_X_KEYSYMS = {0xFFE5: "caps_lock", 0xFF1B: "esc", 0xFF0D: "enter", 0xFF09: "tab", 0xFF13: "pause",
              0xFF61: "print", 0xFF14: "scroll_lock", 0xFF7F: "num_lock", 0xFF67: "menu",
              **{0xFFBE + i: f"f{i + 1}" for i in range(24)}}
_WIN_VK = {0x14: "caps_lock", 0x13: "pause", 0x91: "scroll_lock", 0x2C: "print", 0x5D: "menu",
           **{0x70 + i: f"f{i + 1}" for i in range(24)}}
_MAC_SPECIAL = {57: "caps_lock", 105: "f13", 107: "f14", 113: "f15", 106: "f16", 64: "f17", 79: "f18"}
MODIFIERS = ("ctrl", "alt", "shift", "cmd")

# macOS virtual keycodes for letters/digits: with Option held, pynput reports
# the composed character (Option+A = "å"), so decode chords from the keycode.
_MAC_VK = {
    0: "a", 11: "b", 8: "c", 2: "d", 14: "e", 3: "f", 5: "g", 4: "h", 34: "i", 38: "j", 40: "k",
    37: "l", 46: "m", 45: "n", 31: "o", 35: "p", 12: "q", 15: "r", 1: "s", 17: "t", 32: "u",
    9: "v", 13: "w", 7: "x", 16: "y", 6: "z", 29: "0", 18: "1", 19: "2", 20: "3", 21: "4",
    23: "5", 22: "6", 26: "7", 28: "8", 25: "9", 49: "space", 53: "esc", 36: "enter", 48: "tab",
}


def _alias(part: str) -> str:
    if part.startswith("vk") and part[2:].isdigit():  # stored by older builds
        return _vk_name(int(part[2:])) or part
    return _ALIASES.get(part, part)


def normalize_combo(combo: str) -> frozenset[str]:
    parts = [p.strip().lower() for p in combo.replace(" ", "").split("+") if p.strip()]
    return frozenset(_alias(p) for p in parts)


def format_combo(keys) -> str:
    mods = [m for m in MODIFIERS if m in keys]
    rest = sorted(k for k in keys if k not in MODIFIERS)
    return "+".join(mods + rest)


def _vk_name(vk: int) -> str | None:
    if sys.platform == "darwin":
        return _MAC_VK.get(vk) or _MAC_SPECIAL.get(vk)
    if sys.platform.startswith("win") and vk in _WIN_VK:
        return _WIN_VK[vk]
    if vk in _X_KEYSYMS:
        return _X_KEYSYMS[vk]
    # Windows and X11 share ASCII-compatible codes for A–Z / 0–9.
    if 0x41 <= vk <= 0x5A or 0x30 <= vk <= 0x39:
        return chr(vk).lower()
    return None


def pynput_key_name(key) -> str | None:
    from pynput import keyboard

    if isinstance(key, keyboard.Key):
        name = key.name
        if name == "alt_gr":
            return "alt"
        for base in MODIFIERS:
            if name == base or name.startswith(base + "_"):
                return base
        return _ALIASES.get(name, name)
    if isinstance(key, keyboard.KeyCode):
        if key.vk is not None and (name := _vk_name(key.vk)):
            return name
        if key.char and key.char.isprintable():
            return _ALIASES.get(key.char.lower(), key.char.lower())
        if key.vk is not None:
            return f"vk{key.vk}"
    return None


def evdev_key_name(code_name: str) -> str:
    n = code_name.removeprefix("KEY_").lower()
    for side in ("left", "right"):
        if n.startswith(side):
            base = n[len(side):]
            return {"ctrl": "ctrl", "alt": "alt", "shift": "shift", "meta": "cmd"}.get(base, n)
    return _ALIASES.get(n, n)


def use_evdev() -> bool:
    if not sys.platform.startswith("linux"):
        return False
    forced = os.environ.get("HANDY_HOTKEY_BACKEND")
    if forced:
        return forced == "evdev"
    return os.environ.get("XDG_SESSION_TYPE") == "wayland" or bool(os.environ.get("WAYLAND_DISPLAY"))


class HotkeyManager:
    """Listens globally and calls on_event(binding_id, pressed: bool)."""

    def __init__(self, on_event: Callable[[str, bool], None]):
        self._on_event = on_event
        self._bindings: dict[str, frozenset[str]] = {}
        self._pressed: set[str] = set()
        self._active: set[str] = set()
        self._lock = threading.Lock()
        self._capture: Callable[[str], None] | None = None
        self._capture_keys: set[str] = set()
        self._stop = threading.Event()
        self._listener = None
        self.backend = "none"

    def set_bindings(self, bindings: dict[str, str]) -> None:
        with self._lock:
            self._bindings = {bid: normalize_combo(c) for bid, c in bindings.items() if c}

    # ---- backends -------------------------------------------------------------
    def start(self) -> bool:
        if use_evdev() and self._start_evdev():
            return True
        return self._start_pynput()

    def _start_pynput(self) -> bool:
        try:
            from pynput import keyboard

            def canon(k):
                try:
                    k = self._listener.canonical(k)
                except Exception:
                    pass
                return pynput_key_name(k)

            self._listener = keyboard.Listener(
                on_press=lambda k: self._press(canon(k)), on_release=lambda k: self._release(canon(k)))
            self._listener.start()
            self.backend = "pynput"
            return True
        except Exception:
            log.exception("pynput shortcuts unavailable")
            return False

    def _start_evdev(self) -> bool:
        try:
            import evdev
        except ImportError:
            log.warning("python-evdev not installed; Wayland shortcuts unavailable")
            return False
        devices = []
        for path in evdev.list_devices():
            try:
                d = evdev.InputDevice(path)
                keys = d.capabilities().get(evdev.ecodes.EV_KEY, [])
                if evdev.ecodes.KEY_SPACE in keys and evdev.ecodes.KEY_A in keys:
                    devices.append(d)
                else:
                    d.close()
            except (PermissionError, OSError):
                continue
        if not devices:
            log.warning("No readable keyboards in /dev/input. Add yourself to the 'input' group "
                        "(sudo usermod -aG input $USER, then log in again) or bind "
                        "`handy --toggle-transcription` in your compositor.")
            return False
        log.info("evdev shortcuts on: %s", ", ".join(d.name for d in devices))

        def loop():
            import select

            fds = {d.fd: d for d in devices}
            while not self._stop.is_set():
                r, _, _ = select.select(list(fds), [], [], 0.5)
                for fd in r:
                    try:
                        events = list(fds[fd].read())
                    except OSError:  # keyboard unplugged
                        fds.pop(fd, None)
                        continue
                    for ev in events:
                        if ev.type != evdev.ecodes.EV_KEY or ev.value == 2:
                            continue
                        raw = evdev.ecodes.KEY.get(ev.code)
                        if isinstance(raw, list):
                            raw = raw[0]
                        if not raw:
                            continue
                        name = evdev_key_name(raw)
                        (self._press if ev.value == 1 else self._release)(name)
                if not fds:
                    break

        threading.Thread(target=loop, daemon=True, name="evdev-hotkeys").start()
        self.backend = "evdev"
        return True

    def stop(self) -> None:
        self._stop.set()
        if self._listener:
            self._listener.stop()

    # ---- chord tracking --------------------------------------------------------
    def capture_next(self, callback: Callable[[str], None]) -> None:
        """Record the next chord the user presses (for the shortcut editor)."""
        with self._lock:
            self._capture_keys = set()
            self._capture = callback

    def _press(self, name: str | None) -> None:
        if not name:
            return
        fire: list[str] = []
        with self._lock:
            self._pressed.add(name)
            if self._capture is not None:
                self._capture_keys.add(name)
                return
            for bid, combo in self._bindings.items():
                if bid not in self._active and combo == frozenset(self._pressed):
                    self._active.add(bid)
                    fire.append(bid)
        for bid in fire:
            self._dispatch(bid, True)

    def _release(self, name: str | None) -> None:
        if not name:
            return
        fire: list[str] = []
        done = None
        with self._lock:
            self._pressed.discard(name)
            if self._capture is not None and self._capture_keys and not self._pressed:
                done, self._capture = (self._capture, format_combo(self._capture_keys)), None
            for bid in list(self._active):
                if name in self._bindings.get(bid, frozenset()):
                    self._active.discard(bid)
                    fire.append(bid)
        if done:
            done[0](done[1])
        for bid in fire:
            self._dispatch(bid, False)

    def _dispatch(self, bid: str, pressed: bool) -> None:
        try:
            self._on_event(bid, pressed)
        except Exception:
            log.exception("Shortcut handler failed for %s", bid)
