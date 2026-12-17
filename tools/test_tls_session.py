"""Offline tests for M3 TLS identity, SPKI pinning, bind validation, and token lifecycle."""
import hashlib
import socket
import ssl
import stat
import tempfile
import threading
import time
import unittest
from pathlib import Path
from unittest.mock import patch

from cryptography import x509
from cryptography.hazmat.primitives import serialization

import tls_session


class TlsSessionTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.tls_dir = Path(self.tmp.name) / "tls"

    def test_identity_permissions_and_stability(self):
        first = tls_session.ensure_tls_identity(self.tls_dir)
        second = tls_session.ensure_tls_identity(self.tls_dir)
        self.assertEqual(first["spki_sha256_hex"], second["spki_sha256_hex"])
        self.assertEqual(len(first["spki_sha256_hex"]), 64)
        self.assertEqual(stat.S_IMODE(first["key_path"].stat().st_mode), 0o600)
        self.assertEqual(stat.S_IMODE(self.tls_dir.stat().st_mode), 0o700)

        rotated = tls_session.ensure_tls_identity(self.tls_dir, force_rotate=True)
        self.assertNotEqual(first["spki_sha256_hex"], rotated["spki_sha256_hex"])

    def test_bind_host_restrictions(self):
        self.assertEqual(tls_session.verify_bind_host("127.0.0.1"), "127.0.0.1")
        for bad in ["0.0.0.0", "192.0.2.10", "100.64.0.10", "::", "localhost"]:
            with self.assertRaises(ValueError):
                tls_session.verify_bind_host(bad)
        with patch("tls_session.subprocess.check_output", return_value=b"8: projlab0 inet 10.77.42.1/24\n"):
            self.assertEqual(tls_session.verify_bind_host("10.77.42.1"), "10.77.42.1")
        with patch("tls_session.subprocess.check_output", return_value=b"8: projlab0 inet 10.0.0.1/24\n"):
            with self.assertRaises(RuntimeError):
                tls_session.verify_bind_host("10.77.42.1")

    def test_real_tls_spki_pin_handshake(self):
        info = tls_session.ensure_tls_identity(self.tls_dir)
        srv_ctx = tls_session.build_server_ssl_context(info["cert_path"], info["key_path"])

        raw_srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        raw_srv.bind(("127.0.0.1", 0))
        port = raw_srv.getsockname()[1]
        raw_srv.listen(2)

        def accept_once():
            with raw_srv:
                conn, _ = raw_srv.accept()
                with srv_ctx.wrap_socket(conn, server_side=True) as tls_conn:
                    tls_conn.recv(16)
                    tls_conn.sendall(b"OK")

        t = threading.Thread(target=accept_once, daemon=True)
        t.start()

        cli_ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        cli_ctx.check_hostname = False
        cli_ctx.verify_mode = ssl.CERT_NONE  # Manual SPKI pin check below (mimics Android TrustManager)
        with socket.create_connection(("127.0.0.1", port), timeout=5) as raw_cli:
            with cli_ctx.wrap_socket(raw_cli) as tls_cli:
                der_cert = tls_cli.getpeercert(binary_form=True)
                cert = x509.load_der_x509_certificate(der_cert)
                spki = cert.public_key().public_bytes(
                    serialization.Encoding.DER,
                    serialization.PublicFormat.SubjectPublicKeyInfo,
                )
                pin = hashlib.sha256(spki).hexdigest()
                self.assertEqual(pin, info["spki_sha256_hex"])
                tls_cli.sendall(b"PING")
                self.assertEqual(tls_cli.recv(16), b"OK")
        t.join(timeout=3)

    def test_session_manager_lifecycle(self):
        mgr = tls_session.SessionManager(pair_ttl=60, session_ttl=60, max_pair_failures=3)
        code = mgr.pair_code
        self.assertIsNotNone(code)
        self.assertIsNone(mgr.exchange_pair_code("000000" if code != "000000" else "111111"))
        token = mgr.exchange_pair_code(code)
        self.assertIsNotNone(token)
        self.assertTrue(mgr.validate_token(token))
        # One-time code cannot be reused
        self.assertIsNone(mgr.exchange_pair_code(code))
        # Revocation works immediately
        self.assertTrue(mgr.revoke_token(token))
        self.assertFalse(mgr.validate_token(token))

    def test_session_manager_lockout_and_expiry(self):
        mgr = tls_session.SessionManager(pair_ttl=60, session_ttl=0.05, max_pair_failures=2)
        code = mgr.pair_code
        wrong = "999999" if code != "999999" else "888888"
        self.assertIsNone(mgr.exchange_pair_code(wrong))
        self.assertIsNone(mgr.exchange_pair_code(wrong))
        # Now locked out even with the correct code
        self.assertIsNone(mgr.exchange_pair_code(code))

        # Fresh code -> token expires after 0.05s
        code2 = mgr.rotate_pair_code()
        tok = mgr.exchange_pair_code(code2)
        self.assertTrue(mgr.validate_token(tok))
        time.sleep(0.08)
        self.assertFalse(mgr.validate_token(tok))


if __name__ == "__main__":
    unittest.main()
