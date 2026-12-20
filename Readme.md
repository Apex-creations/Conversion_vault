&lt;div align=&quot;center&quot;&gt;

# Conversion Vault

**Offline Media Engine · 3D LUT Color Lab · 2-Pass Video Stabilization · Media Utilities**

&lt;p&gt;
  &lt;img src=&quot;https://img.shields.io/badge/Version-v2.8.29-DB0A40?style=for-the-badge&quot; alt=&quot;Version v2.8.29&quot; /&gt;
  &lt;img src=&quot;https://img.shields.io/badge/Android-8.0%2B%20%7C%2015%20%26%2016-3DDC84?style=for-the-badge&amp;logo=android&amp;logoColor=white&quot; alt=&quot;Android 8.0+ | 15 &amp; 16&quot; /&gt;
  &lt;img src=&quot;https://img.shields.io/badge/FFmpeg-8.1%20Full--GPL-007808?style=for-the-badge&amp;logo=ffmpeg&amp;logoColor=white&quot; alt=&quot;FFmpeg 8.1 Full-GPL&quot; /&gt;
  &lt;img src=&quot;https://img.shields.io/badge/100%25%20Offline-Zero%20Ads-10B981?style=for-the-badge&quot; alt=&quot;100% Offline Zero Ads&quot; /&gt;
  &lt;img src=&quot;https://img.shields.io/badge/License-GPLv3-0284C7?style=for-the-badge&quot; alt=&quot;License GPLv3&quot; /&gt;
&lt;/p&gt;

&lt;p&gt;
  &lt;a href=&quot;#why-conversion-vault&quot;&gt;Why Conversion Vault&lt;/a&gt; ·
  &lt;a href=&quot;#interface-showcase&quot;&gt;Showcase&lt;/a&gt; ·
  &lt;a href=&quot;#flagship-features&quot;&gt;Features&lt;/a&gt; ·
  &lt;a href=&quot;#six-built-in-tools&quot;&gt;Built-In Tools&lt;/a&gt; ·
  &lt;a href=&quot;#technical-deep-dive&quot;&gt;Deep Dive&lt;/a&gt; ·
  &lt;a href=&quot;#faq&quot;&gt;FAQ&lt;/a&gt;
&lt;/p&gt;

&lt;/div&gt;

## Why Conversion Vault?

Most mobile media converters force an unfair compromise: oversimplified "High / Medium / Low" toggles, cloud uploads that send your personal footage to external servers, aggressive ads, or broken exports on real smartphone clips like Variable Frame Rate (VFR) and 10-bit HDR video.

**Conversion Vault** puts a complete offline post-production studio directly on your Android device — combining **Full-GPL FFmpeg 8.1**, **Android MediaCodec hardware acceleration**, **OpenGL ES 3.0 GPU color grading**, and a **Native Skia photo engine** inside one fast, transparent workspace.

| Area | Conversion Vault | Other Mobile Converters |
| :--- | :--- | :--- |
| **Privacy &amp; Network** | ✅ **100% offline**, zero ads, zero tracking | ❌ Cloud uploads, ads, telemetry |
| **Encoding Control** | ✅ **Full FFmpeg 8.1** (CRF, 10-bit, pixel format, GOP, audio, CLI export) | ❌ Vague "High / Med / Low" presets |
| **Hardware Pipeline** | ✅ **Independent HW/SW Decode &amp; Encode** with pre-flight Auto-Fallback | ❌ Single blunt HW toggle that breaks on HDR/VFR |
| **Color Grading** | ✅ **Real-time GPU Color Lab** (3D `.cube` LUTs, 3-way wheels, curves, HSL, scopes) | ❌ Basic filter overlays |
| **Stabilization** | ✅ **2-Pass `libvidstab`** with ASCII `.trf` motion vectors &amp; LUT decoupling | ❌ Heavy-crop single-pass jitter |
| **Storage &amp; Backups** | ✅ **Clean 15-folder `/ConversionVault/`** + universal JSON backup | ❌ Hidden internal app folders |

