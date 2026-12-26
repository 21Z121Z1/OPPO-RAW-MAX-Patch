package com.imaging.capability.ui.components

import android.graphics.Rect
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.imaging.capability.ui.material.CouiGlassPreset
import com.imaging.capability.ui.material.CouiGlassSpecs
import com.imaging.capability.ui.material.CouiLocalGlassLayer
import com.imaging.capability.ui.material.SmoothRoundedCornerShape
import com.imaging.capability.ui.material.buildSmoothRoundRectPath
import com.imaging.capability.ui.theme.CouiType
import com.imaging.capability.ui.theme.LocalCouiColors
import kotlin.math.roundToInt

/** Dialog vertical anchor matching ColorOS 17 center sheet vs Gallery bottom alert dialog. */
internal enum class DialogPlacement {
    CENTER,
    BOTTOM,
}

/** Predictive-back bridge between StudioRoot's SurfaceBackCallback and the active frosted dialog. */
internal class FrostedDialogBackBridge {
    var motion: SourceMotion? = null
    var grab: () -> Unit = {}
    var cancel: () -> Unit = {}
    var commit: () -> Unit = {}
}

/**
 * Coordinates seamless corner and parting physics when a grouped list card (which may have
 * flat 0 dp top and/or bottom edges touching adjacent cards) lifts into a rounded floating
 * dialog and docks back into the list:
 * - Active card: any flat resting edge smoothly rounds 0 -> corner along `smoothStep(0, 0.42, open)`
 *   so takeoff and landing stay 0 px continuous with the list slot while mid-flight and expanded
 *   states remain a symmetric G2 squircle.
 * - Adjacent cards above (`idx - 1`) & below (`idx + 1`): their exposed touching edges smoothly
 *   round `0 -> 24 dp` while parting by `±4 dp` and fading the lower hairline divider out,
 *   healing back seamlessly to flat `0 dp` as the active card lands.
 */
internal object GroupedCardMorph {
    const val GROUP_CORNER_DP = 24f
    const val NEIGHBOR_RECOIL_DP = 4f
    const val DIVIDER_INSET_DP = 18f
    const val DIVIDER_HEIGHT_DP = 0.5f
    const val RIM_STROKE_DP = 1.0f

    fun flatEdgeCornerFactor(open: Float): Float = smoothStep(0f, 0.42f, open)

    fun neighborSplitProgress(open: Float): Float = smoothStep(0f, 0.48f, open)

    /** 0 when floating open, smoothly rising to 1 as the flat docking edge condenses into a hairline divider. */
    fun rimToDividerSeamProgress(open: Float): Float = 1f - smoothStep(0.06f, 0.44f, open)

    /** Interpolated stroke width (dp): 1.0 dp optical rim -> 0.5 dp GalleryDivider hairline. */
    fun seamStrokeDp(open: Float): Float {
        val t = rimToDividerSeamProgress(open)
        return RIM_STROKE_DP + (DIVIDER_HEIGHT_DP - RIM_STROKE_DP) * t
    }

    /** Horizontal inset (px) along a flat docking edge: squircle shoulder -> 18 dp GalleryDivider padding. */
    fun seamInsetPx(edgeCornerPx: Float, density: Float, open: Float): Float {
        val t = rimToDividerSeamProgress(open)
        val dividerInsetPx = DIVIDER_INSET_DP * density
        val rimStartInsetPx = (edgeCornerPx * 0.65f).coerceAtLeast(0f)
        return rimStartInsetPx + (dividerInsetPx - rimStartInsetPx) * t
    }

    /** Top divider alpha for the card immediately below the active card (0 while morph owns the seam). */
    fun lowerNeighborDividerAlpha(open: Float, morphOwnsSeam: Boolean = true): Float =
        if (morphOwnsSeam) 0f else (1f - smoothStep(0f, 0.24f, open))

    fun neighborExposedCornerDp(open: Float): Float = GROUP_CORNER_DP * neighborSplitProgress(open)

    fun neighborRecoilDp(open: Float, isAbove: Boolean): Float {
        val mag = NEIGHBOR_RECOIL_DP * neighborSplitProgress(open)
        return if (isAbove) -mag else mag
    }

    fun activeTopCornerPx(baseCornerPx: Float, open: Float, originTopFlat: Boolean): Float =
        if (originTopFlat) baseCornerPx * flatEdgeCornerFactor(open) else baseCornerPx

    fun activeBottomCornerPx(baseCornerPx: Float, open: Float, originBottomFlat: Boolean): Float =
        if (originBottomFlat) baseCornerPx * flatEdgeCornerFactor(open) else baseCornerPx
}

