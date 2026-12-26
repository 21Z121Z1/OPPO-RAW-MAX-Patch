package com.imaging.capability

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityOptionsCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.imaging.capability.data.JobRepository
import com.imaging.capability.service.LiveActivityHelper
import com.imaging.capability.ui.ScreenActions
import com.imaging.capability.ui.StudioRoot
import com.imaging.capability.ui.components.ProgressiveBlurEngine
import com.imaging.capability.ui.coui.CouiBridge
import com.imaging.capability.ui.panel.SeamlessMotionPrefs
import com.imaging.capability.ui.theme.CouiFonts
import com.imaging.capability.ui.theme.CouiTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : ComponentActivity() {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var demoLiveJob: Job? = null
    @Volatile
    private var demoLiveRunningState = false

    private val activityMutableDemoState = androidx.compose.runtime.mutableStateOf(false)
    private val importSuccessTickState = androidx.compose.runtime.mutableIntStateOf(0)
    private val pickerMenuRequestTickState = androidx.compose.runtime.mutableIntStateOf(0)
    private val overlayCloseTickState = androidx.compose.runtime.mutableIntStateOf(0)
    private val galleryOpenRequestTickState = androidx.compose.runtime.mutableIntStateOf(0)
    private val sharedUrisState = androidx.compose.runtime.mutableStateOf<List<Uri>>(emptyList())
    private val bottomBarHostState = androidx.compose.runtime.mutableStateOf<CouiBridge.GalleryBottomBarHost?>(null)

    /** First-launch system prompt for full photo library access (granting enables in-app gallery browsing). */
    private val fullPhotoAccessLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { _ -> }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        com.imaging.capability.ui.components.BackdropBlurSnapshot.registerMainActivity(this)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        applySystemChromeForTheme()
        applyHighRefreshRate()
        ProgressiveBlurEngine.preload()
        com.imaging.capability.ui.components.ShellProgressBridge.scheduleOnAttached(this)

        pendingExportSourcePath = savedInstanceState?.getString("export_path")
        pendingExportSourceUri = savedInstanceState?.getString("export_uri")
        if (savedInstanceState == null) {
            handleViewOrSendIntent(intent)
            requestFullPhotoAccessOnFirstLaunch()
        }

        setContent {
            val context = this
            val repo = (application as RawJxlApp).repo
            val demoLiveRunning = activityMutableDemoState.value
            val importSuccessTick = importSuccessTickState.intValue

            val photoPickerLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.PickMultipleVisualMedia(maxItems = maxPickerItems()),
            ) { uris: List<Uri> ->
                if (uris.isNotEmpty()) ingestUris(repo, uris, persist = false)
            }

            val photoPickerDngLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.StartActivityForResult(),
            ) { res ->
                if (res.resultCode == Activity.RESULT_OK) {
                    val data = res.data
                    val uris = linkedSetOf<Uri>()
                    data?.data?.let { uris.add(it) }
                    data?.clipData?.let { cd ->
                        for (i in 0 until cd.itemCount) uris.add(cd.getItemAt(i).uri)
                    }
                    if (uris.isNotEmpty()) ingestUris(repo, uris.toList(), persist = true)
                }
            }

            val safLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.OpenMultipleDocuments(),
            ) { uris: List<Uri> ->
                if (uris.isNotEmpty()) ingestUris(repo, uris, persist = true)
            }

            val exportLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.CreateDocument("image/x-adobe-dng"),
            ) { targetUri: Uri? ->
                val srcPath = pendingExportSourcePath
                val srcUri = pendingExportSourceUri
                pendingExportSourcePath = null
                pendingExportSourceUri = null
                if (targetUri != null && (srcPath != null || srcUri != null)) {
                    appScope.launch {
                        val ok = withContext(Dispatchers.IO) {
                            runCatching {
                                val input = com.imaging.capability.engine.OutputStorage.openInputStream(this@MainActivity, srcPath, srcUri)
                                    ?: throw java.io.IOException("无法读取源文件")
                                contentResolver.openOutputStream(targetUri, "w")?.use { out ->
                                    input.use { it.copyTo(out, 512 * 1024) }
                                    out.flush()
                                } ?: throw java.io.IOException("无法写入目标位置")
                                true
                            }.getOrDefault(false)
                        }
                        Toast.makeText(
                            context,
                            if (ok) "已导出" else "导出失败，请重试",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
            }

            val notifPermLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestPermission(),
            ) { granted ->
                if (!granted) {
                    Toast.makeText(context, "未授予通知权限，可在任务页查看进度", Toast.LENGTH_SHORT).show()
                }
            }

            val actions = ScreenActions(
                onPhotoPickerImages = {
                    photoPickerLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                },
                onPhotoPickerDng = {
                    launchDngPickerWithSeamless(photoPickerDngLauncher, safLauncher, null)
                },
                onSafOpen = {
                    safLauncher.launch(arrayOf("image/x-adobe-dng", "image/dng", "image/*"))
                },
                onPhotoPickerSeamless = { originView ->
                    launchDngPickerWithSeamless(photoPickerDngLauncher, safLauncher, originView)
                },
                onPhotoPickerDngSeamless = { originView ->
                    launchDngPickerWithSeamless(photoPickerDngLauncher, safLauncher, originView)
                },
                onSafSeamless = { _ ->
                    // Real system SAF (DocumentsUI). Never substitute our own in-app gallery grid.
                    safLauncher.launch(arrayOf("image/x-adobe-dng", "image/dng", "image/*"))
                },
                onExportDocument = { task ->
                    val p = task.outputPath
                    val u = task.outputUri
                    if (p != null || u != null) {
                        pendingExportSourcePath = p
                        pendingExportSourceUri = u
                        val name = com.imaging.capability.engine.OutputStorage.displayName(p, task.input.displayName)
                        exportLauncher.launch(name)
                    }
                },
                onRequestNotifPermission = {
                    if (Build.VERSION.SDK_INT >= 33) {
                        notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                },
                onStartDemoLiveActivity = { startDemoLiveActivity(repo) },
                onStopDemoLiveActivity = { stopDemoLiveActivity() },
                onDeliverPickerUris = { uris ->
                    if (uris.isNotEmpty()) ingestUris(repo, uris, persist = false)
                },
            )

            CouiTheme {
                StudioRoot(
                    repo = repo,
                    actions = actions,
                    demoLiveRunning = demoLiveRunning,
                    importSuccessTick = importSuccessTick,
                    onBottomBarHostChanged = { bottomBarHostState.value = it },
                    pickerMenuRequestTick = pickerMenuRequestTickState.intValue,
                    overlayCloseTick = overlayCloseTickState.intValue,
                    galleryOpenRequestTick = galleryOpenRequestTickState.intValue,
                )
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("export_path", pendingExportSourcePath)
        outState.putString("export_uri", pendingExportSourceUri)
        super.onSaveInstanceState(outState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleViewOrSendIntent(intent)
    }

    override fun onDestroy() {
        com.imaging.capability.ui.components.BackdropBlurSnapshot.unregisterMainActivity(this)
        demoLiveJob?.cancel()
        appScope.cancel()
        super.onDestroy()
    }

    private var pendingExportSourcePath: String? = null
    private var pendingExportSourceUri: String? = null

    override fun onResume() {
        super.onResume()
        applyHighRefreshRate()
        com.imaging.capability.ui.material.LiquidGlassGyroLight.setAppForeground(true, this)
    }

    override fun onPause() {
        com.imaging.capability.ui.material.LiquidGlassGyroLight.setAppForeground(false)
        super.onPause()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        CouiBridge.onThemeConfigChanged(this, isNightMode())
        CouiFonts.refreshSystemFontWeight(this)
        applySystemChromeForTheme()
        applyHighRefreshRate()
        com.imaging.capability.ui.material.LiquidGlassGyroLight.updateDisplayRotation(this)
    }

    /**
     * On the very first launch only, ask for full photo library access so the in-app gallery grid
     * (multi-select + RAW picker morph) is ready immediately.  If denied, the existing
     * Photo Picker / SAF menu keeps working; we never re-prompt automatically on later launches.
     */
    private fun requestFullPhotoAccessOnFirstLaunch() {
        val prefs = getSharedPreferences(FIRST_LAUNCH_PREFS, MODE_PRIVATE)
        if (prefs.getBoolean(KEY_PHOTO_ACCESS_REQUESTED, false)) return
        prefs.edit().putBoolean(KEY_PHOTO_ACCESS_REQUESTED, true).apply()
        if (SeamlessMotionPrefs.hasFullPhotoPermission(this)) return
        val permissions = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(Manifest.permission.READ_MEDIA_IMAGES)
        } else {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        fullPhotoAccessLauncher.launch(permissions)
    }

    /**
     * Keeps the window in standard SDR color mode (`COLOR_MODE_DEFAULT`) and requests the highest
     * supported display refresh rate (144 Hz on ColorOS 17 LTPO displays) matching the current
     * physical resolution.
     */
    private fun applyHighRefreshRate() {
        runCatching { window.colorMode = android.content.pm.ActivityInfo.COLOR_MODE_DEFAULT }
        if (Build.VERSION.SDK_INT >= 35) {
            runCatching { window.desiredHdrHeadroom = 1.0f }
        }
        runCatching {
            val disp = display ?: return@runCatching
            val cur = disp.mode
            val best = disp.supportedModes
                .filter { it.physicalWidth == cur.physicalWidth && it.physicalHeight == cur.physicalHeight }
                .maxByOrNull { it.refreshRate }
            if (best != null) {
                val lp = window.attributes
                var dirty = false
                if (lp.preferredDisplayModeId != best.modeId) {
                    lp.preferredDisplayModeId = best.modeId
                    dirty = true
                }
                if (lp.preferredRefreshRate != best.refreshRate) {
                    lp.preferredRefreshRate = best.refreshRate
                    dirty = true
                }
                if (dirty) window.attributes = lp
            }
        }
        if (Build.VERSION.SDK_INT >= 35) {
            runCatching {
                window.decorView.requestedFrameRate = android.view.View.REQUESTED_FRAME_RATE_CATEGORY_HIGH
            }
        }
    }

    private fun applySystemChromeForTheme() {
        val night = isNightMode()
        window.setBackgroundDrawable(
            android.graphics.drawable.ColorDrawable(
                if (night) android.graphics.Color.BLACK else android.graphics.Color.rgb(0xF0, 0xF1, 0xF2),
            ),
        )
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        window.navigationBarColor = android.graphics.Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = !night
            isAppearanceLightNavigationBars = !night
        }
    }

    private fun isNightMode(): Boolean =
        (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES

    @Suppress("DEPRECATION")
    private fun maxPickerItems(): Int {
        return try {
            MediaStore.getPickImagesMaxLimit().coerceIn(1, 100)
        } catch (_: Throwable) {
            50
        }
    }

    private fun launchDngPickerWithSeamless(
        launcher: ActivityResultLauncher<Intent>,
        fallbackSaf: ActivityResultLauncher<Array<String>>,
        originView: android.view.View?,
    ) {
        // Permission gate: without full photo permission, show the frosted half-sheet source menu
        // (system Photo Picker / system File Picker) from the bottom "+" instead.
        if (!SeamlessMotionPrefs.hasFullPhotoPermission(this)) {
            android.util.Log.i("MainActivity", "No full photo permission -> show half-sheet source picker menu")
            pickerMenuRequestTickState.intValue++
            return
        }
        // Full photo access: the same-window GalleryPickerOverlay owns the whole spring morph.
        // API 31+ uses live GPU optical blur; only API 30 needs a PixelCopy snapshot.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            runCatching { com.imaging.capability.ui.components.BackdropBlurSnapshot.refreshMain(this, force = true) }
        }
        overlayCloseTickState.intValue++
        galleryOpenRequestTickState.intValue++
    }

    private fun handleViewOrSendIntent(intent: Intent?) {
        if (intent == null) return
        val uris = arrayListOf<Uri>()
        when (intent.action) {
            Intent.ACTION_VIEW -> intent.data?.let { uris.add(it) }
            Intent.ACTION_SEND -> {
                val u = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri
                }
                u?.let { uris.add(it) }
                intent.data?.let { if (uris.isEmpty()) uris.add(it) }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val list: ArrayList<Uri>? = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
                }
                list?.let { uris.addAll(it) }
            }
        }
        if (uris.isNotEmpty()) {
            val repo = (application as RawJxlApp).repo
            ingestUris(repo, uris, persist = true)
        }
    }

    private fun ingestUris(repo: JobRepository, uris: List<Uri>, persist: Boolean) {
        appScope.launch {
            val items = withContext(Dispatchers.IO) {
                uris.distinct().mapNotNull { u ->
                    try {
                        if (persist) {
                            runCatching { contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                        }
                        repo.buildInputFromUri(u, null)
                    } catch (e: Exception) {
                        null
                    }
                }
            }
            if (items.isEmpty()) {
                Toast.makeText(this@MainActivity, "未能读取所选文件", Toast.LENGTH_SHORT).show()
            } else {
                // The list visibly switches to the new inputs on Tab 0; an extra success toast repeats state.
                repo.addInputs(items)
                importSuccessTickState.intValue = importSuccessTickState.intValue + 1
            }
        }
    }

    private fun startDemoLiveActivity(repo: JobRepository) {
        stopDemoLiveActivity()
        demoLiveRunningState = true
        activityMutableDemoState.value = true
        val nm = getSystemService(android.app.NotificationManager::class.java)
        val enableLa = repo.config.value.enableLiveActivity
        demoLiveJob = appScope.launch {
            for (pct in 0..100 step 2) {
                if (!isDemoAlive()) break
                val reqPromoted = enableLa
                val n = LiveActivityHelper.buildProgressNotification(
                    this@MainActivity,
                    "DNG 处理进度演示",
                    "流体云实时进度预览",
                    "$pct%",
                    pct,
                    false,
                    reqPromoted,
                )
                nm?.notify(DEMO_NOTIF_ID, n)
                delay(450)
            }
            if (isDemoAlive()) {
                val done = LiveActivityHelper.buildDoneNotification(
                    this@MainActivity,
                    "演示完成",
                    "实时进度预览已结束",
                    false,
                )
                nm?.notify(DEMO_NOTIF_ID, done)
                delay(3000)
                nm?.cancel(DEMO_NOTIF_ID)
                stopDemoLiveActivity()
            }
        }
    }

    private fun isDemoAlive(): Boolean = demoLiveJob?.isActive == true && demoLiveRunningState

    private fun stopDemoLiveActivity() {
        demoLiveRunningState = false
        activityMutableDemoState.value = false
        demoLiveJob?.cancel()
        demoLiveJob = null
        val nm = getSystemService(android.app.NotificationManager::class.java)
        nm?.cancel(DEMO_NOTIF_ID)
    }

    companion object {
        private const val DEMO_NOTIF_ID = 42099
        private const val FIRST_LAUNCH_PREFS = "imaging_capability_first_launch"
        private const val KEY_PHOTO_ACCESS_REQUESTED = "full_photo_access_requested"
    }
}
