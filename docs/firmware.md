# Can we replace the whole operating system?

**Yes in principle. We have not established a trustworthy image for this board.** The practical path is to keep the projector offline, own the user interface and move networked playback to a trusted device. A full replacement remains a separate hardware engineering project.

## What to reuse from the H726 project

Keep Astra Home independent. The [upstream project at 15ee12d](https://github.com/hoangphi01/hy300ultra-h726-allinone/tree/15ee12df7664760ea6f0ac19dd16e1b517be3225) is useful for comparing hardware, calibration behavior and [security findings](../AUDIT.md). Its [Hub](https://github.com/hoangphi01/hy300ultra-h726-allinone/blob/15ee12df7664760ea6f0ac19dd16e1b517be3225/hub-app/app/src/main/java/com/hy300/hub/MainActivity.java) targets `com.htc.magcubicos` for settings and can fall back to root. Astra Home uses `com.htc.luminaos` on our build. A portable version should check which controls are available, hide unavailable shortcuts and retain the factory settings fallback. Keep the core app usable without root or internet access. Test projector controls and rollback on each supported build.

The [license](https://github.com/hoangphi01/hy300ultra-h726-allinone/blob/15ee12df7664760ea6f0ac19dd16e1b517be3225/LICENSE) permits reuse of the author's original work under MIT. For any imported code, record the source revision and file, preserve the copyright and permission notice, and check upstream code and artwork separately. Exclude vendor binaries. This comparison imports no code.

For a public release, prepare a new source-only repository with a license, contributor credits, sample configuration, and an explicit list of tested builds. Check author metadata, assets and the complete release history for private data and secrets before publishing. Keep raw evidence and machine-specific maintenance tools in this private lab. Document what each feature can protect and which parts of the underlying firmware remain untrusted.

## Four things people call a replacement

| Approach | What actually changes | Decision |
|---|---|---|
| Astra Home | The screen used to select inputs, apps and picture tests | Built and installed. Original hardware controls retained. |
| Rooted vendor image | Adds administrator tools to a modified copy of the existing system | Avoid. The original trust problems can remain. |
| Generic System Image (GSI) | Replaces Android's system layer while reusing board-specific code | Research candidate. Cannot establish the integrity of vendor software or the boot chain. |
| Board-specific OS | Replaces the bootable software stack with reviewed components, drivers, private release keys and security updates | Long-term target. Requires hardware support, build resources and independent recovery. |

Root is an administrator identity. Our paired session has ordinary Android shell privileges. A separate service already runs as root. Obtaining more permissions would not prove which code boots or whether a future update can be trusted. Android's [Verified Boot](https://source.android.com/docs/security/features/verifiedboot) covers the chain from boot to system partitions. [SELinux](https://source.android.com/docs/security/features/selinux) can constrain even root processes when enforcing. Both matter here.

## Evidence for this unit

| Check | Observation | Why it matters |
|---|---|---|
| Identity | Device tree Allwinner H726, sun50iw15p1. Build product h726-p2, flavor h726_p2-user. The separate product board property says exdroid. | Matching a retail name or chip is insufficient. |
| Software | Android 14, SDK 34, H726-android14-v1.0, Projector_20251031.192727. Kernel reports 5.15.167-g7c7fd969f4e0-dirty. | Preserve exact versions when comparing recovery material. |
| Architecture | ARM 32-bit application interfaces armeabi-v7a and armeabi, zygote32. No 64-bit application interface reported. | An ARM64-only download is not a verified fit. |
| Layout | Treble enabled, VNDK 34, dynamic partitions, virtual A/B, current slot A. | These features alone do not establish a working fallback slot or support for a generic image. |
| Trust | Verified boot orange, flash.locked 0, vbmeta device state locked. | Conflicting evidence. Do not assume the bootloader can safely be changed. |
| Projection | 1280×720 Android display. Vendor settings handle keystone. Separate services provide focus, HDMI and remote functions. | Booting to Android is only one acceptance test. |

## What others have done

- The [HY300 Ultra H726 project](https://github.com/hoangphi01/hy300ultra-h726-allinone) reports a working modified vendor image and work on projection controls. Its reference build is **Projector_20250806.111734**, earlier than ours. Its h726-p2 name is a promising clue, not a confirmation of the physical board, display or firmware. No downloaded image was installed or trusted.
- [Magcubic describes USB updates for an H726 Ultra](https://www.magcubic-support.com/newsinfo/3145156.html). An update option for a working projector does not demonstrate recovery after an unbootable image. [This HY300 Pro report](https://github.com/localhost-sec/Magcubic-HY300-Pro-Allwinner-H726) also describes success with a manufacturer image on another model.
- A [related HY350 Max effort](https://github.com/maximilian-sh/hy350max-badbox-removal) documents modifications on different hardware. The package assumptions differ from our [Play Store signature results](../AUDIT.md). Do not copy a deletion list from another unit.
- [Android's GSI documentation](https://source.android.com/docs/core/tests/vts/gsi) lists a 32-bit ARM target for compatibility testing. No evidence found that this exact build and panel run it with working thermal control, HDMI, audio and optics.

## Work plan and stop conditions

1. **Preserve a usable fallback.** Record the exact board revision and optical assembly from existing labels or manufacturer confirmation. Obtain matching stock recovery material with provenance, hashes, instructions that work without Android running, and an independent recovery test on equivalent hardware. Do not assume a USB-A socket supports connecting two powered hosts.
2. **Map the hardware dependencies.** Identify maintainable sources or documented interfaces for boot, kernel, panel timing, lamp and fan safety, temperature sensors, video decode, HDMI input, speakers, infrared, Bluetooth, focus, calibration and keystone. Establish which components would remain closed. Avoid running unverified vendor tools on the laptop.
3. **Build off-device first.** Start with the [Android Open Source Project](https://source.android.com/docs/setup/start/requirements). Google's current full-build guidance calls for at least 400 GB free storage and 64 GB RAM. This laptop showed roughly 21 GiB free and 7.1 GiB RAM. A full local build is impractical here. No paid resources have been provisioned. Test app behavior and software boundaries before ordering anything.
4. **Define a release gate.** Require reproducible inputs, privately controlled release signing, enforced SELinux, verified boot appropriate to the hardware, no unsolicited networking, a patch plan, and an independent recovery path. Test thermal behavior and all projector controls on a spare unit before changing this one.
5. **Keep the network boundary.** Until those checks pass, keep accounts, browsing and streaming on the laptop. A future phone controller should pair to the laptop with a short list of media actions. Never expose a general-purpose debugging service to the phone, home network or internet.

No complete backup of boot partitions or trusted recovery image exists in this project. No root service was invoked. Do not flash an experimental image onto the working projector.
