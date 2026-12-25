package com.imaging.capability.ui.panel

import android.app.Activity
import kotlin.math.roundToInt
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.graphics.Paint
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.View
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.core.app.ActivityOptionsCompat
import com.itgsa.animation.sharedview.ViewAnimationConfig
import com.itgsa.animation.sharedview.ViewAnimationExtras
import com.itgsa.animation.sharedview.ViewAnimationListener
import com.itgsa.animation.sharedview.ViewAnimationManager
import com.itgsa.animation.sharedview.ViewAnimationType
import java.util.ArrayDeque
import java.util.Locale
import java.util.UUID
import java.lang.ref.WeakReference

/** User-visible engine preference for the full-screen picker launched from the white `+` button. */
enum class SeamlessEngineChoice(val prefValue: String, val label: String, val shortLabel: String) {
    AUTO("auto", "自动选择", "自动"),
    KIT("kit", "SharedView Kit", "SharedView Kit"),
    VIEW_SEAMLESS("vs", "系统 ViewSeamless", "ViewSeamless");

    companion object {
        fun fromPref(v: String?): SeamlessEngineChoice =
            entries.firstOrNull { it.prefValue == v } ?: AUTO
    }
}

object SeamlessMotionPrefs {
    private const val PREFS = "rawjxl_seamless_motion"
    private const val KEY_ENGINE = "engine"

