package com.imaging.capability.ui.panel

import android.Manifest
import android.animation.ValueAnimator
import android.app.Activity
import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.provider.MediaStore
import android.provider.Settings
import android.util.LruCache
import android.util.Size
import android.util.TypedValue
import android.view.Choreographer
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.zIndex
import androidx.core.content.ContextCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.imaging.capability.R
import com.imaging.capability.ui.components.BackdropBlurView
import com.imaging.capability.ui.components.HdrSelectionStatusText
import com.imaging.capability.ui.components.LiquidBridgeSolve
import com.imaging.capability.ui.components.LiquidMetaballGeometry
import com.imaging.capability.ui.components.ProgressiveEdgeBlurBand
import com.imaging.capability.ui.components.SourceHandoff
import com.imaging.capability.ui.components.SourceMotion
import com.imaging.capability.ui.components.SurfaceFrame
import com.imaging.capability.ui.components.blendArgbInt
import com.imaging.capability.ui.components.drawLiquidMetaballBridge
import com.imaging.capability.ui.components.smoothStep
import com.imaging.capability.ui.coui.CouiBridge
import com.imaging.capability.ui.material.ColorOSMaterial
import com.imaging.capability.ui.material.CouiGlassPreset
import com.imaging.capability.ui.material.CouiLocalGlassLayer
import com.imaging.capability.ui.material.CouiLocalGlassRimLayer
import com.imaging.capability.ui.material.MaterialRecipes
import com.imaging.capability.ui.material.MaterialSurfaceContainer
import com.imaging.capability.ui.material.MetaballBridgeDrawer
import com.imaging.capability.ui.material.SdfDropShadowDrawer
import com.imaging.capability.ui.material.SmoothPageClip
import com.imaging.capability.ui.material.applyModalRecipe
import com.imaging.capability.ui.material.buildDualEdgeProgressiveBlurEffect
import com.imaging.capability.ui.material.buildSmoothRoundRectPath
import com.imaging.capability.ui.material.drawCouiGroundedBottomShadow
import com.imaging.capability.ui.theme.CouiFonts
import com.imaging.capability.ui.theme.CouiType
import com.imaging.capability.ui.theme.LocalCouiBridge
import com.imaging.capability.ui.theme.TypeScale
import com.imaging.capability.ui.theme.LocalCouiColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import android.graphics.Color as AndroidColor

/** Back-channel between StudioRoot's predictive-back callback and the in-window gallery morph. */
internal class GalleryBackBridge {
    var motion: SourceMotion? = null
    var grab: () -> Unit = {}
    var cancel: () -> Unit = {}
    var commit: () -> Unit = {}
    var reopenIfClosing: () -> Boolean = { false }
}

