package com.conversionvault.app.bridge

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import androidx.exifinterface.media.ExifInterface
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.webkit.JavascriptInterface
import android.webkit.MimeTypeMap
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFprobeKit
import com.arthenica.ffmpegkit.ReturnCode
import com.conversionvault.app.BuildConfig
import com.conversionvault.app.MainActivity
import com.conversionvault.app.data.JobEntity
import com.conversionvault.app.data.PresetEntity
import com.conversionvault.app.data.VaultDatabase
import com.conversionvault.app.engine.ConversionComparisonStore
import com.conversionvault.app.engine.ConversionForegroundService
import com.conversionvault.app.engine.NativePhotoEngine
import com.conversionvault.app.hardware.HardwareProfiler
import com.conversionvault.app.storage.VaultPathGuard
import com.conversionvault.app.storage.VaultStorageManager
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.io.RandomAccessFile
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch

class AndroidBridge(
    private val activity: MainActivity
) {
    private val context: Context get() = activity.applicationContext
    private val db: VaultDatabase get() = VaultDatabase.getInstance(context)
    private val prefs get() = context.getSharedPreferences("vault_settings", Context.MODE_PRIVATE)
    private val jobPresetsPrefs get() = context.getSharedPreferences("vault_job_presets", Context.MODE_PRIVATE)

    private fun isPluginContext(): Boolean = activity.isViewingPluginPage

    private fun blockedInPluginJson(action: String = "this action"): String =
        JSONObject().put("ok", false).put("error", "Security Guard: $action is blocked in custom HTML plugins").toString()

    private fun escapeFfmpegQuotedPath(path: String): String =
        VaultPathGuard.escapeFfmpegQuotedPath(path)

    private fun sanitizeOutputBaseName(raw: String, fallback: String): String =
        VaultPathGuard.sanitizeOutputBaseName(raw, fallback)

    private fun sanitizeOutputExt(raw: String, fallback: String): String =
        VaultPathGuard.sanitizeOutputExt(raw, fallback)

    @JavascriptInterface
    fun checkEngineHealth(): String {
        return try {
            val today = java.text.SimpleDateFormat("yyyy-MM-dd", Locale.US).format(java.util.Date())
            val savedDay = prefs.getString("engine_health_day", "") ?: ""
            val dirty = prefs.getBoolean("engine_health_dirty", false)
            val savedJson = prefs.getString("engine_health_json", "") ?: ""
            if (!dirty && savedDay == today && savedJson.isNotBlank()) {
                try {
                    val cached = JSONObject(savedJson)
                    if (cached.optBoolean("ok", false)) return savedJson
                } catch (_: Throwable) {}
            }
            val ff = FFmpegKit.execute("-version")
            val fp = FFprobeKit.execute("-version")
            val photo = NativePhotoEngine.checkHealth()
            val ffOk = ReturnCode.isSuccess(ff.returnCode)
            val fpOk = ReturnCode.isSuccess(fp.returnCode)
            val photoOk = photo.optBoolean("ok", false)
            val firstLine = (ff.allLogsAsString ?: "").lines().firstOrNull { it.contains("ffmpeg version", true) } ?: "FFmpeg 8.1 GPL"
            val allOk = ffOk && fpOk && photoOk
            val errParts = mutableListOf<String>()
            if (!ffOk) errParts.add("FFmpeg: ${(ff.allLogsAsString ?: "init failed").take(120)}")
            if (!fpOk) errParts.add("FFprobe: ${(fp.allLogsAsString ?: "init failed").take(120)}")
            if (!photoOk) errParts.add("Photo Engine: ${photo.optString("error", "init failed")}")
            val resStr = JSONObject().apply {
                put("ok", allOk)
                put("ffmpegOk", ffOk)
                put("ffprobeOk", fpOk)
                put("photoEngineOk", photoOk)
                put("photoEngineVersion", photo.optString("version", "Skia + Exif + Heif"))
                put("version", firstLine.take(60))
                put("error", errParts.joinToString(" | ").take(260))
                put("checkedDay", today)
            }.toString()
            prefs.edit()
                .putString("engine_health_json", resStr)
                .putString("engine_health_day", today)
                .putBoolean("engine_health_dirty", !allOk)
                .apply()
            resStr
        } catch (t: Throwable) {
            JSONObject().apply {
                put("ok", false)
                put("ffmpegOk", false)
                put("ffprobeOk", false)
                put("photoEngineOk", false)
                put("version", "Engine Error")
                put("error", "${t.javaClass.simpleName}: ${t.message}" + (t.cause?.let { " | Cause: ${it.javaClass.simpleName}: ${it.message}" } ?: ""))
            }.toString()
        }
    }

    companion object {
        @Volatile
        private var isBenchmarkRunning = false
        private val benchLock = Any()

        fun probeFfmpegEncodersJson(): JSONObject {
            val s = FFmpegKit.execute("-hide_banner -encoders")
            val txt = s.allLogsAsString ?: ""
            val wanted = listOf("libx264", "libx265", "libsvtav1", "libaom-av1", "librav1e", "libvpx-vp9", "av1_mediacodec", "h264_mediacodec", "hevc_mediacodec", "libopus", "aac", "libmp3lame", "flac", "libwebp")
            val found = JSONObject()
            wanted.forEach { enc -> found.put(enc, txt.contains(enc)) }
            return found
        }

        fun runBenchmarkInternal(ctx: Context): String {
            val appCtx = ctx.applicationContext
            val prefs = appCtx.getSharedPreferences("vault_settings", Context.MODE_PRIVATE)
            synchronized(benchLock) {
                if (isBenchmarkRunning) {
                    val cached = prefs.getString("hw_test_json", "") ?: ""
                    if (cached.isNotBlank()) return cached
                }
                isBenchmarkRunning = true
                return try {
                    val maxCores = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)
                    val threads = (prefs.getString("default_threads", "8")?.toIntOrNull() ?: maxCores).coerceIn(1, maxCores)
                    val startNs = System.nanoTime()
                    val session = FFmpegKit.execute("-loglevel error -threads $threads -f lavfi -i testsrc2=size=1920x1080:rate=60 -t 1 -c:v libx264 -preset fast -pix_fmt yuv420p -f null -")
                    val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
                    val ok = ReturnCode.isSuccess(session.returnCode)
                    val fps = if (ok) (60.0 / (elapsedMs / 1000.0)) else 0.0
                    val telemetry = HardwareProfiler.getTelemetry(appCtx, forceRefresh = true)
                    val codecs = telemetry.optJSONObject("codecs") ?: JSONObject()
                    val ffmpegEncoders = try { probeFfmpegEncodersJson() } catch (_: Throwable) { JSONObject() }
                    val measuredFps = String.format(Locale.US, "%.1f", fps).toDouble()
                    val testResult = JSONObject().apply {
                        put("ok", ok)
                        put("fps", measuredFps)
                        put("elapsedMs", elapsedMs)
                        put("threads", threads)
                        put("testedAt", System.currentTimeMillis())
                        put("codecs", codecs)
                        put("ffmpegEncoders", ffmpegEncoders)
                    }
                    if (ok && fps > 0.0) {
                        prefs.edit()
                            .putFloat("bench_fps", fps.toFloat())
                            .putString("hw_test_json", testResult.toString())
                            .apply()
                    }
                    testResult.toString()
                } catch (t: Throwable) {
                    JSONObject().put("ok", false).put("error", t.message ?: "Benchmark failed").toString()
                } finally {
                    isBenchmarkRunning = false
                }
            }
        }
    }

    @JavascriptInterface
    fun getAvailableFfmpegEncoders(): String {
        return try {
            JSONObject().put("ok", true).put("encoders", probeFfmpegEncodersJson()).toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", t.message ?: "Failed").toString()
        }
    }

    @JavascriptInterface
    fun getDeviceTelemetry(): String {
        return HardwareProfiler.getTelemetry(context, forceRefresh = false).toString()
    }

    @JavascriptInterface
    fun runBenchmark(): String {
        return runBenchmarkInternal(context)
    }

    @JavascriptInterface
    fun pickFiles(mode: String, mimeFilter: String) {
        activity.runOnUiThread {
            activity.launchPicker(mode, mimeFilter)
        }
    }

    @JavascriptInterface
    fun pickFile() {
        pickFiles("single", "*/*")
    }

    @JavascriptInterface
    fun pickMultipleFiles() {
        pickFiles("multi", "*/*")
    }

    @JavascriptInterface
    fun pickFolder() {
        pickFiles("folder", "*/*")
    }

    @JavascriptInterface
    fun scanWorkflowInputFolders(specJson: String): String {
        return try {
            val spec = JSONObject(specJson)
            val mode = spec.optString("mode", "none")
            val wantVideo = spec.optBoolean("wantVideo", false)
            val wantAudio = spec.optBoolean("wantAudio", false)
            val wantImage = spec.optBoolean("wantImage", false)
            val vidExts = setOf("mp4", "mkv", "mov", "webm", "avi", "m4v", "ts", "m2ts", "3gp", "flv", "wmv")
            val audExts = setOf("mp3", "m4a", "aac", "wav", "flac", "opus", "ogg", "wma", "aiff", "alac")
            val imgExts = setOf("jpg", "jpeg", "png", "webp", "heic", "heif", "avif", "bmp", "tiff", "tif", "gif", "dng")

            fun classifyCat(name: String): String? {
                val ext = name.substringAfterLast('.', "").lowercase()
                return when {
                    ext in vidExts -> "video"
                    ext in audExts -> "audio"
                    ext in imgExts -> "image"
                    else -> null
                }
            }

            val outArr = JSONArray()
            val seen = HashSet<String>()

            fun addIfAllowed(uriStr: String, pathStr: String, name: String, sizeBytes: Long, folderName: String, allowedCats: Set<String>) {
                if (name.startsWith(".") || name.endsWith(".tmp") || name.endsWith(".part")) return
                val cat = classifyCat(name) ?: return
                if (cat !in allowedCats) return
                val key = if (pathStr.isNotBlank()) pathStr else uriStr
                if (key.isBlank() || !seen.add(key)) return
                outArr.put(JSONObject().apply {
                    put("uri", uriStr)
                    put("name", name)
                    put("sizeBytes", sizeBytes)
                    put("folder", folderName)
                    put("path", pathStr)
                    put("cat", cat)
                })
            }

            fun scanOneDir(dirPath: String, treeUriStr: String, allowedCats: Set<String>) {
                if (allowedCats.isEmpty()) return
                var scannedViaSaf = false
                if (treeUriStr.isNotBlank()) {
                    try {
                        val tree = androidx.documentfile.provider.DocumentFile.fromTreeUri(context, Uri.parse(treeUriStr))
                        if (tree != null && tree.exists() && tree.canRead()) {
                            val folderLbl = tree.name ?: "Input Folder"
                            tree.listFiles().forEach { doc ->
                                if (doc.isFile) {
                                    val nm = doc.name ?: return@forEach
                                    val resolved = VaultStorageManager.resolveInputPath(context, doc.uri.toString())
                                    addIfAllowed(doc.uri.toString(), resolved, nm, doc.length(), folderLbl, allowedCats)
                                }
                            }
                            scannedViaSaf = true
                        }
                    } catch (_: Throwable) {}
                }
                if (!scannedViaSaf && dirPath.isNotBlank()) {
                    try {
                        val fDir = if (dirPath.startsWith("/")) File(dirPath) else File("/storage/emulated/0", dirPath)
                        if (fDir.exists() && fDir.isDirectory) {
                            val folderLbl = fDir.name.ifBlank { "Input Folder" }
                            fDir.listFiles()?.forEach { child ->
                                if (child.isFile) {
                                    val abs = child.absolutePath
                                    addIfAllowed(Uri.fromFile(child).toString(), abs, child.name, child.length(), folderLbl, allowedCats)
                                }
                            }
                        }
                    } catch (_: Throwable) {}
                }
            }

            if (mode == "shared") {
                val allowed = mutableSetOf<String>()
                if (wantVideo) allowed.add("video")
                if (wantAudio) allowed.add("audio")
                if (wantImage) allowed.add("image")
                scanOneDir(spec.optString("sharedDir", ""), spec.optString("sharedTreeUri", ""), allowed)
            } else if (mode == "separate") {
                if (wantVideo) scanOneDir(spec.optString("videoDir", ""), spec.optString("videoTreeUri", ""), setOf("video"))
                if (wantAudio) scanOneDir(spec.optString("audioDir", ""), spec.optString("audioTreeUri", ""), setOf("audio"))
                if (wantImage) scanOneDir(spec.optString("imageDir", ""), spec.optString("imageTreeUri", ""), setOf("image"))
            }

            JSONObject().apply {
                put("ok", true)
                put("count", outArr.length())
                put("files", outArr)
            }.toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", t.message ?: "Scan failed").put("count", 0).put("files", JSONArray()).toString()
        }
    }

    @JavascriptInterface
    fun haptic(kind: String) {
        activity.triggerHaptic(kind)
    }

    @JavascriptInterface
    fun setOledImmersive(enabled: Boolean) {
        activity.setOledImmersive(enabled)
    }

    @JavascriptInterface
    fun setKeepScreenAwake(enabled: Boolean) {
        val allow = !enabled || prefs.getBoolean("keep_screen_awake", true)
        activity.setKeepScreenAwake(enabled && allow)
    }

    @JavascriptInterface
    fun getBatteryOptimizationStatus(): String {
        return JSONObject().put("unrestricted", activity.isBatteryUnrestricted()).toString()
    }

    @JavascriptInterface
    fun getStorageInfo(targetPath: String): String {
        return try {
            val prefs = context.getSharedPreferences("vault_settings", Context.MODE_PRIVATE)
            val fallbackDir = prefs.getString("default_vault_folder", null)
                ?.takeIf { it.isNotBlank() }
                ?: File(Environment.getExternalStorageDirectory(), "ConversionVault").absolutePath
            val raw = targetPath.trim().ifBlank { fallbackDir }
            var checkDir: File? = File(raw)
            if (checkDir != null && checkDir.exists() && checkDir.isFile) {
                checkDir = checkDir.parentFile
            }
            while (checkDir != null && !checkDir.exists()) {
                checkDir = checkDir.parentFile
            }
            if (checkDir == null || !checkDir.exists()) {
                checkDir = try { Environment.getExternalStorageDirectory() } catch (_: Throwable) { context.filesDir }
            }
            val stat = android.os.StatFs(checkDir!!.absolutePath)
            val freeBytes = stat.availableBytes.coerceAtLeast(0L)
            val totalBytes = stat.totalBytes.coerceAtLeast(0L)
            JSONObject()
                .put("ok", true)
                .put("path", checkDir.absolutePath)
                .put("freeBytes", freeBytes)
                .put("freeMB", Math.round((freeBytes / 1048576.0) * 10.0) / 10.0)
                .put("totalBytes", totalBytes)
                .put("totalMB", Math.round((totalBytes / 1048576.0) * 10.0) / 10.0)
                .toString()
        } catch (t: Throwable) {
            JSONObject()
                .put("ok", false)
                .put("freeBytes", -1L)
                .put("freeMB", -1.0)
                .put("error", t.message ?: "Storage check unavailable")
                .toString()
        }
    }

    @JavascriptInterface
    fun getBatteryStatus(): String {
        return try {
            val intent = context.registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
            val level = intent?.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100) ?: 100
            val status = intent?.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1) ?: -1
            val pct = if (level >= 0 && scale > 0) ((level * 100f) / scale).toInt().coerceIn(0, 100) else -1
            val charging = status == android.os.BatteryManager.BATTERY_STATUS_CHARGING ||
                status == android.os.BatteryManager.BATTERY_STATUS_FULL
            JSONObject().put("pct", pct).put("charging", charging).toString()
        } catch (_: Throwable) {
            JSONObject().put("pct", -1).put("charging", false).toString()
        }
    }

    @JavascriptInterface
    fun requestBatteryUnrestricted(): String {
        return try {
            val intent = Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            JSONObject().put("ok", true).toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", t.message ?: "Unable to open App Info").toString()
        }
    }

    @JavascriptInterface
    fun copyToClipboard(text: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        cm.setPrimaryClip(android.content.ClipData.newPlainText("ConversionVault", text))
    }

    @JavascriptInterface
    fun quickProbeFile(uriOrPath: String): String {
        return try {
            val path = VaultStorageManager.resolveInputPath(context, uriOrPath)
            val file = File(path)
            val ext = file.extension.lowercase(Locale.US)
            val sizeBytes = if (file.exists()) file.length() else 0L

            if (NativePhotoEngine.isImageExtension(ext)) {
                var w = 0
                var h = 0
                var mimeType = "image/$ext"
                try {
                    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(file.absolutePath, opts)
                    w = opts.outWidth.coerceAtLeast(0)
                    h = opts.outHeight.coerceAtLeast(0)
                    if (!opts.outMimeType.isNullOrBlank()) mimeType = opts.outMimeType
                } catch (_: Throwable) {}
                var cameraModel = ""
                var hasGps = false
                var exifOrient = "Normal (0°)"
                val allTags = JSONObject()
                var aperture = "—"
                var shutter = "—"
                var iso = "—"
                var focalLen = "—"
                var lensModel = "—"
                var dateTaken = "—"
                var software = "—"
                var colorSpaceLbl = "sRGB"
                var gpsCoords = "None"
                try {
                    val ex = ExifInterface(file.absolutePath)
                    val mk = ex.getAttribute(ExifInterface.TAG_MAKE) ?: ""
                    val md = ex.getAttribute(ExifInterface.TAG_MODEL) ?: ""
                    cameraModel = listOf(mk, md).filter { it.isNotBlank() }.joinToString(" ").trim()
                    val oInt = ex.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
                    exifOrient = when (oInt) {
                        ExifInterface.ORIENTATION_ROTATE_90 -> "90° CW"
                        ExifInterface.ORIENTATION_ROTATE_180 -> "180°"
                        ExifInterface.ORIENTATION_ROTATE_270 -> "270° CW"
                        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> "Flipped Horizontal"
                        ExifInterface.ORIENTATION_FLIP_VERTICAL -> "Flipped Vertical"
                        else -> "Normal (0°)"
                    }
                    if (oInt == ExifInterface.ORIENTATION_ROTATE_90 || oInt == ExifInterface.ORIENTATION_ROTATE_270) {
                        val tmp = w; w = h; h = tmp
                    }
                    ex.getAttribute(ExifInterface.TAG_F_NUMBER)?.let { if (it.isNotBlank()) aperture = "f/$it" }
                    ex.getAttribute(ExifInterface.TAG_EXPOSURE_TIME)?.let {
                        val v = it.toDoubleOrNull()
                        shutter = if (v != null && v > 0 && v < 1.0) "1/${Math.round(1.0 / v)}s" else "${it}s"
                    }
                    ex.getAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY)?.let { if (it.isNotBlank()) iso = "ISO $it" }
                    ex.getAttribute(ExifInterface.TAG_FOCAL_LENGTH)?.let {
                        val fl35 = ex.getAttribute(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM)
                        focalLen = if (!fl35.isNullOrBlank()) "${it}mm (${fl35}mm eq.)" else "${it}mm"
                    }
                    val lMk = ex.getAttribute(ExifInterface.TAG_LENS_MAKE) ?: ""
                    val lMd = ex.getAttribute(ExifInterface.TAG_LENS_MODEL) ?: ""
                    val lFull = listOf(lMk, lMd).filter { it.isNotBlank() }.joinToString(" ").trim()
                    if (lFull.isNotBlank()) lensModel = lFull
                    dateTaken = ex.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL) ?: ex.getAttribute(ExifInterface.TAG_DATETIME) ?: "—"
                    software = ex.getAttribute(ExifInterface.TAG_SOFTWARE) ?: "—"
                    val cs = ex.getAttributeInt(ExifInterface.TAG_COLOR_SPACE, -1)
                    if (cs == 1) colorSpaceLbl = "sRGB"
                    else if (cs == 65535) colorSpaceLbl = "Uncalibrated / Wide Gamut"

                    val latLong = ex.latLong
                    if (latLong != null) {
                        hasGps = true
                        gpsCoords = String.format(Locale.US, "%.5f, %.5f", latLong[0], latLong[1])
                    } else if (!ex.getAttribute(ExifInterface.TAG_GPS_LATITUDE).isNullOrBlank()) {
                        hasGps = true
                        gpsCoords = "GPS Present"
                    }

                    val exifKeys = listOf(
                        "Make" to ExifInterface.TAG_MAKE,
                        "Model" to ExifInterface.TAG_MODEL,
                        "Lens Make" to ExifInterface.TAG_LENS_MAKE,
                        "Lens Model" to ExifInterface.TAG_LENS_MODEL,
                        "Date Taken" to ExifInterface.TAG_DATETIME_ORIGINAL,
                        "Date Modified" to ExifInterface.TAG_DATETIME,
                        "Exposure Time" to ExifInterface.TAG_EXPOSURE_TIME,
                        "Aperture (F-Number)" to ExifInterface.TAG_F_NUMBER,
                        "ISO" to ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,
                        "Focal Length" to ExifInterface.TAG_FOCAL_LENGTH,
                        "35mm Equivalent" to ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM,
                        "Flash" to ExifInterface.TAG_FLASH,
                        "White Balance" to ExifInterface.TAG_WHITE_BALANCE,
                        "Metering Mode" to ExifInterface.TAG_METERING_MODE,
                        "Exposure Bias" to ExifInterface.TAG_EXPOSURE_BIAS_VALUE,
                        "Color Space" to ExifInterface.TAG_COLOR_SPACE,
                        "Orientation" to ExifInterface.TAG_ORIENTATION,
                        "Software" to ExifInterface.TAG_SOFTWARE,
                        "Artist" to ExifInterface.TAG_ARTIST,
                        "Copyright" to ExifInterface.TAG_COPYRIGHT,
                        "Description" to ExifInterface.TAG_IMAGE_DESCRIPTION,
                        "GPS Latitude" to ExifInterface.TAG_GPS_LATITUDE,
                        "GPS Longitude" to ExifInterface.TAG_GPS_LONGITUDE,
                        "GPS Altitude" to ExifInterface.TAG_GPS_ALTITUDE,
                        "GPS Timestamp" to ExifInterface.TAG_GPS_TIMESTAMP,
                        "GPS Datestamp" to ExifInterface.TAG_GPS_DATESTAMP
                    )
                    exifKeys.forEach { (label, tag) ->
                        val v = ex.getAttribute(tag)
                        if (!v.isNullOrBlank()) allTags.put(label, v)
                    }
                } catch (_: Throwable) {}
                val mp = if (w > 0 && h > 0) String.format(Locale.US, "%.2f MP", (w.toDouble() * h.toDouble()) / 1_000_000.0) else "—"
                return JSONObject().apply {
                    put("ok", true)
                    put("path", path)
                    put("filename", file.name)
                    put("format", ext.uppercase(Locale.US))
                    put("mimeType", mimeType)
                    put("durationSec", 0.0)
                    put("sizeBytes", sizeBytes)
                    put("bitrate", 0L)
                    put("streamCount", 1)
                    put("subtitleCount", 0)
                    put("videoCodec", ext.uppercase(Locale.US))
                    put("videoProfile", "—")
                    put("pixFmt", colorSpaceLbl)
                    put("width", w)
                    put("height", h)
                    put("orientation", exifOrient)
                    put("megapixels", mp)
                    put("fps", 0.0)
                    put("colorSpace", colorSpaceLbl)
                    put("audioCodec", "None")
                    put("sampleRate", "—")
                    put("channels", 0)
                    put("audioBitrate", 0L)
                    put("cameraModel", cameraModel)
                    put("lensModel", lensModel)
                    put("aperture", aperture)
                    put("shutter", shutter)
                    put("iso", iso)
                    put("focalLength", focalLen)
                    put("dateTaken", dateTaken)
                    put("software", software)
                    put("gpsCoords", gpsCoords)
                    put("exifOrientation", exifOrient)
                    put("hasGps", hasGps)
                    put("allTags", allTags)
                    put("tagsCount", allTags.length())
                    put("tagsSummary", if (allTags.length() > 0) "${allTags.length()} EXIF tags detected" else "No EXIF metadata detected")
                }.toString()
            }

            val mmr = MediaMetadataRetriever()
            try {
                mmr.setDataSource(file.absolutePath)
                val durMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                val rawW = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                val rawH = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                val rotDeg = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                val swapDims = (kotlin.math.abs(rotDeg) % 180 == 90)
                val w = if (swapDims) rawH else rawW
                val h = if (swapDims) rawW else rawH
                val orientLbl = when {
                    w > 0 && h > 0 && h > w -> "Portrait ($rotDeg°)"
                    w > 0 && h > 0 && w > h -> "Landscape ($rotDeg°)"
                    w > 0 && h > 0 -> "Square ($rotDeg°)"
                    else -> "$rotDeg°"
                }
                val br = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull() ?: 0L
                val fps = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)?.toDoubleOrNull() ?: 0.0
                val mime = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE) ?: ext
                val sr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) (mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_SAMPLERATE) ?: "—") else "—"
                val isAudio = mime.startsWith("audio/", true) || w == 0
                JSONObject().apply {
                    put("ok", true)
                    put("path", path)
                    put("filename", file.name)
                    put("format", ext.uppercase(Locale.US))
                    put("durationSec", durMs / 1000.0)
                    put("sizeBytes", sizeBytes)
                    put("bitrate", br)
                    put("streamCount", if (isAudio) 1 else 2)
                    put("subtitleCount", 0)
                    put("probePartial", true)
                    put("videoCodec", if (isAudio) "None" else "Unknown")
                    put("videoProfile", "—")
                    put("pixFmt", "—")
                    put("width", w)
                    put("height", h)
                    put("rotation", rotDeg)
                    put("orientation", orientLbl)
                    put("fps", if (fps > 0.0) fps else 0.0)
                    put("colorSpace", "—")
                    put("audioCodec", if (isAudio) ext.uppercase(Locale.US) else "Unknown")
                    put("sampleRate", sr)
                    put("channels", if (isAudio) 2 else 0)
                    put("audioBitrate", if (isAudio) br else 0L)
                    put("hasGps", false)
                    put("tagsSummary", "MIME: $mime")
                }.toString()
            } finally {
                try { mmr.release() } catch (_: Throwable) {}
            }
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", "${t.javaClass.simpleName}: ${t.message}").toString()
        }
    }

    @JavascriptInterface
    fun deepInspectFile(uriOrPath: String): String {
        if (prefs.getBoolean("keep_screen_awake", true)) activity.setKeepScreenAwake(true)
        return try {
            val path = VaultStorageManager.resolveInputPath(context, uriOrPath)
            val file = File(path)
            val ext = file.extension.lowercase(Locale.US)
            val isPhotoExt = NativePhotoEngine.isImageExtension(ext)
            val isAudioExt = ext in setOf("mp3", "flac", "opus", "m4a", "wav", "ogg", "ac3", "aac", "wma", "amr", "aiff", "mka")

            val infoSession = FFprobeKit.getMediaInformation(path)
            val info = infoSession.mediaInformation
            val rawProps = info?.allProperties ?: JSONObject()

            val streamsArr = rawProps.optJSONArray("streams") ?: JSONArray()
            var hasRealVideo = false
            var hasAudio = false
            for (i in 0 until streamsArr.length()) {
                val s = streamsArr.optJSONObject(i) ?: continue
                val cType = s.optString("codec_type", "")
                val disp = s.optJSONObject("disposition")
                val attachedPic = disp?.optInt("attached_pic", 0) ?: 0
                val cName = s.optString("codec_name", "").lowercase(Locale.US)
                if (cType.equals("video", true) && attachedPic != 1) {
                    if (!isPhotoExt && cName !in setOf("mjpeg", "png", "webp", "bmp", "gif", "tiff")) {
                        hasRealVideo = true
                    } else if (!isPhotoExt && !isAudioExt) {
                        hasRealVideo = true
                    }
                } else if (cType.equals("audio", true)) {
                    hasAudio = true
                }
            }

            val mediaKind = when {
                isPhotoExt -> "photo"
                hasRealVideo -> "video"
                isAudioExt || hasAudio -> "audio"
                else -> "video"
            }

            val exifObj = JSONObject()
            if (mediaKind == "photo") {
                var w = 0
                var h = 0
                var mimeType = "image/$ext"
                var bitmapConfig = "—"
                var colorSpaceName = "sRGB"
                var hasAlpha = ext in setOf("png", "webp", "gif", "avif")
                try {
                    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(file.absolutePath, opts)
                    w = opts.outWidth.coerceAtLeast(0)
                    h = opts.outHeight.coerceAtLeast(0)
                    if (!opts.outMimeType.isNullOrBlank()) mimeType = opts.outMimeType
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        opts.outConfig?.name?.let { bitmapConfig = it }
                        opts.outColorSpace?.name?.let { colorSpaceName = it }
                    }
                } catch (_: Throwable) {}

                val rawTags = JSONObject()
                var cameraModel = "—"
                var lensModel = "—"
                var aperture = "—"
                var shutterSpeed = "—"
                var iso = "—"
                var focalLength = "—"
                var exposureProgram = "—"
                var exposureBias = "—"
                var meteringMode = "—"
                var whiteBalance = "—"
                var flash = "—"
                var orientation = "Normal (0°)"
                var dateTaken = "—"
                var dateDigitized = "—"
                var software = "—"
                var gpsCoords = "None"
                var hasGps = false

                try {
                    val ex = ExifInterface(file.absolutePath)
                    val mk = ex.getAttribute(ExifInterface.TAG_MAKE) ?: ""
                    val md = ex.getAttribute(ExifInterface.TAG_MODEL) ?: ""
                    val cam = listOf(mk, md).filter { it.isNotBlank() }.joinToString(" ").trim()
                    if (cam.isNotBlank()) cameraModel = cam

                    val lMk = ex.getAttribute(ExifInterface.TAG_LENS_MAKE) ?: ""
                    val lMd = ex.getAttribute(ExifInterface.TAG_LENS_MODEL) ?: ""
                    val lens = listOf(lMk, lMd).filter { it.isNotBlank() }.joinToString(" ").trim()
                    if (lens.isNotBlank()) lensModel = lens

                    ex.getAttribute(ExifInterface.TAG_F_NUMBER)?.takeIf { it.isNotBlank() }?.let { aperture = "f/$it" }
                    ex.getAttribute(ExifInterface.TAG_EXPOSURE_TIME)?.takeIf { it.isNotBlank() }?.let {
                        val v = it.toDoubleOrNull()
                        shutterSpeed = if (v != null && v > 0.0 && v < 1.0) "1/${Math.round(1.0 / v)}s" else "${it}s"
                    }
                    ex.getAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY)?.takeIf { it.isNotBlank() }?.let { iso = "ISO $it" }
                    ex.getAttribute(ExifInterface.TAG_FOCAL_LENGTH)?.takeIf { it.isNotBlank() }?.let { fl ->
                        val flNum = if (fl.contains("/")) {
                            val parts = fl.split("/")
                            val a = parts.getOrNull(0)?.toDoubleOrNull() ?: 0.0
                            val b = parts.getOrNull(1)?.toDoubleOrNull() ?: 1.0
                            if (b != 0.0) String.format(Locale.US, "%.1f", a / b) else fl
                        } else fl
                        val fl35 = ex.getAttribute(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM)
                        focalLength = if (!fl35.isNullOrBlank()) "${flNum}mm (${fl35}mm eq.)" else "${flNum}mm"
                    }

                    val epInt = ex.getAttributeInt(ExifInterface.TAG_EXPOSURE_PROGRAM, -1)
                    exposureProgram = when (epInt) {
                        1 -> "Manual"
                        2 -> "Normal Program"
                        3 -> "Aperture Priority"
                        4 -> "Shutter Priority"
                        5 -> "Creative"
                        6 -> "Action"
                        7 -> "Portrait"
                        8 -> "Landscape"
                        else -> "—"
                    }
                    ex.getAttribute(ExifInterface.TAG_EXPOSURE_BIAS_VALUE)?.takeIf { it.isNotBlank() }?.let { exposureBias = "$it EV" }

                    val mmInt = ex.getAttributeInt(ExifInterface.TAG_METERING_MODE, -1)
                    meteringMode = when (mmInt) {
                        1 -> "Average"
                        2 -> "Center-Weighted"
                        3 -> "Spot"
                        4 -> "Multi-Spot"
                        5 -> "Pattern / Multi-Segment"
                        6 -> "Partial"
                        else -> "—"
                    }
                    val wbInt = ex.getAttributeInt(ExifInterface.TAG_WHITE_BALANCE, -1)
                    whiteBalance = when (wbInt) {
                        0 -> "Auto"
                        1 -> "Manual"
                        else -> "—"
                    }
                    val flInt = ex.getAttributeInt(ExifInterface.TAG_FLASH, -1)
                    flash = when {
                        flInt < 0 -> "—"
                        (flInt and 1) == 1 -> "Fired"
                        else -> "Did Not Fire"
                    }

                    val oInt = ex.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
                    orientation = when (oInt) {
                        ExifInterface.ORIENTATION_ROTATE_90 -> "90° CW"
                        ExifInterface.ORIENTATION_ROTATE_180 -> "180°"
                        ExifInterface.ORIENTATION_ROTATE_270 -> "270° CW"
                        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> "Flipped Horizontal"
                        ExifInterface.ORIENTATION_FLIP_VERTICAL -> "Flipped Vertical"
                        else -> "Normal (0°)"
                    }
                    if (oInt == ExifInterface.ORIENTATION_ROTATE_90 || oInt == ExifInterface.ORIENTATION_ROTATE_270) {
                        val tmp = w; w = h; h = tmp
                    }

                    dateTaken = ex.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)
                        ?: ex.getAttribute(ExifInterface.TAG_DATETIME) ?: "—"
                    dateDigitized = ex.getAttribute(ExifInterface.TAG_DATETIME_DIGITIZED) ?: "—"
                    software = ex.getAttribute(ExifInterface.TAG_SOFTWARE)?.takeIf { it.isNotBlank() } ?: "—"

                    val ll = ex.latLong
                    if (ll != null) {
                        hasGps = true
                        val alt = ex.getAltitude(Double.NaN)
                        val altStr = if (!alt.isNaN()) String.format(Locale.US, " · %.1fm", alt) else ""
                        gpsCoords = String.format(Locale.US, "%.5f, %.5f%s", ll[0], ll[1], altStr)
                    } else {
                        val lat = ex.getAttribute(ExifInterface.TAG_GPS_LATITUDE)
                        if (!lat.isNullOrBlank()) {
                            hasGps = true
                            val lon = ex.getAttribute(ExifInterface.TAG_GPS_LONGITUDE) ?: ""
                            gpsCoords = "$lat $lon".trim()
                        }
                    }

                    val dumpKeys = listOf(
                        ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL, ExifInterface.TAG_LENS_MAKE,
                        ExifInterface.TAG_LENS_MODEL, ExifInterface.TAG_SOFTWARE, ExifInterface.TAG_ARTIST,
                        ExifInterface.TAG_COPYRIGHT, ExifInterface.TAG_IMAGE_DESCRIPTION, ExifInterface.TAG_USER_COMMENT,
                        ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_DATETIME_DIGITIZED, ExifInterface.TAG_DATETIME,
                        ExifInterface.TAG_SUBSEC_TIME_ORIGINAL, ExifInterface.TAG_OFFSET_TIME_ORIGINAL,
                        ExifInterface.TAG_F_NUMBER, ExifInterface.TAG_EXPOSURE_TIME, ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,
                        ExifInterface.TAG_FOCAL_LENGTH, ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM,
                        ExifInterface.TAG_COLOR_SPACE, ExifInterface.TAG_X_RESOLUTION, ExifInterface.TAG_Y_RESOLUTION
                    )
                    for (tk in dumpKeys) {
                        val v = ex.getAttribute(tk)
                        if (!v.isNullOrBlank()) rawTags.put(tk, v)
                    }
                    if (hasGps) rawTags.put("GPSCoordinates", gpsCoords)
                } catch (_: Throwable) {}

                exifObj.apply {
                    put("width", w)
                    put("height", h)
                    put("mimeType", mimeType)
                    put("bitmapConfig", bitmapConfig)
                    put("colorSpace", colorSpaceName)
                    put("hasAlpha", hasAlpha)
                    put("cameraModel", cameraModel)
                    put("lensModel", lensModel)
                    put("aperture", aperture)
                    put("shutterSpeed", shutterSpeed)
                    put("iso", iso)
                    put("focalLength", focalLength)
                    put("exposureProgram", exposureProgram)
                    put("exposureBias", exposureBias)
                    put("meteringMode", meteringMode)
                    put("whiteBalance", whiteBalance)
                    put("flash", flash)
                    put("orientation", orientation)
                    put("dateTaken", dateTaken)
                    put("dateDigitized", dateDigitized)
                    put("software", software)
                    put("gpsCoords", gpsCoords)
                    put("hasGps", hasGps)
                    put("rawTags", rawTags)
                }
            }

            val devTel = try { HardwareProfiler.collectTelemetry(context) } catch (_: Throwable) { JSONObject() }

            JSONObject().apply {
                put("ok", true)
                put("mediaKind", mediaKind)
                put("path", path)
                put("filename", file.name)
                put("extension", ext)
                put("sizeBytes", if (file.exists()) file.length() else 0L)
                put("lastModified", if (file.exists()) file.lastModified() else 0L)
                put("ffprobe", rawProps)
                put("exif", exifObj)
                put("deviceCodecs", devTel)
            }.toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", "${t.javaClass.simpleName}: ${t.message}").toString()
        } finally {
            activity.setKeepScreenAwake(false)
        }
    }

    @JavascriptInterface
    fun probeFile(uriOrPath: String): String {
        return try {
        val path = VaultStorageManager.resolveInputPath(context, uriOrPath)
        val file = File(path)
        if (NativePhotoEngine.isImageExtension(file.extension)) {
            val fastPhoto = quickProbeFile(path)
            if (JSONObject(fastPhoto).optBoolean("ok", false)) return fastPhoto
        }
        val infoSession = FFprobeKit.getMediaInformation(path)
        val info = infoSession.mediaInformation
        return if (info != null) {
            val rawProps = info.allProperties ?: JSONObject()
            val streamsArr = rawProps.optJSONArray("streams") ?: JSONArray()
            var vObj: JSONObject? = null
            var bestVPixels = -1L
            var aObj: JSONObject? = null
            var subCount = 0
            for (i in 0 until streamsArr.length()) {
                val s = streamsArr.optJSONObject(i) ?: continue
                val cType = s.optString("codec_type", "")
                if (cType.equals("video", true)) {
                    val px = s.optInt("width", 0).toLong() * s.optInt("height", 0).toLong()
                    if (vObj == null || px > bestVPixels) {
                        vObj = s
                        bestVPixels = px
                    }
                }
                else if (cType.equals("audio", true) && aObj == null) aObj = s
                else if (cType.equals("subtitle", true)) subCount++
            }

            fun parseFracFps(s: String): Double {
                if (s.isBlank()) return 0.0
                return if (s.contains("/")) {
                    val p = s.split("/")
                    val num = p.getOrNull(0)?.toDoubleOrNull() ?: 0.0
                    val den = p.getOrNull(1)?.toDoubleOrNull() ?: 1.0
                    if (den > 0.0) num / den else 0.0
                } else {
                    s.toDoubleOrNull() ?: 0.0
                }
            }
            val avgFpsVal = parseFracFps(vObj?.optString("avg_frame_rate", "") ?: "")
            val rFpsVal = parseFracFps(vObj?.optString("r_frame_rate", "") ?: "")
            val fpsVal = if (avgFpsVal > 0.0) avgFpsVal else rFpsVal
            val isNtscStandard = (kotlin.math.abs(avgFpsVal - 23.976) < 0.03 && kotlin.math.abs(rFpsVal - 24.0) < 0.05) ||
                (kotlin.math.abs(avgFpsVal - 29.97) < 0.03 && kotlin.math.abs(rFpsVal - 30.0) < 0.05) ||
                (kotlin.math.abs(avgFpsVal - 59.94) < 0.05 && kotlin.math.abs(rFpsVal - 60.0) < 0.05)
            val nbFramesVal = vObj?.optString("nb_frames", "")?.toDoubleOrNull() ?: 0.0
            val vDurProbe = vObj?.optString("duration", "")?.toDoubleOrNull() ?: (rawProps.optJSONObject("format")?.optString("duration", "")?.toDoubleOrNull() ?: 0.0)
            val estFpsFromFrames = if (nbFramesVal > 10.0 && vDurProbe > 0.5) (nbFramesVal / vDurProbe) else 0.0
            val refAvgFps = if (avgFpsVal > 0.0) avgFpsVal else estFpsFromFrames
            val isVfrVal = (refAvgFps > 0.0 && rFpsVal > 0.0 && !isNtscStandard && kotlin.math.abs(refAvgFps - rFpsVal) > 0.12) ||
                (avgFpsVal == 0.0 && rFpsVal >= 500.0)

            val fmtObj = rawProps.optJSONObject("format") ?: JSONObject()
            val allTags = JSONObject()
            val tagKeys = mutableListOf<String>()
            var hasGps = false
            fun collectTags(obj: JSONObject?, prefix: String = "") {
                if (obj == null) return
                val it = obj.keys()
                while (it.hasNext()) {
                    val k = it.next()
                    val v = obj.optString(k, "")
                    if (v.isBlank()) continue
                    if (k.contains("location", true) || k.contains("gps", true)) hasGps = true
                    val fullK = if (prefix.isBlank()) k else "$prefix.$k"
                    allTags.put(fullK, v)
                    if (tagKeys.size < 6) tagKeys.add("$fullK: $v")
                }
            }
            collectTags(fmtObj.optJSONObject("tags"))
            collectTags(vObj?.optJSONObject("tags"), "video")
            collectTags(aObj?.optJSONObject("tags"), "audio")

            val pixFmt = vObj?.optString("pix_fmt", "—")?.ifBlank { "—" } ?: "—"
            val chromaSub = when {
                pixFmt.contains("444") -> "4:4:4"
                pixFmt.contains("422") -> "4:2:2"
                pixFmt.contains("420") -> "4:2:0"
                pixFmt.contains("rgb", true) || pixFmt.contains("bgr", true) -> "RGB"
                else -> "—"
            }
            val bitDepth = when {
                pixFmt.contains("12") -> "12-bit"
                pixFmt.contains("10") -> "10-bit"
                pixFmt != "—" -> "8-bit"
                else -> "—"
            }
            val vCodecName = vObj?.optString("codec_name", "None")?.ifBlank { "None" } ?: "None"
            val hasBFrames = vObj?.optInt("has_b_frames", -1) ?: -1
            val refs = vObj?.optInt("refs", -1) ?: -1
            val frameStructure = when {
                vObj == null -> "—"
                vCodecName in listOf("prores", "mjpeg", "dnxhd", "png", "rawvideo") -> "Intra-Frame (All-I)"
                hasBFrames == 0 && refs == 1 -> "Intra / Low-Delay GOP"
                hasBFrames >= 0 -> "Inter-Frame (GOP · ${hasBFrames} B-frames)"
                else -> "Inter-Frame (GOP)"
            }
            val vLevelRaw = vObj?.optInt("level", -1) ?: -1
            val vLevelStr = if (vLevelRaw > 0) String.format(Locale.US, "L%.1f", vLevelRaw / 10.0) else "—"
            val fieldOrderRaw = vObj?.optString("field_order", "") ?: ""
            val fieldOrder = when {
                fieldOrderRaw.equals("progressive", true) || fieldOrderRaw.isBlank() -> "Progressive"
                else -> "Interlaced ($fieldOrderRaw)"
            }
            val colorRangeRaw = vObj?.optString("color_range", "") ?: ""
            val colorRange = when (colorRangeRaw.lowercase(Locale.US)) {
                "tv", "mpeg" -> "TV Limited (16–235)"
                "pc", "jpeg" -> "PC Full (0–255)"
                else -> if (colorRangeRaw.isBlank()) "—" else colorRangeRaw
            }
            val chaptersArr = rawProps.optJSONArray("chapters")
            val extLow = file.extension.lowercase(Locale.US)
            val exactFmtName = when (extLow) {
                "mp4" -> "MP4"
                "m4v" -> "M4V"
                "mov" -> "MOV"
                "mkv" -> "MKV"
                "webm" -> "WebM"
                "avi" -> "AVI"
                "ts", "m2ts" -> "MPEG-TS"
                "flv" -> "FLV"
                "3gp" -> "3GP"
                "mp3" -> "MP3"
                "m4a" -> "M4A"
                "opus" -> "Opus"
                "ogg" -> "OGG"
                "flac" -> "FLAC"
                "wav" -> "WAV"
                "aac" -> "AAC"
                else -> if (extLow.isNotBlank()) extLow.uppercase(Locale.US) else (info.format ?: fmtObj.optString("format_name", "unknown"))
            }
            var vRotDeg = vObj?.optJSONObject("tags")?.optString("rotate", "")?.toIntOrNull() ?: 0
            if (vRotDeg == 0) {
                val sdArr = vObj?.optJSONArray("side_data_list")
                if (sdArr != null) {
                    for (si in 0 until sdArr.length()) {
                        val sd = sdArr.optJSONObject(si) ?: continue
                        if (sd.has("rotation")) {
                            vRotDeg = sd.optInt("rotation", 0)
                            break
                        }
                    }
                }
            }
            val rawVW = vObj?.optInt("width", 0) ?: 0
            val rawVH = vObj?.optInt("height", 0) ?: 0
            val swapV = (kotlin.math.abs(vRotDeg) % 180 == 90)
            val dispVW = if (swapV) rawVH else rawVW
            val dispVH = if (swapV) rawVW else rawVH
            val vOrientLbl = when {
                dispVW > 0 && dispVH > 0 && dispVH > dispVW -> "Portrait ($vRotDeg°)"
                dispVW > 0 && dispVH > 0 && dispVW > dispVH -> "Landscape ($vRotDeg°)"
                dispVW > 0 && dispVH > 0 -> "Square ($vRotDeg°)"
                else -> "$vRotDeg°"
            }

            JSONObject().apply {
                put("ok", true)
                put("path", path)
                put("filename", file.name)
                put("format", exactFmtName)
                put("formatLongName", fmtObj.optString("format_long_name", "—"))
                put("startTime", fmtObj.optString("start_time", "0.0s"))
                put("durationSec", info.duration?.toDoubleOrNull() ?: fmtObj.optString("duration", "0").toDoubleOrNull() ?: 0.0)
                put("sizeBytes", info.size?.toLongOrNull() ?: file.length())
                put("bitrate", info.bitrate?.toLongOrNull() ?: fmtObj.optString("bit_rate", "0").toLongOrNull() ?: 0L)
                put("streamCount", streamsArr.length())
                put("subtitleCount", subCount)
                put("chapterCount", chaptersArr?.length() ?: 0)
                put("videoCodec", vCodecName)
                put("videoCodecLong", vObj?.optString("codec_long_name", "—") ?: "—")
                put("videoProfile", vObj?.optString("profile", "—")?.ifBlank { "—" } ?: "—")
                put("videoLevel", vLevelStr)
                put("pixFmt", pixFmt)
                put("chromaSubsampling", chromaSub)
                put("chromaLocation", vObj?.optString("chroma_location", "—")?.ifBlank { "—" } ?: "—")
                put("bitDepth", bitDepth)
                put("frameStructure", frameStructure)
                put("hasBFrames", hasBFrames)
                put("refs", refs)
                put("fieldOrder", fieldOrder)
                put("nbFrames", vObj?.optString("nb_frames", "—")?.ifBlank { "—" } ?: "—")
                put("timeBase", vObj?.optString("time_base", "—")?.ifBlank { "—" } ?: "—")
                put("sar", vObj?.optString("sample_aspect_ratio", "—")?.ifBlank { "—" } ?: "—")
                put("dar", vObj?.optString("display_aspect_ratio", "—")?.ifBlank { "—" } ?: "—")
                put("videoBitrate", vObj?.optString("bit_rate", "0")?.toLongOrNull() ?: 0L)
                put("width", dispVW)
                put("height", dispVH)
                put("rotation", vRotDeg)
                put("orientation", vOrientLbl)
                put("fps", fpsVal)
                put("isVfr", isVfrVal)
                val cTrc = vObj?.optString("color_transfer", "") ?: ""
                val cPri = vObj?.optString("color_primaries", "") ?: ""
                val isHdrVal = bitDepth == "10-bit" || bitDepth == "12-bit" || cTrc.contains("smpte2084", true) || cTrc.contains("arib-std-b67", true) || cPri.contains("bt2020", true)
                val isInterlacedVal = fieldOrder.startsWith("Interlaced", true)
                put("isHdr", isHdrVal)
                put("isInterlaced", isInterlacedVal)
                put("colorSpace", vObj?.optString("color_space", "—")?.ifBlank { "—" } ?: "—")
                put("colorTransfer", vObj?.optString("color_transfer", "—")?.ifBlank { "—" } ?: "—")
                put("colorPrimaries", vObj?.optString("color_primaries", "—")?.ifBlank { "—" } ?: "—")
                put("colorRange", colorRange)
                put("audioCodec", aObj?.optString("codec_name", "None")?.ifBlank { "None" } ?: "None")
                put("audioCodecLong", aObj?.optString("codec_long_name", "—") ?: "—")
                put("audioProfile", aObj?.optString("profile", "—")?.ifBlank { "—" } ?: "—")
                put("audioSampleFmt", aObj?.optString("sample_fmt", "—")?.ifBlank { "—" } ?: "—")
                put("audioBitsPerSample", aObj?.optInt("bits_per_sample", 0) ?: 0)
                put("channelLayout", aObj?.optString("channel_layout", "—")?.ifBlank { "—" } ?: "—")
                put("sampleRate", aObj?.optString("sample_rate", "—")?.ifBlank { "—" } ?: "—")
                put("channels", aObj?.optInt("channels", 0) ?: 0)
                put("audioBitrate", aObj?.optString("bit_rate", "0")?.toLongOrNull() ?: 0L)
                put("allTags", allTags)
                put("tagsCount", allTags.length())
                var finalW = dispVW
                var finalH = dispVH
                var cameraModel = ""
                var exifOrient = ""
                var gpsCoords = ""
                var dateTaken = ""
                if (NativePhotoEngine.isImageExtension(file.extension)) {
                    try {
                        if (finalW <= 0 || finalH <= 0) {
                            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                            BitmapFactory.decodeFile(file.absolutePath, opts)
                            if (opts.outWidth > 0 && opts.outHeight > 0) {
                                finalW = opts.outWidth
                                finalH = opts.outHeight
                            }
                        }
                        val ex = ExifInterface(file.absolutePath)
                        val mk = ex.getAttribute(ExifInterface.TAG_MAKE) ?: ""
                        val md = ex.getAttribute(ExifInterface.TAG_MODEL) ?: ""
                        cameraModel = listOf(mk, md).filter { it.isNotBlank() }.joinToString(" ").trim()
                        val dtOrig = ex.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL) ?: ex.getAttribute(ExifInterface.TAG_DATETIME) ?: ""
                        dateTaken = dtOrig.trim()
                        val ll = ex.latLong
                        if (ll != null) {
                            hasGps = true
                            gpsCoords = String.format(Locale.US, "%.5f, %.5f", ll[0], ll[1])
                        } else {
                            val lat = ex.getAttribute(ExifInterface.TAG_GPS_LATITUDE)
                            if (!lat.isNullOrBlank()) {
                                hasGps = true
                                val lon = ex.getAttribute(ExifInterface.TAG_GPS_LONGITUDE) ?: ""
                                gpsCoords = "$lat $lon".trim()
                            }
                        }
                        val orientInt = ex.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
                        exifOrient = when (orientInt) {
                            ExifInterface.ORIENTATION_ROTATE_90 -> "90° CW"
                            ExifInterface.ORIENTATION_ROTATE_180 -> "180°"
                            ExifInterface.ORIENTATION_ROTATE_270 -> "270° CW"
                            else -> "Normal (0°)"
                        }
                        val lens = ex.getAttribute(ExifInterface.TAG_LENS_MODEL) ?: ""
                        val ap = ex.getAttribute(ExifInterface.TAG_F_NUMBER)?.let { "f/$it" } ?: ""
                        val exp = ex.getAttribute(ExifInterface.TAG_EXPOSURE_TIME)?.toDoubleOrNull()?.let { s ->
                            if (s > 0 && s < 1.0) "1/${Math.round(1.0 / s)}s" else "${s}s"
                        } ?: ""
                        val isoVal = ex.getAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY) ?: ex.getAttribute(ExifInterface.TAG_ISO_SPEED) ?: ""
                        val fl = ex.getAttribute(ExifInterface.TAG_FOCAL_LENGTH)?.let { rawFl ->
                            val pts = rawFl.split("/")
                            if (pts.size == 2 && (pts[1].toDoubleOrNull() ?: 0.0) > 0.0) {
                                String.format(Locale.US, "%.1f mm", (pts[0].toDoubleOrNull() ?: 0.0) / pts[1].toDouble())
                            } else rawFl
                        } ?: ""
                        val sw = ex.getAttribute(ExifInterface.TAG_SOFTWARE) ?: ""
                        val art = ex.getAttribute(ExifInterface.TAG_ARTIST) ?: ""
                        val cpy = ex.getAttribute(ExifInterface.TAG_COPYRIGHT) ?: ""
                        val flashRaw = ex.getAttribute(ExifInterface.TAG_FLASH) ?: ""
                        val wbRaw = ex.getAttribute(ExifInterface.TAG_WHITE_BALANCE) ?: ""
                        if (cameraModel.isNotBlank()) allTags.put("CameraModel", cameraModel)
                        if (lens.isNotBlank()) allTags.put("LensModel", lens)
                        if (ap.isNotBlank()) allTags.put("Aperture", ap)
                        if (exp.isNotBlank()) allTags.put("ShutterSpeed", exp)
                        if (isoVal.isNotBlank()) allTags.put("ISO", isoVal)
                        if (fl.isNotBlank()) allTags.put("FocalLength", fl)
                        if (sw.isNotBlank()) allTags.put("Software", sw)
                        if (art.isNotBlank()) allTags.put("Artist", art)
                        if (cpy.isNotBlank()) allTags.put("Copyright", cpy)
                        if (flashRaw.isNotBlank()) allTags.put("Flash", flashRaw)
                        if (wbRaw.isNotBlank()) allTags.put("WhiteBalance", wbRaw)
                        if (dateTaken.isNotBlank()) allTags.put("DateTimeOriginal", dateTaken)
                        if (gpsCoords.isNotBlank()) allTags.put("GPSCoordinates", gpsCoords)
                        put("lensModel", lens)
                        put("aperture", ap)
                        put("shutter", exp)
                        put("iso", isoVal)
                        put("focalLength", fl)
                        put("software", sw)
                        put("exifOrientation", exifOrient)
                        if (cameraModel.isNotBlank() && tagKeys.none { it.startsWith("Camera:", true) }) {
                            tagKeys.add(0, "Camera: $cameraModel")
                        }
                    } catch (_: Throwable) {}
                }
                put("allTags", allTags)
                put("tagsCount", allTags.length())
                put("gpsCoords", gpsCoords)
                put("dateTaken", dateTaken)
                put("width", finalW)
                put("height", finalH)
                put("cameraModel", cameraModel)
                put("exifOrientation", exifOrient)
                put("hasGps", hasGps)
                put("tagsSummary", if (tagKeys.isEmpty()) "No metadata tags detected" else tagKeys.joinToString(" · "))
                put("raw", rawProps)
            }.toString()
        } else {
            val fallback = quickProbeFile(path)
            if (JSONObject(fallback).optBoolean("ok", false)) fallback else JSONObject().apply {
                put("ok", false)
                put("path", path)
                put("filename", file.name)
                put("sizeBytes", if (file.exists()) file.length() else 0L)
                put("error", infoSession.failStackTrace ?: "FFprobe failed to read file")
            }.toString()
        }
        } catch (t: Throwable) {
            JSONObject().apply {
                put("ok", false)
                put("path", uriOrPath)
                put("error", "${t.javaClass.simpleName}: ${t.message}")
            }.toString()
        }
    }

    @JavascriptInterface
    fun enqueueJob(jobJsonStr: String): String {
        return try {
        val req = JSONObject(jobJsonStr)
        val id = req.optString("id", UUID.randomUUID().toString())
        val module = req.optString("module", "Media Engine Conversion")
        val mediaType = req.optString("mediaType", "Video")
        val inputPath = VaultStorageManager.resolveInputPath(context, req.getString("inputPath"))
        val inFile = File(inputPath)

        var customSubBucket = req.optString("subBucket", "")
            .replace("..", "_")
            .replace(Regex("[\u0000-\u001F\\\\:*?\"<>|]"), "_")
            .trim('/')
        var customOutDir = if (isPluginContext()) "" else req.optString("outputDir", "").trim()
        if (customOutDir.contains("..") || Regex("^/(data|system|proc|dev|etc|root|sys|vendor)(/|$)", RegexOption.IGNORE_CASE).containsMatchIn(customOutDir)) {
            customOutDir = ""
        }
        if (customSubBucket.contains("__AUTO_NUMBERED__")) {
            val nextNum = VaultStorageManager.resolveNextNumberedSubfolder(VaultStorageManager.getModuleDir(context, module, null))
            customSubBucket = customSubBucket.replace("__AUTO_NUMBERED__", nextNum)
        }
        if (customOutDir.contains("__AUTO_NUMBERED__")) {
            val baseParent = File(customOutDir.substringBefore("__AUTO_NUMBERED__").trimEnd('/'))
            val nextNum = VaultStorageManager.resolveNextNumberedSubfolder(baseParent)
            customOutDir = customOutDir.replace("__AUTO_NUMBERED__", nextNum)
        }
        val outDir = if (customOutDir.isNotBlank()) File(customOutDir).apply { mkdirs() }
        else VaultStorageManager.getModuleDir(context, module, customSubBucket.ifBlank { null })

        val defSuffix = prefs.getString("default_suffix_rule", "_converted") ?: "none"
        val suffixStr = if (defSuffix == "_vault" || defSuffix == "_converted") defSuffix else ""
        val rawBase = req.optString("outputBaseName", "").trim()
        val baseName = sanitizeOutputBaseName(rawBase, inFile.nameWithoutExtension + suffixStr)
        val ext = sanitizeOutputExt(req.optString("outputExt", ""), inFile.extension)
        val conflictPolicy = req.optString("conflictPolicy", prefs.getString("duplicate_file_policy", "rename") ?: "rename").lowercase(Locale.US)
        val directOut = File(outDir, "$baseName.$ext")
        if (conflictPolicy == "skip" && directOut.exists()) {
            return JSONObject().put("ok", false).put("error", "Skipped existing file: ${directOut.name}").toString()
        }
        var outFile = if (conflictPolicy == "overwrite" || conflictPolicy == "skip") directOut
        else VaultStorageManager.resolveNonConflictingFile(outDir, baseName, ext)
        if (VaultPathGuard.isSameFilePath(outFile, inFile)) {
            outFile = VaultStorageManager.resolveNonConflictingFile(outDir, "${baseName}_converted", ext)
        }

        val templateArgs = req.optString("commandArgs", "-y -i {INPUT} -c copy {OUTPUT}")
        val isNativePhotoCmd = templateArgs.trim().startsWith("NATIVE_PHOTO:")
        val blocked = checkUnsafeCustomCommand(templateArgs, strictCustom = (module == "Custom_Modules" || isPluginContext()))
        if (blocked != null) return JSONObject().put("ok", false).put("error", "Security Guard: $blocked").toString()
        val defThreads = prefs.getString("default_threads", "8") ?: "8"
        val logLvl = prefs.getString("log_level", "info") ?: "info"
        val logPrefix = if (!isNativePhotoCmd && !templateArgs.contains("-loglevel")) "-loglevel $logLvl -stats " else ""
        val threadsPrefix = logPrefix + (if (!isNativePhotoCmd && defThreads.toIntOrNull() != null && !templateArgs.contains("-threads")) "-threads $defThreads " else "")
        val adjustedTemplate = if (conflictPolicy == "skip" && !isNativePhotoCmd) {
            templateArgs.replace(Regex("(^|\\s)-y(\\s|$)"), "$1-n$2")
        } else templateArgs
        val resolvedArgs = if (isNativePhotoCmd) {
            adjustedTemplate.trim()
        } else {
            (threadsPrefix + adjustedTemplate)
                .replace("{INPUT}", "\"${escapeFfmpegQuotedPath(inFile.absolutePath)}\"")
                .replace("{OUTPUT}", "\"${escapeFfmpegQuotedPath(outFile.absolutePath)}\"")
        }

        val policy = req.optString("originalPolicy", prefs.getString("original_source_policy", "keep") ?: "keep")
        val durationMs = req.optLong("durationMs", 0L)

        val entity = JobEntity(
            id = id,
            module = module,
            mediaType = mediaType,
            inputPath = inFile.absolutePath,
            outputPath = outFile.absolutePath,
            commandArgs = resolvedArgs,
            status = "QUEUED",
            durationMs = durationMs,
            originalPolicy = policy
        )

        val presetName = req.optString("presetName", "").trim()
        val presetCfg = req.optString("presetCfg", "").trim()
        if (presetName.isNotBlank() || presetCfg.isNotBlank()) {
            jobPresetsPrefs.edit().apply {
                val cachedCfg = if (presetCfg.isNotBlank()) cacheGradeSnapshotForJob(id, presetCfg) else ""
                if (presetName.isNotBlank()) putString(id, presetName)
                if (cachedCfg.isNotBlank()) putString("cfg_$id", cachedCfg)
            }.apply()
        }
        runBlocking { db.jobDao().upsertJob(entity) }

        val svcIntent = Intent(context, ConversionForegroundService::class.java).apply {
            action = ConversionForegroundService.ACTION_START_QUEUE
        }
        try {
            ContextCompat.startForegroundService(context, svcIntent)
        } catch (_: Throwable) {
            try { context.startService(svcIntent) } catch (_: Throwable) {}
        }

        JSONObject().apply {
            put("ok", true)
            put("jobId", id)
            put("outputPath", outFile.absolutePath)
        }.toString()
        } catch (t: Throwable) {
            JSONObject().apply {
                put("ok", false)
                put("error", "${t.javaClass.simpleName}: ${t.message}")
            }.toString()
        }
    }


    private fun checkUnsafeCustomCommand(cmd: String, strictCustom: Boolean = true): String? {
        if (cmd.isBlank()) return "Empty command"
        if (cmd.contains('\u0000')) return "Null byte blocked"
        val trimmed = cmd.trim()
        if (trimmed.startsWith("NATIVE_PHOTO:")) {
            if (trimmed.length > 8192) return "Photo spec too long"
            return null
        }
        val maxLen = if (strictCustom) 1600 else 6000
        if (cmd.length > maxLen) return "Command too long"
        if (Regex("\\b(https?|ftps?|wss?|rtmps?|rtsp|tcp|udp|srt|smb|sftp|gopher|tls|ssl|mmsh?|rtmpt|hls\\+http|concat:http|file)://|\\b(pipe|fd|subfile|crypto|data):", RegexOption.IGNORE_CASE).containsMatchIn(cmd)) {
            return "Network/restricted protocols are blocked in offline engine"
        }
        val cmdForShellCheck = if (!strictCustom) {
            cmd.replace(Regex("-(?:vf|filter_complex|af)\\s+\"(?:\\\\.|[^\"\\\\])*\""), "")
        } else cmd
        if (Regex("[;`$\\r\\n]|&&|\\|\\||\\$\\(|>>|<<").containsMatchIn(cmdForShellCheck)) {
            return "Shell chaining characters are blocked"
        }
        if (Regex("(^|\\s)-(filter_script|filter_complex_script|passlogfile|sdp_file|progress|protocol_whitelist|f\\s+tee)(\\s|$)", RegexOption.IGNORE_CASE).containsMatchIn(cmd)) {
            return "Restricted FFmpeg flag blocked"
        }
        if (Regex("(^|[\\\\/])\\.\\.([\\\\/]|$)").containsMatchIn(cmd)) {
            return "Path traversal is blocked in commands"
        }
        if (strictCustom) {
            val strippedLuts = cmd
                .replace(File(context.filesDir, "luts").absolutePath, "")
                .replace(File(context.cacheDir, "cvgrade_cubes").absolutePath, "")
            if (Regex("(^|\\s|=)[\"']?/(storage|sdcard|data|system|proc|etc|mnt|dev|root|sys|vendor)/", RegexOption.IGNORE_CASE).containsMatchIn(strippedLuts)) {
                return "Hardcoded system/storage paths are blocked (use {INPUT} and {OUTPUT})"
            }
            if (Regex("(<\\s*script\\b|javascript\\s*:|AndroidBridge\\.)", RegexOption.IGNORE_CASE).containsMatchIn(cmd)) {
                return "Unsafe script pattern blocked"
            }
        }
        return null
    }

    @JavascriptInterface
    fun enqueueBatchJobs(jobsJsonArrayStr: String): String {
        return try {
            val arr = JSONArray(jobsJsonArrayStr)
            val defThreads = prefs.getString("default_threads", "8") ?: "8"
            val logLvl = prefs.getString("log_level", "info") ?: "info"
            val defPolicy = prefs.getString("original_source_policy", "keep") ?: "keep"
            val reservedPaths = mutableSetOf<String>()
            val numberedCache = mutableMapOf<String, String>()
            val entities = mutableListOf<JobEntity>()
            var firstJobId = ""

            for (i in 0 until arr.length()) {
                val req = arr.optJSONObject(i) ?: continue
                val id = req.optString("id", "").ifBlank { UUID.randomUUID().toString() }
                val module = req.optString("module", "Media Engine Conversion")
                val mediaType = req.optString("mediaType", "Video")
                val inputPath = VaultStorageManager.resolveInputPath(context, req.getString("inputPath"))
                val inFile = File(inputPath)

                var customSubBucket = req.optString("subBucket", "")
                    .replace("..", "_")
                    .replace(Regex("[\u0000-\u001F\\\\:*?\"<>|]"), "_")
                    .trim('/')
                var customOutDir = if (isPluginContext()) "" else req.optString("outputDir", "").trim()
                if (customOutDir.contains("..") || Regex("^/(data|system|proc|dev|etc|root|sys|vendor)(/|$)", RegexOption.IGNORE_CASE).containsMatchIn(customOutDir)) {
                    customOutDir = ""
                }
                if (customSubBucket.contains("__AUTO_NUMBERED__")) {
                    val modBase = VaultStorageManager.getModuleDir(context, module, null)
                    val nextNum = numberedCache.getOrPut(modBase.absolutePath) { VaultStorageManager.resolveNextNumberedSubfolder(modBase) }
                    customSubBucket = customSubBucket.replace("__AUTO_NUMBERED__", nextNum)
                }
                if (customOutDir.contains("__AUTO_NUMBERED__")) {
                    val baseParent = File(customOutDir.substringBefore("__AUTO_NUMBERED__").trimEnd('/'))
                    val nextNum = numberedCache.getOrPut(baseParent.absolutePath) { VaultStorageManager.resolveNextNumberedSubfolder(baseParent) }
                    customOutDir = customOutDir.replace("__AUTO_NUMBERED__", nextNum)
                }
                val outDir = if (customOutDir.isNotBlank()) File(customOutDir).apply { mkdirs() }
                else VaultStorageManager.getModuleDir(context, module, customSubBucket.ifBlank { null })

                val defSuffix = prefs.getString("default_suffix_rule", "_converted") ?: "none"
                val suffixStr = if (defSuffix == "_vault" || defSuffix == "_converted") defSuffix else ""
                val rawBase = req.optString("outputBaseName", "").trim()
                val baseName = sanitizeOutputBaseName(rawBase, inFile.nameWithoutExtension + suffixStr)
                val ext = sanitizeOutputExt(req.optString("outputExt", ""), inFile.extension)
                val conflictPolicy = req.optString("conflictPolicy", prefs.getString("duplicate_file_policy", "rename") ?: "rename").lowercase(Locale.US)
                val directOut = File(outDir, "$baseName.$ext")
                if (conflictPolicy == "skip" && (directOut.exists() || directOut.absolutePath in reservedPaths)) {
                    continue
                }

                // Prevent two jobs in the same batch from colliding on the same outputPath before files exist
                var outFile = if (conflictPolicy == "overwrite" || conflictPolicy == "skip") {
                    directOut
                } else {
                    VaultStorageManager.resolveNonConflictingFile(outDir, baseName, ext)
                }
                if (VaultPathGuard.isSameFilePath(outFile, inFile)) {
                    outFile = VaultStorageManager.resolveNonConflictingFile(outDir, "${baseName}_converted", ext)
                }
                if (conflictPolicy == "rename") {
                    var suffixIdx = 1
                    while (outFile.absolutePath in reservedPaths || outFile.exists()) {
                        outFile = File(outDir, "${baseName}_${suffixIdx}.${ext}")
                        suffixIdx++
                    }
                }
                reservedPaths.add(outFile.absolutePath)

                val templateArgs = req.optString("commandArgs", "-y -i {INPUT} -c copy {OUTPUT}")
                val isNativePhotoCmd = templateArgs.trim().startsWith("NATIVE_PHOTO:")
                val blocked = checkUnsafeCustomCommand(templateArgs, strictCustom = (module == "Custom_Modules" || isPluginContext()))
                if (blocked != null) return JSONObject().put("ok", false).put("error", "Security Guard: $blocked").toString()
                val logPrefix = if (!isNativePhotoCmd && !templateArgs.contains("-loglevel")) "-loglevel $logLvl -stats " else ""
                val threadsPrefix = logPrefix + (if (!isNativePhotoCmd && defThreads.toIntOrNull() != null && !templateArgs.contains("-threads")) "-threads $defThreads " else "")
                val adjustedTemplate = if (conflictPolicy == "skip" && !isNativePhotoCmd) {
                    templateArgs.replace(Regex("(^|\\s)-y(\\s|$)"), "$1-n$2")
                } else templateArgs
                val resolvedArgs = if (isNativePhotoCmd) {
                    adjustedTemplate.trim()
                } else {
                    (threadsPrefix + adjustedTemplate)
                        .replace("{INPUT}", "\"${escapeFfmpegQuotedPath(inFile.absolutePath)}\"")
                        .replace("{OUTPUT}", "\"${escapeFfmpegQuotedPath(outFile.absolutePath)}\"")
                }

                val policy = req.optString("originalPolicy", defPolicy)
                val durationMs = req.optLong("durationMs", 0L)
                val now = System.currentTimeMillis() + i
                val presetName = req.optString("presetName", "").trim()
                val presetCfg = req.optString("presetCfg", "").trim()
                if (presetName.isNotBlank() || presetCfg.isNotBlank()) {
                    jobPresetsPrefs.edit().apply {
                        val cachedCfg = if (presetCfg.isNotBlank()) cacheGradeSnapshotForJob(id, presetCfg) else ""
                        if (presetName.isNotBlank()) putString(id, presetName)
                        if (cachedCfg.isNotBlank()) putString("cfg_$id", cachedCfg)
                    }.apply()
                }
                entities.add(
                    JobEntity(
                        id = id,
                        module = module,
                        mediaType = mediaType,
                        inputPath = inFile.absolutePath,
                        outputPath = outFile.absolutePath,
                        commandArgs = resolvedArgs,
                        status = "QUEUED",
                        durationMs = durationMs,
                        originalPolicy = policy,
                        createdAt = now,
                        updatedAt = now
                    )
                )
                if (firstJobId.isEmpty()) firstJobId = id
            }

            if (entities.isNotEmpty()) {
                runBlocking {
                    entities.forEach { db.jobDao().upsertJob(it) }
                }
                val svcIntent = Intent(context, ConversionForegroundService::class.java).apply {
                    action = ConversionForegroundService.ACTION_START_QUEUE
                }
                try {
                    ContextCompat.startForegroundService(context, svcIntent)
                } catch (_: Throwable) {
                    try { context.startService(svcIntent) } catch (_: Throwable) {}
                }
            }

            val idArr = JSONArray()
            entities.forEach { idArr.put(it.id) }
            JSONObject().apply {
                put("ok", entities.isNotEmpty())
                put("count", entities.size)
                put("firstJobId", firstJobId)
                put("jobIds", idArr)
                if (entities.isEmpty()) put("error", "No valid files to queue")
            }.toString()
        } catch (t: Throwable) {
            JSONObject().apply {
                put("ok", false)
                put("error", "${t.javaClass.simpleName}: ${t.message}")
            }.toString()
        }
    }

    @JavascriptInterface
    fun pauseQueue(): String {
        return try {
            runBlocking {
                db.jobDao().getAllJobs().filter { it.status == "RUNNING" }.forEach { j ->
                    db.jobDao().upsertJob(j.copy(status = "PAUSED", updatedAt = System.currentTimeMillis()))
                }
            }
            val i = Intent(context, ConversionForegroundService::class.java).apply {
                action = ConversionForegroundService.ACTION_PAUSE_QUEUE
            }
            try { context.startService(i) } catch (_: Throwable) {}
            JSONObject().put("ok", true).toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", t.message ?: "Pause failed").toString()
        }
    }

    @JavascriptInterface
    fun pauseAfterCurrent(): String {
        if (isPluginContext()) return blockedInPluginJson("pauseAfterCurrent")
        return try {
            val i = Intent(context, ConversionForegroundService::class.java).apply {
                action = ConversionForegroundService.ACTION_PAUSE_AFTER_CURRENT
            }
            try { context.startService(i) } catch (_: Throwable) {}
            JSONObject().put("ok", true).put("pauseAfterCurrent", true).toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", t.message ?: "Pause after current failed").toString()
        }
    }

    @JavascriptInterface
    fun cancelPauseAfterCurrent(): String {
        if (isPluginContext()) return blockedInPluginJson("cancelPauseAfterCurrent")
        return try {
            val i = Intent(context, ConversionForegroundService::class.java).apply {
                action = ConversionForegroundService.ACTION_CANCEL_PAUSE_AFTER_CURRENT
            }
            try { context.startService(i) } catch (_: Throwable) {}
            JSONObject().put("ok", true).put("pauseAfterCurrent", false).toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", t.message ?: "Cancel pause failed").toString()
        }
    }

    @JavascriptInterface
    fun getQueuePauseState(): String {
        return try {
            JSONObject()
                .put("ok", true)
                .put("queuePaused", ConversionForegroundService.isQueuePaused())
                .put("pauseAfterCurrent", ConversionForegroundService.isPauseAfterCurrent())
                .toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("queuePaused", false).put("pauseAfterCurrent", false).toString()
        }
    }

    @JavascriptInterface
    fun resumeQueue(): String {
        return try {
            runBlocking {
                db.jobDao().getAllJobs().filter { it.status == "PAUSED" }.forEach { j ->
                    db.jobDao().upsertJob(j.copy(status = "QUEUED", progressPct = 0, updatedAt = System.currentTimeMillis()))
                }
            }
            val i = Intent(context, ConversionForegroundService::class.java).apply {
                action = ConversionForegroundService.ACTION_RESUME_QUEUE
            }
            try { ContextCompat.startForegroundService(context, i) } catch (_: Throwable) {
                try { context.startService(i) } catch (_: Throwable) {}
            }
            JSONObject().put("ok", true).toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", t.message ?: "Resume failed").toString()
        }
    }

    @JavascriptInterface
    fun moveJobToTop(jobId: String): String {
        if (isPluginContext()) return blockedInPluginJson("moveJobToTop")
        return try {
            var moved = false
            runBlocking {
                val dao = db.jobDao()
                val target = dao.getJobById(jobId)
                if (target != null && target.status == "QUEUED") {
                    val queued = dao.getAllJobs().filter { it.status == "QUEUED" }
                    val minCreated = queued.minOfOrNull { it.createdAt } ?: System.currentTimeMillis()
                    val newCreated = (minCreated - 1000L).coerceAtLeast(1L)
                    dao.upsertJob(target.copy(createdAt = newCreated, updatedAt = System.currentTimeMillis()))
                    moved = true
                }
            }
            JSONObject().put("ok", moved).put("jobId", jobId).toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", t.message ?: "Priority update failed").toString()
        }
    }

    @JavascriptInterface
    fun resumeJob(jobId: String): String {
        return try {
            ConversionForegroundService.clearCancelledMark(jobId)
            ConversionForegroundService.clearJobMaxPct(jobId)
            runBlocking {
                db.jobDao().getJobById(jobId)?.let { j ->
                    db.jobDao().upsertJob(j.copy(status = "QUEUED", progressPct = 0, errorLog = "", updatedAt = System.currentTimeMillis()))
                }
            }
            val i = Intent(context, ConversionForegroundService::class.java).apply {
                action = ConversionForegroundService.ACTION_RESUME_QUEUE
            }
            try { ContextCompat.startForegroundService(context, i) } catch (_: Throwable) {
                try { context.startService(i) } catch (_: Throwable) {}
            }
            JSONObject().put("ok", true).toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", t.message ?: "Resume failed").toString()
        }
    }

    @JavascriptInterface
    fun resumeBatchJobs(jobIdsJsonArrayStr: String): String {
        return try {
            val arr = JSONArray(jobIdsJsonArrayStr)
            val ids = mutableListOf<String>()
            for (i in 0 until arr.length()) {
                val id = arr.optString(i, "")
                if (id.isNotBlank()) ids.add(id)
            }
            if (ids.isNotEmpty()) {
                ids.forEach { id ->
                    ConversionForegroundService.clearCancelledMark(id)
                    ConversionForegroundService.clearJobMaxPct(id)
                }
                runBlocking {
                    ids.forEachIndexed { idx, id ->
                        db.jobDao().getJobById(id)?.let { j ->
                            db.jobDao().upsertJob(
                                j.copy(
                                    status = "QUEUED",
                                    progressPct = 0,
                                    errorLog = "",
                                    updatedAt = System.currentTimeMillis() + idx
                                )
                            )
                        }
                    }
                }
                val appStatePrefs = context.getSharedPreferences("vault_app_state", Context.MODE_PRIVATE)
                appStatePrefs.edit()
                    .putString("cv_batch_job_ids", jobIdsJsonArrayStr)
                    .putString("cv_active_job_id", ids.first())
                    .apply()
                val i = Intent(context, ConversionForegroundService::class.java).apply {
                    action = ConversionForegroundService.ACTION_RESUME_QUEUE
                }
                try { ContextCompat.startForegroundService(context, i) } catch (_: Throwable) {
                    try { context.startService(i) } catch (_: Throwable) {}
                }
            }
            JSONObject().put("ok", ids.isNotEmpty()).put("count", ids.size).toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", t.message ?: "Resume batch failed").toString()
        }
    }

    @JavascriptInterface
    fun deleteJobsBatch(jobIdsJsonArrayStr: String, deleteFiles: Boolean): String {
        if (isPluginContext()) return blockedInPluginJson("deleteJobsBatch")
        return try {
            val arr = JSONArray(jobIdsJsonArrayStr)
            var count = 0
            runBlocking {
                for (i in 0 until arr.length()) {
                    val id = arr.optString(i, "")
                    if (id.isBlank()) continue
                    if (deleteFiles) {
                        db.jobDao().getJobById(id)?.let { j ->
                            val outF = File(j.outputPath)
                            if (outF.exists() && outF.absolutePath != File(j.inputPath).absolutePath) {
                                try { outF.delete() } catch (_: Throwable) {}
                            }
                        }
                    }
                    db.jobDao().deleteJob(id)
                    ConversionComparisonStore.deleteForJob(context, id)
                    jobPresetsPrefs.edit().remove(id).remove("cfg_$id").apply()
                    count++
                }
            }
            JSONObject().put("ok", true).put("count", count).toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", t.message ?: "Batch delete failed").toString()
        }
    }

    @JavascriptInterface
    fun cancelAllActiveJobs(): String {
        if (isPluginContext()) return blockedInPluginJson("cancelAllActiveJobs")
        return try {
            val targetIds = mutableListOf<String>()
            runBlocking {
                db.jobDao().getAllJobs().filter { it.status in listOf("RUNNING", "QUEUED", "PAUSED") }.forEach { j ->
                    targetIds.add(j.id)
                    db.jobDao().upsertJob(j.copy(status = "CANCELLED", updatedAt = System.currentTimeMillis()))
                }
            }
            ConversionForegroundService.cancelJobsDirect(targetIds)
            ConversionForegroundService.cancelAllDirect()
            val i = Intent(context, ConversionForegroundService::class.java).apply {
                action = ConversionForegroundService.ACTION_CANCEL_ACTIVE
            }
            try { context.startService(i) } catch (_: Throwable) {}
            JSONObject().put("ok", true).put("count", targetIds.size).toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", t.message ?: "Cancel batch failed").toString()
        }
    }

    @JavascriptInterface
    fun cancelBatchJobs(jobIdsJson: String): String {
        if (isPluginContext()) return blockedInPluginJson("cancelBatchJobs")
        return try {
            val arr = JSONArray(jobIdsJson)
            val idSet = mutableSetOf<String>()
            for (k in 0 until arr.length()) {
                val v = arr.optString(k, "").trim()
                if (v.isNotEmpty()) idSet.add(v)
            }
            if (idSet.isEmpty()) return JSONObject().put("ok", false).put("error", "No job IDs specified").toString()
            // Mark ALL target IDs cancelled in memory FIRST so the service loop cannot start the next queued file
            ConversionForegroundService.cancelJobsDirect(idSet)
            val cancelled = mutableListOf<String>()
            runBlocking {
                idSet.forEach { jid ->
                    val job = db.jobDao().getJobById(jid)
                    if (job != null && job.status in listOf("RUNNING", "QUEUED", "PAUSED")) {
                        cancelled.add(job.id)
                        db.jobDao().upsertJob(job.copy(status = "CANCELLED", updatedAt = System.currentTimeMillis()))
                    }
                }
            }
            val activeId = ConversionForegroundService.currentActiveJobId
            if (activeId != null && (idSet.contains(activeId) || cancelled.contains(activeId))) {
                val i = Intent(context, ConversionForegroundService::class.java).apply {
                    action = ConversionForegroundService.ACTION_CANCEL_ACTIVE
                    putExtra("target_job_id", activeId)
                }
                try { context.startService(i) } catch (_: Throwable) {}
            }
            JSONObject().put("ok", true).put("count", cancelled.size).toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", t.message ?: "Cancel batch failed").toString()
        }
    }

    @JavascriptInterface
    fun cancelJob(jobId: String): String {
        return try {
            val targetId = jobId.trim()
            if (targetId.isEmpty()) return JSONObject().put("ok", false).put("error", "Missing job ID").toString()
            runBlocking {
                val job = db.jobDao().getJobById(targetId)
                if (job != null && job.status in listOf("RUNNING", "QUEUED", "PAUSED")) {
                    db.jobDao().upsertJob(job.copy(status = "CANCELLED", updatedAt = System.currentTimeMillis()))
                }
            }
            ConversionForegroundService.cancelJobsDirect(listOf(targetId))
            if (ConversionForegroundService.currentActiveJobId == targetId) {
                val intent = Intent(context, ConversionForegroundService::class.java).apply {
                    action = ConversionForegroundService.ACTION_CANCEL_ACTIVE
                    putExtra("target_job_id", targetId)
                }
                try { context.startService(intent) } catch (_: Throwable) {}
            }
            JSONObject().put("ok", true).toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", t.message ?: "Cancel job failed").toString()
        }
    }

    @JavascriptInterface
    fun getAllJobs(): String = getJobs("", "")

    @JavascriptInterface
    fun getJobs(filterModule: String, filterMediaType: String): String {
        val jobs = runBlocking {
            val hd = prefs.getInt("history_retention_days", 15)
            if (hd > 0) VaultStorageManager.cleanupExpiredHistoryAndLogs(context, hd)
            db.jobDao().getAllJobs()
        }
        val arr = JSONArray()
        jobs.filter { job ->
            val modOk = filterModule.isBlank() || filterModule == "ALL" ||
                (filterModule == "CANCELLED" && job.status == "CANCELLED") ||
                job.module.equals(filterModule, ignoreCase = true)
            val mediaOk = filterMediaType.isBlank() || filterMediaType == "ALL" ||
                job.mediaType.equals(filterMediaType, ignoreCase = true)
            modOk && mediaOk
        }.forEach { j ->
            arr.put(JSONObject().apply {
                put("id", j.id)
                put("module", j.module)
                put("presetName", jobPresetsPrefs.getString(j.id, "") ?: "")
                put("presetCfg", jobPresetsPrefs.getString("cfg_${j.id}", "") ?: "")
                put("mediaType", j.mediaType)
                put("inputPath", j.inputPath)
                put("outputPath", j.outputPath)
                put("status", j.status)
                put("progressPct", j.progressPct)
                put("fps", j.fps)
                put("speed", j.speed)
                put("commandArgs", j.commandArgs)
                put("durationMs", j.durationMs)
                val inFile = if (j.inputPath.isNotBlank()) File(j.inputPath) else null
                val outFile = if (j.outputPath.isNotBlank()) File(j.outputPath) else null
                val inExists = inFile != null && inFile.exists()
                val outExists = outFile != null && outFile.exists() && outFile.length() > 0L
                put("inputExists", inExists)
                put("outputExists", outExists)
                put("inputSizeBytes", if (inExists) inFile!!.length() else 0L)
                put("outputSizeBytes", if (outExists) outFile!!.length() else 0L)
                put("errorLog", j.errorLog)
                put("pipelineMode", ConversionForegroundService.getJobPipelineMode(j.id))
                put("fallbackReason", ConversionForegroundService.getJobFallbackReason(j.id))
                put("threadsUsed", Regex("-threads\\s+(\\d+)").find(j.commandArgs)?.groupValues?.getOrNull(1) ?: (prefs.getString("default_threads", "8") ?: "8"))
                put("createdAt", j.createdAt)
                put("updatedAt", j.updatedAt)
                if (j.status == "DONE") {
                    val cmp = ConversionComparisonStore.readSavedSummary(context, j.id)
                    if (cmp != null) {
                        put("hasComparison", true)
                        put("inSizeBytes", cmp.optLong("inSizeBytes", 0L))
                        put("outSizeBytes", cmp.optLong("outSizeBytes", 0L))
                        put("savedBytes", cmp.optLong("savedBytes", 0L))
                        put("savedPct", cmp.optDouble("savedPct", 0.0))
                    }
                }
            })
        }
        return arr.toString()
    }

    @JavascriptInterface
    fun getJobComparison(jobId: String): String {
        return try {
            val job = runBlocking { db.jobDao().getJobById(jobId) }
                ?: return JSONObject().put("ok", false).put("error", "Job not found").toString()
            ConversionComparisonStore.loadOrBuild(context, job).toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", t.message ?: "Comparison failed").toString()
        }
    }

    @JavascriptInterface
    fun getJobById(jobId: String): String {
        val j = runBlocking { db.jobDao().getJobById(jobId) } ?: return "{}"
        return JSONObject().apply {
            put("id", j.id)
            put("module", j.module)
            put("presetName", jobPresetsPrefs.getString(j.id, "") ?: "")
            put("presetCfg", jobPresetsPrefs.getString("cfg_${j.id}", "") ?: "")
            put("mediaType", j.mediaType)
            put("inputPath", j.inputPath)
            put("outputPath", j.outputPath)
            put("commandArgs", j.commandArgs)
            put("status", j.status)
            put("progressPct", j.progressPct)
            put("fps", j.fps)
            put("speed", j.speed)
            put("durationMs", j.durationMs)
            val inFile = if (j.inputPath.isNotBlank()) File(j.inputPath) else null
            val outFile = if (j.outputPath.isNotBlank()) File(j.outputPath) else null
            val inExists = inFile != null && inFile.exists()
            val outExists = outFile != null && outFile.exists() && outFile.length() > 0L
            put("inputExists", inExists)
            put("outputExists", outExists)
            put("inputSizeBytes", if (inExists) inFile!!.length() else 0L)
            put("outputSizeBytes", if (outExists) outFile!!.length() else 0L)
            put("errorLog", j.errorLog)
            put("pipelineMode", ConversionForegroundService.getJobPipelineMode(j.id))
            put("fallbackReason", ConversionForegroundService.getJobFallbackReason(j.id))
            put("threadsUsed", Regex("-threads\\s+(\\d+)").find(j.commandArgs)?.groupValues?.getOrNull(1) ?: (prefs.getString("default_threads", "8") ?: "8"))
            put("createdAt", j.createdAt)
            put("updatedAt", j.updatedAt)
        }.toString()
    }

    @JavascriptInterface
    fun deleteJob(jobId: String, deleteOutputFile: Boolean): String {
        if (isPluginContext()) return blockedInPluginJson("deleteJob")
        runBlocking {
            val job = db.jobDao().getJobById(jobId)
            if (job != null && deleteOutputFile) {
                val f = File(job.outputPath)
                val sameAsIn = VaultPathGuard.isSameFilePath(f, File(job.inputPath))
                if (f.exists() && !sameAsIn && f.delete()) {
                    try { android.media.MediaScannerConnection.scanFile(context, arrayOf(f.absolutePath), null, null) } catch (_: Throwable) {}
                }
            }
            db.jobDao().deleteJob(jobId)
            ConversionComparisonStore.deleteForJob(context, jobId)
            jobPresetsPrefs.edit().remove(jobId).remove("cfg_$jobId").apply()
        }
        return JSONObject().put("ok", true).toString()
    }

    @JavascriptInterface
    fun updateJobPresetMeta(jobId: String, presetName: String, presetCfgJson: String): String {
        if (isPluginContext()) return blockedInPluginJson("updateJobPresetMeta")
        return try {
            if (jobId.isBlank()) return JSONObject().put("ok", false).put("error", "Missing jobId").toString()
            jobPresetsPrefs.edit().apply {
                if (presetName.isNotBlank()) putString(jobId, presetName.trim())
                if (presetCfgJson.isNotBlank()) putString("cfg_$jobId", presetCfgJson.trim())
            }.apply()
            JSONObject().put("ok", true).toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", t.message ?: "Update failed").toString()
        }
    }

    @JavascriptInterface
    fun checkFileExists(path: String): Boolean {
        if (isPluginContext()) return false
        return try {
            if (path.isBlank()) false else File(path).let { it.exists() && it.length() > 0L }
        } catch (_: Throwable) {
            false
        }
    }

    @JavascriptInterface
    fun renameJobOutputFile(jobId: String, newBaseName: String): String {
        if (isPluginContext()) return blockedInPluginJson("renameJobOutputFile")
        return try {
            val job = runBlocking { db.jobDao().getJobById(jobId) }
                ?: return JSONObject().put("ok", false).put("error", "Job record not found").toString()
            if (job.outputPath.isBlank()) {
                return JSONObject().put("ok", false).put("error", "No output file path recorded").toString()
            }
            val oldFile = File(job.outputPath)
            if (!oldFile.exists() || oldFile.length() <= 0L) {
                return JSONObject().put("ok", false).put("missing", true).put("error", "File no longer exists on storage").toString()
            }
            val cleaned = newBaseName
                .trim()
                .replace(Regex("[/\\:*?\"<>|\r\n\t]+"), "_")
                .trim('.', ' ')
            if (cleaned.isBlank()) {
                return JSONObject().put("ok", false).put("error", "Please enter a valid file name").toString()
            }
            val origExt = oldFile.extension
            val finalName = if (origExt.isNotBlank() && !cleaned.endsWith(".$origExt", ignoreCase = true)) {
                "$cleaned.$origExt"
            } else {
                cleaned
            }
            val parentDir = oldFile.parentFile
                ?: return JSONObject().put("ok", false).put("error", "Cannot resolve output folder").toString()
            val newFile = File(parentDir, finalName)
            if (newFile.absolutePath == oldFile.absolutePath) {
                return JSONObject()
                    .put("ok", true)
                    .put("unchanged", true)
                    .put("newPath", oldFile.absolutePath)
                    .put("newName", oldFile.name)
                    .toString()
            }
            if (newFile.exists()) {
                return JSONObject()
                    .put("ok", false)
                    .put("error", "A file named \"$finalName\" already exists in this folder")
                    .toString()
            }
            val renamed = oldFile.renameTo(newFile)
            if (!renamed) {
                return JSONObject()
                    .put("ok", false)
                    .put("error", "Could not rename file on storage. Check storage permission.")
                    .toString()
            }
            try {
                MediaScannerConnection.scanFile(
                    context,
                    arrayOf(oldFile.absolutePath, newFile.absolutePath),
                    null,
                    null
                )
            } catch (_: Throwable) {}
            runBlocking {
                db.jobDao().upsertJob(
                    job.copy(
                        outputPath = newFile.absolutePath,
                        updatedAt = System.currentTimeMillis()
                    )
                )
            }
            JSONObject()
                .put("ok", true)
                .put("newPath", newFile.absolutePath)
                .put("newName", newFile.name)
                .toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", t.message ?: "Rename failed").toString()
        }
    }

    @JavascriptInterface
    fun clearHistory(deleteFiles: Boolean): String {
        if (isPluginContext()) return blockedInPluginJson("clearHistory")
        runBlocking {
            val allJobs = db.jobDao().getAllJobs()
            val finishedJobs = allJobs.filter { it.status in listOf("DONE", "CANCELLED", "FAILED") }
            val editor = jobPresetsPrefs.edit()
            finishedJobs.forEach { j ->
                if (deleteFiles) {
                    val outF = File(j.outputPath)
                    val sameAsIn = VaultPathGuard.isSameFilePath(outF, File(j.inputPath))
                    if (outF.exists() && !sameAsIn && outF.delete()) {
                        try { android.media.MediaScannerConnection.scanFile(context, arrayOf(outF.absolutePath), null, null) } catch (_: Throwable) {}
                    }
                }
                ConversionComparisonStore.deleteForJob(context, j.id)
                editor.remove(j.id).remove("cfg_${j.id}")
            }
            editor.apply()
            db.jobDao().clearFinishedHistory()
            val hasActive = allJobs.any { it.status !in listOf("DONE", "CANCELLED", "FAILED") }
            if (!hasActive) {
                ConversionComparisonStore.deleteAllComparisons(context)
            }
        }
        return JSONObject().put("ok", true).toString()
    }

    private fun ensureBuiltInPresetsSeeded() {
        if (prefs.getBoolean("builtins_seeded_v1", false)) return
        try {
            val now = System.currentTimeMillis()
            val defaults = listOf(
                PresetEntity(
                    id = "builtin_h264_alli",
                    name = "H.264 All-I Edit",
                    category = "Video",
                    codec = "libx264",
                    container = "mp4",
                    crfOrBitrate = "15",
                    extraFlags = "{\"desc\":\"Intra-frame editing master for zero-lag timeline scrubbing.\",\"specs\":\".mp4 · libx264 · Intra-Frame (-g 1) · CRF 15 · AAC 256k\",\"cfg\":{\"presetName\":\"H.264 All-I Edit\",\"container\":\"mp4\",\"codec\":\"libx264\",\"rcMode\":\"crf_only\",\"crf\":15,\"maxrate\":45,\"preset\":\"fast\",\"gop\":\"1\",\"bframes\":0,\"fps\":\"original\",\"scale\":\"original\",\"aspect\":\"source\",\"fitMode\":\"crop\",\"orient\":\"keep\",\"scaleRule\":\"adaptive\",\"resizePolicy\":\"both\",\"fpsMode\":\"cfr\",\"pixfmt\":\"yuv420p\",\"audioCodec\":\"aac\",\"audioBr\":\"256k\",\"meta\":\"wipe\"}}",
                    isBuiltIn = true,
                    isDeleted = false,
                    updatedAt = now + 6
                ),
                PresetEntity(
                    id = "builtin_reels_60fps",
                    name = "60fps Reels HQ",
                    category = "Video",
                    codec = "libx264",
                    container = "mp4",
                    crfOrBitrate = "18",
                    extraFlags = "{\"desc\":\"Instagram Reels compliant bitrate cap with +faststart & EXIF wipe.\",\"specs\":\".mp4 · libx264 · 60fps · CRF 18 · 12M cap · AAC 192k\",\"cfg\":{\"presetName\":\"60fps Reels HQ\",\"container\":\"mp4\",\"codec\":\"libx264\",\"rcMode\":\"crf_cap\",\"crf\":18,\"maxrate\":12,\"preset\":\"slower\",\"gop\":\"auto\",\"bframes\":2,\"fps\":\"60\",\"scale\":\"original\",\"aspect\":\"source\",\"fitMode\":\"crop\",\"orient\":\"keep\",\"scaleRule\":\"adaptive\",\"resizePolicy\":\"both\",\"fpsMode\":\"cfr\",\"pixfmt\":\"yuv420p\",\"audioCodec\":\"aac\",\"audioBr\":\"192k\",\"meta\":\"wipe\"}}",
                    isBuiltIn = true,
                    isDeleted = false,
                    updatedAt = now + 5
                ),
                PresetEntity(
                    id = "builtin_hevc_10bit",
                    name = "HEVC 10-Bit Archive",
                    category = "Video",
                    codec = "libx265",
                    container = "mkv",
                    crfOrBitrate = "19",
                    extraFlags = "{\"desc\":\"High-efficiency 10-bit archive with Opus audio.\",\"specs\":\".mkv · libx265 · 10-bit · CRF 19 · Opus 192k\",\"cfg\":{\"presetName\":\"HEVC 10-Bit Archive\",\"container\":\"mkv\",\"codec\":\"libx265\",\"rcMode\":\"crf_only\",\"crf\":19,\"maxrate\":20,\"preset\":\"slow\",\"gop\":\"auto\",\"bframes\":3,\"fps\":\"original\",\"scale\":\"original\",\"aspect\":\"source\",\"fitMode\":\"crop\",\"orient\":\"keep\",\"scaleRule\":\"adaptive\",\"resizePolicy\":\"both\",\"fpsMode\":\"cfr\",\"pixfmt\":\"yuv420p10le\",\"audioCodec\":\"libopus\",\"audioBr\":\"192k\",\"meta\":\"wipe\"}}",
                    isBuiltIn = true,
                    isDeleted = false,
                    updatedAt = now + 4
                ),
                PresetEntity(
                    id = "builtin_opus_192",
                    name = "Opus 192k Transparent",
                    category = "Audio",
                    codec = "opus",
                    container = "opus",
                    crfOrBitrate = "192k",
                    extraFlags = "{\"desc\":\"Transparent high-efficiency Opus audio at 48 kHz stereo.\",\"specs\":\".opus · 192 kbps · 48 kHz · Stereo\",\"cfg\":{\"presetName\":\"Opus 192k Transparent\",\"fmt\":\"opus\",\"br\":\"192k\",\"ar\":\"48000\",\"ch\":\"2\",\"channels\":\"2\",\"filter\":\"none\",\"gain\":\"0dB\",\"speed\":\"1.0\",\"fade\":\"none\",\"trimStart\":\"00:00:00\",\"trimEnd\":\"End\",\"meta\":\"wipe\"}}",
                    isBuiltIn = true,
                    isDeleted = false,
                    updatedAt = now + 3
                ),
                PresetEntity(
                    id = "builtin_aac_loudnorm",
                    name = "Loudnorm AAC (-14 LUFS)",
                    category = "Audio",
                    codec = "m4a",
                    container = "m4a",
                    crfOrBitrate = "192k",
                    extraFlags = "{\"desc\":\"Broadcast-leveled AAC audio normalized to -14 LUFS.\",\"specs\":\".m4a · 192 kbps · EBU R128 Loudnorm\",\"cfg\":{\"presetName\":\"Loudnorm AAC (-14 LUFS)\",\"fmt\":\"m4a\",\"br\":\"192k\",\"ar\":\"48000\",\"ch\":\"2\",\"channels\":\"2\",\"filter\":\"loudnorm\",\"af\":\"loudnorm\",\"gain\":\"0dB\",\"speed\":\"1.0\",\"fade\":\"none\",\"trimStart\":\"00:00:00\",\"trimEnd\":\"End\",\"meta\":\"wipe\"}}",
                    isBuiltIn = true,
                    isDeleted = false,
                    updatedAt = now + 2
                ),
                PresetEntity(
                    id = "builtin_webp_85",
                    name = "WebP Crisp 85%",
                    category = "Image",
                    codec = "webp",
                    container = "webp",
                    crfOrBitrate = "85",
                    extraFlags = "{\"desc\":\"Tiny web-ready photos with EXIF & GPS stripped.\",\"specs\":\".webp · Q85 · Auto-Orient · 4:4:4 · Wipe EXIF\",\"cfg\":{\"presetName\":\"WebP Crisp 85%\",\"fmt\":\"webp\",\"qual\":85,\"scale\":\"original\",\"orient\":\"auto\",\"colorSpace\":\"srgb_444\",\"crop\":\"original\",\"filter\":\"none\",\"brightness\":0,\"meta\":\"wipe\"}}",
                    isBuiltIn = true,
                    isDeleted = false,
                    updatedAt = now + 1
                )
            )
            runBlocking {
                val existingIds = (db.presetDao().getActivePresets() + db.presetDao().getDeletedPresets()).map { it.id }.toSet()
                defaults.forEach { d ->
                    if (d.id !in existingIds) db.presetDao().upsertPreset(d)
                }
            }
            prefs.edit().putBoolean("builtins_seeded_v1", true).apply()
        } catch (_: Throwable) {}
    }

    @Volatile
    private var cachedActivePresetsJson: String? = null
    @Volatile
    private var cachedDeletedPresetsJson: String? = null

    private fun invalidatePresetsCache() {
        cachedActivePresetsJson = null
        cachedDeletedPresetsJson = null
    }

    @JavascriptInterface
    fun getPresets(includeDeleted: Boolean): String {
        val hit = if (includeDeleted) cachedDeletedPresetsJson else cachedActivePresetsJson
        if (hit != null) return hit
        ensureBuiltInPresetsSeeded()
        return try {
            val list = runBlocking {
                if (includeDeleted) {
                    val pd = prefs.getInt("preset_retention_days", 30)
                    if (pd > 0) db.presetDao().purgeExpiredDeletedPresets(System.currentTimeMillis() - pd * 86_400_000L)
                    db.presetDao().getDeletedPresets()
                } else db.presetDao().getActivePresets()
            }
            val arr = JSONArray()
            list.forEach { p ->
                arr.put(JSONObject().apply {
                    put("id", p.id)
                    put("name", p.name)
                    put("category", p.category)
                    put("codec", p.codec)
                    put("container", p.container)
                    put("crfOrBitrate", p.crfOrBitrate)
                    put("extraFlags", p.extraFlags)
                    put("isBuiltIn", p.isBuiltIn)
                    put("isDeleted", p.isDeleted)
                })
            }
            val outStr = arr.toString()
            if (includeDeleted) cachedDeletedPresetsJson = outStr else cachedActivePresetsJson = outStr
            outStr
        } catch (_: Throwable) {
            "[]"
        }
    }

    @JavascriptInterface
    fun savePreset(presetJsonStr: String): String {
        if (isPluginContext()) return blockedInPluginJson("savePreset")
        invalidatePresetsCache()
        return try {
            val o = JSONObject(presetJsonStr)
            val resolvedId = o.optString("id", "").ifBlank { UUID.randomUUID().toString() }
            val entity = PresetEntity(
                id = resolvedId,
                name = o.optString("name", "Custom Preset").ifBlank { "Custom Preset" },
                category = o.optString("category", "Video"),
                codec = o.optString("codec", "libx264"),
                container = o.optString("container", "mp4"),
                crfOrBitrate = o.optString("crfOrBitrate", "18"),
                extraFlags = o.optString("extraFlags", ""),
                isBuiltIn = o.optBoolean("isBuiltIn", false),
                isDeleted = false,
                updatedAt = System.currentTimeMillis()
            )
            runBlocking { db.presetDao().upsertPreset(entity) }
            JSONObject().put("ok", true).put("id", entity.id).toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", "${t.javaClass.simpleName}: ${t.message}").toString()
        }
    }

    @JavascriptInterface
    fun softDeletePreset(id: String): String {
        if (isPluginContext()) return blockedInPluginJson("softDeletePreset")
        invalidatePresetsCache()
        return try {
            runBlocking { db.presetDao().softDeletePreset(id) }
            JSONObject().put("ok", true).toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", t.message ?: "Delete failed").toString()
        }
    }

    @JavascriptInterface
    fun restorePreset(id: String): String {
        if (isPluginContext()) return blockedInPluginJson("restorePreset")
        invalidatePresetsCache()
        return try {
            runBlocking { db.presetDao().restorePreset(id) }
            JSONObject().put("ok", true).toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", t.message ?: "Restore failed").toString()
        }
    }

    @JavascriptInterface
    fun permanentlyDeletePreset(id: String): String {
        if (isPluginContext()) return blockedInPluginJson("permanentlyDeletePreset")
        invalidatePresetsCache()
        return try {
            runBlocking { db.presetDao().permanentlyDeletePreset(id) }
            JSONObject().put("ok", true).toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", t.message ?: "Permanent delete failed").toString()
        }
    }

    private fun exportPresetObjectsIndividually(items: List<JSONObject>): String {
        if (items.isEmpty()) {
            return JSONObject().put("ok", false).put("error", "No presets to export").toString()
        }
        val dir = VaultStorageManager.getModuleDir(context, "Presets")
        var exported = 0
        var lastFile: File? = null
        items.forEachIndexed { idx, obj ->
            val rawName = obj.optString("name", "").trim()
            val safeBase = rawName
                .replace(Regex("[^a-zA-Z0-9._-]+"), "_")
                .trim('_')
                .take(48)
                .ifBlank { "preset_${idx + 1}" }
            val target = VaultStorageManager.resolveNonConflictingFile(dir, safeBase, "json")
            target.writeText(obj.toString(2))
            try { MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), null, null) } catch (_: Throwable) {}
            exported++
            lastFile = target
        }
        val outPath = if (exported == 1 && lastFile != null) lastFile!!.absolutePath else dir.absolutePath
        return JSONObject()
            .put("ok", true)
            .put("count", exported)
            .put("name", lastFile?.name ?: "")
            .put("dir", dir.absolutePath)
            .put("path", outPath)
            .toString()
    }

    @JavascriptInterface
    fun exportPresetsJson(): String {
        if (isPluginContext()) return blockedInPluginJson("exportPresetsJson")
        return try {
            val all = JSONArray(getPresets(false))
            val items = mutableListOf<JSONObject>()
            for (i in 0 until all.length()) {
                val o = all.optJSONObject(i) ?: continue
                items.add(o)
            }
            exportPresetObjectsIndividually(items)
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", t.message ?: "Export failed").toString()
        }
    }

    @JavascriptInterface
    fun exportSelectedPresetsJson(idsJsonStr: String): String {
        if (isPluginContext()) return blockedInPluginJson("exportSelectedPresetsJson")
        return try {
            val arr = JSONArray(idsJsonStr)
            val wanted = HashSet<String>()
            for (i in 0 until arr.length()) {
                val id = arr.optString(i, "")
                if (id.isNotBlank()) wanted.add(id)
            }
            if (wanted.isEmpty()) {
                return JSONObject().put("ok", false).put("error", "No presets selected").toString()
            }
            val all = JSONArray(getPresets(false))
            val items = mutableListOf<JSONObject>()
            for (i in 0 until all.length()) {
                val o = all.optJSONObject(i) ?: continue
                if (wanted.contains(o.optString("id", ""))) items.add(o)
            }
            if (items.isEmpty()) {
                return JSONObject().put("ok", false).put("error", "No matching presets found").toString()
            }
            exportPresetObjectsIndividually(items)
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", t.message ?: "Export failed").toString()
        }
    }

    @Volatile
    private var cachedCacheBytes: Long = -1L
    @Volatile
    private var lastCacheScanAt: Long = 0L

    private fun refreshCacheBytesAsync() {
        val now = System.currentTimeMillis()
        if (cachedCacheBytes >= 0L && (now - lastCacheScanAt) < 10_000L) return
        lastCacheScanAt = now
        Thread {
            try {
                val bytes = computeCacheBytes()
                cachedCacheBytes = bytes
                val mb = String.format(Locale.US, "%.2f MB cached temp files", bytes / (1024.0 * 1024.0))
                activity.evalJsFromBridge("(function(){var el=document.getElementById('lbl-cache');if(el)el.textContent='$mb';})();")
            } catch (_: Throwable) {}
        }.start()
    }

    @JavascriptInterface
    fun getSettings(): String {
        refreshCacheBytesAsync()
        return JSONObject().apply {
            put("theme", (prefs.getString("theme", "dark") ?: "dark").let { if (it == "light" || it == "amoled") "amoled" else "dark" })
            put("defaultVaultFolder", prefs.getString("default_vault_folder", VaultStorageManager.getRootDir(context).absolutePath))
            put("originalSourcePolicy", prefs.getString("original_source_policy", "keep"))
            put("defaultSubfolderStyle", prefs.getString("default_subfolder_style", "none"))
            put("defaultSuffixRule", prefs.getString("default_suffix_rule", "_converted"))
            put("separateByType", prefs.getBoolean("separate_by_type", true))
            val highestCoresStr = Runtime.getRuntime().availableProcessors().coerceAtLeast(2).toString()
            if (!prefs.getBoolean("default_threads_highest_migrated_v2", false)) {
                prefs.edit()
                    .putString("default_threads", highestCoresStr)
                    .putBoolean("default_threads_highest_migrated_v2", true)
                    .apply()
            }
            put("defaultThreads", prefs.getString("default_threads", highestCoresStr))
            val hwPrefVal = prefs.getString("hw_preference", "hw_fast") ?: "hw_fast"
            val defMode = if (hwPrefVal == "hw_fast") "hw" else "sw"
            put("hwPreference", hwPrefVal)
            put("decodePreference", prefs.getString("decode_preference", defMode))
            put("encodePreference", prefs.getString("encode_preference", defMode))
            put("logLevel", prefs.getString("log_level", "info"))
            val thermTemp = prefs.getInt("thermal_guard_temp_c", if (prefs.getBoolean("thermal_guard", true)) 45 else 0)
            val lowBattPct = prefs.getInt("low_battery_pause_pct", if (prefs.getBoolean("low_battery_guard", true)) 15 else 0)
            put("thermalGuard", thermTemp > 0)
            put("thermalGuardTempC", thermTemp)
            put("lowBatteryGuard", lowBattPct > 0)
            put("lowBatteryPausePct", lowBattPct)
            put("hapticsEnabled", prefs.getBoolean("haptics_enabled", true))
            put("completionAlertStyle", prefs.getString("completion_alert_style", "sound_vibrate") ?: "sound_vibrate")
            put("duplicateFilePolicy", prefs.getString("duplicate_file_policy", "rename") ?: "rename")
            put("minFreeStorageMb", prefs.getInt("min_free_storage_mb", 500))
            put("autoDeletePartials", prefs.getBoolean("auto_delete_partials", true))
            put("smartAutoShutdown", prefs.getBoolean("smart_auto_shutdown", true))
            put("colorLabControlStyle", prefs.getString("color_lab_ctrl_style", "dial") ?: "dial")
            put("colorLabClipSwitch", prefs.getString("color_lab_clip_switch", "reset") ?: "reset")
            put("gradeEngine", prefs.getString("grade_engine", "gpu") ?: "gpu")
            put("keepScreenAwake", prefs.getBoolean("keep_screen_awake", true))
            put("benchFps", prefs.getFloat("bench_fps", 0f).toDouble())
            put("isLowEndDevice", prefs.getBoolean("is_low_end_device", false))
            put("lowEndAutoTuned", prefs.getBoolean("low_end_autotuned_v1", false))
            put("hwTestJson", prefs.getString("hw_test_json", "") ?: "")
            put("cacheSizeBytes", if (cachedCacheBytes >= 0L) cachedCacheBytes else 0L)
            put("defaultMetadataPolicy", prefs.getString("default_metadata_policy", "forensic"))
            put("autoSuffixCollision", true)
            put("sampleRetentionDays", prefs.getInt("sample_retention_days", 15))
            put("presetRetentionDays", prefs.getInt("preset_retention_days", 30))
            put("historyRetentionDays", prefs.getInt("history_retention_days", 15))
        }.toString()
    }

    @JavascriptInterface
    fun saveSettings(settingsJsonStr: String): String {
        if (isPluginContext()) return blockedInPluginJson("saveSettings")
        val o = JSONObject(settingsJsonStr)
        prefs.edit().apply {
            if (o.has("theme")) {
                val t = o.getString("theme")
                putString("theme", t)
                activity.runOnUiThread { activity.applySystemBarTheme(t) }
            }
            if (o.has("defaultVaultFolder")) putString("default_vault_folder", o.getString("defaultVaultFolder"))
            if (o.has("originalSourcePolicy")) putString("original_source_policy", o.getString("originalSourcePolicy"))
            if (o.has("defaultSubfolderStyle")) putString("default_subfolder_style", o.getString("defaultSubfolderStyle"))
            if (o.has("defaultSuffixRule")) putString("default_suffix_rule", o.getString("defaultSuffixRule"))
            if (o.has("separateByType")) putBoolean("separate_by_type", o.optBoolean("separateByType", true))
            if (o.has("defaultThreads")) {
                putString("default_threads", o.getString("defaultThreads"))
                putBoolean("user_customized_settings", true)
            }
            // Only apply legacy hwPreference to decode/encode if NEITHER new hybrid key is present
            if (o.has("hwPreference") && !o.has("decodePreference") && !o.has("encodePreference")) {
                val hp = o.getString("hwPreference")
                putString("hw_preference", hp)
                putString("decode_preference", if (hp == "hw_fast") "hw" else "sw")
                putString("encode_preference", if (hp == "hw_fast") "hw" else "sw")
                putBoolean("user_customized_settings", true)
            } else if (o.has("hwPreference")) {
                putString("hw_preference", o.getString("hwPreference"))
                putBoolean("user_customized_settings", true)
            }
            if (o.has("decodePreference")) {
                val dp = if (o.getString("decodePreference") == "hw") "hw" else "sw"
                putString("decode_preference", dp)
                putBoolean("user_customized_settings", true)
            }
            if (o.has("encodePreference")) {
                val ep = if (o.getString("encodePreference") == "hw") "hw" else "sw"
                putString("encode_preference", ep)
                putString("hw_preference", if (ep == "hw") "hw_fast" else "sw_quality")
                putBoolean("user_customized_settings", true)
            }
            if (o.has("logLevel")) putString("log_level", o.getString("logLevel"))
            if (o.has("thermalGuardTempC")) {
                val tc = o.optInt("thermalGuardTempC", 45).coerceIn(0, 60)
                putInt("thermal_guard_temp_c", tc)
                putBoolean("thermal_guard", tc > 0)
            } else if (o.has("thermalGuard")) {
                val tg = o.optBoolean("thermalGuard", true)
                putBoolean("thermal_guard", tg)
                putInt("thermal_guard_temp_c", if (tg) 45 else 0)
            }
            if (o.has("lowBatteryPausePct")) {
                val bp = o.optInt("lowBatteryPausePct", 15).coerceIn(0, 50)
                putInt("low_battery_pause_pct", bp)
                putBoolean("low_battery_guard", bp > 0)
            } else if (o.has("lowBatteryGuard")) {
                val lb = o.optBoolean("lowBatteryGuard", true)
                putBoolean("low_battery_guard", lb)
                putInt("low_battery_pause_pct", if (lb) 15 else 0)
            }
            if (o.has("hapticsEnabled")) putBoolean("haptics_enabled", o.optBoolean("hapticsEnabled", true))
            if (o.has("completionAlertStyle")) {
                val cas = o.optString("completionAlertStyle", "sound_vibrate").lowercase(Locale.US)
                if (cas in setOf("silent", "vibrate", "sound", "sound_vibrate")) {
                    putString("completion_alert_style", cas)
                }
            }
            if (o.has("duplicateFilePolicy")) {
                val dfp = o.optString("duplicateFilePolicy", "rename").lowercase(Locale.US)
                if (dfp in setOf("rename", "overwrite", "skip")) {
                    putString("duplicate_file_policy", dfp)
                }
            }
            if (o.has("minFreeStorageMb")) {
                putInt("min_free_storage_mb", o.optInt("minFreeStorageMb", 500).coerceIn(0, 10240))
            }
            if (o.has("autoDeletePartials")) putBoolean("auto_delete_partials", o.optBoolean("autoDeletePartials", true))
            if (o.has("smartAutoShutdown")) putBoolean("smart_auto_shutdown", o.optBoolean("smartAutoShutdown", true))
            if (o.has("colorLabControlStyle")) {
                val cs = if (o.optString("colorLabControlStyle", "dial").equals("list", true)) "list" else "dial"
                putString("color_lab_ctrl_style", cs)
            }
            if (o.has("colorLabClipSwitch")) {
                val csw = if (o.optString("colorLabClipSwitch", "reset").equals("keep", true)) "keep" else "reset"
                putString("color_lab_clip_switch", csw)
            }
            if (o.has("gradeEngine")) {
                val ge = if (o.optString("gradeEngine", "gpu").equals("cpu", true)) "cpu" else "gpu"
                putString("grade_engine", ge)
            }
            if (o.has("keepScreenAwake")) {
                val keepOn = o.optBoolean("keepScreenAwake", true)
                putBoolean("keep_screen_awake", keepOn)
                if (!keepOn) activity.runOnUiThread { activity.applyKeepScreenAwake(false) }
            }
            if (o.has("defaultMetadataPolicy")) putString("default_metadata_policy", o.getString("defaultMetadataPolicy"))
            fun parseRetentionDays(key: String, fallback: Int): Int {
                val raw = o.opt(key) ?: return fallback
                if (raw is Number) return raw.toInt().coerceAtLeast(0)
                val s = raw.toString().trim().lowercase(Locale.US)
                if (s == "never" || s == "0" || s == "-1") return 0
                return s.toIntOrNull()?.coerceAtLeast(0) ?: fallback
            }
            if (o.has("sampleRetentionDays")) {
                val d = parseRetentionDays("sampleRetentionDays", 15)
                putInt("sample_retention_days", d)
                if (d > 0) {
                    try { VaultStorageManager.cleanupExpiredSamples(context, d) } catch (_: Throwable) {}
                }
            }
            if (o.has("presetRetentionDays")) {
                val d = parseRetentionDays("presetRetentionDays", 30)
                putInt("preset_retention_days", d)
                if (d > 0) {
                    try { runBlocking { db.presetDao().purgeExpiredDeletedPresets(System.currentTimeMillis() - d * 86_400_000L) } } catch (_: Throwable) {}
                }
            }
            if (o.has("historyRetentionDays")) {
                val d = parseRetentionDays("historyRetentionDays", 30)
                putInt("history_retention_days", d)
                if (d > 0) {
                    try { runBlocking { VaultStorageManager.cleanupExpiredHistoryAndLogs(context, d) } } catch (_: Throwable) {}
                }
            }
        }.apply()
        return JSONObject().put("ok", true).toString()
    }

    @JavascriptInterface
    fun deleteSourceFile(path: String): String {
        if (isPluginContext()) return blockedInPluginJson("deleteSourceFile")
        return try {
            val f = File(path)
            val canon = f.canonicalPath
            val internalDir = context.filesDir.canonicalPath
            val cacheDirPath = context.cacheDir.canonicalPath
            if (canon.startsWith(internalDir) || canon.startsWith(cacheDirPath) ||
                canon.startsWith("/system") || canon.startsWith("/data/data")) {
                return JSONObject().put("ok", false).put("deleted", false).put("error", "Security Guard: Protected path").toString()
            }
            val knownInput = runBlocking {
                db.jobDao().getAllJobs().any { j ->
                    try { File(j.inputPath).canonicalPath == canon } catch (_: Throwable) { j.inputPath == path }
                }
            }
            if (!knownInput) {
                return JSONObject().put("ok", false).put("deleted", false).put("error", "Security Guard: Only converted job source files can be deleted").toString()
            }
            val deleted = if (f.exists() && f.isFile) f.delete() else false
            if (deleted) {
                try {
                    MediaScannerConnection.scanFile(context, arrayOf(f.absolutePath), null, null)
                } catch (_: Throwable) {}
            }
            JSONObject().put("ok", true).put("deleted", deleted).toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("deleted", false).put("error", t.message ?: "Delete failed").toString()
        }
    }

    private fun dirSizeBytes(dir: File?): Long {
        if (dir == null || !dir.exists()) return 0L
        var total = 0L
        try {
            dir.listFiles()?.forEach { f ->
                total += if (f.isDirectory) dirSizeBytes(f) else f.length()
            }
        } catch (_: Throwable) {}
        return total
    }

    private fun deleteDirChildren(dir: File?): Long {
        if (dir == null || !dir.exists()) return 0L
        var freed = 0L
        try {
            dir.listFiles()?.forEach { f ->
                if (f.isDirectory) {
                    freed += deleteDirChildren(f)
                    try { f.delete() } catch (_: Throwable) {}
                } else {
                    val sz = f.length()
                    if (try { f.delete() } catch (_: Throwable) { false }) {
                        freed += sz
                    }
                }
            }
        } catch (_: Throwable) {}
        return freed
    }

    private fun computeCacheBytes(): Long {
        var total = dirSizeBytes(context.cacheDir)
        val ext = context.externalCacheDir
        if (ext != null && ext.absolutePath != context.cacheDir.absolutePath) {
            total += dirSizeBytes(ext)
        }
        return total
    }

    @JavascriptInterface
    fun clearCache(): String {
        if (isPluginContext()) return blockedInPluginJson("clearCache")
        cachedCacheBytes = 0L
        lastCacheScanAt = System.currentTimeMillis()
        var bytesFreed = 0L
        try {
            bytesFreed += deleteDirChildren(context.cacheDir)
            val ext = context.externalCacheDir
            if (ext != null && ext.absolutePath != context.cacheDir.absolutePath) {
                bytesFreed += deleteDirChildren(ext)
            }
            activity.clearWebViewCache()
        } catch (_: Throwable) {}
        val remaining = computeCacheBytes()
        return JSONObject()
            .put("ok", true)
            .put("bytesFreed", bytesFreed)
            .put("remainingBytes", remaining)
            .toString()
    }

    @JavascriptInterface
    fun exportShellScript(filename: String, content: String): String {
        return try {
            val dir = VaultStorageManager.getModuleDir(context, "Terminal_Commands")
            val base = File(filename).nameWithoutExtension
                .replace(Regex("[^a-zA-Z0-9._-]+"), "_")
                .trim('_')
                .ifBlank { "vault_command" }
            val target = VaultStorageManager.resolveNonConflictingFile(dir, base, "sh")
            val normalized = content.replace("\r\n", "\n").replace("\r", "\n")
            target.writeText(if (normalized.endsWith("\n")) normalized else "$normalized\n", Charsets.UTF_8)
            JSONObject().put("ok", true).put("path", target.absolutePath).toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", "${t.javaClass.simpleName}: ${t.message}").toString()
        }
    }

    @JavascriptInterface
    fun exportTerminalCommandText(filename: String, content: String): String {
        return try {
            val dir = VaultStorageManager.getModuleDir(context, "Terminal_Commands")
            val base = File(filename).nameWithoutExtension
                .replace(Regex("[^a-zA-Z0-9._-]+"), "_")
                .trim('_')
                .ifBlank { "vault_command" }
            val target = VaultStorageManager.resolveNonConflictingFile(dir, base, "txt")
            val normalized = content.replace("\r\n", "\n").replace("\r", "\n")
            target.writeText(if (normalized.endsWith("\n")) normalized else "$normalized\n", Charsets.UTF_8)
            JSONObject().put("ok", true).put("path", target.absolutePath).toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", "${t.javaClass.simpleName}: ${t.message}").toString()
        }
    }

    private fun executeFfmpegWithProgress(
        cmd: String,
        expectedDurationMs: Long,
        onSessionStarted: ((Long) -> Unit)? = null,
        onTick: (Int, Float, Long) -> Unit
    ): com.arthenica.ffmpegkit.FFmpegSession {
        val latch = CountDownLatch(1)
        var lastTick = 0L
        val session = FFmpegKit.executeAsync(
            cmd,
            { _ -> latch.countDown() },
            { _ -> },
            { stats ->
                val now = System.currentTimeMillis()
                if (now - lastTick >= 150L) {
                    lastTick = now
                    val tMs = stats.time.toLong().coerceAtLeast(0L)
                    val pct = if (expectedDurationMs > 0L) ((tMs.toDouble() / expectedDurationMs.toDouble()) * 100.0).toInt().coerceIn(5, 98) else 50
                    onTick(pct, stats.videoFps, tMs)
                }
            }
        )
        try { onSessionStarted?.invoke(session.sessionId) } catch (_: Throwable) {}
        try { latch.await() } catch (_: InterruptedException) {}
        return session
    }

    private fun emitUiProgress(fnName: String, pct: Int, stage: String, detail: String = "") {
        val payload = JSONObject().apply {
            put("pct", pct.coerceIn(0, 100))
            put("stage", stage)
            put("detail", detail)
        }.toString().replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
        activity.runOnUiThread {
            activity.evalJsFromBridge("window.$fnName && window.$fnName($payload);")
        }
    }

    @JavascriptInterface
    fun generateTestSample(presetJsonStr: String): String {
        val o = JSONObject(presetJsonStr)
        val type = o.optString("type", "video")
        val dir = VaultStorageManager.getModuleDir(context, "Samples")
        val baseName = o.optString("baseName", "sample_test")
        val ext = o.optString("ext", "mp4").trimStart('.')
        val argsTemplate = o.optString("argsTemplate", "")
        val outFile = VaultStorageManager.resolveNonConflictingFile(dir, baseName, ext)

        val safeOut = escapeFfmpegQuotedPath(outFile.absolutePath)
        val finalCmd = if (argsTemplate.isNotBlank()) {
            argsTemplate.replace("{OUTPUT}", "\"$safeOut\"")
        } else {
            "-y -f lavfi -i testsrc2=size=1280x720:rate=30 -f lavfi -i sine=frequency=440:sample_rate=48000 -t 3 -c:v libx264 -pix_fmt yuv420p -c:a aac \"$safeOut\""
        }

        Thread {
            if (prefs.getBoolean("keep_screen_awake", true)) activity.setKeepScreenAwake(true)
            val res = try {
                outFile.parentFile?.mkdirs()
                val durMatch = Regex("-t\\s+(\\d+(?:\\.\\d+)?)").find(finalCmd)
                val targetDurMs = ((durMatch?.groupValues?.getOrNull(1)?.toDoubleOrNull() ?: 3.0) * 1000.0).toLong().coerceAtLeast(1000L)
                emitUiProgress("onSampleProgress", 10, "Initializing FFmpeg lavfi generator...", outFile.name)
                var session = executeFfmpegWithProgress(finalCmd, targetDurMs) { pct, fps, tMs ->
                    val fpsTxt = if (fps > 0f) " · ${fps.toInt()} fps" else ""
                    emitUiProgress("onSampleProgress", pct, "Generating ${ext.uppercase()} sample ($pct%$fpsTxt)...", "${tMs}ms / ${targetDurMs}ms")
                }
                var ok = ReturnCode.isSuccess(session.returnCode) && outFile.exists() && outFile.length() > 0L
                // Automatic fallback if libsvtav1 is unavailable or rejects a parameter -> try libaom-av1, then av1_mediacodec
                if (!ok && finalCmd.contains("libsvtav1")) {
                    if (outFile.exists()) outFile.delete()
                    emitUiProgress("onSampleProgress", 22, "Switching to libaom-av1 encoder fallback...", outFile.name)
                    val fallbackCmd = finalCmd
                        .replace("libsvtav1", "libaom-av1")
                        .replace(Regex("-preset\\s+\\S+"), "-cpu-used 8 -row-mt 1")
                        .replace(Regex("-bf\\s+\\d+"), "")
                        .replace(Regex("-maxrate\\s+\\S+"), "")
                        .replace(Regex("-bufsize\\s+\\S+"), "")
                        .replace(Regex("-refs\\s+\\d+"), "")
                        .replace(Regex("-tune\\s+\\S+"), "")
                        .replace(Regex("-level\\s+\\S+"), "")
                        .replace(Regex("-profile:v\\s+\\S+"), "")
                        .replace(Regex("\\s+"), " ")
                        .trim()
                    session = executeFfmpegWithProgress(fallbackCmd, targetDurMs) { pct, fps, tMs ->
                        val fpsTxt = if (fps > 0f) " · ${fps.toInt()} fps" else ""
                        emitUiProgress("onSampleProgress", pct, "Encoding AV1 (libaom-av1) $pct%$fpsTxt...", "${tMs}ms / ${targetDurMs}ms")
                    }
                    ok = ReturnCode.isSuccess(session.returnCode) && outFile.exists() && outFile.length() > 0L
                    if (!ok && !finalCmd.contains("-still-picture")) {
                        if (outFile.exists()) outFile.delete()
                        emitUiProgress("onSampleProgress", 30, "Trying hardware av1_mediacodec...", outFile.name)
                        val mcCmd = finalCmd
                            .replace("libsvtav1", "av1_mediacodec")
                            .replace(Regex("-crf\\s+\\d+"), "-b:v 6M")
                            .replace(Regex("-preset\\s+\\S+"), "")
                            .replace(Regex("-bf\\s+\\d+"), "")
                            .replace(Regex("-refs\\s+\\d+"), "")
                            .replace(Regex("-tune\\s+\\S+"), "")
                            .replace(Regex("-level\\s+\\S+"), "")
                            .replace(Regex("-profile:v\\s+\\S+"), "")
                            .replace(Regex("\\s+"), " ")
                            .trim()
                        session = executeFfmpegWithProgress(mcCmd, targetDurMs) { pct, fps, tMs ->
                            val fpsTxt = if (fps > 0f) " · ${fps.toInt()} fps" else ""
                            emitUiProgress("onSampleProgress", pct, "Encoding AV1 (HW) $pct%$fpsTxt...", "${tMs}ms / ${targetDurMs}ms")
                        }
                        ok = ReturnCode.isSuccess(session.returnCode) && outFile.exists() && outFile.length() > 0L
                    }
                }
                // Automatic fallback if libvpx-vp9 fails with 10-bit or profile mismatch -> retry with yuv420p
                if (!ok && finalCmd.contains("libvpx-vp9")) {
                    if (outFile.exists()) outFile.delete()
                    emitUiProgress("onSampleProgress", 25, "Retrying VP9 with compatible 8-bit profile...", outFile.name)
                    val fallbackVp9 = finalCmd
                        .replace("-deadline realtime", "-deadline good -cpu-used 5 -row-mt 1")
                        .replace("yuv420p10le", "yuv420p")
                        .replace("yuv422p", "yuv420p")
                    session = executeFfmpegWithProgress(fallbackVp9, targetDurMs) { pct, fps, tMs ->
                        val fpsTxt = if (fps > 0f) " · ${fps.toInt()} fps" else ""
                        emitUiProgress("onSampleProgress", pct, "Encoding VP9 fallback ($pct%$fpsTxt)...", "${tMs}ms / ${targetDurMs}ms")
                    }
                    ok = ReturnCode.isSuccess(session.returnCode) && outFile.exists() && outFile.length() > 0L
                }
                emitUiProgress("onSampleProgress", 98, if (ok) "Indexing saved sample..." else "Finalizing...", outFile.name)
                if (ok) {
                    try { MediaScannerConnection.scanFile(context, arrayOf(outFile.absolutePath), null, null) } catch (_: Throwable) {}
                }
                try {
                    val mType = when (type.lowercase()) {
                        "audio" -> "Audio"
                        "image" -> "Image"
                        else -> "Video"
                    }
                    runBlocking {
                        db.jobDao().upsertJob(
                            JobEntity(
                                id = UUID.randomUUID().toString(),
                                module = "Sample_Tester",
                                mediaType = mType,
                                inputPath = "lavfi ($mType sample)",
                                outputPath = outFile.absolutePath,
                                commandArgs = finalCmd,
                                status = if (ok) "DONE" else "FAILED",
                                progressPct = if (ok) 100 else 0,
                                errorLog = if (ok) "" else (session.failStackTrace ?: session.allLogsAsString ?: "Sample failed").takeLast(400)
                            )
                        )
                    }
                } catch (_: Throwable) {}
                JSONObject().apply {
                    put("ok", ok)
                    put("type", type)
                    put("name", outFile.name)
                    put("path", outFile.absolutePath)
                    put("sizeBytes", if (outFile.exists()) outFile.length() else 0L)
                    put("error", if (ok) "" else (session.failStackTrace ?: session.allLogsAsString ?: "FFmpeg error").takeLast(300))
                }.toString()
            } catch (t: Throwable) {
                JSONObject().apply {
                    put("ok", false)
                    put("type", type)
                    put("name", outFile.name)
                    put("path", outFile.absolutePath)
                    put("sizeBytes", 0L)
                    put("error", "${t.javaClass.simpleName}: ${t.message}")
                }.toString()
            } finally {
                activeIntegrityFfmpegSessionId = -1L
                activity.setKeepScreenAwake(false)
            }
            activity.runOnUiThread {
                val safeRes = res.replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
                activity.evalJsFromBridge("window.onSampleGenerated && window.onSampleGenerated($safeRes);")
            }
        }.start()

        return JSONObject().put("started", true).put("targetPath", outFile.absolutePath).toString()
    }

    @JavascriptInterface
    fun listSamples(): String {
        val retDays = prefs.getInt("sample_retention_days", 15)
        if (retDays > 0) { try { VaultStorageManager.cleanupExpiredSamples(context, retDays) } catch (_: Throwable) {} }
        val dir = VaultStorageManager.getModuleDir(context, "Samples")
        val arr = JSONArray()
        dir.listFiles()
            ?.filter { it.isFile }
            ?.sortedByDescending { it.lastModified() }
            ?.forEach { f ->
                arr.put(JSONObject().apply {
                    put("name", f.name)
                    put("path", f.absolutePath)
                    put("sizeBytes", f.length())
                    put("ext", f.extension.lowercase())
                    put("modifiedAt", f.lastModified())
                })
            }
        return arr.toString()
    }

    @JavascriptInterface
    fun deleteSample(path: String): String {
        if (isPluginContext()) return blockedInPluginJson("deleteSample")
        return try {
            val samplesDir = VaultStorageManager.getModuleDir(context, "Samples").canonicalPath
            val f = File(path)
            val canon = f.canonicalPath
            if (!canon.startsWith(samplesDir + File.separator)) {
                return JSONObject().put("ok", false).put("error", "Security Guard: Path outside Samples folder").toString()
            }
            val ok = f.exists() && f.isFile && f.delete()
            JSONObject().put("ok", ok).toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", t.message ?: "Delete failed").toString()
        }
    }

    @Volatile private var activeIntegrityFfmpegSessionId: Long = -1L

    @JavascriptInterface
    fun cancelIntegrityScan() {
        val sid = activeIntegrityFfmpegSessionId
        if (sid > 0L) {
            try { FFmpegKit.cancel(sid) } catch (_: Throwable) {}
            activeIntegrityFfmpegSessionId = -1L
        }
    }

    @JavascriptInterface
    fun runIntegrityCheckModeAsync(uriOrPath: String, scanMode: String): String {
        val mode = scanMode.lowercase(Locale.US).trim()
        val fastKeyframe = mode == "fast_keyframe"
        val deep = mode == "deep" || mode == "forensic"
        val forensic = mode == "forensic"
        Thread {
            if (prefs.getBoolean("keep_screen_awake", true)) activity.setKeepScreenAwake(true)
            val res = try {
                runIntegrityCheckInternal(uriOrPath, deep, forensic, fastKeyframe)
                    .replace("\u2028", "\\u2028")
                    .replace("\u2029", "\\u2029")
            } finally {
                activity.setKeepScreenAwake(false)
            }
            activity.runOnUiThread {
                activity.evalJsFromBridge("window.onIntegrityResult && window.onIntegrityResult($res);")
            }
        }.start()
        return JSONObject().put("started", true).toString()
    }

    @JavascriptInterface
    fun runIntegrityCheckAsync(uriOrPath: String, deepScan: Boolean): String {
        return runIntegrityCheckModeAsync(uriOrPath, if (deepScan) "deep" else "quick")
    }

    @JavascriptInterface
    fun runIntegrityCheck(uriOrPath: String, deepScan: Boolean): String {
        return runIntegrityCheckInternal(uriOrPath, deepScan, false)
    }

    private fun runIntegrityCheckInternal(uriOrPath: String, deepScan: Boolean, forensicScan: Boolean, fastKeyframe: Boolean = false): String {
        val t0 = System.currentTimeMillis()
        return try {
            val path = VaultStorageManager.resolveInputPath(context, uriOrPath)
            val file = File(path)
            val ext = file.extension.lowercase(Locale.US)
            val sizeBytes = if (file.exists()) file.length() else 0L

            if (!file.exists() || sizeBytes <= 0L) {
                return JSONObject().apply {
                    put("ok", false)
                    put("verdict", "CORRUPTED")
                    put("healthScore", 0)
                    put("path", path)
                    put("filename", file.name)
                    put("extension", ext)
                    put("fileSizeBytes", sizeBytes)
                    put("headerValid", false)
                    put("decodeErrorCount", 1)
                    put("summary", "File is missing or 0 bytes (empty).")
                    put("elapsedMs", System.currentTimeMillis() - t0)
                }.toString()
            }

            emitUiProgress("onIntegrityProgress", 8, "Reading binary magic bytes & EOF tail...", file.name)
            // 1. Read first 64 & last 64 bytes for magic signature & null-tail / EOF checks
            val headBytes = ByteArray(minOf(64L, sizeBytes).toInt())
            val tailBytes = ByteArray(minOf(64L, sizeBytes).toInt())
            RandomAccessFile(file, "r").use { raf ->
                raf.readFully(headBytes)
                raf.seek(maxOf(0L, sizeBytes - tailBytes.size))
                raf.readFully(tailBytes)
            }
            val safePath = path.replace("\"", "\\\"")
            val isUncompressedAudio = ext in setOf("wav", "aiff", "aif", "pcm")
            val nullTailDetected = !isUncompressedAudio && tailBytes.size >= 32 && tailBytes.all { it == 0.toByte() }
            fun hAt(i: Int): Int = if (i < headBytes.size) (headBytes[i].toInt() and 0xFF) else -1
            fun ascii(start: Int, len: Int): String = if (start + len <= headBytes.size) String(headBytes, start, len, Charsets.US_ASCII) else ""

            val detectedSig = when {
                headBytes.size >= 12 && ascii(4, 4) == "ftyp" -> "ISO-BMFF (${ascii(8, 4).trim()})"
                hAt(0) == 0x1A && hAt(1) == 0x45 && hAt(2) == 0xDF && hAt(3) == 0xA3 -> "EBML (MKV/WebM)"
                ascii(0, 4) == "RIFF" && ascii(8, 4) == "WEBP" -> "RIFF/WebP"
                ascii(0, 4) == "RIFF" && ascii(8, 4) == "WAVE" -> "RIFF/WAV"
                ascii(0, 4) == "RIFF" && ascii(8, 4) == "AVI " -> "RIFF/AVI"
                ascii(0, 4) == "FORM" && ascii(8, 4) == "AIFF" -> "AIFF"
                ascii(0, 4) == "fLaC" -> "FLAC"
                ascii(0, 4) == "OggS" -> "Ogg/Opus"
                ascii(0, 5) == "#!AMR" -> "AMR"
                hAt(0) == 0x0B && hAt(1) == 0x77 -> "AC-3"
                ascii(0, 3) == "FLV" -> "FLV"
                hAt(0) == 0x47 -> "MPEG-TS"
                hAt(0) == 0xFF && (hAt(1) and 0xF6) == 0xF0 -> "AAC (ADTS)"
                ascii(0, 3) == "ID3" || (hAt(0) == 0xFF && (hAt(1) and 0xE0) == 0xE0) -> "MPEG/MP3"
                hAt(0) == 0xFF && hAt(1) == 0xD8 && hAt(2) == 0xFF -> "JPEG (SOI)"
                hAt(0) == 0x89 && ascii(1, 3) == "PNG" -> "PNG"
                ascii(0, 6) == "GIF89a" || ascii(0, 6) == "GIF87a" -> "GIF"
                ascii(0, 2) == "BM" -> "BMP"
                (hAt(0) == 0x49 && hAt(1) == 0x49 && hAt(2) == 0x2A && hAt(3) == 0x00) || (hAt(0) == 0x4D && hAt(1) == 0x4D && hAt(2) == 0x00 && hAt(3) == 0x2A) -> "TIFF"
                else -> "Unknown (${headBytes.take(4).joinToString(" ") { String.format("%02X", it) }})"
            }
            val sigValid = !detectedSig.startsWith("Unknown")
            val isIsoBmffExt = ext in setOf("mp4", "m4v", "mov", "m4a", "3gp", "heic", "heif", "avif")
            val sigMismatch = when (ext) {
                "mp4", "m4v", "mov", "m4a", "3gp", "heic", "heif", "avif" -> !detectedSig.startsWith("ISO-BMFF")
                "mkv", "webm", "mka" -> !detectedSig.startsWith("EBML")
                "jpg", "jpeg" -> !detectedSig.startsWith("JPEG")
                "png" -> detectedSig != "PNG"
                "webp" -> detectedSig != "RIFF/WebP"
                "flac" -> detectedSig != "FLAC"
                "ogg", "opus" -> detectedSig != "Ogg/Opus"
                "wav" -> detectedSig != "RIFF/WAV"
                "mp3" -> detectedSig != "MPEG/MP3"
                else -> false
            }

            emitUiProgress("onIntegrityProgress", 18, "Inspecting container boxes & atoms...", detectedSig)
            // 2. Walk ISO-BMFF boxes (for MP4/MOV/M4A/HEIC/AVIF) to verify moov/meta atom & truncation
            var moovFound = false
            var moovBeforeMdat = false
            var metaFound = false
            var mdatSeen = false
            var truncatedAtom = false
            if (isIsoBmffExt && detectedSig.startsWith("ISO-BMFF")) {
                try {
                    RandomAccessFile(file, "r").use { raf ->
                        var pos = 0L
                        var guard = 0
                        while (pos + 8 <= sizeBytes && guard < 256) {
                            guard++
                            raf.seek(pos)
                            var boxSize = raf.readInt().toLong() and 0xFFFFFFFFL
                            val typeBytes = ByteArray(4)
                            raf.readFully(typeBytes)
                            val boxType = String(typeBytes, Charsets.US_ASCII)
                            if (boxSize == 1L && pos + 16 <= sizeBytes) {
                                boxSize = raf.readLong()
                            } else if (boxSize == 0L) {
                                boxSize = sizeBytes - pos
                            }
                            if (boxSize < 8L || pos + boxSize > sizeBytes) { truncatedAtom = true; break }
                            if (boxType == "moov") {
                                moovFound = true
                                if (!mdatSeen) moovBeforeMdat = true
                            } else if (boxType == "meta") {
                                metaFound = true
                            } else if (boxType == "mdat") {
                                mdatSeen = true
                            }
                            pos += boxSize
                        }
                    }
                } catch (_: Throwable) {}
            }

            emitUiProgress("onIntegrityProgress", 28, "Probing container & stream headers (FFprobe)...", file.name)
            // 3. FFprobe container & stream inspection
            val probe = FFprobeKit.getMediaInformation(path)
            val info = probe.mediaInformation
            val rawProps = info?.allProperties ?: JSONObject()
            val fmtObj = rawProps.optJSONObject("format") ?: JSONObject()
            val streamsArr = rawProps.optJSONArray("streams") ?: JSONArray()
            val chaptersArr = rawProps.optJSONArray("chapters") ?: JSONArray()
            val headerOk = info != null && streamsArr.length() > 0

            val isPhotoExt = NativePhotoEngine.isImageExtension(ext)
            val isAudioExt = ext in setOf("mp3", "flac", "opus", "m4a", "wav", "ogg", "ac3", "aac", "wma", "mka", "amr", "aiff")
            var vObj: JSONObject? = null
            var aObj: JSONObject? = null
            var vCount = 0
            var aCount = 0
            var subCount = 0
            var coverArtCount = 0
            for (i in 0 until streamsArr.length()) {
                val s = streamsArr.optJSONObject(i) ?: continue
                val ct = s.optString("codec_type", "")
                val att = s.optJSONObject("disposition")?.optInt("attached_pic", 0) ?: 0
                val cn = s.optString("codec_name", "").lowercase(Locale.US)
                if (ct.equals("video", true)) {
                    if (att == 1 || (isAudioExt && cn in setOf("mjpeg", "png", "webp", "bmp"))) {
                        coverArtCount++
                    } else {
                        vCount++
                        if (vObj == null) vObj = s
                    }
                } else if (ct.equals("audio", true)) {
                    aCount++
                    if (aObj == null) aObj = s
                } else if (ct.equals("subtitle", true)) {
                    subCount++
                }
            }
            val mediaKind = when {
                isPhotoExt -> "photo"
                vCount > 0 && !isAudioExt -> "video"
                aCount > 0 || isAudioExt -> "audio"
                else -> "video"
            }

            val isMp4VideoOrAudio = (mediaKind != "photo") && ext in setOf("mp4", "m4v", "mov", "m4a", "3gp")
            val durationSec = fmtObj.optString("duration", "0").toDoubleOrNull() ?: 0.0
            val overallBitrate = fmtObj.optString("bit_rate", "0").toLongOrNull() ?: 0L
            val probeScore = fmtObj.optInt("probe_score", 0)
            val vDur = vObj?.optString("duration", "0")?.toDoubleOrNull() ?: durationSec
            val aDur = aObj?.optString("duration", "0")?.toDoubleOrNull() ?: durationSec
            val avDriftMs = if (mediaKind == "video" && vCount > 0 && aCount > 0 && vDur > 0 && aDur > 0) Math.round(Math.abs(vDur - aDur) * 1000.0) else 0L
            val avDriftLabel = if (mediaKind == "video" && vCount > 0 && aCount > 0 && vDur > 0 && aDur > 0) {
                val diffMs = Math.round((aDur - vDur) * 1000.0)
                when {
                    diffMs > 100L -> "Audio extends ${diffMs} ms past Video (${String.format(Locale.US, "%.2f", diffMs / 1000.0)}s)"
                    diffMs < -100L -> "Audio ends ${-diffMs} ms before Video (${String.format(Locale.US, "%.2f", (-diffMs) / 1000.0)}s behind)"
                    else -> "Video & Audio durations aligned (${avDriftMs} ms delta)"
                }
            } else ""

            val fmtTags = fmtObj.optJSONObject("tags")
            val aTags = aObj?.optJSONObject("tags")
            val audioTagCount = (fmtTags?.length() ?: 0) + (aTags?.length() ?: 0)

            var sizeConsistencyPct = 0
            var sizeMismatchWarning = false
            if (mediaKind != "photo" && durationSec > 0.5 && overallBitrate > 0L) {
                val expectedBytes = (durationSec * overallBitrate) / 8.0
                if (expectedBytes > 0) {
                    sizeConsistencyPct = Math.round((sizeBytes / expectedBytes) * 100.0).toInt().coerceIn(1, 999)
                    if (coverArtCount == 0 && subCount == 0 && (sizeConsistencyPct < 60 || sizeConsistencyPct > 160)) sizeMismatchWarning = true
                }
            }

            // Helper to categorize FFmpeg error lines
            fun analyzeFfmpegLogs(logs: String, rcSuccess: Boolean): List<Any> {
                val lines = logs.trim().lines().filter { it.isNotBlank() }
                val total = if (!rcSuccess || lines.isNotEmpty()) maxOf(lines.size, if (rcSuccess) 0 else 1) else 0
                var pts = 0; var eof = 0; var corrupt = 0
                lines.forEach { ln ->
                    val low = ln.lowercase(Locale.US)
                    if (low.contains("dts") || low.contains("pts") || low.contains("monoton") || low.contains("timestamp") || low.contains("discontinu")) pts++
                    if (low.contains("eof") || low.contains("truncat") || low.contains("premature") || low.contains("moov atom not found") || low.contains("unexpected end") || low.contains("invalid data")) eof++
                    if (low.contains("corrupt") || low.contains("error while decoding") || low.contains("concealing") || low.contains("missing reference") || low.contains("invalid nal") || low.contains("invalid data") || low.contains("invalid frame") || low.contains("decode_slice_header") || low.contains("non-existing pps") || low.contains("cabac") || low.contains("damaged") || low.contains("overread") || low.contains("crc") || low.contains("broken") || low.contains("illegal")) corrupt++
                }
                return listOf(total, corrupt, pts, eof, lines)
            }

            // 4. Media-Type-Specific Corruption Scans!
            var demuxErrors = 0
            var videoDecodeErrors = 0
            var audioDecodeErrors = 0
            var photoDecodeErrors = 0
            var coverArtValid = true
            var corruptFrameErrors = 0
            var timestampErrors = 0
            var eofErrors = 0
            val frozenRangesList = mutableListOf<String>()
            val blackRangesList = mutableListOf<String>()
            val silenceRangesList = mutableListOf<String>()
            var midFrozenCount = 0
            var midBlackCount = 0
            var midSilenceCount = 0
            var isClippingAudio = false
            var isLoudMaster = false
            var clipSampleCount = 0L
            var flatFactorMax = 0.0
            var maxVolDbStr = ""
            var meanVolDbStr = ""
            var deadChannelMsg = ""
            var isVfrVideo = false
            var isHdrVideo = false
            var isOddResVideo = false
            var isInterlacedVideo = false
            var heavyCompMsg = ""
            var lowBitrateAudioMsg = ""
            var photoTruncatedTail = false
            var photoWideGamut = false
            var photoHasGps = false
            fun fmtTs(sec: Double): String {
                val s = sec.toInt().coerceAtLeast(0)
                return "${s / 60}:${String.format(Locale.US, "%02d", s % 60)}"
            }
            fun isMidFileSegment(st: Double, en: Double, totalDur: Double): Boolean {
                if (totalDur <= 6.0) return false
                val edge = minOf(3.0, totalDur * 0.08)
                return st >= edge && en <= (totalDur - edge)
            }
            fun analyzeForensicAudioLogs(afLogs: String, logSink: MutableList<String>) {
                var curSStart: Double? = null
                Regex("silence_start:\\s*([0-9.]+)|silence_end:\\s*([0-9.]+)\\s*\\|\\s*silence_duration:\\s*([0-9.]+)").findAll(afLogs).forEach { sm ->
                    val st = sm.groupValues[1].toDoubleOrNull()
                    val en = sm.groupValues[2].toDoubleOrNull()
                    val dur = sm.groupValues[3].toDoubleOrNull()
                    if (st != null) curSStart = st
                    else if (en != null && dur != null) {
                        val sV = curSStart ?: (en - dur).coerceAtLeast(0.0)
                        if (isMidFileSegment(sV, en, durationSec)) midSilenceCount++
                        silenceRangesList.add("${fmtTs(sV)} → ${fmtTs(en)} (${String.format(Locale.US, "%.1f", dur)}s)")
                        curSStart = null
                    }
                }
                if (silenceRangesList.isNotEmpty()) logSink.add("[AUDIO SILENCE GAPS]\n" + silenceRangesList.joinToString("\n"))
                val maxM = Regex("max_volume:\\s*(-?[0-9.]+)\\s*dB").find(afLogs)?.groupValues?.getOrNull(1)?.toDoubleOrNull()
                val meanM = Regex("mean_volume:\\s*(-?[0-9.]+)\\s*dB").find(afLogs)?.groupValues?.getOrNull(1)?.toDoubleOrNull()
                val nSamples = Regex("n_samples:\\s*(\\d+)").find(afLogs)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
                val hist0db = Regex("histogram_0db:\\s*(\\d+)").find(afLogs)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
                clipSampleCount = hist0db
                Regex("Flat factor:\\s*([0-9.]+)").findAll(afLogs).forEach { fm ->
                    val fv = fm.groupValues[1].toDoubleOrNull() ?: 0.0
                    if (fv > flatFactorMax) flatFactorMax = fv
                }
                if (maxM != null) {
                    maxVolDbStr = String.format(Locale.US, "%.1f dB", maxM)
                    val histRatio = if (nSamples > 0L) hist0db.toDouble() / nSamples.toDouble() else 0.0
                    // Real sustained digital clipping vs normal 0.0 dB commercial limiter mastering
                    isClippingAudio = (maxM >= -0.05) && (flatFactorMax >= 0.05 || (hist0db >= 500L && histRatio >= 0.001))
                    isLoudMaster = !isClippingAudio && (maxM >= -0.3)
                }
                if (meanM != null) meanVolDbStr = String.format(Locale.US, "%.1f dB", meanM)
                val chPeaks = mutableListOf<Pair<Int, Double>>()
                var curCh = 0
                afLogs.lineSequence().forEach { line ->
                    if (line.contains("Overall")) {
                        curCh = 0
                    } else {
                        val chM = Regex("Channel:\\s*(\\d+)").find(line)
                        if (chM != null) curCh = chM.groupValues[1].toIntOrNull() ?: 0
                        else if (curCh > 0 && line.contains("Peak level dB:")) {
                            val pkStr = line.substringAfter("Peak level dB:").trim()
                            val pkVal = if (pkStr.contains("-inf", true)) -999.0 else (pkStr.split(Regex("\\s+")).firstOrNull()?.toDoubleOrNull() ?: 0.0)
                            chPeaks.add(Pair(curCh, pkVal))
                        }
                    }
                }
                val ch1 = chPeaks.firstOrNull { it.first == 1 }?.second
                val ch2 = chPeaks.firstOrNull { it.first == 2 }?.second
                if (ch1 != null && ch2 != null) {
                    if (ch1 <= -80.0 && ch2 > -50.0) deadChannelMsg = "Left channel dead (${if (ch1 < -200) "-inf" else String.format(Locale.US, "%.1f", ch1)} dB) while Right is active"
                    else if (ch2 <= -80.0 && ch1 > -50.0) deadChannelMsg = "Right channel dead (${if (ch2 < -200) "-inf" else String.format(Locale.US, "%.1f", ch2)} dB) while Left is active"
                }
                if (deadChannelMsg.isNotEmpty()) logSink.add("[DEAD STEREO CHANNEL]\n$deadChannelMsg")
            }
            val logBlocks = mutableListOf<String>()

            var bitmapDecoded = true
            var bitmapConfig = "—"
            var imageEofValid = true
            var imageEofNote = ""
            var exifValid = true
            var exifTagCount = 0
            var resolution = if (vObj != null) "${vObj.optInt("width", 0)}×${vObj.optInt("height", 0)}" else ""

            if (mediaKind == "photo") {
                // PHOTO-ONLY CHECKS: EOF markers + WebP RIFF size + HEIC/AVIF boxes + BitmapFactory + ExifInterface + FFmpeg image bitstream
                if (ext == "jpg" || ext == "jpeg") {
                    var foundEoi = false
                    for (i in 0 until tailBytes.size - 1) {
                        if ((tailBytes[i].toInt() and 0xFF) == 0xFF && (tailBytes[i + 1].toInt() and 0xFF) == 0xD9) {
                            foundEoi = true; break
                        }
                    }
                    imageEofValid = foundEoi
                    imageEofNote = if (foundEoi) "JPEG EOI (FF D9) intact" else "Missing JPEG EOI (FF D9) — truncated image"
                } else if (ext == "png") {
                    val tailStr = String(tailBytes, Charsets.ISO_8859_1)
                    imageEofValid = tailStr.contains("IEND")
                    imageEofNote = if (imageEofValid) "PNG IEND chunk intact" else "Missing PNG IEND chunk — truncated image"
                } else if (ext == "webp" && headBytes.size >= 12 && ascii(0, 4) == "RIFF") {
                    val riffSize = ((headBytes[4].toLong() and 0xFF) or ((headBytes[5].toLong() and 0xFF) shl 8) or ((headBytes[6].toLong() and 0xFF) shl 16) or ((headBytes[7].toLong() and 0xFF) shl 24)) + 8L
                    imageEofValid = sizeBytes >= riffSize
                    imageEofNote = if (imageEofValid) "WebP RIFF chunk size matches (${riffSize} B)" else "WebP truncated (${sizeBytes} B < expected ${riffSize} B)"
                } else if (ext in setOf("heic", "heif", "avif")) {
                    imageEofValid = !truncatedAtom && metaFound
                    imageEofNote = if (imageEofValid) "ISO-BMFF meta & mdat boxes intact" else (if (truncatedAtom) "Truncated HEIC/AVIF box" else "Missing HEIC/AVIF meta box")
                } else if (ext == "gif") {
                    val hasTrailer = tailBytes.isNotEmpty() && (tailBytes.last().toInt() and 0xFF) == 0x3B
                    imageEofValid = hasTrailer
                    imageEofNote = if (hasTrailer) "GIF trailer (0x3B) intact" else "Missing GIF trailer (0x3B) — truncated"
                }

                try {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(file.absolutePath, bounds)
                    val fullW = bounds.outWidth
                    val fullH = bounds.outHeight
                    if (fullW > 0 && fullH > 0) resolution = "${fullW}×${fullH}"
                    val decodeOpts = BitmapFactory.Options().apply {
                        // Avoid OOM on 50MP/108MP phone camera photos while still decoding every pixel block
                        inSampleSize = if (fullW.toLong() * fullH.toLong() > 16_000_000L) 4 else 1
                    }
                    val bmp = BitmapFactory.decodeFile(file.absolutePath, decodeOpts)
                    if (bmp != null && bmp.width > 0 && bmp.height > 0) {
                        bitmapDecoded = true
                        if (resolution.isBlank()) resolution = "${bmp.width}×${bmp.height}"
                        bitmapConfig = bmp.config?.name ?: "ARGB_8888"
                        if (forensicScan && (ext == "jpg" || ext == "jpeg") && bmp.height >= 40 && bmp.width >= 40) {
                            try {
                                val yStart = (bmp.height * 0.88).toInt()
                                val firstPx = bmp.getPixel(bmp.width / 2, yStart)
                                val r0 = (firstPx shr 16) and 0xFF
                                val g0 = (firstPx shr 8) and 0xFF
                                val b0 = firstPx and 0xFF
                                val isGreyish = Math.abs(r0 - g0) <= 6 && Math.abs(g0 - b0) <= 6 && r0 in 95..165
                                if (isGreyish) {
                                    var sameCount = 0
                                    val samples = 16
                                    for (si in 0 until samples) {
                                        val sx = ((bmp.width - 1) * si) / (samples - 1)
                                        val sy = yStart + (((bmp.height - 1 - yStart) * (si % 4)) / 4)
                                        val px = bmp.getPixel(sx.coerceIn(0, bmp.width - 1), sy.coerceIn(0, bmp.height - 1))
                                        val dr = Math.abs(((px shr 16) and 0xFF) - r0)
                                        val dg = Math.abs(((px shr 8) and 0xFF) - g0)
                                        val db = Math.abs((px and 0xFF) - b0)
                                        if (dr <= 4 && dg <= 4 && db <= 4) sameCount++
                                    }
                                    if (sameCount >= 14) photoTruncatedTail = true
                                }
                            } catch (_: Throwable) {}
                        }
                        bmp.recycle()
                    } else {
                        bitmapDecoded = false
                    }
                } catch (_: OutOfMemoryError) {
                    try {
                        val fallbackOpts = BitmapFactory.Options().apply { inSampleSize = 8 }
                        val bmp2 = BitmapFactory.decodeFile(file.absolutePath, fallbackOpts)
                        bitmapDecoded = (bmp2 != null && bmp2.width > 0 && bmp2.height > 0)
                        bmp2?.recycle()
                    } catch (_: Throwable) { bitmapDecoded = false }
                } catch (_: Throwable) {
                    bitmapDecoded = false
                }

                try {
                    val ex = ExifInterface(file.absolutePath)
                    val checkTags = listOf(
                        ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL, ExifInterface.TAG_DATETIME_ORIGINAL,
                        ExifInterface.TAG_ORIENTATION, ExifInterface.TAG_F_NUMBER, ExifInterface.TAG_EXPOSURE_TIME,
                        ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, ExifInterface.TAG_FOCAL_LENGTH,
                        ExifInterface.TAG_SOFTWARE, ExifInterface.TAG_GPS_LATITUDE
                    )
                    exifTagCount = checkTags.count { !ex.getAttribute(it).isNullOrBlank() }
                    exifValid = true
                    if (forensicScan) {
                        val cs = ex.getAttribute(ExifInterface.TAG_COLOR_SPACE) ?: ""
                        if (cs == "65535") photoWideGamut = true
                        val gpsLat = ex.getAttribute(ExifInterface.TAG_GPS_LATITUDE)
                        val gpsLon = ex.getAttribute(ExifInterface.TAG_GPS_LONGITUDE)
                        if (!gpsLat.isNullOrBlank() || !gpsLon.isNullOrBlank()) photoHasGps = true
                    }
                } catch (_: Throwable) {
                    exifValid = false
                }

                if (deepScan) {
                    val sImg = FFmpegKit.execute("-v error -err_detect +crccheck+bitstream+buffer+explode -i \"$safePath\" -f null -")
                    val st = analyzeFfmpegLogs(sImg.allLogsAsString ?: "", ReturnCode.isSuccess(sImg.returnCode))
                    photoDecodeErrors = st[0] as Int
                    corruptFrameErrors = st[1] as Int
                    eofErrors = st[3] as Int
                    @Suppress("UNCHECKED_CAST")
                    val lines = st[4] as List<String>
                    if (lines.isNotEmpty()) logBlocks.add("[PHOTO BITSTREAM]\n" + lines.take(25).joinToString("\n"))
                }
            } else if (mediaKind == "video") {
                // VIDEO MODE: Independently scan Video stream (v:0) AND Audio stream (a:0) to pinpoint exact corruption!
                if (!headerOk) {
                    val sHdr = FFmpegKit.execute("-v error -i \"$safePath\" -f null -")
                    val stH = analyzeFfmpegLogs(sHdr.allLogsAsString ?: "", ReturnCode.isSuccess(sHdr.returnCode))
                    videoDecodeErrors = maxOf(1, stH[0] as Int)
                    eofErrors += stH[3] as Int
                    @Suppress("UNCHECKED_CAST")
                    val linesH = stH[4] as List<String>
                    if (linesH.isNotEmpty()) logBlocks.add("[CONTAINER / HEADER ERROR]\n" + linesH.take(20).joinToString("\n"))
                } else if (fastKeyframe) {
                    // FAST KEYFRAME SCAN (~20x faster for 1h+ movies): storage-speed packet scan + keyframe-only blackout/freeze scan
                    val expDurMs = (durationSec * 1000.0).toLong().coerceAtLeast(1000L)
                    emitUiProgress("onIntegrityProgress", 35, "Fast packet scan (checking download completeness)...", file.name)
                    val sPkt = FFmpegKit.execute("-nostdin -v error -i \"$safePath\" -c copy -f null -")
                    val stP = analyzeFfmpegLogs(sPkt.allLogsAsString ?: "", ReturnCode.isSuccess(sPkt.returnCode))
                    demuxErrors = stP[0] as Int
                    timestampErrors += stP[2] as Int
                    eofErrors += stP[3] as Int
                    @Suppress("UNCHECKED_CAST")
                    val linesP = stP[4] as List<String>
                    if (linesP.isNotEmpty()) logBlocks.add("[PACKET / DOWNLOAD CHECK]\n" + linesP.take(20).joinToString("\n"))

                    if (vCount > 0) {
                        emitUiProgress("onIntegrityProgress", 52, "Fast Keyframe Scan: checking blackouts & freezes...", file.name)
                        val sKf = executeFfmpegWithProgress("-nostdin -v info -skip_frame nokey -i \"$safePath\" -map 0:v:0 -an -sn -dn -vf \"blackdetect=d=1.5:pix_th=0.10,freezedetect=n=0.001:d=3.0\" -f null -", expDurMs, onSessionStarted = { activeIntegrityFfmpegSessionId = it }) { pct, fps, _ ->
                            val scaled = 52 + ((pct * 38) / 100)
                            val fpsTxt = if (fps > 0f) " · ${fps.toInt()} kf/s" else ""
                            emitUiProgress("onIntegrityProgress", scaled, "Fast Keyframe Scan · $pct%$fpsTxt", file.name)
                        }
                        val kfLogs = sKf.allLogsAsString ?: ""
                        var curFStart: Double? = null
                        Regex("freeze_start:\\s*([0-9.]+)|freeze_end:\\s*([0-9.]+).*?freeze_duration:\\s*([0-9.]+)").findAll(kfLogs).forEach { fm ->
                            val st = fm.groupValues[1].toDoubleOrNull()
                            val en = fm.groupValues[2].toDoubleOrNull()
                            val dur = fm.groupValues[3].toDoubleOrNull()
                            if (st != null) curFStart = st
                            else if (en != null && dur != null) {
                                val sV = curFStart ?: (en - dur).coerceAtLeast(0.0)
                                if (isMidFileSegment(sV, en, durationSec)) midFrozenCount++
                                frozenRangesList.add("${fmtTs(sV)} → ${fmtTs(en)} (${String.format(Locale.US, "%.1f", dur)}s)")
                                curFStart = null
                            }
                        }
                        if (curFStart != null) {
                            if (durationSec - curFStart!! > 5.0) midFrozenCount++
                            frozenRangesList.add("${fmtTs(curFStart!!)} → End")
                        }
                        if (frozenRangesList.isNotEmpty()) logBlocks.add("[FROZEN / STUCK SECTIONS]\n" + frozenRangesList.joinToString("\n"))

                        Regex("black_start:([0-9.]+)\\s+black_end:([0-9.]+)\\s+black_duration:([0-9.]+)").findAll(kfLogs).forEach { bm ->
                            val st = bm.groupValues[1].toDoubleOrNull() ?: 0.0
                            val en = bm.groupValues[2].toDoubleOrNull() ?: 0.0
                            val dur = bm.groupValues[3].toDoubleOrNull() ?: 0.0
                            if (isMidFileSegment(st, en, durationSec)) midBlackCount++
                            blackRangesList.add("${fmtTs(st)} → ${fmtTs(en)} (${String.format(Locale.US, "%.1f", dur)}s)")
                        }
                        if (blackRangesList.isNotEmpty()) logBlocks.add("[BLACK SCREEN GAPS]\n" + blackRangesList.joinToString("\n"))
                    }
                } else if (!deepScan) {
                    // QUICK HEADER + DOWNLOAD / TAIL CHECK (~2-4s even for 1-hour movies)
                    emitUiProgress("onIntegrityProgress", 48, "Fast packet scan (checking incomplete download)...", file.name)
                    val sQuickPkt = FFmpegKit.execute("-nostdin -v error -i \"$safePath\" -c copy -f null -")
                    val stQ = analyzeFfmpegLogs(sQuickPkt.allLogsAsString ?: "", ReturnCode.isSuccess(sQuickPkt.returnCode))
                    demuxErrors = stQ[0] as Int
                    timestampErrors += stQ[2] as Int
                    eofErrors += stQ[3] as Int
                    @Suppress("UNCHECKED_CAST")
                    val linesQ = stQ[4] as List<String>
                    if (linesQ.isNotEmpty()) logBlocks.add("[QUICK PACKET / DOWNLOAD CHECK]\n" + linesQ.take(15).joinToString("\n"))

                    if (vCount > 0 && durationSec > 3.0) {
                        emitUiProgress("onIntegrityProgress", 76, "Checking final 8s tail decode...", file.name)
                        val sTail = FFmpegKit.execute("-nostdin -v error -sseof -8 -i \"$safePath\" -map 0:v:0 -an -sn -dn -f null -")
                        val stT = analyzeFfmpegLogs(sTail.allLogsAsString ?: "", ReturnCode.isSuccess(sTail.returnCode))
                        val tailErrs = stT[0] as Int
                        if (tailErrs > 0) {
                            videoDecodeErrors += tailErrs
                            eofErrors += maxOf(1, stT[3] as Int)
                            @Suppress("UNCHECKED_CAST")
                            val linesT = stT[4] as List<String>
                            if (linesT.isNotEmpty()) logBlocks.add("[TAIL ENDING CHECK (LAST 8s)]\n" + linesT.take(12).joinToString("\n"))
                        }
                    }
                } else if (deepScan) {
                    if (vCount > 0) {
                        val expDurMs = (durationSec * 1000.0).toLong().coerceAtLeast(1000L)
                        val vCodecLow = (vObj?.optString("codec_name", "") ?: "").lowercase(Locale.US)
                        // Always use Software (CPU) decode for Deep/Forensic scans so strict -err_detect CRC/NAL/buffer checks are actually enforced!
                        emitUiProgress("onIntegrityProgress", 36, "Deep scanning Video stream on CPU (v:0)...", file.name)
                        val sVid = executeFfmpegWithProgress("-nostdin -v error -err_detect +crccheck+bitstream+buffer+explode -i \"$safePath\" -map 0:v:0 -an -sn -dn -f null -", expDurMs, onSessionStarted = { activeIntegrityFfmpegSessionId = it }) { pct, fps, _ ->
                            val scaled = 36 + ((pct * 34) / 100)
                            val fpsTxt = if (fps > 0f) " · ${fps.toInt()} fps" else ""
                            emitUiProgress("onIntegrityProgress", scaled, "Deep scan (CPU · v:0) · $pct%$fpsTxt", file.name)
                        }
                        val stV = analyzeFfmpegLogs(sVid.allLogsAsString ?: "", ReturnCode.isSuccess(sVid.returnCode))
                        videoDecodeErrors = stV[0] as Int
                        corruptFrameErrors += stV[1] as Int
                        timestampErrors += stV[2] as Int
                        eofErrors += stV[3] as Int
                        @Suppress("UNCHECKED_CAST")
                        val linesV = stV[4] as List<String>
                        if (linesV.isNotEmpty()) logBlocks.add("[VIDEO STREAM v:0]\n" + linesV.take(20).joinToString("\n"))
                        if (forensicScan) {
                            // Stream metadata traits (VFR, 10-bit HDR, Odd Res, Interlaced, Heavy Compression)
                            val vw = vObj?.optInt("width", 0) ?: 0
                            val vh = vObj?.optInt("height", 0) ?: 0
                            if (vw > 0 && vh > 0 && (vw % 2 != 0 || vh % 2 != 0)) isOddResVideo = true
                            val pixFmt = (vObj?.optString("pix_fmt", "") ?: "").lowercase(Locale.US)
                            val cTr = (vObj?.optString("color_transfer", "") ?: "").lowercase(Locale.US)
                            if (pixFmt.contains("10le") || pixFmt.contains("10be") || pixFmt.contains("p010") || pixFmt.contains("12le") || cTr == "smpte2084" || cTr == "arib-std-b67") isHdrVideo = true
                            val fOrd = (vObj?.optString("field_order", "") ?: "").lowercase(Locale.US)
                            if (fOrd in setOf("tt", "bb", "tb", "bt")) isInterlacedVideo = true
                            fun parseRate(r: String): Double {
                                if (!r.contains("/")) return r.toDoubleOrNull() ?: 0.0
                                val p = r.split("/")
                                val n = p.getOrNull(0)?.toDoubleOrNull() ?: 0.0
                                val d = p.getOrNull(1)?.toDoubleOrNull() ?: 1.0
                                return if (d > 0.0) n / d else 0.0
                            }
                            val avgFps = parseRate(vObj?.optString("avg_frame_rate", "") ?: "")
                            val rFps = parseRate(vObj?.optString("r_frame_rate", "") ?: "")
                            if (avgFps > 1.0 && rFps > 1.0 && Math.abs(avgFps - rFps) / maxOf(avgFps, rFps) > 0.015) isVfrVideo = true
                            val vStreamBitrate = vObj?.optString("bit_rate", "0")?.toLongOrNull() ?: 0L
                            val effVidBitrate = if (vStreamBitrate > 0L) vStreamBitrate else overallBitrate
                            if (vw > 0 && vh > 0 && avgFps > 1.0 && effVidBitrate > 0L) {
                                val bpp = effVidBitrate.toDouble() / (vw.toDouble() * vh.toDouble() * avgFps)
                                val bppMin = when (vCodecLow) {
                                    "av1" -> 0.014
                                    "hevc", "h265", "vp9" -> 0.018
                                    else -> 0.032
                                }
                                if (bpp < bppMin) {
                                    heavyCompMsg = "Low video bitrate (${effVidBitrate / 1000} kbps for ${vw}×${vh} ${vCodecLow.uppercase(Locale.US)})"
                                }
                            }

                            // Forensic Video Pass: Frozen / stuck frames + Black screen dropouts
                            emitUiProgress("onIntegrityProgress", 70, "Forensic scan: frozen frames & blackouts...", file.name)
                            val sFrz = FFmpegKit.execute("-nostdin -v info -i \"$safePath\" -map 0:v:0 -an -sn -dn -vf \"fps=10,freezedetect=n=0.001:d=3.0,blackdetect=d=1.5:pix_th=0.10\" -f null -")
                            val frzLogs = sFrz.allLogsAsString ?: ""
                            var curFStart: Double? = null
                            Regex("freeze_start:\\s*([0-9.]+)|freeze_end:\\s*([0-9.]+).*?freeze_duration:\\s*([0-9.]+)").findAll(frzLogs).forEach { fm ->
                                val st = fm.groupValues[1].toDoubleOrNull()
                                val en = fm.groupValues[2].toDoubleOrNull()
                                val dur = fm.groupValues[3].toDoubleOrNull()
                                if (st != null) curFStart = st
                                else if (en != null && dur != null) {
                                    val sV = curFStart ?: (en - dur).coerceAtLeast(0.0)
                                    if (isMidFileSegment(sV, en, durationSec)) midFrozenCount++
                                    frozenRangesList.add("${fmtTs(sV)} → ${fmtTs(en)} (${String.format(Locale.US, "%.1f", dur)}s)")
                                    curFStart = null
                                }
                            }
                            if (curFStart != null) {
                                if (durationSec - curFStart!! > 5.0) midFrozenCount++
                                frozenRangesList.add("${fmtTs(curFStart!!)} → End")
                            }
                            if (frozenRangesList.isNotEmpty()) logBlocks.add("[FROZEN / STUCK FRAMES]\n" + frozenRangesList.joinToString("\n"))

                            Regex("black_start:([0-9.]+)\\s+black_end:([0-9.]+)\\s+black_duration:([0-9.]+)").findAll(frzLogs).forEach { bm ->
                                val st = bm.groupValues[1].toDoubleOrNull() ?: 0.0
                                val en = bm.groupValues[2].toDoubleOrNull() ?: 0.0
                                val dur = bm.groupValues[3].toDoubleOrNull() ?: 0.0
                                if (isMidFileSegment(st, en, durationSec)) midBlackCount++
                                blackRangesList.add("${fmtTs(st)} → ${fmtTs(en)} (${String.format(Locale.US, "%.1f", dur)}s)")
                            }
                            if (blackRangesList.isNotEmpty()) logBlocks.add("[BLACK SCREEN DROPOUTS]\n" + blackRangesList.joinToString("\n"))
                        }
                    }
                    if (aCount > 0) {
                        val expDurMsA = (durationSec * 1000.0).toLong().coerceAtLeast(1000L)
                        emitUiProgress("onIntegrityProgress", if (mediaKind == "video") 72 else 40, "Deep scanning Audio stream (a:0)...", file.name)
                        val sAud = executeFfmpegWithProgress("-v error -err_detect +crccheck+bitstream+buffer+explode -i \"$safePath\" -map 0:a:0 -vn -sn -dn -f null -", expDurMsA, onSessionStarted = { activeIntegrityFfmpegSessionId = it }) { pct, _, _ ->
                            val base = if (mediaKind == "video") 72 else 40
                            val span = if (mediaKind == "video") 18 else 48
                            val scaled = base + ((pct * span) / 100)
                            emitUiProgress("onIntegrityProgress", scaled, "Deep scanning Audio stream (a:0) · $pct%", file.name)
                        }
                        val stA = analyzeFfmpegLogs(sAud.allLogsAsString ?: "", ReturnCode.isSuccess(sAud.returnCode))
                        audioDecodeErrors = stA[0] as Int
                        corruptFrameErrors += stA[1] as Int
                        timestampErrors += stA[2] as Int
                        eofErrors += stA[3] as Int
                        @Suppress("UNCHECKED_CAST")
                        val linesA = stA[4] as List<String>
                        if (linesA.isNotEmpty()) logBlocks.add("[AUDIO STREAM a:0]\n" + linesA.take(20).joinToString("\n"))
                        if (forensicScan) {
                            emitUiProgress("onIntegrityProgress", 83, "Forensic scan: silence, clipping & stereo L/R...", file.name)
                            val sAF = FFmpegKit.execute("-nostdin -v info -i \"$safePath\" -map 0:a:0 -vn -sn -dn -af \"silencedetect=n=-50dB:d=2,volumedetect,astats=metadata=0:reset=0\" -f null -")
                            analyzeForensicAudioLogs(sAF.allLogsAsString ?: "", logBlocks)
                        }
                    }
                }
            } else {
                // AUDIO-ONLY MODE: Scan Audio stream (a:0) + verify embedded cover art if present!
                if (!headerOk) {
                    val sHdr = FFmpegKit.execute("-v error -i \"$safePath\" -f null -")
                    val stH = analyzeFfmpegLogs(sHdr.allLogsAsString ?: "", ReturnCode.isSuccess(sHdr.returnCode))
                    audioDecodeErrors = maxOf(1, stH[0] as Int)
                    eofErrors += stH[3] as Int
                    @Suppress("UNCHECKED_CAST")
                    val linesH = stH[4] as List<String>
                    if (linesH.isNotEmpty()) logBlocks.add("[AUDIO CONTAINER / HEADER ERROR]\n" + linesH.take(20).joinToString("\n"))
                } else if (!deepScan) {
                    // Quick Audio Packet Scan (catches truncated downloads & broken containers in <1s)
                    emitUiProgress("onIntegrityProgress", 55, "Fast audio packet scan...", file.name)
                    val sAudPkt = FFmpegKit.execute("-nostdin -v error -i \"$safePath\" -vn -c copy -f null -")
                    val stAP = analyzeFfmpegLogs(sAudPkt.allLogsAsString ?: "", ReturnCode.isSuccess(sAudPkt.returnCode))
                    demuxErrors = stAP[0] as Int
                    timestampErrors += stAP[2] as Int
                    eofErrors += stAP[3] as Int
                    @Suppress("UNCHECKED_CAST")
                    val linesAP = stAP[4] as List<String>
                    if (linesAP.isNotEmpty()) logBlocks.add("[AUDIO PACKET / DOWNLOAD CHECK]\n" + linesAP.take(20).joinToString("\n"))
                    if (coverArtCount > 0) {
                        val sArt = FFmpegKit.execute("-v error -i \"$safePath\" -map 0:v:0 -frames:v 1 -f null -")
                        val artLogs = (sArt.allLogsAsString ?: "").trim()
                        coverArtValid = ReturnCode.isSuccess(sArt.returnCode) && artLogs.isEmpty()
                        if (!coverArtValid && artLogs.isNotEmpty()) logBlocks.add("[EMBEDDED COVER ART]\n" + artLogs.take(400))
                    }
                } else {
                    if (aCount > 0) {
                        val expDurMsA = (durationSec * 1000.0).toLong().coerceAtLeast(1000L)
                        emitUiProgress("onIntegrityProgress", 40, "Deep scanning Audio stream (a:0)...", file.name)
                        val sAud = executeFfmpegWithProgress("-v error -err_detect +crccheck+bitstream+buffer+explode -i \"$safePath\" -map 0:a:0 -vn -sn -dn -f null -", expDurMsA, onSessionStarted = { activeIntegrityFfmpegSessionId = it }) { pct, _, _ ->
                            val scaled = 40 + ((pct * 48) / 100)
                            emitUiProgress("onIntegrityProgress", scaled, "Deep scanning Audio stream (a:0) · $pct%", file.name)
                        }
                        val stA = analyzeFfmpegLogs(sAud.allLogsAsString ?: "", ReturnCode.isSuccess(sAud.returnCode))
                        audioDecodeErrors = stA[0] as Int
                        corruptFrameErrors += stA[1] as Int
                        timestampErrors += stA[2] as Int
                        eofErrors += stA[3] as Int
                        @Suppress("UNCHECKED_CAST")
                        val linesA = stA[4] as List<String>
                        if (linesA.isNotEmpty()) logBlocks.add("[AUDIO STREAM a:0]\n" + linesA.take(30).joinToString("\n"))
                        if (forensicScan) {
                            val aCodecL = (aObj?.optString("codec_name", "") ?: "").lowercase(Locale.US)
                            if (overallBitrate in 1L..64000L && aCodecL !in setOf("opus", "amr_nb", "amr_wb")) {
                                lowBitrateAudioMsg = "Low bitrate (${overallBitrate / 1000} kbps — heavy audio compression)"
                            } else if (overallBitrate in 1L..32000L) {
                                lowBitrateAudioMsg = "Very low bitrate (${overallBitrate / 1000} kbps)"
                            }
                            emitUiProgress("onIntegrityProgress", 88, "Forensic scan: silence, clipping & stereo L/R...", file.name)
                            val sAF = FFmpegKit.execute("-nostdin -v info -i \"$safePath\" -map 0:a:0 -vn -sn -dn -af \"silencedetect=n=-50dB:d=2,volumedetect,astats=metadata=0:reset=0\" -f null -")
                            analyzeForensicAudioLogs(sAF.allLogsAsString ?: "", logBlocks)
                        }
                    }
                    if (coverArtCount > 0) {
                        val sArt = FFmpegKit.execute("-v error -i \"$safePath\" -map 0:v:0 -frames:v 1 -f null -")
                        val artLogs = (sArt.allLogsAsString ?: "").trim()
                        coverArtValid = ReturnCode.isSuccess(sArt.returnCode) && artLogs.isEmpty()
                        if (!coverArtValid && artLogs.isNotEmpty()) logBlocks.add("[EMBEDDED COVER ART]\n" + artLogs.take(400))
                    }
                }
            }

            val decodeErrors = videoDecodeErrors + audioDecodeErrors + photoDecodeErrors + demuxErrors
            val errorSnippet = logBlocks.joinToString("\n\n").take(2600)

            emitUiProgress("onIntegrityProgress", 93, "Computing SHA-256 checksum...", file.name)
            // 5. Streaming SHA-256 Checksum
            val sha256 = try {
                val md = MessageDigest.getInstance("SHA-256")
                val buf = ByteArray(65536)
                file.inputStream().use { ins ->
                    var r = ins.read(buf)
                    while (r > 0) {
                        md.update(buf, 0, r)
                        r = ins.read(buf)
                    }
                }
                md.digest().joinToString("") { String.format("%02x", it) }
            } catch (_: Throwable) { "" }

            // 6. Media-Type-Aware Health Score & Verdict (only real corruption/warnings deduct points; normal traits stay Info)
            var score = 100
            val issues = mutableListOf<String>()
            if (!headerOk && mediaKind != "photo") { score -= 55; issues.add("unreadable container header") }
            if (sigMismatch) { score -= 20; issues.add("extension does not match binary signature ($detectedSig)") }
            if (isMp4VideoOrAudio && detectedSig.startsWith("ISO-BMFF") && !moovFound) { score -= 45; issues.add("missing MP4 moov atom") }
            if (truncatedAtom) { score -= 40; issues.add("truncated ISO-BMFF atom box") }
            if (nullTailDetected) { score -= 25; issues.add("null-byte (0x00) file tail") }

            if (mediaKind == "photo") {
                if (!bitmapDecoded) { score -= 60; issues.add("pixel decode failed") }
                if (!imageEofValid) { score -= 35; issues.add(imageEofNote) }
                if (!exifValid) { score -= 10; issues.add("unreadable EXIF header") }
                if (photoDecodeErrors > 0) { score -= minOf(40, 15 + photoDecodeErrors * 4); issues.add("$photoDecodeErrors image bitstream error(s)") }
            } else if (mediaKind == "video") {
                if (demuxErrors > 0) { score -= minOf(35, 12 + demuxErrors * 3); issues.add("$demuxErrors container/packet error(s)") }
                if (videoDecodeErrors > 0) { score -= minOf(45, 15 + videoDecodeErrors * 3); issues.add("$videoDecodeErrors video decode error(s)") }
                if (audioDecodeErrors > 0) { score -= minOf(35, 12 + audioDecodeErrors * 3); issues.add("$audioDecodeErrors embedded audio error(s)") }
            } else {
                if (demuxErrors > 0) { score -= minOf(35, 12 + demuxErrors * 3); issues.add("$demuxErrors audio container/packet error(s)") }
                if (audioDecodeErrors > 0) { score -= minOf(50, 15 + audioDecodeErrors * 3); issues.add("$audioDecodeErrors audio decode error(s)") }
                if (coverArtCount > 0 && !coverArtValid) { score -= 10; issues.add("corrupt embedded cover art") }
            }
            if (timestampErrors > 0) { score -= minOf(15, 5 + timestampErrors * 2); issues.add("$timestampErrors PTS/DTS warning(s)") }
            score = score.coerceIn(0, 100)

            val isCorrupt = score < 60 ||
                (!headerOk && mediaKind != "photo") ||
                (mediaKind == "photo" && (!bitmapDecoded || !imageEofValid || photoDecodeErrors > 0 || photoTruncatedTail)) ||
                (mediaKind == "video" && (videoDecodeErrors > 0 || audioDecodeErrors > 0 || demuxErrors > 0 || truncatedAtom || (isMp4VideoOrAudio && detectedSig.startsWith("ISO-BMFF") && !moovFound))) ||
                (mediaKind == "audio" && (audioDecodeErrors > 0 || demuxErrors > 0 || truncatedAtom || (isMp4VideoOrAudio && detectedSig.startsWith("ISO-BMFF") && !moovFound)))

            // Mid-file gaps only flag a review warning (intro/outro fades at edges are informational with 0 penalty)
            if (midFrozenCount > 0) {
                score = (score - minOf(16, midFrozenCount * 8)).coerceAtLeast(25)
                issues.add("$midFrozenCount mid-file frozen frame gap(s) — review timestamp")
            }
            if (midBlackCount > 0) {
                score = (score - minOf(10, midBlackCount * 5)).coerceAtLeast(25)
                issues.add("$midBlackCount mid-file black screen gap(s) — review timestamp")
            }
            if (midSilenceCount > 0) {
                score = (score - minOf(10, midSilenceCount * 5)).coerceAtLeast(25)
                issues.add("$midSilenceCount mid-file audio silence gap(s) — review timestamp")
            }
            if (isClippingAudio) { score = (score - 8).coerceAtLeast(25); issues.add("sustained digital audio clipping ($maxVolDbStr)") }
            if (deadChannelMsg.isNotEmpty()) { score = (score - 12).coerceAtLeast(25); issues.add("dead stereo channel") }
            if (isOddResVideo) { score = (score - 5).coerceAtLeast(30); issues.add("odd video dimensions") }
            if (isInterlacedVideo) { score = (score - 5).coerceAtLeast(30); issues.add("interlaced scan") }
            if (photoTruncatedTail) { score = (score - 30).coerceAtLeast(15); issues.add("grey-bottom truncated JPEG pixels") }

            val verdict = when {
                isCorrupt || photoTruncatedTail -> "CORRUPTED"
                score < 95 || issues.isNotEmpty() -> "WARNING"
                else -> "HEALTHY"
            }
            val hasReadableStreams = if (mediaKind == "photo") bitmapDecoded else (headerOk && (vCount > 0 || aCount > 0))
            val hasBitstreamDamage = (mediaKind != "photo") && (videoDecodeErrors > 0 || audioDecodeErrors > 0 || corruptFrameErrors > 0)
            val hasContainerOnlyIssue = (mediaKind != "photo") && !hasBitstreamDamage && (
                truncatedAtom || nullTailDetected || sigMismatch ||
                timestampErrors > 0 || demuxErrors > 0 || eofErrors > 0 ||
                (mediaKind == "audio" && coverArtCount > 0 && !coverArtValid)
            )
            // Strict rule: Lossless Remux (-c copy) is ONLY offered for container/index issues with 0 bitstream decode errors!
            val canRepair = sizeBytes > 0L && mediaKind != "photo" && hasReadableStreams && hasContainerOnlyIssue && verdict != "HEALTHY"
            // Bitstream/frame/audio decode damage requires Software Deep Recovery (CPU decode + CPU re-encode)
            val canSoftwareRecover = sizeBytes > 0L && mediaKind != "photo" && hasReadableStreams && hasBitstreamDamage && verdict != "HEALTHY"
            val hasTranscodeFixableIssue = if (mediaKind == "photo") {
                photoTruncatedTail || photoDecodeErrors > 0
            } else {
                !canSoftwareRecover && (isOddResVideo || isInterlacedVideo || isClippingAudio || deadChannelMsg.isNotEmpty())
            }
            val canCleanConvert = sizeBytes > 0L && hasReadableStreams && hasTranscodeFixableIssue && verdict != "HEALTHY"
            val hasOnlyMidFileReview = !hasBitstreamDamage && !hasContainerOnlyIssue && (midFrozenCount > 0 || midBlackCount > 0 || midSilenceCount > 0)
            val repairNote = when {
                verdict == "HEALTHY" -> ""
                sizeBytes <= 0L -> "Not repairable: file is empty (0 bytes) and contains no media data."
                !hasReadableStreams && isMp4VideoOrAudio && !moovFound -> "Not auto-repairable: MP4/MOV moov index atom is missing with 0 readable streams (requires specialized untrunc recovery using a working reference video)."
                !hasReadableStreams -> "Not auto-repairable: no readable container header or decodable media streams found."
                canSoftwareRecover -> "Bitstream/frame corruption detected — Lossless Remux (-c copy) cannot fix damaged frames. Use Software Deep Recovery (CPU) to decode safely around bad packets and rebuild clean frames."
                canRepair -> "Container/index issue detected with intact streams — Lossless Remux Repair rebuilds the container in seconds with zero quality loss."
                hasOnlyMidFileReview && !canCleanConvert -> "0 bitstream errors — mid-file gap(s) detected. Review the flagged timestamp(s) to confirm whether they are intentional or a baked-in recording glitch (remuxing cannot restore missing footage/audio)."
                !canRepair && !canSoftwareRecover && !canCleanConvert && !photoHasGps -> "No container repair needed — flagged items are informational."
                else -> ""
            }
            val summary = when (verdict) {
                "HEALTHY" -> when (mediaKind) {
                    "photo" -> if (forensicScan) "Image signature, EOF, full pixel decode, grey-tail check, color profile, GPS privacy, and bitstream all passed with 0 issues." else if (deepScan) "Image signature, EOF marker, full pixel decode, EXIF block, and bitstream passed with 0 errors." else "Image signature, EOF marker, EXIF block, and full pixel decode passed cleanly."
                    "audio" -> if (forensicScan) "Audio container, packets, silence gaps, peak clipping, stereo L/R balance, and bitrate all passed with 0 issues." else if (deepScan) "Audio signature, container header, and every audio packet decoded cleanly with 0 errors." else "Audio signature, container header, and tags are intact (run Deep or Forensic Scan for full checks)."
                    else -> if (forensicScan) "Container, streams, frozen/black frames, audio silence/clipping/L-R channels, and editor compatibility all passed with 0 issues." else if (fastKeyframe) "Fast packet check, download completeness, and full-movie keyframe blackout/freeze scan passed with 0 issues." else if (deepScan) "Container atoms, Video stream (v:0), and Audio stream (a:0) all decoded cleanly with 0 errors." else "Header, atoms, storage-speed packet scan, and final-8s tail decode all passed cleanly — download is complete."
                }
                else -> "Detected: " + issues.joinToString("; ") + "."
            }

            val fpsStr = vObj?.optString("avg_frame_rate", "") ?: ""
            val fpsVal = if (fpsStr.contains("/")) {
                val parts = fpsStr.split("/")
                val num = parts.getOrNull(0)?.toDoubleOrNull() ?: 0.0
                val den = parts.getOrNull(1)?.toDoubleOrNull() ?: 1.0
                if (den > 0.0) num / den else 0.0
            } else fpsStr.toDoubleOrNull() ?: 0.0

            JSONObject().apply {
                put("ok", verdict == "HEALTHY")
                put("verdict", verdict)
                put("healthScore", score)
                put("summary", summary)
                put("deepScan", deepScan)
                put("elapsedMs", System.currentTimeMillis() - t0)
                put("mediaKind", mediaKind)
                put("path", path)
                put("filename", file.name)
                put("extension", ext)
                put("fileSizeBytes", sizeBytes)
                put("detectedSignature", detectedSig)
                put("signatureValid", sigValid)
                put("signatureMismatch", sigMismatch)
                put("isMp4Family", isMp4VideoOrAudio)
                put("moovFound", moovFound)
                put("moovBeforeMdat", moovBeforeMdat)
                put("truncatedAtom", truncatedAtom)
                put("nullTailDetected", nullTailDetected)
                put("headerValid", headerOk)
                put("formatName", fmtObj.optString("format_name", ext))
                put("probeScore", probeScore)
                put("streamCount", streamsArr.length())
                put("videoStreamCount", vCount)
                put("audioStreamCount", aCount)
                put("subtitleStreamCount", subCount)
                put("chapterCount", chaptersArr.length())
                put("coverArtCount", coverArtCount)
                put("coverArtValid", coverArtValid)
                put("audioTagCount", audioTagCount)
                put("videoCodec", vObj?.optString("codec_name", "") ?: "")
                put("audioCodec", aObj?.optString("codec_name", "") ?: "")
                put("sampleRate", aObj?.optString("sample_rate", "") ?: "")
                put("audioChannels", aObj?.optInt("channels", 0) ?: 0)
                put("audioSampleFmt", aObj?.optString("sample_fmt", "") ?: "")
                put("resolution", resolution)
                put("fps", fpsVal)
                put("nbFrames", vObj?.optString("nb_frames", "") ?: "")
                put("durationSec", durationSec)
                put("overallBitrate", overallBitrate)
                put("videoBitrate", vObj?.optString("bit_rate", "0")?.toLongOrNull() ?: 0L)
                put("audioBitrate", aObj?.optString("bit_rate", "0")?.toLongOrNull() ?: 0L)
                put("avDriftMs", avDriftMs)
                put("sizeConsistencyPct", sizeConsistencyPct)
                put("sizeMismatchWarning", sizeMismatchWarning)
                put("bitmapDecoded", bitmapDecoded)
                put("bitmapConfig", bitmapConfig)
                put("imageEofValid", imageEofValid)
                put("imageEofNote", imageEofNote)
                put("exifValid", exifValid)
                put("exifTagCount", exifTagCount)
                put("demuxErrors", demuxErrors)
                put("videoDecodeErrors", videoDecodeErrors)
                put("audioDecodeErrors", audioDecodeErrors)
                put("photoDecodeErrors", photoDecodeErrors)
                put("decodeErrorCount", decodeErrors)
                put("corruptFrameErrors", corruptFrameErrors)
                put("timestampErrors", timestampErrors)
                put("forensicScan", forensicScan)
                put("fastKeyframe", fastKeyframe)
                put("scanMode", if (forensicScan) "forensic" else if (fastKeyframe) "fast_keyframe" else if (deepScan) "deep" else "quick")
                put("canRepair", canRepair)
                put("canSoftwareRecover", canSoftwareRecover)
                put("canCleanConvert", canCleanConvert)
                put("repairNote", repairNote)
                put("avDriftLabel", avDriftLabel)
                put("frozenCount", frozenRangesList.size)
                put("midFrozenCount", midFrozenCount)
                put("frozenRanges", frozenRangesList.take(8).joinToString(" · "))
                put("blackCount", blackRangesList.size)
                put("midBlackCount", midBlackCount)
                put("blackRanges", blackRangesList.take(8).joinToString(" · "))
                put("silenceCount", silenceRangesList.size)
                put("midSilenceCount", midSilenceCount)
                put("silenceRanges", silenceRangesList.take(8).joinToString(" · "))
                put("isClippingAudio", isClippingAudio)
                put("isLoudMaster", isLoudMaster)
                put("clipSampleCount", clipSampleCount)
                put("maxVolDbStr", maxVolDbStr)
                put("meanVolDbStr", meanVolDbStr)
                put("deadChannelMsg", deadChannelMsg)
                put("isVfrVideo", isVfrVideo)
                put("isHdrVideo", isHdrVideo)
                put("isOddResVideo", isOddResVideo)
                put("isInterlacedVideo", isInterlacedVideo)
                put("heavyCompMsg", heavyCompMsg)
                put("lowBitrateAudioMsg", lowBitrateAudioMsg)
                put("photoTruncatedTail", photoTruncatedTail)
                put("photoWideGamut", photoWideGamut)
                put("photoHasGps", photoHasGps)
                put("eofErrors", eofErrors)
                put("errorSnippet", errorSnippet)
                put("sha256", sha256)
            }.toString()
        } catch (t: Throwable) {
            JSONObject().apply {
                put("ok", false)
                put("verdict", "CORRUPTED")
                put("healthScore", 0)
                put("path", uriOrPath)
                put("decodeErrorCount", 1)
                put("errorSnippet", "${t.javaClass.simpleName}: ${t.message}")
                put("summary", "Scan error: ${t.message}")
                put("canRepair", false)
                put("canCleanConvert", false)
                put("repairNote", "Not repairable: file could not be opened or read.")
                put("elapsedMs", System.currentTimeMillis() - t0)
            }.toString()
        }
    }

    @JavascriptInterface
    fun runQuickBenchmark(): String {
        return try {
            val start = System.nanoTime()
            val session = FFmpegKit.execute("-f lavfi -i testsrc2=size=1280x720:rate=60 -t 0.3 -c:v libx264 -preset ultrafast -f null -")
            val elapsedSec = (System.nanoTime() - start) / 1_000_000_000.0
            val ok = ReturnCode.isSuccess(session.returnCode)
            JSONObject().apply {
                put("ok", ok)
                put("elapsedSec", elapsedSec)
                put("approxFps", if (elapsedSec > 0) (18.0 / elapsedSec) else 0.0)
                put("error", if (ok) "" else (session.failStackTrace ?: session.allLogsAsString ?: "Benchmark failed").takeLast(200))
            }.toString()
        } catch (t: Throwable) {
            JSONObject().apply {
                put("ok", false)
                put("approxFps", 0.0)
                put("error", "${t.javaClass.simpleName}: ${t.message}")
            }.toString()
        }
    }

    private fun resolveMimeType(ext: String): String {
        return when (ext.lowercase(Locale.US)) {
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "mov" -> "video/quicktime"
            "avi" -> "video/x-msvideo"
            "mp3" -> "audio/mpeg"
            "m4a", "aac" -> "audio/mp4"
            "opus", "ogg" -> "audio/ogg"
            "flac" -> "audio/flac"
            "wav" -> "audio/wav"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "heic", "heif" -> "image/heic"
            "avif" -> "image/avif"
            "gif" -> "image/gif"
            else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext.lowercase(Locale.US)) ?: "*/*"
        }
    }

    @JavascriptInterface
    fun openFile(path: String) {
        try {
            val file = File(path)
            if (!file.exists()) return
            val uri: Uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            val mime = resolveMimeType(file.extension)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(Intent.createChooser(intent, "Open with").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Throwable) {}
    }

    @JavascriptInterface
    fun shareFile(path: String) {
        try {
            val file = File(path)
            if (!file.exists()) return
            val uri: Uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            val mime = resolveMimeType(file.extension)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(Intent.createChooser(intent, "Share file").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Throwable) {}
    }

    @JavascriptInterface
    fun openFolder(folderPath: String) {
        try {
            val rawTarget = if (folderPath.isBlank()) VaultStorageManager.getRootDir(context) else File(folderPath)
            val targetDir = if (rawTarget.isFile) (rawTarget.parentFile ?: VaultStorageManager.getRootDir(context)) else rawTarget
            if (!targetDir.exists()) targetDir.mkdirs()

            val primaryRoot = Environment.getExternalStorageDirectory().absolutePath.trimEnd('/')
            val absPath = targetDir.absolutePath.trimEnd('/')
            val docId = when {
                absPath.equals(primaryRoot, ignoreCase = true) -> "primary:"
                absPath.startsWith("$primaryRoot/") -> "primary:" + absPath.removePrefix("$primaryRoot/")
                absPath.startsWith("/storage/") -> {
                    val rest = absPath.removePrefix("/storage/")
                    val slash = rest.indexOf('/')
                    if (slash > 0) rest.substring(0, slash) + ":" + rest.substring(slash + 1) else "$rest:"
                }
                else -> "primary:ConversionVault"
            }
            val docUri = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", docId)

            // 1. Directly open the exact directory in Android's built-in DocumentsUI (Files) — supports exact path deep-linking on Android 10–16
            for (pkg in listOf("com.google.android.documentsui", "com.android.documentsui")) {
                try {
                    val dirIntent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(docUri, DocumentsContract.Document.MIME_TYPE_DIR)
                        putExtra(DocumentsContract.EXTRA_INITIAL_URI, docUri)
                        setPackage(pkg)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    context.startActivity(dirIntent)
                    return
                } catch (_: Throwable) {}
            }

            // 2. Generic system directory intent (vnd.android.document/directory + EXTRA_INITIAL_URI)
            try {
                val genericDir = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(docUri, DocumentsContract.Document.MIME_TYPE_DIR)
                    putExtra(DocumentsContract.EXTRA_INITIAL_URI, docUri)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(genericDir)
                return
            } catch (_: Throwable) {}

            // 3. System Document Tree view pre-positioned at the exact target folder
            try {
                val treeIntent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                    putExtra(DocumentsContract.EXTRA_INITIAL_URI, docUri)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(treeIntent)
                return
            } catch (_: Throwable) {}

            // 4. Last resort: launch Google Files or MIUI File Manager
            for (pkg in listOf("com.google.android.apps.nbu.files", "com.mi.android.globalFileexplorer")) {
                try {
                    val launch = context.packageManager.getLaunchIntentForPackage(pkg)
                    if (launch != null) {
                        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        context.startActivity(launch)
                        return
                    }
                } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {}
    }

    @JavascriptInterface
    fun exportMetadataBackup(baseName: String, content: String, ext: String): String {
        return try {
            val cleanExt = ext.trim().trimStart('.').lowercase(Locale.US).ifBlank { "json" }
            val dir = VaultStorageManager.getModuleDir(context, "Metadata_Modifier", "Extracted_Metadata")
            val safeBase = File(baseName).nameWithoutExtension.ifBlank { "media" } + "_metadata"
            val target = VaultStorageManager.resolveNonConflictingFile(dir, safeBase, cleanExt)
            target.writeText(content)
            try {
                MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), null, null)
            } catch (_: Throwable) {}
            JSONObject().put("ok", true).put("path", target.absolutePath).put("filename", target.name).toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", t.message ?: "Export failed").toString()
        }
    }

    // (deepInspectFile keeps screen awake during active probe)
    @JavascriptInterface
    fun exportReportJson(filename: String, content: String): String {
        val dir = VaultStorageManager.getModuleDir(context, "Reports")
        val base = File(filename).nameWithoutExtension.ifBlank { "probe_report" }
        val target = VaultStorageManager.resolveNonConflictingFile(dir, base, "json")
        target.writeText(content)
        return JSONObject().put("ok", true).put("path", target.absolutePath).toString()
    }

    @JavascriptInterface
    fun exportInspectorReport(baseName: String, ext: String, content: String): String {
        return try {
            val safeExt = ext.lowercase(Locale.US).replace(Regex("[^a-z0-9]"), "").ifBlank { "txt" }
            val safeBase = baseName.replace(Regex("[^a-zA-Z0-9_-]"), "_").ifBlank { "inspect_report" }.take(48)
            val dir = VaultStorageManager.getModuleDir(context, "Reports")
            val target = VaultStorageManager.resolveNonConflictingFile(dir, safeBase, safeExt)
            target.writeText(content)
            try { MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), null, null) } catch (_: Throwable) {}
            JSONObject().put("ok", true).put("path", target.absolutePath).put("name", target.name).toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", "${t.javaClass.simpleName}: ${t.message}").toString()
        }
    }

    @JavascriptInterface
    fun exportHardwareReport(baseName: String, ext: String, content: String): String {
        return try {
            val safeExt = ext.lowercase(Locale.US).replace(Regex("[^a-z0-9]"), "").ifBlank { "txt" }
            val safeBase = baseName.replace(Regex("[^a-zA-Z0-9_-]"), "_").ifBlank { "device_report" }.take(48)
            val dir = VaultStorageManager.getModuleDir(context, "Hardware_Details")
            val target = VaultStorageManager.resolveNonConflictingFile(dir, safeBase, safeExt)
            target.writeText(content)
            try { MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), null, null) } catch (_: Throwable) {}
            JSONObject().put("ok", true).put("path", target.absolutePath).put("name", target.name).toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", "${t.javaClass.simpleName}: ${t.message}").toString()
        }
    }



    private val previewFrameExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val latestPreviewReqId = java.util.concurrent.atomic.AtomicLong(0L)
    private val previewDurationCache = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val previewColorScaleCache = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val pendingPreviewFrames = java.util.concurrent.ConcurrentHashMap<Long, String>()

    private fun resolvePreviewColorScaleOpts(absPath: String): String {
        previewColorScaleCache[absPath]?.let { return it }
        var opts = ""
        try {
            val info = com.arthenica.ffmpegkit.FFprobeKit.getMediaInformation(absPath)?.mediaInformation
            val durSec = info?.duration?.toDoubleOrNull() ?: 0.0
            if (durSec > 0.0) {
                previewDurationCache[absPath] = (durSec * 1000.0).toLong()
            }
            val streams = info?.streams
            val vStream = streams?.firstOrNull { (it.type ?: "").equals("video", ignoreCase = true) }
            val props = vStream?.allProperties
            val colorSpc = props?.optString("color_space", "")?.lowercase(Locale.US) ?: ""
            val colorRng = props?.optString("color_range", "")?.lowercase(Locale.US) ?: ""
            val mat = when {
                colorSpc.contains("2020") -> "bt2020"
                colorSpc.contains("709") -> "bt709"
                colorSpc.contains("170m") || colorSpc.contains("470") || colorSpc.contains("601") -> "bt601"
                else -> ""
            }
            val rng = when (colorRng) {
                "pc", "jpeg", "full" -> "pc"
                "tv", "mpeg", "limited" -> "tv"
                else -> ""
            }
            val parts = mutableListOf<String>()
            if (mat.isNotBlank()) parts.add("in_color_matrix=$mat")
            if (rng.isNotBlank()) parts.add("in_range=$rng")
            opts = if (parts.isNotEmpty()) ":" + parts.joinToString(":") else ""
        } catch (_: Throwable) {}
        previewColorScaleCache[absPath] = opts
        return opts
    }

    private fun decodePreviewFrameInternal(inputPath: String, timeMs: Long): String {
        return try {
            val resolved = VaultStorageManager.resolveInputPath(context, inputPath)
            val file = File(resolved)
            if (!file.exists()) {
                return JSONObject().put("ok", false).put("error", "Media file not found").toString()
            }
            var durationMs = previewDurationCache[file.absolutePath] ?: 0L
            var bmp: android.graphics.Bitmap? = null
            var usedFfmpegFallback = false
            val extLow = file.extension.lowercase(Locale.US)
            val isImageFile = extLow in setOf(
                "jpg", "jpeg", "png", "webp", "heic", "heif", "bmp", "gif",
                "dng", "avif", "tiff", "tif", "tga", "cr2", "nef", "arw",
                "raf", "rw2", "orf", "exr", "hdr", "jxl"
            )

            // 1. Image / RAW path: ImageDecoder (API 28+, native HEIC/AVIF/DNG/EXIF) -> BitmapFactory -> FFmpeg
            if (isImageFile) {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                    try {
                        val src = android.graphics.ImageDecoder.createSource(file)
                        bmp = android.graphics.ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
                            decoder.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
                            val w = info.size.width
                            val h = info.size.height
                            val maxE = maxOf(w, h)
                            if (maxE > 2160) {
                                val sc = 2160.0 / maxE.toDouble()
                                decoder.setTargetSize(
                                    (w * sc).toInt().coerceAtLeast(2),
                                    (h * sc).toInt().coerceAtLeast(2)
                                )
                            }
                        }
                    } catch (_: Throwable) {}
                }
                if (bmp == null) {
                    try {
                        val rawBmp = BitmapFactory.decodeFile(file.absolutePath)
                        if (rawBmp != null) {
                            var rotDeg = 0f
                            try {
                                val ex = androidx.exifinterface.media.ExifInterface(file.absolutePath)
                                rotDeg = when (ex.getAttributeInt(androidx.exifinterface.media.ExifInterface.TAG_ORIENTATION, androidx.exifinterface.media.ExifInterface.ORIENTATION_NORMAL)) {
                                    androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                                    androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                                    androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                                    else -> 0f
                                }
                            } catch (_: Throwable) {}
                            if (rotDeg != 0f) {
                                val m = android.graphics.Matrix().apply { postRotate(rotDeg) }
                                bmp = android.graphics.Bitmap.createBitmap(rawBmp, 0, 0, rawBmp.width, rawBmp.height, m, true)
                                if (bmp !== rawBmp) try { rawBmp.recycle() } catch (_: Throwable) {}
                            } else {
                                bmp = rawBmp
                            }
                        }
                    } catch (_: Throwable) {}
                }
            }

            // 2. Standard Video path: MediaMetadataRetriever
            if (!isImageFile && bmp == null) {
                val mmr = MediaMetadataRetriever()
                try {
                    mmr.setDataSource(file.absolutePath)
                    val d = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                    if (d > 0L) {
                        durationMs = d
                        previewDurationCache[file.absolutePath] = d
                    }
                    val safeMs = if (durationMs > 0L) timeMs.coerceIn(0L, (durationMs - 40L).coerceAtLeast(0L)) else timeMs.coerceAtLeast(0L)
                    bmp = mmr.getFrameAtTime(safeMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST)
                        ?: mmr.getFrameAtTime(safeMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                } catch (_: Throwable) {
                } finally {
                    try { mmr.release() } catch (_: Throwable) {}
                }
            }

            // 3. Universal FFmpeg Fallback for unsupported video/photo/RAW formats (MKV, AV1, ProRes, 10-bit HEVC, MOV, EXR, TIFF, etc.)
            if (bmp == null) {
                usedFfmpegFallback = true
                if (!isImageFile && durationMs <= 0L) {
                    try {
                        val info = com.arthenica.ffmpegkit.FFprobeKit.getMediaInformation(file.absolutePath)?.mediaInformation
                        val durSec = info?.duration?.toDoubleOrNull() ?: 0.0
                        if (durSec > 0.0) {
                            durationMs = (durSec * 1000.0).toLong()
                            previewDurationCache[file.absolutePath] = durationMs
                        }
                    } catch (_: Throwable) {}
                }
                val colorScaleOpts = if (isImageFile) "" else resolvePreviewColorScaleOpts(file.absolutePath)
                if (!isImageFile && durationMs <= 0L) durationMs = previewDurationCache[file.absolutePath] ?: 0L
                val tmp = File(context.cacheDir, "cv_frame_${System.nanoTime()}_${Thread.currentThread().id}.png")
                try {
                    val safeFrameIn = escapeFfmpegQuotedPath(file.absolutePath)
                    val safeTmpOut = escapeFfmpegQuotedPath(tmp.absolutePath)
                    val cmd = if (isImageFile) {
                        "-y -threads 2 -i \"$safeFrameIn\" -frames:v 1 -vf \"scale='min(2160,iw)':-2:flags=lanczos$colorScaleOpts\" \"$safeTmpOut\""
                    } else {
                        val safeMs = if (durationMs > 0L) timeMs.coerceIn(0L, (durationMs - 80L).coerceAtLeast(0L)) else timeMs.coerceAtLeast(0L)
                        val sec = String.format(Locale.US, "%.3f", safeMs / 1000.0)
                        "-y -threads 2 -noaccurate_seek -ss $sec -i \"$safeFrameIn\" -frames:v 1 -vf \"scale='min(2160,iw)':-2:flags=lanczos$colorScaleOpts\" \"$safeTmpOut\""
                    }
                    val session = FFmpegKit.execute(cmd)
                    if (ReturnCode.isSuccess(session.returnCode) && tmp.exists() && tmp.length() > 0L) {
                        bmp = BitmapFactory.decodeFile(tmp.absolutePath)
                    } else if (!isImageFile) {
                        // Retry at frame 0 if seeking past EOF on exotic container
                        val retryCmd = "-y -threads 2 -i \"$safeFrameIn\" -frames:v 1 -vf \"scale='min(2160,iw)':-2:flags=lanczos$colorScaleOpts\" \"$safeTmpOut\""
                        val rSess = FFmpegKit.execute(retryCmd)
                        if (ReturnCode.isSuccess(rSess.returnCode) && tmp.exists() && tmp.length() > 0L) {
                            bmp = BitmapFactory.decodeFile(tmp.absolutePath)
                        }
                    }
                } catch (_: Throwable) {
                } finally {
                    try { tmp.delete() } catch (_: Throwable) {}
                }
            }

            if (bmp == null) {
                return JSONObject().put("ok", false).put("durationMs", durationMs).put("error", "Could not decode preview frame").toString()
            }

            val origW = bmp.width
            val origH = bmp.height
            val maxEdge = 2160
            val longEdge = maxOf(origW, origH)
            val finalBmp = if (longEdge > maxEdge) {
                val scale = maxEdge.toFloat() / longEdge.toFloat()
                val targetW = (origW * scale).toInt().coerceAtLeast(2)
                val targetH = (origH * scale).toInt().coerceAtLeast(2)
                android.graphics.Bitmap.createScaledBitmap(bmp, targetW, targetH, true).also {
                    if (it !== bmp) try { bmp.recycle() } catch (_: Throwable) {}
                }
            } else bmp

            // Lossless preview encoding (zero 8x8 JPEG block artifacts & zero 4:2:0 chroma noise when grading!)
            val baos = java.io.ByteArrayOutputStream()
            val mimeType = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                finalBmp.compress(android.graphics.Bitmap.CompressFormat.WEBP_LOSSLESS, 0, baos)
                "image/webp"
            } else {
                finalBmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, baos)
                "image/png"
            }
            val b64 = android.util.Base64.encodeToString(baos.toByteArray(), android.util.Base64.NO_WRAP)
            try { finalBmp.recycle() } catch (_: Throwable) {}

            JSONObject()
                .put("ok", true)
                .put("isImage", isImageFile)
                .put("isUnsupportedVideo", !isImageFile && usedFfmpegFallback)
                .put("durationMs", durationMs)
                .put("width", origW)
                .put("height", origH)
                .put("dataUrl", "data:$mimeType;base64,$b64")
                .toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", "${t.javaClass.simpleName}: ${t.message}").toString()
        }
    }

    @JavascriptInterface
    fun extractVideoFrameBase64(inputPath: String, timeMs: Long): String {
        return decodePreviewFrameInternal(inputPath, timeMs)
    }

    @JavascriptInterface
    fun consumePreviewFrame(requestId: Long): String {
        return pendingPreviewFrames.remove(requestId) ?: ""
    }

    @JavascriptInterface
    fun extractVideoFrameAsync(inputPath: String, timeMs: Long, requestId: Long) {
        latestPreviewReqId.set(requestId)
        previewFrameExecutor.execute {
            if (latestPreviewReqId.get() != requestId) return@execute
            val payload = decodePreviewFrameInternal(inputPath, timeMs)
            if (latestPreviewReqId.get() != requestId) return@execute
            pendingPreviewFrames.clear()
            pendingPreviewFrames[requestId] = payload
            activity.runOnUiThread {
                if (latestPreviewReqId.get() != requestId) {
                    pendingPreviewFrames.remove(requestId)
                    return@runOnUiThread
                }
                activity.evalJsFromBridge(
                    "if(typeof window.onVaultFrameReady==='function'){window.onVaultFrameReady($requestId);}"
                )
            }
        }
    }

    private val filmstripExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val activeFilmstripSessionId = java.util.concurrent.atomic.AtomicLong(0L)

    private fun getFilmstripCacheDir(): File =
        File(context.cacheDir, "cv_filmstrip").apply { if (!exists()) mkdirs() }

    private fun clearFilmstripCacheFiles() {
        try {
            getFilmstripCacheDir().listFiles()?.forEach { f ->
                try { f.delete() } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {}
    }

    @Volatile private var activeFilmstripFfmpegSid: Long = -1L

    @JavascriptInterface
    fun cancelFilmstrip() {
        activeFilmstripSessionId.incrementAndGet()
        val fSid = activeFilmstripFfmpegSid
        if (fSid > 0L) {
            try { FFmpegKit.cancel(fSid) } catch (_: Throwable) {}
            activeFilmstripFfmpegSid = -1L
        }
        filmstripExecutor.execute { clearFilmstripCacheFiles() }
    }

    @JavascriptInterface
    fun startUnsupportedFilmstrip(inputPath: String, durationMsHint: Long, requestedCount: Int): Long {
        val sid = activeFilmstripSessionId.incrementAndGet()
        val count = requestedCount.coerceIn(3, 8)
        filmstripExecutor.execute {
            if (activeFilmstripSessionId.get() != sid) return@execute
            clearFilmstripCacheFiles()
            try {
                val resolved = VaultStorageManager.resolveInputPath(context, inputPath)
                val file = File(resolved)
                if (!file.exists()) return@execute

                var durMs = if (durationMsHint > 0L) durationMsHint else (previewDurationCache[file.absolutePath] ?: 0L)
                if (durMs <= 0L) {
                    try {
                        val info = com.arthenica.ffmpegkit.FFprobeKit.getMediaInformation(file.absolutePath)?.mediaInformation
                        val durSec = info?.duration?.toDoubleOrNull() ?: 0.0
                        if (durSec > 0.0) {
                            durMs = (durSec * 1000.0).toLong()
                            previewDurationCache[file.absolutePath] = durMs
                        }
                    } catch (_: Throwable) {}
                }
                val safeDur = if (durMs > 1000L) durMs else 10_000L
                val actualCount = if (safeDur < 4000L) minOf(count, 4) else count
                val fracs = when (actualCount) {
                    3 -> doubleArrayOf(0.08, 0.50, 0.90)
                    4 -> doubleArrayOf(0.06, 0.35, 0.65, 0.92)
                    5 -> doubleArrayOf(0.05, 0.27, 0.50, 0.73, 0.94)
                    6 -> doubleArrayOf(0.05, 0.22, 0.40, 0.58, 0.76, 0.94)
                    8 -> doubleArrayOf(0.04, 0.16, 0.29, 0.42, 0.55, 0.68, 0.81, 0.94)
                    else -> doubleArrayOf(0.05, 0.18, 0.34, 0.50, 0.66, 0.82, 0.94)
                }

                val dir = getFilmstripCacheDir()
                val colorScaleOpts = resolvePreviewColorScaleOpts(file.absolutePath)
                val safeIn = escapeFfmpegQuotedPath(file.absolutePath)
                val isApi30 = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R
                val stillExt = if (isApi30) "webp" else "png"

                for (idx in fracs.indices) {
                    if (activeFilmstripSessionId.get() != sid) return@execute
                    val tsMs = (safeDur * fracs[idx]).toLong().coerceIn(0L, (safeDur - 80L).coerceAtLeast(0L))
                    val sec = String.format(Locale.US, "%.3f", tsMs / 1000.0)
                    val tmpPng = File(dir, "tmp_${sid}_${idx}.png")
                    var bmp: android.graphics.Bitmap? = null
                    try {
                        val safeTmp = escapeFfmpegQuotedPath(tmpPng.absolutePath)
                        val runFilmstripCmd: (String) -> com.arthenica.ffmpegkit.FFmpegSession = { fCmd ->
                            val fLatch = CountDownLatch(1)
                            val fSess = FFmpegKit.executeAsync(fCmd) { _ -> fLatch.countDown() }
                            activeFilmstripFfmpegSid = fSess.sessionId
                            try { fLatch.await() } catch (_: InterruptedException) {}
                            finally { if (activeFilmstripFfmpegSid == fSess.sessionId) activeFilmstripFfmpegSid = -1L }
                            fSess
                        }
                        val cmd = "-y -threads 2 -noaccurate_seek -ss $sec -i \"$safeIn\" -frames:v 1 -vf \"scale='min(2160,iw)':-2:flags=lanczos$colorScaleOpts\" \"$safeTmp\""
                        val sess = runFilmstripCmd(cmd)
                        if (ReturnCode.isSuccess(sess.returnCode) && tmpPng.exists() && tmpPng.length() > 0L) {
                            bmp = BitmapFactory.decodeFile(tmpPng.absolutePath)
                        } else if (idx == 0 && activeFilmstripSessionId.get() == sid) {
                            val rCmd = "-y -threads 2 -i \"$safeIn\" -frames:v 1 -vf \"scale='min(2160,iw)':-2:flags=lanczos$colorScaleOpts\" \"$safeTmp\""
                            val rSess = runFilmstripCmd(rCmd)
                            if (ReturnCode.isSuccess(rSess.returnCode) && tmpPng.exists() && tmpPng.length() > 0L) {
                                bmp = BitmapFactory.decodeFile(tmpPng.absolutePath)
                            }
                        }
                    } catch (_: Throwable) {
                    } finally {
                        try { tmpPng.delete() } catch (_: Throwable) {}
                    }

                    if (activeFilmstripSessionId.get() != sid) {
                        try { bmp?.recycle() } catch (_: Throwable) {}
                        return@execute
                    }
                    if (bmp == null) continue

                    // Save lossless full-res still to cache (effort 0 = 100% lossless & ~15x faster)
                    val outFile = File(dir, "s${sid}_${idx}.$stillExt")
                    try {
                        java.io.FileOutputStream(outFile).use { fos ->
                            if (isApi30) {
                                bmp.compress(android.graphics.Bitmap.CompressFormat.WEBP_LOSSLESS, 0, fos)
                            } else {
                                bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, fos)
                            }
                        }
                    } catch (_: Throwable) {}

                    // Build tiny 160px thumbnail for the filmstrip strip (~4 KB)
                    var thumbDataUrl = ""
                    try {
                        val maxE = maxOf(bmp.width, bmp.height).coerceAtLeast(1)
                        val sc = 160f / maxE.toFloat()
                        val tw = (bmp.width * sc).toInt().coerceAtLeast(2)
                        val th = (bmp.height * sc).toInt().coerceAtLeast(2)
                        val tBmp = android.graphics.Bitmap.createScaledBitmap(bmp, tw, th, true)
                        val tBaos = java.io.ByteArrayOutputStream()
                        tBmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 76, tBaos)
                        if (tBmp !== bmp) try { tBmp.recycle() } catch (_: Throwable) {}
                        val tb64 = android.util.Base64.encodeToString(tBaos.toByteArray(), android.util.Base64.NO_WRAP)
                        thumbDataUrl = "data:image/jpeg;base64,$tb64"
                    } catch (_: Throwable) {}
                    try { bmp.recycle() } catch (_: Throwable) {}

                    if (activeFilmstripSessionId.get() != sid) return@execute
                    val thumbLit = JSONObject.quote(thumbDataUrl)
                    activity.runOnUiThread {
                        if (activeFilmstripSessionId.get() != sid) return@runOnUiThread
                        activity.evalJsFromBridge(
                            "if(typeof window.onVaultFilmstripSlot==='function'){window.onVaultFilmstripSlot($sid,$idx,$actualCount,$tsMs,$thumbLit);}"
                        )
                    }
                }

                if (activeFilmstripSessionId.get() == sid) {
                    activity.runOnUiThread {
                        if (activeFilmstripSessionId.get() != sid) return@runOnUiThread
                        activity.evalJsFromBridge(
                            "if(typeof window.onVaultFilmstripDone==='function'){window.onVaultFilmstripDone($sid,$actualCount);}"
                        )
                    }
                }
            } catch (_: Throwable) {}
        }
        return sid
    }

    @JavascriptInterface
    fun loadFilmstripFrame(sessionId: Long, index: Int): String {
        return try {
            val dir = getFilmstripCacheDir()
            val webpFile = File(dir, "s${sessionId}_${index}.webp")
            val pngFile = File(dir, "s${sessionId}_${index}.png")
            val target = when {
                webpFile.exists() && webpFile.length() > 0L -> webpFile
                pngFile.exists() && pngFile.length() > 0L -> pngFile
                else -> null
            } ?: return JSONObject().put("ok", false).put("error", "Still not ready yet").toString()
            val mime = if (target.name.endsWith(".webp")) "image/webp" else "image/png"
            val bytes = target.readBytes()
            val b64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
            JSONObject()
                .put("ok", true)
                .put("dataUrl", "data:$mime;base64,$b64")
                .toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", "${t.javaClass.simpleName}: ${t.message}").toString()
        }
    }


    @JavascriptInterface
    fun exportVaultBackupHtml(baseName: String, content: String): String {
        if (isPluginContext()) return blockedInPluginJson("exportVaultBackupHtml")
        return try {
            val safeBase = baseName.replace(Regex("[^a-zA-Z0-9_-]"), "_").ifBlank { "conversion_vault_backup" }.take(48)
            val dir = VaultStorageManager.getModuleDir(context, "Backups")
            val target = VaultStorageManager.resolveNonConflictingFile(dir, safeBase, "html")
            target.writeText(content)
            try { MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), null, null) } catch (_: Throwable) {}
            JSONObject().put("ok", true).put("path", target.absolutePath).put("name", target.name).toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", "${t.javaClass.simpleName}: ${t.message}").toString()
        }
    }

    @JavascriptInterface
    fun exportHtmlPluginFile(baseName: String, content: String): String {
        if (isPluginContext()) return blockedInPluginJson("exportHtmlPluginFile")
        return try {
            val safeBase = baseName.replace(Regex("[^a-zA-Z0-9_-]"), "_").ifBlank { "custom_module" }.take(48)
            val dir = VaultStorageManager.getModuleDir(context, "Custom_Modules")
            val target = VaultStorageManager.resolveNonConflictingFile(dir, safeBase, "html")
            target.writeText(content)
            try { MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), null, null) } catch (_: Throwable) {}
            JSONObject().put("ok", true).put("path", target.absolutePath).put("name", target.name).toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", "${t.javaClass.simpleName}: ${t.message}").toString()
        }
    }

    @JavascriptInterface
    fun exportCustomModuleJsonFile(baseName: String, content: String): String {
        if (isPluginContext()) return blockedInPluginJson("exportCustomModuleJsonFile")
        return try {
            val safeBase = baseName.replace(Regex("[^a-zA-Z0-9_-]"), "_").ifBlank { "custom_module" }.take(48)
            val dir = VaultStorageManager.getModuleDir(context, "Custom_Modules")
            val target = VaultStorageManager.resolveNonConflictingFile(dir, safeBase, "json")
            target.writeText(content)
            try { MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), null, null) } catch (_: Throwable) {}
            JSONObject().put("ok", true).put("path", target.absolutePath).put("name", target.name).toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", "${t.javaClass.simpleName}: ${t.message}").toString()
        }
    }

    @JavascriptInterface
    fun exportVaultBackupJson(baseName: String, content: String): String {
        if (isPluginContext()) return blockedInPluginJson("exportVaultBackupJson")
        return try {
            val safeBase = baseName.replace(Regex("[^a-zA-Z0-9_-]"), "_").ifBlank { "conversion_vault_backup" }.take(48)
            val dir = VaultStorageManager.getModuleDir(context, "Backups")
            val target = VaultStorageManager.resolveNonConflictingFile(dir, safeBase, "json")
            target.writeText(content)
            try { MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), null, null) } catch (_: Throwable) {}
            JSONObject().put("ok", true).put("path", target.absolutePath).put("name", target.name).toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", "${t.javaClass.simpleName}: ${t.message}").toString()
        }
    }

    @JavascriptInterface
    fun exportWorkflowJson(baseName: String, content: String): String {
        if (isPluginContext()) return blockedInPluginJson("exportWorkflowJson")
        return try {
            val safeBase = baseName.replace(Regex("[^a-zA-Z0-9_-]"), "_").ifBlank { "conversion_vault_workflow" }.take(48)
            val dir = VaultStorageManager.getModuleDir(context, "Workflows")
            val target = VaultStorageManager.resolveNonConflictingFile(dir, safeBase, "json")
            target.writeText(content)
            try { MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), null, null) } catch (_: Throwable) {}
            JSONObject().put("ok", true).put("path", target.absolutePath).put("name", target.name).toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", "${t.javaClass.simpleName}: ${t.message}").toString()
        }
    }

    @JavascriptInterface
    fun setAppState(key: String, value: String) {
        if (isPluginContext() && !key.startsWith("plugin_")) return
        prefs.edit().putString("state_$key", value).apply()
    }

    @JavascriptInterface
    fun getAppState(key: String): String {
        return prefs.getString("state_$key", "") ?: ""
    }

    @JavascriptInterface
    fun scanVideoDeepIssuesAsync(uriOrPath: String, optsJson: String): String {
        val path = VaultStorageManager.resolveInputPath(context, uriOrPath)
        val file = File(path)
        if (!file.exists()) {
            return JSONObject().put("ok", false).put("error", "File not found").toString()
        }
        val opts = try { JSONObject(optsJson) } catch (_: Throwable) { JSONObject() }
        val chkFreeze = opts.optBoolean("freeze", false)
        val chkBlack = opts.optBoolean("black", false)
        val chkSilence = opts.optBoolean("silence", false)
        val chkClipping = opts.optBoolean("clipping", false)
        val chkDeadCh = opts.optBoolean("deadChannel", false)
        val chkCorrupt = opts.optBoolean("corrupt", false)
        val isAudioOnly = opts.optBoolean("audioOnly", false)

        Thread {
            val res = JSONObject()
            try {
                val vfParts = mutableListOf<String>()
                if (!isAudioOnly) {
                    if (chkFreeze) vfParts.add("fps=10,freezedetect=n=0.005:d=1.5")
                    if (chkBlack) vfParts.add("blackdetect=d=1.5:pix_th=0.10")
                }
                val afParts = mutableListOf<String>()
                if (chkSilence) afParts.add("silencedetect=n=-50dB:d=2")
                if (chkClipping) afParts.add("volumedetect")
                if (chkDeadCh) afParts.add("astats=metadata=0:reset=0")

                val safePath = path.replace("\"", "\\\"")
                val sb = StringBuilder("-nostdin -v info -i \"$safePath\"")
                if (isAudioOnly) {
                    sb.append(" -vn")
                } else if (vfParts.isNotEmpty()) {
                    sb.append(" -vf \"").append(vfParts.joinToString(",")).append("\"")
                } else if (!chkCorrupt) {
                    sb.append(" -vn")
                }
                if (afParts.isNotEmpty()) {
                    sb.append(" -af \"").append(afParts.joinToString(",")).append("\"")
                } else if (!chkCorrupt) {
                    sb.append(" -an")
                }
                sb.append(" -f null -")

                val session = FFmpegKit.execute(sb.toString())
                val logs = session.allLogsAsString ?: ""

                // Parse freezedetect ranges
                val freezes = JSONArray()
                var curFreezeStart: Double? = null
                Regex("freeze_start:\\s*([0-9.]+)|freeze_end:\\s*([0-9.]+).*?freeze_duration:\\s*([0-9.]+)").findAll(logs).forEach { m ->
                    val st = m.groupValues[1].toDoubleOrNull()
                    val en = m.groupValues[2].toDoubleOrNull()
                    val dur = m.groupValues[3].toDoubleOrNull()
                    if (st != null) {
                        curFreezeStart = st
                    } else if (en != null && dur != null) {
                        val sVal = curFreezeStart ?: (en - dur).coerceAtLeast(0.0)
                        freezes.put(JSONObject().put("start", sVal).put("end", en).put("dur", dur))
                        curFreezeStart = null
                    }
                }
                if (curFreezeStart != null) {
                    freezes.put(JSONObject().put("start", curFreezeStart).put("end", -1.0).put("dur", -1.0))
                }

                // Parse blackdetect ranges
                val blacks = JSONArray()
                Regex("black_start:([0-9.]+)\\s+black_end:([0-9.]+)\\s+black_duration:([0-9.]+)").findAll(logs).forEach { m ->
                    val st = m.groupValues[1].toDoubleOrNull() ?: 0.0
                    val en = m.groupValues[2].toDoubleOrNull() ?: 0.0
                    val dur = m.groupValues[3].toDoubleOrNull() ?: 0.0
                    blacks.put(JSONObject().put("start", st).put("end", en).put("dur", dur))
                }

                // Parse silencedetect ranges
                val silences = JSONArray()
                var curSilStart: Double? = null
                Regex("silence_start:\\s*([0-9.]+)|silence_end:\\s*([0-9.]+)\\s*\\|\\s*silence_duration:\\s*([0-9.]+)").findAll(logs).forEach { m ->
                    val st = m.groupValues[1].toDoubleOrNull()
                    val en = m.groupValues[2].toDoubleOrNull()
                    val dur = m.groupValues[3].toDoubleOrNull()
                    if (st != null) {
                        curSilStart = st
                    } else if (en != null && dur != null) {
                        val sVal = curSilStart ?: (en - dur).coerceAtLeast(0.0)
                        silences.put(JSONObject().put("start", sVal).put("end", en).put("dur", dur))
                        curSilStart = null
                    }
                }

                // Parse volumedetect (clipping / peak dB)
                val maxVolMatch = Regex("max_volume:\\s*(-?[0-9.]+)\\s*dB").find(logs)
                val meanVolMatch = Regex("mean_volume:\\s*(-?[0-9.]+)\\s*dB").find(logs)
                val maxVolDb = maxVolMatch?.groupValues?.getOrNull(1)?.toDoubleOrNull()
                val meanVolDb = meanVolMatch?.groupValues?.getOrNull(1)?.toDoubleOrNull()
                val isClipping = maxVolDb != null && maxVolDb >= -0.1

                // Parse astats per-channel Peak level dB to detect dead Left or Right stereo channel
                var deadChannelMsg = ""
                if (chkDeadCh) {
                    val chPeaks = mutableListOf<Pair<Int, Double>>()
                    var curCh = 0
                    logs.lineSequence().forEach { line ->
                        val chM = Regex("Channel:\\s*(\\d+)").find(line)
                        if (chM != null) {
                            curCh = chM.groupValues[1].toIntOrNull() ?: 0
                        } else if (curCh > 0 && line.contains("Peak level dB:")) {
                            val pkStr = line.substringAfter("Peak level dB:").trim()
                            val pkVal = if (pkStr.contains("-inf", true)) -999.0 else (pkStr.split(Regex("\\s+")).firstOrNull()?.toDoubleOrNull() ?: 0.0)
                            chPeaks.add(Pair(curCh, pkVal))
                        }
                    }
                    if (chPeaks.size >= 2) {
                        val ch1 = chPeaks.firstOrNull { it.first == 1 }?.second
                        val ch2 = chPeaks.firstOrNull { it.first == 2 }?.second
                        if (ch1 != null && ch2 != null) {
                            if (ch1 <= -80.0 && ch2 > -50.0) deadChannelMsg = "Left channel is silent (${if (ch1 < -200) "-inf" else "%.1f".format(ch1)} dB) while Right channel is active"
                            else if (ch2 <= -80.0 && ch1 > -50.0) deadChannelMsg = "Right channel is silent (${if (ch2 < -200) "-inf" else "%.1f".format(ch2)} dB) while Left channel is active"
                        }
                    }
                }

                // Parse corrupt / decode error lines
                val corruptSamples = JSONArray()
                var corruptCount = 0
                if (chkCorrupt) {
                    val errPat = Regex("(corrupt|error while decoding|concealing\\s+\\d+|invalid data|missing reference|non-existing pps|truncated|broken frame)", RegexOption.IGNORE_CASE)
                    logs.lineSequence().forEach { line ->
                        if (errPat.containsMatchIn(line)) {
                            corruptCount++
                            if (corruptSamples.length() < 4) {
                                corruptSamples.put(line.trim().take(120))
                            }
                        }
                    }
                }

                res.put("ok", true)
                    .put("freezes", freezes)
                    .put("blacks", blacks)
                    .put("silences", silences)
                    .put("isClipping", isClipping)
                    .put("maxVolDb", maxVolDb ?: JSONObject.NULL)
                    .put("meanVolDb", meanVolDb ?: JSONObject.NULL)
                    .put("deadChannelMsg", deadChannelMsg)
                    .put("corruptCount", corruptCount)
                    .put("corruptSamples", corruptSamples)
            } catch (t: Throwable) {
                res.put("ok", false).put("error", "${t.javaClass.simpleName}: ${t.message}")
            }
            val payloadLit = JSONObject.quote(res.toString())
            activity.evalJsFromBridge("window.onVaultDeepScanDone && window.onVaultDeepScanDone(JSON.parse($payloadLit));")
        }.start()
        return JSONObject().put("ok", true).put("started", true).toString()
    }

    @JavascriptInterface
    fun verifyPhotoIntegrity(uriOrPath: String): String {
        return try {
            val path = VaultStorageManager.resolveInputPath(context, uriOrPath)
            val file = File(path)
            if (!file.exists()) return JSONObject().put("ok", false).put("error", "File not found").toString()
            val ext = file.extension.lowercase(Locale.US)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            val realMime = (bounds.outMimeType ?: "").lowercase(Locale.US)
            val expectedExts = when (realMime) {
                "image/jpeg" -> listOf("jpg", "jpeg", "jpe")
                "image/png" -> listOf("png")
                "image/webp" -> listOf("webp")
                "image/heic", "image/heif" -> listOf("heic", "heif")
                "image/avif" -> listOf("avif")
                "image/gif" -> listOf("gif")
                "image/bmp" -> listOf("bmp")
                else -> emptyList()
            }
            val extMismatch = expectedExts.isNotEmpty() && ext.isNotBlank() && !expectedExts.contains(ext)

            // Full pixel decode check to catch truncated / corrupted image data
            val bmp = BitmapFactory.decodeFile(file.absolutePath)
            val decodedOk = bmp != null && bmp.width > 0 && bmp.height > 0
            var truncatedTail = false
            if (bmp != null) {
                try {
                    // Check if bottom 15% of JPEG is solid uniform grey (common truncated JPEG symptom)
                    if (realMime == "image/jpeg" && bmp.height >= 40 && bmp.width >= 40) {
                        val yStart = (bmp.height * 0.88).toInt()
                        val samplePx = bmp.getPixel(bmp.width / 2, yStart)
                        var allSame = true
                        outer@ for (y in yStart until bmp.height step maxOf(1, (bmp.height - yStart) / 6)) {
                            for (x in 0 until bmp.width step maxOf(1, bmp.width / 12)) {
                                if (bmp.getPixel(x, y) != samplePx) { allSame = false; break@outer }
                            }
                        }
                        val r = android.graphics.Color.red(samplePx)
                        val g = android.graphics.Color.green(samplePx)
                        val b = android.graphics.Color.blue(samplePx)
                        if (allSame && kotlin.math.abs(r - 128) <= 6 && kotlin.math.abs(g - 128) <= 6 && kotlin.math.abs(b - 128) <= 6) {
                            truncatedTail = true
                        }
                    }
                } catch (_: Throwable) {}
                bmp.recycle()
            }

            JSONObject()
                .put("ok", true)
                .put("decodedOk", decodedOk)
                .put("realMime", realMime)
                .put("extension", ext)
                .put("extMismatch", extMismatch)
                .put("truncatedTail", truncatedTail)
                .toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", "${t.javaClass.simpleName}: ${t.message}").toString()
        }
    }

    @JavascriptInterface
    fun openExternalUrl(url: String): String {
        if (isPluginContext()) return blockedInPluginJson("openExternalUrl")
        return try {
            val trimmed = url.trim()
            if (!trimmed.startsWith("https://")) {
                return JSONObject().put("ok", false).put("error", "Only HTTPS links are allowed").toString()
            }
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(trimmed)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.runOnUiThread {
                try {
                    activity.startActivity(intent)
                } catch (_: Throwable) {}
            }
            JSONObject().put("ok", true).toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", "${t.javaClass.simpleName}: ${t.message}").toString()
        }
    }


    private fun ensureBundledLutsExtracted(): File {
        val lutRoot = File(context.filesDir, "luts")
        if (!lutRoot.exists()) lutRoot.mkdirs()
        val bundled = listOf(
            "sony_slog3_rec709.cube",
            "sony_slog2_rec709.cube",
            "apple_log_rec709.cube",
            "dji_dlogm_rec709.cube",
            "canon_clog3_rec709.cube"
        )
        for (name in bundled) {
            val outFile = File(lutRoot, name)
            if (!outFile.exists() || outFile.length() == 0L) {
                try {
                    context.assets.open("luts/$name").use { input ->
                        outFile.outputStream().use { output -> input.copyTo(output) }
                    }
                } catch (_: Throwable) {}
            }
        }
        return lutRoot
    }

    private fun isGradeFile(name: String): Boolean {
        val low = name.lowercase(Locale.US)
        return low.endsWith(".cube") || low.endsWith(".cvgrade")
    }

    private fun parseCvGradeJson(text: String): JSONObject? {
        return try {
            val trimmed = text.trim()
            if (!trimmed.startsWith("{")) return null
            val obj = JSONObject(trimmed)
            if (obj.optString("format").startsWith("cv_grade") || obj.has("cube") || obj.has("fx")) obj else null
        } catch (_: Throwable) {
            null
        }
    }

    private fun formatFxSummary(fx: JSONObject?): String {
        if (fx == null) return ""
        val parts = mutableListOf<String>()
        val sh = fx.optDouble("sharpness", 0.0)
        val cl = fx.optDouble("clarity", 0.0)
        val gr = fx.optDouble("grain", 0.0)
        val ha = fx.optDouble("halation", 0.0)
        val bl = fx.optDouble("bloom", 0.0)
        val vg = fx.optDouble("vignette", 0.0)
        if (sh > 0.01) parts.add("Sharp ${Math.round(sh * 100)}%")
        if (cl > 0.01) parts.add("Clarity ${Math.round(cl * 100)}%")
        if (gr > 0.01) parts.add("Grain ${Math.round(gr * 100)}%")
        if (ha > 0.01) parts.add("Halation ${Math.round(ha * 100)}%")
        if (bl > 0.01) parts.add("Bloom ${Math.round(bl * 100)}%")
        if (vg > 0.01) parts.add("Vignette ${Math.round(vg * 100)}%")
        return parts.joinToString(" · ")
    }

    @JavascriptInterface
    fun listLuts(): String {
        return try {
            val lutRoot = ensureBundledLutsExtracted()
            val arr = JSONArray()
            val builtIns = listOf(
                Triple("sony_slog3", "Sony S-Log3 → Rec.709 (Built-in)", "sony_slog3_rec709.cube"),
                Triple("sony_slog2", "Sony S-Log2 → Rec.709 (Built-in)", "sony_slog2_rec709.cube"),
                Triple("apple_log", "Apple Log → Rec.709 (Built-in)", "apple_log_rec709.cube"),
                Triple("dji_dlogm", "DJI D-Log M → Rec.709 (Built-in)", "dji_dlogm_rec709.cube"),
                Triple("canon_clog3", "Canon C-Log3 → Rec.709 (Built-in)", "canon_clog3_rec709.cube")
            )
            for ((id, label, fname) in builtIns) {
                val f = File(lutRoot, fname)
                if (f.exists() && f.length() > 0L) {
                    arr.put(
                        JSONObject()
                            .put("id", id)
                            .put("name", label)
                            .put("path", f.absolutePath)
                            .put("isBuiltIn", true)
                            .put("group", "builtin")
                            .put("ext", "cube")
                            .put("hasCube", true)
                            .put("hasFx", false)
                            .put("fxSummary", "")
                            .put("sizeBytes", f.length())
                    )
                }
            }
            for ((sub, defGroup) in listOf("generated" to "generated", "custom" to "imported")) {
                val dir = File(lutRoot, sub)
                if (!dir.exists() || !dir.isDirectory) continue
                val files = dir.listFiles()?.filter { it.isFile && isGradeFile(it.name) }
                    ?.sortedByDescending { it.lastModified() } ?: emptyList()
                for (f in files) {
                    val isCvGrade = f.name.lowercase(Locale.US).endsWith(".cvgrade")
                    val cleanLabel = f.nameWithoutExtension.replace("_", " ").trim().ifBlank { f.name }
                    var hasCube = !isCvGrade
                    var hasFx = false
                    var hasRecipe = false
                    var fxSummary = ""
                    if (isCvGrade) {
                        val obj = parseCvGradeJson(runCatching { f.readText() }.getOrDefault(""))
                        if (obj != null) {
                            hasCube = obj.optString("cube", "").contains("LUT_3D_SIZE", ignoreCase = true)
                            val fxObj = obj.optJSONObject("fx")
                            fxSummary = formatFxSummary(fxObj)
                            hasFx = fxSummary.isNotBlank()
                            hasRecipe = obj.optJSONObject("recipe")?.optJSONObject("vals") != null
                        }
                    }
                    arr.put(
                        JSONObject()
                            .put("id", "$sub:${f.name}")
                            .put("name", cleanLabel)
                            .put("path", f.absolutePath)
                            .put("isBuiltIn", false)
                            .put("group", if (isCvGrade) "cvgrade" else defGroup)
                            .put("ext", if (isCvGrade) "cvgrade" else "cube")
                            .put("hasCube", hasCube)
                            .put("hasFx", hasFx)
                            .put("hasRecipe", hasRecipe)
                            .put("fxSummary", fxSummary)
                            .put("sizeBytes", f.length())
                    )
                }
            }
            JSONObject().put("ok", true).put("luts", arr).toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", "${t.javaClass.simpleName}: ${t.message}").toString()
        }
    }

    @JavascriptInterface
    fun resolveLutPath(lutKey: String): String {
        return try {
            val key = lutKey.trim()
            if (key.isEmpty() || key == "none") return ""
            val lutRoot = ensureBundledLutsExtracted()
            val builtInMap = mapOf(
                "sony_slog3" to "sony_slog3_rec709.cube",
                "sony_slog2" to "sony_slog2_rec709.cube",
                "apple_log" to "apple_log_rec709.cube",
                "dji_dlogm" to "dji_dlogm_rec709.cube",
                "canon_clog3" to "canon_clog3_rec709.cube"
            )
            fun resolveInSub(dir: File, rawSuffix: String): File {
                val baseName = File(rawSuffix).name
                val exact = File(dir, baseName)
                if (exact.exists() && exact.isFile) return exact
                return File(dir, baseName.replace(Regex("[^a-zA-Z0-9._-]"), "_"))
            }
            val target = when {
                builtInMap.containsKey(key) -> File(lutRoot, builtInMap[key]!!)
                key.startsWith("generated:") -> resolveInSub(File(lutRoot, "generated"), key.removePrefix("generated:"))
                key.startsWith("custom:") -> resolveInSub(File(lutRoot, "custom"), key.removePrefix("custom:"))
                key.startsWith("temp:") -> resolveInSub(File(lutRoot, "temp_handoff"), key.removePrefix("temp:"))
                key.startsWith("log_cache:") -> resolveInSub(ConversionComparisonStore.getGradeCacheDir(context), key.removePrefix("log_cache:"))
                else -> return ""
            }
            if (!target.exists() || !target.isFile || target.length() <= 0L) return ""
            if (target.name.lowercase(Locale.US).endsWith(".cvgrade")) {
                val obj = parseCvGradeJson(target.readText()) ?: return ""
                val cubeText = obj.optString("cube", "")
                if (!cubeText.contains("LUT_3D_SIZE", ignoreCase = true)) return ""
                val cacheDir = File(context.cacheDir, "cvgrade_cubes").apply { if (!exists()) mkdirs() }
                val safeStem = target.nameWithoutExtension.replace(Regex("[^a-zA-Z0-9_-]"), "_")
                val tmpCube = File(cacheDir, "${safeStem}_${target.lastModified()}.cube")
                if (!tmpCube.exists() || tmpCube.length() == 0L) {
                    tmpCube.writeText(cubeText.replace("\r\n", "\n").replace("\r", "\n"))
                }
                return tmpCube.absolutePath
            }
            target.absolutePath
        } catch (_: Throwable) {
            ""
        }
    }

    @JavascriptInterface
    fun resolveGradeExecution(lutKey: String): String {
        return try {
            val key = lutKey.trim()
            if (key.isEmpty() || key == "none") return JSONObject().put("ok", false).toString()
            val lutRoot = ensureBundledLutsExtracted()
            val builtInMap = mapOf(
                "sony_slog3" to "sony_slog3_rec709.cube",
                "sony_slog2" to "sony_slog2_rec709.cube",
                "apple_log" to "apple_log_rec709.cube",
                "dji_dlogm" to "dji_dlogm_rec709.cube",
                "canon_clog3" to "canon_clog3_rec709.cube"
            )
            val target = when {
                builtInMap.containsKey(key) -> File(lutRoot, builtInMap[key]!!)
                key.startsWith("generated:") -> {
                    val safeName = File(key.removePrefix("generated:")).name.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                    File(File(lutRoot, "generated"), safeName)
                }
                key.startsWith("custom:") -> {
                    val safeName = File(key.removePrefix("custom:")).name.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                    File(File(lutRoot, "custom"), safeName)
                }
                key.startsWith("temp:") -> {
                    val safeName = File(key.removePrefix("temp:")).name.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                    File(File(lutRoot, "temp_handoff"), safeName)
                }
                else -> null
            } ?: return JSONObject().put("ok", false).toString()
            if (!target.exists() || !target.isFile || target.length() <= 0L) {
                return JSONObject().put("ok", false).toString()
            }
            val cubePath = resolveLutPath(key)
            var fxObj = JSONObject()
            var kind = "cube"
            if (target.name.lowercase(Locale.US).endsWith(".cvgrade")) {
                kind = "cvgrade"
                val obj = parseCvGradeJson(target.readText())
                if (obj != null && obj.optJSONObject("fx") != null) {
                    fxObj = obj.optJSONObject("fx")!!
                }
            }
            if (cubePath.isNotBlank()) {
                runCatching {
                    val fxSidecar = File("$cubePath.fx.json")
                    if (fxObj.length() > 0) fxSidecar.writeText(fxObj.toString())
                    else if (fxSidecar.exists()) fxSidecar.delete()
                }
            }
            JSONObject()
                .put("ok", true)
                .put("kind", kind)
                .put("name", target.nameWithoutExtension.replace("_", " ").trim())
                .put("cubePath", cubePath)
                .put("fx", fxObj)
                .toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", "${t.javaClass.simpleName}: ${t.message}").toString()
        }
    }

    @JavascriptInterface
    fun readLutContent(lutKey: String): String {
        return try {
            val path = resolveLutPath(lutKey)
            if (path.isBlank()) return ""
            val f = File(path)
            if (!f.exists() || !f.isFile || f.length() > 15 * 1024 * 1024) return ""
            f.readText()
        } catch (_: Throwable) {
            ""
        }
    }

    @JavascriptInterface
    fun readRawGradeContent(lutKey: String): String {
        return try {
            val key = lutKey.trim()
            val lutRoot = ensureBundledLutsExtracted()
            fun resolveInDir(dir: File, rawSuffix: String): File {
                val baseName = File(rawSuffix).name
                val exact = File(dir, baseName)
                if (exact.exists() && exact.isFile) return exact
                return File(dir, baseName.replace(Regex("[^a-zA-Z0-9._-]"), "_"))
            }
            val target = when {
                key.startsWith("generated:") -> resolveInDir(File(lutRoot, "generated"), key.removePrefix("generated:"))
                key.startsWith("custom:") -> resolveInDir(File(lutRoot, "custom"), key.removePrefix("custom:"))
                key.startsWith("temp:") -> resolveInDir(File(lutRoot, "temp_handoff"), key.removePrefix("temp:"))
                key.startsWith("log_cache:") -> resolveInDir(ConversionComparisonStore.getGradeCacheDir(context), key.removePrefix("log_cache:"))
                else -> File(resolveLutPath(key))
            }
            if (!target.exists() || !target.isFile || target.length() > 15 * 1024 * 1024) return ""
            target.readText()
        } catch (_: Throwable) {
            ""
        }
    }


    private fun cacheGradeSnapshotForJob(jobId: String, presetCfgJson: String): String {
        if (presetCfgJson.isBlank()) return presetCfgJson
        return try {
            val obj = JSONObject(presetCfgJson)
            val lutKey = obj.optString("lut", "").trim()
            if (lutKey.isBlank() || lutKey == "none") return presetCfgJson
            val existingCache = obj.optString("gradeCacheKey", "").trim()
            if (existingCache.startsWith("log_cache:")) return presetCfgJson
            val builtIns = setOf("sony_slog3", "sony_slog2", "apple_log", "dji_dlogm", "canon_clog3")
            if (builtIns.contains(lutKey)) return presetCfgJson
            val raw = readRawGradeContent(lutKey)
            if (raw.isBlank() || raw.length > 15 * 1024 * 1024) return presetCfgJson
            val cacheDir = ConversionComparisonStore.getGradeCacheDir(context)
            val isCvGrade = parseCvGradeJson(raw) != null || lutKey.lowercase(Locale.US).endsWith(".cvgrade")
            val ext = if (isCvGrade) "cvgrade" else "cube"
            val safeJob = jobId.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(28).ifBlank { "job" }
            val baseStem = lutKey.substringAfter(':').substringBeforeLast('.').replace(Regex("[^a-zA-Z0-9_-]"), "_").take(36).ifBlank { "grade" }
            val cacheFile = File(cacheDir, "${safeJob}_${baseStem}.$ext")
            cacheFile.writeText(raw)
            obj.put("gradeCacheKey", "log_cache:${cacheFile.name}")
            obj.toString()
        } catch (_: Throwable) {
            presetCfgJson
        }
    }

    private fun scanCubeTextSafety(cubeText: String): String? {
        val norm = cubeText.replace("\r\n", "\n").replace("\r", "\n")
        if (norm.contains('\u0000')) return "Null byte detected in .cube LUT"
        val unsafeRx = Regex(
            """(?i)(<\s*(script|iframe|object|embed|svg)\b|\bjavascript\s*:|\bdata\s*:\s*text/html|\bon(error|load|click|mouseover|focus|input|submit)\s*=|\beval\s*\(|\bnew\s+Function\s*\(|\bAndroidBridge\.|\b(https?|ftps?|wss?|rtmps?|rtsp|tcp|udp|srt|smb|sftp)://)"""
        )
        if (unsafeRx.containsMatchIn(norm)) return "Blocked unsafe script or network URL inside .cube file"
        val lines = norm.split('\n')
        if (lines.size > 300000) return ".cube LUT exceeds safe line count"
        var hasSize = false
        var dataTriplets = 0
        val kwRx = Regex("""^(TITLE|DOMAIN_MIN|DOMAIN_MAX|LUT_1D_SIZE|LUT_3D_SIZE|LUT_1D_INPUT_RANGE|LUT_3D_INPUT_RANGE)\b""", RegexOption.IGNORE_CASE)
        val numRx = Regex("""^[+-]?(?:\d+\.?\d*|\.\d+)(?:[eE][+-]?\d+)?$""")
        for (raw in lines) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            if (kwRx.containsMatchIn(line)) {
                if (line.startsWith("LUT_3D_SIZE", ignoreCase = true)) {
                    val sz = line.split(Regex("\\s+")).getOrNull(1)?.toIntOrNull() ?: 0
                    if (sz < 2 || sz > 65) return "Invalid LUT_3D_SIZE ($sz)"
                    hasSize = true
                } else if (line.startsWith("LUT_1D_SIZE", ignoreCase = true)) {
                    val sz = line.split(Regex("\\s+")).getOrNull(1)?.toIntOrNull() ?: 0
                    if (sz < 2 || sz > 65536) return "Invalid LUT_1D_SIZE ($sz)"
                    hasSize = true
                }
                continue
            }
            val parts = line.split(Regex("\\s+"))
            if (parts.size != 3 || !numRx.matches(parts[0]) || !numRx.matches(parts[1]) || !numRx.matches(parts[2])) {
                return "Invalid or unsafe non-numeric line in .cube LUT"
            }
            dataTriplets++
        }
        if (!hasSize || dataTriplets < 2) return "Missing LUT size or RGB data in .cube file"
        return null
    }

    private fun scanGradeSafety(filename: String, content: String, isCvGrade: Boolean, cvGradeObj: JSONObject?): String? {
        if (content.contains('\u0000')) return "Null byte detected in grade file"
        if (Regex("(^|[\\\\/])\\.\\.([\\\\/]|$)").containsMatchIn(filename)) {
            return "Path traversal blocked in filename"
        }
        val dangerousRx = Regex(
            """(?i)(<\s*(script|iframe|object|embed|svg|frame)\b|\bjavascript\s*:|\bdata\s*:\s*text/html|\bon(error|load|click|mouseover|focus|input|submit)\s*=|\beval\s*\(|\bnew\s+Function\s*\(|\bdocument\.(cookie|write|location)\b|\bAndroidBridge\.|\b(https?|ftps?|wss?|rtmps?|rtsp|tcp|udp|srt|smb|sftp)://)"""
        )
        if (dangerousRx.containsMatchIn(content)) return "Blocked unsafe script, bridge, or network URL in grade file"
        if (isCvGrade) {
            if (Regex("""["'](__proto__|constructor|prototype)["']\s*:""").containsMatchIn(content)) {
                return "Blocked prototype-pollution key in .cvgrade"
            }
            val obj = cvGradeObj ?: return "Invalid .cvgrade JSON structure"
            val fx = obj.optJSONObject("fx")
            if (fx != null) {
                val keys = fx.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = fx.optDouble(k, 0.0)
                    if (v.isNaN() || v.isInfinite() || v < -20.0 || v > 20.0) {
                        return "Out-of-range or non-finite FX parameter '$k'"
                    }
                }
            }
            val cube = obj.optString("cube", "")
            if (cube.isNotBlank()) {
                val cubeErr = scanCubeTextSafety(cube)
                if (cubeErr != null) return cubeErr
            }
            return null
        }
        return scanCubeTextSafety(content)
    }

    private fun writeLutToSubdir(subdir: String, prefix: String, filename: String, content: String): String {
        return try {
            if (content.length > 15 * 1024 * 1024) {
                return JSONObject().put("ok", false).put("error", "Grade file exceeds 15 MB limit").toString()
            }
            val cvGradeObj = parseCvGradeJson(content)
            val isCvGrade = cvGradeObj != null || filename.lowercase(Locale.US).endsWith(".cvgrade")
            val secErr = scanGradeSafety(filename, content, isCvGrade, cvGradeObj)
            if (secErr != null) {
                return JSONObject().put("ok", false).put("error", "🛡️ Blocked unsafe grade file: $secErr").toString()
            }
            if (isCvGrade) {
                if (cvGradeObj == null) {
                    return JSONObject().put("ok", false).put("error", "Invalid .cvgrade JSON file").toString()
                }
                val hasCube = cvGradeObj.optString("cube", "").contains("LUT_3D_SIZE", ignoreCase = true)
                val fxSummary = formatFxSummary(cvGradeObj.optJSONObject("fx"))
                if (!hasCube && fxSummary.isBlank()) {
                    return JSONObject().put("ok", false).put("error", "CV Grade has neither Color LUT nor FX settings").toString()
                }
            } else {
                val hasCubeHeader = content.contains("LUT_3D_SIZE", ignoreCase = true) ||
                    content.contains("LUT_1D_SIZE", ignoreCase = true)
                if (!hasCubeHeader) {
                    return JSONObject().put("ok", false).put("error", "Not a valid .cube or .cvgrade file").toString()
                }
            }
            val lutRoot = ensureBundledLutsExtracted()
            val dir = File(lutRoot, subdir)
            if (!dir.exists()) dir.mkdirs()
            val rawBase = File(filename).nameWithoutExtension
                .replace(Regex("[^a-zA-Z0-9_-]"), "_")
                .replace(Regex("_+"), "_")
                .trim('_')
                .ifBlank { if (isCvGrade) "cv_grade" else "custom_lut" }
                .take(48)
            val ext = if (isCvGrade) "cvgrade" else "cube"
            val safeName = "$rawBase.$ext"
            val target = File(dir, safeName)
            target.writeText(content.replace("\r\n", "\n").replace("\r", "\n"))
            val label = rawBase.replace("_", " ").trim()
            JSONObject()
                .put("ok", true)
                .put("id", "$prefix:$safeName")
                .put("name", label)
                .put("ext", ext)
                .put("path", target.absolutePath)
                .toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", "${t.javaClass.simpleName}: ${t.message}").toString()
        }
    }

    @JavascriptInterface
    fun saveCustomLut(filename: String, content: String): String =
        if (isPluginContext()) blockedInPluginJson("saveCustomLut") else writeLutToSubdir("custom", "custom", filename, content)

    @JavascriptInterface
    fun saveGeneratedLut(filename: String, content: String): String =
        if (isPluginContext()) blockedInPluginJson("saveGeneratedLut") else writeLutToSubdir("generated", "generated", filename, content)

    @JavascriptInterface
    fun saveCvGrade(filename: String, jsonContent: String): String =
        if (isPluginContext()) blockedInPluginJson("saveCvGrade") else writeLutToSubdir("generated", "generated", if (filename.lowercase(Locale.US).endsWith(".cvgrade")) filename else "$filename.cvgrade", jsonContent)

    @JavascriptInterface
    fun saveTempCvGrade(filename: String, jsonContent: String): String {
        if (isPluginContext()) return blockedInPluginJson("saveTempCvGrade")
        val stamp = System.currentTimeMillis()
        val stem = File(filename).nameWithoutExtension
            .replace(Regex("[^a-zA-Z0-9_-]"), "_")
            .take(28)
            .ifBlank { "direct_grade" }
        val res = writeLutToSubdir("temp_handoff", "temp", "${stem}_${stamp}.cvgrade", jsonContent)
        try {
            val tmpDir = File(ensureBundledLutsExtracted(), "temp_handoff")
            val files = tmpDir.listFiles()?.filter { it.isFile }?.sortedByDescending { it.lastModified() } ?: emptyList()
            if (files.size > 6) {
                files.drop(6).forEach { runCatching { it.delete() } }
            }
        } catch (_: Throwable) {}
        return res
    }

    @JavascriptInterface
    fun renameCustomLut(lutId: String, newName: String): String {
        if (isPluginContext()) return blockedInPluginJson("renameCustomLut")
        return try {
            val prefix = when {
                lutId.startsWith("generated:") -> "generated"
                lutId.startsWith("custom:") -> "custom"
                else -> return JSONObject().put("ok", false).put("error", "Cannot rename built-in LUT").toString()
            }
            val oldSafe = File(lutId.substringAfter(":")).name.replace(Regex("[^a-zA-Z0-9._-]"), "_")
            val ext = if (oldSafe.lowercase(Locale.US).endsWith(".cvgrade")) "cvgrade" else "cube"
            val newBase = newName.trim().replace(Regex("[^a-zA-Z0-9_-]"), "_").replace(Regex("_+"), "_").trim('_').take(48)
            if (newBase.isBlank()) return JSONObject().put("ok", false).put("error", "Invalid name").toString()
            val dir = File(File(context.filesDir, "luts"), prefix)
            val oldFile = File(dir, oldSafe)
            val newFile = File(dir, "$newBase.$ext")
            if (!oldFile.exists()) return JSONObject().put("ok", false).put("error", "File not found").toString()
            val renamed = oldFile.renameTo(newFile)
            if (renamed) {
                try {
                    val extDir = VaultStorageManager.getModuleDir(context, "LUTs")
                    val extOld = File(extDir, oldSafe)
                    if (extOld.exists() && extOld.isFile) {
                        val extNew = VaultStorageManager.resolveNonConflictingFile(extDir, newBase, ext)
                        if (extOld.renameTo(extNew)) {
                            try { MediaScannerConnection.scanFile(context, arrayOf(extOld.absolutePath, extNew.absolutePath), null, null) } catch (_: Throwable) {}
                        }
                    }
                } catch (_: Throwable) {}
            }
            JSONObject().put("ok", renamed).put("id", "$prefix:${newFile.name}").put("name", newBase.replace("_", " ")).toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", "${t.javaClass.simpleName}: ${t.message}").toString()
        }
    }

    @JavascriptInterface
    fun exportLutToStorage(lutId: String): String = exportGradeToStorage(lutId, "")

    @JavascriptInterface
    fun exportGradeToStorage(lutId: String, requestedExt: String): String =
        exportGradeAs(lutId, requestedExt, "")

    @JavascriptInterface
    fun exportGradeAs(lutId: String, requestedExt: String, customName: String): String {
        if (isPluginContext()) return blockedInPluginJson("exportGradeAs")
        return try {
            val lutRoot = ensureBundledLutsExtracted()
            val src = when {
                lutId.startsWith("generated:") -> File(File(lutRoot, "generated"), File(lutId.removePrefix("generated:")).name.replace(Regex("[^a-zA-Z0-9._-]"), "_"))
                lutId.startsWith("custom:") -> File(File(lutRoot, "custom"), File(lutId.removePrefix("custom:")).name.replace(Regex("[^a-zA-Z0-9._-]"), "_"))
                else -> {
                    val p = resolveLutPath(lutId)
                    if (p.isBlank()) return JSONObject().put("ok", false).put("error", "Grade not found").toString()
                    File(p)
                }
            }
            if (!src.exists() || !src.isFile) return JSONObject().put("ok", false).put("error", "Grade not found").toString()
            val outDir = VaultStorageManager.getModuleDir(context, "LUTs")
            val safeStem = customName.trim().replace(Regex("[^a-zA-Z0-9_-]"), "_").replace(Regex("_+"), "_").trim('_').take(48)
                .ifBlank { src.nameWithoutExtension }
            val isSrcCvGrade = src.name.lowercase(Locale.US).endsWith(".cvgrade")
            val reqLow = requestedExt.lowercase(Locale.US)
            val wantCubeOnly = reqLow == "cube"
            val wantCvGrade = reqLow == "cvgrade"
            if (isSrcCvGrade && wantCubeOnly) {
                val obj = parseCvGradeJson(src.readText())
                val cubeText = obj?.optString("cube", "") ?: ""
                if (!cubeText.contains("LUT_3D_SIZE", ignoreCase = true)) {
                    return JSONObject().put("ok", false).put("error", "This CV Grade is FX-only and has no Color .cube to export").toString()
                }
                val target = VaultStorageManager.resolveNonConflictingFile(outDir, safeStem, "cube")
                target.writeText(cubeText.replace("\r\n", "\n").replace("\r", "\n"))
                try { MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), null, null) } catch (_: Throwable) {}
                return JSONObject().put("ok", true).put("path", target.absolutePath).put("name", target.name).put("ext", "cube").toString()
            }
            if (!isSrcCvGrade && wantCvGrade) {
                val cubeText = src.readText().replace("\r\n", "\n").replace("\r", "\n")
                val fxObj = JSONObject().put("sharpness", 0.0).put("clarity", 0.0).put("grain", 0.0).put("halation", 0.0).put("vignette", 0.0)
                val cvObj = JSONObject().put("format", "cv_grade_v1").put("name", safeStem).put("mode", "color_only").put("cube", cubeText).put("fx", fxObj)
                val target = VaultStorageManager.resolveNonConflictingFile(outDir, safeStem, "cvgrade")
                target.writeText(cvObj.toString(2))
                try { MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), null, null) } catch (_: Throwable) {}
                return JSONObject().put("ok", true).put("path", target.absolutePath).put("name", target.name).put("ext", "cvgrade").toString()
            }
            val outExt = if (isSrcCvGrade) "cvgrade" else "cube"
            val target = VaultStorageManager.resolveNonConflictingFile(outDir, safeStem, outExt)
            src.copyTo(target, overwrite = true)
            try { MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), null, null) } catch (_: Throwable) {}
            JSONObject().put("ok", true).put("path", target.absolutePath).put("name", target.name).put("ext", outExt).toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", "${t.javaClass.simpleName}: ${t.message}").toString()
        }
    }

    @JavascriptInterface
    fun deleteCustomLut(lutId: String): String {
        if (isPluginContext()) return blockedInPluginJson("deleteCustomLut")
        return try {
            val prefix = when {
                lutId.startsWith("generated:") -> "generated"
                lutId.startsWith("custom:") -> "custom"
                else -> return JSONObject().put("ok", false).put("error", "Cannot delete built-in LUT").toString()
            }
            val safeName = File(lutId.substringAfter(":")).name.replace(Regex("[^a-zA-Z0-9._-]"), "_")
            val baseStem = File(safeName).nameWithoutExtension.lowercase(Locale.US)
            val target = File(File(File(context.filesDir, "luts"), prefix), safeName)
            val deletedInternal = target.exists() && target.delete()
            var deletedExternalCount = 0
            try {
                val extDir = VaultStorageManager.getModuleDir(context, "LUTs")
                if (extDir.exists() && extDir.isDirectory) {
                    val scannedPaths = mutableListOf<String>()
                    extDir.listFiles()?.forEach { f ->
                        if (f.isFile && isGradeFile(f.name)) {
                            val fnLow = f.name.lowercase(Locale.US)
                            val stemLow = f.nameWithoutExtension.lowercase(Locale.US)
                            if (fnLow == safeName.lowercase(Locale.US) || stemLow == baseStem || stemLow.startsWith("${baseStem}_")) {
                                val p = f.absolutePath
                                if (f.delete()) {
                                    deletedExternalCount++
                                    scannedPaths.add(p)
                                }
                            }
                        }
                    }
                    if (scannedPaths.isNotEmpty()) {
                        try { MediaScannerConnection.scanFile(context, scannedPaths.toTypedArray(), null, null) } catch (_: Throwable) {}
                    }
                }
            } catch (_: Throwable) {}
            JSONObject()
                .put("ok", deletedInternal || deletedExternalCount > 0)
                .put("deletedExternal", deletedExternalCount)
                .toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", "${t.javaClass.simpleName}: ${t.message}").toString()
        }
    }

    @JavascriptInterface
    fun exportCustomLutsBackupJson(): String {
        if (isPluginContext()) return "[]"
        return try {
            val lutRoot = ensureBundledLutsExtracted()
            val arr = JSONArray()
            for (sub in listOf("generated", "custom")) {
                val dir = File(lutRoot, sub)
                if (!dir.exists()) continue
                dir.listFiles()?.filter { it.isFile && isGradeFile(it.name) && it.length() <= 3 * 1024 * 1024 }
                    ?.forEach { f ->
                        arr.put(
                            JSONObject()
                                .put("group", sub)
                                .put("filename", f.name)
                                .put("content", f.readText())
                        )
                    }
            }
            arr.toString()
        } catch (_: Throwable) {
            "[]"
        }
    }

    @JavascriptInterface
    fun importCustomLutsBackupJson(jsonArrStr: String): String {
        if (isPluginContext()) return blockedInPluginJson("importCustomLutsBackupJson")
        return try {
            val arr = JSONArray(jsonArrStr)
            var count = 0
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val grp = if (item.optString("group") == "generated") "generated" else "custom"
                val fn = item.optString("filename", "restored_lut.cube")
                val ct = item.optString("content", "")
                if (ct.isBlank()) continue
                val r = JSONObject(writeLutToSubdir(grp, grp, fn, ct))
                if (r.optBoolean("ok", false)) count++
            }
            JSONObject().put("ok", true).put("added", count).toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", "${t.javaClass.simpleName}: ${t.message}").toString()
        }
    }

    // === Sandboxed Offline HTML & JSON Custom Modules ===
    private fun scanHtmlPluginSafety(html: String): String? {
        if (html.isBlank()) return "Empty HTML file"
        if (html.length > 2 * 1024 * 1024) return "HTML plugin exceeds 2 MB limit"
        if (html.contains('\u0000')) return "Null byte detected in HTML plugin"
        val checks = listOf(
            Regex("""(?i)(https?|ftps?|wss?)://""") to "External network URLs are blocked in offline HTML plugins",
            Regex("""(?i)\b(fetch|XMLHttpRequest|WebSocket|sendBeacon|EventSource|importScripts)\b""") to "Network APIs are blocked in offline HTML plugins",
            Regex("""(?i)<\s*(iframe|object|embed|applet|frame|base)\b""") to "Embedded frames/objects are blocked",
            Regex("""(?i)<\s*script[^>]+\bsrc\s*=""") to "External script sources are blocked",
            Regex("""(?i)<\s*link[^>]+\bhref\s*=""") to "External stylesheet/link sources are blocked",
            Regex("""(?i)\bon[a-z]{2,20}\s*=""") to "Inline event handler attributes (on*=) are blocked",
            Regex("""(?i)(\bjavascript\s*:|\bdata\s*:\s*text/html)""") to "Unsafe URI scheme (javascript:/data:text/html) is blocked",
            Regex("""(?i)\b(eval\s*\(|new\s+Function\s*\(|document\.write(ln)?\s*\(|setTimeout\s*\(\s*["']|setInterval\s*\(\s*["'])""") to "Dynamic code execution is blocked",
            Regex("""(?i)\b(window\.open\s*\(|top\.location|parent\.location|document\.cookie)""") to "Restricted browser navigation/cookie access is blocked",
            Regex("""(?i)\b(clearHistory|resetSettings|saveSettings|deletePreset|deleteAll|deleteWorkflow|importCustomLutsBackupJson|saveCustomLut|deleteCustomLut|exportVaultBackup)\b""") to "Restricted system bridge calls are blocked"
        )
        for ((rx, msg) in checks) {
            if (rx.containsMatchIn(html)) return msg
        }
        return null
    }

    @JavascriptInterface
    fun saveHtmlPlugin(filename: String, htmlContent: String): String {
        if (isPluginContext()) return blockedInPluginJson("saveHtmlPlugin")
        return try {
            val err = scanHtmlPluginSafety(htmlContent)
            if (err != null) return JSONObject().put("ok", false).put("error", "🛡️ Blocked unsafe HTML: $err").toString()
            val dir = File(context.filesDir, "html_plugins").apply { if (!exists()) mkdirs() }
            val rawBase = File(filename).nameWithoutExtension
                .replace(Regex("[^a-zA-Z0-9_-]"), "_")
                .replace(Regex("_+"), "_")
                .trim('_')
                .ifBlank { "custom_tool" }
                .take(44)
            val safeFile = "$rawBase.html"
            val cspTag = "<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'self' 'unsafe-inline' data: blob:; connect-src 'none';\">"
            val headRe = Regex("(?i)<head(?:\\s[^>]*)?>")
            val headMatch = headRe.find(htmlContent)
            val hardened = if (headMatch != null) {
                htmlContent.replaceRange(headMatch.range, "${headMatch.value}\n  $cspTag")
            } else {
                "$cspTag\n$htmlContent"
            }
            val target = File(dir, safeFile)
            target.writeText(hardened)

            val titleMatch = Regex("""(?is)<title>(.*?)</title>""").find(htmlContent)?.groupValues?.getOrNull(1)?.trim()
            val descMatch = Regex("""(?i)<meta\s+name=["']description["']\s+content=["']([^"']+)["']""").find(htmlContent)?.groupValues?.getOrNull(1)?.trim()
            val badgeMatch = Regex("""(?i)<meta\s+name=["']cv-badge["']\s+content=["']([^"']+)["']""").find(htmlContent)?.groupValues?.getOrNull(1)?.trim()

            JSONObject()
                .put("ok", true)
                .put("id", "html_$rawBase")
                .put("pluginFile", safeFile)
                .put("name", titleMatch?.ifBlank { null } ?: rawBase.replace("_", " "))
                .put("badge", badgeMatch?.ifBlank { null } ?: "HTML Tool")
                .put("description", descMatch?.ifBlank { null } ?: "Sandboxed offline HTML Custom Module.")
                .toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", "${t.javaClass.simpleName}: ${t.message}").toString()
        }
    }

    @JavascriptInterface
    fun readHtmlPlugin(pluginFile: String): String {
        if (isPluginContext()) return ""
        return try {
            val safe = File(pluginFile).name.replace(Regex("[^a-zA-Z0-9._-]"), "_")
            val f = File(File(context.filesDir, "html_plugins"), safe)
            if (f.exists() && f.isFile && f.length() <= 2 * 1024 * 1024) f.readText() else ""
        } catch (_: Throwable) { "" }
    }

    @JavascriptInterface
    fun deleteHtmlPlugin(pluginFile: String): String {
        if (isPluginContext()) return blockedInPluginJson("deleteHtmlPlugin")
        return try {
            val safe = File(pluginFile).name.replace(Regex("[^a-zA-Z0-9._-]"), "_")
            val f = File(File(context.filesDir, "html_plugins"), safe)
            JSONObject().put("ok", f.exists() && f.delete()).toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", "${t.javaClass.simpleName}: ${t.message}").toString()
        }
    }

    @JavascriptInterface
    fun getDeepCodecReport(): String {
        return try {
            HardwareProfiler.buildDeepCodecReport(context).toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", "${t.javaClass.simpleName}: ${t.message}").toString()
        }
    }

    @JavascriptInterface
    fun exportDeepCodecReport(ext: String): String {
        return try {
            val safeExt = ext.trim().trimStart('.').lowercase(Locale.US)
                .let { if (it in listOf("txt", "md", "json")) it else "txt" }
            val rep = HardwareProfiler.buildDeepCodecReport(context)
            if (!rep.optBoolean("ok", false)) return rep.toString()
            val content = when (safeExt) {
                "json" -> rep.toString(2)
                "md" -> "# Deep Hardware Codec Inspector Report\n\n```text\n" + rep.optString("reportText", "") + "\n```\n"
                else -> rep.optString("reportText", "")
            }
            val dir = VaultStorageManager.getModuleDir(context, "Hardware_Details")
            val modelSlug = Build.MODEL.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(24).ifBlank { "device" }
            val target = VaultStorageManager.resolveNonConflictingFile(dir, "deep_codecs_${modelSlug}", safeExt)
            target.writeText(content)
            try { MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), null, null) } catch (_: Throwable) {}
            JSONObject()
                .put("ok", true)
                .put("path", target.absolutePath)
                .put("name", target.name)
                .put("summary", rep.optJSONObject("summary"))
                .toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", "${t.javaClass.simpleName}: ${t.message}").toString()
        }
    }

    @JavascriptInterface
    fun setActiveWorkState(active: Boolean) {
        if (isPluginContext()) return
        activity.setJsActiveWorkProtected(active)
    }

    @JavascriptInterface
    fun isEngineActive(): Boolean {
        if (isPluginContext()) return false
        return ConversionForegroundService.isEngineBusyOrPaused()
    }

    @JavascriptInterface
    fun shutdownAndExitApp() {
        if (isPluginContext()) return
        activity.runOnUiThread {
            activity.performCleanShutdownAndExit()
        }
    }

    @JavascriptInterface
    fun navigate(pageFilename: String) {
        activity.runOnUiThread {
            activity.loadUiPage(pageFilename)
        }
    }

    @JavascriptInterface
    fun getAppBuildInfo(): String {
        return try {
            JSONObject().apply {
                put("versionName", BuildConfig.VERSION_NAME)
                put("versionCode", BuildConfig.VERSION_CODE)
                put("flavorLabel", BuildConfig.VAULT_FLAVOR_LABEL)
                put("perfTier", BuildConfig.VAULT_PERF_TIER)
            }.toString()
        } catch (_: Throwable) {
            "{\"versionName\":\"2.4.0\",\"versionCode\":360,\"flavorLabel\":\"Universal Smart\",\"perfTier\":\"universal\"}"
        }
    }
}
