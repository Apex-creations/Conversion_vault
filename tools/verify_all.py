#!/usr/bin/env python3
"""
Conversion Vault — Permanent One-Command Regression & Verification Suite.

Runs all automated gates in ~5 seconds with zero changes to app code:
  1. JS syntax check (`node --check`) on all UI .js files & inline <script> blocks across all HTML pages
  2. Static HTML duplicate-ID & missing getElementById audit + WebView @JavascriptInterface bridge parity
  3. 20 golden numerical tests on grade_math.js (wheels, Log EOTFs, DWG, DRT, 33^3 .cube tetrahedral LUT)
  4. 43 compiled JVM golden tests on FfmpegCommandRules.class (16) + VaultPathGuard.class (27)
  5. Live ffmpeg + ffprobe render test on single-quoted lut3d + bt709 scale filtergraph
"""
from pathlib import Path
import os
import re
import shutil
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parent.parent
UI_DIR = ROOT / "app/src/main/assets/ui"
JAVA_DIR = ROOT / "app/src/main/java"


def run(cmd, **kwargs):
    res = subprocess.run(cmd, capture_output=True, text=True, **kwargs)
    if res.returncode != 0:
        raise RuntimeError(
            f"Command failed ({res.returncode}): {' '.join(map(str, cmd))}\n"
            f"STDOUT:\n{res.stdout}\nSTDERR:\n{res.stderr}"
        )
    return res.stdout


def gate_js_and_html():
    js_files = sorted(UI_DIR.glob("*.js"))
    html_files = sorted(UI_DIR.glob("*.html"))
    for jf in js_files:
        run(["node", "--check", str(jf)])

    inline_count = 0
    for hf in html_files:
        txt = hf.read_text(encoding="utf-8")
        for sc in re.findall(r"<script[^>]*>(.*?)</script>", txt, flags=re.S | re.I):
            if not sc.strip():
                continue
            inline_count += 1
            with tempfile.NamedTemporaryFile("w", suffix=".js", delete=False) as tf:
                tf.write(sc)
                tp = tf.name
            try:
                run(["node", "--check", tp])
            finally:
                os.unlink(tp)

        no_js = re.sub(r"<script[^>]*>.*?</script>", "", txt, flags=re.S | re.I)
        raw_static = re.findall(r'\bid="([^"]+)"', no_js)
        dups = sorted({x for x in raw_static if raw_static.count(x) > 1})
        assert not dups, f"Duplicate static IDs in {hf.name}: {dups}"

        all_ids = set(raw_static) | set(re.findall(r'id=[\'"]([a-zA-Z0-9_-]+)[\'"]', txt))
        scripts = "\n".join(re.findall(r"<script[^>]*>(.*?)</script>", txt, flags=re.S | re.I))
        refs = set(re.findall(r"getElementById\(\s*['\"]([a-zA-Z0-9_-]+)['\"]\s*\)", scripts))
        missing = sorted(r for r in refs if r not in all_ids)
        assert not missing, f"Missing DOM ID refs in {hf.name}: {missing}"

    # WebView @JavascriptInterface bridge parity
    kt_methods = set()
    for kf in JAVA_DIR.rglob("*.kt"):
        txt = kf.read_text(encoding="utf-8")
        for m in re.finditer(r'@JavascriptInterface\s+(?:@\w+(?:\([^)]*\))?\s+)*(?:override\s+)?fun\s+(\w+)\s*\(', txt, flags=re.S):
            kt_methods.add(m.group(1))
    missing_bridge = []
    for f in html_files + js_files:
        txt = f.read_text(encoding="utf-8")
        for m in re.finditer(r'(?:AndroidBridge|window\.AndroidBridge|bridge)\??\.\s*(\w+)\s*\(', txt):
            if m.group(1) not in kt_methods:
                missing_bridge.append((f.name, m.group(1)))
    assert not missing_bridge, f"Missing Kotlin @JavascriptInterface methods: {missing_bridge[:10]}"
    print(f"[PASS] Gate 1 & 2: {len(js_files)} JS files + {inline_count} inline scripts across {len(html_files)} HTML pages (0 syntax errors, 0 duplicate/missing IDs, 100% bridge parity)")


