# Nikon Remote

A free and open-source Android app for browsing, downloading, and (eventually) remotely
controlling Nikon DSLRs with built-in Wi-Fi, developed against the **Nikon D5300**.
Intended for distribution on [F-Droid](https://f-droid.org): no ads, no tracking, no Google services.

> Not affiliated with or endorsed by Nikon Corporation.

## Status

Early setup. The project builds and shows a placeholder screen; the PTP/IP protocol layer is
being implemented. See the roadmap in **[docs/IMPLEMENTATION_GUIDE.md](docs/IMPLEMENTATION_GUIDE.md)**.

## Planned features

- Connect over the camera's Wi-Fi (PTP/IP) or a USB OTG cable
- Browse the memory card with thumbnails and previews
- Download JPEG / NEF / MOV files to the phone's gallery
- Remote shutter, exposure settings, live view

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
