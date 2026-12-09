package com.conversionvault.app.hardware

import android.app.ActivityManager
import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import android.os.Environment
import android.os.StatFs
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

object HardwareProfiler {

    data class CpuCluster(val maxFreqKHz: Long, val coreIndices: List<Int>)

    @Volatile
    private var cachedTelemetryJson: String? = null

    fun hasSavedTelemetry(context: Context): Boolean {
        if (!cachedTelemetryJson.isNullOrBlank()) return true
        val saved = context.applicationContext
            .getSharedPreferences("vault_settings", Context.MODE_PRIVATE)
            .getString("cached_hw_telemetry_json", "") ?: ""
        return saved.isNotBlank()
    }

    fun getTelemetry(context: Context, forceRefresh: Boolean = false): JSONObject {
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences("vault_settings", Context.MODE_PRIVATE)
        if (!forceRefresh) {
            val mem = cachedTelemetryJson
            if (!mem.isNullOrBlank()) {
                try {
                    val obj = JSONObject(mem)
                    if (obj.has("isLowEndHw") && obj.has("ramType") && obj.has("storageType") && obj.optJSONObject("codecs")?.has("vp9HwDecode") == true) return obj
                } catch (_: Throwable) {}
            }
            val saved = prefs.getString("cached_hw_telemetry_json", "") ?: ""
            if (saved.isNotBlank()) {
                try {
                    val obj = JSONObject(saved)
                    if (obj.has("isLowEndHw") && obj.has("ramType") && obj.has("storageType") && obj.optJSONObject("codecs")?.has("vp9HwDecode") == true) {
                        cachedTelemetryJson = saved
                        return obj
                    }
                } catch (_: Throwable) {}
            }
        }
        val fresh = collectTelemetry(appCtx)
        val raw = fresh.toString()
        cachedTelemetryJson = raw
        prefs.edit().putString("cached_hw_telemetry_json", raw).apply()
        return fresh
    }

    fun collectTelemetry(context: Context): JSONObject {
        val model = "${Build.MANUFACTURER.uppercase(Locale.ROOT)} ${Build.MODEL}".trim()
        val soc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Build.SOC_MODEL.ifBlank { Build.HARDWARE }
        } else {
            Build.HARDWARE
        }

        val clusters = detectCpuClusters()
        val totalCores = clusters.sumOf { it.coreIndices.size }.coerceAtLeast(Runtime.getRuntime().availableProcessors())
        val cpuSummary = if (clusters.isNotEmpty()) {
            clusters.joinToString(" + ") { c ->
                val ghz = String.format(Locale.US, "%.2f", c.maxFreqKHz / 1_000_000.0)
                "${c.coreIndices.size}×${ghz}GHz"
            }
        } else {
            "${totalCores} Cores"
        }

        // Compute taskset bitmask for big/performance cores (all non-efficiency cores if heterogeneous)
        val perfMaskInt = if (clusters.size > 1) {
            val minFreq = clusters.minOf { it.maxFreqKHz }
            clusters.filter { it.maxFreqKHz > minFreq }
                .flatMap { it.coreIndices }
                .fold(0) { acc, idx -> acc or (1 shl idx) }
        } else {
            (1 shl totalCores) - 1
        }
        val tasksetHex = "0x" + Integer.toHexString(perfMaskInt.coerceAtLeast(1))

        // RAM
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am.getMemoryInfo(memInfo)
        val totalRamGbNum = memInfo.totalMem / (1024.0 * 1024.0 * 1024.0)
        val totalRamGb = String.format(Locale.US, "%.1f GB", totalRamGbNum)
        val availRamGb = String.format(Locale.US, "%.1f GB", memInfo.availMem / (1024.0 * 1024.0 * 1024.0))
        val isLowRam = am.isLowRamDevice
        val maxCpuGHz = (clusters.maxOfOrNull { it.maxFreqKHz } ?: 0L) / 1_000_000.0
        val isLowEndHw = isLowRam || totalRamGbNum <= 4.2 || (maxCpuGHz in 0.1..2.25) || totalCores <= 6

        val ramType = detectRamType()
        val storageType = detectStorageType()

        // Internal Storage
        val internalStat = StatFs(Environment.getExternalStorageDirectory().absolutePath)
        val intFreeGb = String.format(Locale.US, "%.1f GB Free", internalStat.availableBytes / (1024.0 * 1024.0 * 1024.0))

