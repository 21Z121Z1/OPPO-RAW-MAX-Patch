package com.imaging.capability.ui.coui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import android.widget.CompoundButton
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.imaging.capability.ui.material.ColorOSMaterial
import java.lang.reflect.Method
import java.lang.reflect.Proxy

/**
 * Loads genuine ColorOS 17 COUI controls directly from the on-device system Gallery
 * (`com.coloros.gallery3d`) package context, so widgets run with their own ClassLoader,
 * Resources (including com.coui.appcompat.* / com.support.* R classes), styles, drawables,
 * native touch physics (COUITouchMotionAnimator / COUISpring*) and material effects.
 *
 * All widgets are constructed via COUI Java constructors with AttributeSet=null and configured
 * via COUI public methods/fields (avoids cross-package compiled XML attribute ID mismatch).
 *
 * On non-ColorOS devices (e.g. AOSP emulator) or when Gallery code cannot be loaded,
 * [obtain] returns null and callers fall back to Compose approximations.
 *
 * COUI classes/resources belong to OPPO/OnePlus and are used strictly at runtime from the
 * user's own installed system package — no COUI source or binary is redistributed here.
 */
object CouiBridge {
    private const val TAG = "CouiBridge"
    private val CANDIDATE_PACKAGES = listOf("com.coloros.gallery3d", "com.oplus.gallery")

    @Volatile private var cachedForContext: Bridge? = null
    @Volatile private var initialized = false
    private var lastFailureAtMs: Long = 0L
    private val preloadStarted = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Pre-warms createPackageContext and COUI DEX class loading off the UI thread at app start. */
    fun preload(context: Context) {
        if (cachedForContext != null || !preloadStarted.compareAndSet(false, true)) return
        val appCtx = context.applicationContext ?: context
        Thread({ obtain(appCtx) }, "coui-bridge-init").apply {
            isDaemon = true
            start()
        }
    }

    /** Refreshes COUI theme contexts & material state after a system dark/light config change. */
    fun onThemeConfigChanged(context: Context, dark: Boolean) {
        lastFailureAtMs = 0L
        val bridge = cachedForContext ?: obtain(context)
        bridge?.onThemeConfigChanged(dark)
        ColorOSMaterial.clearThemeCaches()
    }

    fun obtain(context: Context): Bridge? {
        // Fast path: once a bridge has loaded successfully it never changes for this process.
        cachedForContext?.let { return it }
        val appCtx = context.applicationContext ?: context
        synchronized(this) {
            // Re-check under lock: callers that raced an in-flight preload MUST wait for it to
            // finish and share its result, never observe half-initialized null state via an early flag.
            cachedForContext?.let { return it }
            val now = android.os.SystemClock.elapsedRealtime()
            if (now - lastFailureAtMs < 1500L) return null
            for (pkg in CANDIDATE_PACKAGES) {
                try {
                    val pkgCtx = appCtx.createPackageContext(
                        pkg,
                        Context.CONTEXT_INCLUDE_CODE or Context.CONTEXT_IGNORE_SECURITY,
                    )
                    val clsLoader = pkgCtx.classLoader ?: continue
                    Class.forName("com.coui.appcompat.button.COUIButton", false, clsLoader)
                    Class.forName("com.coui.appcompat.couiswitch.COUISwitch", false, clsLoader)
                    Class.forName("com.coui.appcompat.progressbar.COUIHorizontalProgressBar", false, clsLoader)
                    val versionLabel = try {
                        val pi = appCtx.packageManager.getPackageInfo(pkg, 0)
                        "${pi.versionName} (${pi.longVersionCode})"
                    } catch (_: Throwable) { "unknown" }
                    val bridge = Bridge(pkg, appCtx, pkgCtx, versionLabel)
                    bridge.ensureMaterialState(dark = true)
                    cachedForContext = bridge
                    initialized = true
                    android.util.Log.i(TAG, "Loaded genuine COUI from $pkg (version $versionLabel)")
                    return bridge
                } catch (t: Throwable) {
                    android.util.Log.w(TAG, "COUI bridge failed for $pkg: $t")
                }
            }
            lastFailureAtMs = android.os.SystemClock.elapsedRealtime()
            return null
        }
    }

    class Bridge internal constructor(
        val pkgName: String,
        val appContext: Context,
        val pkgContext: Context,
        val galleryVersionLabel: String,
    ) {
        val classLoader: ClassLoader = pkgContext.classLoader!!
        private val themedContexts = HashMap<Boolean, Context>()
        private val attrCache = HashMap<String, Int>()
        private val methodCache = HashMap<String, Method?>()
        private val CHIP_EXPECTED_CHECKED_TAG = 0x7A11C0A7

        fun dp(value: Float): Int = (value * appContext.resources.displayMetrics.density + 0.5f).toInt()

        fun attrId(name: String): Int {
            if (attrCache.containsKey(name)) return attrCache[name]!!
            val id = pkgContext.resources.getIdentifier(name, "attr", pkgName)
            attrCache[name] = id
            return id
        }

        fun styleId(name: String): Int =
            pkgContext.resources.getIdentifier(name, "style", pkgName)

        fun onThemeConfigChanged(dark: Boolean) {
            synchronized(themedContexts) {
                themedContexts.clear()
            }
            ensureMaterialState(dark)
        }

        fun themeContext(dark: Boolean): Context {
            synchronized(themedContexts) {
                val existing = themedContexts[dark]
                if (existing != null) return existing
                val candidates = if (dark) {
                    listOf("Theme.COUI.Dark.Blue", "Theme.COUI.Dark", "Theme.COUI.Blue", "Theme.COUI")
                } else {
                    listOf("Theme.COUI.Light.Blue", "Theme.COUI.Light", "Theme.COUI.Blue", "Theme.COUI")
                }
                var resId = 0
                for (name in candidates) {
                    resId = styleId(name)
                    if (resId != 0) break
                }
                // Always pin Configuration.uiMode on a configuration-scoped context so toggling
                // system dark/light mode never resolves stale day/night Gallery color resources.
                val baseCfg = android.content.res.Configuration(pkgContext.resources.configuration)
                baseCfg.uiMode = (baseCfg.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK.inv()) or
                    if (dark) android.content.res.Configuration.UI_MODE_NIGHT_YES
                    else android.content.res.Configuration.UI_MODE_NIGHT_NO
                val nightCtx = runCatching { pkgContext.createConfigurationContext(baseCfg) }.getOrDefault(pkgContext)
                val wrapper = android.view.ContextThemeWrapper(nightCtx, resId)
                themedContexts[dark] = wrapper
                return wrapper
            }
        }

        fun themeColor(attrName: String, dark: Boolean, fallback: Int = 0): Int {
            val id = attrId(attrName)
            if (id == 0) return fallback
            val tv = android.util.TypedValue()
            return if (themeContext(dark).theme.resolveAttribute(id, tv, true)) {
                if (tv.type in android.util.TypedValue.TYPE_FIRST_COLOR_INT..android.util.TypedValue.TYPE_LAST_COLOR_INT) {
                    tv.data
                } else if (tv.resourceId != 0) {
                    try { ContextCompat.getColor(pkgContext, tv.resourceId) } catch (_: Throwable) { fallback }
                } else fallback
            } else fallback
        }

        fun resColor(name: String, fallback: Int): Int {
            val id = pkgContext.resources.getIdentifier(name, "color", pkgName)
            if (id == 0) return fallback
            return try { ContextCompat.getColor(pkgContext, id) } catch (_: Throwable) { fallback }
        }

        fun loadClass(name: String): Class<*> = Class.forName(name, true, classLoader)

        /** Instantiate COUI View with Context-only constructor (or Context, AttributeSet=null). */
        fun instantiate(clsName: String, dark: Boolean, defStyleAttrName: String? = null): View {
            val ctx = themeContext(dark)
            val cls = loadClass(clsName)
            return try {
                cls.getConstructor(Context::class.java).newInstance(ctx) as View
            } catch (_: NoSuchMethodException) {
                try {
                    cls.getConstructor(Context::class.java, AttributeSet::class.java)
                        .newInstance(ctx, null) as View
                } catch (_: NoSuchMethodException) {
                    val defStyle = defStyleAttrName?.let { attrId(it) } ?: 0
                    cls.getConstructor(Context::class.java, AttributeSet::class.java, Int::class.javaPrimitiveType)
                        .newInstance(ctx, null, defStyle) as View
                }
            }
        }

        private fun findMethod(target: Any, name: String, vararg paramTypes: Class<*>): Method {
            val key = target.javaClass.name + "#" + name + paramTypes.joinToString(",") { it.name }
            if (methodCache.containsKey(key)) return methodCache[key]!!
            val m: Method = try {
                target.javaClass.getMethod(name, *paramTypes)
            } catch (_: NoSuchMethodException) {
                target.javaClass.methods.first { it.name == name && it.parameterCount == paramTypes.size }
            }
            methodCache[key] = m
            return m
        }

        // ------------------------------------------------------------------
        // Genuine COUI widgets
        // ------------------------------------------------------------------

        /** type: 1=PRIMARY, 2=SECONDARY, 3=TRANSPARENT (from COUIButton.ButtonType). */
        fun createButton(dark: Boolean, text: String, type: Int = 1, onClick: () -> Unit = {}): TextView {
            val cls = loadClass("com.coui.appcompat.button.COUIButton")
            val styleAttr = when (type) {
                1 -> attrId("couiButtonColorfulBlueStyle").takeIf { it != 0 } ?: attrId("couiButtonColorfulDefaultStyle")
                2 -> attrId("couiButtonColorfulDefaultStyle")
                else -> attrId("couiButtonDetailStyle")
            }
            val ctx = themeContext(dark)
            val raw = try {
                cls.getConstructor(Context::class.java, AttributeSet::class.java, Int::class.javaPrimitiveType)
                    .newInstance(ctx, null, styleAttr) as View
            } catch (_: Throwable) {
                cls.getConstructor(Context::class.java).newInstance(ctx) as View
            }
            val tv = raw as TextView
            // Disable per-style max-width cap that truncates weighted buttons (limitLargeButtonMaxWidth).
            try {
                cls.getDeclaredField("mNeedLimitMaxWidth").apply { isAccessible = true }.setBoolean(raw, false)
            } catch (_: Throwable) {}
            tv.minEms = 0
            tv.setMinWidth(0)
            tv.setMinimumWidth(0)
            // Enable drawButtonBackground fill + COUI touch scale/spring animator.
            try {
                findMethod(raw, "setAnimEnable", Boolean::class.javaPrimitiveType!!).invoke(raw, true)
            } catch (_: Throwable) {}
            try {
                findMethod(raw, "setAnimType", Int::class.javaPrimitiveType!!).invoke(raw, 1)
            } catch (_: Throwable) {}
            try {
                val btEnumCls = loadClass("com.coui.appcompat.button.COUIButton\$ButtonType")
                val btName = when (type) {
                    1 -> "PRIMARY"
                    2 -> "SECONDARY"
                    else -> "TRANSPARENT"
                }
                val btVal = btEnumCls.getField(btName).get(null)
                cls.getMethod("setButtonType", btEnumCls).invoke(raw, btVal)
            } catch (t: Throwable) {
                android.util.Log.w(TAG, "setButtonType failed, setting mButtonType field: $t")
                try {
                    cls.getDeclaredField("mButtonType").apply { isAccessible = true }.setInt(raw, type)
                } catch (_: Throwable) {}
            }
            val fill = when (type) {
                1 -> themeColor("couiColorPrimary", dark, 0xFF1A8CFF.toInt())
                2 -> {
                    val sec = try {
                        cls.getMethod("getSecondaryCompositeColors", Context::class.java).invoke(raw, ctx) as Int
                    } catch (_: Throwable) { 0 }
                    if (sec != 0 && Color.alpha(sec) >= 90) sec else if (dark) 0xFF333333.toInt() else 0xFFF0F1F2.toInt()
                }
                else -> Color.TRANSPARENT
            }
            // Clear state-effect fallback background so mFillPaint capsule fill is pure (COUI startAnimMode behavior).
            try {
                findMethod(raw, "setBackground", android.graphics.drawable.Drawable::class.java).invoke(raw, null)
            } catch (_: Throwable) {
                tv.background = null
            }
            try {
                findMethod(raw, "setDrawableColor", Int::class.javaPrimitiveType!!).invoke(raw, fill)
            } catch (_: Throwable) {}
            try {
                findMethod(raw, "setDisabledColor", Int::class.javaPrimitiveType!!).invoke(
                    raw,
                    Color.argb(110, Color.red(fill), Color.green(fill), Color.blue(fill)),
                )
            } catch (_: Throwable) {}
            // Full capsule corner: mRadius < 0 makes COUIButton.getDrawableRadius return height / 2.
            try {
                findMethod(raw, "setDrawableRadius", Int::class.javaPrimitiveType!!).invoke(raw, -1)
            } catch (_: Throwable) {}
            try {
                cls.getDeclaredField("mRadius").apply { isAccessible = true }.setFloat(raw, -1f)
            } catch (_: Throwable) {}
            tv.text = text
            tv.textSize = 16f
            applyButtonColors(raw, type, dark, true)
            tv.gravity = android.view.Gravity.CENTER
            tv.minHeight = 0
            tv.minimumHeight = 0
            try {
                tv.compoundDrawablePadding = 0
                tv.setCompoundDrawables(null, null, null, null)
            } catch (_: Throwable) {}
            // Strip any style-inherited arrow drawables drawn outside capsule bounds
            for (m in cls.methods) {
                try {
                    val n = m.name.lowercase(java.util.Locale.US)
                    if (n.startsWith("set") && n.contains("arrow")) {
                        if (m.parameterTypes.size == 1 && android.graphics.drawable.Drawable::class.java.isAssignableFrom(m.parameterTypes[0])) {
                            m.invoke(raw, null)
                        } else if (m.parameterTypes.size == 1 && m.parameterTypes[0] == Boolean::class.javaPrimitiveType) {
                            m.invoke(raw, false)
                        }
                    }
                } catch (_: Throwable) {}
            }
            val padH = dp(18f)
            tv.setPadding(padH, 0, padH, 0)
            tv.setOnClickListener { onClick() }
            return tv
        }

        private fun applyButtonColors(raw: View, type: Int, dark: Boolean, enabled: Boolean) {
            val tv = raw as? TextView ?: return
            val primary = themeColor("couiColorPrimary", dark, 0xFF1A8CFF.toInt())
            val fill: Int
            val textColor: Int
            when (type) {
                1 -> {
                    fill = if (enabled) primary else Color.argb(
                        if (dark) 68 else 72,
                        Color.red(primary),
                        Color.green(primary),
                        Color.blue(primary),
                    )
                    textColor = if (enabled) Color.WHITE else Color.argb(150, 255, 255, 255)
                }
                2 -> {
                    val ctx = themeContext(dark)
                    val sec = try {
                        raw.javaClass.getMethod("getSecondaryCompositeColors", Context::class.java).invoke(raw, ctx) as Int
                    } catch (_: Throwable) { 0 }
                    val baseFill = if (sec != 0) sec else if (dark) 0xFF333333.toInt() else 0xFFF0F1F2.toInt()
                    fill = if (enabled) baseFill else Color.argb(
                        80,
                        Color.red(baseFill),
                        Color.green(baseFill),
                        Color.blue(baseFill),
                    )
                    textColor = if (enabled) {
                        themeColor("couiColorLabelPrimary", dark, if (dark) 0xE6FFFFFF.toInt() else 0xE6000000.toInt())
                    } else {
                        themeColor("couiColorLabelTertiary", dark, if (dark) 0x66FFFFFF.toInt() else 0x42000000.toInt())
                    }
                }
                else -> {
                    fill = Color.TRANSPARENT
                    textColor = themeColor("couiColorLabelPrimary", dark, 0xE6FFFFFF.toInt())
                }
            }
            try {
                findMethod(raw, "setDrawableColor", Int::class.javaPrimitiveType!!).invoke(raw, fill)
                findMethod(raw, "setDisabledColor", Int::class.javaPrimitiveType!!).invoke(raw, fill)
            } catch (_: Throwable) {}
            tv.setTextColor(textColor)
            raw.invalidate()
        }

        fun setButtonEnabledVisual(button: View, type: Int, enabled: Boolean, tint: Int? = null, dark: Boolean = true) {
            applyButtonColors(button, type, dark, enabled)
            if (tint != null && type != 1 && enabled) {
                (button as? TextView)?.setTextColor(tint)
            }
        }

        fun setButtonText(button: View, text: String) {
            (button as? TextView)?.text = text
        }

        fun createSwitch(dark: Boolean, checked: Boolean, onChecked: (Boolean) -> Unit): View {
            val v = instantiate("com.coui.appcompat.couiswitch.COUISwitch", dark)
            val cb = v as CompoundButton
            cb.isChecked = checked
            cb.setOnCheckedChangeListener { _, isNow -> onChecked(isNow) }
            return v
        }

        fun setSwitchChecked(view: View, checked: Boolean) {
            val cb = view as? CompoundButton ?: return
            if (cb.isChecked != checked) cb.isChecked = checked
        }

        fun createProgressBar(dark: Boolean, max: Int, progress: Int, color: Int? = null): ProgressBar {
            val v = instantiate("com.coui.appcompat.progressbar.COUIHorizontalProgressBar", dark) as ProgressBar
            v.layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(4f))
            v.max = max
            v.progress = progress
            if (color != null) setProgressBarColor(v, color)
            return v
        }

