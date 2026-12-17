#!/usr/bin/env python3
"""M5 Astra Cast — isolated laptop-side playback & window-capture HLS bridge.

Captures either an explicitly chosen laptop X11 window (+ PipeWire/Pulse desktop
audio monitor) or a synthetic test-card stream on the laptop, encodes to
HY300-friendly 720p H.264/AAC rolling HLS segments (using GPU h264_vaapi when
available with automatic libx264 fallback), and restricts remote playback
controls to a fixed allowlist targeted strictly at the chosen window.

The projector never touches the internet, DNS, browser sessions, or arbitrary
URLs/keystrokes.
"""
from __future__ import annotations

import os
import re
import shutil
import subprocess
import tempfile
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
DEFAULT_CAST_DIR = ROOT / "private" / "cast-live"
SEGMENT_NAME_RE = re.compile(r"^(?:stream\.m3u8|seg_[0-9]{1,6}\.ts)$")
ALLOWED_WINDOW_CONTROLS = {
    "play_pause": "space",
    "seek_back": "Left",
    "seek_forward": "Right",
    "vol_up": "Up",
    "vol_down": "Down",
    "fullscreen": "f",
}
VAAPI_DEVICE = "/dev/dri/renderD128"
_vaapi_supported: bool | None = None


def validate_cast_filename(name: str) -> str:
    """Only allow the live playlist or numbered TS segments."""
    if not isinstance(name, str) or not SEGMENT_NAME_RE.fullmatch(name):
        raise ValueError("Disallowed cast artifact name")
    return name


def detect_vaapi_h264() -> bool:
    """Return True if /dev/dri/renderD128 supports h264_vaapi encoding."""
    global _vaapi_supported
    if _vaapi_supported is not None:
        return _vaapi_supported
    if not os.path.exists(VAAPI_DEVICE) or not shutil.which("ffmpeg"):
        _vaapi_supported = False
        return False
    try:
        subprocess.run(
            [
                "ffmpeg", "-v", "error", "-nostdin", "-y",
                "-init_hw_device", f"vaapi=va:{VAAPI_DEVICE}",
                "-f", "lavfi", "-i", "color=c=black:s=320x180:r=10",
                "-t", "0.2",
                "-vf", "format=nv12,hwupload",
                "-c:v", "h264_vaapi",
                "-f", "null", "-",
            ],
            check=True,
            timeout=6,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )
        _vaapi_supported = True
    except (OSError, subprocess.SubprocessError):
        _vaapi_supported = False
    return _vaapi_supported


def detect_desktop_audio_source() -> str | None:
    """Detect the PipeWire/Pulse default output sink monitor for desktop audio capture."""
    env = dict(os.environ)
    env.setdefault("XDG_RUNTIME_DIR", f"/run/user/{os.getuid()}")
    if shutil.which("wpctl"):
        try:
            out = subprocess.check_output(
                ["wpctl", "inspect", "@DEFAULT_AUDIO_SINK@"],
                env=env,
                stderr=subprocess.DEVNULL,
                timeout=3,
            ).decode(errors="replace")
            m = re.search(r'node\.name\s*=\s*"([^"]+)"', out)
            if m:
                node = m.group(1).strip()
                if re.fullmatch(r"[A-Za-z0-9._:/-]+", node):
                    return f"{node}.monitor"
        except (OSError, subprocess.SubprocessError):
            pass
    if shutil.which("pactl"):
        try:
            sink = subprocess.check_output(
                ["pactl", "get-default-sink"],
                env=env,
                stderr=subprocess.DEVNULL,
                timeout=3,
            ).decode(errors="replace").strip()
            if sink and re.fullmatch(r"[A-Za-z0-9._:/-]+", sink):
                return f"{sink}.monitor"
        except (OSError, subprocess.SubprocessError):
            pass
    return None