## Interface Showcase

&lt;table&gt;
  &lt;tr&gt;
    &lt;td align=&quot;center&quot; width=&quot;50%&quot;&gt;
      &lt;img src=&quot;docs/screenshots/01_home.png&quot; width=&quot;320&quot; alt=&quot;Conversion Vault Home &amp; Hardware Telemetry&quot; /&gt;&lt;br /&gt;
      &lt;b&gt;Home &amp;amp; Live Hardware Telemetry&lt;/b&gt;&lt;br /&gt;
      &lt;sub&gt;Instant SoC, RAM, storage &amp;amp; codec readout, quick access to Master Engine, Color Lab, and one-tap clean Exit&lt;/sub&gt;
    &lt;/td&gt;
    &lt;td align=&quot;center&quot; width=&quot;50%&quot;&gt;
      &lt;img src=&quot;docs/screenshots/02_media_engine.png&quot; width=&quot;320&quot; alt=&quot;Media Engine Single File Workspace&quot; /&gt;&lt;br /&gt;
      &lt;b&gt;Media Engine &amp;amp; Deep FFprobe&lt;/b&gt;&lt;br /&gt;
      &lt;sub&gt;Full stream breakdown (4K 60fps 10-bit HEVC), independent HW/SW pipeline, smart presets &amp;amp; live ETA&lt;/sub&gt;
    &lt;/td&gt;
  &lt;/tr&gt;
  &lt;tr&gt;
    &lt;td align=&quot;center&quot; width=&quot;50%&quot;&gt;
      &lt;img src=&quot;docs/screenshots/03_color_lab.png&quot; width=&quot;320&quot; alt=&quot;Color Lab 3D LUT &amp; Grading Studio&quot; /&gt;&lt;br /&gt;
      &lt;b&gt;Color Lab (3D LUT &amp;amp; Grade Studio)&lt;/b&gt;&lt;br /&gt;
      &lt;sub&gt;Real-time GPU preview, Pre-LUT Clean Denoise, Base LUT lock, Quick Looks, scopes &amp;amp; swipe diagnostics&lt;/sub&gt;
    &lt;/td&gt;
    &lt;td align=&quot;center&quot; width=&quot;50%&quot;&gt;
      &lt;img src=&quot;docs/screenshots/04_settings.png&quot; width=&quot;320&quot; alt=&quot;Settings &amp; Smart Runtime Control&quot; /&gt;&lt;br /&gt;
      &lt;b&gt;Settings, AMOLED Theme &amp;amp; Built-In Guides&lt;/b&gt;&lt;br /&gt;
      &lt;sub&gt;Midnight Dark &amp;amp; True AMOLED Black, contextual &lt;code&gt;?&lt;/code&gt; guides on every control, and Smart Auto-Shutdown&lt;/sub&gt;
    &lt;/td&gt;
  &lt;/tr&gt;
&lt;/table&gt;

## Flagship Features

### 1. Independent Hybrid Pipeline (Decode &amp; Encode)
Control **Decode** and **Encode** independently instead of a single all-or-nothing Hardware switch:
- **Max Quality**: Software CPU for both stages (`libx264`, `libx265`, `libsvtav1`, `libvpx-vp9`) for maximum sharpness and compression precision.
- **Balanced**: Hardware Decode + Software CPU Encode for fast decoding paired with archival-grade output quality.
- **Max Speed**: Hardware MediaCodec for both stages when raw throughput and battery efficiency matter most.
- **Pre-Flight Auto-Fallback**: Inspects every clip and flag before starting; if a clip is VFR, 10-bit HDR, interlaced, odd-sized, or uses CPU-only flags (`All-I`, `CRF 0`, `yuv422p`, 10-bit H.264), Conversion Vault warns you upfront and falls back only the incompatible stage automatically.

