package com.imaging.capability.ui

import com.imaging.capability.ui.components.AnalyticSpringAxis
import com.imaging.capability.ui.components.SurfaceFrame
import com.imaging.capability.ui.components.SurfacePath
import com.imaging.capability.ui.components.previewFrame
import com.imaging.capability.ui.components.releaseVelocityDecay
import com.imaging.capability.ui.panel.SelectionRange
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import org.junit.Assert.*
import org.junit.Test

class FlowTest {
    private val screen = SurfaceFrame(720f, 1584f, 1440f, 3168f, 0f, 1f)
    private val plus = SurfaceFrame(1286f, 2944f, 196f, 196f, 98f, 0f)
    private val preview = previewFrame(screen, .52f, 860f, 340f, false, 1440f, 3168f, 3.5f)
    private val panel = SurfaceFrame(720f, 1549f, 1356f, 2408f, 112f, 1f)
    private val quick = floatArrayOf(-654.6f, 1338.7f, -1682.9f, -2865.4f, 329.3f, -.92f)

    private fun path(
        a: SurfaceFrame, b: SurfaceFrame,
        v: FloatArray = FloatArray(6), screenW: Float = 0f, screenH: Float = 0f,
        portrait: Boolean? = null,
    ) = SurfacePath(a, b, v, 3.5f, screenW, screenH, portrait)

    private fun axes(f: SurfaceFrame) = floatArrayOf(f.cx, f.cy, f.width, f.height, f.corner, f.open)

    @Test fun backIsContinuousAndSymmetricAcrossBothEdges() {
        for (p in 0..100) {
            val left = previewFrame(screen, p / 100f, 850f, 3000f, false, 1440f, 3168f, 3.5f)
            val right = previewFrame(screen, p / 100f, -850f, -3000f, true, 1440f, 3168f, 3.5f)
            assertEquals(1440f, left.cx + right.cx, .001f)
            assertEquals(3168f, left.cy + right.cy, .001f)
            assertTrue(left.cx + left.width / 2 <= 1440.01f && left.cy + left.height / 2 <= 3168.01f)
            if (p == 0) assertEquals(screen, left)
        }
        // p->0+ must approach the start continuously. The positional pull is ramped by progress,
        // so a non-zero first touch delta cannot jump a non-fullscreen overlay start.
        for (start in listOf(screen, panel)) {
            val nearZero = previewFrame(start, 1e-5f, -400f, 180f, true, 1440f, 3168f, 3.5f)
            for (i in 0..3) assertEquals(axes(start)[i], axes(nearZero)[i], .25f)
        }
        // Same progress, same sample: sampling the interrupted frame is stateless/reversible.
        val half = previewFrame(screen, .52f, 860f, 340f, false, 1440f, 3168f, 3.5f)
        val again = previewFrame(screen, .52f, 860f, 340f, false, 1440f, 3168f, 3.5f)
        assertEquals(half, again)
        // Moving progress back toward zero returns monotonically toward the start.
        var previous = half
        for (p in listOf(.4f, .3f, .2f, .1f, .04f, .01f, .002f)) {
            val f = previewFrame(screen, p, 860f * (p / .52f), 340f * (p / .52f), false, 1440f, 3168f, 3.5f)
            val dPrev = abs(previous.cx - screen.cx) + abs(previous.cy - screen.cy)
            val dNow = abs(f.cx - screen.cx) + abs(f.cy - screen.cy)
            assertTrue("should move back toward start at p=$p: $dPrev -> $dNow", dNow <= dPrev + .01f)
            previous = f
        }
    }

