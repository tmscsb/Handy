"""Qt application: tray, overlay, settings window, single-instance IPC.

Port of lib.rs, tray.rs and signal_handle.rs.
"""

from __future__ import annotations

import logging
import os
import signal
import sys

from PySide6.QtCore import QObject, Qt, QThread, QTimer, Signal, Slot
from PySide6.QtGui import QAction, QGuiApplication, QIcon, QPalette
from PySide6.QtNetwork import QLocalServer, QLocalSocket
from PySide6.QtWidgets import QApplication, QMenu, QSystemTrayIcon

from .. import audio
from ..coordinator import Coordinator, Events
from ..history import HistoryManager
from ..hotkeys import HotkeyManager
from ..models import ModelDownloader
from ..paste import Clipboard
from ..settings import AppSettings, SettingsStore
from ..transcription import TranscriptionManager
from .overlay import RecordingOverlay

log = logging.getLogger(__name__)

SERVER_NAME = "handy-py-single-instance"
COMMANDS = {"--toggle-transcription", "--toggle-post-process", "--cancel", "--show"}


def send_to_running_instance(command: str) -> bool:
    """Returns True if another instance received the command."""
    sock = QLocalSocket()
    sock.connectToServer(SERVER_NAME)
    if not sock.waitForConnected(300):
        return False
    sock.write(command.encode())
    sock.flush()
    sock.waitForBytesWritten(500)
    sock.disconnectFromServer()
    return True


class _MainThreadInvoker(QObject):
    """Runs a callable on the Qt main thread and waits for its result.

    QClipboard may only be touched from the GUI thread, and paste runs on a
    worker thread (it's the only clipboard backend on Windows).
    """

    _call = Signal(object)

    def __init__(self):
        super().__init__()
        self._call.connect(self._run, Qt.BlockingQueuedConnection)

    @Slot(object)
    def _run(self, box) -> None:
        fn, out = box
        try:
            out.append((True, fn()))
        except Exception as e:  # re-raised in the caller's thread
            out.append((False, e))

    def __call__(self, fn):
        if QThread.currentThread() is self.thread():
            return fn()
        out: list = []
        self._call.emit((fn, out))
        ok, value = out[0]
        if not ok:
            raise value
        return value


def _macos_setup(menu_bar_only: bool) -> None:
    """Menu-bar-only when the tray is on (no Dock icon), and ask for Accessibility,
    which macOS requires for global shortcuts and synthetic Cmd+V."""
    try:
        import AppKit

        AppKit.NSApplication.sharedApplication().setActivationPolicy_(
            AppKit.NSApplicationActivationPolicyAccessory if menu_bar_only
            else AppKit.NSApplicationActivationPolicyRegular)
    except Exception:
        log.debug("pyobjc Cocoa unavailable", exc_info=True)
    try:
        from ApplicationServices import AXIsProcessTrustedWithOptions, kAXTrustedCheckOptionPrompt

        if not AXIsProcessTrustedWithOptions({kAXTrustedCheckOptionPrompt: True}):
            log.warning("Accessibility permission missing: enable it for this app/terminal in "
                        "System Settings → Privacy & Security → Accessibility, then restart Handy.")
    except Exception:
        log.debug("pyobjc ApplicationServices unavailable", exc_info=True)


class _Bridge(QObject):
    """Marshals worker-thread events onto the Qt thread."""
    state = Signal(str)
    level = Signal(float)
    notice = Signal(str, str)
    result = Signal(str)
    history_changed = Signal()
    shortcut = Signal(str, bool)