        private fun setProgressBarColor(v: ProgressBar, color: Int) {
            try {
                findMethod(v, "setProgressColor", ColorStateList::class.java)
                    .invoke(v, ColorStateList.valueOf(color))
            } catch (_: Throwable) {}
        }

        fun updateProgressBar(view: ProgressBar, max: Int, progress: Int, color: Int? = null) {
            if (view.max != max) view.max = max
            if (view.progress != progress) view.progress = progress
            if (color != null) setProgressBarColor(view, color)
        }

        fun createCircularProgress(dark: Boolean, sizeDp: Int, progress: Int, color: Int): View {
            val v = instantiate("com.coui.appcompat.progressbar.COUICircleProgressBar", dark)
            try {
                findMethod(v, "setMax", Int::class.javaPrimitiveType!!).invoke(v, 100)
                findMethod(v, "setProgress", Int::class.javaPrimitiveType!!).invoke(v, progress)
                findMethod(v, "setProgressBarColor", Int::class.javaPrimitiveType!!).invoke(v, color)
            } catch (t: Throwable) {
                android.util.Log.w(TAG, "COUICircleProgressBar config failed: $t")
            }
            v.minimumWidth = dp(sizeDp.toFloat())
            v.minimumHeight = dp(sizeDp.toFloat())
            return v
        }

        fun updateCircularProgress(view: View, progress: Int) {
            try {
                findMethod(view, "setProgress", Int::class.javaPrimitiveType!!).invoke(view, progress)
            } catch (_: Throwable) {}
        }

        fun createChip(dark: Boolean, text: String, checked: Boolean, onClick: (View) -> Unit): View {
            val v = instantiate("com.coui.appcompat.chip.COUIChip", dark)
            (v as? TextView)?.apply {
                this.text = text
                textSize = 14f
                val primaryText = themeColor("couiColorLabelPrimary", dark, if (dark) 0xE6FFFFFF.toInt() else 0xE6000000.toInt())
                setTextColor(
                    ColorStateList(
                        arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                        intArrayOf(Color.WHITE, primaryText),
                    ),
                )
            }
            try {
                findMethod(v, "setCheckable", Boolean::class.javaPrimitiveType!!).invoke(v, true)
            } catch (_: Throwable) {}
            setChipChecked(v, checked)
            v.minimumHeight = dp(36f)
            v.setOnClickListener { clicked ->
                // External state (Compose selectedIndex) is the single source of truth. CompoundButton
                // toggled itself BEFORE OnClickListener; notify external controller first, then
                // immediately re-assert its target and again next frame after async state arrives.
                onClick(clicked)
                val cb = clicked as? CompoundButton ?: return@setOnClickListener
                val externalTarget = clicked.getTag(CHIP_EXPECTED_CHECKED_TAG) as? Boolean ?: checked
                runCatching {
                    if (cb.isChecked != externalTarget) setChipChecked(clicked, externalTarget)
                    clicked.post {
                        runCatching {
                            val latest = clicked.getTag(CHIP_EXPECTED_CHECKED_TAG) as? Boolean ?: externalTarget
                            val button = clicked as? CompoundButton
                            if (button != null && button.isChecked != latest) setChipChecked(clicked, latest)
                        }
                    }
                }
            }
            return v
        }

        fun setChipChecked(view: View, checked: Boolean) {
            // Remember the externally requested state so the click listener can undo the native
            // self-toggle of an already-checked chip instead of letting it flip off visibly.
            view.setTag(CHIP_EXPECTED_CHECKED_TAG, checked)
            val cb = view as? CompoundButton ?: return
            if (cb.isChecked != checked) cb.isChecked = checked
        }

        // ------------------------------------------------------------------
        // COUI dark/light adaptive alert dialogs (native COUIAlertDialogBuilder first,
        // COUI-styled custom android.app.Dialog fallback that never shows a Material Light frame).
        // ------------------------------------------------------------------

        /**
         * Shows a ColorOS 17-style confirmation dialog adapted to [dark]. Prefers the genuine
         * `com.coui.appcompat.dialog.COUIAlertDialogBuilder(themeContext(dark))`; on any failure
         * falls back to the COUI-styled dark/light custom dialog. [destructive] tints the
         * positive action red in the fallback dialog.
         */
        fun showConfirmDialog(
            hostContext: Context,
            dark: Boolean,
            title: String,
            message: String,
            positiveText: String,
            negativeText: String,
            destructive: Boolean = false,
            onPositive: () -> Unit,
        ) {
            val nativeShown = try {
                openCouiAlertBuilder(hostContext, dark) { builder ->
                    var ok = true
                    if (!invokeDialogText(builder, listOf("setTitle"), title)) ok = false
                    if (!invokeDialogText(builder, listOf("setMessage"), message)) ok = false
                    if (!invokeDialogButton(builder, listOf("setPositiveButton"), positiveText) { onPositive() }) ok = false
                    if (!invokeDialogButton(builder, listOf("setNegativeButton"), negativeText, null)) ok = false
                    ok
                }
            } catch (t: Throwable) {
                android.util.Log.w(TAG, "showConfirmDialog native path failed: $t")
                false
            }
            if (!nativeShown) {
                android.util.Log.i(TAG, "showConfirmDialog fallback COUI-style dialog dark=$dark destructive=$destructive")
                CouiBridge.showCouiFallbackConfirmDialog(
                    hostContext, dark, title, message, positiveText, negativeText, destructive, onPositive,
                )
            }
        }

        /**
         * Shows a ColorOS 17-style single-choice dialog adapted to [dark]. Native
         * `COUIAlertDialogBuilder.setSingleChoiceItems` is attempted first; otherwise the
         * COUI-styled custom dialog is used. Selecting an item dismisses then invokes [onPick].
         */
        fun showSingleChoiceDialog(
            hostContext: Context,
            dark: Boolean,
            title: String,
            items: List<String>,
            checkedIndex: Int,
            onPick: (Int) -> Unit,
        ) {
            val checked = if (items.isEmpty()) 0 else checkedIndex.coerceIn(0, items.size - 1)
            val nativeShown = try {
                if (items.isEmpty()) false else openCouiAlertBuilder(hostContext, dark) { builder ->
                    var ok = invokeDialogText(builder, listOf("setTitle"), title)
                    if (!invokeSingleChoice(builder, items, checked, onPick)) ok = false
                    // Cancel affordance is optional on the native builder; never fail the dialog for it.
                    runCatching { invokeDialogButton(builder, listOf("setNegativeButton"), "取消", null) }
                    ok
                }
            } catch (t: Throwable) {
                android.util.Log.w(TAG, "showSingleChoiceDialog native path failed: $t")
                false
            }
            if (!nativeShown) {
                android.util.Log.i(TAG, "showSingleChoiceDialog fallback COUI-style dialog dark=$dark items=${items.size}")
                CouiBridge.showCouiFallbackSingleChoiceDialog(hostContext, dark, title, items, checked, onPick)
            }
        }

        private fun openCouiAlertBuilder(hostContext: Context, dark: Boolean, configure: (Any) -> Boolean): Boolean {
            val baseThemeCtx = themeContext(dark)
            val ctx = object : android.content.ContextWrapper(baseThemeCtx) {
                override fun getSystemService(name: String): Any? =
                    if (name == Context.WINDOW_SERVICE) hostContext.getSystemService(name)
                    else super.getSystemService(name)
            }
            val cls = loadClass("com.coui.appcompat.dialog.COUIAlertDialogBuilder")
            val ctor = cls.constructors.firstOrNull {
                it.parameterTypes.size == 1 && it.parameterTypes[0].isAssignableFrom(ctx.javaClass)
            } ?: cls.constructors.firstOrNull {
                it.parameterTypes.size == 1 && Context::class.java.isAssignableFrom(it.parameterTypes[0])
            } ?: return false
            val builder = ctor.newInstance(ctx)
            if (!configure(builder)) return false
            val show = cls.methods.firstOrNull { it.name == "show" && it.parameterCount == 0 } ?: return false
            return show.invoke(builder) != null
        }

        private fun invokeDialogText(builder: Any, names: List<String>, value: CharSequence): Boolean {
            for (name in names) {
                val candidates = builder.javaClass.methods.filter { it.name == name && it.parameterCount == 1 }
                for (m in candidates) {
                    val t = m.parameterTypes[0]
                    if (!t.isAssignableFrom(String::class.java)) continue
                    try {
                        m.invoke(builder, value.toString())
                        return true
                    } catch (_: Throwable) {}
                }
            }
            return false
        }

        private fun invokeDialogButton(
            builder: Any,
            names: List<String>,
            text: CharSequence,
            onTap: (() -> Unit)?,
        ): Boolean {
            for (name in names) {
                val candidates = builder.javaClass.methods.filter { it.name == name && it.parameterCount == 2 }
                for (m in candidates) {
                    val t0 = m.parameterTypes[0]
                    val t1 = m.parameterTypes[1]
                    if (!t0.isAssignableFrom(String::class.java) || !t1.isInterface) continue
                    try {
                        val listener = Proxy.newProxyInstance(t1.classLoader ?: javaClass.classLoader, arrayOf(t1)) { proxy, method, args ->
                            when (method.name) {
                                "hashCode" -> System.identityHashCode(proxy)
                                "equals" -> args != null && args.isNotEmpty() && args[0] === proxy
                                "toString" -> "RawJxlCouiDialogListener"
                                else -> {
                                    onTap?.invoke()
                                    null
                                }
                            }
                        }
                        m.invoke(builder, text.toString(), listener)
                        return true
                    } catch (_: Throwable) {}
                }
            }
            return false
        }

        private fun invokeSingleChoice(
            builder: Any,
            items: List<String>,
            checkedIndex: Int,
            onPick: (Int) -> Unit,
        ): Boolean {
            val candidates = builder.javaClass.methods.filter { it.name == "setSingleChoiceItems" && it.parameterCount == 3 }
            for (m in candidates) {
                val t0 = m.parameterTypes[0]
                val t1 = m.parameterTypes[1]
                val t2 = m.parameterTypes[2]
                if (!t0.isArray || !t0.componentType.isAssignableFrom(String::class.java)) continue
                if (t1 != Int::class.javaPrimitiveType && t1 != Integer::class.java) continue
                if (!t2.isInterface) continue
                try {
                    val array = java.lang.reflect.Array.newInstance(t0.componentType, items.size)
                    for (i in items.indices) java.lang.reflect.Array.set(array, i, items[i])
                    val listener = Proxy.newProxyInstance(t2.classLoader ?: javaClass.classLoader, arrayOf(t2)) { proxy, method, args ->
                        when (method.name) {
                            "hashCode" -> System.identityHashCode(proxy)
                            "equals" -> args != null && args.isNotEmpty() && args[0] === proxy
                            "toString" -> "RawJxlCouiDialogListener"
                            else -> {
                                val which = (args?.getOrNull(1) as? Int) ?: -1
                                if (which in items.indices) {
                                    runCatching { (args?.getOrNull(0) as? android.content.DialogInterface)?.dismiss() }
                                    onPick(which)
                                }
                                null
                            }
                        }
                    }
                    m.invoke(builder, array, checkedIndex, listener)
                    return true
                } catch (_: Throwable) {}
            }
            return false
        }

        fun createChipGroup(dark: Boolean, singleSelection: Boolean = true): ViewGroup {
            val v = instantiate("com.coui.appcompat.chip.COUIChipGroup", dark) as ViewGroup
            try {
                findMethod(v, "setSingleSelection", Boolean::class.javaPrimitiveType!!).invoke(v, singleSelection)
            } catch (_: Throwable) {}
            try {
                findMethod(v, "setChipSpacingHorizontal", Int::class.javaPrimitiveType!!).invoke(v, dp(8f))
                findMethod(v, "setChipSpacingVertical", Int::class.javaPrimitiveType!!).invoke(v, dp(8f))
            } catch (_: Throwable) {}
            return v
        }

        fun createCard(dark: Boolean, radiusDp: Float = 16f, bgColor: Int? = null): FrameLayout {
            val v = instantiate("com.coui.appcompat.cardview.COUICardView", dark) as FrameLayout
            try {
                findMethod(v, "setRadius", Float::class.javaPrimitiveType!!).invoke(v, dp(radiusDp).toFloat())
            } catch (_: Throwable) {
                try {
                    findMethod(v, "setCardRoundCornerRadius", Float::class.javaPrimitiveType!!).invoke(v, dp(radiusDp).toFloat())
                } catch (_: Throwable) {}
            }
            val color = bgColor ?: themeColor("couiColorCard", dark, Color.WHITE)
            try {
                findMethod(v, "setCardBackgroundColor", Int::class.javaPrimitiveType!!).invoke(v, color)
            } catch (_: Throwable) {}
            try {
                findMethod(v, "setCardElevation", Float::class.javaPrimitiveType!!).invoke(v, 0f)
            } catch (_: Throwable) {}
            return v
        }

