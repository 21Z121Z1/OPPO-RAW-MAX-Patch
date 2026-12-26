package com.imaging.capability.ui

import com.imaging.capability.ui.components.LiquidBridgeSolve
import com.imaging.capability.ui.components.LiquidMetaballGeometry
import com.imaging.capability.ui.components.SurfaceFrame
import com.imaging.capability.ui.components.blendArgbInt
import com.imaging.capability.ui.components.defaultOpticalBlurMaxPx
import com.imaging.capability.ui.components.hdrSelectionBaseColorArgb
import com.imaging.capability.ui.components.hdrSelectionHeadroom
import com.imaging.capability.ui.components.opticalBlurRadiusPx
import com.imaging.capability.ui.components.opticalDepthScale
import com.imaging.capability.ui.components.sdrHintColorArgb
import com.imaging.capability.ui.components.unifiedModalBlurProgress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiquidMorphAndBlurTest {
    @Test
    fun opticalBlurRadiusRampsMonotonicallyWithPredictiveBackPlateau() {
        val maxPx = defaultOpticalBlurMaxPx(3.5f)
        assertTrue("3.5x density background blur should balance bokeh and glass contrast ($maxPx)", maxPx in 24..30)
        assertEquals(0, opticalBlurRadiusPx(0f, maxPx))
        assertEquals(0, opticalBlurRadiusPx(0.002f, maxPx))
        assertEquals(maxPx, opticalBlurRadiusPx(1f, maxPx))
        // Continuous zero-deadzone response across [0..1] so pulling predictive back immediately
        // sharpens the entire background rather than freezing on a flat plateau.
        assertTrue(
            "radius at p=0.82 should already be below maxPx ($maxPx)",
            opticalBlurRadiusPx(0.82f, maxPx) < maxPx,
        )
        var prevR = 0
        var prevS = 1f
        for (i in 0..100) {
            val p = i / 100f
            val r = opticalBlurRadiusPx(p, maxPx)
            val s = opticalDepthScale(p)
            assertTrue("blur radius monotone at p=$p: $prevR -> $r", r >= prevR)
            assertTrue("depth scale monotone at p=$p: $prevS -> $s", s <= prevS + 1e-6f)
            assertTrue("depth scale bounded", s in 0.97f..1f)
            prevR = r
            prevS = s
        }
        assertEquals(1f, opticalDepthScale(0f), 1e-6f)
        assertEquals(0.972f, opticalDepthScale(1f), 1e-4f)
    }

    @Test
    fun unifiedModalBlurProgressIsContinuousAcrossDragCancelAndCommit() {
        // Zero cliff when starting drag (d: 0 -> 0.01)
        val atZero = unifiedModalBlurProgress(1f, 0f, 1f)
        val atStart = unifiedModalBlurProgress(1f, 0.01f, 1f)
        assertTrue("No cliff at drag start: $atZero -> $atStart", kotlin.math.abs(atZero - atStart) < 0.01f)

        // Strictly monotonic decrease as finger pulls further out
        var prev = atZero
        for (i in 1..20) {
            val cur = unifiedModalBlurProgress(0.92f, i / 20f, 1f)
            assertTrue("Blur must monotonically sharpen while pulling back", cur <= prev + 1e-6f)
            prev = cur
        }

        // At commit (say open=0.88, drag=0.6), freezing ratio = curBlur / open guarantees ZERO upward jump!
        val openAtRelease = 0.88f
        val dragAtRelease = 0.60f
        val curBlur = unifiedModalBlurProgress(openAtRelease, dragAtRelease, 1f)
        val frozenRatio = curBlur / openAtRelease
        val rightAfterRelease = unifiedModalBlurProgress(openAtRelease, 0f, frozenRatio)
        assertEquals("Zero jump on commit release", curBlur, rightAfterRelease, 1e-5f)
        val midClose = unifiedModalBlurProgress(openAtRelease * 0.5f, 0f, frozenRatio)
        assertTrue("Monotonic decay after commit", midClose < rightAfterRelease)
        assertEquals(0f, unifiedModalBlurProgress(0f, 0f, frozenRatio), 1e-6f)
    }

    @Test
    fun perSurfaceBlurChannelIsContinuousAcrossPredictiveBackAndInterruptions() {
        val source = SurfaceFrame(154f, 2944f, 196f, 196f, 98f, 0f)
        val expanded = SurfaceFrame(720f, 1549f, 1356f, 2408f, 112f, 1f)

        // 1. Mid-open predictive-back grab: zero cliff at p=1e-5 even with synthetic dx.
        val openPath = com.imaging.capability.ui.components.SurfacePath(source, expanded, FloatArray(6), 3.5f, 1440f, 3168f)
        val midOpen = openPath.sample(0.35f)
        assertEquals("Normal open keeps blur == open", midOpen.open, midOpen.blur, 1e-5f)
        val grabStart = com.imaging.capability.ui.components.previewFrame(midOpen, 1e-5f, 220f, 40f, false, 1440f, 3168f, 3.5f)
        assertEquals("Zero cliff on predictive-back start", midOpen.blur, grabStart.blur, 1e-4f)

        // 2. Full predictive-back pull sharpens blur monotonically from 1.0 down to ~0.36.
        var prevDragBlur = 1f
        for (i in 1..25) {
            val p = i / 25f
            val f = com.imaging.capability.ui.components.previewFrame(expanded, p, 520f * p, 60f * p, false, 1440f, 3168f, 3.5f)
            assertTrue("Blur must monotonically sharpen on back drag at p=$p", f.blur <= prevDragBlur + 1e-6f)
            prevDragBlur = f.blur
        }
        assertEquals("Full predictive-back pull settles at 0.36x blur", 0.36f, prevDragBlur, 0.01f)

        // 3. Predictive-back commit decays strictly monotonically from ~0.36 -> 0 (even with positive release velocity).
        val dragged = com.imaging.capability.ui.components.previewFrame(expanded, 0.9f, 480f, 40f, false, 1440f, 3168f, 3.5f)
        val commitPath = com.imaging.capability.ui.components.SurfacePath(
            from = dragged,
            to = source,
            velocity = FloatArray(6),
            density = 3.5f,
            screenWidth = 1440f,
            screenHeight = 3168f,
            blurVelocity = +1.8f, // adversarial slight rebound velocity right before lift
        )
        var prevCloseBlur = dragged.blur
        for (i in 0..50) {
            val cur = commitPath.sample(i / 50f).blur
            assertTrue("Commit close must NEVER swell upward (step $i: $prevCloseBlur -> $cur)", cur <= prevCloseBlur + 1e-5f)
            prevCloseBlur = cur
        }
        assertEquals("Commit close lands cleanly at 0", 0f, commitPath.sample(1f).blur, 1e-6f)

        // 4. Mid-close reopen interruption: smoothly climbs from mid-close blur all the way back to 1.0f!
        val midClosePose = commitPath.sample(0.35f)
        val midCloseBlurVel = commitPath.blurVelocityAt(0.35f)
        val reopenPath = com.imaging.capability.ui.components.SurfacePath(
            from = midClosePose,
            to = expanded,
            velocity = commitPath.velocityAt(0.35f),
            density = 3.5f,
            screenWidth = 1440f,
            screenHeight = 3168f,
            blurVelocity = midCloseBlurVel,
        )
        assertEquals("Zero jump on reopen start", midClosePose.blur, reopenPath.sample(0f).blur, 1e-5f)
        assertEquals("Reopen reaches full 1.0 blur (never stuck at 0.36)", 1f, reopenPath.sample(1f).blur, 1e-5f)
        assertTrue("Reopen midpoint rises above 0.5", reopenPath.sample(0.45f).blur > 0.5f)

        // 5. Predictive-back cancel interrupted by tap-close: zero jump at handoff & monotonic decay to 0.
        val cancelPath = com.imaging.capability.ui.components.SurfacePath(
            from = dragged,
            to = expanded,
            velocity = FloatArray(6),
            density = 3.5f,
            screenWidth = 1440f,
            screenHeight = 3168f,
            blurVelocity = -0.5f,
        )
        val midCancelPose = cancelPath.sample(0.25f)
        val midCancelVel = cancelPath.blurVelocityAt(0.25f)
        assertTrue("Cancel rebound is actively rising", midCancelVel > 0.5f)
        val interruptedClose = com.imaging.capability.ui.components.SurfacePath(
            from = midCancelPose,
            to = source,
            velocity = cancelPath.velocityAt(0.25f),
            density = 3.5f,
            screenWidth = 1440f,
            screenHeight = 3168f,
            blurVelocity = midCancelVel,
        )
        assertEquals("Zero jump at cancel->close interrupt", midCancelPose.blur, interruptedClose.sample(0f).blur, 1e-5f)
        var prevInt = midCancelPose.blur
        for (i in 1..40) {
            val cur = interruptedClose.sample(i / 40f).blur
            assertTrue("Cancel->close interrupt must not swell upward ($prevInt -> $cur)", cur <= prevInt + 1e-5f)
            prevInt = cur
        }
        assertEquals(0f, interruptedClose.sample(1f).blur, 1e-6f)

        // 6. Cross-overlay interruption: A closing from predictive back while B opens stays C0-continuous via maxOf.
        var prevCombined = commitPath.sample(0f).blur
        for (i in 1..50) {
            val t = i / 50f
            val blurA = commitPath.sample(t).blur
            val blurB = openPath.sample(t).blur
            val combined = maxOf(blurA, blurB)
            assertTrue("Cross-overlay maxOf stays continuous (delta=${kotlin.math.abs(combined - prevCombined)})",
                kotlin.math.abs(combined - prevCombined) < 0.12f)
            prevCombined = combined
        }
        assertEquals("Cross-overlay ends at full 1.0 blur for B", 1f, prevCombined, 1e-5f)
    }

    @Test
    fun groupedCardMorphSynchronizesActiveAndNeighborCornersContinuously() {
        val basePx = 84f // 24dp @ 3.5x
        assertEquals(0f, com.imaging.capability.ui.components.GroupedCardMorph.activeTopCornerPx(basePx, 0f, true), 1e-4f)
        assertEquals(0f, com.imaging.capability.ui.components.GroupedCardMorph.activeBottomCornerPx(basePx, 0f, true), 1e-4f)
        assertEquals(basePx, com.imaging.capability.ui.components.GroupedCardMorph.activeTopCornerPx(basePx, 0f, false), 1e-4f)
        assertEquals(0f, com.imaging.capability.ui.components.GroupedCardMorph.neighborExposedCornerDp(0f), 1e-4f)
        assertEquals(0f, com.imaging.capability.ui.components.GroupedCardMorph.neighborRecoilDp(0f, true), 1e-4f)
        assertEquals(0f, com.imaging.capability.ui.components.GroupedCardMorph.lowerNeighborDividerAlpha(0f, morphOwnsSeam = true), 1e-4f)
        assertEquals(1f, com.imaging.capability.ui.components.GroupedCardMorph.rimToDividerSeamProgress(0f), 1e-4f)
        assertEquals(0.5f, com.imaging.capability.ui.components.GroupedCardMorph.seamStrokeDp(0f), 1e-4f)
        assertEquals(18f * 3.5f, com.imaging.capability.ui.components.GroupedCardMorph.seamInsetPx(0f, 3.5f, 0f), 1e-3f)

        val midActive = com.imaging.capability.ui.components.GroupedCardMorph.activeTopCornerPx(basePx, 0.21f, true)
        val midNeighbor = com.imaging.capability.ui.components.GroupedCardMorph.neighborExposedCornerDp(0.21f)
        assertTrue("Mid-flight flat edge should be strictly between 0 and base", midActive in 10f..(basePx - 10f))
        assertTrue("Mid-flight neighbor corner should be strictly between 0 and 24dp", midNeighbor in 2f..22f)
        assertTrue("Upper neighbor recoils upward", com.imaging.capability.ui.components.GroupedCardMorph.neighborRecoilDp(0.21f, true) < 0f)
        assertTrue("Lower neighbor recoils downward", com.imaging.capability.ui.components.GroupedCardMorph.neighborRecoilDp(0.21f, false) > 0f)
        val midSeam = com.imaging.capability.ui.components.GroupedCardMorph.rimToDividerSeamProgress(0.21f)
        assertTrue("Mid-flight rim-to-divider seam blends smoothly", midSeam in 0.1f..0.9f)

        assertEquals(basePx, com.imaging.capability.ui.components.GroupedCardMorph.activeTopCornerPx(basePx, 1f, true), 1e-4f)
        assertEquals(basePx, com.imaging.capability.ui.components.GroupedCardMorph.activeBottomCornerPx(basePx, 1f, true), 1e-4f)
        assertEquals(24f, com.imaging.capability.ui.components.GroupedCardMorph.neighborExposedCornerDp(1f), 1e-4f)
        assertEquals(-4f, com.imaging.capability.ui.components.GroupedCardMorph.neighborRecoilDp(1f, true), 1e-4f)
        assertEquals(4f, com.imaging.capability.ui.components.GroupedCardMorph.neighborRecoilDp(1f, false), 1e-4f)
        assertEquals(0f, com.imaging.capability.ui.components.GroupedCardMorph.rimToDividerSeamProgress(1f), 1e-4f)
        assertEquals(1.0f, com.imaging.capability.ui.components.GroupedCardMorph.seamStrokeDp(1f), 1e-4f)
    }

    @Test
    fun liquidMetaballSolveNeverThrowsOnDeepOverlapOrDegenerateCollapsePoses() {
        val solve = LiquidBridgeSolve()
        // Exact crash pose captured on Find X9 Ultra during Photo Picker predictive-back commit:
        // rA = 98f (rA*0.25 = 24.5f), rB = 112f (rB*0.25 = 28f), center distance d ~ 14.67px.
        val exactCrashFrame = SurfaceFrame(
            cx = 922f,
            cy = 2948f,
            width = 300f,
            height = 360f,
            corner = 112f,
            open = 0.24f,
        )
        assertFalse(
            "Deeply overlapping collapse pose must hide bridge instead of throwing",
            LiquidMetaballGeometry.solve(907.33f, 2948f, 98f, exactCrashFrame, 3.5f, solve),
        )
        assertFalse(solve.visible)

        // Sweep overlapping, touching, tiny, huge, and non-finite poses across open in [0, 1].
        val distances = floatArrayOf(0f, 0.5f, 2f, 10f, 14.67f, 25f, 45f, 80f, 120f, 180f, 240f, 360f)
        val widths = floatArrayOf(0f, 1f, 2.5f, 20f, 196f, 600f, 1440f)
        val corners = floatArrayOf(-5f, 0f, 0.5f, 40f, 98f, 112f, 300f)
        val opens = floatArrayOf(-0.1f, 0f, 0.01f, 0.12f, 0.28f, 0.45f, 0.46f, 0.9f, 1f)
        for (d in distances) {
            for (w in widths) {
                for (c in corners) {
                    for (o in opens) {
                        val visible = LiquidMetaballGeometry.solve(
                            anchorX = 500f,
                            anchorY = 2954f,
                            anchorRadius = 98f,
                            frame = SurfaceFrame(500f + d, 2954f, w, w * 1.1f, c, o),
                            density = 3.5f,
                            out = solve,
                        )
                        if (visible) {
                            assertTrue(
                                "All Bezier coordinates must be finite when visible",
                                listOf(
                                    solve.ax, solve.ay, solve.bx, solve.by,
                                    solve.a1x, solve.a1y, solve.c1ax, solve.c1ay,
                                    solve.c1bx, solve.c1by, solve.b1x, solve.b1y,
                                    solve.b2x, solve.b2y, solve.c2bx, solve.c2by,
                                    solve.c2ax, solve.c2ay, solve.a2x, solve.a2y,
                                    solve.strength,
                                ).all { it.isFinite() },
                            )
                            assertTrue("strength in (0, 1]", solve.strength in 0f..1f)
                        }
                    }
                }
            }
        }
        // Non-finite guard
        assertFalse(
            LiquidMetaballGeometry.solve(Float.NaN, 100f, 98f, SurfaceFrame(200f, 100f, 200f, 200f, 98f, 0.2f), 3.5f, solve),
        )
    }

    @Test
    fun liquidMetaballBridgeConnectsNearBottomBarAndPinchesOffCleanly() {
        val solve = LiquidBridgeSolve()
        val density = 3.5f
        // Capsule left endcap at (517, 2954), radius 98 px; Settings circle starts at (279, 2954), radius 98 px (gap 42 px = 12 dp).
        val anchorX = 517f
        val anchorY = 2954f
        val anchorR = 98f

        // At rest (open == 0) the bridge must not draw.
        assertFalse(LiquidMetaballGeometry.solve(anchorX, anchorY, anchorR, SurfaceFrame(279f, 2954f, 196f, 196f, 98f, 0f), density, solve))
        assertFalse(solve.visible)

        // Early lift-off right beside the capsule: subtle kiss meniscus forms with finite geometry.
        assertTrue(LiquidMetaballGeometry.solve(anchorX, anchorY, anchorR, SurfaceFrame(300f, 2938f, 212f, 218f, 98f, 0.055f), density, solve))
        assertTrue(solve.visible)
        assertTrue("early bridge should stay subtle (0.03..0.45), was ${solve.strength}", solve.strength in 0.03f..0.45f)
        val nearStrength = solve.strength
        assertTrue(
            listOf(solve.a1x, solve.a1y, solve.c1ax, solve.c1ay, solve.c1bx, solve.c1by, solve.b1x, solve.b1y,
                solve.b2x, solve.b2y, solve.c2bx, solve.c2by, solve.c2ax, solve.c2ay, solve.a2x, solve.a2y).all { it.isFinite() },
        )

        // Slightly further separation: bridge weakens monotonically or pinches off quickly.
        val midVisible = LiquidMetaballGeometry.solve(anchorX, anchorY, anchorR, SurfaceFrame(295f, 2905f, 224f, 232f, 100f, 0.11f), density, solve)
        if (midVisible) assertTrue("bridge must weaken as it stretches", solve.strength < nearStrength)

        // Past open=0.16 or >18dp gap: bridge is completely detached (never reaches across screen).
        assertFalse(LiquidMetaballGeometry.solve(anchorX, anchorY, anchorR, SurfaceFrame(410f, 2680f, 520f, 640f, 108f, 0.22f), density, solve))
        assertFalse(LiquidMetaballGeometry.solve(anchorX, anchorY, anchorR, SurfaceFrame(720f, 1551f, 1356f, 2408f, 112f, 0.60f), density, solve))
        assertFalse(solve.visible)
    }

    @Test
    fun hdrSelectionHeadroomAndAdaptivePaletteBlendAreContinuous() {
        // Zero selected stays at 1.0x SDR baseline in both light and dark.
        assertEquals(1.0f, hdrSelectionHeadroom(0, 0f), 1e-6f)
        assertEquals(1.0f, hdrSelectionHeadroom(0, 1f), 1e-6f)

        // Selecting items elevates headroom into true HDR range and blends smoothly across darkFraction.
        val lightHdr = hdrSelectionHeadroom(3, 0f)
        val midHdr = hdrSelectionHeadroom(3, 0.5f)
        val darkHdr = hdrSelectionHeadroom(3, 1f)
        assertTrue("light glass HDR boost >= 2.3x, was $lightHdr", lightHdr >= 2.3f)
        assertTrue("dark glass HDR boost > light boost, was $darkHdr vs $lightHdr", darkHdr > lightHdr)
        assertEquals((lightHdr + darkHdr) * 0.5f, midHdr, 1e-4f)

        // Adaptive color interpolation is exact at endpoints and smooth at midpoint.
        assertEquals(0xFF0070F0.toInt(), hdrSelectionBaseColorArgb(0f))
        assertEquals(0xFFFFFFFF.toInt(), hdrSelectionBaseColorArgb(1f))
        val midColor = hdrSelectionBaseColorArgb(0.5f)
        assertTrue("midpoint red channel interpolated", ((midColor shr 16) and 0xFF) in 120..135)
        assertEquals(0x9E1B1C1E.toInt(), sdrHintColorArgb(0f))
        assertEquals(0xA6FFFFFF.toInt(), sdrHintColorArgb(1f))
        assertEquals(0xFF000000.toInt(), blendArgbInt(0xFF000000.toInt(), 0xFFFFFFFF.toInt(), 0f))
        assertEquals(0xFFFFFFFF.toInt(), blendArgbInt(0xFF000000.toInt(), 0xFFFFFFFF.toInt(), 1f))
    }

    @Test
    fun couiTouchMotionPhysicsIs2DAreaConservingAndAsymptoticallyBounded() {
        val maxStretch = 70f
        // Zero drag stays exact identity
        assertEquals(0f, com.imaging.capability.ui.material.ColorOSMaterial.CouiTouchMotionPhysics.rubberBand(0f, 0.18f, maxStretch), 1e-6f)
        val out = FloatArray(2)
        com.imaging.capability.ui.material.ColorOSMaterial.CouiTouchMotionPhysics.deformScale(0f, 0f, 525f, 1.18f, out)
        assertEquals(1f, out[0], 1e-6f)
        assertEquals(1f, out[1], 1e-6f)

        // Pure horizontal drag stretches X and squeezes Y with exact area conservation (sx * sy == 1)
        com.imaging.capability.ui.material.ColorOSMaterial.CouiTouchMotionPhysics.deformScale(220f, 0f, 525f, 1.18f, out)
        assertTrue("horizontal drag stretches X (${out[0]})", out[0] > 1.02f)
        assertTrue("horizontal drag squeezes Y (${out[1]})", out[1] < 0.98f)
        assertEquals("area conserved on X drag", 1f, out[0] * out[1], 1e-4f)

        // Pure vertical drag stretches Y and squeezes X with exact area conservation
        com.imaging.capability.ui.material.ColorOSMaterial.CouiTouchMotionPhysics.deformScale(0f, -220f, 525f, 1.18f, out)
        assertTrue("vertical drag stretches Y (${out[1]})", out[1] > 1.02f)
        assertTrue("vertical drag squeezes X (${out[0]})", out[0] < 0.98f)
        assertEquals("area conserved on Y drag", 1f, out[0] * out[1], 1e-4f)

        // Diagonal 45-degree drag preserves symmetry and area conservation
        com.imaging.capability.ui.material.ColorOSMaterial.CouiTouchMotionPhysics.deformScale(180f, 180f, 525f, 1.18f, out)
        assertEquals("45-degree drag symmetric", out[0], out[1], 1e-4f)
        assertEquals("area conserved on diagonal drag", 1f, out[0] * out[1], 1e-4f)

        // Rubber band is strictly bounded below maxStretch and monotone
        val r1 = com.imaging.capability.ui.material.ColorOSMaterial.CouiTouchMotionPhysics.rubberBand(50f, 0.18f, maxStretch)
        val r2 = com.imaging.capability.ui.material.ColorOSMaterial.CouiTouchMotionPhysics.rubberBand(500f, 0.18f, maxStretch)
        val rNeg = com.imaging.capability.ui.material.ColorOSMaterial.CouiTouchMotionPhysics.rubberBand(-50f, 0.18f, maxStretch)
        assertTrue("rubber band monotone: $r1 < $r2 < $maxStretch", r1 > 0f && r2 > r1 && r2 < maxStretch)
        assertEquals("rubber band odd symmetry", -r1, rNeg, 1e-5f)
    }
}
