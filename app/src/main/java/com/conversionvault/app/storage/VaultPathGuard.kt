package com.conversionvault.app.storage

import java.io.File
import java.util.Locale

/**
 * Centralized, stateless file-path and filename safety guard shared across Conversion Vault.
 *
 * Consolidates path-traversal sanitization, FFmpeg path escaping, canonical same-file overwrite
 * detection, and directory containment checks into one unit-tested module.
 */
object VaultPathGuard {

    private val BAD_FILENAME_CHARS = Regex("""[/\\:*?"<>|\r\n]+""")
    private val NON_ALNUM_REGEX = Regex("""[^a-zA-Z0-9]""")

    /**
     * Escapes backslashes and double quotes for safe embedding inside FFmpeg double-quoted paths.
     */
    fun escapeFfmpegQuotedPath(path: String): String =
        path.replace("\\", "\\\\").replace("\"", "\\\"")

    /**
     * Sanitizes a user-supplied output base filename against null bytes, path separators,
     * `..` traversal, and leading/trailing dots, falling back cleanly if blank.
     */
    fun sanitizeOutputBaseName(raw: String, fallback: String): String {
        val clean = raw
            .replace('\u0000', '_')
            .replace(BAD_FILENAME_CHARS, "_")
            .replace("..", "_")
            .trim()
            .trim('.')
        if (clean.isNotBlank()) return clean.take(180)
        val fb = fallback
            .replace('\u0000', '_')
            .replace(BAD_FILENAME_CHARS, "_")
            .replace("..", "_")
            .trim()
            .trim('.')
        return fb.ifBlank { "output" }.take(180)
    }

    /**
     * Sanitizes an output file extension to lowercase ASCII alphanumerics (max 8 chars).
     */
    fun sanitizeOutputExt(raw: String, fallback: String): String {
        val clean = raw.trim().trimStart('.').replace(NON_ALNUM_REGEX, "").lowercase(Locale.US).take(8)
        if (clean.isNotBlank()) return clean
        val fb = fallback.trim().trimStart('.').replace(NON_ALNUM_REGEX, "").lowercase(Locale.US).take(8)
        return fb.ifBlank { "mp4" }
    }

    /**
     * Sanitizes an optional relative subfolder bucket name so it cannot escape its parent module directory.
     */
    fun sanitizeSubBucket(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val segments = raw.replace('\\', '/').split('/')
            .map { seg ->
                seg.replace('\u0000', '_')
                    .replace(BAD_FILENAME_CHARS, "_")
                    .replace("..", "_")
                    .trim()
                    .trim('.')
            }
            .filter { it.isNotBlank() }
        if (segments.isEmpty()) return null
        return segments.joinToString(File.separator)
    }

    /**
     * Returns true when [a] and [b] point to the same file on disk (resolving symlinks/canonical paths
     * when available and falling back to [File.getAbsolutePath]).
     */
    fun isSameFilePath(a: File, b: File): Boolean =
        runCatching { a.canonicalPath == b.canonicalPath }
            .getOrDefault(a.absolutePath == b.absolutePath)

    /**
     * Returns true when [child] resides inside [parent] after canonical path resolution.
     */
    fun isInsideDirectory(child: File, parent: File): Boolean = runCatching {
        val parentCanon = parent.canonicalPath.trimEnd(File.separatorChar) + File.separatorChar
        val childCanon = child.canonicalPath
        childCanon.startsWith(parentCanon) || childCanon == parent.canonicalPath
    }.getOrDefault(false)

    private val CRF_VALUE_REGEX = Regex("""-crf\s+(\d+(?:\.\d+)?)""")
    private val ALL_I_REGEX = Regex("""(?<![\w-])-g\s+1(?![\d])""")

    const val MIN_STORAGE_HEADROOM_BYTES: Long = 50L * 1024L * 1024L
    const val EXTRA_STORAGE_BUFFER_BYTES: Long = 32L * 1024L * 1024L

