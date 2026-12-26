package com.imaging.capability.ui

import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import com.imaging.capability.ui.material.CouiBlurredBottomBarGlassBacking
import com.imaging.capability.ui.material.CouiGlassPreset
import com.imaging.capability.ui.material.CouiGlassSpecs
import com.imaging.capability.ui.material.CouiLocalGlassLayer
import com.imaging.capability.ui.material.CouiLocalGlassRimLayer
import com.imaging.capability.ui.material.SmoothPageClip
import com.imaging.capability.ui.material.SmoothRoundedCornerShape
import com.imaging.capability.ui.material.buildSmoothRoundRectPath
import com.imaging.capability.ui.components.DialogPlacement
import com.imaging.capability.ui.components.FrostedConfirmDialogBody
import com.imaging.capability.ui.components.FrostedDialogBackBridge
import com.imaging.capability.ui.components.FrostedDialogSpec
import com.imaging.capability.ui.components.FrostedMorphDialogOverlay
import com.imaging.capability.ui.components.LiquidBridgeSolve
import com.imaging.capability.ui.components.LiquidMetaballGeometry
import com.imaging.capability.ui.components.LiveOpticalBlurCache
import com.imaging.capability.ui.components.SurfaceFrame
import com.imaging.capability.ui.components.SourceMotion
import com.imaging.capability.ui.components.SourceHandoff
import com.imaging.capability.ui.components.defaultOpticalBlurMaxPx
import com.imaging.capability.ui.components.drawLiquidMetaballBridge
import com.imaging.capability.ui.components.opticalDepthScale
import com.imaging.capability.ui.components.smoothStep
import com.imaging.capability.ui.components.visualBaselineSlot
import com.imaging.capability.ui.components.SurfaceBackCallback
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.graphics.Rect
import android.net.Uri
import android.view.View
import android.widget.Toast
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.imaging.capability.R
import com.imaging.capability.data.InputItem
import com.imaging.capability.data.JobRepository
import com.imaging.capability.data.PreviewMode
import com.imaging.capability.data.sanitizeUserError
import com.imaging.capability.data.TaskItem
import com.imaging.capability.engine.DngPipeline
import com.imaging.capability.service.LiveActivityHelper
import com.imaging.capability.ui.components.BackdropBlurSnapshot
import com.imaging.capability.ui.components.BackdropBlurView
import com.imaging.capability.service.RawJxlProcessService
import com.imaging.capability.ui.components.CouiChipTabs
import com.imaging.capability.ui.components.CouiLinearProgress
import com.imaging.capability.ui.components.CouiPrimaryButton
import com.imaging.capability.ui.components.CouiSecondaryButton
import com.imaging.capability.ui.components.CouiBottomFloatingNav
import com.imaging.capability.ui.components.EmptyStateIllustration
import com.imaging.capability.ui.components.EmptyStateKind
import com.imaging.capability.ui.components.GalleryDivider
import com.imaging.capability.ui.components.GalleryGroupCard
import com.imaging.capability.ui.components.GalleryGroupHeader
import com.imaging.capability.ui.components.GalleryLargeHeader
import com.imaging.capability.ui.components.GalleryRow
import com.imaging.capability.ui.components.ProgressiveEdgeBlurBand
import com.imaging.capability.ui.components.couiPress
import com.imaging.capability.ui.components.performLandingHaptic
import com.imaging.capability.ui.coui.CouiBridge
import com.imaging.capability.ui.material.MaterialRecipes
import com.imaging.capability.ui.material.ModalSurface
import com.imaging.capability.ui.material.applyModalRecipe
import com.imaging.capability.ui.panel.GalleryBackBridge
import com.imaging.capability.ui.panel.GalleryPickerOverlay
import com.imaging.capability.ui.panel.SeamlessMotionPrefs
import com.imaging.capability.ui.panel.StudioSpaceOverlay
import com.imaging.capability.ui.theme.CouiFonts
import com.imaging.capability.ui.theme.CouiType
import com.imaging.capability.ui.theme.TypeScale
import com.imaging.capability.ui.theme.LocalCouiBridge
import com.imaging.capability.ui.theme.LocalCouiColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

const val ADOBE_LICENSE_SENTENCE = "This product includes DNG technology under license by Adobe."

data class ScreenActions(
    val onPhotoPickerImages: () -> Unit,
    val onPhotoPickerDng: () -> Unit,
    val onSafOpen: () -> Unit,
    val onExportDocument: (TaskItem) -> Unit,
    val onRequestNotifPermission: () -> Unit,
    val onStartDemoLiveActivity: () -> Unit,
    val onStopDemoLiveActivity: () -> Unit,
    val onPhotoPickerSeamless: (View?) -> Unit = { onPhotoPickerImages() },
    val onPhotoPickerDngSeamless: (View?) -> Unit = { onPhotoPickerDng() },
    val onSafSeamless: (View?) -> Unit = { onSafOpen() },
    val onDeliverPickerUris: (List<Uri>) -> Unit = {},
)

private val ListBottomPadding = 164.dp

