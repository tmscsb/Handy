"""Settings window. Replaces the React settings UI (src/components/settings/*)."""

from __future__ import annotations

import dataclasses
import sys
import logging
import threading
from datetime import datetime
from typing import TYPE_CHECKING

from PySide6.QtCore import QObject, Qt, QUrl, Signal
from PySide6.QtGui import QDesktopServices, QGuiApplication, QIcon
from PySide6.QtWidgets import (
    QCheckBox, QComboBox, QDoubleSpinBox, QFileDialog, QFormLayout, QGroupBox, QHBoxLayout, QLabel,
    QLineEdit, QListWidget, QListWidgetItem, QMainWindow, QMessageBox, QProgressBar,
    QPushButton, QScrollArea, QSlider, QSpinBox, QStackedWidget, QVBoxLayout, QWidget,
)

from .. import __version__, audio, models, paste
from ..languages import WHISPER_LANGUAGES, language_name
from ..settings import (
    AUTO_SUBMIT_KEYS, CLIPBOARD_HANDLING, MODEL_UNLOAD_TIMEOUTS, OVERLAY_POSITIONS, PASTE_METHODS,
    RECORDING_RETENTION, SHORTCUT_ACTIVATIONS, SOUND_THEMES,
)

if TYPE_CHECKING:
    from .app import HandyApp

log = logging.getLogger(__name__)

LABELS = {
    "hold_or_toggle": "Hold or toggle", "toggle": "Toggle", "push_to_talk": "Push to talk",
    "ctrl_v": "Clipboard (Cmd+V)" if sys.platform == "darwin" else "Clipboard (Ctrl+V)", "direct": "Direct (type it)", "none": "None",
    "shift_insert": "Clipboard (Shift+Insert)", "ctrl_shift_v": "Clipboard (Ctrl+Shift+V)",
    "external_script": "External script", "dont_modify": "Don't modify clipboard",
    "copy_to_clipboard": "Copy transcript to clipboard", "enter": "Enter", "ctrl_enter": "Ctrl+Enter",
    "cmd_enter": "Cmd+Enter", "top": "Top", "bottom": "Bottom", "never": "Never",
    "immediately": "Immediately", "min2": "2 minutes", "min5": "5 minutes", "min10": "10 minutes",
    "min15": "15 minutes", "hour1": "1 hour", "preserve_limit": "Keep last N (history limit)",
    "days3": "3 days", "weeks2": "2 weeks", "months3": "3 months", "marimba": "Marimba", "pop": "Pop",
}


def _combo(values, current, labels=LABELS) -> QComboBox:
    cb = QComboBox()
    cb.setSizeAdjustPolicy(QComboBox.AdjustToMinimumContentsLengthWithIcon)
    cb.setMinimumContentsLength(14)
    for v in values:
        label = v[1] if isinstance(v, tuple) else labels.get(v, v)
        cb.addItem(label, v[0] if isinstance(v, tuple) else v)
    idx = cb.findData(current)
    cb.setCurrentIndex(max(idx, 0))
    return cb


def _page(*widgets) -> QScrollArea:
    inner = QWidget()
    lay = QVBoxLayout(inner)
    for w in widgets:
        lay.addWidget(w)
    lay.addStretch(1)
    # Labels wrap instead of widening the page; only scroll vertically.
    for lbl in inner.findChildren(QLabel):
        lbl.setWordWrap(True)
    sa = QScrollArea()
    sa.setWidgetResizable(True)
    sa.setHorizontalScrollBarPolicy(Qt.ScrollBarAlwaysOff)
    sa.setWidget(inner)
    sa.setFrameShape(QScrollArea.NoFrame)
    return sa


class _Sig(QObject):
    progress = Signal(str, int, int)
    finished = Signal(str, str)  # model_id, error ("" on success)
    captured = Signal(str, str)


