# Studio Camera (Android) + Studio Recorder (Windows)

A Screen Studio-style recording setup for Windows with your Android phone as the camera:

- **`app/` – Studio Camera (Android APK)**: turns the phone into a high-quality camera for the PC (live H.264 preview over USB/Wi-Fi + full-quality local recording that is transferred to the PC afterwards).
- **`desktop/` – Studio Recorder (Windows, Electron)**: records your screen or a single window (e.g. PowerPoint, Chrome) with system audio + microphone, captures cursor movement and clicks, and gives you a Screen Studio-like editor: automatic zoom on clicks, smooth spring-animated cursor, click ripples, gradient/image backgrounds with padding, rounded corners and shadow, phone/webcam camera bubble (circle/rounded/square), trimming, aspect presets (16:9, 9:16, 1:1, 4:3) and MP4 export up to 4K60.

## Studio Recorder (desktop) – quick start

```powershell
cd desktop
npm install
npm start          # build + run
npm test           # protocol + editor logic tests
npm run dist       # Windows installer + portable .exe in desktop/release/
```

Using it:
1. Install the APK on the phone, enable USB debugging, plug it in and accept the prompt. Studio Recorder runs `adb reverse` automatically (adb is bundled) and the phone app auto-connects over USB. For Wi-Fi, scan the QR code shown in the Camera card.
2. Pick **Entire screen** or a **Window**, choose camera (Phone / Webcam / None), microphone and system audio, then **Start recording**. A floating bar (hidden from the recording) shows the timer with pause / discard / stop; `Ctrl+Shift+2` also stops.
3. The editor opens automatically. Zooms are pre-generated from your clicks; drag/resize them on the Zoom track, double-click the track or press `Z` to add one, `Delete` to remove. `Space` plays, `Ctrl+Z` / `Ctrl+Shift+Z` undo/redo. Projects auto-save to `Documents\Studio Recorder`.
4. With **Record full quality on phone** on, the phone records its own 1080p/4K original and transfers it (resumable, CRC + SHA-256 checked) after you stop; the editor switches the camera bubble to that HQ file automatically.

Desktop architecture (`desktop/src`):
- `main/` – Electron main: `phoneServer.ts` (TCP server implementing the protocol below, clock sync, HQ transfer), `adb.ts` (auto `adb reverse`), `cursorTracker.ts` (Win32 cursor position/shape/clicks at 120 Hz via koffi), `main.ts` (windows, HUD, IPC, `studio-media://` range-capable file protocol).
- `renderer/recorder/` – capture UI and `RecordingSession.ts` (getDisplayMedia with the system cursor hidden + mic/system-audio mix, encoded to MP4 with WebCodecs via mediabunny).
- `renderer/phone/PhoneVideo.ts` – WebCodecs H.264 decoder for the live phone stream.
- `renderer/editor/` – `motion.ts` (spring-simulated cursor + zoom camera, precomputed so preview and export match exactly), `compositor.ts` (frame renderer), `exporter.ts` (frame-accurate MP4 export), `EditorView.tsx` / `Timeline.tsx`.

Known limitations: if you pause a recording, the phone's HQ original keeps recording through the pause, so use the sync nudge slider (or the live camera track) for paused takes. Motion blur is a lightweight approximation, not true per-pixel shutter blur.

---

# Studio Camera (Android)

**Studio Camera** turns any Android phone (Android 8.0 / API 26 and newer, across any manufacturer) into a synchronized external camera source for the **Studio Recorder** Windows application.

---

## 1. Opening & Building the Project

### Requirements
- **Android Studio** Ladybug / Meerkat or newer (JDK 17+)
- **Android SDK** Platform 35 (`compileSdk = 35`, `minSdk = 26`, `targetSdk = 35`)
- Gradle Wrapper 8.13 is included (`gradlew`, `gradlew.bat`, `gradle/wrapper/`).
- **JDK 17 or 21 for CLI builds.** Gradle 8.13 cannot run unit tests on JDK 24. Example:
  `$env:JAVA_HOME="C:\Program Files\Microsoft\jdk-21.0.13.103-hotspot"` before running `gradlew.bat`.

### Steps
1. Open **Android Studio** -> **Open** -> select `C:\Users\ak232\Documents\Screen Studio`.
2. Let Gradle sync download dependencies declared in `gradle/libs.versions.toml`.
3. Connect an Android device (API 26+) or start an emulator and click **Run**, or build via CLI:
   ```powershell
   .\gradlew.bat assembleDebug
   .\gradlew.bat testDebugUnitTest
   ```
