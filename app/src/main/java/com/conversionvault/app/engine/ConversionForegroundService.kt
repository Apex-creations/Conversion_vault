package com.conversionvault.app.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.content.pm.ServiceInfo
import android.media.MediaMetadataRetriever
import android.media.MediaScannerConnection
import android.os.Build
import android.os.IBinder
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFmpegKitConfig
import com.arthenica.ffmpegkit.FFprobeKit
import com.conversionvault.app.hardware.HardwareProfiler
import com.arthenica.ffmpegkit.FFmpegSession
import com.arthenica.ffmpegkit.ReturnCode
import com.conversionvault.app.BuildConfig
import com.conversionvault.app.MainActivity
import com.conversionvault.app.data.JobEntity
import com.conversionvault.app.data.VaultDatabase
import com.conversionvault.app.storage.VaultPathGuard
import com.conversionvault.app.storage.VaultStorageManager
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class ConversionForegroundService : Service() {

    companion object {
        const val CHANNEL_SESSION_ID = "conversion_vault_session"
        const val CHANNEL_JOB_ID = "conversion_vault_engine"
        const val CHANNEL_COMPLETE_ID = "conversion_vault_complete"
        const val SESSION_NOTIFICATION_ID = 1000
        const val JOB_NOTIFICATION_ID = 1001
        const val COMPLETE_NOTIFICATION_BASE_ID = 2000

        const val ACTION_START_SESSION = "com.conversionvault.app.ACTION_START_SESSION"
        const val ACTION_START_QUEUE = "com.conversionvault.app.ACTION_START_QUEUE"
        const val ACTION_CANCEL_ACTIVE = "com.conversionvault.app.ACTION_CANCEL_ACTIVE"
        const val ACTION_PAUSE_QUEUE = "com.conversionvault.app.ACTION_PAUSE_QUEUE"
        const val ACTION_PAUSE_AFTER_CURRENT = "com.conversionvault.app.ACTION_PAUSE_AFTER_CURRENT"
        const val ACTION_CANCEL_PAUSE_AFTER_CURRENT = "com.conversionvault.app.ACTION_CANCEL_PAUSE_AFTER_CURRENT"
        const val ACTION_RESUME_QUEUE = "com.conversionvault.app.ACTION_RESUME_QUEUE"
        const val ACTION_RESUME_IGNORE_BATTERY = "com.conversionvault.app.ACTION_RESUME_IGNORE_BATTERY"
        private const val CHANNEL_COMPLETE_SILENT_ID = "cv_complete_silent"
        private const val CHANNEL_COMPLETE_VIBRATE_ID = "cv_complete_vibrate"
        private const val CHANNEL_COMPLETE_SOUND_ID = "cv_complete_sound"
        private const val CHANNEL_COMPLETE_BOTH_ID = "cv_complete_both"
        const val ACTION_EXIT_SESSION = "com.conversionvault.app.ACTION_EXIT_SESSION"
        const val ACTION_STOP_IDLE_SESSION = "com.conversionvault.app.ACTION_STOP_IDLE_SESSION"
        const val ACTION_RESTORE_NOTIFICATION = "com.conversionvault.app.ACTION_RESTORE_NOTIFICATION"
        const val ACTION_RESTORE_SESSION_NOTIFICATION = "com.conversionvault.app.ACTION_RESTORE_SESSION_NOTIFICATION"
        const val ACTION_RESTORE_JOB_NOTIFICATION = "com.conversionvault.app.ACTION_RESTORE_JOB_NOTIFICATION"
        const val ACTION_FINISH_APP = "com.conversionvault.app.ACTION_FINISH_APP"
        const val EXTRA_OPEN_ENGINE = "com.conversionvault.app.EXTRA_OPEN_ENGINE"
        const val EXTRA_OPEN_HISTORY = "com.conversionvault.app.EXTRA_OPEN_HISTORY"

        const val BROADCAST_PROGRESS = "com.conversionvault.app.BROADCAST_PROGRESS"
        const val EXTRA_EVENT_JSON = "event_json"

        @Volatile var isAppSessionActive: Boolean = false
        @Volatile var currentActiveSession: FFmpegSession? = null
        @Volatile var currentActiveJobId: String? = null
        @Volatile private var engineProcessingFlag: Boolean = false
        @Volatile private var queuePausedFlag: Boolean = false
        @Volatile private var pauseAfterCurrentFlag: Boolean = false
        fun isQueuePaused(): Boolean = queuePausedFlag
        fun isPauseAfterCurrent(): Boolean = pauseAfterCurrentFlag
        fun isEngineBusyOrPaused(): Boolean = engineProcessingFlag || queuePausedFlag
        private val jobPipelineModes = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val jobMaxPctMap = java.util.concurrent.ConcurrentHashMap<String, Int>()
        private val jobFallbackReasons = java.util.concurrent.ConcurrentHashMap<String, String>()

        fun getJobPipelineMode(jobId: String): String = jobPipelineModes[jobId] ?: ""
        fun getJobFallbackReason(jobId: String): String = jobFallbackReasons[jobId] ?: ""
        private val cancelledJobIds = java.util.Collections.synchronizedSet(mutableSetOf<String>())

        fun isJobCancelledDirect(jobId: String): Boolean = cancelledJobIds.contains(jobId)

        fun clearCancelledMark(jobId: String) {
            cancelledJobIds.remove(jobId)
        }

        fun clearJobMaxPct(jobId: String) {
            jobMaxPctMap.remove(jobId)
            jobPipelineModes.remove(jobId)
            jobFallbackReasons.remove(jobId)
        }

        fun cancelJobsDirect(jobIds: Collection<String>) {
            cancelledJobIds.addAll(jobIds)
            val curId = currentActiveJobId
            if (curId != null && jobIds.contains(curId)) {
                try { currentActiveSession?.let { FFmpegKit.cancel(it.sessionId) } } catch (_: Throwable) {}
            }
        }

        private val sessionConvCounter = java.util.concurrent.atomic.AtomicInteger(0)
        fun nextSessionConvIndex(): Int = sessionConvCounter.incrementAndGet()
        fun resetSessionConvCounter() { sessionConvCounter.set(0) }

        fun cancelAllDirect() {
            currentActiveJobId?.let { cancelledJobIds.add(it) }
            try { currentActiveSession?.let { FFmpegKit.cancel(it.sessionId) } } catch (_: Throwable) {}
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile
    private var lowBatteryOverrideSession = false
    @Volatile
    private var pausedForLowBattery = false
    private var activeSession: FFmpegSession? = null
    private var activeJobId: String? = null
    @Volatile private var activeDecoupledStabTmpFile: File? = null
    @Volatile private var activePipelineMode: String = ""
    @Volatile private var activeConvIndex: Int = 1
    @Volatile private var activeConvTotal: Int = 1
    private val completedNotifSeq = java.util.concurrent.atomic.AtomicInteger(0)
    private fun activeConvTitle(pct: Int = -1): String {
        val base = "Conversion #$activeConvIndex running"
        return if (pct >= 0) "$base · $pct%" else base
    }
    private fun completedConvTitle(): String = "Converted · Conversion #$activeConvIndex"
    private fun failedConvTitle(): String = "Failed · Conversion #$activeConvIndex"
    private fun waitingConvTitle(pct: Int = -1): String {
        val base = "Conversion #$activeConvIndex · Waiting"
        return if (pct >= 0) "$base · $pct%" else base
    }
    private fun formatActiveNotifStatus(
        pct: Int,
        fps: Float,
        speed: String,
        passLabel: String,
        isWaiting: Boolean = false,
        waitSec: Long = 0L
    ): String {
        val prefix = if (passLabel.isNotBlank()) "$passLabel · " else ""
        if (isWaiting) {
            val waitPart = if (waitSec > 0L) " (${waitSec}s)" else ""
            return "${prefix}0.0 fps · Waiting on engine$waitPart"
        }
        val fpsStr = if (fps >= 0.05f) String.format(Locale.US, "%.1f fps", fps) else "0.0 fps"
        val spdStr = if (speed.isNotBlank() && speed != "0.00x") " · $speed" else ""
        return "${prefix}$fpsStr$spdStr"
    }
    private fun fallbackConvTitle(): String = "Conversion #$activeConvIndex · Switching to SW"
    @Volatile private var activeLastFps: Float = 0f
    @Volatile private var activeLastSpeed: String = ""
    private val isProcessing = AtomicBoolean(false)
    private val queuePaused = AtomicBoolean(false)
    private val pauseAfterCurrent = AtomicBoolean(false)
    private val queueDirty = AtomicBoolean(false)
    @Volatile private var queueRunnerJob: kotlinx.coroutines.Job? = null
    @Volatile private var activeFfmpegCont: kotlinx.coroutines.CancellableContinuation<Pair<Boolean, String>>? = null
    private var lastDbTickMs = 0L

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ConversionVault::EncodeWakeLock")
        } catch (_: Throwable) {}
    }

    @Volatile private var lastJobStatusText: String = "Engine active"
    @Volatile private var lastJobActiveTitle: String? = null
    @Volatile private var lastJobProgress: Int = -1
    @Volatile private var lastJobIndeterminate: Boolean = false
    @Volatile private var lastJobIsActiveConversion: Boolean = false

    private fun startAppActiveForegroundSafe() {
        try {
            val notif = buildAppActiveNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceCompat.startForeground(
                    this,
                    SESSION_NOTIFICATION_ID,
                    notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(SESSION_NOTIFICATION_ID, notif)
            }
        } catch (_: Throwable) {}
    }

    private fun postJobNotificationSafe(
        statusText: String,
        activeTitle: String? = null,
        progress: Int = -1,
        indeterminate: Boolean = false,
        isActiveConversion: Boolean = false
    ) {
        lastJobStatusText = statusText
        lastJobActiveTitle = activeTitle
        lastJobProgress = progress
        lastJobIndeterminate = indeterminate
        lastJobIsActiveConversion = isActiveConversion
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(
                JOB_NOTIFICATION_ID,
                buildJobNotification(
                    statusText = statusText,
                    activeTitle = activeTitle,
                    progress = progress,
                    indeterminate = indeterminate,
                    isActiveConversion = isActiveConversion
                )
            )
        } catch (_: Throwable) {}
    }

    private fun cancelJobNotificationSafe() {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(JOB_NOTIFICATION_ID)
        } catch (_: Throwable) {}
    }

    private fun stopServiceCleanly() {
        isAppSessionActive = false
        engineProcessingFlag = false
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Throwable) {}
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(JOB_NOTIFICATION_ID)
            nm.cancel(SESSION_NOTIFICATION_ID)
        } catch (_: Throwable) {}
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Throwable) {}
        try { stopSelf() } catch (_: Throwable) {}
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_EXIT_SESSION -> {
                isAppSessionActive = false
                queuePaused.set(true)
                queuePausedFlag = true
                pauseAfterCurrent.set(false)
                pauseAfterCurrentFlag = false
                isProcessing.set(false)
                engineProcessingFlag = false
                resetSessionConvCounter()
                try { activeSession?.let { FFmpegKit.cancel(it.sessionId) } } catch (_: Throwable) {}
                val curId = activeJobId
                if (curId != null) cancelledJobIds.add(curId)
                try {
                    val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    nm.cancel(JOB_NOTIFICATION_ID)
                    nm.cancel(SESSION_NOTIFICATION_ID)
                } catch (_: Throwable) {}
                try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Throwable) {}
                sendBroadcast(Intent(ACTION_FINISH_APP).setPackage(packageName))
                serviceScope.launch {
                    try {
                        val dao = VaultDatabase.getInstance(applicationContext).jobDao()
                        val now = System.currentTimeMillis()
                        dao.getAllJobs().filter { it.status == "RUNNING" }.forEach { j ->
                            dao.upsertJob(j.copy(status = "CANCELLED", updatedAt = now))
                            try {
                                val outF = File(j.outputPath)
                                if (outF.exists() && outF.canonicalPath != File(j.inputPath).canonicalPath) outF.delete()
                            } catch (_: Throwable) {}
                        }
                    } catch (_: Throwable) {}
                    try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Throwable) {}
                    try { stopSelf() } catch (_: Throwable) {}
                }
                try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Throwable) {}
                return START_NOT_STICKY
            }
            ACTION_CANCEL_ACTIVE -> {
                val targetId = intent?.getStringExtra("target_job_id")
                val curId = activeJobId
                if (targetId.isNullOrBlank() || (curId != null && curId == targetId)) {
                    try { activeSession?.let { FFmpegKit.cancel(it.sessionId) } } catch (_: Throwable) {}
                    try { activeFfmpegCont?.let { c -> if (c.isActive) c.resumeWith(Result.success(Pair(false, "Cancelled by user"))) } } catch (_: Throwable) {}
                    curId?.let { id ->
                        cancelledJobIds.add(id)
                        serviceScope.launch {
                            try {
                                val dao = VaultDatabase.getInstance(applicationContext).jobDao()
                                dao.getJobById(id)?.let { job ->
                                    dao.upsertJob(job.copy(status = "CANCELLED", updatedAt = System.currentTimeMillis()))
                                    emitEvent("job_cancelled", job.id, job.progressPct, 0f, "Stopped")
                                }
                            } catch (_: Throwable) {}
                        }
                    }
                    cancelJobNotificationSafe()
                }
            }
            ACTION_STOP_IDLE_SESSION -> {
                isAppSessionActive = false
                if (!isProcessing.get() && !queuePaused.get()) {
                    stopServiceCleanly()
                }
            }
            ACTION_RESTORE_SESSION_NOTIFICATION, ACTION_RESTORE_NOTIFICATION -> {
                if (isAppSessionActive || isProcessing.get() || queuePaused.get()) {
                    startAppActiveForegroundSafe()
                } else {
                    stopServiceCleanly()
                }
            }
            ACTION_RESTORE_JOB_NOTIFICATION -> {
                if (isProcessing.get() || queuePaused.get()) {
                    postJobNotificationSafe(
                        statusText = lastJobStatusText,
                        activeTitle = lastJobActiveTitle,
                        progress = lastJobProgress,
                        indeterminate = lastJobIndeterminate,
                        isActiveConversion = lastJobIsActiveConversion
                    )
                } else {
                    cancelJobNotificationSafe()
                }
            }
            ACTION_START_SESSION -> {
                isAppSessionActive = true
                startAppActiveForegroundSafe()
                if (isProcessing.get() || queuePaused.get()) {
                    postJobNotificationSafe(
                        statusText = lastJobStatusText,
                        activeTitle = lastJobActiveTitle,
                        progress = lastJobProgress,
                        indeterminate = lastJobIndeterminate,
                        isActiveConversion = lastJobIsActiveConversion
                    )
                }
            }
            ACTION_PAUSE_AFTER_CURRENT -> {
                if (isProcessing.get()) {
                    pauseAfterCurrent.set(true)
                    pauseAfterCurrentFlag = true
                    emitEvent("pause_after_current_set", activeJobId ?: "", -1, 0f, "Will pause after current file")
                    updateActiveNotification(jobMaxPctMap[activeJobId ?: ""] ?: 0, false, "Will pause after current file")
                } else {
                    pauseAfterCurrent.set(false)
                    pauseAfterCurrentFlag = false
                    queuePaused.set(true)
                    queuePausedFlag = true
                    emitEvent("queue_paused", "", 0, 0f, "Queue paused")
                    updateSessionNotification("Queue paused · Tap Resume")
                }
            }
            ACTION_CANCEL_PAUSE_AFTER_CURRENT -> {
                pauseAfterCurrent.set(false)
                pauseAfterCurrentFlag = false
                emitEvent("pause_after_current_cleared", activeJobId ?: "", -1, 0f, "Continuing queue")
                if (isProcessing.get()) {
                    updateActiveNotification(jobMaxPctMap[activeJobId ?: ""] ?: 0, false, "Engine active")
                }
            }
            ACTION_PAUSE_QUEUE -> {
                pauseAfterCurrent.set(false)
                pauseAfterCurrentFlag = false
                queuePaused.set(true)
                queuePausedFlag = true
                try { activeSession?.let { FFmpegKit.cancel(it.sessionId) } } catch (_: Throwable) {}
                try { activeFfmpegCont?.let { c -> if (c.isActive) c.resumeWith(Result.success(Pair(false, "Paused by user"))) } } catch (_: Throwable) {}
                activeJobId?.let { id ->
                    serviceScope.launch {
                        try {
                            val dao = VaultDatabase.getInstance(applicationContext).jobDao()
                            dao.getJobById(id)?.let { job ->
                                if (job.status == "RUNNING") {
                                    dao.upsertJob(job.copy(status = "PAUSED", updatedAt = System.currentTimeMillis()))
                                    emitEvent("job_paused", job.id, job.progressPct, 0f, "Paused")
                                }
                            }
                        } catch (_: Throwable) {}
                    }
                }
                try {
                    val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    nm.cancel(JOB_NOTIFICATION_ID)
                } catch (_: Throwable) {}
                updateSessionNotification("Engine paused")
            }
            ACTION_RESUME_IGNORE_BATTERY -> {
                lowBatteryOverrideSession = true
                pausedForLowBattery = false
                pauseAfterCurrent.set(false)
                pauseAfterCurrentFlag = false
                queuePaused.set(false)
                queuePausedFlag = false
                startAppActiveForegroundSafe()
                postJobNotificationSafe(
                    statusText = "Resuming queue (Battery override)...",
                    activeTitle = "Conversion Vault · Converting",
                    progress = 0,
                    indeterminate = true,
                    isActiveConversion = true
                )
                serviceScope.launch {
                    try {
                        val dao = VaultDatabase.getInstance(applicationContext).jobDao()
                        dao.getAllJobs().filter { it.status == "PAUSED" }.forEach { j ->
                            dao.upsertJob(j.copy(status = "QUEUED", progressPct = 0, updatedAt = System.currentTimeMillis()))
                        }
                    } catch (_: Throwable) {}
                    triggerQueueSafe()
                }
            }
            ACTION_RESUME_QUEUE -> {
                if (pausedForLowBattery) {
                    lowBatteryOverrideSession = true
                    pausedForLowBattery = false
                }
                pauseAfterCurrent.set(false)
                pauseAfterCurrentFlag = false
                queuePaused.set(false)
                queuePausedFlag = false
                startAppActiveForegroundSafe()
                postJobNotificationSafe(
                    statusText = if (lowBatteryOverrideSession) "Resuming queue (Battery override)..." else "Resuming queue...",
                    activeTitle = "Conversion Vault · Converting",
                    progress = 0,
                    indeterminate = true,
                    isActiveConversion = true
                )
                serviceScope.launch {
                    try {
                        val dao = VaultDatabase.getInstance(applicationContext).jobDao()
                        dao.getAllJobs().filter { it.status == "PAUSED" }.forEach { j ->
                            dao.upsertJob(j.copy(status = "QUEUED", progressPct = 0, updatedAt = System.currentTimeMillis()))
                        }
                    } catch (_: Throwable) {}
                    triggerQueueSafe()
                }
            }
            ACTION_START_QUEUE, null -> {
                lowBatteryOverrideSession = false
                pausedForLowBattery = false
                pauseAfterCurrent.set(false)
                pauseAfterCurrentFlag = false
                queuePaused.set(false)
                queuePausedFlag = false
                startAppActiveForegroundSafe()
                postJobNotificationSafe(
                    statusText = "Starting engine...",
                    activeTitle = "Conversion Vault · Converting",
                    progress = 0,
                    indeterminate = true,
                    isActiveConversion = true
                )
                triggerQueueSafe()
            }
        }
        return START_NOT_STICKY
    }

    private fun triggerQueueSafe() {
        if (isProcessing.compareAndSet(false, true)) {
            engineProcessingFlag = true
            queueDirty.set(false)
            processNextInQueue()
            return
        }
        queueDirty.set(true)
        // Self-heal zombie lock: if isProcessing is true but runner coroutine died or active job is no longer RUNNING, recover immediately
        serviceScope.launch {
            try {
                val runnerDead = (queueRunnerJob == null || queueRunnerJob?.isActive != true)
                val curId = activeJobId
                val dbStillRunning = if (curId != null) {
                    VaultDatabase.getInstance(applicationContext).jobDao().getJobById(curId)?.status == "RUNNING"
                } else {
                    false
                }
                if (runnerDead || (!dbStillRunning && activeSession == null)) {
                    try { queueRunnerJob?.cancel() } catch (_: Throwable) {}
                    try { activeFfmpegCont?.let { c -> if (c.isActive) c.resumeWith(Result.success(Pair(false, "Recovered stale worker"))) } } catch (_: Throwable) {}
                    isProcessing.set(false)
                    engineProcessingFlag = false
                    if (isProcessing.compareAndSet(false, true)) {
                        engineProcessingFlag = true
                        queueDirty.set(false)
                        processNextInQueue()
                    }
                }
            } catch (_: Throwable) {}
        }
    }

    private fun processNextInQueue() {
        queueRunnerJob = serviceScope.launch {
            val dao = VaultDatabase.getInstance(applicationContext).jobDao()
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            try {
                // Recover any orphaned RUNNING jobs from a previous OS-killed session
                try {
                    dao.getAllJobs().filter { it.status == "RUNNING" }.forEach { stale ->
                        dao.upsertJob(stale.copy(status = "QUEUED", progressPct = 0, updatedAt = System.currentTimeMillis()))
                    }
                } catch (_: Throwable) {}

                try { VaultStorageManager.cleanupLogsTempOutputs(applicationContext, 2L * 60L * 60L * 1000L) } catch (_: Throwable) {}
                var completedInRun = 0
                while (!queuePaused.get()) {
                    val job = dao.getNextQueuedJob() ?: break
                    // Low-Battery Auto-Pause Guard: pause cleanly between files at <=15% (not charging)
                    val lowBattErr = checkLowBatteryAutoPause()
                    if (lowBattErr != null) {
                        pausedForLowBattery = true
                        pauseAfterCurrent.set(false)
                        pauseAfterCurrentFlag = false
                        queuePaused.set(true)
                        queuePausedFlag = true
                        try {
                            val nid = COMPLETE_NOTIFICATION_BASE_ID + 1 + (completedNotifSeq.getAndIncrement() % 900)
                            nm.notify(nid, buildStorageWarningNotification("Low Battery · Queue Paused", lowBattErr, nid))
                        } catch (_: Throwable) {}
                        emitEvent("queue_paused", job.id, 0, 0f, lowBattErr)
                        updateSessionNotification("Paused · Low battery")
                        break
                    }
                    if (isJobCancelledDirect(job.id)) {
                        clearCancelledMark(job.id)
                        continue
                    }
                    activeJobId = job.id
                    currentActiveJobId = job.id
                    jobMaxPctMap.remove(job.id)
                    jobPipelineModes.remove(job.id)
                    jobFallbackReasons.remove(job.id)
                    activePipelineMode = ""
                    try {
                        try { if (wakeLock?.isHeld == false) wakeLock?.acquire(60 * 60 * 1000L) } catch (_: Throwable) {}
                        val remaining = try { dao.getAllJobs().count { it.status == "QUEUED" || it.status == "RUNNING" } } catch (_: Throwable) { 1 }
                        val jobStartWallMs = System.currentTimeMillis()
                        val running = job.copy(status = "RUNNING", progressPct = 0, createdAt = jobStartWallMs, updatedAt = jobStartWallMs)
                        dao.upsertJob(running)
                        emitEvent("job_started", job.id, 0, 0f, "")
                        activeConvIndex = nextSessionConvIndex()
                        activeConvTotal = maxOf(1, remaining)
                        updateActiveNotification(0, true, "Starting engine...")

                        activeLastFps = 0f
                        activeLastSpeed = ""
                        val storageErr = checkPreFlightStorage(running)
                        val finalOutFile = File(job.outputPath)
                        val safeTmpId = job.id.replace(Regex("[^a-zA-Z0-9_-]"), "_").ifBlank { "job" }
                        val tmpExt = finalOutFile.extension.ifBlank { "mp4" }
                        val tmpOutFile = File(VaultStorageManager.getLogsTempOutputDir(applicationContext), "cv_tmp_${safeTmpId}.${tmpExt}")
                        val useTempOutput = !running.commandArgs.trim().startsWith("LOSSLESS_IMAGE_META:") &&
                            !VaultPathGuard.isSameFilePath(tmpOutFile, finalOutFile)
                        val execJob = if (useTempOutput) {
                            try { if (tmpOutFile.exists()) tmpOutFile.delete() } catch (_: Throwable) {}
                            running.copy(
                                outputPath = tmpOutFile.absolutePath,
                                commandArgs = VaultPathGuard.rewriteArgsForTempOutput(running.commandArgs, running.outputPath, tmpOutFile.absolutePath)
                            )
                        } else {
                            running
                        }
                        var result = try {
                            if (storageErr != null) Pair(false, storageErr) else executeJobBlocking(execJob)
                        } finally {
                            try { File(cacheDir, "vidstab_${job.id.replace(Regex("[^a-zA-Z0-9_-]"), "_")}.trf").delete() } catch (_: Throwable) {}
                            try { File(cacheDir, "cv_stab_tmp_${job.id.replace(Regex("[^a-zA-Z0-9_-]"), "_")}.mp4").delete() } catch (_: Throwable) {}
                        }
                        val jobElapsedWallMs = (System.currentTimeMillis() - jobStartWallMs).coerceAtLeast(1L)
                        val finished = dao.getJobById(job.id) ?: running
                        val outFile = finalOutFile
                        val wasAborted = finished.status == "CANCELLED" || isJobCancelledDirect(job.id) || finished.status == "PAUSED" || queuePaused.get()
                        val autoDeletePartials = try {
                            getSharedPreferences("vault_settings", Context.MODE_PRIVATE).getBoolean("auto_delete_partials", true)
                        } catch (_: Throwable) { true }
                        if (useTempOutput) {
                            if (!wasAborted && result.first && tmpOutFile.exists() && tmpOutFile.length() > 0L) {
                                val promoted = promoteTempFileToFinal(tmpOutFile, finalOutFile)
                                if (!promoted) {
                                    result = Pair(false, "Could not move completed output from Logs temp folder to ${finalOutFile.name}")
                                }
                            } else if (!autoDeletePartials && tmpOutFile.exists() && tmpOutFile.length() > 0L) {
                                // User opted to keep partial output for inspection
                                try { promoteTempFileToFinal(tmpOutFile, finalOutFile) } catch (_: Throwable) {}
                            }
                            try { if (tmpOutFile.exists()) tmpOutFile.delete() } catch (_: Throwable) {}
                        }

                        if (finished.status == "CANCELLED" || isJobCancelledDirect(job.id) || finished.status == "PAUSED" || queuePaused.get()) {
                            if (isJobCancelledDirect(job.id) && finished.status != "CANCELLED") {
                                dao.upsertJob(finished.copy(status = "CANCELLED", updatedAt = System.currentTimeMillis()))
                                emitEvent("job_cancelled", job.id, job.progressPct, 0f, "Stopped")
                            }
                            clearCancelledMark(job.id)
                            // Remove incomplete partial output on cancel or pause (unless user disabled auto-delete)
                            if (autoDeletePartials) {
                                try { if (outFile.exists() && outFile.absolutePath != File(job.inputPath).absolutePath) outFile.delete() } catch (_: Throwable) {}
                            }
                            if (queuePaused.get() && finished.status != "CANCELLED") {
                                dao.upsertJob(finished.copy(status = "PAUSED", progressPct = 0, updatedAt = System.currentTimeMillis()))
                                emitEvent("job_paused", job.id, 0, 0f, "Paused")
                                break
                            }
                        } else {
                            val verifiedOk = result.first && outFile.exists() && outFile.length() > 0L
                            if (!verifiedOk) {
                                // Remove incomplete/corrupt partial output unless user disabled auto-delete
                                if (autoDeletePartials) {
                                    try { if (outFile.exists() && outFile.absolutePath != File(job.inputPath).absolutePath) outFile.delete() } catch (_: Throwable) {}
                                }
                                try { getSharedPreferences("vault_settings", Context.MODE_PRIVATE).edit().putBoolean("engine_health_dirty", true).apply() } catch (_: Throwable) {}
                            }
                            val finalStatus = if (verifiedOk) "DONE" else "FAILED"
                            val errText = if (verifiedOk) "" else (result.second.ifBlank { "Output file empty or incomplete" })
                            dao.upsertJob(
                                finished.copy(
                                    status = finalStatus,
                                    progressPct = if (verifiedOk) 100 else finished.progressPct,
                                    errorLog = errText,
                                    updatedAt = System.currentTimeMillis()
                                )
                            )
                            if (verifiedOk) {
                                // Capture real Before vs After specs + Conversion Info (Decode/Encode/Time/Speed) BEFORE any source deletion!
                                try {
                                    val usedPipe = jobPipelineModes[job.id] ?: activePipelineMode
                                    val thStr = Regex("-threads\\s+(\\d+)").find(job.commandArgs)?.groupValues?.getOrNull(1) ?: ""
                                    ConversionComparisonStore.captureAndSave(
                                        applicationContext,
                                        finished,
                                        pipelineMode = usedPipe,
                                        elapsedMs = jobElapsedWallMs,
                                        avgFps = if (activeLastFps > 0f) activeLastFps else finished.fps,
                                        avgSpeed = activeLastSpeed.ifBlank { finished.speed },
                                        threadsUsed = thStr,
                                        fallbackReason = jobFallbackReasons[job.id] ?: ""
                                    )
                                } catch (_: Throwable) {}
                                try {
                                    MediaScannerConnection.scanFile(applicationContext, arrayOf(job.outputPath), null, null)
                                } catch (_: Throwable) {}
                                try {
                                    val nid = COMPLETE_NOTIFICATION_BASE_ID + 1 + (completedNotifSeq.getAndIncrement() % 900)
                                    val outName = File(job.outputPath).name.ifBlank { File(job.inputPath).name.ifBlank { "File" } }
                                    nm.notify(nid, buildCompletedNotification(completedConvTitle(), "$outName got converted", nid, isFailed = false))
                                } catch (_: Throwable) {}
                            } else {
                                try {
                                    val nid = COMPLETE_NOTIFICATION_BASE_ID + 1 + (completedNotifSeq.getAndIncrement() % 900)
                                    val inName = File(job.inputPath).name.ifBlank { File(job.outputPath).name.ifBlank { "File" } }
                                    val isStorageStop = storageErr != null && storageErr.startsWith("Insufficient storage")
                                    if (isStorageStop) {
                                        nm.notify(
                                            nid,
                                            buildStorageWarningNotification(
                                                "Insufficient Storage · ${failedConvTitle()}",
                                                "$inName stopped — $storageErr",
                                                nid
                                            )
                                        )
                                    } else {
                                        nm.notify(nid, buildCompletedNotification(failedConvTitle(), "$inName failed", nid, isFailed = true))
                                    }
                                } catch (_: Throwable) {}
                            }
                            emitEvent(if (verifiedOk) "job_done" else "job_failed", job.id, if (verifiedOk) 100 else finished.progressPct, 0f, errText)

                            if (verifiedOk && (job.originalPolicy.equals("DELETE_AFTER_VERIFY", true) || job.originalPolicy.equals("trash", true) || job.originalPolicy.equals("delete", true))) {
                                try {
                                    val inFile = File(job.inputPath)
                                    if (inFile.exists() && inFile.absolutePath != outFile.absolutePath) {
                                        if (inFile.delete()) {
                                            try {
                                                MediaScannerConnection.scanFile(applicationContext, arrayOf(inFile.absolutePath), null, null)
                                            } catch (_: Throwable) {}
                                        }
                                    }
                                } catch (_: Throwable) {}
                            }
                        }
                        completedInRun++
                    } catch (jobErr: Throwable) {
                        // Per-job catch: mark THIS job failed, delete partial file, and CONTINUE to all remaining queued jobs!
                        try {
                            val outFile = File(job.outputPath)
                            if (outFile.exists() && outFile.absolutePath != File(job.inputPath).absolutePath) outFile.delete()
                        } catch (_: Throwable) {}
                        try {
                            val latest = dao.getJobById(job.id)
                            val wasCancelled = isJobCancelledDirect(job.id) || (latest?.status == "CANCELLED")
                            if (wasCancelled) {
                                latest?.let { j ->
                                    if (j.status != "CANCELLED") {
                                        dao.upsertJob(j.copy(status = "CANCELLED", updatedAt = System.currentTimeMillis()))
                                    }
                                    emitEvent("job_cancelled", job.id, j.progressPct, 0f, "Stopped")
                                }
                                clearCancelledMark(job.id)
                            } else {
                                latest?.let { j ->
                                    dao.upsertJob(j.copy(status = "FAILED", errorLog = "${jobErr.javaClass.simpleName}: ${jobErr.message}", updatedAt = System.currentTimeMillis()))
                                }
                                try { getSharedPreferences("vault_settings", Context.MODE_PRIVATE).edit().putBoolean("engine_health_dirty", true).apply() } catch (_: Throwable) {}
                                try {
                                    val nid = COMPLETE_NOTIFICATION_BASE_ID + 1 + (completedNotifSeq.getAndIncrement() % 900)
                                    val inName = File(job.inputPath).name.ifBlank { File(job.outputPath).name.ifBlank { "File" } }
                                    nm.notify(nid, buildCompletedNotification(failedConvTitle(), "$inName failed", nid, isFailed = true))
                                } catch (_: Throwable) {}
                                emitEvent("job_failed", job.id, 0, 0f, jobErr.message ?: "Job error")
                            }
                        } catch (_: Throwable) {}
                    } finally {
                        try { activeDecoupledStabTmpFile?.let { if (it.exists()) it.delete() } } catch (_: Throwable) {}
                        activeDecoupledStabTmpFile = null
                        activeJobId = null
                        activeSession = null
                        currentActiveJobId = null
                        currentActiveSession = null
                    }
                    if (pauseAfterCurrent.compareAndSet(true, false)) {
                        pauseAfterCurrentFlag = false
                        queuePaused.set(true)
                        queuePausedFlag = true
                        emitEvent("queue_paused", job.id, 100, 0f, "Paused after current file")
                        updateSessionNotification("Queue paused · Tap Resume")
                        break
                    }
                }
            } finally {
                try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Throwable) {}
                isProcessing.set(false)
                engineProcessingFlag = false
                try { nm.cancel(JOB_NOTIFICATION_ID) } catch (_: Throwable) {}
                // Safety re-check: if new jobs arrived (and queue is NOT paused), re-trigger once; otherwise stop service cleanly!
                var restarted = false
                try {
                    val dirty = queueDirty.getAndSet(false)
                    if (!queuePaused.get() && (dirty || dao.getNextQueuedJob() != null) && isProcessing.compareAndSet(false, true)) {
                        engineProcessingFlag = true
                        restarted = true
                        processNextInQueue()
                    }
                } catch (_: Throwable) {}
                if (!restarted) {
                    try { FFmpegKitConfig.clearSessions() } catch (_: Throwable) {}
                    if (queuePaused.get()) {
                        updateSessionNotification("Engine paused")
                    } else {
                        cancelJobNotificationSafe()
                        if (!isAppSessionActive) {
                            stopServiceCleanly()
                        }
                    }
                }
            }
        }
    }

    private fun checkLowBatteryAutoPause(): String? {
        return try {
            if (lowBatteryOverrideSession) return null
            val prefs = getSharedPreferences("vault_settings", Context.MODE_PRIVATE)
            val fallbackPct = if (prefs.getBoolean("low_battery_guard", true)) 15 else 0
            val thresholdPct = prefs.getInt("low_battery_pause_pct", fallbackPct)
            if (thresholdPct <= 0) return null
            val intent = registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
            val level = intent?.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100) ?: 100
            val status = intent?.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1) ?: -1
            val pct = if (level >= 0 && scale > 0) ((level * 100f) / scale).toInt().coerceIn(0, 100) else -1
            val charging = status == android.os.BatteryManager.BATTERY_STATUS_CHARGING ||
                status == android.os.BatteryManager.BATTERY_STATUS_FULL
            if (VaultPathGuard.shouldPauseForLowBattery(pct, charging, true, thresholdPct)) {
                "Battery at ${pct}% (limit ${thresholdPct}%, not charging) — queue paused. Plug in or tap Continue Anyway."
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun promoteTempFileToFinal(tmpFile: File, finalFile: File): Boolean {
        return try {
            finalFile.parentFile?.let { if (!it.exists()) it.mkdirs() }
            if (finalFile.exists() && !VaultPathGuard.isSameFilePath(tmpFile, finalFile)) {
                finalFile.delete()
            }
            if (tmpFile.renameTo(finalFile) && finalFile.exists() && finalFile.length() > 0L) {
                return true
            }
            val expectedLen = tmpFile.length()
            tmpFile.inputStream().use { inp ->
                finalFile.outputStream().use { out ->
                    inp.copyTo(out, 256 * 1024)
                    out.flush()
                }
            }
            val ok = finalFile.exists() && finalFile.length() == expectedLen && expectedLen > 0L
            if (ok) {
                try { tmpFile.delete() } catch (_: Throwable) {}
            } else {
                try { if (finalFile.exists()) finalFile.delete() } catch (_: Throwable) {}
            }
            ok
        } catch (_: Throwable) {
            false
        }
    }

    private fun checkPreFlightStorage(job: JobEntity): String? {
        return try {
            val outFile = File(job.outputPath)
            var checkDir: File? = outFile.parentFile
            while (checkDir != null && !checkDir.exists()) {
                checkDir = checkDir.parentFile
            }
            if (checkDir == null || !checkDir.exists()) {
                checkDir = try { Environment.getExternalStorageDirectory() } catch (_: Throwable) { filesDir }
            }
            val availBytes = try {
                StatFs(checkDir!!.absolutePath).availableBytes
            } catch (_: Throwable) {
                checkDir?.usableSpace ?: -1L
            }
            if (availBytes < 0L) return null

            val inFile = File(job.inputPath)
            if (job.inputPath.isNotBlank() && (!inFile.exists() || !inFile.isFile)) {
                return "Source file not found (it may have been moved or deleted): ${inFile.name}"
            }
            val minFreeMb = try {
                getSharedPreferences("vault_settings", Context.MODE_PRIVATE).getInt("min_free_storage_mb", 500)
            } catch (_: Throwable) { 500 }
            if (minFreeMb <= 0) return null
            val inBytes = if (inFile.exists() && inFile.isFile) inFile.length() else 0L
            val requiredBytes = maxOf(
                VaultPathGuard.estimateRequiredStorageBytes(inBytes, job.commandArgs),
                minFreeMb.toLong() * 1024L * 1024L
            )
            if (availBytes < requiredBytes) {
                val availMb = (availBytes / (1024L * 1024L)).coerceAtLeast(0L)
                val needMb = ((requiredBytes + (1024L * 1024L) - 1L) / (1024L * 1024L)).coerceAtLeast(1L)
                "Insufficient storage space: ${availMb} MB free, need at least ~${needMb} MB to safely write ${outFile.name}. Free up space and tap Restart."
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        }
    }

    private suspend fun executeJobBlocking(job: JobEntity): Pair<Boolean, String> {
        if (job.commandArgs.trim().startsWith("LOSSLESS_IMAGE_META:")) {
            activePipelineMode = "Image: Byte-Exact Copy · EXIF In-Place (0% Loss)"
            jobPipelineModes[job.id] = activePipelineMode
            val dao = VaultDatabase.getInstance(applicationContext).jobDao()
            return NativePhotoEngine.applyLosslessImageMetadata(
                inputPath = job.inputPath,
                outputPath = job.outputPath,
                specJson = job.commandArgs
            ) { pct, stage ->
                try {
                    updateActiveNotification(pct, false, stage.ifBlank { "Updating image metadata..." })
                    emitEvent("job_progress", job.id, pct, 0f, stage)
                    val now = System.currentTimeMillis()
                    serviceScope.launch {
                        try {
                            dao.getJobById(job.id)?.let { cur ->
                                if (cur.status == "RUNNING") {
                                    dao.upsertJob(cur.copy(progressPct = pct, speed = "Lossless", updatedAt = now))
                                }
                            }
                        } catch (_: Throwable) {}
                    }
                } catch (_: Throwable) {}
            }
        }
        val inExt = File(job.inputPath).extension
        val outExt = File(job.outputPath).extension
        val isNativePhoto = job.commandArgs.trim().startsWith("NATIVE_PHOTO:") ||
            (job.mediaType.equals("Image", ignoreCase = true) &&
                NativePhotoEngine.isImageExtension(inExt) &&
                NativePhotoEngine.isImageExtension(outExt))

        var ffmpegArgs = job.commandArgs
        if (isNativePhoto) {
            activePipelineMode = "Decode: Native · Encode: Native (Skia)"
            jobPipelineModes[job.id] = activePipelineMode
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val dao = VaultDatabase.getInstance(applicationContext).jobDao()
            val photoRes = NativePhotoEngine.convertImage(
                context = applicationContext,
                inputPath = job.inputPath,
                outputPath = job.outputPath,
                commandArgs = job.commandArgs
            ) { pct, stage ->
                try {
                    updateActiveNotification(pct, false, stage.ifBlank { "Processing image..." })
                    emitEvent("job_progress", job.id, pct, 0f, stage)
                    val now = System.currentTimeMillis()
                    serviceScope.launch {
                        try {
                            dao.getJobById(job.id)?.let { cur ->
                                if (cur.status == "RUNNING") {
                                    dao.upsertJob(cur.copy(progressPct = pct, speed = "Native", updatedAt = now))
                                }
                            }
                        } catch (_: Throwable) {}
                    }
                } catch (_: Throwable) {}
            }
            when (photoRes) {
                is NativePhotoEngine.Result.Success -> return Pair(true, "")
                is NativePhotoEngine.Result.Failure -> return Pair(false, photoRes.error)
                is NativePhotoEngine.Result.FallbackToFfmpeg -> {
                    ffmpegArgs = photoRes.fallbackArgs
                }
            }
        }
        val settingsPrefs = applicationContext.getSharedPreferences("vault_settings", Context.MODE_PRIVATE)
        // Thermal Guard (Configurable °C Throttle): step down threads when battery temperature exceeds user threshold
        val thermalThresholdC = settingsPrefs.getInt(
            "thermal_guard_temp_c",
            if (settingsPrefs.getBoolean("thermal_guard", true)) 45 else 0
        )
        if (thermalThresholdC > 0) {
            try {
                val battIntent = applicationContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                val tempTenths = battIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
                val limitTenths = thermalThresholdC * 10
                if (tempTenths >= limitTenths) {
                    val safeThreads = if (tempTenths >= limitTenths + 30) 2 else 4
                    ffmpegArgs = if (ffmpegArgs.contains("-threads ")) {
                        ffmpegArgs.replace(Regex("-threads\\s+\\d+"), "-threads $safeThreads")
                    } else {
                        "-threads $safeThreads $ffmpegArgs"
                    }
                    emitEvent("job_progress", job.id, 1, 0f, "Thermal Guard (${tempTenths / 10.0}°C) · $safeThreads threads")
                }
            } catch (_: Throwable) {}
        }

        // Offline security check before either Hardware or Software path
        if (Regex("\\b(https?|ftps?|rtmps?|rtsp|tcp|udp|srt|smb|sftp)://", RegexOption.IGNORE_CASE).containsMatchIn(ffmpegArgs)) {
            return Pair(false, "Blocked non-offline network protocol in FFmpeg arguments")
        }

        // Probe input dimensions & duration once for VFR/odd-dimension/bitrate safety
        var srcWidth = 0
        var srcHeight = 0
        var srcDurationMs = job.durationMs
        if (job.mediaType.equals("video", ignoreCase = true) && job.inputPath.isNotBlank()) {
            val mmrSrc = MediaMetadataRetriever()
            try {
                mmrSrc.setDataSource(job.inputPath)
                srcWidth = mmrSrc.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                srcHeight = mmrSrc.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                if (srcDurationMs <= 0L) {
                    srcDurationMs = mmrSrc.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                }
            } catch (_: Throwable) {
            } finally {
                try { mmrSrc.release() } catch (_: Throwable) {}
            }
            if (srcWidth <= 0 || srcHeight <= 0) {
                try {
                    val quickProbe = FFprobeKit.getMediaInformation(job.inputPath)
                    val streams = quickProbe.mediaInformation?.allProperties?.optJSONArray("streams")
                    if (streams != null) {
                        for (si in 0 until streams.length()) {
                            val s = streams.optJSONObject(si) ?: continue
                            val att = s.optJSONObject("disposition")?.optInt("attached_pic", 0) ?: 0
                            if (s.optString("codec_type", "").equals("video", true) && att != 1) {
                                val pw = s.optInt("width", 0)
                                val ph = s.optInt("height", 0)
                                if (pw > 0 && ph > 0) {
                                    srcWidth = pw
                                    srcHeight = ph
                                    break
                                }
                            }
                        }
                    }
                } catch (_: Throwable) {}
            }
        }

        val isVideoReencode = job.mediaType.equals("video", ignoreCase = true) && !ffmpegArgs.contains("-c:v copy") && !ffmpegArgs.contains("-c copy") && !ffmpegArgs.contains("-vn")
        val hasTrimOrSpeed = ffmpegArgs.contains("-ss ") || ffmpegArgs.contains("-to ") || ffmpegArgs.contains("-t ") || ffmpegArgs.contains("setpts")

        // Per-clip / Per-workflow HW/SW override markers, stripped before FFmpeg runs (auto-fallback still applies)
        val forceSwJob = ffmpegArgs.contains("-cv_sw_only")
        val forceDecHw = ffmpegArgs.contains("-cv_dec_hw")
        val forceDecSw = ffmpegArgs.contains("-cv_dec_sw")
        val forceEncHw = ffmpegArgs.contains("-cv_enc_hw")
        val forceEncSw = ffmpegArgs.contains("-cv_enc_sw")
        if (forceSwJob || forceDecHw || forceDecSw || forceEncHw || forceEncSw) {
            ffmpegArgs = ffmpegArgs
                .replace("-cv_sw_only", "")
                .replace("-cv_dec_hw", "")
                .replace("-cv_dec_sw", "")
                .replace("-cv_enc_hw", "")
                .replace("-cv_enc_sw", "")
                .replace(Regex("\\s+"), " ").trim()
        }

        // Video Stabilization (2-pass vid.stab) markers: strip before Pass 2, run Pass 1 detect -> inject Pass 2 transform
        val stabDetectMatch = Regex("-cv_vidstab_d=([a-zA-Z0-9=:._-]+)").find(ffmpegArgs)
        val stabTransformMatch = Regex("-cv_vidstab_t=([a-zA-Z0-9=:._-]+)").find(ffmpegArgs)
        val stabSharpen = ffmpegArgs.contains("-cv_vidstab_sharp=1")
        val isTwoPassAbr = ffmpegArgs.contains("-cv_twopass=1")
        val wantBurnSubs = ffmpegArgs.contains("-cv_burn_subs")
        val afadeOutSec = Regex("-cv_afade_out=(\\d+(?:\\.\\d+)?)").find(ffmpegArgs)?.groupValues?.getOrNull(1)?.toDoubleOrNull() ?: 0.0
        val stabDetectOpts = stabDetectMatch?.groupValues?.getOrNull(1)
        val stabTransformOpts = stabTransformMatch?.groupValues?.getOrNull(1)
        if (stabDetectMatch != null || stabTransformMatch != null || stabSharpen || isTwoPassAbr || wantBurnSubs || afadeOutSec > 0.0) {
            ffmpegArgs = ffmpegArgs
                .replace(Regex("-cv_vidstab_d=[a-zA-Z0-9=:._-]+"), "")
                .replace(Regex("-cv_vidstab_t=[a-zA-Z0-9=:._-]+"), "")
                .replace("-cv_vidstab_sharp=1", "")
                .replace("-cv_twopass=1", "")
                .replace("-cv_burn_subs", "")
                .replace(Regex("-cv_afade_out=\\d+(?:\\.\\d+)?"), "")
                .replace(Regex("\\s+"), " ").trim()
        }

        // Native GPU OpenGL ES 3.0 + MediaCodec fast path for Color Graded videos (5-10x faster, auto-fallbacks to FFmpeg)
        val gradeEnginePref = settingsPrefs.getString("grade_engine", "gpu") ?: "gpu"
        val allowGpuGrade = isVideoReencode && !forceSwJob && !forceEncSw && !isTwoPassAbr &&
            stabDetectOpts.isNullOrBlank() && !wantBurnSubs && afadeOutSec <= 0.0 &&
            settingsPrefs.getBoolean("hw_accel_enabled", true) &&
            (forceEncHw || gradeEnginePref != "cpu")
        if (allowGpuGrade) {
            val gpuSpec = NativeGpuGradeEngine.parseEligibleGradeSpec(job.inputPath, job.outputPath, ffmpegArgs)
            if (gpuSpec != null) {
                activePipelineMode = "GPU: OpenGL ES 3.0 3D LUT · MediaCodec ${if (gpuSpec.wantsHevc) "HEVC" else "H.264"}"
                jobPipelineModes[job.id] = activePipelineMode
                val dao = VaultDatabase.getInstance(applicationContext).jobDao()
                val gpuRes = NativeGpuGradeEngine.transcodeVideoGpu(
                    inputPath = job.inputPath,
                    outputPath = job.outputPath,
                    spec = gpuSpec,
                    isCancelled = { isJobCancelledDirect(job.id) || queuePaused.get() }
                ) { pct, speedLabel, stage ->
                    try {
                        updateActiveNotification(pct, false, stage.ifBlank { "GPU Color Grading..." })
                        emitEvent("job_progress", job.id, pct, 0f, stage)
                        val now = System.currentTimeMillis()
                        serviceScope.launch {
                            try {
                                dao.getJobById(job.id)?.let { cur ->
                                    if (cur.status == "RUNNING") {
                                        dao.upsertJob(cur.copy(progressPct = pct, speed = speedLabel, updatedAt = now))
                                    }
                                }
                            } catch (_: Throwable) {}
                        }
                    } catch (_: Throwable) {}
                }
                when (gpuRes) {
                    is NativeGpuGradeEngine.Result.Success -> {
                        activePipelineMode = gpuRes.summary
                        jobPipelineModes[job.id] = gpuRes.summary
                        return Pair(true, "")
                    }
                    is NativeGpuGradeEngine.Result.Cancelled -> return Pair(false, gpuRes.reason)
                    is NativeGpuGradeEngine.Result.FallbackToFfmpeg -> {
                        jobFallbackReasons[job.id] = "GPU Grade → FFmpeg (${gpuRes.reason})"
                    }
                }
            }
        }

        var vidStabTransformFilter: String? = null
        var vidStabSafeFallbackFilter: String? = null
        var isTwoPassStab = false
        var decoupledStabUsed = false
        var decoupledStabTmpFile: File? = null
        var decoupledTrimStartSec = 0.0
        val cpuCoresAvail = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)
        if (isVideoReencode && !stabDetectOpts.isNullOrBlank() && !stabTransformOpts.isNullOrBlank()) {
            isTwoPassStab = true
            val safeJobId = job.id.replace(Regex("[^a-zA-Z0-9_-]"), "_")
            val trfFile = File(cacheDir, "vidstab_${safeJobId}.trf")
            try { if (trfFile.exists()) trfFile.delete() } catch (_: Throwable) {}
            val escapedTrf = trfFile.absolutePath
                .replace("\\", "/")
                .replace(":", "\\:")
            val ssMatch = Regex("(?<!\\S)-ss\\s+(\\S+)").find(ffmpegArgs)
            val ssToken = ssMatch?.value ?: ""
            val ssValRaw = ssMatch?.groupValues?.getOrNull(1) ?: ""
            if (ssValRaw.isNotBlank()) {
                val parts = ssValRaw.split(":").mapNotNull { it.toDoubleOrNull() }
                decoupledTrimStartSec = when (parts.size) {
                    3 -> parts[0] * 3600.0 + parts[1] * 60.0 + parts[2]
                    2 -> parts[0] * 60.0 + parts[1]
                    1 -> parts[0]
                    else -> 0.0
                }.coerceAtLeast(0.0)
            }
            val toMatch = Regex("(?<!\\S)-to\\s+\\S+").find(ffmpegArgs)?.value ?: ""
            val trimPart = listOf(ssToken, toMatch).filter { it.isNotBlank() }.joinToString(" ")
            val escapedInPass1 = job.inputPath.replace("\\", "\\\\").replace("\"", "\\\"")

            // Extract pre-stabilization filters (deinterlace yadif + HDR tonemap) so they run BEFORE 8-bit vidstab
            val hdrTonemapLiteral = "zscale=t=linear:npl=100,format=gbrpf32le,zscale=p=bt709,tonemap=tonemap=hable:desat=0,zscale=t=bt709:m=bt709:r=tv,format=yuv420p"
            val hasYadifPreStab = Regex("(?<!\\w)yadif(?!\\w)").containsMatchIn(ffmpegArgs)
            val hasTonemapPreStab = ffmpegArgs.contains(hdrTonemapLiteral)
            if (hasYadifPreStab || hasTonemapPreStab) {
                if (hasTonemapPreStab) {
                    ffmpegArgs = ffmpegArgs
                        .replace("$hdrTonemapLiteral,", "")
                        .replace(",$hdrTonemapLiteral", "")
                        .replace(hdrTonemapLiteral, "")
                }
                if (hasYadifPreStab) {
                    ffmpegArgs = ffmpegArgs
                        .replace(Regex("(?<!\\w)yadif,"), "")
                        .replace(Regex(",yadif(?!\\w)"), "")
                        .replace(Regex("(?<!\\w)yadif(?!\\w)"), "")
                }
                ffmpegArgs = ffmpegArgs
                    .replace(Regex("-vf\\s+\"\\s*\""), "")
                    .replace(Regex("\\s+"), " ").trim()
            }
            val pass1PrePrefix = if (hasYadifPreStab) "yadif," else ""
            val pass2PrePrefix = listOfNotNull(
                if (hasYadifPreStab) "yadif" else null,
                if (hasTonemapPreStab) hdrTonemapLiteral else null
            ).joinToString(",").let { if (it.isNotBlank()) "$it," else "" }

            val is4KStab = maxOf(srcWidth, srcHeight) >= 2500
            val useDecoupledStab = ffmpegArgs.contains("lut3d=")
            val pass1MaxPct = if (useDecoupledStab) 35 else 45

            val effPerfTier = resolveEffectivePerfTier()
            val flagshipCool = (effPerfTier == "flagship") && !isThermalThrottled()
            val pass1Threads = when {
                flagshipCool -> minOf(6, maxOf(4, cpuCoresAvail - 2))
                effPerfTier == "legacy" -> 2
                is4KStab -> 2
                else -> minOf(4, maxOf(2, cpuCoresAvail / 2))
            }
            // Respect user's exact accuracy & stepsize on all resolutions including 4K
            val safeDetectOpts = stabDetectOpts

            activePipelineMode = if (useDecoupledStab) "Stage 1/3 · Decode: Software · Motion Analysis" else "Pass 1/2 · Decode: Software · Motion Analysis"
            jobPipelineModes[job.id] = activePipelineMode
            emitEvent("job_progress", job.id, 1, 0f, if (useDecoupledStab) "Stage 1/3 · Analyzing motion..." else "Pass 1/2 · Analyzing motion...")

            // FFmpeg 6.1-8.x + libvidstab 1.1.1 defaults vidstabdetect to binary .trf which vidstabtransform
            // cannot read back on Pass 2 (FFmpeg Trac #10730). Explicitly force fileformat=ascii with legacy fallback.
            val pass1CmdAscii = "-nostdin -y -filter_threads 2 -threads $pass1Threads $trimPart -i \"$escapedInPass1\" -vf \"${pass1PrePrefix}format=yuv420p,vidstabdetect=fileformat=ascii:$safeDetectOpts:result=$escapedTrf\" -an -sn -dn -f null -"
                .replace(Regex("\\s+"), " ").trim()
            updateActiveNotification(1, false, if (useDecoupledStab) "Stage 1/3 · Analyzing motion..." else "Pass 1/2 · Analyzing motion...")
            var pass1Res = executeFfmpegBlocking(job, pass1CmdAscii, pctMin = 0, pctMax = pass1MaxPct, passLabel = "Pass 1/2")
            if (!pass1Res.first && !isJobCancelledDirect(job.id) && !queuePaused.get() &&
                (pass1Res.second.contains("fileformat", ignoreCase = true) || pass1Res.second.contains("Option not found", ignoreCase = true))
            ) {
                try { if (trfFile.exists()) trfFile.delete() } catch (_: Throwable) {}
                val pass1CmdLegacy = "-nostdin -y -filter_threads 2 -threads $pass1Threads $trimPart -i \"$escapedInPass1\" -vf \"${pass1PrePrefix}format=yuv420p,vidstabdetect=$safeDetectOpts:result=$escapedTrf\" -an -sn -dn -f null -"
                    .replace(Regex("\\s+"), " ").trim()
                pass1Res = executeFfmpegBlocking(job, pass1CmdLegacy, pctMin = 0, pctMax = pass1MaxPct, passLabel = "Pass 1/2")
            }
            if (isJobCancelledDirect(job.id) || queuePaused.get()) {
                try { trfFile.delete() } catch (_: Throwable) {}
                return Pair(false, "Stopped during stabilization analysis")
            }
            val trfExists = trfFile.exists()
            val trfLen = if (trfExists) trfFile.length() else 0L
            if (!pass1Res.first || !trfExists || trfLen < 16L) {
                try { trfFile.delete() } catch (_: Throwable) {}
                val detail = pass1Res.second.ifBlank { "trfExists=$trfExists, trfBytes=$trfLen" }
                return Pair(false, "Video Stabilization Pass 1 failed: ${detail.takeLast(240)}")
            }
            // Free Pass 1 native FFmpegKit session logs & memory before starting Pass 2 / Stage 2
            try { FFmpegKitConfig.clearSessions() } catch (_: Throwable) {}
            try { System.gc() } catch (_: Throwable) {}
            delay(250L)

            // Sanitize vidstabtransform options for Android ARM64 libvidstab stability:
            // optzoom=2 (adaptive zoom) can hang/crash on mobile 4K/VFR -> use optzoom=1 and strip zoomspeed
            // Respect user's exact smoothing, interpolation (e.g. bicubic), and sharpening on 4K as well
            val safeTransformOpts = stabTransformOpts
                .replace("optzoom=2", "optzoom=1")
                .replace(Regex(":?zoomspeed=[0-9.]+"), "")
                .replace(Regex("::+"), ":")
                .trim(':')
            val alreadyHasSharpen = ffmpegArgs.contains("unsharp=") || ffmpegArgs.contains("cas=")
            val hasDenoise = ffmpegArgs.contains("hqdn3d")
            val applyStabSharpen = stabSharpen && !alreadyHasSharpen && !hasDenoise
            val builtStabFilter = "${pass2PrePrefix}format=yuv420p,vidstabtransform=input=$escapedTrf:$safeTransformOpts" +
                (if (applyStabSharpen) ",unsharp=5:5:0.8:3:3:0.4" else "")
            val minimalSafeStabFilter = "${pass2PrePrefix}format=yuv420p,vidstabtransform=input=$escapedTrf:smoothing=6:optalgo=avg:optzoom=0:zoom=0:crop=black:interpol=linear"

            if (useDecoupledStab) {
                // Stage 2/3: Stabilize ONLY into a fast, near-lossless intermediate file (capped pre-input decoder threads for 4K 10-bit RAM safety)
                val stabTmp = File(cacheDir, "cv_stab_tmp_${job.id.replace(Regex("[^a-zA-Z0-9_-]"), "_")}.mp4")
                try { if (stabTmp.exists()) stabTmp.delete() } catch (_: Throwable) {}
                val escapedStabTmp = stabTmp.absolutePath.replace("\\", "\\\\").replace("\"", "\\\"")
                val stabDecThreads = when {
                    flagshipCool -> minOf(4, maxOf(2, cpuCoresAvail / 2))
                    effPerfTier == "legacy" -> 2
                    is4KStab -> 2
                    else -> minOf(3, maxOf(2, cpuCoresAvail / 2))
                }
                val stabEncThreads = when {
                    flagshipCool -> minOf(6, maxOf(4, cpuCoresAvail - 2))
                    effPerfTier == "legacy" -> 2
                    else -> minOf(3, maxOf(2, cpuCoresAvail / 2))
                }
                activePipelineMode = "Stage 2/3 · Decode: Software · Stabilizing Video"
                jobPipelineModes[job.id] = activePipelineMode
                updateActiveNotification(pass1MaxPct, false, "Stage 2/3 · Stabilizing video...")
                emitEvent("job_progress", job.id, pass1MaxPct, 0f, "Stage 2/3 · Applying stabilization...")

                val stabPassCmd = "-nostdin -y -threads $stabDecThreads -filter_threads 2 -filter_complex_threads 2 $trimPart -i \"$escapedInPass1\" -vf \"$builtStabFilter\" -threads $stabEncThreads -c:v libx264 -preset ultrafast -tune zerolatency -crf 17 -g 15 -bf 0 -pix_fmt yuv420p -an -sn -dn \"$escapedStabTmp\""
                    .replace(Regex("\\s+"), " ").trim()
                var stabRes = executeFfmpegBlocking(job, stabPassCmd, pctMin = pass1MaxPct, pctMax = 68, passLabel = "Stage 2/3", isStabTransform = true)
                if (isJobCancelledDirect(job.id) || queuePaused.get()) {
                    try { trfFile.delete() } catch (_: Throwable) {}
                    try { stabTmp.delete() } catch (_: Throwable) {}
                    return Pair(false, "Stopped during stabilization pass")
                }
                // Tier-2 automatic safe-mode retry if Stage 2 vidstabtransform stalled or failed
                if ((!stabRes.first || !stabTmp.exists() || stabTmp.length() < 4096L) && trfFile.exists()) {
                    try { stabTmp.delete() } catch (_: Throwable) {}
                    try { FFmpegKitConfig.clearSessions() } catch (_: Throwable) {}
                    try { System.gc() } catch (_: Throwable) {}
                    delay(300L)
                    activePipelineMode = "Stage 2/3 · Safe Stabilization Retry"
                    jobPipelineModes[job.id] = activePipelineMode
                    updateActiveNotification(pass1MaxPct, true, "Stage 2/3 · Retrying safe stabilization...")
                    emitEvent("job_progress", job.id, pass1MaxPct, 0f, "Stage 2/3 · Retrying safe stabilization...")
                    val stabSafeCmd = "-nostdin -y -threads 2 -filter_threads 1 -filter_complex_threads 1 $trimPart -i \"$escapedInPass1\" -vf \"$minimalSafeStabFilter\" -threads 2 -c:v libx264 -preset ultrafast -tune zerolatency -crf 17 -g 15 -bf 0 -pix_fmt yuv420p -an -sn -dn \"$escapedStabTmp\""
                        .replace(Regex("\\s+"), " ").trim()
                    stabRes = executeFfmpegBlocking(job, stabSafeCmd, pctMin = pass1MaxPct, pctMax = 68, passLabel = "Stage 2/3", isStabTransform = true)
                }
                try { trfFile.delete() } catch (_: Throwable) {}
                if (isJobCancelledDirect(job.id) || queuePaused.get()) {
                    try { stabTmp.delete() } catch (_: Throwable) {}
                    return Pair(false, "Stopped during stabilization pass")
                }
                if (!stabRes.first || !stabTmp.exists() || stabTmp.length() < 4096L) {
                    try { stabTmp.delete() } catch (_: Throwable) {}
                    return Pair(false, "Video Stabilization Stage 2 failed: ${stabRes.second.takeLast(240)}")
                }
                try { FFmpegKitConfig.clearSessions() } catch (_: Throwable) {}
                try { System.gc() } catch (_: Throwable) {}
                delay(250L)

                decoupledStabUsed = true
                decoupledStabTmpFile = stabTmp
                activeDecoupledStabTmpFile = stabTmp
                isTwoPassStab = false // Stabilization is now complete; Stage 3 runs clean Color Grade + Encode
                // Rewire Stage 3 input to the stabilized intermediate video, keeping original audio & subtitles from job.inputPath
                val hasNoAudio = Regex("(?<!\\S)-an(?!\\S)").containsMatchIn(ffmpegArgs)
                val hasCopySubs = Regex("(?<!\\S)-c:s\\s+\\S+").containsMatchIn(ffmpegArgs)
                var stage3Args = ffmpegArgs
                // Strip -ss/-to since Stage 2 already trimmed the stabilized clip
                stage3Args = stage3Args
                    .replace(Regex("(?<!\\S)-ss\\s+\\S+"), "")
                    .replace(Regex("(?<!\\S)-to\\s+\\S+"), "")
                    .replace(Regex("\\s+"), " ").trim()
                val origInTokenQuoted = "-i \"$escapedInPass1\""
                val origInTokenRaw = "-i ${job.inputPath}"
                val matchedInToken = when {
                    stage3Args.contains(origInTokenQuoted) -> origInTokenQuoted
                    stage3Args.contains(origInTokenRaw) -> origInTokenRaw
                    else -> ""
                }
                if (matchedInToken.isNotBlank()) {
                    if (hasNoAudio && !hasCopySubs) {
                        stage3Args = stage3Args.replaceFirst(matchedInToken, "-i \"$escapedStabTmp\"")
                    } else {
                        val audioTrim = trimPart.ifBlank { "" }
                        val secondIn = if (audioTrim.isNotBlank()) "$audioTrim -i \"$escapedInPass1\"" else "-i \"$escapedInPass1\""
                        val mapParts = buildString {
                            append("-map 0:v:0")
                            if (!hasNoAudio) append(" -map 1:a?")
                            if (hasCopySubs) append(" -map 1:s?")
                        }
                        stage3Args = stage3Args.replaceFirst(matchedInToken, "-i \"$escapedStabTmp\" $secondIn $mapParts")
                    }
                    ffmpegArgs = stage3Args.replace(Regex("\\s+"), " ").trim()
                }
                updateActiveNotification(68, false, "Stage 3/3 · Color & final encode...")
            } else {
                vidStabTransformFilter = builtStabFilter
                vidStabSafeFallbackFilter = minimalSafeStabFilter
                updateActiveNotification(45, false, "Pass 2/2 · Stabilizing & encoding...")
            }
        }
        val encodePctMin = if (decoupledStabUsed) 68 else if (isTwoPassStab) 45 else 0
        val encodePassLabel = if (decoupledStabUsed) "Stage 3/3" else if (isTwoPassStab) "Pass 2/2" else ""

        // Universal VFR -> CFR, timestamp regeneration, odd-dimension & BT.709 color safety
        var normalizedArgs = ffmpegArgs
        if (!normalizedArgs.contains("-nostdin")) {
            normalizedArgs = "-nostdin $normalizedArgs"
        }
        if (afadeOutSec > 0.0) {
            val rawDurS = (resolveRealDurationMs(job.inputPath, srcDurationMs) / 1000.0)
            var effTempo = 1.0
            Regex("atempo=(\\d+(?:\\.\\d+)?)").findAll(normalizedArgs).forEach { m ->
                val f = m.groupValues[1].toDoubleOrNull()
                if (f != null && f > 0.0) effTempo *= f
            }
            val durS = rawDurS / effTempo.coerceIn(0.125, 8.0)
            if (durS > afadeOutSec + 0.5) {
                val stSec = String.format(Locale.US, "%.2f", (durS - afadeOutSec).coerceAtLeast(0.0))
                val fOut = "afade=t=out:st=$stSec:d=${String.format(Locale.US, "%.2f", afadeOutSec)}"
                normalizedArgs = when {
                    normalizedArgs.contains("-af \"") -> normalizedArgs.replaceFirst(Regex("-af \"([^\"]*)\""), "-af \"$1,$fOut\"")
                    normalizedArgs.contains("-af ") -> normalizedArgs.replaceFirst(Regex("-af\\s+(\\S+)"), "-af \"$1,$fOut\"")
                    normalizedArgs.contains("-c:a ") -> normalizedArgs.replaceFirst("-c:a ", "-af \"$fOut\" -c:a ")
                    else -> normalizedArgs
                }
            }
        }
        if (normalizedArgs.contains("libopus") && (job.outputPath.endsWith(".mp4", ignoreCase = true) || job.outputPath.endsWith(".mov", ignoreCase = true)) && !normalizedArgs.contains("-strict -2")) {
            normalizedArgs = normalizedArgs.replace("-c:a libopus", "-strict -2 -c:a libopus")
        }
        if (isVideoReencode) {
            // Regenerate clean monotonic PTS/DTS before -i (check only pre-input args so post-input -fflags +bitexact never blocks it)
            val preInputArgs = normalizedArgs.substringBefore(" -i ")
            if (!preInputArgs.contains("-fflags") && normalizedArgs.contains(" -i ")) {
                normalizedArgs = normalizedArgs.replaceFirst(" -i ", " -fflags +genpts -i ")
            }
            // Enforce strict CFR pacing whenever an explicit output frame rate (-r) is set
            if (Regex("(?<!\\S)-r\\s+\\d").containsMatchIn(normalizedArgs) && !normalizedArgs.contains("-fps_mode") && !normalizedArgs.contains("-vsync")) {
                normalizedArgs = normalizedArgs.replaceFirst(Regex("(?<!\\S)(-r\\s+\\d+(?:\\.\\d+)?)"), "-fps_mode cfr $1")
            }
            // Guard against odd-dimension video (e.g. 1079x1920) BEFORE prepending vidstabtransform
            // so vidstabtransform runs first on original Pass-1 dimensions, then scale makes it even for 4:2:0!
            if (srcWidth > 0 && srcHeight > 0 && (srcWidth % 2 != 0 || srcHeight % 2 != 0) && !normalizedArgs.contains("trunc(iw/2)*2")) {
                if (normalizedArgs.contains("-vf \"")) {
                    normalizedArgs = normalizedArgs.replaceFirst("-vf \"", "-vf \"scale=trunc(iw/2)*2:trunc(ih/2)*2,")
                } else if (normalizedArgs.contains("-vf ")) {
                    normalizedArgs = normalizedArgs.replaceFirst("-vf ", "-vf scale=trunc(iw/2)*2:trunc(ih/2)*2,")
                } else if (normalizedArgs.contains("-c:v ")) {
                    normalizedArgs = normalizedArgs.replaceFirst("-c:v ", "-vf scale=trunc(iw/2)*2:trunc(ih/2)*2 -c:v ")
                }
            }
            if (!vidStabTransformFilter.isNullOrBlank()) {
                if (normalizedArgs.contains("-vf \"")) {
                    normalizedArgs = normalizedArgs.replaceFirst("-vf \"", "-vf \"$vidStabTransformFilter,")
                } else if (normalizedArgs.contains("-vf ")) {
                    normalizedArgs = normalizedArgs.replaceFirst(Regex("-vf\\s+(\\S+)"), "-vf \"$vidStabTransformFilter,$1\"")
                } else if (normalizedArgs.contains("-c:v ")) {
                    normalizedArgs = normalizedArgs.replaceFirst("-c:v ", "-vf \"$vidStabTransformFilter\" -c:v ")
                }
            }
            // Burn-in text subtitles safely only if input actually contains a subtitle stream
            if (wantBurnSubs && job.inputPath.isNotBlank() && File(job.inputPath).exists()) {
                val hasTextSub = try {
                    val subProbe = FFprobeKit.getMediaInformation(job.inputPath)
                    val sArr = subProbe.mediaInformation?.allProperties?.optJSONArray("streams")
                    var found = false
                    if (sArr != null) {
                        for (si in 0 until sArr.length()) {
                            val s = sArr.optJSONObject(si) ?: continue
                            if (s.optString("codec_type", "").equals("subtitle", true)) {
                                val cn = s.optString("codec_name", "").lowercase()
                                if (cn !in setOf("hdmv_pgs_subtitle", "dvd_subtitle", "dvb_subtitle")) {
                                    found = true
                                    break
                                }
                            }
                        }
                    }
                    found
                } catch (_: Throwable) { false }
                if (hasTextSub) {
                    val escSubIn = job.inputPath
                        .replace("\\", "\\\\")
                        .replace(":", "\\:")
                        .replace("'", "\\'")
                        .replace("[", "\\[")
                        .replace("]", "\\]")
                    val subFilter = if (decoupledStabUsed && decoupledTrimStartSec > 0.01) {
                        val offStr = String.format(Locale.US, "%.3f", decoupledTrimStartSec)
                        "setpts=PTS+$offStr/TB,subtitles='$escSubIn',setpts=PTS-STARTPTS"
                    } else {
                        "subtitles='$escSubIn'"
                    }
                    normalizedArgs = when {
                        normalizedArgs.contains("-vf \"") -> normalizedArgs.replaceFirst(Regex("-vf \"([^\"]*)\""), "-vf \"$1,$subFilter\"")
                        normalizedArgs.contains("-vf ") -> normalizedArgs.replaceFirst(Regex("-vf\\s+(\\S+)"), "-vf \"$1,$subFilter\"")
                        normalizedArgs.contains("-c:v ") -> normalizedArgs.replaceFirst("-c:v ", "-vf \"$subFilter\" -c:v ")
                        else -> normalizedArgs
                    }
                }
            }
            // Preserve accurate SDR BT.709 color tags for 8-bit & 10-bit SDR graded outputs (skip only genuine HDR PQ/HLG passthrough)
            val isExplicitHdrTag = normalizedArgs.contains("smpte2084") || normalizedArgs.contains("arib-std-b67") || normalizedArgs.contains("bt2020")
            val isGradedOr8Bit = normalizedArgs.contains("lut3d=") || !normalizedArgs.contains("yuv420p10le")
            if (isGradedOr8Bit && !isExplicitHdrTag && !normalizedArgs.contains("-colorspace")) {
                normalizedArgs = normalizedArgs.replaceFirst(
                    Regex("(-pix_fmt\\s+\\S+)"),
                    "$1 -color_primaries bt709 -color_trc bt709 -colorspace bt709 -color_range tv"
                )
            }
        }

        // Independent Hybrid Decode & Encode Preference with fast per-file compatibility check & Tier-2 runtime fallback
        jobFallbackReasons.remove(job.id)
        val hwPref = settingsPrefs.getString("hw_preference", "hw_fast") ?: "hw_fast"
        val defEngineMode = if (hwPref == "hw_fast") "hw" else "sw"
        val wantHwDecode = when {
            forceDecHw -> true
            forceDecSw -> false
            else -> (settingsPrefs.getString("decode_preference", defEngineMode) ?: defEngineMode) == "hw"
        }
        val wantHwEncode = when {
            forceEncHw -> true
            forceEncSw -> false
            else -> (settingsPrefs.getString("encode_preference", defEngineMode) ?: defEngineMode) == "hw"
        }

        val wantsSwOnlyFeature = forceSwJob ||
            normalizedArgs.contains("-crf 0") ||
            normalizedArgs.contains("lossless=1") ||
            normalizedArgs.contains("-lossless 1") ||
            Regex("(?<!\\S)-g\\s+1(?!\\d)").containsMatchIn(normalizedArgs) ||
            normalizedArgs.contains("yuv422p") ||
            (normalizedArgs.contains("-c:v libx264") && normalizedArgs.contains("yuv420p10le"))

        val deviceCaps = try {
            HardwareProfiler.getTelemetry(applicationContext, forceRefresh = false).optJSONObject("codecs")
        } catch (_: Throwable) { null }
        val wantsH264Enc = normalizedArgs.contains("-c:v libx264")
        val wantsHevcEnc = normalizedArgs.contains("-c:v libx265")
        val targetSupportsHwEncCodec = wantsH264Enc || wantsHevcEnc
        val hasTargetHwEnc = when {
            wantsHevcEnc -> deviceCaps?.optBoolean("hevcHwEncode", false) ?: true
            wantsH264Enc -> deviceCaps?.optBoolean("h264HwEncode", false) ?: true
            else -> false
        }

        fun isHwOutputHealthy(outPath: String): Boolean {
            val outFile = File(outPath)
            if (!outFile.exists() || outFile.length() < 4096L) return false
            if (!hasTrimOrSpeed && srcDurationMs >= 5000L) {
                val mmrOut = MediaMetadataRetriever()
                try {
                    mmrOut.setDataSource(outPath)
                    val outDur = mmrOut.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                    val outW = mmrOut.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                    val outH = mmrOut.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                    if (outW <= 0 || outH <= 0 || outDur < (srcDurationMs * 0.85).toLong() || outDur > (srcDurationMs * 1.15).toLong()) {
                        return false
                    }
                } catch (_: Throwable) {
                    return false
                } finally {
                    try { mmrOut.release() } catch (_: Throwable) {}
                }
            }
            return true
        }

        fun parseFpsRatio(raw: String): Double {
            val s = raw.trim()
            if (s.isBlank() || s == "0/0") return 0.0
            val parts = s.split("/")
            return if (parts.size == 2) {
                val n = parts[0].toDoubleOrNull() ?: 0.0
                val d = parts[1].toDoubleOrNull() ?: 1.0
                if (d > 0.0) n / d else 0.0
            } else {
                s.toDoubleOrNull() ?: 0.0
            }
        }

        // Tier-1 Fast Per-File Header/Stream Compatibility Check (~30-80ms, no slow full-file scan)
        var fileInCodec = ""
        var fileIsVfr = false
        var fileIs10BitOrHdr = false
        var fileColorMatrix = ""
        var fileColorRange = "" 
        var fileIsOdd = false
        var fileIsInterlaced = false
        var fileIsUnusualPix = false
        var fileHeaderCorrupt = false
        var deviceHasHwDecode = false

        val tier1ProbePath = if (decoupledStabUsed && decoupledStabTmpFile != null && decoupledStabTmpFile!!.exists()) {
            decoupledStabTmpFile!!.absolutePath
        } else {
            job.inputPath
        }
        if (isVideoReencode && tier1ProbePath.isNotBlank() && File(tier1ProbePath).exists()) {
            try {
                val probe = FFprobeKit.getMediaInformation(tier1ProbePath)
                val props = probe.mediaInformation?.allProperties
                val fmtObj = props?.optJSONObject("format")
                val probeScore = fmtObj?.optInt("probe_score", 0) ?: 0
                val durSec = fmtObj?.optString("duration", "0")?.toDoubleOrNull() ?: 0.0
                val streams = props?.optJSONArray("streams")
                var vStream: org.json.JSONObject? = null
                if (streams != null) {
                    for (si in 0 until streams.length()) {
                        val s = streams.optJSONObject(si) ?: continue
                        val att = s.optJSONObject("disposition")?.optInt("attached_pic", 0) ?: 0
                        if (s.optString("codec_type", "").equals("video", true) && att != 1) {
                            vStream = s
                            break
                        }
                    }
                }
                val probeLogsLow = (probe.allLogsAsString ?: "").lowercase()
                fileHeaderCorrupt = probeLogsLow.contains("corrupt") || probeLogsLow.contains("invalid data") ||
                    probeLogsLow.contains("moov atom not found") || probeLogsLow.contains("truncated") ||
                    probeLogsLow.contains("error while decoding") || File(job.inputPath).length() < 1024L ||
                    probeScore < 50 || durSec <= 0.1

                if (vStream != null) {
                    fileInCodec = vStream.optString("codec_name", "").lowercase()
                    val inW = vStream.optInt("width", 0)
                    val inH = vStream.optInt("height", 0)
                    if (srcWidth <= 0 && inW > 0) srcWidth = inW
                    if (srcHeight <= 0 && inH > 0) srcHeight = inH
                    val pixFmt = vStream.optString("pix_fmt", "").lowercase()
                    val fieldOrd = vStream.optString("field_order", "").lowercase()
                    val colorTrc = vStream.optString("color_transfer", "").lowercase()
                    val colorSpc = vStream.optString("color_space", "").lowercase()
                    val colorRng = vStream.optString("color_range", "").lowercase()
                    fileColorMatrix = when {
                        colorSpc.contains("2020") -> "bt2020"
                        colorSpc.contains("709") -> "bt709"
                        colorSpc.contains("170m") || colorSpc.contains("470") || colorSpc.contains("601") -> "bt601"
                        else -> ""
                    }
                    fileColorRange = when {
                        colorRng == "pc" || colorRng == "jpeg" || colorRng == "full" -> "pc"
                        colorRng == "tv" || colorRng == "mpeg" || colorRng == "limited" -> "tv"
                        else -> ""
                    }
                    val rFps = parseFpsRatio(vStream.optString("r_frame_rate", ""))
                    val avgFps = parseFpsRatio(vStream.optString("avg_frame_rate", ""))
                    val nbFrames = vStream.optString("nb_frames", "0").toLongOrNull() ?: 0L
                    val effAvgFps = if (avgFps > 0.0) avgFps else if (nbFrames > 0L && durSec > 0.2) (nbFrames.toDouble() / durSec) else 0.0
                    val isStdNtsc = (kotlin.math.abs(rFps - 23.976) < 0.06 || kotlin.math.abs(rFps - 29.97) < 0.06 || kotlin.math.abs(rFps - 59.94) < 0.06) &&
                        (kotlin.math.abs(rFps - effAvgFps) < 0.08)
                    fileIsVfr = (vStream.optString("avg_frame_rate", "").trim() == "0/0") ||
                        (rFps > 0.0 && effAvgFps > 0.0 && kotlin.math.abs(rFps - effAvgFps) > 0.12 && !isStdNtsc)
                    fileIsOdd = inW <= 0 || inH <= 0 || (inW % 2 != 0) || (inH % 2 != 0)
                    fileIsInterlaced = fieldOrd in setOf("tt", "bb", "tb", "bt")
                    fileIsUnusualPix = pixFmt.contains("422") || pixFmt.contains("444") || pixFmt.contains("gbr") || pixFmt.contains("rgb") || pixFmt.contains("12")
                    val is10Bit = pixFmt.contains("10")
                    fileIs10BitOrHdr = is10Bit || colorTrc.contains("smpte2084") || colorTrc.contains("arib-std-b67")
                    deviceHasHwDecode = when (fileInCodec) {
                        "h264" -> (deviceCaps?.optBoolean("h264HwDecode", false) == true) && (!is10Bit || (deviceCaps.optBoolean("h264_10bitHwDecode", false)))
                        "hevc" -> if (is10Bit) (deviceCaps?.optBoolean("hevc10bitHwDecode", false) == true) else ((deviceCaps?.optBoolean("hevcHwDecode", false) == true) || (deviceCaps?.optBoolean("hevc10bitHwDecode", false) == true))
                        "vp9" -> !is10Bit && (deviceCaps?.optBoolean("vp9HwDecode", false) == true)
                        "av1" -> !is10Bit && (deviceCaps?.optBoolean("av1HwDecode", false) == true)
                        else -> false
                    }
                }
            } catch (_: Throwable) {
                fileHeaderCorrupt = false
                deviceHasHwDecode = false
            }
        }

        // Determine per-stage compatibility & record exact human-readable fallback reasons
        val decReasons = mutableListOf<String>()
        val encReasons = mutableListOf<String>()
        var useHwDecode = isVideoReencode && wantHwDecode && !normalizedArgs.contains("-hwaccel")
        var useHwEncode = isVideoReencode && wantHwEncode

        val hasLut3dEarly = normalizedArgs.contains("lut3d=")
        if (useHwDecode) {
            if (isTwoPassStab) decReasons.add("2-pass stabilization requires Software decode")
            if (decoupledStabUsed) decReasons.add("Stabilization Stage 3 uses Software decode for reliability")
            if (hasLut3dEarly) decReasons.add("3D LUT color grading requires CPU RGB frames")
            if (fileHeaderCorrupt) decReasons.add("header corruption/truncation")
            if (fileIsOdd) decReasons.add("odd dimensions")
            if (fileIsInterlaced) decReasons.add("interlaced video")
            if (fileIsUnusualPix) decReasons.add("unsupported pixel format")
            if (fileIsVfr) decReasons.add("VFR timing")
            if (decReasons.isEmpty() && !deviceHasHwDecode) {
                decReasons.add("no HW decoder for ${fileInCodec.uppercase().ifBlank { "this codec" }}")
            }
            if (decReasons.isNotEmpty()) useHwDecode = false
        }

        if (useHwEncode) {
            if (isTwoPassStab) encReasons.add("2-pass stabilization requires Software encode")
            if (decoupledStabUsed) encReasons.add("Stabilization Stage 3 uses Software encode for reliability")
            if (isTwoPassAbr) encReasons.add("2-pass exact target size requires Software encode")
            else if (hasLut3dEarly && gradeEnginePref == "cpu" && !forceEncHw) encReasons.add("CPU Master Clean color grade selected")
            else if (forceSwJob) encReasons.add("per-clip Software override")
            else if (!targetSupportsHwEncCodec) encReasons.add("target codec has no HW encoder")
            else if (!hasTargetHwEnc) encReasons.add("device lacks ${if (wantsHevcEnc) "HEVC" else "H.264"} HW encoder")
            else if (wantsSwOnlyFeature) encReasons.add("Software-only preset flag")
            if (fileHeaderCorrupt) encReasons.add("header corruption/truncation")
            if (fileIsVfr && !hasLut3dEarly) encReasons.add("VFR video")
            if (fileIs10BitOrHdr && !hasLut3dEarly) encReasons.add("10-bit HDR")
            if (fileIsOdd) encReasons.add("odd dimensions")
            if (fileIsInterlaced) encReasons.add("interlaced video")
            if (fileIsUnusualPix) encReasons.add("unsupported pixel format")
            if (encReasons.isNotEmpty()) useHwEncode = false
        }

        fun updateFallbackReason(extraDec: String? = null, extraEnc: String? = null) {
            if (!extraDec.isNullOrBlank() && !decReasons.contains(extraDec)) decReasons.add(extraDec)
            if (!extraEnc.isNullOrBlank() && !encReasons.contains(extraEnc)) encReasons.add(extraEnc)
            val parts = mutableListOf<String>()
            if (wantHwDecode && decReasons.isNotEmpty()) parts.add("Decode HW → SW (${decReasons.joinToString(", ")})")
            if (wantHwEncode && encReasons.isNotEmpty()) parts.add("Encode HW → SW (${encReasons.joinToString(", ")})")
            val joined = parts.joinToString(" · ")
            if (joined.isNotBlank()) jobFallbackReasons[job.id] = joined else jobFallbackReasons.remove(job.id)
        }
        updateFallbackReason()

        val is4KVideo = maxOf(srcWidth, srcHeight) >= 2500
        val hasLut3d = normalizedArgs.contains("lut3d=")
        // Dedicated CPU Color Grade filtergraph pipeline (strictly separated from NativeGpuGradeEngine):
        // Enforces in_color_matrix/in_range -> format=gbrp16le (16-bit integer) -> lut3d -> out_color_matrix=bt709:out_range=tv
        if (hasLut3d) {
            normalizedArgs = FfmpegCommandRules.prepareCpuColorGradeArgs(
                args = normalizedArgs,
                inColorMatrix = fileColorMatrix,
                inColorRange = fileColorRange
            )
        }
        val isStabPipeline = isTwoPassStab || decoupledStabUsed
        val encodePerfTier = resolveEffectivePerfTier()
        val encodeFlagshipCool = (encodePerfTier == "flagship") && !isThermalThrottled()
        if (isVideoReencode && (is4KVideo || isStabPipeline || encodeFlagshipCool || encodePerfTier == "legacy")) {
            val safeFilterThreads = when {
                encodeFlagshipCool && !isStabPipeline -> 4
                encodePerfTier == "legacy" -> 1
                else -> 2
            }
            if (!normalizedArgs.contains("-filter_threads")) {
                normalizedArgs = normalizedArgs.replaceFirst(" -i ", " -filter_threads $safeFilterThreads -filter_complex_threads $safeFilterThreads -i ")
            }
            // Only downgrade 4K LUT interpolation to trilinear when 4K + 2-pass stabilization run together on 8-bit SDR
            // (always preserve tetrahedral on CPU Master Clean, non-stabilized 4K, and 10-bit/HDR/Log!)
            if (is4KVideo && isStabPipeline && hasLut3d && !fileIs10BitOrHdr && gradeEnginePref != "cpu") {
                normalizedArgs = normalizedArgs.replace(":interp=tetrahedral", ":interp=trilinear")
            }
            // Cap threads so at least half the cores stay free for Android/HyperOS UI (prevents ANR)
            val safeThreads = when {
                encodeFlagshipCool -> minOf(6, maxOf(4, cpuCoresAvail - 2))
                encodePerfTier == "legacy" -> 2
                else -> minOf(if (is4KVideo && isStabPipeline && hasLut3d) 3 else 4, maxOf(2, cpuCoresAvail / 2))
            }
            if (Regex("(?<!\\S)-threads\\s+\\d+").containsMatchIn(normalizedArgs)) {
                normalizedArgs = Regex("(?<!\\S)-threads\\s+(\\d+)").replace(normalizedArgs) { m ->
                    val curT = m.groupValues[1].toIntOrNull() ?: safeThreads
                    "-threads ${minOf(curT, safeThreads)}"
                }
            } else if (normalizedArgs.contains("-c:v ")) {
                normalizedArgs = normalizedArgs.replaceFirst("-c:v ", "-threads $safeThreads -c:v ")
            }
            // On ALL 4K software-decoded videos (HEVC, AV1/dav1d, VP9, H.264, ProRes), strictly cap pre-input decoder
            // threads to 2 so the decoder doesn't allocate 8-16 giant 4K frame buffers alongside the encoder/filters
            if (is4KVideo && !useHwDecode && normalizedArgs.contains(" -i ")) {
                val preInPart = normalizedArgs.substringBefore(" -i ")
                val postInPart = normalizedArgs.substringAfter(" -i ")
                val cappedPreIn = if (Regex("(?<!\\S)-threads\\s+\\d+").containsMatchIn(preInPart)) {
                    Regex("(?<!\\S)-threads\\s+\\d+").replace(preInPart, "-threads 2")
                } else {
                    "$preInPart -threads 2"
                }
                normalizedArgs = "$cappedPreIn -i $postInPart".replace(Regex("\\s+"), " ").trim()
            }
            if (!normalizedArgs.contains("-max_muxing_queue_size") && normalizedArgs.contains("-c:v ")) {
                normalizedArgs = normalizedArgs.replaceFirst("-c:v ", "-max_muxing_queue_size 1024 -c:v ")
            }
            if (is4KVideo && !useHwEncode) {
                normalizedArgs = FfmpegCommandRules.inject4kSwLookahead(normalizedArgs, isStabPipeline)
            }
        }

        if (useHwEncode) {
            val hwArgs = FfmpegCommandRules.buildMediaCodecHwArgs(normalizedArgs, wantsHevcEnc, srcWidth, srcHeight)

            val p2Prefix = when { decoupledStabUsed -> "Stage 3/3 · "; isTwoPassStab -> "Pass 2/2 · "; else -> "" }
            if (useHwDecode) {
                activePipelineMode = "${p2Prefix}Decode: Hardware · Encode: Hardware"
                jobPipelineModes[job.id] = activePipelineMode
                emitEvent("job_progress", job.id, maxOf(1, encodePctMin), 0f, "Starting HW Decode + HW Encode...")
                val hwFullArgs = Regex("(?<!\\S)-i\\s+").replaceFirst(hwArgs, "-hwaccel mediacodec -i ")
                val hwFullRes = executeFfmpegBlocking(job, hwFullArgs, pctMin = encodePctMin, pctMax = 99, passLabel = encodePassLabel, isHwAttempt = true)
                if (isJobCancelledDirect(job.id)) {
                    try { File(job.outputPath).delete() } catch (_: Throwable) {}
                    return Pair(false, "Cancelled by user")
                }
                if (hwFullRes.first && isHwOutputHealthy(job.outputPath)) {
                    return hwFullRes
                }
                // Tier-2 runtime catch: mid-file corruption/truncation or MediaCodec decode failure -> switch Decode to SW
                updateFallbackReason(extraDec = "mid-file error or MediaCodec decode failure")
                updateActiveNotification(maxOf(1, encodePctMin), true, "Waiting · Switching to Software", fallbackConvTitle())
                emitEvent("job_progress", job.id, maxOf(1, encodePctMin), 0f, "HW decode fallback · Retrying with Software decode...")
                try { File(job.outputPath).delete() } catch (_: Throwable) {}
            }

            activePipelineMode = "${p2Prefix}Decode: Software · Encode: Hardware"
            jobPipelineModes[job.id] = activePipelineMode
            emitEvent("job_progress", job.id, maxOf(1, encodePctMin), 0f, "Starting SW Decode + HW Encode...")
            val hwRes = executeFfmpegBlocking(job, hwArgs, pctMin = encodePctMin, pctMax = 99, passLabel = encodePassLabel, isHwAttempt = true)
            if (isJobCancelledDirect(job.id)) {
                try { File(job.outputPath).delete() } catch (_: Throwable) {}
                return Pair(false, "Cancelled by user")
            }
            if (hwRes.first && isHwOutputHealthy(job.outputPath)) {
                return hwRes
            }
            // Tier-2 runtime catch: MediaCodec encode glitch or mid-file failure -> fall back to Software CPU
            updateFallbackReason(extraEnc = if (hwRes.first) "output glitch detected" else "MediaCodec encode error")
            updateActiveNotification(maxOf(1, encodePctMin), true, "Waiting · Switching to Software", fallbackConvTitle())
            emitEvent("job_progress", job.id, maxOf(1, encodePctMin), 0f, "Hardware encode fallback · Switching to Software CPU...")
            try { File(job.outputPath).delete() } catch (_: Throwable) {}
            useHwDecode = false
        }

        // Low-end device auto-tuning: use veryfast preset on software fallback when user hasn't customized settings
        if (settingsPrefs.getBoolean("is_low_end_device", false) && !settingsPrefs.getBoolean("user_customized_settings", false)) {
            if (normalizedArgs.contains("-c:v libx264") || normalizedArgs.contains("-c:v libx265")) {
                normalizedArgs = normalizedArgs.replace(Regex("-preset\\s+medium\\b"), "-preset veryfast")
            }
        }

        val p2SwPrefix = when { decoupledStabUsed -> "Stage 3/3 · "; isTwoPassStab -> "Pass 2/2 · "; else -> "" }
        if (!(isVideoReencode && useHwDecode)) {
            activePipelineMode = when {
                normalizedArgs.contains("-c copy") || (normalizedArgs.contains("-c:v copy") && normalizedArgs.contains("-c:a copy")) -> "Video: Copy · Audio: Copy (Direct)"
                normalizedArgs.contains("-c:v copy") && normalizedArgs.contains("-an") -> "Video: Copy · Audio: Muted"
                normalizedArgs.contains("-c:v copy") -> "Video: Copy · Audio: Software"
                else -> if (job.mediaType.equals("audio", ignoreCase = true)) "Decode: Software · Encode: Software (Audio)" else "${p2SwPrefix}Decode: Software · Encode: Software"
            }
            jobPipelineModes[job.id] = activePipelineMode
            emitEvent("job_progress", job.id, maxOf(1, encodePctMin), 0f, activePipelineMode)
        }
        // Keep 2 CPU cores free on heavy SW video re-encodes when user didn't explicitly pin -threads
        // Put -threads right before -c:v (output option) so libx264/libx265/libsvtav1 encoder threads are actually capped
        if (isVideoReencode && !Regex("(?<!\\S)-threads\\s+\\d+").containsMatchIn(normalizedArgs) && normalizedArgs.contains("-c:v ")) {
            val safeSwThreads = maxOf(2, cpuCoresAvail - 2)
            normalizedArgs = normalizedArgs.replaceFirst("-c:v ", "-threads $safeSwThreads -c:v ")
        }

        // Universal FFmpeg command sanitizer for AV1, VP9, 24-bit Audio, and MP4/Opus muxing
        var safeArgs = normalizedArgs
            .replace("-sample_fmt s24", "-sample_fmt s32 -bits_per_raw_sample 24")
            .replace("-deadline realtime", "-deadline good -cpu-used 5 -row-mt 1")

        if (safeArgs.contains("libsvtav1")) {
            // SVT-AV1 requires numeric presets (0-13), not x264 string names, and rejects yuv422p / -tune / -profile:v / -refs / -bf
            safeArgs = safeArgs
                .replace(Regex("-preset\\s+(ultrafast|superfast|veryfast)"), "-preset 9")
                .replace(Regex("-preset\\s+(faster|fast)"), "-preset 8")
                .replace(Regex("-preset\\s+medium"), if (is4KVideo) "-preset 8" else "-preset 6")
                .replace(Regex("-preset\\s+(slow|slower|veryslow)"), if (is4KVideo) "-preset 7" else "-preset 5")
                .replace(Regex("-tune\\s+\\S+"), "")
                .replace(Regex("-profile:v\\s+\\S+"), "")
                .replace(Regex("-level:v\\s+\\S+"), "")
                .replace(Regex("-refs\\s+\\d+"), "")
                .replace(Regex("-bf\\s+\\d+"), "")
                .replace(Regex("-pix_fmt\\s+yuv422p\\b"), "-pix_fmt yuv420p")
            // Bound SVT-AV1 lookahead & logical processors (lp) so 4K/stabilized AV1 never OOMs or stalls on Android
            val svtLp = when {
                encodeFlagshipCool -> minOf(6, maxOf(4, cpuCoresAvail - 2))
                encodePerfTier == "legacy" -> 2
                else -> minOf(if (is4KVideo) 3 else 4, maxOf(2, cpuCoresAvail / 2))
            }
            val svtLookahead = if (is4KVideo || isStabPipeline) 8 else 16
            val svtExtra = "lp=$svtLp:lookahead=$svtLookahead:fast-decode=1"
            if (!safeArgs.contains("-svtav1-params")) {
                safeArgs = safeArgs.replaceFirst("libsvtav1", "libsvtav1 -svtav1-params $svtExtra")
            } else if (!safeArgs.contains("lookahead=")) {
                safeArgs = Regex("-svtav1-params\\s+(\\S+)").replaceFirst(safeArgs, "-svtav1-params \$1:$svtExtra")
            }
            safeArgs = safeArgs.replace(Regex("\\s+"), " ").trim()
        }
        if (safeArgs.contains("libvpx-vp9")) {
            // VP9 uses -b:v 0 ONLY in CRF/CQ mode; in CBR/VBR bitrate mode preserve user's -b:v!
            val vp9HasExplicitBitrate = Regex("(?<!\\S)-b:v\\s+(?!0\\b)\\S+").containsMatchIn(safeArgs)
            val vp9Tiles = if (is4KVideo) " -tile-columns 2 -lag-in-frames 8" else " -tile-columns 1 -lag-in-frames 12"
            val vp9PresetRepl = (if (vp9HasExplicitBitrate) "-deadline good -cpu-used 5 -row-mt 1" else "-b:v 0 -deadline good -cpu-used 5 -row-mt 1") + vp9Tiles
            safeArgs = safeArgs
                .replace(Regex("-preset\\s+\\S+"), vp9PresetRepl)
                .replace(Regex("-tune\\s+\\S+"), "")
                .replace(Regex("-refs\\s+\\d+"), "")
                .replace(Regex("-bf\\s+\\d+"), "")
                .replace("yuv422p", "yuv420p")
            if (!vp9HasExplicitBitrate && !safeArgs.contains("-b:v 0")) {
                safeArgs = safeArgs.replace("libvpx-vp9", "libvpx-vp9 -b:v 0 -deadline good -cpu-used 5 -row-mt 1$vp9Tiles")
            } else if (!safeArgs.contains("-lag-in-frames")) {
                safeArgs = safeArgs.replace("libvpx-vp9", "libvpx-vp9$vp9Tiles")
            }
            if (safeArgs.contains("yuv420p10le") && !safeArgs.contains("-profile:v")) {
                safeArgs = safeArgs.replace("libvpx-vp9", "libvpx-vp9 -profile:v 2")
            }
            safeArgs = safeArgs.replace(Regex("\\s+"), " ").trim()
        }
        if (safeArgs.contains("libopus") && (job.outputPath.endsWith(".mp4", ignoreCase = true) || job.outputPath.endsWith(".mov", ignoreCase = true)) && !safeArgs.contains("-strict -2")) {
            safeArgs = safeArgs.replace("-c:a libopus", "-strict -2 -c:a libopus")
        }

        if (Regex("\\b(https?|ftps?|rtmps?|rtsp|tcp|udp|srt|smb|sftp|file)://|\\b(pipe|fd|subfile|crypto|data):", RegexOption.IGNORE_CASE).containsMatchIn(safeArgs)) {
            return Pair(false, "Blocked non-offline network protocol in FFmpeg arguments")
        }

        // Native 2-Pass Exact Target Size ABR (libx264 & libx265)
        if (isTwoPassAbr && !isTwoPassStab && (safeArgs.contains("libx264") || safeArgs.contains("libx265"))) {
            val isHevc2p = safeArgs.contains("libx265")
            val passLogPrefix = File(cacheDir, "cv_2pass_${job.id}_${System.currentTimeMillis()}").absolutePath
            val escapedLog = passLogPrefix.replace("\\", "/").replace("'", "\\'")
            val escapedOut = job.outputPath.replace("\\", "\\\\").replace("\"", "\\\"")
            val outQuoted = "\"$escapedOut\""
            try {
                // Build Pass 1 command: strip audio & movflags, add pass 1 stats, output to /dev/null
                var p1Args = safeArgs
                    .replace(Regex("-c:a\\s+\\S+(?:\\s+-b:a\\s+\\S+)?"), "-an")
                    .replace(Regex("-b:a\\s+\\S+"), "")
                    .replace(Regex("-ar\\s+\\S+"), "")
                    .replace(Regex("-ac\\s+\\S+"), "")
                    .replace(Regex("-af\\s+(?:\"[^\"]*\"|'[^']*'|\\S+)"), "")
                    .replace(Regex("-movflags\\s+\\S+"), "")
                if (p1Args.contains(outQuoted)) {
                    p1Args = p1Args.replace(outQuoted, "-f null /dev/null")
                } else if (p1Args.contains("\"${job.outputPath}\"")) {
                    p1Args = p1Args.replace("\"${job.outputPath}\"", "-f null /dev/null")
                } else {
                    p1Args = p1Args.replace(job.outputPath, "-f null /dev/null")
                }
                if (isHevc2p) {
                    val p1Param = "pass=1:stats=$escapedLog.log"
                    val x265Match = Regex("-x265-params\\s+(?:\"([^\"]*)\"|(\\S+))").find(p1Args)
                    p1Args = if (x265Match != null) {
                        val existing = x265Match.groupValues[1].ifBlank { x265Match.groupValues[2] }
                        p1Args.replaceRange(x265Match.range, "-x265-params \"$existing:$p1Param\"")
                    } else {
                        p1Args.replaceFirst("-c:v libx265", "-c:v libx265 -x265-params \"$p1Param\"")
                    }
                } else {
                    p1Args = p1Args.replaceFirst("-c:v libx264", "-c:v libx264 -pass 1 -passlogfile \"$escapedLog\"")
                }
                p1Args = (if (p1Args.contains("-nostdin")) p1Args else "-nostdin $p1Args").replace(Regex("\\s+"), " ").trim()

                activePipelineMode = "Pass 1/2 · Exact Target Analysis (CPU)"
                jobPipelineModes[job.id] = activePipelineMode
                emitEvent("job_progress", job.id, 1, 0f, activePipelineMode)
                val p1Res = executeFfmpegBlocking(job, p1Args, pctMin = 0, pctMax = 42, passLabel = "Pass 1/2")
                if (isJobCancelledDirect(job.id)) {
                    try { File(job.outputPath).delete() } catch (_: Throwable) {}
                    return Pair(false, "Cancelled by user")
                }
                if (!p1Res.first) {
                    return Pair(false, "Target Compressor Pass 1 failed: ${p1Res.second}")
                }

                // Build Pass 2 command: full audio + faststart + pass 2 stats -> final output
                var p2Args = safeArgs
                if (isHevc2p) {
                    val p2Param = "pass=2:stats=$escapedLog.log"
                    val x265Match = Regex("-x265-params\\s+(?:\"([^\"]*)\"|(\\S+))").find(p2Args)
                    p2Args = if (x265Match != null) {
                        val existing = x265Match.groupValues[1].ifBlank { x265Match.groupValues[2] }
                        p2Args.replaceRange(x265Match.range, "-x265-params \"$existing:$p2Param\"")
                    } else {
                        p2Args.replaceFirst("-c:v libx265", "-c:v libx265 -x265-params \"$p2Param\"")
                    }
                } else {
                    p2Args = p2Args.replaceFirst("-c:v libx264", "-c:v libx264 -pass 2 -passlogfile \"$escapedLog\"")
                }
                p2Args = (if (p2Args.contains("-nostdin")) p2Args else "-nostdin $p2Args").replace(Regex("\\s+"), " ").trim()

                activePipelineMode = "Pass 2/2 · Exact Target Encode (CPU)"
                jobPipelineModes[job.id] = activePipelineMode
                updateActiveNotification(42, false, "Pass 2/2 · Exact target encode...")
                emitEvent("job_progress", job.id, 42, 0f, activePipelineMode)
                return executeFfmpegBlocking(job, p2Args, pctMin = 42, pctMax = 99, passLabel = "Pass 2/2")
            } finally {
                try {
                    val basePrefix = File(passLogPrefix).name
                    cacheDir.listFiles()?.forEach { f ->
                        if (f.name.startsWith(basePrefix)) {
                            try { f.delete() } catch (_: Throwable) {}
                        }
                    }
                } catch (_: Throwable) {}
            }
        }
        // Hybrid Mode: Hardware Decode + Software Encode (uses fully sanitized safeArgs for AV1/VP9/Opus safety)
        if (isVideoReencode && useHwDecode) {
            activePipelineMode = "${p2SwPrefix}Decode: Hardware · Encode: Software"
            jobPipelineModes[job.id] = activePipelineMode
            emitEvent("job_progress", job.id, maxOf(1, encodePctMin), 0f, "Starting HW Decode + SW Encode...")
            val hwDecSwEncArgs = Regex("(?<!\\S)-i\\s+").replaceFirst(safeArgs, "-hwaccel mediacodec -i ")
            val hybridHardened = if (hwDecSwEncArgs.contains("-nostdin")) hwDecSwEncArgs else "-nostdin $hwDecSwEncArgs"
            val hybridRes = executeFfmpegBlocking(job, hybridHardened, pctMin = encodePctMin, pctMax = 99, passLabel = encodePassLabel, isHwAttempt = true)
            if (isJobCancelledDirect(job.id)) {
                try { File(job.outputPath).delete() } catch (_: Throwable) {}
                return Pair(false, "Cancelled by user")
            }
            if (hybridRes.first && isHwOutputHealthy(job.outputPath)) {
                return hybridRes
            }
            // Tier-2 runtime catch for mid-file corruption/truncation during HW decode -> clean retry on SW decode
            updateFallbackReason(extraDec = "mid-file error or MediaCodec decode failure")
            activePipelineMode = "${p2SwPrefix}Decode: Software · Encode: Software"
            jobPipelineModes[job.id] = activePipelineMode
            updateActiveNotification(maxOf(1, encodePctMin), true, "Waiting · Switching to Software", fallbackConvTitle())
                emitEvent("job_progress", job.id, maxOf(1, encodePctMin), 0f, "HW decode fallback · Retrying with Software decode...")
            try { File(job.outputPath).delete() } catch (_: Throwable) {}
        }

        val hardenedArgs = if (safeArgs.contains("-nostdin")) safeArgs else "-nostdin $safeArgs"
        val firstZeroTimeout = when {
            isTwoPassStab -> 45_000L
            safeArgs.contains("libsvtav1") -> 60_000L
            else -> 0L
        }
        val firstRes = executeFfmpegBlocking(job, hardenedArgs, pctMin = encodePctMin, pctMax = 99, passLabel = encodePassLabel, isStabTransform = isTwoPassStab, zeroFrameTimeoutMs = firstZeroTimeout)
        if (firstRes.first) return firstRes

        var usedSafeStabFallback = false
        // Tier-2 automatic safe-mode retry if Pass 2/2 vidstabtransform stalled or failed
        if (isTwoPassStab && !isJobCancelledDirect(job.id) && !queuePaused.get() && !vidStabTransformFilter.isNullOrBlank() && !vidStabSafeFallbackFilter.isNullOrBlank() && hardenedArgs.contains(vidStabTransformFilter!!)) {
            usedSafeStabFallback = true
            try { File(job.outputPath).delete() } catch (_: Throwable) {}
            try { FFmpegKitConfig.clearSessions() } catch (_: Throwable) {}
            try { System.gc() } catch (_: Throwable) {}
            delay(300L)
            activePipelineMode = "Pass 2/2 · Safe Stabilization Retry"
            jobPipelineModes[job.id] = activePipelineMode
            updateActiveNotification(maxOf(1, encodePctMin), true, "Pass 2/2 · Retrying safe stabilization...")
            emitEvent("job_progress", job.id, maxOf(1, encodePctMin), 0f, "Pass 2/2 · Retrying safe stabilization...")
            var safeStabPass2Args = hardenedArgs
                .replace(vidStabTransformFilter!!, vidStabSafeFallbackFilter!!)
                .replace(Regex("-filter_threads\\s+\\d+"), "-filter_threads 1")
                .replace(Regex("-filter_complex_threads\\s+\\d+"), "-filter_complex_threads 1")
                .replace(Regex("(?<!\\S)-threads\\s+\\d+"), "-threads 2")
            val retryRes = executeFfmpegBlocking(job, safeStabPass2Args, pctMin = encodePctMin, pctMax = 99, passLabel = encodePassLabel, isStabTransform = true)
            if (retryRes.first) return retryRes
        }

        // Automatic fallback if libsvtav1 is missing/unsupported/stalled -> try libaom-av1 (4K-safe tiles & lag), then av1_mediacodec
        if (safeArgs.contains("libsvtav1")) {
            val av1BaseArgs = if (usedSafeStabFallback && !vidStabTransformFilter.isNullOrBlank() && !vidStabSafeFallbackFilter.isNullOrBlank()) {
                safeArgs.replace(vidStabTransformFilter!!, vidStabSafeFallbackFilter!!)
            } else safeArgs
            try { File(job.outputPath).delete() } catch (_: Throwable) {}
            val aomArgs = FfmpegCommandRules.buildLibaomFallbackArgs(av1BaseArgs, is4KVideo)
            val aomRes = executeFfmpegBlocking(job, aomArgs, pctMin = encodePctMin, pctMax = 99, passLabel = encodePassLabel, isStabTransform = isTwoPassStab, zeroFrameTimeoutMs = 60_000L)
            if (aomRes.first) return aomRes

            try { File(job.outputPath).delete() } catch (_: Throwable) {}
            val mcArgs = FfmpegCommandRules.buildAv1MediaCodecFallbackArgs(av1BaseArgs, srcWidth, srcHeight)
            val mcRes = executeFfmpegBlocking(job, mcArgs, pctMin = encodePctMin, pctMax = 99, passLabel = encodePassLabel, isHwAttempt = true)
            if (mcRes.first) return mcRes

            return Pair(false, "AV1 encode failed.\n• libsvtav1: ${firstRes.second.takeLast(180)}\n• libaom-av1: ${aomRes.second.takeLast(180)}\n• av1_mediacodec: ${mcRes.second.takeLast(180)}")
        }

        // Automatic fallback if 10-bit pixel format is rejected by encoder (e.g. 8-bit x264 or VP9 build) -> retry with 8-bit yuv420p
        if (safeArgs.contains("yuv420p10le") && (safeArgs.contains("libx264") || safeArgs.contains("libvpx-vp9"))) {
            try { File(job.outputPath).delete() } catch (_: Throwable) {}
            val bit8Args = safeArgs.replace("yuv420p10le", "yuv420p").replace("-profile:v 2", "").replace("-profile:v high10", "-profile:v high")
            val bit8Res = executeFfmpegBlocking(job, bit8Args)
            if (bit8Res.first) return bit8Res
        }

        return firstRes
    }

    private fun resolveRealDurationMs(path: String, existingMs: Long): Long {
        if (existingMs > 0L) return existingMs
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(path)
            mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (_: Throwable) {
            0L
        } finally {
            try { mmr.release() } catch (_: Throwable) {}
        }
    }

    private suspend fun executeFfmpegBlocking(
        job: JobEntity,
        resolvedCmdArgs: String,
        pctMin: Int = 0,
        pctMax: Int = 99,
        passLabel: String = "",
        isHwAttempt: Boolean = false,
        isStabTransform: Boolean = false,
        zeroFrameTimeoutMs: Long = 0L
    ): Pair<Boolean, String> = suspendCancellableCoroutine { cont ->
        activeFfmpegCont = cont
        val realDurationMs = resolveRealDurationMs(job.inputPath, job.durationMs)
        if (realDurationMs > 0L && job.durationMs <= 0L) {
            serviceScope.launch {
                try {
                    val dao = VaultDatabase.getInstance(applicationContext).jobDao()
                    dao.getJobById(job.id)?.let { cur ->
                        dao.upsertJob(cur.copy(durationMs = realDurationMs))
                    }
                } catch (_: Throwable) {}
            }
        }
        val durationMs = realDurationMs.coerceAtLeast(1L)
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val outFileRef = File(job.outputPath)

        val lastAdvanceWallMs = java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())
        val lastTimeMsRef = java.util.concurrent.atomic.AtomicLong(-1L)
        val lastFrameRef = java.util.concurrent.atomic.AtomicLong(-1L)
        val lastOutBytesRef = java.util.concurrent.atomic.AtomicLong(0L)
        val lastPctRef = java.util.concurrent.atomic.AtomicInteger(maxOf(pctMin, jobMaxPctMap[job.id] ?: pctMin))
        val lastNotifMsRef = java.util.concurrent.atomic.AtomicLong(0L)
        val lastNotifPctRef = java.util.concurrent.atomic.AtomicInteger(-1)
        val lastEmitMsRef = java.util.concurrent.atomic.AtomicLong(0L)
        val stalledUiReported = java.util.concurrent.atomic.AtomicBoolean(false)
        val watchdogTimedOut = java.util.concurrent.atomic.AtomicBoolean(false)
        var watchdogJob: kotlinx.coroutines.Job? = null
        val liveLogRing = java.util.concurrent.ConcurrentLinkedDeque<String>()

        try {
            outFileRef.parentFile?.mkdirs()
            val sess = FFmpegKit.executeAsync(
                resolvedCmdArgs,
                { session ->
                    try { watchdogJob?.cancel() } catch (_: Throwable) {}
                    if (watchdogTimedOut.get()) return@executeAsync
                    val rc = session.returnCode
                    val ok = ReturnCode.isSuccess(rc)
                    val rawLogs = try { session.allLogsAsString?.trim().orEmpty() } catch (_: Throwable) { "" }
                    val ringLogs = try { liveLogRing.joinToString("\n").trim() } catch (_: Throwable) { "" }
                    val rawStack = try { session.failStackTrace?.trim().orEmpty() } catch (_: Throwable) { "" }
                    val err = if (ok || ReturnCode.isCancel(rc)) "" else {
                        val fullDiag = when {
                            rawLogs.isNotBlank() -> rawLogs
                            ringLogs.isNotBlank() -> ringLogs
                            rawStack.isNotBlank() -> rawStack
                            else -> "FFmpeg failed (code $rc)"
                        }
                        val logTag = if (isStabTransform || passLabel.startsWith("Pass 1")) "stab_fail" else "engine_fail"
                        writeEngineDiagLog(
                            job = job,
                            tag = logTag,
                            command = resolvedCmdArgs,
                            details = "ReturnCode: $rc\nPass: $passLabel\nPipeline: $activePipelineMode\n\nFFmpeg Logs:\n$fullDiag"
                        )
                        fullDiag.takeLast(800)
                    }
                    if (activeFfmpegCont === cont) activeFfmpegCont = null
                    if (cont.isActive) cont.resumeWith(Result.success(Pair(ok, err)))
                },
                { log ->
                    try {
                        val msg = log?.message?.trim().orEmpty()
                        if (msg.isNotBlank()) {
                            liveLogRing.addLast(msg)
                            while (liveLogRing.size > 30) liveLogRing.pollFirst()
                        }
                    } catch (_: Throwable) {}
                },
                { stats ->
                    try {
                        val timeMs = stats.time.toLong().coerceAtLeast(0L)
                        val frameNum = stats.videoFrameNumber.toLong()
                        val rawFrac = if (realDurationMs > 0L) {
                            (timeMs.toDouble() / durationMs.toDouble()).coerceIn(0.0, 1.0)
                        } else 0.0
                        val span = (pctMax - pctMin).coerceAtLeast(1)
                        val mappedPct = (pctMin + (rawFrac * span).toInt()).coerceIn(pctMin, pctMax)
                        val prevPct = jobMaxPctMap[job.id] ?: 0
                        val pct = maxOf(prevPct, mappedPct)
                        jobMaxPctMap[job.id] = pct
                        lastPctRef.set(pct)
                        val outBytes = try {
                            if (passLabel == "Pass 1/2" || passLabel == "Stage 2/3") 0L
                            else if (outFileRef.exists()) outFileRef.length() else stats.size
                        } catch (_: Throwable) { 0L }

                        val now = System.currentTimeMillis()
                        val fps = stats.videoFps
                        val speed = String.format(Locale.US, "%.2fx", stats.speed)
                        val moved = (timeMs > lastTimeMsRef.get()) ||
                            (frameNum > lastFrameRef.get() && frameNum > 0L) ||
                            (outBytes > lastOutBytesRef.get() + 4096L)
                        if (moved) {
                            lastAdvanceWallMs.set(now)
                            lastTimeMsRef.set(maxOf(lastTimeMsRef.get(), timeMs))
                            if (frameNum > 0L) lastFrameRef.set(maxOf(lastFrameRef.get(), frameNum))
                            lastOutBytesRef.set(maxOf(lastOutBytesRef.get(), outBytes))
                            if (fps >= 0.05f && stalledUiReported.getAndSet(false)) {
                                // Force immediate notification sync back to active running state
                                lastNotifPctRef.set(-1)
                                lastNotifMsRef.set(0L)
                            }
                        }

                        activeLastFps = fps
                        activeLastSpeed = speed
                        val silentMs = now - lastAdvanceWallMs.get()
                        val isZeroFpsWaiting = (fps < 0.05f && silentMs >= 3_000L) || silentMs >= 4_000L
                        if (isZeroFpsWaiting) {
                            val firstWait = stalledUiReported.compareAndSet(false, true)
                            if (firstWait || now - lastNotifMsRef.get() >= 2_000L) {
                                lastNotifMsRef.set(now)
                                lastNotifPctRef.set(pct)
                                val waitSec = (silentMs / 1000L).coerceAtLeast(1L)
                                updateActiveNotification(
                                    pct,
                                    true,
                                    formatActiveNotifStatus(pct, 0f, "0.00x", passLabel, isWaiting = true, waitSec = waitSec),
                                    waitingConvTitle(pct)
                                )
                            }
                        } else if ((pct != lastNotifPctRef.get() && now - lastNotifMsRef.get() >= 750L) ||
                            (now - lastNotifMsRef.get() >= 1_500L) || pct >= 99) {
                            lastNotifMsRef.set(now)
                            lastNotifPctRef.set(pct)
                            updateActiveNotification(
                                pct,
                                false,
                                formatActiveNotifStatus(pct, fps, speed, passLabel, isWaiting = false)
                            )
                        }
                        if (now - lastEmitMsRef.get() >= 280L || pct >= 99) {
                            lastEmitMsRef.set(now)
                            val uiSpeed = if (isZeroFpsWaiting) "Waiting · 0.00x" else speed
                            emitEvent("job_progress", job.id, pct, if (isZeroFpsWaiting) 0f else fps, uiSpeed, outBytes, timeMs, realDurationMs)
                        }
                        if (now - lastDbTickMs >= 350L) {
                            lastDbTickMs = now
                            serviceScope.launch {
                                try {
                                    val dao = VaultDatabase.getInstance(applicationContext).jobDao()
                                    dao.getJobById(job.id)?.let { cur ->
                                        if (cur.status == "RUNNING") {
                                            dao.upsertJob(cur.copy(progressPct = pct, fps = fps, speed = speed, durationMs = if (realDurationMs > 0L) realDurationMs else cur.durationMs, updatedAt = now))
                                        }
                                    }
                                } catch (_: Throwable) {}
                            }
                        }
                    } catch (_: Throwable) {}
                }
            )
            activeSession = sess
            currentActiveSession = sess

            // Stall watchdog: honestly drops telemetry to 0.0 fps & updates notification when engine waits/stalls,
            // and auto-recovers hung MediaCodec HW pipelines after 18s by falling back to Software CPU.
            val hardTimeoutMs = if (isHwAttempt) 18_000L else 300_000L
            watchdogJob = serviceScope.launch {
                while (cont.isActive && !watchdogTimedOut.get()) {
                    delay(2000L)
                    if (!cont.isActive) break
                    val now = System.currentTimeMillis()
                    val silentMs = now - lastAdvanceWallMs.get()
                    if (silentMs >= 4_000L || (activeLastFps < 0.05f && silentMs >= 3_000L)) {
                        val curPct = lastPctRef.get()
                        val curTime = lastTimeMsRef.get().coerceAtLeast(0L)
                        val curBytes = lastOutBytesRef.get()
                        val waitSec = (silentMs / 1000L).coerceAtLeast(1L)
                        activeLastFps = 0f
                        activeLastSpeed = "0.00x"
                        lastNotifMsRef.set(now)
                        lastNotifPctRef.set(curPct)
                        updateActiveNotification(
                            curPct,
                            true,
                            formatActiveNotifStatus(curPct, 0f, "0.00x", passLabel, isWaiting = true, waitSec = waitSec),
                            waitingConvTitle(curPct)
                        )
                        val firstStall = stalledUiReported.compareAndSet(false, true)
                        emitEvent(
                            "job_progress",
                            job.id,
                            curPct,
                            0f,
                            if (silentMs >= 10_000L) "Stalled · 0.00x" else "Waiting · 0.00x",
                            curBytes,
                            curTime,
                            realDurationMs
                        )
                        if (firstStall) {
                            try {
                                val dao = VaultDatabase.getInstance(applicationContext).jobDao()
                                dao.getJobById(job.id)?.let { cur ->
                                    if (cur.status == "RUNNING") {
                                        dao.upsertJob(cur.copy(progressPct = curPct, fps = 0f, speed = "0.00x", updatedAt = now))
                                    }
                                }
                            } catch (_: Throwable) {}
                        }
                    }
                    val effZeroTimeout = if (zeroFrameTimeoutMs > 0L) zeroFrameTimeoutMs else if (isStabTransform) 35_000L else 0L
                    val zeroFrameStalled = effZeroTimeout > 0L && lastFrameRef.get() <= 0L && lastTimeMsRef.get() <= 0L && silentMs >= effZeroTimeout
                    val midStabStalled = isStabTransform && silentMs >= 35_000L
                    if (silentMs >= hardTimeoutMs || zeroFrameStalled || midStabStalled) {
                        if (watchdogTimedOut.compareAndSet(false, true)) {
                            try { FFmpegKit.cancel(sess.sessionId) } catch (_: Throwable) {}
                            // Wait up to 3s for native FFmpegKit session to finish tearing down before any retry starts
                            var waited = 0
                            while (waited < 3000) {
                                val stName = try { sess.state?.name ?: "" } catch (_: Throwable) { "" }
                                if (stName == "COMPLETED" || stName == "FAILED") break
                                try { delay(250L) } catch (_: Throwable) {}
                                waited += 250
                            }
                            val tailLog = try { liveLogRing.toList().takeLast(6).joinToString(" | ").takeLast(260) } catch (_: Throwable) { "" }
                            val stallTag = if (isStabTransform) "stab_stall" else "engine_stall"
                            writeEngineDiagLog(
                                job = job,
                                tag = stallTag,
                                command = resolvedCmdArgs,
                                details = "Watchdog Timeout (silentMs=${silentMs}ms, lastFrame=${lastFrameRef.get()}, lastTimeMs=${lastTimeMsRef.get()})\nPass: $passLabel\nPipeline: $activePipelineMode\n\nLive Log Tail:\n" + liveLogRing.toList().joinToString("\n")
                            )
                            val reason = when {
                                isHwAttempt -> "Hardware pipeline stalled (no progress for 18s) — switching to Software CPU"
                                zeroFrameStalled -> "Engine stalled at 0 frames for ${effZeroTimeout / 1000L}s" + (if (tailLog.isNotBlank()) " ($tailLog)" else "")
                                midStabStalled -> "Stabilization stalled mid-pass (no progress for 35s)" + (if (tailLog.isNotBlank()) " ($tailLog)" else "")
                                else -> "Conversion stalled with no progress for 5 minutes" + (if (tailLog.isNotBlank()) " ($tailLog)" else "")
                            }
                            if (cont.isActive) cont.resumeWith(Result.success(Pair(false, reason)))
                        }
                        break
                    }
                }
            }
            cont.invokeOnCancellation {
                if (activeFfmpegCont === cont) activeFfmpegCont = null
                try { watchdogJob?.cancel() } catch (_: Throwable) {}
            }
        } catch (t: Throwable) {
            try { watchdogJob?.cancel() } catch (_: Throwable) {}
            writeEngineDiagLog(
                job = job,
                tag = "engine_exc",
                command = resolvedCmdArgs,
                details = "Exception: ${t.javaClass.simpleName}: ${t.message}\nPass: $passLabel\nPipeline: $activePipelineMode"
            )
            if (cont.isActive) {
                cont.resumeWith(Result.success(Pair(false, "${t.javaClass.simpleName}: ${t.message}")))
            }
        }
    }

    private fun resolveEffectivePerfTier(): String {
        val rawTier = try { BuildConfig.VAULT_PERF_TIER } catch (_: Throwable) { "universal" }
        if (rawTier != "universal") return rawTier
        val is64 = try { Build.SUPPORTED_64_BIT_ABIS.isNotEmpty() } catch (_: Throwable) { false }
        if (!is64) return "legacy"
        val totalRamMb = try {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            val mi = android.app.ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            mi.totalMem / (1024L * 1024L)
        } catch (_: Throwable) { 0L }
        return if (Build.VERSION.SDK_INT >= 34 && totalRamMb >= 7500L) "flagship" else "standard"
    }

    private fun isThermalThrottled(): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                pm.currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE
            } else {
                false
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun writeEngineDiagLog(job: JobEntity, tag: String, command: String, details: String) {
        try {
            val logDir = VaultStorageManager.getModuleDir(applicationContext, "Logs")
            val safeId = job.id.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(24).ifBlank { "job" }
            val diagFile = VaultStorageManager.resolveNonConflictingFile(logDir, "${tag}_${safeId}", "log")
            val body = buildString {
                append("Timestamp: ").append(java.util.Date().toString()).append("\n")
                append("Job ID: ").append(job.id).append("\n")
                append("Input: ").append(job.inputPath).append("\n")
                append("Output: ").append(job.outputPath).append("\n")
                append("Command:\n").append(command).append("\n\n")
                append(details).append("\n")
            }
            diagFile.writeText(body)
            MediaScannerConnection.scanFile(
                applicationContext,
                arrayOf(diagFile.absolutePath),
                arrayOf("text/plain"),
                null
            )
        } catch (_: Throwable) {}
    }

    private fun emitEvent(
        type: String,
        jobId: String,
        pct: Int,
        fps: Float,
        detail: String,
        outBytes: Long = 0L,
        timeMs: Long = 0L,
        durationMs: Long = 0L
    ) {
        val safePct = if (type == "job_progress") {
            val m = maxOf(jobMaxPctMap[jobId] ?: 0, pct)
            jobMaxPctMap[jobId] = m
            m
        } else {
            if (type == "job_done" || type == "job_failed" || type == "job_cancelled") jobMaxPctMap.remove(jobId)
            pct
        }
        try {
            val payload = JSONObject().apply {
                put("type", type)
                put("jobId", jobId)
                put("progress", safePct)
                put("fps", fps)
                put("speed", detail)
                put("outBytes", outBytes)
                put("timeMs", timeMs)
                put("pipelineMode", jobPipelineModes[jobId] ?: activePipelineMode)
                put("fallbackReason", jobFallbackReasons[jobId] ?: "")
                put("durationMs", durationMs)
            }.toString()
            sendBroadcast(Intent(BROADCAST_PROGRESS).apply {
                setPackage(packageName)
                putExtra(EXTRA_EVENT_JSON, payload)
            })
        } catch (_: Throwable) {}
    }

    private fun updateSessionNotification(statusText: String) {
        // Queue paused status goes to the separate Job Notification (ID 1001), never overwriting App Active (ID 1000)
        if (queuePaused.get()) {
            postJobNotificationSafe(
                statusText = statusText,
                activeTitle = "Conversion Vault · Queue paused",
                progress = -1,
                indeterminate = false,
                isActiveConversion = false
            )
        } else {
            cancelJobNotificationSafe()
        }
    }

    private fun updateActiveNotification(
        progress: Int,
        indeterminate: Boolean,
        statusText: String = "Engine active",
        titleOverride: String? = null
    ) {
        val resolvedTitle = titleOverride ?: activeConvTitle(if (indeterminate) -1 else progress)
        postJobNotificationSafe(
            statusText = statusText,
            activeTitle = resolvedTitle,
            progress = progress,
            indeterminate = indeterminate,
            isActiveConversion = true
        )
    }

    // Separate live notification A (ID 1000): shows ONLY that Conversion Vault is active, with Open & Exit
    private fun buildAppActiveNotification(): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val exitIntent = PendingIntent.getService(
            this, 2, Intent(this, ConversionForegroundService::class.java).apply { action = ACTION_EXIT_SESSION },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val restoreSessionIntent = PendingIntent.getService(
            this, 6, Intent(this, ConversionForegroundService::class.java).apply { action = ACTION_RESTORE_SESSION_NOTIFICATION },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_SESSION_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("Conversion Vault · Active")
            .setContentText("App is running")
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setSilent(true)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent)
            .setDeleteIntent(restoreSessionIntent)
            .addAction(android.R.drawable.ic_media_play, "Open", openAppIntent)
            .addAction(android.R.drawable.ic_lock_power_off, "Exit", exitIntent)
            .build()
    }

    // Separate live notification B (ID 1001): shows ONLY active file conversion progress or paused queue
    private fun buildJobNotification(
        statusText: String,
        activeTitle: String? = null,
        progress: Int = -1,
        indeterminate: Boolean = false,
        isActiveConversion: Boolean = false
    ): Notification {
        val openEngineIntent = PendingIntent.getActivity(
            this, 3,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(EXTRA_OPEN_ENGINE, true)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val restoreJobIntent = PendingIntent.getService(
            this, 7, Intent(this, ConversionForegroundService::class.java).apply { action = ACTION_RESTORE_JOB_NOTIFICATION },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val b = NotificationCompat.Builder(this, CHANNEL_JOB_ID)
            .setSmallIcon(if (isActiveConversion) android.R.drawable.stat_sys_download else android.R.drawable.ic_media_pause)
            .setContentTitle(activeTitle ?: "Conversion Vault · Converting")
            .setContentText(statusText)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setSilent(true)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openEngineIntent)
            .setDeleteIntent(restoreJobIntent)
        if (isActiveConversion) {
            b.setProgress(100, progress.coerceIn(0, 100), indeterminate)
            b.addAction(android.R.drawable.ic_media_play, "Open Engine", openEngineIntent)
            val pauseAfterIntent = PendingIntent.getService(
                this, 4,
                Intent(this, ConversionForegroundService::class.java).apply {
                    action = if (pauseAfterCurrent.get()) ACTION_CANCEL_PAUSE_AFTER_CURRENT else ACTION_PAUSE_AFTER_CURRENT
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            b.addAction(
                if (pauseAfterCurrent.get()) android.R.drawable.ic_media_play else android.R.drawable.ic_media_pause,
                if (pauseAfterCurrent.get()) "Keep Running" else "Pause After",
                pauseAfterIntent
            )
        } else if (queuePaused.get()) {
            b.addAction(android.R.drawable.ic_media_play, "Open Engine", openEngineIntent)
            val resumeIntent = PendingIntent.getService(
                this, 5,
                Intent(this, ConversionForegroundService::class.java).apply { action = ACTION_RESUME_QUEUE },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            b.addAction(android.R.drawable.ic_media_play, "Resume Queue", resumeIntent)
        }
        return b.build()
    }

    private fun buildCompletedNotification(title: String, fileName: String, requestCode: Int, isFailed: Boolean = false): Notification {
        val openHistoryIntent = PendingIntent.getActivity(
            this, requestCode,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(EXTRA_OPEN_HISTORY, true)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val alertStyle = try {
            getSharedPreferences("vault_settings", Context.MODE_PRIVATE)
                .getString("completion_alert_style", "sound_vibrate") ?: "sound_vibrate"
        } catch (_: Throwable) { "sound_vibrate" }
        val chId = when (alertStyle) {
            "silent" -> CHANNEL_COMPLETE_SILENT_ID
            "vibrate" -> CHANNEL_COMPLETE_VIBRATE_ID
            "sound" -> CHANNEL_COMPLETE_SOUND_ID
            else -> CHANNEL_COMPLETE_BOTH_ID
        }
        val b = NotificationCompat.Builder(this, chId)
            .setSmallIcon(if (isFailed) android.R.drawable.stat_notify_error else android.R.drawable.stat_sys_download_done)
            .setContentTitle(title)
            .setContentText(fileName)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setGroup("cv_completed_conversions")
            .setAutoCancel(true)
            .setOngoing(false)
            .setContentIntent(openHistoryIntent)
        if (alertStyle == "silent") b.setSilent(true)
        return b.build()
    }

    private fun buildStorageWarningNotification(title: String, detailText: String, requestCode: Int): Notification {
        val openHistoryIntent = PendingIntent.getActivity(
            this, requestCode,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(EXTRA_OPEN_HISTORY, true)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val b = NotificationCompat.Builder(this, CHANNEL_COMPLETE_BOTH_ID)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle(title)
            .setContentText(detailText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(detailText))
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setGroup("cv_completed_conversions")
            .setAutoCancel(true)
            .setOngoing(false)
            .setContentIntent(openHistoryIntent)
        if (title.contains("Low Battery", ignoreCase = true)) {
            val overridePi = PendingIntent.getService(
                this, requestCode + 5000,
                Intent(this, ConversionForegroundService::class.java).apply { action = ACTION_RESUME_IGNORE_BATTERY },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            b.addAction(android.R.drawable.ic_media_play, "Continue Anyway", overridePi)
        }
        return b.build()
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_SESSION_ID, "App Active Status", NotificationManager.IMPORTANCE_LOW)
            )
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_JOB_ID, "Active Conversion", NotificationManager.IMPORTANCE_LOW)
            )
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_COMPLETE_ID, "Completed Conversions", NotificationManager.IMPORTANCE_DEFAULT)
            )
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_COMPLETE_SILENT_ID, "Completed (Silent)", NotificationManager.IMPORTANCE_LOW).apply {
                    setSound(null, null)
                    enableVibration(false)
                }
            )
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_COMPLETE_VIBRATE_ID, "Completed (Vibrate)", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    setSound(null, null)
                    enableVibration(true)
                }
            )
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_COMPLETE_SOUND_ID, "Completed (Sound)", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    enableVibration(false)
                }
            )
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_COMPLETE_BOTH_ID, "Completed (Sound + Vibrate)", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    enableVibration(true)
                }
            )
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        isAppSessionActive = false
        if (!isProcessing.get() && !queuePaused.get()) {
            stopServiceCleanly()
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        queuePaused.set(true)
        try { activeSession?.let { FFmpegKit.cancel(it.sessionId) } } catch (_: Throwable) {}
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Throwable) {}
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Throwable) {}
        stopSelf()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        engineProcessingFlag = false
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Throwable) {}
        serviceScope.cancel()
        super.onDestroy()
    }
}