@Composable
internal fun GalleryPickerOverlay(
    backBridge: GalleryBackBridge,
    origin: () -> Rect?,
    centerCapsule: () -> Rect? = { null },
    onSource: (alpha: Float, scale: Float) -> Unit,
    onOpenProgress: (Float) -> Unit = {},
    onBlurProgress: (Float) -> Unit = {},
    mainBackdropLayer: GraphicsLayer? = null,
    backdrop: Bitmap?,
    onDeliver: (List<Uri>) -> Unit,
    onOpenSystemPicker: () -> Unit,
    onOpenSaf: () -> Unit,
    onClosed: () -> Unit,
) {
    val context = LocalContext.current
    val colors = LocalCouiColors.current
    val bridge = LocalCouiBridge.current
    val view = LocalView.current
    val dpScale = LocalDensity.current.density
    val window = (context as? Activity)?.window
    val recipe = remember(bridge, colors.isDark) {
        MaterialRecipes.modalBackdrop(bridge, colors.isDark, MaterialRecipes.ModalSurface.FULLSCREEN_GALLERY)
    }
    val prefs = remember { context.getSharedPreferences("rawjxl_picker_state", Context.MODE_PRIVATE) }

    val latestOnSource by rememberUpdatedState(onSource)
    val latestOnOpenProgress by rememberUpdatedState(onOpenProgress)
    val latestOnBlurProgress by rememberUpdatedState(onBlurProgress)
    val latestClosed by rememberUpdatedState(onClosed)
    val latestOrigin by rememberUpdatedState(origin)
    val latestCapsule by rememberUpdatedState(centerCapsule)
    val latestDeliver by rememberUpdatedState(onDeliver)

    var hasPerm by remember { mutableStateOf(hasPhotoPermission(context)) }
    var permDeniedOnce by remember { mutableStateOf(prefs.getBoolean("perm_denied_once", false)) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasPerm = hasPhotoPermission(context)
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
    val requestImagesPermission: () -> Unit = {
        prefs.edit().putBoolean("asked_images_perm", true).apply()
        permLauncher.launch(requiredPhotoPermission())
    }
    val openAppSettings: () -> Unit = {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")),
            )
        }
    }

    // RAW is the default view. Both RAW and All lists are queried once per permission grant so
    // switching RAW <-> 全部 is 0ms instantaneous with zero blank loading flash, while still
    // finding older RAW files beyond the first 3000 non-RAW photos.
    var rawOnly by rememberSaveable { mutableStateOf(true) }
    val knownRawUris = remember { mutableSetOf<Uri>() }
    var loadingRaw by remember { mutableStateOf(hasPerm) }
    var loadingAll by remember { mutableStateOf(hasPerm) }
    var rawItems by remember { mutableStateOf(emptyList<MediaItem>()) }
    var allItems by remember { mutableStateOf<List<MediaItem>?>(null) }
    val items = remember(rawOnly, rawItems, allItems) {
        if (rawOnly) rawItems else (allItems ?: emptyList())
    }
    val loading = if (rawOnly) loadingRaw else loadingAll
    val selectionDragSlot = remember { arrayOfNulls<GalleryDrag>(1) }
    val selected = rememberSaveable(saver = listSaver(
        save = { selection: androidx.compose.runtime.snapshots.SnapshotStateMap<Uri, Boolean> ->
            selectionDragSlot[0]?.committedKeys() ?: selection.keys.toList()
        },
        restore = { keys -> mutableStateMapOf<Uri, Boolean>().apply { keys.forEach { put(it, true) } } },
    )) { mutableStateMapOf<Uri, Boolean>() }

    LaunchedEffect(hasPerm) {
        if (!hasPerm) {
            rawItems = emptyList()
            allItems = null
            loadingRaw = false
            loadingAll = false
            selected.clear()
            cache().evictAll()
            luma.evictAll()
            return@LaunchedEffect
        }
        loadingRaw = true
        loadingAll = true
        val rawLoaded = withContext(Dispatchers.IO) { queryMedia(context.contentResolver, rawOnly = true) }
        for (m in rawLoaded) if (m.isRaw) knownRawUris.add(m.uri)
        rawItems = rawLoaded
        loadingRaw = false

        val allLoaded = withContext(Dispatchers.IO) { queryMedia(context.contentResolver, rawOnly = false) }
        for (m in allLoaded) if (m.isRaw) knownRawUris.add(m.uri)
        allItems = allLoaded
        loadingAll = false
    }

    val gridState = rememberLazyGridState()
    val drag = remember(gridState, items) { GalleryDrag(gridState, items, selected, view) { cache().get(it) } }
    DisposableEffect(drag) {
        selectionDragSlot[0] = drag
        onDispose { if (selectionDragSlot[0] === drag) selectionDragSlot[0] = null }
    }

    // ---- Same-window spring morph -----------------------------------------------------------
    val bounds = remember { Rect() }
    val frame = remember { mutableStateOf<SurfaceFrame?>(null) }
    val closing = remember { mutableStateOf(false) }
    val delivered = remember { mutableStateOf(false) }

    fun expanded() = SurfaceFrame.of(bounds, 0f, 1f)
    fun source(): SurfaceFrame {
        val rect = latestOrigin()
        if (rect != null && !rect.isEmpty && Rect.intersects(rect, bounds)) {
            return SurfaceFrame.of(rect, minOf(rect.width(), rect.height()) / 2f, 0f)
        }
        return expanded().copy(open = 0f, blur = 0f)
    }

    fun boundaryErrPx(f: SurfaceFrame): Float {
        val rect = latestOrigin()
        return if (rect != null && !rect.isEmpty) SourceHandoff.boundaryErrorPx(f, rect) else 1e6f
    }

    val motion = remember {
        SourceMotion(
            render = { f ->
                frame.value = f
                latestOnOpenProgress(f.open)
                latestOnBlurProgress(f.blur)
                // Strictly binary sub-pixel handoff keyed to outer edge + corner error (<= 0.30 dp)
                // so the resting frosted "+" circle and morphing glass droplet swap seamlessly.
                latestOnSource(SourceHandoff.binaryRealSourceAlpha(boundaryErrPx(f), dpScale), f.sourceScale)
                androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
            },
            settled = { open -> if (!open) latestClosed() },
            onLandingImpact = { intensity ->
                com.imaging.capability.ui.components.performLandingHaptic(view, intensity)
            },
        ).apply {
            density = dpScale
            viewportPortrait = bounds.height() >= bounds.width()
        }
    }

    fun close() {
        if (closing.value) return
        closing.value = true
        if (bounds.isEmpty) latestClosed() else motion.settle(source())
    }

    fun reopenIfClosing(): Boolean {
        if (closing.value && !delivered.value) {
            closing.value = false
            motion.settle(expanded())
            return true
        }
        return false
    }

    fun deliver() {
        if (delivered.value || closing.value) return
        // Re-read the committed snapshot at click time; provisional range members never leak.
        val committed = savedSelectionKeys(selected, drag.range)
        if (committed.isEmpty()) return
        delivered.value = true
        latestDeliver(committed)
        close()
    }

    fun switchFilter(targetRawOnly: Boolean) {
        drag.cancelActiveDrag()
        if (targetRawOnly && !rawOnly) {
            pruneSelectionForRawFilter(selected, knownRawUris)
        }
        rawOnly = targetRawOnly
    }

    DisposableEffect(motion) {
        backBridge.motion = motion
        backBridge.grab = { if (!closing.value) motion.grab() }
        backBridge.cancel = { if (!closing.value) motion.settle(expanded()) }
        backBridge.commit = { close() }
        backBridge.reopenIfClosing = { reopenIfClosing() }
        onDispose {
            motion.stop()
            backBridge.motion = null
            backBridge.grab = {}
            backBridge.cancel = {}
            backBridge.commit = {}
            backBridge.reopenIfClosing = { false }
            latestOnOpenProgress(0f)
            latestOnBlurProgress(0f)
            latestOnSource(1f, 1f)
        }
    }

    DisposableEffect(window) {
        onDispose {
            if (window != null) {
                WindowInsetsControllerCompat(window, window.decorView).isAppearanceLightStatusBars = !colors.isDark
            }
        }
    }

    // Keep top & bottom floating glass bars smoothly adapted to the thumbnails scrolling behind them.
    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val topBlurBandHeight = statusBarTop + 72.dp
    val bottomBlurBandHeight = navBarBottom + 82.dp
    val gridTopContentPadding = statusBarTop + 72.dp
    val gridBottomContentPadding = navBarBottom + 82.dp
    var topBarDarkBg by remember { mutableStateOf(colors.isDark) }
    var bottomBarDarkBg by remember { mutableStateOf(colors.isDark) }
    val thumbRevision = remember { mutableIntStateOf(0) }
    LaunchedEffect(gridState, items, colors.isDark, statusBarTop, navBarBottom) {
        snapshotFlow {
            thumbRevision.intValue
            val layout = gridState.layoutInfo
            val topStart = statusBarTop.value * dpScale - layout.beforeContentPadding
            val topEnd = topStart + 60f * dpScale
            val viewportH = layout.viewportSize.height.toFloat()
            val botEnd = viewportH - navBarBottom.value * dpScale - layout.beforeContentPadding
            val botStart = botEnd - 64f * dpScale

            var topW = 0f; var topSum = 0f
            var botW = 0f; var botSum = 0f
            for (vi in layout.visibleItemsInfo) {
                val itemTop = vi.offset.y.toFloat()
                val itemBot = itemTop + vi.size.height
                val wTop = minOf(itemBot, topEnd) - maxOf(itemTop, topStart)
                val wBot = minOf(itemBot, botEnd) - maxOf(itemTop, botStart)
                if (wTop <= 0f && wBot <= 0f) continue
                val luminance = luma.get(vi.key as? Long ?: continue) ?: continue
                if (wTop > 0f) { topSum += luminance * wTop; topW += wTop }
                if (wBot > 0f) { botSum += luminance * wBot; botW += wBot }
            }
            val nextTop = if (topW == 0f) colors.isDark else when {
                topSum < 118f * topW -> true
                topSum > 148f * topW -> false
                else -> topBarDarkBg
            }
            val nextBot = if (botW == 0f) colors.isDark else when {
                botSum < 118f * botW -> true
                botSum > 148f * botW -> false
                else -> bottomBarDarkBg
            }
            nextTop to nextBot
        }.distinctUntilChanged().collect { (darkTop, darkBot) ->
            val topChanged = topBarDarkBg != darkTop
            topBarDarkBg = darkTop
            bottomBarDarkBg = darkBot
            if (window != null && topChanged) {
                WindowInsetsControllerCompat(window, window.decorView).isAppearanceLightStatusBars = !darkTop
            }
        }
    }

    val bottomDarkFractionState = animateFloatAsState(
        targetValue = if (bottomBarDarkBg) 1f else 0f,
        animationSpec = tween(durationMillis = 340, easing = FastOutSlowInEasing),
        label = "galleryBottomAdaptiveDark",
    )

    val latestCloseAction by rememberUpdatedState(newValue = { close() })
    val latestRawChange by rememberUpdatedState(newValue = { target: Boolean -> switchFilter(target) })
    val latestSysPicker by rememberUpdatedState(newValue = { onOpenSystemPicker() })
    val latestSaf by rememberUpdatedState(newValue = { onOpenSaf() })
    val topBarHandleHolder = remember { arrayOfNulls<PickerTopBarHandle>(1) }

    val metaballSolve = remember { LiquidBridgeSolve() }
    val metaballFillPath = remember { Path() }
    val metaballRimPath = remember { Path() }
    val metaballShadowDrawer = remember { SdfDropShadowDrawer() }
    val midFlightRimPath = remember { Path() }
    val capsuleRectF = remember { android.graphics.RectF() }
    val endcapScratch = remember { FloatArray(3) }
    val adheringIconTint = remember(bridge, colors.isDark) {
        Color(
            bridge?.themeColor(
                "couiColorLabelSecondary",
                colors.isDark,
                if (colors.isDark) 0x99FFFFFF.toInt() else 0x8A000000.toInt(),
            ) ?: colors.labelSecondary.toArgb(),
        )
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .onSizeChanged { size ->
                val initial = bounds.isEmpty
                val rotated = !initial && ((bounds.width() > bounds.height()) != (size.width > size.height))
                bounds.set(0, 0, size.width, size.height)
                motion.density = dpScale
                motion.viewportPortrait = bounds.height() >= bounds.width()
                if (initial) motion.snap(source())
                if (closing.value) {
                    if (rotated) latestClosed() else motion.settle(source())
                } else if (initial) motion.settle(expanded())
                else motion.snap(expanded())
            },
    ) {
        // API 30 static blurred fallback; API 31+ drives live GPU optical blur on MainActivity page.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            AndroidView(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { alpha = frame.value?.blur ?: 0f },
                factory = { ctx ->
                    BackdropBlurView(ctx).apply {
                        inversePin = false
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                        isClickable = false
                    }
                },
                update = { v ->
                    v.inversePin = false
                    v.applyModalRecipe(recipe, backdrop)
                },
            )
        }

        // Recipe scrim, multiplied by frame.blur so scrim and live optical blur stay locked.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer { alpha = frame.value?.blur ?: 0f }
                .background(Color(recipe.scrimColor))
                .pointerInput(closing.value) {
                    detectTapGestures { offset ->
                        val rect = latestOrigin()
                        if (closing.value && rect != null && rect.contains(offset.x.toInt(), offset.y.toInt())) {
                            reopenIfClosing()
                        }
                    }
                },
        )

        // Viscous liquid metaball bridge connecting the departing/returning white "+" droplet to
        // the adjacent right endcap of the bottom navigation capsule.
        Canvas(modifier = Modifier.fillMaxSize()) {
            val f = frame.value ?: return@Canvas
            val originRect = latestOrigin()
            val cap = latestCapsule()
            if (originRect != null && cap != null && !cap.isEmpty) {
                capsuleRectF.set(cap.left.toFloat(), cap.top.toFloat(), cap.right.toFloat(), cap.bottom.toFloat())
                if (LiquidMetaballGeometry.resolveCapsuleEndcap(capsuleRectF, originRect.exactCenterX(), endcapScratch)) {
                    LiquidMetaballGeometry.solve(
                        anchorX = endcapScratch[0],
                        anchorY = endcapScratch[1],
                        anchorRadius = endcapScratch[2],
                        frame = f,
                        density = density,
                        out = metaballSolve,
                    )
                    if (metaballSolve.visible) {
                        val anchorCol = if (colors.isDark) Color(0x9E282A30) else Color(0xC8F4F5F8)
                        val glassCol = if (colors.isDark) Color(0x9E26282E) else Color(0xBCEEF0F4)
                        val morphBlend = smoothStep(0.03f, 0.34f, f.open)
                        val movingCol = androidx.compose.ui.graphics.lerp(glassCol, colors.backgroundWithCard, morphBlend)
                        val rimCol = if (colors.isDark) Color(0x38FFFFFF) else Color(0xD8FFFFFF)
                        drawLiquidMetaballBridge(
                            solve = metaballSolve,
                            bridgePath = metaballFillPath,
                            rimPath = metaballRimPath,
                            anchorColor = anchorCol,
                            movingColor = movingCol,
                            rimColor = rimCol,
                            shadowDrawer = metaballShadowDrawer,
                            dark = colors.isDark,
                        )
                    }
                }
            }
        }

        // Unified ColorOS 17 local frosted glass shell + grounded bottom shadow BEHIND the morphing
        // page across the entire flight (skips GPU blur above open >= 0.42f while keeping the
        // grounded bottom drop shadow continuous behind the opaque page until full-screen settle).
        CouiLocalGlassLayer(
            backdropLayer = mainBackdropLayer,
            backdropBaseColor = colors.backgroundWithCard,
            frameProvider = { frame.value },
            preset = CouiGlassPreset.FLOATING_PANEL,
            dark = colors.isDark,
            applySourceScale = true,
            sourceSolidColor = null,
            sourceLandingAlphaProvider = {
                val f = frame.value
                if (f != null) SourceHandoff.binaryRealSourceAlpha(boundaryErrPx(f), dpScale) else 1f
            },
            fadeRimAtFullScreen = true,
            skipGlassBlurAbove = 0.42f,
            drawRim = false,
            keepShadowDuringMorph = true,
            modifier = Modifier.fillMaxSize(),
        )

        // Centered, undistorted crop sharing SmoothPageClip (exact buildSmoothRoundRectPath
        // contour as CouiLocalGlassLayer -> zero double corners or misalignment).
        Box(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    val f = frame.value
                    if (f == null || SourceHandoff.binaryRealSourceAlpha(boundaryErrPx(f), dpScale) >= 1f) {
                        alpha = 0f
                        clip = false
                        return@graphicsLayer
                    }
                    val settledFull = f.open >= 0.999f &&
                        f.corner <= 0.5f &&
                        kotlin.math.abs(f.cx - size.width * 0.5f) <= 0.5f &&
                        kotlin.math.abs(f.cy - size.height * 0.5f) <= 0.5f &&
                        f.width >= size.width - 0.5f &&
                        f.height >= size.height - 0.5f
                    if (settledFull) {
                        translationX = 0f
                        translationY = 0f
                        scaleX = 1f
                        scaleY = 1f
                        alpha = 1f
                        shape = RectangleShape
                        clip = false
                    } else {
                        val s = f.contentScale(size.width, size.height)
                        val landScale = SourceHandoff.morphShellScale(f)
                        translationX = f.cx - size.width / 2f
                        translationY = f.cy - size.height / 2f
                        scaleX = s * landScale
                        scaleY = s * landScale
                        alpha = 1f
                        shape = SmoothPageClip(f, s)
                        clip = true
                    }
                },
        ) {
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .drawBehind {
                        val fFill = frame.value
                        val coverAlpha = smoothStep(0.03f, 0.34f, fFill?.open ?: 0f)
                        if (coverAlpha > 0.002f) {
                            drawRect(colors.backgroundWithCard.copy(alpha = coverAlpha))
                        }
                    },
            )
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { alpha = frame.value?.contentAlpha ?: 0f },
            ) {
                val gridHeightPx = remember { mutableIntStateOf(0) }
                val topBandPx = topBlurBandHeight.value * dpScale
                val botBandPx = bottomBlurBandHeight.value * dpScale
                val useCustomDualEdgeBlur = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                val dualEdgeBlurEffect = remember(gridHeightPx.intValue, topBandPx, botBandPx, dpScale) {
                    if (useCustomDualEdgeBlur && gridHeightPx.intValue > 2) {
                        buildDualEdgeProgressiveBlurEffect(
                            viewHeightPx = gridHeightPx.intValue,
                            topBandPx = topBandPx,
                            botBandPx = botBandPx,
                            maxBlurPx = (13.5f * dpScale).coerceIn(34f, 48f),
                        )
                    } else null
                }
                if (hasPerm && items.isNotEmpty()) {
                    LazyVerticalGrid(
                        columns = GridCells.Adaptive(108.dp),
                        state = gridState,
                        modifier = Modifier
                            .fillMaxSize()
                            .onSizeChanged { gridHeightPx.intValue = it.height }
                            .graphicsLayer {
                                if (dualEdgeBlurEffect != null) {
                                    renderEffect = dualEdgeBlurEffect
                                }
                            }
                            .galleryRange(drag),
                        contentPadding = PaddingValues(
                            start = 3.dp,
                            end = 3.dp,
                            top = gridTopContentPadding,
                            bottom = gridBottomContentPadding,
                        ),
                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        itemsIndexed(
                            items,
                            key = { _, it -> it.id },
                            contentType = { _, _ -> "media" },
                        ) { _, media ->
                            MediaGridCell(
                                item = media,
                                isSelectedProvider = { selected.containsKey(media.uri) },
                                poseProvider = { drag.poseFor(media.id) },
                                context = context,
                                cardBg = colors.card,
                                primaryColor = colors.primary,
                                density = dpScale,
                                cache = cache(),
                                luma = luma,
                                onLoaded = { thumbRevision.intValue++ },
                                onToggle = {
                                    if (!closing.value && !delivered.value) {
                                        view.performHapticFeedback(
                                            if (Build.VERSION.SDK_INT >= 34) HapticFeedbackConstants.SEGMENT_TICK
                                            else HapticFeedbackConstants.CLOCK_TICK,
                                        )
                                        if (selected.containsKey(media.uri)) {
                                            selected.remove(media.uri)
                                        } else {
                                            selected[media.uri] = true
                                        }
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
                                    ActionPill(
                                        text = if (permDeniedOnce) "去设置开启" else "授权照片访问",
                                        primary = true,
                                    ) {
                                        if (permDeniedOnce) openAppSettings() else requestImagesPermission()
                                    }
                                    Spacer(Modifier.height(12.dp))
                                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                        ActionPill(text = "系统相册", primary = false) { latestSysPicker() }
                                        ActionPill(text = "文件管理", primary = false) { latestSaf() }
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
                                    ActionPill(text = "查看全部图片", primary = true) { switchFilter(false) }
                                    Spacer(Modifier.height(12.dp))
                                    ActionPill(text = "从文件管理选择", primary = false) { latestSaf() }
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
                                        ActionPill(text = "系统相册", primary = true) { latestSysPicker() }
                                        ActionPill(text = "文件管理", primary = false) { latestSaf() }
                                    }
                                }
                            }
                        }
                    }
                }

                // Headless physics/frame driver; there is deliberately no floating 78dp thumbnail.
                GalleryDragEffect(drag)

                // On API 33+ (ColorOS 17), our custom 3-tier hardware dual-edge progressive blur
                // runs directly on LazyVerticalGrid's graphicsLayer — staying 100% intact during
                // predictive-back drags & morphs with ZERO corner bleed and locked 144 FPS.
                // Keep native ProgressiveEdgeBlurBand only as an API 30-32 fallback.
                if (!useCustomDualEdgeBlur) {
                    ProgressiveEdgeBlurBand(
                        isTopEdge = true,
                        height = topBlurBandHeight,
                        enabled = true,
                        alphaProvider = { smoothStep(0.95f, 1.0f, frame.value?.open ?: 1f) },
                        cleanBlur = true,
                        modifier = Modifier.align(Alignment.TopCenter),
                    )
                }

                // Material top bar: close, All/RAW sliding segment, system gallery + file manager balls.
                // Height 78 dp gives full headroom for grounded bottom drop shadows under 48 dp controls.
                AndroidView(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .height(78.dp),
                    factory = { ctx ->
                        val h = buildPickerTopBar(
                            ctx = ctx,
                            bridge = bridge,
                            primaryColor = colors.primary.toArgb(),
                            initialDarkBg = topBarDarkBg,
                            initialRawOnly = rawOnly,
                            onClose = { latestCloseAction() },
                            onRawOnlyChange = { target -> latestRawChange(target) },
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
                        )
                    },
                )

                if (!useCustomDualEdgeBlur) {
                    ProgressiveEdgeBlurBand(
                        isTopEdge = false,
                        height = bottomBlurBandHeight,
                        enabled = true,
                        alphaProvider = { smoothStep(0.95f, 1.0f, frame.value?.open ?: 1f) },
                        cleanBlur = true,
                        modifier = Modifier.align(Alignment.BottomCenter),
                    )
                }

                val committedSelection = savedSelectionKeys(selected, drag.range)
                val cnt = committedSelection.size
                val addEnabled = !delivered.value && !closing.value && cnt > 0
                GalleryAdaptiveBottomBar(
                    cnt = cnt,
                    addEnabled = addEnabled,
                    darkFractionProvider = { bottomDarkFractionState.value },
                    primaryColor = colors.primary,
                    primaryDisabledColor = colors.primaryDisabled,
                    onDeliver = { deliver() },
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .navigationBarsPadding()
                        .padding(bottom = 10.dp, start = 24.dp, end = 24.dp)
                        .fillMaxWidth()
                        .height(60.dp),
                )
            }
        }

        // Unified ColorOS 17 dual-pole optical rim drawn ABOVE the morphing page across the ENTIRE
        // open/close flight (100% aligned with Settings, About, and resting controls; zero pop at 0.45)
        // + exact 24 dp ic_nav_add adhering icon matching resting "+".
        CouiLocalGlassRimLayer(
            frameProvider = { frame.value },
            preset = CouiGlassPreset.FLOATING_PANEL,
            dark = colors.isDark,
            applySourceScale = true,
            sourceLandingAlphaProvider = {
                val f = frame.value
                if (f != null) SourceHandoff.binaryRealSourceAlpha(boundaryErrPx(f), dpScale) else 1f
            },
            fadeRimAtFullScreen = true,
            modifier = Modifier.fillMaxSize(),
        )
        Image(
            painter = painterResource(R.drawable.ic_nav_add),
            contentDescription = null,
            colorFilter = ColorFilter.tint(adheringIconTint),
            modifier = Modifier
                .size(24.dp)
                .graphicsLayer {
                    val fAdhere = frame.value ?: run { alpha = 0f; return@graphicsLayer }
                    val bErrPx = boundaryErrPx(fAdhere)
                    if (SourceHandoff.binaryRealSourceAlpha(bErrPx, dpScale) >= 1f) {
                        alpha = 0f
                        return@graphicsLayer
                    }
                    val iconAlpha = 1f - smoothStep(0.06f, 0.28f, fAdhere.open)
                    if (iconAlpha <= 0.005f) {
                        alpha = 0f
                        return@graphicsLayer
                    }
                    val liftP = smoothStep(8f * dpScale, 100f * dpScale, bErrPx)
                    val sc = (1f + 0.14f * liftP) * SourceHandoff.morphShellScale(fAdhere)
                    val tx = fAdhere.cx
                    val ty = fAdhere.cy - fAdhere.height * 0.04f * liftP
                    translationX = tx - size.width * 0.5f
                    translationY = ty - size.height * 0.5f
                    scaleX = sc
                    scaleY = sc
                    alpha = iconAlpha
                },
        )

        // While collapsing, the whole surface is a single reverse tap target: hitting the source
        // rect re-expands, anything else is ignored.
        if (closing.value) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(Unit) {
                        detectTapGestures { offset ->
                            val rect = latestOrigin()
                            if (rect != null && rect.contains(offset.x.toInt(), offset.y.toInt())) {
                                reopenIfClosing()
                            }
                        }
                    },
            )
        }
    }
}

