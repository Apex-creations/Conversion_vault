package com.conversionvault.app.engine

/**
 * Pure, stateless FFmpeg command-line rewriting rules extracted from [ConversionForegroundService].
 *
 * Keeping all regex-sensitive filtergraph and codec-fallback transformations in this dedicated
 * rulebook ensures grading/codec tweaks cannot accidentally break queue, stabilization, or audio
 * orchestration, and allows exact character-for-character verification against golden test vectors.
 */
object FfmpegCommandRules {

    private val LUT3D_REGEX = Regex("""(lut3d=file='(?:\\'|[^'])+'(?::[^,"'\s]+)*|lut3d=[^,"'\s]+)""")
    private val X264_PARAMS_REGEX = Regex("""-x264-params\s+(?:"([^"]*)"|'([^']*)'|(\S+))""")
    private val X265_PARAMS_REGEX = Regex("""-x265-params\s+(?:"([^"]*)"|'([^']*)'|(\S+))""")
    private val SVTA_PARAMS_REGEX = Regex("""-svtav1-params\s+(?:"[^"]*"|'[^']*'|\S+)""")
    private val CRF_CAPTURE_REGEX = Regex("""-crf\s+(\d+(?:\.\d+)?)""")
    private val CRF_FLAG_REGEX = Regex("""-crf\s+\d+(?:\.\d+)?""")
    private val BV_FLAG_REGEX = Regex("""(?<!\S)-b:v\s+\S+""")
    private val PIX_FMT_10BIT_REGEX = Regex("""-pix_fmt\s+yuv420p10le\b""")
    private val PIX_FMT_8BIT_REGEX = Regex("""-pix_fmt\s+yuv420p\b""")
    private val WHITESPACE_REGEX = Regex("""\s+""")

    /**
     * Appends `,scale=out_color_matrix=bt709:out_range=tv` immediately after the first `lut3d=...`
     * filter when `out_color_matrix=` is not already specified, safely handling single-quoted paths.
     */
    fun injectPostLutBt709Scale(args: String): String {
        if (args.contains("out_color_matrix=")) return args
        return args.replaceFirst(
            LUT3D_REGEX,
            "$1,scale=out_color_matrix=bt709:out_range=tv"
        )
    }

    /**
     * Dedicated CPU FFmpeg color-grading filtergraph normalizer (strictly separated from GPU path).
     *
     * Enforces the exact CPU execution order around `lut3d=...`:
     *   [optional pre-LUT scale=in_color_matrix/in_range]
     *   -> format=gbrp16le (16-bit integer planar, 65,536 levels/ch, avoids ARM64 gbrpf32le float tint)
     *   -> lut3d=...:interp=tetrahedral
     *   -> scale=out_color_matrix=bt709:out_range=tv
     */
    fun prepareCpuColorGradeArgs(
        args: String,
        inColorMatrix: String,
        inColorRange: String
    ): String {
        if (!args.contains("lut3d=")) return args
        var result = args
        // Never leave fragile 32-bit float gbrpf32le directly feeding lut3d on CPU path
        result = result.replace("format=gbrpf32le,lut3d=", "lut3d=")
        result = result.replace("format=gbrp16le,lut3d=", "lut3d=")

        val preParts = mutableListOf<String>()
        if ((inColorMatrix.isNotBlank() || inColorRange.isNotBlank()) && !result.contains("in_color_matrix=")) {
            val scOpts = mutableListOf<String>()
            if (inColorMatrix.isNotBlank()) scOpts.add("in_color_matrix=$inColorMatrix")
            if (inColorRange.isNotBlank()) scOpts.add("in_range=$inColorRange")
            preParts.add("scale=" + scOpts.joinToString(":"))
        }
        preParts.add("format=gbrp16le")

        val prefix = preParts.joinToString(",") + ","
        result = result.replaceFirst("lut3d=", "${prefix}lut3d=")
        return injectPostLutBt709Scale(result)
    }

