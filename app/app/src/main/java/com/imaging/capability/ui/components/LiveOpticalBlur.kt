package com.imaging.capability.ui.components

import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Build
import androidx.compose.ui.graphics.asComposeRenderEffect
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * High-performance, zero-allocation live GPU optical blur for API 31+ (Android 12–16 / ColorOS 17).
 *
 * Unlike static PixelCopy snapshots that fade alpha over a sharp page (producing double-vision
 * ghosting and 40–100 ms capture latency), this applies HWUI hardware `RenderEffect.createBlurEffect`
 * directly to the live underlying page container, ramping blur radius continuously from 0 px to
 * [maxRadiusPx] in lockstep with the morph spring and predictive-back finger drag.
 *
 * Each integer pixel radius is lazily cached once in an array, so 120 Hz animations allocate zero
 * objects per frame and incur 0 ms GPU overhead when [progress] is at rest (0f).
 */
internal class LiveOpticalBlurCache(maxRadiusPx: Int) {
    val maxRadiusPx: Int = maxRadiusPx.coerceIn(1, 96)
    private val cache = arrayOfNulls<androidx.compose.ui.graphics.RenderEffect>(this.maxRadiusPx + 1)
    private val decalCache = arrayOfNulls<androidx.compose.ui.graphics.RenderEffect>(this.maxRadiusPx + 1)
    private val androidCache = arrayOfNulls<RenderEffect>(this.maxRadiusPx + 1)

    fun decalEffectForProgress(progress: Float): androidx.compose.ui.graphics.RenderEffect? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        val radius = opticalBlurRadiusPx(progress, maxRadiusPx)
        if (radius <= 0) return null
        var existing = decalCache[radius]
        if (existing == null) {
            existing = RenderEffect.createBlurEffect(
                radius.toFloat(),
                radius.toFloat(),
                Shader.TileMode.DECAL,
            ).asComposeRenderEffect()
            decalCache[radius] = existing
        }
        return existing
    }

    /**
     * Native `android.graphics.RenderEffect` for individual floating Views (`GalleryBottomBarHost`,
     * circular icon buttons). Uses [Shader.TileMode.DECAL] instead of `CLAMP` so bright dual-pole
     * circular rims fade cleanly to transparent outside bounds (zero vertical spikes on circles).
     */
    fun androidEffectForProgress(progress: Float): RenderEffect? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        val radius = opticalBlurRadiusPx(progress, maxRadiusPx)
        if (radius <= 0) return null
        var existing = androidCache[radius]
        if (existing == null) {
            existing = RenderEffect.createBlurEffect(
                radius.toFloat(),
                radius.toFloat(),
                Shader.TileMode.DECAL,
            )
            androidCache[radius] = existing
        }
        return existing
    }

    fun effectForProgress(progress: Float): androidx.compose.ui.graphics.RenderEffect? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        val radius = opticalBlurRadiusPx(progress, maxRadiusPx)
        if (radius <= 0) return null
        var existing = cache[radius]
        if (existing == null) {
            existing = RenderEffect.createBlurEffect(
                radius.toFloat(),
                radius.toFloat(),
                Shader.TileMode.CLAMP,
            ).asComposeRenderEffect()
            cache[radius] = existing
        }
        return existing
    }
}

/**
 * Combines a modal surface's open progress (`0..1`), active predictive-back drag progress (`0..1`),
 * and optional frozen post-commit multiplier (`commitBlurRatio` in `(0..1]`) into one strictly
 * continuous blur driver:
 * - Open / rest (`backDragProgress == 0`, `commitBlurRatio == 1`): tracks `open` (`0 -> 1`).
 * - Predictive-back drag (`backDragProgress: 0 -> 1`): smoothly sharpens background (`0.82 -> 0.22`).
 * - Predictive-back commit: freezes `commitBlurRatio = currentBlurP / currentOpen` at release so
 *   blur continues monotonically down to 0 with ZERO upward jump!
 */
internal fun unifiedModalBlurProgress(
    open: Float,
    backDragProgress: Float,
    commitBlurRatio: Float = 1f,
): Float {
    val o = open.coerceIn(0f, 1f)
    if (o <= 0.001f) return 0f
    val ratio = commitBlurRatio.coerceIn(0f, 1f)
    if (ratio < 0.999f) {
        return (o * ratio).coerceIn(0f, 1f)
    }
    val d = backDragProgress.coerceIn(0f, 1f)
    if (d <= 0.001f) return o
    // C1-smooth from 1.000 at d=0 down to 0.360 at d=1 (~28px -> ~10px @ 3.5x), keeping a
    // clearly perceptible optical defocus even at full predictive-back pull before gliding to 0.
    val dragFactor = 1.0f - 0.64f * smoothStep(0f, 1f, d)
    return minOf(o, o * dragFactor).coerceIn(0f, 1f)
}

/**
 * Perceptually smooth optical defocus radius curve (0 px at rest, monotonic up to [maxRadiusPx]).
 *
 * Uses continuous 1 px granularity across the ENTIRE [0..1] range (no flat top plateau) so
 * predictive-back finger drag immediately sharpens every background card and title in lockstep.
 */
internal fun opticalBlurRadiusPx(progress: Float, maxRadiusPx: Int): Int {
    val p = progress.coerceIn(0f, 1f)
    if (p <= 0.004f || maxRadiusPx <= 0) return 0
    val raw = maxRadiusPx * p.pow(0.84f)
    return raw.roundToInt().coerceIn(0, maxRadiusPx)
}

/** Subtle depth-of-field recede scale on the underlying live page during modal open/close. */
internal fun opticalDepthScale(progress: Float): Float {
    val p = progress.coerceIn(0f, 1f)
    return 1f - 0.028f * smoothStep(0f, 1f, p)
}

/**
 * Recommended maximum GPU Gaussian blur radius for the live background behind floating glass cards.
 * Calibrated at ~8.0 dp (~28 px @ 3.5x) so it delivers soft optical bokeh at rest and ~10 px at
 * full predictive-back pull, while keeping a crisp 2× depth separation against the thick ~56–62 px
 * frosted acrylic glass inside Settings & Dialog cards.
 */
internal fun defaultOpticalBlurMaxPx(density: Float): Int =
    (8.0f * density.coerceAtLeast(1f)).roundToInt().coerceIn(22, 30)