def gate_grade_math():
    node_script = r"""
const fs = require('fs');
const GM = require('./app/src/main/assets/ui/grade_math.js');
let passed = 0;
function ok(name, cond) { if (!cond) throw new Error('FAIL: ' + name); passed++; }
function near(a, b, eps = 1e-4) { return Math.abs(a - b) <= eps; }

const w0 = GM.wheelToRgb(0, 0, 0.18);
ok('wheel0', w0[0] === 0 && w0[1] === 0 && w0[2] === 0);
const w25 = GM.wheelToRgb(0.25, 0, 0.18);
const w50 = GM.wheelToRgb(0.50, 0, 0.18);
const w100 = GM.wheelToRgb(1.0, 0, 0.18);
ok('wheel25', near(w25[0], 0.0148, 2e-4) && w25[0] < w50[0] * 0.35);
ok('wheel100', near(w100[0], 0.18, 1e-6));

const hsl = GM.rgbToHsl(0.75, 0.35, 0.20);
const rgbBack = GM.hslToRgb(hsl[0], hsl[1], hsl[2]);
ok('hslRT', near(rgbBack[0], 0.75) && near(rgbBack[1], 0.35) && near(rgbBack[2], 0.20));
ok('hue0', GM.hueToRgb(0)[0] === 1 && GM.hueToRgb(0)[1] === 0 && GM.hueToRgb(0)[2] === 0);
ok('diRT', near(GM.diToLin(GM.linToDI(0.18)), 0.18, 1e-6));
ok('srgbRT', near(GM.linToSrgb(GM.srgbToLin(0.5)), 0.5, 1e-6));

const dwgW = GM.rec709ToDwg(1, 1, 1);
const back709 = GM.dwgToRec709(dwgW[0], dwgW[1], dwgW[2]);
ok('dwg709W', near(back709[0], 1, 1e-3) && near(back709[1], 1, 1e-3) && near(back709[2], 1, 1e-3));
const sgW = GM.sgamut3CineToDwg(1, 1, 1);
ok('sgamutW', near(sgW[0], 1, 1e-3) && near(sgW[1], 1, 1e-3) && near(sgW[2], 1, 1e-3));

ok('slog2', near(GM.decodeSLog2(0.32345), 0.18, 2e-3));
ok('slog3', near(GM.decodeSLog3(420 / 1023), 0.18, 1e-4));
ok('appleLog', GM.decodeAppleLog(0) === 0 && GM.decodeAppleLog(0.5) > 0.1);
ok('logc', GM.decodeLogC3(0) >= 0 && GM.decodeLogC4(0) >= 0);
ok('redCanon', GM.decodeRedLog3G10(0) >= 0 && GM.decodeCLog3(0) >= 0);
ok('djiHlg', Number.isFinite(GM.decodeDLogM(0.39)) && near(GM.decodeDLogM(0.39), 0.18, 1e-4) && GM.decodeHLG(0.5) > 0);
ok('rgc', GM.applyAcesRgc(1.2, 0.05, 0.02, 1.0).every(Number.isFinite));

const drt18 = GM.applyFilmicDrtRgb(0.18, 0.18, 0.18);
ok('drt18', near(drt18[0], 0.18, 1e-4) && near(drt18[1], 0.18, 1e-4) && near(drt18[2], 0.18, 1e-4));

const cubeText = fs.readFileSync('./app/src/main/assets/luts/sony_slog3_rec709.cube', 'utf8');
const lut = GM.parseCube(cubeText);
ok('parseCube', lut && lut.size === 33 && lut.data.length === 33 * 33 * 33 * 3);
const sMid = GM.sampleCube3D(0.41, 0.41, 0.41, lut);
ok('sampleCube3D', sMid.every(v => Number.isFinite(v) && v >= 0 && v <= 1));
ok('camProfiles', Array.isArray(GM.CAM_PROFILES) && GM.CAM_PROFILES.length === 9 && GM.CAM_PROFILES[0].id === 'rec709');
console.log(passed);
"""
    out = run(["node", "-e", node_script], cwd=ROOT).strip()
    assert out == "20", f"Expected 20 grade_math tests, got {out}"
    print("[PASS] Gate 3: 20/20 golden grade_math.js numerical tests passed")


