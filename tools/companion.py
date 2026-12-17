#!/usr/bin/python3
"""Astra Companion — PyQt5 laptop library manager & media session launcher.

Manages user-approved local video files/folders, runs Astra Media Server on
either loopback (M2 managed ADB reverse tunnel) or ProjectorLab TLS (M3),
displays the one-time 6-digit pairing code and TLS SPKI pin, and supports
instant revocation and watch-history clearing.
"""
from __future__ import annotations

import argparse
import os
import subprocess
import sys
import threading
import time
from pathlib import Path

from PyQt5.QtCore import QPoint, Qt, QTimer, pyqtSignal
from PyQt5.QtGui import QColor, QFont, QIcon, QLinearGradient, QPainter, QPolygon
from PyQt5.QtWidgets import (
    QApplication,
    QFileDialog,
    QInputDialog,
    QHBoxLayout,
    QLabel,
    QListWidget,
    QMessageBox,
    QPushButton,
    QVBoxLayout,
    QWidget,
)

ROOT = Path(__file__).resolve().parents[1]
TOOLS = Path(__file__).resolve().parent
if str(TOOLS) not in sys.path:
    sys.path.insert(0, str(TOOLS))

import astra_server
import cast
import library
import tls_session

CONNECT = str(TOOLS / "connect.sh")
LAB_REVERSE_PORT = 18080


class CompanionBanner(QLabel):
    def paintEvent(self, event):
        p = QPainter(self)
        p.setRenderHint(QPainter.Antialiasing)
        p.setPen(Qt.NoPen)
        g = QLinearGradient(0, 0, self.width(), 0)
        g.setColorAt(0, QColor("#0d2638"))
        g.setColorAt(1, QColor("#2c5a6c"))
        p.setBrush(g)
        p.drawRoundedRect(self.rect(), 16, 16)
        p.save()
        p.translate(self.width() - 320, 0)
        p.setBrush(QColor("#ffd18e"))
        p.drawEllipse(QPoint(254, 42), 24, 24)
        for color, coords in [
            ("#bc8371", [(150, 82), (218, 28), (280, 82)]),
            ("#355466", [(122, 82), (190, 41), (205, 52), (218, 28), (254, 82)]),
            ("#112d40", [(120, 82), (160, 60), (225, 74), (278, 62), (320, 42), (320, 82)]),
        ]:
            p.setBrush(QColor(color))
            p.drawPolygon(QPolygon([QPoint(x, y) for x, y in coords]))
        p.restore()
        p.setPen(QColor("#ffd18e"))
        p.setFont(QFont("DejaVu Sans", 9, QFont.Bold))
        p.drawText(18, 28, "✦  A S T R A   M E D I A")
        p.setFont(QFont("DejaVu Sans", 15, QFont.Bold))
        p.setPen(QColor("#fff7e7"))
        p.drawText(18, 56, "Laptop Companion")


