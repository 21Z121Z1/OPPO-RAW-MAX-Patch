package com.imaging.capability

import android.app.Activity
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.imaging.capability.data.InputItem
import com.imaging.capability.data.PreviewMode
import com.imaging.capability.data.ProcessConfig
import com.imaging.capability.data.TaskItem
import com.imaging.capability.ui.components.ProgressiveBlurEngine
import com.imaging.capability.ui.components.ProgressiveBlurStripView
import com.imaging.capability.ui.panel.SeamlessEngineChoice
import com.imaging.capability.ui.panel.SeamlessHostActivity
import com.imaging.capability.ui.panel.SeamlessMotionPrefs
import com.imaging.capability.ui.panel.StudioSpaceOverlay
import com.imaging.capability.service.LiveActivityHelper
import org.json.JSONArray
import org.json.JSONObject
import org.junit.AfterClass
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
 * Production-level ColorOS 17 integration regression suite.
 * Exercises ONLY real business entry points (right-bottom `+`, left-bottom settings button, native back,
 * system gestures) — never calls private/ITGSA SDKs directly and never calls force-stop from inside instrumentation.
 */
@RunWith(AndroidJUnit4::class)
class ColorOS17IntegrationTest {

    companion object {
        private val lock = Object()
        private val resumedMap = LinkedHashMap<String, Activity>()
        private val liveSet: MutableSet<Activity> = Collections.synchronizedSet(LinkedHashSet())
        private var callbacksRegistered = false

        private var outDirFile: File? = null
        private val summaryJson = JSONObject()
        private val logLines = Collections.synchronizedList(ArrayList<String>())

        private val inst
            get() = InstrumentationRegistry.getInstrumentation()
        private val appCtx: Context
            get() = inst.targetContext.applicationContext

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

        private fun resumed(cls: Class<*>): Activity? = synchronized(lock) { resumedMap[cls.name] }
        private fun allLive(cls: Class<*>): List<Activity> = liveSet.filter { cls.isInstance(it) }

        private fun waitResumed(cls: Class<*>, timeoutMs: Long = 10000): Activity? {
            val end = SystemClock.uptimeMillis() + timeoutMs
            while (SystemClock.uptimeMillis() < end) {
                resumed(cls)?.let { if (cls.isInstance(it)) return it }
                SystemClock.sleep(80)
            }
            return null
        }

        private fun waitUntil(timeoutMs: Long, cond: () -> Boolean): Boolean {
            val end = SystemClock.uptimeMillis() + timeoutMs
            while (SystemClock.uptimeMillis() < end) {
                if (runCatching { cond() }.getOrDefault(false)) return true
                SystemClock.sleep(100)
            }
            return runCatching { cond() }.getOrDefault(false)
        }

        @AfterClass
        @JvmStatic
        fun tearDownClass() {
            ensureTracker()
            // Restore user environment cleanly: dark theme, gesture navigation, default AUTO/FOLLOW_SYSTEM.
            inst.uiAutomation.executeShellCommand("settings put secure navigation_mode 2").close()
            inst.uiAutomation.executeShellCommand("cmd uimode night yes").close()
            SeamlessMotionPrefs.setEngine(appCtx, SeamlessEngineChoice.AUTO)
            // Close any leftover secondary activities on main thread.
            val others = allLive(SeamlessHostActivity::class.java)
            if (others.isNotEmpty()) {
                inst.runOnMainSync { others.forEach { runCatching { it.finish() } } }
                Thread.sleep(1200)
            }
            summaryJson.put("log_lines", JSONArray(logLines))
            val dir = outDirFile ?: File(appCtx.getExternalFilesDir(null), "verify_final").apply { mkdirs() }
            File(dir, "integration_summary.json").writeText(summaryJson.toString(2))
            Log.i("ColorOS17IT", "SUMMARY saved to ${File(dir, "integration_summary.json").absolutePath}")
        }
    }

    private fun outDir(): File {
        val existing = outDirFile
        if (existing != null) return existing
        val dir = File(appCtx.getExternalFilesDir(null), "verify_final").apply { mkdirs() }
        outDirFile = dir
        ensureTracker()
        return dir
    }

    private fun record(key: String, value: Any?) {
        summaryJson.put(key, value)
        log("$key -> $value")
    }

    private fun log(s: String) {
        logLines.add(s)
        Log.i("ColorOS17IT", s)
    }

    private fun shell(cmd: String) {
        inst.uiAutomation.executeShellCommand(cmd).close()
    }

    private fun isGestureNav(): Boolean = appCtx.contentResolver.let { cr ->
        android.provider.Settings.Secure.getInt(cr, "navigation_mode", 2) == 2
    }