    @Test fun landingStaysInWindowAndHandsOffToTheExactSource() {
        for (origin in listOf(screen, preview)) {
            val arc = path(origin, plus, screenW = 1440f, screenH = 3168f)
            assertEquals(origin, arc.sample(0f))
            assertEquals(plus, arc.sample(1f))
            var previous = origin
            for (i in 0..240) {
                val f = arc.sample(i / 240f)
                assertTrue("back must keep shrinking", f.width <= previous.width + .002f && f.height <= previous.height + .002f)
                assertTrue("corner within clip", f.corner <= minOf(f.width, f.height) / 2 + .001f)
                assertTrue("inside screen $f", f.cx - f.width / 2 >= -.1f && f.cy - f.height / 2 >= -.1f &&
                    f.cx + f.width / 2 <= 1440.1f && f.cy + f.height / 2 <= 3168.1f)
                assertTrue("no blank handoff", f.sourceAlpha + f.surfaceAlpha > .95f)
                previous = f
            }
            assertEquals(plus, previous)
            val interrupted = arc.sample(.39f)
            val reversed = path(interrupted, screen, screenW = 1440f, screenH = 3168f)
            assertEquals(interrupted, reversed.sample(0f))
            assertEquals(screen, reversed.sample(1f))
            for (t in listOf(.1f, .25f, .5f, .75f, .9f)) {
                val f = reversed.sample(t)
                assertTrue("reverse t=$t width ${f.width} -> ${interrupted.width}..1440", f.width >= minOf(interrupted.width, 1440f) - .5f && f.width <= 1440.01f)
                assertTrue("reverse t=$t height ${f.height} -> ${interrupted.height}..3168", f.height >= minOf(interrupted.height, 3168f) - .5f && f.height <= 3168.01f)
                assertTrue("reverse t=$t corner within clip", f.corner <= minOf(f.width, f.height) / 2 + .001f)
                assertTrue("reverse t=$t inside screen $f", f.cx - f.width / 2 >= -.1f && f.cy - f.height / 2 >= -.1f &&
                    f.cx + f.width / 2 <= 1440.1f && f.cy + f.height / 2 <= 3168.1f)
                assertTrue("reverse t=$t visible handoff", f.sourceAlpha + f.surfaceAlpha >= .999f)
            }
        }
    }

    @Test fun delayedVisibilityRampsOverlapWithoutABlankFrame() {
        var minOverlap = 2f
        for (i in 0..1000) {
            val open = i / 1000f
            val f = screen.copy(open = open)
            assertTrue(f.contentAlpha in 0f..1f && f.surfaceAlpha in 0f..1f && f.sourceAlpha in 0f..1f)
            minOverlap = minOf(minOverlap, f.sourceAlpha + f.surfaceAlpha)
        }
        assertTrue("source and surface must overlap continuously, min=$minOverlap", minOverlap >= .999f)
        // Content lingers on the way back instead of emptying early.
        assertEquals(0f, screen.copy(open = .16f).contentAlpha, 1e-6f)
        assertTrue(screen.copy(open = .37f).contentAlpha > .45f)
        assertEquals(0f, screen.copy(open = 0f).surfaceAlpha, 0f)
        assertEquals(1f, screen.copy(open = 0f).sourceAlpha, 0f)
        assertEquals(0f, screen.copy(open = 1f).sourceAlpha, 0f)
    }

    @Test fun velocityAtReleaseIsContinuousForAllAxesAndSettlesAtRest() {
        val v = floatArrayOf(140f, 65f, 90f, 230f, 12f, -.09f)
        // Opening from the source. Its true analytic derivative is the release vector.
        val opening = path(plus, screen, v, 1440f, 3168f)
        verifyStartVelocity(opening, plus, v)
        verifyEndsAtRest(opening, screen)
        // Cancel/rebound from a dragged preview carries every axis.
        val cancel = path(preview, screen, v, 1440f, 3168f)
        verifyStartVelocity(cancel, preview, v)
        verifyEndsAtRest(cancel, screen)
        // Closing quick flick back to the source and to the panel.
        val toScreen = path(preview, screen, quick, 1440f, 3168f)
        verifyStartVelocity(toScreen, preview, quick)
        val toPanel = path(preview, plus, quick, 1440f, 3168f)
        verifyStartVelocity(toPanel, preview, quick)
        // The analytic derivative at t=0 is exactly the supplied six-axis vector for interior
        // poses (cancel starts at preview, open in (0, 1)), not a finite-difference approximation.
        val analytic = cancel.velocityAt(0f)
        for (i in 0..5) assertEquals("analytic release axis $i", v[i], analytic[i], max(.05f, abs(v[i]) * .002f))
        // At open=0 a negative open velocity is clamped to 0 rather than dipping below 0.
        assertEquals(0f, opening.velocityAt(0f)[5], 0f)
    }

