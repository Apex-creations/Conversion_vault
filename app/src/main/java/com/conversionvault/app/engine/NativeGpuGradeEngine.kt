package com.conversionvault.app.engine

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.graphics.SurfaceTexture
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Native Android GPU Video Color Grading Engine (OpenGL ES 3.0 + MediaCodec).
 *
 * Pipeline:
 *   MediaExtractor -> MediaCodec HW Decoder -> SurfaceTexture (OES, zero-copy GPU)
 *   -> OpenGL ES 3.0 32-bit Float Fragment Shader (33^3 3D LUT with Tetrahedral Interpolation
 *      + Clarity + Sharpness + Optical Halation + Atmospheric Bloom + Luma-Only Film Grain + Vignette)
 *   -> MediaCodec HW Encoder InputSurface (High/Master Creator Bitrate)
 *   -> MediaMuxer (with Lossless Audio Pass-Through & Orientation Metadata preserved)
 *
 * Automatically returns FallbackToFfmpeg for unsupported/exotic formats so nothing ever fails.
 */
object NativeGpuGradeEngine {

    sealed class Result {
        data class Success(val summary: String) : Result()
        data class FallbackToFfmpeg(val reason: String) : Result()
        data class Cancelled(val reason: String = "Cancelled") : Result()
    }

    data class GradeSpec(
        val cubePath: String,
        val clarity: Float = 0f,
        val sharpness: Float = 0f,
        val halation: Float = 0f,
        val bloom: Float = 0f,
        val grain: Float = 0f,
        val vignette: Float = 0f,
        val denoise: Float = 0f,
        val wantsHevc: Boolean = false,
        val targetWidth: Int = 0,
        val targetHeight: Int = 0,
        val halThresh: Float = 0.56f,
        val halRadius: Float = 1.0f,
        val halHue: Float = 0f,
        val bloomThresh: Float = 0.56f,
        val bloomRadius: Float = 1.0f,
        val noiseGuard: Float = 0.50f,
        val vigFeather: Float = 0.50f,
        val vigRound: Float = 0.50f,
        val vigCenterX: Float = 0.50f,
        val vigCenterY: Float = 0.50f
    )

    private data class CubeLut(val size: Int, val data: FloatBuffer, val dMin: FloatArray = floatArrayOf(0f, 0f, 0f), val dMax: FloatArray = floatArrayOf(1f, 1f, 1f))

    /**
     * Inspects an FFmpeg command to see if it is a clean Color Grade video export
     * eligible for zero-copy GPU OpenGL + MediaCodec acceleration.
     */
    fun parseEligibleGradeSpec(
        inputPath: String,
        outputPath: String,
        ffmpegArgs: String
    ): GradeSpec? {
        val outExt = File(outputPath).extension.lowercase()
        if (outExt != "mp4" && outExt != "mov") return null
        if (!ffmpegArgs.contains("lut3d=")) return null

        // Skip if job has complex filters or non-GPU operations (stabilization, trim, crop, overlay, audio re-encode/removal, concat, speed)
        val blockers = listOf(
            "vidstab", "crop=", "pad=", "overlay=", "setpts=", "atempo=",
            "transpose=", "hflip", "vflip", "rotate=", " -ss ", " -t ", " -to ",
            " -vn", " -an", "libsvtav1", "libaom-av1", "libvpx", "prores", "gif"
        )
        val low = ffmpegArgs.lowercase()
        if (blockers.any { low.contains(it) }) return null

        // Extract lut3d file path
        val lutMatch = Regex("""lut3d=file='([^']+)'""").find(ffmpegArgs)
            ?: Regex("""lut3d=file=([^:,\s"]+)""").find(ffmpegArgs)
            ?: return null
        val rawCubePath = lutMatch.groupValues[1]
            .replace("\\:", ":")
            .replace("\\'", "'")
            .replace("\\\\", "\\")
        val cubeFile = File(rawCubePath)
        if (!cubeFile.exists() || !cubeFile.isFile || cubeFile.length() < 64L) return null

        // Parse optional spatial FX from the filtergraph
        var clarity = 0f
        Regex("""unsharp=\d+:\d+:([0-9.]+)""").find(ffmpegArgs)?.let { m ->
            clarity = ((m.groupValues[1].toFloatOrNull() ?: 0f) / 1.4f).coerceIn(0f, 1f)
        }
        var sharpness = 0f
        Regex("""cas=strength=([0-9.]+)""").find(ffmpegArgs)?.let { m ->
            sharpness = (m.groupValues[1].toFloatOrNull() ?: 0f).coerceIn(0f, 1f)
        }
        var halation = 0f
        if (ffmpegArgs.contains("[cvhr]") || ffmpegArgs.contains("[cvhbr]")) {
            Regex("""\[cvhbr]\[cvhrr]blend=all_mode=screen:all_opacity=([0-9.]+)""").find(ffmpegArgs)?.let { m ->
                halation = ((m.groupValues[1].toFloatOrNull() ?: 0f) / 0.78f).coerceIn(0f, 1f)
            }
            if (halation <= 0f) {
                Regex("""\[cvhr].*?all_opacity=([0-9.]+)""").find(ffmpegArgs)?.let { m ->
                    halation = ((m.groupValues[1].toFloatOrNull() ?: 0f) / 0.78f).coerceIn(0f, 1f)
                }
            }
        }
        var bloom = 0f
        if (ffmpegArgs.contains("[cvbr]") || ffmpegArgs.contains("[cvbbr]")) {
            Regex("""\[cvbbr]\[cvbrr]blend=all_mode=screen:all_opacity=([0-9.]+)""").find(ffmpegArgs)?.let { m ->
                bloom = ((m.groupValues[1].toFloatOrNull() ?: 0f) / 0.65f).coerceIn(0f, 1f)
            }
            if (bloom <= 0f) {
                Regex("""\[cvbr].*?all_opacity=([0-9.]+)""").find(ffmpegArgs)?.let { m ->
                    bloom = ((m.groupValues[1].toFloatOrNull() ?: 0f) / 0.65f).coerceIn(0f, 1f)
                }
            }
        }
        var grain = 0f
        Regex("""noise=c0s=(\d+)""").find(ffmpegArgs)?.let { m ->
            grain = ((m.groupValues[1].toFloatOrNull() ?: 0f) / 20f).coerceIn(0f, 1f)
        }
        var vignette = 0f
        Regex("""vignette=(?:angle=)?PI/([0-9.]+)""").find(ffmpegArgs)?.let { m ->
            val denom = m.groupValues[1].toFloatOrNull() ?: 6.5f
            vignette = ((6.5f - denom) / 3.8f).coerceIn(0f, 1f)
        }
        var denoise = 0f
        Regex("""hqdn3d=([0-9.]+)""").find(ffmpegArgs)?.let { m ->
            val lumaSp = m.groupValues[1].toFloatOrNull() ?: 0f
            denoise = when {
                lumaSp >= 2.5f -> 1.0f
                lumaSp >= 0.8f -> 0.5f
                else -> 0f
            }
        }

        val wantsHevc = low.contains("libx265") || low.contains("hevc_mediacodec") || low.contains("-c:v hevc")

        // Check if user requested a specific output scale (excluding our internal halation/bloom iw/4 scale)
        var targetW = 0
        var targetH = 0
        Regex("""(?<!\[cvhg])(?<!\[cvbg])scale=(\d+):(\d+)""").find(ffmpegArgs)?.let { m ->
            val w = m.groupValues[1].toIntOrNull() ?: 0
            val h = m.groupValues[2].toIntOrNull() ?: 0
            if (w >= 128 && h >= 128) {
                targetW = (w / 2) * 2
                targetH = (h / 2) * 2
            }
        }

        var halThresh = 0.56f
        var halRadius = 1.0f
        var halHue = 0f
        var bloomThresh = 0.56f
        var bloomRadius = 1.0f
        var noiseGuard = 0.50f
        var vigFeather = 0.50f
        var vigRound = 0.50f
        var vigCenterX = 0.50f
        var vigCenterY = 0.50f
        runCatching {
            val sidecar = File("$rawCubePath.fx.json")
            if (sidecar.exists() && sidecar.isFile && sidecar.length() in 2L..16384L) {
                val fxJ = org.json.JSONObject(sidecar.readText())
                halThresh = fxJ.optDouble("halThresh", 0.56).toFloat().coerceIn(0.20f, 0.90f)
                halRadius = fxJ.optDouble("halRadius", 1.0).toFloat().coerceIn(0.30f, 2.50f)
                halHue = fxJ.optDouble("halHue", 0.0).toFloat().coerceIn(-25f, 45f)
                bloomThresh = fxJ.optDouble("bloomThresh", 0.56).toFloat().coerceIn(0.20f, 0.90f)
                bloomRadius = fxJ.optDouble("bloomRadius", 1.0).toFloat().coerceIn(0.30f, 2.50f)
                noiseGuard = fxJ.optDouble("noiseGuard", 0.50).toFloat().coerceIn(0f, 1f)
                vigFeather = fxJ.optDouble("vigFeather", 0.50).toFloat().coerceIn(0.10f, 1f)
                vigRound = fxJ.optDouble("vigRound", 0.50).toFloat().coerceIn(0f, 1f)
                vigCenterX = fxJ.optDouble("vigCenterX", 0.50).toFloat().coerceIn(0.15f, 0.85f)
                vigCenterY = fxJ.optDouble("vigCenterY", 0.50).toFloat().coerceIn(0.15f, 0.85f)
            }
        }

        return GradeSpec(
            cubePath = rawCubePath,
            clarity = clarity,
            sharpness = sharpness,
            halation = halation,
            bloom = bloom,
            grain = grain,
            vignette = vignette,
            denoise = denoise,
            wantsHevc = wantsHevc,
            targetWidth = targetW,
            targetHeight = targetH,
            halThresh = halThresh,
            halRadius = halRadius,
            halHue = halHue,
            bloomThresh = bloomThresh,
            bloomRadius = bloomRadius,
            noiseGuard = noiseGuard,
            vigFeather = vigFeather,
            vigRound = vigRound,
            vigCenterX = vigCenterX,
            vigCenterY = vigCenterY
        )
    }

