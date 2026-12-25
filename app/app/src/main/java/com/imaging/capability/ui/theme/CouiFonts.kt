package com.imaging.capability.ui.theme

import android.content.Context
import android.database.ContentObserver
import android.graphics.Paint
import android.graphics.Typeface as AndroidTypeface
import android.graphics.fonts.Font
import android.graphics.fonts.FontFamily as NativeFontFamily
import android.graphics.fonts.FontStyle as NativeFontStyle
import android.graphics.fonts.FontVariationAxis
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Layout
import android.util.LruCache
import android.util.TypedValue
import android.widget.TextView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import java.io.File
import java.util.WeakHashMap
import kotlin.math.roundToInt

/**
 * System-first typography bridge for ColorOS 17 (OPPO Sans 4.0) with live "无极字重" following.
 *
 * Live system font weight design (verified on PMA110 ColorOS 17 and against Compose ui-text 1.10.6):
 *  - Reads `Settings.System["font_variation_settings"]` (`OplusFontUtils` source of truth), decodes
 *    status/base, and maps COUI nominal weights via [SystemFontWeight.mapWeight] inside the active
 *    font's **real `fvar` `wght` axis range** (`[100, 700]` on OPPO Sans 4.0), so heavy slider positions
 *    never collapse 500/550/600 into identical 700 glyphs.
 *  - Each non-monospace [TypeToken] gets a `Typeface` constructed with `FontVariationAxis("wght", target)`
 *    for Latin + Hans + `setSystemFallback("sans-serif")` fallback chain, wrapped in
 *    `Typeface.CustomFallbackBuilder(...).setStyle(NativeFontStyle(nominal, false))`:
 *      * actual glyph strokes render at exact `wght = target` (not truncated to nominal or axis max);
 *      * `typeface.weight` metadata stays equal to COUI's nominal weight (550 for `headlineS`, 500 for
 *        body) so callers' nominal-weight logic and font synthesis stay unchanged;
 *      * Compose `FontFamily(typeface)` produces a `LoadedFontFamily` whose `AndroidTypefaceWrapper`
 *        returns our `Typeface` verbatim (verified in `PlatformFontFamilyTypefaceAdapter` bytecode —
 *        no second weight lookup, no synthetic bold), with `fontVariationSettings` left `null` so
 *        `FontWeight(token.weight)` remains purely semantic.
 *  - `systemWeightState` is a Compose `mutableStateOf`. `CouiType.xxx` and [baseStyle] read it during
 *    composition, so changing the ColorOS slider recomposes Compose text immediately. Native `TextView`s
 *    styled through [styleNativeTextView] are tracked in a `WeakHashMap` and re-typed on change (line
 *    spacing recomputed from fresh `Paint.getFontMetricsInt`).
 *  - Monospace tokens (`monoValue`, `codeBody`) intentionally keep `FontFamily.Monospace`.
 *  - Zero font binaries are bundled into the APK.
 */
object CouiFonts {
    val mono: FontFamily = FontFamily.Monospace

    /** COUI `LineHeightStyle`: extra leading kept and split proportionally (matches native TextView). */
    val lineHeightStyle: LineHeightStyle = LineHeightStyle(
        alignment = LineHeightStyle.Alignment.Proportional,
        trim = LineHeightStyle.Trim.None,
    )

    val compactPlatformStyle: PlatformTextStyle = PlatformTextStyle(includeFontPadding = false)

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var systemWeightState = mutableStateOf(SystemFontWeightSpec.Disabled)

    /** Current decoded system weight state; reading this in composition subscribes to live changes. */
    val systemFontWeightSpec: SystemFontWeightSpec
        get() = systemWeightState.value

    private class FontSource(
        val latinFile: File?,
        val hansFile: File?,
        val axisRange: WghtAxisRange?,
        val stamp: String,
    )

    @Volatile
    private var cachedFontSource: FontSource? = null

