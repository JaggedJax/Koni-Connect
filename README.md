# Nikon Remote

A free and open-source Android app for browsing, downloading, and (eventually) remotely
controlling Nikon DSLRs with built-in Wi-Fi, developed against the **Nikon D5300**.
Intended for distribution on [F-Droid](https://f-droid.org): no ads, no tracking, no Google services.

> Not affiliated with or endorsed by Nikon Corporation.

## Status

Working app, developed against the Nikon D5300 (the latest UX and reliability phase has not yet been
verified on a camera). See the roadmap in **[docs/IMPLEMENTATION_GUIDE.md](docs/IMPLEMENTATION_GUIDE.md)**.

## Features

- Connect over the camera's Wi-Fi (PTP/IP) or a USB OTG cable, with saved cameras and automatic reconnect
- Browse the memory card with thumbnails and previews (zoom, EXIF), with the gallery kept on screen when the link drops
- Download JPEG / RAW / video to the phone's gallery through a persistent, resumable queue; optional auto-download
- Remote shutter, autofocus, exposure settings and live view with touch focus

## Building

Requirements: JDK 17+, Android SDK (platform 37). Point Gradle at the SDK via
`local.properties` (`sdk.dir=...`) or `ANDROID_HOME`.

```bash
./gradlew :ptp:test           # protocol unit tests (pure JVM)
./gradlew :app:assembleDebug  # debug APK -> app/build/outputs/apk/debug/
```

## Project layout

| Path | Purpose |
|---|---|
| `ptp/` | Pure Kotlin PTP / PTP-IP protocol library (no Android dependencies) |
| `app/` | Android app (Jetpack Compose) |
| `fastlane/metadata/` | F-Droid store listing |
| `docs/` | Implementation guide |

## License

[GPL-3.0](LICENSE)
