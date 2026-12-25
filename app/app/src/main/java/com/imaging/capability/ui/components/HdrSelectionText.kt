package com.imaging.capability.ui.components

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BlendMode
import android.graphics.BlendModeColorFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Gainmap
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import android.text.TextPaint
import android.text.TextUtils
import android.view.View
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Target HDR headroom ratio for the Photo Picker selection count:
 * - Returns `1.0f` (SDR baseline) when nothing is selected so power/luminance stay normal.
 * - Boosts up to `2.45f` over light frosted glass and `2.85f` over dark frosted glass once at
 *   least one item is selected, driving OLED panels into true hardware HDR peak brightness.
 */
internal fun hdrSelectionHeadroom(selectedCount: Int, darkFraction: Float): Float {
    if (selectedCount <= 0) return 1.0f
    val t = darkFraction.coerceIn(0f, 1f)
    return 2.45f + (2.85f - 2.45f) * t
}

/**
 * Base SDR glyph color for the HDR selection count, smoothly adapted to the bottom bar's
 * [darkFraction] (`0f` = light frosted glass, `1f` = dark frosted glass):
 * - Over light glass: vivid sapphire `#0064EB` (high WCAG contrast + electric HDR lift).
 * - Over dark glass: pure crystal white `#FFFFFF` (lifted up to 2.85x OLED peak white).
 */
internal fun hdrSelectionBaseColorArgb(darkFraction: Float): Int =
    blendArgbInt(0xFF0070F0.toInt(), 0xFFFFFFFF.toInt(), darkFraction)

/** Muted SDR color for the idle hint ("轻点或横滑即可多选"), smoothly adapted to [darkFraction]. */
internal fun sdrHintColorArgb(darkFraction: Float): Int =
    blendArgbInt(0x9E1B1C1E.toInt(), 0xA6FFFFFF.toInt(), darkFraction)

internal fun blendArgbInt(c0: Int, c1: Int, t: Float): Int {
    val k = t.coerceIn(0f, 1f)
    val a = ((c0 ushr 24) and 0xFF) + (((c1 ushr 24) and 0xFF) - ((c0 ushr 24) and 0xFF)) * k
    val r = ((c0 shr 16) and 0xFF) + (((c1 shr 16) and 0xFF) - ((c0 shr 16) and 0xFF)) * k
    val g = ((c0 shr 8) and 0xFF) + (((c1 shr 8) and 0xFF) - ((c0 shr 8) and 0xFF)) * k
    val b = (c0 and 0xFF) + ((c1 and 0xFF) - (c0 and 0xFF)) * k
    return ((a.toInt().coerceIn(0, 255)) shl 24) or
        ((r.toInt().coerceIn(0, 255)) shl 16) or
        ((g.toInt().coerceIn(0, 255)) shl 8) or
        (b.toInt().coerceIn(0, 255))
}

/**
 * Native View rendering razor-sharp selection count text backed by a real Android 14+ (API 34+)
 * Ultra HDR [Gainmap] bitmap so SurfaceFlinger / HWUI boosts the glyph luminance above 100% SDR
 * white on HDR OLED displays (e.g. Find X9 Ultra ColorOS 17) with zero window-surface recreation.
 */
internal class HdrLuminanceTextView(context: Context) : View(context) {
    private var label: String = ""
    private var baseColor: Int = Color.WHITE
    private var hdrRatio: Float = 1f

    private var cachedBitmap: Bitmap? = null
    private var cachedKey: String? = null
    private var lastFilterColor: Int = Color.TRANSPARENT

