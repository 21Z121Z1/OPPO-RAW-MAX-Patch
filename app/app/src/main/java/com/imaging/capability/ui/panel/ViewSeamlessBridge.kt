package com.imaging.capability.ui.panel

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.Bundle
import android.os.Parcelable
import android.util.Log
import android.view.Display
import android.view.View
import androidx.core.app.ActivityOptionsCompat
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicInteger

/**
 * Direct bridge to ColorOS 17's native View Seamless engine
 * (`android.app.viewseamless.ViewSeamlessRemoteTransition` + `ViewSeamlessAnimation`).
 *
 * Empirical basis (verified on this device against com.coloros.note's NoteViewRichEditActivity):
 * - Note's list card → editor OPEN and full-screen (no IME) BACK exit are both driven by
 *   `ViewSeamlessRemoteTransition` (debugName = "View Seamless"), producing logcat:
 *     `OplusViewSeamlessProxy: setSeamlessView`
 *     `OplusViewSeamlessRemoteManager: new ViewSeamlessRemoteTransition ... id: N`
 *     `OplusViewSeamlessRemoteManager: ViewSeamless Transition startAnimation`
 *     `OplusViewSeamlessRemoteManager: all springs finished: total=664ms, main=..., subChannels={blur_effect=...}`
 *     and SurfaceFlinger layer `seamless_view_mask`.
 * - `OplusViewSeamless.setSeamlessView(...)` is gated by `OplusViewSeamlessRemoteManager.isFeatureEnable`
 *   which requires `persist.sys.oplus.anim_level > 3` in the calling process (Note is an allowlisted
 *   system app whose process reads a higher value; ordinary apps read 1).
 * - `ViewSeamlessRemoteTransition` itself is an `IRemoteTransition.Stub` and runs the exact OEM
 *   multi-spring engine (`main` + `blur_effect`, smooth-corner `seamless_view_mask` layer, crossfade
 *   to source View snapshot, background blur/dim fade) without consulting `anim_level`.
 * - Passing `ActivityOptions.makeRemoteTransition(RemoteTransition(vsrt, iApplicationThread, "View Seamless"))`
 *   to `startActivity` / `startActivityForResult` makes system_server attach this `RemoteTransition`
 *   to the launched ActivityRecord (flag 0x100000). Shell delegates BOTH its OPEN and its CLOSE
 *   (`finish()` / BACK / committed predictive back) transitions to this same `vsrt` instance in our
 *   process, so CLOSE automatically shrinks back into the source `+` button bounds, radius and snapshot.
 * - Interactive predictive-back gesture progress (`takeOverAnimation`) is intentionally a no-op on
 *   `ViewSeamlessRemoteTransition` — ColorOS SystemUI Shell natively drives predictive back progress
 *   (finger tracking, vertical drag, cancel rebound) for `debugName == "View Seamless"`, and calls
 *   `startAnimation` when the back action commits.
 */
object ViewSeamlessBridge {
    private const val TAG = "ViewSeamlessBridge"
    private const val DEBUG_NAME = "View Seamless"

    private val nextId = AtomicInteger(1000)
    private val retainedTransitions = ArrayDeque<Any>()

    init {
        try {
            val ok = HiddenApiBypass.addHiddenApiExemptions("")
            Log.i(TAG, "HiddenApiBypass -> $ok")
        } catch (t: Throwable) {
            Log.w(TAG, "HiddenApiBypass failed", t)
        }
    }

    private class Handles {
        val mgrCls = Class.forName("android.app.viewseamless.OplusViewSeamlessRemoteManager")
        val vsrtCls = Class.forName("android.app.viewseamless.ViewSeamlessRemoteTransition")
        val viCls = Class.forName("android.app.viewseamless.ViewSeamlessRemoteTransition\$ViewInfo")
        val cbCls = Class.forName("com.oplus.animation.OplusViewSeamless\$AnimationCallback")
        val rtCls = Class.forName("android.window.RemoteTransition")
        val irtCls = Class.forName("android.window.IRemoteTransition")
        val iatCls = Class.forName("android.app.IApplicationThread")
        val aoCls = Class.forName("android.app.ActivityOptions")

