# Koni Connect

A free and open-source Android companion app for Nikon DSLRs. Browse the memory card, download
photos and videos to your phone, and shoot remotely with live view — over the camera's built-in
Wi-Fi or a USB OTG cable.

No ads, no tracking, no accounts, no Google services. The app talks only to your camera.

> Not affiliated with or endorsed by Nikon Corporation.

## Features

**Connecting**
- Wi-Fi (PTP/IP) to the camera's own access point, or USB OTG cable
- Finds nearby cameras and joins their network from the app, or use one you joined in Android settings
- Remembers your camera and reconnects automatically when it wakes up
- Stays connected in the background, or disconnects after a set time when the app is not in use

**Browsing**
- Gallery of the whole memory card with thumbnails, grouped by day
- Filter by JPEG, RAW or video; RAW+JPEG pairs shown as one item
- Full-screen preview with zoom and EXIF details
- Gallery stays on screen when the connection drops; card listing is cached between sessions
- Camera battery level and free card space

**Downloading**
- Save JPEG, NEF (RAW) and video files to the phone's gallery (`Pictures/` and `Movies/`)
- Persistent, resumable download queue with automatic retries
- "Download new" fetches only what isn't on the phone yet; previously saved files are detected
- Optional auto-download on connect, with a file-type filter and a "taken on or after" date
- Background sync: with auto-download on, new photos keep downloading while the phone is locked or put away, and an ongoing notification shows the sync status
- Downloads pictures marked on the camera with *Select to send to smart device*, then clears the marks
- Optional delete-from-camera after a successful download
- Share or open downloaded files directly

**Remote shooting**
- Remote shutter release and autofocus
- Live view with touch-to-focus
- Change exposure settings the camera reports as adjustable (exposure mode, aperture, shutter speed, ISO, exposure compensation, white balance, focus mode)
- Last-shot preview
- Downloads pause while the Remote screen is open and continue where they left off afterwards

**Other**
- Light, dark and system themes
- Built-in log viewer to copy or share when reporting a problem

## Supported cameras

The app uses standard PTP with Nikon's vendor extensions, so it adapts to what each camera
reports rather than hard-coding models.

| Camera | Wi-Fi | USB | Status |
|---|---|---|---|
| D5300 | Built-in | Yes | Tested |
| D5500, D7200, D750 | Built-in (WMU) | Yes | Expected to work, untested |
| D3200, D3300, D5200, D7100, D600, D610 | With WU-1a / WU-1b adapter | Yes | Expected to work, untested |
| SnapBridge models (D3400, D3500, D5600, D7500, D500, D780, D850, Z series) | Not supported | Likely | Untested |

Wi-Fi support covers cameras from the *Wireless Mobile Utility* generation, which act as an
access point (SSID `Nikon_WU2_…`, camera at `192.168.1.1`). SnapBridge cameras only open Wi-Fi
after Bluetooth pairing, which this app does not do; they may still work over a USB cable.

Reports for other models are welcome — please open an issue with the log from **Settings → Support**.

## Getting started

1. On the camera: **Setup menu → Wi-Fi → Network connection → Enable**.
2. Wait for the Wi-Fi indicator on the camera to blink.
3. In the app, tap **Find my camera** and pick the camera's network. If Android warns that the
   network has no internet, choose to stay connected.

For USB, connect the camera with an OTG cable, turn it on, and tap **Connect via USB cable**.

Tips:
- Set the camera's *Auto off timers* longer; Wi-Fi drops when the camera sleeps.
- The camera accepts one Wi-Fi client at a time; close Nikon's own app first.
- Wi-Fi is disabled on the camera while a USB or HDMI cable is attached.

## Requirements

- Android 8.0 (API 26) or newer
- A compatible Nikon camera (see above)

## Building

Requirements: JDK 17+ and the Android SDK (platform 37). Point Gradle at the SDK via
`local.properties` (`sdk.dir=...`) or `ANDROID_HOME`.

```bash
./gradlew :ptp:test :app:testDebugUnitTest  # unit tests
./gradlew :app:assembleDebug                # debug APK -> app/build/outputs/apk/debug/
./gradlew :app:assembleRelease              # unsigned release APK
```

### Signed releases

`assembleRelease` is unsigned unless `KEYSTORE_PATH` is set (a keystore file, relative to `app/`
or absolute). When it is, `KEYSTORE_PASSWORD`, `KEY_ALIAS` and `KEY_PASSWORD` are required too:

```bash
KEYSTORE_PATH=/path/to/release.keystore KEYSTORE_PASSWORD=... KEY_ALIAS=... KEY_PASSWORD=... \
  ./gradlew :app:assembleRelease
```

Publishing a GitHub release runs `.github/workflows/release.yml`. It checks that the tag is
`v<versionName>` (e.g. `v0.5.0`), runs tests and lint, builds and verifies the signed APK, and
attaches it to the release as `koni-connect.apk`. The keystore is only available to the build job,
which has a read-only token; a separate job uploads the APK. It needs these repository secrets:
`KEYSTORE_BASE64` (`base64 -w0 release.keystore`), `KEYSTORE_PASSWORD`, `KEY_ALIAS` and
`KEY_PASSWORD`. The R8 `mapping.txt` is kept as a workflow artifact.

The release build is reproducible: apart from the signature, the signed APK is identical to the
unsigned one that F-Droid builds from source.

With a computer on the camera's Wi-Fi, `./gradlew :ptp:smokeTest -Pcamera=192.168.1.1` lists the
card contents from the desktop.

## Project layout

| Path | Purpose |
|---|---|
| `ptp/` | Pure Kotlin PTP / PTP-IP / PTP-over-USB protocol library (no Android dependencies) |
| `app/` | Android app (Jetpack Compose, Material 3) |
| `fastlane/metadata/` | F-Droid store listing |

## Permissions

| Permission | Why |
|---|---|
| Network, Wi-Fi state, Nearby devices | Join the camera's Wi-Fi and talk to it |
| Location (optional) | Android requires it to list nearby Wi-Fi networks; asked only when you tap *Show nearby cameras* |
| Photos and videos (optional) | Detect files saved earlier so they aren't downloaded twice |
| Storage (Android 8–9 only) | Save downloads |
| Notifications, foreground service, wake lock | Keep the connection and downloads running in the background |

Nothing is sent anywhere other than the camera.

## LLM Notice

This project was built with LLM assistance and human review and testing. Focus is put on usability and data reliability.

## License

[GPL-3.0](LICENSE)
