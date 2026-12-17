#!/usr/bin/python3
"""Astra Remote. Local, fixed-action controller for the isolated HY300."""
import argparse
import os
from collections import deque
from pathlib import Path

from PyQt5.QtCore import QPoint, QProcess, Qt, QTimer
from PyQt5.QtGui import QColor, QFont, QIcon, QKeySequence, QLinearGradient, QPainter, QPolygon
from PyQt5.QtWidgets import (QApplication, QGridLayout, QHBoxLayout, QLabel,
                             QPushButton, QShortcut, QVBoxLayout, QWidget)

CONNECT = str(Path(__file__).resolve().with_name("connect.sh"))
CODES = {"Up": 19, "Down": 20, "Left": 21, "Right": 22, "OK": 23, "Back": 4,
         "Home": 3, "Vol −": 25, "Vol +": 24, "Mute": 164, "Play / pause": 85}
APPS = {"Astra Home": "local.astra.screen/.Main",
        "Astra Media": "local.astra.media/.Main",
        "HDMI": "com.softwinner.awsource/.MainActivity",
        "Files": "com.hisilicon.explorer/.activity.MainExplorerActivity",
        "Projector": "com.htc.luminaos/.activity.settings.MainSettingActivity"}
KEYS = {"Up": "Up", "Down": "Down", "Left": "Left", "Right": "Right",
        "Return": "OK", "Enter": "OK", "Esc": "Back", "Space": "Play / pause",
        "Home": "Home", "M": "Mute", "+": "Vol +", "-": "Vol −", "A": "Astra Home", "W": "Astra Media"}


def command(action, port):
    if type(port) is not int or not 1 <= port <= 65535:
        raise ValueError("Invalid port")
    target = ["adb", "-P", "5041", "-s", f"10.77.42.10:{port}", "shell"]
    if action in CODES:
        return target + ["input", "keyevent", str(CODES[action])]
    return target + ["am", "start", "-n", APPS[action]]


class Banner(QLabel):
    def paintEvent(self, event):
        p = QPainter(self)
        p.setRenderHint(QPainter.Antialiasing)
        p.setPen(Qt.NoPen)
        g = QLinearGradient(0, 0, self.width(), 0)
        g.setColorAt(0, QColor("#112d40"))
        g.setColorAt(1, QColor("#3c6675"))
        p.setBrush(g)
        p.drawRoundedRect(self.rect(), 17, 17)
        p.save()
        p.translate(self.width()-325, 0)
        p.setBrush(QColor("#ffd18e"))
        p.drawEllipse(QPoint(258, 44), 25, 25)
        for color, coords in [
            ("#bc8371", [(155, 82), (221, 30), (282, 82)]),
            ("#355466", [(127, 82), (194, 43), (206, 53), (221, 30), (257, 82)]),
            ("#1b394b", [(195, 82), (238, 61), (255, 68), (299, 29), (325, 51), (325, 82)]),
            ("#112d40", [(125, 82), (164, 62), (227, 75), (281, 63), (325, 43), (325, 82)])]:
            p.setBrush(QColor(color))
            p.drawPolygon(QPolygon([QPoint(x, y) for x, y in coords]))
        p.restore()
        p.setPen(QColor("#ffd18e"))
        p.setFont(QFont("DejaVu Sans", 9, QFont.Bold))
        p.drawText(18, 28, "✦  A S T R A")
        p.setFont(QFont("DejaVu Sans", 15))
        p.setPen(QColor("#fff7e7"))
        p.drawText(17, 58, "HY300 Ultra")