    /**
     * Caps 4K software x264/x265 lookahead buffers to prevent Android/HyperOS OOMs,
     * preserving single-quoted, double-quoted, or unquoted `-x264-params`/`-x265-params`.
     */
    fun inject4kSwLookahead(args: String, isStabPipeline: Boolean): String {
        val lookaheadVal = if (isStabPipeline) 4 else 12
        var result = args
        if (result.contains("-c:v libx264")) {
            if (!result.contains("-x264-params")) {
                result = result.replaceFirst(
                    "-c:v libx264",
                    "-c:v libx264 -x264-params rc-lookahead=$lookaheadVal:sync-lookahead=0"
                )
            } else if (!result.contains("rc-lookahead=")) {
                val m = X264_PARAMS_REGEX.find(result)
                if (m != null) {
                    val q2 = m.groupValues[1]
                    val q1 = m.groupValues[2]
                    val raw = m.groupValues[3]
                    val repl = when {
                        m.value.contains('"') -> "-x264-params \"$q2:rc-lookahead=$lookaheadVal:sync-lookahead=0\""
                        m.value.contains('\'') -> "-x264-params '$q1:rc-lookahead=$lookaheadVal:sync-lookahead=0'"
                        else -> "-x264-params $raw:rc-lookahead=$lookaheadVal:sync-lookahead=0"
                    }
                    result = result.replaceRange(m.range, repl)
                }
            }
        } else if (result.contains("-c:v libx265")) {
            if (!result.contains("-x265-params")) {
                result = result.replaceFirst(
                    "-c:v libx265",
                    "-c:v libx265 -x265-params rc-lookahead=$lookaheadVal:frame-threads=2"
                )
            } else if (!result.contains("rc-lookahead=")) {
                val m = X265_PARAMS_REGEX.find(result)
                if (m != null) {
                    val q2 = m.groupValues[1]
                    val q1 = m.groupValues[2]
                    val raw = m.groupValues[3]
                    val repl = when {
                        m.value.contains('"') -> "-x265-params \"$q2:rc-lookahead=$lookaheadVal:frame-threads=2\""
                        m.value.contains('\'') -> "-x265-params '$q1:rc-lookahead=$lookaheadVal:frame-threads=2'"
                        else -> "-x265-params $raw:rc-lookahead=$lookaheadVal:frame-threads=2"
                    }
                    result = result.replaceRange(m.range, repl)
                }
            }
        }
        return result
    }

    /**
     * Rewrites software libx264/libx265 FFmpeg arguments for Android MediaCodec hardware encoding
     * (`h264_mediacodec` / `hevc_mediacodec`), translating CRF to a resolution-aware bitrate ladder
     * and stripping software-only flags cleanly.
     */
    fun buildMediaCodecHwArgs(
        normalizedArgs: String,
        wantsHevcEnc: Boolean,
        srcWidth: Int,
        srcHeight: Int
    ): String {
        val hwCodec = if (wantsHevcEnc) "hevc_mediacodec" else "h264_mediacodec"
        val crfVal = CRF_CAPTURE_REGEX.find(normalizedArgs)?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.toInt() ?: 18
        val maxDim = maxOf(srcWidth, srcHeight)
        val is4K = maxDim >= 2500 &&
            !normalizedArgs.contains("scale=1920") &&
            !normalizedArgs.contains("scale=1280") &&
            !normalizedArgs.contains("scale=1080") &&
            !normalizedArgs.contains("scale=720") &&
            !normalizedArgs.contains("scale=480")
        val is720OrLess = (maxDim in 1..1300) ||
            normalizedArgs.contains("scale=1280") ||
            normalizedArgs.contains("scale=720") ||
            normalizedArgs.contains("scale=480")

        val (hwBitrate, hwMaxRate, hwBufSize) = when {
            is4K -> when {
                crfVal <= 15 -> Triple("55M", "75M", "110M")
                crfVal <= 18 -> Triple("36M", "50M", "72M")
                crfVal <= 22 -> Triple("24M", "34M", "48M")
                else -> Triple("16M", "22M", "32M")
            }
            is720OrLess -> when {
                crfVal <= 15 -> Triple("20M", "28M", "40M")
                crfVal <= 18 -> Triple("14M", "20M", "28M")
                crfVal <= 22 -> Triple("9M", "13M", "18M")
                else -> Triple("5M", "7M", "10M")
            }
            else -> when {
                crfVal <= 15 -> Triple("28M", "40M", "56M")
                crfVal <= 18 -> Triple("22M", "30M", "44M")
                crfVal <= 22 -> Triple("15M", "22M", "30M")
                else -> Triple("9M", "13M", "18M")
            }
        }

        val hasCrfFlag = CRF_FLAG_REGEX.containsMatchIn(normalizedArgs)
        val isCbrMode = !hasCrfFlag && normalizedArgs.contains("-b:v ") && normalizedArgs.contains("-maxrate ")
        val hwBitrateMode = if (isCbrMode) "cbr" else "vbr"

        var hwArgs = normalizedArgs
            .replace("-c:v libx264", "-c:v $hwCodec -bitrate_mode $hwBitrateMode")
            .replace("-c:v libx265", "-c:v $hwCodec -bitrate_mode $hwBitrateMode")
        if (hasCrfFlag) {
            hwArgs = hwArgs
                .replace(Regex("-maxrate\\s+\\S+"), "")
                .replace(Regex("-bufsize\\s+\\S+"), "")
                .replace(CRF_FLAG_REGEX, "-b:v $hwBitrate -maxrate $hwMaxRate -bufsize $hwBufSize")
        }
        hwArgs = hwArgs
            .replace(Regex("-bf\\s+\\d+"), "")
            .replace(Regex("-preset\\s+\\S+"), "")
            .replace(Regex("-tune\\s+\\S+"), "")
            .replace(Regex("-profile:v\\s+\\S+"), "")
            .replace(Regex("-level:v\\s+\\S+"), "")
            .replace(Regex("-refs\\s+\\d+"), "")
            .replace(X264_PARAMS_REGEX, "")
            .replace(X265_PARAMS_REGEX, "")
            .replace(PIX_FMT_10BIT_REGEX, "-pix_fmt p010le")
            .replace(PIX_FMT_8BIT_REGEX, "-pix_fmt nv12")
            .replace(WHITESPACE_REGEX, " ")
            .trim()

        if (!hwArgs.contains("-fps_mode") && !hwArgs.contains("-vsync")) {
            hwArgs = hwArgs.replaceFirst("-c:v $hwCodec", "-fps_mode cfr -c:v $hwCodec")
        }
        return hwArgs
    }

