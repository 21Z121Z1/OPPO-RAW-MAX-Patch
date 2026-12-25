package com.imaging.capability

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Bundle
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.itgsa.animation.sharedview.ViewAnimationExtras
import com.itgsa.animation.sharedview.ViewAnimationListener
import com.itgsa.animation.sharedview.ViewAnimationManager
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AnimationKitProbeTest {

    @get:Rule
    val scenarioRule = ActivityScenarioRule(MainActivity::class.java)

    private fun describeOptions(tag: String, opts: android.app.ActivityOptions?) {
        if (opts == null) {
            Log.i("KIT_PROBE", "$tag: options=null")
            return
        }
        val bundle = opts.toBundle()
        val summary = bundle.keySet().sorted().map { k ->
            val v = bundle.get(k)
            val desc = when {
                v == null -> "null"
                v.javaClass.simpleName == "RemoteTransition" -> try {
                    "RemoteTransition(debug=${v.javaClass.getMethod("getDebugName").invoke(v)})"
                } catch (e: Throwable) { "RemoteTransition(err=${e.message})" }
                else -> "${v.javaClass.simpleName}:$v"
            }
            "$k=$desc"
        }
        Log.i("KIT_PROBE", "$tag: toBundle keys -> ${summary.joinToString(" | ").take(900)}")
    }

    @Test
    fun probeSharedViewKitSupportAndExtras() {
        val support = ViewAnimationManager.isViewAnimationSupported()
        Log.i("KIT_PROBE", "isViewAnimationSupported=$support")

        val extras = ViewAnimationManager.getViewAnimationExtras()
        Log.i("KIT_PROBE", "getViewAnimationExtras size=${extras.size}")
        for ((k, v) in extras.toSortedMap()) {
            Log.i("KIT_PROBE", "  extra $k = $v")
        }

        scenarioRule.scenario.onActivity { activity ->
            val root = activity.window.decorView as ViewGroup
            val host = FrameLayout(activity)
            val v = View(activity)
            host.addView(v, FrameLayout.LayoutParams(196, 196))
            root.addView(host)
            host.layout(0, 0, 1440, 3168)
            v.layout(1188, 2846, 1384, 3042)

            val b = Bundle()
            val listener = object : ViewAnimationListener {
                override fun onAnimationStart(animMode: Int) {
                    Log.i("KIT_PROBE", "listener onAnimationStart mode=$animMode")
                }
                override fun onAnimationCancel(animMode: Int) {
                    Log.i("KIT_PROBE", "listener onAnimationCancel mode=$animMode")
                }
                override fun onAnimationEnd(animMode: Int) {
                    Log.i("KIT_PROBE", "listener onAnimationEnd mode=$animMode")
                }
            }
            try {
                val opts = ViewAnimationManager.makeViewAnimationOptions(v, b, listener)
                describeOptions("makeViewAnimationOptions(view)", opts)
            } catch (t: Throwable) {
                Log.e("KIT_PROBE", "makeViewAnimationOptions(view) threw", t)
            }
            try {
                val bmp = Bitmap.createBitmap(196, 196, Bitmap.Config.ARGB_8888)
                val rect = Rect(1188, 2846, 1384, 3042)
                val opts2 = ViewAnimationManager.makeViewAnimationOptions(bmp, rect, 0f, b, listener)
                describeOptions("makeViewAnimationOptions(bmp)", opts2)
            } catch (t: Throwable) {
                Log.e("KIT_PROBE", "makeViewAnimationOptions(bmp) threw", t)
            }
            root.removeView(host)
        }

        try {
            val cls = Class.forName("com.oplus.animation.OplusViewSeamless")
            val m = cls.getMethod("setSkipViewSeamless", android.app.Activity::class.java)
            Log.i("KIT_PROBE", "OplusViewSeamless.setSkipViewSeamless found: $m")
        } catch (t: Throwable) {
            Log.e("KIT_PROBE", "OplusViewSeamless.setSkipViewSeamless reflect failed", t)
        }
        assertTrue(true)
    }
}