/** Descriptor for any same-window frosted morph dialog (confirm, detail report, license notice). */
internal data class FrostedDialogSpec(
    val id: Long,
    val originRect: Rect?,
    val originRectProvider: (() -> Rect?)? = null,
    val originCornerDp: Float? = null,
    val originTopFlat: Boolean = false,
    val originBottomFlat: Boolean = false,
    val originCardColor: Color? = null,
    val placement: DialogPlacement = DialogPlacement.CENTER,
    val cornerRadiusDp: Float = 38f,
    val maxWidthDp: Float = 360f,
    val maxHeightFraction: Float = 0.78f,
    val dismissOnOutsideTap: Boolean = true,
    val onSourceHiddenChanged: ((Boolean) -> Unit)? = null,
    val onClosedCallback: (() -> Unit)? = null,
    val sourcePreviewContent: (@Composable () -> Unit)? = null,
    val content: @Composable (dismiss: () -> Unit) -> Unit,
)

/** Unscaled ColorOS 17 smooth squircle outline clip matching [SurfaceFrame] during dialog morph flight. */
private class DialogCardClip(
    val frame: SurfaceFrame,
    val scale: Float,
    val originTopFlat: Boolean = false,
    val originBottomFlat: Boolean = false,
) : Shape {
    override fun createOutline(
        size: Size,
        layoutDirection: LayoutDirection,
        density: Density,
    ): Outline {
        val x = (size.width - frame.width / scale) / 2f
        val y = (size.height - frame.height / scale) / 2f
        val topR = GroupedCardMorph.activeTopCornerPx(frame.corner, frame.open, originTopFlat) / scale
        val botR = GroupedCardMorph.activeBottomCornerPx(frame.corner, frame.open, originBottomFlat) / scale
        val p = Path()
        buildSmoothRoundRectPath(
            out = p,
            left = x,
            top = y,
            right = size.width - x,
            bottom = size.height - y,
            topLeft = topR,
            topRight = topR,
            bottomRight = botR,
            bottomLeft = botR,
        )
        return Outline.Generic(p)
    }
}

/**
 * Same-window ColorOS 17 local frosted-glass morph dialog powered by [SourceMotion] +
 * [CouiLocalGlassLayer]:
 * - Keeps the underlying page crisp behind COUI's authentic `dimAmount` mask (0.20 light / 0.60 dark).
 * - Samples ONLY the cropped live region behind the morphing dialog card from [backdropLayer],
 *   applying hardware blur + COUI 17 AGSL (`Overlay` in dark / `ColorDodge` in light + ±0.005 dither)
 *   strictly inside the smooth squircle card contour.
 * - Supports outside-tap dismiss, predictive back gesture tracking/cancel/commit, and zero
 *   Compose recompositions during animation frames (all frame reads stay in draw/graphicsLayer).
 */
