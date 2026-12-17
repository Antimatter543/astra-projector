#!/usr/bin/env python3
"""Loopback-only local web dashboard for Astra Media Companion.

Binds strictly to 127.0.0.1 (unreachable from ProjectorLab/LAN/internet) and
requires a per-session random access token (CSRF-safe, zero external CDNs).
Allows managing approved media, starting/stopping Lab or Direct-TLS sessions,
viewing the live pairing code & SPKI pin, and sending fixed remote commands.
"""
from __future__ import annotations

import argparse
import ipaddress
import re
import json
import os
import secrets
import subprocess
import sys
import threading
from contextlib import contextmanager
from http.cookies import SimpleCookie
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlparse

TOOLS = Path(__file__).resolve().parent
if str(TOOLS) not in sys.path:
    sys.path.insert(0, str(TOOLS))

import astra_server
import cast
import library
import remote
import tls_session

CONNECT = str(TOOLS / "connect.sh")
LAB_REVERSE_PORT = 18080
MAX_JSON_BODY = 4096


def get_tailscale_ip() -> str:
    """Return this laptop's IPv4 address on tailscale0 (strictly 100.64.0.0/10)."""
    out = subprocess.check_output(
        ["ip", "-4", "-o", "addr", "show", "dev", "tailscale0"],
        stderr=subprocess.STDOUT,
        timeout=5,
    ).decode(errors="replace")
    m = re.search(r"\binet\s+(\d+\.\d+\.\d+\.\d+)/", out)
    if not m:
        raise RuntimeError("No IPv4 address found on tailscale0")
    ip = ipaddress.IPv4Address(m.group(1))
    if ip not in ipaddress.IPv4Network("100.64.0.0/10"):
        raise RuntimeError(f"Address {ip} is outside Tailscale CGNAT range")
    return str(ip)


def verify_dashboard_bind_host(host: str) -> str:
    """Allow ONLY 127.0.0.1 or a verified Tailscale IP (never 0.0.0.0 or projlab0)."""
    if host == "127.0.0.1":
        return host
    ip = ipaddress.IPv4Address(host)
    if ip in ipaddress.IPv4Network("100.64.0.0/10"):
        return str(ip)
    raise ValueError(f"Refusing to bind Astra Web Control to {host!r}; only 127.0.0.1 or Tailscale IP allowed.")

