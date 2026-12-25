package com.imaging.capability.ui.theme

import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.fonts.Font
import android.graphics.fonts.FontVariationAxis
import android.provider.Settings
import android.util.TypedValue
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontSynthesis
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.createFontFamilyResolver
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

@RunWith(AndroidJUnit4::class)
class SystemFontWeightRuntimeTest {

    private val appCtx = InstrumentationRegistry.getInstrumentation().targetContext
    private val nominalWeights = intArrayOf(300, 400, 500, 550, 600)
    private val sampleLatin = "Typography 1234567890 Handgloves"

    @After
    fun restoreLiveSpecInMemory() {
        CouiFonts.refreshSystemFontWeight(appCtx)
    }

    private fun referenceTypeface(targetWght: Float, nominalWeight: Int): Typeface {
        val vf = File("/system/fonts/SysSans-En-Regular.ttf")
        return if (vf.isFile) {
            val font = Font.Builder(vf)
                .setWeight(nominalWeight)
                .setFontVariationSettings(arrayOf(FontVariationAxis("wght", targetWght)))
                .build()
            Typeface.CustomFallbackBuilder(android.graphics.fonts.FontFamily.Builder(font).build())
                .setSystemFallback("sans-serif")
                .setStyle(android.graphics.fonts.FontStyle(nominalWeight, 0))
                .build()
        } else {
            Typeface.create(Typeface.DEFAULT, nominalWeight, false)
        }
    }

    private fun latinW(tf: Typeface, textSize: Float = 64f): Float {
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.textSize = textSize
        p.typeface = tf
        return p.measureText(sampleLatin)
    }

    private fun cjkInk(tf: Typeface, textSize: Int = 96): Long {
        val bm = Bitmap.createBitmap(textSize * 4, textSize * 2, Bitmap.Config.ARGB_8888)
        val c = Canvas(bm)
        c.drawColor(Color.WHITE)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.textSize = textSize.toFloat()
        p.color = Color.BLACK
        p.typeface = tf
        c.drawText("永字重明体", 8f, textSize * 1.3f, p)
        val px = IntArray(bm.width * bm.height)
        bm.getPixels(px, 0, bm.width, 0, 0, bm.width, bm.height)
        var sum = 0L
        for (v in px) sum += 255 - ((v ushr 8) and 0xFF)
        bm.recycle()
        return sum
    }

    /** Exact system-native Typeface as ColorOS renders `Typeface.create` for our process & slider. */
    private fun colorOsSystemNativeTypeface(nominal: Int): Typeface {
        val base = Typeface.create("sans-serif", Typeface.NORMAL)
        return Typeface.create(base, nominal, false)
    }

    @Test
    fun matchesColorOsSystemNativeAtCurrentRealSettingForLatinCjkAndCompose() {
        val before = Settings.System.getInt(appCtx.contentResolver, "font_variation_settings", -1)
        CouiFonts.refreshSystemFontWeight(appCtx)
        val spec = CouiFonts.systemFontWeightSpec
        val log = StringBuilder()
        log.appendLine("live setting=$before decodedSpec=$spec")
        assertTrue("Expected ColorOS VF font weight following active", spec.enabled)

        for (nominal in nominalWeights) {
            val sysNative = colorOsSystemNativeTypeface(nominal)
            val oursNative = CouiFonts.nativeSansTypeface(nominal)
            assertEquals("typeface metadata weight must stay nominal", nominal, oursNative.weight)
            assertFalse(oursNative.isItalic)

            val sysPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize = 100f
                typeface = sysNative
            }
            val oursPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize = 100f
                typeface = oursNative
            }
            assertFalse("must never rely on fake bold", oursPaint.isFakeBoldText)
            val wSys = sysPaint.measureText(sampleLatin)
            val wOurs = oursPaint.measureText(sampleLatin)
            log.appendLine("nominal=$nominal target=${spec.mapWeight(nominal)} latin: sys=$wSys ours=$wOurs cjkInk: sys=${cjkInk(sysNative)} ours=${cjkInk(oursNative)}")

            assertEquals("Latin advance mismatch with ColorOS native for $nominal", wSys, wOurs, 0.5f)
            val inkSys = cjkInk(sysNative)
            val inkOurs = cjkInk(oursNative)
            assertEquals("CJK ink mismatch with ColorOS native for $nominal", inkSys.toDouble(), inkOurs.toDouble(), inkSys * 0.03 + 32.0)