    private data class NativeTextParams(
        val weight: Int,
        val lineHeightSp: Float,
        val fontFeatureSettings: String?,
        val letterSpacingEm: Float?,
        val lineBreak: NativeLineBreak,
    )

    /**
     * Native `TextView` line-break roles mirroring Compose `LineBreak` / CSS `text-wrap`:
     *  - [Balanced]: `BREAK_STRATEGY_BALANCED` (CSS `balance` / Compose `LineBreak.Heading` strategy) —
     *    for headings and group titles whose wrapped lines should have comparable lengths.
     *  - [Paragraph]: `BREAK_STRATEGY_HIGH_QUALITY` (Android's paragraph optimizer; the native
     *    equivalent of `text-wrap: pretty` / Compose `LineBreak.Paragraph`) — for body, summary,
     *    subtitle and note text so only orphan tails are smoothed and natural rag stays natural.
     *  - [Simple]: `BREAK_STRATEGY_SIMPLE` greedy first-fit (Compose `LineBreak.Simple`).
     *
     * Stored per tracked view so 无极字重 refreshes reapply the SAME role instead of clobbering every
     * TextView to BALANCED.
     */
    enum class NativeLineBreak(val breakStrategy: Int) {
        Simple(Layout.BREAK_STRATEGY_SIMPLE),
        Balanced(Layout.BREAK_STRATEGY_BALANCED),
        Paragraph(Layout.BREAK_STRATEGY_HIGH_QUALITY),
    }

    private val trackedNativeViews = WeakHashMap<TextView, NativeTextParams>()
    private val trackedTypefaceViews = WeakHashMap<TextView, Int>()
    private val trackedRedrawViews = WeakHashMap<android.view.View, Boolean>()
    private val trackedLock = Any()

    private val typefaceCache = object : LruCache<String, AndroidTypeface>(96) {}
    private val fontFamilyCache = object : LruCache<String, FontFamily>(64) {}
    private val styleCache = object : LruCache<String, TextStyle>(64) {}

    @Volatile
    private var observerRegistered = false

    /**
     * Registers live observation of ColorOS `font_variation_settings` and applies current state.
     * Safe to call multiple times (observer registered once); calling it again refreshes immediately.
     * Never writes to system settings.
     */
    fun initializeSystemFontWeight(context: Context) {
        val appContext = context.applicationContext
        synchronized(this) {
            if (!observerRegistered) {
                try {
                    val observer = object : ContentObserver(mainHandler) {
                        override fun onChange(selfChange: Boolean) {
                            refreshSystemFontWeight(appContext)
                        }

                        override fun onChange(selfChange: Boolean, uri: Uri?) {
                            refreshSystemFontWeight(appContext)
                        }
                    }
                    appContext.contentResolver.registerContentObserver(
                        Settings.System.getUriFor(SystemFontWeight.SETTING_FONT_VARIATION_SETTINGS),
                        false,
                        observer,
                    )
                    observerRegistered = true
                } catch (_: Throwable) {
                    observerRegistered = false
                }
            }
        }
        refreshSystemFontWeight(appContext)
    }

    /** Re-reads system settings & night mode and refreshes Compose + tracked native views. */
    fun refreshSystemFontWeight(context: Context) {
        val nextSpec = readCurrentSpec(context)
        if (nextSpec != systemWeightState.value) {
            systemWeightState.value = nextSpec
        }
        val refreshNative = {
            refreshTrackedNativeViewsOnCurrentThread()
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            refreshNative()
        } else {
            mainHandler.post { refreshTrackedNativeViewsOnCurrentThread() }
        }
    }

    /** For testing / manual override hooks: replaces observed spec without touching system settings. */
    internal fun setSpecForTesting(spec: SystemFontWeightSpec) {
        systemWeightState.value = spec
        if (Looper.myLooper() == Looper.getMainLooper()) {
            refreshTrackedNativeViewsOnCurrentThread()
        } else {
            mainHandler.post { refreshTrackedNativeViewsOnCurrentThread() }
        }
    }

