# HY300 Ultra · 17 December 2026

**Decision: keep the stock system isolated.** No proof of a botnet infection or successful data theft. The firmware has enough independent trust problems to rule out using personal accounts or unrestricted networking.

The baseline below was recorded before mitigation. The [change record](docs/recovery.md) covers the three packages disabled later. The [bytecode review](docs/app-review.md) documents the reporting fields, ad SDK initialization and installation paths. Two separate Play Store signature checks are recorded below.

## Observed on this unit

- Android SDK 34, build Projector_20251031.192727, reported security patch 2024-06-05. The device tree identifies Allwinner H726 / sun50iw15p1. The session is uid 2000 (shell). The projector initially rejected an unpaired TLS client. Pairing worked through Android's own settings.
- SELinux reported Permissive. This disables enforcement of that security layer. Boot properties conflict. Verified boot is orange and flash.locked is 0, but vbmeta.device_state is locked. Actual bootloader state remains unresolved.
- A root process named qw was running under init. The corresponding executable contains Superuser daemon and su usage strings. A Superuser daemon socket exists. The binary was never invoked and access control was not tested. This warrants isolation without assuming remote exploitation.
- StoreOS, EventUploadService, the Hotack screensaver SDK and HTC OTA updater all have UID 1000. Their APK signatures verified against the same certificate. Its SHA-256 matches the [public Android platform test certificate](https://android.googlesource.com/platform/build/+/refs/heads/main/target/product/security/platform.x509.pem). The build's release-keys label does not resolve that risk. See [Android signing guidance](https://source.android.com/docs/core/ota/sign_builds).
- EventUploadService handles package names, timing and duration in AppAliveTime events. The code invokes uploadAllEvent and contains a cleartext HTTP reporting URL on event-api.aodintech.com. Shared UID permissions are collective. No precise location collection or successful transmission was established.
- StoreOS was active, has package install and delete grants via the shared UID and includes silent-install fields and HTTP store API strings. The screensaver process was running and its APK references Zeasn ads and analytics. OTA code contains HTTP URLs. Strings alone do not establish runtime behavior or lack of update verification.
- 134 installed packages including the settings helper, 131 classified as system. No package named com.hotack.silentsdk or com.htc.expandsdk appeared, including uninstalled records. Selected Vo1d paths and process names were absent. No device owner, enabled accessibility service or notification listener was reported in this snapshot. These are limited negative checks. A compromised OS could misreport state.
- The observed IPv4 route covered the lab subnet only. Established sockets showed local loopback, DHCP and the laptop ADB connection. No packet capture or historical traffic evidence. Online behavior remains unknown.

## Evidence hashes (SHA-256)

All eight sampled APKs verified with the same public test certificate. The additional four were LuminaOS, Notification, HYK Test and Softwinner Update. This identifies the signing key, not whether the authors intended harm. The projector reconnected after an explicit ADB disconnect without another code. A power cycle has not been tested.

| Artifact | Digest |
|---|---|
| Platform certificate | c8a2e9bccf597c2fb6dc66bee293fc13f2fc47ec77bc6b2b0d52c11f51192ab8 |
| qw | e9a7374865f1828cd4ea59563b40e5e63546ff022472340301652eb0740b4ed9 |
| EventUploadService | 27dd85d4c823599347a0f97c8060a14fcae14b7c45e80f8b040c2a768255332e |
| StoreOS | c3da2a4f65dd2257a7175081e19c0defb3574c4cae5cc1cc000f57e8af5381fe |

The two APK hashes matched on-device copies. This was a targeted review of package metadata, processes, properties, routes, sockets, static strings and selected Android bytecode. It was not a complete firmware audit. [Other projector research](https://github.com/Kavan00/Android-Projector-C2-Malware) informed the checks. Findings on other models are not proof about this one.

### Follow-up on the Play Store

The [HY350 Max report](https://github.com/maximilian-sh/hy350max-badbox-removal) flags the name Tubesky. This unit also has that directory, but the evidence here points in a different direction. I copied the factory Tubesky APK and the active com.android.vending base APK separately and matched each local SHA-256 against the projector. Android SDK apksigner verified both. Both signer fingerprints were `f0fd6c5b410f25cb25c3b53346c8972fae30f8ee7411df910480ad6b2d60db83`, matching the [Google Play Store Android TV certificate reported by APKMirror](https://www.apkmirror.com/apk/google-inc/google-play-store-android-tv/google-play-store-android-tv-51-6-22-release/). No change to Google Play was warranted from that filename. This check excluded the split APKs and does not establish OS integrity.

## Follow-up on the H726 community report

On 17 December 2026 we checked the [other H726 project's finding](https://github.com/hoangphi01/hy300ultra-h726-allinone/tree/15ee12df7664760ea6f0ac19dd16e1b517be3225) against this unit. On our October build, `/system/xbin/hotacksu` exists, is 5,788 bytes long and has SHA-256 `eaa3af208ee0ec0a4d84bd13943cf15fb0f1f271936c6d18a54f2667eabba589`. The file is owned by `root:shell` with mode `-rwsr-sr-x` and label `u:object_r:system_file:s0`. Those bits request elevated privileges on execution. We did not run it or test which callers could use it.

No process named `hotacksu` appeared in that snapshot. The separate `qw` process was still running as root and SELinux remained permissive. StoreOS, EventUploadService and the Hotack screensaver SDK were still disabled for user 0. Keep network isolation in place. The evidence does not establish a particular malware family or any past data transfer.

## Recommended sequence

1. Use HDMI for video. Keep home credentials off the projector. Disable debugging outside lab sessions. Review any developer switches changed during setup before normal use.
2. For phone control, start with a paired media remote on the trusted laptop. It controls playback over HDMI. Use the physical remote or infrared for projector power. Keep arbitrary shell commands and ADB off the phone and home LAN.
3. Before disabling anything, record calibration and test input, focus, audio, keystone and screen controls. Review individual packages and rollback on a case-by-case basis. Avoid blanket debloat lists. A custom launcher cannot fix platform signing or SELinux.
4. Consider replacement firmware only with exact board and panel identification, verified recovery, trusted sources, private release signing, enforcing SELinux and a maintenance path. No compatible trusted image has been verified. Retain isolation even after cosmetic changes.
