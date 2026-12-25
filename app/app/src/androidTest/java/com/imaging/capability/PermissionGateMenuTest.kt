package com.imaging.capability

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Rect
import android.hardware.input.InputManager
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.content.ContextCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.imaging.capability.ui.panel.SeamlessHostActivity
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

@RunWith(AndroidJUnit4::class)
class PermissionGateMenuTest {

    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val appCtx: Context get() = inst.targetContext.applicationContext
    private val lock = Object()
    private val resumedMap = LinkedHashMap<String, Activity>()
    private val liveSet: MutableSet<Activity> = Collections.synchronizedSet(LinkedHashSet())
    private var callbacksRegistered = false
    private val summaryJson = JSONObject()
    private var logWatermarkMs = 0L

    private data class A11yItem(val text: String?, val desc: String?, val bounds: Rect, val clickableBounds: Rect?)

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

    private fun outDir(): File {
        val d = File(appCtx.getExternalFilesDir(null), "unified_morph").apply { mkdirs() }
        summaryJson.put("savedAt", System.currentTimeMillis())
        return d
    }

    private fun saveSummary(name: String) {
        val dir = outDir()
        File(dir, name).writeText(summaryJson.toString(2))
    }

    private fun record(key: String, value: Any?) {
        summaryJson.put(key, value)
        android.util.Log.i("PermGateIT", "$key -> $value")
    }

    private fun shell(cmd: String) {
        inst.uiAutomation.executeShellCommand(cmd).close()
    }

    private fun shellRead(cmd: String): String {
        val pfd = inst.uiAutomation.executeShellCommand(cmd)
        return pfd.use { fd ->
            java.io.BufferedInputStream(java.io.FileInputStream(fd.fileDescriptor)).bufferedReader().use { it.readText() }
        }
    }

    fun currentFocusLine(): String =
        runCatching {
            val dump = shellRead("dumpsys activity activities")
            dump.lineSequence().firstOrNull { it.contains("topResumedActivity=") }?.trim()
                ?: dump.lineSequence().firstOrNull { it.contains("mResumedActivity") }?.trim()
                ?: runCatching { shellRead("dumpsys window | grep mCurrentFocus") }.getOrDefault("").trim()
        }.getOrDefault("").trim()

    private fun findViews(root: View?, out: MutableList<View> = ArrayList(), predicate: (View) -> Boolean): MutableList<View> {
        if (root == null) return out
        if (predicate(root)) out.add(root)
        if (root is android.view.ViewGroup) {
            for (i in 0 until root.childCount) findViews(root.getChildAt(i), out, predicate)
        }
        return out
    }

