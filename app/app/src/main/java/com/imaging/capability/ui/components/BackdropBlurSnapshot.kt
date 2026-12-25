package com.imaging.capability.ui.components

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import java.lang.ref.WeakReference
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Captures the crisp page behind a predictive-back card and turns it into a small, pre-blurred
 * snapshot used as the card's frosted backdrop while the card is dragged.
 *
 * Why a snapshot instead of the native backdrop blur:
 *  - `OplusViewBackgroundRenderEffect` (COUI material blur) samples the window behind the view in
 *    the view's **layout** rect. Once predictive-back scales/translates the card, that backdrop
 *    stops following (settings) or the card background is plain opaque (About / Picker), so the
 *    shrinking card no longer "looks through" to a blurred page the way the expanded state does.
 *  - A pre-blurred snapshot pinned to screen coordinates stays correct for the entire gesture and
 *    matches the frosted-glass look of the expanded card.
 */
object BackdropBlurSnapshot {

    /** Holds the live MainActivity so the separate Picker activity can snapshot the page underneath. */
    private var mainActivityRef: WeakReference<Activity>? = null

    fun registerMainActivity(activity: Activity) {
        mainActivityRef = WeakReference(activity)
    }

    fun unregisterMainActivity(activity: Activity) {
        if (mainActivityRef?.get() === activity) {
            mainActivityRef = null
            clearMainCache()
        }
    }

    fun currentMainActivity(): Activity? = mainActivityRef?.get()

    // ---------------------------------------------------------------------------------------------
    // Shared, asynchronously captured blurred snapshot of the MainActivity page (PixelCopy).
    //
    // Why PixelCopy: on a real ColorOS device a hardware-accelerated ComposeView has no software
    // drawable content, so DecorView.draw(Canvas) only yields native AndroidView children or flat
    // colour (~25ms wasted per failed capture, multiplied on every gesture event). PixelCopy reads
    // the real window surface (Compose + native views) off the UI thread, and the captured bitmap
    // is cached once and shared by Settings / About / Picker predictive-back overlays.
    // ---------------------------------------------------------------------------------------------
    private val mainBlurLock = Any()
    @Volatile
    private var mainBlurredCache: Bitmap? = null
    private val mainBlurListeners = java.util.concurrent.CopyOnWriteArraySet<(Bitmap) -> Unit>()
    private var mainRefreshInFlight = false
    private var mainRefreshLastMs = 0L
    private var generation = 0
    // A force refresh can arrive while an automatic 700ms capture is still in flight (e.g. the
    // user opens About/Settings right after a tab change). Dropping it left the old page behind
    // the morph. Remember it and re-run once the in-flight capture has landed.
    private var pendingForceRefresh = false
    private var pendingForceActivity: Activity? = null
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    /** Latest blurred page snapshot (1/4-scale ARGB bitmap). Never recycle: it is shared by clients. */
    fun getMainBlurred(): Bitmap? = mainBlurredCache?.takeIf { !it.isRecycled }

    fun addMainBlurredListener(listener: (Bitmap) -> Unit) {
        mainBlurListeners.add(listener)
    }

    fun removeMainBlurredListener(listener: (Bitmap) -> Unit) {
        mainBlurListeners.remove(listener)
    }

    fun clearMainCache() {
        synchronized(mainBlurLock) {
            mainRefreshInFlight = false
            pendingForceRefresh = false
            pendingForceActivity = null
            generation++
            mainBlurredCache = null
        }
    }

    /** Under mainBlurLock: finish the current attempt and take any queued force request. */
    private fun takePendingForceLocked(): Activity? {
        mainRefreshInFlight = false
        if (!pendingForceRefresh) return null
        pendingForceRefresh = false
        val act = pendingForceActivity
        pendingForceActivity = null
        return act
    }

    private fun finishRefresh() {
        val rerun = synchronized(mainBlurLock) { takePendingForceLocked() }
        if (rerun != null) mainHandler.post { refreshMain(rerun, force = true) }
    }

