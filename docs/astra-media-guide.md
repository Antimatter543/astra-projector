# Astra Media Suite — Architecture & Couch Operator Guide

The Astra suite turns an offline, isolated HY300 Ultra (Allwinner H726 / Android 14) into a couch-friendly Smart-TV projector while keeping all personal accounts, library storage, internet access, and transcoding strictly on your trusted laptop.

## Components

| Component | Runs On | Permissions / Boundary | Purpose |
|---|---|---|---|
| **Astra Home** (`local.astra.screen`, `screen/`) | Projector | **Zero Android permissions.** `.Home` alias stays disabled; LuminaOS stays stock Home. | Clean 1280×720 launcher (Library preview, HDMI, Files, Apps, Test patterns, Projector settings with LuminaOS/MagCubic fallback, Sound, Bluetooth, Astra Settings). |
| **Astra Media** (`local.astra.media`, `media/`) | Projector | **`INTERNET` only.** No exported arbitrary URL handler, no HTTP redirects, no stored secrets on disk, cleartext forbidden outside `127.0.0.1`. | Hardware-accelerated couch client (`c2.allwinner.avc/hevc/vp9` + 48 kHz audio), 4 MiB aligned LRU block cache, pinned self-signed TLS, Movies/TV/Continue Watching, local poster thumbnails, native Canvas subtitles, Cinema OSD. |
| **Astra Media Companion** (`tools/companion.py`) | Laptop | Local PyQt5 app (`Astra Media Companion` in application menu). No background daemon. | Pick approved folders/files, launch Lab ADB or Direct TLS sessions, display one-time 6-digit pairing codes and TLS SPKI pins, revoke sessions, clear watch history. |
| **Astra Remote** (`tools/remote.py`) | Laptop | Local PyQt5 app over isolated ADB server `5041`. | D-pad, volume, play/pause, plus one-click launch of **Astra Home (`A`)** and **Astra Media (`W`)**. |
| **Astra Media Server** (`tools/astra_server.py`, `tools/library.py`, `tools/tls_session.py`, `tools/cast.py`) | Laptop | Binds strictly to `127.0.0.1` or `10.77.42.1` (`projlab0`, TLS mandatory). | Opt-in SQLite catalog (`private/library.sqlite3`), Movie & Season/Episode parser, auto MKV→MP4 remux / 720p transcode, bounded JPEG thumbnails (≤64 KiB), SRT/VTT cue parser, Continue Watching sync, M5 isolated window HLS cast. |

## Security Boundaries

```text
Trusted Laptop (internet, accounts, files)           Isolated HY300 Ultra (zero internet)
┌──────────────────────────────────────────┐         ┌──────────────────────────────────────┐
│ MediaLibraryStore (private/library.db)   │         │ Astra Home (0 permissions)           │
│   └─ stable library_id + watch history   │         │   └─ offline dashboard & patterns    │
│                                          │         │                                      │
│ Astra Media Server (127.0.0.1 / projlab0)│  TLS    │ Astra Media (INTERNET only)          │
│   ├─ ECDSA P-256 cert + SPKI SHA-256 pin │◄───────►│   ├─ verifies 12-hex SPKI pin        │
│   ├─ 1-time 6-digit pair code (5 tries)  │ (or ADB │   ├─ RAM-only rotating session token │
│   ├─ rotating 32-hex session item IDs    │ reverse)│   ├─ Proxy.NO_PROXY, no redirects    │
│   └─ bounded range / thumb / sub / prog  │         │   └─ 4 MiB LRU MediaDataSource + C2  │
└──────────────────────────────────────────┘         └──────────────────────────────────────┘
```

- **No projector internet:** `tools/hotspot.sh` drops all forwarding (`transit` chain), IPv6, DNS, gateway, home LAN, and VPN traffic.
- **No cleartext over Wi-Fi:** `media/res/xml/network_security_config.xml` sets `<base-config cleartextTrafficPermitted="false"/>`, permitting cleartext only to `127.0.0.1` for lab ADB loopback testing. Direct `10.77.42.1` sessions require TLS 1.2+ and an exact SPKI SHA-256 pin match.
- **No filesystem paths or URLs on the wire:** Every session maps approved items to fresh random 32-char hex IDs. Missing or removed files are skipped gracefully.
- **Zero stored credentials on the projector:** Session tokens and pins live in `SessionStore` RAM only and are wiped on Disconnect or exit.

## Using It from the Couch

### Option A — Works Right Now (Lab Loopback Mode, No Hotspot Restart)
1. On the laptop, open **Astra Media Companion** from your application menu (or run `python3 -B tools/companion.py`).
2. Click **+ Add Video Files** or **+ Add Folder** to register approved movies or TV folders (`.mp4`, `.m4v`, `.mkv`, `.webm`, `.mov`, plus matching sidecar `.srt`/`.vtt` subtitles).
3. Click **Start Lab Session (ADB)** — Companion verifies the projector build, sets up a temporary `adb -P 5041 reverse tcp:18080`, and displays a one-time **6-digit pairing code**.
4. Click **Open Astra Media on Projector** (or launch **Astra Media** from the projector), enter the 6-digit code in **Lab (ADB)** mode, and press **Enter/OK**.
5. When finished, click **Stop & Revoke** — this revokes the session token and removes the temporary ADB reverse mapping automatically.

