package com.imaging.capability.ui

import com.imaging.capability.ui.material.COUI_17_MATERIAL_AGSL
import com.imaging.capability.ui.material.COUI_BEVEL_RIM_AGSL
import com.imaging.capability.ui.material.COUI_DUAL_EDGE_PROGRESSIVE_BLUR_AGSL
import com.imaging.capability.ui.material.COUI_METABALL_BRIDGE_AGSL
import com.imaging.capability.ui.material.COUI_PROGRESSIVE_CONTENT_BLUR_AGSL
import com.imaging.capability.ui.material.COUI_SDF_SHADOW_AGSL
import com.imaging.capability.ui.material.CouiGlassPreset
import com.imaging.capability.ui.material.CouiGlassSpecs
import com.imaging.capability.ui.material.MaterialRecipes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CouiMaterialBackdropTest {

    @Test
    fun dialogSpecsMatchOfficialCoui17BlendModesAndDim() {
        val light = CouiGlassSpecs.forPreset(CouiGlassPreset.DIALOG, dark = false)
        val dark = CouiGlassSpecs.forPreset(CouiGlassPreset.DIALOG, dark = true)

        assertTrue("Light dialog must use ColorDodge per COUI 17", light.useColorDodge)
        assertFalse("Dark dialog must use Overlay per COUI 17", dark.useColorDodge)
        assertEquals(0xDC909090.toInt(), light.mixArgb)
        assertEquals(0x509F9F9F, light.blendArgb)
        assertEquals(0x8C777777.toInt(), dark.mixArgb)
        assertEquals(0xB2292929.toInt(), dark.blendArgb)
        // Official COUI 17 couiColorMask / CouiDialogDefaults dimAmount: 20% light / 60% dark.
        assertEquals(0x33000000, light.dimArgb)
        assertEquals(0x99000000.toInt(), dark.dimArgb)
    }

    @Test
    fun floatingPanelSpecsMatchCoui17BottomSheetGlass() {
        val light = CouiGlassSpecs.forPreset(CouiGlassPreset.FLOATING_PANEL, dark = false)
        val dark = CouiGlassSpecs.forPreset(CouiGlassPreset.FLOATING_PANEL, dark = true)

        // Calibrated directly to ColorOS 17 TYPE_FRAMEWORK_BOTTOM_BAR so the Settings morph shell
        // and settled floating card match the resting Settings accessory button (27 dark / 247 light).
        assertTrue("Light floating panel must use ColorDodge", light.useColorDodge)
        assertFalse("Dark floating panel must use Overlay", dark.useColorDodge)
        assertTrue("Floating panel must use Luminosity second layer", light.useLuminosity && dark.useLuminosity)
        assertTrue("Floating panel must use native bottom-bar layer order", light.nativeBottomBarOrder && dark.nativeBottomBarOrder)
        assertEquals(0x8CECEDF0.toInt(), light.mixArgb)
        assertEquals(0x7A5E6066, light.blendArgb)
        assertEquals(0xB3262626.toInt(), dark.mixArgb)
        assertEquals(0x80666666.toInt(), dark.blendArgb)
        assertEquals(0, light.preDimArgb)
        assertEquals(0, dark.preDimArgb)
        assertEquals(0, light.innerGlowTopArgb)
        assertEquals(0, dark.innerGlowTopArgb)

        for (density in floatArrayOf(1f, 2f, 3f, 3.5f, 4f)) {
            val r = CouiGlassSpecs.calibratedBlurRadiusPx(dark, density)
            assertTrue("Calibrated blur radius $r must stay in [36, 64] px for lush glass contrast", r in 36f..64f)
        }
    }

    @Test
    fun floatingControlRecipeAvoidsDoubleOverlayAndDoubleStrokeOnNativeColorOs() {
        val nativeLight = MaterialRecipes.floatingControl(darkBg = false, nativeBackdrop = true)
        val nativeDark = MaterialRecipes.floatingControl(darkBg = true, nativeBackdrop = true)
        val fallbackLight = MaterialRecipes.floatingControl(darkBg = false, nativeBackdrop = false)
        val fallbackDark = MaterialRecipes.floatingControl(darkBg = true, nativeBackdrop = false)

        // Native ColorOS path keeps overlay ultra-light (<= 20% alpha) and disables duplicate app stroke.
        assertTrue((nativeLight.overlayColor ushr 24) <= 0x35)
        assertTrue((nativeDark.overlayColor ushr 24) <= 0x35)
        assertEquals(0, nativeLight.strokeColor)
        assertEquals(0, nativeDark.strokeColor)

        // Fallback AOSP path keeps high-contrast fill and visible rim stroke.
        assertTrue((fallbackLight.overlayColor ushr 24) >= 0xB0)
        assertTrue((fallbackDark.overlayColor ushr 24) >= 0xB0)
        assertTrue((fallbackLight.strokeColor ushr 24) > 0)
        assertTrue((fallbackDark.strokeColor ushr 24) > 0)

        // Official COUI 17 edge glow calibration: lighter in light mode (~0.24), stronger in dark (~0.72).
        assertTrue(nativeLight.edgeAlpha < nativeDark.edgeAlpha)
        assertEquals(0.24f, nativeLight.edgeAlpha, 0.02f)
        assertEquals(0.72f, nativeDark.edgeAlpha, 0.05f)
    }

    @Test
    fun agslShaderContainsExpectedUniformsAndDither() {
        assertTrue(COUI_17_MATERIAL_AGSL.contains("uniform float4 uMixColor"))
        assertTrue(COUI_17_MATERIAL_AGSL.contains("uniform float4 uBlendColor"))
        assertTrue(COUI_17_MATERIAL_AGSL.contains("uniform float uColorDodge"))
        assertTrue(COUI_17_MATERIAL_AGSL.contains("slightDither"))
        assertTrue(COUI_SDF_SHADOW_AGSL.contains("uniform float uSigma"))
        assertTrue(COUI_SDF_SHADOW_AGSL.contains("uniform float uCutout"))
        assertTrue(COUI_SDF_SHADOW_AGSL.contains("uniform float3 uShadowColor"))
        assertTrue(COUI_SDF_SHADOW_AGSL.contains("smin"))
        assertTrue(COUI_SDF_SHADOW_AGSL.contains("topLitMask"))
        assertTrue(COUI_SDF_SHADOW_AGSL.contains("dither"))
        assertTrue(COUI_METABALL_BRIDGE_AGSL.contains("uniform float uSmoothK"))
        assertTrue(COUI_METABALL_BRIDGE_AGSL.contains("smin"))
        assertTrue(COUI_METABALL_BRIDGE_AGSL.contains("dither"))
        assertTrue(COUI_PROGRESSIVE_CONTENT_BLUR_AGSL.contains("uniform shader uContent"))
        assertTrue(COUI_PROGRESSIVE_CONTENT_BLUR_AGSL.contains("uniform float uBandH"))
        assertTrue(COUI_DUAL_EDGE_PROGRESSIVE_BLUR_AGSL.contains("uniform shader uContent"))
        assertTrue(COUI_DUAL_EDGE_PROGRESSIVE_BLUR_AGSL.contains("uniform float uTopBandH"))
        assertTrue(COUI_DUAL_EDGE_PROGRESSIVE_BLUR_AGSL.contains("uniform float uBotBandH"))
        assertTrue(COUI_METABALL_BRIDGE_AGSL.contains("uniform float2 uGyroTilt"))
        assertTrue(COUI_METABALL_BRIDGE_AGSL.contains("uniform float uGyroEnergy"))
        assertTrue(COUI_BEVEL_RIM_AGSL.contains("uniform float uWidthPx"))
        assertTrue(COUI_BEVEL_RIM_AGSL.contains("uniform float2 uGyroTilt"))
        assertTrue(COUI_BEVEL_RIM_AGSL.contains("uniform float uGyroEnergy"))
        assertTrue(COUI_BEVEL_RIM_AGSL.contains("dither"))
    }

    @Test
    fun gyroPhysicsSuppressesDeadzoneSweepsOnTiltAndSettlesToZeroIdle() {
        val physics = com.imaging.capability.ui.material.LiquidGlassGyroPhysics()
        assertTrue("Fresh physics must start settled", physics.isSettled)

        // 1. Initial upright portrait pose locks 1:1 to straight overhead light (0, -0.707).
        assertTrue(physics.onWorldUpSample(0f, 0.707f, 0.707f))
        for (i in 0 until 60) {
            physics.stepFrame(0.016f)
        }
        assertTrue("Physics must settle quickly once hand is still (0 FPS idle)", physics.isSettled)
        assertEquals(0f, physics.tiltX, 1e-3f)
        assertEquals(-0.707f, physics.tiltY, 1e-2f)
        assertEquals(1f, physics.energy, 1e-3f)

        // 2. Sub-deadzone micro-jitter (< 0.45 deg) is ignored without waking redraws.
        assertFalse(physics.onWorldUpSample(0.002f, 0.707f, 0.707f))
        assertTrue("Sub-deadzone jitter must remain settled", physics.isSettled)

        // 3. Tilting 30 deg right locks 1:1 to (-sin30, -cos30) and STAYS locked without drifting back!
        val ux = -0.5f * 0.866f
        val uy = 0.866f * 0.866f
        val uz = 0.5f
        assertTrue(physics.onWorldUpSample(ux, uy, uz))
        for (i in 0 until 60) {
            physics.stepFrame(0.016f)
        }
        assertTrue("Must settle at tilted angle (0 FPS idle while held still)", physics.isSettled)
        assertEquals(ux, physics.tiltX, 1e-2f)
        assertEquals(-uy, physics.tiltY, 1e-2f)
        // Hold still for 5+ seconds: world-locked light must NEVER drift back to center.
        for (i in 0 until 320) {
            assertFalse("No wasted GPU frames while held still", physics.stepFrame(0.016f))
        }
        assertEquals(ux, physics.tiltX, 1e-2f)
        assertEquals(-uy, physics.tiltY, 1e-2f)
    }

    @Test
    fun gyroExtremeDiagonalAxisTiltStaysIsotropicAndGrazingBounded() {
        val physics = com.imaging.capability.ui.material.LiquidGlassGyroPhysics()
        // 45-degree diagonal tilt: top-left corner lifted straight toward ceiling -> (-0.707, -0.707).
        assertTrue(physics.onWorldUpSample(0f, 0.707f, 0.707f))
        var maxStepJump = 0f
        var prevX = physics.tiltX
        var prevY = physics.tiltY
        for (i in 1..40) {
            val t = i / 40f
            val ux = -0.7071f * t
            val uy = 0.7071f
            val uz = 0.7071f * (1f - t)
            physics.onWorldUpSample(ux, uy, uz)
            physics.stepFrame(0.016f)
            val jump = kotlin.math.hypot((physics.tiltX - prevX).toDouble(), (physics.tiltY - prevY).toDouble()).toFloat()
            if (jump > maxStepJump) maxStepJump = jump
            prevX = physics.tiltX
            prevY = physics.tiltY
            val mag = kotlin.math.hypot(physics.tiltX.toDouble(), physics.tiltY.toDouble()).toFloat()
            assertTrue("Projected light must stay inside unit disk: $mag", mag <= 1.001f)
        }
        for (i in 0 until 40) physics.stepFrame(0.016f)
        assertTrue("No single-frame jump during diagonal sweep (maxJump=$maxStepJump)", maxStepJump < 0.15f)
        assertEquals(-0.7071f, physics.tiltX, 0.02f)
        assertEquals(-0.7071f, physics.tiltY, 0.02f)

        // Flat face-up on desk (world-up = +Z): in-plane projection smoothly collapses to (0, 0).
        assertTrue(physics.onRotationVector(0f, 0f, 0f, 1f, android.view.Surface.ROTATION_0))
        for (i in 0 until 60) physics.stepFrame(0.016f)
        assertTrue("Flat on desk must settle cleanly", physics.isSettled)
        assertEquals(0f, physics.tiltX, 0.01f)
        assertEquals(0f, physics.tiltY, 0.01f)
    }

    @Test
    fun gyroDisplayRotationRemappingPreservesNorm() {
        val out = FloatArray(2)
        val wx = 0.8f
        val wy = -0.35f
        val expectedNorm = kotlin.math.hypot(wx.toDouble(), wy.toDouble()).toFloat()
        for (rot in intArrayOf(
            android.view.Surface.ROTATION_0,
            android.view.Surface.ROTATION_90,
            android.view.Surface.ROTATION_180,
            android.view.Surface.ROTATION_270,
        )) {
            com.imaging.capability.ui.material.LiquidGlassGyroPhysics.remapGyroForDisplayRotation(wx, wy, rot, out)
            val norm = kotlin.math.hypot(out[0].toDouble(), out[1].toDouble()).toFloat()
            assertEquals(expectedNorm, norm, 1e-5f)
        }
        com.imaging.capability.ui.material.LiquidGlassGyroPhysics.remapGyroForDisplayRotation(
            wx, wy, android.view.Surface.ROTATION_90, out,
        )
        assertEquals(-wy, out[0], 1e-5f)
        assertEquals(wx, out[1], 1e-5f)
    }
}