    private fun readCurrentSpec(context: Context): SystemFontWeightSpec {
        val raw = try {
            Settings.System.getInt(
                context.contentResolver,
                SystemFontWeight.SETTING_FONT_VARIATION_SETTINGS,
                SystemFontWeight.MISSING_SETTING,
            )
        } catch (_: Throwable) {
            SystemFontWeight.MISSING_SETTING
        }
        val isNight = context.resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        val base = SystemFontWeight.decodeColorOsBaseWght(raw, isNight)
            ?: return SystemFontWeightSpec.Disabled
        val source = fontSource()
        val axis = source.axisRange
        val isOnePlus = SystemFontWeight.decodeColorOsStatus(raw) == SystemFontWeight.STATUS_ONEPLUS_ENABLE
        return if (axis != null) {
            SystemFontWeightSpec(
                enabled = true,
                baseWght = base,
                axisMin = axis.min,
                axisMax = axis.max,
                isOnePlusFont = isOnePlus,
            )
        } else {
            SystemFontWeightSpec(enabled = true, baseWght = base, axisMin = 100f, axisMax = 1000f, isOnePlusFont = isOnePlus)
        }
    }

    /**
     * Finds a readable system OPPO Sans variable font pair and the intersection of their `wght` ranges.
     * Prefers real `/system/fonts/SysSans-*.ttf` files over `/data` symlink hops; verifies `fvar` via
     * [SfntFvar.readWghtAxis]. Returns axisRange = null if the active system font is static.
     */
    private fun fontSource(): FontSource {
        cachedFontSource?.let { return it }
        synchronized(this) {
            cachedFontSource?.let { return it }
            val latin = firstReadableVf(
                listOf(
                    "/system/fonts/SysSans-En-Regular.ttf",
                    "/system/fonts/SysFont-Regular.ttf",
                ),
            )
            val hans = firstReadableVf(
                listOf(
                    "/system/fonts/SysSans-Hans-Regular.ttf",
                    "/system/fonts/SysFont-Hans-Regular.ttf",
                ),
            )
            val latinAxis = latin?.let { SfntFvar.readWghtAxis(it) }
            val hansAxis = hans?.let { SfntFvar.readWghtAxis(it) }
            val axisRange = if (latinAxis != null) {
                if (hansAxis != null) {
                    WghtAxisRange(
                        min = maxOf(latinAxis.min, hansAxis.min),
                        default = latinAxis.default.coerceIn(
                            maxOf(latinAxis.min, hansAxis.min),
                            minOf(latinAxis.max, hansAxis.max),
                        ),
                        max = minOf(latinAxis.max, hansAxis.max),
                    ).takeIf { it.max > it.min }
                } else {
                    latinAxis
                }
            } else {
                null
            }
            val stamp = buildString {
                append(latin?.path ?: "none").append(':').append(latin?.length() ?: 0L)
                    .append('@').append(latin?.lastModified() ?: 0L).append('|')
                append(hans?.path ?: "none").append(':').append(hans?.length() ?: 0L)
                    .append('@').append(hans?.lastModified() ?: 0L)
            }
            val built = FontSource(
                latinFile = if (axisRange != null) latin else null,
                hansFile = if (axisRange != null) hans else null,
                axisRange = axisRange,
                stamp = stamp,
            )
            cachedFontSource = built
            return built
        }
    }

    private fun firstReadableVf(paths: List<String>): File? {
        for (p in paths) {
            val f = File(p)
            val canonical = try {
                f.canonicalFile
            } catch (_: Throwable) {
                f
            }
            for (candidate in listOf(canonical, f)) {
                if (candidate.isFile && candidate.canRead()) {
                    val axis = SfntFvar.readWghtAxis(candidate)
                    if (axis != null) return candidate
                }
            }
        }
        return null
    }

    private fun baseStyleCacheKey(token: TypeToken, spec: SystemFontWeightSpec): String =
        "${token.name}|${token.sizeSp}|${token.weight}|${token.lineHeightSp}|${token.trackingEm}|" +
            "${token.tabular}|${token.monospace}|${token.paragraphBreak}|${token.balancedBreak}|${specKey(spec)}"

