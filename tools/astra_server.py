#!/usr/bin/env python3
"""Unified hardened Astra Media Server (M3 Pinned TLS + M4 Smart-TV Library).

Binds strictly to 127.0.0.1 (loopback) or 10.77.42.1 (projlab0 with TLS).
Never exposes filesystem paths, shell commands, arbitrary URLs, or credentials.
"""
from __future__ import annotations

import argparse
import json
import os
import re
import stat
import sys
import threading
import time
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

from cast import CastSession, send_window_control, validate_cast_filename
from library import MediaLibraryStore
from tls_session import (
    DEFAULT_MEDIA_PORT,
    DEFAULT_TLS_DIR,
    PROJLAB_IP,
    SessionManager,
    build_server_ssl_context,
    ensure_tls_identity,
    verify_bind_host,
    verify_isolation_rules,
)

HEX32_RE = re.compile(r"^[0-9a-f]{32}$")
RANGE_RE = re.compile(r"^bytes=([0-9]{0,19})-([0-9]{0,19})$")
MAX_PAIR_BODY = 128
MAX_PROGRESS_BODY = 256
MAX_CONCURRENT = 8
MAX_PATH_LEN = 256
ASCII_LEN_RE = re.compile(r"^[0-9]{1,6}$", re.ASCII)


def parse_range(header: str, size: int) -> tuple[int, int]:
    m = RANGE_RE.fullmatch(header)
    if not m:
        raise ValueError("Malformed Range header")
    first, last = m.groups()
    if not first:
        if not last:
            raise ValueError("Empty suffix range")
        suffix = int(last)
        if suffix <= 0:
            raise ValueError("Zero suffix range")
        return max(0, size - suffix), size - 1
    start = int(first)
    end = min(int(last), size - 1) if last else size - 1
    if start > end or start >= size:
        raise ValueError("Range out of bounds")
    return start, end


