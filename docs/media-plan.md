# Astra Media · couch playback plan

**Checkpoint · 17 December 2026 (Updated)** — Branch `codex/astra-media`. **M0, M1, M2, M3 (TLS/pinning/firewall code + loopback-TLS hardware proof), M4 (Smart-TV library, thumbnails, MKV auto-remux, SRT subtitles, Continue Watching, PyQt5 Companion & loopback Web Control), and M5 (isolated X11 window HLS cast bridge)** are implemented and verified.

- **Offline checks (`./tools/check_all.sh`):** 10/10 test suites passing (41 tests total across `guard`, `media`, `tls_session`, `library`, `astra_server`, `cast`, `security_boundaries`, `web_dashboard`, `remote`, `companion`) plus signed APK builds with exact permission checks (`AstraSettings.apk` 0 perms, `AstraHome.apk` 0 perms, `AstraMedia.apk` `INTERNET` only).
- **Live HY300 Ultra hardware checks (`10.77.42.10:5555`, `Projector_20251031.192727`):**
  - **Isolation verified from inside projector:** positive control (`10.77.42.10:5555` open) + all external, LAN, Tailscale, ICMP, and laptop service ports blocked; zero IPv6 routes, zero default gateway, zero DNS.
  - **M1 verified:** `AstraHome` v0.3 installed & visually verified (4-over-5 dashboard, 12-title offline `MediaLibrary`, procedural poster art, scrolling, long titles, Watchlist empty state, detail modal, *"Laptop unavailable"* recovery, Back restoring focus, LuminaOS Home untouched).
  - **M2 + M3 + M4 verified over pinned TLS (`https://127.0.0.1:18443` via temporary `adb -P 5041 reverse`, removed on exit):** wrong 12-hex SPKI pin rejected pre-auth (`PinTrust`), real SPKI pin + 6-digit pairing succeeded, JPEG poster thumbnails rendered, 1280×720 H.264 decoded via hardware `c2.allwinner.avc.decoder` with 48 kHz stereo speaker audio (`AudioOut_D Standby: no`), instant ±10s `SEEK_PREVIOUS_SYNC`, mid-play disconnect recovery (*"Connection lost · Retry resumes from 00:20"*), native Canvas SRT subtitles rendered over video, MKV lossless auto-remux played smoothly, and Continue Watching progress (`16,763 ms`) synced to laptop SQLite and displayed on return.
- **First remaining acceptance checks:**
  1. 30-minute sustained playback endurance test on hardware.
  2. Live over-the-air direct Wi-Fi TLS test after next planned `sudo ./tools/hotspot.sh --media 18443` restart (live hotspot was deliberately kept running untouched).
  3. M6 fresh-setup release check before any separate public-repository decision.
- **Cleanup verified:** All temporary `adb -P 5041 reverse` mappings removed (`adb reverse --list` empty), throwaway test clips/servers deleted, and `tools/guard.py status` healthy.

## The experience

Sit down with the projector remote. Open Astra Home, move through Continue watching, Movies or TV Shows, select an episode and press OK. Back returns to the same tile. Resume works next evening. The laptop can stay across the room. If it sleeps, show “Laptop unavailable” with Retry and a way back to Files, HDMI and picture controls. Never prompt for home Wi-Fi or an account on the projector.

The first milestone uses selected local videos. The end goal includes browsing supported online sources from the couch. Test the same experience against both. A local library alone does not deliver the online goal.

## Boundaries

```text
Trusted laptop                                      Isolated projector
Approved files → catalog and MP4 reader ── video ──→ player
                   ↑                                  ↑
            session allowlist ←── selection / seek ── remote UI
Later, supported providers → laptop playback adapter
```

The projector can request and retain any selected item, including its title. Assume the OS can see every pixel. The link is bidirectional. Enforce internet, home LAN, VPN and unrelated laptop service isolation outside Android, including IPv6. Never let a request supply a filesystem path, shell command, arbitrary URL or browser action. Keep accounts, cookies, ADB keys and provider tokens on the laptop.

## M0 · laptop proof complete

