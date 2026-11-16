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
13. [UX review: easy connection, no dropouts, reliable sync](#phase-13--ux-review-easy-connection-no-dropouts-reliable-sync)
14. [Photos selected on the camera ("Select to send to smart device")](#phase-14--photos-selected-on-the-camera-select-to-send-to-smart-device)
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

Implemented in `ptp/.../ObjectDownloader.kt` (GetObject streaming up to 32 MB, 1 MB GetPartialObject ranges above that; downloads land in `filesDir/partial/` first and an interrupted file resumes from the bytes already on disk with GetPartialObject, even after a reconnect; partials older than 7 days are pruned) and `app/.../download/` (`MediaSaver` MediaStore/legacy save with `DATE_TAKEN`, `DownloadQueue` sequential queue, `service/CameraService` connectedDevice foreground service (connection and download notification), `DownloadPrefs`). Downloaded files are recorded in the `downloads` table of `CatalogDb` (v2) and drive the check mark and the "Not downloaded" filter. The gallery has Download (selection), Download new (honours JPEG/RAW/both), delete-after-download (off, confirmed), and Share in the preview. Not done: JPEG downscaling (6.5) and `GetPartialObjectEx` (offsets are 32-bit, so files over 4 GB can't resume). Not yet tried on a device.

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

## Phase 13 — UX review: easy connection, no dropouts, reliable sync

Results of a UX and reliability review of the app as it stands after Phase 10. Goal: a user
turns the camera on, opens the app, taps once, and photos arrive on the phone without the
connection falling over. **Status:** sections A (13.1), B (13.2–13.5), C (13.6–13.10), D (13.11–13.17), E (13.18–13.20) are implemented. Not yet done within A/B: the illustrated first-run help (plain text
only), and the `ACCESS_LOCAL_NETWORK` request in 13.10, which waits for `targetSdk` 37.

The review was done by reading the code, not on a camera. Where a cause is certain from the
code it is stated plainly; where it depends on camera or Android behaviour it is marked
**(verify)**. Priorities: **P0** = broken or blocks the core workflow, **P1** = frequent
annoyance, **P2** = nice to have. Suggested order: 13.1, then the P0 steps of sections D, C and B
(sync, staying connected, connecting), then P1, then P2.

### Found problems at a glance

| # | Problem | Where | Step |
|---|---|---|---|
| 1 | Preview "Download" gives no progress and hides every error; looks dead | `GalleryScreen.PreviewPager` | 13.13 |
| 2 | Download/Share text is forced white, so a disabled button looks enabled | `PreviewPager` | 13.13 |
| 3 | Any drop clears the whole download queue; nothing resumes after reconnect | `DownloadQueue.cancelAll` | 13.11 |
| 4 | A single `DEVICE_BUSY` or failed `GetObjectInfo` aborts the whole card listing; failed downloads are never retried | `GalleryViewModel.load`, `DownloadQueue.process` | 13.9, 13.11 |
| 5 | No wake lock during transfers: with the screen off the CPU sleeps, the socket times out, the session dies | `DownloadService` | 13.7 |
| 6 | No service while connected but idle: backgrounding the app freezes the process and kills the session | manifest, `DownloadService` | 13.7 |
| 7 | Auto-reconnect lives in a composable, so it only runs while the UI is on screen; it gives up after 3 tries and re-shows the system Wi-Fi picker each time | `NikonRemoteApp` | 13.3, 13.6 |
| 8 | A PTP-level error also drops the camera Wi-Fi and rejoins from scratch | `CameraConnectionManager.teardown` | 13.6 |
| 9 | On disconnect the gallery is replaced by the connect form; scroll position, selection, filter and preview are lost | `NikonRemoteApp` | 13.8 |
| 10 | SSID must be typed (or left blank, which is not obvious); three connect buttons and two fields on one screen | `NikonRemoteApp` | 13.2, 13.5 |
| 11 | Any home network on `192.168.1.x` is taken for the camera when the SSID is unreadable | `CameraNetwork.isCamera` | 13.4 |
| 12 | Rotating the phone closes the preview, Remote and Settings (state is `remember`, not saveable) | `NikonRemoteApp`, `GalleryScreen` | 13.14 |
| 13 | Previews decode at full size (a 24 MP embedded JPEG is ~96 MB as a bitmap): OOM or "bitmap too large" | `GalleryScreen.PreviewPage` | 13.14 |
| 14 | Preview spins forever when loading fails (null means both "loading" and "failed") | `PreviewPage`, `GalleryViewModel.preview` | 13.14 |
| 15 | Cached (stale) cells look identical to live ones but ignore taps while the card is re-read | `GalleryScreen.Cell` | 13.15 |
| 16 | A cell whose thumbnail load returned null stays blank until scrolled away and back (`produceState` keyed only on `item.key`) | `GalleryScreen.Cell` | 13.15 |
| 17 | Downloads cannot be cancelled; the only way out is Disconnect | `DownloadQueue`, gallery | 13.12, 13.16 |
| 18 | Preview "Download" deletes the photo from the card when delete-after-download is on (it is queued with `fromQueue = true`, against the intent in `DownloadQueue.Task`) | `GalleryViewModel.download` | 13.13 |
| 19 | `WRITE_EXTERNAL_STORAGE` is declared but never requested, so every download fails on Android 8/9 | `MediaSaver.openLegacy` | 13.11 |
| 20 | One 60 s read timeout for every operation: a vanished camera freezes the UI for a minute | `PtpIpTransport` | 13.10 |
| 21 | An unknown packet type on either socket kills the connection | `PtpIpPacket.decode` | 13.10 |
| 22 | Log is in memory only (300 lines) and is lost with the process, exactly when it is needed | `AppLog` | 13.1 |

### A. Diagnostics first

**13.1 Persistent log and readable errors (P0).** Do this first so every later fix can be
confirmed on the camera.
- `AppLog`: also append to `filesDir/log/app.log` (rotate at ~256 KB, keep one old file). Log
  every `ConnectionState` change, every `NetworkCallback` call (`onAvailable`, `onLost`,
  `onUnavailable`), every reconnect attempt, every failed operation with op code and response
  code, and each download start / finish / failure with byte counts.
- Install a default uncaught-exception handler that writes the stack trace to the log before
  the process dies.
- Settings → Support: add **Share log** (`ACTION_SEND`, text) next to Copy.
- Add one `errorMessage(Throwable): Int` mapping exceptions to string resources and use it
  everywhere a raw `e.message` is shown today (connect screen, gallery, remote). Minimum set:
  camera not reachable (`ConnectException`, `SocketTimeoutException`), camera refused the
  connection (`PtpInitException`), camera busy (`0x2019`), Wi-Fi lost, USB unplugged, phone
  storage full, permission denied. Keep the raw text in the log only.

### B. Connecting

**13.2 Pick the camera from a list (P0).** Replace the SSID text field with a list. Two
sources, used together:
- **System picker (no permission, default).** `WifiNetworkSpecifier` with the
  `Nikon_WU2_` prefix pattern already makes Android show a list of matching networks. Make
  this the single primary button, **Find my camera**, with no SSID field in front of it.
  A match-all pattern is rejected by Android, so this only finds default-named cameras.
- **In-app list (opt-in).** A "Nearby cameras" list on the connect screen from
  `WifiManager.getScanResults()`, filtered to `Nikon_WU2_*` plus any saved SSID, with a
  "Show all networks" toggle for cameras whose SSID was renamed. Show signal strength and a
  lock icon; tapping a secured network asks for the passphrase in a dialog, once. Listen for
  `SCAN_RESULTS_AVAILABLE_ACTION` and call `startScan()` at most once per screen visit
  (Android throttles it to 4 per 2 minutes). Scan results need `ACCESS_FINE_LOCATION` and
  location switched on, also on Android 13+ **(verify)**; this relaxes 4.4, so ask only when
  the user taps "Show nearby cameras", explain why in one sentence, and fall back to the system
  picker on denial. Nothing leaves the device, so this stays F-Droid clean.
- Tapping a list entry builds an exact `setSsid` + `setBssid` specifier. This matters for
  13.3.
- Typing an SSID moves to an **Advanced** expander, together with "I already joined in Wi-Fi
  settings".

**13.3 Saved cameras and silent reconnect (P0).** Android remembers the user's approval per
access point, but only for an exact request; a pattern request shows the picker every time.
That is why reconnects prompt today.
- After the first successful connection store a `SavedCamera` (serial, model, SSID, BSSID,
  passphrase, last transport) in `CameraPrefs` (replace the single `ssid`/`passphrase` pair).
  Get SSID/BSSID from the scan entry, or from `WifiInfo` via a callback created with
  `FLAG_INCLUDE_LOCATION_INFO` (redacted without location permission **(verify)**); if neither
  is available keep using the pattern and accept the picker.
- Every later connect to that camera uses `setSsid(ssid)` + `setBssid(bssid)`, which Android
  connects without a dialog (literal SSID alone is enough on Android 12+ **(verify)**).
- `reconnectMayPrompt` becomes false for a saved camera with a known SSID, which removes the
  3-attempt limit for the common case.
- Turn **Connect automatically on launch** on by default once a camera has been saved.
- Exclude the `camera` preferences from backup (`dataExtractionRules` / `fullBackupContent`):
  the passphrase is stored in plain text and `allowBackup` is true.

**13.4 Do not mistake another network for the camera (P1).** `CameraNetwork.isCamera` accepts
any Wi-Fi on `192.168.1.x` when the SSID is redacted, which is the most common home subnet.
Before reporting the network as the camera, open a TCP connection to `192.168.1.1:15740`
through `network.socketFactory` with a 1.5 s timeout. On failure say "This phone is on a
Wi-Fi network that is not the camera" with an **Open Wi-Fi settings** button
(`Settings.Panel.ACTION_WIFI` on API 29+, `Settings.ACTION_WIFI_SETTINGS` below). Never
auto-retry against a network that failed this probe.

**13.5 Connect screen layout (P0).** One decision per screen:
- Top: saved camera card ("D5300 · last connected yesterday") with one **Connect** button. With
  auto-connect on, the app goes straight to "Connecting…" on launch.
- Below: **Find my camera** (13.2) and the nearby list.
- USB needs no button: plugging the cable in already connects. Show "USB camera detected"
  only when one is attached.
- **Advanced** (collapsed): custom SSID, passphrase, already-joined flow.
- While busy show a progress indicator, the step name ("Joining Wi-Fi", "Talking to camera")
  and a button labelled **Cancel**, not "Disconnect".
- Manual flow: instead of failing after 10 s, keep the callback registered, show "Waiting for
  the camera's Wi-Fi…" with the Open Wi-Fi settings button, and connect as soon as the network
  appears. Mention the system "no internet, stay connected?" prompt in the hint text.
- First run: a three-line illustrated help (camera menu path, Wi-Fi LED blinking) that
  collapses to a "Camera setup help" link once a camera is saved.
- The permission callback currently connects whether or not the permission was granted; on
  denial show why it is needed and offer the manual flow instead.

### C. Staying connected

**13.6 Reconnect in the manager, in two levels (P0).** Move the retry loop out of
`NikonRemoteApp` into `CameraConnectionManager` and add
`ConnectionState.Reconnecting(model, serial, attempt)`.
- **Session level.** If the transport fails but the Wi-Fi `Network` is still up (no `onLost`),
  keep the network request and redo only the PTP/IP handshake on the same network: immediately,
  then after 1, 2, 4, 8 s. Today `teardown()` releases the network too, which forces a full
  rejoin for what is often a one-off protocol error.
- **Network level.** On `onLost`, re-issue the exact request from 13.3 and wait; back off 2 s →
  30 s. Keep trying while the app is foregrounded or work is pending (non-empty download queue,
  Remote screen open); otherwise stop after ~2 minutes and go to `Disconnected`. Whether the
  platform re-satisfies a specifier request by itself after `onLost` is **(verify)**.
- The first connect gets the same treatment: retry the handshake 3 times before reporting
  failure, and on `PtpInitException` (camera still holds the previous session) retry for up to
  10 s with "Camera is finishing the previous connection…".
- A user-initiated Disconnect goes to `Idle` and never triggers a retry.

**13.7 Keep the process and the radio awake (P0).** Replace `DownloadService` with one
`CameraService` that runs for as long as the app is connected.
- Foreground service type `connectedDevice` (`FOREGROUND_SERVICE_CONNECTED_DEVICE`; the
  already-declared `CHANGE_NETWORK_STATE` satisfies its prerequisite). `dataSync` is capped at
  6 hours per day on Android 15+ and `startForeground` throws once the cap is hit, which would
  crash `onStartCommand` as written.
- Hold a `PARTIAL_WAKE_LOCK` (add the `WAKE_LOCK` permission) while a download, listing or
  intervalometer is running, released in `finally`. A foreground service alone does not stop
  the CPU sleeping with the screen off. Also hold a `WifiLock`
  (`WIFI_MODE_FULL_HIGH_PERF`: low-latency is only honoured in the foreground), best effort **(verify)**.
- Notification: "Connected to D5300" → "Downloading 12 of 40" with **Disconnect** and
  **Cancel downloads** actions.
- When the app is in the background with no work pending, close the session cleanly
  (`CloseSession`) after a grace period (setting, default 5 minutes) instead of letting the
  process be frozen with open sockets. With 13.3 the reconnect on return is silent.
- `onTaskRemoved`: close the session so the camera does not refuse the next connection.

**13.8 Keep the gallery on screen when the link drops (P0).** `NikonRemoteApp` swaps the
gallery for the connect form on every non-`Connected` state.
- Show the gallery for `Reconnecting` and for `Disconnected` when a catalog exists for the last
  camera, with a banner: "Reconnecting to D5300…" or "Camera disconnected · **Reconnect**".
  The cached catalog and thumbnails already support offline browsing.
- Disable camera-only actions (download, remote) while offline instead of hiding the screen.
- Keep the Remote screen open through `Reconnecting`, with controls disabled.

**13.9 Busy is not an error (P0).** Nikon bodies answer `DEVICE_BUSY (0x2019)` while writing to
the card, focusing or shooting. Today that throws straight through.
- In `PtpSession`, add a retrying path for idempotent reads (`GetObjectInfo`, `GetThumb`,
  `GetPartialObject`, `GetStorageIDs`, `GetStorageInfo`, `GetObjectHandles`,
  `GetDevicePropDesc`, Nikon `GetLargeThumb`): on `DEVICE_BUSY` wait 100 ms → 1 s and retry for
  up to 10 s. Never auto-retry capture, delete or set-property.
- Card listing: a failed handle is logged and skipped, not fatal. Write the catalog in pages as
  the listing progresses rather than only at the end, so an interrupted listing still leaves a
  cache.

**13.10 Timeouts and tolerance in the transport (P1).**
- Per-operation read timeout instead of the single 60 s `soTimeout`: 8 s for keep-alive and
  metadata, 20 s without progress for data transfer, 60 s only for capture/AF. Set
  `socket.keepAlive = true` on the event socket.
- `PtpIpPacket.decode`: skip unknown packet types (the length prefix keeps the stream in
  sync) instead of throwing, which currently fails the transport.
- `PtpIpPacket.read` materialises each Data packet (up to 64 MB) before the sink sees it. Read
  Data payloads in ≤64 KB slices straight into the `DataSink` so progress is smooth and memory
  stays flat. `OutOfMemoryError` is not an `Exception`, so today it would bypass every handler
  and crash the app.
- When `targetSdk` moves to 37, Android's local-network protection needs a runtime permission
  (`ACCESS_LOCAL_NETWORK`) before sockets to `192.168.1.1` work **(verify)**; fold the request
  into 13.5.

**Section C status.** Implemented in `CameraConnectionManager` (two-level reconnect, `Reconnecting` state,
first-connect handshake retries), `service/CameraService` + `camera/KeepAwake` (foreground service for
the whole session, wake/Wi-Fi locks during downloads and listing, background grace setting, `onTaskRemoved`)
and `PtpIpTransport`/`PtpIpPacket` (per-operation timeouts, unknown packets skipped, Data streamed in 64 KB
slices, keep-alive on both sockets). Not done: the
`ACCESS_LOCAL_NETWORK` request (waits for `targetSdk` 37), and an intervalometer lock (no intervalometer
exists). Not compiled or tried on a device.

### D. Sync, downloads and gallery

**13.11 Persistent, resumable queue with retries (P0).** `cancelAll()` throws the queue away on
every disconnect, and a failed file is counted and forgotten.
- Store the queue in `CatalogDb` (v3): table `queue(serial, item_key, state, attempts,
  last_error, from_bulk)` with states `PENDING / FAILED / DONE`.
- On disconnect pause, do not clear. After reconnect and re-listing, map `item_key` to the new
  handle and continue; the `.part` file already resumes from the right offset.
- Retry each file up to 3 times (delays 1 s, 5 s, 15 s), and do not count a failure caused by a
  dropped connection against the file.
- After 3 failures mark `FAILED`, keep it visible (13.12) and re-queueable.
- Optional speed-up: remember handle → key for the session and reuse it after a session-level
  reconnect when the storage's object count and free space are unchanged, verifying filename
  and size with one `GetObjectInfo` before the first use **(verify handles are stable)**.
- Storage: request `WRITE_EXTERNAL_STORAGE` at runtime on API ≤ 28 before the first download;
  check free space (file size × 2, since the `.part` is copied into MediaStore) before each
  file and stop the queue with a clear "Phone storage is full" rather than failing every file.
- Delete-after-download: compare the saved MediaStore entry's size with the camera's before
  deleting.

**13.12 Sync UI: progress, cancel, retry (P0).**
- Replace the thin progress line with a bottom bar that is visible on every connected screen:
  file name, "12 of 40", bytes, **Cancel**. Tapping it opens a queue sheet listing pending,
  active and failed files with per-file error and **Retry failed (n)** / **Clear**.
- Cancel must work mid-file: see 13.16 for chunked transfers; until then cancel takes effect
  at the next file boundary.
- "Download new" shows what it will do: "Download 37 new (412 MB)". When nothing is new, say
  "Everything is already on this phone".
- Completion notification gets an **Open** action that views the newest file.
- Disconnect with an active queue asks for confirmation ("12 downloads will pause").

**13.13 Preview Download button (P0).** The code path does enqueue the file, but from the
user's side the button does nothing: the progress bar and `dl.error` are only drawn in the
grid, which is not composed while the preview is open, and the session is held for the whole
`GetObject` (10–30 s for a NEF over Wi-Fi), during which neighbouring pages only show a
spinner. Confirm the actual failure on the camera with the log from 13.1, then:
- Give the preview its own per-item state: Download → determinate progress ring with cancel →
  "Saved ✓ · Open"; on failure a red message with **Retry**. Derive it from `DownloadState`
  and the queue table for `current.key`.
- Do not override the button text colour; let disabled look disabled, and say why ("Waiting
  for camera…") when the item is not live.
- Queue a preview download with `fromQueue = false` so it never triggers delete-after-download,
  and put it at the front of the queue.
- Ask for `POST_NOTIFICATIONS` once, with a one-line rationale, not on every tap.
- Use `WindowInsets.statusBars` for the top row (it is a fixed 32 dp today and sits under
  tall status bars and cut-outs), and draw a gradient scrim behind the buttons so white text
  stays readable on bright photos.

**13.14 Preview robustness (P0).**
- Make `previewIndex`, `filter`, `remote`, `settings` and the selection `rememberSaveable`
  (store the item key, not the index, so the right photo stays open if the list changes).
  Rotating the phone to look at a landscape photo currently closes the preview.
- Decode with `inSampleSize` computed from `inJustDecodeBounds` so the bitmap is no larger than
  about twice the screen.
- Represent the preview as `Loading / Ready / Failed`; `Failed` shows "No preview available"
  and **Retry**, never a spinner.
- Apply EXIF orientation (already read in `PreviewLoader.readExif`) to the preview, and store
  it in the catalog so the grid thumbnail can be rotated too **(verify thumbnails are not
  already rotated)**.
- Pinch to zoom and double-tap zoom; if the file is already saved, load the full-resolution
  image from MediaStore when zooming past the preview size.
- Videos: show the thumbnail with a play badge and "Download to play", and play the saved file
  with `ACTION_VIEW`.

**13.15 Gallery listing (P1).**
- Draw stale cells dimmed with a small spinner badge while the card is being re-read, and show
  a snackbar ("Still reading the card…") on tap instead of ignoring it.
- Key the thumbnail `produceState` on `(item.key, item.live)` and retry once after a failed
  fetch.
- React to `ObjectAdded` / `ObjectRemoved` / `StoreRemoved` events while the gallery is open
  (one `GetObjectInfo`, insert in place) instead of re-listing the card after every visit to
  Remote. Add pull-to-refresh for a manual full re-read.
- If `operationsSupported` contains `GetObjectPropList (0x9805)`, use it to fetch the listing
  in one transaction **(verify on D5300)**.
- Hold selection in a set (it is a list scanned per cell today), add **Select all** and
  tap-on-date-header to select a day.

**13.16 Chunked transfers and priorities (P1).** A `GetObject` holds the session mutex for the
whole file and cannot be cancelled, so thumbnails, previews and the keep-alive wait behind it.
- Over Wi-Fi download everything with `GetPartialObject` in 1–2 MB ranges (it is already used
  above 32 MB and for resume). Measure the throughput cost on the D5300 first **(verify)**;
  keep single-shot `GetObject` for USB.
- Put a small priority scheduler in front of `PtpSession`: interactive (preview, capture,
  property change) → visible thumbnails → download chunks → listing. This is the queue 5.4
  asked for.
- Pause the download queue while live view is running.

**13.17 Auto-download (P2).** The out-and-about workflow in one switch: Settings → **Download
new photos automatically**. On connect, and on each `ObjectAdded` event, enqueue new files that
match the JPEG/RAW setting. Off by default.

**Section D status.** Implemented, not compiled or tried on a device (the build could not fetch dependencies):
- 13.11: `CatalogDb` v3 `queue` table; `DownloadQueue` keeps entries across disconnects and restarts, maps them to
  new handles from the next card listing (`offerListing`), verifies each handle with one `GetObjectInfo`, retries 3×
  (1 s / 5 s / 15 s, link drops not counted), stops on a full phone, checks free space, requests
  `WRITE_EXTERNAL_STORAGE` on API ≤ 28, and deletes from the card only if the saved size matches. Not done: reusing
  handles across a session-level reconnect.
- 13.12: `ui/SyncBar` (bar + queue sheet with retry/clear/cancel) on Gallery and Remote, "Download N new (size)",
  "Everything is already on this phone", notification **Open**, disconnect confirmation. Cancel works at chunk boundaries.
- 13.13: preview has its own download state (progress ring, cancel, Saved · Open, error + Retry), front-of-queue and
  never deletes from the card, one-time notification rationale, status-bar inset and scrim.
- 13.14: `rememberSaveable` state (by item key), `inSampleSize` decoding, Loading/Ready/Failed, EXIF orientation of the
  preview **(verify the camera's large thumb is not already rotated)**, pinch/double-tap zoom with the saved file used
  when zoomed, video play badge. Not done: storing orientation in the catalog for grid thumbnails.
- 13.15: stale cells dimmed with a spinner and a snackbar on tap, thumbnail retry, `ObjectAdded/Removed/StoreRemoved`
  applied in place (Remote only re-reads the card if no event arrived), pull-to-refresh, `GetObjectPropList` listing
  with fallback **(verify on D5300)**, selection as a set, Select all, tap a date header to select a day.
- 13.16: `PtpPriority` scheduler in `PtpSession` (interactive → thumbnails → downloads → listing), Wi-Fi downloads in
  1 MB `GetPartialObject` ranges **(measure throughput on the D5300)**, queue pauses during live view.
- 13.17: Settings → **Download new photos automatically**.

### E. Smaller UX fixes

**13.18 Gallery top bar (P1).** Four text buttons (Download new, Remote, Settings, Disconnect)
do not fit beside the title on a phone. Keep **Download new** as the one prominent action (an
extended FAB with the count), **Remote** as an icon button, and move Settings and Disconnect
into an overflow menu. Use Material icons with content descriptions throughout instead of text
buttons, including the ✓ badges.

**13.19 Remote screen (P2).**
- Large round shutter button fixed at the bottom, with haptic feedback; AF as a secondary
  button. Show a spinner while `busy` instead of only disabling controls.
- Live view fills the width in portrait and the height in landscape, outside the scrolling
  column, with the settings below or beside it.
- Returning to the gallery adds the new shot through the event path (13.15) instead of a full
  re-list.
- Messages use `errorMessage()` (13.1); "Couldn't focus" clears on the next successful action.

**13.20 Housekeeping (P2).**
- Badge and size strings ("JPEG", "RAW", "VIDEO", `"%.1f MB"`) move to `strings.xml` /
  `Formatter.formatShortFileSize`.
- README still says the app shows a placeholder screen; update the status section.
- Optionally group RAW+JPEG pairs into one cell with a "RAW+JPEG" badge.

**Section E status.** Implemented, not compiled on a camera or device:
- 13.18: gallery top bar is a Remote icon button plus an overflow menu (Settings, Disconnect; Select all while selecting);
  **Download N new (size)** is an extended FAB; Material-style vector icons with content descriptions replace the text
  buttons and ✓ / ▶ glyphs.
- 13.19: round shutter button fixed at the bottom with haptic feedback and a spinner while busy, Autofocus beside it;
  live view sits outside the scrolling settings (full width in portrait, full height in landscape beside the settings);
  "Couldn't focus" clears on the next action. Returning to the gallery already uses the event path (13.15).
- 13.20: badge strings are in `strings.xml`, README status updated. RAW+JPEG pairs (same storage, base name, capture time within 2 s)
  show as one **RAW+JPEG** cell under All and New (`rawJpegPairs`); the cell downloads both files, and the JPEG/RAW/Video filters list files individually.

### Testing additions

Extend the fake camera (11.2) with fault injection: `DEVICE_BUSY` for the next N operations,
a stall of N seconds, a socket reset mid-transfer, a refused handshake. Add to the manual
checklist (11.4):
- Download 50 files, lock the phone, wait: all arrive.
- Switch the camera off mid-download and back on: the queue resumes without a tap.
- Walk out of Wi-Fi range and back: gallery stays on screen, banner clears, no system dialog.
- Open the app on home Wi-Fi (`192.168.1.x`) with the camera off: clear message, no retry loop.
- Rotate the phone in the preview, in Remote and in Settings: nothing closes.
- Preview a NEF and a portrait JPEG: no crash, correct orientation.
- Tap Download in the preview: progress shows, then "Saved"; with the camera off: error and
  Retry.
- Android 8 or 9: the storage permission prompt appears and the file is saved.

**Done when:** a saved camera connects with one tap (or none) and no typing; a 100-file
download with the screen off completes; switching the camera off and on mid-download resumes by
itself; and every checklist item above passes on the D5300.

---

## Phase 14 — Photos selected on the camera ("Select to send to smart device")

**Feasible: yes, on the D5300 generation.** Implemented (14.3, 14.4 without the P2 extras); the
14.5 checks are still open. The opcodes below are not in libgphoto2; they come from the Airnef
source (`mtpdef.py`, `airnefcmd.py`), which downloads camera-selected pictures from Nikon bodies
over the same PTP/IP link this app uses. Nothing here has been tried on the D5300.

**14.1 How the feature works.** On the camera the user marks pictures in *Playback menu → Select
to send to smart device*, or with the *i* button during playback (*Select to send to smart
device/deselect*). Movies cannot be marked. The camera does **not** push anything: it keeps a
*transfer list* of marked object handles, and the app asks for it after connecting. Nikon's WMU
does exactly this and shows "download the selected pictures?" on connect. So "started from the
camera" means: mark on the camera, switch Wi-Fi on, and the app (with auto-connect, 13.3) pulls
the marked pictures without a tap on the phone.

**14.2 Protocol.**

| Code | Name | Use |
|---|---|---|
| `0x9408` | GetTransferList | No params, data-in: `u32 count` + `count × u32` object handles (same layout as `GetObjectHandles`) |
| `0x9409` | NotifyFileAcquisitionStart | 1 param: handle, no data. Send before downloading a listed object |
| `0x940A` | NotifyFileAcquisitionEnd | 1 param: handle, no data. Send after the file is saved; **this removes the mark on the camera** |
| `0x9407` | SetTransferListLock | Not needed by Airnef; params unknown. Leave unused |
| `0xA205` | NoTransferList (response) | Nothing is marked. Normal, not an error |

- Some Nikon bodies support `0x9408` without listing it in `operationsSupported`, so do not gate
  on `DeviceInfo.supports()`: try it once per session and remember a refusal.
- Treat **every** non-OK response as "no list" (`0xA205`, `0x2005` OperationNotSupported; the
  WU-1a adapter answers `0xA081`). Only a transport error is a real failure.
- Between Start and End, download as usual (`GetPartialObject` ranges or `GetObject`).

**14.3 `:ptp` changes.**
- `PtpCodes.kt`: `NIKON_GET_TRANSFER_LIST`, `NIKON_NOTIFY_FILE_ACQUISITION_START`,
  `NIKON_NOTIFY_FILE_ACQUISITION_END`, `ResponseCode.NIKON_NO_TRANSFER_LIST`.
- `NikonCamera.getTransferList(): List<Long>` returns the handles, or an empty list on any
  `PtpResponseException`. Add `0x9408` to `PtpSession.IDEMPOTENT_READS` so `DEVICE_BUSY` is retried.
- `NikonCamera.notifyAcquisitionStart(handle)` / `notifyAcquisitionEnd(handle)`.
- Unit tests with the scripted transport: a list of handles, `0xA205`, `0x2005`, and an empty list.

**14.4 `:app` changes.**
- **Fetch early.** In `GalleryViewModel.load`, before the card listing, call `getTransferList()`.
  Resolve each handle with `CardBrowser.item(handle)` (one `GetObjectInfo` each; skip folders and
  failures), pass the items to `queue.offerListing(c, items, false)` and enqueue them. Downloads
  then start at once instead of waiting for a long per-object listing.
- **Queue.** Add `fromCamera` to `DownloadQueue.Task` and the `queue` table (`CatalogDb` v4,
  column `from_camera`). Enqueue camera-selected items at the front. In `process`, for a
  `fromCamera` task send Start before the transfer (again on every retry or resume) and End after
  `finishSaved`, including the "already saved, skipping" path so the mark is cleared instead of
  coming back on every connect. A failed Start/End is logged and never fails the download.
- **Rules for camera-selected files.** They ignore the JPEG/RAW/both setting (the user picked
  them explicitly; Airnef does the same) and never trigger delete-after-download. Keep
  `DOWNLOAD` priority so thumbnails stay responsive.
- **When to check.** On every connect and reconnect, and on pull-to-refresh. Whether marks made
  while the app is connected raise an event is unknown; if not, also check in the existing 30 s
  gallery status poll **(verify)**.
- **Setting.** Settings → **Download photos selected on the camera**, on by default (the user
  already chose on the camera). It is independent of auto-download (13.17); with both on, enqueue
  the camera-selected files first.
- **UI.** `SyncBar` says "Downloading 5 photos selected on the camera". Optional (P2, not done): a small
  "send" badge on marked cells and a "Selected on camera" filter; with the setting off, a
  snackbar "5 photos are selected on the camera · **Download**" replaces WMU's dialog.
- **Background.** The foreground service and background grace (13.7) already keep the session
  alive while the queue is non-empty, so nothing new is needed for screen-off transfers.

**14.5 Verify on the D5300.**
- `0x9408` is accepted over Wi-Fi (and over USB), and what it answers with nothing marked. Log
  the response code and `0x9408 in operationsSupported`.
- With RAW+JPEG, whether the list holds the JPEG, the NEF or both. WMU only ever fetched JPEGs.
- End really clears the mark, and whether a download works without Start/End at all.
- Whether a Start with no End (download cancelled or failed for good) leaves the camera in a "sending" state,
  and whether End is accepted for a file that had no Start (marked file already on the phone).
- Whether marking a picture while connected shows up without reconnecting, and whether the
  camera's playback menu is usable during a PTP/IP session.
- Handles from the list match those from `GetObjectHandles` in the same session.

**14.6 Not covered.**
- **"All images".** No such entry was found in the D5300 manual. If a body offers one
  and it only marks every picture, it fills the same transfer list and needs no extra code;
  "Download N new" already does the same from the phone.
- **SnapBridge bodies** (D3400, D5600, D7500, D850, Z series): *Select to send* and *Send to smart
  device (auto)* travel over a paired Bluetooth LE link and the camera only opens Wi-Fi when
  SnapBridge asks for it. That needs BLE pairing and is a separate project.
- WMU's reduced-size download (`GetSpecificSizeObject 0x940B`); 6.5's downscaling covers it.

**Manual checklist additions (11.4):** mark 3 pictures, connect: exactly those arrive and the
marks are gone; mark nothing: no error and no log noise; switch the camera off mid-transfer and
back on: the rest arrive and only saved files lose their mark; mark a picture that is already on
the phone: it is skipped and unmarked.

**Done when:** marking pictures on the D5300 and switching its Wi-Fi on gets them onto the phone
with no tap in the app, and the marks are cleared afterwards.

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
device ready, `0x9201`/`0x9202`/`0x9203` live view start/end/image, `0x9431` partial object 64-bit,
`0x9408` transfer list, `0x9409`/`0x940A` file acquisition start/end (Phase 14).

### Response codes worth handling
`0x2001` OK, `0x2019` DeviceBusy (retry after a short delay), `0x2003` SessionNotOpen
(reconnect), `0x2009` InvalidObjectHandle (refresh listing), `0x2010` NoThumbnail (show
placeholder), `0x2005` OperationNotSupported (hide feature), `0xA205` Nikon NoTransferList
(nothing selected on the camera).

---

## Appendix B — Useful references

- **libgphoto2** `camlibs/ptp2/` (`ptp.h`, `ptpip.c`, `library.c`): the most complete public
  record of Nikon opcodes, properties, and per-model quirks. It's LGPL, so read it for protocol facts and
  write your own Kotlin implementation.
- **Airnef** (`mtpdef.py`, `airnefcmd.py`): Nikon Wi-Fi opcodes missing from libgphoto2, including the
  transfer list used in Phase 14. GPL-3.0.
- **Wireshark** PTP/IP dissector, for inspecting captured traffic.
- **PCAPdroid** (F-Droid), for on-device packet capture without root.
- CIPA DC-005 (PTP/IP) and ISO 15740 (PTP) standards.
- Android docs: *Connect to a Wi-Fi network without internet* (`WifiNetworkSpecifier`),
  *USB host overview*, *MediaStore*, *Foreground service types*.
- F-Droid docs: *Inclusion Policy*, *Build Metadata Reference*, *Reproducible Builds*.
