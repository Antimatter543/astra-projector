import http.client
import json
import shutil
import subprocess
import socket
import tempfile
import threading
import time
import unittest
from pathlib import Path

from media import session


class MediaTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.file = Path(folder.name) / "Example.mp4"
        self.file.write_bytes(b"0123456789")

    def start(self):
        self.server = self.enterContext(session([self.file]))
        thread = threading.Thread(target=self.server.serve_forever, args=(0.02,))
        thread.start()
        self.addCleanup(thread.join)
        self.addCleanup(self.server.shutdown)
        self.prefix = self.server.prefix
        status, _, data = self.request(self.prefix + "catalog")
        self.assertEqual(status, 200)
        item = json.loads(data)["items"][0]
        self.assertEqual(item, {"id": item["id"], "title": "Example"})
        self.url = self.prefix + item["id"]

    def request(self, path, method="GET", span=None):
        conn = http.client.HTTPConnection(*self.server.server_address, timeout=3)
        try:
            conn.request(method, path, headers={"Range": span} if span else {})
            response = conn.getresponse()
            return response.status, response.headers, response.read()
        finally:
            conn.close()

    def test_ranges(self):
        self.start()
        self.assertEqual(self.request(self.url, "HEAD")[2], b"")
        for span, expected in [("2-4", b"234"), ("7-", b"789"), ("-2", b"89"),
                               ("8-999", b"89")]:
            status, headers, body = self.request(self.url, span="bytes=" + span)
            self.assertEqual((status, body), (206, expected))
            self.assertEqual(int(headers["Content-Length"]), len(expected))
        for span in ["-", "-0", "9-2", "10-", "0-1,2-3", "9" * 50 + "-"]:
            status, headers, _ = self.request(self.url, span="bytes=" + span)
            self.assertEqual((status, headers["Content-Range"]), (416, "bytes */10"))

    def test_access(self):
        self.start()
        self.assertEqual(self.server.server_address[0], "127.0.0.1")
        for path in ["/catalog", self.prefix + "../Example.mp4", self.url + "?x",
                     self.prefix + "Example.mp4", "/"]:
            self.assertEqual(self.request(path)[0], 404)
        self.assertEqual(self.request(self.url, "POST")[0], 501)
        self.file.unlink()
        self.file.write_bytes(b"private")
        self.assertEqual(self.request(self.url)[2], b"0123456789")

    def test_reject_links_and_empty(self):
        link = self.file.with_name("link.mp4")
        link.symlink_to(self.file)
        self.file.write_bytes(b"")
        for files in [[], [link], [self.file]]:
            with self.assertRaises((OSError, ValueError)), session(files):
                self.fail()

    def pair(self, code, body=None):
        conn = http.client.HTTPConnection(*self.server.server_address, timeout=3)
        try:
            data = json.dumps({"code": code}) if body is None else body
            conn.request("POST", "/pair", body=data,
                         headers={"Content-Type": "application/json"})
            response = conn.getresponse()
            return response.status, response.headers, response.read()
        finally:
            conn.close()

    def wrong(self):
        return f"{(int(self.server.pair_code) + 1) % 1000000:06d}"

    def test_pair_once(self):
        self.start()
        code = self.server.pair_code
        self.assertRegex(code, r"\A[0-9]{6}\Z")
        status, headers, data = self.pair(code)
        self.assertEqual(status, 200)
        self.assertEqual(headers["Content-Type"], "application/json")
        self.assertEqual(headers["Cache-Control"], "no-store")
        reply = json.loads(data)
        self.assertEqual(reply, {"version": 1, "token": self.server.token})
        self.assertEqual("/" + reply["token"] + "/", self.prefix)
        status, _, data = self.request("/" + reply["token"] + "/catalog")
        self.assertEqual(status, 200)
        item = json.loads(data)["items"][0]["id"]
        url = "/" + reply["token"] + "/" + item
        self.assertEqual(self.request(url, span="bytes=3-6")[::2], (206, b"3456"))
        self.assertIsNone(self.server.pair_code)
        status, _, data = self.pair(code)
        self.assertEqual((status, json.loads(data)), (403, {"error": "pairing_failed"}))
        self.assertNotIn(self.server.token.encode(), data)

    def test_pair_lockout(self):
        self.start()
        code = self.server.pair_code
        for attempt in [self.wrong(), "12345", "1234567", "abcdef", self.wrong()]:
            self.assertEqual(self.pair(attempt)[0], 403)
        self.assertEqual(self.server.pair_failures, 5)
        status, _, data = self.pair(code)
        self.assertEqual((status, json.loads(data)), (403, {"error": "pairing_failed"}))
        self.assertEqual(self.request(self.url)[0], 200)

    def test_pair_survives_four_failures(self):
        self.start()
        for _ in range(4):
            self.assertEqual(self.pair(self.wrong())[0], 403)
        self.assertEqual(self.pair(self.server.pair_code)[0], 200)

    def test_pair_expired(self):
        self.start()
        code = self.server.pair_code
        self.assertLessEqual(self.server.pair_expires_at, time.monotonic() + 300)
        self.server.pair_expires_at = time.monotonic() - 1
        status, _, data = self.pair(code)
        self.assertEqual((status, json.loads(data)), (403, {"error": "pairing_failed"}))

    def test_pair_malformed(self):
        self.start()
        code = self.server.pair_code
        self.assertEqual(self.pair(None, body="x" * 129)[0], 413)
        self.assertEqual(self.pair(None, body="x" * 5000)[0], 413)
        for body in ["", "{", "[]", '"' + code + '"', "\xff"]:
            self.assertEqual(self.pair(None, body=body.encode("latin-1"))[0], 400)
        for length in [None, "x", "-1", "1, 1"]:
            with socket.create_connection(self.server.server_address, timeout=3) as sock:
                header = f"Content-Length: {length}\r\n" if length else ""
                sock.sendall(f"POST /pair HTTP/1.1\r\n{header}\r\n".encode())
                self.assertEqual(sock.makefile("rb").readline().split()[1], b"400")
        for path in ["/pair/", "/pair?x", self.prefix + "pair"]:
            conn = http.client.HTTPConnection(*self.server.server_address, timeout=3)
            conn.request("POST", path, body=json.dumps({"code": code}))
            self.assertEqual(conn.getresponse().status, 501)
            conn.close()
        self.assertEqual(self.request("/pair")[0], 404)
        self.assertEqual(self.server.pair_failures, 0)
        self.assertEqual(self.pair(code)[0], 200)

    def held(self):
        """Open a request and leave it unfinished so its worker stays busy."""
        sock = socket.create_connection(self.server.server_address, timeout=3)
        self.addCleanup(sock.close)
        sock.sendall(f"GET {self.url} HTTP/1.1\r\nRange: bytes=2-4\r\n".encode())
        return sock

    def test_concurrent_ranges(self):
        self.start()
        stalled = [self.held() for _ in range(3)]
        # A single-threaded server would hang here behind the stalled requests.
        self.assertEqual(self.request(self.url, span="bytes=5-")[::2], (206, b"56789"))
        results = []
        gate = threading.Barrier(4)

        def fetch(first):
            gate.wait(3)
            results.append(self.request(self.url, span=f"bytes={first}-{first + 1}")[::2])

        threads = [threading.Thread(target=fetch, args=(i,)) for i in range(4)]
        for thread in threads:
            thread.start()
        for thread in threads:
            thread.join(5)
        self.assertEqual(sorted(results), [(206, f"{i}{i + 1}".encode()) for i in range(4)])
        for sock in reversed(stalled):
            sock.sendall(b"\r\n")
            reply = sock.makefile("rb").read()
            self.assertTrue(reply.startswith(b"HTTP/1.0 206"))
            self.assertTrue(reply.endswith(b"\r\n\r\n234"))

    def test_connection_bound(self):
        self.start()
        stalled = [self.held() for _ in range(8)]
        with self.assertRaises((http.client.HTTPException, OSError)):
            self.request(self.url)
        for sock in stalled:
            sock.sendall(b"\r\n")
            self.assertTrue(sock.makefile("rb").read().endswith(b"234"))
        deadline = time.monotonic() + 3
        while True:
            try:
                self.assertEqual(self.request(self.url)[2], b"0123456789")
                break
            except (http.client.HTTPException, OSError):
                self.assertLess(time.monotonic(), deadline)
                time.sleep(0.02)

    def test_port(self):
        with socket.socket() as probe:
            probe.bind(("127.0.0.1", 0))
            free = probe.getsockname()[1]
        with session([self.file], port=free) as server:
            self.assertEqual(server.server_address, ("127.0.0.1", free))
        for port in [-1, 65536, "80", 1.5, True]:
            with self.assertRaises(ValueError), session([self.file], port=port):
                self.fail()

    @unittest.skipUnless(shutil.which("ffmpeg"), "requires ffmpeg")
    def test_audio_video(self):
        cmd = ["ffmpeg", "-v", "error", "-xerror", "-nostdin"]
        subprocess.run(cmd + ["-y", "-f", "lavfi", "-i", "testsrc2=s=1280x720:r=24",
                       "-f", "lavfi", "-i", "sine=frequency=440", "-t", "4",
                       "-c:v", "libx264", "-preset", "ultrafast", "-threads", "2",
                       "-c:a", "aac", "-movflags", "+faststart", self.file],
                       check=True, timeout=30)
        self.start()
        url = f"http://127.0.0.1:{self.server.server_port}{self.url}"
        subprocess.run(cmd + ["-ss", "2", "-i", url, "-map", "0:v", "-map", "0:a",
                       "-f", "null", "-"], check=True, timeout=15)


if __name__ == "__main__":
    unittest.main()
