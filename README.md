# Conversion Vault v2.4.0

<p>
  <img src="https://img.shields.io/badge/Version-v2.4.0-DB0A40?style=for-the-badge" alt="Version v2.4.0" />
  <img src="https://img.shields.io/badge/Android-8.0%2B%20%7C%2015%20Ready-3DDC84?style=for-the-badge&logo=android&logoColor=white" alt="Android 8.0+ | 15 Ready" />
  <img src="https://img.shields.io/badge/APK%20Builds-4%20Variants-1E293B?style=for-the-badge" alt="4 APK Variants" />
  <img src="https://img.shields.io/badge/16%20KB%20Page%20Size-Android%2015-0284C7?style=for-the-badge" alt="16 KB Page Size Android 15" />
  <img src="https://img.shields.io/badge/FFmpeg-8.1%20Full--GPL-007808?style=for-the-badge&logo=ffmpeg&logoColor=white" alt="FFmpeg 8.1 Full-GPL" />
  <img src="https://img.shields.io/badge/Stabilizer-2--Pass%20libvidstab-D97706?style=for-the-badge" alt="2-Pass libvidstab Stabilizer" />
  <img src="https://img.shields.io/badge/Color%20Studio-3D%20LUT%20.cube-9333EA?style=for-the-badge" alt="3D LUT Color Studio" />
  <img src="https://img.shields.io/badge/Metadata-Zero--Loss%20EXIF-0D9488?style=for-the-badge" alt="Zero-Loss Metadata Modifier" />
  <img src="https://img.shields.io/badge/Kotlin-Room%20%2B%20WorkManager-7F52FF?style=for-the-badge&logo=kotlin&logoColor=white" alt="Kotlin Room + WorkManager" />
  <img src="https://img.shields.io/badge/Engine-MediaCodec%20%2B%20Skia-0EA5E9?style=for-the-badge" alt="MediaCodec + Skia" />
  <img src="https://img.shields.io/badge/100%25%20Offline-Zero%20Ads-10B981?style=for-the-badge" alt="100% Offline Zero Ads" />
  <img src="https://img.shields.io/badge/Vibe--Coded-FCD116?style=for-the-badge&logoColor=090D16" alt="Vibe-Coded" />
</p>

## Why Conversion Vault?

Most mobile media converters force an unfair trade-off: oversimplified "High / Medium / Low" buttons, cloud uploads that compromise your privacy, intrusive ads, or broken exports on real phone footage (like variable frame rate clips and 10-bit HDR).

**Conversion Vault** puts a complete desktop-grade media converter, 2-pass video stabilizer, color grading studio, and automation toolkit directly on your Android device—**100% offline, with zero ads, zero telemetry, and full technical control.** Whether you are stabilizing shaky 4K footage, preparing crisp 60fps Reels, archiving 10-bit HEVC masters, scrubbing GPS/EXIF metadata without quality loss, batch-converting mixed folders of videos, audio, and photos, or building your own custom tools, everything runs locally on your phone with transparent FFmpeg commands and predictable results.

- **Full-GPL FFmpeg 8.1 + Native Photo Engine**: Combines `libx264`, `libx265`, `libsvtav1`, `libvpx-vp9`, `libvidstab`, `Opus`, `FLAC`, and Android **MediaCodec** hardware acceleration with a fast **Native Skia + AndroidX ExifInterface** photo pipeline.
- **Built for Real-World Mobile Footage**: Automatically checks every clip before encoding so VFR, 10-bit HDR, odd dimensions, or interlaced videos don't silently fail or drift out of sync.
- **Your Files, Your Folders**: Every export, preset, LUT, workflow, hardware report, and backup is stored in a structured, human-readable 15-folder vault in standard storage—created cleanly on install and automatically organized.

---

## Release APK Variants

Choose the APK tailored to your device—all four share the same app package and features, with native binaries and thread profiles tuned for each hardware class:

