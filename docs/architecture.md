# How the projector stays offline

For movies, play the video on the laptop and choose **HDMI** on the projector. The laptop handles streaming and personal accounts. The projector can keep Wi-Fi and debugging switched off. Its physical remote still works.

![The laptop sends video and audio via HDMI. During maintenance it initiates a separate paired connection over the isolated ProjectorLab hotspot.](diagrams/connections.png)

[Edit the connection diagram in draw.io](diagrams/connections.drawio)

## Wireless playback proof · 17 December 2026

The HDMI diagram describes the fallback. A separate live test reached the wall **without HDMI or projector internet access**. The laptop generated an 18-second silent H.264 MP4 at 1280×720, 24 fps, about 1.31 Mb/s. A temporary server bound only to laptop loopback served that single in-memory clip with HTTP byte ranges over the existing paired ADB connection. The stock TvdVideo player requested the clip and a later byte range. A camera check showed the projected test card and frame counter. The test ended early, the server stopped, the temporary mapping was removed, and Astra Home returned. No camera images were kept.

This proves the playback path. It does not measure sustained throughput or verify sound, subtitles, seeking, DRM or episode-length stability. The maintenance tunnel requires debugging. Do not expose a general-purpose proxy or file browser to the projector.

The proposed next version is a remote-navigable library in Astra Home. A laptop process would offer a catalog of approved media IDs and handle conversion, resume position and playback. Keep the service isolated, accept only known media IDs, bound all requests, store no personal credentials on the projector and retire the debugging dependency for routine viewing. Even a restricted local request can reveal what was selected. A physically one-way link is not implied.

## What changes during lab work

| Part | Responsibility | Boundary |
|---|---|---|
| Laptop | Runs the media player and a separate local Android Debug Bridge (ADB) server on port 5041. | The server uses the paired laptop key. Commands target only the projector. The usual server on 5037 can keep handling other devices. |
| ProjectorLab | Offers a single address on a separate Wi-Fi interface. | The [hotspot script](../tools/hotspot.sh) omits gateway and DNS options. Its firewall drops forwarded traffic in both directions and restricts incoming traffic to DHCP and replies to the laptop. |
| HY300 Ultra | Accepts paired debugging for maintenance. The observed connection port was 5555. | The projector reported only the lab subnet in its IPv4 routes. This observation and the firewall configuration do not establish what the firmware did on previous networks. |
| Astra Home | Provides a permission-free interface for local shortcuts and calibration patterns. | **Home** still opens LuminaOS. The vendor software supplies the actual projector settings, keystone controls and input services. |
| Astra Settings | Opens Android's existing settings screens. | Keep this helper installed. It preserves an easy way to reach Wireless debugging if pairing expires. |

The [installed laptop remote](remote.md) maps buttons to a fixed set of actions over the existing connection. A future phone remote could control playback on the laptop. Keep ADB keys and arbitrary shell access off the phone, and never forward the debugging port to the home network.

## Recover a lost connection

![Try the saved pairing first. If unreachable, check wireless debugging and the connection port. Pair again only when trust is missing. Stop on a build mismatch.](diagrams/reconnect.png)

[Edit the recovery diagram in draw.io](diagrams/reconnect.drawio)

1. Confirm the projector is on **ProjectorLab**. Run `./tools/connect.sh` in the repository on the original laptop account. Success after disconnecting was tested. Reboot persistence remains unverified.
2. If unreachable, open **Astra Settings → Developer options → Wireless debugging**. If Android closed this screen on first use, reopen it. Select the row to see the current connection port and paired computers. Use `./tools/connect.sh PORT` with that connection port.
3. If the laptop is missing or its key changed, use [the pairing procedure](../README.md#first-connection--17-december-2026). The short-lived pairing dialog supplies a separate port. Keep the code out of shell history, screenshots and notes.
4. If the reported firmware differs, stop and identify the unit before applying any changes. A matching build only helps prevent targeting the wrong projector.
5. After maintenance, turn off wireless and vendor debugging without revoking the laptop key, disconnect the projector and stop the hotspot with Ctrl+C. A factory reset can erase both the helper and pairing.

If the helper is gone, turn off **USB debugging** to make the USB storage port available again. Use File Manager to reinstall the helper. **Local Upgrade** is a firmware operation and is unrelated to installing an app.

## Recovery limits

The [package guard](../tools/guard.py) disabled the vendor store, the Hotack advertising SDK and the event reporting package for Android user 0. Run `python3 tools/guard.py status` to check their state. The [app review](app-review.md) explains the evidence. The original state and calibration record belong to this projector and stay in the local `private/` directory.

Restoring those apps changes package settings only. A calibration snapshot cannot reconstruct an erased operating system or recover a device that no longer boots. See [the firmware audit](../AUDIT.md) before considering any system image.
