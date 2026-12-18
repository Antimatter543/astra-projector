# What changed and how to undo it

17 December 2026 · HY300 Ultra · Projector_20251031.192727

## Before changing software

The original launcher was LuminaOS. Android used its CorrectionActivity for manual keystone. The selected screensaver was com.htc.screensaver, a different package from the advertising SDK. Two USB casting packages were disabled before this work and were left alone.

The local `private/guard-original/` directory contains the initial disabled list, board properties, geometry including all eight corner coordinates, tilt sensor data, audio, display, screensaver and service records. These are reference values for this physical unit. They are not a full disk backup or a way to revive a projector that won't boot. Don't import another unit's geometry or write raw sensor files.

## Reversible package changes

The guard checked the lab route, firmware, board, Android user, package hashes, default state, home activity and control services. It recorded the baseline before the first change. It disabled only the following packages for user 0. No app data was cleared or system partition modified.

| Package | Reason | Possible visible effect |
|---|---|---|
| com.htc.eventuploadservice | Reports app usage with device identifiers | Vendor usage reporting unavailable |
| com.hotack.screensaversdk | Starts an advertising SDK | Some screensaver content may disappear |
| com.htc.storeos | Background downloads and silent-install logic | Store tiles or vendor recommendations may no longer open |

From the original laptop checkout, run `python3 tools/guard.py status` for a read-only check. If a regression warrants undoing the changes, stay offline and run `python3 tools/guard.py restore`. This restores Android's original package enablement defaults after checking the saved device identity and APK hashes. It can re-enable telemetry, vendor downloads and ads. It leaves other apps and calibration alone. Run status again. The first snapshot is deliberately protected against a second apply.

If the custom screen misbehaves, press Home. If needed, remove **Astra Home** through Android's Apps settings. Its optional Home alias is disabled in the installed build. Leave **Astra Settings** installed for pairing recovery. Neither app requested any Android permissions. The laptop's Downloads folder contains the original APKs. Their hashes matched the installed files after deployment.

## What was tested

- After each change the stock home resolver, HDMI input, manual focus, autofocus, and Bluetooth remote services were present. Android reported all three reviewed packages disabled. No corresponding processes remained in the post-change check. The geometry and music volume matched the baseline.
- Opened the stock home and vendor controls and returned. Used directional key events to test the HDMI selector, file browser, media grid, three patterns, projector settings, sound, Bluetooth and the helper. Checked the projected UI with a temporary camera frame, then removed it. Repository screenshots are digital renders from the device or laptop, never room photos.
- Tested the laptop remote against the projector and checked the foreground app after Projector, Back, Home and Astra Home. Disconnecting and reconnecting ADB reused the paired key.
- Did not reboot, flash firmware, change the default launcher, exercise root, test optical focus movement, confirm video/audio from a physical HDMI source or verify infrared button behavior. A process staying up does not establish everything works.

## After the next ordinary power cycle

Keep home Wi-Fi disconnected. Confirm source, alignment, focus, sound and remote buttons. Use the [reconnection diagram](architecture.md) and run status and inventory again. Watch for re-enabled packages, a changed build or new packages. Treat missing apps as a reason to recheck the firmware, not a reason to run a batch cleanup. A factory reset could erase pairing and restore unwanted software.

## Additional reversible disables · 18 December 2026

Cross-checked against upstream H726 / HY350 BadBox teardowns and verified on this unit before disabling for user 0 (pre-change `dumpsys package` snapshots saved locally in `private/guard-extra-20261218/`):

| Package | SHA-256 prefix | Reason |
|---|---|---|
| `com.htc.htcotaupdate` | `84ff4e3552d09f93` | Unencrypted HTTP OTA updater capable of reinstalling removed vendor packages |
| `com.softwinner.update` | `7c6dd33ee6db635a` | Vendor OTA updater |
| `android.rockchip.update.service` | `e994015011f09622` | Vendor OTA updater service |
| `com.android.toofifi` | `3a49c8d99b2b53fc` | `HanYingH713TVApp_HY` adware package (sibling `com.toofifi.lineserver` was already disabled) |
| `com.mphotool.dlna` | `07ad84cec6d446d4` | Unused third-party DLNA receiver (~68 MB RSS + constant SSDP multicast chatter) |
| `com.mphotool.airplay` | `dee327ff4c2c65bd` | Unused third-party AirPlay receiver (~56 MB RSS + mDNS beacons) |

All hardware controls (LuminaOS Home, `AstraSettings`, HDMI `com.softwinner.vis`, autofocus/keystone `com.hysd.vafocus`, manual focus `com.htc.closedialog`, and Bluetooth remote) passed `tools/guard.py status` immediately afterwards. Undo any package via `adb -P 5041 -s 10.77.42.10:5555 shell pm enable <package>`.