### 2. Color Lab — Offline 3D LUT &amp; Film Grading Studio
Grade videos and photos right on your phone with a DaVinci-inspired workspace:
- **Pro Grading Toolset**: Primaries, 3-Way Color Wheels, RGB Curves, 8-Color HSL, Film / Bleach Bypass, and Spatial Finishing FX (Contrast Adaptive Sharpen &amp; film texture) organized into color-coded sections with a collapsible Undo/Redo toolbar.
- **Pre-LUT Clean Denoise**: Always-visible `Off` / `Light` / `Medium` temporal+spatial cleanup applied *before* 3D LUTs, paired with a live `DN:` status badge.
- **Base LUT Lock, Smart Merge &amp; Quick Looks**: Lock a Base `.cube` LUT while trying non-destructive Quick Looks, Smart-Merge `.cvgrade` recipes, or export portable `.cube` 3D LUTs and editable `.cvgrade` profiles.
- **On-Preview Gesture Diagnostics &amp; Scopes**: Swipe left or right directly on the preview frame to cycle `Off` ↔ `Zebras` ↔ `False Color`, or open `Tools` for RGB Parade / Luma Waveform scopes and instant Before/After comparison.

### 3. 2-Pass Video Stabilization (`libvidstab`)
- Stabilizes handheld footage up to **4K 10-bit HEVC** with full control over Shakiness, Accuracy, Step Size, Smoothing, Adaptive Zoom, Interpolation (`bicubic` / `bilinear`), and Post-Stabilization Sharpening.
- Uses FFmpeg 8 ASCII `.trf` motion vectors and automatically decouples Stabilization + 3D LUT grading into clean multi-stage renders to prevent memory spikes.

### 4. Mixed-Folder Batching, Automated Workflows &amp; Self-Calibrating ETA
- Pick a single file, multi-select across folders, or load an entire mixed folder — Conversion Vault automatically sorts items into **Video**, **Audio**, and **Photo** buckets.
- Pre-wire your favorite Video, Audio, and Photo presets, output folders, naming rules, and privacy policies into one-tap **Automated Workflows**.
- **Self-Calibrating Estimator**: Combines device benchmarks, filter complexity, thermal throttling, and your phone's real conversion history for accurate, non-flickering progress and batch ETAs.

### 5. Power-User CLI Transparency
- Never wonder what the engine is running under the hood. Copy exact, ready-to-run **FFmpeg terminal commands** in one tap, or export runnable `.sh` shell scripts directly into `13_Terminal_Commands/`.

### 6. Smart Runtime &amp; RAM Efficiency
- **On-Demand Engine**: Starts the background service only when a conversion runs and shuts it down cleanly the moment your queue completes.
- **Smart Auto-Shutdown**: Automatically releases RAM 20 seconds after leaving idle screens (Home, Settings, Presets, empty Queue/Inspector) while strictly protecting running or queued jobs, open Color Lab sessions, and any tool with a selected file.
- **Persistent Active Notifications (Android 14–16)**: Live progress notifications automatically restore if accidentally swiped away while encoding, paired with one-tap **Exit &amp; Free RAM** controls on Home and in Settings.

## Six Built-In Tools

| Tool | What It Does |
| :--- | :--- |
| **Metadata Modifier** | Inspect 20+ EXIF, ID3, and stream tags, edit metadata, or run zero-loss **Forensic Scrub** (`-map_metadata -1`, `+bitexact`) to wipe GPS, camera model, and encoder fingerprints without re-encoding. |
| **Stream Inspector** | Deep FFprobe + EXIF inspection of every video, audio, and subtitle stream (codecs, bitrates, CFR/VFR, chroma/bit depth, color space) with exportable reports. |
| **Smart Format Suggestor** | Recommends ranked formats and presets tailored to your device's hardware codecs, target platform, and quality/size goal. |
| **Target-Size Compressor** | Automatically compresses any video, audio, or photo offline to hit an exact MB or KB file size target. |
| **Integrity Check &amp; Repair** | Scans media for broken headers, corrupt frames, frozen/black segments, or audio issues and repairs playable outputs offline. |
| **Sample &amp; Playback Tester** | Generates instant offline test clips (`H.264`, `HEVC`, `AV1`, `VP9`, `Opus`) to verify playback smoothly on phones, editors, or TVs before committing to a long render. |

