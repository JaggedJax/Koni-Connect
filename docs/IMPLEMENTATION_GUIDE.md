# Nikon Remote — Implementation Guide

A step-by-step plan for building a free, F-Droid–publishable Android app that does what
*Camera Connect & Control* / *qDslrDashboard* do for a Nikon D5300: browse and download photos
from the memory card, and later shoot remotely with live view.

Steps are numbered `Phase.Step`. Each phase ends with a **Done when** check so you always have
a working app between phases. Phases 1–6 cover the main goal (getting photos onto the phone
away from home); later phases add remote control, USB, and polish.

> Protocol details below come from the PTP (ISO 15740) and PTP/IP (CIPA DC-005) standards and
> the Nikon vendor extensions as documented by libgphoto2. Anything marked **(verify)** is
> model-specific and should be confirmed on your D5300 before relying on it.

---

## Contents

0. [Background: how the camera talks](#phase-0--background-how-the-camera-talks)
1. [Project setup](#phase-1--project-setup-done-in-this-repo)
2. [PTP core library](#phase-2--ptp-core-library-ptp-module-done-in-this-repo)
3. [PTP/IP transport](#phase-3--ptpip-transport)
4. [Connecting to the camera's Wi-Fi from Android](#phase-4--connecting-to-the-cameras-wi-fi-on-android)
5. [Browsing the memory card](#phase-5--browsing-the-memory-card)
6. [Downloading photos](#phase-6--downloading-photos)
7. [Remote shooting](#phase-7--remote-shooting)
8. [Live view](#phase-8--live-view)
9. [USB OTG transport](#phase-9--usb-otg-transport)
10. [Polish and settings](#phase-10--polish-and-settings)
11. [Testing strategy](#phase-11--testing-strategy)
12. [Publishing on F-Droid](#phase-12--publishing-on-f-droid)
- [Appendix A: protocol reference](#appendix-a--protocol-reference)
- [Appendix B: useful references](#appendix-b--useful-references)

---

## Phase 0 — Background: how the camera talks

**0.1 The D5300 has built-in Wi-Fi.** It's the older *Wireless Mobile Utility* (WMU)
generation, not SnapBridge/Bluetooth. With Wi-Fi turned on (*Setup menu → Wi-Fi → Network
connection → Enable*) the camera becomes an **access point**:

| Item | Value |
|---|---|
| SSID | `Nikon_WU2_xxxxxxxxxxxx` (shown in *Wi-Fi → Network settings*) |
| Security | Open by default; a WPA2 key can be set in the camera's Wi-Fi menu |
| Camera IP | `192.168.1.1` (phone gets a DHCP address in `192.168.1.x`) |
| Protocol | **PTP/IP** over TCP, port **15740** |

**0.2 PTP/IP = PTP over two TCP sockets.** The *command/data* connection carries operations
(e.g. "list objects", "get object"), their data, and responses. The *event* connection carries
asynchronous events ("object added", "capture complete"). Both use the same small packet
framing (see Appendix A).

**0.3 The USB cable speaks the same PTP**, just wrapped in USB bulk "containers" instead of
PTP/IP packets. Design the code so only the transport layer differs (Phase 9).

**0.4 Things to know about the D5300 in Wi-Fi mode**
- The camera auto-sleeps; Wi-Fi drops when it does. Set *Auto off timers* long while testing.
- Wi-Fi is disabled while a USB/HDMI cable is attached.
- The camera supports one PTP/IP client at a time. If the official WMU app is connected,
  yours will be refused.
- Transfer speed is 802.11n 2.4 GHz, practically ~1–2 MB/s. A 24 MP NEF is ~25 MB, so
  thumbnails and embedded previews are important for a good browsing experience.

---

## Phase 1 — Project setup (done in this repo)

**1.1 Toolchain.** JDK 17+, Android SDK (platform 37, build-tools 36), Android Studio optional.
Create `local.properties` with `sdk.dir=/path/to/Android/Sdk` or set `ANDROID_HOME`.

**1.2 Build stack.** Gradle 9.9.1 (wrapper, checksum-pinned), Android Gradle Plugin 9.5
(built-in Kotlin, so there's no separate `kotlin-android` plugin), Kotlin 2.4, Jetpack Compose +
Material 3. Versions live in `gradle/libs.versions.toml`.

**1.3 Modules**

| Module | Type | Purpose |
|---|---|---|
| `:ptp` | Pure Kotlin/JVM | PTP datasets, PTP/IP framing, session logic, Nikon extensions. No Android imports, so it's fast to unit-test and can be tried against a real camera from a desktop JVM. |
| `:app` | Android application | UI, Wi-Fi/USB plumbing, downloads, MediaStore. |

**1.4 F-Droid hygiene, already configured**
- Only FOSS dependencies (AndroidX, Kotlin, kotlinx). **No** Google Play Services, Firebase,
  Crashlytics, or analytics. Keep it that way: F-Droid will reject or anti-feature them.
- `dependenciesInfo { includeInApk = false }`: removes Google's encrypted dependency blob,
  which F-Droid flags.
- `fastlane/metadata/android/en-US/` holds the store listing that F-Droid reads automatically.
- GPL-3.0 license.
- `applicationId = io.github.jaggedjax.nikonremote`. F-Droid prefers an ID based on a domain
  you control; `io.github.<user>` counts.

**1.5 Build commands**
```bash
./gradlew :ptp:test              # protocol unit tests (no Android SDK needed)
./gradlew :app:assembleDebug     # APK in app/build/outputs/apk/debug/
./gradlew :app:installDebug      # to a connected phone
```
CI (`.github/workflows/build.yml`) runs the tests and uploads a debug APK on every push.

**1.6 Naming.** "Nikon" is a trademark. F-Droid generally accepts descriptive use ("for Nikon
cameras") but may ask for a rename. Consider a neutral name before the first release
(e.g. "ShutterLink"), and keep the "not affiliated with Nikon" line in the description.

**Done when:** `./gradlew :app:assembleDebug` produces an APK that shows the placeholder
connect screen on your phone.

---

## Phase 2 — PTP core library (`:ptp` module) (done in this repo)

Already present: `PtpCodes.kt` (op/response/event/format/property codes), `PtpBuffer.kt`
(little-endian reader/writer and PTP strings), `PtpIp.kt` (packet encode/decode) and tests.

**2.1 Transport abstraction.** Define the boundary that both Wi-Fi and USB implement:
```kotlin
interface PtpTransport : Closeable {
    /** Executes one transaction. dataOut is sent for OUT operations; returns data-in bytes, if any. */
    suspend fun transact(op: PtpOperation, dataOut: ByteArray? = null, sink: DataSink? = null): PtpResult
    val events: Flow<PtpEvent>
}
data class PtpOperation(val code: Int, val params: List<Long> = emptyList())
data class PtpResult(val responseCode: Int, val params: List<Long>, val data: ByteArray?)
```
`DataSink` lets large downloads stream to a file instead of buffering 25 MB in memory:
```kotlin
fun interface DataSink { fun onData(chunk: ByteArray, offset: Long, total: Long) }
```

**2.2 Dataset parsers.** Add data classes plus `parse(PtpReader)` functions for:
- `DeviceInfo` (from `GetDeviceInfo`): standard version, vendor extension ID/desc,
  supported operations/events/properties arrays, manufacturer, model, serial. Use the
  `operationsSupported` list to enable/disable UI features instead of hard-coding the model.
- `StorageInfo`: storage type, filesystem type, access, max capacity (u64), free space (u64),
  free images (u32), description, volume label.
- `ObjectInfo`: see the field layout in Appendix A.
- `DevicePropDesc`: property code, data type, get/set flag, factory default, current value,
  form flag (0 none, 1 range, 2 enumeration) and the form data. Values are typed by the
  data type code (`0x0002` INT8 … `0x0006` UINT32, `0xFFFF` STRING), so write a small
  `readValue(dataType)` helper.

**2.3 `PtpSession`.** A thin layer over a transport:
- Owns the transaction ID counter (starts at 0 for `OpenSession`, then increments; must never
  reuse IDs inside a session).
- Serialises operations with a `Mutex`. PTP is strictly one-transaction-at-a-time per
  connection, so the UI must never fire two operations concurrently.
- Throws `PtpResponseException` on non-OK responses; returns typed results.
- High-level calls: `openSession()`, `getDeviceInfo()`, `getStorageIds()`,
  `getObjectHandles(storage, format, parent)`, `getObjectInfo(h)`, `getThumb(h)`,
  `getObject(h, sink)`, `getPartialObject(h, offset, len)`, `deleteObject(h)`,
  `getPropDesc(code)`, `setPropValue(code, value)`, `closeSession()`.

**2.4 `NikonCamera` extension layer.** Wraps `PtpSession` with Nikon specifics:
`deviceReady()` (poll `0x90C8` until not `DEVICE_BUSY`), `checkEvents()` (`0x90C7`), live view,
capture, `getLargeThumb()` (`0x90C4`) **(verify)**.

**Done when:** unit tests parse captured/hand-built `DeviceInfo` and `ObjectInfo` byte blobs.

---

## Phase 3 — PTP/IP transport (done in this repo)

**3.1 Persistent client identity.** Generate a random 16-byte GUID once and store it in
preferences. Some Nikon bodies remember the GUID and friendly name, and changing them on
every launch can trigger re-pairing prompts or refusals **(verify)**. Friendly name: the
device model, e.g. `Build.MODEL`.

**3.2 Connection handshake** (all on `Dispatchers.IO`):
1. Open TCP socket A to `192.168.1.1:15740` (via the Wi-Fi `Network`'s socket factory, see 4.3).
   Set `tcpNoDelay = true`, `soTimeout` ~10 s.
2. Send `InitCommandRequest(guid, name)`. Expect `InitCommandAck` and remember its
   `connectionNumber`. `InitFail` means the camera refused (busy, or another client is connected).
3. Open TCP socket B to the same host/port, send `InitEventRequest(connectionNumber)`,
   expect `InitEventAck`.
4. On socket A: `OpenSession(sessionId = 1)` with transaction ID 0. A `SESSION_ALREADY_OPEN`
   response can be treated as success.
5. `GetDeviceInfo` and check `model` contains "D5300" (or just log it).

**3.3 Transactions.** For each operation:
- Send `OperationRequest(dataPhase, opCode, tid, params)`. Use `dataPhase = 2` only when you
  will send data (e.g. `SetDevicePropValue`).
- **Data-out:** send `StartData(tid, totalLen)`, then the payload in `Data` packets with the last
  one as `EndData`. Chunks of ≤ 64 KiB are safe.
- **Data-in:** read `StartData` (gives total length), then `Data`… `EndData`, appending
  each payload (or streaming to `DataSink`). A zero-length data phase may arrive as just
  `StartData` + `EndData`.
- Finally read `OperationResponse` and check the transaction ID matches.

**3.4 Event channel.** A coroutine that loops `PtpIpPacket.read()` on socket B and emits
`Event` packets to a `SharedFlow`. Reply to `ProbeRequest` with `ProbeResponse` on the same
socket. Many Nikon bodies send few events over PTP/IP and expect the client to **poll**
`CheckEvent (0x90C7)` instead **(verify)**, so implement both and merge them into one flow.

**3.5 Keep-alive and disconnects.** Every ~5 s of idle, issue a cheap op (`DeviceReady` or
`GetDevicePropValue(BATTERY_LEVEL)`) so you notice the camera going to sleep. On
`IOException`/EOF, close both sockets and move the UI to "Disconnected" with a reconnect
button. Don't silently retry forever; the camera may just be off.

**3.6 Shutdown.** `CloseSession`, then close socket B, then socket A. Skipping this can leave
the camera thinking a client is still attached until its Wi-Fi restarts.

**3.7 Desktop smoke test (highly recommended).** Add a tiny `main()` in `:ptp`'s test sources
(or a separate `:cli` module) that connects from a laptop joined to the camera's Wi-Fi and
prints `DeviceInfo` plus the first 10 filenames. This isolates protocol bugs from Android
networking bugs.

Implemented in `PtpIpTransport.kt` (sockets, handshake, transactions, event loop) and `PtpIpClient.kt` (session, keep-alive, CheckEvent polling, disconnect). Persisting the GUID (3.1) is left to the app: use `PtpIpClient.newGuid()` once and store it. Run the smoke test with `./gradlew :ptp:smokeTest -Pcamera=192.168.1.1`.

**Done when:** the desktop smoke test lists files from the D5300.

---

## Phase 4 — Connecting to the camera's Wi-Fi on Android

This is the part that most often breaks camera apps. The camera's network has **no internet**,
so Android will happily keep routing your sockets over mobile data.

**4.1 Two ways to join the network**
- **Manual (simplest, works everywhere):** user joins `Nikon_WU2_…` in system settings and
  taps "Keep Wi-Fi connection" if Android asks. The app then finds that network (4.2).
- **In-app (Android 10+):** `WifiNetworkSpecifier.Builder().setSsidPattern(PatternMatcher("Nikon_WU2_", PATTERN_PREFIX))`
  (+ `setWpa2Passphrase` if set) → `NetworkRequest` with `TRANSPORT_WIFI`, without
  `NET_CAPABILITY_INTERNET` → `ConnectivityManager.requestNetwork(request, callback)`.
  The system shows a picker; `onAvailable(network)` gives you the `Network`. The connection
  lasts only while the request is held. Release it on disconnect.
  On Android 8–9 fall back to the manual flow.

**4.2 Finding the right `Network`.** Register a `NetworkCallback` for `TRANSPORT_WIFI` and keep
the network whose `LinkProperties` contain a `192.168.1.x` address (or whose SSID matches,
where readable). If multiple Wi-Fi networks exist, prefer the one with a route to `192.168.1.1`.

**4.3 Bind sockets to it.** Either
- `network.socketFactory.createSocket()` for the two PTP/IP sockets (preferred, since it only
  affects your sockets), or
- `connectivityManager.bindProcessToNetwork(network)` for the whole process (simpler, but
  remember to unbind).

**4.4 Permissions.** Already declared in the manifest: `INTERNET`, `ACCESS_NETWORK_STATE`,
`CHANGE_NETWORK_STATE`, `ACCESS_WIFI_STATE`, `CHANGE_WIFI_STATE`, and `NEARBY_WIFI_DEVICES`
(API 33+, `neverForLocation`). Reading the SSID on older versions needs location permission;
avoid needing it by matching on IP subnet instead (4.2).

**4.5 Connection state machine.** In `:app` create `CameraConnectionManager` (one instance,
held by the `Application`) exposing `StateFlow<ConnectionState>`:
```
Idle → JoiningWifi → Connecting(PTP/IP handshake) → Connected(camera info) → Disconnected(reason)
```
UI observes this flow. All camera calls go through this manager so there's one session.

**4.6 Connect screen UI.** Show instructions (camera menu path), a "Connect" button, current
state, and error text. Remember the last SSID/passphrase in DataStore or SharedPreferences.

Implemented in `app/.../camera/` (`CameraNetwork`, `CameraConnectionManager`, `CameraPrefs`, `CameraSubnet`) and the connect screen in `ui/NikonRemoteApp.kt`. Only the PTP/IP sockets are bound to the camera `Network` (4.3, socket factory); the process default route is untouched. Not yet tried on a device.

**Done when:** tapping Connect on the phone shows "Connected: Nikon D5300 (serial …)".

---

## Phase 5 — Browsing the memory card

**5.1 Enumerate.** `GetStorageIDs`, then for each storage
`GetObjectHandles(storageId, formatCode = 0, parent = 0)` returns *all* object
handles (`0xFFFFFFFF` means root only, which is just `DCIM`). If the camera rejects parent 0,
walk folders from the root instead. Skip storage IDs whose low 16 bits are 0 (empty slot). The D5300 has one SD slot, but loop anyway.

**5.2 Object info.** Call `GetObjectInfo` per handle, skip `ASSOCIATION` (folders), keep
JPEG (`0x3801`), NEF (reported as `0x3000` with a `.NEF` filename), and MOV (`0x300D`). With
hundreds of photos this takes a while: load in pages (newest first, since handles are usually
in capture order, but sort by `captureDate` to be safe) and show results as they arrive.

**5.3 Cache metadata.** Store `ObjectInfo` in a small Room or SQLite table keyed by
(camera serial, handle, filename, size, capture date). Handles are **not stable** across
sessions or card swaps, so validate cached rows by filename + size + date.

**5.4 Thumbnails.** `GetThumb(handle)` returns the small (~160×120) JPEG thumbnail embedded in
the file, usually a few KB. Decode with `BitmapFactory`, cache in memory (`LruCache`) and
on disk (`cacheDir/thumbs/<serial>/<filename>.jpg`). Load lazily as grid cells become
visible; cancel loads for cells scrolled away. Remember the session is single-threaded
(2.3), so use a queue that prioritises visible items.

**5.5 Larger previews.** For a full-screen preview without downloading 25 MB:
- `NIKON_GET_LARGE_THUMB (0x90C4)` returns a bigger JPEG on supported bodies **(verify)**.
- Otherwise use `GetPartialObject (0x101B)` to read the first ~1–2 MB of the file and extract
  the embedded JPEG preview (NEF is TIFF-based and contains a full-size JPEG preview;
  in-camera JPEGs contain an EXIF thumbnail). Find the JPEG by scanning for `FF D8 … FF D9`
  or by parsing the TIFF IFDs.

**5.6 Gallery UI.** `LazyVerticalGrid` of thumbnails with: filename, RAW/JPEG badge,
multi-select (long-press), filter (All / JPEG / RAW / Video / Not yet downloaded), and date
headers. Tapping opens a pager with the large preview and EXIF summary.

Implemented in `ptp/.../CardBrowser.kt` (enumeration, kind classification, date parsing) and `JpegScan.kt` (embedded-JPEG extraction), and `app/.../gallery/` (`CatalogDb` SQLite cache, `ThumbnailStore` memory+disk, `PreviewLoader`, `GalleryViewModel`) with `ui/GalleryScreen.kt`. Cached rows carry no handle and are shown as stale until the camera confirms them. Not yet tried on a device.

**Done when:** you can scroll the whole card with thumbnails and open a preview.

---

## Phase 6 — Downloading photos

**6.1 Streaming download.** `GetObject(handle)` with a `DataSink` that writes chunks straight to
the destination `OutputStream`. Report progress from `StartData.totalLength`. For resumable
or very large files (video), use `GetPartialObject` in e.g. 1 MB ranges, or Nikon's
`GetPartialObjectEx (0x9431)` (64-bit offsets) **(verify)**, so a dropped connection can
resume where it stopped.

**6.2 Save via MediaStore.** On API 29+: insert into `MediaStore.Images.Media` (or `Video`)
with `RELATIVE_PATH = "Pictures/NikonRemote"` and `IS_PENDING = 1`, write, then set
`IS_PENDING = 0`. No storage permission needed. NEF files: MIME `image/x-nikon-nef`. On API
26–28 write to `Environment.getExternalStoragePublicDirectory(DIRECTORY_PICTURES)` using the
already-declared `WRITE_EXTERNAL_STORAGE` (maxSdk 28) and scan the file with `MediaScannerConnection`.
Preserve the camera's file timestamp via `DATE_TAKEN`.

**6.3 Download queue.** A long-running `Service` with `foregroundServiceType="dataSync"`
(declare `FOREGROUND_SERVICE` + `FOREGROUND_SERVICE_DATA_SYNC`, and `POST_NOTIFICATIONS` for
API 33+) that processes a queue and shows a progress notification, so downloads continue with
the screen off. Keep downloads sequential; parallel transfers just contend for the single PTP
session.

**6.4 Downloaded tracking.** Record (serial, filename, size, captureDate) of each saved file so
the gallery can show a "downloaded" check and the "Not yet downloaded" filter works. Offer
"Download all new" as a one-tap action, which is the main out-and-about workflow.

**6.5 Options.** JPEG only / RAW only / both; optionally downscale JPEGs for sharing; delete
from camera after download (off by default, with confirmation).

**6.6 Share.** From the preview, a share action that downloads (if needed) and fires
`ACTION_SEND` with the MediaStore URI.

Implemented in `ptp/.../ObjectDownloader.kt` (GetObject streaming up to 32 MB, 1 MB GetPartialObject ranges above that; downloads land in `filesDir/partial/` first and an interrupted file resumes from the bytes already on disk with GetPartialObject, even after a reconnect; partials older than 7 days are pruned) and `app/.../download/` (`MediaSaver` MediaStore/legacy save with `DATE_TAKEN`, `DownloadQueue` sequential queue, `DownloadService` dataSync foreground service with progress notification, `DownloadPrefs`). Downloaded files are recorded in the `downloads` table of `CatalogDb` (v2) and drive the check mark and the "Not downloaded" filter. The gallery has Download (selection), Download new (honours JPEG/RAW/both), delete-after-download (off, confirmed), and Share in the preview. Not done: JPEG downscaling (6.5) and `GetPartialObjectEx` (offsets are 32-bit, so files over 4 GB can't resume). Not yet tried on a device.

**Done when:** you can select photos, download them with progress, and see them in the phone's
gallery app. **At this point the core use case is complete. Consider tagging v0.1.0 and
submitting to F-Droid (Phase 12) before continuing.**

---

## Phase 7 — Remote shooting

**7.1 Capture.** Two options:
- `InitiateCapture (0x100E)` with params `(0, 0)`: shoots to the card.
- `NIKON_INITIATE_CAPTURE_REC_IN_SDRAM (0x90C0)`: shoots to camera RAM only (fast, nothing
  written to the card). Retrieve with `GetObject` on the handle from the
  `NIKON_OBJECT_ADDED_IN_SDRAM` event (handle is often `0xFFFF0001`) **(verify)**.
After triggering, poll `DeviceReady (0x90C8)` until it returns `OK` rather than `DEVICE_BUSY`,
then handle `ObjectAdded`/`CaptureComplete` events (or `CheckEvent` results).

**7.2 Autofocus.** `NIKON_AF_DRIVE (0x90C1)` then poll `DeviceReady`. Focus failure is reported
as a non-OK response; show "Couldn't focus".

**7.3 Exposure settings.** For each of `EXPOSURE_PROGRAM_MODE`, `F_NUMBER`, `EXPOSURE_TIME`,
`EXPOSURE_INDEX` (ISO), `EXPOSURE_BIAS_COMPENSATION`, `WHITE_BALANCE`, `FOCUS_MODE`,
`BATTERY_LEVEL`: call `GetDevicePropDesc`, render enumerations as pickers, and write with
`SetDevicePropValue`. Formatting rules: `F_NUMBER` is f × 100 (e.g. 560 → f/5.6);
`EXPOSURE_TIME` on Nikon is in 1/10000 s units with special values for bulb/time
**(verify)**; `EXPOSURE_BIAS` is in 1/1000 EV. Note that the mode dial is physical: in P/S/A
some values are read-only. `getSet == 0` means read-only, so grey out those controls.

**7.4 Intervalometer / bracketing (optional).** Implement in the app as a coroutine loop of
7.1 captures, run from the foreground service so it survives the screen turning off.

**Done when:** you can change aperture/shutter/ISO and fire the shutter from the phone.

---

## Phase 8 — Live view

**8.1 Start/stop.** `NIKON_START_LIVE_VIEW (0x9201)`, poll `DeviceReady`, then loop
`NIKON_GET_LIVE_VIEW_IMG (0x9203)`. Stop with `NIKON_END_LIVE_VIEW (0x9202)`. Live view uses
the mirror and drains the battery, so stop it whenever the screen is not visible.

**8.2 Frame format.** The response is a Nikon-specific header (contains focus area, level
info, etc.; size varies per model, e.g. 384 bytes on many DX bodies **(verify)**) followed by a
JPEG. Robust approach: find the first `FF D8` (JPEG SOI) and decode from there. Parse the
header later if you want focus-point overlays.

**8.3 Rendering.** Decode on `Dispatchers.Default` into a reusable `Bitmap`
(`BitmapFactory.Options.inBitmap`), publish via `StateFlow<ImageBitmap>`, draw with `Image`.
Over Wi-Fi expect roughly 5–15 fps. Don't queue frames; always fetch → decode → show → repeat.

**8.4 Touch to focus (optional).** Nikon `ChangeAfArea (0x9205)` with x/y in sensor coordinates
**(verify)**, then `AfDrive`.

**8.5 Capture during live view.** Some bodies require ending live view before capture or
support capture directly. Try direct capture, and on `DEVICE_BUSY`/error, end live view,
capture, restart.

Implemented in `NikonCamera` (`startLiveView` waits for DeviceReady, `getLiveViewFrame`, `changeAfArea`), `LiveViewFrame` (strips the Nikon header by locating the JPEG) and `RemoteViewModel`/`RemoteScreen` (frame loop on `Dispatchers.Default` decoding into two reusable bitmaps, tap to focus via ChangeAfArea + AfDrive, capture falls back to stop → shoot → restart, live view stops on ON_STOP/leaving the screen). Not done: focus-area overlay from the header; AF coordinate space and header size are unverified. Not yet tried on a device.

**Done when:** a live preview shows on the phone and you can tap to shoot.

---

## Phase 9 — USB OTG transport

Useful when Wi-Fi is flaky or for fast bulk transfers.

**9.1 Detection.** Add an intent filter for `USB_DEVICE_ATTACHED` with a
`res/xml/usb_device_filter.xml` matching `vendor-id="1200"` (0x04B0, Nikon) and/or
`class="6"` (still image). Request permission with `UsbManager.requestPermission`.

**9.2 Find endpoints.** On the interface with class 6 (subclass 1, protocol 1), find bulk-IN,
bulk-OUT, and interrupt-IN endpoints. `claimInterface(iface, true)`.

**9.3 USB container framing** (little-endian): `u32 length, u16 type (1 command, 2 data,
3 response, 4 event), u16 code, u32 transactionId, payload`. Command: params as u32s.
Data: payload follows the 12-byte header; large transfers continue over multiple
`bulkTransfer` reads until `length` bytes are received. Read with buffers that are a multiple
of the endpoint's max packet size (512 for USB 2.0). Events come from the interrupt endpoint.

**9.4 Implement `PtpUsbTransport : PtpTransport`.** Everything above the transport
(`PtpSession`, `NikonCamera`, UI) is reused unchanged.

**9.5 Alternative.** Android's built-in `android.mtp.MtpDevice` can list objects, fetch
thumbnails, and `importFile` without writing any framing code. It's a quick way to ship USB
browsing first, but it can't do Nikon vendor operations (capture, live view).

Implemented: `PtpUsb` (container framing), `PtpUsbTransport` over a `UsbEndpoints` abstraction (unit-tested with a scripted fake device; handles multi-read data, zero-length packets, streaming sink, multi-write data-out), `AndroidUsbEndpoints` (interface/endpoint discovery, `claimInterface(force)`), `UsbPermission`, `USB_DEVICE_ATTACHED` filter that auto-connects, and a "Connect via USB cable" button. `PtpIpClient` is now `PtpClient` (alias kept) and opens a session on any transport. Not done: the `MtpDevice` alternative (9.5). Not yet tried on a device.

**Done when:** plugging the camera in with an OTG cable opens the same gallery.

---

## Phase 10 — Polish and settings

10.1 Settings screen: download folder, file-type filter, delete-after-download, theme, keep
screen on during live view, auto-connect on launch.
10.2 Auto-reconnect when the camera wakes (only while the app is foregrounded).
10.3 Battery and card-space indicators on the main screen.
10.4 Optional GPS geotagging: record phone location and write EXIF GPS into downloaded JPEGs
(requires location permission and should stay opt-in).
10.5 Accessibility: content descriptions, large touch targets, TalkBack labels for controls.
10.6 Translations: keep all strings in `strings.xml`. F-Droid users often contribute via
Weblate (free for FOSS).
10.7 Crash reporting: no third-party SDKs. Offer an in-app "copy log" or ACRA with
email/no-network mode if needed.
10.8 Real app icon and screenshots in `fastlane/metadata/android/en-US/images/phoneScreenshots/`.

Implemented: `SettingsScreen` (download folder name under Pictures/Movies, file-type filter, delete-after-download, theme, keep screen on during live view, auto-connect on launch, auto-reconnect), replacing the gallery options dialog; `AppPrefs`; auto-reconnect retries the last connection method (persisted in `CameraPrefs.lastMethod`) while the app is foregrounded, backing off from 5 s to 60 s and giving up after 3 tries when the method can show a system dialog (USB permission, in-app Wi-Fi join) (`CameraConnectionManager.reconnect`); battery and card free-space line on the gallery (polled every 30 s only while the gallery is visible, so it does not keep the camera awake); content descriptions/state descriptions on grid cells and 48dp targets in settings; strings in `strings.xml`; in-memory `AppLog` with a "Copy log" button (no SDKs, no network). Not done: GPS geotagging (10.4), real icon/screenshots (10.8), Weblate setup. Not yet tried on a device.

---

## Phase 11 — Testing strategy

**11.1 Unit tests (`:ptp`).** Byte-exact encoding/decoding of every packet and dataset.
Store real captured responses (`DeviceInfo`, `ObjectInfo`, a live-view frame) from your
D5300 as test fixtures in `ptp/src/test/resources/`.

**11.2 Fake camera server.** In `:ptp` tests, write a `FakePtpIpCamera` that listens on
`localhost`, performs the handshake, and serves a few fake objects. Test the full transport,
including chunked data, events, probe requests, and abrupt disconnects, without hardware.
It can also run on the phone (bind to localhost) to develop UI without the camera.

**11.3 Capturing real traffic.** To learn the exact sequence the official app uses (useful for
**(verify)** items):
- Install Nikon's *Wireless Mobile Utility* and **PCAPdroid** (on F-Droid) on the phone,
  capture while using WMU, and open the pcap in Wireshark, which has a built-in PTP/IP
  dissector (filter `ptpip`).
- Or, from Linux: `gphoto2 --port ptpip:192.168.1.1 --summary` with `--debug` to see what
  libgphoto2 sends.

**11.4 Manual test checklist** (run before each release): connect/disconnect, camera
auto-off mid-browse, card with 0 / 1 / 1000+ files, RAW+JPEG pairs, video files,
download with screen off, permission denial paths, Android 8 and latest Android.

---

## Phase 12 — Publishing on F-Droid

**12.1 Requirements check.** Source is public, license is FOSS (GPL-3.0), build uses only FOSS
dependencies from Maven Central / Google Maven, no prebuilt binaries in the repo except
`gradle-wrapper.jar` (which F-Droid validates against known checksums).

**12.2 Versioning.** Bump `versionCode` (integer, always increasing) and `versionName` in
`app/build.gradle.kts`, add `fastlane/metadata/android/en-US/changelogs/<versionCode>.txt`,
commit, and tag `v<versionName>` (e.g. `v0.1.0`).

**12.3 Submit.** Fork https://gitlab.com/fdroid/fdroiddata, add
`metadata/io.github.jaggedjax.nikonremote.yml`:
```yaml
Categories:
  - Multimedia
License: GPL-3.0-only
SourceCode: https://github.com/JaggedJax/Nikon-Remote
IssueTracker: https://github.com/JaggedJax/Nikon-Remote/issues

RepoType: git
Repo: https://github.com/JaggedJax/Nikon-Remote.git

Builds:
  - versionName: 0.1.0
    versionCode: 1
    commit: v0.1.0
    subdir: app
    gradle:
      - yes

AutoUpdateMode: Version
UpdateCheckMode: Tags
CurrentVersion: 0.1.0
CurrentVersionCode: 1
```
Test locally with `fdroid build -v -l io.github.jaggedjax.nikonremote` (from the fdroidserver
tools) and open a merge request. Review typically takes days to weeks.

**12.4 Reproducible builds (optional, recommended).** Sign releases yourself, publish the APK on
GitHub Releases, and add `Binaries:` + `AllowedAPKSigningKeys:` to the metadata. F-Droid then
ships your signature, so users can switch between GitHub and F-Droid builds. This requires
byte-identical builds: keep the pinned Gradle/AGP versions, `dependenciesInfo` disabled, and
avoid build timestamps or git hashes in `BuildConfig`.

**12.5 Faster alternative while waiting.** Publish signed APKs on GitHub Releases. Users can
install them through **Obtainium** right away.

---

## Appendix A — Protocol reference

### PTP/IP packets (all little-endian; header = `u32 length` incl. header + `u32 type`)

| Type | Name | Payload |
|---|---|---|
| 1 | InitCommandRequest | GUID[16], name (UTF-16LE, NUL-terminated), u32 version `0x00010000` |
| 2 | InitCommandAck | u32 connection#, GUID[16], name, u32 version |
| 3 | InitEventRequest | u32 connection# |
| 4 | InitEventAck | — |
| 5 | InitFail | u32 reason |
| 6 | OperationRequest | u32 dataPhase (1 none/in, 2 out), u16 opcode, u32 tid, u32 params[0..5] |
| 7 | OperationResponse | u16 code, u32 tid, u32 params[0..5] |
| 8 | Event | u16 code, u32 tid, u32 params[0..3] |
| 9 | StartData | u32 tid, u64 totalLength |
| 10 | Data | u32 tid, bytes |
| 11 | Cancel | u32 tid |
| 12 | EndData | u32 tid, bytes |
| 13/14 | ProbeRequest/Response | — |

### PTP strings
`u8 numChars` (including terminating NUL; 0 = empty string), then that many UTF-16LE code
units, the last being `0x0000`.

### ObjectInfo dataset (in order)
`u32 StorageID, u16 ObjectFormat, u16 ProtectionStatus, u32 CompressedSize,
u16 ThumbFormat, u32 ThumbCompressedSize, u32 ThumbPixWidth, u32 ThumbPixHeight,
u32 ImagePixWidth, u32 ImagePixHeight, u32 ImageBitDepth, u32 ParentObject,
u16 AssociationType, u32 AssociationDesc, u32 SequenceNumber,
str Filename, str CaptureDate, str ModificationDate, str Keywords`

Dates are `YYYYMMDDThhmmss[.s]`. `CompressedSize` is 32-bit, so files over 4 GB (long
videos) need `GetPartialObjectEx`/64-bit handling.

### Key operation codes
See `ptp/src/main/kotlin/.../PtpCodes.kt`. Standard: `0x1001`–`0x101B`. Nikon: `0x90C0`
capture to SDRAM, `0x90C1` AF drive, `0x90C4` large thumb, `0x90C7` check event, `0x90C8`
device ready, `0x9201`/`0x9202`/`0x9203` live view start/end/image, `0x9431` partial object 64-bit.

### Response codes worth handling
`0x2001` OK, `0x2019` DeviceBusy (retry after a short delay), `0x2003` SessionNotOpen
(reconnect), `0x2009` InvalidObjectHandle (refresh listing), `0x2010` NoThumbnail (show
placeholder), `0x2005` OperationNotSupported (hide feature).

---

## Appendix B — Useful references

- **libgphoto2** `camlibs/ptp2/` (`ptp.h`, `ptpip.c`, `library.c`): the most complete public
  record of Nikon opcodes, properties, and per-model quirks. It's LGPL, so read it for protocol facts and
  write your own Kotlin implementation.
- **Wireshark** PTP/IP dissector, for inspecting captured traffic.
- **PCAPdroid** (F-Droid), for on-device packet capture without root.
- CIPA DC-005 (PTP/IP) and ISO 15740 (PTP) standards.
- Android docs: *Connect to a Wi-Fi network without internet* (`WifiNetworkSpecifier`),
  *USB host overview*, *MediaStore*, *Foreground service types*.
- F-Droid docs: *Inclusion Policy*, *Build Metadata Reference*, *Reproducible Builds*.
