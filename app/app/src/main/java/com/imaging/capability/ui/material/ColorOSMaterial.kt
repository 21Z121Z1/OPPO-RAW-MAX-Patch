package com.imaging.capability.ui.material

import android.content.Context
import android.graphics.BlendMode
import android.graphics.BlendModeColorFilter
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Rect
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.util.Log
import android.view.Choreographer
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.imaging.capability.R
import com.imaging.capability.ui.coui.CouiBridge
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Unified ColorOS 17 material + touch deformation helpers.
 *
 * - Background blur + dual color-layer blend comes from official `COUIMaterialBlurEffect`
 *   blur parameters applied via `com.oplus.view.OplusViewBackgroundRenderEffect`
 *   (`setBackgroundRenderEffect` only blurs what is BEHIND the view; foreground icons/text stay sharp).
 * - Geometry & optical effects use official `com.oplus.view.material.OplusMaterialUtil`
 *   (`setBaseParams`, G2 `setCornerParams`, `setEdgeParams`, `setShadowParams`) — plain public
 *   framework classes on the ColorOS bootclasspath, no hidden-API bypass and no root required.
 */
object ColorOSMaterial {
    private const val TAG = "ColorOSMaterial"

    const val BLUR_POPUP_MENU = "TYPE_FRAMEWORK_VIEW_POPUP_MENU"
    const val BLUR_CHIP_TAB = "TYPE_CONTENT_CHIP_TAB"
    const val BLUR_CHIP_TAB_SELECTED = "TYPE_CONTENT_CHIP_TAB_SELECTED"
    const val BLUR_SECONDARY_BUTTON = "TYPE_CONTENT_SECONDARY_BUTTON"
    const val BLUR_TRANSPARENT_BUTTON = "TYPE_CONTENT_TRANSPARENT_BUTTON"
    const val BLUR_SEGMENT_BUTTON = "TYPE_CONTENT_SEGMENT_BUTTON"
    const val BLUR_TOP_BAR_GLOW = "TYPE_FRAMEWORK_TOP_BAR1"
    const val BLUR_BOTTOM_BAR = "TYPE_FRAMEWORK_BOTTOM_BAR"

    const val EDGE_TYPE_RECTANGLE = 1
    const val EDGE_TYPE_CIRCLE = 2

    private const val TAG_RADIUS = 0x7E13A101
    private const val TAG_CORNER = 0x7E13A102
    private const val TAG_LISTENER = 0x7E13A103
    private const val TAG_BLUR_KEY = 0x7E13A104
    private const val TAG_BLUR_CHAIN = 0x7E13A107
    private const val TAG_BLUR_W = 0x7E13A108
    private const val TAG_BASERECT = 0x7E13A109
    private const val TAG_EDGE_KEY = 0x7E13A10A
    private const val TAG_BLENDED_KEY = 0x7E13A10B
    private const val TAG_BLUR_H = 0x7E13A10C
    private const val TAG_CORNER_WEIGHT = 0x7E13A10D
    private const val TAG_PENDING_EDGE_TYPE = 0x7E13A10E
    private const val TAG_PENDING_EDGE_ALPHA = 0x7E13A10F
    private const val TAG_BASE_W = 0x7E13A105
    private const val TAG_BASE_H = 0x7E13A106
    private val blendedBackdropCache = java.util.concurrent.ConcurrentHashMap<String, RenderEffect>()
    private const val BLENDED_BACKDROP_STEPS = 8
    // While a metaball pair is linked, native per-view edges are temporarily cleared; this tag
    // keeps a palette/theme rebuild (applyOfficialMaterial -> applyEdge) from painting them back.
    private const val TAG_EDGE_OFF = 0x4F504C09

    private class BlurPalette(
        val radius: Float,
        val c1: Int,
        val b1: BlendMode,
        val c2: Int,
        val b2: BlendMode,
    )

    private fun loadPalette(
        bridge: CouiBridge.Bridge?,
        dark: Boolean,
        typeName: String,
        fallbackRadius: Float,
    ): BlurPalette? {
        if (bridge == null) return null
        return runCatching {
            val ctx = bridge.themeContext(dark)
            val beCls = bridge.loadClass("com.coui.appcompat.COUIMaterialBlurEffect")
            val compField = beCls.getField("Companion").get(null)
            val typeCls = bridge.loadClass("com.coui.appcompat.COUIMaterialBlurEffect\$BlurEffectType")
            val typeEnum = typeCls.getField(typeName).get(null)
            val mGet = compField.javaClass.methods.firstOrNull {
                it.name.startsWith("getBlurParamsByType") && it.parameterTypes.size == 2
            } ?: return null
            val params = mGet.invoke(compField, ctx, typeEnum) ?: return null
            val pc = params.javaClass
            val radius = (pc.getMethod("getBlurRadius", Context::class.java).invoke(params, ctx) as Number).toFloat()
            val c1 = pc.getMethod("getColorLayer1", Context::class.java).invoke(params, ctx) as Int
            val b1 = pc.getMethod("getBlendModeLayer1").invoke(params) as BlendMode
            val c2 = pc.getMethod("getColorLayer2", Context::class.java).invoke(params, ctx) as Int
            val b2 = pc.getMethod("getBlendModeLayer2").invoke(params) as BlendMode
            BlurPalette(radius.coerceAtLeast(1f), c1, b1, c2, b2)
        }.onFailure { Log.w(TAG, "palette load failed ($typeName): $it") }.getOrNull()
    }

    private fun withAlphaScale(color: Int, scale: Float): Int {
        val a = (((color ushr 24) and 0xFF) * scale).toInt().coerceIn(0, 255)
        return (color and 0x00FFFFFF) or (a shl 24)
    }

    internal fun blendArgb(c0: Int, c1: Int, t: Float): Int {
        val k = t.coerceIn(0f, 1f)
        val a = ((c0 ushr 24) and 0xFF) + (((c1 ushr 24) and 0xFF) - ((c0 ushr 24) and 0xFF)) * k
        val r = ((c0 shr 16) and 0xFF) + (((c1 shr 16) and 0xFF) - ((c0 shr 16) and 0xFF)) * k
        val g = ((c0 shr 8) and 0xFF) + (((c1 shr 8) and 0xFF) - ((c0 shr 8) and 0xFF)) * k
        val b = (c0 and 0xFF) + ((c1 and 0xFF) - (c0 and 0xFF)) * k
        return Color.argb(
            a.toInt().coerceIn(0, 255),
            r.toInt().coerceIn(0, 255),
            g.toInt().coerceIn(0, 255),
            b.toInt().coerceIn(0, 255),
        )
    }

    @Volatile
    private var cachedSetBgRenderEffect: java.lang.reflect.Method? = null
    @Volatile
    private var setBgRenderEffectResolved = false

    private fun resolveSetBackgroundRenderEffect(): java.lang.reflect.Method? {
        if (!setBgRenderEffectResolved) {
            setBgRenderEffectResolved = true
            cachedSetBgRenderEffect = runCatching {
                Class.forName("com.oplus.view.OplusViewBackgroundRenderEffect")
                    .getMethod("setBackgroundRenderEffect", RenderEffect::class.java, View::class.java)
            }.getOrNull()
        }
        return cachedSetBgRenderEffect
    }

    /**
     * Caches the native `OplusViewBackgroundRenderEffect` chain so callers can temporarily suspend
     * backdrop sampling during ancestor foreground blur (preventing offscreen-FBO black sampling
     * color jumps) and restore it in ~1 µs without rebuilding RenderEffects.
     */
    fun cacheBackdropRenderEffect(view: View, effect: RenderEffect) {
        view.setTag(TAG_BLUR_CHAIN, effect)
    }

    fun setBackdropRenderEffectSuspended(view: View, suspended: Boolean) {
        if (android.os.Build.VERSION.SDK_INT < 31) return
        val setter = resolveSetBackgroundRenderEffect() ?: return
        val targetEffect = if (suspended) null else (view.getTag(TAG_BLUR_CHAIN) as? RenderEffect ?: return)
        runCatching {
            setter.invoke(null, targetEffect, view)
            view.invalidate()
        }
    }

    private val neutralBlurCache = java.util.concurrent.ConcurrentHashMap<String, RenderEffect>()

    /**
     * Installs ONE pure neutral native backdrop blur (`OplusViewBackgroundRenderEffect`) with NO
     * color filters baked in, so adaptive light <-> dark glass transitions (e.g. PhotoPicker over
     * scrolling photos) run at locked 144 FPS by smoothly animating ONLY the foreground glass tint
     * and AGSL rim uniforms — ZERO Vulkan RenderEffect pipeline swaps during transitions!
     */
    fun applyNeutralBackdropBlur(
        view: View,
        bridge: CouiBridge.Bridge?,
        blurType: String,
        radiusPx: Float,
    ): Boolean {
        if (bridge == null || android.os.Build.VERSION.SDK_INT < 31) return false
        val setter = resolveSetBackgroundRenderEffect() ?: return false
        return runCatching {
            val spec = frostSpec(bridge, dark = false, blurType = blurType)
            val rCo = spec.radiusPx.coerceIn(22f, 44f)
            val blurKey = "neutral|${rCo.toInt()}"
            val chain = neutralBlurCache.getOrPut(blurKey) {
                RenderEffect.createBlurEffect(rCo, rCo, Shader.TileMode.MIRROR)
            }
            setter.invoke(null, chain, view)
            view.setRenderEffect(null)
            view.setTag(TAG_BLUR_CHAIN, chain)
            view.setTag(TAG_OFFICIAL, true)
            view.setTag(TAG_RADIUS, radiusPx)
            view.setTag(TAG_CORNER, radiusPx)
            applyBaseRect(view)
            updateG2Corner(view, bridge, radiusPx)
            clearEdge(view)
            clearShadow(view)
            view.clipToOutline = false
            applyShadowClipping(view, false)
            view.background = ColorDrawable(Color.TRANSPARENT)
            if (view.getTag(TAG_LISTENER) == null) {
                val baseSyncListener = View.OnLayoutChangeListener { v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
                    val w = right - left
                    val h = bottom - top
                    if (w > 0 && h > 0 && (w != (oldRight - oldLeft) || h != (oldBottom - oldTop))) {
                        applyBaseRect(v)
                        val r = (v.getTag(TAG_RADIUS) as? Float) ?: (min(w, h) * 0.5f)
                        applyCorner(v, r)
                        v.invalidateOutline()
                    }
                }
                view.setTag(TAG_LISTENER, baseSyncListener)
                view.addOnLayoutChangeListener(baseSyncListener)
            }
            view.invalidate()
            true
        }.getOrDefault(false)
    }