        val mgr = mgrCls.getDeclaredMethod("getInstance").apply { isAccessible = true }.invoke(null)
        val initCornerRadius = mgrCls.getDeclaredMethod("initCornerRadius", android.content.Context::class.java, viCls)
            .apply { isAccessible = true }
        val parseBundle = mgrCls.getDeclaredMethod(
            "parseBundle",
            android.content.Context::class.java,
            Rect::class.java,
            Bundle::class.java,
            viCls,
        ).apply { isAccessible = true }

        val viCtor = viCls.getDeclaredConstructor(View::class.java, Rect::class.java).apply { isAccessible = true }
        val vsrtCtor = vsrtCls.getDeclaredConstructor(Int::class.javaPrimitiveType).apply { isAccessible = true }
        val setViewInfo = vsrtCls.getDeclaredMethod("setViewInfo", viCls).apply { isAccessible = true }
        val setAnimCallback = viCls.getDeclaredMethod("setAnimationCallback", cbCls).apply { isAccessible = true }
        val cbCtor = cbCls.getDeclaredConstructor().apply { isAccessible = true }
        val saveOpenDisplay = viCls.getDeclaredMethod("saveOpenDisplay", Display::class.java).apply { isAccessible = true }
        val getBitmap = viCls.getDeclaredMethod("getBitmap").apply { isAccessible = true }
        val isValid = viCls.getDeclaredMethod("isValid").apply { isAccessible = true }

        val makeRemoteTransition = aoCls.getDeclaredMethod("makeRemoteTransition", rtCls).apply { isAccessible = true }
        val rtCtor = rtCls.getDeclaredConstructor(irtCls, iatCls, String::class.java).apply { isAccessible = true }
    }

    @Volatile
    private var handles: Handles? = null

    private fun h(): Handles = handles ?: synchronized(this) {
        handles ?: Handles().also { handles = it }
    }

