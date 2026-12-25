package com.imaging.capability.ui

import com.imaging.capability.ui.components.SourceMotion
import com.imaging.capability.ui.components.SurfaceFrame
import com.imaging.capability.ui.components.SurfacePath
import com.imaging.capability.ui.components.previewFrame
import com.imaging.capability.ui.components.releaseVelocityDecay
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Evidence sampler for review/生成曲线.py. Nothing here is a screen recording or a device trace.
 *
 * The drag rows call previewFrame and feed the resulting poses through SourceMotion.present (the
 * real private six-axis velocity filter) in an isolated JVM. Settle rows call the analytic
 * SurfacePath.sample(t) with the filtered release vector. Android's ValueAnimator/SystemClock/
 * Choreographer are never started.
 */
class MotionEvidenceTest {
    private val screen = SurfaceFrame(720f, 1584f, 1440f, 3168f, 0f, 1f)
    private val plus = SurfaceFrame(1286f, 2944f, 196f, 196f, 98f, 0f)
    private val panel = SurfaceFrame(720f, 1549f, 1356f, 2408f, 112f, 1f)
    private val selector = plus.copy(cx = 154f)
    private val about = plus.copy(cy = 290f, width = 168f, height = 168f, corner = 84f)
    private val preview = previewFrame(screen, .52f, 860f, 340f, false, 1440f, 3168f, DENSITY)
    private val quick = floatArrayOf(-654.6f, 1338.7f, -1682.9f, -2865.4f, 329.3f, -.92f)

    /**
     * Four review scenes plus a machine-readable trace. The two gesture-led scenes use one
     * deliberately simple synthetic flick: 10 linear progress events, 16ms apart, p 0→1,
     * dx 0→+600px, dy 0→+300px, left-origin drag. Velocity at release is the engine's filtered
     * six-axis vector with zero idle time.
     */
    @Test fun exportMotionEvidence() {
        val rows = linkedMapOf<String, List<EvidenceRow>>()

        val pickerGesture = forwardGesture(plus)
        rows["picker"] = pickerGesture.dragRows + settleRows(
            pickerGesture.released, plus, pickerGesture.releaseVelocity, DENSITY,
            RELEASE_MS.toDouble(), 1440f, 3168f, 1440f, 3168f,
        )
        val cancelGesture = forwardGesture(screen)
        rows["cancel"] = cancelGesture.dragRows + settleRows(
            cancelGesture.released, screen, cancelGesture.releaseVelocity, DENSITY,
            RELEASE_MS.toDouble(), 1440f, 3168f, 1440f, 3168f,
        )
        rows["settings"] = settleRows(
            selector, panel, FloatArray(6), DENSITY,
            0.0, 0f, 0f, 1356f, 2408f,
        )
        rows["about"] = settleRows(
            screen, about, FloatArray(6), DENSITY,
            0.0, 0f, 0f, 1440f, 3168f,
        )
        assertEquals(1, rows.getValue("picker").count { it.phase == "settle" && it.index == 0 })
        assertEquals(RELEASE_MS.toDouble(), rows.getValue("picker").last { it.phase == "drag" }.ms, 0.0)
        assertEquals("刚松手", RELEASE_MS.toDouble(), rows.getValue("cancel").first { it.phase == "settle" }.ms, 0.0)

        rows.values.flatten().forEach { r ->
            val f = r.frame
            val numbers = listOf(r.ms.toFloat(), f.cx, f.cy, f.width, f.height, f.corner, f.open, f.contentAlpha,
                f.surfaceAlpha, f.sourceAlpha, f.sourceScale, r.contentScale) + r.velocity.toList()
            assertTrue("non-finite value in ${r.phase}#${r.index}", numbers.all { it.isFinite() })
            assertTrue("non-positive size", f.width >= 1f && f.height >= 1f)
            assertTrue("radius outside clip", f.corner >= 0f && f.corner <= min(f.width, f.height) * .5f + 1e-3f)
            assertTrue("opacity outside [0,1]", listOf(f.open, f.contentAlpha, f.surfaceAlpha, f.sourceAlpha).all { it in 0f..1f })
            assertTrue("content scale must be positive", r.contentScale > 0f)
            assertTrue("source scale outside physical band", f.sourceScale in .92f..1.01f)
        }
        val handoff = rows.getValue("picker").last { it.phase == "drag" }.velocity
        assertTrue("synthetic flick must carry momentum into the handoff", abs(handoff[3]) > 100f)
        // The picker settle rows are a real closing path, so the evidence contains the pressed
        // source button; the cancel rows must never draw a press.
        assertTrue("picker evidence should record the landing rebound",
            rows.getValue("picker").any { it.phase == "settle" && it.frame.sourceScale < .99f })
        assertTrue("cancel evidence must stay at rest scale",
            rows.getValue("cancel").all { it.frame.sourceScale == 1f })

        val output = File("build/reports/motion-samples.csv")
        output.parentFile?.mkdirs()
        output.bufferedWriter(Charsets.UTF_8).use { writer ->
            writer.appendLine(CSV_HEADER)
            for ((case, list) in rows) for (r in list) {
                val f = r.frame
                val fields = listOf(
                    case, r.phase, r.index.toString(), fixed(r.ms, 4), fixed(r.t, 6),
                    fixed(f.cx, 6), fixed(f.cy, 6), fixed(f.width, 6), fixed(f.height, 6), fixed(f.corner, 6),
                    fixed(f.open, 7), fixed(f.contentAlpha, 7), fixed(f.surfaceAlpha, 7), fixed(f.sourceAlpha, 7),
                    fixed(f.sourceScale, 7), fixed(r.contentScale, 7), r.basis,
                    fixed(r.velocity[0], 4), fixed(r.velocity[1], 4), fixed(r.velocity[2], 4),
                    fixed(r.velocity[3], 4), fixed(r.velocity[4], 4), fixed(r.velocity[5], 4),
                )
                writer.appendLine(fields.joinToString(","))
            }
        }
    }