4. Release builds enable R8 minification & resource shrinking using `app/proguard-rules.pro`.

---

## 2. Package Architecture (`com.studio.camera`)

- `ui/`: Jetpack Compose (Material 3) screens, ViewModels (`StateFlow`), and Navigation Compose:
  - `dashboard/` — Live camera preview, lens/resolution/FPS/codec/bitrate/stabilization selectors, Auto Best mode, battery/thermal/storage/connection telemetry, warnings, record & live stream controls.
  - `camera/` — `CameraPreviewSurface` (tap-to-focus + pinch-to-zoom), `GridOverlay`, `ManualControlsSheet` (capability-gated ISO, shutter, manual focus, EV, AE/AF lock, WB/Kelvin, torch, zoom), and `CapabilityReportScreen` (JSON & text export).
  - `connection/` — USB (`127.0.0.1:8765`) & Wi-Fi controls, `UsbDiagnosticsCard`, and offline ZXing `QrScannerScreen`.
  - `recordings/` — `RecordingsScreen` with thumbnails, requested vs. actual video metadata, in-app `VideoPlayerDialog`, share via `FileProvider`, chunked "Send to PC", storage usage, and cleanup suggestions.
  - `settings/` — Quality defaults, connection preference, preview resolution, codec preference, storage path, keep-screen-on, auto-delete after transfer, mic sync track, thermal protection, theme.
  - `onboarding/` — Permissions (Camera, Mic, Notifications, Battery Optimization exemption), generic OEM background/autostart guide (`OemAutostartGuideDialog`), USB/Wi-Fi setup help.
- `camera/`: `CapabilityInspector`, `CameraCapabilities`, `CameraSettings` (`AutoBestResolver`), `ManualControls`, `CameraController` (CameraX + Camera2 interop + fallback ladder).
- `recording/`: `VideoEncoder` (hardware-first `MediaCodec` H.264/HEVC), `RecordingStorage`, `RecordingController` (CameraX `Recorder` + `MediaMuxer` fallback).
- `transport/`: `Protocol` (single source of truth via `kotlinx.serialization`), `TransportManager` (shared TCP framing + exponential backoff reconnect), `UsbTransport`, `WifiTransport`, `StreamController` (adaptive bitrate + file transfer).
- `sync/`: `SyncController` (NTP-style `SYNC_PING`/`SYNC_PONG` over `elapsedRealtimeNanos`).
- `service/`: `CameraForegroundService` (`LifecycleService` with `camera|microphone` foreground service types, WakeLock, persistent notification + Stop action).
- `storage/`: `SettingsRepository` (DataStore), `SessionModels` (`session.json`).
- `util/`: `BatteryMonitor`, `ThermalMonitor`, `PermissionHelper`, `OemHelper`, `MediaMetadataInspector`.

---

## 3. Connections: USB & Wi-Fi

### USB Mode (`adb reverse`)
1. On Windows, Studio Recorder runs:
   ```powershell
   adb reverse tcp:8765 tcp:8765
   ```
2. On the phone, open the **Connect** tab -> check **USB Connection Diagnostics** (verifies USB cable attached, USB debugging enabled, and `127.0.0.1:8765` reachable) -> tap **Connect over USB**.

### Wi-Fi Mode (Local Network TCP, No Cloud)
1. Studio Recorder on Windows displays a QR code containing either JSON:
   ```json
   {
     "host": "192.168.1.42",
     "port": 8765,
     "token": "pair-9f2a1c",
     "sessionId": "studio-20261201-01"
   }
   ```
   or URI: `studiocamera://pair?host=192.168.1.42&port=8765&token=pair-9f2a1c&sessionId=studio-20261201-01`.
2. In Studio Camera -> **Connect** -> tap **Scan QR Code** (uses CameraX + offline ZXing, no Google Play Services required) or enter IP/Port/Token/Session ID manually.
3. On unexpected disconnection, `TransportManager` automatically reconnects with exponential backoff (`1s -> 2s -> 4s -> 5s` cap).

---

## 4. Wire Protocol Specification (for Studio Recorder on Windows)

All messages travel over a single TCP stream (`127.0.0.1:8765` over USB or `<PC_IP>:<PORT>` over Wi-Fi) using big-endian network byte order. Every packet begins with a **1-byte channel discriminator**:

