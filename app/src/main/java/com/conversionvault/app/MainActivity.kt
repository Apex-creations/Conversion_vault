package com.conversionvault.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.view.Gravity
import android.widget.TextView
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.appcompat.app.AlertDialog
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.documentfile.provider.DocumentFile
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewClientCompat
import com.conversionvault.app.bridge.AndroidBridge
import com.conversionvault.app.engine.ConversionForegroundService
import com.conversionvault.app.storage.VaultStorageManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var rootContainer: FrameLayout
    private lateinit var webView: WebView
    private lateinit var assetLoader: WebViewAssetLoader
    private var currentPickerMode: String = "single"
    private var webFileChooserCallback: ValueCallback<Array<Uri>>? = null
    @Volatile
    private var isOledImmersive: Boolean = false
    private var currentKeepAwake: Boolean = false
    @Volatile
    var isViewingPluginPage: Boolean = false
        private set

    private val webChooserLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val uris = WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
        webFileChooserCallback?.onReceiveValue(uris)
        webFileChooserCallback = null
    }

    private val singleFileLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        uri?.let {
            try { contentResolver.takePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
            dispatchPickedFiles(listOf(it))
        }
    }

    private val multiFileLauncher = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris: List<Uri> ->
        if (uris.isNotEmpty()) {
            uris.forEach {
                try { contentResolver.takePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
            }
            dispatchPickedFiles(uris)
        }
    }

    private val folderLauncher = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { treeUri: Uri? ->
        treeUri?.let { uri ->
            try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
            Thread {
                val tree = DocumentFile.fromTreeUri(this, uri)
                val arr = JSONArray()
                tree?.listFiles()?.forEach { doc ->
                    if (doc.isFile) {
                        val name = doc.name ?: "file"
                        arr.put(JSONObject().apply {
                            put("uri", doc.uri.toString())
                            put("name", name)
                            put("sizeBytes", doc.length())
                            put("folder", tree.name ?: "Folder")
                            put("path", VaultStorageManager.resolveInputPath(this@MainActivity, doc.uri.toString()))
                        })
                    }
                }
                val payload = JSONObject().apply {
                    put("mode", "folder")
                    put("treeUri", uri.toString())
                    put("folderName", tree?.name ?: "Selected Folder")
                    val resolvedDir = VaultStorageManager.resolveTreeDirPath(uri)
                    if (!resolvedDir.isNullOrBlank()) put("folderPath", resolvedDir)
                    put("files", arr)
                }.toString()
                evalJs("window.onVaultFilesPicked && window.onVaultFilesPicked($payload);")
            }.start()
        }
    }

    private var permissionPromptShown = false

    private val notificationPermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) ensureSessionNotificationRunning()
        scheduleAllFilesPromptIfNeeded()
    }

    private fun ensureSessionNotificationRunning() {
        try {
            val svcIntent = Intent(this, ConversionForegroundService::class.java).apply {
                action = ConversionForegroundService.ACTION_START_SESSION
            }
            ContextCompat.startForegroundService(this, svcIntent)
        } catch (_: Throwable) {}
    }

    private val storagePermLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { _ -> }

    private val exitReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ConversionForegroundService.ACTION_FINISH_APP) {
                try { finishAndRemoveTask() } catch (_: Exception) {}
                try { finishAffinity() } catch (_: Exception) {}
            }
        }
    }

    private fun openActiveConversionEngine() {
        try {
            val sp = getSharedPreferences("vault_app_state", Context.MODE_PRIVATE)
            val batchRaw = sp.getString("cv_batch_job_ids", "[]") ?: "[]"
            val isBatch = try { org.json.JSONArray(batchRaw).length() > 1 } catch (_: Exception) { false }
            val page = if (isBatch) "conversion_vault_p4_convert_batch.html" else "conversion_vault_p4a_convert_single.html"
            runOnUiThread { loadUiPage(page) }
        } catch (_: Exception) {
            runOnUiThread { loadUiPage("conversion_vault_p4a_convert_single.html") }
        }
    }

    private val progressReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ConversionForegroundService.ACTION_FINISH_APP) {
                try { finishAndRemoveTask() } catch (_: Exception) {}
                try { finishAffinity() } catch (_: Exception) {}
                return
            }
            val json = intent?.getStringExtra(ConversionForegroundService.EXTRA_EVENT_JSON) ?: return
            try {
                val evType = JSONObject(json).optString("type", "")
                val keepAwakePref = getSharedPreferences("vault_settings", Context.MODE_PRIVATE).getBoolean("keep_screen_awake", true)
                if (evType == "job_started" || evType == "job_progress") {
                    applyKeepScreenAwake(keepAwakePref)
                } else if (evType == "job_done" || evType == "job_failed" || evType == "job_paused" || evType == "job_cancelled") {
                    applyKeepScreenAwake(false)
                }
            } catch (_: Throwable) {}
            evalJs("window.onVaultEvent && window.onVaultEvent($json);")
        }
    }

    @SuppressLint("SetJavaScriptEnabled", "SourceLockedOrientationActivity")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ContextCompat.registerReceiver(
            this,
            exitReceiver,
            IntentFilter(ConversionForegroundService.ACTION_FINISH_APP),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        try { requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT } catch (_: Throwable) {}

        getSharedPreferences("vault_app_state", Context.MODE_PRIVATE).edit()
            .remove("cv_active_files")
            .remove("cv_active_mode")
            .remove("cv_last_probe")
            .remove("cv_pending_convert_cfg")
            .remove("cv_pending_preset")
            .remove("cv_pending_workflow")
            .apply()
        val vPrefs = getSharedPreferences("vault_settings", Context.MODE_PRIVATE)
        val sampleRetDays = vPrefs.getInt("sample_retention_days", 15)
        val presetRetDays = vPrefs.getInt("preset_retention_days", 30)
        val historyRetDays = vPrefs.getInt("history_retention_days", 15)
        Thread {
            try { VaultStorageManager.syncVaultFolderTreeIfNeeded(applicationContext) } catch (_: Throwable) {}
            try { VaultStorageManager.cleanupExpiredSamples(applicationContext, sampleRetDays) } catch (_: Throwable) {}
            try { VaultStorageManager.scheduleSampleCleanup(applicationContext) } catch (_: Throwable) {}
            try {
                val db = com.conversionvault.app.data.VaultDatabase.getInstance(applicationContext)
                val now = System.currentTimeMillis()
                kotlinx.coroutines.runBlocking {
                    if (presetRetDays > 0) db.presetDao().purgeExpiredDeletedPresets(now - presetRetDays * 86_400_000L)
                    if (historyRetDays > 0) VaultStorageManager.cleanupExpiredHistoryAndLogs(applicationContext, historyRetDays)
                }
            } catch (_: Throwable) {}
        }.start()

        val htmlPluginDir = File(filesDir, "html_plugins").apply { if (!exists()) mkdirs() }
        assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .addPathHandler("/plugins/", WebViewAssetLoader.InternalStoragePathHandler(this, htmlPluginDir))
            .build()

        try {
            webView = createConfiguredWebView()
        } catch (wvErr: Throwable) {
            showWebViewUnavailableFallback(wvErr)
            return
        }

        rootContainer = FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            addView(
                webView,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
        }
        setContentView(rootContainer)

        val extraGestureGapPx = (8 * resources.displayMetrics.density).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { v, insets ->
            if (isOledImmersive) {
                v.setPadding(0, 0, 0, 0)
            } else {
                val bars = insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
                )
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom + extraGestureGapPx)
            }
            insets
        }
        ViewCompat.requestApplyInsets(rootContainer)

        val savedTheme = getSharedPreferences("vault_settings", Context.MODE_PRIVATE)
            .getString("theme", "dark") ?: "dark"
        applySystemBarTheme(savedTheme)

        if (intent?.getBooleanExtra(ConversionForegroundService.EXTRA_OPEN_ENGINE, false) == true) {
            intent.removeExtra(ConversionForegroundService.EXTRA_OPEN_ENGINE)
            openActiveConversionEngine()
        } else if (intent?.getBooleanExtra(ConversionForegroundService.EXTRA_OPEN_HISTORY, false) == true) {
            intent.removeExtra(ConversionForegroundService.EXTRA_OPEN_HISTORY)
            loadUiPage("conversion_vault_p5_queue_history.html")
        } else if (!handleIncomingShareIntent(intent)) {
            loadUiPage("conversion_vault_p1_home.html")
        }
        ensureSessionNotificationRunning()
        rootContainer.postDelayed({ requestRequiredPermissions() }, 650L)

        val needsInitialHwScan = !com.conversionvault.app.hardware.HardwareProfiler.hasSavedTelemetry(applicationContext) ||
            vPrefs.getString("hw_test_json", "").isNullOrBlank() ||
            !vPrefs.contains("is_low_end_device")
        if (needsInitialHwScan) {
            Thread {
                try {
                    Thread.sleep(900L)
                    com.conversionvault.app.hardware.HardwareProfiler.getTelemetry(applicationContext, forceRefresh = true)
                    AndroidBridge.runBenchmarkInternal(applicationContext)
                    val bFps = getSharedPreferences("vault_settings", MODE_PRIVATE).getFloat("bench_fps", 0f).toDouble()
                    com.conversionvault.app.hardware.HardwareProfiler.applyFirstLaunchAutoTune(applicationContext, bFps)
                    evalJs("window.onVaultHardwareUpdated && window.onVaultHardwareUpdated(); window.onVaultBenchmarkUpdated && window.onVaultBenchmarkUpdated();")
                } catch (_: Throwable) {}
            }.apply {
                priority = Thread.MIN_PRIORITY
                start()
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // Completely lock Back button / Back gesture while OLED Focus Mode (OELV) is active
                if (isOledImmersive) return
                webView.evaluateJavascript(
                    "(function(){try{if(typeof window.onVaultSystemBack==='function' && window.onVaultSystemBack()===true) return '1'; if(window.VaultBridge && typeof window.VaultBridge.handleLogicalBack==='function' && window.VaultBridge.handleLogicalBack()===true) return '1'; return '0';}catch(e){return '0';}})()"
                ) { raw ->
                    if (raw == "\"1\"" || raw == "1") return@evaluateJavascript
                    val curUrl = webView.url ?: ""
                    when {
                        curUrl.contains("p1_home.html") -> finish()
                        curUrl.contains("from=history") -> loadUiPage("conversion_vault_p5_queue_history.html")
                        curUrl.contains("p4a_convert_single.html") || curUrl.contains("p4_convert_batch.html") -> loadUiPage("conversion_vault_p1_home.html")
                        curUrl.contains("conversion_vault_grade_studio.html") -> loadUiPage("conversion_vault_p1_home.html")
                        curUrl.contains("/plugins/") -> {
                            if (webView.canGoBack()) webView.goBack() else loadUiPage("conversion_vault_p1_home.html")
                        }
                        else -> loadUiPage("conversion_vault_p1_home.html")
                    }
                }
            }
        })
    }

    override fun onResume() {
        super.onResume()
        val filter = IntentFilter().apply {
            addAction(ConversionForegroundService.BROADCAST_PROGRESS)
            addAction(ConversionForegroundService.ACTION_FINISH_APP)
        }
        ContextCompat.registerReceiver(this, progressReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        Thread {
            try { VaultStorageManager.syncVaultFolderTreeIfNeeded(applicationContext) } catch (_: Throwable) {}
        }.apply {
            priority = Thread.MIN_PRIORITY
            start()
        }
        evalJs("window.onVaultAppResumed && window.onVaultAppResumed();")
    }

    override fun onPause() {
        super.onPause()
        try { unregisterReceiver(progressReceiver) } catch (_: Exception) {}
    }

    override fun onDestroy() {
        try { unregisterReceiver(exitReceiver) } catch (_: Exception) {}
        super.onDestroy()
    }

    fun clearWebViewCache() {
        runOnUiThread {
            try { webView.clearCache(true) } catch (_: Throwable) {}
        }
    }

    fun isBatteryUnrestricted(): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val pm = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
                pm.isIgnoringBatteryOptimizations(packageName)
            } else true
        } catch (_: Throwable) {
            false
        }
    }

    fun requestBatteryUnrestricted() {
        runOnUiThread {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !isBatteryUnrestricted()) {
                    val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:$packageName")
                    }
                    startActivity(intent)
                    return@runOnUiThread
                }
            } catch (_: Throwable) {}
            try {
                val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(fallback)
            } catch (_: Throwable) {}
        }
    }

    fun setOledImmersive(enabled: Boolean) {
        isOledImmersive = enabled
        runOnUiThread {
            try {
                val ctrl = WindowInsetsControllerCompat(window, window.decorView)
                val lp = window.attributes
                if (enabled) {
                    ctrl.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    ctrl.hide(WindowInsetsCompat.Type.systemBars())
                    @Suppress("DEPRECATION")
                    window.statusBarColor = Color.BLACK
                    @Suppress("DEPRECATION")
                    window.navigationBarColor = Color.BLACK
                    rootContainer.setPadding(0, 0, 0, 0)
                    lp.screenBrightness = 0.12f
                    window.attributes = lp
                } else {
                    ctrl.show(WindowInsetsCompat.Type.systemBars())
                    lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                    window.attributes = lp
                    val savedTheme = getSharedPreferences("vault_settings", Context.MODE_PRIVATE)
                        .getString("theme", "dark") ?: "dark"
                    applySystemBarTheme(savedTheme)
                    ViewCompat.requestApplyInsets(rootContainer)
                }
            } catch (_: Throwable) {}
        }
    }

    fun triggerHaptic(kind: String) {
        runOnUiThread {
            try {
                val code = when (kind) {
                    "tick" -> android.view.HapticFeedbackConstants.CLOCK_TICK
                    "confirm" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        android.view.HapticFeedbackConstants.CONFIRM
                    } else {
                        android.view.HapticFeedbackConstants.VIRTUAL_KEY
                    }
                    "heavy" -> android.view.HapticFeedbackConstants.LONG_PRESS
                    else -> android.view.HapticFeedbackConstants.KEYBOARD_TAP
                }
                webView.performHapticFeedback(
                    code,
                    android.view.HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING
                )
            } catch (_: Throwable) {}
        }
    }

    fun loadUiPage(filename: String) {
        if (!::webView.isInitialized) return
        if (filename.startsWith("plugin:")) {
            isViewingPluginPage = true
            val cleanPlug = filename.removePrefix("plugin:").substringAfterLast('/')
                .replace(Regex("[^a-zA-Z0-9._-]"), "_")
            webView.loadUrl("https://appassets.androidplatform.net/plugins/$cleanPlug")
            return
        }
        isViewingPluginPage = false
        val clean = filename.substringAfterLast('/')
        webView.loadUrl("https://appassets.androidplatform.net/assets/ui/$clean")
    }


    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(ConversionForegroundService.EXTRA_OPEN_ENGINE, false)) {
            intent.removeExtra(ConversionForegroundService.EXTRA_OPEN_ENGINE)
            openActiveConversionEngine()
            return
        }
        if (intent.getBooleanExtra(ConversionForegroundService.EXTRA_OPEN_HISTORY, false)) {
            intent.removeExtra(ConversionForegroundService.EXTRA_OPEN_HISTORY)
            runOnUiThread { loadUiPage("conversion_vault_p5_queue_history.html") }
            return
        }
        handleIncomingShareIntent(intent)
    }

    private fun extractSharedUris(intent: Intent?): List<Uri> {
        if (intent == null) return emptyList()
        val action = intent.action ?: return emptyList()
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return emptyList()
        val uris = LinkedHashSet<Uri>()
        if (action == Intent.ACTION_SEND) {
            val single: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_STREAM)
            }
            if (single != null) uris.add(single)
        } else {
            val multi: ArrayList<Uri>? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
            }
            multi?.forEach { uris.add(it) }
        }
        val clip = intent.clipData
        if (clip != null) {
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i)?.uri?.let { uris.add(it) }
            }
        }
        return uris.toList()
    }

    private fun handleIncomingShareIntent(intent: Intent?): Boolean {
        val uris = extractSharedUris(intent)
        if (uris.isEmpty()) return false
        val fallbackMime = intent?.type ?: ""
        Thread {
            try {
                val arr = JSONArray()
                uris.forEach { uri ->
                    val resolved = VaultStorageManager.resolveInputPath(this@MainActivity, uri.toString())
                    if (resolved.isNotBlank()) {
                        val f = File(resolved)
                        val name = VaultStorageManager.getFileNameFromUri(this@MainActivity, uri)
                        val mime = try { contentResolver.getType(uri) } catch (_: Exception) { null } ?: fallbackMime
                        arr.put(JSONObject().apply {
                            put("uri", uri.toString())
                            put("name", name)
                            put("path", resolved)
                            put("folder", f.parentFile?.name ?: "Shared")
                            put("sizeBytes", if (f.exists()) f.length() else 0L)
                            if (mime.isNotBlank()) put("mime", mime)
                        })
                    }
                }
                if (arr.length() == 0) {
                    runOnUiThread { loadUiPage("conversion_vault_p1_home.html") }
                    return@Thread
                }
                val mode = if (arr.length() == 1) "single" else "multi"
                getSharedPreferences("vault_app_state", Context.MODE_PRIVATE).edit()
                    .putString("cv_active_files", arr.toString())
                    .putString("cv_active_mode", mode)
                    .remove("cv_last_probe")
                    .remove("cv_pending_convert_cfg")
                    .remove("cv_reconvert_from_qh")
                    .apply()
                val targetPage = if (arr.length() == 1) {
                    "conversion_vault_p2a_single.html"
                } else {
                    "conversion_vault_p3_batch.html"
                }
                runOnUiThread { loadUiPage(targetPage) }
            } catch (_: Throwable) {
                runOnUiThread { loadUiPage("conversion_vault_p1_home.html") }
            }
        }.start()
        return true
    }

    fun launchPicker(mode: String, mimeFilter: String) {
        currentPickerMode = mode
        val mimes = mimeFilter.split(',').map { it.trim() }.filter { it.isNotEmpty() }.ifEmpty { listOf("*/*") }.toTypedArray()
        when (mode) {
            "folder" -> folderLauncher.launch(null)
            "multi" -> multiFileLauncher.launch(mimes)
            else -> singleFileLauncher.launch(mimes)
        }
    }

    private fun dispatchPickedFiles(uris: List<Uri>) {
        val modeSnapshot = currentPickerMode
        Thread {
            val arr = JSONArray()
            uris.forEach { uri ->
                val resolved = VaultStorageManager.resolveInputPath(this@MainActivity, uri.toString())
                val f = File(resolved)
                arr.put(JSONObject().apply {
                    put("uri", uri.toString())
                    put("name", VaultStorageManager.getFileNameFromUri(this@MainActivity, uri))
                    put("path", resolved)
                    put("folder", f.parentFile?.name ?: "Storage")
                    put("sizeBytes", if (f.exists()) f.length() else 0L)
                })
            }
            val payload = JSONObject().apply {
                put("mode", modeSnapshot)
                put("files", arr)
            }.toString()
            evalJs("window.onVaultFilesPicked && window.onVaultFilesPicked($payload);")
        }.start()
    }

    fun setKeepScreenAwake(enabled: Boolean) {
        runOnUiThread { applyKeepScreenAwake(enabled) }
    }

    fun applyKeepScreenAwake(enabled: Boolean) {
        if (currentKeepAwake == enabled) return
        currentKeepAwake = enabled
        if (enabled) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    fun applySystemBarTheme(theme: String) {
        val isAmoled = theme.equals("amoled", ignoreCase = true) || theme.equals("light", ignoreCase = true)
        val bgColor = Color.parseColor(if (isAmoled) "#000000" else "#090d16")
        if (::rootContainer.isInitialized) {
            rootContainer.setBackgroundColor(bgColor)
        }
        if (::webView.isInitialized) {
            webView.setBackgroundColor(bgColor)
        }
        @Suppress("DEPRECATION")
        window.statusBarColor = bgColor
        @Suppress("DEPRECATION")
        window.navigationBarColor = bgColor
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.isAppearanceLightStatusBars = false
        controller.isAppearanceLightNavigationBars = false
    }

    fun evalJsFromBridge(script: String) { evalJs(script) }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createConfiguredWebView(): WebView {
        return WebView(this).apply {
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            val initTheme = getSharedPreferences("vault_settings", Context.MODE_PRIVATE).getString("theme", "dark") ?: "dark"
            setBackgroundColor(if (initTheme == "amoled" || initTheme == "light") Color.parseColor("#000000") else Color.parseColor("#090d16"))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                try { setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false) } catch (_: Throwable) {}
            }
            webViewClient = object : WebViewClientCompat() {
                override fun shouldOverrideUrlLoading(
                    view: WebView,
                    request: WebResourceRequest
                ): Boolean {
                    val host = request.url?.host ?: ""
                    return host != "appassets.androidplatform.net"
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    isViewingPluginPage = url?.contains("/plugins/") == true
                }

                override fun shouldInterceptRequest(
                    view: WebView,
                    request: WebResourceRequest
                ): WebResourceResponse? {
                    val p = request.url?.path ?: ""
                    if (request.isForMainFrame) {
                        isViewingPluginPage = p.startsWith("/plugins/")
                    }
                    return assetLoader.shouldInterceptRequest(request.url)
                }

                override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                    runOnUiThread {
                        try {
                            val lastUrl = try { view?.url } catch (_: Throwable) { null }
                            if (::rootContainer.isInitialized && view != null) {
                                rootContainer.removeView(view)
                            }
                            try { view?.destroy() } catch (_: Throwable) {}
                            webView = createConfiguredWebView()
                            if (::rootContainer.isInitialized) {
                                rootContainer.addView(
                                    webView,
                                    FrameLayout.LayoutParams(
                                        FrameLayout.LayoutParams.MATCH_PARENT,
                                        FrameLayout.LayoutParams.MATCH_PARENT
                                    )
                                )
                            }
                            if (!lastUrl.isNullOrBlank() && lastUrl.startsWith("https://appassets.androidplatform.net/")) {
                                webView.loadUrl(lastUrl)
                            } else {
                                loadUiPage("conversion_vault_p1_home.html")
                            }
                        } catch (_: Throwable) {}
                    }
                    return true
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onShowFileChooser(
                    webView: WebView?,
                    filePathCallback: ValueCallback<Array<Uri>>?,
                    fileChooserParams: FileChooserParams?
                ): Boolean {
                    webFileChooserCallback?.onReceiveValue(null)
                    webFileChooserCallback = filePathCallback
                    return try {
                        val intent = fileChooserParams?.createIntent() ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = "*/*"
                        }
                        webChooserLauncher.launch(intent)
                        true
                    } catch (_: Exception) {
                        webFileChooserCallback = null
                        false
                    }
                }
            }
            addJavascriptInterface(AndroidBridge(this@MainActivity), "AndroidBridge")
        }
    }

    private fun showWebViewUnavailableFallback(err: Throwable) {
        val tv = TextView(this).apply {
            setBackgroundColor(Color.parseColor("#090d16"))
            setTextColor(Color.WHITE)
            textSize = 15f
            gravity = Gravity.CENTER
            val pad = (24 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
            text = "Conversion Vault could not start Android System WebView on this device.\n\n" +
                "Please update or enable 'Android System WebView' in Google Play Store / System Apps, then reopen the app.\n\n" +
                "Details: ${err.javaClass.simpleName}: ${err.message ?: "WebView unavailable"}"
        }
        setContentView(tv)
    }

    private fun evalJs(script: String) {
        if (!::webView.isInitialized) return
        try {
            webView.post {
                try { webView.evaluateJavascript(script, null) } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {}
    }

    private fun requestRequiredPermissions() {
        if (isFinishing || isDestroyed) return
        // Android 8.0 - 10 (API 26-29): request classic external storage permissions
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            val missing = mutableListOf<String>()
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                missing.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
            if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.Q &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                missing.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
            if (missing.isNotEmpty()) {
                try { storagePermLauncher.launch(missing.toTypedArray()) } catch (_: Throwable) {}
            }
            return
        }
        // Android 13+ (API 33+): ask Notifications first, then gently offer All Files Access
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                try {
                    notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    return
                } catch (_: Throwable) {}
            }
        }
        scheduleAllFilesPromptIfNeeded()
    }

    private fun scheduleAllFilesPromptIfNeeded() {
        if (permissionPromptShown || isFinishing || isDestroyed) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val hasAllFiles = try { Environment.isExternalStorageManager() } catch (_: Throwable) { false }
        if (hasAllFiles) return
        permissionPromptShown = true
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            try {
                AlertDialog.Builder(this)
                    .setTitle("Allow Storage Access")
                    .setMessage("To save exports directly to /ConversionVault/ and read local media folders, allow All Files Access. You can also tap Not Now and still pick files normally.")
                    .setPositiveButton("Allow Access") { _, _ -> openAllFilesAccessSettingsSafely() }
                    .setNegativeButton("Not Now", null)
                    .show()
            } catch (_: Throwable) {}
        }
    }

    private fun openAllFilesAccessSettingsSafely() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
                return
            } catch (_: Throwable) {}
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                return
            } catch (_: Throwable) {}
        }
        try {
            val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(fallback)
        } catch (_: Throwable) {}
    }
}