        /**
         * Genuine COUIBottomFloatingNavigationBar (ColorOS 17 floating capsule bar).
         * Items: Triple<iconDrawableResId (from HOST app resources), title, stableItemId>
         */
        fun createBottomFloatingNav(
            dark: Boolean,
            items: List<Triple<Int, String, Int>>,
            selectedId: Int,
            onSelected: (Int) -> Unit,
        ): View {
            val barCls = loadClass("com.coui.appcompat.bottomfloatingnavigationbar.COUIBottomFloatingNavigationBar")
            val bar = barCls.getConstructor(Context::class.java).newInstance(themeContext(dark)) as View

            val itemClsName = "com.coui.appcompat.bottomfloatingnavigationbar.COUIBottomFloatingNavigationBarItem"
            val builderCls = loadClass("$itemClsName\$Builder")
            val builtList = ArrayList<Any>()
            for ((iconRes, title, itemId) in items) {
                val b = builderCls.getConstructor().newInstance()
                val icon: Drawable? = ContextCompat.getDrawable(appContext, iconRes)
                builderCls.getMethod("setId", Int::class.javaPrimitiveType!!).invoke(b, itemId)
                builderCls.getMethod("setTitle", String::class.java).invoke(b, title)
                if (icon != null) {
                    builderCls.getMethod("setIcon", Drawable::class.java).invoke(b, icon)
                }
                val item = builderCls.getMethod("build").invoke(b)
                builtList.add(item!!)
            }
            barCls.getMethod("addItems", List::class.java).invoke(bar, builtList)
            try {
                barCls.getMethod("setDispatchItemClickWhenAlreadySelected", Boolean::class.javaPrimitiveType!!)
                    .invoke(bar, false)
            } catch (_: Throwable) {}

            val setListenerMethod = barCls.methods.first {
                it.name == "setOnItemSelectedListener" && it.parameterCount == 1
            }
            val listenerIface = setListenerMethod.parameterTypes[0]
            val proxy = Proxy.newProxyInstance(
                classLoader,
                arrayOf(listenerIface),
            ) { _, method, args ->
                when (method.name) {
                    "hashCode" -> System.identityHashCode(bar)
                    "equals" -> args != null && args.isNotEmpty() && args[0] === bar
                    "toString" -> "RawJxlCouiNavListenerProxy"
                    else -> {
                        // Signature: onNavigationItemSelected(View view, COUIBottomFloatingNavigationBarItem item, int position)
                        val idxArg = args?.getOrNull(2) as? Int
                        if (idxArg != null && idxArg in items.indices) {
                            onSelected(items[idxArg].third)
                        } else {
                            val itemObj = args?.filterNotNull()?.firstOrNull { a -> a !is View && a !is Int }
                            if (itemObj != null) {
                                val id = readItemId(itemObj)
                                if (id != null) onSelected(id)
                            }
                        }
                    }
                }
                null
            }
            setListenerMethod.invoke(bar, proxy)
            setBottomSelectedItem(bar, selectedId)
            return bar
        }

        private fun readItemId(itemObj: Any): Int? {
            var cls: Class<*>? = itemObj.javaClass
            while (cls != null) {
                try {
                    val f = cls.getDeclaredField("mId")
                    f.isAccessible = true
                    return f.getInt(itemObj)
                } catch (_: Throwable) { cls = cls.superclass }
            }
            return null
        }

        fun setBottomSelectedItem(bar: View, itemId: Int) {
            try {
                bar.javaClass.getMethod("setSelectedItemId", Int::class.javaPrimitiveType!!)
                    .invoke(bar, itemId)
            } catch (t: Throwable) {
                android.util.Log.w(TAG, "setSelectedItemId failed: $t")
            }
        }

        // ------------------------------------------------------------------
        // COUI material state (blur + spotlight), icon circle buttons,
        // and Gallery-style three-part floating accessory navigation bar.
        // ------------------------------------------------------------------

        private var materialLoggedOnce = false
        @Volatile private var materialRegistered = false
        @Volatile private var lastMaterialBlur = false
        @Volatile private var lastMaterialSpotLight = false

        fun materialBlurEnabled(): Boolean = lastMaterialBlur
        fun materialSpotLightEnabled(): Boolean = lastMaterialSpotLight