    private fun verifyStartVelocity(arc: SurfacePath, from: SurfaceFrame, v: FloatArray, dt: Float = 1e-5f) {
        val h = 1e-3f
        val f0 = axes(from)
        val f1 = axes(arc.sample(h))
        val f2 = axes(arc.sample(2f * h))
        for (i in 0..5) {
            val measured = (4f * f1[i] - f2[i] - 3f * f0[i]) / (2f * h * arc.seconds)
            assertEquals("initial velocity axis $i", v[i], measured, max(1.5f, abs(v[i]) * .03f))
        }
        val direct = arc.velocityAt(0f)
        for (i in 0..5) {
            assertEquals("direct analytic axis $i", v[i], direct[i], max(.12f, abs(v[i]) * .004f))
        }
    }

    private fun verifyEndsAtRest(arc: SurfacePath, to: SurfaceFrame) {
        val h = 1e-3f
        val f0 = axes(to)
        val f1 = axes(arc.sample(1f - h))
        val f2 = axes(arc.sample(1f - 2f * h))
        for (i in 0..5) {
            val terminal = (3f * f0[i] - 4f * f1[i] + f2[i]) / (2f * h * arc.seconds)
            assertEquals("terminal velocity axis $i", 0f, terminal, max(.75f, abs(f0[i]) * .01f))
        }
        for (i in 0..5) assertEquals("velocityAt(1) axis $i", 0f, arc.velocityAt(1f)[i], 0f)
    }

    @Test fun inertiaNeverLeavesTheWindow() {
        // Worst synthetic release from the baseline audit: aggressive flick toward the bottom-right.
        val release = previewFrame(screen, .40f, 850f, 340f, false, 1440f, 3168f, 3.5f)
        val v = floatArrayOf(4200f, 9200f, -2400f, -2400f, 4976.5f, -2.5f)
        val bounded = path(release, plus, v, 1440f, 3168f)
        var worstBottom = 0f
        var worstRight = 0f
        for (i in 0..2000) {
            val f = bounded.sample(i / 2000f)
            worstBottom = max(worstBottom, f.cy + f.height / 2)
            worstRight = max(worstRight, f.cx + f.width / 2)
            assertTrue("frame $i left ${f.cx - f.width / 2}", f.cx - f.width / 2 >= -.02f)
            assertTrue("frame $i top ${f.cy - f.height / 2}", f.cy - f.height / 2 >= -.02f)
            assertTrue("frame $i right ${f.cx + f.width / 2}", f.cx + f.width / 2 <= 1440.02f)
            assertTrue("frame $i bottom ${f.cy + f.height / 2}", f.cy + f.height / 2 <= 3168.02f)
            assertTrue("frame $i corner", f.corner <= minOf(f.width, f.height) / 2 + .001f)
            assertTrue("frame $i positive size", f.width >= .5f && f.height >= .5f)
        }
        assertTrue("bounded bottom $worstBottom", worstBottom <= 3168.02f && worstRight <= 1440.02f)
        // Without the screen guard this same vector escapes the bottom edge; keep that counter-
        // example alive so the guard cannot be removed silently.
        val unbounded = path(release, plus, v)
        var escaped = false
        for (i in 0..2000) {
            val f = unbounded.sample(i / 2000f)
            if (f.cy + f.height / 2 > 3168.5f || f.cx + f.width / 2 > 1440.5f) escaped = true
        }
        assertTrue("free inertia should exceed the screen for this release vector", escaped)
        // Soft wall: the analytic local tangent stays finite even through extreme overflow.
        for (t in listOf(.02f, .1f, .25f, .4f, .6f, .85f)) {
            assertTrue("finite tangent at t=$t", bounded.velocityAt(t).all { it.isFinite() })
        }
    }