    private fun sp(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun getEngine(context: Context): SeamlessEngineChoice = SeamlessEngineChoice.fromPref(sp(context).getString(KEY_ENGINE, null))
    fun setEngine(context: Context, choice: SeamlessEngineChoice) {
        sp(context).edit().putString(KEY_ENGINE, choice.prefValue).apply()
    }

    /**
     * Full photo library access check. Partial access (`READ_MEDIA_VISUAL_USER_SELECTED` on Android 14+
     * without `READ_MEDIA_IMAGES`) counts as NOT having full photo permission.
     */
    fun hasFullPhotoPermission(context: android.content.Context): Boolean {
        return if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            androidx.core.content.ContextCompat.checkSelfPermission(
                context, android.Manifest.permission.READ_MEDIA_IMAGES,
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        } else if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
            androidx.core.content.ContextCompat.checkSelfPermission(
                context, android.Manifest.permission.READ_EXTERNAL_STORAGE,
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }
}

/**
 * Thin, strict adapter over the official ITGSA SharedView Kit SDK (`gsai.sdk:sharedview-kit:1.0.0.5`).
 *
 * Rules enforced from official README & SharedViewDemo (`ExtrasHelper`, `HomePresenter`, `DetailPresenter`):
 * - `isViewAnimationSupported()` returns protocol version: `> 0` supported, `0` unsupported.
 * - Extended params are ONLY written when key is returned by `getViewAnimationExtras()` and its declared
 *   `type|...` type matches value's Kotlin/Java type (and array lengths / Rect / Bitmap validity hold).
 * - `backAnimType` and `fallbackAnimType` support sets are checked independently; if metadata's second
 *   segment lists `VIEW_ANIM_*` names, only listed enum values are allowed; bare `"int"` means writable
 *   with unknown exact set (official Q3).
 * - `bounds` coordinate space (`SCREEN` vs `WINDOW`) comes from `getViewAnimationExtras()[EXTRA_BOUNDS]`
 *   metadata (`rect|SCREEN|...` / `rect|WINDOW|...`), never guessed from device model or OS version.
 * - `color` equals the landing source list's background color (README Q8: prevents color ring on close).
 * - SDK code lives in KIT jar; runtime implementation is provided by ROM (`oplus-framework`). On devices
 *   without SharedView Kit ROM support `isViewAnimationSupported()` is 0 and callers fall back cleanly.
 */
object SharedViewKitBridge {
    private const val TAG = "SharedViewKitBridge"

    fun protocolVersion(): Int = try {
        ViewAnimationManager.isViewAnimationSupported()
    } catch (_: Throwable) {
        0
    }

    fun isSupported(): Boolean = protocolVersion() > 0

    fun getExtrasSafe(): Map<String, String>? = try {
        ViewAnimationManager.getViewAnimationExtras()?.filter { (k, v) -> k.isNotEmpty() && v.isNotEmpty() }
    } catch (t: Throwable) {
        Log.w(TAG, "getViewAnimationExtras failed", t)
        null
    }

    fun extractTypeName(meta: String?): String? {
        if (meta.isNullOrBlank()) return null
        val idx = meta.indexOf('|')
        val head = if (idx >= 0) meta.substring(0, idx) else meta
        return head.trim().ifEmpty { null }
    }

    /** Exact official README coordinate token parser. */
    fun parseBoundsCoordinateToken(metaValue: String? = getExtrasSafe()?.get(ViewAnimationExtras.EXTRA_BOUNDS)): String {
        if (metaValue.isNullOrBlank()) return "SCREEN"
        return runCatching {
            val parts = metaValue.split('|')
            if (parts.size >= 2) {
                val token = parts[1].trim().uppercase(Locale.ROOT)
                if (token == "SCREEN" || token == "WINDOW") return@runCatching token
            }
            if (metaValue.uppercase(Locale.ROOT).contains("WINDOW")) "WINDOW" else "SCREEN"
        }.getOrDefault("SCREEN")
    }

    private fun animTypeFromName(name: String): Int? = when (name.trim().uppercase(Locale.ROOT)) {
        "VIEW_ANIM_DEFAULT" -> ViewAnimationType.VIEW_ANIM_DEFAULT
        "VIEW_ANIM_NONE" -> ViewAnimationType.VIEW_ANIM_NONE
        "VIEW_ANIM_FOLLOW_SYSTEM" -> ViewAnimationType.VIEW_ANIM_FOLLOW_SYSTEM
        "VIEW_ANIM_FADE_OUT" -> ViewAnimationType.VIEW_ANIM_FADE_OUT
        "VIEW_ANIM_EXPLODE_OUT" -> ViewAnimationType.VIEW_ANIM_EXPLODE_OUT
        else -> null
    }

    /**
     * Parses machine-readable `int|VIEW_ANIM_DEFAULT,VIEW_ANIM_NONE|...` set; returns null when exact
     * set is unknown (e.g. bare `"int"`), per official README support-set rules.
     */
    fun parseSupportedAnimTypeSet(metaValue: String?): Set<Int>? {
        if (metaValue.isNullOrBlank()) return null
        return runCatching {
            val parts = metaValue.split('|')
            if (parts.size < 2) return@runCatching null
            val second = parts[1].trim()
            if (!second.contains("VIEW_ANIM_")) return@runCatching null
            val tokens = second.split(",")
            val out = LinkedHashSet<Int>()
            for (t in tokens) {
                val v = animTypeFromName(t) ?: return@runCatching emptySet()
                out.add(v)
            }
            out as Set<Int>
        }.getOrDefault(emptySet())
    }

    private fun isAnimTypeParamWritable(key: String, animType: Int, extras: Map<String, String>?): Boolean {
        val meta = extras?.get(key) ?: return false
        if (extractTypeName(meta) != "int") return false
        val set = parseSupportedAnimTypeSet(meta) ?: return true
        return set.contains(animType)
    }

    fun isBackAnimTypeWritable(animType: Int, extras: Map<String, String>? = getExtrasSafe()): Boolean =
        isAnimTypeParamWritable(ViewAnimationExtras.EXTRA_BACK_ANIM_TYPE, animType, extras)

    fun isFallbackAnimTypeWritable(animType: Int, extras: Map<String, String>? = getExtrasSafe()): Boolean =
        isAnimTypeParamWritable(ViewAnimationExtras.EXTRA_FALLBACK_ANIM_TYPE, animType, extras)

    /** Official ExtrasHelper.putExtraFromExtras semantics with explicit runtime type/size guards. */
    fun putTypedExtra(bundle: Bundle, extras: Map<String, String>?, key: String, value: Any?) {
        if (value == null || key.isEmpty()) return
        val type = extractTypeName(extras?.get(key)) ?: return
        try {
            when (type) {
                "boolean" -> if (value is Boolean) bundle.putBoolean(key, value)
                "int" -> if (value is Int) bundle.putInt(key, value)
                "long" -> if (value is Long) bundle.putLong(key, value)
                "float" -> if (value is Float) bundle.putFloat(key, value)
                "float[]" -> if (value is FloatArray && value.isNotEmpty()) bundle.putFloatArray(key, value.copyOf())
                "float[2]" -> if (value is FloatArray && value.size >= 2) {
                    bundle.putFloatArray(key, floatArrayOf(value[0], value[1]))
                }
                "string" -> if (value is String) bundle.putString(key, value)
                "Rect", "rect" -> if (value is Rect && value.width() > 0 && value.height() > 0) {
                    bundle.putParcelable(key, Rect(value))
                }
                "Bitmap", "bitmap" -> if (value is Bitmap && !value.isRecycled) bundle.putParcelable(key, value)
                else -> Unit
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Skip extra $key ($type): $t")
        }
    }

    /** Landing source list page background (`MainActivity` window + root background). */
    fun landingColor(activity: Activity): Int {
        val night = (activity.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        return if (night) 0xFF000000.toInt() else 0xFFF0F1F2.toInt()
    }

    /** Draws crisp round white `+` snapshot matching the bottom-bar `+` button. */
    fun createPlusSnapshot(w: Int, h: Int, sourceView: android.view.View? = null): Bitmap {
        val w = w.coerceAtLeast(2)
        val h = h.coerceAtLeast(2)
        val bmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bmp)
        // Crisp white round button + clean '+' drawn manually (identical between open & close, no COUI software-canvas artifacts).
        val bgPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.WHITE
            style = android.graphics.Paint.Style.FILL
        }
        canvas.drawCircle(w / 2f, h / 2f, minOf(w, h) / 2f, bgPaint)
        val sizePx = minOf(w, h).toFloat()
        val strokeW = sizePx * (6f / 196f)
        val lp = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.parseColor("#1A1A1A")
            strokeWidth = strokeW
            style = android.graphics.Paint.Style.STROKE
            strokeCap = android.graphics.Paint.Cap.ROUND
        }
        val cx = w / 2f - sizePx * (0.5f / 196f)
        val cy = h / 2f - sizePx * (1.5f / 196f)
        val half = ((sizePx * (56f / 196f)) - strokeW) / 2f
        canvas.drawLine(cx - half, cy, cx + half, cy, lp)
        canvas.drawLine(cx, cy - half, cx, cy + half, lp)
        return bmp
    }

    /** Converts a screen rect to window coordinates when window's origin on screen is known. */
    private fun screenRectToWindow(activity: Activity, screenRect: Rect): Rect {
        val decor = activity.window.decorView
        val screenLoc = IntArray(2).also { decor.getLocationOnScreen(it) }
        val winLoc = IntArray(2).also { decor.getLocationInWindow(it) }
        val dx = winLoc[0] - screenLoc[0]
        val dy = winLoc[1] - screenLoc[1]
        return Rect(screenRect.left + dx, screenRect.top + dy, screenRect.right + dx, screenRect.bottom + dy)
    }

    fun defaultPlusScreenRect(activity: Activity): Rect {
        val dm = activity.resources.displayMetrics
        val wb = activity.windowManager.currentWindowMetrics.bounds
        val cx = wb.right - 44f * dm.density
        val cy = wb.bottom - 64f * dm.density
        val r = 28f * dm.density
        return Rect((cx - r).toInt(), (cy - r).toInt(), (cx + r).toInt(), (cy + r).toInt())
    }

    // The pressed transform is transient. Map the unscaled layout centre into screen space so
    // the target does not drift by a few pixels when the gesture begins during a press.
    fun stableScreenBounds(view: View): Rect? {
        if (!view.isAttachedToWindow || view.width <= 0 || view.height <= 0) return null
        val xy = IntArray(2).also { view.getLocationOnScreen(it) }
        val left = xy[0] - (view.pivotX * (1f - view.scaleX) + view.translationX).roundToInt()
        val top = xy[1] - (view.pivotY * (1f - view.scaleY) + view.translationY).roundToInt()
        return Rect(left, top, left + view.width, top + view.height)
    }

    /**
     * Computes source bounds in the coordinate space declared by ROM (`SCREEN` or `WINDOW`).
     * Returns null when source view is unavailable/occluded/moved off-screen so callers choose a safe
     * non-morph close policy instead of animating into a wrong place.
     */

    fun resolveSourceBounds(activity: Activity, sourceView: View?, windowCoords: Boolean): Rect? {
        val screenRect: Rect? = if (sourceView != null && sourceView.isAttachedToWindow &&
            sourceView.width >= 8 && sourceView.height >= 8
        ) {
            val r = stableScreenBounds(sourceView) ?: return null
            val wb = activity.windowManager.currentWindowMetrics.bounds
            val inter = Rect(r)
            val visible = inter.intersect(wb) && inter.width() * inter.height() >= (r.width() * r.height() * 0.45f)
            if (visible) r else null
        } else null

        val chosen = screenRect ?: return null
        return if (windowCoords) screenRectToWindow(activity, chosen) else chosen
    }

}

/**
 * Single source of truth for cross-Activity launch ownership and live source-`+` lookup.
 *
 * Non-conflict guarantees:
 * - Each launch picks exactly ONE engine (`kit` / `vs` / `sys`) and records it in an explicit in-memory
 *   session table (`sessions`), never inferred later from `Activity.intent` (whose local `view_seamless_open`
 *   copy is NOT updated by ROM Binder when `FOLLOW_SYSTEM` strips it in system_server).
 * - Rapid double taps are debounced; starting a new launch while an earlier KIT close is still mid-flight
 *   cancels that unfinished animation via official `cancelCurrentViewAnimation()` first.
 * - Settings changes apply only to future launches and never mutate a live Activity's return owner.
 */
object SeamlessLaunchCoordinator {
    private const val TAG = "SeamlessLaunchCoord"

