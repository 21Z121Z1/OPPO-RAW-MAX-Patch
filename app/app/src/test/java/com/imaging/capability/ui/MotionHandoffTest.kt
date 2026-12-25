package com.imaging.capability.ui

import com.imaging.capability.ui.components.SurfaceFrame
import com.imaging.capability.ui.components.SurfacePath
import com.imaging.capability.ui.components.previewFrame
import com.imaging.capability.ui.components.redirectVelocity
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Regression checks for the second motion pass: ramped preview axes and analytic velocity handoff. */
class MotionHandoffTest {
    private val screen = SurfaceFrame(720f, 1584f, 1440f, 3168f, 0f, 1f)
    private val plus = SurfaceFrame(1286f, 2944f, 196f, 196f, 98f, 0f)
    private val panel = SurfaceFrame(720f, 1549f, 1356f, 2408f, 112f, 1f)
    private val preview = previewFrame(screen, .52f, 860f, 340f, false, 1440f, 3168f, 3.5f)
    private val quick = floatArrayOf(-654.6f, 1338.7f, -1682.9f, -2865.4f, 329.3f, -.92f)

    private fun axes(f: SurfaceFrame) = floatArrayOf(f.cx, f.cy, f.width, f.height, f.corner, f.open)

    @Test fun previewVerticalPullLeavesZeroWithProgress() {
        // The panel starts near the screen edge (yRoom ≈ 345/415px). A diagonal right-edge back drag
        // has dy = -300px. At p=.01 the old y branch was already at the full 7.3px follow room while
        // x was still ramped (≈4px); y must leave the anchor smoothly just like x.
        val start = panel
        val dy = -300f; val dx = -400f
        for (p in listOf(1e-5f, 1e-4f, .001f, .003f, .005f, .01f, .02f)) {
            val f = previewFrame(start, p, dx, dy, true, 1440f, 3168f, 3.5f)
            assertTrue("finite at p=$p", f.cx.isFinite() && f.cy.isFinite() && f.width.isFinite() && f.height.isFinite() && f.corner.isFinite())
            assertTrue("y must move toward the drag side only: $f", f.cy <= start.cy + 1e-4f)
        }
        val near = previewFrame(start, .01f, dx, dy, true, 1440f, 3168f, 3.5f)
        val yDev = abs(near.cy - start.cy)
        assertTrue("y at p=.01 must be ramped (<1px, got $yDev), not jump to the 7px soft room", yDev < 1f)
        val tiny = previewFrame(start, .001f, dx, dy, true, 1440f, 3168f, 3.5f)
        val xTiny = abs(tiny.cx - start.cx); val yTiny = abs(tiny.cy - start.cy)
        assertTrue("both axes have zero initial slope; xTiny=$xTiny yTiny=$yTiny", xTiny < .05f && yTiny < .05f)
        // No regression for a full-screen start: shrink opens only ~1.4px x-room and ~3.6px y-room;
        // both axes must stay ramped (0.14px / 0.37px at p=.01, not 1.4 / 3.6 followed raw).
        val full = previewFrame(screen, .01f, dx, dy, true, 1440f, 3168f, 3.5f)
        assertEquals(screen.cx, full.cx, .25f); assertEquals(screen.cy, full.cy, .5f)
        assertTrue("full-screen x at p=.01 must be ramped below 0.25px, got ${full.cx - screen.cx}", abs(full.cx - screen.cx) < .25f)
        assertTrue("full-screen y at p=.01 must be ramped below 0.5px, got ${full.cy - screen.cy}", abs(full.cy - screen.cy) < .5f)
        assertTrue("full-screen vertical preview should still follow the drag side", full.cy - screen.cy in -.5f..-.05f)
        // Vertical-down from the panel takes the lower room; still ramped and bounded.
        val down = previewFrame(start, .01f, dx, 300f, true, 1440f, 3168f, 3.5f)
        assertTrue("down y at p=.01 ramped: ${down.cy - start.cy}", down.cy - start.cy in .05f..1f)
    }

