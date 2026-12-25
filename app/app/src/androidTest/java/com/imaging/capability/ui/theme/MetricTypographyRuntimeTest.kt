package com.imaging.capability.ui.theme

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.Log
import androidx.compose.ui.unit.TextUnitType
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Locale

@RunWith(AndroidJUnit4::class)
class MetricTypographyRuntimeTest {
    private val tag = "METRIC_TYPO"

    @Test
    fun tnumStretchesDecimalPointAndIncreasesInlineNumberWidth() {
        CouiFonts.refreshSystemFontWeight(appCtx)
        val tf = CouiFonts.nativeSansTypeface(400)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = tf
            textSize = 100f
        }
        val chars = charArrayOf('0', '1', '2', '5', '.', '%')
        val tnumAdv = linkedMapOf<Char, Float>()
        val pnumAdv = linkedMapOf<Char, Float>()
        for (c in chars) {
            p.fontFeatureSettings = "tnum"
            tnumAdv[c] = p.measureText(c.toString())
            p.fontFeatureSettings = null
            pnumAdv[c] = p.measureText(c.toString())
        }
        Log.i(tag, "ADVANCES at 100px: tnum=$tnumAdv proportional=$pnumAdv")
        // On OPPO Sans 4.0 tnum normalizes punctuation side bearings (decimal point widens).
        assertTrue(
            "tnum period advance (${tnumAdv['.']}) should be >= proportional period advance (${pnumAdv['.']})",
            tnumAdv['.']!! >= pnumAdv['.']!! - 0.01f,
        )
        assertEquals("tnum digits must share a uniform advance", tnumAdv['0']!!, tnumAdv['1']!!, 0.1f)
        assertTrue("tnum % must not be squeezed narrower than proportional %", tnumAdv['%']!! < pnumAdv['%']!! - 10f)
        assertTrue("tnum uniform advance wider than narrow '1'", tnumAdv['1']!! > pnumAdv['1']!! + 0.5f)