    private fun specKey(spec: SystemFontWeightSpec): String =
        if (!spec.enabled) "off" else "${spec.baseWght}:${spec.axisMin}:${spec.axisMax}:${spec.isOnePlusFont}"

    /**
     * Builds (and caches by `(token, spec)`) the COUI `TextStyle`. Returns the exact same instance when
     * `(token, spec)` is unchanged so Compose can skip redundant layout/recomposition work.
     */
    fun baseStyle(token: TypeToken): TextStyle {
        val spec = systemWeightState.value
        val key = baseStyleCacheKey(token, spec)
        styleCache.get(key)?.let { return it }
        val style = TextStyle(
            fontSize = token.sizeSp.sp,
            fontWeight = FontWeight(token.weight),
            fontFamily = if (token.monospace) mono else composeSansFamily(token.weight, spec),
            lineHeight = token.lineHeightSp.sp,
            letterSpacing = if (token.trackingEm == 0f) TextUnit.Unspecified else token.trackingEm.em,
            fontFeatureSettings = if (token.tabular) TABULAR_NUMS_FEATURE else null,
            lineHeightStyle = lineHeightStyle,
            lineBreak = when {
                token.paragraphBreak -> LineBreak.Paragraph
                token.balancedBreak -> LineBreak.Heading
                else -> LineBreak.Simple
            },
            platformStyle = compactPlatformStyle,
        )
        styleCache.put(key, style)
        return style
    }

    /**
     * Non-monospace [FontFamily] for an explicit nominal weight override (e.g. `.copy(fontWeight = Medium)`).
     * Reads [systemFontWeightSpec] so call sites in composition also subscribe to live changes.
     */
    fun fontFamilyFor(nominalWeight: Int): FontFamily =
        composeSansFamily(nominalWeight, systemWeightState.value)

    private fun composeSansFamily(nominalWeight: Int, spec: SystemFontWeightSpec): FontFamily {
        if (!spec.enabled) {
            // Keep the original neutral-weight family path untouched when 无极字重 is disabled/absent.
            return defaultSansFamily
        }
        val key = "${nominalWeight}|${specKey(spec)}"
        fontFamilyCache.get(key)?.let { return it }
        val family = FontFamily(nativeSansTypefaceFor(nominalWeight, spec))
        fontFamilyCache.put(key, family)
        return family
    }

    /** Legacy default-weight variable family (neutral 550 behavior preserved when disabled). */
    private val defaultSansFamily: FontFamily by lazy { buildVariableSansFamily() }

    /** Kept for callers that reference `CouiFonts.sans` directly. */
    val sans: FontFamily
        get() = defaultSansFamily

    private fun buildVariableSansFamily(): FontFamily = try {
        FontFamily(
            TypeScale.variableWeights.map { w ->
                androidx.compose.ui.text.font.Font(
                    familyName = androidx.compose.ui.text.font.DeviceFontFamilyName("sans-serif"),
                    weight = FontWeight(w),
                    style = androidx.compose.ui.text.font.FontStyle.Normal,
                    variationSettings = androidx.compose.ui.text.font.FontVariation.Settings(
                        androidx.compose.ui.text.font.FontVariation.weight(w),
                    ),
                )
            },
        )
    } catch (_: Throwable) {
        FontFamily.SansSerif
    }

    /** Applies COUI font-scale ceiling rules (buttons / compact group headers) at render time. */
    @Composable
    @ReadOnlyComposable
    fun scaledStyle(token: TypeToken, base: TextStyle): TextStyle {
        val rule = token.scaleRule
        if (rule.snapToBaseBelow == null && rule.maxScale == null) return base
        val systemScale = LocalDensity.current.fontScale
        val ratio = fontScaleRatio(systemScale, rule)
        if (kotlin.math.abs(ratio - 1f) < 0.001f) return base
        return base.copy(
            fontSize = (token.sizeSp * ratio).sp,
            lineHeight = (token.lineHeightSp * ratio).sp,
        )
    }

