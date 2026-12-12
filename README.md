# Conversion Vault

<p>
  <img src="https://img.shields.io/badge/Version-v2.3.07-DB0A40?style=for-the-badge" alt="Version v2.3.07" />
  <img src="https://img.shields.io/badge/Android-8.0%2B-3DDC84?style=for-the-badge&logo=android&logoColor=white" alt="Android 8.0+" />
  <img src="https://img.shields.io/badge/FFmpeg-8.1%20Full--GPL-007808?style=for-the-badge&logo=ffmpeg&logoColor=white" alt="FFmpeg 8.1 Full-GPL" />
  <img src="https://img.shields.io/badge/Kotlin-Room%20%2B%20WorkManager-7F52FF?style=for-the-badge&logo=kotlin&logoColor=white" alt="Kotlin Room + WorkManager" />
  <img src="https://img.shields.io/badge/Engine-MediaCodec%20%2B%20Skia-0EA5E9?style=for-the-badge" alt="MediaCodec + Skia" />
  <img src="https://img.shields.io/badge/100%25%20Offline-Zero%20Ads-10B981?style=for-the-badge" alt="100% Offline Zero Ads" />
  <img src="https://img.shields.io/badge/Vibe--Coded-FCD116?style=for-the-badge&logoColor=090D16" alt="Vibe-Coded" />
</p>

## Why Conversion Vault?

Most mobile media converters force an unfair trade-off: oversimplified "High / Medium / Low" buttons, cloud uploads that compromise your privacy, intrusive ads, or broken exports on real phone footage (like variable frame rate clips and 10-bit HDR).

**Conversion Vault** puts a complete desktop-grade media converter, color grading studio, and automation toolkit directly on your Android device—**100% offline, with zero ads, zero telemetry, and full technical control.** Whether you are preparing crisp 60fps Reels, archiving 10-bit HEVC masters, scrubbing GPS/EXIF metadata before sharing, batch-converting mixed folders of videos, audio, and photos, or building your own custom tools, everything runs locally on your phone with transparent FFmpeg commands and predictable results.

- **Full-GPL FFmpeg 8.1 + Native Photo Engine**: Combines `libx264`, `libx265`, `libsvtav1`, `libvpx-vp9`, `Opus`, `FLAC`, and Android **MediaCodec** hardware acceleration with a fast **Native Skia** photo pipeline.
- **Built for Real-World Mobile Footage**: Automatically checks every clip before encoding so VFR, 10-bit HDR, odd dimensions, or interlaced videos don't silently fail or drift out of sync.
- **Your Files, Your Folders**: Every export, preset, LUT, workflow, and backup is stored as a clean, human-readable file in standard storage—easy to organize, inspect, and share.

---

## Core Features That Set Conversion Vault Apart

### 1. Independent Hybrid Pipeline (Decode & Encode) + Smart Auto-Fallback
Instead of a single blunt "Hardware On/Off" switch, Conversion Vault lets you control **Decode** and **Encode** independently—so you can choose the exact trade-off you want:
- **Max Quality**: **Software CPU** for both Decode & Encode (maximum sharpness and precision, slower speed).
- **Balanced**: **Hardware Decode + Software CPU Encode** (good speed with software-grade output quality).
- **Max Speed**: **Hardware** for both Decode & Encode (fastest conversion, slightly lower compression efficiency).

Before conversion begins, a fast **Auto-Fallback Preview** inspects your files and preset flags. If your device lacks a hardware codec—or a clip is VFR, 10-bit HDR, interlaced, odd-sized, or uses software-only flags like All-I (`-g 1`), Lossless (`CRF 0`), `yuv422p`, or 10-bit H.264—Conversion Vault clearly warns you upfront and automatically falls back only the incompatible stage to Software CPU instead of crashing or producing glitches.

### 2. Offline 3D LUT & Color Grade Studio (`.cvgrade` & `.cube`)
Grade your footage directly on your phone with a DaVinci-inspired offline color workspace featuring **Primaries**, **3-Way Color Wheels**, **RGB Curves**, **8-Color HSL**, **Film / Bleach Bypass looks**, and **Spatial Finishing FX** (Contrast Adaptive Sharpen & film texture).
- Save looks as editable **`.cvgrade`** profiles or industry-standard **`.cube` 3D LUTs**.
- Link color grades directly inside your presets—save a preset **with its CV Grade**, **preset only**, or **CV Grade only** in one tap.
- Converted jobs automatically cache un-saved grade files inside the job log folder (auto-cleaned on your log retention schedule) so history and re-runs remain reliable even if the original LUT file is moved or deleted.

### 3. Extensible Custom Modules (`.json` + Sandboxed `.html`) with Security Inspection
Add brand-new tools to Conversion Vault without waiting for an app update. Import **`.json` command modules** or **sandboxed `.html` mini-apps** (such as a live frame-scrubbing **Thumbnail Capturer**) straight from your File Manager.
- Every imported `.json` module, `.html` plugin, FFmpeg execution command, `.cube` LUT, and `.cvgrade` file is screened by Conversion Vault's built-in **Security Guard** before it can save or run.

### 4. Self-Calibrating Time Estimator & Flicker-Free Progress
Estimating mobile software encoding time is notoriously difficult because synthetic benchmarks don't reflect real footage, filters, or thermal throttling. Conversion Vault solves this at two levels:
- **Pre-Conversion Estimator**: Normalizes device benchmarks for real footage, accounts for 3D LUTs, denoise/deinterlace filters, scaling, and sustained CPU thermal throttling, and **self-calibrates from your device's actual past conversion history**.
- **Live Engine & Batch ETA**: Combines a 7-second rolling throughput window, FFmpeg's live speed multiplier, and an asymmetric EMA (adapting quickly when CPU throttling slows a software encode). In batches, overall ETA calculates the **live remaining time of the active file plus every queued file still waiting** by media type—paired with universally clamped, **non-flickering monotonic progress bars** across every screen.

