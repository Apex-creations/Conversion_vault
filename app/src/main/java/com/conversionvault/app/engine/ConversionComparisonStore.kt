package com.conversionvault.app.engine

import android.content.Context
import android.graphics.BitmapFactory
import android.media.MediaScannerConnection
import androidx.exifinterface.media.ExifInterface
import com.arthenica.ffmpegkit.FFprobeKit
import com.conversionvault.app.data.JobEntity
import com.conversionvault.app.storage.VaultStorageManager
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit

object ConversionComparisonStore {

    private fun getComparisonDir(context: Context): File {
        val dir = File(context.filesDir, "cv_comparisons")
        if (!dir.exists()) dir.mkdirs()
        try {
            val pubLogs = File(VaultStorageManager.getRootDir(context), "Logs")
            if (pubLogs.exists()) {
                val nm = File(pubLogs, ".nomedia")
                if (!nm.exists()) nm.createNewFile()
            }
        } catch (_: Throwable) {}
        return dir
    }

    fun getComparisonFile(context: Context, jobId: String): File {
        val safeId = jobId.replace(Regex("[^a-zA-Z0-9_-]"), "_").ifBlank { "job" }
        return File(getComparisonDir(context), "cmp_$safeId.json")
    }

    fun getGradeCacheDir(context: Context): File {
        val dir = File(context.cacheDir, "cv_grade_cache")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun deleteForJob(context: Context, jobId: String): Boolean {
        return try {
            val deletedPaths = mutableListOf<String>()
            val f = getComparisonFile(context, jobId)
            if (f.exists() && f.isFile && f.delete()) {
                deletedPaths.add(f.absolutePath)
            }
            val safePrefix = jobId.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(28).ifBlank { "job" } + "_"
            val gcDir = getGradeCacheDir(context)
            if (gcDir.exists() && gcDir.isDirectory) {
                gcDir.listFiles()?.forEach { gf ->
                    if (gf.isFile && gf.name.startsWith(safePrefix) && gf.delete()) {
                        deletedPaths.add(gf.absolutePath)
                    }
                }
            }
            if (deletedPaths.isNotEmpty()) {
                try { MediaScannerConnection.scanFile(context, deletedPaths.toTypedArray(), null, null) } catch (_: Throwable) {}
            }
            deletedPaths.isNotEmpty()
        } catch (_: Throwable) {
            false
        }
    }

    fun deleteAllComparisons(context: Context): Int {
        return try {
            val logsRoot = File(VaultStorageManager.getRootDir(context), "Logs")
            val deletedPaths = mutableListOf<String>()
            listOf(getComparisonDir(context), getGradeCacheDir(context), File(logsRoot, "comparisons"), File(logsRoot, "grade_cache")).forEach { dir ->
                if (dir.exists() && dir.isDirectory) {
                    dir.listFiles()?.forEach { file ->
                        if (file.isFile && file.delete()) {
                            deletedPaths.add(file.absolutePath)
                        }
                    }
                }
            }
            if (deletedPaths.isNotEmpty()) {
                try { MediaScannerConnection.scanFile(context, deletedPaths.toTypedArray(), null, null) } catch (_: Throwable) {}
            }
            deletedPaths.size
        } catch (_: Throwable) {
            0
        }
    }

    fun cleanupExpiredLogs(context: Context, retentionDays: Int = 15): Int {
        if (retentionDays <= 0) return 0
        return try {
            val logsDir = File(VaultStorageManager.getRootDir(context), "Logs")
            if (!logsDir.exists() || !logsDir.isDirectory) return 0
            val cutoffMs = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(retentionDays.toLong())
            val deletedPaths = mutableListOf<String>()
            logsDir.walkBottomUp().forEach { f ->
                if (f.isFile) {
                    var refTs = f.lastModified()
                    if (f.extension.equals("json", ignoreCase = true) && f.length() in 1L..512_000L) {
                        try {
                            val captured = JSONObject(f.readText()).optLong("capturedAt", 0L)
                            if (captured > 0L && (refTs <= 0L || captured < refTs)) {
                                refTs = captured
                            }
                        } catch (_: Throwable) {}
                    }
                    if (refTs > 0L && refTs < cutoffMs) {
                        if (f.delete()) {
                            deletedPaths.add(f.absolutePath)
                        }
                    }
                }
            }
            if (deletedPaths.isNotEmpty()) {
                try { MediaScannerConnection.scanFile(context, deletedPaths.toTypedArray(), null, null) } catch (_: Throwable) {}
            }
            deletedPaths.size
        } catch (_: Throwable) {
            0
        }
    }

    fun readSavedSummary(context: Context, jobId: String): JSONObject? {
        return try {
            val f = getComparisonFile(context, jobId)
            if (f.exists() && f.length() > 0L) return JSONObject(f.readText())
            val safeId = jobId.replace(Regex("[^a-zA-Z0-9_-]"), "_").ifBlank { "job" }
            val legacy = File(File(File(VaultStorageManager.getRootDir(context), "Logs"), "comparisons"), "cmp_$safeId.json")
            if (legacy.exists() && legacy.length() > 0L) JSONObject(legacy.readText()) else null
        } catch (_: Throwable) {
            null
        }
    }

    fun captureAndSave(
        context: Context,
        job: JobEntity,
        pipelineMode: String = "",
        elapsedMs: Long = 0L,
        avgFps: Float = 0f,
        avgSpeed: String = "",
        threadsUsed: String = "",
        fallbackReason: String = ""
    ): JSONObject? {
        return try {
            val before = probeSnapshot(job.inputPath, job.mediaType)
            val after = probeSnapshot(job.outputPath, job.mediaType)
            val inSize = before.optLong("sizeBytes", 0L)
            val outSize = after.optLong("sizeBytes", 0L)
            val savedBytes = if (inSize > 0L && outSize > 0L) (inSize - outSize) else 0L
            val savedPct = if (inSize > 0L && outSize > 0L) {
                (savedBytes.toDouble() / inSize.toDouble()) * 100.0
            } else 0.0

            val effPipe = pipelineMode.ifBlank {
                when {
                    job.commandArgs.trim().startsWith("NATIVE_PHOTO:") -> "Native Photo Engine (Skia)"
                    job.commandArgs.contains("-c copy") || (job.commandArgs.contains("-c:v copy") && job.commandArgs.contains("-c:a copy")) -> "Stream Copy (Direct)"
                    job.commandArgs.contains("-c:v copy") && job.commandArgs.contains("-an") -> "Video: Copy · Audio: Muted"
                    job.commandArgs.contains("-c:v copy") -> "Video: Copy · Audio: SW"
                    else -> "Decode: SW · Encode: SW"
                }
            }
            val decodeMode = when {
                effPipe.contains("Decode: HW") -> "Hardware (MediaCodec)"
                effPipe.contains("Stream Copy") -> "Direct Stream Copy"
                effPipe.contains("Video: Copy · Audio: SW") -> "Video: Copy · Audio: CPU"
                effPipe.contains("Video: Copy") -> "Video: Direct Copy"
                effPipe.contains("Native Photo") -> "Native Skia Decoder"
                else -> "Software (CPU)"
            }
            val encodeMode = when {
                effPipe.contains("Encode: HW") -> "Hardware (MediaCodec)"
                effPipe.contains("Stream Copy") -> "Direct Stream Copy"
                effPipe.contains("Video: Copy · Audio: SW") -> "Video: Copy · Audio: CPU"
                effPipe.contains("Video: Copy · Audio: Muted") -> "Video: Copy · Audio Muted"
                effPipe.contains("Native Photo") -> "Native Photo Engine"
                else -> "Software (CPU)"
            }
            val effElapsedMs = if (elapsedMs > 0L) elapsedMs else (job.updatedAt - job.createdAt).coerceAtLeast(0L)
            val effThreads = threadsUsed.ifBlank {
                Regex("-threads\\s+(\\d+)").find(job.commandArgs)?.groupValues?.getOrNull(1) ?: ""
            }
            val runInfo = JSONObject().apply {
                put("pipelineMode", effPipe)
                put("decodeMode", decodeMode)
                put("encodeMode", encodeMode)
                put("elapsedMs", effElapsedMs)
                put("avgFps", if (avgFps > 0f) String.format(Locale.US, "%.1f", avgFps).toDoubleOrNull() ?: 0.0 else job.fps.toDouble())
                put("avgSpeed", avgSpeed.ifBlank { job.speed })
                put("threadsUsed", effThreads)
                put("fallbackReason", fallbackReason)
                put("module", job.module)
                put("completedAt", System.currentTimeMillis())
            }

            val obj = JSONObject().apply {
                put("ok", true)
                put("jobId", job.id)
                put("mediaKind", detectMediaKind(job.outputPath, job.mediaType))
                put("capturedAt", System.currentTimeMillis())
                put("inSizeBytes", inSize)
                put("outSizeBytes", outSize)
                put("savedBytes", savedBytes)
                put("savedPct", String.format(Locale.US, "%.1f", savedPct).toDoubleOrNull() ?: 0.0)
                put("runInfo", runInfo)
                put("before", before)
                put("after", after)
            }
            val target = getComparisonFile(context, job.id)
            target.writeText(obj.toString())
            obj
        } catch (_: Throwable) {
            null
        }
    }

    fun loadOrBuild(context: Context, job: JobEntity): JSONObject {
        readSavedSummary(context, job.id)?.let { return it }
        return captureAndSave(context, job) ?: JSONObject().apply {
            put("ok", false)
            put("error", "Comparison data unavailable")
        }
    }

    private fun detectMediaKind(path: String, mediaType: String): String {
        val ext = File(path).extension.lowercase(Locale.US)
        val mt = mediaType.lowercase(Locale.US)
        if (NativePhotoEngine.isImageExtension(ext) || mt.contains("img") || mt.contains("ima") || mt.contains("photo")) return "photo"
        if (ext in setOf("mp3", "flac", "opus", "m4a", "wav", "ogg", "ac3", "aac", "wma", "mka", "amr", "aiff") || mt.contains("aud")) return "audio"
        return "video"
    }

    private fun prettyCodec(raw: String): String {
        return when (raw.lowercase(Locale.US)) {
            "h264", "avc1" -> "H.264 (AVC)"
            "hevc", "h265", "hvc1", "hev1" -> "HEVC (H.265)"
            "vp9" -> "VP9"
            "av1", "av01" -> "AV1"
            "aac" -> "AAC"
            "opus" -> "Opus"
            "mp3" -> "MP3"
            "flac" -> "FLAC"
            "ac3" -> "AC-3"
            "eac3" -> "E-AC-3"
            "vorbis" -> "Vorbis"
            "pcm_s16le" -> "PCM 16-bit"
            "pcm_s24le" -> "PCM 24-bit"
            else -> raw.uppercase(Locale.US)
        }
    }

    private fun prettyChannels(ch: Int): String {
        return when (ch) {
            1 -> "Mono (1 ch)"
            2 -> "Stereo (2 ch)"
            6 -> "5.1 Surround (6 ch)"
            8 -> "7.1 Surround (8 ch)"
            else -> if (ch > 0) "$ch ch" else ""
        }
    }

    private fun probeSnapshot(path: String, mediaType: String): JSONObject {
        val file = File(path)
        val ext = file.extension.lowercase(Locale.US)
        val exists = file.exists() && file.length() > 0L
        val kind = detectMediaKind(path, mediaType)

        val out = JSONObject().apply {
            put("exists", exists)
            put("path", path)
            put("filename", file.name)
            put("format", ext.uppercase(Locale.US).ifBlank { "UNKNOWN" })
            put("sizeBytes", if (exists) file.length() else 0L)
            put("mediaKind", kind)
        }
        if (!exists) return out

        if (kind == "photo") {
            try {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.absolutePath, bounds)
                var w = bounds.outWidth
                var h = bounds.outHeight
                var colorSpace = "sRGB"
                var exifCount = 0
                var hasGps = false
                try {
                    val ex = ExifInterface(file.absolutePath)
                    val orient = ex.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
                    if (orient == ExifInterface.ORIENTATION_ROTATE_90 || orient == ExifInterface.ORIENTATION_ROTATE_270 ||
                        orient == ExifInterface.ORIENTATION_TRANSPOSE || orient == ExifInterface.ORIENTATION_TRANSVERSE) {
                        val tmp = w; w = h; h = tmp
                    }
                    val cs = ex.getAttribute(ExifInterface.TAG_COLOR_SPACE) ?: ""
                    if (cs == "65535") colorSpace = "Wide-Gamut / Non-sRGB"
                    val checkTags = listOf(
                        ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL, ExifInterface.TAG_DATETIME_ORIGINAL,
                        ExifInterface.TAG_F_NUMBER, ExifInterface.TAG_EXPOSURE_TIME,
                        ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, ExifInterface.TAG_FOCAL_LENGTH,
                        ExifInterface.TAG_SOFTWARE
                    )
                    exifCount = checkTags.count { !ex.getAttribute(it).isNullOrBlank() }
                    hasGps = !ex.getAttribute(ExifInterface.TAG_GPS_LATITUDE).isNullOrBlank() ||
                        !ex.getAttribute(ExifInterface.TAG_GPS_LONGITUDE).isNullOrBlank()
                } catch (_: Throwable) {}
                if (w > 0 && h > 0) {
                    out.put("resolution", "${w}×${h}")
                    out.put("megapixels", String.format(Locale.US, "%.1f MP", (w.toLong() * h.toLong()) / 1_000_000.0))
                }
                out.put("colorSpace", colorSpace)
                out.put("exifSummary", if (exifCount > 0) "$exifCount EXIF tags" else "Stripped / None")
                out.put("gpsStatus", if (hasGps) "Embedded" else "None")
            } catch (_: Throwable) {}
            return out
        }

        // Video or Audio via FFprobe
        try {
            val probe = FFprobeKit.getMediaInformation(file.absolutePath)
            val props = probe.mediaInformation?.allProperties ?: return out
            val fmtObj = props.optJSONObject("format")
            val streams = props.optJSONArray("streams")
            val durSec = fmtObj?.optString("duration", "0")?.toDoubleOrNull() ?: 0.0
            val overallBr = fmtObj?.optString("bit_rate", "0")?.toLongOrNull() ?: 0L
            if (durSec > 0.0) out.put("durationSec", durSec)
            if (overallBr > 0L) out.put("overallBitrate", overallBr)

            var vObj: JSONObject? = null
            var aObj: JSONObject? = null
            if (streams != null) {
                for (i in 0 until streams.length()) {
                    val s = streams.optJSONObject(i) ?: continue
                    val ct = s.optString("codec_type", "")
                    val att = s.optJSONObject("disposition")?.optInt("attached_pic", 0) ?: 0
                    if (ct.equals("video", true) && att != 1 && vObj == null) vObj = s
                    else if (ct.equals("audio", true) && aObj == null) aObj = s
                }
            }

            if (vObj != null) {
                var vw = vObj.optInt("width", 0)
                var vh = vObj.optInt("height", 0)
                var rot = vObj.optJSONObject("tags")?.optString("rotate", "0")?.toIntOrNull() ?: 0
                if (rot == 0) {
                    val sdArr = vObj.optJSONArray("side_data_list")
                    if (sdArr != null) {
                        for (k in 0 until sdArr.length()) {
                            val r = sdArr.optJSONObject(k)?.optInt("rotation", 0) ?: 0
                            if (r != 0) { rot = r; break }
                        }
                    }
                }
                if (Math.abs(rot) % 180 == 90 && vw > 0 && vh > 0) {
                    val tmp = vw; vw = vh; vh = tmp
                }
                if (vw > 0 && vh > 0) out.put("resolution", "${vw}×${vh}")
                val vCodec = vObj.optString("codec_name", "")
                if (vCodec.isNotBlank()) out.put("videoCodec", prettyCodec(vCodec))
                val fpsRaw = vObj.optString("avg_frame_rate", "")
                val fpsVal = if (fpsRaw.contains("/")) {
                    val p = fpsRaw.split("/")
                    val n = p.getOrNull(0)?.toDoubleOrNull() ?: 0.0
                    val d = p.getOrNull(1)?.toDoubleOrNull() ?: 1.0
                    if (d > 0.0) n / d else 0.0
                } else fpsRaw.toDoubleOrNull() ?: 0.0
                if (fpsVal > 0.0) out.put("fps", String.format(Locale.US, "%.2f", fpsVal).replace(Regex("\\.?0+$"), "") + " fps")
                val pixFmt = vObj.optString("pix_fmt", "")
                if (pixFmt.isNotBlank()) {
                    val depth = if (pixFmt.contains("10")) "10-bit" else if (pixFmt.contains("12")) "12-bit" else "8-bit"
                    out.put("pixFmt", "$depth ($pixFmt)")
                }
                val vBr = vObj.optString("bit_rate", "0").toLongOrNull() ?: 0L
                if (vBr > 0L) out.put("videoBitrate", vBr)
            }

            if (aObj != null) {
                val aCodec = aObj.optString("codec_name", "")
                if (aCodec.isNotBlank()) out.put("audioCodec", prettyCodec(aCodec))
                val sr = aObj.optString("sample_rate", "").toIntOrNull() ?: 0
                if (sr > 0) out.put("sampleRate", "${sr} Hz")
                val ch = aObj.optInt("channels", 0)
                if (ch > 0) out.put("channels", prettyChannels(ch))
                val aBr = aObj.optString("bit_rate", "0").toLongOrNull() ?: 0L
                if (aBr > 0L) out.put("audioBitrate", aBr)
                val sFmt = aObj.optString("sample_fmt", "")
                if (sFmt.isNotBlank()) out.put("sampleFmt", sFmt)
            }
        } catch (_: Throwable) {}

        return out
    }
}