    const val ENGINE_KIT = "kit"
    const val ENGINE_VS = "vs"
    const val ENGINE_SYS = "sys"

    class SessionState(
        val id: String,
        @Volatile var engine: String,
        val landingColor: Int,
        val radiusPx: Float,
        val launchBoundsScreen: Rect,
        val launchWinW: Int,
        val launchWinH: Int,
    ) {
        // This bitmap is scoped to a single picker session. Only the main app window is sampled.
        var landingPage: Bitmap? = null
        @Volatile var openSettled: Boolean = false
        @Volatile var openCancelled: Boolean = false
        @Volatile var returnHandedToSystem: Boolean = false
        @Volatile var closeMorphStarted: Boolean = false
        // Application-local return owns the landing until finishLocalTransition()/destroy clears it.
        @Volatile var localReturnInFlight: Boolean = false

        @Volatile var onOpenSettledCallback: (() -> Unit)? = null
    }

    private val lock = Any()
    private val sessions = LinkedHashMap<String, SessionState>()
    private val retainedBitmaps = ArrayDeque<Bitmap>()

    @Volatile private var lastLaunchUptimeMs = 0L

    /** Live provider registered by MainActivity returning the bottom bar `+` button view. */
    @Volatile var liveSourceViewProvider: (() -> View?)? = null