def list_x11_windows(display: str = ":0") -> list[dict]:
    """List visible top-level X11 windows on the laptop (laptop-side UI only)."""
    if not shutil.which("xdotool"):
        return []
    env = dict(os.environ, DISPLAY=display)
    try:
        ids = subprocess.check_output(
            ["xdotool", "search", "--onlyvisible", "--name", "."],
            env=env,
            stderr=subprocess.DEVNULL,
            timeout=5,
        ).decode().splitlines()
    except (OSError, subprocess.SubprocessError):
        return []

    windows = []
    for raw_id in ids[:40]:
        wid = raw_id.strip()
        if not wid.isdigit():
            continue
        try:
            name = subprocess.check_output(
                ["xdotool", "getwindowname", wid],
                env=env,
                stderr=subprocess.DEVNULL,
                timeout=2,
            ).decode(errors="replace").strip()
            geom = subprocess.check_output(
                ["xdotool", "getwindowgeometry", "--shell", wid],
                env=env,
                stderr=subprocess.DEVNULL,
                timeout=2,
            ).decode(errors="replace")
        except (OSError, subprocess.SubprocessError):
            continue
        kv = dict(line.split("=", 1) for line in geom.splitlines() if "=" in line)
        w = int(kv.get("WIDTH", 0) or 0)
        h = int(kv.get("HEIGHT", 0) or 0)
        if name and w >= 200 and h >= 120:
            windows.append({
                "window_id": wid,
                "name": "".join(c for c in name if c.isprintable())[:120],
                "x": int(kv.get("X", 0) or 0),
                "y": int(kv.get("Y", 0) or 0),
                "width": w,
                "height": h,
            })
    return windows


def send_window_control(window_id: str, action: str, display: str = ":0") -> bool:
    """Send ONLY a fixed allowlisted media key to the explicitly selected window."""
    if not isinstance(window_id, str) or not window_id.isdigit():
        raise ValueError("Invalid X11 window ID")
    key = ALLOWED_WINDOW_CONTROLS.get(action)
    if key is None:
        raise ValueError(f"Action not permitted: {action!r}")
    if not shutil.which("xdotool"):
        return False
    env = dict(os.environ, DISPLAY=display)
    subprocess.run(
        ["xdotool", "key", "--window", window_id, "--clearmodifiers", key],
        env=env,
        check=True,
        timeout=3,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    )
    return True


def build_ffmpeg_hls_command(
    out_dir: Path,
    *,
    mode: str = "testcard",
    display: str = ":0",
    geometry: tuple[int, int, int, int] | None = None,
    audio_source: str | None = None,
    fps: int = 24,
    segment_seconds: int = 2,
    duration_seconds: int | None = None,
    use_vaapi: bool = False,
) -> list[str]:
    """Build a bounded 720p H.264/AAC rolling HLS FFmpeg command for HY300."""
    playlist = out_dir / "stream.m3u8"
    seg_pattern = out_dir / "seg_%05d.ts"
    cmd = ["ffmpeg", "-v", "error", "-nostdin", "-y"]
    if use_vaapi:
        cmd += ["-init_hw_device", f"vaapi=va:{VAAPI_DEVICE}"]

    if mode == "testcard":
        cmd += [
            "-re",
            "-f", "lavfi", "-i", f"testsrc2=s=1280x720:r={fps}",
            "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000",
        ]
    elif mode == "x11":
        if geometry is None:
            raise ValueError("x11 mode requires (x, y, width, height) geometry")
        x, y, w, h = geometry
        w = max(16, w - (w % 2))
        h = max(16, h - (h % 2))
        cmd += [
            "-f", "x11grab",
            "-framerate", str(fps),
            "-video_size", f"{w}x{h}",
            "-i", f"{display}+{x},{y}",
        ]
        if audio_source:
            cmd += ["-f", "pulse", "-i", audio_source]
        else:
            cmd += ["-f", "lavfi", "-i", "anullsrc=r=48000:cl=stereo"]
    else:
        raise ValueError(f"Unsupported cast mode: {mode!r}")

    if duration_seconds is not None:
        cmd += ["-t", str(int(duration_seconds))]

    if use_vaapi:
        cmd += [
            "-vf", "scale='min(1280,iw)':-2,format=nv12,hwupload",
            "-c:v", "h264_vaapi",
            "-b:v", "3000k",
            "-maxrate", "3600k",
            "-bufsize", "6400k",
            "-g", str(fps * segment_seconds),
        ]
    else:
        cmd += [
            "-vf", "scale='min(1280,iw)':-2,format=yuv420p",
            "-c:v", "libx264",
            "-preset", "ultrafast",
            "-tune", "zerolatency",
            "-profile:v", "baseline",
            "-level", "3.1",
            "-b:v", "2800k",
            "-maxrate", "3200k",
            "-bufsize", "6400k",
            "-g", str(fps * segment_seconds),
            "-keyint_min", str(fps * segment_seconds),
            "-sc_threshold", "0",
        ]

    cmd += [
        "-c:a", "aac",
        "-b:a", "128k",
        "-ar", "48000",
        "-ac", "2",
        "-f", "hls",
        "-hls_time", str(segment_seconds),
        "-hls_list_size", "6",
        "-hls_flags", "delete_segments+append_list+independent_segments+temp_file",
        "-hls_segment_filename", str(seg_pattern),
        str(playlist),
    ]
    return cmd