@Composable
fun StudioRoot(
    repo: JobRepository,
    actions: ScreenActions,
    demoLiveRunning: Boolean,
    importSuccessTick: Int = 0,
    onNewUrisShared: ((List<Uri>) -> Unit)? = null,
    onBottomBarHostChanged: ((com.imaging.capability.ui.coui.CouiBridge.GalleryBottomBarHost?) -> Unit)? = null,
    pickerMenuRequestTick: Int = 0,
    overlayCloseTick: Int = 0,
    galleryOpenRequestTick: Int = 0,
) {
    val context = LocalContext.current
    val colors = LocalCouiColors.current
    val bridge = LocalCouiBridge.current
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    val convertList = rememberLazyListState()
    val resultList = rememberLazyListState()
    var resultDetailId by rememberSaveable { mutableStateOf<String?>(null) }
    var showAbout by rememberSaveable { mutableStateOf(false) }
    var showGallery by rememberSaveable { mutableStateOf(false) }
    val galleryBackBridge = remember { GalleryBackBridge() }
    var openSpace by rememberSaveable { mutableIntStateOf(StudioSpaceOverlay.MODE_NONE) }
    // True while the settings/picker-menu panel is shrinking back to its trigger button. Keeping
    // this in Compose state lets the back callback stay registered until the close animation ends,
    // so a second quick Back is swallowed by the morph instead of finishing MainActivity.
    var overlayClosing by remember { mutableStateOf(false) }
    // About trigger circle is hidden while About is fully open and reappears only when the close
    // morph has landed back on its rect (no double-icon / size jump at the end of the morph).
    val aboutSourceAlpha = remember { mutableFloatStateOf(1f) }
    val aboutSourceScale = remember { mutableFloatStateOf(1f) }
    val aboutOrigin = remember { Rect() }
    // Blurred snapshot of the page beneath About, captured as About opens (no overlay on screen yet).
    var aboutBackdrop by remember { mutableStateOf<android.graphics.Bitmap?>(null) }


    val tasks by repo.tasks.collectAsStateWithLifecycle()
    val inputs by repo.inputs.collectAsStateWithLifecycle()
    val config by repo.config.collectAsStateWithLifecycle()

    var bottomBarHost by remember { mutableStateOf<com.imaging.capability.ui.coui.CouiBridge.GalleryBottomBarHost?>(null) }
    SideEffect { onBottomBarHostChanged?.invoke(bottomBarHost) }
    DisposableEffect(Unit) {
        onDispose { onBottomBarHostChanged?.invoke(null) }
    }
    var barHeightPx by remember { mutableIntStateOf(0) }
    var statusBarPx by remember { mutableIntStateOf(0) }
    val overlayRef = remember { arrayOfNulls<StudioSpaceOverlay>(1) }
    val fallbackSources = remember { arrayOfNulls<View>(2) }
    val fallbackCenterBounds = remember { Rect() }
    val density = androidx.compose.ui.platform.LocalDensity.current.density
    val opticalBlurCache = remember(density) {
        LiveOpticalBlurCache(defaultOpticalBlurMaxPx(density))
    }
    val settingsOpenProgress = remember { mutableFloatStateOf(0f) }
    val settingsBlurProgress = remember { mutableFloatStateOf(0f) }
    val settingsFrameState = remember { mutableStateOf<SurfaceFrame?>(null) }
    val aboutOpenProgress = remember { mutableFloatStateOf(0f) }
    val aboutBlurProgress = remember { mutableFloatStateOf(0f) }
    val galleryOpenProgress = remember { mutableFloatStateOf(0f) }
    val galleryBlurProgress = remember { mutableFloatStateOf(0f) }
    val dialogOpenProgress = remember { mutableFloatStateOf(0f) }
    val dialogBlurProgress = remember { mutableFloatStateOf(0f) }
    val aboutNativeViewRef = remember { arrayOfNulls<View>(1) }
    val lastAboutBlurEff = remember { arrayOfNulls<android.graphics.RenderEffect>(1) }
    val lastBarBlurEff = remember { arrayOfNulls<android.graphics.RenderEffect>(1) }
    val lastMainBackdropSig = remember { arrayOfNulls<Any>(1) }
    val hiddenResultCardId = remember { mutableStateOf<String?>(null) }
    val mainPageBackdropLayer = rememberGraphicsLayer()
    val aboutPageBackdropLayer = rememberGraphicsLayer()
    val dialogBackBridge = remember { FrostedDialogBackBridge() }
    var activeDialog by remember { mutableStateOf<FrostedDialogSpec?>(null) }
    val dialogSeq = remember { mutableIntStateOf(0) }
    fun showFrostedDialog(
        originRect: Rect?,
        originRectProvider: (() -> Rect?)? = null,
        originCornerDp: Float? = null,
        originTopFlat: Boolean = false,
        originBottomFlat: Boolean = false,
        originCardColor: Color? = null,
        placement: DialogPlacement = DialogPlacement.CENTER,
        cornerRadiusDp: Float = 38f,
        maxWidthDp: Float = 360f,
        maxHeightFraction: Float = 0.78f,
        onSourceHiddenChanged: ((Boolean) -> Unit)? = null,
        onDismissed: (() -> Unit)? = null,
        sourcePreviewContent: (@Composable () -> Unit)? = null,
        content: @Composable (dismiss: () -> Unit) -> Unit,
    ) {
        val nextId = (++dialogSeq.intValue).toLong()
        activeDialog = FrostedDialogSpec(
            id = nextId,
            originRect = originRect?.let { Rect(it) },
            originRectProvider = originRectProvider,
            originCornerDp = originCornerDp,
            originTopFlat = originTopFlat,
            originBottomFlat = originBottomFlat,
            originCardColor = originCardColor,
            placement = placement,
            cornerRadiusDp = cornerRadiusDp,
            maxWidthDp = maxWidthDp,
            maxHeightFraction = maxHeightFraction,
            onSourceHiddenChanged = onSourceHiddenChanged,
            onClosedCallback = onDismissed,
            sourcePreviewContent = sourcePreviewContent,
            content = content,
        )
    }
    val settingsScrimColor = remember(colors.isDark) {
        Color(CouiGlassSpecs.forPreset(CouiGlassPreset.FLOATING_PANEL, colors.isDark).dimArgb)
    }
    fun sourceButton(start: Boolean): View? = if (start)
        bottomBarHost?.getStartAccessoryView() ?: fallbackSources[0]
        else bottomBarHost?.getEndAccessoryView() ?: fallbackSources[1]
    fun centerCapsuleScreenRect(): Rect? {
        val nativeCapsule = bottomBarHost?.getCenterCapsuleView()
        if (nativeCapsule != null && nativeCapsule.isAttachedToWindow && nativeCapsule.width > 0 && nativeCapsule.height > 0) {
            return com.imaging.capability.ui.panel.SharedViewKitBridge.stableScreenBounds(nativeCapsule)
        }
        return fallbackCenterBounds.takeIf { !it.isEmpty }
    }
    val restingPlusOrigin = remember { Rect() }
    val restingCapsuleOrigin = remember { Rect() }
    fun refreshRestingBottomBarRectsIfIdle() {
        val anyOpen = aboutOpenProgress.floatValue > 0.001f ||
            galleryOpenProgress.floatValue > 0.001f ||
            settingsOpenProgress.floatValue > 0.001f ||
            dialogOpenProgress.floatValue > 0.001f
        if (anyOpen) return
        gallerySourceWindowRect(sourceButton(false))?.let { restingPlusOrigin.set(it) }
        val nativeCapsule = bottomBarHost?.getCenterCapsuleView()
        if (nativeCapsule != null && nativeCapsule.isAttachedToWindow && nativeCapsule.width > 0 && nativeCapsule.height > 0) {
            val loc = IntArray(2)
            nativeCapsule.getLocationInWindow(loc)
            restingCapsuleOrigin.set(loc[0], loc[1], loc[0] + nativeCapsule.width, loc[1] + nativeCapsule.height)
        } else if (!fallbackCenterBounds.isEmpty) {
            restingCapsuleOrigin.set(fallbackCenterBounds)
        }
    }
    fun centerCapsuleWindowRect(): Rect? {
        refreshRestingBottomBarRectsIfIdle()
        if (!restingCapsuleOrigin.isEmpty) return Rect(restingCapsuleOrigin)
        val nativeCapsule = bottomBarHost?.getCenterCapsuleView()
        if (nativeCapsule != null && nativeCapsule.isAttachedToWindow && nativeCapsule.width > 0 && nativeCapsule.height > 0) {
            val loc = IntArray(2)
            nativeCapsule.getLocationInWindow(loc)
            return Rect(loc[0], loc[1], loc[0] + nativeCapsule.width, loc[1] + nativeCapsule.height)
                .takeIf { !it.isEmpty }
        }
        return fallbackCenterBounds.takeIf { !it.isEmpty }
    }
    fun plusSourceWindowRect(): Rect? {
        refreshRestingBottomBarRectsIfIdle()
        return restingPlusOrigin.takeIf { !it.isEmpty }?.let { Rect(it) }
            ?: gallerySourceWindowRect(sourceButton(false))
    }

    var livePromoted by remember { mutableStateOf(false) }
    var liveNotif by remember { mutableStateOf(false) }
    val rootScope = rememberCoroutineScope()
    LaunchedEffect(openSpace, showAbout) {
        val st = withContext(Dispatchers.IO) { LiveActivityHelper.queryPermissionState(context) }
        livePromoted = st.promotedPermissionGranted
        liveNotif = st.postNotificationsGranted
    }
    androidx.lifecycle.compose.LifecycleResumeEffect(openSpace, showAbout) {
        if (openSpace == StudioSpaceOverlay.MODE_SETTINGS) {
            overlayRef[0]?.refreshPermissions()
        }
        val refreshJob = if (openSpace == StudioSpaceOverlay.MODE_SETTINGS || showAbout) {
            rootScope.launch(Dispatchers.IO) {
                val status = LiveActivityHelper.queryPermissionState(context)
                withContext(Dispatchers.Main) {
                    livePromoted = status.promotedPermissionGranted
                    liveNotif = status.postNotificationsGranted
                }
            }
        } else null
        onPauseOrDispose { refreshJob?.cancel() }
    }

    LaunchedEffect(importSuccessTick) {
        if (importSuccessTick > 0) {
            // Once onDeliver has fired, GalleryPickerOverlay owns its collapse morph; never flip
            // showGallery here or the overlay would vanish mid-flight. onClosed stays authoritative.
            if (overlayRef[0]?.isOpenOrAnimating() == true) overlayClosing = true
            openSpace = StudioSpaceOverlay.MODE_NONE
            showAbout = false
            aboutSourceAlpha.floatValue = 1f
            selectedTab = 0
            resultDetailId = null
            convertList.scrollToItem(0)
        }
    }

    // Unpermitted full-access photo gate -> show the half-sheet material picker menu above bottom "+" instead of full-screen picker.
    LaunchedEffect(pickerMenuRequestTick) {
        if (pickerMenuRequestTick > 0) {
            showAbout = false
            aboutSourceAlpha.floatValue = 1f
            overlayClosing = false
            openSpace = StudioSpaceOverlay.MODE_PICKER_MENU
        }
    }

    LaunchedEffect(overlayCloseTick) {
        if (overlayCloseTick > 0) {
            if (overlayRef[0]?.isOpenOrAnimating() == true) overlayClosing = true
            openSpace = StudioSpaceOverlay.MODE_NONE
        }
    }

    LaunchedEffect(galleryOpenRequestTick) {
        if (galleryOpenRequestTick > 0) {
            if (showGallery && galleryBackBridge.reopenIfClosing()) {
                // A closing same-window gallery was still reversible: the overlay reversed smoothly.
            } else {
                if (overlayRef[0]?.isOpenOrAnimating() == true) overlayClosing = true
                openSpace = StudioSpaceOverlay.MODE_NONE
                showAbout = false
                aboutSourceAlpha.floatValue = 1f
                showGallery = true
            }
        }
    }

    val aboutBackBridge = remember { AboutBackBridge() }
    val activity = context as? androidx.activity.ComponentActivity

    // API 30 fallback blurred page snapshot (API 31+ renders live GPU optical blur on the underlying
    // page with zero PixelCopy capture stalls or CPU blur bitmap allocations).
    DisposableEffect(activity) {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            return@DisposableEffect onDispose { }
        }
        val l: (android.graphics.Bitmap) -> Unit = { bmp -> aboutBackdrop = bmp }
        if (activity != null) {
            com.imaging.capability.ui.components.BackdropBlurSnapshot.addMainBlurredListener(l)
            com.imaging.capability.ui.components.BackdropBlurSnapshot.getMainBlurred()?.let { aboutBackdrop = it }
        }
        onDispose { com.imaging.capability.ui.components.BackdropBlurSnapshot.removeMainBlurredListener(l) }
    }
    LaunchedEffect(activity, openSpace, showAbout, showGallery, selectedTab, inputs.size, tasks.size) {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S &&
            activity != null && openSpace == StudioSpaceOverlay.MODE_NONE && !showAbout && !showGallery
        ) {
            delay(420)
            com.imaging.capability.ui.components.BackdropBlurSnapshot.refreshMain(activity, force = false)
        }
    }

    DisposableEffect(activity, openSpace, showAbout, showGallery, overlayClosing, activeDialog != null) {
        val hasDialog = activeDialog != null
        val callback = if (activity != null && (hasDialog || showGallery || showAbout || openSpace != StudioSpaceOverlay.MODE_NONE || overlayClosing)) {
            val decor = activity.window.decorView
            SurfaceBackCallback(
                start = {
                    when {
                        hasDialog -> dialogBackBridge.grab()
                        showGallery -> galleryBackBridge.grab()
                        showAbout -> aboutBackBridge.grab()
                        else -> overlayRef[0]?.beginPredictiveBack()
                    }
                },
                progress = { p, dx, dy, right ->
                    when {
                        hasDialog -> dialogBackBridge.motion?.drag(p, dx, dy, right, decor.width, decor.height,
                            decor.resources.displayMetrics.density)
                        showGallery -> galleryBackBridge.motion?.drag(p, dx, dy, right, decor.width, decor.height,
                            decor.resources.displayMetrics.density)
                        showAbout -> aboutBackBridge.motion?.drag(p, dx, dy, right, decor.width, decor.height,
                            decor.resources.displayMetrics.density)
                        else -> overlayRef[0]?.previewBack(p, dx, dy, right)
                    }
                },
                cancel = {
                    when {
                        hasDialog -> dialogBackBridge.cancel()
                        showGallery -> galleryBackBridge.cancel()
                        showAbout -> aboutBackBridge.cancel()
                        else -> overlayRef[0]?.resetBackPreview()
                    }
                },
                commit = {
                    when {
                        hasDialog -> dialogBackBridge.commit()
                        showGallery -> galleryBackBridge.commit()
                        showAbout -> aboutBackBridge.commit()
                        else -> overlayRef[0]?.commitPredictiveBack()
                    }
                },
            ).also { activity.onBackPressedDispatcher.addCallback(activity, it) }
        } else null
        onDispose {
            callback?.remove()
        }
    }

    val currentActions by rememberUpdatedState(actions)
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.backgroundWithCard),
    ) {
        // Unified optical depth-of-field blur & recede across ALL modal surfaces (PhotoPicker,
        // Settings, About, and Frosted Dialogs), responding continuously to open/close springs AND
        // predictive-back finger drag with zero release jump. mainPageBackdropLayer is cached and
        // only re-recorded when static page state changes (ZERO per-frame re-recording at 144 Hz).
        val needMainBackdrop = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S &&
            (openSpace != StudioSpaceOverlay.MODE_NONE ||
                overlayClosing ||
                showAbout ||
                showGallery ||
                activeDialog != null ||
                aboutOpenProgress.floatValue > 0.001f ||
                galleryOpenProgress.floatValue > 0.001f ||
                settingsOpenProgress.floatValue > 0.001f ||
                dialogOpenProgress.floatValue > 0.001f)
        if (!needMainBackdrop) {
            lastMainBackdropSig[0] = null
        }
        val mainPageBgColor = colors.backgroundWithCard
        val mainNativeBlurRegistry = remember { com.imaging.capability.ui.components.MainPageNativeBlurRegistry() }
        val runningProgressSig = tasks.firstOrNull { !it.isTerminal }?.let { "${it.id}:${it.overallPercent}:${it.phase}" }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    val blurP = maxOf(
                        aboutBlurProgress.floatValue,
                        galleryBlurProgress.floatValue,
                        settingsBlurProgress.floatValue,
                        dialogBlurProgress.floatValue,
                    )
                    val depthScale = opticalDepthScale(blurP)
                    scaleX = depthScale
                    scaleY = depthScale
                    renderEffect = opticalBlurCache.effectForProgress(blurP)
                    // Synchronize EVERY native AndroidView inside the main page (chips, progress
                    // bars, COUI buttons, cards, and the "(i)" circle button) with the exact same
                    // live predictive-back blur radius on the same VSync frame!
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                        val nativeEff = opticalBlurCache.androidEffectForProgress(blurP)
                        mainNativeBlurRegistry.applyEffect(nativeEff)
                        aboutNativeViewRef[0]?.let { av ->
                            if (lastAboutBlurEff[0] !== nativeEff) {
                                lastAboutBlurEff[0] = nativeEff
                                CouiBridge.setIconCircleBlurSafeMode(av, nativeEff != null)
                                av.setRenderEffect(nativeEff)
                            }
                        }
                    }
                },
        ) {
            androidx.compose.runtime.CompositionLocalProvider(
                com.imaging.capability.ui.components.LocalMainPageNativeBlurRegistry provides mainNativeBlurRegistry,
            ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .drawWithContent {
                        if (needMainBackdrop) {
                            val aboutHidden = aboutSourceAlpha.floatValue < 0.5f
                            val sig = listOf(
                                selectedTab,
                                inputs.size,
                                tasks.size,
                                runningProgressSig,
                                colors.isDark,
                                aboutHidden,
                                hiddenResultCardId.value,
                                size.width.toInt(),
                                size.height.toInt(),
                            )
                            if (lastMainBackdropSig[0] != sig ||
                                mainPageBackdropLayer.size.width <= 0 ||
                                mainPageBackdropLayer.size.height <= 0
                            ) {
                                lastMainBackdropSig[0] = sig
                                mainPageBackdropLayer.record {
                                    drawRect(mainPageBgColor)
                                    this@drawWithContent.drawContent()
                                }
                            }
                        }
                        // Always draw live content directly to the HDR window surface instead of
                        // replacing it with the 8-bit SDR offscreen mainPageBackdropLayer, so
                        // background HDR material effects stay intact throughout open/close morphs.
                        drawContent()
                    }
                    .background(colors.backgroundWithCard),
            ) {
            if (selectedTab == 0) {
                ConvertTasksMergedScreen(
                    repo = repo,
                    inputs = inputs,
                    config = config,
                    tasks = tasks,
                    actions = actions,
                    aboutActionModifier = Modifier.onGloballyPositioned { coords ->
                        // Capture ONLY the unscaled resting root bounds so opticalDepthScale (0.972f)
                        // while About/Gallery is open never shifts aboutOrigin inward and causes a
                        // closing landing jump.
                        if (aboutOpenProgress.floatValue <= 0.001f &&
                            galleryOpenProgress.floatValue <= 0.001f &&
                            settingsOpenProgress.floatValue <= 0.001f &&
                            dialogOpenProgress.floatValue <= 0.001f &&
                            kotlin.math.abs(aboutSourceScale.floatValue - 1f) < 0.001f
                        ) {
                            val r = coords.boundsInRoot()
                            aboutOrigin.set(
                                kotlin.math.round(r.left).toInt(),
                                kotlin.math.round(r.top).toInt(),
                                kotlin.math.round(r.right).toInt(),
                                kotlin.math.round(r.bottom).toInt(),
                            )
                        }
                    }.graphicsLayer {
                        alpha = aboutSourceAlpha.floatValue
                        scaleX = aboutSourceScale.floatValue
                        scaleY = aboutSourceScale.floatValue
                    },
                    onAboutNativeViewReady = { v -> aboutNativeViewRef[0] = v },
                    onOpenAbout = {
                        aboutSourceAlpha.floatValue = 1f
                        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S) {
                            BackdropBlurSnapshot.refreshMain(activity, force = true)
                        }
                        showAbout = true
                    },
                    listState = convertList,
                    onOpenResults = { id ->
                        resultDetailId = id
                        if (overlayRef[0]?.isOpenOrAnimating() == true) overlayClosing = true
                        openSpace = StudioSpaceOverlay.MODE_NONE
                        selectedTab = 1
                    },
                    onShowConfirmDialog = { originRect, title, message, positiveText, negativeText, destructive, onPositive ->
                        showFrostedDialog(
                            originRect = originRect,
                            placement = DialogPlacement.BOTTOM,
                            cornerRadiusDp = 38f,
                            maxWidthDp = 380f,
                        ) { dismiss ->
                            FrostedConfirmDialogBody(
                                title = title,
                                message = message,
                                positiveText = positiveText,
                                negativeText = negativeText,
                                destructive = destructive,
                                onDismiss = dismiss,
                                onPositive = onPositive,
                            )
                        }
                    },
                )
            } else {
                ResultsScreen(
                    tasks = tasks,
                    actions = actions,
                    listState = resultList,
                    detailId = resultDetailId,
                    hiddenCardId = hiddenResultCardId.value,
                    detailOpenProgressProvider = { dialogOpenProgress.floatValue },
                    setDetail = { resultDetailId = it },
                    onShowDetailDialog = { originRect, originProvider, dt, originTopFlat, originBottomFlat ->
                        showFrostedDialog(
                            originRect = originRect,
                            originRectProvider = originProvider,
                            originCornerDp = 24f,
                            originTopFlat = originTopFlat,
                            originBottomFlat = originBottomFlat,
                            originCardColor = colors.card,
                            placement = DialogPlacement.CENTER,
                            cornerRadiusDp = 38f,
                            maxWidthDp = 420f,
                            maxHeightFraction = 0.78f,
                            onSourceHiddenChanged = { hidden ->
                                hiddenResultCardId.value = if (hidden) dt.id else null
                            },
                            onDismissed = {
                                hiddenResultCardId.value = null
                                resultDetailId = null
                            },
                            sourcePreviewContent = {
                                ResultFileRow(
                                    t = dt,
                                    onOpenDetail = {},
                                    onExport = {},
                                    onShare = {},
                                )
                            },
                        ) { dismiss ->
                            ResultDetailDialogBody(
                                dt = dt,
                                actions = actions,
                                onDismiss = dismiss,
                            )
                        }
                    },
                )
            }

            // Gallery-style progressive backdrop blur on top & bottom screen edges.
            // Both strips stay mounted (cleanBlur = true) while their native RenderEffect is
            // automatically detached at alpha <= 0.005:
            // - Top edge only activates once content actually scrolls under the status bar.
            // - Bottom edge only activates while scrollable content extends behind the floating bar.
            // - Both detach while Settings, About, Photo Picker, or a frosted dialog is open so
            //   modal blur and edge blur never double-stack or allocate idle GPU scratch buffers.
            val activeListState = if (selectedTab == 0) convertList else resultList
            val useCustomEdgeBlur = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU
            val topEdgeBlurH = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + 12.dp
            val bottomEdgeBlurH = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 92.dp
            val bottomHasContentBelow by remember(selectedTab, convertList, resultList) {
                derivedStateOf { activeListState.canScrollForward }
            }
            val edgeBlurAlpha by animateFloatAsState(
                targetValue = if (openSpace == StudioSpaceOverlay.MODE_NONE && !showAbout && !showGallery && activeDialog == null) 1f else 0f,
                animationSpec = tween(durationMillis = 240, easing = FastOutSlowInEasing),
                label = "edgeBlurAlpha",
            )
            val bottomEdgeReveal by animateFloatAsState(
                targetValue = if (bottomHasContentBelow) 1f else 0f,
                animationSpec = tween(durationMillis = 200, easing = FastOutSlowInEasing),
                label = "bottomEdgeReveal",
            )
            // ColorOS 17 FloatingNavigationBarScrim behind the floating bottom bar:
            val scrimBg = colors.backgroundWithCard
            val bottomScrimBrush = remember(scrimBg) {
                androidx.compose.ui.graphics.Brush.verticalGradient(
                    0.0f to scrimBg.copy(alpha = 0f),
                    1.0f to scrimBg.copy(alpha = 0.80f),
                )
            }
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(bottomEdgeBlurH)
                    .graphicsLayer { alpha = edgeBlurAlpha * bottomEdgeReveal }
                    .background(bottomScrimBrush),
            )
            if (!useCustomEdgeBlur) {
                ProgressiveEdgeBlurBand(
                    isTopEdge = true,
                    height = topEdgeBlurH,
                    enabled = true,
                    alphaProvider = {
                        val topReveal = if (activeListState.firstVisibleItemIndex > 0) {
                            1f
                        } else {
                            (activeListState.firstVisibleItemScrollOffset / (30f * density)).coerceIn(0f, 1f)
                        }
                        edgeBlurAlpha * topReveal
                    },
                    cleanBlur = true,
                    modifier = Modifier.align(Alignment.TopCenter),
                )
                ProgressiveEdgeBlurBand(
                    isTopEdge = false,
                    height = bottomEdgeBlurH,
                    enabled = true,
                    alphaProvider = { 0f },
                    cleanBlur = true,
                    modifier = Modifier.align(Alignment.BottomCenter),
                )
            }
            }
            }
        }

        // Optical dim veil behind the floating bottom bar while Settings / Picker Menu is open,
        // keeping the bottom bar bright & tappable while dimming the live blurred page beneath.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer { alpha = settingsBlurProgress.floatValue }
                .background(settingsScrimColor),
        )

        // Track status bar inset height once so panels stay below header area
        LaunchedEffect(Unit) {
            val id = context.resources.getIdentifier("status_bar_height", "dimen", "android")
            if (id > 0) statusBarPx = context.resources.getDimensionPixelSize(id)
        }

        val bottomBarRootOffset = remember { arrayOf(androidx.compose.ui.geometry.Offset.Zero) }
        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .onGloballyPositioned { coords ->
                    val barOpen = maxOf(
                        aboutOpenProgress.floatValue,
                        galleryOpenProgress.floatValue,
                        dialogOpenProgress.floatValue,
                    )
                    if (barOpen <= 0.001f) {
                        val b = coords.boundsInRoot()
                        bottomBarRootOffset[0] = androidx.compose.ui.geometry.Offset(b.left, b.top)
                    }
                }
                .onSizeChanged {
                    barHeightPx = it.height
                    restingPlusOrigin.setEmpty()
                    restingCapsuleOrigin.setEmpty()
                }
                .graphicsLayer {
                    val barBlurP = maxOf(
                        aboutBlurProgress.floatValue,
                        galleryBlurProgress.floatValue,
                        dialogBlurProgress.floatValue,
                    )
                    val depthScale = opticalDepthScale(barBlurP)
                    scaleX = depthScale
                    scaleY = depthScale
                    val barBlurEff = opticalBlurCache.decalEffectForProgress(barBlurP)
                    renderEffect = barBlurEff
                    // Sync native backdrop suspension on the EXACT SAME predicate (`barBlurEff != null`)
                    // as CouiBlurredBottomBarGlassBacking below so there is ZERO 2-frame double-glass
                    // flash when entering or leaving blur!
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                        bottomBarHost?.let { host ->
                            val nativeEff = opticalBlurCache.androidEffectForProgress(barBlurP)
                            if (lastBarBlurEff[0] !== nativeEff) {
                                lastBarBlurEff[0] = nativeEff
                                val hasLiveBg = mainPageBackdropLayer.size.width > 0 && mainPageBackdropLayer.size.height > 0
                                host.setBlurSafeGlassMode(
                                    active = barBlurEff != null,
                                    paintFallbackFill = !hasLiveBg,
                                )
                                host.setRenderEffect(null)
                            }
                        }
                    }
                },
        ) {
            CouiBlurredBottomBarGlassBacking(
                backdropLayer = mainPageBackdropLayer,
                backdropBaseColor = colors.backgroundWithCard,
                dark = colors.isDark,
                activeProvider = {
                    val barBlurP = maxOf(
                        aboutBlurProgress.floatValue,
                        galleryBlurProgress.floatValue,
                        dialogBlurProgress.floatValue,
                    )
                    opticalBlurCache.decalEffectForProgress(barBlurP) != null &&
                        (bottomBarHost?.isBlurSafeGlassActive() == true)
                },
                barTopLeftInRootProvider = { bottomBarRootOffset[0] },
                snapshotParts = { outMenu, outStart, outEnd ->
                    bottomBarHost?.snapshotPartBoundsInHost(outMenu, outStart, outEnd) ?: 0
                },
                modifier = Modifier.matchParentSize(),
            )
            CouiBottomFloatingNav(
                selectedIndex = selectedTab,
                onSelect = { idx ->
                    selectedTab = idx
                    if (openSpace != StudioSpaceOverlay.MODE_NONE) {
                        if (overlayRef[0]?.isOpenOrAnimating() == true) overlayClosing = true
                        openSpace = StudioSpaceOverlay.MODE_NONE
                    }
                },
                onImport = {
                    // An in-flight gallery collapse is reversed by the overlay itself; only a fresh
                    // launch falls through to the system picker flow below.
                    if (!(showGallery && galleryBackBridge.reopenIfClosing())) {
                        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S &&
                            openSpace == StudioSpaceOverlay.MODE_NONE
                        ) {
                            BackdropBlurSnapshot.refreshMain(activity, force = true)
                        }
                        if (openSpace != StudioSpaceOverlay.MODE_NONE) {
                            if (overlayRef[0]?.isOpenOrAnimating() == true) overlayClosing = true
                            openSpace = StudioSpaceOverlay.MODE_NONE
                        }
                        actions.onPhotoPickerSeamless(sourceButton(false))
                    }
                },
                onImportLongPress = {
                    // Long-press on "+" opens the frosted half-sheet native source menu
                    // (系统相册 / 文件管理), identical to the unpermitted fallback menu.
                    if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S &&
                        openSpace == StudioSpaceOverlay.MODE_NONE
                    ) {
                        BackdropBlurSnapshot.refreshMain(activity, force = true)
                    }
                    showAbout = false
                    aboutSourceAlpha.floatValue = 1f
                    overlayClosing = false
                    openSpace = StudioSpaceOverlay.MODE_PICKER_MENU
                },
                onSettings = {
                    if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S &&
                        openSpace == StudioSpaceOverlay.MODE_NONE &&
                        overlayRef[0]?.isOpenOrAnimating() != true
                    ) {
                        BackdropBlurSnapshot.refreshMain(activity, force = true)
                    }
                    if (openSpace == StudioSpaceOverlay.MODE_SETTINGS) {
                        if (overlayRef[0]?.isOpenOrAnimating() == true) overlayClosing = true
                        openSpace = StudioSpaceOverlay.MODE_NONE
                    } else {
                        openSpace = StudioSpaceOverlay.MODE_SETTINGS
                    }
                },
                settingsActive = openSpace == StudioSpaceOverlay.MODE_SETTINGS,
                importExpanded = false,
                onFallbackSource = { index, view -> fallbackSources[index] = view },
                onFallbackCenterBounds = { rect -> fallbackCenterBounds.set(rect) },
                onHostReady = { bottomBarHost = it; onBottomBarHostChanged?.invoke(it) },
            )
        }

        // Authentic COUI 17 local frosted glass surface behind StudioSpaceOverlay (API 31+):
        // Strictly gated on active panel/closing state (never mounted on a stale frame after close
        // or across orientation changes). Rim is drawn ABOVE StudioSpaceOverlay so ProgressiveBlurStripView
        // never blurs or covers the panel border.
        LaunchedEffect(openSpace, overlayClosing) {
            if (openSpace == StudioSpaceOverlay.MODE_NONE && !overlayClosing) {
                settingsFrameState.value = null
            }
        }
        val useLocalSettingsGlass = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S
        if (useLocalSettingsGlass && (openSpace != StudioSpaceOverlay.MODE_NONE || overlayClosing)) {
            CouiLocalGlassLayer(
                backdropLayer = mainPageBackdropLayer,
                backdropBaseColor = colors.backgroundWithCard,
                frameProvider = { settingsFrameState.value },
                preset = CouiGlassPreset.FLOATING_PANEL,
                dark = colors.isDark,
                applySourceScale = true,
                sourceSolidColor = null,
                sourceLandingAlphaProvider = { overlayRef[0]?.sourceLandingAlpha ?: 1f },
                backdropScaleProvider = {
                    opticalDepthScale(settingsBlurProgress.floatValue)
                },
                backdropBlurProgressProvider = {
                    settingsBlurProgress.floatValue
                },
                drawRim = false,
                keepShadowDuringMorph = true,
                modifier = Modifier.fillMaxSize(),
            )
        }

        // Expandable Settings space / Picker menu sits ABOVE the glass bottom bar so the morphing
        // button shell, adhering icon and liquid metaball bridge emerge directly from the exact
        // trigger button without bottom-bar occlusion; non-card bottom-bar touches pass through.
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                StudioSpaceOverlay(ctx, bridge).apply {
                    overlayRef[0] = this
                    externalLocalGlassActive = useLocalSettingsGlass
                    onClosingChanged = { overlayClosing = it }
                    onOpenProgressChanged = { settingsOpenProgress.floatValue = it }
                    onBlurProgressChanged = { settingsBlurProgress.floatValue = it }
                    onFrameChanged = { f ->
                        settingsFrameState.value = f
                        Snapshot.sendApplyNotifications()
                    }
                    originRectProvider = { mode ->
                        sourceButton(mode == StudioSpaceOverlay.MODE_SETTINGS)?.let { button ->
                            com.imaging.capability.ui.panel.SharedViewKitBridge.stableScreenBounds(button)
                        }
                    }
                    centerCapsuleRectProvider = { centerCapsuleScreenRect() }
                    sourceViewProvider = { mode -> sourceButton(mode == StudioSpaceOverlay.MODE_SETTINGS) }
                }
            },
            update = { ov ->
                ov.bottomBarHeightPx = barHeightPx
                ov.bottomBarReservedPx = barHeightPx + ov.resources.displayMetrics.density.times(10f).toInt()
                ov.statusBarPx = statusBarPx
                ov.externalLocalGlassActive = useLocalSettingsGlass
                ov.sourceIconTintProvider = {
                    if (bottomBarHost != null) {
                        bridge?.themeColor(
                            "couiColorLabelSecondary",
                            colors.isDark,
                            if (colors.isDark) 0x99FFFFFF.toInt() else 0x8A000000.toInt(),
                        ) ?: colors.labelSecondary.toArgb()
                    } else {
                        colors.labelPrimary.toArgb()
                    }
                }
                ov.binaryNativeSourceHandoff = bottomBarHost != null && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S
                ov.onClosingChanged = { overlayClosing = it }
                ov.onOpenProgressChanged = { settingsOpenProgress.floatValue = it }
                ov.onBlurProgressChanged = { settingsBlurProgress.floatValue = it }
                ov.onFrameChanged = { f ->
                    settingsFrameState.value = f
                    Snapshot.sendApplyNotifications()
                }
                ov.centerCapsuleRectProvider = { centerCapsuleScreenRect() }
                ov.onCloseRequested = {
                    if (overlayRef[0]?.isOpenOrAnimating() == true) overlayClosing = true
                    openSpace = StudioSpaceOverlay.MODE_NONE
                }
                ov.onInterruptReopenRequested = { m -> overlayClosing = false; openSpace = m }
                ov.onConfigTransform = { transform -> repo.updateConfig(transform) }
                ov.onPickerRequested = { kind, src ->
                    when (kind) {
                        StudioSpaceOverlay.PICKER_IMAGES -> currentActions.onPhotoPickerImages()
                        StudioSpaceOverlay.PICKER_SAF -> currentActions.onSafOpen()
                        StudioSpaceOverlay.PICKER_DNG -> currentActions.onPhotoPickerDngSeamless(src)
                        else -> currentActions.onSafOpen()
                    }
                }
                ov.onOpenLiveSettings = { LiveActivityHelper.openPromotedSettings(context) }
                ov.onRequestNotifPermission = { currentActions.onRequestNotifPermission() }
                ov.onToggleDemoLive = {
                    if (demoLiveRunning) currentActions.onStopDemoLiveActivity() else currentActions.onStartDemoLiveActivity()
                }
                ov.sync(openSpace, config, livePromoted, liveNotif, demoLiveRunning)
            },
        )

        // Crisp unscaled COUI 17 optical border drawn ABOVE StudioSpaceOverlay so the internal
        // ProgressiveBlurStripView at the top of Settings NEVER blurs or occludes the panel border.
        if (useLocalSettingsGlass && (openSpace != StudioSpaceOverlay.MODE_NONE || overlayClosing)) {
            CouiLocalGlassRimLayer(
                frameProvider = { settingsFrameState.value },
                preset = CouiGlassPreset.FLOATING_PANEL,
                dark = colors.isDark,
                applySourceScale = true,
                sourceLandingAlphaProvider = { overlayRef[0]?.sourceLandingAlpha ?: 1f },
                modifier = Modifier.fillMaxSize(),
            )
        }

        // About page morph overlay sits on top of the bottom bar and everything else so it can shrink
        // cleanly back into the top-right "关于" circle while revealing the real underlying page.
        if (showAbout) {
            AboutMorphOverlay(
                origin = { aboutOrigin },
                onSource = { alpha, scale ->
                    aboutSourceAlpha.floatValue = alpha
                    aboutSourceScale.floatValue = scale
                },
                onOpenProgress = { aboutOpenProgress.floatValue = it },
                onBlurProgress = { aboutBlurProgress.floatValue = it },
                mainBackdropLayer = mainPageBackdropLayer,
                aboutBackdropLayer = aboutPageBackdropLayer,
                captureBackdropForDialog = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S && activeDialog != null,
                onShowLicenseDialog = { originRect ->
                    showFrostedDialog(
                        originRect = originRect,
                        maxWidthDp = 420f,
                        maxHeightFraction = 0.78f,
                    ) { dismiss ->
                        LicenseNoticeDialogBody(onDismiss = dismiss)
                    }
                },
                backBridge = aboutBackBridge,
                backdrop = aboutBackdrop,
                demoLiveRunning = demoLiveRunning,
                liveNotif = liveNotif,
                onRequestNotifPermission = { currentActions.onRequestNotifPermission() },
                onToggleDemoLive = {
                    if (demoLiveRunning) currentActions.onStopDemoLiveActivity() else currentActions.onStartDemoLiveActivity()
                },
                onClosed = {
                    aboutOpenProgress.floatValue = 0f
                    aboutBlurProgress.floatValue = 0f
                    aboutSourceScale.floatValue = 1f
                    aboutSourceAlpha.floatValue = 1f
                    showAbout = false
                },
            )
        }

        // Same-window gallery picker shares the activity window and the exact bottom-right "+"
        // source rect, so expanding it is a spring morph and collapsing lands back on the real button.
        if (showGallery) {
            GalleryPickerOverlay(
                backBridge = galleryBackBridge,
                origin = { plusSourceWindowRect() },
                centerCapsule = { centerCapsuleWindowRect() },
                onSource = { alpha, scale ->
                    sourceButton(false)?.let { v ->
                        val targetVis = if (alpha <= 0.005f) android.view.View.INVISIBLE else android.view.View.VISIBLE
                        var dirty = false
                        if (v.visibility != targetVis) { v.visibility = targetVis; dirty = true }
                        if (v.alpha != alpha) { v.alpha = alpha; dirty = true }
                        if (v.scaleX != scale) { v.scaleX = scale; dirty = true }
                        if (v.scaleY != scale) { v.scaleY = scale; dirty = true }
                        if (dirty) bottomBarHost?.invalidate()
                    }
                },
                onOpenProgress = { galleryOpenProgress.floatValue = it },
                onBlurProgress = { galleryBlurProgress.floatValue = it },
                mainBackdropLayer = mainPageBackdropLayer,
                backdrop = aboutBackdrop,
                onDeliver = { uris -> actions.onDeliverPickerUris(uris) },
                onOpenSystemPicker = { actions.onPhotoPickerImages() },
                onOpenSaf = { actions.onSafOpen() },
                onClosed = {
                    galleryOpenProgress.floatValue = 0f
                    galleryBlurProgress.floatValue = 0f
                    sourceButton(false)?.let { v ->
                        v.visibility = android.view.View.VISIBLE
                        v.alpha = 1f
                        v.scaleX = 1f
                        v.scaleY = 1f
                        bottomBarHost?.invalidate()
                    }
                    showGallery = false
                },
            )
        }

        // Top-most same-window COUI 17 local frosted morph dialog (confirmations, result detail, license notice).
        activeDialog?.let { spec ->
            FrostedMorphDialogOverlay(
                spec = spec,
                backBridge = dialogBackBridge,
                backdropLayer = if (showAbout) aboutPageBackdropLayer else mainPageBackdropLayer,
                backdropBaseColor = colors.backgroundWithCard,
                backdropScaleProvider = {
                    if (showAbout) 1f else opticalDepthScale(dialogBlurProgress.floatValue)
                },
                backdropBlurProgressProvider = {
                    dialogBlurProgress.floatValue
                },
                onOpenProgress = { dialogOpenProgress.floatValue = it },
                onBlurProgress = { dialogBlurProgress.floatValue = it },
                onClosed = {
                    dialogOpenProgress.floatValue = 0f
                    dialogBlurProgress.floatValue = 0f
                    spec.onClosedCallback?.invoke()
                    if (activeDialog?.id == spec.id) activeDialog = null
                },
            )
        }
    }
}