// ---- Native material top bar -----------------------------------------------------------------

private class PickerTopBarHandle(
    val root: FrameLayout,
    val density: Float,
    initialDarkBg: Boolean,
    initialRawOnly: Boolean,
    nativeBackdrop: Boolean,
) {
    lateinit var closeBtn: MaterialSurfaceContainer
    lateinit var segOuter: MaterialSurfaceContainer
    lateinit var sysBtn: MaterialSurfaceContainer
    lateinit var fileBtn: MaterialSurfaceContainer
    lateinit var slider: View
    lateinit var sliderDrawable: ColorOSMaterial.SmoothRoundRectDrawable
    lateinit var tabAll: View
    lateinit var tabRaw: View
    lateinit var allText: TextView
    lateinit var rawText: TextView

    private val initialFrac = if (initialRawOnly) 1f else 0f
    private var targetFrac = initialFrac
    // Fraction 0 = 全部 (left), 1 = RAW (right). Retargeting preserves position and velocity.
    private val sliderSpring = ColorOSMaterial.DampedSpring(initialFrac, targetFrac, 32f, 0.85f, 0.002f, 0.02f)
    private var sliderTravelPx = 0f
    private var sliderAnimating = false
    private var lastFrameNs = 0L

    // Smooth adaptive light (0f) <-> dark (1f) glass transition for top bar controls.
    private var darkFraction = if (initialDarkBg) 1f else 0f
    private var targetDarkBg = initialDarkBg
    private var lastRawOnly = initialRawOnly
    private var paletteAnimator: ValueAnimator? = null
    private var initializedVisuals = false
    private val lightRecipe = MaterialRecipes.floatingControl(darkBg = false, nativeBackdrop = nativeBackdrop)
    private val darkRecipe = MaterialRecipes.floatingControl(darkBg = true, nativeBackdrop = nativeBackdrop)
    private val paletteInterpolator = PathInterpolator(0.22f, 0.88f, 0.25f, 1f)

    private fun animationsEnabled(): Boolean {
        if (!ValueAnimator.areAnimatorsEnabled()) return false
        if (Build.VERSION.SDK_INT >= 33 && ValueAnimator.getDurationScale() == 0f) return false
        return true
    }

    private val sliderFrameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!sliderAnimating) return
            if (!animationsEnabled()) {
                snapSlider()
                return
            }
            val rawScale = if (Build.VERSION.SDK_INT >= 33) ValueAnimator.getDurationScale() else 1f
            val dt = if (lastFrameNs == 0L) {
                1f / 60f
            } else {
                ((frameTimeNanos - lastFrameNs) * 1e-9f).coerceIn(.001f, .05f)
            }
            lastFrameNs = frameTimeNanos
            val settled = sliderSpring.step(dt / rawScale.coerceAtLeast(.01f))
            applySliderTranslation()
            if (settled) {
                sliderAnimating = false
                lastFrameNs = 0L
            } else {
                Choreographer.getInstance().postFrameCallback(this)
            }
        }
    }

    private fun snapSlider() {
        sliderAnimating = false
        lastFrameNs = 0L
        Choreographer.getInstance().removeFrameCallback(sliderFrameCallback)
        sliderSpring.snapTo(targetFrac)
        applySliderTranslation()
    }

    private fun applySliderTranslation() {
        slider.translationX = sliderSpring.value.coerceIn(0f, 1f) * sliderTravelPx
    }

    fun setSelectedFraction(fraction: Float) {
        val clamped = fraction.coerceIn(0f, 1f)
        if (clamped == targetFrac) {
            if (!sliderAnimating && sliderSpring.value != clamped) {
                sliderSpring.snapTo(clamped)
                applySliderTranslation()
            }
            return
        }
        targetFrac = clamped
        sliderSpring.target = clamped
        if (!animationsEnabled()) {
            // Reduced motion / animator scale 0: land on the selected slot immediately.
            snapSlider()
            return
        }
        if (!sliderAnimating) {
            sliderAnimating = true
            lastFrameNs = 0L
            Choreographer.getInstance().postFrameCallback(sliderFrameCallback)
        }
    }

    fun detach() {
        sliderAnimating = false
        lastFrameNs = 0L
        Choreographer.getInstance().removeFrameCallback(sliderFrameCallback)
        paletteAnimator?.cancel()
        paletteAnimator = null
    }

    fun layoutSlider() {
        val w = segOuter.width
        val h = segOuter.height
        if (w <= 0 || h <= 0) return
        val pad = kotlin.math.round(3f * density).toInt().coerceAtLeast(1)
        val innerW = (w - 2 * pad).coerceAtLeast(1)
        val innerH = (h - 2 * pad).coerceAtLeast(1)
        val sliderW = innerW / 2
        val lp = slider.layoutParams as? FrameLayout.LayoutParams
        if (lp == null || lp.width != sliderW || lp.height != innerH ||
            lp.leftMargin != pad || lp.topMargin != pad) {
            slider.layoutParams = FrameLayout.LayoutParams(sliderW, innerH).apply {
                marginStart = pad
                topMargin = pad
            }
        }
        sliderTravelPx = (innerW - sliderW).toFloat().coerceAtLeast(0f)
        sliderDrawable.setRadiusPx(innerH / 2f)
        slider.invalidate()
        applySliderTranslation()
    }

    private fun renderBlendedPalette(t: Float) {
        val k = t.coerceIn(0f, 1f)
        darkFraction = k
        val overlayCol = blendArgbInt(lightRecipe.overlayColor, darkRecipe.overlayColor, k)
        val strokeCol = blendArgbInt(lightRecipe.strokeColor, darkRecipe.strokeColor, k)
        val iconCol = blendArgbInt(lightRecipe.iconTint, darkRecipe.iconTint, k)
        for (btn in listOf(closeBtn, segOuter, sysBtn, fileBtn)) {
            btn.setMaterialDarkFraction(k)
            btn.setMaterialOverlayColor(overlayCol)
            btn.setMaterialStrokeColor(strokeCol)
        }
        listOf(closeBtn, sysBtn, fileBtn).forEach { btn ->
            btn.iconImageView()?.setColorFilter(iconCol, PorterDuff.Mode.SRC_IN)
        }
        val selectedText = AndroidColor.WHITE
        allText.setTextColor(if (lastRawOnly) iconCol else selectedText)
        rawText.setTextColor(if (lastRawOnly) selectedText else iconCol)
    }

    fun applyState(darkBg: Boolean, rawOnly: Boolean, primaryColor: Int) {
        lastRawOnly = rawOnly
        sliderDrawable.setFillColor(primaryColor)
        sliderDrawable.setStroke(maxOf(1f, density), 0x33FFFFFF)
        tabAll.isSelected = !rawOnly
        tabRaw.isSelected = rawOnly
        setSelectedFraction(if (rawOnly) 1f else 0f)

        val target = if (darkBg) 1f else 0f
        if (!initializedVisuals) {
            initializedVisuals = true
            targetDarkBg = darkBg
            for (btn in listOf(closeBtn, segOuter, sysBtn, fileBtn)) {
                btn.setMaterialPalette(darkBg)
            }
            renderBlendedPalette(target)
            return
        }
        if (targetDarkBg != darkBg) {
            targetDarkBg = darkBg
            paletteAnimator?.cancel()
            if (!animationsEnabled()) {
                renderBlendedPalette(target)
                return
            }
            val start = darkFraction
            paletteAnimator = ValueAnimator.ofFloat(start, target).apply {
                duration = 340L
                interpolator = paletteInterpolator
                addUpdateListener { anim ->
                    renderBlendedPalette(anim.animatedValue as Float)
                }
                start()
            }
        } else {
            // Re-sync text colors immediately on rawOnly toggle while preserving live darkFraction.
            val iconCol = blendArgbInt(lightRecipe.iconTint, darkRecipe.iconTint, darkFraction)
            allText.setTextColor(if (rawOnly) iconCol else AndroidColor.WHITE)
            rawText.setTextColor(if (rawOnly) AndroidColor.WHITE else iconCol)
        }
    }
}