class CompanionWindow(QWidget):
    status_changed = pyqtSignal(str)

    def __init__(self, store: library.MediaLibraryStore | None = None, preview: bool = False, adb_port: int = 5555):
        super().__init__()
        self.store = store or library.MediaLibraryStore()
        self.preview = preview
        self.adb_port = adb_port
        self._srv_cm = None
        self._srv = None
        self._srv_thread = None
        self._adb_target = None
        self._cast_session = None

        self.setWindowTitle("Astra Media Companion")
        icon = TOOLS / "astra.svg"
        if icon.is_file():
            self.setWindowIcon(QIcon(str(icon)))
        self.resize(520, 620)
        self.setStyleSheet("""
            QWidget { background:#091c2a; color:#fff7e7; font:13px 'DejaVu Sans'; }
            QPushButton { background:#193745; border:1px solid #2a4e5e; border-radius:12px;
                          font-weight:600; min-height:36px; padding:0 12px; }
            QPushButton:hover { background:#285461; border-color:#94d9d0; }
            QPushButton#gold { color:#102531; background:#ffd18e; border-color:#ffd18e; }
            QPushButton#gold:hover { background:#ffe1b2; }
            QPushButton#danger { color:#fff7e7; background:#5a2631; border-color:#8c3d4d; }
            QPushButton#danger:hover { background:#743240; }
            QPushButton:disabled { color:#5a727c; border-color:#152c38; background:#102531; }
            QListWidget { background:#0f2635; border:1px solid #244757; border-radius:12px; padding:6px; }
            QListWidget::item { padding:6px 8px; border-radius:6px; }
            QListWidget::item:selected { background:#244e5e; color:#ffd18e; }
            QLabel#muted { color:#94d9d0; font-size:12px; }
            QLabel#code { color:#ffd18e; font-size:28px; font-weight:700; letter-spacing:6px;
                          background:#0f2635; border:1px solid #2b5567; border-radius:14px; padding:10px; }
        """)

        layout = QVBoxLayout(self)
        layout.setContentsMargins(18, 18, 18, 16)
        layout.setSpacing(10)

        banner = CompanionBanner()
        banner.setFixedHeight(80)
        layout.addWidget(banner)

        self.status_label = QLabel("Idle · Select approved videos, then start a session.")
        self.status_label.setObjectName("muted")
        self.status_label.setWordWrap(True)
        layout.addWidget(self.status_label)

        # Pairing code display
        self.code_label = QLabel("— — — — — —")
        self.code_label.setObjectName("code")
        self.code_label.setAlignment(Qt.AlignCenter)
        layout.addWidget(self.code_label)

        self.pin_label = QLabel("TLS Pin: (inactive)")
        self.pin_label.setObjectName("muted")
        self.pin_label.setAlignment(Qt.AlignCenter)
        layout.addWidget(self.pin_label)

        # Session controls
        row_srv = QHBoxLayout()
        self.btn_start_lab = QPushButton("Start Lab Session (ADB)")
        self.btn_start_lab.setObjectName("gold")
        self.btn_start_lab.clicked.connect(lambda: self.start_session("loopback"))
        self.btn_start_tls = QPushButton("Start Direct TLS (ProjectorLab)")
        self.btn_start_tls.clicked.connect(lambda: self.start_session("projlab"))
        self.btn_stop = QPushButton("Stop & Revoke")
        self.btn_stop.setObjectName("danger")
        self.btn_stop.setEnabled(False)
        self.btn_stop.clicked.connect(self.stop_session)
        row_srv.addWidget(self.btn_start_lab)
        row_srv.addWidget(self.btn_start_tls)
        row_srv.addWidget(self.btn_stop)
        layout.addLayout(row_srv)

        row_code = QHBoxLayout()
        self.btn_rotate = QPushButton("New Pairing Code")
        self.btn_rotate.setEnabled(False)
        self.btn_rotate.clicked.connect(self.rotate_code)
        self.btn_launch = QPushButton("Pair & Open on Projector")
        self.btn_launch.setEnabled(not preview)
        self.btn_launch.clicked.connect(self.autopair_projector)
        row_code.addWidget(self.btn_rotate)
        self.btn_cast = QPushButton("Cast Laptop Window")
        self.btn_cast.setEnabled(False)
        self.btn_cast.clicked.connect(self.toggle_cast)
        row_code.addWidget(self.btn_launch)
        row_code.addWidget(self.btn_cast)
        layout.addLayout(row_code)

        # Library list
        hdr = QLabel("Approved Local Library")
        hdr.setStyleSheet("font-weight:700; color:#fff7e7; padding-top:4px;")
        layout.addWidget(hdr)

        self.list_widget = QListWidget()
        layout.addWidget(self.list_widget, 1)

        row_lib = QHBoxLayout()
        self.btn_add_files = QPushButton("+ Add Video Files")
        self.btn_add_files.clicked.connect(self.add_files)
        self.btn_add_dir = QPushButton("+ Add Folder")
        self.btn_add_dir.clicked.connect(self.add_folder)
        self.btn_clear_hist = QPushButton("Clear Watch History")
        self.btn_clear_hist.clicked.connect(self.clear_history)
        row_lib.addWidget(self.btn_add_files)
        row_lib.addWidget(self.btn_add_dir)
        row_lib.addWidget(self.btn_clear_hist)
        layout.addLayout(row_lib)

        self.status_changed.connect(self.status_label.setText)
        self.refresh_library()

        self._poll = QTimer(self)
        self._poll.timeout.connect(self._update_code_display)
        self._poll.start(1000)

    def refresh_library(self):
        self.list_widget.clear()
        cat, _ = self.store.build_session_catalog()
        items = cat["items"]
        for item in items:
            badge = "MOVIE" if item["kind"] == "movie" else f"S{item['season']:02d}E{item['episode']:02d}"
            strat = item["strategy"].upper()
            extras = []
            if item["has_subtitle"]:
                extras.append("SUB")
            if item["position_ms"] > 0:
                mins = item["position_ms"] // 60000
                extras.append(f"RESUME {mins}m")
            suffix = f"  [{', '.join(extras)}]" if extras else ""
            self.list_widget.addItem(f"[{badge} · {strat}]  {item['title']}{suffix}")
        if self._srv is not None:
            self._srv.refresh_catalog()

    def add_files(self):
        files, _ = QFileDialog.getOpenFileNames(
            self, "Select Approved Videos", str(Path.home()),
            "Videos (*.mp4 *.m4v *.mkv *.webm *.mov)",
        )
        if files:
            added = self.store.add_paths(files)
            self.refresh_library()
            self.status_label.setText(f"Added {len(added)} approved video(s).")

    def add_folder(self):
        folder = QFileDialog.getExistingDirectory(self, "Select Approved Media Folder", str(Path.home()))
        if folder:
            added = self.store.add_paths([folder])
            self.refresh_library()
            self.status_label.setText(f"Registered {len(added)} video(s) from selected folder.")

    def clear_history(self):
        n = self.store.clear_history()
        self.refresh_library()
        self.status_label.setText(f"Cleared {n} Continue Watching entry(s).")

    def start_session(self, mode: str):
        if self._srv is not None:
            return
        host = "127.0.0.1" if mode == "loopback" else tls_session.PROJLAB_IP
        use_tls = mode == "projlab"
        port = 0 if mode == "loopback" else tls_session.DEFAULT_MEDIA_PORT
        try:
            cm = astra_server.run_astra_server(
                self.store, host=host, port=port, use_tls=use_tls,
                check_interface=(not self.preview),
            )
            srv = cm.__enter__()
        except Exception as exc:
            self.status_label.setText(f"Cannot start {mode} server: {exc}")
            return

        if mode == "loopback" and not self.preview:
            try:
                target = subprocess.check_output(
                    ["bash", CONNECT, str(self.adb_port)], timeout=15
                ).decode().strip().splitlines()[-1]
                subprocess.run(
                    ["adb", "-P", "5041", "-s", target, "reverse",
                     f"tcp:{LAB_REVERSE_PORT}", f"tcp:{srv.server_port}"],
                    check=True, timeout=10,
                )
                self._adb_target = target
            except Exception as exc:
                cm.__exit__(None, None, None)
                self.status_label.setText(f"ADB reverse failed: {exc}")
                return

        self._srv_cm = cm
        self._srv = srv
        self._srv_thread = threading.Thread(target=srv.serve_forever, args=(0.05,), daemon=True)
        self._srv_thread.start()

        self.btn_start_lab.setEnabled(False)
        self.btn_start_tls.setEnabled(False)
        self.btn_stop.setEnabled(True)
        self.btn_rotate.setEnabled(True)
        self.btn_cast.setEnabled(not self.preview)
        if srv.tls_info:
            self.pin_label.setText(f"TLS SPKI Pin: {srv.tls_info['short_pin']}")
        else:
            self.pin_label.setText(f"Loopback Tunnel: 127.0.0.1:{LAB_REVERSE_PORT} → :{srv.server_port}")
        self._update_code_display()
        self.status_label.setText(
            f"Serving {len(srv.catalog_dict['items'])} item(s) ({mode}). Enter the 6-digit code on Astra Media."
        )

    def _update_code_display(self):
        if self._srv is None:
            self.code_label.setText("— — — — — —")
            return
        code = self._srv.sessions.pair_code
        if code:
            self.code_label.setText(" ".join(code))
        else:
            self.code_label.setText("PAIRED")

    def rotate_code(self):
        if self._srv is not None:
            self._srv.sessions.rotate_pair_code()
            self._update_code_display()
            self.status_label.setText("Generated fresh one-time pairing code.")

    def launch_projector_app(self):
        if self.preview:
            return
        try:
            target = self._adb_target or subprocess.check_output(
                ["bash", CONNECT, str(self.adb_port)], timeout=15
            ).decode().strip().splitlines()[-1]
            subprocess.run(
                ["adb", "-P", "5041", "-s", target, "shell", "am", "start", "-n", "local.astra.media/.Main"],
                check=True, timeout=10,
            )
            self.status_label.setText("Launched Astra Media on projector.")
        except Exception as exc:
            self.status_label.setText(f"Could not launch Astra Media: {exc}")

    def autopair_projector(self):
        if self.preview:
            return
        try:
            target = self._adb_target or subprocess.check_output(
                ["bash", CONNECT, str(self.adb_port)], timeout=15
            ).decode().strip().splitlines()[-1]
            adb = ["adb", "-P", "5041", "-s", target]
            subprocess.run(
                adb + ["shell", "am", "start", "-W", "-n", "local.astra.media/.Main"],
                check=True, timeout=15, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
            )
            if self._srv is None:
                self.status_label.setText("Opened Astra Media on projector (start a session to pair).")
                return
            code = self._srv.sessions.pair_code or self._srv.sessions.rotate_pair_code()
            time.sleep(0.9)
            if self._srv.tls_info is not None:
                subprocess.run(adb + ["shell", "input", "keyevent", "19"], check=True, timeout=6)
                subprocess.run(adb + ["shell", "input", "keyevent", "22"], check=True, timeout=6)
                time.sleep(0.2)
            for ch in code:
                subprocess.run(adb + ["shell", "input", "keyevent", str(7 + int(ch))], check=True, timeout=6)
            subprocess.run(adb + ["shell", "input", "keyevent", "66"], check=True, timeout=6)
            self._update_code_display()
            self.status_label.setText("Paired & opened Astra Media on projector!")
        except Exception as exc:
            self.status_label.setText(f"Could not pair Astra Media: {exc}")

    def toggle_cast(self):
        if self._srv is None:
            return
        if self._cast_session is not None:
            self._cast_session.stop()
            self._cast_session = None
            self._srv.cast_session = None
            self._srv.cast_window_id = None
            self._srv.cast_title = ""
            self.btn_cast.setText("Cast Laptop Window")
            self.status_label.setText("Stopped laptop window cast.")
            return
        windows = cast.list_x11_windows()
        if not windows:
            self.status_label.setText("No visible X11 windows found to cast.")
            return
        labels = [f"{w['name']} ({w['width']}x{w['height']})" for w in windows]
        choice, ok = QInputDialog.getItem(self, "Select Window to Cast", "Choose one laptop window:", labels, 0, False)
        if not ok:
            return
        win = windows[labels.index(choice)]
        cs = cast.CastSession()
        try:
            audio = cast.detect_desktop_audio_source()
            cs.start(mode="x11", geometry=(win["x"], win["y"], win["width"], win["height"]),
                     audio_source=audio, use_vaapi="auto")
            cs.wait_ready(timeout=10.0)
        except Exception as exc:
            cs.stop()
            self.status_label.setText(f"Cast start failed: {exc}")
            return
        self._cast_session = cs
        self._srv.cast_session = cs
        self._srv.cast_window_id = win["window_id"]
        self._srv.cast_title = win["name"]
        self.btn_cast.setText("Stop Window Cast")
        self.status_label.setText(f"Casting selected window: {win['name']}")

    def stop_session(self):
        if self._cast_session is not None:
            self._cast_session.stop()
            self._cast_session = None
        if self._adb_target:
            try:
                subprocess.run(
                    ["adb", "-P", "5041", "-s", self._adb_target, "reverse", "--remove", f"tcp:{LAB_REVERSE_PORT}"],
                    timeout=6, check=False, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                )
            except Exception:
                pass
            self._adb_target = None
        if self._srv is not None:
            self._srv.shutdown()
            if self._srv_thread is not None:
                self._srv_thread.join(timeout=3)
            self._srv_cm.__exit__(None, None, None)
            self._srv = None
            self._srv_cm = None
            self._srv_thread = None
        self.btn_start_lab.setEnabled(True)
        self.btn_start_tls.setEnabled(True)
        self.btn_stop.setEnabled(False)
        self.btn_rotate.setEnabled(False)
        self.btn_cast.setEnabled(False)
        self.btn_cast.setText("Cast Laptop Window")
        self.pin_label.setText("TLS Pin: (inactive)")
        self._update_code_display()
        self.status_label.setText("Session stopped, tokens revoked, tunnel removed.")

    def closeEvent(self, event):
        self.stop_session()
        super().closeEvent(event)


if __name__ == "__main__":
    sdk = Path(os.environ.get("ANDROID_HOME", Path.home() / "Android/Sdk"))
    if (sdk / "platform-tools/adb").is_file():
        os.environ["PATH"] = str(sdk / "platform-tools") + os.pathsep + os.environ["PATH"]
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--preview", action="store_true", help="Offline preview without ADB/interface checks")
    parser.add_argument("--port", type=int, default=5555)
    opts = parser.parse_args()
    app = QApplication([])
    win = CompanionWindow(preview=opts.preview, adb_port=opts.port)
    win.show()
    raise SystemExit(app.exec_())
