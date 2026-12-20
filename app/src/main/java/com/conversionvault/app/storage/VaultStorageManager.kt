package com.conversionvault.app.storage

import android.content.ContentUris
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

object VaultStorageManager {

    const val DEFAULT_ROOT_NAME = "ConversionVault"

    val MODULE_SUBFOLDERS = listOf(
        "01_Media_Engine",
        "02_Color_Lab_Exports",
        "03_Metadata_Modifier",
        "04_Media_Analysis_Reports",
        "05_Recovered_Files",
        "06_Target_Compressor",
        "07_Sample_Test_Clips",
        "08_Saved_Presets",
        "09_Color_LUTs_and_Grades",
        "10_Saved_Workflows",
        "11_Custom_Modules",
        "12_Vault_Backups",
        "13_Terminal_Commands",
        "14_Engine_Logs",
        "15_Hardware_Details"
    )

    private val FIXED_CHILD_SUBFOLDERS = mapOf(
        "03_Metadata_Modifier" to listOf("Extracted_Metadata")
    )

    private val MODULE_ALIAS_MAP = mapOf(
        "Media Engine Conversion" to "01_Media_Engine",
        "Vault_Core" to "01_Media_Engine",
        "Master Vault Conversion" to "01_Media_Engine",
        "Conversions" to "01_Media_Engine",
        "01_Conversions" to "01_Media_Engine",
        "01_Media_Engine" to "01_Media_Engine",
        "Color_Lab" to "02_Color_Lab_Exports",
        "Color Lab" to "02_Color_Lab_Exports",
        "02_Color_Lab" to "02_Color_Lab_Exports",
        "02_Color_Lab_Exports" to "02_Color_Lab_Exports",
        "Metadata_Modifier" to "03_Metadata_Modifier",
        "03_Metadata_Modifier" to "03_Metadata_Modifier",
        "Reports" to "04_Media_Analysis_Reports",
        "04_Reports" to "04_Media_Analysis_Reports",
        "04_Media_Analysis_Reports" to "04_Media_Analysis_Reports",
        "Integrity_Repair" to "05_Recovered_Files",
        "Integrity" to "05_Recovered_Files",
        "05_Integrity" to "05_Recovered_Files",
        "Recovered_Files" to "05_Recovered_Files",
        "Repaired_Files" to "05_Recovered_Files",
        "05_Recovered_Files" to "05_Recovered_Files",
        "Target_Compressor" to "06_Target_Compressor",
        "06_Target_Compressor" to "06_Target_Compressor",
        "Samples" to "07_Sample_Test_Clips",
        "07_Samples" to "07_Sample_Test_Clips",
        "07_Sample_Test_Clips" to "07_Sample_Test_Clips",
        "Presets" to "08_Saved_Presets",
        "08_Presets" to "08_Saved_Presets",
        "08_Saved_Presets" to "08_Saved_Presets",
        "LUTs" to "09_Color_LUTs_and_Grades",
        "09_LUTs" to "09_Color_LUTs_and_Grades",
        "09_Color_LUTs_and_Grades" to "09_Color_LUTs_and_Grades",
        "Workflows" to "10_Saved_Workflows",
        "10_Workflows" to "10_Saved_Workflows",
        "10_Saved_Workflows" to "10_Saved_Workflows",
        "Custom_Modules" to "11_Custom_Modules",
        "11_Custom_Modules" to "11_Custom_Modules",
        "Backups" to "12_Vault_Backups",
        "12_Backups" to "12_Vault_Backups",
        "12_Vault_Backups" to "12_Vault_Backups",
        "SH_Scripts" to "13_Terminal_Commands",
        "13_SH_Scripts" to "13_Terminal_Commands",
        "Terminal_Commands" to "13_Terminal_Commands",
        "13_Terminal_Commands" to "13_Terminal_Commands",
        "Logs" to "14_Engine_Logs",
        "14_Logs" to "14_Engine_Logs",
        "14_Engine_Logs" to "14_Engine_Logs",
        "Hardware_Details" to "15_Hardware_Details",
        "Hardware_Reports" to "15_Hardware_Details",
        "Hardware_Encode" to "15_Hardware_Details",
        "Hardware" to "15_Hardware_Details",
        "15_Hardware" to "15_Hardware_Details",
        "15_Hardware_Details" to "15_Hardware_Details"
    )