    /**
     * Rewrites `libsvtav1` arguments to 4K-safe `libaom-av1` fallback arguments.
     */
    fun buildLibaomFallbackArgs(av1BaseArgs: String, is4KVideo: Boolean): String {
        val aomHasCrf = CRF_FLAG_REGEX.containsMatchIn(av1BaseArgs)
        val aomHasBv = BV_FLAG_REGEX.containsMatchIn(av1BaseArgs)
        val aomTiles = if (is4KVideo) "-tiles 2x2 -lag-in-frames 8" else "-tiles 2x1 -lag-in-frames 12"
        var aomArgs = av1BaseArgs
            .replace("libsvtav1", "libaom-av1")
            .replace(SVTA_PARAMS_REGEX, "")
            .replace(Regex("-preset\\s+\\S+"), "-cpu-used 8 -row-mt 1 $aomTiles")
            .replace(Regex("-profile:v\\s+\\S+"), "")
            .replace(Regex("-level:v\\s+\\S+"), "")
            .replace(Regex("-refs\\s+\\d+"), "")
            .replace(Regex("-bf\\s+\\d+"), "")
            .replace(Regex("-maxrate\\s+\\S+"), "")
            .replace(Regex("-bufsize\\s+\\S+"), "")
        if (aomHasCrf && !aomHasBv) {
            aomArgs = aomArgs.replace("libaom-av1", "libaom-av1 -b:v 0")
        }
        if (!aomArgs.contains("-lag-in-frames")) {
            aomArgs = aomArgs.replace("libaom-av1", "libaom-av1 -cpu-used 8 -row-mt 1 $aomTiles")
        }
        return aomArgs.replace(WHITESPACE_REGEX, " ").trim()
    }

    /**
     * Rewrites `libsvtav1` arguments to `av1_mediacodec` hardware fallback arguments.
     */
    fun buildAv1MediaCodecFallbackArgs(av1BaseArgs: String, srcWidth: Int, srcHeight: Int): String {
        val av1MaxDim = maxOf(srcWidth, srcHeight)
        val av1HwBr = if (av1MaxDim >= 2500) "36M" else if (av1MaxDim in 1..1300) "10M" else "18M"
        return av1BaseArgs
            .replace("libsvtav1", "av1_mediacodec -bitrate_mode vbr")
            .replace(SVTA_PARAMS_REGEX, "")
            .replace(CRF_FLAG_REGEX, "-b:v $av1HwBr")
            .replace(Regex("-preset\\s+\\S+"), "")
            .replace(Regex("-tune\\s+\\S+"), "")
            .replace(Regex("-profile:v\\s+\\S+"), "")
            .replace(Regex("-level:v\\s+\\S+"), "")
            .replace(Regex("-refs\\s+\\d+"), "")
            .replace(Regex("-bf\\s+\\d+"), "")
            .replace(Regex("-maxrate\\s+\\S+"), "")
            .replace(Regex("-bufsize\\s+\\S+"), "")
            .replace(PIX_FMT_10BIT_REGEX, "-pix_fmt p010le")
            .replace(PIX_FMT_8BIT_REGEX, "-pix_fmt nv12")
            .replace(WHITESPACE_REGEX, " ")
            .trim()
    }
}