@Composable
internal fun FrostedMorphDialogOverlay(
    spec: FrostedDialogSpec,
    backBridge: FrostedDialogBackBridge,
    backdropLayer: GraphicsLayer? = null,
    backdropBaseColor: Color? = null,
    backdropScaleProvider: (() -> Float)? = null,
    backdropBlurProgressProvider: (() -> Float)? = null,
    onOpenProgress: (Float) -> Unit,
    onBlurProgress: (Float) -> Unit = {},
    onClosed: () -> Unit,
) {
    val colors = LocalCouiColors.current
    val hapticView = LocalView.current
    val density = LocalDensity.current.density
    val navBottomPx = with(LocalDensity.current) {
        WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding().toPx()
    }

    val latestClosed by rememberUpdatedState(onClosed)
    val latestOnOpenProgress by rememberUpdatedState(onOpenProgress)
    val latestOnBlurProgress by rememberUpdatedState(onBlurProgress)
    val latestSourceHidden by rememberUpdatedState(spec.onSourceHiddenChanged)

    val hostBounds = remember(spec.id) { Rect() }
    val contentSize = remember(spec.id) { IntArray(2) }
    val targetRect = remember(spec.id) { Rect() }
    val frame = remember(spec.id) { mutableStateOf<SurfaceFrame?>(null) }
    val closing = remember(spec.id) { mutableStateOf(false) }
    val launched = remember(spec.id) { mutableStateOf(false) }
    val sourceHiddenState = remember(spec.id) { mutableStateOf(false) }

    fun cardCornerPx(): Float = spec.cornerRadiusDp * density

    fun expandedFrame(): SurfaceFrame = SurfaceFrame.of(targetRect, cardCornerPx(), 1f)

    fun resolveOriginRect(): Rect? {
        val live = spec.originRectProvider?.invoke()?.takeIf { !it.isEmpty }
        return live ?: spec.originRect?.takeIf { !it.isEmpty }
    }

    fun sourceFrame(): SurfaceFrame {
        if (spec.placement == DialogPlacement.BOTTOM) {
            // ColorOS 17 bottom alert dialog (matches Gallery delete dialog): rises softly from
            // bottom-center with subtle scale instead of flying down from top-screen buttons.
            val tw = targetRect.width().toFloat().coerceAtLeast(92f * density)
            val th = targetRect.height().toFloat().coerceAtLeast(48f * density)
            val cx = targetRect.exactCenterX()
            val cy = targetRect.exactCenterY() + 28f * density
            return SurfaceFrame(cx, cy, tw * 0.90f, th * 0.90f, cardCornerPx() * 0.92f, 0f)
        }
        val origin = resolveOriginRect()
        if (origin != null && !origin.isEmpty && !hostBounds.isEmpty && Rect.intersects(origin, hostBounds)) {
            val w = origin.width().coerceAtLeast((36f * density).roundToInt())
            val h = origin.height().coerceAtLeast((36f * density).roundToInt())
            val cx = origin.exactCenterX()
            val cy = origin.exactCenterY()
            val r = spec.originCornerDp?.let { (it * density).coerceAtMost(minOf(w, h) * 0.5f) }
                ?: (minOf(w, h) * 0.5f)
            return SurfaceFrame(cx, cy, w.toFloat(), h.toFloat(), r, 0f)
        }
        // Fallback: emerge cleanly from a compact centered pill when no trigger rect was supplied.
        val cx = if (!hostBounds.isEmpty) hostBounds.exactCenterX() else targetRect.exactCenterX()
        val cy = if (!hostBounds.isEmpty) hostBounds.exactCenterY() else targetRect.exactCenterY()
        val pw = (92f * density).coerceAtMost(targetRect.width().toFloat().coerceAtLeast(92f))
        val ph = (44f * density).coerceAtMost(targetRect.height().toFloat().coerceAtLeast(44f))
        return SurfaceFrame(cx, cy, pw, ph, ph * 0.5f, 0f)
    }

    fun updateSourceHidden(hidden: Boolean) {
        if (sourceHiddenState.value != hidden) {
            sourceHiddenState.value = hidden
            latestSourceHidden?.invoke(hidden)
        }
    }

    val motion = remember(spec.id) {
        SourceMotion(
            render = { f ->
                frame.value = f
                latestOnOpenProgress(f.open)
                latestOnBlurProgress(f.blur)
                // Keep the underlying list card hidden throughout the entire open/close flight;
                // it is revealed atomically inside settled(false) on the exact same Compose
                // snapshot transaction that unmounts this overlay -> ZERO 1-frame exit flash!
                if (spec.originCardColor != null && !sourceHiddenState.value && f.open > 0.001f) {
                    updateSourceHidden(true)
                }
                androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
            },
            settled = { open ->
                if (!open) {
                    updateSourceHidden(false)
                    latestClosed()
                }
            },
            onLandingImpact = { intensity -> performLandingHaptic(hapticView, intensity) },
        ).apply { this.density = density }
    }

    fun dismiss() {
        if (closing.value) return
        closing.value = true
        if (targetRect.isEmpty) {
            updateSourceHidden(false)
            latestOnOpenProgress(0f)
            latestOnBlurProgress(0f)
            latestClosed()
        } else {
            motion.settle(sourceFrame())
        }
    }

    fun reopenIfClosing(): Boolean {
        if (!closing.value || targetRect.isEmpty) return false
        closing.value = false
        motion.settle(expandedFrame())
        return true
    }

    DisposableEffect(motion) {
        backBridge.motion = motion
        backBridge.grab = { if (!closing.value) motion.grab() }
        backBridge.cancel = { if (!closing.value && !targetRect.isEmpty) motion.settle(expandedFrame()) }
        backBridge.commit = { dismiss() }
        onDispose {
            motion.stop()
            updateSourceHidden(false)
            backBridge.motion = null
            backBridge.grab = {}
            backBridge.cancel = {}
            backBridge.commit = {}
            latestOnOpenProgress(0f)
            latestOnBlurProgress(0f)
        }
    }

    fun syncLayoutAndStart() {
        val hw = hostBounds.width()
        val hh = hostBounds.height()
        val cw = contentSize[0]
        val ch = contentSize[1]
        if (hw <= 0 || hh <= 0 || cw <= 0 || ch <= 0) return
        val left = (hw - cw) / 2
        val top = if (spec.placement == DialogPlacement.BOTTOM) {
            val bottomMargin = navBottomPx.roundToInt() + (12f * density).roundToInt()
            (hh - bottomMargin - ch).coerceAtLeast((16f * density).roundToInt())
        } else {
            (hh - ch) / 2
        }
        val changed = targetRect.left != left || targetRect.top != top || targetRect.width() != cw || targetRect.height() != ch
        targetRect.set(left, top, left + cw, top + ch)
        motion.viewportPortrait = hh >= hw
        if (!launched.value) {
            launched.value = true
            motion.snap(sourceFrame())
            motion.settle(expandedFrame())
        } else if (changed && !closing.value && !motion.running) {
            motion.snap(expandedFrame())
        }
    }

    val dialogGlassSpec = remember(colors.isDark) {
        CouiGlassSpecs.forPreset(CouiGlassPreset.DIALOG, colors.isDark)
    }
    val scrimColor = remember(dialogGlassSpec) { Color(dialogGlassSpec.dimArgb) }
    val effectiveBaseBg = backdropBaseColor ?: colors.backgroundWithCard
    val isBottom = spec.placement == DialogPlacement.BOTTOM

    Box(
        modifier = Modifier
            .fillMaxSize()
            .onSizeChanged { sz ->
                hostBounds.set(0, 0, sz.width, sz.height)
                syncLayoutAndStart()
            },
        contentAlignment = if (isBottom) Alignment.BottomCenter else Alignment.Center,
    ) {
        // Authentic COUI 17 window dim veil over crisp underlying page:
        // - While opening / open: tapping outside immediately interrupts and morph-closes.
        // - While closing: tapping the shrinking card (or its origin card rect) smoothly reverses
        //   back into the expanded state (100% bidirectionally interruptible!).
        Box(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer { alpha = frame.value?.blur ?: 0f }
                .background(scrimColor)
                .pointerInput(spec.id, spec.dismissOnOutsideTap) {
                    detectTapGestures { offset ->
                        if (closing.value) {
                            val liveRect = frame.value?.rect()
                            val origRect = resolveOriginRect()
                            val x = offset.x.roundToInt()
                            val y = offset.y.roundToInt()
                            if ((liveRect != null && liveRect.contains(x, y)) ||
                                (origRect != null && origRect.contains(x, y))
                            ) {
                                reopenIfClosing()
                            }
                        } else if (spec.dismissOnOutsideTap) {
                            dismiss()
                        }
                    }
                },
        )

        // Authentic COUI 17 local frosted glass (cropped live blur + AGSL Overlay/ColorDodge +
        // ±0.005 dither + smooth squircle contour + unscaled top-lit glass rim that fades
        // smoothly in/out when morphing from a flat list card).
        CouiLocalGlassLayer(
            backdropLayer = backdropLayer,
            backdropBaseColor = effectiveBaseBg,
            frameProvider = { frame.value },
            preset = CouiGlassPreset.DIALOG,
            dark = colors.isDark,
            sourceSolidColor = spec.originCardColor,
            originTopFlat = spec.originTopFlat,
            originBottomFlat = spec.originBottomFlat,
            seamDividerColor = if (spec.originTopFlat || spec.originBottomFlat) colors.divider else null,
            backdropScaleProvider = backdropScaleProvider,
            backdropBlurProgressProvider = backdropBlurProgressProvider,
            fadeRimWithOpen = spec.originCardColor != null,
            keepShadowDuringMorph = true,
            modifier = Modifier.fillMaxSize(),
        )

        // When morphing from a list card (Result -> Detail), crossfade the original card content
        // inside the exact same morphing silhouette so opening lifts smoothly out of the card and
        // closing gradually reveals the original card content before landing (zero blank box pop).
        val srcPreview = spec.sourcePreviewContent
        val originSnapshot = remember(spec.id) { resolveOriginRect() }
        if (srcPreview != null && originSnapshot != null && !originSnapshot.isEmpty) {
            val origWdp = with(LocalDensity.current) { originSnapshot.width().toDp() }
            val origHdp = with(LocalDensity.current) { originSnapshot.height().toDp() }
            Box(
                modifier = Modifier
                    .width(origWdp)
                    .height(origHdp)
                    .graphicsLayer {
                        val f = frame.value
                        if (f == null || targetRect.isEmpty) {
                            alpha = 0f
                            return@graphicsLayer
                        }
                        val srcAlpha = 1f - smoothStep(0.03f, 0.30f, f.open)
                        if (srcAlpha <= 0.004f) {
                            alpha = 0f
                            return@graphicsLayer
                        }
                        val s = f.contentScale(size.width, size.height)
                        // Box is centered in parent Box (hostBounds.exactCenterX/Y).
                        translationX = f.cx - hostBounds.exactCenterX()
                        translationY = f.cy - hostBounds.exactCenterY()
                        scaleX = s
                        scaleY = s
                        alpha = srcAlpha
                        shape = DialogCardClip(f, s, spec.originTopFlat, spec.originBottomFlat)
                        clip = true
                    },
            ) {
                srcPreview()
            }
        }

        // Fixed-layout dialog content clipped & transformed to match the live morphing glass card.
        val screenH = LocalConfiguration.current.screenHeightDp
        val maxH = (screenH * spec.maxHeightFraction).dp.coerceAtLeast(240.dp)
        val navBottomDp = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
        val containerPadding = if (isBottom) {
            Modifier.padding(start = 12.dp, end = 12.dp, bottom = navBottomDp + 12.dp)
        } else {
            Modifier.padding(horizontal = 20.dp)
        }
        Box(
            modifier = containerPadding
                .fillMaxWidth()
                .widthIn(max = spec.maxWidthDp.dp)
                .heightIn(max = maxH)
                .onSizeChanged { sz ->
                    if (sz.width > 0 && sz.height > 0) {
                        contentSize[0] = sz.width
                        contentSize[1] = sz.height
                        syncLayoutAndStart()
                    }
                }
                .graphicsLayer {
                    val f = frame.value
                    if (f == null || targetRect.isEmpty) {
                        alpha = 0f
                        return@graphicsLayer
                    }
                    val s = f.contentScale(size.width, size.height)
                    translationX = f.cx - targetRect.exactCenterX()
                    translationY = f.cy - targetRect.exactCenterY()
                    scaleX = s
                    scaleY = s
                    alpha = f.contentAlpha
                    shape = DialogCardClip(f, s, spec.originTopFlat, spec.originBottomFlat)
                    clip = true
                }
                .pointerInput(Unit) {
                    // Tapping the shrinking card mid-close reverses back to open; while open,
                    // absorb taps inside the card so they don't fall through to the dismiss scrim.
                    detectTapGestures {
                        if (closing.value) reopenIfClosing()
                    }
                },
        ) {
            spec.content(::dismiss)
        }
    }
}

