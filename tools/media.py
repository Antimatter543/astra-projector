"""Session-only local MP4 catalog for the laptop. No device or network setup."""
import argparse
import json
import os
import re
import secrets
import stat
import threading
import time
from contextlib import ExitStack, contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

WORKERS = 8
PAIR_SECONDS = 300
PAIR_ATTEMPTS = 5
PAIR_BODY = 128


def interval(header, size):
    """Return inclusive byte offsets. Reject multipart and unbounded numbers."""
    match = re.fullmatch(r"bytes=([0-9]{0,19})-([0-9]{0,19})", header)
    if not match:
        raise ValueError
    first, last = match.groups()
    if not first:
        return max(0, size - int(last)), size - 1
    start = int(first)
    end = min(int(last), size - 1) if last else size - 1
    if start > end:
        raise ValueError
    return start, end


class MediaServer(ThreadingHTTPServer):
    """Loopback server with at most WORKERS requests in flight. Extras are dropped."""
    daemon_threads = True
    allow_reuse_address = True

    def __init__(self, address, handler):
        self.slots = threading.Semaphore(WORKERS)
        self.closing = False
        super().__init__(address, handler)

    def process_request(self, request, client_address):
        if not self.slots.acquire(blocking=False):
            self.shutdown_request(request)
            return
        try:
            super().process_request(request, client_address)
        except BaseException:
            self.slots.release()
            raise

    def process_request_thread(self, request, client_address):
        try:
            super().process_request_thread(request, client_address)
        finally:
            self.slots.release()

    def drain(self):
        """Wait for in-flight requests so no worker reads a closed descriptor."""
        self.closing = True
        for _ in range(WORKERS):
            self.slots.acquire()


class MediaHandler(BaseHTTPRequestHandler):
    def setup(self):
        self.request.settimeout(5)
        super().setup()

    def log_message(self, *args):
        pass  # Request paths contain the session secret.

    def do_HEAD(self):
        self.do_GET()

    def do_GET(self):
        try:
            self.respond()
        except (ConnectionError, TimeoutError):
            pass  # Players abandon requests during seeks.

    def do_POST(self):
        if self.path != "/pair":
            self.send_error(501)
            return
        try:
            self.pair()
        except (ConnectionError, TimeoutError):
            pass

    def reply(self, status, payload):
        body = json.dumps(payload).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def pair(self):
        """Trade the one-time code for the session token. Five wrong tries end pairing."""
        lengths = self.headers.get_all("Content-Length", [])
        if len(lengths) != 1 or not re.fullmatch(r"[0-9]{1,12}", lengths[0].strip()):
            self.reply(400, {"error": "bad_request"})
            return
        length = int(lengths[0])
        if length > PAIR_BODY:
            self.rfile.read(min(length, 65536))  # Let the client read the refusal.
            self.reply(413, {"error": "too_large"})
            return
        try:
            message = json.loads(self.rfile.read(length))
            if not isinstance(message, dict):
                raise ValueError
        except (ValueError, RecursionError):
            self.reply(400, {"error": "bad_request"})
            return
        code = message.get("code")
        valid = isinstance(code, str) and re.fullmatch(r"[0-9]{6}", code, re.ASCII)
        server = self.server
        with server.pair_lock:
            expected = server.pair_code
            if (expected is None or server.pair_failures >= PAIR_ATTEMPTS
                    or time.monotonic() >= server.pair_expires_at):
                server.pair_code = None
                granted = False
            elif valid and secrets.compare_digest(code, expected):
                server.pair_code = None
                granted = True
            else:
                server.pair_failures += 1
                if server.pair_failures >= PAIR_ATTEMPTS:
                    server.pair_code = None
                granted = False
        if granted:
            self.reply(200, {"version": 1, "token": server.token})
        else:
            self.reply(403, {"error": "pairing_failed"})

    def respond(self):
        if self.path == self.server.prefix + "catalog":
            body = self.server.catalog
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            if self.command == "GET":
                self.wfile.write(body)
            return
        item = self.server.items.get(self.path)
        if item is None:
            self.send_error(404)
            return
        fd, size = item
        ranges = self.headers.get_all("Range", [])
        start, end = 0, size - 1
        if ranges:
            try:
                if len(ranges) != 1:
                    raise ValueError
                start, end = interval(ranges[0], size)
                if start > end:
                    raise ValueError
            except ValueError:
                self.send_response(416)
                self.send_header("Content-Range", f"bytes */{size}")
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
        self.send_response(206 if ranges else 200)
        if ranges:
            self.send_header("Content-Range", f"bytes {start}-{end}/{size}")
        self.send_header("Content-Type", "video/mp4")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Accept-Ranges", "bytes")
        self.send_header("Content-Length", str(end - start + 1))
        self.end_headers()
        if self.command == "GET":
            while start <= end and not self.server.closing:
                block = os.pread(fd, min(65536, end - start + 1), start)
                if not block:
                    return
                self.wfile.write(block)
                start += len(block)


@contextmanager
def session(paths, port=0):
    if not 1 <= len(paths) <= 100:
        raise ValueError("Select 1 to 100 MP4 files")
    if isinstance(port, bool) or not isinstance(port, int) or not 0 <= port <= 65535:
        raise ValueError("Port must be 0 to 65535")
    with ExitStack() as stack:
        token = secrets.token_urlsafe(32)
        prefix = "/" + token + "/"
        items = {}
        entries = []
        for filename in paths:
            path = Path(filename)
            if path.suffix.lower() != ".mp4" or not path.is_file():
                raise ValueError("Select regular MP4 files only")
            fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
            stack.callback(os.close, fd)
            info = os.fstat(fd)
            if not stat.S_ISREG(info.st_mode) or not info.st_size:
                raise ValueError("Empty or invalid file")
            key = secrets.token_hex(16)
            items[prefix + key] = fd, info.st_size
            title = "".join(c for c in path.stem if c.isprintable()).strip()
            entries.append({"id": key, "title": title[:120] or "Untitled"})
        server = stack.enter_context(MediaServer(("127.0.0.1", port), MediaHandler))
        stack.callback(server.drain)
        server.token = token
        server.prefix = prefix
        server.pair_lock = threading.Lock()
        server.pair_code = f"{secrets.randbelow(1000000):06d}"
        server.pair_expires_at = time.monotonic() + PAIR_SECONDS
        server.pair_failures = 0
        server.items = items
        server.catalog = json.dumps({"version": 1, "items": entries}).encode()
        yield server


def port_number(text):
    if not re.fullmatch(r"[0-9]{1,5}", text, re.ASCII) or int(text) > 65535:
        raise argparse.ArgumentTypeError("port must be 0 to 65535")
    return int(text)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("files", nargs="+")
    parser.add_argument("--port", type=port_number, default=0,
                        help="loopback port, 0 picks a free one")
    args = parser.parse_args()
    try:
        with session(args.files, args.port) as server:
            print(f"http://127.0.0.1:{server.server_port}{server.prefix}catalog")
            print(f"Loopback port: {server.server_port}")
            print(f"Pairing code: {server.pair_code} (single use, valid for 5 minutes)",
                  flush=True)
            server.serve_forever()
    except KeyboardInterrupt:
        pass
    except (ValueError, OSError) as error:
        parser.error(str(error))
