package com.imaging.capability.ui.panel

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.imaging.capability.ui.theme.CouiFonts
import com.imaging.capability.ui.theme.TypeScale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

@RunWith(AndroidJUnit4::class)
class StudioSpaceOverlayTypographyTest {
    private fun collectTextViews(root: View, out: MutableList<TextView> = mutableListOf()): MutableList<TextView> {
        if (root is TextView) out.add(root)
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) collectTextViews(root.getChildAt(i), out)
        }
        return out
    }

    @Test
    fun nativeSettingsHeaderAndBodyRespectExactLineHeightsAndFontScale() {
        val baseCtx = InstrumentationRegistry.getInstrumentation().targetContext
        val inst = InstrumentationRegistry.getInstrumentation()

        for (scale in listOf(1.0f, 1.3f)) {
            val holder = arrayOfNulls<Any>(2) // [0] = output PNG File
            inst.runOnMainSync {
                val cfg = Configuration(baseCtx.resources.configuration).apply { this.fontScale = scale }
                val ctx = baseCtx.createConfigurationContext(cfg)
                val overlay = StudioSpaceOverlay(ctx, null)
                val dm = ctx.resources.displayMetrics
                val scaledDensity = dm.scaledDensity
                val panelW = (dm.widthPixels * 0.92f).roundToInt().coerceIn(600, 1400)
                val cls = StudioSpaceOverlay::class.java
                val buildHeader = cls.getDeclaredMethod("buildHeaderView", Int::class.javaPrimitiveType).apply { isAccessible = true }
                val buildBody = cls.getDeclaredMethod("buildBodyView", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType).apply { isAccessible = true }

                val header = buildHeader.invoke(overlay, StudioSpaceOverlay.MODE_SETTINGS) as View
                val bodyRaw = buildBody.invoke(overlay, StudioSpaceOverlay.MODE_SETTINGS, panelW) as View
                val bodyContent = if (bodyRaw is ScrollView && bodyRaw.childCount > 0) bodyRaw.getChildAt(0) else bodyRaw

                // --- Header assertions ---
                val headerTvs = collectTextViews(header)
                assertEquals(1, headerTvs.size)
                val titleTv = headerTvs[0]
                assertEquals("设置", titleTv.text.toString())
                assertEquals(false, titleTv.includeFontPadding)
                assertEquals(TypeScale.headlineS.weight, titleTv.typeface!!.weight)
                val expectedTitleLh = (TypeScale.headlineS.lineHeightSp * scaledDensity).roundToInt()
                assertTrue("header lineHeight=${titleTv.lineHeight} expected≈$expectedTitleLh", abs(expectedTitleLh - titleTv.lineHeight) <= 2)
                assertEquals(android.text.Layout.BREAK_STRATEGY_BALANCED, titleTv.breakStrategy)
                val refSp: (Float) -> Float = { sp -> TextView(ctx).apply { textSize = sp }.textSize }
                assertEquals(refSp(18f), titleTv.textSize, 0.5f)

                // --- Body assertions ---
                // Only text labels — exclude interactive compound controls (Switch/Button) whose own
                // font padding is part of their internal drawable geometry and whose text is empty.
                val bodyTvs = collectTextViews(bodyContent).filter {
                    it !is android.widget.Switch && it !is android.widget.Button
                }
                assertTrue("settings body must have TextViews", bodyTvs.size >= 10)
                bodyTvs.forEach { tv ->
                    assertEquals("includeFontPadding disabled on '$tv.text'", false, tv.includeFontPadding)
                }

                // addLabel titles: 16sp Medium (w500) with headlineXS line height
                val itemTitles = bodyTvs.filter { abs(it.textSize - refSp(16f)) < 0.5f && it.typeface?.weight == 500 }
                assertTrue("expected 16sp Medium label titles, found ${itemTitles.size}", itemTitles.isNotEmpty())
                val expectedItemTitleLh = (com.imaging.capability.ui.theme.TypeScale.headlineXS.lineHeightSp * scaledDensity).roundToInt()
                itemTitles.forEach { assertTrue(abs(expectedItemTitleLh - it.lineHeight) <= 2) }

                val valueTvs = bodyTvs.filter { it.ellipsize != null && it.maxLines == 1 }
                assertTrue("expected ellipsized single-line value labels, found ${valueTvs.size}", valueTvs.size >= 2)
                val expectedValLh = (TypeScale.bodyM.lineHeightSp * scaledDensity).roundToInt()
                valueTvs.forEach { assertTrue(abs(expectedValLh - it.lineHeight) <= 2) }

                val groupLabels = bodyTvs.filter { abs(it.textSize - refSp(13f)) < 0.5f && it.typeface?.weight == 500 }
                assertTrue("expected 13sp Medium group labels, found ${groupLabels.size}", groupLabels.isNotEmpty())
                val expectedGroupLh = (TypeScale.groupHeader.lineHeightSp * scaledDensity).roundToInt()
                groupLabels.forEach { assertTrue(abs(expectedGroupLh - it.lineHeight) <= 2) }

                // --- Role-aware line-break strategies (headings balance, body/subtitles/notes use pretty/HIGH_QUALITY) ---
                val headings = itemTitles + groupLabels
                val bodyCopy = bodyTvs.filter { it !in headings }
                assertTrue("expected non-empty body copy (subtitles, values, notes)", bodyCopy.isNotEmpty())
                headings.forEach { tv ->
                    assertEquals("heading '${tv.text}' breakStrategy", android.text.Layout.BREAK_STRATEGY_BALANCED, tv.breakStrategy)
                    val lp = tv.layoutParams as? LinearLayout.LayoutParams
                    if (groupLabels.contains(tv) && lp != null) {
                        val d = dm.density
                        assertEquals("group header top margin", (24f * d).roundToInt(), lp.topMargin)
                        assertEquals("group header bottom margin", (10f * d).roundToInt(), lp.bottomMargin)
                    }
                }
                val expectedSubLh = (TypeScale.prose.lineHeightSp * scaledDensity).roundToInt()
                bodyCopy.forEach { tv ->
                    assertEquals("body/note/value '${tv.text}' uses pretty (HIGH_QUALITY), not balance",
                        android.text.Layout.BREAK_STRATEGY_HIGH_QUALITY, tv.breakStrategy)
                    assertEquals(android.text.Layout.HYPHENATION_FREQUENCY_NONE, tv.hyphenationFrequency)
                    if (tv.paddingTop > 0 && abs(tv.textSize - refSp(13f)) < 0.5f && tv.parent is LinearLayout && (tv.parent as ViewGroup).childCount == 2) {
                        // addLabel subtitle: 4dp inner title-to-summary gap and prose leading
                        assertEquals("subtitle 4dp inner gap", (4f * dm.density).roundToInt(), tv.paddingTop)
                        assertTrue("subtitle prose lineHeight: ${tv.lineHeight} vs $expectedSubLh", abs(expectedSubLh - tv.lineHeight) <= 2)
                    }
                }

                // --- No divider hairlines inside settings group cards (proximity spacing replaces lines) ---
                fun collectCards(root: View, out: MutableList<LinearLayout> = mutableListOf()): MutableList<LinearLayout> {
                    if (root is LinearLayout) {
                        // Group cards from addGroup contain rows directly and are not `col` (the outer column
                        // contains group header TextViews, whereas cards contain only row/note children).
                        val hasDirectNonTextNonGroupChild = (0 until root.childCount).any { i ->
                            val ch = root.getChildAt(i)
                            ch !is ViewGroup && ch !is TextView
                        }
                        val hasTextChildDirectly = (0 until root.childCount).any { root.getChildAt(it) is TextView }
                        val looksLikeGroupCard = root.orientation == LinearLayout.VERTICAL && !hasDirectNonTextNonGroupChild &&
                            (0 until root.childCount).any { i -> root.getChildAt(i) is LinearLayout } &&
                            // cards may also hold direct note TextViews, but never 13sp w500 group labels
                            (0 until root.childCount).none { i ->
                                val ch = root.getChildAt(i)
                                ch is TextView && abs(ch.textSize - refSp(13f)) < 0.5f && ch.typeface?.weight == 500 && ch.isAccessibilityHeading
                            } && (hasTextChildDirectly || root.childCount >= 2)
                        if (looksLikeGroupCard) out.add(root)
                    }
                    if (root is ViewGroup) {
                        for (i in 0 until root.childCount) collectCards(root.getChildAt(i), out)
                    }
                    return out
                }
                val cards = collectCards(bodyContent)
                assertTrue("expected settings group cards", cards.isNotEmpty())
                cards.forEach { card ->
                    for (i in 0 until card.childCount) {
                        val ch = card.getChildAt(i)
                        assertTrue("card contains no plain divider View (child $i is ${ch.javaClass.simpleName})",
                            ch is ViewGroup || ch is TextView)
                    }
                }

                // --- Live 无极字重 refresh must preserve per-role breakStrategy (regression: used to clobber all to BALANCED) ---
                val liveSpec = CouiFonts.systemFontWeightSpec
                try {
                    // setSpecForTesting synchronously runs refreshTrackedNativeViewsOnCurrentThread on main thread.
                    CouiFonts.setSpecForTesting(
                        com.imaging.capability.ui.theme.SystemFontWeightSpec(enabled = true, baseWght = 520, axisMin = 100f, axisMax = 700f),
                    )
                    bodyCopy.forEach {
                        assertEquals("body '${it.text}' breakStrategy after weight refresh",
                            android.text.Layout.BREAK_STRATEGY_HIGH_QUALITY, it.breakStrategy)
                    }
                    headings.forEach {
                        assertEquals("heading '${it.text}' breakStrategy after weight refresh",
                            android.text.Layout.BREAK_STRATEGY_BALANCED, it.breakStrategy)
                    }
                } finally {
                    CouiFonts.setSpecForTesting(liveSpec)
                }

                // Measure + layout body at realistic panel width so wrapped lines exist, then verify title balance ratio.
                val measureW = panelW - 64
                if (measureW > 0) {
                    bodyContent.measure(
                        View.MeasureSpec.makeMeasureSpec(measureW, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                    )
                    bodyContent.layout(0, 0, bodyContent.measuredWidth, bodyContent.measuredHeight)
                    itemTitles.forEach { tv ->
                        val layout = tv.layout
                        if (layout != null && layout.lineCount == 2) {
                            val w0 = layout.getLineWidth(0)
                            val w1 = layout.getLineWidth(1)
                            assertTrue("unbalanced 2-line heading '${tv.text}': w0=$w0 w1=$w1", minOf(w0, w1) / maxOf(w0, w1) >= 0.30f)
                        }
                    }
                }

                // --- Render visual specimen PNG (header + full settings body) ---
                val bgCol = Color.parseColor("#F0F1F2")
                val pad = (16 * dm.density).toInt()
                val wPx = panelW

                val headerWrap = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    setBackgroundColor(Color.WHITE)
                    setPadding(0, 0, 0, 0)
                    addView(header, LinearLayout.LayoutParams(wPx, LinearLayout.LayoutParams.WRAP_CONTENT))
                }
                (bodyContent.parent as? ViewGroup)?.removeView(bodyContent)
                val bodyWrap = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    setBackgroundColor(bgCol)
                    setPadding(pad, pad, pad, pad)
                    addView(bodyContent, LinearLayout.LayoutParams(wPx - 2 * pad, LinearLayout.LayoutParams.WRAP_CONTENT))
                }
                headerWrap.measure(
                    View.MeasureSpec.makeMeasureSpec(wPx, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                )
                headerWrap.layout(0, 0, headerWrap.measuredWidth, headerWrap.measuredHeight)
                bodyWrap.measure(
                    View.MeasureSpec.makeMeasureSpec(wPx, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                )
                bodyWrap.layout(0, 0, bodyWrap.measuredWidth, bodyWrap.measuredHeight)

                val totalH = headerWrap.measuredHeight + bodyWrap.measuredHeight + pad * 2
                val bmp = Bitmap.createBitmap(wPx, totalH, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bmp)
                canvas.drawColor(bgCol)
                headerWrap.draw(canvas)
                canvas.save()
                canvas.translate(0f, headerWrap.measuredHeight.toFloat())
                bodyWrap.draw(canvas)
                canvas.restore()

                val out = File(ctx.filesDir, "native_settings_scale_${scale}.png")
                out.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 95, it) }
                bmp.recycle()
                assertTrue(out.exists() && out.length() > 0)
                holder[0] = out
            }
            assertTrue(holder[0] != null)
        }
    }
}
