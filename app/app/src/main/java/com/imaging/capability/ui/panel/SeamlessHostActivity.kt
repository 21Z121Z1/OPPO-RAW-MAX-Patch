package com.imaging.capability.ui.panel

import android.Manifest
import android.app.Activity
import android.content.ContentUris
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.ui.platform.LocalView
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import android.graphics.Color as AndroidColor
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.provider.MediaStore
import android.provider.Settings
import android.util.Log
import android.util.LruCache
import android.util.Size
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.imaging.capability.ui.material.MaterialSurfaceContainer
import com.imaging.capability.ui.components.SourceMotion
import com.imaging.capability.ui.components.SurfaceFrame
import com.imaging.capability.ui.components.SurfaceBackCallback
import com.imaging.capability.ui.components.smoothStep
import com.imaging.capability.ui.components.BackdropBlurSnapshot
import com.imaging.capability.ui.components.ShellProgressBridge
import android.graphics.PointF
import android.view.Choreographer
import android.graphics.PorterDuff
import android.graphics.Typeface
import android.graphics.Outline
import android.view.Gravity
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.graphics.toArgb
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.imaging.capability.R
import com.imaging.capability.ui.components.ProgressiveEdgeBlurBand
import com.imaging.capability.ui.coui.CouiBridge
import com.imaging.capability.ui.material.ColorOSMaterial
import com.imaging.capability.ui.material.couiElasticDrag
import com.imaging.capability.ui.theme.CouiFonts
import com.imaging.capability.ui.theme.CouiTheme
import com.imaging.capability.ui.theme.CouiType
import com.imaging.capability.ui.theme.LocalCouiBridge
import com.imaging.capability.ui.theme.LocalCouiColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The ROM opens the picker. A committed preview can continue into the same source bounds. */
class SeamlessHostActivity : ComponentActivity() {
    private class TopBarHandle(val root: FrameLayout) {
        lateinit var closeBtn: MaterialSurfaceContainer
        lateinit var segOuter: MaterialSurfaceContainer
        lateinit var tabAll: MaterialSurfaceContainer
        lateinit var tabRaw: MaterialSurfaceContainer
        lateinit var allText: TextView
        lateinit var rawText: TextView
        lateinit var titleTv: TextView
        lateinit var sysBtn: MaterialSurfaceContainer
        lateinit var fileBtn: MaterialSurfaceContainer

        fun applyState(darkBg: Boolean, rawOnly: Boolean, primaryColor: Int, labelPrimary: Int) {
            val iconTint = if (darkBg) 0xF5FFFFFF.toInt() else 0xEB1B1C1E.toInt()
            val surfaceKey = "$darkBg|$iconTint"
            if (closeBtn.getTag(0x7A11C001) != surfaceKey) {
                closeBtn.setTag(0x7A11C001, surfaceKey)
                listOf(closeBtn, segOuter, sysBtn, fileBtn).forEach { btn ->
                    btn.setMaterialPalette(darkBg)
                    btn.setMaterialOverlayColor(if (darkBg) 0xB026292E.toInt() else 0xC4FFFFFF.toInt())
                    btn.setMaterialStrokeColor(if (darkBg) 0x48FFFFFF else 0xEBFFFFFF.toInt())
                }
                closeBtn.iconImageView()?.setColorFilter(iconTint, PorterDuff.Mode.SRC_IN)
                sysBtn.iconImageView()?.setColorFilter(iconTint, PorterDuff.Mode.SRC_IN)
                fileBtn.iconImageView()?.setColorFilter(iconTint, PorterDuff.Mode.SRC_IN)
                titleTv.setTextColor(iconTint)
            }
            val selText = AndroidColor.WHITE
            val unselText = iconTint
            tabAll.isSelected = !rawOnly
            tabRaw.isSelected = rawOnly
            val allSelected = !rawOnly
            val allKey = (if (allSelected) "s" else "u") + primaryColor + "_" + unselText
            if (tabAll.getTag(0x7A11C002) != allKey) {
                tabAll.setTag(0x7A11C002, allKey)
                tabAll.setMaterialOverlayColor(null)
                if (allSelected) {
                    tabAll.applySolidBackground(primaryColor)
                    tabAll.setMaterialStrokeColor(0x33FFFFFF)
                    allText.setTextColor(selText)
                } else {
                    tabAll.setPlainMaterial()
                    tabAll.setMaterialOverlayColor(null)
                    tabAll.setMaterialStrokeColor(null)
                    allText.setTextColor(unselText)
                }
            }
            val rawSelected = rawOnly
            val rawKey = (if (rawSelected) "s" else "u") + primaryColor + "_" + unselText
            if (tabRaw.getTag(0x7A11C003) != rawKey) {
                tabRaw.setTag(0x7A11C003, rawKey)
                tabRaw.setMaterialOverlayColor(null)
                if (rawSelected) {
                    tabRaw.applySolidBackground(primaryColor)
                    tabRaw.setMaterialStrokeColor(0x33FFFFFF)
                    rawText.setTextColor(selText)
                } else {
                    tabRaw.setPlainMaterial()
                    tabRaw.setMaterialOverlayColor(null)
                    tabRaw.setMaterialStrokeColor(null)
                    rawText.setTextColor(unselText)
                }
            }
        }
    }