## Technical Deep Dive

*Tap any topic below to expand:*

&lt;details&gt;
&lt;summary&gt;&lt;b&gt;Supported Codecs, Containers &amp;amp; Native Photo Engine&lt;/b&gt; &amp;nbsp;&lt;code&gt;Tap to expand ▾&lt;/code&gt;&lt;/summary&gt;

- **Video Codecs**: `H.264 (AVC)`, `H.265 (HEVC 8-bit & 10-bit)`, `AV1 (SVT-AV1 & MediaCodec)`, `VP9`, `ProRes`, `MJPEG`
- **Audio Codecs**: `AAC`, `Opus`, `FLAC`, `MP3`, `WAV (PCM)`, `AC3`, `Vorbis`, lossless stream copy
- **Containers**: `MP4`, `MKV`, `MOV`, `WebM`, `TS`, `M4A`, `OGG`, `MP3`, `FLAC`, `WAV`
- **Native Photo Pipeline**: Powered by **Android Skia + AndroidX ExifInterface** for ultra-fast `JPEG`, `PNG`, `WebP`, and `HEIF` conversion, resizing, compression, and lossless EXIF editing.

&lt;/details&gt;

&lt;details&gt;
&lt;summary&gt;&lt;b&gt;Structured 15-Folder Vault Architecture&lt;/b&gt; &amp;nbsp;&lt;code&gt;Tap to expand ▾&lt;/code&gt;&lt;/summary&gt;

Every export, preset, LUT, workflow, hardware report, command script, and backup is organized automatically in `/ConversionVault/`:
- `01_Converted_Videos/`, `02_Converted_Audio/`, `03_Converted_Photos/`
- `04_Media_Analysis_Reports/`, `05_Recovered_Files/`, `06_Metadata_Backups/`, `07_Sample_Test_Clips/`
- `08_Saved_Presets/`, `09_Color_Grades_and_LUTs/`, `10_Automated_Workflows/`, `11_Custom_Modules/`
- `12_Vault_Backups/`, `13_Terminal_Commands/`, `14_Engine_Logs/`, `15_Hardware_Details/`

&lt;/details&gt;

&lt;details&gt;
&lt;summary&gt;&lt;b&gt;Custom Modules, Security Guard &amp;amp; Universal Backup&lt;/b&gt; &amp;nbsp;&lt;code&gt;Tap to expand ▾&lt;/code&gt;&lt;/summary&gt;

- **Custom Modules**: Import `.json` command modules or sandboxed `.html` mini-apps straight from your File Manager — every module, LUT, and command is screened by Conversion Vault's built-in **Security Guard** before saving or executing.
- **Individual Exports &amp; Universal Import**: Export presets, `.cvgrade` looks, `.cube` LUTs, workflows, or modules as clean named files, or back up your entire setup into one `.json` vault backup.
- **Built-In `?` Help System**: Contextual plain-English help buttons across every Settings option and Color Lab control.

&lt;/details&gt;

&lt;details&gt;
&lt;summary&gt;&lt;b&gt;Build From Source &amp;amp; Automated Verification&lt;/b&gt; &amp;nbsp;&lt;code&gt;Tap to expand ▾&lt;/code&gt;&lt;/summary&gt;

Requirements: **JDK 17**, **Android SDK (API 35)**, **Gradle 8.9**