    @Test fun returningBlendAndDurationAreContinuous() {
        // The quick-return frequency and damping blend smoothly over .55-.85; there is no cliff
        // at the returning threshold nor at the old .82 switch.
        for (open in listOf(.5499f, .5501f, .6999f, .7001f, .82f, .8202f, .8499f, .8501f)) {
            val near = open + .0002f
            val a = path(preview.copy(open = open), screen, zero(), 1440f, 3168f)
            val b = path(preview.copy(open = near), screen, zero(), 1440f, 3168f)
            assertEquals("duration continuous around $open", a.seconds, b.seconds, .003f)
            for (t in listOf(.1f, .25f, .5f, .75f, .9f)) {
                val fa = axes(a.sample(t))
                val fb = axes(b.sample(t))
                for (i in 0..3) assertEquals("pose axis $i at t=$t around $open", fa[i], fb[i], 2.5f)
                assertEquals("open at t=$t around $open", fa[5], fb[5], .002f)
            }
        }
        // to.open near 1 is still the same returning class: a crisp near-critical rebound.
        val almost = path(preview, screen.copy(open = .9995f), zero(), 1440f, 3168f)
        assertTrue("quick return should settle around 240-290ms, got ${almost.seconds}", almost.seconds in .24f.. .29f)
        assertEquals(-1f, almost.impactTimeNorm, 0f)
        assertEquals(0f, almost.impactIntensity, 0f)
        val opening = path(plus, panel, zero(), 1440f, 3168f)
        assertEquals(-1f, opening.impactTimeNorm, 0f)
        val closing = path(preview, plus, zero(), 1440f, 3168f)
        assertTrue("closing exposes a landing trigger", closing.impactTimeNorm in 0f..1f)
        assertTrue(closing.impactIntensity in .35f..1.0001f)
    }

    private fun zero() = FloatArray(6)

    @Test fun fastThrowClosesSoonerAndSamplingClocksAgree() {
        val zero = path(preview, plus, zero(), 1440f, 3168f)
        val quickClose = path(preview, plus, quick, 1440f, 3168f)
        val stronger = path(preview, plus, floatArrayOf(-654.6f, 1338.7f, -2600f, -2865.4f, 329.3f, -2.4f), 1440f, 3168f)
        for (arc in listOf(zero, quickClose, stronger)) {
            assertTrue("bounded physical duration ${arc.seconds}", arc.seconds in .16f.. .72f)
            assertEquals(arc.fromFrame(), arc.sample(0f))
            assertEquals(plus, arc.sample(1f))
            for (sec in listOf(0f, arc.seconds * .08f, arc.seconds * .37f, arc.seconds * .8f, arc.seconds * .98f, arc.seconds)) {
                assertEquals("sampleAtSeconds($sec)", arc.sample(sec / arc.seconds), arc.sampleAtSeconds(sec))
            }
            for (i in 0..400) {
                val f = arc.sample(i / 400f)
                assertTrue(f.cx.isFinite() && f.cy.isFinite() && f.width.isFinite() && f.height.isFinite() && f.corner.isFinite() && f.sourceScale.isFinite())
                assertTrue(f.width > 0f && f.height > 0f && f.open in 0f..1f)
            }
        }
        assertTrue("quick close ${quickClose.seconds} must beat zero-release ${zero.seconds}", quickClose.seconds < zero.seconds - .002f)
        assertTrue("stronger throw ${stronger.seconds} must beat zero-release ${zero.seconds}", stronger.seconds < zero.seconds - .003f)
        assertTrue("stronger throw beats quick", stronger.seconds <= quickClose.seconds + .0001f)
        // Opening is a slightly under-damped arc whose duration is also dynamic and bounded.
        val opening = path(plus, panel, zero(), 1440f, 3168f)
        assertTrue(opening.seconds in .16f.. .72f)
        assertEquals(plus, opening.sample(0f))
        assertEquals(panel, opening.sample(1f))
    }

