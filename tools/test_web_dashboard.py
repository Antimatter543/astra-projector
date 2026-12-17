"""Offline tests for loopback-only Astra Web Control Dashboard."""
import http.client
import json
import tempfile
import threading
import unittest
from pathlib import Path

import library
import web_dashboard


class WebDashboardTests(unittest.TestCase):
    def test_auth_csrf_and_session_lifecycle(self):
        with tempfile.TemporaryDirectory() as tmp:
            store = library.MediaLibraryStore(Path(tmp) / "private")
            with web_dashboard.run_dashboard(store, port=0, preview=True) as srv:
                t = threading.Thread(target=srv.serve_forever, args=(0.02,), daemon=True)
                t.start()
                self.addCleanup(t.join, 3)
                self.addCleanup(srv.shutdown)
                port = srv.server_port
                tok = srv.auth_token
                csrf = srv.csrf_token

                def req(method, path, body=None, headers=None):
                    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=4)
                    try:
                        h = dict(headers or {})
                        if body is not None:
                            h["Content-Length"] = str(len(body))
                            h["Content-Type"] = "application/json"
                        conn.request(method, path, body=body, headers=h)
                        r = conn.getresponse()
                        return r.status, dict(r.getheaders()), r.read()
                    finally:
                        conn.close()

                # Unauthenticated rejected
                self.assertEqual(req("GET", "/")[0], 403)
                self.assertEqual(req("GET", "/api/state")[0], 403)

                # Authenticated page sets HttpOnly SameSite=Strict cookie
                st, hdrs, html_bytes = req("GET", f"/?token={tok}")
                self.assertEqual(st, 200)
                self.assertIn(b"ASTRA MEDIA", html_bytes)
                cookie = hdrs.get("Set-Cookie", "").split(";")[0]
                self.assertTrue(cookie.startswith("astra_dash="))

                # POST without CSRF rejected
                self.assertEqual(req("POST", "/api/start", b'{"mode":"loopback"}', {"Cookie": cookie})[0], 403)

                # Start, rotate, remote allowlist, stop
                ah = {"Cookie": cookie, "X-Astra-Csrf": csrf}
                self.assertEqual(req("POST", "/api/start", b'{"mode":"loopback"}', ah)[0], 200)
                st, _, raw = req("GET", "/api/state", headers={"Cookie": cookie})
                self.assertEqual(st, 200)
                state = json.loads(raw)
                self.assertTrue(state["active"])
                self.assertEqual(len(state["pair_code"]), 6)

                self.assertEqual(req("POST", "/api/remote", b'{"action":"OK"}', ah)[0], 200)
                self.assertEqual(req("POST", "/api/remote", b'{"action":"reboot"}', ah)[0], 400)
                self.assertEqual(req("POST", "/api/stop", b"{}", ah)[0], 200)
                state2 = json.loads(req("GET", "/api/state", headers={"Cookie": cookie})[2])
                self.assertFalse(state2["active"])


    def test_tailscale_bind_validation(self):
        self.assertEqual(web_dashboard.verify_dashboard_bind_host("127.0.0.1"), "127.0.0.1")
        self.assertEqual(web_dashboard.verify_dashboard_bind_host("100.64.0.10"), "100.64.0.10")
        for bad in ["0.0.0.0", "10.77.42.1", "192.0.2.10", "8.8.8.8"]:
            with self.assertRaises(ValueError):
                web_dashboard.verify_dashboard_bind_host(bad)


if __name__ == "__main__":
    unittest.main()