/** Current resting window-coordinate bounds of the bottom-right "+" (compensates transient drag/press). */
private fun gallerySourceWindowRect(view: View?): Rect? {
    val v = view ?: return null
    val inWindow = runCatching {
        if (!v.isAttachedToWindow || v.width <= 0 || v.height <= 0) return@runCatching null
        val loc = IntArray(2)
        v.getLocationInWindow(loc)
        val left = loc[0] - kotlin.math.round(v.pivotX * (1f - v.scaleX) + v.translationX).toInt()
        val top = loc[1] - kotlin.math.round(v.pivotY * (1f - v.scaleY) + v.translationY).toInt()
        Rect(left, top, left + v.width, top + v.height).takeIf { !it.isEmpty }
    }.getOrNull()
    return inWindow ?: runCatching {
        com.imaging.capability.ui.panel.SharedViewKitBridge.stableScreenBounds(v)
    }.getOrNull()
}

private class AboutBackBridge {
    var motion: SourceMotion? = null
    var grab: () -> Unit = {}
    var cancel: () -> Unit = {}
    var commit: () -> Unit = {}
}

@Composable
private fun AboutMorphOverlay(
    backBridge: AboutBackBridge,
    origin: () -> Rect?,
    onSource: (Float, Float) -> Unit,
    onOpenProgress: (Float) -> Unit,
    onBlurProgress: (Float) -> Unit = {},
    mainBackdropLayer: GraphicsLayer?,
    aboutBackdropLayer: GraphicsLayer,
    captureBackdropForDialog: Boolean,
    onShowLicenseDialog: (Rect?) -> Unit,
    onClosed: () -> Unit,
    backdrop: android.graphics.Bitmap?,
    demoLiveRunning: Boolean,
    liveNotif: Boolean,
    onRequestNotifPermission: () -> Unit,
    onToggleDemoLive: () -> Unit,
) {
    val colors = LocalCouiColors.current
    val bridge = LocalCouiBridge.current
    val hapticView = LocalView.current
    val recipe = remember(bridge, colors.isDark) {
        MaterialRecipes.modalBackdrop(bridge, colors.isDark, ModalSurface.FULLSCREEN_ABOUT)
    }
    val bounds = remember { Rect() }
    val frame = remember { mutableStateOf<SurfaceFrame?>(null) }
    val closing = remember { mutableStateOf(false) }
    val latestClosed by rememberUpdatedState(onClosed)
    val latestOrigin by rememberUpdatedState(origin)
    val latestOnOpenProgress by rememberUpdatedState(onOpenProgress)
    val latestOnBlurProgress by rememberUpdatedState(onBlurProgress)
    val midFlightRimPath = remember { androidx.compose.ui.graphics.Path() }
    fun expanded() = SurfaceFrame.of(bounds, 0f, 1f)
    fun source(): SurfaceFrame {
        val rect = latestOrigin()
        if (rect != null && !rect.isEmpty && Rect.intersects(rect, bounds)) {
            return SurfaceFrame.of(rect, minOf(rect.width(), rect.height()) / 2f, 0f)
        }
        return expanded().copy(open = 0f, blur = 0f)
    }
    val dpScale = androidx.compose.ui.platform.LocalDensity.current.density
    fun boundaryErrPx(f: SurfaceFrame): Float {
        val r = latestOrigin()
        return if (r != null && !r.isEmpty) SourceHandoff.boundaryErrorPx(f, r) else 1e6f
    }
    val motion = remember {
        SourceMotion(
            render = { f ->
                frame.value = f
                latestOnOpenProgress(f.open)
                latestOnBlurProgress(f.blur)
                // Unified sub-pixel binary handoff identical to Settings & Photo Picker (<= 0.30 dp
                // on all 4 outer edges + corner radius -> zero last-frame pop or double contour).
                onSource(SourceHandoff.binaryRealSourceAlpha(boundaryErrPx(f), dpScale), f.sourceScale)
                Snapshot.sendApplyNotifications()
            },
            settled = { open -> if (!open) latestClosed() },
            onLandingImpact = { intensity -> performLandingHaptic(hapticView, intensity) },
        ).apply { density = dpScale }
    }
    fun close() {
        if (closing.value) return
        closing.value = true
        if (bounds.isEmpty) latestClosed() else motion.settle(source())
    }
    DisposableEffect(motion) {
        backBridge.motion = motion
        backBridge.grab = { if (!closing.value) motion.grab() }
        backBridge.cancel = { if (!closing.value) motion.settle(expanded()) }
        backBridge.commit = { close() }
        onDispose {
            motion.stop()
            backBridge.motion = null
            backBridge.cancel = {}
            backBridge.commit = {}
            backBridge.grab = {}
            latestOnOpenProgress(0f)
            latestOnBlurProgress(0f)
            onSource(1f, 1f)
        }
    }
    Box(Modifier.fillMaxSize().onSizeChanged {
        val initial = bounds.isEmpty
        val rotated = !initial && ((bounds.width() > bounds.height()) != (it.width > it.height))
        bounds.set(0, 0, it.width, it.height)
        motion.viewportPortrait = bounds.height() >= bounds.width()
        if (initial) motion.snap(source())
        if (closing.value) {
            if (rotated) latestClosed() else motion.settle(source())
        } else if (initial) motion.settle(expanded()) else motion.snap(expanded())
    }) {
        // API 30 fallback static blurred backdrop (API 31+ uses live GPU optical blur on the underlying page).
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S) {
            AndroidView(
                modifier = Modifier.fillMaxSize().graphicsLayer { alpha = frame.value?.blur ?: 0f },
                factory = { ctx ->
                    BackdropBlurView(ctx).apply {
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                        applyModalRecipe(recipe, backdrop)
                    }
                },
                update = { v -> v.applyModalRecipe(recipe, backdrop) },
            )
        }
        Box(Modifier.fillMaxSize().graphicsLayer { alpha = frame.value?.blur ?: 0f }
            .background(Color(recipe.scrimColor)).pointerInput(Unit) {
                detectTapGestures { offset ->
                    val rect = latestOrigin()
                    if (closing.value && rect?.contains(offset.x.toInt(), offset.y.toInt()) == true) {
                        closing.value = false
                        motion.settle(expanded())
                    } else close()
                }
            })
        // Unified ColorOS 17 local frosted glass shell + grounded bottom shadow BEHIND the morphing
        // About page across the entire flight (skips GPU blur above open >= 0.42f while keeping
        // the grounded bottom shadow continuous behind the opaque page until full-screen settle).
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
        Box(Modifier.fillMaxSize().graphicsLayer {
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
        }) {
            Box(
                Modifier.matchParentSize().drawBehind {
                    val coverAlpha = smoothStep(0.03f, 0.34f, frame.value?.open ?: 0f)
                    if (coverAlpha > 0.002f) {
                        drawRect(colors.backgroundWithCard.copy(alpha = coverAlpha))
                    }
                },
            )
            val aboutBgColor = colors.backgroundWithCard
            Box(
                Modifier
                    .fillMaxSize()
                    .drawWithContent {
                        if (captureBackdropForDialog) {
                            aboutBackdropLayer.record {
                                drawRect(aboutBgColor)
                                this@drawWithContent.drawContent()
                            }
                            drawLayer(aboutBackdropLayer)
                        } else {
                            drawContent()
                        }
                    }
                    .graphicsLayer {
                        alpha = frame.value?.contentAlpha ?: 0f
                    },
            ) {
                AboutScreen(
                    onBack = ::close,
                    transparentBackground = true,
                    edgeBlurAlphaProvider = { smoothStep(0.95f, 1.0f, frame.value?.open ?: 1f) },
                    demoLiveRunning = demoLiveRunning,
                    liveNotif = liveNotif,
                    onRequestNotifPermission = onRequestNotifPermission,
                    onToggleDemoLive = onToggleDemoLive,
                    onShowLicenseDialog = onShowLicenseDialog,
                )
            }
        }
        // Unified ColorOS 17 dual-pole optical rim drawn ABOVE the morphing About page across the
        // ENTIRE open/close flight (100% aligned with Settings, PhotoPicker, and resting "(i)").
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
            painter = painterResource(R.drawable.ic_tab_about),
            contentDescription = null,
            colorFilter = ColorFilter.tint(colors.labelPrimary),
            modifier = Modifier
                .size(22.dp)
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
                    val ty = fAdhere.cy - fAdhere.height * 0.05f * liftP
                    translationX = tx - size.width * 0.5f
                    translationY = ty - size.height * 0.5f
                    scaleX = sc
                    scaleY = sc
                    alpha = iconAlpha
                },
        )
    }
}

