package com.imaging.capability.ui.components

import android.app.Activity
import android.graphics.PointF
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.view.animation.Interpolator
import android.view.animation.PathInterpolator
import android.view.animation.DecelerateInterpolator
import android.window.BackEvent
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.min

/**
 * Enables continuous native Shell Binder `onBackProgressed` delivery for custom
 * `OnBackAnimationCallback` instances on ColorOS 17 / Android 17.
 *
 * Why this is needed (verified from framework + SystemUI + WMS bytecode and real-device A/B probes):
 * `ViewRootImpl.setView` ORs `0x80` (`PRIVATE_FLAG_APP_PROGRESS_GENERATION_ALLOWED`) into its internal
 * `mWindowAttributes.privateFlags` for every DecorView. WMS therefore sets `appProgressAllowed = true`
 * and Shell's `BackAnimationController` stops sending Binder `onBackProgressed` events, expecting the app
 * to animate from local DecorView MotionEvents. On ColorOS, `SideGestureDetector` intercepts edge touches
 * and never replays them into the app window after threshold cross — so local progress also stops at 0.
 * Clearing bit `0x80` through public `WindowManager.updateViewLayout` tells the system Shell to deliver
 * its own natively computed progress (`progress`, `touchX`, `touchY`, `swipeEdge`) via Binder, which it
 * then does at full refresh rate with live finger-reversal to 0.
 */
object ShellProgressBridge {
    private const val TAG = "ShellBackBridge"
    private const val APP_PROGRESS_GENERATION_ALLOWED = 0x80
    private val lastSyncSuccessMs = java.util.WeakHashMap<android.view.Window, Long>()
    @Volatile private var cachedPfField: java.lang.reflect.Field? = null

    @Synchronized
    fun enableShellProgress(activity: Activity, force: Boolean = false): Boolean {
        if (android.os.Build.VERSION.SDK_INT < 34 ||
            android.os.Build.BRAND.lowercase() !in setOf("oppo", "oneplus", "realme")) return false
        val win = activity.window ?: return false
        val decor = win.decorView ?: return false
        // ViewRootImpl.setView is what ORs 0x80 into WMS; before attach, mutating win.attributes only
        // mutates a temporary object and updateViewLayout throws "not attached to window manager".
        if (!decor.isAttachedToWindow) return false
        val nowMs = android.os.SystemClock.uptimeMillis()
        val prevMs = lastSyncSuccessMs[win] ?: 0L
        if (!force && prevMs > 0L && nowMs - prevMs < 600L) return true
        return try {
            val lp = WindowManager.LayoutParams()
            lp.copyFrom(win.attributes)
            val f = cachedPfField ?: WindowManager.LayoutParams::class.java.getDeclaredField("privateFlags").apply {
                isAccessible = true
                cachedPfField = this
            }
            val currentPf = f.getInt(lp)
            val targetPf = currentPf and APP_PROGRESS_GENERATION_ALLOWED.inv()
            f.setInt(lp, targetPf)
            win.attributes = lp
            activity.windowManager.updateViewLayout(decor, lp)
            lastSyncSuccessMs[win] = nowMs
            Log.i(TAG, "Shell progress sync OK ${activity.javaClass.simpleName} pf=0x${Integer.toHexString(currentPf)}->0x${Integer.toHexString(f.getInt(lp))} attached=true")
            true
        } catch (t: Throwable) {
            Log.w(TAG, "enableShellProgress failed (attached=${decor.isAttachedToWindow}): $t")
            false
        }
    }

    fun scheduleOnAttached(activity: Activity) {
        val decor = activity.window?.decorView ?: return
        if (decor.isAttachedToWindow) {
            decor.post { enableShellProgress(activity, true) }
        } else {
            decor.addOnAttachStateChangeListener(object : android.view.View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: android.view.View) {
                    decor.removeOnAttachStateChangeListener(this)
                    v.post { enableShellProgress(activity, true) }
                }
                override fun onViewDetachedFromWindow(v: android.view.View) {}
            })
        }
        decor.postDelayed({ enableShellProgress(activity, true) }, 450L)
    }

}