| Channel Byte | Name | Purpose |
|---|---|---|
| `0x01` | `CHANNEL_CONTROL` | Length-prefixed UTF-8 JSON control messages |
| `0x02` | `CHANNEL_MEDIA` | Binary live preview H.264 / HEVC video frames |
| `0x03` | `CHANNEL_FILE` | Binary MP4 file transfer chunks |

### 4.1 Control Channel (`0x01`) Framing
```
+------------+--------------------+-----------------------------+
| 1 byte     | 4 bytes (int32 BE) | N bytes (UTF-8 JSON)        |
| 0x01       | payloadLength      | ControlMessage JSON         |
+------------+--------------------+-----------------------------+
```

Every `ControlMessage` carries `type`, `sessionId`, `pairingToken`, `timestampNs` (monotonic nanoseconds from `SystemClock.elapsedRealtimeNanos()`), and optional `payload`.

#### Control Message JSON Examples

**1. `DEVICE_CONNECTED` (Phone -> PC)**
```json
{
  "type": "DEVICE_CONNECTED",
  "sessionId": "studio-01",
  "pairingToken": "pair-9f2a1c",
  "timestampNs": 4829103847123,
  "payload": {
    "protocolVersion": 1,
    "manufacturer": "Samsung",
    "model": "SM-S928B",
    "deviceName": "e3q",
    "androidVersion": "15",
    "sdkInt": 35,
    "transportType": "USB",
    "appVersion": "1.0.0"
  }
}
```

**2. `GET_CAPABILITIES` (PC -> Phone) & `CAPABILITIES` (Phone -> PC)**
```json
{
  "type": "GET_CAPABILITIES",
  "sessionId": "studio-01",
  "pairingToken": "pair-9f2a1c",
  "timestampNs": 4829104000000
}
```
Phone responds with `type: "CAPABILITIES"` and `payload` containing the full `DeviceCapabilities` JSON (same structure exported by the Capability Report screen: `cameras[]` with `cameraId`, `facing`, `hardwareLevel`, `supportedVideoSizes`, `supportedFpsRanges`, `cameraXQualities`, `stabilizationModes`, `supportsDualStream`, `manualControls`, and `encoders[]`).

**3. `SET_CAMERA_SETTINGS` (PC -> Phone)**
```json
{
  "type": "SET_CAMERA_SETTINGS",
  "sessionId": "studio-01",
  "pairingToken": "pair-9f2a1c",
  "timestampNs": 4829105000000,
  "payload": {
    "cameraId": "0",
    "width": 3840,
    "height": 2160,
    "fps": 30,
    "codec": "HEVC",
    "bitrateBps": 28000000,
    "previewWidth": 1280,
    "previewHeight": 720,
    "previewFps": 30,
    "stabilizationEnabled": true,
    "zoomRatio": 1.0,
    "exposureCompensationIndex": 0,
    "aeLock": false,
    "afLock": false,
    "iso": 200,
    "shutterSpeedNs": 16666666,
    "whiteBalanceMode": "DAYLIGHT",
    "gridMode": "THIRDS"
  }
}
```
All fields in `SET_CAMERA_SETTINGS` are optional; omitted fields stay unchanged.

**4. `CAMERA_PREVIEW_START` & `CAMERA_PREVIEW_STOP` (PC -> Phone)**
```json
{
  "type": "CAMERA_PREVIEW_START",
  "sessionId": "studio-01",
  "pairingToken": "pair-9f2a1c",
  "timestampNs": 4829106000000,
  "payload": {
    "width": 1280,
    "height": 720,
    "fps": 30,
    "codec": "H264",
    "bitrateBps": 3000000
  }
}
```
`CAMERA_PREVIEW_STOP` carries no payload.

**5. `START_RECORDING` (PC -> Phone) -> `RECORDING_STARTED` (Phone -> PC)**
```json
{
  "type": "START_RECORDING",
  "sessionId": "studio-01",
  "pairingToken": "pair-9f2a1c",
  "timestampNs": 4829107000000,
  "payload": {
    "recordingSessionId": "SESSION_20261201_001",
    "includeMicSyncTrack": false
  }
}
```
```json
{
  "type": "RECORDING_STARTED",
  "sessionId": "studio-01",
  "pairingToken": "pair-9f2a1c",
  "timestampNs": 4829108500000,
  "payload": {
    "recordingSessionId": "SESSION_20261201_001",
    "cameraId": "0",
    "width": 3840,
    "height": 2160,
    "fps": 30,
    "codec": "H.264",
    "bitrateBps": 38000000,
    "streamMode": "DUAL_STREAM",
    "startMonotonicNs": 4829108200000,
    "startWallClockMs": 1796140000000,
    "clockOffsetNs": 1420500,
    "rttMs": 2.41
  }
}
```