    /**
     * Returns a `Typeface` for native views that follows 无极字重 when enabled.
     * When following is active and a real VF font with `wght` axis is available, glyph strokes render
     * at `spec.mapWeight(nominalWeight)` while `typeface.weight` metadata remains `nominalWeight`.
     */
    fun nativeSansTypeface(weight: Int): AndroidTypeface =
        nativeSansTypefaceFor(weight, systemWeightState.value)

    private fun nativeSansTypefaceFor(nominalWeight: Int, spec: SystemFontWeightSpec): AndroidTypeface {
        val key = "${nominalWeight}|${specKey(spec)}"
        typefaceCache.get(key)?.let { return it }
        val created = buildNativeSansTypeface(nominalWeight, spec)
        typefaceCache.put(key, created)
        return created
    }

    private fun buildNativeSansTypeface(nominalWeight: Int, spec: SystemFontWeightSpec): AndroidTypeface {
        val nominal = nominalWeight.coerceIn(100, 1000)
        if (spec.enabled) {
            val source = fontSource()
            val latinFile = source.latinFile
            if (latinFile != null && source.axisRange != null) {
                val resolved = spec.mapWeight(nominal).coerceIn(source.axisRange.min, source.axisRange.max)
                val targetInt = resolved.roundToInt().coerceIn(1, 1000)
                val axisFloat = resolved
                try {
                    val axes = arrayOf(FontVariationAxis("wght", axisFloat))
                    val latinFont = Font.Builder(latinFile)
                        .setWeight(targetInt)
                        .setFontVariationSettings(axes)
                        .build()
                    val latinFamily = NativeFontFamily.Builder(latinFont).build()
                    val builder = AndroidTypeface.CustomFallbackBuilder(latinFamily)
                        .setSystemFallback("sans-serif")
                        .setStyle(NativeFontStyle(nominal, 0))
                    val hansFile = source.hansFile
                    if (hansFile != null) {
                        try {
                            val hansFont = Font.Builder(hansFile)
                                .setWeight(targetInt)
                                .setFontVariationSettings(arrayOf(FontVariationAxis("wght", axisFloat)))
                                .build()
                            builder.addCustomFallback(NativeFontFamily.Builder(hansFont).build())
                        } catch (_: Throwable) {
                            // Hans VF optional; system fallback still covers CJK.
                        }
                    }
                    return builder.build()
                } catch (_: Throwable) {
                    // Fall through to standard exact-weight Typeface creation.
                }
            }
            // Non-VF active font: standard weight-based creation with mapped weight.
            val base = AndroidTypeface.create("sans-serif", AndroidTypeface.NORMAL)
            val mapped = spec.mapWeight(nominal).roundToInt().coerceIn(100, 1000)
            return try {
                AndroidTypeface.create(base, mapped, false)
            } catch (_: Throwable) {
                AndroidTypeface.create(base, if (mapped >= 600) AndroidTypeface.BOLD else AndroidTypeface.NORMAL)
            }
        }

        val base = AndroidTypeface.create("sans-serif", AndroidTypeface.NORMAL)
        return try {
            AndroidTypeface.create(base, nominal, false)
        } catch (_: Throwable) {
            AndroidTypeface.create(base, if (nominal >= 600) AndroidTypeface.BOLD else AndroidTypeface.NORMAL)
        }
    }

    fun nativeMonospaceTypeface(): AndroidTypeface = AndroidTypeface.MONOSPACE