    fun hasExternalStoragePermission(): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Environment.isExternalStorageManager()
            } else {
                true
            }
        } catch (_: Throwable) {
            false
        }
    }

    @Suppress("DEPRECATION")
    private fun getAppVersionCode(context: Context): Long {
        return try {
            val pi = context.packageManager.getPackageInfo(context.packageName, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pi.longVersionCode else pi.versionCode.toLong()
        } catch (_: Throwable) {
            0L
        }
    }

    private fun isDirectoryCompletelyEmpty(dir: File): Boolean {
        if (!dir.exists() || !dir.isDirectory) return false
        val children = dir.listFiles() ?: return false
        for (child in children) {
            if (child.isFile) return false
            if (child.isDirectory && !isDirectoryCompletelyEmpty(child)) return false
        }
        return true
    }

    private fun deleteEmptyDirTree(dir: File) {
        try {
            if (!dir.exists() || !dir.isDirectory) return
            dir.listFiles()?.forEach { child ->
                if (child.isDirectory) deleteEmptyDirTree(child)
            }
            if (dir.listFiles()?.isEmpty() == true) {
                dir.delete()
            }
        } catch (_: Throwable) {}
    }

    private fun mergeDirectorySafely(srcDir: File, dstDir: File) {
        try {
            if (!dstDir.exists()) dstDir.mkdirs()
            val children = srcDir.listFiles() ?: return
            for (child in children) {
                if (child.isDirectory) {
                    val subDst = File(dstDir, child.name)
                    if (!subDst.exists()) {
                        if (!child.renameTo(subDst)) {
                            mergeDirectorySafely(child, subDst)
                        }
                    } else {
                        mergeDirectorySafely(child, subDst)
                    }
                } else if (child.isFile) {
                    val base = child.nameWithoutExtension
                    val ext = child.extension
                    val targetFile = resolveNonConflictingFile(dstDir, base, ext)
                    if (!child.renameTo(targetFile)) {
                        try {
                            child.copyTo(targetFile, overwrite = false)
                            if (targetFile.exists() && targetFile.length() == child.length()) {
                                child.delete()
                            }
                        } catch (_: Throwable) {}
                    }
                }
            }
            if (isDirectoryCompletelyEmpty(srcDir)) {
                deleteEmptyDirTree(srcDir)
            }
        } catch (_: Throwable) {}
    }

    private fun resolveCanonicalTargetForExisting(folderName: String): String? {
        if (MODULE_SUBFOLDERS.contains(folderName)) return folderName
        MODULE_ALIAS_MAP[folderName]?.let { return it }
        // Also match renamed numbered prefixes (e.g. "09_Samples" -> strip "09_" -> "Samples" -> "07_Sample_Test_Clips")
        val stripped = folderName.replaceFirst(Regex("^\\d+_"), "")
        if (stripped != folderName) {
            MODULE_ALIAS_MAP[stripped]?.let { return it }
        }
        return null
    }

    fun getRootDir(context: Context, customRootPath: String? = null): File {
        val savedRoot = context.getSharedPreferences("vault_settings", Context.MODE_PRIVATE)
            .getString("default_vault_folder", null)
        val chosen = customRootPath?.takeIf { it.isNotBlank() } ?: savedRoot?.takeIf { it.isNotBlank() }
        val preferred = if (chosen != null) {
            File(chosen)
        } else {
            File(Environment.getExternalStorageDirectory(), DEFAULT_ROOT_NAME)
        }
        try {
            if (!preferred.exists()) preferred.mkdirs()
            if (preferred.exists() && preferred.canWrite()) return preferred
        } catch (_: Throwable) {}
        val fallback = File(context.getExternalFilesDir(null) ?: context.filesDir, DEFAULT_ROOT_NAME)
        if (!fallback.exists()) fallback.mkdirs()
        return fallback
    }

    fun ensureVaultFolders(context: Context, customRootPath: String? = null): File {
        val root = getRootDir(context, customRootPath)
        try {
            if (!root.exists()) root.mkdirs()
        } catch (_: Throwable) {}
        return root
    }

    /**
     * Safely initializes the full ConversionVault folder tree on install/update:
     * 1. Renames or merges any older/renamed module folders into their current canonical names.
     * 2. Creates all 15 canonical module folders (plus fixed sub-folders) up front.
     * 3. Removes any completely empty non-Vault folders inside ConversionVault (never touches non-empty folders).
     * Pure Java File I/O only — zero shell commands, safe to run on a background thread.
     */
    @Synchronized
    fun syncVaultFolderTree(context: Context, customRootPath: String? = null): File? {
        if (customRootPath.isNullOrBlank() && !hasExternalStoragePermission()) {
            return null
        }
        val root = getRootDir(context, customRootPath)
        try {
            if (!root.exists()) root.mkdirs()
            if (!root.exists() || !root.canWrite()) return root

            val canonicalSet = MODULE_SUBFOLDERS.toSet()

            // Step 1: Migrate/rename any legacy or previously named module folders to current canonical names
            root.listFiles()?.forEach { child ->
                try {
                    if (!child.isDirectory) return@forEach
                    val name = child.name
                    if (canonicalSet.contains(name)) return@forEach
                    val targetName = resolveCanonicalTargetForExisting(name) ?: return@forEach
                    val targetDir = File(root, targetName)
                    if (!targetDir.exists()) {
                        if (!child.renameTo(targetDir)) {
                            mergeDirectorySafely(child, targetDir)
                        }
                    } else {
                        mergeDirectorySafely(child, targetDir)
                    }
                } catch (_: Throwable) {}
            }

            // Step 2: Create the full canonical folder tree up front
            MODULE_SUBFOLDERS.forEach { folder ->
                try {
                    val dir = File(root, folder)
                    if (!dir.exists()) dir.mkdirs()
                    FIXED_CHILD_SUBFOLDERS[folder]?.forEach { sub ->
                        val subDir = File(dir, sub)
                        if (!subDir.exists()) subDir.mkdirs()
                    }
                } catch (_: Throwable) {}
            }

            // Step 3: Delete any completely empty folders inside ConversionVault that are NOT in the canonical categories
            root.listFiles()?.forEach { child ->
                try {
                    if (child.isDirectory && !canonicalSet.contains(child.name) && isDirectoryCompletelyEmpty(child)) {
                        deleteEmptyDirTree(child)
                    }
                } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {}
        return root
    }

    fun syncVaultFolderTreeIfNeeded(context: Context, force: Boolean = false) {
        try {
            if (!hasExternalStoragePermission()) return
            val prefs = context.getSharedPreferences("vault_settings", Context.MODE_PRIVATE)
            val curVer = getAppVersionCode(context)
            val lastVer = prefs.getLong("last_folder_tree_sync_ver", -1L)
            val root = getRootDir(context)
            val anyMissing = MODULE_SUBFOLDERS.any { !File(root, it).exists() }
            if (force || lastVer != curVer || anyMissing) {
                syncVaultFolderTree(context)
                prefs.edit().putLong("last_folder_tree_sync_ver", curVer).apply()
            }
        } catch (_: Throwable) {}
    }

    fun getModuleDir(context: Context, moduleName: String, subBucket: String? = null): File {
        val root = ensureVaultFolders(context)
        val safeModule = MODULE_ALIAS_MAP[moduleName] ?: if (MODULE_SUBFOLDERS.contains(moduleName)) moduleName else "01_Media_Engine"
        val modDir = File(root, safeModule)
        val safeBucket = VaultPathGuard.sanitizeSubBucket(subBucket)
        val target = if (safeBucket != null) File(modDir, safeBucket) else modDir
        if (!target.exists()) target.mkdirs()
        return target
    }

    /**
     * Enforces universal _1, _2, _3 auto-suffixing across all modules so no existing file is ever overwritten.
     */
    fun resolveNextNumberedSubfolder(baseDir: File): String {
        var idx = 1
        while (File(baseDir, String.format(java.util.Locale.US, "Batch_Conversion_%02d", idx)).exists() && idx < 999) {
            idx++
        }
        return String.format(java.util.Locale.US, "Batch_Conversion_%02d", idx)
    }

    fun resolveNonConflictingFile(dir: File, baseName: String, extension: String): File {
        if (!dir.exists()) dir.mkdirs()
        val cleanExt = extension.trimStart('.').replace(Regex("[^a-zA-Z0-9]"), "").take(12)
        var cleanBase = baseName
            .replace(Regex("[\\u0000-\\u001F\\\\/:*?\"<>|]"), "_")
            .replace("..", "_")
            .trim()
            .trim('.')
            .ifBlank { "output" }
        while (cleanBase.toByteArray(Charsets.UTF_8).size > 210 && cleanBase.length > 1) {
            cleanBase = cleanBase.dropLast(1)
        }
        var candidate = if (cleanExt.isNotEmpty()) File(dir, "$cleanBase.$cleanExt") else File(dir, cleanBase)
        var counter = 1
        while (candidate.exists()) {
            val suffixed = "${cleanBase}_$counter"
            candidate = if (cleanExt.isNotEmpty()) File(dir, "$suffixed.$cleanExt") else File(dir, suffixed)
            counter++
        }
        return candidate
    }

    fun resolveTreeDirPath(uri: Uri): String? {
        return try {
            val treeId = DocumentsContract.getTreeDocumentId(uri) ?: return null
            if ("com.android.externalstorage.documents" == uri.authority) {
                val split = treeId.split(":", limit = 2)
                if (split.size >= 2) {
                    val sub = split[1].trimStart('/')
                    if ("primary".equals(split[0], ignoreCase = true)) {
                        val root = Environment.getExternalStorageDirectory().absolutePath.trimEnd('/')
                        return if (sub.isEmpty()) root else "$root/$sub"
                    } else {
                        return if (sub.isEmpty()) "/storage/${split[0]}" else "/storage/${split[0]}/$sub"
                    }
                }
            }
            null
        } catch (_: Throwable) { null }
    }

    private fun queryRealPathFromMediaStore(
        context: Context,
        contentUri: Uri,
        selection: String? = null,
        selectionArgs: Array<String>? = null
    ): String? {
        val cols = mutableListOf(MediaStore.MediaColumns.DATA, MediaStore.MediaColumns.DISPLAY_NAME)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            cols.add(MediaStore.MediaColumns.RELATIVE_PATH)
        }
        try {
            context.contentResolver.query(contentUri, cols.toTypedArray(), selection, selectionArgs, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val dataIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
                    if (dataIdx >= 0) {
                        val p = cursor.getString(dataIdx)
                        if (!p.isNullOrBlank() && File(p).exists()) return p
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val relIdx = cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
                        val nameIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                        val rel = if (relIdx >= 0) cursor.getString(relIdx) else null
                        val name = if (nameIdx >= 0) cursor.getString(nameIdx) else null
                        if (!rel.isNullOrBlank() && !name.isNullOrBlank()) {
                            val candidate = File(Environment.getExternalStorageDirectory(), "${rel.trimEnd('/')}/$name")
                            if (candidate.exists()) return candidate.absolutePath
                        }
                    }
                }
            }
        } catch (_: Throwable) {}
        return null
    }

    fun resolveInputPath(context: Context, uriOrPath: String): String {
        if (!uriOrPath.startsWith("content://") && !uriOrPath.startsWith("file://")) {
            return uriOrPath
        }
        val uri = Uri.parse(uriOrPath)
        if (uri.scheme == "file") {
            return uri.path ?: uriOrPath
        }

        // 1. DocumentsContract URIs (Internal Storage, Recent, Photos, Videos, Audios, Downloads)
        if (DocumentsContract.isDocumentUri(context, uri)) {
            val docId = DocumentsContract.getDocumentId(uri)
            when (uri.authority) {
                "com.android.externalstorage.documents" -> {
                    val split = docId.split(":", limit = 2)
                    if (split.size >= 2) {
                        val direct = if ("primary".equals(split[0], ignoreCase = true)) {
                            File(Environment.getExternalStorageDirectory(), split[1])
                        } else {
                            File("/storage/${split[0]}/${split[1]}")
                        }
                        if (direct.exists()) return direct.absolutePath
                    }
                }
                "com.android.providers.media.documents" -> {
                    val split = docId.split(":")
                    if (split.size >= 2) {
                        val type = split[0].lowercase()
                        val mediaId = split[1]
                        val mediaUri = when (type) {
                            "image" -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                            "video" -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                            "audio" -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
                            else -> MediaStore.Files.getContentUri("external")
                        }
                        queryRealPathFromMediaStore(
                            context,
                            mediaUri,
                            "${MediaStore.MediaColumns._ID} = ?",
                            arrayOf(mediaId)
                        )?.let { return it }
                    }
                }
                "com.android.providers.downloads.documents" -> {
                    if (docId.startsWith("raw:")) {
                        val rawPath = docId.removePrefix("raw:")
                        if (File(rawPath).exists()) return rawPath
                    }
                    val numId = docId.removePrefix("msf:").toLongOrNull()
                    if (numId != null) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            queryRealPathFromMediaStore(
                                context,
                                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                                "${MediaStore.MediaColumns._ID} = ?",
                                arrayOf(numId.toString())
                            )?.let { return it }
                        }
                        queryRealPathFromMediaStore(
                            context,
                            MediaStore.Files.getContentUri("external"),
                            "${MediaStore.MediaColumns._ID} = ?",
                            arrayOf(numId.toString())
                        )?.let { return it }
                        try {
                            val dlUri = ContentUris.withAppendedId(Uri.parse("content://downloads/public_downloads"), numId)
                            queryRealPathFromMediaStore(context, dlUri)?.let { return it }
                        } catch (_: Throwable) {}
                    }
                }
            }
        }

        // 2. Direct MediaStore / File-provider _data or RELATIVE_PATH lookup
        queryRealPathFromMediaStore(context, uri)?.let { return it }

        // 3. Google Files / third-party provider URI: match exact DISPLAY_NAME + SIZE in MediaStore.Files
        var displayName = "media_file"
        var fileSize = -1L
        try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val nIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sIdx = c.getColumnIndex(OpenableColumns.SIZE)
                    if (nIdx >= 0) displayName = c.getString(nIdx) ?: displayName
                    if (sIdx >= 0 && !c.isNull(sIdx)) fileSize = c.getLong(sIdx)
                }
            }
        } catch (_: Throwable) {}

        if (displayName != "media_file" && fileSize > 0L) {
            // Only accept MediaStore name+size match if it is uniquely 1 file on disk (prevents resolving wrong copy)
            try {
                val matches = mutableListOf<String>()
                context.contentResolver.query(
                    MediaStore.Files.getContentUri("external"),
                    arrayOf(MediaStore.MediaColumns.DATA),
                    "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.SIZE} = ?",
                    arrayOf(displayName, fileSize.toString()),
                    null
                )?.use { c ->
                    val dataIdx = c.getColumnIndex(MediaStore.MediaColumns.DATA)
                    while (c.moveToNext() && matches.size < 2) {
                        val p = if (dataIdx >= 0) c.getString(dataIdx) else null
                        if (!p.isNullOrBlank() && File(p).exists()) matches.add(p)
                    }
                }
                if (matches.size == 1) return matches[0]
            } catch (_: Throwable) {}
        }

        // 4. Fallback: copy cloud/virtual-only stream to app cache staging file
        val finalName = if (displayName == "media_file") getFileNameFromUri(context, uri) else displayName
        val cacheDir = File(context.cacheDir, "staged_inputs").apply { mkdirs() }
        val stagedFile = resolveNonConflictingFile(
            cacheDir,
            File(finalName).nameWithoutExtension,
            File(finalName).extension
        )
        try {
            val stream = context.contentResolver.openInputStream(uri)
            if (stream != null) {
                stream.use { input ->
                    FileOutputStream(stagedFile).use { output ->
                        input.copyTo(output)
                    }
                }
                if (stagedFile.exists() && stagedFile.length() > 0L) {
                    return stagedFile.absolutePath
                }
            }
            if (stagedFile.exists()) stagedFile.delete()
        } catch (_: Throwable) {
            try { if (stagedFile.exists()) stagedFile.delete() } catch (_: Throwable) {}
        }
        return uriOrPath
    }

    fun getFileNameFromUri(context: Context, uri: Uri): String {
        var name = "media_file"
        try {
            context.contentResolver.query(uri, null, null, null, null)?.use { c: Cursor ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) name = c.getString(idx) ?: name
                }
            }
        } catch (_: Exception) {}
        return name
    }

    fun pruneStagedInputsCache(context: Context, maxBytes: Long = 512L * 1024L * 1024L, maxAgeMs: Long = 24L * 3600L * 1000L): Int {
        var deleted = 0
        try {
            val dir = File(context.cacheDir, "staged_inputs")
            if (!dir.exists() || !dir.isDirectory) return 0
            val now = System.currentTimeMillis()
            val files = dir.listFiles()?.filter { it.isFile }?.sortedBy { it.lastModified() }?.toMutableList() ?: return 0
            var totalBytes = files.sumOf { it.length() }
            val iter = files.iterator()
            while (iter.hasNext()) {
                val f = iter.next()
                if ((now - f.lastModified() > maxAgeMs) || totalBytes > maxBytes) {
                    val len = f.length()
                    if (f.delete()) {
                        totalBytes = (totalBytes - len).coerceAtLeast(0L)
                        deleted++
                        iter.remove()
                    }
                }
            }
        } catch (_: Throwable) {}
        return deleted
    }

    /**
     * Returns the dedicated temporary output directory inside the Logs module folder
     * (`14_Engine_Logs/temp_output`) with a `.nomedia` marker so Android Gallery never indexes partial files.
     */
    fun getLogsTempOutputDir(context: Context): File {
        val logsDir = getModuleDir(context, "Logs")
        val tmpDir = File(logsDir, "temp_output")
        if (!tmpDir.exists()) tmpDir.mkdirs()
        try {
            val nm = File(tmpDir, ".nomedia")
            if (!nm.exists()) nm.createNewFile()
        } catch (_: Throwable) {}
        return tmpDir
    }

    /**
     * Removes orphaned temporary conversion outputs (`cv_tmp_*`) inside `14_Engine_Logs/temp_output`.
     */
    fun cleanupLogsTempOutputs(context: Context, minAgeMs: Long = 0L): Int {
        var removed = 0
        try {
            val dir = getLogsTempOutputDir(context)
            val now = System.currentTimeMillis()
            dir.listFiles()?.forEach { f ->
                if (f.isFile && f.name.startsWith("cv_tmp_")) {
                    if (minAgeMs <= 0L || (now - f.lastModified()) >= minAgeMs) {
                        if (f.delete()) removed++
                    }
                }
            }
        } catch (_: Throwable) {}
        return removed
    }

    fun cleanupExpiredSamples(context: Context, retentionDays: Int = 15): Int {
        if (retentionDays <= 0) return 0
        val samplesDir = getModuleDir(context, "Samples")
        val cutoffMs = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(retentionDays.toLong())
        var deletedCount = 0
        samplesDir.listFiles()?.forEach { file ->
            if (file.isFile && file.lastModified() < cutoffMs) {
                if (file.delete()) deletedCount++
            }
        }
        return deletedCount
    }

    suspend fun cleanupExpiredHistoryAndLogs(context: Context, retentionDays: Int = 15): Int {
        if (retentionDays <= 0) return 0
        var removed = 0
        try {
            val cutoffMs = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(retentionDays.toLong())
            val db = com.conversionvault.app.data.VaultDatabase.getInstance(context.applicationContext)
            val expiredIds = db.jobDao().getExpiredHistoryJobIds(cutoffMs)
            if (expiredIds.isNotEmpty()) {
                val jobPresetsPrefs = context.getSharedPreferences("vault_job_presets", Context.MODE_PRIVATE)
                val editor = jobPresetsPrefs.edit()
                expiredIds.forEach { id ->
                    com.conversionvault.app.engine.ConversionComparisonStore.deleteForJob(context, id)
                    editor.remove(id).remove("cfg_$id")
                }
                editor.apply()
                db.jobDao().purgeExpiredHistoryJobs(cutoffMs)
                removed += expiredIds.size
            }
            removed += com.conversionvault.app.engine.ConversionComparisonStore.cleanupExpiredLogs(context, retentionDays)
        removed += cleanupLogsTempOutputs(context, 6L * 60L * 60L * 1000L)
        } catch (_: Throwable) {}
        return removed
    }

    fun scheduleSampleCleanup(context: Context) {
        val request = PeriodicWorkRequestBuilder<SampleCleanupWorker>(24, TimeUnit.HOURS).build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            "vault_sample_cleanup",
            ExistingPeriodicWorkPolicy.KEEP,
            request
        )
    }
}

class SampleCleanupWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val prefs = applicationContext.getSharedPreferences("vault_settings", Context.MODE_PRIVATE)
        val sampleDays = prefs.getInt("sample_retention_days", 15)
        VaultStorageManager.cleanupExpiredSamples(applicationContext, sampleDays)
        val historyDays = prefs.getInt("history_retention_days", 15)
        if (historyDays > 0) {
            VaultStorageManager.cleanupExpiredHistoryAndLogs(applicationContext, historyDays)
        }
        val presetDays = prefs.getInt("preset_retention_days", 30)
        if (presetDays > 0) {
            try {
                val db = com.conversionvault.app.data.VaultDatabase.getInstance(applicationContext)
                db.presetDao().purgeExpiredDeletedPresets(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(presetDays.toLong()))
            } catch (_: Throwable) {}
        }
        return Result.success()
    }
}