        // Full string advance at identical nominal weight: inline metric string is wider with tnum even before tracking.
        p.fontFeatureSettings = "tnum"
        p.letterSpacing = 0f
        val s1 = p.measureText("52.35 MB")
        p.fontFeatureSettings = null
        val s2 = p.measureText("52.35 MB")
        Log.i(tag, "52.35 MB advance tnum=$s1 proportional=$s2")
        assertTrue("tnum 52.35 MB width ($s1) should exceed proportional ($s2)", s1 > s2)
    }

    @Test
    fun couiMetricTokensExposeProportionalFiguresAndNegativeTracking() {
        assertNull(CouiType.metricBodyXs.fontFeatureSettings)
        assertNull(CouiType.metricBodyS.fontFeatureSettings)
        assertNull(CouiType.metricBodyM.fontFeatureSettings)
        assertNull(CouiType.metricDisplay.fontFeatureSettings)
        for (s in listOf(CouiType.metricBodyXs, CouiType.metricBodyS, CouiType.metricBodyM)) {
            assertEquals(TextUnitType.Em, s.letterSpacing.type)
            assertTrue(s.letterSpacing.value < 0f)
        }
        assertTrue(CouiType.metricDisplay.letterSpacing.value < CouiType.tabularDisplay.letterSpacing.value)
        // Live jitter-prone counters and column-aligned styles retain tnum
        assertEquals("tnum", CouiType.progressPercent.fontFeatureSettings)
        assertEquals("tnum", CouiType.ringPercent.fontFeatureSettings)
        assertEquals("tnum", CouiType.tabularS.fontFeatureSettings)
    }

    @Test
    fun inlineMetricReadoutsLayoutTighterThanOldTnumStylesAndRenderSpecimen() {
        CouiFonts.refreshSystemFontWeight(appCtx)
        val dm = appCtx.resources.displayMetrics
        val sd = dm.scaledDensity

        fun buildLayout(text: String, style: androidx.compose.ui.text.TextStyle, maxWidthPx: Int): StaticLayout {
            val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize = style.fontSize.value * sd
                typeface = CouiFonts.nativeSansTypeface(style.fontWeight?.weight ?: 400)
                fontFeatureSettings = style.fontFeatureSettings
                letterSpacing = if (style.letterSpacing.type == TextUnitType.Em) style.letterSpacing.value else 0f
                color = Color.WHITE
            }
            return StaticLayout.Builder.obtain(text, 0, text.length, paint, maxWidthPx)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setIncludePad(false)
                .build()
        }

        val heroOld = buildLayout("52.35 MB → 22.89 MB", CouiType.tabularDisplay, 2000)
        val heroNew = buildLayout("52.35 MB → 22.89 MB", CouiType.metricDisplay, 2000)
        val lineOld = buildLayout("52.35 MB → 22.89 MB · 减小 56.3%", CouiType.tabularS, 2000)
        val lineNew = buildLayout("52.35 MB → 22.89 MB · 减小 56.3%", CouiType.metricBodyS, 2000)
        val sumOld = buildLayout("共 1 项 · 减小 56.3%", CouiType.tabularM, 2000)
        val sumNew = buildLayout("共 1 项 · 减小 56.3%", CouiType.metricBodyM, 2000)

        val heroWOld = heroOld.getLineWidth(0)
        val heroWNew = heroNew.getLineWidth(0)
        val lineWOld = lineOld.getLineWidth(0)
        val lineWNew = lineNew.getLineWidth(0)
        val sumWOld = sumOld.getLineWidth(0)
        val sumWNew = sumNew.getLineWidth(0)

        val summary = String.format(
            Locale.US,
            "hero width old(tnum)=%.2fpx new(prop)=%.2fpx (-%.1f%%) | card line old=%.2f new=%.2f (-%.1f%%) | summary line old=%.2f new=%.2f",
            heroWOld, heroWNew, (1 - heroWNew / heroWOld) * 100,
            lineWOld, lineWNew, (1 - lineWNew / lineWOld) * 100,
            sumWOld, sumWNew,
        )
        Log.i(tag, "RESULT_WIDTHS=$summary")

        assertTrue("hero must be measurably tighter: $summary", heroWNew < heroWOld - 2f)
        assertTrue("card line must be measurably tighter: $summary", lineWNew < lineWOld - 2f)
        assertTrue("summary line must not widen: $summary", sumWNew < sumWOld)

        // Render a black-background specimen mirroring the result page screenshot (with Chinese labels & measurements).
        val pad = (32 * dm.density).toInt()
        val colW = maxOf(heroOld.getLineWidth(0), lineOld.getLineWidth(0), heroNew.getLineWidth(0), lineNew.getLineWidth(0)).toInt() + pad * 3
        val rowGap = (18 * sd).toInt()
        val labelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 13f * sd
            color = Color.parseColor("#8E8E93")
            typeface = CouiFonts.nativeSansTypeface(500)
        }
        val lineH = (40 * sd).toInt()
        val sectionGap = (28 * sd).toInt()
        val totalH = pad * 2 + sectionGap * 2 + lineH * 8

        val bmp = Bitmap.createBitmap(colW, totalH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.BLACK)

        fun drawStyledText(text: String, style: androidx.compose.ui.text.TextStyle, x: Float, top: Int, color: Int): Int {
            val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize = style.fontSize.value * sd
                typeface = CouiFonts.nativeSansTypeface(style.fontWeight?.weight ?: 400)
                fontFeatureSettings = style.fontFeatureSettings
                letterSpacing = if (style.letterSpacing.type == TextUnitType.Em) style.letterSpacing.value else 0f
                this.color = color
            }
            val layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, (colW - x - pad).toInt())
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setIncludePad(false)
                .setLineSpacing(0f, 1f)
                .build()
            canvas.save()
            canvas.translate(x, top.toFloat())
            layout.draw(canvas)
            canvas.restore()
            return top + layout.height
        }

        var y = pad
        canvas.drawText("A. 修改前（强制 tnum 表格数字）", pad.toFloat(), y.toFloat() + 13f * sd, labelPaint)
        y += (24 * sd).toInt()
        y = drawStyledText("共 1 项 · 减小 56.3%", CouiType.tabularM, pad.toFloat(), y, Color.parseColor("#9A9A9E"))
        y += (6 * sd).toInt()
        y = drawStyledText("52.35 MB → 22.89 MB", CouiType.tabularDisplay, pad.toFloat(), y, Color.WHITE)
        y += rowGap
        y = drawStyledText("52.35 MB → 22.89 MB · 减小 56.3%", CouiType.tabularS, pad.toFloat(), y, Color.parseColor("#9A9A9E"))
        y += (6 * sd).toInt()
        y = drawStyledText("完成中 · 12.35 MB/s · 42%", CouiType.tabularXs, pad.toFloat(), y, Color.parseColor("#9A9A9E"))

        y += sectionGap
        canvas.drawText("B. 修改后（比例数字 + 紧凑字距）", pad.toFloat(), y.toFloat() + 13f * sd, labelPaint)
        y += (24 * sd).toInt()
        y = drawStyledText("共 1 项 · 减小 56.3%", CouiType.metricBodyM, pad.toFloat(), y, Color.parseColor("#9A9A9E"))
        y += (6 * sd).toInt()
        y = drawStyledText("52.35 MB → 22.89 MB", CouiType.metricDisplay, pad.toFloat(), y, Color.WHITE)
        y += rowGap
        y = drawStyledText("52.35 MB → 22.89 MB · 减小 56.3%", CouiType.metricBodyS, pad.toFloat(), y, Color.parseColor("#9A9A9E"))
        y += (6 * sd).toInt()
        y = drawStyledText("完成中 · 12.35 MB/s · 42%", CouiType.metricBodyXs, pad.toFloat(), y, Color.parseColor("#9A9A9E"))

        val out = File(appCtx.filesDir, "numeric_spacing_compare.png")
        out.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bmp.recycle()
        assertTrue(out.exists() && out.length() > 0)
        Log.i(tag, "SPECIMEN_SAVED=${out.absolutePath}")
    }

    private val appCtx = InstrumentationRegistry.getInstrumentation().targetContext
}
