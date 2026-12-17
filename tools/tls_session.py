#!/usr/bin/env python3
"""M3 hardened TLS & isolation guard for Astra Media on ProjectorLab.

Generates a local self-signed ECDSA P-256 certificate scoped strictly to
10.77.42.1 (projlab0) and 127.0.0.1 (loopback testing), computes its
SHA-256 SubjectPublicKeyInfo (SPKI) pin, enforces strict interface bind
checks (never 0.0.0.0, LAN, or Tailscale), and manages expiring/revocable
session tokens.
"""
from __future__ import annotations

import base64
import datetime as dt
import hashlib
import ipaddress
import os
import secrets
import ssl
import subprocess
import threading
import time
from pathlib import Path

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import ExtendedKeyUsageOID, NameOID

ROOT = Path(__file__).resolve().parents[1]
DEFAULT_TLS_DIR = ROOT / "private" / "tls"
PROJLAB_IFACE = "projlab0"
PROJLAB_IP = "10.77.42.1"
ALLOWED_BIND_HOSTS = frozenset({"127.0.0.1", PROJLAB_IP})
DEFAULT_MEDIA_PORT = 18443


def verify_bind_host(host: str, check_interface: bool = True) -> str:
    """Reject any bind address outside loopback or the isolated projlab0 AP."""
    if host not in ALLOWED_BIND_HOSTS:
        raise ValueError(
            f"Refusing to bind Astra Media to {host!r}; only 127.0.0.1 or "
            f"{PROJLAB_IP} ({PROJLAB_IFACE}) are permitted."
        )
    if host == PROJLAB_IP and check_interface:
        out = subprocess.check_output(
            ["ip", "-4", "-o", "addr", "show", "dev", PROJLAB_IFACE],
            stderr=subprocess.STDOUT,
            timeout=5,
        ).decode(errors="replace")
        if f"inet {PROJLAB_IP}/24" not in out:
            raise RuntimeError(
                f"Expected {PROJLAB_IP}/24 on {PROJLAB_IFACE}; refusing to serve."
            )
    return host


def verify_isolation_rules() -> None:
    """Verify the projector_lab nftables forwarding drop rules are active."""
    try:
        out = subprocess.check_output(
            ["nft", "list", "chain", "inet", "projector_lab", "transit"],
            stderr=subprocess.STDOUT,
            timeout=5,
        ).decode(errors="replace")
    except (OSError, subprocess.SubprocessError) as exc:
        raise RuntimeError(
            "Unable to verify projector_lab transit nftables rules (may need root)"
        ) from exc
    if f'iifname "{PROJLAB_IFACE}"' not in out or "drop" not in out:
        raise RuntimeError("ProjectorLab transit isolation rules are not active.")


def compute_spki_pin(cert_pem: bytes) -> tuple[str, str]:
    """Return (sha256_hex, sha256_base64) of the certificate's DER SPKI."""
    cert = x509.load_pem_x509_certificate(cert_pem)
    spki_der = cert.public_key().public_bytes(
        serialization.Encoding.DER,
        serialization.PublicFormat.SubjectPublicKeyInfo,
    )
    digest = hashlib.sha256(spki_der).digest()
    return digest.hex(), base64.b64encode(digest).decode("ascii")