    private fun parseCubeFile(path: String): CubeLut? {
        val file = File(path)
        if (!file.exists()) return null
        var size = 0
        val dMin = floatArrayOf(0f, 0f, 0f)
        val dMax = floatArrayOf(1f, 1f, 1f)
        val vals = ArrayList<Float>(33 * 33 * 33 * 3)
        file.bufferedReader().useLines { lines ->
            for (raw in lines) {
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                if (line.startsWith("LUT_3D_SIZE", ignoreCase = true)) {
                    size = line.split(Regex("\\s+")).getOrNull(1)?.toIntOrNull() ?: 0
                    continue
                }
                if (line.startsWith("DOMAIN_MIN", ignoreCase = true)) {
                    val ps = line.split(Regex("\\s+"))
                    if (ps.size >= 4) {
                        dMin[0] = ps[1].toFloatOrNull() ?: 0f
                        dMin[1] = ps[2].toFloatOrNull() ?: 0f
                        dMin[2] = ps[3].toFloatOrNull() ?: 0f
                    }
                    continue
                }
                if (line.startsWith("DOMAIN_MAX", ignoreCase = true)) {
                    val ps = line.split(Regex("\\s+"))
                    if (ps.size >= 4) {
                        dMax[0] = ps[1].toFloatOrNull() ?: 1f
                        dMax[1] = ps[2].toFloatOrNull() ?: 1f
                        dMax[2] = ps[3].toFloatOrNull() ?: 1f
                    }
                    continue
                }
                if (line.startsWith("TITLE", true) || line.startsWith("DOMAIN_", true) || line.startsWith("LUT_1D", true)) {
                    continue
                }
                val parts = line.split(Regex("\\s+"))
                if (parts.size >= 3) {
                    val r = parts[0].toFloatOrNull() ?: continue
                    val g = parts[1].toFloatOrNull() ?: continue
                    val b = parts[2].toFloatOrNull() ?: continue
                    vals.add(r.coerceIn(0f, 1f))
                    vals.add(g.coerceIn(0f, 1f))
                    vals.add(b.coerceIn(0f, 1f))
                }
            }
        }
        val expected = size * size * size * 3
        if (size < 2 || size > 65 || vals.size < expected) return null
        val buf = ByteBuffer.allocateDirect(expected * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
        for (i in 0 until expected) buf.put(vals[i])
        buf.position(0)
        return CubeLut(size, buf, dMin, dMax)
    }

    private fun computeCreatorBitrate(width: Int, height: Int, fps: Int, wantsHevc: Boolean, srcBitrate: Int): Int {
        val pixels = width.toLong() * height.toLong()
        val fpsScale = (fps.coerceIn(24, 120) / 30.0).coerceAtLeast(1.0)
        val baseBps = when {
            pixels >= 3840L * 2000L -> if (wantsHevc) 42_000_000 else 60_000_000
            pixels >= 2560L * 1300L -> if (wantsHevc) 26_000_000 else 36_000_000
            pixels >= 1920L * 1000L -> if (wantsHevc) 20_000_000 else 28_000_000
            else -> if (wantsHevc) 11_000_000 else 15_000_000
        }
        var target = (baseBps * (1.0 + (fpsScale - 1.0) * 0.55)).roundToInt()
        if (srcBitrate > 0) {
            val srcGuided = (srcBitrate * (if (wantsHevc) 1.05 else 1.25)).roundToInt()
            target = max(target, min(srcGuided, 90_000_000))
        }
        return target.coerceIn(6_000_000, 95_000_000)
    }

    fun transcodeVideoGpu(
        inputPath: String,
        outputPath: String,
        spec: GradeSpec,
        isCancelled: () -> Boolean,
        onProgress: (pct: Int, speedLabel: String, stage: String) -> Unit
    ): Result {
        val inFile = File(inputPath)
        if (!inFile.exists()) return Result.FallbackToFfmpeg("Input file missing")
        val lut = parseCubeFile(spec.cubePath)
            ?: return Result.FallbackToFfmpeg("Could not parse 3D LUT for GPU")

        val videoExtractor = MediaExtractor()
        val audioExtractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var eglHelper: EglSurfaceHelper? = null
        var decoderSurface: Surface? = null
        var surfaceTexture: SurfaceTexture? = null
        val outFile = File(outputPath)

        try {
            videoExtractor.setDataSource(inputPath)
            var videoTrackIdx = -1
            var audioTrackIdx = -1
            var videoFormat: MediaFormat? = null
            var audioFormat: MediaFormat? = null

            for (i in 0 until videoExtractor.trackCount) {
                val fmt = videoExtractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (videoTrackIdx < 0 && mime.startsWith("video/")) {
                    videoTrackIdx = i
                    videoFormat = fmt
                } else if (audioTrackIdx < 0 && mime.startsWith("audio/")) {
                    audioTrackIdx = i
                    audioFormat = fmt
                }
            }
            if (videoTrackIdx < 0 || videoFormat == null) {
                return Result.FallbackToFfmpeg("No video track found")
            }

            val inMime = videoFormat.getString(MediaFormat.KEY_MIME) ?: ""
            // Only accept standard MediaCodec video MIME types
            if (inMime !in setOf("video/avc", "video/hevc", "video/x-vnd.on2.vp9", "video/av01", "video/mp4v-es")) {
                return Result.FallbackToFfmpeg("Unsupported GPU decode codec: $inMime")
            }

            // Route 10-bit / HDR / Log streams to 16-bit integer FFmpeg (gbrp16le + tetrahedral) so 10-bit Log is never crushed to 8-bit before the 3D LUT
            val inProfile = if (videoFormat.containsKey(MediaFormat.KEY_PROFILE)) runCatching { videoFormat.getInteger(MediaFormat.KEY_PROFILE) }.getOrDefault(0) else 0
            val inTransfer = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N && videoFormat.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
                runCatching { videoFormat.getInteger(MediaFormat.KEY_COLOR_TRANSFER) }.getOrDefault(0)
            } else 0
            val is10BitProfile = (inMime == "video/hevc" && inProfile in setOf(
                MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10,
                MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10,
                MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus
            )) || (inMime == "video/avc" && inProfile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh10) ||
                (inMime == "video/x-vnd.on2.vp9" && inProfile in setOf(
                    MediaCodecInfo.CodecProfileLevel.VP9Profile2,
                    MediaCodecInfo.CodecProfileLevel.VP9Profile2HDR,
                    MediaCodecInfo.CodecProfileLevel.VP9Profile3
                )) || (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N &&
                (inTransfer == MediaFormat.COLOR_TRANSFER_ST2084 || inTransfer == MediaFormat.COLOR_TRANSFER_HLG))
            if (is10BitProfile) {
                return Result.FallbackToFfmpeg("10-bit/HDR Log → 16-bit FFmpeg precision")
            }

            // Check audio compatibility for MP4 MediaMuxer pass-through
            val audioMime = audioFormat?.getString(MediaFormat.KEY_MIME) ?: ""
            val canPassAudio = audioTrackIdx >= 0 && audioMime in setOf(
                "audio/mp4a-latm", "audio/mpeg", "audio/ac3", "audio/eac3"
            )
            if (audioTrackIdx >= 0 && !canPassAudio) {
                return Result.FallbackToFfmpeg("Audio codec ($audioMime) requires FFmpeg transcode")
            }

            val srcW = videoFormat.getInteger(MediaFormat.KEY_WIDTH)
            val srcH = videoFormat.getInteger(MediaFormat.KEY_HEIGHT)
            val rotation = if (videoFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                videoFormat.getInteger(MediaFormat.KEY_ROTATION)
            } else 0
            val durationUs = if (videoFormat.containsKey(MediaFormat.KEY_DURATION)) {
                videoFormat.getLong(MediaFormat.KEY_DURATION)
            } else 0L
            val rawFps = if (videoFormat.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                runCatching { videoFormat.getInteger(MediaFormat.KEY_FRAME_RATE) }.getOrElse {
                    runCatching { videoFormat.getFloat(MediaFormat.KEY_FRAME_RATE).roundToInt() }.getOrDefault(30)
                }
            } else 30
            val fps = if (rawFps in 1..240) rawFps else 30
            val srcBitrate = if (videoFormat.containsKey(MediaFormat.KEY_BIT_RATE)) {
                runCatching { videoFormat.getInteger(MediaFormat.KEY_BIT_RATE) }.getOrDefault(0)
            } else 0

            val swapRot = (kotlin.math.abs(rotation) % 180 == 90)
            val tgtW = if (swapRot && spec.targetWidth > 0 && spec.targetHeight > 0) spec.targetHeight else spec.targetWidth
            val tgtH = if (swapRot && spec.targetWidth > 0 && spec.targetHeight > 0) spec.targetWidth else spec.targetHeight
            val outW = if (tgtW > 0) (tgtW / 2) * 2 else (srcW / 2) * 2
            val outH = if (tgtH > 0) (tgtH / 2) * 2 else (srcH / 2) * 2
            if (outW < 16 || outH < 16) return Result.FallbackToFfmpeg("Invalid dimensions")

            val outMime = if (spec.wantsHevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
            val bitrate = computeCreatorBitrate(outW, outH, fps, spec.wantsHevc, srcBitrate)

            fun buildEncFormat(withProfileAndVbr: Boolean): MediaFormat =
                MediaFormat.createVideoFormat(outMime, outW, outH).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                    setInteger(MediaFormat.KEY_FRAME_RATE, fps.coerceIn(15, 120))
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                    if (withProfileAndVbr) {
                        setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                        setInteger(
                            MediaFormat.KEY_PROFILE,
                            if (spec.wantsHevc) MediaCodecInfo.CodecProfileLevel.HEVCProfileMain
                            else MediaCodecInfo.CodecProfileLevel.AVCProfileHigh
                        )
                    }
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
                        setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                        setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                        setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                    }
                }

            encoder = MediaCodec.createEncoderByType(outMime)
            try {
                encoder.configure(buildEncFormat(withProfileAndVbr = true), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            } catch (_: Throwable) {
                try { encoder.reset() } catch (_: Throwable) {}
                encoder.configure(buildEncFormat(withProfileAndVbr = false), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }
            val encoderInputSurface = encoder.createInputSurface()
            encoder.start()

            eglHelper = EglSurfaceHelper(encoderInputSurface, outW, outH, lut, spec)
            eglHelper.makeCurrent()

            val oesTexId = eglHelper.oesTextureId
            val frameSync = Object()
            var frameAvailable = false
            surfaceTexture = SurfaceTexture(oesTexId).apply {
                setDefaultBufferSize(srcW, srcH)
                setOnFrameAvailableListener {
                    synchronized(frameSync) {
                        frameAvailable = true
                        frameSync.notifyAll()
                    }
                }
            }
            decoderSurface = Surface(surfaceTexture)

            videoExtractor.selectTrack(videoTrackIdx)
            decoder = MediaCodec.createDecoderByType(inMime)
            decoder.configure(videoFormat, decoderSurface, null, 0)
            decoder.start()

            outFile.parentFile?.mkdirs()
            if (outFile.exists()) outFile.delete()
            muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            if (rotation != 0) muxer.setOrientationHint(rotation)

            var muxerVideoTrack = -1
            var muxerAudioTrack = -1
            var muxerStarted = false

            var firstAudioPtsUs = Long.MAX_VALUE
            if (canPassAudio && audioFormat != null) {
                audioExtractor.setDataSource(inputPath)
                audioExtractor.selectTrack(audioTrackIdx)
                val peekAudioPts = audioExtractor.sampleTime
                if (peekAudioPts >= 0L) firstAudioPtsUs = peekAudioPts
            }

            val decBufInfo = MediaCodec.BufferInfo()
            val encBufInfo = MediaCodec.BufferInfo()
            val stMatrix = FloatArray(16)
            var inputDone = false
            var decoderDone = false
            var encoderDone = false
            var frameIndex = 0
            var firstVideoPtsUs = Long.MIN_VALUE
            var sharedBasePtsUs = Long.MIN_VALUE
            var lastVideoPtsUs = -1L
            val startWallMs = System.currentTimeMillis()
            var lastProgressMs = 0L

            onProgress(1, "GPU Init", "GPU OpenGL 3D LUT + MediaCodec...")

            while (!encoderDone) {
                if (isCancelled()) {
                    try { outFile.delete() } catch (_: Throwable) {}
                    return Result.Cancelled()
                }

                // 1. Feed compressed video packets into HW decoder
                if (!inputDone) {
                    val inIdx = decoder.dequeueInputBuffer(5_000L)
                    if (inIdx >= 0) {
                        val inBuf = decoder.getInputBuffer(inIdx) ?: throw RuntimeException("GPU decoder returned null input buffer")
                        val sampleSize = videoExtractor.readSampleData(inBuf, 0)
                        if (sampleSize < 0) {
                            decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val pts = videoExtractor.sampleTime
                            decoder.queueInputBuffer(inIdx, 0, sampleSize, pts, 0)
                            videoExtractor.advance()
                        }
                    }
                }

                // 2. Drain decoded frames -> GPU Shader -> HW Encoder Surface
                if (!decoderDone) {
                    val decStatus = decoder.dequeueOutputBuffer(decBufInfo, 5_000L)
                    if (decStatus >= 0) {
                        val doRender = decBufInfo.size > 0
                        val isEos = (decBufInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        if (doRender) {
                            synchronized(frameSync) { frameAvailable = false }
                        }
                        decoder.releaseOutputBuffer(decStatus, doRender)
                        if (doRender) {
                            synchronized(frameSync) {
                                val waitStart = System.currentTimeMillis()
                                while (!frameAvailable) {
                                    frameSync.wait(250L)
                                    if (!frameAvailable && System.currentTimeMillis() - waitStart > 2500L) {
                                        throw RuntimeException("GPU SurfaceTexture frame timeout")
                                    }
                                }
                                frameAvailable = false
                            }
                            surfaceTexture.updateTexImage()
                            surfaceTexture.getTransformMatrix(stMatrix)
                            eglHelper.drawFrame(stMatrix, frameIndex++)
                            if (firstVideoPtsUs == Long.MIN_VALUE) {
                                firstVideoPtsUs = decBufInfo.presentationTimeUs
                                sharedBasePtsUs = if (firstAudioPtsUs != Long.MAX_VALUE) {
                                    minOf(firstVideoPtsUs, firstAudioPtsUs)
                                } else {
                                    firstVideoPtsUs
                                }
                            }
                            val normPtsUs = max(lastVideoPtsUs + 1L, decBufInfo.presentationTimeUs - sharedBasePtsUs)
                            lastVideoPtsUs = normPtsUs
                            eglHelper.setPresentationTime(normPtsUs * 1000L)
                            eglHelper.swapBuffers()

                            val nowMs = System.currentTimeMillis()
                            if (durationUs > 0L && nowMs - lastProgressMs >= 250L) {
                                lastProgressMs = nowMs
                                val pct = ((decBufInfo.presentationTimeUs * 96L) / durationUs).toInt().coerceIn(1, 96)
                                val elapsedSec = max(0.25, (nowMs - startWallMs) / 1000.0)
                                val videoSec = decBufInfo.presentationTimeUs / 1_000_000.0
                                val speedX = String.format(java.util.Locale.US, "GPU %.1fx", videoSec / elapsedSec)
                                onProgress(pct, speedX, "GPU Grading & Encoding ($outW×$outH)...")
                            }
                        }
                        if (isEos) {
                            decoderDone = true
                            encoder.signalEndOfInputStream()
                        }
                    }
                }

                // 3. Drain HW encoder -> MediaMuxer
                while (true) {
                    val encStatus = encoder.dequeueOutputBuffer(encBufInfo, if (decoderDone) 10_000L else 0L)
                    if (encStatus == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        break
                    } else if (encStatus == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        if (muxerStarted) throw RuntimeException("Encoder format changed twice")
                        muxerVideoTrack = muxer.addTrack(encoder.outputFormat)
                        if (canPassAudio && audioFormat != null) {
                            muxerAudioTrack = muxer.addTrack(audioFormat)
                        }
                        muxer.start()
                        muxerStarted = true
                    } else if (encStatus >= 0) {
                        val outBuf = encoder.getOutputBuffer(encStatus)
                        if ((encBufInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                            encBufInfo.size = 0
                        }
                        if (encBufInfo.size > 0 && muxerStarted && outBuf != null) {
                            outBuf.position(encBufInfo.offset)
                            outBuf.limit(encBufInfo.offset + encBufInfo.size)
                            muxer.writeSampleData(muxerVideoTrack, outBuf, encBufInfo)
                        }
                        encoder.releaseOutputBuffer(encStatus, false)
                        if ((encBufInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            encoderDone = true
                            break
                        }
                    }
                }
            }

            // 4. Lossless Audio Pass-Through into MediaMuxer
            if (canPassAudio && muxerStarted && muxerAudioTrack >= 0) {
                onProgress(97, "GPU Audio", "Muxing lossless audio track...")
                val audioBuf = ByteBuffer.allocateDirect(512 * 1024)
                val audioInfo = MediaCodec.BufferInfo()
                val basePts = if (sharedBasePtsUs != Long.MIN_VALUE) sharedBasePtsUs else 0L
                var lastAudioPtsUs = -1L
                while (true) {
                    if (isCancelled()) {
                        try { outFile.delete() } catch (_: Throwable) {}
                        return Result.Cancelled()
                    }
                    audioInfo.offset = 0
                    audioInfo.size = audioExtractor.readSampleData(audioBuf, 0)
                    if (audioInfo.size < 0) break
                    val rawAudioPtsUs = (audioExtractor.sampleTime - basePts).coerceAtLeast(0L)
                    val safeAudioPtsUs = if (lastAudioPtsUs >= 0L && rawAudioPtsUs <= lastAudioPtsUs) lastAudioPtsUs + 1L else rawAudioPtsUs
                    audioInfo.presentationTimeUs = safeAudioPtsUs
                    lastAudioPtsUs = safeAudioPtsUs
                    val sampleFlags = audioExtractor.sampleFlags
                    audioInfo.flags = if ((sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                        MediaCodec.BUFFER_FLAG_KEY_FRAME
                    } else 0
                    muxer.writeSampleData(muxerAudioTrack, audioBuf, audioInfo)
                    audioExtractor.advance()
                }
            }

            muxer.stop()
            val totalSec = max(0.2, (System.currentTimeMillis() - startWallMs) / 1000.0)
            val avgSpeed = if (durationUs > 0L) (durationUs / 1_000_000.0) / totalSec else 0.0
            onProgress(100, String.format(java.util.Locale.US, "GPU %.1fx", avgSpeed), "Completed on GPU")
            return Result.Success(
                "GPU OpenGL 3D LUT + ${if (spec.wantsHevc) "HEVC" else "H.264"} MediaCodec (${bitrate / 1_000_000} Mbps, ${String.format(java.util.Locale.US, "%.1fx", avgSpeed)})"
            )
        } catch (t: Throwable) {
            try { outFile.delete() } catch (_: Throwable) {}
            return Result.FallbackToFfmpeg("${t.javaClass.simpleName}: ${t.message}")
        } finally {
            try { decoder?.stop() } catch (_: Throwable) {}
            try { decoder?.release() } catch (_: Throwable) {}
            try { encoder?.stop() } catch (_: Throwable) {}
            try { encoder?.release() } catch (_: Throwable) {}
            try { decoderSurface?.release() } catch (_: Throwable) {}
            try { surfaceTexture?.release() } catch (_: Throwable) {}
            try { eglHelper?.release() } catch (_: Throwable) {}
            try { muxer?.release() } catch (_: Throwable) {}
            try { videoExtractor.release() } catch (_: Throwable) {}
            try { audioExtractor.release() } catch (_: Throwable) {}
        }
    }

    /**
     * Self-contained EGL 1.4 + OpenGL ES 3.0 Renderer with Hardware 3D LUT Texture
     * (32-bit float Tetrahedral Interpolation) + Optical Halation, Bloom, Clarity, Sharpness, Luma Grain & Vignette.
     */
    private class EglSurfaceHelper(
        surface: Surface,
        private val width: Int,
        private val height: Int,
        lut: CubeLut,
        private val spec: GradeSpec
    ) {
        private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
        private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
        private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
        private var programId: Int = 0
        val oesTextureId: Int
        private val lutTextureId: Int
        private val quadBuf: FloatBuffer

        private val uTexMatrixLoc: Int
        private val uTexelSizeLoc: Int
        private val uLutSizeLoc: Int
        private val uFx1Loc: Int
        private val uFx2Loc: Int
        private val uFrameSeedLoc: Int

        init {
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (eglDisplay == EGL14.EGL_NO_DISPLAY) throw RuntimeException("No EGL display")
            val version = IntArray(2)
            if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) throw RuntimeException("EGL init failed")

            val attribList = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
                0x3142, 1, // EGL_RECORDABLE_ANDROID
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            if (!EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, 1, numConfigs, 0) || numConfigs[0] <= 0) {
                throw RuntimeException("EGL3 config unavailable")
            }
            val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
            eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            if (eglContext == EGL14.EGL_NO_CONTEXT) throw RuntimeException("EGL3 context failed")

            val surfAttribs = intArrayOf(EGL14.EGL_NONE)
            eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, configs[0], surface, surfAttribs, 0)
            if (eglSurface == EGL14.EGL_NO_SURFACE) throw RuntimeException("EGL window surface failed")

            makeCurrent()

            val quad = floatArrayOf(
                -1f, -1f, 0f, 0f,
                 1f, -1f, 1f, 0f,
                -1f,  1f, 0f, 1f,
                 1f,  1f, 1f, 1f
            )
            quadBuf = ByteBuffer.allocateDirect(quad.size * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer().apply { put(quad); position(0) }

            programId = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER)
            GLES30.glUseProgram(programId)

            uTexMatrixLoc = GLES30.glGetUniformLocation(programId, "uTexMatrix")
            uTexelSizeLoc = GLES30.glGetUniformLocation(programId, "uTexelSize")
            uLutSizeLoc = GLES30.glGetUniformLocation(programId, "uLutSize")
            uFx1Loc = GLES30.glGetUniformLocation(programId, "uFx1")
            uFx2Loc = GLES30.glGetUniformLocation(programId, "uFx2")
            uFrameSeedLoc = GLES30.glGetUniformLocation(programId, "uFrameSeed")

            // Create OES external texture for MediaCodec hardware decoder
            val texIds = IntArray(2)
            GLES30.glGenTextures(2, texIds, 0)
            oesTextureId = texIds[0]
            lutTextureId = texIds[1]

            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

            // Upload 3D LUT as 16-bit float 3D texture (GL_RGB16F) for zero quantization banding
            GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTextureId)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
            GLES30.glTexImage3D(
                GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGB16F,
                lut.size, lut.size, lut.size, 0,
                GLES30.GL_RGB, GLES30.GL_FLOAT, lut.data
            )

            GLES30.glUniform1i(GLES30.glGetUniformLocation(programId, "uVideoTex"), 0)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(programId, "uLutTex"), 1)
            GLES30.glUniform1f(uLutSizeLoc, lut.size.toFloat())
            GLES30.glUniform3f(GLES30.glGetUniformLocation(programId, "uDomainMin"), lut.dMin[0], lut.dMin[1], lut.dMin[2])
            GLES30.glUniform3f(GLES30.glGetUniformLocation(programId, "uDomainMax"), lut.dMax[0], lut.dMax[1], lut.dMax[2])
            GLES30.glUniform2f(uTexelSizeLoc, 1f / width.toFloat(), 1f / height.toFloat())
            GLES30.glUniform4f(uFx1Loc, spec.clarity, spec.sharpness, spec.halation, spec.bloom)
            GLES30.glUniform3f(uFx2Loc, spec.grain, spec.vignette, spec.denoise)
            GLES30.glUniform3f(GLES30.glGetUniformLocation(programId, "uFxHal"), spec.halThresh, spec.halRadius, spec.halHue)
            GLES30.glUniform3f(GLES30.glGetUniformLocation(programId, "uFxBlm"), spec.bloomThresh, spec.bloomRadius, spec.noiseGuard)
            GLES30.glUniform4f(GLES30.glGetUniformLocation(programId, "uFxVig"), spec.vigFeather, spec.vigRound, spec.vigCenterX, spec.vigCenterY)
        }

        fun makeCurrent() {
            if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                throw RuntimeException("eglMakeCurrent failed")
            }
        }

