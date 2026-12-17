"""Adversarial security boundary tests for Astra Media Server, Library, TLS, and Cast."""
import http.client
import json
import os
import socket
import ssl
import tempfile
import threading
import unittest
from pathlib import Path
from unittest.mock import patch

import astra_server
import library
import tls_session


class AdversarialBoundaryTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.store = library.MediaLibraryStore(self.root / "private")

    def _raw_tls_send(self, port: int, payload: bytes) -> bytes:
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        ctx.check_hostname = False
        ctx.verify_mode = ssl.CERT_NONE
        with socket.create_connection(("127.0.0.1", port), timeout=4) as raw:
            with ctx.wrap_socket(raw) as s:
                s.sendall(payload)
                chunks = []
                while True:
                    data = s.recv(4096)
                    if not data:
                        break
                    chunks.append(data)
                return b"".join(chunks)

    def _https(self, port: int, method: str, path: str, body: bytes | None = None):
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        ctx.check_hostname = False
        ctx.verify_mode = ssl.CERT_NONE
        conn = http.client.HTTPSConnection("127.0.0.1", port, timeout=4, context=ctx)
        try:
            hdrs = {}
            if body is not None:
                hdrs["Content-Length"] = str(len(body))
                hdrs["Content-Type"] = "application/json"
            conn.request(method, path, body=body, headers=hdrs)
            resp = conn.getresponse()
            return resp.status, resp.read()
        finally:
            conn.close()

    def test_bidi_spoofing_and_huge_position_rejected(self):
        parsed = library.parse_media_filename(Path("/v/Safe\u202e3pm.exe.mp4"))
        self.assertNotIn("\u202e", parsed["title"])

        sub = self.root / "spoof.srt"
        sub.write_text("1\n00:00:01,000 --> 00:00:03,000\n<script>alert(1)</script>Hello\u202eWorld\n", encoding="utf-8")
        cues = library.parse_subtitles(sub)
        self.assertEqual(len(cues), 1)
        self.assertNotIn("<script>", cues[0]["text"])
        self.assertNotIn("\u202e", cues[0]["text"])

        for bad_pos in [-1, True, False, 10**50, 90_000_000, "1000"]:
            with self.assertRaises(ValueError):
                self.store.update_progress("0" * 32, bad_pos)

    def test_cache_quota_evicts_oldest(self):
        # Create fake cached files and temporarily lower MAX_CACHE_BYTES
        f1 = self.store.cache_dir / "old.mp4"
        f2 = self.store.cache_dir / "new.mp4"
        f1.write_bytes(b"A" * 1000)
        os.utime(f1, (1000, 1000))
        f2.write_bytes(b"B" * 1000)
        os.utime(f2, (2000, 2000))
        with patch.object(library, "MAX_CACHE_BYTES", 1500):
            self.store._enforce_cache_quota(reserve_bytes=200)
        self.assertFalse(f1.exists())
        self.assertTrue(f2.exists())

    def test_server_adversarial_requests_and_rate_limits(self):
        # Insert a real dummy file row via direct DB so we can test progress/rate limits fast
        vid = self.root / "Sample (2026).mp4"
        vid.write_bytes(b"0123456789" * 10)
        self.store.add_paths([vid], generate_thumbs=False)
        tls_dir = self.root / "private" / "tls"

        with astra_server.run_astra_server(self.store, host="127.0.0.1", port=0, use_tls=True, tls_dir=tls_dir) as srv:
            t = threading.Thread(target=srv.serve_forever, args=(0.02,), daemon=True)
            t.start()
            self.addCleanup(t.join, 3)
            self.addCleanup(srv.shutdown)
            port = srv.server_port

            # 1. Unicode superscript Content-Length ("²") must return 400, not crash
            raw = self._raw_tls_send(
                port,
                "POST /pair HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: ²\r\n\r\n{}".encode("utf-8"),
            )
            self.assertIn(b"400", raw.splitlines()[0])

            # 2. Oversized /pair body returns 413
            st, _ = self._https(port, "POST", "/pair", b"A" * 500)
            self.assertEqual(st, 413)

            # Pair legitimately
            st, data = self._https(port, "POST", "/pair", json.dumps({"code": srv.sessions.pair_code}).encode())
            self.assertEqual(st, 200)
            token = json.loads(data)["token"]
            item_id = srv.catalog_dict["items"][0]["id"]

            # 3. Path traversal / encoded / backslash / oversized / non-ASCII paths rejected
            for bad_path in [
                f"/{token}/%2e%2e/etc/passwd",
                f"/{token}/..\\etc\\passwd",
                f"/{token}/" + "a" * 300,
                f"/{token}/catalog?redirect=http://evil",
                f"/{token}/catalog#frag",
            ]:
                st, _ = self._https(port, "GET", bad_path)
                self.assertEqual(st, 404, f"Expected 404 for {bad_path}")

            # 4. Huge/boolean progress payloads rejected with 400
            for bad_body in [
                {"position_ms": 10**100},
                {"position_ms": True},
                {"position_ms": -5},
                {"position_ms": 100, "duration_ms": 10**20},
            ]:
                st, _ = self._https(port, "POST", f"/{token}/{item_id}/progress", json.dumps(bad_body).encode())
                self.assertEqual(st, 400)

            # 5. Rapid progress flood triggers 429 rate limit
            st1, _ = self._https(port, "POST", f"/{token}/{item_id}/progress", json.dumps({"position_ms": 1000}).encode())
            st2, _ = self._https(port, "POST", f"/{token}/{item_id}/progress", json.dumps({"position_ms": 2000}).encode())
            self.assertEqual(st1, 200)
            self.assertEqual(st2, 429)

            # 6. Wrong bind targets always refused
            for bad_host in ["0.0.0.0", "192.0.2.10", "100.64.0.10", "10.77.42.10"]:
                with self.assertRaises(ValueError):
                    tls_session.verify_bind_host(bad_host)


if __name__ == "__main__":
    unittest.main()