| APK File | Architecture & Android | Best For |
| :--- | :--- | :--- |
| **`ConversionVault_v2.4.0_Flagship_Arm64_A14Plus_MaxPerf.apk`** | `arm64-v8a` · Android 14/15+ | Modern 64-bit flagships (8+ GB RAM). Zero 32-bit bloat, 16 KB page-aligned native libs, high-core thermal-aware engine scaling. |
| **`ConversionVault_v2.4.0_Standard_Arm64_A8Plus.apk`** | `arm64-v8a` · Android 8+ | Mid-range and older 64-bit phones (4–6 GB RAM). Compact 64-bit build with balanced memory and thread budgets. |
| **`ConversionVault_v2.4.0_Legacy_ArmV7_32bit.apk`** | `armeabi-v7a` · Android 8+ | Older 32-bit Android phones. Zero 64-bit bloat with strict 32-bit low-RAM guardrails. |
| **`ConversionVault_v2.4.0_Universal_Smart.apk`** | `arm64-v8a` + `armeabi-v7a` · Android 8+ | One APK for any Android 8+ phone; auto-detects device architecture, RAM, and Android version at runtime. |

---

## Core Features That Set Conversion Vault Apart

### 1. Independent Hybrid Pipeline (Decode & Encode) + Smart Auto-Fallback
Instead of a single blunt "Hardware On/Off" switch, Conversion Vault lets you control **Decode** and **Encode** independently—so you can choose the exact trade-off you want:
- **Max Quality**: **Software CPU** for both Decode & Encode (maximum sharpness and precision, slower speed).
- **Balanced**: **Hardware Decode + Software CPU Encode** (good speed with software-grade output quality).
- **Max Speed**: **Hardware** for both Decode & Encode (fastest conversion, slightly lower compression efficiency).

Before conversion begins, a fast **Auto-Fallback Preview** inspects your files and preset flags. If your device lacks a hardware codec—or a clip is VFR, 10-bit HDR, interlaced, odd-sized, or uses software-only flags like All-I (`-g 1`), Lossless (`CRF 0`), `yuv422p`, or 10-bit H.264—Conversion Vault clearly warns you upfront and automatically falls back only the incompatible stage to Software CPU instead of crashing or producing glitches.

### 2. 2-Pass Video Stabilization (`libvidstab`) for Mobile & 4K Footage
Stabilize handheld footage up to 4K 10-bit HEVC with full control over **Shakiness**, **Accuracy**, **Step Size**, **Smoothing**, **Zoom / Adaptive Border Fill**, **Interpolation (`bicubic` / `bilinear`)**, and optional **Post-Stabilization Sharpening**:
- **FFmpeg 8 ASCII `.trf` Pipeline**: Writes portable ASCII motion vectors (`fileformat=ascii`) in Pass 1 so Pass 2 (`vidstabtransform`) runs reliably across every container and codec.
- **Automatic 3-Stage Decoupling with 3D LUTs**: When Video Stabilization and 3D LUT color grading are combined, Conversion Vault automatically decouples motion analysis, near-lossless stabilization, and final LUT color grading into clean stages to prevent peak memory spikes.
- **Automatic Diagnostic Engine Logging**: Any FFmpeg error or stall writes a timestamped `.log` file directly into `14_Engine_Logs/` for immediate inspection.

### 3. Offline 3D LUT & Color Grade Studio (`.cvgrade` & `.cube`)
Grade your footage directly on your phone with a DaVinci-inspired offline color workspace featuring **Primaries**, **3-Way Color Wheels**, **RGB Curves**, **8-Color HSL**, **Film / Bleach Bypass looks**, and **Spatial Finishing FX** (Contrast Adaptive Sharpen & film texture).
- Save looks as editable **`.cvgrade`** profiles or industry-standard **`.cube` 3D LUTs**.
- Link color grades directly inside your presets—save a preset **with its CV Grade**, **preset only**, or **CV Grade only** in one tap.
- Converted jobs automatically cache unsaved grade files inside the log folder (auto-cleaned on your retention schedule) so history and re-runs remain reliable even if the original LUT file is moved or deleted.

