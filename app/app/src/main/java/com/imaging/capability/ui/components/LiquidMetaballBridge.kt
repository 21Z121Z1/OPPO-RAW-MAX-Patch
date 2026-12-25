package com.imaging.capability.ui.components

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.graphics.Path as ComposePath
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import com.imaging.capability.ui.material.SdfDropShadowDrawer
import androidx.compose.ui.geometry.Offset
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/**
 * Pure-Kotlin analytical solver for a viscous liquid metaball neck connecting a stationary
 * anchor circle (typically the adjacent rounded endcap of the bottom navigation capsule or the
 * source button's resting dock) to a moving rounded-rectangle [SurfaceFrame].
 *
 * Designed for 120 Hz open/close/predictive-back transitions:
 * - Evaluates the exact closest corner arc on the morphing rounded rect to the anchor circle.
 * - Computes C1-tangent contact points and concave cubic-Bezier meniscus handles whose waist
 *   thins smoothly with separation and pinches off cleanly before disappearing (zero snap).
 * - Zero allocations when writing into a pre-allocated [LiquidBridgeSolve] scratch buffer.
 */
internal class LiquidBridgeSolve {
    var visible: Boolean = false
    var strength: Float = 0f
    var ax: Float = 0f
    var ay: Float = 0f
    var ar: Float = 0f
    var bx: Float = 0f
    var by: Float = 0f
    var br: Float = 0f

    // Upper/left meniscus curve: a1 -> c1a, c1b -> b1
    var a1x: Float = 0f
    var a1y: Float = 0f
    var c1ax: Float = 0f
    var c1ay: Float = 0f
    var c1bx: Float = 0f
    var c1by: Float = 0f
    var b1x: Float = 0f
    var b1y: Float = 0f

    // Lower/right meniscus curve: b2 -> c2b, c2a -> a2
    var b2x: Float = 0f
    var b2y: Float = 0f
    var c2bx: Float = 0f
    var c2by: Float = 0f
    var c2ax: Float = 0f
    var c2ay: Float = 0f
    var a2x: Float = 0f
    var a2y: Float = 0f
}

internal object LiquidMetaballGeometry {
    // Tight stretch ceiling (18 dp vs 12 dp resting gap) so the morph meniscus ONLY whispers into
    // view during the brief separation/landing kiss right beside the bottom capsule.
    private const val MAX_STRETCH_DP = 18f
    private const val MAX_OPEN_WINDOW = 0.16f
    private const val SUBTLE_STRENGTH_SCALE = 0.42f

    /**
     * Resolve the anchor circle on [capsuleRect] facing [originRect] (left endcap for a left-side
     * trigger like Settings, right endcap for a right-side trigger like "+").
     */
    fun resolveCapsuleEndcap(capsuleRect: RectF, originCx: Float, out: FloatArray): Boolean {
        val w = capsuleRect.width()
        val h = capsuleRect.height()
        if (w <= 2f || h <= 2f) return false
        val r = min(w, h) * 0.5f
        val leftSide = originCx < capsuleRect.centerX()
        out[0] = if (leftSide) capsuleRect.left + r else capsuleRect.right - r
        out[1] = capsuleRect.centerY()
        out[2] = r
        return true
    }

