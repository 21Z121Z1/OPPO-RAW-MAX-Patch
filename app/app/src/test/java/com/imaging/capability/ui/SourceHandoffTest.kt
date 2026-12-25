package com.imaging.capability.ui

import com.imaging.capability.ui.components.SourceHandoff
import com.imaging.capability.ui.components.smoothStep
import com.imaging.capability.ui.components.SurfaceFrame
import com.imaging.capability.ui.components.SurfacePath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class SourceHandoffTest {
    private val density = 3.5f

    @Test fun handoffCurvesAreComplementaryAndBounded() {
        for (errDp in 0..40) {
            val errPx = errDp * density
            val h = SourceHandoff.sourceButtonAlpha(errPx, density)
            val m = SourceHandoff.sourceDepartureAlpha(errPx, density)
            assertTrue("h in [0,1] at errDp=$errDp: $h", h in 0f..1f)
            assertEquals("h + m must equal 1 at errDp=$errDp", 1f, h + m, 1e-5f)
        }
        assertEquals(1f, SourceHandoff.sourceButtonAlpha(0f, density), 0f)
        assertEquals(0f, SourceHandoff.sourceDepartureAlpha(0f, density), 0f)
        assertEquals(0f, SourceHandoff.sourceButtonAlpha(2.4f * density, density), 0f)
        assertEquals(1f, SourceHandoff.sourceDepartureAlpha(2.4f * density, density), 0f)
    }

    private fun checkPath(
        label: String, path: SurfacePath,
        left: Float, top: Float, right: Float, bottom: Float,
    ) {
        val ox = (left + right) * 0.5f
        val oy = (top + bottom) * 0.5f
        val ow = right - left
        for (hz in intArrayOf(60, 120)) {
            val dt = 1f / hz
            var elapsed = 0f
            var step = 0
            while (true) {
                val t = (elapsed / path.seconds).coerceIn(0f, 1f)
                val f = path.sample(t)
                val errPx = SourceHandoff.originErrorPx(f, left, top, right, bottom)
                val h = SourceHandoff.sourceButtonAlpha(errPx, density)
                val m = SourceHandoff.sourceDepartureAlpha(errPx, density)
                assertEquals("$label@$hz step=$step icon coverage never dips", 1f, h + m, 1e-5f)

                if (errPx > 2.4f * density) {
                    assertEquals("$label@$hz step=$step real button must hide when shell departs", 0f, h, 1e-5f)
                }
                if (h > 0.05f && m > 0.05f) {
                    val dx = abs(f.cx - ox)
                    val dy = abs(f.cy - oy)
                    val dw = abs(f.width - ow) * 0.5f
                    assertTrue("$label@$hz step=$step center dx too large while crossfading: $dx", dx < 4f * density)
                    assertTrue("$label@$hz step=$step center dy too large while crossfading: $dy", dy < 4f * density)
                    assertTrue("$label@$hz step=$step half-size dw too large while crossfading: $dw", dw < 4.5f * density)
                }
                if (t >= 1f) break
                elapsed += dt
                step++
                assertTrue("$label@$hz did not converge", step < 1000)
            }
            // At the resting source endpoint (start for open, end for close) the real trigger is
            // fully visible; at the expanded endpoint (start for close, end for open) it is hidden.
            val srcEnd = if (path.toFrame().open < 0.5f) path.sample(1f) else path.sample(0f)
            val expEnd = if (path.toFrame().open < 0.5f) path.sample(0f) else path.sample(1f)
            assertEquals("$label exact source coincidence", 0f,
                SourceHandoff.originErrorPx(srcEnd, left, top, right, bottom), 0.5f)
            assertEquals("$label source fully visible at resting endpoint", 1f,
                SourceHandoff.sourceButtonAlpha(
                    SourceHandoff.originErrorPx(srcEnd, left, top, right, bottom), density,
                ), 1e-5f)
            assertEquals("$label source hidden at expanded endpoint", 0f,
                SourceHandoff.sourceButtonAlpha(
                    SourceHandoff.originErrorPx(expEnd, left, top, right, bottom), density,
                ), 1e-5f)
        }
    }

    @Test fun aboutOpenAndCloseHandoffIsSpatiallyCoincident() {
        // 48 dp circle at (1300, 293) on density 3.5 -> [1216, 209, 1384, 377]
        val source = SurfaceFrame(1300f, 293f, 168f, 168f, 84f, 0f)
        val expanded = SurfaceFrame(720f, 1584f, 1440f, 3168f, 0f, 1f)
        val close = SurfacePath(expanded, source, FloatArray(6), density, 1440f, 3168f, true)
        val open = SurfacePath(source, expanded, FloatArray(6), density, 1440f, 3168f, true)
        checkPath("aboutClose", close, 1216f, 209f, 1384f, 377f)
        checkPath("aboutOpen", open, 1216f, 209f, 1384f, 377f)
        assertEquals("about start coincident", 1f,
            SourceHandoff.sourceButtonAlpha(
                SourceHandoff.originErrorPx(open.sample(0f), 1216f, 209f, 1384f, 377f), density,
            ), 1e-5f)
    }

    @Test fun settingsOpenAndCloseHandoffIsSpatiallyCoincident() {
        // Bottom-left Settings accessory [56, 2846, 252, 3042]
        val source = SurfaceFrame(154f, 2944f, 196f, 196f, 98f, 0f)
        val expanded = SurfaceFrame(720f, 1680f, 1356f, 2400f, 84f, 1f)
        val close = SurfacePath(expanded, source, FloatArray(6), density, 1440f, 3168f, true)
        val open = SurfacePath(source, expanded, FloatArray(6), density, 1440f, 3168f, true)
        checkPath("settingsClose", close, 56f, 2846f, 252f, 3042f)
        checkPath("settingsOpen", open, 56f, 2846f, 252f, 3042f)
    }

    @Test fun morphShellScaleIsContinuousWithoutHardThreshold() {
        var prev = SourceHandoff.morphShellScale(SurfaceFrame(110f, 2248f, 126f, 126f, 63f, 0f, 0.975f))
        for (i in 1..200) {
            val open = i / 1000f
            val f = SurfaceFrame(110f, 2248f, 126f, 126f, 63f, open, 0.975f)
            val s = SourceHandoff.morphShellScale(f)
            assertTrue("morphShellScale jump at open=$open: $prev -> $s", kotlin.math.abs(s - prev) < 0.004f)
            prev = s
        }
        assertEquals(0.975f, SourceHandoff.morphShellScale(SurfaceFrame(110f, 2248f, 126f, 126f, 63f, 0.02f, 0.975f)), 1e-6f)
        assertEquals(1f, SourceHandoff.morphShellScale(SurfaceFrame(540f, 1200f, 1000f, 1700f, 70f, 0.5f, 0.975f)), 1e-6f)
    }

    @Test fun morphIconsArePixelConcentricWheneverRealSourceIconIsVisible() {
        val cases = listOf(
            Triple("settings", SurfaceFrame(154f, 2944f, 196f, 196f, 98f, 0f, 1f),
                SurfaceFrame(720f, 1680f, 1356f, 2400f, 84f, 1f, 1f)),
            Triple("about", SurfaceFrame(1300f, 293f, 168f, 168f, 84f, 0f, 1f),
                SurfaceFrame(720f, 1584f, 1440f, 3168f, 0f, 1f, 1f)),
        )
        for ((name, src, exp) in cases) {
            val left = src.cx - src.width * .5f
            val top = src.cy - src.height * .5f
            val right = src.cx + src.width * .5f
            val bottom = src.cy + src.height * .5f
            for (path in listOf(SurfacePath(src, exp, FloatArray(6), density, 1440f, 3168f, true),
                               SurfacePath(exp, src, FloatArray(6), density, 1440f, 3168f, true))) {
                for (i in 0..1200) {
                    val t = i / 1200f
                    val f = path.sample(t)
                    val err = SourceHandoff.originErrorPx(f, left, top, right, bottom)
                    val h = SourceHandoff.sourceButtonAlpha(err, density)
                    val k = SourceHandoff.sourceIconConverge(err, density)
                    if (h > 0f) {
                        assertEquals("$name k==1 whenever h>0 at t=$t", 1f, k, 0f)
                        val icx = f.cx + (src.cx - f.cx) * k
                        val icy = f.cy + (src.cy - f.cy) * k
                        assertEquals("$name icon x coincident", src.cx, icx, 1e-4f)
                        assertEquals("$name icon y coincident", src.cy, icy, 1e-4f)
                    }
                    if (k in 0.001f..0.999f) {
                        assertEquals("$name convergence strictly outside alpha overlap", 0f, h, 0f)
                    }
                }
            }
        }
    }

    @Test fun aboutNativeReplicaHandoffIsBinaryNonOverlappingAndSteadyIcon() {
        // Curve invariants over a wide errPx range (covers fractional-pixel dense sweep).
        for (i in 0..10000) {
            val errPx = i * 0.2f // 0 .. 2000 px
            val realA = SourceHandoff.aboutRealSourceAlpha(errPx, density)
            val discA = SourceHandoff.aboutLandingDiscAlpha(errPx, density)
            val coverA = SourceHandoff.aboutShellCoverAlpha(errPx, density)
            val iconA = SourceHandoff.aboutAdheringIconAlpha(errPx, density)
            assertTrue("realA binary at errPx=$errPx", realA == 0f || realA == 1f)
            assertTrue("discA binary at errPx=$errPx", discA == 0f || discA == 1f)
            assertEquals("real and replica native materials never overlap", 0f, realA * discA, 0f)
            assertTrue("cover in [0,1]", coverA in 0f..1f)
            if (realA == 0f) {
                assertTrue("opaque backing behind icon at errPx=$errPx", discA == 1f || coverA == 1f)
            }
            if (iconA > 0f) {
                assertEquals("adhering icon never overlaps real icon", 0f, realA, 0f)
            }
            if (errPx > SourceHandoff.REAL_SOURCE_TOGGLE_ERR_DP * density && coverA < 1f) {
                assertEquals("icon at exact full strength throughout cover crossfade", 1f, iconA, 0f)
            }
        }

        val source = SurfaceFrame(1300f, 293f, 168f, 168f, 84f, 0f, 1f)
        val expanded = SurfaceFrame(720f, 1584f, 1440f, 3168f, 0f, 1f, 1f)
        for (path in listOf(
            SurfacePath(expanded, source, FloatArray(6), density, 1440f, 3168f, true),
            SurfacePath(source, expanded, FloatArray(6), density, 1440f, 3168f, true),
        )) {
            for (hz in intArrayOf(60, 120)) {
                val dt = 1f / hz
                var elapsed = 0f
                var prevF: SurfaceFrame? = null
                var prevRealA = -1f
                var prevDiscCx = 0f
                var prevDiscCy = 0f
                var prevDiscSide = 0f
                var prevFree = -1f
                var step = 0
                while (true) {
                    val t = (elapsed / path.seconds).coerceIn(0f, 1f)
                    val f = path.sample(t)
                    val errPx = SourceHandoff.originErrorPx(f, 1216f, 209f, 1384f, 377f)
                    val realA = SourceHandoff.aboutRealSourceAlpha(errPx, density)
                    val iconA = SourceHandoff.aboutAdheringIconAlpha(errPx, density)
                    val spec = SourceHandoff.aboutLandingDiscSpec(
                        f, 1300f, 293f, 168f, errPx, density,
                    )
                    // Binary toggle frames must be deep inside the exact-origin lock zone:
                    // disc and icon geometry must equal origin to sub-pixel precision on toggle.
                    if (prevRealA != -1f && realA != prevRealA) {
                        if (errPx <= 3.5f * density) {
                            assertEquals("close/near toggle disc cx exact origin", 1300f, spec.cx, 1e-3f)
                            assertEquals("close/near toggle disc cy exact origin", 293f, spec.cy, 1e-3f)
                            assertEquals("close/near toggle disc side exact origin", 168f, spec.side, 1e-3f)
                        } else {
                            // Large 60 Hz first-frame jump past lock zone: release is damped and
                            // icon scale stays 1.
                            val dCx = abs(spec.cx - 1300f)
                            val dCy = abs(spec.cy - 293f)
                            assertTrue("jump toggle disc dx bounded ($dCx)", dCx < abs(f.cx - 1300f))
                            assertTrue("jump toggle disc dy bounded ($dCy)", dCy < abs(f.cy - 293f))
                            assertEquals("jump toggle icon scale still 1", 1f, SourceHandoff.aboutIconScale(errPx, density), 0f)
                        }
                    }
                    if (iconA > 0f && errPx <= 7.5f * density) {
                        val lock = SourceHandoff.aboutIconOriginLock(errPx, density)
                        val icx = 1300f + (f.cx - 1300f) * (1f - lock)
                        val icy = 293f + (f.cy - 293f) * (1f - lock)
                        assertEquals("icon cx == origin cx at swap", 1300f, icx, 1e-4f)
                        assertEquals("icon cy == origin cy at swap", 293f, icy, 1e-4f)
                        assertEquals("icon scale == 1 at swap", 1f, SourceHandoff.aboutIconScale(errPx, density), 0f)
                    }
                    val pf = prevF
                    if (pf != null && spec.alpha == 1f &&
                        SourceHandoff.aboutLandingDiscAlpha(
                            SourceHandoff.originErrorPx(pf, 1216f, 209f, 1384f, 377f), density,
                        ) == 1f
                    ) {
                        val free = SourceHandoff.aboutShellCoverAlpha(errPx, density)
                        val shellSide = minOf(f.width, f.height) * SourceHandoff.morphShellScale(f)
                        val pfSide = minOf(pf.width, pf.height) * SourceHandoff.morphShellScale(pf)
                        assertTrue("disc cx Lipschitz smooth",
                            abs(spec.cx - prevDiscCx) <= abs(f.cx - pf.cx) + abs(free - prevFree) * abs(f.cx - 1300f) + 0.5f)
                        assertTrue("disc cy Lipschitz smooth",
                            abs(spec.cy - prevDiscCy) <= abs(f.cy - pf.cy) + abs(free - prevFree) * abs(f.cy - 293f) + 0.5f)
                        assertTrue("disc side Lipschitz smooth",
                            abs(spec.side - prevDiscSide) <= abs(shellSide - pfSide) + abs(free - prevFree) * abs(shellSide - 168f) + 0.5f)
                    }
                    prevF = f
                    prevRealA = realA
                    prevDiscCx = spec.cx
                    prevDiscCy = spec.cy
                    prevDiscSide = spec.side
                    prevFree = SourceHandoff.aboutShellCoverAlpha(errPx, density)
                    if (t >= 1f) break
                    elapsed += dt
                    step++
                    assertTrue("converges", step < 1000)
                }
            }
        }
    }

    @Test fun aboutMorphShellMatchesFullSilhouetteWithZeroDoubleContour() {
        val f = SurfaceFrame(cx = 1220f, cy = 410f, width = 260f, height = 420f, corner = 72f, open = 0.08f, sourceScale = 0.98f)
        val errPx = SourceHandoff.originErrorPx(f, 1216f, 209f, 1384f, 377f)
        val spec = SourceHandoff.aboutMorphShellSpec(f, errPx, density)
        val s = SourceHandoff.morphShellScale(f)
        assertEquals(f.cx, spec.cx, 1e-4f)
        assertEquals(f.cy, spec.cy, 1e-4f)
        assertEquals(f.width * s, spec.width, 1e-4f)
        assertEquals(f.height * s, spec.height, 1e-4f)
        assertEquals(f.corner * s, spec.corner, 1e-4f)
        assertTrue("morph shell active until cover reaches opaque", spec.alpha == 1f || SourceHandoff.aboutShellCoverAlpha(errPx, density) >= 1f)
    }

    @Test fun subPixelBoundaryLandingGuaranteesZeroLastFrameJumpAcrossAllThreeControls() {
        val cases = listOf(
            Triple("settings", SurfaceFrame(154f, 2944f, 196f, 196f, 98f, 0f),
                SurfaceFrame(720f, 1680f, 1356f, 2400f, 84f, 1f)),
            Triple("gallery", SurfaceFrame(1286f, 2944f, 196f, 196f, 98f, 0f),
                SurfaceFrame(720f, 1584f, 1440f, 3168f, 0f, 1f)),
            Triple("about", SurfaceFrame(1300f, 293f, 168f, 168f, 84f, 0f),
                SurfaceFrame(720f, 1584f, 1440f, 3168f, 0f, 1f)),
        )
        for ((name, src, exp) in cases) {
            val left = src.cx - src.width * 0.5f
            val top = src.cy - src.height * 0.5f
            val right = src.cx + src.width * 0.5f
            val bottom = src.cy + src.height * 0.5f
            val close = SurfacePath(exp, src, FloatArray(6), density, 1440f, 3168f, true)
            for (hz in intArrayOf(60, 120)) {
                val dt = 1f / hz
                var elapsed = 0f
                var prevAlpha = 0f
                var swapCount = 0
                var swapBoundaryErr = Float.MAX_VALUE
                while (true) {
                    val t = (elapsed / close.seconds).coerceIn(0f, 1f)
                    val f = close.sample(t)
                    val bErr = SourceHandoff.boundaryErrorPx(f, left, top, right, bottom)
                    val a = SourceHandoff.binaryRealSourceAlpha(bErr, density)
                    assertTrue("$name@$hz binary alpha", a == 0f || a == 1f)
                    if (prevAlpha == 0f && a == 1f) {
                        swapCount++
                        swapBoundaryErr = bErr
                    }
                    prevAlpha = a
                    if (t >= 1f) break
                    elapsed += dt
                }
                assertEquals("$name@$hz swaps cleanly once on close", 1, swapCount)
                assertTrue(
                    "$name@$hz edge+corner jump at swap must be <= 1.1px (got $swapBoundaryErr)",
                    swapBoundaryErr <= 1.1f,
                )
            }
        }
    }
}
