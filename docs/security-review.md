# Astra Media Suite — Adversarial Security Review & Live Isolation Proof

**Date:** 17 December 2026 · **Target:** HY300 Ultra (`Projector_20251031.192727`, `10.77.42.10` on `projlab0`)

## Threat Model
Treat the HY300 Ultra firmware as **untrusted** (`AUDIT.md`: public Android test platform keys, permissive SELinux, setuid `hotacksu`, running root `qw` daemon). Assume anything rendered on the projector is visible to the OS, and any network request coming **from** `10.77.42.10` could be crafted by a compromised process on the projector.

## 1. Live Projector Network Isolation Verification (Measured from `10.77.42.10`)
Executed directly inside the HY300 Ultra (`adb -P 5041 -s 10.77.42.10:5555 shell`) with a **positive control** (`toybox nc -w 1 10.77.42.10 5555` → `POSITIVE_CONTROL_OPEN`) confirming the probe tool works:

| Probe Target | Category | Result |
|---|---|---|
| `10.77.42.10:5555` (self) | Positive control | **OPEN** (confirms `toybox nc` works) |
| `1.1.1.1:53`, `8.8.8.8:443` | Internet DNS / HTTPS | **BLOCKED** |
| `192.0.2.1:80`, `192.0.2.10:22` | Home router / laptop Wi-Fi LAN | **BLOCKED** |
| `100.64.0.10:22` | Laptop Tailscale IP | **BLOCKED** |
| `10.77.42.1` (ICMP ping) | Laptop AP host | **BLOCKED** |
| `10.77.42.1:{22, 5037, 5041, 631, 8090, 8384, 18443}` | Laptop SSH, ADB, CUPS, local services, unopened media port | **BLOCKED** |
| `ip -4 route` / `ip -6 route` / `net.dns1,2` | Routing & DNS | Only `10.77.42.0/24`; **zero IPv6 routes, zero default gateway, zero DNS** |
| `tools/guard.py status` | Vendor telemetry/ad/store controls | `eventuploadservice`, `screensaversdk`, `storeos` all disabled for user 0; LuminaOS, HDMI, focus, BT remote healthy |

## 2. Adversarial Findings & Mitigations Implemented

| Vector | Potential Abuse | Mitigation Verified |
|---|---|---|
| **Offline RTC clock skew on TLS cert** | Offline HY300 Ultra clock sits at `2025-10-31` while laptop clock is `2026-12-17`; a cert starting `now - 5m` would be rejected as "not yet valid". | `tls_session.py` sets `not_valid_before = 2020-01-01` (+10y); `PinTrust` verifies the exact SHA-256 SPKI pin on the leaf cert AND server enforces real wall-clock pairing/session expiry on the laptop. |
| **Concurrent FFmpeg transcode DoS** | A compromised projector could simultaneously request 8 uncached MKV/AC3 items to exhaust laptop CPU and 21 GiB NVMe. | `MediaLibraryStore` serializes remux/transcode behind `_transcode_lock` and enforces a `2 GiB` LRU disk quota (`_enforce_cache_quota`) before writing new cache files. |
| **Unicode digit `Content-Length` crash** | Python's `str.isdigit()` accepts Unicode superscripts (`"²"`) which crash `int()`. | `astra_server.py` enforces `re.fullmatch(r"^[0-9]{1,6}$", raw_len, re.ASCII)`; tested directly via raw TLS socket in `test_security_boundaries.py`. |
| **SQLite / xdotool flood DoS** | Compromised projector spamming `POST /progress` or `POST /cast/control`. | Per-item progress rate limit (`429` above 4 req/s), global cast control rate limit (`429` above 5 req/s), and strict integer bounds `[0, 86_400_000]` rejecting `bool` and huge ints. |
| **Path traversal & URL-encoding tricks** | `%2e%2e`, backslashes, `?query`, `#frag`, oversized paths, symlinks. | All paths rejected if `len > 256`, non-ASCII, or containing `?`, `#`, `..`, `%`, `\`; files opened with `O_NOFOLLOW`; all IDs strictly `^[0-9a-f]{32}$`; cast artifacts strictly `^(stream\.m3u8|seg_[0-9]{1,6}\.ts)$`. |
| **HTTP redirect / SSRF / Proxy bypass** | Malicious redirect or system proxy steering `Astra Media` off loopback/projlab. | Single choke point `CatalogClient.open()` uses `Proxy.NO_PROXY`, `setInstanceFollowRedirects(false)`, `setUseCaches(false)`, re-validates `URL.getHost()/getPort()`, and enforces `HttpRangeMediaDataSource` through `open()` (avoiding Android `MediaPlayer.setDataSource(String)` auto-redirects). |
| **Cleartext leak over Wi-Fi** | Accidentally talking plain HTTP to `10.77.42.1`. | Android `network_security_config.xml` sets `cleartextTrafficPermitted="false"` globally (cleartext permitted **only** to `127.0.0.1`); `astra_server.py` raises `ValueError` if `10.77.42.1` is started without TLS. |
| **Unicode Bidi / HTML UI spoofing** | Right-to-left override (`U+202E`) or `<script>` tags in filenames or SRT subtitles. | Stripped in both `library.py` (`_BIDI_RE`, `_TAG_RE`) and `CatalogClient.java` (`Character.FORMAT`, `isISOControl`); rendered strictly as plain text on Canvas (zero `WebView`). |
| **Stored secrets / exported URL handler** | Other stock apps hijacking `Astra Media` or extracting saved tokens. | `local.astra.media/.Main` exports `ACTION_MAIN` only (zero URL extras); `PlayerActivity` is `exported="false"`; `SessionStore` holds tokens and pins in RAM only (zero `SharedPreferences`, files, or `Log`). |
| **Laptop web control exposure** | Projector or LAN device accessing `tools/web_dashboard.py`. | Bound strictly to `127.0.0.1`, per-run random auth token cookie (`HttpOnly; SameSite=Strict`), and mandatory `X-Astra-Csrf` header on all POST actions. |

## 3. Remaining Boundaries (Honest Limits)
- No claim is made that the projector OS itself is trustworthy; keep it permanently off the home network and internet.
- Any video/title you choose to play on the projector is visible to the projector OS.
- When using `tools/hotspot.sh --media 18443`, only TCP `10.77.42.10 → 10.77.42.1:18443` is opened; IPv6, forwarding, DNS, gateway, LAN, VPN, and all other laptop ports remain dropped.