private fun buildPickerTopBar(
    ctx: Context,
    bridge: CouiBridge.Bridge?,
    primaryColor: Int,
    initialDarkBg: Boolean,
    initialRawOnly: Boolean,
    onClose: () -> Unit,
    onRawOnlyChange: (Boolean) -> Unit,
    onSystemPicker: () -> Unit,
    onFileManager: () -> Unit,
): PickerTopBarHandle {
    val density = ctx.resources.displayMetrics.density
    fun dp(v: Float) = kotlin.math.round(v * density).toInt().coerceAtLeast(1)
    var closeBtnRef: MaterialSurfaceContainer? = null
    var segOuterRef: MaterialSurfaceContainer? = null
    var sysBtnRef: MaterialSurfaceContainer? = null
    var fileBtnRef: MaterialSurfaceContainer? = null
    val root = object : FrameLayout(ctx) {
        private val shadowDrawer = SdfDropShadowDrawer()
        private val metaballDrawer = MetaballBridgeDrawer()
        private val pairScratch = Array(2) { FloatArray(11) } // valid, l1,t1,w1,h1, l2,t2,w2,h2, smoothK, darkFrac

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            com.imaging.capability.ui.material.LiquidGlassGyroLight.registerView(this)
        }

        override fun onDetachedFromWindow() {
            com.imaging.capability.ui.material.LiquidGlassGyroLight.unregisterView(this)
            super.onDetachedFromWindow()
        }

        private fun preparePair(
            slot: Int,
            a: MaterialSurfaceContainer?,
            b: MaterialSurfaceContainer?,
            canvas: android.graphics.Canvas,
        ): Boolean {
            val out = pairScratch[slot]
            out[0] = 0f
            if (a == null || b == null ||
                a.visibility != VISIBLE || b.visibility != VISIBLE ||
                a.width <= 0 || b.width <= 0 ||
                a.alpha <= 0.01f || b.alpha <= 0.01f
            ) {
                a?.setMetaballStrokeHidden(false)
                b?.setMetaballStrokeHidden(false)
                return false
            }
            val l1 = a.left + a.translationX + a.pivotX * (1f - a.scaleX)
            val t1 = a.top + a.translationY + a.pivotY * (1f - a.scaleY)
            val w1 = a.width * a.scaleX
            val h1 = a.height * a.scaleY
            val l2 = b.left + b.translationX + b.pivotX * (1f - b.scaleX)
            val t2 = b.top + b.translationY + b.pivotY * (1f - b.scaleY)
            val w2 = b.width * b.scaleX
            val h2 = b.height * b.scaleY

            val restGapPx = (b.left - a.right).toFloat().coerceAtLeast(0f)
            val liveGapPx = l2 - (l1 + w1)
            val liveDy = kotlin.math.abs((t2 + h2 * 0.5f) - (t1 + h1 * 0.5f))
            val vertEnv = 1f - smoothStep(10f * density, 26f * density, liveDy)
            val approachDp = ((restGapPx - liveGapPx) / density).coerceAtLeast(0f) * vertEnv
            val smoothK = if (approachDp > 0.4f) {
                smoothStep(0.4f, 4.8f, approachDp) * 20f * density
            } else 0f

            val merging = smoothK > 0.5f
            a.setMetaballStrokeHidden(merging)
            b.setMetaballStrokeHidden(merging)

            val df = a.darkFraction()
            val alphaMin = minOf(a.alpha, b.alpha)
            val shadowCol = SdfDropShadowDrawer.colorFor(df)
            val baseAlpha = SdfDropShadowDrawer.alphaFor(df)
            val sigmaPx = SdfDropShadowDrawer.sigmaDpFor(df) * density
            val offsetY = SdfDropShadowDrawer.offsetYDpFor(df) * density

            shadowDrawer.drawMetaball(
                canvas = canvas,
                left1 = l1, top1 = t1, right1 = l1 + w1, bottom1 = t1 + h1, cornerRadius1 = minOf(w1, h1) * 0.5f,
                left2 = l2, top2 = t2, right2 = l2 + w2, bottom2 = t2 + h2, cornerRadius2 = minOf(w2, h2) * 0.5f,
                smoothKPx = smoothK,
                sigmaPx = sigmaPx,
                offsetYPx = offsetY,
                alpha = baseAlpha * alphaMin,
                cutoutInterior = true,
                neckOnly = false,
                shadowColor = shadowCol,
            )
            if (merging) {
                val neckFill = ColorOSMaterial.blendArgb(0xCCF4F5F8.toInt(), 0xBF1B1C20.toInt(), df)
                metaballDrawer.drawNeckFill(
                    canvas = canvas,
                    left1 = l1, top1 = t1, right1 = l1 + w1, bottom1 = t1 + h1, cr1 = minOf(w1, h1) * 0.5f,
                    left2 = l2, top2 = t2, right2 = l2 + w2, bottom2 = t2 + h2, cr2 = minOf(w2, h2) * 0.5f,
                    smoothKPx = smoothK,
                    fillArgb = neckFill,
                    alphaScale = alphaMin,
                )
            }
            out[0] = if (merging) alphaMin else 0f
            out[1] = l1; out[2] = t1; out[3] = w1; out[4] = h1
            out[5] = l2; out[6] = t2; out[7] = w2; out[8] = h2
            out[9] = smoothK; out[10] = df
            return true
        }

        private fun finishPairRim(slot: Int, canvas: android.graphics.Canvas) {
            val out = pairScratch[slot]
            val alphaMin = out[0]
            val smoothK = out[9]
            if (alphaMin <= 0.01f || smoothK <= 0.5f) return
            val df = out[10]
            val rimTop = ColorOSMaterial.blendArgb(0xDCFFFFFF.toInt(), 0x3AFFFFFF, df)
            val rimMid = ColorOSMaterial.blendArgb(0x0AFFFFFF, 0x00FFFFFF, df)
            val rimBot = ColorOSMaterial.blendArgb(0xCCFFFFFF.toInt(), 0x30FFFFFF, df)
            metaballDrawer.drawUnifiedRim(
                canvas = canvas,
                left1 = out[1], top1 = out[2], right1 = out[1] + out[3], bottom1 = out[2] + out[4], cr1 = minOf(out[3], out[4]) * 0.5f,
                left2 = out[5], top2 = out[6], right2 = out[5] + out[7], bottom2 = out[6] + out[8], cr2 = minOf(out[7], out[8]) * 0.5f,
                smoothKPx = smoothK,
                widthPx = 2.2f * density,
                topArgb = rimTop,
                midArgb = rimMid,
                botArgb = rimBot,
                alphaScale = alphaMin,
                neckOnly = false,
            )
        }

        override fun dispatchDraw(canvas: android.graphics.Canvas) {
            val leftHandled = preparePair(0, closeBtnRef, segOuterRef, canvas)
            val rightHandled = preparePair(1, sysBtnRef, fileBtnRef, canvas)
            for (cIdx in 0 until childCount) {
                val child = getChildAt(cIdx)
                if (leftHandled && (child === closeBtnRef || child === segOuterRef)) continue
                if (rightHandled && (child === sysBtnRef || child === fileBtnRef)) continue
                if (child.visibility != VISIBLE || child.width <= 0 || child.height <= 0 || child.alpha <= 0.01f) continue
                val df = (child as? MaterialSurfaceContainer)?.darkFraction() ?: if (initialDarkBg) 1f else 0f
                val shadowCol = SdfDropShadowDrawer.colorFor(df)
                val baseAlpha = SdfDropShadowDrawer.alphaFor(df)
                val childSigmaPx = SdfDropShadowDrawer.sigmaDpFor(df) * density
                val offsetY = SdfDropShadowDrawer.offsetYDpFor(df) * density
                val l = child.left + child.translationX + child.pivotX * (1f - child.scaleX)
                val t = child.top + child.translationY + child.pivotY * (1f - child.scaleY)
                val w = child.width * child.scaleX
                val h = child.height * child.scaleY
                val cr = minOf(w, h) * 0.5f
                shadowDrawer.draw(
                    canvas = canvas,
                    left = l,
                    top = t,
                    right = l + w,
                    bottom = t + h,
                    cornerRadius = cr,
                    sigmaPx = childSigmaPx,
                    offsetYPx = offsetY,
                    alpha = baseAlpha * child.alpha,
                    cutoutInterior = true,
                    shadowColor = shadowCol,
                )
            }
            super.dispatchDraw(canvas)
            finishPairRim(0, canvas)
            finishPairRim(1, canvas)
        }
    }.apply {
        // A second pointer must cancel rather than become a click on a neighbouring control.
        isMotionEventSplittingEnabled = false
        clipChildren = false
        clipToPadding = false
        setBackgroundColor(AndroidColor.TRANSPARENT)
    }
    val nativeBackdrop = bridge != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    val h = PickerTopBarHandle(root, density, initialDarkBg, initialRawOnly, nativeBackdrop)

    fun circleBtn(iconRes: Int, desc: String, onTap: () -> Unit, metaball: Boolean): MaterialSurfaceContainer {
        return MaterialSurfaceContainer(
            context = ctx,
            bridge = bridge,
            paletteDark = initialDarkBg,
            // Single-install neutral native backdrop blur + 144 Hz GPU frosted tint + AGSL bevel
            // rim: zero Vulkan RenderEffect swaps during light <-> dark transitions!
            blurType = ColorOSMaterial.BLUR_BOTTOM_BAR,
            strokeType = null,
            capsule = false,
            metaballParticipant = metaball,
            useDualPoleOpticalRim = true,
            drawAmbientShadow = true,
            adaptiveNeutralBackdrop = true,
        ).apply {
            contentDescription = desc
            isClickable = true
            foreground = null
            val iv = addCenteredIcon(iconRes, dp(22f), null)
            iv.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            iv.isClickable = false
            setOnClickListener { onTap() }
        }
    }

    val side = if (ctx.resources.configuration.screenWidthDp < 360) 8f else 14f
    val segment = (ctx.resources.configuration.screenWidthDp - 3 * side - 164f).coerceIn(106f, 156f)
    h.closeBtn = circleBtn(R.drawable.ic_nav_close, "关闭", onClose, metaball = true)
    closeBtnRef = h.closeBtn
    root.addView(
        h.closeBtn,
        FrameLayout.LayoutParams(dp(48f), dp(48f), Gravity.TOP or Gravity.START).apply {
            marginStart = dp(side)
            topMargin = dp(10f)
        },
    )

    h.segOuter = MaterialSurfaceContainer(
        context = ctx,
        bridge = bridge,
        paletteDark = initialDarkBg,
        blurType = ColorOSMaterial.BLUR_BOTTOM_BAR,
        strokeType = null,
        capsule = true,
        metaballParticipant = true,
        useDualPoleOpticalRim = true,
        drawAmbientShadow = true,
        adaptiveNeutralBackdrop = true,
    ).apply {
        contentDescription = "筛选方式"
        isClickable = false
        foreground = null
        stateListAnimator = null
        deformationEnabled = true
    }
    segOuterRef = h.segOuter
    root.addView(
        h.segOuter,
        FrameLayout.LayoutParams(dp(segment), dp(48f), Gravity.TOP or Gravity.START).apply {
            marginStart = dp(side + 56f)
            topMargin = dp(10f)
        },
    )

    val drawable = ColorOSMaterial.SmoothRoundRectDrawable(
        fillColor = primaryColor,
        strokeColor = 0x33FFFFFF,
        radiusPx = dp(21f).toFloat(),
        strokeWidthPx = maxOf(1f, density),
    )
    val slider = View(ctx).apply {
        background = drawable
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        isClickable = false
    }
    h.sliderDrawable = drawable
    h.slider = slider
    h.segOuter.addView(
        slider,
        FrameLayout.LayoutParams(1, 1).apply {
            marginStart = dp(3f)
            topMargin = dp(3f)
        },
    )

    val segRow = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(AndroidColor.TRANSPARENT)
        isMotionEventSplittingEnabled = false
    }
    h.segOuter.addView(
        segRow,
        FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT),
    )

    fun makeTab(label: String, onClick: () -> Unit): Pair<FrameLayout, TextView> {
        val labelColor = MaterialRecipes.floatingControl(initialDarkBg).iconTint
        val zone = FrameLayout(ctx).apply {
            setBackgroundColor(AndroidColor.TRANSPARENT)
            isClickable = true
            isFocusable = true
            foreground = null
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            contentDescription = label
            accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    AccessibilityNodeInfoCompat.wrap(info).setRoleDescription("Tab")
                    info.isSelected = host.isSelected
                    info.stateDescription = if (host.isSelected) "已选中" else "未选中"
                }
            }
            setOnClickListener { onClick() }
        }
        val tv = TextView(ctx).apply {
            text = label
            textSize = 14f
            maxLines = 1
            setAutoSizeTextTypeUniformWithConfiguration(10, 15, 1, TypedValue.COMPLEX_UNIT_SP)
            includeFontPadding = false
            gravity = Gravity.CENTER
            CouiFonts.styleNativeTypeface(this, 500)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            setTextColor(labelColor)
        }
        zone.addView(
            tv,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER),
        )
        return zone to tv
    }

    val (ta, taTv) = makeTab("全部") { onRawOnlyChange(false) }
    val (tr, trTv) = makeTab("RAW") { onRawOnlyChange(true) }
    h.tabAll = ta
    h.tabRaw = tr
    h.allText = taTv
    h.rawText = trTv
    segRow.addView(ta, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
    segRow.addView(tr, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
    h.segOuter.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> h.layoutSlider() }
    h.segOuter.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) {}
        override fun onViewDetachedFromWindow(v: View) { h.detach() }
    })

    h.sysBtn = circleBtn(R.drawable.ic_nav_photo, "系统相册", onSystemPicker, metaball = true)
    sysBtnRef = h.sysBtn
    root.addView(
        h.sysBtn,
        FrameLayout.LayoutParams(dp(48f), dp(48f), Gravity.TOP or Gravity.END).apply {
            marginEnd = dp(side + 54f)
            topMargin = dp(10f)
        },
    )
    h.fileBtn = circleBtn(R.drawable.ic_nav_file, "文件管理", onFileManager, metaball = true)
    fileBtnRef = h.fileBtn
    root.addView(
        h.fileBtn,
        FrameLayout.LayoutParams(dp(48f), dp(48f), Gravity.TOP or Gravity.END).apply {
            marginEnd = dp(side)
            topMargin = dp(10f)
        },
    )

    h.applyState(initialDarkBg, initialRawOnly, primaryColor)
    ColorOSMaterial.bindDragMetaballs(h.closeBtn, h.segOuter, bridge)
    ColorOSMaterial.bindDragMetaballs(h.sysBtn, h.fileBtn, bridge)
    return h
}

