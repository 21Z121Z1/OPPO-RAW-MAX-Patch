package com.imaging.capability.ui.material

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.view.Choreographer
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import com.imaging.capability.ui.coui.CouiBridge

/**
 * MaterialSurfaceContainer — single native View owning the official ColorOS 17 material surface
 * (native Oplus backdrop blur + luminous edge glow + G2 corner) AND whole-container touch deformation.
 *
 * All deformation is applied on THIS container View (scaleX/scaleY/translationX/translationY), so the
 * native backdrop material, edge glow, brand tint layer, icons and labels transform 100% together.
 * Press color is painted in `onDraw` above the transparent background RenderEffect and below child
 * views — never replacing `background` with an opaque GradientDrawable, so no black frame / long-press
 * box can ever appear and the material backdrop stays intact.
 */
@SuppressLint("ViewConstructor")
open class MaterialSurfaceContainer(
    context: Context,
    private val bridge: CouiBridge.Bridge?,
    private var paletteDark: Boolean,
    private var blurType: String = ColorOSMaterial.BLUR_POPUP_MENU,
    private var strokeType: String? = "TYPE_FRAMEWORK_CAPSULE_3",
    private val capsule: Boolean = true,
    private val metaballParticipant: Boolean = false,
    private val useDualPoleOpticalRim: Boolean = false,
    private val drawAmbientShadow: Boolean = false,
    private val adaptiveNeutralBackdrop: Boolean = false,
) : FrameLayout(context) {

    private var cornerRadiusPx: Float = -1f
    private var alphaScale: Float = 1f
    private var solidColor: Int? = null
    private var materialOverlayColor: Int? = null
    private var materialStrokeColor: Int? = null
    private var darkFraction: Float = if (paletteDark) 1f else 0f
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val dualRimSoftPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val dualRimCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val dualRimPath = Path()
    private var dualRimShaderH = -1
    private var dualRimShaderDarkQ = -1
    var deformationEnabled: Boolean = true
    private var plainMode: Boolean = false
    private val tintPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    var onSurfaceTouch: ((MotionEvent) -> Boolean)? = null

    // Whole-container spring deformation (unified ColorOS 17 COUITouchMotionPhysics 2D rubber band
    // + area-conserving directional stretch/squeeze + jelly hand-up rebound).
    private val pressSpring = ColorOSMaterial.DampedSpring(1f, 1f, 36f, 0.78f, .0008f, .015f)
    private val txSpring = ColorOSMaterial.DampedSpring(0f, 0f, ColorOSMaterial.CouiTouchMotionPhysics.DRAG_OMEGA, ColorOSMaterial.CouiTouchMotionPhysics.DRAG_ZETA, 0.25f, 3.0f)
    private val tySpring = ColorOSMaterial.DampedSpring(0f, 0f, ColorOSMaterial.CouiTouchMotionPhysics.DRAG_OMEGA, ColorOSMaterial.CouiTouchMotionPhysics.DRAG_ZETA, 0.25f, 3.0f)
    private val sxSpring = ColorOSMaterial.DampedSpring(1f, 1f, ColorOSMaterial.CouiTouchMotionPhysics.DRAG_OMEGA, ColorOSMaterial.CouiTouchMotionPhysics.DRAG_ZETA, 0.0008f, 0.015f)
    private val sySpring = ColorOSMaterial.DampedSpring(1f, 1f, ColorOSMaterial.CouiTouchMotionPhysics.DRAG_OMEGA, ColorOSMaterial.CouiTouchMotionPhysics.DRAG_ZETA, 0.0008f, 0.015f)
    private val deformScratch = FloatArray(2)
    private var springRunning = false
    private var lastFrameNs = 0L
    private var touchDownRawX = 0f
    private var touchDownRawY = 0f
    private var touching = false
    private var dragging = false
    private val touchSlop = android.view.ViewConfiguration.get(context).scaledTouchSlop
    var onDragPose: ((Boolean) -> Unit)? = null
    /** Called when the window/visibility takes the gesture away; must drop any native link. */
    var onMetaballAbort: (() -> Unit)? = null
    /** Adjacent metaball neighbors used as soft collision stops so lobes kiss without overlapping. */
    var metaballLeftNeighbor: View? = null
    var metaballRightNeighbor: View? = null
    val draggingSurface get() = touching && dragging

    // While two surfaces are joined into a metaball the framework draws the merged outer edge;
    // each participant's own round-rect stroke would otherwise remain visible as a second arc
    // inside the neck. Suppress only the app-drawn stroke, so theme/tint updates can still arrive.
    private var hideStrokeForLink = false
    fun setMetaballStrokeHidden(hidden: Boolean) {
        if (hideStrokeForLink != hidden) { hideStrokeForLink = hidden; invalidate() }
    }

    /** Gentle surface-tension magnetic lean driven by a neighboring dragged metaball droplet. */
    fun setMagneticSympathy(targetTx: Float, targetTy: Float) {
        if (draggingSurface) return
        if (kotlin.math.abs(txSpring.target - targetTx) > 0.2f || kotlin.math.abs(tySpring.target - targetTy) > 0.2f) {
            txSpring.tune(26f, 0.78f)
            tySpring.tune(26f, 0.78f)
            txSpring.target = targetTx
            tySpring.target = targetTy
            startSpringTicker()
        }
    }

    fun clearMagneticSympathy() {
        if (draggingSurface) return
        if (txSpring.target != 0f || tySpring.target != 0f || kotlin.math.abs(translationX) > 0.2f || kotlin.math.abs(translationY) > 0.2f) {
            txSpring.tune(18f, 0.52f)
            tySpring.tune(18f, 0.52f)
            txSpring.target = 0f
            tySpring.target = 0f
            startSpringTicker()
        }
    }

    fun darkFraction(): Float = darkFraction

    // The framework blends one merged silhouette, but each participant still paints its own
    // translucent overlay in onDraw. In the lens where both (scaled, translated) view bounds
    // overlap, that overlay was applied twice: the dark palette turned (46,48,52) into
    // (40,43,48), and the light palette would likewise get a brighter lens. While linked, only
    // the later-drawn participant skips the peer's mapped rounded bounds, so the shared lens is
    // tinted exactly once. Nothing is suppressed at rest or for a click that never drags.
    private var overlayLinkPeer: MaterialSurfaceContainer? = null
    private var clipOwnOverlayAgainstPeer = false
    private val bevelRimDrawer = BevelRimDrawer()
    private val surfaceOutlinePath = Path()
    private val surfaceFillPath = Path()
    private var surfacePathW = -1
    private var surfacePathH = -1
    private var surfacePathR = -1f
    private val overlayClipPath = Path()
    private val overlayClipMatrix = Matrix()
    private val overlayClipBounds = RectF()

    fun setMetaballOverlayLink(peer: MaterialSurfaceContainer?, clipOwnOverlay: Boolean) {
        if (overlayLinkPeer !== peer || clipOwnOverlayAgainstPeer != clipOwnOverlay) {
            overlayLinkPeer = peer
            clipOwnOverlayAgainstPeer = clipOwnOverlay
            invalidate()
        }
    }

    private fun tuneDeformSprings(draggingNow: Boolean) {
        val omega = if (draggingNow) ColorOSMaterial.CouiTouchMotionPhysics.DRAG_OMEGA else ColorOSMaterial.CouiTouchMotionPhysics.HAND_UP_OMEGA
        val zeta = if (draggingNow) ColorOSMaterial.CouiTouchMotionPhysics.DRAG_ZETA else ColorOSMaterial.CouiTouchMotionPhysics.HAND_UP_ZETA
        txSpring.tune(omega, zeta)
        tySpring.tune(omega, zeta)
        sxSpring.tune(omega, zeta)
        sySpring.tune(omega, zeta)
        pressSpring.tune(if (draggingNow) 36f else 22f, if (draggingNow) 0.78f else 0.56f)
    }

    private fun endDrag() {
        touching = false
        dragging = false
        onDragPose?.invoke(false)
        tuneDeformSprings(draggingNow = false)
        pressSpring.target = 1f
        txSpring.target = 0f
        tySpring.target = 0f
        sxSpring.target = 1f
        sySpring.target = 1f
        startSpringTicker()
    }

    private val springFrameCb = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!springRunning) return
            val animatorScale = if (android.os.Build.VERSION.SDK_INT >= 33) android.animation.ValueAnimator.getDurationScale() else 1f
            val dt = ((frameTimeNanos - lastFrameNs) * 1e-9f / animatorScale.coerceAtLeast(.01f)).coerceIn(.001f, .05f)
            lastFrameNs = frameTimeNanos
            val sPr = pressSpring.step(dt)
            val sTx = txSpring.step(dt)
            val sTy = tySpring.step(dt)
            val sSx = sxSpring.step(dt)
            val sSy = sySpring.step(dt)
            if (sPr && sTx && sTy && sSx && sSy) {
                springRunning = false
                lastFrameNs = 0L
                pressSpring.value = pressSpring.target
                txSpring.value = txSpring.target
                tySpring.value = tySpring.target
                sxSpring.value = sxSpring.target
                sySpring.value = sySpring.target
                applyTransformFromSprings()
            } else {
                applyTransformFromSprings()
                Choreographer.getInstance().postFrameCallback(this)
            }
        }
    }

    init {
        setBackground(ColorDrawable(Color.TRANSPARENT))
        foreground = null
        isClickable = true
        isFocusable = false
        clipChildren = false
        clipToPadding = false
        clipToOutline = false
        elevation = 0f
        translationZ = 0f
        stateListAnimator = null
        applyMaterialInternal()
    }

    private fun applyTransformFromSprings() {
        if (!deformationEnabled) {
            scaleX = 1f; scaleY = 1f; translationX = 0f; translationY = 0f
            return
        }
        val s = pressSpring.value.coerceIn(0.84f, 1.08f)
        val tx = txSpring.value
        val ty = tySpring.value
        scaleX = (s + sxSpring.value - 1f).coerceIn(0.75f, 1.30f)
        scaleY = (s + sySpring.value - 1f).coerceIn(0.75f, 1.30f)
        translationX = tx
        translationY = ty
        if (draggingSurface) onDragPose?.invoke(true)
        (parent as? View)?.invalidate()
        // The overlay clip is resolved in onDraw from the peer's live bounds. Scale/translation
        // update RenderNode properties without rebuilding display lists, so refresh both
        // participants on every linked frame; this work exists only while the chain is visible.
        if (hideStrokeForLink) invalidate()
        overlayLinkPeer?.let { peer ->
            if (peer.hideStrokeForLink && peer.clipOwnOverlayAgainstPeer) {
                peer.invalidate()
                invalidate()
            }
        }
    }

    private fun startSpringTicker() {
        if (!deformationEnabled || !android.animation.ValueAnimator.areAnimatorsEnabled()) return
        if (springRunning) return
        springRunning = true
        lastFrameNs = System.nanoTime()
        Choreographer.getInstance().postFrameCallback(springFrameCb)
    }

    fun usesDualPoleOpticalRim(): Boolean = useDualPoleOpticalRim

    private fun applyAmbientShadowIfEnabled() {
        // All ColorOS native & HWUI spot/ambient shadows are disabled on floating material views;
        // shadows are rendered by our unified zero-banding GPU SDF Gaussian shadow shader instead.
        elevation = 0f
        translationZ = 0f
        if (bridge != null) {
            ColorOSMaterial.clearShadow(this)
        }
    }

    private fun ensureSurfaceFillPath(r: Float) {
        if (surfacePathW != width || surfacePathH != height || kotlin.math.abs(surfacePathR - r) > 0.25f) {
            surfacePathW = width
            surfacePathH = height
            surfacePathR = r
            ColorOSMaterial.buildAndroidSmoothRoundRectPath(
                surfaceFillPath, 0f, 0f, width.toFloat(), height.toFloat(), r,
            )
        }
    }

    private fun installSurfaceOutlineProvider() {
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                val r = effectiveRadius(view.width, view.height)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && view.width > 0 && view.height > 0) {
                    ColorOSMaterial.buildAndroidSmoothRoundRectPath(
                        surfaceOutlinePath, 0f, 0f, view.width.toFloat(), view.height.toFloat(), r,
                    )
                    outline.setPath(surfaceOutlinePath)
                } else {
                    outline.setRoundRect(0, 0, view.width, view.height, r)
                }
                outline.alpha = 0f
            }
        }
    }

    private fun applyMaterialInternal() {
        foreground = null
        stateListAnimator = null
        val r = effectiveRadius(width, height)
        if (solidColor != null) {
            // Solid selected pill (e.g. '添加', selected tab): pure solid round-rect drawn in onDraw so the
            // entire background + label transforms 1:1 with View.scaleX/scaleY/translationX (no blur-layer lag).
            runCatching {
                Class.forName("com.oplus.view.OplusViewBackgroundRenderEffect").getMethod(
                    "setBackgroundRenderEffect", android.graphics.RenderEffect::class.java, View::class.java,
                ).invoke(null, null, this)
            }
            if (android.os.Build.VERSION.SDK_INT >= 31) setRenderEffect(null)
            applyCornerParamsIfNeeded()
            installSurfaceOutlineProvider()
            clipToOutline = true
            background = ColorDrawable(Color.TRANSPARENT)
            applyAmbientShadowIfEnabled()
            invalidate()
            return
        }
        clipToOutline = false
        val useStroke: String? = when {
            plainMode -> null
            useDualPoleOpticalRim -> null
            else -> strokeType ?: if (capsule) "TYPE_FRAMEWORK_CAPSULE_3" else "TYPE_FRAMEWORK_CIRCLE_1"
        }
        val ok = if (adaptiveNeutralBackdrop) {
            // Pure neutral native backdrop blur installed ONCE: adaptive light <-> dark transitions
            // animate ONLY the GPU overlay tint + AGSL bevel rim at locked 144 Hz (0 RenderEffect swaps!).
            ColorOSMaterial.applyNeutralBackdropBlur(this, bridge, blurType, r)
        } else {
            bridge?.let { b ->
                ColorOSMaterial.applyOfficialMaterial(
                    view = this,
                    bridge = b,
                    darkForPalette = paletteDark,
                    blurType = blurType,
                    radiusPx = r,
                    alphaScale = alphaScale,
                    strokeType = useStroke,
                    enableMetaball = false,
                )
            } ?: false
        }
        if (ok && useDualPoleOpticalRim && !adaptiveNeutralBackdrop) {
            ColorOSMaterial.clearEdge(this)
        }
        if (!ok) {
            ColorOSMaterial.frosted(this, bridge, paletteDark, blurType, r, withShadow = false)
        }
        if (ok) background = ColorDrawable(Color.TRANSPARENT)
        foreground = null
        installSurfaceOutlineProvider()
        applyCornerParamsIfNeeded()
        applyAmbientShadowIfEnabled()
        invalidate()
    }

    fun setMaterialOverlayColor(colorInt: Int?) {
        if (materialOverlayColor != colorInt) {
            materialOverlayColor = colorInt
            invalidate()
        }
    }

    fun setMaterialStrokeColor(colorInt: Int?) {
        if (materialStrokeColor != colorInt) {
            materialStrokeColor = colorInt
            invalidate()
        }
    }

    fun setPlainMaterial() {
        // Unselected segment tab: it must be fully transparent so the outer capsule material shows
        // through. Applying the official material first and then immediately removing its render
        // effect (the old path) installed native blur + G2 params only to tear them down in the
        // same frame - logcat showed a stream of TYPE_FRAMEWORK_VIEW_POPUP_MENU work from tabs.
        solidColor = null
        materialOverlayColor = null
        materialStrokeColor = null
        plainMode = true
        clipToOutline = false
        foreground = null
        runCatching {
            Class.forName("com.oplus.view.OplusViewBackgroundRenderEffect").getMethod(
                "setBackgroundRenderEffect", android.graphics.RenderEffect::class.java, View::class.java,
            ).invoke(null, null, this)
        }
        if (android.os.Build.VERSION.SDK_INT >= 31) setRenderEffect(null)
        background = ColorDrawable(Color.TRANSPARENT)
        invalidate()
    }

    /**
     * Brand-tinted selected surface (e.g. "RAW" tab / "添加" pill). Painted as a rounded overlay above the
     * transparent native material background and below child text — moves/scales together with container.
     */
    fun applySolidBackground(colorInt: Int) {
        val same = solidColor == colorInt && !plainMode
        solidColor = colorInt
        materialOverlayColor = null
        plainMode = false
        if (!same) {
            applyMaterialInternal()
        } else {
            invalidate()
        }
    }

    private fun effectiveRadius(w: Int, h: Int): Float {
        if (cornerRadiusPx > 0f) return cornerRadiusPx
        if (!capsule) return minOf(w, h).coerceAtLeast(1) / 2f
        return if (w > 0 && h > 0) minOf(w, h) / 2f else 22f * resources.displayMetrics.density
    }

    fun isPaletteDark(): Boolean = paletteDark

    fun setMaterialPalette(darkPalette: Boolean, alphaScale: Float = 1f, blurTypeOverride: String? = null) {
        val changed = paletteDark != darkPalette || this.alphaScale != alphaScale || (blurTypeOverride != null && this.blurType != blurTypeOverride)
        paletteDark = darkPalette
        darkFraction = if (darkPalette) 1f else 0f
        this.alphaScale = alphaScale
        if (blurTypeOverride != null) blurType = blurTypeOverride
        if (changed) applyMaterialInternal()
    }

    /**
     * Smoothly blends the container's native backdrop blur palette between light (`0f`) and dark
     * (`1f`) without tearing down outlines, G2 corners, or luminous edges. Keeps [paletteDark]
     * synced at the midpoint so subsequent size/layout passes match the settled side.
     */
    fun setMaterialDarkFraction(fraction: Float) {
        val t = fraction.coerceIn(0f, 1f)
        if (kotlin.math.abs(darkFraction - t) < 0.0005f) return
        darkFraction = t
        paletteDark = t >= 0.5f
        if (solidColor != null || plainMode) return
        if (adaptiveNeutralBackdrop) {
            // 144 Hz zero-stall path: native backdrop blur stays untouched, only GPU tint & rim update!
            invalidate()
            (parent as? View)?.invalidate()
            return
        }
        applyAmbientShadowIfEnabled()
        val r = effectiveRadius(width, height)
        ColorOSMaterial.updateBlendedBackdrop(
            view = this,
            bridge = bridge,
            darkFraction = t,
            blurType = blurType,
            radiusPx = r,
            alphaScale = alphaScale,
        )
        if (useDualPoleOpticalRim && !hideStrokeForLink && ColorOSMaterial.isOfficialMaterialActive(this)) {
            ColorOSMaterial.clearEdge(this)
        }
        invalidate()
    }

    fun setCorner(radiusPx: Float) {
        if (cornerRadiusPx == radiusPx) return
        cornerRadiusPx = radiusPx
        applyCornerParamsIfNeeded()
        invalidate()
    }

    private fun applyCornerParamsIfNeeded() {
        val r = effectiveRadius(width, height)
        ColorOSMaterial.updateG2Corner(this, bridge, r)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w != oldw || h != oldh) {
            if ((oldw <= 0 || oldh <= 0) && w > 0 && h > 0 && solidColor == null && !plainMode) {
                // Re-apply native backdrop blur + OplusMaterialBaseParams + OplusMaterialEdgeParams
                // once real dimensions exist (RenderNode rejects edge/base params at 0x0 during init).
                applyMaterialInternal()
            } else {
                ColorOSMaterial.applyBaseRect(this)
                applyCornerParamsIfNeeded()
            }
            installSurfaceOutlineProvider()
            applyAmbientShadowIfEnabled()
            invalidate()
        }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        if (solidColor == null && !plainMode && width > 0 && height > 0) {
            post { if (isAttachedToWindow) applyMaterialInternal() }
        }
    }

    private val overlayPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private fun clipOutPeerOverlay(peer: MaterialSurfaceContainer): Boolean {
        val pw = peer.width
        val ph = peer.height
        if (pw <= 0 || ph <= 0 || scaleX == 0f || scaleY == 0f) return false
        val psx = peer.scaleX
        val psy = peer.scaleY
        val px = peer.pivotX
        val py = peer.pivotY
        // Peer-local -> parent -> this-view-local, matching View's pivot-centred scale/translation.
        val sx = psx / scaleX
        val sy = psy / scaleY
        val tx = (peer.left + peer.translationX + px * (1f - psx) -
            left - translationX - pivotX * (1f - scaleX)) / scaleX
        val ty = (peer.top + peer.translationY + py * (1f - psy) -
            top - translationY - pivotY * (1f - scaleY)) / scaleY
        if (!sx.isFinite() || !sy.isFinite() || !tx.isFinite() || !ty.isFinite()) return false
        val peerRadius = peer.effectiveRadius(pw, ph)
        overlayClipBounds.set(0f, 0f, pw.toFloat(), ph.toFloat())
        overlayClipPath.reset()
        overlayClipPath.addRoundRect(overlayClipBounds, peerRadius, peerRadius, Path.Direction.CW)
        overlayClipMatrix.reset()
        overlayClipMatrix.setScale(sx, sy)
        overlayClipMatrix.postTranslate(tx, ty)
        overlayClipPath.transform(overlayClipMatrix)
        return true
    }

    override fun onDraw(canvas: Canvas) {
        val r = effectiveRadius(width, height)
        if (width > 0 && height > 0) ensureSurfaceFillPath(r)
        if (adaptiveNeutralBackdrop && solidColor == null && !plainMode && width > 0 && height > 0) {
            // Smooth 144 Hz adaptive frosted glass tint over pure neutral native backdrop blur
            // (matches ColorOS light ~#F5F6F8 / dark ~#1C1D20 with ZERO Vulkan RenderEffect swaps!).
            overlayPaint.color = ColorOSMaterial.blendArgb(0xCCF4F5F8.toInt(), 0xBF1B1C20.toInt(), darkFraction)
            val peer = if (hideStrokeForLink && clipOwnOverlayAgainstPeer) overlayLinkPeer else null
            val clipSave = if (peer != null && clipOutPeerOverlay(peer)) canvas.save() else -1
            if (clipSave >= 0) canvas.clipOutPath(overlayClipPath)
            canvas.drawPath(surfaceFillPath, overlayPaint)
            if (clipSave >= 0) canvas.restoreToCount(clipSave)
        } else {
            // When useDualPoleOpticalRim + official native TYPE_FRAMEWORK_BOTTOM_BAR glass are active,
            // skip the muddy grey overlay fill so PhotoPicker controls match About page's pure glass 1:1.
            val skipOverlayForPureGlass = useDualPoleOpticalRim && ColorOSMaterial.isOfficialMaterialActive(this)
            val ov = if (skipOverlayForPureGlass) null else materialOverlayColor
            if (ov != null && (ov ushr 24) != 0 && width > 0 && height > 0) {
                overlayPaint.color = ov
                val peer = if (hideStrokeForLink && clipOwnOverlayAgainstPeer) {
                    overlayLinkPeer?.takeIf { p ->
                        p.solidColor == null && (p.materialOverlayColor?.let { (it ushr 24) != 0 } == true)
                    }
                } else null
                val clipSave = if (peer != null && clipOutPeerOverlay(peer)) canvas.save() else -1
                if (clipSave >= 0) canvas.clipOutPath(overlayClipPath)
                canvas.drawPath(surfaceFillPath, overlayPaint)
                if (clipSave >= 0) canvas.restoreToCount(clipSave)
            }
        }
        val c = solidColor
        if (c != null && width > 0 && height > 0) {
            // Draw brand tint above background material layer, below child icons/text (dispatchDraw runs after onDraw).
            tintPaint.color = c
            canvas.drawPath(surfaceFillPath, tintPaint)
        }
        // When native OplusMaterialUtil optical edge glow or dual-pole optical rim is active,
        // avoid painting a second manual flat stroke on top.
        val stc = if (hideStrokeForLink || useDualPoleOpticalRim || ColorOSMaterial.isOfficialMaterialActive(this)) null else materialStrokeColor
        if (stc != null && (stc ushr 24) != 0 && width > 2 && height > 2) {
            val sw = (resources.displayMetrics.density * 0.85f).coerceAtLeast(2f)
            strokePaint.color = stc
            strokePaint.strokeWidth = sw
            canvas.drawRoundRect(sw / 2f, sw / 2f, width - sw / 2f, height - sw / 2f, r, r, strokePaint)
        }
        super.onDraw(canvas)
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        if (!useDualPoleOpticalRim || hideStrokeForLink || plainMode || solidColor != null) return
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 2f || h <= 2f) return
        val dPx = resources.displayMetrics.density
        val kLive = darkFraction.coerceIn(0f, 1f)
        val r = effectiveRadius(width, height)
        if (bevelRimDrawer.draw(
                canvas = canvas,
                left = 0f,
                top = 0f,
                right = w,
                bottom = h,
                cornerRadius = r,
                widthPx = 2.2f * dPx / scaleY.coerceIn(0.85f, 1.15f),
                topColor = androidx.compose.ui.graphics.Color(ColorOSMaterial.blendArgb(0xDCFFFFFF.toInt(), 0x3AFFFFFF, kLive)),
                midColor = androidx.compose.ui.graphics.Color(ColorOSMaterial.blendArgb(0x0AFFFFFF, 0x00FFFFFF, kLive)),
                botColor = androidx.compose.ui.graphics.Color(ColorOSMaterial.blendArgb(0xCCFFFFFF.toInt(), 0x30FFFFFF, kLive)),
                alphaScale = 1f,
            )
        ) {
            return
        }
        val darkQ = kotlin.math.round(kLive * 40f).toInt().coerceIn(0, 40)
        if (dualRimShaderH != height || dualRimShaderDarkQ != darkQ) {
            dualRimShaderH = height
            dualRimShaderDarkQ = darkQ
            val k = darkQ / 40f
            val rimTop = ColorOSMaterial.blendArgb(0xF5FFFFFF.toInt(), 0x30FFFFFF, k)
            val rimMid = ColorOSMaterial.blendArgb(0x32FFFFFF, 0x05FFFFFF, k)
            val rimBot = ColorOSMaterial.blendArgb(0xEEFFFFFF.toInt(), 0x2AFFFFFF, k)
            fun scaleA(argb: Int, f: Float): Int {
                val a = (((argb ushr 24) and 0xFF) * f).toInt().coerceIn(0, 255)
                return (argb and 0x00FFFFFF) or (a shl 24)
            }
            dualRimSoftPaint.strokeWidth = 1.9f * dPx
            dualRimSoftPaint.shader = android.graphics.LinearGradient(
                0f, 0f, 0f, h,
                intArrayOf(
                    scaleA(rimTop, 0.42f),
                    scaleA(rimMid, 0.42f),
                    scaleA(rimMid, 0.42f),
                    scaleA(rimMid, 0.42f),
                    scaleA(rimBot, 0.42f),
                ),
                floatArrayOf(0f, 0.26f, 0.50f, 0.74f, 1f),
                android.graphics.Shader.TileMode.CLAMP,
            )
            dualRimCorePaint.strokeWidth = 0.85f * dPx
            dualRimCorePaint.shader = android.graphics.LinearGradient(
                0f, 0f, 0f, h,
                intArrayOf(
                    scaleA(rimTop, 0.68f),
                    scaleA(rimMid, 0.68f),
                    scaleA(rimMid, 0.68f),
                    scaleA(rimMid, 0.68f),
                    scaleA(rimBot, 0.68f),
                ),
                floatArrayOf(0f, 0.22f, 0.50f, 0.78f, 1f),
                android.graphics.Shader.TileMode.CLAMP,
            )
        }
        val softInset = dualRimSoftPaint.strokeWidth * 0.5f
        ColorOSMaterial.buildAndroidSmoothRoundRectPath(
            dualRimPath, softInset, softInset, w - softInset, h - softInset, (r - softInset).coerceAtLeast(0f),
        )
        canvas.drawPath(dualRimPath, dualRimSoftPaint)
        val coreInset = dualRimCorePaint.strokeWidth * 0.5f
        ColorOSMaterial.buildAndroidSmoothRoundRectPath(
            dualRimPath, coreInset, coreInset, w - coreInset, h - coreInset, (r - coreInset).coerceAtLeast(0f),
        )
        canvas.drawPath(dualRimPath, dualRimCorePaint)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_POINTER_DOWN && isEnabled &&
            (deformationEnabled || metaballParticipant)) {
            // Any second pointer cancels the primary gesture before touch slop for every
            // deformable container (close, Add, tabs, top-bar buttons), not only the two
            // metaball participants. Otherwise View's click detector could still fire on the
            // first pointer's UP after a second finger joined. No pointer in this stream can now
            // launch a picker/close/deliver on the way up; endDrag() unlinks metaball as well.
            val cancel = MotionEvent.obtain(event)
            try {
                cancel.action = MotionEvent.ACTION_CANCEL
                super.dispatchTouchEvent(cancel)
            } finally {
                cancel.recycle()
            }
            if (touching) endDrag()
            // Any second pointer must drop a live metaball link even if this participant was
            // not the one tracking the drag; never wait for a later UP to clear the chain.
            onDragPose?.invoke(false)
            onMetaballAbort?.invoke()
            return true
        }
        if (!isEnabled || !deformationEnabled || !android.animation.ValueAnimator.areAnimatorsEnabled()) {
            if (touching) endDrag()
            return super.dispatchTouchEvent(event)
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touching = true
                dragging = false
                touchDownRawX = event.rawX
                touchDownRawY = event.rawY
                tuneDeformSprings(draggingNow = true)
                pressSpring.target = 0.94f
                txSpring.target = 0f
                tySpring.target = 0f
                sxSpring.target = 1f
                sySpring.target = 1f
                startSpringTicker()
            }
            MotionEvent.ACTION_MOVE -> {
                if (touching) {
                    val dx = event.rawX - touchDownRawX
                    val dy = event.rawY - touchDownRawY
                    val d = resources.displayMetrics.density
                    val maxStretch = 16f * d
                    val maxDeform = ColorOSMaterial.CouiTouchMotionPhysics.DEFORM_MAX_DP * d
                    // Soft collision ceiling toward any adjacent metaball neighbor so droplets kiss
                    // cleanly (gap >= ~1 dp) and NEVER overlap or cross over into a dark lens!
                    var txCap = maxStretch
                    if (dx > 0f) {
                        val rightNb = metaballRightNeighbor
                        if (rightNb != null && rightNb.width > 0 && width > 0) {
                            val restGap = (rightNb.left - right).toFloat().coerceAtLeast(0f)
                            txCap = minOf(maxStretch, (restGap * 0.72f - 0.5f * d).coerceAtLeast(1.5f * d))
                        }
                    } else if (dx < 0f) {
                        val leftNb = metaballLeftNeighbor
                        if (leftNb != null && leftNb.width > 0 && width > 0) {
                            val restGap = (left - leftNb.right).toFloat().coerceAtLeast(0f)
                            txCap = minOf(maxStretch, (restGap * 0.72f - 0.5f * d).coerceAtLeast(1.5f * d))
                        }
                    }
                    // Whole container follows finger smoothly in full 2D with area-conserving stretch.
                    txSpring.target = ColorOSMaterial.CouiTouchMotionPhysics.rubberBand(
                        dx, ColorOSMaterial.CouiTouchMotionPhysics.RUBBER_CURVE_RATIO, txCap,
                    )
                    tySpring.target = ColorOSMaterial.CouiTouchMotionPhysics.rubberBand(
                        dy, ColorOSMaterial.CouiTouchMotionPhysics.RUBBER_CURVE_RATIO, maxStretch,
                    )
                    ColorOSMaterial.CouiTouchMotionPhysics.deformScale(
                        dx, dy, maxDeform, ColorOSMaterial.CouiTouchMotionPhysics.DEFORM_MAX_SCALE, deformScratch,
                    )
                    sxSpring.target = deformScratch[0]
                    sySpring.target = deformScratch[1]
                    pressSpring.target = 0.95f
                    if (kotlin.math.hypot(dx, dy) > touchSlop) {
                        if (!dragging) {
                            dragging = true
                            // Once this is a deformation gesture, lifting over the control must not
                            // run its click action. Previously this branch required a non-null
                            // onDragPose (metaball participants only), so close/segment/tab
                            // containers still fired onClick after a 12dp drag. Cancel the
                            // framework click detector for every deformable container.
                            val cancel = MotionEvent.obtain(event)
                            cancel.action = MotionEvent.ACTION_CANCEL
                            super.dispatchTouchEvent(cancel)
                            cancel.recycle()
                        }
                        parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    startSpringTicker()
                    if (dragging) return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                val claimed = dragging
                endDrag()
                if (claimed) return true
            }
        }
        return super.dispatchTouchEvent(event)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (onSurfaceTouch?.invoke(event) == true) return true
        val handled = super.onTouchEvent(event)
        foreground = null
        stateListAnimator = null
        if (!drawAmbientShadow) {
            elevation = 0f
            translationZ = 0f
        }
        return handled || event.actionMasked == MotionEvent.ACTION_DOWN
    }

    override fun drawableStateChanged() {
        super.drawableStateChanged()
        foreground = null
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (useDualPoleOpticalRim) LiquidGlassGyroLight.registerView(this)
    }

    override fun onDetachedFromWindow() {
        if (useDualPoleOpticalRim) LiquidGlassGyroLight.unregisterView(this)
        abortActiveGesture()
        super.onDetachedFromWindow()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility != VISIBLE) abortActiveGesture()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (!isVisible) abortActiveGesture()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) abortActiveGesture()
    }

    private fun abortActiveGesture() {
        val hadGesture = touching || dragging || hideStrokeForLink
        if (!hadGesture && !springRunning) {
            onMetaballAbort?.invoke()
            return
        }
        touching = false
        dragging = false
        if (hadGesture) onDragPose?.invoke(false)
        onMetaballAbort?.invoke()
        pressSpring.snapTo(1f)
        txSpring.snapTo(0f)
        tySpring.snapTo(0f)
        sxSpring.snapTo(1f)
        sySpring.snapTo(1f)
        applyTransformFromSprings()
        springRunning = false
        Choreographer.getInstance().removeFrameCallback(springFrameCb)
    }

    fun iconImageView(): ImageView? {
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (c is ImageView) return c
        }
        return null
    }

    fun addCenteredIcon(iconRes: Int, iconSizePx: Int, onClick: (() -> Unit)? = null): ImageView {
        val iv = ImageView(context)
        iv.setImageResource(iconRes)
        if (onClick != null) setOnClickListener { onClick() }
        val lp = LayoutParams(iconSizePx, iconSizePx, Gravity.CENTER)
        addView(iv, lp)
        return iv
    }
}
