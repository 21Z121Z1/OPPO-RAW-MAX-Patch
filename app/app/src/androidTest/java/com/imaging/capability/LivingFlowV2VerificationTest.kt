package com.imaging.capability

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.imaging.capability.ui.components.ProgressiveBlurStripView
import com.imaging.capability.ui.panel.SeamlessMotionPrefs
import com.imaging.capability.ui.panel.StudioSpaceOverlay
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.util.Collections

/**
 * Isolated emulator verification for ColorOS 17 Living Flow v2:
 *  - Settings IA (no Seamless Motion / Live Activity demo in Settings; demo moved to About) + COUI dialog
 *  - Same-window GalleryPickerOverlay (no SeamlessHostActivity launched), default RAW filter,
 *    0-selected horizontal drag-select with per-cell lift/rebound & real checked a11y state,
 *    RAW filter selection pruning, x = cancel, 添加 = deliver, predictive back cancel/commit
 *  - Low-motion (animator_duration_scale = 0) safety across Settings, About, and Gallery
 *
 * Run ONLY on an isolated emulator (never on a user's personal device).
 */
@RunWith(AndroidJUnit4::class)
class LivingFlowV2VerificationTest {

    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val appCtx: Context get() = inst.targetContext.applicationContext
    private val lock = Object()
    private val resumedMap = LinkedHashMap<String, Activity>()
    private val liveSet: MutableSet<Activity> = Collections.synchronizedSet(LinkedHashSet())
    private var callbacksRegistered = false
    private val summary = JSONObject()

    private data class A11yNode(
        val text: String?,
        val desc: String?,
        val stateDesc: String?,
        val checkable: Boolean,
        val checked: Boolean,
        val selected: Boolean,
        val bounds: Rect,
        val clickableBounds: Rect?,
    )