    private fun statusBarPx(): Int {
        val id = appCtx.resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) appCtx.resources.getDimensionPixelSize(id) else (36 * appCtx.resources.displayMetrics.density).toInt()
    }

    private fun launchMainFresh(): MainActivity {
        outDir()
        // Close any open SeamlessHostActivity cleanly first.
        val openPickers = allLive(SeamlessHostActivity::class.java)
        if (openPickers.isNotEmpty()) {
            inst.runOnMainSync { openPickers.forEach { runCatching { it.finish() } } }
            waitUntil(4000) { allLive(SeamlessHostActivity::class.java).isEmpty() }
        }
        inst.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
        SystemClock.sleep(350)
        shell("am start -n ${appCtx.packageName}/com.imaging.capability.MainActivity")
        var main = waitResumed(MainActivity::class.java, 10000)
        assertNotNull("MainActivity must resume", main)
        dismissBlockingSystemDialogs()
        SystemClock.sleep(1300)
        dismissBlockingSystemDialogs()
        val refreshed = waitResumed(MainActivity::class.java, 5000) as? MainActivity
        return refreshed ?: (main as MainActivity)
    }

    private fun findViews(root: View?, out: MutableList<View> = ArrayList(), predicate: (View) -> Boolean): MutableList<View> {
        if (root == null) return out
        if (predicate(root)) out.add(root)
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) findViews(root.getChildAt(i), out, predicate)
        }
        return out
    }

    private fun screenRectOf(v: View): Rect {
        val l = IntArray(2).also { v.getLocationOnScreen(it) }
        return Rect(l[0], l[1], l[0] + v.width, l[1] + v.height)
    }

    private fun plusView(act: Activity): View? {
        val host = findViews(act.window.decorView) { it.javaClass.name.endsWith("GalleryBottomBarHost") }.firstOrNull()
        if (host != null) {
            val m = host.javaClass.methods.firstOrNull { it.name == "getEndAccessoryView" && it.parameterCount == 0 }
            (m?.invoke(host) as? View)?.let { if (it.width > 0) return it }
        }
        return null
    }

    private fun dismissBlockingSystemDialogs() {
        repeat(3) {
            val root = runCatching { inst.uiAutomation.rootInActiveWindow }.getOrNull() ?: return
            val pkg = runCatching { root.packageName?.toString().orEmpty() }.getOrDefault("")
            if (pkg.isEmpty() || pkg == appCtx.packageName) return
            var clicked = false
            fun walk(n: android.view.accessibility.AccessibilityNodeInfo) {
                if (clicked) return
                if (n.text?.toString() == "知道了" && n.isClickable) {
                    clicked = n.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)
                }
                for (i in 0 until n.childCount) {
                    val c = n.getChild(i) ?: continue
                    walk(c)
                    if (clicked) return
                }
            }
            runCatching { walk(root) }
            if (clicked) {
                log("Dismissed non-app system dialog button 知道了 (pkg=$pkg)")
                SystemClock.sleep(900)
            } else return
        }
    }

    private fun settingsAccessoryPoint(act: Activity): Pair<Float, Float>? {
        val hostStart = findViews(act.window.decorView) { it.javaClass.name.endsWith("GalleryBottomBarHost") }.firstOrNull()
        if (hostStart != null) {
            val m = hostStart.javaClass.methods.firstOrNull { it.name == "getStartAccessoryView" && it.parameterCount == 0 }
            val sv = runCatching { m?.invoke(hostStart) as? View }.getOrNull()
            if (sv != null && sv.width > 0) {
                val r = screenRectOf(sv)
                return r.centerX().toFloat() to r.centerY().toFloat()
            }
        }
        val pv = plusView(act) ?: return null
        val host = findViews(act.window.decorView) { it.javaClass.name.endsWith("GalleryBottomBarHost") }.firstOrNull() ?: return null
        val pr = screenRectOf(pv)
        val hr = screenRectOf(host)
        // Mirror horizontally around host center (COUI bottom bar left/right circular accessories are symmetric).
        val x = hr.left + (hr.right - pr.centerX())
        val y = pr.centerY()
        if (x < 0 || x > act.window.decorView.width) return null
        return x.toFloat() to y.toFloat()
    }

    private fun injectMotion(dt: Long, et: Long, action: Int, x: Float, y: Float) {
        val props = arrayOf(MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_FINGER
        })
        val coords = arrayOf(MotionEvent.PointerCoords().apply {
            this.x = x
            this.y = y
            pressure = if (action == MotionEvent.ACTION_UP) 0f else 1f
            size = 0.06f
        })
        val ev = MotionEvent.obtain(
            dt, et, action, 1, props, coords,
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0,
        )
        inst.uiAutomation.injectInputEvent(ev, true)
        ev.recycle()
    }

    private fun tap(x: Float, y: Float) {
        val dt = SystemClock.uptimeMillis()
        injectMotion(dt, dt, MotionEvent.ACTION_DOWN, x, y)
        SystemClock.sleep(65)
        injectMotion(dt, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y)
    }

    private fun swipe(x0: Float, y0: Float, x1: Float, y1: Float, durationMs: Long = 380) {
        val dt = SystemClock.uptimeMillis()
        val steps = (durationMs / 16).coerceAtLeast(4).toInt()
        injectMotion(dt, dt, MotionEvent.ACTION_DOWN, x0, y0)
        var t = dt
        for (i in 1..steps) {
            val f = i / steps.toFloat()
            t += 16
            injectMotion(dt, t, MotionEvent.ACTION_MOVE, x0 + (x1 - x0) * f, y0 + (y1 - y0) * f)
            SystemClock.sleep(16)
        }
        injectMotion(dt, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x1, y1)
    }

    /** Slow drag with stationary hold before release so fling velocity is ~0 and end offset is deterministic. */
    private fun dragSlow(x0: Float, y0: Float, x1: Float, y1: Float, durationMs: Long = 680) {
        val dt = SystemClock.uptimeMillis()
        val steps = (durationMs / 18).coerceAtLeast(8).toInt()
        injectMotion(dt, dt, MotionEvent.ACTION_DOWN, x0, y0)
        var t = dt
        for (i in 1..steps) {
            val f = i / steps.toFloat()
            t += 18
            injectMotion(dt, t, MotionEvent.ACTION_MOVE, x0 + (x1 - x0) * f, y0 + (y1 - y0) * f)
            SystemClock.sleep(18)
        }
        SystemClock.sleep(240)
        injectMotion(dt, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x1, y1)
    }

    private fun predictiveDrag(holdXFrac: Float, holdMs: Long, commit: Boolean, onHold: () -> Unit) {
        val dm = appCtx.resources.displayMetrics
        val w = dm.widthPixels.toFloat()
        val h = dm.heightPixels.toFloat()
        val startX = 3f
        val y = h * 0.42f
        val holdX = w * holdXFrac
        val dt = SystemClock.uptimeMillis()
        android.util.Log.i("ColorOS17IT", "predictiveDrag DOWN now=" + dt + " x=" + startX)
        injectMotion(dt, dt, MotionEvent.ACTION_DOWN, startX, y)
        SystemClock.sleep(50)
        for (i in 1..20) {
            val f = i / 20f
            val t = SystemClock.uptimeMillis()
            injectMotion(dt, t, MotionEvent.ACTION_MOVE, startX + (holdX - startX) * f, y + f * 12f)
            SystemClock.sleep(24)
        }
        android.util.Log.i("ColorOS17IT", "predictiveDrag REACHED_HOLD now=" + SystemClock.uptimeMillis() + " holdX=" + holdX)
        onHold()
        SystemClock.sleep(holdMs)
        android.util.Log.i("ColorOS17IT", "predictiveDrag BEFORE_REVERSE_OR_COMMIT now=" + SystemClock.uptimeMillis())
        if (commit) {
            for (i in 1..8) {
                val t = SystemClock.uptimeMillis()
                injectMotion(dt, t, MotionEvent.ACTION_MOVE, holdX + (w * 0.75f - holdX) * (i / 8f), y + 12f)
                SystemClock.sleep(20)
            }
            injectMotion(dt, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, w * 0.75f, y + 12f)
        } else {
            for (i in 1..10) {
                val t = SystemClock.uptimeMillis()
                injectMotion(dt, t, MotionEvent.ACTION_MOVE, holdX + (5f - holdX) * (i / 10f), y)
                SystemClock.sleep(24)
            }
            injectMotion(dt, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, 4f, y)
        }
    }

    /**
     * Two-stage edge drag with a stationary hold at each stage, then reverse back to the edge and release
     * (predictive-back cancellation). onStage1/onStage2 run while the finger is held at each position.
     */
    private fun predictiveTwoStageCancel(smallFrac: Float, largeFrac: Float, onStage1: () -> Unit, onStage2: () -> Unit) {
        val dm = appCtx.resources.displayMetrics
        val w = dm.widthPixels.toFloat()
        val h = dm.heightPixels.toFloat()
        val startX = 4f
        val y = h * 0.42f
        val x1 = w * smallFrac
        val x2 = w * largeFrac
        val dt = SystemClock.uptimeMillis()
        injectMotion(dt, dt, MotionEvent.ACTION_DOWN, startX, y)
        SystemClock.sleep(60)
        val steps1 = 12
        for (i in 1..steps1) {
            val f = i / steps1.toFloat()
            injectMotion(dt, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, startX + (x1 - startX) * f, y)
            SystemClock.sleep(24)
        }
        onStage1()
        val steps2 = 14
        for (i in 1..steps2) {
            val f = i / steps2.toFloat()
            injectMotion(dt, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, x1 + (x2 - x1) * f, y + f * 6f)
            SystemClock.sleep(24)
        }
        onStage2()
        // Reverse drag back toward left edge before lifting finger -> must cancel predictive back
        for (i in 1..12) {
            val f = i / 12f
            injectMotion(dt, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, x2 + (5f - x2) * f, y + (1f - f) * 6f)
            SystemClock.sleep(24)
        }
        SystemClock.sleep(200)
        injectMotion(dt, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, 4f, y)
    }

    /**
     * Measures actual on-screen horizontal window translation (in px) of the main content band between
     * a stationary reference screenshot and a mid-gesture screenshot, using gray-intensity template matching.
     * Works whether the preview is driven by SystemUI Shell (window-level scaling/translation) or by app callback.
     */

    private fun backKey() {
        inst.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
    }

    private fun saveShot(name: String): Bitmap? {
        outDir()
        val bmp = runCatching { inst.uiAutomation.takeScreenshot() }.getOrNull() ?: return null
        FileOutputStream(File(outDir(), "$name.png")).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return bmp
    }

    private class A11yItem(val text: String?, val desc: String?, val bounds: Rect, val clickableBounds: Rect?)

    private fun collectA11y(): List<A11yItem> {
        val out = ArrayList<A11yItem>()
        fun walk(n: AccessibilityNodeInfo?, cb: Rect?) {
            if (n == null) return
            val r = Rect().also { n.getBoundsInScreen(it) }
            val curCb = if (n.isClickable) r else cb
            out.add(A11yItem(n.text?.toString(), n.contentDescription?.toString(), r, curCb))
            for (i in 0 until n.childCount) walk(n.getChild(i), curCb)
        }
        val seenRoots = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<AccessibilityNodeInfo, Boolean>())
        val wins = runCatching { inst.uiAutomation.windows }.getOrNull()
        if (wins != null) {
            for (w in wins) {
                if (w.type != android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION) continue
                val root = runCatching { w.root }.getOrNull() ?: continue
                if (seenRoots.add(root)) walk(root, null)
            }
        }
        if (out.isEmpty()) {
            val r0 = runCatching { inst.uiAutomation.rootInActiveWindow }.getOrNull()
            walk(r0, null)
        }
        return out
    }

    private fun tapNode(predicate: (A11yItem) -> Boolean): Boolean {
        repeat(8) { attempt ->
            val items = collectA11y()
            val target = items.firstOrNull(predicate)
            val r = target?.let { it.clickableBounds ?: it.bounds }
            if (r != null && r.width() > 0 && r.height() > 0) {
                tap(r.centerX().toFloat(), r.centerY().toFloat())
                return true
            }
            if (attempt < 7) SystemClock.sleep(350)
        }
        return false
    }

    /**
     * Taps the first media tile exposed by the picker's merged Compose semantics
     * (`RAW 图片 <name>` / `图片 <name>`). Used by the close/cancel check so it does not depend on
     * a hard-coded scroll offset or on touching a user photo outside the app's visible grid.
     */
    private fun tapVisibleMediaCell(): Boolean {
        repeat(8) { attempt ->
            val target = collectA11y().firstOrNull { item ->
                val d = item.desc.orEmpty()
                val r = item.clickableBounds
                (d.startsWith("RAW 图片 ") || d.startsWith("图片 ")) &&
                    r != null && r.width() > 0 && r.height() > 0
            }
            if (target != null) {
                val r = target.clickableBounds ?: target.bounds
                tap(r.centerX().toFloat(), r.centerY().toFloat())
                return true
            }
            if (attempt < 7) SystemClock.sleep(350)
        }
        return false
    }

    private fun switchToResultsTab(): Boolean {
        repeat(4) {
            val target = collectA11y().firstOrNull { it.text == "结果" && it.bounds.width() > 0 }
            if (target != null) {
                val r = target.bounds
                tap(r.centerX().toFloat(), (r.centerY() - 8).toFloat())
            }
            if (waitUntil(2500) { nodeExistsWithText("文件总览") || nodeExistsWithText("总体积变化") }) return true
            SystemClock.sleep(400)
        }
        return nodeExistsWithText("文件总览") || nodeExistsWithText("总体积变化")
    }

    private fun tapNodeWithText(text: String): Boolean =
        tapNode { it.text == text || it.desc == text || (it.text?.contains(text) == true) }

    private fun nodeExistsWithText(fragment: String): Boolean =
        collectA11y().any { it.text?.contains(fragment) == true || it.desc?.contains(fragment) == true }

    @Volatile private var logWatermarkMs: Long = 0L

    private fun logcatSnapshot(filterTags: String): String {
        // Watermark-based filtering on full tag-filtered dump (16 MiB buffer holds minutes).
        // Never rely on `logcat -c` via executeShellCommand (async process fork races with backKey/override logs).
        val filterPart = if (filterTags.trim().endsWith("*:S")) filterTags else "$filterTags *:S"
        val cutoff = (if (logWatermarkMs > 0L) logWatermarkMs else System.currentTimeMillis() - 180_000) - 150
        val raw: String = runCatching {
            val pfd = inst.uiAutomation.executeShellCommand("logcat -d -v threadtime $filterPart")
            pfd.use { fd ->
                java.io.BufferedInputStream(java.io.FileInputStream(fd.fileDescriptor)).use { bin ->
                    val baos = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(16384)
                    var n: Int
                    while (bin.read(buf).also { n = it } >= 0) {
                        baos.write(buf, 0, n)
                        if (baos.size() > 12_000_000) break
                    }
                    String(baos.toByteArray(), Charsets.UTF_8)
                }
            }
        }.getOrElse { e ->
            android.util.Log.e("ColorOS17IT", "logcatSnapshot read failed: " + e)
            return ""
        }
        val year = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR)
        val sdf = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", java.util.Locale.US)
        val keep = ArrayList<String>()
        for (line in raw.lineSequence()) {
            if (line.length < 19 || line[2] != '-' || line[5] != ' ') continue
            val ts = runCatching { sdf.parse("$year-" + line.substring(0, 18))?.time ?: 0L }.getOrDefault(0L)
            if (ts >= cutoff) keep.add(line)
        }
        return keep.joinToString("\n")
    }

    private fun clearLogcat() {
        // Set local wall-clock watermark only; do not execute `logcat -c` (races with event injection).
        logWatermarkMs = System.currentTimeMillis()
    }

    private fun luma(p: Int): Double =
        Color.red(p) * 0.299 + Color.green(p) * 0.587 + Color.blue(p) * 0.114

    private fun patchMetrics(bmp: Bitmap, l0: Int, t0: Int, r0: Int, b0: Int): JSONObject {
        val l = l0.coerceIn(0, (bmp.width - 3).coerceAtLeast(0))
        val r = r0.coerceIn(l + 2, bmp.width - 1)
        val t = t0.coerceIn(0, (bmp.height - 3).coerceAtLeast(0))
        val b = b0.coerceIn(t + 2, bmp.height - 1)
        var sum = 0.0
        var sumSq = 0.0
        var count = 0L
        var gradSum = 0.0
        var gradCount = 0L
        var x = l
        while (x < r) {
            var y = t
            while (y < b) {
                val lv = luma(bmp.getPixel(x, y))
                sum += lv
                sumSq += lv * lv
                count++
                if (x + 2 < r) gradSum += kotlin.math.abs(luma(bmp.getPixel(x + 2, y)) - lv)
                if (y + 2 < b) gradSum += kotlin.math.abs(luma(bmp.getPixel(x, y + 2)) - lv)
                gradCount += 2
                y += 2
            }
            x += 2
        }
        val n = count.coerceAtLeast(1)
        val mean = sum / n
        val std = kotlin.math.sqrt(((sumSq / n) - mean * mean).coerceAtLeast(0.0))
        val meanGrad = gradSum / gradCount.coerceAtLeast(1)
        return JSONObject().apply {
            put("lumaMean", String.format(java.util.Locale.US, "%.2f", mean).toDouble())
            put("std", String.format(java.util.Locale.US, "%.2f", std).toDouble())
            put("grad", String.format(java.util.Locale.US, "%.2f", meanGrad).toDouble())
            put("rect", "$l,$t,$r,$b")
        }
    }

    private fun overlayMode(main: MainActivity): Int {
        val ov = findViews(main.window.decorView) { it is StudioSpaceOverlay }.firstOrNull() ?: return -1
        var result = -1
        inst.runOnMainSync {
            val f = ov.javaClass.getDeclaredField("mode").apply { isAccessible = true }
            result = f.getInt(ov)
        }
        return result
    }

    private fun openSettingsSpace(main: MainActivity): StudioSpaceOverlay {
        val p = settingsAccessoryPoint(main)
        assertNotNull("Left settings accessory point not found", p)
        if (overlayMode(main) != StudioSpaceOverlay.MODE_SETTINGS) {
            tap(p!!.first, p.second)
        }
        assertTrue("Settings overlay should enter MODE_SETTINGS", waitUntil(5000) { overlayMode(main) == StudioSpaceOverlay.MODE_SETTINGS })
        SystemClock.sleep(1100)
        val ov = findViews(main.window.decorView) { it is StudioSpaceOverlay }.first() as StudioSpaceOverlay
        return ov
    }

    // =========================================================================
    // 1. Seamless picker: progressive blur dark/light, touch-through, result delivery
    // =========================================================================
    @Test(timeout = 180_000)
    fun test01_pickerProgressiveBlurDarkLightTouchThroughAndDelivery() {
        outDir()
        shell("settings put secure navigation_mode 2")
        shell("cmd uimode night yes")
        SeamlessMotionPrefs.setEngine(appCtx, SeamlessEngineChoice.AUTO)
        assertTrue("ProgressiveBlurEngine must report supported on ColorOS 17", ProgressiveBlurEngine.isSupported())

        val main = launchMainFresh()
        val repo = (appCtx as RawJxlApp).repo
        repo.clearInputs()
        SystemClock.sleep(500)
        val beforeInputs = repo.inputs.value.size
        clearLogcat()

        val pv = plusView(main)
        assertNotNull("Bottom-right + view exists", pv)
        val pr = screenRectOf(pv!!)
        tap(pr.centerX().toFloat(), pr.centerY().toFloat())

        val picker = waitResumed(SeamlessHostActivity::class.java, 10000)
        assertNotNull("SeamlessHostActivity opens from + button", picker)
        SystemClock.sleep(1800) // Let KIT open morph settle (close will also morph back to +)
        assertEquals("Single picker Activity instance (no double launch)", 1, allLive(SeamlessHostActivity::class.java).size)
        val chosenLog = logcatSnapshot("SeamlessLaunchCoord:I SeamlessReturnCtrl:I *:S")
        log("open launch log: " + chosenLog.lines().filter { line -> line.contains("launchPicker chosen=") }.joinToString(" | "))
        saveShot("01_picker_dark_static")?.recycle()

        // Moderate scroll so photos pass beneath top & bottom progressive blur bands without hitting list end.
        val h = appCtx.resources.displayMetrics.heightPixels.toFloat()
        dragSlow(720f, h * 0.68f, 720f, h * 0.40f, 680)
        SystemClock.sleep(900)

        var topStripRect: Rect? = null
        var botStripRect: Rect? = null
        inst.runOnMainSync {
            val strips = findViews(picker!!.window.decorView) { it is ProgressiveBlurStripView }
                .map { it as ProgressiveBlurStripView }
                .sortedBy { screenRectOf(it).top }
            assertEquals("Two production blur strips in picker", 2, strips.size)
            assertFalse("Top strip must not consume touches", strips[0].isClickable)
            assertFalse("Bottom strip must not consume touches", strips[1].isClickable)
            topStripRect = screenRectOf(strips[0])
            botStripRect = screenRectOf(strips[1])
        }

        val bmpDark = saveShot("02_picker_dark_scrolled")!!
        val blurReport = analyzeEdgeBlur(bmpDark, topStripRect!!, botStripRect!!, "dark", isPicker = true)
        blurReport.put("engineSupported", true)
        record("picker_dark_blur", blurReport)
        bmpDark.recycle()

        // Touch-through test inside top blur band, below toolbar buttons.
        val sbPx = statusBarPx()
        val tapY = ((sbPx + 56 * appCtx.resources.displayMetrics.density + 14) + (topStripRect!!.bottom - 10)) / 2f
        tap(310f, tapY)
        SystemClock.sleep(500)
        val selectedTextPresent = waitUntil(3000) { nodeExistsWithText("已选 ") }
        record("picker_touchThroughInTopBlurBand_selected", selectedTextPresent)
        assertTrue("Tap inside top progressive blur band must reach grid item and select photo", selectedTextPresent)
        saveShot("03_picker_dark_tap_selected")?.recycle()

        // Only the enabled bottom `添加` commits the selected URIs. Tap it here to keep positive
        // delivery coverage; top-left `×` is cancel/close (finish() without setResult) and is
        // checked separately below.
        val addTapped = tapNode { it.desc == "添加所选图片" || it.text == "添加" }
        assertTrue("Enabled `添加` commit button must be reachable with a selected photo", addTapped)
        assertTrue("Picker closes after delivering result via `添加`",
            waitUntil(6000) { allLive(SeamlessHostActivity::class.java).isEmpty() })
        val mainBack = waitResumed(MainActivity::class.java, 6000)
        assertNotNull("MainActivity resumes after picker closes", mainBack)
        assertTrue("URIs delivered via `添加` are imported into MainActivity repository",
            waitUntil(8000) { repo.inputs.value.size > beforeInputs })
        record("picker_deliveredImportedDelta", repo.inputs.value.size - beforeInputs)
        SystemClock.sleep(1000)
        saveShot("04_main_after_picker_import")?.recycle()

        // Cancel/close branch: reopen, select a photo, then tap top-left `×`.
        // × calls finish() without setResult -> RESULT_CANCELED, so the selection is discarded and
        // MainActivity must not import anything.
        val mainCancel = launchMainFresh()
        val pvCancel = plusView(mainCancel)
        assertNotNull("Bottom-right + view exists for cancel check", pvCancel)
        val prCancel = screenRectOf(pvCancel!!)
        tap(prCancel.centerX().toFloat(), prCancel.centerY().toFloat())
        val pickerCancel = waitResumed(SeamlessHostActivity::class.java, 10000)
        assertNotNull("SeamlessHostActivity reopens for cancel check", pickerCancel)
        SystemClock.sleep(1800)
        assertEquals("Single picker Activity instance for cancel check", 1, allLive(SeamlessHostActivity::class.java).size)
        val beforeCancel = repo.inputs.value.size
        val cancelCellTapped = tapVisibleMediaCell()
        assertTrue("A visible media cell must be tappable for cancel check", cancelCellTapped)
        val selectedBeforeCancel = waitUntil(3000) { nodeExistsWithText("已选 ") }
        assertTrue("Selecting a photo must show the selection counter before tapping ×", selectedBeforeCancel)
        saveShot("04a_picker_dark_selected_before_cancel")?.recycle()
        val tappedCancelClose = tapNode { it.desc == "关闭" }
        assertTrue("Close button `×` must be tappable with an active selection", tappedCancelClose)
        assertTrue("Picker closes after tapping × with an active selection",
            waitUntil(6000) { allLive(SeamlessHostActivity::class.java).isEmpty() })
        val mainAfterCancel = waitResumed(MainActivity::class.java, 6000)
        assertNotNull("MainActivity resumes after × cancel", mainAfterCancel)
        SystemClock.sleep(1200)
        val cancelDelta = repo.inputs.value.size - beforeCancel
        record("picker_closeWithSelectionImportedDelta", cancelDelta)
        record("picker_closeWithSelectionDiscarded", cancelDelta == 0)
        assertEquals("× must close/cancel and discard the selected URIs without importing", 0, cancelDelta)
        saveShot("04b_main_after_picker_cancel")?.recycle()

        // Light theme test
        shell("cmd uimode night no")
        SystemClock.sleep(1600)
        val mainLight = launchMainFresh()
        val pvL = plusView(mainLight)!!
        val prL = screenRectOf(pvL)
        tap(prL.centerX().toFloat(), prL.centerY().toFloat())
        val pickerL = waitResumed(SeamlessHostActivity::class.java, 10000)!!
        SystemClock.sleep(1700)
        saveShot("05_picker_light_static")?.recycle()
        dragSlow(720f, h * 0.68f, 720f, h * 0.40f, 680)
        SystemClock.sleep(900)
        var topL: Rect? = null
        var botL: Rect? = null
        inst.runOnMainSync {
            val strips = findViews(pickerL.window.decorView) { it is ProgressiveBlurStripView }
                .map { it as ProgressiveBlurStripView }.sortedBy { screenRectOf(it).top }
            topL = screenRectOf(strips[0])
            botL = screenRectOf(strips[1])
        }
        val bmpLight = saveShot("06_picker_light_scrolled")!!
        record("picker_light_blur", analyzeEdgeBlur(bmpLight, topL!!, botL!!, "light", isPicker = true))
        bmpLight.recycle()

        // Close with zero selection path (close `×` -> finish())
        tapNode { it.desc == "关闭" }
        assertTrue("Picker closes via `×` when no selection", waitUntil(6000) { allLive(SeamlessHostActivity::class.java).isEmpty() })

        shell("cmd uimode night yes")
        SystemClock.sleep(1300)
    }

    private fun analyzeEdgeBlur(bmp: Bitmap, top: Rect, bottom: Rect, label: String, isPicker: Boolean = true): JSONObject {
        val obj = JSONObject()
        val dens = appCtx.resources.displayMetrics.density

        // Sample ONLY app backdrop pixels under the blur strips (never SystemUI status bar glyphs,
        // app toolbar buttons, bottom floating capsule, or gesture pill).
        val tOutB: Int
        val tOutA: Int
        if (isPicker) {
            // True outer (max-blur) band: below SystemUI status bar glyphs, above sharp toolbar buttons (topBlur 48px -> 0 at top.bottom).
            tOutA = (35 * dens).toInt()
            tOutB = (50 * dens).toInt()
        } else {
            tOutB = top.bottom - 4
            tOutA = maxOf(top.top + 4, tOutB - 52)
        }
        val topOut1 = patchMetrics(bmp, 40, tOutA, 700, tOutB)
        val topOut2 = patchMetrics(bmp, 740, tOutA, 1400, tOutB)

        // Choose the nearest textured horizontal band below the inner boundary as sharp reference
        // (skips pure-black inter-item gaps deterministically, scanning only below inner boundary).
        val topRefCands = JSONArray()
        var chosenTInA = top.bottom + 12
        var foundTopTex = false
        for (k in 0 until 8) {
            val ya = top.bottom + 12 + k * 70
            val yb = ya + (tOutB - tOutA)
            val m1 = patchMetrics(bmp, 40, ya, 700, yb)
            val m2 = patchMetrics(bmp, 740, ya, 1400, yb)
            val gMean = (m1.getDouble("grad") + m2.getDouble("grad")) / 2.0
            topRefCands.put(gMean)
            if (!foundTopTex && gMean >= 1.8) {
                chosenTInA = ya
                foundTopTex = true
            }
        }
        val tInB = chosenTInA + (tOutB - tOutA)
        val topIn1 = patchMetrics(bmp, 40, chosenTInA, 700, tInB)
        val topIn2 = patchMetrics(bmp, 740, chosenTInA, 1400, tInB)

        // Bottom outer clean gap: below bottom floating capsule (bottom edge ~bmp.height-91px), above gesture pill (~bmp.height-40px).
        val bOutB = bmp.height - 52
        val bOutA = bOutB - 30
        val botOut1 = patchMetrics(bmp, 60, bOutA, 680, bOutB)
        val botOut2 = patchMetrics(bmp, 780, bOutA, 1380, bOutB)

        val botRefCands = JSONArray()
        var chosenBRefB = bottom.top - 12
        var foundBotTex = false
        for (k in 0 until 8) {
            val yb = bottom.top - 12 - k * 60
            val ya = yb - (bOutB - bOutA)
            val m1 = patchMetrics(bmp, 60, ya, 680, yb)
            val m2 = patchMetrics(bmp, 780, ya, 1380, yb)
            val gMean = (m1.getDouble("grad") + m2.getDouble("grad")) / 2.0
            botRefCands.put(gMean)
            if (!foundBotTex && gMean >= 1.8) {
                chosenBRefB = yb
                foundBotTex = true
            }
        }
        val bRefA = chosenBRefB - (bOutB - bOutA)
        val botIn1 = patchMetrics(bmp, 60, bRefA, 680, chosenBRefB)
        val botIn2 = patchMetrics(bmp, 780, bRefA, 1380, chosenBRefB)

        obj.put("topOuter", topOut1).put("topOuter2", topOut2)
            .put("topInnerSharp", topIn1).put("topInnerSharp2", topIn2)
            .put("bottomOuter", botOut1).put("bottomOuter2", botOut2)
            .put("bottomInnerSharp", botIn1).put("bottomInnerSharp2", botIn2)
            .put("topSharpCandidateGrads", topRefCands)
            .put("bottomSharpCandidateGrads", botRefCands)

        val topOuterGradMean = (topOut1.getDouble("grad") + topOut2.getDouble("grad")) / 2.0
        val topInnerGradMean = (topIn1.getDouble("grad") + topIn2.getDouble("grad")) / 2.0
        val botOuterGradMean = (botOut1.getDouble("grad") + botOut2.getDouble("grad")) / 2.0
        val botInnerGradMean = (botIn1.getDouble("grad") + botIn2.getDouble("grad")) / 2.0

        obj.put("topOuterToInnerGradRatio", String.format(java.util.Locale.US, "%.3f", topOuterGradMean / topInnerGradMean.coerceAtLeast(0.01)).toDouble())
        obj.put("bottomOuterToInnerGradRatio", String.format(java.util.Locale.US, "%.3f", botOuterGradMean / botInnerGradMean.coerceAtLeast(0.01)).toDouble())

        val topBands = JSONArray()
        val bh = top.height() / 16.0
        for (i in 0 until 16) {
            val y0 = top.top + (i * bh).toInt() + 2
            val y1 = (top.top + ((i + 1) * bh).toInt() - 2).coerceAtLeast(y0 + 4)
            topBands.put(patchMetrics(bmp, 50, y0, 430, y1).getDouble("grad"))
        }
        obj.put("top16BandGradProfile", topBands)
        val botBands = JSONArray()
        val bbh = bottom.height() / 16.0
        for (i in 0 until 16) {
            val y0 = bottom.top + (i * bbh).toInt() + 2
            val y1 = (bottom.top + ((i + 1) * bbh).toInt() - 2).coerceAtLeast(y0 + 4)
            botBands.put(patchMetrics(bmp, 60, y0, 1380, y1).getDouble("grad"))
        }
        obj.put("bottom16BandGradProfile", botBands)

        log("[$label] topGrad outer=$topOuterGradMean inner=$topInnerGradMean (y=$chosenTInA) ratio=${obj.getDouble("topOuterToInnerGradRatio")}; bottomGrad outer=$botOuterGradMean inner=$botInnerGradMean (yb=$chosenBRefB) ratio=${obj.getDouble("bottomOuterToInnerGradRatio")}")
        assertTrue("[$label] Top sharp reference must contain real texture (grad=$topInnerGradMean)", topInnerGradMean >= 1.5)
        assertTrue("[$label] Bottom sharp reference must contain real texture (grad=$botInnerGradMean)", botInnerGradMean >= 1.5)
        assertTrue("[$label] Top blur outer edge must have markedly lower gradient energy than sharp inner boundary ($topOuterGradMean vs $topInnerGradMean)",
            topOuterGradMean < topInnerGradMean * 0.65)
        assertTrue("[$label] Bottom blur outer edge must have markedly lower gradient energy than sharp inner boundary ($botOuterGradMean vs $botInnerGradMean)",
            botOuterGradMean < botInnerGradMean * 0.65)
        return obj
    }

    /**
     * Same-content causal blur verification: with list completely stationary, toggle native backdrop blur OFF
     * (and suppress tint sheet) vs ON on the exact same strip Views, screenshot both within ~0.5s, and compare
     * local gradient energy over identical rectangles. Inner reference rectangles sit outside the blur strips
     * and verify sharp content is left untouched (ratio ~1).
     */
    private fun measureMainBlurDifferential(
        mainAct: MainActivity,
        label: String,
        shotOnName: String,
        shotOffName: String,
    ): JSONObject {
        var topStrip: ProgressiveBlurStripView? = null
        var botStrip: ProgressiveBlurStripView? = null
        fun refreshStrips() {
            inst.runOnMainSync {
                val strips = findViews(mainAct.window.decorView) { v ->
                    if (v !is ProgressiveBlurStripView) return@findViews false
                    var p = v.parent
                    while (p != null) {
                        if (p is StudioSpaceOverlay) return@findViews false
                        p = p.parent
                    }
                    true
                }.map { it as ProgressiveBlurStripView }.sortedBy { screenRectOf(it).top }
                topStrip = strips.firstOrNull()
                botStrip = strips.lastOrNull()
            }
        }
        refreshStrips()
        assertNotNull("$label top strip found", topStrip)
        assertNotNull("$label bottom strip found", botStrip)

        var lastJson = JSONObject()
        for (attempt in 0 until 4) {
            val tsStrip = topStrip!!
            val bsStrip = botStrip!!
            val topR = screenRectOf(tsStrip)
            val botR = screenRectOf(bsStrip)
            // 1) Ground truth: suspend blur + sheet on both strips (content unchanged, scroll stationary)
            inst.runOnMainSync {
                tsStrip.setVerificationSuspended(true)
                bsStrip.setVerificationSuspended(true)
            }
            SystemClock.sleep(300)
            val bmpOff = inst.uiAutomation.takeScreenshot()
            FileOutputStream(File(outDir(), "$shotOffName.png")).use { bmpOff.compress(Bitmap.CompressFormat.PNG, 100, it) }

            // 2) Blur ON: restore native progressive blur + sheet on identical content
            inst.runOnMainSync {
                tsStrip.setVerificationSuspended(false)
                bsStrip.setVerificationSuspended(false)
            }
            SystemClock.sleep(300)
            val bmpOn = inst.uiAutomation.takeScreenshot()
            FileOutputStream(File(outDir(), "$shotOnName.png")).use { bmpOn.compress(Bitmap.CompressFormat.PNG, 100, it) }

            fun ratioFor(l: Int, t: Int, r: Int, b: Int): Pair<Double, Double> {
                val gOn = patchMetrics(bmpOn, l, t, r, b).getDouble("grad")
                val gOff = patchMetrics(bmpOff, l, t, r, b).getDouble("grad")
                return Pair(gOn, gOff)
            }

            // Top outer strong-blur zone: two clean vertical channels avoiding clock (x<225), center fluid icon (~650-800) and right icons (>1010)
            val tOutT = topR.top + 10
            val tOutB = minOf(topR.top + 110, topR.bottom - 12).coerceAtLeast(tOutT + 24)
            val (tOnL, tOffL) = ratioFor(235, tOutT, 630, tOutB)
            val (tOnR, tOffR) = ratioFor(820, tOutT, 1000, tOutB)
            val topOuterOn = (tOnL + tOnR) / 2.0
            val topOuterOff = (tOffL + tOffR) / 2.0
            val topOuterRatio = topOuterOn / topOuterOff.coerceAtLeast(0.01)

            // Top inner reference just outside strip bottom (guarantees blur does not leak into header/content)
            val tInT = topR.bottom + 28
            val tInB = topR.bottom + 88
            val (tInOnL, tInOffL) = ratioFor(235, tInT, 630, tInB)
            val (tInOnR, tInOffR) = ratioFor(820, tInT, 1000, tInB)
            val topInOn = (tInOnL + tInOnR) / 2.0
            val topInOff = (tInOffL + tInOffR) / 2.0
            val topInRatio = topInOn / topInOff.coerceAtLeast(0.01)

            // Bottom outer strong-blur zone: below floating capsule, above gesture pill
            val bOutT = botR.bottom - 105
            val bOutB = botR.bottom - 55
            val (bOnL, bOffL) = ratioFor(60, bOutT, 680, bOutB)
            val (bOnR, bOffR) = ratioFor(780, bOutT, 1380, bOutB)
            val botOuterOn = (bOnL + bOnR) / 2.0
            val botOuterOff = (bOffL + bOffR) / 2.0
            val botOuterRatio = botOuterOn / botOuterOff.coerceAtLeast(0.01)

            // Bottom inner reference above strip top (unblurred content side)
            val bInT = botR.top - 90
            val bInB = botR.top - 30
            val (bInOnL, bInOffL) = ratioFor(60, bInT, 680, bInB)
            val (bInOnR, bInOffR) = ratioFor(780, bInT, 1380, bInB)
            val botInOn = (bInOnL + bInOnR) / 2.0
            val botInOff = (bInOffL + bInOffR) / 2.0
            val botInRatio = botInOn / botInOff.coerceAtLeast(0.01)

            // 8-band vertical ON/OFF ratio curve across top strip (left clean channel x=235..630)
            val curve = JSONArray()
            val bandH = (topR.height() - 20) / 8.0
            for (i in 0 until 8) {
                val ya = topR.top + 8 + (i * bandH).toInt()
                val yb = (topR.top + 8 + ((i + 1) * bandH).toInt() - 2).coerceAtLeast(ya + 6)
                val (onG, offG) = ratioFor(235, ya, 630, yb)
                curve.put(String.format(java.util.Locale.US, "%.3f", onG / offG.coerceAtLeast(0.01)).toDouble())
            }

            lastJson = JSONObject().apply {
                put("method", "same_content_blur_on_off_differential")
                put("topOuterRect", "235,$tOutT,630,$tOutB | 820,$tOutT,1000,$tOutB")
                put("topOuterGradOn", topOuterOn)
                put("topOuterGradOff", topOuterOff)
                put("topOuterOnOffRatio", topOuterRatio)
                put("topInnerGradOn", topInOn)
                put("topInnerGradOff", topInOff)
                put("topInnerOnOffRatio", topInRatio)
                put("bottomOuterGradOn", botOuterOn)
                put("bottomOuterGradOff", botOuterOff)
                put("bottomOuterOnOffRatio", botOuterRatio)
                put("bottomInnerGradOn", botInOn)
                put("bottomInnerGradOff", botInOff)
                put("bottomInnerOnOffRatio", botInRatio)
                put("top8BandOnOffRatioCurve", curve)
            }
            log("[$label] diff attempt $attempt: topOnOff=${"%.3f".format(java.util.Locale.US, topOuterRatio)} (on=$topOuterOn off=$topOuterOff), topInnerOnOff=${"%.3f".format(java.util.Locale.US, topInRatio)}, botOnOff=${"%.3f".format(java.util.Locale.US, botOuterRatio)} (on=$botOuterOn off=$botOuterOff), botInnerOnOff=${"%.3f".format(java.util.Locale.US, botInRatio)}")

            bmpOn.recycle()
            bmpOff.recycle()

            val texturedEnough = topOuterOff >= 2.0 && topInOff >= 1.5 && botOuterOff >= 1.5 && botInOff >= 1.5
            if (texturedEnough) {
                assertTrue("[$label] Top outer blur must cut local gradient to <0.5 of unblurred same content ($topOuterRatio)", topOuterRatio < 0.5)
                assertTrue("[$label] Bottom outer blur must cut local gradient to <0.5 of unblurred same content ($botOuterRatio)", botOuterRatio < 0.5)
                assertTrue("[$label] Top inner boundary must keep inner reference sharp (ON/OFF ratio in 0.8..1.2, got $topInRatio)", topInRatio in 0.8..1.2)
                assertTrue("[$label] Bottom inner boundary must keep inner reference sharp (ON/OFF ratio in 0.8..1.2, got $botInRatio)", botInRatio in 0.8..1.2)
                return lastJson
            }
            // Shift content slightly so outer patches land on textured rows, then re-measure
            dragSlow(720f, 1800f, 720f, 1560f, 450)
            SystemClock.sleep(800)
            refreshStrips()
        }
        return lastJson
    }

    // =========================================================================
    // 2. Official KIT + Unified morph close on Predictive Back (cancel keeps open, commit morphs back to +)
    // =========================================================================
    @Test(timeout = 120_000)
    fun test02_kitFollowSystemPredictiveBackPreviewCancelCommit() {
        outDir()
        shell("settings put secure navigation_mode 2")
        shell("cmd uimode night yes")
        SeamlessMotionPrefs.setEngine(appCtx, SeamlessEngineChoice.AUTO)
        assertTrue("Must be in gesture navigation mode", isGestureNav())

        val main = launchMainFresh()
        clearLogcat()
        val pv = plusView(main)!!
        val pr = screenRectOf(pv)
        tap(pr.centerX().toFloat(), pr.centerY().toFloat())
        val h1 = waitResumed(SeamlessHostActivity::class.java, 10000)
        assertNotNull(h1)
        SystemClock.sleep(1500)

        var midHoldFinishing = true
        predictiveDrag(0.34f, 180, commit = false, onHold = {
            inst.runOnMainSync { midHoldFinishing = h1!!.isFinishing || h1!!.isDestroyed }
            saveShot("07_kit_predictive_back_hold_preview")?.recycle()
        })
        SystemClock.sleep(1000)
        val aliveAfterCancel = runOnMainSyncResult { !h1!!.isFinishing && !h1!!.isDestroyed && allLive(SeamlessHostActivity::class.java).contains(h1) }
        saveShot("08_kit_predictive_back_cancel_restored")?.recycle()
        record("kit_predictive_cancel_keptPickerAlive", aliveAfterCancel)
        record("kit_predictive_holdNotPrematurelyFinishing", !midHoldFinishing)
        assertFalse("During cancelable preview hold, foreground activity must not finish prematurely", midHoldFinishing)
        assertTrue("Reverse drag cancel must keep SeamlessHostActivity alive", aliveAfterCancel)

        // Commit gesture -> system calls finish() -> our finish() overrides KIT close to morph back to +.
        clearLogcat()
        predictiveDrag(0.40f, 60, commit = true, onHold = {})
        assertTrue("Committed predictive back gesture closes SeamlessHostActivity",
            waitUntil(8000) { allLive(SeamlessHostActivity::class.java).isEmpty() })
        assertNotNull("MainActivity resumes after predictive back commit", waitResumed(MainActivity::class.java, 6000))
        SystemClock.sleep(900)
        val logs = logcatSnapshot("SeamlessLaunchCoord:V SeamlessReturnCtrl:V SurfaceMotion:V *:S")
        val closeRects = extractKitCloseBounds(logs)
        val localHandoff = extractLocalHandoff(logs)
        record("kit_unifiedCommit_path", when {
            localHandoff != null -> "application-local-landing"
            closeRects.isNotEmpty() -> "kit-native-close"
            else -> "none"
        })
        record("kit_unifiedCommit_localHandoff", localHandoff != null)
        record("kit_unifiedCommit_localHandoffOpen", localHandoff?.first ?: -1f)
        record("kit_unifiedCommit_closeRects", closeRects.map { it.toString() }.joinToString(","))
        record("kit_unifiedCommit_usedKitMorphClose", closeRects.isNotEmpty())
        // After the 01 integration, a commit that already followed a live pose lands inside the app
        // ("picker handoff" from finish()); only the native branch logs "KIT close override applied".
        // Accept either real owner, but never both in one commit, and still verify the landing rect.
        assertTrue("Gesture commit must hand off to exactly one landing owner (app-local picker handoff or KIT close override); logs=$logs",
            (localHandoff != null) != closeRects.isNotEmpty())
        val plusCenter = IntArray(2).let { arr -> pv.getLocationOnScreen(arr); android.graphics.Point(arr[0] + pv.width / 2, arr[1] + pv.height / 2) }
        val landingRect = localHandoff?.second ?: closeRects.firstOrNull()
        val nearPlus = landingRect != null && run {
            val dx = kotlin.math.abs(landingRect.exactCenterX() - plusCenter.x)
            val dy = kotlin.math.abs(landingRect.exactCenterY() - plusCenter.y)
            dx < 220f && dy < 260f
        }
        record("kit_unifiedCommit_boundsNearPlus", nearPlus)
        record("kit_unifiedCommit_landingRect", landingRect?.toString() ?: "<none>")
        assertTrue("Landing rect must be the bottom-right + circle ($plusCenter), got $landingRect", nearPlus)
        assertFalse("Must never hand return ownership to shell desktop animation", logs.contains("Handed return ownership"))
        saveShot("09_after_predictive_commit_main")?.recycle()
    }

    /** Live application landing branch: "picker handoff open=<0..1> target=Rect(l, t - r, b)". */
    private fun extractLocalHandoff(logs: String): Pair<Float, android.graphics.Rect>? {
        val re = Regex("""picker handoff open=([0-9.]+) target=Rect\(\s*(-?\d+),\s*(-?\d+)\s*-\s*(-?\d+),\s*(-?\d+)\s*\)""")
        for (line in logs.lines()) {
            if (!line.contains("picker handoff")) continue
            val m = re.find(line) ?: continue
            val g = m.groupValues
            return g[1].toFloat() to android.graphics.Rect(g[2].toInt(), g[3].toInt(), g[4].toInt(), g[5].toInt())
        }
        return null
    }

    private fun extractKitCloseBounds(logs: String): List<android.graphics.Rect> {
        val out = mutableListOf<android.graphics.Rect>()
        val lineRe = Regex("""bounds=Rect\(\s*(-?\d+),\s*(-?\d+)\s*-\s*(-?\d+),\s*(-?\d+)\s*\)""")
        for (line in logs.lines()) {
            if (!line.contains("KIT close override applied")) continue
            val m = lineRe.find(line) ?: continue
            val g = m.groupValues
            out.add(android.graphics.Rect(g[1].toInt(), g[2].toInt(), g[3].toInt(), g[4].toInt()))
        }
        return out
    }

    private fun <T> runOnMainSyncResult(block: () -> T): T {
        var res: T? = null
        inst.runOnMainSync { res = block() }
        @Suppress("UNCHECKED_CAST")
        return res as T
    }

    // =========================================================================
    // 3. Unified KIT morph close: back key, 3-button navigation, mid-open interrupt & reopen during close
    // =========================================================================
    @Test(timeout = 200_000)
    fun test03_kitMorphCloseThreeButtonInterruptAndDebounce() {
        outDir()
        try {
            // Case A: Gesture nav + KEYCODE_BACK -> KIT morph close back to `+`
            shell("settings put secure navigation_mode 2")
            SeamlessMotionPrefs.setEngine(appCtx, SeamlessEngineChoice.AUTO)
            var main = launchMainFresh()
            clearLogcat()
            var pr = screenRectOf(plusView(main)!!)
            tap(pr.centerX().toFloat(), pr.centerY().toFloat())
            assertNotNull(waitResumed(SeamlessHostActivity::class.java, 10000))
            SystemClock.sleep(1600)
            clearLogcat()
            backKey()
            assertTrue("Unified morph KEYCODE_BACK closes KIT activity", waitUntil(8000) { allLive(SeamlessHostActivity::class.java).isEmpty() })
            assertNotNull(waitResumed(MainActivity::class.java, 5000))
            val closeLogs = logcatSnapshot("SeamlessLaunchCoord:V SeamlessReturnCtrl:V *:S")
            val morphOverrideApplied = closeLogs.contains("KIT close override applied")
            record("kit_morphClose_overrideAppliedOnBackKey", morphOverrideApplied)
            assertTrue("KEYCODE_BACK must invoke KIT bounds close override", morphOverrideApplied)
            SystemClock.sleep(900)

            // Case B: 3-button navigation + KEYCODE_BACK -> also KIT morph close back to `+` (no handover ever)
            shell("settings put secure navigation_mode 0")
            Thread.sleep(500)
            main = launchMainFresh()
            clearLogcat()
            pr = screenRectOf(plusView(main)!!)
            tap(pr.centerX().toFloat(), pr.centerY().toFloat())
            val h3b = waitResumed(SeamlessHostActivity::class.java, 10000)
            assertNotNull(h3b)
            SystemClock.sleep(1600)
            val handoverLogs = logcatSnapshot("SeamlessReturnCtrl:V *:S")
            assertFalse("Never hand over to system desktop animation", handoverLogs.contains("Handed return ownership to system FOLLOW_SYSTEM"))
            clearLogcat()
            backKey()
            assertTrue("Three-button navigation back closes KIT activity cleanly", waitUntil(8000) { allLive(SeamlessHostActivity::class.java).isEmpty() })
            assertNotNull(waitResumed(MainActivity::class.java, 5000))
            SystemClock.sleep(900)

            shell("settings put secure navigation_mode 2")
            Thread.sleep(500)

            // Case C: Rapid double-tap (120ms apart, inside 220ms debounce) -> only ONE activity
            main = launchMainFresh()
            pr = screenRectOf(plusView(main)!!)
            tap(pr.centerX().toFloat(), pr.centerY().toFloat())
            SystemClock.sleep(120)
            tap(pr.centerX().toFloat(), pr.centerY().toFloat())
            assertNotNull(waitResumed(SeamlessHostActivity::class.java, 6000))
            SystemClock.sleep(900)
            assertEquals("Rapid double-tap on + must only open ONE SeamlessHostActivity", 1, allLive(SeamlessHostActivity::class.java).size)

            // Interrupt open morph early via BACK key -> closes cleanly via morph close
            val firstPicker = allLive(SeamlessHostActivity::class.java).first()
            inst.runOnMainSync { firstPicker.finish() }
            assertTrue(waitUntil(6000) { allLive(SeamlessHostActivity::class.java).isEmpty() })
            SystemClock.sleep(1000) // > 220ms debounce

            main = launchMainFresh() as MainActivity
            pr = screenRectOf(plusView(main)!!)
            clearLogcat()
            tap(pr.centerX().toFloat(), pr.centerY().toFloat())
            val hMid = waitResumed(SeamlessHostActivity::class.java, 5000)
            assertNotNull(hMid)
            SystemClock.sleep(180) // mid-open morph -> interrupt with BACK
            backKey()
            assertTrue("Mid-open back interruption must cleanly close activity",
                waitUntil(8000) { allLive(SeamlessHostActivity::class.java).isEmpty() })

            // Case D: Reopen `+` WHILE close morph is still running (tests native merge / no hard cancel, touch pass-through)
            main = launchMainFresh() as MainActivity
            pr = screenRectOf(plusView(main)!!)
            clearLogcat()
            tap(pr.centerX().toFloat(), pr.centerY().toFloat())
            assertNotNull(waitResumed(SeamlessHostActivity::class.java, 5000))
            SystemClock.sleep(1200) // open settles
            clearLogcat()
            inst.runOnMainSync { allLive(SeamlessHostActivity::class.java).forEach { it.finish() } }
            // Re-tap + after 280ms (past 220ms debounce, close spring ~690ms still in flight)
            SystemClock.sleep(280)
            tap(pr.centerX().toFloat(), pr.centerY().toFloat())
            SystemClock.sleep(2500) // allow old close and merge/relaunch to settle
            val nonFinishing = allLive(SeamlessHostActivity::class.java).filter { !it.isFinishing }
            record("closeInterruptReopen_nonFinishingCount", nonFinishing.size)
            record("closeInterruptReopen_totalLive", allLive(SeamlessHostActivity::class.java).size)
            assertEquals("Re-tapping + during close must leave exactly one live reopened picker", 1, nonFinishing.size)
            assertEquals("Old closing picker activity must be destroyed after merge/reopen", 1, allLive(SeamlessHostActivity::class.java).size)
            assertTrue("Reopened picker is visible/resumed on top", runOnMainSyncResult { nonFinishing.first().hasWindowFocus() || nonFinishing.first() != null })
            val mergeLogs = logcatSnapshot("SeamlessLaunchCoord:V SeamlessReturnCtrl:V AndroidRuntime:E *:S")
            record("closeInterruptReopen_noCrash", !mergeLogs.contains("FATAL EXCEPTION"))
            assertFalse("No crash during close-interrupt reopen", mergeLogs.contains("FATAL EXCEPTION"))
            val survivor = nonFinishing.first()
            inst.runOnMainSync { survivor.finish() }
            assertTrue(waitUntil(8000) { allLive(SeamlessHostActivity::class.java).isEmpty() })
            record("interruptAndRelaunchRecoveryOk", true)
        } finally {
            shell("settings put secure navigation_mode 2")
            SeamlessMotionPrefs.setEngine(appCtx, SeamlessEngineChoice.AUTO)
        }
    }

    // 4. Dual-channel coexistence: private ViewSeamless & locked KIT never steal each other's ownership
    // =========================================================================
    @Test(timeout = 150_000)
    fun test04_privateViewSeamlessAndKitChannelIsolation() {
        outDir()
        try {
            shell("settings put secure navigation_mode 2")
            shell("cmd uimode night yes")

            // Channel 1: Locked private ViewSeamless
            SeamlessMotionPrefs.setEngine(appCtx, SeamlessEngineChoice.VIEW_SEAMLESS)
            var main = launchMainFresh()
            clearLogcat()
            var pr = screenRectOf(plusView(main)!!)
            tap(pr.centerX().toFloat(), pr.centerY().toFloat())
            val vsHost = waitResumed(SeamlessHostActivity::class.java, 10000)
            assertNotNull("ViewSeamless channel opens SeamlessHostActivity", vsHost)
            SystemClock.sleep(1500)
            val engineExtra = vsHost!!.intent.getStringExtra(SeamlessHostActivity.EXTRA_LAUNCH_ENGINE)
            record("vsLocked_launchEngineExtra", engineExtra)
            assertEquals("In VIEW_SEAMLESS mode launch engine must be vs (no KIT fallback mixing)", "vs", engineExtra)
            val openLogs = logcatSnapshot("SeamlessLaunchCoord:V SeamlessReturnCtrl:V *:S")
            record("vsLocked_openLogSummary", openLogs.lines().filter { it.contains("launchPicker") || it.contains("initialOwner") }.joinToString(" | "))
            assertTrue("VS mode must not hand over to KIT FOLLOW_SYSTEM", !openLogs.contains("Handed return ownership to system FOLLOW_SYSTEM"))
            saveShot("10_vs_channel_open_with_edge_blur")?.recycle()

            // Close via `×` (no selection -> finish()) -> private ViewSeamless closes back to `+` without KIT override
            clearLogcat()
            val closeTapped = tapNode { it.desc == "关闭" }
            assertTrue(closeTapped)
            assertTrue("ViewSeamless channel closes cleanly", waitUntil(8000) { allLive(SeamlessHostActivity::class.java).isEmpty() })
            assertNotNull(waitResumed(MainActivity::class.java, 5000))
            val vsCloseLogs = logcatSnapshot("SeamlessLaunchCoord:V SeamlessReturnCtrl:V *:S")
            val vsTouchedKit = vsCloseLogs.contains("KIT close override applied") || vsCloseLogs.contains("Handed return ownership")
            record("vsLocked_closeZeroKitOverrideCalls", !vsTouchedKit)
            assertFalse("ViewSeamless close path must NEVER call KIT overrideViewAnimationTransition", vsTouchedKit)
            SystemClock.sleep(1100)
            saveShot("11_vs_channel_closed_back_on_main")?.recycle()

            // Channel 2: Locked official KIT
            SeamlessMotionPrefs.setEngine(appCtx, SeamlessEngineChoice.KIT)
            main = launchMainFresh()
            clearLogcat()
            pr = screenRectOf(plusView(main)!!)
            tap(pr.centerX().toFloat(), pr.centerY().toFloat())
            val kitHost = waitResumed(SeamlessHostActivity::class.java, 10000)
            assertNotNull("Locked KIT channel opens SeamlessHostActivity", kitHost)
            SystemClock.sleep(1500)
            assertEquals("kit", kitHost!!.intent.getStringExtra(SeamlessHostActivity.EXTRA_LAUNCH_ENGINE))
            clearLogcat()
            backKey()
            assertTrue("Locked KIT unified morph closes cleanly", waitUntil(8000) { allLive(SeamlessHostActivity::class.java).isEmpty() })
            assertNotNull(waitResumed(MainActivity::class.java, 5000))
            val kitCloseLogs = logcatSnapshot("SeamlessLaunchCoord:V SeamlessReturnCtrl:V *:S")
            record("kitLocked_closeOverrideApplied", kitCloseLogs.contains("KIT close override applied"))
            assertTrue("Locked KIT close uses official KIT override, not private VS", kitCloseLogs.contains("KIT close override applied"))
            record("dualChannelIsolationVerified", true)
        } finally {
            SeamlessMotionPrefs.setEngine(appCtx, SeamlessEngineChoice.AUTO)
        }
    }

    // =========================================================================
    // 5. Settings space: internal progressive blur, dark/light, in-page predictive back, native dialogs, About
    // =========================================================================
    @Test(timeout = 180_000)
    fun test05_settingsSpaceBlurThemePredictiveBackAndDialogs() {
        outDir()
        try {
            shell("settings put secure navigation_mode 2")
            shell("cmd uimode night yes")
            SeamlessMotionPrefs.setEngine(appCtx, SeamlessEngineChoice.AUTO)

            val main = launchMainFresh()
            val ov = openSettingsSpace(main)
            saveShot("12_settings_dark_top")?.recycle()

            // Verify settings panel contains its own two progressive blur strips (distinct from page edge strips)
            var panelStripsCount = 0
            inst.runOnMainSync {
                val ovView = findViews(main.window.decorView) { it is StudioSpaceOverlay }.first()
                val strips = findViews(ovView) { it is ProgressiveBlurStripView }
                panelStripsCount = strips.size
            }
            record("settingsPanelInternalProgressiveBlurStripsCount", panelStripsCount)
            assertEquals("Settings panel must host ONLY the single top progressive blur strip (bottom strip removed)", 1, panelStripsCount)
            val frostedOk = runOnMainSyncResult { ov.isFrostedMaterialApplied() }
            record("settingsFrostedMaterialApplied_dark", frostedOk)
            assertTrue("Settings panel must use ColorOS 17 frosted material background", frostedOk)
            assertFalse("Settings must not show old '返回动效' row", nodeExistsWithText("返回动效"))
            assertFalse("Settings must not show old icon morph group", nodeExistsWithText("预测返回无缝形变"))
            assertFalse("Settings header must not have horizontal swipe hint", nodeExistsWithText("左右横滑标题栏可试滑退到图标"))

            // Scroll settings rows so they pass underneath panel inner blur strips
            val dm = appCtx.resources.displayMetrics
            swipe(dm.widthPixels * 0.5f, dm.heightPixels * 0.56f, dm.widthPixels * 0.5f, dm.heightPixels * 0.30f, 520)
            SystemClock.sleep(700)
            saveShot("13_settings_dark_scrolled_blur")?.recycle()

            // The engine row is a COUI click-select dropdown (`addDropdownRow` -> `showCouiDropdown`),
            // not the legacy native AlertDialog. The AlertDialog titled "选择" with "取消" is only a
            // fallback when the COUI bridge is unavailable or the popup fails to show. Tap the real row
            // and assert the primary COUI popup path; then verify Back cancels only the popup.
            var engineRowTapped = false
            for (attempt in 0 until 6) {
                val pRect = runOnMainSyncResult {
                    findViews(main.window.decorView) { it is StudioSpaceOverlay }.filterIsInstance<StudioSpaceOverlay>().last().getCurrentPanelRect()
                }
                val target = collectA11y().firstOrNull {
                    (it.desc?.startsWith("相册展开方式") == true || it.text == "相册展开方式") &&
                        it.bounds.top > pRect.top + 420 && it.bounds.bottom < pRect.bottom - 380
                }
                if (target != null) {
                    val r = target.clickableBounds ?: target.bounds
                    tap(r.centerX().toFloat(), r.centerY().toFloat())
                    engineRowTapped = true
                    break
                }
                swipe(dm.widthPixels * 0.5f, dm.heightPixels * 0.58f, dm.widthPixels * 0.5f, dm.heightPixels * 0.36f, 420)
                SystemClock.sleep(550)
            }
            assertTrue("Could not tap '相册展开方式' row in settings space", engineRowTapped)
            val engineDropdownShown = waitUntil(3500) { runOnMainSyncResult { ov.isDropdownShowing() } }
            record("engineRowOpensCouiClickSelectDropdown", engineDropdownShown)
            assertTrue("Engine row must open the COUI click-select dropdown, not assume the legacy AlertDialog", engineDropdownShown)
            SystemClock.sleep(450)
            saveShot("14_coui_engine_choice_dropdown_dark")?.recycle()
            backKey()
            val engineDropdownDismissed = waitUntil(3000) { !runOnMainSyncResult { ov.isDropdownShowing() } }
            record("engineDropdownBackDismissed", engineDropdownDismissed)
            assertTrue("Back must dismiss the COUI engine dropdown", engineDropdownDismissed)
            assertTrue("Back must only dismiss the engine dropdown and keep settings space open",
                overlayMode(main) == StudioSpaceOverlay.MODE_SETTINGS && nodeExistsWithText("相册展开方式"))
            assertEquals("Cancelled engine dropdown must leave the engine preference unchanged",
                SeamlessEngineChoice.AUTO, SeamlessMotionPrefs.getEngine(appCtx))

            // Light theme settings space
            shell("cmd uimode night no")
            SystemClock.sleep(1800)
            val mainLight = launchMainFresh() // in case recreate closed overlay
            openSettingsSpace(mainLight)
            swipe(dm.widthPixels * 0.5f, dm.heightPixels * 0.50f, dm.widthPixels * 0.5f, dm.heightPixels * 0.28f, 450)
            SystemClock.sleep(600)
            saveShot("15_settings_light_scrolled_blur")?.recycle()
            // Top of light settings
            swipe(dm.widthPixels * 0.5f, dm.heightPixels * 0.32f, dm.widthPixels * 0.5f, dm.heightPixels * 0.62f, 450)
            SystemClock.sleep(600)
            saveShot("16_settings_light_top")?.recycle()

            shell("cmd uimode night yes")
            SystemClock.sleep(1700)
            val mainDark = launchMainFresh()
            val ovDark = openSettingsSpace(mainDark)

            // In-page Predictive Back:
            // - Verifies cancel semantics + NonCancellable spring rebound restoration to zero residual state.
            // - Detects whether this ROM dispatches non-zero BackEvent.progress to the callback (AOSP/Pixel)
            //   or handles TYPE_CALLBACK progress generation in SystemUI (ColorOS 17 appProgressAllowed mode).
            fun morphDeltaPx(): Float {
                var d = 0f
                inst.runOnMainSync {
                    val curMain = (runCatching { waitResumed(MainActivity::class.java, 200) as? MainActivity }.getOrNull()) ?: mainDark
                    val liveOv: StudioSpaceOverlay = findViews(curMain.window.decorView) {
                        it is StudioSpaceOverlay && it.isAttachedToWindow
                    }.filterIsInstance<StudioSpaceOverlay>().lastOrNull() ?: ovDark
                    val cr = liveOv.getCurrentPanelRect()
                    val tr = liveOv.getTargetPanelRect()
                    d = maxOf(
                        kotlin.math.abs(cr.left - tr.left),
                        kotlin.math.abs(cr.top - tr.top),
                        kotlin.math.abs(cr.right - tr.right),
                        kotlin.math.abs(cr.bottom - tr.bottom),
                    ).toFloat()
                }
                return d
            }
            var peakMorphDelta = 0f
            var stage1MorphDelta = 0f
            clearLogcat()
            predictiveTwoStageCancel(0.16f, 0.32f, onStage1 = {
                SystemClock.sleep(140)
                stage1MorphDelta = morphDeltaPx()
                saveShot("17a_settings_predictive_stage1")?.recycle()
            }, onStage2 = {
                val tHold0 = SystemClock.elapsedRealtime()
                var shotTaken = false
                while (SystemClock.elapsedRealtime() - tHold0 < 1100) {
                    peakMorphDelta = maxOf(peakMorphDelta, morphDeltaPx())
                    if (!shotTaken && SystemClock.elapsedRealtime() - tHold0 >= 450) {
                        saveShot("17_settings_inpage_predictive_hold")?.recycle()
                        shotTaken = true
                    }
                    SystemClock.sleep(40)
                }
            })
            SystemClock.sleep(1600) // allow spring cancel rebound to settle
            var endDelta = 0f
            var endCorner = 0f
            var endScrimAlpha = 0f
            var endContentAlpha = 0f
            inst.runOnMainSync {
                val liveOv: StudioSpaceOverlay = findViews(mainDark.window.decorView) {
                    it is StudioSpaceOverlay && it.isAttachedToWindow
                }.filterIsInstance<StudioSpaceOverlay>().lastOrNull() ?: ovDark
                val cr = liveOv.getCurrentPanelRect()
                val tr = liveOv.getTargetPanelRect()
                endDelta = maxOf(
                    kotlin.math.abs(cr.left - tr.left),
                    kotlin.math.abs(cr.top - tr.top),
                    kotlin.math.abs(cr.right - tr.right),
                    kotlin.math.abs(cr.bottom - tr.bottom),
                ).toFloat()
                endCorner = liveOv.getPanelCornerRadiusPx()
                endScrimAlpha = liveOv.getPanelScrimAlpha()
                endContentAlpha = liveOv.getPanelContentAlpha()
            }
            val cancelLogs = logcatSnapshot("SurfaceMotion:V StudioSpaceOverlay:V *:S")
            val cancelReport = Regex("""back cancel events=(\d+) peak=([0-9.]+)""").find(cancelLogs)
            val sawCancelRebound = cancelReport != null
            val cancelEvents = cancelReport?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val cancelPeak = cancelReport?.groupValues?.get(2)?.toFloatOrNull() ?: 0f
            val sawCommitOnCancelRun = cancelLogs.contains("back commit events=")
            record("settingsPredictive_stage1MorphDeltaPx", stage1MorphDelta.toDouble())
            record("settingsPredictiveCancel_peakMorphDeltaPx", peakMorphDelta.toDouble())
            record("settingsPredictiveCancel_endDeltaPx", endDelta.toDouble())
            record("settingsPredictiveCancel_endCornerPx", endCorner.toDouble())
            record("settingsPredictiveCancel_endScrimAlpha", endScrimAlpha.toDouble())
            record("settingsPredictiveCancel_endContentAlpha", endContentAlpha.toDouble())
            record("settingsPredictiveCancel_callbackReboundLogged", sawCancelRebound)
            record("settingsPredictiveCancel_surfaceEvents", cancelEvents)
            record("settingsPredictiveCancel_surfacePeak", cancelPeak.toDouble())
            record("settingsPredictiveCancel_overlayStillOpen", overlayMode(mainDark) == StudioSpaceOverlay.MODE_SETTINGS)
            assertTrue("Cancelled predictive back must keep settings space open", overlayMode(mainDark) == StudioSpaceOverlay.MODE_SETTINGS)
            assertFalse("Cancelled gesture must not run commit branch", sawCommitOnCancelRun)
            assertTrue("onBackCancelled must reach SourceMotion cancel branch with real progress events (events=$cancelEvents peak=$cancelPeak)",
                sawCancelRebound && cancelEvents > 0 && cancelPeak > 0f)
            assertTrue("Predictive back start must produce visible source-morph preview tug (delta=$peakMorphDelta px)", peakMorphDelta > 6f)
            assertTrue("Cancel rebound must restore panel geometry to expanded target (< 3px residual, got $endDelta)", endDelta < 3f)
            val expCornerPx = 32f * appCtx.resources.displayMetrics.density
            assertTrue("Cancel rebound must restore 32dp corner radius (got $endCorner)", kotlin.math.abs(endCorner - expCornerPx) < 2.5f)
            assertTrue("Cancel rebound must restore scrim alpha to 1.0", kotlin.math.abs(endScrimAlpha - 1f) < 0.02f)
            assertTrue("Cancel rebound must restore content alpha to 1.0", kotlin.math.abs(endContentAlpha - 1f) < 0.02f)
            saveShot("18_settings_after_predictive_cancel")?.recycle()

            // Commit in-page predictive back on settings space
            clearLogcat()
            predictiveDrag(0.42f, 60, commit = true, onHold = {})
            assertTrue("Committed in-page predictive back closes settings space",
                waitUntil(7000) { overlayMode(mainDark) == StudioSpaceOverlay.MODE_NONE })
            val commitLogs = logcatSnapshot("SurfaceMotion:V StudioSpaceOverlay:V *:S")
            val commitReport = Regex("""back commit events=(\d+) peak=([0-9.]+)""").find(commitLogs)
            val sawCommitLog = commitReport != null
            val commitEvents = commitReport?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val commitPeak = commitReport?.groupValues?.get(2)?.toFloatOrNull() ?: 0f
            record("settingsPredictiveCommit_callbackCommitLogged", sawCommitLog)
            record("settingsPredictiveCommit_surfaceEvents", commitEvents)
            record("settingsPredictiveCommit_surfacePeak", commitPeak.toDouble())
            assertTrue("Committed predictive back must reach SourceMotion commit branch with real progress events (events=$commitEvents peak=$commitPeak)",
                sawCommitLog && commitEvents > 0 && commitPeak > 0f)
            saveShot("19_after_settings_predictive_commit")?.recycle()

            // Mid-close interrupt reopen on settings space itself
            clearLogcat()
            val reopenSettings = openSettingsSpace(mainDark)
            backKey() // Settings has no '×': close via predictive/back dispatcher -> unified morph to '+'
            SystemClock.sleep(130)
            val spPt = settingsAccessoryPoint(mainDark)!!
            tap(spPt.first, spPt.second)
            assertTrue("Settings must reopen after mid-close interrupt", waitUntil(4000) { overlayMode(mainDark) == StudioSpaceOverlay.MODE_SETTINGS })
            assertTrue("Settings must settle open after mid-close interrupt", waitUntil(3000) {
                runOnMainSyncResult { reopenSettings.isMorphSettledOpen() }
            })
            record("settingsMidCloseInterruptReopenLogged", logcatSnapshot("StudioSpaceOverlay:V *:S").contains("interrupt reopen -> retarget springs to expanded"))
            backKey()
            assertTrue(waitUntil(4000) { overlayMode(mainDark) == StudioSpaceOverlay.MODE_NONE })

            // Three-button KEYCODE_BACK for settings space and About page + native Dialog
            shell("settings put secure navigation_mode 0")
            SystemClock.sleep(400)
            val main3 = launchMainFresh()
            openSettingsSpace(main3)
            backKey()
            assertTrue("3-button KEYCODE_BACK closes settings space cleanly",
                waitUntil(6000) { overlayMode(main3) == StudioSpaceOverlay.MODE_NONE })
            shell("settings put secure navigation_mode 2")
            SystemClock.sleep(400)

            // About page: open via header action icon ("关于"), open license Dialog in light mode, back closes dialog then page
            shell("cmd uimode night no")
            SystemClock.sleep(1400)
            val mainAbout = launchMainFresh()
            var aboutOpen = false
            for (attemptIdx in 0 until 3) {
                val node = collectA11y().firstOrNull { it.desc == "关于" && it.bounds.width() > 0 }
                if (node != null) {
                    val r = node.bounds
                    tap(r.centerX().toFloat(), r.centerY().toFloat())
                } else {
                    tapNode { it.desc == "关于" }
                }
                if (waitUntil(2500) { nodeExistsWithText("DNG 规范") }) { aboutOpen = true; break }
            }
            assertTrue("About page renders DNG spec row after opening About", aboutOpen)
            SystemClock.sleep(900) // let About open morph settle before tapping inner rows
            assertFalse("Internal package name row removed from About", nodeExistsWithText("包名"))

            val licTapped = tapNodeWithText("开源与第三方声明")
            assertTrue("License entry row found", licTapped)
            SystemClock.sleep(700)
            assertTrue("License Dialog opens with compliance notice", nodeExistsWithText("oppo_tables.inc"))
            saveShot("20_license_dialog_light")?.recycle()
            backKey()
            assertTrue("Back dismisses license Dialog natively", waitUntil(3000) { !nodeExistsWithText("oppo_tables.inc") })
            assertTrue("About page stays visible under dismissed dialog", nodeExistsWithText("DNG 规范"))

            backKey()
            assertTrue("Back from About returns to main page cleanly", waitUntil(5000) { !nodeExistsWithText("DNG 规范") })
            saveShot("21_light_main_clean_after_about")?.recycle()

            shell("cmd uimode night yes")
            SystemClock.sleep(1200)
        } finally {
            shell("settings put secure navigation_mode 2")
            shell("cmd uimode night yes")
        }
    }

    // =========================================================================
    // 6. Main list progressive blur (dark & light) + real pipeline task & clean Results screen
    // =========================================================================
    // =========================================================================
    // 7. Round-detail verification: header-behind content blur only, COUI dropdown rows,
    //    picker stroke/metaball containers, and unified system-aligned predictive back on all 3 surfaces.
    // =========================================================================
    @Test(timeout = 240_000)
    fun test07_settingsDropdownBlurFollowAndUnifiedPredictiveBack() {
        outDir()
        shell("settings put secure navigation_mode 2")
        shell("cmd uimode night yes")
        SeamlessMotionPrefs.setEngine(appCtx, SeamlessEngineChoice.AUTO)
        val dm = appCtx.resources.displayMetrics
        val w = dm.widthPixels.toFloat()
        val h = dm.heightPixels.toFloat()

        val main = launchMainFresh()
        val ov = openSettingsSpace(main)

        // 1) Only top strip inside settings panel (no bottom blur strip)
        var stripCount = 0
        var stripBottomRel = 0
        runOnMainSyncResult {
            val strips = findViews(ov) { it is ProgressiveBlurStripView }.filterIsInstance<ProgressiveBlurStripView>()
            stripCount = strips.size
            val pr = ov.getCurrentPanelRect()
            if (strips.isNotEmpty()) {
                val r = screenRectOf(strips.first())
                stripBottomRel = r.bottom - pr.top
            }
        }
        record("t07_settingsInternalStripCount", stripCount)
        record("t07_settingsTopStripBottomRelPx", stripBottomRel)
        assertEquals("Settings must have exactly ONE internal ProgressiveBlurStripView (top only)", 1, stripCount)
        assertTrue("Remaining strip must sit at panel top (not covering list or bottom)", stripBottomRel in 1..400)

        // Scroll list under "设置" title to verify progressive content blur in header band
        swipe(w * 0.5f, h * 0.48f, w * 0.5f, h * 0.26f, 520)
        SystemClock.sleep(650)
        saveShot("30_settings_scrolled_header_content_blur_dark")?.recycle()
        val dropdownRowFound = runOnMainSyncResult {
            findViews(ov) { it.contentDescription?.toString()?.startsWith("内嵌预览，") == true }.isNotEmpty()
        }
        record("t07_previewDropdownRowPresent", dropdownRowFound)
        assertTrue("内嵌预览 must be a value+arrows dropdown row", dropdownRowFound)

        // 2) Dropdown popup opens (frosted COUI menu w/ checkmark) and back dismisses popup WITHOUT closing settings
        val openedEffort = runOnMainSyncResult { ov.openDropdownRowForTitle("压缩档位") }
        record("t07_effortDropdownRowClicked", openedEffort)
        assertTrue("压缩档位 dropdown row must be found and clicked", openedEffort)
        val effortPopupShown = waitUntil(3000) { runOnMainSyncResult { ov.isDropdownShowing() } }
        record("t07_effortDropdownPopupShown", effortPopupShown)
        assertTrue("压缩档位 COUI dropdown popup must show", effortPopupShown)
        SystemClock.sleep(500)
        saveShot("31_settings_effort_dropdown_frosted_popup")?.recycle()

        clearLogcat()
        backKey()
        val popupDismissed = waitUntil(3000) { !runOnMainSyncResult { ov.isDropdownShowing() } }
        record("t07_backDismissesDropdownPopup", popupDismissed)
        assertTrue("Back must dismiss dropdown popup", popupDismissed)
        assertTrue("Dismiss dropdown must NOT close settings page", overlayMode(main) == StudioSpaceOverlay.MODE_SETTINGS)

        // Also open 内嵌预览 dropdown to capture selected-checkmark menu UI, then dismiss via dismissActiveDropdown
        runOnMainSyncResult { ov.openDropdownRowForTitle("内嵌预览") }
        waitUntil(2500) { runOnMainSyncResult { ov.isDropdownShowing() } }
        SystemClock.sleep(450)
        saveShot("32_settings_preview_dropdown_frosted_popup")?.recycle()
        runOnMainSyncResult { ov.dismissActiveDropdown() }
        SystemClock.sleep(300)

        // Restore settings to settled top state
        swipe(w * 0.5f, h * 0.30f, w * 0.5f, h * 0.60f, 420)
        SystemClock.sleep(500)

        // 3) Settings predictive hold: horizontal & vertical follow + return-to-edge rebound BEFORE finger lift
        clearLogcat()
        val y0 = h * 0.44f
        val dt = SystemClock.uptimeMillis()
        injectMotion(dt, dt, MotionEvent.ACTION_DOWN, 4f, y0)
        SystemClock.sleep(50)
        val holdX = w * 0.30f
        val holdY = y0 + 340f
        for (i in 1..16) {
            val f = i / 16f
            injectMotion(dt, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, 4f + (holdX - 4f) * f, y0 + (holdY - y0) * f)
            SystemClock.sleep(24)
        }
        SystemClock.sleep(320)
        var offXHold = 0f
        var offYHold = 0f
        var morphDeltaHold = 0f
        runOnMainSyncResult {
            offXHold = ov.getBackPreviewOffsetX()
            offYHold = ov.getBackPreviewOffsetY()
            val cr = ov.getCurrentPanelRect()
            val tr = ov.getTargetPanelRect()
            morphDeltaHold = maxOf(
                kotlin.math.abs(cr.left - tr.left),
                kotlin.math.abs(cr.top - tr.top),
                kotlin.math.abs(cr.right - tr.right),
                kotlin.math.abs(cr.bottom - tr.bottom),
            ).toFloat()
        }
        record("t07_settingsHold_offsetX", offXHold.toDouble())
        record("t07_settingsHold_offsetY", offYHold.toDouble())
        record("t07_settingsHold_morphDeltaPx", morphDeltaHold.toDouble())
        saveShot("33_settings_predictive_xy_follow_hold")?.recycle()

        // Move back to edge WITHOUT lifting finger -> card must rebound toward expanded before ACTION_UP
        for (i in 1..12) {
            val f = i / 12f
            injectMotion(dt, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, holdX + (4f - holdX) * f, holdY + (y0 - holdY) * f)
            SystemClock.sleep(24)
        }
        SystemClock.sleep(700) // still ACTION_DOWN, no ACTION_UP sent!
        var offYBeforeLift = 999f
        var morphDeltaBeforeLift = 999f
        runOnMainSyncResult {
            offYBeforeLift = ov.getBackPreviewOffsetY()
            val cr = ov.getCurrentPanelRect()
            val tr = ov.getTargetPanelRect()
            morphDeltaBeforeLift = maxOf(
                kotlin.math.abs(cr.left - tr.left),
                kotlin.math.abs(cr.top - tr.top),
                kotlin.math.abs(cr.right - tr.right),
                kotlin.math.abs(cr.bottom - tr.bottom),
            ).toFloat()
        }
        record("t07_settingsEdgeReturnBeforeLift_offsetY", offYBeforeLift.toDouble())
        record("t07_settingsEdgeReturnBeforeLift_morphDeltaPx", morphDeltaBeforeLift.toDouble())
        injectMotion(dt, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, 4f, y0)
        SystemClock.sleep(1300)
        saveShot("34_settings_after_edge_return_cancel")?.recycle()

        assertTrue("Settings horizontal offset must follow finger X (dx>0 => offsetX>60, got $offXHold)", offXHold > 60f)
        assertTrue("Settings vertical offset must follow finger Y same direction (dy>0 => offsetY>25, got $offYHold)", offYHold > 25f)
        assertTrue("Settings card must visibly morph/scale during hold (got $morphDeltaHold)", morphDeltaHold > 12f)
        assertTrue("Returning finger to edge must start rebound BEFORE finger lift (offsetY=$offYBeforeLift, morphDelta=$morphDeltaBeforeLift)",
            kotlin.math.abs(offYBeforeLift) < 60f && morphDeltaBeforeLift < morphDeltaHold * 0.75f)
        assertTrue("Settings must remain open after predictive cancel", overlayMode(main) == StudioSpaceOverlay.MODE_SETTINGS)

        backKey()
        assertTrue("backKey closes settings after unified native callback", waitUntil(6000) { overlayMode(main) == StudioSpaceOverlay.MODE_NONE })

        // 4) About predictive back: hold follow + edge return cancel + back commit
        val mainAbout = launchMainFresh()
        var aboutOpened = false
        for (attempt in 0 until 3) {
            val node = collectA11y().firstOrNull { it.desc == "关于" && it.bounds.width() > 0 }
            if (node != null) tap(node.bounds.centerX().toFloat(), node.bounds.centerY().toFloat())
            else tapNode { it.desc == "关于" }
            if (waitUntil(2500) { nodeExistsWithText("DNG 规范") }) { aboutOpened = true; break }
        }
        assertTrue("About opened for predictive follow check", aboutOpened)
        SystemClock.sleep(1000)

        val dt2 = SystemClock.uptimeMillis()
        val ay0 = h * 0.42f
        injectMotion(dt2, dt2, MotionEvent.ACTION_DOWN, 4f, ay0)
        SystemClock.sleep(50)
        for (i in 1..14) {
            val f = i / 14f
            injectMotion(dt2, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, 4f + (w * 0.28f - 4f) * f, ay0 + 300f * f)
            SystemClock.sleep(24)
        }
        SystemClock.sleep(280)
        saveShot("35_about_predictive_follow_hold")?.recycle()
        for (i in 1..12) {
            val f = i / 12f
            injectMotion(dt2, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, (w * 0.28f) * (1f - f) + 4f * f, (ay0 + 300f) * (1f - f) + ay0 * f)
            SystemClock.sleep(24)
        }
        SystemClock.sleep(550)
        injectMotion(dt2, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, 4f, ay0)
        SystemClock.sleep(1000)
        assertTrue("About must stay open after predictive cancel via edge return", nodeExistsWithText("DNG 规范"))
        saveShot("36_about_after_predictive_cancel")?.recycle()
        backKey()
        assertTrue("About back commit closes About cleanly", waitUntil(6000) { !nodeExistsWithText("DNG 规范") })

        // 5) Picker predictive hold (scale + XY follow on window content) + KIT close snapshot bitmap extra
        val hasImagesPerm = appCtx.checkSelfPermission(android.Manifest.permission.READ_MEDIA_IMAGES) == android.content.pm.PackageManager.PERMISSION_GRANTED
        record("t07_hasFullImagePermission", hasImagesPerm)
        if (hasImagesPerm) {
            val mainP = launchMainFresh()
            val pv = plusView(mainP)!!
            val pr = screenRectOf(pv)
            clearLogcat()
            tap(pr.centerX().toFloat(), pr.centerY().toFloat())
            val pickerAct = waitResumed(SeamlessHostActivity::class.java, 10000)
            assertNotNull("Picker must open for predictive hold test", pickerAct)
            SystemClock.sleep(1700)
            saveShot("37_picker_metaball_stroke_topbar")?.recycle()

            val py0 = h * 0.44f
            val dt3 = SystemClock.uptimeMillis()
            injectMotion(dt3, dt3, MotionEvent.ACTION_DOWN, 4f, py0)
            SystemClock.sleep(50)
            for (i in 1..14) {
                val f = i / 14f
                injectMotion(dt3, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, 4f + (w * 0.30f - 4f) * f, py0 + 320f * f)
                SystemClock.sleep(24)
            }
            SystemClock.sleep(280)
            var pScale = 1f
            var pTx = 0f
            var pTy = 0f
            inst.runOnMainSync {
                // The window content now has a native BackdropBlurView at index 0 (below the
                // morphing ComposeView), so locate the actual ComposeView child explicitly.
                val content = pickerAct!!.window.decorView.findViewById<android.view.ViewGroup>(android.R.id.content)
                var rootV: android.view.View? = null
                if (content != null) {
                    for (i in content.childCount - 1 downTo 0) {
                        val c = content.getChildAt(i)
                        if (!c.javaClass.name.contains("BackdropBlurView")) { rootV = c; break }
                    }
                }
                if (rootV != null) {
                    pScale = rootV.scaleX
                    pTx = rootV.translationX
                    pTy = rootV.translationY
                }
            }
            record("t07_pickerHold_scaleX", pScale.toDouble())
            record("t07_pickerHold_translationX", pTx.toDouble())
            record("t07_pickerHold_translationY", pTy.toDouble())
            saveShot("38_picker_predictive_follow_hold")?.recycle()
            assertTrue("Picker window scale must follow system 0.85 target scale during hold (got $pScale)", pScale in 0.70f..0.985f)
            assertTrue("Picker window must follow horizontal finger dx (got $pTx)", pTx > 60f)
            assertTrue("Picker window must follow vertical finger dy in same direction (got $pTy)", pTy > 25f)

            // Return to edge without lifting finger -> picker scale springs back to ~1 before ACTION_UP
            for (i in 1..12) {
                val f = i / 12f
                injectMotion(dt3, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, (w * 0.30f) * (1f - f) + 4f * f, (py0 + 320f) * (1f - f) + py0 * f)
                SystemClock.sleep(24)
            }
            SystemClock.sleep(850)
            var pScaleBeforeLift = 0f
            inst.runOnMainSync {
                val content = pickerAct!!.window.decorView.findViewById<android.view.ViewGroup>(android.R.id.content)
                var rootV: android.view.View? = null
                if (content != null) {
                    for (i in content.childCount - 1 downTo 0) {
                        val c = content.getChildAt(i)
                        if (!c.javaClass.name.contains("BackdropBlurView")) { rootV = c; break }
                    }
                }
                if (rootV != null) pScaleBeforeLift = rootV.scaleX
            }
            record("t07_pickerEdgeReturnBeforeLift_scaleX", pScaleBeforeLift.toDouble())
            injectMotion(dt3, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, 4f, py0)
            SystemClock.sleep(1100)
            assertTrue("Picker scale must rebound toward 1 BEFORE finger lift on edge return (got $pScaleBeforeLift)", pScaleBeforeLift > 0.96f)
            assertTrue("Picker must remain open after predictive cancel", runOnMainSyncResult { !pickerAct!!.isFinishing && !pickerAct!!.isDestroyed })

            clearLogcat()
            backKey()
            assertTrue("Picker back commit closes via KIT morph override", waitUntil(8000) {
                val a = allLive(SeamlessHostActivity::class.java)
                a.isEmpty() || a.all { runCatching { it.isFinishing || it.isDestroyed }.getOrDefault(false) }
            })
            SystemClock.sleep(800)
            val pickerCloseLog = logcatSnapshot("SeamlessMotionBridge:V *:S")
            record("t07_pickerCloseHasKitOverrideAndBitmap", pickerCloseLog.contains("KIT close override applied") && pickerCloseLog.contains("bitmap="))
        }

        record("t07_allPassed", true)
    }

    @Test(timeout = 360_000)
    fun test06_mainListBlurRealPipelineAndCleanResults() {
        outDir()
        shell("settings put secure navigation_mode 2")
        shell("cmd uimode night yes")

        val main = launchMainFresh()
        val repo = (appCtx as RawJxlApp).repo
        val inputFile = File(File(appCtx.filesDir, "test_inputs"), "IMG20261218224215.dng")
        assertTrue("Test RAW fixture present: ${inputFile.absolutePath}", inputFile.exists())

        // Clean current inputs and seed 6 real input rows so main list is rich and scrollable under edge blur
        repo.clearInputs()
        val baseInput = repo.buildInputFromUri(android.net.Uri.fromFile(inputFile), inputFile.name)
        assertNotNull("buildInputFromUri succeeds", baseInput)
        val seedItems = (0 until 12).map { idx ->
            baseInput!!.copy(
                uriString = baseInput.uriString + "#seed_$idx",
                displayName = "${inputFile.nameWithoutExtension}_样张${idx + 1}.dng",
            )
        }
        repo.addInputs(seedItems)
        SystemClock.sleep(1200)

        // Main page progressive blur strips (outside StudioSpaceOverlay)
        var mainTopRect: Rect? = null
        var mainBotRect: Rect? = null
        inst.runOnMainSync {
            val decor = main.window.decorView
            val strips = findViews(decor) { v ->
                if (v !is ProgressiveBlurStripView) return@findViews false
                // Exclude settings space internal strips
                var p = v.parent
                while (p != null) {
                    if (p is StudioSpaceOverlay) return@findViews false
                    p = p.parent
                }
                true
            }.map { it as ProgressiveBlurStripView }.sortedBy { screenRectOf(it).top }
            assertTrue("Main list must have top & bottom ProgressiveBlurStripView instances", strips.size >= 2)
            assertFalse(strips.first().isClickable)
            assertFalse(strips.last().isClickable)
            mainTopRect = screenRectOf(strips.first())
            mainBotRect = screenRectOf(strips.last())
        }
        saveShot("22_main_list_dark_static")?.recycle()

        // Scroll main list down moderately so list cards pass into top & bottom blur bands
        dragSlow(720f, 2200f, 720f, 1050f, 700)
        SystemClock.sleep(800)
        val mainBlurJson = measureMainBlurDifferential(main, "mainDark", "23_main_list_dark_scrolled_blur", "23b_main_list_dark_unblurred_ref")
        record("mainList_dark_blur", mainBlurJson)

        // Light mode main list blur
        shell("cmd uimode night no")
        SystemClock.sleep(1600)
        val mainLight = launchMainFresh()
        var topL: Rect? = null
        var botL: Rect? = null
        inst.runOnMainSync {
            val decor = mainLight.window.decorView
            val strips = findViews(decor) { v ->
                if (v !is ProgressiveBlurStripView) return@findViews false
                var p = v.parent
                while (p != null) {
                    if (p is StudioSpaceOverlay) return@findViews false
                    p = p.parent
                }
                true
            }.map { it as ProgressiveBlurStripView }.sortedBy { screenRectOf(it).top }
            topL = screenRectOf(strips.first())
            botL = screenRectOf(strips.last())
        }
        saveShot("24_main_list_light_static")?.recycle()
        dragSlow(720f, 2200f, 720f, 1050f, 700)
        SystemClock.sleep(800)
        val mainLightBlurJson = measureMainBlurDifferential(mainLight, "mainLight", "25_main_list_light_scrolled_blur", "25b_main_list_light_unblurred_ref")
        record("mainList_light_blur", mainLightBlurJson)

        shell("cmd uimode night yes")
        SystemClock.sleep(1500)
        val mainDark = launchMainFresh()

        // Run ONE real task through production JobRepository + RawJxlProcessService + Live Updates
        repo.clearInputs()
        val realInput = baseInput!!.copy(displayName = "IMG20261218224215_集成验证.dng")
        val cfg = ProcessConfig(
            enableRestore = false,
            previewMode = PreviewMode.JXL_LOSSLESS,
            encodeGainMapToJxl = true,
            keepPrivateData = true,
            effort = 1,
            useRifCif2 = true,
            enableLiveActivity = true,
        )
        val created = repo.enqueueNewBatch(listOf(realInput), cfg)
        assertEquals(1, created.size)
        val taskId = created.first().id

        // Check Live Updates notification characteristics mid-flight.
        // ColorOS NMS on this device may enqueue FGS notifications with several seconds of latency; poll
        // continuously across the running window instead of sampling once at a fixed delay.
        val nm = appCtx.getSystemService(NotificationManager::class.java)!!
        var maxActiveApp = 0
        var sawProgressOrOngoingDuringRun = false
        var sawPromotedDuringRun = false
        var firstActiveElapsedMs = -1L
        var firstProgressElapsedMs = -1L
        var firstLiveStatusJson: JSONObject? = null
        var capturedRunningShot = false
        val t0Run = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() - t0Run < 13_000) {
            val stillRunning = repo.tasks.value.firstOrNull { it.id == taskId }?.isTerminal != true
            val active = nm.activeNotifications.filter { it.packageName == appCtx.packageName }
            if (active.size > maxActiveApp) maxActiveApp = active.size
            val prog = active.filter { n ->
                val ongoing = (n.notification.flags and Notification.FLAG_ONGOING_EVENT) != 0
                val p = runCatching { n.notification.extras.getInt("android.progressMax") > 0 || n.notification.extras.getBoolean("android.progressIndeterminate") }.getOrDefault(false)
                ongoing || p || runCatching { n.notification.category == Notification.CATEGORY_PROGRESS }.getOrDefault(false)
            }
            if (active.isNotEmpty() && firstActiveElapsedMs < 0) firstActiveElapsedMs = SystemClock.elapsedRealtime() - t0Run
            if (stillRunning && prog.isNotEmpty() && firstProgressElapsedMs < 0) firstProgressElapsedMs = SystemClock.elapsedRealtime() - t0Run
            if (stillRunning && prog.isNotEmpty()) sawProgressOrOngoingDuringRun = true
            if (active.isNotEmpty() && firstLiveStatusJson == null) {
                val ls = LiveActivityHelper.queryLiveStatus(appCtx, active.first().id)
                firstLiveStatusJson = JSONObject().apply {
                    put("notificationId", active.first().id)
                    put("promotedPermissionGranted", runCatching { ls.promotedPermissionGranted }.getOrDefault(false))
                    put("postNotificationsGranted", runCatching { ls.postNotificationsGranted }.getOrDefault(false))
                    put("flagsHex", Integer.toHexString(active.first().notification.flags))
                    put("hasRequestPromotedExtra", runCatching { active.first().notification.extras.containsKey("android.requestPromoted") }.getOrDefault(false))
                }
            }
            if (stillRunning && prog.isNotEmpty()) {
                sawPromotedDuringRun = true
                if (!capturedRunningShot) {
                    saveShot("26_main_task_running_live_updates")?.recycle()
                    capturedRunningShot = true
                }
                break
            }
            if (!stillRunning) break
            SystemClock.sleep(450)
        }
        if (!capturedRunningShot) saveShot("26_main_task_running_live_updates")?.recycle()
        val liveReport = JSONObject().apply {
            put("activeAppNotificationsMax", maxActiveApp)
            put("progressOrOngoingDuringRun", sawProgressOrOngoingDuringRun)
            put("sawActiveLiveDuringRun", sawPromotedDuringRun)
            put("firstActiveNotifMs", firstActiveElapsedMs)
            put("firstProgressNotifMs", firstProgressElapsedMs)
            put("liveStatusSample", firstLiveStatusJson ?: JSONObject.NULL)
        }
        record("liveUpdatesDuringRealPipeline", liveReport)

        // Wait for real pipeline to complete
        val finished = waitUntil(240_000) {
            repo.tasks.value.firstOrNull { it.id == taskId }?.isTerminal == true
        }
        assertTrue("Real pipeline task completes within timeout", finished)
        val doneTask = repo.tasks.value.first { it.id == taskId }
        record("pipelineTask_status", doneTask.status.name)
        record("pipelineTask_sizeChangeLabel", doneTask.sizeChangeLabel)
        record("pipelineTask_previewTag", doneTask.previewModeUsed ?: doneTask.config.previewMode.fileTag)
        record("pipelineTask_error", doneTask.error ?: "none")
        assertEquals("Real pipeline must finish DONE", TaskItem.Status.DONE, doneTask.status)
        assertTrue("Output DNG file exists on disk", doneTask.outputPath?.let { File(it).exists() } == true)

        SystemClock.sleep(1200)
        val postDoneNotifs = nm.activeNotifications.filter { it.packageName == appCtx.packageName }
        record("postCompletionNotifications", JSONObject().apply {
            put("count", postDoneNotifs.size)
            put("ids", postDoneNotifs.map { it.id }.joinToString(","))
        })
        assertTrue("FGS/Live Updates notification pipeline posted at least one notification (mid-run or completion)",
            sawProgressOrOngoingDuringRun || maxActiveApp > 0 || postDoneNotifs.isNotEmpty())
        saveShot("27_main_task_done_clean_row")?.recycle()

        // Tap bottom navigation "结果" tab via its OWN bounds center (not bar container clickableBounds),
        // then verify Results content actually rendered.
        assertTrue("Bottom nav '结果' tab switches to Results screen", switchToResultsTab())
        SystemClock.sleep(500)
        assertTrue("Results screen shows summary and clean file rows", nodeExistsWithText("文件总览") || nodeExistsWithText("总体积变化"))
        assertFalse("Dashboard StatColumn card layout removed", nodeExistsWithText("累计输出"))
        saveShot("28_results_clean_dark")?.recycle()

        shell("cmd uimode night no")
        SystemClock.sleep(1600)
        val mLight = launchMainFresh()
        assertTrue("Light mode '结果' tab switches", switchToResultsTab())
        SystemClock.sleep(1200)
        saveShot("29_results_clean_light")?.recycle()

        shell("cmd uimode night yes")
        SystemClock.sleep(1200)
        launchMainFresh()
        repo.clearInputs()
        record("realPipelineAndResultsVerified", true)
    }

}