    private val drawPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        typeface = com.imaging.capability.ui.theme.CouiFonts.nativeSansTypeface(500)
        fontFeatureSettings = "tnum"
    }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        isClickable = false
        isFocusable = false
    }

    /**
     * Updates text, tint color and HDR headroom.
     *
     * Key optimization: the underlying Ultra HDR [Gainmap] glyph bitmap is rendered ONCE in pure
     * white per `(label, size, fontPx, isHdr)` and tinted dynamically at draw time via
     * [BlendMode.MODULATE], preserving full hardware HDR luminance expansion while incurring ZERO
     * bitmap/Gainmap allocations or recycles during adaptive light <-> dark glass transitions.
     */
    fun updateState(text: String, baseColorArgb: Int, darkFrac: Float, ratio: Float) {
        val bucketRatio = if (ratio > 1.02f) 2.75f else 1.0f
        val textOrHdrChanged = label != text || abs(hdrRatio - bucketRatio) > 1e-4f
        val colorChanged = baseColor != baseColorArgb
        if (!textOrHdrChanged && !colorChanged) return
        label = text
        baseColor = baseColorArgb
        hdrRatio = bucketRatio
        if (textOrHdrChanged) {
            cachedKey = null
        }
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val density = resources.displayMetrics.density
        textPaint.textSize = 15.5f * resources.displayMetrics.scaledDensity
        val fm = textPaint.fontMetrics
        val textH = kotlin.math.ceil((fm.descent - fm.ascent + 10f * density).toDouble()).toInt()
        val desiredH = maxOf((34f * density).roundToInt(), textH)
        val w = MeasureSpec.getSize(widthMeasureSpec).coerceAtLeast(1)
        val h = resolveSize(desiredH, heightMeasureSpec)
        setMeasuredDimension(w, h)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w != oldw || h != oldh) {
            cachedKey = null
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        com.imaging.capability.ui.theme.CouiFonts.trackRedrawOnFontWeightChange(this)
    }

    override fun onDetachedFromWindow() {
        releaseBitmap()
        super.onDetachedFromWindow()
    }

    private fun releaseBitmap() {
        val old = cachedBitmap
        cachedBitmap = null
        cachedKey = null
        if (old != null && !old.isRecycled) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                runCatching { old.gainmap?.gainmapContents?.recycle() }
            }
            old.recycle()
        }
    }

    private fun ensureBitmap(): Bitmap? {
        val w = width
        val h = height
        if (w <= 2 || h <= 2 || label.isEmpty()) return null
        val fontPx = 15.5f * resources.displayMetrics.scaledDensity
        val isHdr = hdrRatio > 1.02f
        val key = "$label|$isHdr|${w}x$h|${fontPx.roundToInt()}|${com.imaging.capability.ui.theme.CouiFonts.systemFontWeightSpec}"
        val existing = cachedBitmap
        if (key == cachedKey && existing != null && !existing.isRecycled) return existing

        releaseBitmap()
        val density = resources.displayMetrics.density
        textPaint.textSize = fontPx
        textPaint.typeface = com.imaging.capability.ui.theme.CouiFonts.nativeSansTypeface(500)
        val padStart = (2f * density)
        val availW = (w - padStart * 2f).coerceAtLeast(1f)
        val ellipsized = TextUtils.ellipsize(label, textPaint, availW, TextUtils.TruncateAt.END).toString()
        val fm = textPaint.fontMetrics
        val baseline = (h - fm.ascent - fm.descent) * 0.5f

        // Render pure white base glyph + soft optical radiance halo once; MODULATE colorFilter
        // tints both core & halo seamlessly at 120 Hz while multiplying the Gainmap HDR output.
        val baseBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val baseCanvas = Canvas(baseBmp)
        textPaint.color = Color.WHITE
        textPaint.setShadowLayer(
            if (isHdr) 3.2f * density else 0f,
            0f,
            0f,
            if (isHdr) 0x52FFFFFF else Color.TRANSPARENT,
        )
        baseCanvas.drawText(ellipsized, padStart, baseline, textPaint)
        textPaint.clearShadowLayer()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && isHdr) {
            runCatching {
                val gainBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                val gainCanvas = Canvas(gainBmp)
                gainCanvas.drawColor(Color.BLACK)

                // Soft fringe gain + crisp full-strength glyph core gain (0 -> 1.0x SDR, 255 -> hdrRatio).
                val gainPaint = TextPaint(textPaint)
                gainPaint.color = 0xFF787878.toInt()
                gainPaint.setShadowLayer(2.4f * density, 0f, 0f, 0xFF686868.toInt())
                gainCanvas.drawText(ellipsized, padStart, baseline, gainPaint)
                gainPaint.clearShadowLayer()
                gainPaint.color = Color.WHITE
                gainCanvas.drawText(ellipsized, padStart, baseline, gainPaint)

                val gm = Gainmap(gainBmp).apply {
                    setRatioMin(1f, 1f, 1f)
                    setRatioMax(hdrRatio, hdrRatio, hdrRatio)
                    setGamma(1f, 1f, 1f)
                    setEpsilonSdr(0.008f, 0.008f, 0.008f)
                    setEpsilonHdr(0.008f, 0.008f, 0.008f)
                    setMinDisplayRatioForHdrTransition(1.0f)
                    setDisplayRatioForFullHdr(2.0f)
                }
                baseBmp.gainmap = gm
            }
        }

        cachedBitmap = baseBmp
        cachedKey = key
        return baseBmp
    }

    override fun onDraw(canvas: Canvas) {
        val bmp = ensureBitmap() ?: return
        if (baseColor == Color.WHITE) {
            if (drawPaint.colorFilter != null) {
                drawPaint.colorFilter = null
                lastFilterColor = Color.WHITE
            }
        } else if (lastFilterColor != baseColor || drawPaint.colorFilter == null) {
            drawPaint.colorFilter = BlendModeColorFilter(baseColor, BlendMode.MODULATE)
            lastFilterColor = baseColor
        }
        canvas.drawBitmap(bmp, 0f, 0f, drawPaint)
    }
}