    /** All six channels, not just cx/cy: realized initial velocity matches the carried vector; rest is quiet. */
    @Test fun releaseCarriesAllSixFilteredAxesAndRestsAtTheTarget() {
        val gesture = forwardGesture(plus)
        val path = SurfacePath(gesture.released, plus, gesture.releaseVelocity, DENSITY, 1440f, 3168f)
        assertEquals(gesture.released, path.sample(0f))
        assertEquals(plus, path.sample(1f))
        val v0 = measuredVelocity(path, 0f)
        for (axis in 0..5) {
            val tolerance = if (axis == 5) max(.004f, abs(gesture.releaseVelocity[axis]) * .04f)
            else max(6f, abs(gesture.releaseVelocity[axis]) * .035f)
            assertEquals("realized initial velocity on axis $axis", gesture.releaseVelocity[axis], v0[axis], tolerance)
        }
        // The analytic derivative is exact at release and exactly zero at the fused endpoint.
        val analytic0 = path.velocityAt(0f)
        for (axis in 0..5) {
            val tolerance = if (axis == 5) .002f else max(1.2f, abs(gesture.releaseVelocity[axis]) * .01f)
            assertEquals("analytic release axis $axis", gesture.releaseVelocity[axis], analytic0[axis], tolerance)
        }
        val vEnd = measuredVelocity(path, 1f)
        for (axis in 0..5) {
            val tolerance = if (axis == 5) .06f else 12f
            assertEquals("terminal axis $axis should settle at rest", 0f, vEnd[axis], tolerance)
            assertEquals("analytic terminal axis $axis", 0f, path.velocityAt(1f)[axis], 0f)
        }
        assertTrue("picker release is closing", path.impactTimeNorm >= 0f)
    }