    private fun accessoryPoint(act: Activity, end: Boolean): Pair<Float, Float> {
        val host = findViews(act.window.decorView) { it.javaClass.name.endsWith("GalleryBottomBarHost") }.firstOrNull()
        if (host != null) {
            val mName = if (end) "getEndAccessoryView" else "getStartAccessoryView"
            val m = host.javaClass.methods.firstOrNull { it.name == mName && it.parameterCount == 0 }
            val sv = runCatching { m?.invoke(host) as? View }.getOrNull()
            if (sv != null && sv.width > 0) {
                val loc = IntArray(2)
                sv.getLocationOnScreen(loc)
                return (loc[0] + sv.width / 2f) to (loc[1] + sv.height / 2f)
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

    private fun tapNode(predicate: (A11yItem) -> Boolean): Boolean {
        repeat(6) {
            val target = collectA11y().firstOrNull(predicate)
            val r = target?.let { it.clickableBounds ?: it.bounds }
            if (r != null && r.width() > 0 && r.height() > 0 && r.top >= 0 && r.bottom <= appCtx.resources.displayMetrics.heightPixels) {
                tap(r.centerX().toFloat(), r.centerY().toFloat())
                return true
            }
            SystemClock.sleep(300)
        }
        return false
    }

    private fun tapViewDesc(desc: String): Boolean {
        for (i in 0 until 8) {
            val found = findViews(inst.targetContext.let { null } ?: run {
                // search decorView of resumed MainActivity or active app windows via root
                val a = resumed(MainActivity::class.java)
                a?.window?.decorView
            }) { it.contentDescription?.toString() == desc }.firstOrNull()
            if (found != null && found.width > 0 && found.height > 0) {
                val loc = IntArray(2)
                found.getLocationOnScreen(loc)
                val cx = loc[0] + found.width / 2f
                val cy = loc[1] + found.height / 2f
                if (cy > 0 && cy < appCtx.resources.displayMetrics.heightPixels) {
                    tap(cx, cy)
                    return true
                }
            }
            SystemClock.sleep(250)
        }
        return false
    }

    private fun saveShot(name: String) {
        val dir = File(appCtx.getExternalFilesDir(null), "unified_morph").apply { mkdirs() }
        val bmp = inst.uiAutomation.takeScreenshot()
        FileOutputStream(File(dir, "$name.png")).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bmp.recycle()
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

    private fun overlayMode(main: MainActivity): Int {
        val ov = findViews(main.window.decorView) { it is StudioSpaceOverlay }.firstOrNull() ?: return -1
        var result = -1
        inst.runOnMainSync {
            val f = ov.javaClass.getDeclaredField("mode").apply { isAccessible = true }
            result = f.getInt(ov)
        }
        return result
    }

    private fun launchMain(): MainActivity {
        val intent = Intent(appCtx, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        }
        appCtx.startActivity(intent)
        val m = waitResumed(MainActivity::class.java, 10000) as MainActivity
        SystemClock.sleep(1400)
        return m
    }

    private fun assertMenuTwoOptionsOnly() {
        val items = collectA11y()
        val label1 = "系统相册"
        val label2 = "文件管理"
        val opt1Rows = items.count { it.desc == label1 }
        val opt2Rows = items.count { it.desc == label2 }
        record("menu_opt1RowCount", opt1Rows)
        record("menu_opt2RowCount", opt2Rows)
        assertEquals("Exactly one '系统相册' row expected", 1, opt1Rows)
        assertEquals("Exactly one '文件管理' row expected", 1, opt2Rows)
        assertTrue("TextView 1 visible", items.any { it.text == label1 })
        assertTrue("TextView 2 visible", items.any { it.text == label2 })
        assertFalse("Menu must NOT include settings engine row", items.any { it.text == "相册展开方式" })
        assertFalse("Menu must NOT include settings import group", items.any { it.text == "导入方式" })
        assertTrue("Menu header title 选择照片 visible", items.any { it.text == "选择照片" })
    }

    @Test(timeout = 180_000)
    fun test01_unpermittedPlusOpensHalfSheetMenuAndSystemPickers() {
        ensureTracker()
        outDir()
        // Precondition: full photo permission NOT granted (either fully denied or partial-only selected photos).
        assertFalse("Test must run without full READ_MEDIA_IMAGES", SeamlessMotionPrefs.hasFullPhotoPermission(appCtx))
        val imgGranted = ContextCompat.checkSelfPermission(appCtx, Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED
        val partialGranted = ContextCompat.checkSelfPermission(appCtx, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) == PackageManager.PERMISSION_GRANTED
        record("unperm_test_readMediaImagesGranted", imgGranted)
        record("unperm_test_partialSelectedGranted", partialGranted)
        assertFalse("READ_MEDIA_IMAGES must be false", imgGranted)

        shell("settings put secure navigation_mode 2")
        shell("cmd uimode night yes")
        SystemClock.sleep(1200)
        val main = launchMain()
        clearWatermark()
        val (px, py) = accessoryPoint(main, end = true)
        tap(px, py)

        assertTrue("Tapping + without full photo permission must open MODE_PICKER_MENU (mode=3)",
            waitUntil(5000) { overlayMode(main) == StudioSpaceOverlay.MODE_PICKER_MENU })
        SystemClock.sleep(1300)
        assertMenuTwoOptionsOnly()
        assertEquals("SeamlessHostActivity must NEVER start when unpermitted", 0, allLive(SeamlessHostActivity::class.java).size)

        val atLogs = logcatSnapshot("ActivityTaskManager:I MainActivity:I *:S")
        record("unperm_gate_logPresent", atLogs.contains("No full photo permission -> show half-sheet source picker menu"))
        assertTrue("MainActivity must log permission gate branch", atLogs.contains("No full photo permission -> show half-sheet source picker menu"))
        val amLogs = logcatSnapshot("ActivityTaskManager:I *:S")
        val startedPickerActivity = amLogs.lines().any { it.contains("START") && it.contains("SeamlessHostActivity") }
        record("unperm_seamlessHostActivitySTARTCount", amLogs.lines().count { it.contains("START") && it.contains("SeamlessHostActivity") })
        assertFalse("No full-screen SeamlessHostActivity START record allowed", startedPickerActivity)

        val focusMenu = currentFocusLine()
        record("unperm_menu_focus", focusMenu)
        assertFalse("Permission dialog must NOT auto-pop on tapping +", focusMenu.contains("permissioncontroller"))

        val ov = findViews(main.window.decorView) { it is StudioSpaceOverlay }.first() as StudioSpaceOverlay
        val frosted = runOnMainSync { ov.isFrostedMaterialApplied() }
        record("menu_frostedMaterialApplied_dark", frosted)
        assertTrue("Half-sheet menu must apply ColorOS 17 frosted material", frosted)
        saveShot("menu_unpermitted_dark")

        // Light theme screenshot of menu
        shell("cmd uimode night no")
        SystemClock.sleep(1500)
        assertEquals("Menu stays open across night-mode config change", StudioSpaceOverlay.MODE_PICKER_MENU, overlayMode(main))
        saveShot("menu_unpermitted_light")
        shell("cmd uimode night yes")
        SystemClock.sleep(1300)

        // Menu predictive back cancel (must rebound to open menu)
        clearWatermark()
        predictiveDrag(0.32f, 160, commit = false)
        SystemClock.sleep(1400)
        assertEquals("Cancelled predictive back must keep menu open", StudioSpaceOverlay.MODE_PICKER_MENU, overlayMode(main))
        assertTrue("Menu predictive cancel must log SurfaceMotion cancel",
            logcatSnapshot("SurfaceMotion:V *:S").contains("back cancel"))

        // Menu predictive back commit (must morph back to + source circle)
        clearWatermark()
        predictiveDrag(0.40f, 60, commit = true)
        assertTrue("Committed predictive back must close menu", waitUntil(6000) { overlayMode(main) == StudioSpaceOverlay.MODE_NONE })
        assertTrue("Menu predictive commit must log SurfaceMotion commit",
            logcatSnapshot("SurfaceMotion:V *:S").contains("back commit"))
        SystemClock.sleep(700)

        // Option 1: 系统相册 -> launches system Photo Picker (no permission needed)
        val (px1, py1) = accessoryPoint(main, end = true)
        tap(px1, py1)
        assertTrue("Menu reopens for option 1", waitUntil(4000) { overlayMode(main) == StudioSpaceOverlay.MODE_PICKER_MENU })
        SystemClock.sleep(900)
        clearWatermark()
        assertTrue("Tap option 1 row", tapNode { it.desc == "系统相册" } || tapViewDesc("系统相册"))
        SystemClock.sleep(2800)
        assertEquals("Menu must close after choosing option 1", StudioSpaceOverlay.MODE_NONE, overlayMode(main))
        assertEquals("Option 1 must NOT launch full-screen SeamlessHostActivity", 0, allLive(SeamlessHostActivity::class.java).size)
        val focusP1 = currentFocusLine()
        record("option1_foregroundFocus", focusP1)
        saveShot("option1_system_photo_picker")
        assertFalse("Option 1 foreground must not be our MainActivity, got: $focusP1", focusP1.contains("com.imaging.capability.MainActivity"))
        assertFalse("Option 1 foreground must not be permission dialog", focusP1.contains("permissioncontroller"))
        val sysAmLogs = logcatSnapshot("ActivityTaskManager:I *:S")
        val pickerStartLines = sysAmLogs.lines().filter { it.contains("START") && !it.contains("SeamlessHostActivity") }.takeLast(4).joinToString(" | ")
        record("option1_systemPickerStartLog", pickerStartLines)
        assertTrue("System Photo Picker activity must be started externally", pickerStartLines.isNotEmpty() || focusP1.lowercase().contains("picker"))

        backKey()
        assertNotNull("Back from system Photo Picker returns to MainActivity", waitResumed(MainActivity::class.java, 6000))
        SystemClock.sleep(1300)

        // Option 2: 文件管理 -> launches system SAF DocumentsUI (no permission needed)
        val (px2, py2) = accessoryPoint(main, end = true)
        tap(px2, py2)
        assertTrue("Menu reopens for option 2", waitUntil(4000) { overlayMode(main) == StudioSpaceOverlay.MODE_PICKER_MENU })
        SystemClock.sleep(900)
        clearWatermark()
        assertTrue("Tap option 2 row", tapNode { it.desc == "文件管理" } || tapViewDesc("文件管理"))
        SystemClock.sleep(2800)
        assertEquals("Menu must close after choosing option 2", StudioSpaceOverlay.MODE_NONE, overlayMode(main))
        assertEquals("Option 2 must NOT launch full-screen SeamlessHostActivity", 0, allLive(SeamlessHostActivity::class.java).size)
        val focusS = currentFocusLine()
        record("option2_foregroundFocus", focusS)
        saveShot("option2_system_file_picker")
        assertFalse("Option 2 foreground must be external system file picker, got $focusS", focusS.contains("com.imaging.capability.MainActivity"))
        assertFalse("Option 2 must not show permission dialog", focusS.contains("permissioncontroller"))
        val safAmLogs = logcatSnapshot("ActivityTaskManager:I *:S")
        val safStartLines = safAmLogs.lines().filter { it.contains("START") && !it.contains("SeamlessHostActivity") }.takeLast(4).joinToString(" | ")
        record("option2_systemFilePickerStartLog", safStartLines)
        assertTrue("System file picker activity START must be logged", safStartLines.contains("START"))

        backKey()
        assertNotNull("Back from system file picker returns to MainActivity", waitResumed(MainActivity::class.java, 6000))
        SystemClock.sleep(1200)
        saveSummary("permission_gate_menu_summary.json")
    }

    private fun <T> runOnMainSync(block: () -> T): T {
        var res: Any? = null
        inst.runOnMainSync { res = block() }
        @Suppress("UNCHECKED_CAST")
        return res as T
    }
}