class CastSession:
    """Managed FFmpeg live-cast process with guaranteed directory cleanup."""

    def __init__(self, out_dir: Path | None = None):
        self._owns_tmp = out_dir is None
        if out_dir is None:
            self._tmpdir = tempfile.TemporaryDirectory(prefix="astra-cast-")
            self.out_dir = Path(self._tmpdir.name)
        else:
            self._tmpdir = None
            self.out_dir = Path(out_dir)
            self.out_dir.mkdir(parents=True, exist_ok=True)
            os.chmod(self.out_dir, 0o700)
        self.proc: subprocess.Popen | None = None

    def start(self, **kwargs) -> None:
        if self.proc is not None and self.proc.poll() is None:
            raise RuntimeError("Cast session already running")
        if kwargs.get("use_vaapi") == "auto":
            kwargs["use_vaapi"] = detect_vaapi_h264()
        cmd = build_ffmpeg_hls_command(self.out_dir, **kwargs)
        env = dict(os.environ)
        env.setdefault("XDG_RUNTIME_DIR", f"/run/user/{os.getuid()}")
        self.proc = subprocess.Popen(
            cmd,
            env=env,
            stdin=subprocess.DEVNULL,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.PIPE,
        )

    def wait_ready(self, timeout: float = 10.0) -> Path:
        playlist = self.out_dir / "stream.m3u8"
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            if playlist.is_file() and playlist.stat().st_size > 20:
                text = playlist.read_text(errors="replace")
                if "seg_" in text:
                    return playlist
            if self.proc is not None and self.proc.poll() is not None:
                err = self.proc.stderr.read().decode(errors="replace") if self.proc.stderr else ""
                raise RuntimeError(f"FFmpeg cast exited early ({self.proc.returncode}): {err[:300]}")
            time.sleep(0.15)
        raise TimeoutError("Timed out waiting for live HLS playlist")

    def read_artifact(self, filename: str) -> bytes | None:
        safe = validate_cast_filename(filename)
        p = self.out_dir / safe
        try:
            return p.read_bytes()
        except OSError:
            return None

    def stop(self) -> None:
        if self.proc is not None:
            if self.proc.poll() is None:
                self.proc.terminate()
                try:
                    self.proc.wait(timeout=4)
                except subprocess.TimeoutExpired:
                    self.proc.kill()
                    self.proc.wait(timeout=2)
            if self.proc.stderr:
                self.proc.stderr.close()
            self.proc = None
        if self._tmpdir is not None:
            self._tmpdir.cleanup()
            self._tmpdir = None

    def __enter__(self):
        return self

    def __exit__(self, *_):
        self.stop()