    /**
     * Regression for the release-inertia blind spot: neither landing nor cancel/return may push
     * the window past any edge; the soft wall keeps a legal clip radius throughout.
     */
    @Test fun momentumReleaseAndCancelStayInsideTheWindow() {
        for ((target, name) in listOf(plus to "picker", screen to "cancel")) {
            val gesture = forwardGesture(target)
            val rows = gesture.dragRows + settleRows(
                gesture.released, target, gesture.releaseVelocity, DENSITY,
                RELEASE_MS.toDouble(), 1440f, 3168f, 1440f, 3168f,
            )
            var maxRight = -1e9f; var maxBottom = -1e9f; var minLeft = 1e9f; var minTop = 1e9f
            var maxCorner = 0f
            for (r in rows) {
                val f = r.frame
                minLeft = min(minLeft, f.cx - f.width * .5f)
                maxRight = max(maxRight, f.cx + f.width * .5f)
                minTop = min(minTop, f.cy - f.height * .5f)
                maxBottom = max(maxBottom, f.cy + f.height * .5f)
                maxCorner = max(maxCorner, f.corner)
                assertTrue("$name left $minLeft", minLeft >= -.02f)
                assertTrue("$name right $maxRight", maxRight <= 1440.02f)
                assertTrue("$name top $minTop", minTop >= -.02f)
                assertTrue("$name bottom $maxBottom", maxBottom <= 3168.02f)
                assertTrue("$name corner $maxCorner", f.corner <= min(f.width, f.height) * .5f + 1e-3f)
            }
            assertEquals("$name must arrive exactly", target, rows.last().frame)
            assertTrue("$name should actually carry momentum", abs(gesture.releaseVelocity[3]) > 100f)
        }
        // Directly injected extreme inertia exercises the soft window wall.
        val outward = SurfacePath(screen, plus, floatArrayOf(3000f, 5000f, 0f, 3000f, 0f, .5f), DENSITY, 1440f, 3168f)
        for (i in 0..600) {
            val f = outward.sample(i / 600f)
            assertTrue(f.cx - f.width * .5f >= -.02f && f.cx + f.width * .5f <= 1440.02f)
            assertTrue(f.cy - f.height * .5f >= -.02f && f.cy + f.height * .5f <= 3168.02f)
            assertTrue(f.corner <= min(f.width, f.height) * .5f + 1e-3f)
            for (axis in 0..5) assertTrue("tangent finite", outward.velocityAt(i / 600f)[axis].isFinite())
        }
        assertEquals(plus, outward.sample(1f))
    }

    /** The old 64ms binary cliff is gone: the retained fraction falls smoothly from 40ms through 90ms. */
    @Test fun restingBeforeLiftFadesMomentumWithoutAStep() {
        assertEquals(1f, releaseVelocityDecay(0L), 0f)
        assertEquals(1f, releaseVelocityDecay(40L), 0f)
        var previous = 1f
        for (idle in 40L..90L) {
            val value = releaseVelocityDecay(idle)
            assertTrue("idle=$idle must not increase", value <= previous + 1e-6f)
            assertTrue("idle=$idle steps too abruptly: $previous -> $value", previous - value <= .0201f)
            previous = value
        }
        assertEquals(.8f, releaseVelocityDecay(50L), 1e-6f)
        assertEquals(.5f, releaseVelocityDecay(65L), 1e-6f)
        assertEquals(0f, releaseVelocityDecay(90L), 0f)
        assertEquals(0f, releaseVelocityDecay(500L), 0f)
    }

    private fun deepestScale(path: SurfacePath, steps: Int = 3000): Pair<Float, Float> {
        var minScale = 1f
        var minT = 0f
        for (i in 0..steps) {
            val t = i / steps.toFloat()
            val s = path.sample(t).sourceScale
            if (s < minScale) { minScale = s; minT = t }
        }
        return minScale to minT
    }