/**
 * ColorOS 17 Gallery-aligned bottom confirmation dialog body (matches `com.coloros.gallery3d`
 * delete alert dialog 1:1):
 * - Centered bold title, muted body copy
 * - Equal-width 48 dp concentric neutral translucent pill buttons (radius 24 dp + 14 dp inset = 38 dp outer)
 * - Destructive action uses COUI error text color (`#FF6C61` dark / `#EA3447` light) on the same
 *   translucent neutral pill surface rather than a solid red block.
 */
@Composable
internal fun FrostedConfirmDialogBody(
    title: String,
    message: String,
    positiveText: String,
    negativeText: String,
    destructive: Boolean = false,
    onDismiss: () -> Unit,
    onPositive: () -> Unit,
) {
    val colors = LocalCouiColors.current
    val pillBg = if (colors.isDark) Color(0x24FFFFFF) else Color(0x12000000)
    val positiveTextColor = if (destructive) {
        if (colors.isDark) Color(0xFFFF6C61) else Color(0xFFEA3447)
    } else {
        colors.primary
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 24.dp, bottom = 14.dp),
    ) {
        Text(
            text = title,
            style = CouiType.headlineS,
            color = colors.labelPrimary,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp),
        )
        if (message.isNotBlank()) {
            Spacer(Modifier.height(10.dp))
            Text(
                text = message,
                style = CouiType.dialogBody,
                color = colors.labelSecondary,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp),
            )
        }
        Spacer(Modifier.height(22.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .clip(SmoothRoundedCornerShape(24.dp))
                    .background(pillBg)
                    .couiPress(onClick = onDismiss),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = negativeText,
                    style = CouiType.buttonMedium,
                    color = colors.labelPrimary,
                    maxLines = 1,
                )
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .clip(SmoothRoundedCornerShape(24.dp))
                    .background(pillBg)
                    .couiPress(onClick = {
                        onPositive()
                        onDismiss()
                    }),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = positiveText,
                    style = CouiType.buttonMedium,
                    color = positiveTextColor,
                    maxLines = 1,
                )
            }
        }
    }
}