def ensure_tls_identity(tls_dir: Path = DEFAULT_TLS_DIR, force_rotate: bool = False) -> dict:
    """Ensure a local P-256 self-signed cert/key exist with 0o600 permissions.

    Returns a dict with cert_path, key_path, spki_sha256_hex, spki_sha256_b64,
    and a short human-verifiable fingerprint (first 12 hex chars grouped 4-4-4).
    """
    tls_dir = Path(tls_dir)
    tls_dir.mkdir(parents=True, exist_ok=True)
    os.chmod(tls_dir, 0o700)

    cert_path = tls_dir / "astra_media.crt"
    key_path = tls_dir / "astra_media.key"

    need_gen = force_rotate or not (cert_path.is_file() and key_path.is_file())
    if not need_gen:
        try:
            cert = x509.load_pem_x509_certificate(cert_path.read_bytes())
            now = dt.datetime.now(dt.timezone.utc)
            if cert.not_valid_after_utc <= now + dt.timedelta(days=14):
                need_gen = True
        except Exception:
            need_gen = True

    if need_gen:
        private_key = ec.generate_private_key(ec.SECP256R1())
        now = dt.datetime.now(dt.timezone.utc)
        subject = issuer = x509.Name(
            [
                x509.NameAttribute(NameOID.COMMON_NAME, "Astra Media Lab"),
                x509.NameAttribute(NameOID.ORGANIZATION_NAME, "HY300 Lab Local"),
            ]
        )
        san = x509.SubjectAlternativeName(
            [
                x509.IPAddress(ipaddress.IPv4Address(PROJLAB_IP)),
                x509.IPAddress(ipaddress.IPv4Address("127.0.0.1")),
            ]
        )
        cert = (
            x509.CertificateBuilder()
            .subject_name(subject)
            .issuer_name(issuer)
            .public_key(private_key.public_key())
            .serial_number(x509.random_serial_number())
            .not_valid_before(dt.datetime(2020, 1, 1, tzinfo=dt.timezone.utc))
            .not_valid_after(now + dt.timedelta(days=3650))
            .add_extension(x509.BasicConstraints(ca=False, path_length=None), critical=True)
            .add_extension(
                x509.KeyUsage(
                    digital_signature=True,
                    content_commitment=False,
                    key_encipherment=False,
                    data_encipherment=False,
                    key_agreement=False,
                    key_cert_sign=False,
                    crl_sign=False,
                    encipher_only=False,
                    decipher_only=False,
                ),
                critical=True,
            )
            .add_extension(
                x509.ExtendedKeyUsage([ExtendedKeyUsageOID.SERVER_AUTH]),
                critical=False,
            )
            .add_extension(san, critical=False)
            .sign(private_key, hashes.SHA256())
        )
        key_bytes = private_key.private_bytes(
            serialization.Encoding.PEM,
            serialization.PrivateFormat.PKCS8,
            serialization.NoEncryption(),
        )
        cert_bytes = cert.public_bytes(serialization.Encoding.PEM)

        # Write key atomically with 0o600 before moving into place.
        tmp_key = tls_dir / f".key.{secrets.token_hex(6)}"
        fd = os.open(tmp_key, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        try:
            os.write(fd, key_bytes)
        finally:
            os.close(fd)
        os.replace(tmp_key, key_path)
        os.chmod(key_path, 0o600)

        tmp_cert = tls_dir / f".crt.{secrets.token_hex(6)}"
        fd = os.open(tmp_cert, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o644)
        try:
            os.write(fd, cert_bytes)
        finally:
            os.close(fd)
        os.replace(tmp_cert, cert_path)
    else:
        os.chmod(key_path, 0o600)
        cert_bytes = cert_path.read_bytes()

    pin_hex, pin_b64 = compute_spki_pin(cert_bytes)
    short = f"{pin_hex[:4]}-{pin_hex[4:8]}-{pin_hex[8:12]}".upper()
    return {
        "cert_path": cert_path,
        "key_path": key_path,
        "spki_sha256_hex": pin_hex,
        "spki_sha256_b64": pin_b64,
        "short_pin": short,
    }


def build_server_ssl_context(cert_path: Path, key_path: Path) -> ssl.SSLContext:
    """Create a hardened TLS 1.2+ server SSLContext."""
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.minimum_version = ssl.TLSVersion.TLSv1_2
    ctx.options |= ssl.OP_NO_COMPRESSION | ssl.OP_SINGLE_ECDH_USE
    ctx.load_cert_chain(certfile=str(cert_path), keyfile=str(key_path))
    return ctx


class SessionManager:
    """Manages short-lived pairing codes and expiring/revocable session tokens."""

    def __init__(self, pair_ttl: float = 300.0, session_ttl: float = 21600.0, max_pair_failures: int = 5):
        self._lock = threading.Lock()
        self._pair_ttl = float(pair_ttl)
        self._session_ttl = float(session_ttl)
        self._max_pair_failures = int(max_pair_failures)
        self._pair_code: str | None = None
        self._pair_expires: float = 0.0
        self._pair_failures: int = 0
        self._sessions: dict[str, float] = {}
        self.rotate_pair_code()

    def rotate_pair_code(self) -> str:
        with self._lock:
            code = f"{secrets.randbelow(1_000_000):06d}"
            self._pair_code = code
            self._pair_expires = time.monotonic() + self._pair_ttl
            self._pair_failures = 0
            return code

    @property
    def pair_code(self) -> str | None:
        with self._lock:
            if self._pair_code is not None and time.monotonic() > self._pair_expires:
                self._pair_code = None
            return self._pair_code

    def exchange_pair_code(self, supplied: str) -> str | None:
        """Consume the one-time 6-digit code and mint an expiring session token."""
        if not isinstance(supplied, str) or len(supplied) != 6 or not supplied.isdigit():
            with self._lock:
                self._pair_failures += 1
                if self._pair_failures >= self._max_pair_failures:
                    self._pair_code = None
            return None
        now = time.monotonic()
        with self._lock:
            if self._pair_code is None or now > self._pair_expires:
                self._pair_code = None
                return None
            if self._pair_failures >= self._max_pair_failures:
                self._pair_code = None
                return None
            if not secrets.compare_digest(supplied, self._pair_code):
                self._pair_failures += 1
                if self._pair_failures >= self._max_pair_failures:
                    self._pair_code = None
                return None
            self._pair_code = None
            token = secrets.token_urlsafe(32)
            self._sessions[token] = now + self._session_ttl
            return token

    def validate_token(self, token: str) -> bool:
        """Verify an active, unexpired session token using constant-time checks."""
        if not isinstance(token, str) or not (16 <= len(token) <= 128):
            return False
        now = time.monotonic()
        with self._lock:
            expired = [t for t, exp in self._sessions.items() if now > exp]
            for t in expired:
                del self._sessions[t]
            matched = False
            for active in self._sessions:
                if secrets.compare_digest(token, active):
                    matched = True
            return matched

    def revoke_token(self, token: str) -> bool:
        with self._lock:
            return self._sessions.pop(token, None) is not None

    def revoke_all(self) -> int:
        with self._lock:
            n = len(self._sessions)
            self._sessions.clear()
            self._pair_code = None
            return n


if __name__ == "__main__":
    info = ensure_tls_identity()
    print(f"Cert:      {info['cert_path']}")
    print(f"SPKI hex:  {info['spki_sha256_hex']}")
    print(f"SPKI b64:  {info['spki_sha256_b64']}")
    print(f"Short pin: {info['short_pin']}")