DASHBOARD_HTML = """<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no">
<meta name="theme-color" content="#07192d">
<meta name="mobile-web-app-capable" content="yes">
<meta name="apple-mobile-web-app-capable" content="yes">
<meta name="apple-mobile-web-app-status-bar-style" content="black-translucent">
<title>Astra Media · Laptop Control</title>
<style>
  :root {
    --bg: #07192d; --panel: #0e2434; --card: #163344; --border: #254d61;
    --ink: #fff7e7; --soft: #a9c7cc; --teal: #94d9d0; --gold: #ffd18e;
    --danger: #8c3849;
  }
  * { box-sizing: border-box; }
  body {
    margin: 0; font: 15px/1.45 system-ui, -apple-system, 'DejaVu Sans', sans-serif;
    color: var(--ink);
    background: radial-gradient(circle at 82% 8%, rgba(255,197,116,.18), transparent 36%),
                linear-gradient(180deg, #07192d 0%, #091c2a 55%, #06141f 100%);
    min-height: 100vh; padding: 24px;
  }
  .wrap { max-width: 1080px; margin: 0 auto; display: grid; gap: 18px; }
  header { display: flex; justify-content: space-between; align-items: center; gap: 12px; flex-wrap: wrap; }
  .brand { display: flex; align-items: center; gap: 10px; font-weight: 700; letter-spacing: .2em; font-size: 16px; }
  .star { color: var(--gold); font-size: 22px; }
  .pill { font-size: 12px; padding: 5px 11px; border-radius: 999px; background: var(--card); border: 1px solid var(--border); color: var(--teal); }
  .grid2 { display: grid; grid-template-columns: repeat(auto-fit, minmax(320px, 1fr)); gap: 18px; }
  .panel { background: rgba(14,36,52,.92); border: 1px solid var(--border); border-radius: 18px; padding: 18px; }
  h2 { margin: 0 0 12px; font-size: 17px; color: var(--ink); }
  .codebox {
    text-align: center; font-size: 34px; font-weight: 800; letter-spacing: .28em;
    color: var(--gold); background: #091c2a; border: 1px solid var(--border);
    border-radius: 14px; padding: 14px 10px; margin: 10px 0;
  }
  .pin { text-align: center; font-family: ui-monospace, monospace; font-size: 13px; color: var(--teal); margin-bottom: 12px; }
  .row { display: flex; gap: 8px; flex-wrap: wrap; }
  button {
    cursor: pointer; border: 1px solid var(--border); background: var(--card); color: var(--ink);
    border-radius: 11px; padding: 9px 14px; font-weight: 600; font-size: 13px;
  }
  button:hover { border-color: var(--teal); background: #21495c; }
  button.gold { background: var(--gold); color: #102531; border-color: var(--gold); }
  button.gold:hover { background: #ffe0b0; }
  button.danger { background: #4f202b; border-color: var(--danger); }
  button:disabled { opacity: .45; cursor: not-allowed; }
  input[type=text] {
    flex: 1; min-width: 200px; background: #091c2a; color: var(--ink);
    border: 1px solid var(--border); border-radius: 10px; padding: 9px 12px; font-size: 13px;
  }
  .status { font-size: 13px; color: var(--soft); min-height: 20px; margin-top: 8px; }
  .cards { display: grid; grid-template-columns: repeat(auto-fill, minmax(220px, 1fr)); gap: 12px; margin-top: 12px; }
  .card { background: #0c202f; border: 1px solid var(--border); border-radius: 14px; overflow: hidden; display: flex; flex-direction: column; }
  .thumb { height: 118px; background: linear-gradient(135deg, #102b3d, #294e60); display: flex; align-items: center; justify-content: center; color: var(--soft); font-size: 12px; }
  .thumb img { width: 100%; height: 100%; object-fit: cover; display: block; }
  .card-body { padding: 10px 12px; }
  .card-title { font-weight: 700; font-size: 13px; margin-bottom: 5px; }
  .meta { font-size: 11px; color: var(--teal); display: flex; gap: 6px; flex-wrap: wrap; }
  .bar { height: 4px; background: #1c3a4b; border-radius: 2px; margin-top: 8px; overflow: hidden; }
  .bar > span { display: block; height: 100%; background: var(--gold); }
  .dpad { display: grid; grid-template-columns: repeat(3, 74px); gap: 10px; justify-content: center; margin: 12px 0; }
  .dpad button { height: 58px; padding: 0; font-size: 20px; touch-action: manipulation; }
  button { touch-action: manipulation; min-height: 40px; }
</style>
</head>
<body>
<div class="wrap">
  <header>
    <div class="brand"><span class="star">✦</span> ASTRA MEDIA <span style="color:var(--teal);font-weight:500;letter-spacing:.08em;">/ LAPTOP</span></div>
    <div class="pill" id="modePill">Idle · Loopback Control</div>
  </header>

  <div class="grid2">
    <section class="panel">
      <h2>Projector Media Session</h2>
      <div class="codebox" id="pairCode">— — — — — —</div>
      <div class="pin" id="tlsPin">TLS SPKI Pin: inactive</div>
      <div class="row">
        <button class="gold" id="btnLab" onclick="startSession('loopback')">Start Lab (ADB)</button>
        <button id="btnTls" onclick="startSession('projlab')">Start Direct TLS</button>
        <button id="btnAutoPair" class="gold" onclick="api('/api/autopair', {})" disabled>Pair Projector Now</button>
        <button id="btnRotate" onclick="api('/api/rotate', {})" disabled>New Code</button>
        <button class="danger" id="btnStop" onclick="api('/api/stop', {})" disabled>Stop &amp; Revoke</button>
      </div>
      <div class="row" style="margin-top:10px;">
        <select id="winSelect" style="flex:1;min-width:160px;background:#091c2a;color:var(--ink);border:1px solid var(--border);border-radius:10px;padding:8px;">
          <option value="">Refresh to list laptop windows…</option>
        </select>
        <button onclick="loadWindows()">Windows</button>
        <button id="btnCast" onclick="toggleCast()" disabled>Cast Window</button>
      </div>
      <div class="status" id="srvStatus">Ready. Add approved videos below, then start a session.</div>
    </section>

    <section class="panel">
      <h2>Quick Projector Remote</h2>
      <div class="row" style="margin-bottom:8px;">
        <button class="gold" onclick="sendKey('Astra Home')">✦ Astra Home</button>
        <button onclick="sendKey('Astra Media')">▶ Astra Media</button>
        <button onclick="sendKey('HDMI')">HDMI</button>
        <button onclick="sendKey('Projector')">Projector</button>
      </div>
      <div class="dpad">
        <div></div><button onclick="sendKey('Up')">↑</button><div></div>
        <button onclick="sendKey('Left')">←</button><button class="gold" onclick="sendKey('OK')">OK</button><button onclick="sendKey('Right')">→</button>
        <div></div><button onclick="sendKey('Down')">↓</button><div></div>
      </div>
      <div class="row" style="justify-content:center;">
        <button onclick="sendKey('Back')">Back</button>
        <button onclick="sendKey('Play / pause')">Play/Pause</button>
        <button onclick="sendKey('Vol −')">Vol −</button>
        <button onclick="sendKey('Mute')">Mute</button>
        <button onclick="sendKey('Vol +')">Vol +</button>
      </div>
      <div class="status" id="remoteStatus">Commands target only the isolated HY300 Ultra on ADB 5041.</div>
    </section>
  </div>

  <section class="panel">
    <h2>Approved Local Media Library</h2>
    <div class="row">
      <input id="addPath" type="text" placeholder="/path/to/Videos/Movie.mp4 or approved folder path">
      <button class="gold" onclick="addMedia()">+ Add Approved Path</button>
      <button onclick="api('/api/clear-history', {})">Clear Watch History</button>
      <button onclick="refresh()">Refresh</button>
    </div>
    <div class="status" id="libStatus"></div>
    <div class="cards" id="cards"></div>
  </section>
</div>
<script>
const CSRF = __CSRF_JSON__;
async function api(path, payload) {
  const res = await fetch(path, {
    method: 'POST',
    headers: {'Content-Type': 'application/json', 'X-Astra-Csrf': CSRF},
    body: JSON.stringify(payload || {})
  });
  const data = await res.json().catch(() => ({}));
  if (!res.ok) {
    document.getElementById('srvStatus').textContent = data.error || ('Error ' + res.status);
  }
  await refresh();
  return data;
}
async function startSession(mode) { await api('/api/start', {mode}); }
let castActive = false;
async function loadWindows() {
  const res = await fetch('/api/windows');
  if (!res.ok) return;
  const d = await res.json();
  const sel = document.getElementById('winSelect');
  sel.innerHTML = d.windows.length
    ? d.windows.map(w => `<option value="${esc(w.window_id)}">${esc(w.name)} (${w.width}x${w.height})</option>`).join('')
    : '<option value="">No visible laptop windows found</option>';
}
async function toggleCast() {
  if (castActive) { await api('/api/cast/stop', {}); return; }
  const wid = document.getElementById('winSelect').value;
  if (!wid) { await loadWindows(); return; }
  await api('/api/cast/start', {window_id: wid});
}
async function addMedia() {
  const el = document.getElementById('addPath');
  if (!el.value.trim()) return;
  const r = await api('/api/add', {path: el.value.trim()});
  if (r.added !== undefined) {
    document.getElementById('libStatus').textContent = 'Registered ' + r.added + ' video(s).';
    el.value = '';
  }
}
async function sendKey(action) {
  const res = await fetch('/api/remote', {
    method: 'POST',
    headers: {'Content-Type': 'application/json', 'X-Astra-Csrf': CSRF},
    body: JSON.stringify({action})
  });
  const d = await res.json().catch(() => ({}));
  document.getElementById('remoteStatus').textContent = res.ok ? ('Sent: ' + action) : (d.error || 'Remote failed');
}
function esc(s) { return String(s).replace(/[&<>"]/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;'}[c])); }
async function refresh() {
  const res = await fetch('/api/state');
  if (!res.ok) return;
  const s = await res.json();
  document.getElementById('modePill').textContent = s.active ? ('Active · ' + s.mode) : 'Idle · Loopback Control';
  document.getElementById('pairCode').textContent = s.active ? (s.pair_code ? s.pair_code.split('').join(' ') : 'PAIRED') : '— — — — — —';
  document.getElementById('tlsPin').textContent = s.short_pin ? ('TLS SPKI Pin: ' + s.short_pin) : (s.active ? 'Loopback ADB Reverse :18080' : 'TLS SPKI Pin: inactive');
  document.getElementById('btnLab').disabled = s.active;
  document.getElementById('btnTls').disabled = s.active;
  document.getElementById('btnRotate').disabled = !s.active;
  document.getElementById('btnAutoPair').disabled = !(s.active && s.pair_code);
  document.getElementById('btnStop').disabled = !s.active;
  castActive = !!s.cast_active;
  const bc = document.getElementById('btnCast');
  bc.disabled = !s.active;
  bc.textContent = castActive ? 'Stop Cast' : 'Cast Window';
  if (s.status) document.getElementById('srvStatus').textContent = s.status;
  const cards = document.getElementById('cards');
  if (!s.items.length) {
    cards.innerHTML = '<div class="status">No approved videos registered yet.</div>';
    return;
  }
  cards.innerHTML = s.items.map(it => {
    const pct = it.duration_ms > 0 && it.position_ms > 0 ? Math.min(100, Math.round(it.position_ms * 100 / it.duration_ms)) : 0;
    const badge = it.kind === 'movie' ? 'MOVIE' : ('S' + String(it.season).padStart(2,'0') + 'E' + String(it.episode).padStart(2,'0'));
    const thumb = it.has_thumb ? `<img src="/api/thumb/${esc(it.library_id)}" alt="">` : '<span>No preview</span>';
    return `<div class="card"><div class="thumb">${thumb}</div><div class="card-body">` +
      `<div class="card-title">${esc(it.title)}</div>` +
      `<div class="meta"><span>${badge}</span><span>${esc(it.strategy.toUpperCase())}</span>${it.has_subtitle ? '<span>CC</span>' : ''}</div>` +
      (pct > 0 ? `<div class="bar"><span style="width:${pct}%"></span></div>` : '') +
      `</div></div>`;
  }).join('');
}
refresh();
setInterval(refresh, 3000);
</script>
</body>
</html>
"""