    /**
     * Build ActivityOptions backed by an OEM `ViewSeamlessRemoteTransition` instance.
     *
     * @param sourceView the `+` round button view (used as anchor rect and live view reference on CLOSE).
     * @param buttonColor background color of the round `+` button snapshot (default white, matching
     *                    `GalleryBottomBarHost`'s solid white `+` circle).
     * @param buttonIconColor color of the `+` glyph drawn inside the snapshot.
     */
    fun buildOptions(
        activity: Activity,
        sourceView: View?,
        buttonColor: Int = Color.WHITE,
        buttonIconColor: Int = Color.parseColor("#333333"),
    ): ActivityOptionsCompat? {
        return try {
            val hd = h()
            val dm = activity.resources.displayMetrics

            val rect = Rect()
            var anchorView: View? = null
            if (sourceView != null && sourceView.isAttachedToWindow && sourceView.width > 8 && sourceView.height > 8) {
                val loc = IntArray(2)
                sourceView.getLocationOnScreen(loc)
                rect.set(loc[0], loc[1], loc[0] + sourceView.width, loc[1] + sourceView.height)
                if (!rect.isEmpty && rect.width() > 8) anchorView = sourceView
            }
            if (rect.isEmpty || rect.width() <= 8) {
                // Fallback to bottom-right + center (367dp, width-44dp vertically bottom-64dp from measurement)
                val centerX = (activity.windowManager.currentWindowMetrics.bounds.right - 44f * dm.density)
                val centerY = (activity.windowManager.currentWindowMetrics.bounds.bottom - 64f * dm.density)
                val r = 30f * dm.density
                rect.set((centerX - r).toInt(), (centerY - r).toInt(), (centerX + r).toInt(), (centerY + r).toInt())
                anchorView = activity.window.decorView
            }
            val v = anchorView ?: activity.window.decorView
            val radiusPx = minOf(rect.width(), rect.height()) / 2f

            // Draw a crisp, artifact-free round button snapshot (avoids hardware RenderNode blur artifacts
            // from COUI material views when drawn into a software Bitmap).
            val bmp = Bitmap.createBitmap(rect.width().coerceAtLeast(8), rect.height().coerceAtLeast(8), Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = buttonColor
            }
            val w = bmp.width.toFloat()
            val hgt = bmp.height.toFloat()
            canvas.drawCircle(w / 2f, hgt / 2f, minOf(w, hgt) / 2f, bgPaint)

            val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                color = buttonIconColor
                strokeWidth = w * 0.062f
                strokeCap = Paint.Cap.ROUND
            }
            val half = w * 0.20f
            canvas.drawLine(w / 2f - half, hgt / 2f, w / 2f + half, hgt / 2f, iconPaint)
            canvas.drawLine(w / 2f, hgt / 2f - half, w / 2f, hgt / 2f + half, iconPaint)

            val params = Bundle().apply {
                putBoolean("view_seamless_open", true)
                putInt("view_seamless_color", buttonColor)
                putFloat("view_seamless_radius", radiusPx)
                putBoolean("view_seamless_blur_effect", true)
                putParcelable("view_seamless_bitmap", bmp)
                putParcelable("view_seamless_rect", Rect(rect))
            }
            // Non-zero window backdrop fill color (theme background so morph container background matches).
            val isNight = (activity.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                android.content.res.Configuration.UI_MODE_NIGHT_YES
            params.putInt("view_seamless_fill_bgcolor", if (isNight) 0xFF000000.toInt() else 0xFFF0F1F2.toInt())

            val vi = hd.viCtor.newInstance(v, Rect(rect))
            try {
                hd.initCornerRadius.invoke(hd.mgr, activity, vi)
            } catch (t: Throwable) {
                Log.w(TAG, "initCornerRadius failed (non-fatal)", t)
            }

            val parseOk = hd.parseBundle.invoke(hd.mgr, activity, Rect(rect), params, vi) as? Boolean ?: false
            val outBmp = hd.getBitmap.invoke(vi) as? Bitmap
            hd.setAnimCallback.invoke(vi, hd.cbCtor.newInstance())
            try {
                hd.saveOpenDisplay.invoke(vi, v.display ?: activity.display)
            } catch (_: Throwable) {}
            val valid = try { hd.isValid.invoke(vi) as Boolean } catch (_: Throwable) { false }

            val id = nextId.getAndIncrement()
            val vsrt = hd.vsrtCtor.newInstance(id)
            hd.setViewInfo.invoke(vsrt, vi)

            // Mirror manager bookkeeping fields so system hooks referencing the singleton stay consistent.
            try {
                for (f in hd.mgrCls.declaredFields) {
                    if (f.type == hd.vsrtCls) {
                        f.isAccessible = true
                        val n = f.name
                        if (n.contains("Active", ignoreCase = true) || n.contains("Close", ignoreCase = true)) {
                            f.set(hd.mgr, vsrt)
                        }
                    }
                }
            } catch (_: Throwable) {}

            // Strong-reference retention so our process's IRemoteTransition Binder stub is never GC'd
            // while the launched Activity is alive (system_server only holds a Binder handle to it).
            synchronized(retainedTransitions) {
                retainedTransitions.addLast(vsrt)
                while (retainedTransitions.size > 16) retainedTransitions.removeFirst()
            }

            val iat = try {
                val at = Class.forName("android.app.ActivityThread").getMethod("currentActivityThread").invoke(null)
                Class.forName("android.app.ActivityThread").getMethod("getApplicationThread").invoke(at)
            } catch (_: Throwable) {
                Class.forName("android.app.ContextImpl").getMethod("getIApplicationThread").invoke(activity)
            }
            val rt = hd.rtCtor.newInstance(vsrt, iat, DEBUG_NAME) as Parcelable

            val ao = hd.makeRemoteTransition.invoke(null, rt)
            try {
                hd.aoCls.getMethod("addExtraBundle", Bundle::class.java).invoke(
                    ao,
                    Bundle().apply { putBoolean("view_seamless_open", true) },
                )
            } catch (_: Throwable) {}
            val optsBundle = hd.aoCls.getMethod("toBundle").invoke(ao) as Bundle

            Log.i(
                TAG,
                "ViewSeamless built id=$id rect=$rect radius=$radiusPx parseOk=$parseOk bmp=${outBmp?.width}x${outBmp?.height} " +
                    "viewValid=$valid viewAttached=${v.isAttachedToWindow} hasRt=${optsBundle.containsKey("android:activity.remoteTransition")}",
            )

            object : ActivityOptionsCompat() {
                override fun toBundle(): Bundle = optsBundle
            }
        } catch (t: Throwable) {
            Log.e(TAG, "buildOptions failed", t)
            null
        }
    }
}

