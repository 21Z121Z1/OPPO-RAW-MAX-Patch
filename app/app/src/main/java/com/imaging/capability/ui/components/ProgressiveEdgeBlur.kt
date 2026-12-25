package com.imaging.capability.ui.components

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Build
import android.view.View
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.viewinterop.AndroidView
import com.imaging.capability.ui.theme.LocalCouiColors
import java.util.concurrent.TimeUnit

/**
 * Gallery-style top/bottom progressive backdrop blur for ColorOS.
 *
 * Implementation uses ONLY Oplus vendor classes marked `SDK,TEST-API` (hiddenapi flag 0x0020) in
 * framework hidden-api metadata — verified via dexdump on ColorOS 17:
 *  - `com.oplus.graphics.OplusRenderEffect.createGradientBlurEffect(float, float, boolean, float)`
 *  - `com.oplus.view.OplusViewBackgroundRenderEffect.setBackgroundRenderEffect(RenderEffect, View)`
 *
 * Therefore NO HiddenApiBypass, NO private field mutation, NO Root / system signature is needed.
 * On devices with `persist.sys.oplus.anim_level = 1` (or any anim level < 3), `BLUR_ON` is natively true.
 *
 * Direction & falloff match official ColorOS 17 `AppBarBlurParamsExtKt` (`suqi8/coui` `TopAppBarGlow`
 * and `ItosEO/COUI-Kit` `2026-10-18-coui-topbar-gradient-blur.md`):
 *  - Top band `createGradientBlurEffect(30f, 0f, true, 3.0f)`:
 *    30 px outer top blur decaying smoothly via cubic `1 - (y/H)^3` to pixel-sharp at inner edge.
 *  - Bottom band `createGradientBlurEffect(0f, 30f, true, 3.0f)`:
 *    inner top boundary pixel-sharp, rising smoothly via cubic curve to 30 px blur at bottom.
 *
 * The strip View itself has NO background drawable, NO corner params, NO OplusMaterial corner config and
 * NEVER intercepts touches — so there is zero capsule/pill outline and zero touch blocking.
 */
object ProgressiveBlurEngine {
    private val effectLock = Any()
    private val viewEffects = java.util.WeakHashMap<View, RenderEffect>()

    @Volatile private var supportedCache: Boolean? = null

    private class Refs(
        val create: java.lang.reflect.Method,
        val setBg: java.lang.reflect.Method,
    )

    @Volatile private var refs: Refs? = null
    private val refsTried = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun ensureRefs(): Refs? {
        if (refsTried.getAndSet(true)) return refs
        return try {
            val ore = Class.forName("com.oplus.graphics.OplusRenderEffect")
            val create = ore.getMethod(
                "createGradientBlurEffect",
                Float::class.javaPrimitiveType,
                Float::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                Float::class.javaPrimitiveType,
            )
            val obg = Class.forName("com.oplus.view.OplusViewBackgroundRenderEffect")
            val setBg = obg.getMethod(
                "setBackgroundRenderEffect",
                RenderEffect::class.java,
                View::class.java,
            )
            Refs(create, setBg).also { refs = it }
        } catch (_: Throwable) {
            null
        }
    }

    private fun readPropInt(name: String, def: Int): Int {
        var p: Process? = null
        return try {
            p = Runtime.getRuntime().exec(arrayOf("getprop", name))
            val out = p.inputStream.bufferedReader().use { it.readText() }.trim()
            p.waitFor(400, TimeUnit.MILLISECONDS)
            out.toIntOrNull() ?: def
        } catch (_: Throwable) {
            def
        } finally {
            try { p?.destroy() } catch (_: Throwable) {}
        }
    }

    /** Pre-warm property check off the UI thread. */
    fun preload() {
        Thread({ isSupported() }, "progressive-blur-init").apply {
            isDaemon = true
            start()
        }
    }

    fun isSupported(): Boolean {
        supportedCache?.let { return it }
        val result = computeSupported()
        supportedCache = result
        return result
    }

    private fun computeSupported(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        val r = ensureRefs() ?: return false
        // Exact BLUR_ON <clinit> formula from OplusViewBackgroundRenderEffect bytecode:
        // BLUR_ON = (animLevel < 3) || (upgradeAnimLevel < 3) || (classicAnimLevel < 3)
        val a = readPropInt("persist.sys.oplus.anim_level", 3)
        val u = readPropInt("persist.sys.oplus.upgrade_anim_level", 3)
        val c = readPropInt("persist.sys.oplus.classic_anim_level", 3)
        if (!(a < 3 || u < 3 || c < 3)) return false
        return try {
            val top = r.create.invoke(null, 30f, 0f, true, 3.0f)
            val bottom = r.create.invoke(null, 0f, 30f, true, 3.0f)
            top is RenderEffect && bottom is RenderEffect
        } catch (_: Throwable) {
            false
        }
    }

