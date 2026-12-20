
  function escapeFfmpegFilterPath(p) {
    return String(p || '')
      .replace(/\\/g, '\\\\')
      .replace(/:/g, '\\:')
      .replace(/'/g, "\\'")
      .replace(/\[/g, '\\[')
      .replace(/\]/g, '\\]')
      .replace(/,/g, '\\,')
      .replace(/;/g, '\\;');
  }

  function buildAtempoChain(speedVal) {
    let sp = parseFloat(speedVal);
    if (!Number.isFinite(sp) || sp <= 0 || Math.abs(sp - 1.0) < 0.001) return [];
    sp = Math.max(0.125, Math.min(8.0, sp));
    const chain = [];
    while (sp < 0.5) {
      chain.push('atempo=0.5');
      sp = sp / 0.5;
    }
    while (sp > 2.0) {
      chain.push('atempo=2.0');
      sp = sp / 2.0;
    }
    if (Math.abs(sp - 1.0) >= 0.001) {
      chain.push('atempo=' + sp.toFixed(4).replace(/\.?0+$/, ''));
    }
    return chain;
  }

  function sanitizeSampleRateForCodec(arVal, codecName) {
    if (!arVal || arVal === 'keep') return '';
    const num = parseInt(String(arVal), 10);
    if (!Number.isFinite(num) || num <= 0) return '';
    if (codecName === 'libopus' || codecName === 'opus') {
      const validOpus = [8000, 12000, 16000, 24000, 48000];
      const snapped = validOpus.includes(num) ? num : 48000;
      return ' -ar ' + snapped;
    }
    return ' -ar ' + num;
  }

  function resolveSafeContainerVideoCodec(ext, vCodec) {
    if (vCodec === 'copy') return 'copy';
    const e = String(ext || 'mp4').toLowerCase();
    if (e === 'webm' && vCodec !== 'libvpx-vp9' && vCodec !== 'libsvtav1' && vCodec !== 'libaom-av1') return 'libvpx-vp9';
    if ((e === 'ts' || e === 'avi' || e === 'flv' || e === '3gp') && (vCodec === 'libvpx-vp9' || vCodec === 'libsvtav1' || vCodec === 'libaom-av1' || (e !== 'ts' && vCodec === 'libx265'))) return 'libx264';
    return vCodec;
  }

  function resolveSafeContainerAudioCodec(ext, aCodec, vCodec, speedVal, hasAudioFilter) {
    let eff = aCodec || 'aac';
    const e = String(ext || 'mp4').toLowerCase();
    const spNum = parseFloat(speedVal);
    const hasSpeed = vCodec !== 'copy' && Number.isFinite(spNum) && Math.abs(spNum - 1.0) > 0.001;
    if ((hasSpeed || hasAudioFilter) && eff === 'copy') {
      eff = e === 'webm' ? 'libopus' : 'aac';
    }
    if (e === 'webm' && eff !== 'none' && eff !== 'libopus' && eff !== 'libvorbis') {
      eff = 'libopus';
    }
    if ((e === 'mp4' || e === 'm4v' || e === '3gp') && (eff === 'pcm_s16le' || eff === 'pcm_s24le' || eff === 'libvorbis')) {
      eff = 'aac';
    }
    if (e === 'mov' && eff === 'libvorbis') {
      eff = 'aac';
    }
    if (e === 'ts' && (eff === 'flac' || eff === 'libvorbis' || eff === 'pcm_s16le')) {
      eff = 'aac';
    }
    return eff;
  }

  function resolveSafeTuneFlag(vCodec, tuneVal) {
    const t = String(tuneVal || 'none').toLowerCase();
    if (!t || t === 'none') return '';
    if (vCodec === 'libx264') {
      return ['film', 'animation', 'grain', 'stillimage', 'fastdecode', 'zerolatency', 'psnr', 'ssim'].includes(t) ? (' -tune ' + t) : '';
    }
    if (vCodec === 'libx265') {
      return ['psnr', 'ssim', 'grain', 'zerolatency', 'fastdecode', 'animation'].includes(t) ? (' -tune ' + t) : '';
    }
    return '';
  }

  function resolveSafeSubFlag(ext, subMode) {
    if (subMode === 'strip') return ' -sn';
    if (subMode === 'burn') return ' -sn -cv_burn_subs';
    if (subMode === 'copy') {
      if (ext === 'mp4' || ext === 'mov') return ' -c:s mov_text';
      if (ext === 'webm') return ' -sn';
      return ' -c:s copy';
    }
    return '';
  }

  const HDR_TONEMAP_FILTER = 'zscale=t=linear:npl=100,format=gbrpf32le,zscale=p=bt709,tonemap=tonemap=hable:desat=0,zscale=t=bt709:m=bt709:r=tv';

  function buildCvGradeFilters(gradeId, targetPixFmt) {
    const out = [];
    if (!gradeId || gradeId === 'none' || typeof window.AndroidBridge === 'undefined') return out;
    const is10Bit = String(targetPixFmt || '').toLowerCase().includes('10le');
    try {
      if (typeof window.AndroidBridge.resolveGradeExecution === 'function') {
        const res = JSON.parse(window.AndroidBridge.resolveGradeExecution(String(gradeId)) || '{}');
        if (res && res.ok) {
          const fx = res.fx || {};
          const dnMode = String(fx.denoise || 'off').toLowerCase();
          if (dnMode === 'light' || dnMode === '1') out.push('hqdn3d=1.6:1.2:3.0:2.5');
          else if (dnMode === 'medium' || dnMode === '2') out.push('hqdn3d=3.0:2.2:5.0:4.0');
          if (res.cubePath) out.push("lut3d=file='" + escapeFfmpegFilterPath(res.cubePath) + "':interp=tetrahedral");
          const cl = Number(fx.clarity || 0);
          const sh = Number(fx.sharpness || 0);
          const ha = Number(fx.halation || 0);
          const bl = Number(fx.bloom || 0);
          const gr = Number(fx.grain || 0);
          const vg = Number(fx.vignette || 0);
          const ng = Number.isFinite(Number(fx.noiseGuard)) ? Math.max(0, Math.min(1, Number(fx.noiseGuard))) : 0.50;
          const ngDamp = ng > 0.50 ? (1.0 - (ng - 0.50) * 0.45) : 1.0;
          if (cl > 0.01) out.push('unsharp=7:7:' + Math.min(1.5, cl * 1.4 * ngDamp).toFixed(2) + ':7:7:0');
          if (sh > 0.01) out.push('cas=strength=' + Math.min(1, sh * ngDamp).toFixed(2));
          // Stage 7: True Optical Halation & Atmospheric Bloom (10-bit gbrp10le for 10-bit presets, rgb24 for 8-bit)
          const hasOptical = (ha > 0.01 || bl > 0.01);
          if (hasOptical) {
            const maxV = is10Bit ? 1023 : 255;
            const halThresh = Number.isFinite(Number(fx.halThresh)) ? Math.max(0.20, Math.min(0.90, Number(fx.halThresh))) : 0.56;
            const halRadius = Number.isFinite(Number(fx.halRadius)) ? Math.max(0.30, Math.min(2.50, Number(fx.halRadius))) : 1.00;
            const halHue = Number.isFinite(Number(fx.halHue)) ? Math.max(-25, Math.min(45, Number(fx.halHue))) : 0;
            const bloomThresh = Number.isFinite(Number(fx.bloomThresh)) ? Math.max(0.20, Math.min(0.90, Number(fx.bloomThresh))) : 0.56;
            const bloomRadius = Number.isFinite(Number(fx.bloomRadius)) ? Math.max(0.30, Math.min(2.50, Number(fx.bloomRadius))) : 1.00;
            const haTh = Math.round(halThresh * maxV);
            const blTh = Math.round(bloomThresh * maxV);
            const haBlur = Math.max(1, Math.min(8, Math.round(2 * halRadius)));
            const blBlur = Math.max(1, Math.min(10, Math.round(3 * bloomRadius)));
            const hueNorm = (halHue + 25) / 70;
            const haG = (0.32 + hueNorm * 1.15).toFixed(2);
            const haB = (0.12 + hueNorm * 0.16).toFixed(2);
            let optGraph = is10Bit ? 'format=gbrp10le' : 'format=rgb24';
            if (ha > 0.01) {
              const haOp = Math.min(0.85, ha * 0.78).toFixed(3);
              optGraph += ",split[cvhb][cvhg];[cvhg]scale=max(2\\,trunc(iw/4)*2):max(2\\,trunc(ih/4)*2):flags=fast_bilinear,lutrgb=r='clip((val-" + haTh + ")*2.4,0," + maxV + ")':g='clip((val-" + haTh + ")*" + haG + ",0," + maxV + ")':b='clip((val-" + haTh + ")*" + haB + ",0," + maxV + ")',boxblur=" + haBlur + ":1[cvhr];[cvhr][cvhb]scale2ref=flags=bilinear[cvhrr][cvhbr];[cvhbr][cvhrr]blend=all_mode=screen:all_opacity=" + haOp;
            }
            if (bl > 0.01) {
              const blOp = Math.min(0.75, bl * 0.65).toFixed(3);
              optGraph += ",split[cvbb][cvbg];[cvbg]scale=max(2\\,trunc(iw/4)*2):max(2\\,trunc(ih/4)*2):flags=fast_bilinear,lutrgb=r='clip((val-" + blTh + ")*2.2,0," + maxV + ")':g='clip((val-" + blTh + ")*2.2,0," + maxV + ")':b='clip((val-" + blTh + ")*2.2,0," + maxV + ")',boxblur=" + blBlur + ":1[cvbr];[cvbr][cvbb]scale2ref=flags=bilinear[cvbrr][cvbbr];[cvbbr][cvbrr]blend=all_mode=screen:all_opacity=" + blOp;
            }
            out.push(optGraph);
            // Lock BT.709 TV matrix after RGB optical blend when Grain is Off (prevents default BT.601 fallback on RGB -> YUV)
            if (gr <= 0.01) {
              out.push('scale=out_color_matrix=bt709:out_range=tv');
            }
          }
          // Stage 8: Organic Luma-Only Film Grain (convert RGB -> BT.709 YUV first so c0s hits Luma Y, never Red!)
          if (gr > 0.01) {
            out.push('scale=out_color_matrix=bt709:out_range=tv,format=' + (is10Bit ? 'yuv420p10le' : 'yuv420p'));
            out.push('noise=c0s=' + Math.max(1, Math.round(gr * 20)) + ':c0f=t+u:c1s=0:c2s=0');
          }
          if (vg > 0.01) {
            const vFea = Number.isFinite(Number(fx.vigFeather)) ? Math.max(0.10, Math.min(1.0, Number(fx.vigFeather))) : 0.50;
            const vRnd = Number.isFinite(Number(fx.vigRound)) ? Math.max(0.0, Math.min(1.0, Number(fx.vigRound))) : 0.50;
            const vCx = Number.isFinite(Number(fx.vigCenterX)) ? Math.max(0.15, Math.min(0.85, Number(fx.vigCenterX))) : 0.50;
            const vCy = Number.isFinite(Number(fx.vigCenterY)) ? Math.max(0.15, Math.min(0.85, Number(fx.vigCenterY))) : 0.50;
            const vDenom = Math.max(2.2, (6.5 - vg * 3.8) * (0.78 + vFea * 0.44)).toFixed(2);
            const isDefaultVig = Math.abs(vRnd - 0.50) < 0.01 && Math.abs(vCx - 0.50) < 0.01 && Math.abs(vCy - 0.50) < 0.01 && Math.abs(vFea - 0.50) < 0.01;
            if (isDefaultVig) {
              out.push('vignette=PI/' + Math.max(2.4, 6.5 - vg * 3.8).toFixed(2));
            } else {
              const vAsp = (1.55 - vRnd * 0.55).toFixed(2);
              out.push('vignette=angle=PI/' + vDenom + ':x0=w*' + vCx.toFixed(2) + ':y0=h*' + vCy.toFixed(2) + ':aspect=' + vAsp);
            }
          }
          return out;
        }
      }
      if (typeof window.AndroidBridge.resolveLutPath === 'function') {
        const p = String(window.AndroidBridge.resolveLutPath(String(gradeId)) || '').trim();
        if (p) out.push("lut3d=file='" + escapeFfmpegFilterPath(p) + "':interp=tetrahedral");
      }
    } catch (_) {}
    return out;
  }

  function hasAnyActiveVideoFilter(vCfg) {
    if (!vCfg || typeof vCfg !== 'object') return false;
    if (vCfg.lut && vCfg.lut !== 'none') return true;
    if (vCfg.stabEnabled) return true;
    if (vCfg.vfilter && vCfg.vfilter !== 'none') return true;
    if (vCfg.pixfmt === 'tonemap') return true;
    if (vCfg.speed && String(vCfg.speed) !== '1.0') return true;
    if (vCfg.scale && vCfg.scale !== 'original') return true;
    if (vCfg.aspect && vCfg.aspect !== 'source') return true;
    if (vCfg.orient && vCfg.orient !== 'keep' && vCfg.orient !== 'auto') return true;
    if (vCfg.subMode === 'burn') return true;
    return false;
  }

  function hasAnyActiveAudioFilter(vCfg) {
    if (!vCfg || typeof vCfg !== 'object') return false;
    if (vCfg.audioNorm === 'loudnorm') return true;
    if (vCfg.audioGain && vCfg.audioGain !== '0dB') return true;
    if (vCfg.audioAr && vCfg.audioAr !== 'keep') return true;
    if (vCfg.audioCh && vCfg.audioCh !== 'keep') return true;
    return false;
  }

  function buildOrderedVideoFilters(vCfg, allowGrade) {
    const vfList = [];
    // 1. Deinterlace FIRST before any scaling, rotation, or stabilization
    if (vCfg.vfilter === 'yadif') vfList.push('yadif');
    // 2. HDR-to-SDR Tonemap BEFORE scaling or color grading so 10-bit highlights never clip
    if (vCfg.pixfmt === 'tonemap') vfList.push(HDR_TONEMAP_FILTER);
    // 3. Orientation & Rotation before spatial filters and framing
    if (window.VaultFrame && typeof window.VaultFrame.buildOrientFilters === 'function') {
      window.VaultFrame.buildOrientFilters(vCfg).forEach(f => vfList.push(f));
    }
    const padOrBlur = !!(window.VaultFrame && typeof window.VaultFrame.isPadOrBlurFraming === 'function' && window.VaultFrame.isPadOrBlurFraming(vCfg));
    const gradeFilters = (vCfg.lut && vCfg.lut !== 'none' && allowGrade) ? buildCvGradeFilters(vCfg.lut, vCfg.pixfmt || vCfg.pixFmt || '') : [];
    const hasGradeDenoise = gradeFilters.some(f => f.startsWith('hqdn3d='));
    const hasGradeClarity = gradeFilters.some(f => f.startsWith('unsharp=') || f.startsWith('cas='));

    // 4. Spatial Denoise before sharpening/grading (skip if Color Lab Pre-LUT Denoise already runs hqdn3d)
    if (!hasGradeDenoise) {
      if (vCfg.vfilter === 'hqdn3d_light') vfList.push('hqdn3d=1.5:1.5:3:3');
      else if (vCfg.vfilter === 'hqdn3d') vfList.push('hqdn3d=4:3:6:4.5');
    }

    const sharpFilter = (vCfg.vfilter === 'unsharp' && !hasGradeClarity) ? 'unsharp=5:5:0.8:5:5:0.0' : '';

    if (padOrBlur) {
      // 5a. Color grade & sharpen BEFORE black-bar pad or blurred-BG framing so bars stay pure black
      if (sharpFilter) vfList.push(sharpFilter);
      gradeFilters.forEach(f => vfList.push(f));
      if (window.VaultFrame && typeof window.VaultFrame.buildResizeFilters === 'function') {
        window.VaultFrame.buildResizeFilters(vCfg).forEach(f => vfList.push(f));
      }
    } else {
      // 5b. Scale/Crop before sharpening & 3D LUT for faster processing & crisp post-scale detail
      if (window.VaultFrame && typeof window.VaultFrame.buildResizeFilters === 'function') {
        window.VaultFrame.buildResizeFilters(vCfg).forEach(f => vfList.push(f));
      }
      if (sharpFilter) vfList.push(sharpFilter);
      gradeFilters.forEach(f => vfList.push(f));
    }

    // 6. Playback speed (PTS remap) last before subtitles
    if (vCfg.speed && String(vCfg.speed) !== '1.0') {
      const sp = parseFloat(vCfg.speed) || 1.0;
      vfList.push('setpts=' + (1 / sp).toFixed(3) + '*PTS');
    }
    return vfList;
  }

  function resolveSafeProfileAndPixFmt(vCodec, vCfg) {
    const rcMode = String(vCfg.rcMode || 'crf_only');
    const pixFmtEff = (vCfg.pixfmt === 'tonemap' || !vCfg.pixfmt) ? 'yuv420p' : vCfg.pixfmt;
    const rawProf = String(vCfg.profile || 'auto').toLowerCase();
    let pixFmtFinal = ((rawProf === 'high10' && vCodec === 'libx264') || (rawProf === 'main10' && vCodec === 'libx265')) ? 'yuv420p10le' : pixFmtEff;
    let safeProf = rawProf;

    // Guard against x264/x265 profile vs lossless / 10-bit / 4:2:2 rejections
    if (rcMode === 'lossless' && vCodec === 'libx264') {
      safeProf = 'auto';
    } else if (pixFmtFinal === 'yuv422p' && vCodec === 'libx264') {
      safeProf = 'auto';
    } else if (pixFmtFinal === 'yuv420p10le') {
      if (vCodec === 'libx264' && safeProf !== 'high10') safeProf = 'auto';
      if (vCodec === 'libx265' && safeProf !== 'main10') safeProf = 'auto';
    }
    const profileFlag = (vCodec === 'libx264' && ['baseline', 'main', 'high', 'high10'].includes(safeProf)) ? (' -profile:v ' + safeProf)
      : ((vCodec === 'libx265' && ['main', 'main10'].includes(safeProf)) ? (' -profile:v ' + safeProf) : '');
    return { profileFlag, pixFmtFinal, safeProf };
  }


  window.VaultFrame = (function () {
    const LONG_EDGE = { '2160': 3840, '1440': 2560, '1080': 1920, '720': 1280, '480': 854 };
    const ASPECT_RATIOS = {
      '9:16': [9, 16],
      '4:5': [4, 5],
      '1:1': [1, 1],
      '16:9': [16, 9],
      '21:9': [21, 9]
    };
    const VALID_SCALES = ['original', '2160', '1440', '1080', '720', '480'];
    const VALID_ASPECTS = ['source', '9:16', '4:5', '1:1', '16:9', '21:9'];
    const VALID_FITS = ['crop', 'pad', 'blur'];
    const VALID_ORIENTS = ['keep', 'auto', '90cw', '90ccw', '180', 'hflip', 'vflip'];
    const VALID_RULES = ['adaptive', 'max_long'];
    const VALID_POLICIES = ['both', 'downscale', 'upscale'];

    function roundEven(n) {
      return Math.max(2, Math.round(n / 2) * 2);
    }

    function normalize(cfg) {
      const c = (cfg && typeof cfg === 'object') ? cfg : {};
      let rawScale = String(c.scale || 'original').toLowerCase().replace(/p$/, '');
      let aspect = String(c.aspect || 'source');
      let fitMode = String(c.fitMode || '');
      let migratedLegacy = false;
      if (rawScale === '1080_v') {
        rawScale = '1080'; aspect = '9:16'; migratedLegacy = true;
      } else if (rawScale === '1080_45') {
        rawScale = '1080'; aspect = '4:5'; migratedLegacy = true;
      } else if (rawScale === '1080_sq') {
        rawScale = '1080'; aspect = '1:1'; migratedLegacy = true;
      }
      const scale = VALID_SCALES.includes(rawScale) ? rawScale : 'original';
      if (!VALID_ASPECTS.includes(aspect)) aspect = 'source';
      if (!VALID_FITS.includes(fitMode)) fitMode = migratedLegacy ? 'pad' : 'crop';
      const orient = VALID_ORIENTS.includes(String(c.orient || 'keep')) ? String(c.orient || 'keep') : 'keep';
      const scaleRule = VALID_RULES.includes(String(c.scaleRule || 'adaptive')) ? String(c.scaleRule || 'adaptive') : 'adaptive';
      const resizePolicy = VALID_POLICIES.includes(String(c.resizePolicy || 'both')) ? String(c.resizePolicy || 'both') : 'both';
      return { scale, aspect, fitMode, orient, scaleRule, resizePolicy };
    }

    function applyNormalized(cfg) {
      if (!cfg || typeof cfg !== 'object') return normalize(cfg);
      const n = normalize(cfg);
      cfg.scale = n.scale;
      cfg.aspect = n.aspect;
      cfg.fitMode = n.fitMode;
      cfg.orient = n.orient;
      cfg.scaleRule = n.scaleRule;
      cfg.resizePolicy = n.resizePolicy;
      return n;
    }

    function resolveTargetDims(scale, aspect, scaleRule) {
      const s = String(scale || 'original').toLowerCase().replace(/p$/, '');
      const sNum = parseInt(s, 10);
      if (!sNum || !LONG_EDGE[s]) return null;
      const ar = ASPECT_RATIOS[aspect];
      if (!ar) {
        return { w: LONG_EDGE[s], h: sNum };
      }
      const arW = ar[0], arH = ar[1];
      if (scaleRule === 'max_long') {
        const L = LONG_EDGE[s];
        if (arW >= arH) return { w: L, h: roundEven((L * arH) / arW) };
        return { w: roundEven((L * arW) / arH), h: L };
      }
      if (arW <= arH) return { w: sNum, h: roundEven((sNum * arH) / arW) };
      return { w: roundEven((sNum * arW) / arH), h: sNum };
    }

    function buildOrigAspectFilter(arW, arH, fitMode) {
      const rExpr = arW + '/' + arH;
      const invExpr = arH + '/' + arW;
      if (fitMode === 'pad') {
        return 'pad=if(gt(iw/ih\\,' + rExpr + ')\\,trunc(iw/2)*2\\,trunc(ih*' + rExpr + '/2)*2):if(gt(iw/ih\\,' + rExpr + ')\\,trunc(iw*' + invExpr + '/2)*2\\,trunc(ih/2)*2):(ow-iw)/2:(oh-ih)/2:color=black,setsar=1';
      }
      if (fitMode === 'blur') {
        return 'split[cv_bg][cv_fg];' +
          '[cv_bg]scale=if(gt(iw/ih\\,' + rExpr + ')\\,trunc(iw/2)*2\\,trunc(ih*' + rExpr + '/2)*2):if(gt(iw/ih\\,' + rExpr + ')\\,trunc(iw*' + invExpr + '/2)*2\\,trunc(ih/2)*2):flags=bilinear,boxblur=luma_radius=min(20\\,min(w\\,h)/4):luma_power=2:chroma_radius=min(20\\,min(cw\\,ch)/4):chroma_power=2[cv_bg2];' +
          '[cv_fg]scale=trunc(iw/2)*2:trunc(ih/2)*2[cv_fg2];' +
          '[cv_bg2][cv_fg2]overlay=(W-w)/2:(H-h)/2,setsar=1';
      }
      return 'crop=if(gt(iw/ih\\,' + rExpr + ')\\,trunc(ih*' + rExpr + '/2)*2\\,trunc(iw/2)*2):if(gt(iw/ih\\,' + rExpr + ')\\,trunc(ih/2)*2\\,trunc(iw*' + invExpr + '/2)*2),setsar=1';
    }

    function buildOrientFilters(vCfg) {
      const n = normalize(vCfg);
      const out = [];
      if (n.orient === '90cw') out.push('transpose=1');
      else if (n.orient === '90ccw') out.push('transpose=2');
      else if (n.orient === '180') out.push('transpose=1,transpose=1');
      else if (n.orient === 'hflip') out.push('hflip');
      else if (n.orient === 'vflip') out.push('vflip');
      return out;
    }

    function buildResizeFilters(vCfg) {
      const n = normalize(vCfg);
      const out = [];
      const hasScale = n.scale !== 'original' && !!LONG_EDGE[n.scale];
      const ar = ASPECT_RATIOS[n.aspect] || null;

      if (!ar && hasScale) {
        const S = n.scale;
        const L = String(LONG_EDGE[S]);
        if (n.scaleRule === 'max_long') {
          if (n.resizePolicy === 'downscale') {
            out.push('scale=if(gt(iw\\,ih)\\,trunc(min(iw\\,' + L + ')/2)*2\\,-2):if(gt(iw\\,ih)\\,-2\\,trunc(min(ih\\,' + L + ')/2)*2):flags=lanczos');
          } else if (n.resizePolicy === 'upscale') {
            out.push('scale=if(gt(iw\\,ih)\\,trunc(max(iw\\,' + L + ')/2)*2\\,-2):if(gt(iw\\,ih)\\,-2\\,trunc(max(ih\\,' + L + ')/2)*2):flags=lanczos');
          } else {
            out.push('scale=if(gt(iw\\,ih)\\,' + L + '\\,-2):if(gt(iw\\,ih)\\,-2\\,' + L + '):flags=lanczos');
          }
        } else {
          if (n.resizePolicy === 'downscale') {
            out.push('scale=if(gt(iw\\,ih)\\,-2\\,trunc(min(iw\\,' + S + ')/2)*2):if(gt(iw\\,ih)\\,trunc(min(ih\\,' + S + ')/2)*2\\,-2):flags=lanczos');
          } else if (n.resizePolicy === 'upscale') {
            out.push('scale=if(gt(iw\\,ih)\\,-2\\,trunc(max(iw\\,' + S + ')/2)*2):if(gt(iw\\,ih)\\,trunc(max(ih\\,' + S + ')/2)*2\\,-2):flags=lanczos');
          } else {
            out.push('scale=if(gt(iw\\,ih)\\,-2\\,' + S + '):if(gt(iw\\,ih)\\,' + S + '\\,-2):flags=lanczos');
          }
        }
      } else if (ar && !hasScale) {
        out.push(buildOrigAspectFilter(ar[0], ar[1], n.fitMode));
      } else if (ar && hasScale) {
        const dims = resolveTargetDims(n.scale, n.aspect, n.scaleRule);
        const tw = dims.w, th = dims.h;
        if (n.resizePolicy === 'downscale') {
          out.push(buildOrigAspectFilter(ar[0], ar[1], n.fitMode));
          out.push('scale=trunc(min(iw\\,' + tw + ')/2)*2:trunc(min(ih\\,' + th + ')/2)*2:flags=lanczos,setsar=1');
        } else if (n.resizePolicy === 'upscale') {
          out.push(buildOrigAspectFilter(ar[0], ar[1], n.fitMode));
          out.push('scale=trunc(max(iw\\,' + tw + ')/2)*2:trunc(max(ih\\,' + th + ')/2)*2:flags=lanczos,setsar=1');
        } else {
          if (n.fitMode === 'pad') {
            out.push('scale=' + tw + ':' + th + ':force_original_aspect_ratio=decrease:force_divisible_by=2:flags=lanczos,pad=' + tw + ':' + th + ':(ow-iw)/2:(oh-ih)/2:color=black,setsar=1');
          } else if (n.fitMode === 'blur') {
            out.push(
              'split[cv_bg][cv_fg];' +
              '[cv_bg]scale=' + tw + ':' + th + ':force_original_aspect_ratio=increase:flags=lanczos,crop=' + tw + ':' + th + ',boxblur=luma_radius=min(20\\,min(w\\,h)/4):luma_power=2:chroma_radius=min(20\\,min(cw\\,ch)/4):chroma_power=2[cv_bg2];' +
              '[cv_fg]scale=' + tw + ':' + th + ':force_original_aspect_ratio=decrease:force_divisible_by=2:flags=lanczos[cv_fg2];' +
              '[cv_bg2][cv_fg2]overlay=(W-w)/2:(H-h)/2,setsar=1'
            );
          } else {
            out.push('scale=' + tw + ':' + th + ':force_original_aspect_ratio=increase:flags=lanczos,crop=' + tw + ':' + th + ',setsar=1');
          }
        }
      }
      return out;
    }

    function buildFilters(vCfg) {
      return buildOrientFilters(vCfg).concat(buildResizeFilters(vCfg));
    }

    function isPadOrBlurFraming(vCfg) {
      const n = normalize(vCfg);
      return n.aspect !== 'source' && (n.fitMode === 'pad' || n.fitMode === 'blur');
    }

    function formatSpecTag(vCfg) {
      const n = normalize(vCfg);
      const parts = [];
      if (n.scale !== 'original') {
        let sLbl = n.scale + 'p';
        if (n.scaleRule === 'max_long') sLbl += ' MaxEdge';
        if (n.resizePolicy === 'downscale') sLbl += ' ↓Only';
        else if (n.resizePolicy === 'upscale') sLbl += ' ↑Only';
        parts.push(sLbl);
      }
      if (n.aspect !== 'source') {
        const fmLbl = n.fitMode === 'pad' ? 'Bars' : (n.fitMode === 'blur' ? 'BlurBG' : 'Crop');
        parts.push(n.aspect + ' ' + fmLbl);
      }
      if (n.orient !== 'keep') {
        parts.push('Rot:' + n.orient);
      }
      return parts.length ? (' · ' + parts.join(' · ')) : '';
    }

    function renderSectionHtml(draft, attrName) {
      const attr = attrName || 'data-mf';
      const n = applyNormalized(draft);
      const aspectLocked = n.aspect === 'source';
      const scaleLocked = n.scale === 'original';
      return (
        '<div class="adv-sec-lbl sec-frame">' +
          '<svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.3" stroke-linecap="round" stroke-linejoin="round"><rect x="3" y="3" width="18" height="18" rx="2"/><path d="M9 3v18"/><path d="M3 15h18"/></svg>' +
          '<span>Frame, Aspect &amp; Orientation</span>' +
          '<button type="button" class="i-btn sec-info-btn" data-info="Frame, Aspect & Orientation" aria-label="Info about Frame, Aspect & Orientation">i</button>' +
        '</div>' +
        '<div class="field"><label class="lbl-row"><span>Resolution</span><button type="button" class="i-btn" data-info="Resolution" aria-label="Info about Resolution">i</button></label>' +
          '<select ' + attr + '="scale">' +
            '<option value="original"' + (n.scale === 'original' ? ' selected' : '') + '>Keep Original</option>' +
            '<option value="2160"' + (n.scale === '2160' ? ' selected' : '') + '>4K (2160p)</option>' +
            '<option value="1440"' + (n.scale === '1440' ? ' selected' : '') + '>1440p (QHD)</option>' +
            '<option value="1080"' + (n.scale === '1080' ? ' selected' : '') + '>1080p (Full HD)</option>' +
            '<option value="720"' + (n.scale === '720' ? ' selected' : '') + '>720p (HD)</option>' +
            '<option value="480"' + (n.scale === '480' ? ' selected' : '') + '>480p (Compact)</option>' +
          '</select>' +
        '</div>' +
        '<div class="field"><label class="lbl-row"><span>Aspect Ratio</span><button type="button" class="i-btn" data-info="Aspect Ratio" aria-label="Info about Aspect Ratio">i</button></label>' +
          '<select ' + attr + '="aspect">' +
            '<option value="source"' + (n.aspect === 'source' ? ' selected' : '') + '>Keep Source</option>' +
            '<option value="9:16"' + (n.aspect === '9:16' ? ' selected' : '') + '>9:16 (Reels / Shorts)</option>' +
            '<option value="4:5"' + (n.aspect === '4:5' ? ' selected' : '') + '>4:5 (IG Portrait)</option>' +
            '<option value="1:1"' + (n.aspect === '1:1' ? ' selected' : '') + '>1:1 (Square)</option>' +
            '<option value="16:9"' + (n.aspect === '16:9' ? ' selected' : '') + '>16:9 (Widescreen)</option>' +
            '<option value="21:9"' + (n.aspect === '21:9' ? ' selected' : '') + '>21:9 (Cinema)</option>' +
          '</select>' +
        '</div>' +
        '<div class="field' + (aspectLocked ? ' is-auto-locked' : '') + '"><label class="lbl-row"><span>Fit Mode</span><button type="button" class="i-btn" data-info="Fit Mode" aria-label="Info about Fit Mode">i</button></label>' +
          (aspectLocked
            ? '<select ' + attr + '="fitMode" disabled><option value="' + n.fitMode + '" selected>Auto · Source Ratio</option></select>'
            : '<select ' + attr + '="fitMode">' +
                '<option value="crop"' + (n.fitMode === 'crop' ? ' selected' : '') + '>Fill &amp; Center-Crop</option>' +
                '<option value="pad"' + (n.fitMode === 'pad' ? ' selected' : '') + '>Fit with Black Bars</option>' +
                '<option value="blur"' + (n.fitMode === 'blur' ? ' selected' : '') + '>Fit with Blurred BG</option>' +
              '</select>') +
        '</div>' +
        '<div class="field"><label class="lbl-row"><span>Orientation &amp; Rotation</span><button type="button" class="i-btn" data-info="Orientation & Rotation" aria-label="Info about Orientation & Rotation">i</button></label>' +
          '<select ' + attr + '="orient">' +
            '<option value="keep"' + (n.orient === 'keep' ? ' selected' : '') + '>Keep Source</option>' +
            '<option value="auto"' + (n.orient === 'auto' ? ' selected' : '') + '>Auto-Orient (Bake Matrix)</option>' +
            '<option value="90cw"' + (n.orient === '90cw' ? ' selected' : '') + '>Rotate 90° CW</option>' +
            '<option value="90ccw"' + (n.orient === '90ccw' ? ' selected' : '') + '>Rotate 90° CCW</option>' +
            '<option value="180"' + (n.orient === '180' ? ' selected' : '') + '>Rotate 180°</option>' +
            '<option value="hflip"' + (n.orient === 'hflip' ? ' selected' : '') + '>Flip Horizontal</option>' +
            '<option value="vflip"' + (n.orient === 'vflip' ? ' selected' : '') + '>Flip Vertical</option>' +
          '</select>' +
        '</div>' +
        '<div class="field' + (scaleLocked ? ' is-auto-locked' : '') + '"><label class="lbl-row"><span>Scaling Style</span><button type="button" class="i-btn" data-info="Scaling Style" aria-label="Info about Scaling Style">i</button></label>' +
          (scaleLocked
            ? '<select ' + attr + '="scaleRule" disabled><option value="' + n.scaleRule + '" selected>Auto · Original</option></select>'
            : '<select ' + attr + '="scaleRule">' +
                '<option value="adaptive"' + (n.scaleRule === 'adaptive' ? ' selected' : '') + '>Adaptive (Short Edge)</option>' +
                '<option value="max_long"' + (n.scaleRule === 'max_long' ? ' selected' : '') + '>Cap Longest Side</option>' +
              '</select>') +
        '</div>' +
        '<div class="field' + (scaleLocked ? ' is-auto-locked' : '') + '"><label class="lbl-row"><span>Resize Policy</span><button type="button" class="i-btn" data-info="Resize Policy" aria-label="Info about Resize Policy">i</button></label>' +
          (scaleLocked
            ? '<select ' + attr + '="resizePolicy" disabled><option value="' + n.resizePolicy + '" selected>Auto · Original</option></select>'
            : '<select ' + attr + '="resizePolicy">' +
                '<option value="both"' + (n.resizePolicy === 'both' ? ' selected' : '') + '>Scale Up &amp; Down</option>' +
                '<option value="downscale"' + (n.resizePolicy === 'downscale' ? ' selected' : '') + '>Downscale Only</option>' +
                '<option value="upscale"' + (n.resizePolicy === 'upscale' ? ' selected' : '') + '>Upscale Only</option>' +
              '</select>') +
        '</div>'
      );
    }

    return {
      normalize: normalize,
      applyNormalized: applyNormalized,
      resolveTargetDims: resolveTargetDims,
      buildFilters: buildFilters,
      buildOrientFilters: buildOrientFilters,
      buildResizeFilters: buildResizeFilters,
      isPadOrBlurFraming: isPadOrBlurFraming,
      formatSpecTag: formatSpecTag,
      renderSectionHtml: renderSectionHtml
    };
  })();

(function () {
  const hasBridge = typeof window.AndroidBridge !== 'undefined';
  function isPresetFlowMode() {
    try { return window.location.search.indexOf('mode=preset') !== -1; } catch (_) { return false; }
  }
  function isWorkflowFlowMode() {
    try { return window.location.search.indexOf('mode=workflow') !== -1; } catch (_) { return false; }
  }
  function getSavedWorkflows() {
    if (window.VaultWorkflows) return window.VaultWorkflows.listActive();
    try {
      const arr = JSON.parse(safeGet('cv_workflows_v1', '[]') || '[]');
      return Array.isArray(arr) ? arr.filter(w => w && !w.deleted) : [];
    } catch (_) { return []; }
  }
  function getPendingWorkflow() {
    if (window.VaultWorkflows) return window.VaultWorkflows.getPendingWorkflow();
    try {
      const raw = safeGet('cv_pending_workflow', '') || '';
      if (!raw) return null;
      const obj = JSON.parse(raw);
      return (obj && obj.id) ? obj : null;
    } catch (_) { return null; }
  }
  function clearPendingWorkflow() {
    if (window.VaultWorkflows) { window.VaultWorkflows.clearPendingWorkflow(); return; }
    safeSet('cv_pending_workflow', '');
  }

  const NAV_ROUTES = {
    home: 'conversion_vault_p1_home.html',
    queue: 'conversion_vault_p5_queue_history.html',
    presets: 'conversion_vault_p7_presets.html',
    workflows: 'conversion_vault_p9_workflows.html',
    settings: 'conversion_vault_p6_settings.html'
  };

  const TOOL_ROUTES = {
    converter: 'conversion_vault_p2_select.html',
    gradestudio: 'conversion_vault_grade_studio.html',
    metadata: 'conversion_vault_t1_metadata.html',
    compressor: 'conversion_vault_t2_compressor.html',
    inspector: 'conversion_vault_t4_inspector.html',
    suggestor: 'conversion_vault_t7_suggestor.html',
    integrity: 'conversion_vault_t8_integrity.html',
    playback_tester: 'conversion_vault_p8_playback_tester.html'
  };

  const V_EXT = new Set(['mp4','mkv','webm','mov','avi','ts','flv','ogv','3gp','m4v']);
  const A_EXT = new Set(['mp3','flac','opus','m4a','wav','ogg','ac3','aac','wma']);
  const I_EXT = new Set(['jpg','jpeg','png','webp','gif','bmp','tiff','avif','heic']);

  function parseTrimSec(str) {
    const s = String(str || '').trim();
    if (!s || /^end$/i.test(s)) return null;
    const rawParts = s.split(':');
    if (rawParts.some(p => p.trim() === '')) return -1;
    const parts = rawParts.map(p => Number(p.trim()));
    if (parts.some(n => !Number.isFinite(n) || n < 0)) return -1;
    if (parts.length === 3) return parts[0] * 3600 + parts[1] * 60 + parts[2];
    if (parts.length === 2) return parts[0] * 60 + parts[1];
    if (parts.length === 1) return parts[0];
    return -1;
  }
  window.validateVaultTrimRange = function (startStr, endStr) {
    const st = parseTrimSec(startStr || '00:00:00');
    if (st === -1) return { ok: false, msg: 'Invalid Trim Start (use HH:MM:SS)' };
    const sSec = st == null ? 0 : st;
    const en = parseTrimSec(endStr);
    if (en === null) return { ok: true, startSec: sSec, endSec: null };
    if (en === -1) return { ok: false, msg: 'Invalid Trim End (use HH:MM:SS or End)' };
    if (en <= sSec) return { ok: false, msg: 'Trim End must be strictly after Trim Start' };
    return { ok: true, startSec: sSec, endSec: en };
  };

  function classifyExt(name) {
    const ext = (String(name || '').split('.').pop() || '').toLowerCase();
    if (V_EXT.has(ext)) return 'v';
    if (A_EXT.has(ext)) return 'a';
    if (I_EXT.has(ext)) return 'i';
    return null;
  }

  function currentPage() {
    return (window.location.pathname.split('/').pop() || '').toLowerCase();
  }

  function navigateTo(page) {
    if (!page) return;
    if (hasBridge && typeof window.AndroidBridge.navigate === 'function') {
      window.AndroidBridge.navigate(page);
    } else {
      window.location.href = page;
    }
  }

  let __cvToastTimer = null;
  function toast(msg) {
    const t = document.getElementById('toast');
    if (t) {
      t.textContent = msg;
      t.classList.add('show');
      if (__cvToastTimer) clearTimeout(__cvToastTimer);
      __cvToastTimer = setTimeout(() => { t.classList.remove('show'); __cvToastTimer = null; }, 2000);
    }
  }

  function safeGet(key, fallback) {
    if (hasBridge && typeof window.AndroidBridge.getAppState === 'function') {
      try {
        const v = window.AndroidBridge.getAppState(key);
        if (v !== '' && v !== null && v !== undefined) return v;
      } catch (_) {}
    }
    try { return localStorage.getItem(key) || fallback; } catch (_) { return fallback; }
  }

  function safeSet(key, val) {
    if (hasBridge && typeof window.AndroidBridge.setAppState === 'function') {
      try { window.AndroidBridge.setAppState(key, String(val)); } catch (_) {}
    }
    try { localStorage.setItem(key, String(val)); } catch (_) {}
  }

  function getActiveFiles() {
    try { return JSON.parse(safeGet('cv_active_files', '[]') || '[]'); } catch (_) { return []; }
  }

  function getActiveMode() {
    return safeGet('cv_active_mode', 'single') || 'single';
  }

  function setActiveFiles(mode, files) {
    safeSet('cv_active_mode', mode || 'single');
    safeSet('cv_active_files', JSON.stringify(files || []));
    try {
      if (window.AndroidBridge && typeof window.AndroidBridge.setActiveWorkState === 'function') {
        const hasF = Array.isArray(files) && files.length > 0;
        const pName = (location.pathname || '').split('/').pop() || '';
        const isIdleTop = (pName === 'conversion_vault_p1_home.html' || pName === 'conversion_vault_p6_settings.html' || pName === 'conversion_vault_p7_presets.html' || pName === 'conversion_vault_p5_queue_history.html');
        if (!isIdleTop) window.AndroidBridge.setActiveWorkState(hasF);
      }
    } catch (_) {}
  }

  function buildVidStabMarker(vCfg, vCodec) {
    if (!vCfg || !vCfg.stabEnabled || vCodec === 'copy') return '';
    const clampInt = (v, lo, hi, def) => {
      const n = parseInt(v, 10);
      return Number.isFinite(n) ? Math.max(lo, Math.min(hi, n)) : def;
    };
    const shakiness = clampInt(vCfg.stabShakiness, 1, 10, 6);
    const accuracy = clampInt(vCfg.stabAccuracy, 1, 15, 15);
    const stepsize = clampInt(vCfg.stabStepSize, 1, 32, 6);
    const minc = ['0.1','0.2','0.25','0.3','0.5','0.7'].includes(String(vCfg.stabMinContrast)) ? String(vCfg.stabMinContrast) : '0.25';
    const tripod = !!vCfg.stabTripod;
    const smoothing = clampInt(vCfg.stabSmoothing, 0, 60, 20);
    const optalgo = vCfg.stabOptAlgo === 'avg' ? 'avg' : 'gauss';
    const optzoom = ['0','1','2'].includes(String(vCfg.stabOptZoom)) ? String(vCfg.stabOptZoom) : '2';
    const zoom = clampInt(vCfg.stabZoom, -10, 20, 0);
    const zoomspeed = ['0.1','0.25','0.5','1.0','2.0'].includes(String(vCfg.stabZoomSpeed)) ? String(vCfg.stabZoomSpeed) : '0.25';
    const crop = vCfg.stabCrop === 'black' ? 'black' : 'keep';
    const interpol = ['bicubic','bilinear','linear','no'].includes(String(vCfg.stabInterpol)) ? String(vCfg.stabInterpol) : 'bicubic';
    const maxshift = ['-1','30','60','100','160'].includes(String(vCfg.stabMaxShift)) ? String(vCfg.stabMaxShift) : '-1';
    const maxangle = ['-1','0.05','0.10','0.20','0.35'].includes(String(vCfg.stabMaxAngle)) ? String(vCfg.stabMaxAngle) : '-1';
    const sharpen = vCfg.stabSharpen !== false;
    const dOpts = 'shakiness=' + shakiness + ':accuracy=' + accuracy + ':stepsize=' + stepsize + ':mincontrast=' + minc + (tripod ? ':tripod=1' : '');
    const tOpts = 'smoothing=' + smoothing + ':optalgo=' + optalgo + ':optzoom=' + optzoom + ':zoom=' + zoom + ':zoomspeed=' + zoomspeed + ':crop=' + crop + ':interpol=' + interpol + ':maxshift=' + maxshift + ':maxangle=' + maxangle + (tripod ? ':tripod=1' : '');
    return '-cv_vidstab_d=' + dOpts + ' -cv_vidstab_t=' + tOpts + (sharpen ? ' -cv_vidstab_sharp=1 ' : ' ');
  }

  function consumePendingDetachOnReconvert(newSingleJobId) {
    try {
      const raw = safeGet('cv_detach_on_reconvert_ids', '') || localStorage.getItem('cv_detach_on_reconvert_ids') || '';
      if (!raw) return;
      safeSet('cv_detach_on_reconvert_ids', '');
      try { localStorage.removeItem('cv_detach_on_reconvert_ids'); } catch (_) {}
      const parsed = JSON.parse(raw);
      const ids = Array.isArray(parsed && parsed.ids) ? parsed.ids.map(String).filter(Boolean) : [];
      if (!ids.length) return;
      const idSet = new Set(ids);
      // 1. Remove detached job IDs from any existing batch metadata
      try {
        const reg = JSON.parse(safeGet('cv_batches_meta', '[]') || '[]');
        if (Array.isArray(reg) && reg.length) {
          const updated = reg.map(b => {
            const kept = (b && Array.isArray(b.jobIds)) ? b.jobIds.map(String).filter(x => !idSet.has(x)) : [];
            return Object.assign({}, b, { jobIds: kept, total: kept.length });
          }).filter(b => b.jobIds && b.jobIds.length > 0);
          safeSet('cv_batches_meta', JSON.stringify(updated.slice(0, 30)));
        }
      } catch (_) {}
      // 2. Delete old cancelled/failed Room DB entries so they don't duplicate
      if (hasBridge) {
        if (typeof window.AndroidBridge.deleteJobsBatch === 'function') {
          try { window.AndroidBridge.deleteJobsBatch(JSON.stringify(ids)); } catch (_) {}
        } else if (typeof window.AndroidBridge.deleteJob === 'function') {
          ids.forEach(id => { try { window.AndroidBridge.deleteJob(id); } catch (_) {} });
        }
      }
      // 3. Tag newly created standalone single job as "Converted Separately" if detached from a batch
      if (parsed && parsed.fromBatch && newSingleJobId) {
        try {
          const detRaw = safeGet('cv_detached_jobs', '{}') || localStorage.getItem('cv_detached_jobs') || '{}';
          const detMap = JSON.parse(detRaw || '{}') || {};
          detMap[String(newSingleJobId)] = 'Converted Separately';
          const serialized = JSON.stringify(detMap);
          safeSet('cv_detached_jobs', serialized);
          try { localStorage.setItem('cv_detached_jobs', serialized); } catch (_) {}
        } catch (_) {}
      }
    } catch (_) {}
  }

  function clearActiveSelection() {
    try { localStorage.removeItem('cv_direct_grade_handoff'); localStorage.removeItem('cv_single_back_to_grade_studio'); } catch (_) {}
    safeSet('cv_active_mode', 'single');
    safeSet('cv_active_files', '[]');
    safeSet('cv_last_probe', '{}');
    safeSet('cv_pending_convert_cfg', '{}');
  }

  function escapeBashDoubleQuoted(str) {
    return String(str || '')
      .replace(/\\/g, '\\\\')
      .replace(/"/g, '\\"')
      .replace(/\$/g, '\\$')
      .replace(/`/g, '\\`');
  }

  function sanitizeDoubleQuotedArgsForBash(cmd) {
    const s = String(cmd || '');
    let out = '';
    let inDouble = false;
    let inSingle = false;
    for (let i = 0; i < s.length; i++) {
      const ch = s[i];
      if (inSingle) {
        out += ch;
        if (ch === "'") inSingle = false;
      } else if (inDouble) {
        if (ch === '\\' && i + 1 < s.length) {
          const next = s[i + 1];
          out += '\\' + next;
          i++;
        } else if (ch === '"') {
          inDouble = false;
          out += ch;
        } else if (ch === '$' || ch === '`') {
          out += '\\' + ch;
        } else {
          out += ch;
        }
      } else {
        if (ch === '"') inDouble = true;
        else if (ch === "'") inSingle = true;
        out += ch;
      }
    }
    return out;
  }

  function extractFirstInputPathFromArgs(args) {
    const m = String(args || '').match(/(?:^|\s)-i\s+(?:"((?:\\.|[^"\\])*)"|'([^']*)'|(\S+))/);
    if (!m) return '';
    if (m[1] !== undefined) return m[1].replace(/\\(["\\$`])/g, '$1');
    return m[2] || m[3] || '';
  }

  function injectFilterIntoArgs(args, flagName, newFilter, position) {
    if (!newFilter) return args;
    const re = new RegExp('(^|\\s)' + flagName + '\\s+(?:"((?:\\\\.|[^"\\\\])*)"|\'([^\']*)\'|([^\\s"\']+))');
    const m = args.match(re);
    if (m) {
      const full = m[0];
      const lead = m[1];
      const inner = m[2] !== undefined ? m[2] : (m[3] !== undefined ? m[3] : m[4]);
      const combined = position === 'prepend'
        ? (newFilter + ',' + inner)
        : (inner + ',' + newFilter);
      const quote = m[3] !== undefined && !combined.includes("'") ? "'" : '"';
      return args.replace(full, () => lead + flagName + ' ' + quote + combined + quote);
    }
    const anchorRe = flagName === '-vf'
      ? /(\s-c:v\b|\s-c\b|\s-an\b|\s-movflags\b|\s"(?:\\.|[^"\\])*"\s*$|\s\S+\s*$)/
      : /(\s-c:a\b|\s-c\b|\s-movflags\b|\s"(?:\\.|[^"\\])*"\s*$|\s\S+\s*$)/;
    if (anchorRe.test(args)) {
      return args.replace(anchorRe, (m0) => ' ' + flagName + ' "' + newFilter + '"' + m0);
    }
    return args + ' ' + flagName + ' "' + newFilter + '"';
  }

  function translateNativePhotoToTermux(rawCmd, inputPath, outputPath) {
    const body = String(rawCmd || '').replace(/^NATIVE_PHOTO:\s*/i, '').trim();
    let fmt = 'jpg';
    let quality = 92;
    let scale = 'original';
    let meta = 'keep';
    let colorSpace = 'srgb_444';
    if (body.startsWith('{')) {
      try {
        const o = JSON.parse(body);
        if (o.format) fmt = String(o.format).toLowerCase();
        if (o.quality !== undefined) quality = Math.max(10, Math.min(100, Number(o.quality) || 92));
        if (o.scale) scale = String(o.scale);
        if (o.meta) meta = String(o.meta).toLowerCase();
        if (o.colorSpace) colorSpace = String(o.colorSpace).toLowerCase();
      } catch (_) {}
    } else {
      body.split(';').forEach(pair => {
        const idx = pair.indexOf('=');
        if (idx <= 0) return;
        const k = pair.slice(0, idx).trim();
        const v = pair.slice(idx + 1).trim();
        if (k === 'fmt' || k === 'format') fmt = v.toLowerCase();
        else if (k === 'quality') quality = Math.max(10, Math.min(100, Number(v) || 85));
        else if (k === 'targetBytes') {
          const tb = Number(v) || 0;
          quality = tb > 0 && tb < 150000 ? 72 : (tb > 0 && tb < 500000 ? 82 : 88);
        }
        else if (k === 'scale') scale = v;
        else if (k === 'meta') meta = v.toLowerCase();
        else if (k === 'colorSpace') colorSpace = v.toLowerCase();
      });
    }
    if (fmt === 'jpeg') fmt = 'jpg';
    const inEsc = escapeBashDoubleQuoted(inputPath || 'input.jpg');
    const outEsc = escapeBashDoubleQuoted(outputPath || ('output.' + fmt));
    const parts = ['-y', '-i', '"' + inEsc + '"'];
    const maxDim = parseInt(scale, 10);
    if (scale !== 'original' && maxDim > 0) {
      parts.push('-vf', '"scale=\'min(' + maxDim + ',iw)\':\'min(' + maxDim + ',ih)\':force_original_aspect_ratio=decrease"');
    }
    if (meta === 'deep') {
      parts.push('-map_metadata -1 -fflags +bitexact');
    } else if (meta === 'wipe' || meta === 'gps') {
      parts.push('-map_metadata -1');
    }
    if (fmt === 'png') {
      parts.push('-frames:v 1 -compression_level 6');
    } else if (fmt === 'webp') {
      if (colorSpace === 'lossless_rgb' || quality >= 100) {
        parts.push('-frames:v 1 -c:v libwebp -lossless 1 -quality ' + quality);
      } else {
        parts.push('-frames:v 1 -c:v libwebp -quality ' + quality);
      }
    } else if (fmt === 'avif') {
      const crf = colorSpace === 'lossless_rgb' ? 0 : Math.max(12, Math.min(50, Math.round(52 - (quality / 100) * 38)));
      const pf = colorSpace === 'srgb_420' ? 'yuv420p' : 'yuv444p';
      parts.push('-frames:v 1 -c:v libaom-av1 -crf ' + crf + ' -pix_fmt ' + pf + ' -still-picture 1');
    } else if (fmt === 'heic' || fmt === 'heif') {
      const crf = Math.max(14, Math.min(42, Math.round(42 - (quality / 100) * 26)));
      parts.push('-frames:v 1 -c:v libx265 -crf ' + crf + ' -tag:v hvc1');
    } else if (fmt === 'bmp') {
      parts.push('-frames:v 1 -c:v bmp');
    } else {
      const qv = Math.max(2, Math.min(31, Math.round(31 - (quality / 100) * 29)));
      const pf = colorSpace === 'srgb_420' ? 'yuvj420p' : 'yuvj444p';
      parts.push('-frames:v 1 -q:v ' + qv + ' -pix_fmt ' + pf);
    }
    parts.push('"' + outEsc + '"');
    return 'ffmpeg ' + parts.join(' ');
  }

  function buildTermuxCommand(jobOrRaw, opts) {
    const o = opts || {};
    const isObj = jobOrRaw && typeof jobOrRaw === 'object';
    const raw = String(isObj ? (jobOrRaw.commandArgs || '') : (jobOrRaw || '')).trim();
    const inputPath = isObj ? String(jobOrRaw.inputPath || '') : String(o.inputPath || '');
    const outputPath = isObj ? String(jobOrRaw.outputPath || '') : String(o.outputPath || '');
    const durationMs = isObj ? Number(jobOrRaw.durationMs || 0) : Number(o.durationMs || 0);
    if (!raw) return '';

    const strippedLead = raw.replace(/^\$\s*/, '').trim();
    if (/^Native Photo Engine\s*·\s*/i.test(strippedLead) || /^NATIVE_PHOTO:/i.test(strippedLead)) {
      const npRaw = strippedLead.replace(/^Native Photo Engine\s*·\s*/i, '').trim();
      return translateNativePhotoToTermux(npRaw, inputPath, outputPath);
    }

    // If raw is already a compound command (e.g. Integrity Checker `ffmpeg ... && ffmpeg ...`)
    if (/^ffmpeg\s+/i.test(strippedLead) && strippedLead.includes(' && ')) {
      return sanitizeDoubleQuotedArgsForBash(strippedLead);
    }

    let args = strippedLead.replace(/^ffmpeg\s+/i, '').trim();
    const stabDMatch = args.match(/-cv_vidstab_d=([a-zA-Z0-9=:._-]+)/);
    const stabTMatch = args.match(/-cv_vidstab_t=([a-zA-Z0-9=:._-]+)/);
    const stabSharp = /-cv_vidstab_sharp=1\b/.test(args);
    const isTwoPassAbr = /-cv_twopass=1\b/.test(args);
    const wantBurnSubs = /-cv_burn_subs\b/.test(args);
    const afadeMatch = args.match(/-cv_afade_out=(\d+(?:\.\d+)?)/);
    const afadeOutSec = afadeMatch ? parseFloat(afadeMatch[1]) : 0;

    args = args
      .replace(/-cv_[a-zA-Z0-9_]+(?:=[^\s"]+)?/g, '')
      .replace(/\s+/g, ' ')
      .trim();

    args = sanitizeDoubleQuotedArgsForBash(args);

    const resolvedIn = inputPath || extractFirstInputPathFromArgs(args);

    if (wantBurnSubs && resolvedIn) {
      const subFilter = "subtitles='" + escapeFfmpegFilterPath(resolvedIn) + "'";
      args = injectFilterIntoArgs(args, '-vf', subFilter, 'append');
    }

    let preLines = [];
    if (afadeOutSec > 0 && !/(?:^|\s)-an(?:\s|$)/.test(args)) {
      let speedFactor = 1.0;
      const atempoRe = /atempo=([0-9.]+)/g;
      let am;
      while ((am = atempoRe.exec(args)) !== null) {
        const f = parseFloat(am[1]);
        if (isFinite(f) && f > 0) speedFactor *= f;
      }
      if (durationMs > 0) {
        const effDur = (durationMs / 1000.0) / speedFactor;
        const st = Math.max(0, effDur - afadeOutSec).toFixed(2);
        args = injectFilterIntoArgs(args, '-af', 'afade=t=out:st=' + st + ':d=' + afadeOutSec, 'append');
      } else if (resolvedIn) {
        const inEsc = escapeBashDoubleQuoted(resolvedIn);
        preLines.push('CV_DUR="$(ffprobe -v error -show_entries format=duration -of csv=p=0 "' + inEsc + '" 2>/dev/null || echo 0)"');
        preLines.push('CV_ST="$(awk -v d="${CV_DUR:-0}" -v f="' + afadeOutSec + '" -v s="' + speedFactor + '" \'BEGIN{v=(d/s)-f; if(v<0)v=0; printf "%.2f", v}\')"');
        args = injectFilterIntoArgs(args, '-af', 'afade=t=out:st=${CV_ST}:d=' + afadeOutSec, 'append');
      }
    }

    if (stabDMatch && stabTMatch && resolvedIn) {
      const inEsc = escapeBashDoubleQuoted(resolvedIn);
      const ssMatch = args.match(/(?:^|\s)(-ss\s+\S+)/);
      const toMatch = args.match(/(?:^|\s)(-to\s+\S+|-t\s+\S+)/);
      const trimPart = [ssMatch ? ssMatch[1] : '', toMatch ? toMatch[1] : ''].filter(Boolean).join(' ');
      const pass1 = 'ffmpeg -y ' + (trimPart ? trimPart + ' ' : '') + '-i "' + inEsc + '" -vf "vidstabdetect=fileformat=ascii:' + stabDMatch[1] + ':result=${TMP_TRF}" -an -f null -';
      const tfFilter = 'vidstabtransform=input=${TMP_TRF}:' + stabTMatch[1] + (stabSharp ? ',unsharp=5:5:0.5:3:3:0.0' : '');
      const pass2 = 'ffmpeg ' + injectFilterIntoArgs(args, '-vf', tfFilter, 'prepend');
      const allLines = preLines.concat([
        'TMP_TRF="$(mktemp /tmp/cv_stab_XXXXXX.trf)"',
        pass1,
        pass2,
        'rm -f "$TMP_TRF"'
      ]);
      if (o.multiline) return allLines.join('\n');
      return preLines.concat([
        'TMP_TRF="$(mktemp /tmp/cv_stab_XXXXXX.trf)"',
        pass1,
        pass2
      ]).join(' && ') + '; rm -f "$TMP_TRF"';
    }

    const finalCmd = 'ffmpeg ' + args;
    if (isTwoPassAbr && (args.includes('libx264') || args.includes('libx265'))) {
      const p1Base = args.replace(/-c:a\s+\S+(?:\s+-b:a\s+\S+)?/, '-an').replace(/-movflags\s+\S+/, '').replace(/"[^"]*"\s*$/, '-f null /dev/null').replace(/\s+/g, ' ').trim();
      const p1Cmd = 'ffmpeg ' + (args.includes('libx265') ? p1Base.replace('-c:v libx265', '-c:v libx265 -x265-params pass=1:stats=cv2p.log') : p1Base.replace('-c:v libx264', '-c:v libx264 -pass 1 -passlogfile cv2p'));
      const p2Cmd = 'ffmpeg ' + (args.includes('libx265') ? args.replace('-c:v libx265', '-c:v libx265 -x265-params pass=2:stats=cv2p.log') : args.replace('-c:v libx264', '-c:v libx264 -pass 2 -passlogfile cv2p'));
      const twoLines = preLines.concat([p1Cmd, p2Cmd, 'rm -f cv2p*.log* cv2p*.cutree']);
      return o.multiline ? twoLines.join('\n') : twoLines.join(' && ');
    }

    if (preLines.length) {
      return o.multiline ? preLines.concat([finalCmd]).join('\n') : preLines.concat([finalCmd]).join(' && ');
    }
    return finalCmd;
  }

  function buildTermuxScript(jobsOrRaw, opts) {
    const o = opts || {};
    const items = Array.isArray(jobsOrRaw) ? jobsOrRaw.filter(Boolean) : (jobsOrRaw ? [jobsOrRaw] : []);
    const lines = [
      '#!/data/data/com.termux/files/usr/bin/bash',
      'set -e',
      '# Conversion Vault — Termux / SSH Script (' + items.length + (items.length === 1 ? ' job)' : ' jobs)')
    ];
    let hasPrivateLut = false;
    const rendered = [];
    items.forEach((item, idx) => {
      const cmd = buildTermuxCommand(item, Object.assign({}, o, { multiline: true }));
      if (!cmd) return;
      if (/\/data\/(?:user\/\d+|data)\/com\.conversionvault\.app\//.test(cmd)) hasPrivateLut = true;
      const label = (item && typeof item === 'object')
        ? ((item.outputPath || item.inputPath || ('job_' + (idx + 1))).split('/').pop())
        : (o.label || ('job_' + (idx + 1)));
      rendered.push({ idx: idx + 1, label, cmd });
    });
    if (hasPrivateLut) {
      lines.push('# NOTE: This command references an app-private LUT path (/data/user/0/com.conversionvault.app/...).');
      lines.push('#       If running in non-root Termux, copy the .cube file to /storage/emulated/0/ConversionVault/Grades/ and update lut3d=file=...');
    }
    lines.push('');
    rendered.forEach(entry => {
      if (rendered.length > 1) {
        lines.push('# [' + entry.idx + '/' + rendered.length + '] ' + entry.label);
        lines.push('echo "[' + entry.idx + '/' + rendered.length + '] Processing ' + escapeBashDoubleQuoted(entry.label) + '..."');
      }
      lines.push(entry.cmd);
      lines.push('');
    });
    if (!rendered.length) {
      lines.push('# No valid command available');
      lines.push('');
    }
    return lines.join('\n');
  }

  function copyText(text, label) {
    if (hasBridge && typeof window.AndroidBridge.copyToClipboard === 'function') {
      window.AndroidBridge.copyToClipboard(text);
    } else if (navigator.clipboard) {
      navigator.clipboard.writeText(text).catch(() => {});
    }
    toast(label || 'Copied to clipboard');
  }

  function injectGlobalAnimations() {
    if (document.getElementById('cv-anim-style')) return;
    const style = document.createElement('style');
    style.id = 'cv-anim-style';
    style.textContent = `
      
      
      
      html, body {
        margin: 0 !important;
        padding: 0 !important;
        width: 100% !important;
        overflow-x: hidden !important;
        background: var(--bg) !important;
      }
      .app-frame {
        width: 100% !important;
        max-width: 540px !important;
        min-height: 100% !important;
        margin: 0 auto !important;
        box-sizing: border-box !important;
      }
      main.content {
        padding-bottom: 92px !important;
        box-sizing: border-box !important;
      }
      .bottom-nav, .bottom-bar, .bottom-cta-bar {
        width: 100% !important;
        max-width: 540px !important;
        left: 50% !important;
        transform: translateX(-50%) !important;
        bottom: 0 !important;
        box-sizing: border-box !important;
      }

      html[data-theme="dark"] {
        --bg: #090d16;
        --surface: #0f1624;
        --card: #131c2e;
        --card-elev: #172236;
        --input: #0a0f1a;
        --border: #1e293b;
        --border-strong: #334155;
      }
      .cv-dimmed {
        opacity: 0.45 !important;
        transition: opacity 0.2s ease !important;
      }

      html[data-theme="amoled"] {
        --bg: #000000;
        --surface: #050507;
        --card: #0a0a0d;
        --card-elev: #121216;
        --input: #000000;
        --border: #1e1e24;
        --border-strong: #2e2e38;
      }

      
      .bottom-nav {
        position: fixed !important; bottom: 0 !important; left: 50% !important; transform: translateX(-50%) !important;
        width: 100% !important; max-width: 540px !important; height: 66px !important;
        padding: 6px 4px !important; gap: 4px !important;
        display: grid !important; grid-template-columns: repeat(5, 1fr) !important; z-index: 40 !important;
      }
      .bottom-nav .nav-item {
        background: transparent !important; border: 1px solid transparent !important; border-radius: 11px !important;
        display: flex !important; flex-direction: column !important; align-items: center !important; justify-content: center !important;
        gap: 3px !important; padding: 4px 2px !important; font-size: 9.8px !important; font-weight: 700 !important;
        transition: background-color 0.2s ease, border-color 0.2s ease, color 0.2s ease, transform 0.14s cubic-bezier(0.22,1,0.36,1) !important;
      }
      .bottom-nav .nav-item.active {
        color: var(--crimson) !important;
        background: var(--crimson-soft) !important;
        border: 1px solid rgba(219, 10, 64, 0.50) !important;
        box-shadow: inset 0 1px 0 rgba(255, 255, 255, 0.06), 0 2px 10px rgba(219, 10, 64, 0.18) !important;
      }
      @keyframes cvSwipeFromRight {
        0% { opacity: 0; transform: translate3d(16px, 0, 0); }
        100% { opacity: 1; transform: translate3d(0, 0, 0); }
      }
      @keyframes cvSwipeFromLeft {
        0% { opacity: 0; transform: translate3d(-16px, 0, 0); }
        100% { opacity: 1; transform: translate3d(0, 0, 0); }
      }
      @keyframes cvPageEnter {
        0% { opacity: 0; }
        100% { opacity: 1; }
      }
      @keyframes cvPageExit {
        0% { opacity: 1; }
        100% { opacity: 0; }
      }
      main.content.cv-enter-right { animation: cvSwipeFromRight 0.28s cubic-bezier(0.22, 1, 0.36, 1) both !important; will-change: transform, opacity; }
      main.content.cv-enter-left { animation: cvSwipeFromLeft 0.28s cubic-bezier(0.22, 1, 0.36, 1) both !important; will-change: transform, opacity; }
      main.content.cv-exit-fade { animation: cvPageExit 0.13s ease-out both !important; will-change: opacity; }
      main.content.cv-enter-right > *, main.content.cv-enter-left > * { animation: none !important; }
      .bottom-nav .nav-item svg { width: 18px !important; height: 18px !important; }
      .set-card, .job-card, .wf-card, .tool-card { contain: layout style; }
      .encyc-item { content-visibility: auto; contain-intrinsic-size: auto 62px; }
      @keyframes cvPulse {
        0%, 100% { transform: scale(1); opacity: 1; }
        50% { transform: scale(1.45); opacity: 0.55; }
      }
      @keyframes cvModalIn {
        from { opacity: 0; transform: translateY(14px) scale(0.98); }
        to { opacity: 1; transform: translateY(0) scale(1); }
      }
      .app-frame {
        transform: none !important;
      }
      main.content {
        animation: cvPageEnter 0.28s cubic-bezier(0.22, 1, 0.36, 1) both;
      }
      .pulse-dot {
        animation: cvPulse 1.8s ease-in-out infinite;
      }
      .modal-card, .modal-sheet, .confirm-card {
        animation: cvModalIn 0.2s cubic-bezier(0.22, 1, 0.36, 1) both;
      }
      button, .tool-card, .select-card, .nav-item {
        transition: transform 0.14s ease, border-color 0.16s ease, background 0.16s ease, box-shadow 0.16s ease;
      }
      button:active, .tool-card:active, .select-card:active {
        transform: scale(0.975);
      }
    `;
    document.head.appendChild(style);
      // Global Android WebView tap polish: remove default blue tap highlight box & add curved theme-matched color-invert tap feedback
      if (!document.getElementById('cv-tap-theme-style')) {
        const ts = document.createElement('style');
        ts.id = 'cv-tap-theme-style';
        ts.textContent = `
          *, *::before, *::after { -webkit-tap-highlight-color: transparent !important; }
          button:focus, a:focus, [role="button"]:focus, .tool-card:focus { outline: none !important; }
          button, .tool-card, .btn-sm, .btn-sec, .btn-primary, .btn-use, .btn-save, .btn-test,
          .f-chip, .sf-chip, .s-chip, .cap-btn, .dest-pill, .mode-btn, .nav-item, .back-btn, .theme-opt, .encyc-cat-btn {
            transition: transform 0.11s ease, background-color 0.12s ease, color 0.12s ease, border-color 0.12s ease !important;
          }
          .btn-sm:active, .btn-sec:active, .btn-test:active, .btn-sel-mode:active, .back-btn:active,
          .f-chip:active, .sf-chip:active, .s-chip:active, .cap-btn:active, .dest-pill:active,
          .mode-btn:active, .theme-opt:active, .encyc-cat-btn:active {
            background: var(--crimson) !important;
            border-color: var(--crimson) !important;
            color: #ffffff !important;
            transform: scale(0.97) !important;
          }
          .btn-sm:active *, .btn-sec:active *, .mode-btn:active *, .cap-btn:active *, .back-btn:active * {
            color: #ffffff !important;
            stroke: #ffffff !important;
          }
          .btn-primary:active, .btn-use:active, .btn-gen-main:active, .btn-new-preset:active {
            background: var(--gold) !important;
            border-color: var(--gold) !important;
            color: #090d16 !important;
            transform: scale(0.97) !important;
          }
          .btn-primary:active *, .btn-use:active *, .btn-gen-main:active * {
            color: #090d16 !important;
          }
          .tool-card:active {
            background: var(--crimson) !important;
            border-color: var(--crimson) !important;
            color: #ffffff !important;
            transform: scale(0.975) !important;
          }
          .tool-card:active .tool-title, .tool-card:active .tool-desc, .tool-card:active .tool-tag {
            color: #ffffff !important;
          }
          .tool-card.primary-tile:active {
            background: #f8fafc !important;
            border-color: var(--crimson) !important;
            color: #090d16 !important;
          }
          .tool-card.primary-tile:active .tool-title, .tool-card.primary-tile:active .tool-desc {
            color: #090d16 !important;
          }
          .tool-card.gold-tile:active {
            background: var(--gold) !important;
            border-color: var(--gold) !important;
            color: #090d16 !important;
          }
          .tool-card.gold-tile:active .tool-title, .tool-card.gold-tile:active .tool-desc, .tool-card.gold-tile:active .tool-tag {
            color: #090d16 !important;
            border-color: rgba(9,13,22,0.25) !important;
          }
          .nav-item:active {
            background: var(--crimson-soft) !important;
            color: var(--crimson) !important;
            border-radius: 10px !important;
            transform: scale(0.95) !important;
          }

          /* Unified Organic Drop-In Motion & Smooth Range Sliders */
          @keyframes cvLiquidRise {
            0% { opacity: 0; transform: translate3d(0, -10px, 0) scale(0.988); }
            100% { opacity: 1; transform: translate3d(0, 0, 0) scale(1); }
          }
          @keyframes cvOrganicDrop {
            0% { opacity: 0; transform: translate3d(0, -16px, 0) scale(0.982); }
            65% { opacity: 1; transform: translate3d(0, 2px, 0) scale(1.002); }
            100% { opacity: 1; transform: translate3d(0, 0, 0) scale(1); }
          }
          @keyframes cvValueSwap {
            0% { opacity: 0.12; transform: translate3d(0, -9px, 0); }
            100% { opacity: 1; transform: translate3d(0, 0, 0); }
          }
          @keyframes cvToastPop {
            0% { opacity: 0; transform: translate(-50%, 12px) scale(0.94); }
            100% { opacity: 1; transform: translate(-50%, 0) scale(1); }
          }
          .cv-drop-in {
            animation: cvOrganicDrop 0.46s cubic-bezier(0.16, 1, 0.3, 1) both !important;
            will-change: transform, opacity;
          }
          @keyframes cvPtrSpin {
            from { transform: rotate(0deg); }
            to { transform: rotate(360deg); }
          }
          #cv-ptr-bubble {
            position: fixed;
            top: 0;
            left: 50%;
            width: 42px;
            height: 42px;
            border-radius: 50%;
            background: var(--card-elev, #172236);
            border: 1.5px solid rgba(252, 209, 22, 0.55);
            box-shadow: 0 8px 24px rgba(0, 0, 0, 0.5), 0 0 0 1px rgba(219, 10, 64, 0.25);
            display: flex;
            align-items: center;
            justify-content: center;
            color: var(--gold-text, #fcd116);
            z-index: 950;
            pointer-events: none;
            opacity: 0;
            transform: translate3d(-50%, -64px, 0) scale(0.75);
            will-change: transform, opacity;
          }
          #cv-ptr-bubble.is-ready {
            border-color: var(--crimson, #db0a40);
            color: var(--crimson, #db0a40);
            box-shadow: 0 8px 26px rgba(219, 10, 64, 0.42);
          }
          #cv-ptr-bubble.is-spinning svg {
            animation: cvPtrSpin 0.65s linear infinite;
          }
          .cv-swap-in {
            animation: cvValueSwap 0.38s cubic-bezier(0.16, 1, 0.3, 1) both !important;
            will-change: transform, opacity;
          }
          main.content > section, main.content > .card-box, main.content > .set-card, main.content > .sec-card,
          main.content > .bucket, main.content > .status-strip, main.content > .pit-hero, main.content > .overall-hero {
            animation: cvLiquidRise 0.40s cubic-bezier(0.16, 1, 0.3, 1) both;
          }
          main.content > *:nth-child(2) { animation-delay: 0.03s; }
          main.content > *:nth-child(3) { animation-delay: 0.06s; }
          main.content > *:nth-child(4) { animation-delay: 0.09s; }
          main.content > *:nth-child(5) { animation-delay: 0.12s; }
          main.content > *:nth-child(6) { animation-delay: 0.15s; }
          .toast.show { animation: cvToastPop 0.22s cubic-bezier(0.22, 1, 0.36, 1) both; }
          .master-fill, .prog-fill, .bar-fill, .mbar-fill {
            transition: width 0.32s cubic-bezier(0.22, 1, 0.36, 1) !important;
          }
          .file-drawer, .deep-probe-box, .compat-note, .verdict-box {
            animation: cvLiquidRise 0.22s cubic-bezier(0.22, 1, 0.36, 1) both;
          }
          /* Thumb-only hold & drag range sliders (matches Color Lab adjusters) */
          input[type="range"] {
            -webkit-appearance: none !important;
            appearance: none !important;
            touch-action: pan-y !important;
            width: 100% !important;
            height: 30px !important;
            background: transparent !important;
            cursor: default !important;
            margin: 2px 0 !important;
          }
          input[type="range"].cv-thumb-armed {
            touch-action: none !important;
            cursor: grabbing !important;
          }
          input[type="range"]::-webkit-slider-runnable-track {
            height: 6px;
            border-radius: 999px;
            background: linear-gradient(90deg, rgba(219,10,64,0.35), rgba(252,209,22,0.45));
            border: 1px solid var(--border-strong);
          }
          input[type="range"]::-webkit-slider-thumb {
            -webkit-appearance: none;
            appearance: none;
            width: 22px;
            height: 22px;
            margin-top: -9px;
            border-radius: 50%;
            background: var(--gold);
            border: 2.5px solid #090d16;
            box-shadow: 0 2px 8px rgba(252, 209, 22, 0.45);
            cursor: grab;
            transition: transform 0.14s cubic-bezier(0.22, 1, 0.36, 1), background-color 0.14s ease, box-shadow 0.14s ease;
          }
          input[type="range"].cv-thumb-armed::-webkit-slider-thumb {
            transform: scale(1.26);
            background: var(--crimson);
            border-color: #ffffff;
            box-shadow: 0 0 0 6px rgba(219, 10, 64, 0.28);
          }
        `;
        document.head.appendChild(ts);
      }
      // Global haptic feedback & slider touch-drag protection
      if (!window.__cvHapticsWired) {
        window.__cvHapticsWired = true;
        let lastTickTs = 0;
        let lastAnyHapticTs = 0;
        const doHaptic = (kind) => {
          try {
            if (document.hidden) return;
            const now = Date.now();
            if (now - lastAnyHapticTs < 40) return;
            lastAnyHapticTs = now;
            if (hasBridge && typeof window.AndroidBridge.haptic === 'function') {
              window.AndroidBridge.haptic(kind || 'tap');
            }
          } catch (_) {}
        };
        window.cvHaptic = doHaptic;
        // Global Thumb-Only Tap & Hold/Drag for all <input type="range"> sliders (same UX as Color Lab)
        (function wireThumbOnlyRangeSliders() {
          let activeSlider = null, activePtrId = -1, startX = 0, startVal = 0, dragW = 1, dragMin = 0, dragMax = 1, dragStep = 1, lastSent = NaN;
          const stopActive = (dispatchChg) => {
            if (!activeSlider) return;
            const sl = activeSlider;
            sl.classList.remove('cv-thumb-armed');
            try { if (activePtrId >= 0 && sl.hasPointerCapture && sl.hasPointerCapture(activePtrId)) sl.releasePointerCapture(activePtrId); } catch (_) {}
            activeSlider = null;
            activePtrId = -1;
            if (dispatchChg) {
              try { sl.dispatchEvent(new Event('change', { bubbles: true })); } catch (_) {}
            }
          };
          const snapVal = (v, mn, mx, st) => {
            const clamped = Math.max(mn, Math.min(mx, v));
            if (st > 0) {
              const steps = Math.round((clamped - mn) / st);
              const snapped = mn + steps * st;
              return Math.max(mn, Math.min(mx, Number(snapped.toFixed(6))));
            }
            return clamped;
          };
          document.addEventListener('pointerdown', (e) => {
            const sl = e.target && e.target.tagName === 'INPUT' && e.target.type === 'range' ? e.target : null;
            if (!sl || sl.disabled) return;
            const rect = sl.getBoundingClientRect();
            if (rect.width <= 0) return;
            const mn = sl.min !== '' ? parseFloat(sl.min) : 0;
            const mx = sl.max !== '' ? parseFloat(sl.max) : 100;
            const st = (sl.step && sl.step !== 'any') ? parseFloat(sl.step) : 1;
            const val = parseFloat(sl.value);
            const frac = (mx > mn) ? Math.max(0, Math.min(1, (val - mn) / (mx - mn))) : 0;
            const thumbX = rect.left + 11 + frac * Math.max(1, rect.width - 22);
            // Ignore taps on the track outside the circular thumb (prevents accidental jumps while scrolling)
            if (Math.abs(e.clientX - thumbX) > 26) {
              e.preventDefault();
              e.stopPropagation();
              return;
            }
            e.preventDefault();
            e.stopPropagation();
            activeSlider = sl;
            activePtrId = e.pointerId;
            startX = e.clientX;
            startVal = Number.isFinite(val) ? val : mn;
            dragW = Math.max(1, rect.width - 22);
            dragMin = mn;
            dragMax = mx;
            dragStep = Number.isFinite(st) && st > 0 ? st : 1;
            lastSent = startVal;
            sl.classList.add('cv-thumb-armed');
            doHaptic('tap');
            try { if (sl.setPointerCapture) sl.setPointerCapture(activePtrId); } catch (_) {}
          }, { capture: true });
          document.addEventListener('pointermove', (e) => {
            if (!activeSlider || e.pointerId !== activePtrId) return;
            e.preventDefault();
            const dx = e.clientX - startX;
            const raw = startVal + (dx / dragW) * (dragMax - dragMin);
            const next = snapVal(raw, dragMin, dragMax, dragStep);
            if (next !== lastSent) {
              lastSent = next;
              activeSlider.value = String(next);
              activeSlider.dispatchEvent(new Event('input', { bubbles: true }));
              const now = Date.now();
              if (now - lastTickTs > 42) { lastTickTs = now; doHaptic('tick'); }
            }
          }, { capture: true, passive: false });
          document.addEventListener('pointerup', (e) => { if (activeSlider && e.pointerId === activePtrId) stopActive(true); }, { capture: true });
          document.addEventListener('pointercancel', (e) => { if (activeSlider && e.pointerId === activePtrId) stopActive(true); }, { capture: true });
          window.addEventListener('blur', () => stopActive(false));
        })();
        document.addEventListener('pointerdown', (e) => {
          const el = e.target && e.target.closest
            ? e.target.closest('button, .tool-card, .select-card, .nav-item, .s-chip, .f-chip, .sf-chip, .t-tab, .seg-tab, .mode-btn, .theme-opt, .pcard, .back-btn')
            : null;
          if (!el || el.disabled) return;
          if (el.classList.contains('btn-danger') || el.id === 'btn-abort') doHaptic('heavy');
          else if (el.classList.contains('btn-primary') || el.classList.contains('btn-use') || el.classList.contains('btn-gen-main') || el.id === 'btn-start') doHaptic('confirm');
          else doHaptic('tap');
        }, { passive: true });
        document.addEventListener('change', (e) => {
          const t = e.target;
          if (t && (t.type === 'checkbox' || t.tagName === 'SELECT')) doHaptic('tick');
        }, { passive: true });
        document.addEventListener('touchstart', (e) => {
          if (e.target && e.target.type === 'range') e.stopPropagation();
        }, { passive: true });
        document.addEventListener('touchmove', (e) => {
          if (e.target && e.target.type === 'range') e.stopPropagation();
        }, { passive: true });
        document.addEventListener('input', (e) => {
          if (e.target && e.target.type === 'range') {
            const now = Date.now();
            if (now - lastTickTs >= 28) {
              lastTickTs = now;
              doHaptic('tick');
            }
          }
        }, { passive: true });
      }

      // Global Organic Drop-In Transition Helper & Meaningful-Change Observer
      if (!window.__cvOrganicMotionWired) {
        window.__cvOrganicMotionWired = true;
        window.cvAnimateUpdate = function(el, mode) {
          if (!el || !el.classList) return;
          const cls = mode === 'swap' ? 'cv-swap-in' : 'cv-drop-in';
          el.classList.remove('cv-drop-in', 'cv-swap-in');
          requestAnimationFrame(() => {
            if (el && el.classList) el.classList.add(cls);
          });
        };

        // Exclude live/high-frequency lists (batch-queue-list, list-video/audio/image, queue-list, history-list)
        // so file picking, probing, sorting, and live batch progress never flicker or stutter!
        const WATCH_LIST_IDS = [
          'batch-failed-list', 'rec-list', 'samples-list',
          'check-list', 'inspect-sections'
        ];
        const WATCH_TEXT_IDS = [
          'now-file-eyebrow', 'now-file-idx', 'overall-eyebrow', 'overall-sub',
          'done-summary', 'verdict-title', 'test-result', 'lbl-bench',
          'lbl-cache', 'main-ps-name', 'engine-sub'
        ];
        const lastListSig = {};
        const lastTextVal = {};

        const attachOrganicObservers = () => {
          WATCH_LIST_IDS.forEach(id => {
            const el = document.getElementById(id);
            if (!el || el.__cvObs) return;
            const getSig = () => {
              const kids = el.children;
              let s = kids.length + ':';
              for (let i = 0; i < Math.min(kids.length, 20); i++) {
                s += (kids[i].textContent || '').replace(/[0-9]+%|Elapsed\s*[0-9:]+|ETA\s*[0-9:]+/g, '').trim().slice(0, 48) + '|';
              }
              return s;
            };
            lastListSig[id] = getSig();
            const obs = new MutationObserver(() => {
              const nextSig = getSig();
              if (nextSig === lastListSig[id]) return;
              lastListSig[id] = nextSig;
              window.cvAnimateUpdate(el, 'drop');
            });
            obs.observe(el, { childList: true });
            el.__cvObs = obs;
          });

          WATCH_TEXT_IDS.forEach(id => {
            const el = document.getElementById(id);
            if (!el || el.__cvObs) return;
            lastTextVal[id] = (el.textContent || '').trim();
            const obs = new MutationObserver(() => {
              const cur = (el.textContent || '').trim();
              if (!cur || cur === lastTextVal[id]) return;
              lastTextVal[id] = cur;
              window.cvAnimateUpdate(el, 'swap');
            });
            obs.observe(el, { childList: true, characterData: true, subtree: true });
            el.__cvObs = obs;
          });

          // Smoothly drop in hidden cards/footers when they become visible
          ['batch-failed-card', 'verdict-box', 'done-summary', 'footer-done', 'footer-failed', 'hw-export-bar', 'pending-preset-banner'].forEach(id => {
            const el = document.getElementById(id);
            if (!el || el.__cvVisObs) return;
            let wasHidden = el.classList.contains('hidden');
            const obs = new MutationObserver(() => {
              const isHidden = el.classList.contains('hidden');
              if (wasHidden && !isHidden) window.cvAnimateUpdate(el, 'drop');
              wasHidden = isHidden;
            });
            obs.observe(el, { attributes: true, attributeFilter: ['class'] });
            el.__cvVisObs = obs;
          });
        };

        setTimeout(attachOrganicObservers, 120);
      }

      // Global Pull-to-Refresh Circle (browser-style top pull indicator)
      if (!window.__cvPtrWired) {
        window.__cvPtrWired = true;
        const curP = currentPage();
        const blockPtr = (curP === 'conversion_vault_p4a_convert_single.html' || curP === 'conversion_vault_p4_convert_batch.html');
        if (!blockPtr && document.body) {
          const ptrEl = document.createElement('div');
          ptrEl.id = 'cv-ptr-bubble';
          ptrEl.setAttribute('aria-hidden', 'true');
          ptrEl.innerHTML = '<svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.5" stroke-linecap="round" stroke-linejoin="round"><polyline points="23 4 23 10 17 10"/><path d="M20.49 15a9 9 0 1 1-2.12-9.36L23 10"/></svg>';
          document.body.appendChild(ptrEl);

          let ptrStartY = 0, ptrStartX = 0, ptrPulling = false, ptrReady = false, ptrSpinning = false, ptrRaf = 0, ptrDist = 0;
          const PTR_THRESHOLD = 74;

          const drawPtr = () => {
            ptrRaf = 0;
            if (!ptrPulling || ptrSpinning) return;
            const y = Math.min(92, ptrDist * 0.56);
            const prog = Math.min(1, ptrDist / PTR_THRESHOLD);
            const deg = Math.round(prog * 300);
            ptrEl.style.transition = 'none';
            ptrEl.style.opacity = String(Math.min(1, prog * 1.25));
            ptrEl.style.transform = 'translate3d(-50%, ' + (y - 10).toFixed(1) + 'px, 0) scale(' + (0.78 + prog * 0.24).toFixed(2) + ')';
            const svg = ptrEl.querySelector('svg');
            if (svg) svg.style.transform = 'rotate(' + deg + 'deg)';
          };

          const hidePtr = () => {
            if (ptrRaf) { cancelAnimationFrame(ptrRaf); ptrRaf = 0; }
            ptrEl.classList.remove('is-ready', 'is-spinning');
            ptrEl.style.transition = 'transform 0.24s cubic-bezier(0.22,1,0.36,1), opacity 0.22s ease';
            ptrEl.style.opacity = '0';
            ptrEl.style.transform = 'translate3d(-50%, -64px, 0) scale(0.75)';
            ptrPulling = false;
            ptrReady = false;
            ptrDist = 0;
          };

          document.addEventListener('touchstart', (e) => {
            if (ptrSpinning || !e.touches || e.touches.length !== 1) return;
            const scrollTop = window.scrollY || document.documentElement.scrollTop || 0;
            if (scrollTop > 2) return;
            const tgt = e.target;
            if (tgt && tgt.closest && tgt.closest('input, select, textarea, .modal-backdrop, .modal-sheet, .confirm-card')) return;
            ptrStartY = e.touches[0].clientY;
            ptrStartX = e.touches[0].clientX;
            ptrPulling = true;
            ptrReady = false;
            ptrDist = 0;
          }, { passive: true });

          document.addEventListener('touchmove', (e) => {
            if (!ptrPulling || ptrSpinning || !e.touches || e.touches.length !== 1) return;
            const dy = e.touches[0].clientY - ptrStartY;
            const dx = e.touches[0].clientX - ptrStartX;
            if (dy <= 0 || Math.abs(dx) > Math.abs(dy) * 1.15) {
              if (ptrDist > 0) hidePtr();
              else ptrPulling = false;
              return;
            }
            if ((window.scrollY || document.documentElement.scrollTop || 0) > 2) {
              hidePtr();
              return;
            }
            ptrDist = dy;
            const nowReady = dy >= PTR_THRESHOLD;
            if (nowReady !== ptrReady) {
              ptrReady = nowReady;
              ptrEl.classList.toggle('is-ready', ptrReady);
              if (ptrReady && typeof window.cvHaptic === 'function') window.cvHaptic('tick');
            }
            if (!ptrRaf) ptrRaf = requestAnimationFrame(drawPtr);
          }, { passive: true });

          document.addEventListener('touchend', () => {
            if (!ptrPulling || ptrSpinning) return;
            if (ptrReady) {
              ptrPulling = false;
              ptrSpinning = true;
              if (typeof window.cvHaptic === 'function') window.cvHaptic('confirm');
              ptrEl.classList.add('is-spinning');
              ptrEl.style.transition = 'transform 0.2s cubic-bezier(0.22,1,0.36,1)';
              ptrEl.style.transform = 'translate3d(-50%, 62px, 0) scale(1)';
              ptrEl.style.opacity = '1';
              setTimeout(() => {
                try {
                  if (curP === 'conversion_vault_p5_queue_history.html' && typeof window.loadJobsFromNative === 'function') {
                    window.loadJobsFromNative();
                    toast('Queue & History refreshed ✓');
                  } else if (curP === 'conversion_vault_p7_presets.html' && typeof window.syncHubFromVaultPresets === 'function') {
                    window.syncHubFromVaultPresets();
                    toast('Presets refreshed ✓');
                  } else if (curP === 'conversion_vault_p9_workflows.html' && typeof window.renderWorkflowsHub === 'function') {
                    window.renderWorkflowsHub();
                    toast('Workflows refreshed ✓');
                  } else if (curP === 'conversion_vault_p1_home.html') {
                    hydrateHardwareStrip();
                    toast('Dashboard refreshed ✓');
                  } else {
                    window.location.reload();
                    return;
                  }
                } catch (_) {}
                setTimeout(() => {
                  ptrSpinning = false;
                  hidePtr();
                }, 260);
              }, 380);
            } else {
              hidePtr();
            }
          }, { passive: true });

          document.addEventListener('touchcancel', () => {
            if (!ptrSpinning) hidePtr();
          }, { passive: true });
        }
      }
  }

  function normalizeThemeKey(raw) {
    const t = String(raw || 'dark').toLowerCase().trim();
    if (t === 'amoled' || t === 'light') return 'amoled';
    return 'dark';
  }

  function applySavedTheme() {
    let theme = safeGet('cv_theme', 'dark') || 'dark';
    if (hasBridge && typeof window.AndroidBridge.getSettings === 'function') {
      try {
        const s = JSON.parse(window.AndroidBridge.getSettings());
        if (s && s.theme) theme = s.theme;
      } catch (_) {}
    }
    const norm = normalizeThemeKey(theme);
    if (norm !== theme) {
      safeSet('cv_theme', norm);
      if (hasBridge && typeof window.AndroidBridge.saveSettings === 'function') {
        try { window.AndroidBridge.saveSettings(JSON.stringify({ theme: norm })); } catch (_) {}
      }
    }
    document.documentElement.setAttribute('data-theme', norm);
    document.querySelectorAll('[data-set-theme]').forEach(b => {
      b.classList.toggle('active', b.getAttribute('data-set-theme') === norm);
    });
  }

  function hydrateHardwareStrip() {
    if (!hasBridge || typeof window.AndroidBridge.getDeviceTelemetry !== 'function') return;
    if (!document.querySelector('.status-strip, .hw-grid, .hw-chip')) return;
    try {
      const t = JSON.parse(window.AndroidBridge.getDeviceTelemetry());
      const hwTag = document.querySelector('.status-strip .hw-tag');
      if (hwTag && t.model) hwTag.textContent = t.model;

      const stats = document.querySelectorAll('.status-metrics .mini-stat');
      if (stats.length >= 4) {
        const ramDisp = (t.ramTotal || '') + (t.ramType ? (' · ' + t.ramType) : '');
        const intDisp = (t.internalFree || '') + (t.storageType ? (' · ' + t.storageType) : '');
        const vals = [t.cpuSummary, ramDisp, intDisp, t.externalSdOtg];
        stats.forEach((box, idx) => {
          const vEl = box.querySelector('.mini-v');
          if (vEl && vals[idx]) {
            vEl.textContent = vals[idx];
            if (idx === 3 && vals[idx] !== 'None') vEl.style.color = 'var(--emerald)';
          }
        });
      }

      // Hydrate hardware chips on p2a_single & p3_batch
      document.querySelectorAll('.hw-chip').forEach(el => {
        if (t.model) el.textContent = t.model + ' · ' + (t.totalCores || '') + ' Cores';
      });

      // Hydrate Settings Hardware Profile grid (.hw-grid .hw-cell)
      document.querySelectorAll('.hw-grid .hw-cell').forEach(cell => {
        const k = (cell.querySelector('.hw-k')?.textContent || '').toLowerCase();
        const v = cell.querySelector('.hw-v');
        if (!v) return;
        if (k.includes('device model')) v.textContent = t.model || 'Android Device';
        else if (k.includes('soc')) v.textContent = (t.soc || 'SoC') + ' · ' + (t.totalCores || 8) + ' Cores';
        else if (k.includes('cpu clusters')) v.textContent = t.cpuSummary || (t.totalCores + ' Cores');
        else if (k.includes('ram')) v.textContent = (t.ramTotal || '—') + (t.ramType ? (' ' + t.ramType) : '') + ' · ' + (t.internalFree || '—') + (t.storageType ? (' ' + t.storageType) : '');
        else if (k.includes('abi') && t.abi) v.textContent = t.abi + ' · Android ' + (t.androidVersion || '');
        else if (k.includes('hw decode') && t.codecs) {
          const supported = [];
          if (t.codecs.h264HwDecode) supported.push('H.264 8-bit');
          if (t.codecs.hevc10bitHwDecode) supported.push('HEVC 10-bit');
          if (t.codecs.av1HwDecode) supported.push('AV1');
          v.textContent = supported.length ? supported.join(' · ') : 'Software Decode';
        }
      });

      // Hydrate Home green box expandable "Supported Formats on This Device" drawer
      const hfDrawer = document.getElementById('home-formats-drawer');
      if (hfDrawer) {
        let bench = null;
        try {
          if (typeof window.AndroidBridge.getSettings === 'function') {
            const st = JSON.parse(window.AndroidBridge.getSettings() || '{}');
            if (st && st.hwTestJson) bench = JSON.parse(st.hwTestJson);
          }
        } catch (_) {}
        const c = (bench && bench.codecs) || t.codecs || {};
        const enc = (bench && bench.ffmpegEncoders) || null;
        const hasSwAv1 = enc ? Boolean(enc['libsvtav1'] || enc['libaom-av1'] || enc['librav1e']) : false;
        const av1CanEnc = Boolean(c.av1HwEncode) || hasSwAv1;
        const fpsTxt = (bench && bench.ok && bench.fps > 0) ? (' · ~' + Number(bench.fps).toFixed(1) + ' fps') : '';

        const rows = [
          {
            name: 'H.264 8-bit (.mp4)',
            sub: (c.h264HwDecode ? 'HW Decode ✓' : 'SW Decode') + ' · ' + (c.h264HwEncode ? 'HW Encode ✓' : 'CPU x264') + fpsTxt,
            badge: c.h264HwDecode ? 'SUPPORTED ✓' : 'CPU SAFE',
            cls: 'hf-ok'
          },
          {
            name: 'HEVC / H.265 10-bit (.mkv / .mp4)',
            sub: (c.hevc10bitHwDecode ? '10-bit HW Decode ✓' : 'No 10-bit HW Decode') + ' · ' + (c.hevcHwEncode ? 'HW Encode ✓' : 'CPU x265'),
            badge: c.hevc10bitHwDecode ? '10-BIT HW ✓' : 'SW ONLY',
            cls: c.hevc10bitHwDecode ? 'hf-ok' : 'hf-warn'
          },
          {
            name: 'AV1 (.mp4 / .mkv)',
            sub: (c.av1HwDecode ? 'HW Decode ✓' : 'No HW Decode') + ' · ' + (c.av1HwEncode ? 'HW Encode ✓' : (hasSwAv1 ? 'CPU Encode' : 'No Encoder Detected')),
            badge: c.av1HwEncode ? 'FULL HW ✓' : (av1CanEnc ? 'SW ENC' : 'LIMITED'),
            cls: c.av1HwEncode ? 'hf-ok' : (av1CanEnc ? 'hf-warn' : 'hf-no')
          },
          {
            name: 'H.264 10-bit (Hi10P)',
            sub: c.h264_10bitHwDecode ? 'Hardware 10-bit AVC decoder reported' : 'No hardware Hi10P decoder on this SoC',
            badge: c.h264_10bitHwDecode ? 'HW DEC ✓' : 'NOT HW',
            cls: c.h264_10bitHwDecode ? 'hf-ok' : 'hf-warn'
          },
          {
            name: 'Audio & Photos',
            sub: 'Opus · FLAC · AAC · MP3 · WAV · WebP · JPG · PNG' + (av1CanEnc ? ' · AVIF' : ''),
            badge: 'READY ✓',
            cls: 'hf-ok'
          }
        ];

        hfDrawer.innerHTML = rows.map(r =>
          '<div class="hf-row">' +
            '<div class="hf-left">' +
              '<span class="hf-name">' + r.name + '</span>' +
              '<span class="hf-sub">' + r.sub + '</span>' +
            '</div>' +
            '<span class="hf-badge ' + r.cls + '">' + r.badge + '</span>' +
          '</div>'
        ).join('');
      }

      const bHomeFmt = document.getElementById('btn-home-formats');
      if (bHomeFmt && !bHomeFmt.__cvWired) {
        bHomeFmt.__cvWired = true;
        bHomeFmt.addEventListener('click', (e) => {
          e.preventDefault(); e.stopPropagation();
          const dr = document.getElementById('home-formats-drawer');
          const lbl = document.getElementById('lbl-home-formats');
          const ico = document.getElementById('ico-home-formats');
          if (!dr) return;
          const willOpen = dr.classList.contains('hidden');
          dr.classList.toggle('hidden', !willOpen);
          bHomeFmt.setAttribute('aria-expanded', willOpen ? 'true' : 'false');
          if (lbl) lbl.textContent = willOpen ? 'Hide Supported Formats' : 'More · Supported Formats on This Device';
          if (ico) ico.textContent = willOpen ? '▴' : '▾';
          if (willOpen && typeof window.cvAnimateUpdate === 'function') window.cvAnimateUpdate(dr, 'drop');
        });
      }
    } catch (_) {}
  }

  function probeAndHydrateSingleFile(fileObj) {
    if (!fileObj || !fileObj.path) return null;
    let info = null;
    if (hasBridge && typeof window.AndroidBridge.probeFile === 'function') {
      try { info = JSON.parse(window.AndroidBridge.probeFile(fileObj.path)); } catch (_) {}
    }
    const name = (info && info.filename) || fileObj.name || 'Selected file';
    const mb = info && info.sizeBytes ? (info.sizeBytes / (1024 * 1024)).toFixed(2) + ' MB'
             : (fileObj.sizeBytes ? (fileObj.sizeBytes / (1024 * 1024)).toFixed(2) + ' MB' : '');
    const dur = info && info.durationSec ? info.durationSec.toFixed(1) + 's' : '';

    const lblFname = document.getElementById('lbl-fname');
    if (lblFname) lblFname.textContent = name;
    document.querySelectorAll('.fb-name, .fp-name').forEach(el => { el.textContent = name; });
    document.querySelectorAll('.modal-sub').forEach(el => { el.textContent = 'Target: ' + name; });
    document.querySelectorAll('.fb-meta, .fmeta').forEach(el => {
      const parts = [mb, dur, info && info.format ? info.format.toUpperCase() : ''].filter(Boolean);
      if (parts.length) el.textContent = parts.join(' · ');
    });

    if (info) {
      safeSet('cv_last_probe', JSON.stringify(info));
      const sizeBytes = info.sizeBytes || fileObj.sizeBytes || 0;
      const sizeMbStr = sizeBytes ? (sizeBytes / (1024 * 1024)).toFixed(2) + ' MB' : '—';
      const durSec = info.durationSec || 0;
      const durStr = durSec > 0 ? durSec.toFixed(2) + 's' : '—';
      const fpsStr = info.fps > 0 ? (Math.round(info.fps * 100) / 100) + ' fps' : '—';
      const resStr = (info.width && info.height) ? (info.width + '×' + info.height) : '—';
      const brStr = info.bitrate > 0 ? (info.bitrate / 1000000).toFixed(2) + ' Mbps' : '—';
      const audBrStr = info.audioBitrate > 0 ? Math.round(info.audioBitrate / 1000) + ' kbps' : '—';

      document.querySelectorAll('.fb-size').forEach(el => { el.textContent = sizeMbStr; });
      if (fileObj.path) {
        const dirPath = fileObj.path.lastIndexOf('/') > 0 ? fileObj.path.substring(0, fileObj.path.lastIndexOf('/')) : fileObj.path;
        document.querySelectorAll('.fb-path').forEach(el => { el.textContent = dirPath; });
      }

      // Dedicated media-type-specific File Information on Single File Workspace (zero dummy data)
      if (currentPage() === 'conversion_vault_p2a_single.html') {
        const mCat = classifyExt(name);
        const gridEl = document.getElementById('single-info-grid');
        const tagEl = document.getElementById('single-probe-tag');
        const deepEl = document.getElementById('single-deep-meta');
        const badgeEl = document.querySelector('.single-badge');
        const esc = (s) => String(s == null ? '—' : s).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
        const cell = (k, v, cls) => '<div class="info-cell"><span class="info-k">' + esc(k) + '</span><span class="info-v' + (cls ? ' ' + cls : '') + '">' + esc(v) + '</span></div>';

        const renderAllTagsHtml = (tagsObj) => {
          const entries = (tagsObj && typeof tagsObj === 'object') ? Object.entries(tagsObj) : [];
          if (!entries.length) {
            return '<div class="raw-meta-pill" style="margin-top:8px;"><strong>Complete Metadata:</strong><br>No embedded metadata tags found in this file.</div>';
          }
          return '<div class="raw-meta-pill" style="margin-top:8px; max-height:220px; overflow-y:auto;">' +
            '<strong>Complete Metadata (' + entries.length + ' Tags):</strong><br>' +
            entries.map(([k, v]) => '<div style="padding:2px 0; border-bottom:1px dashed rgba(255,255,255,0.06); word-break:break-word;"><span style="color:var(--gold-text); font-weight:700;">' + esc(k) + ':</span> ' + esc(v) + '</div>').join('') +
          '</div>';
        };
        const deepPanel = document.getElementById('deep-probe-panel');
        const moreBtnLbl = document.getElementById('lbl-more-probe');

        if (mCat === 'i') {
          if (badgeEl) badgeEl.textContent = 'PHOTO';
          if (tagEl) tagEl.textContent = 'Native Photo Probe';
          if (moreBtnLbl) moreBtnLbl.textContent = 'More Information (Sensor, EXIF, Lens, GPS & Complete Metadata)';
          const extUp = (name.split('.').pop() || 'IMG').toUpperCase();
          const aspect = (info.width && info.height) ? ((info.width / info.height).toFixed(2) + ':1') : '—';
          const metaLbl = info.hasGps ? ('GPS + ' + (info.tagsCount || 0) + ' EXIF Tags') : (info.tagsCount > 0 ? (info.tagsCount + ' EXIF Tags') : 'Clean');
          if (gridEl) {
            gridEl.innerHTML =
              cell('Dimensions', resStr + (info.megapixels && info.megapixels !== '—' ? (' · ' + info.megapixels) : '')) +
              cell('Image Format', extUp) +
              cell('Color Space', (info.colorSpace && info.colorSpace !== '—') ? info.colorSpace : 'sRGB') +
              cell('File Size', sizeMbStr) +
              cell('Orientation', info.exifOrientation || 'Normal (0°)') +
              cell('Metadata', metaLbl, info.hasGps ? 'c-gold' : '');
          }
          if (deepPanel) {
            deepPanel.innerHTML =
              '<span class="probe-group-lbl">Photo Technical Specs &amp; Camera EXIF</span>' +
              '<div class="info-grid">' +
                cell('Exact Byte Size', sizeBytes ? (sizeBytes.toLocaleString() + ' B') : '—') +
                cell('Aspect Ratio', aspect) +
                cell('Camera', info.cameraModel || '—') +
                cell('Lens', info.lensModel || '—') +
                cell('Aperture &amp; Shutter', (info.aperture || '—') + ' · ' + (info.shutter || '—')) +
                cell('ISO &amp; Focal Length', (info.iso || '—') + ' · ' + (info.focalLength || '—')) +
                cell('Date Taken', info.dateTaken || '—') +
                cell('Software', info.software || '—') +
                cell('GPS Location', info.gpsCoords || 'None', info.hasGps ? 'c-gold' : '') +
                cell('MIME Type', info.mimeType || ('image/' + extUp.toLowerCase())) +
              '</div>' +
              renderAllTagsHtml(info.allTags);
          }
        } else if (mCat === 'a') {
          if (badgeEl) badgeEl.textContent = 'AUDIO';
          if (tagEl) tagEl.textContent = 'FFprobe Audio Stream';
          if (moreBtnLbl) moreBtnLbl.textContent = 'More Information (PCM, Bit Depth, Layout & Complete ID3 Tags)';
          const extUp = (name.split('.').pop() || 'AUDIO').toUpperCase();
          const chLbl = info.channels === 2 ? '2 ch (Stereo)' : (info.channels === 1 ? '1 ch (Mono)' : (info.channels ? info.channels + ' ch' : '—'));
          const srLbl = (info.sampleRate && info.sampleRate !== '—') ? (info.sampleRate + ' Hz') : '—';
          const effBr = audBrStr !== '—' ? audBrStr : (info.bitrate > 0 ? Math.round(info.bitrate / 1000) + ' kbps' : '—');
          if (gridEl) {
            gridEl.innerHTML =
              cell('Audio Codec', (info.audioCodec && info.audioCodec !== 'None') ? info.audioCodec.toUpperCase() : extUp) +
              cell('Bitrate', effBr) +
              cell('Duration', durStr) +
              cell('Sample Rate', srLbl) +
              cell('Channels', chLbl) +
              cell('Metadata', info.tagsCount > 0 ? (info.tagsCount + ' Tags Found') : 'Clean');
          }
          if (deepPanel) {
            deepPanel.innerHTML =
              '<span class="probe-group-lbl">Audio Stream (a:0) · PCM &amp; Container</span>' +
              '<div class="info-grid">' +
                cell('Codec Full Name', info.audioCodecLong || info.audioCodec || extUp) +
                cell('Profile', info.audioProfile || '—') +
                cell('Sample Format', info.audioSampleFmt || '—') +
                cell('Bits / Sample', info.audioBitsPerSample > 0 ? (info.audioBitsPerSample + '-bit') : '—') +
                cell('Channel Layout', info.channelLayout || chLbl) +
                cell('Container', info.formatLongName || info.format || extUp) +
                cell('Exact Byte Size', sizeBytes ? (sizeBytes.toLocaleString() + ' B') : '—') +
                cell('Streams &amp; Start', (info.streamCount || 1) + ' stream(s) · ' + (info.startTime || '0s')) +
              '</div>' +
              renderAllTagsHtml(info.allTags);
          }
        } else {
          if (badgeEl) badgeEl.textContent = 'VIDEO';
          if (tagEl) tagEl.textContent = 'FFprobe Deep Stream';
          if (moreBtnLbl) moreBtnLbl.textContent = 'More Information (Intra/GOP, Chroma, Color, Audio & Complete Metadata)';
          const vCodecLbl = (info.videoCodec && info.videoCodec !== 'None') ? (info.videoCodec.toUpperCase() + (info.pixFmt && info.pixFmt !== '—' ? ' (' + info.pixFmt + ')' : '')) : '—';
          const aStreamLbl = (info.audioCodec && info.audioCodec !== 'None')
            ? (info.audioCodec.toUpperCase() + (audBrStr !== '—' ? ' · ' + audBrStr : '') + (info.sampleRate && info.sampleRate !== '—' ? ' · ' + info.sampleRate + ' Hz' : ''))
            : 'No Audio Track';
          const vBrStr = info.videoBitrate > 0 ? ((info.videoBitrate / 1000000).toFixed(2) + ' Mbps') : brStr;
          if (gridEl) {
            gridEl.innerHTML =
              cell('Resolution &amp; FPS', resStr + (fpsStr !== '—' ? ' · ' + fpsStr : '')) +
              cell('Video Codec', vCodecLbl) +
              cell('Source Bitrate', brStr) +
              cell('Duration', durStr) +
              cell('Audio Stream', aStreamLbl) +
              cell('Metadata', info.hasGps ? ('GPS + ' + (info.tagsCount || 0) + ' Tags') : (info.tagsCount > 0 ? (info.tagsCount + ' Tags Found') : 'Clean'), info.hasGps ? 'c-gold' : '');
          }
          if (deepPanel) {
            deepPanel.innerHTML =
              '<span class="probe-group-lbl">Video Stream (v:0) · Intra/GOP, Chroma &amp; Color</span>' +
              '<div class="info-grid">' +
                cell('Frame Structure', info.frameStructure || '—') +
                cell('B-Frames &amp; Refs', (info.hasBFrames >= 0 ? info.hasBFrames + ' B-fr' : '—') + ' · ' + (info.refs >= 0 ? info.refs + ' ref' : '—')) +
                cell('Chroma &amp; Bit Depth', (info.chromaSubsampling || '—') + ' · ' + (info.bitDepth || '—') + (info.chromaLocation && info.chromaLocation !== '—' ? (' · ' + info.chromaLocation) : '')) +
                cell('Pixel Format', info.pixFmt || '—') +
                cell('Profile &amp; Level', (info.videoProfile || '—') + ' @ ' + (info.videoLevel || '—')) +
                cell('Color Space / Prim.', (info.colorSpace || '—') + ' / ' + (info.colorPrimaries || '—')) +
                cell('Transfer &amp; Range', (info.colorTransfer || '—') + ' · ' + (info.colorRange || '—')) +
                cell('Video Bitrate', vBrStr) +
                cell('Frames &amp; Timebase', (info.nbFrames || '—') + ' fr · tbn ' + (info.timeBase || '—')) +
                cell('SAR / DAR', (info.sar || '—') + ' / ' + (info.dar || '—')) +
                cell('Field Order', info.fieldOrder || 'Progressive', 'c-emerald') +
                cell('Codec Full Name', info.videoCodecLong || info.videoCodec || '—') +
              '</div>' +
              '<span class="probe-group-lbl" style="margin-top:8px;">Audio (a:0), Subtitles &amp; Container</span>' +
              '<div class="info-grid">' +
                cell('Audio Codec &amp; Fmt', (info.audioCodec || 'None').toUpperCase() + (info.audioSampleFmt && info.audioSampleFmt !== '—' ? (' · ' + info.audioSampleFmt) : '')) +
                cell('Audio Channels', (info.channelLayout && info.channelLayout !== '—' ? info.channelLayout : (info.channels ? info.channels + ' ch' : '—')) + (audBrStr !== '—' ? (' · ' + audBrStr) : '')) +
                cell('Container Format', info.formatLongName || info.format || '—') +
                cell('Streams / Subs / Ch.', (info.streamCount || 0) + ' str · ' + (info.subtitleCount || 0) + ' sub · ' + (info.chapterCount || 0) + ' ch') +
              '</div>' +
              renderAllTagsHtml(info.allTags);
          }
        }
      }

      // Hydrate every .info-cell dynamically from real FFprobe data (skip on Stream Inspector which owns full media-aware rendering)
      if (currentPage() !== 'conversion_vault_t4_inspector.html') document.querySelectorAll('.info-cell').forEach(cell => {
        const k = (cell.querySelector('.info-k')?.textContent || '').toLowerCase();
        const v = cell.querySelector('.info-v');
        if (!v || v.id === 'perf-size' || v.id === 'perf-res') return;
        if (k.includes('resolution')) v.textContent = resStr + (fpsStr !== '—' ? ' · ' + fpsStr : '');
        else if (k.includes('video codec') || k.includes('codec & tag')) v.textContent = (info.videoCodec || '—').toUpperCase() + (info.pixFmt && info.pixFmt !== '—' ? ' (' + info.pixFmt + ')' : '');
        else if (k.includes('source bitrate') || k.includes('overall bitrate')) v.textContent = brStr;
        else if (k.includes('duration')) v.textContent = durStr;
        else if (k.includes('audio stream') || k.includes('audio codec')) v.textContent = (info.audioCodec || 'None').toUpperCase() + (audBrStr !== '—' ? ' · ' + audBrStr : '') + (info.sampleRate && info.sampleRate !== '—' ? ' · ' + info.sampleRate + ' Hz' : '');
        else if (k.includes('detected metadata') || k.includes('privacy risk')) v.textContent = info.hasGps ? 'GPS + Container Tags Found' : (info.tagsSummary || 'Clean');
        else if (k.includes('format name')) v.textContent = info.format || '—';
        else if (k.includes('exact byte size')) v.textContent = sizeBytes ? (sizeBytes.toLocaleString() + ' B (' + sizeMbStr + ')') : '—';
        else if (k.includes('profile')) v.textContent = info.videoProfile || '—';
        else if (k.includes('pixel fmt')) v.textContent = info.pixFmt || '—';
        else if (k.includes('color')) v.textContent = info.colorSpace || '—';
        else if (k.includes('fps')) v.textContent = fpsStr;
        else if (k.includes('sample rate')) v.textContent = info.sampleRate ? (info.sampleRate + ' Hz') : '—';
        else if (k.includes('channels')) v.textContent = info.channels ? (info.channels + ' ch') : '—';
        else if (k.includes('audio bitrate')) v.textContent = audBrStr;
        else if (k.includes('subtitle')) v.textContent = (info.subtitleCount || 0) + ' Tracks';
        else if (k.includes('moov') || k.includes('container')) v.textContent = (info.format || '—') + ' · ' + (info.streamCount || 0) + ' Streams';
      });

      const jsonPre = document.getElementById('json-out') || document.querySelector('pre.json-box');
      if (jsonPre && currentPage() === 'conversion_vault_t4_inspector.html') {
        jsonPre.textContent = JSON.stringify(info.raw || info, null, 2);
      }
      if (typeof window.applyMetadataFileFromNative === 'function') {
        window.applyMetadataFileFromNative(fileObj, info);
      }
      if (typeof window.updateSingleFileFromProbe === 'function') {
        window.updateSingleFileFromProbe(fileObj, info);
      }
      if (typeof window.refreshSinglePhotoAudioPerf === 'function') {
        window.refreshSinglePhotoAudioPerf(fileObj, info);
      }
      if (typeof window.syncToolFromNative === 'function') {
        window.syncToolFromNative(fileObj, info);
      }
    }
    return info;
  }

  window.onVaultFilesPicked = function (payload) {
    if (!payload) return;
    const mode = payload.mode || 'single';
    const files = payload.files || [];
    const page = currentPage();

    if (window.__pickingWorkflowDir && mode === 'folder') {
      window.__pickingWorkflowDir = false;
      const wfFolderPath = (payload.folderPath && String(payload.folderPath).trim())
        || ((files[0] && files[0].path && String(files[0].path).includes('/'))
          ? String(files[0].path).substring(0, String(files[0].path).lastIndexOf('/'))
          : ('/storage/emulated/0/' + (payload.folderName || 'ConversionVault')));
      if (typeof window.onVaultWorkflowDirPicked === 'function') {
        window.onVaultWorkflowDirPicked({
          folderPath: wfFolderPath,
          folderName: payload.folderName || wfFolderPath.split('/').filter(Boolean).pop() || 'Folder',
          treeUri: payload.treeUri || ''
        });
      }
      return;
    }

    if (window.__pickingCustomDest && mode === 'folder') {
      window.__pickingCustomDest = false;
      const folderPath = (payload.folderPath && payload.folderPath.trim())
        || ((files[0] && files[0].path) ? files[0].path.substring(0, files[0].path.lastIndexOf('/')) : ('/storage/emulated/0/' + (payload.folderName || 'ConversionVault')));
      if (page === 'conversion_vault_p6_settings.html') {
        const vLbl = document.getElementById('lbl-vault-path') || document.querySelector('.vault-path, .path-val');
        if (vLbl) vLbl.textContent = folderPath.replace(/\/$/, '') + '/';
        if (hasBridge && typeof window.AndroidBridge.saveSettings === 'function') {
          window.AndroidBridge.saveSettings(JSON.stringify({ defaultVaultFolder: folderPath }));
        }
        toast('Default Vault Folder saved: ' + folderPath);
        return;
      }
      if (page === 'conversion_vault_p3b_output.html' || page === 'conversion_vault_p3b_output_single.html') {
        window.__cvCustomOutDir = folderPath;
        safeSet('cv_last_custom_out_dir', folderPath);
        try { window.dispatchEvent(new CustomEvent('cv_custom_folder_picked', { detail: { path: folderPath } })); } catch (_) {}
        const cLbl = document.getElementById('lbl-custom-path');
        if (cLbl) cLbl.textContent = folderPath.replace(/\/$/, '') + '/';
        toast('Custom folder set: ' + folderPath);
        return;
      }
      window.__customToolDir = folderPath;
      const dLbl = document.getElementById('lbl-dest-path');
      if (dLbl && typeof window.setCustomDestFromNative !== 'function') dLbl.textContent = folderPath + '/';
      if (typeof window.setCustomDestFromNative === 'function') window.setCustomDestFromNative(folderPath);
      return;
    }

    if (page === 'conversion_vault_t9_custom_module.html') {
      if (typeof window.onVaultCustomModuleFilesPicked === 'function') window.onVaultCustomModuleFilesPicked(files);
      return;
    }

    if (page === 'conversion_vault_p2b_multi_collector.html') {
      if (typeof window.setCollectedFromNative === 'function') window.setCollectedFromNative(getActiveFiles());
      const existing = getActiveFiles();
      const merged = existing.concat(files);
      setActiveFiles('multi', merged);
      if (typeof window.setCollectedFromNative === 'function') window.setCollectedFromNative(merged);
      toast('Added ' + files.length + ' files (' + merged.length + ' total)');
      return;
    }

    if (page === 'conversion_vault_p2_select.html') {
      if (!isPresetFlowMode() && window.VaultPresets) window.VaultPresets.clearPendingPreset();
      // Unified Collect & Drop: append Single, Multi, or Folder picks into ONE shared basket (deduped by path)
      const pending = (isPresetFlowMode() && window.VaultPresets) ? window.VaultPresets.getPendingPreset() : null;
      const reqCode = pending && pending.cat ? (pending.cat === 'audio' ? 'a' : (pending.cat === 'image' ? 'i' : 'v')) : null;
      const reqLabel = pending && pending.cat ? (pending.cat === 'audio' ? 'Audio' : (pending.cat === 'image' ? 'Photo' : 'Video')) : '';
      const catPlural = { v: 'Videos', a: 'Audios', i: 'Photos' };

      const existing = getActiveFiles().filter(f => !reqCode || classifyExt(f.name) === reqCode);
      const seenPaths = new Set(existing.map(x => x.path || x.name));
      let added = 0;
      let rejectedCount = 0;
      const rejectedCats = new Set();
      const merged = existing.slice();

      files.forEach(f => {
        const fc = classifyExt(f.name);
        if (!fc) return;
        if (reqCode && fc !== reqCode) {
          rejectedCount++;
          rejectedCats.add(catPlural[fc] || 'Other files');
          return;
        }
        const key = f.path || f.name;
        if (!seenPaths.has(key)) {
          seenPaths.add(key);
          merged.push(f);
          added++;
        }
      });

      setActiveFiles(merged.length > 1 ? 'multi' : 'single', merged);
      if (typeof window.renderUnifiedPickBasket === 'function') {
        window.renderUnifiedPickBasket();
      }
      if (merged.length > 0) {
        try {
          const boxEl = document.getElementById('picked-box');
          if (boxEl) {
            boxEl.classList.remove('just-added');
            void boxEl.offsetWidth;
            boxEl.classList.add('just-added');
          }
          window.scrollTo({ top: 0, behavior: 'smooth' });
        } catch (_) {}
      }

      const warnEl = document.getElementById('pending-preset-warn');
      if (rejectedCount > 0 && reqCode) {
        const rejStr = Array.from(rejectedCats).join(' and ');
        const msg = merged.length === 0
          ? (rejStr + ' are invalid for this ' + reqLabel + ' preset. No ' + reqLabel.toLowerCase() + ' file is selected.')
          : (rejStr + ' are invalid for this ' + reqLabel + ' preset (removed). Kept ' + merged.length + ' ' + reqLabel.toLowerCase() + ' file' + (merged.length === 1 ? '' : 's') + '.');
        if (warnEl) { warnEl.textContent = '⚠ ' + msg; warnEl.classList.remove('hidden'); }
        toast(msg);
      } else {
        if (warnEl) warnEl.classList.add('hidden');
        toast(added > 0 ? ('Added ' + added + (added === 1 ? ' file' : ' files') + ' (' + merged.length + ' total)') : ('Already in list (' + merged.length + ' total)'));
      }
      return;
    }

    setActiveFiles(mode, files);

    if (files.length > 0) {
      probeAndHydrateSingleFile(files[0]);
      syncEmptyFileState(page);
      toast('Loaded: ' + files[0].name);
    }
  };

  window.onVaultEvent = function (ev) {
    if (!ev) return;
    if (currentPage() === 'conversion_vault_p5_queue_history.html') {
      const nowEv = Date.now();
      if (ev.type !== 'job_progress' || !window.__cvLastQhEv || (nowEv - window.__cvLastQhEv) > 480) {
        window.__cvLastQhEv = nowEv;
        renderNativeJobs();
      }
    }
    if (typeof window.onLiveEngineEvent === 'function') {
      window.onLiveEngineEvent(ev);
    }
    if (ev.type === 'job_done') toast('Conversion completed!');
    if (ev.type === 'job_failed') toast('Job failed — check log in Queue');
  };

  function renderNativeJobs() {
    if (typeof window.refreshVaultQueueHistory === 'function') {
      window.refreshVaultQueueHistory();
    }
  }

  function enqueueSimpleToolJob(moduleName, mediaType, ext, commandArgs, baseNameOverride) {
    const files = getActiveFiles();
    if (!files.length) {
      toast('Pick a file first');
      if (hasBridge) window.AndroidBridge.pickFile();
      return;
    }
    if (!hasBridge) {
      toast('Native engine runs inside Android APK');
      return;
    }
    const probe = JSON.parse(safeGet('cv_last_probe', '{}') || '{}');
    const res = JSON.parse(window.AndroidBridge.enqueueJob(JSON.stringify({
      module: moduleName,
      mediaType: mediaType,
      inputPath: files[0].path,
      outputBaseName: baseNameOverride || '',
      outputExt: ext,
      durationMs: Math.round((probe.durationSec || 0) * 1000),
      commandArgs: commandArgs
    })));
    if (res && res.ok) {
      consumePendingDetachOnReconvert(res.jobId || '');
      safeSet('cv_batch_job_ids', '[]');
      if (res.jobId) safeSet('cv_active_job_id', res.jobId);
      clearActiveSelection();
      const targetUrl = moduleName === 'Integrity_Repair'
        ? 'conversion_vault_p4a_convert_single.html?mode=recover'
        : 'conversion_vault_p4a_convert_single.html';
      navigateTo(targetUrl);
    } else {
      toast('Engine error: ' + ((res && res.error) || 'Failed to queue'));
    }
  }

  function getFlowModeQuerySuffix() {
    if (isWorkflowFlowMode()) return '?mode=workflow';
    if (isPresetFlowMode()) return '?mode=preset';
    return '';
  }

  function closeTopmostVisibleDialog() {
    // While OLED Focus Mode (OELV) is active, swallow Back completely (exit ONLY via 2.5s hold-to-wake)
    const activeOled = document.querySelector('.oled-overlay:not(.hidden), .cv-oled-overlay:not(.hidden)');
    if (activeOled || window.__cvOledActive) {
      return true;
    }
    const selectors = [
      '.info-pop-backdrop:not(.hidden)',
      '.modal-backdrop:not(.hidden)',
      '.bak-sheet-backdrop:not(.hidden)',
      '.vp-backdrop:not(.hidden)',
      '.help-backdrop:not(.hidden)',
      '.cm-modal-backdrop:not(.hidden)',
      '[role="dialog"]:not(.hidden)'
    ];
    for (let i = 0; i < selectors.length; i++) {
      const els = Array.from(document.querySelectorAll(selectors[i]));
      if (els.length > 0) {
        const top = els[els.length - 1];
        top.classList.add('hidden');
        return true;
      }
    }
    return false;
  }

  function resolveLogicalBackTarget(page) {
    const p = page || currentPage();
    if (p === 'conversion_vault_p1_home.html') return null;
    const modeQ = getFlowModeQuerySuffix();
    if (p === 'conversion_vault_p2_select.html') return 'conversion_vault_p1_home.html';
    if (p === 'conversion_vault_p2b_multi_collector.html') return 'conversion_vault_p2_select.html' + modeQ;
    if (p === 'conversion_vault_p2a_single.html') {
      if (safeGet('cv_reconvert_from_qh', '') === '1') return 'conversion_vault_p5_queue_history.html';
      try { if (localStorage.getItem('cv_single_back_to_grade_studio') === '1') return 'conversion_vault_grade_studio.html'; } catch (_) {}
      return 'conversion_vault_p2_select.html' + modeQ;
    }
    if (p === 'conversion_vault_p3_batch.html') {
      if (safeGet('cv_reconvert_from_qh', '') === '1') return 'conversion_vault_p5_queue_history.html';
      return 'conversion_vault_p2_select.html' + modeQ;
    }
    if (p === 'conversion_vault_p3b_output_single.html') {
      return 'conversion_vault_p2a_single.html' + modeQ;
    }
    if (p === 'conversion_vault_p3b_output.html') {
      return 'conversion_vault_p3_batch.html' + (modeQ ? (modeQ + '&step=perf') : '?step=perf');
    }
    if (p === 'conversion_vault_p4a_convert_single.html' || p === 'conversion_vault_p4_convert_batch.html') {
      return window.location.search.includes('from=history') ? 'conversion_vault_p5_queue_history.html' : 'conversion_vault_p1_home.html';
    }
    if (p === 'conversion_vault_p8_playback_tester.html') {
      if (window.location.search.includes('from=presets')) return 'conversion_vault_p7_presets.html';
      if (window.location.search.includes('from=suggestor')) return 'conversion_vault_t7_suggestor.html';
      return 'conversion_vault_p1_home.html';
    }
    return 'conversion_vault_p1_home.html';
  }

  function performLogicalBack(page) {
    const p = page || currentPage();
    if (closeTopmostVisibleDialog()) return true;
    const target = resolveLogicalBackTarget(p);
    if (!target) return false;
    const baseTarget = target.split('?')[0];
    if (baseTarget === 'conversion_vault_p1_home.html') {
      clearActiveSelection();
      clearStalePendingPreset();
      if (typeof clearPendingWorkflow === 'function') clearPendingWorkflow();
      safeSet('cv_reconvert_from_qh', '');
    } else if (baseTarget === 'conversion_vault_grade_studio.html') {
      try { localStorage.removeItem('cv_single_back_to_grade_studio'); localStorage.removeItem('cv_direct_grade_handoff'); } catch (_) {}
    } else if (baseTarget === 'conversion_vault_p5_queue_history.html') {
      safeSet('cv_reconvert_from_qh', '');
    } else if (p === 'conversion_vault_p3b_output_single.html' || p === 'conversion_vault_p3b_output.html') {
      safeSet('cv_restore_from_output', '1');
    }
    navigateTo(target);
    return true;
  }

  function wireBackButtons(page) {
    const bound = new Set();
    const bindEl = (el) => {
      if (!el || bound.has(el) || el.id === 'btn-go-home') return;
      bound.add(el);
      el.addEventListener('click', (e) => {
        e.preventDefault(); e.stopImmediatePropagation();
        if (typeof window.onVaultSystemBack === 'function' && window.onVaultSystemBack() === true) return;
        performLogicalBack(page);
      }, true);
    };
    ['btn-back-home', 'btn-back', 'btn-top-back', 'btn-foot-back'].forEach(id => bindEl(document.getElementById(id)));
    document.querySelectorAll('.back-btn').forEach(bindEl);
  }


  function syncEmptyFileState(page) {
    const needsFilePages = [
      'conversion_vault_p2a_single.html',
      'conversion_vault_t1_metadata.html',
      'conversion_vault_t2_compressor.html',
      'conversion_vault_t4_inspector.html',
      'conversion_vault_t8_integrity.html'
    ];
    if (!needsFilePages.includes(page)) return;
    const hasFile = getActiveFiles().length > 0;
    const lbl = document.getElementById('lbl-fname');
    if (!hasFile && lbl) lbl.textContent = 'No file selected';
    const fmeta = document.getElementById('lbl-fmeta');
    if (!hasFile && fmeta) fmeta.textContent = 'Tap Pick File to choose a media file';
    if (!hasFile) {
      document.querySelectorAll('.info-cell .info-v').forEach(v => {
        if (v.id !== 'perf-size' && v.id !== 'perf-res') v.textContent = '—';
      });
    }
    document.querySelectorAll('main .card, main section').forEach((sec, idx) => {
      if (idx === 0 || sec.querySelector('#btn-pick')) return;
      sec.classList.toggle('cv-dimmed', !hasFile);
    });
  }

  function clearStalePendingPreset() {
    try { localStorage.removeItem('cv_pending_preset'); } catch (_) {}
    try { if (hasBridge && typeof window.AndroidBridge.setAppState === 'function') window.AndroidBridge.setAppState('cv_pending_preset', ''); } catch (_) {}
    if (window.VaultPresets && typeof window.VaultPresets.clearPendingPreset === 'function') {
      try { window.VaultPresets.clearPendingPreset(); } catch (_) {}
    }
  }

  function wirePage(page) {
    if (page === 'conversion_vault_p1_home.html') {
      clearActiveSelection();
      clearStalePendingPreset();
      if (typeof clearPendingWorkflow === 'function') clearPendingWorkflow();
    }
    if (page === 'conversion_vault_p2_select.html') {
      if (!isPresetFlowMode()) clearStalePendingPreset();
      if (!isWorkflowFlowMode() && typeof clearPendingWorkflow === 'function') clearPendingWorkflow();
    }
    if (page === 'conversion_vault_p2a_single.html') {
      try {
        const rawHandoff = localStorage.getItem('cv_direct_grade_handoff');
        if (rawHandoff) {
          const ho = JSON.parse(rawHandoff);
          if (ho && ho.file && ho.file.path) {
            setActiveFiles('single', [ho.file]);
          }
          if (ho && ho.gradeId) {
            window.__cvDirectGradeId = ho.gradeId;
            window.__cvDirectGradeName = ho.gradeName || String(ho.gradeId).replace(/^(generated|custom):/, '').replace(/\.(cvgrade|cube)$/i, '').replace(/_/g, ' ');
            window.__cvDirectGradeEngine = (ho.gradeEngine === 'cpu' || ho.gradeEngine === 'gpu') ? ho.gradeEngine : '';
            if (typeof window.applyDirectGradeToSingle === 'function') {
              window.applyDirectGradeToSingle(window.__cvDirectGradeId, ho.file || null, window.__cvDirectGradeEngine);
            }
          }
          localStorage.setItem('cv_single_back_to_grade_studio', '1');
          setTimeout(() => {
            const secBody = document.querySelector('.s-format .sec-body');
            if (secBody && window.__cvDirectGradeId && !document.getElementById('cv-direct-grade-banner') && !document.getElementById('sp-direct-grade-box')) {
              const b = document.createElement('div');
              b.id = 'cv-direct-grade-banner';
              b.style.cssText = 'padding:11px 13px; border-radius:11px; border:1.5px solid rgba(16,185,129,0.65); background:linear-gradient(135deg, rgba(16,185,129,0.16), rgba(16,185,129,0.06)); display:flex; flex-direction:column; gap:3px; margin-bottom:2px;';
              const gNameEsc = String(window.__cvDirectGradeName || 'CV Grade').replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;');
              b.innerHTML =
                '<div style="display:flex; align-items:center; justify-content:space-between; gap:8px;">' +
                  '<span style="font-size:12px; font-weight:800; color:var(--emerald);">✓ Active Color Grade Locked In</span>' +
                  '<span style="font-family:var(--mono); font-size:9.5px; font-weight:800; padding:2px 7px; border-radius:999px; background:var(--emerald-soft); border:1px solid rgba(16,185,129,0.5); color:var(--emerald);">' + (window.__cvDirectGradeEngine === 'cpu' ? 'CPU 16-BIT CLEAN' : 'GPU FAST · COLOR LAB') + '</span>' +
                '</div>' +
                '<div style="font-size:11px; color:var(--text); font-family:var(--mono); font-weight:700;">' + gNameEsc + ' · Color + Spatial FX</div>' +
                '<div id="cv-direct-grade-banner-sub" style="font-size:10.5px; color:var(--muted); line-height:1.4;">' + String(window.__cvDirectGradeBannerSub || 'Match Source (original format & scale) is pre-selected as default — tap Move to Convert or change any setting below.').replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;') + '</div>';
              secBody.insertBefore(b, secBody.firstChild);
            }
            toast('Loaded file & CV Grade ✓');
          }, 120);
        }
      } catch (_) {}
    }
    if (page === 'conversion_vault_p1_home.html' || page === 'conversion_vault_p2_select.html') {
      try { localStorage.removeItem('cv_single_back_to_grade_studio'); localStorage.removeItem('cv_grade_studio_resume'); localStorage.removeItem('cv_direct_grade_handoff'); } catch (_) {}
    }
    if (page === 'conversion_vault_grade_studio.html') {
      try { localStorage.removeItem('cv_single_back_to_grade_studio'); localStorage.removeItem('cv_direct_grade_handoff'); } catch (_) {}
    }
    if (page === 'conversion_vault_p1_home.html' || page === 'conversion_vault_p2_select.html') { safeSet('cv_reconvert_from_qh', ''); safeSet('cv_detach_on_reconvert_ids', ''); try { localStorage.removeItem('cv_detach_on_reconvert_ids'); } catch (_) {} }
    wireBackButtons(page);
    syncEmptyFileState(page);

    const activeFiles = getActiveFiles();
    if (activeFiles.length > 0 && page !== 'conversion_vault_p1_home.html' && page !== 'conversion_vault_p2_select.html' && page !== 'conversion_vault_p2a_single.html' && page !== 'conversion_vault_p3_batch.html') {
      probeAndHydrateSingleFile(activeFiles[0]);
    }

    if (page === 'conversion_vault_p2_select.html') {
      let pickSortMode = 'added';
      let pickSearchQuery = '';
      let pickSearchOpen = false;
      const sortPickedFiles = (arr) => {
        const list = (arr || []).slice();
        if (pickSortMode === 'name_asc') list.sort((a, b) => String(a.name || '').localeCompare(String(b.name || ''), undefined, { sensitivity: 'base' }));
        else if (pickSortMode === 'name_desc') list.sort((a, b) => String(b.name || '').localeCompare(String(a.name || ''), undefined, { sensitivity: 'base' }));
        else if (pickSortMode === 'size_desc') list.sort((a, b) => (b.sizeBytes || 0) - (a.sizeBytes || 0));
        else if (pickSortMode === 'size_asc') list.sort((a, b) => (a.sizeBytes || 0) - (b.sizeBytes || 0));
        return list;
      };

      const renderUnifiedPickBasket = () => {
        const raw = getActiveFiles();
        const sorted = sortPickedFiles(raw);
        const card = document.getElementById('picked-box') || document.getElementById('picked-card');
        const listEl = document.getElementById('picked-files-list');
        const sortRow = document.getElementById('picked-sort-row');
        const btnCont = document.getElementById('btn-continue');
        const ctaStatus = document.getElementById('cta-status');

        if (!sorted.length) {
          if (card) card.classList.add('hidden');
          if (sortRow) sortRow.classList.add('hidden');
          if (listEl) listEl.innerHTML = '';
          if (btnCont) btnCont.disabled = true;
          if (ctaStatus) ctaStatus.textContent = 'No source selected';
          ['card-single', 'card-multi', 'card-folder'].forEach(id => {
            const cEl = document.getElementById(id);
            if (cEl) cEl.classList.remove('is-picked');
          });
          if (typeof window.setSelectionLayout === 'function') window.setSelectionLayout(false, 0);
          return;
        }

        const counts = { v: 0, a: 0, i: 0 };
        let totalBytes = 0;
        sorted.forEach(f => {
          const c = classifyExt(f.name);
          if (c) counts[c]++;
          totalBytes += (f.sizeBytes || 0);
        });
        const mb = (totalBytes / (1024 * 1024)).toFixed(2);
        if (typeof window.showSelection === 'function') {
          if (sorted.length === 1) {
            const f = sorted[0];
            const ext = (f.name.split('.').pop() || 'FILE').toUpperCase();
            window.showSelection('single', f.name, ext + ' · ' + mb + ' MB · Add more below or tap Continue', counts);
          } else {
            window.showSelection('multi', sorted.length + ' Files Selected', 'Total Size: ' + mb + ' MB · Add more below or tap Continue', counts);
          }
        }
        if (sortRow) sortRow.classList.toggle('hidden', sorted.length <= 1);
        if (ctaStatus) ctaStatus.textContent = sorted.length + (sorted.length === 1 ? ' file ready' : ' files ready');
        if (btnCont) btnCont.disabled = false;

        if (listEl) {
          const esc = (s) => String(s || '').replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
          if (!window.__pickCatOpen) window.__pickCatOpen = { v: true, a: true, i: true };
          // Hide any category with 0 files completely (never show 0-count pills or empty toggles)
          [['cnt-v', counts.v], ['cnt-a', counts.a], ['cnt-i', counts.i]].forEach(([id, val]) => {
            const el = document.getElementById(id);
            const pill = el && el.closest('.bpill');
            if (pill) pill.style.display = val > 0 ? '' : 'none';
          });
          const qLow = String(pickSearchQuery || '').trim().toLowerCase();
          const filtered = qLow ? sorted.filter(f => String(f.name || '').toLowerCase().includes(qLow)) : sorted;
          const groups = [
            { key: 'v', label: 'Videos', color: '#38bdf8', items: filtered.filter(f => classifyExt(f.name) === 'v') },
            { key: 'a', label: 'Audios', color: 'var(--emerald)', items: filtered.filter(f => classifyExt(f.name) === 'a') },
            { key: 'i', label: 'Photos', color: 'var(--gold-text)', items: filtered.filter(f => classifyExt(f.name) === 'i') }
          ].filter(g => g.items.length > 0);
          if (qLow && groups.length === 0) {
            listEl.innerHTML = '<div style="padding:12px; text-align:center; font-size:12px; color:var(--muted); border:1px dashed var(--border); border-radius:8px;">No queued files match &ldquo;' + esc(pickSearchQuery.trim()) + '&rdquo;</div>';
            return;
          }
          listEl.innerHTML = groups.map(g => {
            const isOpen = qLow ? true : !!window.__pickCatOpen[g.key];
            const rowsHtml = (isOpen && g.items.length > 0) ? g.items.map(f => {
              const sz = f.sizeBytes ? (f.sizeBytes < 1024 * 1024 ? (f.sizeBytes / 1024).toFixed(0) + ' KB' : (f.sizeBytes / (1024 * 1024)).toFixed(2) + ' MB') : '—';
              const key = esc(f.path || f.name);
              return '<div style="display:flex; justify-content:space-between; align-items:center; gap:8px; padding:6px 8px; border-radius:7px; border:1px solid var(--border); background:var(--card);">' +
                '<div style="min-width:0;">' +
                  '<div style="font-size:11.5px; font-weight:700; color:var(--text); white-space:nowrap; overflow:hidden; text-overflow:ellipsis;">' + esc(f.name) + '</div>' +
                  '<div style="font-size:10px; font-family:var(--mono); color:var(--muted);">' + sz + '</div>' +
                '</div>' +
                '<button type="button" data-rm-pick="' + key + '" style="border:none; background:transparent; color:var(--crimson); font-size:15px; font-weight:800; padding:2px 6px; cursor:pointer;" aria-label="Remove file">×</button>' +
              '</div>';
            }).join('') : '';
            const emptyHint = (isOpen && g.items.length === 0)
              ? '<div style="font-size:10.5px; color:var(--muted); padding:4px 6px;">No ' + g.label.toLowerCase() + ' added yet</div>'
              : '';
            return '<div style="flex-shrink:0; border:1px solid var(--border); border-radius:8px; background:var(--surface);">' +
              '<button type="button" data-tgl-pick-cat="' + g.key + '" style="width:100%; display:flex; justify-content:space-between; align-items:center; padding:8px 10px; border:none; background:transparent; color:var(--text); font-size:12px; font-weight:800; cursor:pointer;">' +
                '<span style="color:' + g.color + ';">' + g.label + ' (' + g.items.length + ')</span>' +
                '<span style="font-size:11px; color:var(--muted);">' + (isOpen ? '▴' : '▾') + '</span>' +
              '</button>' +
              (isOpen ? ('<div style="display:flex; flex-direction:column; gap:5px; padding:0 8px 8px;">' + rowsHtml + emptyHint + '</div>') : '') +
            '</div>';
          }).join('');
        }
      };
      window.renderUnifiedPickBasket = renderUnifiedPickBasket;

      const bind = (id, fn) => {
        const el = document.getElementById(id);
        if (el) el.addEventListener('click', (e) => {
          if (!hasBridge) return;
          e.preventDefault(); e.stopImmediatePropagation();
          fn();
        }, true);
      };
      bind('card-single', () => window.AndroidBridge.pickFile());
      bind('card-multi', () => window.AndroidBridge.pickMultipleFiles());
      bind('card-folder', () => window.AndroidBridge.pickFolder());

      const selPickSort = document.getElementById('sel-pick-sort');
      if (selPickSort) {
        (function restorePickSort() {
          let saved = '';
          try {
            if (window.AndroidBridge && typeof window.AndroidBridge.getAppState === 'function') {
              saved = window.AndroidBridge.getAppState('cv_sort_pick') || '';
            }
          } catch (_) {}
          if (!saved) {
            try { saved = localStorage.getItem('cv_sort_pick') || ''; } catch (_) {}
          }
          if (saved && Array.from(selPickSort.options).some(o => o.value === saved)) {
            pickSortMode = saved;
            selPickSort.value = saved;
          }
        })();
        selPickSort.addEventListener('change', () => {
          pickSortMode = selPickSort.value || 'added';
          try {
            if (window.AndroidBridge && typeof window.AndroidBridge.setAppState === 'function') {
              window.AndroidBridge.setAppState('cv_sort_pick', pickSortMode);
            }
          } catch (_) {}
          try { localStorage.setItem('cv_sort_pick', pickSortMode); } catch (_) {}
          const sorted = sortPickedFiles(getActiveFiles());
          setActiveFiles(sorted.length > 1 ? 'multi' : 'single', sorted);
          renderUnifiedPickBasket();
        });
      }

      const btnPickSearchToggle = document.getElementById('btn-pick-search-toggle');
      const pickSearchWrap = document.getElementById('picked-search-wrap');
      const inpPickSearch = document.getElementById('inp-pick-search');
      const btnPickSearchClear = document.getElementById('btn-pick-search-clear');
      if (btnPickSearchToggle && pickSearchWrap && inpPickSearch) {
        btnPickSearchToggle.addEventListener('click', () => {
          pickSearchOpen = !pickSearchOpen;
          pickSearchWrap.classList.toggle('hidden', !pickSearchOpen);
          btnPickSearchToggle.style.borderColor = pickSearchOpen ? 'var(--crimson)' : 'var(--border)';
          btnPickSearchToggle.style.color = pickSearchOpen ? 'var(--crimson)' : 'var(--text)';
          if (pickSearchOpen) {
            inpPickSearch.focus();
          } else if (pickSearchQuery) {
            pickSearchQuery = '';
            inpPickSearch.value = '';
            if (btnPickSearchClear) btnPickSearchClear.classList.add('hidden');
            renderUnifiedPickBasket();
          }
        });
        inpPickSearch.addEventListener('input', () => {
          pickSearchQuery = inpPickSearch.value || '';
          if (btnPickSearchClear) btnPickSearchClear.classList.toggle('hidden', !pickSearchQuery.trim());
          renderUnifiedPickBasket();
        });
        if (btnPickSearchClear) {
          btnPickSearchClear.addEventListener('click', () => {
            pickSearchQuery = '';
            inpPickSearch.value = '';
            btnPickSearchClear.classList.add('hidden');
            renderUnifiedPickBasket();
            inpPickSearch.focus();
          });
        }
      }

      const btnClearPick = document.getElementById('btn-clear-pick');
      if (btnClearPick) {
        btnClearPick.addEventListener('click', () => {
          pickSearchQuery = '';
          pickSearchOpen = false;
          if (inpPickSearch) inpPickSearch.value = '';
          if (pickSearchWrap) pickSearchWrap.classList.add('hidden');
          if (btnPickSearchClear) btnPickSearchClear.classList.add('hidden');
          if (btnPickSearchToggle) { btnPickSearchToggle.style.borderColor = 'var(--border)'; btnPickSearchToggle.style.color = 'var(--text)'; }
          setActiveFiles('single', []);
          renderUnifiedPickBasket();
          toast('Cleared collected files');
        }, true);
      }

      document.addEventListener('click', (e) => {
        const tgl = e.target.closest('[data-tgl-pick-cat]');
        if (tgl) {
          const k = tgl.getAttribute('data-tgl-pick-cat');
          if (!window.__pickCatOpen) window.__pickCatOpen = { v: true, a: true, i: true };
          window.__pickCatOpen[k] = !window.__pickCatOpen[k];
          renderUnifiedPickBasket();
          return;
        }
        const rm = e.target.closest('[data-rm-pick]');
        if (!rm) return;
        const key = rm.getAttribute('data-rm-pick');
        const next = getActiveFiles().filter(f => (f.path || f.name) !== key);
        setActiveFiles(next.length > 1 ? 'multi' : 'single', next);
        renderUnifiedPickBasket();
      });

      const btnCont = document.getElementById('btn-continue');
      if (btnCont) btnCont.addEventListener('click', (e) => {
        e.preventDefault(); e.stopImmediatePropagation();
        let sorted = sortPickedFiles(getActiveFiles());
        const pending = (isPresetFlowMode() && window.VaultPresets) ? window.VaultPresets.getPendingPreset() : null;
        if (pending && pending.cat) {
          const reqCode = pending.cat === 'audio' ? 'a' : (pending.cat === 'image' ? 'i' : 'v');
          const reqLabel = pending.cat === 'audio' ? 'Audio' : (pending.cat === 'image' ? 'Photo' : 'Video');
          const validOnly = sorted.filter(f => classifyExt(f.name) === reqCode);
          const warnEl = document.getElementById('pending-preset-warn');
          if (validOnly.length !== sorted.length) {
            sorted = validOnly;
            setActiveFiles(sorted.length > 1 ? 'multi' : 'single', sorted);
            renderUnifiedPickBasket();
          }
          if (!sorted.length) {
            const msg = 'No ' + reqLabel.toLowerCase() + ' file is selected — please select at least one ' + reqLabel.toLowerCase() + ' file for this preset.';
            if (warnEl) { warnEl.textContent = '⚠ ' + msg; warnEl.classList.remove('hidden'); }
            toast(msg);
            return;
          }
          if (warnEl) warnEl.classList.add('hidden');
        }
        if (!sorted.length) { toast('Add at least one file first'); return; }
        setActiveFiles(sorted.length > 1 ? 'multi' : 'single', sorted);
        if (isWorkflowFlowMode() && getPendingWorkflow()) {
          navigateTo('conversion_vault_p3_batch.html?mode=workflow');
          return;
        }
        const qSuffix = (isPresetFlowMode() && pending && pending.cat) ? '?mode=preset' : '';
        if (sorted.length === 1) navigateTo('conversion_vault_p2a_single.html' + qSuffix);
        else navigateTo('conversion_vault_p3_batch.html' + qSuffix);
      }, true);

      // Wire Workflow Launcher Card (normal mode) vs Active Workflow Banner (?mode=workflow)
      const wfModeActive = isWorkflowFlowMode();
      if (!wfModeActive) clearPendingWorkflow();
      const activeWf = wfModeActive ? getPendingWorkflow() : null;
      const wfBanner = document.getElementById('active-workflow-banner');
      const wfLauncherWrap = document.getElementById('workflow-launcher-wrap');
      if (activeWf && wfBanner) {
        if (wfLauncherWrap) wfLauncherWrap.classList.add('hidden');
        wfBanner.classList.remove('hidden');
        const bt = document.getElementById('wf-banner-title');
        const br = document.getElementById('wf-banner-routes');
        if (bt) bt.textContent = 'Workflow: ' + activeWf.name;
        if (br) {
          const vDir = (activeWf.video && activeWf.video.outputDir) || '01_Media_Engine/Videos';
          const aDir = (activeWf.audio && activeWf.audio.outputDir) || '01_Media_Engine/Audios';
          const iDir = (activeWf.image && activeWf.image.outputDir) || '01_Media_Engine/Images';
          br.textContent = 'Video → ' + vDir + ' · Audio → ' + aDir + ' · Image → ' + iDir + ' (Select files below, then press Continue)';
        }
        if (new URLSearchParams(window.location.search).get('wf_quickdrop') === '1') {
          const preFound = getActiveFiles();
          if (preFound.length > 0) {
            if (typeof window.renderUnifiedPickBasket === 'function') window.renderUnifiedPickBasket();
            toast('📂 Loaded ' + preFound.length + ' file(s) from Quick-Drop folder(s)');
          }
        }
        const exitBtn = document.getElementById('btn-wf-exit');
        if (exitBtn) exitBtn.addEventListener('click', () => {
          clearPendingWorkflow();
          navigateTo('conversion_vault_p2_select.html');
        });
      } else if (wfLauncherWrap) {
        if (isPresetFlowMode()) {
          wfLauncherWrap.classList.add('hidden');
        } else {
          const savedWfs = getSavedWorkflows();
          const selWf = document.getElementById('sel-quick-workflow');
          const btnLaunch = document.getElementById('btn-launch-workflow');
          const btnGoto = document.getElementById('btn-goto-workflows');
          if (savedWfs.length > 0 && selWf && btnLaunch) {
            selWf.innerHTML = '<option value="" selected>— Select a Workflow (None) —</option>' +
              savedWfs.map(w => '<option value="' + w.id.replace(/"/g, '&quot;') + '">' + String(w.name || 'Workflow').replace(/</g, '&lt;') + '</option>').join('');
            selWf.value = '';
            selWf.classList.remove('hidden');
            btnLaunch.classList.remove('hidden');
            btnLaunch.disabled = true;
            if (btnGoto) btnGoto.classList.add('hidden');
            const cardEl = document.getElementById('workflow-launcher-card');
            const badgeEl = document.getElementById('wf-launcher-badge');
            selWf.addEventListener('change', () => {
              const hasPick = !!selWf.value;
              btnLaunch.disabled = !hasPick;
              if (cardEl) cardEl.classList.toggle('is-picked', hasPick);
              if (badgeEl) badgeEl.textContent = hasPick ? 'Workflow Selected · Ready to Launch' : 'Optional · No Workflow Selected';
            });
            btnLaunch.addEventListener('click', () => {
              if (!selWf.value) { toast('Choose a workflow first'); return; }
              const picked = savedWfs.find(w => w.id === selWf.value);
              if (!picked) return;
              safeSet('cv_pending_workflow', JSON.stringify(picked));
              if (window.VaultPresets) window.VaultPresets.clearPendingPreset();
              navigateTo('conversion_vault_p2_select.html?mode=workflow');
            });
          } else if (btnGoto) {
            btnGoto.addEventListener('click', () => navigateTo('conversion_vault_p9_workflows.html'));
          }
        }
      }

      renderUnifiedPickBasket();
    }

    if (page === 'conversion_vault_p2b_multi_collector.html') {
      const bFiles = document.getElementById('btn-add-files');
      const bFolder = document.getElementById('btn-add-folder');
      const bNext = document.getElementById('btn-next-workspace');
      if (bFiles) bFiles.addEventListener('click', (e) => { if (hasBridge) { e.preventDefault(); e.stopImmediatePropagation(); window.AndroidBridge.pickMultipleFiles(); } }, true);
      if (bFolder) bFolder.addEventListener('click', (e) => { if (hasBridge) { e.preventDefault(); e.stopImmediatePropagation(); window.AndroidBridge.pickFolder(); } }, true);
      if (bNext) bNext.addEventListener('click', (e) => { e.preventDefault(); e.stopImmediatePropagation(); navigateTo('conversion_vault_p3_batch.html'); }, true);
    }

    if (page === 'conversion_vault_p2a_single.html') {
      const reconvNotice = safeGet('cv_reconvert_notice', '');
      if (reconvNotice) { safeSet('cv_reconvert_notice', ''); setTimeout(() => toast(reconvNotice), 350); }
      const activeFiles = getActiveFiles();
      const firstFile = activeFiles[0];
      const fileCat = firstFile ? classifyExt(firstFile.name) : 'v';
      let singlePhotoCfg = null;
      let singleAudioCfg = null;
      let photoTouched = false;
      let audioTouched = false;
      window.__cvSingleMediaMode = fileCat;

      const getRoomPresetsForCat = (targetCat) => {
        if (!hasBridge || typeof window.AndroidBridge.getPresets !== 'function') return [];
        try {
          const all = JSON.parse(window.AndroidBridge.getPresets(false) || '[]');
          return all.filter(p => {
            const c = String(p.category || 'Video').toLowerCase();
            if (targetCat === 'image') return c.includes('ima');
            if (targetCat === 'audio') return c.includes('aud');
            return !c.includes('ima') && !c.includes('aud');
          }).map(p => {
            let parsed = {};
            try { parsed = JSON.parse(p.extraFlags || '{}'); } catch (_) {}
            return { raw: p, parsed };
          });
        } catch (_) { return []; }
      };

      const presetBox = document.getElementById('main-preset-box');
      const perfSec = document.getElementById('sec-perf');

      const resetUntouchedMainUI = () => {
        if (perfSec) perfSec.classList.add('is-untouched');
        const stPill = document.getElementById('fmt-status-pill');
        if (stPill) stPill.textContent = 'Not Selected';
        const tEl = document.getElementById('perf-time');
        const fEl = document.getElementById('perf-fps');
        const sEl = document.getElementById('perf-size');
        const rEl = document.getElementById('perf-res');
        if (tEl) tEl.textContent = '—';
        if (fEl) fEl.textContent = 'Select format above';
        if (sEl) sEl.textContent = '—';
        if (rEl) rEl.textContent = '—';
        const footT = document.getElementById('foot-title');
        const footS = document.getElementById('foot-sub');
        if (footT) footT.textContent = 'No format selected';
        if (footS) footS.textContent = 'Choose a format in Section 2 first';
        const mvBtn = document.getElementById('btn-move-convert');
        if (mvBtn) mvBtn.disabled = true;
      };

      if (fileCat === 'i') {
        // PHOTO MODE: start in neutral dark untouched state until user chooses a format or preset
        if (presetBox) presetBox.style.display = 'none';
        if (perfSec) {
          perfSec.classList.add('is-untouched');
          perfSec.querySelectorAll('.field, #core-cmd-pill, #core-warn-note').forEach(el => { el.style.display = 'none'; });
        }
        const badgeEl = document.querySelector('.single-badge');
        if (badgeEl) badgeEl.textContent = 'PHOTO';
        singlePhotoCfg = { format: '', quality: 88, scale: 'original', orient: 'auto', meta: 'wipe', colorSpace: 'srgb_444', crop: 'original', filter: 'none', brightness: 0, lut: window.__cvDirectGradeId || 'none' };

        if (presetBox && !document.getElementById('native-photo-single-card')) {
          const card = document.createElement('div');
          card.id = 'native-photo-single-card';
          card.style.cssText = 'padding:12px; border-radius:12px; border:1px solid var(--border); background:var(--card-elev); display:flex; flex-direction:column; gap:10px; transition:border-color 0.2s ease, background 0.2s ease;';
          card.innerHTML =
            '<div style="display:flex; justify-content:space-between; align-items:center;">' +
              '<span id="sp-card-title" style="font-size:12px; font-weight:800; color:var(--muted);">' + (window.__cvDirectGradeId ? 'FFmpeg Color Grade + Photo Engine' : 'Native Photo Engine (Skia + Exif + Heif)') + '</span>' +
              '<span id="sp-card-badge" style="font-size:10px; font-family:var(--mono); color:var(--subtle);">NOT SELECTED</span>' +
            '</div>' +
            (window.__cvDirectGradeId ? (
              '<div id="sp-direct-grade-box" style="padding:9px 11px; border-radius:9px; border:1.5px solid rgba(16,185,129,0.6); background:rgba(16,185,129,0.12); display:flex; flex-direction:column; gap:2px;">' +
                '<div style="font-size:11px; font-weight:800; color:var(--emerald);">✓ Color Grade Pre-Applied from Color Lab</div>' +
                '<div style="font-size:10.5px; font-family:var(--mono); color:var(--text); font-weight:700;">' + String(window.__cvDirectGradeName || window.__cvDirectGradeId).replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;') + ' · Color + Spatial FX</div>' +
                '<div id="sp-direct-grade-sub" style="font-size:10px; color:var(--muted); line-height:1.35;">Match Source (original format &amp; scale) pre-selected — editable below.</div>' +
              '</div>'
            ) : '') +
            '<button type="button" id="btn-sp-toggle-presets" style="width:100%; display:flex; justify-content:space-between; align-items:center; padding:8px 10px; border-radius:8px; border:1px solid var(--border); background:var(--surface); color:var(--muted); font-size:12px; font-weight:700; cursor:pointer;"><span id="lbl-sp-presets-cnt">Presets</span><span id="lbl-sp-presets-arrow">▾</span></button>' +
            '<div id="sp-saved-presets-wrap" style="display:none; flex-wrap:wrap; gap:6px;"></div>' +
            '<div><label style="font-size:11px; color:var(--muted); display:block; margin-bottom:4px;">Output Format</label>' +
              '<select id="sp-fmt" style="width:100%; padding:8px; border-radius:8px; background:var(--card); color:var(--text); border:1px solid var(--border); font-size:12px;">' +
                '<option value="" selected>— Select Photo Format —</option>' +
                '<option value="webp">.webp (Modern)</option>' +
                '<option value="jpg">.jpg (Universal)</option>' +
                '<option value="png">.png (Lossless)</option>' +
                '<option value="heic">.heic (HEIF High-Eff)</option>' +
                '<option value="avif">.avif (Ultra Small)</option>' +
              '</select></div>' +
            '<div id="sp-controls-wrap" style="display:flex; flex-direction:column; gap:10px;">' +
              '<div style="display:grid; grid-template-columns:1fr 1fr; gap:8px;">' +
                '<div><label style="font-size:11px; color:var(--muted); display:block; margin-bottom:4px;">Max Width Scale</label>' +
                  '<select id="sp-scale" style="width:100%; padding:8px; border-radius:8px; background:var(--card); color:var(--text); border:1px solid var(--border); font-size:12px;">' +
                    '<option value="original" selected>Keep Original</option>' +
                    '<option value="3840">3840 px (4K)</option>' +
                    '<option value="1920">1920 px</option>' +
                    '<option value="1080">1080 px</option>' +
                    '<option value="720">720 px</option>' +
                  '</select></div>' +
                '<div><label style="font-size:11px; color:var(--muted); display:block; margin-bottom:4px;">Orientation</label>' +
                  '<select id="sp-orient" style="width:100%; padding:8px; border-radius:8px; background:var(--card); color:var(--text); border:1px solid var(--border); font-size:12px;">' +
                    '<option value="auto" selected>Auto-Orient (EXIF)</option>' +
                    '<option value="keep">Keep Original</option>' +
                    '<option value="90cw">Rotate 90° CW</option>' +
                    '<option value="90ccw">Rotate 90° CCW</option>' +
                    '<option value="180">Rotate 180°</option>' +
                    '<option value="hflip">Flip Horizontal</option>' +
                    '<option value="vflip">Flip Vertical</option>' +
                  '</select></div>' +
                '<div><label style="font-size:11px; color:var(--muted); display:block; margin-bottom:4px;">Aspect Crop</label>' +
                  '<select id="sp-crop" style="width:100%; padding:8px; border-radius:8px; background:var(--card); color:var(--text); border:1px solid var(--border); font-size:12px;">' +
                    '<option value="original" selected>Original (No Crop)</option>' +
                    '<option value="1:1">1:1 Square</option>' +
                    '<option value="4:5">4:5 Portrait</option>' +
                    '<option value="9:16">9:16 Vertical</option>' +
                    '<option value="16:9">16:9 Widescreen</option>' +
                    '<option value="3:2">3:2 Classic</option>' +
                  '</select></div>' +
                '<div style="grid-column:1/-1;"><label style="font-size:11px; color:var(--muted); display:block; margin-bottom:4px;">Color Filter</label>' +
                  '<select id="sp-filter" style="width:100%; padding:8px; border-radius:8px; background:var(--card); color:var(--text); border:1px solid var(--border); font-size:12px;">' +
                    '<option value="none" selected>Original</option>' +
                    '<option value="vivid">Vivid (+25% Sat)</option>' +
                    '<option value="contrast">Auto Contrast</option>' +
                    '<option value="warm">Warm Tone</option>' +
                    '<option value="cool">Cool Tone</option>' +
                    '<option value="grayscale">Grayscale (B&amp;W)</option>' +
                    '<option value="invert">Invert Colors</option>' +
                  '</select></div>' +
                '<div style="grid-column:1/-1;"><div style="display:flex; justify-content:space-between; font-size:11px; color:var(--muted); margin-bottom:4px;"><span>Brightness</span><strong id="sp-bright-lbl" style="color:var(--text);">0</strong></div>' +
                  '<input type="range" id="sp-bright" min="-20" max="20" step="2" value="0" style="width:100%;"></div>' +
              '</div>' +
              '<div><div style="display:flex; justify-content:space-between; font-size:11px; color:var(--muted); margin-bottom:4px;"><span>Image Quality</span><strong id="sp-qual-lbl" style="color:var(--text);">88%</strong></div>' +
                '<input type="range" id="sp-qual" min="15" max="100" value="88" style="width:100%;"></div>' +
              '<div style="padding:10px 11px; border-radius:10px; border:1px dashed rgba(16,185,129,0.55); background:rgba(16,185,129,0.08); display:flex; flex-direction:column; gap:6px;">' +
                '<div style="display:flex; justify-content:space-between; align-items:center; font-family:var(--mono); font-size:10px; font-weight:800; color:var(--emerald); text-transform:uppercase; letter-spacing:0.05em;"><span>Metadata Remover &amp; EXIF/GPS Privacy</span><span style="padding:2px 6px; border-radius:4px; background:rgba(16,185,129,0.16); border:1px solid rgba(16,185,129,0.35);">PRIVACY SHIELD</span></div>' +
                '<select id="sp-meta" style="width:100%; padding:8px; border-radius:8px; background:var(--card); color:var(--text); border:1px solid var(--border); font-size:12px;">' +
                  '<option value="wipe" selected>Wipe All EXIF &amp; GPS</option>' +
                  '<option value="deep">Forensic Scrub</option>' +
                  '<option value="gps">Strip GPS Only</option>' +
                  '<option value="keep">Keep EXIF</option>' +
                '</select>' +
              '</div>' +
              '<div style="display:flex; justify-content:flex-end;">' +
                '<button type="button" id="btn-sp-save-preset" disabled style="padding:6px 12px; border-radius:8px; border:1px solid var(--border); background:var(--card); color:var(--text); font-size:11.5px; font-weight:700; cursor:pointer;">+ Save Image Preset</button>' +
              '</div>' +
            '</div>';
          presetBox.parentNode.insertBefore(card, presetBox.nextSibling);

          const updatePhotoPerf = () => {
            if (!photoTouched || !singlePhotoCfg.format) {
              resetUntouchedMainUI();
              return;
            }
            const photoWasUntouched = !!(perfSec && perfSec.classList.contains('is-untouched'));
            if (perfSec) perfSec.classList.remove('is-untouched');
            if (photoWasUntouched && typeof window.revealPerfSectionAndScroll === 'function') window.revealPerfSectionAndScroll();
            let pInfo = {};
            try { pInfo = JSON.parse(safeGet('cv_last_probe', '{}') || '{}'); } catch (_) {}
            const bytes = pInfo.sizeBytes || (firstFile && firstFile.sizeBytes) || 0;
            const srcMB = bytes > 0 ? (bytes / (1024 * 1024)) : 0;
            const w = pInfo.width || 0;
            const h = pInfo.height || 0;
            const mp = (w > 0 && h > 0) ? ((w * h) / 1000000) : Math.max(1, srcMB * 3);
            const maxW = parseInt(singlePhotoCfg.scale, 10) || 0;
            const scaleArea = (maxW > 0 && w > maxW) ? Math.pow(maxW / w, 2) : 1.0;
            const fmt = singlePhotoCfg.format;
            const imgEst = (window.VaultEstimator && typeof window.VaultEstimator.estimateImage === 'function')
              ? window.VaultEstimator.estimateImage(
                  { name: (firstFile && firstFile.name) || 'photo.jpg', sizeMB: srcMB, width: w, height: h },
                  singlePhotoCfg,
                  { cores: (typeof state !== 'undefined' && state.cores) || 'auto', threads: (typeof state !== 'undefined' && state.threads) || 8 }
                )
              : null;
            const outMp = mp * scaleArea;
            const q = (singlePhotoCfg.quality || 88) / 100;
            const estSec = imgEst ? imgEst.sec : (fmt === 'avif' ? Math.max(0.6, outMp * 0.22) : Math.max(0.12, outMp * 0.035));
            const estMB = imgEst ? imgEst.outMB : Math.max(0.04, outMp * 0.22 * q);
            const delta = srcMB > 0 ? Math.round(((estMB - srcMB) / srcMB) * 100) : 0;
            const sign = delta <= 0 ? delta + '%' : '+' + delta + '%';
            const ramMB = imgEst ? imgEst.ramMB : Math.max(24, Math.round((w > 0 && h > 0 ? (w * h * 4) / (1024 * 1024) : srcMB * 8) * 1.4));
            const tEl = document.getElementById('perf-time');
            const fEl = document.getElementById('perf-fps');
            const sEl = document.getElementById('perf-size');
            const rEl = document.getElementById('perf-res');
            if (tEl) tEl.textContent = estSec < 1 ? '<1s' : ('~' + estSec.toFixed(1) + 's');
            if (fEl) fEl.textContent = imgEst ? imgEst.fpsLbl : (fmt === 'avif' ? 'FFmpeg AVIF · Single Pass' : ('Native Skia · ' + (w && h ? (w + '×' + h) : 'Full Res')));
            if (sEl) sEl.textContent = srcMB > 0 ? (srcMB.toFixed(2) + ' → ' + estMB.toFixed(2) + ' MB (' + sign + ')') : 'Probing size...';
            if (rEl) rEl.textContent = '~' + ramMB + ' MB RAM · <0.1% Batt';
          };

          const syncPhotoSummary = (fromUserInteraction) => {
            const fmtEl = document.getElementById('sp-fmt');
            if (fromUserInteraction) {
              if (!fmtEl.value) fmtEl.value = 'webp';
              photoTouched = !!fmtEl.value;
            }
            const ctrlWrap = document.getElementById('sp-controls-wrap');
            const titleEl = document.getElementById('sp-card-title');
            const badgeCard = document.getElementById('sp-card-badge');
            const tglBtn = document.getElementById('btn-sp-toggle-presets');
            const saveBtn = document.getElementById('btn-sp-save-preset');

            if (!photoTouched || !fmtEl.value) {
              card.style.borderColor = 'var(--border)';
              card.style.background = 'var(--card-elev)';
              if (titleEl) titleEl.style.color = 'var(--muted)';
              if (badgeCard) { badgeCard.textContent = 'NOT SELECTED'; badgeCard.style.color = 'var(--subtle)'; }
              if (tglBtn) tglBtn.style.color = 'var(--muted)';
              if (ctrlWrap) ctrlWrap.classList.remove('is-untouched');
              if (saveBtn) saveBtn.disabled = true;
              resetUntouchedMainUI();
              return;
            }

            singlePhotoCfg.format = fmtEl.value;
            singlePhotoCfg.scale = document.getElementById('sp-scale').value;
            singlePhotoCfg.orient = document.getElementById('sp-orient').value;
            singlePhotoCfg.meta = document.getElementById('sp-meta').value;
            singlePhotoCfg.crop = document.getElementById('sp-crop').value;
            singlePhotoCfg.filter = document.getElementById('sp-filter').value;
            singlePhotoCfg.brightness = parseInt(document.getElementById('sp-bright').value, 10) || 0;
            singlePhotoCfg.quality = parseInt(document.getElementById('sp-qual').value, 10) || 88;
            if (window.__cvDirectGradeId) singlePhotoCfg.lut = window.__cvDirectGradeId;

            card.style.borderColor = 'rgba(16,185,129,0.45)';
            card.style.background = 'rgba(16,185,129,0.06)';
            if (titleEl) titleEl.style.color = 'var(--emerald)';
            if (badgeCard) { badgeCard.textContent = 'PHOTO FORMAT'; badgeCard.style.color = 'var(--muted)'; }
            if (tglBtn) tglBtn.style.color = 'var(--text)';
            if (ctrlWrap) ctrlWrap.classList.remove('is-untouched');
            if (saveBtn) saveBtn.disabled = false;

            const bLbl = document.getElementById('sp-bright-lbl');
            if (bLbl) bLbl.textContent = singlePhotoCfg.brightness > 0 ? ('+' + singlePhotoCfg.brightness) : String(singlePhotoCfg.brightness);
            document.getElementById('sp-qual-lbl').textContent = singlePhotoCfg.format === 'png' ? 'Lossless' : (singlePhotoCfg.quality + '%');
            const stPill = document.getElementById('fmt-status-pill');
            const footT = document.getElementById('foot-title');
            const footS = document.getElementById('foot-sub');
            if (stPill) stPill.textContent = '.' + singlePhotoCfg.format.toUpperCase();
            if (footT) footT.textContent = 'Native Photo Engine Ready';
            if (footS) footS.textContent = '.' + singlePhotoCfg.format.toUpperCase() + (singlePhotoCfg.format === 'png' ? ' · Lossless' : (' · Q' + singlePhotoCfg.quality)) + (window.__cvDirectGradeName ? (' · Grade:' + window.__cvDirectGradeName) : '') + ' · ' + singlePhotoCfg.meta;
            const mvBtn = document.getElementById('btn-move-convert');
            if (mvBtn) mvBtn.disabled = false;
            updatePhotoPerf();
          };
          window.refreshSinglePhotoAudioPerf = updatePhotoPerf;

          let spPresetsOpen = false;
          const BUILTIN_IMG_PRESETS = [
            { raw: { name: 'WebP Crisp 85%', container: 'webp', crfOrBitrate: '85' }, parsed: { cfg: { fmt: 'webp', qual: 85, scale: 'original', orient: 'auto', meta: 'wipe', crop: 'original', filter: 'none', brightness: 0 } } }
          ];
          const renderSavedImagePresets = () => {
            const wrap = document.getElementById('sp-saved-presets-wrap');
            const cntEl = document.getElementById('lbl-sp-presets-cnt');
            const arrEl = document.getElementById('lbl-sp-presets-arrow');
            if (!wrap) return;
            const merged = (window.VaultPresets && window.VaultPresets.hasBridge())
              ? window.VaultPresets.listActive('image')
              : getRoomPresetsForCat('image');
            if (cntEl) {
              const selNm = window.__cvSelectedPhotoPresetName || '';
              cntEl.textContent = selNm
                ? ('✓ ' + selNm + ' · Selected')
                : (merged.length > 0 ? 'Select preset from saved presets' : 'No saved presets yet');
              cntEl.style.color = selNm ? 'var(--emerald)' : '';
            }
            if (arrEl) arrEl.textContent = spPresetsOpen ? '▴' : '▾';
            wrap.style.display = spPresetsOpen ? 'flex' : 'none';
            wrap.innerHTML = merged.map((s, i) =>
              '<button type="button" data-sp-saved="' + i + '" style="padding:6px 11px; border-radius:8px; border:1px solid var(--border); background:var(--card); color:var(--text); font-size:11.5px; font-weight:700; cursor:pointer;">' + s.raw.name.replace(/</g, '&lt;') + '</button>'
            ).join('');
            wrap.querySelectorAll('[data-sp-saved]').forEach(btn => {
              btn.addEventListener('click', () => {
                const s = merged[parseInt(btn.getAttribute('data-sp-saved'), 10)];
                if (!s) return;
                const c = s.parsed.cfg || {};
                const fmt = (c.fmt || c.format || s.raw.container || 'webp').replace(/^\./, '').toLowerCase();
                if (Array.from(document.getElementById('sp-fmt').options).some(o => o.value === fmt)) document.getElementById('sp-fmt').value = fmt;
                if (c.scale) document.getElementById('sp-scale').value = String(c.scale);
                if (c.orient) document.getElementById('sp-orient').value = String(c.orient);
                if (c.meta) document.getElementById('sp-meta').value = String(c.meta);
                if (c.crop) document.getElementById('sp-crop').value = String(c.crop);
                if (c.filter) document.getElementById('sp-filter').value = String(c.filter);
                if (typeof c.brightness !== 'undefined') document.getElementById('sp-bright').value = String(c.brightness);
                const q = parseInt(c.qual || c.quality || s.raw.crfOrBitrate, 10);
                if (q >= 15 && q <= 100) document.getElementById('sp-qual').value = String(q);
                window.__cvSelectedPhotoPresetName = s.raw.name;
                spPresetsOpen = false;
                renderSavedImagePresets();
                syncPhotoSummary(true);
                toast('Applied preset: ' + s.raw.name);
              });
            });
          };
          const spTgl = document.getElementById('btn-sp-toggle-presets');
          if (spTgl) spTgl.addEventListener('click', () => {
            spPresetsOpen = !spPresetsOpen;
            renderSavedImagePresets();
          });

          document.getElementById('btn-sp-save-preset').addEventListener('click', () => {
            if (!photoTouched || !singlePhotoCfg.format) return;
            if (!hasBridge || typeof window.AndroidBridge.savePreset !== 'function') return;
            const nm = 'Photo ' + singlePhotoCfg.format.toUpperCase() + ' Q' + singlePhotoCfg.quality;
            const specs = '.' + singlePhotoCfg.format + ' · Q' + singlePhotoCfg.quality + ' · ' + singlePhotoCfg.scale + ' · ' + singlePhotoCfg.meta;
            window.AndroidBridge.savePreset(JSON.stringify({
              name: nm,
              category: 'Image',
              codec: singlePhotoCfg.format,
              container: singlePhotoCfg.format,
              crfOrBitrate: String(singlePhotoCfg.quality),
              extraFlags: JSON.stringify({ desc: 'Saved photo preset', specs, cfg: { fmt: singlePhotoCfg.format, qual: singlePhotoCfg.quality, scale: singlePhotoCfg.scale, orient: singlePhotoCfg.orient, meta: singlePhotoCfg.meta, crop: singlePhotoCfg.crop, filter: singlePhotoCfg.filter, brightness: singlePhotoCfg.brightness } })
            }));
            renderSavedImagePresets();
            toast('Saved "' + nm + '" ✓');
          });

          ['sp-fmt', 'sp-scale', 'sp-orient', 'sp-meta', 'sp-crop', 'sp-filter', 'sp-bright', 'sp-qual'].forEach(id => {
            const el = document.getElementById(id);
            if (el) el.addEventListener('input', () => syncPhotoSummary(true));
            if (el) el.addEventListener('change', () => syncPhotoSummary(true));
          });
          try {
            if (hasBridge && typeof window.AndroidBridge.getSettings === 'function') {
              const ds = JSON.parse(window.AndroidBridge.getSettings() || '{}');
              const pol = ds.defaultMetadataPolicy === 'forensic' ? 'deep' : (ds.defaultMetadataPolicy || 'wipe');
              const sm = document.getElementById('sp-meta');
              if (sm && Array.from(sm.options).some(o => o.value === pol)) sm.value = pol;
            }
          } catch (_) {}
          renderSavedImagePresets();
          let appliedPendingPhoto = false;
          if (window.VaultPresets && isPresetFlowMode()) {
            const p = window.VaultPresets.getPendingPreset();
            if (p && p.cat === 'image') {
              const c = p.cfg || {};
              const fmt = (c.fmt || c.format || p.container || 'webp').replace(/^\./, '').toLowerCase();
              const fmtEl = document.getElementById('sp-fmt');
              if (fmtEl && Array.from(fmtEl.options).some(o => o.value === fmt)) fmtEl.value = fmt;
              if (c.scale && document.getElementById('sp-scale')) document.getElementById('sp-scale').value = String(c.scale);
              if (c.orient && document.getElementById('sp-orient')) document.getElementById('sp-orient').value = String(c.orient);
              if (c.meta && document.getElementById('sp-meta')) document.getElementById('sp-meta').value = String(c.meta);
              if (c.crop && document.getElementById('sp-crop')) document.getElementById('sp-crop').value = String(c.crop);
              if (c.filter && document.getElementById('sp-filter')) document.getElementById('sp-filter').value = String(c.filter);
              if (typeof c.brightness !== 'undefined' && document.getElementById('sp-bright')) document.getElementById('sp-bright').value = String(c.brightness);
              const q = parseInt(c.qual || c.quality || p.crfOrBitrate, 10);
              if (q >= 15 && q <= 100 && document.getElementById('sp-qual')) document.getElementById('sp-qual').value = String(q);
              appliedPendingPhoto = true;
              const fmtCard = document.querySelector('section.s-format');
              if (fmtCard) fmtCard.classList.add('hidden');
              const spPresetWrap = document.getElementById('sp-saved-presets');
              if (spPresetWrap && spPresetWrap.parentElement) spPresetWrap.parentElement.style.display = 'none';
              if (perfSec) perfSec.querySelectorAll('.field').forEach(el => { if (el.querySelector('#sp-fmt')) el.style.display = 'none'; });
              const perfTitle = perfSec ? perfSec.querySelector('.sec-title') : null;
              if (perfTitle) perfTitle.textContent = '2. Device Performance · ' + p.name;
              syncPhotoSummary(true);
              toast('✓ Pre-applied preset: ' + p.name);
            }
          }
          if (!appliedPendingPhoto && window.__cvDirectGradeId) {
            const readCvgPref = (k, def) => {
              try {
                if (hasBridge && typeof window.AndroidBridge.getAppState === 'function') {
                  const v = window.AndroidBridge.getAppState(k);
                  if (v !== null && v !== undefined && v !== '') return String(v);
                }
              } catch (_) {}
              try {
                const lv = localStorage.getItem(k);
                if (lv !== null && lv !== undefined && lv !== '') return String(lv);
              } catch (_) {}
              return def;
            };
            const handoffMode = readCvgPref('cv_grade_handoff_mode', 'match_source');
            const customPhoName = readCvgPref('cv_grade_photo_preset', '');
            const spSubEl = document.getElementById('sp-direct-grade-sub');
            const fmtEl = document.getElementById('sp-fmt');
            const scaleEl = document.getElementById('sp-scale');
            const cropEl = document.getElementById('sp-crop');
            const orientEl = document.getElementById('sp-orient');
            const metaEl = document.getElementById('sp-meta');
            const filterEl = document.getElementById('sp-filter');
            const brightEl = document.getElementById('sp-bright');
            const qualEl = document.getElementById('sp-qual');

            if (handoffMode === 'ask_every_time') {
              if (spSubEl) spSubEl.textContent = 'Color grade attached — choose your output format or preset below.';
              window.__cvDirectGradeBannerSub = 'Already attached from Color Lab — choose your output format or preset below.';
              syncPhotoSummary(false);
            } else {
              let appliedCustomPhoto = false;
              if (handoffMode === 'custom_preset' && customPhoName) {
                let candidates = [];
                if (window.VaultPresets && typeof window.VaultPresets.listActive === 'function') {
                  try {
                    (window.VaultPresets.listActive('image') || []).forEach(p => {
                      candidates.push({ name: p.name, cfg: p.cfg || {}, container: p.container, crfOrBitrate: p.crfOrBitrate });
                    });
                  } catch (_) {}
                }
                BUILTIN_IMG_PRESETS.forEach(bp => {
                  if (bp && bp.raw && !candidates.some(c => c.name === bp.raw.name)) {
                    candidates.push({ name: bp.raw.name, cfg: (bp.parsed && bp.parsed.cfg) || {}, container: bp.raw.container, crfOrBitrate: bp.raw.crfOrBitrate });
                  }
                });
                const hit = candidates.find(c => c.name === customPhoName) || candidates.find(c => c.name && c.name.toLowerCase() === customPhoName.toLowerCase());
                if (hit) {
                  const c = hit.cfg || {};
                  const pFmt = String(c.fmt || c.format || hit.container || 'webp').replace(/^\./, '').toLowerCase();
                  if (fmtEl && Array.from(fmtEl.options).some(o => o.value === pFmt)) fmtEl.value = pFmt;
                  if (scaleEl && c.scale) scaleEl.value = String(c.scale);
                  if (orientEl && c.orient) orientEl.value = String(c.orient);
                  if (metaEl && c.meta) metaEl.value = String(c.meta);
                  if (cropEl && c.crop) cropEl.value = String(c.crop);
                  if (filterEl && c.filter) filterEl.value = String(c.filter);
                  if (brightEl && typeof c.brightness !== 'undefined') brightEl.value = String(c.brightness);
                  const pq = parseInt(c.qual || c.quality || hit.crfOrBitrate, 10);
                  if (qualEl && pq >= 15 && pq <= 100) qualEl.value = String(pq);
                  photoTouched = true;
                  appliedCustomPhoto = true;
                  if (spSubEl) spSubEl.textContent = 'Preset "' + hit.name + '" pre-selected as default — editable below.';
                  window.__cvDirectGradeBannerSub = 'Preset "' + hit.name + '" is pre-selected as default — tap Move to Convert or change any setting below.';
                  syncPhotoSummary(false);
                }
              }
              if (!appliedCustomPhoto) {
                const srcName = (firstFile && (firstFile.name || firstFile.path)) || '';
                const rawExt = (srcName.split('.').pop() || '').toLowerCase();
                const extMap = { jpeg: 'jpg', jpg: 'jpg', png: 'png', webp: 'webp', heic: 'heic', heif: 'heic', avif: 'avif' };
                const matchedFmt = extMap[rawExt] || 'jpg';
                if (fmtEl && Array.from(fmtEl.options).some(o => o.value === matchedFmt)) fmtEl.value = matchedFmt;
                if (scaleEl) scaleEl.value = 'original';
                if (cropEl) cropEl.value = 'original';
                if (orientEl) orientEl.value = 'auto';
                if (qualEl) qualEl.value = matchedFmt === 'png' ? '100' : '98';
                photoTouched = true;
                const fallbackMsg = handoffMode === 'custom_preset'
                  ? 'No Photo preset chosen — Match Source (original format & scale) pre-selected as fallback.'
                  : 'Match Source (original format & scale) pre-selected — editable below.';
                if (spSubEl) spSubEl.textContent = fallbackMsg;
                window.__cvDirectGradeBannerSub = fallbackMsg;
                syncPhotoSummary(false);
              }
            }
          } else if (!appliedPendingPhoto) {
            syncPhotoSummary(false);
          }
        }
      } else if (fileCat === 'a') {
        // AUDIO MODE: start in neutral dark untouched state until user chooses a format or preset
        if (presetBox) presetBox.style.display = 'none';
        if (perfSec) {
          perfSec.classList.add('is-untouched');
          perfSec.querySelectorAll('.field, #core-cmd-pill, #core-warn-note').forEach(el => { el.style.display = 'none'; });
        }
        const badgeEl = document.querySelector('.single-badge');
        if (badgeEl) badgeEl.textContent = 'AUDIO';
        singleAudioCfg = { fmt: '', br: '192k', ar: 'keep', ch: 'keep', filter: 'none', gain: '0dB', speed: '1.0', fade: 'none', trimStart: '00:00:00', trimEnd: 'End', meta: 'wipe' };

        if (presetBox && !document.getElementById('native-audio-single-card')) {
          const card = document.createElement('div');
          card.id = 'native-audio-single-card';
          card.style.cssText = 'padding:12px; border-radius:12px; border:1px solid var(--border); background:var(--card-elev); display:flex; flex-direction:column; gap:10px; transition:border-color 0.2s ease, background 0.2s ease;';
          card.innerHTML =
            '<div style="display:flex; justify-content:space-between; align-items:center;">' +
              '<span id="sa-card-title" style="font-size:12px; font-weight:800; color:var(--muted);">Audio Format &amp; Codec Selection</span>' +
              '<span id="sa-card-badge" style="font-size:10px; font-family:var(--mono); color:var(--subtle);">NOT SELECTED</span>' +
            '</div>' +
            '<button type="button" id="btn-sa-toggle-presets" style="width:100%; display:flex; justify-content:space-between; align-items:center; padding:8px 10px; border-radius:8px; border:1px solid var(--border); background:var(--surface); color:var(--muted); font-size:12px; font-weight:700; cursor:pointer;"><span id="lbl-sa-presets-cnt">Presets</span><span id="lbl-sa-presets-arrow">▾</span></button>' +
            '<div id="sa-saved-presets-wrap" style="display:none; flex-wrap:wrap; gap:6px;"></div>' +
            '<div><label style="font-size:11px; color:var(--muted); display:block; margin-bottom:4px;">Audio Format</label>' +
              '<select id="sa-fmt" style="width:100%; padding:8px; border-radius:8px; background:var(--card); color:var(--text); border:1px solid var(--border); font-size:12px;">' +
                '<option value="" selected>— Select Audio Format —</option>' +
                '<option value="m4a">.m4a (AAC Universal)</option>' +
                '<option value="opus">.opus (High Efficiency)</option>' +
                '<option value="mp3">.mp3 (Classic)</option>' +
                '<option value="flac">.flac (Lossless)</option>' +
                '<option value="wav">.wav (Uncompressed)</option>' +
              '</select></div>' +
            '<div id="sa-controls-wrap" style="display:flex; flex-direction:column; gap:10px;">' +
              '<div style="display:grid; grid-template-columns:1fr 1fr; gap:8px;">' +
                '<div><label style="font-size:11px; color:var(--muted); display:block; margin-bottom:4px;">Bitrate</label>' +
                  '<select id="sa-br" style="width:100%; padding:8px; border-radius:8px; background:var(--card); color:var(--text); border:1px solid var(--border); font-size:12px;">' +
                    '<option value="96k">96 kbps (Compact)</option>' +
                    '<option value="128k">128 kbps</option>' +
                    '<option value="192k" selected>192 kbps (High)</option>' +
                    '<option value="256k">256 kbps</option>' +
                    '<option value="320k">320 kbps (Max)</option>' +
                  '</select></div>' +
                '<div><label style="font-size:11px; color:var(--muted); display:block; margin-bottom:4px;">Sample Rate</label>' +
                  '<select id="sa-ar" style="width:100%; padding:8px; border-radius:8px; background:var(--card); color:var(--text); border:1px solid var(--border); font-size:12px;">' +
                    '<option value="keep" selected>Keep Source</option>' +
                    '<option value="48000">48,000 Hz</option>' +
                    '<option value="44100">44,100 Hz (CD)</option>' +
                  '</select></div>' +
                '<div><label style="font-size:11px; color:var(--muted); display:block; margin-bottom:4px;">Channels</label>' +
                  '<select id="sa-ch" style="width:100%; padding:8px; border-radius:8px; background:var(--card); color:var(--text); border:1px solid var(--border); font-size:12px;">' +
                    '<option value="keep" selected>Keep Source</option>' +
                    '<option value="2">Stereo (2.0)</option>' +
                    '<option value="1">Mono (1.0)</option>' +
                  '</select></div>' +
                '<div><label style="font-size:11px; color:var(--muted); display:block; margin-bottom:4px;">Audio Filter</label>' +
                  '<select id="sa-filter" style="width:100%; padding:8px; border-radius:8px; background:var(--card); color:var(--text); border:1px solid var(--border); font-size:12px;">' +
                    '<option value="none" selected>None</option>' +
                    '<option value="loudnorm">Loudnorm (-14 LUFS)</option>' +
                    '<option value="bass">Bass Boost (+5dB)</option>' +
                    '<option value="trim_silence">Trim Silence</option>' +
                  '</select></div>' +
                '<div><label style="font-size:11px; color:var(--muted); display:block; margin-bottom:4px;">Volume Gain</label>' +
                  '<select id="sa-gain" style="width:100%; padding:8px; border-radius:8px; background:var(--card); color:var(--text); border:1px solid var(--border); font-size:12px;">' +
                    '<option value="-12dB">-12 dB (Quiet)</option>' +
                    '<option value="-6dB">-6 dB</option>' +
                    '<option value="-3dB">-3 dB</option>' +
                    '<option value="0dB" selected>0 dB (Original)</option>' +
                    '<option value="+3dB">+3 dB</option>' +
                    '<option value="+6dB">+6 dB (Louder)</option>' +
                    '<option value="+9dB">+9 dB</option>' +
                    '<option value="+12dB">+12 dB (Max Boost)</option>' +
                  '</select></div>' +
                '<div><label style="font-size:11px; color:var(--muted); display:block; margin-bottom:4px;">Playback Speed</label>' +
                  '<select id="sa-speed" style="width:100%; padding:8px; border-radius:8px; background:var(--card); color:var(--text); border:1px solid var(--border); font-size:12px;">' +
                    '<option value="0.5">0.5x (Half Speed)</option>' +
                    '<option value="0.75">0.75x</option>' +
                    '<option value="1.0" selected>1.0x (Normal)</option>' +
                    '<option value="1.25">1.25x</option>' +
                    '<option value="1.5">1.5x</option>' +
                    '<option value="2.0">2.0x (Double)</option>' +
                  '</select></div>' +
                '<div><label style="font-size:11px; color:var(--muted); display:block; margin-bottom:4px;">Fade In / Out</label>' +
                  '<select id="sa-fade" style="width:100%; padding:8px; border-radius:8px; background:var(--card); color:var(--text); border:1px solid var(--border); font-size:12px;">' +
                    '<option value="none" selected>None</option>' +
                    '<option value="in2">Fade In (2s)</option>' +
                    '<option value="out2">Fade Out (2s)</option>' +
                    '<option value="both2">Fade In &amp; Out (2s)</option>' +
                  '</select></div>' +
                '<div><label style="font-size:11px; color:var(--muted); display:block; margin-bottom:4px;">Trim Start (HH:MM:SS)</label>' +
                  '<input type="text" id="sa-trim-start" value="00:00:00" placeholder="00:00:00" style="width:100%; padding:8px; border-radius:8px; background:var(--card); color:var(--text); border:1px solid var(--border); font-size:12px; font-family:var(--mono);"></div>' +
                '<div><label style="font-size:11px; color:var(--muted); display:block; margin-bottom:4px;">Trim End (HH:MM:SS / End)</label>' +
                  '<input type="text" id="sa-trim-end" value="End" placeholder="End" style="width:100%; padding:8px; border-radius:8px; background:var(--card); color:var(--text); border:1px solid var(--border); font-size:12px; font-family:var(--mono);"></div>' +
                '<div id="sa-trim-err" style="grid-column:1/-1; display:none; font-size:11px; font-weight:700; color:var(--crimson);"></div>' +
              '</div>' +
              '<div style="padding:10px 11px; border-radius:10px; border:1px dashed rgba(16,185,129,0.55); background:rgba(16,185,129,0.08); display:flex; flex-direction:column; gap:6px;">' +
                '<div style="display:flex; justify-content:space-between; align-items:center; font-family:var(--mono); font-size:10px; font-weight:800; color:var(--emerald); text-transform:uppercase; letter-spacing:0.05em;"><span>Metadata Remover &amp; ID3 Privacy</span><span style="padding:2px 6px; border-radius:4px; background:rgba(16,185,129,0.16); border:1px solid rgba(16,185,129,0.35);">PRIVACY SHIELD</span></div>' +
                '<select id="sa-meta" style="width:100%; padding:8px; border-radius:8px; background:var(--card); color:var(--text); border:1px solid var(--border); font-size:12px;">' +
                  '<option value="wipe" selected>Wipe All Tags (-map_metadata -1)</option>' +
                  '<option value="deep">Forensic Scrub (+bitexact &amp; Encoder)</option>' +
                  '<option value="keep">Keep All Tags</option>' +
                '</select>' +
              '</div>' +
              '<div style="display:flex; justify-content:flex-end;">' +
                '<button type="button" id="btn-sa-save-preset" disabled style="padding:6px 12px; border-radius:8px; border:1px solid var(--border); background:var(--card); color:var(--text); font-size:11.5px; font-weight:700; cursor:pointer;">+ Save Audio Preset</button>' +
              '</div>' +
            '</div>';
          presetBox.parentNode.insertBefore(card, presetBox.nextSibling);

          const updateAudioPerf = () => {
            if (!audioTouched || !singleAudioCfg.fmt) {
              resetUntouchedMainUI();
              return;
            }
            const audioWasUntouched = !!(perfSec && perfSec.classList.contains('is-untouched'));
            if (perfSec) perfSec.classList.remove('is-untouched');
            if (audioWasUntouched && typeof window.revealPerfSectionAndScroll === 'function') window.revealPerfSectionAndScroll();
            let pInfo = {};
            try { pInfo = JSON.parse(safeGet('cv_last_probe', '{}') || '{}'); } catch (_) {}
            const bytes = pInfo.sizeBytes || (firstFile && firstFile.sizeBytes) || 0;
            const srcMB = bytes > 0 ? (bytes / (1024 * 1024)) : 0;
            const durSec = pInfo.durationSec || (srcMB > 0 ? (srcMB * 8000) / 192 : 0);
            const fmt = singleAudioCfg.fmt;
            const audEst = (window.VaultEstimator && typeof window.VaultEstimator.estimateAudio === 'function')
              ? window.VaultEstimator.estimateAudio(
                  { name: (firstFile && firstFile.name) || 'audio.mp3', sizeMB: srcMB, durSec: durSec, sampleRate: Number(pInfo.sampleRate || 0) },
                  singleAudioCfg,
                  { cores: (typeof state !== 'undefined' && state.cores) || 'auto', threads: (typeof state !== 'undefined' && state.threads) || 8 }
                )
              : null;
            const brKbps = fmt === 'flac' ? 850 : (fmt === 'wav' ? 1411 : (parseInt(singleAudioCfg.br, 10) || 192));
            const estMB = audEst ? audEst.outMB : (durSec > 0 ? Math.max(0.05, (brKbps * durSec) / 8000) : srcMB);
            const estSec = audEst ? audEst.sec : (durSec > 0 ? Math.max(0.25, durSec / 120) : 0.5);
            const delta = srcMB > 0 ? Math.round(((estMB - srcMB) / srcMB) * 100) : 0;
            const sign = delta <= 0 ? delta + '%' : '+' + delta + '%';
            const tEl = document.getElementById('perf-time');
            const fEl = document.getElementById('perf-fps');
            const sEl = document.getElementById('perf-size');
            const rEl = document.getElementById('perf-res');
            if (tEl) tEl.textContent = estSec < 1 ? '<1s' : ('~' + estSec.toFixed(1) + 's');
            if (fEl) fEl.textContent = audEst ? (audEst.fpsLbl + (durSec > 0 ? (' · ' + Math.round(durSec) + 's') : '')) : ('~120x RT · ' + (durSec > 0 ? Math.round(durSec) + 's audio' : 'Audio'));
            if (sEl) sEl.textContent = srcMB > 0 ? (srcMB.toFixed(2) + ' → ' + estMB.toFixed(2) + ' MB (' + sign + ')') : 'Probing size...';
            if (rEl) rEl.textContent = '~' + (audEst ? audEst.ramMB : 65) + ' MB RAM · <0.1% Batt';
          };

          const syncAudioSummary = (fromUserInteraction) => {
            const fmtEl = document.getElementById('sa-fmt');
            if (fromUserInteraction) {
              if (!fmtEl.value) fmtEl.value = 'm4a';
              audioTouched = !!fmtEl.value;
            }
            const ctrlWrap = document.getElementById('sa-controls-wrap');
            const titleEl = document.getElementById('sa-card-title');
            const badgeCard = document.getElementById('sa-card-badge');
            const tglBtn = document.getElementById('btn-sa-toggle-presets');
            const saveBtn = document.getElementById('btn-sa-save-preset');

            if (!audioTouched || !fmtEl.value) {
              card.style.borderColor = 'var(--border)';
              card.style.background = 'var(--card-elev)';
              if (titleEl) titleEl.style.color = 'var(--muted)';
              if (badgeCard) { badgeCard.textContent = 'NOT SELECTED'; badgeCard.style.color = 'var(--subtle)'; }
              if (tglBtn) tglBtn.style.color = 'var(--muted)';
              if (ctrlWrap) ctrlWrap.classList.remove('is-untouched');
              if (saveBtn) saveBtn.disabled = true;
              resetUntouchedMainUI();
              return;
            }

            singleAudioCfg.fmt = fmtEl.value;
            singleAudioCfg.br = document.getElementById('sa-br').value;
            singleAudioCfg.ar = document.getElementById('sa-ar').value;
            singleAudioCfg.ch = document.getElementById('sa-ch').value;
            singleAudioCfg.filter = document.getElementById('sa-filter').value;
            singleAudioCfg.gain = document.getElementById('sa-gain').value;
            singleAudioCfg.speed = document.getElementById('sa-speed').value;
            singleAudioCfg.fade = document.getElementById('sa-fade').value;
            singleAudioCfg.trimStart = (document.getElementById('sa-trim-start').value || '00:00:00').trim();
            singleAudioCfg.trimEnd = (document.getElementById('sa-trim-end').value || 'End').trim();
            singleAudioCfg.meta = document.getElementById('sa-meta').value;

            card.style.borderColor = 'rgba(252,215,0,0.45)';
            card.style.background = 'rgba(252,215,0,0.06)';
            if (titleEl) titleEl.style.color = 'var(--gold-text)';
            if (badgeCard) { badgeCard.textContent = 'AUDIO MODE'; badgeCard.style.color = 'var(--muted)'; }
            if (tglBtn) tglBtn.style.color = 'var(--text)';
            if (ctrlWrap) ctrlWrap.classList.remove('is-untouched');
            if (saveBtn) saveBtn.disabled = false;

            const trimCheck = window.validateVaultTrimRange(singleAudioCfg.trimStart, singleAudioCfg.trimEnd);
            const errEl = document.getElementById('sa-trim-err');
            const endInp = document.getElementById('sa-trim-end');
            if (errEl) {
              errEl.style.display = trimCheck.ok ? 'none' : 'block';
              errEl.textContent = trimCheck.ok ? '' : ('⚠ ' + trimCheck.msg);
            }
            if (endInp) endInp.style.borderColor = trimCheck.ok ? 'var(--border)' : 'var(--crimson)';
            const isLossless = singleAudioCfg.fmt === 'flac' || singleAudioCfg.fmt === 'wav';
            document.getElementById('sa-br').disabled = isLossless;
            const stPill = document.getElementById('fmt-status-pill');
            const footT = document.getElementById('foot-title');
            const footS = document.getElementById('foot-sub');
            if (stPill) stPill.textContent = '.' + singleAudioCfg.fmt.toUpperCase();
            if (footT) footT.textContent = trimCheck.ok ? 'Audio Format Ready' : 'Fix Trim Range';
            if (footS) footS.textContent = '.' + singleAudioCfg.fmt.toUpperCase() + (isLossless ? ' · Lossless' : (' · ' + singleAudioCfg.br)) + (singleAudioCfg.gain !== '0dB' ? (' · ' + singleAudioCfg.gain) : '');
            const mvBtn = document.getElementById('btn-move-convert');
            if (mvBtn) mvBtn.disabled = !trimCheck.ok;
            updateAudioPerf();
          };
          window.refreshSinglePhotoAudioPerf = updateAudioPerf;

          let saPresetsOpen = false;
          const BUILTIN_AUD_PRESETS = [
            { raw: { name: 'Opus 192k Transparent', container: 'opus', crfOrBitrate: '192k' }, parsed: { cfg: { fmt: 'opus', br: '192k', ar: '48000', ch: '2', filter: 'none', gain: '0dB', speed: '1.0', fade: 'none', trimStart: '00:00:00', trimEnd: 'End', meta: 'wipe' } } },
            { raw: { name: 'Loudnorm AAC (-14 LUFS)', container: 'm4a', crfOrBitrate: '192k' }, parsed: { cfg: { fmt: 'm4a', br: '192k', ar: '48000', ch: '2', filter: 'loudnorm', gain: '0dB', speed: '1.0', fade: 'none', trimStart: '00:00:00', trimEnd: 'End', meta: 'wipe' } } }
          ];
          const renderSavedAudioPresets = () => {
            const wrap = document.getElementById('sa-saved-presets-wrap');
            const cntEl = document.getElementById('lbl-sa-presets-cnt');
            const arrEl = document.getElementById('lbl-sa-presets-arrow');
            if (!wrap) return;
            const merged = (window.VaultPresets && window.VaultPresets.hasBridge())
              ? window.VaultPresets.listActive('audio')
              : getRoomPresetsForCat('audio');
            if (cntEl) {
              const selNm = window.__cvSelectedAudioPresetName || '';
              cntEl.textContent = selNm
                ? ('✓ ' + selNm + ' · Selected')
                : (merged.length > 0 ? 'Select preset from saved presets' : 'No saved presets yet');
              cntEl.style.color = selNm ? 'var(--emerald)' : '';
            }
            if (arrEl) arrEl.textContent = saPresetsOpen ? '▴' : '▾';
            wrap.style.display = saPresetsOpen ? 'flex' : 'none';
            wrap.innerHTML = merged.map((s, i) =>
              '<button type="button" data-sa-saved="' + i + '" style="padding:6px 11px; border-radius:8px; border:1px solid var(--border); background:var(--card); color:var(--text); font-size:11.5px; font-weight:700; cursor:pointer;">' + s.raw.name.replace(/</g, '&lt;') + '</button>'
            ).join('');
            wrap.querySelectorAll('[data-sa-saved]').forEach(btn => {
              btn.addEventListener('click', () => {
                const s = merged[parseInt(btn.getAttribute('data-sa-saved'), 10)];
                if (!s) return;
                const c = s.parsed.cfg || {};
                const fmt = (c.fmt || s.raw.container || 'm4a').replace(/^\./, '').toLowerCase();
                if (Array.from(document.getElementById('sa-fmt').options).some(o => o.value === fmt)) document.getElementById('sa-fmt').value = fmt;
                const br = c.br || s.raw.crfOrBitrate || '192k';
                if (Array.from(document.getElementById('sa-br').options).some(o => o.value === br)) document.getElementById('sa-br').value = br;
                if (c.ar && Array.from(document.getElementById('sa-ar').options).some(o => o.value === String(c.ar))) document.getElementById('sa-ar').value = String(c.ar);
                if (c.ch && Array.from(document.getElementById('sa-ch').options).some(o => o.value === String(c.ch))) document.getElementById('sa-ch').value = String(c.ch);
                if (c.filter && Array.from(document.getElementById('sa-filter').options).some(o => o.value === String(c.filter))) document.getElementById('sa-filter').value = String(c.filter);
                if (c.gain && Array.from(document.getElementById('sa-gain').options).some(o => o.value === String(c.gain))) document.getElementById('sa-gain').value = String(c.gain);
                if (c.speed && Array.from(document.getElementById('sa-speed').options).some(o => o.value === String(c.speed))) document.getElementById('sa-speed').value = String(c.speed);
                if (c.fade && Array.from(document.getElementById('sa-fade').options).some(o => o.value === String(c.fade))) document.getElementById('sa-fade').value = String(c.fade);
                if (c.trimStart) document.getElementById('sa-trim-start').value = String(c.trimStart);
                if (c.trimEnd) document.getElementById('sa-trim-end').value = String(c.trimEnd);
                if (c.meta && Array.from(document.getElementById('sa-meta').options).some(o => o.value === String(c.meta))) document.getElementById('sa-meta').value = String(c.meta);
                window.__cvSelectedAudioPresetName = s.raw.name;
                saPresetsOpen = false;
                renderSavedAudioPresets();
                syncAudioSummary(true);
                toast('Applied preset: ' + s.raw.name);
              });
            });
          };
          const saTgl = document.getElementById('btn-sa-toggle-presets');
          if (saTgl) saTgl.addEventListener('click', () => {
            saPresetsOpen = !saPresetsOpen;
            renderSavedAudioPresets();
          });

          document.getElementById('btn-sa-save-preset').addEventListener('click', () => {
            if (!audioTouched || !singleAudioCfg.fmt) return;
            if (!hasBridge || typeof window.AndroidBridge.savePreset !== 'function') return;
            const isLossless = singleAudioCfg.fmt === 'flac' || singleAudioCfg.fmt === 'wav';
            const nm = 'Audio ' + singleAudioCfg.fmt.toUpperCase() + (isLossless ? ' Lossless' : (' ' + singleAudioCfg.br));
            const specs = '.' + singleAudioCfg.fmt + ' · ' + (isLossless ? 'Lossless' : singleAudioCfg.br);
            window.AndroidBridge.savePreset(JSON.stringify({
              name: nm,
              category: 'Audio',
              codec: singleAudioCfg.fmt,
              container: singleAudioCfg.fmt,
              crfOrBitrate: isLossless ? 'lossless' : singleAudioCfg.br,
              extraFlags: JSON.stringify({ desc: 'Saved audio preset', specs, cfg: Object.assign({}, singleAudioCfg) })
            }));
            renderSavedAudioPresets();
            toast('Saved "' + nm + '" ✓');
          });

          ['sa-fmt', 'sa-br', 'sa-ar', 'sa-ch', 'sa-filter', 'sa-gain', 'sa-speed', 'sa-fade', 'sa-trim-start', 'sa-trim-end', 'sa-meta'].forEach(id => {
            const el = document.getElementById(id);
            if (el) { el.addEventListener('change', () => syncAudioSummary(true)); el.addEventListener('input', () => syncAudioSummary(true)); }
          });
          try {
            if (hasBridge && typeof window.AndroidBridge.getSettings === 'function') {
              const ds = JSON.parse(window.AndroidBridge.getSettings() || '{}');
              const pol = ds.defaultMetadataPolicy === 'forensic' ? 'deep' : (ds.defaultMetadataPolicy === 'keep' ? 'keep' : 'wipe');
              const sm = document.getElementById('sa-meta');
              if (sm && Array.from(sm.options).some(o => o.value === pol)) sm.value = pol;
            }
          } catch (_) {}
          renderSavedAudioPresets();
          let appliedPendingAudio = false;
          if (window.VaultPresets && isPresetFlowMode()) {
            const p = window.VaultPresets.getPendingPreset();
            if (p && p.cat === 'audio') {
              const c = p.cfg || {};
              const fmt = (c.fmt || p.container || 'opus').replace(/^\./, '').toLowerCase();
              const fmtEl = document.getElementById('sa-fmt');
              if (fmtEl && Array.from(fmtEl.options).some(o => o.value === fmt)) fmtEl.value = fmt;
              const br = c.br || p.crfOrBitrate || '192k';
              const brEl = document.getElementById('sa-br');
              if (brEl && Array.from(brEl.options).some(o => o.value === br)) brEl.value = br;
              if (c.ar && document.getElementById('sa-ar') && Array.from(document.getElementById('sa-ar').options).some(o => o.value === String(c.ar))) document.getElementById('sa-ar').value = String(c.ar);
              if (c.ch && document.getElementById('sa-ch') && Array.from(document.getElementById('sa-ch').options).some(o => o.value === String(c.ch))) document.getElementById('sa-ch').value = String(c.ch);
              if (c.meta && document.getElementById('sa-meta') && Array.from(document.getElementById('sa-meta').options).some(o => o.value === String(c.meta))) document.getElementById('sa-meta').value = String(c.meta);
              appliedPendingAudio = true;
              const fmtCard = document.querySelector('section.s-format');
              if (fmtCard) fmtCard.classList.add('hidden');
              const saPresetWrap = document.getElementById('sa-saved-presets');
              if (saPresetWrap && saPresetWrap.parentElement) saPresetWrap.parentElement.style.display = 'none';
              if (perfSec) perfSec.querySelectorAll('.field').forEach(el => { if (el.querySelector('#sa-fmt')) el.style.display = 'none'; });
              const perfTitle = perfSec ? perfSec.querySelector('.sec-title') : null;
              if (perfTitle) perfTitle.textContent = '2. Device Performance · ' + p.name;
              syncAudioSummary(true);
              toast('✓ Pre-applied preset: ' + p.name);
            }
          }
          if (!appliedPendingAudio) syncAudioSummary(false);
        }
      }

      if (firstFile) {
        if (typeof window.updateSingleFileFromProbe === 'function') {
          window.updateSingleFileFromProbe(firstFile, null);
        }
        setTimeout(() => {
          probeAndHydrateSingleFile(firstFile);
        }, 15);
      }

      if (safeGet('cv_restore_from_output', '') === '1') {
        safeSet('cv_restore_from_output', '');
        try {
          const prev = JSON.parse(safeGet('cv_pending_convert_cfg', '{}') || '{}');
          if (prev && prev.mode === 'single_video' && prev.video && typeof window.restoreSingleVideoConfig === 'function') {
            setTimeout(() => { try { window.restoreSingleVideoConfig(prev.video); } catch (_) {} }, 60);
          } else if (prev && prev.mode === 'single_photo' && prev.photo && singlePhotoCfg) {
            Object.assign(singlePhotoCfg, prev.photo);
            setTimeout(() => {
              const setVal = (id, v) => { const el = document.getElementById(id); if (el && v !== undefined && v !== null) el.value = String(v); };
              setVal('sp-fmt', singlePhotoCfg.format);
              setVal('sp-scale', singlePhotoCfg.scale);
              setVal('sp-orient', singlePhotoCfg.orient);
              setVal('sp-meta', singlePhotoCfg.meta);
              setVal('sp-crop', singlePhotoCfg.crop);
              setVal('sp-filter', singlePhotoCfg.filter);
              setVal('sp-bright', singlePhotoCfg.brightness);
              setVal('sp-qual', singlePhotoCfg.quality);
              const fmtEl = document.getElementById('sp-fmt');
              if (fmtEl) fmtEl.dispatchEvent(new Event('change'));
            }, 60);
          } else if (prev && prev.mode === 'single_audio' && prev.audio && singleAudioCfg) {
            Object.assign(singleAudioCfg, prev.audio);
            setTimeout(() => {
              const setVal = (id, v) => { const el = document.getElementById(id); if (el && v !== undefined && v !== null) el.value = String(v); };
              setVal('sa-fmt', singleAudioCfg.format);
              setVal('sa-br', singleAudioCfg.bitrate);
              setVal('sa-sr', singleAudioCfg.sampleRate);
              setVal('sa-ch', singleAudioCfg.channels);
              setVal('sa-norm', singleAudioCfg.norm);
              setVal('sa-fade', singleAudioCfg.fade);
              setVal('sa-speed', singleAudioCfg.speed);
              setVal('sa-pitch', singleAudioCfg.pitch);
              setVal('sa-meta', singleAudioCfg.meta);
              setVal('sa-trim-start', singleAudioCfg.trimStart);
              setVal('sa-trim-end', singleAudioCfg.trimEnd);
              const fmtEl = document.getElementById('sa-fmt');
              if (fmtEl) fmtEl.dispatchEvent(new Event('change'));
            }, 60);
          }
        } catch (_) {}
      }

      const bMove = document.getElementById('btn-move-convert');
      if (bMove) bMove.addEventListener('click', (e) => {
        e.preventDefault(); e.stopImmediatePropagation();
        const uiPsEl = document.getElementById('main-ps-name') || document.getElementById('fmt-status-pill');
        const uiPsTxt = uiPsEl ? String(uiPsEl.textContent || '').trim() : '';
        if (singlePhotoCfg) {
          if (!singlePhotoCfg.presetName && uiPsTxt) singlePhotoCfg.presetName = uiPsTxt;
          if (window.__cvDirectGradeId) singlePhotoCfg.lut = window.__cvDirectGradeId;
          safeSet('cv_pending_convert_cfg', JSON.stringify({ mode: 'single_photo', photo: singlePhotoCfg }));
        } else if (singleAudioCfg) {
          if (!singleAudioCfg.presetName && uiPsTxt) singleAudioCfg.presetName = uiPsTxt;
          safeSet('cv_pending_convert_cfg', JSON.stringify({ mode: 'single_audio', audio: singleAudioCfg }));
        } else {
          const vCfg = typeof window.getSingleVideoConfig === 'function' ? window.getSingleVideoConfig() : null;
          safeSet('cv_pending_convert_cfg', JSON.stringify({ mode: 'single_video', video: vCfg }));
        }
        navigateTo('conversion_vault_p3b_output_single.html' + getFlowModeQuerySuffix());
      }, true);
    }

    if (page === 'conversion_vault_p3_batch.html') {
      const reconvNotice = safeGet('cv_reconvert_notice', '');
      if (reconvNotice) { safeSet('cv_reconvert_notice', ''); setTimeout(() => toast(reconvNotice), 350); }
      if (typeof window.setBatchFilesFromNative === 'function') window.setBatchFilesFromNative(getActiveFiles());
      if (safeGet('cv_restore_from_output', '') === '1') {
        safeSet('cv_restore_from_output', '');
        try {
          const prev = JSON.parse(safeGet('cv_pending_convert_cfg', '{}') || '{}');
          if (prev && prev.mode === 'batch' && prev.batch && typeof window.restoreVaultBatchConfigs === 'function') {
            setTimeout(() => { try { window.restoreVaultBatchConfigs(prev.batch, window.location.search.includes('step=perf')); } catch (_) {} }, 60);
          }
        } catch (_) {}
      }
      const activeWf = isWorkflowFlowMode() ? getPendingWorkflow() : null;
      if (activeWf && typeof window.applyVaultWorkflowMode === 'function') {
        window.applyVaultWorkflowMode(activeWf);
        const isReviewFoundMode = new URLSearchParams(window.location.search).get('wf_review') === '1';
        if (!isReviewFoundMode && activeWf.rules && activeWf.rules.runMode === 'auto_run') {
          setTimeout(() => {
            const wfFilesNow = (typeof window.getVaultActiveWorkflowFiles === 'function') ? window.getVaultActiveWorkflowFiles() : [];
            const goNow = document.getElementById('btn-go-convert');
            if (wfFilesNow.length > 0 && goNow && !goNow.disabled) {
              toast('⚡ Auto-starting "' + (activeWf.name || 'Workflow') + '"…');
              goNow.click();
            }
          }, 180);
        }
      }
      const bGo = document.getElementById('btn-go-convert');
      if (bGo) bGo.addEventListener('click', (e) => {
        e.preventDefault(); e.stopImmediatePropagation();
        if (activeWf) {
          if (!hasBridge) { toast('Native engine runs inside Android APK'); return; }
          const wfFiles = (typeof window.getVaultActiveWorkflowFiles === 'function') ? window.getVaultActiveWorkflowFiles() : [];
          if (!wfFiles.length) { toast('No active files to convert (all skipped)'); return; }
          let savedSettings = {};
          try {
            if (typeof window.AndroidBridge.getSettings === 'function') {
              savedSettings = JSON.parse(window.AndroidBridge.getSettings() || '{}');
            }
          } catch (_) {}
          const rules = activeWf.rules || {};
          const wfMetaPolicy = rules.metaPolicy || 'preset';
          const fnRule = rules.filenameRule || 'keep';
          const customSuf = String(rules.customSuffix || '').trim().replace(/[\\/:*?"<>|]/g, '_');
          const safeWfSlug = String(activeWf.name || 'workflow').trim().toLowerCase().replace(/[^a-z0-9]+/g, '_').replace(/^_|_$/g, '').slice(0, 20) || 'wf';
          const nowD = new Date();
          const dateTag = String(nowD.getFullYear()) + String(nowD.getMonth() + 1).padStart(2, '0') + String(nowD.getDate()).padStart(2, '0');

          function buildWfBaseName(origName) {
            const dot = String(origName || 'file').lastIndexOf('.');
            const stem = dot > 0 ? origName.substring(0, dot) : String(origName || 'file');
            if (fnRule === 'suffix_converted') return stem + '_converted';
            if (fnRule === 'append_date') return stem + '_' + dateTag;
            if (fnRule === 'prefix_workflow') return safeWfSlug + '_' + stem;
            if (fnRule === 'suffix_custom' && customSuf) return stem + customSuf;
            return stem;
          }

          const jobSpecs = [];
          wfFiles.forEach(f => {
            const c = f.cat === 'audio' ? 'a' : (f.cat === 'image' ? 'i' : 'v');
            const bucket = c === 'a' ? 'Audios' : (c === 'i' ? 'Images' : 'Videos');
            const mType = c === 'a' ? 'Audio' : (c === 'i' ? 'Image' : 'Video');
            const defaultOutDir = c === 'a'
              ? ((activeWf.audio && activeWf.audio.outputDir) || '')
              : (c === 'i' ? ((activeWf.image && activeWf.image.outputDir) || '') : ((activeWf.video && activeWf.video.outputDir) || ''));
            const passes = [{
              cfg: f.cfg || {},
              presetName: (f.cfg && f.cfg.presetName) || f.presetName || (activeWf && activeWf.name ? ('Workflow: ' + activeWf.name) : ''),
              outputDir: (f.wfPrimaryOverride && f.wfPrimaryOverride.outputDir !== undefined) ? f.wfPrimaryOverride.outputDir : defaultOutDir,
              suffix: (f.wfPrimaryOverride && f.wfPrimaryOverride.suffix) ? f.wfPrimaryOverride.suffix : '',
              pipeline: (f.wfPrimaryOverride && f.wfPrimaryOverride.pipeline && f.wfPrimaryOverride.pipeline !== 'workflow') ? f.wfPrimaryOverride.pipeline : (activeWf.pipeline || 'default')
            }];
            (Array.isArray(f.wfExtraOutputs) ? f.wfExtraOutputs : []).forEach(eo => {
              passes.push({
                cfg: eo.cfg || {},
                presetName: eo.presetName || (activeWf && activeWf.name ? ('Workflow: ' + activeWf.name) : ''),
                outputDir: eo.outputDir || '',
                suffix: eo.suffix || '',
                pipeline: (eo.pipeline && eo.pipeline !== 'workflow') ? eo.pipeline : (activeWf.pipeline || 'default')
              });
            });
            const usedOutKeys = new Set();
            passes.forEach((pass, passIdx) => {
            const passCfg = pass.cfg || {};
            let ext = c === 'a' ? 'm4a' : (c === 'i' ? 'webp' : 'mp4');
            let args = '';
            let outDir = pass.outputDir || '';

            if (c === 'i') {
              const pCfg = passCfg;
              ext = (pCfg.format || pCfg.fmt || 'webp').replace(/^\./, '').toLowerCase();
              const effMeta = wfMetaPolicy !== 'preset' ? wfMetaPolicy : (pCfg.meta || (savedSettings.defaultMetadataPolicy === 'forensic' ? 'deep' : (savedSettings.defaultMetadataPolicy || 'wipe')));
              const photoSpec = {
                format: ext,
                quality: parseInt(pCfg.quality || pCfg.qual || 88, 10) || 88,
                scale: String(pCfg.scale || 'original'),
                orient: String(pCfg.orient || 'auto'),
                meta: String(effMeta),
                colorSpace: String(pCfg.colorSpace || 'srgb_444'),
                crop: String(pCfg.crop || 'original'),
                filter: String(pCfg.filter || 'none'),
                brightness: parseInt(pCfg.brightness || 0, 10) || 0
              };
              if (pCfg.lut && pCfg.lut !== 'none' && hasBridge) {
              const pVf = [];
              const pSc = String(photoSpec.scale || 'original').toLowerCase().replace(/p$/, '');
              if (pSc === '2160' || pSc === '1440' || pSc === '1080' || pSc === '720' || pSc === '480') {
                pVf.push("scale=if(gt(iw\\,ih)\\,-2\\," + pSc + "):if(gt(iw\\,ih)\\," + pSc + "\\,-2):flags=lanczos");
              }
              if (photoSpec.orient === '90cw') pVf.push('transpose=1');
              else if (photoSpec.orient === '90ccw') pVf.push('transpose=2');
              else if (photoSpec.orient === '180') pVf.push('transpose=1,transpose=1');
              else if (photoSpec.orient === 'hflip') pVf.push('hflip');
              else if (photoSpec.orient === 'vflip') pVf.push('vflip');
              buildCvGradeFilters(pCfg.lut).forEach(gf => pVf.push(gf));
              const pVfFlag = pVf.length ? (' -vf "' + pVf.join(',') + '"') : '';
              const pMetaFlag = photoSpec.meta === 'deep' ? ' -map_metadata -1 -fflags +bitexact' : (photoSpec.meta === 'wipe' ? ' -map_metadata -1' : '');
              const pQual = Math.max(10, Math.min(100, photoSpec.quality || 88));
              const pEncFlag = (ext === 'jpg' || ext === 'jpeg')
                ? (' -q:v ' + Math.max(2, Math.min(31, Math.round(2 + (100 - pQual) * 0.25))))
                : (ext === 'webp' ? (' -c:v libwebp -quality ' + pQual)
                : (ext === 'avif' ? (' -c:v libsvtav1 -still-picture 1 -crf ' + Math.max(12, Math.min(50, Math.round(52 - pQual * 0.4))))
                : (ext === 'png' ? ' -compression_level 6' : '')));
              args = '-y -i {INPUT}' + pVfFlag + ' -frames:v 1' + pEncFlag + pMetaFlag + ' {OUTPUT}';
            } else {
              args = 'NATIVE_PHOTO:' + JSON.stringify(photoSpec);
            }
              outDir = pass.outputDir || '';
            } else if (c === 'a') {
              const aCfg = passCfg;
              ext = (aCfg.fmt || 'm4a').replace(/^\./, '').toLowerCase();
              const br = aCfg.br || '192k';
              const arFlag = sanitizeSampleRateForCodec(aCfg.ar, (ext === 'opus' || ext === 'ogg') ? 'libopus' : ext);
              const chRaw = aCfg.ch || aCfg.channels || 'keep';
              const chFlag = chRaw === '1' || chRaw === 'mono' ? ' -ac 1' : (chRaw === '2' || chRaw === 'stereo' ? ' -ac 2' : '');
              const afList = [];
              const filt = aCfg.filter || aCfg.af || 'none';
              if (filt === 'loudnorm') afList.push('loudnorm=I=-14:TP=-1.5:LRA=11');
              else if (filt === 'bass') afList.push('bass=g=5');
              else if (filt === 'trim_silence' || filt === 'silence') afList.push('silenceremove=start_periods=1:start_threshold=-50dB');
              if (aCfg.gain && aCfg.gain !== '0dB') afList.push('volume=' + aCfg.gain);
              if (aCfg.speed && aCfg.speed !== '1.0') buildAtempoChain(aCfg.speed).forEach(t => afList.push(t));
              if (aCfg.fade === 'in2' || aCfg.fade === 'both2') afList.push('afade=t=in:d=2');
              const fadeOutMarker = (aCfg.fade === 'out2' || aCfg.fade === 'both2') ? '-cv_afade_out=2 ' : '';
              const afFlag = afList.length ? (' -af "' + afList.join(',') + '"') : '';
              const effAudMeta = wfMetaPolicy !== 'preset' ? wfMetaPolicy : (aCfg.meta || (savedSettings.defaultMetadataPolicy === 'forensic' ? 'deep' : (savedSettings.defaultMetadataPolicy === 'keep' ? 'keep' : 'wipe')));
              const metaFlag = effAudMeta === 'deep' ? ' -map_metadata -1 -map_chapters -1 -fflags +bitexact' : (effAudMeta === 'wipe' ? ' -map_metadata -1' : '');
              const codecPart = ext === 'flac' ? '-c:a flac'
                : (ext === 'wav' ? '-c:a pcm_s16le'
                : (ext === 'mp3' ? '-c:a libmp3lame -b:a ' + br
                : ((ext === 'opus' || ext === 'ogg') ? '-c:a libopus -b:a ' + br
                : '-c:a aac -b:a ' + br)));
              args = fadeOutMarker + '-y -i {INPUT} -vn ' + codecPart + arFlag + chFlag + afFlag + metaFlag + ' {OUTPUT}';
              outDir = pass.outputDir || '';
            } else {
              const vCfg = passCfg;
              ext = (vCfg.container || 'mp4').replace(/^\./, '').toLowerCase();
              const rawVCodecW = (vCfg.codec === 'copy' && hasAnyActiveVideoFilter(vCfg)) ? 'libx264' : (vCfg.codec || 'libx264');
              const vCodec = resolveSafeContainerVideoCodec(ext, rawVCodecW);
              const crf = vCfg.crf != null ? vCfg.crf : 20;
              const preset = vCfg.preset || 'fast';
              const aCodec = resolveSafeContainerAudioCodec(ext, vCfg.audioCodec || 'aac', vCodec, vCfg.speed, hasAnyActiveAudioFilter(vCfg));
              const aBr = vCfg.audioBr || '192k';
              const trW = (typeof window.validateVaultTrimRange === 'function') ? window.validateVaultTrimRange(vCfg.trimStart, vCfg.trimEnd) : { ok: false };
              const ssFlagW = (trW.ok && trW.startSec > 0) ? (' -ss ' + vCfg.trimStart) : '';
              const toFlagW = (trW.ok && trW.endSec != null) ? (' -to ' + vCfg.trimEnd) : '';
              const vfList = buildOrderedVideoFilters(vCfg, hasBridge);
              const vfFlag = vfList.length ? (' -vf "' + vfList.join(',') + '"') : '';
              const fpsFlag = (vCfg.fps && vCfg.fps !== 'original') ? (' -r ' + vCfg.fps) : '';
              const gopFlag = (vCfg.gop && vCfg.gop !== 'auto') ? (' -g ' + parseInt(vCfg.gop, 10)) : '';
              const bfFlag = (vCfg.bframes !== undefined && vCfg.bframes !== '' && vCfg.bframes !== 'auto') ? (' -bf ' + parseInt(vCfg.bframes, 10)) : '';
              const tuneFlag = resolveSafeTuneFlag(vCodec, vCfg.tune);
              const _rcModeW = String(vCfg.rcMode || 'crf_only');
              const _mrNumW = Math.max(2, Number(vCfg.maxrate) || 16);
              const rcFlagW = _rcModeW === 'lossless'
                ? (vCodec === 'libx265' ? ' -x265-params lossless=1' : (vCodec === 'libvpx-vp9' ? ' -lossless 1' : (vCodec === 'libsvtav1' ? ' -crf 1' : ' -crf 0')))
                : (_rcModeW === 'cbr'
                  ? (' -b:v ' + _mrNumW + 'M -maxrate ' + _mrNumW + 'M -bufsize ' + (_mrNumW * 2) + 'M')
                  : (' -crf ' + crf + ((_rcModeW === 'crf_cap' && String(vCfg.gop || 'auto') !== '1') ? (' -maxrate ' + _mrNumW + 'M -bufsize ' + (_mrNumW * 2) + 'M') : '')));
              const _profPixW = resolveSafeProfileAndPixFmt(vCodec, vCfg);
              const profileFlag = _profPixW.profileFlag;
              const _vProf = _profPixW.safeProf;
              const _vLvl = String(vCfg.level || 'auto');
              const levelFlag = (_vLvl && _vLvl !== 'auto' && (vCodec === 'libx264' || vCodec === 'libx265')) ? (' -level:v ' + _vLvl) : '';
              const _vRefsN = parseInt(vCfg.refs, 10);
              const refsFlag = (_vRefsN >= 1 && _vRefsN <= 16 && (vCodec === 'libx264' || vCodec === 'libx265')) ? (' -refs ' + _vRefsN) : '';
              const _vFm = String(vCfg.fpsMode || 'cfr').toLowerCase();
              const fpsModeFlag = ['cfr', 'vfr', 'passthrough'].includes(_vFm) ? (' -fps_mode ' + _vFm) : '';
              const _vCs = (String(vCfg.colorSpace || 'auto').toLowerCase() === 'auto' && vCfg.lut && vCfg.lut !== 'none') ? 'bt709_tv' : String(vCfg.colorSpace || 'auto').toLowerCase();
              const colorFlag = _vCs === 'bt709_tv' ? ' -color_primaries bt709 -color_trc bt709 -colorspace bt709 -color_range tv'
                : (_vCs === 'bt709_pc' ? ' -color_primaries bt709 -color_trc bt709 -colorspace bt709 -color_range pc'
                : (_vCs === 'bt601_tv' ? ' -color_primaries smpte170m -color_trc smpte170m -colorspace smpte170m -color_range tv'
                : (_vCs === 'bt2020_hdr' ? ' -color_primaries bt2020 -color_trc smpte2084 -colorspace bt2020nc -color_range tv' : '')));
              const _vCt = String(vCfg.codecTag || 'auto').toLowerCase();
              const tagFlag = (ext === 'mp4' || ext === 'mov')
                ? ((_vCt === 'hvc1' || (_vCt === 'auto' && vCodec === 'libx265')) ? ' -tag:v hvc1'
                  : ((_vCt === 'hev1' && vCodec === 'libx265') ? ' -tag:v hev1'
                  : ((_vCt === 'avc1' && vCodec === 'libx264') ? ' -tag:v avc1' : '')))
                : '';
              const bfFlagSafe = (vCodec === 'libx264' && _vProf === 'baseline') ? '' : bfFlag;
              const pixFmtFinal = _profPixW.pixFmtFinal;
              const afList = [];
              if (vCfg.audioNorm === 'loudnorm') afList.push('loudnorm=I=-14:TP=-1.5:LRA=11');
              if (vCfg.audioGain && vCfg.audioGain !== '0dB') afList.push('volume=' + vCfg.audioGain);
              if (vCodec !== 'copy' && vCfg.speed && vCfg.speed !== '1.0') buildAtempoChain(vCfg.speed).forEach(t => afList.push(t));
              const afFlag = (aCodec !== 'none' && aCodec !== 'copy' && afList.length) ? (' -af "' + afList.join(',') + '"') : '';
              const arFlag = (aCodec !== 'none' && aCodec !== 'copy') ? sanitizeSampleRateForCodec(vCfg.audioAr, aCodec) : '';
              const chMap = { mono: '1', stereo: '2', '5.1': '6' };
              const acFlag = (aCodec !== 'none' && aCodec !== 'copy' && vCfg.audioCh && chMap[vCfg.audioCh]) ? (' -ac ' + chMap[vCfg.audioCh]) : '';
              const aPart = aCodec === 'none' ? '-an' : (aCodec === 'copy' ? '-c:a copy' : (aCodec === 'flac' ? ('-c:a flac' + arFlag + acFlag) : ('-c:a ' + aCodec + ' -b:a ' + aBr + arFlag + acFlag)));
              const subFlag = resolveSafeSubFlag(ext, vCfg.subMode);
              const effVidMeta = wfMetaPolicy !== 'preset' ? wfMetaPolicy : (vCfg.meta || (savedSettings.defaultMetadataPolicy === 'forensic' ? 'deep' : (savedSettings.defaultMetadataPolicy === 'keep' ? 'keep' : 'wipe')));
              const metaFlag = effVidMeta === 'deep' ? ' -map_metadata -1 -map_chapters -1 -fflags +bitexact'
                : (effVidMeta === 'wipe' ? ' -map_metadata -1'
                : (effVidMeta === 'gps' ? ' -metadata location= -metadata location-eng= -metadata com.apple.quicktime.location.ISO6709=' : ''));
              const fastPart = ((ext === 'mp4' || ext === 'mov') && vCfg.faststart !== 'standard') ? ' -movflags +faststart' : '';
              let wfPipeMarker = '';
              const effPipe = pass.pipeline || (activeWf && activeWf.pipeline) || 'default';
              if (effPipe && effPipe !== 'default') {
                const pp = String(effPipe).split('_');
                if (pp.length === 2) {
                  wfPipeMarker = (pp[0] === 'sw' ? '-cv_dec_sw ' : '-cv_dec_hw ') + (pp[1] === 'sw' ? '-cv_enc_sw ' : '-cv_enc_hw ');
                }
              }
              const swOnlyMarker = (vCfg.forceSoftware ? '-cv_sw_only ' : '') + wfPipeMarker + buildVidStabMarker(vCfg, vCodec);
              const copyTsFlagW = (ssFlagW || toFlagW) ? ' -avoid_negative_ts make_zero' : '';
              args = vCodec === 'copy'
                ? ('-y' + ssFlagW + toFlagW + ' -i {INPUT} -c:v copy' + copyTsFlagW + ' ' + aPart + afFlag + subFlag + metaFlag + fastPart + ' {OUTPUT}')
                : (swOnlyMarker + '-y' + ssFlagW + toFlagW + ' -i {INPUT} -c:v ' + vCodec + profileFlag + levelFlag + ' -pix_fmt ' + pixFmtFinal + rcFlagW + ' -preset ' + preset + tuneFlag + gopFlag + bfFlagSafe + refsFlag + vfFlag + fpsFlag + fpsModeFlag + colorFlag + tagFlag + ' ' + aPart + afFlag + subFlag + metaFlag + fastPart + ' {OUTPUT}');
              outDir = pass.outputDir || '';
            }

            const wfPresetName = (passes.length > 1 ? ('[' + (passIdx + 1) + '/' + passes.length + '] ') : '') + (pass.presetName || 'Workflow');
            const wfPresetCfgStr = (passCfg && typeof passCfg === 'object') ? JSON.stringify(passCfg) : '';
            const cleanPassSuf = String(pass.suffix || '').trim().replace(/[\\/:*?"<>|]/g, '_');
            let baseOutName = buildWfBaseName(f.name) + (cleanPassSuf ? cleanPassSuf : '');
            const outKey = (outDir || bucket) + '|' + baseOutName.toLowerCase() + '.' + ext;
            if (usedOutKeys.has(outKey)) {
              baseOutName += '_out' + (passIdx + 1);
            }
            usedOutKeys.add((outDir || bucket) + '|' + baseOutName.toLowerCase() + '.' + ext);
            const isLastPass = (passIdx === passes.length - 1);
            jobSpecs.push({
              module: 'Media Engine Conversion',
              presetName: wfPresetName,
              presetCfg: wfPresetCfgStr,
              outputDir: outDir,
              subBucket: outDir ? '' : bucket,
              mediaType: mType,
              inputPath: f.path,
              outputBaseName: baseOutName,
              outputExt: ext,
              durationMs: Math.round((f.durationSec || 0) * 1000),
              originalPolicy: (rules.sourceAction === 'delete_after_verify' && isLastPass) ? 'DELETE_AFTER_VERIFY' : 'keep',
              commandArgs: args
            });
            });
          });

          let queuedCount = 0;
          let lastErr = '';
          if (typeof window.AndroidBridge.enqueueBatchJobs === 'function') {
            const res = JSON.parse(window.AndroidBridge.enqueueBatchJobs(JSON.stringify(jobSpecs)) || '{}');
            if (res && res.ok) {
              queuedCount = res.count || jobSpecs.length;
              if (res.firstJobId) safeSet('cv_active_job_id', res.firstJobId);
              const jIds = res.jobIds || [];
              safeSet('cv_batch_job_ids', JSON.stringify(jIds));
              consumePendingDetachOnReconvert(jIds.length === 1 ? jIds[0] : '');
              if (jIds.length > 1) {
                try {
                  const reg = JSON.parse(safeGet('cv_batches_meta', '[]') || '[]');
                  reg.unshift({ batchId: 'wf_' + Date.now(), createdAt: Date.now(), total: jIds.length, jobIds: jIds });
                  safeSet('cv_batches_meta', JSON.stringify(reg.slice(0, 30)));
                } catch (_) {}
              }
            } else {
              lastErr = (res && res.error) || 'Failed to queue workflow';
            }
          } else {
            const fallbackIds = [];
            jobSpecs.forEach((spec, idx) => {
              const res = JSON.parse(window.AndroidBridge.enqueueJob(JSON.stringify(spec)) || '{}');
              if (res && res.ok) {
                queuedCount++;
                if (idx === 0) safeSet('cv_active_job_id', res.jobId);
                if (res.jobId) fallbackIds.push(res.jobId);
              } else {
                lastErr = (res && res.error) || 'Failed to queue job';
              }
            });
            safeSet('cv_batch_job_ids', JSON.stringify(fallbackIds));
          }
          if (queuedCount === 0) {
            toast('Workflow failed: ' + (lastErr || 'No valid input files'));
            return;
          }
          clearPendingWorkflow();
          if (queuedCount === 1) navigateTo('conversion_vault_p4a_convert_single.html');
          else navigateTo('conversion_vault_p4_convert_batch.html');
          return;
        }
        if (typeof window.getVaultBatchConfigs === 'function') {
          try {
            safeSet('cv_pending_convert_cfg', JSON.stringify({ mode: 'batch', batch: window.getVaultBatchConfigs() }));
          } catch (_) {}
        }
        navigateTo('conversion_vault_p3b_output.html' + getFlowModeQuerySuffix());
      }, true);
    }

    if (page === 'conversion_vault_p3b_output.html' || page === 'conversion_vault_p3b_output_single.html') {
      // Hide non-present media type names in Separate-by-Media-Type subtitle
      const outFiles = getActiveFiles();
      const presentDirs = [];
      if (outFiles.some(f => classifyExt(f.name) === 'v')) presentDirs.push('Videos/');
      if (outFiles.some(f => classifyExt(f.name) === 'a')) presentDirs.push('Audios/');
      if (outFiles.some(f => classifyExt(f.name) === 'i')) presentDirs.push('Images/');
      if (presentDirs.length > 0) {
        document.querySelectorAll('.toggle-sub').forEach(el => {
          if ((el.textContent || '').includes('Videos/') && (el.textContent || '').includes('Audios/')) {
            el.textContent = 'Creates/reuses ' + presentDirs.join(' · ');
          }
        });
      }
      // Hydrate Output Destination defaults from Settings
      let savedSettings = {};
      if (hasBridge && typeof window.AndroidBridge.getSettings === 'function') {
        try { savedSettings = JSON.parse(window.AndroidBridge.getSettings() || '{}'); } catch (_) {}
      }
      if (savedSettings.defaultVaultFolder) {
        const cleanRoot = savedSettings.defaultVaultFolder.replace(/\/$/, '');
        window.__cvVaultRoot = cleanRoot;
        const _isColorLabSrc = (localStorage.getItem('cv_single_source_module') === 'Color_Lab') && window.location.pathname.includes('p3b_output_single');
        const _vaultFolderName = _isColorLabSrc ? '02_Color_Lab_Exports' : '01_Media_Engine';
        document.querySelectorAll('[data-mode="vault"] .loc-path, [data-loc="vault"] .loc-path').forEach(el => {
          el.textContent = cleanRoot + '/' + _vaultFolderName + '/';
        });
      }
      // Update Date pill label to today's actual date
      const datePillSpan = document.querySelector('#sub-mode-pills [data-submode="date"] span');
      if (datePillSpan) {
        const months = ['Jan','Feb','Mar','Apr','May','Jun','Jul','Aug','Sep','Oct','Nov','Dec'];
        const nowD = new Date();
        datePillSpan.textContent = months[nowD.getMonth()] + '_' + String(nowD.getDate()).padStart(2, '0');
      }
      const chkSepInit = document.getElementById('chk-separate');
      if (chkSepInit && typeof savedSettings.separateByType === 'boolean') {
        chkSepInit.checked = savedSettings.separateByType;
        chkSepInit.dispatchEvent(new Event('change'));
      }
      if (savedSettings.defaultSubfolderStyle) {
        const subPill = document.querySelector('#sub-mode-pills [data-submode="' + savedSettings.defaultSubfolderStyle + '"], #sub-mode-pills [data-sub="' + savedSettings.defaultSubfolderStyle + '"]');
        if (subPill) subPill.click();
      }
      const conflictSelInit = document.getElementById('sel-conflict');
      if (conflictSelInit && savedSettings.duplicateFilePolicy) {
        conflictSelInit.value = savedSettings.duplicateFilePolicy;
        conflictSelInit.dispatchEvent(new Event('change'));
      }
      // Hydrate real Source Directory, Custom Folder, and live Output Preview from active files + pending config
      (function hydrateRealOutputPreview() {
        const activeFiles = getActiveFiles();
        let pending = {};
        try { pending = JSON.parse(safeGet('cv_pending_convert_cfg', '{}') || '{}'); } catch (_) {}
        const defSuf = (savedSettings.defaultSuffixRule === '_vault' || savedSettings.defaultSuffixRule === '_converted') ? savedSettings.defaultSuffixRule : '';

        // 1. Source Directory card
        const parentDirs = Array.from(new Set(activeFiles.map(f => {
          const p = String((f && f.path) || '');
          const idx = p.lastIndexOf('/');
          return idx > 0 ? p.substring(0, idx + 1) : '';
        }).filter(Boolean)));
        const srcLbl = document.getElementById('lbl-source-path');
        if (parentDirs.length === 1) {
          window.__cvSourceDir = parentDirs[0];
          if (srcLbl) srcLbl.textContent = parentDirs[0];
        } else if (parentDirs.length > 1) {
          window.__cvSourceDir = 'Source Folder (Per File)/';
          if (srcLbl) srcLbl.textContent = 'Same folder as each source file (' + parentDirs.length + ' folders)';
        } else {
          window.__cvSourceDir = '';
          if (srcLbl) srcLbl.textContent = 'Same folder as selected source file';
        }

        // 2. Saved Custom Folder (if user picked one previously)
        const savedCustom = String(safeGet('cv_last_custom_out_dir', '') || '').trim();
        if (savedCustom && savedCustom !== '/storage/emulated/0/Documents/Exports/') {
          window.__cvCustomOutDir = savedCustom;
          const customLbl = document.getElementById('lbl-custom-path');
          if (customLbl) customLbl.textContent = savedCustom.replace(/\/$/, '') + '/';
        }

        // 3. Build real preview output items
        const previews = activeFiles.map(f => {
          const c = classifyExt(f.name);
          const bucket = c === 'a' ? 'Audios' : (c === 'i' ? 'Images' : 'Videos');
          let ext = c === 'a' ? 'm4a' : (c === 'i' ? 'webp' : 'mp4');
          if (c === 'i') {
            const pCfg = (pending.mode === 'single_photo' && pending.photo) || (pending.batch && pending.batch.byName && pending.batch.byName[f.name]) || (pending.batch && pending.batch.byCat && pending.batch.byCat.image) || {};
            ext = String(pCfg.format || pCfg.fmt || 'webp').replace(/^\./, '').toLowerCase() || 'webp';
          } else if (c === 'a') {
            const aCfg = (pending.mode === 'single_audio' && pending.audio) || (pending.batch && pending.batch.byName && pending.batch.byName[f.name]) || (pending.batch && pending.batch.byCat && pending.batch.byCat.audio) || {};
            ext = String(aCfg.fmt || 'm4a').replace(/^\./, '').toLowerCase() || 'm4a';
          } else {
            const vCfg = (pending.mode === 'single_video' && pending.video) || (pending.batch && pending.batch.byName && pending.batch.byName[f.name]) || (pending.batch && pending.batch.byCat && pending.batch.byCat.video) || {};
            ext = String(vCfg.container || 'mp4').replace(/^\./, '').toLowerCase() || 'mp4';
          }
          const rawName = String(f.name || 'output');
          const stem = rawName.includes('.') ? rawName.substring(0, rawName.lastIndexOf('.')) : rawName;
          return { bucket, ext, outName: (stem + defSuf) + '.' + ext, baseName: stem + defSuf };
        });
        window.__cvPreviewOutputs = previews;

        // 4. Single-file screen specifics
        if (previews.length > 0) {
          const first = previews[0];
          window.__cvSingleExt = first.ext;
          window.__cvSingleBucket = first.bucket;
          window.__cvSingleDefaultBase = first.baseName;
          const extBadge = document.querySelector('.ext-badge');
          if (extBadge) extBadge.textContent = '.' + first.ext;
          const sepToggleTitle = document.querySelector('#chk-separate') && document.querySelector('#chk-separate').closest('.toggle-row') && document.querySelector('#chk-separate').closest('.toggle-row').querySelector('.toggle-title');
          const sepToggleSub = document.querySelector('#chk-separate') && document.querySelector('#chk-separate').closest('.toggle-row') && document.querySelector('#chk-separate').closest('.toggle-row').querySelector('.toggle-sub');
          if (page === 'conversion_vault_p3b_output_single.html') {
            if (sepToggleTitle) sepToggleTitle.textContent = 'Save in ' + first.bucket + '/ Subfolder';
            if (sepToggleSub) sepToggleSub.textContent = 'Creates or reuses ' + first.bucket + '/ inside destination';
          }
        }
        if (typeof window.__cvRefreshOutputPreview === 'function') window.__cvRefreshOutputPreview();
      })();

      // Show active filename suffix hint on Single Output screen
      const singleFnameEl = document.getElementById('inp-fname');
      if (singleFnameEl && savedSettings.defaultSuffixRule && (savedSettings.defaultSuffixRule === '_vault' || savedSettings.defaultSuffixRule === '_converted')) {
        singleFnameEl.placeholder = 'Leave blank for original name + ' + savedSettings.defaultSuffixRule;
      }

      const bBrowse = document.getElementById('btn-browse');
      if (bBrowse) bBrowse.addEventListener('click', (e) => { if (hasBridge) { e.preventDefault(); e.stopImmediatePropagation(); window.__pickingCustomDest = true; window.AndroidBridge.pickFolder(); } }, true);

      const bStart = document.getElementById('btn-start-convert');
      if (bStart) bStart.addEventListener('click', (e) => {
        e.preventDefault(); e.stopImmediatePropagation();
        const files = getActiveFiles();
        if (!files.length) { toast('Pick file(s) first'); return; }
        if (!hasBridge) { toast('Native engine runs inside Android APK'); return; }
        const outNameEl = document.getElementById('inp-fname');
        const probe = JSON.parse(safeGet('cv_last_probe', '{}') || '{}');
        let pendingCfg = {};
        try { pendingCfg = JSON.parse(safeGet('cv_pending_convert_cfg', '{}') || '{}'); } catch (_) {}
        const jobSpecs = [];
        files.forEach((f, idx) => {
          const c = classifyExt(f.name);
          const bucket = c === 'a' ? 'Audios' : (c === 'i' ? 'Images' : 'Videos');
          const mType = c === 'a' ? 'Audio' : (c === 'i' ? 'Image' : 'Video');
          let ext = c === 'a' ? 'm4a' : (c === 'i' ? 'webp' : 'mp4');
          let args = '';
          let usedPresetName = '';
          let usedPresetCfg = null;

          if (c === 'i') {
            const batchItemCfg = pendingCfg.batch && pendingCfg.batch.byName && pendingCfg.batch.byName[f.name];
            const batchImgCfg = pendingCfg.batch && pendingCfg.batch.byCat && pendingCfg.batch.byCat.image;
            const pCfg = (pendingCfg.mode === 'single_photo' && pendingCfg.photo) || batchItemCfg || batchImgCfg || {};
            usedPresetName = String(pCfg.presetName || '').trim();
            usedPresetCfg = pCfg;
            ext = (pCfg.format || pCfg.fmt || 'webp').replace(/^\./, '').toLowerCase();
            const photoSpec = {
              format: ext,
              quality: parseInt(pCfg.quality || pCfg.qual || 88, 10) || 88,
              scale: String(pCfg.scale || 'original'),
              orient: String(pCfg.orient || 'auto'),
              meta: String(pCfg.meta || (savedSettings.defaultMetadataPolicy === 'forensic' ? 'deep' : (savedSettings.defaultMetadataPolicy || 'wipe'))),
              colorSpace: String(pCfg.colorSpace || 'srgb_444'),
              crop: String(pCfg.crop || 'original'),
              filter: String(pCfg.filter || 'none'),
              brightness: parseInt(pCfg.brightness || 0, 10) || 0
            };
            if (pCfg.lut && pCfg.lut !== 'none' && hasBridge) {
              const pVf = [];
              const pSc = String(photoSpec.scale || 'original').toLowerCase().replace(/p$/, '');
              if (pSc === '2160' || pSc === '1440' || pSc === '1080' || pSc === '720' || pSc === '480') {
                pVf.push("scale=if(gt(iw\\,ih)\\,-2\\," + pSc + "):if(gt(iw\\,ih)\\," + pSc + "\\,-2):flags=lanczos");
              }
              if (photoSpec.orient === '90cw') pVf.push('transpose=1');
              else if (photoSpec.orient === '90ccw') pVf.push('transpose=2');
              else if (photoSpec.orient === '180') pVf.push('transpose=1,transpose=1');
              else if (photoSpec.orient === 'hflip') pVf.push('hflip');
              else if (photoSpec.orient === 'vflip') pVf.push('vflip');
              buildCvGradeFilters(pCfg.lut).forEach(gf => pVf.push(gf));
              const pVfFlag = pVf.length ? (' -vf "' + pVf.join(',') + '"') : '';
              const pMetaFlag = photoSpec.meta === 'deep' ? ' -map_metadata -1 -fflags +bitexact' : (photoSpec.meta === 'wipe' ? ' -map_metadata -1' : '');
              const pQual = Math.max(10, Math.min(100, photoSpec.quality || 88));
              const pEncFlag = (ext === 'jpg' || ext === 'jpeg')
                ? (' -q:v ' + Math.max(2, Math.min(31, Math.round(2 + (100 - pQual) * 0.25))))
                : (ext === 'webp' ? (' -c:v libwebp -quality ' + pQual)
                : (ext === 'avif' ? (' -c:v libsvtav1 -still-picture 1 -crf ' + Math.max(12, Math.min(50, Math.round(52 - pQual * 0.4))))
                : (ext === 'png' ? ' -compression_level 6' : '')));
              args = '-y -i {INPUT}' + pVfFlag + ' -frames:v 1' + pEncFlag + pMetaFlag + ' {OUTPUT}';
            } else {
              args = 'NATIVE_PHOTO:' + JSON.stringify(photoSpec);
            }
          } else if (c === 'a') {
            const aCfg = (pendingCfg.mode === 'single_audio' && pendingCfg.audio) || (pendingCfg.batch && pendingCfg.batch.byName && pendingCfg.batch.byName[f.name]) || (pendingCfg.batch && pendingCfg.batch.byCat && pendingCfg.batch.byCat.audio) || {};
            usedPresetName = String(aCfg.presetName || '').trim();
            usedPresetCfg = aCfg;
            ext = (aCfg.fmt || 'm4a').replace(/^\./, '').toLowerCase();
            const br = aCfg.br || '192k';
            const arFlag = sanitizeSampleRateForCodec(aCfg.ar, (ext === 'opus' || ext === 'ogg') ? 'libopus' : ext);
            const chRaw = aCfg.ch || aCfg.channels || 'keep';
            const chFlag = chRaw === '1' || chRaw === 'mono' ? ' -ac 1' : (chRaw === '2' || chRaw === 'stereo' ? ' -ac 2' : '');
            const afList = [];
            const filt = aCfg.filter || aCfg.af || 'none';
            if (filt === 'loudnorm') afList.push('loudnorm=I=-14:TP=-1.5:LRA=11');
            else if (filt === 'bass') afList.push('bass=g=5');
            else if (filt === 'trim_silence' || filt === 'silence') afList.push('silenceremove=start_periods=1:start_threshold=-50dB');
            if (aCfg.gain && aCfg.gain !== '0dB') afList.push('volume=' + aCfg.gain);
            if (aCfg.speed && aCfg.speed !== '1.0') buildAtempoChain(aCfg.speed).forEach(t => afList.push(t));
            if (aCfg.fade === 'in2' || aCfg.fade === 'both2') afList.push('afade=t=in:d=2');
            const fadeOutMarker = (aCfg.fade === 'out2' || aCfg.fade === 'both2') ? '-cv_afade_out=2 ' : '';
            const afFlag = afList.length ? (' -af "' + afList.join(',') + '"') : '';
            const tr = window.validateVaultTrimRange(aCfg.trimStart, aCfg.trimEnd);
            const fmtTrimSec = (v) => Number(v).toFixed(3).replace(/\.?0+$/, '');
            let preTrimFlag = '';
            let postTrimFlag = '';
            if (tr.ok) {
              const sSec = tr.startSec || 0;
              if (sSec > 5) {
                preTrimFlag = ' -ss ' + fmtTrimSec(sSec - 5);
                postTrimFlag = ' -ss 5';
                if (tr.endSec != null) postTrimFlag += ' -t ' + fmtTrimSec(tr.endSec - sSec);
              } else if (sSec > 0) {
                postTrimFlag = ' -ss ' + fmtTrimSec(sSec);
                if (tr.endSec != null) postTrimFlag += ' -t ' + fmtTrimSec(tr.endSec - sSec);
              } else if (tr.endSec != null) {
                postTrimFlag = ' -t ' + fmtTrimSec(tr.endSec);
              }
            }
            const effAudMeta = aCfg.meta || (savedSettings.defaultMetadataPolicy === 'forensic' ? 'deep' : (savedSettings.defaultMetadataPolicy === 'keep' ? 'keep' : 'wipe'));
            const metaFlag = effAudMeta === 'deep' ? ' -map_metadata -1 -map_chapters -1 -fflags +bitexact' : (effAudMeta === 'wipe' ? ' -map_metadata -1' : '');
            const codecPart = ext === 'flac' ? '-c:a flac'
                 : (ext === 'wav' ? '-c:a pcm_s16le'
                 : (ext === 'mp3' ? '-c:a libmp3lame -b:a ' + br
                 : ((ext === 'opus' || ext === 'ogg') ? '-c:a libopus -b:a ' + br
                                   : '-c:a aac -b:a ' + br)));
            args = fadeOutMarker + '-y' + preTrimFlag + ' -i {INPUT}' + postTrimFlag + ' -vn ' + codecPart + arFlag + chFlag + afFlag + metaFlag + ' {OUTPUT}';
          } else {
            const vCfg = (pendingCfg.mode === 'single_video' && pendingCfg.video) || (pendingCfg.batch && pendingCfg.batch.byName && pendingCfg.batch.byName[f.name]) || (pendingCfg.batch && pendingCfg.batch.byCat && pendingCfg.batch.byCat.video) || {};
            usedPresetName = String(vCfg.presetName || '').trim();
            usedPresetCfg = vCfg;
            ext = (vCfg.container || 'mp4').replace(/^\./, '').toLowerCase();
            const rawVCodecS = (vCfg.codec === 'copy' && hasAnyActiveVideoFilter(vCfg)) ? 'libx264' : (vCfg.codec || 'libx264');
            const vCodec = resolveSafeContainerVideoCodec(ext, rawVCodecS);
            const crf = vCfg.crf != null ? vCfg.crf : 20;
            const preset = vCfg.preset || 'fast';
            const aCodec = resolveSafeContainerAudioCodec(ext, vCfg.audioCodec || 'aac', vCodec, vCfg.speed, hasAnyActiveAudioFilter(vCfg));
            const aBr = vCfg.audioBr || '192k';
            const tr = window.validateVaultTrimRange(vCfg.trimStart, vCfg.trimEnd);
            const ssFlag = (tr.ok && tr.startSec > 0) ? (' -ss ' + vCfg.trimStart) : '';
            const toFlag = (tr.ok && tr.endSec != null) ? (' -to ' + vCfg.trimEnd) : '';
            const vfList = buildOrderedVideoFilters(vCfg, hasBridge);
            const vfFlag = vfList.length ? (' -vf "' + vfList.join(',') + '"') : '';
            const fpsFlag = (vCfg.fps && vCfg.fps !== 'original') ? (' -r ' + vCfg.fps) : '';
            const gopFlag = (vCfg.gop && vCfg.gop !== 'auto') ? (' -g ' + parseInt(vCfg.gop, 10)) : '';
            const bfFlag = (vCfg.bframes !== undefined && vCfg.bframes !== '' && vCfg.bframes !== 'auto') ? (' -bf ' + parseInt(vCfg.bframes, 10)) : '';
            const tuneFlag = resolveSafeTuneFlag(vCodec, vCfg.tune);
            const _rcModeS = String(vCfg.rcMode || 'crf_only');
            const _mrNumS = Math.max(2, Number(vCfg.maxrate) || 16);
            const rcFlagS = _rcModeS === 'lossless'
              ? (vCodec === 'libx265' ? ' -x265-params lossless=1' : (vCodec === 'libvpx-vp9' ? ' -lossless 1' : (vCodec === 'libsvtav1' ? ' -crf 1' : ' -crf 0')))
              : (_rcModeS === 'cbr'
                ? (' -b:v ' + _mrNumS + 'M -maxrate ' + _mrNumS + 'M -bufsize ' + (_mrNumS * 2) + 'M')
                : (' -crf ' + crf + ((_rcModeS === 'crf_cap' && String(vCfg.gop || 'auto') !== '1') ? (' -maxrate ' + _mrNumS + 'M -bufsize ' + (_mrNumS * 2) + 'M') : '')));
            const _profPixS = resolveSafeProfileAndPixFmt(vCodec, vCfg);
            const profileFlag = _profPixS.profileFlag;
            const _vProf = _profPixS.safeProf;
            const _vLvl = String(vCfg.level || 'auto');
            const levelFlag = (_vLvl && _vLvl !== 'auto' && (vCodec === 'libx264' || vCodec === 'libx265')) ? (' -level:v ' + _vLvl) : '';
            const _vRefsN = parseInt(vCfg.refs, 10);
            const refsFlag = (_vRefsN >= 1 && _vRefsN <= 16 && (vCodec === 'libx264' || vCodec === 'libx265')) ? (' -refs ' + _vRefsN) : '';
            const _vFm = String(vCfg.fpsMode || 'cfr').toLowerCase();
            const fpsModeFlag = ['cfr', 'vfr', 'passthrough'].includes(_vFm) ? (' -fps_mode ' + _vFm) : '';
            const _vCs = (String(vCfg.colorSpace || 'auto').toLowerCase() === 'auto' && vCfg.lut && vCfg.lut !== 'none') ? 'bt709_tv' : String(vCfg.colorSpace || 'auto').toLowerCase();
            const colorFlag = _vCs === 'bt709_tv' ? ' -color_primaries bt709 -color_trc bt709 -colorspace bt709 -color_range tv'
              : (_vCs === 'bt709_pc' ? ' -color_primaries bt709 -color_trc bt709 -colorspace bt709 -color_range pc'
              : (_vCs === 'bt601_tv' ? ' -color_primaries smpte170m -color_trc smpte170m -colorspace smpte170m -color_range tv'
              : (_vCs === 'bt2020_hdr' ? ' -color_primaries bt2020 -color_trc smpte2084 -colorspace bt2020nc -color_range tv' : '')));
            const _vCt = String(vCfg.codecTag || 'auto').toLowerCase();
            const tagFlag = (ext === 'mp4' || ext === 'mov')
              ? ((_vCt === 'hvc1' || (_vCt === 'auto' && vCodec === 'libx265')) ? ' -tag:v hvc1'
                : ((_vCt === 'hev1' && vCodec === 'libx265') ? ' -tag:v hev1'
                : ((_vCt === 'avc1' && vCodec === 'libx264') ? ' -tag:v avc1' : '')))
              : '';
            const bfFlagSafe = (vCodec === 'libx264' && _vProf === 'baseline') ? '' : bfFlag;
            const pixFmtFinal = _profPixS.pixFmtFinal;
            const afList = [];
            if (vCfg.audioNorm === 'loudnorm') afList.push('loudnorm=I=-14:TP=-1.5:LRA=11');
            if (vCfg.audioGain && vCfg.audioGain !== '0dB') afList.push('volume=' + vCfg.audioGain);
            if (vCodec !== 'copy' && vCfg.speed && vCfg.speed !== '1.0') buildAtempoChain(vCfg.speed).forEach(t => afList.push(t));
            const afFlag = (aCodec !== 'none' && aCodec !== 'copy' && afList.length) ? (' -af "' + afList.join(',') + '"') : '';
            const arFlag = (aCodec !== 'none' && aCodec !== 'copy') ? sanitizeSampleRateForCodec(vCfg.audioAr, aCodec) : '';
            const chMap = { mono: '1', stereo: '2', '5.1': '6' };
            const acFlag = (aCodec !== 'none' && aCodec !== 'copy' && vCfg.audioCh && chMap[vCfg.audioCh]) ? (' -ac ' + chMap[vCfg.audioCh]) : '';
            const aPart = aCodec === 'none' ? '-an' : (aCodec === 'copy' ? '-c:a copy' : (aCodec === 'flac' ? ('-c:a flac' + arFlag + acFlag) : ('-c:a ' + aCodec + ' -b:a ' + aBr + arFlag + acFlag)));
            const subFlag = resolveSafeSubFlag(ext, vCfg.subMode);
            const effVidMeta = vCfg.meta || (savedSettings.defaultMetadataPolicy === 'forensic' ? 'deep' : (savedSettings.defaultMetadataPolicy || 'wipe'));
            const metaFlag = effVidMeta === 'deep' ? ' -map_metadata -1 -map_chapters -1 -fflags +bitexact'
              : (effVidMeta === 'wipe' ? ' -map_metadata -1'
              : (effVidMeta === 'gps' ? ' -metadata location= -metadata location-eng= -metadata com.apple.quicktime.location.ISO6709=' : ''));
            const fastPart = ((ext === 'mp4' || ext === 'mov') && vCfg.faststart !== 'standard') ? ' -movflags +faststart' : '';
            const thNum = parseInt(vCfg.threads || (pendingCfg.batch && pendingCfg.batch.threads) || '', 10);
            const thFlag = (thNum >= 1 && thNum <= 16) ? (' -threads ' + thNum) : '';
            const swOnlyMarker = (vCfg.forceSoftware ? '-cv_sw_only ' : '') + buildVidStabMarker(vCfg, vCodec);
            const copyTsFlag = (ssFlag || toFlag) ? ' -avoid_negative_ts make_zero' : '';
            args = vCodec === 'copy'
              ? ('-y' + thFlag + ssFlag + toFlag + ' -i {INPUT}' + thFlag + ' -c:v copy' + copyTsFlag + ' ' + aPart + afFlag + subFlag + metaFlag + fastPart + ' {OUTPUT}')
              : (swOnlyMarker + '-y' + thFlag + ssFlag + toFlag + ' -i {INPUT}' + thFlag + ' -c:v ' + vCodec + profileFlag + levelFlag + ' -pix_fmt ' + pixFmtFinal + rcFlagS + ' -preset ' + preset + tuneFlag + gopFlag + bfFlagSafe + refsFlag + vfFlag + fpsFlag + fpsModeFlag + colorFlag + tagFlag + ' ' + aPart + afFlag + subFlag + metaFlag + fastPart + ' {OUTPUT}');
          }

          // Compute effective outputDir & subBucket from Output Destination UI + saved Settings
          const activeLocEl = document.querySelector('#loc-stack .loc-card.active, #loc-stack [data-mode].active, #loc-stack [data-loc].active');
          const locMode = activeLocEl ? (activeLocEl.getAttribute('data-mode') || activeLocEl.getAttribute('data-loc') || 'vault') : 'vault';
          const activeSubEl = document.querySelector('#sub-mode-pills .sub-pill.active, #sub-mode-pills [data-submode].active, #sub-mode-pills [data-sub].active');
          const subMode = activeSubEl ? (activeSubEl.getAttribute('data-submode') || activeSubEl.getAttribute('data-sub') || 'none') : (savedSettings.defaultSubfolderStyle || 'none');
          const sepChkEl = document.getElementById('chk-separate');
          const separateOn = sepChkEl ? !!sepChkEl.checked : (savedSettings.separateByType !== false);

          let runFolder = '';
          if (subMode === 'numbered') {
            runFolder = '__AUTO_NUMBERED__';
          } else if (subMode === 'date') {
            const months = ['Jan','Feb','Mar','Apr','May','Jun','Jul','Aug','Sep','Oct','Nov','Dec'];
            const nowD = new Date();
            runFolder = months[nowD.getMonth()] + '_' + String(nowD.getDate()).padStart(2, '0');
          } else if (subMode === 'custom') {
            const cInp = document.getElementById('inp-run-name') || document.getElementById('inp-sub-name');
            runFolder = ((cInp && cInp.value) ? cInp.value : 'Converted').trim().replace(/[\\/:*?"<>|]/g, '_');
          }

          const relParts = [];
          if (runFolder) relParts.push(runFolder);
          if (separateOn) relParts.push(bucket);
          const finalSubBucket = relParts.join('/');

          let customOutDir = '';
          if (locMode === 'source' && f.path && f.path.includes('/')) {
            const srcParent = f.path.substring(0, f.path.lastIndexOf('/'));
            customOutDir = finalSubBucket ? (srcParent + '/' + finalSubBucket) : srcParent;
          } else if (locMode === 'custom') {
            const lblTxt = (document.getElementById('lbl-custom-path') && document.getElementById('lbl-custom-path').textContent) || '';
            const cBase = (window.__cvCustomOutDir || (lblTxt.startsWith('/') ? lblTxt : '')).trim().replace(/\/$/, '');
            if (!cBase) {
              toast('Tap Browse ↗ to choose a custom folder first');
              return;
            }
            customOutDir = finalSubBucket ? (cBase + '/' + finalSubBucket) : cBase;
          }

          const conflictSel = document.getElementById('sel-conflict');
          const conflictPolicy = (conflictSel && conflictSel.value) || savedSettings.duplicateFilePolicy || 'rename';

          const _isColorLabJob = (files.length === 1 && localStorage.getItem('cv_single_source_module') === 'Color_Lab');
          jobSpecs.push({
            module: _isColorLabJob ? 'Color_Lab' : 'Media Engine Conversion',
            presetName: usedPresetName,
            presetCfg: (usedPresetCfg && typeof usedPresetCfg === 'object') ? JSON.stringify(usedPresetCfg) : '',
            outputDir: customOutDir,
            subBucket: customOutDir ? '' : finalSubBucket,
            conflictPolicy: conflictPolicy,
            mediaType: mType,
            inputPath: f.path,
            outputBaseName: (() => {
              if (files.length === 1 && outNameEl) return outNameEl.value;
              const preEl = document.getElementById('inp-name-prefix');
              const sufEl = document.getElementById('inp-name-suffix');
              const numEl = document.getElementById('sel-name-num');
              const pre = String((preEl && preEl.value) || '').trim().replace(/[\\/:*?"<>|]/g, '_');
              const suf = String((sufEl && sufEl.value) || '').trim().replace(/[\\/:*?"<>|]/g, '_');
              const numMode = (numEl && numEl.value) || 'none';
              if (!pre && !suf && numMode === 'none') return '';
              const rawName = String(f.name || 'file');
              const dotIdx = rawName.lastIndexOf('.');
              const origBase = dotIdx > 0 ? rawName.substring(0, dotIdx) : rawName;
              const padW = files.length >= 100 ? 3 : 2;
              const numStr = String(idx + 1).padStart(padW, '0');
              if (numMode === 'replace_num') return (pre || 'File_') + numStr + suf;
              if (numMode === 'prefix_num') return numStr + '_' + pre + origBase + suf;
              if (numMode === 'suffix_num') return pre + origBase + suf + '_' + numStr;
              return pre + origBase + suf;
            })(),
            outputExt: ext,
            durationMs: (files.length === 1) ? Math.round((probe.durationSec || 0) * 1000) : 0,
            commandArgs: args
          });
        });

        let queuedCount = 0;
        let lastErr = '';
        if (typeof window.AndroidBridge.enqueueBatchJobs === 'function') {
          const res = JSON.parse(window.AndroidBridge.enqueueBatchJobs(JSON.stringify(jobSpecs)) || '{}');
          if (res && res.ok) {
            queuedCount = res.count || jobSpecs.length;
            if (res.firstJobId) safeSet('cv_active_job_id', res.firstJobId);
              try { localStorage.removeItem('cv_single_source_module'); } catch (_) {}
            const jIds = res.jobIds || [];
            safeSet('cv_batch_job_ids', JSON.stringify(jIds));
            consumePendingDetachOnReconvert(jIds.length === 1 ? jIds[0] : '');
            if (jIds.length > 1) {
              try {
                const reg = JSON.parse(safeGet('cv_batches_meta', '[]') || '[]');
                reg.unshift({
                  batchId: 'batch_' + Date.now(),
                  createdAt: Date.now(),
                  total: jIds.length,
                  jobIds: jIds
                });
                safeSet('cv_batches_meta', JSON.stringify(reg.slice(0, 30)));
              } catch (_) {}
            }
          } else {
            lastErr = (res && res.error) || 'Failed to queue batch';
          }
        } else {
          const fallbackIds = [];
          jobSpecs.forEach((spec, idx) => {
            const res = JSON.parse(window.AndroidBridge.enqueueJob(JSON.stringify(spec)) || '{}');
            if (res && res.ok) {
              queuedCount++;
              if (res.jobId) fallbackIds.push(res.jobId);
              if (idx === 0 && res.jobId) safeSet('cv_active_job_id', res.jobId);
            } else {
              lastErr = (res && res.error) || 'Failed to queue job';
            }
          });
          safeSet('cv_batch_job_ids', JSON.stringify(fallbackIds));
          if (fallbackIds.length > 0) consumePendingDetachOnReconvert(fallbackIds.length === 1 ? fallbackIds[0] : '');
        }
        if (queuedCount > 0) {
          clearActiveSelection();
          toast('Starting Conversion Engine...');
          if (queuedCount === 1) {
            safeSet('cv_batch_job_ids', '[]');
            navigateTo('conversion_vault_p4a_convert_single.html');
          } else {
            navigateTo('conversion_vault_p4_convert_batch.html');
          }
        } else {
          toast('Engine error: ' + lastErr);
        }
      }, true);
    }

    if (page === 'conversion_vault_p5_queue_history.html') {
      // p5_queue_history.html already hydrates itself via loadJobsFromNative() — skip duplicate DB query
    }

    if (page === 'conversion_vault_p6_settings.html') {
      const bTester = document.getElementById('btn-open-tester');
      const bPresets = document.getElementById('btn-manage-presets');
      const bBench = document.getElementById('btn-rebench');
      const bPickVault = document.getElementById('btn-pick-vault');
      const bOpenFm = document.getElementById('btn-open-vault-fm');
      const bExportPresets = document.getElementById('btn-export-presets');

      if (bTester) bTester.addEventListener('click', (e) => { e.preventDefault(); e.stopImmediatePropagation(); navigateTo('conversion_vault_p8_playback_tester.html'); }, true);
      if (bPresets) bPresets.addEventListener('click', (e) => { e.preventDefault(); e.stopImmediatePropagation(); navigateTo('conversion_vault_p7_presets.html'); }, true);
      if (bPickVault) bPickVault.addEventListener('click', (e) => { if (hasBridge) { e.preventDefault(); e.stopImmediatePropagation(); window.__pickingCustomDest = true; window.AndroidBridge.pickFolder(); } }, true);

      function renderTestedDeviceFormats(testData) {
        const capWrap = document.getElementById('device-cap-list');
        if (!capWrap || !testData || !testData.ok) return;
        const c = testData.codecs || {};
        const fps = Number(testData.fps || 0).toFixed(1);
        const rows = [
          {
            name: 'MP4 · H.264 (yuv420p 8-bit)',
            sub: (c.h264HwDecode ? 'HW Decode ✓' : 'SW Decode') + ' · ' + (c.h264HwEncode ? 'HW Encode ✓' : 'CPU x264') + ' · Measured ~' + fps + ' fps',
            badge: c.h264HwDecode ? 'BEST OVERALL' : 'CPU SAFE',
            cls: 'cb-ok'
          },
          {
            name: 'MKV · HEVC 10-bit (yuv420p10le)',
            sub: (c.hevc10bitHwDecode ? '10-bit HW Decode ✓' : 'Software 10-bit Decode') + (c.hevcHwEncode ? ' · HEVC HW Encode ✓' : ' · CPU x265'),
            badge: c.hevc10bitHwDecode ? '10-BIT HW ✓' : 'SW ONLY',
            cls: c.hevc10bitHwDecode ? 'cb-ok' : 'cb-warn'
          },
          {
            name: 'MP4 / MKV · AV1 (libsvtav1)',
            sub: (c.av1HwDecode ? 'AV1 HW Decode ✓' : 'No AV1 HW Decode') + ' · ' + (c.av1HwEncode ? 'AV1 HW Encode ✓' : 'CPU Encode'),
            badge: c.av1HwDecode ? (c.av1HwEncode ? 'FULL HW ✓' : 'HW DEC · CPU ENC') : 'SW ONLY',
            cls: c.av1HwEncode ? 'cb-ok' : 'cb-warn'
          },
          {
            name: 'H.264 10-bit (Hi10P)',
            sub: c.h264_10bitHwDecode ? 'Hardware 10-bit AVC decoder detected' : 'No Hardware Hi10P decoder on this SoC',
            badge: c.h264_10bitHwDecode ? 'SUPPORTED' : 'AVOID',
            cls: c.h264_10bitHwDecode ? 'cb-ok' : 'cb-no'
          },
          {
            name: 'WebP / HEIC Photos · Opus / FLAC Audio',
            sub: 'Native Skia + HeifWriter Photo Engine · FFmpeg Audio',
            badge: 'VERIFIED ✓',
            cls: 'cb-ok'
          }
        ];
        capWrap.innerHTML =
          '<span class="hw-k" style="margin-bottom:1px;">Best Supported Formats (Verified on This Device)</span>' +
          rows.map(r =>
            '<div class="cap-row"><div class="cap-l"><span class="cap-name">' + r.name + '</span><span class="cap-sub">' + r.sub + '</span></div><span class="cap-badge ' + r.cls + '">' + r.badge + '</span></div>'
          ).join('');
      }

      const runDeviceHwTest = (e) => {
        if (!hasBridge || typeof window.AndroidBridge.runBenchmark !== 'function') return;
        if (e) { e.preventDefault(); e.stopImmediatePropagation(); }
        const bLbl = document.getElementById('lbl-bench');
        if (bLbl) bLbl.textContent = 'Testing hardware codecs & 1080p60 x264 speed...';
        if (bBench) bBench.disabled = true;
        const bQuick = document.getElementById('btn-run-hw-test');
        if (bQuick) bQuick.disabled = true;
        setTimeout(() => {
          try {
            const res = JSON.parse(window.AndroidBridge.runBenchmark() || '{}');
            if (res && res.ok && res.fps > 0) {
              if (bLbl) bLbl.textContent = 'Verified: ~' + res.fps + ' fps (1080p60 x264 · ' + (res.threads || 8) + 'T)';
              renderTestedDeviceFormats(res);
              toast('Device test complete: ' + res.fps + ' fps ✓');
            } else {
              if (bLbl) bLbl.textContent = 'Test failed — try again';
              toast('Device test failed');
            }
          } catch (_) {
            if (bLbl) bLbl.textContent = 'Test error';
          }
          if (bBench) bBench.disabled = false;
          if (bQuick) bQuick.disabled = false;
        }, 30);
      };
      if (bBench) bBench.addEventListener('click', runDeviceHwTest, true);
      document.addEventListener('click', (e) => {
        if (e.target && e.target.closest && e.target.closest('#btn-run-hw-test')) {
          runDeviceHwTest(e);
        }
      });

      // Export Device, Hardware, Verified Formats & Engine Threads Report (auto-benchmarks first if not yet tested)
      let lastHwExportPath = '';
      const bExpHw = document.getElementById('btn-export-hw-report');
      const selHwFmt = document.getElementById('sel-hw-report-fmt');
      const hwExpBar = document.getElementById('hw-export-bar');
      if (hwExpBar) hwExpBar.classList.add('hidden');

      window.onVaultBenchmarkUpdated = () => {
        try {
          if (!hasBridge || typeof window.AndroidBridge.getSettings !== 'function') return;
          const stNow = JSON.parse(window.AndroidBridge.getSettings() || '{}');
          if (stNow && stNow.hwTestJson) {
            const parsed = JSON.parse(stNow.hwTestJson);
            if (parsed && parsed.ok && parsed.fps > 0) {
              if (bLbl) bLbl.textContent = 'Verified: ~' + parsed.fps + ' fps (1080p60 x264 · ' + (parsed.threads || 8) + 'T)';
              renderTestedDeviceFormats(parsed);
            }
          }
        } catch (_) {}
      };
      const hwExpLbl = document.getElementById('hw-export-lbl');

      function buildDeviceReportData(benchObj) {
        let tel = {};
        let st = {};
        try { if (hasBridge && window.AndroidBridge.getDeviceTelemetry) tel = JSON.parse(window.AndroidBridge.getDeviceTelemetry() || '{}'); } catch (_) {}
        try { if (hasBridge && window.AndroidBridge.getSettings) st = JSON.parse(window.AndroidBridge.getSettings() || '{}'); } catch (_) {}
        const c = (benchObj && benchObj.codecs) || tel.codecs || {};
        const fps = Number((benchObj && benchObj.fps) || st.benchFps || 0).toFixed(1);
        const clusters = Array.isArray(tel.clusters) && tel.clusters.length
          ? tel.clusters.map(cl => `${cl.count}× ${cl.maxGhz || cl.maxMhz || ''} (${cl.label || cl.tier || 'core'})`).join(' + ')
          : (tel.cpuSummary || ((tel.totalCores || 8) + ' Cores'));

        const sections = [
          {
            title: 'Device & Hardware Profile',
            rows: [
              ['Device Model', tel.model || 'Unknown Android Device'],
              ['SoC / Chipset', tel.soc || 'Unknown'],
              ['CPU Clusters', clusters],
              ['Total CPU Cores', String(tel.totalCores || '—')],
              ['ABI Architecture', tel.abi || 'arm64-v8a'],
              ['Android OS', tel.androidVersion || 'Android'],
              ['RAM', tel.ramSummary || (tel.ramTotal ? (tel.ramTotal + (tel.ramAvailable ? (' (' + tel.ramAvailable + ' avail)') : '')) : '—')],
              ['Internal Storage', tel.internalSummary || tel.internalFree || '—'],
              ['SD / OTG Storage', tel.externalSummary || tel.externalSdOtg || 'None'],
              ['Device Performance Tier', tel.isLowEndHw ? 'Low-End / Mid-Range (Auto-Tuned)' : 'Standard / High Performance']
            ]
          },
          {
            title: 'Benchmark & Best Supported Formats (Verified)',
            rows: [
              ['1080p60 x264 Benchmark', fps + ' fps (' + ((benchObj && benchObj.threads) || st.defaultThreads || '8') + ' threads)'],
              ['MP4 · H.264 (yuv420p 8-bit)', (c.h264HwDecode ? 'HW Decode ✓' : 'SW Decode') + ' · ' + (c.h264HwEncode ? 'HW Encode ✓' : 'CPU x264')],
              ['MKV · HEVC 10-bit (yuv420p10le)', (c.hevc10bitHwDecode ? '10-bit HW Decode ✓' : 'Software 10-bit Decode') + ' · ' + (c.hevcHwEncode ? 'HEVC HW Encode ✓' : 'CPU x265')],
              ['MP4 / MKV · AV1 (libsvtav1 / libaom)', (c.av1HwDecode ? 'AV1 HW Decode ✓' : 'No AV1 HW Decode') + ' · ' + (c.av1HwEncode ? 'AV1 HW Encode ✓' : 'CPU Encode')],
              ['H.264 10-bit (Hi10P)', c.h264_10bitHwDecode ? 'Hardware 10-bit AVC Decode ✓' : 'Avoid (No Hi10P HW Decoder)'],
              ['Photos & Audio Engine', 'Native Skia + HeifWriter Photo Engine · FFmpeg Audio (Opus / FLAC / AAC / MP3)']
            ]
          },
          {
            title: 'Active Engine & Thread Settings',
            rows: [
              ['Default CPU Threads (-threads)', String(st.defaultThreads || '8') + ' Threads'],
              ['Hybrid Decoder / Encoder', 'Decode: ' + (st.decodePreference === 'sw' ? 'Software CPU' : 'Hardware MediaCodec') + ' · Encode: ' + (st.encodePreference === 'sw' ? 'Software CPU' : 'Hardware MediaCodec')],
              ['Thermal Guard', (() => { const tc = typeof st.thermalGuardTempC === 'number' ? st.thermalGuardTempC : (st.thermalGuard === false ? 0 : 45); return tc > 0 ? ('Enabled (' + tc + '°C → 4T, ' + (tc + 3) + '°C → 2T)') : 'Disabled'; })()],
              ['Low-Battery Auto-Pause', (() => { const bp = typeof st.lowBatteryPausePct === 'number' ? st.lowBatteryPausePct : (st.lowBatteryGuard === false ? 0 : 15); return bp > 0 ? ('Pause below ' + bp + '% (unplugged)') : 'Disabled'; })()],
              ['Min Free Storage Guard', (() => { const mb = typeof st.minFreeStorageMb === 'number' ? st.minFreeStorageMb : 500; return mb > 0 ? (mb >= 1024 ? (mb / 1024) + ' GB buffer' : mb + ' MB buffer') : 'Disabled'; })()],
              ['Duplicate File Policy', ({ rename: 'Auto-Rename (_1, _2)', overwrite: 'Overwrite Existing', skip: 'Skip File' })[st.duplicateFilePolicy || 'rename'] || 'Auto-Rename (_1, _2)'],
              ['Haptics & Completion Alert', (st.hapticsEnabled !== false ? 'Haptics ON' : 'Haptics OFF') + ' · Alert: ' + ({ sound_vibrate: 'Sound + Vibrate', sound: 'System Sound', vibrate: 'Vibrate Only', silent: 'Silent' }[st.completionAlertStyle || 'sound_vibrate'] || 'Sound + Vibrate')],
              ['Auto-Delete Partials', st.autoDeletePartials !== false ? 'Enabled (Clean cancel/error partials)' : 'Disabled (Keep partials)'],
              ['Keep Screen Awake', st.keepScreenAwake ? 'Enabled during active runs' : 'Disabled'],
              ['FFmpeg Log Level', String(st.logLevel || 'info')],
              ['Default Vault Folder', st.defaultVaultFolder || '/storage/emulated/0/ConversionVault']
            ]
          }
        ];
        return { model: tel.model || 'device', generatedAt: new Date().toISOString(), telemetry: tel, benchmark: benchObj || {}, settings: st, sections };
      }

      function formatDeviceReport(data, fmt) {
        if (fmt === 'json') return JSON.stringify(data, null, 2);
        const escH = (s) => String(s || '—').replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
        if (fmt === 'txt') {
          const lines = [
            '============================================================',
            'CONVERSION VAULT — DEVICE & ENGINE HARDWARE REPORT',
            '============================================================',
            'Device    : ' + data.model,
            'Generated : ' + data.generatedAt,
            ''
          ];
          data.sections.forEach(sec => {
            lines.push('--- ' + sec.title.toUpperCase() + ' ---');
            sec.rows.forEach(([k, v]) => lines.push(String(k).padEnd(32, ' ') + ': ' + String(v)));
            lines.push('');
          });
          return lines.join('\n');
        }
        if (fmt === 'md') {
          const lines = ['# Conversion Vault — Device & Engine Report', '', '- **Device:** ' + data.model, '- **Generated:** ' + data.generatedAt, ''];
          data.sections.forEach(sec => {
            lines.push('## ' + sec.title, '| Parameter | Value |', '| --- | --- |');
            sec.rows.forEach(([k, v]) => lines.push('| ' + String(k).replace(/\|/g, '\\|') + ' | ' + String(v).replace(/\|/g, '\\|') + ' |'));
            lines.push('');
          });
          return lines.join('\n');
        }
        if (fmt === 'csv') {
          const ce = (v) => '"' + String(v || '').replace(/"/g, '""') + '"';
          const out = ['Section,Parameter,Value'];
          data.sections.forEach(sec => sec.rows.forEach(([k, v]) => out.push([ce(sec.title), ce(k), ce(v)].join(','))));
          return out.join('\n');
        }
        // Standalone styled HTML report
        const bodyHtml = data.sections.map(sec =>
          '<h2>' + escH(sec.title) + '</h2><table><tbody>' +
          sec.rows.map(([k, v]) => '<tr><th>' + escH(k) + '</th><td>' + escH(v) + '</td></tr>').join('') +
          '</tbody></table>'
        ).join('');
        return '<!DOCTYPE html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">' +
          '<title>Device Report — ' + escH(data.model) + '</title>' +
          '<style>body{font-family:-apple-system,Segoe UI,Roboto,sans-serif;background:#090d16;color:#f8fafc;padding:20px;max-width:780px;margin:0 auto;line-height:1.45;}' +
          'h1{font-size:18px;margin-bottom:4px;color:#fcd116;} .meta{font-family:monospace;font-size:12px;color:#94a3b8;margin-bottom:18px;}' +
          'h2{font-size:13px;text-transform:uppercase;letter-spacing:0.05em;color:#fcd116;margin:18px 0 8px;border-bottom:1px solid #1e293b;padding-bottom:4px;}' +
          'table{width:100%;border-collapse:collapse;background:#0f1624;border:1px solid #1e293b;border-radius:8px;overflow:hidden;}' +
          'th,td{text-align:left;padding:8px 10px;border-bottom:1px solid #1e293b;font-family:monospace;font-size:12px;word-break:break-word;}' +
          'th{color:#94a3b8;width:40%;background:#131c2e;} td{color:#f8fafc;}</style></head><body>' +
          '<h1>Conversion Vault — Device &amp; Engine Report</h1>' +
          '<div class="meta">Device: ' + escH(data.model) + ' · Generated: ' + escH(data.generatedAt) + '</div>' +
          bodyHtml + '</body></html>';
      }

      if (bExpHw) {
        bExpHw.addEventListener('click', (e) => {
          e.preventDefault(); e.stopImmediatePropagation();
          if (!hasBridge) { toast('Device report export runs inside Android APK'); return; }
          const fmt = (selHwFmt && selHwFmt.value) || 'txt';
          let existingBench = null;
          try {
            const stNow = JSON.parse(window.AndroidBridge.getSettings() || '{}');
            if (stNow.hwTestJson) existingBench = JSON.parse(stNow.hwTestJson);
          } catch (_) {}

          const finalizeExport = (benchObj) => {
            const data = buildDeviceReportData(benchObj);
            const content = formatDeviceReport(data, fmt);
            const safeModel = String(data.model || 'device').toLowerCase().replace(/[^a-z0-9]+/g, '_').replace(/^_+|_+$/g, '').slice(0, 28) || 'device';
            try {
              const expFn = typeof window.AndroidBridge.exportHardwareReport === 'function'
                ? window.AndroidBridge.exportHardwareReport('device_report_' + safeModel, fmt, content)
                : window.AndroidBridge.exportInspectorReport('device_report_' + safeModel, fmt, content);
              const res = JSON.parse(expFn || '{}');
              if (res && res.ok) {
                lastHwExportPath = res.path || '';
                if (hwExpLbl) hwExpLbl.textContent = '✓ Saved ' + (res.name || ('device_report.' + fmt)) + ' → 15_Hardware_Details/';
                if (hwExpBar) hwExpBar.classList.remove('hidden');
                toast('Exported ' + (res.name || ('.' + fmt)) + ' ✓');
              } else {
                toast('Export failed: ' + ((res && res.error) || 'Error'));
              }
            } catch (err) {
              toast('Export error: ' + err.message);
            }
          };

          if (existingBench && existingBench.ok && existingBench.fps > 0) {
            finalizeExport(existingBench);
          } else if (typeof window.AndroidBridge.runBenchmark === 'function') {
            bExpHw.disabled = true;
            bExpHw.textContent = '⏳ Benchmarking & Exporting...';
            toast('Running device benchmark & format check first...');
            setTimeout(() => {
              try {
                const bRes = JSON.parse(window.AndroidBridge.runBenchmark() || '{}');
                if (bRes && bRes.ok && bRes.fps > 0) {
                  const bLbl = document.getElementById('lbl-bench');
                  if (bLbl) bLbl.textContent = 'Verified: ~' + bRes.fps + ' fps (1080p60 x264 · ' + (bRes.threads || 8) + 'T)';
                  renderTestedDeviceFormats(bRes);
                }
                finalizeExport(bRes);
              } catch (_) {
                finalizeExport(null);
              }
              bExpHw.disabled = false;
              bExpHw.textContent = 'Export Report ↗';
            }, 40);
          } else {
            finalizeExport(null);
          }
        }, true);
      }

      const bHwOpenFile = document.getElementById('btn-hw-open-file');
      if (bHwOpenFile) bHwOpenFile.addEventListener('click', (e) => {
        e.preventDefault(); e.stopImmediatePropagation();
        if (lastHwExportPath && hasBridge && window.AndroidBridge.openFile) window.AndroidBridge.openFile(lastHwExportPath);
      }, true);
      const bHwOpenFm = document.getElementById('btn-hw-open-fm');
      if (bHwOpenFm) bHwOpenFm.addEventListener('click', (e) => {
        e.preventDefault(); e.stopImmediatePropagation();
        const dir = lastHwExportPath && lastHwExportPath.includes('/') ? lastHwExportPath.slice(0, lastHwExportPath.lastIndexOf('/')) : '';
        if (hasBridge && window.AndroidBridge.openFolder) window.AndroidBridge.openFolder(dir);
      }, true);

      function fmtCacheBytes(b) {
        const n = Math.max(0, Number(b) || 0);
        if (n < 1024) return n + ' B';
        if (n < 1024 * 1024) return (n / 1024).toFixed(1) + ' KB';
        return (n / (1024 * 1024)).toFixed(2) + ' MB';
      }

      const bExitRam = document.getElementById('btn-exit-free-ram');
      if (bExitRam) bExitRam.addEventListener('click', (e) => {
        if (!hasBridge || typeof window.AndroidBridge.shutdownAndExitApp !== 'function') return;
        e.preventDefault(); e.stopImmediatePropagation();
        const busy = (typeof window.AndroidBridge.isEngineActive === 'function') && !!window.AndroidBridge.isEngineActive();
        if (busy && !window.confirm('A conversion is currently running or paused. Stop the engine and exit completely?')) return;
        window.AndroidBridge.shutdownAndExitApp();
      }, true);

      const bClearCache = document.getElementById('btn-clear-cache');
      if (bClearCache) bClearCache.addEventListener('click', (e) => {
        if (!hasBridge || typeof window.AndroidBridge.clearCache !== 'function') return;
        e.preventDefault(); e.stopImmediatePropagation();
        const r = JSON.parse(window.AndroidBridge.clearCache() || '{}');
        const freedStr = fmtCacheBytes(r.bytesFreed || 0);
        const remStr = fmtCacheBytes(r.remainingBytes || 0);
        const cLbl = document.getElementById('lbl-cache');
        if (cLbl) cLbl.textContent = (r.remainingBytes > 0) ? (remStr + ' cached temp files') : '0 B cached (Clean)';
        toast((r.bytesFreed > 0) ? ('Cleared ' + freedStr + ' of cache ✓') : 'Cache is already clean ✓');
      }, true);

      // Hydrate all saved Settings dropdowns & Vault Folder path from SharedPreferences
      if (hasBridge && typeof window.AndroidBridge.getSettings === 'function') {
        try {
          const s = JSON.parse(window.AndroidBridge.getSettings());
          const vLbl = document.getElementById('lbl-vault-path') || document.querySelector('.vault-path, .path-val');
          if (vLbl && s.defaultVaultFolder) vLbl.textContent = s.defaultVaultFolder.replace(/\/$/, '') + '/';

          const map = [
            ['sel-def-sub', 'defaultSubfolderStyle'],
            ['sel-def-suffix', 'defaultSuffixRule'],
            ['sel-src-policy', 'originalSourcePolicy'],
            ['sel-def-threads', 'defaultThreads'],
            ['sel-dec-pref', 'decodePreference'],
            ['sel-enc-pref', 'encodePreference'],
            ['sel-loglevel', 'logLevel'],
            ['sel-def-meta', 'defaultMetadataPolicy'],
            ['sel-sample-ttl', 'sampleRetentionDays'],
            ['sel-preset-ttl', 'presetRetentionDays'],
            ['sel-history-ttl', 'historyRetentionDays']
          ];
          map.forEach(([id, key]) => {
            const el = document.getElementById(id);
            if (!el) return;
            if (s[key] !== undefined && s[key] !== null) {
              let targetVal = String(s[key]);
              if (key === 'originalSourcePolicy' && targetVal.toUpperCase() === 'KEEP') targetVal = 'keep';
              if (key === 'defaultSuffixRule' && targetVal === 'orig') targetVal = 'none';
              if (key === 'hwPreference' && targetVal === 'sw_quality') targetVal = 'sw_hq';
              if (key === 'defaultThreads' && targetVal === 'auto') targetVal = '8';
              if ((key === 'sampleRetentionDays' || key === 'presetRetentionDays' || key === 'historyRetentionDays') && (targetVal === '0' || targetVal === '-1')) targetVal = 'never';
              if (Array.from(el.options).some(o => o.value === targetVal)) {
                el.value = targetVal;
              }
            }
            el.addEventListener('change', () => {
              const payload = {};
              payload[key] = (key === 'sampleRetentionDays' || key === 'presetRetentionDays' || key === 'historyRetentionDays') ? (el.value === 'never' ? 0 : (parseInt(el.value, 10) || (key === 'presetRetentionDays' ? 30 : 15))) : el.value;
              window.AndroidBridge.saveSettings(JSON.stringify(payload));
              toast('Setting saved ✓');
            });
          });
          const chkSepDef = document.getElementById('chk-def-separate');
          if (chkSepDef) {
            if (typeof s.separateByType === 'boolean') chkSepDef.checked = s.separateByType;
            chkSepDef.addEventListener('change', () => {
              window.AndroidBridge.saveSettings(JSON.stringify({ separateByType: !!chkSepDef.checked }));
              toast('Setting saved ✓');
            });
          }
          const bLblInit = document.getElementById('lbl-bench');
          if (bLblInit && s.benchFps > 0) {
            bLblInit.textContent = 'Verified: ~' + Number(s.benchFps).toFixed(1) + ' fps (1080p60 x264)';
          }
          if (s.hwTestJson) {
            try { renderTestedDeviceFormats(JSON.parse(s.hwTestJson)); } catch (_) {}
          }
          const cLblInit = document.getElementById('lbl-cache');
          if (cLblInit && typeof s.cacheSizeBytes === 'number') {
            cLblInit.textContent = (s.cacheSizeBytes > 0) ? (fmtCacheBytes(s.cacheSizeBytes) + ' cached temp files') : '0 B cached (Clean)';
          }
          const refreshBatteryOptUi = () => {
            const lbl = document.getElementById('lbl-battery-opt');
            const btn = document.getElementById('btn-battery-opt');
            if (!lbl || !btn || !hasBridge || typeof window.AndroidBridge.getBatteryOptimizationStatus !== 'function') return;
            try {
              const b = JSON.parse(window.AndroidBridge.getBatteryOptimizationStatus() || '{}');
              if (b && b.unrestricted) {
                lbl.textContent = 'No Restrictions ✓ — conversions keep running when you leave the app';
                lbl.style.color = 'var(--emerald)';
                btn.textContent = 'Settings ↗';
                btn.style.borderColor = 'var(--emerald)';
                btn.style.color = 'var(--emerald)';
              } else {
                lbl.textContent = 'Battery Saver active — tap Allow so conversions do not pause in background';
                lbl.style.color = 'var(--gold-text)';
                btn.textContent = 'Allow ↗';
                btn.style.borderColor = 'var(--gold)';
                btn.style.color = 'var(--gold-text)';
              }
            } catch (_) {}
          };
          refreshBatteryOptUi();
          window.onVaultAppResumed = refreshBatteryOptUi;
          const bBattOpt = document.getElementById('btn-battery-opt');
          if (bBattOpt && !bBattOpt.__cvWired) {
            bBattOpt.__cvWired = true;
            bBattOpt.addEventListener('click', (e) => {
              e.preventDefault(); e.stopImmediatePropagation();
              if (hasBridge && typeof window.AndroidBridge.requestBatteryUnrestricted === 'function') {
                window.AndroidBridge.requestBatteryUnrestricted();
              } else {
                toast('Open App Info → Battery → No restrictions');
              }
            }, true);
          }

          const syncSecSum = () => {
            if (typeof window.refreshSettingsSectionSummaries === 'function') {
              try { window.refreshSettingsSectionSummaries(); } catch (_) {}
            }
          };
          const chkHaptics = document.getElementById('chk-haptics');
          if (chkHaptics) {
            chkHaptics.checked = (s.hapticsEnabled !== false);
            try { localStorage.setItem('cv_haptics_enabled', chkHaptics.checked ? '1' : '0'); } catch (_) {}
            chkHaptics.addEventListener('change', () => {
              const on = !!chkHaptics.checked;
              try { localStorage.setItem('cv_haptics_enabled', on ? '1' : '0'); } catch (_) {}
              window.AndroidBridge.saveSettings(JSON.stringify({ hapticsEnabled: on }));
              syncSecSum();
              toast('Haptic Feedback ' + (on ? 'ON' : 'OFF'));
            });
          }
          const selAlert = document.getElementById('sel-completion-alert');
          if (selAlert) {
            if (s.completionAlertStyle) selAlert.value = s.completionAlertStyle;
            selAlert.addEventListener('change', () => {
              window.AndroidBridge.saveSettings(JSON.stringify({ completionAlertStyle: selAlert.value }));
              syncSecSum();
              toast('Completion alert updated ✓');
            });
          }
          const selDup = document.getElementById('sel-dup-policy');
          if (selDup) {
            if (s.duplicateFilePolicy) selDup.value = s.duplicateFilePolicy;
            selDup.addEventListener('change', () => {
              window.AndroidBridge.saveSettings(JSON.stringify({ duplicateFilePolicy: selDup.value }));
              syncSecSum();
              toast('Duplicate file policy saved ✓');
            });
          }
          const selMinStor = document.getElementById('sel-min-storage-mb');
          if (selMinStor) {
            if (typeof s.minFreeStorageMb === 'number') selMinStor.value = String(s.minFreeStorageMb);
            selMinStor.addEventListener('change', () => {
              const mb = parseInt(selMinStor.value, 10) || 0;
              window.AndroidBridge.saveSettings(JSON.stringify({ minFreeStorageMb: mb }));
              syncSecSum();
              toast(mb > 0 ? ('Storage guard set to ' + (mb >= 1024 ? (mb / 1024) + ' GB' : mb + ' MB')) : 'Storage guard turned off');
            });
          }
          const selTherm = document.getElementById('sel-thermal-guard');
          if (selTherm) {
            const tc = (typeof s.thermalGuardTempC === 'number') ? s.thermalGuardTempC : (s.thermalGuard === false ? 0 : 45);
            selTherm.value = String(tc);
            selTherm.addEventListener('change', () => {
              const v = parseInt(selTherm.value, 10) || 0;
              window.AndroidBridge.saveSettings(JSON.stringify({ thermalGuardTempC: v, thermalGuard: v > 0 }));
              syncSecSum();
              toast(v > 0 ? ('Thermal Guard set to ' + v + '°C') : 'Thermal Guard turned off');
            });
          }
          const selLowBatt = document.getElementById('sel-low-battery-pct');
          if (selLowBatt) {
            const bp = (typeof s.lowBatteryPausePct === 'number') ? s.lowBatteryPausePct : (s.lowBatteryGuard === false ? 0 : 15);
            selLowBatt.value = String(bp);
            selLowBatt.addEventListener('change', () => {
              const v = parseInt(selLowBatt.value, 10) || 0;
              window.AndroidBridge.saveSettings(JSON.stringify({ lowBatteryPausePct: v, lowBatteryGuard: v > 0 }));
              syncSecSum();
              toast(v > 0 ? ('Low-Battery Auto-Pause set to ' + v + '%') : 'Low-Battery Auto-Pause turned off');
            });
          }
          const chkAutoShut = document.getElementById('chk-smart-auto-shutdown');
          if (chkAutoShut) {
            chkAutoShut.checked = (s.smartAutoShutdown !== false);
            chkAutoShut.addEventListener('change', () => {
              window.AndroidBridge.saveSettings(JSON.stringify({ smartAutoShutdown: !!chkAutoShut.checked }));
              toast('Smart Auto-Shutdown ' + (chkAutoShut.checked ? 'ON (20s idle)' : 'OFF'));
            });
          }
          const chkDelPart = document.getElementById('chk-auto-delete-partials');
          if (chkDelPart) {
            chkDelPart.checked = (s.autoDeletePartials !== false);
            chkDelPart.addEventListener('change', () => {
              window.AndroidBridge.saveSettings(JSON.stringify({ autoDeletePartials: !!chkDelPart.checked }));
              syncSecSum();
              toast('Auto-Delete Partials ' + (chkDelPart.checked ? 'ON' : 'OFF'));
            });
          }
          const selCvgCtrl = document.getElementById('sel-cvg-ctrl-style');
          if (selCvgCtrl) {
            if (s.colorLabControlStyle) selCvgCtrl.value = s.colorLabControlStyle;
            selCvgCtrl.addEventListener('change', () => {
              const m = selCvgCtrl.value === 'list' ? 'list' : 'dial';
              try { localStorage.setItem('cv_slider_view_mode', m); } catch (_) {}
              window.AndroidBridge.saveSettings(JSON.stringify({ colorLabControlStyle: m }));
              syncSecSum();
              toast('Color Lab default: ' + (m === 'list' ? 'Slider List' : 'Dial Mode'));
            });
          }
          const selCvgSwitch = document.getElementById('sel-cvg-clip-switch');
          if (selCvgSwitch) {
            if (s.colorLabClipSwitch) selCvgSwitch.value = s.colorLabClipSwitch;
            selCvgSwitch.addEventListener('change', () => {
              const m = selCvgSwitch.value === 'keep' ? 'keep' : 'reset';
              try { localStorage.setItem('cv_clip_switch_mode', m); } catch (_) {}
              window.AndroidBridge.saveSettings(JSON.stringify({ colorLabClipSwitch: m }));
              syncSecSum();
              toast('Clip switch: ' + (m === 'keep' ? 'Keep Grade' : 'Reset Adjustments'));
            });
          }
          const chkAwake = document.getElementById('chk-keep-awake');
          if (chkAwake) {
            if (typeof s.keepScreenAwake === 'boolean') chkAwake.checked = s.keepScreenAwake;
            chkAwake.addEventListener('change', () => {
              window.AndroidBridge.saveSettings(JSON.stringify({ keepScreenAwake: !!chkAwake.checked }));
              toast('Keep Screen Awake ' + (chkAwake.checked ? 'ON' : 'OFF'));
            });
          }
          syncSecSum();
        } catch (_) {}
      }
      if (bOpenFm) bOpenFm.addEventListener('click', (e) => { if (hasBridge) { e.preventDefault(); e.stopImmediatePropagation(); window.AndroidBridge.openFolder(''); } }, true);
      if (bExportPresets) bExportPresets.addEventListener('click', (e) => {
        if (hasBridge) {
          e.preventDefault(); e.stopImmediatePropagation();
          const res = JSON.parse(window.AndroidBridge.exportPresetsJson() || '{}');
          if (res && res.ok) {
            const cnt = Number(res.count) || 1;
            toast(cnt === 1 ? ('Exported → Presets/' + (res.name || 'preset.json')) : ('Exported ' + cnt + ' presets → Presets/'));
          } else {
            toast('Export failed: ' + ((res && res.error) || 'No presets'));
          }
        }
      }, true);

      // Live-sync Settings Presets 100% from Room SQLite (checkbox selection, Delete Duplicates, Export Selected)
      const selectedPresetIds = new Set();
      let cachedSettingsPresets = [];

      function updatePresetSelectionUI() {
        const selCount = selectedPresetIds.size;
        const total = cachedSettingsPresets.length;
        const hasItems = total > 0;
        const tb = document.getElementById('toolbar-preset-sel');
        const lbl = document.getElementById('lbl-preset-sel-count');
        const btnAll = document.getElementById('btn-preset-sel-all');
        const btnDedupe = document.getElementById('btn-dedupe-presets');
        const btnExpAll = document.getElementById('btn-export-presets');
        const btnExpSel = document.getElementById('btn-export-selected-presets');
        if (tb) tb.classList.toggle('is-disabled', !hasItems);
        if (lbl) lbl.textContent = selCount + ' selected';
        if (btnAll) {
          btnAll.disabled = !hasItems;
          btnAll.textContent = (hasItems && selCount === total) ? 'Clear All' : 'Select All';
        }
        if (btnDedupe) btnDedupe.disabled = !hasItems;
        if (btnExpAll) btnExpAll.disabled = !hasItems;
        if (btnExpSel) {
          btnExpSel.textContent = 'Export Selected (' + selCount + ')';
          btnExpSel.classList.toggle('hidden', selCount === 0);
          btnExpSel.disabled = selCount === 0;
        }
      }

      function renderSettingsSavedPresets() {
        const listEl = document.getElementById('settings-saved-presets-list');
        const subEl = document.getElementById('lbl-saved-presets-sub');
        const badgeEl = document.getElementById('badge-saved-presets');
        if (!listEl) return;

        const items = [];
        let customCount = 0;
        let builtinCount = 0;
        const activeIds = new Set();
        if (hasBridge && typeof window.AndroidBridge.getPresets === 'function') {
          try {
            const roomList = JSON.parse(window.AndroidBridge.getPresets(false) || '[]');
            roomList.forEach(p => {
              let parsed = {};
              try { parsed = JSON.parse(p.extraFlags || '{}'); } catch (_) {}
              const cat = p.category || 'Video';
              const nm = p.name || 'Preset';
              const isB = !!p.isBuiltIn;
              if (isB) builtinCount++; else customCount++;
              const summary = parsed.specs || (cat.toUpperCase() + ' · .' + (p.container || 'mp4') + ' · ' + (p.codec || 'libx264') + (p.crfOrBitrate ? ' · ' + p.crfOrBitrate : ''));
              const pid = String(p.id || '');
              activeIds.add(pid);
              items.push({ id: pid, name: nm, category: cat, container: p.container || 'mp4', codec: p.codec || 'libx264', crfOrBitrate: p.crfOrBitrate || '', isBuiltIn: isB, sub: summary, origin: isB ? 'BUILT-IN' : 'CUSTOM' });
            });
          } catch (_) {}
        }

        cachedSettingsPresets = items;
        Array.from(selectedPresetIds).forEach(id => { if (!activeIds.has(id)) selectedPresetIds.delete(id); });

        const count = items.length;
        if (subEl) subEl.textContent = count === 0
          ? 'No active presets · Open Presets tab to create or restore'
          : (count + ' preset' + (count === 1 ? '' : 's') + ' (' + builtinCount + ' built-in · ' + customCount + ' custom) · Select to export');
        if (badgeEl) badgeEl.textContent = count + ' PRESETS';

        const esc = (str) => String(str || '').replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;');
        listEl.innerHTML = count === 0
          ? '<div class="cap-row"><div class="cap-l"><span class="cap-name">No active presets</span><span class="cap-sub">Open the Presets tab to create or restore presets.</span></div></div>'
          : items.map(it => {
              const checked = selectedPresetIds.has(it.id);
              return '<label class="cap-row" style="cursor:pointer; align-items:flex-start; gap:10px;' + (checked ? ' border-color:var(--gold); background:rgba(252,209,22,0.06);' : '') + '">' +
                '<input type="checkbox" class="preset-sel-chk" data-preset-id="' + esc(it.id) + '" ' + (checked ? 'checked' : '') + ' style="margin-top:3px; accent-color:var(--gold); width:16px; height:16px; flex-shrink:0;">' +
                '<div class="cap-l" style="flex:1; min-width:0;">' +
                  '<span class="cap-name">' + esc(it.name) + ' <span style="font-size:9.5px; font-family:var(--mono); padding:1px 5px; border-radius:4px; margin-left:4px; background:' + (it.origin === 'CUSTOM' ? 'var(--gold-soft)' : 'var(--card-elev)') + '; color:' + (it.origin === 'CUSTOM' ? 'var(--gold-text)' : 'var(--muted)') + ';">' + it.origin + '</span></span>' +
                  '<span class="cap-sub">' + esc(it.sub) + '</span>' +
                '</div>' +
              '</label>';
            }).join('');

        updatePresetSelectionUI();
      }

      const presetsListWrap = document.getElementById('settings-saved-presets-list');
      if (presetsListWrap) {
        presetsListWrap.addEventListener('change', (e) => {
          const chk = e.target.closest('.preset-sel-chk');
          if (!chk) return;
          const pid = chk.getAttribute('data-preset-id') || '';
          if (!pid) return;
          if (chk.checked) selectedPresetIds.add(pid);
          else selectedPresetIds.delete(pid);
          const row = chk.closest('.cap-row');
          if (row) {
            row.style.borderColor = chk.checked ? 'var(--gold)' : '';
            row.style.background = chk.checked ? 'rgba(252,209,22,0.06)' : '';
          }
          updatePresetSelectionUI();
        });
      }

      const bSelAllPresets = document.getElementById('btn-preset-sel-all');
      if (bSelAllPresets) {
        bSelAllPresets.addEventListener('click', (e) => {
          e.preventDefault(); e.stopImmediatePropagation();
          if (cachedSettingsPresets.length === 0) return;
          if (selectedPresetIds.size === cachedSettingsPresets.length) {
            selectedPresetIds.clear();
          } else {
            cachedSettingsPresets.forEach(p => { if (p.id) selectedPresetIds.add(p.id); });
          }
          requestAnimationFrame(() => setTimeout(() => { try { renderSettingsSavedPresets(); } catch (_) {} }, 35));
        }, true);
      }

      // 6. Workflows Settings Library (mirrors Presets Settings Library exactly)
      const selWfTtl = document.getElementById('sel-workflow-ttl');
      if (selWfTtl) {
        const savedWfTtl = safeGet('cv_workflow_trash_ttl', '30') || '30';
        if (Array.from(selWfTtl.options).some(o => o.value === savedWfTtl)) selWfTtl.value = savedWfTtl;
        selWfTtl.addEventListener('change', () => {
          safeSet('cv_workflow_trash_ttl', selWfTtl.value || '30');
          toast('Saved workflow trash retention');
        });
      }

      const selectedWorkflowIds = new Set();
      let cachedSettingsWorkflows = [];

      function readAllWorkflowsRaw() {
        try {
          const arr = JSON.parse(safeGet('cv_workflows_v1', '[]') || '[]');
          return Array.isArray(arr) ? arr : [];
        } catch (_) { return []; }
      }
      function writeAllWorkflowsRaw(list) {
        safeSet('cv_workflows_v1', JSON.stringify(list || []));
      }

      function updateWorkflowSelectionUI() {
        const tb = document.getElementById('toolbar-wf-sel');
        const cntEl = document.getElementById('lbl-wf-settings-sel-count');
        const btnAll = document.getElementById('btn-wf-settings-sel-all');
        const btnDedupe = document.getElementById('btn-dedupe-workflows');
        const btnExpAll = document.getElementById('btn-export-workflows');
        const btnExpSel = document.getElementById('btn-export-selected-workflows');
        const total = cachedSettingsWorkflows.length;
        const hasItems = total > 0;
        const selCount = selectedWorkflowIds.size;
        if (tb) tb.classList.toggle('is-disabled', !hasItems);
        if (cntEl) cntEl.textContent = selCount + ' selected';
        if (btnAll) {
          btnAll.disabled = !hasItems;
          btnAll.textContent = (hasItems && selCount === total) ? 'Clear All' : 'Select All';
        }
        if (btnDedupe) btnDedupe.disabled = !hasItems;
        if (btnExpAll) btnExpAll.disabled = !hasItems;
        if (btnExpSel) {
          btnExpSel.textContent = 'Export Selected (' + selCount + ')';
          btnExpSel.classList.toggle('hidden', selCount === 0);
          btnExpSel.disabled = selCount === 0;
        }
      }

      function renderSettingsSavedWorkflows() {
        const listEl = document.getElementById('settings-saved-workflows-list');
        const subEl = document.getElementById('lbl-saved-workflows-sub');
        const badgeEl = document.getElementById('badge-saved-workflows');
        if (!listEl) return;

        const all = readAllWorkflowsRaw();
        const active = all.filter(w => w && !w.deleted);
        const activeIds = new Set(active.map(w => String(w.id || '')));
        cachedSettingsWorkflows = active;
        Array.from(selectedWorkflowIds).forEach(id => { if (!activeIds.has(id)) selectedWorkflowIds.delete(id); });

        const count = active.length;
        if (subEl) subEl.textContent = count === 0
          ? 'No active workflows · Open Workflows tab to create or import'
          : (count + ' saved workflow' + (count === 1 ? '' : 's') + ' · Select to export');
        if (badgeEl) badgeEl.textContent = count + ' WORKFLOWS';

        const esc = (str) => String(str || '').replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;');
        function wfSubSummary(w) {
          const v = (w.video && w.video.presetId && w.video.presetId !== '__skip__') ? 'Video' : null;
          const a = (w.audio && w.audio.presetId && w.audio.presetId !== '__skip__') ? 'Audio' : null;
          const i = (w.image && w.image.presetId && w.image.presetId !== '__skip__') ? 'Image' : null;
          const routes = [v, a, i].filter(Boolean).join(' · ') || 'No active routes';
          return routes + (w.desc ? (' · ' + w.desc) : '');
        }

        listEl.innerHTML = count === 0
          ? '<div class="cap-row"><div class="cap-l"><span class="cap-name">No saved workflows</span><span class="cap-sub">Open the Workflows tab to create or import workflows.</span></div></div>'
          : active.map(w => {
              const wid = String(w.id || '');
              const checked = selectedWorkflowIds.has(wid);
              return '<label class="cap-row" style="cursor:pointer; align-items:flex-start; gap:10px;' + (checked ? ' border-color:var(--gold); background:rgba(252,209,22,0.06);' : '') + '">' +
                '<input type="checkbox" class="wf-settings-sel-chk" data-wf-id="' + esc(wid) + '" ' + (checked ? 'checked' : '') + ' style="margin-top:3px; accent-color:var(--gold); width:16px; height:16px; flex-shrink:0;">' +
                '<div class="cap-l" style="flex:1; min-width:0;">' +
                  '<span class="cap-name">' + esc(w.name || 'Workflow') + ' <span style="font-size:9.5px; font-family:var(--mono); padding:1px 5px; border-radius:4px; margin-left:4px; background:var(--gold-soft); color:var(--gold-text);">WORKFLOW</span></span>' +
                  '<span class="cap-sub">' + esc(wfSubSummary(w)) + '</span>' +
                '</div>' +
              '</label>';
            }).join('');

        updateWorkflowSelectionUI();
      }

      const wfListWrap = document.getElementById('settings-saved-workflows-list');
      if (wfListWrap) {
        wfListWrap.addEventListener('change', (e) => {
          const chk = e.target.closest('.wf-settings-sel-chk');
          if (!chk) return;
          const wid = chk.getAttribute('data-wf-id') || '';
          if (!wid) return;
          if (chk.checked) selectedWorkflowIds.add(wid); else selectedWorkflowIds.delete(wid);
          const row = chk.closest('.cap-row');
          if (row) {
            row.style.borderColor = chk.checked ? 'var(--gold)' : '';
            row.style.background = chk.checked ? 'rgba(252,209,22,0.06)' : '';
          }
          updateWorkflowSelectionUI();
        });
      }

      const bSelAllWfs = document.getElementById('btn-wf-settings-sel-all');
      if (bSelAllWfs) {
        bSelAllWfs.addEventListener('click', (e) => {
          e.preventDefault(); e.stopImmediatePropagation();
          if (cachedSettingsWorkflows.length === 0) return;
          if (selectedWorkflowIds.size === cachedSettingsWorkflows.length) selectedWorkflowIds.clear();
          else cachedSettingsWorkflows.forEach(w => { if (w.id) selectedWorkflowIds.add(String(w.id)); });
          requestAnimationFrame(() => setTimeout(() => { try { renderSettingsSavedWorkflows(); } catch (_) {} }, 55));
        }, true);
      }

      // 8. Contact & Support (Instagram handoff + native clipboard copy)
      const IG_PROFILE_URL = 'https://www.instagram.com/apex.max3/';
      const IG_HANDLE = '@apex.max3';
      const btnContactIg = document.getElementById('btn-contact-instagram');
      if (btnContactIg) {
        btnContactIg.addEventListener('click', (e) => {
          e.preventDefault(); e.stopImmediatePropagation();
          if (hasBridge && typeof window.AndroidBridge.openExternalUrl === 'function') {
            try {
              const res = JSON.parse(window.AndroidBridge.openExternalUrl(IG_PROFILE_URL) || '{}');
              if (res && res.ok) {
                toast('Opening ' + IG_HANDLE + ' on Instagram...');
              } else {
                toast((res && res.error) ? res.error : 'Could not open Instagram link');
              }
            } catch (_) {
              toast('Opening ' + IG_HANDLE + ' on Instagram...');
            }
          } else {
            window.open(IG_PROFILE_URL, '_blank', 'noopener,noreferrer');
            toast('Opening ' + IG_HANDLE + '...');
          }
        }, true);
      }

      const btnCopyIg = document.getElementById('btn-copy-instagram');
      if (btnCopyIg) {
        btnCopyIg.addEventListener('click', (e) => {
          e.preventDefault(); e.stopImmediatePropagation();
          if (hasBridge && typeof window.AndroidBridge.copyToClipboard === 'function') {
            try {
              window.AndroidBridge.copyToClipboard(IG_HANDLE);
              toast('Copied ' + IG_HANDLE + ' ✓');
              return;
            } catch (_) {}
          }
          if (navigator.clipboard && navigator.clipboard.writeText) {
            navigator.clipboard.writeText(IG_HANDLE)
              .then(() => toast('Copied ' + IG_HANDLE + ' ✓'))
              .catch(() => toast(IG_HANDLE));
          } else {
            toast(IG_HANDLE);
          }
        }, true);
      }

      // 9. Selective Full Vault Backup & Restore (ONLY exports & imports checked categories)
      const chkBakSettings = document.getElementById('chk-bak-settings');
      const chkBakPresets = document.getElementById('chk-bak-presets');
      const chkBakLuts = document.getElementById('chk-bak-luts');
      const lblBakLutSub = document.getElementById('lbl-bak-lut-sub');
      const chkBakWorkflows = document.getElementById('chk-bak-workflows');
      const chkBakCustomModules = document.getElementById('chk-bak-custom-modules');
      const lblBakCmSub = document.getElementById('lbl-bak-cm-sub');
      const badgeBakSel = document.getElementById('badge-bak-sel');
      const bVaultExp = document.getElementById('btn-vault-export-bundle');
      const bVaultImp = document.getElementById('btn-vault-import-bundle');
      const inpVaultImp = document.getElementById('inp-vault-import-bundle');

      const lblBakPresetSub = document.getElementById('lbl-bak-preset-sub');
      const lblBakWfSub = document.getElementById('lbl-bak-wf-sub');

      function applyBakRowState(chk, count, emptyMsg, activeMsg) {
        if (!chk) return;
        const row = chk.closest('.cap-row');
        const isEmpty = count === 0;
        const wasEmpty = chk.dataset.emptyLocal === '1';
        chk.dataset.emptyLocal = isEmpty ? '1' : '0';
        chk.disabled = isEmpty;
        if (isEmpty) {
          chk.checked = false;
        } else if (wasEmpty) {
          chk.checked = true;
        }
        if (row) row.classList.toggle('is-disabled', isEmpty);
        return isEmpty ? emptyMsg : activeMsg;
      }

      function refreshBackupCmCount() {
        let presetCount = 0;
        if (hasBridge && typeof window.AndroidBridge.getPresets === 'function') {
          try { presetCount = (JSON.parse(window.AndroidBridge.getPresets(false) || '[]') || []).length; } catch (_) {}
        }
        const lutCount = (window.VaultLuts && typeof window.VaultLuts.list === 'function')
          ? window.VaultLuts.list().filter(x => !x.isBuiltIn).length
          : 0;
        const wfCount = (window.VaultWorkflows && typeof window.VaultWorkflows.listActive === 'function')
          ? window.VaultWorkflows.listActive().length
          : readAllWorkflowsRaw().filter(w => w && !w.deleted).length;
        const cmCount = (window.VaultCustomModules && typeof window.VaultCustomModules.list === 'function')
          ? window.VaultCustomModules.list().length
          : 0;

        if (lblBakPresetSub) {
          lblBakPresetSub.textContent = applyBakRowState(
            chkBakPresets, presetCount,
            'No saved presets available to back up',
            'All active custom & built-in presets (' + presetCount + ' saved)'
          );
        }
        if (lblBakLutSub) {
          lblBakLutSub.textContent = applyBakRowState(
            chkBakLuts, lutCount,
            'No saved CV Grades or .cube LUTs available to back up',
            'All saved CV Grades & imported .cube LUTs (' + lutCount + ' saved)'
          );
        }
        if (lblBakWfSub) {
          lblBakWfSub.textContent = applyBakRowState(
            chkBakWorkflows, wfCount,
            'No saved workflows available to back up',
            'All saved Workflows & automation rules (' + wfCount + ' saved)'
          );
        }
        if (lblBakCmSub) {
          lblBakCmSub.textContent = applyBakRowState(
            chkBakCustomModules, cmCount,
            'No saved custom modules available to back up',
            'All installed JSON & HTML custom modules (' + cmCount + ' installed)'
          );
        }
        updateBackupSelectionBadge();
      }

      function updateBackupSelectionBadge() {
        const chks = [chkBakSettings, chkBakPresets, chkBakLuts, chkBakWorkflows, chkBakCustomModules].filter(Boolean);
        const avail = chks.filter(c => !c.disabled).length;
        const cnt = chks.filter(c => !c.disabled && c.checked).length;
        if (badgeBakSel) {
          badgeBakSel.textContent = cnt + '/' + avail + ' SELECTED';
          badgeBakSel.className = 'cap-badge ' + (cnt > 0 ? 'cb-ok' : 'cb-warn');
        }
        if (bVaultExp) bVaultExp.disabled = cnt === 0;
      }
      [chkBakSettings, chkBakPresets, chkBakLuts, chkBakWorkflows, chkBakCustomModules].forEach(chk => {
        if (chk) chk.addEventListener('change', updateBackupSelectionBadge);
      });
      refreshBackupCmCount();
      updateBackupSelectionBadge();

      // 6. Color Lab Library Manager in Settings
      let cachedSettingsGrades = [];
      const selectedGradeIds = new Set();

      function updateGradeSelectionUI() {
        const total = cachedSettingsGrades.length;
        const hasItems = total > 0;
        const selCount = selectedGradeIds.size;
        const tb = document.getElementById('toolbar-grade-sel');
        const lbl = document.getElementById('lbl-grade-sel-count');
        const btnAll = document.getElementById('btn-grade-sel-all');
        const btnDelSel = document.getElementById('btn-del-sel-grades');
        const btnExpAll = document.getElementById('btn-export-grades');
        const btnExpSel = document.getElementById('btn-export-selected-grades');
        if (tb) tb.classList.toggle('is-disabled', !hasItems);
        if (lbl) lbl.textContent = selCount + ' selected';
        if (btnAll) {
          btnAll.disabled = !hasItems;
          btnAll.textContent = (hasItems && selCount === total) ? 'Clear All' : 'Select All';
        }
        if (btnDelSel) btnDelSel.disabled = !hasItems || selCount === 0;
        if (btnExpAll) btnExpAll.disabled = !hasItems;
        if (btnExpSel) {
          btnExpSel.textContent = 'Export Selected (' + selCount + ')';
          btnExpSel.classList.toggle('hidden', selCount === 0);
          btnExpSel.disabled = selCount === 0;
        }
      }

      function renderSettingsSavedGrades() {
        const listEl = document.getElementById('settings-saved-grades-list');
        const subEl = document.getElementById('lbl-saved-grades-sub');
        const badgeEl = document.getElementById('badge-saved-grades');
        if (!listEl) return;

        const all = (window.VaultLuts && typeof window.VaultLuts.list === 'function') ? window.VaultLuts.list() : [];
        const customItems = all.filter(x => !x.isBuiltIn && x.group !== 'builtin');
        const activeIds = new Set(customItems.map(x => String(x.id || '')));
        cachedSettingsGrades = customItems;
        Array.from(selectedGradeIds).forEach(id => { if (!activeIds.has(id)) selectedGradeIds.delete(id); });

        const count = customItems.length;
        if (subEl) subEl.textContent = count === 0
          ? 'No saved CV Grades yet · Create one in Color Lab or tap Import Grade'
          : (count + ' saved color grade' + (count === 1 ? '' : 's') + ' · Select to export or delete');
        if (badgeEl) badgeEl.textContent = count + ' GRADES';

        const esc = (str) => String(str || '').replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;');
        listEl.innerHTML = count === 0
          ? '<div class="cap-row"><div class="cap-l"><span class="cap-name">No saved CV Grades</span><span class="cap-sub">Import a .cvgrade or .cube file below, or create one in Color Lab.</span></div></div>'
          : customItems.map(it => {
              const gid = String(it.id || '');
              const checked = selectedGradeIds.has(gid);
              const kb = it.sizeBytes > 0 ? (Math.round(it.sizeBytes / 1024) + ' KB') : '';
              const sub = [it.fxSummary || '', kb].filter(Boolean).join(' · ') || 'Color Grade';
              return '<label class="cap-row" style="cursor:pointer; align-items:flex-start; gap:10px;' + (checked ? ' border-color:var(--emerald); background:rgba(16,185,129,0.06);' : '') + '">' +
                '<input type="checkbox" class="grade-sel-chk" data-grade-id="' + esc(gid) + '" ' + (checked ? 'checked' : '') + ' style="margin-top:3px; accent-color:var(--emerald); width:16px; height:16px; flex-shrink:0;">' +
                '<div class="cap-l" style="flex:1; min-width:0;">' +
                  '<span class="cap-name">' + esc(it.name) + '</span>' +
                  '<span class="cap-sub">' + esc(sub) + '</span>' +
                '</div>' +
              '</label>';
            }).join('');
        updateGradeSelectionUI();
      }

      const gradesListWrap = document.getElementById('settings-saved-grades-list');
      if (gradesListWrap) {
        gradesListWrap.addEventListener('change', (e) => {
          const chk = e.target.closest('.grade-sel-chk');
          if (!chk) return;
          const gid = chk.getAttribute('data-grade-id') || '';
          if (!gid) return;
          if (chk.checked) selectedGradeIds.add(gid); else selectedGradeIds.delete(gid);
          const row = chk.closest('.cap-row');
          if (row) {
            row.style.borderColor = chk.checked ? 'var(--emerald)' : '';
            row.style.background = chk.checked ? 'rgba(16,185,129,0.06)' : '';
          }
          updateGradeSelectionUI();
        });
      }

      const bSelAllGrades = document.getElementById('btn-grade-sel-all');
      if (bSelAllGrades) {
        bSelAllGrades.addEventListener('click', (e) => {
          e.preventDefault(); e.stopImmediatePropagation();
          if (!cachedSettingsGrades.length) return;
          if (selectedGradeIds.size === cachedSettingsGrades.length) selectedGradeIds.clear();
          else cachedSettingsGrades.forEach(g => { if (g.id) selectedGradeIds.add(String(g.id)); });
          renderSettingsSavedGrades();
        }, true);
      }

      const bDelSelGrades = document.getElementById('btn-del-sel-grades');
      if (bDelSelGrades) {
        bDelSelGrades.addEventListener('click', (e) => {
          e.preventDefault(); e.stopImmediatePropagation();
          if (!selectedGradeIds.size) { toast('Select at least one CV Grade first'); return; }
          let delCnt = 0;
          Array.from(selectedGradeIds).forEach(id => {
            if (window.VaultLuts) {
              const r = window.VaultLuts.remove(id);
              if (r && r.ok) delCnt++;
            }
          });
          selectedGradeIds.clear();
          renderSettingsSavedGrades();
          refreshBackupCmCount();
          toast(delCnt ? ('Deleted ' + delCnt + ' Color Grade' + (delCnt === 1 ? '' : 's') + ' ✓') : 'Delete failed');
        }, true);
      }

      const bImpGrades = document.getElementById('btn-import-grades');
      const inpImpGrades = document.getElementById('inp-import-grades-file');
      if (bImpGrades && inpImpGrades) {
        bImpGrades.addEventListener('click', (e) => {
          e.preventDefault(); e.stopImmediatePropagation();
          inpImpGrades.value = '';
          inpImpGrades.click();
        }, true);
        inpImpGrades.addEventListener('change', () => {
          const f = inpImpGrades.files && inpImpGrades.files[0];
          if (!f || !window.VaultLuts) return;
          window.VaultLuts.importCubeFile(f, (res) => {
            if (res && res.ok) {
              renderSettingsSavedGrades();
              refreshBackupCmCount();
              toast('Imported Color Grade: ' + (res.name || f.name) + ' ✓');
            } else {
              toast((res && res.error) || 'Invalid color grade file');
            }
          });
        });
      }

      function exportGradesListWithPrompt(idsToExport) {
        if (!idsToExport.length) { toast('No CV Grades selected to export'); return; }
        promptBakGradeFilter('export', (choice) => {
          let okCnt = 0;
          idsToExport.forEach(id => {
            if (choice.cvgrade) {
              const r = window.VaultLuts ? window.VaultLuts.exportToStorage(id, 'cvgrade') : null;
              if (r && r.ok) okCnt++;
            }
            if (choice.cube) {
              const r = window.VaultLuts ? window.VaultLuts.exportToStorage(id, 'cube') : null;
              if (r && r.ok) okCnt++;
            }
          });
          toast(okCnt ? ('Exported ' + okCnt + ' file' + (okCnt === 1 ? '' : 's') + ' → LUTs/ ✓') : 'Export failed');
        });
      }

      const bExpAllGrades = document.getElementById('btn-export-grades');
      if (bExpAllGrades) {
        bExpAllGrades.addEventListener('click', (e) => {
          e.preventDefault(); e.stopImmediatePropagation();
          exportGradesListWithPrompt(cachedSettingsGrades.map(x => String(x.id)));
        }, true);
      }
      const bExpSelGrades = document.getElementById('btn-export-selected-grades');
      if (bExpSelGrades) {
        bExpSelGrades.addEventListener('click', (e) => {
          e.preventDefault(); e.stopImmediatePropagation();
          exportGradesListWithPrompt(Array.from(selectedGradeIds));
        }, true);
      }
      renderSettingsSavedGrades();
      window.addEventListener('pageshow', renderSettingsSavedGrades);



      const bakGradeModal = document.getElementById('bak-grade-modal');
      const bakGradeTitle = document.getElementById('bak-grade-modal-title');
      const bakGradeSub = document.getElementById('bak-grade-modal-sub');
      const chkBakGradeCv = document.getElementById('chk-bak-grade-cv');
      const chkBakGradeCube = document.getElementById('chk-bak-grade-cube');
      const btnBakGradeClose = document.getElementById('btn-bak-grade-close');
      const btnBakGradeCancel = document.getElementById('btn-bak-grade-cancel');
      const btnBakGradeGo = document.getElementById('btn-bak-grade-go');
      let pendingBakGradeAction = null;
      let activeGradeFilter = { cvgrade: true, cube: true };

      function filterGradesByChoice(arr, choice) {
        if (!Array.isArray(arr)) return [];
        const wantCv = !choice || choice.cvgrade !== false;
        const wantCube = !choice || choice.cube !== false;
        return arr.filter(item => {
          const nm = String((item && (item.filename || item.name)) || '').toLowerCase();
          const isCv = nm.endsWith('.cvgrade');
          return isCv ? wantCv : wantCube;
        });
      }

      function closeBakGradeModal() {
        if (bakGradeModal) bakGradeModal.classList.add('hidden');
        pendingBakGradeAction = null;
      }

      function promptBakGradeFilter(mode, onProceed) {
        if (!bakGradeModal) { activeGradeFilter = { cvgrade: true, cube: true }; onProceed(activeGradeFilter); return; }
        if (chkBakGradeCv) chkBakGradeCv.checked = true;
        if (chkBakGradeCube) chkBakGradeCube.checked = true;
        if (bakGradeTitle) bakGradeTitle.textContent = mode === 'import' ? 'Color Grades & LUTs to Import' : 'Color Grades & LUTs to Export';
        if (bakGradeSub) bakGradeSub.textContent = mode === 'import' ? 'Choose whether to restore CV Grades (.cvgrade), .cube files, or both' : 'Choose whether to export CV Grades (.cvgrade), .cube files, or both';
        if (btnBakGradeGo) btnBakGradeGo.textContent = mode === 'import' ? 'Continue Import' : 'Continue Export';
        pendingBakGradeAction = onProceed;
        bakGradeModal.classList.remove('hidden');
      }

      if (btnBakGradeClose) btnBakGradeClose.addEventListener('click', closeBakGradeModal);
      if (btnBakGradeCancel) btnBakGradeCancel.addEventListener('click', closeBakGradeModal);
      if (bakGradeModal) bakGradeModal.addEventListener('click', (e) => { if (e.target === bakGradeModal) closeBakGradeModal(); });
      if (btnBakGradeGo) {
        btnBakGradeGo.addEventListener('click', () => {
          const wantCv = !!(chkBakGradeCv && chkBakGradeCv.checked);
          const wantCube = !!(chkBakGradeCube && chkBakGradeCube.checked);
          if (!wantCv && !wantCube) { toast('Tick at least one format (.cvgrade or .cube)'); return; }
          activeGradeFilter = { cvgrade: wantCv, cube: wantCube };
          const cb = pendingBakGradeAction;
          closeBakGradeModal();
          if (typeof cb === 'function') cb(activeGradeFilter);
        });
      }

      if (bVaultExp) {
        bVaultExp.addEventListener('click', (e) => {
          e.preventDefault(); e.stopImmediatePropagation();
          const incSettings = !!(chkBakSettings && chkBakSettings.checked);
          const incPresets = !!(chkBakPresets && chkBakPresets.checked);
          const incLuts = !!(chkBakLuts && chkBakLuts.checked);
          const incWorkflows = !!(chkBakWorkflows && chkBakWorkflows.checked);
          const incCustomModules = !!(chkBakCustomModules && chkBakCustomModules.checked);
          if (!incSettings && !incPresets && !incLuts && !incWorkflows && !incCustomModules) {
            toast('Select at least one category to export');
            return;
          }
          const runVaultExport = (gradeChoice) => {
          const exportedLabels = [];
          const bundle = {
            format: 'conversion_vault_backup_v1',
            exportedAt: new Date().toISOString(),
            included: { settings: incSettings, presets: incPresets, customLuts: incLuts, workflows: incWorkflows, customModules: incCustomModules }
          };
          if (incSettings) {
            let stObj = {};
            try {
              if (hasBridge && typeof window.AndroidBridge.getSettings === 'function') {
                stObj = JSON.parse(window.AndroidBridge.getSettings() || '{}');
              }
            } catch (_) {}
            delete stObj.cacheSizeBytes;
            delete stObj.hwTestJson;
            delete stObj.benchFps;
            stObj.workflowTrashTtl = safeGet('cv_workflow_trash_ttl', '30') || '30';
            stObj.showHints = safeGet('cv_show_hints', '1') || '1';
            stObj.gradeHandoffMode = safeGet('cv_grade_handoff_mode', 'match_source') || 'match_source';
            stObj.gradeEngine = safeGet('cv_grade_engine', 'gpu') || 'gpu';
            stObj.gradeHandoffVideoPreset = safeGet('cv_grade_video_preset', '') || '';
            stObj.gradeHandoffPhotoPreset = safeGet('cv_grade_photo_preset', '') || '';
            bundle.settings = stObj;
            exportedLabels.push('Settings');
          }
          if (incPresets) {
            let prArr = [];
            try {
              if (hasBridge && typeof window.AndroidBridge.getPresets === 'function') {
                prArr = JSON.parse(window.AndroidBridge.getPresets(false) || '[]');
              }
            } catch (_) {}
            bundle.presets = Array.isArray(prArr) ? prArr : [];
            exportedLabels.push('Presets');
          }
          if (incLuts) {
            let lutArr = [];
            try {
              if (hasBridge && typeof window.AndroidBridge.exportCustomLutsBackupJson === 'function') {
                lutArr = JSON.parse(window.AndroidBridge.exportCustomLutsBackupJson() || '[]');
              }
            } catch (_) {}
            bundle.customLuts = filterGradesByChoice(Array.isArray(lutArr) ? lutArr : [], gradeChoice);
            const gLbl = (gradeChoice && gradeChoice.cvgrade && !gradeChoice.cube) ? 'CV Grades'
              : ((gradeChoice && !gradeChoice.cvgrade && gradeChoice.cube) ? '.cube LUTs' : 'Color Grades & LUTs');
            exportedLabels.push(gLbl);
          }
          if (incWorkflows) {
            bundle.workflows = window.VaultWorkflows ? window.VaultWorkflows.listActive() : getSavedWorkflows();
            exportedLabels.push('Workflows');
          }
          const separatedHtmlModules = [];
          if (incCustomModules) {
            const mods = (window.VaultCustomModules && typeof window.VaultCustomModules.list === 'function')
              ? window.VaultCustomModules.list()
              : [];
            bundle.customModules = [];
            mods.forEach((m, idx) => {
              if (!m) return;
              if (m.kind === 'html' && m.pluginFile && hasBridge && typeof window.AndroidBridge.readHtmlPlugin === 'function') {
                let htmlContent = '';
                try { htmlContent = window.AndroidBridge.readHtmlPlugin(m.pluginFile) || ''; } catch (_) {}
                if (htmlContent) {
                  const htmlBase = String(m.name || ('custom_module_' + (idx + 1)))
                    .replace(/[^a-zA-Z0-9._-]+/g, '_').replace(/^_+|_+$/g, '').slice(0, 44) || ('custom_module_' + (idx + 1));
                  separatedHtmlModules.push({ baseName: htmlBase, htmlContent });
                }
              } else {
                bundle.customModules.push(Object.assign({}, m));
              }
            });
            exportedLabels.push('Custom Modules');
          }
          const nowD = new Date();
          const dTag = String(nowD.getFullYear()) + String(nowD.getMonth() + 1).padStart(2, '0') + String(nowD.getDate()).padStart(2, '0');
          const baseName = 'conversion_vault_backup_' + dTag;
          const jsonStr = JSON.stringify(bundle, null, 2);
          let htmlExportedCnt = 0;
          if (separatedHtmlModules.length > 0) {
            separatedHtmlModules.forEach(hm => {
              if (hasBridge && typeof window.AndroidBridge.exportVaultBackupHtml === 'function') {
                try {
                  const hr = JSON.parse(window.AndroidBridge.exportVaultBackupHtml(hm.baseName, hm.htmlContent) || '{}');
                  if (hr && hr.ok) htmlExportedCnt++;
                } catch (_) {}
              } else {
                try {
                  const hb = new Blob([hm.htmlContent], { type: 'text/html' });
                  const ha = document.createElement('a');
                  const __cvObjUrl = URL.createObjectURL(hb); ha.href = __cvObjUrl; setTimeout(() => { try { URL.revokeObjectURL(__cvObjUrl); } catch (_) {} }, 10000);
                  ha.download = hm.baseName + '.html';
                  ha.click();
                  htmlExportedCnt++;
                } catch (_) {}
              }
            });
          }
          const htmlSuffix = htmlExportedCnt > 0 ? (' + ' + htmlExportedCnt + ' separate HTML file' + (htmlExportedCnt === 1 ? '' : 's')) : '';
          if (hasBridge && typeof window.AndroidBridge.exportVaultBackupJson === 'function') {
            try {
              const res = JSON.parse(window.AndroidBridge.exportVaultBackupJson(baseName, jsonStr) || '{}');
              if (res && res.ok) {
                toast('Exported ' + exportedLabels.join(' + ') + ' → Backups/' + (res.name || (baseName + '.json')) + htmlSuffix);
                return;
              }
              toast('Backup failed: ' + ((res && res.error) || 'Unknown error'));
              return;
            } catch (_) {}
          }
          try {
            const blob = new Blob([jsonStr], { type: 'application/json' });
            const a = document.createElement('a');
            const __cvObjUrl = URL.createObjectURL(blob); a.href = __cvObjUrl; setTimeout(() => { try { URL.revokeObjectURL(__cvObjUrl); } catch (_) {} }, 10000);
            a.download = baseName + '.json';
            a.click();
            toast('Exported ' + exportedLabels.join(' + ') + ' (' + baseName + '.json)' + htmlSuffix);
          } catch (_) { toast('Backup export failed'); }
          };
          if (incLuts) {
            promptBakGradeFilter('export', runVaultExport);
          } else {
            runVaultExport({ cvgrade: true, cube: true });
          }
        }, true);
      }

      if (bVaultImp && inpVaultImp) {
        bVaultImp.addEventListener('click', (e) => {
          e.preventDefault(); e.stopImmediatePropagation();
          activeGradeFilter = { cvgrade: true, cube: true };
          inpVaultImp.value = '';
          inpVaultImp.click();
        }, true);

        function processSingleVaultImportFile(fileName, rawText, tally) {
          const lowName = String(fileName || '').toLowerCase();
          const trimmed = String(rawText || '').trim();
          if (!trimmed) { tally.errors.push(fileName + ': empty file'); return; }

          // 1. Direct .cube LUT file -> Color Grades & LUTs library
          if (lowName.endsWith('.cube') || /^LUT_3D_SIZE\b/m.test(trimmed)) {
            if (window.VaultJsonGuard && typeof window.VaultJsonGuard.validateGradeFile === 'function') {
              const gChk = window.VaultJsonGuard.validateGradeFile(fileName, trimmed);
              if (!gChk.ok) { tally.errors.push(fileName + ': ' + gChk.reason); return; }
            }
            if (hasBridge && typeof window.AndroidBridge.saveCustomLut === 'function') {
              const lr = JSON.parse(window.AndroidBridge.saveCustomLut(fileName, trimmed) || '{}');
              if (lr && lr.ok) tally.luts++;
              else tally.errors.push(fileName + ': ' + ((lr && lr.error) || 'LUT import failed'));
            }
            return;
          }

          // 2. Direct .cvgrade file -> Color Grades & LUTs library
          if (lowName.endsWith('.cvgrade')) {
            if (window.VaultJsonGuard && typeof window.VaultJsonGuard.validateGradeFile === 'function') {
              const gChk = window.VaultJsonGuard.validateGradeFile(fileName, trimmed);
              if (!gChk.ok) { tally.errors.push(fileName + ': ' + gChk.reason); return; }
            }
            if (hasBridge && typeof window.AndroidBridge.saveCvGrade === 'function') {
              const gr = JSON.parse(window.AndroidBridge.saveCvGrade(fileName, trimmed) || '{}');
              if (gr && gr.ok) tally.luts++;
              else tally.errors.push(fileName + ': ' + ((gr && gr.error) || 'Grade import failed'));
            }
            return;
          }

          // 3. HTML file: either legacy Vault Backup (.html) OR standalone HTML Custom Module
          const htmlMatch = trimmed.match(/<script[^>]*id=["']cv-vault-backup-data["'][^>]*>([\s\S]*?)<\/script>/i);
          if ((lowName.endsWith('.html') || lowName.endsWith('.htm') || /^<!doctype\s+html|^<html\b/i.test(trimmed)) && !htmlMatch) {
            if (window.VaultCustomModules && typeof window.VaultCustomModules.importHtml === 'function') {
              const hr = window.VaultCustomModules.importHtml(fileName, trimmed);
              if (hr && hr.ok) tally.customModules++;
              else tally.errors.push(fileName + ': ' + ((hr && hr.error) || 'Blocked HTML module'));
            }
            return;
          }

          // 4. JSON payload (either full Vault Backup or single/array Preset, Workflow, Custom Module, or Grade)
          let payloadText = htmlMatch && htmlMatch[1]
            ? htmlMatch[1].replace(/<\\\/script/gi, '</script').trim()
            : trimmed;
          if (window.VaultJsonGuard) {
            const baseChk = window.VaultJsonGuard.validateJson(payloadText, 'generic');
            if (!baseChk.ok) { tally.errors.push(fileName + ': ' + baseChk.reason); return; }
          }
          const parsed = JSON.parse(payloadText);
          if (!parsed || typeof parsed !== 'object') {
            tally.errors.push(fileName + ': invalid JSON');
            return;
          }

          // 4a. Full Vault Backup bundle
          if (!Array.isArray(parsed) && parsed.format === 'conversion_vault_backup_v1') {
            const anyChecked = !!(
              (chkBakSettings && chkBakSettings.checked) ||
              (chkBakPresets && chkBakPresets.checked) ||
              (chkBakLuts && chkBakLuts.checked) ||
              (chkBakWorkflows && chkBakWorkflows.checked) ||
              (chkBakCustomModules && chkBakCustomModules.checked)
            );
            const incSettings = !anyChecked || !!(chkBakSettings && chkBakSettings.checked);
            const incPresets = !anyChecked || !!(chkBakPresets && (chkBakPresets.checked || chkBakPresets.dataset.emptyLocal === '1'));
            const incLuts = !anyChecked || !!(chkBakLuts && (chkBakLuts.checked || chkBakLuts.dataset.emptyLocal === '1'));
            const incWorkflows = !anyChecked || !!(chkBakWorkflows && (chkBakWorkflows.checked || chkBakWorkflows.dataset.emptyLocal === '1'));
            const incCustomModules = !anyChecked || !!(chkBakCustomModules && (chkBakCustomModules.checked || chkBakCustomModules.dataset.emptyLocal === '1'));

            if (incSettings && parsed.settings && typeof parsed.settings === 'object') {
              const st = parsed.settings;
              if (st.workflowTrashTtl) safeSet('cv_workflow_trash_ttl', String(st.workflowTrashTtl));
              if (st.showHints === '0' || st.showHints === '1') safeSet('cv_show_hints', String(st.showHints));
              if (st.gradeHandoffMode) safeSet('cv_grade_handoff_mode', String(st.gradeHandoffMode));
              if (st.gradeEngine) safeSet('cv_grade_engine', String(st.gradeEngine) === 'cpu' ? 'cpu' : 'gpu');
              if (typeof st.gradeHandoffVideoPreset === 'string') safeSet('cv_grade_video_preset', st.gradeHandoffVideoPreset);
              if (typeof st.gradeHandoffPhotoPreset === 'string') safeSet('cv_grade_photo_preset', st.gradeHandoffPhotoPreset);
              if (typeof st.hapticsEnabled === 'boolean') safeSet('cv_haptics_enabled', st.hapticsEnabled ? '1' : '0');
              if (typeof st.colorLabControlStyle === 'string') safeSet('cv_slider_view_mode', st.colorLabControlStyle === 'list' ? 'list' : 'dial');
              if (typeof st.colorLabClipSwitch === 'string') safeSet('cv_clip_switch_mode', st.colorLabClipSwitch === 'reset' ? 'reset' : 'keep');
              if (st.theme) {
                document.documentElement.setAttribute('data-theme', st.theme);
                safeSet('cv_theme', st.theme);
              }
              if (hasBridge && typeof window.AndroidBridge.saveSettings === 'function') {
                window.AndroidBridge.saveSettings(JSON.stringify(st));
              }
              tally.settings = true;
            }
            if (incPresets && Array.isArray(parsed.presets) && parsed.presets.length > 0) {
              if (window.VaultJsonGuard) {
                const pChk = window.VaultJsonGuard.validateJson(JSON.stringify(parsed.presets), 'preset');
                if (!pChk.ok) { tally.errors.push('Presets blocked: ' + pChk.reason); }
                else {
                  parsed.presets.forEach(p => {
                    if (p && p.name && hasBridge && typeof window.AndroidBridge.savePreset === 'function') {
                      try {
                        const r = JSON.parse(window.AndroidBridge.savePreset(JSON.stringify(p)) || '{}');
                        if (r && r.ok) tally.presets++;
                      } catch (_) {}
                    }
                  });
                }
              }
            }
            if (incLuts && Array.isArray(parsed.customLuts) && parsed.customLuts.length > 0) {
              const filteredLuts = filterGradesByChoice(parsed.customLuts, activeGradeFilter);
              if (filteredLuts.length > 0 && hasBridge && typeof window.AndroidBridge.importCustomLutsBackupJson === 'function') {
                try {
                  const lr = JSON.parse(window.AndroidBridge.importCustomLutsBackupJson(JSON.stringify(filteredLuts)) || '{}');
                  tally.luts += (lr.added || 0);
                } catch (_) {}
              }
            }
            if (incWorkflows && Array.isArray(parsed.workflows) && parsed.workflows.length > 0) {
              if (window.VaultJsonGuard) {
                const wChk = window.VaultJsonGuard.validateJson(JSON.stringify(parsed.workflows), 'workflow');
                if (!wChk.ok) { tally.errors.push('Workflows blocked: ' + wChk.reason); }
                else if (window.VaultWorkflows && typeof window.VaultWorkflows.importJson === 'function') {
                  const wr = window.VaultWorkflows.importJson(JSON.stringify(parsed.workflows));
                  if (wr && wr.ok) tally.workflows += (wr.added || 0);
                }
              }
            }
            if (incCustomModules && Array.isArray(parsed.customModules) && parsed.customModules.length > 0) {
              parsed.customModules.forEach(m => {
                if (!m || !window.VaultCustomModules) return;
                if (m.kind === 'html' && m.htmlContent && typeof window.VaultCustomModules.importHtml === 'function') {
                  const hr = window.VaultCustomModules.importHtml(m.pluginFile || (m.name + '.html'), m.htmlContent);
                  if (hr && hr.ok) tally.customModules++;
                } else if (m.kind !== 'html' && (m.commandTemplate || m.command || m.ffmpegArgs) && typeof window.VaultCustomModules.importJson === 'function') {
                  const jr = window.VaultCustomModules.importJson(JSON.stringify(m));
                  if (jr && jr.ok) tally.customModules++;
                }
              });
            }
            return;
          }

          // 4b. Individual or array file auto-detection -> route directly into its actual library
          const sample = Array.isArray(parsed) ? parsed[0] : parsed;
          if (!sample || typeof sample !== 'object') {
            tally.errors.push(fileName + ': empty JSON payload');
            return;
          }

          // Color Grade JSON (.cvgrade saved as .json)
          if (!Array.isArray(parsed) && (sample.type === 'cvgrade' || sample.format === 'cvgrade' || sample.format === 'cv_grade_v1' || (sample.params && sample.lut_size) || (sample.recipe && (sample.fx || sample.cube)) || (typeof sample.cube === 'string' && /LUT_3D_SIZE/i.test(sample.cube)))) {
            if (window.VaultJsonGuard && typeof window.VaultJsonGuard.validateGradeFile === 'function') {
              const gChk = window.VaultJsonGuard.validateGradeFile(fileName.replace(/\.json$/i, '.cvgrade'), payloadText);
              if (!gChk.ok) { tally.errors.push(fileName + ': ' + gChk.reason); return; }
            }
            if (hasBridge && typeof window.AndroidBridge.saveCvGrade === 'function') {
              const gr = JSON.parse(window.AndroidBridge.saveCvGrade(fileName.replace(/\.json$/i, '.cvgrade'), payloadText) || '{}');
              if (gr && gr.ok) tally.luts++;
              else tally.errors.push(fileName + ': ' + ((gr && gr.error) || 'Grade import failed'));
            }
            return;
          }

          // Custom Module JSON
          if (sample.format === 'conversion_vault_custom_module_v1' || sample.commandTemplate || sample.command || sample.ffmpegArgs || (sample.inputs && sample.template)) {
            const arr = Array.isArray(parsed) ? parsed : [parsed];
            arr.forEach(m => {
              if (window.VaultCustomModules && typeof window.VaultCustomModules.importJson === 'function') {
                const jr = window.VaultCustomModules.importJson(JSON.stringify(m));
                if (jr && jr.ok) tally.customModules++;
                else tally.errors.push((m.name || fileName) + ': ' + ((jr && jr.error) || 'Module blocked'));
              }
            });
            return;
          }

          // Workflow JSON
          if ((sample.name && (sample.video || sample.audio || sample.image)) || sample.routes || sample.rules || sample.destMode || sample.presetRoute || (sample.trigger && sample.steps)) {
            if (window.VaultJsonGuard) {
              const wChk = window.VaultJsonGuard.validateJson(payloadText, 'workflow');
              if (!wChk.ok) { tally.errors.push(fileName + ': ' + wChk.reason); return; }
            }
            if (window.VaultWorkflows && typeof window.VaultWorkflows.importJson === 'function') {
              const wr = window.VaultWorkflows.importJson(payloadText);
              if (wr && wr.ok) tally.workflows += (wr.added || 1);
              else tally.errors.push(fileName + ': ' + ((wr && wr.error) || 'Workflow import failed'));
            }
            return;
          }

          // Preset JSON (single preset file OR array of presets)
          if (sample.name && (sample.codec || sample.commandArgs || sample.category || sample.cfg || sample.container || sample.extraFlags)) {
            const pArr = Array.isArray(parsed) ? parsed : [parsed];
            if (window.VaultJsonGuard) {
              const pChk = window.VaultJsonGuard.validateJson(JSON.stringify(pArr), 'preset');
              if (!pChk.ok) { tally.errors.push(fileName + ': ' + pChk.reason); return; }
            }
            pArr.forEach(p => {
              if (p && p.name && hasBridge && typeof window.AndroidBridge.savePreset === 'function') {
                try {
                  const pr = JSON.parse(window.AndroidBridge.savePreset(JSON.stringify(p)) || '{}');
                  if (pr && pr.ok) tally.presets++;
                } catch (_) {}
              }
            });
            return;
          }

          tally.errors.push(fileName + ': unrecognized Conversion Vault file');
        }

        inpVaultImp.addEventListener('change', () => {
          const files = Array.from(inpVaultImp.files || []);
          if (!files.length) return;
          const tally = { settings: false, presets: 0, luts: 0, workflows: 0, customModules: 0, errors: [] };
          let remaining = files.length;

          function finishAll() {
            if (typeof renderSettingsSavedPresets === 'function') renderSettingsSavedPresets();
            if (typeof renderSettingsSavedGrades === 'function') renderSettingsSavedGrades();
            if (typeof renderSettingsSavedWorkflows === 'function') renderSettingsSavedWorkflows();
            if (typeof renderSettingsCustomModules === 'function') renderSettingsCustomModules();
            if (typeof window.refreshCvGradeHandoffDropdowns === 'function') window.refreshCvGradeHandoffDropdowns();
            refreshBackupCmCount();

            const parts = [];
            if (tally.settings) parts.push('Settings');
            if (tally.presets > 0) parts.push(tally.presets + ' Preset' + (tally.presets === 1 ? '' : 's'));
            if (tally.luts > 0) parts.push(tally.luts + ' Grade' + (tally.luts === 1 ? '' : 's'));
            if (tally.workflows > 0) parts.push(tally.workflows + ' Workflow' + (tally.workflows === 1 ? '' : 's'));
            if (tally.customModules > 0) parts.push(tally.customModules + ' Module' + (tally.customModules === 1 ? '' : 's'));

            if (parts.length > 0) {
              const errNote = tally.errors.length ? (' (' + tally.errors.length + ' skipped)') : '';
              toast('Imported into library: ' + parts.join(', ') + errNote);
              if (tally.settings) setTimeout(() => window.location.reload(), 700);
            } else if (tally.errors.length > 0) {
              toast('Import failed: ' + tally.errors[0]);
            } else {
              toast('Nothing new found to import');
            }
          }

          files.forEach(file => {
            const reader = new FileReader();
            reader.onload = () => {
              try {
                processSingleVaultImportFile(file.name || 'import.json', String(reader.result || ''), tally);
              } catch (_) {
                tally.errors.push((file.name || 'file') + ': parse error');
              }
              remaining--;
              if (remaining === 0) finishAll();
            };
            reader.onerror = () => {
              tally.errors.push((file.name || 'file') + ': read error');
              remaining--;
              if (remaining === 0) finishAll();
            };
            reader.readAsText(file);
          });
        });
      }



      // 7. Settings Custom Modules Manager (Synced with window.VaultCustomModules)
      const cmListEl = document.getElementById('settings-saved-cm-list');
      const cmSubEl = document.getElementById('lbl-saved-cm-sub');
      const cmBadgeEl = document.getElementById('badge-saved-cm');
      const cmSelAllBtn = document.getElementById('btn-cm-settings-sel-all');
      const cmSelCountEl = document.getElementById('lbl-cm-settings-sel-count');
      const cmDelSelBtn = document.getElementById('btn-cm-settings-del-sel');
      const cmImpBtn = document.getElementById('btn-import-cm-settings');
      const cmImpInp = document.getElementById('inp-import-cm-html');
      const cmExpAllBtn = document.getElementById('btn-export-cm-settings');
      const cmExpSelBtn = document.getElementById('btn-export-selected-cm-settings');
      const selectedCmIds = new Set();

      function updateCmSelUi(total) {
        const hasItems = total > 0;
        const cnt = selectedCmIds.size;
        const tb = document.getElementById('toolbar-cm-sel');
        if (tb) tb.classList.toggle('is-disabled', !hasItems);
        if (cmSelCountEl) cmSelCountEl.textContent = cnt + ' selected';
        if (cmSelAllBtn) {
          cmSelAllBtn.disabled = !hasItems;
          cmSelAllBtn.textContent = (hasItems && cnt === total) ? 'Unselect All' : 'Select All';
        }
        if (cmDelSelBtn) cmDelSelBtn.disabled = !hasItems || cnt === 0;
        if (cmExpAllBtn) cmExpAllBtn.disabled = !hasItems;
        if (cmExpSelBtn) {
          cmExpSelBtn.textContent = 'Export Selected (' + cnt + ')';
          cmExpSelBtn.classList.toggle('hidden', cnt === 0);
          cmExpSelBtn.disabled = cnt === 0;
        }
      }

      function exportCmHtmlList(mods) {
        if (!Array.isArray(mods) || !mods.length) { toast('No custom modules to export'); return; }
        let exported = 0, lastName = '';
        mods.forEach(m => {
          const safeBase = String(m.name || 'custom_module').toLowerCase().replace(/[^a-z0-9_-]+/g, '_').replace(/^_+|_+$/g, '').slice(0, 36) || 'custom_module';
          if (m.kind === 'html' && m.pluginFile) {
            let htmlContent = '';
            if (hasBridge && typeof window.AndroidBridge.readHtmlPlugin === 'function') {
              try { htmlContent = window.AndroidBridge.readHtmlPlugin(m.pluginFile) || ''; } catch (_) {}
            }
            if (!htmlContent) return;
            if (hasBridge && typeof window.AndroidBridge.exportHtmlPluginFile === 'function') {
              try {
                const r = JSON.parse(window.AndroidBridge.exportHtmlPluginFile(safeBase, htmlContent) || '{}');
                if (r && r.ok) { exported++; lastName = r.name || (safeBase + '.html'); }
              } catch (_) {}
            } else {
              try {
                const blob = new Blob([htmlContent], { type: 'text/html' });
                const a = document.createElement('a');
                const __cvObjUrl = URL.createObjectURL(blob); a.href = __cvObjUrl; setTimeout(() => { try { URL.revokeObjectURL(__cvObjUrl); } catch (_) {} }, 10000);
                a.download = safeBase + '.html';
                a.click();
                exported++; lastName = safeBase + '.html';
              } catch (_) {}
            }
          } else {
            const jsonStr = window.VaultCustomModules && window.VaultCustomModules.exportJson ? window.VaultCustomModules.exportJson(m.id) : '';
            if (!jsonStr) return;
            if (hasBridge && typeof window.AndroidBridge.exportCustomModuleJsonFile === 'function') {
              try {
                const r = JSON.parse(window.AndroidBridge.exportCustomModuleJsonFile(safeBase, jsonStr) || '{}');
                if (r && r.ok) { exported++; lastName = r.name || (safeBase + '.json'); }
              } catch (_) {}
            } else {
              try {
                const blob = new Blob([jsonStr], { type: 'application/json' });
                const a = document.createElement('a');
                const __cvObjUrl = URL.createObjectURL(blob); a.href = __cvObjUrl; setTimeout(() => { try { URL.revokeObjectURL(__cvObjUrl); } catch (_) {} }, 10000);
                a.download = safeBase + '.json';
                a.click();
                exported++; lastName = safeBase + '.json';
              } catch (_) {}
            }
          }
        });
        if (exported === 1) toast('Exported → CustomModules/' + lastName);
        else if (exported > 1) toast('Exported ' + exported + ' custom modules → CustomModules/');
        else toast('Custom module source not found');
      }

      function renderSettingsCustomModules() {
        if (!cmListEl) return;
        const list = (window.VaultCustomModules && typeof window.VaultCustomModules.list === 'function') ? window.VaultCustomModules.list() : [];
        const validIds = new Set(list.map(m => m.id));
        Array.from(selectedCmIds).forEach(id => { if (!validIds.has(id)) selectedCmIds.delete(id); });
        if (cmSubEl) cmSubEl.textContent = list.length ? (list.length + ' custom module' + (list.length === 1 ? '' : 's') + ' installed · Select to export or remove') : 'No saved custom modules · Tap Import HTML / JSON below';
        if (cmBadgeEl) cmBadgeEl.textContent = list.length + ' MODULES';
        updateCmSelUi(list.length);
        if (!list.length) {
          cmListEl.innerHTML = '<div class="cap-row"><div class="cap-l"><span class="cap-name">No saved custom modules</span><span class="cap-sub">Import a .json FFmpeg template or .html module below or from Home.</span></div></div>';
          return;
        }
        cmListEl.innerHTML = list.map(m => {
          const chk = selectedCmIds.has(m.id) ? ' checked' : '';
          const escName = String(m.name || 'Custom Module').replace(/[&<>"]/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;'}[c]));
          const isHtmlMod = (m.kind === 'html' && !!m.pluginFile);
          const escFile = String(isHtmlMod ? m.pluginFile : ((m.outputExt || 'mp4').toUpperCase() + ' Template')).replace(/[&<>"]/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;'}[c]));
          const kindLabel = isHtmlMod ? 'Sandboxed Offline HTML' : 'JSON FFmpeg Module';
          return '<div class="cap-row" style="align-items:center; gap:8px; flex-wrap:wrap;">'
            + '<input type="checkbox" data-cm-set-chk="' + m.id + '"' + chk + ' style="accent-color:var(--crimson); width:15px; height:15px; flex-shrink:0;">'
            + '<div class="cap-l" style="flex:1; min-width:120px;">'
            + '<span class="cap-name">' + escName + '</span>'
            + '<span class="cap-sub">' + escFile + ' · ' + kindLabel + '</span>'
            + '</div>'
            + '<div style="display:flex; gap:5px; flex-shrink:0;">'
            + '<button type="button" class="btn-sm" data-cm-set-act="open" data-id="' + m.id + '" style="padding:4px 8px; font-size:10px;">Open</button>'
            + '<button type="button" class="btn-sm" data-cm-set-act="export" data-id="' + m.id + '" style="padding:4px 8px; font-size:10px;">Export</button>'
            + '<button type="button" class="btn-sm" data-cm-set-act="delete" data-id="' + m.id + '" style="padding:4px 8px; font-size:10px; border-color:rgba(219,10,64,0.45); color:#fda4af;">Del</button>'
            + '</div></div>';
        }).join('');
      }

      if (cmListEl) {
        cmListEl.addEventListener('change', (e) => {
          const chk = e.target.closest('[data-cm-set-chk]');
          if (!chk) return;
          const id = chk.getAttribute('data-cm-set-chk');
          if (chk.checked) selectedCmIds.add(id); else selectedCmIds.delete(id);
          const total = (window.VaultCustomModules && window.VaultCustomModules.list().length) || 0;
          updateCmSelUi(total);
        });
        cmListEl.addEventListener('click', (e) => {
          const btn = e.target.closest('[data-cm-set-act]');
          if (!btn || !window.VaultCustomModules) return;
          const act = btn.getAttribute('data-cm-set-act');
          const id = btn.getAttribute('data-id');
          const mod = window.VaultCustomModules.getById(id);
          if (!mod) return;
          if (act === 'open') {
            if (mod.kind === 'html' && mod.pluginFile) {
              if (hasBridge && typeof window.AndroidBridge.navigate === 'function') window.AndroidBridge.navigate('plugin:' + mod.pluginFile);
            } else {
              window.location.href = 'conversion_vault_t9_custom_module.html?mod=' + encodeURIComponent(mod.id);
            }
          } else if (act === 'export') {
            exportCmHtmlList([mod]);
          } else if (act === 'delete') {
            window.VaultCustomModules.remove(id);
            selectedCmIds.delete(id);
            renderSettingsCustomModules();
            refreshBackupCmCount();
            toast('Removed "' + mod.name + '"');
          }
        });
      }
      if (cmSelAllBtn) {
        cmSelAllBtn.addEventListener('click', (e) => {
          e.preventDefault(); e.stopImmediatePropagation();
          const list = (window.VaultCustomModules && window.VaultCustomModules.list()) || [];
          if (list.length > 0 && selectedCmIds.size === list.length) selectedCmIds.clear();
          else list.forEach(m => selectedCmIds.add(m.id));
          renderSettingsCustomModules();
        }, true);
      }
      if (cmDelSelBtn) {
        cmDelSelBtn.addEventListener('click', (e) => {
          e.preventDefault(); e.stopImmediatePropagation();
          if (!selectedCmIds.size || !window.VaultCustomModules) { toast('Select at least one module first'); return; }
          const r = window.VaultCustomModules.removeMany(Array.from(selectedCmIds));
          selectedCmIds.clear();
          renderSettingsCustomModules();
          refreshBackupCmCount();
          toast('Removed ' + (r.removed || 0) + ' custom module' + (r.removed === 1 ? '' : 's'));
        }, true);
      }
      if (cmImpBtn && cmImpInp) {
        cmImpBtn.addEventListener('click', (e) => {
          e.preventDefault(); e.stopImmediatePropagation();
          cmImpInp.value = ''; cmImpInp.click();
        }, true);
        cmImpInp.addEventListener('change', () => {
          const f = cmImpInp.files && cmImpInp.files[0];
          if (!f || !window.VaultCustomModules) return;
          const rd = new FileReader();
          rd.onload = () => {
            const r = (typeof window.VaultCustomModules.importAny === 'function')
              ? window.VaultCustomModules.importAny(f.name || 'custom_module', String(rd.result || ''))
              : window.VaultCustomModules.importHtml(f.name || 'custom_module.html', String(rd.result || ''));
            if (r && r.ok) {
              renderSettingsCustomModules();
              refreshBackupCmCount();
              const kindLbl = (r.kind === 'legacy' || (r.modules && r.modules[0] && r.modules[0].kind !== 'html')) ? 'JSON' : 'HTML';
              toast('Imported ' + kindLbl + ' module "' + (r.modules && r.modules[0] ? r.modules[0].name : f.name) + '" ✓');
            } else {
              toast((r && r.error) || 'Blocked unsafe custom module');
            }
          };
          rd.readAsText(f);
        });
      }
      if (cmExpAllBtn) {
        cmExpAllBtn.addEventListener('click', (e) => {
          e.preventDefault(); e.stopImmediatePropagation();
          const list = (window.VaultCustomModules && window.VaultCustomModules.list()) || [];
          exportCmHtmlList(list);
        }, true);
      }
      if (cmExpSelBtn) {
        cmExpSelBtn.addEventListener('click', (e) => {
          e.preventDefault(); e.stopImmediatePropagation();
          if (!selectedCmIds.size) { toast('Select at least one module first'); return; }
          const list = ((window.VaultCustomModules && window.VaultCustomModules.list()) || []).filter(m => selectedCmIds.has(m.id));
          exportCmHtmlList(list);
        }, true);
      }
      renderSettingsCustomModules();

      const bDedupeWfs = document.getElementById('btn-dedupe-workflows');
      if (bDedupeWfs) {
        bDedupeWfs.addEventListener('click', (e) => {
          e.preventDefault(); e.stopImmediatePropagation();
          if (window.VaultWorkflows) {
            const r = window.VaultWorkflows.dedupe();
            (r.removedIds || []).forEach(id => selectedWorkflowIds.delete(id));
            renderSettingsSavedWorkflows();
            refreshBackupCmCount();
            toast(r.removed > 0 ? ('Removed ' + r.removed + ' duplicate workflow' + (r.removed === 1 ? '' : 's') + ' ✓') : 'No duplicate workflows found');
            return;
          }
          const all = readAllWorkflowsRaw();
          const seen = new Set();
          let removed = 0;
          const kept = [];
          all.forEach(w => {
            if (!w || w.deleted) { kept.push(w); return; }
            const sig = [
              String(w.name || '').trim().toLowerCase(),
              w.video && w.video.presetId, w.video && w.video.outputDir,
              w.audio && w.audio.presetId, w.audio && w.audio.outputDir,
              w.image && w.image.presetId, w.image && w.image.outputDir
            ].join('|');
            if (seen.has(sig)) {
              removed++;
              selectedWorkflowIds.delete(String(w.id || ''));
            } else {
              seen.add(sig);
              kept.push(w);
            }
          });
          if (removed > 0) writeAllWorkflowsRaw(kept);
          renderSettingsSavedWorkflows();
          toast(removed > 0 ? ('Removed ' + removed + ' duplicate workflow' + (removed === 1 ? '' : 's') + ' ✓') : 'No duplicate workflows found');
        }, true);
      }

      function exportWfJsonFromSettings(items, baseName) {
        const list = Array.isArray(items) ? items : (items ? [items] : []);
        if (!list.length) { toast('No workflows to export'); return; }
        let exported = 0, lastName = '';
        list.forEach((wf, idx) => {
          const safeBase = String((wf && wf.name) || baseName || ('workflow_' + (idx + 1)))
            .replace(/[^a-zA-Z0-9._-]+/g, '_').replace(/^_+|_+$/g, '').slice(0, 48) || ('workflow_' + (idx + 1));
          const str = JSON.stringify(wf, null, 2);
          if (hasBridge && typeof window.AndroidBridge.exportWorkflowJson === 'function') {
            try {
              const res = JSON.parse(window.AndroidBridge.exportWorkflowJson(safeBase, str) || '{}');
              if (res && res.ok) { exported++; lastName = res.name || (safeBase + '.json'); return; }
            } catch (_) {}
          }
          try {
            const blob = new Blob([str], { type: 'application/json' });
            const a = document.createElement('a');
            const __cvObjUrl = URL.createObjectURL(blob); a.href = __cvObjUrl; setTimeout(() => { try { URL.revokeObjectURL(__cvObjUrl); } catch (_) {} }, 10000);
            a.download = safeBase + '.json';
            a.click();
            exported++; lastName = safeBase + '.json';
          } catch (_) {}
        });
        if (exported === 1) toast('Exported → Workflows/' + lastName);
        else if (exported > 1) toast('Exported ' + exported + ' workflows → Workflows/');
        else toast('Export failed');
      }

      const bExportAllWfs = document.getElementById('btn-export-workflows');
      if (bExportAllWfs) {
        bExportAllWfs.addEventListener('click', (e) => {
          e.preventDefault(); e.stopImmediatePropagation();
          if (!cachedSettingsWorkflows.length) { toast('No workflows to export'); return; }
          exportWfJsonFromSettings(cachedSettingsWorkflows, 'conversion_vault_workflows');
        }, true);
      }

      const bExportSelWfs = document.getElementById('btn-export-selected-workflows');
      if (bExportSelWfs) {
        bExportSelWfs.addEventListener('click', (e) => {
          e.preventDefault(); e.stopImmediatePropagation();
          const picked = cachedSettingsWorkflows.filter(w => selectedWorkflowIds.has(String(w.id || '')));
          if (!picked.length) { toast('Select at least 1 workflow to export'); return; }
          exportWfJsonFromSettings(picked, picked.length === 1 ? String(picked[0].name || 'workflow').replace(/[^a-zA-Z0-9_-]/g, '_') : 'conversion_vault_selected_workflows');
        }, true);
      }

      const bImpWfs = document.getElementById('btn-import-workflows');
      const inpImpWfs = document.getElementById('inp-import-workflows-file');
      if (bImpWfs && inpImpWfs) {
        bImpWfs.addEventListener('click', (e) => {
          e.preventDefault(); e.stopImmediatePropagation();
          inpImpWfs.value = '';
          inpImpWfs.click();
        }, true);
        inpImpWfs.addEventListener('change', () => {
          const file = inpImpWfs.files && inpImpWfs.files[0];
          if (!file) return;
          const reader = new FileReader();
          reader.onload = () => {
            try {
              const rawStr = String(reader.result || '');
              if (window.VaultWorkflows && typeof window.VaultWorkflows.importJson === 'function') {
                const wr = window.VaultWorkflows.importJson(rawStr);
                if (wr && wr.ok) {
                  renderSettingsSavedWorkflows();
                  refreshBackupCmCount();
                  toast('Imported ' + (wr.added || 1) + ' workflow' + ((wr.added || 1) === 1 ? '' : 's') + ' ✓');
                } else {
                  toast((wr && wr.error) || 'Invalid workflow JSON file');
                }
                return;
              }
              if (window.VaultJsonGuard) { const chk = window.VaultJsonGuard.validateJson(rawStr, 'workflow'); if (!chk.ok) { toast('🛡️ Blocked unsafe JSON: ' + chk.reason); return; } }
              const parsed = JSON.parse(rawStr);
              const items = Array.isArray(parsed) ? parsed : [parsed];
              const valid = items.filter(x => x && typeof x === 'object' && x.name && (x.video || x.audio || x.image));
              if (!valid.length) { toast('Invalid workflow JSON file'); return; }
              const all = readAllWorkflowsRaw();
              const existingIds = new Set(all.map(x => x.id));
              let added = 0;
              valid.forEach(v => {
                const id = (v.id && !existingIds.has(v.id)) ? v.id : ('wf_' + Date.now() + '_' + Math.random().toString(36).slice(2, 6));
                existingIds.add(id);
                all.unshift(Object.assign({}, v, { id: id, deleted: false, deletedAt: null, updatedAt: Date.now() }));
                added++;
              });
              writeAllWorkflowsRaw(all);
              renderSettingsSavedWorkflows();
              refreshBackupCmCount();
              toast('Imported ' + added + ' workflow' + (added === 1 ? '' : 's') + ' ✓');
            } catch (_) {
              toast('Could not parse workflow JSON');
            }
          };
          reader.readAsText(file);
        });
      }

      renderSettingsSavedWorkflows();

      const bDedupePresets = document.getElementById('btn-dedupe-presets');
      if (bDedupePresets) {
        bDedupePresets.addEventListener('click', (e) => {
          e.preventDefault(); e.stopImmediatePropagation();
          if (!window.VaultPresets || !window.VaultPresets.hasBridge()) return;
          const r = window.VaultPresets.dedupe();
          (r.removedIds || []).forEach(id => selectedPresetIds.delete(id));
          renderSettingsSavedPresets();
          if (typeof window.refreshCvGradeHandoffDropdowns === 'function') window.refreshCvGradeHandoffDropdowns();
          refreshBackupCmCount();
          toast(r.removed > 0 ? ('Removed ' + r.removed + ' duplicate preset' + (r.removed === 1 ? '' : 's') + ' ✓') : 'No duplicate presets found');
        }, true);
      }

      const bExportSelPresets = document.getElementById('btn-export-selected-presets');
      if (bExportSelPresets) {
        bExportSelPresets.addEventListener('click', (e) => {
          e.preventDefault(); e.stopImmediatePropagation();
          const ids = Array.from(selectedPresetIds);
          if (ids.length === 0) {
            toast('Select at least 1 preset to export');
            return;
          }
          if (hasBridge && typeof window.AndroidBridge.exportSelectedPresetsJson === 'function') {
            try {
              const res = JSON.parse(window.AndroidBridge.exportSelectedPresetsJson(JSON.stringify(ids)) || '{}');
              if (res && res.ok) {
                const cnt = Number(res.count) || ids.length;
                toast(cnt === 1 ? ('Exported → Presets/' + (res.name || 'preset.json')) : ('Exported ' + cnt + ' presets → Presets/'));
              } else {
                toast('Export failed: ' + (res.error || 'Unknown error'));
              }
            } catch (_) {
              toast('Export selected failed');
            }
          }
        }, true);
      }

      renderSettingsSavedPresets();
      window.addEventListener('pageshow', renderSettingsSavedPresets);
      document.addEventListener('visibilitychange', () => {
        if (!document.hidden) renderSettingsSavedPresets();
      });

      // Wire Import JSON button to import exported preset JSON directly into Room
      const bImportPresets = document.getElementById('btn-import-presets');
      const inpImportFile = document.getElementById('inp-import-presets-file');
      if (bImportPresets && inpImportFile) {
        bImportPresets.addEventListener('click', (e) => {
          e.preventDefault(); e.stopImmediatePropagation();
          inpImportFile.value = '';
          inpImportFile.click();
        }, true);
        inpImportFile.addEventListener('change', () => {
          const file = inpImportFile.files && inpImportFile.files[0];
          if (!file) return;
          const reader = new FileReader();
          reader.onload = () => {
            try {
              if (window.VaultJsonGuard) { const chk = window.VaultJsonGuard.validateJson(String(reader.result || ''), 'preset'); if (!chk.ok) { toast('🛡️ Blocked unsafe JSON: ' + chk.reason); return; } }
                const raw = JSON.parse(String(reader.result || '[]'));
              const arr = Array.isArray(raw) ? raw : (raw && Array.isArray(raw.presets) ? raw.presets : [raw]);
              let imported = 0;
              arr.forEach(p => {
                if (!p || !p.name) return;
                if (hasBridge && typeof window.AndroidBridge.savePreset === 'function') {
                  window.AndroidBridge.savePreset(JSON.stringify({
                    name: String(p.name),
                    category: String(p.category || 'Video'),
                    container: String(p.container || 'mp4'),
                    codec: String(p.codec || 'libx264'),
                    crfOrBitrate: String(p.crfOrBitrate || '18'),
                    audioCodec: String(p.audioCodec || 'aac'),
                    extraFlags: typeof p.extraFlags === 'string' ? p.extraFlags : JSON.stringify(p.extraFlags || {})
                  }));
                  imported++;
                }
              });
              renderSettingsSavedPresets();
              if (typeof window.refreshCvGradeHandoffDropdowns === 'function') window.refreshCvGradeHandoffDropdowns();
              refreshBackupCmCount();
              toast(imported > 0 ? ('Imported ' + imported + ' preset' + (imported === 1 ? '' : 's') + ' ✓') : 'No valid presets found in JSON');
            } catch (_) {
              toast('Invalid preset JSON file');
            }
          };
          reader.readAsText(file);
        });
      }
      if (bBench) bBench.addEventListener('click', (e) => {
        if (hasBridge) {
          e.preventDefault(); e.stopImmediatePropagation();
          const r = JSON.parse(window.AndroidBridge.runQuickBenchmark());
          toast(r.ok ? 'Benchmark: ' + Math.round(r.approxFps) + ' fps' : 'Benchmark failed');
        }
      }, true);

      // Persist Red Bull Dark/Light theme clicks across all 21 pages
      const tGrid = document.getElementById('theme-grid');
      if (tGrid) {
        tGrid.addEventListener('click', (e) => {
          const btn = e.target.closest('[data-set-theme]');
          if (!btn) return;
          const theme = btn.getAttribute('data-set-theme') || 'dark';
          document.documentElement.setAttribute('data-theme', theme);
          safeSet('cv_theme', theme);
          if (hasBridge && typeof window.AndroidBridge.saveSettings === 'function') {
            window.AndroidBridge.saveSettings(JSON.stringify({ theme }));
          }
        });
      }
    }

    if (page === 'conversion_vault_p8_playback_tester.html') {
      const bFm = document.getElementById('btn-gen-fm');
      const bOpenFm = document.getElementById('btn-open-fm');
      const openSamplesDir = () => {
        let baseRoot = '/storage/emulated/0/ConversionVault';
        try {
          const st = JSON.parse(window.AndroidBridge.getSettings() || '{}');
          if (st.defaultVaultFolder) baseRoot = st.defaultVaultFolder.replace(/\/$/, '');
        } catch (_) {}
        window.AndroidBridge.openFolder(baseRoot + '/Samples');
      };
      if (bFm) bFm.addEventListener('click', (e) => { if (hasBridge) { e.preventDefault(); e.stopImmediatePropagation(); openSamplesDir(); } }, true);
      if (bOpenFm) bOpenFm.addEventListener('click', (e) => { if (hasBridge) { e.preventDefault(); e.stopImmediatePropagation(); openSamplesDir(); } }, true);
    }

    // Wire all 8 Quick Tools
    if (page.startsWith('conversion_vault_t')) {
      const bPick = document.getElementById('btn-pick');
      if (bPick) bPick.addEventListener('click', (e) => {
        if (!hasBridge) return;
        e.preventDefault(); e.stopImmediatePropagation();
        window.AndroidBridge.pickFile();
      }, true);

      const TOOL_MOD_DIRS = {
        'conversion_vault_t1_metadata.html': 'Metadata_Modifier',
        'conversion_vault_t2_compressor.html': 'Target_Compressor',
        'conversion_vault_t4_inspector.html': 'Reports',
        'conversion_vault_t7_suggestor.html': 'Media Engine Conversion',
        'conversion_vault_t8_integrity.html': 'Integrity_Repair'
      };
      const bFm = document.getElementById('btn-fm');
      if (bFm) bFm.addEventListener('click', (e) => {
        if (!hasBridge) return;
        e.preventDefault(); e.stopImmediatePropagation();
        let targetDir = '';
        if (typeof window.getOutputDir === 'function') {
          try { targetDir = window.getOutputDir() || ''; } catch (_) {}
        }
        if (!targetDir) {
          let baseRoot = '/storage/emulated/0/ConversionVault';
          try {
            const st = JSON.parse(window.AndroidBridge.getSettings() || '{}');
            if (st.defaultVaultFolder) baseRoot = st.defaultVaultFolder.replace(/\/$/, '');
          } catch (_) {}
          const sub = TOOL_MOD_DIRS[page] || '';
          targetDir = sub ? (baseRoot + '/' + sub) : baseRoot;
        }
        window.AndroidBridge.openFolder(targetDir);
      }, true);

      const bSh = document.getElementById('btn-sh');
      if (bSh && page !== 'conversion_vault_t1_metadata.html' && page !== 'conversion_vault_t2_compressor.html') {
        bSh.addEventListener('click', (e) => {
          if (!hasBridge) return;
          e.preventDefault(); e.stopImmediatePropagation();
          const cmdEl = document.querySelector('.cmd-box, pre, code');
          const rawTxt = (cmdEl ? cmdEl.textContent : '').replace(/^\$\s*/, '').trim();
          if (!rawTxt || /^No /i.test(rawTxt)) { toast('Nothing to export yet'); return; }
          const scriptBody = buildTermuxScript(rawTxt);
          const res = JSON.parse(window.AndroidBridge.exportShellScript('vault_tool.sh', scriptBody));
          toast(res && res.ok ? ('Saved: ' + (res.path || '13_Terminal_Commands')) : 'Export failed');
        }, true);
      }

      const bRun = document.getElementById('btn-run');
      if (bRun && page === 'conversion_vault_t1_metadata.html') bRun.addEventListener('click', (e) => {
        if (!hasBridge) return;
        e.preventDefault(); e.stopImmediatePropagation();
        if (page === 'conversion_vault_t1_metadata.html') {
          const spec = typeof window.getMetadataJobSpec === 'function' ? window.getMetadataJobSpec() : null;
          if (!spec) { toast('Pick a file and choose a wipe or edit action'); return; }
          if (typeof window.autoBackupMetadataBeforeWipe === 'function') window.autoBackupMetadataBeforeWipe();
          const res = JSON.parse(window.AndroidBridge.enqueueJob(JSON.stringify(spec)));
          if (res && res.ok) {
            if (res.jobId) safeSet('cv_active_job_id', res.jobId);
            clearActiveSelection();
            navigateTo('conversion_vault_p4a_convert_single.html');
          } else {
            toast('Engine error: ' + ((res && res.error) || 'Failed to queue'));
          }
        } else if (false) {
          const files = getActiveFiles();
          if (!files.length) { toast('Pick a file first'); window.AndroidBridge.pickFile(); return; }
          const modMap = {
            'conversion_vault_t2_compressor.html': ['Target_Compressor', 'Video', 'mp4'],
            'conversion_vault_t3_audio.html': ['Audio_Extract_Mute', 'Audio', 'opus'],
            'conversion_vault_t5_trim_gif.html': ['Trim_GIF', 'Video', 'mp4'],
            'conversion_vault_t6_thumbnail.html': ['Thumbnail_Capturer', 'Image', 'png']
          };
          const [modName, defMedia, defExt] = modMap[page];
          const rawCmd = (document.getElementById('cmd-box')?.textContent || '').replace(/^\$\s*/, '').replace(/^ffmpeg\s+/, '').trim();
          // Extract output extension from last quoted or unquoted token
          const outMatch = rawCmd.match(/\.([a-zA-Z0-9]{2,5})["']?\s*$/);
          const ext = outMatch ? outMatch[1].toLowerCase() : defExt;
          const mediaType = ['opus','flac','mp3','m4a','wav','ac3','ogg'].includes(ext) ? 'Audio' : (['png','jpg','jpeg','webp','avif','gif'].includes(ext) ? 'Image' : defMedia);
          // Replace -i "..." with -i {INPUT} and trailing output token with {OUTPUT}
          let args = rawCmd
            .replace(/-i\s+"[^"]+"/, '-i {INPUT}')
            .replace(/-i\s+\S+/, '-i {INPUT}')
            .replace(/"[^"]+"\s*$/, '{OUTPUT}');
          if (!args.includes('{OUTPUT}')) args = args.replace(/\S+\s*$/, '{OUTPUT}');
          if (!args.includes('{INPUT}')) args = '-y -i {INPUT} -c copy {OUTPUT}';

          const activeDest = document.querySelector('#dest-pills .dest-pill.active')?.getAttribute('data-dest') || 'vault';
          const srcPath = files[0].path || '';
          const srcDir = srcPath.lastIndexOf('/') > 0 ? srcPath.substring(0, srcPath.lastIndexOf('/')) : '';
          const outDir = activeDest === 'source' ? srcDir : (activeDest === 'custom' ? (window.__customToolDir || '') : '');
          const inName = files[0].name || 'output';
          const baseName = inName.lastIndexOf('.') > 0 ? inName.substring(0, inName.lastIndexOf('.')) : inName;
          const probe = JSON.parse(safeGet('cv_last_probe', '{}') || '{}');

          const res = JSON.parse(window.AndroidBridge.enqueueJob(JSON.stringify({
            module: modName,
            mediaType: mediaType,
            inputPath: srcPath,
            outputDir: outDir,
            outputBaseName: baseName,
            outputExt: ext,
            durationMs: Math.round((probe.durationSec || 0) * 1000),
            commandArgs: args
          })));
          if (res && res.ok) {
            safeSet('cv_batch_job_ids', '[]');
            if (res.jobId) safeSet('cv_active_job_id', res.jobId);
            navigateTo('conversion_vault_p4a_convert_single.html');
          } else {
            toast('Engine error: ' + ((res && res.error) || 'Failed to queue'));
          }
        }
      }, true);

      // Stream Inspector (t4_inspector.html) handles its own deepInspectFile & exportReportJson

      if (page === 'conversion_vault_t8_integrity.html') {
        const bRepair = document.getElementById('btn-repair');
        if (bRepair) bRepair.addEventListener('click', (e) => {
          if (!hasBridge) return;
          e.preventDefault(); e.stopImmediatePropagation();
          const files = getActiveFiles();
          const f0 = files[0] || {};
          const rep = window.__cvLastIntegrityReport || {};
          const rawExt = String(f0.name || f0.path || '').split('.').pop().toLowerCase();
          const isAud = rep.mediaKind ? (rep.mediaKind === 'audio') : A_EXT.has(rawExt);
          const vCodec = String(rep.videoCodec || '').toLowerCase();
          const aCodec = String(rep.audioCodec || '').toLowerCase();
          const badCoverArt = isAud && (Number(rep.coverArtCount) || 0) > 0 && rep.coverArtValid === false;
          let outExt = 'mkv';
          let mapFlags = '-map 0:v:0? -map 0:a:0? -map 0:s?';
          if (isAud) {
            if (aCodec === 'mp3') outExt = 'mp3';
            else if (aCodec === 'flac') outExt = 'flac';
            else if (aCodec === 'opus') outExt = 'opus';
            else if (aCodec === 'vorbis') outExt = 'ogg';
            else if (aCodec === 'aac' || aCodec === 'alac') outExt = 'm4a';
            else if (aCodec.startsWith('pcm_')) outExt = 'wav';
            else outExt = ['mp3','flac','opus','m4a','wav','ogg'].includes(rawExt) ? rawExt : 'mka';
            mapFlags = badCoverArt ? '-vn -map 0:a:0' : '-map 0:a:0 -map 0:v?';
          } else {
            const mp4VidOk = !vCodec || ['h264','hevc','h265','mpeg4'].includes(vCodec);
            const mp4AudOk = !aCodec || ['aac','mp3','ac3','eac3','alac'].includes(aCodec);
            if (mp4VidOk && mp4AudOk && ['mp4','mov','m4v'].includes(rawExt) && !rep.signatureMismatch) {
              outExt = rawExt === 'mov' ? 'mov' : 'mp4';
            } else if (mp4VidOk && mp4AudOk && !['mkv','webm'].includes(rawExt)) {
              outExt = 'mp4';
            } else {
              outExt = 'mkv';
            }
          }
          const faststart = (outExt === 'mp4' || outExt === 'mov' || outExt === 'm4a') ? ' -movflags +faststart' : '';
          const cmd = '-y -fflags +genpts -err_detect ignore_err -i {INPUT} ' + mapFlags + ' -c copy -avoid_negative_ts make_zero' + faststart + ' {OUTPUT}';
          enqueueSimpleToolJob('Integrity_Repair', isAud ? 'Audio' : 'Video', outExt, cmd, 'repaired_output');
        }, true);

        const bSwRec = document.getElementById('btn-sw-recover');
        if (bSwRec) bSwRec.addEventListener('click', (e) => {
          if (!hasBridge) return;
          e.preventDefault(); e.stopImmediatePropagation();
          const files = getActiveFiles();
          const f0 = files[0] || {};
          const rep = window.__cvLastIntegrityReport || {};
          const rawExt = String(f0.name || f0.path || '').split('.').pop().toLowerCase();
          const isAud = rep.mediaKind ? (rep.mediaKind === 'audio') : A_EXT.has(rawExt);
          const vCodec = String(rep.videoCodec || '').toLowerCase();
          const aCodec = String(rep.audioCodec || '').toLowerCase();
          const vErrs = Number(rep.videoDecodeErrors) || 0;
          const aErrs = Number(rep.audioDecodeErrors) || 0;
          const aBps = Number(rep.audioBitrate) || 0;
          const aKbps = aBps > 0 ? Math.max(128, Math.min(320, Math.round(aBps / 1000))) : 192;
          const vBps = Number(rep.videoBitrate) || Math.max(0, (Number(rep.overallBitrate) || 0) - (aBps || 128000));
          const vKbps = vBps > 150000 ? Math.round(vBps / 1000) : 0;

          if (isAud) {
            const isLossless = ['flac','alac','wav'].includes(aCodec) || aCodec.startsWith('pcm_') || ['flac','wav','aiff'].includes(rawExt);
            let outExt = isLossless ? 'flac' : 'm4a';
            let encArgs = isLossless ? '-c:a flac' : ('-c:a aac -b:a ' + Math.max(192, aKbps) + 'k -movflags +faststart');
            if (!isLossless && aCodec === 'mp3') { outExt = 'mp3'; encArgs = '-c:a libmp3lame -b:a ' + Math.max(192, aKbps) + 'k'; }
            else if (!isLossless && aCodec === 'opus') { outExt = 'opus'; encArgs = '-c:a libopus -b:a ' + Math.max(128, Math.min(256, aKbps)) + 'k'; }
            const cmd = '-cv_sw_only -y -fflags +genpts+discardcorrupt -err_detect ignore_err -i {INPUT} -vn -map 0:a:0 ' + encArgs + ' {OUTPUT}';
            enqueueSimpleToolJob('Integrity_Repair', 'Audio', outExt, cmd, 'recovered_output');
          } else if (vErrs === 0 && aErrs > 0) {
            // Hybrid Recovery: Video stream is 100% intact -> copy video losslessly (-c:v copy) and only rebuild audio in CPU!
            const mp4VidOk = !vCodec || ['h264','hevc','h265','mpeg4'].includes(vCodec);
            const outExt = mp4VidOk ? 'mp4' : 'mkv';
            const faststart = outExt === 'mp4' ? ' -movflags +faststart' : '';
            const cmd = '-cv_sw_only -y -fflags +genpts+discardcorrupt -err_detect ignore_err -i {INPUT} -map 0:v:0? -map 0:a:0? -c:v copy -c:a aac -b:a ' + aKbps + 'k -af "aresample=async=1:first_pts=0"' + faststart + ' {OUTPUT}';
            enqueueSimpleToolJob('Integrity_Repair', 'Video', outExt, cmd, 'recovered_output');
          } else {
            // Video bitstream damaged -> high-quality VBV-constrained CRF 16 matching source bitrate/size; copy audio losslessly if audio has 0 errors!
            const vbvFlags = vKbps > 0
              ? ('-crf 16 -maxrate ' + Math.round(vKbps * 1.15) + 'k -bufsize ' + Math.round(vKbps * 2.0) + 'k')
              : '-crf 16';
            const audCanCopy = aErrs === 0 && (!aCodec || ['aac','mp3','ac3','eac3','alac'].includes(aCodec));
            const audArgs = audCanCopy
              ? '-c:a copy'
              : ('-c:a aac -b:a ' + aKbps + 'k -af "aresample=async=1:first_pts=0"');
            const cmd = '-cv_sw_only -y -fflags +genpts+discardcorrupt -err_detect ignore_err -i {INPUT} -map 0:v:0? -map 0:a:0? -c:v libx264 ' + vbvFlags + ' -preset fast -pix_fmt yuv420p -vf "scale=trunc(iw/2)*2:trunc(ih/2)*2" -fps_mode cfr ' + audArgs + ' -movflags +faststart {OUTPUT}';
            enqueueSimpleToolJob('Integrity_Repair', 'Video', 'mp4', cmd, 'recovered_output');
          }
        }, true);
      }
    }
  }

  document.addEventListener('DOMContentLoaded', () => {
    const page = currentPage();
    injectGlobalAnimations();
    applySavedTheme();
    (function disableGlobalTextSelection() {
      if (!document.getElementById('cv-no-select-css')) {
        const s = document.createElement('style');
        s.id = 'cv-no-select-css';
        s.textContent =
          '*, *::before, *::after { -webkit-user-select: none !important; user-select: none !important; -webkit-touch-callout: none !important; }' +
          'input, textarea { -webkit-user-select: text !important; user-select: text !important; -webkit-touch-callout: default !important; }';
        document.head.appendChild(s);
      }
      document.addEventListener('contextmenu', (e) => {
        const tag = e.target && e.target.tagName ? e.target.tagName.toUpperCase() : '';
        if (tag !== 'INPUT' && tag !== 'TEXTAREA') {
          e.preventDefault();
        }
      });
      document.addEventListener('selectstart', (e) => {
        const tag = e.target && e.target.tagName ? e.target.tagName.toUpperCase() : '';
        if (tag !== 'INPUT' && tag !== 'TEXTAREA') {
          e.preventDefault();
        }
      });
    })();
    // Universal Scroll-Lock & Focus Isolation for ALL Modals, Pop-ups, Sheets & OLED Overlays
    (function initGlobalOverlayScrollLock() {
      if (window.__cvOverlayLockInit) return;
      window.__cvOverlayLockInit = true;

      if (!document.getElementById('cv-overlay-lock-css')) {
        const st = document.createElement('style');
        st.id = 'cv-overlay-lock-css';
        st.textContent =
          'html.cv-scroll-locked, body.cv-scroll-locked { overflow: hidden !important; overscroll-behavior: none !important; }' +
          '.modal-backdrop, .info-pop-backdrop, .bak-sheet-backdrop, .vp-backdrop, .help-backdrop, .cm-modal-backdrop, #deep-codec-modal { overscroll-behavior: contain !important; touch-action: none; }' +
          '.modal-backdrop > *, .info-pop-backdrop > *, .bak-sheet-backdrop > *, .vp-backdrop > *, .help-backdrop > *, .cm-modal-backdrop > *, #deep-codec-modal > * { overscroll-behavior: contain; touch-action: pan-y; }' +
          '.oled-overlay, .cv-oled-overlay, .oled-overlay *, .cv-oled-overlay * { touch-action: none !important; overscroll-behavior: none !important; user-select: none !important; -webkit-user-select: none !important; }' +
          '.cv-oled-batt { display: inline-flex; align-items: center; justify-content: center; gap: 7px; padding: 5px 12px; border-radius: 999px; background: rgba(148,163,184,0.06); border: 1px solid rgba(148,163,184,0.14); font-family: var(--mono); font-size: 12px; font-weight: 700; font-variant-numeric: tabular-nums; letter-spacing: 0.04em; color: #94a3b8; line-height: 1; }' +
          '.cv-oled-batt.is-chg { color: #10b981; border-color: rgba(16,185,129,0.24); }' +
          '.cv-oled-batt.is-low { color: #d4a017; border-color: rgba(212,160,23,0.26); }' +
          '.cv-oled-batt svg { display: block; flex-shrink: 0; }' +
          '.cv-oled-wake-wrap { position: fixed; bottom: 30px; left: 50%; transform: translateX(-50%); display: flex; flex-direction: column; align-items: center; gap: 8px; pointer-events: none; }' +
          '.cv-oled-hold-track { width: 148px; height: 4px; border-radius: 999px; background: rgba(148,163,184,0.14); overflow: hidden; opacity: 0; transition: opacity 0.16s ease; }' +
          '.cv-oled-wake-wrap.is-holding .cv-oled-hold-track { opacity: 1; }' +
          '.cv-oled-hold-fill { width: 0%; height: 100%; border-radius: 999px; background: linear-gradient(90deg, #d4a017, #10b981); }' +
          '.cv-oled-wake-txt { font-family: var(--mono); font-size: 10.5px; letter-spacing: 0.09em; color: rgba(148,163,184,0.44); text-transform: uppercase; white-space: nowrap; font-variant-numeric: tabular-nums; }' +
          '.cv-oled-wake-wrap.is-holding .cv-oled-wake-txt { color: rgba(212,160,23,0.88); }';
        document.head.appendChild(st);
      }

      const OVERLAY_SEL = [
        '.oled-overlay',
        '.cv-oled-overlay',
        '.info-pop-backdrop',
        '.modal-backdrop',
        '.bak-sheet-backdrop',
        '.vp-backdrop',
        '.help-backdrop',
        '.cm-modal-backdrop',
        '#deep-codec-modal',
        '[role="dialog"]'
      ].join(', ');

      function getVisibleOverlays() {
        const nodes = document.querySelectorAll(OVERLAY_SEL);
        const vis = [];
        for (let i = 0; i < nodes.length; i++) {
          const el = nodes[i];
          if (el.classList.contains('hidden')) continue;
          const st = window.getComputedStyle(el);
          if (st.display !== 'none' && st.visibility !== 'hidden') vis.push(el);
        }
        return vis;
      }

      let isLocked = false;
      function syncScrollLock() {
        const vis = getVisibleOverlays();
        const shouldLock = vis.length > 0;
        if (shouldLock !== isLocked) {
          isLocked = shouldLock;
          document.documentElement.classList.toggle('cv-scroll-locked', shouldLock);
          document.body.classList.toggle('cv-scroll-locked', shouldLock);
        }
      }

      const mo = new MutationObserver(() => syncScrollLock());
      mo.observe(document.body, { childList: true, subtree: true, attributes: true, attributeFilter: ['class', 'style'] });
      syncScrollLock();

      let touchStartY = 0;
      document.addEventListener('touchstart', (e) => {
        if (e.touches && e.touches.length) touchStartY = e.touches[0].clientY;
      }, { passive: true, capture: true });

      function findScrollableAncestor(target, boundaryEl) {
        let cur = target;
        while (cur && cur !== boundaryEl && cur !== document.body && cur !== document.documentElement) {
          const cs = window.getComputedStyle(cur);
          const ovY = cs.overflowY;
          if ((ovY === 'auto' || ovY === 'scroll') && cur.scrollHeight > cur.clientHeight + 1) {
            return cur;
          }
          cur = cur.parentElement;
        }
        return null;
      }

      document.addEventListener('touchmove', (e) => {
        if (!isLocked) return;
        const vis = getVisibleOverlays();
        if (!vis.length) { syncScrollLock(); return; }
        const topOv = vis[vis.length - 1];
        // OLED overlay: completely block ALL scrolling/touchmove
        if (topOv.classList.contains('oled-overlay') || topOv.classList.contains('cv-oled-overlay')) {
          if (e.cancelable) e.preventDefault();
          return;
        }
        // Modal/Popup: block background scroll when touching backdrop OR hitting inner scroll boundaries
        if (!topOv.contains(e.target) || e.target === topOv) {
          if (e.cancelable) e.preventDefault();
          return;
        }
        const scroller = findScrollableAncestor(e.target, topOv);
        if (!scroller) {
          if (e.cancelable) e.preventDefault();
          return;
        }
        const curY = (e.touches && e.touches.length) ? e.touches[0].clientY : touchStartY;
        const dy = curY - touchStartY;
        const atTop = scroller.scrollTop <= 0;
        const atBottom = scroller.scrollTop + scroller.clientHeight >= scroller.scrollHeight - 1;
        if ((dy > 0 && atTop) || (dy < 0 && atBottom)) {
          if (e.cancelable) e.preventDefault();
        }
      }, { passive: false, capture: true });

      document.addEventListener('wheel', (e) => {
        if (!isLocked) return;
        const vis = getVisibleOverlays();
        if (!vis.length) return;
        const topOv = vis[vis.length - 1];
        if (topOv.classList.contains('oled-overlay') || topOv.classList.contains('cv-oled-overlay')) {
          e.preventDefault();
          return;
        }
        if (!topOv.contains(e.target) || e.target === topOv) {
          e.preventDefault();
          return;
        }
        const scroller = findScrollableAncestor(e.target, topOv);
        if (!scroller) e.preventDefault();
      }, { passive: false, capture: true });

      // Swallow phantom click/tap right after OLED hold-to-wake finishes so underlying Telemetry is never tapped
      document.addEventListener('click', (e) => {
        if (window.__cvOledJustClosedAt && (Date.now() - window.__cvOledJustClosedAt) < 420) {
          e.preventDefault();
          e.stopImmediatePropagation();
        }
      }, true);
    })();

    // Shared OLED Core: Symmetric Battery Widget + 2.5s Press-and-Hold Wake (with Pre-Wake Engine Refresh)
    window.VaultOledCore = (function() {
      function readBattery() {
        try {
          if (hasBridge && typeof window.AndroidBridge.getBatteryStatus === 'function') {
            const b = JSON.parse(window.AndroidBridge.getBatteryStatus() || '{}');
            if (typeof b.pct === 'number' && b.pct >= 0) return { pct: Math.max(0, Math.min(100, Math.round(b.pct))), charging: !!b.charging };
          }
        } catch (_) {}
        return null;
      }

      function renderBatteryInto(el) {
        if (!el) return;
        const b = readBattery();
        if (!b) { el.style.display = 'none'; return; }
        el.style.display = 'inline-flex';
        const pct = b.pct;
        const chg = b.charging;
        el.classList.toggle('is-chg', chg);
        el.classList.toggle('is-low', !chg && pct <= 20);
        const innerMax = 18;
        const fillW = Math.max(pct > 0 ? 1.5 : 0, (pct / 100) * innerMax).toFixed(2);
        const fillCol = chg ? '#10b981' : (pct <= 20 ? '#d4a017' : '#94a3b8');
        const strokeCol = chg ? 'rgba(16,185,129,0.65)' : (pct <= 20 ? 'rgba(212,160,23,0.65)' : 'rgba(148,163,184,0.55)');
        const boltSvg = chg
          ? '<svg width="10" height="12" viewBox="0 0 10 12" fill="#10b981" aria-hidden="true"><path d="M5.8 0L0.8 6.8H4.7L3.9 12L9.2 5.1H5.2L5.8 0Z"/></svg>'
          : '';
        el.innerHTML =
          '<svg width="26" height="13" viewBox="0 0 26 13" fill="none" aria-hidden="true">' +
            '<rect x="0.75" y="1" width="21.5" height="11" rx="2.5" stroke="' + strokeCol + '" stroke-width="1.4"/>' +
            '<rect x="2.5" y="2.75" width="' + fillW + '" height="7.5" rx="1.2" fill="' + fillCol + '"/>' +
            '<path d="M23.5 4.2V8.8C24.3 8.5 24.8 7.6 24.8 6.5C24.8 5.4 24.3 4.5 23.5 4.2Z" fill="' + strokeCol + '"/>' +
          '</svg>' +
          boltSvg +
          '<span>' + pct + '%</span>';
      }

      function createBatteryController(el) {
        let timer = null;
        return {
          start() {
            renderBatteryInto(el);
            if (timer) clearInterval(timer);
            timer = setInterval(() => renderBatteryInto(el), 30000);
          },
          stop() {
            if (timer) { clearInterval(timer); timer = null; }
          }
        };
      }

      function attachHoldToWake(overlayEl, wakeWrapEl, opts) {
        if (!overlayEl || overlayEl.__cvHoldWired) return;
        overlayEl.__cvHoldWired = true;
        const holdMs = (opts && opts.holdMs) || 2500;
        const preWakeMs = (opts && opts.preWakeMs) || 1900;
        const fillEl = wakeWrapEl ? wakeWrapEl.querySelector('.cv-oled-hold-fill') : null;
        const txtEl = wakeWrapEl ? wakeWrapEl.querySelector('.cv-oled-wake-txt') : null;
        const idleText = 'Hold 2.5s to wake';

        let rafId = null;
        let holding = false;
        let startTs = 0;
        let startX = 0;
        let startY = 0;
        let preWoke = false;

        function resetHold(completedWake) {
          const wasPreWoke = preWoke;
          holding = false;
          preWoke = false;
          if (rafId) { cancelAnimationFrame(rafId); rafId = null; }
          if (wakeWrapEl) wakeWrapEl.classList.remove('is-holding');
          if (fillEl) fillEl.style.width = '0%';
          if (txtEl) txtEl.textContent = idleText;
          if (wasPreWoke && !completedWake && !overlayEl.classList.contains('hidden')) {
            try { if (opts && typeof opts.onHoldCancel === 'function') opts.onHoldCancel(); } catch (_) {}
          }
        }

        function tick() {
          if (!holding) return;
          const elapsed = Date.now() - startTs;
          const frac = Math.max(0, Math.min(1, elapsed / holdMs));
          if (fillEl) fillEl.style.width = (frac * 100).toFixed(1) + '%';
          if (elapsed >= preWakeMs && !preWoke) {
            preWoke = true;
            if (txtEl) txtEl.textContent = 'Waking engine...';
            try { if (opts && typeof opts.onPreWake === 'function') opts.onPreWake(); } catch (_) {}
          } else if (!preWoke && txtEl) {
            const rem = Math.max(0.1, (holdMs - elapsed) / 1000).toFixed(1);
            txtEl.textContent = 'Hold to wake · ' + rem + 's';
          }
          if (elapsed >= holdMs) {
            resetHold(true);
            window.__cvOledJustClosedAt = Date.now();
            try { if (hasBridge && typeof window.AndroidBridge.haptic === 'function') window.AndroidBridge.haptic('light'); } catch (_) {}
            try { if (opts && typeof opts.onWake === 'function') opts.onWake(); } catch (_) {}
            return;
          }
          rafId = requestAnimationFrame(tick);
        }

        function onDown(x, y) {
          if (overlayEl.classList.contains('hidden')) return;
          holding = true;
          preWoke = false;
          startTs = Date.now();
          startX = x;
          startY = y;
          if (wakeWrapEl) wakeWrapEl.classList.add('is-holding');
          if (rafId) cancelAnimationFrame(rafId);
          rafId = requestAnimationFrame(tick);
        }

        function onMove(x, y) {
          if (!holding) return;
          if (Math.hypot(x - startX, y - startY) > 30) {
            resetHold();
          }
        }

        overlayEl.addEventListener('touchstart', (e) => {
          if (!e.touches || !e.touches.length) return;
          onDown(e.touches[0].clientX, e.touches[0].clientY);
        }, { passive: true });
        overlayEl.addEventListener('touchmove', (e) => {
          if (e.cancelable) e.preventDefault();
          if (e.touches && e.touches.length) onMove(e.touches[0].clientX, e.touches[0].clientY);
        }, { passive: false });
        overlayEl.addEventListener('touchend', () => resetHold(), { passive: true });
        overlayEl.addEventListener('touchcancel', () => resetHold(), { passive: true });

        overlayEl.addEventListener('mousedown', (e) => {
          if (e.button !== 0) return;
          onDown(e.clientX, e.clientY);
        });
        overlayEl.addEventListener('mousemove', (e) => {
          if (holding) onMove(e.clientX, e.clientY);
        });
        overlayEl.addEventListener('mouseup', () => resetHold());
        overlayEl.addEventListener('mouseleave', () => resetHold());
        overlayEl.addEventListener('click', (e) => { e.preventDefault(); e.stopPropagation(); });
        overlayEl.addEventListener('contextmenu', (e) => e.preventDefault());
      }

      return { createBatteryController, attachHoldToWake, renderBatteryInto };
    })();

    (function initToolOledAndWakeLock() {
      const OLED_TOOL_PAGES = new Set([
        'conversion_vault_t8_integrity.html',
        'conversion_vault_p8_playback_tester.html'
      ]);
      if (!OLED_TOOL_PAGES.has(page)) return;

      if (!document.getElementById('cv-tool-oled-css')) {
        const st = document.createElement('style');
        st.id = 'cv-tool-oled-css';
        st.textContent =
          '.cv-oled-btn{display:inline-flex;align-items:center;gap:4px;font-family:var(--mono);font-size:10px;font-weight:800;letter-spacing:0.04em;padding:5px 9px;border-radius:999px;background:var(--card);color:var(--text);border:1px solid var(--border-strong);cursor:pointer;white-space:nowrap;}' +
          '.cv-oled-btn:hover{border-color:var(--gold);color:var(--gold-text);}' +
          '.cv-oled-overlay{position:fixed;inset:0;z-index:9999;background:#000000;display:flex;flex-direction:column;align-items:center;justify-content:center;padding:24px;user-select:none;cursor:pointer;animation:cvOledFade 0.25s ease;}' +
          '@keyframes cvOledFade{from{opacity:0;}to{opacity:1;}}' +
          '@keyframes cvOledBreathe{0%,100%{opacity:0.78;}50%{opacity:1;}}' +
          '.cv-oled-stage{display:flex;flex-direction:column;align-items:center;gap:14px;transition:transform 3.6s cubic-bezier(0.22,1,0.36,1);will-change:transform;animation:cvOledBreathe 6.5s ease-in-out infinite;max-width:86vw;}' +
          '.cv-oled-ring-wrap{position:relative;width:204px;height:204px;display:flex;align-items:center;justify-content:center;}' +
          '.cv-oled-svg{width:204px;height:204px;transform:rotate(-90deg);}' +
          '.cv-oled-track{fill:none;stroke:#0c0f15;stroke-width:7;}' +
          '.cv-oled-arc{fill:none;stroke:url(#cvToolOledGrad);stroke-width:7;stroke-linecap:round;stroke-dasharray:578.05;stroke-dashoffset:578.05;transition:stroke-dashoffset 0.45s cubic-bezier(0.22,1,0.36,1),stroke 0.35s ease;}' +
          '.cv-oled-overlay.is-done .cv-oled-arc{stroke:#0d9468;}' +
          '.cv-oled-overlay.is-failed .cv-oled-arc{stroke:#b91c3c;}' +
          '.cv-oled-center{position:absolute;inset:0;display:flex;flex-direction:column;align-items:center;justify-content:center;text-align:center;}' +
          '.cv-oled-pct{font-family:var(--mono);font-size:42px;font-weight:700;line-height:1;letter-spacing:-0.04em;color:#cbd5e1;font-variant-numeric:tabular-nums;}' +
          '.cv-oled-overlay.is-done .cv-oled-pct{color:#10b981;}' +
          '.cv-oled-label{font-family:var(--mono);font-size:12px;font-weight:700;letter-spacing:0.14em;text-transform:uppercase;color:#d4a017;text-align:center;max-width:82vw;}' +
          '.cv-oled-overlay.is-done .cv-oled-label{color:#10b981;}' +
          '.cv-oled-overlay.is-failed .cv-oled-label{color:#db0a40;}';
        document.head.appendChild(st);
      }

      // Inject ☾ OLED button at the top header — HIDDEN by default until progress is actively running!
      const appBar = document.querySelector('.app-bar');
      if (appBar && !document.getElementById('btn-oled-focus')) {
        const btn = document.createElement('button');
        btn.type = 'button';
        btn.id = 'btn-oled-focus';
        btn.className = 'cv-oled-btn hidden';
        btn.setAttribute('aria-label', 'OLED Focus Mode');
        btn.textContent = '☾ OLED';
        const rightBadge = appBar.querySelector('.badge, .pill, #hdr-badge');
        if (rightBadge && rightBadge.parentNode === appBar) {
          const wrap = document.createElement('div');
          wrap.style.cssText = 'display:flex;align-items:center;gap:6px;flex-shrink:0;';
          appBar.insertBefore(wrap, rightBadge);
          wrap.appendChild(btn);
          wrap.appendChild(rightBadge);
        } else {
          appBar.appendChild(btn);
        }
      }

      if (!document.getElementById('cv-tool-oled-overlay')) {
        const ov = document.createElement('div');
        ov.id = 'cv-tool-oled-overlay';
        ov.className = 'cv-oled-overlay hidden';
        ov.setAttribute('role', 'dialog');
        ov.setAttribute('aria-modal', 'true');
        ov.innerHTML =
          '<div class="cv-oled-stage" id="cv-oled-stage">' +
            '<div class="cv-oled-ring-wrap">' +
              '<svg class="cv-oled-svg" viewBox="0 0 220 220" aria-hidden="true">' +
                '<defs><linearGradient id="cvToolOledGrad" x1="0%" y1="0%" x2="100%" y2="100%"><stop offset="0%" stop-color="#b91c3c"/><stop offset="100%" stop-color="#d4a017"/></linearGradient></defs>' +
                '<circle class="cv-oled-track" cx="110" cy="110" r="92"/>' +
                '<circle class="cv-oled-arc" id="cv-oled-arc" cx="110" cy="110" r="92"/>' +
              '</svg>' +
              '<div class="cv-oled-center"><div class="cv-oled-pct" id="cv-oled-pct">0%</div></div>' +
            '</div>' +
            '<div class="cv-oled-label" id="cv-oled-label">READY</div>' +
            '<div class="cv-oled-batt" id="cv-oled-batt"></div>' +
          '</div>' +
          '<div class="cv-oled-wake-wrap" id="cv-oled-wake-wrap">' +
            '<div class="cv-oled-hold-track"><div class="cv-oled-hold-fill"></div></div>' +
            '<div class="cv-oled-wake-txt">Hold 2.5s to wake</div>' +
          '</div>';
        document.body.appendChild(ov);
      }

      const OLED_CIRC = 578.05;
      const OLED_ORBIT = [[0,-42],[24,-22],[26,20],[0,46],[-24,22],[-26,-20]];
      let oledShiftTimer = null;
      let oledOrbitIdx = 0;
      const toolBattCtrl = window.VaultOledCore.createBatteryController(document.getElementById('cv-oled-batt'));

      const setWake = (on) => {
        try { if (hasBridge && typeof window.AndroidBridge.setKeepScreenAwake === 'function') window.AndroidBridge.setKeepScreenAwake(!!on); } catch (_) {}
      };
      const setOledBtnVisible = (visible) => {
        const b = document.getElementById('btn-oled-focus');
        if (b) b.classList.toggle('hidden', !visible);
      };

      const VaultOled = {
        update(pct, label, _detail, stateKind) {
          const ov = document.getElementById('cv-tool-oled-overlay');
          const arc = document.getElementById('cv-oled-arc');
          const pctEl = document.getElementById('cv-oled-pct');
          const lblEl = document.getElementById('cv-oled-label');
          if (!ov || !arc || !pctEl || !lblEl) return;
          const p = Math.max(0, Math.min(100, Math.round(Number(pct) || 0)));
          pctEl.textContent = p + '%';
          arc.style.strokeDashoffset = String(OLED_CIRC * (1 - p / 100));
          if (label) lblEl.textContent = String(label);
          ov.classList.toggle('is-done', stateKind === 'done');
          ov.classList.toggle('is-failed', stateKind === 'failed');
        },
        open() {
          const ov = document.getElementById('cv-tool-oled-overlay');
          const stg = document.getElementById('cv-oled-stage');
          if (!ov) return;
          window.__cvOledActive = true;
          ov.classList.remove('hidden');
          setWake(true);
          toolBattCtrl.start();
          try { if (hasBridge && window.AndroidBridge.setOledImmersive) window.AndroidBridge.setOledImmersive(true); } catch (_) {}
          if (oledShiftTimer) clearInterval(oledShiftTimer);
          const stepDrift = () => {
            if (!stg || ov.classList.contains('hidden')) return;
            const pt = OLED_ORBIT[oledOrbitIdx % OLED_ORBIT.length];
            oledOrbitIdx++;
            stg.style.transform = 'translate3d(' + pt[0] + 'px,' + pt[1] + 'px,0)';
          };
          setTimeout(stepDrift, 2500);
          oledShiftTimer = setInterval(stepDrift, 18000);
        },
        close() {
          const ov = document.getElementById('cv-tool-oled-overlay');
          const stg = document.getElementById('cv-oled-stage');
          window.__cvOledActive = false;
          toolBattCtrl.stop();
          if (ov && !ov.classList.contains('hidden')) {
            ov.classList.add('hidden');
            try { if (hasBridge && window.AndroidBridge.setOledImmersive) window.AndroidBridge.setOledImmersive(false); } catch (_) {}
          }
          if (stg) stg.style.transform = 'none';
          if (oledShiftTimer) { clearInterval(oledShiftTimer); oledShiftTimer = null; }
        }
      };
      window.VaultOled = VaultOled;

      document.getElementById('btn-oled-focus')?.addEventListener('click', (e) => {
        e.preventDefault(); e.stopPropagation();
        VaultOled.open();
      });
      window.VaultOledCore.attachHoldToWake(
        document.getElementById('cv-tool-oled-overlay'),
        document.getElementById('cv-oled-wake-wrap'),
        { holdMs: 2500, preWakeMs: 1900, onWake: () => VaultOled.close() }
      );
      window.addEventListener('pagehide', () => { VaultOled.close(); setWake(false); setOledBtnVisible(false); });

      if (page === 'conversion_vault_t8_integrity.html') {
        const origProg = window.onIntegrityProgress;
        window.onIntegrityProgress = function(p) {
          if (typeof origProg === 'function') origProg(p);
          setOledBtnVisible(true);
          if (p) VaultOled.update(p.pct || 0, p.stage || 'SCANNING INTEGRITY', p.detail || '', 'running');
        };
        const origRes = window.onIntegrityResult;
        window.onIntegrityResult = function(res) {
          if (typeof origRes === 'function') origRes(res);
          setOledBtnVisible(false);
          const v = (res && res.verdict) ? String(res.verdict).toUpperCase() : 'DONE';
          const sc = (res && typeof res.healthScore === 'number') ? (' · ' + res.healthScore + '/100') : '';
          VaultOled.update(100, v + sc, (res && res.summary) || '', v === 'HEALTHY' ? 'done' : 'failed');
        };
      } else if (page === 'conversion_vault_p8_playback_tester.html') {
        const origSProg = window.onSampleProgress;
        window.onSampleProgress = function(p) {
          if (typeof origSProg === 'function') origSProg(p);
          setOledBtnVisible(true);
          if (p) VaultOled.update(p.pct || 0, p.stage || 'GENERATING SAMPLE', p.detail || '', 'running');
        };
        const origSRes = window.onSampleGenerated;
        window.onSampleGenerated = function(res) {
          if (typeof origSRes === 'function') origSRes(res);
          setOledBtnVisible(false);
          const ok = !!(res && res.ok);
          VaultOled.update(100, ok ? 'SAMPLE READY' : 'GENERATION FAILED', (res && (res.name || res.error)) || '', ok ? 'done' : 'failed');
        };
      }
    })();
    window.onVaultHardwareUpdated = hydrateHardwareStrip;
    hydrateHardwareStrip();
    if (page === 'conversion_vault_p1_home.html' && hasBridge && typeof window.AndroidBridge.checkEngineHealth === 'function') {
      setTimeout(() => {
        try {
          const h = JSON.parse(window.AndroidBridge.checkEngineHealth());
          const pill = document.querySelector('.engine-pill');
          if (pill) {
            if (h.ok) {
              pill.innerHTML = '<span class="pulse-dot"></span> FFmpeg · FFprobe · Photo Engine Ready';
            } else {
              pill.style.color = 'var(--crimson)';
              pill.style.background = 'rgba(219,10,64,0.15)';
              pill.style.whiteSpace = 'normal'; pill.style.borderRadius = '8px'; pill.textContent = 'Engine Error: ' + (h.error || 'FFmpeg init failed').slice(0, 260);
            }
          }
        } catch (_) {}
      }, 150);
    }

    const TAB_ORDER = [
      'conversion_vault_p1_home.html',
      'conversion_vault_p5_queue_history.html',
      'conversion_vault_p7_presets.html',
      'conversion_vault_p9_workflows.html',
      'conversion_vault_p6_settings.html'
    ];
    const curTabIdx = TAB_ORDER.indexOf(page);

    // Apply directional entrance animation when arriving via swipe or tab switch
    try {
      const slideDir = sessionStorage.getItem('cv_tab_slide_dir');
      if (slideDir && curTabIdx !== -1) {
        sessionStorage.removeItem('cv_tab_slide_dir');
        const mainEl = document.querySelector('main.content');
        if (mainEl) mainEl.classList.add(slideDir === 'right' ? 'cv-enter-right' : 'cv-enter-left');
      }
    } catch (_) {}

    document.querySelectorAll('.bottom-nav .nav-item[data-nav]').forEach(btn => {
      btn.addEventListener('click', (e) => {
        const key = btn.getAttribute('data-nav');
        if (NAV_ROUTES[key]) {
          e.preventDefault();
          e.stopImmediatePropagation();
          const targetPage = NAV_ROUTES[key];
          const targetIdx = TAB_ORDER.indexOf(targetPage);
          if (targetPage === page) return;
          if (curTabIdx !== -1 && targetIdx !== -1 && targetIdx !== curTabIdx) {
            try { sessionStorage.setItem('cv_tab_slide_dir', targetIdx > curTabIdx ? 'right' : 'left'); } catch (_) {}
          }
          navigateTo(targetPage);
        }
      }, true);
    });

    // GPU-composited silky left/right swipe between the 4 main tabs (Home <-> Queue <-> Presets <-> Settings)
    if (curTabIdx !== -1) {
      let swStartX = 0, swStartY = 0, swActive = false, swLocked = false, swRaf = 0, swPendingShift = 0, swNavigating = false;
      const mainEl = document.querySelector('main.content');
      const applyShift = () => {
        swRaf = 0;
        if (!mainEl || !swLocked) return;
        mainEl.style.transform = 'translate3d(' + swPendingShift.toFixed(1) + 'px, 0, 0)';
      };

      document.addEventListener('touchstart', (e) => {
        if (swNavigating || !e.touches || e.touches.length !== 1) return;
        const tgt = e.target;
        if (tgt && tgt.closest && tgt.closest('input, select, textarea, .modal-backdrop, .modal-sheet, .confirm-card, .chip-row, .filter-row, .subfilter-row, .chip-wrap, .encyc-cats, .seg-tabs, .type-tabs, .f-chip, .sf-chip')) {
          swActive = false;
          return;
        }
        let curNode = tgt && tgt.nodeType === 1 ? tgt : (tgt ? tgt.parentElement : null);
        while (curNode && curNode !== document.body) {
          if (curNode.scrollWidth > curNode.clientWidth + 4) {
            const ox = window.getComputedStyle(curNode).overflowX;
            if (ox === 'auto' || ox === 'scroll') {
              swActive = false;
              return;
            }
          }
          curNode = curNode.parentElement;
        }
        swStartX = e.touches[0].clientX;
        swStartY = e.touches[0].clientY;
        swActive = true;
        swLocked = false;
      }, { passive: true });

      document.addEventListener('touchmove', (e) => {
        if (!swActive || swNavigating || !e.touches || e.touches.length !== 1) return;
        const dx = e.touches[0].clientX - swStartX;
        const dy = e.touches[0].clientY - swStartY;
        if (!swLocked) {
          if (Math.abs(dy) > 18 && Math.abs(dy) > Math.abs(dx)) {
            swActive = false;
            return;
          }
          if (Math.abs(dx) > 16 && Math.abs(dx) > Math.abs(dy) * 1.4) {
            swLocked = true;
            if (mainEl) {
              mainEl.style.willChange = 'transform, opacity';
              mainEl.style.transition = 'none';
            }
          }
        }
        if (swLocked && mainEl) {
          const canGoNext = dx < 0 && curTabIdx < TAB_ORDER.length - 1;
          const canGoPrev = dx > 0 && curTabIdx > 0;
          const damp = (canGoNext || canGoPrev) ? 0.34 : 0.09;
          swPendingShift = Math.max(-72, Math.min(72, dx * damp));
          if (!swRaf) swRaf = requestAnimationFrame(applyShift);
        }
      }, { passive: true });

      const resetSwipePos = () => {
        if (swRaf) { cancelAnimationFrame(swRaf); swRaf = 0; }
        if (mainEl) {
          mainEl.style.transition = 'transform 0.22s cubic-bezier(0.22, 1, 0.36, 1)';
          mainEl.style.transform = 'translate3d(0, 0, 0)';
          setTimeout(() => {
            if (mainEl && !swNavigating) {
              mainEl.style.willChange = '';
              mainEl.style.transform = '';
              mainEl.style.transition = '';
            }
          }, 230);
        }
      };

      const finishSwipe = (endX, endY) => {
        if (!swActive || swNavigating) return;
        swActive = false;
        const dx = endX - swStartX;
        const dy = endY - swStartY;
        const triggered = swLocked && Math.abs(dx) >= 56 && Math.abs(dx) > Math.abs(dy) * 1.35;
        if (triggered && dx < 0 && curTabIdx < TAB_ORDER.length - 1) {
          swNavigating = true;
          if (typeof window.cvHaptic === 'function') window.cvHaptic('tap');
          try { sessionStorage.setItem('cv_tab_slide_dir', 'right'); } catch (_) {}
          navigateTo(TAB_ORDER[curTabIdx + 1]);
          return;
        }
        if (triggered && dx > 0 && curTabIdx > 0) {
          swNavigating = true;
          if (typeof window.cvHaptic === 'function') window.cvHaptic('tap');
          try { sessionStorage.setItem('cv_tab_slide_dir', 'left'); } catch (_) {}
          navigateTo(TAB_ORDER[curTabIdx - 1]);
          return;
        }
        if (swLocked) resetSwipePos();
        swLocked = false;
      };

      document.addEventListener('touchend', (e) => {
        if (!e.changedTouches || !e.changedTouches.length) return;
        finishSwipe(e.changedTouches[0].clientX, e.changedTouches[0].clientY);
      }, { passive: true });
      document.addEventListener('touchcancel', () => {
        swActive = false;
        if (swLocked) resetSwipePos();
        swLocked = false;
      }, { passive: true });
    }

    document.querySelectorAll('.tool-card[data-tool]').forEach(card => {
      card.addEventListener('click', (e) => {
        const key = card.getAttribute('data-tool');
        if (TOOL_ROUTES[key]) {
          e.preventDefault();
          e.stopImmediatePropagation();
          if (key === 'converter') { clearStalePendingPreset(); if (typeof clearPendingWorkflow === 'function') clearPendingWorkflow(); }
          navigateTo(TOOL_ROUTES[key]);
        }
      }, true);
    });

    wirePage(page);
  });


  function stripPathsFromTermuxCommand(cmd) {
    const raw = String(cmd || '');
    if (!raw) return '';
    // Replace quoted full filesystem paths ("/storage/.../name.ext") with quoted basenames ("name.ext")
    // Preserve /dev/null and /tmp/cv_stab_XXXXXX.trf temp variables
    let out = raw.replace(/"((?:\/[^"\n]+)+\/([^"\/\n]+))"/g, function (full, fullPath, base) {
      if (fullPath === '/dev/null' || fullPath.startsWith('/tmp/') || fullPath.startsWith('/data/data/com.termux/')) return full;
      return '"' + base + '"';
    });
    // Also handle single-quoted LUT paths like file='/data/.../look.cube'
    out = out.replace(/file='((?:\/[^'\n]+)+\/([^'\/\n]+))'/g, function (full, fullPath, base) {
      return "file='" + base + "'";
    });
    // Handle unquoted /storage/... paths
    out = out.replace(/(^|\s)(\/(?:storage|sdcard|data\/user)\/[^\s"']+\/([^\s"'\/]+))/g, function (full, sp, fullPath, base) {
      return sp + base;
    });
    return out;
  }

  function openTerminalCommandSheet(opts) {
    const o = opts || {};
    const rawCmd = String(o.command || '').trim();
    if (!rawCmd) { toast('No command available yet'); return; }
    const defaultName = String(o.defaultName || 'vault_command')
      .replace(/\.[^/.]+$/, '')
      .replace(/[^a-zA-Z0-9._-]+/g, '_')
      .replace(/^_+|_+$/g, '') || 'vault_command';

    const existing = document.getElementById('cv-term-cmd-sheet');
    if (existing) existing.remove();

    const prevOverflow = document.body.style.overflow;
    document.body.style.overflow = 'hidden';

    const overlay = document.createElement('div');
    overlay.id = 'cv-term-cmd-sheet';
    overlay.className = 'modal-overlay';
    overlay.style.cssText = 'position:fixed;inset:0;z-index:99990;background:rgba(4,6,12,0.78);backdrop-filter:blur(8px);display:flex;align-items:flex-end;justify-content:center;padding:12px;touch-action:none;';

    const card = document.createElement('div');
    card.style.cssText = 'width:100%;max-width:520px;background:var(--surface, #111622);border:1px solid var(--border, rgba(255,255,255,0.12));border-top:2px solid var(--crimson, #db0a40);border-radius:16px;padding:16px;color:var(--text, #f8fafc);box-shadow:0 18px 48px rgba(0,0,0,0.65);display:flex;flex-direction:column;gap:12px;max-height:86vh;overflow-y:auto;overscroll-behavior:contain;touch-action:pan-y;';

    card.innerHTML = [
      '<div style="display:flex;align-items:center;justify-content:space-between;gap:8px;">',
      '  <div>',
      '    <div style="font-size:15px;font-weight:800;color:var(--text, #f8fafc);letter-spacing:0.01em;">Export Command &amp; .sh Script</div>',
      '    <div style="font-size:11px;color:var(--muted, #94a3b8);">Copy text or save .txt / .sh into 13_Terminal_Commands/</div>',
      '  </div>',
      '  <button type="button" id="cv-tc-close" style="background:var(--card-elev, rgba(255,255,255,0.06));border:1px solid var(--border, rgba(255,255,255,0.14));color:var(--text, #f8fafc);border-radius:9px;padding:6px 10px;font-size:12px;font-weight:700;cursor:pointer;">✕</button>',
      '</div>',
      '<div style="display:flex;gap:5px;background:var(--bg, #090d16);padding:4px;border-radius:10px;border:1px solid var(--border, rgba(255,255,255,0.1));">',
      '  <button type="button" id="cv-tc-with-path" style="flex:1;padding:8px 10px;border-radius:8px;border:1px solid transparent;font-size:11.5px;font-weight:800;cursor:pointer;">With Full Paths</button>',
      '  <button type="button" id="cv-tc-no-path" style="flex:1;padding:8px 10px;border-radius:8px;border:1px solid transparent;font-size:11.5px;font-weight:800;cursor:pointer;">Without Paths (Names Only)</button>',
      '</div>',
      '<pre id="cv-tc-preview" style="margin:0;padding:10px 12px;border-radius:10px;background:var(--bg, #070b12);border:1px solid var(--border, rgba(255,255,255,0.1));color:var(--text, #e2e8f0);font-family:var(--mono, monospace);font-size:11px;line-height:1.45;white-space:pre-wrap;word-break:break-all;max-height:160px;overflow-y:auto;"></pre>',
      '<div style="display:flex;flex-direction:column;gap:5px;">',
      '  <label for="cv-tc-name" style="font-size:11px;font-weight:700;color:var(--muted, #94a3b8);">File Name (saved in /ConversionVault/13_Terminal_Commands/)</label>',
      '  <input id="cv-tc-name" type="text" style="width:100%;box-sizing:border-box;padding:10px 12px;border-radius:9px;background:var(--bg, #090d16);border:1px solid var(--border, rgba(255,255,255,0.16));color:var(--text, #f8fafc);font-family:var(--mono, monospace);font-size:12.5px;font-weight:600;outline:none;" />',
      '</div>',
      '<div style="display:grid;grid-template-columns:1fr 1fr 1fr;gap:8px;">',
      '  <button type="button" id="cv-tc-copy" style="padding:11px 8px;border-radius:10px;border:1px solid var(--border, rgba(255,255,255,0.18));background:var(--card-elev, rgba(255,255,255,0.06));color:var(--text, #f8fafc);font-size:12px;font-weight:800;cursor:pointer;">Copy Text</button>',
      '  <button type="button" id="cv-tc-save-txt" style="padding:11px 8px;border-radius:10px;border:1px solid rgba(252,209,22,0.45);background:rgba(252,209,22,0.12);color:var(--gold-text, #fcd116);font-size:12px;font-weight:800;cursor:pointer;">Save .txt</button>',
      '  <button type="button" id="cv-tc-save-sh" style="padding:11px 8px;border-radius:10px;border:1px solid rgba(219,10,64,0.55);background:rgba(219,10,64,0.16);color:var(--crimson, #db0a40);font-size:12px;font-weight:800;cursor:pointer;">Save .sh</button>',
      '</div>'
    ].join('');

    overlay.appendChild(card);
    document.body.appendChild(overlay);

    let includePaths = (typeof o.initialIncludePaths === 'boolean') ? o.initialIncludePaths : true;
    const prevEl = card.querySelector('#cv-tc-preview');
    const nameInp = card.querySelector('#cv-tc-name');
    const btnWith = card.querySelector('#cv-tc-with-path');
    const btnNo = card.querySelector('#cv-tc-no-path');
    nameInp.value = defaultName;

    function getActiveCmd() {
      return includePaths ? rawCmd : stripPathsFromTermuxCommand(rawCmd);
    }
    function getActiveScript() {
      const baseScript = (typeof o.scriptBuilder === 'function')
        ? String(o.scriptBuilder(includePaths) || '')
        : ('#!/data/data/com.termux/files/usr/bin/bash\nset -e\n' + getActiveCmd() + '\n');
      return includePaths ? baseScript : stripPathsFromTermuxCommand(baseScript);
    }
    function syncUi() {
      prevEl.textContent = getActiveCmd();
      btnWith.style.background = includePaths ? 'rgba(219,10,64,0.18)' : 'transparent';
      btnWith.style.borderColor = includePaths ? 'rgba(219,10,64,0.55)' : 'transparent';
      btnWith.style.color = includePaths ? 'var(--crimson, #db0a40)' : 'var(--muted, #94a3b8)';
      btnNo.style.background = !includePaths ? 'rgba(219,10,64,0.18)' : 'transparent';
      btnNo.style.borderColor = !includePaths ? 'rgba(219,10,64,0.55)' : 'transparent';
      btnNo.style.color = !includePaths ? 'var(--crimson, #db0a40)' : 'var(--muted, #94a3b8)';
    }
    syncUi();

    const closeSheet = () => {
      try { overlay.remove(); } catch (_) {}
      document.body.style.overflow = prevOverflow || '';
    };
    card.querySelector('#cv-tc-close').addEventListener('click', closeSheet);
    overlay.addEventListener('click', (e) => { if (e.target === overlay) closeSheet(); });
    btnWith.addEventListener('click', () => { includePaths = true; syncUi(); });
    btnNo.addEventListener('click', () => { includePaths = false; syncUi(); });

    card.querySelector('#cv-tc-copy').addEventListener('click', () => {
      const txt = getActiveCmd();
      copyText(txt, includePaths ? 'Copied command (with paths) ✓' : 'Copied command (names only) ✓');
      closeSheet();
    });

    card.querySelector('#cv-tc-save-txt').addEventListener('click', () => {
      const fn = (nameInp.value || defaultName).trim() || defaultName;
      const txt = getActiveCmd();
      if (window.AndroidBridge && typeof window.AndroidBridge.exportTerminalCommandText === 'function') {
        const res = JSON.parse(window.AndroidBridge.exportTerminalCommandText(fn, txt) || '{}');
        toast(res.ok ? ('Saved → ' + (res.path || '13_Terminal_Commands/')) : ('Export failed: ' + (res.error || 'Error')));
      } else {
        copyText(txt, 'Copied command (.txt bridge unavailable)');
      }
      closeSheet();
    });

    card.querySelector('#cv-tc-save-sh').addEventListener('click', () => {
      const fn = (nameInp.value || defaultName).trim() || defaultName;
      const body = getActiveScript();
      if (window.AndroidBridge && typeof window.AndroidBridge.exportShellScript === 'function') {
        const res = JSON.parse(window.AndroidBridge.exportShellScript(fn, body) || '{}');
        toast(res.ok ? ('Saved → ' + (res.path || '13_Terminal_Commands/')) : ('Export failed: ' + (res.error || 'Error')));
      } else {
        copyText(body, 'Copied script (.sh bridge unavailable)');
      }
      closeSheet();
    });
  }

  (function bindGlobalExitBtn() {
    const attach = () => {
      const btn = document.getElementById('btn-home-exit-ram');
      if (!btn || btn.dataset.boundExit) return;
      btn.dataset.boundExit = '1';
      btn.addEventListener('click', (e) => {
        if (!window.AndroidBridge || typeof window.AndroidBridge.shutdownAndExitApp !== 'function') return;
        e.preventDefault(); e.stopImmediatePropagation();
        const busy = (typeof window.AndroidBridge.isEngineActive === 'function') && !!window.AndroidBridge.isEngineActive();
        if (busy && !window.confirm('A conversion is currently running or paused. Stop the engine and exit completely?')) return;
        window.AndroidBridge.shutdownAndExitApp();
      }, true);
    };
    if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', attach);
    else attach();
  })();

  window.VaultBridge = {
    isNative: hasBridge,
    navigateTo,
    copyText,
    escapeBashDoubleQuoted,
    buildTermuxCommand,
    buildTermuxScript,
    stripPathsFromTermuxCommand,
    openTerminalCommandSheet,
    resolveLogicalBackTarget,
    handleLogicalBack: () => performLogicalBack(currentPage()),
    raw: hasBridge ? window.AndroidBridge : null
  };

  function applyCvHintsPreference() {
    let v = '1';
    try {
      if (window.AndroidBridge && typeof window.AndroidBridge.getAppState === 'function') {
        const b = window.AndroidBridge.getAppState('cv_show_hints');
        if (b === '0' || b === '1') v = b;
        else {
          const lv = localStorage.getItem('cv_show_hints');
          if (lv === '0' || lv === '1') v = lv;
        }
      } else {
        const lv = localStorage.getItem('cv_show_hints');
        if (lv === '0' || lv === '1') v = lv;
      }
    } catch (_) {}
    if (document.body) document.body.classList.toggle('hide-hints', v === '0');
  }
  function fmtStorageSizeMB(mb) {
    const v = Math.max(0, Number(mb) || 0);
    if (v >= 1024) return (v / 1024).toFixed(2).replace(/\.?0+$/, '') + ' GB';
    if (v >= 100) return Math.round(v) + ' MB';
    return v.toFixed(1).replace(/\.0$/, '') + ' MB';
  }
  function checkStoragePreFlight(neededMB, targetPath) {
    const req = Math.max(50, Number(neededMB) || 50);
    let info = null;
    try {
      if (window.AndroidBridge && typeof window.AndroidBridge.getStorageInfo === 'function') {
        info = JSON.parse(window.AndroidBridge.getStorageInfo(String(targetPath || '')) || '{}');
      }
    } catch (_) {}
    if (!info || !info.ok || !(Number(info.freeMB) >= 0)) {
      return { ok: true, status: 'unknown', freeMB: -1, neededMB: req, deficitMB: 0, freeText: '—', needText: fmtStorageSizeMB(req) };
    }
    const freeMB = Number(info.freeMB);
    const deficitMB = Math.max(0, req - freeMB);
    const remainMB = Math.max(0, freeMB - req);
    let status = 'ok';
    if (freeMB < req) status = 'low';
    else if (remainMB < Math.max(250, req * 0.5)) status = 'tight';
    return {
      ok: status !== 'low',
      status: status,
      freeMB: freeMB,
      neededMB: req,
      deficitMB: deficitMB,
      remainMB: remainMB,
      freeText: fmtStorageSizeMB(freeMB),
      needText: fmtStorageSizeMB(req),
      deficitText: fmtStorageSizeMB(deficitMB),
      remainText: fmtStorageSizeMB(remainMB),
      path: info.path || ''
    };
  }
  function renderStoragePreFlight(el, neededMB, targetPath, opts) {
    if (!el) return checkStoragePreFlight(neededMB, targetPath);
    const res = checkStoragePreFlight(neededMB, targetPath);
    const o = opts || {};
    const isBatch = !!o.isBatch;
    const countLabel = o.fileCount ? (' for ' + o.fileCount + ' files') : '';
    const extraNote = o.extraNote ? (' · ' + o.extraNote) : '';
    el.classList.remove('is-ok', 'is-tight', 'is-low');
    if (res.status === 'unknown') {
      el.classList.add('is-ok');
      el.innerHTML =
        '<div class="sp-main">' +
          '<div class="sp-title">Storage Pre-Flight Check</div>' +
          '<div class="sp-sub">Est. needed: ~' + res.needText + countLabel + extraNote + ' · Checked live on start</div>' +
        '</div>' +
        '<span class="sp-pill">AUTO</span>';
      return res;
    }
    if (res.status === 'low') {
      el.classList.add('is-low');
      const hint = isBatch
        ? 'Free up ~' + res.deficitText + ' — files that do not fit will stop with a storage warning'
        : 'Free up at least ~' + res.deficitText + ' before converting (file will stop if disk is full)';
      el.innerHTML =
        '<div class="sp-main">' +
          '<div class="sp-title">⚠ Not Enough Storage Space</div>' +
          '<div class="sp-sub">Need ~' + res.needText + countLabel + ' · Only ' + res.freeText + ' free' + extraNote + ' — ' + hint + '</div>' +
        '</div>' +
        '<span class="sp-pill">LOW</span>';
    } else if (res.status === 'tight') {
      el.classList.add('is-tight');
      el.innerHTML =
        '<div class="sp-main">' +
          '<div class="sp-title">Storage Space Tight</div>' +
          '<div class="sp-sub">Need ~' + res.needText + countLabel + ' · ' + res.freeText + ' free (~' + res.remainText + ' left after)' + extraNote + '</div>' +
        '</div>' +
        '<span class="sp-pill">TIGHT</span>';
    } else {
      el.classList.add('is-ok');
      el.innerHTML =
        '<div class="sp-main">' +
          '<div class="sp-title">Storage Check Passed</div>' +
          '<div class="sp-sub">Need ~' + res.needText + countLabel + ' · ' + res.freeText + ' free' + extraNote + '</div>' +
        '</div>' +
        '<span class="sp-pill">OK ✓</span>';
    }
    return res;
  }
  if (window.VaultBridge) {
    window.VaultBridge.checkStoragePreFlight = checkStoragePreFlight;
    window.VaultBridge.renderStoragePreFlight = renderStoragePreFlight;
  }
  window.applyCvHintsPreference = applyCvHintsPreference;
  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', applyCvHintsPreference);
  } else {
    applyCvHintsPreference();
  }
  window.addEventListener('pageshow', applyCvHintsPreference);
})();