// ---------------------------------------------------------------------------
// Tab 0: Convert + Tasks merged page (Gallery visual language, zero settings clutter)
// ---------------------------------------------------------------------------

@Composable
private fun EmptyLibrary(
    kind: EmptyStateKind,
    title: String,
    hint: String,
    modifier: Modifier,
) {
    val colors = LocalCouiColors.current
    val titleStyle = remember(CouiFonts.systemFontWeightSpec) {
        CouiType.headlineS.copy(
            fontSize = 18.sp,
            lineHeight = 25.sp,
            fontWeight = FontWeight.Medium,
            fontFamily = CouiFonts.fontFamilyFor(FontWeight.Medium.weight),
            platformStyle = PlatformTextStyle(includeFontPadding = false),
            lineHeightStyle = LineHeightStyle(
                alignment = LineHeightStyle.Alignment.Center,
                trim = LineHeightStyle.Trim.None,
            ),
        )
    }
    val hintStyle = remember(CouiFonts.systemFontWeightSpec) {
        CouiType.bodyM.copy(
            fontSize = 14.sp,
            lineHeight = 20.sp,
            platformStyle = PlatformTextStyle(includeFontPadding = false),
            lineHeightStyle = LineHeightStyle(
                alignment = LineHeightStyle.Alignment.Center,
                trim = LineHeightStyle.Trim.None,
            ),
        )
    }
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        EmptyStateIllustration(kind = kind)
        Spacer(Modifier.height(14.dp))
        Text(
            text = title,
            color = colors.labelPrimary,
            style = titleStyle,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier.visualBaselineSlot(title, titleStyle, 25.dp),
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = hint,
            color = colors.labelSecondary,
            style = hintStyle,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier.visualBaselineSlot(hint, hintStyle, 20.dp),
        )
    }
}