    /**
     * Momentum-driven button rebound: the closing landing injects a downward impulse into an
     * independent zeta=.72 / omega=38 spring. A quick throw presses deeper than a quiet release,
     * the dip stays in [.935, .975], and opening/cancel paths never receive the impulse.
     */
    @Test fun sourceButtonReboundsWithArrivalMomentumOnlyOnClose() {
        val light = SurfacePath(preview, plus, FloatArray(6), DENSITY, 1440f, 3168f)
        val fastV = floatArrayOf(-654.6f, 1338.7f, -1682.9f, -2865.4f, 329.3f, -2.2f)
        val fast = SurfacePath(preview, plus, fastV, DENSITY, 1440f, 3168f)
        assertTrue(light.impactTimeNorm in 0f..1f && fast.impactTimeNorm in 0f..1f)
        assertTrue(light.impactIntensity in .35f..1f && fast.impactIntensity in .35f..1f)
        assertTrue("a faster closing throw carries a stronger impact (${light.impactIntensity} -> ${fast.impactIntensity})",
            fast.impactIntensity > light.impactIntensity + .15f)

        val (lightMin, lightT) = deepestScale(light)
        val (fastMin, fastT) = deepestScale(fast)
        assertTrue("quiet close should barely press: $lightMin", lightMin in .95f.. .975f)
        assertTrue("fast close should press deeper: $fastMin", fastMin in .932f.. .95f)
        assertTrue("fast throw must compress more than quiet close ($lightMin vs $fastMin)", fastMin < lightMin - .012f)
        assertTrue("both stay above the elasticity floor", min(lightMin, fastMin) >= .932f && max(lightMin, fastMin) <= .975f)
        assertTrue("press happens after trigger", lightT > light.impactTimeNorm && fastT > fast.impactTimeNorm)
        assertTrue("press arrives within the early landing window", lightT < light.impactTimeNorm + .16f && fastT < fast.impactTimeNorm + .16f)
        assertEquals(1f, light.sample(0f).sourceScale, 0f)
        assertEquals(1f, light.sample(1f).sourceScale, 0f)
        assertEquals(1f, fast.sample(0f).sourceScale, 0f)
        assertEquals(1f, fast.sample(1f).sourceScale, 0f)
        // The impulse changes velocity, never position: C0 is continuous across the trigger.
        val before = light.sample(light.impactTimeNorm - .001f).sourceScale
        val after = light.sample(light.impactTimeNorm + .001f).sourceScale
        assertTrue("no C0 jump at impact: $before -> $after", abs(after - before) < .006f)
        // After the first dip the source rebounds smoothly back to exactly 1 (small elastic overshoot allowed).
        var maxTail = 0f
        for (i in 0..200) maxTail = max(maxTail, light.sample(.75f + i / 800f).sourceScale)
        assertTrue("rebound stays elastic and bounded: $maxTail", maxTail in .999f..1.006f)

        // Opening and cancel paths never receive a landing impulse.
        val open = SurfacePath(plus, panel, FloatArray(6), DENSITY, 1440f, 3168f)
        assertEquals(-1f, open.impactTimeNorm, 0f)
        assertEquals(0f, open.impactIntensity, 0f)
        for (i in 0..200) assertEquals("opening never presses", 1f, open.sample(i / 200f).sourceScale, 0f)
        val cancel = SurfacePath(preview, screen, quick, DENSITY, 1440f, 3168f)
        assertEquals(-1f, cancel.impactTimeNorm, 0f)
        assertEquals(0f, cancel.impactIntensity, 0f)
        for (i in 0..200) assertEquals("cancel never presses", 1f, cancel.sample(i / 200f).sourceScale, 0f)

        // Interrupting a press to reopen: start exactly at the held scale, relax monotonically toward
        // 1, never compound another dip and never pop to 1 on the last frame.
        val pressed = light.sample(lightT)
        assertTrue(pressed.sourceScale < 1f)
        val reopened = SurfacePath(pressed, screen, FloatArray(6), DENSITY, 1440f, 3168f)
        assertEquals(-1f, reopened.impactTimeNorm, 0f)
        assertEquals(pressed.sourceScale, reopened.sample(0f).sourceScale, 0f)
        assertEquals(pressed.sourceScale, reopened.sample(1e-5f).sourceScale, .0008f)
        var reopenMin = 1f
        var reopenMax = 0f
        for (i in 0..400) {
            val s = reopened.sample(i / 400f).sourceScale
            reopenMin = min(reopenMin, s)
            reopenMax = max(reopenMax, s)
        }
        assertTrue("reopen starts from held pressure and recovers", reopenMin >= pressed.sourceScale - .001f)
        assertTrue("reopen does not overshoot physically: $reopenMax", reopenMax in 1f..1.002f)
        assertEquals(1f, reopened.sample(.99f).sourceScale, .001f)
        assertEquals(1f, reopened.sample(1f).sourceScale, 0f)
        // Re-closing from the held frame is continuous at t=0 and cannot multiply two dips.
        val reclose = SurfacePath(pressed, plus, FloatArray(6), DENSITY, 1440f, 3168f)
        assertEquals(pressed.sourceScale, reclose.sample(0f).sourceScale, 0f)
        assertEquals(pressed.sourceScale, reclose.sample(1e-5f).sourceScale, .0008f)
        var recloseMin = 1f
        for (i in 0..1600) {
            val s = reclose.sample(i / 1600f).sourceScale
            recloseMin = min(recloseMin, s)
            assertTrue("re-close stays inside physical compression band: $s", s in .935f..1.006f)
        }
        assertTrue("a second landing from a pressed button must not compound below the floor: $recloseMin", recloseMin >= .935f)
        assertEquals(1f, reclose.sample(1f).sourceScale, 0f)
    }