// ---- Bottom / empty-state controls -----------------------------------------------------------

@Composable
private fun GalleryAdaptiveBottomBar(
    cnt: Int,
    addEnabled: Boolean,
    darkFractionProvider: () -> Float,
    primaryColor: Color,
    primaryDisabledColor: Color,
    onDeliver: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val density = LocalDensity.current.density
    val scope = rememberCoroutineScope()
    val touchSlopPx = remember(context) { android.view.ViewConfiguration.get(context).scaledTouchSlop.toFloat() }
    val dragTx = remember { Animatable(0f) }
    val dragTy = remember { Animatable(0f) }
    val dragSx = remember { Animatable(1f) }
    val dragSy = remember { Animatable(1f) }
    val deformScratch = remember { FloatArray(2) }
    // Concentric floating capsule geometry:
    // Outer capsule = 60 dp height (radius 30 dp).
    // Uniform top / bottom / end inset = 6 dp -> inner "添加" pill = 48 dp height (radius 24 dp).
    // 24 dp + 6 dp = 30 dp -> right semicircle shares the exact center & equidistant 6 dp margin
    // on ALL THREE edges (top, bottom, right).
    // Entire bar supports smooth 2D rubber-band drag + elastic stretch/squeeze + jelly rebound
    // aligned with Home's floating bottom bar (taps on "添加" remain instant; drags past touchSlop
    // smoothly deform the bar + shadow + glass + button together at 144 FPS with 0 recompositions).
    val bottomShadowDrawer = remember { SdfDropShadowDrawer() }
    Box(
        modifier = modifier
            .graphicsLayer {
                translationX = dragTx.value
                translationY = dragTy.value
                scaleX = dragSx.value
                scaleY = dragSy.value
            }
            .pointerInput(density, touchSlopPx) {
                val maxStretch = ColorOSMaterial.CouiTouchMotionPhysics.RUBBER_MAX_DP * density
                val maxDeform = ColorOSMaterial.CouiTouchMotionPhysics.DEFORM_MAX_DP * density
                awaitEachGesture {
                    val down = awaitFirstDown(pass = PointerEventPass.Initial, requireUnconsumed = false)
                    var dragged = false
                    var cumDx = 0f
                    var cumDy = 0f
                    try {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) break
                            val step = change.position - change.previousPosition
                            cumDx += step.x
                            cumDy += step.y
                            if (!dragged && kotlin.math.hypot(cumDx.toDouble(), cumDy.toDouble()) > touchSlopPx) {
                                dragged = true
                            }
                            if (dragged) {
                                change.consume()
                                val tx = ColorOSMaterial.CouiTouchMotionPhysics.rubberBand(
                                    cumDx, ColorOSMaterial.CouiTouchMotionPhysics.RUBBER_CURVE_RATIO, maxStretch,
                                )
                                val ty = ColorOSMaterial.CouiTouchMotionPhysics.rubberBand(
                                    cumDy, ColorOSMaterial.CouiTouchMotionPhysics.RUBBER_CURVE_RATIO, maxStretch,
                                )
                                ColorOSMaterial.CouiTouchMotionPhysics.deformScale(
                                    cumDx, cumDy, maxDeform, ColorOSMaterial.CouiTouchMotionPhysics.DEFORM_MAX_SCALE, deformScratch,
                                )
                                scope.launch { dragTx.snapTo(tx) }
                                scope.launch { dragTy.snapTo(ty) }
                                scope.launch { dragSx.snapTo(deformScratch[0]) }
                                scope.launch { dragSy.snapTo(deformScratch[1]) }
                            }
                        }
                    } finally {
                        if (dragged) {
                            val jellySpec = spring<Float>(dampingRatio = 0.54f, stiffness = 420f)
                            scope.launch { dragTx.animateTo(0f, jellySpec) }
                            scope.launch { dragTy.animateTo(0f, jellySpec) }
                            scope.launch { dragSx.animateTo(1f, jellySpec) }
                            scope.launch { dragSy.animateTo(1f, jellySpec) }
                        }
                    }
                }
            }
            .drawBehind {
                val df = darkFractionProvider()
                drawCouiGroundedBottomShadow(
                    shadowDrawer = bottomShadowDrawer,
                    left = 0f,
                    top = 0f,
                    right = size.width,
                    bottom = size.height,
                    cornerRadius = size.height * 0.5f,
                    dark = df >= 0.5f,
                    strength = 1.0f,
                    cutoutInterior = true,
                    darkFraction = df,
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        FrostedMaterialSurface(
            blurType = ColorOSMaterial.BLUR_BOTTOM_BAR,
            radiusPx = 30.dp.value * context.resources.displayMetrics.density,
            darkFractionProvider = darkFractionProvider,
            modifier = Modifier.matchParentSize(),
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(60.dp)
                .padding(start = 22.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            HdrSelectionStatusText(
                selectedCount = cnt,
                countText = if (cnt > 0) context.getString(R.string.selection_count, cnt) else "",
                hintText = context.getString(R.string.selection_hint),
                darkFractionProvider = darkFractionProvider,
                modifier = Modifier.weight(1f),
            )
            Box(
                modifier = Modifier
                    .padding(start = 8.dp)
                    .height(48.dp)
                    .widthIn(min = 84.dp)
                    .clip(com.imaging.capability.ui.material.SmoothRoundedCornerShape(24.dp))
                    .background(if (addEnabled) primaryColor else primaryDisabledColor)
                    .clickable(
                        enabled = addEnabled,
                        role = Role.Button,
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onDeliver,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "添加",
                    style = CouiType.buttonLarge,
                    color = Color.White,
                    maxLines = 1,
                    modifier = Modifier.padding(horizontal = 22.dp),
                )
            }
        }
    }
}

@Composable
private fun FrostedMaterialSurface(
    blurType: String,
    radiusPx: Float,
    modifier: Modifier = Modifier,
    alphaScale: Float = 1f,
    darkFraction: Float? = null,
    darkFractionProvider: (() -> Float)? = null,
) {
    val bridge = LocalCouiBridge.current
    val colors = LocalCouiColors.current
    val initialDarkFrac = darkFractionProvider?.invoke() ?: darkFraction ?: if (colors.isDark) 1f else 0f
    val nativeBackdrop = bridge != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    val lightRecipe = remember(nativeBackdrop) { MaterialRecipes.floatingControl(darkBg = false, nativeBackdrop = nativeBackdrop) }
    val darkRecipe = remember(nativeBackdrop) { MaterialRecipes.floatingControl(darkBg = true, nativeBackdrop = nativeBackdrop) }
    val viewHolder = remember { arrayOfNulls<MaterialSurfaceContainer>(1) }
    val latestProvider by rememberUpdatedState(darkFractionProvider)
    val latestStaticDark by rememberUpdatedState(darkFraction ?: if (colors.isDark) 1f else 0f)

    // Drives 144 Hz adaptive light <-> dark GPU overlay tint + AGSL rim directly on the native
    // View with ZERO Compose recompositions and ZERO Vulkan RenderEffect pipeline swaps!
    LaunchedEffect(lightRecipe, darkRecipe) {
        snapshotFlow { latestProvider?.invoke() ?: latestStaticDark }.collect { frac ->
            val v = viewHolder[0] ?: return@collect
            val f = frac.coerceIn(0f, 1f)
            v.setMaterialDarkFraction(f)
            v.setMaterialOverlayColor(blendArgbInt(lightRecipe.overlayColor, darkRecipe.overlayColor, f))
            v.setMaterialStrokeColor(blendArgbInt(lightRecipe.strokeColor, darkRecipe.strokeColor, f))
        }
    }

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            MaterialSurfaceContainer(
                context = ctx,
                bridge = bridge,
                paletteDark = initialDarkFrac >= 0.5f,
                blurType = blurType,
                strokeType = null,
                capsule = true,
                metaballParticipant = false,
                useDualPoleOpticalRim = true,
                drawAmbientShadow = true,
                adaptiveNeutralBackdrop = true,
            ).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                isClickable = false
                isFocusable = false
                deformationEnabled = false
                setCorner(radiusPx)
                setMaterialDarkFraction(initialDarkFrac)
                setMaterialOverlayColor(blendArgbInt(lightRecipe.overlayColor, darkRecipe.overlayColor, initialDarkFrac))
                setMaterialStrokeColor(blendArgbInt(lightRecipe.strokeColor, darkRecipe.strokeColor, initialDarkFrac))
                viewHolder[0] = this
            }
        },
        update = { v ->
            viewHolder[0] = v
            v.setCorner(radiusPx)
        },
    )
}

