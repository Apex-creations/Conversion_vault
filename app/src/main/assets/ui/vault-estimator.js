/**
 * Conversion Vault · Unified Multi-Stage Performance Estimator (v2.2.55)
 *
 * Single source of truth for Video, Audio, Image, and Batch estimation.
 * Strict 5-stage physical pipeline order:
 *   1. Effective Timeline & Frame Counts (Trim, Speed, Source FPS vs Target FPS, VFR->CFR)
 *   2. Exact Source & Target Pixel Resolution (via VaultFrame.resolveTargetDims)
 *   3. Real Device Hardware Profile & Independent HW/SW Routing (Decode & Encode separately)
 *   4. Stage-by-Stage Time & Pipeline Combination (Decode + Filter/CV Grade/LUT + Encode + Audio + Thermal)
 *   5. Bitrate-First Output Size (Source Compression Density x Target Model + Maxrate Cap + Audio + Mux)
 */
(function (global) {
  'use strict';

  let _histCalCache = null;
  let _histCalTs = 0;

  function clamp(v, lo, hi) {
    return Math.max(lo, Math.min(hi, v));
  }

  function parseTimeSec(val) {
    if (val == null) return null;
    const s = String(val).trim();
    if (!s || /^end$/i.test(s) || /^auto$/i.test(s)) return null;
    if (/^\d+(?:\.\d+)?$/.test(s)) return parseFloat(s);
    const parts = s.split(':').map(Number);
    if (parts.some(isNaN)) return null;
    if (parts.length === 3) return parts[0] * 3600 + parts[1] * 60 + parts[2];
    if (parts.length === 2) return parts[0] * 60 + parts[1];
    return null;
  }

  function normCodecName(raw) {
    const s = String(raw || '').toLowerCase();
    if (!s || s === 'none' || s === '—') return 'unknown';
    if (s.includes('av1') || s.includes('av01') || s.includes('svtav1')) return 'av1';
    if (s.includes('265') || s.includes('hevc') || s.includes('hvc1') || s.includes('hev1')) return 'hevc';
    if (s.includes('vp9')) return 'vp9';
    if (s.includes('vp8')) return 'vp8';
    if (s.includes('264') || s.includes('avc')) return 'h264';
    if (s.includes('prores')) return 'prores';
    if (s.includes('mjpeg') || s.includes('motion jpeg')) return 'mjpeg';
    if (s.includes('mpeg4') || s.includes('mp4v') || s.includes('xvid') || s.includes('divx')) return 'mpeg4';
    if (s.includes('mpeg2') || s.includes('mpeg1')) return 'mpeg2';
    return 'h264';
  }

  function inferExt(name) {
    const m = String(name || '').toLowerCase().match(/\.([a-z0-9]+)$/);
    return m ? m[1] : '';
  }

  function getDeviceProfile(envOverride) {
    const env = envOverride || {};
    let st = {};
    let tel = {};
    try {
      if (global.AndroidBridge && typeof global.AndroidBridge.getSettings === 'function') {
        st = JSON.parse(global.AndroidBridge.getSettings() || '{}') || {};
      }
    } catch (_) {}
    try {
      if (global.AndroidBridge && typeof global.AndroidBridge.getDeviceTelemetry === 'function') {
        tel = JSON.parse(global.AndroidBridge.getDeviceTelemetry() || '{}') || {};
      }
    } catch (_) {}

    const defMode = (st.hwPreference === 'sw_quality' || st.hwPreference === 'sw_hq') ? 'sw' : 'hw';
    const decPref = (env.decPref === 'sw' || env.decPref === 'hw')
      ? env.decPref
      : ((st.decodePreference === 'sw' || st.decodePreference === 'hw') ? st.decodePreference : defMode);
    const encPref = (env.encPref === 'sw' || env.encPref === 'hw')
      ? env.encPref
      : ((st.encodePreference === 'sw' || st.encodePreference === 'hw') ? st.encodePreference : defMode);

    const benchFps = Number(env.benchFps) > 0
      ? Number(env.benchFps)
      : (Number(st.benchFps) > 0 ? Number(st.benchFps) : 0);

    const codecs = env.codecs || tel.codecs || null;
    const totalCores = clamp(Number(tel.totalCores) || 8, 2, 16);
    const maxCpuGHz = clamp(Number(tel.maxCpuGHz) || 2.8, 1.4, 4.6);
    const isLowEndHw = Boolean(tel.isLowEndHw);
    const storageStr = String(tel.storageType || '').toLowerCase();
    let storageIO_MBs = 380;
    if (storageStr.includes('ufs 4')) storageIO_MBs = 1600;
    else if (storageStr.includes('ufs 3')) storageIO_MBs = 1050;
    else if (storageStr.includes('ufs 2') || storageStr.includes('ufs')) storageIO_MBs = 520;
    else if (storageStr.includes('emmc')) storageIO_MBs = 165;
    else if (isLowEndHw) storageIO_MBs = 200;

    // Extract real MediaCodec maxInstances & 10-bit hints if present
    let maxHwInstances = 2;
    if (codecs && Array.isArray(codecs.details)) {
      const encInsts = codecs.details
        .filter(d => d && d.hardwareAccelerated && String(d.role || '').toLowerCase().includes('enc') && Number(d.maxInstances) > 0)
        .map(d => Number(d.maxInstances));
      if (encInsts.length > 0) maxHwInstances = clamp(Math.min.apply(null, encInsts), 1, 8);
    }

    return {
      decPref,
      encPref,
      benchFps,
      codecs,
      totalCores,
      maxCpuGHz,
      isLowEndHw,
      storageIO_MBs,
      maxHwInstances,
      hasTelemetry: Boolean(tel && (tel.soc || tel.totalCores || tel.codecs)),
      hasBench: benchFps > 0
    };
  }

  // Per-(codec, hw/sw) history calibration so AV1 never pollutes H.264 estimates
  function getPerCodecCalibration() {
    const now = Date.now();
    if (_histCalCache && (now - _histCalTs) < 15000) return _histCalCache;
    const buckets = {};
    try {
      const jobsRaw = (global.AndroidBridge && typeof global.AndroidBridge.getJobs === 'function')
        ? global.AndroidBridge.getJobs('', '')
        : ((global.AndroidBridge && typeof global.AndroidBridge.getAllJobs === 'function') ? global.AndroidBridge.getAllJobs() : '');
      if (jobsRaw) {
        const jobs = JSON.parse(jobsRaw || '[]') || [];
        jobs.forEach(j => {
          const st = String((j && j.status) || '').toUpperCase();
          const mt = String((j && j.mediaType) || '').toLowerCase();
          if (!j || (st !== 'DONE' && st !== 'COMPLETED') || mt !== 'video') return;
          const args = String(j.commandArgs || '');
          if (args.includes('-c:v copy') || args.includes('-c copy')) return;
          const dur = Number(j.sourceDurationSec || 0);
          const wallSec = (Number(j.completedAt || 0) - Number(j.startedAt || 0)) / 1000;
          if (dur < 2 || wallSec < 0.8 || wallSec > 7200) return;

          const isHw = args.includes('mediacodec');
          let codecKey = 'libx264';
          if (args.includes('libsvtav1') || args.includes('av1_mediacodec')) codecKey = 'libsvtav1';
          else if (args.includes('libx265') || args.includes('hevc_mediacodec')) codecKey = 'libx265';
          else if (args.includes('libvpx-vp9')) codecKey = 'libvpx-vp9';

          let outW = 1920, outH = 1080, outFps = 30;
          try {
            const p = j.presetCfg ? JSON.parse(j.presetCfg) : null;
            if (p) {
              if (p.scale === '720') { outW = 1280; outH = 720; }
              else if (p.scale === '480') { outW = 854; outH = 480; }
              else if (p.scale === '2160' || p.scale === '4k') { outW = 3840; outH = 2160; }
              if (p.fps && p.fps !== 'original') outFps = parseFloat(p.fps) || 30;
            }
          } catch (_) {}

          const effFps = (dur * outFps) / wallSec;
          const pxNorm = (outW * outH) / (1920 * 1080);
          const fps1080 = effFps * pxNorm;
          if (!(fps1080 > 0.3 && fps1080 < 500)) return;

          const k = codecKey + (isHw ? '_hw' : '_sw');
          if (!buckets[k]) buckets[k] = [];
          buckets[k].push(fps1080);
        });
      }
    } catch (_) {}

    const out = {};
    Object.keys(buckets).forEach(k => {
      const arr = buckets[k].slice().sort((a, b) => a - b);
      out[k] = { n: arr.length, fps1080: arr[Math.floor(arr.length / 2)] };
    });
    _histCalCache = out;
    _histCalTs = now;
    return out;
  }

  function computeCpuPower(profile, cores, threads, codec) {
    const coreKey = String(cores || 'auto');
    const th = clamp(Number(threads) || 6, 1, 16);

    // Core affinity multiplier (reflects real big.LITTLE mobile IPC + clock gap)
    let coreMult = 1.0;
    if (coreKey === '4-7') coreMult = 0.80;      // Perf cores only (high IPC, fewer threads)
    else if (coreKey === '0-3') coreMult = 0.46; // Efficiency cores (much lower clock & IPC)
    else if (coreKey === '7') coreMult = 0.28;   // Single prime core

    // Codec-aware thread scaling (Amdahl tapering on mobile cores)
    const maxUseThreads = coreKey === '7' ? 1 : (coreKey === '0-3' || coreKey === '4-7' ? Math.min(th, 4) : Math.min(th, profile.totalCores));
    let threadMult;
    if (codec === 'libsvtav1') {
      threadMult = maxUseThreads <= 1 ? 0.30 : (maxUseThreads <= 4 ? 0.58 : (maxUseThreads <= 6 ? 0.80 : 1.0));
    } else if (codec === 'libx265') {
      threadMult = maxUseThreads <= 1 ? 0.32 : (maxUseThreads <= 4 ? 0.62 : (maxUseThreads <= 6 ? 0.83 : 1.0));
    } else {
      threadMult = maxUseThreads <= 1 ? 0.34 : (maxUseThreads <= 4 ? 0.65 : (maxUseThreads <= 6 ? 0.85 : 1.0));
    }

    // Real device SoC frequency factor (normalized to 2.8 GHz reference)
    const ghzFactor = clamp(profile.maxCpuGHz / 2.8, 0.55, 1.45);
    const hwTier = profile.isLowEndHw ? 0.78 : 1.0;

    return clamp(coreMult * threadMult * (profile.hasBench ? 1.0 : ghzFactor * hwTier), 0.14, 1.65);
  }

  function deviceSupportsHwDecode(profile, srcCodec, is10Bit) {
    const c = profile.codecs;
    if (srcCodec === 'unknown') return c ? Boolean(c.h264HwDecode || c.hevcHwDecode) : true;
    if (!c) return srcCodec === 'h264' || srcCodec === 'hevc' || srcCodec === 'vp9' || srcCodec === 'av1';
    if (srcCodec === 'h264') return is10Bit ? Boolean(c.h264_10bitHwDecode) : Boolean(c.h264HwDecode);
    if (srcCodec === 'hevc') return is10Bit ? Boolean(c.hevc10bitHwDecode !== undefined ? c.hevc10bitHwDecode : c.hevcHwDecode) : Boolean(c.hevcHwDecode);
    if (srcCodec === 'av1') return Boolean(c.av1HwDecode);
    if (srcCodec === 'vp9') return Boolean(c.vp9HwDecode);
    return false;
  }

  function deviceSupportsHwEncode(profile, targetCodec, target10Bit) {
    const c = profile.codecs;
    if (targetCodec === 'libx264') {
      if (target10Bit) return false;
      return c ? Boolean(c.h264HwEncode) : true;
    }
    if (targetCodec === 'libx265') {
      return c ? Boolean(c.hevcHwEncode) : true;
    }
    // Current FFmpeg MediaCodec pipeline supports H.264/HEVC HW encode
    return false;
  }

  function resolveVideoTargetDims(srcW, srcH, cfg) {
    const w = srcW > 0 ? srcW : 1920;
    const h = srcH > 0 ? srcH : 1080;
    if (global.VaultFrame && typeof global.VaultFrame.resolveTargetDims === 'function') {
      try {
        const d = global.VaultFrame.resolveTargetDims(w, h, cfg);
        if (d && d.w > 0 && d.h > 0) return { w: d.w, h: d.h, px: d.w * d.h };
      } catch (_) {}
    }
    const sc = String(cfg.scale || 'original');
    if (sc === 'original' || !sc) return { w, h, px: w * h };
    const m = sc.match(/^(\d+)/);
    const shortTarget = m ? parseInt(m[1], 10) : 0;
    if (!shortTarget) return { w, h, px: w * h };
    const ratio = w / h;
    if (w >= h) {
      const th = shortTarget;
      const tw = Math.round((th * ratio) / 2) * 2;
      return { w: tw, h: th, px: tw * th };
    }
    const tw = shortTarget;
    const th = Math.round((tw / ratio) / 2) * 2;
    return { w: tw, h: th, px: tw * th };
  }

  function hasCvGradeOrLut(cfg) {
    if (!cfg) return false;
    if (cfg.lutPath || cfg.lutFile) return true;
    if (cfg.lut && cfg.lut !== 'none') return true;
    if (cfg.gradeSpec && String(cfg.gradeSpec).trim()) return true;
    return false;
  }

  function estimateVideo(file, cfg, opts) {
    const f = file || {};
    const c = cfg || {};
    const o = opts || {};
    const profile = getDeviceProfile(o.env);
    const cal = getPerCodecCalibration();

    const srcMB = Number(f.sizeMB) > 0 ? Number(f.sizeMB) : 0;
    const rawDur = Number(f.durSec) > 0 ? Number(f.durSec) : 0;
    if (srcMB <= 0 && rawDur <= 0) {
      return {
        sec: 0, outMB: 0, fpsLbl: 'Probing file...', speedLbl: 'Probing...', rt: '—',
        ramMB: 0, isHw: false, isHwDec: false, battRate: 18, confidence: 'pending',
        breakdown: null
      };
    }

    const srcDur = rawDur > 0 ? rawDur : Math.max(1, srcMB * 0.8);
    const srcFps = Number(f.fps) > 0 ? Number(f.fps) : 30;
    const srcW = Number(f.width) > 0 ? Number(f.width) : 1920;
    const srcH = Number(f.height) > 0 ? Number(f.height) : 1080;
    const srcPx = srcW * srcH;
    const srcCodec = normCodecName(f.videoCodec || f.vCodec || f.codec);
    const srcPixFmt = String(f.pixFmt || '').toLowerCase();
    const src10Bit = Boolean(f.isHdr) || srcPixFmt.includes('10le') || srcPixFmt.includes('10be') || srcPixFmt.includes('p010');

    // =========================================================================
    // STAGE 1: Effective Timeline & Frame Counts (Trim -> Speed -> Target FPS)
    // =========================================================================
    const trimStart = parseTimeSec(c.trimStart);
    const trimEnd = parseTimeSec(c.trimEnd);
    const effStart = (trimStart != null && trimStart >= 0 && trimStart < srcDur) ? trimStart : 0;
    const effEnd = (trimEnd != null && trimEnd > effStart && trimEnd <= srcDur) ? trimEnd : srcDur;
    const trimmedDur = Math.max(0.2, effEnd - effStart);

    const speedMult = clamp(parseFloat(c.speed) || 1.0, 0.25, 4.0);
    const outDur = Math.max(0.15, trimmedDur / speedMult);
    const outFps = (c.fps && c.fps !== 'original') ? clamp(parseFloat(c.fps) || srcFps, 5, 240) : srcFps;

    const decodedFrames = trimmedDur * srcFps;
    const encodedFrames = outDur * outFps;
    const fpsRatio = outFps / Math.max(1, srcFps);

    // =========================================================================
    // STAGE 2: Exact Source & Target Pixel Resolution
    // =========================================================================
    const targetDims = resolveVideoTargetDims(srcW, srcH, c);
    const targetPx = targetDims.px;
    const ref1080Px = 1920 * 1080;
    const srcPxNorm = srcPx / ref1080Px;
    const tgtPxNorm = targetPx / ref1080Px;

    // =========================================================================
    // STAGE 3: Device Capability & Independent HW/SW Routing (Decode vs Encode)
    // =========================================================================
    const targetCodec = String(c.codec || 'libx264');
    const target10Bit = String(c.pixfmt || 'yuv420p').includes('10');
    const isOddSrc = (f.width > 0 && f.height > 0) && (f.width % 2 !== 0 || f.height % 2 !== 0);
    const cpuPower = computeCpuPower(profile, o.cores, o.threads, targetCodec);
    const workerContention = clamp(Number(o.cpuContention) || 1.0, 0.35, 1.0);
    const effCpuPower = cpuPower * workerContention;

    // Stream Copy fast path (storage I/O bound + optional audio re-encode)
    if (targetCodec === 'copy') {
      const trimFrac = clamp(trimmedDur / Math.max(0.1, srcDur), 0.01, 1.0);
      const copyBaseMB = Math.max(0.05, srcMB * trimFrac);
      const audioReenc = c.audioCodec && c.audioCodec !== 'copy' && c.audioCodec !== 'none';
      const ioSec = (copyBaseMB * 1.4) / Math.max(80, profile.storageIO_MBs);
      if (audioReenc) {
        const audSpeed = (c.audioNorm && c.audioNorm !== 'none' ? 32 : 75) * effCpuPower;
        const audSec = Math.max(0.25, trimmedDur / Math.max(8, audSpeed));
        const sec = Math.max(0.35, ioSec + audSec + 0.2);
        const audBrK = c.audioCodec === 'flac' ? 850 : (parseInt(c.audioBr, 10) || 192);
        const srcAudMB = (192 * trimmedDur) / 8000;
        const tgtAudMB = (audBrK * trimmedDur) / 8000;
        const outMB = Math.max(0.05, copyBaseMB - srcAudMB + tgtAudMB);
        return {
          sec, outMB,
          fpsLbl: 'Stream Copy · Audio CPU', speedLbl: 'Video Copy · Audio CPU',
          rt: trimmedDur > 0 ? ((trimmedDur / sec).toFixed(1) + 'x RT') : 'Fast',
          ramMB: 115, isHw: false, isHwDec: false, battRate: 11,
          cpuSec: audSec, hwSec: 0,
          confidence: profile.hasTelemetry ? 'calibrated' : 'approx',
          breakdown: { decIsHw: false, encIsHw: false, decSec: 0, filterSec: 0, encSec: 0, audioSec: audSec, ioSec }
        };
      }
      const sec = Math.max(0.18, ioSec + 0.12);
      const outMB = (c.audioCodec === 'none') ? Math.max(0.05, copyBaseMB * 0.94) : copyBaseMB;
      return {
        sec, outMB,
        fpsLbl: 'Fast Stream Copy (I/O)', speedLbl: 'Stream Copy',
        rt: 'Instant', ramMB: 85, isHw: false, isHwDec: false, battRate: 6,
        cpuSec: 0, hwSec: 0,
        confidence: profile.hasTelemetry ? 'calibrated' : 'approx',
        breakdown: { decIsHw: false, encIsHw: false, decSec: 0, filterSec: 0, encSec: 0, audioSec: 0, ioSec }
      };
    }

    // Independent Decode Engine Resolution (hard-lock only on structural HW impossibility)
    const decReasons = [];
    if (profile.decPref !== 'hw') decReasons.push('User SW Decode');
    if (c.forceSoftware) decReasons.push('Per-clip SW');
    if (f.isInterlaced) decReasons.push('Interlaced');
    if (isOddSrc) decReasons.push('Odd resolution');
    if (!deviceSupportsHwDecode(profile, srcCodec, src10Bit)) decReasons.push('No HW ' + srcCodec.toUpperCase() + (src10Bit ? ' 10-bit' : '') + ' decode');
    const decIsHw = decReasons.length === 0;

    // Independent Encode Engine Resolution (hard-lock only on structural HW impossibility)
    const encReasons = [];
    if (profile.encPref !== 'hw') encReasons.push('User SW Encode');
    if (c.forceSoftware) encReasons.push('Per-clip SW');
    if (!deviceSupportsHwEncode(profile, targetCodec, target10Bit)) encReasons.push('SW-only codec');
    if (Number(c.crf) === 0 || c.rcMode === 'lossless') encReasons.push('Lossless CRF 0');
    if (String(c.gop) === '1') encReasons.push('All-I (-g 1)');
    if (c.pixfmt === 'yuv422p') encReasons.push('4:2:2 pixel format');
    if (f.isInterlaced) encReasons.push('Interlaced');
    if (isOddSrc) encReasons.push('Odd resolution');
    const encIsHw = encReasons.length === 0;

    // Soft advisory flags (VFR / 10-bit HDR) modeled as overhead without collapsing all 4 HW/SW modes
    const hwRiskReasons = [];
    if (f.isVfr) hwRiskReasons.push('VFR input');
    if (f.isHdr) hwRiskReasons.push('10-bit HDR');

    // =========================================================================
    // STAGE 4: Independent Stage Times (Decode + Filter/CV Grade + Encode + Audio)
    // =========================================================================
    // 4A. Decode Time (works on decodedFrames at srcPx!)
    const srcCodecDecCost = {
      av1: 2.35, hevc: 1.72, vp9: 1.62, h264: 1.0, vp8: 0.90, prores: 0.72, mjpeg: 0.65, mpeg4: 0.62, mpeg2: 0.58, unknown: 1.05
    }[srcCodec] || 1.0;
    let decFps;
    if (decIsHw) {
      const hwDecBase1080 = srcCodec === 'av1' ? 145 : (srcCodec === 'hevc' ? 185 : 230);
      decFps = Math.max(18, (hwDecBase1080 / Math.max(0.25, srcPxNorm)) * (src10Bit ? 0.82 : 1.0) * (profile.isLowEndHw ? 0.72 : 1.0));
    } else {
      const swDecBase1080 = (profile.hasBench ? Math.max(45, profile.benchFps * 2.4) : 115) * effCpuPower;
      decFps = Math.max(4, (swDecBase1080 / Math.max(0.25, srcPxNorm)) / (srcCodecDecCost * (src10Bit ? 1.35 : 1.0)));
    }
    const decSec = decodedFrames / Math.max(1, decFps);

    // 4B. Filter, Orientation, Scale & CV Grade (.cube / .cvgrade) Time
    let filterCostPerFrame1080 = 0; // ms per 1080p frame on reference CPU
    const orient = String(c.orient || 'keep');
    if (orient !== 'keep' && orient !== 'auto') filterCostPerFrame1080 += 1.6 * srcPxNorm;
    if (targetPx !== srcPx) filterCostPerFrame1080 += 2.2 * Math.max(srcPxNorm, tgtPxNorm);
    if (c.aspect && c.aspect !== 'source') {
      if (c.fitMode === 'blur') filterCostPerFrame1080 += 11.5 * tgtPxNorm; // split + boxblur + overlay is heavy!
      else filterCostPerFrame1080 += 1.1 * tgtPxNorm;
    }
    const hasLut = hasCvGradeOrLut(c);
    if (hasLut) {
      // Trilinear 3D LUT (.cube) runs per pixel on CPU at targetPx
      const hasExtraFx = Boolean(c.fxSummary || (c.gradeSpec && String(c.gradeSpec).length > 40));
      filterCostPerFrame1080 += (hasExtraFx ? 24.0 : 18.5) * tgtPxNorm;
    }
    const vf = String(c.vfilter || 'none');
    if (vf.includes('nlmeans')) filterCostPerFrame1080 += 38.0 * tgtPxNorm;
    else if (vf.includes('hqdn3d')) filterCostPerFrame1080 += 8.5 * tgtPxNorm;
    else if (vf.includes('yadif') || vf.includes('bwdif')) filterCostPerFrame1080 += 6.5 * srcPxNorm;
    else if (vf !== 'none' && vf !== '') filterCostPerFrame1080 += 4.2 * tgtPxNorm;
    if (src10Bit !== target10Bit) filterCostPerFrame1080 += 2.4 * tgtPxNorm;
    if (f.isVfr && ((c.fps && c.fps !== 'original') || encIsHw)) filterCostPerFrame1080 += 1.4 * srcPxNorm;
    if (c.subMode === 'burn') filterCostPerFrame1080 += 3.8 * tgtPxNorm;
    if (c.stabEnabled) {
      // Pass 2 vidstabtransform warp (+ optional unsharp post-sharpen) runs on CPU per frame
      filterCostPerFrame1080 += (c.stabSharpen ? 11.5 : 8.5) * tgtPxNorm;
    }

    // CPU filter frames (filters before fps run on decodedFrames; LUT/FX run on encodedFrames)
    const filterFrames = Math.max(encodedFrames, (filterCostPerFrame1080 > 0 ? Math.min(decodedFrames, encodedFrames * 1.15) : encodedFrames));
    const filterSec = filterCostPerFrame1080 > 0
      ? ((filterFrames * (filterCostPerFrame1080 / 1000)) / Math.max(0.22, effCpuPower))
      : 0;

    // Pass 1 vidstabdetect motion analysis time (runs sequentially before Pass 2 on CPU)
    let stabPass1Sec = 0;
    if (c.stabEnabled) {
      const stabAcc = clamp(Number(c.stabAccuracy) || 15, 1, 15);
      const accFactor = 0.65 + (stabAcc / 15) * 0.55;
      // 4K caps stepsize >= 12 / accuracy <= 12 to prevent phone hangs, scaling sub-linearly vs raw pixels
      const stabPxScale = srcPxNorm >= 3.2 ? (srcPxNorm * 0.72) : srcPxNorm;
      const detectMsPerFrame1080 = 16.5 * accFactor * stabPxScale;
      const detectCpuSec = (decodedFrames * (detectMsPerFrame1080 / 1000)) / Math.max(0.22, effCpuPower * 0.75);
      stabPass1Sec = decSec + detectCpuSec;
    }

    // 4C. Encode Time (works on encodedFrames at targetPx!)
    let encFps;
    if (encIsHw) {
      let hwBase1080 = targetCodec === 'libx265' ? 120 : 165;
      const hwCal = cal[targetCodec + '_hw'];
      if (hwCal && hwCal.n >= 2) {
        hwBase1080 = hwBase1080 * 0.50 + clamp(hwCal.fps1080, 40, 260) * 0.50;
      }
      if (profile.isLowEndHw) hwBase1080 *= 0.68;
      // Zero-copy Surface-to-Surface (HW Dec -> HW Enc) runs faster than ByteBuffer input (SW Dec -> HW Enc)
      const hwInputPathMult = !decIsHw ? 0.88 : (filterSec > 0.05 ? 0.92 : 1.0);
      encFps = Math.max(12, (hwBase1080 * hwInputPathMult) / Math.max(0.25, tgtPxNorm));
    } else {
      // Software CPU encode: benchmark-grounded + per-codec history calibration
      let swBase1080 = profile.hasBench ? Math.max(8, profile.benchFps * 0.54) : 17;
      const swCal = cal[targetCodec + '_sw'];
      if (swCal && swCal.n >= 2) {
        // Normalize calibrated fps back to medium-equivalent baseline
        swBase1080 = swBase1080 * 0.45 + clamp(swCal.fps1080, 3, 75) * 0.55;
      }
      const preSpeedMap = {
        ultrafast: 2.90, superfast: 2.15, veryfast: 1.65, faster: 1.38,
        fast: 1.22, medium: 1.0, slow: 0.48, slower: 0.28, veryslow: 0.14
      };
      const preMult = preSpeedMap[String(c.preset || 'fast').toLowerCase()] || 1.0;
      const codecSpeedMult = targetCodec === 'libx265' ? 0.41 : (targetCodec === 'libsvtav1' ? 0.26 : (targetCodec === 'libvpx-vp9' ? 0.36 : 1.0));
      const bit10Mult = target10Bit ? 0.48 : 1.0;
      const gopMult = String(c.gop) === '1' ? 1.28 : 1.0;
      const bfMult = (Number(c.bframes) === 0) ? 1.14 : 1.0;
      const refsMult = (Number(c.refs) >= 5) ? 0.84 : 1.0;
      // When SW Decode shares CPU cores & L2/L3 cache with SW Encode, encoder loses ~12% throughput
      const decContentionMult = decIsHw ? 1.0 : 0.88;
      encFps = Math.max(0.35, (swBase1080 * preMult * codecSpeedMult * bit10Mult * gopMult * bfMult * refsMult * decContentionMult * effCpuPower) / Math.max(0.25, tgtPxNorm));
    }
    const encSec = encodedFrames / Math.max(0.2, encFps);

    // 4D. Audio Stream Time
    let audioSec = 0;
    if (c.audioCodec && c.audioCodec !== 'copy' && c.audioCodec !== 'none') {
      const normHeavy = (c.audioNorm && c.audioNorm !== 'none') ? 0.42 : 1.0;
      audioSec = outDur / Math.max(10, 95 * normHeavy * effCpuPower);
    }

    // 4E. Pipeline Combination (CPU stages add; HW stages overlap in parallel)
    const cpuSecRaw = (decIsHw ? 0 : decSec) + filterSec + (encIsHw ? 0 : encSec) + audioSec;
    const hwSecRaw = Math.max(decIsHw ? decSec : 0, encIsHw ? encSec : 0);
    // Unified-memory DMA-BUF / ByteBuffer transfer penalty when crossing HW <-> CPU boundary
    let transferSec = 0;
    if (!decIsHw && encIsHw) {
      // SW Decode -> MediaCodec HW Encode (CPU YUV upload into MediaCodec ByteBuffer)
      transferSec = encodedFrames / Math.max(120, 1150 / Math.max(0.25, tgtPxNorm));
    } else if (decIsHw && !encIsHw) {
      // MediaCodec HW Decode -> SW CPU Encode (hwdownload to CPU memory)
      transferSec = decodedFrames / Math.max(150, 1450 / Math.max(0.25, srcPxNorm));
    } else if (decIsHw && encIsHw && filterSec > 0.05) {
      // HW Dec -> CPU filter/LUT -> HW Enc (round-trip download + upload)
      transferSec = encodedFrames / Math.max(110, 950 / Math.max(0.25, tgtPxNorm));
    }
    const ioSec = (srcMB / Math.max(80, profile.storageIO_MBs)) * 0.45;

    // Sustained mobile thermal throttling (applied LAST, only on sustained CPU work)
    const priorCpuSec = Math.max(0, Number(o.priorCpuSec) || 0);
    const totalCpuExposure = priorCpuSec + cpuSecRaw;
    let thermalMult = 1.0;
    if (cpuSecRaw > 10) {
      if (totalCpuExposure > 240) thermalMult = 1.24;
      else if (totalCpuExposure > 90) thermalMult = 1.14;
      else if (totalCpuExposure > 45) thermalMult = 1.06;
    }
    const cpuSec = (cpuSecRaw + stabPass1Sec) * thermalMult;
    const sec = Math.max(0.28, Math.max(cpuSecRaw * thermalMult, hwSecRaw) + (stabPass1Sec * thermalMult) + transferSec + ioSec + 0.22);
    const effPipelineFps = encodedFrames / Math.max(0.1, sec);

    // =========================================================================
    // STAGE 5: Bitrate-First Output Size (Source Density x Target Model + Audio)
    // =========================================================================
    const srcMbps = Number(f.bitrate) > 10000
      ? (Number(f.bitrate) / 1000000)
      : ((srcMB * 8) / Math.max(0.5, srcDur));

    // Source codec efficiency relative to H.264 (tells us true visual detail density)
    const srcCodecEff = {
      av1: 1.48, hevc: 1.32, vp9: 1.24, h264: 1.0, vp8: 0.88, mpeg4: 0.62, mpeg2: 0.45, mjpeg: 0.34, prores: 0.26, unknown: 1.0
    }[srcCodec] || 1.0;
    const srcH264EquivMbps = Math.max(0.25, srcMbps * srcCodecEff);

    // Target natural bitrate for H.264 medium CRF 20 at targetPx & outFps (~5.8 Mbps for 1080p30)
    const crfNum = c.crf != null ? Number(c.crf) : 20;
    const isLossless = (c.rcMode === 'lossless' || crfNum === 0);
    const tgtCodecSize = targetCodec === 'libsvtav1' ? 0.56 : (targetCodec === 'libx265' ? 0.66 : (targetCodec === 'libvpx-vp9' ? 0.72 : 1.0));
    const preSizeMap = {
      ultrafast: 1.42, superfast: 1.24, veryfast: 1.12, faster: 1.05,
      fast: 1.02, medium: 1.0, slow: 0.92, slower: 0.87, veryslow: 0.83
    };
    const presetSizeMult = encIsHw ? 1.18 : (preSizeMap[String(c.preset || 'fast').toLowerCase()] || 1.0);
    const crfMult = isLossless ? 4.4 : Math.pow(2, (20 - crfNum) / 6.2);
    const bit10SizeMult = target10Bit ? 0.91 : 1.0;
    const gopSizeMult = String(c.gop) === '1' ? 1.85 : 1.0;
    const bfSizeMult = (Number(c.bframes) === 0) ? 1.15 : 1.0;
    // Duplicate frames from bumping FPS up (e.g. 30 -> 60 CFR) compress cheaply (~0.35x per extra frame)
    const fpsSizeScale = fpsRatio > 1.05 ? Math.pow(fpsRatio, 0.38) : Math.pow(Math.max(0.2, fpsRatio), 0.72);

    const naturalTargetMbps = 5.8
      * Math.pow(Math.max(0.12, tgtPxNorm), 0.78)
      * Math.pow(Math.max(0.3, srcFps / 30), 0.65)
      * fpsSizeScale
      * tgtCodecSize
      * presetSizeMult
      * crfMult
      * bit10SizeMult
      * gopSizeMult
      * bfSizeMult;

    // Blend with source visual complexity ceiling so crushed sources don't invent infinite detail,
    // while still accurately showing file GROWTH when transcoding tiny HEVC/AV1 -> H.264 CRF 18!
    const srcScaledDetailMbps = srcH264EquivMbps * Math.pow(Math.min(1.5, targetPx / Math.max(1, srcPx)), 0.65);
    const complexityFactor = clamp(Math.pow(srcScaledDetailMbps / 6.0, 0.42), 0.45, 2.25);
    let estVideoMbps = naturalTargetMbps * complexityFactor;

    // Respect CRF Cap (maxrate) ceiling
    if (c.rcMode === 'crf_cap' && Number(c.maxrate) > 0) {
      estVideoMbps = Math.min(estVideoMbps, Number(c.maxrate) * 0.92);
    }

    const videoMB = (estVideoMbps * outDur) / 8;

    // Audio MB
    let audioMB = 0;
    if (c.audioCodec !== 'none') {
      let aKbps = 192;
      if (c.audioCodec === 'copy') aKbps = Number(f.audioBitrate) > 0 ? (Number(f.audioBitrate) / 1000) : 160;
      else if (c.audioCodec === 'flac') aKbps = 850;
      else if (c.audioCodec === 'pcm_s16le') aKbps = 1411;
      else aKbps = parseInt(c.audioBr, 10) || 192;
      if (c.audioCh === '5.1' && c.audioCodec !== 'copy') aKbps *= 1.6;
      audioMB = (aKbps * outDur) / 8000;
    }

    const outMB = Math.max(0.08, (videoMB + audioMB) * 1.015);

    // RAM & Battery
    const ramBase = (decIsHw && encIsHw) ? 130 : (encIsHw ? 170 : (decIsHw ? 185 : 210));
    const ramMB = Math.round(ramBase + tgtPxNorm * (encIsHw ? 110 : 215) * (targetCodec === 'libx265' || targetCodec === 'libsvtav1' ? 1.32 : 1.0) + (hasLut ? 45 : 0));
    const th = Number(o.threads) || 6;
    const swBatt = th <= 4 ? 18 : (th <= 6 ? 23 : 28);
    const battRate = (decIsHw && encIsHw) ? 10 : (encIsHw ? 14.5 : (decIsHw ? Math.max(14, swBatt - 3) : swBatt));

    const modePrefix = (decIsHw && encIsHw)
      ? '⚡ HW Dec · HW Enc ~'
      : (encIsHw ? 'CPU Dec · ⚡ HW Enc ~' : (decIsHw ? '⚡ HW Dec · CPU Enc ~' : 'CPU SW Dec+Enc ~'));
    const fpsStr = effPipelineFps < 10 ? effPipelineFps.toFixed(1) : String(Math.round(effPipelineFps));
    const confidence = (profile.hasBench && f.probed) ? 'calibrated' : 'approx';

    return {
      sec,
      outMB,
      fpsLbl: modePrefix + fpsStr + ' fps',
      speedLbl: modePrefix + fpsStr + ' fps',
      rt: outDur > 0 ? ((outDur / sec).toFixed(2) + 'x RT') : '—',
      ramMB,
      isHw: encIsHw,
      isHwDec: decIsHw,
      battRate,
      cpuSec,
      hwSec: hwSecRaw,
      confidence,
      breakdown: {
        decIsHw, encIsHw, decReasons, encReasons, hwRiskReasons,
        decSec, filterSec, encSec, audioSec, ioSec, transferSec,
        thermalMult, srcMbps, estVideoMbps, targetDims
      }
    };
  }

  function estimateAudio(file, cfg, opts) {
    const f = file || {};
    const c = cfg || {};
    const o = opts || {};
    const profile = getDeviceProfile(o.env);
    const cpuPower = computeCpuPower(profile, o.cores, o.threads, 'audio');
    const effCpu = cpuPower * clamp(Number(o.cpuContention) || 1.0, 0.35, 1.0);

    const srcMB = Number(f.sizeMB) > 0 ? Number(f.sizeMB) : 0.1;
    const rawDur = Number(f.durSec) > 0 ? Number(f.durSec) : Math.max(1, (srcMB * 8000) / 192);
    const speedMult = clamp(parseFloat(c.speed) || 1.0, 0.5, 2.0);
    const outDur = Math.max(0.2, rawDur / speedMult);

    const fmt = String(c.fmt || 'opus').toLowerCase();
    const srcExt = inferExt(f.name);
    const sr = (c.ar && c.ar !== 'keep') ? (parseInt(c.ar, 10) || 48000) : (Number(f.sampleRate) || 48000);
    const chNum = c.channels === 'mono' ? 1 : (c.channels === '5.1' ? 6 : 2);
    const bitDepth = c.bitDepth === 's24' ? 24 : 16;

    // Speed model (x realtime)
    const encRtBase = { wav: 420, flac: 145, mp3: 115, m4a: 130, aac: 130, opus: 95 }[fmt] || 110;
    const hasLoudnorm = Boolean(c.loudnorm || c.af === 'loudnorm' || c.filter === 'loudnorm');
    const hasFilter = Boolean((c.af && c.af !== 'none') || (c.filter && c.filter !== 'none') || (c.gain && c.gain !== '0dB'));
    const filterFactor = hasLoudnorm ? 0.34 : (hasFilter ? 0.72 : 1.0);
    const srFactor = 48000 / Math.max(22050, sr);
    const chFactor = 2 / Math.max(1, chNum);

    const rtSpeed = Math.max(8, encRtBase * filterFactor * srFactor * chFactor * effCpu);
    const ioSec = (srcMB / Math.max(80, profile.storageIO_MBs)) * 0.5;
    const cpuSec = outDur / rtSpeed;
    const sec = Math.max(0.22, cpuSec + ioSec + 0.14);

    // Output size model
    let outMB;
    if (fmt === 'wav') {
      outMB = (sr * (bitDepth / 8) * chNum * outDur) / (1024 * 1024);
    } else if (fmt === 'flac') {
      const pcmMB = (sr * (bitDepth / 8) * chNum * outDur) / (1024 * 1024);
      // Lossless compress ratio depends on source complexity (already-lossy MP3/Opus compresses less tightly in FLAC)
      const flacRatio = (srcExt === 'wav' || srcExt === 'flac') ? 0.56 : 0.64;
      outMB = pcmMB * flacRatio;
    } else {
      const brKbps = parseInt(c.br, 10) || 192;
      outMB = ((brKbps * outDur) / 8000) * 1.02;
    }

    return {
      sec,
      outMB: Math.max(0.03, outMB),
      fpsLbl: '~' + Math.round(outDur / Math.max(0.05, sec)) + 'x RT · ' + fmt.toUpperCase(),
      speedLbl: '~' + Math.round(outDur / Math.max(0.05, sec)) + 'x RT',
      rt: Math.round(outDur / Math.max(0.05, sec)) + 'x RT',
      ramMB: hasLoudnorm ? 95 : 65,
      isHw: false,
      isHwDec: false,
      battRate: 12,
      cpuSec,
      hwSec: 0,
      confidence: f.durSec > 0 ? 'calibrated' : 'approx',
      breakdown: { decIsHw: false, encIsHw: false, hasLoudnorm, fmt }
    };
  }

  function estimateImage(file, cfg, opts) {
    const f = file || {};
    const c = cfg || {};
    const o = opts || {};
    const profile = getDeviceProfile(o.env);
    const cpuPower = computeCpuPower(profile, o.cores, o.threads, 'image');
    const effCpu = cpuPower * clamp(Number(o.cpuContention) || 1.0, 0.35, 1.0);

    const srcMB = Number(f.sizeMB) > 0 ? Number(f.sizeMB) : 0.5;
    const srcW = Number(f.width) > 0 ? Number(f.width) : 0;
    const srcH = Number(f.height) > 0 ? Number(f.height) : 0;
    const srcMp = (srcW > 0 && srcH > 0) ? ((srcW * srcH) / 1000000) : Math.max(1.5, srcMB * 3.2);

    const maxEdge = parseInt(c.scale, 10) || 0;
    const longestSrc = Math.max(srcW, srcH) || Math.round(Math.sqrt(srcMp * 1000000 * 1.33));
    const scaleLinear = (maxEdge > 0 && longestSrc > maxEdge) ? (maxEdge / longestSrc) : 1.0;
    const outMp = Math.max(0.1, srcMp * scaleLinear * scaleLinear);

    const fmt = String(c.fmt || c.format || 'webp').toLowerCase();
    const qual = clamp(Number(c.qual != null ? c.qual : (c.quality != null ? c.quality : 85)), 10, 100);
    const qNorm = qual / 100;
    const srcExt = inferExt(f.name);

    // Time model (decode + resize + CV Grade/LUT + encode)
    const srcDecMsPerMp = (srcExt === 'avif' || srcExt === 'heic' || srcExt === 'heif') ? 38 : (srcExt === 'dng' || srcExt === 'raw' ? 55 : 14);
    const encMsPerMp = fmt === 'avif' ? 235 : (fmt === 'heic' ? 75 : (fmt === 'webp' ? 42 : (fmt === 'png' ? 32 : 18)));
    const hasLut = hasCvGradeOrLut(c);
    const lutMsPerMp = hasLut ? 52 : 0;
    const resizeMsPerMp = scaleLinear < 0.99 ? 12 : 0;
    const rotMsPerMp = (c.orient && c.orient !== 'keep' && c.orient !== 'auto') ? 8 : 0;

    const cpuMs = (srcMp * (srcDecMsPerMp + rotMsPerMp) + outMp * (encMsPerMp + lutMsPerMp + resizeMsPerMp)) / Math.max(0.25, effCpu);
    const ioSec = (srcMB / Math.max(80, profile.storageIO_MBs)) * 0.4;
    const cpuSec = cpuMs / 1000;
    const sec = Math.max(0.10, cpuSec + ioSec + 0.08);

    // Size model (bits-per-pixel curve blended with source density)
    const srcDensity = clamp(srcMB / Math.max(0.5, srcMp * 0.25), 0.55, 1.85);
    const qCurve = Math.pow(qNorm, 1.65);
    let outMB;
    if (fmt === 'png') {
      outMB = outMp * 0.92 * clamp(srcDensity, 0.72, 1.45);
    } else if (fmt === 'avif') {
      outMB = outMp * (0.04 + 0.10 * qCurve) * Math.pow(srcDensity, 0.35);
    } else if (fmt === 'heic') {
      outMB = outMp * (0.05 + 0.14 * qCurve) * Math.pow(srcDensity, 0.38);
    } else if (fmt === 'webp') {
      outMB = outMp * (0.06 + 0.18 * qCurve) * Math.pow(srcDensity, 0.40);
    } else {
      outMB = outMp * (0.09 + 0.30 * qCurve) * Math.pow(srcDensity, 0.42);
    }

    const ramMB = Math.max(28, Math.round(outMp * 4 * 1.6 + (hasLut ? 32 : 0) + (fmt === 'avif' ? 55 : 18)));
    return {
      sec,
      outMB: Math.max(0.02, outMB),
      fpsLbl: (fmt === 'avif' ? 'FFmpeg AVIF' : fmt.toUpperCase()) + (hasLut ? ' + CV Grade' : '') + (srcW && srcH ? (' · ' + srcW + '×' + srcH) : ''),
      speedLbl: fmt.toUpperCase() + (hasLut ? ' + LUT' : ''),
      rt: sec < 1 ? '<1s' : (sec.toFixed(1) + 's'),
      ramMB,
      isHw: false,
      isHwDec: false,
      battRate: 9,
      cpuSec,
      hwSec: 0,
      confidence: (srcW > 0 && srcH > 0) ? 'calibrated' : 'approx',
      breakdown: { decIsHw: false, encIsHw: false, outMp, hasLut, fmt }
    };
  }

  function estimateItem(item, opts) {
    if (!item) return { sec: 0, outMB: 0, speedLbl: '—', ramMB: 0, isHw: false, cpuSec: 0 };
    const cat = String(item.cat || 'video').toLowerCase();
    if (cat === 'audio') return estimateAudio(item, item.cfg || {}, opts);
    if (cat === 'image') return estimateImage(item, item.cfg || {}, opts);
    return estimateVideo(item, item.cfg || {}, opts);
  }

  // Real Batch Scheduler Simulation (per-file overrides + N-worker queue + CPU contention + cumulative heat)
  function estimateBatch(items, opts) {
    const o = opts || {};
    const profile = getDeviceProfile(o.env);
    const workers = clamp(Number(o.workers) || 1, 1, 4);
    const active = (items || []).filter(it => it && it.hasPreset && !it.skipped);

    const perItemMap = new Map();
    if (active.length === 0) {
      return {
        totalSec: 0, totalInMB: 0, totalOutMB: 0, peakRamMB: 0, battPct: 0, ioSec: 0,
        activeCount: 0, perItemMap, catStats: {
          video: { count: 0, sec: 0, inMB: 0, outMB: 0 },
          audio: { count: 0, sec: 0, inMB: 0, outMB: 0 },
          image: { count: 0, sec: 0, inMB: 0, outMB: 0 }
        }
      };
    }

    const catStats = {
      video: { count: 0, sec: 0, inMB: 0, outMB: 0 },
      audio: { count: 0, sec: 0, inMB: 0, outMB: 0 },
      image: { count: 0, sec: 0, inMB: 0, outMB: 0 }
    };

    const workerFreeAt = new Array(workers).fill(0);
    const workerCpuAcc = new Array(workers).fill(0);
    const jobRams = [];
    let totalInMB = 0;
    let totalOutMB = 0;
    let totalBattSecWeighted = 0;

    // Contention factor when running multiple workers concurrently on shared mobile CPU
    const cpuContention = workers <= 1 ? 1.0 : (workers === 2 ? 0.62 : 0.45);
    const hwCap = Math.max(1, profile.maxHwInstances);

    active.forEach((item, idx) => {
      // Pick earliest available worker
      let wIdx = 0;
      for (let i = 1; i < workers; i++) {
        if (workerFreeAt[i] < workerFreeAt[wIdx]) wIdx = i;
      }

      const est = estimateItem(item, Object.assign({}, o, {
        priorCpuSec: workerCpuAcc[wIdx],
        cpuContention: (workers > 1 && idx < active.length) ? cpuContention : 1.0
      }));

      // If parallel workers exceed device HW MediaCodec maxInstances, extra HW job waits/contends
      let jobSec = est.sec;
      if (workers > hwCap && est.isHw) {
        jobSec *= (workers / hwCap) * 0.85;
      }

      // Startup/muxing transition gap between sequential files on the same worker
      const gapSec = workerFreeAt[wIdx] > 0 ? 0.25 : 0;
      workerFreeAt[wIdx] += gapSec + jobSec;
      workerCpuAcc[wIdx] += (est.cpuSec || 0);

      perItemMap.set(item.id, est);
      jobRams.push(est.ramMB || 120);

      const inMB = Number(item.sizeMB) > 0 ? Number(item.sizeMB) : 0;
      totalInMB += inMB;
      totalOutMB += est.outMB;
      totalBattSecWeighted += (jobSec / 3600) * (est.battRate || 16);

      const cKey = catStats[item.cat] ? item.cat : 'video';
      catStats[cKey].count++;
      catStats[cKey].sec += jobSec;
      catStats[cKey].inMB += inMB;
      catStats[cKey].outMB += est.outMB;
    });

    const totalSec = Math.max.apply(null, workerFreeAt);
    jobRams.sort((a, b) => b - a);
    const peakRamMB = Math.round(jobRams.slice(0, workers).reduce((s, v) => s + v, 0));
    const ioSec = Math.max(0.02, (totalInMB + totalOutMB) / Math.max(120, profile.storageIO_MBs * 1.4));
    const battPct = Math.max(0.1, totalBattSecWeighted);

    return {
      totalSec,
      totalInMB,
      totalOutMB,
      peakRamMB,
      battPct,
      ioSec,
      activeCount: active.length,
      perItemMap,
      catStats
    };
  }

  global.VaultEstimator = {
    version: '2.2.55',
    getDeviceProfile,
    getPerCodecCalibration,
    computeCpuPower,
    estimateVideo,
    estimateAudio,
    estimateImage,
    estimateItem,
    estimateBatch
  };
})(typeof window !== 'undefined' ? window : globalThis);