**6. `STOP_RECORDING` (PC -> Phone) -> `FILE_READY` (Phone -> PC)**
```json
{
  "type": "FILE_READY",
  "sessionId": "studio-01",
  "pairingToken": "pair-9f2a1c",
  "timestampNs": 4839109000000,
  "payload": {
    "recordingSessionId": "SESSION_20261201_001",
    "fileName": "phone-camera-original.mp4",
    "relativePath": "Studio/SESSION_20261201_001/phone-camera-original.mp4",
    "fileSizeBytes": 48291024,
    "durationMs": 10020,
    "requestedWidth": 3840,
    "requestedHeight": 2160,
    "requestedFps": 30,
    "actualWidth": 3840,
    "actualHeight": 2160,
    "actualFps": 29.97,
    "codec": "H.264",
    "bitrateBps": 38000000,
    "sha256": "9f86d081884c7d659a2feaa0c55ad015...",
    "clockOffsetNs": 1418000,
    "rttMs": 2.35
  }
}
```

**7. `TRANSFER_FILE` (PC -> Phone) -> `FILE_TRANSFER_PROGRESS` / `FILE_TRANSFER_COMPLETE` (Phone -> PC)**
```json
{
  "type": "TRANSFER_FILE",
  "sessionId": "studio-01",
  "pairingToken": "pair-9f2a1c",
  "timestampNs": 4839110000000,
  "payload": {
    "recordingSessionId": "SESSION_20261201_001",
    "transferId": "tx-001",
    "resumeOffsetBytes": 0,
    "chunkSizeBytes": 65536
  }
}
```
```json
{
  "type": "FILE_TRANSFER_COMPLETE",
  "sessionId": "studio-01",
  "pairingToken": "pair-9f2a1c",
  "timestampNs": 4845110000000,
  "payload": {
    "transferId": "tx-001",
    "recordingSessionId": "SESSION_20261201_001",
    "fileName": "phone-camera-original.mp4",
    "totalBytes": 48291024,
    "sha256": "9f86d081884c7d659a2feaa0c55ad015...",
    "success": true
  }
}
```

**8. `DEVICE_STATUS`, `DEVICE_ERROR`, `HEARTBEAT`, `SYNC_PING`, `SYNC_PONG`**
```json
{
  "type": "DEVICE_STATUS",
  "sessionId": "studio-01",
  "pairingToken": "pair-9f2a1c",
  "timestampNs": 4840000000000,
  "payload": {
    "batteryPercent": 82,
    "isCharging": true,
    "batteryTempC": 34.5,
    "thermalStatus": "Nominal",
    "thermalSeverity": 0,
    "storageFreeBytes": 42949672960,
    "storageTotalBytes": 128849018880,
    "isPreviewStreaming": true,
    "isRecording": true,
    "activeStreamMode": "DUAL_STREAM",
    "activeCameraId": "0",
    "streamBitrateBps": 2800000,
    "clockOffsetNs": 1418000,
    "rttMs": 2.35,
    "previewWidth": 1280,
    "previewHeight": 720,
    "previewRotationDegrees": 90
  }
}
```
```json
{
  "type": "SYNC_PING",
  "sessionId": "studio-01",
  "pairingToken": "pair-9f2a1c",
  "timestampNs": 4840100000000,
  "payload": {
    "pingId": "a1b2c3d4",
    "clientSendMonoNs": 4840100000000
  }
}
```
PC replies immediately with `SYNC_PONG` echoing `pingId`, `clientSendMonoNs`, plus `serverReceiveNs` and `serverSendNs`.

#### PC-side obligations
- **Send a packet at least every 15 s** (e.g. `HEARTBEAT` every 4 s). The phone's socket read timeout is 15 s; silence is treated as a dead link and triggers reconnect.
- Unknown or malformed control messages are ignored by the phone (they no longer drop the connection), so new message types can be added safely.
- Live stream frame size always equals the camera's actual ImageAnalysis resolution (reported in `DEVICE_STATUS.previewWidth/Height`). `CAMERA_PREVIEW_START.width/height` changes the requested size and re-binds the camera; the PC should read the real size from SPS / `DEVICE_STATUS`.
- Camera-setting changes received while a recording is running are deferred until it stops (`DEVICE_ERROR` code `SETTINGS_DEFERRED`).
- Other `DEVICE_ERROR` codes: `CAPABILITIES_NOT_READY`, `STREAM_UNAVAILABLE` (camera not bound or Record-Only fallback), `ENCODER_START_FAILED`, `RECORDING_ENCODER_FAILED`.