### 5. Automated Workflows & Smart Mixed-Folder Sorting
Pick a single file, multi-pick across folders, or select an entire mixed folder. Conversion Vault automatically sorts everything into **Video**, **Audio**, and **Photo** buckets, calculates total time, size shift, peak RAM, and battery impact, and lets you apply presets globally or per-file.
- With **Automated Workflows**, pre-wire your favorite Video/Audio/Photo presets, output folders, naming rules, and privacy policies once—then pick files and hit **Start**.

### 6. Individual Named Exports & Universal Backup / Restore
- **Easy Sharing**: Bulk or selected exports of **Presets**, **Color Grades / LUTs**, **Workflows**, and **Custom Modules** save each item as its **own separate named file** (e.g., `Presets/60fps_Reels_HQ.json`, `LUTs/Night_Cinema.cvgrade`) rather than burying them in a single unreadable dump.
- **Clean Vault Backups**: Full **Selective Vault Backups** save as one complete `.json` file (`Backups/conversion_vault_backup_YYYYMMDD.json`), automatically separating any `.html` custom modules alongside it.
- **Universal `Import Backup / File`**: Drop a full Vault Backup, a legacy `.html` backup, or even a single standalone Preset, `.cvgrade`, `.cube`, Workflow, or Custom Module into **Settings → Backup & Restore**—Conversion Vault auto-detects each file and stores it directly into its actual library.

### 7. Power-User Transparency (CLI Copy & `.sh` Script Generation)
Never wonder what the engine is doing under the hood. Copy exact, ready-to-run **FFmpeg terminal commands** for Termux or desktop, or export standalone **`.sh` shell scripts** directly from your presets and conversions.

---

## Signature Built-In Tools & Extras

### 6 Signature Studio Tools

| Tool | What It Does |
| :--- | :--- |
| **Metadata Modifier** | Inspect 20+ stream and EXIF/ID3 fields, edit tags, auto-backup extracted metadata to `.json`, or run zero-loss **Forensic Scrub** (`-map_metadata -1`, `-map_chapters -1`, `+bitexact`) to wipe GPS, camera model, and encoder fingerprints. |
| **Stream Inspector** | Deep FFprobe + EXIF inspection of every video, audio, and subtitle stream—codecs, bitrates, resolution, CFR/VFR frame rate, chroma/bit depth, color space, and raw tags—with exportable reports. |
| **Smart Format Suggestor** | Recommends ranked formats and presets tailored to your device's actual hardware codecs, target platform, and quality/size priority. |
| **Target-Size Compressor** | Automatically compresses any video, audio, or photo to hit an exact MB or KB size target offline. |
| **Integrity Check & Repair** | Scans videos, audio, and photos for broken headers, corrupt frames, frozen/black segments, audio silence/clipping, or incomplete downloads and repairs playable outputs offline. |
| **Sample & Playback Tester** | Generates instant offline test clips (`H.264`, `HEVC`, `AV1`, `VP9`, `Opus`) to verify smooth playback on phones, editors, or TVs before committing to a long encode. |

### Everyday Craftsmanship & Performance Controls
- **45-Flag FFmpeg Parameter Encyclopedia**: Searchable offline reference right inside Settings covering Video, Color, Audio, Subtitles, Privacy, Muxer, and Engine flags.
- **OLED Focus Mode**: True-black distraction-free live progress ring for long or overnight batch conversions.
- **Highest-Core Default & Thermal Guard**: Automatically allocates your device's highest available CPU cores by default, with optional manual thread/affinity tuning and automatic **Thermal Guard** throttling if battery temperature exceeds safe thresholds.
- **Smart Output & Queue Management**: Choose between **ConversionVault**, **Source Folder**, or any **Custom Folder**, enable **Separate by Media Type** (`Videos/`, `Audio/`, `Images/`), set real file collision policies (**Rename**, **Overwrite**, or **Skip**), and track bundled batches in **Queue & History** with automatic log/history retention cleanup.

### Clean Storage Layout
All outputs and exports are stored locally under `/storage/emulated/0/ConversionVault/` (or your custom folder in Settings):

```text
ConversionVault/
├── Media Engine Conversion/ # Converted videos, audio & photos (optional type subfolders)
├── Metadata_Modifier/    # Scrubbed files & Extracted_Metadata/ backups
├── Target_Compressor/    # Size-targeted compressed outputs
├── Presets/              # Individual named Preset .json files
├── LUTs/                 # Exported .cvgrade & .cube 3D LUT files
├── Workflows/            # Individual named Workflow .json files
├── Custom_Modules/       # Imported/exported .json & .html custom modules
├── Backups/              # Full Vault Backup .json (+ separated .html modules)
├── Reports/              # Stream Inspector & Deep Hardware Codec reports
├── Samples/              # Generated playback test clips
├── SH_Scripts/           # Exported runnable FFmpeg .sh scripts
└── Logs/                 # Job logs & auto-cleaned grade cache
```

---

## Support & Feedback

For custom modules, custom presets, updates, or bug reports, reach out on Instagram: **[@apex.max3](https://www.instagram.com/apex.max3/)**