### 4. Extensible Custom Modules (`.json` + Sandboxed `.html`) with Security Inspection
Add brand-new tools to Conversion Vault without waiting for an app update. Import **`.json` command modules** or **sandboxed `.html` mini-apps** (such as a live frame-scrubbing **Thumbnail Capturer**) straight from your File Manager.
- Every imported `.json` module, `.html` plugin, FFmpeg execution command, `.cube` LUT, and `.cvgrade` file is screened by Conversion Vault's built-in **Security Guard** before it can save or run.

### 5. Self-Calibrating Time Estimator & Flicker-Free Progress
Estimating mobile software encoding time is notoriously difficult because synthetic benchmarks don't reflect real footage, filters, or thermal throttling. Conversion Vault solves this at two levels:
- **Pre-Conversion Estimator**: Normalizes device benchmarks for real footage, accounts for 3D LUTs, stabilization, denoise/deinterlace filters, scaling, and sustained CPU thermal throttling, and **self-calibrates from your device's actual past conversion history**.
- **Live Engine & Batch ETA**: Combines a 7-second rolling throughput window, FFmpeg's live speed multiplier, and an asymmetric EMA (adapting quickly when CPU throttling slows a software encode). In batches, overall ETA calculates the **live remaining time of the active file plus every queued file still waiting** by media type—paired with universally clamped, **non-flickering monotonic progress bars** across every screen.

### 6. Automated Workflows & Smart Mixed-Folder Sorting
Pick a single file, multi-pick across folders, or select an entire mixed folder. Conversion Vault automatically sorts everything into **Video**, **Audio**, and **Photo** buckets, calculates total time, size shift, peak RAM, and battery impact, and lets you apply presets globally or per-file.
- With **Automated Workflows**, pre-wire your favorite Video/Audio/Photo presets, output folders, naming rules, and privacy policies once—then pick files and hit **Start**.

### 7. Individual Named Exports & Universal Backup / Restore
- **Easy Sharing**: Bulk or selected exports of **Presets**, **Color Grades / LUTs**, **Workflows**, and **Custom Modules** save each item as its **own separate named file** rather than burying them in a single unreadable dump.
- **Clean Vault Backups**: Full **Selective Vault Backups** save as one complete `.json` file (`12_Vault_Backups/conversion_vault_backup_YYYYMMDD.json`), automatically separating any `.html` custom modules alongside it.
- **Universal `Import Backup / File`**: Drop a full Vault Backup, a legacy `.html` backup, or even a single standalone Preset, `.cvgrade`, `.cube`, Workflow, or Custom Module into **Settings → Backup & Restore**—Conversion Vault auto-detects each file and stores it directly into its library.

### 8. Power-User Transparency (One-Tap CLI Copy & `.sh` Script Export)
Never wonder what the engine is doing under the hood. Copy exact, ready-to-run **FFmpeg terminal commands** (with or without file paths) in a single tap, or open the **Export Command & `.sh`** sheet to save `.txt` commands or runnable `.sh` shell scripts directly to `13_Terminal_Commands/`.

---

## Signature Built-In Tools & Extras

### 6 Signature Studio Tools