    private fun applyNativeParams(view: TextView, params: NativeTextParams) {
        val tf = nativeSansTypeface(params.weight)
        if (view.typeface !== tf) {
            view.typeface = tf
        }
        view.includeFontPadding = false
        // Recompute extra line spacing against the NEW typeface's real (descent - ascent) metrics so
        // heavier/lighter `wght` never shifts line box rhythm or drifts under non-integer fontScale.
        val targetLineHeightPx = params.lineHeightSp * view.resources.displayMetrics.scaledDensity
        val fm = Paint.FontMetricsInt()
        view.paint.getFontMetricsInt(fm)
        view.setLineSpacing(targetLineHeightPx - (fm.descent - fm.ascent).toFloat(), 1f)
        if (view.breakStrategy != params.lineBreak.breakStrategy) {
            view.breakStrategy = params.lineBreak.breakStrategy
        }
        // Prevent Latin technical words (`JPEG`, `Ultra HDR`, filenames in summaries) from being split
        // with hyphens on Paragraph (HIGH_QUALITY) layouts; Han line breaking is independent of hyphenation.
        if (view.hyphenationFrequency != Layout.HYPHENATION_FREQUENCY_NONE) {
            view.hyphenationFrequency = Layout.HYPHENATION_FREQUENCY_NONE
        }
        view.fontFeatureSettings = params.fontFeatureSettings
        if (params.letterSpacingEm != null) view.letterSpacing = params.letterSpacingEm
        view.requestLayout()
        view.invalidate()
    }

    private fun refreshTrackedNativeViewsOnCurrentThread() {
        val snapshot: List<Pair<TextView, NativeTextParams>>
        val typefaceSnapshot: List<Pair<TextView, Int>>
        synchronized(trackedLock) {
            snapshot = trackedNativeViews.entries.mapNotNull { (v, p) ->
                if (v != null && p != null) v to p else null
            }
            trackedNativeViews.entries.removeAll { it.key == null || it.value == null }
            typefaceSnapshot = trackedTypefaceViews.entries.mapNotNull { (v, w) ->
                if (v != null && w != null) v to w else null
            }
            trackedTypefaceViews.entries.removeAll { it.key == null || it.value == null }
        }
        val redrawSnapshot: List<android.view.View>
        synchronized(trackedLock) {
            redrawSnapshot = trackedRedrawViews.keys.filterNotNull().toList()
            trackedRedrawViews.entries.removeAll { it.key == null }
        }
        for ((view, params) in snapshot) {
            applyNativeParams(view, params)
        }
        for ((view, w) in typefaceSnapshot) {
            val tf = nativeSansTypeface(w)
            if (view.typeface !== tf) view.typeface = tf
        }
        for (view in redrawSnapshot) {
            view.invalidate()
        }
    }

    /** Registers a custom-drawn view to invalidate itself whenever 无极字重 changes (weak reference). */
    fun trackRedrawOnFontWeightChange(view: android.view.View) {
        synchronized(trackedLock) {
            trackedRedrawViews[view] = true
        }
        view.invalidate()
    }

    /**
     * Updates only `view.typeface` (respects existing autosize, line spacing, padding, gravity) and
     * keeps it in sync with live 无极字重 changes via a weak reference.
     */
    fun styleNativeTypeface(view: TextView, weight: Int) {
        synchronized(trackedLock) {
            trackedTypefaceViews[view] = weight
        }
        view.typeface = nativeSansTypeface(weight)
    }

    /**
     * Applies exact line box, variable weight and font features to a native TextView while keeping its
     * existing `textSize` (already set in SP by the caller) and container geometry unchanged.
     * Also registers the view for live re-styling when 无极字重 changes (weak reference — no leak).
     */
    fun styleNativeTextView(
        view: TextView,
        weight: Int,
        lineHeightSp: Float,
        fontFeatureSettings: String? = null,
        letterSpacingEm: Float? = null,
        lineBreak: NativeLineBreak = NativeLineBreak.Paragraph,
    ) {
        val params = NativeTextParams(
            weight = weight,
            lineHeightSp = lineHeightSp,
            fontFeatureSettings = fontFeatureSettings,
            letterSpacingEm = letterSpacingEm,
            lineBreak = lineBreak,
        )
        synchronized(trackedLock) {
            trackedNativeViews[view] = params
        }
        applyNativeParams(view, params)
    }
}