### 4.2 Media Channel (`0x02`) Binary Frame Header (16 bytes + payload)
```
Offset  Size  Field        Description
0       1     channel      0x02 (CHANNEL_MEDIA)
1       1     frameType    0x01 = H.264 (Annex-B), 0x02 = HEVC (Annex-B)
2       1     flags        Bitmask: 0x01 = KEYFRAME (IDR), 0x02 = CODEC_CONFIG (SPS/PPS/VPS), 0x04 = EOS
3       1     rotation     Clockwise quarter turns (0..3) the PC must apply to show the frame upright
4       8     ptsUs        int64 BE monotonic microseconds (SystemClock.elapsedRealtimeNanos() / 1000)
12      4     payloadSize  int32 BE byte length of H.264/HEVC NAL data
16      N     payload      Raw Annex-B NAL unit bytes
```

### 4.3 File Transfer Channel (`0x03`) Binary Chunk Header
```
Offset  Size  Field           Description
0       1     channel         0x03 (CHANNEL_FILE)
1       4     transferIdLen   int32 BE UTF-8 length
5       L     transferId      UTF-8 transfer identifier
5+L     8     offsetBytes     int64 BE byte offset in MP4 file (supports resume)
13+L    8     totalBytes      int64 BE total MP4 file size
21+L    4     crc32           int32 BE CRC-32 checksum of chunk payload
25+L    4     chunkSize       int32 BE byte length of this chunk
29+L    C     data            Raw MP4 file bytes
```

---

## 5. Clock Synchronization & Fallback Ladder

- **Sync**: `SyncController` uses `SystemClock.elapsedRealtimeNanos()` as the monotonic base. Every 15 seconds (and on connect), it sends a burst of `SYNC_PING` messages, computes `rtt = (t4 - t1) - (t3 - t2)` and `offset = ((t2 - t1) + (t3 - t4)) / 2`, selects the lowest-RTT sample, and stores `clockOffsetNs` and `rttMs` in `session.json`.
- **Fallback Ladder (`CameraController`)**: If binding fails for a configuration on any phone:
  1. Attempt Dual-Stream (`Preview + VideoCapture + ImageAnalysis`) at requested resolution/FPS/codec.
  2. Step down FPS (`60 -> 30 -> 24`).
  3. Step down resolution (`4K -> 1080p -> 720p`).
  4. Switch codec (`HEVC -> H.264`).
  5. Switch Dual-Stream to Single-Stream (`MediaCodec + MediaMuxer` shared 2-surface stream, then Record-Only or Stream-Only) and surface a visible banner + `DEVICE_ERROR` notice explaining what was chosen and why.

---

## 6. Assumptions Made

1. **Single Multiplexed TCP Socket**: Rather than opening separate TCP ports for control, media, and file transfer, all three share a single TCP socket via a 1-byte channel prefix (`0x01`/`0x02`/`0x03`). This guarantees compatibility with `adb reverse tcp:8765 tcp:8765` and single-port Wi-Fi LAN pairing without firewall issues.
2. **Offline QR Scanner without Play Services**: QR scanning uses CameraX `ImageAnalysis` + `com.google.zxing:core` instead of Google Play Services ML Kit so QR pairing works identically on de-Googled / non-GMS / regional ROMs.
3. **Storage Location**: Local originals are stored under app-managed external storage (`Android/data/com.studio.camera/files/Studio/SESSION_YYYYMMDD_NNN/phone-camera-original.mp4` or `.../Movies/Studio/...`) so Android 8.0–15 requires zero legacy external storage permissions and works reliably from a foreground service. Recordings can be exported/shared via `FileProvider`.
4. **USB Debugging Detection**: `UsbTransport` checks `Settings.Global.ADB_ENABLED` and `BatteryManager.BATTERY_PLUGGED_USB` alongside an active TCP connect probe to `127.0.0.1:8765`, which works on stock Android without root or privileged permissions.
5. **Dual-Stream YUV Encoding**: The live preview stream is fed via CameraX `ImageAnalysis` (`YUV_420_888`) into `MediaCodec` rather than a second `PRIV` surface so `FULL`/`LEVEL_3` devices stay within their guaranteed 3-stream `PRIV + PRIV + YUV` surface budget and `MediaCodec` PTS stamps directly use `elapsedRealtimeNanos()`.