        // External SD / USB-OTG detection
        val extDirs = context.getExternalFilesDirs(null)
        val removableVolumes = JSONArray()
        var extSummary = "None"
        extDirs.drop(1).forEachIndexed { idx, dir ->
            if (dir != null && Environment.isExternalStorageRemovable(dir)) {
                try {
                    val stat = StatFs(dir.absolutePath)
                    val freeGb = String.format(Locale.US, "%.1f GB", stat.availableBytes / (1024.0 * 1024.0 * 1024.0))
                    val totalGb = String.format(Locale.US, "%.1f GB", stat.totalBytes / (1024.0 * 1024.0 * 1024.0))
                    removableVolumes.put(JSONObject().apply {
                        put("label", "SD / OTG #${idx + 1}")
                        put("path", dir.absolutePath)
                        put("free", freeGb)
                        put("total", totalGb)
                    })
                    if (extSummary == "None") extSummary = "$freeGb Free"
                } catch (_: Exception) {}
            }
        }

        // MediaCodec hardware capabilities
        val codecCaps = detectMediaCodecs()

        return JSONObject().apply {
            put("model", model)
            put("soc", soc)
            put("totalCores", totalCores)
            put("cpuSummary", cpuSummary)
            put("tasksetPerfMask", tasksetHex)
            put("ramTotal", totalRamGb)
            put("ramType", ramType)
            put("ramAvailable", availRamGb)
            put("ramSummary", if (ramType.isNotBlank()) "$totalRamGb $ramType ($availRamGb avail)" else "$totalRamGb ($availRamGb avail)")
            put("totalRamGbNum", totalRamGbNum)
            put("maxCpuGHz", maxCpuGHz)
            put("isLowRamDevice", isLowRam)
            put("isLowEndHw", isLowEndHw)
            put("internalFree", intFreeGb)
            put("storageType", storageType)
            put("internalSummary", if (storageType.isNotBlank()) "$intFreeGb · $storageType" else intFreeGb)
            put("externalSdOtg", extSummary)
            put("externalSummary", extSummary)
            put("removableVolumes", removableVolumes)
            put("abi", Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a")
            put("androidVersion", Build.VERSION.RELEASE ?: "")
            put("codecs", codecCaps)
        }
    }

    private fun getSystemProp(key: String): String {
        return try {
            val clazz = Class.forName("android.os.SystemProperties")
            val getMethod = clazz.getMethod("get", String::class.java, String::class.java)
            (getMethod.invoke(null, key, "") as? String)?.trim() ?: ""
        } catch (_: Throwable) {
            ""
        }
    }

    private fun readTrimmedFile(path: String): String {
        return try {
            val f = File(path)
            if (f.exists() && f.canRead()) f.readText().trim() else ""
        } catch (_: Throwable) {
            ""
        }
    }

    private fun normalizeLpddr(raw: String): String {
        if (raw.isBlank()) return ""
        val s = raw.lowercase(Locale.ROOT)
        // Strict token matching only — never guess opaque vendor integers
        val m = Regex("""(?:lp)?ddr\s*([345])\s*(x)?""").find(s) ?: return ""
        val gen = m.groupValues[1]
        val hasX = m.groupValues[2] == "x"
        return when {
            gen == "5" && hasX -> "LPDDR5X"
            gen == "5" -> "LPDDR5"
            gen == "4" && hasX -> "LPDDR4X"
            gen == "4" -> "LPDDR4"
            gen == "3" -> "LPDDR3"
            else -> ""
        }
    }

    private fun detectRamType(): String {
        val propKeys = listOf(
            "ro.boot.ddr_type",
            "ro.boot.dram_type",
            "ro.boot.ddr_info",
            "ro.hardware.ddr",
            "vendor.boot.ddr_type",
            "ro.vendor.ddr.type",
            "ro.boot.ddr",
            "ro.boot.ddrsize",
            "ro.boot.hwc_ddr",
            "ro.product.ram_type"
        )
        for (k in propKeys) {
            val norm = normalizeLpddr(getSystemProp(k))
            if (norm.isNotBlank()) return norm
        }

        val candidateFiles = listOf(
            "/proc/ddr_info",
            "/proc/mv_ddr_info",
            "/sys/devices/system/soc/soc0/ddr_type",
            "/proc/cmdline"
        )
        for (p in candidateFiles) {
            val txt = readTrimmedFile(p)
            if (txt.isNotBlank()) {
                val norm = normalizeLpddr(txt)
                if (norm.isNotBlank()) return norm
            }
        }
        return ""
    }

