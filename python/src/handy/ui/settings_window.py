"""Settings window. Replaces the React settings UI (src/components/settings/*)."""

from __future__ import annotations

import dataclasses
import sys
import logging
import threading
import uuid
from datetime import datetime
from typing import TYPE_CHECKING

from PySide6.QtCore import QObject, Qt, QUrl, Signal
from PySide6.QtGui import QDesktopServices, QGuiApplication, QIcon
from PySide6.QtWidgets import (
    QCheckBox, QComboBox, QDoubleSpinBox, QFileDialog, QFormLayout, QGroupBox, QHBoxLayout, QLabel,
    QLineEdit, QListWidget, QListWidgetItem, QMainWindow, QMessageBox, QPlainTextEdit, QProgressBar,
    QPushButton, QScrollArea, QSlider, QSpinBox, QSplitter, QStackedWidget, QVBoxLayout, QWidget,
)

from .. import __version__, audio, llm, models, paste
from ..settings import (
    AUTO_SUBMIT_KEYS, CLIPBOARD_HANDLING, MODEL_UNLOAD_TIMEOUTS, OVERLAY_POSITIONS, PASTE_METHODS,
    RECORDING_RETENTION, SHORTCUT_ACTIVATIONS, SOUND_THEMES, LLMPrompt,
)

if TYPE_CHECKING:
    from .app import HandyApp

log = logging.getLogger(__name__)

LANGUAGES = [
    ("auto", "Auto detect"), ("en", "English"), ("zh", "Chinese"), ("de", "German"), ("es", "Spanish"),
    ("ru", "Russian"), ("ko", "Korean"), ("fr", "French"), ("ja", "Japanese"), ("pt", "Portuguese"),
    ("tr", "Turkish"), ("pl", "Polish"), ("ca", "Catalan"), ("nl", "Dutch"), ("ar", "Arabic"),
    ("sv", "Swedish"), ("it", "Italian"), ("id", "Indonesian"), ("hi", "Hindi"), ("fi", "Finnish"),
    ("vi", "Vietnamese"), ("he", "Hebrew"), ("uk", "Ukrainian"), ("el", "Greek"), ("ms", "Malay"),
    ("cs", "Czech"), ("ro", "Romanian"), ("da", "Danish"), ("hu", "Hungarian"), ("ta", "Tamil"),
    ("no", "Norwegian"), ("th", "Thai"), ("ur", "Urdu"), ("hr", "Croatian"), ("bg", "Bulgarian"),
    ("lt", "Lithuanian"), ("la", "Latin"), ("fa", "Persian"), ("sk", "Slovak"), ("sl", "Slovenian"),
]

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
    sa = QScrollArea()
    sa.setWidgetResizable(True)
    sa.setWidget(inner)
    sa.setFrameShape(QScrollArea.NoFrame)
    return sa