    /** The landing haptic callback is a one-shot per closing gesture, reset by stop/grab. */
    @Test fun landingImpactCallbackFiresOncePerCloseAndNeverForOpenOrCancel() {
        val impacts = ArrayList<Float>()
        val motion = SourceMotion({}, {}, { impacts += it })
        val close = SurfacePath(preview, plus, FloatArray(6), DENSITY, 1440f, 3168f)
        val t = close.impactTimeNorm
        assertTrue(t > .02f && t < .98f)
        assertFalse("before the trigger nothing fires", motion.triggerLandingImpact(close, t - .01f))
        assertTrue(impacts.isEmpty())
        assertTrue("first crossing fires", motion.triggerLandingImpact(close, t))
        assertEquals(1, impacts.size)
        assertEquals(close.impactIntensity, impacts[0], 0f)
        assertFalse("same close cannot fire twice", motion.triggerLandingImpact(close, t))
        assertFalse(motion.triggerLandingImpact(close, t + .1f))
        assertFalse(motion.triggerLandingImpact(close, 1f))
        assertEquals("exactly one callback per closing path", 1, impacts.size)

        // Opening and cancel paths are silent even at t=1.
        val quiet = SourceMotion({}, {}, { impacts += it })
        val open = SurfacePath(plus, panel, FloatArray(6), DENSITY, 1440f, 3168f)
        val cancel = SurfacePath(preview, screen, quick, DENSITY, 1440f, 3168f)
        assertFalse(quiet.triggerLandingImpact(open, .5f))
        assertFalse(quiet.triggerLandingImpact(open, 1f))
        assertFalse(quiet.triggerLandingImpact(cancel, .5f))
        assertFalse(quiet.triggerLandingImpact(cancel, 1f))
        assertEquals(1, impacts.size)

        // stop()/grab() clear the latch, so a gesture that re-grabs and closes again fires anew.
        motion.stop()
        assertTrue("new gesture after grab/stop fires once", motion.triggerLandingImpact(close, t))
        assertFalse(motion.triggerLandingImpact(close, t + .05f))
        assertEquals(2, impacts.size)
        assertEquals(close.impactIntensity, impacts[1], 0f)
    }

    // ---------------------------------------------------------------------------------------------
    // Synthetic evidence plumbing (JVM-only; no Android framework calls are made).
    // ---------------------------------------------------------------------------------------------

    private data class EvidenceRow(
        val phase: String, val index: Int, val ms: Double, val t: Float,
        val frame: SurfaceFrame, val velocity: FloatArray, val basis: String, val contentScale: Float,
    )

    private class Gesture(val released: SurfaceFrame, val releaseVelocity: FloatArray, val dragRows: List<EvidenceRow>)