    private fun parseJedecUfsSpecVersion(raw: String): String {
        val cleaned = raw.trim().lowercase(Locale.ROOT)
        if (cleaned.isBlank()) return ""
        // Standard JEDEC UFS spec_version is hex like 0x0400 (UFS 4.0), 0x0410 (UFS 4.1), 0x0310 (UFS 3.1), 0x0220 (UFS 2.2)
        val hexStr = cleaned.removePrefix("0x")
        val v = hexStr.toIntOrNull(16) ?: return ""
        if (v in 0x0100..0x0999) {
            val major = (v shr 8) and 0xF
            val minor = (v shr 4) and 0xF
            if (major in 1..9 && minor in 0..9) {
                return "UFS $major.$minor"
            }
        }
        return ""
    }

    private fun normalizeUfsString(raw: String): String {
        if (raw.isBlank()) return ""
        val s = raw.lowercase(Locale.ROOT)
        val ufsVer = Regex("""ufs[\s_\-]*([1-9])\.([0-9])""").find(s)
        if (ufsVer != null) {
            return "UFS ${ufsVer.groupValues[1]}.${ufsVer.groupValues[2]}"
        }
        val emmcVer = Regex("""emmc[\s_\-]*([4-6])\.([0-9])""").find(s)
        if (emmcVer != null) {
            return "eMMC ${emmcVer.groupValues[1]}.${emmcVer.groupValues[2]}"
        }
        return ""
    }

    private fun detectStorageType(): String {
        // 1. Direct JEDEC UFS spec_version sysfs paths (exact hardware register value)
        val directSpecPaths = mutableListOf(
            "/sys/class/block/sda/device/spec_version",
            "/sys/class/scsi_device/0:0:0:0/device/spec_version",
            "/sys/bus/scsi/devices/0:0:0:0/spec_version",
            "/sys/devices/platform/11270000.ufshci/device_descriptor/specification_version",
            "/sys/devices/platform/soc/1d84000.ufshc/device_descriptor/specification_version",
            "/sys/devices/platform/soc/4804000.ufshc/device_descriptor/specification_version"
        )
        // Dynamically discover any UFS host controller or SCSI device spec_version node
        try {
            File("/sys/class/scsi_device").listFiles()?.forEach { d ->
                directSpecPaths.add("${d.absolutePath}/device/spec_version")
            }
        } catch (_: Throwable) {}
        try {
            listOf("/sys/devices/platform", "/sys/devices/platform/soc").forEach { base ->
                File(base).listFiles()?.forEach { d ->
                    val n = d.name.lowercase(Locale.ROOT)
                    if (n.contains("ufs")) {
                        directSpecPaths.add("${d.absolutePath}/device_descriptor/specification_version")
                        directSpecPaths.add("${d.absolutePath}/spec_version")
                    }
                }
            }
        } catch (_: Throwable) {}

        for (p in directSpecPaths.distinct()) {
            val raw = readTrimmedFile(p)
            if (raw.isNotBlank()) {
                val parsed = parseJedecUfsSpecVersion(raw)
                if (parsed.isNotBlank()) return parsed
            }
        }

        // 2. Verified Android SystemProperties with explicit UFS/eMMC version
        val propKeys = listOf(
            "ro.boot.ufs",
            "ro.ufs.version",
            "ro.vendor.ufs.version",
            "persist.sys.ufs.version",
            "ro.boot.storage_type",
            "ro.hardware.storage"
        )
        for (k in propKeys) {
            val v = getSystemProp(k)
            if (v.isNotBlank()) {
                val norm = normalizeUfsString(v)
                if (norm.isNotBlank()) return norm
                val hexParsed = parseJedecUfsSpecVersion(v)
                if (hexParsed.isNotBlank()) return hexParsed
            }
        }

        // 3. Verified bus/controller family fallback (never guess a version number!)
        val bootDev = (getSystemProp("ro.boot.bootdevice") + " " + getSystemProp("ro.boot.boot_devices")).lowercase(Locale.ROOT)
        if (bootDev.contains("ufshc") || bootDev.contains("ufs")) return "UFS"

        val mmcType = readTrimmedFile("/sys/class/block/mmcblk0/device/type")
        if (mmcType.equals("MMC", ignoreCase = true) || bootDev.contains("mmc") || bootDev.contains("sdhci") || bootDev.contains("emmc")) {
            return "eMMC"
        }

        return ""
    }

