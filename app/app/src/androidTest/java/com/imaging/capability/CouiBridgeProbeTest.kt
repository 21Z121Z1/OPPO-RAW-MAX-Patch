package com.imaging.capability

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.view.ViewGroup
import android.widget.CompoundButton
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.imaging.capability.ui.coui.CouiBridge
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class CouiBridgeProbeTest {
    @Test
    fun probeGenuineCouiWidgetsFromSystemGallery() {
        val instr = InstrumentationRegistry.getInstrumentation()
        val appCtx = instr.targetContext.applicationContext
        val bridge = CouiBridge.obtain(appCtx)
        assertNotNull("Genuine COUI Bridge must be available on ColorOS 17", bridge)
        bridge!!

        val json = JSONObject()
        json.put("gallery_pkg", bridge.pkgName)
        json.put("gallery_version", bridge.galleryVersionLabel)
        json.put("theme_dark_style", bridge.styleId("Theme.COUI.Dark.Blue"))
        json.put("theme_light_style", bridge.styleId("Theme.COUI.Light.Blue"))

        val latch = CountDownLatch(1)
        val errors = mutableListOf<String>()

        instr.runOnMainSync {
            try {
                val accent = bridge.themeColor("couiColorPrimary", true, 0xFF006AFF.toInt())
                json.put("couiColorPrimary_dark", String.format("#%08X", accent))
                val cardColor = bridge.themeColor("couiColorCard", true, 0)
                json.put("couiColorCard_dark", String.format("#%08X", cardColor))
                val labelPrimary = bridge.themeColor("couiColorLabelPrimary", true, 0)
                json.put("couiColorLabelPrimary_dark", String.format("#%08X", labelPrimary))
                val bgWithCard = bridge.themeColor("couiColorBackgroundWithCard", true, 0)
                json.put("couiColorBackgroundWithCard_dark", String.format("#%08X", bgWithCard))

                val results = JSONObject()

                // 1) COUIButton PRIMARY & SECONDARY
                val primaryBtn = bridge.createButton(true, "无损 JPEG XL 预览", type = 1)
                val secondaryBtn = bridge.createButton(true, "保持不变", type = 2)
                val cls = primaryBtn.javaClass.name
                results.put("button_class", cls)
                results.put("button_is_TextView", primaryBtn is TextView)
                val touchAnimatorField = generateSequence(primaryBtn.javaClass as Class<*>?) { it.superclass }
                    .flatMap { c -> c.declaredFields.asSequence() }
                    .firstOrNull { it.name.contains("TouchMotionAnimator", ignoreCase = true) || it.name.contains("SpotLight", ignoreCase = true) }
                results.put("button_has_touch_motion_or_spotlight_field", touchAnimatorField?.name ?: "none")
                results.put("button_text_color", String.format("#%08X", primaryBtn.currentTextColor))
                results.put("button_background_drawable", primaryBtn.background?.javaClass?.simpleName ?: "null")

                // 2) COUISwitch
                var switchToggled = false
                val sw = bridge.createSwitch(true, checked = false) { switchToggled = true }
                val cb = sw as CompoundButton
                results.put("switch_class", sw.javaClass.name)
                cb.performClick()
                results.put("switch_after_performClick_checked", cb.isChecked)
                results.put("switch_listener_fired", switchToggled)
                bridge.setSwitchChecked(sw, false)

                // 3) COUIHorizontalProgressBar
                val pb = bridge.createProgressBar(true, max = 100, progress = 42, color = accent)
                results.put("progress_class", pb.javaClass.name)
                results.put("progress_value", (pb as ProgressBar).progress)

                // 4) COUICircleProgressBar
                val cpb = bridge.createCircularProgress(true, 72, 42, accent)
                results.put("circle_progress_class", cpb.javaClass.name)

                // 5) COUIChip + COUIChipGroup
                val chips = listOf(
                    bridge.createChip(true, "无损 JPEG XL", true) {},
                    bridge.createChip(true, "保持不变", false) {},
                    bridge.createChip(true, "去除", false) {},
                )
                val chipGroup = bridge.createChipGroup(true, singleSelection = true)
                for (c in chips) {
                    chipGroup.addView(c, ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                }
                results.put("chip_group_child_count", chipGroup.childCount)
                results.put("chip_class", chips[0].javaClass.name)

                // 6) COUICardView
                val card = bridge.createCard(true, 16f, cardColor.takeIf { it != 0 })
                card.addView(TextView(bridge.themeContext(true)).apply { text = "卡片内容测试" })
                results.put("card_class", card.javaClass.name)
                results.put("card_is_FrameLayout", card is FrameLayout)

                // 7) COUIBottomFloatingNavigationBar
                val nav = bridge.createBottomFloatingNav(
                    dark = true,
                    items = listOf(
                        Triple(android.R.drawable.ic_menu_view, "转换", 0),
                        Triple(android.R.drawable.ic_menu_agenda, "任务", 1),
                        Triple(android.R.drawable.ic_menu_save, "结果", 2),
                        Triple(android.R.drawable.ic_menu_info_details, "关于", 3),
                    ),
                    selectedId = 0,
                ) {}
                results.put("bottom_nav_class", nav.javaClass.name)
                results.put("bottom_nav_child_count", (nav as ViewGroup).childCount)

                // Render COUIBottomFloatingNavigationBar off-screen to verify icons/titles draw
                val parent = FrameLayout(bridge.themeContext(true))
                parent.addView(nav, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                val w = 1080
                val specW = View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY)
                parent.measure(specW, View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.AT_MOST))
                val h = parent.measuredHeight.coerceAtLeast(1)
                parent.layout(0, 0, w, h)
                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                parent.draw(Canvas(bmp))
                results.put("bottom_nav_measured_w", w)
                results.put("bottom_nav_measured_h", h)
                // Count non-transparent pixels as proof it drew content
                var nonZeroPixels = 0
                for (y in 0 until h step 4) {
                    for (x in 0 until w step 4) {
                        if (bmp.getPixel(x, y) != 0) nonZeroPixels++
                    }
                }
                results.put("bottom_nav_nonzero_sampled_pixels", nonZeroPixels)

                // Render primary button too
                val pbmp = Bitmap.createBitmap(600, 160, Bitmap.Config.ARGB_8888)
                primaryBtn.measure(
                    View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(160, View.MeasureSpec.AT_MOST),
                )
                primaryBtn.layout(0, 0, primaryBtn.measuredWidth, primaryBtn.measuredHeight)
                primaryBtn.draw(Canvas(pbmp))
                results.put("button_measured_w", primaryBtn.measuredWidth)
                results.put("button_measured_h", primaryBtn.measuredHeight)

                json.put("widgets", results)
            } catch (t: Throwable) {
                errors.add(t.toString() + "\n" + t.stackTrace.take(12).joinToString("\n"))
            } finally {
                latch.countDown()
            }
        }

        assertTrue("main latch timeout", latch.await(20, TimeUnit.SECONDS))
        assertTrue("Widget creation failed: ${errors.joinToString()}", errors.isEmpty())

        val outDir = File(appCtx.filesDir, "test_outputs").apply { mkdirs() }
        File(outDir, "coui_bridge_probe.json").writeText(json.toString(2))
    }
}