    /**
     * Mirrors SourceMotion.grab → drag → settle for the synthetic clock. previewFrame and the
     * private present() filter are the real compiled functions; only the clock/touch input is ours.
     */
    private fun forwardGesture(target: SurfaceFrame): Gesture {
        val motion = SourceMotion({})
        motion.density = DENSITY
        motion.snap(screen)
        val present = SourceMotion::class.java.getDeclaredMethod(
            "present", SurfaceFrame::class.java, Float::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        val velocityField = SourceMotion::class.java.getDeclaredField("velocity").apply { isAccessible = true }
        val rows = ArrayList<EvidenceRow>()
        var previous = screen
        var last = screen
        for (i in 0..GESTURE_EVENTS) {
            val u = i.toFloat() / GESTURE_EVENTS
            val f = if (i == 0) screen else previewFrame(screen, u, 600f * u, 300f * u, false, 1440f, 3168f, DENSITY)
            if (i > 0) present.invoke(motion, f, EVENT_SECONDS, true)
            val v = (velocityField.get(motion) as FloatArray).copyOf()
            rows += EvidenceRow("drag", i, i * EVENT_MS.toDouble(), u, f, v, "engine-filtered", f.contentScale(1440f, 3168f))
            previous = last
            last = f
        }
        assertTrue(previous !== last)
        // settle() would apply this decay; the synthetic lift is immediate (idle = 0ms).
        val decay = releaseVelocityDecay(0L)
        val releasedWith = (velocityField.get(motion) as FloatArray).map { it * decay }.toFloatArray()
        // Keep the target in the signature so both gesture-led routes are visibly sampled identically.
        require(target.open == 0f || target.open == 1f)
        return Gesture(last, releasedWith, rows)
    }

    private fun settleRows(
        from: SurfaceFrame, to: SurfaceFrame, velocity: FloatArray, density: Float,
        releaseMs: Double, screenW: Float, screenH: Float, contentW: Float, contentH: Float,
    ): List<EvidenceRow> {
        val path = SurfacePath(from, to, velocity.copyOf(), density, screenW, screenH)
        val durationMs = path.seconds.toDouble() * 1000.0
        return (0..SETTLE_STEPS).map { i ->
            val t = i.toFloat() / SETTLE_STEPS
            val f = path.sample(t)
            val v = measuredVelocity(path, t)
            EvidenceRow("settle", i, releaseMs + t * durationMs, t, f, v, if (i == 0 || i == SETTLE_STEPS) "curve-one-sided" else "curve-central-difference", f.contentScale(contentW, contentH))
        }
    }

    private fun SurfaceFrame.axis(i: Int): Float = when (i) {
        0 -> cx; 1 -> cy; 2 -> width; 3 -> height; 4 -> corner; else -> open
    }

    private fun measuredVelocity(path: SurfacePath, t: Float): FloatArray {
        // A one-sided first difference includes the immediate acceleration and overstates the
        // release velocity. Use a fourth-order stencil at each boundary.
        val h = if (t == 1f || t == 0f) .006f else .001f
        val step = h.toDouble() * path.seconds
        if (t == 0f || t == 1f) {
            val sign = if (t == 0f) 1 else -1
            val a = path.sample(t)
            val b = path.sample(t + sign * h)
            val c = path.sample(t + sign * 2 * h)
            val d = path.sample(t + sign * 3 * h)
            val e = path.sample(t + sign * 4 * h)
            return FloatArray(6) { i ->
                val slope = -25.0 * a.axis(i) + 48.0 * b.axis(i) - 36.0 * c.axis(i) +
                    16.0 * d.axis(i) - 3.0 * e.axis(i)
                (sign * slope / (12.0 * step)).toFloat()
            }
        }
        val a = path.sample(t - h)
        val b = path.sample(t + h)
        return FloatArray(6) { i -> ((b.axis(i) - a.axis(i)) / (2 * step)).toFloat() }
    }

    private fun fixed(value: Double, digits: Int): String {
        val s = String.format(Locale.US, "%.${digits}f", value)
        return if (s.startsWith("-") && s.drop(1).all { it == '0' || it == '.' }) s.drop(1) else s
    }

    private fun fixed(value: Float, digits: Int): String = fixed(value.toDouble(), digits)

    private companion object {
        const val DENSITY = 3.5f
        const val GESTURE_EVENTS = 10
        const val EVENT_MS = 16
        const val RELEASE_MS = EVENT_MS * GESTURE_EVENTS
        const val EVENT_SECONDS = EVENT_MS * .001f
        const val SETTLE_STEPS = 120
        const val CSV_HEADER =
            "case,phase,index,ms,t,cx,cy,width,height,corner,open,contentAlpha,surfaceAlpha,sourceAlpha," +
                "sourceScale,contentScale,velocityBasis,vx,vy,vw,vh,vcorner,vopen"
    }
}