@Composable
private fun GroupItem(
    index: Int,
    count: Int,
    modifier: Modifier = Modifier,
    isAboveDetaching: Boolean = false,
    isBelowDetaching: Boolean = false,
    detachProgressProvider: (() -> Float)? = null,
    content: @Composable () -> Unit,
) {
    val baseTopDp = if (index == 0) com.imaging.capability.ui.components.GroupedCardMorph.GROUP_CORNER_DP else 0f
    val baseBotDp = if (index == count - 1) com.imaging.capability.ui.components.GroupedCardMorph.GROUP_CORNER_DP else 0f
    val dynamicNeighbor = (isAboveDetaching || isBelowDetaching) && detachProgressProvider != null
    val cardModifier = if (dynamicNeighbor) {
        modifier
            .fillMaxWidth()
            .graphicsLayer {
                val p = detachProgressProvider!!()
                val topDp = if (isBelowDetaching) {
                    maxOf(baseTopDp, com.imaging.capability.ui.components.GroupedCardMorph.neighborExposedCornerDp(p))
                } else baseTopDp
                val botDp = if (isAboveDetaching) {
                    maxOf(baseBotDp, com.imaging.capability.ui.components.GroupedCardMorph.neighborExposedCornerDp(p))
                } else baseBotDp
                translationY = com.imaging.capability.ui.components.GroupedCardMorph
                    .neighborRecoilDp(p, isAbove = isAboveDetaching) * density
                shape = SmoothRoundedCornerShape(topDp.dp, topDp.dp, botDp.dp, botDp.dp)
                clip = true
            }
            .background(LocalCouiColors.current.card)
    } else {
        modifier
            .fillMaxWidth()
            .clip(SmoothRoundedCornerShape(baseTopDp.dp, baseTopDp.dp, baseBotDp.dp, baseBotDp.dp))
            .background(LocalCouiColors.current.card)
    }
    Column(cardModifier) {
        if (index > 0) {
            if (isBelowDetaching && detachProgressProvider != null) {
                Box(
                    modifier = Modifier.graphicsLayer {
                        alpha = com.imaging.capability.ui.components.GroupedCardMorph
                            .lowerNeighborDividerAlpha(detachProgressProvider())
                    },
                ) {
                    GalleryDivider()
                }
            } else {
                GalleryDivider()
            }
        }
        content()
    }
}

@Composable
private fun AnchoredTextAction(label: String, onClickWithRect: (Rect?) -> Unit) {
    val rect = remember { Rect() }
    Box(
        Modifier
            .onGloballyPositioned { coords ->
                val b = coords.boundsInRoot()
                rect.set(b.left.toInt(), b.top.toInt(), b.right.toInt(), b.bottom.toInt())
            }
            .clip(SmoothRoundedCornerShape(12.dp))
            .clickable(role = Role.Button, onClick = { onClickWithRect(rect.takeIf { !it.isEmpty }) })
            .heightIn(min = 48.dp)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, style = CouiType.buttonMedium, color = LocalCouiColors.current.primary, maxLines = 1)
    }
}

@Composable
private fun TextAction(label: String, onClick: () -> Unit) {
    AnchoredTextAction(label = label, onClickWithRect = { onClick() })
}