class HandyApp:
    def __init__(self, qapp: QApplication, no_tray: bool = False, start_hidden: bool = False):
        self.qapp = qapp
        self.store = SettingsStore()
        s = self.store.get()
        self._configure_logging(s)
        self.transcriber = TranscriptionManager()
        self.transcriber.set_unload_timeout(s.model_unload_timeout)
        self.history = HistoryManager()
        self.downloader = ModelDownloader()
        self.bridge = _Bridge()
        self.coordinator = Coordinator(self.store, self.transcriber, self.history, Events(
            state=self.bridge.state.emit, level=self.bridge.level.emit, notice=self.bridge.notice.emit,
            result=self.bridge.result.emit, history_changed=self.bridge.history_changed.emit,
        ))
        self.last_text = ""

        self._on_main = _MainThreadInvoker()
        Clipboard.qt_get = lambda: self._on_main(lambda: QGuiApplication.clipboard().text())
        Clipboard.qt_set = lambda t: self._on_main(lambda: QGuiApplication.clipboard().setText(t))

        self.overlay = RecordingOverlay()
        self.overlay.set_position(s.overlay_position)
        self.overlay.cancel_clicked.connect(self.coordinator.cancel)

        self.bridge.state.connect(self._on_state)
        self.bridge.level.connect(self.overlay.push_level)
        self.bridge.notice.connect(self._on_notice)
        self.bridge.result.connect(self._on_result)
        self.bridge.history_changed.connect(self._on_history_changed)
        self.bridge.shortcut.connect(self.coordinator.on_shortcut)

        self.hotkeys = HotkeyManager(lambda bid, pressed: self.bridge.shortcut.emit(bid, pressed))
        self._apply_bindings(s)
        if not self.hotkeys.start():
            log.warning("Global shortcuts unavailable; use `handy --toggle-transcription`")

        self.has_tray = s.show_tray_icon and not no_tray and QSystemTrayIcon.isSystemTrayAvailable()
        self.tray: QSystemTrayIcon | None = None
        if self.has_tray:
            self._build_tray()
        if sys.platform == "darwin":
            _macos_setup(menu_bar_only=self.has_tray)

        self.server = QLocalServer()
        QLocalServer.removeServer(SERVER_NAME)
        self.server.newConnection.connect(self._on_ipc)
        self.server.listen(SERVER_NAME)

        self.store.on_change(self._on_settings_changed)
        if s.always_on_microphone:
            QTimer.singleShot(0, lambda: self._safe(lambda: self.coordinator.recorder.open(s.selected_microphone)))

        from .settings_window import SettingsWindow
        self.window = SettingsWindow(self)
        first_run = not s.selected_model
        if first_run or not (start_hidden or (s.start_hidden and self.has_tray)):
            self.show_window()

    # ---- setup ---------------------------------------------------------------
    @staticmethod
    def _configure_logging(s: AppSettings) -> None:
        logging.getLogger().setLevel(logging.DEBUG if s.debug_mode else logging.INFO)

    def _apply_bindings(self, s: AppSettings) -> None:
        combos = {bid: b.current_binding for bid, b in s.bindings.items()}
        if not s.post_process_enabled:
            combos.pop("transcribe_with_post_process", None)
        self.hotkeys.set_bindings(combos)

    def _icon(self, state: str) -> QIcon:
        dark = QGuiApplication.palette().color(QPalette.Window).lightness() < 128
        base = {"recording": "tray_recording", "transcribing": "tray_transcribing",
                "post_processing": "tray_transcribing"}.get(state, "tray_idle")
        return QIcon(str(audio._resource(f"{base}{'_dark' if dark else ''}.png")))

    def _build_tray(self) -> None:
        self.tray = QSystemTrayIcon(self._icon("idle"))
        self.tray.setToolTip("Handy")
        menu = QMenu()
        self._status_action = QAction("Ready", menu, enabled=False)
        menu.addAction(self._status_action)
        menu.addSeparator()
        menu.addAction("Start/stop recording", lambda: self.coordinator.toggle("transcribe"))
        self._cancel_action = menu.addAction("Cancel", self.coordinator.cancel)
        self._cancel_action.setEnabled(False)
        menu.addAction("Copy last transcript", self._copy_last)
        menu.addSeparator()
        menu.addAction("Settings…", self.show_window)
        menu.addAction("Unload model", self.transcriber.unload)
        menu.addSeparator()
        menu.addAction("Quit Handy", self.quit)
        self.tray.setContextMenu(menu)
        self.tray.activated.connect(
            lambda reason: self.show_window() if reason == QSystemTrayIcon.Trigger else None)
        self._tray_menu = menu
        self.tray.show()

    # ---- events --------------------------------------------------------------
    def _on_state(self, state: str) -> None:
        self.overlay.show_state(state)
        if self.tray:
            self.tray.setIcon(self._icon(state))
            self._status_action.setText({"recording": "Recording…", "transcribing": "Transcribing…",
                                         "post_processing": "Post-processing…"}.get(state, "Ready"))
            self._cancel_action.setEnabled(state != "idle")

    def _on_notice(self, level: str, msg: str) -> None:
        log.log(logging.ERROR if level == "error" else logging.WARNING, msg)
        self.overlay.show_state(level, msg)
        if self.tray and level == "error":
            self.tray.showMessage("Handy", msg, QSystemTrayIcon.Warning, 5000)

    def _on_result(self, text: str) -> None:
        self.last_text = text

    def _on_history_changed(self) -> None:
        self.window.refresh_history()

    def _on_settings_changed(self, s: AppSettings) -> None:
        # Called from whichever thread changed settings; all of these are thread-safe or cheap.
        self._apply_bindings(s)
        self.transcriber.set_unload_timeout(s.model_unload_timeout)
        self.overlay.set_position(s.overlay_position)
        self._configure_logging(s)
        if not s.always_on_microphone and not self.coordinator.recorder.is_recording:
            self.coordinator.recorder.close()

    def _on_ipc(self) -> None:
        conn = self.server.nextPendingConnection()
        if conn is None:
            return
        conn.waitForReadyRead(500)
        self.handle_command(bytes(conn.readAll()).decode().strip())
        conn.disconnectFromServer()

    def handle_command(self, cmd: str) -> None:
        log.info("Remote command %s", cmd)
        if cmd == "--toggle-transcription":
            self.coordinator.toggle("transcribe")
        elif cmd == "--toggle-post-process":
            self.coordinator.toggle("transcribe_with_post_process")
        elif cmd == "--cancel":
            self.coordinator.cancel()
        else:
            self.show_window()

    # ---- actions -------------------------------------------------------------
    @staticmethod
    def _safe(fn) -> None:
        try:
            fn()
        except Exception:
            log.exception("action failed")

    def _copy_last(self) -> None:
        text = self.last_text or (e.display_text if (e := self.history.latest()) else "")
        if text:
            QGuiApplication.clipboard().setText(text)

    def show_window(self) -> None:
        self.window.show()
        self.window.raise_()
        self.window.activateWindow()

    def quit(self) -> None:
        self.coordinator.cancel()
        self.hotkeys.stop()
        self.coordinator.recorder.close()
        self.server.close()
        self.qapp.quit()


