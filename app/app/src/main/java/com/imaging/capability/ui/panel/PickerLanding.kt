package com.imaging.capability.ui.panel

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.view.View
import android.widget.ImageView
import com.imaging.capability.ui.components.SurfaceFrame
import com.imaging.capability.ui.components.smoothStep
import kotlin.math.min

/**
 * Pure exit-ownership rules shared by the host and JVM regression tests.
 *
 * The application only previews a return when the same gesture can finish on real captured pixels:
 * handing a frozen mid-pose preview to the native transition is a second exit, not a fallback.
 * Once the local morph has issued `super.finish()`, or the result was already delivered, a tap on
 * the landing control must never restart SourceMotion on the dying activity.
 */
internal object PickerReturnPolicy {
    fun canArmPreview(target: Any?, pageSnapshot: Any?): Boolean = target != null && pageSnapshot != null

    fun acceptsReopenGesture(
        closingLocally: Boolean,
        delivered: Boolean,
        closePrepared: Boolean,
        finishing: Boolean,
    ): Boolean = closingLocally && !delivered && !closePrepared && !finishing

    /**
     * The real source  is restored only after whichever owner is still projecting it is done.
     * KIT close morphs set [closingKit], and an application-local return sets [localInFlight] from
     * the moment SourceMotion settles to the source until finishLocalTransition()/destroy clears
     * it. MainActivity.onResume may arrive while the host window is still finishing: restoring the
     * real button early would clear the ledger and could show two  glyphs at the landing site.
     */
    fun shouldRestoreSourcePlus(closingKit: Boolean, localInFlight: Boolean): Boolean =
        !closingKit && !localInFlight
}

/**
 * Cover just the original glyph in the landing buffer while it is travelling. All other pixels
 * are the original window. In the last frame draw the unmodified buffer before switching windows.
 */
internal class LandingImage(context: Context) : ImageView(context) {
    var target: Rect? = null
    var covered = false
        set(value) { if (field != value) { field = value; invalidate() } }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val r = target ?: return
        if (!covered) return
        val bitmap = (drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap ?: return
        if (bitmap.isRecycled || width == 0 || height == 0) return
        val x = ((r.left - 4) * bitmap.width / width).coerceIn(0, bitmap.width - 1)
        val y = (r.centerY() * bitmap.height / height).coerceIn(0, bitmap.height - 1)
        paint.color = bitmap.getPixel(x, y)
        canvas.drawCircle(r.exactCenterX(), r.exactCenterY(), min(r.width(), r.height()) * .5f + 1f, paint)
    }
}

/** The outline remains opaque while gallery content disappears. The glyph grows out of its centre. */
internal class PickerLanding(context: Context, private val pageColor: Int) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    var target: Rect? = null
    var pose: SurfaceFrame? = null
        set(value) { field = value; invalidate() }

    override fun onDraw(canvas: Canvas) {
        val f = pose ?: return
        val r = target ?: return
        if (f.open >= .55f || f.open == 0f) return
        val whiten = 1f - smoothStep(.022f, .29f, f.open)
        paint.color = android.graphics.Color.rgb(
            Color.red(pageColor) + ((255 - Color.red(pageColor)) * whiten).toInt(),
            Color.green(pageColor) + ((255 - Color.green(pageColor)) * whiten).toInt(),
            Color.blue(pageColor) + ((255 - Color.blue(pageColor)) * whiten).toInt())
        val a = f.width * f.sourceScale * .5f
        val b = f.height * f.sourceScale * .5f
        canvas.drawRoundRect(f.cx - a, f.cy - b, f.cx + a, f.cy + b, f.corner, f.corner, paint)
        val opacity = 1f - smoothStep(.035f, .18f, f.open)
        if (opacity <= 0f) return
        val unit = min(r.width(), r.height()) * f.sourceScale
        val half = unit * .128f * (.68f + .32f * opacity)
        paint.color = Color.argb((255 * opacity).toInt(), 26, 26, 26)
        paint.strokeWidth = unit * .031f
        canvas.drawLine(f.cx - half, f.cy, f.cx + half, f.cy, paint)
        canvas.drawLine(f.cx, f.cy - half, f.cx, f.cy + half, paint)
    }
}