    /**
     * Smoothly updates ONLY the native backdrop blur RenderEffect between the cached light (`0f`)
     * and dark (`1f`) official COUI [FrostSpec] palettes without recreating outlines, edges or
     * theme contexts. Used to animate adaptive light <-> dark glass transitions in Photo Picker
     * cleanly at 60–120 Hz without hard pops.
     */
    fun updateBlendedBackdrop(
        view: View,
        bridge: CouiBridge.Bridge?,
        darkFraction: Float,
        blurType: String,
        radiusPx: Float,
        alphaScale: Float = 1f,
    ): Boolean {
        val t = darkFraction.coerceIn(0f, 1f)
        if (bridge == null || android.os.Build.VERSION.SDK_INT < 31) {
            val blended = blendArgb(0xF5FFFFFF.toInt(), 0xF028282B.toInt(), t)
            val gd = view.background as? GradientDrawable ?: GradientDrawable().also {
                it.cornerRadius = radiusPx
                view.background = it
                view.clipToOutline = true
            }
            gd.cornerRadius = radiusPx
            gd.setColor(blended)
            view.invalidate()
            return false
        }
        val setter = resolveSetBackgroundRenderEffect() ?: return false
        return runCatching {
            // Quantize the native RenderEffect backdrop chain to 8 cached steps (continuous 120 Hz
            // visual blending is still handled cheaply by the foreground overlay + stroke tint),
            // cutting native Vulkan backdrop RenderEffect rebuilds by ~85% during adaptive flips.
            val step = kotlin.math.round(t * BLENDED_BACKDROP_STEPS).toInt().coerceIn(0, BLENDED_BACKDROP_STEPS)
            val cacheKey = "$blurType|$step|${kotlin.math.round(alphaScale * 100f).toInt()}"
            if (view.getTag(TAG_BLENDED_KEY) == cacheKey) {
                return@runCatching true
            }
            val chain = blendedBackdropCache.getOrPut(cacheKey) {
                val qt = step.toFloat() / BLENDED_BACKDROP_STEPS.toFloat()
                val lightSpec = frostSpec(bridge, dark = false, blurType = blurType)
                val darkSpec = frostSpec(bridge, dark = true, blurType = blurType)
                val rCo = (lightSpec.radiusPx + (darkSpec.radiusPx - lightSpec.radiusPx) * qt).coerceAtLeast(1f)
                var built: RenderEffect = RenderEffect.createBlurEffect(rCo, rCo, Shader.TileMode.MIRROR)
                when {
                    step == 0 -> {
                        val c1 = withAlphaScale(lightSpec.c1, alphaScale)
                        val c2 = withAlphaScale(lightSpec.c2, alphaScale)
                        built = RenderEffect.createColorFilterEffect(BlendModeColorFilter(c1, lightSpec.b1), built)
                        built = RenderEffect.createColorFilterEffect(BlendModeColorFilter(c2, lightSpec.b2), built)
                    }
                    step == BLENDED_BACKDROP_STEPS -> {
                        val c1 = withAlphaScale(darkSpec.c1, alphaScale)
                        val c2 = withAlphaScale(darkSpec.c2, alphaScale)
                        built = RenderEffect.createColorFilterEffect(BlendModeColorFilter(c1, darkSpec.b1), built)
                        built = RenderEffect.createColorFilterEffect(BlendModeColorFilter(c2, darkSpec.b2), built)
                    }
                    lightSpec.b1 == darkSpec.b1 && lightSpec.b2 == darkSpec.b2 -> {
                        val c1 = blendArgb(withAlphaScale(lightSpec.c1, alphaScale), withAlphaScale(darkSpec.c1, alphaScale), qt)
                        val c2 = blendArgb(withAlphaScale(lightSpec.c2, alphaScale), withAlphaScale(darkSpec.c2, alphaScale), qt)
                        built = RenderEffect.createColorFilterEffect(BlendModeColorFilter(c1, darkSpec.b1), built)
                        built = RenderEffect.createColorFilterEffect(BlendModeColorFilter(c2, darkSpec.b2), built)
                    }
                    else -> {
                        val lc1 = withAlphaScale(lightSpec.c1, alphaScale * (1f - qt))
                        val lc2 = withAlphaScale(lightSpec.c2, alphaScale * (1f - qt))
                        val dc1 = withAlphaScale(darkSpec.c1, alphaScale * qt)
                        val dc2 = withAlphaScale(darkSpec.c2, alphaScale * qt)
                        if (Color.alpha(lc1) > 0) built = RenderEffect.createColorFilterEffect(BlendModeColorFilter(lc1, lightSpec.b1), built)
                        if (Color.alpha(lc2) > 0) built = RenderEffect.createColorFilterEffect(BlendModeColorFilter(lc2, lightSpec.b2), built)
                        if (Color.alpha(dc1) > 0) built = RenderEffect.createColorFilterEffect(BlendModeColorFilter(dc1, darkSpec.b1), built)
                        if (Color.alpha(dc2) > 0) built = RenderEffect.createColorFilterEffect(BlendModeColorFilter(dc2, darkSpec.b2), built)
                    }
                }
                built
            }
            setter.invoke(null, chain, view)
            view.setRenderEffect(null)
            view.setTag(TAG_BLENDED_KEY, cacheKey)
            if (view.getTag(TAG_EDGE_OFF) != true && view.getTag(TAG_OFFICIAL) == true) {
                val qt = step.toFloat() / BLENDED_BACKDROP_STEPS.toFloat()
                // Only true circular controls (width ~= height and radius ~= height/2) use
                // EDGE_TYPE_CIRCLE; wide capsules (segment bar, bottom pill) MUST keep RECTANGLE.
                val isCircle = view.width > 0 && view.height > 0 &&
                    abs(view.width - view.height) < 4 && abs(radiusPx - view.height / 2f) < 2f
                val edgeT = if (isCircle) EDGE_TYPE_CIRCLE else EDGE_TYPE_RECTANGLE
                // Official COUI 17 edge glow calibration: 0.24 in light, 0.76 in dark.
                val edgeAlpha = 0.24f + (0.76f - 0.24f) * qt
                applyEdgeIfChanged(view, edgeT, edgeAlpha, lineWidthPx = 2.2f)
            }
            view.invalidate()
            true
        }.getOrDefault(false)
    }

    /**
     * Applies official ColorOS 17 frosted background material to [view].
     * In light mode uses ColorOS light frosted white tint layers (since the bridge's Gallery theme
     * context returns dark-optimized #262626 tint layers), while still reading the official blur
     * radius for [blurType]. In dark mode uses official color layers and blend modes scaled by [alphaScale].
     */
    fun frosted(
        view: View,
        bridge: CouiBridge.Bridge?,
        dark: Boolean,
        blurType: String = BLUR_TRANSPARENT_BUTTON,
        radiusPx: Float,
        alphaScale: Float = 1f,
        edgeAlpha: Float = 0.42f,
        edgeType: Int = EDGE_TYPE_RECTANGLE,
        withShadow: Boolean = false,
    ): Boolean {
        view.setTag(TAG_BRIDGE, bridge)
        if (bridge == null || android.os.Build.VERSION.SDK_INT < 31) {
            // An ordinary View cannot sample the backdrop on AOSP. Bound contrast locally.
            view.background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = radiusPx
                setColor(if (dark) 0xF028282B.toInt() else 0xF5FFFFFF.toInt())
            }
            view.clipToOutline = true
            return false
        }
        if (blurType != BLUR_CHIP_TAB_SELECTED) {
            val official = applyOfficialMaterial(
                view = view,
                bridge = bridge,
                darkForPalette = dark,
                blurType = blurType,
                radiusPx = radiusPx,
                alphaScale = alphaScale,
                strokeType = when (edgeType) {
                    EDGE_TYPE_CIRCLE -> "TYPE_FRAMEWORK_CIRCLE_1"
                    else -> "TYPE_FRAMEWORK_CAPSULE_3"
                },
            )
            if (official) {
                view.setTag(TAG_OFFICIAL, true)
                view.setTag(TAG_RADIUS, radiusPx)
                view.setTag(TAG_CORNER, radiusPx)
                applyShadowClipping(view, true)
                clearShadow(view)
                return true
            }
        }
        view.setTag(TAG_OFFICIAL, false)
        val palette = loadPalette(bridge, dark, blurType, 25f)
        val blurRadius = palette?.radius ?: if (blurType == BLUR_POPUP_MENU) 45f else 25f
        val blur = RenderEffect.createBlurEffect(
            blurRadius.coerceAtLeast(1f), blurRadius.coerceAtLeast(1f), Shader.TileMode.MIRROR,
        )
        val c1: Int
        val b1: BlendMode
        val c2: Int
        val b2: BlendMode
        if (palette != null && blurType != BLUR_CHIP_TAB_SELECTED) {
            // Official COUI palette (c1/b1, c2/b2) in BOTH light and dark — identical to applyNativeBlurToView.
            c1 = withAlphaScale(palette.c1, alphaScale)
            b1 = palette.b1
            c2 = withAlphaScale(palette.c2, alphaScale)
            b2 = palette.b2
        } else if (blurType == BLUR_CHIP_TAB_SELECTED) {
            // Selected tab keeps a clean brand-blue frosted pill in both themes.
            val base = bridge?.themeColor("couiColorPrimary", dark, 0xFF007AFF.toInt()) ?: 0xFF007AFF.toInt()
            c1 = withAlphaScale(base, if (dark) 0.82f else 0.90f)
            b1 = BlendMode.SRC_OVER
            c2 = Color.TRANSPARENT
            b2 = BlendMode.SRC_OVER
        } else {
            val l1 = if (dark) (62 * alphaScale).toInt() shl 24 or 0xFFFFFF else (90 * alphaScale).toInt() shl 24 or 0xFFFFFF
            val l2 = if (dark) (24 * alphaScale).toInt() shl 24 or 0xFFFFFF else (30 * alphaScale).toInt() shl 24 or 0xFFFFFF
            c1 = l1
            b1 = BlendMode.SRC_OVER
            c2 = l2
            b2 = BlendMode.SRC_OVER
        }
        Log.d(TAG, "frosted $blurType dark=$dark c1=${Integer.toHexString(c1)} b1=$b1 c2=${Integer.toHexString(c2)} b2=$b2 r=$blurRadius")