    @Test fun cornerSpringIsRestrainedWithoutMidflightInflation() {
        val arcs = listOf(
            path(plus, panel, zero(), 1440f, 3168f),
            path(preview, screen, zero(), 1440f, 3168f),
            path(screen, panel, zero(), 1440f, 3168f),
            path(preview, plus, zero(), 1440f, 3168f),
        )
        for (arc in arcs) {
            val from = arc.fromFrame()
            val to = arc.toFrame()
            val ceiling = max(from.corner, to.corner) + 2.5f
            var peak = 0f
            for (i in 0..1200) {
                val f = arc.sample(i / 1200f)
                peak = max(peak, f.corner)
                assertTrue("corner ${f.corner} inflated past $ceiling at $i", f.corner <= ceiling)
                assertTrue("corner within clip ${f.corner}", f.corner >= 0f && f.corner <= minOf(f.width, f.height) / 2f + .001f)
            }
            assertTrue("corner should not carry the old 1.6x shoulder bulge", peak <= max(from.corner, to.corner) + 2.5f)
        }
    }

    @Test fun analyticAxisClosedFormsCoverAllDampingRegimes() {
        val axes = listOf(
            AnalyticSpringAxis(10f, 0f, 0f, .5f, 8f),
            AnalyticSpringAxis(10f, 0f, 0f, 1f, 8f),
            AnalyticSpringAxis(10f, 0f, 0f, 2f, 1f),
        )
        for (axis in axes) {
            assertEquals(10f, axis.position(0f), 1e-4f)
            assertEquals(0f, axis.velocity(0f), 1e-3f)
            val h = 1e-3f
            for (t in listOf(.05f, .2f, .6f)) {
                val numeric = (axis.position(t + h) - axis.position(t - h)) / (2f * h)
                assertEquals("d/dt position == velocity at t=$t zeta=${axis.zeta}", numeric, axis.velocity(t), max(.06f, abs(axis.velocity(t)) * .015f))
            }
            val late = if (axis.zeta > 1f) 50f else 9f
            assertTrue(axis.position(late).isFinite() && abs(axis.position(late)) < .05f)
            assertTrue(axis.velocity(late).isFinite() && abs(axis.velocity(late)) < .5f)
        }
        // Critically damped closed form at x = omega*t = 1: d*e^-1*(1+x), velocity -omega^2*d*t*e^-x.
        val critical = AnalyticSpringAxis(10f, 0f, 0f, 1f, 8f)
        assertEquals(20f * .36787944f, critical.position(.125f), .0005f)
        assertEquals(-80f * .36787944f, critical.velocity(.125f), .003f)
        // Over-damped decay is slower than critical for the same displacement, and monotone.
        val over = AnalyticSpringAxis(10f, 0f, 0f, 2f, 1f)
        assertTrue(over.position(.5f) in .1f..10f && over.velocity(.5f) < 0f)
        assertEquals(0f, over.position(40f), .001f)
    }

    @Test fun momentumFadesContinuouslyWhileResting() {
        assertEquals(1f, releaseVelocityDecay(0L), 0f)
        assertEquals(1f, releaseVelocityDecay(40L), 0f)
        assertEquals(.5f, releaseVelocityDecay(65L), 1e-4f)
        assertEquals(0f, releaseVelocityDecay(90L), 0f)
        assertEquals(0f, releaseVelocityDecay(500L), 0f)
        var last = 1f
        for (ms in 40..90) {
            val k = releaseVelocityDecay(ms.toLong())
            assertTrue("decay must be monotone at $ms ms", k <= last + 1e-6f)
            last = k
        }
    }

