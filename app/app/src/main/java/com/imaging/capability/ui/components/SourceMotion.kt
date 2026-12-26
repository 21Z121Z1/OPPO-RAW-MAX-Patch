package com.imaging.capability.ui.components

import android.animation.ValueAnimator
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.Choreographer
import androidx.activity.BackEventCompat
import androidx.activity.OnBackPressedCallback
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** The visible outline is independent of the aspect ratio of the content it reveals. */
internal data class SurfaceFrame(
    val cx: Float, val cy: Float, val width: Float, val height: Float,
    val corner: Float, val open: Float, val sourceScale: Float = 1f,
    val blur: Float = open,
) {
    fun rect() = Rect((cx - width / 2).roundToInt(), (cy - height / 2).roundToInt(),
        (cx + width / 2).roundToInt(), (cy + height / 2).roundToInt())

    fun contentScale(w: Float, h: Float) = max(width / w, height / h).coerceAtLeast(.01f)
    // Keep photographs and list pixels on screen longer on the way back. The three ramps overlap
    // continuously, so there is never a frame where source, surface and content are all invisible.
    val contentAlpha get() = smoothStep(.16f, .46f, open)
    val surfaceAlpha get() = smoothStep(.002f, .11f, open)
    val sourceAlpha get() = 1f - smoothStep(.005f, .115f, open)

    companion object {
        fun of(r: Rect, radius: Float, open: Float) = SurfaceFrame(
            r.exactCenterX(), r.exactCenterY(), r.width().toFloat(), r.height().toFloat(), radius, open)
    }
}