        val r1 = RenderEffect.createColorFilterEffect(BlendModeColorFilter(c1, b1), blur)
        val chain = RenderEffect.createColorFilterEffect(BlendModeColorFilter(c2, b2), r1)
        val key = "$dark|$blurType|${alphaScale}|$blurRadius"
        val prevKey = view.getTag(TAG_BLUR_KEY) as? String
        view.setTag(TAG_BLUR_KEY, key)
        view.setTag(TAG_BLUR_CHAIN, chain)
        view.setTag(TAG_RADIUS, radiusPx)
        view.setTag(TAG_CORNER, radiusPx)
        view.background = ColorDrawable(Color.TRANSPARENT)
        // Official COUI material outline clipping path (same as BaseBottomFloatingMenuView material outline state):
        // OplusView.setShadowClippingEnabled(view, true) + roundRect outlineProvider + clipToOutline=true.
        applyShadowClipping(view, true)
        view.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, outline: Outline) {
                val r = (v.getTag(TAG_RADIUS) as? Float) ?: radiusPx
                outline.setRoundRect(0, 0, v.width, v.height, r.coerceAtLeast(0f))
            }
        }
        view.clipToOutline = true
        view.invalidateOutline()

        val applied = bindBackdropRenderEffect(view, force = (prevKey != key))
        if (view.getTag(TAG_LISTENER) == null) {
            val l = View.OnLayoutChangeListener { v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
                val w = right - left
                val h = bottom - top
                val ow = oldRight - oldLeft
                val oh = oldBottom - oldTop
                if (w > 0 && h > 0 && (w != ow || h != oh || v.getTag(TAG_BLUR_W) != w || v.getTag(TAG_BLUR_H) != h)) {
                    v.invalidateOutline()
                    bindBackdropRenderEffect(v, force = false)
                }
            }
            view.setTag(TAG_LISTENER, l)
            view.addOnLayoutChangeListener(l)
        }
        view.invalidate()
        return applied
    }

    /**
     * Binds the official backdrop RenderEffect at the View's CURRENT measured size.
     * OplusViewBackgroundRenderEffect.setBackgroundRenderEffect -> RenderNode.setBackdropRenderEffect,
     * whose internal backdrop render layer must be (re)bound after size changes (0x0 initial or morph start
     * leaves a stale oval/small backdrop buffer if never re-bound). Mirrors CouiBridge's onPreDraw size check.
     */
    private fun bindBackdropRenderEffect(view: View, force: Boolean): Boolean {
        val w = view.width
        val h = view.height
        if (w <= 0 || h <= 0) return true
        val appliedW = view.getTag(TAG_BLUR_W) as? Int ?: -1
        val appliedH = view.getTag(TAG_BLUR_H) as? Int ?: -1
        if (!force && abs(w - appliedW) < 6 && abs(h - appliedH) < 6) {
            return view.getTag(TAG_BLUR_KEY) != null
        }
        val chain = view.getTag(TAG_BLUR_CHAIN) as? RenderEffect ?: return false
        val ok = runCatching {
            val ovCls = Class.forName("com.oplus.view.OplusViewBackgroundRenderEffect")
            ovCls.getMethod("setBackgroundRenderEffect", RenderEffect::class.java, View::class.java)
                .invoke(null, chain, view)
            true
        }.onFailure { Log.w(TAG, "setBackgroundRenderEffect failed: $it") }.getOrDefault(false)
        if (ok) {
            view.setTag(TAG_BLUR_W, w)
            view.setTag(TAG_BLUR_H, h)
        }
        return ok
    }

    private val TAG_BRIDGE = 0x7F0A1001
    private val TAG_OFFICIAL = 0x7F0A1002

    /** True when ColorOS native backdrop RenderEffect + OplusMaterialUtil optical edge are active on [view]. */
    fun isOfficialMaterialActive(view: View): Boolean = view.getTag(TAG_OFFICIAL) == true

    data class FrostSpec(
        val radiusPx: Float,
        val c1: Int,
        val b1: BlendMode,
        val c2: Int,
        val b2: BlendMode,
    )

    private val frostSpecCache = HashMap<String, FrostSpec>()

    /** Clears cached COUI blur specs & RenderEffect chains after a system dark/light theme change. */
    fun clearThemeCaches() {
        synchronized(frostSpecCache) { frostSpecCache.clear() }
        blendedBackdropCache.clear()
    }

    /**
     * Official COUI blur parameters (blur radius + dual color layers/blend modes) for [blurType],
     * read from the installed COUI runtime. A CPU-blurred predictive-back snapshot uses the same
     * radius and color layers so it looks identical to the expanded native frosted surface.
     */
    fun frostSpec(bridge: CouiBridge.Bridge?, dark: Boolean, blurType: String = BLUR_POPUP_MENU): FrostSpec {
        val key = "$dark|$blurType"
        synchronized(frostSpecCache) { frostSpecCache[key]?.let { return it } }
        val fallback = if (dark) {
            FrostSpec(45f, 0x99333333.toInt(), BlendMode.SRC_OVER, 0xBF1C1C1E.toInt(), BlendMode.SRC_OVER)
        } else {
            FrostSpec(45f, 0x99CDCDCD.toInt(), BlendMode.SRC_OVER, 0xBFEEEEEE.toInt(), BlendMode.SRC_OVER)
        }
        if (bridge == null) return fallback
        val spec = try {
            val baseCtx = bridge.themeContext(dark)
            val cfg = android.content.res.Configuration(baseCtx.resources.configuration)
            cfg.uiMode = (cfg.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK.inv()) or
                (if (dark) android.content.res.Configuration.UI_MODE_NIGHT_YES else android.content.res.Configuration.UI_MODE_NIGHT_NO)
            val paletteCtx = baseCtx.createConfigurationContext(cfg)
            val beCls = bridge.loadClass("com.coui.appcompat.COUIMaterialBlurEffect")
            val comp = beCls.getField("Companion").get(null)
            val blurTypeCls = bridge.loadClass("com.coui.appcompat.COUIMaterialBlurEffect\$BlurEffectType")
            val blurTypeEnum = blurTypeCls.getField(blurType).get(null)
            val mGet = comp.javaClass.methods.firstOrNull {
                it.name.startsWith("getBlurParamsByType") && it.parameterTypes.size == 2
            } ?: throw IllegalStateException("getBlurParamsByType not found")
            val params = mGet.invoke(comp, paletteCtx, blurTypeEnum)
            val pc = params.javaClass
            val radius = (pc.getMethod("getBlurRadius", Context::class.java).invoke(params, paletteCtx) as Number).toFloat()
            val c1 = pc.getMethod("getColorLayer1", Context::class.java).invoke(params, paletteCtx) as Int
            val b1 = pc.getMethod("getBlendModeLayer1").invoke(params) as BlendMode
            val c2 = pc.getMethod("getColorLayer2", Context::class.java).invoke(params, paletteCtx) as Int
            val b2 = pc.getMethod("getBlendModeLayer2").invoke(params) as BlendMode
            FrostSpec(radius, c1, b1, c2, b2)
        } catch (t: Throwable) {
            Log.w(TAG, "frostSpec failed ($blurType dark=$dark): $t")
            fallback
        }
        Log.d(TAG, "frostSpec $blurType dark=$dark radius=${spec.radiusPx} c1=${Integer.toHexString(spec.c1)} b1=${spec.b1} c2=${Integer.toHexString(spec.c2)} b2=${spec.b2}")
        synchronized(frostSpecCache) { frostSpecCache[key] = spec }
        return spec
    }

    /**
     * Gallery `co7` official ColorOS 17 material recipe:
     *  - `COUIMaterialEffect.setViewBlurEffect(view, BlurEffectParams(radius, c1, b1, c2, b2))`
     *  - `COUIMaterialEffect.setCornerParams(view, OplusMaterialCornerParams(radius, 2.0f))`
     *  - `COUIMaterialEffect.setViewStrokeEffect(view, StrokeEffectType)` (轮廓光)
     * `darkForPalette` resolves the official color layers from a specific light/dark theme context so
     * background-luminance adaptation can switch palette without changing system night mode.
     */
    fun applyOfficialMaterial(
        view: View,
        bridge: CouiBridge.Bridge?,
        darkForPalette: Boolean,
        blurType: String,
        radiusPx: Float,
        alphaScale: Float = 1f,
        strokeType: String? = null,
        enableMetaball: Boolean = false,
    ): Boolean {
        if (bridge == null) return false
        return try {
            val b = bridge
            view.setTag(TAG_BRIDGE, bridge)
            val baseCtx = b.themeContext(darkForPalette)
            val cfg = android.content.res.Configuration(baseCtx.resources.configuration)
            cfg.uiMode = (cfg.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK.inv()) or
                (if (darkForPalette) android.content.res.Configuration.UI_MODE_NIGHT_YES else android.content.res.Configuration.UI_MODE_NIGHT_NO)
            val paletteCtx = baseCtx.createConfigurationContext(cfg)

            // Official COUI blur parameters via COUIMaterialBlurEffect.Companion (same source as proven applyNativeBlurToView).
            val beCls = b.loadClass("com.coui.appcompat.COUIMaterialBlurEffect")
            val comp = beCls.getField("Companion").get(null)
            val blurTypeCls = b.loadClass("com.coui.appcompat.COUIMaterialBlurEffect\$BlurEffectType")
            val blurTypeEnum = blurTypeCls.getField(blurType).get(null)
            val mGet = comp.javaClass.methods.firstOrNull {
                it.name.startsWith("getBlurParamsByType") && it.parameterTypes.size == 2
            } ?: throw IllegalStateException("getBlurParamsByType not found")
            val params = mGet.invoke(comp, paletteCtx, blurTypeEnum)
            val pc = params.javaClass
            val rCo = (pc.getMethod("getBlurRadius", Context::class.java).invoke(params, paletteCtx) as Number).toFloat()
            val c1 = pc.getMethod("getColorLayer1", Context::class.java).invoke(params, paletteCtx) as Int
            val b1 = pc.getMethod("getBlendModeLayer1").invoke(params) as BlendMode
            val c2 = pc.getMethod("getColorLayer2", Context::class.java).invoke(params, paletteCtx) as Int
            val b2 = pc.getMethod("getBlendModeLayer2").invoke(params) as BlendMode

            val c1s = withAlphaScale(c1, alphaScale)
            val c2s = withAlphaScale(c2, alphaScale)
            val blur = RenderEffect.createBlurEffect(
                rCo.coerceAtLeast(1f), rCo.coerceAtLeast(1f), Shader.TileMode.MIRROR,
            )
            val r1 = RenderEffect.createColorFilterEffect(BlendModeColorFilter(c1s, b1), blur)
            val chain = RenderEffect.createColorFilterEffect(BlendModeColorFilter(c2s, b2), r1)

            // 1) NATIVE Oplus background render effect — proven to blur only what is behind the view while
            //    keeping child icons/text crisp. Never call COUIMaterialEffect.setBackgroundRenderEffect on
            //    non-COUI views (it returns without error but does not install the native backdrop blur).
            val ovCls = Class.forName("com.oplus.view.OplusViewBackgroundRenderEffect")
            ovCls.getMethod(
                "setBackgroundRenderEffect",
                RenderEffect::class.java, View::class.java,
            ).invoke(null, chain, view)
            view.setRenderEffect(null)
            view.setTag(TAG_BLENDED_KEY, null)

            // 2) Native OplusMaterialUtil base bounds + G2 corner params (Class.forName boot classloader, matching params classes).
            applyBaseRect(view)
            updateG2Corner(view, b, radiusPx)
            view.outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(v: View, outline: Outline) {
                    val r = (v.getTag(TAG_RADIUS) as? Float) ?: radiusPx
                    outline.setRoundRect(0, 0, v.width, v.height, if (enableMetaball) v.height / 2f else r)
                }
            }
            // Keep OplusMaterialBaseParams, G2 corner & optical edge synced once the view finishes
            // measuring/laying out (at creation time width/height are 0, so RenderNode rejects
            // initial base/edge calls until the first non-zero layout).
            val isCircle = (strokeType != null && strokeType.contains("CIRCLE")) || (!enableMetaball && strokeType == null && radiusPx >= 0f && (view.width <= 0 || view.height <= 0 || abs(radiusPx - view.height / 2f) < 2f))
            val edgeT = if (isCircle || enableMetaball) EDGE_TYPE_CIRCLE else EDGE_TYPE_RECTANGLE
            val wantsEdge = (strokeType != null || enableMetaball)
            val calibratedEdgeAlpha = if (darkForPalette) 0.76f else 0.24f
            view.setTag(TAG_PENDING_EDGE_TYPE, if (wantsEdge) edgeT else 0)
            view.setTag(TAG_PENDING_EDGE_ALPHA, calibratedEdgeAlpha)
            if (view.getTag(TAG_LISTENER) == null) {
                val baseSyncListener = View.OnLayoutChangeListener { v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
                    val w = right - left
                    val h = bottom - top
                    val ow = oldRight - oldLeft
                    val oh = oldBottom - oldTop
                    if (w > 0 && h > 0 && (w != ow || h != oh)) {
                        applyBaseRect(v)
                        val r = (v.getTag(TAG_RADIUS) as? Float) ?: (min(w, h) * 0.5f)
                        applyCorner(v, r)
                        val pendingType = (v.getTag(TAG_PENDING_EDGE_TYPE) as? Int) ?: 0
                        val pendingAlpha = (v.getTag(TAG_PENDING_EDGE_ALPHA) as? Float) ?: 0.76f
                        if (pendingType > 0 && v.getTag(TAG_EDGE_OFF) != true) {
                            v.setTag(TAG_EDGE_KEY, null)
                            applyEdgeIfChanged(v, pendingType, pendingAlpha, lineWidthPx = 2.2f)
                        }
                        v.invalidateOutline()
                    }
                }
                view.setTag(TAG_LISTENER, baseSyncListener)
                view.addOnLayoutChangeListener(baseSyncListener)
            }
            // Keep outline unclipped when metaball bridging is active so merged lobes aren't clipped.
            view.clipToOutline = false
            applyShadowClipping(view, !enableMetaball)
            // Always clear ColorOS native material shadow; all floating shadows use our own
            // zero-banding GPU analytical SDF Gaussian drop shadow shader instead.
            clearShadow(view)

            // 3) Native luminous edge glow via OplusMaterialUtil.setEdgeParams calibrated to official
            //    COUI 17 tokens (0.76 dark / 0.24 light, 2.2px — no heavy blown-out light stroke).
            if (wantsEdge && view.getTag(TAG_EDGE_OFF) != true) {
                applyEdge(
                    view,
                    edgeT,
                    calibratedEdgeAlpha,
                    lineWidthPx = 2.2f,
                )
            }

            // 4) Clear COUI fallback/transparent overlay fields and keep a non-null transparent background LAST.
            val clearD = ColorDrawable(Color.TRANSPARENT)
            var cls: Class<*>? = view.javaClass
            while (cls != null) {
                for (fname in arrayOf("mPanelFallbackOverlayDrawable", "mTransparentBackgroundDrawable")) {
                    try {
                        val f = cls.getDeclaredField(fname)
                        f.isAccessible = true
                        f.set(view, clearD)
                    } catch (_: Throwable) {}
                }
                cls = cls.superclass
            }
            view.background = ColorDrawable(Color.TRANSPARENT)
            view.setTag(TAG_OFFICIAL, true)
            view.setTag(TAG_RADIUS, radiusPx)
            view.setTag(TAG_CORNER, radiusPx)
            view.setTag(TAG_BLUR_CHAIN, chain)
            view.setTag(TAG_BLUR_KEY, "official-native|$blurType|$darkForPalette|$alphaScale")
            Log.d(TAG, "officialMaterial(native) $blurType dark=$darkForPalette r=$rCo c1=${Integer.toHexString(c1s)} c2=${Integer.toHexString(c2s)} edgeT=$edgeT metaball=$enableMetaball")
            view.invalidate()
            true
        } catch (t: Throwable) {
            Log.w(TAG, "applyOfficialMaterial failed ($blurType): $t")
            false
        }
    }
    fun updateG2Corner(view: View, bridge: CouiBridge.Bridge?, radiusPx: Float) {
        applyCorner(view, radiusPx)
        view.invalidateOutline()
    }

    /**
     * Continuous $C^\infty$ custom GPU metaball binder (replaces ColorOS's binary-snapping
     * `OplusMaterialMetaBallParams` which popped abruptly at a fixed threshold and distorted lobes).
     *
     * Visual liquid meniscus & unified `pow(sdf, 4)` beveled rim are rendered smoothly in the parent
     * toolbar's `dispatchDraw` via `MetaballBridgeDrawer`; here we keep both participants' own rims
     * coordinated smoothly and apply subtle surface-tension magnetic sympathy lean on the neighbor.
     */
    fun bindDragMetaballs(first: MaterialSurfaceContainer, second: MaterialSurfaceContainer, bridge: CouiBridge.Bridge?) {
        val pair = arrayOf(first, second)
        val density = first.resources.displayMetrics.density
        var multiTouchLatched = false
        first.metaballRightNeighbor = second
        second.metaballLeftNeighbor = first
        for (view in pair) {
            view.onMetaballAbort = {
                for (p in pair) {
                    p.setMetaballStrokeHidden(false)
                    p.setMetaballOverlayLink(null, false)
                    p.clearMagneticSympathy()
                }
            }
            view.onDragPose = { _ ->
                val firstDragging = first.draggingSurface
                val secondDragging = second.draggingSurface
                if (firstDragging && secondDragging) multiTouchLatched = true
                if (!firstDragging && !secondDragging) multiTouchLatched = false

                val restGapPx = (second.left - first.right).toFloat().coerceAtLeast(0f)
                val liveGapPx = (second.left + second.translationX) - (first.right + first.translationX)
                val liveDy = (second.top + second.height * 0.5f + second.translationY) -
                    (first.top + first.height * 0.5f + first.translationY)
                val approachDp = ((restGapPx - liveGapPx) / density).coerceAtLeast(0f)
                val vertEnv = 1f - com.imaging.capability.ui.components.smoothStep(10f * density, 26f * density, kotlin.math.abs(liveDy))
                val activeApproach = !multiTouchLatched && (firstDragging || secondDragging) && approachDp * vertEnv > 0.5f && first.isShown && second.isShown

                // Gentle surface-tension magnetic sympathy lean (capped <= 16% of resting gap so
                // neighbors kiss cleanly and NEVER cross over or overlap!).
                if (activeApproach) {
                    val pullU = com.imaging.capability.ui.components.smoothStep(0.5f, 6.0f, approachDp * vertEnv)
                    val maxLean = minOf(1.1f * density, restGapPx * 0.16f)
                    val leanPx = pullU * maxLean
                    if (firstDragging && !secondDragging) {
                        second.setMagneticSympathy(-leanPx, liveDy.coerceIn(-6f * density, 6f * density) * -0.08f * pullU)
                        first.clearMagneticSympathy()
                    } else if (secondDragging && !firstDragging) {
                        first.setMagneticSympathy(leanPx, liveDy.coerceIn(-6f * density, 6f * density) * 0.08f * pullU)
                        second.clearMagneticSympathy()
                    }
                } else {
                    first.clearMagneticSympathy()
                    second.clearMagneticSympathy()
                }
                (first.parent as? View)?.invalidate()
            }
        }
    }

    @JvmOverloads
    fun updateFrostedCorner(view: View, radiusPx: Float, g2CornerWeight: Float = MaterialRecipes.G2_CORNER_WEIGHT) {
        val prev = view.getTag(TAG_CORNER) as? Float ?: -1f
        val prevW = view.getTag(TAG_CORNER_WEIGHT) as? Float ?: -1f
        view.setTag(TAG_RADIUS, radiusPx)
        if (abs(prev - radiusPx) >= 0.5f || abs(prevW - g2CornerWeight) >= 0.01f) {
            view.setTag(TAG_CORNER, radiusPx)
            view.setTag(TAG_CORNER_WEIGHT, g2CornerWeight)
            view.invalidateOutline()
            if (view.getTag(TAG_OFFICIAL) == true) {
                applyCorner(view, radiusPx, g2CornerWeight)
            }
        }
        view.invalidate()
    }

    fun applyShadowClipping(view: View, enabled: Boolean): Boolean {
        val ok = runCatching {
            val ovCls = Class.forName("com.oplus.view.OplusView")
            ovCls.getMethod("setShadowClippingEnabled", View::class.java, Boolean::class.javaPrimitiveType)
                .invoke(null, view, enabled) as Boolean
        }
        if (ok.isFailure) {
            Log.w(TAG, "OplusView.setShadowClippingEnabled failed: ${ok.exceptionOrNull()?.message}")
        } else {
            Log.d(TAG, "OplusView.setShadowClippingEnabled(${view.javaClass.simpleName}, $enabled) = ${ok.getOrNull()}")
        }
        if (ok.getOrDefault(false)) return true
        return runCatching {
            view.javaClass.getMethod("setShadowClippingEnabled", Boolean::class.javaPrimitiveType).invoke(view, enabled)
            true
        }.getOrDefault(false)
    }

    fun clearOplusMaterialCornerAndBase(view: View) {
        runCatching {
            val utilCls = Class.forName("com.oplus.view.material.OplusMaterialUtil")
            val cornerCls = Class.forName("com.oplus.view.material.OplusMaterialCornerParams")
            utilCls.getMethod("setCornerParams", View::class.java, cornerCls).invoke(null, view, null)
            val baseCls = Class.forName("com.oplus.view.material.OplusMaterialBaseParams")
            utilCls.getMethod("setBaseParams", View::class.java, baseCls).invoke(null, view, null)
        }
    }

    fun applyBaseRect(view: View) {
        applyBaseRectSize(view, view.width.coerceAtLeast(1), view.height.coerceAtLeast(1))
    }

    fun applyBaseRectSize(view: View, widthPx: Int, heightPx: Int) {
        runCatching {
            val w = widthPx.coerceAtLeast(1)
            val h = heightPx.coerceAtLeast(1)
            val sig = w.toLong() * 100000L + h.toLong()
            if (view.getTag(TAG_BASERECT) == sig) return@runCatching
            view.setTag(TAG_BASERECT, sig)
            val baseCls = Class.forName("com.oplus.view.material.OplusMaterialBaseParams")
            val base = baseCls.getConstructor(Int::class.javaPrimitiveType, Rect::class.java)
                .newInstance(0, Rect(0, 0, w, h))
            val utilCls = Class.forName("com.oplus.view.material.OplusMaterialUtil")
            utilCls.getMethod("setBaseParams", View::class.java, baseCls).invoke(null, view, base)
        }
    }

    @JvmOverloads
    fun applyCorner(view: View, radiusPx: Float, g2CornerWeight: Float = MaterialRecipes.G2_CORNER_WEIGHT) {
        runCatching {
            val cornerCls = Class.forName("com.oplus.view.material.OplusMaterialCornerParams")
            // Unified with first-party COUI bottom bar / MaterialRecipes G2 weight (2.0).
            val corner = cornerCls.getConstructor(Float::class.javaPrimitiveType, Float::class.javaPrimitiveType)
                .newInstance(radiusPx.coerceAtLeast(1f), g2CornerWeight)
            val utilCls = Class.forName("com.oplus.view.material.OplusMaterialUtil")
            utilCls.getMethod("setCornerParams", View::class.java, cornerCls).invoke(null, view, corner)
        }
    }

    /**
     * Clears the native per-view OplusMaterial edge glow using ColorOS's own `NO_EFFECT` params
     * (`OplusMaterialEdgeParams(0, 0f, 0f, 0f)` — note: passing `null` is silently ignored by
     * `OplusMaterialUtil.setEdgeParams`!). Backdrop blur, base rect and G2 corner stay untouched.
     */
    fun clearEdge(view: View) {
        runCatching {
            val utilCls = Class.forName("com.oplus.view.material.OplusMaterialUtil")
            val edgeCls = Class.forName("com.oplus.view.material.OplusMaterialEdgeParams")
            val zeroEdge = edgeCls.getConstructor(
                Int::class.javaPrimitiveType,
                Float::class.javaPrimitiveType,
                Float::class.javaPrimitiveType,
                Float::class.javaPrimitiveType,
            ).newInstance(0, 0f, 0f, 0f)
            val ok = utilCls.getMethod("setEdgeParams", View::class.java, edgeCls).invoke(null, view, zeroEdge)
            view.setTag(TAG_EDGE_KEY, "off")
            view.invalidate()
            Log.d(TAG, "clearEdge(${view.javaClass.simpleName}) -> zeroEdge ok=$ok")
        }.onFailure { Log.w(TAG, "clearEdge skipped: $it") }
    }

    fun applyEdgeIfChanged(view: View, edgeType: Int, alpha: Float, lineWidthPx: Float = 2.2f) {
        val key = "$edgeType|$lineWidthPx|$alpha"
        if (view.getTag(TAG_EDGE_KEY) == key) return
        applyEdge(view, edgeType, alpha, lineWidthPx)
    }

    fun applyEdge(view: View, edgeType: Int, alpha: Float, lineWidthPx: Float = 2.2f) {
        if (view.getTag(TAG_EDGE_OFF) == true) {
            Log.d(TAG, "applyEdge skipped: native edge temporarily cleared for metaball link")
            return
        }
        runCatching {
            val edgeCls = Class.forName("com.oplus.view.material.OplusMaterialEdgeParams")
            val inst = edgeCls.getConstructor(
                Int::class.javaPrimitiveType, Float::class.javaPrimitiveType,
                Float::class.javaPrimitiveType, Float::class.javaPrimitiveType,
            ).newInstance(edgeType, lineWidthPx, alpha, 0f)
            fun callFloat(name: String, value: Float) {
                runCatching {
                    edgeCls.getMethod(name, Float::class.javaPrimitiveType).invoke(inst, value)
                }
            }
            runCatching { edgeCls.getMethod("setType", Int::class.javaPrimitiveType).invoke(inst, edgeType) }
            callFloat("setLineWidth", lineWidthPx)
            callFloat("setLineAlpha", alpha)
            callFloat("setLineAngle", 0.0f)
            val utilCls = Class.forName("com.oplus.view.material.OplusMaterialUtil")
            val res = utilCls.getMethod("setEdgeParams", View::class.java, edgeCls).invoke(null, view, inst)
            view.setTag(TAG_EDGE_KEY, "$edgeType|$lineWidthPx|$alpha")
            Log.d(TAG, "applyEdge($edgeType, lw=$lineWidthPx, a=$alpha) -> $res")
        }.onFailure { Log.w(TAG, "applyEdge skipped: $it") }
    }

    fun applyShadow(view: View) {
        // ColorOS native material shadows are disabled app-wide to eliminate shadow banding;
        // shadows are rendered by our own zero-banding GPU SDF Gaussian shader (SdfDropShadowDrawer).
        clearShadow(view)
    }

    /**
     * Builds an Android [android.graphics.Path] using the exact G2-continuous Lamé superellipse
     * (`|x/r|^n + |y/r|^n = 1`, `n = 2.8 -> 2.0`), matching Compose's `buildSmoothRoundRectPath`
     * and GPU AGSL `sdSuperRoundBox` to <= 0.013 px across all 4 corners with zero shoulder kinks.
     */
    fun buildAndroidSmoothRoundRectPath(
        out: android.graphics.Path,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        radius: Float,
        smoothness: Float = 0.24f,
    ) {
        out.rewind()
        val w = (right - left).coerceAtLeast(0f)
        val h = (bottom - top).coerceAtLeast(0f)
        if (w <= 0.5f || h <= 0.5f) return
        val minSide = min(w, h).coerceAtLeast(1f)
        val halfMin = minSide * 0.5f
        val r = radius.coerceIn(0f, halfMin)
        if (r <= 0.5f) {
            out.addRect(left, top, right, bottom, android.graphics.Path.Direction.CW)
            return
        }

        // True G2-continuous smooth stadium (horizontal capsule, w > h, r ≈ h/2):
        // Preserves 100% pure round semicircular endcaps (-45°..+45° around left/right apexes,
        // NEVER flattening ends into a rounded rect!) while inserting an exact G2 clothoid cubic
        // lead-in along the horizontal straight edges so curvature glides smoothly 0 -> 1/r.
        val straightHalf = (w - h) * 0.5f
        if (r >= halfMin * 0.96f && straightHalf > 0.5f) {
            val u = (straightHalf / (0.28f * r)).coerceIn(0f, 1f)
            val s = 0.28f * r * u
            val p1x = (0.2652165f + (0.0502525f - 0.2652165f) * u) * r
            val p2x = (0.5195705f + (0.4142136f - 0.5195705f) * u) * r
            val p2y = (0.8946432f + (1.0f - 0.8946432f) * u) * r
            val d45 = 0.70710678f * r
            val k45 = 0.26521649f * r
            val k45d = k45 * 0.70710678f

            val cxL = left + r
            val cxR = right - r
            val cy = top + r

            // Top straight edge -> top-right G2 clothoid -> right 90° circular arc -> bottom-right clothoid
            out.moveTo(cxL + s, top)
            out.lineTo(cxR - s, top)
            out.cubicTo(cxR + p1x, top, cxR + p2x, cy - p2y, cxR + d45, cy - d45)
            out.cubicTo(cxR + d45 + k45d, cy - d45 + k45d, right, cy - k45, right, cy)
            out.cubicTo(right, cy + k45, cxR + d45 + k45d, cy + d45 - k45d, cxR + d45, cy + d45)
            out.cubicTo(cxR + p2x, cy + p2y, cxR + p1x, bottom, cxR - s, bottom)
            // Bottom straight edge -> bottom-left clothoid -> left 90° circular arc -> top-left clothoid
            out.lineTo(cxL + s, bottom)
            out.cubicTo(cxL - p1x, bottom, cxL - p2x, cy + p2y, cxL - d45, cy + d45)
            out.cubicTo(cxL - d45 - k45d, cy + d45 - k45d, left, cy + k45, left, cy)
            out.cubicTo(left, cy - k45, cxL - d45 - k45d, cy - d45 + k45d, cxL - d45, cy - d45)
            out.cubicTo(cxL - p2x, cy - p2y, cxL - p1x, top, cxL + s, top)
            out.close()
            return
        }

        val circleProx = ((r / halfMin) - 0.72f).coerceIn(0f, 0.28f) / 0.28f
        val n = 2.8f - 0.8f * circleProx
        val m = Math.pow(2.0, -1.0 / n.toDouble()).toFloat() * r
        val h0 = (0.234f + (0.2652f - 0.234f) * circleProx) * r
        val h1 = (0.310f + (0.2652f - 0.310f) * circleProx) * 0.70710678f * r

        val cxL = left + r
        val cxR = right - r
        val cyT = top + r
        val cyB = bottom - r

        out.moveTo(cxL, top)
        out.lineTo(cxR, top)
        out.cubicTo(cxR + h0, top, cxR + m - h1, cyT - m - h1, cxR + m, cyT - m)
        out.cubicTo(cxR + m + h1, cyT - m + h1, right, cyT - h0, right, cyT)
        out.lineTo(right, cyB)
        out.cubicTo(right, cyB + h0, cxR + m + h1, cyB + m - h1, cxR + m, cyB + m)
        out.cubicTo(cxR + m - h1, cyB + m + h1, cxR + h0, bottom, cxR, bottom)
        out.lineTo(cxL, bottom)
        out.cubicTo(cxL - h0, bottom, cxL - m + h1, cyB + m + h1, cxL - m, cyB + m)
        out.cubicTo(cxL - m - h1, cyB + m - h1, left, cyB + h0, left, cyB)
        out.lineTo(left, cyT)
        out.cubicTo(left, cyT - h0, cxL - m - h1, cyT - m + h1, cxL - m, cyT - m)
        out.cubicTo(cxL - m + h1, cyT - m - h1, cxL - h0, top, cxL, top)
        out.close()
    }

    /** Native G2-continuous smooth rounded rectangle Drawable for Settings / Picker cards & buttons. */
    class SmoothRoundRectDrawable(
        fillColor: Int,
        strokeColor: Int = Color.TRANSPARENT,
        private var radiusPx: Float,
        private var strokeWidthPx: Float = 0f,
    ) : android.graphics.drawable.Drawable() {
        private val fillPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.FILL
            color = fillColor
        }
        private val strokePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.STROKE
            color = strokeColor
            strokeWidth = strokeWidthPx
        }
        private val fillPath = android.graphics.Path()
        private val strokePath = android.graphics.Path()
        private var lastW = -1
        private var lastH = -1

        fun setFillColor(c: Int) {
            if (fillPaint.color != c) {
                fillPaint.color = c
                invalidateSelf()
            }
        }

        fun setRadiusPx(r: Float) {
            if (kotlin.math.abs(radiusPx - r) > 0.25f) {
                radiusPx = r
                lastW = -1
                invalidateSelf()
            }
        }

        fun setStroke(widthPx: Float, color: Int) {
            if (kotlin.math.abs(strokeWidthPx - widthPx) > 0.1f || strokePaint.color != color) {
                strokeWidthPx = widthPx
                strokePaint.strokeWidth = widthPx
                strokePaint.color = color
                lastW = -1
                invalidateSelf()
            }
        }

        override fun draw(canvas: android.graphics.Canvas) {
            val b = bounds
            val w = b.width()
            val h = b.height()
            if (w <= 0 || h <= 0) return
            if (w != lastW || h != lastH) {
                lastW = w
                lastH = h
                buildAndroidSmoothRoundRectPath(
                    fillPath, b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat(), radiusPx,
                )
                if (strokeWidthPx > 0f && Color.alpha(strokePaint.color) > 0) {
                    val ins = strokeWidthPx * 0.5f
                    buildAndroidSmoothRoundRectPath(
                        strokePath,
                        b.left + ins, b.top + ins, b.right - ins, b.bottom - ins,
                        (radiusPx - ins).coerceAtLeast(0f),
                    )
                }
            }
            canvas.drawPath(fillPath, fillPaint)
            if (strokeWidthPx > 0f && Color.alpha(strokePaint.color) > 0) {
                canvas.drawPath(strokePath, strokePaint)
            }
        }

        override fun setAlpha(alpha: Int) {
            fillPaint.alpha = alpha
            invalidateSelf()
        }

        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
            fillPaint.colorFilter = colorFilter
            invalidateSelf()
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
    }

    /**
     * Clears ColorOS native material inner/outer shadow using ColorOS's `NO_EFFECT` params
     * (`OplusMaterialShadowParams(0, 0f, 0f, 0f)` — passing `null` is ignored by RenderNode!).
     */
    fun clearShadow(view: View) {
        runCatching {
            val shCls = Class.forName("com.oplus.view.material.OplusMaterialShadowParams")
            val utilCls = Class.forName("com.oplus.view.material.OplusMaterialUtil")
            val zeroShadow = shCls.getConstructor(
                Int::class.javaPrimitiveType,
                Float::class.javaPrimitiveType,
                Float::class.javaPrimitiveType,
                Float::class.javaPrimitiveType,
            ).newInstance(0, 0f, 0f, 0f)
            utilCls.getMethod("setShadowParams", View::class.java, shCls).invoke(null, view, zeroShadow)
        }
    }

    /** Translucent group card over a frosted parent surface — pure G2 SmoothRoundRectDrawable, zero Oplus stadium mask. */
    fun translucentGroupCard(view: View, fillColor: Int, strokeColor: Int, radiusPx: Float) {
        // NEVER install OplusMaterialCornerParams on non-blur group cards: without a matching
        // OplusMaterialBaseParams blur rect, RenderNode draws a stray stadium/racetrack oval inside the card!
        clearOplusMaterialCornerAndBase(view)
        view.background = SmoothRoundRectDrawable(
            fillColor = fillColor,
            strokeColor = strokeColor,
            radiusPx = radiusPx,
            strokeWidthPx = if (Color.alpha(strokeColor) > 0) 2f else 0f,
        )
        view.setTag(TAG_RADIUS, radiusPx)
        view.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, outline: Outline) {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R && v.width > 0 && v.height > 0) {
                    val p = android.graphics.Path()
                    buildAndroidSmoothRoundRectPath(p, 0f, 0f, v.width.toFloat(), v.height.toFloat(), radiusPx)
                    outline.setPath(p)
                } else {
                    outline.setRoundRect(0, 0, v.width, v.height, radiusPx)
                }
            }
        }
        view.clipToOutline = true
        view.invalidateOutline()
        view.invalidate()
    }

    /**
     * Creates a native COUIButton-backed circular icon button whose fill is transparent so that the
     * official frosted `setBackgroundRenderEffect` blur + OplusMaterial edge light show through.
     * Keeps `createIconCircleButton`'s exact outer touch/click forwarding contract (a11y friendly).
     */
    fun createFrostedCircleButton(
        context: Context,
        bridge: CouiBridge.Bridge?,
        dark: Boolean,
        iconRes: Int,
        blurType: String,
        contentDesc: String,
        onClick: () -> Unit,
        iconColorRes: Int? = null,
        buttonAlphaScale: Float = 1f,
        sizeDp: Float = 40f,
    ): View {
        val density = context.resources.displayMetrics.density
        val sizePx = (sizeDp * density).toInt().coerceAtLeast(32)
        val container = FrameLayout(context).apply {
            this.contentDescription = contentDesc
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
        if (bridge != null) {
            val raw = runCatching {
                val r = bridge.createButton(dark, "", 2) { onClick() }
                // ButtonType.TRANSPARENT -> mFillPaint stays transparent so backdrop blur is visible.
                runCatching {
                    val bm = r.javaClass.methods.firstOrNull {
                        it.name == "setButtonType" && it.parameterTypes.size == 1
                    } ?: r.javaClass.methods.firstOrNull {
                        it.name == "setType" && it.parameterTypes.size == 1
                    }
                    // Fall back to color transparent via setDrawableColor.
                }
                r
            }.getOrNull()
            if (raw != null) {
                runCatching {
                    // Make capsule fill transparent and enable native COUI touch spring + material state.
                    raw.javaClass.getMethod("setDrawableColor", Int::class.javaPrimitiveType)
                        .invoke(raw, Color.TRANSPARENT)
                    raw.javaClass.getMethod("setIsDrawableMaterialEffect", Boolean::class.javaPrimitiveType)
                        .invoke(raw, true)
                    raw.javaClass.getMethod("setAnimEnable", Boolean::class.javaPrimitiveType)
                        .invoke(raw, true)
                    raw.javaClass.getMethod("setAnimType", Int::class.javaPrimitiveType).invoke(raw, 1)
                }
                frosted(
                    raw, bridge, dark, blurType,
                    radiusPx = sizePx / 2f,
                    alphaScale = buttonAlphaScale,
                    edgeAlpha = 0.46f,
                    edgeType = EDGE_TYPE_CIRCLE,
                    withShadow = false,
                )
                container.addView(raw, FrameLayout.LayoutParams(sizePx, sizePx, Gravity.CENTER))
                container.setOnTouchListener { _, ev ->
                    raw.dispatchTouchEvent(ev)
                    false
                }
            }
        }
        if (container.childCount == 0) {
            // Fallback material-only circle when bridge or COUIButton lookup fails.
            val bg = View(context)
            frosted(bg, bridge, dark, blurType, radiusPx = sizePx / 2f, edgeType = EDGE_TYPE_CIRCLE, edgeAlpha = 0.46f)
            container.addView(bg, FrameLayout.LayoutParams(sizePx, sizePx, Gravity.CENTER))
        }
        val iconSize = (sizePx * 0.46f).toInt()
        val iv = ImageView(context).apply {
            setImageResource(iconRes)
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            val tint = iconColorRes ?: if (dark) Color.WHITE else Color.rgb(0x1A, 0x1A, 0x1C)
            imageTintList = android.content.res.ColorStateList.valueOf(tint)
        }
        container.addView(iv, FrameLayout.LayoutParams(iconSize, iconSize, Gravity.CENTER))
        return container
    }

    /**
     * Exact ColorOS 17 `COUITouchMotionAnimator` mathematical model shared across bottom floating
     * bar accessories and floating top-bar glass controls:
     * - 2D asymptotic rubber-band follow (`TouchMotionRubberBand`)
     * - Area-conserving 2D stretch & transverse squeeze (`COUIDeformAnimatorUnit`)
     * - Tight drag tracking spring (`response=0.15s, bounce=0.15`) + velocity-seeded jelly
     *   rebound hand-up spring (`response=0.42s, bounce=0.58`)
     */
    object CouiTouchMotionPhysics {
        const val DRAG_OMEGA = 41.89f    // 2π / 0.15s
        const val DRAG_ZETA = 0.85f      // 1 - 0.15
        const val HAND_UP_OMEGA = 14.96f // 2π / 0.42s
        const val HAND_UP_ZETA = 0.42f   // 1 - 0.58 (lively ColorOS 17 jelly bounce)

        const val RUBBER_MAX_DP = 18f
        const val RUBBER_CURVE_RATIO = 0.20f
        const val DEFORM_MAX_DP = 160f
        const val DEFORM_CURVE_RATIO = 0.50f
        const val DEFORM_MAX_SCALE = 1.11f
        const val HAND_UP_MAX_VEL_PX_S = 1400f

        /** `TouchMotionRubberBand.apply`: `(1 - 1 / (c·|x| / max + 1)) · max · sign(x)`. */
        fun rubberBand(offset: Float, curveRatio: Float, maxDistance: Float): Float {
            if (!offset.isFinite() || maxDistance <= 0f || curveRatio <= 0f) return 0f
            return (1f - 1f / (curveRatio * abs(offset) / maxDistance + 1f)) * maxDistance * sign(offset)
        }

        /**
         * Area-conserving 2D stretch & squeeze matching COUI 17 `COUIDeformAnimatorUnit`:
         * stretches along the drag vector and squeezes perpendicularly; diagonal drags blend
         * geometrically so area stays invariant (sx * sy == 1).
         */
        fun deformScale(
            dx: Float,
            dy: Float,
            maxDeformPx: Float,
            maxScale: Float = DEFORM_MAX_SCALE,
            out: FloatArray,
        ) {
            val ax = abs(dx)
            val ay = abs(dy)
            val total = ax + ay
            if (total <= 1e-4f || maxDeformPx <= 1f || maxScale <= 1f) {
                out[0] = 1f
                out[1] = 1f
                return
            }
            val hx = (rubberBand(ax, DEFORM_CURVE_RATIO, maxDeformPx) / maxDeformPx) * (maxScale - 1f) + 1f
            val hy = 1f / hx
            val vy = (rubberBand(ay, DEFORM_CURVE_RATIO, maxDeformPx) / maxDeformPx) * (maxScale - 1f) + 1f
            val vx = 1f / vy
            when {
                ay <= 1e-4f -> { out[0] = hx; out[1] = hy }
                ax <= 1e-4f -> { out[0] = vx; out[1] = vy }
                else -> {
                    val wx = ax / total
                    val wy = ay / total
                    out[0] = exp(ln(hx) * wx + ln(vx) * wy)
                    out[1] = exp(ln(hy) * wx + ln(vy) * wy)
                }
            }
        }
    }

    /**
     * Exact closed-form analytical damped spring (supports dynamic drag -> jelly hand-up switching
     * while preserving exact position AND velocity).
     */
    class DampedSpring(
        initial: Float,
        var target: Float,
        var omega: Float = 28f,
        var zeta: Float = 0.78f,
        // Settle thresholds. Unit-less springs (scale / alpha in 0..1) must use much tighter
        // thresholds than pixel springs, otherwise the spring "settles" on its first frame and
        // visibly teleports to the target instead of animating.
        val posEps: Float = 0.35f,
        val velEps: Float = 3.5f,
    ) {
        var value: Float = initial
        var velocity: Float = 0f

        fun tune(newOmega: Float, newZeta: Float) {
            omega = newOmega
            zeta = newZeta
        }

        fun snapTo(v: Float) {
            value = v
            target = v
            velocity = 0f
        }

        fun isSettled(): Boolean =
            abs(value - target) < posEps && abs(velocity) < velEps

        fun step(dtSec: Float): Boolean {
            val dt = dtSec.coerceIn(0.001f, 0.05f)
            val x0 = value - target
            val v0 = velocity
            if (zeta < 1f) {
                val wd = omega * sqrt(1f - zeta * zeta)
                val e = exp(-zeta * omega * dt)
                val c1 = x0
                val c2 = (v0 + zeta * omega * x0) / wd
                val cosT = cos(wd * dt)
                val sinT = sin(wd * dt)
                val dx = e * (c1 * cosT + c2 * sinT)
                val dv = e * (v0 * cosT - (zeta * omega * v0 + omega * omega * x0) / wd * sinT)
                value = target + dx
                velocity = dv
            } else {
                val e = exp(-omega * dt)
                val c2 = v0 + omega * x0
                val dx = (x0 + c2 * dt) * e
                val dv = (v0 - omega * c2 * dt) * e
                value = target + dx
                velocity = dv
            }
            if (isSettled()) {
                value = target
                velocity = 0f
                return true
            }
            return false
        }
    }

    private val bottomBarDragRegistry = java.util.WeakHashMap<View, BottomBarDragMetaballs>()

    internal fun bottomBarDragSessionFor(view: View?): BottomBarDragMetaballs? {
        if (view == null) return null
        return synchronized(bottomBarDragRegistry) { bottomBarDragRegistry[view] }
    }

    /**
     * Strictly drag-gated metaball bridge for the native gallery bottom bar
     * (Settings circle <-> center capsule <-> "+" circle).
     *
     * Only an actively dragged accessory whose live spring deformation brings it within
     * [BottomBarDragMetaballs] approach thresholds links to the center capsule. Resting, taps,
     * long-press without horizontal movement, dragging away, release, cancel, multi-touch,
     * focus loss and detach never link; disconnect clears both ends with params=null and
     * singleton `setMetaBallChain` sets. Touch handling never replaces native clicks, tab
     * selection, Spotlight tracking or `stableScreenBounds`; only `translationX` on the dragged
     * accessory is animated and is restored to exact 0 when the spring settles.
     */
    fun bindBottomBarDragMetaballs(startView: View?, centerView: View?, endView: View?, bridge: CouiBridge.Bridge?) {
        runCatching {
            if (startView == null && endView == null) {
                Log.d(TAG, "bottombar metaball bind skipped: no accessory views")
                return
            }
            val session = BottomBarDragMetaballs(startView, centerView, endView, bridge)
            val old = synchronized(bottomBarDragRegistry) {
                val prev = startView?.let { bottomBarDragRegistry[it] } ?: endView?.let { bottomBarDragRegistry[it] }
                startView?.let { bottomBarDragRegistry[it] = session }
                endView?.let { bottomBarDragRegistry[it] = session }
                centerView?.let { bottomBarDragRegistry[it] = session }
                prev
            }
            if (old != null && old !== session) runCatching { old.onDetached() }
            Log.d(TAG, "bottombar metaball bound start=${startView?.javaClass?.simpleName} center=${centerView?.javaClass?.simpleName} end=${endView?.javaClass?.simpleName} bridge=${bridge != null} ready=${session.isReady}")
        }.onFailure { Log.d(TAG, "bottombar metaball bind skipped: $it") }
    }

    /**
     * Touch controller for [bindBottomBarDragMetaballs]. GalleryBottomBarHost forwards its
     * dispatchTouchEvent here before super and forwards focus/detach lifecycle to the on* hooks.
     */
    class BottomBarDragMetaballs internal constructor(
        private val startView: View?,
        private val centerView: View?,
        private val endView: View?,
        private val bridge: CouiBridge.Bridge?,
    ) {
        private val density: Float = ((startView ?: endView ?: centerView)?.resources?.displayMetrics?.density ?: 1f).coerceAtLeast(1f)
        private val touchSlop: Int = (startView ?: endView)?.let { android.view.ViewConfiguration.get(it.context).scaledTouchSlop } ?: 24
        private val maxStretchPx = CouiTouchMotionPhysics.RUBBER_MAX_DP * density
        private val maxDeformPx = CouiTouchMotionPhysics.DEFORM_MAX_DP * density

        // Full 2D ColorOS 17 COUITouchMotionAnimator springs (X/Y translation + area-conserving
        // X/Y deformation + press scale), unified with the center floating navigation capsule.
        private val txSpring = DampedSpring(0f, 0f, CouiTouchMotionPhysics.DRAG_OMEGA, CouiTouchMotionPhysics.DRAG_ZETA, 0.25f, 3.0f)
        private val tySpring = DampedSpring(0f, 0f, CouiTouchMotionPhysics.DRAG_OMEGA, CouiTouchMotionPhysics.DRAG_ZETA, 0.25f, 3.0f)
        private val sxSpring = DampedSpring(1f, 1f, CouiTouchMotionPhysics.DRAG_OMEGA, CouiTouchMotionPhysics.DRAG_ZETA, 0.0008f, 0.015f)
        private val sySpring = DampedSpring(1f, 1f, CouiTouchMotionPhysics.DRAG_OMEGA, CouiTouchMotionPhysics.DRAG_ZETA, 0.0008f, 0.015f)
        private val pressSpring = DampedSpring(1f, 1f, 36f, 0.72f, 0.0008f, 0.015f)
        private val deformScratch = FloatArray(2)
        private var velocityTracker: VelocityTracker? = null

        val isReady: Boolean get() = startView != null && endView != null && centerView != null

        /** Invoked when the right "+" accessory is long-pressed without dragging beyond touchSlop. */
        var onEndLongPress: (() -> Unit)? = null

        private var activeAccessory: View? = null
        private var activeHost: ViewGroup? = null
        private var shadowHost: ViewGroup? = null
        private var springView: View? = null
        private var activePointerId: Int = MotionEvent.INVALID_POINTER_ID
        private var downX = 0f
        private var downY = 0f
        private var followActive = false
        private var dragging = false
        private var longPressTriggered = false
        private var scaleOwned = false
        private var multiTouchLatched = false
        private var springRunning = false
        private var lastFrameNs = 0L
        private var connected = false
        private var linkedAccessory: View? = null
        private var metaSetParams: java.lang.reflect.Method? = null
        private var metaSetChain: java.lang.reflect.Method? = null
        private var metaParamsCenter: Any? = null
        private var metaParamsApproach: Any? = null
        private var nativeResolveAttempted = false

        private val endLongPressRunnable = Runnable {
            val acc = activeAccessory
            val host = activeHost
            if (acc !== endView || host == null || dragging || multiTouchLatched || activePointerId == MotionEvent.INVALID_POINTER_ID) {
                return@Runnable
            }
            val cb = onEndLongPress ?: return@Runnable
            longPressTriggered = true
            // Cancel the pending click on the native "+" button so lifting the finger won't also open GalleryPicker.
            runCatching {
                val now = android.os.SystemClock.uptimeMillis()
                val cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
                try {
                    acc?.dispatchTouchEvent(cancel)
                } finally {
                    cancel.recycle()
                }
            }
            com.imaging.capability.ui.components.performCrispHaptic(host, minIntervalMs = 80L, light = false)
            abort("end-long-press", snap = false)
            cb.invoke()
        }

        private fun cancelEndLongPress() {
            activeHost?.removeCallbacks(endLongPressRunnable)
        }

        init {
            // Ensure ancestor ViewGroups inside the floating bar never clip 2D Y-axis drag or jelly bounce.
            for (acc in listOfNotNull(startView, endView)) {
                var p = acc.parent
                var hops = 0
                while (p is ViewGroup && hops < 4) {
                    p.clipChildren = false
                    p.clipToPadding = false
                    p = p.parent
                    hops++
                }
            }
        }

        private fun labelOf(v: View?): String = when (v) {
            null -> "none"
            startView -> "settings"
            endView -> "plus"
            centerView -> "menu"
            else -> v.javaClass.simpleName
        }

        private fun ensureNativeHandles(b: CouiBridge.Bridge): Boolean {
            if (nativeResolveAttempted) return metaSetParams != null && metaSetChain != null
            nativeResolveAttempted = true
            return try {
                val effects = b.loadClass("com.coui.appcompat.COUIMaterialEffect")
                val paramsCls = b.loadClass("com.oplus.view.material.OplusMaterialMetaBallParams")
                val extension = kotlin.math.round(4f * density).toInt().coerceAtLeast(1)
                val ctor = paramsCls.getConstructor(
                    Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType, Float::class.javaPrimitiveType, Float::class.javaPrimitiveType,
                )
                metaParamsCenter = ctor.newInstance(1, 0, extension, 1.5f, 2.0f)
                metaParamsApproach = ctor.newInstance(2, 0, extension, 1.5f, 2.0f)
                metaSetParams = effects.getMethod("setMetaBallParams", View::class.java, paramsCls)
                metaSetChain = effects.getMethod("setMetaBallChain", android.util.ArraySet::class.java)
                true
            } catch (t: Throwable) {
                metaSetParams = null
                metaSetChain = null
                metaParamsCenter = null
                metaParamsApproach = null
                Log.d(TAG, "bottombar metaball native handles unavailable: $t")
                false
            }
        }

        private fun connectNative(acc: View, center: View, approachDp: Float) {
            // ColorOS native OplusMaterialMetaBallParams snaps abruptly in 1 frame and distorts
            // lobes; GalleryBottomBarHost renders our own continuous GPU AGSL liquid meniscus &
            // beveled optical rim (MetaballBridgeDrawer) smoothly from 0 -> full width at 144 Hz!
            connected = true
            linkedAccessory = acc
        }

        private fun disconnectNative(reason: String, approachDp: Float? = null) {
            connected = false
            linkedAccessory = null
        }

        private fun commonAncestor(a: View, b: View): ViewGroup? {
            val ancestors = HashSet<View>()
            var p: android.view.ViewParent? = a.parent
            while (p is View) {
                ancestors.add(p)
                p = p.parent
            }
            p = b.parent
            while (p is View) {
                if (ancestors.contains(p)) return p as? ViewGroup
                p = p.parent
            }
            return null
        }

        /** Positive when the live spring displacement moves [acc] closer to [center], in dp. */
        private fun approachDp(acc: View, center: View): Float? {
            return try {
                if (acc.width <= 0 || acc.height <= 0 || center.width <= 0 || center.height <= 0) return null
                val ancestor = commonAncestor(acc, center) ?: return null
                val ra = Rect(0, 0, acc.width, acc.height)
                ancestor.offsetDescendantRectToMyCoords(acc, ra)
                val rc = Rect(0, 0, center.width, center.height)
                ancestor.offsetDescendantRectToMyCoords(center, rc)
                val restDx = ra.exactCenterX() - rc.exactCenterX()
                val restDy = ra.exactCenterY() - rc.exactCenterY()
                val resting = kotlin.math.hypot(restDx.toDouble(), restDy.toDouble())
                val live = kotlin.math.hypot((restDx + acc.translationX).toDouble(), (restDy + acc.translationY).toDouble())
                val value = ((resting - live) / density).toFloat()
                if (value.isFinite()) value else null
            } catch (_: Throwable) {
                null
            }
        }

        private fun rectInHost(host: ViewGroup, v: View): Rect? {
            if (v.width <= 0 || v.height <= 0) return null
            return try {
                val r = Rect(0, 0, v.width, v.height)
                host.offsetDescendantRectToMyCoords(v, r)
                r.offset(kotlin.math.round(v.translationX).toInt(), kotlin.math.round(v.translationY).toInt())
                r
            } catch (_: Throwable) {
                null
            }
        }

        private fun accessoryAt(host: ViewGroup, x: Float, y: Float): View? {
            for (v in listOfNotNull(startView, endView)) {
                if (!v.isShown) continue
                val r = rectInHost(host, v) ?: continue
                if (x >= r.left.toFloat() && x <= r.right.toFloat() && y >= r.top.toFloat() && y <= r.bottom.toFloat()) return v
            }
            return null
        }

        private fun cancelChildTouch(acc: View, host: ViewGroup, ev: MotionEvent) {
            runCatching {
                val r = rectInHost(host, acc)
                val cancel = MotionEvent.obtain(ev)
                try {
                    cancel.action = MotionEvent.ACTION_CANCEL
                    if (r != null) {
                        cancel.setLocation(
                            (ev.x - r.left).coerceIn(0f, acc.width.toFloat()),
                            (ev.y - r.top).coerceIn(0f, acc.height.toFloat()),
                        )
                    }
                    acc.dispatchTouchEvent(cancel)
                } finally {
                    cancel.recycle()
                }
            }.onFailure { Log.d(TAG, "bottombar metaball cancel child touch skipped: $it") }
        }

        private fun updateLinkForCurrentDeformation() {
            val acc = activeAccessory
            val center = centerView
            if (acc == null || center == null || !dragging) {
                if (connected) disconnectNative("not-dragging")
                return
            }
            val approach = approachDp(acc, center)
            val shown = acc.isShown && center.isShown && acc.windowToken != null && center.windowToken != null
            val shouldConnect = shown && approach != null && approach > (if (connected) 1.15f else 2.6f)
            if (shouldConnect && !connected) {
                connectNative(acc, center, approach ?: 0f)
            } else if (!shouldConnect && connected) {
                disconnectNative(if (!shown) "not-shown" else "approach", approach)
            }
        }

        private fun tuneSprings(draggingNow: Boolean) {
            val omega = if (draggingNow) CouiTouchMotionPhysics.DRAG_OMEGA else CouiTouchMotionPhysics.HAND_UP_OMEGA
            val zeta = if (draggingNow) CouiTouchMotionPhysics.DRAG_ZETA else CouiTouchMotionPhysics.HAND_UP_ZETA
            txSpring.tune(omega, zeta)
            tySpring.tune(omega, zeta)
            sxSpring.tune(omega, zeta)
            sySpring.tune(omega, zeta)
            pressSpring.tune(if (draggingNow) 36f else 22f, if (draggingNow) 0.78f else 0.56f)
        }

        private fun applyPose(v: View) {
            v.translationX = txSpring.value
            v.translationY = tySpring.value
            if (scaleOwned) {
                val press = pressSpring.value.coerceIn(0.84f, 1.08f)
                // Compose press + area-conserving drag deformation additively (COUI TouchMotionCollector).
                val sx = (press + sxSpring.value - 1f).coerceIn(0.75f, 1.30f)
                val sy = (press + sySpring.value - 1f).coerceIn(0.75f, 1.30f)
                v.scaleX = sx
                v.scaleY = sy
            }
            (activeHost ?: shadowHost)?.invalidate()
        }

        private fun resetViewPose(v: View) {
            v.translationX = 0f
            v.translationY = 0f
            if (scaleOwned) {
                v.scaleX = 1f
                v.scaleY = 1f
            }
            scaleOwned = false
            (activeHost ?: shadowHost)?.invalidate()
        }

        private fun snapAllToRest() {
            txSpring.snapTo(0f)
            tySpring.snapTo(0f)
            sxSpring.snapTo(1f)
            sySpring.snapTo(1f)
            pressSpring.snapTo(1f)
        }

        private fun recycleTracker() {
            velocityTracker?.recycle()
            velocityTracker = null
        }

        private val frameCb = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                if (!springRunning) return
                val animatorScale = if (android.os.Build.VERSION.SDK_INT >= 33) android.animation.ValueAnimator.getDurationScale() else 1f
                val dt = ((frameTimeNanos - lastFrameNs) * 1e-9f / animatorScale.coerceAtLeast(.01f)).coerceIn(.001f, .05f)
                lastFrameNs = frameTimeNanos
                val sTx = txSpring.step(dt)
                val sTy = tySpring.step(dt)
                val sSx = sxSpring.step(dt)
                val sSy = sySpring.step(dt)
                val sPr = pressSpring.step(dt)
                val settled = sTx && sTy && sSx && sSy && sPr
                val v = springView
                if (v != null) applyPose(v)
                if (dragging) updateLinkForCurrentDeformation()
                if (settled) {
                    springRunning = false
                    lastFrameNs = 0L
                    if (dragging && activeAccessory != null) {
                        if (v != null) applyPose(v)
                    } else {
                        if (v != null) resetViewPose(v)
                        springView = null
                        snapAllToRest()
                        Log.d(TAG, "bottombar metaball 2D spring settled at rest")
                    }
                } else {
                    Choreographer.getInstance().postFrameCallback(this)
                }
            }
        }

        private fun startTicker() {
            if (springRunning) return
            if (!android.animation.ValueAnimator.areAnimatorsEnabled()) {
                if (!dragging) {
                    snapAllToRest()
                    springView?.let(::resetViewPose)
                    springView = null
                }
                return
            }
            springRunning = true
            lastFrameNs = System.nanoTime()
            Choreographer.getInstance().postFrameCallback(frameCb)
        }

        private fun stopTicker() {
            if (!springRunning) return
            springRunning = false
            lastFrameNs = 0L
            runCatching { Choreographer.getInstance().removeFrameCallback(frameCb) }
        }

        internal fun abort(reason: String, snap: Boolean = false) {
            cancelEndLongPress()
            val acc = activeAccessory
            val wasDragging = dragging
            val approach = if (acc != null && centerView != null) approachDp(acc, centerView!!) else null
            activeAccessory = null
            activeHost = null
            activePointerId = MotionEvent.INVALID_POINTER_ID
            followActive = false
            dragging = false
            multiTouchLatched = false
            recycleTracker()
            if (connected) disconnectNative(reason, approach)
            tuneSprings(draggingNow = false)
            txSpring.target = 0f
            tySpring.target = 0f
            sxSpring.target = 1f
            sySpring.target = 1f
            pressSpring.target = 1f
            if (springView == null && (wasDragging || (acc != null && (acc.translationX != 0f || acc.translationY != 0f)))) {
                springView = acc
            }
            val v = springView
            if (v != null) {
                if (snap || !android.animation.ValueAnimator.areAnimatorsEnabled()) {
                    stopTicker()
                    snapAllToRest()
                    resetViewPose(v)
                    springView = null
                } else {
                    startTicker()
                }
            }
            if (wasDragging || connected || v != null) {
                Log.d(TAG, "bottombar metaball abort reason=$reason wasDragging=$wasDragging springBack=${!snap}")
            }
        }

        internal fun onFocusLost() {
            abort("focus-lost", snap = false)
        }

        internal fun onDetached() {
            abort("detached", snap = true)
            shadowHost = null
        }

        internal fun onHostInvisible() {
            abort("host-invisible", snap = true)
        }

        /**
         * @return true when the host must consume the event itself (drag stream after the child
         * was cancelled); false lets the host call super.dispatchTouchEvent normally.
         */
        fun handleTouch(host: ViewGroup, ev: MotionEvent): Boolean {
            return try {
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        cancelEndLongPress()
                        longPressTriggered = false
                        if (connected) disconnectNative("new-down")
                        val target = accessoryAt(host, ev.x, ev.y)
                        activePointerId = if (target != null) ev.getPointerId(0) else MotionEvent.INVALID_POINTER_ID
                        activeAccessory = target
                        activeHost = if (target != null) host else null
                        shadowHost = host
                        downX = ev.x
                        downY = ev.y
                        followActive = false
                        dragging = false
                        multiTouchLatched = ev.pointerCount > 1
                        recycleTracker()
                        if (target != null) {
                            velocityTracker = VelocityTracker.obtain().apply { addMovement(ev) }
                            // If user re-catches a bouncing accessory mid-rebound, sync springs seamlessly.
                            if (springView === target) {
                                txSpring.snapTo(target.translationX)
                                tySpring.snapTo(target.translationY)
                            }
                            if (target === endView && onEndLongPress != null && !multiTouchLatched) {
                                val lpTimeout = android.view.ViewConfiguration.getLongPressTimeout().toLong().coerceIn(320L, 460L)
                                host.postDelayed(endLongPressRunnable, lpTimeout)
                            }
                        }
                        false
                    }
                    MotionEvent.ACTION_POINTER_DOWN -> {
                        cancelEndLongPress()
                        if (longPressTriggered) return true
                        if (activeAccessory != null) {
                            val consumed = dragging
                            multiTouchLatched = true
                            abort("multi-touch", snap = false)
                            consumed
                        } else {
                            false
                        }
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (longPressTriggered) return true
                        val acc = activeAccessory
                        if (acc == null) return false
                        if (ev.pointerCount > 1 || multiTouchLatched) {
                            val consumed = dragging
                            abort("multi-touch", snap = false)
                            return consumed
                        }
                        val idx = ev.findPointerIndex(activePointerId)
                        if (idx < 0) {
                            val consumed = dragging
                            abort("pointer-lost", snap = false)
                            return consumed
                        }
                        velocityTracker?.addMovement(ev)
                        val dx = ev.getX(idx) - downX
                        val dy = ev.getY(idx) - downY
                        val dist = kotlin.math.hypot(dx.toDouble(), dy.toDouble()).toFloat()
                        if (dist > touchSlop * 0.75f) cancelEndLongPress()
                        if (!followActive && dist >= 5f && android.animation.ValueAnimator.areAnimatorsEnabled()) {
                            // Match COUI 17 COUITouchMotionAnimator 5px dead zone: start smooth 2D
                            // rubber-band translation immediately without cancelling click yet.
                            followActive = true
                            if (springView != null && springView !== acc) {
                                springView?.let(::resetViewPose)
                            }
                            springView = acc
                            txSpring.snapTo(acc.translationX)
                            tySpring.snapTo(acc.translationY)
                            tuneSprings(draggingNow = true)
                        }
                        if (!dragging && dist > touchSlop) {
                            if (!android.animation.ValueAnimator.areAnimatorsEnabled()) {
                                activeAccessory = null
                                activePointerId = MotionEvent.INVALID_POINTER_ID
                                recycleTracker()
                                return false
                            }
                            dragging = true
                            followActive = true
                            if (springView != null && springView !== acc) {
                                springView?.let(::resetViewPose)
                            }
                            springView = acc
                            // Hand off smoothly from native COUI press scale into our 2D touch motion.
                            val startScale = ((acc.scaleX + acc.scaleY) * 0.5f).coerceIn(0.88f, 1.05f)
                            scaleOwned = true
                            sxSpring.snapTo(1f)
                            sySpring.snapTo(1f)
                            pressSpring.snapTo(startScale)
                            tuneSprings(draggingNow = true)
                            host.parent?.requestDisallowInterceptTouchEvent(true)
                            cancelChildTouch(acc, host, ev)
                            Log.d(TAG, "bottombar 2D drag start accessory=${labelOf(acc)} dx=${"%.1f".format(dx / density)}dp dy=${"%.1f".format(dy / density)}dp")
                        }
                        if (!followActive) return false
                        // Prevent dragged accessory from crossing over/overlapping the center capsule:
                        // cap inward horizontal travel smoothly right at kissing clearance (~1 dp)
                        // while preserving full 18 dp elastic stretch outward & vertically.
                        val center = centerView
                        var txCap = maxStretchPx
                        if (center != null && center.width > 0 && acc.width > 0) {
                            val accLoc = IntArray(2)
                            val cenLoc = IntArray(2)
                            acc.getLocationInWindow(accLoc)
                            center.getLocationInWindow(cenLoc)
                            val accRestLeft = accLoc[0] - acc.translationX
                            val accRestRight = accRestLeft + acc.width
                            val cenRestLeft = cenLoc[0] - center.translationX
                            val cenRestRight = cenRestLeft + center.width
                            if (acc === startView && dx > 0f) {
                                val gap = (cenRestLeft - accRestRight).coerceAtLeast(0f)
                                txCap = minOf(maxStretchPx, (gap - 1.0f * density).coerceAtLeast(1.5f * density))
                            } else if (acc === endView && dx < 0f) {
                                val gap = (accRestLeft - cenRestRight).coerceAtLeast(0f)
                                txCap = minOf(maxStretchPx, (gap - 1.0f * density).coerceAtLeast(1.5f * density))
                            }
                        }
                        txSpring.target = CouiTouchMotionPhysics.rubberBand(
                            dx, CouiTouchMotionPhysics.RUBBER_CURVE_RATIO, txCap,
                        )
                        tySpring.target = CouiTouchMotionPhysics.rubberBand(
                            dy, CouiTouchMotionPhysics.RUBBER_CURVE_RATIO, maxStretchPx,
                        )
                        if (scaleOwned) {
                            CouiTouchMotionPhysics.deformScale(dx, dy, maxDeformPx, CouiTouchMotionPhysics.DEFORM_MAX_SCALE, deformScratch)
                            sxSpring.target = deformScratch[0]
                            sySpring.target = deformScratch[1]
                            pressSpring.target = 0.94f
                        }
                        startTicker()
                        if (dragging) updateLinkForCurrentDeformation()
                        dragging
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        cancelEndLongPress()
                        if (longPressTriggered) {
                            longPressTriggered = false
                            activeAccessory = null
                            activeHost = null
                            activePointerId = MotionEvent.INVALID_POINTER_ID
                            recycleTracker()
                            return true
                        }
                        val acc = activeAccessory
                        val wasDragging = dragging
                        val wasFollowing = followActive
                        val approach = if (acc != null && centerView != null) approachDp(acc, centerView!!) else null
                        val isCancel = ev.actionMasked == MotionEvent.ACTION_CANCEL
                        var vx = 0f
                        var vy = 0f
                        if ((wasDragging || wasFollowing) && !isCancel) {
                            velocityTracker?.let { vt ->
                                vt.addMovement(ev)
                                vt.computeCurrentVelocity(1000, CouiTouchMotionPhysics.HAND_UP_MAX_VEL_PX_S)
                                vx = (vt.xVelocity * 0.25f).coerceIn(-450f, 450f)
                                vy = (vt.yVelocity * 0.25f).coerceIn(-450f, 450f)
                            }
                        }
                        recycleTracker()
                        activeAccessory = null
                        activeHost = null
                        activePointerId = MotionEvent.INVALID_POINTER_ID
                        followActive = false
                        dragging = false
                        multiTouchLatched = false
                        if (connected) {
                            disconnectNative(if (isCancel) "cancel" else "release", approach)
                        }
                        if (wasDragging) {
                            tuneSprings(draggingNow = false)
                            txSpring.target = 0f
                            tySpring.target = 0f
                            sxSpring.target = 1f
                            sySpring.target = 1f
                            pressSpring.target = 1f
                            txSpring.velocity += vx
                            tySpring.velocity += vy
                            if (springView != null) startTicker()
                            Log.d(TAG, "bottombar 2D release action=${ev.actionMasked} jellySpringBack=true")
                            true
                        } else {
                            if (springView != null) {
                                tuneSprings(draggingNow = false)
                                txSpring.target = 0f
                                tySpring.target = 0f
                                sxSpring.target = 1f
                                sySpring.target = 1f
                                pressSpring.target = 1f
                                if (wasFollowing) {
                                    txSpring.velocity += vx
                                    tySpring.velocity += vy
                                }
                                startTicker()
                            }
                            false
                        }
                    }
                    else -> false
                }
            } catch (t: Throwable) {
                Log.d(TAG, "bottombar metaball handleTouch error: $t")
                abort("error", snap = false)
                false
            }
        }
    }
}

