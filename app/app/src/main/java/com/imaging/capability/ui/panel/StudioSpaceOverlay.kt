package com.imaging.capability.ui.panel

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator
import android.widget.CompoundButton
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import com.imaging.capability.ui.components.LiquidMetaballBridgeView
import com.imaging.capability.ui.components.LiquidMetaballGeometry
import com.imaging.capability.ui.components.ProgressiveBlurStripView
import com.imaging.capability.ui.components.SourceHandoff
import com.imaging.capability.ui.components.SourceMotion
import com.imaging.capability.ui.components.SurfaceFrame
import com.imaging.capability.ui.components.BackdropBlurView
import com.imaging.capability.ui.components.BackdropBlurSnapshot
import com.imaging.capability.ui.components.performLandingHaptic
import com.imaging.capability.ui.components.smoothStep
import com.imaging.capability.ui.material.MaterialRecipes
import com.imaging.capability.ui.material.MaterialSurfaceContainer
import com.imaging.capability.ui.material.ModalSurface
import com.imaging.capability.ui.material.applyModalRecipe
import com.imaging.capability.ui.theme.CouiFonts
import com.imaging.capability.ui.theme.TypeScale
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Build
import android.widget.AdapterView
import android.widget.PopupWindow
import android.graphics.PointF
import kotlin.math.abs
import android.widget.Switch
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.imaging.capability.R
import com.imaging.capability.data.PreviewMode
import com.imaging.capability.data.ProcessConfig
import com.imaging.capability.ui.coui.CouiBridge
import com.imaging.capability.ui.material.ColorOSMaterial
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure same-window gallery picker contract shared by StudioRoot and JVM regression tests.
 *
 * The overlay owns pixels and spring motion; these rules pin who owns exits and reopen requests
 * while that motion is in flight. A second Back during a closing morph belongs to the gallery
 * window and is swallowed. The real "+" may reverse a closing morph only before a result has
 * been delivered; after delivery the collapse is one-way and lands on the restored "+".
 */
internal enum class GalleryWindowPhase { CLOSED, OPEN, CLOSING }

internal data class GalleryWindowState(
    val phase: GalleryWindowPhase = GalleryWindowPhase.CLOSED,
    val delivered: Boolean = false,
) {
    val isVisible: Boolean get() = phase != GalleryWindowPhase.CLOSED
    val isClosing: Boolean get() = phase == GalleryWindowPhase.CLOSING

    /** True while the gallery owns Back (open or any part of the closing morph). */
    val handlesBack: Boolean get() = isVisible

    /** "+" / external open: reverse a closing morph only when nothing was delivered. */
    fun onOpen(): GalleryWindowState = when {
        phase == GalleryWindowPhase.CLOSED -> GalleryWindowState(GalleryWindowPhase.OPEN, delivered = false)
        phase == GalleryWindowPhase.OPEN -> this
        delivered -> this
        else -> copy(phase = GalleryWindowPhase.OPEN)
    }

    /** First Back starts closing; a repeated Back while closing is swallowed without state change. */
    fun onBack(): GalleryWindowState =
        if (phase == GalleryWindowPhase.OPEN) copy(phase = GalleryWindowPhase.CLOSING) else this

    fun canReopenFromPlus(): Boolean = phase == GalleryWindowPhase.CLOSING && !delivered

    /** Bottom "+" during the closing morph: reverse only before delivery. */
    fun onPlusTapped(): GalleryWindowState =
        if (canReopenFromPlus()) copy(phase = GalleryWindowPhase.OPEN) else this

    /** A picker result seals the closing morph so it cannot be reversed. */
    fun onDelivered(): GalleryWindowState =
        if (phase == GalleryWindowPhase.CLOSED) this
        else copy(phase = GalleryWindowPhase.CLOSING, delivered = true)

    /** Landing after the collapse returns to the resting state for the next launch. */
    fun onClosed(): GalleryWindowState = GalleryWindowState()
}

/**
 * Expandable "ColorOS Space" floating panel (Settings space / Add space).
 * - Seamlessly morphs from the trigger circle's exact screen rect into a floating rounded card
 *   using container clipping + corner radius interpolation (child views never relayout mid-flight).
 * - Real-time native frosted background blur + dim scrim behind the panel; floating bottom bar stays above.
 * - Uses real COUI switches and chips via [CouiBridge] (Compose / Switch fallback on non-ColorOS).
 */