@Composable
private fun ConvertTasksMergedScreen(
    repo: JobRepository,
    inputs: List<InputItem>,
    config: com.imaging.capability.data.ProcessConfig,
    tasks: List<TaskItem>,
    actions: ScreenActions,
    onOpenAbout: () -> Unit,
    onOpenResults: (String) -> Unit,
    onShowConfirmDialog: (
        originRect: Rect?,
        title: String,
        message: String,
        positiveText: String,
        negativeText: String,
        destructive: Boolean,
        onPositive: () -> Unit,
    ) -> Unit,
    aboutActionModifier: Modifier,
    onAboutNativeViewReady: (View?) -> Unit = {},
    listState: LazyListState,
) {
    val context = LocalContext.current
    val colors = LocalCouiColors.current
    val bridge = LocalCouiBridge.current
    val scope = rememberCoroutineScope()
    var filter by rememberSaveable { mutableIntStateOf(0) }
    val activeCount = remember(tasks) { tasks.count { !it.isTerminal } }
    val showFilter = tasks.size >= 5
    val filtered = remember(tasks, filter, showFilter) {
        when (if (showFilter) filter else 0) {
            1 -> tasks.filter { !it.isTerminal }
            2 -> tasks.filter { it.status == TaskItem.Status.DONE }
            3 -> tasks.filter { it.status == TaskItem.Status.FAILED || it.status == TaskItem.Status.CANCELLED }
            else -> tasks
        }
    }
    val total = remember(inputs) { inputs.sumOf { it.sizeBytes } }
    val density = androidx.compose.ui.platform.LocalDensity.current.density
    val topBandPx = (WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + 12.dp).value * density
    val botBandPx = (WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 84.dp).value * density
    val listHeightPx = remember { mutableIntStateOf(0) }
    val needTopBlur by remember(listState) {
        derivedStateOf { listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0 }
    }
    val needBotBlur by remember(listState) { derivedStateOf { listState.canScrollForward } }
    val edgeBlurEffect = remember(listHeightPx.intValue, topBandPx, botBandPx, needTopBlur, needBotBlur, density) {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU &&
            listHeightPx.intValue > 2 && (needTopBlur || needBotBlur)
        ) {
            com.imaging.capability.ui.material.buildDualEdgeProgressiveBlurEffect(
                viewHeightPx = listHeightPx.intValue,
                topBandPx = if (needTopBlur) topBandPx else 0f,
                botBandPx = if (needBotBlur) botBandPx else 0f,
                maxBlurPx = (10.5f * density).coerceIn(26f, 40f),
            )
        } else null
    }
    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxSize()
            .onSizeChanged { listHeightPx.intValue = it.height }
            .graphicsLayer { renderEffect = edgeBlurEffect },
        contentPadding = galleryListInsets(),
    ) {
        item(key = "header") {
            GalleryLargeHeader(
                title = "集团影像能力",
                actions = listOf(R.drawable.ic_tab_about),
                actionModifier = aboutActionModifier,
                onActionClick = { onOpenAbout() },
                onActionNativeViewReady = { idx, v -> if (idx == 0) onAboutNativeViewReady(v) },
            )
        }
        if (inputs.isEmpty() && tasks.isEmpty()) {
            item("empty") {
                EmptyLibrary(
                    kind = EmptyStateKind.RAW_INPUTS,
                    title = stringResource(R.string.empty_inputs),
                    hint = stringResource(R.string.empty_inputs_body),
                    modifier = Modifier.fillMaxWidth().fillParentMaxHeight(.76f).padding(horizontal = 16.dp),
                )
            }
        }
        if (inputs.isNotEmpty()) {
            item("src_header") {
                GalleryGroupHeader(title = stringResource(R.string.pending_size, DngPipeline.fmtBytes(total)),
                    trailing = { TextAction("清空") { repo.clearInputs() } })
            }
            // Keep the action in reach even when the user imported several hundred files.
            item("start") {
                Column {
                    CouiPrimaryButton(
                        text = stringResource(R.string.start_conversion, inputs.size),
                        height = 52.dp,
                        onClick = {
                            val pending = repo.inputs.value
                            if (pending.isNotEmpty()) {
                                if (!LiveActivityHelper.isPostNotificationsGranted(context))
                                    actions.onRequestNotifPermission()
                                if (repo.enqueueNewBatch(pending, config).isNotEmpty()) {
                                    repo.clearInputs()
                                    filter = 0
                                    scope.launch { listState.scrollToItem(0) }
                                }
                            }
                        },
                    )
                    Spacer(Modifier.height(16.dp))
                }
            }
            itemsIndexed(inputs, key = { _, input -> "in:" + input.uriString }, contentType = { _, _ -> "input" }) { idx, input ->
                GroupItem(idx, inputs.size) { InputCompactRow(input) { repo.removeInput(input.uriString) } }
            }
        }
        if (tasks.isNotEmpty()) {
            item("task_header") {
                GalleryGroupHeader(title = if (activeCount > 0) stringResource(R.string.running_count, activeCount) else "任务记录",
                    trailing = {
                        if (activeCount > 0) AnchoredTextAction("停止全部", onClickWithRect = { originRect ->
                            onShowConfirmDialog(
                                originRect,
                                "停止全部转换？",
                                "当前转换与排队中的任务都将取消，已完成的文件不受影响。",
                                "停止",
                                "取消",
                                true,
                                { repo.requestCancel() },
                            )
                        }) else if (tasks.any { it.isTerminal }) AnchoredTextAction("清除记录", onClickWithRect = { originRect ->
                            onShowConfirmDialog(
                                originRect,
                                context.getString(R.string.clear_records_title),
                                context.getString(R.string.clear_records_body),
                                "清除",
                                context.getString(android.R.string.cancel),
                                true,
                                {
                                    repo.clearTerminalTasks()
                                    filter = 0
                                },
                            )
                        })
                    })
            }
            if (showFilter) item("filter") {
                Box(Modifier.padding(bottom = 12.dp)) {
                    CouiChipTabs(options = listOf("全部", "进行中", "已完成", "未成功"), selectedIndex = filter,
                        onSelectedChange = { filter = it }, expand = true)
                }
            }
            if (filtered.isEmpty()) item("no_matches") {
                Box(Modifier.fillMaxWidth().height(90.dp), contentAlignment = Alignment.Center) {
                    Text("暂无符合条件的任务", style = CouiType.bodyM, color = colors.labelSecondary)
                }
            }
            itemsIndexed(filtered, key = { _, task -> task.id }, contentType = { _, _ -> "task" }) { idx, task ->
                GroupItem(idx, filtered.size) {
                    TaskCompactItem(task, onViewResult = { onOpenResults(task.id) }, onRetry = {
                        scope.launch {
                            val item = withContext(Dispatchers.IO) {
                                runCatching { repo.buildInputFromUri(Uri.parse(task.input.uriString), task.input.displayName) }.getOrNull()
                            }
                            if (item == null) Toast.makeText(context, "无法读取原文件，请重新添加", Toast.LENGTH_SHORT).show()
                            else {
                                repo.enqueueNewBatch(listOf(item), task.config)
                                filter = 0
                                listState.scrollToItem(0)
                            }
                        }
                    })
                }
            }
        }
    }
}

@Composable
private fun galleryListInsets(): PaddingValues {
    val side = maxOf(16.dp, (androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp.dp - 640.dp) / 2)
    return PaddingValues(start = side, end = side, top = WindowInsets.statusBars.asPaddingValues().calculateTopPadding(),
        bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 96.dp)
}


@Composable
private fun InputCompactRow(input: InputItem, onRemove: () -> Unit) {
    val colors = LocalCouiColors.current
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 14.dp, end = 12.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Concentric with 24 dp GroupItem card: 14 dp inset + 10 dp smooth corner = 24 dp.
        ThumbnailBox(path = input.thumbCachePath, modifier = Modifier.size(44.dp).clip(SmoothRoundedCornerShape(10.dp)))
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                input.displayName,
                style = CouiType.headlineXs,
                color = colors.labelPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(4.dp))
            val tags = buildList {
                add(DngPipeline.fmtBytes(input.sizeBytes))
                if (input.hasPrivateData == true) add("RawMax")
                if (input.hasUltraHdr == true) add("HDR")
            }.joinToString(" · ")
            Text(TypeScale.formatMixedText(tags), style = CouiType.bodyXs, color = colors.labelSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.width(4.dp))
        Box(
            modifier = Modifier
                .size(48.dp)
                .semantics { contentDescription = "移除 ${input.displayName}" }
                .clip(RoundedCornerShape(24.dp))
                .couiPress(pressScale = 0.88f, onClick = onRemove),
            contentAlignment = Alignment.Center,
        ) {
            Canvas(modifier = Modifier.size(14.dp)) {
                val c = colors.labelSecondary
                val sw = 1.8.dp.toPx()
                drawLine(c, Offset(size.width * 0.2f, size.height * 0.2f), Offset(size.width * 0.8f, size.height * 0.8f), strokeWidth = sw, cap = StrokeCap.Round)
                drawLine(c, Offset(size.width * 0.8f, size.height * 0.2f), Offset(size.width * 0.2f, size.height * 0.8f), strokeWidth = sw, cap = StrokeCap.Round)
            }
        }
    }
}