    /**
     * Computes safe required free storage bytes before starting a conversion job.
     * Accounts for stream copy/lossless, high-bitrate (All-I, low CRF <= 15, 10-bit/4:2:2),
     * 2-pass video stabilization temporary files, and 2-pass target compression overhead.
     */
    fun estimateRequiredStorageBytes(
        inputBytes: Long,
        commandArgs: String,
        estimatedOutputBytes: Long = 0L
    ): Long {
        val args = commandArgs.lowercase(Locale.US)
        val safeIn = inputBytes.coerceAtLeast(0L)
        val safeEstOut = estimatedOutputBytes.coerceAtLeast(0L)

        val crfVal = CRF_VALUE_REGEX.find(args)?.groupValues?.getOrNull(1)?.toDoubleOrNull()
        val isCopyOrLossless = args.contains("-c copy") ||
            args.contains("-c:v copy") ||
            args.contains("lossless") ||
            (crfVal != null && crfVal <= 0.0)
        val isHighBitrate = ALL_I_REGEX.containsMatchIn(args) ||
            args.contains("yuv422p") ||
            args.contains("10le") ||
            (crfVal != null && crfVal > 0.0 && crfVal <= 15.0)
        val isTwoPassStab = args.contains("vidstabdetect") || args.contains("vidstabtransform")
        val isTwoPassEncode = args.contains("-pass 1") || args.contains("two_pass")

        var required = when {
            safeEstOut > 0L -> safeEstOut + EXTRA_STORAGE_BUFFER_BYTES
            safeIn <= 0L -> MIN_STORAGE_HEADROOM_BYTES
            isCopyOrLossless -> safeIn + EXTRA_STORAGE_BUFFER_BYTES
            isHighBitrate -> (safeIn * 115L) / 100L + EXTRA_STORAGE_BUFFER_BYTES
            else -> minOf((safeIn * 45L) / 100L + EXTRA_STORAGE_BUFFER_BYTES, safeIn + EXTRA_STORAGE_BUFFER_BYTES)
        }

        if (isTwoPassStab) {
            required += maxOf(safeIn, MIN_STORAGE_HEADROOM_BYTES)
        }
        if (isTwoPassEncode) {
            required += EXTRA_STORAGE_BUFFER_BYTES
        }
        return maxOf(MIN_STORAGE_HEADROOM_BYTES, required)
    }

    /**
     * Rewrites the final output path inside an FFmpeg argument string to a temporary output path
     * inside Logs/temp_output while leaving earlier input arguments untouched.
     */
    fun rewriteArgsForTempOutput(
        commandArgs: String,
        finalOutputPath: String,
        tempOutputPath: String
    ): String {
        if (commandArgs.isBlank() || finalOutputPath.isBlank() || tempOutputPath.isBlank()) return commandArgs
        if (finalOutputPath == tempOutputPath) return commandArgs
        val escapedFinal = "\"${escapeFfmpegQuotedPath(finalOutputPath)}\""
        val escapedTmp = "\"${escapeFfmpegQuotedPath(tempOutputPath)}\""
        val idxQuoted = commandArgs.lastIndexOf(escapedFinal)
        if (idxQuoted >= 0) {
            return commandArgs.substring(0, idxQuoted) + escapedTmp + commandArgs.substring(idxQuoted + escapedFinal.length)
        }
        val idxRaw = commandArgs.lastIndexOf(finalOutputPath)
        if (idxRaw >= 0) {
            return commandArgs.substring(0, idxRaw) + tempOutputPath + commandArgs.substring(idxRaw + finalOutputPath.length)
        }
        return commandArgs
    }

    /**
     * Returns true when the queue should auto-pause cleanly between files due to low battery.
     */
    fun shouldPauseForLowBattery(
        batteryPct: Int,
        isCharging: Boolean,
        guardEnabled: Boolean,
        thresholdPct: Int = 15
    ): Boolean = guardEnabled && !isCharging && batteryPct in 1..thresholdPct
}