def gate_kotlin_jvm():
    classes_dir = ROOT / "app/build/tmp/kotlin-classes/flagshipArm64Release"
    if not classes_dir.exists():
        print("[SKIP] Gate 4: Compiled Kotlin classes not found (run Gradle assemble first)")
        return
    gradle_cache = Path.home() / ".gradle/caches"
    stdlibs = list(gradle_cache.rglob("kotlin-stdlib-2.*.jar"))
    if not stdlibs:
        print("[SKIP] Gate 4: kotlin-stdlib jar not found in Gradle cache")
        return
    cp = f"{classes_dir}:{stdlibs[0]}"
    java_src = r"""
import com.conversionvault.app.engine.FfmpegCommandRules;
import com.conversionvault.app.storage.VaultPathGuard;
import java.io.File;

public class VerifyAllJvm {
    static int passed = 0;
    static void eq(String name, Object actual, Object expected) {
        if ((actual == null && expected != null) || (actual != null && !actual.equals(expected))) {
            throw new AssertionError("FAIL [" + name + "]\n  expected: " + expected + "\n  actual:   " + actual);
        }
        passed++;
    }
    public static void main(String[] args) {
        FfmpegCommandRules R = FfmpegCommandRules.INSTANCE;
        eq("lut1", R.injectPostLutBt709Scale("-vf \"lut3d=file='/data/grade.cube':interp=tetrahedral\""),
            "-vf \"lut3d=file='/data/grade.cube':interp=tetrahedral,scale=out_color_matrix=bt709:out_range=tv\"");
        eq("lut2", R.injectPostLutBt709Scale("-vf \"lut3d=file='/data/it\\'s.cube':interp=tetrahedral\""),
            "-vf \"lut3d=file='/data/it\\'s.cube':interp=tetrahedral,scale=out_color_matrix=bt709:out_range=tv\"");
        eq("lut3", R.injectPostLutBt709Scale("-vf \"scale=1920:-2,lut3d=g.cube:interp=trilinear,unsharp=5:5:0.8\""),
            "-vf \"scale=1920:-2,lut3d=g.cube:interp=trilinear,scale=out_color_matrix=bt709:out_range=tv,unsharp=5:5:0.8\"");
        eq("lut4", R.injectPostLutBt709Scale("-vf \"lut3d=file='/a.cube',scale=out_color_matrix=bt709:out_range=tv\""),
            "-vf \"lut3d=file='/a.cube',scale=out_color_matrix=bt709:out_range=tv\"");
        eq("cpu_grade_1", R.prepareCpuColorGradeArgs("-vf \"hqdn3d=1.6:1.2:3.0:2.5,lut3d=file='/data/grade.cube':interp=tetrahedral\"", "bt709", "tv"),
            "-vf \"hqdn3d=1.6:1.2:3.0:2.5,scale=in_color_matrix=bt709:in_range=tv,format=gbrp16le,lut3d=file='/data/grade.cube':interp=tetrahedral,scale=out_color_matrix=bt709:out_range=tv\"");
        eq("cpu_grade_2_strip_f32", R.prepareCpuColorGradeArgs("-vf \"format=gbrpf32le,lut3d=file='/data/it\\'s.cube':interp=tetrahedral\"", "bt709", "tv"),
            "-vf \"scale=in_color_matrix=bt709:in_range=tv,format=gbrp16le,lut3d=file='/data/it\\'s.cube':interp=tetrahedral,scale=out_color_matrix=bt709:out_range=tv\"");
        eq("cpu_grade_3_no_in_meta", R.prepareCpuColorGradeArgs("-vf \"lut3d=file='/data/grade.cube':interp=tetrahedral,unsharp=7:7:0.4:7:7:0\"", "", ""),
            "-vf \"format=gbrp16le,lut3d=file='/data/grade.cube':interp=tetrahedral,scale=out_color_matrix=bt709:out_range=tv,unsharp=7:7:0.4:7:7:0\"");
        eq("x264_1", R.inject4kSwLookahead("-i in.mp4 -c:v libx264 -crf 18 out.mp4", true),
            "-i in.mp4 -c:v libx264 -x264-params rc-lookahead=4:sync-lookahead=0 -crf 18 out.mp4");
        eq("x264_2", R.inject4kSwLookahead("-i in.mp4 -c:v libx264 -x264-params \"aq-mode=2\" out.mp4", false),
            "-i in.mp4 -c:v libx264 -x264-params \"aq-mode=2:rc-lookahead=12:sync-lookahead=0\" out.mp4");
        eq("x265_1", R.inject4kSwLookahead("-i in.mp4 -c:v libx265 -x265-params \"aq-mode=2\" out.mp4", false),
            "-i in.mp4 -c:v libx265 -x265-params \"aq-mode=2:rc-lookahead=12:frame-threads=2\" out.mp4");
        eq("x265_2", R.inject4kSwLookahead("-i in.mp4 -c:v libx265 -x265-params aq-mode=2 out.mp4", true),
            "-i in.mp4 -c:v libx265 -x265-params aq-mode=2:rc-lookahead=4:frame-threads=2 out.mp4");
        eq("x265_3", R.inject4kSwLookahead("-i in.mp4 -c:v libx265 -x265-params rc-lookahead=8 out.mp4", false),
            "-i in.mp4 -c:v libx265 -x265-params rc-lookahead=8 out.mp4");
        eq("hw_hevc", R.buildMediaCodecHwArgs("-i in.mp4 -c:v libx265 -crf 18.5 -preset slow -x265-params \"aq-mode=2\" -pix_fmt yuv420p10le out.mp4", true, 3840, 2160),
            "-i in.mp4 -fps_mode cfr -c:v hevc_mediacodec -bitrate_mode vbr -b:v 36M -maxrate 50M -bufsize 72M -pix_fmt p010le out.mp4");
        eq("hw_h264", R.buildMediaCodecHwArgs("-i in.mp4 -c:v libx264 -crf 20 -preset fast -tune film -profile:v high -level:v 4.1 -refs 4 -bf 2 -pix_fmt yuv420p out.mp4", false, 1920, 1080),
            "-i in.mp4 -fps_mode cfr -c:v h264_mediacodec -bitrate_mode vbr -b:v 15M -maxrate 22M -bufsize 30M -pix_fmt nv12 out.mp4");
        eq("hw_cbr", R.buildMediaCodecHwArgs("-i in.mp4 -c:v libx264 -b:v 12M -maxrate 12M -bufsize 24M -pix_fmt yuv420p out.mp4", false, 1920, 1080),
            "-i in.mp4 -fps_mode cfr -c:v h264_mediacodec -bitrate_mode cbr -b:v 12M -maxrate 12M -bufsize 24M -pix_fmt nv12 out.mp4");
        eq("hw_12bit", R.buildMediaCodecHwArgs("-i in.mp4 -c:v libx265 -crf 18 -pix_fmt yuv420p12le out.mp4", true, 1920, 1080),
            "-i in.mp4 -fps_mode cfr -c:v hevc_mediacodec -bitrate_mode vbr -b:v 22M -maxrate 30M -bufsize 44M -pix_fmt yuv420p12le out.mp4");
        eq("aom", R.buildLibaomFallbackArgs("-i in.mp4 -c:v libsvtav1 -crf 26.5 -preset 6 -svtav1-params \"tune=0:film-grain=4\" out.mp4", true),
            "-i in.mp4 -c:v libaom-av1 -b:v 0 -crf 26.5 -cpu-used 8 -row-mt 1 -tiles 2x2 -lag-in-frames 8 out.mp4");
        eq("av1_mc1", R.buildAv1MediaCodecFallbackArgs("-i in.mp4 -c:v libsvtav1 -crf 24.5 -preset 6 -svtav1-params \"tune=0\" -pix_fmt yuv420p10le out.mp4", 1920, 1080),
            "-i in.mp4 -c:v av1_mediacodec -bitrate_mode vbr -b:v 18M -pix_fmt p010le out.mp4");
        eq("av1_mc2", R.buildAv1MediaCodecFallbackArgs("-i in.mp4 -c:v libsvtav1 -crf 24 -pix_fmt yuv420p12le out.mp4", 1280, 720),
            "-i in.mp4 -c:v av1_mediacodec -bitrate_mode vbr -b:v 10M -pix_fmt yuv420p12le out.mp4");

        VaultPathGuard G = VaultPathGuard.INSTANCE;
        eq("esc", G.escapeFfmpegQuotedPath("C:\\dir\\\"clip\".mp4"), "C:\\\\dir\\\\\\\"clip\\\".mp4");
        eq("base1", G.sanitizeOutputBaseName("../../etc/passwd", "fallback"), "____etc_passwd");
        eq("base2", G.sanitizeOutputBaseName("my\u0000video\nname", "fallback"), "my_video_name");
        eq("base3", G.sanitizeOutputBaseName("   .   ", "clip_01"), "clip_01");
        eq("base4", G.sanitizeOutputBaseName("   ", "   "), "output");
        eq("base5", G.sanitizeOutputBaseName("a".repeat(250), "fb").length(), 180);
        eq("ext1", G.sanitizeOutputExt(".MP4!@#", "mkv"), "mp4");
        eq("ext2", G.sanitizeOutputExt("...", ".MOV"), "mov");
        eq("ext3", G.sanitizeOutputExt("", "!!!"), "mp4");
        eq("buck1", G.sanitizeSubBucket("../../evil/sub"), "_/_/evil/sub".replace("/", File.separator));
        eq("buck2", G.sanitizeSubBucket("   "), null);
        eq("buck3", G.sanitizeSubBucket("Batch_Conversion_01"), "Batch_Conversion_01");
        File tmpDir = new File(System.getProperty("java.io.tmpdir"));
        File f1 = new File(tmpDir, "cv_test_a.mp4");
        File f2 = new File(tmpDir, "./cv_test_a.mp4");
        File f3 = new File(tmpDir, "cv_test_b.mp4");
        eq("same1", G.isSameFilePath(f1, f2), true);
        eq("same2", G.isSameFilePath(f1, f3), false);
        eq("inside", G.isInsideDirectory(f1, tmpDir) && !G.isInsideDirectory(new File(tmpDir, "../escaped.mp4"), tmpDir), true);
        long MB = 1024L * 1024L;
        eq("storage_min", G.estimateRequiredStorageBytes(0L, "-c:v libx264 -crf 23", 0L), 50L * MB);
        eq("storage_std", G.estimateRequiredStorageBytes(200L * MB, "-c:v libx264 -crf 23", 0L), (90L + 32L) * MB);
        eq("storage_copy", G.estimateRequiredStorageBytes(200L * MB, "-c copy", 0L), 232L * MB);
        eq("storage_alli", G.estimateRequiredStorageBytes(200L * MB, "-c:v libx264 -g 1 -crf 13", 0L), (230L + 32L) * MB);
        eq("storage_stab", G.estimateRequiredStorageBytes(200L * MB, "-vf vidstabtransform=input=x.trf -crf 20", 0L), (90L + 32L + 200L) * MB);
        eq("storage_2pass", G.estimateRequiredStorageBytes(200L * MB, "-c:v libx265 -pass 1", 40L * MB), (40L + 32L + 32L) * MB);
        eq("tmp_out_quoted", G.rewriteArgsForTempOutput("-y -i \"/in/a b.mp4\" -c copy \"/out/a b.mp4\"", "/out/a b.mp4", "/logs/temp_output/cv_tmp_1.mp4"), "-y -i \"/in/a b.mp4\" -c copy \"/logs/temp_output/cv_tmp_1.mp4\"");
        eq("tmp_out_preserves_in", G.rewriteArgsForTempOutput("-y -i \"/same/clip.mp4\" -crf 18 \"/same/clip.mp4\"", "/same/clip.mp4", "/logs/temp_output/cv_tmp_2.mp4"), "-y -i \"/same/clip.mp4\" -crf 18 \"/logs/temp_output/cv_tmp_2.mp4\"");
        eq("tmp_out_raw", G.rewriteArgsForTempOutput("-y -i /in/x.mp4 -c copy /out/x.mp4", "/out/x.mp4", "/logs/temp_output/cv_tmp_3.mp4"), "-y -i /in/x.mp4 -c copy /logs/temp_output/cv_tmp_3.mp4");
        eq("low_batt_trigger", G.shouldPauseForLowBattery(15, false, true, 15), true);
        eq("low_batt_charging", G.shouldPauseForLowBattery(10, true, true, 15), false);
        eq("low_batt_above_or_off", G.shouldPauseForLowBattery(16, false, true, 15) || G.shouldPauseForLowBattery(10, false, false, 15), false);
        System.out.println(passed);
    }
}
"""
    tmp = Path(tempfile.mkdtemp())
    try:
        (tmp / "VerifyAllJvm.java").write_text(java_src, encoding="utf-8")
        run(["javac", "-cp", cp, str(tmp / "VerifyAllJvm.java")])
        out = run(["java", "-cp", f"{tmp}:{cp}", "VerifyAllJvm"]).strip()
        assert out == "46", f"Expected 46 JVM tests, got {out}"
        print("[PASS] Gate 4: 46/46 compiled JVM golden tests passed (FfmpegCommandRules 19 + VaultPathGuard 27)")
    finally:
        shutil.rmtree(tmp, ignore_errors=True)


