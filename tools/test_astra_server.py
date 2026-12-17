"""End-to-end offline tests for unified M3/M4 Astra Media Server (TLS + Library)."""
import hashlib
import http.client
import json
import shutil
import ssl
import subprocess
import tempfile
import threading
import unittest
from pathlib import Path

from cryptography import x509
from cryptography.hazmat.primitives import serialization

import astra_server
import library


def make_clip(dest: Path, seconds: int = 3):
    cmd = [
        "ffmpeg", "-v", "error", "-nostdin", "-y",
        "-f", "lavfi", "-i", "testsrc2=s=640x360:r=24",
        "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000",
        "-t", str(seconds),
        "-c:v", "libx264", "-preset", "ultrafast", "-threads", "2",
        "-c:a", "aac",
    ]
    if dest.suffix.lower() == ".mp4":
        cmd += ["-movflags", "+faststart"]
    cmd.append(str(dest))
    subprocess.run(cmd, check=True, timeout=30)


class AstraServerTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.media_dir = self.root / "media"
        self.media_dir.mkdir()
        self.store = library.MediaLibraryStore(self.root / "private")

    def _https_req(self, port, expected_pin_hex, method, path, body=None, headers=None):
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        ctx.check_hostname = False
        ctx.verify_mode = ssl.CERT_NONE
        conn = http.client.HTTPSConnection("127.0.0.1", port, timeout=5, context=ctx)
        try:
            conn.connect()
            der = conn.sock.getpeercert(binary_form=True)
            cert = x509.load_der_x509_certificate(der)
            spki = cert.public_key().public_bytes(
                serialization.Encoding.DER,
                serialization.PublicFormat.SubjectPublicKeyInfo,
            )
            self.assertEqual(hashlib.sha256(spki).hexdigest(), expected_pin_hex)
            hdrs = dict(headers or {})
            if body is not None:
                hdrs["Content-Length"] = str(len(body))
                hdrs.setdefault("Content-Type", "application/json")
            conn.request(method, path, body=body, headers=hdrs)
            resp = conn.getresponse()
            return resp.status, dict(resp.getheaders()), resp.read()
        finally:
            conn.close()

    @unittest.skipUnless(shutil.which("ffmpeg") and shutil.which("ffprobe"), "requires ffmpeg/ffprobe")
    def test_pinned_tls_full_media_lifecycle(self):
        mp4 = self.media_dir / "Dawn Horizon (2026).mp4"
        mkv = self.media_dir / "Signal Bay S01E01 - Pilot.mkv"
        make_clip(mp4, seconds=4)
        make_clip(mkv, seconds=4)
        (self.media_dir / "Dawn Horizon (2026).srt").write_text(
            "1\n00:00:00,200 --> 00:00:03,000\nWelcome to Astra.\n", encoding="utf-8"
        )
        self.store.add_paths([self.media_dir], generate_thumbs=True)

        tls_dir = self.root / "private" / "tls"
        with astra_server.run_astra_server(self.store, host="127.0.0.1", port=0, use_tls=True, tls_dir=tls_dir) as srv:
            t = threading.Thread(target=srv.serve_forever, args=(0.02,), daemon=True)
            t.start()
            self.addCleanup(t.join, 3)
            self.addCleanup(srv.shutdown)
            port = srv.server_port
            pin = srv.tls_info["spki_sha256_hex"]
            code = srv.sessions.pair_code

            # Unauthenticated access rejected
            st, _, _ = self._https_req(port, pin, "GET", "/badtoken0000000000000000/catalog")
            self.assertEqual(st, 404)

            # One-time pairing succeeds
            st, _, raw = self._https_req(port, pin, "POST", "/pair", json.dumps({"code": code}).encode())
            self.assertEqual(st, 200)
            token = json.loads(raw)["token"]

            # Reusing code fails
            st, _, _ = self._https_req(port, pin, "POST", "/pair", json.dumps({"code": code}).encode())
            self.assertEqual(st, 403)

            # Fetch catalog
            st, _, raw = self._https_req(port, pin, "GET", f"/{token}/catalog")
            self.assertEqual(st, 200)
            cat = json.loads(raw)
            self.assertEqual(len(cat["items"]), 2)
            movie_id = cat["items"][0]["id"]
            mkv_id = cat["items"][1]["id"]

            # Direct MP4 HEAD + byte range
            st, hdrs, body = self._https_req(port, pin, "HEAD", f"/{token}/{movie_id}")
            self.assertEqual(st, 200)
            self.assertEqual(body, b"")
            self.assertGreater(int(hdrs["Content-Length"]), 1000)

            st, hdrs, body = self._https_req(
                port, pin, "GET", f"/{token}/{movie_id}", headers={"Range": "bytes=0-1023"}
            )
            self.assertEqual(st, 206)
            self.assertEqual(len(body), 1024)

            # MKV item automatically remuxes to MP4 and serves valid ftyp/mp4 bytes
            st, hdrs, body = self._https_req(
                port, pin, "GET", f"/{token}/{mkv_id}", headers={"Range": "bytes=0-31"}
            )
            self.assertEqual(st, 206)
            self.assertEqual(hdrs["Content-Type"], "video/mp4")
            self.assertIn(b"ftyp", body)

            # Thumbnail + subtitles
            st, hdrs, body = self._https_req(port, pin, "GET", f"/{token}/{movie_id}/thumb")
            self.assertEqual(st, 200)
            self.assertEqual(hdrs["Content-Type"], "image/jpeg")
            self.assertTrue(body.startswith(b"\xff\xd8"))

            st, _, raw = self._https_req(port, pin, "GET", f"/{token}/{movie_id}/subtitles")
            self.assertEqual(st, 200)
            self.assertEqual(json.loads(raw)["cues"][0]["text"], "Welcome to Astra.")

            # Continue Watching progress update + persistence in catalog
            st, _, raw = self._https_req(
                port, pin, "POST", f"/{token}/{movie_id}/progress",
                json.dumps({"position_ms": 1800, "duration_ms": 4000}).encode(),
            )
            self.assertEqual(st, 200)
            self.assertEqual(json.loads(raw)["position_ms"], 1800)

            st, _, raw = self._https_req(port, pin, "GET", f"/{token}/catalog")
            self.assertEqual(json.loads(raw)["continue_watching"], [movie_id])

            # Revoke token immediately locks out subsequent requests
            st, _, _ = self._https_req(port, pin, "POST", f"/{token}/revoke")
            self.assertEqual(st, 200)
            st, _, _ = self._https_req(port, pin, "GET", f"/{token}/catalog")
            self.assertEqual(st, 404)

    def test_projlab_requires_tls(self):
        with self.assertRaises(ValueError):
            with astra_server.run_astra_server(
                self.store, host="10.77.42.1", port=0, use_tls=False, check_interface=False
            ):
                pass


    @unittest.skipUnless(shutil.which("ffmpeg"), "requires ffmpeg")
    def test_pinned_tls_cast_hls_and_control_allowlist(self):
        from unittest.mock import patch
        import cast

        tls_dir = self.root / "private" / "tls-cast"
        with cast.CastSession() as cs:
            cs.start(mode="testcard", fps=15, segment_seconds=1, duration_seconds=4)
            cs.wait_ready(timeout=12.0)
            with astra_server.run_astra_server(
                self.store, host="127.0.0.1", port=0, use_tls=True, tls_dir=tls_dir,
                cast_session=cs, cast_window_id="98765",
            ) as srv:
                t = threading.Thread(target=srv.serve_forever, args=(0.02,), daemon=True)
                t.start()
                self.addCleanup(t.join, 3)
                self.addCleanup(srv.shutdown)
                port = srv.server_port
                pin = srv.tls_info["spki_sha256_hex"]
                st, _, raw = self._https_req(
                    port, pin, "POST", "/pair",
                    json.dumps({"code": srv.sessions.pair_code}).encode(),
                )
                self.assertEqual(st, 200)
                token = json.loads(raw)["token"]

                # Fetch HLS playlist & first TS segment over pinned TLS
                st, hdrs, body = self._https_req(port, pin, "GET", f"/{token}/cast/stream.m3u8")
                self.assertEqual(st, 200)
                self.assertIn(b"#EXTM3U", body)
                seg_name = next(ln.strip() for ln in body.decode().splitlines() if ln.strip().startswith("seg_"))
                st, _, seg_bytes = self._https_req(port, pin, "GET", f"/{token}/cast/{seg_name}")
                self.assertEqual(st, 200)
                self.assertGreater(len(seg_bytes), 1000)

                # Traversal rejected
                st, _, _ = self._https_req(port, pin, "GET", f"/{token}/cast/../../etc/passwd")
                self.assertEqual(st, 404)

                # Fixed control allowlist enforced
                with patch("astra_server.send_window_control", return_value=True) as mock_ctrl:
                    st, _, _ = self._https_req(
                        port, pin, "POST", f"/{token}/cast/control",
                        json.dumps({"action": "play_pause"}).encode(),
                    )
                    self.assertEqual(st, 200)
                    mock_ctrl.assert_called_once_with("98765", "play_pause")

                st, _, _ = self._https_req(
                    port, pin, "POST", f"/{token}/cast/control",
                    json.dumps({"action": "rm -rf /"}).encode(),
                )
                self.assertEqual(st, 400)


if __name__ == "__main__":
    unittest.main()