/**
 * Adaptive Photo Picker bottom-bar selection counter:
 * - When [selectedCount] == 0, renders the calm SDR hint ("轻点或横滑即可多选") tinted smoothly
 *   for the current adaptive [darkFraction].
 * - Once [selectedCount] > 0, smoothly ignites into a true hardware Ultra HDR [Gainmap] readout
 *   ("已选 X 项") so selected state pops unmistakably on HDR OLED displays.
 */
@Composable
internal fun HdrSelectionStatusText(
    selectedCount: Int,
    countText: String,
    hintText: String,
    darkFraction: Float = 0f,
    modifier: Modifier = Modifier,
    darkFractionProvider: (() -> Float)? = null,
) {
    val active = selectedCount > 0
    val countProgress by animateFloatAsState(
        targetValue = if (active) 1f else 0f,
        animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing),
        label = "selectionCountFade",
    )
    val displayText = if (active) countText else hintText

    Box(
        modifier = modifier
            .heightIn(min = 34.dp)
            .clearAndSetSemantics {
                liveRegion = LiveRegionMode.Polite
                text = AnnotatedString(displayText)
                contentDescription = displayText
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        if (countProgress < 0.99f) {
            BasicText(
                text = hintText,
                style = TextStyle(
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                ),
                color = {
                    ComposeColor(sdrHintColorArgb(darkFractionProvider?.invoke() ?: darkFraction))
                },
                maxLines = 2,
                modifier = Modifier
                    .fillMaxWidth()
                    .graphicsLayer { alpha = (1f - countProgress).coerceIn(0f, 1f) },
            )
        }
        if (countProgress > 0.01f && countText.isNotEmpty()) {
            BasicText(
                text = countText,
                style = TextStyle(
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                ),
                color = {
                    ComposeColor(hdrSelectionBaseColorArgb(darkFractionProvider?.invoke() ?: darkFraction))
                },
                maxLines = 1,
                modifier = Modifier
                    .fillMaxWidth()
                    .graphicsLayer { alpha = countProgress.coerceIn(0f, 1f) },
            )
        }
    }
}