    private fun buildPickerTopBar(
        ctx: android.content.Context,
        bridge: com.imaging.capability.ui.coui.CouiBridge.Bridge?,
        primaryColor: Int,
        labelPrimary: Int,
        initialDarkBg: Boolean,
        initialRawOnly: Boolean,
        onClose: () -> Unit,
        onRawOnlyChange: (Boolean) -> Unit,
        onSystemPicker: () -> Unit,
        onFileManager: () -> Unit,
    ): TopBarHandle {
        val density = ctx.resources.displayMetrics.density
        fun dp(v: Float) = kotlin.math.round(v * density).toInt().coerceAtLeast(1)
        val root = FrameLayout(ctx).apply {
            // Keep both fingers in a single stream. A second pointer should cancel the drag,
            // never turn into a new click on the neighbouring picker button.
            isMotionEventSplittingEnabled = false
            clipChildren = false
            clipToPadding = false
            setBackgroundColor(AndroidColor.TRANSPARENT)
        }
        val h = TopBarHandle(root)

        fun circleBtn(iconRes: Int, desc: String, onTap: () -> Unit, metaball: Boolean): MaterialSurfaceContainer {
            return MaterialSurfaceContainer(
                context = ctx,
                bridge = bridge,
                paletteDark = initialDarkBg,
                blurType = ColorOSMaterial.BLUR_TRANSPARENT_BUTTON,
                strokeType = "TYPE_FRAMEWORK_CIRCLE_1",
                capsule = false,
                metaballParticipant = metaball,
            ).apply {
                contentDescription = desc
                isClickable = true
                foreground = null
                elevation = 0f
                val iv = addCenteredIcon(iconRes, dp(22f), null)
                iv.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                iv.isClickable = false
                setOnClickListener { onTap() }
            }
        }

        val side = if (ctx.resources.configuration.screenWidthDp < 360) 8f else 14f
        val segment = (ctx.resources.configuration.screenWidthDp - 3 * side - 164f).coerceIn(106f, 156f)
        h.closeBtn = circleBtn(R.drawable.ic_nav_close, "关闭", onClose, metaball = false)
        root.addView(h.closeBtn, FrameLayout.LayoutParams(dp(48f), dp(48f), Gravity.TOP or Gravity.START).apply {
            marginStart = dp(side)
            topMargin = dp(10f)
        })

        h.segOuter = MaterialSurfaceContainer(
            context = ctx,
            bridge = bridge,
            paletteDark = initialDarkBg,
            blurType = ColorOSMaterial.BLUR_SEGMENT_BUTTON,
            strokeType = "TYPE_FRAMEWORK_CAPSULE_3",
            capsule = true,
            metaballParticipant = false,
        ).apply {
            contentDescription = "筛选方式"
            isClickable = false
            foreground = null
            elevation = 0f
            stateListAnimator = null
            deformationEnabled = false
        }
        root.addView(h.segOuter, FrameLayout.LayoutParams(dp(segment), dp(48f), Gravity.TOP or Gravity.START).apply {
            marginStart = dp(side + 56f)
            topMargin = dp(10f)
        })

        val segRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(3f), dp(3f), dp(3f), dp(3f))
        }
        h.segOuter.addView(segRow, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        fun makeTab(label: String): Pair<MaterialSurfaceContainer, TextView> {
            val tab = MaterialSurfaceContainer(
                context = ctx,
                bridge = bridge,
                paletteDark = initialDarkBg,
                capsule = true,
                metaballParticipant = false,
            ).apply {
                contentDescription = label
                isClickable = true
                foreground = null
                elevation = 0f
                setPlainMaterial()
            }
            val tv = TextView(ctx).apply {
                text = label
                textSize = 14f
                maxLines = 1
                setAutoSizeTextTypeUniformWithConfiguration(11, 15, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
                includeFontPadding = false
                gravity = Gravity.CENTER
                CouiFonts.styleNativeTypeface(this, 500)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                setTextColor(labelPrimary)
            }
            tab.addView(tv, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER))
            return tab to tv
        }

        val (ta, taTv) = makeTab("全部")
        val (tr, trTv) = makeTab("RAW")
        h.tabAll = ta
        h.tabRaw = tr
        h.allText = taTv
        h.rawText = trTv
        segRow.addView(ta, LinearLayout.LayoutParams(0, dp(42f), 1f))
        segRow.addView(tr, LinearLayout.LayoutParams(0, dp(42f), 1f))
        ta.setOnClickListener { onRawOnlyChange(false) }
        tr.setOnClickListener { onRawOnlyChange(true) }

        h.titleTv = TextView(ctx).apply {
            text = "相册"
            visibility = View.GONE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        h.sysBtn = circleBtn(R.drawable.ic_nav_photo, "系统相册", onSystemPicker, metaball = true)
        root.addView(h.sysBtn, FrameLayout.LayoutParams(dp(48f), dp(48f), Gravity.TOP or Gravity.END).apply {
            marginEnd = dp(side + 54f)
            topMargin = dp(10f)
        })
        h.fileBtn = circleBtn(R.drawable.ic_nav_file, "文件管理", onFileManager, metaball = true)
        root.addView(h.fileBtn, FrameLayout.LayoutParams(dp(48f), dp(48f), Gravity.TOP or Gravity.END).apply {
            marginEnd = dp(side)
            topMargin = dp(10f)
        })

        h.applyState(initialDarkBg, initialRawOnly, primaryColor, labelPrimary)

        ColorOSMaterial.bindDragMetaballs(h.sysBtn, h.fileBtn, bridge)
        return h
    }

    private var page: View? = null
    private lateinit var landing: LandingImage
    private lateinit var skin: PickerLanding
    private lateinit var frost: com.imaging.capability.ui.components.BackdropBlurView
    private val crop = android.graphics.Rect()
    private var radius = 0f
    private var following = false
    private var closingLocally = false
    private var delivered = false
    private val outline = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) = outline.setRoundRect(crop, radius)
    }
    private val motion = SourceMotion(::render) { open ->
        if (open) {
            page?.apply { clipToOutline = false; outlineProvider = ViewOutlineProvider.BACKGROUND }
            frost.visibility = View.GONE
            landing.visibility = View.GONE
            skin.visibility = View.GONE
            following = false
        } else {
            finishLocalTransition()
        }
    }

    private fun expanded(view: View) =
        SurfaceFrame(view.width / 2f, view.height / 2f, view.width.toFloat(), view.height.toFloat(), 0f, 1f)

    private fun render(f: SurfaceFrame) {
        val v = page ?: return
        if (v.width <= 0 || v.height <= 0) return
        val w = v.width.toFloat()
        val h = v.height.toFloat()
        val scale = f.contentScale(w, h)
        val x = ((w - f.width / scale) / 2f).toInt()
        val y = ((h - f.height / scale) / 2f).toInt()
        crop.set(x, y, v.width - x, v.height - y)
        radius = f.corner / scale
        v.scaleX = scale
        v.scaleY = scale
        v.translationX = f.cx - w / 2f
        v.translationY = f.cy - h / 2f
        v.alpha = if (skin.target == null) 1f else f.contentAlpha
        skin.pose = f
        skin.visibility = if (f.open < .55f && f.open > 0f) View.VISIBLE else View.GONE
        landing.covered = f.open > 0f && skin.target != null
        v.invalidateOutline()
        // Gradually reveal the sharp landing page. It already contains the real source glyph.
        frost.alpha = smoothStep(.08f, .68f, f.open) * .94f
    }

    private fun attachPreview(content: ViewGroup, bgColor: Int) {
        page = content.getChildAt(content.childCount - 1) ?: return
        motion.density = resources.displayMetrics.density
        page?.setBackgroundColor(bgColor)
        skin = PickerLanding(this, bgColor).apply {
            visibility = View.GONE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        landing = LandingImage(this).apply {
            scaleType = ImageView.ScaleType.FIT_XY
            visibility = View.GONE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        frost = com.imaging.capability.ui.components.BackdropBlurView(this).apply {
            visibility = View.GONE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            setBackgroundColor(bgColor)
            dimColor = if (isDarkTheme()) 0x4D000000 else 0x26000000
        }
        content.addView(landing, 0, ViewGroup.LayoutParams(-1, -1))
        content.addView(frost, 1, ViewGroup.LayoutParams(-1, -1))
        content.addView(skin, 2, ViewGroup.LayoutParams(-1, -1))
        page?.addOnLayoutChangeListener { v, _, _, r, b, _, _, oldR, oldB ->
            if ((oldR != r || oldB != b) && following) {
                if (closingLocally) finishLocalTransition()
                else {
                    motion.snap(expanded(v))
                    motion.settle(expanded(v))
                }
            }
        }
        onBackPressedDispatcher.addCallback(this, SurfaceBackCallback(
            start = {
                val v = page
                val controller = returnController
                val target = controller?.landingTarget()
                val pageBitmap = controller?.landingPage()
                // Without the real landing pixels the native transition must own the whole exit.
                // Previewing anyway would freeze a half-shrunk page and hand that pose to KIT.
                if (v != null && !closingLocally && v.width > 0 && v.height > 0 &&
                    target != null && pageBitmap != null && PickerReturnPolicy.canArmPreview(target, pageBitmap)) {
                    if (!following) motion.snap(expanded(v))
                    following = true
                    motion.grab()
                    landing.target = target
                    skin.target = target
                    landing.covered = true
                    landing.setImageBitmap(pageBitmap)
                    landing.visibility = View.VISIBLE
                    frost.backdropBitmap = BackdropBlurSnapshot.getMainBlurred()
                    frost.visibility = View.VISIBLE
                    v.outlineProvider = outline
                    v.clipToOutline = true
                }
            },
            progress = { p, dx, dy, right ->
                val v = page
                if (v != null && following && !closingLocally)
                    motion.drag(p, dx, dy, right, v.width, v.height, resources.displayMetrics.density)
            },
            cancel = {
                if (following && !closingLocally) page?.let { motion.settle(expanded(it)) }
            },
            commit = { finish() },
        ))
    }

    private fun isDarkTheme(): Boolean =
        (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES

    override fun onResume() {
        super.onResume()
        ShellProgressBridge.scheduleOnAttached(this)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) ShellProgressBridge.enableShellProgress(this)
    }

    private fun finishLocalTransition() {
        if (isFinishing || closePrepared) return
        closePrepared = true
        // The morph has reached the source rect; MainActivity.onResume/onDestroy may reveal the
        // real + from now on. Clearing before super.finish avoids leaving the ledger latched if
        // the framework removes the window without going through the coordinator again.
        returnController?.setLocalReturnInFlight(false)
        motion.stop()
        if (Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        }
        super.finish()
        if (Build.VERSION.SDK_INT < 34) {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    override fun finish() {
        if (closingLocally || closePrepared || isFinishing) return
        val controller = returnController
        val target = controller?.landingTarget()
        val pageBitmap = controller?.landingPage()
        if (following && (motion.frame?.open ?: 1f) < .999f && target != null &&
            pageBitmap != null && controller.claimPredictiveClose()) {
            Log.i("SurfaceMotion", "picker handoff open=${motion.frame?.open} target=$target")
            closingLocally = true
            controller.setLocalReturnInFlight(true)
            skin.target = target
            landing.target = target
            landing.setImageBitmap(pageBitmap)
            motion.settle(SurfaceFrame.of(target, minOf(target.width(), target.height()) / 2f, 0f))
            return
        }
        // Non-interactive back, Add and Close keep their original system transition. If a ROM only
        // supports native close, leave the last pose intact until the window has changed ownership.
        closePrepared = true
        motion.stop()
        runCatching { controller?.prepareBeforeFinish() }
        window.addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
        super.finish()
    }

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        if (!closingLocally) return super.dispatchTouchEvent(ev)
        if (ev.actionMasked == android.view.MotionEvent.ACTION_DOWN &&
            PickerReturnPolicy.acceptsReopenGesture(closingLocally, delivered, closePrepared, isFinishing) &&
            returnController?.landingTarget()?.contains(ev.x.toInt(), ev.y.toInt()) == true) {
            closingLocally = false
            returnController?.setLocalReturnInFlight(false)
            page?.let { motion.settle(expanded(it)) }
        }
        return true
    }

    override fun onDestroy() {
        motion.stop()
        page = null
        returnController?.onActivityDestroy()
        returnController = null
        if (isFinishing) SeamlessLaunchCoordinator.showSourcePlusAfterPicker()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_INITIAL_FILTER = "extra_initial_filter" // "all" | "raw"
        const val EXTRA_SESSION_ID = "extra_session_id"
        const val EXTRA_LAUNCH_ENGINE = "extra_launch_engine"
        private const val TAG = "SeamlessHost"

        @Volatile
        private var thumbCache: LruCache<Long, Bitmap>? = null

        private val thumbnailIO = Dispatchers.IO.limitedParallelism(3)
        private val luma = LruCache<Long, Float>(256)
        private fun cache(): LruCache<Long, Bitmap> {
            val existing = thumbCache
            if (existing != null) return existing
            val mb = Runtime.getRuntime().maxMemory() / (1024 * 1024)
            val maxKb = ((mb.coerceIn(64, 256) * 1024L) / 8L).toInt()
            return object : LruCache<Long, Bitmap>(maxKb) {
                override fun sizeOf(key: Long, value: Bitmap): Int = value.byteCount / 1024
            }.also { thumbCache = it }
        }
    }



    private var returnController: SeamlessReturnController? = null
    private var closePrepared = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ShellProgressBridge.scheduleOnAttached(this)
        val dark = (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        val bgColor = if (dark) AndroidColor.BLACK else AndroidColor.rgb(0xF0, 0xF1, 0xF2)
        window.setBackgroundDrawable(ColorDrawable(bgColor))
        window.statusBarColor = AndroidColor.TRANSPARENT
        window.navigationBarColor = AndroidColor.TRANSPARENT
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = !dark
            isAppearanceLightNavigationBars = !dark
        }

        val initialFilterRaw = intent.getStringExtra(EXTRA_INITIAL_FILTER) == "raw"

        setContent {
            CouiTheme {
                val colors = LocalCouiColors.current
                val bridge = LocalCouiBridge.current
                val context = LocalContext.current
                val prefs = remember { context.getSharedPreferences("rawjxl_picker_state", android.content.Context.MODE_PRIVATE) }

                var hasPerm by remember {
                    mutableStateOf(
                        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_IMAGES) ==
                            PackageManager.PERMISSION_GRANTED,
                    )
                }
                var permDeniedOnce by remember { mutableStateOf(prefs.getBoolean("perm_denied_once", false)) }
                var rawOnly by rememberSaveable { mutableStateOf(initialFilterRaw) }
                var loading by remember { mutableStateOf(hasPerm) }
                var items by remember { mutableStateOf(emptyList<MediaItem>()) }
                // While a drag is provisional `selected` intentionally contains its preview so
                // cells recompose. Persist the pre-drag snapshot instead, or process recreation
                // during a cancelled drag would restore shapes the user never committed.
                val selectionDragSlot = remember { arrayOfNulls<GalleryDrag>(1) }
                val selected = rememberSaveable(saver = listSaver(
                    save = { selection: androidx.compose.runtime.snapshots.SnapshotStateMap<Uri, Boolean> ->
                        selectionDragSlot[0]?.committedKeys() ?: selection.keys.toList()
                    },
                    restore = { keys -> mutableStateMapOf<Uri, Boolean>().apply { keys.forEach { put(it, true) } } },
                )) { mutableStateMapOf<Uri, Boolean>() }

                val lifecycleOwner = LocalLifecycleOwner.current
                DisposableEffect(lifecycleOwner) {
                    val observer = LifecycleEventObserver { _, event ->
                        if (event == Lifecycle.Event.ON_RESUME) {
                            val granted = ContextCompat.checkSelfPermission(
                                context, Manifest.permission.READ_MEDIA_IMAGES,
                            ) == PackageManager.PERMISSION_GRANTED
                            hasPerm = granted
                        }
                    }
                    lifecycleOwner.lifecycle.addObserver(observer)
                    onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
                }

                val permLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestPermission(),
                ) { granted ->
                    hasPerm = granted
                    permDeniedOnce = !granted
                    prefs.edit().putBoolean("perm_denied_once", !granted).apply()
                }

                val requestImagesPermission = {
                    prefs.edit().putBoolean("asked_images_perm", true).apply()
                    permLauncher.launch(Manifest.permission.READ_MEDIA_IMAGES)
                }

                val openAppSettings = {
                    val i = Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:$packageName"),
                    )
                    runCatching { context.startActivity(i) }
                }

                val externalPickerLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.StartActivityForResult(),
                ) { res ->
                    val uris = extractUris(res.data)
                    if (res.resultCode == Activity.RESULT_OK && uris.isNotEmpty()) {
                        deliverResult(uris)
                    }
                }

                LaunchedEffect(hasPerm, rawOnly) {
                    items = emptyList()
                    if (!hasPerm) {
                        selected.clear()
                        cache().evictAll()
                        luma.evictAll()
                        return@LaunchedEffect
                    }
                    loading = true
                    items = withContext(Dispatchers.IO) { queryMedia(context.contentResolver, rawOnly) }
                    loading = false
                }

                val openSystemPicker = {
                    val i = Intent(MediaStore.ACTION_PICK_IMAGES).apply {
                        type = "image/*"
                        putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/x-adobe-dng", "image/dng", "image/*"))
                        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    }
                    runCatching { externalPickerLauncher.launch(i) }
                }

                val openSaf = {
                    val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                        putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/x-adobe-dng", "image/dng", "image/*"))
                        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    }
                    runCatching { externalPickerLauncher.launch(i) }
                }

                val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
                val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
                val topBlurBandHeight = statusBarTop + 72.dp
                val bottomBlurBandHeight = navBarBottom + 82.dp
                val allGrid = rememberLazyGridState()
                val rawGrid = rememberLazyGridState()
                val gridState = if (rawOnly) rawGrid else allGrid
                val view = LocalView.current
                val drag = remember(gridState, items) { GalleryDrag(gridState, items, selected, view) { cache().get(it) } }
                // Synchronise after composition commits; never write this slot during composition.
                DisposableEffect(drag) {
                    selectionDragSlot[0] = drag
                    onDispose { if (selectionDragSlot[0] === drag) selectionDragSlot[0] = null }
                }
                val thumbRevision = remember { mutableIntStateOf(0) }
                val topBarHandleHolder = remember { arrayOfNulls<TopBarHandle>(1) }
                val gridTopContentPadding = statusBarTop + 72.dp
                var topBarDarkBg by remember { mutableStateOf(colors.isDark) }
                val dens = context.resources.displayMetrics.density
                // Use the cached brightness of thumbnails actually under the controls. No idle
                // wakeups or bitmap pixel reads on the UI thread.
                LaunchedEffect(gridState, items, colors.isDark, statusBarTop) {
                    snapshotFlow {
                        thumbRevision.intValue
                        val layout = gridState.layoutInfo
                        val bandTop = statusBarTop.value * dens - layout.beforeContentPadding
                        val bandBottom = bandTop + 60f * dens
                        var weights = 0f
                        var sum = 0f
                        for (vi in layout.visibleItemsInfo) {
                            val top = vi.offset.y.toFloat()
                            if (top >= bandBottom) break
                            val weight = minOf(top + vi.size.height, bandBottom) - maxOf(top, bandTop)
                            if (weight <= 0f) continue
                            val luminance = luma.get(vi.key as? Long ?: continue) ?: continue
                            sum += luminance * weight
                            weights += weight
                        }
                        if (weights == 0f) colors.isDark else when {
                            sum < 118f * weights -> true
                            sum > 148f * weights -> false
                            else -> topBarDarkBg
                        }
                    }.collect { darkControls ->
                        topBarDarkBg = darkControls
                        WindowInsetsControllerCompat(window, window.decorView).isAppearanceLightStatusBars = !darkControls
                    }
                }
                val gridBottomContentPadding = navBarBottom + 82.dp

                // The page background lives in a native BackdropBlurView sibling behind this
                // ComposeView (see onCreate / showPickerHoldBackdrop): opaque page colour at rest,
                // blurred page snapshot while predictive back scales this ComposeView down, so the
                // shrinking card shows the frosted page underneath without any clipping/recompose
                // timing artefacts.
                Box(
                    modifier = Modifier
                        .fillMaxSize(),
                ) {
                    if (hasPerm && items.isNotEmpty()) {
                        LazyVerticalGrid(
                            columns = GridCells.Adaptive(108.dp),
                            state = gridState,
                            modifier = Modifier.fillMaxSize().galleryRange(drag),
                            contentPadding = PaddingValues(
                                start = 3.dp,
                                end = 3.dp,
                                top = gridTopContentPadding,
                                bottom = gridBottomContentPadding,
                            ),
                            horizontalArrangement = Arrangement.spacedBy(3.dp),
                            verticalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            itemsIndexed(items, key = { _, it -> it.id }) { _, media ->
                                val isSel = selected.containsKey(media.uri)
                                MediaGridCell(
                                    item = media,
                                    selected = isSel,
                                    cache = cache(),
                                    onLoaded = { thumbRevision.intValue++ },
                                    onToggle = {
                                        view.performHapticFeedback(if (Build.VERSION.SDK_INT >= 34)
                                            android.view.HapticFeedbackConstants.SEGMENT_TICK else android.view.HapticFeedbackConstants.CLOCK_TICK)
                                        if (selected.containsKey(media.uri)) {
                                            selected.remove(media.uri)
                                        } else {
                                            selected[media.uri] = true
                                        }
                                    },
                                )
                            }
                        }
                    } else {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(
                                    start = 28.dp,
                                    end = 28.dp,
                                    top = statusBarTop + 90.dp,
                                    bottom = bottomBlurBandHeight,
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            when {
                                !hasPerm -> {
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        Text(
                                                        text = "未授予照片访问权限",
                                                        style = CouiType.headlineXs,
                                                        color = colors.labelPrimary,
                                                    )
                                                    Spacer(Modifier.height(6.dp))
                                                    Text(
                                                        text = "允许访问后可在这里多选。也可以直接用系统相册或文件管理添加照片。",
                                                        style = CouiType.prose,
                                                        color = colors.labelSecondary,
                                                        textAlign = TextAlign.Center,
                                                    )
                                        Spacer(Modifier.height(24.dp))
                                        ActionPill(text = if (permDeniedOnce) "去设置开启" else "授权照片访问", primary = true) {
                                            if (permDeniedOnce) openAppSettings() else requestImagesPermission()
                                        }
                                        Spacer(Modifier.height(12.dp))
                                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                            ActionPill(text = "系统相册", primary = false) { openSystemPicker() }
                                            ActionPill(text = "文件管理", primary = false) { openSaf() }
                                        }
                                    }
                                }
                                loading -> Text("正在读取相册…", style = CouiType.bodyL, color = colors.labelSecondary)
                                rawOnly -> {
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        Text(
                                            text = "暂无 RAW 图片",
                                                                style = CouiType.headlineXs,
                                                                color = colors.labelPrimary,
                                        )
                                        Spacer(Modifier.height(22.dp))
                                        ActionPill(text = "查看全部图片", primary = true) { rawOnly = false }
                                        Spacer(Modifier.height(12.dp))
                                        ActionPill(text = "从文件管理选择", primary = false) { openSaf() }
                                    }
                                }
                                else -> {
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        Text(
                                            text = "相册中暂无图片",
                                                                style = CouiType.headlineXs,
                                                                color = colors.labelPrimary,
                                        )
                                        Spacer(Modifier.height(22.dp))
                                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                            ActionPill(text = "系统相册", primary = true) { openSystemPicker() }
                                            ActionPill(text = "文件管理", primary = false) { openSaf() }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // Pure progressive backdrop blur (NO white tint overlay sheet).
                    ProgressiveEdgeBlurBand(
                        isTopEdge = true,
                        height = topBlurBandHeight,
                        enabled = true,
                        cleanBlur = true,
                        modifier = Modifier.align(Alignment.TopCenter),
                    )

                    // Top toolbar: official ColorOS 17 material circle buttons + segment capsule with stroke glow,
                    // metaball chain bridging, background-luminance adaptive material/icon inversion, and unified
                    // COUITouchMotionAnimator deformation per container (icon/label always move with its surface).
                    val latestCloseAction by rememberUpdatedState(newValue = {
                        finish()
                    })
                    val latestRawChange by rememberUpdatedState(newValue = { r: Boolean -> rawOnly = r })
                    val latestSysPicker by rememberUpdatedState(newValue = { openSystemPicker() })
                    val latestSaf by rememberUpdatedState(newValue = { openSaf() })
                    AndroidView(
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .fillMaxWidth()
                            .statusBarsPadding()
                            .height(64.dp),
                        factory = { ctx ->
                            val h = buildPickerTopBar(
                                ctx = ctx,
                                bridge = bridge,
                                primaryColor = colors.primary.toArgb(),
                                labelPrimary = colors.labelPrimary.toArgb(),
                                initialDarkBg = topBarDarkBg,
                                initialRawOnly = rawOnly,
                                onClose = { latestCloseAction() },
                                onRawOnlyChange = { r -> latestRawChange(r) },
                                onSystemPicker = { latestSysPicker() },
                                onFileManager = { latestSaf() },
                            )
                            topBarHandleHolder[0] = h
                            h.root
                        },
                        update = {
                            topBarHandleHolder[0]?.applyState(
                                darkBg = topBarDarkBg,
                                rawOnly = rawOnly,
                                primaryColor = colors.primary.toArgb(),
                                labelPrimary = colors.labelPrimary.toArgb(),
                            )
                        },
                    )

                    // Bottom pure progressive backdrop blur.
                    ProgressiveEdgeBlurBand(
                        isTopEdge = false,
                        height = bottomBlurBandHeight,
                        enabled = true,
                        cleanBlur = true,
                        modifier = Modifier.align(Alignment.BottomCenter),
                    )

                    // Frosted floating selection capsule at bottom. While a range drag is in
                    // flight the live map contains provisional preview members; the bottom bar and
                    // Add must only ever observe/deliver the committed set (savedSelectionKeys
                    // reconstructs pre-drag membership from the range's sparse prior delta).
                    val committedSelection = savedSelectionKeys(selected, drag.range)
                    val cnt = committedSelection.size
                    val addEnabled = cnt > 0 && drag.range == null
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .navigationBarsPadding()
                            .padding(bottom = 10.dp, start = 24.dp, end = 24.dp)
                            .fillMaxWidth()
                            .height(56.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        FrostedMaterialSurface(
                            blurType = ColorOSMaterial.BLUR_BOTTOM_BAR,
                            radiusPx = 28.dp.value * context.resources.displayMetrics.density,
                            modifier = Modifier.matchParentSize(),
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(start = 22.dp, end = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                            text = if (cnt > 0) context.getString(R.string.selection_count, cnt) else context.getString(R.string.selection_hint),
                                            style = if (cnt > 0) CouiType.bodyL.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Medium, fontFamily = CouiFonts.fontFamilyFor(androidx.compose.ui.text.font.FontWeight.Medium.weight)) else CouiType.bodyS,
                                            color = if (cnt > 0) colors.labelPrimary else colors.labelSecondary,
                                            maxLines = 2,
                                            modifier = Modifier.weight(1f),
                                        )
                            val latestCommittedForAdd by rememberUpdatedState(committedSelection)
                            val latestAddEnabled by rememberUpdatedState(addEnabled)
                            val latestDeliverForAdd by rememberUpdatedState(newValue = { uris: List<Uri> -> deliverResult(uris) })
                            AndroidView(
                                modifier = Modifier
                                    .height(48.dp)
                                    .width(96.dp),
                                factory = { ctx ->
                                    val btn = MaterialSurfaceContainer(
                                        context = ctx,
                                        bridge = bridge,
                                        paletteDark = colors.isDark,
                                        blurType = ColorOSMaterial.BLUR_CHIP_TAB_SELECTED,
                                        strokeType = "TYPE_FRAMEWORK_CAPSULE_3",
                                        capsule = true,
                                        metaballParticipant = false,
                                    )
                                    btn.contentDescription = "添加所选图片"
                                    btn.isClickable = true
                                    btn.isFocusable = true
                                    btn.foreground = null
                                    val tv = TextView(ctx).apply {
                                        text = "添加"
                                        textSize = 16f
                                        includeFontPadding = false
                                        gravity = Gravity.CENTER
                                        setTextColor(AndroidColor.WHITE)
                                        CouiFonts.styleNativeTypeface(this, 500)
                                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                                    }
                                    btn.addView(
                                        tv,
                                        FrameLayout.LayoutParams(
                                            FrameLayout.LayoutParams.MATCH_PARENT,
                                            FrameLayout.LayoutParams.MATCH_PARENT,
                                            Gravity.CENTER,
                                        ),
                                    )
                                    btn
                                },
                                update = { btn ->
                                    btn.applySolidBackground(if (addEnabled) colors.primary.toArgb() else colors.primaryDisabled.toArgb())
                                    btn.isEnabled = addEnabled
                                    btn.alpha = if (addEnabled) 1f else 0.7f
                                    btn.setOnClickListener {
                                        // Re-read the latest committed snapshot at click time: a
                                        // second finger may tap Add while the drag pointer is still
                                        // held; provisional members from drag.range must never leak.
                                        val uris = latestCommittedForAdd
                                        if (latestAddEnabled && uris.isNotEmpty()) {
                                            latestDeliverForAdd(uris)
                                        }
                                    }
                                },
                            )
                        }
                    }
                    GalleryLift(drag)
                }
            }
        }

        returnController = SeamlessReturnController(
            activity = this,
            sessionId = intent.getStringExtra(EXTRA_SESSION_ID),
            launchEngineExtra = intent.getStringExtra(EXTRA_LAUNCH_ENGINE),
        ).also { it.startOnActivityCreate() }

        attachPreview(findViewById(android.R.id.content), bgColor)
    }

    private fun deliverResult(uris: List<Uri>) {
        if (delivered || closingLocally || isFinishing) return
        delivered = true
        val data = Intent()
        if (uris.isNotEmpty()) {
            data.data = uris.first()
        }
        if (uris.size > 1) {
            val cd = android.content.ClipData.newRawUri("images", uris[0])
            for (i in 1 until uris.size) cd.addItem(android.content.ClipData.Item(uris[i]))
            data.clipData = cd
        }
        data.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        setResult(Activity.RESULT_OK, data)
        finish()
    }

    private fun extractUris(data: Intent?): List<Uri> {
        val out = ArrayList<Uri>()
        if (data == null) return out
        data.data?.let { out.add(it) }
        data.clipData?.let { cd ->
            for (i in 0 until cd.itemCount) {
                val u = cd.getItemAt(i).uri
                if (!out.contains(u)) out.add(u)
            }
        }
        return out
    }

    private fun queryMedia(cr: android.content.ContentResolver, rawOnly: Boolean): List<MediaItem> {
        val list = ArrayList<MediaItem>(512)
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.MIME_TYPE,
        )
        val sel = if (rawOnly) "(${MediaStore.Images.Media.MIME_TYPE} LIKE '%dng%' OR ${MediaStore.Images.Media.DISPLAY_NAME} LIKE '%.dng')" else null
        val sort = "${MediaStore.Images.Media.DATE_ADDED} DESC, ${MediaStore.Images.Media._ID} DESC"
        try {
            cr.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                sel,
                null,
                sort,
            )?.use { c ->
                val idCol = c.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val nameCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
                val mimeCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.MIME_TYPE)
                while (c.moveToNext() && list.size < 3000) {
                    val id = c.getLong(idCol)
                    val name = c.getString(nameCol) ?: ""
                    val mime = c.getString(mimeCol) ?: ""
                    val isRaw = mime.contains("dng", ignoreCase = true) || name.endsWith(".dng", ignoreCase = true)
                    val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                    list.add(MediaItem(id, uri, name, isRaw))
                }
            }
        } catch (_: Throwable) {
        }
        return list
    }

    @Composable
    private fun FrostedMaterialSurface(
        blurType: String,
        radiusPx: Float,
        modifier: Modifier = Modifier,
        alphaScale: Float = 1f,
    ) {
        val context = LocalContext.current
        val bridge = LocalCouiBridge.current
        val colors = LocalCouiColors.current
        AndroidView(
            modifier = modifier,
            factory = { ctx ->
                View(ctx).apply {
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    isClickable = false
                }
            },
            update = { v ->
                val materialKey = Triple(blurType, colors.isDark, radiusPx)
                if (v.tag == materialKey) return@AndroidView
                v.tag = materialKey
                ColorOSMaterial.frosted(
                    view = v,
                    bridge = bridge,
                    dark = colors.isDark,
                    blurType = blurType,
                    radiusPx = radiusPx,
                    alphaScale = alphaScale,
                    edgeAlpha = 0.34f,
                    edgeType = ColorOSMaterial.EDGE_TYPE_RECTANGLE,
                    withShadow = false,
                )
            },
        )
    }

    @Composable
    private fun MaterialCircleButton(
        iconRes: Int,
        contentDesc: String,
        blurType: String,
        onClick: () -> Unit,
    ) {
        val context = LocalContext.current
        val bridge = LocalCouiBridge.current
        val colors = LocalCouiColors.current
        Box(
            modifier = Modifier.size(48.dp),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .couiElasticDrag(
                        enabled = true,
                        maxTranslationDp = 6f,
                        pressScaleTarget = 0.91f,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                AndroidView(
                    modifier = Modifier.size(40.dp),
                    factory = { ctx ->
                        ColorOSMaterial.createFrostedCircleButton(
                            context = ctx,
                            bridge = bridge,
                            dark = colors.isDark,
                            iconRes = iconRes,
                            blurType = blurType,
                            contentDesc = contentDesc,
                            onClick = { onClick() },
                            iconColorRes = if (colors.isDark) AndroidColor.WHITE else AndroidColor.rgb(0x1A, 0x1A, 0x1C),
                            sizeDp = 40f,
                        ).apply {
                            layoutParams = android.view.ViewGroup.LayoutParams(
                                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                            )
                        }
                    },
                    update = { v -> v.contentDescription = contentDesc },
                )
            }
        }
    }

    @Composable
    private fun FilterSegment(label: String, selected: Boolean, onClick: () -> Unit) {
        val colors = LocalCouiColors.current
        val context = LocalContext.current
        val radiusPx = 17.dp.value * context.resources.displayMetrics.density
        Box(
            modifier = Modifier
                .height(34.dp)
                .couiElasticDrag(
                    enabled = true,
                    maxTranslationDp = 4f,
                    pressScaleTarget = 0.92f,
                )
                .semantics {
                    role = Role.Tab
                    stateDescription = if (selected) "已选中" else "未选中"
                }
                .clip(RoundedCornerShape(17.dp))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onClick,
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (selected) {
                FrostedMaterialSurface(
                    blurType = ColorOSMaterial.BLUR_CHIP_TAB_SELECTED,
                    radiusPx = radiusPx,
                    modifier = Modifier.matchParentSize(),
                )
            }
            Text(
                text = label,
                style = if (selected) CouiType.bodyS.copy(fontWeight = FontWeight.Medium, fontFamily = CouiFonts.fontFamilyFor(FontWeight.Medium.weight)) else CouiType.bodyS,
                color = if (selected) Color.White else colors.labelPrimary,
                modifier = Modifier.padding(horizontal = 14.dp),
            )
        }
    }

    @Composable
    private fun ActionPill(text: String, primary: Boolean, onClick: () -> Unit) {
        val colors = LocalCouiColors.current
        val context = LocalContext.current
        val radiusPx = 23.dp.value * context.resources.displayMetrics.density
        Box(
            modifier = Modifier
                .heightIn(min = 46.dp)
                .couiElasticDrag(
                    enabled = true,
                    maxTranslationDp = 5f,
                    pressScaleTarget = 0.93f,
                )
                .semantics { role = Role.Button }
                .clip(RoundedCornerShape(23.dp))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onClick,
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (primary) {
                Box(
                    modifier = Modifier
                        .matchParentSize()
                        .background(colors.primary),
                )
            } else {
                FrostedMaterialSurface(
                    blurType = ColorOSMaterial.BLUR_SECONDARY_BUTTON,
                    radiusPx = radiusPx,
                    modifier = Modifier.matchParentSize(),
                )
            }
            Text(
                text = text,
                style = CouiType.buttonMedium,
                color = if (primary) Color.White else colors.labelPrimary,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 11.dp),
            )
        }
    }

    @Composable
    private fun MediaGridCell(
        item: MediaItem,
        selected: Boolean,
        cache: LruCache<Long, Bitmap>,
        onLoaded: () -> Unit,
        onToggle: () -> Unit,
    ) {
        val context = LocalContext.current
        val colors = LocalCouiColors.current
        val bmpState = produceState<Bitmap?>(initialValue = cache.get(item.id), key1 = item.id) {
            val cached = cache.get(item.id)
            if (cached != null && !cached.isRecycled) {
                value = cached
                return@produceState
            }
            value = suspendCancellableCoroutine { continuation ->
                val signal = CancellationSignal()
                val worker = launch(thumbnailIO) {
                    val bitmap = runCatching {
                        context.contentResolver.loadThumbnail(item.uri, Size(360, 360), signal)
                    }.getOrNull()
                    if (bitmap != null && !signal.isCanceled) {
                        if (bitmap.config != Bitmap.Config.HARDWARE) {
                            var sum = 0f
                            for (x in 1..5) for (y in 1..4) {
                                val c = bitmap.getPixel(bitmap.width * x / 6, bitmap.height * y / 5)
                                sum += .2126f * AndroidColor.red(c) + .7152f * AndroidColor.green(c) + .0722f * AndroidColor.blue(c)
                            }
                            luma.put(item.id, sum / 20f)
                        }
                        cache.put(item.id, bitmap)
                    }
                    continuation.resume(bitmap)
                }
                continuation.invokeOnCancellation { signal.cancel(); worker.cancel() }
            }
            onLoaded()
        }
        val interaction = remember { MutableInteractionSource() }
        val pressed by interaction.collectIsPressedAsState()
        val scale by animateFloatAsState(when { pressed -> .92f; selected -> .955f; else -> 1f },
            spring(.79f, 620f), label = "thumbnail press")
        Box(
            modifier = Modifier
                .aspectRatio(1f)
                .graphicsLayer { scaleX = scale; scaleY = scale }
                .semantics(mergeDescendants = true) {
                    contentDescription = (if (item.isRaw) "RAW 图片 " else "图片 ") + item.name
                    stateDescription = if (selected) "已选中" else "未选中"
                }
                .clip(RoundedCornerShape(8.dp))
                .toggleable(value = selected, interactionSource = interaction, indication = null,
                    role = Role.Checkbox, onValueChange = { onToggle() })
                .background(colors.card),
        ) {
            val bmp = bmpState.value
            if (bmp != null && !bmp.isRecycled) {
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                )
            }
            if (item.isRaw) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(6.dp)
                        .clip(RoundedCornerShape(5.dp))
                        .background(Color.Black.copy(alpha = 0.55f))
                        .padding(horizontal = 4.dp, vertical = 1.dp),
                ) {
                    Text(text = "RAW", style = CouiType.tag.copy(fontSize = 9.sp, lineHeight = 12.sp), color = Color.White)
                }
            }
            if (selected) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(colors.primary.copy(alpha = 0.22f)),
                )
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(6.dp)
                        .size(24.dp)
                        .clip(CircleShape)
                        .background(colors.primary),
                    contentAlignment = Alignment.Center,
                ) {
                    Canvas(modifier = Modifier.size(14.dp)) {
                        val p = Path().apply {
                            moveTo(size.width * 0.18f, size.height * 0.52f)
                            lineTo(size.width * 0.42f, size.height * 0.76f)
                            lineTo(size.width * 0.84f, size.height * 0.26f)
                        }
                        drawPath(
                            path = p,
                            color = Color.White,
                            style = androidx.compose.ui.graphics.drawscope.Stroke(width = 2.2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
                        )
                    }
                }
            }
        }
    }
}
