# Temi Inspector — User Manual

> **Made by Alex Hernandez**  
> Android application for the **Temi** robot (`com.robotemi:sdk:1.139.0`) designed for visual inspection, photo dataset collection, and MP4 video recording with IMU telemetry, ambient light (Lux) sensing, live Temi waypoint discovery, and custom route execution.

![Temi Inspector main view](docs/images/modo_patrulla_waypoints.jpg)

---

## Table of Contents

1. [Overview](#overview)
2. [Interface Layout](#interface-layout)
3. [Session & Save Folder](#session--save-folder)
4. [Patrol Mode (Waypoints & Route Builder)](#patrol-mode-waypoints--route-builder)
5. [Photo Mode](#photo-mode)
6. [Video Mode](#video-mode)
7. [Generated Files & Metadata](#generated-files--metadata)
8. [Local HTTP Control API (LAN :8088)](#local-http-control-api-lan-8088)
9. [Build & Installation](#build--installation)
10. [Troubleshooting](#troubleshooting)

---

## Overview

**Temi Inspector** runs a foreground service (`InspectionForegroundService`) that keeps Camera2 capture, IMU/light sensors, and the local HTTP control server active even if Temi switches to another screen while navigating autonomously.

Key features:
- **Three operating modes:** `Patrol`, `Photo`, and `Video`.
- **Configurable save folder:** supports Android's system folder picker (SAF) plus a built-in fallback picker for kiosk Temi ROMs.
- **Live Temi waypoint discovery:** automatically reads `Robot.getLocations()` and lets you add manual waypoints.
- **Custom Route Builder (`Route`):** assemble ordered multi-stop routes from available waypoints, reorder stops (`↑` / `↓`), save/load reusable routes, and choose what action to perform at each stop.
- **On-device storage:** saves JPEG images, MP4 videos, and CSV metadata logs (`metadata.csv` and `videos_metadata.csv`) directly to the selected folder.

---

## Interface Layout

The UI uses a split landscape layout optimized for Temi's screen, with bottom clearance for the system navigation bar:

### Left Pane (Camera Monitor & Telemetry)
- **Top header:**
  - **Temi Inspector** title and **Made by Alex Hernandez** credit.
  - **SDK badge:** `TEMI PRO` (green) when the robot SDK is active, or `NO SDK` (amber) when running without the Temi service (e.g., on a test tablet).
  - **Camera badge:** `CAM OK` (green) when Camera2 is open and ready, or `CAM OFF` (amber).
  - **Recording badge:** `● REC MM:SS` (red), visible only while video recording is active.
- **Live camera preview (`SurfaceView`):**
  - Top-left pill showing the active mode (`MODE: PATROL`, `MODE: PHOTO`, or `MODE: VIDEO`).
  - Bottom-right pill showing exposure/white-balance state (`AE/AWB AUTO` or `AE/AWB LOCKED`).
- **Telemetry tiles:**
  - **WAYPOINT:** currently selected or active waypoint.
  - **IMU / YAW:** relative yaw angle from the zeroed IMU reference and motion state (`MOV` while moving, or stillness duration in seconds).
  - **LUX:** ambient illuminance reading from the onboard light sensor (`lx`).
  - **CAPTURES:** session capture counters (`<Photos>P / <Videos>V`).
- **Bottom status bar:** shows the latest status/error message alongside the device's local IP and HTTP port (`<IP>:8088`).

### Right Pane (Mode Selector & Controls)
- **Pinned 3-mode toggle bar:** `Patrol` | `Photo` | `Video`.
- **Shared `Session & Save Folder` card:** shared across all three modes.
- **Mode-specific control cards:** dynamically swap based on the selected mode.

---

## Session & Save Folder

Located at the top of the right pane:

1. **Session name (`Session name`):**  
   Defines the subfolder name where photos, videos, and CSV logs for the current run are saved. If left blank when starting a capture, a timestamped name (`session_yyyyMMdd_HHmmss`) is generated automatically.
2. **Lux (`Lux (auto)`):**  
   Optional manual illuminance override (e.g., from an external lux meter). If left empty, the onboard light sensor reading (`lux_sensor`) is logged automatically.
3. **Save folder (`Choose folder`):**
   - Tap **Choose folder** to open Android's Storage Access Framework (`OpenDocumentTree`) picker and grant persistent write access to any internal or external folder.
   - **Built-in fallback for Temi kiosk ROMs:** if the system file picker is unavailable on the device, or if you **long-press** **Choose folder**, a built-in dialog opens with quick presets:
     - `Default (Pictures/temi_datasets)`
     - `Videos (Movies/temi_videos)`
     - `DCIM (DCIM/TemiInspector)`
     - `Enter custom subfolder...`
   - Whenever a custom folder is active, a **Default** button appears to quickly revert to `Pictures/temi_datasets`.

---

## Patrol Mode (Waypoints & Route Builder)

**Patrol** mode displays available map waypoints, lets you build an ordered route, and drives Temi autonomously across every stop.

![Patrol Mode — Available Waypoints and Route Builder](docs/images/modo_patrulla_waypoints.jpg)

### 1. Available Waypoints
- Automatically lists locations saved on Temi's current map (e.g., `+ home base`, `+ wp1`, `+ wp2`, ...).
- **Refresh:** re-queries `robot.locations` from the Temi SDK after adding or renaming map locations.
- **+ WP:** manually adds a waypoint name to the local list.
- **Tap any chip (`+ wp1`):** appends that waypoint to the end of the current **Route** (you can add the same waypoint multiple times if needed).

### 2. Route Builder (`Route`)
- **All:** populates the route with all available waypoints in one tap.
- **Clear:** removes all stops from the current route.
- **Per-stop controls:** each numbered row includes:
  - `↑` / `↓`: move the stop up or down in the sequence.
  - `✕`: remove the stop from the route.
  - During an active patrol, the current target stop is highlighted with an **`ACTIVE`** badge.
- **Save route:** saves the current stop sequence under a custom name (e.g., `Ground_Floor`) for reuse.
- **Load route:** opens saved routes to load or delete them.

### 3. Patrol Execution

![Patrol Mode — Patrol Execution](docs/images/modo_patrulla_ejecucion.jpg)

In the **Patrol Execution** card:
1. **STOP ACTION:** choose what Temi does along the route:
   - `Take photos at each stop (3 photos)`: waits **2.0 s** for stabilization at each waypoint and captures a 3-photo burst (400 ms apart) before advancing to the next stop.
   - `Record continuous video during route`: starts recording an MP4 file when patrol starts, pauses 1.5 s at each stop, and automatically stops and saves the video when all loops finish.
   - `Navigate route only`: visits each stop in order without capturing photos or video.
2. **Loops:** number of full route repetitions (default `1`).
3. **Start Patrol / Stop Patrol:**  
   - Tapping **Start Patrol** verifies that every stop in the route exists on Temi's map and dispatches the robot to the first stop.
   - Tap **Stop Patrol** at any time to halt movement (`stopMovement()`) and finalize any active patrol video recording.

---

## Photo Mode

**Photo** mode is designed for single captures, pose calibration, per-waypoint bursts, and interval-based continuous sampling.

![Photo Mode](docs/images/modo_foto.jpg)

### Photo Capture
- **Waypoint dropdown:** selects the active waypoint label and pose reference.
- **Go to WP:** sends Temi directly to the selected waypoint.
- **Pose:** opens a calibration dialog to edit `X (m)`, `Y (m)`, and `θ (°)` for the selected waypoint (used as fallback when SLAM telemetry is unavailable).
- **Take Photo:** captures a single JPEG frame (`1920×1080` or closest supported sensor size) and appends its row to `metadata.csv`.
- **Current WP Burst (2.0 s + 3 photos):** waits 2.0 s for stabilization and captures 3 consecutive photos (400 ms spacing) tagged with the active waypoint.
- **Lock AE/AWB:** locks exposure and white balance on Camera2 (when supported by hardware; on UVC cameras reporting `aeLockAvailable=false`, the lock flag is recorded in `metadata.csv` and constant lighting is recommended).
- **Zero IMU Yaw:** resets the IMU yaw reference to `0.0°`.

### Continuous Interval Capture
- **Interval (ms):** capture period between `150` ms and `5000` ms (default `500` ms ≈ 2 FPS).
- **Start Continuous / Stop Continuous:** captures frames continuously at the configured interval while moving or driving the robot.

---

## Video Mode

**Video** mode records MP4 video directly from Temi's camera with selectable resolution and optional microphone audio.

![Video Mode](docs/images/modo_video.jpg)

### Video Recording (MP4)
- **VIDEO QUALITY:**
  - `1080p HD` (up to `1920×1080` @ 30 fps, ~8 Mbps H.264).
  - `720p` (up to `1280×720` @ 30 fps, ~4.5 Mbps H.264).
- **Record audio (microphone):** disabled by default. Enabling it requests `RECORD_AUDIO` permission and adds an AAC audio track (`44.1 kHz`, `128 kbps`) to the MP4.
- **Live timer (`00:00`):** displays elapsed recording time and turns red along with the header `● REC` badge while recording.
- **Record Video / Stop Recording:** starts and finalizes `.mp4` recording in the active save folder and session subfolder.
- **Lock AE/AWB** and **Zero IMU Yaw:** also available right below the record button.

> **Note:** While video recording is active, still photo capture is disabled to avoid Camera2 session conflicts. Stop the recording first to take photos.

---

## Generated Files & Metadata

Inside the chosen save folder (default: `Android/data/hn.unitec.temiinspector/files/Pictures/temi_datasets/`), a subfolder is created per session:

```text
<Save_Folder>/
└── <session_name>/
    ├── frame_0001_wp1.jpg
    ├── frame_0002_wp1.jpg
    ├── metadata.csv
    ├── video_001_home_base_130512.mp4
    └── videos_metadata.csv
```

### `metadata.csv` Columns (Photos)
| Column | Description |
|---|---|
| `frame_id` | Sequential photo index within the session |
| `filename` | Saved `.jpg` filename |
| `t_cap_ms` | Local epoch timestamp (ms) at capture start |
| `t_cap_mono_ns` | Monotonic Camera2 sensor timestamp (ns) |
| `clock_offset_ms` | Reserved (`0.00`) |
| `mode` | Capture mode (`MANUAL`, `STATIC_000`, `STATIC_SLAM_AUTO`, `CONTINUOUS_025`) |
| `waypoint` | Associated waypoint name |
| `x_r`, `y_r`, `theta_r` | Robot pose (`TEMI_SLAM` or calibrated fallback `WAYPOINT_IMU`/`CONTINUOUS_IMU`) |
| `imu_yaw_rad` | Relative IMU yaw angle in radians |
| `pose_source` | Pose source (`TEMI_SLAM`, `WAYPOINT_IMU`, `CONTINUOUS_IMU`, `LOCALIZATION_UNRELIABLE`) |
| `nav_status` | Motion/stability tag (`STATIC_STABILIZED`, `STATIC_SETTLING`, `MOVING`, `MOVING_CONTINUOUS`, `LOCALIZATION_UNRELIABLE`) |
| `lux` | Effective Lux value (manual override or sensor) |
| `lux_sensor` | Raw ambient light sensor reading (`lx`) |
| `ae_awb_locked` | `true` if AE/AWB lock was enabled |
| `sha256` | SHA-256 digest of the saved JPEG |

### `videos_metadata.csv` Columns (Videos)
`filename,start_ms,duration_ms,resolution,audio,mode,waypoint,route`

---

## Local HTTP Control API (LAN :8088)

The service exposes a lightweight JSON HTTP server on port `8088` (the device IP is shown in the bottom-right corner of the left pane):

| Endpoint | Description |
|---|---|
| `GET /status` | Full JSON state: active mode, session, save folder, photo/video counts, available waypoints, active route, IMU, and lux |
| `POST /session?name=...&lux=...` | Start or switch the active session |
| `POST /waypoint?name=...&x=...&y=...&theta=...` | Select or update a waypoint's calibrated pose |
| `GET /lock_ae_awb` | Lock AE/AWB |
| `GET /zero_yaw` | Zero the IMU yaw reference to `0.0°` |
| `GET /capture?waypoint=...&count=3&spacing_ms=400&mode=STATIC_REMOTE` | Trigger a photo burst |
| `GET /auto_patrol/start` / `GET /auto_patrol/stop` | Start or stop patrol along the configured route |
| `GET /continuous/start?interval_ms=500&label=run` / `GET /continuous/stop` | Start or stop continuous interval photo capture |

---

## Build & Installation

![Android Studio project and Running Devices preview](docs/images/android_studio_preview.jpg)

- **SDK / Toolchain:** `compileSdk = 35`, `targetSdk = 35`, `minSdk = 23`, Java 17, Kotlin 2.0.21.
- **Build debug APK from terminal:**
  ```bash
  ./gradlew :app:assembleDebug
  ```
- Output APK location:
  ```text
  app/build/outputs/apk/debug/app-debug.apk
  ```
- **Install via ADB:**
  ```bash
  adb install -r app/build/outputs/apk/debug/app-debug.apk
  ```

---

## Troubleshooting

- **No map waypoints appear:** ensure Temi has loaded a map and tap **Refresh** in **Available Waypoints**. When running on a non-Temi device (`NO SDK`), the app uses the local list (`wp1`–`wp6`) plus any waypoints added via `+ WP`.
- **Patrol reports a stop does not exist on Temi:** make sure every stop in **Route** matches a location on Temi's active map; tap **Refresh** to sync exact location names.
- **System folder picker does not open on Temi:** some Temi kiosk ROMs strip `DocumentsUI`; the app automatically falls back to its built-in folder dialog (also accessible anytime via **long-press** on **Choose folder**).
- **No audio in Video mode:** make sure **Record audio (microphone)** is enabled and grant microphone permission when prompted.