class DashboardController:
    """Thread-safe controller backing the loopback-only web UI."""

    def __init__(self, store: library.MediaLibraryStore, *, preview: bool = False, adb_port: int = 5555):
        self.store = store
        self.preview = preview
        self.adb_port = adb_port
        self.lock = threading.Lock()
        self._srv_cm = None
        self._srv = None
        self._srv_thread = None
        self._adb_target = None
        self._cast_session = None
        self._mode = "idle"
        self._status = "Ready."

    def state(self) -> dict:
        cat, mapping = self.store.build_session_catalog()
        items = []
        for it in cat["items"]:
            enriched = dict(it)
            enriched["library_id"] = mapping[it["id"]]
            items.append(enriched)
        with self.lock:
            active = self._srv is not None
            code = self._srv.sessions.pair_code if active else None
            pin = self._srv.tls_info["short_pin"] if (active and self._srv.tls_info) else None
            return {
                "active": active,
                "cast_active": self._cast_session is not None,
                "mode": self._mode,
                "pair_code": code,
                "short_pin": pin,
                "status": self._status,
                "items": items,
            }

    def start(self, mode: str) -> None:
        if mode not in ("loopback", "projlab"):
            raise ValueError("Mode must be loopback or projlab")
        with self.lock:
            if self._srv is not None:
                raise RuntimeError("Session already active")
            host = "127.0.0.1" if mode == "loopback" else tls_session.PROJLAB_IP
            use_tls = mode == "projlab"
            port = 0 if mode == "loopback" else tls_session.DEFAULT_MEDIA_PORT
            cm = astra_server.run_astra_server(
                self.store, host=host, port=port, use_tls=use_tls, check_interface=(not self.preview)
            )
            srv = cm.__enter__()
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
                except Exception:
                    cm.__exit__(None, None, None)
                    raise
            self._srv_cm = cm
            self._srv = srv
            self._mode = mode
            self._status = f"Serving {len(srv.catalog_dict['items'])} item(s) via {mode}."
            self._srv_thread = threading.Thread(target=srv.serve_forever, args=(0.05,), daemon=True)
            self._srv_thread.start()

    def rotate_code(self) -> None:
        with self.lock:
            if self._srv is None:
                raise RuntimeError("No active session")
            self._srv.sessions.rotate_pair_code()
            self._status = "Generated fresh one-time pairing code."

    def autopair_projector(self) -> None:
        with self.lock:
            if self._srv is None:
                raise RuntimeError("No active session")
            code = self._srv.sessions.pair_code
            if not code:
                code = self._srv.sessions.rotate_pair_code()
            mode = self._mode
            target = self._adb_target
        if self.preview:
            with self.lock:
                self._status = "Preview: would launch Astra Media and enter 6-digit code."
            return
        if not target:
            target = subprocess.check_output(["bash", CONNECT, str(self.adb_port)], timeout=15).decode().strip().splitlines()[-1]
        adb = ["adb", "-P", "5041", "-s", target]
        subprocess.run(adb + ["shell", "am", "start", "-W", "-n", "local.astra.media/.Main"], check=True, timeout=15, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        import time
        time.sleep(0.9)
        if mode == "projlab":
            subprocess.run(adb + ["shell", "input", "keyevent", "19"], check=True, timeout=6)
            subprocess.run(adb + ["shell", "input", "keyevent", "22"], check=True, timeout=6)
            time.sleep(0.2)
        for ch in code:
            subprocess.run(adb + ["shell", "input", "keyevent", str(7 + int(ch))], check=True, timeout=6)
        subprocess.run(adb + ["shell", "input", "keyevent", "66"], check=True, timeout=6)
        with self.lock:
            self._status = "Sent pairing code to Astra Media on projector."

    def start_cast(self, window_id: str) -> None:
        if not isinstance(window_id, str) or not window_id.isdigit():
            raise ValueError("Invalid window_id")
        with self.lock:
            if self._srv is None:
                raise RuntimeError("Start a media session first")
            if self._cast_session is not None:
                self._cast_session.stop()
                self._cast_session = None
            if self.preview:
                self._status = "Preview: cast started"
                return
        wins = [w for w in cast.list_x11_windows() if w["window_id"] == window_id]
        if not wins:
            raise ValueError("Selected window is no longer visible")
        win = wins[0]
        cs = cast.CastSession()
        try:
            cs.start(mode="x11", geometry=(win["x"], win["y"], win["width"], win["height"]),
                     audio_source=cast.detect_desktop_audio_source(), use_vaapi="auto")
            cs.wait_ready(timeout=10.0)
        except Exception:
            cs.stop()
            raise
        with self.lock:
            if self._srv is None:
                cs.stop()
                return
            self._cast_session = cs
            self._srv.cast_session = cs
            self._srv.cast_window_id = win["window_id"]
            self._srv.cast_title = win["name"]
            self._status = f"Casting window: {win['name']}"

    def stop_cast(self) -> None:
        with self.lock:
            if self._cast_session is not None:
                self._cast_session.stop()
                self._cast_session = None
            if self._srv is not None:
                self._srv.cast_session = None
                self._srv.cast_window_id = None
                self._srv.cast_title = ""
            self._status = "Stopped window cast."

    def stop(self) -> None:
        with self.lock:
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
            self._mode = "idle"
            self._status = "Session stopped, tokens revoked."


class DashboardHTTPServer(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True

    def __init__(self, port: int, controller: DashboardController, *, host: str = "127.0.0.1"):
        verify_dashboard_bind_host(host)
        self.controller = controller
        self.auth_token = secrets.token_urlsafe(24)
        self.csrf_token = secrets.token_urlsafe(24)
        super().__init__((host, port), DashboardHandler)


class DashboardHandler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def _is_authed(self) -> bool:
        cookie_hdr = self.headers.get("Cookie", "")
        if cookie_hdr:
            c = SimpleCookie()
            c.load(cookie_hdr)
            morsel = c.get("astra_dash")
            if morsel and secrets.compare_digest(morsel.value, self.server.auth_token):
                return True
        parsed = urlparse(self.path)
        qs = parse_qs(parsed.query)
        tok = (qs.get("token") or [""])[0]
        return bool(tok and secrets.compare_digest(tok, self.server.auth_token))

    def _send_json(self, code: int, data: dict):
        body = json.dumps(data).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        parsed = urlparse(self.path)
        if not self._is_authed():
            self._send_json(403, {"error": "auth_required"})
            return
        if parsed.path == "/":
            page = DASHBOARD_HTML.replace("__CSRF_JSON__", json.dumps(self.server.csrf_token)).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(page)))
            self.send_header("Cache-Control", "no-store")
            self.send_header("Set-Cookie", f"astra_dash={self.server.auth_token}; HttpOnly; SameSite=Strict; Path=/")
            self.end_headers()
            self.wfile.write(page)
            return
        if parsed.path == "/api/state":
            self._send_json(200, self.server.controller.state())
            return
        if parsed.path == "/api/windows":
            wins = [] if self.server.controller.preview else cast.list_x11_windows()
            self._send_json(200, {"windows": wins})
            return
        if parsed.path.startswith("/api/thumb/"):
            lib_id = parsed.path.removeprefix("/api/thumb/")
            if len(lib_id) == 32 and all(c in "0123456789abcdef" for c in lib_id):
                blob = self.server.controller.store.get_thumbnail_bytes(lib_id)
                if blob:
                    self.send_response(200)
                    self.send_header("Content-Type", "image/jpeg")
                    self.send_header("Content-Length", str(len(blob)))
                    self.send_header("Cache-Control", "no-store")
                    self.end_headers()
                    self.wfile.write(blob)
                    return
            self._send_json(404, {"error": "not_found"})
            return
        self._send_json(404, {"error": "not_found"})

    def do_POST(self):
        if not self._is_authed():
            self._send_json(403, {"error": "auth_required"})
            return
        csrf = self.headers.get("X-Astra-Csrf", "")
        if not secrets.compare_digest(csrf, self.server.csrf_token):
            self._send_json(403, {"error": "csrf_required"})
            return
        raw_len = self.headers.get("Content-Length", "0")
        if not raw_len.isascii() or not raw_len.isdigit():
            self._send_json(400, {"error": "bad_length"})
            return
        length = int(raw_len)
        if length > MAX_JSON_BODY:
            self._send_json(413, {"error": "too_large"})
            return
        body = json.loads(self.rfile.read(length).decode("utf-8")) if length > 0 else {}
        path = urlparse(self.path).path
        ctrl = self.server.controller
        try:
            if path == "/api/start":
                ctrl.start(body.get("mode", "loopback"))
                self._send_json(200, {"ok": True})
            elif path == "/api/stop":
                ctrl.stop()
                self._send_json(200, {"ok": True})
            elif path == "/api/rotate":
                ctrl.rotate_code()
                self._send_json(200, {"ok": True})
            elif path == "/api/autopair":
                ctrl.autopair_projector()
                self._send_json(200, {"ok": True})
            elif path == "/api/cast/start":
                ctrl.start_cast(body.get("window_id", ""))
                self._send_json(200, {"ok": True})
            elif path == "/api/cast/stop":
                ctrl.stop_cast()
                self._send_json(200, {"ok": True})
            elif path == "/api/clear-history":
                n = ctrl.store.clear_history()
                self._send_json(200, {"cleared": n})
            elif path == "/api/add":
                raw_path = body.get("path", "")
                if not isinstance(raw_path, str) or not raw_path.strip():
                    self._send_json(400, {"error": "path_required"})
                    return
                added = ctrl.store.add_paths([raw_path.strip()])
                with ctrl.lock:
                    if ctrl._srv is not None:
                        ctrl._srv.refresh_catalog()
                self._send_json(200, {"added": len(added)})
            elif path == "/api/remote":
                action = body.get("action", "")
                if action not in remote.CODES and action not in remote.APPS:
                    self._send_json(400, {"error": "disallowed_action"})
                    return
                if not ctrl.preview:
                    cmd = remote.command(action, ctrl.adb_port)
                    subprocess.run(cmd, check=True, timeout=6, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                self._send_json(200, {"ok": True})
            else:
                self._send_json(404, {"error": "not_found"})
        except Exception as exc:
            self._send_json(400, {"error": str(exc)})


@contextmanager
def run_dashboard(store: library.MediaLibraryStore, *, host: str = "127.0.0.1", port: int = 8765, preview: bool = False, adb_port: int = 5555):
    ctrl = DashboardController(store, preview=preview, adb_port=adb_port)
    srv = DashboardHTTPServer(port, ctrl, host=host)
    try:
        yield srv
    finally:
        ctrl.stop()
        srv.server_close()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, default=8765)
    parser.add_argument("--tailscale", action="store_true", help="Bind strictly to tailscale0 IP for phone/PC remote over Tailscale (blocked from ProjectorLab)")
    parser.add_argument("--preview", action="store_true")
    parser.add_argument("--adb-port", type=int, default=5555)
    args = parser.parse_args()
    host = get_tailscale_ip() if args.tailscale else "127.0.0.1"
    store = library.MediaLibraryStore()
    try:
        with run_dashboard(store, host=host, port=args.port, preview=args.preview, adb_port=args.adb_port) as srv:
            scope = "Tailscale-only phone/PC remote" if args.tailscale else "loopback only"
            print(f"Astra Web Control ({scope}): http://{host}:{srv.server_port}/?token={srv.auth_token}", flush=True)
            print("Press Ctrl+C to stop and revoke any active projector session.", flush=True)
            srv.serve_forever()
    except KeyboardInterrupt:
        print("\nStopped.", flush=True)


if __name__ == "__main__":
    main()