```bash
# Run all 5 automated verification gates (JS/HTML syntax, bridge parity, Color Lab math, JVM rules, live FFmpeg)
python3 tools/verify_all.py

# Build release APK variants
gradle assembleFlagshipArm64Release assembleStandardArm64Release assembleLegacyArmV7Release assembleUniversalSmartRelease --no-daemon
```

&lt;/details&gt;

## FAQ

*Tap any question below to view the answer:*

&lt;details&gt;
&lt;summary&gt;&lt;b&gt;Which APK variant should I install?&lt;/b&gt; &amp;nbsp;&lt;code&gt;View answer ▾&lt;/code&gt;&lt;/summary&gt;

Check the **Releases** tab for all four builds:
- **Flagship ARM64 (Android 14–16)**: Best for modern 64-bit phones with 8+ GB RAM.
- **Standard ARM64 (Android 8+)**: Best for mid-range 64-bit phones (4–6 GB RAM).
- **Legacy ARMv7 (32-bit)**: Only for older 32-bit Android phones.
- **Universal Smart**: Works on any Android 8+ phone if you're unsure.

&lt;/details&gt;

&lt;details&gt;
&lt;summary&gt;&lt;b&gt;Does Conversion Vault ever use the internet?&lt;/b&gt; &amp;nbsp;&lt;code&gt;View answer ▾&lt;/code&gt;&lt;/summary&gt;

No. Every conversion, FFprobe scan, 2-pass stabilization, 3D LUT render, and metadata scrub runs 100% locally on your phone with zero cloud servers, ads, or analytics.

&lt;/details&gt;

&lt;details&gt;
&lt;summary&gt;&lt;b&gt;Can I grade 10-bit HDR or Log footage in Color Lab?&lt;/b&gt; &amp;nbsp;&lt;code&gt;View answer ▾&lt;/code&gt;&lt;/summary&gt;

Yes. Color Lab supports importing standard `.cube` 3D LUTs (including Log-to-Rec.709 base LUTs), locking a Base LUT while applying creative grades or Quick Looks, cleaning shadow noise with Pre-LUT Clean Denoise, and exporting in 16-bit internal precision (`gbrp16le`) with proper Rec.709 color tagging.

&lt;/details&gt;

&lt;details&gt;
&lt;summary&gt;&lt;b&gt;Where are my exported files, presets, and logs saved?&lt;/b&gt; &amp;nbsp;&lt;code&gt;View answer ▾&lt;/code&gt;&lt;/summary&gt;

Everything is stored in standard internal storage under `/ConversionVault/` in 15 clearly named folders (for example `01_Converted_Videos/`, `09_Color_Grades_and_LUTs/`, and `14_Engine_Logs/`). You can also customize your vault folder in **Settings → Output &amp; Storage Defaults**.

&lt;/details&gt;

&lt;details&gt;
&lt;summary&gt;&lt;b&gt;Does the app stay running in RAM when nothing is converting?&lt;/b&gt; &amp;nbsp;&lt;code&gt;View answer ▾&lt;/code&gt;&lt;/summary&gt;

No. The background engine starts only when a conversion runs and shuts down automatically once the queue completes. With **Smart Auto-Shutdown** enabled (default), leaving idle top-level screens frees RAM after 20 seconds, while keeping active conversions, Color Lab sessions, and file-selected pages safely open.

&lt;/details&gt;

## License &amp; Credits

Conversion Vault is free, open-source software licensed under the **GNU General Public License v3.0 (GPLv3)** — see [LICENSE](https://www.google.com/search?q=LICENSE).

- Powered by **FFmpeg 8.1 Full-GPL** (`libx264`, `libx265`, `libsvtav1`, `libvpx-vp9`, `libvidstab`, `Opus`, `FLAC`) and **FFmpegKit**.
- Built with **Kotlin**, **AndroidX Room**, **WorkManager**, **ExifInterface**, **MediaCodec**, **OpenGL ES 3.0**, and **Native Skia**.