class SettingsWindow(QMainWindow):
    def __init__(self, app: "HandyApp"):
        super().__init__()
        self.app = app
        self.store = app.store
        self.sig = _Sig()
        self.setWindowTitle("Handy")
        self.setWindowIcon(QIcon(str(audio._resource("handy.png"))))
        self.resize(820, 620)

        self.nav = QListWidget()
        self.nav.setFixedWidth(160)
        self.stack = QStackedWidget()
        for name, builder in [
            ("General", self._general), ("Models", self._models),
            ("Advanced", self._advanced), ("History", self._history), ("About", self._about),
        ]:
            self.nav.addItem(name)
            self.stack.addWidget(builder())
        self.nav.currentRowChanged.connect(self.stack.setCurrentIndex)
        self.nav.setCurrentRow(0 if self.store.get().selected_model else 1)

        central = QWidget()
        row = QHBoxLayout(central)
        row.setContentsMargins(0, 0, 0, 0)
        row.setSpacing(0)
        row.addWidget(self.nav)
        row.addWidget(self.stack, 1)
        self.setCentralWidget(central)

        self.sig.progress.connect(self._on_progress)
        self.sig.finished.connect(self._on_download_finished)
        self.sig.captured.connect(self._on_captured)

    def closeEvent(self, e) -> None:
        if self.app.has_tray:
            e.ignore()
            self.hide()
        else:
            e.accept()
            self.app.quit()

    def _set(self, **kw) -> None:
        self.store.update(**kw)

    # ------------------------------------------------------------------ General
    def _general(self) -> QWidget:
        s = self.store.get()
        box = QGroupBox("Shortcuts")
        form = QFormLayout(box)
        self._shortcut_buttons: dict[str, QPushButton] = {}
        for bid, b in s.bindings.items():
            row = QHBoxLayout()
            btn = QPushButton(b.current_binding)
            btn.setToolTip(b.description)
            btn.clicked.connect(lambda _=False, bid=bid: self._capture_shortcut(bid))
            reset = QPushButton("Reset")
            reset.clicked.connect(lambda _=False, bid=bid: self._reset_shortcut(bid))
            row.addWidget(btn, 1)
            row.addWidget(reset)
            self._shortcut_buttons[bid] = btn
            w = QWidget()
            w.setLayout(row)
            form.addRow(b.name, w)
        act = _combo(SHORTCUT_ACTIVATIONS, s.shortcut_activation)
        act.currentIndexChanged.connect(lambda: self._set(shortcut_activation=act.currentData()))
        form.addRow("Activation", act)
        if paste.is_wayland() and self.app.hotkeys.backend != "evdev":
            form.addRow(QLabel(
                "<i>Wayland: these shortcuts need access to your keyboard. Run "
                "<code>sudo usermod -aG input $USER</code> and log in again, or bind "
                "<code>handy --toggle-transcription</code> to a key in your desktop's shortcut settings.</i>"))

        abox = QGroupBox("Sound")
        aform = QFormLayout(abox)
        mic = _combo([("default", "Default")] + [(d, d) for d in audio.list_input_devices()],
                     s.selected_microphone or "default")
        mic.currentIndexChanged.connect(
            lambda: self._set(selected_microphone=None if mic.currentData() == "default" else mic.currentData()))
        aform.addRow("Microphone", mic)
        fb = QCheckBox("Play a sound when recording starts and stops")
        fb.setChecked(s.audio_feedback)
        fb.toggled.connect(lambda v: self._set(audio_feedback=v))
        aform.addRow(fb)
        theme = _combo(SOUND_THEMES, s.sound_theme)
        theme.currentIndexChanged.connect(lambda: self._set(sound_theme=theme.currentData()))
        aform.addRow("Sound theme", theme)
        vol = QSlider(Qt.Horizontal)
        vol.setRange(0, 100)
        vol.setValue(int(s.audio_feedback_volume * 100))
        vol.valueChanged.connect(lambda v: self._set(audio_feedback_volume=v / 100))
        aform.addRow("Volume", vol)
        out = _combo([("default", "Default")] + [(d, d) for d in audio.list_output_devices()],
                     s.selected_output_device or "default")
        out.currentIndexChanged.connect(
            lambda: self._set(selected_output_device=None if out.currentData() == "default" else out.currentData()))
        aform.addRow("Output device", out)
        return _page(box, self._languages_box(s), abox)

    def _languages_box(self, s) -> QGroupBox:
        box = QGroupBox("Languages")
        lay = QVBoxLayout(box)
        lay.addWidget(QLabel("Tick the languages you speak. Handy only recognizes those: with one ticked it "
                             "always uses it, with several it picks the closest match, with none it detects "
                             "any language."))
        self._lang_summary = QLabel()
        lay.addWidget(self._lang_summary)
        search = QLineEdit()
        search.setPlaceholderText("Filter languages…")
        lay.addWidget(search)
        self._lang_list = QListWidget()
        self._lang_list.setMinimumHeight(180)
        chosen = set(s.preferred_languages)
        # Ticked languages first, then the rest alphabetically.
        for code, name in sorted(WHISPER_LANGUAGES.items(), key=lambda kv: (kv[0] not in chosen, kv[1])):
            item = QListWidgetItem(name)
            item.setData(Qt.UserRole, code)
            item.setFlags(item.flags() | Qt.ItemIsUserCheckable)
            item.setCheckState(Qt.Checked if code in chosen else Qt.Unchecked)
            self._lang_list.addItem(item)
        self._lang_list.itemChanged.connect(self._save_languages)
        search.textChanged.connect(lambda t: [
            self._lang_list.item(i).setHidden(t.lower() not in self._lang_list.item(i).text().lower())
            for i in range(self._lang_list.count())])
        lay.addWidget(self._lang_list)
        self._update_lang_summary(s.preferred_languages)
        return box

    def _save_languages(self, *_):
        codes = [self._lang_list.item(i).data(Qt.UserRole) for i in range(self._lang_list.count())
                 if self._lang_list.item(i).checkState() == Qt.Checked]
        self._set(preferred_languages=codes)
        self._update_lang_summary(codes)

    def _update_lang_summary(self, codes: list[str]) -> None:
        names = ", ".join(language_name(c) for c in codes)
        if not codes:
            text = "Now: any language (automatic detection)"
        elif len(codes) == 1:
            text = f"Now: always {names}"
        else:
            text = f"Now: detects among {names}"
        model = models.get_model(self.store.get().selected_model)
        if model and model.english_only and codes != ["en"]:
            text += " — note: the selected model only understands English"
        self._lang_summary.setText(f"<b>{text}</b>")

    def _capture_shortcut(self, bid: str) -> None:
        btn = self._shortcut_buttons[bid]
        btn.setText("Press keys…")
        self.app.hotkeys.capture_next(lambda combo: self.sig.captured.emit(bid, combo))

    def _on_captured(self, bid: str, combo: str) -> None:
        if not combo:
            combo = self.store.get().bindings[bid].current_binding
        self.store.set_binding(bid, combo)
        self._shortcut_buttons[bid].setText(combo)

    def _reset_shortcut(self, bid: str) -> None:
        b = self.store.get().bindings[bid]
        self.store.set_binding(bid, b.default_binding)
        self._shortcut_buttons[bid].setText(b.default_binding)

    # ------------------------------------------------------------------ Models
    def _models(self) -> QWidget:
        self._model_rows: dict[str, dict] = {}
        widgets = [QLabel("Models run locally. Pick one to download; Whisper Small is a good start.")]
        for m in models.CATALOG:
            g = QGroupBox(f"{m.name}  ·  {m.size_mb} MB" + ("  ·  English only" if m.english_only else ""))
            lay = QVBoxLayout(g)
            lay.addWidget(QLabel(f"{m.description}  Accuracy {int(m.accuracy * 100)}%, speed {int(m.speed * 100)}%"))
            row = QHBoxLayout()
            select = QPushButton()
            download = QPushButton("Download")
            delete = QPushButton("Delete")
            bar = QProgressBar()
            bar.setVisible(False)
            select.clicked.connect(lambda _=False, mid=m.id: self._select_model(mid))
            download.clicked.connect(lambda _=False, mid=m.id: self._download(mid))
            delete.clicked.connect(lambda _=False, mid=m.id: self._delete_model(mid))
            for w in (select, download, delete):
                row.addWidget(w)
            row.addWidget(bar, 1)
            lay.addLayout(row)
            self._model_rows[m.id] = dict(select=select, download=download, delete=delete, bar=bar)
            widgets.append(g)
        self._refresh_models()
        return _page(*widgets)

    def _refresh_models(self) -> None:
        selected = self.store.get().selected_model
        for mid, r in self._model_rows.items():
            have = models.is_downloaded(mid)
            downloading = r["bar"].isVisible()
            r["select"].setVisible(have)
            r["select"].setEnabled(mid != selected)
            r["select"].setText("Active" if mid == selected else "Use this model")
            r["download"].setVisible(not have)
            r["download"].setText("Cancel" if downloading else "Download")
            r["delete"].setVisible(have)

    def _select_model(self, mid: str) -> None:
        self._set(selected_model=mid)
        self._refresh_models()
        threading.Thread(target=self.app.transcriber.load,
                         args=(mid, self.store.get().transcribe_device), daemon=True).start()

    def _download(self, mid: str) -> None:
        r = self._model_rows[mid]
        if r["bar"].isVisible():
            self.app.downloader.cancel(mid)
            return
        r["bar"].setVisible(True)
        r["bar"].setValue(0)
        self._refresh_models()

        def run():
            try:
                self.app.downloader.download(mid, lambda d, t: self.sig.progress.emit(mid, d, t))
                self.sig.finished.emit(mid, "")
            except models.DownloadCancelled:
                self.sig.finished.emit(mid, "DownloadCancelled")
            except Exception as e:
                log.exception("Download failed")
                self.sig.finished.emit(mid, str(e) or type(e).__name__)

        threading.Thread(target=run, daemon=True).start()

    def _on_progress(self, mid: str, done: int, total: int) -> None:
        bar = self._model_rows[mid]["bar"]
        bar.setMaximum(1000)
        bar.setValue(int(1000 * done / total) if total else 0)

    def _on_download_finished(self, mid: str, err: str) -> None:
        self._model_rows[mid]["bar"].setVisible(False)
        if err and err != "DownloadCancelled":
            QMessageBox.warning(self, "Download failed", err)
        elif not err and not self.store.get().selected_model:
            self._select_model(mid)
        self._refresh_models()

    def _delete_model(self, mid: str) -> None:
        if QMessageBox.question(self, "Delete model", f"Delete {mid}?") != QMessageBox.Yes:
            return
        if self.app.transcriber.loaded_model == mid:
            self.app.transcriber.unload()
        models.delete_model(mid)
        if self.store.get().selected_model == mid:
            self._set(selected_model="")
        self._refresh_models()

    # ------------------------------------------------------------------ Advanced
    def _advanced(self) -> QWidget:
        s = self.store.get()

        def check(label, key):
            cb = QCheckBox(label)
            cb.setChecked(getattr(s, key))
            cb.toggled.connect(lambda v: self._set(**{key: v}))
            return cb

        def combo(values, key, labels=LABELS):
            cb = _combo(values, getattr(s, key), labels)
            cb.currentIndexChanged.connect(lambda: self._set(**{key: cb.currentData()}))
            return cb

        def spin(key, lo, hi, suffix=""):
            sp = QSpinBox()
            sp.setRange(lo, hi)
            sp.setSuffix(suffix)
            sp.setValue(getattr(s, key))
            sp.valueChanged.connect(lambda v: self._set(**{key: v}))
            return sp

        out = QGroupBox("Output")
        f = QFormLayout(out)
        f.addRow("Paste method", combo(PASTE_METHODS, "paste_method"))
        f.addRow("Clipboard", combo(CLIPBOARD_HANDLING, "clipboard_handling"))
        if paste.IS_LINUX:
            f.addRow("Typing tool", combo(paste.available_typing_tools(), "typing_tool", {"auto": "Auto"}))
        script = QLineEdit(s.external_script_path or "")
        browse = QPushButton("Browse…")
        script.editingFinished.connect(lambda: self._set(external_script_path=script.text().strip() or None))
        browse.clicked.connect(lambda: (lambda p: (script.setText(p), self._set(external_script_path=p or None)))(
            QFileDialog.getOpenFileName(self, "External paste script")[0]))
        srow = QHBoxLayout()
        srow.addWidget(script, 1)
        srow.addWidget(browse)
        sw = QWidget()
        sw.setLayout(srow)
        f.addRow("External script", sw)
        f.addRow(check("Press a key after pasting (auto-submit)", "auto_submit"))
        f.addRow("Auto-submit key", combo(AUTO_SUBMIT_KEYS, "auto_submit_key"))
        f.addRow(check("Append trailing space", "append_trailing_space"))
        f.addRow("Paste delay", spin("paste_delay_ms", 0, 2000, " ms"))
        f.addRow("Clipboard restore delay", spin("paste_delay_after_ms", 0, 5000, " ms"))

        tr = QGroupBox("Transcription")
        f = QFormLayout(tr)
        f.addRow(check("Translate to English", "translate_to_english"))
        f.addRow(check("Voice activity detection (skip silence)", "vad_enabled"))
        f.addRow("Compute device", combo(["auto", "cpu", "cuda"], "transcribe_device",
                                         {"auto": "Auto", "cpu": "CPU", "cuda": "CUDA GPU"}))
        f.addRow("Unload model when idle", combo(list(MODEL_UNLOAD_TIMEOUTS), "model_unload_timeout"))
        words = QLineEdit(", ".join(s.custom_words))
        words.setPlaceholderText("Comma-separated, e.g. ChargeBee, Kubernetes")
        words.editingFinished.connect(
            lambda: self._set(custom_words=[w.strip() for w in words.text().split(",") if w.strip()]))
        f.addRow("Custom words", words)
        thr = QDoubleSpinBox()
        thr.setRange(0.0, 1.0)
        thr.setSingleStep(0.01)
        thr.setValue(s.word_correction_threshold)
        thr.valueChanged.connect(lambda v: self._set(word_correction_threshold=v))
        f.addRow("Word correction threshold", thr)
        f.addRow(check("Remove filler words (um, uh…)", "filler_word_removal_enabled"))
        fillers = QLineEdit(", ".join(s.custom_filler_words or []))
        fillers.setPlaceholderText("Leave empty for the built-in list")
        fillers.editingFinished.connect(lambda: self._set(
            custom_filler_words=[w.strip() for w in fillers.text().split(",") if w.strip()] or None))
        f.addRow("Custom filler words", fillers)

        app = QGroupBox("App")
        f = QFormLayout(app)
        f.addRow("Overlay position", combo(OVERLAY_POSITIONS, "overlay_position", {**LABELS, "none": "Hidden"}))
        f.addRow(check("Keep the microphone open (faster start)", "always_on_microphone"))
        f.addRow(check("Mute system audio while recording", "mute_while_recording"))
        f.addRow(check("Start hidden", "start_hidden"))
        f.addRow(check("Show tray icon", "show_tray_icon"))
        f.addRow("Hold threshold", spin("hold_threshold_ms", 50, 2000, " ms"))
        f.addRow("Keep recordings", combo(RECORDING_RETENTION, "recording_retention_period"))
        f.addRow("History limit", spin("history_limit", 0, 1000))
        f.addRow(check("Debug logging", "debug_mode"))
        return _page(out, tr, app)

    # ------------------------------------------------------------------ History
    def _history(self) -> QWidget:
        w = QWidget()
        lay = QVBoxLayout(w)
        self._hist = QListWidget()
        self._hist.setWordWrap(True)
        row = QHBoxLayout()
        buttons = {name: QPushButton(name) for name in ("Copy", "Star", "Play", "Delete", "Open folder")}
        for b in buttons.values():
            row.addWidget(b)
        lay.addWidget(self._hist, 1)
        lay.addLayout(row)
        buttons["Copy"].clicked.connect(self._hist_copy)
        buttons["Star"].clicked.connect(lambda: self._hist_do(self.app.history.toggle_saved))
        buttons["Delete"].clicked.connect(lambda: self._hist_do(self.app.history.delete))
        buttons["Play"].clicked.connect(self._hist_play)
        buttons["Open folder"].clicked.connect(
            lambda: QDesktopServices.openUrl(QUrl.fromLocalFile(str(self.app.history.recordings_dir))))
        self.refresh_history()
        return w

    def refresh_history(self) -> None:
        if not hasattr(self, "_hist"):
            return
        self._hist.clear()
        for e in self.app.history.entries():
            when = datetime.fromtimestamp(e.timestamp).strftime("%Y-%m-%d %H:%M")
            item = QListWidgetItem(f"{'★ ' if e.saved else ''}{when}\n{e.display_text or '(no speech)'}")
            item.setData(Qt.UserRole, e)
            self._hist.addItem(item)

    def _selected_entry(self):
        it = self._hist.currentItem()
        return it.data(Qt.UserRole) if it else None

    def _hist_copy(self) -> None:
        if e := self._selected_entry():
            QGuiApplication.clipboard().setText(e.display_text)

    def _hist_do(self, fn) -> None:
        if e := self._selected_entry():
            fn(e.id)
            self.refresh_history()

    def _hist_play(self) -> None:
        e = self._selected_entry()
        if e and (p := self.app.history.audio_path(e)):
            import sounddevice as sd
            import soundfile as sf

            data, rate = sf.read(p, dtype="float32")
            sd.play(data, rate)

    # ------------------------------------------------------------------ About
    def _about(self) -> QWidget:
        from ..settings import config_dir, data_dir

        lbl = QLabel(
            f"<h2>Handy (Python) {__version__}</h2>"
            "<p>A free, open source, offline speech-to-text app. Python port of "
            "<a href='https://github.com/cjpais/Handy'>cjpais/Handy</a>.</p>"
            f"<p>Settings: <code>{config_dir()}</code><br>Data: <code>{data_dir()}</code></p>"
        )
        lbl.setOpenExternalLinks(True)
        lbl.setTextInteractionFlags(Qt.TextBrowserInteraction)
        return _page(lbl)