class Remote(QWidget):
    def __init__(self, port=5555, preview=False):
        super().__init__()
        self.setWindowTitle("Astra Remote")
        self.setWindowIcon(QIcon(str(Path(__file__).with_name("astra.svg"))))
        self.setFixedWidth(364)
        self.port, self.preview = port, preview
        self.online = False
        self.pending = deque(maxlen=4)
        self.job = None
        self.buttons = {}
        self.setStyleSheet("""
            QWidget { background:#091c2a; color:#fff7e7; font:14px 'DejaVu Sans'; }
            QPushButton { background:#193745; border:1px solid #284958; border-radius:14px;
                          font-weight:600; min-height:42px; padding:0 6px; }
            QPushButton:hover { background:#285461; border-color:#94d9d0; }
            QPushButton#gold { color:#102531; background:#ffd18e; border-color:#ffd18e; }
            QPushButton#gold:hover { background:#ffe1b2; }
            QPushButton#arrow { color:#94d9d0; font-size:24px; border-radius:20px; }
            QPushButton:pressed, QPushButton#gold:pressed { background:#55909a; }
            QPushButton:disabled { color:#58727b; border-color:#193745; }
            QPushButton#retry { font-size:12px; min-height:28px; border-radius:10px; }
            QLabel { font-size:12px; color:#94d9d0; }
        """)
        column = QVBoxLayout(self)
        column.setContentsMargins(18, 18, 18, 16)
        column.setSpacing(10)
        banner = Banner()
        banner.setFixedHeight(82)
        column.addWidget(banner)
        line = QHBoxLayout()
        self.status = QLabel()
        self.retry = QPushButton("Reconnect")
        self.retry.setObjectName("retry")
        self.retry.setFocusPolicy(Qt.NoFocus)
        self.retry.clicked.connect(self.connect_device)
        line.addWidget(self.status, 1)
        line.addWidget(self.retry)
        column.addLayout(line)

        def button(action, label=None, style=""):
            b = QPushButton(label or action)
            b.setObjectName(style)
            b.setAccessibleName(action)
            b.setToolTip(action)
            b.setFocusPolicy(Qt.NoFocus)
            b.clicked.connect(lambda: self.send(action))
            self.buttons[action] = b
            return b

        def row(*actions):
            layout = QHBoxLayout()
            for action in actions:
                layout.addWidget(button(action), 14 if action == "Play / pause" else 10)
            column.addLayout(layout)

        top = QHBoxLayout()
        top.addWidget(button("Astra Home", "✦  Astra Home", "gold"), 1)
        top.addWidget(button("Astra Media", "▶  Astra Media"), 1)
        column.addLayout(top)
        row("HDMI", "Files", "Projector")
        column.addSpacing(3)
        pad = QGridLayout()
        pad.setSpacing(6)
        for action, label, y, x in [("Up", "↑", 0, 1), ("Left", "←", 1, 0),
                                    ("OK", "OK", 1, 1), ("Right", "→", 1, 2),
                                    ("Down", "↓", 2, 1)]:
            b = button(action, label, "arrow" if action != "OK" else "gold")
            b.setFixedSize(62, 56)
            pad.addWidget(b, y, x)
        column.addLayout(pad)
        column.setAlignment(pad, Qt.AlignHCenter)
        column.addSpacing(3)
        row("Back", "Home", "Play / pause")
        row("Vol −", "Mute", "Vol +")
        hints = QLabel("Arrows navigate    ·    Enter selects    ·    Esc returns")
        hints.setAlignment(Qt.AlignCenter)
        hints.setStyleSheet("color:#adc3c8; font-size:11px; padding-top:5px")
        column.addWidget(hints)
        for key, action in KEYS.items():
            shortcut = QShortcut(QKeySequence(key), self)
            shortcut.activated.connect(self.buttons[action].animateClick)
            shortcut.setAutoRepeat(False)
        self.connect_device()

    def set_state(self, online, message):
        self.online = online
        self.status.setText(message)
        self.retry.setEnabled(self.job is None and not self.preview)
        for b in self.buttons.values():
            b.setEnabled(online)

    def connect_device(self):
        if self.preview:
            self.set_state(True, "Preview  ·  No device")
        elif self.job is None:
            self.start([CONNECT, str(self.port)], None)
            self.set_state(False, "Checking ProjectorLab…")

    def send(self, action):
        if not self.online:
            return
        if self.preview:
            self.status.setText("Preview  ·  " + action)
        elif self.job is None:
            self.start(command(action, self.port), action)
        elif len(self.pending) < self.pending.maxlen:
            self.pending.append(action)

    def start(self, args, action):
        job = self.job = QProcess(self)
        self.retry.setEnabled(False)
        timer = QTimer(job)
        timer.setSingleShot(True)
        timer.timeout.connect(job.kill)

        def done(code, status):
            if self.job is not job:
                return
            timer.stop()
            data = bytes(job.readAllStandardOutput()).strip()
            errors = bytes(job.readAllStandardError())
            self.job = None
            job.deleteLater()
            ok = code == 0 and status == QProcess.NormalExit
            if action is None:
                ok = ok and data.splitlines()[-1:] == [f"10.77.42.10:{self.port}".encode()]
            if not ok:
                self.pending.clear()
                self.set_state(False, "Offline  ·  Check ProjectorLab")
                return
            if b"Error:" in data + errors or b"Exception" in data + errors:
                self.pending.clear()
                self.set_state(True, "Action unavailable")
                return
            self.set_state(True, "●  Connected" + ("  ·  " + action if action else ""))
            if self.pending:
                self.send(self.pending.popleft())

        job.finished.connect(done)
        job.errorOccurred.connect(lambda err: done(1, QProcess.CrashExit)
                                  if err == QProcess.FailedToStart else None)
        timer.start(24000 if action is None else 6000)
        job.start(args[0], args[1:])

    def closeEvent(self, event):
        self.pending.clear()
        if self.job:
            self.job.kill()
        super().closeEvent(event)


if __name__ == "__main__":
    # A desktop launcher may lack the Android SDK entry from the login shell.
    sdk = Path(os.environ.get("ANDROID_HOME", Path.home() / "Android/Sdk"))
    if (sdk / "platform-tools/adb").is_file():
        os.environ["PATH"] = str(sdk / "platform-tools") + os.pathsep + os.environ["PATH"]
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, default=5555)
    parser.add_argument("--preview", action="store_true", help="Offline preview with no ADB calls")
    options = parser.parse_args()
    if not 1 <= options.port <= 65535:
        parser.error("Invalid port")
    app = QApplication([])
    panel = Remote(options.port, options.preview)
    panel.show()
    raise SystemExit(app.exec_())