        fun drawFrame(texMatrix: FloatArray, frameIndex: Int) {
            GLES30.glViewport(0, 0, width, height)
            GLES30.glUseProgram(programId)

            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTextureId)

            GLES30.glUniformMatrix4fv(uTexMatrixLoc, 1, false, texMatrix, 0)
            GLES30.glUniform1f(uFrameSeedLoc, (frameIndex % 1024).toFloat() * 0.137f)

            val posLoc = 0
            val uvLoc = 1
            quadBuf.position(0)
            GLES30.glEnableVertexAttribArray(posLoc)
            GLES30.glVertexAttribPointer(posLoc, 2, GLES30.GL_FLOAT, false, 16, quadBuf)
            quadBuf.position(2)
            GLES30.glEnableVertexAttribArray(uvLoc)
            GLES30.glVertexAttribPointer(uvLoc, 2, GLES30.GL_FLOAT, false, 16, quadBuf)

            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        }

        fun setPresentationTime(nsecs: Long) {
            EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, nsecs)
        }

        fun swapBuffers() {
            EGL14.eglSwapBuffers(eglDisplay, eglSurface)
        }

        fun release() {
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                try {
                    if (eglContext != EGL14.EGL_NO_CONTEXT && eglSurface != EGL14.EGL_NO_SURFACE) {
                        EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
                        if (programId != 0) { GLES30.glDeleteProgram(programId); programId = 0 }
                        val texs = intArrayOf(oesTextureId, lutTextureId).filter { it != 0 }.toIntArray()
                        if (texs.isNotEmpty()) GLES30.glDeleteTextures(texs.size, texs, 0)
                    }
                } catch (_: Throwable) {}
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
                if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
                EGL14.eglTerminate(eglDisplay)
            }
            eglDisplay = EGL14.EGL_NO_DISPLAY
            eglContext = EGL14.EGL_NO_CONTEXT
            eglSurface = EGL14.EGL_NO_SURFACE
        }

        private fun compileShader(type: Int, src: String): Int {
            val id = GLES30.glCreateShader(type)
            GLES30.glShaderSource(id, src)
            GLES30.glCompileShader(id)
            val status = IntArray(1)
            GLES30.glGetShaderiv(id, GLES30.GL_COMPILE_STATUS, status, 0)
            if (status[0] == 0) {
                val log = GLES30.glGetShaderInfoLog(id)
                GLES30.glDeleteShader(id)
                throw RuntimeException("Shader compile error: $log")
            }
            return id
        }

        private fun buildProgram(vs: String, fs: String): Int {
            val vId = compileShader(GLES30.GL_VERTEX_SHADER, vs)
            val fId = compileShader(GLES30.GL_FRAGMENT_SHADER, fs)
            val prog = GLES30.glCreateProgram()
            GLES30.glAttachShader(prog, vId)
            GLES30.glAttachShader(prog, fId)
            GLES30.glLinkProgram(prog)
            val status = IntArray(1)
            GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, status, 0)
            GLES30.glDeleteShader(vId)
            GLES30.glDeleteShader(fId)
            if (status[0] == 0) {
                val log = GLES30.glGetProgramInfoLog(prog)
                GLES30.glDeleteProgram(prog)
                throw RuntimeException("Program link error: $log")
            }
            return prog
        }

        companion object {
            private const val VERTEX_SHADER = """#version 300 es
layout(location = 0) in vec2 aPos;
layout(location = 1) in vec2 aUv;
uniform mat4 uTexMatrix;
out vec2 vUv;
out vec2 vScreenUv;
void main() {
    gl_Position = vec4(aPos, 0.0, 1.0);
    vScreenUv = aUv;
    vUv = (uTexMatrix * vec4(aUv, 0.0, 1.0)).xy;
}
"""

            private const val FRAGMENT_SHADER = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
precision highp sampler3D;

uniform samplerExternalOES uVideoTex;
uniform sampler3D uLutTex;
uniform vec2 uTexelSize;
uniform float uLutSize;
uniform vec3 uDomainMin;
uniform vec3 uDomainMax;
uniform vec4 uFx1; // x=clarity, y=sharpness, z=halation, w=bloom
uniform vec3 uFx2; // x=grain, y=vignette, z=pre-LUT denoise
uniform vec3 uFxHal; // x=halThresh, y=halRadius, z=halHue
uniform vec3 uFxBlm; // x=bloomThresh, y=bloomRadius, z=noiseGuard
uniform vec4 uFxVig; // x=vigFeather, y=vigRound, z=vigCenterX, w=vigCenterY
uniform float uFrameSeed;

in vec2 vUv;
in vec2 vScreenUv;
out vec4 fragColor;

vec3 sampleLut(vec3 c) {
    vec3 denom = max(uDomainMax - uDomainMin, vec3(0.0001));
    vec3 clamped = clamp((c - uDomainMin) / denom, 0.0, 1.0);
    float maxIdx = uLutSize - 1.0;
    vec3 scaled = clamped * maxIdx;
    ivec3 lo = ivec3(floor(scaled));
    ivec3 hi = min(lo + ivec3(1), ivec3(int(maxIdx)));
    vec3 f = scaled - vec3(lo);

    vec3 c000 = texelFetch(uLutTex, lo, 0).rgb;
    vec3 c111 = texelFetch(uLutTex, hi, 0).rgb;
    if (f.r >= f.g) {
        if (f.g >= f.b) {
            vec3 c100 = texelFetch(uLutTex, ivec3(hi.x, lo.y, lo.z), 0).rgb;
            vec3 c110 = texelFetch(uLutTex, ivec3(hi.x, hi.y, lo.z), 0).rgb;
            return (1.0 - f.r) * c000 + (f.r - f.g) * c100 + (f.g - f.b) * c110 + f.b * c111;
        } else if (f.r >= f.b) {
            vec3 c100 = texelFetch(uLutTex, ivec3(hi.x, lo.y, lo.z), 0).rgb;
            vec3 c101 = texelFetch(uLutTex, ivec3(hi.x, lo.y, hi.z), 0).rgb;
            return (1.0 - f.r) * c000 + (f.r - f.b) * c100 + (f.b - f.g) * c101 + f.g * c111;
        } else {
            vec3 c001 = texelFetch(uLutTex, ivec3(lo.x, lo.y, hi.z), 0).rgb;
            vec3 c101 = texelFetch(uLutTex, ivec3(hi.x, lo.y, hi.z), 0).rgb;
            return (1.0 - f.b) * c000 + (f.b - f.r) * c001 + (f.r - f.g) * c101 + f.g * c111;
        }
    } else {
        if (f.b > f.g) {
            vec3 c001 = texelFetch(uLutTex, ivec3(lo.x, lo.y, hi.z), 0).rgb;
            vec3 c011 = texelFetch(uLutTex, ivec3(lo.x, hi.y, hi.z), 0).rgb;
            return (1.0 - f.b) * c000 + (f.b - f.g) * c001 + (f.g - f.r) * c011 + f.r * c111;
        } else if (f.b > f.r) {
            vec3 c010 = texelFetch(uLutTex, ivec3(lo.x, hi.y, lo.z), 0).rgb;
            vec3 c011 = texelFetch(uLutTex, ivec3(lo.x, hi.y, hi.z), 0).rgb;
            return (1.0 - f.g) * c000 + (f.g - f.b) * c010 + (f.b - f.r) * c011 + f.r * c111;
        } else {
            vec3 c010 = texelFetch(uLutTex, ivec3(lo.x, hi.y, lo.z), 0).rgb;
            vec3 c110 = texelFetch(uLutTex, ivec3(hi.x, hi.y, lo.z), 0).rgb;
            return (1.0 - f.g) * c000 + (f.g - f.r) * c010 + (f.r - f.b) * c110 + f.b * c111;
        }
    }
}

vec3 sampleDenoised(vec2 uv, float strength) {
    vec3 center = texture(uVideoTex, uv).rgb;
    if (strength <= 0.01) return center;
    float sigma = mix(0.028, 0.055, clamp(strength, 0.0, 1.0));
    float inv2Sig2 = 1.0 / (2.0 * sigma * sigma);
    vec2 stepUv = uTexelSize * mix(1.0, 1.4, clamp(strength, 0.0, 1.0));
    vec3 acc = center;
    float wSum = 1.0;
    vec2 offs[4] = vec2[4](
        vec2(stepUv.x, 0.0), vec2(-stepUv.x, 0.0),
        vec2(0.0, stepUv.y), vec2(0.0, -stepUv.y)
    );
    for (int i = 0; i < 4; i++) {
        vec3 s = texture(uVideoTex, uv + offs[i]).rgb;
        vec3 d = s - center;
        float w = exp(-dot(d, d) * inv2Sig2) * mix(0.45, 0.78, clamp(strength, 0.0, 1.0));
        acc += s * w;
        wSum += w;
    }
    return acc / wSum;
}

float hash12(vec2 p) {
    vec3 p3 = fract(vec3(p.xyx) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}

void main() {
    float preDn = uFx2.z;
    vec3 raw = sampleDenoised(vUv, preDn);
    vec3 col = sampleLut(raw);

    // Shadow-masked Clarity -> CAS Sharpness (exact same stage order as CPU pipeline)
    float clarity = uFx1.x;
    float sharp = uFx1.y;
    float ng = clamp(uFxBlm.z, 0.0, 1.0);
    if (clarity > 0.01 || sharp > 0.01) {
        float colLuma = dot(col, vec3(0.2126, 0.7152, 0.0722));
        float shadowMask = mix(1.0, smoothstep(0.03 + ng * 0.08, 0.18 + ng * 0.18, colLuma), ng);
        if (clarity > 0.01) {
            vec2 t2 = uTexelSize * 5.0;
            vec3 c1 = sampleLut(texture(uVideoTex, vUv + vec2(t2.x, t2.y)).rgb);
            vec3 c2 = sampleLut(texture(uVideoTex, vUv + vec2(-t2.x, t2.y)).rgb);
            vec3 c3 = sampleLut(texture(uVideoTex, vUv + vec2(t2.x, -t2.y)).rgb);
            vec3 c4 = sampleLut(texture(uVideoTex, vUv + vec2(-t2.x, -t2.y)).rgb);
            vec3 wideAvg = 0.25 * (c1 + c2 + c3 + c4);
            col = clamp(col + (col - wideAvg) * (clarity * 0.55 * (0.25 + 0.75 * shadowMask)), 0.0, 1.0);
        }
        if (sharp > 0.01) {
            vec2 t1 = uTexelSize * 1.5;
            vec3 n1 = sampleLut(texture(uVideoTex, vUv + vec2(t1.x, 0.0)).rgb);
            vec3 n2 = sampleLut(texture(uVideoTex, vUv - vec2(t1.x, 0.0)).rgb);
            vec3 n3 = sampleLut(texture(uVideoTex, vUv + vec2(0.0, t1.y)).rgb);
            vec3 n4 = sampleLut(texture(uVideoTex, vUv - vec2(0.0, t1.y)).rgb);
            vec3 avg = 0.25 * (n1 + n2 + n3 + n4);
            vec3 detail = col - avg;
            float noiseGate = mix(1.0, smoothstep(0.006 + ng * 0.012, 0.030 + ng * 0.024, length(detail)), ng);
            col = clamp(col + detail * (sharp * 0.85 * shadowMask * noiseGate), 0.0, 1.0);
        }
    }

    // Stage 7: Optical Halation & Atmospheric Bloom (separate threshold, radius & hue in GPU float)
    float halation = uFx1.z;
    float bloom = uFx1.w;
    if (halation > 0.01) {
        vec3 hAcc = vec3(0.0);
        float hRad = 7.0 * clamp(uFxHal.y, 0.3, 2.5);
        float hTh = clamp(uFxHal.x, 0.20, 0.90);
        vec2 r1 = uTexelSize * hRad;
        vec2 r2 = uTexelSize * (hRad * 2.1);
        vec2 offs[8] = vec2[8](
            vec2(r1.x, 0.0), vec2(-r1.x, 0.0), vec2(0.0, r1.y), vec2(0.0, -r1.y),
            vec2(r2.x, r2.y), vec2(-r2.x, r2.y), vec2(r2.x, -r2.y), vec2(-r2.x, -r2.y)
        );
        for (int i = 0; i < 8; i++) {
            vec3 s = sampleLut(texture(uVideoTex, vUv + offs[i]).rgb);
            float luma = dot(s, vec3(0.2126, 0.7152, 0.0722));
            hAcc += s * smoothstep(hTh, min(0.99, hTh + 0.38), luma);
        }
        hAcc *= 0.125;
        float hueT = clamp((uFxHal.z + 25.0) / 70.0, 0.0, 1.0);
        vec3 hCol = mix(vec3(1.15, 0.16, 0.07), mix(vec3(1.15, 0.32, 0.09), vec3(1.15, 0.72, 0.16), smoothstep(0.35, 1.0, hueT)), smoothstep(0.0, 0.36, hueT));
        vec3 halTint = hAcc * hCol * (halation * 0.82);
        col = 1.0 - (1.0 - col) * (1.0 - clamp(halTint, 0.0, 0.85));
    }
    if (bloom > 0.01) {
        vec3 bAcc = vec3(0.0);
        float bRad = 11.0 * clamp(uFxBlm.y, 0.3, 2.5);
        float bTh = clamp(uFxBlm.x, 0.20, 0.90);
        vec2 r1 = uTexelSize * bRad;
        vec2 r2 = uTexelSize * (bRad * 2.1);
        vec2 offs[8] = vec2[8](
            vec2(r1.x, 0.0), vec2(-r1.x, 0.0), vec2(0.0, r1.y), vec2(0.0, -r1.y),
            vec2(r2.x, r2.y), vec2(-r2.x, r2.y), vec2(r2.x, -r2.y), vec2(-r2.x, -r2.y)
        );
        for (int i = 0; i < 8; i++) {
            vec3 s = sampleLut(texture(uVideoTex, vUv + offs[i]).rgb);
            float luma = dot(s, vec3(0.2126, 0.7152, 0.0722));
            bAcc += s * smoothstep(bTh, min(0.99, bTh + 0.38), luma);
        }
        bAcc *= 0.125;
        vec3 blm = bAcc * (bloom * 0.62);
        col = 1.0 - (1.0 - col) * (1.0 - clamp(blm, 0.0, 0.78));
    }

    // Stage 8: Organic Luma-Only Film Grain (zero chroma rainbow noise)
    float grain = uFx2.x;
    if (grain > 0.01) {
        float n = (hash12(gl_FragCoord.xy + vec2(uFrameSeed * 91.7, uFrameSeed * 43.3)) - 0.5) * (grain * 0.13);
        float luma = dot(col, vec3(0.2126, 0.7152, 0.0722));
        float midWeight = 1.0 - abs(luma - 0.5) * 1.1;
        col = clamp(col + vec3(n * max(0.25, midWeight)), 0.0, 1.0);
    }

    // Vignette (Feather, Roundness, Center X/Y)
    float vig = uFx2.y;
    if (vig > 0.01) {
        vec2 vScale = mix(vec2(1.30, 0.88), vec2(1.0, 1.0), clamp(uFxVig.y, 0.0, 1.0));
        float dist = length((vScreenUv - uFxVig.zw) * vScale);
        float vIn = mix(0.50, 0.14, clamp(uFxVig.x, 0.1, 1.0));
        float vOut = mix(0.68, 1.12, clamp(uFxVig.x, 0.1, 1.0));
        float vMask = 1.0 - smoothstep(vIn, vOut, dist) * clamp(vig * 0.90, 0.0, 0.88);
        col *= vMask;
    }

    // Subtle TPDF dithering before 8-bit MediaCodec quantization (prevents shadow banding)
    float d1 = hash12(gl_FragCoord.xy + vec2(uFrameSeed * 17.3, uFrameSeed * 31.1));
    float d2 = hash12(gl_FragCoord.xy + vec2(uFrameSeed * 53.7 + 19.1, uFrameSeed * 11.9 + 7.3));
    float tpdf = (d1 + d2 - 1.0) * (0.5 / 255.0);
    fragColor = vec4(clamp(col + vec3(tpdf), 0.0, 1.0), 1.0);
}
"""
        }
    }
}