    /**
     * Request a fresh blurred snapshot of the MainActivity window. Non-blocking; listeners and
     * [getMainBlurred] receive the bitmap on the main thread when the background blur completes.
     */
    fun refreshMain(activity: Activity? = mainActivityRef?.get(), force: Boolean = false) {
        val act = activity ?: return
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            mainHandler.post { refreshMain(act, force) }
            return
        }
        if (act !== mainActivityRef?.get() || act.isDestroyed || act.isFinishing) return
        val window = act.window ?: return
        val decor = window.decorView
        val w = decor.width
        val h = decor.height
        if (w <= 0 || h <= 0) {
            decor.postOnAnimation { refreshMain(act, force) }
            return
        }
        val now = android.os.SystemClock.uptimeMillis()
        synchronized(mainBlurLock) {
            if (mainRefreshInFlight) {
                if (force) {
                    pendingForceRefresh = true
                    pendingForceActivity = act
                }
                return
            }
            if (!force && mainBlurredCache != null && now - mainRefreshLastMs < 700L) return
            mainRefreshInFlight = true
            mainRefreshLastMs = now
            pendingForceRefresh = false
            pendingForceActivity = null
        }
        val requestGeneration = generation
        val dw = max(8, w / 4)
        val dh = max(8, h / 4)
        val scratch = try {
            Bitmap.createBitmap(dw, dh, Bitmap.Config.ARGB_8888)
        } catch (_: Throwable) {
            finishRefresh()
            return
        }
        val dark = (act.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        // Same recipe source as the Settings / About / Gallery modal overlays: frostSpec radius
        // wrapped in MaterialRecipes.modalBackdrop (45px official BLUR_POPUP_MENU on ColorOS 17).
        val frostRadiusPx = try {
            com.imaging.capability.ui.material.MaterialRecipes.modalBackdrop(
                com.imaging.capability.ui.coui.CouiBridge.obtain(act),
                dark,
                com.imaging.capability.ui.material.ModalSurface.FULLSCREEN_GALLERY,
            ).blurRadiusPx
        } catch (_: Throwable) {
            try {
                com.imaging.capability.ui.material.MaterialRecipes.modalBackdrop(null, dark).blurRadiusPx
            } catch (_: Throwable) {
                try {
                    com.imaging.capability.ui.material.ColorOSMaterial.frostSpec(null, dark).radiusPx
                } catch (_: Throwable) {
                    45f
                }
            }
        }
        try {
            android.view.PixelCopy.request(
                window,
                android.graphics.Rect(0, 0, w, h),
                scratch,
                { result ->
                    if (result == android.view.PixelCopy.SUCCESS) {
                        Thread {
                            val out = try {
                                val small = scratch
                                // Match COUI's native blur sigma (frostSpec radius, 45 px on this
                                // device) at the 1/4-scale bitmap: 3 box passes with radius r have
                                // variance r*(r+1), so pick r for sigmaSmall = radiusPx * dw / w.
                                val sigmaSmall = frostRadiusPx * (dw.toFloat() / w.toFloat())
                                val boxR = ceil((sqrt(1f + 4f * sigmaSmall * sigmaSmall) - 1f) / 2f)
                                    .toInt().coerceIn(1, 64)
                                try {
                                    boxBlur(small, radius = boxR, passes = 3)
                                } catch (_: Throwable) {
                                }
                                if (looksValid(small)) small else {
                                    small.recycle()
                                    null
                                }
                            } catch (_: Throwable) {
                                null
                            }
                            var rerun: Activity? = null
                            synchronized(mainBlurLock) {
                                if (requestGeneration != generation) return@Thread
                                if (out != null) mainBlurredCache = out
                                rerun = takePendingForceLocked()
                            }
                            android.util.Log.i("StudioBackPreview", "PixelCopy snapshot $w x $h -> ${out?.width}x${out?.height} frostSigma=${frostRadiusPx}px dark=$dark")
                            if (out != null) {
                                mainHandler.post {
                                    if (requestGeneration == generation) for (l in mainBlurListeners) runCatching { l(out) }
                                }
                            }
                            // Post after listeners so they receive the completed frame before the
                            // queued force refresh starts another capture.
                            rerun?.let { act -> mainHandler.post { refreshMain(act, force = true) } }
                        }.start()
                    } else {
                        android.util.Log.i("StudioBackPreview", "PixelCopy failed result=$result")
                        finishRefresh()
                    }
                },
                mainHandler,
            )
        } catch (_: Throwable) {
            finishRefresh()
        }
    }