        /** Acquire COUI system material (blur + spotlight) just like OS Testing does on process start (flags = 3). */
        fun ensureMaterialState(dark: Boolean = true) {
            try {
                val cls = loadClass("com.coui.appcompat.COUIMaterialStateManager")
                val inst = cls.getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null)
                val ctx = themeContext(dark)
                val mUpdate = cls.methods.firstOrNull {
                    (it.name.startsWith("updateState") || it.name == "v") &&
                        it.parameterTypes.size == 2 &&
                        it.parameterTypes[0] == Context::class.java &&
                        it.parameterTypes[1] == Int::class.javaPrimitiveType
                }
                mUpdate?.invoke(inst, ctx, 3)
                if (!materialRegistered && android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                    try {
                        val mReg = cls.methods.firstOrNull {
                            (it.name == "registerMaterialStateObserver") &&
                                it.parameterTypes.size == 2 &&
                                it.parameterTypes[0] == Context::class.java &&
                                it.parameterTypes[1] == Int::class.javaPrimitiveType
                        }
                        mReg?.invoke(inst, ctx, 3)
                        materialRegistered = true
                    } catch (t: Throwable) {
                        android.util.Log.w(TAG, "registerMaterialStateObserver skipped: $t")
                    }
                }
                // Ensure full animation level for material blur within our own process only.
                try {
                    val animField = cls.getDeclaredField("sCurrentAnimLevel").apply { isAccessible = true }
                    val beforeAnim = animField.getInt(null)
                    animField.setInt(null, 2)
                    val lowAnim = cls.getMethod("isLowAnimationLevel").invoke(inst)
                    val canApply = try {
                        val meCls = loadClass("com.coui.appcompat.COUIMaterialEffect")
                        meCls.getDeclaredMethod("canApplyBackgroundRenderEffect").apply { isAccessible = true }.invoke(null)
                    } catch (e: Throwable) { "err:$e" }
                    android.util.Log.i(TAG, "animLevel before=$beforeAnim lowAnim=$lowAnim canApplyBgRE=$canApply")
                } catch (t: Throwable) {
                    android.util.Log.w(TAG, "sCurrentAnimLevel set skipped: $t")
                }
                lastMaterialBlur = try {
                    cls.getMethod("isBlurEffectEnable").invoke(inst) as Boolean
                } catch (_: Throwable) { false }
                lastMaterialSpotLight = try {
                    cls.methods.firstOrNull { it.name.startsWith("getMATERIAL_SPOTLIGHT_ENABLE") }?.invoke(inst) as? Boolean ?: lastMaterialBlur
                } catch (_: Throwable) { lastMaterialBlur }
                if (!materialLoggedOnce) {
                    materialLoggedOnce = true
                    android.util.Log.i(TAG, "COUI material flags=3 -> blur=$lastMaterialBlur spotlight=$lastMaterialSpotLight")
                }
            } catch (t: Throwable) {
                android.util.Log.w(TAG, "ensureMaterialState failed: $t")
            }
        }

        /**
         * Pure ColorOS 17 circular frosted icon button matching bottom floating accessories
         * (`TYPE_FRAMEWORK_BOTTOM_BAR`: exact 27 dark / 247 light native glass + calibrated
         * dual-pole optical rim matching Settings, "+" and CouiLocalGlassLayer 1:1).
         */
        fun createIconCircleButton(
            dark: Boolean,
            iconRes: Int,
            contentDescription: String? = null,
            onClick: () -> Unit,
        ): android.widget.FrameLayout {
            val dPx = appContext.resources.displayMetrics.density
            // Aligned 1:1 with CouiGlassSpecs.forPreset(FLOATING_PANEL, dark) -> 0% jump on last frame!
            val rimTop = if (dark) 0x3AFFFFFF else 0xDCFFFFFF.toInt()
            val rimMid = if (dark) 0x00FFFFFF else 0x0AFFFFFF
            val rimBot = if (dark) 0x30FFFFFF else 0xCCFFFFFF.toInt()
            fun scaleAlpha(argb: Int, factor: Float): Int {
                val a = (((argb ushr 24) and 0xFF) * factor).toInt().coerceIn(0, 255)
                return (argb and 0x00FFFFFF) or (a shl 24)
            }
            val blurSafeFillPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                style = android.graphics.Paint.Style.FILL
                color = if (dark) 0xFF1B1B1B.toInt() else 0xFFF7F7F8.toInt()
            }
            val container = object : android.widget.FrameLayout(appContext) {
                private val bevelRimDrawer = com.imaging.capability.ui.material.BevelRimDrawer()
                override fun onAttachedToWindow() {
                    super.onAttachedToWindow()
                    com.imaging.capability.ui.material.LiquidGlassGyroLight.registerView(this)
                }
                override fun onDetachedFromWindow() {
                    com.imaging.capability.ui.material.LiquidGlassGyroLight.unregisterView(this)
                    super.onDetachedFromWindow()
                }
                private val softPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                    style = android.graphics.Paint.Style.STROKE
                    strokeWidth = 1.9f * dPx
                }
                private val corePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                    style = android.graphics.Paint.Style.STROKE
                    strokeWidth = 0.85f * dPx
                }
                private var shaderH = -1
                private val rectF = android.graphics.RectF()

                override fun onDraw(canvas: android.graphics.Canvas) {
                    if (getTag(TAG_BLUR_SAFE_FALLBACK) == true) {
                        val w = width.toFloat()
                        val h = height.toFloat()
                        if (w > 2f && h > 2f) {
                            canvas.drawOval(0f, 0f, w, h, blurSafeFillPaint)
                        }
                    }
                    super.onDraw(canvas)
                }

                override fun dispatchDraw(canvas: android.graphics.Canvas) {
                    super.dispatchDraw(canvas)
                    val w = width.toFloat()
                    val h = height.toFloat()
                    if (w <= 2f || h <= 2f) return
                    if (bevelRimDrawer.draw(
                            canvas = canvas,
                            left = 0f,
                            top = 0f,
                            right = w,
                            bottom = h,
                            cornerRadius = minOf(w, h) * 0.5f,
                            widthPx = 2.2f * dPx,
                            topColor = androidx.compose.ui.graphics.Color(rimTop),
                            midColor = androidx.compose.ui.graphics.Color(rimMid),
                            botColor = androidx.compose.ui.graphics.Color(rimBot),
                            alphaScale = 1f,
                        )
                    ) {
                        return
                    }
                    if (shaderH != height) {
                        shaderH = height
                        softPaint.shader = android.graphics.LinearGradient(
                            0f, 0f, 0f, h,
                            intArrayOf(
                                scaleAlpha(rimTop, 0.42f),
                                scaleAlpha(rimMid, 0.42f),
                                scaleAlpha(rimMid, 0.42f),
                                scaleAlpha(rimMid, 0.42f),
                                scaleAlpha(rimBot, 0.42f),
                            ),
                            floatArrayOf(0f, 0.26f, 0.50f, 0.74f, 1f),
                            android.graphics.Shader.TileMode.CLAMP,
                        )
                        corePaint.shader = android.graphics.LinearGradient(
                            0f, 0f, 0f, h,
                            intArrayOf(
                                scaleAlpha(rimTop, 0.68f),
                                scaleAlpha(rimMid, 0.68f),
                                scaleAlpha(rimMid, 0.68f),
                                scaleAlpha(rimMid, 0.68f),
                                scaleAlpha(rimBot, 0.68f),
                            ),
                            floatArrayOf(0f, 0.22f, 0.50f, 0.78f, 1f),
                            android.graphics.Shader.TileMode.CLAMP,
                        )
                    }
                    val softInset = softPaint.strokeWidth * 0.5f
                    rectF.set(softInset, softInset, w - softInset, h - softInset)
                    canvas.drawOval(rectF, softPaint)
                    val coreInset = corePaint.strokeWidth * 0.5f
                    rectF.set(coreInset, coreInset, w - coreInset, h - coreInset)
                    canvas.drawOval(rectF, corePaint)
                }
            }
            container.setWillNotDraw(false)
            container.minimumWidth = dp(48f)
            container.minimumHeight = dp(48f)
            container.isClickable = true
            container.isFocusable = true
            container.contentDescription = contentDescription
            container.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            container.setOnClickListener { onClick() }
            container.setOnTouchListener { v, ev ->
                when (ev.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> {
                        v.animate().cancel()
                        v.animate().scaleX(0.92f).scaleY(0.92f).setDuration(110L).start()
                    }
                    android.view.MotionEvent.ACTION_UP,
                    android.view.MotionEvent.ACTION_CANCEL,
                    -> {
                        v.animate().cancel()
                        v.animate().scaleX(1f).scaleY(1f).setDuration(180L).start()
                    }
                }
                false
            }
            try {
                ColorOSMaterial.applyOfficialMaterial(
                    view = container,
                    bridge = this,
                    darkForPalette = dark,
                    blurType = ColorOSMaterial.BLUR_BOTTOM_BAR,
                    radiusPx = dp(24f).toFloat(),
                    strokeType = null,
                    enableMetaball = false,
                )
                ColorOSMaterial.clearEdge(container)
                ColorOSMaterial.clearShadow(container)
                // Shadow is drawn cleanly behind GalleryIconCircle by our zero-banding GPU SDF
                // Gaussian shadow shader (zero HWUI elevation / ColorOS shadow stacking).
                container.elevation = 0f
                container.translationZ = 0f
            } catch (_: Throwable) {}

            val iconSize = dp(22f)
            val iv = android.widget.ImageView(appContext)
            iv.scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
            iv.setPadding(0, 0, 0, 0)
            iv.isClickable = false
            iv.isFocusable = false
            iv.contentDescription = null
            iv.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            val tint = themeColor("couiColorLabelPrimary", dark, if (dark) 0xE6FFFFFF.toInt() else 0xE6000000.toInt())
            ContextCompat.getDrawable(appContext, iconRes)?.mutate()?.let { d ->
                androidx.core.graphics.drawable.DrawableCompat.setTint(d, tint)
                iv.setImageDrawable(d)
            }
            container.addView(
                iv,
                android.widget.FrameLayout.LayoutParams(iconSize, iconSize, android.view.Gravity.CENTER),
            )
            return container
        }

        /**
         * Updates the corner radius and native OplusMaterial bounds/edge of a button created by
         * [createIconCircleButton] so both the outer frosted container and inner COUIButton track
         * a morphing rounded-rectangle silhouette pixel-for-pixel without circle-inside-rect edges.
         */
        fun updateIconCircleMorphShape(
            container: android.widget.FrameLayout,
            widthPx: Int,
            heightPx: Int,
            cornerPx: Float,
            dark: Boolean,
        ) {
            val w = widthPx.coerceAtLeast(2)
            val h = heightPx.coerceAtLeast(2)
            val maxR = minOf(w, h) * 0.5f
            val r = cornerPx.coerceIn(0f, maxR)
            val isCircle = kotlin.math.abs(w - h) <= 10 && r >= maxR - 6f
            // Use pure circular-arc corner weight (0f) + clipToOutline=true so OplusMaterial,
            // inner COUIButton fill, and Compose's PageClip(Outline.Rounded) share the EXACT same
            // corner curve on every morph frame (zero G2-squircle corner protrusion & zero snap).
            if (!container.clipToOutline) container.clipToOutline = true
            ColorOSMaterial.applyBaseRectSize(container, w, h)
            ColorOSMaterial.updateFrostedCorner(container, r, g2CornerWeight = 0f)
            val desiredEdgeType = if (isCircle) {
                ColorOSMaterial.EDGE_TYPE_CIRCLE
            } else {
                ColorOSMaterial.EDGE_TYPE_RECTANGLE
            }
            val edgeAlpha = if (dark) 0.76f else 0.24f
            ColorOSMaterial.applyEdgeIfChanged(container, desiredEdgeType, edgeAlpha, lineWidthPx = 2.2f)
            val raw = if (container.childCount > 0) container.getChildAt(0) else null
            if (raw != null) {
                val radiusArg = if (isCircle) -1 else kotlin.math.round(r).toInt().coerceAtLeast(0)
                val radiusFloat = if (isCircle) -1f else r
                val prevR = raw.getTag(0x7E13A190) as? Float
                if (prevR == null || kotlin.math.abs(prevR - radiusFloat) >= 0.5f) {
                    raw.setTag(0x7E13A190, radiusFloat)
                    try {
                        findMethod(raw, "setDrawableRadius", Int::class.javaPrimitiveType!!).invoke(raw, radiusArg)
                    } catch (_: Throwable) {}
                    try {
                        findFieldInHierarchy(raw.javaClass, "mRadius")?.setFloat(raw, radiusFloat)
                    } catch (_: Throwable) {}
                    raw.invalidate()
                }
            }
        }

        private fun newBuilderItem(iconRes: Int, title: String, id: Int, tintColor: Int): Any {
            val itemClsName = "com.coui.appcompat.bottomfloatingnavigationbar.COUIBottomFloatingNavigationBarItem"
            val builderCls = loadClass("$itemClsName\$Builder")
            val b = builderCls.getConstructor().newInstance()
            val icon: Drawable? = ContextCompat.getDrawable(appContext, iconRes)?.mutate()
            if (icon != null) {
                androidx.core.graphics.drawable.DrawableCompat.setTint(icon, tintColor)
            }
            builderCls.getMethod("setId", Int::class.javaPrimitiveType!!).invoke(b, id)
            builderCls.getMethod("setTitle", String::class.java).invoke(b, title)
            if (icon != null) {
                builderCls.getMethod("setIcon", Drawable::class.java).invoke(b, icon)
            }
            return builderCls.getMethod("build").invoke(b)!!
        }

        private fun proxyListener(iface: Class<*>, host: Any, onCall: (Method, Array<out Any?>?) -> Unit): Any {
            return Proxy.newProxyInstance(classLoader, arrayOf(iface)) { _, method, args ->
                when (method.name) {
                    "hashCode" -> System.identityHashCode(host)
                    "equals" -> args != null && args.isNotEmpty() && args[0] === host
                    "toString" -> "RawJxlCouiListenerProxy"
                    else -> {
                        onCall(method, args)
                        null
                    }
                }
            }
        }

        private fun findFieldInHierarchy(cls: Class<*>, name: String): java.lang.reflect.Field? {
            var c: Class<*>? = cls
            while (c != null) {
                try {
                    return c.getDeclaredField(name).apply { isAccessible = true }
                } catch (_: Throwable) {
                    c = c.superclass
                }
            }
            return null
        }

        private fun callFirst(target: Any, names: List<String>, vararg args: Any?): Boolean {
            for (name in names) {
                try {
                    val candidates = target.javaClass.methods.filter { it.name == name && it.parameterCount == args.size }
                    for (m in candidates) {
                        try {
                            m.invoke(target, *args)
                            return true
                        } catch (_: IllegalArgumentException) {
                            // try next overload
                        }
                    }
                } catch (_: Throwable) {}
            }
            return false
        }

        fun createGalleryBottomBar(
            dark: Boolean,
            selectedIndex: Int,
            onTabSelected: (Int) -> Unit,
            onImportClick: () -> Unit,
            onSettingsClick: () -> Unit = {},
            onImportLongPress: () -> Unit = {},
        ): GalleryBottomBarHost {
            ensureMaterialState(dark)
            val primary = themeColor("couiColorPrimary", dark, 0xFF1A8CFF.toInt())
            val labelSecondary = themeColor("couiColorLabelSecondary", dark, if (dark) 0x99FFFFFF.toInt() else 0x8A000000.toInt())
            val labelPrimary = themeColor("couiColorLabelPrimary", dark, if (dark) 0xE6FFFFFF.toInt() else 0xE6000000.toInt())
            val ctx = themeContext(dark)

            val hostRef = arrayOfNulls<GalleryBottomBarHost>(1)
            val dispatchTabSelected: (Int) -> Unit = { pos ->
                hostRef[0]?.markNativeTabSelected(pos)
                onTabSelected(pos)
            }
            var bar: View? = null
            var isAccessoryBar = false
            try {
                val cls = loadClass("com.coui.appcompat.bottomfloatingaccessorynavigationbar.COUIBottomFloatingAccessoryNavigationBar")
                val v = cls.getConstructor(Context::class.java).newInstance(ctx) as View
                val centerItems = listOf(
                    Triple(R_ICON_CONVERT, "转换", 0),
                    Triple(if (selectedIndex == 1) R_ICON_RESULT_SELECTED else R_ICON_RESULT, "结果", 1),
                )
                val built = ArrayList<Any>()
                for ((iconRes, title, id) in centerItems) {
                    built.add(newBuilderItem(iconRes, title, id, labelSecondary))
                }
                cls.getMethod("addItems", List::class.java).invoke(v, built)
                try {
                    callFirst(v, listOf("setDispatchItemClickWhenAlreadySelected"), true)
                } catch (_: Throwable) {}

                val selMethod = cls.methods.first { it.name == "setOnItemSelectedListener" && it.parameterCount == 1 }
                val proxy = proxyListener(selMethod.parameterTypes[0], v) { _, args ->
                    val pos = args?.getOrNull(2) as? Int
                    if (pos != null && pos in 0..1) {
                        dispatchTabSelected(pos)
                    }
                }
                selMethod.invoke(v, proxy)

                // Left circular accessory: expandable Settings space
                try {
                    val settingsIcon = ContextCompat.getDrawable(appContext, R_ICON_SETTINGS)?.mutate()
                    if (settingsIcon != null) {
                        androidx.core.graphics.drawable.DrawableCompat.setTint(settingsIcon, labelSecondary)
                        cls.getMethod("setStartAccessoryDrawable", Drawable::class.java).invoke(v, settingsIcon)
                    }
                    val startListener = cls.methods.first {
                        it.name == "setOnStartAccessoryClickListener" && it.parameterCount == 1
                    }
                    val lp = proxyListener(startListener.parameterTypes[0], v) { _, _ ->
                        onSettingsClick()
                    }
                    startListener.invoke(v, lp)
                } catch (t: Throwable) {
                    android.util.Log.w(TAG, "start accessory setup failed: $t")
                }

                // Right circular accessory: unified frosted glass "+" import button
                try {
                    val addIcon = ContextCompat.getDrawable(appContext, R_ICON_ADD)?.mutate()
                    if (addIcon != null) {
                        androidx.core.graphics.drawable.DrawableCompat.setTint(addIcon, labelSecondary)
                        cls.getMethod("setEndAccessoryDrawable", Drawable::class.java).invoke(v, addIcon)
                    }
                    val endListener = cls.methods.first {
                        it.name == "setOnEndAccessoryClickListener" && it.parameterCount == 1
                    }
                    val lp = proxyListener(endListener.parameterTypes[0], v) { _, _ ->
                        onImportClick()
                    }
                    endListener.invoke(v, lp)
                } catch (t: Throwable) {
                    android.util.Log.w(TAG, "end accessory setup failed: $t")
                }

                // Title color state list (selected = theme primary, default = labelSecondary)
                try {
                    val csl = ColorStateList(
                        arrayOf(
                            intArrayOf(android.R.attr.state_selected),
                            intArrayOf(android.R.attr.state_checked),
                            intArrayOf(),
                        ),
                        intArrayOf(primary, primary, labelSecondary),
                    )
                    cls.getMethod("setItemsTitleTextColor", ColorStateList::class.java).invoke(v, csl)
                } catch (_: Throwable) {}

                // Activate both circular accessories immediately (no expansion animation).
                try {
                    cls.getMethod("showStartAccessoryView", Boolean::class.javaPrimitiveType).invoke(v, false)
                } catch (t: Throwable) {
                    android.util.Log.w(TAG, "showStartAccessoryView failed: $t")
                }
                try {
                    cls.getMethod("showEndAccessoryView", Boolean::class.javaPrimitiveType).invoke(v, false)
                } catch (t: Throwable) {
                    android.util.Log.w(TAG, "showEndAccessoryView failed: $t")
                }

                bar = v
                isAccessoryBar = true
            } catch (t: Throwable) {
                android.util.Log.w(TAG, "Accessory bottom bar unavailable, fallback to COUIBottomFloatingNavigationBar: $t")
            }

            if (bar == null) {
                val v = createBottomFloatingNav(
                    dark = dark,
                    items = listOf(
                        Triple(R_ICON_CONVERT, "转换", 0),
                        Triple(if (selectedIndex == 1) R_ICON_RESULT_SELECTED else R_ICON_RESULT, "结果", 1),
                    ),
                    selectedId = selectedIndex,
                    onSelected = { id -> dispatchTabSelected(id) },
                )
                bar = v
            }

            return GalleryBottomBarHost(
                hostContext = appContext,
                bar = bar,
                bridge = this,
                dark = dark,
                isAccessoryBar = isAccessoryBar,
                initialSelected = selectedIndex,
                onTabSelected = onTabSelected,
                onImportLongPress = onImportLongPress,
            ).also { hostRef[0] = it }
        }

        private val R_ICON_CONVERT get() = com.imaging.capability.R.drawable.ic_tab_convert
        private val R_ICON_TASK get() = com.imaging.capability.R.drawable.ic_tab_task
        internal val R_ICON_RESULT get() = com.imaging.capability.R.drawable.ic_tab_result
        internal val R_ICON_RESULT_SELECTED get() = com.imaging.capability.R.drawable.ic_tab_result_selected
        private val R_ICON_ABOUT get() = com.imaging.capability.R.drawable.ic_tab_about
        private val R_ICON_SETTINGS get() = com.imaging.capability.R.drawable.ic_nav_tune
        private val END_ICON_COLOR: Int get() = 0xFF1A1A1A.toInt()
        private val R_ICON_ADD get() = com.imaging.capability.R.drawable.ic_nav_add

        private fun invokeHierNoArg(target: Any, name: String): Boolean {
            var cls: Class<*>? = target.javaClass
            while (cls != null) {
                try {
                    val m = cls.getDeclaredMethod(name)
                    m.isAccessible = true
                    m.invoke(target)
                    return true
                } catch (_: NoSuchMethodException) {
                    cls = cls.superclass
                } catch (t: Throwable) {
                    android.util.Log.w(TAG, "invokeHier $name failed: ${t.cause ?: t}")
                    return false
                }
            }
            return false
        }

        internal fun tintBottomBarMaterial(bar: View, dark: Boolean, isAccessoryBar: Boolean) {
            ensureMaterialState(dark)
            val primary = themeColor("couiColorPrimary", dark, 0xFF1A8CFF.toInt())
            val r = Color.red(primary) / 255f
            val g = Color.green(primary) / 255f
            val b = Color.blue(primary) / 255f
            callFirst(bar, listOf("setIsDrawableMaterialEffect"), true)

            val menuView = if (isAccessoryBar) {
                try { bar.javaClass.getMethod("getMenuView").invoke(bar) as? View } catch (_: Throwable) { null }
            } else null
                ?: findFieldInHierarchy(bar.javaClass, "mMenuView")?.get(bar) as? View

            menuView?.let { mv ->
                try { findFieldInHierarchy(mv.javaClass, "mIsDrawableMaterialEffect")?.setBoolean(mv, true) } catch (_: Throwable) {}
                try {
                    val stateCls = loadClass("com.coui.appcompat.bottomfloatingnavigationbar.BaseBottomFloatingMenuView\$MaterialEffectState")
                    val forceEnum = stateCls.getField("FORCE_ENABLE").get(null)
                    val intVal = stateCls.getMethod("getValue").invoke(forceEnum) as Int
                    val f = findFieldInHierarchy(mv.javaClass, "mUseMaterialEffectAttr")
                    if (f != null) {
                        if (f.type == Int::class.javaPrimitiveType) f.setInt(mv, intVal) else f.set(mv, forceEnum)
                    }
                } catch (_: Throwable) {}
                try { callFirst(mv, listOf("setIsDrawableMaterialEffect"), true) } catch (_: Throwable) {}
                // Refresh material blur + stroke appearance via hierarchy methods (declared on BaseBottomFloatingMenuView).
                invokeHierNoArg(mv, "refreshThemeAppearance")
                val updatedBlur = invokeHierNoArg(mv, "updateBlurEffect")
                // Replace cached fallback & transparent background drawables so no code path can re-apply #ff333333.
                val clearDrawable = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
                try {
                    findFieldInHierarchy(mv.javaClass, "mPanelFallbackOverlayDrawable")?.set(mv, clearDrawable)
                } catch (_: Throwable) {}
                try {
                    findFieldInHierarchy(mv.javaClass, "mTransparentBackgroundDrawable")?.set(mv, clearDrawable)
                } catch (_: Throwable) {}
                styleSpotLightOnMenuView(mv, r, g, b, dark)
                try {
                    val spot = findFieldInHierarchy(mv.javaClass, "mSpotLightEffectDrawable")?.get(mv)
                    if (spot is Drawable) spot.alpha = 0
                } catch (_: Throwable) {}
                mv.background = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
                // Strip ColorOS native material shadow & native edge params so GalleryBottomBarHost
                // draws our unified BevelRimDrawer & MetaballBridgeDrawer (0% last-frame rim jump
                // during open/close animations + inner rim completely vanishes during metaball merge!).
                clearNativeElevationShadow(mv)
                ColorOSMaterial.clearShadow(mv)
                ColorOSMaterial.clearEdge(mv)
                mv.invalidate()
                applyNativeBlurToView(mv, dark)
                clearNativeElevationShadow(mv)
                ColorOSMaterial.clearShadow(mv)
                ColorOSMaterial.clearEdge(mv)
                android.util.Log.i(TAG, "Bottom bar material applied: blurEnabled=${materialBlurEnabled()} updateBlur=$updatedBlur bg=${mv.background?.javaClass?.simpleName}")
            }

            // Both left Settings and right "+" circles use identical ColorOS 17 native
            // TYPE_FRAMEWORK_BOTTOM_BAR frosted glass with spotlight off at rest.
            if (isAccessoryBar) {
                for (getter in listOf("getStartAccessoryView", "getEndAccessoryView")) {
                    try {
                        val av = bar.javaClass.getMethod(getter).invoke(bar) as? View
                        if (av != null) {
                            av.contentDescription = if (getter == "getEndAccessoryView") "添加照片" else "设置"
                            av.isFocusable = true
                            invokeHierNoArg(av, "initMaterialAppearance")
                            invokeHierNoArg(av, "updateBlurEffect")
                            // Do NOT call updateStrokeEffect: GalleryBottomBarHost renders our
                            // unified BevelRimDrawer & MetaballBridgeDrawer rim with 0% jump!
                            styleSpotLightOnMenuView(av, r, g, b, dark)
                            try {
                                val spot = findFieldInHierarchy(av.javaClass, "mSpotLightEffectDrawable")?.get(av)
                                if (spot is Drawable) spot.alpha = 0
                            } catch (_: Throwable) {}
                            clearNativeElevationShadow(av)
                            applyNativeBlurToView(av, dark)
                            clearNativeElevationShadow(av)
                            ColorOSMaterial.clearShadow(av)
                            ColorOSMaterial.clearEdge(av)
                            av.invalidate()
                        }
                    } catch (t: Throwable) {
                        android.util.Log.w(TAG, "accessory material setup failed: $t")
                    }
                }
            }
            clearNativeElevationShadow(bar)
            ColorOSMaterial.clearShadow(bar)
        }

        private fun clearNativeElevationShadow(v: View) {
            v.elevation = 0f
            v.translationZ = 0f
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                v.outlineAmbientShadowColor = Color.TRANSPARENT
                v.outlineSpotShadowColor = Color.TRANSPARENT
            }
            runCatching {
                val oplusViewCls = Class.forName("com.oplus.view.OplusView")
                val ov = oplusViewCls.getConstructor(View::class.java).newInstance(v)
                oplusViewCls.getMethod(
                    "setOverrideLightSourceGeometry",
                    Float::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                ).invoke(ov, -1f, 0, 0, 0, -1)
            }
            // Also clear ColorOS 17 caustic outline shadow (BaseBottomFloatingMenuView.setCausticShadowEffect)
            // which otherwise remains frozen in place when dragging the center floating capsule!
            runCatching {
                val utilCls = Class.forName("com.oplus.view.material.OplusMaterialUtil")
                utilCls.getMethod("setOutlineCausticShadowColor", View::class.java, Int::class.javaPrimitiveType)
                    .invoke(null, v, 0)
            }
        }

        internal fun applyNativeBlurToView(
            target: View,
            dark: Boolean,
            typeName: String = "TYPE_FRAMEWORK_BOTTOM_BAR",
            cornerRadiusPx: Float? = null,
        ): Boolean {
            try {
                val ctx = themeContext(dark)
                val beCls = loadClass("com.coui.appcompat.COUIMaterialBlurEffect")
                val compField = beCls.getField("Companion").get(null)
                val typeCls = loadClass("com.coui.appcompat.COUIMaterialBlurEffect\$BlurEffectType")
                val typeEnum = typeCls.getField(typeName).get(null)
                val mGet = compField.javaClass.methods.firstOrNull {
                    it.name.startsWith("getBlurParamsByType") && it.parameterTypes.size == 2
                } ?: throw IllegalStateException("getBlurParamsByType not found")
                val params = mGet.invoke(compField, ctx, typeEnum)
                val pc = params.javaClass
                val radius = (pc.getMethod("getBlurRadius", Context::class.java).invoke(params, ctx) as Number).toFloat()
                val c1 = pc.getMethod("getColorLayer1", Context::class.java).invoke(params, ctx) as Int
                val b1 = pc.getMethod("getBlendModeLayer1").invoke(params) as android.graphics.BlendMode
                val c2 = pc.getMethod("getColorLayer2", Context::class.java).invoke(params, ctx) as Int
                val b2 = pc.getMethod("getBlendModeLayer2").invoke(params) as android.graphics.BlendMode
                val blur = android.graphics.RenderEffect.createBlurEffect(
                    radius.coerceAtLeast(1f), radius.coerceAtLeast(1f), android.graphics.Shader.TileMode.MIRROR,
                )
                val r1 = android.graphics.RenderEffect.createColorFilterEffect(
                    android.graphics.BlendModeColorFilter(c1, b1), blur,
                )
                val r2 = android.graphics.RenderEffect.createColorFilterEffect(
                    android.graphics.BlendModeColorFilter(c2, b2), r1,
                )
                val ovCls = Class.forName("com.oplus.view.OplusViewBackgroundRenderEffect")
                ColorOSMaterial.cacheBackdropRenderEffect(target, r2)
                if (target.getTag(TAG_BLUR_SAFE_ACTIVE) != true) {
                    ovCls.getMethod(
                        "setBackgroundRenderEffect",
                        android.graphics.RenderEffect::class.java,
                        View::class.java,
                    ).invoke(null, r2, target)
                }
                target.setRenderEffect(null) // background render effect, not foreground render effect

                // Inner bounds + smooth corners for material effect
                val w = target.width.coerceAtLeast(1)
                val h = target.height.coerceAtLeast(1)
                val rect = android.graphics.Rect(0, 0, w, h)
                var setBase = "skip"
                var setCorner = "skip"
                try {
                    val baseCls = Class.forName("com.oplus.view.material.OplusMaterialBaseParams")
                    val base = baseCls.getConstructor(Int::class.javaPrimitiveType, android.graphics.Rect::class.java)
                        .newInstance(0, rect)
                    val utilCls = Class.forName("com.oplus.view.material.OplusMaterialUtil")
                    setBase = utilCls.getMethod("setBaseParams", View::class.java, baseCls).invoke(null, target, base).toString()
                } catch (e: Throwable) {
                    setBase = "err:$e"
                }
                try {
                    val cornerCls = Class.forName("com.oplus.view.material.OplusMaterialCornerParams")
                    val corner = cornerCls.getConstructor(Float::class.javaPrimitiveType, Float::class.javaPrimitiveType)
                        .newInstance(cornerRadiusPx ?: (h / 2f), 2.0f)
                    val utilCls = Class.forName("com.oplus.view.material.OplusMaterialUtil")
                    setCorner = utilCls.getMethod("setCornerParams", View::class.java, cornerCls).invoke(null, target, corner).toString()
                } catch (e: Throwable) {
                    setCorner = "err:$e"
                }
                val clearDrawable = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
                try { findFieldInHierarchy(target.javaClass, "mPanelFallbackOverlayDrawable")?.set(target, clearDrawable) } catch (_: Throwable) {}
                try { findFieldInHierarchy(target.javaClass, "mTransparentBackgroundDrawable")?.set(target, clearDrawable) } catch (_: Throwable) {}
                target.background = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
                target.invalidate()
                android.util.Log.d(TAG, "applyNativeBlurToView ${target.javaClass.simpleName} wh=${w}x${h} corner=${cornerRadiusPx} wt=2.0 r=$radius c1=${Integer.toHexString(c1)} c2=${Integer.toHexString(c2)} base=$setBase corner=$setCorner")
                // RenderNode rejects base/corner params while the view is not attached/laid out yet or
                // right after a RenderEffect rebuild. Report failure so the caller retries: keeping
                // failed G2 params silently leaves the native blur mask at its default smooth
                // superellipse ("stadium") instead of the requested rounded rectangle.
                val baseOk = setBase == "true"
                val cornerOk = setCorner == "true"
                return if (setBase == "skip" && setCorner == "skip") true else (baseOk && cornerOk)
            } catch (t: Throwable) {
                android.util.Log.w(TAG, "applyNativeBlurToView failed on ${target.javaClass.simpleName}: $t")
                return false
            }
        }

        private fun styleSpotLightOnMenuView(v: View, r: Float, g: Float, b: Float, dark: Boolean) {
            try {
                var spot = findFieldInHierarchy(v.javaClass, "mSpotLightEffectDrawable")?.get(v)
                if (spot == null) {
                    v.javaClass.declaredMethods.firstOrNull { it.name == "initTouchEffectDrawable" && it.parameterCount == 0 }
                        ?.apply { isAccessible = true }?.invoke(v)
                    spot = findFieldInHierarchy(v.javaClass, "mSpotLightEffectDrawable")?.get(v)
                }
                if (spot != null) {
                    configureSpotDrawable(spot, r, g, b, dark, setType = false)
                }
            } catch (_: Throwable) {}
        }

        internal fun configureSpotDrawable(spot: Any, r: Float, g: Float, b: Float, dark: Boolean, setType: Boolean) {
            try {
                if (setType) {
                    val typeCls = loadClass("com.coui.appcompat.spotlight.COUISpotLightEffect\$SpotLightType")
                    val enumVal = typeCls.getField("TYPE_BOTTOM_NAVIGATION").get(null)
                    spot.javaClass.getMethod("setSpotLightType", Context::class.java, typeCls)
                        .invoke(spot, themeContext(dark), enumVal)
                }
            } catch (t: Throwable) {
                android.util.Log.w(TAG, "setSpotLightType failed: $t")
            }
            spot.javaClass.getMethod(
                "setLightColor",
                Float::class.javaPrimitiveType,
                Float::class.javaPrimitiveType,
                Float::class.javaPrimitiveType,
            ).invoke(spot, r, g, b)
        }

        internal fun findViewField(target: Any, name: String) = findFieldInHierarchy(target.javaClass, name)
        internal fun callNoArg(target: Any, name: String): Any? {
            val m = target.javaClass.methods.firstOrNull { it.name == name && it.parameterCount == 0 }
                ?: target.javaClass.declaredMethods.firstOrNull { it.name == name && it.parameterCount == 0 }?.apply { isAccessible = true }
            return m?.invoke(target)
        }
    }

    private const val TAG_BLUR_SAFE_ACTIVE = 0x7E13B202
    private const val TAG_BLUR_SAFE_FALLBACK = 0x7E13B203

    /**
     * Suspends native `OplusViewBackgroundRenderEffect` on a circle button (e.g. `(i)`) while an
     * ancestor foreground blur `RenderEffect` is active so HWUI never samples transparent black.
     * When [paintFallbackFill] is false, the caller renders real live-backdrop frosted glass behind
     * the button (so scrolled content behind `(i)` refracts truthfully through the glass!).
     */
    fun setIconCircleBlurSafeMode(view: View?, active: Boolean, paintFallbackFill: Boolean = true) {
        val v = view ?: return
        val prev = (v.getTag(TAG_BLUR_SAFE_ACTIVE) == true)
        val prevFb = (v.getTag(TAG_BLUR_SAFE_FALLBACK) == true)
        if (prev == active && prevFb == (active && paintFallbackFill)) return
        v.setTag(TAG_BLUR_SAFE_ACTIVE, active)
        v.setTag(TAG_BLUR_SAFE_FALLBACK, active && paintFallbackFill)
        ColorOSMaterial.setBackdropRenderEffectSuspended(v, active)
        v.invalidate()
    }

    // ------------------------------------------------------------------
    // Bridge-null-safe COUI-style dialogs (same contract as Bridge.show*Dialog).
    // ------------------------------------------------------------------

    fun showConfirmDialog(
        hostContext: Context,
        bridge: Bridge?,
        dark: Boolean,
        title: String,
        message: String,
        positiveText: String,
        negativeText: String,
        destructive: Boolean = false,
        onPositive: () -> Unit,
    ) {
        if (bridge != null) {
            bridge.showConfirmDialog(hostContext, dark, title, message, positiveText, negativeText, destructive, onPositive)
        } else {
            showCouiFallbackConfirmDialog(hostContext, dark, title, message, positiveText, negativeText, destructive, onPositive)
        }
    }

    fun showConfirmDialog(
        hostContext: Context,
        dark: Boolean,
        title: String,
        message: String,
        positiveText: String,
        negativeText: String,
        destructive: Boolean = false,
        onPositive: () -> Unit,
    ) {
        showConfirmDialog(hostContext, obtain(hostContext), dark, title, message, positiveText, negativeText, destructive, onPositive)
    }

    fun showSingleChoiceDialog(
        hostContext: Context,
        bridge: Bridge?,
        dark: Boolean,
        title: String,
        items: List<String>,
        checkedIndex: Int,
        onPick: (Int) -> Unit,
    ) {
        if (bridge != null) {
            bridge.showSingleChoiceDialog(hostContext, dark, title, items, checkedIndex, onPick)
        } else {
            showCouiFallbackSingleChoiceDialog(hostContext, dark, title, items, checkedIndex, onPick)
        }
    }

    fun showSingleChoiceDialog(
        hostContext: Context,
        dark: Boolean,
        title: String,
        items: List<String>,
        checkedIndex: Int,
        onPick: (Int) -> Unit,
    ) {
        showSingleChoiceDialog(hostContext, obtain(hostContext), dark, title, items, checkedIndex, onPick)
    }

    private fun couiDialogCard(context: Context, dark: Boolean, radiusPx: Float): android.widget.LinearLayout {
        val density = context.resources.displayMetrics.density
        val strokePx = kotlin.math.round(density).toInt().coerceAtLeast(1)
        return android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            background = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
                if (dark) intArrayOf(0xD423262E.toInt(), 0xE217191F.toInt())
                else intArrayOf(0xE8FAFBFD.toInt(), 0xF2F0F2F7.toInt()),
            ).apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                cornerRadius = radiusPx
                setStroke(strokePx, if (dark) 0x38FFFFFF else 0xD8FFFFFF.toInt())
            }
        }
    }

    private fun couiDialogTitle(context: Context, dark: Boolean, title: String): TextView = TextView(context).apply {
        text = title
        setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 17f)
        setTextColor(if (dark) 0xFFF5F5F7.toInt() else 0xFF1A1A1C.toInt())
        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        includeFontPadding = false
        maxLines = 2
        ellipsize = android.text.TextUtils.TruncateAt.END
    }

    private fun couiDialogButton(context: Context, text: String, color: Int, dark: Boolean, onClick: () -> Unit): TextView {
        val density = context.resources.displayMetrics.density
        fun dp(v: Float): Int = (v * density + 0.5f).toInt()
        return TextView(context).apply {
            this.text = text
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(color)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            gravity = android.view.Gravity.CENTER
            minHeight = dp(48f)
            minWidth = dp(64f)
            setPadding(dp(16f), 0, dp(16f), 0)
            isClickable = true
            isFocusable = true
            background = android.graphics.drawable.RippleDrawable(
                ColorStateList.valueOf(if (dark) 0x33FFFFFF else 0x1F000000),
                null,
                null,
            )
            setOnClickListener { onClick() }
        }
    }

    private fun presentCouiDialog(dialog: android.app.Dialog, hostContext: Context, dark: Boolean, card: View) {
        val density = hostContext.resources.displayMetrics.density
        fun dp(v: Float): Int = (v * density + 0.5f).toInt()
        val outer = FrameLayout(hostContext).apply {
            setPadding(dp(22f), dp(24f), dp(22f), dp(24f))
            addView(card, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        }
        dialog.setContentView(outer)
        dialog.setCanceledOnTouchOutside(true)
        dialog.setCancelable(true)
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        dialog.show()
        dialog.window?.let { w ->
            w.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            w.addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            w.setDimAmount(if (dark) 0.52f else 0.28f)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                runCatching {
                    w.addFlags(android.view.WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
                    w.attributes = w.attributes.apply {
                        blurBehindRadius = dp(24f).coerceIn(24, 64)
                    }
                    w.setBackgroundBlurRadius(dp(20f).coerceIn(20, 48))
                }
            }
            w.setLayout(android.view.WindowManager.LayoutParams.MATCH_PARENT, android.view.WindowManager.LayoutParams.WRAP_CONTENT)
        }
        // Smooth elastic entrance on fallback Dialog card (respects system animation settings).
        if (android.animation.ValueAnimator.areAnimatorsEnabled()) {
            card.alpha = 0f
            card.scaleX = 0.88f
            card.scaleY = 0.88f
            card.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(230L)
                .setInterpolator(android.view.animation.PathInterpolator(0.2f, 0.92f, 0.2f, 1f))
                .start()
        }
    }

    internal fun showCouiFallbackConfirmDialog(
        hostContext: Context,
        dark: Boolean,
        title: String,
        message: String,
        positiveText: String,
        negativeText: String,
        destructive: Boolean,
        onPositive: () -> Unit,
    ) {
        try {
            val density = hostContext.resources.displayMetrics.density
            fun dp(v: Float): Int = (v * density + 0.5f).toInt()
            val MATCH_PARENT = android.view.ViewGroup.LayoutParams.MATCH_PARENT
            val WRAP_CONTENT = android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            val accent = if (destructive) {
                if (dark) 0xFFFF5A52.toInt() else 0xFFE53935.toInt()
            } else {
                if (dark) 0xFF1A8CFF.toInt() else 0xFF0080FF.toInt()
            }
            val neutral = if (dark) 0xFFB8B9BE.toInt() else 0xFF66676D.toInt()
            val dialog = android.app.Dialog(hostContext)
            dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
            val card = couiDialogCard(hostContext, dark, dp(28f).toFloat()).apply {
                setPadding(dp(24f), dp(24f), dp(24f), dp(12f))
            }
            card.addView(couiDialogTitle(hostContext, dark, title), android.widget.LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            if (message.isNotBlank()) {
                val messageView = TextView(hostContext).apply {
                    text = message
                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14f)
                    setTextColor(if (dark) 0xCCFFFFFF.toInt() else 0xFF5C5D63.toInt())
                    setLineSpacing(dp(3f).toFloat(), 1.12f)
                    includeFontPadding = false
                }
                card.addView(
                    messageView,
                    android.widget.LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(12f) },
                )
            }
            val buttons = android.widget.LinearLayout(hostContext).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.END or android.view.Gravity.CENTER_VERTICAL
            }
            if (negativeText.isNotBlank()) {
                val negative = couiDialogButton(hostContext, negativeText, neutral, dark) { dialog.dismiss() }
                buttons.addView(
                    negative,
                    android.widget.LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(4f) },
                )
            }
            if (positiveText.isNotBlank()) {
                val positive = couiDialogButton(hostContext, positiveText, accent, dark) {
                    dialog.dismiss()
                    onPositive()
                }
                buttons.addView(positive, android.widget.LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            }
            card.addView(
                buttons,
                android.widget.LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(18f) },
            )
            presentCouiDialog(dialog, hostContext, dark, card)
        } catch (t: Throwable) {
            android.util.Log.w(TAG, "COUI-style fallback confirm dialog failed: $t")
        }
    }

    internal fun showCouiFallbackSingleChoiceDialog(
        hostContext: Context,
        dark: Boolean,
        title: String,
        items: List<String>,
        checkedIndex: Int,
        onPick: (Int) -> Unit,
    ) {
        try {
            val density = hostContext.resources.displayMetrics.density
            fun dp(v: Float): Int = (v * density + 0.5f).toInt()
            val MATCH_PARENT = android.view.ViewGroup.LayoutParams.MATCH_PARENT
            val WRAP_CONTENT = android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            val accent = if (dark) 0xFF1A8CFF.toInt() else 0xFF0080FF.toInt()
            val neutral = if (dark) 0xFFB8B9BE.toInt() else 0xFF66676D.toInt()
            val dialog = android.app.Dialog(hostContext)
            dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
            val card = couiDialogCard(hostContext, dark, dp(28f).toFloat()).apply {
                setPadding(dp(24f), dp(24f), dp(24f), dp(12f))
            }
            card.addView(couiDialogTitle(hostContext, dark, title), android.widget.LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            val list = android.widget.LinearLayout(hostContext).apply {
                orientation = android.widget.LinearLayout.VERTICAL
            }
            val selected = if (items.isEmpty()) -1 else checkedIndex.coerceIn(0, items.lastIndex)
            if (items.isEmpty()) {
                val empty = TextView(hostContext).apply {
                    text = "暂无可选项"
                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14f)
                    setTextColor(if (dark) 0x99FFFFFF.toInt() else 0x8A000000.toInt())
                    includeFontPadding = false
                }
                list.addView(
                    empty,
                    android.widget.LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                        topMargin = dp(16f)
                        bottomMargin = dp(12f)
                    },
                )
            }
            for (i in items.indices) {
                val row = android.widget.LinearLayout(hostContext).apply {
                    orientation = android.widget.LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    minimumHeight = dp(50f)
                    setPadding(dp(4f), 0, dp(4f), 0)
                    isClickable = true
                    isFocusable = true
                    background = android.graphics.drawable.RippleDrawable(
                        ColorStateList.valueOf(if (dark) 0x33FFFFFF else 0x1F000000),
                        null,
                        null,
                    )
                    contentDescription = items[i] + if (i == selected) "，已选中" else ""
                }
                val label = TextView(hostContext).apply {
                    text = items[i]
                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15f)
                    setTextColor(if (dark) 0xFFF2F2F5.toInt() else 0xFF1F2024.toInt())
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    includeFontPadding = false
                }
                row.addView(label, android.widget.LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                val check = TextView(hostContext).apply {
                    text = "✓"
                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 17f)
                    setTextColor(accent)
                    visibility = if (i == selected) View.VISIBLE else View.INVISIBLE
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                row.addView(
                    check,
                    android.widget.LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(12f) },
                )
                row.setOnClickListener {
                    dialog.dismiss()
                    onPick(i)
                }
                list.addView(row, android.widget.LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                if (i < items.lastIndex) {
                    val divider = View(hostContext).apply {
                        setBackgroundColor(if (dark) 0x14FFFFFF else 0x0F000000)
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }
                    list.addView(
                        divider,
                        android.widget.LinearLayout.LayoutParams(MATCH_PARENT, 1).apply {
                            marginStart = dp(4f)
                            marginEnd = dp(4f)
                        },
                    )
                }
            }
            card.addView(
                list,
                android.widget.LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10f) },
            )
            val buttons = android.widget.LinearLayout(hostContext).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.END or android.view.Gravity.CENTER_VERTICAL
            }
            val cancel = couiDialogButton(hostContext, "取消", neutral, dark) { dialog.dismiss() }
            buttons.addView(cancel, android.widget.LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            card.addView(
                buttons,
                android.widget.LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8f) },
            )
            presentCouiDialog(dialog, hostContext, dark, card)
        } catch (t: Throwable) {
            android.util.Log.w(TAG, "COUI-style fallback single-choice dialog failed: $t")
        }
    }

    /**
     * Host container for the three-part floating bar (left circle accessory + center capsule + right circle accessory).
     * Renders a genuine COUI `COUISpotLightEffectDrawable` tinted with the theme primary color:
     *  - ambient glow rests on the selected tab/circle and slides smoothly on tab change,
     *  - touch/drag moves the glow to the finger (additive physical shader, clipped softly by shader falloff).
     */
    class GalleryBottomBarHost(
        hostContext: Context,
        private val bar: View,
        private val bridge: Bridge,
        private val dark: Boolean,
        private val isAccessoryBar: Boolean,
        initialSelected: Int,
        private val onTabSelected: (Int) -> Unit = {},
        private val onImportLongPress: () -> Unit = {},
    ) : FrameLayout(hostContext) {
        private val primaryColor = bridge.themeColor("couiColorPrimary", dark, 0xFF1A8CFF.toInt())
        private val labelSecondary = bridge.themeColor("couiColorLabelSecondary", dark, if (dark) 0x99FFFFFF.toInt() else 0x8A000000.toInt())
        private val labelPrimary = bridge.themeColor("couiColorLabelPrimary", dark, if (dark) 0xE6FFFFFF.toInt() else 0xE6000000.toInt())

        private var mIsDirtyField: java.lang.reflect.Field? = null
        private var currentSelected = initialSelected
        private var settingsActive = false
        private var importExpanded = false
        private var importRotationAnim: android.animation.ValueAnimator? = null
        private var lightX = -1f
        private var lightY = -1f
        private var spotAlphaFloat = 0f
        private var spotAlphaAnimator: android.animation.ValueAnimator? = null
        private var trackingMenuPress = false
        private var previewTabIndex = -1
        private var nativeTabCommitted = false
        private val TAG_TAB_ICON_RES = 0x7E13B101

        init {
            setBackgroundColor(Color.TRANSPARENT)
            clipChildren = false
            clipToPadding = false
            addView(bar, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, android.view.Gravity.CENTER))
            ensureBottomBarDragBound()
            try {
                bridge.tintBottomBarMaterial(bar, dark, isAccessoryBar)
                bar.invalidate()
            } catch (t: Throwable) {
                android.util.Log.w(TAG, "tintBottomBarMaterial failed: $t")
            }
            post {
                ensureBottomBarDragBound()
                bridge.tintBottomBarMaterial(bar, dark, isAccessoryBar)
                bindMenuSpotlight()
                applySelectionVisuals(currentSelected)
                syncMenuSpotlight(force = true)
            }
            postDelayed({
                if (!isAttachedToWindow) return@postDelayed
                bridge.tintBottomBarMaterial(bar, dark, isAccessoryBar)
                bindMenuSpotlight()
                syncMenuSpotlight(force = true)
            }, 250L)
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            com.imaging.capability.ui.material.LiquidGlassGyroLight.registerView(this)
            post {
                if (!isAttachedToWindow) return@post
                ensureBottomBarDragBound()
                bridge.tintBottomBarMaterial(bar, dark, isAccessoryBar)
                bindMenuSpotlight()
                syncMenuSpotlight(force = true)
            }
        }

        override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
            super.onConfigurationChanged(newConfig)
            post {
                if (!isAttachedToWindow) return@post
                ensureBottomBarDragBound()
                bridge.tintBottomBarMaterial(bar, dark, isAccessoryBar)
                bindMenuSpotlight()
                applySelectionVisuals(if (previewTabIndex in 0..1) previewTabIndex else currentSelected, notifyBar = false)
                syncMenuSpotlight(force = true)
            }
        }

        internal fun markNativeTabSelected(index: Int) {
            nativeTabCommitted = true
            if (index in 0..1) {
                currentSelected = index
            }
        }

        fun updateSelected(index: Int) {
            if (currentSelected == index) return
            currentSelected = index
            if (!trackingMenuPress) {
                applySelectionVisuals(index)
            }
        }

        private fun applySelectionVisuals(index: Int, notifyBar: Boolean = true) {
            // Tell COUI the selected item in the center capsule (only when a center item is selected)
            if (notifyBar) {
                try {
                    if (index in 0..1) {
                        bar.javaClass.getMethod("setSelectedItemId", Int::class.javaPrimitiveType).invoke(bar, index)
                    }
                } catch (_: Throwable) {}
            }

            val menuView = resolveMenuView()
            if (menuView != null) {
                val itemContainers = findItemContainers(menuView)
                itemContainers.forEachIndexed { i, container ->
                    val selected = i == index
                    val color = if (selected) primaryColor else labelSecondary
                    val ivs = ArrayList<android.widget.ImageView>()
                    collectImageViews(container, ivs)
                    if (i == 1) {
                        // Swap "结果" between outline icon (unselected) and solid inverted-check
                        // icon (selected / hovered during press-drag).
                        val targetRes = if (selected) bridge.R_ICON_RESULT_SELECTED else bridge.R_ICON_RESULT
                        ivs.forEach { iv ->
                            if (iv.getTag(TAG_TAB_ICON_RES) != targetRes) {
                                iv.setTag(TAG_TAB_ICON_RES, targetRes)
                                ContextCompat.getDrawable(context, targetRes)?.mutate()?.let { d ->
                                    iv.setImageDrawable(d)
                                }
                            }
                        }
                    }
                    tintItemViews(container, color)
                    // Also update drawable tint directly in case ImageView state re-applies
                    ivs.forEach { iv ->
                        iv.drawable?.let { d ->
                            try { androidx.core.graphics.drawable.DrawableCompat.setTint(d.mutate(), color) } catch (_: Throwable) {}
                        }
                    }
                }
            }

            // Both left Settings and right "+" circular accessories share identical icon tint.
            if (isAccessoryBar) {
                for (getter in listOf("getStartAccessoryView", "getEndAccessoryView")) {
                    getChildBarView(getter)?.let { av ->
                        val c = labelSecondary
                        val ivs = ArrayList<android.widget.ImageView>()
                        collectImageViews(av, ivs)
                        ivs.forEach { iv ->
                            iv.imageTintList = ColorStateList.valueOf(c)
                            iv.clearColorFilter()
                            iv.drawable?.let { d -> androidx.core.graphics.drawable.DrawableCompat.setTint(d.mutate(), c) }
                        }
                    }
                }
            }
            invalidate()
        }

        private fun getChildBarView(method: String): View? =
            try { bar.javaClass.getMethod(method).invoke(bar) as? View } catch (_: Throwable) { null }

        fun getStartAccessoryView(): View? = getChildBarView("getStartAccessoryView")
        fun getEndAccessoryView(): View? = getChildBarView("getEndAccessoryView")
        fun getCenterCapsuleView(): View? = resolveMenuView()

        private var bottomBarDrag: ColorOSMaterial.BottomBarDragMetaballs? = null

        private fun ensureBottomBarDragBound() {
            runCatching {
                if (!isAccessoryBar) return
                val current = bottomBarDrag
                if (current != null && current.isReady) {
                    current.onEndLongPress = onImportLongPress
                    return
                }
                val start = getStartAccessoryView()
                val end = getEndAccessoryView()
                if (start == null && end == null) return
                val center = resolveMenuView()
                ColorOSMaterial.bindBottomBarDragMetaballs(start, center, end, bridge)
                bottomBarDrag = ColorOSMaterial.bottomBarDragSessionFor(start ?: end)?.also {
                    it.onEndLongPress = onImportLongPress
                }
            }.onFailure { android.util.Log.w(TAG, "bottom bar drag metaball bind failed: $it") }
        }

        fun setSettingsActive(active: Boolean) {
            if (settingsActive == active) return
            settingsActive = active
            applySelectionVisuals(currentSelected)
        }

        private fun findFirstImageView(v: View?): android.widget.ImageView? {
            if (v == null) return null
            if (v is android.widget.ImageView) return v
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    findFirstImageView(v.getChildAt(i))?.let { return it }
                }
            }
            return null
        }

        fun setImportExpanded(expanded: Boolean, animate: Boolean = true) {
            importExpanded = expanded
            val iv = findFirstImageView(getEndAccessoryView()) ?: return
            importRotationAnim?.cancel()
            val targetRot = if (expanded) 45f else 0f
            if (!animate || iv.rotation == targetRot) {
                iv.rotation = targetRot
                return
            }
            val startRot = iv.rotation
            importRotationAnim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 280L
                interpolator = android.view.animation.DecelerateInterpolator(1.5f)
                addUpdateListener { iv.rotation = startRot + (targetRot - startRot) * (it.animatedValue as Float) }
                start()
            }
        }

        private fun resolveMenuView(): View? {
            if (isAccessoryBar) {
                try { return bar.javaClass.getMethod("getMenuView").invoke(bar) as? View } catch (_: Throwable) {}
            }
            return try { bridge.findViewField(bar, "mMenuView")?.get(bar) as? View } catch (_: Throwable) { null }
        }

        /** Find the repeating item cells inside the menu view. */
        private fun findItemContainers(menuView: View): List<View> {
            val candidates = ArrayList<View>()
            fun visit(v: View) {
                if (v is ViewGroup) {
                    val kids = (0 until v.childCount).map { v.getChildAt(it) }.filter { it.visibility == View.VISIBLE }
                    val withIcon = kids.filter { child -> countImageViews(child) > 0 }
                    if (kids.size >= 2 && withIcon.size == kids.size) {
                        candidates.addAll(kids)
                        return
                    }
                    kids.forEach { visit(it) }
                }
            }
            visit(menuView)
            if (candidates.isEmpty()) {
                val vg = menuView as? ViewGroup ?: return listOf(menuView)
                return (0 until vg.childCount).map { vg.getChildAt(it) }
            }
            return candidates.distinctBy { System.identityHashCode(it) }.sortedBy { it.left }
        }

        private fun countImageViews(v: View): Int {
            if (v is android.widget.ImageView) return 1
            if (v is ViewGroup) {
                var n = 0
                for (i in 0 until v.childCount) n += countImageViews(v.getChildAt(i))
                return n
            }
            return 0
        }

        private fun collectImageViews(v: View, out: MutableList<android.widget.ImageView>) {
            if (v is android.widget.ImageView) out.add(v)
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) collectImageViews(v.getChildAt(i), out)
            }
        }

        private fun tintItemViews(v: View, color: Int) {
            if (v is android.widget.ImageView) {
                v.imageTintList = ColorStateList.valueOf(color)
                v.setColorFilter(color)
            } else if (v is TextView) {
                v.setTextColor(color)
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) tintItemViews(v.getChildAt(i), color)
            }
        }

        private fun selectedAnchorInHost(index: Int): Pair<Float, Float>? {
            if (width <= 0 || height <= 0) return null
            val target: View? = when {
                isAccessoryBar && index == 3 -> getChildBarView("getStartAccessoryView")
                else -> resolveMenuView()?.let { mv ->
                    val items = findItemContainers(mv)
                    if (index in items.indices) items[index] else mv
                } ?: bar
            }
            if (target != null && target.width > 0 && target.height > 0) {
                val locT = IntArray(2)
                val locH = IntArray(2)
                target.getLocationInWindow(locT)
                getLocationInWindow(locH)
                return Pair(locT[0] + target.width / 2f - locH[0], locT[1] + target.height / 2f - locH[1])
            }
            val mv = resolveMenuView() ?: bar
            val locM = IntArray(2)
            val locH = IntArray(2)
            mv.getLocationInWindow(locM)
            getLocationInWindow(locH)
            val relLeft = locM[0] - locH[0]
            val relTop = locM[1] - locH[1]
            val frac = ((index.coerceIn(0, 1) + 0.5f) / 2f)
            return Pair(relLeft + mv.width * frac, relTop + mv.height / 2f)
        }

        private fun animateSpotAlpha(target: Float, durationMs: Long) {
            val clamped = target.coerceIn(0f, 255f)
            spotAlphaAnimator?.cancel()
            spotAlphaAnimator = null
            if (clamped > 0f && spotAlphaFloat <= 1f) {
                // Prime COUI's spotlight shader only when a real touch begins (never at app launch).
                (menuSpotRef)?.let { sp ->
                    runCatching { sp.javaClass.getMethod("glow").invoke(sp) }
                }
            }
            if (kotlin.math.abs(spotAlphaFloat - clamped) < 1f || !android.animation.ValueAnimator.areAnimatorsEnabled()) {
                spotAlphaFloat = clamped
                syncMenuSpotlight(force = true)
                return
            }
            val start = spotAlphaFloat
            spotAlphaAnimator = android.animation.ValueAnimator.ofFloat(start, clamped).apply {
                duration = durationMs
                interpolator = android.view.animation.DecelerateInterpolator(1.5f)
                addUpdateListener { anim ->
                    spotAlphaFloat = anim.animatedValue as Float
                    syncMenuSpotlight()
                }
                start()
            }
        }

        private fun disableViewTreeHaptics(v: View) {
            v.isHapticFeedbackEnabled = false
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) disableViewTreeHaptics(v.getChildAt(i))
            }
        }

        private fun hitTestMenuTab(hostX: Float, hostY: Float, requireVerticalHit: Boolean, currentTab: Int = -1): Int {
            val mv = resolveMenuView() ?: return -1
            if (mv.width <= 0 || mv.height <= 0) return -1
            mv.getLocationInWindow(tmpMenuLoc)
            getLocationInWindow(tmpHostLoc)
            val relLeft = (tmpMenuLoc[0] - tmpHostLoc[0]).toFloat()
            val relTop = (tmpMenuLoc[1] - tmpHostLoc[1]).toFloat()
            val relRight = relLeft + mv.width
            val relBottom = relTop + mv.height
            val padY = 8f * resources.displayMetrics.density
            if (requireVerticalHit) {
                if (hostX < relLeft || hostX > relRight || hostY < relTop - padY || hostY > relBottom + padY) {
                    return -1
                }
            } else {
                // Allow gentle vertical/horizontal finger slack during left-right slide selection.
                if (hostY < relTop - 64f * resources.displayMetrics.density ||
                    hostY > relBottom + 64f * resources.displayMetrics.density
                ) {
                    return -1
                }
            }
            val relX = (hostX - relLeft).coerceIn(0f, mv.width.toFloat())
            val mid = mv.width * 0.5f
            if (!requireVerticalHit && currentTab in 0..1) {
                // ±10 dp deadband hysteresis prevents 1px finger jitter across the midpoint from
                // flipping tabs back and forth and buzzing the linear motor.
                val hysteresis = (10f * resources.displayMetrics.density).coerceAtMost(mv.width * 0.16f)
                return when (currentTab) {
                    0 -> if (relX > mid + hysteresis) 1 else 0
                    else -> if (relX < mid - hysteresis) 0 else 1
                }
            }
            return if (relX < mid) 0 else 1
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            syncMenuSpotlight(force = true)
        }

        override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
            val ex = ev.x
            val ey = ev.y
            when (ev.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN,
                android.view.MotionEvent.ACTION_MOVE,
                -> {
                    shadowSyncTouching = true
                    startShadowSyncTicker()
                }
                android.view.MotionEvent.ACTION_UP,
                android.view.MotionEvent.ACTION_CANCEL,
                -> {
                    shadowSyncTouching = false
                    startShadowSyncTicker()
                    // Re-assert zero native edge after COUI's internal touch state changes so
                    // ColorOS never silently re-installs OplusMaterialEdgeParams on release!
                    post {
                        resolveMenuView()?.let { ColorOSMaterial.clearEdge(it); ColorOSMaterial.clearShadow(it) }
                        if (isAccessoryBar) {
                            getStartAccessoryView()?.let { ColorOSMaterial.clearEdge(it); ColorOSMaterial.clearShadow(it) }
                            getEndAccessoryView()?.let { ColorOSMaterial.clearEdge(it); ColorOSMaterial.clearShadow(it) }
                        }
                    }
                }
            }
            // Strict drag-gated bottom bar metaball: the session only consumes a stream after a
            // horizontal drag crosses touchSlop and it cancels the pressed accessory child; taps,
            // long-press without movement, tab clicks and native spotlight tracking stay intact.
            val dragConsumed = bottomBarDrag?.let { session ->
                runCatching { session.handleTouch(this, ev) }.getOrDefault(false)
            } ?: false

            when (ev.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    nativeTabCommitted = false
                    val hit = if (!dragConsumed) hitTestMenuTab(ex, ey, requireVerticalHit = true) else -1
                    if (hit in 0..1) {
                        trackingMenuPress = true
                        previewTabIndex = hit
                        lightX = ex
                        lightY = ey
                        touching = true
                        animateSpotAlpha(230f, 110L)
                        applySelectionVisuals(hit, notifyBar = false)
                        if (hit != currentSelected) {
                            com.imaging.capability.ui.components.performCrispHaptic(this, minIntervalMs = 95L, light = false)
                        }
                    } else {
                        trackingMenuPress = false
                        previewTabIndex = -1
                    }
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    if (trackingMenuPress && !dragConsumed) {
                        lightX = ex
                        lightY = ey
                        syncMenuSpotlight()
                        val hit = hitTestMenuTab(ex, ey, requireVerticalHit = false, currentTab = previewTabIndex)
                        if (hit in 0..1 && hit != previewTabIndex) {
                            previewTabIndex = hit
                            applySelectionVisuals(hit, notifyBar = false)
                            com.imaging.capability.ui.components.performCrispHaptic(this, minIntervalMs = 95L, light = false)
                        }
                    }
                }
            }

            val handled = if (dragConsumed) true else super.dispatchTouchEvent(ev)

            when (ev.actionMasked) {
                android.view.MotionEvent.ACTION_UP -> {
                    val wasTracking = trackingMenuPress
                    val liftedIdx = previewTabIndex
                    trackingMenuPress = false
                    previewTabIndex = -1
                    if (touching) {
                        touching = false
                        animateSpotAlpha(0f, 240L)
                    }
                    if (wasTracking) {
                        if (liftedIdx in 0..1 && liftedIdx != currentSelected && !nativeTabCommitted) {
                            currentSelected = liftedIdx
                            applySelectionVisuals(liftedIdx, notifyBar = true)
                            onTabSelected(liftedIdx)
                        } else {
                            applySelectionVisuals(currentSelected, notifyBar = false)
                        }
                    }
                }
                android.view.MotionEvent.ACTION_CANCEL -> {
                    val wasTracking = trackingMenuPress
                    trackingMenuPress = false
                    previewTabIndex = -1
                    if (touching) {
                        touching = false
                        animateSpotAlpha(0f, 180L)
                    }
                    if (wasTracking) {
                        applySelectionVisuals(currentSelected, notifyBar = false)
                    }
                }
            }
            return handled
        }

        private var menuViewRef: View? = null
        private var menuSpotRef: Any? = null
        private var touching = false
        private var menuLayoutBound = false
        private var sizedBlurApplied = false
        private var lastBlurW = 0
        private var lastBlurH = 0
        private var lastSpotX = Float.NaN
        private var lastSpotY = Float.NaN
        private var lastSpotAlpha = -1
        private var lastSpotW = -1
        private var lastSpotH = -1
        private val tmpMenuLoc = IntArray(2)
        private val tmpHostLoc = IntArray(2)

        // Event-driven layout observer: refreshes native backdrop blur and spotlight bounds ONLY
        // when the center capsule's actual dimensions change (0 idle frames vs 93 FPS OnPreDraw loop).
        private val menuLayoutListener = View.OnLayoutChangeListener { mv, left, top, right, bottom, _, _, _, _ ->
            val w = right - left
            val h = bottom - top
            if (w <= 0 || h <= 0) return@OnLayoutChangeListener
            if (!sizedBlurApplied || lastBlurW != w || lastBlurH != h) {
                lastBlurW = w
                lastBlurH = h
                sizedBlurApplied = true
                mv.post {
                    if (mv.isAttachedToWindow) {
                        bridge.applyNativeBlurToView(mv, dark)
                        ColorOSMaterial.clearShadow(mv)
                        ColorOSMaterial.clearEdge(mv)
                        syncMenuSpotlight(force = true)
                    }
                }
            }
        }

        /**
         * Pushes hotspot coordinates and alpha into COUI's spotlight drawable ONLY when geometry or
         * touch state actually changes. Never mutates `mIsDirty` in `onPreDraw`, avoiding an
         * infinite VSync invalidation loop while idle.
         */
        private fun syncMenuSpotlight(force: Boolean = false) {
            val mv = menuViewRef ?: return
            val sp = menuSpotRef as? Drawable ?: return
            val w = mv.width
            val h = mv.height
            if (w <= 0 || h <= 0) return
            try {
                mv.getLocationInWindow(tmpMenuLoc)
                getLocationInWindow(tmpHostLoc)
                val lx = ((if (lightX >= 0f) lightX else w / 2f) - (tmpMenuLoc[0] - tmpHostLoc[0]))
                    .coerceIn(0f, w.toFloat())
                val ly = ((if (lightY >= 0f) lightY else h / 2f) - (tmpMenuLoc[1] - tmpHostLoc[1]))
                    .coerceIn(0f, h.toFloat())
                val targetAlpha = kotlin.math.round(spotAlphaFloat).toInt().coerceIn(0, 255)
                val boundsChanged = lastSpotW != w || lastSpotH != h
                if (!force && !boundsChanged &&
                    targetAlpha == lastSpotAlpha &&
                    (targetAlpha == 0 || (kotlin.math.abs(lx - lastSpotX) < 0.5f && kotlin.math.abs(ly - lastSpotY) < 0.5f))
                ) {
                    return
                }
                if (boundsChanged) {
                    sp.setBounds(0, 0, w, h)
                    lastSpotW = w
                    lastSpotH = h
                }
                if (targetAlpha > 0) {
                    sp.setHotspot(lx, ly)
                }
                sp.alpha = targetAlpha
                mIsDirtyField?.setBoolean(sp, true)
                lastSpotX = lx
                lastSpotY = ly
                lastSpotAlpha = targetAlpha
                mv.invalidate()
            } catch (_: Throwable) {}
        }

        private fun bindMenuSpotlight() {
            try {
                val mvCandidate: Any? = if (isAccessoryBar) {
                    try { bar.javaClass.getMethod("getMenuView").invoke(bar) as? View } catch (_: Throwable) { null }
                } else null
                val mv: View = (mvCandidate as? View) ?: ((bridge.findViewField(bar, "mMenuView")?.get(bar)) as? View) ?: return
                if (menuViewRef !== mv) {
                    if (menuLayoutBound) {
                        menuViewRef?.removeOnLayoutChangeListener(menuLayoutListener)
                        menuLayoutBound = false
                    }
                    menuViewRef = mv
                    sizedBlurApplied = false
                    // Silence native COUI menu view's overlapping internal haptics so our
                    // hysteresis + 95ms debounced crisp Oplus tick is the single haptic source.
                    disableViewTreeHaptics(mv)
                    // Hook BaseBottomFloatingMenuView.setOnComposedTransformChanged so every frame
                    // of COUI's internal COUITouchMotionAnimator immediately updates our SDF shadow.
                    runCatching {
                        val existing = bridge.findViewField(mv, "mOnComposedTransformChanged")?.get(mv) as? Runnable
                        mv.javaClass.getMethod("setOnComposedTransformChanged", Runnable::class.java).invoke(
                            mv,
                            Runnable {
                                existing?.run()
                                invalidate()
                            },
                        )
                    }
                }
                var sp = bridge.findViewField(mv, "mSpotLightEffectDrawable")?.get(mv)
                if (sp == null) {
                    bridge.callNoArg(mv, "initTouchEffectDrawable")
                    sp = bridge.findViewField(mv, "mSpotLightEffectDrawable")?.get(mv)
                }
                menuSpotRef = sp
                if (sp != null) {
                    if (mIsDirtyField == null) {
                        mIsDirtyField = generateSequence(sp.javaClass as Class<*>?) { it.superclass }
                            .mapNotNull { c -> try { c.getDeclaredField("mIsDirty") } catch (_: Throwable) { null } }
                            .firstOrNull()?.apply { isAccessible = true }
                    }
                    bridge.configureSpotDrawable(
                        sp,
                        Color.red(primaryColor) / 255f,
                        Color.green(primaryColor) / 255f,
                        Color.blue(primaryColor) / 255f,
                        dark,
                        setType = false,
                    )
                    try {
                        sp.javaClass.getMethod("setAmbientStrength", Float::class.javaPrimitiveType).invoke(sp, 0.95f)
                        sp.javaClass.getMethod("setDiffuseStrength", Float::class.javaPrimitiveType).invoke(sp, 0.9f)
                        // Keep COUI's internal moving animation off and start spotlight strictly off
                        // (alpha 0) until an actual press/drag touches the floating capsule.
                        sp.javaClass.getMethod("setEnableMovingAnimation", Boolean::class.javaPrimitiveType).invoke(sp, false)
                        (sp as? Drawable)?.alpha = 0
                    } catch (e: Throwable) {
                        android.util.Log.w(TAG, "spot strength config partial: $e")
                    }
                }
                if (!menuLayoutBound) {
                    mv.addOnLayoutChangeListener(menuLayoutListener)
                    menuLayoutBound = true
                }
                if (mv.width > 0 && mv.height > 0 && (!sizedBlurApplied || lastBlurW != mv.width || lastBlurH != mv.height)) {
                    lastBlurW = mv.width
                    lastBlurH = mv.height
                    sizedBlurApplied = true
                    bridge.applyNativeBlurToView(mv, dark)
                    ColorOSMaterial.clearShadow(mv)
                    ColorOSMaterial.clearEdge(mv)
                }
                syncMenuSpotlight(force = true)
            } catch (t: Throwable) {
                android.util.Log.w(TAG, "bindMenuSpotlight failed: $t")
            }
        }

        override fun onDetachedFromWindow() {
            com.imaging.capability.ui.material.LiquidGlassGyroLight.unregisterView(this)
            spotAlphaAnimator?.cancel()
            spotAlphaAnimator = null
            importRotationAnim?.cancel()
            importRotationAnim = null
            trackingMenuPress = false
            previewTabIndex = -1
            touching = false
            spotAlphaFloat = 0f
            stopShadowSyncTicker()
            runCatching { bottomBarDrag?.onDetached() }
            if (menuLayoutBound) {
                menuViewRef?.removeOnLayoutChangeListener(menuLayoutListener)
                menuLayoutBound = false
            }
            super.onDetachedFromWindow()
        }

        override fun onWindowFocusChanged(hasFocus: Boolean) {
            super.onWindowFocusChanged(hasFocus)
            if (!hasFocus) runCatching { bottomBarDrag?.onFocusLost() }
        }

        override fun onWindowVisibilityChanged(visibility: Int) {
            super.onWindowVisibilityChanged(visibility)
            if (visibility != View.VISIBLE) runCatching { bottomBarDrag?.onHostInvisible() }
        }

        override fun onVisibilityAggregated(isVisible: Boolean) {
            super.onVisibilityAggregated(isVisible)
            if (!isVisible) runCatching { bottomBarDrag?.onHostInvisible() }
        }

        private val sdfShadowDrawer = com.imaging.capability.ui.material.SdfDropShadowDrawer()
        private val metaballDrawer = com.imaging.capability.ui.material.MetaballBridgeDrawer()
        private val bevelRimDrawer = com.imaging.capability.ui.material.BevelRimDrawer()
        private val blurSafeBackingPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.FILL
            color = if (dark) 0xFF1B1B1B.toInt() else 0xFFF7F7F8.toInt()
        }
        private val blurSafeStrokePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.STROKE
            color = if (dark) 0x1EFFFFFF else 0xD8FFFFFF.toInt()
        }
        private var blurSafeGlassActive = false
        private var blurSafePaintFallback = false

        fun isBlurSafeGlassActive(): Boolean = blurSafeGlassActive

        /**
         * While the bottom bar is being blurred by a modal open/close animation, suspends native
         * `OplusViewBackgroundRenderEffect` on child glass views so HWUI never samples transparent
         * black inside the offscreen blur layer. When [paintFallbackFill] is false, the Compose
         * parent draws real live-cropped `mainPageBackdropLayer` frosted glass behind the bar so
         * even scrolled photos/cards behind the bar refract faithfully with zero color jump!
         */
        fun setBlurSafeGlassMode(active: Boolean, paintFallbackFill: Boolean = true) {
            val wantFb = active && paintFallbackFill
            if (blurSafeGlassActive == active && blurSafePaintFallback == wantFb) return
            blurSafeGlassActive = active
            blurSafePaintFallback = wantFb
            val targets = ArrayList<View>(3)
            resolveMenuView()?.let { targets.add(it) }
            if (isAccessoryBar) {
                getStartAccessoryView()?.let { targets.add(it) }
                getEndAccessoryView()?.let { targets.add(it) }
            }
            for (v in targets) {
                v.setTag(TAG_BLUR_SAFE_ACTIVE, active)
                ColorOSMaterial.setBackdropRenderEffectSuspended(v, active)
            }
            invalidate()
        }

        /**
         * Writes visible bottom-bar part bounds (`[l, t, r, b, cr, alpha]` in host-local px) into
         * pre-allocated scratch arrays. Returns bitmask: bit 0 = menu, bit 1 = start, bit 2 = end.
         */
        fun snapshotPartBoundsInHost(outMenu: FloatArray, outStart: FloatArray, outEnd: FloatArray): Int {
            var mask = 0
            if (resolvePartBounds(resolveMenuView(), outMenu)) mask = mask or 1
            if (isAccessoryBar && resolvePartBounds(getStartAccessoryView(), outStart)) mask = mask or 2
            if (isAccessoryBar && resolvePartBounds(getEndAccessoryView(), outEnd)) mask = mask or 4
            return mask
        }

        private val boundsRectScratch = android.graphics.RectF()
        private val partBoundsScratch1 = FloatArray(6) // l, t, r, b, cr, alpha
        private val partBoundsScratch2 = FloatArray(6)
        private val partBoundsScratch3 = FloatArray(6)
        private val syncBounds1 = FloatArray(6)
        private val syncBounds2 = FloatArray(6)
        private val syncBounds3 = FloatArray(6)
        private val drawnBounds1 = FloatArray(6)
        private val drawnBounds2 = FloatArray(6)
        private val drawnBounds3 = FloatArray(6)
        private var hasDrawn1 = false
        private var hasDrawn2 = false
        private var hasDrawn3 = false
        private var shadowSyncTouching = false
        private var shadowSyncRunning = false
        private var shadowSyncIdleFrames = 0

        private fun boundsDiffer(hasA: Boolean, a: FloatArray, hasB: Boolean, b: FloatArray): Boolean {
            if (hasA != hasB) return true
            if (!hasA) return false
            return kotlin.math.abs(a[0] - b[0]) > 0.1f ||
                kotlin.math.abs(a[1] - b[1]) > 0.1f ||
                kotlin.math.abs(a[2] - b[2]) > 0.1f ||
                kotlin.math.abs(a[3] - b[3]) > 0.1f ||
                kotlin.math.abs(a[5] - b[5]) > 0.01f
        }

        private val shadowSyncFrameCb = object : android.view.Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                if (!shadowSyncRunning) return
                if (!isAttachedToWindow) {
                    shadowSyncRunning = false
                    return
                }
                val h1 = resolvePartBounds(resolveMenuView(), syncBounds1)
                val h2 = if (isAccessoryBar) resolvePartBounds(getStartAccessoryView(), syncBounds2) else false
                val h3 = if (isAccessoryBar) resolvePartBounds(getEndAccessoryView(), syncBounds3) else false
                val moved = boundsDiffer(h1, syncBounds1, hasDrawn1, drawnBounds1) ||
                    boundsDiffer(h2, syncBounds2, hasDrawn2, drawnBounds2) ||
                    boundsDiffer(h3, syncBounds3, hasDrawn3, drawnBounds3)
                if (moved) {
                    shadowSyncIdleFrames = 0
                    invalidate()
                    android.view.Choreographer.getInstance().postFrameCallback(this)
                } else if (shadowSyncTouching) {
                    shadowSyncIdleFrames = 0
                    android.view.Choreographer.getInstance().postFrameCallback(this)
                } else {
                    shadowSyncIdleFrames++
                    if (shadowSyncIdleFrames >= 12) {
                        shadowSyncRunning = false
                    } else {
                        android.view.Choreographer.getInstance().postFrameCallback(this)
                    }
                }
            }
        }

        private fun startShadowSyncTicker() {
            shadowSyncIdleFrames = 0
            if (shadowSyncRunning) return
            shadowSyncRunning = true
            android.view.Choreographer.getInstance().postFrameCallback(shadowSyncFrameCb)
        }

        private fun stopShadowSyncTicker() {
            shadowSyncRunning = false
            shadowSyncTouching = false
            runCatching { android.view.Choreographer.getInstance().removeFrameCallback(shadowSyncFrameCb) }
        }

        private fun resolvePartBounds(target: View?, out: FloatArray): Boolean {
            if (target == null || target.visibility != View.VISIBLE || target.width <= 0 || target.height <= 0 || target.alpha <= 0.01f) {
                return false
            }
            boundsRectScratch.set(0f, 0f, target.width.toFloat(), target.height.toFloat())
            var cur: View? = target
            var alphaAcc = 1f
            while (cur != null && cur !== this) {
                if (cur.visibility != View.VISIBLE || cur.alpha <= 0.01f) return false
                alphaAcc *= cur.alpha
                val m = cur.matrix
                if (!m.isIdentity) m.mapRect(boundsRectScratch)
                boundsRectScratch.offset(cur.left.toFloat(), cur.top.toFloat())
                cur = cur.parent as? View
            }
            if (cur !== this) return false
            val w = boundsRectScratch.width()
            val h = boundsRectScratch.height()
            if (w <= 1f || h <= 1f) return false
            out[0] = boundsRectScratch.left
            out[1] = boundsRectScratch.top
            out[2] = boundsRectScratch.right
            out[3] = boundsRectScratch.bottom
            out[4] = minOf(w, h) * 0.5f
            out[5] = alphaAcc
            return true
        }

        private fun drawSingleBoundsShadow(
            canvas: android.graphics.Canvas,
            b: FloatArray,
            sigmaPx: Float,
            offsetYPx: Float,
            baseAlpha: Float,
            shadowColor: Int,
        ) {
            sdfShadowDrawer.draw(
                canvas = canvas,
                left = b[0],
                top = b[1],
                right = b[2],
                bottom = b[3],
                cornerRadius = b[4],
                sigmaPx = sigmaPx,
                offsetYPx = offsetYPx,
                alpha = baseAlpha * b[5],
                cutoutInterior = true,
                shadowColor = shadowColor,
            )
        }

        override fun dispatchDraw(canvas: android.graphics.Canvas) {
            val d = resources.displayMetrics.density
            val darkF = if (dark) 1f else 0f
            val sigmaPx = com.imaging.capability.ui.material.SdfDropShadowDrawer.sigmaDpFor(darkF) * d
            val offsetYPx = com.imaging.capability.ui.material.SdfDropShadowDrawer.offsetYDpFor(darkF) * d
            val shadowCol = com.imaging.capability.ui.material.SdfDropShadowDrawer.colorFor(darkF)
            val baseAlpha = com.imaging.capability.ui.material.SdfDropShadowDrawer.alphaFor(darkF)

            val menuV = resolveMenuView()
            val startV = if (isAccessoryBar) getStartAccessoryView() else null
            val endV = if (isAccessoryBar) getEndAccessoryView() else null
            val hasMenu = resolvePartBounds(menuV, partBoundsScratch1)
            val hasStart = resolvePartBounds(startV, partBoundsScratch2)
            val hasEnd = resolvePartBounds(endV, partBoundsScratch3)

            hasDrawn1 = hasMenu
            if (hasMenu) System.arraycopy(partBoundsScratch1, 0, drawnBounds1, 0, 6)
            hasDrawn2 = hasStart
            if (hasStart) System.arraycopy(partBoundsScratch2, 0, drawnBounds2, 0, 6)
            hasDrawn3 = hasEnd
            if (hasEnd) System.arraycopy(partBoundsScratch3, 0, drawnBounds3, 0, 6)

            // Continuous C^infinity GPU AGSL metaball neck + unified shadow & beveled rim whenever
            // an accessory or the center capsule approaches its neighbor (replaces snapping native params).
            val menuTxDp = (menuV?.translationX ?: 0f) / d
            val startApproachDp = if (hasMenu && hasStart && startV != null) {
                ((startV.translationX / d) - menuTxDp).coerceAtLeast(0f)
            } else 0f
            val endApproachDp = if (hasMenu && hasEnd && endV != null) {
                ((-endV.translationX / d) + menuTxDp).coerceAtLeast(0f)
            } else 0f

            var activePairBounds: FloatArray? = null
            var activeSmoothK = 0f
            var activePairAlpha = 1f

            when {
                hasMenu && hasStart && startApproachDp > 0.6f -> {
                    activeSmoothK = com.imaging.capability.ui.components.smoothStep(0.6f, 9.0f, startApproachDp) * 22f * d
                    activePairBounds = partBoundsScratch2
                    activePairAlpha = minOf(partBoundsScratch1[5], partBoundsScratch2[5])
                    sdfShadowDrawer.drawMetaball(
                        canvas = canvas,
                        left1 = partBoundsScratch1[0], top1 = partBoundsScratch1[1], right1 = partBoundsScratch1[2], bottom1 = partBoundsScratch1[3], cornerRadius1 = partBoundsScratch1[4],
                        left2 = partBoundsScratch2[0], top2 = partBoundsScratch2[1], right2 = partBoundsScratch2[2], bottom2 = partBoundsScratch2[3], cornerRadius2 = partBoundsScratch2[4],
                        smoothKPx = activeSmoothK,
                        sigmaPx = sigmaPx,
                        offsetYPx = offsetYPx,
                        alpha = baseAlpha * activePairAlpha,
                        cutoutInterior = true,
                        neckOnly = false,
                        shadowColor = shadowCol,
                    )
                    if (hasEnd) drawSingleBoundsShadow(canvas, partBoundsScratch3, sigmaPx, offsetYPx, baseAlpha, shadowCol)
                }
                hasMenu && hasEnd && endApproachDp > 0.6f -> {
                    activeSmoothK = com.imaging.capability.ui.components.smoothStep(0.6f, 9.0f, endApproachDp) * 22f * d
                    activePairBounds = partBoundsScratch3
                    activePairAlpha = minOf(partBoundsScratch1[5], partBoundsScratch3[5])
                    sdfShadowDrawer.drawMetaball(
                        canvas = canvas,
                        left1 = partBoundsScratch1[0], top1 = partBoundsScratch1[1], right1 = partBoundsScratch1[2], bottom1 = partBoundsScratch1[3], cornerRadius1 = partBoundsScratch1[4],
                        left2 = partBoundsScratch3[0], top2 = partBoundsScratch3[1], right2 = partBoundsScratch3[2], bottom2 = partBoundsScratch3[3], cornerRadius2 = partBoundsScratch3[4],
                        smoothKPx = activeSmoothK,
                        sigmaPx = sigmaPx,
                        offsetYPx = offsetYPx,
                        alpha = baseAlpha * activePairAlpha,
                        cutoutInterior = true,
                        neckOnly = false,
                        shadowColor = shadowCol,
                    )
                    if (hasStart) drawSingleBoundsShadow(canvas, partBoundsScratch2, sigmaPx, offsetYPx, baseAlpha, shadowCol)
                }
                else -> {
                    if (hasMenu) drawSingleBoundsShadow(canvas, partBoundsScratch1, sigmaPx, offsetYPx, baseAlpha, shadowCol)
                    if (hasStart) drawSingleBoundsShadow(canvas, partBoundsScratch2, sigmaPx, offsetYPx, baseAlpha, shadowCol)
                    if (hasEnd) drawSingleBoundsShadow(canvas, partBoundsScratch3, sigmaPx, offsetYPx, baseAlpha, shadowCol)
                }
            }
            if (activePairBounds != null && activeSmoothK > 0.5f) {
                metaballDrawer.drawNeckFill(
                    canvas = canvas,
                    left1 = partBoundsScratch1[0], top1 = partBoundsScratch1[1], right1 = partBoundsScratch1[2], bottom1 = partBoundsScratch1[3], cr1 = partBoundsScratch1[4],
                    left2 = activePairBounds[0], top2 = activePairBounds[1], right2 = activePairBounds[2], bottom2 = activePairBounds[3], cr2 = activePairBounds[4],
                    smoothKPx = activeSmoothK,
                    fillArgb = if (dark) 0xEB1B1C1F.toInt() else 0xEEF5F6F8.toInt(),
                    alphaScale = activePairAlpha,
                )
            }
            if (blurSafePaintFallback) {
                blurSafeStrokePaint.strokeWidth = 0.85f * d
                fun paintBacking(b: FloatArray) {
                    canvas.drawRoundRect(b[0], b[1], b[2], b[3], b[4], b[4], blurSafeBackingPaint)
                    canvas.drawRoundRect(b[0], b[1], b[2], b[3], b[4], b[4], blurSafeStrokePaint)
                }
                if (hasMenu) paintBacking(partBoundsScratch1)
                if (hasStart) paintBacking(partBoundsScratch2)
                if (hasEnd) paintBacking(partBoundsScratch3)
            }
            super.dispatchDraw(canvas)
            // Unified ColorOS 17 ShadowEdge.blendEdge optical rim:
            // - At rest: drawn via exact same BevelRimDrawer as CouiLocalGlassRimLayer (0% last-frame jump!).
            // - During metaball merge: inner dividing rim completely disappears, replaced by ONE
            //   continuous merged silhouette rim via MetaballBridgeDrawer (neckOnly = false)!
            val rimTopArgb = if (dark) 0x3AFFFFFF else 0xDCFFFFFF.toInt()
            val rimMidArgb = if (dark) 0x00FFFFFF else 0x0AFFFFFF
            val rimBotArgb = if (dark) 0x30FFFFFF else 0xCCFFFFFF.toInt()
            val rimTopCol = androidx.compose.ui.graphics.Color(rimTopArgb)
            val rimMidCol = androidx.compose.ui.graphics.Color(rimMidArgb)
            val rimBotCol = androidx.compose.ui.graphics.Color(rimBotArgb)
            fun drawSingleRim(b: FloatArray) {
                bevelRimDrawer.draw(
                    canvas = canvas,
                    left = b[0], top = b[1], right = b[2], bottom = b[3],
                    cornerRadius = b[4],
                    widthPx = 2.2f * d,
                    topColor = rimTopCol,
                    midColor = rimMidCol,
                    botColor = rimBotCol,
                    alphaScale = b[5],
                )
            }
            if (activePairBounds != null && activeSmoothK > 0.5f) {
                metaballDrawer.drawUnifiedRim(
                    canvas = canvas,
                    left1 = partBoundsScratch1[0], top1 = partBoundsScratch1[1], right1 = partBoundsScratch1[2], bottom1 = partBoundsScratch1[3], cr1 = partBoundsScratch1[4],
                    left2 = activePairBounds[0], top2 = activePairBounds[1], right2 = activePairBounds[2], bottom2 = activePairBounds[3], cr2 = activePairBounds[4],
                    smoothKPx = activeSmoothK,
                    widthPx = 2.2f * d,
                    topArgb = rimTopArgb,
                    midArgb = rimMidArgb,
                    botArgb = rimBotArgb,
                    alphaScale = activePairAlpha,
                    neckOnly = false,
                )
                if (activePairBounds === partBoundsScratch2) {
                    if (hasEnd) drawSingleRim(partBoundsScratch3)
                } else {
                    if (hasStart) drawSingleRim(partBoundsScratch2)
                }
            } else {
                if (hasMenu) drawSingleRim(partBoundsScratch1)
                if (hasStart) drawSingleRim(partBoundsScratch2)
                if (hasEnd) drawSingleRim(partBoundsScratch3)
            }
        }
    }
}