    @Test fun dragReversesAcrossStartAndRestoresUnrelatedSelections() {
        val selected = mutableMapOf(1 to true, 4 to true, 7 to true)
        val drag = SelectionRange(3, { it }, selected)
        drag.move(6)
        assertEquals(setOf(1, 3, 4, 5, 6, 7), selected.keys)
        assertEquals(3, drag.count)
        drag.move(0)
        assertEquals(setOf(0, 1, 2, 3, 4, 7), selected.keys)
        drag.move(3)
        assertEquals(setOf(1, 3, 4, 7), selected.keys)
        drag.cancel()
        assertEquals(setOf(1, 4, 7), selected.keys)
        val remove = SelectionRange(4, { it }, selected)
        remove.move(7)
        assertEquals(setOf(1), selected.keys)
        assertEquals(2, remove.count)
        remove.move(2)
        assertEquals(setOf(1, 7), selected.keys)
        remove.cancel()
        assertEquals(setOf(1, 4, 7), selected.keys)
    }

    @Test fun exportMotionSamples() {
        val selector = plus.copy(cx = 154f)
        val about = plus.copy(cy = 290f, width = 168f, height = 168f, corner = 84f)
        val output = File("build/reports/flow.csv")
        output.parentFile.mkdirs()
        output.printWriter().use { out ->
            out.println("case,ms,cx,cy,width,height,radius,open,contentAlpha,sourceScale")
            fun emit(label: String, t: Float, f: SurfaceFrame) {
                assertTrue(f.width > 0 && f.height > 0 && f.corner >= 0)
                out.println(listOf(label, t, f.cx, f.cy, f.width, f.height, f.corner, f.open, f.contentAlpha, f.sourceScale).joinToString(","))
            }
            val routes = mapOf(
                "picker" to path(preview, plus, screenW = 1440f, screenH = 3168f),
                "cancel" to path(preview, screen, screenW = 1440f, screenH = 3168f),
                "settings" to path(selector, panel, screenW = 1440f, screenH = 3168f),
                "about" to path(screen, about, screenW = 1440f, screenH = 3168f),
            )
            for ((id, route) in routes) {
                val gesture = id == "picker" || id == "cancel"
                if (gesture) for (i in 0..69) {
                    val t = i / 70f
                    emit(id, t * 580f, previewFrame(screen, t * .52f, t * 860f, t * 340f, false, 1440f, 3168f, 3.5f))
                }
                for (i in 0..100) emit(id, (if (gesture) 580f else 0f) + i * route.seconds * 10f, route.sample(i / 100f))
            }
        }
        // Dynamic companion: release velocity cases including landing momentum and quick return.
        val dyn = File("build/reports/flow-dynamic.csv")
        dyn.printWriter().use { out ->
            out.println("case,ms,cx,cy,width,height,radius,open,sourceScale,bottom,right")
            val cases = mapOf(
                "cancel_fast" to path(preview, screen, quick, 1440f, 3168f),
                "close_fast" to path(preview, plus, quick, 1440f, 3168f),
                "open_fast" to path(plus, panel, quick, 1440f, 3168f),
                "reopen_fast" to path(preview.copy(open = .60f), panel, quick, 1440f, 3168f),
            )
            for ((id, route) in cases) for (i in 0..400) {
                val f = route.sample(i / 400f)
                out.println(listOf(id, i / 400f * route.seconds * 1000f, f.cx, f.cy, f.width, f.height, f.corner, f.open, f.sourceScale, f.cy + f.height / 2, f.cx + f.width / 2).joinToString(","))
            }
        }
    }
}