@Composable
private fun ActionPill(text: String, primary: Boolean, onClick: () -> Unit) {
    val colors = LocalCouiColors.current
    Box(
        modifier = Modifier
            .heightIn(min = 48.dp)
            .semantics { role = Role.Button }
            .clip(com.imaging.capability.ui.material.SmoothRoundedCornerShape(24.dp))
            .background(if (primary) colors.primary else colors.buttonSubBg)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = CouiType.buttonMedium,
            color = if (primary) Color.White else colors.labelPrimary,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp),
        )
    }
}

private val MediaCellCardShape = com.imaging.capability.ui.material.SmoothRoundedCornerShape(10.dp)

@Composable
private fun MediaGridCell(
    item: MediaItem,
    isSelectedProvider: () -> Boolean,
    poseProvider: () -> CellMotionPose = { CellMotionPose.Rest },
    context: Context,
    cardBg: Color,
    primaryColor: Color,
    density: Float,
    cache: LruCache<Long, Bitmap>,
    luma: LruCache<Long, Float>,
    onLoaded: () -> Unit,
    onToggle: () -> Unit,
) {
    val selected = isSelectedProvider()
    val cardShape = MediaCellCardShape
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
                            sum += .2126f * AndroidColor.red(c) +
                                .7152f * AndroidColor.green(c) + .0722f * AndroidColor.blue(c)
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
    val pressedScaleState = animateFloatAsState(
        targetValue = when {
            pressed -> .92f
            selected -> .955f
            else -> 1f
        },
        animationSpec = spring(.79f, 620f),
        label = "thumbnail press",
    )

    // Defer pose and press-scale reads to Layout (zIndex) and Draw (graphicsLayer) phases so
    // 120 Hz multi-select drag & rubber-band rebound incur ZERO Compose recompositions per frame.
    Box(
        modifier = Modifier
            .layout { measurable, constraints ->
                val placeable = measurable.measure(constraints)
                layout(placeable.width, placeable.height) {
                    placeable.place(0, 0, zIndex = poseProvider().zIndex)
                }
            }
            .aspectRatio(1f)
            .graphicsLayer {
                val pose = poseProvider()
                val pressedScale = pressedScaleState.value
                val liftBlend = pose.lift.coerceIn(0f, 1f)
                val baseScale = pressedScale + (1f - pressedScale) * liftBlend
                clip = false
                translationX = pose.offsetXDp * density
                translationY = pose.offsetYDp * density
                scaleX = baseScale * pose.scale
                scaleY = baseScale * pose.scale
                rotationZ = pose.tiltDegrees
            },
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    shadowElevation = poseProvider().elevationDp * density
                    shape = cardShape
                    clip = true
                }
                .clearAndSetSemantics {
                    contentDescription = (if (item.isRaw) "RAW 图片 " else "图片 ") + item.name
                    stateDescription = if (selected) "已选中" else "未选中"
                    role = Role.Checkbox
                    toggleableState = ToggleableState(selected)
                    onClick {
                        onToggle()
                        true
                    }
                }
                .clickable(
                    interactionSource = interaction,
                    indication = null,
                    onClick = onToggle,
                )
                .background(cardBg),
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
                        .padding(5.dp)
                        .clip(com.imaging.capability.ui.material.SmoothRoundedCornerShape(5.dp))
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
                        .background(primaryColor.copy(alpha = 0.22f)),
                )
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(6.dp)
                        .size(24.dp)
                        .clip(CircleShape)
                        .background(primaryColor),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .size(14.dp)
                            .drawWithCache {
                                val checkPath = Path().apply {
                                    moveTo(size.width * 0.18f, size.height * 0.52f)
                                    lineTo(size.width * 0.42f, size.height * 0.76f)
                                    lineTo(size.width * 0.84f, size.height * 0.26f)
                                }
                                val stroke = androidx.compose.ui.graphics.drawscope.Stroke(
                                    width = 2.2.dp.toPx(),
                                    cap = StrokeCap.Round,
                                    join = StrokeJoin.Round,
                                )
                                onDrawBehind {
                                    drawPath(path = checkPath, color = Color.White, style = stroke)
                                }
                            },
                    )
                }
            }
        }
    }
}

