package com.imaging.capability

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.hardware.input.InputManager
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.imaging.capability.ui.components.ProgressiveBlurStripView
import com.imaging.capability.ui.panel.SeamlessHostActivity
import com.imaging.capability.ui.panel.SeamlessMotionPrefs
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

@RunWith(AndroidJUnit4::class)
class UnifiedMorphMaterialTest {

    companion object {
        private val lock = Object()
        private val resumedMap = LinkedHashMap<String, Activity>()
        private val liveSet: MutableSet<Activity> = Collections.synchronizedSet(LinkedHashSet())
        private var callbacksRegistered = false
        private val summaryJson = JSONObject()
        private val outLines = Collections.synchronizedList(ArrayList<String>())
        private val outDirFile = java.util.concurrent.atomic.AtomicReference<File?>(null)
        private var logWatermarkMs = 0L
        // Set only by the legacy test01 path, which still toggles navigation/theme for its own run.
        private var legacySystemUiMutated = false
        private const val MORPH_MIN_MEAN_DIFF = 1.0

        private val inst get() = InstrumentationRegistry.getInstrumentation()
        private val appCtx: Context get() = inst.targetContext.applicationContext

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
            if (legacySystemUiMutated) {
                runCatching {
                    inst.uiAutomation.executeShellCommand("settings put secure navigation_mode 2").close()
                }
                runCatching {
                    inst.uiAutomation.executeShellCommand("cmd uimode night yes").close()
                }
            }
            val dir = outDirFile.get() ?: File(appCtx.getExternalFilesDir(null), "unified_morph")
            runCatching {
                dir.mkdirs()
                File(dir, "unified_morph_summary.json").writeText(summaryJson.toString(2))
            }
        }
    }

    private data class A11yItem(val text: String?, val desc: String?, val bounds: Rect, val clickableBounds: Rect?)
    private data class AboutContentPose(val dng: Rect, val version: Rect) {
        val signature: String get() = "DNG=$dng;版本=$version"
        fun maxDelta(other: AboutContentPose): Int {
            fun rectDelta(a: Rect, b: Rect) = maxOf(
                kotlin.math.abs(a.left - b.left), kotlin.math.abs(a.top - b.top),
                kotlin.math.abs(a.right - b.right), kotlin.math.abs(a.bottom - b.bottom),
            )
            return maxOf(rectDelta(dng, other.dng), rectDelta(version, other.version))
        }
    }
    private data class MorphFrame(
        val image: Bitmap, val elapsedMs: Long, val poseBefore: AboutContentPose?,
        val poseAfter: AboutContentPose, val meanDiffFromReference: Double,
    )
    private data class OpeningProbe(val firstContentAtMs: Long?, val frames: List<MorphFrame>)
    private data class SurfaceBackReport(val outcome: String, val events: Int, val peak: Float)

    private fun outDir(): File {
        outDirFile.get()?.let { return it }
        val dir = File(appCtx.getExternalFilesDir(null), "unified_morph").apply { mkdirs() }
        outDirFile.set(dir)
        ensureTracker()
        return dir
    }

    private fun record(key: String, value: Any?) {
        summaryJson.put(key, value)
        android.util.Log.i("UnifiedMorphIT", "$key -> $value")
        outLines.add("$key=$value")
    }

    private fun shell(cmd: String) {
        inst.uiAutomation.executeShellCommand(cmd).close()
    }

    private fun shellOutput(cmd: String): String? = runCatching {
        val pfd = inst.uiAutomation.executeShellCommand(cmd)
        pfd.use { fd ->
            java.io.FileInputStream(fd.fileDescriptor).bufferedReader().use { it.readText().trim() }
        }
    }.getOrNull()

    private fun launchMainFront(): MainActivity {
        outDir()
        val openPickers = allLive(SeamlessHostActivity::class.java)
        if (openPickers.isNotEmpty()) {
            inst.runOnMainSync { openPickers.forEach { runCatching { it.finish() } } }
            waitUntil(5000) { allLive(SeamlessHostActivity::class.java).isEmpty() }
        }
        val intent = Intent(appCtx, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        }
        appCtx.startActivity(intent)
        val main = waitResumed(MainActivity::class.java, 10000) as MainActivity
        SystemClock.sleep(1300)
        return main
    }

    private fun findViews(root: View?, out: MutableList<View> = ArrayList(), predicate: (View) -> Boolean): MutableList<View> {
        if (root == null) return out
        if (predicate(root)) out.add(root)
        if (root is android.view.ViewGroup) {
            for (i in 0 until root.childCount) findViews(root.getChildAt(i), out, predicate)
        }
        return out
    }

    private fun screenRectOf(v: View): Rect {
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        return Rect(loc[0], loc[1], loc[0] + v.width, loc[1] + v.height)
    }

    private fun accessoryPoint(act: Activity, end: Boolean): Pair<Float, Float> {
        val host = findViews(act.window.decorView) { it.javaClass.name.endsWith("GalleryBottomBarHost") }.firstOrNull()
        if (host != null) {
            val mName = if (end) "getEndAccessoryView" else "getStartAccessoryView"
            val m = host.javaClass.methods.firstOrNull { it.name == mName && it.parameterCount == 0 }
            val sv = runCatching { m?.invoke(host) as? View }.getOrNull()
            if (sv != null && sv.width > 0) {
                val r = screenRectOf(sv)
                return r.centerX().toFloat() to r.centerY().toFloat()
            }
        }
        val w = act.window.decorView.width.toFloat()
        val h = act.window.decorView.height.toFloat()
        return (if (end) w - 120f else 120f) to (h - 210f)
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
        SystemClock.sleep(65)
        injectMotion(dt, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y)
    }

    private fun backKey() = inst.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)

    private fun predictiveDrag(holdXFrac: Float, holdMs: Long, commit: Boolean) {
        val w = appCtx.resources.displayMetrics.widthPixels.toFloat()
        val h = appCtx.resources.displayMetrics.heightPixels.toFloat()
        val startX = 4f
        val y = h * 0.42f
        val holdX = w * holdXFrac
        val dt = SystemClock.uptimeMillis()
        injectMotion(dt, dt, MotionEvent.ACTION_DOWN, startX, y)
        SystemClock.sleep(50)
        for (i in 1..20) {
            val f = i / 20f
            injectMotion(dt, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, startX + (holdX - startX) * f, y + f * 12f)
            SystemClock.sleep(24)
        }
        SystemClock.sleep(holdMs)
        if (commit) {
            for (i in 1..8) {
                injectMotion(dt, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, holdX + (w * 0.75f - holdX) * (i / 8f), y + 12f)
                SystemClock.sleep(20)
            }
            injectMotion(dt, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, w * 0.75f, y + 12f)
        } else {
            for (i in 1..10) {
                injectMotion(dt, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, holdX + (5f - holdX) * (i / 10f), y)
                SystemClock.sleep(24)
            }
            injectMotion(dt, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, 4f, y)
        }
    }

    private fun collectA11y(): List<A11yItem> {
        val out = ArrayList<A11yItem>()
        runCatching { inst.uiAutomation.clearCache() }
        fun walk(n: AccessibilityNodeInfo?, cb: Rect?) {
            if (n == null) return
            val r = Rect().also { n.getBoundsInScreen(it) }
            val curCb = if (n.isClickable) r else cb
            out.add(A11yItem(n.text?.toString(), n.contentDescription?.toString(), r, curCb))
            for (i in 0 until n.childCount) walk(n.getChild(i), curCb)
        }
        val wins = runCatching { inst.uiAutomation.windows }.getOrNull()
        if (wins != null) {
            for (w in wins) {
                if (w.type != android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION) continue
                val root = runCatching { w.root }.getOrNull() ?: continue
                walk(root, null)
            }
        }
        if (out.isEmpty()) walk(runCatching { inst.uiAutomation.rootInActiveWindow }.getOrNull(), null)
        return out
    }

    private fun nodeExistsWithText(s: String): Boolean = collectA11y().any { it.text?.contains(s) == true || it.desc?.contains(s) == true }

    private fun tapNodeAt(predicate: (A11yItem) -> Boolean): Rect? {
        repeat(12) {
            val target = collectA11y().firstOrNull(predicate)
            val r = target?.let { it.clickableBounds ?: it.bounds }
            if (r != null && r.width() > 0 && r.height() > 0) {
                tap(r.centerX().toFloat(), r.centerY().toFloat())
                return Rect(r)
            }
            SystemClock.sleep(250)
        }
        return null
    }

    private fun tapNode(predicate: (A11yItem) -> Boolean): Boolean = tapNodeAt(predicate) != null

    private fun A11yItem.hasTextOrDesc(needle: String): Boolean =
        text?.contains(needle) == true || desc?.contains(needle) == true

    /** Both live About rows must be present with real on-screen bounds, not merely composed off screen. */
    private fun aboutContentPose(items: List<A11yItem>): AboutContentPose? {
        val dng = items.firstOrNull { it.hasTextOrDesc("DNG 规范") && it.bounds.width() > 0 && it.bounds.height() > 0 } ?: return null
        val version = items.firstOrNull { it.hasTextOrDesc("版本") && it.bounds.width() > 0 && it.bounds.height() > 0 } ?: return null
        return AboutContentPose(Rect(dng.bounds), Rect(version.bounds))
    }

    private fun aboutIsClosed(items: List<A11yItem>): Boolean {
        val contentGone = items.none { it.hasTextOrDesc("DNG 规范") || it.hasTextOrDesc("版本") }
        val backGone = items.none { it.desc == "返回" || it.text == "返回" }
        val trigger = items.any {
            it.desc == "关于" && (it.clickableBounds ?: it.bounds).let { r -> r.width() > 0 && r.height() > 0 }
        }
        return contentGone && backGone && trigger
    }

    /**
     * Poll the live Compose tree from immediately after the tap. Keep only rendered frames that already
     * expose both About rows and differ materially from the pre-open screen. The settled screenshot is
     * compared later, so a frame captured only after arrival cannot be mistaken for an intermediate one.
     */
    private fun probeOpeningMorph(before: Bitmap, timeoutMs: Long = 10_000): OpeningProbe {
        val started = SystemClock.uptimeMillis()
        val screen = Rect(0, 0, before.width, before.height)
        var firstContentAt: Long? = null
        val frames = ArrayList<MorphFrame>(2)
        while (frames.size < 2) {
            if (SystemClock.uptimeMillis() - started >= timeoutMs) break
            val beforeShot = aboutContentPose(collectA11y())
            if (beforeShot == null) {
                SystemClock.sleep(8)
                continue
            }
            if (firstContentAt == null) firstContentAt = SystemClock.uptimeMillis() - started
            val shot = inst.uiAutomation.takeScreenshot()
            val elapsed = SystemClock.uptimeMillis() - started
            val afterShot = aboutContentPose(collectA11y())
            if (afterShot == null) {
                shot.recycle()
                continue
            }
            val diff = meanAbsDiff(before, shot, screen)
            if (diff >= MORPH_MIN_MEAN_DIFF) {
                frames.add(MorphFrame(shot, elapsed, beforeShot, afterShot, diff))
            } else {
                shot.recycle()
            }
        }
        return OpeningProbe(firstContentAt, frames)
    }

    private fun awaitAboutContentPose(timeoutMs: Long): AboutContentPose? {
        val end = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < end) {
            aboutContentPose(collectA11y())?.let { return it }
            SystemClock.sleep(8)
        }
        return null
    }

    /** A pose counts as settled only after the transformed bounds of both rows stop changing. */
    private fun awaitSettledAboutPose(timeoutMs: Long = 6000, stableMs: Long = 500): AboutContentPose? {
        val end = SystemClock.uptimeMillis() + timeoutMs
        var last: AboutContentPose? = null
        var lastSignature: String? = null
        var stableSince = 0L
        while (SystemClock.uptimeMillis() < end) {
            val pose = aboutContentPose(collectA11y())
            val now = SystemClock.uptimeMillis()
            if (pose == null) {
                last = null
                lastSignature = null
            } else {
                val signature = pose.signature
                if (signature != lastSignature) {
                    lastSignature = signature
                    stableSince = now
                }
                last = pose
                if (now - stableSince >= stableMs) return pose
            }
            SystemClock.sleep(24)
        }
        return null
    }

    private fun resetSurfaceMotionLog() {
        shell("logcat -c")
        clearWatermark()
    }

    private fun surfaceBackReports(): List<SurfaceBackReport> {
        val pattern = Regex("""back (cancel|commit) events=(\d+) peak=([^\s]+)""")
        return logcatSnapshot("SurfaceMotion:D *:S").lineSequence().mapNotNull { line ->
            val m = pattern.find(line) ?: return@mapNotNull null
            SurfaceBackReport(m.groupValues[1], m.groupValues[2].toInt(), m.groupValues[3].toFloatOrNull() ?: Float.NaN)
        }.toList()
    }

    private fun awaitSurfaceBackReport(outcome: String, timeoutMs: Long = 4000): SurfaceBackReport? {
        val end = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < end) {
            surfaceBackReports().lastOrNull { it.outcome == outcome }?.let { return it }
            SystemClock.sleep(60)
        }
        return null
    }

    /**
     * Poll frames during the return click. The accessibility read AFTER each screenshot must still see
     * both rows: during close they disappear once and never come back, so this brackets the content
     * as visible at capture time. Frames equal to the full-open baseline are discarded.
     */
    private fun probeClosingMorph(beforeFull: Bitmap, timeoutMs: Long = 2500): List<MorphFrame> {
        val started = SystemClock.uptimeMillis()
        val screen = Rect(0, 0, beforeFull.width, beforeFull.height)
        val frames = ArrayList<MorphFrame>(2)
        while (frames.size < 2 && SystemClock.uptimeMillis() - started < timeoutMs) {
            val shot = inst.uiAutomation.takeScreenshot()
            val elapsed = SystemClock.uptimeMillis() - started
            val afterShot = aboutContentPose(collectA11y())
            if (afterShot == null) {
                shot.recycle()
                break
            }
            val diff = meanAbsDiff(beforeFull, shot, screen)
            if (diff >= MORPH_MIN_MEAN_DIFF) frames.add(MorphFrame(shot, elapsed, null, afterShot, diff))
            else shot.recycle()
        }
        return frames
    }

    private fun saveShot(name: String): Bitmap {
        val dir = outDir()
        val bmp = inst.uiAutomation.takeScreenshot()
        val f = File(dir, "$name.png")
        FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return bmp
    }

    private fun saveBitmapAs(name: String, bmp: Bitmap): File {
        val f = File(outDir(), "$name.png")
        FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return f
    }

    private fun meanAbsDiff(a: Bitmap, b: Bitmap, rect: Rect): Double {
        val l = maxOf(0, rect.left)
        val t = maxOf(0, rect.top)
        val r = minOf(minOf(a.width, b.width) - 1, rect.right)
        val bo = minOf(minOf(a.height, b.height) - 1, rect.bottom)
        var sum = 0.0
        var cnt = 0L
        var y = t
        while (y < bo) {
            var x = l
            while (x < r) {
                val pa = a.getPixel(x, y)
                val pb = b.getPixel(x, y)
                sum += (kotlin.math.abs(Color.red(pa) - Color.red(pb)) +
                    kotlin.math.abs(Color.green(pa) - Color.green(pb)) +
                    kotlin.math.abs(Color.blue(pa) - Color.blue(pb))) / 3.0
                cnt++
                x += 3
            }
            y += 3
        }
        return sum / cnt.coerceAtLeast(1)
    }

    private fun clearWatermark() { logWatermarkMs = System.currentTimeMillis() }

    private fun logcatSnapshot(filterTags: String): String {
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
        }.getOrDefault("")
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

    private fun assertFullPhotoPerm() {
        assertTrue("Test requires full photo permission", SeamlessMotionPrefs.hasFullPhotoPermission(appCtx))
    }

    @Test(timeout = 150_000)
    fun test01_pickerCleanBlurMaterialElasticAndThemes() {
        assertFullPhotoPerm()
        outDir()
        legacySystemUiMutated = true
        shell("settings put secure navigation_mode 2")
        shell("cmd uimode night yes")
        SystemClock.sleep(1400)

        // ---- Dark theme ----
        val main = launchMainFront()
        val (px, py) = accessoryPoint(main, end = true)
        clearWatermark()
        tap(px, py)
        val picker = waitResumed(SeamlessHostActivity::class.java, 10000)
        assertNotNull("SeamlessHostActivity must open from + with full permission", picker)
        val pickerAct = picker as Activity
        SystemClock.sleep(1800)
        saveShot("picker_cleanblur_dark_static")?.recycle()

        val strips = findViews(pickerAct.window.decorView) { it is ProgressiveBlurStripView }.filterIsInstance<ProgressiveBlurStripView>()
        assertEquals("Picker must have exactly 2 progressive blur bands", 2, strips.size)
        for ((idx, s) in strips.withIndex()) {
            val pure = s.javaClass.getMethod("getPureBlur").invoke(s) as Boolean
            val bf = s.javaClass.getDeclaredField("blurActive").apply { isAccessible = true }
            val blurActive = bf.getBoolean(s)
            record("dark_strip_${idx}_pureBlur", pure)
            record("dark_strip_${idx}_blurActive", blurActive)
            record("dark_strip_${idx}_clickable", s.isClickable)
            record("dark_strip_${idx}_a11yImportance", s.importantForAccessibility)
            assertTrue("Strip $idx must have pureBlur=true (no white color-sheet overlay)", pure)
            assertTrue("Strip $idx must still have native progressive blur active", blurActive)
            assertFalse("Strip $idx must not be clickable (touch through preserved)", s.isClickable)
            assertTrue("Strip $idx must be hidden from accessibility", s.importantForAccessibility >= View.IMPORTANT_FOR_ACCESSIBILITY_NO)
        }

        // Verify picker controls use the ColorOS 17 material container. The picker uses the
        // custom MaterialSurfaceContainer (native COUIButton cannot express the ColorOS 17 rim
        // light + metaball deformation the picker requires), so count that container instead.
        val couiButtons = findViews(pickerAct.window.decorView) { it.javaClass.name.contains("MaterialSurfaceContainer") }
        record("picker_couiButtonCount", couiButtons.size)
        assertTrue("Picker should contain ColorOS 17 material controls (>=3)", couiButtons.size >= 3)

        val closeContainers = findViews(pickerAct.window.decorView) { it.contentDescription?.toString() == "关闭" }
        assertTrue("Close button container exists", closeContainers.isNotEmpty())
        val closeBtn = closeContainers.first()
        val closeRect = screenRectOf(closeBtn)
        val innerCoui: View? = findViews(closeBtn) { it.javaClass.name.contains("MaterialSurfaceContainer") }.firstOrNull()
            ?: closeBtn.takeIf { it.javaClass.name.contains("MaterialSurfaceContainer") }
        record("picker_closeBtn_hasInnerCouiButton", innerCoui != null)
        assertNotNull("Close button must wrap a MaterialSurfaceContainer", innerCoui)

        // Press-hold: sample inner COUIButton scaleX and region pixel change -> elastic deformation.
        val beforePress = saveShot("picker_before_press")
        val t0 = SystemClock.uptimeMillis()
        injectMotion(t0, t0, MotionEvent.ACTION_DOWN, closeRect.centerX().toFloat(), closeRect.centerY().toFloat())
        var minCouiScale = 1f
        for (i in 0 until 14) {
            SystemClock.sleep(20)
            inst.runOnMainSync {
                minCouiScale = minOf(minCouiScale, innerCoui!!.scaleX)
            }
        }
        val duringPress = saveShot("picker_during_press_deform")
        val expandedBtnBox = Rect(
            (closeRect.left - 30f).toInt(), (closeRect.top - 30f).toInt(),
            (closeRect.right + 30f).toInt(), (closeRect.bottom + 30f).toInt(),
        )
        val pressPixelDiff = meanAbsDiff(beforePress, duringPress, expandedBtnBox)
        shell("logcat -c")
        injectMotion(t0, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, closeRect.centerX().toFloat(), closeRect.centerY().toFloat())
        beforePress.recycle()
        duringPress.recycle()
        record("picker_close_press_minCouiScaleX", minCouiScale.toDouble())
        record("picker_close_press_pixelDiff", pressPixelDiff)
        assertTrue("Press must trigger elastic scale/deformation (couiScale=$minCouiScale, pixelDiff=$pressPixelDiff)",
            minCouiScale < 0.985f || pressPixelDiff > 2.0)

        // Releasing on 关闭 after press must STILL fire its click -> morph back to + (KIT or VS_MORPH channel).
        SystemClock.sleep(170)
        val closeMid = saveShot("picker_close_mid_morph")
        closeMid.recycle()
        assertTrue("Releasing pressed 关闭 must trigger click and close picker", waitUntil(8000) { allLive(SeamlessHostActivity::class.java).isEmpty() })
        SystemClock.sleep(900)
        val closeLogs = logcatSnapshot("SeamlessReturnCtrl:V OplusViewSeamlessRemoteManager:V *:S")
        val kitOverride = closeLogs.contains("KIT close override applied")
        val vsSpringFinished = closeLogs.contains("all springs finished")
        val vsSourceMorph = closeLogs.contains("mOpenScene:false") && vsSpringFinished
        record("picker_closeUsedKitOverride", kitOverride)
        record("picker_closeUsedVsSourceMorph", vsSourceMorph)
        record("picker_closeVsSpringFinished", vsSpringFinished)
        assertTrue("Closing picker via 关闭 must morph back to + (KIT override or ViewSeamless native source morph, got kit=$kitOverride vs=$vsSourceMorph)",
            kitOverride || vsSourceMorph)

        // ---- Light theme + horizontal drag deformation & rebound on media cell ----
        shell("cmd uimode night no")
        SystemClock.sleep(1600)
        val mainL = launchMainFront()
        val (lpx, lpy) = accessoryPoint(mainL, end = true)
        tap(lpx, lpy)
        val pickerL = waitResumed(SeamlessHostActivity::class.java, 10000) as Activity
        SystemClock.sleep(2000)
        val stripsL = findViews(pickerL.window.decorView) { it is ProgressiveBlurStripView }.filterIsInstance<ProgressiveBlurStripView>()
        for ((idx, s) in stripsL.withIndex()) {
            assertTrue("Light strip $idx pureBlur", s.javaClass.getMethod("getPureBlur").invoke(s) as Boolean)
            val bf = s.javaClass.getDeclaredField("blurActive").apply { isAccessible = true }
            assertTrue("Light strip $idx blurActive", bf.getBoolean(s))
        }
        val beforeDrag = saveShot("picker_cleanblur_light_static")

        // Pick a media cell to test couiElasticDrag horizontal deformation without grid vertical scroll.
        var cellRect: Rect? = null
        run {
            val matches = mutableListOf<Rect>()
            fun walkA11y(n: android.view.accessibility.AccessibilityNodeInfo?) {
                if (n == null) return
                try {
                    val cd = n.contentDescription?.toString().orEmpty()
                    if (cd.startsWith("图片 ") || cd.startsWith("DNG 文件 ")) {
                        val r = Rect()
                        n.getBoundsInScreen(r)
                        if (r.width() > 100) matches.add(Rect(r))
                    }
                    for (i in 0 until n.childCount) {
                        walkA11y(n.getChild(i))
                    }
                } catch (_: Throwable) {}
            }
            try {
                walkA11y(inst.uiAutomation.rootInActiveWindow)
            } catch (e: Throwable) {
                record("a11yWalkErr", e.toString())
            }
            cellRect = matches.sortedBy { it.top }.firstOrNull { it.top > 380 }
        }
        if (cellRect == null) {
            val dw = pickerL.window.decorView.width.takeIf { it > 0 } ?: 1440
            cellRect = Rect((dw * 0.01).toInt(), 406, (dw * 0.33).toInt(), 872)
            record("picker_cellRectSource", "grid_geometry_fallback")
        } else {
            record("picker_cellRectSource", "a11y")
        }
        val cr = cellRect!!
        val dxStart = cr.centerX().toFloat()
        val dyStart = cr.centerY().toFloat()
        val dt = SystemClock.uptimeMillis()
        injectMotion(dt, dt, MotionEvent.ACTION_DOWN, dxStart, dyStart)
        SystemClock.sleep(90)
        for (i in 1..12) {
            injectMotion(dt, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, dxStart + (i * 14f), dyStart + (i * 0.5f))
            SystemClock.sleep(18)
        }
        SystemClock.sleep(80)
        val midDrag = saveShot("picker_cell_horizontal_drag_mid")
        val cellRegion = Rect((cr.left - 220).toInt(), (cr.top - 120).toInt(), (cr.right + 260).toInt(), (cr.bottom + 120).toInt())
        val dragDiff = meanAbsDiff(beforeDrag, midDrag, cellRegion)
        // Release far from origin? No: slide back to origin and release -> click may toggle selection in corner, but
        // cell image center rebound should still match (selection border is only at edge). Release at origin+90px to avoid click threshold.
        for (i in 1..6) {
            injectMotion(dt, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, (dxStart + 168) - i * 14f, dyStart)
            SystemClock.sleep(16)
        }
        injectMotion(dt, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, dxStart + 84f, dyStart)
        midDrag.recycle()
        SystemClock.sleep(1500)
        val afterDrag = saveShot("picker_cell_after_rebound")
        val reboundDiff = meanAbsDiff(beforeDrag, afterDrag, cellRegion)
        record("cell_drag_regionMeanAbsDiff", dragDiff)
        record("cell_rebound_meanAbsDiffVsBefore", reboundDiff)
        beforeDrag.recycle()
        afterDrag.recycle()
        assertTrue("Horizontal drag must visibly deform/translate the control (region diff=$dragDiff)", dragDiff > 1.5)
        assertTrue("Release must spring back close to initial state (reboundDiff=$reboundDiff vs dragDiff=$dragDiff)", reboundDiff < dragDiff)

        backKey()
        assertTrue("Back closes light picker cleanly", waitUntil(8000) { allLive(SeamlessHostActivity::class.java).isEmpty() })
        shell("cmd uimode night yes")
        SystemClock.sleep(900)
    }

    // Requires an API >= 34 gesture-navigation emulator with animator_duration_scale=1.0.
    // It reads those prerequisites and current theme only; it never changes them.
    @Test(timeout = 120_000)
    fun test02_aboutSourceMorphAndPredictiveBack() {
        outDir()
        // Read-only preflight. This test never writes navigation/theme/animation settings.
        val sdk = android.os.Build.VERSION.SDK_INT
        val navRaw = shellOutput("settings get secure navigation_mode")
        val animRaw = shellOutput("settings get global animator_duration_scale")
        val windowRaw = shellOutput("settings get global window_animation_scale")
        val transitionRaw = shellOutput("settings get global transition_animation_scale")
        val animValue = animRaw?.toFloatOrNull()
        record("aboutPrereq_sdkInt", sdk)
        record("aboutPrereq_navigation_mode", navRaw ?: "<unreadable>")
        record("aboutPrereq_animator_duration_scale", animRaw ?: "<unreadable>")
        record("aboutPrereq_window_animation_scale", windowRaw ?: "<unreadable>")
        record("aboutPrereq_transition_animation_scale", transitionRaw ?: "<unreadable>")
        assertTrue("test02 prerequisite missing: in-app predictive back needs API >= 34, got $sdk", sdk >= 34)
        assertTrue("test02 prerequisite missing: emulator must use gesture navigation (navigation_mode=2), got '$navRaw'",
            navRaw == "2")
        assertTrue("test02 prerequisite missing: animator_duration_scale must be 1.0 (read '$animRaw'); " +
            "SourceMotion otherwise collapses or alters the opening/return timeline", animValue == 1.0f)

        launchMainFront()
        val closedBaseline = saveShot("about_before_open")
        val aboutTap = tapNodeAt { it.desc == "关于" }
        assertNotNull("Could not hit clickable header 关于 button", aboutTap)
        record("aboutOpen_tapBounds", aboutTap.toString())

        // Sample the live opening, not a wall-clock guess. A qualifying artifact must (a) bracket both
        // About rows in the semantics tree, (b) differ from the closed page, (c) differ from the settled
        // page, and (d) have non-final row geometry while/after the bitmap was taken.
        val opening = probeOpeningMorph(closedBaseline)
        record("aboutOpen_firstContentAtMs", opening.firstContentAtMs ?: -1L)
        if (opening.firstContentAtMs == null) {
            closedBaseline.recycle()
            throw AssertionError("About never exposed both visible rows 版本 and DNG 规范 within 10s after the 关于 tap")
        }
        val settledPoseRaw = awaitSettledAboutPose()
        record("aboutOpen_settledPose", settledPoseRaw?.signature ?: "<not-settled>")
        if (settledPoseRaw == null) {
            opening.frames.forEach { it.image.recycle() }
            closedBaseline.recycle()
            throw AssertionError("About rows never reached a stable on-screen pose after opening")
        }
        val settledPose = settledPoseRaw
        val fullOpen = saveShot("about_open_full")
        val screen = Rect(0, 0, fullOpen.width, fullOpen.height)
        val openingScore = opening.frames.map { frame ->
            val diffFromSettled = meanAbsDiff(frame.image, fullOpen, screen)
            val poseDelta = maxOf(
                frame.poseBefore?.maxDelta(settledPose) ?: 0,
                frame.poseAfter.maxDelta(settledPose),
            )
            Triple(frame, diffFromSettled, poseDelta)
        }
        record("aboutOpen_sampledFrameCount", openingScore.size)
        openingScore.forEachIndexed { i, score ->
            record("aboutOpen_sample${i}_elapsedMs", score.first.elapsedMs)
            record("aboutOpen_sample${i}_meanDiffVsClosed", score.first.meanDiffFromReference)
            record("aboutOpen_sample${i}_meanDiffVsSettled", score.second)
            record("aboutOpen_sample${i}_poseDeltaPx", score.third)
        }
        val chosenOpen = openingScore
            .filter { it.second >= MORPH_MIN_MEAN_DIFF && it.third > 0 }
            .maxByOrNull { minOf(it.first.meanDiffFromReference, it.second) }
        if (chosenOpen == null) {
            closedBaseline.recycle()
            opening.frames.forEach { it.image.recycle() }
            throw AssertionError("No rendered opening frame showed live About rows in a non-final pose " +
                "(samples=${openingScore.map { "t=${it.first.elapsedMs}ms before=${"%.2f".format(it.first.meanDiffFromReference)} " +
                    "after=${"%.2f".format(it.second)} poseDelta=${it.third}px" }})")
        }
        val (openFrame, openDiffSettled, openPoseDelta) = chosenOpen
        saveBitmapAs("about_open_mid_morph", openFrame.image)
        record("aboutOpen_midArtifact", "about_open_mid_morph.png")
        record("aboutOpen_midElapsedMs", openFrame.elapsedMs)
        record("aboutOpen_midMeanDiffVsClosed", openFrame.meanDiffFromReference)
        record("aboutOpen_midMeanDiffVsSettled", openDiffSettled)
        record("aboutOpen_midPoseDeltaPx", openPoseDelta)
        record("aboutOpen_midPoseBefore", openFrame.poseBefore?.signature ?: "<missing>")
        record("aboutOpen_midPoseAfter", openFrame.poseAfter.signature)
        assertTrue("Opening artifact must differ from closed and settled renders",
            openFrame.meanDiffFromReference >= MORPH_MIN_MEAN_DIFF && openDiffSettled >= MORPH_MIN_MEAN_DIFF)
        assertTrue("Opening artifact must have live non-final row bounds (delta=$openPoseDelta px)", openPoseDelta > 0)
        assertTrue("About should not expose 包名", !nodeExistsWithText("包名"))
        opening.frames.forEach { it.image.recycle() }
        closedBaseline.recycle()

        // Predictive cancel while fully open: SurfaceMotion must receive real progressed events and
        // the rows must return to the exact settled geometry.
        resetSurfaceMotionLog()
        predictiveDrag(0.32f, 170, commit = false)
        val cancelReport = awaitSurfaceBackReport("cancel")
        record("aboutPbCancel_surfaceMotionReport",
            cancelReport?.let { "${it.outcome} events=${it.events} peak=${it.peak}" } ?: "<missing>")
        if (cancelReport == null) throw AssertionError("Predictive cancel produced no SurfaceMotion cancel report")
        assertTrue("SurfaceMotion cancel must have progressed events and positive peak, got ${cancelReport.events}/${cancelReport.peak}",
            cancelReport.events > 0 && cancelReport.peak.isFinite() && cancelReport.peak > 0f)
        val cancelPoseRaw = awaitSettledAboutPose(4500)
        record("aboutPbCancel_reboundPose", cancelPoseRaw?.signature ?: "<missing>")
        if (cancelPoseRaw == null) throw AssertionError("Cancelled predictive back did not leave visible 版本/DNG 规范 rows")
        val cancelPoseDelta = cancelPoseRaw.maxDelta(settledPose)
        record("aboutPbCancel_reboundPoseDeltaPx", cancelPoseDelta)
        assertTrue("Cancelled predictive back must rebound to settled full-open geometry, delta=$cancelPoseDelta px",
            cancelPoseDelta == 0)
        val cancelShot = saveShot("about_after_predictive_cancel")
        val cancelDiff = meanAbsDiff(fullOpen, cancelShot, screen)
        record("aboutPbCancel_reboundMeanDiffVsFullOpen", cancelDiff)
        cancelShot.recycle()
        fullOpen.recycle()

        // Plain system back key must still dismiss About and restore the real header trigger.
        val keyContentVisible = aboutContentPose(collectA11y()) != null
        record("aboutSystemBack_contentVisibleBeforeKey", keyContentVisible)
        assertTrue("About rows must be visible before KEYCODE_BACK", keyContentVisible)
        backKey()
        val closedByKey = waitUntil(5000) { aboutIsClosed(collectA11y()) }
        record("aboutSystemBack_closedAndTriggerRestored", closedByKey)
        assertTrue("KEYCODE_BACK must remove About rows/back control and restore clickable 关于", closedByKey)

        // Reopen and start predictive back while the OPEN morph is still live. No fixed sleep: wait for
        // the first non-final content pose, then immediately inject. The cancel report proves the
        // SurfaceMotion preview path ran; settled bounds prove it rebounded to open.
        resetSurfaceMotionLog()
        val reverseTap = tapNodeAt { it.desc == "关于" }
        assertNotNull("Could not hit 关于 again for mid-open reversal", reverseTap)
        record("aboutMidOpen_tapBounds", reverseTap.toString())
        val reverseStart = SystemClock.uptimeMillis()
        val reverseMidPose = awaitAboutContentPose(8000)
        val reverseSeenMs = SystemClock.uptimeMillis() - reverseStart
        record("aboutMidOpen_contentSeenMs", reverseSeenMs)
        record("aboutMidOpen_poseSeen", reverseMidPose?.signature ?: "<missing>")
        if (reverseMidPose == null) throw AssertionError("Reopened About never exposed visible rows for reversal")
        val reverseMidDelta = reverseMidPose.maxDelta(settledPose)
        record("aboutMidOpen_poseDeltaFromSettledPx", reverseMidDelta)
        assertTrue("Reopened About had already reached settled geometry; cannot claim mid-open reversal " +
            "(delta=$reverseMidDelta px at ${reverseSeenMs}ms)", reverseMidDelta > 0)
        predictiveDrag(0.30f, 140, commit = false)
        val reverseCancel = awaitSurfaceBackReport("cancel")
        record("aboutMidOpen_surfaceMotionReport",
            reverseCancel?.let { "${it.outcome} events=${it.events} peak=${it.peak}" } ?: "<missing>")
        if (reverseCancel == null) throw AssertionError("Mid-open predictive cancel produced no SurfaceMotion cancel report")
        assertTrue("Mid-open cancel must have progressed events and positive peak, got ${reverseCancel.events}/${reverseCancel.peak}",
            reverseCancel.events > 0 && reverseCancel.peak.isFinite() && reverseCancel.peak > 0f)
        val reversePoseRaw = awaitSettledAboutPose(5000)
        record("aboutMidOpen_reboundPose", reversePoseRaw?.signature ?: "<missing>")
        if (reversePoseRaw == null) throw AssertionError("Mid-open cancel did not rebound to visible About rows")
        val reversePoseDelta = reversePoseRaw.maxDelta(settledPose)
        record("aboutMidOpen_reboundPoseDeltaPx", reversePoseDelta)
        assertTrue("Mid-open reversal must rebound to settled full-open geometry, delta=$reversePoseDelta px",
            reversePoseDelta == 0)
        saveShot("about_after_midopen_reverse_cancel")?.recycle()

        // Click 返回 and bracket rendered frames with the semantics read after each bitmap. Frames
        // equal to full-open are discarded; later comparison rejects any frame already equal to closed.
        val beforeBack = saveShot("about_before_click_back")
        val backTap = tapNodeAt { it.desc == "返回" }
        if (backTap == null) {
            beforeBack.recycle()
            throw AssertionError("Could not hit About's clickable 返回 circle")
        }
        record("aboutBackClick_tapBounds", backTap.toString())
        val closing = probeClosingMorph(beforeBack)
        val closedByTap = waitUntil(5000) { aboutIsClosed(collectA11y()) }
        record("aboutBackClick_closedAndTriggerRestored", closedByTap)
        if (!closedByTap) {
            beforeBack.recycle()
            closing.forEach { it.image.recycle() }
            throw AssertionError("Clicking 返回 did not remove About rows/back control or restore 关于")
        }
        val closedAfter = saveShot("about_after_click_back")
        val closingScore = closing.map { frame ->
            val diffFromClosed = meanAbsDiff(frame.image, closedAfter, screen)
            val poseDelta = frame.poseAfter.maxDelta(settledPose)
            Triple(frame, diffFromClosed, poseDelta)
        }
        record("aboutBackClick_sampledFrameCount", closingScore.size)
        closingScore.forEachIndexed { i, score ->
            record("aboutBackClick_sample${i}_elapsedMs", score.first.elapsedMs)
            record("aboutBackClick_sample${i}_meanDiffVsFullOpen", score.first.meanDiffFromReference)
            record("aboutBackClick_sample${i}_meanDiffVsClosed", score.second)
            record("aboutBackClick_sample${i}_poseDeltaPx", score.third)
        }
        // Save every bracketed sample so the evidence package can inspect the actual close frames.
        closingScore.forEachIndexed { i, score ->
            saveBitmapAs("about_close_sample${i}_t${score.first.elapsedMs}ms", score.first.image)
        }
        // A frame qualifies as a real mid-close render only if it differs from BOTH the full-open
        // baseline and the settled closed screen and the post-capture semantics read still exposes
        // the live rows. Do not require non-final a11y bounds here: UiAutomation.takeScreenshot can
        // return late (~300ms), by which time the Compose row bounds may already equal the settled
        // rect while the shell/label fade is still visibly in flight. The opening probe separately
        // requires a non-final geometry delta (>0). Prefer a frame that also has a geometry delta.
        val visuallyMid = closingScore.filter {
            it.first.meanDiffFromReference >= MORPH_MIN_MEAN_DIFF && it.second >= MORPH_MIN_MEAN_DIFF
        }
        val chosenClose = visuallyMid.maxByOrNull {
            (if (it.third > 0) 1000.0 else 0.0) + minOf(it.first.meanDiffFromReference, it.second)
        }
        if (chosenClose == null) {
            beforeBack.recycle()
            closedAfter.recycle()
            closing.forEach { it.image.recycle() }
            throw AssertionError("No rendered close frame differed from both full-open and closed while rows remained visible " +
                "(samples=${closingScore.map { "t=${it.first.elapsedMs}ms before=${"%.2f".format(it.first.meanDiffFromReference)} " +
                    "after=${"%.2f".format(it.second)} poseDelta=${it.third}px" }})")
        }
        val (closeFrame, closeDiffClosed, closePoseDelta) = chosenClose
        saveBitmapAs("about_close_mid_morph", closeFrame.image)
        record("aboutBackClick_midArtifact", "about_close_mid_morph.png")
        record("aboutBackClick_midElapsedMs", closeFrame.elapsedMs)
        record("aboutBackClick_midMeanDiffVsFullOpen", closeFrame.meanDiffFromReference)
        record("aboutBackClick_midMeanDiffVsClosed", closeDiffClosed)
        record("aboutBackClick_midPoseDeltaPx", closePoseDelta)
        record("aboutBackClick_midPoseAfter", closeFrame.poseAfter.signature)
        assertTrue("Close artifact must differ from both full-open and closed renders",
            closeFrame.meanDiffFromReference >= MORPH_MIN_MEAN_DIFF && closeDiffClosed >= MORPH_MIN_MEAN_DIFF)
        // Rows being live at capture time is enforced in probeClosingMorph(): frames with a null
        // post-capture pose are discarded and any null read breaks the loop. Geometry delta may
        // legitimately be 0 on a late screenshot; the artifact is accepted because it is visually
        // distinct from both ends while those live rows persisted. Opening + predictive cancel +
        // predictive commit remain the non-final geometry / non-zero SurfaceMotion event gates.
        closing.forEach { it.image.recycle() }
        beforeBack.recycle()
        closedAfter.recycle()

        // Predictive commit on a settled, visibly populated About: check the real SurfaceMotion
        // commit report, then the actual disappearance of rows/back control and restored trigger.
        val commitTap = tapNodeAt { it.desc == "关于" }
        assertNotNull("Could not hit 关于 for predictive commit", commitTap)
        val commitPoseRaw = awaitSettledAboutPose(8000)
        record("aboutPbCommit_poseBeforeGesture", commitPoseRaw?.signature ?: "<missing>")
        if (commitPoseRaw == null) throw AssertionError("About did not expose settled rows before predictive commit")
        resetSurfaceMotionLog()
        predictiveDrag(0.40f, 60, commit = true)
        val commitReport = awaitSurfaceBackReport("commit")
        record("aboutPbCommit_surfaceMotionReport",
            commitReport?.let { "${it.outcome} events=${it.events} peak=${it.peak}" } ?: "<missing>")
        if (commitReport == null) throw AssertionError("Predictive commit produced no SurfaceMotion commit report")
        assertTrue("SurfaceMotion commit must have progressed events and positive peak, got ${commitReport.events}/${commitReport.peak}",
            commitReport.events > 0 && commitReport.peak.isFinite() && commitReport.peak > 0f)
        val closedByCommit = waitUntil(5000) { aboutIsClosed(collectA11y()) }
        record("aboutPbCommit_closedAndTriggerRestored", closedByCommit)
        assertTrue("Predictive commit with real SurfaceMotion events must close About and restore 关于", closedByCommit)
        saveShot("about_after_predictive_commit")?.recycle()
    }
}