internal fun smoothStep(low: Float, high: Float, value: Float): Float {
    val t = ((value - low) / (high - low)).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

/**
 * Geometry-driven handoff between a morphing shell and its resting source button.
 *
 * `f.open` converges on a different spring rate from width/position, so driving shell rim, icon
 * and real-button alpha from `open` desynchronises them at the landing. All curves here are
 * functions of the physical origin error `err` (px) so a shell's fill, rim and icon hand over as
 * one piece, and the morph icon / real-button icon crossfade with complementary alpha.
 */
internal object SourceHandoff {
    /**
     * Continuous shell landing scale shared by the glass layer, clipped panel content and
     * adhering icon. Replaces the hard `if (open < 0.14) sourceScale else 1` switch that caused a
     * multi-pixel size step on the frame `open` crossed 0.14 (close landing impulse starts at 0.16).
     */
    fun morphShellScale(f: SurfaceFrame): Float {
        val w = 1f - smoothStep(0.06f, 0.22f, f.open)
        return 1f + (f.sourceScale - 1f) * w
    }

    /**
     * Convergence factor pulling the adhering icon onto the exact resting source icon position and
     * scale. Reaches 1.0 at err <= 3.2 dp, strictly inside sourceButtonAlpha's outer edge (2.4 dp),
     * so whenever both the real and morph icons are simultaneously visible they are pixel-concentric
     * (zero two-position ghosting during the alpha crossfade).
     */
    fun sourceIconConverge(errPx: Float, density: Float): Float {
        if (errPx.isNaN()) return 0f
        val d = density.coerceAtLeast(0.5f)
        return 1f - smoothStep(3.2f * d, 8.0f * d, errPx)
    }

    fun originErrorPx(f: SurfaceFrame, origin: Rect): Float = originErrorPx(
        f, origin.left.toFloat(), origin.top.toFloat(), origin.right.toFloat(), origin.bottom.toFloat(),
    )

    fun originErrorPx(f: SurfaceFrame, left: Float, top: Float, right: Float, bottom: Float): Float {
        val ox = (left + right) * 0.5f
        val oy = (top + bottom) * 0.5f
        return maxOf(
            abs(f.cx - ox),
            abs(f.cy - oy),
            abs(f.width - (right - left)) * 0.5f,
            abs(f.height - (bottom - top)) * 0.5f,
        )
    }

    /**
     * Strict outer-edge + corner error between [f] and the resting circular [origin] button.
     * Unlike [originErrorPx] (where center offset and half-size delta can add up to 2x on one edge),
     * every visible edge (left, top, right, bottom) AND corner radius must converge within the
     * threshold before swapping between the morph shell and the real native control.
     */
    fun boundaryErrorPx(f: SurfaceFrame, origin: Rect): Float = boundaryErrorPx(
        f, origin.left.toFloat(), origin.top.toFloat(), origin.right.toFloat(), origin.bottom.toFloat(),
    )

    fun boundaryErrorPx(f: SurfaceFrame, left: Float, top: Float, right: Float, bottom: Float): Float {
        val hw = f.width * 0.5f
        val hh = f.height * 0.5f
        val originCorner = minOf(right - left, bottom - top) * 0.5f
        return maxOf(
            abs((f.cx - hw) - left),
            abs((f.cx + hw) - right),
            abs((f.cy - hh) - top),
            abs((f.cy + hh) - bottom),
            abs(f.corner - originCorner),
        )
    }

    /** Real source button visibility: 1 when coincident with trigger, 0 once separated. */
    fun sourceButtonAlpha(errPx: Float, density: Float): Float {
        val d = density.coerceAtLeast(0.5f)
        return 1f - smoothStep(0.9f * d, 2.4f * d, errPx)
    }

    /** Morph-side departure progress in [0, 1]; exact complement of [sourceButtonAlpha]. */
    fun sourceDepartureAlpha(errPx: Float, density: Float): Float =
        1f - sourceButtonAlpha(errPx, density)

    /**
     * Sub-pixel binary landing handoff threshold (~1.05 px on 3.5x displays): guarantees every
     * silhouette edge, corner, rim and icon pixel matches within ~1 px on the swap frame so the
     * final closing frame has zero visible teleport or stutter.
     */
    const val BINARY_LANDING_ERR_DP: Float = 0.30f

    fun binaryRealSourceAlpha(boundaryErrPx: Float, density: Float): Float =
        if (boundaryErrPx <= BINARY_LANDING_ERR_DP * density.coerceAtLeast(0.5f)) 1f else 0f

    // ---- About native-material landing handoff (driven by outline origin error errPx) ----
    // BLUR_TRANSPARENT_BUTTON (OVERLAY + LUMINOSITY color filters) renders distorted pixels when its
    // RenderNode is composited at fractional alpha (measured on PMA110: fill 101 -> 122 overshoot,
    // icon 233 -> 156 dip). Never attenuate native material alpha or scale:
    // - real "(i)" and replica disc alphas are strictly binary {0f, 1f} and mutually exclusive;
    // - lock release is driven by outline error errPx (NOT the staggered `open` spring), so every
    //   binary toggle frame lies deep inside the exact-origin lock zone (2.4 dp toggle vs 7.5 dp lock);
    // - icon crossfade and cover crossfade are time-separated: icon reaches full strength 1f before
    //   the solid cover starts revealing the native replica, and holds 1f across the whole cover fade.

    const val REAL_SOURCE_TOGGLE_ERR_DP: Float = 2.4f

    fun aboutRealSourceAlpha(errPx: Float, density: Float): Float =
        if (errPx <= REAL_SOURCE_TOGGLE_ERR_DP * density) 1f else 0f

    fun aboutLandingDiscAlpha(errPx: Float, density: Float): Float =
        if (errPx > REAL_SOURCE_TOGGLE_ERR_DP * density && errPx <= 54f * density) 1f else 0f

    /**
     * Linear SRC_OVER cover fading the About page surface directly over the full-silhouette native
     * frosted shell. Starts strictly after the binary real-source swap (3.5 dp > 2.4 dp) and
     * reaches opaque 1.0 before the native morph shell turns off (40 dp < 54 dp).
     */
    fun aboutShellCoverAlpha(errPx: Float, density: Float): Float =
        smoothStep(3.5f * density, 40f * density, errPx)

    /**
     * Subtle mid-flight edge rim that appears ONLY after the opaque page cover has replaced the
     * native morph shell's own OplusMaterialEdge glow, and fades away cleanly before full-screen settle.
     */
    fun aboutSourceRimAlpha(errPx: Float, density: Float, open: Float): Float {
        val coverA = aboutShellCoverAlpha(errPx, density)
        return smoothStep(0.65f, 1.0f, coverA) * (1f - smoothStep(0.86f, 0.98f, open))
    }

    fun aboutAdheringIconAlpha(errPx: Float, density: Float): Float =
        if (errPx <= REAL_SOURCE_TOGGLE_ERR_DP * density) 0f
        else 1f - smoothStep(40f * density, 130f * density, errPx)

    fun aboutIconOriginLock(errPx: Float, density: Float): Float =
        1f - smoothStep(7.5f * density, 40f * density, errPx)

    fun aboutIconLift(errPx: Float, density: Float): Float =
        smoothStep(16f * density, 110f * density, errPx)

    fun aboutIconScale(errPx: Float, density: Float): Float =
        1f + 0.14f * aboutIconLift(errPx, density)

    data class LandingDiscSpec(val cx: Float, val cy: Float, val side: Float, val alpha: Float)

    data class MorphShellSpec(
        val cx: Float,
        val cy: Float,
        val width: Float,
        val height: Float,
        val corner: Float,
        val alpha: Float,
    )

    /**
     * Full-silhouette geometry for the native frosted About morph shell. Matches the exact
     * `(cx, cy, width, height, corner)` of the morphing About page on every active frame so the
     * frosted glass and the fading page cover share ONE silhouette (zero circle-inside-rect double
     * contour).
     */
    fun aboutMorphShellSpec(f: SurfaceFrame, errPx: Float, density: Float): MorphShellSpec {
        val alpha = aboutLandingDiscAlpha(errPx, density)
        val s = morphShellScale(f)
        val w = (f.width * s).coerceAtLeast(2f)
        val h = (f.height * s).coerceAtLeast(2f)
        val cr = (f.corner * s).coerceIn(0f, minOf(w, h) * 0.5f)
        return MorphShellSpec(f.cx, f.cy, w, h, cr, alpha)
    }

    fun aboutLandingDiscSpec(
        f: SurfaceFrame, originCx: Float, originCy: Float, originSize: Float,
        errPx: Float, density: Float,
    ): LandingDiscSpec {
        val alpha = aboutLandingDiscAlpha(errPx, density)
        val free = aboutShellCoverAlpha(errPx, density)
        val shellSide = minOf(f.width, f.height) * morphShellScale(f)
        val side = originSize + (shellSide - originSize) * free
        val cx = originCx + (f.cx - originCx) * free
        val cy = originCy + (f.cy - originCy) * free
        return LandingDiscSpec(cx, cy, side, alpha)
    }
}

/** Sample the interrupted animation once. Every point on the drag is reversible, including zero. */
internal fun previewFrame(
    start: SurfaceFrame, p: Float, dx: Float, dy: Float, right: Boolean,
    screenWidth: Float, screenHeight: Float, density: Float,
): SurfaceFrame {
    val progress = p.coerceIn(0f, 1f)
    if (progress == 0f) return start
    val amount = progress * (1.8f - .8f * progress)
    val margin = 8f * density * amount
    // A small direction-dependent strain lives in the clip, never in text or photo pixels.
    val vertical = kotlin.math.tanh((abs(dy) / (density * 112f)).toDouble()).toFloat()
    val strain = (.012f - .022f * vertical) * amount
    val w = start.width * (1f - .15f * amount + strain)
    val h = start.height * (1f - .15f * amount - strain)
    val sign = if (right) -1f else 1f
    // Smooth resistance near each boundary, without dead zones or a discrete "edge return" state.
    fun follow(distance: Float, room: Float): Float {
        if (room <= 0f) return 0f
        return room * kotlin.math.tanh((distance / room).toDouble()).toFloat()
    }
    val xRoom = (if (right) start.cx else screenWidth - start.cx) - w * .5f - margin
    val yRoom = (if (dy < 0) start.cy else screenHeight - start.cy) - h * .5f - margin
    // Ramp the positional pull in with progress. Without this, an overlay start that is not
    // full-screen (e.g. the 1356px settings panel, 42px horizontal room) would jump up to ~42px
    // at p=1e-7 whenever the first progress event already carries a non-zero touch delta.
    val pull = smoothStep(0f, .05f, progress)
    val x = sign * follow(max(0f, dx * sign) * .40f + amount * density * 6f, xRoom) * pull
    // Both positional axes must leave zero together. x was ramped by pull in the first pass;
    // y still jumped to its full follow target at p≈.01 for a diagonal/vertical drag (an 8–14px
    // shell jump before the radius/size visibly moved). Ramp the final y displacement with the
    // same pull; the follow() room/cap remains the soft boundary for larger progress.
    val y = follow(dy * .45f, min(yRoom, amount * screenHeight * .135f)) * pull
    val corner = min(min(w, h) / 2f, start.corner + (32f * density - start.corner) * (1f - (1f - amount) * (1f - amount)))
    // A new grab can occur during the source's landing pulse. Ease its pressure away with
    // progress so a reversal to zero restores the exact scale under the finger.
    val scale = start.sourceScale + (1f - start.sourceScale) * smoothStep(0f, .20f, progress)
    // Per-surface background optical blur sharpens smoothly from start.blur down to 0.36x
    // (~28px -> ~10px @ 3.5x) in lockstep with finger pull, while ramping dx with `pull` so
    // an initial progress event carrying a synthetic touch delta never causes a 1-frame cliff.
    val pullP = (abs(dx) / (screenWidth * .28f).coerceAtLeast(1f)).coerceIn(0f, 1f)
    val blurDrag = max(progress, pullP * pull)
    val blurFactor = 1f - .64f * smoothStep(0f, 1f, blurDrag)
    val blur = (start.blur * blurFactor).coerceIn(0f, 1f)
    return SurfaceFrame(start.cx + x, start.cy + y, w, h, corner, start.open * (1f - .13f * amount), scale, blur)
}

/**
 * Closed-form damped harmonic oscillator for one axis. Position and its first derivative are
 * evaluated exactly for under-damped, critically damped and over-damped regimes, so the result
 * is independent of the display refresh rate and never accumulates Euler error.
 */
internal class AnalyticSpringAxis(
    val from: Float,
    val to: Float,
    val initialVelocity: Float,
    val zeta: Float,
    val omega: Float,
) {
    private val d = from.toDouble() - to.toDouble()
    private val v = initialVelocity.toDouble()
    private val z = zeta.toDouble()
    private val w = omega.toDouble().coerceAtLeast(1e-4)
    private val a = z * w
    /** 0 = under-damped, 1 = critically damped, 2 = over-damped. */
    private val regime: Int = when {
        abs(z - 1.0) <= 1e-4 -> 1
        z < 1.0 -> 0
        else -> 2
    }
    private val wd: Double = when (regime) {
        0 -> w * sqrt((1.0 - z * z).coerceAtLeast(0.0))
        2 -> w * sqrt((z * z - 1.0).coerceAtLeast(0.0))
        else -> w
    }
    private val rSlow = -a + wd
    private val rFast = -a - wd
    private val cSlow: Double
    private val cFast: Double

    init {
        if (regime == 2) {
            val den = rSlow - rFast
            cSlow = (v - rFast * d) / den
            cFast = d - cSlow
        } else {
            cSlow = 0.0
            cFast = 0.0
        }
    }

    fun positionAt(t: Double): Double = when (regime) {
        0 -> {
            val e = exp(-a * t)
            to + e * (d * cos(wd * t) + ((v + a * d) / wd) * sin(wd * t))
        }
        1 -> {
            val e = exp(-w * t)
            to + e * (d + (v + w * d) * t)
        }
        else -> to + cSlow * exp(rSlow * t) + cFast * exp(rFast * t)
    }

    fun velocityAt(t: Double): Double = when (regime) {
        0 -> {
            val e = exp(-a * t)
            e * (v * cos(wd * t) - ((a * v + w * w * d) / wd) * sin(wd * t))
        }
        1 -> {
            val e = exp(-w * t)
            e * (v - w * (v + w * d) * t)
        }
        else -> cSlow * rSlow * exp(rSlow * t) + cFast * rFast * exp(rFast * t)
    }

    fun position(tSec: Float): Float = positionAt(tSec.toDouble()).toFloat()
    fun velocity(tSec: Float): Float = velocityAt(tSec.toDouble()).toFloat()
}

/** Forward-mode local tangent: value and derivative with respect to real elapsed seconds. */
private data class Tangent(val v: Double, val d: Double) {
    operator fun plus(o: Tangent) = Tangent(v + o.v, d + o.d)
    operator fun minus(o: Tangent) = Tangent(v - o.v, d - o.d)
    operator fun times(o: Tangent) = Tangent(v * o.v, d * o.v + v * o.d)
    operator fun times(k: Double) = Tangent(v * k, d * k)
    operator fun div(o: Tangent): Tangent {
        val inv = 1.0 / o.v
        return Tangent(v * inv, (d * o.v - v * o.d) * inv * inv)
    }
}

private fun constant(v: Double) = Tangent(v, 0.0)

/** Ties are resolved by the right-hand derivative so moving bounds stay directionally correct. */
private fun tangentMin(a: Tangent, b: Tangent): Tangent = when {
    a.v < b.v -> a
    b.v < a.v -> b
    a.d <= b.d -> a
    else -> b
}

private fun tangentMax(a: Tangent, b: Tangent): Tangent = when {
    a.v > b.v -> a
    b.v > a.v -> b
    a.d >= b.d -> a
    else -> b
}

private fun tangentClamp(x: Tangent, lo: Tangent, hi: Tangent): Tangent =
    tangentMax(lo, tangentMin(x, hi))

private fun axisOf(f: SurfaceFrame, i: Int): Float = when (i) {
    0 -> f.cx
    1 -> f.cy
    2 -> f.width
    3 -> f.height
    4 -> f.corner
    else -> f.open
}

private data class LandingInfo(val sec: Double, val timeNorm: Float, val intensity: Float)

private data class ScaleDynamics(
    val before: AnalyticSpringAxis,
    val after: AnalyticSpringAxis?,
    val impactSec: Double,
)

/** A phase describes how open the surface is. Each geometric channel is an analytic damped spring. */
internal class SurfacePath(
    private val from: SurfaceFrame, private val to: SurfaceFrame,
    private val velocity: FloatArray, private val density: Float,
    private val screenWidth: Float = 0f, private val screenHeight: Float = 0f,
    private val viewportPortrait: Boolean? = null,
    private val blurVelocity: Float = 0f,
) {
    private val closing = to.open == 0f
    private val returnMix: Double =
        if (!closing && to.open >= .999f) smoothStep(.55f, .85f, from.open).toDouble() else 0.0
    private val returning = returnMix > 0.0
    private val portrait = viewportPortrait ?: (if (screenWidth > 0f && screenHeight > 0f) {
        screenHeight >= screenWidth
    } else {
        from.height + to.height >= from.width + to.width
    })

    private fun openingOmega(i: Int): Double = when (i) {
        0 -> if (portrait) 19.2 else 18.0
        1 -> if (portrait) 18.0 else 19.2
        2 -> if (portrait) 18.8 else 17.6
        3 -> if (portrait) 17.6 else 18.8
        4 -> 18.4
        else -> 18.6
    }.toDouble()

    private fun closingOmega(i: Int): Double = when (i) {
        0 -> if (portrait) 20.4 else 19.8
        1 -> if (portrait) 19.8 else 20.4
        2 -> if (portrait) 17.8 else 21.0
        3 -> if (portrait) 21.0 else 17.8
        4 -> 19.8
        else -> 20.0
    }.toDouble()

    private val springs: Array<AnalyticSpringAxis> = Array(6) { i ->
        val start = axisOf(from, i)
        val end = axisOf(to, i)
        val v = if (i < velocity.size) velocity[i] else 0f
        when {
            closing -> AnalyticSpringAxis(start, end, v, 1.0f, closingOmega(i).toFloat())
            returning -> {
                val mix = returnMix
                val zeta = (.88 + (.92 - .88) * mix).toFloat()
                val omega = (openingOmega(i) + (24.0 - openingOmega(i)) * mix).toFloat()
                AnalyticSpringAxis(start, end, v, zeta, omega)
            }
            else -> AnalyticSpringAxis(start, end, v, .88f, openingOmega(i).toFloat())
        }
    }

    // Dedicated 7th analytic spring for background optical blur: critically damped with non-positive
    // initial velocity on close (so predictive-back commit or mid-cancel close NEVER swells blur
    // upward), and velocity-preserving on cancel/reopen so blur tracks the card seamlessly.
    private val blurSpring: AnalyticSpringAxis = when {
        closing -> AnalyticSpringAxis(from.blur, to.blur, min(blurVelocity, 0f), 1.0f, closingOmega(5).toFloat())
        returning -> {
            val mix = returnMix
            val zeta = (.88 + (.92 - .88) * mix).toFloat()
            val omega = (openingOmega(5) + (24.0 - openingOmega(5)) * mix).toFloat()
            AnalyticSpringAxis(from.blur, to.blur, blurVelocity, zeta, omega)
        }
        else -> AnalyticSpringAxis(from.blur, to.blur, blurVelocity, .88f, openingOmega(5).toFloat())
    }

    /** Real settling time from the slowest of the closed-form springs, clamped to [160, 720] ms. */
    val seconds: Float = measureConvergence()

    fun fromFrame(): SurfaceFrame = from
    fun toFrame(): SurfaceFrame = to

    private fun measureConvergence(): Float {
        val geomPos = .5 + (1.25 - .5) * returnMix
        val geomVel = 12.0 + (35.0 - 12.0) * returnMix
        val openPos = .002
        val openVel = .02 + (.05 - .02) * returnMix
        val step = .001
        var worst = 0.0
        for (i in 0..6) {
            val axis = if (i < 6) springs[i] else blurSpring
            val target = axis.to.toDouble()
            val pt = if (i >= 5) openPos else geomPos
            val vt = if (i >= 5) openVel else geomVel
            var lastOut = 0.0
            var n = 0
            while (n <= 720) {
                val t = n * step
                if (abs(axis.positionAt(t) - target) > pt || abs(axis.velocityAt(t)) > vt) lastOut = t
                n++
            }
            val required = lastOut + step
            if (required > worst) worst = required
        }
        return worst.coerceIn(.16, .72).toFloat()
    }

    private val landing: LandingInfo = computeLanding()

    /** Normalized trigger time of the landing impulse, or -1 for opening/cancel paths. */
    val impactTimeNorm: Float get() = landing.timeNorm
    /** Normalized arrival momentum in [.35, 1]; zero for opening/cancel paths. */
    val impactIntensity: Float get() = landing.intensity

    private fun computeLanding(): LandingInfo {
        if (!closing) return LandingInfo(0.0, -1f, 0f)
        val open = springs[5]
        val threshold = if (from.open > .16f) .16 else (from.open * .5f).toDouble()
        var sec = 0.0
        if (from.open > 0f && threshold > 0.0) {
            var previous = 0.0
            var found = -1.0
            val probe = .0005
            var k = 1
            while (k <= 2400) {
                val t = k * probe
                if (open.positionAt(t) <= threshold) {
                    var lo = previous
                    var hi = t
                    repeat(36) {
                        val mid = (lo + hi) * .5
                        if (open.positionAt(mid) > threshold) lo = mid else hi = mid
                    }
                    found = hi
                    break
                }
                previous = t
                k++
            }
            if (found < 0.0) found = seconds.toDouble() * .96
            sec = min(found, seconds.toDouble() * .96)
        }
        val arrival = max(0.0, -open.velocityAt(sec))
        val kick = max(0.0, -(if (5 < velocity.size) velocity[5] else 0f).toDouble())
        val drive = arrival + .75 * from.open.toDouble() + .55 * kick
        val normalized = ((drive - 2.65) / 2.0).coerceIn(0.0, 1.0)
        val intensity = (.35 + .65 * normalized).toFloat()
        val norm = (sec / seconds.toDouble()).coerceIn(0.0, .96).toFloat()
        return LandingInfo(sec, norm, intensity)
    }

    private val scaleDynamics: ScaleDynamics = buildScale()

    private fun buildScale(): ScaleDynamics {
        if (!closing) {
            val axis = AnalyticSpringAxis(from.sourceScale, to.sourceScale, 0f, 1f, 32f)
            return ScaleDynamics(axis, null, 0.0)
        }
        val rest = to.sourceScale.toDouble()
        val before = AnalyticSpringAxis(from.sourceScale, to.sourceScale, 0f, 1f, 32f)
        val ti = landing.sec
        val xi = before.positionAt(ti)
        val vi = before.velocityAt(ti)
        val mix = ((landing.intensity - .35f) / .65f).coerceIn(0f, 1f).toDouble()
        val depth = .025 + .040 * mix
        // The impulse may only press the button toward rest-depth; an already compressed button
        // has less headroom, so a second landing can never multiply the compression.
        val additional = (xi - (rest - depth)).coerceAtLeast(0.0)
        val zetaS = .72
        val omegaS = 38.0
        val aS = zetaS * omegaS
        val wdS = omegaS * sqrt(1.0 - zetaS * zetaS)
        val tPeak = atan2(wdS, aS) / wdS
        val peak = exp(-aS * tPeak) * sin(wdS * tPeak)
        val impulse = if (peak > 1e-6) additional * wdS / peak else 0.0
        val after = AnalyticSpringAxis(xi.toFloat(), rest.toFloat(), (vi - impulse).toFloat(), zetaS.toFloat(), omegaS.toFloat())
        return ScaleDynamics(before, after, ti)
    }

    private fun sourceScaleAt(sec: Double): Double {
        val d = scaleDynamics
        val after = d.after
        return if (after != null && sec >= d.impactSec) {
            after.positionAt(sec - d.impactSec)
        } else {
            d.before.positionAt(sec)
        }
    }

    /**
     * C1 saturation on [lo, hi]. Identity while inside the safe corridor, a monotone Hermite
     * cushion toward each boundary, and a zero-slope plateau outside it. Boundaries and anchors
     * are tangents, so an animated window edge feeds its own velocity into the local derivative.
     */
    private fun softBound(
        x: Tangent, lo: Tangent, hi: Tangent, margin: Double, anchorLo: Double, anchorHi: Double,
    ): Tangent {
        val lv = lo.v
        val hv = hi.v
        val xv = x.v
        if (hv - lv <= 1e-9) return Tangent((lv + hv) * .5, (lo.d + hi.d) * .5)
        val ankleLo = tangentClamp(constant(anchorLo), lo, hi)
        val ankleHi = tangentClamp(constant(anchorHi), lo, hi)
        val kneeLo = tangentMin(ankleLo, lo + constant(margin))
        val kneeHi = tangentMax(ankleHi, hi - constant(margin))
        if (xv < lv) return lo
        if (xv > hv) return hi
        if (xv == lv) {
            val hasCushion = kneeLo.v > lv + 1e-7
            return if (!hasCushion && x.d > lo.d) x else lo
        }
        if (xv == hv) {
            val hasCushion = kneeHi.v < hv - 1e-7
            return if (!hasCushion && x.d < hi.d) x else hi
        }
        if (kneeLo.v > lv + 1e-7 && xv <= kneeLo.v) {
            val span = kneeLo - lo
            if (span.v <= 1e-9) return lo
            val t = (x - lo) / span
            val q = t * t * 2.0 - t * t * t
            return lo + span * q
        }
        if (xv < kneeHi.v) return x
        if (kneeHi.v >= hv - 1e-7) return x
        val span = hi - kneeHi
        if (span.v <= 1e-9) return hi
        val t = (x - kneeHi) / span
        val p = t + t * t - t * t * t
        return kneeHi + span * p
    }

    private fun clampOpen(x: Tangent): Tangent = when {
        x.v < 0.0 -> constant(0.0)
        x.v > 1.0 -> constant(1.0)
        x.v == 0.0 -> if (x.d > 0.0) x else constant(0.0)
        x.v == 1.0 -> if (x.d < 0.0) x else constant(1.0)
        else -> x
    }

    private fun clampCorner(c: Tangent, w: Tangent, h: Tangent): Tangent {
        val bound = tangentMin(w, h) * .5
        if (c.v < 0.0) return constant(0.0)
        if (c.v == 0.0 && c.d < 0.0) return constant(0.0)
        if (c.v > bound.v) return bound
        if (c.v == bound.v && c.d > bound.d) return bound
        return c
    }

    /** Raw closed-form pose and its exact local tangent, including soft window constraints. */
    private fun renderRaw(sec: Double): Array<Tangent> {
        val raw = Array(6) { i ->
            val axis = springs[i]
            Tangent(axis.positionAt(sec), axis.velocityAt(sec))
        }
        val open = clampOpen(raw[5])
        if (screenWidth > 0f && screenHeight > 0f) {
            val sw = screenWidth.toDouble()
            val sh = screenHeight.toDouble()
            val margin = 12.0 * density.toDouble()
            val loSize = 1.0
            val w = softBound(raw[2], constant(loSize), constant(sw), margin,
                minOf(from.width, to.width).toDouble(), maxOf(from.width, to.width).toDouble())
            val h = softBound(raw[3], constant(loSize), constant(sh), margin,
                minOf(from.height, to.height).toDouble(), maxOf(from.height, to.height).toDouble())
            val halfW = w * .5
            val halfH = h * .5
            val cx = softBound(raw[0], halfW, constant(sw) - halfW, margin,
                minOf(from.cx, to.cx).toDouble(), maxOf(from.cx, to.cx).toDouble())
            val cy = softBound(raw[1], halfH, constant(sh) - halfH, margin,
                minOf(from.cy, to.cy).toDouble(), maxOf(from.cy, to.cy).toDouble())
            val corner = clampCorner(raw[4], w, h)
            return arrayOf(cx, cy, w, h, corner, open)
        }
        val w = tangentMax(raw[2], constant(1.0))
        val h = tangentMax(raw[3], constant(1.0))
        val corner = clampCorner(raw[4], w, h)
        return arrayOf(raw[0], raw[1], w, h, corner, open)
    }

    private fun tailWeight(t: Float): Float = if (t <= .98f) 0f else smoothStep(.98f, 1f, t)

    fun sample(t: Float): SurfaceFrame {
        if (t <= 0f) return from
        if (t >= 1f) return to
        val sec = t.toDouble() * seconds.toDouble()
        val posed = renderRaw(sec)
        val r = tailWeight(t).toDouble()
        val keep = 1.0 - r
        fun channel(i: Int, end: Float): Float = (keep * posed[i].v + r * end.toDouble()).toFloat()
        var wf = channel(2, to.width)
        var hf = channel(3, to.height)
        var cxf = channel(0, to.cx)
        var cyf = channel(1, to.cy)
        var cf = channel(4, to.corner)
        val of = channel(5, to.open).coerceIn(0f, 1f)
        val blurRaw = clampOpen(Tangent(blurSpring.positionAt(sec), blurSpring.velocityAt(sec)))
        val bf = (keep * blurRaw.v + r * to.blur.toDouble()).toFloat().coerceIn(0f, 1f)
        if (screenWidth > 0f && screenHeight > 0f) {
            wf = wf.coerceIn(minOf(1f, screenWidth), screenWidth)
            hf = hf.coerceIn(minOf(1f, screenHeight), screenHeight)
            cxf = cxf.coerceIn(wf * .5f, (screenWidth - wf * .5f).coerceAtLeast(wf * .5f))
            cyf = cyf.coerceIn(hf * .5f, (screenHeight - hf * .5f).coerceAtLeast(hf * .5f))
        }
        cf = cf.coerceIn(0f, (min(wf, hf) * .5f).coerceAtLeast(0f))
        val sf = (keep * sourceScaleAt(sec) + r * to.sourceScale.toDouble()).toFloat()
        return SurfaceFrame(cxf, cyf, wf, hf, cf, of, sf, bf)
    }

    fun sampleAtSeconds(sec: Float): SurfaceFrame = sample(sec / seconds)

    /**
     * Instantaneous derivative of the rendered pose with respect to real time, in px/s. It is
     * the analytic spring derivative pushed through the local tangent of the window constraints,
     * including the velocity of moving center bounds and the final smooth tail.
     */
    fun velocityAt(t: Float): FloatArray {
        val tc = t.coerceIn(0f, 1f)
        if (tc >= 1f) return FloatArray(6)
        val sec = tc.toDouble() * seconds.toDouble()
        val posed = renderRaw(sec)
        val r = smoothStep(.98f, 1f, tc).toDouble()
        val drDt = if (tc <= .98f) 0.0 else {
            val u = ((tc - .98f) / .02f).coerceIn(0f, 1f).toDouble()
            6.0 * u * (1.0 - u) / .02
        }
        val drDs = drDt / seconds.toDouble()
        return FloatArray(6) { i ->
            val p = posed[i]
            val end = axisOf(to, i).toDouble()
            ((1.0 - r) * p.d + drDs * (end - p.v)).toFloat()
        }
    }

    /** Exact analytic derivative of [SurfaceFrame.blur] at normalized time [t] (in 1/s). */
    fun blurVelocityAt(t: Float): Float {
        val tc = t.coerceIn(0f, 1f)
        if (tc >= 1f) return 0f
        val sec = tc.toDouble() * seconds.toDouble()
        val p = clampOpen(Tangent(blurSpring.positionAt(sec), blurSpring.velocityAt(sec)))
        val r = smoothStep(.98f, 1f, tc).toDouble()
        val drDt = if (tc <= .98f) 0.0 else {
            val u = ((tc - .98f) / .02f).coerceIn(0f, 1f).toDouble()
            6.0 * u * (1.0 - u) / .02
        }
        val drDs = drDt / seconds.toDouble()
        return ((1.0 - r) * p.d + drDs * (to.blur.toDouble() - p.v)).toFloat()
    }
}

/**
 * Velocity used to start the path after a redirect/settle. A path in flight carries the exact
 * analytic derivative at the last rendered t (divided by the animation duration scale so it is
 * in real-time px/s). A drag has no path: its EMA-filtered input velocity is already correct and
 * the caller applies releaseVelocityDecay before asking. Exposed for JVM continuity tests.
 */
internal fun redirectVelocity(path: SurfacePath?, t: Float, durationScale: Float, fallback: FloatArray): FloatArray {
    if (path == null) return fallback.copyOf()
    val v = path.velocityAt(t.coerceIn(0f, 1f))
    val ds = durationScale.coerceAtLeast(.01f)
    for (i in v.indices) v[i] /= ds
    return v
}

/** Momentum fades while the finger rests before lifting; continuous instead of a 64ms cliff. */
internal fun releaseVelocityDecay(idleMs: Long): Float = when {
    idleMs <= 40L -> 1f
    idleMs >= 90L -> 0f
    else -> (90f - idleMs.toFloat()) / 50f
}

internal class SourceMotion(
    private val render: (SurfaceFrame) -> Unit,
    private val settled: (Boolean) -> Unit,
    var onLandingImpact: ((Float) -> Unit)?,
) : Choreographer.FrameCallback {
    constructor(
        render: (SurfaceFrame) -> Unit,
        settled: (Boolean) -> Unit = {},
    ) : this(render, settled, null)
    private val velocity = FloatArray(6)
    private var blurVelocity = 0f
    private var anchor: SurfaceFrame? = null
    private var path: SurfacePath? = null
    private var impactDelivered = false
    private var lastInput = 0L
    private var lastNs = 0L
    private var elapsed = 0f
    /** Normalized time of the last presented path frame and its duration scale. */
    private var lastT = 0f
    private var lastDurationScale = 1f
    private var screenWidth = 0f
    private var screenHeight = 0f
    var density = 1f
    var viewportPortrait: Boolean? = null
    val running get() = path != null
    var frame: SurfaceFrame? = null
        private set
    private val clock get() = Choreographer.getInstance()

    private fun currentDurationScale(): Float =
        if (Build.VERSION.SDK_INT >= 33) ValueAnimator.getDurationScale().coerceAtLeast(.01f) else 1f

    private fun SurfaceFrame.axis(i: Int) = when (i) {
        0 -> cx
        1 -> cy
        2 -> width
        3 -> height
        4 -> corner
        else -> open
    }

    private fun present(f: SurfaceFrame, seconds: Float, input: Boolean) {
        val previous = frame
        if (previous != null && seconds > 0f) {
            val safeSec = seconds.coerceAtLeast(.004f)
            for (i in velocity.indices) {
                val rate = (f.axis(i) - previous.axis(i)) / safeSec
                val limit = if (i == 5) 2.5f else 1600f * density
                velocity[i] = when {
                    seconds > .075f -> 0f
                    // Weight the newest frame more (was .42/.58): an 80ms deceleration used to
                    // release at up to 4.6x the last frame's speed, while a single-event flick
                    // kept only 58% of its travel rate.
                    input -> (velocity[i] * .25f + rate * .75f).coerceIn(-limit, limit)
                    else -> rate
                }
            }
            val blurRate = (f.blur - previous.blur) / safeSec
            blurVelocity = when {
                seconds > .075f -> 0f
                input -> (blurVelocity * .25f + blurRate * .75f).coerceIn(-3.0f, 3.0f)
                else -> blurRate
            }
        }
        frame = f
        render(f)
    }

    fun stop() {
        if (running) clock.removeFrameCallback(this)
        path = null
        anchor = null
        impactDelivered = false
        velocity.fill(0f)
        blurVelocity = 0f
    }

    fun clearFrame() {
        stop()
        frame = null
    }

    fun snap(f: SurfaceFrame) {
        stop()
        present(f, 0f, false)
    }

    fun grab() {
        stop()
        anchor = frame
        lastInput = SystemClock.uptimeMillis()
    }

    fun drag(p: Float, dx: Float, dy: Float, right: Boolean, width: Int, height: Int, density: Float) {
        if (!ValueAnimator.areAnimatorsEnabled()) return
        val origin = anchor ?: return
        this.density = density
        screenWidth = width.toFloat()
        screenHeight = height.toFloat()
        val f = previewFrame(origin, p, dx, dy, right, width.toFloat(), height.toFloat(), density)
        val now = SystemClock.uptimeMillis()
        present(f, (now - lastInput) * .001f, true)
        lastInput = now
    }

    fun settle(to: SurfaceFrame) {
        val start = frame
        val rawScale = if (Build.VERSION.SDK_INT >= 33) ValueAnimator.getDurationScale() else 1f
        if (start == null || start == to || !ValueAnimator.areAnimatorsEnabled() || rawScale == 0f) {
            snap(to)
            settled(to.open == 1f)
            return
        }
        if (anchor != null) {
            val idle = (SystemClock.uptimeMillis() - lastInput).coerceAtLeast(0L)
            val decay = releaseVelocityDecay(idle)
            if (decay < 1f) {
                for (i in velocity.indices) velocity[i] *= decay
                blurVelocity *= decay
            }
        }
        anchor = null
        val scheduled = running
        // If a path is already in flight (mid-open interrupt, cancel->commit, mid-close reopen),
        // start the replacement with the exact derivative of the pose currently on screen instead
        // of the previous frame's backward difference. Drag releases (anchor != null) keep the
        // input EMA velocity already decayed above.
        val prevPath = path
        if (prevPath != null) {
            redirectVelocity(prevPath, lastT, lastDurationScale, velocity).copyInto(velocity)
            blurVelocity = prevPath.blurVelocityAt(lastT) / lastDurationScale.coerceAtLeast(.01f)
        }
        path = SurfacePath(start, to, velocity.copyOf(), density, screenWidth, screenHeight, viewportPortrait, blurVelocity)
        impactDelivered = false
        elapsed = 0f
        lastT = 0f
        lastDurationScale = currentDurationScale()
        lastNs = System.nanoTime()
        if (!scheduled) clock.postFrameCallback(this)
    }

    /** Fires the landing impulse at most once per closing path; never for open/cancel paths. */
    internal fun triggerLandingImpact(active: SurfacePath, t: Float): Boolean {
        if (active.impactTimeNorm < 0f || impactDelivered || t < active.impactTimeNorm) return false
        impactDelivered = true
        onLandingImpact?.invoke(active.impactIntensity)
        return true
    }

    override fun doFrame(frameTimeNanos: Long) {
        val active = path ?: return
        val rawScale = if (Build.VERSION.SDK_INT >= 33) ValueAnimator.getDurationScale() else 1f
        if (!ValueAnimator.areAnimatorsEnabled() || rawScale == 0f) {
            val target = active.sample(1f)
            snap(target)
            settled(target.open == 1f)
            return
        }
        val scale = rawScale.coerceAtLeast(.01f)
        val dt = ((frameTimeNanos - lastNs) * 1e-9f).coerceIn(0f, .064f)
        lastNs = frameTimeNanos
        elapsed += dt / scale
        val t = if (active.seconds <= 0f) 1f else (elapsed / active.seconds).coerceIn(0f, 1f)
        lastT = t
        lastDurationScale = scale
        val pose = active.sample(t)
        present(pose, dt, false)
        if (active !== path) return
        triggerLandingImpact(active, t)
        if (t >= 1f) {
            path = null
            impactDelivered = false
            velocity.fill(0f)
            blurVelocity = 0f
            settled(pose.open == 1f)
        } else clock.postFrameCallback(this)
    }
}


/** AndroidX owns the gesture lifecycle, including key back on pre-34 and three-button devices. */
internal class SurfaceBackCallback(
    val start: () -> Unit,
    val progress: (Float, Float, Float, Boolean) -> Unit,
    val cancel: () -> Unit,
    val commit: () -> Unit,
) : OnBackPressedCallback(true) {
    private var x = 0f
    private var y = 0f
    private var samples = 0
    private var peak = 0f
    override fun handleOnBackStarted(backEvent: BackEventCompat) {
        samples = 0
        peak = 0f
        x = backEvent.touchX
        y = backEvent.touchY
        start()
    }
    override fun handleOnBackProgressed(backEvent: BackEventCompat) {
        samples++
        peak = max(peak, backEvent.progress)
        progress(backEvent.progress, backEvent.touchX - x, backEvent.touchY - y,
            backEvent.swipeEdge == BackEventCompat.EDGE_RIGHT)
    }
    private fun report(outcome: String) {
        android.util.Log.d("SurfaceMotion", "back $outcome events=$samples peak=$peak")
        samples = 0
        peak = 0f
    }
    override fun handleOnBackCancelled() { report("cancel"); cancel() }
    override fun handleOnBackPressed() { report("commit"); commit() }
}
