package com.imaging.capability.ui.theme

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class SystemFontWeightTest {

    @Test
    fun decodesColorOsFontVariationSettingsAcrossStatuses() {
        assertEquals(550, SystemFontWeight.decodeColorOsBaseWght(0x1226, isNightMode = false))
        assertEquals(800, SystemFontWeight.decodeColorOsBaseWght(0x1320, isNightMode = false))
        assertEquals(420, SystemFontWeight.decodeColorOsBaseWght(0x31A4, isNightMode = false))
        assertEquals(550, SystemFontWeight.decodeColorOsBaseWght(0x2000, isNightMode = false))
        assertEquals(500, SystemFontWeight.decodeColorOsBaseWght(0x2380, isNightMode = true))
        assertEquals(550, SystemFontWeight.decodeColorOsBaseWght(0x2380, isNightMode = false))

        assertNull(SystemFontWeight.decodeColorOsBaseWght(0x0000, isNightMode = false))
        assertNull(SystemFontWeight.decodeColorOsBaseWght(0x0320, isNightMode = false))
        assertNull(SystemFontWeight.decodeColorOsBaseWght(0x5320, isNightMode = false))
        assertNull(SystemFontWeight.decodeColorOsBaseWght(-1, isNightMode = false))
        assertNull(SystemFontWeight.decodeColorOsBaseWght(-4, isNightMode = false))

        assertEquals(640, SystemFontWeight.decodeColorOsBaseWght(0x1A001280, isNightMode = false))
        assertEquals(100, SystemFontWeight.decodeColorOsBaseWght(0x1005, isNightMode = false))
        assertEquals(1000, SystemFontWeight.decodeColorOsBaseWght(0x1FFE, isNightMode = false))

        assertEquals(550, SystemFontWeight.quantizeBase(559))
        assertEquals(550, SystemFontWeight.quantizeBase(550))
        assertEquals(540, SystemFontWeight.quantizeBase(549))
        assertEquals(3, SystemFontWeight.decodeColorOsStatus(0x31A4))
        assertEquals(1, SystemFontWeight.decodeColorOsStatus(0x1320))
    }

    @Test
    fun replicatesExactColorOsFormulaAtNeutralAndPMA110Slider() {
        // Exact ColorOS getVariationFontFromCache for non-OplusStyle app (base 550 = default):
        // iMax(300)=0, iMax(400)=0, iMax(500)=30, iMax(550)=60, iMax(600)=90, iMax(700)=150
        val spec550 = SystemFontWeightSpec(enabled = true, baseWght = 550, axisMin = 100f, axisMax = 700f)
        assertEquals(300f, spec550.mapWeight(300))
        assertEquals(400f, spec550.mapWeight(400))
        assertEquals(470f, spec550.mapWeight(500)) // (550-30) + (500-550) = 470
        assertEquals(490f, spec550.mapWeight(550)) // (550-60) + (550-550) = 490
        assertEquals(510f, spec550.mapWeight(600)) // (550-90) + (600-550) = 510
        assertEquals(550f, spec550.mapWeight(700)) // (550-150) + (700-550) = 550

        // At PMA110 current slider base 800 on OPPO Sans VF axis [100, 700]:
        val spec800 = SystemFontWeightSpec(enabled = true, baseWght = 800, axisMin = 100f, axisMax = 700f)
        assertEquals(550f, spec800.mapWeight(300))  // 800 - 250 = 550
        assertEquals(650f, spec800.mapWeight(400))  // 800 - 150 = 650
        assertEquals(700f, spec800.mapWeight(500))  // 770 - 50 = 720 -> axis max 700
        assertEquals(700f, spec800.mapWeight(550))  // 740 -> axis max 700
        assertEquals(700f, spec800.mapWeight(600))  // 760 -> axis max 700

        // OnePlus Sans (status 3) minimum 178 floor
        val op1 = SystemFontWeightSpec(enabled = true, baseWght = 200, isOnePlusFont = true)
        assertTrue(op1.mapWeight(300) >= 178f)

        // Disabled / non-ColorOS -> exact nominal passthrough, unclamped
        val disabled = SystemFontWeightSpec.Disabled
        assertFalse(disabled.enabled)
        for (w in listOf(300, 400, 500, 550, 600, 700, 800)) {
            assertEquals(w.toFloat(), disabled.mapWeight(w))
        }
    }

    @Test
    fun mappingMatchesColorOsHierarchyGapsAndNeverInvertsForAllBases() {
        val weights = intArrayOf(300, 400, 500, 550, 600, 700)
        var prevBody = -1f
        for (base in 100..1000) {
            val spec = SystemFontWeightSpec(enabled = true, baseWght = base, axisMin = 100f, axisMax = 700f)
            var prev = -1f
            for (w in weights) {
                val mapped = spec.mapWeight(w)
                assertTrue("base=$base nominal=$w mapped=$mapped out of [100,700]", mapped in 100f..700f)
                assertTrue("base=$base nominal=$w non-monotonic ($prev -> $mapped)", mapped >= prev)
                // In the unsaturated interior (above axisMin, below axisMax), ColorOS's iMax offsets
                // guarantee at least 20 wght units between adjacent levels.
                if (prev > 100f && mapped < 700f) {
                    assertTrue("base=$base interior gap too small: $prev -> $mapped", mapped - prev >= 20f - 1e-4f)
                }
                prev = mapped
            }
            val body = spec.mapWeight(400)
            assertTrue("body response inverted at base=$base: $body < $prevBody", body >= prevBody)
            prevBody = body
        }
    }

    @Test
    fun generalAxisRangesAreSupportedAndSafe() {
        val spec = SystemFontWeightSpec(enabled = true, baseWght = 800, axisMin = 200f, axisMax = 900f)
        assertEquals(650f, spec.mapWeight(400)) // 650 inside [200, 900]
        assertTrue(spec.mapWeight(700) > spec.mapWeight(400))

        assertEquals(450f, SystemFontWeight.mapWeight(450, 800, 100f, 100f))
        assertEquals(450f, SystemFontWeight.mapWeight(450, 800, Float.NaN, 700f))
    }

    @Test
    fun sfntFvarParserReadsWghtAxisFromTtfTtcAndRejectsStaticFonts() {
        val ttf = buildSyntheticFont(
            axes = listOf("wght" to floatArrayOf(100f, 400f, 700f), "opsz" to floatArrayOf(10f, 14f, 18f)),
        )
        val dir = System.getProperty("java.io.tmpdir") ?: "/tmp"
        val f1 = File.createTempFile("fvar_test_", ".ttf", File(dir))
        try {
            f1.writeBytes(ttf)
            val r = SfntFvar.readWghtAxis(f1)
            assertNotNull(r)
            assertEquals(100f, r!!.min, 0.001f)
            assertEquals(400f, r.default, 0.001f)
            assertEquals(700f, r.max, 0.001f)
        } finally {
            f1.delete()
        }

        val sfntOffset = 28
        val patchedTtf = ttf.copyOf()
        val patchBb = ByteBuffer.wrap(patchedTtf).order(ByteOrder.BIG_ENDIAN)
        patchBb.putInt(12 + 8, patchBb.getInt(12 + 8) + sfntOffset)
        patchBb.putInt(12 + 16 + 8, patchBb.getInt(12 + 16 + 8) + sfntOffset)
        val ttcBytes = ByteBuffer.allocate(sfntOffset + patchedTtf.size).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(0x74746366) // 'ttcf'
            putShort(1).putShort(0)
            putInt(1) // numFonts
            putInt(sfntOffset)
            position(sfntOffset)
            put(patchedTtf)
        }.array()
        val f2 = File.createTempFile("fvar_ttc_", ".ttc", File(dir))
        try {
            f2.writeBytes(ttcBytes)
            assertEquals(700f, SfntFvar.readWghtAxis(f2)?.max ?: 0f, 0.001f)
        } finally {
            f2.delete()
        }

        val staticBytes = buildStaticFont()
        val f3 = File.createTempFile("static_test_", ".ttf", File(dir))
        try {
            f3.writeBytes(staticBytes)
            assertNull(SfntFvar.readWghtAxis(f3))
        } finally {
            f3.delete()
        }

        assertNull(SfntFvar.readWghtAxis(File(dir, "definitely_missing_fvar_file_12345.ttf")))
    }

    private fun buildSyntheticFont(axes: List<Pair<String, FloatArray>>): ByteArray {
        val fvarOffset = 128
        val axesStart = fvarOffset + 16
        val total = axesStart + axes.size * 20
        val bb = ByteBuffer.allocate(total).order(ByteOrder.BIG_ENDIAN)
        bb.putInt(0x00010000)
        bb.putShort(2)
        bb.putShort(0).putShort(0).putShort(0)
        bb.putInt(0x68656164).putInt(0).putInt(64).putInt(16)
        bb.putInt(0x66766172).putInt(0).putInt(fvarOffset).putInt(16 + axes.size * 20)
        bb.position(64)
        bb.putInt(0x00010000)
        bb.position(fvarOffset)
        bb.putShort(1).putShort(0)
        bb.putShort(16)
        bb.putShort(2)
        bb.putShort(axes.size.toShort())
        bb.putShort(20)
        bb.putShort(0)
        bb.putShort(4)
        bb.position(axesStart)
        for ((tag, vals) in axes) {
            bb.putInt(
                (tag[0].code shl 24) or (tag[1].code shl 16) or (tag[2].code shl 8) or tag[3].code,
            )
            bb.putInt((vals[0] * 65536f).toInt())
            bb.putInt((vals[1] * 65536f).toInt())
            bb.putInt((vals[2] * 65536f).toInt())
            bb.putShort(0)
            bb.putShort(256)
        }
        return bb.array()
    }

    private fun buildStaticFont(): ByteArray {
        val bb = ByteBuffer.allocate(80).order(ByteOrder.BIG_ENDIAN)
        bb.putInt(0x00010000)
        bb.putShort(1)
        bb.putShort(0).putShort(0).putShort(0)
        bb.putInt(0x68656164).putInt(0).putInt(28).putInt(12)
        return bb.array()
    }
}