    private var hiddenPlusView: WeakReference<View>? = null
    private var hiddenPlusPrevVisibility: Int = View.VISIBLE

    /**
     * Hide the real bottom-bar `+` trigger while the Picker is open/closing so the close morph lands
     * on an empty spot and only then swaps in the real button (no double `+` / size jump at the end).
     */
    fun hideSourcePlusForPicker(view: View? = null) {
        val v = view ?: liveSourceViewProvider?.invoke() ?: return
        // Idempotent ledger: a second hide of the same still-invisible view must not record
        // INVISIBLE as its "previous" visibility (that used to make the + unrecoverable forever
        // when a new picker launch overlapped the previous close/restore).
        if (hiddenPlusView?.get() === v && v.visibility == View.INVISIBLE) {
            Log.i(TAG, "hide source + for picker (already hidden; keeping original visibility)")
            return
        }
        hiddenPlusPrevVisibility = v.visibility
        hiddenPlusView = WeakReference(v)
        v.visibility = View.INVISIBLE
        Log.i(TAG, "hide source + for picker")
    }

    fun showSourcePlusAfterPicker() {
        if (!PickerReturnPolicy.shouldRestoreSourcePlus(hasClosingKitSession(), hasLocalReturnInFlight())) return
        val v = hiddenPlusView?.get() ?: return
        if (v.visibility == View.INVISIBLE) v.visibility = hiddenPlusPrevVisibility
        hiddenPlusView = null
        Log.i(TAG, "show source + after picker")
    }

    private fun putSession(s: SessionState) = synchronized(lock) {
        sessions[s.id] = s
        while (sessions.size > 12) {
            val it = sessions.keys.iterator()
            if (it.hasNext()) { it.next(); it.remove() } else break
        }
    }

    fun getSession(id: String?): SessionState? {
        if (id == null) return null
        return synchronized(lock) { sessions[id] }
    }

    fun removeSession(id: String?) {
        if (id == null) return
        synchronized(lock) { sessions.remove(id) }
    }

    private fun retainBitmap(b: Bitmap) = synchronized(retainedBitmaps) {
        retainedBitmaps.addLast(b)
        while (retainedBitmaps.size > 8) {
            val old = retainedBitmaps.removeFirst()
            if (!old.isRecycled) runCatching { old.recycle() }
        }
    }

    private fun hasClosingKitSession(): Boolean = synchronized(lock) {
        sessions.values.any { it.engine == ENGINE_KIT && it.closeMorphStarted }
    }

    private fun hasLocalReturnInFlight(): Boolean = synchronized(lock) {
        sessions.values.any { it.localReturnInFlight }
    }