@Composable
private fun TaskCompactItem(t: TaskItem, onViewResult: () -> Unit, onRetry: () -> Unit) {
    val colors = LocalCouiColors.current
    val statusText = when (t.status) {
        TaskItem.Status.RUNNING -> "处理中"
        TaskItem.Status.DONE -> "已完成"
        TaskItem.Status.FAILED -> "失败"
        TaskItem.Status.CANCELLED -> "已取消"
        TaskItem.Status.QUEUED -> "排队中"
    }
    val statusColor = when (t.status) {
        TaskItem.Status.RUNNING -> colors.primary
        TaskItem.Status.DONE -> colors.success
        TaskItem.Status.FAILED -> colors.error
        TaskItem.Status.CANCELLED -> colors.labelSecondary
        TaskItem.Status.QUEUED -> colors.labelSecondary
    }

    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                t.input.displayName,
                style = CouiType.headlineXs,
                color = colors.labelPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(10.dp))
            Text(statusText, style = CouiType.bodyS, color = statusColor, maxLines = 1)
        }

        if (t.status == TaskItem.Status.RUNNING || t.status == TaskItem.Status.QUEUED) {
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(modifier = Modifier.weight(1f)) {
                    CouiLinearProgress(
                        progress = t.overallPercent.coerceIn(0, 100) / 100f,
                        color = colors.primary,
                    )
                }
                Spacer(Modifier.width(12.dp))
                Text("${t.overallPercent}%", style = CouiType.progressPercent, color = colors.labelSecondary)
            }
            Spacer(Modifier.height(6.dp))
            Text(
                TypeScale.formatMixedText(if (t.speedText.isNotBlank()) "${t.phase} · ${t.speedText}" else t.phase),
                style = CouiType.metricBodyXs,
                color = colors.labelSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        if (t.status == TaskItem.Status.DONE) {
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        TypeScale.formatMixedText("${DngPipeline.fmtBytes(t.originalBytes)} → ${DngPipeline.fmtBytes(t.outputBytes)}"),
                        style = CouiType.metricBodyS,
                        color = colors.labelPrimary,
                    )
                    val tag = buildString {
                        append(previewModeDisplayLabel(t.previewModeUsed ?: t.config.previewMode.fileTag))
                        if (t.detailReport.contains("FP16 无损 JPEG XL") || t.detailReport.contains("FP16 无损 JXL")) append(" · FP16")
                        if (!t.restoreDone && t.detailReport.contains("仅压缩，未执行降噪")) append(" · 仅压缩未降噪")
                        append(restoreResultSuffix(t.restoreDone))
                        if (t.sizeChangeLabel.isNotBlank()) append(" · ${t.sizeChangeLabel}")
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(tag, style = CouiType.bodyS, color = colors.labelSecondary)
                }
                Spacer(Modifier.width(8.dp))
                CouiSecondaryButton(
                    text = "查看",
                    onClick = onViewResult,
                    fullWidth = false,
                    height = 48.dp,
                )
            }
        }

        if (t.status == TaskItem.Status.FAILED || t.status == TaskItem.Status.CANCELLED) {
            if (!t.error.isNullOrBlank() && t.status == TaskItem.Status.FAILED) {
                Spacer(Modifier.height(6.dp))
                Text(
                    sanitizeUserError(t.error),
                    style = CouiType.noteError,
                    color = colors.error,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (t.isTerminal) {
                Spacer(Modifier.height(8.dp))
                CouiSecondaryButton(
                    text = if (t.status == TaskItem.Status.FAILED) "重试" else "重新转换",
                    onClick = onRetry,
                    fullWidth = false,
                    height = 48.dp,
                )
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Tab 2: Results
// ---------------------------------------------------------------------------

@Composable
private fun ResultsScreen(
    tasks: List<TaskItem>,
    actions: ScreenActions,
    listState: LazyListState,
    detailId: String?,
    hiddenCardId: String?,
    detailOpenProgressProvider: () -> Float,
    setDetail: (String?) -> Unit,
    onShowDetailDialog: (Rect?, (() -> Rect?)?, TaskItem, Boolean, Boolean) -> Unit,
) {
    val context = LocalContext.current
    val colors = LocalCouiColors.current
    val candidates = remember(tasks) {
        tasks.filter { it.status == TaskItem.Status.DONE && (!it.outputPath.isNullOrBlank() || !it.outputUri.isNullOrBlank()) }
    }
    val missing by produceState<Set<String>>(emptySet(), candidates) {
        value = withContext(Dispatchers.IO) {
            candidates.filterNot {
                com.imaging.capability.engine.OutputStorage.exists(context, it.outputPath, it.outputUri)
            }.mapTo(mutableSetOf()) { it.id }
        }
    }
    val doneTasks = remember(candidates, missing) { candidates.filterNot { it.id in missing } }
    val detailTask = remember(doneTasks, detailId) { doneTasks.firstOrNull { it.id == detailId } }
    val cardBoundsById = remember { mutableMapOf<String, Rect>() }
    val shownDetailId = remember { mutableStateOf<String?>(null) }
    LaunchedEffect(detailId, missing) {
        if (detailId != null && detailId in missing) {
            Toast.makeText(context, "找不到输出文件，请重新转换", Toast.LENGTH_SHORT).show()
            setDetail(null)
        }
    }
    LaunchedEffect(detailTask?.id) {
        val dt = detailTask
        if (dt != null && shownDetailId.value != dt.id) {
            // When arriving from Tab 0's "查看" button, wait one frame for the Results card to lay
            // out so the detail sheet still morphs cleanly from the exact result card bounds.
            if (cardBoundsById[dt.id] == null) {
                delay(16)
            }
            shownDetailId.value = dt.id
            val dtIdx = doneTasks.indexOfFirst { it.id == dt.id }
            val originTopFlat = dtIdx > 0
            val originBottomFlat = dtIdx >= 0 && dtIdx < doneTasks.lastIndex
            val origin = cardBoundsById[dt.id]?.let { Rect(it) }
            onShowDetailDialog(
                origin,
                { cardBoundsById[dt.id]?.let { Rect(it) } },
                dt,
                originTopFlat,
                originBottomFlat,
            )
        } else if (dt == null) {
            shownDetailId.value = null
        }
    }
    val (totalIn, totalOut, sizeSummary) = remember(doneTasks) {
        val tin = doneTasks.sumOf { it.originalBytes }
        val tout = doneTasks.sumOf { it.outputBytes }
        val summary = if (tin > 0) {
            val deltaPct = (1.0 - tout.toDouble() / tin) * 100.0
            val absStr = String.format(Locale.US, "%.1f%%", kotlin.math.abs(deltaPct))
            when {
                deltaPct > 0.05 -> "减小 $absStr"
                deltaPct < -0.05 -> "增大 $absStr"
                else -> "体积不变"
            }
        } else ""
        Triple(tin, tout, summary)
    }

    val resDensity = androidx.compose.ui.platform.LocalDensity.current.density
    val resTopBandPx = (WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + 12.dp).value * resDensity
    val resBotBandPx = (WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 84.dp).value * resDensity
    val resListHeightPx = remember { mutableIntStateOf(0) }
    val resNeedTopBlur by remember(listState) {
        derivedStateOf { listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0 }
    }
    val resNeedBotBlur by remember(listState) { derivedStateOf { listState.canScrollForward } }
    val resEdgeBlurEffect = remember(resListHeightPx.intValue, resTopBandPx, resBotBandPx, resNeedTopBlur, resNeedBotBlur, resDensity) {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU &&
            resListHeightPx.intValue > 2 && (resNeedTopBlur || resNeedBotBlur)
        ) {
            com.imaging.capability.ui.material.buildDualEdgeProgressiveBlurEffect(
                viewHeightPx = resListHeightPx.intValue,
                topBandPx = if (resNeedTopBlur) resTopBandPx else 0f,
                botBandPx = if (resNeedBotBlur) resBotBandPx else 0f,
                maxBlurPx = (10.5f * resDensity).coerceIn(26f, 40f),
            )
        } else null
    }
    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxSize()
            .onSizeChanged { resListHeightPx.intValue = it.height }
            .graphicsLayer { renderEffect = resEdgeBlurEffect },
        contentPadding = galleryListInsets(),
    ) {
        item("res_header") { GalleryLargeHeader(title = "结果") }
        if (doneTasks.isEmpty()) {
            item("res_empty") {
                EmptyLibrary(
                    kind = EmptyStateKind.RESULTS,
                    title = stringResource(R.string.empty_results),
                    hint = stringResource(R.string.empty_results_body),
                    modifier = Modifier.fillMaxWidth().fillParentMaxHeight(.76f).padding(horizontal = 16.dp),
                )
            }
        } else {
            item("summary") {
                Column(Modifier.fillMaxWidth().padding(start = 18.dp, end = 18.dp, top = 12.dp, bottom = 22.dp)) {
                    Text(TypeScale.formatMixedText("共 ${doneTasks.size} 项 · $sizeSummary"), style = CouiType.metricBodyM, color = colors.labelSecondary)
                    Spacer(Modifier.height(6.dp))
                    Text(TypeScale.formatMixedText("${DngPipeline.fmtBytes(totalIn)} → ${DngPipeline.fmtBytes(totalOut)}"),
                        style = CouiType.metricDisplay, color = colors.labelPrimary)
                }
            }
            val activeIdx = if (hiddenCardId != null) doneTasks.indexOfFirst { it.id == hiddenCardId } else -1
            itemsIndexed(doneTasks, key = { _, item -> item.id }, contentType = { _, _ -> "result" }) { idx, task ->
                GroupItem(
                    index = idx,
                    count = doneTasks.size,
                    isAboveDetaching = activeIdx > 0 && idx == activeIdx - 1,
                    isBelowDetaching = activeIdx >= 0 && idx == activeIdx + 1,
                    detachProgressProvider = detailOpenProgressProvider,
                    modifier = Modifier
                        .onGloballyPositioned { coords ->
                            // Capture full card bounds in root coordinates while unscaled/unhidden
                            // so detail open & close morphs expand from and land into the exact card.
                            if (hiddenCardId != task.id) {
                                val b = coords.boundsInRoot()
                                cardBoundsById[task.id] = Rect(
                                    kotlin.math.round(b.left).toInt(),
                                    kotlin.math.round(b.top).toInt(),
                                    kotlin.math.round(b.right).toInt(),
                                    kotlin.math.round(b.bottom).toInt(),
                                )
                            }
                        }
                        .graphicsLayer {
                            alpha = if (hiddenCardId == task.id) 0f else 1f
                        },
                ) {
                    ResultFileRow(
                        task,
                        onOpenDetail = { setDetail(task.id) },
                        onExport = { actions.onExportDocument(task) },
                        onShare = { shareOutput(context, task) },
                    )
                }
            }
        }
    }
}

private data class ResultMetricRow(val label: String, val value: String)

private fun parseResultMetrics(dt: TaskItem): List<ResultMetricRow> {
    val rows = ArrayList<ResultMetricRow>(6)
    val report = dt.detailReport
    // Resolution (e.g. "源 RAW 信息: 8192×6144")
    val resMatch = Regex("""(\d{3,5}×\d{3,5})""").find(report)
    if (resMatch != null) {
        rows.add(ResultMetricRow("分辨率", resMatch.groupValues[1]))
    }
    val isFp16Out = report.contains("FP16 无损 JPEG XL") || report.contains("FP16 无损 JXL")
    rows.add(ResultMetricRow("编码格式", if (isFp16Out) "RAW → FP16 无损 JPEG XL" else "RAW → JPEG XL 无损"))
    val previewBase = previewModeDisplayLabel(dt.previewModeUsed ?: dt.config.previewMode.fileTag)
    val previewVal = when {
        dt.config.previewMode == PreviewMode.REMOVE -> "已移除（不含 HDR）"
        report.contains("piGainMap") || report.contains("Gain Map:") && !report.contains("Gain Map: 无") && !report.contains("未嵌入") ->
            "$previewBase · 含 HDR"
        else -> previewBase
    }
    rows.add(ResultMetricRow("内嵌预览", previewVal))
    val noiseVal = when {
        dt.restoreDone -> "已还原原始噪点"
        report.contains("mode=1") && report.contains("profile=frame_rgb") ->
            if (dt.config.keepPrivateData) "跨机型本帧拟合去噪（可还原）" else "跨机型本帧拟合去噪"
        report.contains("mode=1") || report.contains("mode=2") ->
            if (dt.config.keepPrivateData) "可逆去噪（可还原）" else "可逆去噪"
        report.contains("仅压缩，未执行降噪") -> "仅压缩，未执行降噪"
        else -> "保留原始像素"
    }
    rows.add(ResultMetricRow("噪点处理", noiseVal))
    rows.add(ResultMetricRow("存储位置", com.imaging.capability.engine.OutputStorage.locationSummary(dt.outputPath, dt.outputUri)))
    val elapsedSec = Regex("""总耗时\s+([\d.]+)\s*s""").find(report)?.groupValues?.getOrNull(1)?.toDoubleOrNull()
        ?: if (dt.startedAt != null && dt.finishedAt != null && dt.finishedAt > dt.startedAt) {
            (dt.finishedAt - dt.startedAt) / 1000.0
        } else null
    if (elapsedSec != null && elapsedSec > 0.0) {
        rows.add(ResultMetricRow("处理耗时", String.format(Locale.US, "%.1f 秒", elapsedSec)))
    }
    return rows
}

@Composable
private fun ResultDetailDialogBody(
    dt: TaskItem,
    actions: ScreenActions,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val colors = LocalCouiColors.current
    val metrics = remember(dt) { parseResultMetrics(dt) }
    val innerCardBg = if (colors.isDark) Color(0x1CFFFFFF) else Color(0x0C000000)
    val savedBytes = dt.originalBytes - dt.outputBytes
    val deltaHeadline = when {
        savedBytes > 0 -> "${dt.sizeChangeLabel} · 节省 ${DngPipeline.fmtBytes(savedBytes)}"
        savedBytes < 0 -> "${dt.sizeChangeLabel} · 增加 ${DngPipeline.fmtBytes(-savedBytes)}"
        else -> "体积无变化"
    }
    val deltaColor = if (savedBytes > 0) colors.primary else colors.labelSecondary

    // Concentric layout with 38 dp outer dialog corner:
    // 16 dp padding + 22 dp inner cards & 44 dp action pills (radius 22 dp) = 38 dp exact!
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 20.dp, bottom = 16.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 22.dp, end = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    "转换详情",
                    style = CouiType.headlineS,
                    color = colors.labelPrimary,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    dt.input.displayName,
                    style = CouiType.bodyS,
                    color = colors.labelSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            TextAction("完成") { onDismiss() }
        }
        Spacer(Modifier.height(14.dp))
        Column(
            modifier = Modifier
                .weight(1f, fill = false)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // Hero file-size delta summary card
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(SmoothRoundedCornerShape(22.dp))
                    .background(innerCardBg)
                    .padding(horizontal = 18.dp, vertical = 16.dp),
            ) {
                Text(
                    text = TypeScale.keepUnitNonBreaking("${DngPipeline.fmtBytes(dt.originalBytes)} → ${DngPipeline.fmtBytes(dt.outputBytes)}"),
                    style = CouiType.headlineL,
                    color = colors.labelPrimary,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = TypeScale.formatMixedText(deltaHeadline),
                    style = CouiType.metricBodyM,
                    color = deltaColor,
                )
            }

            // Key numeric & format changes card
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(SmoothRoundedCornerShape(22.dp))
                    .background(innerCardBg),
            ) {
                metrics.forEachIndexed { i, row ->
                    if (i > 0) GalleryDivider()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 18.dp, vertical = 13.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = row.label,
                            style = CouiType.bodyM,
                            color = colors.labelSecondary,
                        )
                        Spacer(Modifier.width(12.dp))
                        Text(
                            text = TypeScale.keepUnitNonBreaking(row.value),
                            style = CouiType.tabularS,
                            color = colors.labelPrimary,
                            textAlign = TextAlign.End,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            TextAction("复制路径") {
                context.getSystemService(ClipboardManager::class.java)
                    ?.setPrimaryClip(ClipData.newPlainText("output_path", dt.outputPath.orEmpty()))
                if (android.os.Build.VERSION.SDK_INT < 33)
                    Toast.makeText(context, "已复制路径", Toast.LENGTH_SHORT).show()
            }
            Spacer(Modifier.weight(1f))
            CouiSecondaryButton(text = "分享", onClick = { shareOutput(context, dt) }, fullWidth = false, height = 44.dp)
            CouiPrimaryButton(text = "导出", onClick = { actions.onExportDocument(dt) }, fullWidth = false, height = 44.dp)
        }
    }
}

/**
 * Maps both the persisted display label (`previewModeUsed`) and legacy/stable config file tags
 * to one vocabulary shared with Settings. Unknown future values are shown verbatim, not guessed.
 */
internal fun previewModeDisplayLabel(fileTagOrStoredLabel: String?): String = when (fileTagOrStoredLabel) {
    "jxl", "无损 JXL 预览", "无损 JPEG XL 预览" -> "无损 JPEG XL 预览"
    "keep", "保持不变" -> "保留原始 JPEG 预览"
    "noprev", "去除预览" -> "移除内嵌预览"
    else -> fileTagOrStoredLabel?.takeIf { it.isNotBlank() } ?: "保留原始 JPEG 预览"
}

/** [TaskItem.restoreDone] records OPPO's reverse-restore step, not forward noise reduction. */
internal fun restoreResultSuffix(restoreDone: Boolean): String =
    if (restoreDone) " · 已还原原始噪点" else ""

