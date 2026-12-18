"""Recording overlay pill. Port of overlay.rs + src/overlay/RecordingOverlay.tsx."""

from __future__ import annotations

from collections import deque

from PySide6.QtCore import QRectF, Qt, QTimer, Signal
from PySide6.QtGui import QColor, QFont, QGuiApplication, QPainter, QPainterPath
from PySide6.QtWidgets import QWidget

W, H = 220, 40
BARS = 16


class RecordingOverlay(QWidget):
    cancel_clicked = Signal()

    def __init__(self):
        super().__init__(None, Qt.FramelessWindowHint | Qt.WindowStaysOnTopHint | Qt.Tool
                         | Qt.WindowDoesNotAcceptFocus | Qt.X11BypassWindowManagerHint)
        self.setAttribute(Qt.WA_TranslucentBackground)
        self.setAttribute(Qt.WA_ShowWithoutActivating)
        self.setFixedSize(W, H)
        self._state = "idle"
        self._message = ""
        self._levels: deque[float] = deque([0.0] * BARS, maxlen=BARS)
        self._pending = 0.0
        self._position = "bottom"
        self._tick = QTimer(self, interval=50, timeout=self._advance)
        self._hide_timer = QTimer(self, singleShot=True, timeout=self.hide)

    def set_position(self, position: str) -> None:
        self._position = position

    def _place(self) -> None:
        screen = QGuiApplication.screenAt(self.cursor().pos()) or QGuiApplication.primaryScreen()
        g = screen.availableGeometry()
        y = g.top() + 46 if self._position == "top" else g.bottom() - H - 46
        self.move(g.center().x() - W // 2, y)

    def push_level(self, rms: float) -> None:
        self._pending = max(self._pending, min(1.0, rms * 12))

    def _advance(self) -> None:
        self._levels.append(self._pending)
        self._pending *= 0.4
        self.update()

    def show_state(self, state: str, message: str = "") -> None:
        self._state, self._message = state, message
        if self._position == "none" or state == "idle":
            self._tick.stop()
            self.hide()
            return
        self._hide_timer.stop()
        if state == "recording":
            self._levels.extend([0.0] * BARS)
            self._tick.start()
        else:
            self._tick.stop()
        self._place()
        self.show()
        self.raise_()
        self.update()
        if state in ("error", "warning"):
            self._hide_timer.start(3500)

    def mousePressEvent(self, e) -> None:  # the ✕ on the right cancels
        if e.position().x() > W - 34 and self._state in ("recording", "transcribing", "post_processing"):
            self.cancel_clicked.emit()

    def paintEvent(self, _e) -> None:
        p = QPainter(self)
        p.setRenderHint(QPainter.Antialiasing)
        path = QPainterPath()
        path.addRoundedRect(QRectF(0.5, 0.5, W - 1, H - 1), H / 2, H / 2)
        p.fillPath(path, QColor(0, 0, 0, 215))
        accent = QColor("#FAA2CA")  # Handy's pink
        if self._state == "recording":
            p.setBrush(QColor("#ff4d4d"))
            p.setPen(Qt.NoPen)
            p.drawEllipse(16, H // 2 - 5, 10, 10)
            bw, gap, x0 = 6, 3, 40
            for i, lvl in enumerate(self._levels):
                h = 4 + lvl * (H - 16)
                p.setBrush(accent)
                p.drawRoundedRect(QRectF(x0 + i * (bw + gap), (H - h) / 2, bw, h), 3, 3)
        else:
            p.setPen(QColor("white") if self._state not in ("error",) else QColor("#ff8080"))
            f = QFont()
            f.setPixelSize(12)
            p.setFont(f)
            label = self._message or {"transcribing": "Transcribing…", "post_processing": "Processing…"}.get(
                self._state, self._state.title())
            p.drawText(QRectF(18, 0, W - 56, H), Qt.AlignVCenter | Qt.AlignLeft,
                       p.fontMetrics().elidedText(label, Qt.ElideRight, W - 56))
        if self._state in ("recording", "transcribing", "post_processing"):
            p.setPen(QColor(255, 255, 255, 170))
            f = QFont()
            f.setPixelSize(14)
            p.setFont(f)
            p.drawText(QRectF(W - 34, 0, 24, H), Qt.AlignCenter, "✕")
        p.end()