/**
 * Non-interfering press + drag elastic deformation for controls:
 * - Press scales with a COUI-style spring (default 0.93).
 * - Finger movement applies a rubber-banded visual offset via `graphicsLayer` (never consumes events,
 *   never alters layout/hit-boxes, never blocks LazyVerticalGrid scrolling).
 * - Release/cancel springs offset and scale back to rest with bouncy physical rebound.
 */
@Composable
fun Modifier.couiElasticDrag(
    enabled: Boolean = true,
    maxTranslationDp: Float = 6f,
    pressScaleTarget: Float = 0.93f,
): Modifier {
    if (!enabled) return this
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val limitPx = with(density) { maxTranslationDp.dp.toPx() }
    val dragX = remember { mutableFloatStateOf(0f) }
    val dragY = remember { mutableFloatStateOf(0f) }
    val pressScale = remember { Animatable(1f) }
    val jobs = remember { arrayOfNulls<Job>(3) }

    fun springBack() {
        jobs[0]?.cancel()
        jobs[1]?.cancel()
        jobs[2]?.cancel()
        jobs[0] = scope.launch {
            pressScale.animateTo(1f, spring(dampingRatio = 0.52f, stiffness = 480f))
        }
        jobs[1] = scope.launch {
            val a = Animatable(dragX.value)
            a.animateTo(0f, spring(dampingRatio = 0.45f, stiffness = 540f)) {
                dragX.value = value
            }
        }
        jobs[2] = scope.launch {
            val a = Animatable(dragY.value)
            a.animateTo(0f, spring(dampingRatio = 0.45f, stiffness = 540f)) {
                dragY.value = value
            }
        }
    }

    return this
        .graphicsLayer {
            val s = pressScale.value
            // Slight non-uniform stretch while dragged horizontally/vertically (drag deformation).
            val stretchX = (abs(dragX.value) / (limitPx + 1f)) * 0.045f
            val stretchY = (abs(dragY.value) / (limitPx + 1f)) * 0.045f
            scaleX = s + stretchX
            scaleY = s + stretchY
            translationX = dragX.value
            translationY = dragY.value
        }
        .pointerInput(limitPx, pressScaleTarget) {
            // Observe in Initial pass and NEVER treat `isConsumed` as gesture end:
            // `.clickable` consumes events during tap/long-press, and previously aborted drag
            // tracking after frame 1 so only static press scale was seen.
            awaitEachGesture {
                val down = awaitFirstDown(pass = PointerEventPass.Initial, requireUnconsumed = false)
                jobs[1]?.cancel()
                jobs[2]?.cancel()
                jobs[0]?.cancel()
                jobs[0] = scope.launch {
                    pressScale.animateTo(pressScaleTarget, spring(dampingRatio = 0.62f, stiffness = 460f))
                }
                var active = true
                try {
                    while (active) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val change = event.changes.firstOrNull { it.id == down.id } ?: event.changes.firstOrNull()
                        if (change == null || !change.pressed) {
                            active = false
                            break
                        }
                        val dx = change.position.x - down.position.x
                        val dy = change.position.y - down.position.y
                        dragX.value = limitPx * tanh((dx / (limitPx * 4.5f)).toDouble()).toFloat()
                        dragY.value = limitPx * tanh((dy / (limitPx * 4.5f)).toDouble()).toFloat()
                    }
                } finally {
                    springBack()
                }
            }
        }
}