@Composable
private fun ResultFileRow(
    t: TaskItem,
    onOpenDetail: () -> Unit,
    onExport: () -> Unit,
    onShare: () -> Unit,
) {
    val colors = LocalCouiColors.current
    // Concentric card layout: 14 dp inset + 10 dp smooth thumbnail corner = 24 dp card corner.
    Column(Modifier.fillMaxWidth().padding(start = 14.dp, end = 10.dp, top = 14.dp, bottom = 6.dp)) {
        Row(
            Modifier
                .fillMaxWidth()
                .clip(SmoothRoundedCornerShape(12.dp))
                .clickable(role = Role.Button, onClickLabel = "查看转换详情", onClick = onOpenDetail)
                .padding(end = 4.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ThumbnailBox(
                path = t.thumbCachePath ?: t.input.thumbCachePath,
                modifier = Modifier.size(52.dp).clip(SmoothRoundedCornerShape(10.dp)),
                fallbackExifPath = t.outputPath,
                fallbackExifUri = t.outputUri ?: t.input.uriString,
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(t.input.displayName, style = CouiType.headlineXs,
                    color = colors.labelPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(4.dp))
                val delta = t.sizeChangeLabel.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
                Text(TypeScale.formatMixedText("${DngPipeline.fmtBytes(t.originalBytes)} → ${DngPipeline.fmtBytes(t.outputBytes)}$delta"),
                    style = CouiType.metricBodyS, color = colors.labelSecondary)
            }
            Image(painterResource(R.drawable.ic_nav_chevron), null, modifier = Modifier.size(18.dp),
                colorFilter = ColorFilter.tint(colors.labelSecondary))
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            val rowSubtitle = buildString {
                append(previewModeDisplayLabel(t.previewModeUsed ?: t.config.previewMode.fileTag))
                if (t.detailReport.contains("FP16 无损 JPEG XL") || t.detailReport.contains("FP16 无损 JXL")) append(" · FP16")
                if (!t.restoreDone && t.detailReport.contains("仅压缩，未执行降噪")) append(" · 仅压缩未降噪")
                append(restoreResultSuffix(t.restoreDone))
            }
            Text(rowSubtitle, style = CouiType.bodyS,
                color = colors.labelSecondary, modifier = Modifier.weight(1f))
            TextAction("分享", onShare)
            TextAction("导出", onExport)
        }
    }
}

private fun shareOutput(context: Context, t: TaskItem) {
    val path = t.outputPath
    val uriStr = t.outputUri
    if (!com.imaging.capability.engine.OutputStorage.exists(context, path, uriStr)) {
        Toast.makeText(context, "找不到输出文件，请重新转换", Toast.LENGTH_SHORT).show()
        return
    }
    try {
        val uri = when {
            !uriStr.isNullOrBlank() -> Uri.parse(uriStr)
            !path.isNullOrBlank() && path.startsWith("content://") -> Uri.parse(path)
            !path.isNullOrBlank() -> FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", File(path))
            else -> return
        }
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "image/x-adobe-dng"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (e: Exception) {
        Toast.makeText(context, "分享失败，请重试", Toast.LENGTH_SHORT).show()
    }
}

// ---------------------------------------------------------------------------
// Tab 3: About — Gallery settings page with circular back button
// ---------------------------------------------------------------------------

@Composable
private fun AboutScreen(
    onBack: () -> Unit,
    transparentBackground: Boolean = false,
    edgeBlurAlphaProvider: (() -> Float)? = null,
    demoLiveRunning: Boolean,
    liveNotif: Boolean,
    onRequestNotifPermission: () -> Unit,
    onToggleDemoLive: () -> Unit,
    onShowLicenseDialog: (Rect?) -> Unit,
) {
    val context = LocalContext.current
    val colors = LocalCouiColors.current
    val topEdgeBlurH = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + 6.dp
    val licenseRowRect = remember { Rect() }

    val versionName = remember {
        try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "1.0.0"
        } catch (_: Throwable) { "1.0.0" }
    }

    val aboutListState = rememberLazyListState()
    val aboutDensity = androidx.compose.ui.platform.LocalDensity.current.density
    val useCustomAboutBlur = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU
    val aboutTopBandPx = (WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + 14.dp).value * aboutDensity
    val aboutBotBandPx = (WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 18.dp).value * aboutDensity
    val aboutListHeightPx = remember { mutableIntStateOf(0) }
    val aboutNeedTop by remember(aboutListState) {
        derivedStateOf { aboutListState.firstVisibleItemIndex > 0 || aboutListState.firstVisibleItemScrollOffset > 0 }
    }
    val aboutNeedBot by remember(aboutListState) { derivedStateOf { aboutListState.canScrollForward } }
    val aboutEdgeBlurEffect = remember(aboutListHeightPx.intValue, aboutTopBandPx, aboutBotBandPx, aboutNeedTop, aboutNeedBot, aboutDensity) {
        if (useCustomAboutBlur && aboutListHeightPx.intValue > 2 && (aboutNeedTop || aboutNeedBot)) {
            com.imaging.capability.ui.material.buildDualEdgeProgressiveBlurEffect(
                viewHeightPx = aboutListHeightPx.intValue,
                topBandPx = if (aboutNeedTop) aboutTopBandPx else 0f,
                botBandPx = if (aboutNeedBot) aboutBotBandPx else 0f,
                maxBlurPx = (10.5f * aboutDensity).coerceIn(26f, 40f),
            )
        } else null
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(if (transparentBackground) Color.Transparent else colors.backgroundWithCard),
    ) {
    LazyColumn(
        state = aboutListState,
        modifier = Modifier
            .fillMaxSize()
            .onSizeChanged { aboutListHeightPx.intValue = it.height }
            .graphicsLayer { renderEffect = aboutEdgeBlurEffect },
        contentPadding = galleryListInsets(),
    ) {
        item(key = "about_header") {
            GalleryLargeHeader(title = "关于", showBack = true, onBack = onBack)
        }

        item(key = "app_info_header") { GalleryGroupHeader(title = "应用") }
        item(key = "app_info_card") {
            GalleryGroupCard {
                GalleryRow(title = "版本", value = TypeScale.formatMixedText(versionName), valueStyle = CouiType.monoValue)
                GalleryRow(
                    title = "DNG 规范",
                    value = "1.7.1",
                    valueStyle = CouiType.monoValue,
                )
            }
        }

        item(key = "live_header") { GalleryGroupHeader(title = "实时活动") }
        item(key = "live_card") {
            GalleryGroupCard {
                GalleryRow(
                    title = "实时活动演示",
                    value = if (demoLiveRunning) "停止" else "预览",
                    valueColor = colors.primary,
                    onClick = {
                        if (!liveNotif && !demoLiveRunning) onRequestNotifPermission() else onToggleDemoLive()
                    },
                )
            }
        }

        item(key = "lic_header") { GalleryGroupHeader(title = "许可") }
        item(key = "lic_card") {
            GalleryGroupCard {
                SelectionContainer {
                    Text(
                        ADOBE_LICENSE_SENTENCE,
                        style = CouiType.proseBalanced.copy(color = colors.labelSecondary),
                        modifier = Modifier.padding(horizontal = 18.dp, vertical = 14.dp),
                    )
                }
                GalleryRow(
                    title = "开源与第三方声明",
                    showChevron = true,
                    modifier = Modifier.onGloballyPositioned { coords ->
                        val b = coords.boundsInRoot()
                        licenseRowRect.set(b.left.toInt(), b.top.toInt(), b.right.toInt(), b.bottom.toInt())
                    },
                    onClick = { onShowLicenseDialog(licenseRowRect.takeIf { !it.isEmpty }) },
                )
            }
        }
    }
    if (!useCustomAboutBlur) {
        ProgressiveEdgeBlurBand(
            isTopEdge = true,
            height = topEdgeBlurH,
            enabled = true,
            alphaProvider = {
                val base = edgeBlurAlphaProvider?.invoke() ?: 1f
                val scrollReveal = if (aboutListState.firstVisibleItemIndex > 0) {
                    1f
                } else {
                    (aboutListState.firstVisibleItemScrollOffset / (30f * aboutDensity)).coerceIn(0f, 1f)
                }
                base * scrollReveal
            },
            cleanBlur = true,
            modifier = Modifier.align(Alignment.TopCenter),
        )
    }
    }
}

@Composable
private fun LicenseNoticeDialogBody(onDismiss: () -> Unit) {
    val colors = LocalCouiColors.current
    Column(modifier = Modifier.padding(22.dp)) {
        Text("开源与第三方声明", style = CouiType.headlineS, color = colors.labelPrimary)
        Spacer(Modifier.height(10.dp))
        // weight MUST sit on a direct child of this Column (a plain Box), not inside SelectionContainer's Box.
        Box(modifier = Modifier.weight(1f, fill = false).fillMaxWidth()) {
            SelectionContainer {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                ) {
                    Text(
                        ADOBE_LICENSE_SENTENCE,
                        style = CouiType.proseBalanced.copy(color = colors.labelSecondary),
                    )
                    Spacer(Modifier.height(10.dp))
                    listOf(
                        "RAWMax 可逆去噪恢复与 JPEG XL 无损编码组件：Apache License 2.0",
                        "JPEG 无损转码与 JPEG XL 解码内核：Copyright (c) the JPEG XL Project Authors（BSD 3-Clause）",
                        "Brotli：Copyright (c) 2009, 2010, 2013-2016 by the Brotli Authors（MIT）",
                        "Highway / skcms：Copyright Google Inc.（Apache-2.0 / BSD）",
                        "OPPO RAW Max 可逆去噪查找表：基于开源可逆去噪恢复参数整理。",
                        "界面控件：在 ColorOS 设备上运行时调用系统自带的 COUI 控件，本应用不分发其源码或二进制。",
                        "无损 JPEG XL 预览遵循 DNG 1.7.1 规范：兼容的主预览与 HDR 增益图采用 JPEG 无损转码（可逐字节还原原 JPEG，不恢复有损压缩已丢弃的信息）；特殊格式自动改为无损像素编码。「移除预览」会同时移除内嵌 JPEG 与增益图。",
                        "原始噪点还原结果经过 SHA-256 逐字节校验。",
                        "各开源组件许可证全文随安装包附带。",
                    ).forEach { item ->
                        Row(modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp)) {
                            Text(
                                "•",
                                style = CouiType.prose.copy(color = colors.labelSecondary),
                                modifier = Modifier.width(14.dp),
                            )
                            Text(
                                item,
                                style = CouiType.prose.copy(color = colors.labelSecondary),
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        CouiPrimaryButton(text = "关闭", onClick = onDismiss, height = 48.dp)
    }
}

// ---------------------------------------------------------------------------
// Shared helpers
// ---------------------------------------------------------------------------

private val studioThumbCache = object : android.util.LruCache<String, android.graphics.Bitmap>(8 * 1024) {
    override fun sizeOf(key: String, value: android.graphics.Bitmap): Int =
        (value.byteCount / 1024).coerceAtLeast(1)
}

@Composable
private fun ThumbnailBox(
    path: String?,
    modifier: Modifier = Modifier,
    fallbackExifPath: String? = null,
    fallbackExifUri: String? = null,
) {
    val context = LocalContext.current
    val colors = LocalCouiColors.current
    val cacheKey = remember(path, fallbackExifPath, fallbackExifUri) {
        if (path.isNullOrBlank()) "" else if (path.contains("_v2_")) path else "$path|o"
    }
    val initialBitmap = remember(cacheKey) {
        if (cacheKey.isBlank()) null else studioThumbCache.get(cacheKey)?.takeIf { !it.isRecycled }
    }
    val bitmap by produceState<android.graphics.Bitmap?>(initialValue = initialBitmap, cacheKey) {
        if (path.isNullOrBlank()) {
            value = null
            return@produceState
        }
        val cached = studioThumbCache.get(cacheKey)
        if (cached != null && !cached.isRecycled) {
            value = cached
            return@produceState
        }
        value = withContext(Dispatchers.IO) {
            try {
                val opts = BitmapFactory.Options().apply {
                    inJustDecodeBounds = true
                }
                BitmapFactory.decodeFile(path, opts)
                val boundsW = opts.outWidth.coerceAtLeast(1)
                opts.inSampleSize = (boundsW / 256).coerceAtLeast(1)
                opts.inJustDecodeBounds = false
                opts.inPreferredConfig = android.graphics.Bitmap.Config.ARGB_8888
                opts.inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
                val decoded = BitmapFactory.decodeFile(path, opts) ?: return@withContext null
                var orient = 1
                if (!path.contains("_v2_")) {
                    // Legacy cached thumbs created before upright-baking: recover EXIF orientation from
                    // the thumb itself or its source/output DNG so existing portrait cards display upright.
                    orient = runCatching {
                        androidx.exifinterface.media.ExifInterface(path).getAttributeInt(
                            androidx.exifinterface.media.ExifInterface.TAG_ORIENTATION, 1,
                        )
                    }.getOrDefault(1)
                    if (orient !in 2..8 && !fallbackExifPath.isNullOrBlank() && File(fallbackExifPath).isFile) {
                        orient = runCatching {
                            androidx.exifinterface.media.ExifInterface(fallbackExifPath).getAttributeInt(
                                androidx.exifinterface.media.ExifInterface.TAG_ORIENTATION, 1,
                            )
                        }.getOrDefault(1)
                    }
                    if (orient !in 2..8 && !fallbackExifUri.isNullOrBlank()) {
                        orient = runCatching {
                            context.contentResolver.openInputStream(Uri.parse(fallbackExifUri))?.use { ins ->
                                androidx.exifinterface.media.ExifInterface(ins).getAttributeInt(
                                    androidx.exifinterface.media.ExifInterface.TAG_ORIENTATION, 1,
                                )
                            } ?: 1
                        }.getOrDefault(1)
                    }
                }
                val finalBmp = DngPipeline.applyExifOrientation(decoded, orient)
                if (finalBmp !== decoded) decoded.recycle()
                studioThumbCache.put(cacheKey, finalBmp)
                finalBmp
            } catch (_: Throwable) {
                null
            }
        }
    }
    val bm = bitmap
    if (bm != null) {
        Image(
            bitmap = bm.asImageBitmap(),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = modifier.background(colors.card),
        )
    } else {
        Box(modifier = modifier.background(colors.card), contentAlignment = Alignment.Center) {
            Text("RAW", style = CouiType.tag.copy(fontSize = 9.sp, lineHeight = 12.sp), color = colors.labelTertiary)
        }
    }
}