    @Test fun analyticVelocityMatchesRenderedPathIncludingClampsAndCorner() {
        fun check(path: SurfacePath, label: String) {
            val h = 2e-3f
            for (t in listOf(.08f, .2f, .37f, .52f, .71f, .86f, .95f)) {
                val analytic = path.velocityAt(t)
                val before = axes(path.sample(t - h)); val after = axes(path.sample(t + h))
                for (i in 0..5) {
                    val numeric = (after[i] - before[i]) / (2f * h * path.seconds)
                    val tol = max(2f, abs(numeric) * .015f)
                    assertEquals("$label t=$t axis=$i", numeric, analytic[i], tol)
                }
            }
            val startV = path.velocityAt(0f)
            val endV = path.velocityAt(1f)
            for (i in 0..5) {
                assertTrue("$label finite start axis $i", startV[i].isFinite())
                assertTrue("$label finite end axis $i", endV[i].isFinite())
            }
        }
        // closing to + with real momentum, opening to panel, and cancel back to full screen
        check(SurfacePath(preview, plus, quick, 3.5f, 1440f, 3168f), "close")
        check(SurfacePath(plus, panel, quick, 3.5f, 1440f, 3168f), "open")
        check(SurfacePath(preview, screen, quick, 3.5f, 1440f, 3168f), "cancel")
        // extreme inertia enters the hard window guard; derivative must stay finite and the pose
        // must remain on screen (no NaN produced by the numeric boundary in velocityAt).
        val extreme = SurfacePath(preview, plus, floatArrayOf(-2821.7f, 5600f, -5600f, -5600f, 4976.5f, -2.5f), 3.5f, 1440f, 3168f)
        for (t in listOf(.1f, .3f, .5f, .7f, .9f)) {
            val v = extreme.velocityAt(t)
            assertTrue("extreme velocityAt finite at $t: \${v.toList()}", v.all { it.isFinite() })
        }
    }

    @Test fun redirectUsesExactPathDerivativeNotBackwardFrameAverage() {
        val old = SurfacePath(preview, screen, quick, 3.5f, 1440f, 3168f)
        val h = 3e-4f
        for (t0 in listOf(.18f, .34f, .52f, .71f, .86f)) {
            val pose = old.sample(t0)
            val exact = old.velocityAt(t0)
            // What the pre-fix presenter carried: slope of one 60Hz frame ending at t0.
            val dt = .016f / old.seconds
            val prev = old.sample((t0 - dt).coerceAtLeast(0f))
            val frameAverage = FloatArray(6) { i -> (axes(pose)[i] - axes(prev)[i]) / .016f }
            // analytic must be materially different from the 16ms average somewhere (test sensitivity)
            if (t0 == .34f || t0 == .52f) {
                val delta = FloatArray(6) { abs(exact[it] - frameAverage[it]) }.max()
                assertTrue("test must exercise a curved phase (t0=$t0 maxDelta=$delta)", delta > 5f)
            }
            val next = SurfacePath(pose, plus, exact, 3.5f, 1440f, 3168f)
            val startV = next.velocityAt(0f)
            for (i in 0..5) assertEquals("redirect t0=$t0 axis=$i", exact[i], startV[i], max(1.5f, abs(exact[i]) * .015f))
            val first = axes(next.sample(h))
            for (i in 0..5) {
                val ideal = axes(pose)[i] + exact[i] * h * next.seconds
                // second-order curvature is expected; the first frame must start with the carried
                // derivative, not a fresh animation from rest or a penalised velocity cap.
                assertEquals("first redirect step t0=$t0 axis=$i", ideal, first[i], max(.12f, abs(exact[i] * h * next.seconds) * .08f))
            }
            // helper used by SourceMotion.settle: scales analytic velocity back to real time
            val atHalfScale = redirectVelocity(old, t0, .5f, FloatArray(6))
            for (i in 0..5) assertEquals("scale-scaled t0=$t0 axis=$i", exact[i] * 2f, atHalfScale[i], max(2f, abs(exact[i]) * .03f))
            val fallback = floatArrayOf(1f,2f,3f,4f,5f,6f)
            val noPath = redirectVelocity(null, t0, .5f, fallback)
            for (i in 0..5) assertEquals("drag fallback axis $i", fallback[i], noPath[i], 0f)
            assertTrue("fallback must be copied", noPath !== fallback)
        }
    }