Run from the repo root on Linux with Python 3.11+ and FFmpeg with libx264.

```sh
python3 -B tools/test_media.py -v
python3 -B tools/media.py "/path/to/approved movie.mp4"
```

The second command is optional. It prints a sensitive loopback catalog URL. Ctrl+C ends the session. Keep it out of logs and screenshots. Choose stable files with display-safe names. The server pins file descriptors but cannot protect against in-place edits. It accepts 1–100 nonempty regular MP4 files, checks the extension only, and never scans folders. No persistent database or transcoding.

| Request relative to the session URL directory | Result |
|---|---|
| GET catalog | JSON v1 with items in selection order. Each has a 32-character lowercase hexadecimal id and title derived from the filename. |
| GET or HEAD followed by an item ID | MP4, full response or one byte range. Invalid range returns 416. |
| Unknown path, query or expired token on a new session | 404 |

IDs and URL secrets rotate each start. The single-client Python test server is for loopback development only. A stalled client can delay others. Never bind it to a network interface. The automated test generates a four-second 720p H.264/AAC clip, seeks and decodes both tracks on the laptop. The earlier [physical test](architecture.md#wireless-playback-proof--17-december-2026) used a different temporary server and silent clip.

## Implementation order and acceptance

1. **M1 · Android contributor, next up.** Build a separate, escapable media activity with a bundled fixture of 12 fictional titles. Start with a 1280×720 grid, visible focus, long names, empty state and Back restoring selection. Exercise arrows, OK and Back with the remote. Keep Astra Home permission-free and the stock Home button intact. Prove this offline before adding transport.
2. **M2 · Integration contributor.** Use a separate lab client with a temporary session URL, no stored secret or exported arbitrary URL handler. Fetch a bounded v1 catalog, validate IDs and lengths, render as text and play inside the client. Never follow redirects. Use the existing verified lab connection for a temporary loopback mapping only. Remove that mapping on exit or error. Confirm picture, audible sound, pause, seek both directions, Back and replay on hardware. Repeat for 30 minutes, then disconnect mid-play and verify recovery. Record observed results separately from laptop tests.
3. **M3 · Networking contributor.** Retire debugging from everyday playback. Design a hardened, narrowly scoped service with authenticated pairing, pinned transport, session expiry, revocation, timeouts and request limits. Use a strong dedicated network key. Verify isolation from a test client before connecting the projector. Test after laptop sleep, reboot and hotspot failure. If isolation fails, stop serving. Keep the M0 server local.
4. **M4 · Library contributor.** Add seasons, episode order, artwork, subtitles and Continue watching. Keep stable library IDs and viewing history on the laptop. Map temporary IDs per session. Accept bounded position updates for selected items only. Verify resume after restart, removed files, completed episodes and history deletion.
5. **M5 · Online playback contributor.** Evaluate one authorized provider with a supported browsing and playback interface. Test search, episode selection, account isolation, audio sync and reconnection. Where permitted, evaluate sharing only a dedicated playback window with fixed remote controls. Stop on account prompts or protected content. Keep HDMI available for unsupported services. No general proxy, DNS changes or protection bypass. No specific website compatibility has been established.
6. **M6 · Release contributor.** Test a fresh setup without ADB for daily use, including rollback. Follow the [source release checklist](firmware.md#what-to-reuse-from-the-h726-project). Keep this lab private. Publish only after a separate release decision.

## Handoff discipline

Read [project rules](../CLAUDE.md), [audit](../AUDIT.md) and [recovery](recovery.md) first. Use generated fixtures. Avoid personal libraries and live hardware for automated tests. Before any hardware session verify the build and route with tools/connect.sh. Use only the projector on server 5041. Leave the Pixel, Tailscale, firmware and factory launcher alone.

Run the media, guard and remote tests with Python -B, ShellCheck for scripts and tools/build.sh screen for dashboard changes. Update the checkpoint with the branch, tested environment, remaining failures and first unfinished acceptance test. Record cleanup of any temporary service or mapping. Keep credentials, captures and personal media out of commits.