// ---- MediaStore query, shared thumbnail cache and luma sampling ------------------------------

private val thumbnailIO = Dispatchers.IO.limitedParallelism(3)
private val luma = LruCache<Long, Float>(256)

@Volatile
private var thumbCache: LruCache<Long, Bitmap>? = null

private fun cache(): LruCache<Long, Bitmap> {
    val existing = thumbCache
    if (existing != null) return existing
    val mb = Runtime.getRuntime().maxMemory() / (1024 * 1024)
    val maxKb = ((mb.coerceIn(64, 256) * 1024L) / 8L).toInt()
    return object : LruCache<Long, Bitmap>(maxKb) {
        override fun sizeOf(key: Long, value: Bitmap): Int = value.byteCount / 1024
    }.also { thumbCache = it }
}

private fun queryMedia(cr: ContentResolver, rawOnly: Boolean): List<MediaItem> {
    val list = ArrayList<MediaItem>(512)
    val projection = arrayOf(
        MediaStore.Images.Media._ID,
        MediaStore.Images.Media.DISPLAY_NAME,
        MediaStore.Images.Media.MIME_TYPE,
    )
    val sel = if (rawOnly) {
        "(${MediaStore.Images.Media.MIME_TYPE} LIKE '%dng%' OR ${MediaStore.Images.Media.DISPLAY_NAME} LIKE '%.dng')"
    } else null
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

private fun requiredPhotoPermission(): String =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        Manifest.permission.READ_MEDIA_IMAGES
    } else {
        Manifest.permission.READ_EXTERNAL_STORAGE
    }

private fun hasPhotoPermission(context: Context): Boolean =
    ContextCompat.checkSelfPermission(context, requiredPhotoPermission()) == PackageManager.PERMISSION_GRANTED