            val resolver = createFontFamilyResolver(appCtx)
            val resolved = resolver.resolve(
                CouiFonts.fontFamilyFor(nominal),
                FontWeight(nominal),
                FontStyle.Normal,
                FontSynthesis.None,
            ).value as Typeface
            assertEquals(nominal, resolved.weight)
            val compPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 100f; typeface = resolved }
            assertFalse(compPaint.isFakeBoldText)
            assertEquals("Compose Latin advance mismatch with ColorOS native for $nominal", wSys, compPaint.measureText(sampleLatin), 0.5f)
            val inkComp = cjkInk(resolved)
            assertEquals("Compose CJK ink mismatch with ColorOS native for $nominal", inkSys.toDouble(), inkComp.toDouble(), inkSys * 0.03 + 32.0)
        }
        android.util.Log.i("FW_WEIGHT_VERIFY", log.toString())
        val after = Settings.System.getInt(appCtx.contentResolver, "font_variation_settings", -1)
        assertEquals("System setting must remain untouched", before, after)
    }

    @Test
    fun exactMappedWghtBakingMatchesReferenceAndKeepsMetadata() {
        val spec = SystemFontWeightSpec(enabled = true, baseWght = 800, axisMin = 100f, axisMax = 700f)
        CouiFonts.setSpecForTesting(spec)
        assertEquals(550f, spec.mapWeight(300))
        assertEquals(650f, spec.mapWeight(400))
        assertEquals(700f, spec.mapWeight(500))

        for (nominal in nominalWeights) {
            val targetW = spec.mapWeight(nominal)
            val reference = referenceTypeface(targetW, nominal)
            val ours = CouiFonts.nativeSansTypeface(nominal)
            assertEquals(nominal, ours.weight)
            assertEquals(latinW(reference), latinW(ours), 0.75f)
            // CJK ground-truth parity vs ColorOS native is asserted in matchesColorOsSystemNative...
        }
        assertTrue("body 400 (wght 650) heavier than default 400", latinW(CouiFonts.nativeSansTypeface(400)) > latinW(referenceTypeface(400f, 400)) + 10f)
    }

    @Test
    fun composeAndNativeTrackSliderChangesOnScreenAndPreserveLineBox() {
        val inst: Instrumentation = InstrumentationRegistry.getInstrumentation()
        val monitor = inst.addMonitor(FontWeightTestHostActivity::class.java.name, null, false)
        val activity = try {
            val intent = Intent(appCtx, FontWeightTestHostActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            inst.runOnMainSync { appCtx.startActivity(intent) }
            inst.waitForMonitorWithTimeout(monitor, 10_000) as FontWeightTestHostActivity
        } finally {
            // keep monitor removal after activity creation
        }
        try {
            inst.waitForIdleSync()
            val spec550 = SystemFontWeightSpec(enabled = true, baseWght = 550, axisMin = 100f, axisMax = 700f)
            val spec800 = SystemFontWeightSpec(enabled = true, baseWght = 800, axisMin = 100f, axisMax = 700f)

            var histCount0 = 0
            var lineWidth0 = 0f
            var lineHeight0 = 0f
            var nativeW0 = 0f
            var nativeLineBox0 = 0f
            inst.runOnMainSync {
                CouiFonts.setSpecForTesting(spec550)
            }
            inst.waitForIdleSync()
            Thread.sleep(400)
            inst.runOnMainSync {
                val tv = activity.nativeTv ?: throw AssertionError("nativeTv missing")
                val layout = tv.layout ?: throw AssertionError("native layout null")
                nativeW0 = tv.paint.measureText("Typography 1234567890")
                nativeLineBox0 = (layout.getLineBottom(0) - layout.getLineTop(0)).toFloat()
                val last = activity.layoutHistory.lastOrNull()
                    ?: throw AssertionError("Compose layoutHistory empty")
                histCount0 = activity.layoutHistory.size
                lineWidth0 = last.getLineRight(0) - last.getLineLeft(0)
                lineHeight0 = (last.getLineBottom(0) - last.getLineTop(0)).toFloat()
            }

            inst.runOnMainSync {
                CouiFonts.setSpecForTesting(spec800)
            }
            inst.waitForIdleSync()
            Thread.sleep(500)
            inst.runOnMainSync {
                val tv = activity.nativeTv ?: throw AssertionError("nativeTv missing")
                val layout = tv.layout ?: throw AssertionError("native layout null")
                val nativeW1 = tv.paint.measureText("Typography 1234567890")
                val nativeLineBox1 = (layout.getLineBottom(0) - layout.getLineTop(0)).toFloat()
                val last = activity.layoutHistory.lastOrNull()
                    ?: throw AssertionError("Compose layoutHistory empty after update")
                val lineWidth1 = last.getLineRight(0) - last.getLineLeft(0)
                val lineHeight1 = (last.getLineBottom(0) - last.getLineTop(0)).toFloat()

                android.util.Log.i(
                    "FW_WEIGHT_VERIFY",
                    "live on-screen tracking: nativeW $nativeW0 -> $nativeW1 (lineBox $nativeLineBox0 -> $nativeLineBox1), " +
                        "composeW $lineWidth0 -> $lineWidth1 (lineH $lineHeight0 -> $lineHeight1, history $histCount0 -> ${activity.layoutHistory.size})",
                )
                assertTrue("native must redraw wider at slider 800: $nativeW0 -> $nativeW1", nativeW1 > nativeW0 + 8f)
                assertTrue("Compose Text must recompose & lay out wider: $lineWidth0 -> $lineWidth1", lineWidth1 > lineWidth0 + 8f)
                assertTrue("Compose layoutHistory must record new pass", activity.layoutHistory.size > histCount0)
                assertEquals("native single-line box preserved", nativeLineBox0, nativeLineBox1, 2f)
                assertEquals("Compose line box preserved", lineHeight0, lineHeight1, 2f)
                assertEquals("native metadata nominal kept", 400, tv.typeface?.weight)
            }

            // Restore to live system spec in-memory and confirm recomposition tracks back to ColorOS native.
            inst.runOnMainSync {
                CouiFonts.refreshSystemFontWeight(appCtx)
                CouiFonts.refreshSystemFontWeight(appCtx)
            }
            inst.waitForIdleSync()
            Thread.sleep(400)
            inst.runOnMainSync {
                val tv = activity.nativeTv ?: throw AssertionError("nativeTv missing")
                val sysPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    textSize = tv.paint.textSize
                    typeface = colorOsSystemNativeTypeface(400)
                }
                assertEquals(
                    "after restore, app native matches ColorOS system native at real slider",
                    sysPaint.measureText("Typography 1234567890"),
                    tv.paint.measureText("Typography 1234567890"),
                    1.0f,
                )
            }
        } finally {
            inst.runOnMainSync { activity.finish() }
            inst.removeMonitor(monitor)
        }
    }

    @Test
    fun readsLiveDeviceSettingWithoutModifyingSystemSettings() {
        val before = Settings.System.getInt(appCtx.contentResolver, "font_variation_settings", -1)
        CouiFonts.refreshSystemFontWeight(appCtx)
        val spec = CouiFonts.systemFontWeightSpec
        assertTrue("Expected enabled VF on ColorOS device with font_variation_settings=$before", spec.enabled)
        assertEquals(800, spec.baseWght)
        val after = Settings.System.getInt(appCtx.contentResolver, "font_variation_settings", -1)
        assertEquals("System setting must remain untouched", before, after)
    }

    @Test
    fun writeSliderComparisonSpecimenForVisualInspection() {
        val ctx = appCtx
        CouiFonts.refreshSystemFontWeight(ctx)
        val realSpec = CouiFonts.systemFontWeightSpec

        val w = 1500
        val h = 1040
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.rgb(248, 248, 250))
        val labelP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 25f
            color = Color.DKGRAY
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        val bodyP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 45f
            color = Color.BLACK
        }

        c.drawText("A: ColorOS 原生渲染 (当前滑块 800)", 40f, 60f, labelP)
        c.drawText("B: 我们跟随系统公式 (与 A 对齐)", 530f, 60f, labelP)
        c.drawText("C: 固定名义字重 (不跟随系统)", 1030f, 60f, labelP)

        val sampleLines = listOf(
            "字体跟随测试 Abc123",
            "Typography 400",
            "字号与字重 500",
            "Headline 标题 550",
            "Button 按钮 600",
        )
        val noms = intArrayOf(400, 400, 500, 550, 600)
        for (i in sampleLines.indices) {
            val y = 165f + i * 172f
            val nom = noms[i]

            bodyP.typeface = colorOsSystemNativeTypeface(nom)
            c.drawText(sampleLines[i], 40f, y, bodyP)
            labelP.textSize = 25f
            c.drawText("ColorOS 原生 nominal=$nom", 40f, y + 42f, labelP)

            CouiFonts.setSpecForTesting(realSpec)
            bodyP.typeface = CouiFonts.nativeSansTypeface(nom)
            c.drawText(sampleLines[i], 530f, y, bodyP)
            c.drawText("实际映射 wght=${realSpec.mapWeight(nom).toInt()}", 530f, y + 42f, labelP)

            CouiFonts.setSpecForTesting(SystemFontWeightSpec.Disabled)
            bodyP.typeface = CouiFonts.nativeSansTypeface(nom)
            c.drawText(sampleLines[i], 1030f, y, bodyP)
            c.drawText("固定 wght=$nom (旧观感偏细)", 1030f, y + 42f, labelP)
        }

        val dir = ctx.getExternalFilesDir(null) ?: ctx.filesDir
        val out = File(dir, "weight_compare_specimen.png")
        FileOutputStream(out).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        CouiFonts.refreshSystemFontWeight(ctx)
        android.util.Log.i("FW_WEIGHT_VERIFY", "specimen written to ${out.absolutePath} (size=${out.length()})")
        assertTrue(out.length() > 20_000)
    }
}