    private fun ensureTracker() {
        if (!callbacksRegistered) {
            (appCtx as Application).registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
                override fun onActivityCreated(a: Activity, s: Bundle?) { liveSet.add(a) }
                override fun onActivityStarted(a: Activity) {}
                override fun onActivityResumed(a: Activity) { synchronized(lock) { resumedMap[a.javaClass.name] = a } }
                override fun onActivityPaused(a: Activity) { synchronized(lock) { if (resumedMap[a.javaClass.name] === a) resumedMap.remove(a.javaClass.name) } }
                override fun onActivityStopped(a: Activity) {}
                override fun onActivitySaveInstanceState(a: Activity, s: Bundle) {}
                override fun onActivityDestroyed(a: Activity) {
                    synchronized(lock) { if (resumedMap[a.javaClass.name] === a) resumedMap.remove(a.javaClass.name) }
                    liveSet.remove(a)
                }
            })
            callbacksRegistered = true
        }
    }

    private fun outDir(): File = File(appCtx.getExternalFilesDir(null), "living_flow_v2").apply { mkdirs() }

    private fun saveShot(name: String): Bitmap {
        val bmp = inst.uiAutomation.takeScreenshot()
        runCatching {
            FileOutputStream(File(outDir(), "$name.png")).use { bmp.compress(Bitmap.CompressFormat.PNG, 92, it) }
        }
        return bmp
    }

    private fun record(k: String, v: Any?) {
        summary.put(k, v)
        android.util.Log.i("LivingFlowV2IT", "$k -> $v")
    }

    private fun flushSummary(name: String) {
        runCatching { File(outDir(), name).writeText(summary.toString(2)) }
    }

    private fun shell(cmd: String): String = runCatching {
        inst.uiAutomation.executeShellCommand(cmd).use { pfd ->
            java.io.FileInputStream(pfd.fileDescriptor).bufferedReader().use { it.readText() }
        }
    }.getOrDefault("")

    private fun waitUntil(timeoutMs: Long, cond: () -> Boolean): Boolean {
        val end = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < end) {
            if (runCatching { cond() }.getOrDefault(false)) return true
            SystemClock.sleep(90)
        }
        return runCatching { cond() }.getOrDefault(false)
    }

    private fun launchMain(): MainActivity {
        ensureTracker()
        val intent = Intent(appCtx, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        }
        appCtx.startActivity(intent)
        assertTrue("MainActivity did not resume", waitUntil(10_000) {
            synchronized(lock) { resumedMap[MainActivity::class.java.name] is MainActivity }
        })
        SystemClock.sleep(1000)
        return synchronized(lock) { resumedMap[MainActivity::class.java.name] as MainActivity }
    }

    private fun collectA11y(): List<A11yNode> {
        val out = ArrayList<A11yNode>()
        runCatching { inst.uiAutomation.clearCache() }
        fun walk(n: AccessibilityNodeInfo?, cb: Rect?) {
            if (n == null) return
            val r = Rect().also { n.getBoundsInScreen(it) }
            val clickR = if (n.isClickable && !r.isEmpty) r else cb
            val isCheckedNow = if (android.os.Build.VERSION.SDK_INT >= 36) {
                n.checked == AccessibilityNodeInfo.CHECKED_STATE_TRUE || n.isChecked
            } else {
                n.isChecked
            }
            out.add(
                A11yNode(
                    text = n.text?.toString(),
                    desc = n.contentDescription?.toString(),
                    stateDesc = n.stateDescription?.toString(),
                    checkable = n.isCheckable,
                    checked = isCheckedNow,
                    selected = n.isSelected,
                    bounds = r,
                    clickableBounds = clickR,
                ),
            )
            for (i in 0 until n.childCount) walk(n.getChild(i), clickR)
        }
        runCatching { walk(inst.uiAutomation.rootInActiveWindow, null) }
        return out
    }

    private fun findViews(root: View?, out: MutableList<View> = ArrayList(), pred: (View) -> Boolean): List<View> {
        if (root == null) return out
        if (pred(root)) out.add(root)
        if (root is ViewGroup) for (i in 0 until root.childCount) findViews(root.getChildAt(i), out, pred)
        return out
    }

    private fun overlayMode(main: MainActivity): Int {
        var m = -1
        inst.runOnMainSync {
            val ov = findViews(main.window.decorView) { it is StudioSpaceOverlay }.firstOrNull()
            if (ov != null) {
                val f = StudioSpaceOverlay::class.java.getDeclaredField("mode").apply { isAccessible = true }
                m = f.getInt(ov)
            }
        }
        return m
    }

    private fun injectMotion(dt: Long, et: Long, action: Int, x: Float, y: Float) {
        val props = arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER })
        val coords = arrayOf(MotionEvent.PointerCoords().apply {
            this.x = x; this.y = y
            pressure = if (action == MotionEvent.ACTION_UP) 0f else 1f
            size = 0.06f
        })
        val ev = MotionEvent.obtain(dt, et, action, 1, props, coords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
        inst.uiAutomation.injectInputEvent(ev, true)
        ev.recycle()
    }

    private fun tap(x: Float, y: Float) {
        val dt = SystemClock.uptimeMillis()
        injectMotion(dt, dt, MotionEvent.ACTION_DOWN, x, y)
        SystemClock.sleep(60)
        injectMotion(dt, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y)
    }

    private fun tapNode(pred: (A11yNode) -> Boolean): Rect? {
        val node = collectA11y().firstOrNull { pred(it) && (it.clickableBounds != null || !it.bounds.isEmpty) } ?: return null
        val r = node.clickableBounds ?: node.bounds
        tap(r.centerX().toFloat(), r.centerY().toFloat())
        return r
    }

    private fun predictiveDrag(holdXFrac: Float, holdMs: Long, commit: Boolean) {
        val w = appCtx.resources.displayMetrics.widthPixels.toFloat()
        val h = appCtx.resources.displayMetrics.heightPixels.toFloat()
        val startX = 4f
        val y = h * 0.42f
        val holdX = w * holdXFrac
        val dt = SystemClock.uptimeMillis()
        injectMotion(dt, dt, MotionEvent.ACTION_DOWN, startX, y)
        SystemClock.sleep(45)
        for (i in 1..18) {
            val f = i / 18f
            injectMotion(dt, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, startX + (holdX - startX) * f, y + f * 10f)
            SystemClock.sleep(20)
        }
        SystemClock.sleep(holdMs)
        if (commit) {
            for (i in 1..8) {
                injectMotion(dt, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, holdX + (w * 0.75f - holdX) * (i / 8f), y + 10f)
                SystemClock.sleep(18)
            }
            injectMotion(dt, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, w * 0.75f, y + 10f)
        } else {
            for (i in 1..10) {
                injectMotion(dt, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, holdX + (5f - holdX) * (i / 10f), y)
                SystemClock.sleep(20)
            }
            injectMotion(dt, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, 4f, y)
        }
    }

    private fun meanAbsDiff(a: Bitmap, b: Bitmap, region: Rect): Double {
        val l = region.left.coerceIn(0, minOf(a.width, b.width) - 1)
        val t = region.top.coerceIn(0, minOf(a.height, b.height) - 1)
        val r = region.right.coerceIn(l + 1, minOf(a.width, b.width))
        val bt = region.bottom.coerceIn(t + 1, minOf(a.height, b.height))
        var sum = 0L
        var count = 0L
        var y = t
        while (y < bt) {
            var x = l
            while (x < r) {
                val p1 = a.getPixel(x, y)
                val p2 = b.getPixel(x, y)
                sum += kotlin.math.abs(Color.red(p1) - Color.red(p2)) +
                    kotlin.math.abs(Color.green(p1) - Color.green(p2)) +
                    kotlin.math.abs(Color.blue(p1) - Color.blue(p2))
                count += 3
                x += 2
            }
            y += 2
        }
        return if (count == 0L) 0.0 else sum.toDouble() / count
    }

    @Test(timeout = 180_000)
    fun test01_settingsIA_CouiDialog_aboutDemo_andPredictiveBack() {
        val main = launchMain()
        // Main screen should now host 2 pure progressive edge blur bands (top + bottom).
        var mainPureStrips = 0
        inst.runOnMainSync {
            mainPureStrips = findViews(main.window.decorView) { it is ProgressiveBlurStripView }
                .filterIsInstance<ProgressiveBlurStripView>()
                .count { it.pureBlur }
        }
        record("main_pureBlurStripCount", mainPureStrips)
        assertTrue("Main screen must have >=2 pure progressive edge blur strips, got $mainPureStrips", mainPureStrips >= 2)

        // Open Settings
        assertNotNull("Tap 设置 button", tapNode { it.desc == "设置" })
        assertTrue("Settings overlay must open", waitUntil(5000) { overlayMode(main) == StudioSpaceOverlay.MODE_SETTINGS })
        SystemClock.sleep(900)
        val settingsNodes = collectA11y()
        val settingsTexts = settingsNodes.mapNotNull { it.text } + settingsNodes.mapNotNull { it.desc }
        assertFalse("Settings must NOT expose 无缝动效", settingsTexts.any { it.contains("无缝动效") || it.contains("相册展开方式") })
        assertFalse("Settings must NOT expose 实时活动演示 (moved to About)", settingsTexts.any { it.contains("实时活动演示") })
        assertTrue("Settings must expose 压缩档位", settingsTexts.any { it.contains("压缩档位") })
        saveShot("v2_settings_open").recycle()

        // Open 压缩档位 single-choice COUI dialog and pick 优先减小体积
        assertNotNull("Tap 压缩档位 row", tapNode { it.desc?.startsWith("压缩档位") == true || it.text == "压缩档位" })
        assertTrue("COUI choice dialog must appear", waitUntil(4000) {
            collectA11y().any { it.text == "优先减小体积" }
        })
        saveShot("v2_settings_coui_dialog").recycle()
        assertNotNull("Pick 优先减小体积", tapNode { it.text == "优先减小体积" || it.desc?.startsWith("优先减小体积") == true })
        SystemClock.sleep(600)
        // Restore to 快速 for clean repeatability
        assertNotNull("Reopen 压缩档位", tapNode { it.desc?.startsWith("压缩档位") == true || it.text == "压缩档位" })
        assertTrue("COUI choice dialog reappears", waitUntil(4000) { collectA11y().any { it.text == "快速" } })
        assertNotNull("Pick 快速", tapNode { it.text == "快速" || it.desc?.startsWith("快速") == true })
        SystemClock.sleep(500)

        // Predictive back cancel -> Settings stays open
        shell("logcat -c")
        predictiveDrag(0.32f, 150, commit = false)
        assertTrue("SurfaceMotion must report back cancel", waitUntil(4000) {
            shell("logcat -d -s SurfaceMotion:D").contains("back cancel")
        })
        SystemClock.sleep(600)
        assertEquals("Cancelled predictive back keeps Settings open", StudioSpaceOverlay.MODE_SETTINGS, overlayMode(main))

        // Predictive back commit -> Settings closes cleanly
        shell("logcat -c")
        predictiveDrag(0.42f, 60, commit = true)
        assertTrue("Settings must close on predictive commit", waitUntil(5000) { overlayMode(main) == StudioSpaceOverlay.MODE_NONE })
        assertTrue("SurfaceMotion must report back commit", shell("logcat -d -s SurfaceMotion:D").contains("back commit"))
        SystemClock.sleep(500)

        // Verify About now hosts 实时活动演示
        assertNotNull("Tap 关于 button", tapNode { it.desc == "关于" })
        assertTrue("About must open and show 实时活动演示", waitUntil(5000) {
            collectA11y().any { it.text == "实时活动演示" }
        })
        saveShot("v2_about_with_live_demo").recycle()
        inst.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        assertTrue("About closes on Back", waitUntil(5000) {
            collectA11y().none { it.text == "实时活动演示" } && collectA11y().any { it.desc == "关于" }
        })
        flushSummary("v2_test01_summary.json")
    }

    @Test(timeout = 180_000)
    fun test02_sameWindowGallery_defaultRaw_dragSelect_rawPrune_cancelAndDeliver() {
        assertTrue("Test requires full photo permission on emulator", SeamlessMotionPrefs.hasFullPhotoPermission(appCtx))
        val main = launchMain()
        // Clear any leftover inputs before starting
        tapNode { it.text == "清空" }
        SystemClock.sleep(400)

        // Open same-window gallery from bottom-right +
        assertNotNull("Tap 添加照片 (+)", tapNode { it.desc == "添加照片" })
        assertTrue("Same-window Gallery overlay must open with 关闭 and DNG tab", waitUntil(6000) {
            val nodes = collectA11y()
            nodes.any { it.desc == "关闭" } && nodes.any { it.desc == "DNG" }
        })
        SystemClock.sleep(900)
        // Must stay inside MainActivity (zero SeamlessHostActivity)
        assertEquals("Only MainActivity may be live (same-window gallery)", 1, liveSet.size)
        assertTrue("MainActivity remains resumed", synchronized(lock) { resumedMap.containsKey(MainActivity::class.java.name) })

        val initialNodes = collectA11y()
        val rawTab = initialNodes.firstOrNull { it.desc == "DNG" }
        val allTab = initialNodes.firstOrNull { it.desc == "全部" }
        assertNotNull("DNG tab exists", rawTab)
        assertNotNull("全部 tab exists", allTab)
        assertTrue("DNG must be selected by default", rawTab!!.selected || rawTab.stateDesc == "已选中")
        assertFalse("全部 must be unselected by default", allTab!!.selected)
        assertTrue("Hint must reflect immediate horizontal swipe", initialNodes.any { it.text == "轻点或横滑即可多选" })
        saveShot("v2_gallery_default_raw").recycle()

        // Switch to 全部 so both RAW and non-DNG JPEG items are visible
        tap(allTab.bounds.centerX().toFloat(), allTab.bounds.centerY().toFloat())
        assertTrue("All tab must load >=3 media cells (DNG + JPEG)", waitUntil(6000) {
            collectA11y().count { it.desc?.startsWith("DNG 文件 ") == true || it.desc?.startsWith("图片 ") == true } >= 3
        })
        SystemClock.sleep(800)
        val beforeDrag = saveShot("v2_gallery_all_before_drag")

        // Find the top row of cells and swipe horizontally starting from 0 selected!
        val cells = collectA11y()
            .filter { (it.desc?.startsWith("DNG 文件 ") == true || it.desc?.startsWith("图片 ") == true) && it.bounds.width() > 80 }
            .sortedWith(compareBy<A11yNode>({ it.bounds.top / 40 }, { it.bounds.left }))
        assertTrue("Need at least 3 cells in grid, got ${cells.size}", cells.size >= 3)
        val rowTop = cells.first().bounds.top
        val firstRow = cells.filter { kotlin.math.abs(it.bounds.top - rowTop) < 60 }.sortedBy { it.bounds.left }
        assertTrue("Need at least 3 cells in first row, got ${firstRow.size}", firstRow.size >= 3)

        val startX = firstRow.first().bounds.centerX().toFloat()
        val endX = firstRow[2].bounds.centerX().toFloat()
        val y = firstRow.first().bounds.centerY().toFloat()
        val dt = SystemClock.uptimeMillis()
        injectMotion(dt, dt, MotionEvent.ACTION_DOWN, startX, y)
        SystemClock.sleep(40)
        var midDrag: Bitmap? = null
        for (i in 1..20) {
            val f = i / 20f
            injectMotion(dt, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, startX + (endX - startX) * f, y)
            if (i == 12) midDrag = saveShot("v2_gallery_cell_lift_mid_drag")
            SystemClock.sleep(16)
        }
        injectMotion(dt, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, endX, y)
        SystemClock.sleep(800)
        val afterDrag = saveShot("v2_gallery_after_drag_rebound")

        val rowRegion = Rect(
            firstRow.first().bounds.left,
            (firstRow.first().bounds.top - 40).coerceAtLeast(0),
            firstRow[2].bounds.right,
            firstRow[2].bounds.bottom + 40,
        )
        val midDiff = midDrag?.let { meanAbsDiff(beforeDrag, it, rowRegion) } ?: 0.0
        record("gallery_zeroSelHorizontalDrag_midDiff", midDiff)
        beforeDrag.recycle()
        midDrag?.recycle()
        afterDrag.recycle()
        assertTrue("Mid-drag frame must visibly move/lift cells (diff=$midDiff)", midDiff > 1.5)

        val afterNodes = collectA11y()
        val cellDebug = afterNodes
            .filter { it.desc?.startsWith("DNG 文件 ") == true || it.desc?.startsWith("图片 ") == true || it.checkable }
            .joinToString(" | ") { "${it.desc}:checkable=${it.checkable},checked=${it.checked},state=${it.stateDesc}" }
        record("gallery_cellA11yAfterDrag", cellDebug)
        val checkedCount = afterNodes.count {
            (it.desc?.startsWith("DNG 文件 ") == true || it.desc?.startsWith("图片 ") == true) && it.checked
        }
        record("gallery_checkedA11yCountAfterZeroSelDrag", checkedCount)
        assertTrue("Zero-selected horizontal swipe must select >=2 cells with real checked a11y state, got $checkedCount", checkedCount >= 2)
        val selectedNonRawBeforePrune = afterNodes.count { it.desc?.startsWith("图片 ") == true && it.checked }
        val selectedRawBeforePrune = afterNodes.count { it.desc?.startsWith("DNG 文件 ") == true && it.checked }
        record("gallery_selectedBeforeRawPrune", "raw=$selectedRawBeforePrune nonRaw=$selectedNonRawBeforePrune")

        // Ensure at least one non-DNG cell is selected before testing RAW filter prune
        if (selectedNonRawBeforePrune == 0) {
            val nonRaw = afterNodes.firstOrNull { it.desc?.startsWith("图片 ") == true && !it.checked }
            assertNotNull("Expected at least one non-DNG JPEG fixture in 全部 tab", nonRaw)
            tap(nonRaw!!.bounds.centerX().toFloat(), nonRaw.bounds.centerY().toFloat())
            SystemClock.sleep(400)
        }
        val countBeforeSwitch = collectA11y().firstOrNull { it.text?.startsWith("已选 ") == true }?.text
        record("gallery_countBeforeRawSwitch", countBeforeSwitch)

        // Switch 全部 -> RAW: non-DNG selected items must be pruned automatically!
        val rawTabNow = collectA11y().first { it.desc == "DNG" }
        tap(rawTabNow.bounds.centerX().toFloat(), rawTabNow.bounds.centerY().toFloat())
        SystemClock.sleep(800)
        val nodesAfterPrune = collectA11y()
        val nonRawVisibleAfterPrune = nodesAfterPrune.count { it.desc?.startsWith("图片 ") == true }
        assertEquals("DNG tab must not display non-DNG items", 0, nonRawVisibleAfterPrune)
        val countAfterSwitch = nodesAfterPrune.firstOrNull { it.text?.startsWith("已选 ") == true }?.text
        record("gallery_countAfterRawSwitch", countAfterSwitch)
        assertTrue("Switching to DNG must prune non-DNG selection ($countBeforeSwitch -> $countAfterSwitch)",
            countAfterSwitch != countBeforeSwitch)
        saveShot("v2_gallery_after_raw_prune").recycle()

        // Tap 关闭 (x) -> must CANCEL (discard selection, nothing imported!)
        assertNotNull("Tap 关闭", tapNode { it.desc == "关闭" })
        assertTrue("Gallery must close on x", waitUntil(5000) { collectA11y().none { it.desc == "关闭" } })
        SystemClock.sleep(600)
        assertFalse("Closing with x must NOT import discarded items", collectA11y().any { it.text?.startsWith("开始压缩") == true })

        // Reopen Gallery, test predictive back cancel, then select 1 RAW item and tap 添加 -> delivers!
        assertNotNull("Reopen Gallery", tapNode { it.desc == "添加照片" })
        assertTrue("Gallery reopens", waitUntil(5000) { collectA11y().any { it.desc == "关闭" } })
        SystemClock.sleep(800)

        shell("logcat -c")
        predictiveDrag(0.32f, 150, commit = false)
        assertTrue("Gallery predictive cancel reports back cancel", waitUntil(4000) {
            shell("logcat -d -s SurfaceMotion:D").contains("back cancel")
        })
        SystemClock.sleep(600)
        assertTrue("Gallery stays open after predictive cancel", collectA11y().any { it.desc == "关闭" })

        // Predictive back COMMIT on Photo Picker must collapse smoothly with zero crash
        // (regression guard for LiquidMetaballGeometry deep-overlap IllegalArgumentException).
        shell("logcat -c")
        predictiveDrag(0.42f, 60, commit = true)
        assertTrue("Gallery predictive commit reports back commit", waitUntil(4000) {
            shell("logcat -d -s SurfaceMotion:D").contains("back commit")
        })
        assertTrue("Gallery closes cleanly on predictive back commit", waitUntil(5000) {
            collectA11y().none { it.desc == "关闭" } && collectA11y().any { it.desc == "添加照片" }
        })
        SystemClock.sleep(500)

        // Reopen Gallery, select 1 RAW item and tap 添加 -> delivers!
        assertNotNull("Reopen Gallery for deliver", tapNode { it.desc == "添加照片" })
        assertTrue("Gallery reopens for deliver", waitUntil(5000) { collectA11y().any { it.desc == "关闭" } })
        SystemClock.sleep(800)

        val rawCell = collectA11y().firstOrNull { it.desc?.startsWith("DNG 文件 ") == true }
        assertNotNull("Expected at least one DNG cell in default DNG tab", rawCell)
        tap(rawCell!!.bounds.centerX().toFloat(), rawCell.bounds.centerY().toFloat())
        assertTrue("Selection count becomes 已选 1 项", waitUntil(3000) { collectA11y().any { it.text == "已选 1 项" } })
        assertNotNull("Tap 添加", tapNode { it.text == "添加" })
        assertTrue("Gallery closes after 添加", waitUntil(5000) { collectA11y().none { it.desc == "关闭" } })
        assertTrue("Main screen imports the delivered DNG item", waitUntil(6000) {
            collectA11y().any { it.text?.startsWith("开始压缩") == true }
        })
        saveShot("v2_main_after_gallery_deliver").recycle()
        flushSummary("v2_test02_summary.json")
    }

    @Test(timeout = 120_000)
    fun test03_lowMotionZeroAnimatorScaleSafety() {
        assertTrue("Test requires full photo permission on emulator", SeamlessMotionPrefs.hasFullPhotoPermission(appCtx))
        val prevScale = shell("settings get global animator_duration_scale").trim().ifBlank { "1.0" }
        try {
            shell("settings put global animator_duration_scale 0")
            SystemClock.sleep(500)
            val main = launchMain()

            // Settings open & close at scale=0
            assertNotNull("Tap 设置 at scale=0", tapNode { it.desc == "设置" })
            assertTrue("Settings opens at scale=0", waitUntil(4000) { overlayMode(main) == StudioSpaceOverlay.MODE_SETTINGS })
            inst.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            assertTrue("Settings closes at scale=0", waitUntil(4000) { overlayMode(main) == StudioSpaceOverlay.MODE_NONE })

            // About open & close at scale=0
            assertNotNull("Tap 关于 at scale=0", tapNode { it.desc == "关于" })
            assertTrue("About opens at scale=0", waitUntil(4000) { collectA11y().any { it.text == "实时活动演示" } })
            inst.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            assertTrue("About closes at scale=0", waitUntil(4000) { collectA11y().none { it.text == "实时活动演示" } })

            // Gallery open, tab switch, and close at scale=0
            assertNotNull("Tap + at scale=0", tapNode { it.desc == "添加照片" })
            assertTrue("Gallery opens at scale=0", waitUntil(5000) { collectA11y().any { it.desc == "关闭" } })
            assertNotNull("Switch to 全部 at scale=0", tapNode { it.desc == "全部" })
            SystemClock.sleep(400)
            assertNotNull("Close Gallery at scale=0", tapNode { it.desc == "关闭" })
            assertTrue("Gallery closes at scale=0", waitUntil(4000) { collectA11y().none { it.desc == "关闭" } })
            flushSummary("v2_test03_summary.json")
        } finally {
            shell("settings put global animator_duration_scale $prevScale")
        }
    }
}
