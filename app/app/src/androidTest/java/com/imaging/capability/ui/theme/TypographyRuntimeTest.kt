package com.imaging.capability.ui.theme

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.fonts.Font
import android.graphics.fonts.FontFamily
import android.util.Log
import androidx.compose.ui.text.font.FontFamily as ComposeFontFamily
import androidx.compose.ui.text.style.LineBreak
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
class TypographyRuntimeTest {
    private val tag = "TYPO_VERIFY"

    @Test
    fun couiTokensExposeExpectedWeightsFeaturesAndFamilies() {
        assertEquals(550, CouiType.headlineS.fontWeight!!.weight)
        assertEquals(18f, CouiType.headlineS.fontSize.value, 0f)
        assertNotNull(CouiType.headlineS.fontFamily)
        assertEquals("tnum", CouiType.tabularS.fontFeatureSettings)
        assertEquals("tnum", CouiType.progressPercent.fontFeatureSettings)
        assertEquals(ComposeFontFamily.Monospace, CouiType.monoValue.fontFamily)
        assertEquals(ComposeFontFamily.Monospace, CouiType.codeBody.fontFamily)
        assertEquals(LineBreak.Paragraph, CouiType.prose.lineBreak)
        assertEquals(LineBreak.Heading, CouiType.proseBalanced.lineBreak)
        assertEquals(LineBreak.Paragraph, CouiType.dialogBody.lineBreak)
        // Multi-line headings use Heading (balanced + phrase-aware), body uses Paragraph or Simple, never balance.
        assertEquals(LineBreak.Heading, CouiType.headlineS.lineBreak)
        assertEquals(LineBreak.Heading, CouiType.headlineM.lineBreak)
        assertEquals(LineBreak.Heading, CouiType.displayS.lineBreak)
        assertEquals(LineBreak.Simple, CouiType.bodyM.lineBreak)
        assertEquals(LineBreak.Simple, CouiType.bodyS.lineBreak)
        assertEquals(TypeScale.headlineXS.lineHeightSp, CouiType.headlineXs.lineHeight.value, 0.001f)
    }