    /**
     * Rejects empty/transparent captures but accepts valid low-contrast pages (dark empty lists,
     * flat settings surfaces). Opaque luminance is only sampled from non-transparent pixels and
     * the spread threshold is 2 (was 6), with an all-opaque window always accepted.
     */
    private fun looksValid(bmp: Bitmap): Boolean {
        if (bmp.width <= 0 || bmp.height <= 0 || bmp.isRecycled) return false
        var nonTransparent = 0
        var minL = 255
        var maxL = 0
        for (gy in 0..4) for (gx in 0..4) {
            val px = ((bmp.width - 1) * gx / 4).coerceIn(0, bmp.width - 1)
            val py = ((bmp.height - 1) * gy / 4).coerceIn(0, bmp.height - 1)
            val c = bmp.getPixel(px, py)
            val a = (c ushr 24) and 0xFF
            if (a > 8) {
                nonTransparent++
                val l = (((c shr 16) and 0xFF) * 30 + ((c shr 8) and 0xFF) * 59 + (c and 0xFF) * 11) / 100
                if (l < minL) minL = l
                if (l > maxL) maxL = l
            }
        }
        if (nonTransparent < 10) return false
        // A fully opaque sampled window is a real page even when it is a single flat colour.
        if (nonTransparent >= 22) return true
        return (maxL - minL) >= 2
    }

    private fun boxBlur(bmp: Bitmap, radius: Int, passes: Int) {
        if (radius <= 0) return
        val w = bmp.width
        val h = bmp.height
        val pix = IntArray(w * h)
        bmp.getPixels(pix, 0, w, 0, 0, w, h)
        val tmp = IntArray(w * h)
        repeat(passes) {
            blurRows(pix, tmp, w, h, radius)
            blurCols(tmp, pix, w, h, radius)
        }
        bmp.setPixels(pix, 0, w, 0, 0, w, h)
    }

    private fun blurRows(src: IntArray, dst: IntArray, w: Int, h: Int, r: Int) {
        val div = 2 * r + 1
        for (y in 0 until h) {
            val row = y * w
            var a = 0
            var rr = 0
            var g = 0
            var b = 0
            for (i in -r..r) {
                val p = src[row + i.coerceIn(0, w - 1)]
                a += (p ushr 24) and 0xFF
                rr += (p shr 16) and 0xFF
                g += (p shr 8) and 0xFF
                b += p and 0xFF
            }
            for (x in 0 until w) {
                dst[row + x] = ((a / div) shl 24) or ((rr / div) shl 16) or ((g / div) shl 8) or (b / div)
                val outP = src[row + (x - r).coerceIn(0, w - 1)]
                val inP = src[row + (x + r + 1).coerceIn(0, w - 1)]
                a += ((inP ushr 24) and 0xFF) - ((outP ushr 24) and 0xFF)
                rr += ((inP shr 16) and 0xFF) - ((outP shr 16) and 0xFF)
                g += ((inP shr 8) and 0xFF) - ((outP shr 8) and 0xFF)
                b += (inP and 0xFF) - (outP and 0xFF)
            }
        }
    }