    private fun createKitListener(s: SessionState): ViewAnimationListener = object : ViewAnimationListener {
        override fun onAnimationStart(animMode: Int) {
            Log.d(TAG, "KIT onAnimationStart animMode=$animMode session=${s.id}")
        }

        override fun onAnimationEnd(animMode: Int) {
            Log.i(TAG, "KIT onAnimationEnd animMode=$animMode session=${s.id}")
            when (animMode) {
                ViewAnimationManager.ANIM_MODE_OPEN -> markOpenSettled(s)
                ViewAnimationManager.ANIM_MODE_BACK -> {
                    s.closeMorphStarted = false
                    // Close morph finished landing on the `+` rect -> reveal the real button now.
                    val main = Handler(Looper.getMainLooper())
                    main.post { showSourcePlusAfterPicker() }
                }
            }
        }

        override fun onAnimationCancel(animMode: Int) {
            Log.i(TAG, "KIT onAnimationCancel animMode=$animMode session=${s.id}")
            if (animMode == ViewAnimationManager.ANIM_MODE_OPEN) {
                s.openCancelled = true
                markOpenSettled(s)
                val main = Handler(Looper.getMainLooper())
                main.post { showSourcePlusAfterPicker() }
            } else if (animMode == ViewAnimationManager.ANIM_MODE_BACK) {
                s.closeMorphStarted = false
                val main = Handler(Looper.getMainLooper())
                main.post { showSourcePlusAfterPicker() }
            }
        }
    }

    private fun markOpenSettled(s: SessionState) {
        s.openSettled = true
        val cb = s.onOpenSettledCallback
        if (cb != null) {
            val main = Handler(Looper.getMainLooper())
            main.post { cb() }
        }
    }