class BoundedAstraHTTPServer(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True

    def __init__(
        self,
        server_address,
        handler_cls,
        *,
        store: MediaLibraryStore,
        sessions: SessionManager,
        ssl_context=None,
        cast_session: CastSession | None = None,
        cast_window_id: str | None = None,
        cast_title: str = "",
    ):
        self.store = store
        self.cast_session = cast_session
        self.cast_window_id = cast_window_id
        self.cast_title = cast_title
        self.sessions = sessions
        self.semaphore = threading.Semaphore(MAX_CONCURRENT)
        self._catalog_lock = threading.Lock()
        self._rate_lock = threading.Lock()
        self._progress_times: dict[str, float] = {}
        self._cast_ctrl_times: list[float] = []
        self.catalog_dict: dict = {"version": 1, "schema": 2, "items": [], "continue_watching": []}
        self.session_to_lib: dict[str, str] = {}
        self.refresh_catalog()
        super().__init__(server_address, handler_cls)
        if ssl_context is not None:
            self.socket = ssl_context.wrap_socket(self.socket, server_side=True)

    def refresh_catalog(self) -> dict:
        cat, mapping = self.store.build_session_catalog()
        with self._catalog_lock:
            self.catalog_dict = cat
            self.session_to_lib = mapping
            return cat

    def resolve_library_id(self, session_id: str) -> str | None:
        if not HEX32_RE.fullmatch(session_id):
            return None
        with self._catalog_lock:
            return self.session_to_lib.get(session_id)

    def get_catalog_bytes(self) -> bytes:
        with self._catalog_lock:
            payload = dict(self.catalog_dict)
            payload["cast_active"] = self.cast_session is not None
            payload["cast_title"] = (self.cast_title or "Laptop Window")[:120] if self.cast_session is not None else ""
            return json.dumps(payload, separators=(",", ":")).encode("utf-8")


class AstraHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def setup(self):
        self.request.settimeout(12)
        self._keepalive_requests = 0
        super().setup()

    def _want_keep_alive(self) -> bool:
        if self.request_version != "HTTP/1.1":
            return False
        conn = (self.headers.get("Connection") or "").lower()
        if "close" in conn:
            return False
        self._keepalive_requests += 1
        return self._keepalive_requests < 200

    def _send_connection_header(self, allow_keepalive: bool = False) -> None:
        if allow_keepalive and self._want_keep_alive():
            self.close_connection = False
            self.send_header("Connection", "keep-alive")
            self.send_header("Keep-Alive", "timeout=12, max=200")
        else:
            self.close_connection = True
            self.send_header("Connection", "close")

    def log_message(self, *args):
        pass  # Never log paths containing session tokens.

    def _send_json(self, code: int, payload: dict) -> None:
        body = json.dumps(payload, separators=(",", ":")).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self._send_connection_header(allow_keepalive=False)
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(body)

    def _read_bounded_json(self, max_bytes: int) -> tuple[dict | None, int]:
        raw_len = self.headers.get("Content-Length")
        if raw_len is None or not ASCII_LEN_RE.fullmatch(raw_len.strip()):
            return None, 400
        length = int(raw_len)
        if length <= 0 or length > max_bytes:
            return None, 413 if length > max_bytes else 400
        data = self.rfile.read(length)
        if len(data) != length:
            return None, 400
        try:
            parsed = json.loads(data.decode("utf-8"))
        except (UnicodeDecodeError, json.JSONDecodeError):
            return None, 400
        if not isinstance(parsed, dict):
            return None, 400
        return parsed, 200

    def _parse_authed_route(self) -> tuple[str, list[str]] | None:
        if len(self.path) > MAX_PATH_LEN or not self.path.isascii():
            return None
        if "?" in self.path or "#" in self.path or ".." in self.path or "%" in self.path or "\\" in self.path:
            return None
        parts = [p for p in self.path.split("/") if p]
        if len(parts) < 2:
            return None
        token = parts[0]
        if not self.server.sessions.validate_token(token):
            return None
        return token, parts[1:]

    def do_HEAD(self):
        self._dispatch_read()

    def do_GET(self):
        self._dispatch_read()

    def do_POST(self):
        if not self.server.semaphore.acquire(timeout=2):
            self._send_json(503, {"error": "busy"})
            return
        try:
            self._handle_post()
        except (ConnectionError, TimeoutError, OSError):
            pass
        finally:
            self.server.semaphore.release()

    def _handle_post(self):
        if self.path == "/pair":
            body, status = self._read_bounded_json(MAX_PAIR_BODY)
            if status != 200 or body is None:
                self._send_json(status, {"error": "invalid_request"})
                return
            token = self.server.sessions.exchange_pair_code(body.get("code"))
            if token is None:
                self._send_json(403, {"error": "pairing_failed"})
                return
            self._send_json(200, {"version": 1, "schema": 2, "token": token})
            return

        routed = self._parse_authed_route()
        if routed is None:
            self._send_json(404, {"error": "not_found"})
            return
        token, tail = routed

        if tail == ["revoke"]:
            self.server.sessions.revoke_token(token)
            self._send_json(200, {"revoked": True})
            return

        if len(tail) == 2 and tail[1] == "progress":
            lib_id = self.server.resolve_library_id(tail[0])
            if lib_id is None:
                self._send_json(404, {"error": "not_found"})
                return
            body, status = self._read_bounded_json(MAX_PROGRESS_BODY)
            if status != 200 or body is None:
                self._send_json(status, {"error": "invalid_request"})
                return
            pos = body.get("position_ms")
            dur = body.get("duration_ms")
            if (type(pos) is not int or not (0 <= pos <= 86_400_000)
                    or (dur is not None and (type(dur) is not int or not (0 <= dur <= 86_400_000)))):
                self._send_json(400, {"error": "invalid_progress"})
                return
            now = time.monotonic()
            with self.server._rate_lock:
                last = self.server._progress_times.get(tail[0], 0.0)
                if now - last < 0.25:
                    self._send_json(429, {"error": "rate_limited"})
                    return
                self.server._progress_times[tail[0]] = now
            updated = self.server.store.update_progress(lib_id, pos, dur)
            # Keep in-memory catalog progress synced without rotating IDs mid-session.
            with self.server._catalog_lock:
                for item in self.server.catalog_dict["items"]:
                    if item["id"] == tail[0]:
                        item["position_ms"] = updated["position_ms"]
                        break
                cw = [sid for sid in self.server.catalog_dict["continue_watching"] if sid != tail[0]]
                if updated["position_ms"] > 0 and not updated["completed"]:
                    cw.insert(0, tail[0])
                self.server.catalog_dict["continue_watching"] = cw[:20]
            self._send_json(200, updated)
            return

        if tail == ["cast", "control"]:
            if self.server.cast_session is None or not self.server.cast_window_id:
                self._send_json(404, {"error": "cast_inactive"})
                return
            body, status = self._read_bounded_json(MAX_PAIR_BODY)
            if status != 200 or body is None:
                self._send_json(status, {"error": "invalid_request"})
                return
            now = time.monotonic()
            with self.server._rate_lock:
                recent = [t for t in self.server._cast_ctrl_times if now - t < 1.0]
                if len(recent) >= 5:
                    self._send_json(429, {"error": "rate_limited"})
                    return
                recent.append(now)
                self.server._cast_ctrl_times = recent
            try:
                ok = send_window_control(self.server.cast_window_id, body.get("action"))
            except ValueError:
                self._send_json(400, {"error": "disallowed_action"})
                return
            self._send_json(200, {"ok": bool(ok)})
            return

        self._send_json(404, {"error": "not_found"})

    def _dispatch_read(self):
        if not self.server.semaphore.acquire(timeout=2):
            self._send_json(503, {"error": "busy"})
            return
        try:
            self._handle_read()
        except (ConnectionError, TimeoutError, OSError):
            pass
        finally:
            self.server.semaphore.release()

    def _handle_read(self):
        routed = self._parse_authed_route()
        if routed is None:
            self._send_json(404, {"error": "not_found"})
            return
        _, tail = routed

        if tail == ["catalog"]:
            body = self.server.get_catalog_bytes()
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.send_header("Connection", "close")
            self.end_headers()
            if self.command == "GET":
                self.wfile.write(body)
            return

        if len(tail) == 2 and tail[0] == "cast":
            if self.server.cast_session is None:
                self._send_json(404, {"error": "cast_inactive"})
                return
            try:
                safe_name = validate_cast_filename(tail[1])
            except ValueError:
                self._send_json(404, {"error": "not_found"})
                return
            blob = self.server.cast_session.read_artifact(safe_name)
            if blob is None:
                self._send_json(404, {"error": "not_found"})
                return
            ctype = "application/vnd.apple.mpegurl" if safe_name.endswith(".m3u8") else "video/mp2t"
            self.send_response(200)
            self.send_header("Content-Type", ctype)
            self.send_header("Content-Length", str(len(blob)))
            self.send_header("Cache-Control", "no-store")
            self._send_connection_header(allow_keepalive=True)
            self.end_headers()
            if self.command == "GET":
                self.wfile.write(blob)
            return

        if len(tail) == 2 and tail[1] == "thumb":
            lib_id = self.server.resolve_library_id(tail[0])
            thumb = self.server.store.get_thumbnail_bytes(lib_id) if lib_id else None
            if thumb is None:
                self._send_json(404, {"error": "not_found"})
                return
            self.send_response(200)
            self.send_header("Content-Type", "image/jpeg")
            self.send_header("Content-Length", str(len(thumb)))
            self.send_header("Cache-Control", "no-store")
            self._send_connection_header(allow_keepalive=True)
            self.end_headers()
            if self.command == "GET":
                self.wfile.write(thumb)
            return

        if len(tail) == 2 and tail[1] == "subtitles":
            lib_id = self.server.resolve_library_id(tail[0])
            if lib_id is None:
                self._send_json(404, {"error": "not_found"})
                return
            cues = self.server.store.get_subtitles(lib_id)
            self._send_json(200, {"version": 1, "cues": cues})
            return

        if len(tail) == 1:
            lib_id = self.server.resolve_library_id(tail[0])
            if lib_id is None:
                self._send_json(404, {"error": "not_found"})
                return
            try:
                mp4_path = self.server.store.prepare_playable_mp4(lib_id)
                fd = os.open(mp4_path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
            except (OSError, FileNotFoundError):
                self._send_json(404, {"error": "unavailable"})
                return
            try:
                info = os.fstat(fd)
                if not stat.S_ISREG(info.st_mode) or info.st_size == 0:
                    self._send_json(404, {"error": "unavailable"})
                    return
                size = info.st_size
                ranges = self.headers.get_all("Range", [])
                start, end = 0, size - 1
                if ranges:
                    try:
                        if len(ranges) != 1:
                            raise ValueError
                        start, end = parse_range(ranges[0], size)
                    except ValueError:
                        self.send_response(416)
                        self.send_header("Content-Range", f"bytes */{size}")
                        self.send_header("Content-Length", "0")
                        self.send_header("Connection", "close")
                        self.end_headers()
                        return
                self.send_response(206 if ranges else 200)
                if ranges:
                    self.send_header("Content-Range", f"bytes {start}-{end}/{size}")
                self.send_header("Content-Type", "video/mp4")
                self.send_header("Accept-Ranges", "bytes")
                self.send_header("Cache-Control", "no-store")
                self.send_header("Content-Length", str(end - start + 1))
                self._send_connection_header(allow_keepalive=True)
                self.end_headers()
                if self.command == "GET":
                    pos = start
                    while pos <= end:
                        chunk = os.pread(fd, min(65536, end - pos + 1), pos)
                        if not chunk:
                            break
                        self.wfile.write(chunk)
                        pos += len(chunk)
            finally:
                os.close(fd)
            return

        self._send_json(404, {"error": "not_found"})


@contextmanager
def run_astra_server(
    store: MediaLibraryStore,
    *,
    host: str = "127.0.0.1",
    port: int = 0,
    use_tls: bool = True,
    tls_dir: Path = DEFAULT_TLS_DIR,
    check_interface: bool = True,
    check_isolation: bool = False,
    cast_session: CastSession | None = None,
    cast_window_id: str | None = None,
    cast_title: str = "",
):
    verify_bind_host(host, check_interface=check_interface)
    if host == PROJLAB_IP and not use_tls:
        raise ValueError("TLS is mandatory when binding to projlab0 (10.77.42.1)")
    if check_isolation:
        verify_isolation_rules()
    sessions = SessionManager()
    tls_info = None
    ssl_ctx = None
    if use_tls:
        tls_info = ensure_tls_identity(tls_dir)
        ssl_ctx = build_server_ssl_context(tls_info["cert_path"], tls_info["key_path"])

    srv = BoundedAstraHTTPServer(
        (host, port),
        AstraHandler,
        store=store,
        sessions=sessions,
        ssl_context=ssl_ctx,
        cast_session=cast_session,
        cast_window_id=cast_window_id,
        cast_title=cast_title,
    )
    srv.tls_info = tls_info
    try:
        yield srv
    finally:
        sessions.revoke_all()
        srv.server_close()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--mode", choices=["loopback", "projlab"], default="loopback")
    parser.add_argument("--port", type=int, default=None)
    parser.add_argument("--no-tls", action="store_true", help="Plain HTTP on loopback only (M2 compat)")
    parser.add_argument("--add", nargs="*", default=[], help="Approved video files or folders to register")
    parser.add_argument("--clear-history", action="store_true", help="Clear Continue Watching history")
    args = parser.parse_args()

    store = MediaLibraryStore()
    if args.clear_history:
        n = store.clear_history()
        print(f"Cleared {n} history entries.")
    if args.add:
        added = store.add_paths(args.add)
        print(f"Registered {len(added)} approved media items.")

    host = "127.0.0.1" if args.mode == "loopback" else PROJLAB_IP
    use_tls = (args.mode == "projlab") or (not args.no_tls)
    port = args.port if args.port is not None else (DEFAULT_MEDIA_PORT if use_tls else 18080)

    try:
        with run_astra_server(store, host=host, port=port, use_tls=use_tls) as srv:
            scheme = "https" if use_tls else "http"
            print(f"Astra Media Server listening on {scheme}://{host}:{srv.server_port}", flush=True)
            print(f"Items available: {len(srv.catalog_dict['items'])}", flush=True)
            if srv.tls_info:
                print(f"TLS SPKI Pin:    {srv.tls_info['short_pin']} ({srv.tls_info['spki_sha256_hex']})", flush=True)
            print(f"Pairing code:    {srv.sessions.pair_code}  (one-time, expires in 5 min)", flush=True)
            print("Press Ctrl+C to stop and revoke active session.", flush=True)
            srv.serve_forever()
    except KeyboardInterrupt:
        print("\nStopped and revoked session.", flush=True)
    except (ValueError, RuntimeError, OSError) as exc:
        sys.exit(f"Error: {exc}")


if __name__ == "__main__":
    main()