    /**
     * Solve the viscous liquid neck between anchor circle `(anchorX, anchorY, anchorRadius)` and
     * moving rounded rect [frame]. Populates [out] in-place.
     */
    fun solve(
        anchorX: Float,
        anchorY: Float,
        anchorRadius: Float,
        frame: SurfaceFrame,
        density: Float,
        out: LiquidBridgeSolve,
    ): Boolean {
        val open = frame.open
        if (open <= 0.006f || open >= MAX_OPEN_WINDOW ||
            !anchorX.isFinite() || !anchorY.isFinite() || !anchorRadius.isFinite() ||
            !frame.cx.isFinite() || !frame.cy.isFinite() || !frame.width.isFinite() || !frame.height.isFinite() ||
            !frame.corner.isFinite() ||
            anchorRadius <= 1f || frame.width <= 2f || frame.height <= 2f
        ) {
            out.visible = false
            out.strength = 0f
            return false
        }

        val halfW = frame.width * 0.5f
        val halfH = frame.height * 0.5f
        val maxRB = min(halfW, halfH)
        if (maxRB <= 1f) {
            out.visible = false
            out.strength = 0f
            return false
        }
        val rB = frame.corner.coerceIn(1f, maxRB)
        val leftCore = frame.cx - halfW + rB
        val rightCore = frame.cx + halfW - rB
        val topCore = frame.cy - halfH + rB
        val bottomCore = frame.cy + halfH - rB

        // Closest circular corner/edge arc center on the moving rounded rectangle to the anchor.
        val bx = anchorX.coerceIn(min(leftCore, rightCore), maxOf(leftCore, rightCore))
        val by = anchorY.coerceIn(min(topCore, bottomCore), maxOf(topCore, bottomCore))

        val dx = bx - anchorX
        val dy = by - anchorY
        val d = hypot(dx.toDouble(), dy.toDouble()).toFloat()
        val rA = anchorRadius
        // No physical concave liquid neck exists when the morphing surface deeply overlaps or
        // swallows the anchor endcap (prevents degenerate/inverted midpoint ranges during collapse).
        val minCenterSep = maxOf(abs(rB - rA) + 2f, (rA + rB) * 0.45f, 1f)
        if (!d.isFinite() || d <= minCenterSep) {
            out.visible = false
            out.strength = 0f
            return false
        }

        val maxStretchPx = MAX_STRETCH_DP * density.coerceAtLeast(1f)
        val gap = d - rA - rB
        if (gap >= maxStretchPx) {
            out.visible = false
            out.strength = 0f
            return false
        }

        val stretchU = (gap.coerceAtLeast(0f) / maxStretchPx).coerceIn(0f, 1f)
        val openEnv = smoothStep(0.006f, 0.032f, open) * (1f - smoothStep(0.085f, MAX_OPEN_WINDOW, open))
        val distEnv = (1f - smoothStep(0f, 1f, stretchU)).pow(1.65f)
        val strength = (openEnv * distEnv * SUBTLE_STRENGTH_SCALE).coerceIn(0f, 1f)
        if (strength <= 0.015f) {
            out.visible = false
            out.strength = 0f
            return false
        }

        val ux = dx / d
        val uy = dy / d
        val nx = -uy
        val ny = ux

        // Narrower contact spread and slimmer waist keep the surface-tension kiss subtle.
        val spreadA = (0.62f + (0.22f - 0.62f) * stretchU).coerceIn(0.20f, 0.68f)
        val spreadB = (0.62f + (0.22f - 0.62f) * stretchU).coerceIn(0.20f, 0.68f)
        val cosA = cos(spreadA)
        val sinA = sin(spreadA)
        val cosB = cos(spreadB)
        val sinB = sin(spreadB)

        val a1x = anchorX + rA * (cosA * ux + sinA * nx)
        val a1y = anchorY + rA * (cosA * uy + sinA * ny)
        val a2x = anchorX + rA * (cosA * ux - sinA * nx)
        val a2y = anchorY + rA * (cosA * uy - sinA * ny)

        val b1x = bx + rB * (-cosB * ux + sinB * nx)
        val b1y = by + rB * (-cosB * uy + sinB * ny)
        val b2x = bx + rB * (-cosB * ux - sinB * nx)
        val b2y = by + rB * (-cosB * uy - sinB * ny)

        // Midpoint along the inter-surface gap and concave neck waist pinch.
        val midLo = rA * 0.25f
        val midHi = d - rB * 0.25f
        val midAlong = if (midHi > midLo) {
            (rA + gap * 0.5f).coerceIn(midLo, midHi)
        } else {
            d * 0.5f
        }
        val mx = anchorX + ux * midAlong
        val my = anchorY + uy * midAlong

        val baseRadius = min(rA, rB)
        val neckRatio = (0.34f + (0.03f - 0.34f) * stretchU.pow(0.72f)) * (0.35f + 0.65f * (strength / SUBTLE_STRENGTH_SCALE).coerceIn(0f, 1f))
        val waistHalf = baseRadius * neckRatio

        val w1x = mx + nx * waistHalf
        val w1y = my + ny * waistHalf
        val w2x = mx - nx * waistHalf
        val w2y = my - ny * waistHalf

        // Pull cubic handles smoothly toward the concave waist so the neck joins each circle softly.
        val handlePull = 0.58f
        out.visible = true
        out.strength = strength
        out.ax = anchorX
        out.ay = anchorY
        out.ar = rA
        out.bx = bx
        out.by = by
        out.br = rB

        out.a1x = a1x; out.a1y = a1y
        out.c1ax = a1x + (w1x - a1x) * handlePull
        out.c1ay = a1y + (w1y - a1y) * handlePull
        out.c1bx = b1x + (w1x - b1x) * handlePull
        out.c1by = b1y + (w1y - b1y) * handlePull
        out.b1x = b1x; out.b1y = b1y

        out.b2x = b2x; out.b2y = b2y
        out.c2bx = b2x + (w2x - b2x) * handlePull
        out.c2by = b2y + (w2y - b2y) * handlePull
        out.c2ax = a2x + (w2x - a2x) * handlePull
        out.c2ay = a2y + (w2y - a2y) * handlePull
        out.a2x = a2x; out.a2y = a2y
        return true
    }
}