@SuppressLint("ViewConstructor")
class StudioSpaceOverlay(
    context: Context,
    private val bridge: CouiBridge.Bridge?,
) : FrameLayout(context) {

    companion object {
        const val MODE_NONE = 0
        const val MODE_SETTINGS = 1
        const val MODE_ADD = 2
        const val MODE_PICKER_MENU = 3

        const val PICKER_IMAGES = 0
        const val PICKER_DNG = 1
        const val PICKER_SAF = 2
    }

    var bottomBarReservedPx: Int = 0
    var bottomBarHeightPx: Int = 0
    var statusBarPx: Int = 0

    /** Given mode, returns screen-coordinate rect of the trigger circle. */
    var originRectProvider: ((Int) -> Rect?)? = null

    /** Screen-coordinate rect of the center bottom-bar capsule for viscous metaball bridging. */
    var centerCapsuleRectProvider: (() -> Rect?)? = null

    /** Live open progress [0..1] for tracking resting geometry guards in StudioRoot. */
    var onOpenProgressChanged: ((Float) -> Unit)? = null

    /** Live optical blur & scrim progress [0..1] synchronized with predictive-back drag & interrupts. */
    var onBlurProgressChanged: ((Float) -> Unit)? = null

    /** Live morph frame published to StudioRoot's CouiLocalGlassLayer (API 31+ local AGSL glass). */
    internal var onFrameChanged: ((SurfaceFrame?) -> Unit)? = null

    /** When true, StudioRoot renders the local COUI 17 AGSL glass behind this overlay. */
    var externalLocalGlassActive: Boolean = false
    /** When true, uses binary {0, 1} native source visibility to avoid fractional-alpha Oplus blur distortion. */
    var binaryNativeSourceHandoff: Boolean = false
    var sourceIconTintProvider: (() -> Int)? = null

    /** Given mode, returns the live trigger view (bottom-bar accessory) so it can be hidden once the card is fully open. */
    var sourceViewProvider: ((Int) -> View?)? = null
    var onCloseRequested: () -> Unit = {}
    /** Invoked when the shrinking (closing) card is tapped on its source-trigger spot: reverse to open. */
    var onInterruptReopenRequested: ((Int) -> Unit)? = null
    /**
     * True from startClose() until the close (or interrupted reopen) path settles. Letting Compose
     * keep its back callback alive for this window prevents a second, quick back press from
     * falling through to MainActivity and finishing the app while the panel is still shrinking.
     */
    var onClosingChanged: ((Boolean) -> Unit)? = null
    var onConfigTransform: ((ProcessConfig) -> ProcessConfig) -> Unit = { _ -> }
    var onPickerRequested: (kind: Int, sourceView: View) -> Unit = { _, _ -> }
    var onOpenLiveSettings: () -> Unit = {}
    var onRequestNotifPermission: () -> Unit = {}
    var onToggleDemoLive: () -> Unit = {}

    private var isDark = computeIsDark()
    private var primaryColor = 0
    private var labelPrimary = 0
    private var labelSecondary = 0
    private var panelStrokeColor = Color.TRANSPARENT
    private var groupCardColor = 0
    private var dividerColor = 0
    private var chevronTint = 0

    private fun computeIsDark(): Boolean =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    

    private fun refreshThemeColors() {
        isDark = computeIsDark()
        fun tc(attr: String, fallback: Int) = bridge?.themeColor(attr, isDark, fallback) ?: fallback
        primaryColor = tc("couiColorPrimary", if (isDark) 0xFF1A8CFF.toInt() else 0xFF0080FF.toInt())
        labelPrimary = tc("couiColorLabelPrimary", if (isDark) 0xF2FFFFFF.toInt() else 0xE6000000.toInt())
        labelSecondary = tc("couiColorLabelSecondary", if (isDark) 0xA6FFFFFF.toInt() else 0x8A000000.toInt())
        // Translucent COUI card surface over calibrated COUI 17 local frosted glass.
        groupCardColor = if (isDark) 0x22FFFFFF else 0xD8FFFFFF.toInt()
        dividerColor = if (isDark) 0x1FFFFFFF else 0x14000000
        chevronTint = if (isDark) 0x85FFFFFF.toInt() else 0x66000000
    }
    /** Real source trigger alpha (0..1) for the current morph frame, consumed by CouiLocalGlassLayer. */
    var sourceLandingAlpha: Float = 1f
        private set

    private val panelCard = FrameLayout(context)
    private val panelContent = FrameLayout(context)
    private val panelFrostView = BackdropBlurView(context).apply {
        inversePin = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val metaballBridgeView = LiquidMetaballBridgeView(context)
    private val panelGlassView = FrostedPanelSurfaceView(context)
    private val sourceAdhesionView = SourceIconAdhesionView(context)
    private val scrimView = View(context)
    private val capsuleScratch = RectF()
    private val endcapScratch = FloatArray(3)
    private val tmpHostLoc = IntArray(2)
    private val cachedOriginLocal = Rect()
    private val cachedCapsuleLocal = RectF()
    private var hasCachedCapsule = false
    private var anchorGeometryValid = false
    private var mode = MODE_NONE
    private var closing = false
    private val targetRect = Rect()
    private val clipBoundsPx = Rect()
    private var clipRadius = 0f
    private var bodyScrollView: ScrollView? = null
    private var lastConfig: ProcessConfig? = null
    private var showRestoreOptions: ((Boolean) -> Unit)? = null
    private var showPreviewOptions: ((PreviewMode) -> Unit)? = null
    private var fullLibraryAccess = false
    private var lastLivePromoted = false
    private var lastLiveNotif = false
    private var lastDemoRunning = false
    private var scrimDownX = 0f
    private var scrimDownY = 0f
    private var source: View? = null
    private var needsBody = true
    private var headerHeight = 0
    private var cachedContentHeight = 0
    private var staleBoundsAfterConfig = false
    private var pendingFreshOpenPreDraw: android.view.ViewTreeObserver.OnPreDrawListener? = null
    private val smoothClipPath = Path()
    private val motion = SourceMotion(
        render = ::renderFrame,
        settled = ::onSettled,
        onLandingImpact = { intensity -> performLandingHaptic(panelCard, intensity) },
    ).apply { density = resources.displayMetrics.density }
    private val outline = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !clipBoundsPx.isEmpty) {
                ColorOSMaterial.buildAndroidSmoothRoundRectPath(
                    smoothClipPath,
                    clipBoundsPx.left.toFloat(),
                    clipBoundsPx.top.toFloat(),
                    clipBoundsPx.right.toFloat(),
                    clipBoundsPx.bottom.toFloat(),
                    clipRadius,
                )
                outline.setPath(smoothClipPath)
            } else {
                outline.setRoundRect(clipBoundsPx, clipRadius)
            }
        }
    }

    private fun cancelPendingFreshOpen() {
        val listener = pendingFreshOpenPreDraw ?: return
        pendingFreshOpenPreDraw = null
        if (viewTreeObserver.isAlive) {
            viewTreeObserver.removeOnPreDrawListener(listener)
        }
    }

    init {
        visibility = GONE
        clipChildren = false
        addView(scrimView, LayoutParams(-1, -1))
        addView(metaballBridgeView, LayoutParams(-1, -1))
        addView(panelGlassView, LayoutParams(-1, -1))
        addView(panelFrostView)
        panelCard.addView(panelContent, LayoutParams(-1, -1))
        panelCard.isClickable = true
        addView(panelCard)
        addView(sourceAdhesionView, LayoutParams(-1, -1))
        for (layer in arrayOf(panelFrostView, panelCard)) {
            layer.clipToOutline = true
            layer.outlineProvider = outline
        }
        scrimView.setOnClickListener { onCloseRequested() }
        scrimView.setOnTouchListener { _, ev ->
            if (!closing) return@setOnTouchListener false
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    scrimDownX = ev.x
                    scrimDownY = ev.y
                }
                MotionEvent.ACTION_UP -> {
                    if (mode != MODE_NONE) {
                        val dest = computeOriginLocal(mode)
                        if (dest.contains(scrimDownX.roundToInt(), scrimDownY.roundToInt())) {
                            onInterruptReopenRequested?.invoke(mode)
                        }
                    }
                }
            }
            true
        }
        refreshThemeColors()
    }

    /**
     * Unscaled, resolution-independent frosted acrylic card surface drawn directly at the live
     * [SurfaceFrame] outline:
     * - Smoothly interpolates fill from the exact source button color (frosted settings circle or
     *   solid white "+" circle) into the ColorOS translucent acrylic card surface.
     * - Renders a razor-sharp 1 dp top-lit specular glass rim & soft ambient elevation shadow at
     *   every scale (never distorted by contentScale).
     */
    private class FrostedPanelSurfaceView(context: Context) : View(context) {
        private val rect = RectF()
        private var cornerPx = 0f
        private var surfaceAlpha = 0f
        private var open = 0f
        private var dark = false
        private var isWhiteSource = false

        private val shadowDrawer = com.imaging.capability.ui.material.SdfDropShadowDrawer()
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val fillMatrix = android.graphics.Matrix()
        private val rimMatrix = android.graphics.Matrix()
        private var cachedFillShader: LinearGradient? = null
        private var cachedFillTop = 0
        private var cachedFillBot = 0
        private var cachedRimShader: LinearGradient? = null
        private var cachedRimDark: Boolean? = null

        init {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            isClickable = false
            isFocusable = false
        }

        fun update(f: SurfaceFrame, isDark: Boolean, whiteSource: Boolean) {
            val s = SourceHandoff.morphShellScale(f)
            val hw = f.width * 0.5f * s
            val hh = f.height * 0.5f * s
            rect.set(f.cx - hw, f.cy - hh, f.cx + hw, f.cy + hh)
            cornerPx = (f.corner * s).coerceIn(0f, min(hw, hh).coerceAtLeast(0f))
            surfaceAlpha = if (f.open <= 0.001f) 0f else 1f
            open = f.open
            dark = isDark
            isWhiteSource = whiteSource
            if (surfaceAlpha <= 0.001f) {
                if (visibility != INVISIBLE) visibility = INVISIBLE
            } else {
                if (visibility != VISIBLE) visibility = VISIBLE
                invalidate()
            }
        }

        fun clear() {
            surfaceAlpha = 0f
            if (visibility != INVISIBLE) visibility = INVISIBLE
        }

        override fun onDraw(canvas: Canvas) {
            if (surfaceAlpha <= 0.001f || rect.width() <= 1f || rect.height() <= 1f) return
            val d = resources.displayMetrics.density
            val morphBlend = smoothStep(0.02f, 0.34f, open)
            val rectH = rect.height().coerceAtLeast(1f)

            // Zero-banding GPU analytical SDF top-lit downward Gaussian drop shadow (light mode
            // only — expanded dark cards do NOT cast a bright caustic glow).
            val shadowStrength = smoothStep(0.04f, 0.50f, open)
            if (!dark && shadowStrength > 0.01f) {
                shadowDrawer.draw(
                    canvas = canvas,
                    left = rect.left,
                    top = rect.top,
                    right = rect.right,
                    bottom = rect.bottom,
                    cornerRadius = cornerPx,
                    sigmaPx = 8.0f * d,
                    offsetYPx = com.imaging.capability.ui.material.SdfDropShadowDrawer.LIGHT_OFFSET_Y_DP * d,
                    alpha = com.imaging.capability.ui.material.SdfDropShadowDrawer.LIGHT_SHADOW_ALPHA * shadowStrength,
                    cutoutInterior = true,
                    shadowColor = com.imaging.capability.ui.material.SdfDropShadowDrawer.LIGHT_SHADOW_COLOR,
                )
            }

            // Source button surface color -> translucent frosted acrylic glass gradient.
            // Uses a normalized [0..1] vertical LinearGradient mapped via setLocalMatrix() so
            // predictive-back dragging and settled frames allocate ZERO shaders.
            val srcTop = when {
                isWhiteSource -> Color.WHITE
                dark -> 0xD42A2C32.toInt()
                else -> 0xEBF6F7FA.toInt()
            }
            val srcBot = when {
                isWhiteSource -> Color.WHITE
                dark -> 0xCC212328.toInt()
                else -> 0xE2EEF0F5.toInt()
            }
            val cardTop = if (dark) 0xBD1B1D23.toInt() else 0xD8FAFBFD.toInt()
            val cardBot = if (dark) 0xCD13151A.toInt() else 0xE4F1F3F7.toInt()
            val topCol = blendArgb(srcTop, cardTop, morphBlend)
            val botCol = blendArgb(srcBot, cardBot, morphBlend)
            val fillShader = if (cachedFillShader != null && cachedFillTop == topCol && cachedFillBot == botCol) {
                cachedFillShader!!
            } else {
                LinearGradient(0f, 0f, 0f, 1f, topCol, botCol, Shader.TileMode.CLAMP).also {
                    cachedFillShader = it
                    cachedFillTop = topCol
                    cachedFillBot = botCol
                }
            }
            fillMatrix.setScale(1f, rectH)
            fillMatrix.postTranslate(0f, rect.top)
            fillShader.setLocalMatrix(fillMatrix)
            fillPaint.shader = fillShader
            canvas.drawRoundRect(rect, cornerPx, cornerPx, fillPaint)

            // Crisp unscaled 1 dp ColorOS "凝光" top-lit glass rim (1 cached shader per theme).
            val rimW = 1.0f * d
            val inset = rimW * 0.5f
            val rimShader = if (cachedRimShader != null && cachedRimDark == dark) {
                cachedRimShader!!
            } else {
                val rimTop = if (dark) 0x42FFFFFF else 0xEBFFFFFF.toInt()
                val rimMid = if (dark) 0x1AFFFFFF else 0x52FFFFFF
                val rimBot = if (dark) 0x14FFFFFF else 0x22000000
                LinearGradient(
                    0f, 0f, 0f, 1f,
                    intArrayOf(rimTop, rimMid, rimBot),
                    floatArrayOf(0f, 0.35f, 1f),
                    Shader.TileMode.CLAMP,
                ).also {
                    cachedRimShader = it
                    cachedRimDark = dark
                }
            }
            rimMatrix.setScale(1f, rectH)
            rimMatrix.postTranslate(0f, rect.top)
            rimShader.setLocalMatrix(rimMatrix)
            rimPaint.strokeWidth = rimW
            rimPaint.shader = rimShader
            canvas.drawRoundRect(
                rect.left + inset, rect.top + inset,
                rect.right - inset, rect.bottom - inset,
                (cornerPx - inset).coerceAtLeast(0f),
                (cornerPx - inset).coerceAtLeast(0f),
                rimPaint,
            )
        }

        private fun blendArgb(c0: Int, c1: Int, t: Float): Int {
            val k = t.coerceIn(0f, 1f)
            val a = (Color.alpha(c0) + (Color.alpha(c1) - Color.alpha(c0)) * k).roundToInt()
            val r = (Color.red(c0) + (Color.red(c1) - Color.red(c0)) * k).roundToInt()
            val g = (Color.green(c0) + (Color.green(c1) - Color.green(c0)) * k).roundToInt()
            val b = (Color.blue(c0) + (Color.blue(c1) - Color.blue(c0)) * k).roundToInt()
            return Color.argb(a.coerceIn(0, 255), r.coerceIn(0, 255), g.coerceIn(0, 255), b.coerceIn(0, 255))
        }
    }

    /**
     * Adhering source button icon that physically lifts off with the morphing card (tracked 1:1
     * with the card's outline at native crisp resolution) and crossfades smoothly into the card
     * content on open — and re-coalesces inside the shrinking droplet as it lands back into the
     * bottom bar on close.
     */
    private class SourceIconAdhesionView(context: Context) : View(context) {
        private var iconDrawable: android.graphics.drawable.Drawable? = null
        private var iconResLoaded: Int = 0
        private var iconTintLoaded: Int = 0
        private var cx = 0f
        private var cy = 0f
        private var iconAlpha = 0f
        private var iconScale = 1f

        init {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            isClickable = false
            isFocusable = false
        }

        fun update(
            f: SurfaceFrame,
            iconRes: Int,
            tint: Int,
            departureAlpha: Float = 1f,
            originCx: Float = Float.NaN,
            originCy: Float = Float.NaN,
            iconConverge: Float = 0f,
            errPx: Float = Float.NaN,
        ) {
            val d = resources.displayMetrics.density
            val alpha = (1f - smoothStep(0.06f, 0.29f, f.open)) * departureAlpha
            iconAlpha = if (departureAlpha <= 0.001f) 0f else alpha
            if (iconAlpha <= 0.01f) {
                if (visibility != INVISIBLE) visibility = INVISIBLE
                return
            }
            if (iconResLoaded != iconRes || iconTintLoaded != tint || iconDrawable == null) {
                iconResLoaded = iconRes
                iconTintLoaded = tint
                iconDrawable = ContextCompat.getDrawable(context, iconRes)?.mutate()?.also {
                    androidx.core.graphics.drawable.DrawableCompat.setTint(it, tint)
                }
            }
            val liftProgress = if (!errPx.isNaN()) {
                smoothStep(8f * d, 90f * d, errPx)
            } else {
                smoothStep(0.05f, 0.30f, f.open)
            }
            val morphS = SourceHandoff.morphShellScale(f)
            val baseScale = (1f + 0.14f * liftProgress) * morphS
            val baseCy = f.cy - f.height * 0.06f * liftProgress
            val k = if (originCx.isNaN() || originCy.isNaN()) 0f else iconConverge.coerceIn(0f, 1f)
            cx = f.cx + (originCx - f.cx) * k
            cy = baseCy + (originCy - baseCy) * k
            iconScale = baseScale + (morphS - baseScale) * k
            if (visibility != VISIBLE) visibility = VISIBLE
            invalidate()
        }

        fun clear() {
            iconAlpha = 0f
            if (visibility != INVISIBLE) visibility = INVISIBLE
        }

        override fun onDraw(canvas: Canvas) {
            val d = iconDrawable ?: return
            if (iconAlpha <= 0.01f) return
            // Exact 24 dp icon box matching COUIBottomFloatingAccessoryView's native start/end icon.
            val baseHalf = (12.0f * resources.displayMetrics.density * iconScale).roundToInt().coerceAtLeast(1)
            val ix = cx.roundToInt()
            val iy = cy.roundToInt()
            d.setBounds(ix - baseHalf, iy - baseHalf, ix + baseHalf, iy + baseHalf)
            d.alpha = (iconAlpha * 255f).roundToInt().coerceIn(0, 255)
            d.draw(canvas)
        }
    }

    private fun dp(value: Float) = (value * resources.displayMetrics.density).roundToInt()
    private fun hostW(): Int {
        if (visibility == VISIBLE && isLaidOut && !staleBoundsAfterConfig && width > 0) return width
        var p = parent
        while (p is View) {
            if (p.visibility == VISIBLE && p.isLaidOut && p.width > 0) return p.width
            p = p.parent
        }
        return rootView?.width?.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
    }
    private fun hostH(): Int {
        if (visibility == VISIBLE && isLaidOut && !staleBoundsAfterConfig && height > 0) return height
        var p = parent
        while (p is View) {
            if (p.visibility == VISIBLE && p.isLaidOut && p.height > 0) return p.height
            p = p.parent
        }
        return rootView?.height?.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
    }
    private fun panelWidth() = (hostW() - dp(24f)).coerceIn(1, dp(576f))

    private fun hostScreenLocation(out: IntArray) {
        if (visibility == VISIBLE && isLaidOut && !staleBoundsAfterConfig && width > 0 && height > 0) {
            getLocationOnScreen(out)
            return
        }
        // Before our first non-zero layout after GONE -> VISIBLE or orientation change, this view's
        // RenderNode can carry a stale previous-orientation position. Walk up to the nearest
        // visible laid-out ancestor filling the same window slot.
        var p = parent
        while (p is ViewGroup) {
            if (p.visibility == VISIBLE && p.isLaidOut && p.width > 0 && p.height > 0) {
                p.getLocationOnScreen(out)
                return
            }
            p = p.parent
        }
        val rv = rootView
        if (rv != null && rv.width > 0 && rv.height > 0) {
            rv.getLocationOnScreen(out)
        } else {
            out[0] = 0
            out[1] = 0
        }
    }

    private fun computeOriginLocal(m: Int): Rect {
        val screen = originRectProvider?.invoke(m)
        if (screen != null && !screen.isEmpty) {
            hostScreenLocation(tmpHostLoc)
            return Rect(screen).apply { offset(-tmpHostLoc[0], -tmpHostLoc[1]) }
        }
        val radius = dp(28f)
        val cx = if (m == MODE_SETTINGS) dp(44f) else hostW() - dp(44f)
        val cy = hostH() - bottomBarReservedPx + radius + dp(10f)
        return Rect(cx - radius, cy - radius, cx + radius, cy + radius)
    }

    private fun computeCapsuleLocal(): RectF? {
        val screen = centerCapsuleRectProvider?.invoke() ?: return null
        if (screen.isEmpty) return null
        hostScreenLocation(tmpHostLoc)
        capsuleScratch.set(
            (screen.left - tmpHostLoc[0]).toFloat(),
            (screen.top - tmpHostLoc[1]).toFloat(),
            (screen.right - tmpHostLoc[0]).toFloat(),
            (screen.bottom - tmpHostLoc[1]).toFloat(),
        )
        return capsuleScratch
    }

    /** Captures trigger & bottom-capsule local bounds once per morph phase (avoids 4x getLocationOnScreen per frame). */
    private fun refreshAnchorGeometry() {
        val origin = computeOriginLocal(mode)
        cachedOriginLocal.set(origin)
        val capsule = computeCapsuleLocal()
        if (capsule != null) {
            cachedCapsuleLocal.set(capsule)
            hasCachedCapsule = true
        } else {
            hasCachedCapsule = false
        }
        anchorGeometryValid = true
    }

    private fun sourceFrame(): SurfaceFrame {
        val r = computeOriginLocal(mode)
        return SurfaceFrame.of(r, min(r.width(), r.height()) * .5f, 0f)
    }
    // COUI 17 XXXL smooth corner (34 dp) = inner group card corner (20 dp) + 14 dp uniform inset (concentric).
    private fun expandedFrame() = SurfaceFrame.of(targetRect, dp(34f).toFloat(), 1f)

    private fun updateTarget() {
        motion.viewportPortrait = hostH() >= hostW()
        val w = panelWidth()
        val left = (hostW() - w) / 2
        val bottom = (hostH() - bottomBarReservedPx).coerceAtLeast(1)
        val available = (bottom - statusBarPx - dp(10f)).coerceAtLeast(1)
        val height = min(cachedContentHeight, min(available, (hostH() * .76f).roundToInt()))
        targetRect.set(left, bottom - height, left + w, bottom)
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(w, h)
        scrimView.measure(widthMeasureSpec, heightMeasureSpec)
        metaballBridgeView.measure(widthMeasureSpec, heightMeasureSpec)
        panelGlassView.measure(widthMeasureSpec, heightMeasureSpec)
        sourceAdhesionView.measure(widthMeasureSpec, heightMeasureSpec)
        val pw = MeasureSpec.makeMeasureSpec(targetRect.width().coerceAtLeast(1), MeasureSpec.EXACTLY)
        val ph = MeasureSpec.makeMeasureSpec(targetRect.height().coerceAtLeast(1), MeasureSpec.EXACTLY)
        panelCard.measure(pw, ph)
        panelFrostView.measure(pw, ph)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        staleBoundsAfterConfig = false
        scrimView.layout(0, 0, width, height)
        metaballBridgeView.layout(0, 0, width, height)
        panelGlassView.layout(0, 0, width, height)
        sourceAdhesionView.layout(0, 0, width, height)
        val tr = targetRect
        panelCard.layout(tr.left, tr.top, tr.right, tr.bottom)
        panelCard.pivotX = panelCard.width * 0.5f
        panelCard.pivotY = panelCard.height * 0.5f
        panelFrostView.layout(tr.left, tr.top, tr.right, tr.bottom)
        panelFrostView.pivotX = panelFrostView.width * 0.5f
        panelFrostView.pivotY = panelFrostView.height * 0.5f
        if (changed) anchorGeometryValid = false
        if (mode != MODE_NONE && visibility == VISIBLE) {
            motion.frame?.let(::renderFrame)
        }
        if (changed && mode != MODE_NONE && !closing &&
            (tr.width() != panelWidth() || tr.bottom != hostH() - bottomBarReservedPx ||
                tr.left != (hostW() - tr.width()) / 2)
        ) {
            post {
                if (isOpenForBack()) {
                    val wasRunning = motion.running
                    rebuildBodyForCurrentMode(animate = !wasRunning)
                    if (wasRunning) motion.settle(expandedFrame())
                }
            }
        }
    }

    private fun bindBackdrop() {
        val recipe = MaterialRecipes.modalBackdrop(bridge, isDark, ModalSurface.PANEL)
        panelFrostView.applyModalRecipe(recipe, BackdropBlurSnapshot.getMainBlurred())
        // StudioSpaceOverlay now sits ABOVE CouiBottomFloatingNav so the morphing card emerges
        // directly from the Settings / "+" button without bottom-bar occlusion. The visible dim
        // scrim behind the bottom bar is driven in StudioRoot via onOpenProgressChanged; scrimView
        // stays visually transparent while still tracking alpha = f.open for accessibility & tests.
        scrimView.setBackgroundColor(Color.TRANSPARENT)
    }

    private val newSnapshot: (android.graphics.Bitmap) -> Unit = {
        if (isOpenForBack()) panelFrostView.backdropBitmap = it
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        BackdropBlurSnapshot.addMainBlurredListener(newSnapshot)
    }

    override fun onDetachedFromWindow() {
        cancelPendingFreshOpen()
        BackdropBlurSnapshot.removeMainBlurredListener(newSnapshot)
        motion.clearFrame()
        if (closing) onClosingChanged?.invoke(false)
        closing = false
        mode = MODE_NONE
        onOpenProgressChanged?.invoke(0f)
        onBlurProgressChanged?.invoke(0f)
        onFrameChanged?.invoke(null)
        metaballBridgeView.clear()
        panelGlassView.clear()
        sourceAdhesionView.clear()
        restoreSource()
        dismissActiveDropdown()
        super.onDetachedFromWindow()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        cancelPendingFreshOpen()
        refreshThemeColors()
        staleBoundsAfterConfig = true
        anchorGeometryValid = false
        needsBody = true
        when {
            mode == MODE_NONE -> {
                // Never retain a stale frame from the previous orientation/configuration.
                motion.clearFrame()
                sourceLandingAlpha = 1f
                onOpenProgressChanged?.invoke(0f)
                onBlurProgressChanged?.invoke(0f)
                onFrameChanged?.invoke(null)
                visibility = GONE
                closing = false
            }
            closing -> {
                // Finish an in-flight close cleanly instead of morphing across rotated coordinates.
                motion.clearFrame()
                onSettled(false)
            }
            isOpenForBack() -> post {
                if (isOpenForBack()) {
                    rebindSourceViewIfNeeded()
                    bindBackdrop()
                    rebuildBodyForCurrentMode()
                }
            }
        }
    }

    private fun rebindSourceViewIfNeeded() {
        if (mode == MODE_NONE) return
        val latest = sourceViewProvider?.invoke(mode)
        if (latest !== source) {
            source?.scaleX = 1f
            source?.scaleY = 1f
            source?.alpha = 1f
            source?.visibility = VISIBLE
            source?.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_AUTO
            source = latest
            source?.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            source?.alpha = sourceLandingAlpha
            source?.visibility = if (sourceLandingAlpha <= 0.005f) INVISIBLE else VISIBLE
            anchorGeometryValid = false
        }
    }

    private fun restoreSource() {
        sourceLandingAlpha = 1f
        source?.scaleX = 1f
        source?.scaleY = 1f
        source?.alpha = 1f
        source?.visibility = VISIBLE
        source?.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_AUTO
        ((source?.parent as? View)?.parent as? View)?.invalidate()
        source = null
    }

    // Layout stays at the final size. Only the clip grows, so labels never reflow through a tiny
    // button-sized viewport. On API 31+ the live underlying page is GPU-blurred in real time via
    // onOpenProgressChanged, while panelGlassView + sourceAdhesionView + metaballBridgeView render
    // the seamless button-to-card frosted acrylic shell, adhering source icon, and viscous neck.
    private fun renderFrame(f: SurfaceFrame) {
        if (mode == MODE_NONE || visibility != VISIBLE || targetRect.isEmpty) return
        val w = targetRect.width().toFloat()
        val h = targetRect.height().toFloat()
        val s = f.contentScale(w, h)
        val landScale = SourceHandoff.morphShellScale(f)
        val x = ((w - f.width / s) / 2f).roundToInt()
        val y = ((h - f.height / s) / 2f).roundToInt()
        clipBoundsPx.set(x, y, w.toInt() - x, h.toInt() - y)
        clipRadius = f.corner / s
        fun place(layer: View, alpha: Float) {
            // Include landScale so panelCard / panelFrostView outlines match CouiLocalGlassLayer.
            layer.scaleX = s * landScale
            layer.scaleY = s * landScale
            layer.translationX = f.cx - targetRect.exactCenterX()
            layer.translationY = f.cy - targetRect.exactCenterY()
            layer.alpha = alpha
            layer.invalidateOutline()
        }
        place(panelCard, f.contentAlpha)
        // On API 31+ the live underlying page already carries real-time GPU optical blur, so keep
        // panelFrostView off (skipping its per-frame invalidateOutline completely).
        val legacyFrostAlpha = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) 0f else f.surfaceAlpha
        if (legacyFrostAlpha > 0f) {
            if (panelFrostView.visibility != VISIBLE) panelFrostView.visibility = VISIBLE
            place(panelFrostView, legacyFrostAlpha)
            panelFrostView.invalidate()
        } else {
            if (panelFrostView.alpha != 0f) panelFrostView.alpha = 0f
            if (panelFrostView.visibility != INVISIBLE) panelFrostView.visibility = INVISIBLE
        }

        val isWhiteSource = false
        if (externalLocalGlassActive) {
            panelGlassView.clear()
        } else {
            panelGlassView.update(f, isDark, isWhiteSource)
        }
        if (!anchorGeometryValid) refreshAnchorGeometry()
        val densityPx = resources.displayMetrics.density
        val originLocal = cachedOriginLocal
        val errPx = if (anchorGeometryValid && !originLocal.isEmpty) {
            if (binaryNativeSourceHandoff) {
                SourceHandoff.boundaryErrorPx(f, originLocal)
            } else {
                SourceHandoff.originErrorPx(f, originLocal)
            }
        } else {
            Float.NaN
        }
        // Compute sourceLandingAlpha BEFORE notifying StudioRoot's CouiLocalGlassLayer so the
        // native trigger and the local glass card switch on the exact same VSync frame (zero
        // 1-frame double-ring or blank-frame flicker) once every outer edge & corner is <= 0.30dp.
        val nextSrcAlpha = if (!errPx.isNaN()) {
            if (binaryNativeSourceHandoff) {
                SourceHandoff.binaryRealSourceAlpha(errPx, densityPx)
            } else {
                SourceHandoff.sourceButtonAlpha(errPx, densityPx)
            }
        } else {
            1f - smoothStep(0.001f, 0.012f, f.open)
        }
        sourceLandingAlpha = nextSrcAlpha
        onFrameChanged?.invoke(f)

        val iconRes = if (mode == MODE_PICKER_MENU) R.drawable.ic_nav_add else R.drawable.ic_nav_tune
        val iconTint = sourceIconTintProvider?.invoke() ?: labelPrimary
        val hasOrigin = anchorGeometryValid && !originLocal.isEmpty
        sourceAdhesionView.update(
            f, iconRes, iconTint,
            departureAlpha = 1f - nextSrcAlpha,
            originCx = if (hasOrigin) originLocal.exactCenterX() else Float.NaN,
            originCy = if (hasOrigin) originLocal.exactCenterY() else Float.NaN,
            iconConverge = if (binaryNativeSourceHandoff) 0f else SourceHandoff.sourceIconConverge(errPx, densityPx),
            errPx = errPx,
        )
        val capsule = if (hasCachedCapsule) cachedCapsuleLocal else null
        if (capsule != null && LiquidMetaballGeometry.resolveCapsuleEndcap(capsule, cachedOriginLocal.exactCenterX(), endcapScratch)) {
            val anchorCol = if (isDark) 0x9E282A30.toInt() else 0xC8F4F5F8.toInt()
            val movingCol = if (isDark) 0x9E26282E.toInt() else 0xBCEEF0F4.toInt()
            val rimCol = if (isDark) 0x38FFFFFF else 0xD8FFFFFF.toInt()
            metaballBridgeView.updateBridge(
                anchorX = endcapScratch[0],
                anchorY = endcapScratch[1],
                anchorRadius = endcapScratch[2],
                frame = f,
                anchorCol = anchorCol,
                movingCol = movingCol,
                rimCol = rimCol,
                dark = isDark,
            )
        } else {
            metaballBridgeView.clear()
        }

        scrimView.alpha = f.blur
        onOpenProgressChanged?.invoke(f.open)
        onBlurProgressChanged?.invoke(f.blur)

        // Hand off to the real trigger using the complementary origin-error curve computed above.
        // Use INVISIBLE at alpha <= 0.005 so ColorOS OplusViewBackgroundRenderEffect never leaves
        // a faint ghost circle in light mode while Settings is open (layout bounds stay intact).
        source?.let { sView ->
            val targetVis = if (nextSrcAlpha <= 0.005f) INVISIBLE else VISIBLE
            var dirty = false
            if (sView.visibility != targetVis) {
                sView.visibility = targetVis
                dirty = true
            }
            if (sView.alpha != nextSrcAlpha) {
                sView.alpha = nextSrcAlpha
                dirty = true
            }
            if (closing || f.sourceScale != 1f) {
                if (sView.scaleX != f.sourceScale) { sView.scaleX = f.sourceScale; dirty = true }
                if (sView.scaleY != f.sourceScale) { sView.scaleY = f.sourceScale; dirty = true }
            }
            if (dirty) {
                ((sView.parent as? View)?.parent as? View)?.invalidate()
            }
        }
    }

    private fun onSettled(open: Boolean) {
        onClosingChanged?.invoke(false)
        if (!open) {
            // Clear motion.frame & mark mode = MODE_NONE BEFORE setting visibility = GONE so
            // Compose's AndroidViewHolder 0x0 GONE layout pass can NEVER resurrect a stale frame
            // into CouiLocalGlassLayer (prevents both buried Settings icon and orientation ghost).
            motion.clearFrame()
            mode = MODE_NONE
            closing = false
            onOpenProgressChanged?.invoke(0f)
            onBlurProgressChanged?.invoke(0f)
            metaballBridgeView.clear()
            panelGlassView.clear()
            sourceAdhesionView.clear()
            restoreSource()
            onFrameChanged?.invoke(null)
            panelFrostView.backdropBitmap = null
            visibility = GONE
        } else if (needsBody) rebuildBodyForCurrentMode()
    }

    fun sync(wantedMode: Int, config: ProcessConfig, livePromoted: Boolean, liveNotif: Boolean, demoRunning: Boolean) {
        motion.viewportPortrait = hostH() >= hostW()
        // Let the COUI switch keep its native press and thumb animation. Replacing the scroll
        // hierarchy on every toggle destroys the switch midway through that animation.
        val access = if (wantedMode == MODE_SETTINGS) SeamlessMotionPrefs.hasFullPhotoPermission(context) else fullLibraryAccess
        if (access != fullLibraryAccess || lastLivePromoted != livePromoted ||
            lastLiveNotif != liveNotif || lastDemoRunning != demoRunning) needsBody = true
        fullLibraryAccess = access
        if (lastConfig?.enableRestore != config.enableRestore) showRestoreOptions?.invoke(config.enableRestore)
        if (lastConfig?.previewMode != config.previewMode) showPreviewOptions?.invoke(config.previewMode)
        lastConfig = config
        lastLivePromoted = livePromoted
        lastLiveNotif = liveNotif
        lastDemoRunning = demoRunning
        if (wantedMode == MODE_NONE) {
            if (isOpenForBack()) startClose()
            return
        }
        if (mode == wantedMode && !closing) {
            rebindSourceViewIfNeeded()
            if (needsBody && !motion.running) rebuildBodyForCurrentMode()
            return
        }
        val fresh = mode == MODE_NONE
        val same = wantedMode == mode
        cancelPendingFreshOpen()
        if (!same) restoreSource()
        if (closing) onClosingChanged?.invoke(false)
        mode = wantedMode
        closing = false
        anchorGeometryValid = false
        visibility = VISIBLE
        source = sourceViewProvider?.invoke(mode)
        source?.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        if (!same) bindBackdrop()
        if (!same || needsBody) rebuildBodyForCurrentMode(animate = false)
        refreshAnchorGeometry()
        if (fresh) {
            announcePane()
            val expectedW = hostW()
            val expectedH = hostH()
            val needsLayoutFirst = isAttachedToWindow &&
                (!isLaidOut || staleBoundsAfterConfig || width != expectedW || height != expectedH ||
                    panelCard.width != targetRect.width() || panelCard.height != targetRect.height())
            if (needsLayoutFirst) {
                // Hide panelCard until the true layout pass completes so the very first frame in
                // landscape/portrait starts from exact measured geometry with zero clip/offset pop.
                panelCard.alpha = 0f
                requestLayout()
                val vto = viewTreeObserver
                if (vto.isAlive) {
                    val listener = object : android.view.ViewTreeObserver.OnPreDrawListener {
                        override fun onPreDraw(): Boolean {
                            if (viewTreeObserver.isAlive) viewTreeObserver.removeOnPreDrawListener(this)
                            if (pendingFreshOpenPreDraw === this) pendingFreshOpenPreDraw = null
                            if (isOpenForBack()) {
                                if (targetRect.width() != panelWidth() ||
                                    targetRect.left != (hostW() - targetRect.width()) / 2 ||
                                    targetRect.bottom != hostH() - bottomBarReservedPx
                                ) {
                                    rebuildBodyForCurrentMode(animate = false)
                                    val wSpec = MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY)
                                    val hSpec = MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY)
                                    measure(wSpec, hSpec)
                                    layout(left, top, right, bottom)
                                }
                                refreshAnchorGeometry()
                                motion.snap(sourceFrame())
                                motion.settle(expandedFrame())
                            }
                            return true
                        }
                    }
                    pendingFreshOpenPreDraw = listener
                    vto.addOnPreDrawListener(listener)
                    return
                }
            }
            motion.snap(sourceFrame())
        }
        motion.settle(expandedFrame())
    }

    fun refreshPermissions() {
        if (mode == MODE_SETTINGS && !closing && fullLibraryAccess != SeamlessMotionPrefs.hasFullPhotoPermission(context))
            sync(mode, lastConfig ?: return, lastLivePromoted, lastLiveNotif, lastDemoRunning)
    }

    private fun announcePane() {
        panelCard.accessibilityPaneTitle = if (mode == MODE_PICKER_MENU) "选择照片" else "设置"
        scrimView.contentDescription = "关闭" + panelCard.accessibilityPaneTitle
    }

    private fun rebuildBodyForCurrentMode(animate: Boolean = true) {
        if (!isOpenForBack()) return
        needsBody = false
        val oldY = if (mode == MODE_SETTINGS) bodyScrollView?.scrollY ?: 0 else 0
        showRestoreOptions = null
        showPreviewOptions = null
        val body = buildBodyView(mode, panelWidth())
        headerHeight = maxOf(dp(56f), (resources.displayMetrics.scaledDensity * 22).roundToInt() + dp(24f))
        val sv = if (body is ScrollView) body else ScrollView(context).apply { addView(body) }
        sv.clipToPadding = false
        sv.isVerticalScrollBarEnabled = false
        sv.setPadding(0, headerHeight, 0, 0)
        sv.measure(MeasureSpec.makeMeasureSpec(panelWidth(), MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        cachedContentHeight = sv.measuredHeight
        bodyScrollView = sv
        panelContent.removeAllViews()
        // Wrap ScrollView inside an unscrolled FrameLayout so our 2-pass AGSL progressive top-edge
        // blur operates strictly on the transparent scrolling foreground content — NEVER sampling
        // the black dim scrim outside the 34 dp rounded card corners (eliminates the corner gap
        // between the optical rim and blurred card interior).
        val scrollLayer = FrameLayout(context).apply {
            setBackgroundColor(Color.TRANSPARENT)
            addView(sv, LayoutParams(-1, -1))
        }
        panelContent.addView(scrollLayer, LayoutParams(-1, -1))
        val bandH = (headerHeight + dp(12f)).toFloat()
        val contentBlur = com.imaging.capability.ui.material.ProgressiveTopContentBlurController(
            targetView = scrollLayer,
            bandHeightPx = bandH,
            maxSigmaPx = 8.5f * resources.displayMetrics.density,
        )
        if (contentBlur.isSupported) {
            sv.setOnScrollChangeListener { _, _, scrollY, _, _ ->
                contentBlur.setStrength((scrollY.toFloat() / dp(24f)).coerceIn(0f, 1f))
            }
        } else {
            val strip = ProgressiveBlurStripView(context, true).apply {
                configureWithBaseColor(if (isDark) 0xFF202125.toInt() else 0xFFF3F4F6.toInt())
                setPureBlur(true)
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                alpha = 0f
            }
            sv.setOnScrollChangeListener { _, _, scrollY, _, _ -> strip.alpha = (scrollY.toFloat() / dp(24f)).coerceIn(0f, 1f) }
            panelContent.addView(strip, LayoutParams(-1, headerHeight + dp(12f), Gravity.TOP))
        }
        panelContent.addView(buildHeaderView(mode), LayoutParams(-1, headerHeight, Gravity.TOP))
        updateTarget()
        refreshAnchorGeometry()
        if (animate) motion.snap(expandedFrame())
        if (oldY > 0) sv.addOnLayoutChangeListener(object : OnLayoutChangeListener {
            override fun onLayoutChange(v: View, a: Int, b: Int, c: Int, d: Int, e: Int, f: Int, g: Int, h: Int) {
                v.removeOnLayoutChangeListener(this)
                sv.scrollTo(0, oldY)
            }
        })
    }

    fun isOpenOrAnimating() = mode != MODE_NONE
    fun isOpenForBack() = mode != MODE_NONE && !closing
    fun beginPredictiveBack() {
        if (isOpenForBack() && !isDropdownShowing()) {
            refreshAnchorGeometry()
            motion.grab()
        }
    }
    fun previewBack(p: Float, dx: Float, dy: Float, right: Boolean) {
        if (isOpenForBack() && !isDropdownShowing()) motion.drag(p, dx, dy, right, hostW(), hostH(), resources.displayMetrics.density)
    }
    fun resetBackPreview() { if (isOpenForBack()) motion.settle(expandedFrame()) }
    fun commitPredictiveBack() {
        if (isDropdownShowing()) dismissActiveDropdown()
        else if (isOpenForBack()) {
            startClose()
            onCloseRequested()
        }
    }

    private fun startClose() {
        cancelPendingFreshOpen()
        if (!closing) onClosingChanged?.invoke(true)
        closing = true
        dismissActiveDropdown()
        refreshAnchorGeometry()
        motion.settle(sourceFrame())
    }

    fun isFrostedMaterialApplied() = panelFrostView.backdropBitmap != null || Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    fun getCurrentPanelRect() = motion.frame?.rect() ?: Rect()
    fun getTargetPanelRect() = Rect(targetRect)
    fun getPanelCornerRadiusPx() = motion.frame?.corner ?: 0f
    fun getPanelScrimAlpha() = scrimView.alpha
    fun getPanelContentAlpha() = panelCard.alpha
    fun getBackPreviewOffsetX() = panelCard.translationX
    fun getBackPreviewOffsetY() = panelCard.translationY
    fun isMorphSettledOpen() = isOpenForBack() && !motion.running
    fun getMaterialSurfaceView(): View = panelCard

    private fun buildHeaderView(m: Int): View {
        val titleTv = TextView(context).apply {
            text = if (m == MODE_PICKER_MENU) "选择照片" else "设置"
            textSize = 18f
            gravity = Gravity.CENTER
            setTextColor(labelPrimary)
            CouiFonts.styleNativeTextView(this, weight = TypeScale.headlineS.weight, lineHeightSp = TypeScale.headlineS.lineHeightSp, lineBreak = CouiFonts.NativeLineBreak.Balanced)
        }
        return FrameLayout(context).apply {
            contentDescription = if (m == MODE_PICKER_MENU) "选择照片标题栏" else "设置标题栏"
            setBackgroundColor(Color.TRANSPARENT)
            isClickable = false
            addView(titleTv, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.CENTER))
        }
    }

    private fun buildBodyView(m: Int, panelW: Int): View =
        if (m == MODE_PICKER_MENU) buildPickerMenuBody(panelW) else buildSettingsBody(panelW)

    /** Half-sheet source menu with ONLY two options, both using ColorOS 17 frosted new material. */
    private fun buildPickerMenuBody(panelW: Int): View {
        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            // Uniform 14 dp left/right/bottom inset: concentric with 34 dp outer panel (20 + 14 = 34).
            setPadding(dp(14f), dp(4f), dp(14f), dp(14f))
        }
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            ColorOSMaterial.translucentGroupCard(this, groupCardColor, panelStrokeColor, dp(20f).toFloat())
            clipToOutline = true
        }
        addMenuOptionRow(
            card = card,
            iconRes = R.drawable.ic_nav_photo,
            label = "系统相册",
            onClick = {
                // First morph-close the menu back into "+", then launch system Photo Picker cleanly.
                onCloseRequested()
                val src = panelCard
                panelCard.postDelayed({
                    onPickerRequested(PICKER_IMAGES, src)
                }, 90L)
            },
        )
        val div = View(context).apply { setBackgroundColor(dividerColor) }
        card.addView(div, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(1f)).apply {
            leftMargin = dp(74f)
            rightMargin = dp(18f)
        })
        addMenuOptionRow(
            card = card,
            iconRes = R.drawable.ic_nav_file,
            label = "文件管理",
            onClick = {
                onCloseRequested()
                val src = panelCard
                panelCard.postDelayed({
                    onPickerRequested(PICKER_SAF, src)
                }, 90L)
            },
        )
        col.addView(card, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        return col
    }

    /**
     * Elastic press driven by the shared analytic damped spring. Arrival position and velocity are
     * preserved on retarget, so a fast tap-release bounces back without the old overshoot curve.
     * Low-motion settings snap instead of animating; detaching the row cancels its frame callback.
     */
    private class MenuRowPressMotion(private val view: View) : Choreographer.FrameCallback, View.OnAttachStateChangeListener {
        private val spring = ColorOSMaterial.DampedSpring(1f, 1f, 38f, 0.78f, 0.001f, 0.02f)
        private var scheduled = false
        private var lastFrameNs = 0L

        private fun lowMotion(): Boolean =
            !ValueAnimator.areAnimatorsEnabled() ||
                (Build.VERSION.SDK_INT >= 33 && runCatching { ValueAnimator.getDurationScale() }.getOrDefault(1f) <= 0f)

        fun press() = animateTo(0.975f)
        fun release() = animateTo(1f)

        private fun animateTo(target: Float) {
            if (lowMotion() || !view.isAttachedToWindow) {
                cancelTicker()
                spring.snapTo(target)
                applyScale()
                return
            }
            spring.target = target
            if (!scheduled) {
                scheduled = true
                lastFrameNs = 0L
                Choreographer.getInstance().postFrameCallback(this)
            }
        }

        override fun doFrame(frameTimeNanos: Long) {
            if (!scheduled) return
            if (lowMotion() || !view.isAttachedToWindow) {
                cancelTicker()
                spring.snapTo(spring.target)
                applyScale()
                return
            }
            val dt = if (lastFrameNs == 0L) 1f / 60f
            else ((frameTimeNanos - lastFrameNs) * 1e-9f).coerceIn(0.001f, 0.05f)
            lastFrameNs = frameTimeNanos
            val settled = spring.step(dt)
            applyScale()
            if (settled) {
                scheduled = false
                lastFrameNs = 0L
            } else {
                Choreographer.getInstance().postFrameCallback(this)
            }
        }

        private fun applyScale() {
            val s = spring.value.coerceIn(0.9f, 1.02f)
            view.scaleX = s
            view.scaleY = s
        }

        private fun cancelTicker() {
            if (scheduled) Choreographer.getInstance().removeFrameCallback(this)
            scheduled = false
            lastFrameNs = 0L
        }

        override fun onViewAttachedToWindow(v: View) {}

        override fun onViewDetachedFromWindow(v: View) {
            cancelTicker()
            spring.snapTo(1f)
            view.scaleX = 1f
            view.scaleY = 1f
            v.removeOnAttachStateChangeListener(this)
        }
    }

    private fun addMenuOptionRow(card: LinearLayout, iconRes: Int, label: String, onClick: () -> Unit) {
        val row = FrameLayout(context).apply {
            contentDescription = label
            isClickable = true
            isFocusable = true
            minimumHeight = dp(64f)
            setPadding(0, dp(12f), 0, dp(12f))
            setOnClickListener { onClick() }
        }
        // ColorOS frosted material circle icon container.
        val iconCircle = FrameLayout(context).apply {
            ColorOSMaterial.frosted(
                view = this, bridge = bridge, dark = isDark,
                blurType = ColorOSMaterial.BLUR_SECONDARY_BUTTON,
                radiusPx = dp(19f).toFloat(), edgeAlpha = 0.40f, edgeType = ColorOSMaterial.EDGE_TYPE_CIRCLE,
            )
            val iv = ImageView(context).apply {
                setImageResource(iconRes)
                imageTintList = android.content.res.ColorStateList.valueOf(primaryColor)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
            }
            addView(iv, FrameLayout.LayoutParams(dp(21f), dp(21f), Gravity.CENTER))
        }
        row.addView(iconCircle, FrameLayout.LayoutParams(dp(38f), dp(38f), Gravity.START or Gravity.CENTER_VERTICAL).apply {
            leftMargin = dp(18f)
        })
        val tv = TextView(context).apply {
            text = label
            textSize = 16f
            setTextColor(labelPrimary)
            gravity = Gravity.CENTER_VERTICAL
            maxLines = 2
            CouiFonts.styleNativeTextView(this, weight = TypeScale.bodyXL.weight, lineHeightSp = TypeScale.bodyXL.lineHeightSp)
        }
        row.addView(tv, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.START or Gravity.CENTER_VERTICAL).apply {
            leftMargin = dp(70f)
            rightMargin = dp(46f)
        })
        val chev = ImageView(context).apply {
            setImageResource(R.drawable.ic_nav_chevron)
            imageTintList = android.content.res.ColorStateList.valueOf(chevronTint)
        }
        row.addView(chev, FrameLayout.LayoutParams(dp(16f), dp(16f), Gravity.END or Gravity.CENTER_VERTICAL).apply {
            rightMargin = dp(20f)
        })

        // Elastic press deformation: unified ColorOSMaterial spring + Choreographer ticker.
        val pressMotion = MenuRowPressMotion(row)
        row.addOnAttachStateChangeListener(pressMotion)
        row.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> pressMotion.press()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> pressMotion.release()
            }
            false
        }
        card.addView(row, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    private fun buildSettingsBody(panelW: Int): View {
        val cfg = lastConfig ?: ProcessConfig()
        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        }
        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            // Uniform 14 dp left/right/bottom inset so the final card's 20 dp corners stay
            // mathematically concentric with the 34 dp outer panel (20 + 14 = 34, zero trailing gap).
            setPadding(dp(14f), dp(4f), dp(14f), dp(14f))
        }

        val compression = addGroup(col, "无损压缩")
        addDropdownRow(compression, "压缩档位", listOf("快速", "优先减小体积"),
            if (cfg.effort <= 1) 0 else 1) { idx -> onConfigTransform { it.copy(effort = idx + 1) } }
        addSwitchRow(
            compression,
            "二维交错编码",
            cfg.useRifCif2,
            subtitle = "提升高分辨率 RAW 压缩率，耗时略增",
        ) { v ->
            onConfigTransform { it.copy(useRifCif2 = v) }
        }

        val preview = addGroup(col, "预览与 HDR")
        addDropdownRow(preview, "内嵌预览", listOf("无损 JPEG XL", "保留原始 JPEG", "移除预览"),
            cfg.previewMode.ordinal) { idx -> onConfigTransform { it.copy(previewMode = PreviewMode.entries[idx]) } }
        fun previewNoteText(pm: PreviewMode): String = TypeScale.formatMixedText(
            when (pm) {
                PreviewMode.JXL_LOSSLESS -> "若相册无法显示 JPEG XL 预览，请改用「保留原始 JPEG」。"
                PreviewMode.KEEP_ORIGINAL -> "原样保留内嵌的 JPEG 预览与 Ultra HDR 信息。"
                PreviewMode.REMOVE -> "移除预览时，其中的 HDR 增益图也会一并移除。"
            },
        )
        val previewNoteTv = addNoteRow(preview, previewNoteText(cfg.previewMode))
        val hdrGainSwitch = addSwitchRow(preview, "用 JPEG XL 压缩 HDR 增益图", cfg.encodeGainMapToJxl) { v ->
            onConfigTransform { it.copy(encodeGainMapToJxl = v) }
        }
        showPreviewOptions = { pm ->
            previewNoteTv.text = previewNoteText(pm)
            val show = if (pm == PreviewMode.JXL_LOSSLESS) VISIBLE else GONE
            hdrGainSwitch.visibility = show
        }
        showPreviewOptions?.invoke(cfg.previewMode)

        val restore = addGroup(col, "OPPO RAW Max")
        addSwitchRow(restore, "保留还原数据", cfg.keepPrivateData,
            subtitle = "可逆去噪时保留数据，日后可还原原始噪点") { v -> onConfigTransform { it.copy(keepPrivateData = v) } }
        addSwitchRow(restore, "还原原始噪点", cfg.enableRestore,
            subtitle = "用于已去噪 DNG（含整数与 FP16 JPEG XL），压缩前先恢复相机原始噪点") { v -> onConfigTransform { it.copy(enableRestore = v) } }
        // The failure text in DngPipeline quotes these exact labels; the switch skips restoration, not compression.
        val skip = addSwitchRow(restore, "缺少还原数据时跳过", cfg.skipIfMissingPayload,
            subtitle = "开启后跳过还原并继续压缩；关闭时缺少数据将转换失败") { v -> onConfigTransform { it.copy(skipIfMissingPayload = v) } }
        addNoteRow(restore, "相机直出 RAW 默认自动识别噪声场并拟合跨机型 RGB 参数执行可逆去噪（默认 FP16 无损输出），无需开启「还原原始噪点」。")
        showRestoreOptions = { enabled ->
            val show = if (enabled) VISIBLE else GONE
            skip.visibility = show
        }
        showRestoreOptions?.invoke(cfg.enableRestore)

        val library = addGroup(col, "相册")
        addValueRow(library, resources.getString(R.string.select_access),
            if (SeamlessMotionPrefs.hasFullPhotoPermission(context)) "所有照片" else "管理") {
            val intent = android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                android.net.Uri.parse("package:" + context.packageName))
            runCatching { context.startActivity(intent) }
        }
        addNoteRow(library, resources.getString(R.string.select_access_note))

        val progress = addGroup(col, "进度通知")
        addSwitchRow(progress, "实时活动", cfg.enableLiveActivity,
            subtitle = "状态栏与流体云显示进度") { v -> onConfigTransform { it.copy(enableLiveActivity = v) } }
        if (!lastLiveNotif) {
            addValueRow(progress, "通知权限", "去授权", primaryValue = true, chevron = false) { onRequestNotifPermission() }
        }
        addValueRow(progress, "系统流体云", if (lastLivePromoted) "已开启" else "去开启",
            primaryValue = !lastLivePromoted) { onOpenLiveSettings() }

        scroll.addView(col, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return scroll
    }


    private class CheckMarkDrawable(private val colorInt: Int, private val strokePx: Float) : android.graphics.drawable.Drawable() {
        private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = colorInt
            style = android.graphics.Paint.Style.STROKE
            strokeWidth = strokePx
            strokeCap = android.graphics.Paint.Cap.ROUND
            strokeJoin = android.graphics.Paint.Join.ROUND
        }
        override fun draw(canvas: android.graphics.Canvas) {
            val b = bounds
            if (b.width() <= 0 || b.height() <= 0) return
            val cx = b.centerX().toFloat()
            val cy = b.centerY().toFloat()
            val s = b.width() * 0.52f
            val path = android.graphics.Path().apply {
                moveTo(cx - s * 0.46f, cy + s * 0.02f)
                lineTo(cx - s * 0.10f, cy + s * 0.38f)
                lineTo(cx + s * 0.50f, cy - s * 0.34f)
            }
            canvas.drawPath(path, paint)
        }
        override fun setAlpha(alpha: Int) { paint.alpha = alpha }
        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) { paint.colorFilter = colorFilter }
        override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
        override fun getIntrinsicWidth(): Int = (strokePx * 11f).toInt()
        override fun getIntrinsicHeight(): Int = (strokePx * 11f).toInt()
    }

    private fun showDropdownAligned(popupList: Any, anchor: View) {
        val m = popupList.javaClass.methods.firstOrNull { it.name == "show" && it.parameterCount == 1 && it.parameterTypes[0] == View::class.java }
            ?: popupList.javaClass.getMethod("show")
        if (m.parameterCount == 1) m.invoke(popupList, anchor) else m.invoke(popupList)
        // Only translate the outer card container horizontally to align with the right value selector (like
        // system Settings' Status Bar -> Time display), never touching internal item text/checkbox layout.
        val alignOnce: () -> Unit = {
            runCatching {
                val cv = popupList.javaClass.methods.firstOrNull { it.name == "getContentView" && it.parameterCount == 0 }
                    ?.invoke(popupList) as? View ?: return@runCatching
                val cards = mutableListOf<View>()
                fun findCard(v: View) {
                    if (v.javaClass.simpleName == "RoundFrameLayout" && v.width in 100..(anchor.width + 200)) cards.add(v)
                    if (v is ViewGroup) for (i in 0 until v.childCount) findCard(v.getChildAt(i))
                }
                findCard(cv)
                val card = cards.maxByOrNull { it.width } ?: return@runCatching
                if (card.width > 0 && anchor.width > 0) {
                    val cardLoc = IntArray(2).also { card.getLocationOnScreen(it) }
                    val anchorLoc = IntArray(2).also { anchor.getLocationOnScreen(it) }
                    // target right edge aligns with anchor right edge (slightly inset to match native arrow)
                    val targetLeft = anchorLoc[0] + anchor.width - card.width - dp(8f)
                    val dx = (targetLeft - cardLoc[0]).toFloat()
                    if (kotlin.math.abs(dx) > .5f) card.translationX += dx
                }
            }
            Unit
        }
        anchor.postOnAnimation { if (activeDropdownPopupList === popupList) alignOnce() }
    }

    /** Keeps COUI native layout (left title + right check), fixes check drawable and title color. */
    private fun styleDropdownItems(popupList: Any) {
        val cv = runCatching {
            popupList.javaClass.methods.firstOrNull { it.name == "getContentView" && it.parameterCount == 0 }
                ?.invoke(popupList) as? View
        }.getOrNull() ?: return
        val titleCol = labelPrimary
        val checkCol = labelPrimary
        val d = context.resources.displayMetrics.density
        val cbSizePx = (d * 22f).toInt().coerceAtLeast(24)
        runCatching { styleDropdownItemsOnce(cv, titleCol, checkCol, cbSizePx, d) }
        cv.post { runCatching { styleDropdownItemsOnce(cv, titleCol, checkCol, cbSizePx, d) }; Unit }
        cv.postDelayed({ runCatching { styleDropdownItemsOnce(cv, titleCol, checkCol, cbSizePx, d) }; Unit }, 90L)
    }

    private fun findListViewIn(root: View): android.widget.ListView? {
        if (root is android.widget.ListView) return root
        if (root is ViewGroup) for (i in 0 until root.childCount) findListViewIn(root.getChildAt(i))?.let { return it }
        return null
    }

    private fun styleDropdownItemsOnce(cv: View, titleCol: Int, checkCol: Int, cbSizePx: Int, d: Float) {
        fun walk(v: View) {
            if (v is android.widget.CompoundButton) {
                v.setButtonDrawable(CheckMarkDrawable(checkCol, d * 2.1f))
                v.minWidth = 0; v.minHeight = 0
                v.setPadding(0, 0, 0, 0)
                v.buttonTintList = null
                val lp = v.layoutParams
                if (lp != null && (lp.width != cbSizePx || lp.height != cbSizePx)) {
                    lp.width = cbSizePx; lp.height = cbSizePx; v.layoutParams = lp
                }
                if (v.visibility != View.VISIBLE && v.visibility != View.INVISIBLE && v.visibility != View.GONE) {
                    v.visibility = View.VISIBLE
                }
            } else if (v is TextView && !v.text.isNullOrEmpty()) {
                v.gravity = Gravity.START or Gravity.CENTER_VERTICAL
                v.translationX = 0f; v.translationY = 0f
                v.setTextColor(titleCol)
                v.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15.5f)
            }
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(cv)
        runCatching {
            val lv = findListViewIn(cv) ?: return@runCatching
            val adapter = lv.adapter ?: return@runCatching
            for (i in 0 until lv.childCount) {
                val itemView = lv.getChildAt(i)
                val pos = lv.getPositionForView(itemView)
                val itObj = runCatching { adapter.getItem(pos) }.getOrNull()
                val checked = itObj?.let { o -> o.javaClass.methods.firstOrNull { m -> m.name == "isChecked" && m.parameterCount == 0 }?.invoke(o) as? Boolean } ?: false
                val enabled = itObj?.let { o -> o.javaClass.methods.firstOrNull { m -> m.name == "isEnable" && m.parameterCount == 0 }?.invoke(o) as? Boolean } ?: true
                val cbs = mutableListOf<android.widget.CompoundButton>()
                fun collect(v2: View) { if (v2 is android.widget.CompoundButton) cbs.add(v2); if (v2 is ViewGroup) for (j in 0 until v2.childCount) collect(v2.getChildAt(j)) }
                collect(itemView)
                cbs.forEach { cb ->
                    cb.isChecked = checked
                    cb.visibility = if (checked) View.VISIBLE else View.INVISIBLE
                }
                val tvs = mutableListOf<TextView>()
                fun collectT(v2: View) { if (v2 is TextView && !v2.text.isNullOrEmpty()) tvs.add(v2); if (v2 is ViewGroup) for (j in 0 until v2.childCount) collectT(v2.getChildAt(j)) }
                collectT(itemView)
                tvs.forEach { tv -> tv.setTextColor(titleCol); tv.alpha = if (enabled) 1f else 0.5f }
            }
        }
    }

    private fun findFirstListView(v: View?): android.widget.ListView? {
        if (v == null) return null
        if (v is android.widget.ListView) return v
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                val r = findFirstListView(v.getChildAt(i))
                if (r != null) return r
            }
        }
        return null
    }

    private fun centerSingleItemTitle(item: View) {
        if (item.width <= 0) return
        val tv = findPrimaryTextView(item) ?: return
        tv.gravity = Gravity.CENTER
        tv.includeFontPadding = false
        val rd = tv.compoundDrawablesRelative?.getOrNull(2)
        val rightExtra = if (rd != null && rd.intrinsicWidth > 0) (rd.intrinsicWidth + tv.compoundDrawablePadding).toFloat() else 0f
        // Compute title visual center inside itemView coordinates (accounting for parent offsets).
        var cx = tv.left + (tv.width - rightExtra) / 2f
        var p = tv.parent
        while (p is View && p !== item) {
            cx += p.left - p.scrollX
            p = p.parent
        }
        tv.translationX = (item.width / 2f - cx)
    }

    private fun findPrimaryTextView(v: View): TextView? {
        if (v is TextView && v !is android.widget.Button && !v.text.isNullOrBlank()) return v
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                val c = v.getChildAt(i)
                if (c !is View) continue
                val r = findPrimaryTextView(c)
                if (r != null) return r
            }
        }
        return null
    }

    private fun showChoiceDialog(
        title: String,
        labels: List<String>,
        checkedIndex: Int,
        onPick: (Int) -> Unit,
    ) {
        val checked = if (labels.isEmpty()) 0 else checkedIndex.coerceIn(0, labels.size - 1)
        CouiBridge.showSingleChoiceDialog(context, bridge, isDark, title, labels, checked, onPick)
    }

    private fun addGroup(parent: LinearLayout, title: String): LinearLayout {
        val label = TextView(context).apply {
            text = TypeScale.formatMixedText(title)
            isAccessibilityHeading = true
            textSize = 13f
            setTextColor(labelSecondary)
            CouiFonts.styleNativeTextView(this, weight = TypeScale.groupHeader.weight, lineHeightSp = TypeScale.groupHeader.lineHeightSp, lineBreak = CouiFonts.NativeLineBreak.Balanced)
        }
        // Inner-tight / outer-loose rhythm matching Compose GalleryGroupHeader (24dp above, 10dp below):
        // without divider lines, the smaller bottom margin binds the label to its own card while the
        // larger top margin separates it from the previous group.
        parent.addView(label, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            leftMargin = dp(18f)
            topMargin = dp(24f)
            bottomMargin = dp(10f)
        })
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            ColorOSMaterial.translucentGroupCard(this, groupCardColor, panelStrokeColor, dp(20f).toFloat())
        }
        parent.addView(card, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        return card
    }

    private fun addNoteRow(card: LinearLayout, text: String): TextView {
        val tv = TextView(context).apply {
            this.text = TypeScale.formatMixedText(text)
            textSize = 13f
            setTextColor(labelSecondary)
            CouiFonts.styleNativeTextView(this, weight = TypeScale.prose.weight, lineHeightSp = TypeScale.prose.lineHeightSp, lineBreak = CouiFonts.NativeLineBreak.Paragraph)
        }
        card.addView(tv, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            leftMargin = dp(18f)
            rightMargin = dp(18f)
            topMargin = dp(2f)
            bottomMargin = dp(12f)
        })
        return tv
    }

    private fun settingRow(ctx: Context) = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(56f)
        // 12dp top + 12dp bottom padding gives ~24dp separation between adjacent setting items (vs 4dp
        // between a title and its subtitle) so proximity alone communicates grouping without hairlines,
        // while minimumHeight keeps every touch row >= 56dp.
        setPaddingRelative(dp(18f), dp(12f), dp(16f), dp(12f))
        isFocusable = true
        isClickable = true
        val pressed = ColorOSMaterial.SmoothRoundRectDrawable(
            fillColor = if (isDark) 0x25FFFFFF else 0x14000000,
            radiusPx = dp(16f).toFloat(),
        )
        background = android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), pressed)
            addState(intArrayOf(android.R.attr.state_focused), pressed)
        }
    }

    private fun LinearLayout.addLabel(label: String, subtitle: String? = null) {
        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        col.addView(TextView(context).apply {
            text = TypeScale.formatMixedText(label)
            textSize = 16f
            setTextColor(labelPrimary)
            CouiFonts.styleNativeTextView(this, weight = TypeScale.headlineXS.weight, lineHeightSp = TypeScale.headlineXS.lineHeightSp, lineBreak = CouiFonts.NativeLineBreak.Balanced)
        })
        if (subtitle != null) col.addView(TextView(context).apply {
            text = TypeScale.formatMixedText(subtitle)
            textSize = 13f
            setTextColor(labelSecondary)
            // 4dp title-to-summary inner gap (cuvii proximity example: 4px inner vs 24px between items)
            // and prose 20sp comfortable leading for readable multi-line summaries.
            setPadding(0, dp(4f), 0, 0)
            CouiFonts.styleNativeTextView(this, weight = TypeScale.bodyS.weight, lineHeightSp = TypeScale.prose.lineHeightSp, lineBreak = CouiFonts.NativeLineBreak.Paragraph)
        })
        addView(col, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(10f) })
    }

    private fun addSwitchRow(
        card: LinearLayout,
        title: String,
        checked: Boolean,
        subtitle: String? = null,
        onToggle: (Boolean) -> Unit,
    ): LinearLayout {
        val row = settingRow(context)
        row.addLabel(title, subtitle)
        val sw = (bridge?.createSwitch(isDark, checked, onToggle) as? CompoundButton) ?: Switch(context).apply {
            isChecked = checked
            val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
            trackTintList = android.content.res.ColorStateList(states,
                intArrayOf(primaryColor, if (isDark) 0xFF525458.toInt() else 0xFFBFC1C6.toInt()))
            thumbTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
            setOnCheckedChangeListener { _, value -> onToggle(value) }
        }
        sw.isFocusable = false
        sw.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        row.addView(sw, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        row.contentDescription = listOfNotNull(title, subtitle).joinToString("，")
        row.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = Switch::class.java.name
                info.isCheckable = true
                info.isChecked = sw.isChecked
            }
        }
        row.setOnClickListener { sw.performClick() }
        card.addView(row, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        return row
    }

    private fun addValueRow(
        card: LinearLayout, title: String, value: String, primaryValue: Boolean = false,
        chevron: Boolean = true, onClick: () -> Unit,
    ) {
        val row = settingRow(context)
        row.contentDescription = "$title，$value"
        row.setOnClickListener { onClick() }
        row.addLabel(title)
        row.addView(TextView(context).apply {
            text = TypeScale.formatMixedText(value)
            textSize = 15f
            maxWidth = (panelWidth() * .4f).roundToInt()
            setTextColor(if (primaryValue) primaryColor else labelSecondary)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            CouiFonts.styleNativeTextView(this, weight = TypeScale.bodyM.weight, lineHeightSp = TypeScale.bodyM.lineHeightSp, lineBreak = CouiFonts.NativeLineBreak.Paragraph)
        })
        if (chevron) row.addView(ImageView(context).apply {
            setImageResource(R.drawable.ic_nav_chevron)
            imageTintList = android.content.res.ColorStateList.valueOf(chevronTint)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(16f), dp(16f)).apply { marginStart = dp(4f) })
        card.addView(row, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }


    private var activeDropdownMenu: Any? = null
    private var activeDropdownPopupList: Any? = null

    private var lastDropdownDismissUptime = 0L
    

    private fun invokeNoArgSafe(target: Any, methodName: String): Any? {
        val cls = target.javaClass
        var c: Class<*>? = cls
        while (c != null) {
            for (m in c.declaredMethods) {
                if (m.name == methodName && m.parameterCount == 0) {
                    return runCatching { if (!m.isAccessible) m.isAccessible = true; m.invoke(target) }.getOrNull()
                }
            }
            for (iface in c.interfaces) {
                runCatching {
                    val m = iface.getMethod(methodName)
                    if (!m.isAccessible) m.isAccessible = true
                    return m.invoke(target)
                }
            }
            c = c.superclass
        }
        return runCatching { cls.getMethod(methodName).invoke(target) }.getOrNull()
    }

    fun isDropdownShowing(): Boolean {
        val pl = activeDropdownPopupList ?: return activeDropdownMenu != null
        val showing = invokeNoArgSafe(pl, "isShowing") as? Boolean
        return showing ?: (activeDropdownMenu != null && (android.os.SystemClock.uptimeMillis() - lastDropdownDismissUptime > 200L))
    }

    fun dismissActiveDropdown() {
        val menu = activeDropdownMenu
        val pl = activeDropdownPopupList
        if (menu == null && pl == null) return
        activeDropdownMenu = null
        activeDropdownPopupList = null
        lastDropdownDismissUptime = android.os.SystemClock.uptimeMillis()
        if (pl != null) runCatching { invokeNoArgSafe(pl, "dismiss") }
        if (menu != null) runCatching { invokeNoArgSafe(menu, "dismiss") }
    }

    /** Opens an option programmatically (used by instrumented verification). Returns true if popup shown. */
    fun openDropdownRowForTitle(title: String): Boolean {
        var foundRow: View? = null
        fun walk(v: View) {
            if (foundRow != null) return
            val cd = v.contentDescription?.toString()
            if (cd != null && cd.startsWith(title) && v.getTag(0x7F0A3301) is Runnable) {
                foundRow = v
                return
            }
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(panelContent)
        val row = foundRow ?: return false
        row.performClick()
        return true
    }

    private class UpDownChevronView(context: Context) : View(context) {
        var tint: Int = 0xFF8A8F99.toInt()
        private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val path = Path()
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            val d = resources.displayMetrics.density
            p.strokeWidth = 1.65f * d
            p.color = tint
            val halfW = 3.5f * d
            val halfH = 2.4f * d
            val cx = w * 0.5f
            // Upper chevron (^)
            val yTop = h * 0.31f
            path.reset()
            path.moveTo(cx - halfW, yTop + halfH)
            path.lineTo(cx, yTop - halfH)
            path.lineTo(cx + halfW, yTop + halfH)
            canvas.drawPath(path, p)
            // Lower chevron (v)
            val yBot = h * 0.70f
            path.reset()
            path.moveTo(cx - halfW, yBot - halfH)
            path.lineTo(cx, yBot + halfH)
            path.lineTo(cx + halfW, yBot - halfH)
            canvas.drawPath(path, p)
        }
    }

    private fun addDropdownRow(
        card: LinearLayout,
        title: String,
        entries: List<String>,
        selectedIndex: Int,
        onSelect: (Int) -> Unit,
    ) {
        if (entries.isEmpty()) return
        // COUIClickSelectMenu's PopupMenuLocateHelper uses anchor.getContext() for COUI dimen resources;
        // create row & child views with COUI themeContext so anchor.getContext() resolves all COUI R.dimen IDs.
        val uiCtx: Context = bridge?.themeContext(isDark) ?: context
        var selected = selectedIndex.coerceIn(entries.indices)
        val row = settingRow(uiCtx)
        row.setTag(0x7F0A3301, Runnable { })
        row.addLabel(title)
        val value = TextView(uiCtx).apply {
            text = TypeScale.formatMixedText(entries[selected])
            textSize = 15f
            maxWidth = (panelWidth() * .39f).roundToInt()
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setTextColor(labelSecondary)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            CouiFonts.styleNativeTextView(this, weight = TypeScale.bodyM.weight, lineHeightSp = TypeScale.bodyM.lineHeightSp, lineBreak = CouiFonts.NativeLineBreak.Paragraph)
        }
        row.addView(value, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        row.addView(UpDownChevronView(uiCtx).apply {
            tint = labelSecondary
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        },
            LinearLayout.LayoutParams(dp(14f), dp(18f)).apply { marginStart = dp(6f) })
        row.contentDescription = title + "，" + entries[selected]
        row.setOnClickListener {
            showCouiDropdown(value, title, entries, selected) { idx ->
                if (idx in entries.indices && idx != selected) {
                    selected = idx
                    value.text = TypeScale.formatMixedText(entries[idx])
                    row.contentDescription = title + "，" + entries[idx]
                    onSelect(idx)
                }
            }
        }
        card.addView(row, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    private fun showCouiDropdown(
        anchor: View,
        title: String,
        entries: List<String>,
        selectedIndex: Int,
        onPick: (Int) -> Unit,
    ) {
        val b = bridge
        if (b == null) {
            showChoiceDialog(title, entries, selectedIndex, onPick)
            return
        }
        dismissActiveDropdown()
        try {
            val menuCtx = b.themeContext(isDark)
            val cls = b.loadClass("com.coui.appcompat.poplist.COUIClickSelectMenu")
            val itemCls = b.loadClass("com.coui.appcompat.poplist.PopupListItem")
            val items = ArrayList<Any>()
            for (i in entries.indices) {
                val item = itemCls.getConstructor().newInstance()
                runCatching { itemCls.getMethod("setTitle", String::class.java).invoke(item, entries[i]) }
                runCatching { itemCls.getMethod("setEnable", Boolean::class.javaPrimitiveType).invoke(item, true) }
                itemCls.getMethod("setCheckable", Boolean::class.javaPrimitiveType).invoke(item, true)
                itemCls.getMethod("setChecked", Boolean::class.javaPrimitiveType).invoke(item, i == selectedIndex)
                items.add(item)
            }

            val menu: Any = try {
                cls.getConstructor(android.content.Context::class.java, View::class.java).newInstance(menuCtx, anchor)
            } catch (_: Throwable) {
                cls.getConstructor(android.content.Context::class.java).newInstance(menuCtx)
            }
            val popupList = cls.getMethod("getPopupList").invoke(menu) ?: throw IllegalStateException("null popupList")
            runCatching {
                popupList.javaClass.methods.firstOrNull { it.name == "setUseBackgroundBlur" && it.parameterCount == 1 }
                    ?.invoke(popupList, true)
            }
            runCatching { cls.getMethod("setEnableAddExtraWidth", Boolean::class.javaPrimitiveType).invoke(menu, true) }

            val clickListener = object : AdapterView.OnItemClickListener {
                override fun onItemClick(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    val okIdx = position in entries.indices
                    dismissActiveDropdown()
                    if (okIdx) onPick(position)
                }
            }
            cls.getMethod("setOnItemClickListener", AdapterView.OnItemClickListener::class.java).invoke(menu, clickListener)
            // Official COUIMenuPreference call: binds items and COUI's click-to-show on anchor.
            cls.getMethod("registerForClickSelectItems", View::class.java, ArrayList::class.java).invoke(menu, anchor, items)

            runCatching {
                popupList.javaClass.methods.firstOrNull { it.name == "setOnDismissListener" && it.parameterCount == 1 }
                    ?.invoke(popupList, PopupWindow.OnDismissListener {
                        if (activeDropdownMenu === menu) {
                            activeDropdownMenu = null
                            activeDropdownPopupList = null
                            lastDropdownDismissUptime = android.os.SystemClock.uptimeMillis()
                        }
                    })
            }
            activeDropdownMenu = menu
            activeDropdownPopupList = popupList

            // The row owns the only action. Its value view supplies the real popup anchor.
            anchor.setOnClickListener(null)
            anchor.isClickable = false
            // Show immediately on first open
            val firstShow = runCatching {
                showDropdownAligned(popupList, anchor)
            }
            if (firstShow.isSuccess) {
                runCatching { styleDropdownItems(popupList) }
                anchor.postDelayed({ runCatching { if (activeDropdownPopupList != null) styleDropdownItems(popupList) } }, 160L)
            } else if (firstShow.isFailure) {
                android.util.Log.w("StudioSpaceOverlay", "COUIClickSelectMenu initial show failed; fallback AlertDialog", firstShow.exceptionOrNull())
                activeDropdownMenu = null
                activeDropdownPopupList = null
                showChoiceDialog(title, entries, selectedIndex, onPick)
            }
        } catch (t: Throwable) {
            android.util.Log.w("StudioSpaceOverlay", "showCouiDropdown failed; fallback AlertDialog: $t")
            activeDropdownMenu = null
            activeDropdownPopupList = null
            showChoiceDialog(title, entries, selectedIndex, onPick)
        }
    }

    // -----------------------------------------------------------------------
    // Tap outside the settings card returns via the unified close morph (side-swipe streams with finger travel are ignored).
    private var outsideTapArmed = false
    private var outsideTapDownX = 0f
    private var outsideTapDownY = 0f
    private var swallowInterruptGesture = false

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        // Mid-close interrupt: the real source trigger is hidden until the close morph lands, so a
        // tap on the emerging source spot during the closing animation is caught here (the shrinking
        // panelCard would otherwise swallow it) and reverses the morph back to the expanded card.
        if (ev.actionMasked == android.view.MotionEvent.ACTION_UP ||
            ev.actionMasked == android.view.MotionEvent.ACTION_CANCEL
        ) {
            if (swallowInterruptGesture) {
                swallowInterruptGesture = false
                return true
            }
        }
        if (closing && mode != MODE_NONE && ev.actionMasked == android.view.MotionEvent.ACTION_DOWN) {
            val dest = computeOriginLocal(mode)
            val slop = dp(14f)
            if (ev.x >= dest.left - slop && ev.x <= dest.right + slop &&
                ev.y >= dest.top - slop && ev.y <= dest.bottom + slop
            ) {
                android.util.Log.i("StudioSpaceOverlay", "mid-close tap on source spot -> request reopen mode=$mode")
                swallowInterruptGesture = true
                onInterruptReopenRequested?.invoke(mode)
                return true
            }
        }
        if (!closing && visibility == View.VISIBLE && panelCard.width > 0 && panelCard.height > 0) {
            when (ev.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    val inside = getCurrentPanelRect().contains(ev.x.toInt(), ev.y.toInt())
                    if (!inside) {
                        // StudioSpaceOverlay sits above CouiBottomFloatingNav so morphs emerge
                        // unoccluded from the button. Pass taps on the bottom bar (except the
                        // hidden source trigger slot) cleanly through to tabs and "+".
                        val dest = computeOriginLocal(mode)
                        val inBottomBar = bottomBarHeightPx > 0 && ev.y >= (height - bottomBarHeightPx).toFloat()
                        val onSourceSlot = dest.contains(ev.x.toInt(), ev.y.toInt())
                        if (inBottomBar && !onSourceSlot) {
                            outsideTapArmed = false
                            return false
                        }
                    }
                    outsideTapArmed = !inside
                    outsideTapDownX = ev.x
                    outsideTapDownY = ev.y
                    if (outsideTapArmed) return true
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    if (outsideTapArmed) return true
                }
                android.view.MotionEvent.ACTION_UP -> {
                    if (outsideTapArmed) {
                        val slop = android.view.ViewConfiguration.get(context).scaledTouchSlop
                        val dx = ev.x - outsideTapDownX
                        val dy = ev.y - outsideTapDownY
                        outsideTapArmed = false
                        if (dx * dx + dy * dy <= slop * slop) {
                            android.util.Log.i("StudioBackPreview", "outside panel tap -> close requested")
                            onCloseRequested()
                        }
                        return true
                    }
                }
                android.view.MotionEvent.ACTION_CANCEL -> {
                    if (outsideTapArmed) { outsideTapArmed = false; return true }
                }
            }
        }
        return super.dispatchTouchEvent(ev)
    }

}