    @Test fun exportMotionHandoffSamples() {
        val out = File("build/reports/motion-handoff.csv")
        out.parentFile.mkdirs()
        out.printWriter().use { w ->
            w.println("kind,param,axis,exact,backward16ms,delta")
            val old = SurfacePath(preview, screen, quick, 3.5f, 1440f, 3168f)
            for (t0 in listOf(.18f, .34f, .52f, .71f, .86f)) {
                val p = old.sample(t0)
                val exact = old.velocityAt(t0)
                val dt = .016f / old.seconds
                val prev = old.sample((t0 - dt).coerceAtLeast(0f))
                val avg = FloatArray(6) { i -> (axes(p)[i] - axes(prev)[i]) / .016f }
                for (i in 0..5) w.println(listOf("redirect", t0, i, exact[i], avg[i], abs(exact[i] - avg[i])).joinToString(","))
            }
            for (p in listOf(1e-5f, 1e-4f, .001f, .003f, .005f, .01f, .02f, .04f)) {
                val f = previewFrame(panel, p, -400f, -300f, true, 1440f, 3168f, 3.5f)
                w.println(listOf("preview_panel", p, "cx", f.cx - panel.cx, 0f, 0f).joinToString(","))
                w.println(listOf("preview_panel", p, "cy", f.cy - panel.cy, 0f, 0f).joinToString(","))
            }
        }
        // Sensitivity guard for the exported redirect deltas: the old 16ms backward average must
        // differ materially from the exact path derivative, otherwise this evidence proves nothing.
        val old = SurfacePath(preview, screen, quick, 3.5f, 1440f, 3168f)
        var worst = 0f
        for (t0 in listOf(.18f, .34f, .52f, .71f, .86f)) {
            val p = old.sample(t0); val exact = old.velocityAt(t0)
            val dt = .016f / old.seconds; val prev = old.sample((t0 - dt).coerceAtLeast(0f))
            for (i in 0..5) worst = max(worst, abs(exact[i] - (axes(p)[i] - axes(prev)[i]) / .016f))
        }
        assertTrue("exported redirect delta must be material: $worst", worst > 20f)
    }

    @Test fun redirectFirstFrameDiffersFromRestartAndStaysContinuousOnClose() {
        // A mid-close redirect to the same destination must not restart from zero velocity: its
        // pose at t=0 equals the in-flight pose, and its first derivative is the old path derivative.
        val old = SurfacePath(preview, plus, quick, 3.5f, 1440f, 3168f)
        for (t0 in listOf(.25f, .5f, .75f)) {
            val pose = old.sample(t0)
            val v = old.velocityAt(t0)
            val again = SurfacePath(pose, plus, v, 3.5f, 1440f, 3168f)
            assertEquals("pose continuity", pose, again.sample(0f))
            val v0 = again.velocityAt(0f)
            for (i in 0..5) assertEquals("close redirect t0=$t0 axis=$i", v[i], v0[i], max(1.5f, abs(v[i]) * .015f))
            // A restart from rest would have zero v0; ensure we really carry velocity (>1 axis).
            assertTrue("carry must be non-zero at t0=$t0", v0.any { abs(it) > 20f })
        }
    }

    @Test fun fourWayMidFlightRedirectsPreservePoseAndVelocityContinuity() {
        val zero = FloatArray(6)
        data class Case(val name: String, val old: SurfacePath, val t0: Float, val nextTarget: SurfaceFrame)
        val cases = listOf(
            Case("open_to_close", SurfacePath(plus, panel, zero, 3.5f, 1440f, 3168f), .35f, plus),
            Case("close_to_reopen", SurfacePath(preview, plus, quick, 3.5f, 1440f, 3168f), .22f, screen),
            Case("cancel_to_commit", SurfacePath(preview, screen, quick, 3.5f, 1440f, 3168f), .25f, plus),
            Case("commit_to_cancel", SurfacePath(preview, plus, quick, 3.5f, 1440f, 3168f), .08f, screen),
        )
        val h = 3e-4f
        for (c in cases) {
            val pose = c.old.sample(c.t0)
            val exact = c.old.velocityAt(c.t0)
            val next = SurfacePath(pose, c.nextTarget, exact, 3.5f, 1440f, 3168f)
            assertEquals("${c.name} pose continuity", pose, next.sample(0f))
            val v0 = next.velocityAt(0f)
            val first = axes(next.sample(h))
            for (i in 0..5) {
                val tol = if (i == 5) max(.02f, abs(exact[i]) * .05f) else max(3f, abs(exact[i]) * .04f)
                assertEquals("${c.name} v0 axis=$i", exact[i], v0[i], tol)
                val ideal = axes(pose)[i] + exact[i] * h * next.seconds
                assertEquals("${c.name} step axis=$i", ideal, first[i], max(.15f, abs(exact[i] * h * next.seconds) * .10f))
            }
        }
    }
}
