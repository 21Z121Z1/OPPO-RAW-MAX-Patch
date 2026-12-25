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
        assertTrue(COUI_BEVEL_RIM_AGSL.contains("uniform float uWidthPx"))
        assertTrue(COUI_BEVEL_RIM_AGSL.contains("dither"))
    }
}