    @Test
    fun nativeSansTypefaceProducesNonDecreasingAdvancesAcrossWeights() {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 100f }
        val weights = listOf(400, 500, 550, 600, 700)
        val advances = weights.map { w ->
            val tf = CouiFonts.nativeSansTypeface(w)
            paint.typeface = tf
            w to paint.measureText("Typography 1234")
        }
        Log.i(tag, "SYSTEM_SANS_ADVANCES=" + advances.joinToString(",") { "${it.first}:${"%.2f".format(it.second)}" } + " resolvedWeights=" + advances.map { CouiFonts.nativeSansTypeface(it.first).weight })
        for (i in 1 until advances.size) {
            assertTrue(
                "advance should be non-decreasing: ${advances[i - 1]} -> ${advances[i]}",
                advances[i].second >= advances[i - 1].second - 0.5f,
            )
        }
    }

    @Test
    fun oppoSansVfProbeMeasuresWghtAxisAndTabularDigitsAndRendersSpecimen() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val testContext = inst.context
        val assetNames = testContext.assets.list("")?.toList().orEmpty()
        Assume.assumeTrue("opposans_probe.ttf optional probe asset not present", "opposans_probe.ttf" in assetNames)

        val appContext = inst.targetContext
        val ttf = File(appContext.cacheDir, "opposans_probe.ttf")
        testContext.assets.open("opposans_probe.ttf").use { input -> ttf.outputStream().use { input.copyTo(it) } }

        val widths = linkedMapOf<Int, Float>()
        val typefaces = linkedMapOf<Int, Typeface>()
        for (w in listOf(400, 500, 550, 600, 700)) {
            val font = Font.Builder(ttf)
                .setWeight(w)
                .setFontVariationSettings("'wght' $w")
                .build()
            val family = FontFamily.Builder(font).build()
            val tf = Typeface.CustomFallbackBuilder(family)
                .setStyle(android.graphics.fonts.FontStyle(w, android.graphics.fonts.FontStyle.FONT_SLANT_UPRIGHT))
                .build()
            typefaces[w] = tf
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                typeface = tf
                textSize = 100f
            }
            widths[w] = p.measureText("Handgloves Typography 2026")
        }

        // Proportional vs tabular figures on default instance.
        val defaultFont = Font.Builder(ttf).build()
        val defaultTf = Typeface.CustomFallbackBuilder(FontFamily.Builder(defaultFont).build()).build()
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = defaultTf
            textSize = 100f
        }
        paint.fontFeatureSettings = "tnum"
        val tnum1111 = paint.measureText("1111")
        val tnum8888 = paint.measureText("8888")
        val tnum0000 = paint.measureText("0000")
        paint.fontFeatureSettings = "pnum"
        val pnum1111 = paint.measureText("1111")
        val pnum8888 = paint.measureText("8888")
        paint.fontFeatureSettings = null
        val def1111 = paint.measureText("1111")
        val def8888 = paint.measureText("8888")
        val tnumWorks = abs(tnum1111 - tnum8888) < 0.01f && abs(tnum1111 - tnum0000) < 0.01f

        Log.i(
            tag,
            "RESULT_JSON=" + buildString {
                append("{\"widths\":{")
                append(widths.entries.joinToString(",") { "\"${it.key}\":${"%.2f".format(it.value)}" })
                append("},\"tnum1111\":${"%.2f".format(tnum1111)}")
                append(",\"tnum8888\":${"%.2f".format(tnum8888)}")
                append(",\"tnum0000\":${"%.2f".format(tnum0000)}")
                append(",\"pnum1111\":${"%.2f".format(pnum1111)}")
                append(",\"pnum8888\":${"%.2f".format(pnum8888)}")
                append(",\"def1111\":${"%.2f".format(def1111)}")
                append(",\"def8888\":${"%.2f".format(def8888)}")
                append(",\"tnumWorks\":$tnumWorks}")
            },
        )

        // wght axis must respond monotonically from 400 to 700.
        assertTrue("wght 700 advance must exceed 400: $widths", widths[700]!! > widths[400]!! + 5f)
        assertTrue("wght 550 advance should not be smaller than 500: $widths", widths[550]!! >= widths[500]!! - 0.5f)

        // Render visual specimen using real OPPO Sans 4.0 EN FreeType shaping.
        val bmp = Bitmap.createBitmap(1820, 1400, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.WHITE)
        val labelP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#666666")
            textSize = 28f
            typeface = Typeface.DEFAULT
        }
        val txtP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#111111")
            textSize = 56f
        }
        canvas.drawText("OPPO Sans 4.0 EN variable axis specimen (from PMA110 read-only font)", 48f, 64f, labelP)
        var y = 165f
        for (w in listOf(400, 500, 550, 600, 700)) {
            canvas.drawText("wght $w", 48f, y, labelP)
            txtP.typeface = typefaces[w]
            canvas.drawText("集团影像能力 JPEG XL 0123456789", 230f, y, txtP)
            y += 122f
        }
        y += 10f
        canvas.drawText("Default numeric (proportional / default feature):", 48f, y, labelP)
        y += 78f
        paint.textSize = 64f
        paint.fontFeatureSettings = null
        canvas.drawText("1111 8888 0000   25.4 MB   25.4 GB", 48f, y, paint.apply { typeface = defaultTf })
        y += 115f
        canvas.drawText("tnum fontFeatureSettings = \"tnum\":", 48f, y, labelP)
        y += 78f
        paint.fontFeatureSettings = "tnum"
        canvas.drawText("1111 8888 0000   25.4 MB   25.4 GB", 48f, y, paint)

        val outFile = File(appContext.filesDir, "oppo_sans_specimen.png")
        outFile.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bmp.recycle()
        ttf.delete()
        Log.i(tag, "SPECIMEN_SAVED=" + outFile.absolutePath)
        assertTrue(outFile.exists() && outFile.length() > 0)
    }
}
