/*
 * Conversion Vault — Pure Color Science & LUT Math Module (grade_math.js)
 * Extracted verbatim from conversion_vault_grade_studio.html with zero behavior change.
 * Pure functions only (zero DOM/UI dependencies) so Node.js can unit-test every curve directly.
 */
(function (root) {
  'use strict';

function parseCube(text) {
  if (!text) return null;
  let cubeText = String(text);
  if (cubeText.trim().startsWith('{')) {
    try {
      const obj = JSON.parse(cubeText);
      cubeText = (obj && typeof obj.cube === 'string') ? obj.cube : '';
    } catch (_) { return null; }
  }
  if (!cubeText) return null;
  const lines = cubeText.split(/\r?\n/);
  let size = 0; const data = [];
  let domainMin = [0, 0, 0], domainMax = [1, 1, 1];
  for (let i = 0; i < lines.length; i++) {
    const line = lines[i].trim();
    if (!line || line[0] === '#') continue;
    if (/^LUT_3D_SIZE\s+/i.test(line)) { size = parseInt(line.split(/\s+/)[1], 10) || 0; continue; }
    if (/^DOMAIN_MIN\s+/i.test(line)) {
      const dp = line.split(/\s+/).slice(1).map(Number);
      if (dp.length >= 3 && dp.every(Number.isFinite)) domainMin = [dp[0], dp[1], dp[2]];
      continue;
    }
    if (/^DOMAIN_MAX\s+/i.test(line)) {
      const dp = line.split(/\s+/).slice(1).map(Number);
      if (dp.length >= 3 && dp.every(Number.isFinite)) domainMax = [dp[0], dp[1], dp[2]];
      continue;
    }
    if (/^[A-Za-z_]/.test(line)) continue;
    const p = line.split(/\s+/);
    if (p.length >= 3) {
      const r = parseFloat(p[0]), g = parseFloat(p[1]), b = parseFloat(p[2]);
      if (Number.isFinite(r) && Number.isFinite(g) && Number.isFinite(b)) {
        data.push(Math.max(0, Math.min(1, r)), Math.max(0, Math.min(1, g)), Math.max(0, Math.min(1, b)));
      }
    }
  }
  if (size < 2 || size > 65 || data.length < size * size * size * 3) return null;
  let maxRgb = 0;
  const step = Math.max(3, Math.floor(data.length / 96) * 3);
  for (let i = 0; i < data.length; i += step) {
    if (data[i] > maxRgb) maxRgb = data[i];
    if (data[i + 1] > maxRgb) maxRgb = data[i + 1];
    if (data[i + 2] > maxRgb) maxRgb = data[i + 2];
    if (maxRgb > 0.02) break;
  }
  if (maxRgb <= 0.02) return null; // Reject corrupted all-black LUT
  return { size: size, data: new Float32Array(data), domainMin: domainMin, domainMax: domainMax };
}

function wheelToRgb(wx, wy, strength) {
  // Pro DaVinci-style non-linear response curve (dist^1.8): surgical precision near center, smooth ramp at edge
  const ang = Math.atan2(-wy, wx);
  const rawMag = Math.min(1, Math.hypot(wx, wy));
  const mag = Math.pow(rawMag, 1.8) * strength;
  return [
    Math.cos(ang) * mag,
    Math.cos(ang - 2.0943951) * mag,
    Math.cos(ang + 2.0943951) * mag
  ];
}
function hueToRgb(deg) {
  const h = (((deg % 360) + 360) % 360) / 60;
  const x = 1 - Math.abs((h % 2) - 1);
  if (h < 1) return [1, x, 0];
  if (h < 2) return [x, 1, 0];
  if (h < 3) return [0, 1, x];
  if (h < 4) return [0, x, 1];
  if (h < 5) return [x, 0, 1];
  return [1, 0, x];
}
function rgbToHsl(r, g, b) {
  const mx = Math.max(r, g, b), mn = Math.min(r, g, b), d = mx - mn, l = (mx + mn) * 0.5;
  let h = 0, s = 0;
  if (d > 1e-6) {
    s = l > 0.5 ? d / (2 - mx - mn) : d / (mx + mn);
    if (mx === r) h = ((g - b) / d + (g < b ? 6 : 0)) * 60;
    else if (mx === g) h = ((b - r) / d + 2) * 60;
    else h = ((r - g) / d + 4) * 60;
  }
  return [h, s, l];
}
function hslToRgb(h, s, l) {
  if (s <= 1e-6) return [l, l, l];
  const q = l < 0.5 ? l * (1 + s) : l + s - l * s;
  const p = 2 * l - q;
  const hk = (((h % 360) + 360) % 360) / 360;
  function tc(t) {
    if (t < 0) t += 1; if (t > 1) t -= 1;
    if (t < 1/6) return p + (q - p) * 6 * t;
    if (t < 0.5) return q;
    if (t < 2/3) return p + (q - p) * (2/3 - t) * 6;
    return p;
  }
  return [tc(hk + 1/3), tc(hk), tc(hk - 1/3)];
}
function sampleCurve(lutArr, v) {
  const clamped = v <= 0 ? 0 : (v >= 1 ? 1 : v);
  const f = clamped * 255, i0 = f | 0, i1 = i0 < 255 ? i0 + 1 : 255;
  return lutArr[i0] + (lutArr[i1] - lutArr[i0]) * (f - i0);
}

const CAM_PROFILES = [
  { id: 'rec709',     name: 'Rec.709 / Standard Phone (Default)', tag: 'STD' },
  { id: 'apple_log',  name: 'Apple Log (iPhone 15/16 Pro)',       tag: 'LOG' },
  { id: 'sony_slog3', name: 'Sony S-Log3 / S-Gamut3.Cine',        tag: 'LOG' },
  { id: 'sony_slog2', name: 'Sony S-Log2 / S-Gamut',              tag: 'LOG' },
  { id: 'arri_logc3', name: 'ARRI LogC3 (EI 800) / Wide Gamut',   tag: 'LOG' },
  { id: 'red_log3g10',name: 'RED Log3G10 / REDWideGamutRGB',      tag: 'LOG' },
  { id: 'dji_dlogm',  name: 'DJI D-Log M / Flat',                 tag: 'LOG' },
  { id: 'canon_clog3',name: 'Canon C-Log3 / Cinema Gamut',        tag: 'LOG' },
  { id: 'hlg_bt2100', name: 'HLG / HDR (BT.2100)',                tag: 'HDR' }
];

// Official Blackmagic Design DaVinci Intermediate OETF Constants
const DI_A = 0.0075, DI_B = 7.0, DI_C = 0.07329248, DI_M = 10.44426855;
const DI_LIN_CUT = 0.00262409, DI_LOG_CUT = 0.02740668;
function linToDI(x) {
  return x <= DI_LIN_CUT ? x * DI_M : (Math.log2(Math.max(1e-7, x + DI_A)) + DI_B) * DI_C;
}
function diToLin(v) {
  return v <= DI_LOG_CUT ? v / DI_M : Math.pow(2.0, v / DI_C - DI_B) - DI_A;
}

// Exact Rec.709 <-> DaVinci Wide Gamut (D65) Linear Matrices (derived from official BMD XYZ matrices)
// M_709_TO_DWG = XYZ_to_DWG * Rec709_to_XYZ
function rec709ToDwg(r, g, b) {
  return [
     0.5628570 * r +  0.3235091 * g +  0.1136887 * b,
     0.0777671 * r +  0.7495601 * g +  0.1726266 * b,
     0.0646795 * r +  0.1919942 * g +  0.7431538 * b
  ];
}
function dwgToRec709(r, g, b) {
  return [
     1.8983131 * r + -0.7920503 * g + -0.1064218 * b,
    -0.1689529 * r +  1.4890102 * g + -0.3200343 * b,
    -0.1215683 * r + -0.3157516 * g +  1.4375599 * b
  ];
}
// Exact Official CIE-1931 Derived Camera Gamut -> DaVinci Wide Gamut (D65) Matrices (white_err < 1e-15)
function rec2020ToDwg(r, g, b) {
  return [
     0.8921121 * r +  0.0243692 * g +  0.0835187 * b,
     0.0326166 * r +  0.7861375 * g +  0.1812459 * b,
     0.0699771 * r +  0.1047495 * g +  0.8252735 * b
  ];
}
function sgamut3CineToDwg(r, g, b) {
  return [
     0.8527872 * r +  0.1324758 * g +  0.0147370 * b,
    -0.0149812 * r +  0.9870290 * g +  0.0279522 * b,
     0.0379078 * r +  0.0916789 * g +  0.8704133 * b
  ];
}
function sgamutToDwg(r, g, b) {
  return [
     0.9966500 * r + -0.0267395 * g +  0.0300895 * b,
     0.0089620 * r +  0.9253006 * g +  0.0657374 * b,
     0.0680204 * r +  0.0977049 * g +  0.8342747 * b
  ];
}
function awg3ToDwg(r, g, b) {
  return [
     0.8850585 * r +  0.1035938 * g +  0.0113477 * b,
     0.0692266 * r +  0.9194315 * g +  0.0113419 * b,
     0.0753685 * r +  0.0527960 * g +  0.8718356 * b
  ];
}
function awg4ToDwg(r, g, b) {
  return [
     0.9973959 * r + -0.0231650 * g +  0.0257691 * b,
    -0.0091831 * r +  0.9176320 * g +  0.0915510 * b,
     0.0734880 * r +  0.0937048 * g +  0.8328072 * b
  ];
}
function rwgToDwg(r, g, b) {
  return [
     1.0461835 * r + -0.0821753 * g +  0.0359918 * b,
     0.0029988 * r +  0.9622815 * g +  0.0347197 * b,
     0.0183013 * r + -0.1680208 * g +  1.1497194 * b
  ];
}
function canonCgToDwg(r, g, b) {
  return [
     1.0138952 * r + -0.0133437 * g + -0.0005515 * b,
    -0.0076473 * r +  0.9866418 * g +  0.0210055 * b,
     0.0675813 * r + -0.0767386 * g +  1.0091572 * b
  ];
}
function djiDGamutToDwg(r, g, b) {
  return [
     0.9060880 * r +  0.0776484 * g +  0.0162636 * b,
     0.0496194 * r +  0.9128872 * g +  0.0374934 * b,
     0.0590181 * r +  0.0380110 * g +  0.9029709 * b
  ];
}

// Fast sRGB / Rec.709 Display EOTF <-> OETF
function srgbToLin(c) {
  return c <= 0.04045 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4);
}
function linToSrgb(c) {
  if (c <= 0) return 0;
  return c <= 0.0031308 ? c * 12.92 : 1.055 * Math.pow(c, 1 / 2.4) - 0.055;
}

// Camera Log -> Scene-Linear Decoders (official piecewise EOTFs)
function decodeAppleLog(v) {
  // Official Apple Log Profile White Paper EOTF (c=47.28711236, R0=-0.05641088, Pt=0.20855275, beta=0.00964052, gamma=0.08550479, delta=0.69336945)
  if (v <= 0.0) return 0.0;
  if (v < 0.20855275) return Math.max(0.0, Math.sqrt(v / 47.28711236) - 0.05641088);
  return Math.max(0.0, Math.pow(2.0, (v - 0.69336945) / 0.08550479) - 0.00964052);
}
function decodeSLog3(v) {
  const lin = v >= 171.2102946929 / 1023.0
    ? Math.pow(10.0, (v * 1023.0 - 420.0) / 261.5) * (0.18 + 0.01) - 0.01
    : (v * 1023.0 - 95.0) * 0.01125 / (171.2102946929 - 95.0);
  return Math.max(0.0, lin);
}
function decodeSLog2(v) {
  // Official Sony S-Log2 Technical Summary EOTF (normalized full-range [0,1]; 18% grey = 0.32345 -> 0.1800)
  if (v < 0.030001222851889303) {
    return Math.max(0.0, ((v - 0.030001222851889303) / 3.53881278538813) * 0.9);
  }
  return Math.max(0.0, (Math.pow(10.0, (v - 0.616596 - 0.03) / 0.432699) - 0.037584) * (219.0 / 155.0) * 0.9);
}
function decodeLogC3(v) {
  const lin = v > 0.1496582
    ? (Math.pow(10.0, (v - 0.385537) / 0.2471896) - 0.052272) / 5.555556
    : (v - 0.092809) / 5.367655;
  return Math.max(0.0, lin);
}
function decodeLogC4(v) {
  // Official ARRI LogC4 EOTF (ALEXA 35)
  const a = (Math.pow(2.0, 18.0) - 16.0) / 117.45;
  const b = (1023.0 - 95.0) / 1023.0;
  const c = 95.0 / 1023.0;
  const s = (7.0 * Math.log(2.0) * Math.pow(2.0, 7.0 - 14.0 * c / b)) / (a * b);
  const t = (Math.pow(2.0, 14.0 * (-c / b) + 6.0) - 64.0) / a;
  const lin = v >= 0.0 ? (Math.pow(2.0, 14.0 * ((v - c) / b) + 6.0) - 64.0) / a : v * s + t;
  return Math.max(0.0, lin);
}
function decodeRedLog3G10(v) {
  const a = 0.224282, b = 155.975327, c = 0.01;
  const lin = v < 0 ? (v / (a * b)) - c : (Math.pow(10.0, v / a) - 1.0) / b - c;
  return Math.max(0.0, lin);
}
function decodeCLog3(v) {
  if (v < 0.097465473) return Math.max(0.0, -(Math.pow(10.0, (0.12783901 - v) / 0.36726845) - 1.0) / 14.98325);
  if (v <= 0.15277891) return Math.max(0.0, (v - 0.12512219) / 1.9754798);
  return Math.max(0.0, (Math.pow(10.0, (v - 0.12240537) / 0.36726845) - 1.0) / 14.98325);
}
function decodeDLogM(v) {
  // DJI D-Log M quasi-log decode anchored at 18% grey ~ 0.39
  return v <= 0.07 ? Math.max(0, v * 0.12) : Math.pow(2.0, (v - 0.39) * 11.5) * 0.18;
}
function decodeHLG(v) {
  const a = 0.17883277, b = 0.28466892, c = 0.55991073;
  return v <= 0.5 ? (v * v) / 3.0 : (Math.exp((v - c) / a) + b) / 12.0;
}

// ACES Reference Gamut Compression (Stage 1: tames out-of-gamut LEDs / neons without touching in-gamut colors)
function applyAcesRgc(r, g, b, amt) {
  const ach = Math.max(r, g, b);
  if (ach <= 1e-5) return [r, g, b];
  const dr = (ach - r) / ach, dg = (ach - g) / ach, db = (ach - b) / ach;
  const th = 0.815, lim = 1.147;
  function comp(d) {
    if (d <= th) return d;
    const s = (lim - th) / Math.pow(Math.max(1e-4, Math.pow(1.0 / (lim - th), 1.2) - 1.0), 1.0 / 1.2);
    const x = (d - th) / Math.max(1e-4, s);
    return th + s * (x / Math.pow(1.0 + Math.pow(x, 1.2), 1.0 / 1.2));
  }
  const cr = ach - comp(dr) * ach;
  const cg = ach - comp(dg) * ach;
  const cb = ach - comp(db) * ach;
  return [r + (cr - r) * amt, g + (cg - g) * amt, b + (cb - b) * amt];
}

// Luminance-Anchored Hue-Preserving Filmic DRT (OpenDRT / DaVinci Tone Mapping style)
// Anchors 18% scene-linear grey to exact 0.1800 display-linear (46.1% sRGB), deep filmic toe,
// and smooth path-to-white highlight desaturation with zero hue skew.
const DRT_P = 1.18, DRT_S = 1.035;
const DRT_M = Math.pow(0.18, DRT_P) * (DRT_S / 0.18 - 1.0);
function applyFilmicDrtRgb(r, g, b) {
  const cr = r > 0 ? r : 0, cg = g > 0 ? g : 0, cb = b > 0 ? b : 0;
  const y = 0.2126 * cr + 0.7152 * cg + 0.0722 * cb;
  if (y <= 1e-6) return [0, 0, 0];
  const yp = Math.pow(y, DRT_P);
  const yOut = Math.min(1.0, (DRT_S * yp) / (yp + DRT_M));
  const sc = yOut / y;
  let or = cr * sc, og = cg * sc, ob = cb * sc;
  // Natural filmic path-to-white highlight desaturation (keeps skies/lamps clean instead of neon)
  const hiDesat = Math.max(0, (yOut - 0.62) / 0.38);
  const dMix = hiDesat * hiDesat * 0.72;
  if (dMix > 0) {
    or = or + (yOut - or) * dMix;
    og = og + (yOut - og) * dMix;
    ob = ob + (yOut - ob) * dMix;
  }
  // Soft gamut clip for any residual out-of-range channel
  const mx = Math.max(or, og, ob);
  if (mx > 1.0) {
    const t = (mx - 1.0) / Math.max(1e-5, mx - yOut);
    or = or + (yOut - or) * Math.min(1, t);
    og = og + (yOut - og) * Math.min(1, t);
    ob = ob + (yOut - ob) * Math.min(1, t);
  }
  return [
    or <= 0 ? 0 : (or >= 1 ? 1 : or),
    og <= 0 ? 0 : (og >= 1 ? 1 : og),
    ob <= 0 ? 0 : (ob >= 1 ? 1 : ob)
  ];
}

function sampleCube3D(r, g, b, lut) {
  const dMin = lut.domainMin || [0, 0, 0];
  const dMax = lut.domainMax || [1, 1, 1];
  const nr = (r - dMin[0]) / Math.max(1e-6, dMax[0] - dMin[0]);
  const ng = (g - dMin[1]) / Math.max(1e-6, dMax[1] - dMin[1]);
  const nb = (b - dMin[2]) / Math.max(1e-6, dMax[2] - dMin[2]);
  const rc = nr <= 0 ? 0 : (nr >= 1 ? 1 : nr);
  const gc = ng <= 0 ? 0 : (ng >= 1 ? 1 : ng);
  const bc = nb <= 0 ? 0 : (nb >= 1 ? 1 : nb);
  const N = lut.size, N1 = N - 1, N2 = N * N, d = lut.data;
  const rf = rc * N1, gf = gc * N1, bf = bc * N1;
  const r0 = rf | 0, g0 = gf | 0, b0 = bf | 0;
  const r1 = r0 < N1 ? r0 + 1 : N1, g1 = g0 < N1 ? g0 + 1 : N1, b1 = b0 < N1 ? b0 + 1 : N1;
  const dr = rf - r0, dg = gf - g0, db = bf - b0;
  const i000 = (r0 + g0 * N + b0 * N2) * 3;
  const i111 = (r1 + g1 * N + b1 * N2) * 3;
  let ia, ib, w0, wa, wb, w1;
  // Exact 6-simplex tetrahedral interpolation (matches FFmpeg lut3d=interp=tetrahedral & DaVinci Resolve)
  if (dr >= dg) {
    if (dg >= db) {
      ia = (r1 + g0 * N + b0 * N2) * 3; ib = (r1 + g1 * N + b0 * N2) * 3;
      w0 = 1 - dr; wa = dr - dg; wb = dg - db; w1 = db;
    } else if (dr >= db) {
      ia = (r1 + g0 * N + b0 * N2) * 3; ib = (r1 + g0 * N + b1 * N2) * 3;
      w0 = 1 - dr; wa = dr - db; wb = db - dg; w1 = dg;
    } else {
      ia = (r0 + g0 * N + b1 * N2) * 3; ib = (r1 + g0 * N + b1 * N2) * 3;
      w0 = 1 - db; wa = db - dr; wb = dr - dg; w1 = dg;
    }
  } else {
    if (db > dg) {
      ia = (r0 + g0 * N + b1 * N2) * 3; ib = (r0 + g1 * N + b1 * N2) * 3;
      w0 = 1 - db; wa = db - dg; wb = dg - dr; w1 = dr;
    } else if (db > dr) {
      ia = (r0 + g1 * N + b0 * N2) * 3; ib = (r0 + g1 * N + b1 * N2) * 3;
      w0 = 1 - dg; wa = dg - db; wb = db - dr; w1 = dr;
    } else {
      ia = (r0 + g1 * N + b0 * N2) * 3; ib = (r1 + g1 * N + b0 * N2) * 3;
      w0 = 1 - dg; wa = dg - dr; wb = dr - db; w1 = db;
    }
  }
  return [
    d[i000] * w0 + d[ia] * wa + d[ib] * wb + d[i111] * w1,
    d[i000 + 1] * w0 + d[ia + 1] * wa + d[ib + 1] * wb + d[i111 + 1] * w1,
    d[i000 + 2] * w0 + d[ia + 2] * wa + d[ib + 2] * wb + d[i111 + 2] * w1
  ];
}

  const GradeMath = {
    parseCube,
    wheelToRgb,
    hueToRgb,
    rgbToHsl,
    hslToRgb,
    sampleCurve,
    CAM_PROFILES,
    DI_A, DI_B, DI_C, DI_M, DI_LIN_CUT, DI_LOG_CUT,
    linToDI,
    diToLin,
    rec709ToDwg,
    dwgToRec709,
    rec2020ToDwg,
    sgamut3CineToDwg,
    sgamutToDwg,
    awg3ToDwg,
    awg4ToDwg,
    rwgToDwg,
    canonCgToDwg,
    djiDGamutToDwg,
    srgbToLin,
    linToSrgb,
    decodeAppleLog,
    decodeSLog3,
    decodeSLog2,
    decodeLogC3,
    decodeLogC4,
    decodeRedLog3G10,
    decodeCLog3,
    decodeDLogM,
    decodeHLG,
    applyAcesRgc,
    DRT_P, DRT_S, DRT_M,
    applyFilmicDrtRgb,
    sampleCube3D
  };

  if (typeof module !== 'undefined' && module.exports) {
    module.exports = GradeMath;
  }
  if (root) {
    root.GradeMath = GradeMath;
  }
})(typeof window !== 'undefined' ? window : globalThis);