def run_gui(args) -> int:
    # On Wayland, windows can't position themselves or stay on top, which the
    # overlay needs; run Qt through XWayland when it's there (like Handy's
    # GTK layer-shell overlay, opt out with HANDY_NATIVE_WAYLAND=1).
    if (sys.platform.startswith("linux") and os.environ.get("WAYLAND_DISPLAY") and os.environ.get("DISPLAY")
            and not os.environ.get("HANDY_NATIVE_WAYLAND")):
        os.environ.setdefault("QT_QPA_PLATFORM", "xcb")
    qapp = QApplication(sys.argv[:1])
    qapp.setApplicationName("Handy")
    qapp.setQuitOnLastWindowClosed(False)

    command = next((c for c in COMMANDS if getattr(args, c[2:].replace("-", "_"), False)), None)
    if send_to_running_instance(command or "--show"):
        return 0
    if command == "--cancel":
        return 0  # nothing to cancel

    app = HandyApp(qapp, no_tray=args.no_tray, start_hidden=args.start_hidden)
    if command in ("--toggle-transcription", "--toggle-post-process"):
        QTimer.singleShot(300, lambda: app.handle_command(command))

    # Let Ctrl+C and SIGUSR2 (Handy's toggle signal) reach Python.
    signal.signal(signal.SIGINT, lambda *_: app.quit())
    if hasattr(signal, "SIGUSR2"):
        signal.signal(signal.SIGUSR2, lambda *_: app.coordinator.toggle("transcribe"))
    if hasattr(signal, "SIGUSR1"):
        signal.signal(signal.SIGUSR1, lambda *_: app.coordinator.toggle("transcribe_with_post_process"))
    pump = QTimer(interval=200, timeout=lambda: None)
    pump.start()
    return qapp.exec()
