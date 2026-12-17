# What the projector apps can do

HY300 Ultra · Android 14 · `Projector_20251031.192727` · 17 December 2026

**Keep this unit off the internet.** The projector has code to report which apps ran and for how long, an updater that processes silent installation decisions, and a screensaver component that initializes an advertising SDK. The local evidence does not establish that any data reached a server, that a silent install succeeded, or that this projector joined a botnet.

## What ran during the inspection

Three saved process lists at 21:41, 21:44 and 21:56 AEST all showed StoreOS and the Hotack screensaver SDK running under the Android system identity. EventUploadService was absent from those lists. Its package record showed `stopped=true` while its enabled setting remained at the default. Keep that distinction in mind when interpreting the reporting code below.

| Package | Version name | Version code | SHA-256 prefix |
|---|---|---:|---|
| `com.htc.storeos` | 2509261139 | 33 | `c3da2a4f65dd2257` |
| `com.hotack.screensaversdk` | 2607311543 | 5 | `94985ebe8e3c953b` |
| `com.htc.eventuploadservice` | 2412161601 | 1 | `27dd85d4c8235993` |

## StoreOS can submit an installation

The vendor store is separate from Google Play. Its update checker reads both silent-install and silent-uninstall flags. The download service reads the saved silent-install decision. This APK also contains code that creates and commits an Android package installation session.

| Bytecode location | Evidence |
|---|---|
| `CheckUpdateService.d` and `.c` | Read flags from `AppsData` and copy the install flag into `DownInfo`. |
| `DownloadService.b` | Reads `DownInfo.isSilentInstall()`. |
| `n3.d.run` | Calls `PackageInstaller.createSession` and `Session.commit`. |
| `l3.a.a` and `.d` | Reference HTTP endpoints on `store-api.aodintech.com` for checking updates and reporting installations. |

The manifest permits cleartext traffic and requests package deletion and permission to request installs. The shared system identity also has an install grant. A committed session asks Android to install a package. This review did not establish the conditions for approval, the integrity checks on downloads, or any successful unattended installation.

## The screensaver starts advertising code

The manifest names `MyApplication` as the application class. Its `attachBaseContext` initializes and starts the Zeasn plugin framework. Its `onCreate` includes a call to `WhaleAdSDK.init`. The boot receiver contains service-start calls, and `ExpandSdkService.onCreate` includes foreground-service setup. This is stronger evidence of ad integration than a domain name in an unused library.

The package itself requests access to advertising identifiers, phone state, the local MAC address, overlays and package installation and deletion. These declarations do not show which identifiers the library obtained. The service name alone does not identify the separate package `com.htc.expandsdk`. No ad delivery or installation by the SDK was observed here.

## EventUploadService can associate viewing habits with device identifiers

The reporting code tracks **application usage**. It does not establish which movies, files or webpages someone opened.

1. `EventService$1.onReceive` handles `com.intent.AppAliveTime`, reads a package name, two timestamps and duration, builds an `AppEventBean` and calls `recordEvent`.
2. `EventManager.buildBodyMap` fills model, version and distribution channel fields. It uses the result of `getWan0Mac()` for the device ID and reads `ro.serialno` for the serial field. Actual values may be missing or placeholders.
3. `EventManager$3.run` adds a list of events to the report and serializes it with Gson. The request code uses OkHttp to enqueue an HTTP POST to `event-api.aodintech.com/report`. The manifest explicitly allows cleartext traffic.

The event app's own manifest requests network access, external storage access and boot notifications. It does **not** request fine location. The shared identity's permission listing cannot establish that this app read location.

## Scope and decisions

All three manifests specify `android.uid.system`. Android reports the corresponding identity as UID 1000. A grant listed for that identity may come from another package. Network counters for the shared identity cannot reliably attribute a request to one app either. See the [device audit](../AUDIT.md) for the test certificate and operating-system findings.

Reviewers used local APK hashes, decoded manifests, package records, process lists and selected Dalvik instructions from Android SDK `dexdump`. No extracted code was executed or uploaded. No historical traffic capture was available. The device supplied the operating-system records, so a compromised system could omit evidence.

Prioritize reversible package-level controls for the vendor store, advertising SDK and reporting service. Avoid blanket changes to UID 1000, which also runs projector controls. Recheck package status, home navigation, focus, audio, HDMI and the physical remote after changes and again after the next normal restart. An app staying disabled reduces that app's exposure. It cannot repair firmware signing or restore Android security enforcement.