    /**
     * Unified `+` seamless picker launch used by `MainActivity` bottom bar `+` and seamless entry points.
     * Exactly one engine builds the ActivityOptions; no chained double-starts occur.
     */
    fun launchPicker(
        activity: com.imaging.capability.MainActivity,
        launcher: ActivityResultLauncher<Intent>,
        originView: View?,
        fallbackToSystemPicker: () -> Unit,
    ) {
        val now = SystemClock.uptimeMillis()
        // Anti accidental double-tap only (220ms). Never hard-cancel an in-flight close animation:
        // ROM ViewSeamlessRemoteTransition.mergeAnimation natively merges/reverses open & close transitions
        // (mReverseToActivityA when close interrupts open, mReverseToActivityB when reopen interrupts close).
        if (now - lastLaunchUptimeMs < 220L) {
            Log.i(TAG, "launchPicker debounced duplicate tap (${now - lastLaunchUptimeMs}ms)")
            return
        }
        lastLaunchUptimeMs = now
        if (hasClosingKitSession()) {
            Log.i(TAG, "launchPicker during closing KIT session -> allow native WMS/KIT transition merge/reverse")
        }

        val engineChoice = SeamlessMotionPrefs.getEngine(activity)
        val sessionId = UUID.randomUUID().toString()
        val landingColor = SharedViewKitBridge.landingColor(activity)
        val winBounds = activity.windowManager.currentWindowMetrics.bounds

        // Screen anchor for tracking & private bridge
        val sourceScreenRect = originView?.let { SharedViewKitBridge.stableScreenBounds(it) }
            ?: SharedViewKitBridge.defaultPlusScreenRect(activity)
        val radiusPx = (minOf(sourceScreenRect.width(), sourceScreenRect.height()) / 2f).coerceAtLeast(0f)

        val session = SessionState(
            id = sessionId,
            engine = ENGINE_SYS,
            landingColor = landingColor,
            radiusPx = radiusPx,
            launchBoundsScreen = Rect(sourceScreenRect),
            launchWinW = winBounds.width(),
            launchWinH = winBounds.height(),
        )

        var chosenEngine = ENGINE_SYS
        var options: ActivityOptionsCompat? = null
        var kitListener: ViewAnimationListener? = null

        // Path 1: Official SharedView Kit (only channel invoked in this branch when selected)
        if (engineChoice != SeamlessEngineChoice.VIEW_SEAMLESS && SharedViewKitBridge.isSupported()) {
            try {
            val useWindow = SharedViewKitBridge.parseBoundsCoordinateToken() == "WINDOW"
            val kitBounds = SharedViewKitBridge.resolveSourceBounds(activity, originView, useWindow)
                ?: SharedViewKitBridge.defaultPlusScreenRect(activity).let { sr ->
                    if (useWindow) {
                        val l = Rect(sr)
                        val decor = activity.window.decorView
                        val sl = IntArray(2).also { decor.getLocationOnScreen(it) }
                        val wl = IntArray(2).also { decor.getLocationInWindow(it) }
                        Rect(l.left + wl[0] - sl[0], l.top + wl[1] - sl[1], l.right + wl[0] - sl[0], l.bottom + wl[1] - sl[1])
                    } else sr
                }
            val bitmap = SharedViewKitBridge.createPlusSnapshot(kitBounds.width(), kitBounds.height(), originView)
            retainBitmap(bitmap)

            val config = ViewAnimationConfig()
                .setColor(landingColor)
                .setRadius(radiusPx.coerceAtLeast(0f))
            val bundle = config.toBundle()
            val extras = SharedViewKitBridge.getExtrasSafe()
            // Only write extended keys declared by ROM and matching declared types:
            SharedViewKitBridge.putTypedExtra(bundle, extras, ViewAnimationExtras.EXTRA_BLUR, true)
            if (SharedViewKitBridge.isFallbackAnimTypeWritable(ViewAnimationType.VIEW_ANIM_FADE_OUT, extras)) {
                SharedViewKitBridge.putTypedExtra(
                    bundle, extras, ViewAnimationExtras.EXTRA_FALLBACK_ANIM_TYPE, ViewAnimationType.VIEW_ANIM_FADE_OUT,
                )
            }
            kitListener = createKitListener(session)

            val kitOptions: android.app.ActivityOptions? = try {
                ViewAnimationManager.makeViewAnimationOptions(
                    bitmap, Rect(kitBounds), radiusPx.coerceAtLeast(0f), bundle, kitListener,
                )
            } catch (t: Throwable) {
                Log.w(TAG, "KIT makeViewAnimationOptions threw; falling back for AUTO / system for KIT", t)
                null
            }

            if (kitOptions != null) {
                chosenEngine = ENGINE_KIT
                val kBundle = kitOptions.toBundle()
                options = object : ActivityOptionsCompat() {
                    override fun toBundle(): Bundle = kBundle
                }
            }
            } catch (t: Throwable) {
                Log.w(TAG, "KIT open bundle preparation failed; falling back inside coordinator (no SAF jump)", t)
            }
        }

        // Path 2: Private ViewSeamless channel — ONLY when KIT was not used and user did not lock to KIT.
        // In AUTO mode this is the deliberate fallback when KIT unsupported/returned null. In VIEW_SEAMLESS
        // mode it is the selected channel. Once chosen, KIT is never called for open/close of this session.
        if (chosenEngine != ENGINE_KIT && engineChoice != SeamlessEngineChoice.KIT) {
            val vsOpts = ViewSeamlessBridge.buildOptions(activity, originView)
            if (vsOpts != null) {
                chosenEngine = ENGINE_VS
                options = vsOpts
            } else {
                chosenEngine = ENGINE_SYS
                options = ActivityOptionsCompat.makeCustomAnimation(
                    activity, com.imaging.capability.R.anim.picker_morph_open, com.imaging.capability.R.anim.picker_morph_close,
                )
            }
        }

        session.engine = chosenEngine
        putSession(session)

        val intent = Intent(activity, SeamlessHostActivity::class.java).apply {
            putExtra(SeamlessHostActivity.EXTRA_SESSION_ID, sessionId)
            putExtra(SeamlessHostActivity.EXTRA_LAUNCH_ENGINE, chosenEngine)
        }

        Log.i(
            TAG,
            "launchPicker chosen=$chosenEngine pref=${engineChoice.prefValue} kitProtocol=${SharedViewKitBridge.protocolVersion()} session=$sessionId",
        )

        try {
            // Capture before hiding the accessory. PixelCopy reads a submitted buffer without
            // forcing a synchronous traversal of the main view hierarchy.
            runCatching {
                val decor = activity.window.decorView
                val scale = minOf(1.0, kotlin.math.sqrt(4800000.0 / (decor.width.toDouble() * decor.height)))
                val page = Bitmap.createBitmap((decor.width * scale).toInt(), (decor.height * scale).toInt(), Bitmap.Config.ARGB_8888)
                android.view.PixelCopy.request(activity.window, page, { status ->
                    if (status == android.view.PixelCopy.SUCCESS && getSession(sessionId) === session) {
                        session.landingPage = page
                    }
                }, Handler(Looper.getMainLooper()))
            }
            hideSourcePlusForPicker(originView)
            launcher.launch(intent, options)
        } catch (e: ActivityNotFoundException) {
            showSourcePlusAfterPicker()
            Log.w(TAG, "Picker ActivityNotFoundException; launching external system picker", e)
            removeSession(sessionId)
            try { fallbackToSystemPicker() } catch (_: Throwable) {}
        } catch (e: SecurityException) {
            showSourcePlusAfterPicker()
            Log.w(TAG, "Picker SecurityException; launching external system picker", e)
            removeSession(sessionId)
            try { fallbackToSystemPicker() } catch (_: Throwable) {}
        } catch (t: Throwable) {
            showSourcePlusAfterPicker()
            Log.w(TAG, "Picker launch exception (not retrying blindly to avoid double activity)", t)
            Toast.makeText(activity, "无法打开选择页面，请重试", Toast.LENGTH_SHORT).show()
        }
    }
}

/**
 * Unified source morph close controller for `SeamlessHostActivity`.
 *
 * Only one return visual strategy exists: morph back to the bottom source "+" circle button.
 * - Never hands return ownership over to Shell `FOLLOW_SYSTEM` / desktop close animation.
 * - Never switches to icon morph. Live "+" bounds are read at close time so target always matches source.
 * - Predictive back on ColorOS 17 ViewSeamless activities is handled natively by ROM
 *   `OplusPredictiveBackAnimController` (it skips Shell predictive animation for ViewSeamless activities):
 *   drag back to edge + release cancels cleanly in place; commit finishes Activity and morphs back to "+".
 * - Private ViewSeamless engine path keeps `ActivityRecord` native `view_seamless` close (`Owner.VS_MORPH`)
 *   so dual-channel coexistence and ownership isolation stay intact.
 */
class SeamlessReturnController(
    private val activity: Activity,
    sessionId: String?,
    launchEngineExtra: String?,
) {
    private var liveViewRef: View? = null

    private fun simpleScreenRect(v: View): Rect {
        val loc = IntArray(2).also { v.getLocationOnScreen(it) }
        return Rect(loc[0], loc[1], loc[0] + v.width, loc[1] + v.height)
    }

    private fun dumpTreeBrief(v: View?, depth: Int = 0, out: StringBuilder = StringBuilder()): StringBuilder {
        if (v == null || depth > 4) return out
        val er = simpleScreenRect(v)
        val bg = v.background?.javaClass?.simpleName ?: "null"
        out.append("  ".repeat(depth)).append(v.javaClass.simpleName)
            .append(if (v === liveViewRef) "[live]" else "")
            .append(" w=${v.width} h=${v.height} locR=$er bg=$bg tr=(${v.translationX.toInt()},${v.translationY.toInt()}) sc=(${String.format(java.util.Locale.US, "%.2f", v.scaleX)},${String.format(java.util.Locale.US, "%.2f", v.scaleY)})\n")
        if (v is android.view.ViewGroup) {
            for (i in 0 until v.childCount) {
                dumpTreeBrief(v.getChildAt(i), depth + 1, out)
            }
        }
        return out
    }


    enum class Owner { KIT_MORPH, VS_MORPH }

    private val TAG = "SeamlessReturnCtrl"
    private val handler = Handler(Looper.getMainLooper())
    val sessionId: String? = sessionId
    private val session: SeamlessLaunchCoordinator.SessionState? = SeamlessLaunchCoordinator.getSession(sessionId)
    private val effectiveEngine: String = session?.engine ?: launchEngineExtra ?: SeamlessLaunchCoordinator.ENGINE_SYS

    @Volatile var owner: Owner = when (effectiveEngine) {
        SeamlessLaunchCoordinator.ENGINE_KIT -> Owner.KIT_MORPH
        else -> Owner.VS_MORPH
    }
        private set

    private var openSettledHandled = false
    private var closePrepared = false
    private val fallbackSettleRunnable = Runnable { onOpenSettled() }

    fun startOnActivityCreate() {
        val cb = Runnable { onOpenSettled() }
        session?.let { s ->
            s.onOpenSettledCallback = { cb.run() }
            if (s.openSettled) cb.run()
        }
        handler.postDelayed(fallbackSettleRunnable, 1250L)
        Log.i(TAG, "ReturnController start engine=$effectiveEngine initialOwner=$owner policy=morph_to_source gesture=${isGestureNavigation()}")
    }

    fun isGestureNavigation(): Boolean = try {
        Settings.Secure.getInt(activity.contentResolver, "navigation_mode", 2) == 2
    } catch (_: Throwable) {
        true
    }

    private fun onOpenSettled() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post { onOpenSettled() }
            return
        }
        if (openSettledHandled) return
        openSettledHandled = true
        handler.removeCallbacks(fallbackSettleRunnable)
        // Owner intentionally stays KIT_MORPH (or VS_MORPH) for the entire lifetime of the session.
    }

    /** Called on KIT open-cancel if user interrupted open mid-flight: keep state deterministic. */
    fun notifyOpenCancelled() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post { notifyOpenCancelled() }
            return
        }
        openSettledHandled = true
        handler.removeCallbacks(fallbackSettleRunnable)
    }

    /**
     * Runs inside `SeamlessHostActivity.finish()` BEFORE `super.finish()` (official DetailActivity.finish pattern).
     * Must be called at most once per close; `super.finish()` is always executed by caller outside try/catch.
     */
    fun landingPage(): Bitmap? {
        val s = session ?: return null
        val wb = activity.windowManager.currentWindowMetrics.bounds
        if (s.launchWinW != wb.width() || s.launchWinH != wb.height()) return null
        val bitmap = s.landingPage ?: return null
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return null
        return bitmap
    }

    fun landingTarget(): Rect? {
        val view = SeamlessLaunchCoordinator.liveSourceViewProvider?.invoke()
        return SharedViewKitBridge.resolveSourceBounds(activity, view, true)
            ?: session?.launchBoundsScreen?.let { r ->
                val xy = IntArray(2)
                activity.window.decorView.getLocationOnScreen(xy)
                Rect(r).apply { offset(-xy[0], -xy[1]) }
            }
    }

    /** The application has a live predictive pose. The Kit cannot take that pose as its start
     * rectangle. Ask it to omit a second close only when the runtime advertises this option. */
    fun claimPredictiveClose(): Boolean {
        if (effectiveEngine == SeamlessLaunchCoordinator.ENGINE_SYS) return true
        if (effectiveEngine != SeamlessLaunchCoordinator.ENGINE_KIT) return false
        val extras = SharedViewKitBridge.getExtrasSafe()
        val type = listOf(ViewAnimationType.VIEW_ANIM_NONE, ViewAnimationType.VIEW_ANIM_FOLLOW_SYSTEM)
            .firstOrNull { SharedViewKitBridge.isBackAnimTypeWritable(it, extras) } ?: return false
        return runCatching {
            val config = ViewAnimationConfig().setBackAnimType(type)
            ViewAnimationManager.overrideViewAnimationTransition(activity, config.toBundle())
            Log.i(TAG, "Predictive close type=$type, Kit open, application landing")
            true
        }.getOrDefault(false)
    }

    fun prepareBeforeFinish() {
        if (closePrepared) return
        closePrepared = true
        handler.removeCallbacks(fallbackSettleRunnable)

        if (effectiveEngine != SeamlessLaunchCoordinator.ENGINE_KIT || owner != Owner.KIT_MORPH) {
            Log.i(TAG, "prepareBeforeFinish skipped KIT morph override: owner=$owner (session=$sessionId) -> native source morph")
            return
        }

        try {
            val useWindow = SharedViewKitBridge.parseBoundsCoordinateToken() == "WINDOW"
            val liveView = SeamlessLaunchCoordinator.liveSourceViewProvider?.invoke()
                ?.takeIf { it.isAttachedToWindow && it.width > 0 && it.height > 0 }
            val liveResolved = SharedViewKitBridge.resolveSourceBounds(activity, liveView, useWindow)
            val rawBounds: Rect = liveResolved ?: session?.launchBoundsScreen ?: SharedViewKitBridge.defaultPlusScreenRect(activity)

            val calDx = 0
            val calDy = 0
            val bounds = Rect(rawBounds)
            val radiusPx = (minOf(bounds.width(), bounds.height()) / 2f).coerceAtLeast(0f)
            val discColor = SharedViewKitBridge.landingColor(activity)

            val b = ViewAnimationConfig()
                .setBackAnimType(ViewAnimationType.VIEW_ANIM_DEFAULT)
                .setColor(discColor)
                .setRadius(radiusPx)
                .setBounds(bounds)
                .toBundle()
            val plusSnap = SharedViewKitBridge.createPlusSnapshot(bounds.width(), bounds.height(), liveView)
            val closeExtras = runCatching { ViewAnimationManager.getViewAnimationExtras() }.getOrNull()
            SharedViewKitBridge.putTypedExtra(b, closeExtras, com.itgsa.animation.sharedview.ViewAnimationExtras.EXTRA_BITMAP, plusSnap)
            b.classLoader = activity.javaClass.classLoader
            ViewAnimationManager.overrideViewAnimationTransition(activity, b)
            session?.closeMorphStarted = true
            val line = "KIT close override applied: morph back to + bounds=$bounds rawBounds=$rawBounds cal=($calDx,$calDy) color=$discColor bitmap=${plusSnap.width}x${plusSnap.height} (session=$sessionId)"
            Log.i(TAG, line)
            Log.i("SeamlessMotionBridge", line)
        } catch (t: Throwable) {
            Log.w(TAG, "prepareBeforeFinish override failed; native ActivityRecord morph fallback via super.finish()", t)
        }
    }

    /** Application-local landing started (source frame frozen) / finished (can reveal source +). */
    fun setLocalReturnInFlight(inFlight: Boolean) {
        session?.localReturnInFlight = inFlight
    }

    fun onActivityDestroy() {
        handler.removeCallbacksAndMessages(null)
        if (!activity.isChangingConfigurations) {
            session?.localReturnInFlight = false
            session?.landingPage = null
            session?.onOpenSettledCallback = null
            SeamlessLaunchCoordinator.removeSession(sessionId)
        }
    }
}