| Tool | What It Does |
| :--- | :--- |
| **Metadata Modifier** | Inspect 20+ stream and EXIF/ID3 fields, edit tags, auto-backup extracted metadata to `.json`, or run zero-loss **Forensic Scrub** (`-map_metadata -1`, `-map_chapters -1`, `+bitexact`) to wipe GPS, camera model, and encoder fingerprints—using bit-exact lossless file copy + in-place EXIF for photos (`JPEG`, `PNG`, `WebP`, `HEIF`) and full stream-copy (`-c copy`, `+use_metadata_tags+faststart`, ID3v2.3) for video and audio. |
| **Stream Inspector** | Deep FFprobe + EXIF inspection of every video, audio, and subtitle stream—codecs, bitrates, resolution, CFR/VFR frame rate, chroma/bit depth, color space, and raw tags—with exportable reports in `04_Media_Analysis_Reports/`. |
| **Smart Format Suggestor** | Recommends ranked formats and presets tailored to your device's actual hardware codecs, target platform, and quality/size priority. |
| **Target-Size Compressor** | Automatically compresses any video, audio, or photo to hit an exact MB or KB size target offline. |
| **Integrity Check & Repair** | Scans videos, audio, and photos for broken headers, corrupt frames, frozen/black segments, audio silence/clipping, or incomplete downloads and repairs playable outputs offline into `05_Recovered_Files/`. |
| **Sample & Playback Tester** | Generates instant offline test clips (`H.264`, `HEVC`, `AV1`, `VP9`, `Opus`) into `07_Sample_Test_Clips/` to verify smooth playback on phones, editors, or TVs before committing to a long encode. |

### Everyday Craftsmanship & Performance Controls
- **45-Flag FFmpeg Parameter Encyclopedia**: Searchable offline reference right inside Settings covering Video, Color, Audio, Subtitles, Privacy, Muxer, and Engine flags.
- **OLED Focus Mode**: True-black distraction-free live progress ring for long or overnight conversions—featuring pixel-shift burn-in protection, a live battery indicator, locked Android Back navigation, **2.5-second hold-to-wake**, and complete background ETA/telemetry freeze while locked so zero unnecessary UI math runs.
- **Thermal-Aware Multi-Core Engine**: Scales CPU and filter threads to match your device's architecture, RAM, and live thermal state, with optional manual thread/affinity tuning and automatic **Thermal Guard** throttling if temperature rises.
- **Hardware Diagnostics Export**: Export full **Device & Engine Reports** and **Deep Hardware Codec Inspector** profiles directly into `15_Hardware_Details/`.
- **Smart Output & Queue Management**: Choose between **ConversionVault**, **Source Folder**, or any **Custom Folder**, enable **Separate by Media Type** (`Videos/`, `Audio/`, `Images/`), set real file collision policies (**Rename**, **Overwrite**, or **Skip**), and track bundled batches in **Queue & History** with automatic log/history retention cleanup.

### Clean 15-Folder Storage Layout
All outputs and exports are organized locally under `/storage/emulated/0/ConversionVault/` (or your custom folder in Settings). The full folder tree is created automatically with safe migration and empty-folder hygiene:

```text
ConversionVault/
├── 01_Media_Engine/            # Converted videos, audio & photos (optional type subfolders)
├── 02_Color_Lab_Exports/       # Color Lab graded media exports
├── 03_Metadata_Modifier/       # Lossless metadata-edited & scrubbed files + Extracted_Metadata/
├── 04_Media_Analysis_Reports/  # Stream Inspector & media analysis reports
├── 05_Recovered_Files/         # Repaired & recovered media from Integrity Check & Repair
├── 06_Target_Compressor/       # Size-targeted compressed outputs
├── 07_Sample_Test_Clips/       # Generated playback test clips
├── 08_Saved_Presets/           # Individual named Preset .json files
├── 09_Color_LUTs_and_Grades/   # Exported .cvgrade & .cube 3D LUT files
├── 10_Saved_Workflows/         # Individual named Workflow .json files
├── 11_Custom_Modules/          # Imported/exported .json & .html custom modules
├── 12_Vault_Backups/           # Full Vault Backup .json (+ separated .html modules)
├── 13_Terminal_Commands/       # Saved FFmpeg .txt commands & runnable .sh scripts
├── 14_Engine_Logs/             # Engine diagnostic logs & auto-cleaned grade cache
└── 15_Hardware_Details/        # Device hardware profiles & Deep Hardware Codec reports
```

---

## Support & Feedback

For custom modules, custom presets, updates, or bug reports, reach out on Instagram: **[@apex.max3](https://www.instagram.com/apex.max3/)**