    private fun detectCpuClusters(): List<CpuCluster> {
        val freqMap = mutableMapOf<Long, MutableList<Int>>()
        val cpuCount = Runtime.getRuntime().availableProcessors()
        for (i in 0 until cpuCount) {
            val f = File("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq")
            val khz = try {
                if (f.exists()) f.readText().trim().toLongOrNull() ?: 0L else 0L
            } catch (_: Exception) {
                0L
            }
            if (khz > 0L) {
                freqMap.getOrPut(khz) { mutableListOf() }.add(i)
            }
        }
        return freqMap.entries
            .sortedByDescending { it.key }
            .map { CpuCluster(it.key, it.value) }
    }

    private fun detectMediaCodecs(): JSONObject {
        val list = MediaCodecList(MediaCodecList.ALL_CODECS)
        var h264HwDec = false
        var h264HwEnc = false
        var av1HwEnc = false
        var h264_10bitHwDec = false
        var hevcHwDec = false
        var hevc10bitHwDec = false
        var hevcHwEnc = false
        var vp9HwDec = false
        var av1HwDec = false

        for (info in list.codecInfos) {
            val isHw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) info.isHardwareAccelerated else !info.name.contains("omx.google", true)
            if (!isHw) continue

            for (type in info.supportedTypes) {
                val caps = try { info.getCapabilitiesForType(type) } catch (_: Exception) { continue }
                if (type.equals("video/avc", true) && info.isEncoder) { h264HwEnc = true }
                if (!info.isEncoder && type.equals("video/avc", true)) {
                    h264HwDec = true
                    if (caps.profileLevels.any {
                            it.profile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh10
                        }) {
                        h264_10bitHwDec = true
                    }
                }
                if (type.equals("video/hevc", true)) {
                    if (info.isEncoder) {
                        hevcHwEnc = true
                    } else {
                        hevcHwDec = true
                        if (caps.profileLevels.any {
                                it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 ||
                                    it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10
                            }) {
                            hevc10bitHwDec = true
                        }
                    }
                }
                if (!info.isEncoder && type.equals("video/x-vnd.on2.vp9", true)) {
                    vp9HwDec = true
                }
                if (type.equals("video/av01", true)) {
                    if (info.isEncoder) av1HwEnc = true else av1HwDec = true
                }
            }
        }