/** Hardware-accelerated Android View drawing a viscous liquid metaball bridge for [StudioSpaceOverlay]. */
internal class LiquidMetaballBridgeView(context: Context) : View(context) {
    private val solve = LiquidBridgeSolve()
    private val bridgePath = Path()
    private val rimPath = Path()
    private val shadowDrawer = SdfDropShadowDrawer()
    private var darkMode: Boolean = false
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private var anchorColor: Int = 0
    private var movingColor: Int = 0
    private var rimColor: Int = 0
    private var cachedGrad: LinearGradient? = null
    private var cachedGradA: Int = 0
    private var cachedGradB: Int = 0
    private val shaderMatrix = android.graphics.Matrix()
    private val matrixVals = FloatArray(9)

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        isClickable = false
        isFocusable = false
    }

    fun updateBridge(
        anchorX: Float,
        anchorY: Float,
        anchorRadius: Float,
        frame: SurfaceFrame,
        anchorCol: Int,
        movingCol: Int,
        rimCol: Int,
        dark: Boolean = false,
    ) {
        val density = resources.displayMetrics.density
        val visible = LiquidMetaballGeometry.solve(anchorX, anchorY, anchorRadius, frame, density, solve)
        anchorColor = anchorCol
        movingColor = movingCol
        rimColor = rimCol
        darkMode = dark
        if (!visible) {
            if (visibility != INVISIBLE) visibility = INVISIBLE
            return
        }
        if (visibility != VISIBLE) visibility = VISIBLE
        bridgePath.rewind()
        bridgePath.moveTo(solve.a1x, solve.a1y)
        bridgePath.cubicTo(solve.c1ax, solve.c1ay, solve.c1bx, solve.c1by, solve.b1x, solve.b1y)
        bridgePath.lineTo(solve.b2x, solve.b2y)
        bridgePath.cubicTo(solve.c2bx, solve.c2by, solve.c2ax, solve.c2ay, solve.a2x, solve.a2y)
        bridgePath.close()

        rimPath.rewind()
        rimPath.moveTo(solve.a1x, solve.a1y)
        rimPath.cubicTo(solve.c1ax, solve.c1ay, solve.c1bx, solve.c1by, solve.b1x, solve.b1y)
        rimPath.moveTo(solve.b2x, solve.b2y)
        rimPath.cubicTo(solve.c2bx, solve.c2by, solve.c2ax, solve.c2ay, solve.a2x, solve.a2y)

        rimPaint.strokeWidth = density * 1.0f
        invalidate()
    }

    fun clear() {
        solve.visible = false
        if (visibility != INVISIBLE) visibility = INVISIBLE
    }

    override fun onDraw(canvas: Canvas) {
        if (!solve.visible) return
        val s = solve.strength.coerceIn(0f, 1f)
        if (s <= 0.004f) return
        val density = resources.displayMetrics.density
        // Top-lit downward metaball neck shadow (neckOnly = true -> zero double-darkening on the
        // anchor capsule or departing droplet while uniting their shadows across the liquid neck).
        val darkF = if (darkMode) 1f else 0f
        shadowDrawer.drawMetaball(
            canvas = canvas,
            left1 = solve.ax - solve.ar,
            top1 = solve.ay - solve.ar,
            right1 = solve.ax + solve.ar,
            bottom1 = solve.ay + solve.ar,
            cornerRadius1 = solve.ar,
            left2 = solve.bx - solve.br,
            top2 = solve.by - solve.br,
            right2 = solve.bx + solve.br,
            bottom2 = solve.by + solve.br,
            cornerRadius2 = solve.br,
            smoothKPx = minOf(solve.ar, solve.br) * 1.15f * s,
            sigmaPx = SdfDropShadowDrawer.sigmaDpFor(darkF) * density,
            offsetYPx = SdfDropShadowDrawer.offsetYDpFor(darkF) * density,
            alpha = SdfDropShadowDrawer.alphaFor(darkF) * s,
            cutoutInterior = true,
            neckOnly = true,
            shadowColor = SdfDropShadowDrawer.colorFor(darkF),
        )
        val grad = if (cachedGrad != null && cachedGradA == anchorColor && cachedGradB == movingColor) {
            cachedGrad!!
        } else {
            LinearGradient(0f, 0f, 1f, 0f, anchorColor, movingColor, Shader.TileMode.CLAMP).also {
                cachedGrad = it
                cachedGradA = anchorColor
                cachedGradB = movingColor
            }
        }
        val dx = solve.bx - solve.ax
        val dy = solve.by - solve.ay
        if (dx * dx + dy * dy > 1e-4f) {
            matrixVals[0] = dx; matrixVals[1] = -dy; matrixVals[2] = solve.ax
            matrixVals[3] = dy; matrixVals[4] = dx; matrixVals[5] = solve.ay
            matrixVals[6] = 0f; matrixVals[7] = 0f; matrixVals[8] = 1f
            shaderMatrix.setValues(matrixVals)
            grad.setLocalMatrix(shaderMatrix)
        }
        fillPaint.shader = grad
        fillPaint.alpha = (s * 255f).toInt().coerceIn(0, 255)
        canvas.drawPath(bridgePath, fillPaint)
        val rCol = scaleAlpha(rimColor, s * 0.38f)
        if (Color.alpha(rCol) > 2) {
            rimPaint.color = rCol
            canvas.drawPath(rimPath, rimPaint)
        }
    }

    private fun scaleAlpha(argb: Int, factor: Float): Int {
        val a = (Color.alpha(argb) * factor.coerceIn(0f, 1f)).toInt().coerceIn(0, 255)
        return (argb and 0x00FFFFFF) or (a shl 24)
    }
}