class _Sig(QObject):
    progress = Signal(str, int, int)
    finished = Signal(str, str)  # model_id, error ("" on success)
    models_fetched = Signal(list, str)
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
            ("General", self._general), ("Models", self._models), ("Post Processing", self._post),
            ("Advanced", self._advanced), ("History", self._history), ("About", self._about),
        ]:
            self.nav.addItem(name)
            self.stack.addWidget(builder())
        self.nav.currentRowChanged.connect(self.stack.setCurrentIndex)
        self.nav.setCurrentRow(0 if self.store.get().selected_model else 1)

        split = QSplitter()
        split.addWidget(self.nav)
        split.addWidget(self.stack)
        split.setStretchFactor(1, 1)
        self.setCentralWidget(split)

        self.sig.progress.connect(self._on_progress)
        self.sig.finished.connect(self._on_download_finished)
        self.sig.models_fetched.connect(self._on_models_fetched)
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
        if paste.is_wayland():
            form.addRow(QLabel("<i>Wayland: global keys may not be visible to Handy. Bind "
                               "<code>handy --toggle-transcription</code> in your compositor.</i>"))

        abox = QGroupBox("Sound")
        aform = QFormLayout(abox)
        mic = _combo([("default", "Default")] + [(d, d) for d in audio.list_input_devices()],
                     s.selected_microphone or "default")
        mic.currentIndexChanged.connect(
            lambda: self._set(selected_microphone=None if mic.currentData() == "default" else mic.currentData()))
        aform.addRow("Microphone", mic)
        lang = _combo(LANGUAGES, s.selected_language)
        lang.currentIndexChanged.connect(lambda: self._set(selected_language=lang.currentData()))
        aform.addRow("Language", lang)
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
        return _page(box, abox)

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

    # ------------------------------------------------------------------ Post processing
    def _post(self) -> QWidget:
        s = self.store.get()
        enable = QCheckBox("Enable post-processing (adds the “Transcribe with Post-Processing” shortcut)")
        enable.setChecked(s.post_process_enabled)
        enable.toggled.connect(lambda v: self._set(post_process_enabled=v))

        g = QGroupBox("Provider")
        form = QFormLayout(g)
        self._provider = _combo([(p.id, p.label) for p in s.post_process_providers], s.post_process_provider_id)
        self._base_url = QLineEdit()
        self._api_key = QLineEdit()
        self._api_key.setEchoMode(QLineEdit.Password)
        self._llm_model = QComboBox()
        self._llm_model.setEditable(True)
        refresh = QPushButton("Fetch models")
        mrow = QHBoxLayout()
        mrow.addWidget(self._llm_model, 1)
        mrow.addWidget(refresh)
        mw = QWidget()
        mw.setLayout(mrow)
        form.addRow("Provider", self._provider)
        form.addRow("Base URL", self._base_url)
        form.addRow("API key", self._api_key)
        form.addRow("Model", mw)
        self._provider.currentIndexChanged.connect(self._load_provider)
        self._base_url.editingFinished.connect(self._save_base_url)
        self._api_key.editingFinished.connect(self._save_api_key)
        self._llm_model.currentTextChanged.connect(self._save_llm_model)
        refresh.clicked.connect(self._fetch_models)

        pg = QGroupBox("Prompt")
        play = QVBoxLayout(pg)
        prow = QHBoxLayout()
        self._prompt_sel = QComboBox()
        add = QPushButton("New")
        rm = QPushButton("Delete")
        prow.addWidget(self._prompt_sel, 1)
        prow.addWidget(add)
        prow.addWidget(rm)
        self._prompt_name = QLineEdit()
        self._prompt_text = QPlainTextEdit()
        self._prompt_text.setMinimumHeight(220)
        save = QPushButton("Save prompt")
        play.addLayout(prow)
        play.addWidget(QLabel("Name"))
        play.addWidget(self._prompt_name)
        play.addWidget(QLabel("Prompt (${output} is replaced by the transcript)"))
        play.addWidget(self._prompt_text)
        play.addWidget(save)
        self._prompt_sel.currentIndexChanged.connect(self._load_prompt)
        add.clicked.connect(self._new_prompt)
        rm.clicked.connect(self._delete_prompt)
        save.clicked.connect(self._save_prompt)

        self._loading_provider = False
        self._load_provider()
        self._reload_prompts()
        return _page(enable, g, pg)

    def _current_provider(self):
        pid = self._provider.currentData()
        return next(p for p in self.store.get().post_process_providers if p.id == pid)

    def _load_provider(self) -> None:
        self._loading_provider = True
        s = self.store.get()
        p = self._current_provider()
        if s.post_process_provider_id != p.id:
            self._set(post_process_provider_id=p.id)
        self._base_url.setText(p.base_url)
        self._base_url.setEnabled(p.allow_base_url_edit)
        self._api_key.setText(s.post_process_api_keys.get(p.id, ""))
        self._llm_model.clear()
        self._llm_model.setEditText(s.post_process_models.get(p.id, ""))
        self._loading_provider = False

    def _save_base_url(self) -> None:
        p = self._current_provider()
        provs = [dataclasses.replace(x, base_url=self._base_url.text().strip()) if x.id == p.id else x
                 for x in self.store.get().post_process_providers]
        self._set(post_process_providers=provs)

    def _save_api_key(self) -> None:
        keys = dict(self.store.get().post_process_api_keys)
        keys[self._current_provider().id] = self._api_key.text().strip()
        self._set(post_process_api_keys=keys)

    def _save_llm_model(self, text: str) -> None:
        if self._loading_provider:
            return
        ms = dict(self.store.get().post_process_models)
        ms[self._current_provider().id] = text.strip()
        self._set(post_process_models=ms)

    def _fetch_models(self) -> None:
        p = self._current_provider()
        key = self.store.get().post_process_api_keys.get(p.id, "")

        def run():
            try:
                self.sig.models_fetched.emit(sorted(llm.fetch_models(p, key)), "")
            except Exception as e:
                self.sig.models_fetched.emit([], str(e))

        threading.Thread(target=run, daemon=True).start()

    def _on_models_fetched(self, ids: list, err: str) -> None:
        if err:
            QMessageBox.warning(self, "Could not fetch models", err)
            return
        current = self._llm_model.currentText()
        self._loading_provider = True
        self._llm_model.clear()
        self._llm_model.addItems(ids)
        self._llm_model.setEditText(current)
        self._loading_provider = False

    def _reload_prompts(self, select: str | None = None) -> None:
        s = self.store.get()
        self._prompt_sel.blockSignals(True)
        self._prompt_sel.clear()
        for p in s.post_process_prompts:
            self._prompt_sel.addItem(p.name, p.id)
        self._prompt_sel.setCurrentIndex(max(0, self._prompt_sel.findData(select or s.post_process_selected_prompt_id)))
        self._prompt_sel.blockSignals(False)
        self._load_prompt()

    def _load_prompt(self) -> None:
        pid = self._prompt_sel.currentData()
        p = next((x for x in self.store.get().post_process_prompts if x.id == pid), None)
        self._prompt_name.setText(p.name if p else "")
        self._prompt_text.setPlainText(p.prompt if p else "")
        if pid and pid != self.store.get().post_process_selected_prompt_id:
            self._set(post_process_selected_prompt_id=pid)

    def _new_prompt(self) -> None:
        p = LLMPrompt(f"prompt_{uuid.uuid4().hex[:8]}", "New prompt", "${output}")
        self._set(post_process_prompts=self.store.get().post_process_prompts + [p], post_process_selected_prompt_id=p.id)
        self._reload_prompts(p.id)

    def _delete_prompt(self) -> None:
        pid = self._prompt_sel.currentData()
        rest = [p for p in self.store.get().post_process_prompts if p.id != pid]
        self._set(post_process_prompts=rest, post_process_selected_prompt_id=rest[0].id if rest else None)
        self._reload_prompts()

    def _save_prompt(self) -> None:
        pid = self._prompt_sel.currentData()
        prompts = [LLMPrompt(p.id, self._prompt_name.text().strip() or p.name, self._prompt_text.toPlainText())
                   if p.id == pid else p for p in self.store.get().post_process_prompts]
        self._set(post_process_prompts=prompts)
        self._reload_prompts(pid)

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