        return JSONObject().apply {
            put("h264HwDecode", h264HwDec)
            put("h264_10bitHwDecode", h264_10bitHwDec)
            put("hevcHwDecode", hevcHwDec)
            put("hevc10bitHwDecode", hevc10bitHwDec)
            put("hevcHwEncode", hevcHwEnc)
            put("h264HwEncode", h264HwEnc)
            put("vp9HwDecode", vp9HwDec)
            put("av1HwDecode", av1HwDec)
            put("av1HwEncode", av1HwEnc)
        }
    }

    fun applyFirstLaunchAutoTune(context: Context, benchFps: Double = 0.0): Boolean {
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences("vault_settings", Context.MODE_PRIVATE)
        val tel = getTelemetry(appCtx, forceRefresh = false)
        val codecs = tel.optJSONObject("codecs")
        val hasHwEnc = (codecs?.optBoolean("h264HwEncode", false) == true) || (codecs?.optBoolean("hevcHwEncode", false) == true)
        val isLowEnd = tel.optBoolean("isLowEndHw", false) || (benchFps > 0.0 && benchFps < 25.0)
        prefs.edit().putBoolean("is_low_end_device", isLowEnd).apply()

        if (prefs.getBoolean("user_customized_settings", false)) return false
        if (isLowEnd && !prefs.getBoolean("low_end_autotuned_v1", false)) {
            prefs.edit().apply {
                if (hasHwEnc) { putString("hw_preference", "hw_fast"); putString("decode_preference", "hw"); putString("encode_preference", "hw") }
                putString("default_threads", "4")
                putBoolean("low_end_autotuned_v1", true)
            }.apply()
            return true
        }
        return false
    }

    private fun fmtBitrate(bps: Int): String {
        return when {
            bps >= 1_000_000 -> String.format(Locale.US, "%.1f Mbps", bps / 1_000_000.0)
            bps >= 1_000 -> "${bps / 1_000} Kbps"
            else -> "$bps bps"
        }
    }

    fun buildDeepCodecReport(context: Context): JSONObject {
        val tel = getTelemetry(context.applicationContext, forceRefresh = false)
        val list = MediaCodecList(MediaCodecList.ALL_CODECS)
        val hwVidDec = mutableListOf<String>()
        val hwVidEnc = mutableListOf<String>()
        val swVid = mutableListOf<String>()
        val audioLines = mutableListOf<String>()
        val imgLines = mutableListOf<String>()
        val codecsArr = JSONArray()

        val featureNames = listOf(
            "adaptive-playback", "low-latency", "hdr-editing", "hlg-editing",
            "can-swap-width-height", "dynamic-color-aspects", "encoding-statistics",
            "tunneled-playback", "secure-playback"
        )

        for (info in list.codecInfos) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && info.isAlias) continue
            val isHw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                info.isHardwareAccelerated
            } else {
                !info.name.startsWith("OMX.google.", true) && !info.name.startsWith("c2.android.", true)
            }
            val isSwOnly = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) info.isSoftwareOnly else !isHw
            val isVendor = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) info.isVendor else isHw
            val role = if (info.isEncoder) "ENCODER" else "DECODER"

            for (mime in info.supportedTypes) {
                val caps = try { info.getCapabilitiesForType(mime) } catch (_: Throwable) { null } ?: continue
                val maxInst = try { caps.maxSupportedInstances } catch (_: Throwable) { 0 }
                val feats = featureNames.filter {
                    try { caps.isFeatureSupported(it) } catch (_: Throwable) { false }
                }
                val has10Bit = caps.colorFormats.any {
                    it == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUVP010 ||
                        it == 0x36 || it == 0x7f000010 || it == 0x7f422088
                } || caps.profileLevels.any {
                    it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 ||
                        it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 ||
                        it.profile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh10 ||
                        it.profile == MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10
                }

                val modes = mutableListOf<String>()
                if (info.isEncoder) {
                    val ec = caps.encoderCapabilities
                    if (ec != null) {
                        if (ec.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)) modes.add("VBR")
                        if (ec.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)) modes.add("CBR")
                        if (ec.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CQ)) modes.add("CQ")
                    }
                }

                val sb = StringBuilder()
                sb.append("$mime (${info.name}) [$role]\n")
                sb.append("  Hardware Accel : $isHw | Software-Only: $isSwOnly | Vendor: $isVendor")
                if (maxInst > 0) sb.append(" | Max Instances: $maxInst")
                sb.append("\n")

                val itemJson = JSONObject()
                    .put("name", info.name)
                    .put("mime", mime)
                    .put("role", role)
                    .put("hardwareAccelerated", isHw)
                    .put("softwareOnly", isSwOnly)
                    .put("vendor", isVendor)
                    .put("maxInstances", maxInst)
                    .put("supports10Bit", has10Bit)

                val vc = caps.videoCapabilities
                if (vc != null) {
                    val w = vc.supportedWidths
                    val h = vc.supportedHeights
                    val br = vc.bitrateRange
                    val fps = vc.supportedFrameRates
                    val resStr = "${w.lower}x${h.lower} .. ${w.upper}x${h.upper}"
                    val brStr = "${fmtBitrate(br.lower)} .. ${fmtBitrate(br.upper)}"
                    val fpsStr = "${fps.lower} .. ${fps.upper} fps"
                    sb.append("  Resolution     : $resStr (align ${vc.widthAlignment}x${vc.heightAlignment})\n")
                    sb.append("  Bitrate Range  : $brStr | Frame Rates: $fpsStr\n")
                    if (has10Bit) sb.append("  10-Bit / HDR   : Supported (Main10 / P010)\n")
                    try {
                        val r1080 = vc.getAchievableFrameRatesFor(1920, 1080)
                        val r4k = if (w.upper >= 3840 && h.upper >= 2160) vc.getAchievableFrameRatesFor(3840, 2160) else null
                        if (r1080 != null || r4k != null) {
                            sb.append("  Measured FPS   : ")
                            if (r1080 != null) sb.append("1080p=${r1080.lower.toInt()}-${r1080.upper.toInt()} fps")
                            if (r1080 != null && r4k != null) sb.append(" | ")
                            if (r4k != null) sb.append("4K=${r4k.lower.toInt()}-${r4k.upper.toInt()} fps")
                            sb.append("\n")
                        }
                    } catch (_: Throwable) {}
                    itemJson.put("resolution", resStr).put("bitrate", brStr).put("fps", fpsStr)
                }

                val ac = caps.audioCapabilities
                if (ac != null) {
                    val br = ac.bitrateRange
                    sb.append("  Audio Channels : 1..${ac.maxInputChannelCount} | Bitrate: ${fmtBitrate(br.lower)} .. ${fmtBitrate(br.upper)}\n")
                    itemJson.put("maxChannels", ac.maxInputChannelCount)
                }

                if (modes.isNotEmpty()) {
                    sb.append("  Bitrate Modes  : ${modes.joinToString(", ")}\n")
                    itemJson.put("bitrateModes", JSONArray(modes))
                }
                if (feats.isNotEmpty()) {
                    sb.append("  Features       : ${feats.joinToString(", ")}\n")
                    itemJson.put("features", JSONArray(feats))
                }
                codecsArr.put(itemJson)

                val entry = sb.toString()
                when {
                    mime.startsWith("image/", true) -> imgLines.add(entry)
                    mime.startsWith("audio/", true) -> audioLines.add(entry)
                    mime.startsWith("video/", true) && isHw && !info.isEncoder -> hwVidDec.add(entry)
                    mime.startsWith("video/", true) && isHw && info.isEncoder -> hwVidEnc.add(entry)
                    else -> swVid.add(entry)
                }
            }
        }

        val report = StringBuilder()
        report.append("============================================================\n")
        report.append("CONVERSION VAULT — DEEP HARDWARE CODEC INSPECTOR REPORT\n")
        report.append("============================================================\n")
        report.append("Device Model : ${tel.optString("model", Build.MODEL)}\n")
        report.append("SoC / Board  : ${tel.optString("soc", Build.HARDWARE)} (${Build.BOARD} / ${Build.DEVICE})\n")
        report.append("Android OS   : Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}) · ${tel.optString("abi", "arm64-v8a")}\n")
        report.append("CPU Clusters : ${tel.optString("cpuSummary", "")}\n")
        report.append("RAM / Free   : ${tel.optString("totalRam", "")} (${tel.optString("availRam", "")} avail)\n")
        report.append("Summary      : ${hwVidDec.size} HW Video Decoders | ${hwVidEnc.size} HW Video Encoders | ${swVid.size} SW Video | ${audioLines.size} Audio | ${imgLines.size} Image\n\n")

        report.append("--- 1. HARDWARE VIDEO DECODERS (${hwVidDec.size}) ---\n\n")
        if (hwVidDec.isEmpty()) report.append("None detected.\n\n") else hwVidDec.forEach { report.append(it).append("\n") }

        report.append("--- 2. HARDWARE VIDEO ENCODERS (${hwVidEnc.size}) ---\n\n")
        if (hwVidEnc.isEmpty()) report.append("None detected.\n\n") else hwVidEnc.forEach { report.append(it).append("\n") }

        if (imgLines.isNotEmpty()) {
            report.append("--- 3. IMAGE / HEIF CODECS (${imgLines.size}) ---\n\n")
            imgLines.forEach { report.append(it).append("\n") }
        }

        report.append("--- 4. SOFTWARE VIDEO CODECS (${swVid.size}) ---\n\n")
        if (swVid.isEmpty()) report.append("None detected.\n\n") else swVid.forEach { report.append(it).append("\n") }

        report.append("--- 5. AUDIO CODECS (${audioLines.size}) ---\n\n")
        if (audioLines.isEmpty()) report.append("None detected.\n\n") else audioLines.forEach { report.append(it).append("\n") }

        return JSONObject()
            .put("ok", true)
            .put("summary", JSONObject()
                .put("hwVideoDecoders", hwVidDec.size)
                .put("hwVideoEncoders", hwVidEnc.size)
                .put("swVideoCodecs", swVid.size)
                .put("audioCodecs", audioLines.size)
                .put("imageCodecs", imgLines.size)
                .put("totalCodecs", codecsArr.length())
            )
            .put("reportText", report.toString())
            .put("codecs", codecsArr)
    }

}