/** Compose DrawScope helper for rendering the same liquid metaball bridge in Gallery / About overlays. */
internal fun DrawScope.drawLiquidMetaballBridge(
    solve: LiquidBridgeSolve,
    bridgePath: ComposePath,
    rimPath: ComposePath,
    anchorColor: ComposeColor,
    movingColor: ComposeColor,
    rimColor: ComposeColor,
    shadowDrawer: SdfDropShadowDrawer? = null,
    dark: Boolean = false,
) {
    if (!solve.visible || solve.strength <= 0.01f) return
    val s = solve.strength
    val darkF = if (dark) 1f else 0f
    shadowDrawer?.drawMetaball(
        canvas = drawContext.canvas.nativeCanvas,
        left1 = solve.ax - solve.ar,
        top1 = solve.ay - solve.ar,
        right1 = solve.ax + solve.ar,
        bottom1 = solve.ay + solve.ar,
        cornerRadius1 = solve.ar,
        left2 = solve.bx - solve.br,
        top2 = solve.by - solve.br,
        right2 = solve.bx + solve.br,
        bottom2 = solve.by + solve.br,
        cornerRadius2 = solve.br,
        smoothKPx = minOf(solve.ar, solve.br) * 1.15f * s,
        sigmaPx = SdfDropShadowDrawer.sigmaDpFor(darkF) * density,
        offsetYPx = SdfDropShadowDrawer.offsetYDpFor(darkF) * density,
        alpha = SdfDropShadowDrawer.alphaFor(darkF) * s,
        cutoutInterior = true,
        neckOnly = true,
        shadowColor = SdfDropShadowDrawer.colorFor(darkF),
    )
    bridgePath.rewind()
    bridgePath.moveTo(solve.a1x, solve.a1y)
    bridgePath.cubicTo(solve.c1ax, solve.c1ay, solve.c1bx, solve.c1by, solve.b1x, solve.b1y)
    bridgePath.lineTo(solve.b2x, solve.b2y)
    bridgePath.cubicTo(solve.c2bx, solve.c2by, solve.c2ax, solve.c2ay, solve.a2x, solve.a2y)
    bridgePath.close()

    val brush = Brush.linearGradient(
        colors = listOf(anchorColor.copy(alpha = anchorColor.alpha * s), movingColor.copy(alpha = movingColor.alpha * s)),
        start = Offset(solve.ax, solve.ay),
        end = Offset(solve.bx, solve.by),
    )
    drawPath(path = bridgePath, brush = brush)

    if (rimColor.alpha * s > 0.02f) {
        rimPath.rewind()
        rimPath.moveTo(solve.a1x, solve.a1y)
        rimPath.cubicTo(solve.c1ax, solve.c1ay, solve.c1bx, solve.c1by, solve.b1x, solve.b1y)
        rimPath.moveTo(solve.b2x, solve.b2y)
        rimPath.cubicTo(solve.c2bx, solve.c2by, solve.c2ax, solve.c2ay, solve.a2x, solve.a2y)
        drawPath(
            path = rimPath,
            color = rimColor.copy(alpha = rimColor.alpha * s * 0.38f),
            style = Stroke(width = 1f * density, cap = StrokeCap.Round),
        )
    }
}
