/* ==========================================================================
 * Conversion Vault · Rich Plain-English Technical Info Guide & Live Status Bar Engine
 * Shared across Single File (p2a), Batch (p3), and Presets Hub (p7).
 * ========================================================================== */
(function (global) {
  'use strict';

  const INFO_DICT = {
    'Preset Status Bars':
      'These 6 live bars update automatically whenever you change ANY setting so you can see the real trade-offs before converting:\n\n' +
      '• Quality Preserved: Visual/audio sharpness compared to the original. Drops if CRF is high, Max Bitrate is tight, resolution is downscaled, or Baseline profile is used.\n' +
      '• Size Compressed: How much storage space you save. Higher with HEVC/AV1, higher CRF, more B-frames/Refs, or slower encoder presets; drops sharply with All-I (-g 1) or Lossless.\n' +
      '• Processing Speed: How fast your phone finishes. Drops with slower presets (slow/slower), HEVC/AV1, 10-bit, heavy filters, 60/120fps, or 4K.\n' +
      '• Compatibility: How reliably the file plays on older phones, TVs, WhatsApp, Instagram, iPhones, and browsers.\n' +
      '• Raw Fidelity: Editing friendliness & closeness to an uncompressed master (highest with All-I -g 1, 0 B-frames, 10-bit/4:2:2, or Lossless).\n' +
      '• Battery Efficiency: Cooler thermals and less battery drain during long batches.',

    'Container':
      'The container is the outer file wrapper (like a box) that holds your video, audio, subtitles, and metadata.\n\n' +
      '• .mp4 (Universal): Best for Android, iPhone, Instagram Reels, WhatsApp, YouTube, and Smart TVs. Supports H.264, H.265 (with hvc1 tag), and AAC.\n' +
      '• .mkv (Matroska): The most flexible archive wrapper — holds any codec (H.265 10-bit, AV1, FLAC audio, multiple soft subtitle tracks), but some social apps and iPhones reject .mkv uploads.\n' +
      '• .mov (QuickTime): Preferred by Apple devices and desktop editors; very similar to .mp4.\n' +
      '• .webm: Built specifically for web browsers (VP9/AV1 + Opus audio).\n' +
      '• .ts (Transport Stream): Resilient broadcast format that survives interrupted writes.\n\n' +
      '★ Best choice: .mp4 for sharing & daily playback; .mkv for personal 10-bit / lossless archives.',

    'Video Codec (-c:v)':
      'The codec is the mathematical engine that compresses your video frames. Changing it has the biggest impact on file size, speed, and device support.\n\n' +
      '• libx264 (H.264): Plays on 99% of phones, TVs, editors, and social apps. Fast to encode and easy on battery, though files are ~35–40% larger than H.265 at equal quality.\n' +
      '• libx265 (HEVC): Shrinks files ~35–45% smaller than H.264 at the same sharpness and handles 10-bit/4K cleanly. Slower to encode on CPU; pair with Codec Tag = hvc1 for iPhone & Instagram.\n' +
      '• libsvtav1 (AV1): Next-gen smallest file size, ideal for archiving or web streaming, but slow on mobile CPUs and older phones lack hardware decoding.\n' +
      '• libvpx-vp9 (VP9): Open YouTube/WebM codec with strong compression, slower than H.264.\n' +
      '• copy (Stream Copy): Zero re-encoding! Copies original video bits untouched in seconds (100% original quality, ignores CRF/scale/filters).\n\n' +
      '★ Best choice: libx264 for universal sharing & editing; libx265 for compact 4K/archiving.',

    'Codec Profile (-profile:v)':
      'A Codec Profile decides which advanced compression tools inside H.264 or H.265 are allowed. Changing it trades compression efficiency for older-device compatibility.\n\n' +
      '• Auto: Lets the encoder pick the ideal profile for your pixel format and codec.\n' +
      '• H.264 Baseline: Built for very old phones (10+ years old) and basic players. It disables B-frames and CABAC entropy coding, so the video becomes ~25–30% larger (or softer at a fixed bitrate) — only use if an older device refuses to play Main/High.\n' +
      '• Main: Universal 8-bit profile supported by almost all phones, Smart TVs, and H.265 hardware decoders.\n' +
      '• H.264 High: The modern standard for YouTube, Instagram Reels, and Android/iOS. Unlocks 8×8 transforms for sharper detail at smaller sizes.\n' +
      '• H.264 High 10 / H.265 Main 10: Switches to 10-bit color precision. Note: H.264 High 10 breaks hardware decoding on almost all phones (must decode on CPU), whereas H.265 Main 10 is widely supported on modern Android/iPhone hardware!\n\n' +
      '★ Best choice: Auto or High for H.264; Auto or Main/Main 10 for H.265; Baseline only for very old devices.',

    'Codec Level (-level:v)':
      'Codec Level sets a strict ceiling on maximum resolution, frame rate, and bitrate that a player must handle.\n\n' +
      '• Lowering the Level (3.0 / 3.1 / 4.0): Guarantees smooth hardware playback on older Android phones, budget TVs, and strict social uploaders. WARNING: Setting Level 3.0 or 3.1 on a 1080p60 or 4K video forces the encoder to choke bitrate to fit that tiny spec — which WILL make HD video blurry!\n' +
      '• Raising the Level (4.2 / 5.0 / 5.1 / 5.2): Unlocks full bandwidth for 1080p60 Reels (Level 4.2), 4K 30fps (Level 5.0), and 4K 60–120fps (Level 5.1–5.2), but older budget devices may stutter.\n\n' +
      '★ Best choice: Auto (safest), Level 4.1 for 1080p30 universal playback, Level 4.2 for 1080p60 Reels, or Level 5.1 for 4K60.',

    'Rate Control':
      'Controls how the encoder decides how many megabits per second to spend on each scene.\n\n' +
      '• Pure CRF Quality (Recommended): Targets constant visual sharpness across the entire video — calm scenes use tiny bitrate, fast action/rain/car motion gets full bitrate automatically with zero artificial blurring.\n' +
      '• Constrained CRF: Same smart quality as Pure CRF, but caps sudden bitrate spikes using Max Bitrate. Great for Instagram/WhatsApp so platforms do not re-crush your upload — just avoid setting Max Bitrate too low for 60fps or 4K.\n' +
      '• Target Bitrate (CBR): Forces a steady bitrate equal to the Max Bitrate slider. Predictable file size, but fast motion can look soft while quiet scenes waste space.\n' +
      '• Lossless (-crf 0): Bit-for-bit mathematically identical to uncompressed frames (huge files, Software CPU only, not playable on normal phones/WhatsApp).\n\n' +
      '★ Best choice: Pure CRF Quality for sharpest results; Constrained CRF (12–20M) for social media.',

    'Encoder Preset':
      'Controls how hard the CPU searches for smarter compression before writing each frame — it does NOT change resolution.\n\n' +
      '• Faster (ultrafast / superfast / veryfast / fast): Finishes much quicker and uses less battery, but produces noticeably larger files (or slightly softer fine grain at the same size).\n' +
      '• Balanced (medium): Solid everyday balance of speed and compression.\n' +
      '• Slower (slow / slower / veryslow): Spends more CPU time analyzing motion and textures, squeezing significantly sharper detail into smaller files. Beyond "slower", "veryslow" takes 2x+ longer for only ~2–3% extra savings.\n\n' +
      '★ Best choice: fast or medium for long videos/batches; slow or slower for short Reels & high-quality exports.',

    'Quality Factor (-crf)':
      'CRF (Constant Rate Factor) is the #1 sharpness control. LOWER number = HIGHER quality & LARGER file; HIGHER number = SMALLER file & SOFTER detail.\n\n' +
      '• 12–16 (Mastering): Near-lossless detail for heavy color grading or editing; large files.\n' +
      '• 17–19 (Sweet Spot): Visually indistinguishable from original on phones & TVs (CRF 18 is the gold standard for H.264).\n' +
      '• 20–23 (Compact HQ): Noticeably smaller files with very clean everyday quality (great for HEVC).\n' +
      '• 24–34 (Heavy Compression): Tiny files for quick chat sharing, but fine textures, night shadows, and fast motion will soften or show blocks.\n\n' +
      '★ Best choice: 18 for H.264; 19–21 for H.265/HEVC.',

    'Max Bitrate':
      'Sets the ceiling (in Mbps) used by Constrained CRF (-maxrate with 2× -bufsize) or Target Bitrate mode.\n\n' +
      '• Decreasing it (2M–6M): Shrinks file size strongly, but complex scenes (fast motion, confetti, night grain, 60fps) will lose sharpness and turn blurry if the cap is too tight.\n' +
      '• Increasing it (12M–30M+): Gives high-motion scenes breathing room to stay razor-sharp.\n' +
      '• Note: Pure CRF Quality and All-I (-g 1) ignore this cap so keyframes are never starved.\n\n' +
      '★ Best choice: 12M–16M for 1080p60 Reels; 25M–40M for 4K; 4M–6M for small WhatsApp shares.',

    'Frame Rate (-r FPS)':
      'Changes how many frames play per second.\n\n' +
      '• Keep Source FPS: Always sharpest and smoothest because no frames are duplicated or dropped.\n' +
      '• Increasing FPS (e.g., 30 → 60fps): Does NOT invent real new motion — FFmpeg duplicates frames, which increases file size and encoding time without smoother motion (only choose 60fps if your source is already 60fps+).\n' +
      '• Decreasing FPS (e.g., 60 → 30fps or 24fps): Cuts encoding time and file size noticeably, giving a more cinematic motion blur feel.\n\n' +
      '★ Best choice: Keep Source FPS (or 60fps for native 60fps Reels).',

    'Frame, Aspect & Orientation':
      'Controls the shape, size, and rotation of your output video in strict, predictable order:\n\n' +
      '1. Orientation & Rotation runs first (rotates or flips pixels cleanly before sizing).\n' +
      '2. Resolution, Scaling Style & Resize Policy set the pixel size.\n' +
      '3. Aspect Ratio & Fit Mode frame the video (Crop, Black Bars, or Blurred Background).\n' +
      '4. Color / LUT / Filters run last on the final frame.\n\n' +
      '• Default Behavior: Keep Original + Keep Source Ratio + Keep Source Orientation leaves your video frame completely untouched.\n' +
      '★ Tip: Tap any ⓘ icon inside this section for details on each setting.',

    'Resolution':
      'Sets the target pixel quality using sharp Lanczos scaling.\n\n' +
      '• Keep Original (Default): Zero scaling — preserves every original pixel.\n' +
      '• 2160p (4K) / 1440p (QHD) / 1080p (FHD) / 720p (HD) / 480p (SD): Standard quality tiers.\n' +
      '• Pairs with Scaling Style (Adaptive Short-Edge vs Cap Longest Side) and Resize Policy (Scale Up & Down / Downscale Only / Upscale Only).\n\n' +
      '★ Best choice: Keep Original for archives; 1080p for Reels, YouTube & daily sharing.',

    'Aspect Ratio':
      'Changes the shape (width-to-height proportion) of your output video.\n\n' +
      '• Keep Source (Default): Keeps the video\'s original shape with zero cropping or black bars.\n' +
      '• 9:16 (Reels / Shorts): Full-screen vertical phone video.\n' +
      '• 4:5 (IG Portrait): Tall Instagram feed post.\n' +
      '• 1:1 (Square): Classic square social frame.\n' +
      '• 16:9 (Widescreen): Standard YouTube / TV landscape.\n' +
      '• 21:9 (Cinema): Ultra-wide cinematic frame.\n\n' +
      '★ Note: Picking any target ratio unlocks Fit Mode so you decide between cropping, black bars, or a blurred background.',

    'Fit Mode':
      'Decides how your video fits when the source shape differs from your chosen Aspect Ratio.\n\n' +
      '• Fill & Center-Crop (Default): Fills the entire frame with zero black bars by cleanly cropping the outer edges.\n' +
      '• Fit with Black Bars: Keeps 100% of your original picture visible by adding black letterbox/pillarbox bars.\n' +
      '• Fit with Blurred Background: Keeps 100% of your video visible centered over a smooth blurred fill (Reels / Shorts style).\n\n' +
      '★ Note: Automatically locked to Auto when Aspect Ratio is set to Keep Source.',

    'Orientation & Rotation':
      'Physically rotates or mirrors the video pixels BEFORE any scaling or cropping happens.\n\n' +
      '• Keep Source (Default): Leaves orientation untouched.\n' +
      '• Auto-Orient (Bake Matrix): Bakes phone rotation metadata directly into upright pixels so older TVs and editors never show it sideways.\n' +
      '• Rotate 90° CW / 90° CCW / 180° or Flip H/V: Permanently rotates or mirrors the video.\n\n' +
      '★ Best choice: Keep Source (or Auto-Orient if clips play sideways in other apps).',

    'Scaling Style':
      'Chooses which side of the video your selected Resolution applies to.\n\n' +
      '• Adaptive · Short Edge (Default): Matches how 1080p works on phones & TVs — 1080p automatically gives 1920×1080 for landscape AND 1080×1920 for portrait.\n' +
      '• Cap Longest Side: Limits the longest edge (e.g., max 1920px for 1080p) — ideal for ultra-wide 21:9 or tall 9:20 phone clips so width/height never blows up file size.\n\n' +
      '★ Note: Locked to Auto when Resolution is set to Keep Original.',

    'Resize Policy':
      'Controls whether smaller or larger videos are allowed to change resolution.\n\n' +
      '• Scale Up & Down (Default): Normal converter behavior — shrinks bigger videos and enlarges smaller ones to hit your chosen Resolution.\n' +
      '• Downscale Only: Shrinks bigger videos (e.g., 4K → 1080p) but leaves smaller videos (e.g., 720p) untouched so they never get stretched blurry.\n' +
      '• Upscale Only: Enlarges smaller videos up to the target (e.g., 480p/720p → 1080p) while leaving higher-res videos (like 4K) untouched.\n\n' +
      '★ Note: Locked to Auto when Resolution is set to Keep Original.',

    'Resolution / Aspect':
      'Resizes your video using sharp Lanczos scaling.\n\n' +
      '• Keep Original: Zero scaling loss — preserves every original pixel.\n' +
      '• Downscaling (e.g., 4K → 1080p or 720p): Cuts file size and encoding time dramatically while keeping crisp detail on phone screens.\n' +
      '• Upscaling (e.g., 720p → 4K): Cannot create real detail that wasn\'t recorded — it only makes the file larger and slower to encode.\n' +
      '• Social Aspect Modes (9:16 Reels 1080×1920, 4:5 IG Portrait 1080×1350, 1:1 Square 1080×1080): Fits your full video inside that exact frame without cropping by adding clean black padding bars if the source shape differs.\n\n' +
      '★ Best choice: Keep Original for archiving; 1080p or 9:16 Reels for social uploads.',

    'Orientation & Flip':
      'Physically rotates or mirrors the video pixels.\n\n' +
      '• Keep Source: Untouched.\n' +
      '• Rotate 90°/180° or Flip H/V: Permanently rotates/mirrors the picture (requires re-encoding).\n' +
      '• Auto-Orient: Bakes phone rotation metadata directly into upright pixels so older TVs and editors that ignore rotation tags never show your video sideways.\n\n' +
      '★ Best choice: Keep Source (or Auto-Orient if clips play sideways in other apps).',

    'Frame Mode (GOP -g)':
      'GOP (Group of Pictures) sets how often a full standalone keyframe (I-frame) is stored.\n\n' +
      '• Inter-Frame (Auto): Highest compression — stores mostly differences between frames (smallest files, ideal for sharing).\n' +
      '• Streaming 2s (-g 120): Places a keyframe every 2 seconds at 60fps for fast scrubbing on YouTube/Reels.\n' +
      '• Short-GOP (-g 15): Smooth timeline scrubbing in mobile editors with moderate size.\n' +
      '• Intra-Frame All-I (-g 1): Makes EVERY single frame a full keyframe! Gives zero-lag scrubbing in Alight Motion / CapCut / Premiere (99% Raw Fidelity), but files become 2×–4× larger.\n\n' +
      '★ Best choice: Auto for sharing; All-I (-g 1) only when preparing clips for heavy video editing.',

    'B-Frames (-bf)':
      'B-frames look both backward AND forward to predict motion for tighter compression.\n\n' +
      '• Increasing B-Frames (2 → 3 → 4): Shrinks file size and improves visual quality per MB, at the cost of slightly slower encoding and heavier timeline scrubbing in editors.\n' +
      '• Decreasing to 0: Eliminates decode reordering lag for instant scrubbing in video editors and very old devices, but increases file size ~15–25%.\n' +
      '• Note: H.264 Baseline automatically disables B-frames (0) for legacy compatibility.\n\n' +
      '★ Best choice: 2 for balanced sharing; 0 for editing; 3 for compact archiving.',

    'Pixel Fmt & Color':
      'Controls bit depth (shades of color) and chroma detail.\n\n' +
      '• yuv420p (8-bit Safe): The universal standard — plays on 99% of phones, TVs, WhatsApp, Instagram, and hardware decoders.\n' +
      '• yuv420p10le (10-bit): Stores 1,024 shades per channel instead of 256.\n' +
      '  ↳ What if my source video is 8-bit and I convert it to 10-bit? It will NOT magically create real HDR highlights that weren\'t filmed, BUT encoding 8-bit footage in 10-bit HEVC reduces ugly color banding in dark skies/gradients and can slightly improve compression precision. Trade-off: slower CPU encode and breaks playback on older phones, WhatsApp, and H.264 hardware decoders! Always pair 10-bit with H.265 (HEVC), NOT H.264, for mobile playback.\n' +
      '• yuv422p (4:2:2 Pro): Keeps double horizontal color sharpness for green-screen/color grading, but will NOT play on normal phone galleries or social apps.\n' +
      '• HDR → SDR Tone Map: Converts washed-out/grey HDR10/HLG phone videos into vibrant standard 8-bit SDR colors for normal screens.\n\n' +
      '★ Best choice: yuv420p for sharing; yuv420p10le + H.265 for 10-bit/HDR archiving.',

    'Frame Timing (CFR/VFR)':
      'Controls how frame timestamps are paced in the output video.\n\n' +
      '• Auto: Keeps source pacing.\n' +
      '• CFR (Constant Frame Rate): Forces every frame onto a rock-steady clock. Phone cameras and screen recorders often shoot Variable Frame Rate (VFR), which causes audio/video lip-sync drift and stuttering when uploaded to Instagram Reels, TikTok, or imported into CapCut/Premiere — CFR fixes this!\n' +
      '• VFR (Variable Frame Rate): Keeps irregular timestamps (smaller for static screen recordings, risky for editors).\n' +
      '• Passthrough: Leaves original timestamps completely untouched.\n\n' +
      '★ Best choice: CFR for social uploads, editing, and older players.',

    'Color Standard & Range':
      'Tags the video\'s color math so players display accurate blacks, skin tones, and saturation.\n\n' +
      '• Auto: Keeps original color tags.\n' +
      '• Rec.709 TV (Limited 16–235): The worldwide HD standard for YouTube, Instagram, WhatsApp, Android, iPhone, and TVs. Prevents washed-out grey blacks or crushed dark shadows!\n' +
      '• Rec.709 Full (PC 0–255): Full-range levels meant for PC monitors; some TVs and social apps misread Full range and crush shadows.\n' +
      '• Rec.601 SD: Legacy standard for older 480p players.\n' +
      '• Rec.2020 PQ (HDR10): Wide-gamut 4K HDR standard — pair with 10-bit H.265 (yuv420p10le). Do NOT tag normal 8-bit SDR video as Rec.2020 HDR or colors will look neon/broken.\n\n' +
      '★ Best choice: Rec.709 TV for HD/social uploads; Auto if keeping original HDR.',

    'Codec Tag (-tag:v)':
      'Writes the 4-letter codec identifier inside MP4/MOV headers so picky players recognize the stream.\n\n' +
      '• Auto (Recommended): Automatically writes hvc1 whenever you encode H.265/HEVC into .mp4 or .mov.\n' +
      '• hvc1: Required by Apple (iPhone, iPad, Safari, QuickTime, Final Cut) and Instagram to open HEVC MP4 videos. Without hvc1, iPhones often show a black screen or refuse to play!\n' +
      '• hev1: Generic HEVC tag — works in VLC/Android, often rejected by Apple/social apps.\n' +
      '• avc1: Strict standard H.264 MP4 tag.\n\n' +
      '★ Best choice: Auto (or hvc1 for HEVC MP4/MOV).',

    'Ref Frames (-refs)':
      'Sets how many previous frames the encoder can reference to compress repeating backgrounds and details.\n\n' +
      '• Decreasing (1–2 Refs): Much easier on memory for older phones, budget Smart TVs, and fast hardware decoding, at the cost of slightly larger files.\n' +
      '• Increasing (3–4 Refs): Noticeably better compression and sharper static details for modern phones and social uploads.\n' +
      '• High (6 Refs): Maximum archival compression, but slower encoding and can exceed older hardware decoder DPB limits (causing stutter or black frames on old devices).\n\n' +
      '★ Best choice: Auto or 3 Refs (1–2 Refs for very old devices).',

    'Encoder Tune (-tune)':
      'Fine-tunes x264/x265 psychovisual settings for specific content types.\n\n' +
      '• Default: Balanced for general footage.\n' +
      '• Film: Preserves crisp live-action detail and reduces blocking.\n' +
      '• Grain: Protects fine film grain / night ISO texture instead of smoothing it away (increases file size).\n' +
      '• Animation: Optimizes for flat colors, anime, and clean CGI lines.\n' +
      '• Fast Decode: Disables heavy decoder features so weak/older phones play high-bitrate video smoothly (slightly larger file).\n\n' +
      '★ Best choice: Default or Film (Grain for dark night car edits; Fast Decode for older phones).',

    'Log to Rec.709 (3D LUT)':
      'Converts flat, grey camera Log footage (Sony S-Log3/S-Log2, Apple Log, DJI D-Log M, Canon C-Log3) into rich, normal Rec.709 color in full 10-bit precision BEFORE converting to 8-bit for mobile editors like Alight Motion or CapCut.\n\nWhy this prevents noise: Stretching flat Log footage inside an 8-bit phone editor creates heavy shadow noise and banding. Applying a .cube 3D LUT here uses FFmpeg tetrahedral 10-bit math first, giving you a clean Rec.709 clip that needs minimal grading.\n\nTip: Tap "+ CV / Cube" to import any official camera or creative .cvgrade or .cube 3D LUT from your phone storage.',
    'Denoise / Sharpen (-vf)':
      'Applies a pixel filter before encoding (adds extra CPU work).\n\n' +
      '• None: Keeps pixels 100% untouched (fastest).\n' +
      '• HQDN3D Denoise: Smooths grainy dark/night footage and helps video compress cleaner, though over-denoising can soften tiny textures.\n' +
      '• Unsharp Crisp: Enhances edge contrast so soft footage pops sharper.\n' +
      '• Yadif Deinterlace: Removes horizontal comb lines from old interlaced TV/camcorder videos.\n\n' +
      '★ Best choice: None unless your footage specifically needs noise cleanup or deinterlacing.',

    'Playback Speed':
      'Speeds up or slows down both video and audio smoothly.\n\n' +
      '• 1.0x: Normal speed.\n' +
      '• 0.5x (Slow-Mo): Doubles duration (works best on 60fps+ source footage).\n' +
      '• 1.25x–2.0x (Fast/Timelapse): Shortens duration and adjusts audio tempo automatically.\n\n' +
      '★ Best choice: 1.0x unless intentionally creating slow-mo or fast-forward clips.',

    'Audio Codec (-c:a)':
      'Chooses how the audio track inside your video is compressed.\n\n' +
      '• AAC-LC: Plays on 99% of phones, TVs, Instagram, YouTube, and WhatsApp.\n' +
      '• Opus (libopus): Best audio quality per kilobit (128k–192k sounds transparent), ideal for MKV/WebM.\n' +
      '• MP3 (LAME): Legacy universal format.\n' +
      '• Lossless FLAC: Bit-exact studio audio (use with .mkv, larger file).\n' +
      '• Copy Original: Keeps the original audio untouched in milliseconds with zero quality loss.\n' +
      '• Mute (-an): Removes the audio track completely.\n\n' +
      '★ Best choice: AAC-LC for MP4; Copy Original if audio is already good; FLAC/Opus for MKV.',

    'Audio Bitrate (-b:a)':
      'Controls audio detail vs size. Higher kbps = crisper highs & bass.\n\n' +
      '• 96k–128k: Good for voice/podcasts and tiny WhatsApp shares.\n' +
      '• 192k: Transparent sweet spot for music, car exhaust notes, and Reels.\n' +
      '• 256k–320k: Maximum lossy fidelity for music-heavy edits.\n' +
      '• Lossless / Copy: Ignored for FLAC/Copy.\n\n' +
      '★ Best choice: 192k (or 256k–320k for music/exhaust edits).',

    'Sample Rate (-ar)':
      'Number of audio snapshots per second.\n\n' +
      '• Keep Source: Avoids unnecessary resampling.\n' +
      '• 48,000 Hz: Universal standard for video, Reels, YouTube, and Bluetooth.\n' +
      '• 44,100 Hz: Classic CD / MP3 music standard.\n' +
      '• 96,000 Hz: Hi-Res studio mastering (larger files, no audible benefit on normal phone speakers).\n\n' +
      '★ Best choice: Keep Source or 48,000 Hz.',

    'Channels (-ac)':
      'Sets speaker channel layout.\n\n' +
      '• Keep Source: Preserves original stereo or surround layout.\n' +
      '• Stereo (2.0): Standard left/right audio for phones, headphones, and social apps (downmixing 5.1 → Stereo avoids quiet dialogue on phone speakers).\n' +
      '• Mono (1.0): Combines left & right — halves size for voice recordings.\n' +
      '• Surround (5.1): Home theater surround (large, not needed for phones).\n\n' +
      '★ Best choice: Stereo (2.0) for mobile/social; Keep Source for archives.',

    'Volume Gain (-af)':
      'Raises or lowers overall volume by a fixed decibel amount.\n\n' +
      '• +3 dB / +6 dB: Makes quiet clips louder — warning: boosting already-loud audio can cause harsh clipping/distortion!\n' +
      '• -3 dB: Softens overly loud clips.\n\n' +
      '★ Best choice: 0 dB (use Loudnorm instead of fixed gain to prevent clipping).',

    'Audio Normalization':
      'Automatically balances loudness across clips without clipping.\n\n' +
      '• None: Leaves original dynamics untouched.\n' +
      '• EBU R128 Loudnorm (-14 LUFS): Broadcast/YouTube/Instagram loudness standard — evens out quiet and loud clips cleanly.\n' +
      '• Peak Normalize: Raises loudest peak to 0 dBFS.\n' +
      '• Bass Punch: Adds +5 dB low-end warmth.\n\n' +
      '★ Best choice: None for untouched masters; Loudnorm (-14 LUFS) for social edits & playlists.',

    'Trim Start (-ss)':
      'Enter HH:MM:SS (for example 00:00:05) to cut away everything before that timestamp.\n\n★ Best choice: Leave 00:00:00 to keep the start.',

    'Trim End (-to)':
      'Enter HH:MM:SS (for example 00:00:25) to stop at that timestamp, or leave "End" to keep the full video length.\n\n★ Best choice: Leave End for the complete clip.',

    'Subtitles (-c:s / -sn)':
      'Controls subtitle tracks inside the video.\n\n' +
      '• Keep / Copy Soft Subs: Keeps selectable subtitles (works best in .mkv).\n' +
      '• Strip All (-sn): Removes all subtitle tracks (cleanest for Reels/social).\n' +
      '• Burn-In / Embed / Extract: Paints, attaches, or pulls out .srt/.vtt subtitles.\n\n' +
      '★ Best choice: Strip All for social edits; Copy Soft Subs for movies.',

    'Moov Faststart':
      'Moves the MP4 playback index ("moov atom") from the very end of the file to the very beginning.\n\n' +
      '• +faststart (Enabled): Lets Instagram, WhatsApp, browsers, and mobile players start playing your video instantly while streaming instead of waiting for the entire file to download.\n' +
      '• Standard: Leaves index at the end.\n\n' +
      '★ Best choice: Always keep +faststart ON for MP4.',

    'Metadata Privacy':
      'Controls hidden tags stored inside your media file (GPS location, phone model, camera serial, recording time, editor name).\n\n' +
      '• Forensic Scrub (+bitexact): Deepest privacy — wipes all tags, chapters, and FFmpeg encoder fingerprints.\n' +
      '• Wipe All (-map_metadata -1): Clears container tags cleanly.\n' +
      '• Strip GPS Only: Removes location coordinates while keeping camera/lens metadata.\n' +
      '• Keep Metadata: Preserves all original tags.\n\n' +
      '★ Best choice: Wipe All or Forensic Scrub before sharing online.',

    'Audio Format':
      '• .opus: Best sound quality at small sizes (128k–192k).\n• .m4a (AAC): Best universal Android/iPhone balance.\n• .mp3: Plays on literally every device and car stereo ever made.\n• .flac: 100% lossless compressed archive.\n• .wav: Uncompressed studio PCM (very large).\n\n★ Best choice: .m4a or .opus for daily listening; .flac for lossless archiving.',

    'Bit Depth (-sample_fmt)':
      'Controls audio dynamic range precision for lossless formats (FLAC/WAV).\n\n• Auto: Matches codec default.\n• 16-bit: Standard CD quality.\n• 24-bit / 32-bit Float: Extra studio headroom (larger files, only useful when source is already 24-bit).\n\n★ Best choice: Auto (or 24-bit for studio FLAC masters).',

    'Audio Filter (-af)':
      '• None: Untouched sound.\n• EBU R128 Loudnorm: Evens out volume to -14 LUFS without clipping.\n• Peak Normalize: Raises loudest peak to 0 dBFS.\n• Bass Punch: +5 dB low-end boost.\n• Trim Silence: Removes dead silence at the start and end.\n\n★ Best choice: None or Loudnorm.',

    'ID3 & Cover Art':
      '• Forensic Scrub: Removes all ID3 tags and encoder fingerprints.\n• Wipe All: Clears title/artist/album tags.\n• Keep Cover Art Only: Preserves album artwork while wiping personal metadata.\n\n★ Best choice: Wipe All or Keep Cover Art Only.',

    'Image Format':
      '• .webp: ~30% smaller than JPG with razor-sharp detail (great for web & storage).\n• .jpg: 100% universal across every phone, printer, and website.\n• .png: 100% lossless with transparency support (larger files).\n• .avif / .heic: Ultra-small next-gen formats, slower to encode and less supported on older apps.\n\n★ Best choice: .webp for compact storage; .jpg for universal sharing; .png for graphics/thumbnails.',

    'Max Width Scale':
      'Resizes wide photos proportionally without stretching.\n\n• Keep Original: Full camera megapixels.\n• 1920px / 1080px: Cuts photo file size dramatically for instant sharing while still looking crisp on phone screens.\n\n★ Best choice: Keep Original for archives; 1920px for sharing.',

    'Color & Chroma':
      '• sRGB 4:4:4: Full color sharpness on text, car edges, and graphics.\n• sRGB 4:2:0: Slightly smaller file size for normal photos.\n• Lossless RGB24: Exact pixels for PNG.\n\n★ Best choice: sRGB 4:4:4.',

    'Image Quality':
      'Controls photo compression strength.\n\n• Increasing (90–100%): Maximum detail, larger file size (100% PNG is lossless).\n• Decreasing (60–80%): Much smaller files, but fine textures and gradients may show blocky artifacts.\n\n★ Best choice: 85% for WebP; 90–92% for JPG.',

    'EXIF & GPS Privacy':
      'Removes hidden camera data (exact GPS coordinates, phone model, lens, shutter speed, timestamp) embedded in photos.\n\n• Forensic Scrub / Wipe All: Completely removes EXIF & GPS.\n• Strip GPS Only: Hides location while keeping camera/lens info.\n\n★ Best choice: Wipe All or Forensic Scrub before posting online.',

    'Core Affinity':
      'Suggests which CPU cores FFmpeg should prefer.\n\n• All Cores: Fastest, managed automatically by Android.\n• Perf + Prime (4–7): High speed while leaving efficiency cores free for UI.\n• Efficiency Only (0–3): Runs cooler and saves battery on long batches, though noticeably slower.\nNote: Non-rooted Android may override pinning under heavy thermal load.'
  };

  function clamp(v, lo, hi) {
    return Math.max(lo, Math.min(hi, Math.round(v)));
  }

  function computeBars(cat, cfg) {
    cfg = cfg || {};
    if (cat === 'video') {
      if (cfg.codec === 'copy') {
        return { qual: 100, comp: 50, speed: 99, compat: 95, edit: 72, batt: 99 };
      }

      const rc = String(cfg.rcMode || 'crf_only');
      const crf = Number(cfg.crf != null ? cfg.crf : 18);
      const mr = Number(cfg.maxrate != null ? cfg.maxrate : 16);
      const codec = String(cfg.codec || 'libx264');
      const prof = String(cfg.profile || 'auto').toLowerCase();
      const lvl = String(cfg.level || 'auto');
      const pre = String(cfg.preset || 'fast');
      const gop = String(cfg.gop || 'auto');
      const bf = Number(cfg.bframes != null ? cfg.bframes : 2);
      const refs = parseInt(cfg.refs, 10) || 0;
      const pix = String(cfg.pixfmt || 'yuv420p');
      const fps = String(cfg.fps || 'original');
      const fpsMode = String(cfg.fpsMode || 'cfr').toLowerCase();
      const scale = String(cfg.scale || 'original');
      const cs = String(cfg.colorSpace || 'auto').toLowerCase();
      const ctag = String(cfg.codecTag || 'auto').toLowerCase();
      const tune = String(cfg.tune || 'none').toLowerCase();
      const vfilt = String(cfg.vfilter || 'none').toLowerCase();
      const cont = String(cfg.container || 'mp4').toLowerCase();
      const faststart = String(cfg.faststart || 'faststart');
      const aCodec = String(cfg.audioCodec || 'aac');

      const is10Bit = pix === 'yuv420p10le' || (prof === 'high10' && codec === 'libx264') || (prof === 'main10' && codec === 'libx265');

      // 1. Quality Preserved
      let qual;
      if (rc === 'lossless') {
        qual = 100;
      } else if (rc === 'cbr') {
        qual = 58 + Math.min(37, mr * 1.15);
      } else {
        qual = 100 - (crf - 14) * 2.5;
        if (rc === 'crf_cap' && gop !== '1') {
          if (mr <= 4) qual -= 18;
          else if (mr <= 8) qual -= 9;
          else if (mr <= 12) qual -= 3;
        }
      }
      if (is10Bit) qual += 3;
      if (pix === 'yuv422p') qual += 3;
      if (prof === 'baseline') qual -= 6;
      else if (prof === 'high' || prof === 'high10' || prof === 'main10') qual += 1;
      if (lvl === '3.0') qual -= 9;
      else if (lvl === '3.1') qual -= 5;
      if (scale === '480') qual -= 18;
      else if (scale === '720') qual -= 8;
      if (pre === 'ultrafast' || pre === 'superfast') qual -= 5;
      else if (pre === 'slow' || pre === 'slower' || pre === 'veryslow') qual += 2;
      if (tune === 'film' || tune === 'grain') qual += 2;
      if (refs >= 4) qual += 1;
      if (rc === 'lossless') qual = 100;

      // 2. Size Compressed
      let comp;
      if (rc === 'lossless') {
        comp = 8;
      } else if (rc === 'cbr') {
        comp = 96 - mr * 1.4;
      } else {
        const codecComp = codec === 'libsvtav1' ? 20 : (codec === 'libx265' ? 14 : (codec === 'libvpx-vp9' ? 10 : 0));
        comp = 52 + (crf - 18) * 2.3 + codecComp;
        if (rc === 'crf_cap' && gop !== '1' && mr <= 10) comp += Math.round((12 - mr) * 1.6);
      }
      if (gop === '1') comp -= 30;
      else if (gop === '15') comp -= 10;
      if (bf === 0 || prof === 'baseline') comp -= 8;
      else if (bf >= 3) comp += 4;
      if (refs === 1 || refs === 2) comp -= 4;
      else if (refs >= 4) comp += 4;
      if (pre === 'ultrafast' || pre === 'superfast') comp -= 9;
      else if (pre === 'veryfast') comp -= 4;
      else if (pre === 'slow') comp += 4;
      else if (pre === 'slower' || pre === 'veryslow') comp += 7;
      if (scale === '480') comp += 16;
      else if (scale === '720') comp += 9;
      if (fps === '120') comp -= 12;
      else if (fps === '60') comp -= 5;
      else if (fps === '24' || fps === '25') comp += 4;
      if (pix === 'yuv422p') comp -= 12;
      if (tune === 'grain') comp -= 5;
      else if (tune === 'animation') comp += 4;
      if (vfilt === 'hqdn3d') comp += 4;
      if (aCodec === 'flac') comp -= 5;
      else if (aCodec === 'libopus') comp += 3;

      // 3. Processing Speed
      const preMap = { ultrafast: 95, superfast: 89, veryfast: 83, fast: 78, medium: 60, slow: 44, slower: 30, veryslow: 16 };
      let speed = (preMap[pre] || 60) - (codec === 'libx265' ? 14 : (codec === 'libsvtav1' ? 22 : (codec === 'libvpx-vp9' ? 18 : 0)));
      if (is10Bit) speed -= 12;
      if (pix === 'tonemap') speed -= 8;
      if (gop === '1') speed += 10;
      if (bf === 0) speed += 4;
      if (refs >= 4) speed -= 5;
      else if (refs === 1) speed += 4;
      if (fps === '120') speed -= 14;
      else if (fps === '60') speed -= 6;
      else if (fps === '24' || fps === '25') speed += 5;
      if (scale === '2160') speed -= 14;
      else if (scale === '720') speed += 8;
      else if (scale === '480') speed += 14;
      if (vfilt !== 'none') speed -= 8;
      if (String(cfg.orient || 'keep') !== 'keep' && String(cfg.orient || 'keep') !== 'auto') speed -= 4;
      if (String(cfg.speed || '1.0') !== '1.0') speed -= 4;
      if (tune === 'fastdecode') speed += 5;
      if (rc === 'lossless') speed += 6;

      // 4. Compatibility
      let compat = codec === 'libx264' ? 96 : (codec === 'libx265' ? 74 : (codec === 'libvpx-vp9' ? 74 : 46));
      if (cont === 'mkv') compat -= 12;
      else if (cont === 'webm') compat -= 14;
      else if (cont === 'ts') compat -= 10;
      else if (cont === 'mp4' && faststart === 'faststart') compat += 2;
      if (is10Bit) compat -= (codec === 'libx264' ? 36 : 16);
      if (pix === 'yuv422p') compat -= 30;
      else if (pix === 'tonemap') compat += 6;
      if (prof === 'baseline') compat += 5;
      else if (prof === 'main') compat += 3;
      if (lvl === '3.0' || lvl === '3.1' || lvl === '4.0' || lvl === '4.1') compat += 3;
      else if (lvl === '5.1' || lvl === '5.2') compat -= 8;
      if (fpsMode === 'cfr') compat += 4;
      else if (fpsMode === 'vfr') compat -= 5;
      if (cs === 'bt709_tv') compat += 3;
      else if (cs === 'bt2020_hdr') compat -= 14;
      if (codec === 'libx265' && (cont === 'mp4' || cont === 'mov')) {
        if (ctag === 'hvc1' || ctag === 'auto') compat += 8;
        else if (ctag === 'hev1') compat -= 10;
      }
      if (refs === 1 || refs === 2) compat += 3;
      else if (refs >= 6) compat -= 8;
      if (tune === 'fastdecode') compat += 5;
      if (rc === 'lossless') compat -= 35;
      if (aCodec === 'flac' && cont === 'mp4') compat -= 10;

      // 5. Raw Fidelity
      let edit = gop === '1' ? 99 : (gop === '15' ? 84 : (codec === 'libx264' ? 68 : 48));
      if (rc === 'lossless') edit = 100;
      else {
        if (bf === 0) edit += 8;
        else if (bf >= 3) edit -= 5;
        if (is10Bit) edit += 4;
        if (pix === 'yuv422p') edit += 6;
        if (crf <= 15) edit += 5;
        else if (crf >= 24) edit -= 10;
        if (scale === '480') edit -= 14;
        else if (scale === '720') edit -= 6;
        if (aCodec === 'flac' || aCodec === 'copy') edit += 2;
      }

      // 6. Battery Efficiency
      const batt = clamp(speed * 0.85 + 12, 14, 99);

      return {
        qual: clamp(qual, 25, 100),
        comp: clamp(comp, 6, 98),
        speed: clamp(speed, 8, 99),
        compat: clamp(compat, 20, 99),
        edit: clamp(edit, 20, 100),
        batt
      };
    }

    if (cat === 'audio') {
      const fmt = String(cfg.fmt || 'opus').toLowerCase();
      const isLossless = fmt === 'flac' || fmt === 'wav';
      const brNum = parseInt(cfg.br, 10) || 192;
      const arNum = parseInt(cfg.ar, 10) || 48000;
      const ch = String(cfg.ch || cfg.channels || 'stereo');
      const filt = String(cfg.filter || cfg.af || 'none');
      let qual = isLossless ? 100 : (62 + (brNum / 320) * 35 + (fmt === 'opus' ? 6 : 0));
      if (arNum >= 96000) qual += 2;
      if (ch === 'mono') qual -= 6;
      let comp = fmt === 'wav' ? 10 : (fmt === 'flac' ? 52 : (100 - (brNum / 320) * 35));
      if (ch === 'mono') comp += 10;
      let speed = filt !== 'none' ? 86 : 94;
      let compat = (fmt === 'mp3' || fmt === 'm4a' || fmt === 'wav') ? 99 : (fmt === 'flac' ? 92 : 86);
      const bd = String(cfg.bitDepth || 'auto');
      if (bd === 's24' || bd === 'flt') { qual += 2; if (isLossless) comp -= 6; }
      let edit = isLossless ? 99 : (brNum >= 256 ? 88 : 78);
      if (bd === 's24' || bd === 'flt') edit += 3;
      return {
        qual: clamp(qual, 35, 100),
        comp: clamp(comp, 10, 96),
        speed: clamp(speed, 40, 99),
        compat: clamp(compat, 60, 99),
        edit: clamp(edit, 40, 99),
        batt: clamp(speed + 2, 50, 99)
      };
    }

    // Image
    const fmt = String(cfg.fmt || 'webp').toLowerCase();
    const q = Number(cfg.qual != null ? cfg.qual : 85);
    const scale = String(cfg.scale || 'original');
    const cs = String(cfg.colorSpace || 'srgb_444');
    let qual = fmt === 'png' ? 100 : q;
    if (scale === '1080') qual -= 8;
    else if (scale === '720') qual -= 16;
    if (cs === 'srgb_420') qual -= 3;
    let comp = fmt === 'png' ? 28 : (108 - q * 0.4 + (fmt === 'avif' ? 14 : (fmt === 'webp' ? 8 : (fmt === 'heic' ? 10 : 0))));
    if (scale !== 'original') comp += 10;
    const speed = fmt === 'avif' ? 42 : (fmt === 'heic' ? 68 : 92);
    const compat = (fmt === 'jpg' || fmt === 'png') ? 99 : (fmt === 'webp' ? 94 : (fmt === 'heic' ? 78 : 70));
    const edit = fmt === 'png' ? 99 : (q >= 90 ? 90 : 80);
    const batt = fmt === 'avif' ? 68 : 95;
    return {
      qual: clamp(qual, 25, 100),
      comp: clamp(comp, 20, 98),
      speed: clamp(speed, 25, 99),
      compat: clamp(compat, 45, 99),
      edit: clamp(edit, 35, 99),
      batt: clamp(batt, 40, 99)
    };
  }

  INFO_DICT['Denoise / Sharpen'] = INFO_DICT['Denoise / Sharpen (-vf)'];

  function renderBarsHtml(bars) {
    return `
      <div class="mbar-col"><div class="mbar-head"><span>Quality Preserved</span><span>${bars.qual}%</span></div><div class="mbar-track"><div class="mbar-fill" style="width:${bars.qual}%; background:var(--emerald);"></div></div></div>
      <div class="mbar-col"><div class="mbar-head"><span>Size Compressed</span><span>${bars.comp}%</span></div><div class="mbar-track"><div class="mbar-fill" style="width:${bars.comp}%; background:var(--gold);"></div></div></div>
      <div class="mbar-col"><div class="mbar-head"><span>Processing Speed</span><span>${bars.speed}%</span></div><div class="mbar-track"><div class="mbar-fill" style="width:${bars.speed}%; background:var(--crimson);"></div></div></div>
      <div class="mbar-col"><div class="mbar-head"><span>Compatibility</span><span>${bars.compat}%</span></div><div class="mbar-track"><div class="mbar-fill" style="width:${bars.compat}%; background:#38bdf8;"></div></div></div>
      <div class="mbar-col"><div class="mbar-head"><span>Raw Fidelity</span><span>${bars.edit}%</span></div><div class="mbar-track"><div class="mbar-fill" style="width:${bars.edit}%; background:#a855f7;"></div></div></div>
      <div class="mbar-col"><div class="mbar-head"><span>Battery Efficiency</span><span>${bars.batt}%</span></div><div class="mbar-track"><div class="mbar-fill" style="width:${bars.batt}%; background:#22c55e;"></div></div></div>
    `;
  }

  global.VaultInfoDict = INFO_DICT;
  global.VaultPresetMetrics = { computeBars: computeBars, renderBarsHtml: renderBarsHtml };
})(window);