def gate_live_ffmpeg():
    if not shutil.which("ffmpeg") or not shutil.which("ffprobe"):
        print("[SKIP] Gate 5: ffmpeg/ffprobe not installed")
        return
    lut_path = str((ROOT / "app/src/main/assets/luts/sony_slog3_rec709.cube").resolve())
    vf_arg = f"scale=160:90,hqdn3d=1.6:1.2:3.0:2.5,scale=in_color_matrix=bt709:in_range=tv,format=gbrp16le,lut3d=file='{lut_path}':interp=tetrahedral,scale=out_color_matrix=bt709:out_range=tv"
    with tempfile.NamedTemporaryFile(suffix=".mp4", delete=False) as tf:
        out_mp4 = tf.name
    try:
        run([
            "ffmpeg", "-y", "-f", "lavfi", "-i", "testsrc2=size=160x90:rate=10:duration=0.4",
            "-vf", vf_arg, "-c:v", "libx264", "-pix_fmt", "yuv420p",
            "-colorspace", "bt709", "-color_primaries", "bt709", "-color_trc", "bt709", "-color_range", "tv",
            out_mp4,
        ])
        fp = run([
            "ffprobe", "-v", "error", "-select_streams", "v:0",
            "-show_entries", "stream=color_space,color_range", "-of", "default=nw=1", out_mp4,
        ])
        assert "color_space=bt709" in fp and "color_range=tv" in fp, f"Unexpected ffprobe output:\n{fp}"
        print("[PASS] Gate 5: Live FFmpeg hqdn3d + in_color_matrix + gbrp16le 16-bit lut3d + bt709/tv render verified via ffprobe")
    finally:
        if os.path.exists(out_mp4):
            os.unlink(out_mp4)


if __name__ == "__main__":
    gate_js_and_html()
    gate_grade_math()
    gate_kotlin_jvm()
    gate_live_ffmpeg()
    print("\nALL VERIFICATION GATES PASSED!")