    private fun createEffect(isTopEdge: Boolean): RenderEffect? {
        val r = ensureRefs() ?: return null
        return try {
            if (isTopEdge) {
                r.create.invoke(null, 30f, 0f, true, 3.0f) as? RenderEffect
            } else {
                r.create.invoke(null, 0f, 30f, true, 3.0f) as? RenderEffect
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun obtainEffectFor(view: View, isTopEdge: Boolean): RenderEffect? {
        ensureRefs() ?: return null
        synchronized(effectLock) {
            viewEffects[view]?.let { return it }
            val eff = createEffect(isTopEdge)
            if (eff != null) viewEffects[view] = eff
            return eff
        }
    }

    /** Applies background gradient blur to [view] (must be attached); foreground stays untouched. */
    fun apply(view: View, isTopEdge: Boolean): Boolean {
        if (!isSupported()) return false
        val r = ensureRefs() ?: return false
        val effect = obtainEffectFor(view, isTopEdge) ?: return false
        return try {
            r.setBg.invoke(null, effect, view)
            view.setRenderEffect(null) // clear foreground effect only
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun clear(view: View) {
        try {
            ensureRefs()?.setBg?.invoke(null, null, view)
        } catch (_: Throwable) {
        }
        try { view.setRenderEffect(null) } catch (_: Throwable) {}
    }
}

/**
 * Transparent, non-clickable full-width strip View. Draws only an optional soft COUI color-sheet
 * gradient ON TOP of the blurred backdrop (for status-bar / gesture-pill legibility). When native
 * progressive blur is unavailable it paints the official COUI no-blur opaque-to-clear gradient fallback.
 */
class ProgressiveBlurStripView(
    context: Context,
    private val isTopEdge: Boolean,
    initialAlpha: Float = 1f,
) : View(context) {
    private val sheetPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var sheetColors: IntArray = intArrayOf()
    private var sheetPositions: FloatArray = floatArrayOf()
    private var fallbackColors: IntArray = intArrayOf()
    private var fallbackPositions: FloatArray = floatArrayOf()
    private var blurActive = false
    private var stripEnabled = true
    private var displayAlpha = initialAlpha.coerceIn(0f, 1f)
    private var effectiveVisible = true
    /** When true, keeps native progressive blur active while drawing NO color-sheet tint overlay. */
    var pureBlur: Boolean = false
        private set

    fun setPureBlur(pure: Boolean) {
        if (pureBlur != pure) {
            pureBlur = pure
            invalidate()
        }
    }
    private var shaderDirty = true
    private var appliedForWidth = -1
    private var appliedForHeight = -1
    @Volatile private var verificationSuspended = false

    /** Temporarily removes backdrop blur and tint sheet without unmounting (used by instrumented A/B blur verification). */
    fun setVerificationSuspended(suspend: Boolean) {
        if (verificationSuspended == suspend) return
        verificationSuspended = suspend
        if (suspend) {
            releaseNativeBlur()
        } else if (stripEnabled) {
            applyNativeIfNeeded(force = true)
        }
        invalidate()
    }

    private fun alphaGateOpen(): Boolean = displayAlpha > ALPHA_VISIBLE_THRESHOLD

    private fun shouldBlurNow(): Boolean =
        stripEnabled && effectiveVisible && !verificationSuspended && alphaGateOpen()

    /** Immediately detach the native RenderEffect (power saving) and drop the cached active flag. */
    private fun releaseNativeBlur() {
        ProgressiveBlurEngine.clear(this)
        blurActive = false
        appliedForWidth = -1
        appliedForHeight = -1
        shaderDirty = true
        invalidate()
    }

    /**
     * Drives the effective alpha without being tied to `graphicsLayer { alpha = ... }`: the Compose
     * band still owns the visual fade, while this gate removes/applies the native RenderEffect at
     * the 0.005 threshold. Safe to call every animation frame; only threshold crossings touch the
     * native layer.
     */
    fun setDisplayAlpha(a: Float) {
        val clamped = a.coerceIn(0f, 1f)
        if (clamped == displayAlpha) return
        val before = shouldBlurNow()
        displayAlpha = clamped
        val after = shouldBlurNow()
        if (before == after) return
        if (after) {
            applyNativeIfNeeded(force = true)
            invalidate()
        } else {
            releaseNativeBlur()
        }
    }

    /**
     * External visibility gate: false instantly clears the native RenderEffect even when the
     * view was not marked active; true re-attaches it on the next call (force refresh).
     */
    fun setEffectiveVisible(visible: Boolean) {
        if (visible && effectiveVisible) return
        val before = shouldBlurNow()
        effectiveVisible = visible
        if (!visible) {
            releaseNativeBlur()
            return
        }
        if (!before && shouldBlurNow()) {
            applyNativeIfNeeded(force = true)
            invalidate()
        }
    }

    override fun setAlpha(alpha: Float) {
        super.setAlpha(alpha)
        setDisplayAlpha(alpha)
    }

    init {
        background = null
        setWillNotDraw(false)
        isClickable = false
        isLongClickable = false
        isFocusable = false
        isFocusableInTouchMode = false
        elevation = 0f
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun configure(
        enabled: Boolean,
        blurSheetColors: IntArray,
        blurSheetPositions: FloatArray,
        fallbackSheetColors: IntArray,
        fallbackSheetPositions: FloatArray,
    ) {
        val changed = stripEnabled != enabled ||
            !sheetColors.contentEquals(blurSheetColors) ||
            !sheetPositions.contentEquals(blurSheetPositions) ||
            !fallbackColors.contentEquals(fallbackSheetColors) ||
            !fallbackPositions.contentEquals(fallbackSheetPositions)
        stripEnabled = enabled
        sheetColors = blurSheetColors
        sheetPositions = blurSheetPositions
        fallbackColors = fallbackSheetColors
        fallbackPositions = fallbackSheetPositions
        if (changed) shaderDirty = true
        if (enabled) applyNativeIfNeeded() else releaseNativeBlur()
        invalidate()
    }

    /**
     * Configures strips whose backdrop underlay is a solid surface of [baseColor] (e.g. Settings space panel).
     * The color-sheet alpha goes to 0 at the inner boundary so unblurred inner content is 100% clear.
     */
    fun configureWithBaseColor(baseColor: Int, isTop: Boolean = this@ProgressiveBlurStripView.isTopEdge) {
        val rgb = baseColor and 0x00FFFFFF
        val bc: IntArray
        val bp: FloatArray
        if (isTop) {
            bc = intArrayOf((140 shl 24) or rgb, (64 shl 24) or rgb, rgb)
            bp = floatArrayOf(0f, 0.45f, 1f)
        } else {
            bc = intArrayOf(rgb, (64 shl 24) or rgb, (160 shl 24) or rgb)
            bp = floatArrayOf(0f, 0.55f, 1f)
        }
        val fb: IntArray
        val fbp: FloatArray
        // Fallback is only a restrained translucent veil when native blur is unavailable.
        val a0 = (0.42f * 255f).toInt()
        val a1 = (0.14f * 255f).toInt()
        if (isTop) {
            fb = intArrayOf((a0 shl 24) or rgb, (a1 shl 24) or rgb, rgb)
            fbp = floatArrayOf(0f, .42f, .86f)
        } else {
            fb = intArrayOf(rgb, (a1 shl 24) or rgb, (a0 shl 24) or rgb)
            fbp = floatArrayOf(0f, .48f, 1f)
        }
        configure(true, bc, bp, fb, fbp)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        applyNativeIfNeeded(force = true)
    }

    private fun applyNativeIfNeeded(force: Boolean = false) {
        if (!shouldBlurNow()) {
            if (blurActive || appliedForWidth != -1 || appliedForHeight != -1) releaseNativeBlur()
            return
        }
        if (blurActive && !force && appliedForWidth == width && appliedForHeight == height) return
        blurActive = ProgressiveBlurEngine.apply(this, isTopEdge)
        appliedForWidth = width
        appliedForHeight = height
        shaderDirty = true
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        shaderDirty = true
        if (w != oldw || h != oldh) applyNativeIfNeeded()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!stripEnabled || !effectiveVisible || verificationSuspended || !alphaGateOpen() || width <= 0 || height <= 0) return
        // Pure progressive blur: OplusRenderEffect background blur already drew behind us; omit white tint sheet.
        if (pureBlur && blurActive) return
        if (shaderDirty) {
            shaderDirty = false
            val cols = if (blurActive) sheetColors else fallbackColors
            val pos = if (blurActive) sheetPositions else fallbackPositions
            sheetPaint.shader = if (cols.size >= 2) {
                val y0 = if (isTopEdge) 0f else 0f
                val y1 = height.toFloat()
                LinearGradient(0f, y0, 0f, y1, cols, pos, Shader.TileMode.CLAMP)
            } else null
        }
        if (sheetPaint.shader != null) {
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), sheetPaint)
        }
    }

    companion object {
        private const val ALPHA_VISIBLE_THRESHOLD = 0.005f
    }
}

/**
 * Compose wrapper for a progressive blur band. Touch-transparent, accessibility-hidden, and alpha can
 * be driven from a draw-phase lambda via [alphaProvider] (no per-frame recomposition while scrolling).
 */
@Composable
fun ProgressiveEdgeBlurBand(
    isTopEdge: Boolean,
    height: Dp,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    alphaProvider: (() -> Float)? = null,
    cleanBlur: Boolean = false,
) {
    val colors = LocalCouiColors.current
    val baseColorInt = colors.backgroundWithCard.toArgb()
    val dark = colors.isDark
    val stripHolder = remember { arrayOfNulls<ProgressiveBlurStripView>(1) }

    val blurColors: IntArray
    val blurPos: FloatArray
    val fbColors: IntArray
    val fbPos: FloatArray
    if (isTopEdge) {
        if (dark) {
            // COUI 17 TopAppBarGlow GRADIENT_DARK_ALPHA = 0.4 over window background; clear at inner boundary.
            blurColors = intArrayOf(
                ((0.40f * 255f).toInt() shl 24) or (baseColorInt and 0x00FFFFFF),
                baseColorInt and 0x00FFFFFF,
            )
            blurPos = floatArrayOf(0f, 1f)
        } else {
            // COUI light TopAppBarGlow (top-origin): alpha 1 at y=0, 0.7 at 0.6H, 0 at y=H.
            blurColors = intArrayOf(
                ((0.92f * 255f).toInt() shl 24) or (baseColorInt and 0x00FFFFFF),
                ((0.65f * 255f).toInt() shl 24) or (baseColorInt and 0x00FFFFFF),
                baseColorInt and 0x00FFFFFF,
            )
            blurPos = floatArrayOf(0f, 0.6f, 1f)
        }
        // No native blur: restrained, translucent thin veil (never an opaque white wash).
        val a0 = if (dark) 0.52f else 0.42f
        val a1 = if (dark) 0.18f else 0.13f
        fbColors = intArrayOf(
            ((a0 * 255f).toInt() shl 24) or (baseColorInt and 0x00FFFFFF),
            ((a1 * 255f).toInt() shl 24) or (baseColorInt and 0x00FFFFFF),
            baseColorInt and 0x00FFFFFF,
        )
        fbPos = floatArrayOf(0f, 0.42f, 0.86f)
    } else {
        // Bottom COUI BtmNavGradientOverlay-inspired fade (alpha 0 -> 0.8 over blurred backdrop)
        val bAlpha = if (dark) 0.58f else 0.72f
        blurColors = intArrayOf(
            baseColorInt and 0x00FFFFFF,
            ((bAlpha * 255f).toInt() shl 24) or (baseColorInt and 0x00FFFFFF),
        )
        blurPos = floatArrayOf(0f, 1f)
        val a0 = if (dark) 0.56f else 0.44f
        val a1 = if (dark) 0.18f else 0.13f
        fbColors = intArrayOf(
            baseColorInt and 0x00FFFFFF,
            ((a1 * 255f).toInt() shl 24) or (baseColorInt and 0x00FFFFFF),
            ((a0 * 255f).toInt() shl 24) or (baseColorInt and 0x00FFFFFF),
        )
        fbPos = floatArrayOf(0f, 0.48f, 1f)
    }

    val remembered = remember(isTopEdge, dark, enabled, baseColorInt) {
        ProgressiveBlurStripViewConfig(blurColors, blurPos, fbColors, fbPos)
    }

    AndroidView(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .graphicsLayer {
                val a = if (enabled) (alphaProvider?.invoke() ?: 1f).coerceIn(0f, 1f) else 0f
                alpha = a
                // Draw-phase alpha gate: removes/re-attaches the native RenderEffect at 0.005
                // without introducing a single extra Compose recomposition.
                stripHolder[0]?.setDisplayAlpha(a)
            },
        factory = { ctx ->
            ProgressiveBlurStripView(
                context = ctx,
                isTopEdge = isTopEdge,
                initialAlpha = if (enabled && alphaProvider == null) 1f else 0f,
            ).apply {
                setPureBlur(cleanBlur)
                stripHolder[0] = this
            }
        },
        update = { v ->
            stripHolder[0] = v
            if (!enabled) {
                v.setDisplayAlpha(0f)
            } else if (alphaProvider == null) {
                v.setDisplayAlpha(1f)
            }
            v.setPureBlur(cleanBlur)
            v.configure(
                enabled = enabled,
                blurSheetColors = remembered.bc,
                blurSheetPositions = remembered.bp,
                fallbackSheetColors = remembered.fc,
                fallbackSheetPositions = remembered.fp,
            )
        },
    )
}

private data class ProgressiveBlurStripViewConfig(
    val bc: IntArray,
    val bp: FloatArray,
    val fc: IntArray,
    val fp: FloatArray,
)
