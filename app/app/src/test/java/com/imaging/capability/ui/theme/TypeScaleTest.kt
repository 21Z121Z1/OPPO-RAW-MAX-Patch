package com.imaging.capability.ui.theme

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class TypeScaleTest {
    @Test
    fun `official COUI 17 type scale matches exact size weight and multiplier`() {
        val expected = listOf(
            Quad(TypeScale.displayL, 72f, 500, 1.1384f),
            Quad(TypeScale.display, 48f, 500, 1f),
            Quad(TypeScale.displayM, 36f, 600, 1.191f),
            Quad(TypeScale.displayS, 32f, 600, 1.2322f),
            Quad(TypeScale.displayXS, 24f, 600, 1.2f),
            Quad(TypeScale.headlineL, 28f, 500, 1.2245f),
            Quad(TypeScale.headlineM, 20f, 500, 1.1831f),
            Quad(TypeScale.headlineS, 18f, 550, 1.1429f),
            Quad(TypeScale.headlineXS, 16f, 500, 1.158f),
            Quad(TypeScale.bodyXL, 16f, 400, 1.158f),
            Quad(TypeScale.bodyL, 15f, 400, 1.1321f),
            Quad(TypeScale.bodyM, 14f, 400, 1.2245f),
            Quad(TypeScale.bodyS, 13f, 400, 1.1739f),
            Quad(TypeScale.bodyXS, 12f, 400, 1.143f),
            Quad(TypeScale.buttonL, 16f, 500, 1.1579f),
            Quad(TypeScale.buttonM, 14f, 500, 1.2245f),
            Quad(TypeScale.buttonS, 12f, 500, 1.143f),
            Quad(TypeScale.description, 12f, 500, 1.143f),
            Quad(TypeScale.caption, 10f, 400, 1.2f),
            Quad(TypeScale.tag, 10f, 500, 1.2f),
        )
        assertEquals(20, expected.size)
        assertEquals(20, TypeScale.officialTokens.size)
        assertEquals(expected.map { it.token.name }.toSet(), TypeScale.officialTokens.map { it.name }.toSet())
        expected.forEach { q ->
            assertEquals(q.token.name, q.s, q.token.sizeSp)
            assertEquals(q.token.name, q.w, q.token.weight)
            val rawLh = q.s * q.m * COUI_FONT_METRICS_HEIGHT
            assertTrue("${q.token.name} lineHeight mismatch: ${q.token.lineHeightSp} vs $rawLh",
                abs(q.token.lineHeightSp - rawLh) < 0.01f)
        }
    }

    @Test
    fun `headlineS uses COUI 550 weight rather than collapsing to Medium or SemiBold`() {
        assertEquals(18f, TypeScale.headlineS.sizeSp, 0f)
        assertEquals(550, TypeScale.headlineS.weight)
        val rawLh = 18f * 1.1429f * COUI_FONT_METRICS_HEIGHT
        assertTrue(abs(TypeScale.headlineS.lineHeightSp - rawLh) < 0.01f)
    }

    @Test
    fun `every token has positive line box and exact variable weight coverage`() {
        TypeScale.allTokens.forEach { t ->
            assertTrue("${t.name} lineHeight >= fontSize", t.lineHeightSp >= t.sizeSp)
            assertTrue("${t.name} lineHeight reasonable", t.lineHeightSp <= t.sizeSp * 1.65f)
            if (!t.monospace) {
                assertTrue(
                    "${t.name} weight ${t.weight} must be pre-instantiated in variableWeights",
                    t.weight in TypeScale.variableWeights,
                )
            }
        }
        assertEquals(20.09f, TypeScale.monoValue.lineHeightSp, 0.001f)
        assertEquals(TypeScale.bodyM.lineHeightSp, TypeScale.monoValue.lineHeightSp, 0.01f)
    }

    @Test
    fun `prose uses comfortable reading leading and paragraph line breaks`() {
        assertTrue(TypeScale.prose.lineHeightSp / TypeScale.prose.sizeSp > 1.45f)
        assertTrue(TypeScale.prose.paragraphBreak)
        assertTrue(TypeScale.proseBalanced.balancedBreak)
        assertFalse(TypeScale.proseBalanced.paragraphBreak)
        assertTrue(TypeScale.dialogBody.paragraphBreak)
        assertTrue(TypeScale.dialogBody.lineHeightSp / TypeScale.dialogBody.sizeSp >= 1.49f)
        assertTrue(TypeScale.noteError.paragraphBreak)
        assertTrue(TypeScale.monoValue.monospace)
        assertTrue(TypeScale.codeBody.monospace)
        assertFalse(TypeScale.prose.monospace)
        assertFalse(TypeScale.prose.tabular)
        assertTrue(TypeScale.tabularDisplay.tabular)
        assertTrue(TypeScale.progressPercent.tabular)
    }

    @Test
    fun `fontScale rules respect reduced fonts snap mid-range and cap per COUI`() {
        assertEquals(0.85f, resolveFontScale(0.85f, FontScaleRule.Button), 0f)
        assertEquals(1.0f, resolveFontScale(1.08f, FontScaleRule.Button), 0f)
        assertEquals(1.15f, resolveFontScale(1.15f, FontScaleRule.Button), 0f)
        assertEquals(1.15f, resolveFontScale(1.5f, FontScaleRule.Button), 0f)

        assertEquals(0.85f, resolveFontScale(0.85f, FontScaleRule.CompactHeader), 0f)
        assertEquals(1.3f, resolveFontScale(1.3f, FontScaleRule.CompactHeader), 0f)
        assertEquals(1.35f, resolveFontScale(2.0f, FontScaleRule.CompactHeader), 0f)

        assertEquals(2.0f, resolveFontScale(2.0f, FontScaleRule.Natural), 0f)

        assertEquals(1f, resolveFontScale(0f, FontScaleRule.Button), 0f)
        assertEquals(1f, resolveFontScale(-2f, FontScaleRule.Button), 0f)
        assertEquals(1f, resolveFontScale(Float.NaN, FontScaleRule.Button), 0f)
        assertEquals(1f, fontScaleRatio(0f, FontScaleRule.Button), 0f)
    }

    @Test
    fun `keepUnitNonBreaking glues numbers to Latin units without touching CJK labels`() {
        val nbsp = " "
        assertEquals("26.04${nbsp}MB", TypeScale.keepUnitNonBreaking("26.04 MB"))
        assertEquals("12.3${nbsp}MB/s", TypeScale.keepUnitNonBreaking("12.3 MB/s"))
        assertEquals(
            "25.4${nbsp}GB → 12.1${nbsp}GB",
            TypeScale.keepUnitNonBreaking("25.4 GB → 12.1 GB"),
        )
        assertEquals("原始 10${nbsp}MB · 512${nbsp}KB/s", TypeScale.keepUnitNonBreaking("原始 10 MB · 512 KB/s"))
        assertEquals("已选 3 项", TypeScale.keepUnitNonBreaking("已选 3 项"))
        assertEquals("共 12 项", TypeScale.keepUnitNonBreaking("共 12 项"))
        assertEquals("1.1.0", TypeScale.keepUnitNonBreaking("1.1.0"))
        assertEquals("1.7.1", TypeScale.keepUnitNonBreaking("1.7.1"))
        assertEquals("100 Bits", TypeScale.keepUnitNonBreaking("100 Bits"))
        assertEquals("100${nbsp}B", TypeScale.keepUnitNonBreaking("100 B"))
        assertEquals("100 Bytes", TypeScale.keepUnitNonBreaking("100 Bytes"))
        assertEquals(21.71f, TypeScale.headlineXS.lineHeightSp, 0f)
        assertEquals(24.11f, TypeScale.headlineS.lineHeightSp, 0f)
        // Idempotent: non-breaking spaces are not plain spaces and stay untouched
        val once = TypeScale.keepUnitNonBreaking("25.4 GB")
        assertEquals(once, TypeScale.keepUnitNonBreaking(once))
    }

    @Test
    fun `display and headline tokens balance wrapped lines while body tokens stay unbalanced`() {
        listOf(
            TypeScale.displayL, TypeScale.display, TypeScale.displayM, TypeScale.displayS, TypeScale.displayXS,
            TypeScale.headlineL, TypeScale.headlineM, TypeScale.headlineS,
        ).forEach { t ->
            assertTrue("${t.name} should balance", t.balancedBreak)
            assertFalse("${t.name} should not be paragraphBreak", t.paragraphBreak)
        }
        listOf(TypeScale.bodyXL, TypeScale.bodyL, TypeScale.bodyM, TypeScale.bodyS, TypeScale.bodyXS).forEach { t ->
            assertFalse("${t.name} body must not force balanced lines", t.balancedBreak)
            assertFalse("${t.name} body keeps standard body wrapping", t.paragraphBreak)
        }
    }

    @Test
    fun `formatMixedText spaces Han-Latin boundaries, protects brackets, glues units and is idempotent`() {
        val nbsp = " "
        assertEquals("已导出 3 个 PNG 文件", TypeScale.formatMixedText("已导出3个PNG文件"))
        assertEquals("共 3 项", TypeScale.formatMixedText("共3项"))
        assertEquals("导出 PNG", TypeScale.formatMixedText("导出PNG"))
        assertEquals("导出 12.3${nbsp}MB 文件", TypeScale.formatMixedText("导出12.3 MB文件"))
        assertEquals("尺寸 25.4${nbsp}GB → 12.1${nbsp}GB", TypeScale.formatMixedText("尺寸25.4 GB → 12.1 GB"))

        // Existing spaces / NBSP must never double-space
        assertEquals("已导出 3 个 PNG 文件", TypeScale.formatMixedText("已导出 3 个 PNG 文件"))
        assertEquals("尺寸 25.4${nbsp}GB", TypeScale.formatMixedText("尺寸 25.4${nbsp}GB"))

        // CJK punctuation and brackets must never receive outer spaces
        assertEquals("「JPEG XL」预览", TypeScale.formatMixedText("「JPEG XL」预览"))
        assertEquals("请改用「保留原始 JPEG」", TypeScale.formatMixedText("请改用「保留原始JPEG」"))
        assertEquals("（RAW）格式：JPEG XL", TypeScale.formatMixedText("（RAW）格式：JPEG XL"))

        // Pure Latin / version strings are untouched
        assertEquals("1.7.1", TypeScale.formatMixedText("1.7.1"))
        assertEquals("JPEG XL Lossless", TypeScale.formatMixedText("JPEG XL Lossless"))

        // Idempotency across all samples
        listOf(
            "已导出3个PNG文件", "导出12.3 MB文件", "「保留原始JPEG」", "（RAW）格式：JPEG XL",
            "OPPO RAW Max", "用JPEG XL压缩HDR增益图",
        ).forEach { sample ->
            val once = TypeScale.formatMixedText(sample)
            assertEquals(once, TypeScale.formatMixedText(once))
        }
        assertEquals("用 JPEG XL 压缩 HDR 增益图", TypeScale.formatMixedText("用JPEG XL压缩HDR增益图"))
    }

    @Test
    fun `metric tokens use proportional figures and compact tracking while live counters keep tnum`() {
        val pairs = listOf(
            Triple(TypeScale.metricBodyXs, TypeScale.bodyXS, -0.011f),
            Triple(TypeScale.metricBodyS, TypeScale.bodyS, -0.011f),
            Triple(TypeScale.metricBodyM, TypeScale.bodyM, -0.011f),
            Triple(TypeScale.metricDisplay, TypeScale.tabularDisplay, -0.016f),
        )
        pairs.forEach { (metric, base, expectedTrack) ->
            assertFalse("${metric.name} must not stretch decimals via tnum", metric.tabular)
            assertEquals("${metric.name} tracking", expectedTrack, metric.trackingEm, 1e-6f)
            assertEquals("${metric.name} size unchanged", base.sizeSp, metric.sizeSp)
            assertEquals("${metric.name} weight unchanged", base.weight, metric.weight)
            assertEquals("${metric.name} line box unchanged", base.lineHeightSp, metric.lineHeightSp)
            assertFalse(metric.paragraphBreak)
            assertFalse(metric.balancedBreak)
        }
        // Column-aligned / live ticking digits keep tabular-nums to prevent column misalignment or jitter
        assertTrue(TypeScale.progressPercent.tabular)
        assertTrue(TypeScale.ringPercent.tabular)
        assertTrue(TypeScale.summaryTabular.tabular)
    }

    private data class Quad(val token: TypeToken, val s: Float, val w: Int, val m: Float)
}