### Option B — Everyday Direct Pinned-TLS Mode (No ADB Required)
Next time you start `ProjectorLab` cleanly:
1. Start the isolated hotspot with the single-port media allow-rule (still blocks all internet, LAN, VPN, DNS, forwarding, and IPv6):
   ```sh
   sudo ./tools/hotspot.sh --media 18443
   ```
2. Open **Astra Media Companion** → click **Start Direct TLS (ProjectorLab)** (or run `python3 -B tools/astra_server.py --mode projlab`).
3. Note the **12-character TLS SPKI Pin** (`XXXX-XXXX-XXXX`) and **6-digit Pairing Code**.
4. On the projector, open **Astra Media** → switch mode to **Direct TLS** → enter the 12-hex pin and 6-digit code. You can disable Android wireless debugging completely while watching!

### Option C — Isolated Laptop Window Cast (M5) & HDMI Fallback
- For any content best played in your laptop browser or desktop player, **HDMI** remains one click away in `Astra Home` and `Astra Remote`.
- **Wireless Browser / Window Casting (`tools/cast.py` + `CastActivity`):**
  1. Start a session in **Astra Media Companion** (or **Astra Web Control** on your phone over Tailscale) and click **Cast Laptop Window** to choose any visible X11 browser/player window.
  2. The laptop captures that window + PipeWire desktop audio monitor, encodes 720p H.264/AAC using hardware GPU VAAPI (`h264_vaapi`, with automatic `libx264` fallback), and broadcasts `cast_active` over the pinned-TLS session.
  3. On the projector, open **Astra Media** and select **`▶ Live Cast`** (works even with 0 local library files!). `CastRelay` enforces strict `.m3u8` playlist sanitization and pinned-TLS upstream fetches while routing remote keys (`OK` Play/Pause, `Left/Right` Seek, `Up/Down` Volume) strictly to the selected laptop window.


### Option D — Phone Remote over Tailscale (No Android App Required)
1. Start the touch-friendly mobile PWA remote bound strictly to your laptop's `tailscale0` interface (blocked from `projlab0` and invisible to LAN guests):
   ```sh
   python3 -B tools/web_dashboard.py --tailscale
   ```
2. Open the printed tokenized URL on your phone over Tailscale and tap **Add to Home Screen** for a full-screen dark remote with D-pad, Volume/Mute, Play/Pause, library management, and 1-click **Pair Projector Now**.

## Effortless Pinned TLS & Couch Features
- **Build-time TLS Pin Baking:** Running `./tools/build.sh media` on your laptop automatically bakes your local `private/tls/astra_media.crt` 64-char SPKI SHA-256 pin into a transient build-only `BuildPin.java` (never committed to Git). In **Direct TLS** mode you only enter the 6-digit pairing code—zero 12-char pin typing (a **Custom Pin** toggle stays available if you switch laptops). Generic/public builds pass `ASTRA_NO_BAKED_PIN=1`.
- **On-Screen Couch Search:** Choose **Search** from the `Astra Media` top bar (or press `/` / Search key) to filter titles, series, and years live with the D-pad keyboard.
- **Next Episode:** When a TV show episode finishes, `Astra Media` highlights **Next Episode** right beside **Replay** and **Back to Library** for seamless season playback.

## Building & Testing

```sh
# Build & verify all APKs (signatures + exact permission assertions)
./tools/build.sh settings
./tools/build.sh screen
./tools/build.sh media

# Run all offline test suites (no projector or personal media required)
python3 -B tools/test_guard.py -v
python3 -B tools/test_media.py -v
QT_QPA_PLATFORM=offscreen /usr/bin/python3 -B tools/test_remote.py -v
python3 -B tools/test_tls_session.py -v
python3 -B tools/test_library.py -v
python3 -B tools/test_astra_server.py -v
python3 -B tools/test_cast.py -v
QT_QPA_PLATFORM=offscreen /usr/bin/python3 -B tools/test_companion.py -v
```

## Live Projector Traffic Monitor (`tools/netwatch.py`)

Want to see whenever the isolated projector tries to reach an external IP, DNS server, or unauthorized laptop port while `nftables` drops it?

```bash
# Instant nftables drop-counter snapshot
sudo python3 -B tools/netwatch.py

# Live snitch feed (hiding routine local SSDP/mDNS multicast chatter)
sudo python3 -B tools/netwatch.py --live --hide-multicast
```

Pin-baked local builds of `AstraMedia.apk` default straight to **Direct TLS (`10.77.42.1:18443`)**, so everyday movie playback and Live Cast need **zero ADB / Wireless Debugging** once installed. You can also save an 8–63 character local hotspot passphrase in `private/hotspot.psk` (`chmod 600`, gitignored) so `tools/hotspot.sh` reuses it and the projector auto-connects on boot without re-typing.
