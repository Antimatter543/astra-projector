# Astra Projector Suite

**A privacy-first, offline-by-design Smart-TV launcher, hardware media player, and laptop/phone companion suite for budget Android projectors (tested on HY300 Ultra / Allwinner H726 / Android 14).**

Keep questionable stock projector firmware **permanently off your home Wi-Fi and off the internet**, while still enjoying a clean couch streaming experience: posters, Movies & TV Shows, seasons & episodes, Continue Watching, subtitles, on-screen search, live wireless laptop/browser window casting, and phone/laptop remote control.

![Astra Home on 1280×720 projector](docs/images/home.png)

| Offline Couch Library | On-Screen D-Pad Search | Pinned-TLS 720p + Subtitles |
|---|---|---|
| ![Astra Library](docs/images/library.png) | ![On-screen search](docs/images/search.png) | ![720p hardware decode + subtitles](docs/images/subtitles.png) |

## Why Astra?
Many inexpensive Android projectors ship with public test signing keys, permissive SELinux, ad SDKs, telemetry, or undocumented privileged binaries. Rather than trusting stock firmware on your home network—or risking a bricked device with unverified ROM flashes—**Astra keeps the projector offline on an isolated hotspot and moves all networking, accounts, media storage, and transcoding to your trusted laptop.**

### What This Protects (and What Remains Untrusted)
- **Protected:** Your home Wi-Fi credentials, personal accounts, browser cookies, home LAN, Tailscale/VPN, and arbitrary laptop files never touch the projector. The isolated hotspot (`tools/hotspot.sh`) drops all forwarding, internet, DNS, gateway, IPv6, and unrelated laptop ports.
- **Not magically fixed:** A custom launcher/player cannot repair stock firmware signing, SELinux mode, or vendor root daemons. Assume the projector OS can observe any video title or pixel rendered on screen.

## Suite Components

| Component | Runs On | Permissions | Role |
|---|---|---|---|
| **Astra Home** (`screen/`) | Projector | **Zero permissions** | 1280×720 twilight launcher, calibration test patterns, offline library preview, portable LuminaOS/MagCubic settings fallback |
| **Astra Media** (`media/`) | Projector | **`INTERNET` only** | Hardware-accelerated player (`MediaPlayer` + 4 MiB aligned LRU `MediaDataSource`), pinned self-signed TLS, on-screen Search, Next Episode, native Canvas SRT/VTT subtitles, Continue Watching, and **Live Cast** (`CastActivity` + loopback pinned-TLS `CastRelay`) |
| **Astra Settings** (`settings/`) | Projector | **Zero permissions** | Recovery helper opening Android Developer Options / System Settings |
| **Astra Media Server & Library** (`tools/astra_server.py`, `tools/library.py`, `tools/tls_session.py`, `tools/cast.py`) | Laptop | Loopback or `10.77.42.1` TLS only | Opt-in SQLite catalog, Movie & Season/Episode parser, lossless MKV→MP4 remux / 720p H.264/AAC transcode, bounded JPEG thumbnails, SRT/VTT cue parser, live isolated X11 window HLS casting (VAAPI hardware H.264 + PipeWire desktop audio) |
| **Astra Companion & Phone Web Remote** (`tools/companion.py`, `tools/web_dashboard.py`, `tools/remote.py`) | Laptop / Phone (Tailscale) | Local PyQt5 or Tailscale-only tokenized PWA | Manage approved folders, start Lab or Direct-TLS sessions, 1-click pairing, live laptop window cast picker, and thumb-friendly phone remote with zero ADB keys on the phone |

## Tested Build Matrix
- **Tested:** HY300 Ultra · Allwinner H726 (`sun50iw15p1`, `h726-p2`) · Android 14 (SDK 34) · Build `Projector_20251031.192727` · 1280×720 native panel.
- **Other H726/Android TV projectors:** `Astra Home` and `Astra Media` use standard Android API 26+ APIs and runtime package checks (`com.htc.luminaos` / `com.htc.magcubicos`). Do not copy package-disable lists or calibration data blindly across different firmware builds.

## Quick Start

```sh
# 1. Run all offline tests and build all 3 verified APKs
#    (Requires JDK 21, Android SDK 35, Python 3.11+, FFmpeg, PyQt5, cryptography)
./tools/check_all.sh

# 2. Launch the laptop companion UI (or mobile-friendly Tailscale remote)
python3 -B tools/companion.py
# Or for phone remote over Tailscale (unreachable from the isolated projector):
python3 -B tools/web_dashboard.py --tailscale

# 3. For everyday no-ADB Direct Pinned-TLS playback on the isolated hotspot:
sudo ./tools/hotspot.sh --media 18443
```

See [docs/astra-media-guide.md](docs/astra-media-guide.md), [docs/security-review.md](docs/security-review.md), [AUDIT.md](AUDIT.md), and [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