    private fun blurCols(src: IntArray, dst: IntArray, w: Int, h: Int, r: Int) {
        val div = 2 * r + 1
        for (x in 0 until w) {
            var a = 0
            var rr = 0
            var g = 0
            var b = 0
            for (i in -r..r) {
                val p = src[i.coerceIn(0, h - 1) * w + x]
                a += (p ushr 24) and 0xFF
                rr += (p shr 16) and 0xFF
                g += (p shr 8) and 0xFF
                b += p and 0xFF
            }
            for (y in 0 until h) {
                dst[y * w + x] = ((a / div) shl 24) or ((rr / div) shl 16) or ((g / div) shl 8) or (b / div)
                val outP = src[(y - r).coerceIn(0, h - 1) * w + x]
                val inP = src[(y + r + 1).coerceIn(0, h - 1) * w + x]
                a += ((inP ushr 24) and 0xFF) - ((outP ushr 24) and 0xFF)
                rr += ((inP shr 16) and 0xFF) - ((outP shr 16) and 0xFF)
                g += ((inP shr 8) and 0xFF) - ((outP shr 8) and 0xFF)
                b += (inP and 0xFF) - (outP and 0xFF)
            }
        }
    }
}
/**
 * Draws a pre-blurred page snapshot as a screen-pinned frosted backdrop.
 *
 * Two modes:
 *  - full-screen ([inversePin] = false): the bitmap fills the view's bounds 1:1 (used as a
 *    sibling behind the Picker ComposeView while that view is scaled down, so the shrinking
 *    card looks through to the blurred page).
 *  - card-clipped ([inversePin] = true): the view carries the card's own layout rect + scale /
 *    translation (and rounded outline clip). The bitmap is mapped through the inverse of that
 *    transform so its pixels stay pinned to real screen coordinates while only the part under
 *    the card is visible — the card acts like a true frosted-glass window sliding over the page.
 */
class BackdropBlurView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    var backdropBitmap: Bitmap? = null
        set(value) {
            if (field === value) return
            field = value
            invalidate()
        }

    /** Scrim colour composited over the blurred backdrop (matches the dim behind the card). */
    var dimColor: Int = 0
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    /** Map bitmap through the inverse of this view's scale/translation (card clip mode). */
    var inversePin: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    // Official COUI dual color layers composited over the blurred snapshot, matching the
    // expanded native frosted surface (COUIMaterialBlurEffect.getBlurParamsByType).
    private var layer1Color: Int = 0
    private var layer1Blend: BlendMode? = null
    private var layer2Color: Int = 0
    private var layer2Blend: BlendMode? = null

    fun setFrostLayers(c1: Int, b1: BlendMode, c2: Int, b2: BlendMode) {
        if (layer1Color == c1 && layer1Blend == b1 && layer2Color == c2 && layer2Blend == b2) return
        layer1Color = c1; layer1Blend = b1; layer2Color = c2; layer2Blend = b2
        invalidate()
    }

    fun clearFrostLayers() {
        if (layer1Blend == null && layer2Blend == null) return
        layer1Color = 0; layer1Blend = null; layer2Color = 0; layer2Blend = null
        invalidate()
    }

    private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val layerPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dimPaint = Paint()
    private val dest = RectF()

    override fun onDraw(canvas: Canvas) {
        val bmp = backdropBitmap?.takeIf { !it.isRecycled } ?: return
        val vw = width.toFloat()
        val vh = height.toFloat()
        if (vw <= 0f || vh <= 0f) return
        if (inversePin) {
            val parentView = parent as? View
            val pw = (parentView?.width ?: vw).toFloat()
            val ph = (parentView?.height ?: vh).toFloat()
            val s = scaleX.coerceAtLeast(0.05f)
            val dl = pivotX * (1f - 1f / s) - (left + translationX) / s
            val dt = pivotY * (1f - 1f / s) - (top + translationY) / s
            dest.set(dl, dt, dl + pw / s, dt + ph / s)
            canvas.drawBitmap(bmp, null, dest, bmpPaint)
        } else {
            dest.set(0f, 0f, vw, vh)
            canvas.drawBitmap(bmp, null, dest, bmpPaint)
        }
        val blend1 = layer1Blend
        if (blend1 != null) {
            layerPaint.blendMode = blend1
            layerPaint.color = layer1Color
            canvas.drawRect(0f, 0f, vw, vh, layerPaint)
        }
        val blend2 = layer2Blend
        if (blend2 != null) {
            layerPaint.blendMode = blend2
            layerPaint.color = layer2Color
            canvas.drawRect(0f, 0f, vw, vh, layerPaint)
        }
        val a = Color.alpha(dimColor)
        if (a > 0) {
            dimPaint.color = dimColor
            canvas.drawRect(0f, 0f, vw, vh, dimPaint)
        }
    }
}
